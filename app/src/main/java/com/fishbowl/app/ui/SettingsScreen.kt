package com.fishbowl.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.fishbowl.app.FishbowlQuickSettingsTileService
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.UpdateManager
import com.fishbowl.app.diagnostics.BugReportHelper
import com.fishbowl.app.importer.DownloadDetectionManager
import com.fishbowl.app.importer.MovieImportActivity
import com.fishbowl.app.importer.TmdbMetadataProvider
import com.fishbowl.app.permissions.AppPermissionManager
import com.fishbowl.app.security.FishbowlSecurityManager
import java.util.concurrent.ExecutorService

/**
 * Modular Kotlin UI coordinator assembling Tab 3 (Settings):
 * General & Startup, Storage, Permissions, Security, Playback & Codecs,
 * Software Updates, Backup & Restore, Movie Importer, and About Fishbowl.
 */
class SettingsScreen(
    private val activity: Activity,
    private val controller: JellyfinController?,
    private val bgExecutor: ExecutorService,
    private val storageScreen: StorageScreen,
    private val backupScreen: BackupScreen,
    private val aboutScreen: AboutScreen,
    private val onAutoStartEnabled: Runnable,
    private val onAccountsUpdated: Runnable
) {
    private var securityUsersContainer: LinearLayout? = null
    private var permStorageBadge: TextView? = null
    private var permStorageAction: TextView? = null
    private var permBatteryBadge: TextView? = null
    private var permBatteryAction: TextView? = null
    private var permNotifBadge: TextView? = null
    private var permNotifAction: TextView? = null
    private var btnGrantAllPermissions: Button? = null

    private var updateChannelBadge: TextView? = null
    private var btnChannelStable: Button? = null
    private var btnChannelBeta: Button? = null
    private var updateStatusText: TextView? = null
    private var updateActionBtn: Button? = null
    private var updateForceDownloadBtn: Button? = null

    fun buildView(): View {
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isSmoothScrollingEnabled = true
            isFillViewport = true
            setBackgroundColor(UiStyle.COLOR_BG)
        }

        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 20), UiStyle.dp(activity, 14), UiStyle.dp(activity, 20), UiStyle.dp(activity, 110))
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 14))
            addView(TextView(activity).apply {
                text = "SETTINGS"
                textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            })
            addView(TextView(activity).apply {
                text = "System configuration, storage breakdown, and preferences."
                textSize = 11f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, UiStyle.dp(activity, 2), 0, 0)
            })
        }
        layout.addView(header)

        layout.addView(buildGeneralSection())
        layout.addView(storageScreen.buildSection())
        layout.addView(buildPermissionsSection())
        layout.addView(buildSecuritySection())
        layout.addView(buildStreamingSection())
        layout.addView(buildUpdatesSection())
        layout.addView(backupScreen.buildSection())
        layout.addView(buildMovieImporterSection())
        layout.addView(aboutScreen.buildSection())

        val communityRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiStyle.dp(activity, 4)
                bottomMargin = UiStyle.dp(activity, 14)
            }
        }
        val btnGithub = UiStyle.createActionButton(activity, "GITHUB", UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.COLOR_PRIMARY_TEXT).apply {
            textSize = 10f
            setOnClickListener {
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Suz41/Fishbowl")))
                } catch (_: Throwable) {
                    Toast.makeText(activity, "Could not open browser: https://github.com/Suz41/Fishbowl", Toast.LENGTH_LONG).show()
                }
            }
        }
        communityRow.addView(btnGithub, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 38), 1.0f))
        communityRow.addView(View(activity), LinearLayout.LayoutParams(UiStyle.dp(activity, 8), 1))

        val btnBug = UiStyle.createActionButton(activity, "REPORT A BUG", UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.COLOR_DANGER).apply {
            textSize = 10f
            setOnClickListener { BugReportHelper.openBugReportFlow(activity, null, controller?.logs) }
        }
        communityRow.addView(btnBug, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 38), 1.0f))
        layout.addView(communityRow)

        scroll.addView(layout)
        return scroll
    }

    fun onTabSelected() {
        storageScreen.refreshStorageBar(bgExecutor)
        aboutScreen.refreshRuntimeStatusUI()
        refreshPermissions(AppPermissionManager.getStatus(activity))
        val uMgr = UpdateManager.getInstance(activity)
        if (uMgr.currentState == UpdateManager.State.IDLE) {
            uMgr.checkForUpdates(activity, false)
        }
        refreshUpdateUI()
    }

    fun refreshPermissions(status: AppPermissionManager.PermissionStatus) {
        updateBadgeRow(permStorageBadge, permStorageAction, status.storageGranted, "GRANTED", "Storage access granted", "Tap to grant storage access", UiStyle.COLOR_SUCCESS, UiStyle.COLOR_DANGER)
        updateBadgeRow(permBatteryBadge, permBatteryAction, status.batteryExempted, "EXEMPT", "Unrestricted background execution", "Tap to disable battery restrictions", UiStyle.COLOR_SUCCESS, UiStyle.COLOR_WARNING)
        updateBadgeRow(permNotifBadge, permNotifAction, status.notificationGranted, "GRANTED", "Foreground notifications active", "Tap to enable notifications", UiStyle.COLOR_SUCCESS, UiStyle.COLOR_DANGER)

        val nextMissingLabel = when {
            !status.storageGranted -> "GRANT STORAGE ACCESS"
            !status.notificationGranted -> "GRANT FOREGROUND NOTIFICATIONS"
            else -> "DISABLE BATTERY RESTRICTIONS"
        }
        btnGrantAllPermissions?.let { btn ->
            btn.visibility = View.VISIBLE
            if (status.allEssentialGranted) {
                btn.isEnabled = false
                btn.text = "ALL PERMISSIONS GRANTED ✓"
                btn.background = UiStyle.borderedRoundedDrawable(0xFF142A1E.toInt(), 0xFF10B981.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 10))
                btn.setTextColor(0xFF10B981.toInt())
            } else {
                btn.isEnabled = true
                btn.text = nextMissingLabel
                btn.background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_ACCENT, Color.argb(45, 255, 255, 255), UiStyle.dp(activity, 1), UiStyle.dp(activity, 10))
                btn.setTextColor(Color.WHITE)
            }
        }
    }

    fun refreshUpdateUI() {
        val statusTv = updateStatusText ?: return
        val actionBtn = updateActionBtn ?: return
        val manager = UpdateManager.getInstance(activity)
        val state = manager.currentState
        val currentCode = manager.getCurrentVersionCode(activity)
        val currentName = manager.getCurrentVersionName(activity)
        val channel = manager.updateChannel
        val channelLabel = if (UpdateManager.CHANNEL_BETA == channel) "Beta Channel" else "Stable Channel"

        val verInfo = buildString {
            append("- Installed Build: v").append(currentName).append(" (Build ").append(currentCode).append(")\n")
            append("- Update Channel: ").append(channelLabel).append("\n")
            if (manager.latestVersionCode > 0) {
                append("- Latest on GitHub: v").append(manager.latestVersionName)
                    .append(" (Build ").append(manager.latestVersionCode).append(")\n")
            }
            append("\n")
        }

        updateChannelSelectionUI()
        updateForceDownloadBtn?.visibility = View.GONE

        when (state) {
            UpdateManager.State.IDLE -> {
                statusTv.text = verInfo + "Status: Ready to check GitHub for updates."
                actionBtn.text = "Check for updates"
                actionBtn.visibility = View.VISIBLE
                actionBtn.setOnClickListener { manager.checkForUpdates(activity, true) }
            }
            UpdateManager.State.CHECKING -> {
                statusTv.text = verInfo + "Checking GitHub releases for $channelLabel..."
                actionBtn.visibility = View.GONE
            }
            UpdateManager.State.UP_TO_DATE -> {
                statusTv.text = when {
                    manager.latestVersionCode > 0 && currentCode > manager.latestVersionCode ->
                        verInfo + "Status: Running a newer local build (Build $currentCode) than GitHub release (Build ${manager.latestVersionCode})."
                    manager.latestVersionCode > 0 && currentCode == manager.latestVersionCode ->
                        verInfo + "Status: Running the latest release for $channelLabel. Fishbowl and Jellyfin are up to date."
                    else ->
                        verInfo + "Status: Your app and Jellyfin runtime are up to date."
                }
                actionBtn.text = "Check for updates"
                actionBtn.visibility = View.VISIBLE
                actionBtn.setOnClickListener { manager.checkForUpdates(activity, true) }
                val forceBtn = updateForceDownloadBtn
                if (forceBtn != null && !manager.apkUrl.isEmpty()) {
                    forceBtn.visibility = View.VISIBLE
                    forceBtn.text = "Force Re-download (v${manager.latestVersionName})"
                    forceBtn.setOnClickListener { manager.startDownload(activity) }
                }
            }
            UpdateManager.State.UPDATE_AVAILABLE -> {
                statusTv.text = verInfo + "Status: Update Available! (v${manager.latestVersionName})\n\nWhat's new:\n${manager.latestReleaseNotes}"
                actionBtn.text = "Download update"
                actionBtn.visibility = View.VISIBLE
                actionBtn.setOnClickListener { manager.startDownload(activity) }
            }
            UpdateManager.State.DOWNLOADING -> {
                statusTv.text = verInfo + "Status: Downloading update..."
                actionBtn.visibility = View.GONE
            }
            UpdateManager.State.DOWNLOAD_COMPLETE -> {
                statusTv.text = verInfo + "Status: Update downloaded successfully."
                actionBtn.text = "Verify and install"
                actionBtn.visibility = View.VISIBLE
                actionBtn.setOnClickListener { manager.installUpdate(activity) }
            }
            UpdateManager.State.VERIFYING -> {
                statusTv.text = verInfo + "Status: Verifying SHA-256 package checksum..."
                actionBtn.visibility = View.GONE
            }
            UpdateManager.State.VERIFICATION_SUCCESSFUL -> {
                statusTv.text = verInfo + "Status: Package verified and integrity confirmed."
                actionBtn.text = "Install update"
                actionBtn.visibility = View.VISIBLE
                actionBtn.setOnClickListener { manager.installUpdate(activity) }
            }
            UpdateManager.State.VERIFICATION_FAILED -> {
                statusTv.text = verInfo + "Status: Update verification failed (corrupt file)."
                actionBtn.text = "Retry download"
                actionBtn.visibility = View.VISIBLE
                actionBtn.setOnClickListener { manager.startDownload(activity) }
            }
            UpdateManager.State.PERMISSION_REQUIRED -> {
                statusTv.text = verInfo + "Status: Permission to install unknown apps is required."
                actionBtn.text = "Open settings"
                actionBtn.visibility = View.VISIBLE
                actionBtn.setOnClickListener { manager.openInstallPermissionSettings(activity) }
            }
            UpdateManager.State.DOWNLOAD_FAILED -> {
                statusTv.text = verInfo + "Status: Update download failed. Check network connection."
                actionBtn.text = "Retry download"
                actionBtn.visibility = View.VISIBLE
                actionBtn.setOnClickListener { manager.startDownload(activity) }
            }
            UpdateManager.State.NETWORK_UNAVAILABLE -> {
                statusTv.text = verInfo + "Status: Unable to reach GitHub or rate limit exceeded. Please check connection."
                actionBtn.text = "Check for updates"
                actionBtn.visibility = View.VISIBLE
                actionBtn.setOnClickListener { manager.checkForUpdates(activity, true) }
            }
            UpdateManager.State.RELEASE_UNAVAILABLE -> {
                statusTv.text = verInfo + "Status: No releases currently available for $channelLabel."
                actionBtn.text = "Check for updates"
                actionBtn.visibility = View.VISIBLE
                actionBtn.setOnClickListener { manager.checkForUpdates(activity, true) }
            }
        }
    }

    fun refreshUpdateProgress(downloaded: Long, total: Long) {
        val tv = updateStatusText ?: return
        val manager = UpdateManager.getInstance(activity)
        val currentName = manager.getCurrentVersionName(activity)
        val currentCode = manager.getCurrentVersionCode(activity)
        val channelLabel = if (UpdateManager.CHANNEL_BETA == manager.updateChannel) "Beta Channel" else "Stable Channel"
        val downloadedMb = downloaded / (1024 * 1024)
        val totalMb = total / (1024 * 1024)
        val percent = if (total > 0) ((downloaded * 100) / total).toInt() else 0
        tv.text = "- Installed: v$currentName ($currentCode) - $channelLabel\n\n" +
            "Downloading update: Fishbowl v${manager.latestVersionName}\n$percent%\nProgress: $downloadedMb MB / $totalMb MB"
    }

    private fun updateChannelSelectionUI() {
        val stable = btnChannelStable ?: return
        val beta = btnChannelBeta ?: return
        val isBeta = UpdateManager.CHANNEL_BETA == UpdateManager.getInstance(activity).updateChannel
        if (!isBeta) {
            stable.background = UiStyle.roundedDrawable(UiStyle.COLOR_ACCENT, UiStyle.dp(activity, 6))
            stable.setTextColor(Color.WHITE)
            beta.background = null
            beta.setTextColor(UiStyle.COLOR_MUTED_TEXT)
        } else {
            beta.background = UiStyle.roundedDrawable(0xFFF59E0B.toInt(), UiStyle.dp(activity, 6))
            beta.setTextColor(Color.WHITE)
            stable.background = null
            stable.setTextColor(UiStyle.COLOR_MUTED_TEXT)
        }
        updateChannelBadge?.apply {
            text = if (isBeta) "Beta preview and bleeding-edge builds" else "Official stable releases (Recommended)"
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            background = null
            setPadding(0, UiStyle.dp(activity, 2), 0, 0)
        }
    }

    private fun buildGeneralSection(): View {
        val section = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        section.addView(UiStyle.createSettingsSectionHeader(activity, "GENERAL & STARTUP"))
        val card = UiStyle.createSettingsSectionCard(activity)

        val autoStartRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 4))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "Start on App Launch"
                    textSize = 13.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = "Automatically start Jellyfin server when opening Fishbowl"
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            val prefs = activity.getSharedPreferences("fishbowl", Context.MODE_PRIVATE)
            val appLaunchDefault = prefs.getBoolean("auto_start_app", prefs.getBoolean("auto_start", false))
            addView(Switch(activity).apply {
                isChecked = appLaunchDefault
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit().putBoolean("auto_start_app", checked).putBoolean("auto_start", checked).apply()
                    if (checked) onAutoStartEnabled.run()
                }
            })
        }
        card.addView(autoStartRow)
        card.addView(UiStyle.createDivider(activity))

        val qsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 4))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "Quick Settings Tile"
                    textSize = 13.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = "Toggle Jellyfin server and check live status from notification shade"
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            val btnAddTile = UiStyle.createActionButton(activity, "ADD TILE", Color.argb(25, 56, 189, 248), UiStyle.COLOR_ACCENT).apply {
                textSize = 10f
                setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
                setOnClickListener {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        FishbowlQuickSettingsTileService.requestAddTile(
                            activity,
                            { Toast.makeText(activity, "Fishbowl Quick Settings tile added!", Toast.LENGTH_SHORT).show() },
                            { Toast.makeText(activity, "Quick Settings tile request cancelled or already present.", Toast.LENGTH_SHORT).show() }
                        )
                    } else {
                        Toast.makeText(
                            activity,
                            "To add the Fishbowl tile: swipe down twice from the top of your screen, tap Edit, and drag Fishbowl into active tiles.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            addView(btnAddTile, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 32)))
        }
        card.addView(qsRow)
        section.addView(card)
        return section
    }

    private fun buildPermissionsSection(): View {
        val card = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        card.addView(TextView(activity).apply {
            text = "Verify critical Android permissions for uninterrupted streaming and multitasking survival."
            textSize = 12f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, 0, 0, UiStyle.dp(activity, 10))
        })

        btnGrantAllPermissions = UiStyle.createActionButton(activity, "GRANT ALL PERMISSIONS", UiStyle.COLOR_ACCENT, Color.WHITE).apply {
            textSize = 10.5f
            setOnClickListener { AppPermissionManager.grantNextUngrantedPermission(activity) }
        }
        card.addView(btnGrantAllPermissions, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply {
            bottomMargin = UiStyle.dp(activity, 12)
        })

        val rowStorage = buildPermissionItem(
            "All Files & Media Storage",
            "Grants Jellyfin read access to movies, music, and shows on internal and external drives."
        ) {
            if (AppPermissionManager.isStorageGranted(activity)) {
                Toast.makeText(activity, "Storage access is already granted.", Toast.LENGTH_SHORT).show()
            } else {
                AppPermissionManager.requestStorage(activity)
            }
        }
        permStorageBadge = rowStorage.findViewWithTag("badge")
        permStorageAction = rowStorage.findViewWithTag("action_text")
        card.addView(rowStorage)

        val btnSaf = UiStyle.createOutlineButton(activity, "CONFIGURE MEDIA DRIVES & STORAGE", UiStyle.COLOR_ACCENT, UiStyle.COLOR_ACCENT).apply {
            textSize = 9.5f
            setOnClickListener { StorageScreen.openStorageHub(activity) }
        }
        card.addView(btnSaf, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 32)).apply {
            topMargin = UiStyle.dp(activity, 6)
            bottomMargin = UiStyle.dp(activity, 4)
        })
        card.addView(UiStyle.createDivider(activity, 8))

        val rowBattery = buildPermissionItem(
            "Battery Optimization Exemption",
            "Prevents Android OS from pausing or terminating background playback services."
        ) {
            if (AppPermissionManager.isBatteryOptimizationExempted(activity)) {
                Toast.makeText(activity, "Battery optimization exemption is already active.", Toast.LENGTH_SHORT).show()
            } else {
                AppPermissionManager.requestBatteryOptimizationExemption(activity)
            }
        }
        permBatteryBadge = rowBattery.findViewWithTag("badge")
        permBatteryAction = rowBattery.findViewWithTag("action_text")
        card.addView(rowBattery)
        card.addView(UiStyle.createDivider(activity, 8))

        val rowNotif = buildPermissionItem(
            "Foreground Service Notifications",
            "Maintains persistent media server notification to protect background execution."
        ) {
            if (AppPermissionManager.isNotificationGranted(activity)) {
                Toast.makeText(activity, "Notification permission is already granted.", Toast.LENGTH_SHORT).show()
            } else {
                AppPermissionManager.requestNotification(activity)
            }
        }
        permNotifBadge = rowNotif.findViewWithTag("badge")
        permNotifAction = rowNotif.findViewWithTag("action_text")
        card.addView(rowNotif)
        card.addView(UiStyle.createDivider(activity, 8))

        val rowOem = buildPermissionItem(
            "Background Survival & Auto-Start",
            "Configure system battery management, autostart, and background execution for 24/7 media streaming."
        ) {
            AppPermissionManager.openOemBackgroundSettings(activity)
        }
        rowOem.findViewWithTag<TextView>("badge")?.apply {
            text = "CONFIGURE"
            setTextColor(0xFFFFB74D.toInt())
            background = UiStyle.roundedDrawable(0xFF3A2E1A.toInt(), UiStyle.dp(activity, 8))
        }
        rowOem.findViewWithTag<TextView>("action_text")?.apply {
            text = "Tap to open system power & autostart manager"
            setTextColor(0xFFFFB74D.toInt())
        }
        card.addView(rowOem)

        refreshPermissions(AppPermissionManager.getStatus(activity))

        return UiStyle.buildCollapsibleCard(
            activity,
            "Permissions & Background Survival",
            "Storage access • Battery optimization • Autostart",
            card,
            false,
            Runnable { refreshPermissions(AppPermissionManager.getStatus(activity)) }
        )
    }

    private fun buildPermissionItem(name: String, desc: String, onClick: View.OnClickListener): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 6))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)

            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = name
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = desc
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 2))
                })
                addView(TextView(activity).apply {
                    textSize = 11f
                    tag = "action_text"
                })
            }
            addView(col, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 12) })

            addView(TextView(activity).apply {
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                tag = "badge"
                setPadding(UiStyle.dp(activity, 10), UiStyle.dp(activity, 4), UiStyle.dp(activity, 10), UiStyle.dp(activity, 4))
            }, LinearLayout.LayoutParams(-2, -2))
        }
    }

    private fun updateBadgeRow(
        badge: TextView?,
        action: TextView?,
        granted: Boolean,
        okLabel: String,
        okText: String,
        missingText: String,
        okColor: Int,
        missingColor: Int
    ) {
        badge ?: return
        val color = if (granted) okColor else missingColor
        badge.text = if (granted) okLabel else "REQUIRED"
        badge.setTextColor(color)
        badge.background = UiStyle.borderedRoundedDrawable(
            UiStyle.colorWithAlpha(color, 45),
            UiStyle.colorWithAlpha(color, 120),
            UiStyle.dp(activity, 1),
            UiStyle.dp(activity, 8)
        )
        action?.apply {
            text = if (granted) okText else missingText
            setTextColor(color)
        }
    }

    private fun buildSecuritySection(): View {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val card = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        val hdr = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 6))
            addView(TextView(activity).apply {
                text = "JELLYFIN ACCOUNTS"
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            addView(TextView(activity).apply {
                text = "REFRESH"
                textSize = 10f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_ACCENT)
                setPadding(UiStyle.dp(activity, 6), UiStyle.dp(activity, 2), UiStyle.dp(activity, 6), UiStyle.dp(activity, 2))
                setOnClickListener { refreshSecurityUsersUI() }
            })
        }
        card.addView(hdr)

        securityUsersContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        card.addView(securityUsersContainer)
        refreshSecurityUsersUI()

        content.addView(card)

        return UiStyle.buildCollapsibleCard(
            activity,
            "Security & Identity",
            "Jellyfin user credentials & password management",
            content,
            false,
            Runnable { refreshSecurityUsersUI() }
        )
    }

    private fun refreshSecurityUsersUI() {
        val container = securityUsersContainer ?: return
        bgExecutor.execute {
            val users = FishbowlSecurityManager.getRegisteredUsers(activity)
            activity.runOnUiThread {
                val target = securityUsersContainer ?: return@runOnUiThread
                target.removeAllViews()
                if (users.isEmpty()) {
                    target.addView(TextView(activity).apply {
                        text = "No Jellyfin users configured in jellyfin.db yet. Complete onboarding in Jellyfin Web client."
                        textSize = 11f
                        setTextColor(UiStyle.COLOR_MUTED_TEXT)
                        setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))
                    })
                    return@runOnUiThread
                }
                for (u in users) {
                    val uRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
                        background = UiStyle.borderedRoundedDrawable(0xFF0E1015.toInt(), 0xFF27272A.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
                        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiStyle.dp(activity, 8) }
                    }

                    val topRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(TextView(activity).apply {
                            text = u.username
                            textSize = 13f
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            setTextColor(Color.WHITE)
                        }, LinearLayout.LayoutParams(0, -2, 1.0f))

                        if (u.isAdmin) {
                            addView(TextView(activity).apply {
                                text = "ADMIN"
                                textSize = 8.5f
                                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                                setTextColor(0xFFA78BFA.toInt())
                                setPadding(UiStyle.dp(activity, 5), UiStyle.dp(activity, 2), UiStyle.dp(activity, 5), UiStyle.dp(activity, 2))
                                background = UiStyle.borderedRoundedDrawable(0xFF18181B.toInt(), 0xFF7C3AED.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 4))
                            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = UiStyle.dp(activity, 6) })
                        }

                        val hasPass = u.hasPassword
                        addView(TextView(activity).apply {
                            text = if (hasPass) "PASSWORD SET" else "NO PASSWORD"
                            textSize = 8.5f
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            setTextColor(if (hasPass) UiStyle.COLOR_SUCCESS else 0xFFF59E0B.toInt())
                            setPadding(UiStyle.dp(activity, 5), UiStyle.dp(activity, 2), UiStyle.dp(activity, 5), UiStyle.dp(activity, 2))
                            background = UiStyle.borderedRoundedDrawable(
                                0xFF18181B.toInt(),
                                if (hasPass) 0xFF059669.toInt() else 0xFFD97706.toInt(),
                                UiStyle.dp(activity, 1),
                                UiStyle.dp(activity, 4)
                            )
                        })
                    }
                    uRow.addView(topRow)

                    val btnRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 30)).apply { topMargin = UiStyle.dp(activity, 8) }
                        addView(UiStyle.createActionButton(activity, "SET PASSWORD", 0xFF1C1E24.toInt(), Color.WHITE).apply {
                            textSize = 9f
                            setOnClickListener { showSetPasswordDialog(u.username) }
                        }, LinearLayout.LayoutParams(0, -1, 1.0f))
                        addView(View(activity), LinearLayout.LayoutParams(UiStyle.dp(activity, 8), 1))
                        addView(UiStyle.createActionButton(activity, "RESET TO BLANK", 0xFF18181B.toInt(), 0xFFEF4444.toInt()).apply {
                            textSize = 9f
                            setOnClickListener { showResetPasswordConfirmation(u.username) }
                        }, LinearLayout.LayoutParams(0, -1, 1.0f))
                    }
                    uRow.addView(btnRow)
                    target.addView(uRow)
                }
            }
        }
    }

    private fun showSetPasswordDialog(username: String) {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(TextView(activity).apply {
            text = "Enter the new password for '$username'. It will be securely hashed with PBKDF2-SHA512 directly into jellyfin.db."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, 0, 0, UiStyle.dp(activity, 12))
        })
        val input = EditText(activity).apply {
            isSingleLine = true
            hint = "Enter new password"
            setHintTextColor(UiStyle.COLOR_MUTED_TEXT)
            setTextColor(Color.WHITE)
            background = UiStyle.borderedRoundedDrawable(0xFF18181B.toInt(), 0xFF3F3F46.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            setPadding(UiStyle.dp(activity, 14), UiStyle.dp(activity, 10), UiStyle.dp(activity, 14), UiStyle.dp(activity, 10))
            textSize = 13f
            typeface = Typeface.MONOSPACE
        }
        content.addView(input)

        UiStyle.showOledDialog(activity, "Set Password", "User: $username", content, "SAVE PASSWORD", UiStyle.COLOR_ACCENT, Runnable {
            val newPass = input.text?.toString()?.trim().orEmpty()
            if (newPass.isEmpty()) {
                Toast.makeText(activity, "Password cannot be empty. Use 'RESET TO BLANK' if you want no password.", Toast.LENGTH_LONG).show()
                return@Runnable
            }
            if (controller?.isProcessActive == true) {
                Toast.makeText(activity, "Stop Jellyfin server before modifying passwords directly in jellyfin.db.", Toast.LENGTH_LONG).show()
                return@Runnable
            }
            bgExecutor.execute {
                val ok = FishbowlSecurityManager.setPassword(activity, username, newPass)
                activity.runOnUiThread {
                    if (ok) {
                        Toast.makeText(activity, "Password for '$username' saved successfully.", Toast.LENGTH_LONG).show()
                        refreshSecurityUsersUI()
                        onAccountsUpdated.run()
                    } else {
                        Toast.makeText(activity, "Failed to save password. Stop the server or verify database state.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, "CANCEL", null)
    }

    private fun showResetPasswordConfirmation(username: String) {
        val tv = TextView(activity).apply {
            text = "Are you sure you want to clear the password for '$username'?\n\nThis writes directly into jellyfin.db. You will immediately be able to log in by leaving the password field blank."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
        }
        UiStyle.showOledDialog(activity, "Reset Password to Blank?", "User: $username", tv, "RESET TO BLANK", UiStyle.COLOR_DANGER, Runnable {
            if (controller?.isProcessActive == true) {
                Toast.makeText(activity, "Stop Jellyfin server before resetting passwords in jellyfin.db.", Toast.LENGTH_LONG).show()
                return@Runnable
            }
            bgExecutor.execute {
                val ok = FishbowlSecurityManager.resetPasswordToBlank(activity, username)
                activity.runOnUiThread {
                    if (ok) {
                        Toast.makeText(activity, "Password for '$username' reset to blank.", Toast.LENGTH_LONG).show()
                        refreshSecurityUsersUI()
                        onAccountsUpdated.run()
                    } else {
                        Toast.makeText(activity, "Could not reset password. Stop the server or verify database state.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, "CANCEL", null)
    }

    private fun buildStreamingSection(): View {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val specs = listOf(
            "Transcoding Engine" to "Inbuilt Auto (Direct Play / HW Fallback)",
            "Supported Video Codecs" to "H.264, HEVC, AV1, VP9",
            "Supported Audio Codecs" to "AAC, Opus, FLAC, MP3, AC3",
            "Subtitle Renderer" to "Embedded Subtitles (libass)",
            "Hardware Acceleration" to "MediaCodec / ARM64 NEON"
        )
        specs.forEachIndexed { idx, (k, v) ->
            content.addView(UiStyle.createSpecRow(activity, k, v))
            if (idx < specs.lastIndex) content.addView(UiStyle.createDivider(activity))
        }
        return UiStyle.buildCollapsibleCard(
            activity,
            "Playback & Codecs",
            "Inbuilt automatic engine • H.264, HEVC, AV1, VP9",
            content,
            false
        )
    }

    private fun buildUpdatesSection(): View {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val manager = UpdateManager.getInstance(activity)

        val channelRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 6))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "Update Channel"
                    textSize = 13.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                updateChannelBadge = TextView(activity).apply {
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                }
                addView(updateChannelBadge)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            val pillContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiStyle.borderedRoundedDrawable(0xFF18181B.toInt(), 0xFF27272A.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
                setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, 2), UiStyle.dp(activity, 2), UiStyle.dp(activity, 2))
            }

            btnChannelStable = Button(activity).apply {
                text = "STABLE"
                textSize = 10f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(UiStyle.dp(activity, 12), 0, UiStyle.dp(activity, 12), 0)
                gravity = Gravity.CENTER
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                stateListAnimator = null
                setOnClickListener {
                    if (UpdateManager.CHANNEL_STABLE != manager.updateChannel) {
                        manager.setUpdateChannel(UpdateManager.CHANNEL_STABLE)
                        updateChannelSelectionUI()
                        manager.checkForUpdates(activity, true)
                    }
                }
            }
            pillContainer.addView(btnChannelStable, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)))

            btnChannelBeta = Button(activity).apply {
                text = "BETA"
                textSize = 10f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(UiStyle.dp(activity, 12), 0, UiStyle.dp(activity, 12), 0)
                gravity = Gravity.CENTER
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                stateListAnimator = null
                setOnClickListener {
                    if (UpdateManager.CHANNEL_BETA != manager.updateChannel) {
                        manager.setUpdateChannel(UpdateManager.CHANNEL_BETA)
                        updateChannelSelectionUI()
                        manager.checkForUpdates(activity, true)
                    }
                }
            }
            pillContainer.addView(btnChannelBeta, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)))
            addView(pillContainer)
        }
        content.addView(channelRow)
        updateChannelSelectionUI()
        content.addView(UiStyle.createDivider(activity))

        val updateRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "Check for Updates"
                    textSize = 13.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                updateStatusText = TextView(activity).apply {
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                }
                addView(updateStatusText)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            updateActionBtn = UiStyle.createActionButton(activity, "CHECK FOR UPDATES", UiStyle.COLOR_ACCENT, Color.WHITE).apply { textSize = 10f }
            addView(updateActionBtn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 34)))
        }
        content.addView(updateRow)

        updateForceDownloadBtn = UiStyle.createActionButton(activity, "Force Re-download / Test OTA", UiStyle.COLOR_SURFACE_ELEVATED, 0xFF81C784.toInt()).apply {
            visibility = View.GONE
        }
        content.addView(updateForceDownloadBtn, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply { topMargin = UiStyle.dp(activity, 6) })
        content.addView(UiStyle.createDivider(activity))

        for (svc in manager.universalServiceVersionMatrix) {
            content.addView(buildEngineVersionRow(svc, manager))
        }

        val isBeta = UpdateManager.CHANNEL_BETA == manager.updateChannel
        return UiStyle.buildCollapsibleCard(
            activity,
            "Software Updates",
            "Channel: ${if (isBeta) "Beta" else "Stable"} • OTA updates",
            content,
            false
        )
    }

    private fun buildEngineVersionRow(svc: UpdateManager.ServiceVersionInfo, manager: UpdateManager): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 6))

            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = svc.displayName
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = "v${svc.installedVersion} • ${svc.notes}"
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            addView(TextView(activity).apply {
                text = "[v12.4 COMPATIBLE]"
                setTextColor(UiStyle.COLOR_ACCENT)
                background = UiStyle.borderedRoundedDrawable(0xFF0C2333.toInt(), 0xFF0369A1.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 6))
                textSize = 10f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(UiStyle.dp(activity, 8), UiStyle.dp(activity, 3), UiStyle.dp(activity, 8), UiStyle.dp(activity, 3))
            }, LinearLayout.LayoutParams(-2, -2))

            if ("jellyfin".equals(svc.serviceId, ignoreCase = true)) {
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val report = manager.checkJellyfin124Compatibility(activity)
                    val tv = TextView(activity).apply {
                        text = report.summary
                        textSize = 11.5f
                        typeface = Typeface.MONOSPACE
                        setTextColor(0xFFE4E4E7.toInt())
                        setLineSpacing(UiStyle.dp(activity, 3).toFloat(), 1.2f)
                        setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 8))
                    }
                    UiStyle.showOledDialog(activity, "JELLYFIN v12.4 COMPATIBILITY", "System Requirements & Architecture Verification", tv, "CLOSE", UiStyle.COLOR_ACCENT, null, null, null)
                }
            }
        }
    }

    private fun buildMovieImporterSection(): View {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(TextView(activity).apply {
            text = "Organize browser-downloaded video files into standard Jellyfin movie folder structures (e.g. Movie Title (Year)/Movie Title (Year).ext) with automatic metadata matching."
            textSize = 12f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 3).toFloat(), 1.15f)
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 10))
        })

        val btnOpenImporter = UiStyle.createActionButton(activity, "OPEN MOVIE IMPORTER", Color.WHITE, Color.BLACK).apply {
            setOnClickListener { activity.startActivity(Intent(activity, MovieImportActivity::class.java)) }
        }
        content.addView(btnOpenImporter, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 42)).apply { bottomMargin = UiStyle.dp(activity, 12) })

        val dm = DownloadDetectionManager.getInstance(activity)
        content.addView(buildSwitchRow("Detect New Downloads", "Alerts when browser downloads complete. Never auto-moves files.", dm.isDetectionEnabled) { checked ->
            dm.setDetectionEnabled(checked)
            Toast.makeText(activity, if (checked) "Download detection enabled" else "Download detection disabled", Toast.LENGTH_SHORT).show()
        })
        content.addView(UiStyle.createDivider(activity))

        content.addView(buildSwitchRow("Keep Screen Awake While Importing", "Prevents screen timeout and OS sleep while moving or copying media.", dm.isKeepScreenOnEnabled) { checked ->
            dm.setKeepScreenOnEnabled(checked)
            Toast.makeText(activity, if (checked) "Screen will stay awake during imports" else "Screen wake lock disabled", Toast.LENGTH_SHORT).show()
        })
        content.addView(UiStyle.createDivider(activity))

        val tmdbRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "Metadata Provider (TMDB)"
                    textSize = 13.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = "Optional TMDB API key for automatic posters and overviews."
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            val btnKey = UiStyle.createActionButton(activity, "KEY", UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.COLOR_PRIMARY_TEXT).apply {
                textSize = 10f
                setOnClickListener { showTmdbKeyDialog() }
            }
            addView(btnKey, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 34)))
        }
        content.addView(tmdbRow)
        content.addView(UiStyle.createDivider(activity))

        content.addView(TextView(activity).apply {
            text = "Default Naming: Movie Title (Year)/Movie Title (Year).ext\nConflict Policy: Keep Both (safe versioning) • Retain Original: Enabled"
            textSize = 11f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))
        })

        return UiStyle.buildCollapsibleCard(
            activity,
            "Movie Importer",
            "Downloads organizer, metadata matcher & detection",
            content,
            false
        )
    }

    private fun buildSwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = title
                    textSize = 13.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = subtitle
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            addView(Switch(activity).apply {
                isChecked = checked
                setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
            })
        }
    }

    private fun showTmdbKeyDialog() {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(TextView(activity).apply {
            text = "Enter your personal TMDB API key to fetch movie posters and overviews during import.\n\nLeave blank to use filename heuristics."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, 0, 0, UiStyle.dp(activity, 12))
        })
        val input = EditText(activity).apply {
            setText(TmdbMetadataProvider.getApiKey(activity).orEmpty())
            isSingleLine = true
            hint = "Enter TMDB v3 API Key (optional)"
            setHintTextColor(UiStyle.COLOR_MUTED_TEXT)
            setTextColor(Color.WHITE)
            background = UiStyle.borderedRoundedDrawable(0xFF18181B.toInt(), 0xFF3F3F46.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            setPadding(UiStyle.dp(activity, 14), UiStyle.dp(activity, 10), UiStyle.dp(activity, 14), UiStyle.dp(activity, 10))
            textSize = 13f
            typeface = Typeface.MONOSPACE
        }
        content.addView(input)

        UiStyle.showOledDialog(activity, "TMDB API Configuration", "Movie Importer Metadata", content, "SAVE", UiStyle.COLOR_ACCENT, Runnable {
            val key = input.text.toString().trim()
            TmdbMetadataProvider.setApiKey(activity, key)
            Toast.makeText(activity, if (key.isEmpty()) "TMDB API key cleared" else "TMDB API key saved", Toast.LENGTH_SHORT).show()
        }, "CANCEL", null)
    }
}
