package com.fishbowl.app.install

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.fishbowl.app.core.AppPaths
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/**
 * Atomic, staged Jellyfin runtime installer and updater with journaled rollback.
 *
 * Extracts into `filesDir/usr.staging.<id>`, verifies ELF/binary layout & patches in staging,
 * then swaps `usr` <-> `usr.old.<id>` cleanly on the same filesystem without destroying user data.
 */
object StagedInstall {
    private const val TAG = "StagedInstall"
    private const val CLEAN_MIN_REQUIRED_BYTES = 600L * 1024L * 1024L
    private const val UPGRADE_MIN_REQUIRED_BYTES = 850L * 1024L * 1024L
    private const val INITIALIZED_MARKER_FILE = ".jellyfin_initialized_v12.4.0"

    fun interface ProgressCallback {
        fun onProgress(statusMessage: String, percent: Int)
    }

    fun interface StagePostProcessor {
        fun process(stagePrefixDir: File)
    }

    data class InstallOutcome(
        val success: Boolean,
        val errorMessage: String? = null,
        val manifest: RuntimeManifest? = null
    )

    @JvmStatic
    fun getAvailableBytes(dir: File): Long {
        val probe = existingAncestor(dir) ?: return 0L
        val statFsBytes = runCatching { StatFs(probe.absolutePath).availableBytes }.getOrElse { -1L }
        val usableBytes = runCatching { probe.usableSpace }.getOrElse { -1L }
        return maxOf(statFsBytes, usableBytes, 0L)
    }

    @JvmStatic
    fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val z = (63 - java.lang.Long.numberOfLeadingZeros(bytes)) / 10
        return String.format(Locale.US, "%.1f %cB", bytes.toDouble() / (1L shl (z * 10)), " KMGTPE"[z])
    }

    /**
     * Installs from an arbitrary compressed TAR stream (`.tar.xz` or `.tar.gz`), staging, verifying,
     * and atomically committing into [AppPaths.prefixDir].
     */
    @JvmStatic
    @JvmOverloads
    fun installFromStream(
        context: Context?,
        streamProvider: () -> InputStream,
        sourceType: String,
        runtimeVersion: String = RuntimeManifest.CURRENT_RUNTIME_VERSION,
        runtimeTag: String = RuntimeManifest.CURRENT_RUNTIME_TAG,
        expectedSha256: String? = null,
        downloadUrl: String? = null,
        minRequiredBytes: Long? = null,
        runProcessSmokeCheck: Boolean = true,
        posixOps: Archives.PosixOps = Archives.DefaultPosixOps,
        postProcessor: StagePostProcessor? = null,
        callback: ProgressCallback? = null
    ): InstallOutcome {
        if (context != null) {
            AppPaths.init(context)
        }
        val filesDir = AppPaths.filesDir
        if (!filesDir.exists() && !filesDir.mkdirs()) {
            return InstallOutcome(false, "Cannot create app files directory: ${filesDir.absolutePath}")
        }

        // Recover or prune leftovers from any interrupted previous swap
        InstallJournal.recoverIfNeeded(filesDir)

        val livePrefix = AppPaths.prefixDir
        val requiredFree = minRequiredBytes ?: if (livePrefix.exists()) UPGRADE_MIN_REQUIRED_BYTES else CLEAN_MIN_REQUIRED_BYTES
        val available = getAvailableBytes(filesDir)
        Log.i(TAG, "Available internal storage: ${formatSize(available)} (required=${formatSize(requiredFree)})")
        if (available in 1 until requiredFree) {
            val err = "Insufficient internal storage: ${formatSize(available)} free, but at least ${formatSize(requiredFree)} is required."
            callback?.onProgress(err, 0)
            return InstallOutcome(false, err)
        }

        val txId = System.currentTimeMillis().toString()
        val stageDir = File(filesDir, "usr.staging.$txId")
        val backupDir = File(filesDir, "usr.old.$txId")
        val journalEntry = InstallJournal.Entry(
            phase = InstallJournal.Phase.STAGING,
            stagingPath = stageDir.absolutePath,
            livePath = livePrefix.absolutePath,
            backupPath = backupDir.absolutePath,
            targetVersion = runtimeVersion,
            timestampMs = System.currentTimeMillis()
        )
        InstallJournal.write(journalEntry, filesDir)

        return try {
            callback?.onProgress("Streaming and extracting runtime archive...", 15)
            val extraction: ExtractionResult = streamProvider().use { raw ->
                Archives.extractTarStream(
                    rawInput = raw,
                    destDir = stageDir,
                    expectedSha256 = expectedSha256,
                    listener = Archives.ProgressListener { count, _, _ ->
                        val pct = minOf(84, 15 + (count / 60))
                        callback?.onProgress("Extracting runtime files ($count)...", pct)
                    },
                    posixOps = posixOps
                )
            }
            Log.i(TAG, "Extracted ${extraction.entryCount} entries (${extraction.format.name}) into staging dir")

            callback?.onProgress("Configuring permissions & verifying binaries...", 88)
            prepareStageRuntime(context, stageDir, posixOps)
            postProcessor?.process(stageDir)

            val nativeLibDir = runCatching {
                context?.applicationInfo?.nativeLibraryDir?.let { File(it) }
            }.getOrNull()
            val binaryCheck = ElfCheck.verifyPrefixBinaries(stageDir, nativeLibDir)
            if (!binaryCheck.success) {
                val err = "Staged runtime verification failed: ${binaryCheck.formatError()}"
                Log.e(TAG, err)
                InstallJournal.deleteRecursively(stageDir)
                InstallJournal.clear(filesDir)
                callback?.onProgress(err, 0)
                return InstallOutcome(false, err)
            }

            if (runProcessSmokeCheck && isAndroidArm64Runtime()) {
                callback?.onProgress("Running binary smoke verification...", 92)
                val smoke = ElfCheck.runSmokeChecks(stageDir)
                if (!smoke.success) {
                    val err = "Runtime smoke check failed (${smoke.message})"
                    Log.e(TAG, err)
                    InstallJournal.deleteRecursively(stageDir)
                    InstallJournal.clear(filesDir)
                    callback?.onProgress(err, 0)
                    return InstallOutcome(false, err)
                }
            }

            callback?.onProgress("Committing staged runtime...", 95)
            InstallJournal.write(journalEntry.copy(phase = InstallJournal.Phase.SWAPPING), filesDir)

            val hadExistingPrefix = livePrefix.exists()
            if (hadExistingPrefix) {
                if (backupDir.exists()) {
                    InstallJournal.deleteRecursively(backupDir)
                }
                if (!livePrefix.renameTo(backupDir)) {
                    val err = "Failed to move active runtime to temporary backup before swap"
                    Log.e(TAG, err)
                    InstallJournal.deleteRecursively(stageDir)
                    InstallJournal.clear(filesDir)
                    callback?.onProgress(err, 0)
                    return InstallOutcome(false, err)
                }
            }

            if (!stageDir.renameTo(livePrefix)) {
                Log.e(TAG, "Failed to rename ${stageDir.name} -> ${livePrefix.name}; rolling back")
                if (hadExistingPrefix && backupDir.exists()) {
                    backupDir.renameTo(livePrefix)
                }
                InstallJournal.deleteRecursively(stageDir)
                InstallJournal.write(journalEntry.copy(phase = InstallJournal.Phase.ROLLED_BACK), filesDir)
                val err = "Atomic runtime swap failed; previous installation restored."
                callback?.onProgress(err, 0)
                return InstallOutcome(false, err)
            }

            val postCheck = ElfCheck.verifyPrefixBinaries(livePrefix, nativeLibDir)
            if (!postCheck.success) {
                Log.e(TAG, "Post-swap verification failed (${postCheck.formatError()}); rolling back")
                InstallJournal.deleteRecursively(livePrefix)
                if (hadExistingPrefix && backupDir.exists()) {
                    backupDir.renameTo(livePrefix)
                }
                InstallJournal.write(journalEntry.copy(phase = InstallJournal.Phase.ROLLED_BACK), filesDir)
                val err = "Runtime swap validation failed (${postCheck.formatError()}); rolled back safely."
                callback?.onProgress(err, 0)
                return InstallOutcome(false, err)
            }

            val manifest = RuntimeManifest(
                version = runtimeVersion,
                runtimeTag = runtimeTag,
                archiveFormat = extraction.format.extension,
                sourceType = sourceType,
                archiveSha256 = extraction.sha256Hex,
                archiveBytes = extraction.extractedBytes,
                installedAtEpochMs = System.currentTimeMillis(),
                entryCount = extraction.entryCount,
                downloadUrl = downloadUrl
            )
            RuntimePackageStore.writeInstalledManifest(manifest)
            runCatching { File(filesDir, INITIALIZED_MARKER_FILE).createNewFile() }

            InstallJournal.write(journalEntry.copy(phase = InstallJournal.Phase.COMMITTED), filesDir)
            if (backupDir.exists()) {
                InstallJournal.deleteRecursively(backupDir)
            }
            InstallJournal.clear(filesDir)

            callback?.onProgress("Runtime installation complete!", 100)
            InstallOutcome(true, null, manifest)
        } catch (t: Throwable) {
            Log.e(TAG, "Staged install aborted: ${t.message}", t)
            InstallJournal.deleteRecursively(stageDir)
            // Restore existing runtime if swap had already moved it
            if (!livePrefix.exists() && backupDir.exists()) {
                backupDir.renameTo(livePrefix)
            }
            InstallJournal.clear(filesDir)
            val err = "Bootstrap extraction failed: ${t.message ?: t.javaClass.simpleName}"
            callback?.onProgress(err, 0)
            InstallOutcome(false, err)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun installFromArchiveFile(
        context: Context?,
        archiveFile: File,
        sourceType: String = "local-file",
        runtimeVersion: String = RuntimeManifest.CURRENT_RUNTIME_VERSION,
        runtimeTag: String = RuntimeManifest.CURRENT_RUNTIME_TAG,
        expectedSha256: String? = null,
        downloadUrl: String? = null,
        minRequiredBytes: Long? = null,
        runProcessSmokeCheck: Boolean = true,
        posixOps: Archives.PosixOps = Archives.DefaultPosixOps,
        postProcessor: StagePostProcessor? = null,
        callback: ProgressCallback? = null
    ): InstallOutcome {
        return installFromStream(
            context = context,
            streamProvider = { BufferedInputStream(archiveFile.inputStream(), 65536) },
            sourceType = sourceType,
            runtimeVersion = runtimeVersion,
            runtimeTag = runtimeTag,
            expectedSha256 = expectedSha256,
            downloadUrl = downloadUrl,
            minRequiredBytes = minRequiredBytes,
            runProcessSmokeCheck = runProcessSmokeCheck,
            posixOps = posixOps,
            postProcessor = postProcessor,
            callback = callback
        )
    }

    private fun prepareStageRuntime(context: Context?, stageDir: File, posixOps: Archives.PosixOps) {
        val executableTargets = listOf(
            File(stageDir, "lib/dotnet/dotnet"),
            File(stageDir, "opt/jellyfin/bin/ffmpeg"),
            File(stageDir, "opt/jellyfin/bin/ffprobe"),
            File(stageDir, "bin/dash"),
            File(stageDir, "bin/coreutils"),
            File(stageDir, "bin/dotnet")
        )
        for (bin in executableTargets) {
            if (bin.exists()) {
                posixOps.chmod(bin.absolutePath, 493) // 0755
            }
        }

        val libDir = File(stageDir, "lib")
        if (!libDir.exists()) libDir.mkdirs()
        val monoDest = File(libDir, "libMonoPosixHelper.so")
        if (!monoDest.exists() && context != null) {
            val copiedFromNative = runCatching {
                val nativeLib = File(context.applicationInfo.nativeLibraryDir, "libMonoPosixHelper.so")
                if (nativeLib.isFile) {
                    nativeLib.inputStream().use { input ->
                        FileOutputStream(monoDest).use { out -> input.copyTo(out) }
                    }
                    true
                } else {
                    false
                }
            }.getOrDefault(false)

            if (!copiedFromNative) {
                runCatching {
                    context.assets.open("libMonoPosixHelper.so").use { input ->
                        FileOutputStream(monoDest).use { out -> input.copyTo(out) }
                    }
                }
            }
        }
        if (monoDest.exists()) {
            posixOps.chmod(monoDest.absolutePath, 493) // 0755
        }

        repairExpatSymlinks(libDir, posixOps)
    }

    @JvmStatic
    @JvmOverloads
    fun repairExpatSymlinks(libDir: File, posixOps: Archives.PosixOps = Archives.DefaultPosixOps) {
        if (!libDir.exists() || !libDir.isDirectory) return
        val expatLink = File(libDir, "libexpat.so.1")
        val needsRepair = try {
            !expatLink.exists() || !expatLink.canonicalFile.exists()
        } catch (_: Throwable) {
            true
        }
        if (needsRepair) {
            val candidate = libDir.listFiles { _, name ->
                name.startsWith("libexpat.so.1.") && !name.endsWith(".tmp")
            }?.firstOrNull { it.isFile && it.length() > 0L }
            if (candidate != null) {
                runCatching {
                    expatLink.delete()
                    posixOps.symlink(candidate.name, expatLink.absolutePath)
                }
            }
        }
        val expatSo = File(libDir, "libexpat.so")
        if (!expatSo.exists() && expatLink.exists()) {
            runCatching { posixOps.symlink("libexpat.so.1", expatSo.absolutePath) }
        }
    }

    private fun existingAncestor(dir: File): File? {
        var cur: File? = dir
        while (cur != null && !cur.exists()) {
            cur = cur.parentFile
        }
        return cur
    }

    private fun isAndroidArm64Runtime(): Boolean {
        val arch = (System.getProperty("os.arch") ?: "").lowercase(Locale.ROOT)
        val vm = (System.getProperty("java.vm.name") ?: "").lowercase(Locale.ROOT)
        return (arch.contains("aarch64") || arch.contains("arm64")) &&
            (vm.contains("dalvik") || vm.contains("art"))
    }
}
