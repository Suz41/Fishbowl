package com.fishbowl.app.ui

import android.app.Activity
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.fishbowl.app.JellyfinStorageActivity
import com.fishbowl.app.MediaStorageManager
import com.fishbowl.app.R
import com.fishbowl.app.StorageDriveHelper
import com.fishbowl.app.core.AppPaths
import com.fishbowl.app.core.HostMaintenance
import com.fishbowl.app.repair.MkvRepairService
import java.io.File
import java.util.concurrent.ExecutorService

/**
 * Modular Kotlin UI screen for Fishbowl Settings storage breakdown, safe cache cleanup,
 * mounted external drive cards, and launching the Media Storage Hub.
 */
class StorageScreen(private val activity: Activity) {

    companion object {
        private const val TAG = "StorageScreen"

        @JvmStatic
        fun openStorageHub(context: Context) {
            context.startActivity(Intent(context, JellyfinStorageActivity::class.java))
        }

        /**
         * Returns true when [file] itself is a symbolic link without following the target.
         */
        @JvmStatic
        fun isSymbolicLink(file: File): Boolean {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                try {
                    return java.nio.file.Files.isSymbolicLink(file.toPath())
                } catch (_: SecurityException) {
                    // Try the platform stat call when NIO access is restricted.
                }
            }
            try {
                val stat = Os.lstat(file.absolutePath)
                if (stat != null && stat.st_mode != 0) {
                    return OsConstants.S_ISLNK(stat.st_mode)
                }
            } catch (_: Throwable) {
                // Fall back on JVM unit tests (unmocked Os) or inaccessible lstat
            }
            return isSymbolicLinkFallback(file)
        }

        private fun isSymbolicLinkFallback(file: File): Boolean {
            try {
                // Use NIO reflectively so minSdk 21 Lint stays clean while JVM tests handle both symlinks and Windows junctions
                val filesCls = Class.forName("java.nio.file.Files")
                val pathCls = Class.forName("java.nio.file.Path")
                val linkOptionCls = Class.forName("java.nio.file.LinkOption")
                val toPathMethod = File::class.java.getMethod("toPath")
                val filePath = toPathMethod.invoke(file)
                if (filesCls.getMethod("isSymbolicLink", pathCls).invoke(null, filePath) == true) {
                    return true
                }
                val parent = file.parentFile ?: return false
                val emptyOpts = java.lang.reflect.Array.newInstance(linkOptionCls, 0)
                val toRealPathMethod = pathCls.getMethod("toRealPath", emptyOpts.javaClass)
                val resolveMethod = pathCls.getMethod("resolve", String::class.java)
                val normalizeMethod = pathCls.getMethod("normalize")
                val toAbsMethod = pathCls.getMethod("toAbsolutePath")
                val realParent = toRealPathMethod.invoke(toPathMethod.invoke(parent), emptyOpts)
                val candidate = normalizeMethod.invoke(
                    toAbsMethod.invoke(resolveMethod.invoke(realParent, file.name))
                )
                val resolvedCandidate = toRealPathMethod.invoke(candidate, emptyOpts)
                return resolvedCandidate != candidate
            } catch (_: Throwable) {
                return try {
                    val canonicalParent = file.parentFile?.canonicalFile
                    val fileInCanonicalDir = if (canonicalParent != null) {
                        File(canonicalParent, file.name)
                    } else {
                        file
                    }
                    fileInCanonicalDir.canonicalFile != fileInCanonicalDir.absoluteFile
                } catch (_: Throwable) {
                    false
                }
            }
        }

        /**
         * Calculates directory byte size while skipping symbolic links so mounted external
         * storage (such as Termux storage/shared) and .so symlinks are never traversed or double-counted.
         */
        @JvmStatic
        fun calculateDirectorySize(dir: File?): Long {
            if (dir == null || isSymbolicLink(dir) || !dir.exists()) return 0L
            if (dir.isFile) return dir.length()
            val files = dir.listFiles() ?: return 0L
            var size = 0L
            for (f in files) {
                if (isSymbolicLink(f)) continue
                size += if (f.isFile) f.length() else calculateDirectorySize(f)
            }
            return size
        }

        @JvmStatic
        fun openSystemStorageSettings(context: Context) {
            val storageIntents = arrayOf(
                Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            )
            for (intent in storageIntents) {
                try {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    return
                } catch (_: Throwable) {}
            }
        }
    }

    private var storageHeaderTitle: TextView? = null
    private var storageHeaderSubtitle: TextView? = null
    private var storageBarContainer: LinearLayout? = null
    private var storageLegendContainer: LinearLayout? = null
    private var externalStorageSection: LinearLayout? = null
    private var btnClearRepairTemp: android.widget.Button? = null

    fun buildSection(): View {
        val section = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        val card = UiStyle.createSettingsSectionCard(activity).apply {
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_CARD,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = UiStyle.dp(activity, 10)
            }
        }

        storageHeaderTitle = TextView(activity).apply {
            text = "Fishbowl Storage"
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        }
        card.addView(storageHeaderTitle)

        storageHeaderSubtitle = TextView(activity).apply {
            text = "Calculating storage breakdown..."
            textSize = 11f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 10))
        }
        card.addView(storageHeaderSubtitle)

        storageBarContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = UiStyle.roundedDrawable(0xFF18181B.toInt(), UiStyle.dp(activity, 5))
            setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, 2), UiStyle.dp(activity, 2), UiStyle.dp(activity, 2))
            layoutParams = LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 10)).apply {
                bottomMargin = UiStyle.dp(activity, 12)
            }
        }
        card.addView(storageBarContainer)

        storageLegendContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 4))
        }
        card.addView(storageLegendContainer)
        card.addView(UiStyle.createDivider(activity))

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 2))
        }

        val btnManage = UiStyle.createActionButton(activity, "MANAGE STORAGE", 0xFF18181B.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
            UiStyle.styleSecondaryButton(activity, this, "MANAGE STORAGE")
            textSize = 10f
            setOnClickListener { openStorageHub(activity) }
        }
        actionRow.addView(btnManage, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f))

        actionRow.addView(View(activity), LinearLayout.LayoutParams(UiStyle.dp(activity, 8), 1))

        val btnClear = UiStyle.createActionButton(activity, "CLEAR CACHE", 0xFF231317.toInt(), 0xFFF43F5E.toInt()).apply {
            UiStyle.styleDestructiveButton(activity, this, "CLEAR CACHE")
            textSize = 10f
            setOnClickListener { showClearCacheConfirmation() }
        }
        actionRow.addView(btnClear, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f))
        card.addView(actionRow)

        val repairTempBtn = UiStyle.createActionButton(
            activity,
            "CLEAR REPAIR TEMP",
            0xFF18181B.toInt(),
            UiStyle.COLOR_SECONDARY_TEXT
        ).apply {
            UiStyle.styleSecondaryButton(activity, this, "CLEAR REPAIR TEMP")
            textSize = 10f
            visibility = View.GONE
            setOnClickListener { showClearRepairTempConfirmation() }
        }
        btnClearRepairTemp = repairTempBtn
        card.addView(repairTempBtn, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)).apply {
            topMargin = UiStyle.dp(activity, 6)
        })

        section.addView(card)

        externalStorageSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        section.addView(externalStorageSection)

        return section
    }

    fun refreshStorageBar(executor: ExecutorService) {
        if (storageBarContainer == null) return
        executor.execute {
            try {
                val extDrives = MediaStorageManager.getConnectedExternalDrives(activity)
                val prefix = AppPaths.prefixDir
                val home = AppPaths.homeDir
                val dataDir = File(home, ".local/share/jellyfin")
                val configDir = File(home, ".config")
                val cacheDir = File(home, ".cache")
                val dataAppDir = File(activity.applicationInfo.dataDir)
                val fullDataDirBytes = calculateDirSize(dataAppDir)

                var apkBytes = 0L
                try {
                    val pkgCodePath = activity.packageCodePath
                    if (pkgCodePath != null) {
                        val apkFile = File(pkgCodePath)
                        if (apkFile.exists()) apkBytes = apkFile.length()
                    }
                } catch (_: Throwable) {}

                val totalAppFootprint = fullDataDirBytes + apkBytes
                var systemQueryTotal = 0L
                var systemQueryCache = 0L
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try {
                        val statsManager = activity.getSystemService(Context.STORAGE_STATS_SERVICE) as? StorageStatsManager
                        val storageManager = activity.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
                        if (statsManager != null && storageManager != null) {
                            val uuid = storageManager.getUuidForPath(dataAppDir)
                            val stats = statsManager.queryStatsForUid(uuid, Process.myUid())
                            systemQueryCache = stats.cacheBytes
                            systemQueryTotal = stats.appBytes + stats.dataBytes + systemQueryCache
                        }
                    } catch (_: Throwable) {}
                }

                val runtimeBytes = calculateDirSize(prefix)
                val dataBytes = calculateDirSize(dataDir) + calculateDirSize(configDir) + apkBytes
                val systemCache = calculateDirSize(activity.cacheDir) + calculateDirSize(cacheDir)
                val rawCache = maxOf(systemCache, maxOf(systemQueryCache, totalAppFootprint - runtimeBytes - dataBytes))
                val cacheBytes = maxOf(systemCache, rawCache)
                val totalHardwareUsed = maxOf(systemQueryTotal, maxOf(totalAppFootprint, runtimeBytes + dataBytes + cacheBytes))

                val repairTempBytes = HostMaintenance.measureMkvRepairTemp(
                    activity.getExternalFilesDir(null),
                    activity.cacheDir
                )
                activity.runOnUiThread {
                    updateStorageBarUI(totalHardwareUsed, dataBytes, runtimeBytes, cacheBytes, executor)
                    updateRepairTempButton(repairTempBytes)
                    updateExternalStorageUI(extDrives)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Storage breakdown failed: ${t.message}")
            }
        }
    }

    private fun updateRepairTempButton(bytes: Long) {
        val btn = btnClearRepairTemp ?: return
        if (bytes > 0L) {
            val label = "CLEAR REPAIR TEMP (${MediaStorageManager.formatBytes(bytes)})"
            btn.text = label
            UiStyle.styleDestructiveButton(activity, btn, label)
            btn.visibility = View.VISIBLE
        } else {
            btn.visibility = View.GONE
        }
    }

    private fun showClearRepairTempConfirmation() {
        if (MkvRepairService.getState().isBusy) {
            Toast.makeText(activity, "An MKV repair is currently running. Please wait until it finishes.", Toast.LENGTH_SHORT).show()
            return
        }
        val bytes = HostMaintenance.measureMkvRepairTemp(activity.getExternalFilesDir(null), activity.cacheDir)
        if (bytes <= 0L) {
            updateRepairTempButton(0L)
            Toast.makeText(activity, "No leftover MKV repair temp files found.", Toast.LENGTH_SHORT).show()
            return
        }
        val tv = TextView(activity).apply {
            text = "Found ${MediaStorageManager.formatBytes(bytes)} of leftover MKV repair temporary files.\n\nThis removes abandoned .repair_*.tmp.mkv and staging files only. Your media library, Jellyfin database, accounts, and watch history will not be touched.\n\n(Idle leftovers older than 30 minutes are also cleared automatically.)"
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
        }
        UiStyle.showOledDialog(
            activity,
            "Clear Repair Temp Files?",
            "Reclaim ${MediaStorageManager.formatBytes(bytes)}",
            tv,
            "CLEAR TEMP",
            0xFFEF4444.toInt(),
            Runnable { executeClearRepairTemp() },
            "CANCEL",
            null
        )
    }

    private fun executeClearRepairTemp() {
        Thread {
            val freed = HostMaintenance.pruneStaleMkvRepairTemp(
                activity.getExternalFilesDir(null),
                activity.cacheDir,
                MkvRepairService.getState().isBusy,
                System.currentTimeMillis(),
                0L
            )
            val remaining = HostMaintenance.measureMkvRepairTemp(activity.getExternalFilesDir(null), activity.cacheDir)
            activity.runOnUiThread {
                updateRepairTempButton(remaining)
                val msg = if (freed > 0L) {
                    "Freed ${MediaStorageManager.formatBytes(freed)} of MKV repair temp files."
                } else if (MkvRepairService.getState().isBusy) {
                    "Skipped cleanup while MKV repair is active."
                } else {
                    "No leftover MKV repair temp files removed."
                }
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    fun showClearCacheConfirmation() {
        val tv = TextView(activity).apply {
            text = "This removes temporary cache, FFmpeg transcode files, and idle MKV repair temp leftovers only.\n\nYour Jellyfin server, libraries, accounts, media, and configurations will not be deleted."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
        }
        UiStyle.showOledDialog(
            activity,
            "Clear Temporary Cache?",
            "Safely reclaim storage space",
            tv,
            "CLEAR CACHE",
            0xFFEF4444.toInt(),
            Runnable { executeSafeClearCache() },
            "CANCEL",
            null
        )
    }

    private fun executeSafeClearCache() {
        Thread {
            var allSuccess = true
            val home = AppPaths.homeDir
            val jellyfinCache = File(home, ".cache/jellyfin")
            val appCache = activity.cacheDir
            val allowedJellyfinSubdirs = arrayOf(
                "transcodes", "audiodb-album", "audiodb-artist",
                "extracted-audio-images", "fanart-movies", "images",
                "imagesbyname", "omdb"
            )

            try {
                val canonicalCache = jellyfinCache.canonicalPath
                if (jellyfinCache.exists() && jellyfinCache.isDirectory) {
                    for (sub in allowedJellyfinSubdirs) {
                        val targetSub = File(jellyfinCache, sub)
                        if (targetSub.exists()) {
                            val canonicalTarget = targetSub.canonicalPath
                            if (canonicalTarget.startsWith(canonicalCache) && canonicalTarget != canonicalCache) {
                                if (!deleteDirectoryRecursively(targetSub)) allSuccess = false
                            }
                        }
                    }
                }
                if (appCache.exists() && appCache.isDirectory) {
                    appCache.listFiles()?.forEach { f ->
                        if (!deleteDirectoryRecursively(f)) allSuccess = false
                    }
                }
                HostMaintenance.pruneStaleMkvRepairTemp(
                    activity.getExternalFilesDir(null),
                    appCache,
                    MkvRepairService.getState().isBusy,
                    System.currentTimeMillis(),
                    0L
                )
            } catch (_: Exception) {
                allSuccess = false
            }

            val remainingRepair = HostMaintenance.measureMkvRepairTemp(activity.getExternalFilesDir(null), appCache)
            val finalOk = allSuccess
            activity.runOnUiThread {
                updateRepairTempButton(remainingRepair)
                Toast.makeText(
                    activity,
                    if (finalOk) "Cache cleared successfully." else "Cache partially cleared. Some temporary files could not be removed.",
                    if (finalOk) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    private fun updateStorageBarUI(
        totalHardwareUsed: Long,
        dataBytes: Long,
        runtimeBytes: Long,
        cacheBytes: Long,
        executor: ExecutorService
    ) {
        storageHeaderTitle?.text = "${MediaStorageManager.formatBytes(totalHardwareUsed)} App Footprint"
        storageHeaderSubtitle?.text = "Hardware storage • Core runtime, databases & cache"

        storageBarContainer?.let { bar ->
            bar.removeAllViews()
            val displayTotal = if (totalHardwareUsed <= 0) 1L else totalHardwareUsed
            addBarSegment(bar, runtimeBytes, displayTotal, 0xFFF59E0B.toInt())
            addBarSegment(bar, dataBytes, displayTotal, 0xFF8B5CF6.toInt())
            addBarSegment(bar, cacheBytes, displayTotal, 0xFFF43F5E.toInt())
        }

        storageLegendContainer?.let { legend ->
            legend.removeAllViews()

            val runtimeItem = createStorageBreakdownItem(
                0xFFF59E0B.toInt(),
                "Jellyfin Runtime & Binaries",
                "Core runtime (.NET 10, Jellyfin, FFmpeg) • Tap for details",
                runtimeBytes,
                totalHardwareUsed
            ).apply {
                isClickable = true
                isFocusable = true
                background = UiStyle.rowRippleDrawable(activity)
                setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, 8), UiStyle.dp(activity, 2), UiStyle.dp(activity, 8))
                setOnClickListener { showRuntimeStorageBreakdownDialog(executor) }
            }
            legend.addView(runtimeItem)
            legend.addView(UiStyle.createHairlineDivider(activity))

            val jfItem = createStorageBreakdownItem(
                0xFF8B5CF6.toInt(),
                "Jellyfin Server & Databases",
                "SQLite metadata, posters, and user watch history • Tap for details",
                dataBytes,
                totalHardwareUsed
            ).apply {
                isClickable = true
                isFocusable = true
                background = UiStyle.rowRippleDrawable(activity)
                setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, 8), UiStyle.dp(activity, 2), UiStyle.dp(activity, 8))
                setOnClickListener { showJellyfinDatabaseBreakdownDialog(executor) }
            }
            legend.addView(jfItem)
            legend.addView(UiStyle.createHairlineDivider(activity))

            val cacheItem = createStorageBreakdownItem(
                0xFFF43F5E.toInt(),
                "Cache, Transcodes & Logs",
                "FFmpeg transcoding buffer, HTTP cache, and logs • Tap for details",
                cacheBytes,
                totalHardwareUsed
            ).apply {
                isClickable = true
                isFocusable = true
                background = UiStyle.rowRippleDrawable(activity)
                setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, 8), UiStyle.dp(activity, 2), UiStyle.dp(activity, 8))
                setOnClickListener { showCacheStorageBreakdownDialog(executor) }
            }
            legend.addView(cacheItem)
        }
    }

    private fun updateExternalStorageUI(extDrives: List<StorageDriveHelper.DriveInfo>?) {
        val extSec = externalStorageSection ?: return
        if (extDrives.isNullOrEmpty()) {
            extSec.visibility = View.GONE
            extSec.removeAllViews()
            return
        }

        extSec.visibility = View.VISIBLE
        extSec.removeAllViews()
        extSec.addView(UiStyle.createSettingsSectionHeader(activity, "DETECTED EXTERNAL STORAGE"))

        for (drive in extDrives) {
            val card = UiStyle.createSettingsSectionCard(activity)
            val headerRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            headerRow.addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_storage)
                setColorFilter(UiStyle.COLOR_PRIMARY_TEXT)
            }, LinearLayout.LayoutParams(UiStyle.dp(activity, 26), UiStyle.dp(activity, 26)))

            headerRow.addView(View(activity), LinearLayout.LayoutParams(UiStyle.dp(activity, 10), 1))

            val titleCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = drive.name ?: "External Drive"
                    textSize = 14.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = drive.rootPath ?: "/storage"
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                })
            }
            headerRow.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1.0f))

            val isReadOnly = Environment.MEDIA_MOUNTED_READ_ONLY.equals(drive.state, ignoreCase = true)
            headerRow.addView(TextView(activity).apply {
                text = if (isReadOnly) "READ-ONLY" else "MOUNTED"
                textSize = 10f
                letterSpacing = 0.08f
                typeface = Typeface.MONOSPACE
                setTextColor(if (isReadOnly) UiStyle.COLOR_WARNING else Color.WHITE)
            })
            card.addView(headerRow)

            if (drive.totalBytes > 0) {
                val usedBytes = Math.max(0L, drive.totalBytes - drive.freeBytes)
                val bar = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    background = UiStyle.roundedDrawable(0xFF18181B.toInt(), UiStyle.dp(activity, 4))
                    setPadding(UiStyle.dp(activity, 1), UiStyle.dp(activity, 1), UiStyle.dp(activity, 1), UiStyle.dp(activity, 1))
                    layoutParams = LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 7)).apply {
                        topMargin = UiStyle.dp(activity, 10)
                        bottomMargin = UiStyle.dp(activity, 6)
                    }
                }
                addBarSegment(bar, usedBytes, drive.totalBytes, if (isReadOnly) UiStyle.COLOR_WARNING else Color.WHITE)
                card.addView(bar)

                card.addView(TextView(activity).apply {
                    text = StorageDriveHelper.formatCapacity(drive.freeBytes, drive.totalBytes)
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                    setPadding(0, 0, 0, UiStyle.dp(activity, 8))
                })
            }

            val actRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 2))
            }

            val btnSync = UiStyle.createActionButton(activity, "SAFE EJECT / SYNC", 0xFF18191E.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
                textSize = 10f
                setOnClickListener { v ->
                    v.isEnabled = false
                    Toast.makeText(activity, "Flushing storage cache & syncing disks...", Toast.LENGTH_SHORT).show()
                    Thread {
                        val ok = MediaStorageManager.flushAndSyncStorage()
                        activity.runOnUiThread {
                            v.isEnabled = true
                            Toast.makeText(
                                activity,
                                if (ok) "Storage buffers synced safely! Safe to unmount when idle." else "Storage sync completed.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }.start()
                }
            }
            actRow.addView(btnSync, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f))
            actRow.addView(View(activity), LinearLayout.LayoutParams(UiStyle.dp(activity, 8), 1))

            val btnOpenMgr = UiStyle.createActionButton(activity, "MANAGE DRIVE", 0xFF18191E.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
                textSize = 10f
                setOnClickListener { openStorageHub(activity) }
            }
            actRow.addView(btnOpenMgr, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f))
            card.addView(actRow)

            extSec.addView(card)
        }
    }

    private fun showRuntimeStorageBreakdownDialog(executor: ExecutorService) {
        val progress = UiStyle.showOledProgressDialog(activity, "ANALYZING RUNTIME", "Calculating Jellyfin runtime storage...")
        executor.execute {
            try {
                val prefix = AppPaths.prefixDir
                val usrBytes = calculateDirSize(prefix)
                val dotnetBytes = calculateDirSize(File(prefix, "lib/dotnet"))
                val jfBinBytes = calculateDirSize(File(prefix, "lib/jellyfin"))
                val ffmpegOpt = File(prefix, "opt/jellyfin")
                val ffmpegBin = File(prefix, "bin/ffmpeg")
                val ffprobeBin = File(prefix, "bin/ffprobe")
                val ffmpegBytes = calculateDirSize(ffmpegOpt) +
                    (if (ffmpegBin.exists()) ffmpegBin.length() else 0L) +
                    (if (ffprobeBin.exists()) ffprobeBin.length() else 0L)
                val baseSysBytes = maxOf(0L, usrBytes - dotnetBytes - jfBinBytes - ffmpegBytes)

                activity.runOnUiThread {
                    progress.dismiss()
                    val content = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 8))
                    }
                    content.addView(TextView(activity).apply {
                        text = "Total Runtime Footprint: ${MediaStorageManager.formatBytes(usrBytes)}"
                        textSize = 11f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(0xFFF59E0B.toInt())
                        setPadding(0, 0, 0, UiStyle.dp(activity, 12))
                    })
                    addBreakdownIfNonZero(content, 0xFF512BD4.toInt(), ".NET 10 Runtime Engine", "Cross-platform CLR host (/usr/lib/dotnet)", dotnetBytes, usrBytes)
                    addBreakdownIfNonZero(content, 0xFFAB03A9.toInt(), "Jellyfin Server Core Binaries", "Server assembly DLLs & web assets (/usr/lib/jellyfin)", jfBinBytes, usrBytes)
                    addBreakdownIfNonZero(content, 0xFFF59E0B.toInt(), "FFmpeg Transcoding Engine", "Media encoding libraries & binaries (/usr/opt/jellyfin)", ffmpegBytes, usrBytes)
                    addBreakdownIfNonZero(content, UiStyle.COLOR_MUTED_TEXT, "Shared System Libraries", "Required runtime libraries & certificates (/usr)", baseSysBytes, usrBytes)

                    UiStyle.showOledDialog(activity, "Jellyfin Runtime & Binaries", "Itemized runtime storage usage", content, null, 0, null, "CLOSE", null)
                }
            } catch (t: Throwable) {
                activity.runOnUiThread {
                    progress.dismiss()
                    Toast.makeText(activity, "Failed to analyze storage: ${t.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showJellyfinDatabaseBreakdownDialog(executor: ExecutorService) {
        val progress = UiStyle.showOledProgressDialog(activity, "ANALYZING DATABASES", "Calculating itemized Jellyfin server breakdown...")
        executor.execute {
            try {
                val home = AppPaths.homeDir
                val jfShare = File(home, ".local/share/jellyfin")
                val dataDbBytes = calculateDirSize(File(jfShare, "data"))
                val metadataBytes = calculateDirSize(File(jfShare, "metadata"))
                val pluginsBytes = calculateDirSize(File(jfShare, "plugins"))
                val rootBytes = calculateDirSize(File(jfShare, "root"))
                val configBytes = calculateDirSize(File(home, ".config/jellyfin"))
                var apkBytes = 0L
                try {
                    val pkgCodePath = activity.packageCodePath
                    if (pkgCodePath != null) {
                        val apkFile = File(pkgCodePath)
                        if (apkFile.exists()) apkBytes = apkFile.length()
                    }
                } catch (_: Throwable) {}

                val totalBytes = dataDbBytes + metadataBytes + pluginsBytes + rootBytes + configBytes + apkBytes

                activity.runOnUiThread {
                    progress.dismiss()
                    val content = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 8))
                    }
                    content.addView(TextView(activity).apply {
                        text = "Total Jellyfin Server & Database Footprint: ${MediaStorageManager.formatBytes(totalBytes)}"
                        textSize = 11f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(0xFF8B5CF6.toInt())
                        setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 12))
                    })
                    addBreakdownIfNonZero(content, 0xFF8B5CF6.toInt(), "SQLite Databases & User State", "jellyfin.db, library.db, users.db, watch states & playback progress", dataDbBytes, totalBytes)
                    addBreakdownIfNonZero(content, 0xFFA78BFA.toInt(), "Metadata & Poster Artwork", "Movie covers, TV backdrops, actor portraits & chapter images", metadataBytes, totalBytes)
                    addBreakdownIfNonZero(content, 0xFFC4B5FD.toInt(), "Installed Plugins & Assemblies", "Community plugin DLLs, manifests, and package configurations", pluginsBytes, totalBytes)
                    addBreakdownIfNonZero(content, 0xFF6366F1.toInt(), "Server XML Configurations", "system.xml, encoding.xml, network.xml, transcoding rules", configBytes, totalBytes)
                    addBreakdownIfNonZero(content, 0xFF818CF8.toInt(), "Virtual Library Links", "Folder mapping links connecting your media libraries", rootBytes, totalBytes)
                    addBreakdownIfNonZero(content, UiStyle.COLOR_MUTED_TEXT, "App Package & Native Engines", "Base Android APK and bundled native architecture libraries", apkBytes, totalBytes)

                    UiStyle.showOledDialog(activity, "Jellyfin Server & Databases", "Itemized breakdown of Jellyfin server core data and databases", content, null, 0, null, "CLOSE", null)
                }
            } catch (t: Throwable) {
                activity.runOnUiThread {
                    progress.dismiss()
                    Toast.makeText(activity, "Failed to analyze databases: ${t.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showCacheStorageBreakdownDialog(executor: ExecutorService) {
        val progress = UiStyle.showOledProgressDialog(activity, "ANALYZING CACHE", "Calculating cache and transcoding buffer...")
        executor.execute {
            try {
                val home = AppPaths.homeDir
                val jfShare = File(home, ".local/share/jellyfin")
                val jfLog = File(jfShare, "log")
                val jfCache = File(home, ".cache/jellyfin")
                val transcodeBytes = calculateDirSize(File(jfCache, "transcodes"))
                val fullCacheBytes = calculateDirSize(jfCache)
                val webCacheBytes = maxOf(0L, fullCacheBytes - transcodeBytes)
                val logBytes = calculateDirSize(jfLog)
                val appCacheBytes = calculateDirSize(activity.cacheDir)
                val totalBytes = transcodeBytes + webCacheBytes + logBytes + appCacheBytes

                activity.runOnUiThread {
                    progress.dismiss()
                    val content = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 8))
                    }
                    content.addView(TextView(activity).apply {
                        text = "Total Temporary & Cache Footprint: ${MediaStorageManager.formatBytes(totalBytes)}"
                        textSize = 11f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(0xFFF43F5E.toInt())
                        setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 12))
                    })
                    addBreakdownIfNonZero(content, 0xFFF43F5E.toInt(), "Active Transcoding Buffer", "Temporary HLS video fragments, transcoded audio & video chunks", transcodeBytes, totalBytes)
                    addBreakdownIfNonZero(content, 0xFFFB7185.toInt(), "Web & Metadata API Cache", "Cached TheMovieDB / Fanart.tv requests & Web UI assets", webCacheBytes, totalBytes)
                    addBreakdownIfNonZero(content, 0xFFE11D48.toInt(), "Server Execution Logs", "Jellyfin runtime logs tracking playback sessions and system events", logBytes, totalBytes)
                    addBreakdownIfNonZero(content, 0xFF9F1239.toInt(), "Internal App WebView Cache", "Android WebView cache, temporary thumbnail rendering cache", appCacheBytes, totalBytes)

                    val btnClear = UiStyle.createOutlineButton(
                        activity,
                        "PURGE TEMPORARY CACHE (${MediaStorageManager.formatBytes(totalBytes)})",
                        0xFFF43F5E.toInt(),
                        0xFFF43F5E.toInt()
                    ).apply {
                        textSize = 10.5f
                        setOnClickListener { showClearCacheConfirmation() }
                    }
                    content.addView(btnClear, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 38)).apply {
                        topMargin = UiStyle.dp(activity, 8)
                    })

                    UiStyle.showOledDialog(activity, "Cache, Transcodes & Logs", "Itemized breakdown of temporary cache and transcodes", content, null, 0, null, "CLOSE", null)
                }
            } catch (t: Throwable) {
                activity.runOnUiThread {
                    progress.dismiss()
                    Toast.makeText(activity, "Failed to analyze cache: ${t.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun addBreakdownIfNonZero(
        container: LinearLayout,
        color: Int,
        title: String,
        subtitle: String,
        bytes: Long,
        totalBytes: Long
    ) {
        if (bytes <= 0) return
        if (container.childCount > 1) {
            container.addView(UiStyle.createDivider(activity))
        }
        container.addView(createStorageBreakdownItem(color, title, subtitle, bytes, totalBytes))
    }

    private fun addBarSegment(parent: LinearLayout, bytes: Long, total: Long, color: Int) {
        if (bytes <= 0) return
        val weight = maxOf(0.02f, bytes.toFloat() / total.coerceAtLeast(1L))
        parent.addView(View(activity).apply {
            setBackgroundColor(color)
            layoutParams = LinearLayout.LayoutParams(0, -1, weight).apply {
                rightMargin = UiStyle.dp(activity, 1)
            }
        })
    }

    private fun createStorageBreakdownItem(
        color: Int,
        title: String,
        subtitle: String,
        bytes: Long,
        totalBytes: Long
    ): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))

            addView(View(activity).apply {
                background = UiStyle.roundedDrawable(color, UiStyle.dp(activity, 4))
            }, LinearLayout.LayoutParams(UiStyle.dp(activity, 8), UiStyle.dp(activity, 8)).apply {
                rightMargin = UiStyle.dp(activity, 10)
            })

            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = title
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                if (subtitle.isNotEmpty()) {
                    addView(TextView(activity).apply {
                        text = subtitle
                        textSize = 10.5f
                        setTextColor(UiStyle.COLOR_MUTED_TEXT)
                        setPadding(0, UiStyle.dp(activity, 1), 0, 0)
                    })
                }
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            val pct = if (totalBytes > 0) Math.round(bytes.toDouble() * 100.0 / totalBytes).toInt() else 0
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                addView(TextView(activity).apply {
                    text = MediaStorageManager.formatBytes(bytes)
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(0xFFE4E4E7.toInt())
                })
                addView(TextView(activity).apply {
                    text = "$pct%"
                    textSize = 10f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                })
            })
        }
    }

    private fun deleteDirectoryRecursively(fileOrDir: File?): Boolean {
        if (fileOrDir == null) return true
        // Unlink symlinks directly without recursing into external targets
        if (isSymbolicLink(fileOrDir)) {
            return fileOrDir.delete()
        }
        if (!fileOrDir.exists()) return true
        if (fileOrDir.isDirectory) {
            fileOrDir.listFiles()?.forEach { child -> deleteDirectoryRecursively(child) }
        }
        return fileOrDir.delete()
    }

    private fun calculateDirSize(dir: File?): Long = calculateDirectorySize(dir)
}
