package com.fishbowl.app.core

import android.os.SystemClock
import java.io.File

/** Shared by the foreground service and the library worker. No additional timers. */
object HostMaintenance {
    private const val RESERVE_MB = 200L
    private const val IDLE_GRACE_MS = 60_000L
    private val unavailable = mutableSetOf<String>()
    @Volatile private var pressureUntil = 0L
    @Volatile private var lastPlayback: Long? = null

    @JvmStatic fun underPressure(): Boolean = SystemClock.elapsedRealtime() < pressureUntil

    @JvmStatic @Synchronized fun memoryPressure() {
        pressureUntil = maxOf(pressureUntil, SystemClock.elapsedRealtime() + IDLE_GRACE_MS)
    }

    /** Extend, rather than oscillate, optional-work suppression until 60s after the last pressure observation. */
    @JvmStatic @Synchronized fun observeResources(thermalStatus: Int, totalRam: Long, availableRam: Long,
                                                  lowMemory: Boolean, now: Long): String? {
        val reason = HostResourcePolicy.pressureReason(thermalStatus, totalRam, availableRam, lowMemory)
        if (reason != null) pressureUntil = maxOf(pressureUntil, now + IDLE_GRACE_MS)
        return reason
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

    // Only run before launching the server, never while an FFmpeg session may be writing.
    @JvmStatic fun pruneSegments(home: File, now: Long): Int {
        val dir = File(home, ".cache/jellyfin/transcodes")
        if (!dir.isDirectory || dir.canonicalFile != File(home.canonicalFile, ".cache/jellyfin/transcodes")) return 0
        val segment = Regex("[0-9a-fA-F]{32}[0-9]*[.](ts|m4s|m3u8)")
        return dir.listFiles().orEmpty().count { file ->
            segment.matches(file.name) && file.isFile && file.canonicalFile == file.absoluteFile &&
                file.lastModified() in 1L..(now - 86_400_000L) && file.delete()
        }
    }
}
