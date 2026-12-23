package com.fishbowl.app.install

import android.util.Log
import com.fishbowl.app.core.AppPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Metadata describing an installed or remotely available Jellyfin runtime archive.
 */
data class RuntimeManifest(
    val version: String,
    val runtimeTag: String,
    val archiveFormat: String,
    val sourceType: String,
    val archiveSha256: String,
    val archiveBytes: Long,
    val installedAtEpochMs: Long,
    val entryCount: Int,
    val downloadUrl: String? = null,
    val abi: String = CURRENT_ABI,
    val minAndroidApi: Int = MIN_ANDROID_API,
    val targetAndroidApi: Int = TARGET_ANDROID_API,
    val dotnetVersion: String = CURRENT_DOTNET_VERSION,
    val ffmpegVersion: String = CURRENT_FFMPEG_VERSION
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("version", version)
        put("runtimeTag", runtimeTag)
        put("archiveFormat", archiveFormat)
        put("sourceType", sourceType)
        put("archiveSha256", archiveSha256)
        put("archiveBytes", archiveBytes)
        put("installedAtEpochMs", installedAtEpochMs)
        put("entryCount", entryCount)
        put("abi", abi)
        put("minAndroidApi", minAndroidApi)
        put("targetAndroidApi", targetAndroidApi)
        put("dotnetVersion", dotnetVersion)
        put("ffmpegVersion", ffmpegVersion)
        if (!downloadUrl.isNullOrBlank()) {
            put("downloadUrl", downloadUrl)
        }
    }

    companion object {
        @JvmStatic
        fun fromJson(obj: JSONObject): RuntimeManifest = RuntimeManifest(
            version = obj.optString("version", CURRENT_RUNTIME_VERSION),
            runtimeTag = obj.optString("runtimeTag", CURRENT_RUNTIME_TAG),
            archiveFormat = obj.optString("archiveFormat", "xz"),
            sourceType = obj.optString("sourceType", "bundled-xz"),
            archiveSha256 = obj.optString("archiveSha256", ""),
            archiveBytes = obj.optLong("archiveBytes", 0L),
            installedAtEpochMs = obj.optLong("installedAtEpochMs", 0L),
            entryCount = obj.optInt("entryCount", 0),
            downloadUrl = obj.optString("downloadUrl", "").ifBlank { null },
            abi = obj.optString("abi", CURRENT_ABI),
            minAndroidApi = obj.optInt("minAndroidApi", MIN_ANDROID_API),
            targetAndroidApi = obj.optInt("targetAndroidApi", TARGET_ANDROID_API),
            dotnetVersion = obj.optString("dotnetVersion", CURRENT_DOTNET_VERSION),
            ffmpegVersion = obj.optString("ffmpegVersion", CURRENT_FFMPEG_VERSION)
        )

        const val CURRENT_RUNTIME_VERSION: String = "12.4.0"
        const val CURRENT_DOTNET_VERSION: String = "10.0.12"
        const val CURRENT_FFMPEG_VERSION: String = "7.1.4-Jellyfin"
        const val CURRENT_ABI: String = "arm64-v8a"
        const val MIN_ANDROID_API: Int = 21
        const val TARGET_ANDROID_API: Int = 28
        const val CURRENT_RUNTIME_TAG: String = "jellyfin-12.4.0-dotnet10.0.12-ffmpeg7.1.4-arm64"
    }
}

/** Remote runtime package descriptor discovered from GitHub Releases or custom manifest. */
data class RemoteRuntimePackage(
    val version: String,
    val releaseTag: String,
    val assetName: String,
    val downloadUrl: String,
    val sha256: String?,
    val sha256Url: String?,
    val sizeBytes: Long,
    val format: ArchiveFormat,
    val notes: String
)

/**
 * Persists and queries installed runtime manifests under [AppPaths.filesDir],
 * remaining backward-compatible with legacy GZIP marker installations.
 */
object RuntimePackageStore {
    private const val TAG = "RuntimePackageStore"
    private const val MANIFEST_FILE_NAME = ".fishbowl_runtime_manifest.json"
    private const val LEGACY_MARKER_FILE_NAME = ".jellyfin_initialized_v12.4.0"

    @JvmStatic
    fun getManifestFile(): File = File(AppPaths.filesDir, MANIFEST_FILE_NAME)

    @JvmStatic
    fun readInstalledManifest(): RuntimeManifest? {
        val file = getManifestFile()
        if (file.isFile) {
            try {
                val obj = JSONObject(file.readText(Charsets.UTF_8))
                return RuntimeManifest.fromJson(obj)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to read runtime manifest: ${t.message}")
            }
        }
        val legacyMarker = File(AppPaths.filesDir, LEGACY_MARKER_FILE_NAME)
        if (legacyMarker.exists() && AppPaths.dotnetBinary.exists() && File(AppPaths.jellyfinLibDir, "jellyfin.dll").exists()) {
            return RuntimeManifest(
                version = RuntimeManifest.CURRENT_RUNTIME_VERSION,
                runtimeTag = RuntimeManifest.CURRENT_RUNTIME_TAG,
                archiveFormat = "gz",
                sourceType = "legacy-gz",
                archiveSha256 = "",
                archiveBytes = 0L,
                installedAtEpochMs = legacyMarker.lastModified(),
                entryCount = 0
            )
        }
        return null
    }

    @JvmStatic
    fun writeInstalledManifest(manifest: RuntimeManifest): Boolean {
        return try {
            val file = getManifestFile()
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "$MANIFEST_FILE_NAME.tmp")
            tmp.writeText(manifest.toJson().toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(manifest.toJson().toString(2), Charsets.UTF_8)
                tmp.delete()
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write runtime manifest: ${t.message}", t)
            false
        }
    }

    @JvmStatic
    fun clearInstalledManifest() {
        runCatching { getManifestFile().delete() }
    }

    /**
     * Parses a GitHub Releases API response (JSON object or array) looking for an
     * independent ARM64 Jellyfin runtime archive (`jellyfin-runtime*.tar.xz` or `.tar.gz`).
     */
    @JvmStatic
    fun parseRemoteRuntimeRelease(rawJson: String): RemoteRuntimePackage? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return null

        val candidates = ArrayList<JSONObject>()
        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) {
                candidates.add(arr.getJSONObject(i))
            }
        } else if (trimmed.startsWith("{")) {
            candidates.add(JSONObject(trimmed))
        } else {
            return null
        }

        for (rel in candidates) {
            val assets = rel.optJSONArray("assets") ?: continue
            var xzAsset: JSONObject? = null
            var gzAsset: JSONObject? = null
            val shaAssets = HashMap<String, String>()

            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                val url = a.optString("browser_download_url", "")
                if (name.isEmpty() || url.isEmpty()) continue
                val lower = name.lowercase()
                if (lower.endsWith(".sha256") || lower.endsWith(".sha256.txt")) {
                    shaAssets[lower] = url
                } else if (lower.contains("jellyfin-runtime") || lower.contains("jellyfin-bootstrap")) {
                    if (lower.endsWith(".tar.xz")) {
                        if (xzAsset == null || lower.contains("arm64") || lower.contains("aarch64")) {
                            xzAsset = a
                        }
                    } else if (lower.endsWith(".tar.gz")) {
                        if (gzAsset == null || lower.contains("arm64") || lower.contains("aarch64")) {
                            gzAsset = a
                        }
                    }
                }
            }

            val chosen = xzAsset ?: gzAsset ?: continue
            val assetName = chosen.optString("name")
            val lowerName = assetName.lowercase()
            val format = if (lowerName.endsWith(".tar.xz")) ArchiveFormat.XZ else ArchiveFormat.GZIP
            val shaUrl = shaAssets["$lowerName.sha256"]
                ?: shaAssets["$lowerName.sha256.txt"]
                ?: shaAssets.entries.firstOrNull { it.key.contains(lowerName.substringBefore(".tar.")) }?.value
            val tag = rel.optString("tag_name", "")
            val body = rel.optString("body", "")
            val version = extractSemver(assetName) ?: extractSemver(tag) ?: RuntimeManifest.CURRENT_RUNTIME_VERSION
            val inlineDigest = chosen.optString("digest", "").removePrefix("sha256:").takeIf {
                it.matches(Regex("[0-9a-fA-F]{64}"))
            }

            return RemoteRuntimePackage(
                version = version,
                releaseTag = tag,
                assetName = assetName,
                downloadUrl = chosen.optString("browser_download_url"),
                sha256 = inlineDigest,
                sha256Url = shaUrl,
                sizeBytes = chosen.optLong("size", 0L),
                format = format,
                notes = body
            )
        }
        return null
    }

    private fun extractSemver(text: String): String? {
        val m = Regex("(\\d+\\.\\d+\\.\\d+)").find(text)
        return m?.groupValues?.getOrNull(1)
    }
}
