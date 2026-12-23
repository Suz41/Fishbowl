package com.fishbowl.app.repair

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.fishbowl.app.R
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service & process-scoped task manager for MKV container inspection,
 * stream-copy remuxing, verification, safe replacement, and library health scans.
 *
 * Leaving MkvRepairActivity or locking the screen does NOT cancel active work.
 */
class MkvRepairService : Service() {

    enum class JobType {
        NONE,
        INSPECT_URI,
        INSPECT_FILE,
        REPAIR,
        REVERIFY,
        SAVE_COPY,
        SAVE_URI,
        REPLACE,
        HEALTH_SCAN
    }

    data class State(
        val selectedUri: Uri? = null,
        val hasWritePermission: Boolean = false,
        val stagedSource: MkvRepairEngine.StagedSource? = null,
        val inspectionReport: MkvInspectionReport? = null,
        val repairResult: MkvRepairResult? = null,
        val healthReport: LibraryHealthReport? = null,
        val resultNotes: List<String> = emptyList(),
        val isBusy: Boolean = false,
        val activeJob: JobType = JobType.NONE,
        val progressPercent: Int = 0, // -1 = indeterminate
        val progressTitle: String = "MKV Repair",
        val progressMessage: String = "",
        val cancelRequested: Boolean = false,
        val toastMessage: String? = null,
        val toastSeq: Long = 0L
    )

    interface Listener {
        fun onStateChanged(state: State)
    }

    companion object {
        private const val TAG = "MkvRepairService"
        const val CHANNEL_ID = "fishbowl_mkv_repair"
        const val NOTIFICATION_ID = 1003
        private const val COMPLETION_NOTIFICATION_ID = 1004
        private const val COMPLETION_TIMEOUT_MS = 15_000L
        private const val WAKELOCK_TIMEOUT_MS = 60L * 60L * 1000L
        private const val NOTIF_THROTTLE_MS = 450L

        const val ACTION_INSPECT_URI = "com.fishbowl.app.repair.INSPECT_URI"
        const val ACTION_INSPECT_FILE = "com.fishbowl.app.repair.INSPECT_FILE"
        const val ACTION_REPAIR = "com.fishbowl.app.repair.REPAIR"
        const val ACTION_REVERIFY = "com.fishbowl.app.repair.REVERIFY"
        const val ACTION_SAVE_COPY = "com.fishbowl.app.repair.SAVE_COPY"
        const val ACTION_SAVE_URI = "com.fishbowl.app.repair.SAVE_URI"
        const val ACTION_REPLACE = "com.fishbowl.app.repair.REPLACE"
        const val ACTION_HEALTH_SCAN = "com.fishbowl.app.repair.HEALTH_SCAN"
        const val ACTION_CANCEL = "com.fishbowl.app.repair.CANCEL"

        private const val EXTRA_URI = "extra_uri"
        private const val EXTRA_HAS_WRITE = "extra_has_write"
        private const val EXTRA_FILE_PATH = "extra_file_path"
        private const val EXTRA_AUTO_REPAIR = "extra_auto_repair"

        private val mainHandler = Handler(Looper.getMainLooper())
        private val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "fishbowl-mkv-repair-bg").apply { isDaemon = true }
        }
        private val listeners = CopyOnWriteArraySet<Listener>()
        private val toastCounter = AtomicLong(0L)

        @Volatile
        private var currentState = State()

        @Volatile
        private var pendingPreloadedReport: MkvInspectionReport? = null

        @Volatile
        private var activeServiceRef: MkvRepairService? = null

        @Volatile
        private var uiVisible = false

        @JvmStatic
        fun getState(): State = currentState

        @JvmStatic
        fun addListener(listener: Listener) {
            listeners.add(listener)
            val snap = currentState
            mainHandler.post { listener.onStateChanged(snap) }
        }

        @JvmStatic
        fun removeListener(listener: Listener) {
            listeners.remove(listener)
        }

        @JvmStatic
        fun setUiVisible(context: Context, visible: Boolean) {
            uiVisible = visible
            if (visible && !currentState.isBusy) {
                try {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.cancel(NOTIFICATION_ID)
                    nm?.cancel(COMPLETION_NOTIFICATION_ID)
                } catch (_: Throwable) {}
            }
        }

        @JvmStatic
        fun startInspectUri(context: Context, uri: Uri, hasWritePermission: Boolean) {
            if (currentState.isBusy) return
            cleanupTempFilesLocked(clearSource = true)
            pendingPreloadedReport = null
            publishState(
                currentState.copy(
                    selectedUri = uri,
                    hasWritePermission = hasWritePermission,
                    stagedSource = null,
                    inspectionReport = null,
                    repairResult = null,
                    resultNotes = emptyList(),
                    isBusy = true,
                    activeJob = JobType.INSPECT_URI,
                    progressPercent = 0,
                    progressTitle = "Inspecting MKV",
                    progressMessage = "Preparing file for inspection...",
                    cancelRequested = false
                )
            )
            dispatchService(
                context,
                Intent(context, MkvRepairService::class.java).apply {
                    action = ACTION_INSPECT_URI
                    putExtra(EXTRA_URI, uri.toString())
                    putExtra(EXTRA_HAS_WRITE, hasWritePermission)
                }
            )
        }

        @JvmStatic
        fun startInspectLibraryFile(
            context: Context,
            file: File,
            autoRepair: Boolean,
            preloadedReport: MkvInspectionReport? = null
        ) {
            if (currentState.isBusy) return
            cleanupTempFilesLocked(clearSource = true)
            pendingPreloadedReport = preloadedReport
            val src = MkvRepairEngine.buildStagedSourceFromFile(file)
            publishState(
                currentState.copy(
                    selectedUri = Uri.fromFile(file),
                    hasWritePermission = true,
                    stagedSource = src,
                    inspectionReport = preloadedReport,
                    repairResult = null,
                    resultNotes = emptyList(),
                    isBusy = true,
                    activeJob = if (autoRepair) JobType.REPAIR else JobType.INSPECT_FILE,
                    progressPercent = if (autoRepair) 0 else -1,
                    progressTitle = if (autoRepair) "Repairing ${file.name}" else "Inspecting ${file.name}",
                    progressMessage = if (autoRepair) "Starting stream-copy container remux..." else "Inspecting container...",
                    cancelRequested = false
                )
            )
            dispatchService(
                context,
                Intent(context, MkvRepairService::class.java).apply {
                    action = ACTION_INSPECT_FILE
                    putExtra(EXTRA_FILE_PATH, file.absolutePath)
                    putExtra(EXTRA_AUTO_REPAIR, autoRepair)
                }
            )
        }

        @JvmStatic
        fun startRepair(context: Context) {
            if (currentState.isBusy) return
            val src = currentState.stagedSource ?: return
            val before = currentState.inspectionReport ?: return
            MkvRepairEngine.safeDelete(currentState.repairResult?.tempOutputFile)
            publishState(
                currentState.copy(
                    repairResult = null,
                    resultNotes = emptyList(),
                    isBusy = true,
                    activeJob = JobType.REPAIR,
                    progressPercent = 0,
                    progressTitle = "Repairing ${src.displayName}",
                    progressMessage = "Starting stream-copy container remux...",
                    cancelRequested = false
                )
            )
            dispatchService(context, Intent(context, MkvRepairService::class.java).setAction(ACTION_REPAIR))
        }

        @JvmStatic
        fun startReverify(context: Context) {
            if (currentState.isBusy) return
            val current = currentState.repairResult ?: return
            val tempFile = current.tempOutputFile ?: return
            if (!tempFile.exists()) return
            publishState(
                currentState.copy(
                    isBusy = true,
                    activeJob = JobType.REVERIFY,
                    progressPercent = -1,
                    progressTitle = "Verifying MKV",
                    progressMessage = "Re-verifying repaired MKV...",
                    cancelRequested = false
                )
            )
            dispatchService(context, Intent(context, MkvRepairService::class.java).setAction(ACTION_REVERIFY))
        }

        @JvmStatic
        fun startSaveCopyAlongside(context: Context) {
            if (currentState.isBusy) return
            if (currentState.stagedSource == null || currentState.repairResult?.tempOutputFile == null) return
            publishState(
                currentState.copy(
                    isBusy = true,
                    activeJob = JobType.SAVE_COPY,
                    progressPercent = -1,
                    progressTitle = "Saving Repaired MKV",
                    progressMessage = "Saving repaired copy alongside original...",
                    cancelRequested = false
                )
            )
            dispatchService(context, Intent(context, MkvRepairService::class.java).setAction(ACTION_SAVE_COPY))
        }

        @JvmStatic
        fun startSaveCopyToUri(context: Context, targetUri: Uri) {
            if (currentState.isBusy) return
            if (currentState.repairResult?.tempOutputFile == null) return
            publishState(
                currentState.copy(
                    isBusy = true,
                    activeJob = JobType.SAVE_URI,
                    progressPercent = -1,
                    progressTitle = "Saving Repaired MKV",
                    progressMessage = "Writing repaired MKV to selected location...",
                    cancelRequested = false
                )
            )
            dispatchService(
                context,
                Intent(context, MkvRepairService::class.java).apply {
                    action = ACTION_SAVE_URI
                    putExtra(EXTRA_URI, targetUri.toString())
                }
            )
        }

        @JvmStatic
        fun startReplaceOriginal(context: Context) {
            if (currentState.isBusy) return
            if (currentState.stagedSource == null || currentState.repairResult?.tempOutputFile == null) return
            publishState(
                currentState.copy(
                    isBusy = true,
                    activeJob = JobType.REPLACE,
                    progressPercent = -1,
                    progressTitle = "Replacing Original MKV",
                    progressMessage = "Replacing original safely...",
                    cancelRequested = false
                )
            )
            dispatchService(context, Intent(context, MkvRepairService::class.java).setAction(ACTION_REPLACE))
        }

        @JvmStatic
        fun startLibraryHealthScan(context: Context) {
            if (currentState.isBusy) return
            publishState(
                currentState.copy(
                    isBusy = true,
                    activeJob = JobType.HEALTH_SCAN,
                    progressPercent = -1,
                    progressTitle = "Library Health Check",
                    progressMessage = "Discovering library media files...",
                    cancelRequested = false
                )
            )
            dispatchService(context, Intent(context, MkvRepairService::class.java).setAction(ACTION_HEALTH_SCAN))
        }

        @JvmStatic
        fun cancel(context: Context) {
            MkvRepairEngine.cancelActiveOperation()
            if (currentState.isBusy) {
                publishState(
                    currentState.copy(
                        cancelRequested = true,
                        progressMessage = "Cancelling..."
                    )
                )
                activeServiceRef?.updateNotification(currentState, ongoing = true, force = true)
            }
        }

        @JvmStatic
        fun cleanupUnusedTempFiles() {
            if (currentState.isBusy) return
            cleanupTempFilesLocked(clearSource = true)
            publishState(
                currentState.copy(
                    stagedSource = null,
                    repairResult = currentState.repairResult?.copy(tempOutputFile = null)
                )
            )
        }

        private fun cleanupTempFilesLocked(clearSource: Boolean) {
            MkvRepairEngine.safeDelete(currentState.repairResult?.tempOutputFile)
            if (clearSource) {
                val src = currentState.stagedSource
                if (src != null && src.isTemporaryStaging) {
                    MkvRepairEngine.safeDelete(src.file)
                }
            }
        }

        private fun publishState(newState: State) {
            currentState = newState
            mainHandler.post {
                for (l in listeners) {
                    l.onStateChanged(newState)
                }
            }
        }

        private fun withToast(state: State, message: String?): State {
            if (message.isNullOrBlank()) return state
            return state.copy(toastMessage = message, toastSeq = toastCounter.incrementAndGet())
        }

        private fun dispatchService(context: Context, intent: Intent) {
            val appCtx = context.applicationContext
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Foreground service dispatch failed, running in-process: ${t.message}")
                try {
                    appCtx.startService(intent)
                } catch (_: Throwable) {}
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifTimeMs = 0L
    private var lastNotifPct = Int.MIN_VALUE
    @Volatile
    private var jobFinishing = false

    override fun onCreate() {
        super.onCreate()
        activeServiceRef = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY
        if (action == ACTION_CANCEL) {
            cancel(this)
            return START_NOT_STICKY
        }

        jobFinishing = false
        lastNotifPct = Int.MIN_VALUE
        lastNotifTimeMs = 0L
        promoteForeground(buildNotification(currentState, ongoing = true))
        acquireWakeLock()

        executor.execute {
            try {
                when (action) {
                    ACTION_INSPECT_URI -> {
                        val uriStr = intent.getStringExtra(EXTRA_URI) ?: return@execute
                        val hasWrite = intent.getBooleanExtra(EXTRA_HAS_WRITE, false)
                        runInspectUriJob(Uri.parse(uriStr), hasWrite)
                    }
                    ACTION_INSPECT_FILE -> {
                        val path = intent.getStringExtra(EXTRA_FILE_PATH) ?: return@execute
                        val autoRepair = intent.getBooleanExtra(EXTRA_AUTO_REPAIR, false)
                        runInspectFileJob(File(path), autoRepair)
                    }
                    ACTION_REPAIR -> runRepairJob()
                    ACTION_REVERIFY -> runReverifyJob()
                    ACTION_SAVE_COPY -> runSaveCopyJob()
                    ACTION_SAVE_URI -> {
                        val uriStr = intent.getStringExtra(EXTRA_URI) ?: return@execute
                        runSaveUriJob(Uri.parse(uriStr))
                    }
                    ACTION_REPLACE -> runReplaceJob()
                    ACTION_HEALTH_SCAN -> runHealthScanJob()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Unhandled job error for $action", t)
                val finished = withToast(
                    currentState.copy(
                        isBusy = false,
                        activeJob = JobType.NONE,
                        progressPercent = 0,
                        progressMessage = t.message ?: "Operation failed."
                    ),
                    t.message ?: "Operation failed."
                )
                publishState(finished)
                finishForeground(finished, "MKV Repair Error", t.message ?: "Operation failed.")
            } finally {
                releaseWakeLock()
            }
        }
        return START_NOT_STICKY
    }

    private fun runInspectUriJob(uri: Uri, hasWritePermission: Boolean) {
        MkvRepairEngine.resetCancelFlag()
        val stagedRes = MkvRepairEngine.resolveOrStageUri(applicationContext, uri, progressBridge("Staging MKV"))
        if (stagedRes.isFailure) {
            val msg = stagedRes.exceptionOrNull()?.message ?: "Could not open selected MKV file."
            val errReport = MkvInspectionReport(
                displayName = uri.lastPathSegment ?: "selected.mkv",
                sourcePath = uri.toString(),
                sizeBytes = 0L,
                durationSeconds = null,
                formatName = null,
                bitRate = null,
                seekHeadReport = MatroskaSeekHeadInspector.SeekHeadReport(isMatroska = false),
                errorMessage = msg
            )
            val done = currentState.copy(
                hasWritePermission = hasWritePermission,
                inspectionReport = errReport,
                isBusy = false,
                activeJob = JobType.NONE,
                progressPercent = 0,
                progressMessage = ""
            )
            publishState(done)
            finishForeground(done, "Inspection Failed", msg)
            return
        }
        val src = stagedRes.getOrThrow()
        updateProgress(-1, "Inspecting ${src.displayName}", "Inspecting container with FFprobe and SeekHead analyzer...")
        val report = MkvRepairEngine.inspectFile(src.file, src.displayName)
        val done = currentState.copy(
            stagedSource = src,
            inspectionReport = report,
            isBusy = false,
            activeJob = JobType.NONE,
            progressPercent = 100,
            progressMessage = ""
        )
        publishState(done)
        val summary = when {
            !report.errorMessage.isNullOrBlank() -> report.errorMessage
            report.seekHeadReport.isHealthy -> "SeekHead healthy"
            else -> "Needs container repair"
        }
        finishForeground(done, "Inspected ${src.displayName}", summary)
    }

    private fun runInspectFileJob(file: File, autoRepair: Boolean) {
        MkvRepairEngine.resetCancelFlag()
        val src = MkvRepairEngine.buildStagedSourceFromFile(file)
        val preloaded = pendingPreloadedReport?.takeIf { it.sourcePath == file.absolutePath }
        pendingPreloadedReport = null

        val report = if (preloaded != null && preloaded.isValid) {
            preloaded
        } else {
            updateProgress(-1, "Inspecting ${file.name}", "Inspecting container with FFprobe and SeekHead analyzer...")
            MkvRepairEngine.inspectFile(file, file.name)
        }

        if (MkvRepairEngine.isCancelled()) {
            val cancelled = currentState.copy(
                isBusy = false,
                activeJob = JobType.NONE,
                progressPercent = 0,
                progressMessage = ""
            )
            publishState(cancelled)
            finishForeground(cancelled, "Inspection Cancelled", file.name)
            return
        }

        publishState(currentState.copy(stagedSource = src, inspectionReport = report))

        if (autoRepair && report.isValid) {
            runRepairInternal(src, report)
            return
        }

        val done = currentState.copy(
            isBusy = false,
            activeJob = JobType.NONE,
            progressPercent = 100,
            progressMessage = ""
        )
        publishState(done)
        val summary = when {
            !report.errorMessage.isNullOrBlank() -> report.errorMessage
            report.seekHeadReport.isHealthy -> "SeekHead healthy"
            else -> "Needs container repair"
        }
        finishForeground(done, "Inspected ${file.name}", summary)
    }

    private fun runRepairJob() {
        val src = currentState.stagedSource ?: return
        val before = currentState.inspectionReport ?: return
        runRepairInternal(src, before)
    }

    private fun runRepairInternal(src: MkvRepairEngine.StagedSource, before: MkvInspectionReport) {
        updateProgress(0, "Repairing ${src.displayName}", "Starting stream-copy container remux...")
        val res = MkvRepairEngine.repairFile(
            applicationContext,
            src,
            before,
            progressBridge("Repairing ${src.displayName}")
        )
        val done = currentState.copy(
            repairResult = res,
            isBusy = false,
            activeJob = JobType.NONE,
            progressPercent = if (res.success) 100 else 0,
            progressMessage = ""
        )
        publishState(done)
        val title = if (res.success) "Repair Verified" else if (MkvRepairEngine.isCancelled()) "Repair Cancelled" else "Repair Failed"
        val body = if (res.success) "${src.displayName} is ready to save or replace." else (res.errorMessage ?: "Container remux failed.")
        finishForeground(done, title, body)
    }

    private fun runReverifyJob() {
        val before = currentState.inspectionReport ?: return
        val current = currentState.repairResult ?: return
        val tempFile = current.tempOutputFile ?: return
        val after = MkvRepairEngine.inspectFile(tempFile, before.displayName)
        val ver = MkvRepairEngine.verifyRepair(before, after, tempFile)
        val updated = current.copy(
            inspectionAfter = after,
            verification = ver,
            success = ver.passed,
            errorMessage = ver.failureReason
        )
        val done = currentState.copy(
            repairResult = updated,
            isBusy = false,
            activeJob = JobType.NONE,
            progressPercent = 100,
            progressMessage = ""
        )
        publishState(done)
        finishForeground(
            done,
            if (ver.passed) "Verification Passed" else "Verification Failed",
            if (ver.passed) before.displayName else (ver.failureReason ?: "Verification failed.")
        )
    }

    private fun runSaveCopyJob() {
        val src = currentState.stagedSource ?: return
        val tempFile = currentState.repairResult?.tempOutputFile ?: return
        val res = MkvRepairEngine.saveRepairedCopyAlongside(applicationContext, src, tempFile)
        val done = if (res.isSuccess) {
            val saved = res.getOrThrow()
            withToast(
                currentState.copy(
                    resultNotes = currentState.resultNotes + "Saved copy to: ${saved.absolutePath}",
                    isBusy = false,
                    activeJob = JobType.NONE,
                    progressPercent = 100,
                    progressMessage = ""
                ),
                "Saved: ${saved.name}"
            )
        } else {
            val msg = res.exceptionOrNull()?.message ?: "Save failed. Use Save As."
            withToast(
                currentState.copy(
                    resultNotes = currentState.resultNotes + msg,
                    isBusy = false,
                    activeJob = JobType.NONE,
                    progressPercent = 0,
                    progressMessage = ""
                ),
                msg
            )
        }
        publishState(done)
        finishForeground(done, if (res.isSuccess) "Repaired Copy Saved" else "Save Failed", done.toastMessage ?: "")
    }

    private fun runSaveUriJob(targetUri: Uri) {
        val tempFile = currentState.repairResult?.tempOutputFile ?: return
        val res = MkvRepairEngine.saveRepairedCopyToUri(applicationContext, targetUri, tempFile)
        val done = if (res.isSuccess) {
            withToast(
                currentState.copy(
                    resultNotes = currentState.resultNotes + "Saved repaired copy via Storage Access Framework.",
                    isBusy = false,
                    activeJob = JobType.NONE,
                    progressPercent = 100,
                    progressMessage = ""
                ),
                "Repaired MKV saved."
            )
        } else {
            val msg = res.exceptionOrNull()?.message ?: "Save failed."
            withToast(
                currentState.copy(
                    isBusy = false,
                    activeJob = JobType.NONE,
                    progressPercent = 0,
                    progressMessage = ""
                ),
                msg
            )
        }
        publishState(done)
        finishForeground(done, if (res.isSuccess) "Repaired Copy Saved" else "Save Failed", done.toastMessage ?: "")
    }

    private fun runReplaceJob() {
        val src = currentState.stagedSource ?: return
        val tempFile = currentState.repairResult?.tempOutputFile ?: return
        val res = MkvRepairEngine.replaceOriginalConfirmed(applicationContext, src, tempFile)
        val done = if (res.isSuccess) {
            MkvRepairEngine.safeDelete(tempFile)
            withToast(
                currentState.copy(
                    repairResult = currentState.repairResult?.copy(tempOutputFile = null),
                    resultNotes = currentState.resultNotes + "Original replaced with verified repaired MKV.",
                    isBusy = false,
                    activeJob = JobType.NONE,
                    progressPercent = 100,
                    progressMessage = ""
                ),
                "Original replaced with verified MKV."
            )
        } else {
            val msg = res.exceptionOrNull()?.message ?: "Replace failed; original unchanged."
            withToast(
                currentState.copy(
                    resultNotes = currentState.resultNotes + msg,
                    isBusy = false,
                    activeJob = JobType.NONE,
                    progressPercent = 0,
                    progressMessage = ""
                ),
                msg
            )
        }
        publishState(done)
        finishForeground(done, if (res.isSuccess) "Original Replaced" else "Replace Failed", done.toastMessage ?: "")
    }

    private fun runHealthScanJob() {
        val report = MkvRepairEngine.scanLibraryHealth(
            applicationContext,
            progressBridge("Library Health Check")
        )
        val done = currentState.copy(
            healthReport = report,
            isBusy = false,
            activeJob = JobType.NONE,
            progressPercent = if (report.cancelled) 0 else 100,
            progressMessage = ""
        )
        publishState(done)
        val title = if (report.cancelled) "Health Check Cancelled" else "Health Check Complete"
        val summary = if (report.totalFiles == 0) {
            "No media files found in library folders."
        } else {
            "${report.healthyCount} healthy · ${report.warningCount} needs repair · ${report.brokenCount} broken"
        }
        finishForeground(done, title, summary)
    }

    private fun progressBridge(title: String) = object : MkvRepairEngine.ProgressCallback {
        override fun onStage(message: String) {
            updateProgress(currentState.progressPercent, title, message)
        }

        override fun onProgress(percent: Int, message: String) {
            updateProgress(percent, title, message)
        }
    }

    private fun updateProgress(percent: Int, title: String, message: String) {
        val next = currentState.copy(
            progressPercent = percent.coerceIn(-1, 100),
            progressTitle = title,
            progressMessage = message
        )
        publishState(next)
        updateNotification(next, ongoing = true, force = false)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "MKV Repair & Health Check",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Background progress for MKV container repair and library health scans."
                    setShowBadge(false)
                    enableLights(false)
                    enableVibration(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun promoteForeground(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground failed: ${t.message}")
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Throwable) {}
        }
    }

    private fun updateNotification(state: State, ongoing: Boolean, force: Boolean) {
        if (jobFinishing || (ongoing && !state.isBusy)) return
        val now = System.currentTimeMillis()
        val pctDelta = if (state.progressPercent >= 0 && lastNotifPct >= 0) {
            kotlin.math.abs(state.progressPercent - lastNotifPct)
        } else {
            999
        }
        if (!force && now - lastNotifTimeMs < NOTIF_THROTTLE_MS && pctDelta < 2) return
        lastNotifTimeMs = now
        lastNotifPct = state.progressPercent
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.notify(NOTIFICATION_ID, buildNotification(state, ongoing = ongoing))
        } catch (_: Throwable) {}
    }

    private fun finishForeground(state: State, title: String, body: String) {
        jobFinishing = true
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val doneNotif = buildCompletionNotification(title, body)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {}
        try {
            nm?.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {}
        if (!uiVisible) {
            try {
                nm?.notify(COMPLETION_NOTIFICATION_ID, doneNotif)
            } catch (_: Throwable) {}
        } else {
            try {
                nm?.cancel(COMPLETION_NOTIFICATION_ID)
            } catch (_: Throwable) {}
        }
        stopSelf()
    }

    private fun buildNotification(state: State, ongoing: Boolean): Notification {
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MkvRepairActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            piFlags
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_fishbowl_logo)
            .setContentTitle(state.progressTitle.ifBlank { "MKV Repair" })
            .setContentText(state.progressMessage.ifBlank { "Working..." })
            .setStyle(NotificationCompat.BigTextStyle().bigText(state.progressMessage.ifBlank { "Working..." }))
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setAutoCancel(!ongoing)
            .setContentIntent(openIntent)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (ongoing) {
            val indeterminate = state.progressPercent < 0
            builder.setProgress(100, state.progressPercent.coerceIn(0, 100), indeterminate)
            val cancelIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, MkvRepairService::class.java).setAction(ACTION_CANCEL),
                piFlags
            )
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
        }
        return builder.build()
    }

    private fun buildCompletionNotification(title: String, body: String): Notification {
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MkvRepairActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            piFlags
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_fishbowl_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .setTimeoutAfter(COMPLETION_TIMEOUT_MS)
            .setContentIntent(openIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Fishbowl:MkvRepairWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WakeLock acquire failed: ${t.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        if (activeServiceRef === this) {
            activeServiceRef = null
        }
        super.onDestroy()
    }
}
