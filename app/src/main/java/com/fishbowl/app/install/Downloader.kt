package com.fishbowl.app.install

import android.os.Build
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Resumable, SHA-256 verified HTTP archive downloader modeled after MedRAM-RAM/Aurel.
 */
class Downloader @JvmOverloads constructor(
    private val connectionFactory: (URL) -> HttpURLConnection = { url -> url.openConnection() as HttpURLConnection },
    private val sleepFn: (Long) -> Unit = { ms -> Thread.sleep(ms) }
) {
    fun interface ProgressListener {
        fun onProgress(bytesDownloaded: Long, totalBytes: Long)
    }

    data class DownloadResult(
        val file: File,
        val bytesDownloaded: Long,
        val sha256Hex: String
    )

    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
    }

    @JvmOverloads
    @Throws(IOException::class)
    fun download(
        downloadUrl: String,
        targetFile: File,
        expectedSha256: String? = null,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        baseBackoffMs: Long = DEFAULT_BACKOFF_MS,
        listener: ProgressListener? = null
    ): DownloadResult {
        cancelled = false
        requireHttpsUrl(downloadUrl)
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Cannot create download directory: ${parent.absolutePath}")
        }

        val partFile = File(parent, "${targetFile.name}.part")
        val etagFile = File(parent, "${targetFile.name}.etag")
        var lastError: IOException? = null

        for (attempt in 1..maxAttempts) {
            if (cancelled) {
                throw IOException("Download cancelled")
            }
            var conn: HttpURLConnection? = null
            try {
                val existingBytes = if (partFile.isFile) partFile.length() else 0L
                val savedEtag = if (etagFile.isFile) etagFile.readText(StandardCharsets.UTF_8).trim() else ""

                conn = connectionFactory(URL(downloadUrl)).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Fishbowl-RuntimeUpdater")
                    if (existingBytes > 0L) {
                        setRequestProperty("Range", "bytes=$existingBytes-")
                        if (savedEtag.isNotEmpty()) {
                            setRequestProperty("If-Range", savedEtag)
                        }
                    }
                }

                val code = conn.responseCode
                if (code == 416) {
                    val contentRange = conn.getHeaderField("Content-Range")
                    val remoteTotal = parseTotalFromContentRange(contentRange)
                    if (remoteTotal > 0L && existingBytes == remoteTotal) {
                        return finalizeVerifiedFile(partFile, etagFile, targetFile, expectedSha256, remoteTotal)
                    }
                    Log.w(TAG, "HTTP 416 Range Not Satisfiable (existing=$existingBytes, range=$contentRange); restarting download")
                    partFile.delete()
                    etagFile.delete()
                    continue
                }

                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    throw IOException("Unexpected HTTP status $code from $downloadUrl")
                }

                val append = (code == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L)
                val startOffset = if (append) existingBytes else 0L
                val newEtag = conn.getHeaderField("ETag")?.trim().orEmpty()
                if (newEtag.isNotEmpty()) {
                    etagFile.writeText(newEtag, StandardCharsets.UTF_8)
                } else if (!append) {
                    etagFile.delete()
                }

                val contentLen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N || Build.VERSION.SDK_INT == 0) {
                    @Suppress("NewApi")
                    conn.contentLengthLong
                } else {
                    conn.getHeaderField("Content-Length")?.toLongOrNull() ?: conn.contentLength.toLong()
                }
                val totalBytes = when {
                    append -> parseTotalFromContentRange(conn.getHeaderField("Content-Range")).let { crTotal ->
                        if (crTotal > 0L) crTotal else if (contentLen > 0L) startOffset + contentLen else -1L
                    }
                    contentLen > 0L -> contentLen
                    else -> -1L
                }

                var writtenTotal = startOffset
                BufferedInputStream(conn.inputStream, IO_BUFFER_SIZE).use { input ->
                    FileOutputStream(partFile, append).use { fos ->
                        val buf = ByteArray(IO_BUFFER_SIZE)
                        var lastReportAt = 0L
                        while (true) {
                            if (cancelled) {
                                throw IOException("Download cancelled")
                            }
                            val read = input.read(buf)
                            if (read < 0) break
                            fos.write(buf, 0, read)
                            writtenTotal += read
                            if (listener != null && (writtenTotal - lastReportAt >= PROGRESS_STEP_BYTES || (totalBytes > 0L && writtenTotal >= totalBytes))) {
                                lastReportAt = writtenTotal
                                listener.onProgress(writtenTotal, totalBytes)
                            }
                        }
                        fos.fd.sync()
                    }
                }
                listener?.onProgress(writtenTotal, totalBytes)

                if (totalBytes > 0L && writtenTotal != totalBytes) {
                    throw IOException("Truncated download: got $writtenTotal of $totalBytes bytes")
                }
                return finalizeVerifiedFile(partFile, etagFile, targetFile, expectedSha256, writtenTotal)
            } catch (sec: SecurityException) {
                // Checksum failure: delete potentially corrupted partial file and do not retry blindly on mismatch
                partFile.delete()
                etagFile.delete()
                throw IOException(sec.message ?: "SHA-256 verification failed", sec)
            } catch (ioe: IOException) {
                lastError = ioe
                if (cancelled || attempt >= maxAttempts) break
                val delay = baseBackoffMs * (1L shl minOf(attempt - 1, 4))
                Log.w(TAG, "Download attempt $attempt/$maxAttempts failed (${ioe.message}); retrying in ${delay}ms")
                runCatching { sleepFn(delay) }
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        throw lastError ?: IOException("Download failed after $maxAttempts attempts")
    }

    @Throws(IOException::class)
    fun fetchSha256Text(shaUrl: String): String {
        requireHttpsUrl(shaUrl)
        val conn = connectionFactory(URL(shaUrl))
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "Fishbowl-RuntimeUpdater")
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP $code fetching SHA-256 from $shaUrl")
            }
            val text = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val normalized = Archives.normalizeHexDigest(text)
            if (normalized.length != 64) {
                throw IOException("Invalid SHA-256 checksum content from $shaUrl")
            }
            return normalized
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun finalizeVerifiedFile(
        partFile: File,
        etagFile: File,
        targetFile: File,
        expectedSha256: String?,
        finalLength: Long
    ): DownloadResult {
        val actualSha = Archives.sha256Hex(partFile)
        if (!expectedSha256.isNullOrBlank()) {
            val expected = Archives.normalizeHexDigest(expectedSha256)
            if (expected.length != 64 || !actualSha.equals(expected, ignoreCase = true)) {
                throw SecurityException("SHA-256 mismatch: expected=$expected actual=$actualSha")
            }
        }
        if (targetFile.exists() && !targetFile.delete()) {
            throw IOException("Unable to overwrite existing download target: ${targetFile.absolutePath}")
        }
        if (!partFile.renameTo(targetFile)) {
            throw IOException("Failed to rename verified download ${partFile.name} -> ${targetFile.name}")
        }
        etagFile.delete()
        return DownloadResult(targetFile, finalLength, actualSha)
    }

    internal fun parseTotalFromContentRange(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash == header.length - 1) return -1L
        val raw = header.substring(slash + 1).trim()
        if (raw == "*") return -1L
        return raw.toLongOrNull() ?: -1L
    }

    companion object {
        private const val TAG = "Downloader"
        private const val DEFAULT_MAX_ATTEMPTS = 5
        private const val DEFAULT_BACKOFF_MS = 1_000L
        private const val IO_BUFFER_SIZE = 65_536
        private const val PROGRESS_STEP_BYTES = 262_144L // 256 KB UI throttle

        @JvmStatic
        @Throws(SecurityException::class)
        fun requireHttpsUrl(rawUrl: String) {
            val parsed = try {
                URL(rawUrl.trim())
            } catch (e: Exception) {
                throw SecurityException("Invalid runtime update URL", e)
            }
            if (!"https".equals(parsed.protocol, ignoreCase = true)) {
                throw SecurityException("Refusing non-HTTPS runtime update URL: protocol=${parsed.protocol}")
            }
        }
    }
}
