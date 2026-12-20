package com.fishbowl.app.ui

import android.content.Context
import android.util.Log
import com.fishbowl.app.jellyfin.JellyfinApiClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * Lightweight atomic snapshot of the last successful Jellyfin homepage library response
 * so Movies, TV Series, watched ticks, cached posters, and media codec details remain
 * viewable even when the Jellyfin server is stopped.
 */
object HomeLibrarySnapshotCache {

    private const val TAG = "HomeLibrarySnapshot"
    private const val SNAPSHOT_FILE = "home_library_snapshot.json"
    private val IO_LOCK = Any()

    data class Snapshot(
        val movies: List<JellyfinApiClient.HomeMediaItem> = emptyList(),
        val series: List<JellyfinApiClient.HomeMediaItem> = emptyList(),
        val hasMovies: Boolean = false,
        val hasSeries: Boolean = false,
        val updatedAtMs: Long = 0L
    )

    @JvmStatic
    fun load(context: Context?): Snapshot {
        if (context == null) return Snapshot()
        synchronized(IO_LOCK) {
            val file = File(context.applicationContext.filesDir, SNAPSHOT_FILE)
            if (!file.isFile || file.length() <= 0L) return Snapshot()
            return try {
                val raw = file.readText(StandardCharsets.UTF_8)
                val root = JSONObject(raw)
                val hasMovies = root.has("movies") && !root.isNull("movies")
                val hasSeries = root.has("series") && !root.isNull("series")
                val movies = if (hasMovies) parseItemArray(root.optJSONArray("movies")) else emptyList()
                val series = if (hasSeries) parseItemArray(root.optJSONArray("series")) else emptyList()
                Snapshot(
                    movies = movies,
                    series = series,
                    hasMovies = hasMovies,
                    hasSeries = hasSeries,
                    updatedAtMs = root.optLong("updatedAtMs", 0L)
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to read library snapshot: ${t.message}")
                Snapshot()
            }
        }
    }

    @JvmStatic
    fun savePartial(
        context: Context?,
        movies: List<JellyfinApiClient.HomeMediaItem>? = null,
        series: List<JellyfinApiClient.HomeMediaItem>? = null
    ) {
        if (context == null || (movies == null && series == null)) return
        synchronized(IO_LOCK) {
            val appCtx = context.applicationContext
            val existing = loadLocked(appCtx)
            val root = JSONObject().apply {
                put("updatedAtMs", System.currentTimeMillis())
                val finalMovies = movies ?: if (existing.hasMovies) existing.movies else null
                val finalSeries = series ?: if (existing.hasSeries) existing.series else null
                if (finalMovies != null) {
                    put("movies", serializeItemArray(finalMovies))
                }
                if (finalSeries != null) {
                    put("series", serializeItemArray(finalSeries))
                }
            }
            writeAtomically(File(appCtx.filesDir, SNAPSHOT_FILE), root.toString())
        }
    }

    @JvmStatic
    fun clear(context: Context?) {
        if (context == null) return
        synchronized(IO_LOCK) {
            try {
                File(context.applicationContext.filesDir, SNAPSHOT_FILE).delete()
            } catch (_: Throwable) {}
        }
    }

    private fun loadLocked(appCtx: Context): Snapshot {
        val file = File(appCtx.filesDir, SNAPSHOT_FILE)
        if (!file.isFile || file.length() <= 0L) return Snapshot()
        return try {
            val root = JSONObject(file.readText(StandardCharsets.UTF_8))
            val hasMovies = root.has("movies") && !root.isNull("movies")
            val hasSeries = root.has("series") && !root.isNull("series")
            Snapshot(
                movies = if (hasMovies) parseItemArray(root.optJSONArray("movies")) else emptyList(),
                series = if (hasSeries) parseItemArray(root.optJSONArray("series")) else emptyList(),
                hasMovies = hasMovies,
                hasSeries = hasSeries,
                updatedAtMs = root.optLong("updatedAtMs", 0L)
            )
        } catch (_: Throwable) {
            Snapshot()
        }
    }

    private fun writeAtomically(target: File, json: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            target.parentFile?.mkdirs()
            FileOutputStream(tmp).use { fos ->
                fos.write(json.toByteArray(StandardCharsets.UTF_8))
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: Throwable) {}
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to persist library snapshot: ${t.message}")
            try {
                if (tmp.exists()) tmp.delete()
            } catch (_: Throwable) {}
        }
    }

    private fun serializeItemArray(items: List<JellyfinApiClient.HomeMediaItem>): JSONArray {
        val arr = JSONArray()
        for (item in items) {
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("name", item.name)
                put("type", item.type)
                item.productionYear?.let { put("productionYear", it) }
                item.runTimeTicks?.let { put("runTimeTicks", it) }
                item.path?.let { put("path", it) }
                item.primaryImageTag?.let { put("primaryImageTag", it) }
                item.primaryImageAspectRatio?.let { put("primaryImageAspectRatio", it) }
                item.dateCreated?.let { put("dateCreated", it) }
                item.childCount?.let { put("childCount", it) }
                item.recursiveItemCount?.let { put("recursiveItemCount", it) }
                item.container?.let { put("container", it) }
                item.sampleEpisodeLabel?.let { put("sampleEpisodeLabel", it) }
                put("played", item.played)
                if (item.mediaSources.isNotEmpty()) {
                    put("mediaSources", serializeSources(item.mediaSources))
                }
            })
        }
        return arr
    }

    private fun serializeSources(sources: List<JellyfinApiClient.MediaSourceInfo>): JSONArray {
        val arr = JSONArray()
        for (src in sources) {
            arr.put(JSONObject().apply {
                src.container?.let { put("container", it) }
                src.path?.let { put("path", it) }
                src.sizeBytes?.let { put("sizeBytes", it) }
                src.bitrate?.let { put("bitrate", it) }
                src.runTimeTicks?.let { put("runTimeTicks", it) }
                if (src.streams.isNotEmpty()) {
                    put("streams", serializeStreams(src.streams))
                }
            })
        }
        return arr
    }

    private fun serializeStreams(streams: List<JellyfinApiClient.MediaStreamInfo>): JSONArray {
        val arr = JSONArray()
        for (s in streams) {
            arr.put(JSONObject().apply {
                put("type", s.type)
                s.codec?.let { put("codec", it) }
                s.profile?.let { put("profile", it) }
                s.language?.let { put("language", it) }
                s.title?.let { put("title", it) }
                s.displayTitle?.let { put("displayTitle", it) }
                s.width?.let { put("width", it) }
                s.height?.let { put("height", it) }
                s.bitDepth?.let { put("bitDepth", it) }
                s.videoRange?.let { put("videoRange", it) }
                s.videoRangeType?.let { put("videoRangeType", it) }
                s.frameRate?.let { put("frameRate", it) }
                s.bitRate?.let { put("bitRate", it) }
                s.channels?.let { put("channels", it) }
                s.channelLayout?.let { put("channelLayout", it) }
                s.sampleRate?.let { put("sampleRate", it) }
                put("isDefault", s.isDefault)
                put("isForced", s.isForced)
                put("isExternal", s.isExternal)
            })
        }
        return arr
    }

    private fun parseItemArray(arr: JSONArray?): List<JellyfinApiClient.HomeMediaItem> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<JellyfinApiClient.HomeMediaItem>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            val name = obj.optString("name", "").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            out.add(
                JellyfinApiClient.HomeMediaItem(
                    id = id,
                    name = name,
                    type = obj.optString("type", ""),
                    productionYear = if (obj.has("productionYear") && !obj.isNull("productionYear")) obj.optInt("productionYear") else null,
                    runTimeTicks = if (obj.has("runTimeTicks") && !obj.isNull("runTimeTicks")) obj.optLong("runTimeTicks") else null,
                    path = obj.optString("path", "").takeIf { it.isNotEmpty() },
                    primaryImageTag = obj.optString("primaryImageTag", "").takeIf { it.isNotEmpty() },
                    primaryImageAspectRatio = if (obj.has("primaryImageAspectRatio") && !obj.isNull("primaryImageAspectRatio")) obj.optDouble("primaryImageAspectRatio") else null,
                    dateCreated = obj.optString("dateCreated", "").takeIf { it.isNotEmpty() },
                    childCount = if (obj.has("childCount") && !obj.isNull("childCount")) obj.optInt("childCount") else null,
                    recursiveItemCount = if (obj.has("recursiveItemCount") && !obj.isNull("recursiveItemCount")) obj.optInt("recursiveItemCount") else null,
                    container = obj.optString("container", "").takeIf { it.isNotEmpty() },
                    mediaSources = parseSources(obj.optJSONArray("mediaSources")),
                    sampleEpisodeLabel = obj.optString("sampleEpisodeLabel", "").takeIf { it.isNotEmpty() },
                    played = obj.optBoolean("played", false)
                )
            )
        }
        return out
    }

    private fun parseSources(arr: JSONArray?): List<JellyfinApiClient.MediaSourceInfo> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<JellyfinApiClient.MediaSourceInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            out.add(
                JellyfinApiClient.MediaSourceInfo(
                    container = obj.optString("container", "").takeIf { it.isNotEmpty() },
                    path = obj.optString("path", "").takeIf { it.isNotEmpty() },
                    sizeBytes = if (obj.has("sizeBytes") && !obj.isNull("sizeBytes")) obj.optLong("sizeBytes") else null,
                    bitrate = if (obj.has("bitrate") && !obj.isNull("bitrate")) obj.optLong("bitrate") else null,
                    runTimeTicks = if (obj.has("runTimeTicks") && !obj.isNull("runTimeTicks")) obj.optLong("runTimeTicks") else null,
                    streams = parseStreams(obj.optJSONArray("streams"))
                )
            )
        }
        return out
    }

    private fun parseStreams(arr: JSONArray?): List<JellyfinApiClient.MediaStreamInfo> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<JellyfinApiClient.MediaStreamInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            out.add(
                JellyfinApiClient.MediaStreamInfo(
                    type = s.optString("type", ""),
                    codec = s.optString("codec", "").takeIf { it.isNotEmpty() },
                    profile = s.optString("profile", "").takeIf { it.isNotEmpty() },
                    language = s.optString("language", "").takeIf { it.isNotEmpty() },
                    title = s.optString("title", "").takeIf { it.isNotEmpty() },
                    displayTitle = s.optString("displayTitle", "").takeIf { it.isNotEmpty() },
                    width = if (s.has("width") && !s.isNull("width")) s.optInt("width") else null,
                    height = if (s.has("height") && !s.isNull("height")) s.optInt("height") else null,
                    bitDepth = if (s.has("bitDepth") && !s.isNull("bitDepth")) s.optInt("bitDepth") else null,
                    videoRange = s.optString("videoRange", "").takeIf { it.isNotEmpty() },
                    videoRangeType = s.optString("videoRangeType", "").takeIf { it.isNotEmpty() },
                    frameRate = if (s.has("frameRate") && !s.isNull("frameRate")) s.optDouble("frameRate") else null,
                    bitRate = if (s.has("bitRate") && !s.isNull("bitRate")) s.optLong("bitRate") else null,
                    channels = if (s.has("channels") && !s.isNull("channels")) s.optInt("channels") else null,
                    channelLayout = s.optString("channelLayout", "").takeIf { it.isNotEmpty() },
                    sampleRate = if (s.has("sampleRate") && !s.isNull("sampleRate")) s.optInt("sampleRate") else null,
                    isDefault = s.optBoolean("isDefault", false),
                    isForced = s.optBoolean("isForced", false),
                    isExternal = s.optBoolean("isExternal", false)
                )
            )
        }
        return out
    }
}
