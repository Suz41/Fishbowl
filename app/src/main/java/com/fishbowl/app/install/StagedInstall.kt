package com.fishbowl.app.install

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.fishbowl.app.core.AppPaths
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Atomic, staged Jellyfin runtime installer and updater with journaled rollback,
 * cross-process transaction locking, adaptive RAM/thermal extraction parallelism,
 * and optional two-phase `PENDING_VERIFICATION` preservation until strict server readiness.
 */
object StagedInstall {
    private const val TAG = "StagedInstall"
    private const val CLEAN_MIN_REQUIRED_BYTES = 600L * 1024L * 1024L
    private const val UPGRADE_MIN_REQUIRED_BYTES = 850L * 1024L * 1024L
    private const val INITIALIZED_MARKER_FILE = ".jellyfin_initialized_v12.4.0"
    private const val LOW_RAM_THRESHOLD_BYTES = 512L * 1024L * 1024L
    private const val MODERATE_RAM_THRESHOLD_BYTES = 900L * 1024L * 1024L

    private val transactionActive = AtomicBoolean(false)

    fun interface ProgressCallback {
        fun onProgress(statusMessage: String, percent: Int)
    }

    fun interface StagePostProcessor {
        fun process(stagePrefixDir: File)
    }

    data class ComponentSource(
        val id: String,
        val expectedSha256: String,
        val compressedBytes: Long,
        val streamProvider: () -> InputStream
    )

    data class InstallOutcome @JvmOverloads constructor(
        val success: Boolean,
        val errorMessage: String? = null,
        val manifest: RuntimeManifest? = null,
        val pendingVerification: Boolean = false,
        val smokeResult: ElfCheck.SmokeResult? = null
    )

    /**
     * Selects safe extraction worker count from available memory, thermal status, and CPU cores.
     * - Severe/critical thermal (`>= 3`) or `< 512 MiB` free RAM -> `1` worker (minimal memory/heat).
     * - Moderate thermal (`2`) or `< 900 MiB` free RAM -> at most `2` workers.
     * - Cool/light thermal with healthy RAM -> up to `preferredMax` (bounded by cores & components).
     */
    @JvmStatic
    @JvmOverloads
    fun selectExtractionWorkers(
        componentCount: Int,
        cpuCores: Int,
        availableRamBytes: Long,
        thermalStatus: Int,
        preferredMax: Int = 3
    ): Int {
        if (componentCount <= 1 || cpuCores <= 1 || preferredMax <= 1) return 1
        if (thermalStatus >= 3) return 1
        if (availableRamBytes in 0L until LOW_RAM_THRESHOLD_BYTES) return 1
        var maxWorkers = preferredMax.coerceIn(1, minOf(4, componentCount, cpuCores))
        if (thermalStatus == 2 || availableRamBytes in 0L until MODERATE_RAM_THRESHOLD_BYTES) {
            maxWorkers = minOf(maxWorkers, 2)
        }
        return maxOf(1, maxWorkers)
    }

    /**
     * Returns available bytes, or `-1L` if the filesystem could not be queried at all.
     * Note: returning `0L` means the disk is genuinely full and must fail storage preflight.
     */
    @JvmStatic
    fun getAvailableBytes(dir: File): Long {
        val probe = existingAncestor(dir) ?: return -1L
        val statFsBytes = runCatching { StatFs(probe.absolutePath).availableBytes }.getOrElse { -1L }
        val usableBytes = runCatching { probe.usableSpace }.getOrElse { -1L }
        if (statFsBytes < 0L && usableBytes < 0L) return -1L
        return maxOf(statFsBytes, usableBytes, 0L)
    }

    @JvmStatic
    fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val z = (63 - java.lang.Long.numberOfLeadingZeros(bytes)) / 10
        return String.format(Locale.US, "%.1f %cB", bytes.toDouble() / (1L shl (z * 10)), " KMGTPE"[z])
    }

    @JvmStatic
    fun isTransactionActive(): Boolean = transactionActive.get()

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
        isCancelled: (() -> Boolean)? = null,
        requireFullOfflineLayout: Boolean = false,
        keepBackupUntilReadinessVerified: Boolean = false
    ): InstallOutcome {
        if (context != null) {
            AppPaths.init(context)
        }
        val filesDir = AppPaths.filesDir
        val tx = beginTransaction(filesDir, runtimeVersion, minRequiredBytes, callback)
            ?: return InstallOutcome(false, lastBeginError.get() ?: "Preflight failed")

        return try {
            callback?.onProgress("Streaming and extracting runtime archive...", 15)
            val tExtract0 = System.nanoTime()
            val extraction: ExtractionResult = streamProvider().use { raw ->
                Archives.extractTarStream(
                    rawInput = raw,
                    destDir = tx.stageDir,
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

            val manifest = RuntimeManifest(
                version = runtimeVersion,
                runtimeTag = runtimeTag,
                archiveFormat = extraction.format.extension,
                sourceType = sourceType,
                archiveSha256 = extraction.sha256Hex,
                archiveBytes = if (compressedTotalBytes > 0L) compressedTotalBytes else extraction.extractedBytes,
                installedAtEpochMs = System.currentTimeMillis(),
                entryCount = extraction.entryCount,
                downloadUrl = downloadUrl,
                layout = "single-solid"
            )
            finishTransaction(
                context = context,
                tx = tx,
                extractMs = extractMs,
                manifest = manifest,
                runProcessSmokeCheck = runProcessSmokeCheck,
                requireFullOfflineLayout = requireFullOfflineLayout,
                keepBackupUntilReadinessVerified = keepBackupUntilReadinessVerified,
                posixOps = posixOps,
                postProcessor = postProcessor,
                callback = callback,
                isCancelled = isCancelled
            )
        } catch (t: Throwable) {
            abortTransaction(tx, t, callback)
        } finally {
            releaseTransactionLock(tx)
        }
    }

    /**
     * Installs from independent disjoint component TAR.XZ/TAR.GZ archives with per-component
     * SHA-256 verification and optional bounded parallel extraction.
     */
    @JvmStatic
    @JvmOverloads
    fun installFromComponents(
        context: Context?,
        components: List<ComponentSource>,
        sourceType: String,
        runtimeVersion: String = RuntimeManifest.CURRENT_RUNTIME_VERSION,
        runtimeTag: String = RuntimeManifest.CURRENT_RUNTIME_TAG,
        combinedSha256: String,
        compressedTotalBytes: Long,
        workers: Int = 1,
        minRequiredBytes: Long? = null,
        runProcessSmokeCheck: Boolean = true,
        requireFullOfflineLayout: Boolean = false,
        posixOps: Archives.PosixOps = Archives.DefaultPosixOps,
        postProcessor: StagePostProcessor? = null,
        callback: ProgressCallback? = null,
        isCancelled: (() -> Boolean)? = null,
        keepBackupUntilReadinessVerified: Boolean = false
    ): InstallOutcome {
        require(components.isNotEmpty()) { "Component archive list must not be empty" }
        if (context != null) {
            AppPaths.init(context)
        }
        val filesDir = AppPaths.filesDir
        val tx = beginTransaction(filesDir, runtimeVersion, minRequiredBytes, callback)
            ?: return InstallOutcome(false, lastBeginError.get() ?: "Preflight failed")

        val safeWorkers = workers.coerceIn(1, minOf(4, components.size))
        return try {
            if (!tx.stageDir.exists() && !tx.stageDir.mkdirs() && !tx.stageDir.isDirectory) {
                throw java.io.IOException("Failed to create staging directory: ${tx.stageDir.absolutePath}")
            }
            callback?.onProgress("Extracting $sourceType components ($safeWorkers worker${if (safeWorkers > 1) "s" else ""})...", 15)
            val tExtract0 = System.nanoTime()
            val totalEntries = AtomicLong(0L)
            val totalBytesDone = AtomicLong(0L)
            val firstError = AtomicReference<Throwable?>(null)
            val progressLock = Any()
            val compBytesMap = HashMap<String, Long>(components.size)
            val totalCompBytes = if (compressedTotalBytes > 0L) compressedTotalBytes else components.sumOf { maxOf(0L, it.compressedBytes) }

            val runComponent: (ComponentSource) -> ExtractionResult = { comp ->
                if (isCancelled?.invoke() == true || firstError.get() != null) {
                    throw InterruptedIOException("Runtime installation cancelled")
                }
                comp.streamProvider().use { raw ->
                    Archives.extractTarStream(
                        rawInput = raw,
                        destDir = tx.stageDir,
                        expectedSha256 = comp.expectedSha256,
                        listener = Archives.ProgressListener { _, bytesRead, _ ->
                            val sumBytes = synchronized(progressLock) {
                                compBytesMap[comp.id] = bytesRead
                                compBytesMap.values.sum()
                            }
                            val pct = if (totalCompBytes > 0L) {
                                (15 + ((sumBytes * 65L) / totalCompBytes).toInt()).coerceIn(15, 80)
                            } else {
                                40
                            }
                            val mbDone = sumBytes / (1024L * 1024L)
                            val mbTot = maxOf(mbDone, totalCompBytes / (1024L * 1024L))
                            val label = if (totalCompBytes > 0L) {
                                "Extracting ${comp.id} ($mbDone/$mbTot MB)..."
                            } else {
                                "Extracting ${comp.id}..."
                            }
                            callback?.onProgress(label, pct)
                        },
                        posixOps = posixOps,
                        compressedTotalBytes = comp.compressedBytes,
                        isCancelled = { (isCancelled?.invoke() == true) || firstError.get() != null }
                    )
                }.also { res ->
                    totalEntries.addAndGet(res.entryCount.toLong())
                    totalBytesDone.addAndGet(res.extractedBytes)
                    synchronized(progressLock) {
                        if (comp.compressedBytes > 0L) {
                            compBytesMap[comp.id] = comp.compressedBytes
                        }
                    }
                }
            }

            val orderedComponents = if (safeWorkers > 1) {
                components.sortedByDescending { it.compressedBytes }
            } else {
                components
            }
            val formatExt = if (safeWorkers <= 1) {
                var lastFormat = ArchiveFormat.XZ
                for (comp in orderedComponents) {
                    lastFormat = runComponent(comp).format
                }
                lastFormat.extension
            } else {
                val pool = Executors.newFixedThreadPool(safeWorkers)
                try {
                    val futures = ArrayList<Future<ExtractionResult>>(orderedComponents.size)
                    for (comp in orderedComponents) {
                        futures.add(pool.submit<ExtractionResult> {
                            try {
                                runComponent(comp)
                            } catch (t: Throwable) {
                                firstError.compareAndSet(null, t)
                                throw t
                            }
                        })
                    }
                    var lastFormat = ArchiveFormat.XZ
                    for (f in futures) {
                        lastFormat = f.get().format
                    }
                    lastFormat.extension
                } finally {
                    pool.shutdownNow()
                }
            }

            firstError.get()?.let { throw it }
            val extractMs = (System.nanoTime() - tExtract0) / 1_000_000L
            Log.i(
                TAG,
                "Extracted ${totalEntries.get()} entries across ${components.size} components (workers=$safeWorkers) in ${extractMs}ms"
            )

            val compDigestMap = LinkedHashMap<String, String>(components.size)
            for (c in components) {
                val norm = Archives.normalizeHexDigest(c.expectedSha256)
                if (norm.length == 64) {
                    compDigestMap[c.id] = norm
                }
            }
            val manifest = RuntimeManifest(
                version = runtimeVersion,
                runtimeTag = runtimeTag,
                archiveFormat = formatExt,
                sourceType = sourceType,
                archiveSha256 = combinedSha256,
                archiveBytes = if (totalCompBytes > 0L) totalCompBytes else totalBytesDone.get(),
                installedAtEpochMs = System.currentTimeMillis(),
                entryCount = totalEntries.get().toInt(),
                layout = "split-components",
                componentDigests = compDigestMap
            )
            finishTransaction(
                context = context,
                tx = tx,
                extractMs = extractMs,
                manifest = manifest,
                runProcessSmokeCheck = runProcessSmokeCheck,
                requireFullOfflineLayout = requireFullOfflineLayout,
                keepBackupUntilReadinessVerified = keepBackupUntilReadinessVerified,
                posixOps = posixOps,
                postProcessor = postProcessor,
                callback = callback,
                isCancelled = isCancelled
            )
        } catch (t: Throwable) {
            abortTransaction(tx, t, callback)
        } finally {
            releaseTransactionLock(tx)
        }
    }

    private data class InstallTx(
        val filesDir: File,
        val livePrefix: File,
        val stageDir: File,
        val backupDir: File,
        val manifestBackupFile: File,
        val journalEntry: InstallJournal.Entry,
        val previousJournalEntry: InstallJournal.Entry?,
        val startNs: Long,
        val lockRaf: RandomAccessFile?,
        val fileLock: FileLock?,
        @Volatile var swapped: Boolean = false
    )

    private val lastBeginError = ThreadLocal<String?>()

    private fun beginTransaction(
        filesDir: File,
        runtimeVersion: String,
        minRequiredBytes: Long?,
        callback: ProgressCallback?
    ): InstallTx? {
        lastBeginError.set(null)
        if (!filesDir.exists() && !filesDir.mkdirs() && !filesDir.isDirectory) {
            lastBeginError.set("Cannot create app files directory: ${filesDir.absolutePath}")
            return null
        }

        if (!transactionActive.compareAndSet(false, true)) {
            val err = "Another runtime installation is already in progress."
            lastBeginError.set(err)
            callback?.onProgress(err, 0)
            return null
        }

        var lockRaf: RandomAccessFile? = null
        var fileLock: FileLock? = null
        try {
            val lockFile = InstallJournal.getLockFile(filesDir)
            lockRaf = RandomAccessFile(lockFile, "rw")
            fileLock = lockRaf.channel.tryLock()
            if (fileLock == null) {
                runCatching { lockRaf.close() }
                transactionActive.set(false)
                val err = "Another runtime installation transaction holds the install lock."
                lastBeginError.set(err)
                callback?.onProgress(err, 0)
                return null
            }
        } catch (t: Throwable) {
            runCatching { lockRaf?.close() }
            // Do not fail on restricted filesystems that throw on fcntl lock; in-process guard remains active.
            Log.w(TAG, "File lock unavailable, relying on in-process guard: ${t.message}")
            lockRaf = null
            fileLock = null
        }

        val tStart = System.nanoTime()
        InstallJournal.recoverIfNeeded(filesDir)
        val previousEntry = InstallJournal.read(filesDir)?.takeIf {
            it.phase == InstallJournal.Phase.PENDING_VERIFICATION &&
                it.backupPath.isNotBlank() &&
                InstallJournal.isPrefixHealthy(File(it.backupPath))
        }

        val livePrefix = AppPaths.prefixDir
        val requiredFree = minRequiredBytes ?: if (livePrefix.exists()) UPGRADE_MIN_REQUIRED_BYTES else CLEAN_MIN_REQUIRED_BYTES
        val available = getAvailableBytes(filesDir)
        Log.i(TAG, "Available internal storage: ${if (available >= 0L) formatSize(available) else "unknown"} (required=${formatSize(requiredFree)})")
        if (available in 0 until requiredFree) {
            val err = "Insufficient internal storage: ${formatSize(available)} free, but at least ${formatSize(requiredFree)} is required."
            lastBeginError.set(err)
            callback?.onProgress(err, 0)
            runCatching { fileLock?.release() }
            runCatching { lockRaf?.close() }
            transactionActive.set(false)
            return null
        }

        val txId = System.currentTimeMillis().toString()
        val stageDir = File(filesDir, "usr.staging.$txId")
        val backupDir = File(filesDir, "usr.old.$txId")
        val manifestBackup = File(filesDir, ".fishbowl_manifest.bak.$txId")
        val entry = InstallJournal.Entry(
            phase = InstallJournal.Phase.STAGING,
            stagingPath = stageDir.absolutePath,
            livePath = livePrefix.absolutePath,
            backupPath = backupDir.absolutePath,
            targetVersion = runtimeVersion,
            timestampMs = System.currentTimeMillis(),
            previousManifestPath = manifestBackup.absolutePath
        )
        InstallJournal.write(entry, filesDir)
        return InstallTx(filesDir, livePrefix, stageDir, backupDir, manifestBackup, entry, previousEntry, tStart, lockRaf, fileLock)
    }

    private fun restoreOrClearJournalBeforeSwap(tx: InstallTx) {
        val prev = tx.previousJournalEntry
        if (prev != null && prev.backupPath.isNotBlank() && InstallJournal.isPrefixHealthy(File(prev.backupPath))) {
            InstallJournal.write(prev, tx.filesDir)
        } else {
            InstallJournal.clear(tx.filesDir)
        }
    }

    private fun releaseTransactionLock(tx: InstallTx) {
        runCatching { tx.fileLock?.release() }
        runCatching { tx.lockRaf?.close() }
        transactionActive.set(false)
    }

    private fun finishTransaction(
        context: Context?,
        tx: InstallTx,
        extractMs: Long,
        manifest: RuntimeManifest,
        runProcessSmokeCheck: Boolean,
        requireFullOfflineLayout: Boolean,
        keepBackupUntilReadinessVerified: Boolean,
        posixOps: Archives.PosixOps,
        postProcessor: StagePostProcessor?,
        callback: ProgressCallback?,
        isCancelled: (() -> Boolean)?
    ): InstallOutcome {
        if (isCancelled?.invoke() == true) {
            throw InterruptedIOException("Runtime installation cancelled")
        }

        callback?.onProgress("Configuring permissions & applying patches...", 82)
        val tPrep0 = System.nanoTime()
        prepareStageRuntime(context, tx.stageDir, posixOps)
        val prepMs = (System.nanoTime() - tPrep0) / 1_000_000L

        val tPatch0 = System.nanoTime()
        postProcessor?.process(tx.stageDir)
        val patchMs = (System.nanoTime() - tPatch0) / 1_000_000L

        if (isCancelled?.invoke() == true) {
            throw InterruptedIOException("Runtime installation cancelled")
        }

        callback?.onProgress("Verifying ELF shared libraries...", 88)
        val tElf0 = System.nanoTime()
        val nativeLibDir = runCatching {
            context?.applicationInfo?.nativeLibraryDir?.let { File(it) }
        }.getOrNull()
        val binaryCheck = ElfCheck.verifyPrefixBinaries(tx.stageDir, nativeLibDir)
        val elfMs = (System.nanoTime() - tElf0) / 1_000_000L
        if (!binaryCheck.success) {
            val err = "Staged runtime verification failed: ${binaryCheck.formatError()}"
            Log.e(TAG, err)
            InstallJournal.deleteRecursively(tx.stageDir)
            restoreOrClearJournalBeforeSwap(tx)
            callback?.onProgress(err, 0)
            return InstallOutcome(false, err)
        }

        if (requireFullOfflineLayout) {
            val missing = verifyOfflineLayoutFiles(tx.stageDir)
            if (missing.isNotEmpty()) {
                val err = "Offline runtime bundle incomplete; missing: ${missing.joinToString(", ")}"
                Log.e(TAG, err)
                InstallJournal.deleteRecursively(tx.stageDir)
                restoreOrClearJournalBeforeSwap(tx)
                callback?.onProgress(err, 0)
                return InstallOutcome(false, err)
            }
        }

        var smokeMs = 0L
        var smokeResult: ElfCheck.SmokeResult? = null
        if (runProcessSmokeCheck && isAndroidArm64Runtime()) {
            callback?.onProgress("Running binary smoke verification...", 92)
            val tSmoke0 = System.nanoTime()
            val smoke = ElfCheck.runSmokeChecks(tx.stageDir, 10L, nativeLibDir, AppPaths.homeDir)
            smokeResult = smoke
            smokeMs = (System.nanoTime() - tSmoke0) / 1_000_000L
            if (!smoke.success) {
                val err = "Runtime smoke check failed (${smoke.message})"
                Log.e(TAG, "$err\n${smoke.diagnostics}")
                InstallJournal.deleteRecursively(tx.stageDir)
                restoreOrClearJournalBeforeSwap(tx)
                callback?.onProgress(err, 0)
                return InstallOutcome(false, err, smokeResult = smoke)
            }
        }

        callback?.onProgress("Committing staged runtime...", 95)
        val tSwap0 = System.nanoTime()

        val hadExistingPrefix = tx.livePrefix.exists()
        val hadHealthyBackup = hadExistingPrefix && InstallJournal.isPrefixHealthy(tx.livePrefix)
        if (hadHealthyBackup) {
            val currentManifestFile = RuntimePackageStore.getManifestFile()
            if (currentManifestFile.isFile) {
                runCatching {
                    InstallJournal.writeAtomically(tx.manifestBackupFile, currentManifestFile.readText(Charsets.UTF_8))
                }
            }
        }

        InstallJournal.write(tx.journalEntry.copy(phase = InstallJournal.Phase.SWAPPING), tx.filesDir)

        if (hadExistingPrefix) {
            if (tx.backupDir.exists()) {
                InstallJournal.deleteRecursively(tx.backupDir)
            }
            if (!tx.livePrefix.renameTo(tx.backupDir)) {
                val err = "Failed to move active runtime to temporary backup before swap"
                Log.e(TAG, err)
                InstallJournal.deleteRecursively(tx.stageDir)
                runCatching { tx.manifestBackupFile.delete() }
                restoreOrClearJournalBeforeSwap(tx)
                callback?.onProgress(err, 0)
                return InstallOutcome(false, err, smokeResult = smokeResult)
            }
            tx.swapped = true
        }

        if (!tx.stageDir.renameTo(tx.livePrefix)) {
            Log.e(TAG, "Failed to rename ${tx.stageDir.name} -> ${tx.livePrefix.name}; rolling back")
            if (hadExistingPrefix && tx.backupDir.exists()) {
                tx.backupDir.renameTo(tx.livePrefix)
            }
            InstallJournal.deleteRecursively(tx.stageDir)
            runCatching { tx.manifestBackupFile.delete() }
            InstallJournal.write(tx.journalEntry.copy(phase = InstallJournal.Phase.ROLLED_BACK), tx.filesDir)
            restoreOrClearJournalBeforeSwap(tx)
            com.fishbowl.app.core.NativeExecutables.syncNativeExecutableLinks(nativeLibDir, tx.livePrefix)
            val err = "Atomic runtime swap failed; previous installation restored."
            callback?.onProgress(err, 0)
            return InstallOutcome(false, err, smokeResult = smokeResult)
        }

        if (!ElfCheck.verifyCoreFilesExist(tx.livePrefix)) {
            Log.e(TAG, "Post-swap core binary verification failed; rolling back")
            InstallJournal.deleteRecursively(tx.livePrefix)
            if (hadExistingPrefix && tx.backupDir.exists()) {
                tx.backupDir.renameTo(tx.livePrefix)
            }
            runCatching { tx.manifestBackupFile.delete() }
            InstallJournal.write(tx.journalEntry.copy(phase = InstallJournal.Phase.ROLLED_BACK), tx.filesDir)
            restoreOrClearJournalBeforeSwap(tx)
            com.fishbowl.app.core.NativeExecutables.syncNativeExecutableLinks(nativeLibDir, tx.livePrefix)
            val err = "Runtime swap validation failed; rolled back safely."
            callback?.onProgress(err, 0)
            return InstallOutcome(false, err, smokeResult = smokeResult)
        }
        val swapMs = (System.nanoTime() - tSwap0) / 1_000_000L

        RuntimePackageStore.writeInstalledManifest(manifest)
        com.fishbowl.app.core.NativeExecutables.syncNativeExecutableLinks(nativeLibDir, tx.livePrefix)
        runCatching { File(tx.filesDir, INITIALIZED_MARKER_FILE).createNewFile() }

        val deferCleanup = keepBackupUntilReadinessVerified && hadHealthyBackup && tx.backupDir.exists()
        var cleanupMs = 0L
        if (deferCleanup) {
            // Preserve usr.old.* and manifest backup until Jellyfin passes strict 4-endpoint readiness checks.
            InstallJournal.write(
                tx.journalEntry.copy(phase = InstallJournal.Phase.PENDING_VERIFICATION, timestampMs = System.currentTimeMillis()),
                tx.filesDir
            )
            Log.i(TAG, "Preserving previous runtime ${tx.backupDir.name} until strict server readiness checks pass.")
        } else {
            InstallJournal.write(tx.journalEntry.copy(phase = InstallJournal.Phase.COMMITTED), tx.filesDir)
            val tClean0 = System.nanoTime()
            if (tx.backupDir.exists()) {
                InstallJournal.deleteRecursively(tx.backupDir)
            }
            runCatching { tx.manifestBackupFile.delete() }
            InstallJournal.clear(tx.filesDir)
            cleanupMs = (System.nanoTime() - tClean0) / 1_000_000L
        }

        val totalMs = (System.nanoTime() - tx.startNs) / 1_000_000L
        Log.i(
            TAG,
            "[INSTALL_BENCH] layout=${manifest.layout} pendingVerify=$deferCleanup total=${totalMs}ms extract=${extractMs}ms prep=${prepMs}ms patch=${patchMs}ms elf=${elfMs}ms smoke=${smokeMs}ms swap=${swapMs}ms cleanOld=${cleanupMs}ms"
        )
        callback?.onProgress(
            if (deferCleanup) "Runtime staged; awaiting server readiness verification..." else "Runtime installation complete!",
            100
        )
        return InstallOutcome(true, null, manifest, pendingVerification = deferCleanup, smokeResult = smokeResult)
    }

    private fun abortTransaction(tx: InstallTx, t: Throwable, callback: ProgressCallback?): InstallOutcome {
        val cause = if (t is java.util.concurrent.ExecutionException && t.cause != null) t.cause!! else t
        Log.e(TAG, "Staged install aborted: ${cause.message}", cause)
        InstallJournal.deleteRecursively(tx.stageDir)
        if (!tx.livePrefix.exists() && tx.backupDir.exists()) {
            tx.backupDir.renameTo(tx.livePrefix)
        }
        runCatching { tx.manifestBackupFile.delete() }
        if (!tx.swapped) {
            restoreOrClearJournalBeforeSwap(tx)
        } else {
            InstallJournal.clear(tx.filesDir)
        }
        val err = "Bootstrap extraction failed: ${cause.message ?: cause.javaClass.simpleName}"
        callback?.onProgress(err, 0)
        return InstallOutcome(false, err)
    }

    @JvmStatic
    fun verifyOfflineLayoutFiles(prefixRoot: File): List<String> {
        val required = listOf(
            "lib/jellyfin/jellyfin.dll",
            "lib/jellyfin/Jellyfin.Database.Providers.Sqlite.dll",
            "lib/jellyfin/Emby.Server.Implementations.dll",
            "lib/jellyfin/Jellyfin.LiveTv.dll",
            "lib/jellyfin/MediaBrowser.MediaEncoding.dll",
            "lib/jellyfin/jellyfin-web/index.html",
            "lib/dotnet/dotnet",
            "lib/libe_sqlite3.so",
            "lib/libssl.so.3",
            "lib/libcrypto.so.3",
            "etc/tls/cert.pem",
            "opt/jellyfin/bin/ffmpeg",
            "opt/jellyfin/bin/ffprobe"
        )
        return required.filter { rel ->
            val f = File(prefixRoot, rel)
            !f.isFile || f.length() == 0L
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
        isCancelled: (() -> Boolean)? = null,
        keepBackupUntilReadinessVerified: Boolean = false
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
            isCancelled = isCancelled,
            keepBackupUntilReadinessVerified = keepBackupUntilReadinessVerified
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
        // Do NOT recreate unversioned libexpat.so: it shadows Android /system/lib64/libexpat.so
        // when LD_LIBRARY_PATH lists $PREFIX/lib first and libmediandk.so pulls in system libs.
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
