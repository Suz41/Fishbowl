package com.fishbowl.app.repair

import android.content.Context
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.fishbowl.app.MediaStorageManager
import com.fishbowl.app.StorageDriveHelper
import com.fishbowl.app.TranscodingDiagnostics
import com.fishbowl.app.core.AppPaths
import com.fishbowl.app.ui.StorageScreen
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Native MKV container inspection, stream-copy remuxing, and verification engine backed
 * strictly by Fishbowl's bundled FFmpeg and FFprobe binaries.
 * Never re-encodes by default, never overwrites originals automatically, and always cleans
 * up temporary/partial outputs on failure or cancellation.
 */
object MkvRepairEngine {

    private const val MIN_EXTRA_BUFFER_BYTES = 50L * 1024L * 1024L // 50 MB buffer
    private const val MIN_REQUIRED_FLOOR_BYTES = 64L * 1024L * 1024L
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val FFPROBE_TIMEOUT_SEC = 45L
    private const val HEALTH_SCAN_FFPROBE_TIMEOUT_SEC = 15L
    private const val MAX_REPAIR_DURATION_MINUTES = 45L
    private const val MAX_HEALTH_SCAN_DEPTH = 8
    private const val MAX_HEALTH_SCAN_FILES = 2000
    private val SUPPORTED_MEDIA_EXTENSIONS = setOf("mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "webm")

    private val activeProcess = AtomicReference<Process?>(null)
    private val cancelRequested = AtomicBoolean(false)

    data class ProgressSnapshot(
        val percent: Int, // -1 when indeterminate
        val message: String
    )

    /**
     * Pure parser/tracker for FFmpeg `-progress pipe:1` output.
     * Supports out_time_us, out_time_ms, out_time (HH:MM:SS.ffffff), total_size,
     * speed, and progress=end so broken/missing-duration MKVs never stall at 0%.
     */
    class RemuxProgressTracker(
        private val durationSeconds: Double?,
        private val sourceSizeBytes: Long
    ) {
        var outTimeSeconds: Double? = null
            private set
        var totalSizeBytes: Long = 0L
            private set
        var speed: String? = null
            private set
        var isFinalizing: Boolean = false
            private set
        private var lastPercent: Int = -1

        fun onLine(rawLine: String, fallbackOutputBytes: Long = 0L): ProgressSnapshot? {
            val line = rawLine.trim()
            if (line.isEmpty()) return null
            val eq = line.indexOf('=')
            if (eq <= 0) return null
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            when (key) {
                "out_time_us", "out_time_ms" -> {
                    val us = parseOutTimeMicros(value)
                    if (us != null) {
                        val sec = us / 1_000_000.0
                        if (outTimeSeconds == null || sec >= outTimeSeconds!!) {
                            outTimeSeconds = sec
                        }
                    }
                    return null
                }
                "out_time" -> {
                    val sec = parseOutTimeClock(value)
                    if (sec != null && (outTimeSeconds == null || sec >= outTimeSeconds!!)) {
                        outTimeSeconds = sec
                    }
                    return null
                }
                "total_size" -> {
                    val bytes = value.toLongOrNull()
                    if (bytes != null && bytes >= 0L) {
                        totalSizeBytes = maxOf(totalSizeBytes, bytes)
                    }
                    return null
                }
                "speed" -> {
                    if (value.isNotEmpty() && !value.equals("N/A", ignoreCase = true)) {
                        speed = value
                    }
                    return null
                }
                "progress" -> {
                    if (fallbackOutputBytes > totalSizeBytes) {
                        totalSizeBytes = fallbackOutputBytes
                    }
                    if (value.equals("end", ignoreCase = true)) {
                        isFinalizing = true
                        lastPercent = maxOf(lastPercent, 97)
                        return ProgressSnapshot(
                            percent = 97,
                            message = "Finalizing Matroska index (SeekHead/Cues)..."
                        )
                    }
                    return snapshot()
                }
                else -> return null
            }
        }

        fun snapshot(): ProgressSnapshot {
            if (isFinalizing) {
                return ProgressSnapshot(97, "Finalizing Matroska index (SeekHead/Cues)...")
            }
            val computedPct = when {
                durationSeconds != null && durationSeconds > 0.1 && outTimeSeconds != null && outTimeSeconds!! >= 0.0 -> {
                    ((outTimeSeconds!! / durationSeconds) * 96.0).toInt().coerceIn(0, 96)
                }
                sourceSizeBytes > 0L && totalSizeBytes > 0L -> {
                    ((totalSizeBytes.toDouble() / sourceSizeBytes.toDouble()) * 96.0).toInt().coerceIn(0, 96)
                }
                else -> -1
            }
            val effectivePct = if (computedPct >= 0) {
                maxOf(lastPercent, computedPct).also { lastPercent = it }
            } else {
                -1
            }
            val message = buildRemuxStatusMessage(
                percent = effectivePct,
                writtenBytes = totalSizeBytes,
                sourceSizeBytes = sourceSizeBytes,
                speed = speed
            )
            return ProgressSnapshot(effectivePct, message)
        }
    }

    @JvmStatic
    fun parseOutTimeMicros(raw: String?): Long? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.equals("N/A", ignoreCase = true)) return null
        val parsed = trimmed.toLongOrNull() ?: return null
        return if (parsed >= 0L) parsed else null
    }

    @JvmStatic
    fun parseOutTimeClock(raw: String?): Double? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.equals("N/A", ignoreCase = true) || trimmed.startsWith("-")) return null
        val parts = trimmed.split(':')
        if (parts.size != 3) return null
        val hours = parts[0].toLongOrNull() ?: return null
        val mins = parts[1].toLongOrNull() ?: return null
        val secs = parts[2].toDoubleOrNull() ?: return null
        if (hours < 0L || mins < 0L || secs < 0.0 || secs.isNaN() || secs.isInfinite()) return null
        return hours * 3600.0 + mins * 60.0 + secs
    }

    @JvmStatic
    fun buildRemuxStatusMessage(
        percent: Int,
        writtenBytes: Long,
        sourceSizeBytes: Long,
        speed: String?
    ): String {
        val parts = ArrayList<String>(3)
        if (writtenBytes > 0L && sourceSizeBytes > 0L) {
            parts.add("Remuxing ${formatCompactBytes(writtenBytes)} / ${formatCompactBytes(sourceSizeBytes)}")
        } else if (writtenBytes > 0L) {
            parts.add("Remuxing ${formatCompactBytes(writtenBytes)}")
        } else {
            parts.add("Remuxing stream copy")
        }
        if (!speed.isNullOrBlank()) {
            parts.add(speed.trim())
        }
        val base = parts.joinToString(" · ")
        return if (percent >= 0) "$base ($percent%)" else "$base..."
    }

    @JvmStatic
    fun formatCompactBytes(bytes: Long): String {
        if (bytes < 0L) return "0 B"
        val mb = bytes / (1024.0 * 1024.0)
        return when {
            mb >= 1024.0 -> String.format(Locale.US, "%.2f GB", mb / 1024.0)
            mb >= 1.0 -> String.format(Locale.US, "%.0f MB", mb)
            bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    @JvmStatic
    fun buildStagedSourceFromFile(file: File): StagedSource = StagedSource(
        file = file,
        displayName = file.name,
        sizeBytes = file.length(),
        isDirectPosix = true,
        isTemporaryStaging = false,
        originalUri = null
    )

    interface ProgressCallback {
        fun onStage(message: String)
        fun onProgress(percent: Int, message: String)
    }

    data class StagedSource(
        val file: File,
        val displayName: String,
        val sizeBytes: Long,
        val isDirectPosix: Boolean,
        val isTemporaryStaging: Boolean,
        val originalUri: Uri?
    )

    @JvmStatic
    fun resolveFFmpegBinary(): File {
        val fromDiag = TranscodingDiagnostics.getFFmpegExecutable()
        if (fromDiag.isFile && fromDiag.canExecute()) return fromDiag
        val prefix = AppPaths.prefixDir
        val resolved = com.fishbowl.app.core.NativeExecutables.resolveFfmpegExecutable(
            com.fishbowl.app.FishbowlApplication.getInstance(), prefix
        )
        if (resolved.isFile && resolved.canExecute()) return resolved
        return File(prefix, "bin/ffmpeg")
    }

    @JvmStatic
    fun resolveFFmpegBinary(context: Context?): File {
        val prefix = AppPaths.prefixDir
        val resolved = com.fishbowl.app.core.NativeExecutables.resolveFfmpegExecutable(context, prefix)
        if (resolved.exists()) return resolved
        return resolveFFmpegBinary()
    }

    @JvmStatic
    fun resolveFFprobeBinary(context: Context?): File {
        val prefix = AppPaths.prefixDir
        val resolved = com.fishbowl.app.core.NativeExecutables.resolveFfprobeExecutable(context, prefix)
        if (resolved.exists()) return resolved
        return resolveFFprobeBinary()
    }

    @JvmStatic
    fun resolveFFprobeBinary(): File {
        val ffmpeg = resolveFFmpegBinary()
        val sibling = ffmpeg.parentFile?.let { File(it, "ffprobe") }
        if (sibling != null && sibling.isFile && sibling.canExecute()) return sibling
        val prefix = AppPaths.prefixDir
        val resolved = com.fishbowl.app.core.NativeExecutables.resolveFfprobeExecutable(
            com.fishbowl.app.FishbowlApplication.getInstance(), prefix
        )
        if (resolved.isFile && resolved.canExecute()) return resolved
        return File(prefix, "bin/ffprobe")
    }

    private fun buildLibraryPathEnv(): String {
        val prefix = AppPaths.prefixDir
        val libDir = File(prefix, "lib").absolutePath
        val ffmpegLibDir = File(prefix, "opt/jellyfin/lib").absolutePath
        return "$libDir:$ffmpegLibDir"
    }

    @JvmStatic
    fun cancelActiveOperation() {
        cancelRequested.set(true)
        val proc = activeProcess.getAndSet(null)
        if (proc != null) {
            try {
                proc.destroy()
                if (!waitForCompat(proc, 1500L)) {
                    destroyForciblyCompat(proc)
                }
            } catch (_: Throwable) {
                try {
                    destroyForciblyCompat(proc)
                } catch (_: Throwable) {}
            }
        }
    }

    private fun waitForCompat(proc: Process, timeoutMs: Long): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                proc.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                try {
                    Thread.sleep(50L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return try {
            proc.exitValue()
            true
        } catch (_: IllegalThreadStateException) {
            false
        }
    }

    private fun destroyForciblyCompat(proc: Process) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            proc.destroyForcibly()
        } else {
            proc.destroy()
        }
    }

    @JvmStatic
    fun resetCancelFlag() {
        cancelRequested.set(false)
    }

    @JvmStatic
    fun isCancelled(): Boolean = cancelRequested.get()

    @JvmStatic
    fun checkFreeStorage(targetDir: File, inputSizeBytes: Long, includeStagingCopy: Boolean = false): StorageCheckResult {
        val multiplier = if (includeStagingCopy) 2.15 else 1.15
        val computed = (inputSizeBytes.coerceAtLeast(0L) * multiplier).toLong() + MIN_EXTRA_BUFFER_BYTES
        val required = maxOf(computed, MIN_REQUIRED_FLOOR_BYTES)
        val probeDir = findExistingParent(targetDir) ?: targetDir
        val available = try {
            val stat = StatFs(probeDir.absolutePath)
            stat.availableBytes
        } catch (_: Throwable) {
            probeDir.usableSpace
        }
        return if (available >= required) {
            StorageCheckResult(true, available, required, "Sufficient free storage available.")
        } else {
            val availMb = available / (1024L * 1024L)
            val reqMb = required / (1024L * 1024L)
            StorageCheckResult(
                false,
                available,
                required,
                "Insufficient free storage: ${availMb} MB available, approximately ${reqMb} MB required."
            )
        }
    }

    private fun findExistingParent(dir: File): File? {
        var cur: File? = dir
        while (cur != null && !cur.exists()) {
            cur = cur.parentFile
        }
        return cur
    }

    @JvmStatic
    fun buildRemuxCommand(
        ffmpegPath: String,
        inputPath: String,
        outputPath: String,
        inspection: MkvInspectionReport?,
        mode: RemuxMode
    ): List<String> {
        val cmd = ArrayList<String>()
        cmd.add(ffmpegPath)
        cmd.add("-hide_banner")
        cmd.add("-nostdin")
        cmd.add("-y")
        if (mode == RemuxMode.SAFE_GENPTS_SKIP_DATA || inspection?.hasTimestampWarning == true) {
            cmd.add("-fflags")
            cmd.add("+genpts")
        }
        cmd.add("-i")
        cmd.add(inputPath)

        if (mode == RemuxMode.SAFE_GENPTS_SKIP_DATA || (inspection != null && inspection.otherStreams.isNotEmpty())) {
            // Explicitly map supported Matroska stream categories and omit unsupported data streams.
            cmd.add("-map")
            cmd.add("0:v?")
            cmd.add("-map")
            cmd.add("0:a?")
            cmd.add("-map")
            cmd.add("0:s?")
            cmd.add("-map")
            cmd.add("0:t?")
        } else {
            cmd.add("-map")
            cmd.add("0")
        }

        cmd.add("-c")
        cmd.add("copy")
        cmd.add("-map_metadata")
        cmd.add("0")
        cmd.add("-map_chapters")
        cmd.add("0")

        // Ensure valid Matroska SeekHead & Cues layout for Android's MatroskaKeyframeExtractor.
        val sizeBytes = inspection?.sizeBytes ?: 0L
        if (mode == RemuxMode.CUES_TO_FRONT) {
            cmd.add("-cues_to_front")
            cmd.add("1")
        } else if (sizeBytes >= 1024L * 1024L) {
            cmd.add("-reserve_index_space")
            cmd.add("200k")
        }

        cmd.add("-progress")
        cmd.add("pipe:1")
        cmd.add("-nostats")
        cmd.add(outputPath)
        return cmd
    }

    @JvmStatic
    fun choosePreferredTempDir(context: Context, source: StagedSource): File {
        val base = context.getExternalFilesDir("mkv_repair_tmp")
            ?: File(context.cacheDir, "mkv_repair_tmp")
        if (!base.exists()) base.mkdirs()
        return base
    }

    @JvmStatic
    fun resolveOrStageUri(
        context: Context,
        uri: Uri,
        callback: ProgressCallback? = null
    ): Result<StagedSource> {
        val displayName = queryDisplayName(context, uri) ?: "selected.mkv"
        val queriedSize = queryFileSize(context, uri)

        val directPath = tryResolveDirectPath(context, uri)
        if (directPath != null) {
            val f = File(directPath)
            if (f.exists() && f.isFile && f.canRead()) {
                return Result.success(
                    StagedSource(
                        file = f,
                        displayName = f.name,
                        sizeBytes = f.length(),
                        isDirectPosix = true,
                        isTemporaryStaging = false,
                        originalUri = uri
                    )
                )
            }
        }

        val stagingDir = File(context.cacheDir, "mkv_repair_staging").apply { mkdirs() }
        val space = checkFreeStorage(stagingDir, queriedSize.coerceAtLeast(0L), includeStagingCopy = true)
        if (!space.enoughSpace) {
            return Result.failure(IllegalStateException(space.message))
        }

        val safeName = sanitizeFileName(displayName)
        val stagedFile = File(stagingDir, "src_${System.currentTimeMillis()}_$safeName")
        callback?.onStage("Staging file for FFmpeg inspection...")

        return try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return Result.failure(IllegalStateException("Unable to open selected file stream."))
            var written = 0L
            var lastPct = -1
            var lastEmitMs = 0L
            input.use { ins ->
                FileOutputStream(stagedFile).use { outs ->
                    val buf = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        if (cancelRequested.get()) {
                            throw InterruptedException("Cancelled by user.")
                        }
                        val read = ins.read(buf)
                        if (read <= 0) break
                        outs.write(buf, 0, read)
                        written += read
                        val nowMs = System.currentTimeMillis()
                        if (queriedSize > 0L) {
                            val pct = ((written * 100L) / queriedSize).toInt().coerceIn(0, 100)
                            if (pct != lastPct || nowMs - lastEmitMs >= 450L) {
                                lastPct = pct
                                lastEmitMs = nowMs
                                callback?.onProgress(
                                    pct,
                                    "Staging ${formatCompactBytes(written)} / ${formatCompactBytes(queriedSize)} ($pct%)"
                                )
                            }
                        } else if (nowMs - lastEmitMs >= 450L) {
                            lastEmitMs = nowMs
                            callback?.onProgress(-1, "Staging ${formatCompactBytes(written)}...")
                        }
                    }
                    outs.flush()
                }
            }
            if (written <= 0L) {
                safeDelete(stagedFile)
                return Result.failure(IllegalStateException("Selected file is empty."))
            }
            Result.success(
                StagedSource(
                    file = stagedFile,
                    displayName = displayName,
                    sizeBytes = stagedFile.length(),
                    isDirectPosix = false,
                    isTemporaryStaging = true,
                    originalUri = uri
                )
            )
        } catch (ie: InterruptedException) {
            safeDelete(stagedFile)
            Result.failure(ie)
        } catch (t: Throwable) {
            safeDelete(stagedFile)
            Result.failure(IllegalStateException("Could not read selected file: ${t.message ?: t.javaClass.simpleName}"))
        }
    }

    @JvmStatic
    @JvmOverloads
    fun inspectFile(
        file: File,
        displayName: String = file.name,
        timeoutSec: Long = FFPROBE_TIMEOUT_SEC
    ): MkvInspectionReport {
        val seekHead = MatroskaSeekHeadInspector.inspect(file)
        if (isCancelled()) {
            return MkvInspectionReport(
                displayName = displayName,
                sourcePath = file.absolutePath,
                sizeBytes = file.length(),
                durationSeconds = null,
                formatName = null,
                bitRate = null,
                seekHeadReport = seekHead,
                warnings = seekHead.issues,
                errorMessage = "Cancelled by user."
            )
        }
        val ffprobe = resolveFFprobeBinary()
        if (!ffprobe.exists() || !ffprobe.canExecute()) {
            return MkvInspectionReport(
                displayName = displayName,
                sourcePath = file.absolutePath,
                sizeBytes = file.length(),
                durationSeconds = null,
                formatName = null,
                bitRate = null,
                seekHeadReport = seekHead,
                warnings = seekHead.issues,
                errorMessage = "Bundled FFprobe binary is missing or not executable."
            )
        }

        val cmd = listOf(
            ffprobe.absolutePath,
            "-v", "warning",
            "-print_format", "json",
            "-show_format",
            "-show_streams",
            "-show_chapters",
            "-show_error",
            file.absolutePath
        )
        val stdoutBuf = StringBuilder()
        val stderrBuf = StringBuilder()
        val exitCode = try {
            val pb = ProcessBuilder(cmd)
            pb.environment()["LD_LIBRARY_PATH"] = buildLibraryPathEnv()
            val proc = pb.start()
            activeProcess.set(proc)
            val errThread = Thread {
                try {
                    BufferedReader(InputStreamReader(proc.errorStream)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            if (stderrBuf.length < 16_384) stderrBuf.append(line).append('\n')
                        }
                    }
                } catch (_: Throwable) {}
            }.apply { isDaemon = true; start() }

            BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                var line: String?
                while (br.readLine().also { line = it } != null) {
                    stdoutBuf.append(line).append('\n')
                }
            }
            val finished = waitForCompat(proc, timeoutSec * 1000L)
            if (!finished) {
                destroyForciblyCompat(proc)
                activeProcess.compareAndSet(proc, null)
                return MkvInspectionReport(
                    displayName = displayName,
                    sourcePath = file.absolutePath,
                    sizeBytes = file.length(),
                    durationSeconds = null,
                    formatName = null,
                    bitRate = null,
                    seekHeadReport = seekHead,
                    warnings = seekHead.issues,
                    errorMessage = "Inspection timed out while reading the container."
                )
            }
            errThread.join(1500L)
            activeProcess.compareAndSet(proc, null)
            if (isCancelled()) {
                return MkvInspectionReport(
                    displayName = displayName,
                    sourcePath = file.absolutePath,
                    sizeBytes = file.length(),
                    durationSeconds = null,
                    formatName = null,
                    bitRate = null,
                    seekHeadReport = seekHead,
                    warnings = seekHead.issues,
                    errorMessage = "Cancelled by user."
                )
            }
            proc.exitValue()
        } catch (t: Throwable) {
            activeProcess.set(null)
            return MkvInspectionReport(
                displayName = displayName,
                sourcePath = file.absolutePath,
                sizeBytes = file.length(),
                durationSeconds = null,
                formatName = null,
                bitRate = null,
                seekHeadReport = seekHead,
                warnings = seekHead.issues,
                errorMessage = "Unable to run FFprobe: ${t.message ?: t.javaClass.simpleName}"
            )
        }

        val warnings = ArrayList<String>(seekHead.issues)
        stderrBuf.toString().lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(12)
            .forEach { line ->
                if (warnings.none { it.equals(line, ignoreCase = true) }) {
                    warnings.add(line)
                }
            }

        val rawJson = stdoutBuf.toString().trim()
        if (exitCode != 0 && rawJson.isEmpty()) {
            return MkvInspectionReport(
                displayName = displayName,
                sourcePath = file.absolutePath,
                sizeBytes = file.length(),
                durationSeconds = null,
                formatName = null,
                bitRate = null,
                seekHeadReport = seekHead,
                warnings = warnings,
                errorMessage = mapFfErrorToFriendlyMessage(exitCode, stderrBuf.toString(), timedOut = false)
            )
        }

        return parseFfprobeJson(rawJson, displayName, file.absolutePath, file.length(), seekHead, warnings)
    }

    @JvmStatic
    fun parseFfprobeJson(
        rawJson: String,
        displayName: String,
        sourcePath: String,
        sizeBytes: Long,
        seekHead: MatroskaSeekHeadInspector.SeekHeadReport,
        baseWarnings: List<String>
    ): MkvInspectionReport {
        val warnings = ArrayList<String>(baseWarnings)
        return try {
            val root = if (rawJson.isBlank()) JSONObject() else JSONObject(rawJson)
            root.optJSONObject("error")?.let { errObj ->
                val msg = errObj.optString("string", "").trim()
                if (msg.isNotEmpty()) {
                    return MkvInspectionReport(
                        displayName = displayName,
                        sourcePath = sourcePath,
                        sizeBytes = sizeBytes,
                        durationSeconds = null,
                        formatName = null,
                        bitRate = null,
                        seekHeadReport = seekHead,
                        warnings = warnings,
                        errorMessage = "File could not be parsed by FFprobe: $msg"
                    )
                }
            }

            val fmt = root.optJSONObject("format")
            val formatName = fmt?.optString("format_name", "")?.trim()?.takeIf { it.isNotEmpty() }
            val durationSec = fmt?.optString("duration", "")?.toDoubleOrNull()?.takeIf { it > 0.0 }
            val bitRate = fmt?.optString("bit_rate", "")?.toLongOrNull()?.takeIf { it > 0L }
            val metadata = LinkedHashMap<String, String>()
            fmt?.optJSONObject("tags")?.let { tags ->
                val keys = tags.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = tags.optString(k, "").trim()
                    if (v.isNotEmpty() && metadata.size < 16) {
                        metadata[k] = v
                    }
                }
            }

            val videos = ArrayList<MkvStreamSummary>()
            val audios = ArrayList<MkvStreamSummary>()
            val subtitles = ArrayList<MkvStreamSummary>()
            val attachments = ArrayList<MkvStreamSummary>()
            val others = ArrayList<MkvStreamSummary>()

            val streams = root.optJSONArray("streams")
            if (streams != null) {
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    val idx = s.optInt("index", i)
                    val type = s.optString("codec_type", "unknown").lowercase(Locale.ROOT)
                    val codec = s.optString("codec_name", "unknown").trim().ifEmpty { "unknown" }
                    val tags = s.optJSONObject("tags")
                    val disp = s.optJSONObject("disposition")
                    val lang = tags?.optString("language", "")?.trim()?.takeIf { it.isNotEmpty() }
                    val title = tags?.optString("title", "")?.trim()?.takeIf { it.isNotEmpty() }
                    val fileName = tags?.optString("filename", "")?.trim()?.takeIf { it.isNotEmpty() }
                    val mime = tags?.optString("mimetype", "")?.trim()?.takeIf { it.isNotEmpty() }
                    val bits = s.optString("bits_per_raw_sample", "").toIntOrNull()
                        ?: s.optString("bits_per_sample", "").toIntOrNull()
                            ?.takeIf { it > 0 }
                    val summary = MkvStreamSummary(
                        index = idx,
                        type = type,
                        codec = codec,
                        codecLongName = s.optString("codec_long_name", "").trim().takeIf { it.isNotEmpty() },
                        profile = s.optString("profile", "").trim().takeIf { it.isNotEmpty() },
                        language = lang,
                        title = title,
                        width = if (s.has("width")) s.optInt("width").takeIf { it > 0 } else null,
                        height = if (s.has("height")) s.optInt("height").takeIf { it > 0 } else null,
                        bitDepth = bits?.takeIf { it > 0 },
                        channels = if (s.has("channels")) s.optInt("channels").takeIf { it > 0 } else null,
                        channelLayout = s.optString("channel_layout", "").trim().takeIf { it.isNotEmpty() },
                        sampleRate = s.optString("sample_rate", "").toIntOrNull()?.takeIf { it > 0 },
                        isDefault = disp?.optInt("default", 0) == 1,
                        isForced = disp?.optInt("forced", 0) == 1,
                        attachmentFileName = fileName,
                        attachmentMimeType = mime
                    )
                    when (type) {
                        "video" -> videos.add(summary)
                        "audio" -> audios.add(summary)
                        "subtitle" -> subtitles.add(summary)
                        "attachment" -> attachments.add(summary)
                        else -> others.add(summary)
                    }
                }
            }

            if (others.isNotEmpty()) {
                warnings.add("Contains ${others.size} unsupported or non-standard data stream(s); fallback remux will skip them safely.")
            }
            if (formatName != null && !formatName.contains("matroska", ignoreCase = true) && !formatName.contains("webm", ignoreCase = true)) {
                warnings.add("Reported container format is \"$formatName\" rather than standard Matroska (MKV).")
            }

            val chaptersCount = root.optJSONArray("chapters")?.length() ?: 0
            MkvInspectionReport(
                displayName = displayName,
                sourcePath = sourcePath,
                sizeBytes = sizeBytes,
                durationSeconds = durationSec,
                formatName = formatName,
                bitRate = bitRate,
                metadata = metadata,
                videoStreams = videos,
                audioStreams = audios,
                subtitleStreams = subtitles,
                attachmentStreams = attachments,
                otherStreams = others,
                chapterCount = chaptersCount,
                seekHeadReport = seekHead,
                warnings = warnings
            )
        } catch (t: Throwable) {
            MkvInspectionReport(
                displayName = displayName,
                sourcePath = sourcePath,
                sizeBytes = sizeBytes,
                durationSeconds = null,
                formatName = null,
                bitRate = null,
                seekHeadReport = seekHead,
                warnings = warnings,
                errorMessage = "Could not interpret FFprobe output: ${t.message ?: t.javaClass.simpleName}"
            )
        }
    }

    @JvmStatic
    fun repairFile(
        context: Context,
        source: StagedSource,
        before: MkvInspectionReport,
        callback: ProgressCallback? = null
    ): MkvRepairResult {
        resetCancelFlag()
        if (!before.isValid) {
            return MkvRepairResult(
                success = false,
                inspectionBefore = before,
                errorMessage = before.errorMessage ?: "Selected file is not a valid Matroska/MKV container."
            )
        }
        val ffmpeg = resolveFFmpegBinary(context)
        if (!ffmpeg.exists() || !ffmpeg.canExecute()) {
            return MkvRepairResult(
                success = false,
                inspectionBefore = before,
                errorMessage = "Bundled FFmpeg binary is missing or not executable."
            )
        }

        val tempDir = choosePreferredTempDir(context, source)
        val space = checkFreeStorage(tempDir, before.sizeBytes, includeStagingCopy = false)
        if (!space.enoughSpace) {
            return MkvRepairResult(
                success = false,
                inspectionBefore = before,
                errorMessage = space.message
            )
        }

        val modesToTry = if (before.otherStreams.isNotEmpty() || before.hasTimestampWarning) {
            listOf(RemuxMode.SAFE_GENPTS_SKIP_DATA, RemuxMode.CUES_TO_FRONT)
        } else {
            listOf(RemuxMode.BASELINE, RemuxMode.CUES_TO_FRONT)
        }

        var lastError: String? = null
        var lastVerification: MkvRepairVerification? = null
        var lastAfter: MkvInspectionReport? = null

        for ((attemptIdx, mode) in modesToTry.withIndex()) {
            if (isCancelled()) {
                return MkvRepairResult(
                    success = false,
                    inspectionBefore = before,
                    errorMessage = "Repair cancelled. No files were changed."
                )
            }

            val baseName = sanitizeFileName(source.displayName).removeSuffix(".mkv").removeSuffix(".MKV")
            val tempOut = File(tempDir, ".repair_${System.currentTimeMillis()}_${baseName}.tmp.mkv")
            val stageLabel = when (mode) {
                RemuxMode.BASELINE -> "Remuxing container (stream copy)..."
                RemuxMode.CUES_TO_FRONT -> "Retrying remux with Cues moved to front..."
                RemuxMode.SAFE_GENPTS_SKIP_DATA -> "Remuxing with safe timestamps (skipping unsupported data streams)..."
            }
            callback?.onStage(stageLabel)
            callback?.onProgress(if (attemptIdx == 0) 0 else 5, stageLabel)

            val cmd = buildRemuxCommand(
                ffmpegPath = ffmpeg.absolutePath,
                inputPath = source.file.absolutePath,
                outputPath = tempOut.absolutePath,
                inspection = before,
                mode = mode
            )
            val runRes = executeFfmpegRemux(cmd, before.durationSeconds, source.sizeBytes, tempOut, callback)
            if (isCancelled()) {
                safeDelete(tempOut)
                return MkvRepairResult(
                    success = false,
                    inspectionBefore = before,
                    errorMessage = "Repair cancelled. Partial output removed."
                )
            }
            if (!runRes.first || !tempOut.exists() || tempOut.length() <= 0L) {
                safeDelete(tempOut)
                lastError = runRes.second
                continue
            }

            callback?.onStage("Verifying repaired MKV with FFprobe and SeekHead check...")
            callback?.onProgress(98, "Verifying repaired output...")
            val after = inspectFile(tempOut, source.displayName)
            val verification = verifyRepair(before, after, tempOut)
            lastAfter = after
            lastVerification = verification

            val skippedNote = if (before.otherStreams.isNotEmpty() && mode == RemuxMode.SAFE_GENPTS_SKIP_DATA) {
                "Skipped ${before.otherStreams.size} unsupported data stream(s) during stream copy."
            } else {
                null
            }

            if (verification.passed) {
                callback?.onProgress(100, "Repair verified.")
                return MkvRepairResult(
                    success = true,
                    tempOutputFile = tempOut,
                    inspectionBefore = before,
                    inspectionAfter = after,
                    verification = verification,
                    usedMode = mode,
                    skippedStreamsNote = skippedNote
                )
            }

            // Failed verification (e.g. SeekHead still invalid or missing streams); discard temp file and try fallback if any.
            safeDelete(tempOut)
            lastError = verification.failureReason ?: "Verification failed after remuxing."
        }

        return MkvRepairResult(
            success = false,
            inspectionBefore = before,
            inspectionAfter = lastAfter,
            verification = lastVerification,
            errorMessage = lastError ?: "Container remux could not repair the MKV SeekHead structure."
        )
    }

    private fun executeFfmpegRemux(
        cmd: List<String>,
        durationSeconds: Double?,
        sourceSizeBytes: Long,
        outputFile: File,
        callback: ProgressCallback?
    ): Pair<Boolean, String> {
        val stderrBuf = StringBuilder()
        val tracker = RemuxProgressTracker(durationSeconds, sourceSizeBytes)
        var lastEmittedPct = Int.MIN_VALUE
        var lastEmitTimeMs = 0L
        return try {
            val pb = ProcessBuilder(cmd)
            pb.environment()["LD_LIBRARY_PATH"] = buildLibraryPathEnv()
            val proc = pb.start()
            activeProcess.set(proc)

            val errThread = Thread {
                try {
                    BufferedReader(InputStreamReader(proc.errorStream)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            if (stderrBuf.length < 24_576) stderrBuf.append(line).append('\n')
                        }
                    }
                } catch (_: Throwable) {}
            }.apply { isDaemon = true; start() }

            BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                var line: String?
                while (br.readLine().also { line = it } != null) {
                    if (isCancelled()) break
                    val text = line ?: continue
                    val outLen = try {
                        if (outputFile.exists()) outputFile.length() else 0L
                    } catch (_: Throwable) {
                        0L
                    }
                    val snap = tracker.onLine(text, outLen)
                    if (snap != null) {
                        val nowMs = System.currentTimeMillis()
                        val pctChanged = snap.percent != lastEmittedPct
                        val shouldEmit = pctChanged || nowMs - lastEmitTimeMs >= 450L || snap.percent == 97
                        if (shouldEmit) {
                            lastEmittedPct = snap.percent
                            lastEmitTimeMs = nowMs
                            callback?.onProgress(snap.percent, snap.message)
                        }
                    }
                }
            }

            if (isCancelled()) {
                cancelActiveOperation()
                return false to "Cancelled by user."
            }

            val finished = waitForCompat(proc, MAX_REPAIR_DURATION_MINUTES * 60_000L)
            if (!finished) {
                destroyForciblyCompat(proc)
                activeProcess.compareAndSet(proc, null)
                return false to mapFfErrorToFriendlyMessage(-1, stderrBuf.toString(), timedOut = true)
            }
            errThread.join(2000L)
            activeProcess.compareAndSet(proc, null)
            val exitCode = proc.exitValue()
            if (exitCode == 0) {
                true to ""
            } else {
                false to mapFfErrorToFriendlyMessage(exitCode, stderrBuf.toString(), timedOut = false)
            }
        } catch (t: Throwable) {
            activeProcess.set(null)
            false to mapFfErrorToFriendlyMessage(-1, t.message ?: "", timedOut = false)
        }
    }

    @JvmStatic
    fun verifyRepair(
        before: MkvInspectionReport,
        after: MkvInspectionReport,
        outputFile: File
    ): MkvRepairVerification {
        val discrepancies = ArrayList<String>()
        val warnings = ArrayList<String>()

        if (!outputFile.exists() || outputFile.length() <= 0L) {
            return MkvRepairVerification(
                passed = false,
                seekHeadHealthy = false,
                streamsPreserved = false,
                originalVideoCount = before.videoStreams.size,
                repairedVideoCount = 0,
                originalAudioCount = before.audioStreams.size,
                repairedAudioCount = 0,
                originalSubtitleCount = before.subtitleStreams.size,
                repairedSubtitleCount = 0,
                originalAttachmentCount = before.attachmentStreams.size,
                repairedAttachmentCount = 0,
                originalSizeBytes = before.sizeBytes,
                repairedSizeBytes = 0L,
                durationDeltaSeconds = null,
                failureReason = "Repaired output file was not created or is empty."
            )
        }

        if (!after.errorMessage.isNullOrBlank()) {
            return MkvRepairVerification(
                passed = false,
                seekHeadHealthy = after.seekHeadReport.isHealthy,
                streamsPreserved = false,
                originalVideoCount = before.videoStreams.size,
                repairedVideoCount = after.videoStreams.size,
                originalAudioCount = before.audioStreams.size,
                repairedAudioCount = after.audioStreams.size,
                originalSubtitleCount = before.subtitleStreams.size,
                repairedSubtitleCount = after.subtitleStreams.size,
                originalAttachmentCount = before.attachmentStreams.size,
                repairedAttachmentCount = after.attachmentStreams.size,
                originalSizeBytes = before.sizeBytes,
                repairedSizeBytes = outputFile.length(),
                durationDeltaSeconds = null,
                failureReason = "Verification inspection failed: ${after.errorMessage}"
            )
        }

        if (before.videoStreams.size != after.videoStreams.size) {
            discrepancies.add("Video stream count changed (${before.videoStreams.size} -> ${after.videoStreams.size}).")
        } else {
            val origV = before.videoStreams.map { it.codec.lowercase(Locale.ROOT) }
            val newV = after.videoStreams.map { it.codec.lowercase(Locale.ROOT) }
            if (origV != newV) {
                discrepancies.add("Video codec changed ($origV -> $newV).")
            }
        }

        if (before.audioStreams.size != after.audioStreams.size) {
            discrepancies.add("Audio stream count changed (${before.audioStreams.size} -> ${after.audioStreams.size}).")
        } else {
            val origA = before.audioStreams.map { it.codec.lowercase(Locale.ROOT) }
            val newA = after.audioStreams.map { it.codec.lowercase(Locale.ROOT) }
            if (origA != newA) {
                discrepancies.add("Audio codec changed ($origA -> $newA).")
            }
        }

        if (before.subtitleStreams.size != after.subtitleStreams.size) {
            discrepancies.add("Subtitle stream count changed (${before.subtitleStreams.size} -> ${after.subtitleStreams.size}).")
        }
        if (before.attachmentStreams.size != after.attachmentStreams.size) {
            discrepancies.add("Attachment count changed (${before.attachmentStreams.size} -> ${after.attachmentStreams.size}).")
        }

        val durationDelta = if (before.durationSeconds != null && after.durationSeconds != null) {
            kotlin.math.abs(after.durationSeconds - before.durationSeconds)
        } else {
            null
        }
        if (durationDelta != null && durationDelta > 2.5) {
            warnings.add(String.format(Locale.US, "Duration shifted by %.1fs after remux.", durationDelta))
        }

        val seekHealthy = after.seekHeadReport.isHealthy
        val streamsPreserved = discrepancies.isEmpty()

        val failureReason = when {
            !seekHealthy -> {
                val detail = after.seekHeadReport.issues.joinToString(" ").ifBlank {
                    "SeekHead structure could not be verified as healthy."
                }
                "Remux completed, but the MKV SeekHead structure is still invalid: $detail"
            }
            !streamsPreserved -> discrepancies.joinToString(" ")
            else -> null
        }

        return MkvRepairVerification(
            passed = failureReason == null,
            seekHeadHealthy = seekHealthy,
            streamsPreserved = streamsPreserved,
            originalVideoCount = before.videoStreams.size,
            repairedVideoCount = after.videoStreams.size,
            originalAudioCount = before.audioStreams.size,
            repairedAudioCount = after.audioStreams.size,
            originalSubtitleCount = before.subtitleStreams.size,
            repairedSubtitleCount = after.subtitleStreams.size,
            originalAttachmentCount = before.attachmentStreams.size,
            repairedAttachmentCount = after.attachmentStreams.size,
            originalSizeBytes = before.sizeBytes,
            repairedSizeBytes = outputFile.length(),
            durationDeltaSeconds = durationDelta,
            discrepancies = discrepancies,
            warnings = warnings,
            failureReason = failureReason
        )
    }

    @JvmStatic
    fun mapFfErrorToFriendlyMessage(exitCode: Int, stderr: String, timedOut: Boolean): String {
        if (timedOut) {
            return "FFmpeg timed out while processing this file. Try freeing storage or closing background apps."
        }
        val lower = stderr.lowercase(Locale.ROOT)
        return when {
            lower.contains("no space left on device") ->
                "Insufficient storage space to complete the MKV remux."
            lower.contains("permission denied") ->
                "Fishbowl does not have permission to read or write the selected file location."
            lower.contains("invalid data found when processing input") ->
                "The selected file is corrupted or not a valid Matroska (MKV) stream."
            lower.contains("could not find codec parameters") ->
                "Could not identify stream parameters inside this file. It may be truncated or damaged."
            lower.contains("moov atom not found") ->
                "This file appears to be an incomplete MP4/MOV rather than an MKV container."
            lower.contains("cannot allocate memory") ->
                "Not enough memory available to remux this file right now."
            lower.contains("muxer does not support") || lower.contains("unsupported codec") ->
                "The file contains a stream format that cannot be stream-copied cleanly into MKV."
            lower.contains("no such file or directory") ->
                "The selected input file could not be accessed."
            else ->
                "FFmpeg stream copy failed (code $exitCode). The original file was not modified."
        }
    }

    @JvmStatic
    fun saveRepairedCopyAlongside(context: Context, source: StagedSource, tempOutput: File): Result<File> {
        if (!tempOutput.exists() || tempOutput.length() <= 0L) {
            return Result.failure(IllegalStateException("Repaired file is missing."))
        }
        if (!source.isDirectPosix) {
            return Result.failure(IllegalStateException("Use the Save As picker for this Storage Access Framework location."))
        }
        val parent = source.file.parentFile
            ?: return Result.failure(IllegalStateException("Cannot determine output directory."))
        val target = buildUniqueRepairedFile(parent, source.file.name)
        return try {
            copyFileVerified(tempOutput, target)
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf("video/x-matroska"), null)
            Result.success(target)
        } catch (t: Throwable) {
            safeDelete(target)
            Result.failure(IllegalStateException("Failed to save repaired copy: ${t.message ?: t.javaClass.simpleName}"))
        }
    }

    @JvmStatic
    fun saveRepairedCopyToUri(context: Context, targetUri: Uri, tempOutput: File): Result<Unit> {
        if (!tempOutput.exists() || tempOutput.length() <= 0L) {
            return Result.failure(IllegalStateException("Repaired file is missing."))
        }
        return try {
            val out = context.contentResolver.openOutputStream(targetUri, "w")
                ?: return Result.failure(IllegalStateException("Selected destination cannot be written."))
            var written = 0L
            out.use { os ->
                FileInputStream(tempOutput).use { ins ->
                    val buf = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val r = ins.read(buf)
                        if (r <= 0) break
                        os.write(buf, 0, r)
                        written += r
                    }
                    os.flush()
                }
            }
            if (written != tempOutput.length()) {
                return Result.failure(IllegalStateException("Written size mismatch while saving repaired copy."))
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(IllegalStateException("Could not write repaired copy: ${t.message ?: t.javaClass.simpleName}"))
        }
    }

    @JvmStatic
    fun replaceOriginalConfirmed(context: Context, source: StagedSource, tempOutput: File): Result<Unit> {
        if (!tempOutput.exists() || tempOutput.length() <= 0L) {
            return Result.failure(IllegalStateException("Verified repaired file is missing."))
        }
        if (source.isDirectPosix) {
            val orig = source.file
            val parent = orig.parentFile
                ?: return Result.failure(IllegalStateException("Original directory unavailable."))
            val space = checkFreeStorage(parent, tempOutput.length(), includeStagingCopy = false)
            if (!space.enoughSpace) {
                return Result.failure(IllegalStateException(space.message))
            }
            val stagedDest = File(parent, ".fishbowl_replace_${System.currentTimeMillis()}_${orig.name}")
            val backup = File(parent, ".fishbowl_backup_${System.currentTimeMillis()}_${orig.name}")
            return try {
                copyFileVerified(tempOutput, stagedDest)
                if (!orig.renameTo(backup)) {
                    safeDelete(stagedDest)
                    return Result.failure(IllegalStateException("Unable to back up original file before replacing."))
                }
                if (!stagedDest.renameTo(orig)) {
                    backup.renameTo(orig)
                    safeDelete(stagedDest)
                    return Result.failure(IllegalStateException("Unable to swap repaired file into place; original restored."))
                }
                safeDelete(backup)
                MediaScannerConnection.scanFile(context, arrayOf(orig.absolutePath), arrayOf("video/x-matroska"), null)
                Result.success(Unit)
            } catch (t: Throwable) {
                if (backup.exists() && !orig.exists()) {
                    backup.renameTo(orig)
                }
                safeDelete(stagedDest)
                Result.failure(IllegalStateException("Replace failed; original kept intact: ${t.message ?: t.javaClass.simpleName}"))
            }
        }

        val uri = source.originalUri
            ?: return Result.failure(IllegalStateException("Original file URI is unavailable."))
        return saveRepairedCopyToUri(context, uri, tempOutput)
    }

    @JvmStatic
    fun buildUniqueRepairedFile(parentDir: File, originalName: String): File {
        val dot = originalName.lastIndexOf('.')
        val stem = if (dot > 0) originalName.substring(0, dot) else originalName
        val ext = if (dot > 0) originalName.substring(dot) else ".mkv"
        var candidate = File(parentDir, "${stem}_repaired$ext")
        var counter = 2
        while (candidate.exists() && counter < 100) {
            candidate = File(parentDir, "${stem}_repaired_$counter$ext")
            counter++
        }
        return candidate
    }

    @JvmStatic
    fun classifyLibraryHealth(
        file: File,
        extension: String,
        relativePath: String,
        category: String,
        seekHead: MatroskaSeekHeadInspector.SeekHeadReport?,
        inspection: MkvInspectionReport?
    ): LibraryFileHealthItem {
        val extLower = extension.lowercase(Locale.ROOT)
        val isMkv = extLower == "mkv"
        val size = file.length()

        if (!file.exists() || size <= 0L) {
            return LibraryFileHealthItem(
                file = file,
                displayName = file.name,
                relativePath = relativePath,
                category = category,
                sizeBytes = size,
                extension = extLower,
                status = LibraryHealthStatus.BROKEN,
                issueSummary = "0-byte empty file",
                seekHeadHealthy = if (isMkv) false else null,
                canRepairContainer = false,
                inspectionReport = inspection
            )
        }
        if (inspection == null) {
            return LibraryFileHealthItem(
                file = file,
                displayName = file.name,
                relativePath = relativePath,
                category = category,
                sizeBytes = size,
                extension = extLower,
                status = LibraryHealthStatus.BROKEN,
                issueSummary = "Could not inspect file",
                seekHeadHealthy = if (isMkv) false else null,
                canRepairContainer = false
            )
        }
        if (!inspection.errorMessage.isNullOrBlank()) {
            return LibraryFileHealthItem(
                file = file,
                displayName = file.name,
                relativePath = relativePath,
                category = category,
                sizeBytes = size,
                extension = extLower,
                status = LibraryHealthStatus.BROKEN,
                issueSummary = inspection.errorMessage,
                seekHeadHealthy = if (isMkv) seekHead?.isHealthy == true else null,
                canRepairContainer = false,
                inspectionReport = inspection
            )
        }
        if (isMkv && seekHead != null && !seekHead.isMatroska) {
            return LibraryFileHealthItem(
                file = file,
                displayName = file.name,
                relativePath = relativePath,
                category = category,
                sizeBytes = size,
                extension = extLower,
                status = LibraryHealthStatus.BROKEN,
                issueSummary = "Not a valid Matroska/MKV container",
                seekHeadHealthy = false,
                canRepairContainer = false,
                inspectionReport = inspection
            )
        }
        if (inspection.videoStreams.isEmpty() && inspection.audioStreams.isEmpty()) {
            return LibraryFileHealthItem(
                file = file,
                displayName = file.name,
                relativePath = relativePath,
                category = category,
                sizeBytes = size,
                extension = extLower,
                status = LibraryHealthStatus.BROKEN,
                issueSummary = "No video or audio streams found",
                seekHeadHealthy = if (isMkv) seekHead?.isHealthy == true else null,
                canRepairContainer = false,
                inspectionReport = inspection
            )
        }
        if (isMkv && seekHead != null && !seekHead.isHealthy) {
            val issueText = seekHead.issues.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: "SeekHead or Cues index needs repair"
            return LibraryFileHealthItem(
                file = file,
                displayName = file.name,
                relativePath = relativePath,
                category = category,
                sizeBytes = size,
                extension = extLower,
                status = LibraryHealthStatus.WARNING,
                issueSummary = issueText,
                seekHeadHealthy = false,
                canRepairContainer = true,
                inspectionReport = inspection
            )
        }
        if (inspection.hasTimestampWarning) {
            return LibraryFileHealthItem(
                file = file,
                displayName = file.name,
                relativePath = relativePath,
                category = category,
                sizeBytes = size,
                extension = extLower,
                status = LibraryHealthStatus.WARNING,
                issueSummary = "Timestamp or duration warning",
                seekHeadHealthy = if (isMkv) true else null,
                canRepairContainer = isMkv,
                inspectionReport = inspection
            )
        }
        if (isMkv && inspection.otherStreams.isNotEmpty()) {
            return LibraryFileHealthItem(
                file = file,
                displayName = file.name,
                relativePath = relativePath,
                category = category,
                sizeBytes = size,
                extension = extLower,
                status = LibraryHealthStatus.WARNING,
                issueSummary = "${inspection.otherStreams.size} unsupported data stream(s)",
                seekHeadHealthy = true,
                canRepairContainer = true,
                inspectionReport = inspection
            )
        }

        val primaryVideo = inspection.videoStreams.firstOrNull()
        val detail = if (primaryVideo != null) {
            val res = if (primaryVideo.height != null) "${primaryVideo.height}p" else null
            listOfNotNull(
                if (isMkv) "SeekHead OK" else "Readable",
                primaryVideo.codec.uppercase(Locale.ROOT),
                res
            ).joinToString(" · ")
        } else {
            if (isMkv) "SeekHead & audio OK" else "Container & streams OK"
        }
        return LibraryFileHealthItem(
            file = file,
            displayName = file.name,
            relativePath = relativePath,
            category = category,
            sizeBytes = size,
            extension = extLower,
            status = LibraryHealthStatus.HEALTHY,
            issueSummary = detail,
            seekHeadHealthy = if (isMkv) true else null,
            canRepairContainer = false,
            inspectionReport = inspection
        )
    }

    @JvmStatic
    fun scanLibraryHealth(
        context: Context,
        callback: ProgressCallback? = null
    ): LibraryHealthReport {
        resetCancelFlag()
        callback?.onProgress(-1, "Discovering library media files...")

        val roots = collectLibraryRoots(context)
        val discovered = ArrayList<Triple<File, String, String>>() // file, category, relativePath
        val seenCanonical = LinkedHashSet<String>()

        for ((rootDir, category) in roots) {
            if (isCancelled()) break
            val rootCanonical = try {
                rootDir.canonicalPath
            } catch (_: Throwable) {
                rootDir.absolutePath
            }
            collectMediaFilesRecursive(
                dir = rootDir,
                rootCanonical = rootCanonical,
                category = category,
                depth = 0,
                seenCanonical = seenCanonical,
                out = discovered
            )
        }

        discovered.sortWith(compareBy({ it.second }, { it.third.lowercase(Locale.ROOT) }))

        val scannedRoots = roots.map { it.first.absolutePath }
        val items = ArrayList<LibraryFileHealthItem>(discovered.size)
        var healthy = 0
        var warning = 0
        var broken = 0
        val total = discovered.size

        if (total == 0) {
            return LibraryHealthReport(
                scannedAtMs = System.currentTimeMillis(),
                totalFiles = 0,
                healthyCount = 0,
                warningCount = 0,
                brokenCount = 0,
                items = emptyList(),
                scannedRoots = scannedRoots,
                cancelled = isCancelled()
            )
        }

        for ((idx, entry) in discovered.withIndex()) {
            if (isCancelled()) break
            val (file, category, relPath) = entry
            val pct = ((idx * 100) / total).coerceIn(0, 99)
            callback?.onProgress(pct, "Checking ${idx + 1}/$total: ${file.name}")

            val ext = file.extension.lowercase(Locale.ROOT)
            val item = when {
                !file.exists() || file.length() <= 0L -> classifyLibraryHealth(
                    file, ext, relPath, category, null, null
                )
                !file.canRead() -> LibraryFileHealthItem(
                    file = file,
                    displayName = file.name,
                    relativePath = relPath,
                    category = category,
                    sizeBytes = file.length(),
                    extension = ext,
                    status = LibraryHealthStatus.BROKEN,
                    issueSummary = "Unreadable file (permission denied)",
                    seekHeadHealthy = if (ext == "mkv") false else null,
                    canRepairContainer = false
                )
                else -> {
                    val report = inspectFile(file, file.name, timeoutSec = HEALTH_SCAN_FFPROBE_TIMEOUT_SEC)
                    if (isCancelled()) break
                    classifyLibraryHealth(file, ext, relPath, category, report.seekHeadReport, report)
                }
            }
            items.add(item)
            when (item.status) {
                LibraryHealthStatus.HEALTHY -> healthy++
                LibraryHealthStatus.WARNING -> warning++
                LibraryHealthStatus.BROKEN -> broken++
            }
        }

        // Show broken first, then warnings, then healthy.
        items.sortWith(compareBy({
            when (it.status) {
                LibraryHealthStatus.BROKEN -> 0
                LibraryHealthStatus.WARNING -> 1
                LibraryHealthStatus.HEALTHY -> 2
            }
        }, { it.category }, { it.displayName.lowercase(Locale.ROOT) }))

        val wasCancelled = isCancelled()
        return LibraryHealthReport(
            scannedAtMs = System.currentTimeMillis(),
            totalFiles = items.size,
            healthyCount = healthy,
            warningCount = warning,
            brokenCount = broken,
            items = items,
            scannedRoots = scannedRoots,
            cancelled = wasCancelled
        )
    }

    private fun collectLibraryRoots(context: Context): List<Pair<File, String>> {
        val result = ArrayList<Pair<File, String>>()
        val seen = LinkedHashSet<String>()

        fun addRoot(dir: File?, label: String) {
            if (dir == null || !dir.exists() || !dir.isDirectory || StorageScreen.isSymbolicLink(dir)) return
            val canonical = try {
                dir.canonicalPath
            } catch (_: Throwable) {
                dir.absolutePath
            }
            if (seen.any { canonical.equals(it, ignoreCase = true) || canonical.startsWith("$it/") }) {
                return
            }
            // Remove any previously added child dir if this parent covers it? Keep Movies/TV distinct unless exact.
            seen.add(canonical)
            result.add(dir to label)
        }

        try {
            val mgr = MediaStorageManager.getInstance(context)
            addRoot(mgr.moviesDir, "Movies")
            addRoot(mgr.tvDir, "TV Series")
        } catch (_: Throwable) {}

        try {
            val prefs = context.getSharedPreferences("fishbowl_storage", Context.MODE_PRIVATE)
            val saved = prefs.getStringSet("saved_folders", emptySet()) ?: emptySet()
            for (raw in saved) {
                val norm = StorageDriveHelper.normalizeStoragePath(raw)
                if (norm.isBlank()) continue
                addRoot(File(norm), "Saved")
            }
        } catch (_: Throwable) {}

        return result
    }

    private fun collectMediaFilesRecursive(
        dir: File,
        rootCanonical: String,
        category: String,
        depth: Int,
        seenCanonical: MutableSet<String>,
        out: MutableList<Triple<File, String, String>>
    ) {
        if (depth > MAX_HEALTH_SCAN_DEPTH || out.size >= MAX_HEALTH_SCAN_FILES || isCancelled()) return
        if (!dir.exists() || !dir.isDirectory || StorageScreen.isSymbolicLink(dir)) return
        val children = try {
            dir.listFiles()
        } catch (_: Throwable) {
            null
        } ?: return

        for (child in children) {
            if (isCancelled() || out.size >= MAX_HEALTH_SCAN_FILES) return
            val name = child.name
            if (name.startsWith(".") || StorageScreen.isSymbolicLink(child)) continue
            if (child.isDirectory) {
                collectMediaFilesRecursive(child, rootCanonical, category, depth + 1, seenCanonical, out)
            } else if (child.isFile) {
                val lower = name.lowercase(Locale.ROOT)
                if (lower.endsWith(".tmp") || lower.endsWith(".part") || lower.contains(".fishbowl_")) continue
                val ext = child.extension.lowercase(Locale.ROOT)
                if (ext !in SUPPORTED_MEDIA_EXTENSIONS) continue
                val canonical = try {
                    child.canonicalPath
                } catch (_: Throwable) {
                    child.absolutePath
                }
                if (!seenCanonical.add(canonical.lowercase(Locale.ROOT))) continue
                val rel = if (canonical.startsWith(rootCanonical) && canonical.length > rootCanonical.length + 1) {
                    canonical.substring(rootCanonical.length + 1)
                } else {
                    child.name
                }
                out.add(Triple(child, category, rel))
            }
        }
    }

    @JvmStatic
    fun safeDelete(file: File?) {
        if (file == null) return
        try {
            if (file.exists()) file.delete()
        } catch (_: Throwable) {}
    }

    private fun copyFileVerified(src: File, dst: File) {
        var copied = 0L
        FileInputStream(src).use { ins ->
            FileOutputStream(dst).use { os ->
                val buf = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val r = ins.read(buf)
                    if (r <= 0) break
                    os.write(buf, 0, r)
                    copied += r
                }
                os.flush()
            }
        }
        if (copied != src.length() || dst.length() != src.length()) {
            safeDelete(dst)
            throw IllegalStateException("File size verification failed after copy.")
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return cleaned.ifEmpty { "video.mkv" }
    }

    private fun tryResolveDirectPath(context: Context, uri: Uri): String? {
        if ("file".equals(uri.scheme, ignoreCase = true)) {
            return uri.path?.let { StorageDriveHelper.normalizeStoragePath(it) }
        }
        try {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                val authority = uri.authority
                val docId = DocumentsContract.getDocumentId(uri)
                if ("com.android.externalstorage.documents".equals(authority, ignoreCase = true) && docId != null) {
                    val parts = docId.split(":", limit = 2)
                    if (parts.size == 2) {
                        val type = parts[0]
                        val rel = parts[1]
                        return if ("primary".equals(type, ignoreCase = true)) {
                            StorageDriveHelper.normalizeStoragePath("/storage/emulated/0/$rel")
                        } else {
                            StorageDriveHelper.normalizeStoragePath("/storage/$type/$rel")
                        }
                    }
                }
            }
        } catch (_: Throwable) {}
        return null
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        var cursor: Cursor? = null
        return try {
            cursor = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                cursor?.close()
            } catch (_: Throwable) {}
        }
    }

    private fun queryFileSize(context: Context, uri: Uri): Long {
        var cursor: Cursor? = null
        return try {
            cursor = context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else 0L
            } else {
                0L
            }
        } catch (_: Throwable) {
            0L
        } finally {
            try {
                cursor?.close()
            } catch (_: Throwable) {}
        }
    }
}
