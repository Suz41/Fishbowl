package com.fishbowl.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import com.fishbowl.app.jellyfin.JellyfinApiClient
import com.fishbowl.app.core.HostMaintenance
import com.fishbowl.app.core.HostResourcePolicy
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ExecutorService

/**
 * Memory-bounded and disk-backed poster/artwork cache for Fishbowl HomeScreen.
 *
 * Keys include the item ID + artwork tag so Jellyfin artwork updates naturally bust
 * stale bitmaps, and [invalidateItem] explicitly purges all cached variants of an item.
 */
object HomeImageCache {

    private const val DISK_CACHE_DIR = "home_posters"
    private const val MAX_DISK_BYTES = 24L * 1024L * 1024L
    private const val MAX_MEM_KB = 6 * 1024

    private val mainHandler = Handler(Looper.getMainLooper())
    private val diskLock = Any()

    private val memoryCache: LruCache<String, Bitmap> by lazy {
        val maxKb = minOf(MAX_MEM_KB, (Runtime.getRuntime().maxMemory() / 1024L / 16L).toInt().coerceAtLeast(1024))
        object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int {
                return ((value.allocationByteCount.toLong() + 1023L) / 1024L).toInt().coerceAtLeast(1)
            }
        }
    }

    @JvmStatic
    fun buildCacheKey(itemId: String, tag: String?, reqWidth: Int, reqHeight: Int, variant: String = "primary"): String {
        val safeId = itemId.ifBlank { "unknown" }
        val safeTag = tag?.takeIf { it.isNotBlank() } ?: "notag"
        return "${safeId}_${variant}_${safeTag}_${reqWidth}x${reqHeight}"
    }

    @JvmStatic
    fun getFromMemory(key: String): Bitmap? = memoryCache.get(key)

    @JvmStatic
    fun invalidateItem(context: Context?, itemId: String) {
        val safeId = itemId.trim()
        if (safeId.isEmpty()) return

        val snapshot = memoryCache.snapshot()
        for (k in snapshot.keys) {
            if (k.startsWith("${safeId}_")) {
                memoryCache.remove(k)
            }
        }

        if (context == null) return
        synchronized(diskLock) {
            val dir = File(context.cacheDir, DISK_CACHE_DIR)
            if (dir.isDirectory) {
                val prefix = sanitizePrefix(safeId) + "_"
                dir.listFiles()?.forEach { file ->
                    if (file.name.startsWith(prefix)) {
                        try {
                            file.delete()
                        } catch (_: Throwable) {}
                    }
                }
            }
        }
    }

    @JvmStatic
    fun clearMemory() {
        memoryCache.evictAll()
    }

    private fun cacheIfAllowed(key: String, bitmap: Bitmap) {
        if (!HostMaintenance.underPressure() && !bitmap.isRecycled) memoryCache.put(key, bitmap)
    }

    @JvmStatic
    @JvmOverloads
    fun loadImageIntoView(
        context: Context,
        executor: ExecutorService,
        imageView: ImageView,
        itemId: String,
        endpointOrUrl: String,
        tag: String?,
        reqWidthPx: Int,
        reqHeightPx: Int,
        variant: String = "primary",
        allowNetwork: Boolean = true,
        fallbackItemId: String? = null,
        fallbackEndpointOrUrl: String? = null,
        fallbackTag: String? = null
    ) {
        val key = buildCacheKey(itemId, tag, reqWidthPx, reqHeightPx, variant)
        imageView.tag = key

        val cached = memoryCache.get(key)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            return
        }

        imageView.setImageDrawable(null)
        executor.execute {
            var bmp = loadOrFetchBitmap(context, itemId, endpointOrUrl, key, reqWidthPx, reqHeightPx, allowNetwork)
            if (bmp == null && !fallbackItemId.isNullOrBlank() && !fallbackEndpointOrUrl.isNullOrBlank()) {
                val fbKey = buildCacheKey(fallbackItemId, fallbackTag, reqWidthPx, reqHeightPx, "${variant}_fb")
                bmp = loadOrFetchBitmap(context, fallbackItemId, fallbackEndpointOrUrl, fbKey, reqWidthPx, reqHeightPx, allowNetwork)
            }
            mainHandler.post {
                if (imageView.tag == key) {
                    if (bmp != null && !bmp.isRecycled) {
                        imageView.setImageBitmap(bmp)
                    } else {
                        imageView.setImageDrawable(null)
                    }
                }
            }
        }
    }

    @JvmStatic
    fun loadPreviewIntoView(
        context: Context,
        executor: ExecutorService,
        imageView: ImageView,
        itemId: String,
        imageUrl: String,
        reqWidthPx: Int,
        reqHeightPx: Int
    ) {
        val urlHash = sha256Hex(imageUrl).take(16)
        loadImageIntoView(
            context = context,
            executor = executor,
            imageView = imageView,
            itemId = itemId,
            endpointOrUrl = imageUrl,
            tag = urlHash,
            reqWidthPx = reqWidthPx,
            reqHeightPx = reqHeightPx,
            variant = "preview"
        )
    }

    /**
     * Synchronously loads a cached (or newly fetched) artwork bitmap for background
     * notification rendering. Uses a memory + disk cache keyed by item ID + tag so
     * repeated 10s polls never re-download the same poster.
     */
    @JvmStatic
    @JvmOverloads
    fun loadOrFetchPosterSync(
        context: Context,
        itemId: String,
        tag: String?,
        targetSizePx: Int = 192
    ): Bitmap? {
        if (itemId.isBlank()) return null
        val key = buildCacheKey(itemId, tag, targetSizePx, targetSizePx, "notif")
        memoryCache.get(key)?.let { if (!it.isRecycled) return it }
        val endpoint = JellyfinApiClient.buildPrimaryImageEndpoint(itemId, tag, targetSizePx * 2)
        // Store only the final square under the notification key. Never recycle a shared source.
        val rawKey = buildCacheKey(itemId, tag, targetSizePx, targetSizePx, "notif_raw")
        val raw = loadOrFetchBitmap(context, itemId, endpoint, rawKey, targetSizePx, targetSizePx,
            allowNetwork = true, cacheDecoded = false) ?: return null
        return cropTopBiasedSquare(raw, targetSizePx).also { square ->
            if (square !== raw && memoryCache.get(rawKey) == null && !raw.isRecycled) {
                raw.recycle()
            }
            cacheIfAllowed(key, square)
        }
    }

    /**
     * Synchronously loads a crisp portrait artwork bitmap (uncropped aspect ratio, bounded
     * to [reqWidthPx] x [reqHeightPx]) for custom RemoteViews notification cards.
     */
    @JvmStatic
    @JvmOverloads
    fun loadOrFetchPosterPortraitSync(
        context: Context,
        itemId: String,
        tag: String?,
        reqWidthPx: Int = 200,
        reqHeightPx: Int = 300
    ): Bitmap? {
        if (itemId.isBlank()) return null
        val key = buildCacheKey(itemId, tag, reqWidthPx, reqHeightPx, "notif_port")
        memoryCache.get(key)?.let { if (!it.isRecycled) return it }
        val endpoint = JellyfinApiClient.buildPrimaryImageEndpoint(itemId, tag, reqHeightPx * 2)
        return loadOrFetchBitmap(context, itemId, endpoint, key, reqWidthPx, reqHeightPx, allowNetwork = true)
    }

    private fun cropTopBiasedSquare(src: Bitmap, sizePx: Int): Bitmap {
        return try {
            val w = src.width
            val h = src.height
            if (w <= 0 || h <= 0) return src
            val side = minOf(w, h)
            val x = (w - side) / 2
            val y = ((h - side) * 0.25f).toInt().coerceIn(0, h - side)
            val cropped = Bitmap.createBitmap(src, x, y, side, side)
            if (side == sizePx) cropped
            else Bitmap.createScaledBitmap(cropped, sizePx, sizePx, true).also {
                if (it !== cropped && cropped !== src) cropped.recycle()
            }
        } catch (_: Throwable) {
            src
        }
    }

    private fun loadOrFetchBitmap(
        context: Context,
        itemId: String,
        endpointOrUrl: String,
        key: String,
        reqWidthPx: Int,
        reqHeightPx: Int,
        allowNetwork: Boolean,
        cacheDecoded: Boolean = true
    ): Bitmap? {
        memoryCache.get(key)?.let { if (!it.isRecycled) return it }

        val cacheFile = resolveDiskFile(context, itemId, key)
        synchronized(diskLock) {
            if (cacheFile.isFile && cacheFile.length() > 0L) {
                val decoded = decodeSampledFile(cacheFile, reqWidthPx, reqHeightPx)
                if (decoded != null) {
                    cacheFile.setLastModified(System.currentTimeMillis())
                    if (cacheDecoded) cacheIfAllowed(key, decoded)
                    return decoded
                } else {
                    cacheFile.delete()
                }
            }
        }

        if (!allowNetwork) return null

        val res = JellyfinApiClient.downloadImageBytes(context, endpointOrUrl)
        val bytes = res.data
        if (!res.success || bytes == null || bytes.isEmpty()) {
            return null
        }

        val decoded = decodeSampledBytes(bytes, reqWidthPx, reqHeightPx) ?: return null
        if (cacheDecoded) cacheIfAllowed(key, decoded)

        synchronized(diskLock) {
            try {
                cacheFile.parentFile?.mkdirs()
                FileOutputStream(cacheFile).use { fos ->
                    fos.write(bytes)
                }
                pruneDiskCacheLocked(cacheFile.parentFile)
            } catch (_: Throwable) {}
        }
        return decoded
    }

    private fun resolveDiskFile(context: Context, itemId: String, key: String): File {
        val dir = File(context.cacheDir, DISK_CACHE_DIR)
        val prefix = sanitizePrefix(itemId)
        val hash = sha256Hex(key).take(24)
        return File(dir, "${prefix}_${hash}.img")
    }

    private fun decodeSampledBytes(bytes: ByteArray, reqWidth: Int, reqHeight: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: OutOfMemoryError) {
            clearMemory()
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeSampledFile(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: OutOfMemoryError) {
            clearMemory()
            null
        } catch (_: Throwable) {
            null
        }
    }

    internal fun calculateInSampleSize(srcWidth: Int, srcHeight: Int, reqWidth: Int, reqHeight: Int): Int =
        HostResourcePolicy.artworkSampleSize(srcWidth, srcHeight, reqWidth, reqHeight)

    private fun pruneDiskCacheLocked(dir: File?) {
        if (dir == null || !dir.isDirectory) return
        val files = dir.listFiles() ?: return
        var totalBytes = files.sumOf { it.length() }
        if (totalBytes <= MAX_DISK_BYTES) return
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (totalBytes <= MAX_DISK_BYTES) break
            val len = f.length()
            if (f.delete()) {
                totalBytes -= len
            }
        }
    }

    private fun sanitizePrefix(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9_-]"), "")
        return cleaned.ifEmpty { "item" }.take(40)
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                if (v < 16) append('0')
                append(Integer.toHexString(v))
            }
        }
    }
}
