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
import com.fishbowl.app.backup.BackupArchiveEntry
import com.fishbowl.app.backup.BackupPart
import com.fishbowl.app.backup.BackupPreferences
import com.fishbowl.app.backup.BackupScheduler
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.EnumSet
import java.util.Locale

/**
 * Modular Kotlin UI screen for Fishbowl selective backup export, SAF folder selection,
 * retention policy, native JobScheduler scheduling, and selective/full restore.
 */
class BackupScreen(
    private val activity: Activity,
    private val onPickSafFolder: Runnable,
    private val onPickRestoreFile: Runnable
) {
    private var backupStatusTv: TextView? = null
    private var backupDestSummaryTv: TextView? = null
    private var backupPolicySummaryTv: TextView? = null

    fun buildSection(): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        content.addView(TextView(activity).apply {
            text = "Create portable compressed backups of your FishBowl settings, server configs, and Jellyfin user database, or schedule automatic backups."
            textSize = 12f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 3).toFloat(), 1.15f)
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 10))
        })

        // Status Snapshot Card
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

        // Include Plugins & Metadata Toggle
        val pluginsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, 10), UiStyle.dp(activity, 2), UiStyle.dp(activity, 2))

            val pluginsTextCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "Include Plugins & Metadata"
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = "Bundles installed Jellyfin plugins & custom metadata"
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

        // Action Buttons Row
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
            "Export / import configs, DB & auto-schedule",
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
            val existing: List<BackupArchiveEntry> = BackupRestoreManager.listBackupEntries(activity)
            if (existing.isNotEmpty()) {
                val latest = existing[0]
                statusView.text = "Latest Found: ${fmt.format(Date(latest.lastModifiedMs))} (${MediaStorageManager.formatBytes(latest.sizeBytes)})"
            } else {
                statusView.text = "No backups created yet"
            }
        }

        backupDestSummaryTv?.let { tv ->
            val safUri = BackupPreferences.getDestinationTreeUri(activity)
            val safLabel = BackupPreferences.getDestinationDisplayLabel(activity)
            tv.text = if (safUri != null) {
                "Destination: SAF (${safLabel ?: "Custom Folder"})"
            } else {
                "Destination: FishbowlMedia/${BackupRestoreManager.BACKUP_DIR_NAME}"
            }
        }

        backupPolicySummaryTv?.let { tv ->
            val hours = BackupPreferences.getScheduleIntervalHours(activity)
            val retention = BackupPreferences.getRetentionCount(activity)
            val schedText = when {
                hours <= 0 -> "Manual"
                hours >= 168 -> "Weekly (7d)"
                else -> "Every ${hours}h"
            }
            tv.text = "Schedule: $schedText • Retention: Keep $retention"
        }
    }

    fun confirmAndRestoreFromUri(uri: Uri) {
        val doc = DocumentFile.fromSingleUri(activity, uri)
        val name = doc?.name ?: "Selected File Archive"
        confirmAndRestoreArchive(name, null, uri)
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
                "Active: SAF (${initialSafLabel ?: "Custom Folder"})"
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

        // Retention selector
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

        // Auto schedule selector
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
        val progressDialog = createProgressDialog("EXPORTING BACKUP", "Staging preferences and service configs...", msgHolder)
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
            text = "FishBowl configuration archive created successfully:\n\n" +
                "File: ${backupFile?.name ?: "Backup Archive"}\n" +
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
            text = "Select a backup to restore preferences and service configs:"
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 12))
        })

        val backups = BackupRestoreManager.listBackupEntries(activity)
        if (backups.isEmpty()) {
            box.addView(TextView(activity).apply {
                text = "No backups found in FishbowlMedia/${BackupRestoreManager.BACKUP_DIR_NAME} or selected SAF folder"
                textSize = 11f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 12))
            })
        } else {
            val fmt = SimpleDateFormat("MMM dd, yyyy • HH:mm", Locale.getDefault())
            for (entry in backups) {
                val item = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = UiStyle.borderedRoundedDrawable(0xFF14151A.toInt(), 0xFF27272A.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
                    setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                        bottomMargin = UiStyle.dp(activity, 8)
                    }
                }
                val isSafEntry = entry.contentUri != null && entry.file == null
                item.addView(TextView(activity).apply {
                    text = entry.name + if (isSafEntry) "  [SAF]" else ""
                    textSize = 12f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                item.addView(TextView(activity).apply {
                    text = "${fmt.format(Date(entry.lastModifiedMs))} • ${MediaStorageManager.formatBytes(entry.sizeBytes)}"
                    textSize = 10.5f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                })
                item.setOnClickListener {
                    d.dismiss()
                    confirmAndRestoreArchive(entry.name, entry.file, entry.contentUri)
                }
                box.addView(item)
            }
        }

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
                height = (activity.resources.displayMetrics.heightPixels * 0.65).toInt()
            }
            win.attributes = wlp
        }
        d.show()
    }

    private fun confirmAndRestoreArchive(sourceName: String, fileOrNull: File?, uriOrNull: Uri?) {
        showConfirmRestoreDialog(sourceName) { selectedParts ->
            val msgHolder = arrayOfNulls<TextView>(1)
            val progressDialog = createProgressDialog("RESTORING CONFIGURATION", "Extracting and applying selected backup parts...", msgHolder)
            progressDialog.show()

            val callback = object : BackupRestoreManager.RestoreCallback {
                override fun onProgress(message: String) {
                    msgHolder[0]?.text = message
                }

                override fun onSuccess(restoredPrefsCount: Int, restoredConfigsCount: Int) {
                    progressDialog.dismiss()
                    refreshStatusUI()
                    showRestoreSuccessModal(restoredPrefsCount, restoredConfigsCount)
                }

                override fun onError(error: String) {
                    progressDialog.dismiss()
                    Toast.makeText(activity, error, Toast.LENGTH_LONG).show()
                }
            }

            if (fileOrNull != null) {
                BackupRestoreManager.restoreBackup(activity, fileOrNull, selectedParts, callback)
            } else if (uriOrNull != null) {
                BackupRestoreManager.restoreBackup(activity, uriOrNull, selectedParts, callback)
            }
        }
    }

    private fun showConfirmRestoreDialog(sourceName: String, onConfirmed: (Set<BackupPart>) -> Unit) {
        val d = Dialog(activity)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(Color.BLACK, 0xFF27272A.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 12))
            setPadding(UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18), UiStyle.dp(activity, 18))
        }

        box.addView(TextView(activity).apply {
            text = "CONFIRM RESTORE"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_WARNING)
        })

        box.addView(TextView(activity).apply {
            text = "Restoring from:\n$sourceName\n\nChoose components to overwrite (existing media folders are never deleted):"
            textSize = 11.5f
            setTextColor(0xFFD4D4D8.toInt())
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
            setPadding(0, UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 8))
        })

        val parts = BackupPart.values()
        val checkBoxes = parts.map { part ->
            CheckBox(activity).apply {
                text = part.label
                textSize = 11.5f
                setTextColor(0xFFE4E4E7.toInt())
                isChecked = true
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
            text = "Your backup archive has been applied:\n\n" +
                "- Restored Preference Files: $prefsCount\n" +
                "- Restored Service Configs: $configsCount\n\n" +
                "Restart Fishbowl or Jellyfin server to apply all restored network and library settings."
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
