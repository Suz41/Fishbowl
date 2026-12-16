package com.fishbowl.app.backup

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import com.fishbowl.app.BackupRestoreManager
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Schedules periodic automatic Fishbowl backups using Android's native [JobScheduler].
 * Requires no additional WorkManager dependencies and avoids BOOT_COMPLETED restrictions.
 */
object BackupScheduler {
    private const val TAG = "BackupScheduler"
    const val JOB_ID = 4108

    @JvmStatic
    fun applySchedule(context: Context, intervalHours: Int): Boolean {
        val appContext = context.applicationContext
        BackupPreferences.setScheduleIntervalHours(appContext, intervalHours)
        val scheduler = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            ?: return false

        scheduler.cancel(JOB_ID)
        if (intervalHours <= 0) {
            Log.i(TAG, "Automatic scheduled backups disabled.")
            return true
        }

        val intervalMs = TimeUnit.HOURS.toMillis(intervalHours.toLong().coerceAtLeast(6L))
        val component = ComponentName(appContext, FishbowlBackupJobService::class.java)
        val builder = JobInfo.Builder(JOB_ID, component)
            .setPeriodic(intervalMs)
            .setPersisted(false) // Do not require RECEIVE_BOOT_COMPLETED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setRequiresBatteryNotLow(true)
        }

        val scheduled = scheduler.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS
        Log.i(TAG, "Scheduled automatic backup every ${intervalHours}h -> success=$scheduled")
        return scheduled
    }

    @JvmStatic
    fun isScheduled(context: Context): Boolean {
        val scheduler = context.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            ?: return false
        return scheduler.allPendingJobs.any { it.id == JOB_ID }
    }

    /**
     * Re-arms periodic scheduled backup job on launch/restore if user configured an interval
     * and the non-persisted JobScheduler entry is no longer registered.
     */
    @JvmStatic
    fun rearmIfNeeded(context: Context): Boolean {
        val appContext = context.applicationContext
        val hours = BackupPreferences.getScheduleIntervalHours(appContext)
        if (hours <= 0) return false
        if (isScheduled(appContext)) return true
        return applySchedule(appContext, hours)
    }
}

/**
 * Background [JobService] running scheduled automatic Fishbowl backups off the main thread.
 */
class FishbowlBackupJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val ctx = applicationContext
        val parts = if (BackupPreferences.isIncludePluginsAndMetadata(ctx)) {
            BackupPart.all()
        } else {
            BackupPart.coreDefaults()
        }
        val req = BackupRequest(
            parts = parts,
            stopServerForConsistency = true,
            destinationTreeUri = BackupPreferences.getDestinationTreeUri(ctx),
            retentionCount = BackupPreferences.getRetentionCount(ctx)
        )
        BackupRestoreManager.exportBackup(ctx, req, object : BackupRestoreManager.BackupCallback {
            override fun onProgress(message: String?) {}
            override fun onSuccess(backupFile: File?, fileSizeBytes: Long, itemsCount: Int) {
                Log.i("FishbowlBackupJob", "Scheduled backup succeeded ($itemsCount items, $fileSizeBytes bytes)")
                jobFinished(params, false)
            }
            override fun onError(error: String?) {
                Log.w("FishbowlBackupJob", "Scheduled backup failed: $error")
                jobFinished(params, false)
            }
        })
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
