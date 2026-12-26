package com.fishbowl.app.install

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.fishbowl.app.core.AppPaths
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.PushbackInputStream
import java.io.SequenceInputStream
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.Vector
import java.util.zip.GZIPInputStream

enum class ArchiveFormat(val extension: String) {
    XZ("xz"),
    GZIP("gz")
}

data class ExtractionResult(
    val format: ArchiveFormat,
    val entryCount: Int,
    val extractedBytes: Long,
    val sha256Hex: String
)

/**
 * Streaming TAR.XZ / TAR.GZ archive reader, Zip-Slip validator, and SHA-256 verifier.
 * Eliminates full-archive temporary copies by streaming directly from split assets or files.
 */
object Archives {
    private const val TAG = "Archives"
    private const val IO_BUFFER_SIZE = 131072
    private const val LEGACY_TERMUX_PREFIX = "/data/data/com.termux/files/usr/"
    private const val FISHBOWL_PREFIX_DEFAULT = "/data/data/com.fishbowl.app/files/usr/"

    const val XZ_ASSET_PREFIX = "jellyfin-bootstrap.tar.xz.part_"
    const val GZ_ASSET_PREFIX = "jellyfin-bootstrap.tar.gz.part_"
    const val BUNDLE_MANIFEST_ASSET = "runtime-bundle-manifest.json"

    fun interface ProgressListener {
        fun onProgress(extractedEntries: Int, bytesReadCompressed: Long, status: String)
    }

    interface PosixOps {
        fun symlink(target: String, linkPath: String)
        fun chmod(path: String, mode: Int)
    }

    object DefaultPosixOps : PosixOps {
        override fun symlink(target: String, linkPath: String) {
            try {
                Os.symlink(target, linkPath)
            } catch (t: Throwable) {
                val osName = (System.getProperty("os.name") ?: "").lowercase(Locale.ROOT)
                if (!osName.contains("win") && Build.VERSION.SDK_INT == 0) {
                    // JVM host unit-test fallback outside Android runtime
                    val path = File(linkPath)
                    val targetPath = File(target)
                    @Suppress("NewApi")
                    Files.createSymbolicLink(path.toPath(), targetPath.toPath())
                } else {
                    throw t
                }
            }
        }

        override fun chmod(path: String, mode: Int) {
            try {
                Os.chmod(path, mode)
            } catch (_: Throwable) {
                val file = File(path)
                if ((mode and 0x40) != 0) file.setExecutable(true, false)
                if ((mode and 0x80) != 0) file.setWritable(true, true)
                if ((mode and 0x100) != 0) file.setReadable(true, true)
            }
        }
    }

    @JvmStatic
    fun detectFormat(header: ByteArray, length: Int = header.size): ArchiveFormat? {
        if (length >= 6 &&
            header[0] == 0xFD.toByte() &&
            header[1] == 0x37.toByte() &&
            header[2] == 0x7A.toByte() &&
            header[3] == 0x58.toByte() &&
            header[4] == 0x5A.toByte() &&
            header[5] == 0x00.toByte()
        ) {
            return ArchiveFormat.XZ
        }
        if (length >= 2 &&
            header[0] == 0x1F.toByte() &&
            header[1] == 0x8B.toByte()
        ) {
            return ArchiveFormat.GZIP
        }
        return null
    }

    @JvmStatic
    fun sha256Hex(file: File): String {
        FileInputStream(file).use { fis ->
            return sha256Hex(fis)
        }
    }

    @JvmStatic
    fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(IO_BUFFER_SIZE)
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            md.update(buf, 0, r)
        }
        return bytesToHex(md.digest())
    }

    @JvmStatic
    fun verifySha256(file: File, expectedHex: String): Boolean {
        val clean = normalizeHexDigest(expectedHex)
        if (clean.length != 64 || !file.isFile) return false
        return sha256Hex(file).equals(clean, ignoreCase = true)
    }

    @JvmStatic
    fun normalizeHexDigest(raw: String): String {
        val token = raw.trim().split(Regex("\\s+")).firstOrNull()?.trim().orEmpty()
        return token.removePrefix("sha256:").lowercase(Locale.ROOT)
    }

    @JvmStatic
    fun readBundledRuntimeBundle(context: Context): BundledRuntimeBundle? {
        return try {
            context.assets.open(BUNDLE_MANIFEST_ASSET).use { input ->
                val json = input.bufferedReader(Charsets.UTF_8).use { it.readText() }
                BundledRuntimeBundle.fromJson(json)
            }
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun findBundledRuntimeParts(context: Context): Pair<ArchiveFormat, List<String>>? {
        val allAssets = runCatching { context.assets.list("") }.getOrNull() ?: return null
        val xzParts = allAssets.filter { it.startsWith(XZ_ASSET_PREFIX) }.sorted()
        if (xzParts.isNotEmpty()) {
            return ArchiveFormat.XZ to xzParts
        }
        val gzParts = allAssets.filter { it.startsWith(GZ_ASSET_PREFIX) }.sorted()
        if (gzParts.isNotEmpty()) {
            return ArchiveFormat.GZIP to gzParts
        }
        return null
    }

    @JvmStatic
    @Throws(IOException::class)
    fun openAssetPartsStream(context: Context, partNames: List<String>): InputStream {
        require(partNames.isNotEmpty()) { "Asset part list must not be empty" }
        val streams = Vector<InputStream>(partNames.size)
        try {
            for (part in partNames) {
                streams.add(context.assets.open(part))
            }
            return SequenceInputStream(Collections.enumeration(streams))
        } catch (t: Throwable) {
            streams.forEach { runCatching { it.close() } }
            throw t
        }
    }

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun extractFile(
        archiveFile: File,
        destDir: File,
        expectedSha256: String? = null,
        listener: ProgressListener? = null,
        posixOps: PosixOps = DefaultPosixOps,
        preverifiedSha256: String? = null,
        compressedTotalBytes: Long = archiveFile.length(),
        isCancelled: (() -> Boolean)? = null
    ): ExtractionResult {
        if (!expectedSha256.isNullOrBlank() && preverifiedSha256 == null && !verifySha256(archiveFile, expectedSha256)) {
            throw SecurityException("SHA-256 verification failed for ${archiveFile.name}")
        }
        val effectivePreverified = preverifiedSha256 ?: expectedSha256
        BufferedInputStream(FileInputStream(archiveFile), IO_BUFFER_SIZE).use { bis ->
            return extractTarStream(
                rawInput = bis,
                destDir = destDir,
                expectedSha256 = null,
                listener = listener,
                posixOps = posixOps,
                preverifiedSha256 = effectivePreverified,
                compressedTotalBytes = compressedTotalBytes,
                isCancelled = isCancelled
            )
        }
    }

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun extractTarStream(
        rawInput: InputStream,
        destDir: File,
        expectedSha256: String? = null,
        listener: ProgressListener? = null,
        posixOps: PosixOps = DefaultPosixOps,
        preverifiedSha256: String? = null,
        compressedTotalBytes: Long = -1L,
        isCancelled: (() -> Boolean)? = null
    ): ExtractionResult {
        val destStartedEmpty = !destDir.exists() || (destDir.list()?.isEmpty() == true)
        if (!destDir.exists() && !destDir.mkdirs() && !destDir.isDirectory) {
            throw IOException("Failed to create destination directory: ${destDir.absolutePath}")
        }
        runCatching {
            destDir.setWritable(true, true)
            destDir.setExecutable(true, false)
        }

        val md = if (preverifiedSha256 == null) MessageDigest.getInstance("SHA-256") else null
        val digestOrRaw: InputStream = if (md != null) DigestInputStream(rawInput, md) else rawInput
        val counting = CountingInputStream(digestOrRaw)
        val pb = PushbackInputStream(BufferedInputStream(counting, IO_BUFFER_SIZE), 8)

        val magic = ByteArray(6)
        var readTotal = 0
        while (readTotal < 6) {
            val r = pb.read(magic, readTotal, 6 - readTotal)
            if (r < 0) break
            readTotal += r
        }
        if (readTotal > 0) {
            pb.unread(magic, 0, readTotal)
        }
        val format = detectFormat(magic, readTotal)
            ?: throw IOException("Unsupported runtime archive format (expected .tar.xz or .tar.gz)")

        val decompressed: InputStream = when (format) {
            ArchiveFormat.XZ -> XZInputStream(pb)
            ArchiveFormat.GZIP -> GZIPInputStream(pb, IO_BUFFER_SIZE)
        }

        val canonicalDest = destDir.canonicalPath
        val createdDirs = HashSet<String>(256)
        val writtenRelPaths = HashSet<String>(4096)
        var entryCount = 0
        var totalPayloadBytes = 0L
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val livePrefixWithSlash = AppPaths.prefixDir.absolutePath.trimEnd('/') + "/"
        var lastReportedBytes = 0L

        TarArchiveInputStream(BufferedInputStream(decompressed, IO_BUFFER_SIZE)).use { tarIn ->
            while (true) {
                if (isCancelled?.invoke() == true) {
                    throw InterruptedIOException("Runtime installation cancelled")
                }
                val entry: TarArchiveEntry = tarIn.nextEntry ?: break
                var name = entry.name
                while (name.startsWith("./") || name.startsWith("/")) {
                    name = if (name.startsWith("./")) name.substring(2) else name.substring(1)
                }
                while (name.endsWith("/")) {
                    name = name.substring(0, name.length - 1)
                }
                if (name.isEmpty() || name == ".") continue
                if (hasTraversalSegment(name)) {
                    throw SecurityException("Zip slip detected in archive entry: $name")
                }

                val targetFile = File(destDir, name)
                val parentFile = targetFile.parentFile
                val parentPath = parentFile?.path ?: canonicalDest
                val parentNeedsCheck = parentFile != null && !createdDirs.contains(parentPath)
                if (parentNeedsCheck || entry.isDirectory || entry.isSymbolicLink) {
                    val canonicalTarget = targetFile.canonicalPath
                    if (canonicalTarget != canonicalDest && !canonicalTarget.startsWith(canonicalDest + File.separator)) {
                        throw SecurityException("Zip slip canonical escape detected: $name")
                    }
                }

                val alreadySeen = !writtenRelPaths.add(name)
                if (entry.isDirectory) {
                    if ((!destStartedEmpty || alreadySeen) && isSymbolicLinkCompat(targetFile)) {
                        targetFile.delete()
                    }
                    if (!targetFile.exists()) {
                        targetFile.mkdirs()
                    }
                    if (createdDirs.add(targetFile.path)) {
                        runCatching {
                            targetFile.setWritable(true, true)
                            targetFile.setReadable(true, true)
                            targetFile.setExecutable(true, false)
                        }
                    }
                } else if (entry.isSymbolicLink) {
                    ensureParentWritable(targetFile, createdDirs)
                    if (!destStartedEmpty || alreadySeen || targetFile.exists()) {
                        if (targetFile.exists() || isSymbolicLinkCompat(targetFile)) {
                            deleteEntry(targetFile)
                            // Invalidate cached dir entries so subsequent writes re-verify canonical path.
                            val prefix = targetFile.path + File.separator
                            createdDirs.removeAll { it == targetFile.path || it.startsWith(prefix) }
                        }
                    }
                    var linkTarget = entry.linkName
                    if (linkTarget.startsWith(LEGACY_TERMUX_PREFIX)) {
                        linkTarget = livePrefixWithSlash + linkTarget.removePrefix(LEGACY_TERMUX_PREFIX)
                    } else if (linkTarget.startsWith(FISHBOWL_PREFIX_DEFAULT) &&
                        livePrefixWithSlash != FISHBOWL_PREFIX_DEFAULT
                    ) {
                        linkTarget = livePrefixWithSlash + linkTarget.removePrefix(FISHBOWL_PREFIX_DEFAULT)
                    }
                    if (linkTarget.isBlank()) {
                        throw IOException("Empty symlink target for $name")
                    }
                    if (!isSafeSymlinkTarget(destDir, targetFile, linkTarget, livePrefixWithSlash)) {
                        throw SecurityException("Unsafe symlink target rejected for $name -> $linkTarget")
                    }
                    runCatching {
                        posixOps.symlink(linkTarget, targetFile.absolutePath)
                    }.onFailure { err ->
                        Log.w(TAG, "Failed to create symlink $name -> $linkTarget: ${err.message}")
                    }
                } else {
                    ensureParentWritable(targetFile, createdDirs)
                    if (!destStartedEmpty || alreadySeen) {
                        if (targetFile.exists() || isSymbolicLinkCompat(targetFile)) {
                            if (!targetFile.delete()) {
                                runCatching {
                                    targetFile.setWritable(true, true)
                                    targetFile.delete()
                                }
                            }
                        }
                    }
                    // buffer is already 128KB; write straight to FileOutputStream to avoid allocating a buffer per file
                    FileOutputStream(targetFile).use { out ->
                        while (true) {
                            if (isCancelled?.invoke() == true) {
                                throw InterruptedIOException("Runtime installation cancelled")
                            }
                            val count = tarIn.read(buffer, 0, buffer.size)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            totalPayloadBytes += count
                        }
                    }
                    val safeMode = entry.mode and 0x1ED // rwxr-xr-x mask: strips setuid/setgid/sticky/world-write
                    // Skip redundant chmod syscalls on non-executable plain files; always apply execute bits
                    if (safeMode != 0 && (safeMode and 0x49) != 0) {
                        posixOps.chmod(targetFile.getAbsolutePath(), safeMode)
                    }
                }

                entryCount++
                val bytesNow = counting.bytesRead
                val byteDelta = bytesNow - lastReportedBytes
                if (listener != null && (entryCount % 100 == 0 || byteDelta >= 1_572_864L)) {
                    lastReportedBytes = bytesNow
                    val statusMsg = if (compressedTotalBytes > 0L) {
                        val mbDone = bytesNow / (1024 * 1024)
                        val mbTotal = compressedTotalBytes / (1024 * 1024)
                        "Extracting runtime ($entryCount files • $mbDone/$mbTotal MB)..."
                    } else {
                        "Extracting runtime files ($entryCount)..."
                    }
                    listener.onProgress(entryCount, bytesNow, statusMsg)
                }
            }
            if (md != null) {
                while (counting.read(buffer) != -1) {
                    if (isCancelled?.invoke() == true) {
                        throw InterruptedIOException("Runtime installation cancelled")
                    }
                }
            }
        }

        val actualSha = if (md != null) bytesToHex(md.digest()) else preverifiedSha256!!
        if (!expectedSha256.isNullOrBlank()) {
            val normalizedExpected = normalizeHexDigest(expectedSha256)
            if (!actualSha.equals(normalizedExpected, ignoreCase = true)) {
                throw SecurityException("Stream SHA-256 mismatch: expected=$normalizedExpected actual=$actualSha")
            }
        }

        return ExtractionResult(
            format = format,
            entryCount = entryCount,
            extractedBytes = totalPayloadBytes,
            sha256Hex = actualSha
        )
    }

    private fun hasTraversalSegment(path: String): Boolean {
        return path.split('/', '\\').any { it == ".." }
    }

    @JvmStatic
    fun isSafeSymlinkTarget(
        destDir: File,
        linkFile: File,
        linkTarget: String,
        allowedPrefixWithSlash: String
    ): Boolean {
        val clean = linkTarget.trim()
        if (clean.isEmpty() || clean.indexOf('\u0000') >= 0) return false
        val canonicalDest = destDir.canonicalPath
        if (clean.startsWith("/")) {
            val normalizedPosix = normalizePosixAbsolute(clean) ?: return false
            if (normalizedPosix.startsWith("/system/") ||
                normalizedPosix.startsWith("/vendor/") ||
                normalizedPosix.startsWith("/apex/")
            ) {
                return true
            }
            val allowedPosix = normalizePosixAbsolute(allowedPrefixWithSlash.replace('\\', '/'))
            val destPosix = normalizePosixAbsolute(canonicalDest.replace('\\', '/'))
            return (allowedPosix != null && (normalizedPosix == allowedPosix || normalizedPosix.startsWith("$allowedPosix/"))) ||
                (destPosix != null && (normalizedPosix == destPosix || normalizedPosix.startsWith("$destPosix/")))
        }
        val parent = linkFile.parentFile ?: destDir
        val resolved = File(parent, clean).canonicalPath
        return resolved == canonicalDest || resolved.startsWith(canonicalDest + File.separator)
    }

    private fun normalizePosixAbsolute(path: String): String? {
        if (!path.startsWith("/")) return null
        val stack = ArrayDeque<String>()
        for (part in path.split('/')) {
            when {
                part.isEmpty() || part == "." -> continue
                part == ".." -> if (stack.isNotEmpty()) stack.removeLast() else return null
                else -> stack.addLast(part)
            }
        }
        return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
    }

    private fun ensureParentWritable(file: File, createdDirs: MutableSet<String>) {
        val parent = file.parentFile ?: return
        val key = parent.path
        if (createdDirs.contains(key)) return
        if (!parent.exists()) {
            parent.mkdirs()
        }
        if (createdDirs.add(key)) {
            runCatching {
                parent.setWritable(true, true)
                parent.setExecutable(true, false)
            }
        }
    }

    @JvmStatic
    internal fun isSymbolicLinkCompat(file: File): Boolean {
        val osRes = runCatching {
            val st = Os.lstat(file.absolutePath)
            OsConstants.S_ISLNK(st.st_mode)
        }
        if (osRes.isSuccess) {
            return osRes.getOrDefault(false)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
            return runCatching {
                @Suppress("NewApi")
                Files.isSymbolicLink(file.toPath())
            }.getOrDefault(false)
        }
        return false
    }

    private fun deleteEntry(file: File) {
        if (isSymbolicLinkCompat(file)) {
            file.delete()
            return
        }
        InstallJournal.deleteRecursively(file)
    }

    private fun bytesToHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    private class CountingInputStream(private val inner: InputStream) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = inner.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = inner.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }

        override fun close() = inner.close()
    }
}
