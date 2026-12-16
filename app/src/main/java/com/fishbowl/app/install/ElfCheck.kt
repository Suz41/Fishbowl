package com.fishbowl.app.install

import android.os.Build
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Verifies ELF64 shared library dependencies (`DT_NEEDED`) and pre-commit runtime binary usability
 * before a staged prefix swap goes live.
 */
object ElfCheck {
    private const val TAG = "ElfCheck"

    private val ANDROID_BIONIC_SYSTEM_LIBS = setOf(
        "libc.so",
        "libdl.so",
        "libm.so",
        "liblog.so",
        "libz.so",
        "libandroid.so",
        "libjnigraphics.so",
        "libEGL.so",
        "libGLESv2.so",
        "libGLESv3.so",
        "libOpenSLES.so",
        "libmediandk.so",
        "libcamera2ndk.so",
        "libvulkan.so",
        "libnativewindow.so"
    )

    data class BinaryCheckResult(
        val success: Boolean,
        val missingFiles: List<String>,
        val missingLibraries: Map<String, List<String>>,
        val checkedElfCount: Int
    ) {
        fun formatError(): String {
            val parts = ArrayList<String>()
            if (missingFiles.isNotEmpty()) {
                parts.add("missing binaries: ${missingFiles.joinToString(", ")}")
            }
            if (missingLibraries.isNotEmpty()) {
                val detail = missingLibraries.entries.joinToString("; ") { (bin, libs) ->
                    "$bin -> [${libs.joinToString(", ")}]"
                }
                parts.add("unresolved shared libraries: $detail")
            }
            return parts.joinToString("; ").ifEmpty { "OK" }
        }
    }

    data class SmokeResult(
        val success: Boolean,
        val ffmpegOk: Boolean,
        val dotnetOk: Boolean,
        val message: String
    )

    /**
     * Parses `PT_DYNAMIC` / `DT_NEEDED` entries of a 64-bit ELF binary.
     * Returns empty list for non-ELF files (e.g. shell wrappers).
     */
    @JvmStatic
    fun parseElf64Needed(file: File): List<String> {
        if (!file.isFile || file.length() < 64L || file.length() > 128L * 1024L * 1024L) {
            return emptyList()
        }
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val data = ByteArray(file.length().toInt())
                raf.readFully(data)
                parseElf64Needed(data)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to inspect ELF ${file.name}: ${t.message}")
            emptyList()
        }
    }

    @JvmStatic
    fun parseElf64Needed(data: ByteArray): List<String> {
        if (data.size < 64) return emptyList()
        if (data[0] != 0x7F.toByte() || data[1] != 'E'.code.toByte() ||
            data[2] != 'L'.code.toByte() || data[3] != 'F'.code.toByte()
        ) {
            return emptyList()
        }
        if (data[4] != 2.toByte() || data[5] != 1.toByte()) {
            return emptyList() // Require ELF64 little-endian (aarch64)
        }

        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val ePhoff = bb.getLong(32)
        val eShoff = bb.getLong(40)
        val ePhentsize = java.lang.Short.toUnsignedInt(bb.getShort(54))
        val ePhnum = java.lang.Short.toUnsignedInt(bb.getShort(56))
        val eShentsize = java.lang.Short.toUnsignedInt(bb.getShort(58))
        val eShnum = java.lang.Short.toUnsignedInt(bb.getShort(60))

        var dynOff = -1L
        var dynSize = 0L
        for (i in 0 until ePhnum) {
            val off = (ePhoff + i.toLong() * ePhentsize).toInt()
            if (off < 0 || off + 56 > data.size) break
            if (bb.getInt(off) == 2) { // PT_DYNAMIC
                dynOff = bb.getLong(off + 8)
                dynSize = bb.getLong(off + 32)
                break
            }
        }
        if (dynOff < 0 || dynOff + dynSize > data.size) return emptyList()

        var strTabVaddr = -1L
        var strTabSize = 0L
        val neededOffsets = ArrayList<Long>()
        var pos = dynOff.toInt()
        while (pos >= 0 && pos + 16 <= dynOff + dynSize) {
            val tag = bb.getLong(pos)
            val value = bb.getLong(pos + 8)
            if (tag == 0L) break
            if (tag == 1L) neededOffsets.add(value)
            else if (tag == 5L) strTabVaddr = value
            else if (tag == 10L) strTabSize = value
            pos += 16
        }
        if (strTabVaddr < 0L || neededOffsets.isEmpty()) return emptyList()

        var strFileOff = -1L
        for (i in 0 until ePhnum) {
            val off = (ePhoff + i.toLong() * ePhentsize).toInt()
            if (off < 0 || off + 56 > data.size) break
            if (bb.getInt(off) == 1) { // PT_LOAD
                val pOffset = bb.getLong(off + 8)
                val pVaddr = bb.getLong(off + 16)
                val pFilesz = bb.getLong(off + 32)
                if (strTabVaddr >= pVaddr && strTabVaddr < pVaddr + pFilesz) {
                    strFileOff = pOffset + (strTabVaddr - pVaddr)
                    break
                }
            }
        }
        if (strFileOff < 0L && eShoff > 0L) {
            for (i in 0 until eShnum) {
                val off = (eShoff + i.toLong() * eShentsize).toInt()
                if (off < 0 || off + 64 > data.size) break
                val shType = bb.getInt(off + 4)
                val shAddr = bb.getLong(off + 16)
                val shOff = bb.getLong(off + 24)
                if (shType == 3 && shAddr == strTabVaddr) {
                    strFileOff = shOff
                    break
                }
            }
        }
        if (strFileOff < 0L || strFileOff >= data.size) return emptyList()

        val libs = ArrayList<String>(neededOffsets.size)
        for (sOff in neededOffsets) {
            val start = (strFileOff + sOff).toInt()
            if (start < 0 || start >= data.size) continue
            var end = start
            val limit = if (strTabSize > 0L) minOf(data.size.toLong(), strFileOff + strTabSize).toInt() else data.size
            while (end < limit && data[end] != 0.toByte()) {
                end++
            }
            if (end > start) {
                libs.add(String(data, start, end - start, StandardCharsets.UTF_8))
            }
        }
        return libs
    }

    /**
     * Validates core runtime binaries (`dotnet`, `jellyfin.dll`, `ffmpeg`, `ffprobe`) exist inside
     * [prefixRoot] and checks their direct `DT_NEEDED` libraries against runtime lib directories.
     */
    @JvmStatic
    @JvmOverloads
    fun verifyPrefixBinaries(prefixRoot: File, nativeLibraryDir: File? = null): BinaryCheckResult {
        val requiredFiles = listOf(
            "lib/jellyfin/jellyfin.dll",
            "lib/dotnet/dotnet",
            "opt/jellyfin/bin/ffmpeg",
            "opt/jellyfin/bin/ffprobe"
        )
        val missingFiles = ArrayList<String>()
        for (rel in requiredFiles) {
            val f = File(prefixRoot, rel)
            if (!f.exists() || f.length() == 0L) {
                missingFiles.add(rel)
            }
        }

        val searchDirs = ArrayList<File>()
        searchDirs.add(File(prefixRoot, "lib"))
        searchDirs.add(File(prefixRoot, "lib/dotnet"))
        File(prefixRoot, "lib/dotnet/shared/Microsoft.NETCore.App").listFiles()?.filter { it.isDirectory }
            ?.let { searchDirs.addAll(it) }
        searchDirs.add(File(prefixRoot, "opt/jellyfin/lib"))
        if (nativeLibraryDir != null && nativeLibraryDir.isDirectory) {
            searchDirs.add(nativeLibraryDir)
        }

        val availableNames = HashSet<String>(ANDROID_BIONIC_SYSTEM_LIBS)
        for (dir in searchDirs) {
            dir.listFiles()?.forEach { entry ->
                availableNames.add(entry.name)
            }
        }

        val targets = listOf(
            "lib/dotnet/dotnet",
            "opt/jellyfin/bin/ffmpeg",
            "opt/jellyfin/bin/ffprobe"
        )
        var checkedElfs = 0
        val missingLibraries = LinkedHashMap<String, List<String>>()

        for (rel in targets) {
            val bin = File(prefixRoot, rel)
            if (!bin.isFile) continue
            val needed = parseElf64Needed(bin)
            if (needed.isNotEmpty()) {
                checkedElfs++
                val unresolved = needed.filter { it !in availableNames }
                if (unresolved.isNotEmpty()) {
                    missingLibraries[rel] = unresolved
                }
            }
        }

        val ok = missingFiles.isEmpty() && missingLibraries.isEmpty()
        return BinaryCheckResult(
            success = ok,
            missingFiles = missingFiles,
            missingLibraries = missingLibraries,
            checkedElfCount = checkedElfs
        )
    }

    @JvmStatic
    fun verifyCoreFilesExist(prefixRoot: File): Boolean {
        val requiredFiles = listOf(
            "lib/jellyfin/jellyfin.dll",
            "lib/dotnet/dotnet",
            "opt/jellyfin/bin/ffmpeg",
            "opt/jellyfin/bin/ffprobe"
        )
        return requiredFiles.all { rel ->
            val f = File(prefixRoot, rel)
            f.exists() && f.length() > 0L
        }
    }

    /**
     * Executes lightweight `--version` / `--info` binary checks inside [prefixRoot] on Android.
     * Runs both checks concurrently in staging before finalizing prefix swap.
     */
    @JvmStatic
    @JvmOverloads
    fun runSmokeChecks(prefixRoot: File, timeoutSeconds: Long = 10L): SmokeResult {
        val ffmpegBin = File(prefixRoot, "opt/jellyfin/bin/ffmpeg")
        val dotnetBin = File(prefixRoot, "lib/dotnet/dotnet")
        val ldPath = listOf(
            File(prefixRoot, "lib").absolutePath,
            File(prefixRoot, "opt/jellyfin/lib").absolutePath
        ).joinToString(":")

        val pool = Executors.newFixedThreadPool(2)
        return try {
            val f1: Future<Boolean> = pool.submit<Boolean> {
                runBinaryCheck(ffmpegBin, listOf("-version"), ldPath, timeoutSeconds)
            }
            val f2: Future<Boolean> = pool.submit<Boolean> {
                runBinaryCheck(dotnetBin, listOf("--info"), ldPath, timeoutSeconds)
            }
            val ffmpegOk = runCatching { f1.get(timeoutSeconds + 2L, TimeUnit.SECONDS) }.getOrDefault(false)
            val dotnetOk = runCatching { f2.get(timeoutSeconds + 2L, TimeUnit.SECONDS) }.getOrDefault(false)
            val success = ffmpegOk && dotnetOk
            SmokeResult(success, ffmpegOk, dotnetOk, "ffmpegOk=$ffmpegOk, dotnetOk=$dotnetOk")
        } finally {
            pool.shutdownNow()
        }
    }

    private fun runBinaryCheck(bin: File, args: List<String>, ldPath: String, timeoutSeconds: Long): Boolean {
        if (!bin.isFile) return false
        return try {
            val cmd = ArrayList<String>(1 + args.size).apply {
                add(bin.absolutePath)
                addAll(args)
            }
            val pb = ProcessBuilder(cmd)
            pb.environment()["LD_LIBRARY_PATH"] = ldPath
            pb.redirectErrorStream(true)
            val proc = pb.start()
            proc.inputStream.bufferedReader().use { reader ->
                while (reader.readLine() != null) {
                    // drain output to avoid pipe stall
                }
            }
            val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
                @Suppress("NewApi")
                proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            } else {
                val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
                val killer = Thread {
                    try {
                        Thread.sleep(timeoutSeconds * 1000L)
                        timedOut.set(true)
                        proc.destroy()
                    } catch (_: InterruptedException) {}
                }
                killer.isDaemon = true
                killer.start()
                proc.waitFor()
                killer.interrupt()
                !timedOut.get()
            }
            if (!finished) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
                    @Suppress("NewApi")
                    proc.destroyForcibly()
                } else {
                    proc.destroy()
                }
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Smoke check failed for ${bin.name}: ${t.message}")
            false
        }
    }
}
