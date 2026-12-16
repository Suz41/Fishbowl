package com.fishbowl.app.install

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.fishbowl.app.core.AppPaths
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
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
        callback: ProgressCallback? = null,
        compressedTotalBytes: Long = -1L,
        preverifiedSha256: String? = null,
        isCancelled: (() -> Boolean)? = null
    ): InstallOutcome {
        if (context != null) {
            AppPaths.init(context)
        }
        val filesDir = AppPaths.filesDir
        if (!filesDir.exists() && !filesDir.mkdirs()) {
            return InstallOutcome(false, "Cannot create app files directory: ${filesDir.absolutePath}")
        }

        val tStart = System.nanoTime()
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
            val tExtract0 = System.nanoTime()
            val extraction: ExtractionResult = streamProvider().use { raw ->
                Archives.extractTarStream(
                    rawInput = raw,
                    destDir = stageDir,
                    expectedSha256 = expectedSha256,
                    listener = Archives.ProgressListener { count, bytesRead, msg ->
                        val pct = if (compressedTotalBytes > 0L) {
                            (15 + ((bytesRead * 65L) / compressedTotalBytes).toInt()).coerceIn(15, 80)
                        } else {
                            minOf(80, 15 + (count / 60))
                        }
                        callback?.onProgress(msg, pct)
                    },
                    posixOps = posixOps,
                    preverifiedSha256 = preverifiedSha256,
                    compressedTotalBytes = compressedTotalBytes,
                    isCancelled = isCancelled
                )
            }
            val extractMs = (System.nanoTime() - tExtract0) / 1_000_000L
            Log.i(TAG, "Extracted ${extraction.entryCount} entries (${extraction.format.name}) into staging dir in ${extractMs}ms")

            if (isCancelled?.invoke() == true) {
                throw java.io.InterruptedIOException("Runtime installation cancelled")
            }

            callback?.onProgress("Configuring permissions & applying patches...", 82)
            val tPrep0 = System.nanoTime()
            prepareStageRuntime(context, stageDir, posixOps)
            val prepMs = (System.nanoTime() - tPrep0) / 1_000_000L

            val tPatch0 = System.nanoTime()
            postProcessor?.process(stageDir)
            val patchMs = (System.nanoTime() - tPatch0) / 1_000_000L

            if (isCancelled?.invoke() == true) {
                throw java.io.InterruptedIOException("Runtime installation cancelled")
            }

            callback?.onProgress("Verifying ELF shared libraries...", 88)
            val tElf0 = System.nanoTime()
            val nativeLibDir = runCatching {
                context?.applicationInfo?.nativeLibraryDir?.let { File(it) }
            }.getOrNull()
            val binaryCheck = ElfCheck.verifyPrefixBinaries(stageDir, nativeLibDir)
            val elfMs = (System.nanoTime() - tElf0) / 1_000_000L
            if (!binaryCheck.success) {
                val err = "Staged runtime verification failed: ${binaryCheck.formatError()}"
                Log.e(TAG, err)
                InstallJournal.deleteRecursively(stageDir)
                InstallJournal.clear(filesDir)
                callback?.onProgress(err, 0)
                return InstallOutcome(false, err)
            }

            var smokeMs = 0L
            if (runProcessSmokeCheck && isAndroidArm64Runtime()) {
                callback?.onProgress("Running binary smoke verification...", 92)
                val tSmoke0 = System.nanoTime()
                val smoke = ElfCheck.runSmokeChecks(stageDir)
                smokeMs = (System.nanoTime() - tSmoke0) / 1_000_000L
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
            val tSwap0 = System.nanoTime()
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

            if (!ElfCheck.verifyCoreFilesExist(livePrefix)) {
                Log.e(TAG, "Post-swap core binary verification failed; rolling back")
                InstallJournal.deleteRecursively(livePrefix)
                if (hadExistingPrefix && backupDir.exists()) {
                    backupDir.renameTo(livePrefix)
                }
                InstallJournal.write(journalEntry.copy(phase = InstallJournal.Phase.ROLLED_BACK), filesDir)
                val err = "Runtime swap validation failed; rolled back safely."
                callback?.onProgress(err, 0)
                return InstallOutcome(false, err)
            }
            val swapMs = (System.nanoTime() - tSwap0) / 1_000_000L

            val manifest = RuntimeManifest(
                version = runtimeVersion,
                runtimeTag = runtimeTag,
                archiveFormat = extraction.format.extension,
                sourceType = sourceType,
                archiveSha256 = extraction.sha256Hex,
                archiveBytes = if (compressedTotalBytes > 0L) compressedTotalBytes else extraction.extractedBytes,
                installedAtEpochMs = System.currentTimeMillis(),
                entryCount = extraction.entryCount,
                downloadUrl = downloadUrl
            )
            RuntimePackageStore.writeInstalledManifest(manifest)
            runCatching { File(filesDir, INITIALIZED_MARKER_FILE).createNewFile() }

            InstallJournal.write(journalEntry.copy(phase = InstallJournal.Phase.COMMITTED), filesDir)
            val tClean0 = System.nanoTime()
            if (backupDir.exists()) {
                InstallJournal.deleteRecursively(backupDir)
            }
            InstallJournal.clear(filesDir)
            val cleanupMs = (System.nanoTime() - tClean0) / 1_000_000L
            val totalMs = (System.nanoTime() - tStart) / 1_000_000L

            Log.i(
                TAG,
                "[INSTALL_BENCH] total=${totalMs}ms extract=${extractMs}ms prep=${prepMs}ms patch=${patchMs}ms elf=${elfMs}ms smoke=${smokeMs}ms swap=${swapMs}ms cleanOld=${cleanupMs}ms"
            )
            callback?.onProgress("Runtime installation complete!", 100)
            InstallOutcome(true, null, manifest)
        } catch (t: Throwable) {
            Log.e(TAG, "Staged install aborted: ${t.message}", t)
            InstallJournal.deleteRecursively(stageDir)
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
        callback: ProgressCallback? = null,
        preverifiedSha256: String? = null,
        isCancelled: (() -> Boolean)? = null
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
            callback = callback,
            compressedTotalBytes = archiveFile.length(),
            preverifiedSha256 = preverifiedSha256,
            isCancelled = isCancelled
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
                        BufferedOutputStream(FileOutputStream(monoDest), 65536).use { out -> input.copyTo(out, 65536) }
                    }
                    true
                } else {
                    false
                }
            }.getOrDefault(false)

            if (!copiedFromNative) {
                runCatching {
                    context.assets.open("libMonoPosixHelper.so").use { input ->
                        BufferedOutputStream(FileOutputStream(monoDest), 65536).use { out -> input.copyTo(out, 65536) }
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
