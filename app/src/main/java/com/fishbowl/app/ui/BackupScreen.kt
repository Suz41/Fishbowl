package com.fishbowl.app.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import com.fishbowl.app.BackupRestoreManager
import com.fishbowl.app.MediaStorageManager
import com.fishbowl.app.backup.BackupDiscovery
import com.fishbowl.app.backup.BackupInspection
import com.fishbowl.app.backup.BackupPart
import com.fishbowl.app.backup.BackupPreferences
import com.fishbowl.app.backup.BackupScheduler
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Modular Kotlin UI screen for Fishbowl selective backup export, SAF folder selection,
 * integrity inspection, retention policy, native JobScheduler scheduling, and restore/recovery.
 */
class BackupScreen @JvmOverloads constructor(
    private val activity: Activity,
    private val onPickSafFolder: Runnable,
    private val onPickRestoreFile: Runnable,
    private val bgExecutor: ExecutorService = Executors.newSingleThreadExecutor()
) {
    private var backupStatusTv: TextView? = null
    private var backupDestSummaryTv: TextView? = null
    private var backupPolicySummaryTv: TextView? = null

    fun buildSection(): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        content.addView(TextView(activity).apply {
            text = "Create verified backups of your FishBowl settings, server configs, library folders, plugins, and Jellyfin database. Configure a persistent external or SAF folder before uninstalling."
            textSize = 12f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 3).toFloat(), 1.15f)
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 6))
        })

        content.addView(TextView(activity).apply {
            text = "Android deletes private app data when uninstalled; SAF/external backups allow 1-tap recovery upon reinstall."
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, 0, 0, UiStyle.dp(activity, 10))
        })

        val statusCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(
                0xFF14151A.toInt(),
                0xFF27272A.toInt(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 8)
            )
            setPadding(UiStyle.dp(activity, 14), UiStyle.dp(activity, 12), UiStyle.dp(activity, 14), UiStyle.dp(activity, 12))
        }

        statusCard.addView(TextView(activity).apply {
            text = "BACKUP SNAPSHOT"
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        })

        backupStatusTv = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 2))
        }
        statusCard.addView(backupStatusTv)

        backupDestSummaryTv = TextView(activity).apply {
            textSize = 11f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }
        statusCard.addView(backupDestSummaryTv)

        backupPolicySummaryTv = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_TEAL)
            setPadding(0, UiStyle.dp(activity, 3), 0, 0)
        }
        statusCard.addView(backupPolicySummaryTv)

        content.addView(statusCard)
        refreshStatusUI()

        val pluginsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, 10), UiStyle.dp(activity, 2), UiStyle.dp(activity, 2))

            val pluginsTextCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "Include Cached Artwork & Metadata"
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = "Plugins, libraries, DB & configs are always saved; toggle ON to also include cached posters"
                    textSize = 10.5f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                })
            }
            addView(pluginsTextCol, LinearLayout.LayoutParams(0, -2, 1.0f))

            addView(Switch(activity).apply {
                isChecked = BackupPreferences.isIncludePluginsAndMetadata(activity)
                setOnCheckedChangeListener { _, isChecked ->
                    BackupPreferences.setIncludePluginsAndMetadata(activity, isChecked)
                }
            })
        }
        content.addView(pluginsRow)

        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiStyle.dp(activity, 10)
            }
        }

        val btnExport = Button(activity).apply {
            text = "EXPORT BACKUP"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFF090A0F.toInt())
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_TEAL, UiStyle.COLOR_TEAL, 0, UiStyle.dp(activity, 8))
            setOnClickListener { triggerExportBackup() }
        }
        actionsRow.addView(btnExport, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 38), 1.0f).apply {
            rightMargin = UiStyle.dp(activity, 6)
        })

        val btnRestore = Button(activity).apply {
            text = "RESTORE..."
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            background = UiStyle.borderedRoundedDrawable(
                0xFF18181B.toInt(),
                0xFF3F3F46.toInt(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 8)
            )
            setOnClickListener { showRestoreOptionsDialog() }
        }
        actionsRow.addView(btnRestore, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 38), 1.0f).apply {
            leftMargin = UiStyle.dp(activity, 6)
        })
        content.addView(actionsRow)

        val btnBackupSettings = Button(activity).apply {
            text = "SETTINGS / SCHEDULE"
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            background = UiStyle.borderedRoundedDrawable(
                Color.TRANSPARENT,
                0xFF27272A.toInt(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 8)
            )
            setOnClickListener { showSettingsDialog() }
        }
        content.addView(btnBackupSettings, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)).apply {
            topMargin = UiStyle.dp(activity, 8)
        })

        return UiStyle.buildCollapsibleCard(
            activity,
            "Backup & Restore",
            "Export / import configs, DB, plugins & auto-schedule",
            content,
            false,
            Runnable { refreshStatusUI() }
        )
    }

    fun refreshStatusUI() {
        val statusView = backupStatusTv ?: return
        val sp = activity.getSharedPreferences(BackupPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        val lastTime = sp.getLong(BackupRestoreManager.PREF_LAST_BACKUP_TIME, 0L)
        val lastSize = sp.getLong(BackupRestoreManager.PREF_LAST_BACKUP_SIZE, 0L)
        val fmt = SimpleDateFormat("MMM dd, yyyy • HH:mm", Locale.getDefault())

        if (lastTime > 0) {
            val sizeSuffix = if (lastSize > 0) " (${MediaStorageManager.formatBytes(lastSize)})" else ""
            statusView.text = "Last Exported: ${fmt.format(Date(lastTime))}$sizeSuffix"
        } else {
            statusView.text = "Scanning storage for existing backups..."
            bgExecutor.execute {
                val result = BackupDiscovery.discoverRecoverableBackups(activity)
                activity.runOnUiThread {
                    val tv = backupStatusTv ?: return@runOnUiThread
                    val newest = result.newestValidArchive
                    tv.text = if (newest != null) {
                        "Latest Valid: ${fmt.format(Date(newest.createdAtMs))} (${MediaStorageManager.formatBytes(newest.sizeBytes)})"
                    } else if (result.archives.isNotEmpty()) {
                        "Found ${result.archives.size} archive(s) (verification issues)"
                    } else {
                        "No backups created yet"
                    }
                }
            }
        }

        backupDestSummaryTv?.let { tv ->
            val safUri = BackupPreferences.getDestinationTreeUri(activity)
            val safLabel = BackupPreferences.getDestinationDisplayLabel(activity)
            if (safUri != null) {
                val hasGrant = hasWritableSafPermission(safUri)
                tv.text = if (hasGrant) {
                    "Destination: SAF (${safLabel ?: "Custom Folder"})"
                } else {
                    "Destination: SAF (${safLabel ?: "Custom Folder"}) — Re-grant needed"
                }
            } else {
                tv.text = "Destination: FishbowlMedia/${BackupRestoreManager.BACKUP_DIR_NAME}"
            }
        }

        backupPolicySummaryTv?.let { tv ->
            val hours = BackupPreferences.getScheduleIntervalHours(activity)
            val retention = BackupPreferences.getRetentionCount(activity)
            val isJobActive = BackupScheduler.isScheduled(activity)
            val schedText = when {
                hours <= 0 -> "Manual"
                hours >= 168 -> if (isJobActive) "Weekly (Active)" else "Weekly (Re-arms on launch)"
                else -> if (isJobActive) "Every ${hours}h (Active)" else "Every ${hours}h (Re-arms on launch)"
            }
            tv.text = "Schedule: $schedText • Retention: Keep $retention"
        }
    }

    private fun hasWritableSafPermission(treeUri: Uri): Boolean {
        return try {
            activity.contentResolver.persistedUriPermissions.any {
                it.uri == treeUri && it.isReadPermission && it.isWritePermission
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun confirmAndRestoreFromUri(uri: Uri) {
        val loadingMsg = arrayOfNulls<TextView>(1)
        val loading = createProgressDialog("VERIFYING ARCHIVE", "Inspecting manifest and CRC integrity...", loadingMsg)
        loading.show()
        bgExecutor.execute {
            val inspection = BackupDiscovery.inspectUri(activity, uri)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                loading.dismiss()
                confirmAndRestoreInspection(inspection, false, null)
            }
        }
    }

    fun showRecoveryPromptDialog(
        discovery: BackupDiscovery.DiscoveryResult,
        onRecovered: Runnable?,
        onStartFresh: Runnable?
    ) {
        val d = Dialog(activity)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setCancelable(false)

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            background = UiStyle.borderedRoundedDrawable(Color.BLACK, UiStyle.COLOR_ACCENT, UiStyle.dp(activity, 1), UiStyle.dp(activity, 12))
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18))
        }
        scroll.addView(box)

        box.addView(TextView(activity).apply {
            text = "EXISTING BACKUP DETECTED"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_TEAL)
        })

        box.addView(TextView(activity).apply {
            text = "Local Jellyfin server data is missing or unconfigured. Choose a backup below to restore your users, libraries, playback history, plugins, and settings before starting."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 10))
        })

        val fmt = SimpleDateFormat("MMM dd, yyyy • HH:mm", Locale.getDefault())
        val newest = discovery.newestValidArchive
        if (newest != null) {
            val partsSummary = if (newest.includedParts.isNotEmpty()) newest.includedParts.joinToString(", ") else "Full Core Backup"
            val recommendedCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = UiStyle.borderedRoundedDrawable(0xFF0E2326.toInt(), UiStyle.COLOR_TEAL, UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
                setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiStyle.dp(activity, 10) }
            }
            recommendedCard.addView(TextView(activity).apply {
                text = "NEWEST VALID BACKUP"
                textSize = 10f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_TEAL)
            })
            recommendedCard.addView(TextView(activity).apply {
                text = "${newest.name}\nv${newest.appVersion} (fmt v${newest.formatVersion}) • ${fmt.format(Date(newest.createdAtMs))} • ${MediaStorageManager.formatBytes(newest.sizeBytes)}\nContents: $partsSummary"
                textSize = 11f
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                setPadding(0, UiStyle.dp(activity, 4), 0, 0)
            })
            box.addView(recommendedCard)

            box.addView(Button(activity).apply {
                text = "RESTORE NEWEST BACKUP"
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(0xFF090A0F.toInt())
                background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_TEAL, UiStyle.COLOR_TEAL, 0, UiStyle.dp(activity, 8))
                setOnClickListener {
                    d.dismiss()
                    confirmAndRestoreInspection(newest, true, onRecovered)
                }
            }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 40)).apply { bottomMargin = UiStyle.dp(activity, 8) })
        }

        if (discovery.archives.size > 1 || (newest == null && discovery.archives.isNotEmpty())) {
            box.addView(TextView(activity).apply {
                text = "AVAILABLE ARCHIVES"
                textSize = 10f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))
            })
            for (ins in discovery.archives.take(5)) {
                box.addView(buildArchiveCard(ins, fmt) {
                    if (!ins.isCompatible) {
                        Toast.makeText(activity, "Cannot restore invalid backup: ${ins.validationMessage}", Toast.LENGTH_LONG).show()
                    } else {
                        d.dismiss()
                        confirmAndRestoreInspection(ins, true, onRecovered)
                    }
                })
            }
        }

        box.addView(Button(activity).apply {
            text = "CHOOSE SAF BACKUP ARCHIVE..."
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_TEAL)
            background = UiStyle.borderedRoundedDrawable(0xFF18181B.toInt(), UiStyle.COLOR_TEAL, UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            setOnClickListener {
                d.dismiss()
                onPickRestoreFile.run()
            }
        }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply { bottomMargin = UiStyle.dp(activity, 8) })

        box.addView(Button(activity).apply {
            text = "START FRESH (SKIP RECOVERY)"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            background = UiStyle.borderedRoundedDrawable(Color.TRANSPARENT, 0xFF27272A.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            setOnClickListener {
                d.dismiss()
                onStartFresh?.run()
            }
        }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)))

        d.setContentView(scroll)
        configureModalWindow(d, 0.92)
        d.show()
    }

    private fun showSettingsDialog() {
        val d = Dialog(activity)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(
                Color.BLACK,
                0xFF27272A.toInt(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
            setPadding(UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18))
        }

        box.addView(TextView(activity).apply {
            text = "BACKUP SETTINGS & SCHEDULE"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
        })

        box.addView(TextView(activity).apply {
            text = "DESTINATION FOLDER"
            textSize = 10f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 12), 0, UiStyle.dp(activity, 4))
        })

        val initialSaf = BackupPreferences.getDestinationTreeUri(activity)
        val initialSafLabel = BackupPreferences.getDestinationDisplayLabel(activity)
        val destCurrentTv = TextView(activity).apply {
            text = if (initialSaf != null) {
                val permOk = hasWritableSafPermission(initialSaf)
                if (permOk) "Active: SAF (${initialSafLabel ?: "Custom Folder"})"
                else "Active: SAF (${initialSafLabel ?: "Custom Folder"}) — Re-pick to authorize"
            } else {
                "Active: FishbowlMedia/${BackupRestoreManager.BACKUP_DIR_NAME}"
            }
            textSize = 11.5f
            setTextColor(0xFFE4E4E7.toInt())
            setPadding(0, 0, 0, UiStyle.dp(activity, 8))
        }
        box.addView(destCurrentTv)

        val destBtnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnPickSaf = Button(activity).apply {
            text = "PICK SAF FOLDER"
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val btnDefaultDest = Button(activity).apply {
            text = "USE DEFAULT"
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }

        UiStyle.stylePillSelectorButton(activity, btnPickSaf, initialSaf != null)
        UiStyle.stylePillSelectorButton(activity, btnDefaultDest, initialSaf == null)

        btnPickSaf.setOnClickListener {
            d.dismiss()
            onPickSafFolder.run()
        }
        btnDefaultDest.setOnClickListener {
            BackupPreferences.setDestinationTreeUri(activity, null, null)
            destCurrentTv.text = "Active: FishbowlMedia/${BackupRestoreManager.BACKUP_DIR_NAME}"
            UiStyle.stylePillSelectorButton(activity, btnPickSaf, false)
            UiStyle.stylePillSelectorButton(activity, btnDefaultDest, true)
            refreshStatusUI()
        }

        destBtnRow.addView(btnPickSaf, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f).apply {
            rightMargin = UiStyle.dp(activity, 6)
        })
        destBtnRow.addView(btnDefaultDest, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f).apply {
            leftMargin = UiStyle.dp(activity, 6)
        })
        box.addView(destBtnRow)

        box.addView(TextView(activity).apply {
            text = "RETENTION (KEEP LATEST ARCHIVES)"
            textSize = 10f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 14), 0, UiStyle.dp(activity, 6))
        })

        val retOptions = intArrayOf(3, 5, 10)
        val retButtons = mutableListOf<Button>()
        val retRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val currentRet = BackupPreferences.getRetentionCount(activity)
        retOptions.forEachIndexed { idx, value ->
            val b = Button(activity).apply {
                text = "KEEP $value"
                textSize = 10.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setOnClickListener {
                    BackupPreferences.setRetentionCount(activity, value)
                    retOptions.forEachIndexed { j, opt -> UiStyle.stylePillSelectorButton(activity, retButtons[j], opt == value) }
                    refreshStatusUI()
                }
            }
            UiStyle.stylePillSelectorButton(activity, b, currentRet == value)
            retButtons.add(b)
            retRow.addView(b, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 34), 1.0f).apply {
                if (idx > 0) leftMargin = UiStyle.dp(activity, 6)
            })
        }
        box.addView(retRow)

        box.addView(TextView(activity).apply {
            text = "AUTOMATIC SCHEDULE"
            textSize = 10f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 14), 0, UiStyle.dp(activity, 6))
        })

        val schedHours = intArrayOf(0, 24, 168)
        val schedLabels = arrayOf("OFF", "EVERY 24H", "EVERY 7D")
        val schedButtons = mutableListOf<Button>()
        val schedRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val currentHours = BackupPreferences.getScheduleIntervalHours(activity)
        schedHours.forEachIndexed { idx, hrs ->
            val b = Button(activity).apply {
                text = schedLabels[idx]
                textSize = 10.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setOnClickListener {
                    val ok = BackupScheduler.applySchedule(activity, hrs)
                    schedHours.forEachIndexed { j, opt -> UiStyle.stylePillSelectorButton(activity, schedButtons[j], opt == hrs) }
                    refreshStatusUI()
                    if (!ok && hrs > 0) {
                        Toast.makeText(activity, "Could not register JobScheduler backup task", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            UiStyle.stylePillSelectorButton(activity, b, currentHours == hrs)
            schedButtons.add(b)
            schedRow.addView(b, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 34), 1.0f).apply {
                if (idx > 0) leftMargin = UiStyle.dp(activity, 6)
            })
        }
        box.addView(schedRow)

        val btnClose = Button(activity).apply {
            text = "DONE"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            background = UiStyle.borderedRoundedDrawable(0xFF18181B.toInt(), 0xFF3F3F46.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            setOnClickListener { d.dismiss() }
        }
        box.addView(btnClose, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 38)).apply {
            topMargin = UiStyle.dp(activity, 16)
        })

        d.setContentView(box)
        configureModalWindow(d, 0.90)
        d.show()
    }

    private fun triggerExportBackup() {
        val msgHolder = arrayOfNulls<TextView>(1)
        val progressDialog = createProgressDialog("EXPORTING BACKUP", "Staging preferences, configs, libraries, plugins & DB...", msgHolder)
        progressDialog.show()

        BackupRestoreManager.exportBackup(activity, object : BackupRestoreManager.BackupCallback {
            override fun onProgress(message: String) {
                msgHolder[0]?.text = message
            }

            override fun onSuccess(backupFile: File?, fileSizeBytes: Long, itemsCount: Int) {
                progressDialog.dismiss()
                refreshStatusUI()
                showExportedModal(backupFile, fileSizeBytes, itemsCount)
            }

            override fun onError(error: String) {
                progressDialog.dismiss()
                Toast.makeText(activity, error, Toast.LENGTH_LONG).show()
            }
        })
    }

    private fun showExportedModal(backupFile: File?, sizeBytes: Long, itemsCount: Int) {
        val d = Dialog(activity)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(Color.BLACK, 0xFF27272A.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 12))
            setPadding(UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18))
        }

        box.addView(TextView(activity).apply {
            text = "BACKUP EXPORTED"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_TEAL)
        })

        val sp = activity.getSharedPreferences(BackupPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        val lastPath = sp.getString(BackupRestoreManager.PREF_LAST_BACKUP_PATH, null)
        val isLocal = backupFile != null && backupFile.exists()
        val locationDisplay = if (isLocal) {
            backupFile!!.absolutePath
        } else {
            lastPath ?: "Selected SAF Folder"
        }

        box.addView(TextView(activity).apply {
            text = "FishBowl verified backup archive created:\n\n" +
                "File: ${backupFile?.name ?: "SAF Backup Archive"}\n" +
                "Size: ${MediaStorageManager.formatBytes(sizeBytes)}\n" +
                "Items: $itemsCount files\n" +
                "Location: $locationDisplay"
            textSize = 11.5f
            setTextColor(0xFFD4D4D8.toInt())
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
            setPadding(0, UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 14))
        })

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val btnShare = Button(activity).apply {
            text = "SHARE / SEND"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFF090A0F.toInt())
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_TEAL, UiStyle.COLOR_TEAL, 0, UiStyle.dp(activity, 8))
            setOnClickListener {
                if (isLocal) {
                    BackupRestoreManager.shareBackupFile(activity, backupFile)
                } else if (lastPath != null) {
                    try {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "application/zip"
                            putExtra(Intent.EXTRA_STREAM, Uri.parse(lastPath))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        activity.startActivity(Intent.createChooser(share, "Share FishBowl Backup Archive"))
                    } catch (t: Throwable) {
                        Toast.makeText(activity, "Cannot share SAF backup: ${t.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        btnRow.addView(btnShare, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 38), 1.0f).apply {
            rightMargin = UiStyle.dp(activity, 6)
        })

        val btnDone = Button(activity).apply {
            text = "DONE"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            background = UiStyle.borderedRoundedDrawable(0xFF18181B.toInt(), 0xFF3F3F46.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            setOnClickListener { d.dismiss() }
        }
        btnRow.addView(btnDone, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 38), 1.0f).apply {
            leftMargin = UiStyle.dp(activity, 6)
        })

        box.addView(btnRow)
        d.setContentView(box)
        configureModalWindow(d, 0.90)
        d.show()
    }

    private fun showRestoreOptionsDialog() {
        val d = Dialog(activity)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            background = UiStyle.borderedRoundedDrawable(Color.BLACK, 0xFF27272A.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 12))
        }

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18))
        }
        scroll.addView(box)

        box.addView(TextView(activity).apply {
            text = "RESTORE CONFIGURATION"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
        })

        box.addView(TextView(activity).apply {
            text = "Inspecting available backups on storage and SAF folders..."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 12))
        })

        val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val loadingBar = ProgressBar(activity).apply { isIndeterminate = true }
        listContainer.addView(loadingBar, LinearLayout.LayoutParams(UiStyle.dp(activity, 28), UiStyle.dp(activity, 28)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = UiStyle.dp(activity, 12)
        })
        box.addView(listContainer)

        val btnPickFile = Button(activity).apply {
            text = "CHOOSE FROM FILES... (SAF)"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_TEAL)
            background = UiStyle.borderedRoundedDrawable(0xFF18181B.toInt(), UiStyle.COLOR_TEAL, UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            setOnClickListener {
                d.dismiss()
                onPickRestoreFile.run()
            }
        }
        box.addView(btnPickFile, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 38)).apply {
            topMargin = UiStyle.dp(activity, 4)
            bottomMargin = UiStyle.dp(activity, 8)
        })

        val btnCancel = Button(activity).apply {
            text = "CANCEL"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            background = UiStyle.borderedRoundedDrawable(Color.TRANSPARENT, 0xFF27272A.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            setOnClickListener { d.dismiss() }
        }
        box.addView(btnCancel, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)))

        d.setContentView(scroll)
        d.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.setDimAmount(0.85f)
            val wlp = WindowManager.LayoutParams().apply {
                copyFrom(win.attributes)
                width = (activity.resources.displayMetrics.widthPixels * 0.92).toInt()
                height = (activity.resources.displayMetrics.heightPixels * 0.68).toInt()
            }
            win.attributes = wlp
        }
        d.show()

        bgExecutor.execute {
            val result = BackupDiscovery.discoverRecoverableBackups(activity)
            val fmt = SimpleDateFormat("MMM dd, yyyy • HH:mm", Locale.getDefault())
            activity.runOnUiThread {
                if (!d.isShowing || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                listContainer.removeAllViews()
                if (result.archives.isEmpty()) {
                    listContainer.addView(TextView(activity).apply {
                        text = "No backups found in FishbowlMedia/${BackupRestoreManager.BACKUP_DIR_NAME}, external drives, or selected SAF folder."
                        textSize = 11f
                        setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                        setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 12))
                    })
                } else {
                    for (ins in result.archives) {
                        listContainer.addView(buildArchiveCard(ins, fmt) {
                            if (!ins.isCompatible) {
                                Toast.makeText(activity, "Invalid backup: ${ins.validationMessage}", Toast.LENGTH_LONG).show()
                            } else {
                                d.dismiss()
                                confirmAndRestoreInspection(ins, false, null)
                            }
                        })
                    }
                }
            }
        }
    }

    private fun buildArchiveCard(ins: BackupInspection, fmt: SimpleDateFormat, onClick: View.OnClickListener): View {
        val isOlder = ins.isCompatible && BackupRestoreManager.isOlderThanLiveDatabase(ins.createdAtMs)
        val borderColor = when {
            !ins.isCompatible -> UiStyle.COLOR_DANGER
            isOlder -> UiStyle.COLOR_WARNING
            else -> 0xFF27272A.toInt()
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(0xFF14151A.toInt(), borderColor, UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiStyle.dp(activity, 8) }
            setOnClickListener(onClick)
        }

        val safTag = if (ins.isSafSource) " [SAF]" else ""
        val badgeText = when {
            !ins.isCompatible -> "INVALID"
            isOlder -> "OLDER THAN CURRENT"
            else -> "VERIFIED v${ins.formatVersion}"
        }
        val badgeColor = when {
            !ins.isCompatible -> UiStyle.COLOR_DANGER
            isOlder -> UiStyle.COLOR_WARNING
            else -> UiStyle.COLOR_TEAL
        }

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = ins.name + safTag
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            addView(TextView(activity).apply {
                text = badgeText
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTextColor(badgeColor)
            })
        }
        card.addView(topRow)

        val partsLine = if (ins.includedParts.isNotEmpty()) {
            ins.includedParts.joinToString(", ")
        } else {
            ins.validationMessage
        }
        card.addView(TextView(activity).apply {
            text = "${fmt.format(Date(ins.createdAtMs))} • ${MediaStorageManager.formatBytes(ins.sizeBytes)} • App ${ins.appVersion}\n$partsLine"
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 3), 0, 0)
        })

        return card
    }

    private fun confirmAndRestoreInspection(
        inspection: BackupInspection,
        autoRestartServer: Boolean,
        onSuccessExtra: Runnable?
    ) {
        if (!inspection.isCompatible) {
            Toast.makeText(activity, "Backup rejected: ${inspection.validationMessage}", Toast.LENGTH_LONG).show()
            return
        }
        showConfirmRestoreDialog(inspection) { selectedParts ->
            val msgHolder = arrayOfNulls<TextView>(1)
            val progressDialog = createProgressDialog("RESTORING CONFIGURATION", "Extracting and verifying selected backup parts...", msgHolder)
            progressDialog.show()

            val callback = object : BackupRestoreManager.RestoreCallback {
                override fun onProgress(message: String) {
                    msgHolder[0]?.text = message
                }

                override fun onSuccess(restoredPrefsCount: Int, restoredConfigsCount: Int) {
                    progressDialog.dismiss()
                    refreshStatusUI()
                    onSuccessExtra?.run()
                    showRestoreSuccessModal(restoredPrefsCount, restoredConfigsCount)
                }

                override fun onError(error: String) {
                    progressDialog.dismiss()
                    Toast.makeText(activity, error, Toast.LENGTH_LONG).show()
                }
            }

            BackupRestoreManager.restoreInspection(activity, inspection, selectedParts, autoRestartServer, callback)
        }
    }

    private fun showConfirmRestoreDialog(inspection: BackupInspection, onConfirmed: (Set<BackupPart>) -> Unit) {
        val d = Dialog(activity)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(Color.BLACK, 0xFF27272A.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 12))
            setPadding(UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18))
        }

        val isOlder = BackupRestoreManager.isOlderThanLiveDatabase(inspection.createdAtMs)
        box.addView(TextView(activity).apply {
            text = if (isOlder) "WARNING: OLDER BACKUP SELECTED" else "CONFIRM RESTORE"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_WARNING)
        })

        val warnText = if (isOlder) {
            "\nWARNING: This backup is OLDER than your current local Jellyfin database! Continuing will replace newer library/watch state."
        } else {
            ""
        }

        box.addView(TextView(activity).apply {
            text = "Restoring from:\n${inspection.name} (fmt v${inspection.formatVersion}, ${MediaStorageManager.formatBytes(inspection.sizeBytes)})$warnText\n\nSelect components to apply:"
            textSize = 11.5f
            setTextColor(0xFFD4D4D8.toInt())
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
            setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 8))
        })

        val archiveParts = inspection.includedParts.toSet()
        val parts = BackupPart.values()
        val checkBoxes = parts.map { part ->
            val presentInArchive = archiveParts.isEmpty() || archiveParts.contains(part.name) ||
                (part == BackupPart.PLUGINS && archiveParts.contains(BackupPart.PLUGINS_AND_METADATA.name))
            CheckBox(activity).apply {
                text = part.label
                textSize = 11.5f
                setTextColor(if (presentInArchive) 0xFFE4E4E7.toInt() else UiStyle.COLOR_MUTED_TEXT)
                isChecked = presentInArchive
                isEnabled = presentInArchive
                setPadding(UiStyle.dp(activity, 4), UiStyle.dp(activity, 2), UiStyle.dp(activity, 4), UiStyle.dp(activity, 2))
            }.also { box.addView(it) }
        }

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val btnProceed = Button(activity).apply {
            text = "RESTORE NOW"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.BLACK)
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_WARNING, UiStyle.COLOR_WARNING, 0, UiStyle.dp(activity, 8))
            setOnClickListener {
                val selected = EnumSet.noneOf(BackupPart::class.java)
                parts.forEachIndexed { i, p -> if (checkBoxes[i].isChecked) selected.add(p) }
                if (selected.isEmpty()) {
                    Toast.makeText(activity, "Select at least one backup component", Toast.LENGTH_SHORT).show()
                } else {
                    d.dismiss()
                    onConfirmed(selected)
                }
            }
        }
        btnRow.addView(btnProceed, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 38), 1.0f).apply {
            rightMargin = UiStyle.dp(activity, 6)
        })

        val btnCancel = Button(activity).apply {
            text = "CANCEL"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            background = UiStyle.borderedRoundedDrawable(0xFF18181B.toInt(), 0xFF3F3F46.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            setOnClickListener { d.dismiss() }
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 38), 1.0f).apply {
            leftMargin = UiStyle.dp(activity, 6)
        })

        box.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 12) })
        d.setContentView(box)
        configureModalWindow(d, 0.90)
        d.show()
    }

    private fun showRestoreSuccessModal(prefsCount: Int, configsCount: Int) {
        val tv = TextView(activity).apply {
            text = "Your backup archive has been verified and applied:\n\n" +
                "- Restored Preference Files: $prefsCount\n" +
                "- Restored Configs, Libraries, Plugins & DB Files: $configsCount\n\n" +
                "Restart Fishbowl or Jellyfin server if needed to reload updated UI preferences."
            textSize = 11.5f
            setTextColor(0xFFD4D4D8.toInt())
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
        }
        UiStyle.showOledDialog(
            activity,
            "CONFIGURATION RESTORED",
            "Restore completed successfully",
            tv,
            "OK",
            UiStyle.COLOR_TEAL,
            null,
            null,
            null
        )
    }

    private fun createProgressDialog(titleText: String, initialMsg: String, msgHolder: Array<TextView?>): Dialog {
        val d = Dialog(activity)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setCancelable(false)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(Color.BLACK, 0xFF27272A.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 12))
            setPadding(UiStyle.dp(activity, 20), UiStyle.dp(activity, 18), UiStyle.dp(activity, 20), UiStyle.dp(activity, 18))
            gravity = Gravity.CENTER_HORIZONTAL
        }

        box.addView(TextView(activity).apply {
            text = titleText
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_HORIZONTAL
        })

        box.addView(ProgressBar(activity).apply { isIndeterminate = true }, LinearLayout.LayoutParams(
            UiStyle.dp(activity, 36),
            UiStyle.dp(activity, 36)
        ).apply {
            topMargin = UiStyle.dp(activity, 14)
            bottomMargin = UiStyle.dp(activity, 10)
        })

        val msgTv = TextView(activity).apply {
            text = initialMsg
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        box.addView(msgTv)
        if (msgHolder.isNotEmpty()) msgHolder[0] = msgTv

        d.setContentView(box)
        configureModalWindow(d, 0.88)
        return d
    }

    private fun configureModalWindow(dialog: Dialog, widthFraction: Double) {
        dialog.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.setDimAmount(0.85f)
            val wlp = WindowManager.LayoutParams().apply {
                copyFrom(win.attributes)
                width = (activity.resources.displayMetrics.widthPixels * widthFraction).toInt()
                height = WindowManager.LayoutParams.WRAP_CONTENT
            }
            win.attributes = wlp
        }
    }
}
