package com.fishbowl.app.jellyfin

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.fishbowl.app.MediaStorageManager
import com.fishbowl.app.StorageDriveHelper
import com.fishbowl.app.core.AppPaths
import com.fishbowl.app.storage.StorageHealthChecker
import com.fishbowl.app.ui.StorageScreen
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Authenticated, storage-aware library synchronization engine for Jellyfin.
 *
 * Supports:
 * - **Quick Scan**: Walks accessible media directories, skips symlinks and temporary staging folders,
 *   diffs file timestamps/sizes against a persisted snapshot cache, and sends targeted
 *   `POST /Library/Media/Updated` notifications.
 * - **Full Scan**: Runs `StorageHealthChecker` pre-flight validation across all configured library
 *   roots, refuses to trigger `POST /Library/Refresh` while external drives are disconnected or
 *   storage permissions are revoked (unless explicitly confirmed by the user), polls `/ScheduledTasks`
 *   for real progress, and reconciles scanned disk files against Jellyfin's database.
 */
object JellyfinLibrarySync {

    private const val TAG = "JellyfinLibrarySync"
    private const val SNAPSHOT_PREFS = "fishbowl_library_sync_cache"
    private const val KEY_SNAPSHOT_JSON = "snapshot_v1"
    private const val KEY_STALE_NOTIFIED = "stale_notified_v1"
    private const val UPDATE_BATCH_SIZE = 50

    private val NON_VIDEO_MEDIA_EXTENSIONS = setOf(
        ".strm",
        ".mp3", ".flac", ".m4a", ".aac", ".ogg", ".opus", ".wav", ".alac", ".wma",
        ".epub", ".cbz", ".cbr", ".pdf", ".m4b", ".azw3", ".mobi"
    )

    private val IGNORED_DIR_NAMES = setOf(
        MediaStorageManager.QUARANTINE_DIR_NAME,
        ".fishbowl_quarantine",
        ".thumbnails",
        ".staging",
        ".trash",
        ".Trash-1000",
        "Downloads"
    )

    private val activeScanFlag = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val asyncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "fishbowl-jellyfin-sync").apply { isDaemon = true }
    }

    @JvmStatic
    @Volatile
    var pollIntervalMs: Long = 500L

    @JvmStatic
    @Volatile
    var maxPollDurationMs: Long = 180_000L

    @JvmStatic
    @Volatile
    var idleConfirmationPolls: Int = 4

    @JvmStatic
    @Volatile
    var onScanCompletedHook: ((Context, List<String>?) -> Unit)? = null

    @Volatile
    private var jellyfinDataDirOverrideForTesting: File? = null

    @Volatile
    private var allowLocalNonStorageRootsForTesting: Boolean = false

    @JvmStatic
    fun setJellyfinDataDirForTesting(dir: File?) {
        jellyfinDataDirOverrideForTesting = dir
    }

    @JvmStatic
    fun setAllowLocalNonStorageRootsForTesting(allow: Boolean) {
        allowLocalNonStorageRootsForTesting = allow
    }

    @JvmStatic
    fun resetForTesting() {
        jellyfinDataDirOverrideForTesting = null
        allowLocalNonStorageRootsForTesting = false
        pollIntervalMs = 500L
        maxPollDurationMs = 180_000L
        idleConfirmationPolls = 4
        onScanCompletedHook = null
    }

    enum class ScanMode {
        QUICK,
        FULL
    }

    enum class ScanState {
        IDLE,
        PREFLIGHT,
        RUNNING,
        RECONCILING,
        COMPLETED,
        BLOCKED_OFFLINE_STORAGE,
        AUTH_REQUIRED,
        SERVER_OFFLINE,
        FAILED,
        CANCELLED
    }

    data class ScanProgress(
        val mode: ScanMode,
        val state: ScanState,
        val progressPercent: Int,
        val stageMessage: String,
        val folderCount: Int = 0,
        val mediaFileCount: Int = 0,
        val newItems: Int = 0,
        val updatedItems: Int = 0,
        val removedPaths: Int = 0,
        val missingFilesInDb: Int = 0,
        val offlineDrives: List<String> = emptyList(),
        val blockedPaths: List<String> = emptyList(),
        val authStatus: JellyfinApiClient.AuthStatus = JellyfinApiClient.AuthStatus.READY
    )

    data class ScanReport(
        val mode: ScanMode,
        val success: Boolean,
        val state: ScanState,
        val durationMs: Long,
        val scannedRoots: List<String>,
        val folderCount: Int,
        val mediaFileCount: Int,
        val newItems: Int,
        val updatedItems: Int,
        val removedPaths: Int,
        val missingFilesInDb: Int,
        val staleDbSamplePaths: List<String>,
        val offlineDrives: List<String>,
        val safBlockedPaths: List<String>,
        val permissionRevokedPaths: List<String>,
        val errors: List<String>,
        val authStatus: JellyfinApiClient.AuthStatus
    )

    interface ProgressListener {
        fun onProgress(progress: ScanProgress)
    }

    private data class SnapshotFileMeta(
        val lastModified: Long,
        val length: Long
    )

    private data class WalkStats(
        val scannedRoots: List<String>,
        val accessibleRoots: List<String>,
        val currentFiles: Map<String, SnapshotFileMeta>,
        val folderCount: Int
    )

    private data class PreflightAudit(
        val configuredRoots: List<String>,
        val libraryCriticalRoots: Set<String>,
        val auditSummary: StorageHealthChecker.StorageAuditSummary,
        val offlineDrives: List<String>,
        val safBlockedPaths: List<String>,
        val permissionRevokedPaths: List<String>
    ) {
        fun hasBlockingCriticalIssues(): Boolean {
            return offlineDrives.isNotEmpty() || permissionRevokedPaths.isNotEmpty() || safBlockedPaths.isNotEmpty()
        }
    }

    @JvmStatic
    fun isScanInProgress(): Boolean = activeScanFlag.get()

    @JvmStatic
    fun cancelCurrentScan() {
        cancelRequested.set(true)
    }

    /**
     * Synchronously notifies Jellyfin of a newly created media file using authenticated
     * `/Library/Media/Updated`, returning whether Jellyfin acknowledged the update.
     */
    @JvmStatic
    fun notifyMediaCreatedSync(context: Context, path: String?): Boolean {
        val cleanPath = path?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val appCtx = context.applicationContext
        return try {
            val res = JellyfinApiClient.notifyMediaUpdated(
                appCtx,
                listOf(JellyfinApiClient.MediaUpdateItem(cleanPath, "Created"))
            )
            if (res.success) {
                dispatchPostScanSync(appCtx, listOf(cleanPath))
            }
            res.success
        } catch (t: Throwable) {
            Log.d(TAG, "Authenticated Jellyfin notification skipped: ${t.message}")
            false
        }
    }

    /**
     * Triggers an asynchronous targeted `/Library/Media/Updated` call for a newly imported,
     * quarantined, or restored path without stalling the caller thread.
     */
    @JvmStatic
    @JvmOverloads
    fun notifyPathChangedAsync(context: Context, path: String?, updateType: String = "Created") {
        val cleanPath = path?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val appCtx = context.applicationContext
        asyncExecutor.execute {
            try {
                val res = JellyfinApiClient.notifyMediaUpdated(
                    appCtx,
                    listOf(JellyfinApiClient.MediaUpdateItem(cleanPath, updateType))
                )
                if (!res.success && res.authStatus == JellyfinApiClient.AuthStatus.READY) {
                    Log.w(TAG, "Targeted media update failed for $cleanPath: ${res.errorMessage}")
                }
                if (res.success && updateType != "Deleted") {
                    dispatchPostScanSync(appCtx, listOf(cleanPath))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Async media notification error: ${t.message}")
            }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun runQuickScan(
        context: Context,
        listener: ProgressListener? = null,
        targetPathOverride: String? = null
    ): ScanReport {
        return executeExclusiveScan(ScanMode.QUICK, context, listener) { appCtx ->
            executeQuickScanInternal(appCtx, listener, targetPathOverride)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun runFullScan(
        context: Context,
        listener: ProgressListener? = null,
        allowRefreshWithOfflineStorage: Boolean = false
    ): ScanReport {
        return executeExclusiveScan(ScanMode.FULL, context, listener) { appCtx ->
            executeFullScanInternal(appCtx, listener, allowRefreshWithOfflineStorage)
        }
    }

    private fun executeExclusiveScan(
        mode: ScanMode,
        context: Context,
        listener: ProgressListener?,
        block: (Context) -> ScanReport
    ): ScanReport {
        val appCtx = context.applicationContext
        if (!activeScanFlag.compareAndSet(false, true)) {
            val report = emptyFailureReport(
                mode = mode,
                state = ScanState.FAILED,
                errors = listOf("A library scan is already in progress."),
                authStatus = JellyfinApiClient.getLastAuthStatus(appCtx)
            )
            emit(listener, ScanProgress(mode, ScanState.FAILED, 0, "Another library scan is already running."))
            return report
        }
        cancelRequested.set(false)
        return try {
            block(appCtx)
        } finally {
            activeScanFlag.set(false)
            cancelRequested.set(false)
        }
    }

    private fun executeQuickScanInternal(
        context: Context,
        listener: ProgressListener?,
        targetPathOverride: String?
    ): ScanReport {
        val startMs = System.currentTimeMillis()
        val errors = ArrayList<String>()

        emit(listener, ScanProgress(ScanMode.QUICK, ScanState.PREFLIGHT, 5, "Checking Jellyfin connection and storage health..."))
        val preflight = performPreflight(context)

        if (!JellyfinApiClient.isServerReachable()) {
            val msg = "Jellyfin server is offline. Start Jellyfin before running Quick Scan."
            errors.add(msg)
            emit(
                listener,
                ScanProgress(
                    mode = ScanMode.QUICK,
                    state = ScanState.SERVER_OFFLINE,
                    progressPercent = 0,
                    stageMessage = msg,
                    offlineDrives = preflight.offlineDrives,
                    authStatus = JellyfinApiClient.AuthStatus.SERVER_OFFLINE
                )
            )
            return buildReport(ScanMode.QUICK, false, ScanState.SERVER_OFFLINE, startMs, preflight, null, 0, 0, 0, 0, emptyList(), errors, JellyfinApiClient.AuthStatus.SERVER_OFFLINE)
        }

        val auth = JellyfinApiClient.resolveAuthToken(context)
        if (auth.status != JellyfinApiClient.AuthStatus.READY) {
            errors.add(auth.message)
            val state = if (auth.status == JellyfinApiClient.AuthStatus.SERVER_OFFLINE) ScanState.SERVER_OFFLINE else ScanState.AUTH_REQUIRED
            emit(
                listener,
                ScanProgress(
                    mode = ScanMode.QUICK,
                    state = state,
                    progressPercent = 0,
                    stageMessage = auth.message,
                    offlineDrives = preflight.offlineDrives,
                    authStatus = auth.status
                )
            )
            return buildReport(ScanMode.QUICK, false, state, startMs, preflight, null, 0, 0, 0, 0, emptyList(), errors, auth.status)
        }

        if (cancelRequested.get()) {
            return cancelledReport(ScanMode.QUICK, startMs, preflight, listener)
        }

        emit(listener, ScanProgress(ScanMode.QUICK, ScanState.RUNNING, 25, "Comparing media folders against cached library snapshot..."))
        val walk = walkAccessibleLibraries(preflight)
        val prevSnapshot = loadSnapshot(context)
        val updates = ArrayList<JellyfinApiClient.MediaUpdateItem>()
        val changedTargetPaths = ArrayList<String>()

        var newCount = 0
        var updatedCount = 0
        var removedCount = 0

        for ((path, meta) in walk.currentFiles) {
            val prev = prevSnapshot[path]
            if (prev == null) {
                newCount++
                updates.add(JellyfinApiClient.MediaUpdateItem(path, "Created"))
                changedTargetPaths.add(path)
            } else if (prev.lastModified != meta.lastModified || prev.length != meta.length) {
                updatedCount++
                updates.add(JellyfinApiClient.MediaUpdateItem(path, "Modified"))
                changedTargetPaths.add(path)
            }
        }

        // Only treat missing snapshot entries as deleted when their owning library root is mounted & POSIX-ready.
        for (oldPath in prevSnapshot.keys) {
            if (!walk.currentFiles.containsKey(oldPath) && isUnderAnyRoot(oldPath, walk.accessibleRoots)) {
                removedCount++
                updates.add(JellyfinApiClient.MediaUpdateItem(oldPath, "Deleted"))
            }
        }

        // Also reconcile DB rows missing on disk under mounted accessible roots even if they predated Fishbowl's local snapshot.
        // Track previously notified missing DB paths so consecutive no-change Quick Scans never re-notify identically.
        val missingDbBeforeNotify = findMissingDbItems(context, walk.accessibleRoots)
        val previouslyNotifiedStale = loadStaleNotifiedPaths(context)
        val currentStaleNorm = missingDbBeforeNotify.mapTo(HashSet()) { normalizeForPathMatch(it) }
        val scheduledPaths = updates.mapTo(HashSet()) { normalizeForPathMatch(it.path) }
        for (stalePath in missingDbBeforeNotify) {
            val norm = normalizeForPathMatch(stalePath)
            if (!previouslyNotifiedStale.contains(norm) && scheduledPaths.add(norm)) {
                removedCount++
                updates.add(JellyfinApiClient.MediaUpdateItem(stalePath, "Deleted"))
            }
        }

        val overrideClean = targetPathOverride?.trim()?.takeIf { it.isNotEmpty() }
        if (overrideClean != null && updates.none { it.path == overrideClean }) {
            val f = File(overrideClean)
            val type = if (f.exists()) "Created" else "Deleted"
            updates.add(JellyfinApiClient.MediaUpdateItem(overrideClean, type))
            if (f.exists()) changedTargetPaths.add(overrideClean)
        }

        if (cancelRequested.get()) {
            return cancelledReport(ScanMode.QUICK, startMs, preflight, listener)
        }

        if (updates.isNotEmpty()) {
            emit(
                listener,
                ScanProgress(
                    mode = ScanMode.QUICK,
                    state = ScanState.RUNNING,
                    progressPercent = 65,
                    stageMessage = "Sending ${updates.size} targeted media update(s) to Jellyfin...",
                    folderCount = walk.folderCount,
                    mediaFileCount = walk.currentFiles.size,
                    newItems = newCount,
                    updatedItems = updatedCount,
                    removedPaths = removedCount
                )
            )
            var idx = 0
            while (idx < updates.size) {
                if (cancelRequested.get()) {
                    return cancelledReport(ScanMode.QUICK, startMs, preflight, listener)
                }
                val end = minOf(idx + UPDATE_BATCH_SIZE, updates.size)
                val res = JellyfinApiClient.notifyMediaUpdated(context, updates.subList(idx, end))
                if (!res.success) {
                    if (res.authStatus == JellyfinApiClient.AuthStatus.AUTH_REQUIRED) {
                        errors.add(res.errorMessage)
                        emit(listener, ScanProgress(ScanMode.QUICK, ScanState.AUTH_REQUIRED, 0, res.errorMessage, authStatus = res.authStatus))
                        return buildReport(ScanMode.QUICK, false, ScanState.AUTH_REQUIRED, startMs, preflight, walk, newCount, updatedCount, removedCount, 0, emptyList(), errors, res.authStatus)
                    }
                    errors.add(res.errorMessage)
                    emit(listener, ScanProgress(ScanMode.QUICK, ScanState.FAILED, 0, res.errorMessage, authStatus = res.authStatus))
                    return buildReport(ScanMode.QUICK, false, ScanState.FAILED, startMs, preflight, walk, newCount, updatedCount, removedCount, 0, emptyList(), errors, res.authStatus)
                }
                idx = end
            }
        }

        if (cancelRequested.get()) return cancelledReport(ScanMode.QUICK, startMs, preflight, listener)
        saveSnapshot(context, walk.currentFiles)
        saveStaleNotifiedPaths(context, currentStaleNorm)

        emit(listener, ScanProgress(ScanMode.QUICK, ScanState.RECONCILING, 90, "Checking database paths..."))
        val staleDb = missingDbBeforeNotify

        if (changedTargetPaths.isNotEmpty()) {
            dispatchPostScanSync(context, changedTargetPaths)
        }

        val summaryMsg = if (updates.isEmpty()) {
            "Quick scan finished: no file changes across ${walk.currentFiles.size} media files."
        } else {
            "Quick scan synced $newCount new, $updatedCount modified, $removedCount removed."
        }
        emit(
            listener,
            ScanProgress(
                mode = ScanMode.QUICK,
                state = ScanState.COMPLETED,
                progressPercent = 100,
                stageMessage = summaryMsg,
                folderCount = walk.folderCount,
                mediaFileCount = walk.currentFiles.size,
                newItems = newCount,
                updatedItems = updatedCount,
                removedPaths = removedCount,
                missingFilesInDb = staleDb.size,
                offlineDrives = preflight.offlineDrives
            )
        )

        return buildReport(
            mode = ScanMode.QUICK,
            success = true,
            state = ScanState.COMPLETED,
            startMs = startMs,
            preflight = preflight,
            walk = walk,
            newItems = newCount,
            updatedItems = updatedCount,
            removedPaths = removedCount,
            missingFilesInDb = staleDb.size,
            staleSamplePaths = staleDb.take(10),
            errors = errors,
            authStatus = JellyfinApiClient.AuthStatus.READY
        )
    }

    private fun executeFullScanInternal(
        context: Context,
        listener: ProgressListener?,
        allowRefreshWithOfflineStorage: Boolean
    ): ScanReport {
        val startMs = System.currentTimeMillis()
        val errors = ArrayList<String>()

        emit(listener, ScanProgress(ScanMode.FULL, ScanState.PREFLIGHT, 5, "Validating library storage mounts and permissions..."))
        val preflight = performPreflight(context)

        if (preflight.hasBlockingCriticalIssues() && !allowRefreshWithOfflineStorage) {
            val blocked = (preflight.offlineDrives + preflight.permissionRevokedPaths + preflight.safBlockedPaths).distinct()
            val msg = buildOfflineWarningMessage(preflight)
            errors.add(msg)
            emit(
                listener,
                ScanProgress(
                    mode = ScanMode.FULL,
                    state = ScanState.BLOCKED_OFFLINE_STORAGE,
                    progressPercent = 0,
                    stageMessage = msg,
                    offlineDrives = preflight.offlineDrives,
                    blockedPaths = blocked
                )
            )
            return buildReport(
                ScanMode.FULL,
                false,
                ScanState.BLOCKED_OFFLINE_STORAGE,
                startMs,
                preflight,
                null,
                0,
                0,
                0,
                0,
                emptyList(),
                errors,
                JellyfinApiClient.getLastAuthStatus(context)
            )
        }

        if (!JellyfinApiClient.isServerReachable()) {
            val msg = "Jellyfin server is offline. Start Jellyfin before starting a full scan."
            errors.add(msg)
            emit(
                listener,
                ScanProgress(
                    mode = ScanMode.FULL,
                    state = ScanState.SERVER_OFFLINE,
                    progressPercent = 0,
                    stageMessage = msg,
                    offlineDrives = preflight.offlineDrives,
                    authStatus = JellyfinApiClient.AuthStatus.SERVER_OFFLINE
                )
            )
            return buildReport(ScanMode.FULL, false, ScanState.SERVER_OFFLINE, startMs, preflight, null, 0, 0, 0, 0, emptyList(), errors, JellyfinApiClient.AuthStatus.SERVER_OFFLINE)
        }

        if (cancelRequested.get()) {
            return cancelledReport(ScanMode.FULL, startMs, preflight, listener)
        }

        emit(listener, ScanProgress(ScanMode.FULL, ScanState.RUNNING, 12, "Indexing accessible media files..."))
        val walk = walkAccessibleLibraries(preflight)
        val prevSnapshot = loadSnapshot(context)
        val newCount = walk.currentFiles.count { !prevSnapshot.containsKey(it.key) }
        val updatedCount = walk.currentFiles.count { (k, v) ->
            val old = prevSnapshot[k]
            old != null && (old.lastModified != v.lastModified || old.length != v.length)
        }
        val removedCount = prevSnapshot.keys.count { !walk.currentFiles.containsKey(it) && isUnderAnyRoot(it, walk.accessibleRoots) }

        PlaybackProgressSync.captureLiveApiSnapshotBeforeRefresh(context)
        if (cancelRequested.get()) return cancelledReport(ScanMode.FULL, startMs, preflight, listener)
        val refreshRes = JellyfinApiClient.triggerFullLibraryRefresh(context)
        if (!refreshRes.success) {
            errors.add(refreshRes.errorMessage)
            val failState = when (refreshRes.authStatus) {
                JellyfinApiClient.AuthStatus.AUTH_REQUIRED -> ScanState.AUTH_REQUIRED
                JellyfinApiClient.AuthStatus.SERVER_OFFLINE -> ScanState.SERVER_OFFLINE
                else -> ScanState.FAILED
            }
            emit(
                listener,
                ScanProgress(
                    mode = ScanMode.FULL,
                    state = failState,
                    progressPercent = 0,
                    stageMessage = refreshRes.errorMessage,
                    folderCount = walk.folderCount,
                    mediaFileCount = walk.currentFiles.size,
                    offlineDrives = preflight.offlineDrives,
                    authStatus = refreshRes.authStatus
                )
            )
            return buildReport(ScanMode.FULL, false, failState, startMs, preflight, walk, newCount, updatedCount, removedCount, 0, emptyList(), errors, refreshRes.authStatus)
        }

        emit(
            listener,
            ScanProgress(
                mode = ScanMode.FULL,
                state = ScanState.RUNNING,
                progressPercent = 20,
                stageMessage = "Jellyfin full scan triggered. Tracking scan task progress...",
                folderCount = walk.folderCount,
                mediaFileCount = walk.currentFiles.size,
                newItems = newCount,
                updatedItems = updatedCount,
                removedPaths = removedCount
            )
        )

        val pollOutcome = pollRefreshScheduledTask(context, walk, newCount, updatedCount, removedCount, listener)
        if (pollOutcome == PollOutcome.CANCELLED) {
            return cancelledReport(ScanMode.FULL, startMs, preflight, listener)
        }
        if (pollOutcome == PollOutcome.AUTH_LOST) {
            val msg = "Authentication lost while tracking Jellyfin scan progress."
            errors.add(msg)
            emit(listener, ScanProgress(ScanMode.FULL, ScanState.AUTH_REQUIRED, 0, msg, authStatus = JellyfinApiClient.AuthStatus.AUTH_REQUIRED))
            return buildReport(ScanMode.FULL, false, ScanState.AUTH_REQUIRED, startMs, preflight, walk, newCount, updatedCount, removedCount, 0, emptyList(), errors, JellyfinApiClient.AuthStatus.AUTH_REQUIRED)
        }
        if (pollOutcome == PollOutcome.TIMED_OUT) {
            errors.add("Scan task still running on Jellyfin after polling timeout; partial results checked.")
        }

        if (cancelRequested.get()) return cancelledReport(ScanMode.FULL, startMs, preflight, listener)
        saveSnapshot(context, walk.currentFiles)

        emit(
            listener,
            ScanProgress(
                mode = ScanMode.FULL,
                state = ScanState.RECONCILING,
                progressPercent = 96,
                stageMessage = "Reconciling filesystem with Jellyfin database...",
                folderCount = walk.folderCount,
                mediaFileCount = walk.currentFiles.size,
                newItems = newCount,
                updatedItems = updatedCount,
                removedPaths = removedCount
            )
        )
        val staleDb = findMissingDbItems(context, walk.accessibleRoots)
        saveStaleNotifiedPaths(context, staleDb.mapTo(HashSet()) { normalizeForPathMatch(it) })

        dispatchPostScanSync(context, walk.currentFiles.keys.toList())

        val fileCount = walk.currentFiles.size
        val fileWord = if (fileCount == 1) "file" else "files"
        val folderWord = if (walk.folderCount == 1) "folder" else "folders"
        val doneMsg = "Full scan complete: $fileCount media $fileWord across ${walk.folderCount} $folderWord."
        emit(
            listener,
            ScanProgress(
                mode = ScanMode.FULL,
                state = ScanState.COMPLETED,
                progressPercent = 100,
                stageMessage = doneMsg,
                folderCount = walk.folderCount,
                mediaFileCount = walk.currentFiles.size,
                newItems = newCount,
                updatedItems = updatedCount,
                removedPaths = removedCount,
                missingFilesInDb = staleDb.size,
                offlineDrives = preflight.offlineDrives
            )
        )

        return buildReport(
            mode = ScanMode.FULL,
            success = true,
            state = ScanState.COMPLETED,
            startMs = startMs,
            preflight = preflight,
            walk = walk,
            newItems = newCount,
            updatedItems = updatedCount,
            removedPaths = removedCount,
            missingFilesInDb = staleDb.size,
            staleSamplePaths = staleDb.take(10),
            errors = errors,
            authStatus = JellyfinApiClient.AuthStatus.READY
        )
    }

    private fun dispatchPostScanSync(context: Context, paths: List<String>?) {
        val hook = onScanCompletedHook
        if (hook != null) {
            try {
                hook.invoke(context, paths)
            } catch (t: Throwable) {
                Log.w(TAG, "Post-scan hook error: ${t.message}")
            }
            return
        }
        try {
            PlaybackProgressSync.syncProgressAfterLibraryScan(context, paths)
        } catch (t: Throwable) {
            Log.d(TAG, "Post-scan playback progress sync skipped: ${t.message}")
        }
    }

    private enum class PollOutcome {
        COMPLETED,
        CANCELLED,
        AUTH_LOST,
        TIMED_OUT
    }

    private fun pollRefreshScheduledTask(
        context: Context,
        walk: WalkStats,
        newCount: Int,
        updatedCount: Int,
        removedCount: Int,
        listener: ProgressListener?
    ): PollOutcome {
        val pollStart = System.currentTimeMillis()
        var sawRunning = false
        var consecutiveIdlePolls = 0
        var lastReportedPercent = 20

        while (System.currentTimeMillis() - pollStart < maxPollDurationMs) {
            if (cancelRequested.get()) {
                return PollOutcome.CANCELLED
            }

            val tasksRes = JellyfinApiClient.getScheduledTasks(context)
            if (!tasksRes.success) {
                if (tasksRes.authStatus == JellyfinApiClient.AuthStatus.AUTH_REQUIRED) {
                    return PollOutcome.AUTH_LOST
                }
                if (tasksRes.authStatus == JellyfinApiClient.AuthStatus.SERVER_OFFLINE) {
                    return PollOutcome.TIMED_OUT
                }
            } else {
                val scanTask = findRefreshTask(tasksRes.data.orEmpty())
                if (scanTask == null) {
                    consecutiveIdlePolls++
                    if (consecutiveIdlePolls >= idleConfirmationPolls) {
                        return PollOutcome.COMPLETED
                    }
                } else if ("Running".equals(scanTask.state, ignoreCase = true) ||
                    "Cancelling".equals(scanTask.state, ignoreCase = true)
                ) {
                    sawRunning = true
                    consecutiveIdlePolls = 0
                    val rawPct = scanTask.currentProgressPercentage ?: 25.0
                    val uiPct = rawPct.roundToInt().coerceIn(20, 95)
                    if (uiPct != lastReportedPercent) {
                        lastReportedPercent = uiPct
                    }
                    emit(
                        listener,
                        ScanProgress(
                            mode = ScanMode.FULL,
                            state = ScanState.RUNNING,
                            progressPercent = uiPct,
                            stageMessage = "Scanning Jellyfin libraries (${rawPct.roundToInt()}%)...",
                            folderCount = walk.folderCount,
                            mediaFileCount = walk.currentFiles.size,
                            newItems = newCount,
                            updatedItems = updatedCount,
                            removedPaths = removedCount
                        )
                    )
                } else {
                    if (sawRunning) {
                        return PollOutcome.COMPLETED
                    }
                    consecutiveIdlePolls++
                    if (consecutiveIdlePolls >= idleConfirmationPolls) {
                        return PollOutcome.COMPLETED
                    }
                }
            }

            try {
                Thread.sleep(pollIntervalMs.coerceAtLeast(25L))
            } catch (_: InterruptedException) {
                return PollOutcome.CANCELLED
            }
        }
        return PollOutcome.TIMED_OUT
    }

    private fun findRefreshTask(tasks: List<JellyfinApiClient.ScheduledTaskInfo>): JellyfinApiClient.ScheduledTaskInfo? {
        return tasks.firstOrNull {
            "RefreshLibrary".equals(it.key, ignoreCase = true) ||
                "Scan Media Library".equals(it.name, ignoreCase = true)
        }
    }

    /**
     * Discovers all configured library locations from Jellyfin `.mblink` files,
     * Jellyfin VirtualFolders API (if available), and Fishbowl's `MediaStorageManager`.
     */
    @JvmStatic
    fun discoverLibraryRoots(context: Context): List<String> {
        val rawPaths = LinkedHashSet<String>()

        try {
            val msm = MediaStorageManager.getInstance(context)
            val root = msm.mediaRoot
            if (root != null) {
                val rootPath = root.absolutePath
                rawPaths.add(rootPath)
                for (sub in listOf(
                    MediaStorageManager.SUB_MOVIES,
                    MediaStorageManager.SUB_TV,
                    MediaStorageManager.SUB_MUSIC,
                    MediaStorageManager.SUB_BOOKS,
                    MediaStorageManager.SUB_OTHER
                )) {
                    val subDir = File(rootPath, sub)
                    if (subDir.exists() || MediaStorageManager.isPathOnExternalStorage(rootPath)) {
                        rawPaths.add(subDir.absolutePath)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "MediaStorageManager discovery skipped: ${t.message}")
        }

        // Parse Jellyfin .mblink files directly so library paths are discovered even before HTTP auth.
        for (mblinkPath in readMblinkLibraryPaths(context)) {
            rawPaths.add(mblinkPath)
        }

        // Include live VirtualFolders locations when server already responds quickly.
        try {
            if (JellyfinApiClient.getCachedToken(context) != null && JellyfinApiClient.isServerReachable()) {
                val vf = JellyfinApiClient.getVirtualFolders(context)
                if (vf.success) {
                    for (folder in vf.data.orEmpty()) {
                        for (loc in folder.locations) {
                            if (loc.isNotBlank()) rawPaths.add(loc)
                        }
                    }
                }
            }
        } catch (_: Throwable) {}

        return StorageHealthChecker.deduplicateAndNormalizePaths(rawPaths)
    }

    internal fun readMblinkLibraryPaths(context: Context): List<String> {
        val out = ArrayList<String>()
        try {
            val dataDir = jellyfinDataDirOverrideForTesting ?: run {
                AppPaths.init(context)
                AppPaths.jellyfinDataDir
            }
            val rootDefaultDir = File(dataDir, "root/default")
            if (!rootDefaultDir.exists() || !rootDefaultDir.isDirectory) return out
            val libs = rootDefaultDir.listFiles() ?: return out
            for (libDir in libs) {
                if (!libDir.isDirectory || StorageScreen.isSymbolicLink(libDir)) continue
                val files = libDir.listFiles() ?: continue
                for (f in files) {
                    if (f.isFile && f.name.endsWith(".mblink", ignoreCase = true) && !StorageScreen.isSymbolicLink(f)) {
                        val target = try {
                            f.readText().trim()
                        } catch (_: Throwable) {
                            ""
                        }
                        if (target.isNotEmpty()) out.add(target)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Error reading .mblink paths: ${t.message}")
        }
        return out
    }

    private fun performPreflight(context: Context): PreflightAudit {
        val mblinkPaths = StorageHealthChecker.deduplicateAndNormalizePaths(readMblinkLibraryPaths(context))
        val vfPaths = ArrayList<String>()
        try {
            if (JellyfinApiClient.getCachedToken(context) != null && JellyfinApiClient.isServerReachable()) {
                val vf = JellyfinApiClient.getVirtualFolders(context)
                if (vf.success) {
                    vf.data.orEmpty().forEach { vfPaths.addAll(it.locations) }
                }
            }
        } catch (_: Throwable) {}

        val criticalSet = LinkedHashSet<String>()
        criticalSet.addAll(mblinkPaths)
        criticalSet.addAll(StorageHealthChecker.deduplicateAndNormalizePaths(vfPaths))
        try {
            val activeRoot = MediaStorageManager.getInstance(context).mediaRoot
            if (activeRoot != null) {
                criticalSet.add(StorageDriveHelper.normalizeStoragePath(activeRoot.absolutePath))
            }
        } catch (_: Throwable) {}

        val allRoots = discoverLibraryRoots(context)
        val summary = StorageHealthChecker.auditStorage(context, allRoots)

        val offline = ArrayList<String>()
        val safBlocked = ArrayList<String>()
        val permRevoked = ArrayList<String>()

        criticalSet.filterTo(offline) { com.fishbowl.app.core.HostMaintenance.offline(listOf(it)) }
        for (health in summary.savedFolders) {
            val norm = StorageDriveHelper.normalizeStoragePath(health.path)
            val isCritical = criticalSet.contains(norm) || health.isRemovable
            if (!isCritical) continue
            when (health.status) {
                StorageHealthChecker.FolderStatus.DRIVE_UNAVAILABLE -> offline.add(norm)
                StorageHealthChecker.FolderStatus.SAF_ONLY_POSIX_BLOCKED -> safBlocked.add(norm)
                StorageHealthChecker.FolderStatus.PERMISSION_REVOKED -> permRevoked.add(norm)
                else -> {}
            }
        }

        return PreflightAudit(
            configuredRoots = allRoots,
            libraryCriticalRoots = criticalSet,
            auditSummary = summary,
            offlineDrives = offline.distinct(),
            safBlockedPaths = safBlocked.distinct(),
            permissionRevokedPaths = permRevoked.distinct()
        )
    }

    private fun walkAccessibleLibraries(preflight: PreflightAudit): WalkStats {
        val rawAccessibleList = ArrayList<String>()
        for (folder in preflight.auditSummary.savedFolders) {
            if (folder.status == StorageHealthChecker.FolderStatus.READY_POSIX) {
                rawAccessibleList.add(normalizeForPathMatch(folder.path))
            } else if (allowLocalNonStorageRootsForTesting && isEligibleLocalTestDir(folder.path)) {
                rawAccessibleList.add(normalizeForPathMatch(folder.path))
            }
        }
        val rawAccessible = rawAccessibleList.distinct()

        // Avoid double-walking child paths whose ancestor root is already in the scan list.
        val rootsToWalk = filterOutNestedChildren(rawAccessible)
        val filesMap = LinkedHashMap<String, SnapshotFileMeta>()
        val visitedDirs = HashSet<String>()
        var folderCount = 0

        for (rootPath in rootsToWalk) {
            if (cancelRequested.get()) break
            val rootDir = File(rootPath)
            if (!rootDir.exists() || !rootDir.isDirectory || StorageScreen.isSymbolicLink(rootDir)) continue
            folderCount += walkDirectoryRecursive(rootDir, filesMap, visitedDirs)
        }

        return WalkStats(
            scannedRoots = preflight.configuredRoots,
            accessibleRoots = rawAccessible,
            currentFiles = filesMap,
            folderCount = folderCount
        )
    }

    private fun walkDirectoryRecursive(
        dir: File,
        filesMap: MutableMap<String, SnapshotFileMeta>,
        visitedCanonicalDirs: MutableSet<String>
    ): Int {
        if (cancelRequested.get()) return 0
        if (StorageScreen.isSymbolicLink(dir)) return 0
        val name = dir.name
        if (IGNORED_DIR_NAMES.contains(name) || name.startsWith(".fishbowl_staging")) {
            return 0
        }

        val canonical = try {
            dir.canonicalPath
        } catch (_: Throwable) {
            dir.absolutePath
        }
        if (!visitedCanonicalDirs.add(canonical)) {
            return 0
        }

        var localFolderCount = 1
        val children = dir.listFiles() ?: return localFolderCount
        for (child in children) {
            if (cancelRequested.get()) break
            if (StorageScreen.isSymbolicLink(child)) continue
            if (child.isDirectory) {
                localFolderCount += walkDirectoryRecursive(child, filesMap, visitedCanonicalDirs)
            } else if (child.isFile && isSupportedMediaFile(child.name)) {
                filesMap[child.absolutePath] = SnapshotFileMeta(
                    lastModified = child.lastModified(),
                    length = child.length()
                )
            }
        }
        return localFolderCount
    }

    internal fun isSupportedMediaFile(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.US)
        if (lower.endsWith(".part") || lower.endsWith(".tmp") || lower.startsWith("._")) {
            return false
        }
        val dotIdx = lower.lastIndexOf('.')
        if (dotIdx < 0) return false
        val ext = lower.substring(dotIdx)
        return MediaStorageManager.MEDIA_VIDEO_EXTENSIONS.contains(ext) ||
            NON_VIDEO_MEDIA_EXTENSIONS.contains(ext)
    }

    /**
     * Checks existing Jellyfin `BaseItems` rows under accessible mounted roots for files
     * missing from disk so stale database entries are surfaced accurately in scan reports.
     */
    internal fun findMissingDbItems(context: Context, accessibleRoots: List<String>): List<String> {
        if (accessibleRoots.isEmpty()) return emptyList()
        val missing = ArrayList<String>()
        val dbFile = JellyfinApiClient.resolveJellyfinDatabaseFile(context)
        if (!dbFile.exists() || !dbFile.isFile || dbFile.length() == 0L) {
            return missing
        }

        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            val hasTable = db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='BaseItems' LIMIT 1",
                null
            ).use { it.moveToFirst() }
            if (!hasTable) return missing

            db.rawQuery(
                "SELECT Path FROM BaseItems WHERE IsFolder = 0 AND Path IS NOT NULL AND Path != ''",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(0)?.trim() ?: continue
                    if (!path.startsWith("/") && !allowLocalNonStorageRootsForTesting) continue
                    if (isUnderAnyRoot(path, accessibleRoots)) {
                        val file = File(path)
                        if (!file.exists()) {
                            missing.add(path)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "DB reconciliation query skipped: ${t.message}")
        } finally {
            try {
                db?.close()
            } catch (_: Throwable) {}
        }
        return missing
    }

    private fun normalizeForPathMatch(path: String): String {
        val norm = StorageDriveHelper.normalizeStoragePath(path) ?: path
        return norm.replace('\\', '/').trimEnd('/')
    }

    private fun isEligibleLocalTestDir(path: String): Boolean {
        val norm = normalizeForPathMatch(path)
        if (norm.startsWith("/storage") || norm.startsWith("/sdcard")) return false
        val dir = File(path)
        return dir.exists() && dir.isDirectory && dir.canRead()
    }

    private fun filterOutNestedChildren(sortedOrRawPaths: List<String>): List<String> {
        val sorted = sortedOrRawPaths.map { normalizeForPathMatch(it) }.distinct().sortedBy { it.length }
        val result = ArrayList<String>()
        for (candidate in sorted) {
            val alreadyCovered = result.any { parent ->
                candidate == parent || candidate.startsWith("$parent/")
            }
            if (!alreadyCovered) {
                result.add(candidate)
            }
        }
        return result
    }

    private fun isUnderAnyRoot(path: String, roots: List<String>): Boolean {
        val norm = normalizeForPathMatch(path)
        return roots.any { rawRoot ->
            val root = normalizeForPathMatch(rawRoot)
            norm == root || norm.startsWith("$root/")
        }
    }

    private fun loadSnapshot(context: Context): Map<String, SnapshotFileMeta> {
        val raw = context.applicationContext
            .getSharedPreferences(SNAPSHOT_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SNAPSHOT_JSON, null)
            ?: return emptyMap()
        return try {
            val root = JSONObject(raw)
            val filesObj = root.optJSONObject("files") ?: return emptyMap()
            val out = LinkedHashMap<String, SnapshotFileMeta>(filesObj.length())
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val path = keys.next()
                val meta = filesObj.optJSONObject(path) ?: continue
                out[path] = SnapshotFileMeta(
                    lastModified = meta.optLong("mtime", 0L),
                    length = meta.optLong("size", 0L)
                )
            }
            out
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun saveSnapshot(context: Context, files: Map<String, SnapshotFileMeta>) {
        try {
            val filesObj = JSONObject()
            for ((path, meta) in files) {
                filesObj.put(
                    path,
                    JSONObject().apply {
                        put("mtime", meta.lastModified)
                        put("size", meta.length)
                    }
                )
            }
            val root = JSONObject().apply {
                put("updatedAt", System.currentTimeMillis())
                put("files", filesObj)
            }
            context.applicationContext
                .getSharedPreferences(SNAPSHOT_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SNAPSHOT_JSON, root.toString())
                .apply()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed persisting sync snapshot: ${t.message}")
        }
    }

    private fun loadStaleNotifiedPaths(context: Context): Set<String> {
        return try {
            context.applicationContext
                .getSharedPreferences(SNAPSHOT_PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY_STALE_NOTIFIED, emptySet())
                ?.toSet()
                ?: emptySet()
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun saveStaleNotifiedPaths(context: Context, staleNormPaths: Set<String>) {
        try {
            context.applicationContext
                .getSharedPreferences(SNAPSHOT_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_STALE_NOTIFIED, staleNormPaths)
                .apply()
        } catch (_: Throwable) {}
    }

    private fun buildOfflineWarningMessage(preflight: PreflightAudit): String {
        val parts = ArrayList<String>()
        if (preflight.offlineDrives.isNotEmpty()) {
            parts.add("Offline/disconnected drive(s): ${preflight.offlineDrives.joinToString(", ")}")
        }
        if (preflight.permissionRevokedPaths.isNotEmpty()) {
            parts.add("Storage permission revoked for: ${preflight.permissionRevokedPaths.joinToString(", ")}")
        }
        if (preflight.safBlockedPaths.isNotEmpty()) {
            parts.add("All Files Access required for native Jellyfin scan on: ${preflight.safBlockedPaths.joinToString(", ")}")
        }
        return "Full scan paused to prevent Jellyfin from purging unavailable media. " + parts.joinToString("; ")
    }

    private fun emit(listener: ProgressListener?, progress: ScanProgress) {
        try {
            listener?.onProgress(progress)
        } catch (t: Throwable) {
            Log.d(TAG, "Progress listener error ignored: ${t.message}")
        }
    }

    private fun cancelledReport(
        mode: ScanMode,
        startMs: Long,
        preflight: PreflightAudit,
        listener: ProgressListener?
    ): ScanReport {
        emit(listener, ScanProgress(mode, ScanState.CANCELLED, 0, "Library scan cancelled."))
        return buildReport(
            mode,
            false,
            ScanState.CANCELLED,
            startMs,
            preflight,
            null,
            0,
            0,
            0,
            0,
            emptyList(),
            listOf("Cancelled by user."),
            JellyfinApiClient.AuthStatus.READY
        )
    }

    private fun buildReport(
        mode: ScanMode,
        success: Boolean,
        state: ScanState,
        startMs: Long,
        preflight: PreflightAudit,
        walk: WalkStats?,
        newItems: Int,
        updatedItems: Int,
        removedPaths: Int,
        missingFilesInDb: Int,
        staleSamplePaths: List<String>,
        errors: List<String>,
        authStatus: JellyfinApiClient.AuthStatus
    ): ScanReport {
        return ScanReport(
            mode = mode,
            success = success,
            state = state,
            durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
            scannedRoots = walk?.scannedRoots ?: preflight.configuredRoots,
            folderCount = walk?.folderCount ?: 0,
            mediaFileCount = walk?.currentFiles?.size ?: 0,
            newItems = newItems,
            updatedItems = updatedItems,
            removedPaths = removedPaths,
            missingFilesInDb = missingFilesInDb,
            staleDbSamplePaths = staleSamplePaths,
            offlineDrives = preflight.offlineDrives,
            safBlockedPaths = preflight.safBlockedPaths,
            permissionRevokedPaths = preflight.permissionRevokedPaths,
            errors = errors,
            authStatus = authStatus
        )
    }

    private fun emptyFailureReport(
        mode: ScanMode,
        state: ScanState,
        errors: List<String>,
        authStatus: JellyfinApiClient.AuthStatus
    ): ScanReport {
        return ScanReport(
            mode = mode,
            success = false,
            state = state,
            durationMs = 0L,
            scannedRoots = emptyList(),
            folderCount = 0,
            mediaFileCount = 0,
            newItems = 0,
            updatedItems = 0,
            removedPaths = 0,
            missingFilesInDb = 0,
            staleDbSamplePaths = emptyList(),
            offlineDrives = emptyList(),
            safBlockedPaths = emptyList(),
            permissionRevokedPaths = emptyList(),
            errors = errors,
            authStatus = authStatus
        )
    }
}
