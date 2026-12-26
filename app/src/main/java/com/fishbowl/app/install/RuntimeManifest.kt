package com.fishbowl.app.install

import android.util.Log
import com.fishbowl.app.core.AppPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Metadata describing an installed or remotely available Jellyfin runtime archive.
 */
data class RuntimeManifest @JvmOverloads constructor(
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
    val ffmpegVersion: String = CURRENT_FFMPEG_VERSION,
    val aspnetcoreVersion: String = CURRENT_ASPNETCORE_VERSION,
    val sqliteVersion: String = CURRENT_SQLITE_VERSION,
    val opensslVersion: String = CURRENT_OPENSSL_VERSION,
    val jellyfinWebVersion: String = CURRENT_WEB_VERSION,
    val layout: String = "single-solid",
    val packageRevision: Int = 0,
    val componentDigests: Map<String, String> = emptyMap(),
    val sourceArchiveSha256: String? = null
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
        put("aspnetcoreVersion", aspnetcoreVersion)
        put("sqliteVersion", sqliteVersion)
        put("opensslVersion", opensslVersion)
        put("jellyfinWebVersion", jellyfinWebVersion)
        put("layout", layout)
        if (packageRevision > 0) {
            put("packageRevision", packageRevision)
        }
        if (componentDigests.isNotEmpty()) {
            val comps = JSONObject()
            for ((k, v) in componentDigests.toSortedMap()) {
                comps.put(k, v)
            }
            put("componentDigests", comps)
        }
        if (!sourceArchiveSha256.isNullOrBlank()) {
            put("sourceArchiveSha256", sourceArchiveSha256)
        }
        if (!downloadUrl.isNullOrBlank()) {
            put("downloadUrl", downloadUrl)
        }
    }

    companion object {
        @JvmStatic
        fun fromJson(obj: JSONObject): RuntimeManifest {
            val compMap = LinkedHashMap<String, String>()
            val compsObj = obj.optJSONObject("componentDigests")
            if (compsObj != null) {
                val keys = compsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = Archives.normalizeHexDigest(compsObj.optString(k, ""))
                    if (k.isNotBlank() && v.length == 64) {
                        compMap[k] = v
                    }
                }
            }
            return RuntimeManifest(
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
                ffmpegVersion = obj.optString("ffmpegVersion", CURRENT_FFMPEG_VERSION),
                aspnetcoreVersion = obj.optString("aspnetcoreVersion", CURRENT_ASPNETCORE_VERSION),
                sqliteVersion = obj.optString("sqliteVersion", CURRENT_SQLITE_VERSION),
                opensslVersion = obj.optString("opensslVersion", CURRENT_OPENSSL_VERSION),
                jellyfinWebVersion = obj.optString("jellyfinWebVersion", CURRENT_WEB_VERSION),
                layout = obj.optString("layout", "single-solid"),
                packageRevision = obj.optInt("packageRevision", 0),
                componentDigests = compMap,
                sourceArchiveSha256 = obj.optString("sourceArchiveSha256", "").ifBlank { null }
            )
        }

        const val CURRENT_RUNTIME_VERSION: String = "12.4.0"
        const val CURRENT_DOTNET_VERSION: String = "10.0.16-2"
        const val CURRENT_ASPNETCORE_VERSION: String = "10.0.16-2"
        const val CURRENT_FFMPEG_VERSION: String = "8.1.3-2"
        const val CURRENT_SQLITE_VERSION: String = "3.55.0"
        const val CURRENT_OPENSSL_VERSION: String = "3.5.10"
        const val CURRENT_WEB_VERSION: String = "12.4.0"
        const val CURRENT_ABI: String = "arm64-v8a"
        const val MIN_ANDROID_API: Int = 24
        const val TARGET_ANDROID_API: Int = 35
        const val CURRENT_RUNTIME_TAG: String =
            "jellyfin-12.4.0-dotnet10.0.16-2-ffmpeg8.1.3-2-sqlite3.55.0-openssl3.5.10-arm64"
    }
}

data class BundledArchivePart(
    val name: String,
    val bytes: Long,
    val sha256: String
)

data class BundledComponentArchive(
    val id: String,
    val archiveSha256: String,
    val compressedBytes: Long,
    val uncompressedBytes: Long,
    val entryCount: Int,
    val parts: List<BundledArchivePart>
)

/**
 * Descriptor parsed from `assets/runtime-bundle-manifest.json` for complete offline installs
 * supporting either `single-solid` or independent `split-components` archives.
 */
data class BundledRuntimeBundle(
    val schemaVersion: Int,
    val layout: String,
    val version: String,
    val runtimeTag: String,
    val abi: String,
    val minAndroidApi: Int,
    val targetAndroidApi: Int,
    val totalCompressedBytes: Long,
    val totalUncompressedBytes: Long,
    val entryCount: Int,
    val archives: List<BundledComponentArchive>
) {
    fun combinedDigest(): String {
        if (archives.size == 1) return archives[0].archiveSha256
        val md = java.security.MessageDigest.getInstance("SHA-256")
        for (a in archives) {
            md.update("${a.id}:${a.archiveSha256}\n".toByteArray(Charsets.UTF_8))
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    companion object {
        @JvmStatic
        fun fromJson(rawJson: String): BundledRuntimeBundle {
            val obj = JSONObject(rawJson)
            val layout = obj.optString("layout", "single-solid")
            val archives = ArrayList<BundledComponentArchive>()
            val archivesArr = obj.optJSONArray("archives")
            if (archivesArr != null && archivesArr.length() > 0) {
                for (i in 0 until archivesArr.length()) {
                    val item = archivesArr.getJSONObject(i)
                    val parts = parseParts(item.optJSONArray("parts"))
                    archives.add(
                        BundledComponentArchive(
                            id = item.getString("id"),
                            archiveSha256 = Archives.normalizeHexDigest(item.getString("archiveSha256")),
                            compressedBytes = item.optLong("compressedBytes", 0L),
                            uncompressedBytes = item.optLong("uncompressedBytes", 0L),
                            entryCount = item.optInt("entryCount", 0),
                            parts = parts
                        )
                    )
                }
            } else {
                val parts = parseParts(obj.optJSONArray("parts"))
                if (parts.isNotEmpty()) {
                    archives.add(
                        BundledComponentArchive(
                            id = "all",
                            archiveSha256 = Archives.normalizeHexDigest(obj.getString("archiveSha256")),
                            compressedBytes = obj.optLong("totalCompressedBytes", 0L),
                            uncompressedBytes = obj.optLong("totalUncompressedBytes", 0L),
                            entryCount = obj.optInt("entryCount", 0),
                            parts = parts
                        )
                    )
                }
            }
            require(archives.isNotEmpty()) { "runtime-bundle-manifest.json declares no archives" }
            return BundledRuntimeBundle(
                schemaVersion = obj.optInt("schemaVersion", 2),
                layout = layout,
                version = obj.optString("version", RuntimeManifest.CURRENT_RUNTIME_VERSION),
                runtimeTag = obj.optString("runtimeTag", RuntimeManifest.CURRENT_RUNTIME_TAG),
                abi = obj.optString("abi", RuntimeManifest.CURRENT_ABI),
                minAndroidApi = obj.optInt("minAndroidApi", RuntimeManifest.MIN_ANDROID_API),
                targetAndroidApi = obj.optInt("targetAndroidApi", RuntimeManifest.TARGET_ANDROID_API),
                totalCompressedBytes = obj.optLong("totalCompressedBytes", 0L),
                totalUncompressedBytes = obj.optLong("totalUncompressedBytes", 0L),
                entryCount = obj.optInt("entryCount", 0),
                archives = archives
            )
        }

        private fun parseParts(arr: JSONArray?): List<BundledArchivePart> {
            val out = ArrayList<BundledArchivePart>()
            if (arr == null) return out
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                out.add(
                    BundledArchivePart(
                        name = p.getString("name"),
                        bytes = p.optLong("bytes", 0L),
                        sha256 = Archives.normalizeHexDigest(p.optString("sha256", ""))
                    )
                )
            }
            return out
        }
    }
}

/** Remote runtime package descriptor discovered from GitHub Releases or custom manifest. */
data class RemoteRuntimePackage @JvmOverloads constructor(
    val version: String,
    val releaseTag: String,
    val assetName: String,
    val downloadUrl: String,
    val sha256: String?,
    val sha256Url: String?,
    val sizeBytes: Long,
    val format: ArchiveFormat,
    val notes: String,
    val runtimeTag: String = "",
    val layout: String = "single-solid",
    val abi: String = RuntimeManifest.CURRENT_ABI,
    val minAndroidApi: Int = RuntimeManifest.MIN_ANDROID_API,
    val packageRevision: Int = 0,
    val componentDigests: Map<String, String> = emptyMap()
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
            InstallJournal.writeAtomically(file, manifest.toJson().toString(2))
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
            val rawDigest = chosen.optString("digest", "").removePrefix("sha256:")
            val inlineDigest = rawDigest.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }?.lowercase()
            val runtimeTag = rel.optString("runtimeTag", "").ifBlank {
                extractRuntimeTag(assetName, body, tag)
            }
            val layout = rel.optString("layout", "single-solid").ifBlank { "single-solid" }
            val abi = rel.optString("abi", "").ifBlank { inferAbi(assetName) }
            val minApi = rel.optInt("minAndroidApi", RuntimeManifest.MIN_ANDROID_API)
            val revision = rel.optInt("packageRevision", extractPackageRevision(assetName, runtimeTag))
            val compDigests = LinkedHashMap<String, String>()
            val compObj = rel.optJSONObject("componentDigests")
            if (compObj != null) {
                val keys = compObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = Archives.normalizeHexDigest(compObj.optString(k, ""))
                    if (k.isNotBlank() && v.length == 64) {
                        compDigests[k] = v
                    }
                }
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
                notes = body,
                runtimeTag = runtimeTag,
                layout = layout,
                abi = abi,
                minAndroidApi = minApi,
                packageRevision = revision,
                componentDigests = compDigests
            )
        }
        return null
    }

    private fun extractSemver(text: String): String? {
        val m = Regex("(\\d+\\.\\d+\\.\\d+)").find(text)
        return m?.groupValues?.getOrNull(1)
    }

    private fun extractRuntimeTag(assetName: String, body: String, releaseTag: String): String {
        val tagPattern = Regex("""(jellyfin-\d+\.\d+\.\d+-dotnet[0-9.\-]+ffmpeg[0-9.\-]+sqlite[0-9.\-]+openssl[0-9.\-]+arm64)""", RegexOption.IGNORE_CASE)
        tagPattern.find(assetName)?.groupValues?.getOrNull(1)?.let { return it }
        tagPattern.find(body)?.groupValues?.getOrNull(1)?.let { return it }
        tagPattern.find(releaseTag)?.groupValues?.getOrNull(1)?.let { return it }
        return ""
    }

    private fun extractPackageRevision(assetName: String, runtimeTag: String): Int {
        val revPattern = Regex("""(?:^|[-_.])(?:rev|r)(\d+)(?:$|[-_.])""", RegexOption.IGNORE_CASE)
        revPattern.find(assetName)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        revPattern.find(runtimeTag)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return 0
    }

    private fun inferAbi(assetName: String): String {
        val lower = assetName.lowercase()
        return when {
            lower.contains("x86_64") || lower.contains("amd64") -> "x86_64"
            lower.contains("armeabi-v7a") || lower.contains("armv7") -> "armeabi-v7a"
            lower.contains("arm64") || lower.contains("aarch64") -> "arm64-v8a"
            else -> RuntimeManifest.CURRENT_ABI
        }
    }
}
