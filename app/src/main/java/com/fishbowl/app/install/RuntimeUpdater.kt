package com.fishbowl.app.install

import android.content.Context
import android.util.Log
import com.fishbowl.app.core.AppPaths
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Independent runtime update manager allowing Jellyfin/.NET/FFmpeg runtime archives
 * (`.tar.xz` or `.tar.gz`) to be checked, resumed via HTTP Range, SHA-256 verified,
 * and atomically staged without requiring a full APK update.
 */
class RuntimeUpdater @JvmOverloads constructor(
    private val downloader: Downloader = Downloader(),
    private val releasesApiUrl: String = DEFAULT_RELEASES_API_URL
) {
    sealed class UpdateCheckResult {
        data class UpdateAvailable(val pkg: RemoteRuntimePackage, val currentVersion: String) : UpdateCheckResult()
        data class UpToDate(val currentVersion: String) : UpdateCheckResult()
        data class Unavailable(val reason: String) : UpdateCheckResult()
    }

    @JvmOverloads
    fun checkForRuntimeUpdate(
        context: Context? = null,
        connectionFactory: (URL) -> HttpURLConnection = { url -> url.openConnection() as HttpURLConnection }
    ): UpdateCheckResult {
        if (context != null) {
            AppPaths.init(context)
        }
        val installed = RuntimePackageStore.readInstalledManifest()
        val currentVer = installed?.version ?: RuntimeManifest.CURRENT_RUNTIME_VERSION

        var conn: HttpURLConnection? = null
        return try {
            conn = connectionFactory(URL(releasesApiUrl)).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Fishbowl-RuntimeUpdater")
                setRequestProperty("Accept", "application/vnd.github.v3+json")
            }
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                return UpdateCheckResult.Unavailable("GitHub releases returned HTTP $code")
            }
            val json = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val remote = RuntimePackageStore.parseRemoteRuntimeRelease(json)
                ?: return UpdateCheckResult.Unavailable("No independent runtime package found in releases")

            evaluateRemoteUpdate(installed, remote, android.os.Build.VERSION.SDK_INT)
        } catch (t: Throwable) {
            Log.w(TAG, "Runtime update check failed: ${t.message}")
            UpdateCheckResult.Unavailable(t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    @Volatile
    private var cancelled = false

    @JvmOverloads
    fun downloadAndInstall(
        context: Context,
        pkg: RemoteRuntimePackage,
        postProcessor: StagedInstall.StagePostProcessor? = null,
        callback: StagedInstall.ProgressCallback? = null
    ): StagedInstall.InstallOutcome {
        cancelled = false
        AppPaths.init(context)
        val cacheRoot = File(context.cacheDir, "runtime-updates")
        if (!cacheRoot.exists() && !cacheRoot.mkdirs()) {
            return StagedInstall.InstallOutcome(false, "Cannot create runtime update cache directory")
        }
        if (!pkg.assetName.matches(Regex("^[A-Za-z0-9._-]+$"))) {
            return StagedInstall.InstallOutcome(false, "Rejected unsafe runtime asset name")
        }
        val targetArchive = File(cacheRoot, pkg.assetName)
        if (targetArchive.canonicalFile.parentFile != cacheRoot.canonicalFile) {
            return StagedInstall.InstallOutcome(false, "Rejected runtime asset path outside cache directory")
        }

        val installed = RuntimePackageStore.readInstalledManifest()
        val currentVer = installed?.version ?: RuntimeManifest.CURRENT_RUNTIME_VERSION
        val compatCheck = validateRemoteCompatibility(installed, pkg, android.os.Build.VERSION.SDK_INT)
        if (compatCheck != null) {
            callback?.onProgress(compatCheck, 0)
            return StagedInstall.InstallOutcome(false, compatCheck)
        }
        if (compareSemver(pkg.version, currentVer) < 0) {
            val err = "Refusing runtime downgrade: remote v${pkg.version} is older than installed v$currentVer."
            callback?.onProgress(err, 0)
            return StagedInstall.InstallOutcome(false, err)
        }

        return try {
            callback?.onProgress("Checking runtime checksum...", 2)
            val expectedSha = pkg.sha256?.takeIf { it.isNotBlank() }
                ?: pkg.sha256Url?.let { downloader.fetchSha256Text(it) }
            val normalizedSha = expectedSha?.let { Archives.normalizeHexDigest(it) }.orEmpty()
            if (normalizedSha.length != 64 || !normalizedSha.matches(Regex("[0-9a-f]{64}"))) {
                val err = "Refusing unverified runtime update: valid SHA-256 checksum is required."
                callback?.onProgress(err, 0)
                return StagedInstall.InstallOutcome(false, err)
            }

            callback?.onProgress("Downloading ${pkg.assetName}...", 5)
            val result = downloader.download(
                downloadUrl = pkg.downloadUrl,
                targetFile = targetArchive,
                expectedSha256 = normalizedSha,
                listener = { done, total ->
                    val dlPct = if (total > 0L) (5 + ((done * 40L) / total).toInt()).coerceIn(5, 45) else 25
                    callback?.onProgress("Downloading runtime (${StagedInstall.formatSize(done)})...", dlPct)
                }
            )

            val outcome = StagedInstall.installFromArchiveFile(
                context = context,
                archiveFile = result.file,
                sourceType = "remote-${pkg.format.extension}",
                runtimeVersion = pkg.version,
                runtimeTag = pkg.releaseTag.ifBlank { RuntimeManifest.CURRENT_RUNTIME_TAG },
                expectedSha256 = null,
                downloadUrl = pkg.downloadUrl,
                postProcessor = postProcessor,
                callback = { msg, pct ->
                    val scaled = 45 + ((pct * 55) / 100)
                    callback?.onProgress(msg, scaled.coerceIn(45, 100))
                },
                preverifiedSha256 = result.sha256Hex,
                isCancelled = { cancelled },
                keepBackupUntilReadinessVerified = true
            )
            // Delete targetArchive after install completes or cleanly aborts (while preserving .part/.etag on transient download failures)
            runCatching { targetArchive.delete() }
            if (outcome.success) {
                runCatching { File(cacheRoot, "${pkg.assetName}.part").delete() }
                runCatching { File(cacheRoot, "${pkg.assetName}.etag").delete() }
            }
            outcome
        } catch (t: Throwable) {
            Log.e(TAG, "Remote runtime installation failed: ${t.message}", t)
            val err = "Runtime update failed: ${t.message ?: t.javaClass.simpleName}"
            callback?.onProgress(err, 0)
            StagedInstall.InstallOutcome(false, err)
        }
    }

    fun cancelDownload() {
        cancelled = true
        downloader.cancel()
    }

    companion object {
        private const val TAG = "RuntimeUpdater"
        const val DEFAULT_RELEASES_API_URL =
            "https://api.github.com/repos/Suz41/Fishbowl/releases?per_page=10"

        @JvmStatic
        fun compareSemver(a: String, b: String): Int {
            val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
            val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
            val len = maxOf(pa.size, pb.size)
            for (i in 0 until len) {
                val va = pa.getOrElse(i) { 0 }
                val vb = pb.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }

        private fun isValidSha256(value: String?): Boolean {
            if (value.isNullOrBlank()) return false
            val norm = Archives.normalizeHexDigest(value)
            return norm.length == 64 && norm.matches(Regex("[0-9a-f]{64}"))
        }

        private fun isValidSemver(value: String?): Boolean =
            !value.isNullOrBlank() && value.matches(Regex("^\\d+\\.\\d+\\.\\d+$"))

        private fun validateRemoteCompatibility(
            installed: RuntimeManifest?,
            remote: RemoteRuntimePackage,
            deviceApiLevel: Int
        ): String? {
            if (!isValidSemver(remote.version)) {
                return "Malformed runtime package version: ${remote.version}"
            }
            val expectedAbi = installed?.abi?.ifBlank { RuntimeManifest.CURRENT_ABI } ?: RuntimeManifest.CURRENT_ABI
            if (remote.abi.isNotBlank() && !remote.abi.equals(expectedAbi, ignoreCase = true)) {
                return "Incompatible runtime ABI: ${remote.abi} (expected $expectedAbi)"
            }
            if (deviceApiLevel > 0 && remote.minAndroidApi > deviceApiLevel) {
                return "Runtime requires Android API ${remote.minAndroidApi}+ (device is API $deviceApiLevel)"
            }
            val hasInlineSha = isValidSha256(remote.sha256)
            val hasShaUrl = !remote.sha256Url.isNullOrBlank()
            if (!hasInlineSha && !hasShaUrl) {
                return "Refusing unverified runtime metadata: missing SHA-256 checksum."
            }
            return null
        }

        /**
         * Canonical, manifest-aware identity comparison.
         * Never compares a `single-solid` archive SHA-256 against a `split-components` `combinedDigest()`.
         */
        @JvmStatic
        @JvmOverloads
        fun evaluateRemoteUpdate(
            installed: RuntimeManifest?,
            remote: RemoteRuntimePackage,
            deviceApiLevel: Int = 0
        ): UpdateCheckResult {
            val currentVer = installed?.version?.takeIf { isValidSemver(it) } ?: RuntimeManifest.CURRENT_RUNTIME_VERSION
            val compatErr = validateRemoteCompatibility(installed, remote, deviceApiLevel)
            if (compatErr != null) {
                return UpdateCheckResult.Unavailable(compatErr)
            }
            val semverCmp = compareSemver(remote.version, currentVer)
            if (semverCmp < 0) {
                return UpdateCheckResult.UpToDate(currentVer)
            }
            if (semverCmp > 0) {
                return UpdateCheckResult.UpdateAvailable(remote, currentVer)
            }
            if (installed == null || installed.sourceType == "legacy-gz") {
                val remoteTag = remote.runtimeTag
                val installedTag = installed?.runtimeTag.orEmpty()
                return if (remoteTag.isNotBlank() && !remoteTag.equals(installedTag, ignoreCase = true)) {
                    UpdateCheckResult.UpdateAvailable(remote, currentVer)
                } else {
                    UpdateCheckResult.UpToDate(currentVer)
                }
            }

            // Equal semantic version: compare only structurally compatible identities.
            if (installed.componentDigests.isNotEmpty() && remote.componentDigests.isNotEmpty()) {
                return if (installed.componentDigests != remote.componentDigests) {
                    UpdateCheckResult.UpdateAvailable(remote, currentVer)
                } else {
                    UpdateCheckResult.UpToDate(currentVer)
                }
            }

            val sameLayout = installed.layout.equals(remote.layout, ignoreCase = true)
            if (sameLayout) {
                if (isValidSha256(remote.sha256) && isValidSha256(installed.archiveSha256)) {
                    val sameDigest = Archives.normalizeHexDigest(remote.sha256!!)
                        .equals(Archives.normalizeHexDigest(installed.archiveSha256), ignoreCase = true)
                    return if (!sameDigest) {
                        UpdateCheckResult.UpdateAvailable(remote, currentVer)
                    } else {
                        UpdateCheckResult.UpToDate(currentVer)
                    }
                }
                if (remote.packageRevision > installed.packageRevision && remote.packageRevision > 0) {
                    return UpdateCheckResult.UpdateAvailable(remote, currentVer)
                }
                return UpdateCheckResult.UpToDate(currentVer)
            }

            // Cross-layout comparison (e.g. split-components installed vs single-solid remote):
            // NEVER compare remote archive SHA-256 against split combinedDigest().
            if (!installed.sourceArchiveSha256.isNullOrBlank() && isValidSha256(remote.sha256)) {
                val sameSource = Archives.normalizeHexDigest(installed.sourceArchiveSha256)
                    .equals(Archives.normalizeHexDigest(remote.sha256!!), ignoreCase = true)
                return if (!sameSource) {
                    UpdateCheckResult.UpdateAvailable(remote, currentVer)
                } else {
                    UpdateCheckResult.UpToDate(currentVer)
                }
            }
            if (remote.packageRevision > installed.packageRevision && remote.packageRevision > 0) {
                return UpdateCheckResult.UpdateAvailable(remote, currentVer)
            }
            if (remote.runtimeTag.isNotBlank() &&
                installed.runtimeTag.isNotBlank() &&
                !remote.runtimeTag.equals(installed.runtimeTag, ignoreCase = true)
            ) {
                return UpdateCheckResult.UpdateAvailable(remote, currentVer)
            }
            return UpdateCheckResult.UpToDate(currentVer)
        }
    }
}
