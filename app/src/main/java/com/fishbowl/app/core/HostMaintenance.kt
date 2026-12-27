package com.fishbowl.app.core

import android.os.SystemClock
import java.io.File

/** Shared by the foreground service and the library worker. No additional timers. */
object HostMaintenance {
    private const val RESERVE_MB = 200L
    private const val IDLE_GRACE_MS = 60_000L
    private val unavailable = mutableSetOf<String>()
    @Volatile private var pressureUntil = 0L
    @Volatile private var lastHigherPressureAt = 0L
    @Volatile private var currentPressure = HostResourcePolicy.PressureLevel.NORMAL
    @Volatile private var lastPlayback: Long? = null
    @Volatile private var psiUnsupported = false

    @JvmStatic fun underPressure(): Boolean = SystemClock.elapsedRealtime() < pressureUntil

    @JvmStatic fun currentPressureLevel(): HostResourcePolicy.PressureLevel = currentPressure

    @JvmStatic @Synchronized fun resetPressureForTesting() {
        pressureUntil = 0L
        lastHigherPressureAt = 0L
        currentPressure = HostResourcePolicy.PressureLevel.NORMAL
        psiUnsupported = false
    }

    /**
     * Reads optional Linux memory PSI (`some avg10`) from `/proc/pressure/memory`.
     * Immediately caches `psiUnsupported = true` when denied (e.g., SELinux on Android 16)
     * so polling never wastes syscalls.
     */
    @JvmStatic fun readMemoryPsiSomeAvg10(): Double {
        if (psiUnsupported) return -1.0
        return try {
            val raw = File("/proc/pressure/memory").bufferedReader().use { r ->
                val sb = StringBuilder()
                repeat(4) {
                    val line = r.readLine() ?: return@repeat
                    sb.append(line).append('\n')
                }
                sb.toString()
            }
            val parsed = HostResourcePolicy.parseMemoryPsiSomeAvg10(raw)
            if (parsed < 0.0) psiUnsupported = true
            parsed
        } catch (_: Throwable) {
            psiUnsupported = true
            -1.0
        }
    }

    @JvmStatic @Synchronized fun memoryPressure() {
        val now = SystemClock.elapsedRealtime()
        pressureUntil = maxOf(pressureUntil, now + IDLE_GRACE_MS)
        lastHigherPressureAt = now
        if (currentPressure.ordinal < HostResourcePolicy.PressureLevel.CONSTRAINED.ordinal) {
            currentPressure = HostResourcePolicy.PressureLevel.CONSTRAINED
        }
    }

    /** Extend, rather than oscillate, optional-work suppression until 60s after the last pressure observation. */
    @JvmStatic @Synchronized fun observeResources(thermalStatus: Int, totalRam: Long, availableRam: Long,
                                                  lowMemory: Boolean, now: Long): String? =
        observeResources(thermalStatus, totalRam, availableRam, lowMemory, -1L, -1L, false, now)

    /** Multi-signal pressure observation with swap+RAM correlation and hysteresis. */
    @JvmStatic @Synchronized fun observeResources(thermalStatus: Int, totalRam: Long, availableRam: Long,
                                                  lowMemory: Boolean, swapTotalKiB: Long, swapFreeKiB: Long,
                                                  lowRamDevice: Boolean, now: Long): String? =
        observeResources(thermalStatus, totalRam, availableRam, lowMemory, swapTotalKiB, swapFreeKiB,
            lowRamDevice, -1.0, now)

    /** Multi-signal pressure observation adding optional Linux PSI (`some avg10`). */
    @JvmStatic @Synchronized fun observeResources(thermalStatus: Int, totalRam: Long, availableRam: Long,
                                                  lowMemory: Boolean, swapTotalKiB: Long, swapFreeKiB: Long,
                                                  lowRamDevice: Boolean, psiSomeAvg10: Double, now: Long): String? {
        val raw = HostResourcePolicy.classifyPressure(
            thermalStatus, totalRam, availableRam, lowMemory, swapTotalKiB, swapFreeKiB, lowRamDevice, psiSomeAvg10
        )
        if (raw.ordinal >= currentPressure.ordinal && raw != HostResourcePolicy.PressureLevel.NORMAL) {
            lastHigherPressureAt = now
        }
        currentPressure = HostResourcePolicy.applyHysteresis(
            currentPressure, raw, lastHigherPressureAt, now, HostResourcePolicy.PRESSURE_RECOVERY_HOLD_MS
        )
        val reason = HostResourcePolicy.pressureReason(
            thermalStatus, totalRam, availableRam, lowMemory, swapTotalKiB, swapFreeKiB, lowRamDevice
        ) ?: if (psiSomeAvg10 >= 25.0) "memory_psi_elevated" else null
        if (reason != null) pressureUntil = maxOf(pressureUntil, now + IDLE_GRACE_MS)
        return reason
    }

    /** Reads SwapTotal/SwapFree in KiB via procfs without requiring root; returns [-1, -1] if unavailable. */
    @JvmStatic fun readSwapInfoKiB(): LongArray {
        var total = -1L
        var free = -1L
        try {
            File("/proc/meminfo").bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("SwapTotal:")) {
                        total = line.split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() ?: -1L
                    } else if (line.startsWith("SwapFree:")) {
                        free = line.split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() ?: -1L
                    }
                    if (total >= 0L && free >= 0L) break
                }
            }
        } catch (_: Exception) {}
        return longArrayOf(total, free)
    }

    @JvmStatic fun canRun(active: Boolean, hot: Boolean, lowMemory: Boolean, freeMb: Long, now: Long): Boolean {
        if (active) lastPlayback = now
        return !active && !hot && !lowMemory && freeMb >= RESERVE_MB &&
            now >= pressureUntil && (lastPlayback?.let { now - it >= IDLE_GRACE_MS } ?: true)
    }

    @JvmStatic @Synchronized fun volumeChanged(path: String, mounted: Boolean): Boolean {
        val root = path.trimEnd('/', File.separatorChar)
        if (root.isEmpty()) return false
        return if (mounted) unavailable.remove(root) else unavailable.add(root)
    }

    // A drive may have been remounted while the server was stopped. The scan preflight
    // checks current mounts, so retire stale broadcast state with the old receiver.
    @JvmStatic @Synchronized fun resetVolumeEvents() = unavailable.clear()

    @JvmStatic @Synchronized fun offline(paths: Collection<String>): Boolean =
        paths.any { path ->
            unavailable.any { root ->
                path == root || path.startsWith("$root/") ||
                    (File.separatorChar != '/' && path.startsWith("$root${File.separatorChar}"))
            }
        }

    private const val MAX_TRANSCODE_CACHE_BYTES = 512L * 1024L * 1024L
    private const val TARGET_TRANSCODE_CACHE_BYTES = 256L * 1024L * 1024L
    private const val LOW_DISK_TRANSCODE_CACHE_BYTES = 256L * 1024L * 1024L
    private const val LOW_DISK_TARGET_BYTES = 128L * 1024L * 1024L
    private const val LOW_DISK_THRESHOLD_BYTES = 1024L * 1024L * 1024L
    private const val STALE_SEGMENT_AGE_MS = 12L * 60L * 60L * 1000L

    // Only run before launching or after a verified clean stop — never while FFmpeg may be writing.
    @JvmStatic fun pruneSegments(home: File, now: Long): Int =
        pruneSegments(home, now, MAX_TRANSCODE_CACHE_BYTES, TARGET_TRANSCODE_CACHE_BYTES)

    /** Disk-space-aware segment pruning (safe only when Jellyfin/FFmpeg are stopped). */
    @JvmStatic fun pruneSegmentsForStorage(home: File, now: Long, freeStorageBytes: Long): Int =
        if (freeStorageBytes in 0L until LOW_DISK_THRESHOLD_BYTES) {
            pruneSegments(home, now, LOW_DISK_TRANSCODE_CACHE_BYTES, LOW_DISK_TARGET_BYTES)
        } else {
            pruneSegments(home, now, MAX_TRANSCODE_CACHE_BYTES, TARGET_TRANSCODE_CACHE_BYTES)
        }

    @JvmStatic fun pruneSegments(home: File, now: Long, maxBytes: Long, targetBytes: Long): Int {
        val dir = File(home, ".cache/jellyfin/transcodes")
        if (!dir.isDirectory || dir.canonicalFile != File(home.canonicalFile, ".cache/jellyfin/transcodes")) return 0
        val segment = Regex("[0-9a-fA-F]{32}(?:-1|[0-9]*)[.](ts|m4s|mp4|m3u8)")
        var removed = 0
        val remaining = mutableListOf<File>()
        for (file in dir.listFiles().orEmpty()) {
            if (!segment.matches(file.name) || !file.isFile || file.canonicalFile != file.absoluteFile) continue
            if (file.lastModified() in 1L..(now - STALE_SEGMENT_AGE_MS)) {
                if (file.delete()) removed++
            } else {
                remaining.add(file)
            }
        }
        var totalBytes = remaining.sumOf { it.length() }
        if (maxBytes > 0L && totalBytes > maxBytes) {
            val safeTarget = targetBytes.coerceIn(0L, maxBytes)
            for (file in remaining.sortedBy { it.lastModified() }) {
                if (totalBytes <= safeTarget) break
                val len = file.length()
                if (file.delete()) {
                    totalBytes -= len
                    removed++
                }
            }
        }
        return removed
    }

    /**
     * Automatically removes strictly unused build-time / temporary leftovers (never user media,
     * databases, configs, active transcodes, or manual backup folders).
     * Safe to invoke before launching the server.
     */
    @JvmStatic fun pruneUnusedRuntimeArtifacts(filesDir: File?, cacheDir: File?, now: Long): Long {
        var freedBytes = 0L
        if (filesDir != null && filesDir.isDirectory) {
            val usrDir = File(filesDir, "usr")
            if (usrDir.isDirectory) {
                val usrCanon = runCatching { usrDir.canonicalPath }.getOrNull()
                if (usrCanon != null) {
                    usrDir.walkTopDown().forEach { f ->
                        if (f.isFile && f.name.endsWith(".a") &&
                            runCatching { f.canonicalPath.startsWith("$usrCanon${File.separator}") }.getOrDefault(false)) {
                            val len = f.length()
                            if (f.delete()) freedBytes += len
                        }
                    }
                }
            }
            val oneHourAgo = now - 3_600_000L
            for (child in filesDir.listFiles().orEmpty()) {
                val name = child.name
                if ((name.startsWith("usr.staging") || name.startsWith("usr.failed")) &&
                    child.lastModified() in 1L..oneHourAgo) {
                    freedBytes += deleteTreeBytes(child)
                }
            }
            val configDir = File(filesDir, "home/.config/jellyfin")
            if (configDir.isDirectory) {
                for (child in configDir.listFiles().orEmpty()) {
                    if (child.isFile && child.name.endsWith(".tmp") && child.lastModified() in 1L..oneHourAgo) {
                        val len = child.length()
                        if (child.delete()) freedBytes += len
                    }
                }
            }
        }
        if (cacheDir != null && cacheDir.isDirectory) {
            val selfCheckDir = File(cacheDir, "mc-selfcheck")
            if (selfCheckDir.exists() && selfCheckDir.lastModified() in 1L..(now - 600_000L)) {
                freedBytes += deleteTreeBytes(selfCheckDir)
            }
            val exportDir = File(cacheDir, "diagnostic-exports")
            if (exportDir.isDirectory) {
                val dayAgo = now - 86_400_000L
                for (f in exportDir.listFiles().orEmpty()) {
                    if (f.isFile && f.name.endsWith(".zip") && f.lastModified() in 1L..dayAgo) {
                        val len = f.length()
                        if (f.delete()) freedBytes += len
                    }
                }
            }
        }
        return freedBytes
    }

    /** Default idle auto-cleanup threshold for abandoned MKV repair temp/staging leftovers (30 min). */
    const val MKV_REPAIR_TEMP_MAX_AGE_MS = 1_800_000L

    /**
     * Measures total bytes occupied by `.repair_*.tmp.mkv` and `src_*` MKV repair temp leftovers.
     * Ignores unrelated media files and symlinks.
     */
    @JvmStatic fun measureMkvRepairTemp(externalFilesDir: File?, cacheDir: File?): Long {
        var total = 0L
        val tmpDirs = listOfNotNull(
            externalFilesDir?.let { File(it, "mkv_repair_tmp") },
            cacheDir?.let { File(it, "mkv_repair_tmp") }
        )
        for (dir in tmpDirs) {
            if (!dir.isDirectory) continue
            val canonDir = runCatching { dir.canonicalFile }.getOrNull() ?: continue
            for (f in dir.listFiles().orEmpty()) {
                if (!f.isFile) continue
                val n = f.name
                if (!n.startsWith(".repair_") || !n.endsWith(".tmp.mkv")) continue
                if (runCatching { f.canonicalFile.parentFile == canonDir }.getOrDefault(false)) {
                    total += f.length()
                }
            }
        }
        if (cacheDir != null) {
            val stagingDir = File(cacheDir, "mkv_repair_staging")
            if (stagingDir.isDirectory) {
                val canonDir = runCatching { stagingDir.canonicalFile }.getOrNull()
                if (canonDir != null) {
                    for (f in stagingDir.listFiles().orEmpty()) {
                        if (!f.isFile || !f.name.startsWith("src_")) continue
                        if (runCatching { f.canonicalFile.parentFile == canonDir }.getOrDefault(false)) {
                            total += f.length()
                        }
                    }
                }
            }
        }
        return total
    }

    /**
     * Removes stale MKV repair temp/staging leftovers older than [maxAgeMs] when no repair job is active.
     * Defaults to 30 minutes for idle auto-cleanup; pass `0L` for an explicit manual clear.
     * Never deletes unrelated media files or symlinks.
     */
    @JvmStatic
    @JvmOverloads
    fun pruneStaleMkvRepairTemp(
        externalFilesDir: File?,
        cacheDir: File?,
        repairBusy: Boolean,
        now: Long,
        maxAgeMs: Long = MKV_REPAIR_TEMP_MAX_AGE_MS
    ): Long {
        if (repairBusy) return 0L
        val cutoff = if (maxAgeMs <= 0L) Long.MAX_VALUE else now - maxAgeMs
        var freed = 0L
        val tmpDirs = listOfNotNull(
            externalFilesDir?.let { File(it, "mkv_repair_tmp") },
            cacheDir?.let { File(it, "mkv_repair_tmp") }
        )
        for (dir in tmpDirs) {
            if (!dir.isDirectory) continue
            val canonDir = runCatching { dir.canonicalFile }.getOrNull() ?: continue
            for (f in dir.listFiles().orEmpty()) {
                if (!f.isFile) continue
                val n = f.name
                if (!n.startsWith(".repair_") || !n.endsWith(".tmp.mkv")) continue
                if (runCatching { f.canonicalFile.parentFile == canonDir }.getOrDefault(false) &&
                    (maxAgeMs <= 0L || f.lastModified() in 1L..cutoff)) {
                    val len = f.length()
                    if (f.delete()) freed += len
                }
            }
        }
        if (cacheDir != null) {
            val stagingDir = File(cacheDir, "mkv_repair_staging")
            if (stagingDir.isDirectory) {
                val canonDir = runCatching { stagingDir.canonicalFile }.getOrNull()
                if (canonDir != null) {
                    for (f in stagingDir.listFiles().orEmpty()) {
                        if (!f.isFile || !f.name.startsWith("src_")) continue
                        if (runCatching { f.canonicalFile.parentFile == canonDir }.getOrDefault(false) &&
                            (maxAgeMs <= 0L || f.lastModified() in 1L..cutoff)) {
                            val len = f.length()
                            if (f.delete()) freed += len
                        }
                    }
                }
            }
        }
        return freed
    }

    private fun deleteTreeBytes(root: File): Long {
        var freed = 0L
        if (root.isDirectory) {
            for (child in root.listFiles().orEmpty()) freed += deleteTreeBytes(child)
        }
        val len = if (root.isFile) root.length() else 0L
        if (root.delete()) freed += len
        return freed
    }
}
