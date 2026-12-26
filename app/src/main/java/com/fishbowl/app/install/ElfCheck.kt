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

    data class SmokeCheckDetail(
        val component: String,
        val executable: String,
        val ok: Boolean,
        val exitCode: Int?,
        val timedOut: Boolean,
        val elapsedMs: Long,
        val outputExcerpt: String,
        val reason: String
    ) {
        fun formatCompact(): String {
            if (ok) return "$component=ok(${elapsedMs}ms)"
            val parts = ArrayList<String>()
            parts.add("exe=$executable")
            if (timedOut) {
                parts.add("timedOut=true")
            } else if (exitCode != null) {
                parts.add("exit=$exitCode")
            }
            parts.add("${elapsedMs}ms")
            if (reason.isNotBlank()) parts.add(reason)
            if (outputExcerpt.isNotBlank()) parts.add(outputExcerpt.take(140))
            return "$component=FAIL[${parts.joinToString(" ")}]"
        }

        fun formatDetailed(): String {
            val status = if (ok) "OK" else "FAIL"
            val exitPart = when {
                timedOut -> "timedOut=true"
                exitCode != null -> "exit=$exitCode"
                else -> "exit=n/a"
            }
            val base = "$component: $status exe=$executable $exitPart elapsed=${elapsedMs}ms"
            val extra = listOf(reason, outputExcerpt).filter { it.isNotBlank() }.joinToString(" | ")
            return if (extra.isNotEmpty()) "$base | $extra" else base
        }
    }

    data class CommandResult(
        val exitCode: Int?,
        val timedOut: Boolean,
        val elapsedMs: Long,
        val output: String,
        val launchError: String? = null
    )

    fun interface CommandRunner {
        fun run(
            command: List<String>,
            env: Map<String, String>,
            workingDir: File,
            timeoutSeconds: Long
        ): CommandResult
    }

    data class SmokeResult @JvmOverloads constructor(
        val success: Boolean,
        val ffmpegOk: Boolean,
        val dotnetOk: Boolean,
        val message: String,
        val ffmpegDetail: SmokeCheckDetail? = null,
        val dotnetDetail: SmokeCheckDetail? = null,
        val diagnostics: String = message
    )

    private val JELLYFIN_VERSION_BANNER_REGEX =
        Regex("""^Jellyfin\.Server\s+\d+\.\d+\.\d+(?:\.\d+)?(?:[-+][A-Za-z0-9._-]+)?$""")

    private val DOTNET_ERROR_MARKERS = listOf(
        "cannot link executable",
        "dlopen failed",
        "dlopen(",
        "failed to bind to coreclr",
        "failed to create coreclr",
        "hresult:",
        "you must install or update .net",
        "the command could not be loaded",
        "no .net sdks were found",
        "permission denied",
        "unhandled exception",
        "segmentation fault",
        "aborted",
        "not found"
    )

    private val SECRET_VALUE_REGEX = Regex(
        """(?i)\b(api_key|apikey|access_token|token|password|secret)\s*=\s*([^\s&;,"']+)"""
    )
    private val AUTH_HEADER_REGEX = Regex(
        """(?i)\b(authorization\s*:\s*)(?:(?:bearer|basic|mediabrowser)\s+)?([^\r\n"']+)|\b(bearer\s+)([^\s,"']+)"""
    )
    private val APP_DATA_PATH_REGEX = Regex("""/data/(?:user/\d+|data)/[^/\s]+""")
    private val NATIVE_APP_PATH_REGEX = Regex("""/data/app/[^\s]+/lib/arm64""")

    @JvmStatic
    @JvmOverloads
    fun sanitizeDiagnosticText(raw: String?, maxChars: Int = 240): String {
        if (raw.isNullOrBlank()) return ""
        var text = raw
            .replace(SECRET_VALUE_REGEX) { "${it.groupValues[1]}=<redacted>" }
            .replace(AUTH_HEADER_REGEX) { m ->
                if (m.groupValues[1].isNotEmpty()) "${m.groupValues[1]}<redacted>" else "${m.groupValues[3]}<redacted>"
            }
            .replace(NATIVE_APP_PATH_REGEX, "<nativeLibDir>")
            .replace(APP_DATA_PATH_REGEX, "<appData>")
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        if (text.length > maxChars) {
            text = text.substring(0, maxChars.coerceAtLeast(16) - 3) + "..."
        }
        return text
    }

    /**
     * Builds the smoke-check process environment matching `JellyfinController.launchServer()`.
     * Explicitly overrides/clears inherited `DOTNET_ROOT` variants so checks always target [prefixRoot].
     */
    @JvmStatic
    @JvmOverloads
    fun buildSmokeEnvironment(
        prefixRoot: File,
        homeDir: File? = null,
        ffmpegFirst: Boolean = false,
        inheritedEnv: Map<String, String> = System.getenv()
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        for ((k, v) in inheritedEnv) {
            if (k == "DOTNET_ROOT" || k == "DOTNET_ROOT_X64" || k == "DOTNET_ROOT(x86)" ||
                k == "DOTNET_BUNDLE_EXTRACT_BASE_DIR" || k == "LD_LIBRARY_PATH"
            ) {
                continue
            }
            env[k] = v
        }
        val dotnetRoot = File(prefixRoot, "lib/dotnet")
        val tmpDir = File(prefixRoot, "tmp")
        if (!tmpDir.exists() && prefixRoot.isDirectory) {
            runCatching { tmpDir.mkdirs() }
        }
        val effectiveHome = homeDir?.takeIf { it.exists() } ?: prefixRoot
        val existingPath = env["PATH"].orEmpty()
        env["PATH"] = listOf(
            dotnetRoot.absolutePath,
            File(prefixRoot, "opt/jellyfin/bin").absolutePath,
            File(prefixRoot, "bin").absolutePath,
            existingPath
        ).filter { it.isNotEmpty() }.joinToString(":")
        env["HOME"] = effectiveHome.absolutePath
        env["DOTNET_ROOT"] = dotnetRoot.absolutePath
        env["TMPDIR"] = if (tmpDir.isDirectory) tmpDir.absolutePath else effectiveHome.absolutePath
        env["LD_LIBRARY_PATH"] = com.fishbowl.app.core.NativeRuntimeEnvironment.libraryPath(
            prefixRoot, inheritedEnv["LD_LIBRARY_PATH"], ffmpegFirst
        )
        val certFile = File(prefixRoot, "etc/tls/cert.pem")
        if (certFile.exists()) {
            env["SSL_CERT_FILE"] = certFile.absolutePath
            certFile.parentFile?.let { env["SSL_CERT_DIR"] = it.absolutePath }
        }
        val sslCnf = File(prefixRoot, "etc/tls/openssl.cnf")
        env["OPENSSL_CONF"] = if (sslCnf.exists()) sslCnf.absolutePath else "/dev/null"
        env.putAll(com.fishbowl.app.core.ServerResources.buildDotnetEnv(80))
        return env
    }

    @JvmStatic
    fun validateFfmpegResult(executable: String, result: CommandResult): SmokeCheckDetail {
        val excerpt = sanitizeDiagnosticText(result.output, 240)
        if (!result.launchError.isNullOrBlank()) {
            return SmokeCheckDetail("ffmpeg", executable, false, result.exitCode, false, result.elapsedMs, excerpt, "launch_error: ${sanitizeDiagnosticText(result.launchError, 160)}")
        }
        if (result.timedOut) {
            return SmokeCheckDetail("ffmpeg", executable, false, result.exitCode, true, result.elapsedMs, excerpt, "timeout")
        }
        val lower = excerpt.lowercase(java.util.Locale.ROOT)
        if (lower.contains("cannot link executable") || lower.contains("dlopen failed")) {
            return SmokeCheckDetail("ffmpeg", executable, false, result.exitCode, false, result.elapsedMs, excerpt, "dynamic_link_error")
        }
        if (result.exitCode != 0) {
            return SmokeCheckDetail("ffmpeg", executable, false, result.exitCode, false, result.elapsedMs, excerpt, "non_zero_exit")
        }
        return SmokeCheckDetail("ffmpeg", executable, true, 0, false, result.elapsedMs, excerpt, "")
    }

    @JvmStatic
    fun validateDotnetResult(
        executable: String,
        usesNativeHost: Boolean,
        result: CommandResult
    ): SmokeCheckDetail {
        val rawLines = result.output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val excerpt = sanitizeDiagnosticText(result.output, 320)
        if (!result.launchError.isNullOrBlank()) {
            return SmokeCheckDetail("dotnet", executable, false, result.exitCode, false, result.elapsedMs, excerpt, "launch_error: ${sanitizeDiagnosticText(result.launchError, 160)}")
        }
        if (result.timedOut) {
            return SmokeCheckDetail("dotnet", executable, false, result.exitCode, true, result.elapsedMs, excerpt, "timeout")
        }
        val lower = result.output.lowercase(java.util.Locale.ROOT)
        val matchedErr = DOTNET_ERROR_MARKERS.firstOrNull { lower.contains(it) }
        if (matchedErr != null) {
            return SmokeCheckDetail("dotnet", executable, false, result.exitCode, false, result.elapsedMs, excerpt, "runtime_error:$matchedErr")
        }
        if (result.exitCode == 0) {
            return SmokeCheckDetail("dotnet", executable, true, 0, false, result.elapsedMs, excerpt, "")
        }
        // Jellyfin.Server 12.4.0 uses CommandLineParser, which prints "Jellyfin.Server 12.4.0.0" to stderr and exits 1 for --version.
        if (usesNativeHost && result.exitCode == 1 && rawLines.any { JELLYFIN_VERSION_BANNER_REGEX.matches(it) }) {
            return SmokeCheckDetail("dotnet", executable, true, 1, false, result.elapsedMs, excerpt, "version_banner_verified")
        }
        return SmokeCheckDetail("dotnet", executable, false, result.exitCode, false, result.elapsedMs, excerpt, "non_zero_exit")
    }

    /**
     * Parses `PT_DYNAMIC` / `DT_NEEDED` entries of a 64-bit ELF binary.
     * Returns empty list for non-ELF files (e.g. shell wrappers).
     */
    @JvmStatic
    fun parseElf64Needed(file: File): List<String> {
        val fileLen = file.length()
        if (!file.isFile || fileLen < 64L || fileLen > 128L * 1024L * 1024L) {
            return emptyList()
        }
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(64)
                raf.readFully(header)
                if (header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte() ||
                    header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte() ||
                    header[4] != 2.toByte() || header[5] != 1.toByte()
                ) {
                    return emptyList()
                }
                val hbb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val ePhoff = hbb.getLong(32)
                val eShoff = hbb.getLong(40)
                val ePhentsize = java.lang.Short.toUnsignedInt(hbb.getShort(54))
                val ePhnum = java.lang.Short.toUnsignedInt(hbb.getShort(56))
                val eShentsize = java.lang.Short.toUnsignedInt(hbb.getShort(58))
                val eShnum = java.lang.Short.toUnsignedInt(hbb.getShort(60))

                if (ePhoff < 0L || ePhentsize < 56 || ePhoff + ePhnum.toLong() * ePhentsize > fileLen) {
                    return emptyList()
                }
                val phBytes = ByteArray(ePhnum * ePhentsize)
                raf.seek(ePhoff)
                raf.readFully(phBytes)
                val phbb = ByteBuffer.wrap(phBytes).order(ByteOrder.LITTLE_ENDIAN)

                var dynOff = -1L
                var dynSize = 0L
                for (i in 0 until ePhnum) {
                    val off = i * ePhentsize
                    if (phbb.getInt(off) == 2) { // PT_DYNAMIC
                        dynOff = phbb.getLong(off + 8)
                        dynSize = phbb.getLong(off + 32)
                        break
                    }
                }
                if (dynOff < 0L || dynSize <= 0L || dynSize > 4L * 1024L * 1024L || dynOff + dynSize > fileLen) {
                    return emptyList()
                }
                val dynBytes = ByteArray(dynSize.toInt())
                raf.seek(dynOff)
                raf.readFully(dynBytes)
                val dynbb = ByteBuffer.wrap(dynBytes).order(ByteOrder.LITTLE_ENDIAN)

                var strTabVaddr = -1L
                var strTabSize = 0L
                val neededOffsets = ArrayList<Long>()
                var pos = 0
                while (pos + 16 <= dynBytes.size) {
                    val tag = dynbb.getLong(pos)
                    val value = dynbb.getLong(pos + 8)
                    if (tag == 0L) break
                    if (tag == 1L) neededOffsets.add(value)
                    else if (tag == 5L) strTabVaddr = value
                    else if (tag == 10L) strTabSize = value
                    pos += 16
                }
                if (strTabVaddr < 0L || neededOffsets.isEmpty()) return emptyList()

                var strFileOff = -1L
                for (i in 0 until ePhnum) {
                    val off = i * ePhentsize
                    if (phbb.getInt(off) == 1) { // PT_LOAD
                        val pOffset = phbb.getLong(off + 8)
                        val pVaddr = phbb.getLong(off + 16)
                        val pFilesz = phbb.getLong(off + 32)
                        if (strTabVaddr >= pVaddr && strTabVaddr < pVaddr + pFilesz) {
                            strFileOff = pOffset + (strTabVaddr - pVaddr)
                            break
                        }
                    }
                }
                if (strFileOff < 0L && eShoff > 0L && eShentsize >= 64 && eShoff + eShnum.toLong() * eShentsize <= fileLen) {
                    val shBytes = ByteArray(eShnum * eShentsize)
                    raf.seek(eShoff)
                    raf.readFully(shBytes)
                    val shbb = ByteBuffer.wrap(shBytes).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until eShnum) {
                        val off = i * eShentsize
                        if (shbb.getInt(off + 4) == 3 && shbb.getLong(off + 16) == strTabVaddr) {
                            strFileOff = shbb.getLong(off + 24)
                            break
                        }
                    }
                }
                if (strFileOff < 0L || strFileOff >= fileLen) return emptyList()
                val readLen = if (strTabSize > 0L) minOf(strTabSize, fileLen - strFileOff, 4L * 1024L * 1024L) else minOf(fileLen - strFileOff, 262144L)
                val strBytes = ByteArray(readLen.toInt())
                raf.seek(strFileOff)
                raf.readFully(strBytes)

                val libs = ArrayList<String>(neededOffsets.size)
                for (sOff in neededOffsets) {
                    val start = sOff.toInt()
                    if (start < 0 || start >= strBytes.size) continue
                    var end = start
                    while (end < strBytes.size && strBytes[end] != 0.toByte()) {
                        end++
                    }
                    if (end > start) {
                        libs.add(String(strBytes, start, end - start, StandardCharsets.UTF_8))
                    }
                }
                libs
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
    fun runSmokeChecks(
        prefixRoot: File,
        timeoutSeconds: Long = 10L,
        nativeLibraryDir: File? = null,
        homeDir: File? = null,
        commandRunner: CommandRunner? = null
    ): SmokeResult {
        val runner = commandRunner ?: DEFAULT_COMMAND_RUNNER
        val ffmpegBin = com.fishbowl.app.core.NativeExecutables.resolveFfmpegLibraryBinary(nativeLibraryDir)
            ?: File(prefixRoot, "opt/jellyfin/bin/ffmpeg")
        val dotnetHost = com.fishbowl.app.core.NativeExecutables.resolveDotnetHostBinary(nativeLibraryDir)
        val hostfxr = com.fishbowl.app.core.NativeExecutables.resolveHostFxrLibrary(prefixRoot)
        val jellyfinDll = File(prefixRoot, "lib/jellyfin/jellyfin.dll")
        val dotnetRoot = File(prefixRoot, "lib/dotnet")
        val dotnetBin = File(dotnetRoot, "dotnet")

        val ffmpegEnv = buildSmokeEnvironment(prefixRoot, homeDir, ffmpegFirst = true)
        val dotnetEnv = buildSmokeEnvironment(prefixRoot, homeDir, ffmpegFirst = false)

        val pool = Executors.newFixedThreadPool(2)
        return try {
            val f1: Future<SmokeCheckDetail> = pool.submit<SmokeCheckDetail> {
                if (!ffmpegBin.isFile) {
                    SmokeCheckDetail("ffmpeg", ffmpegBin.name, false, null, false, 0L, "", "missing_binary")
                } else {
                    val res = runner.run(listOf(ffmpegBin.absolutePath, "-version"), ffmpegEnv, prefixRoot, timeoutSeconds)
                    validateFfmpegResult(ffmpegBin.name, res)
                }
            }
            val f2: Future<SmokeCheckDetail> = pool.submit<SmokeCheckDetail> {
                when {
                    dotnetHost != null -> {
                        when {
                            !dotnetRoot.isDirectory ->
                                SmokeCheckDetail("dotnet", dotnetHost.name, false, null, false, 0L, "", "missing_dotnet_root")
                            hostfxr == null || !hostfxr.isFile ->
                                SmokeCheckDetail("dotnet", dotnetHost.name, false, null, false, 0L, "", "missing_hostfxr")
                            !jellyfinDll.isFile ->
                                SmokeCheckDetail("dotnet", dotnetHost.name, false, null, false, 0L, "", "missing_jellyfin_dll")
                            else -> {
                                val cmd = listOf(
                                    dotnetHost.absolutePath,
                                    dotnetRoot.absolutePath,
                                    hostfxr.absolutePath,
                                    jellyfinDll.absolutePath,
                                    "--version"
                                )
                                val res = runner.run(cmd, dotnetEnv, prefixRoot, timeoutSeconds)
                                validateDotnetResult(dotnetHost.name, true, res)
                            }
                        }
                    }
                    dotnetBin.isFile -> {
                        val res = runner.run(listOf(dotnetBin.absolutePath, "--info"), dotnetEnv, prefixRoot, timeoutSeconds)
                        validateDotnetResult(dotnetBin.name, false, res)
                    }
                    else -> SmokeCheckDetail("dotnet", "libdotnethost.so", false, null, false, 0L, "", "missing_launcher")
                }
            }
            val ffmpegDetail = runCatching { f1.get(timeoutSeconds + 2L, TimeUnit.SECONDS) }
                .getOrElse { t ->
                    SmokeCheckDetail("ffmpeg", ffmpegBin.name, false, null, true, timeoutSeconds * 1000L, "", "wait_error:${sanitizeDiagnosticText(t.message, 80)}")
                }
            val dotnetDetail = runCatching { f2.get(timeoutSeconds + 2L, TimeUnit.SECONDS) }
                .getOrElse { t ->
                    val exeName = dotnetHost?.name ?: dotnetBin.name
                    SmokeCheckDetail("dotnet", exeName, false, null, true, timeoutSeconds * 1000L, "", "wait_error:${sanitizeDiagnosticText(t.message, 80)}")
                }
            val success = ffmpegDetail.ok && dotnetDetail.ok
            val summary = if (success) {
                "ffmpegOk=true, dotnetOk=true"
            } else {
                listOf(ffmpegDetail, dotnetDetail).joinToString("; ") { it.formatCompact() }
            }
            val diagnostics = "${ffmpegDetail.formatDetailed()}\n${dotnetDetail.formatDetailed()}"
            SmokeResult(success, ffmpegDetail.ok, dotnetDetail.ok, summary, ffmpegDetail, dotnetDetail, diagnostics)
        } finally {
            pool.shutdownNow()
        }
    }

    private val DEFAULT_COMMAND_RUNNER = CommandRunner { cmd, envMap, workingDir, timeoutSeconds ->
        val startNs = System.nanoTime()
        val captured = StringBuilder()
        var proc: Process? = null
        try {
            val pb = ProcessBuilder(cmd)
            if (workingDir.isDirectory) {
                pb.directory(workingDir)
            }
            val pbEnv = pb.environment()
            pbEnv.clear()
            pbEnv.putAll(envMap)
            pb.redirectErrorStream(true)
            proc = pb.start()
            val p = proc
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(1024)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            synchronized(captured) {
                                val rem = 4096 - captured.length
                                if (rem > 0) {
                                    captured.append(buf, 0, minOf(n, rem))
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            reader.isDaemon = true
            reader.start()

            val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
                @Suppress("NewApi")
                p.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            } else {
                val timedOutFlag = java.util.concurrent.atomic.AtomicBoolean(false)
                val killer = Thread {
                    try {
                        Thread.sleep(timeoutSeconds * 1000L)
                        timedOutFlag.set(true)
                        p.destroy()
                    } catch (_: InterruptedException) {
                    }
                }
                killer.isDaemon = true
                killer.start()
                p.waitFor()
                killer.interrupt()
                !timedOutFlag.get()
            }
            if (!finished) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
                    @Suppress("NewApi")
                    p.destroyForcibly()
                } else {
                    p.destroy()
                }
            }
            runCatching { reader.join(500L) }
            val outText = synchronized(captured) { captured.toString() }
            val elapsedMs = maxOf(0L, (System.nanoTime() - startNs) / 1_000_000L)
            if (!finished) {
                CommandResult(null, true, elapsedMs, outText)
            } else {
                CommandResult(p.exitValue(), false, elapsedMs, outText)
            }
        } catch (t: Throwable) {
            runCatching { proc?.destroy() }
            val elapsedMs = maxOf(0L, (System.nanoTime() - startNs) / 1_000_000L)
            val msg = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "Smoke check launch failed for ${File(cmd.firstOrNull().orEmpty()).name}: $msg")
            CommandResult(null, false, elapsedMs, synchronized(captured) { captured.toString() }, msg)
        }
    }
}
