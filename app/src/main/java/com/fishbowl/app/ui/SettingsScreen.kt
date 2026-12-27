package com.fishbowl.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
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
import com.fishbowl.app.JellyfinBootstrapper
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.UpdateManager
import com.fishbowl.app.diagnostics.BugReportHelper
import com.fishbowl.app.diagnostics.ResourceMonitor
import com.fishbowl.app.importer.DownloadDetectionManager
import com.fishbowl.app.importer.MovieImportActivity
import com.fishbowl.app.importer.TmdbMetadataProvider
import com.fishbowl.app.permissions.AppPermissionManager
import com.fishbowl.app.security.FishbowlSecurityManager
import java.util.concurrent.ExecutorService

/**
 * Modular Kotlin UI coordinator assembling Tab 3 (Settings), aligned with Fishbowl's
 * pure-black OLED Home aesthetic: hairline-bordered #0C0D10 cards, solid white primary CTAs,
 * monochrome secondary controls, plain status text, and clean typography.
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
    private var permStorageStatus: TextView? = null
    private var permBatteryStatus: TextView? = null
    private var permNotifStatus: TextView? = null
    private var btnGrantAllPermissions: Button? = null

    private var updateChannelSubtitle: TextView? = null
    private var btnChannelStable: Button? = null
    private var btnChannelBeta: Button? = null
    private var updateStatusText: TextView? = null
    private var updateActionBtn: Button? = null
    private var updateForceDownloadBtn: Button? = null
    private var resourceMonitorSummaryTv: TextView? = null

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
            setPadding(0, 0, 0, UiStyle.dp(activity, 14))
            addView(TextView(activity).apply {
                text = "SETTINGS"
                textSize = 14f
                letterSpacing = 0.12f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(Color.WHITE)
            })
        }
        layout.addView(header)

        layout.addView(buildGroupLabel("GENERAL", topMarginDp = 0))
        layout.addView(buildGeneralSection())

        layout.addView(buildGroupLabel("SYSTEM", topMarginDp = 12))
        layout.addView(storageScreen.buildSection())
        layout.addView(styleCard(buildPermissionsSection(), bottomMarginDp = 10))
        layout.addView(styleCard(buildConnectionAddressesSection(), bottomMarginDp = 10))
        layout.addView(styleCard(buildSecuritySection(), bottomMarginDp = 10))
        layout.addView(styleCard(backupScreen.buildSection(), bottomMarginDp = 0))

        layout.addView(buildGroupLabel("MEDIA & PLAYBACK", topMarginDp = 18))
        layout.addView(styleCard(buildStreamingSection(), bottomMarginDp = 10))
        layout.addView(styleCard(buildMovieImporterSection(), bottomMarginDp = 0))

        layout.addView(buildGroupLabel("APP", topMarginDp = 18))
        layout.addView(styleCard(buildUpdatesSection(), bottomMarginDp = 10))
        layout.addView(styleCard(aboutScreen.buildSection(), bottomMarginDp = 14))

        val communityRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiStyle.dp(activity, 4)
                bottomMargin = UiStyle.dp(activity, 14)
            }
        }
        val btnGithub = createSecondaryButton("GITHUB", UiStyle.COLOR_PRIMARY_TEXT).apply {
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

        val btnBug = createSecondaryButton("REPORT BUG", UiStyle.COLOR_DANGER).apply {
            UiStyle.styleDestructiveButton(activity, this, "REPORT BUG")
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
        refreshResourceSummary()
        val uMgr = UpdateManager.getInstance(activity)
        if (uMgr.currentState == UpdateManager.State.IDLE) {
            uMgr.checkForUpdates(activity, false)
        }
        refreshUpdateUI()
    }

    fun refreshPermissions(status: AppPermissionManager.PermissionStatus) {
        updatePermText(permStorageStatus, status.storageGranted, "Granted", UiStyle.COLOR_PRIMARY_TEXT, UiStyle.COLOR_DANGER)
        updatePermText(permBatteryStatus, status.batteryExempted, "Exempt", UiStyle.COLOR_PRIMARY_TEXT, UiStyle.COLOR_WARNING)
        updatePermText(permNotifStatus, status.notificationGranted, "Granted", UiStyle.COLOR_PRIMARY_TEXT, UiStyle.COLOR_DANGER)

        val nextMissingLabel = when {
            !status.storageGranted -> "GRANT STORAGE ACCESS"
            !status.notificationGranted -> "GRANT NOTIFICATIONS"
            else -> "ALLOW UNRESTRICTED BATTERY"
        }
        btnGrantAllPermissions?.let { btn ->
            if (status.allEssentialGranted) {
                btn.visibility = View.GONE
            } else {
                btn.visibility = View.VISIBLE
                btn.isEnabled = true
                UiStyle.applySolidButtonStyle(activity, btn, nextMissingLabel, Color.WHITE, Color.BLACK, true)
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
        val channelLabel = if (UpdateManager.CHANNEL_BETA == channel) "Beta" else "Stable"

        val header = buildString {
            append("Installed: v").append(currentName).append(" (").append(currentCode).append(") · ").append(channelLabel)
            if (manager.latestVersionCode > 0) {
                append("\nLatest on GitHub: v").append(manager.latestVersionName).append(" (").append(manager.latestVersionCode).append(")")
            }
        }

        updateChannelSelectionUI()
        updateForceDownloadBtn?.visibility = View.GONE

        when (state) {
            UpdateManager.State.IDLE -> {
                statusTv.text = "$header\nReady to check for updates."
                showPrimaryUpdateAction(actionBtn, "CHECK FOR UPDATES") { manager.checkForUpdates(activity, true) }
            }
            UpdateManager.State.CHECKING -> {
                statusTv.text = "$header\nChecking GitHub releases..."
                actionBtn.visibility = View.GONE
            }
            UpdateManager.State.UP_TO_DATE -> {
                val msg = when {
                    manager.latestVersionCode > 0 && currentCode > manager.latestVersionCode ->
                        "Running a newer local build."
                    else -> "Up to date."
                }
                statusTv.text = "$header\n$msg"
                showPrimaryUpdateAction(actionBtn, "CHECK FOR UPDATES") { manager.checkForUpdates(activity, true) }
                val forceBtn = updateForceDownloadBtn
                if (forceBtn != null && manager.apkUrl.isNotEmpty()) {
                    forceBtn.visibility = View.VISIBLE
                    forceBtn.text = "FORCE RE-DOWNLOAD (v${manager.latestVersionName})"
                    forceBtn.setOnClickListener { manager.startDownload(activity) }
                }
            }
            UpdateManager.State.UPDATE_AVAILABLE -> {
                statusTv.text = "$header\nUpdate available: v${manager.latestVersionName}\n${manager.latestReleaseNotes}"
                showPrimaryUpdateAction(actionBtn, "DOWNLOAD UPDATE") { manager.startDownload(activity) }
            }
            UpdateManager.State.DOWNLOADING -> {
                statusTv.text = "$header\nDownloading update..."
                actionBtn.visibility = View.GONE
            }
            UpdateManager.State.DOWNLOAD_COMPLETE -> {
                statusTv.text = "$header\nDownload complete."
                showPrimaryUpdateAction(actionBtn, "VERIFY & INSTALL") { manager.installUpdate(activity) }
            }
            UpdateManager.State.VERIFYING -> {
                statusTv.text = "$header\nVerifying package checksum..."
                actionBtn.visibility = View.GONE
            }
            UpdateManager.State.VERIFICATION_SUCCESSFUL -> {
                statusTv.text = "$header\nPackage verified."
                showPrimaryUpdateAction(actionBtn, "INSTALL UPDATE") { manager.installUpdate(activity) }
            }
            UpdateManager.State.VERIFICATION_FAILED -> {
                statusTv.text = "$header\nVerification failed."
                showPrimaryUpdateAction(actionBtn, "RETRY DOWNLOAD") { manager.startDownload(activity) }
            }
            UpdateManager.State.PERMISSION_REQUIRED -> {
                statusTv.text = "$header\nAllow installing unknown apps to continue."
                showPrimaryUpdateAction(actionBtn, "OPEN SETTINGS") { manager.openInstallPermissionSettings(activity) }
            }
            UpdateManager.State.DOWNLOAD_FAILED -> {
                statusTv.text = "$header\nDownload failed. Check connection."
                showPrimaryUpdateAction(actionBtn, "RETRY DOWNLOAD") { manager.startDownload(activity) }
            }
            UpdateManager.State.NETWORK_UNAVAILABLE -> {
                statusTv.text = "$header\nGitHub unreachable or rate-limited."
                showPrimaryUpdateAction(actionBtn, "CHECK FOR UPDATES") { manager.checkForUpdates(activity, true) }
            }
            UpdateManager.State.RELEASE_UNAVAILABLE -> {
                statusTv.text = "$header\nNo releases found for $channelLabel channel."
                showPrimaryUpdateAction(actionBtn, "CHECK FOR UPDATES") { manager.checkForUpdates(activity, true) }
            }
        }
    }

    private fun showPrimaryUpdateAction(btn: Button, label: String, onClick: () -> Unit) {
        btn.visibility = View.VISIBLE
        UiStyle.applySolidButtonStyle(activity, btn, label, Color.WHITE, Color.BLACK, true)
        btn.setOnClickListener { onClick() }
    }

    fun refreshUpdateProgress(downloaded: Long, total: Long) {
        val tv = updateStatusText ?: return
        val manager = UpdateManager.getInstance(activity)
        val downloadedMb = downloaded / (1024 * 1024)
        val totalMb = total / (1024 * 1024)
        val percent = if (total > 0) ((downloaded * 100) / total).toInt() else 0
        tv.text = "Downloading v${manager.latestVersionName} · $percent%\n$downloadedMb MB / $totalMb MB"
    }

    private fun updateChannelSelectionUI() {
        val stable = btnChannelStable ?: return
        val beta = btnChannelBeta ?: return
        val isBeta = UpdateManager.CHANNEL_BETA == UpdateManager.getInstance(activity).updateChannel
        UiStyle.styleToggleButton(activity, stable, !isBeta)
        UiStyle.styleToggleButton(activity, beta, isBeta)
        updateChannelSubtitle?.text = if (isBeta) "Preview builds" else "Stable releases"
    }

    private fun buildGroupLabel(text: String, topMarginDp: Int): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 10f
            letterSpacing = 0.12f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, topMarginDp), 0, UiStyle.dp(activity, 8))
        }
    }

    private fun buildGeneralSection(): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_CARD,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
            setPadding(UiStyle.dp(activity, 16), UiStyle.dp(activity, 10), UiStyle.dp(activity, 16), UiStyle.dp(activity, 10))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }

        val prefs = activity.getSharedPreferences("fishbowl", Context.MODE_PRIVATE)
        val appLaunchDefault = prefs.getBoolean("auto_start_app", prefs.getBoolean("auto_start", false))
        card.addView(buildSwitchRow("Start on App Launch", "Start Jellyfin when Fishbowl opens", appLaunchDefault) { checked ->
            prefs.edit().putBoolean("auto_start_app", checked).putBoolean("auto_start", checked).apply()
            if (checked) onAutoStartEnabled.run()
        })
        card.addView(UiStyle.createHairlineDivider(activity))

        val qsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 8))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "Quick Settings Tile"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = "Toggle server from notification shade"
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 10) })

            val btnAddTile = createSecondaryButton("ADD", UiStyle.COLOR_PRIMARY_TEXT).apply {
                setOnClickListener {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        FishbowlQuickSettingsTileService.requestAddTile(
                            activity,
                            { Toast.makeText(activity, "Quick Settings tile added", Toast.LENGTH_SHORT).show() },
                            { Toast.makeText(activity, "Tile cancelled or already added.", Toast.LENGTH_SHORT).show() }
                        )
                    } else {
                        Toast.makeText(
                            activity,
                            "Swipe down twice, tap Edit, and drag Fishbowl into active tiles.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            addView(btnAddTile, LinearLayout.LayoutParams(UiStyle.dp(activity, 60), UiStyle.dp(activity, 32)))
        }
        card.addView(qsRow)
        return card
    }

    private fun buildPermissionsSection(): View {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        btnGrantAllPermissions = UiStyle.createActionButton(activity, "GRANT STORAGE ACCESS", Color.WHITE, Color.BLACK).apply {
            setOnClickListener { AppPermissionManager.grantNextUngrantedPermission(activity) }
        }
        content.addView(btnGrantAllPermissions, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 38)).apply {
            bottomMargin = UiStyle.dp(activity, 8)
        })

        permStorageStatus = TextView(activity)
        content.addView(buildPermRow("All Files Access", "Media library read/write", permStorageStatus!!) {
            if (AppPermissionManager.isStorageGranted(activity)) {
                Toast.makeText(activity, "Storage access already granted.", Toast.LENGTH_SHORT).show()
            } else {
                AppPermissionManager.requestStorage(activity)
            }
        })
        content.addView(UiStyle.createHairlineDivider(activity))

        permBatteryStatus = TextView(activity)
        content.addView(buildPermRow("Battery Exemption", "Keep server alive with screen off", permBatteryStatus!!) {
            if (AppPermissionManager.isBatteryOptimizationExempted(activity)) {
                Toast.makeText(activity, "Battery exemption already active.", Toast.LENGTH_SHORT).show()
            } else {
                AppPermissionManager.requestBatteryOptimizationExemption(activity)
            }
        })
        content.addView(UiStyle.createHairlineDivider(activity))

        permNotifStatus = TextView(activity)
        content.addView(buildPermRow("Notifications", "Foreground service status", permNotifStatus!!) {
            if (AppPermissionManager.isNotificationGranted(activity)) {
                Toast.makeText(activity, "Notifications already enabled.", Toast.LENGTH_SHORT).show()
            } else {
                AppPermissionManager.requestNotification(activity)
            }
        })
        content.addView(UiStyle.createHairlineDivider(activity))

        val oemStatus = TextView(activity).apply {
            text = "Open"
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        }
        content.addView(buildPermRow("OEM Autostart", "Device power manager settings", oemStatus) {
            AppPermissionManager.openOemBackgroundSettings(activity)
        })

        content.addView(UiStyle.createHairlineDivider(activity))
        content.addView(UiStyle.createNavRow(
            activity,
            "Media Storage & Drives",
            "Select folders, run scans, and check displays",
            View.OnClickListener { StorageScreen.openStorageHub(activity) }
        ).apply {
            setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 2))
        })

        refreshPermissions(AppPermissionManager.getStatus(activity))

        return UiStyle.buildCollapsibleCard(
            activity,
            "Permissions & Survival",
            "",
            content,
            false,
            Runnable { refreshPermissions(AppPermissionManager.getStatus(activity)) }
        )
    }

    private fun buildConnectionAddressesSection(): View {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var currentCfg = com.fishbowl.app.core.ConnectionAddressManager.load(activity)
        var selectedMode = currentCfg.mode

        val statusTv = TextView(activity).apply {
            text = "Mode: ${selectedMode.label}" +
                if (currentCfg.customUrl.isNotEmpty()) "\nCustom: ${currentCfg.customUrl}" else ""
            textSize = 11f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, 0, 0, UiStyle.dp(activity, 8))
        }
        content.addView(statusTv)

        val modeRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnAuto = createSecondaryButton("AUTO", UiStyle.COLOR_PRIMARY_TEXT)
        val btnCustom = createSecondaryButton("CUSTOM", UiStyle.COLOR_PRIMARY_TEXT)
        val btnBoth = createSecondaryButton("BOTH", UiStyle.COLOR_PRIMARY_TEXT)

        val urlInput = EditText(activity).apply {
            hint = "https://jellyfin.example.com or http://192.168.1.10:8096"
            setText(currentCfg.customUrl)
            textSize = 12f
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(UiStyle.COLOR_MUTED_TEXT)
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.borderColor(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8)
            )
            setPadding(UiStyle.dp(activity, 10), UiStyle.dp(activity, 8), UiStyle.dp(activity, 10), UiStyle.dp(activity, 8))
        }

        fun paintModes() {
            UiStyle.styleToggleButton(activity, btnAuto, selectedMode == com.fishbowl.app.core.ConnectionAddressManager.Mode.AUTOMATIC)
            UiStyle.styleToggleButton(activity, btnCustom, selectedMode == com.fishbowl.app.core.ConnectionAddressManager.Mode.CUSTOM)
            UiStyle.styleToggleButton(activity, btnBoth, selectedMode == com.fishbowl.app.core.ConnectionAddressManager.Mode.AUTO_AND_CUSTOM)
            urlInput.visibility = if (selectedMode == com.fishbowl.app.core.ConnectionAddressManager.Mode.AUTOMATIC) View.GONE else View.VISIBLE
        }

        btnAuto.setOnClickListener { selectedMode = com.fishbowl.app.core.ConnectionAddressManager.Mode.AUTOMATIC; paintModes() }
        btnCustom.setOnClickListener { selectedMode = com.fishbowl.app.core.ConnectionAddressManager.Mode.CUSTOM; paintModes() }
        btnBoth.setOnClickListener { selectedMode = com.fishbowl.app.core.ConnectionAddressManager.Mode.AUTO_AND_CUSTOM; paintModes() }
        modeRow.addView(btnAuto, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 34), 1.0f).apply { rightMargin = UiStyle.dp(activity, 6) })
        modeRow.addView(btnCustom, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 34), 1.0f).apply { rightMargin = UiStyle.dp(activity, 6) })
        modeRow.addView(btnBoth, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 34), 1.0f))
        content.addView(modeRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiStyle.dp(activity, 8) })
        content.addView(urlInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiStyle.dp(activity, 8) })
        paintModes()

        val actRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnSave = UiStyle.createActionButton(activity, "SAVE & VERIFY", Color.WHITE, Color.BLACK).apply {
            setOnClickListener {
                val res = com.fishbowl.app.core.ConnectionAddressManager.save(activity, selectedMode, urlInput.text?.toString().orEmpty())
                if (!res.valid) {
                    statusTv.text = "Invalid: ${res.error}"
                    return@setOnClickListener
                }
                currentCfg = com.fishbowl.app.core.ConnectionAddressManager.load(activity)
                onAccountsUpdated.run()
                if (selectedMode == com.fishbowl.app.core.ConnectionAddressManager.Mode.AUTOMATIC || res.normalizedUrl.isEmpty()) {
                    statusTv.text = "Saved mode: ${selectedMode.label}"
                } else {
                    statusTv.text = "Saved ${res.normalizedUrl}. Checking reachability..."
                    bgExecutor.execute {
                        val expectedId = com.fishbowl.app.core.ServerReachabilityVerifier.fetchLocalServerId()
                        val probe = com.fishbowl.app.core.ServerReachabilityVerifier.verify(res.normalizedUrl, expectedId)
                        activity.runOnUiThread {
                            val ms = if (probe.latencyMs >= 0) " (${probe.latencyMs}ms)" else ""
                            statusTv.text = "${selectedMode.label}: ${probe.status.label}$ms" +
                                if (probe.detail.isNotEmpty()) "\n${probe.detail}" else ""
                        }
                    }
                }
            }
        }
        val btnQr = createSecondaryButton("SHOW QR", UiStyle.COLOR_PRIMARY_TEXT).apply {
            setOnClickListener {
                val raw = urlInput.text?.toString().orEmpty().trim()
                val target = if (raw.isNotEmpty() && selectedMode != com.fishbowl.app.core.ConnectionAddressManager.Mode.AUTOMATIC) {
                    val check = com.fishbowl.app.core.ConnectionAddressManager.validateAndNormalizeCustomUrl(raw)
                    if (!check.valid) {
                        Toast.makeText(activity, check.error, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    check.normalizedUrl
                } else {
                    val lan = com.fishbowl.app.NetworkUtils.getActiveLanEndpoint()
                    if (lan != null) "http://${lan.ip}:8096" else "http://${com.fishbowl.app.NetworkUtils.getDefaultIp()}:8096"
                }
                val bmp = com.fishbowl.app.core.QrCodeEncoder.toBitmap(target, UiStyle.dp(activity, 220)) ?: return@setOnClickListener
                val box = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setBackgroundColor(UiStyle.COLOR_CARD)
                    setPadding(UiStyle.dp(activity, 20), UiStyle.dp(activity, 18), UiStyle.dp(activity, 20), UiStyle.dp(activity, 14))
                    addView(android.widget.ImageView(activity).apply {
                        setImageBitmap(bmp)
                        setBackgroundColor(Color.WHITE)
                        setPadding(UiStyle.dp(activity, 6), UiStyle.dp(activity, 6), UiStyle.dp(activity, 6), UiStyle.dp(activity, 6))
                    }, LinearLayout.LayoutParams(UiStyle.dp(activity, 220), UiStyle.dp(activity, 220)))
                    addView(TextView(activity).apply {
                        text = target
                        textSize = 12f
                        typeface = Typeface.MONOSPACE
                        setTextColor(Color.WHITE)
                        gravity = Gravity.CENTER
                        setPadding(0, UiStyle.dp(activity, 10), 0, 0)
                    })
                }
                android.app.AlertDialog.Builder(activity)
                    .setTitle("Server QR")
                    .setView(box)
                    .setPositiveButton("CLOSE", null)
                    .show()
            }
        }
        actRow.addView(btnSave, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.3f).apply { rightMargin = UiStyle.dp(activity, 6) })
        actRow.addView(btnQr, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 0.7f))
        content.addView(actRow, LinearLayout.LayoutParams(-1, -2))

        return UiStyle.buildCollapsibleCard(
            activity,
            "Connection Addresses",
            selectedMode.label,
            content,
            false
        )
    }

    private fun buildPermRow(title: String, desc: String, statusTv: TextView, onClick: View.OnClickListener): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 9), 0, UiStyle.dp(activity, 9))
            isClickable = true
            isFocusable = true
            background = UiStyle.rowRippleDrawable(activity)
            setOnClickListener(onClick)

            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = title
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = desc
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 1), 0, 0)
                })
            }
            addView(col, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 10) })

            statusTv.textSize = 11.5f
            statusTv.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            addView(statusTv, LinearLayout.LayoutParams(-2, -2))
        }
    }

    private fun updatePermText(statusTv: TextView?, granted: Boolean, okLabel: String, okColor: Int, missingColor: Int) {
        statusTv ?: return
        statusTv.text = if (granted) okLabel else "Required"
        statusTv.setTextColor(if (granted) okColor else missingColor)
    }

    private fun buildSecuritySection(): View {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        val hdr = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 6))
            addView(TextView(activity).apply {
                text = "ACCOUNTS"
                textSize = 10f
                letterSpacing = 0.1f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            addView(TextView(activity).apply {
                text = "REFRESH"
                textSize = 10f
                letterSpacing = 0.08f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                setPadding(UiStyle.dp(activity, 8), UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))
                setOnClickListener { refreshSecurityUsersUI() }
            })
        }
        content.addView(hdr)

        securityUsersContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(securityUsersContainer)
        refreshSecurityUsersUI()

        content.addView(UiStyle.createHairlineDivider(activity).apply {
            layoutParams = LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 1)).apply {
                topMargin = UiStyle.dp(activity, 8)
                bottomMargin = UiStyle.dp(activity, 2)
            }
        })
        content.addView(buildSwitchRow(
            "Remote Access (WAN)",
            "Off by default. LAN stays reachable on Wi-Fi.",
            JellyfinBootstrapper.isRemoteAccessEnabled()
        ) { checked ->
            val ok = JellyfinBootstrapper.setRemoteAccessEnabled(checked)
            if (ok) {
                val msg = if (controller?.isRunning == true) {
                    "Saved. Restart Jellyfin to apply remote access change."
                } else {
                    if (checked) "Remote access enabled for next start." else "Remote access disabled (LAN only)."
                }
                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(activity, "Could not update network.xml.", Toast.LENGTH_SHORT).show()
            }
        })

        return UiStyle.buildCollapsibleCard(
            activity,
            "Accounts & Passwords",
            "",
            content,
            false,
            Runnable { refreshSecurityUsersUI() }
        )
    }

    private fun refreshSecurityUsersUI() {
        bgExecutor.execute {
            val users = FishbowlSecurityManager.getRegisteredUsers(activity)
            activity.runOnUiThread {
                val target = securityUsersContainer ?: return@runOnUiThread
                target.removeAllViews()
                if (users.isEmpty()) {
                    target.addView(TextView(activity).apply {
                        text = "No Jellyfin users yet. Complete setup in the Jellyfin web client."
                        textSize = 11.5f
                        setTextColor(UiStyle.COLOR_MUTED_TEXT)
                        setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))
                    })
                    return@runOnUiThread
                }
                users.forEachIndexed { idx, u ->
                    if (idx > 0) target.addView(UiStyle.createHairlineDivider(activity))
                    val uRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10))
                    }

                    val topRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(TextView(activity).apply {
                            text = u.username
                            textSize = 13f
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                        }, LinearLayout.LayoutParams(0, -2, 1.0f))

                        val meta = buildString {
                            if (u.isAdmin) append("Admin · ")
                            append(if (u.hasPassword) "Password set" else "No password")
                        }
                        addView(TextView(activity).apply {
                            text = meta
                            textSize = 11f
                            setTextColor(if (u.hasPassword) UiStyle.COLOR_PRIMARY_TEXT else UiStyle.COLOR_WARNING)
                        })
                    }
                    uRow.addView(topRow)

                    val btnRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)).apply { topMargin = UiStyle.dp(activity, 8) }
                        addView(createSecondaryButton("SET PASSWORD", UiStyle.COLOR_PRIMARY_TEXT).apply {
                            setOnClickListener { showSetPasswordDialog(u.username) }
                        }, LinearLayout.LayoutParams(0, -1, 1.0f))
                        addView(View(activity), LinearLayout.LayoutParams(UiStyle.dp(activity, 8), 1))
                        addView(createSecondaryButton("RESET BLANK", UiStyle.COLOR_DANGER).apply {
                            UiStyle.styleDestructiveButton(activity, this, "RESET BLANK")
                            textSize = 10f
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
            text = "Saved directly into jellyfin.db using PBKDF2-SHA512. Stop Jellyfin first."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, 0, 0, UiStyle.dp(activity, 10))
        })
        val input = EditText(activity).apply {
            isSingleLine = true
            hint = "New password"
            setHintTextColor(UiStyle.COLOR_MUTED_TEXT)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 8)
            )
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
            textSize = 13f
            typeface = Typeface.MONOSPACE
        }
        content.addView(input)

        UiStyle.showOledDialog(activity, "Set Password", "User: $username", content, "SAVE", 0xFF27272A.toInt(), Runnable {
            val newPass = input.text?.toString()?.trim().orEmpty()
            if (newPass.isEmpty()) {
                Toast.makeText(activity, "Password cannot be empty. Use Reset Blank instead.", Toast.LENGTH_LONG).show()
                return@Runnable
            }
            if (controller?.isProcessActive == true) {
                Toast.makeText(activity, "Stop Jellyfin before editing passwords.", Toast.LENGTH_LONG).show()
                return@Runnable
            }
            bgExecutor.execute {
                val ok = FishbowlSecurityManager.setPassword(activity, username, newPass)
                activity.runOnUiThread {
                    if (ok) {
                        Toast.makeText(activity, "Password updated for $username.", Toast.LENGTH_LONG).show()
                        refreshSecurityUsersUI()
                        onAccountsUpdated.run()
                    } else {
                        Toast.makeText(activity, "Failed to update password.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, "CANCEL", null)
    }

    private fun showResetPasswordConfirmation(username: String) {
        val tv = TextView(activity).apply {
            text = "Clear the password for '$username' in jellyfin.db? You will be able to sign in with a blank password."
            textSize = 12f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }
        UiStyle.showOledDialog(activity, "Reset Password?", "User: $username", tv, "RESET", UiStyle.COLOR_DANGER, Runnable {
            if (controller?.isProcessActive == true) {
                Toast.makeText(activity, "Stop Jellyfin before resetting passwords.", Toast.LENGTH_LONG).show()
                return@Runnable
            }
            bgExecutor.execute {
                val ok = FishbowlSecurityManager.resetPasswordToBlank(activity, username)
                activity.runOnUiThread {
                    if (ok) {
                        Toast.makeText(activity, "Password cleared for $username.", Toast.LENGTH_LONG).show()
                        refreshSecurityUsersUI()
                        onAccountsUpdated.run()
                    } else {
                        Toast.makeText(activity, "Failed to reset password.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, "CANCEL", null)
    }

    private var hwAccelStatusTv: TextView? = null
    private var shiftAutoBtn: Button? = null
    private var shiftHwBtn: Button? = null
    private var shiftSwBtn: Button? = null
    private var ffmpegVersionTv: TextView? = null
    private var shiftVerifyBusy = false

    private fun buildStreamingSection(): View {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        resourceMonitorSummaryTv = TextView(activity).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, 0, 0, UiStyle.dp(activity, 8))
        }
        content.addView(resourceMonitorSummaryTv)

        content.addView(UiStyle.createHairlineDivider(activity))

        // Experimental MediaCodec opt-in card (default OFF; auto-falls back to SW on runtime error)
        val mcBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 8)
            )
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiStyle.dp(activity, 8)
                bottomMargin = UiStyle.dp(activity, 8)
            }
        }
        mcBox.addView(TextView(activity).apply {
            text = "Transcoding Mode (Auto + Manual)"
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        })
        hwAccelStatusTv = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 3), 0, UiStyle.dp(activity, 8))
        }
        mcBox.addView(hwAccelStatusTv)
        val seg = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_CARD,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 8)
            )
            setPadding(UiStyle.dp(activity, 3), UiStyle.dp(activity, 3), UiStyle.dp(activity, 3), UiStyle.dp(activity, 3))
        }
        shiftAutoBtn = Button(activity).apply {
            text = "AUTO"
            setOnClickListener { onShiftModeSelected(com.fishbowl.app.JellyfinEncodingConfig.SHIFT_AUTO) }
        }
        shiftHwBtn = Button(activity).apply {
            text = "HW"
            setOnClickListener { onShiftModeSelected(com.fishbowl.app.JellyfinEncodingConfig.SHIFT_HW) }
        }
        shiftSwBtn = Button(activity).apply {
            text = "SW"
            setOnClickListener { onShiftModeSelected(com.fishbowl.app.JellyfinEncodingConfig.SHIFT_SW) }
        }
        seg.addView(shiftAutoBtn, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 30), 1f))
        seg.addView(shiftHwBtn, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 30), 1f))
        seg.addView(shiftSwBtn, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 30), 1f))
        mcBox.addView(seg)
        content.addView(mcBox)

        val specs = listOf(
            "Video Codecs" to "H.264, HEVC, AV1, VP9",
            "Audio Codecs" to "AAC, AC3, E-AC3, Opus, FLAC, MP3",
            "Subtitles" to "SRT, VTT, ASS/SSA (libass)"
        )
        specs.forEach { (k, v) ->
            content.addView(UiStyle.createSpecRow(activity, k, v))
            content.addView(UiStyle.createHairlineDivider(activity))
        }
        val ffmpegRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 7), 0, UiStyle.dp(activity, 7))
            addView(TextView(activity).apply {
                text = "FFmpeg Binary"
                textSize = 12f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 0.45f))
            ffmpegVersionTv = TextView(activity).apply {
                text = "Detecting..."
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                gravity = Gravity.END
            }
            addView(ffmpegVersionTv, LinearLayout.LayoutParams(0, -2, 0.55f))
        }
        content.addView(ffmpegRow)
        refreshResourceSummary()
        return UiStyle.buildCollapsibleCard(
            activity,
            "Playback & Codecs",
            "",
            content,
            false,
            Runnable { refreshResourceSummary() }
        )
    }

    private fun styleShiftPill(btn: Button?, selected: Boolean, enabled: Boolean) {
        btn ?: return
        btn.isEnabled = enabled
        btn.isAllCaps = true
        btn.textSize = 10f
        btn.minHeight = 0
        btn.minimumHeight = 0
        btn.stateListAnimator = null
        btn.alpha = if (enabled) 1f else 0.45f
        if (selected) {
            btn.setTextColor(android.graphics.Color.BLACK)
            btn.background = UiStyle.roundedDrawable(android.graphics.Color.WHITE, UiStyle.dp(activity, 6))
        } else {
            btn.setTextColor(UiStyle.COLOR_MUTED_TEXT)
            btn.background = null
        }
    }

    private fun onShiftModeSelected(targetMode: String) {
        if (shiftVerifyBusy) return
        val appCtx = activity.applicationContext
        if (targetMode == com.fishbowl.app.JellyfinEncodingConfig.SHIFT_SW) {
            com.fishbowl.app.JellyfinEncodingConfig.setManualSoftwareMode(appCtx)
            refreshResourceSummary()
            if (controller?.isRunning == true) {
                bgExecutor.execute {
                    val liveOk = com.fishbowl.app.JellyfinEncodingConfig.syncLiveModeIfRunning(
                        appCtx, com.fishbowl.app.JellyfinEncodingConfig.HW_ACCEL_NONE, false, false, false
                    )
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        refreshResourceSummary()
                        val msg = if (liveOk) "Switched to manual SW mode (live)." else "Switched to manual SW mode (restart to apply)."
                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                Toast.makeText(activity, "Switched to manual SW mode.", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val wasEnvReady = com.fishbowl.app.JellyfinEncodingConfig.isOptInMediaCodecActive(appCtx)
        if (com.fishbowl.app.JellyfinEncodingConfig.isVerifiedForCurrentFfmpeg(appCtx)) {
            com.fishbowl.app.JellyfinEncodingConfig.setShiftModeWithVerified(appCtx, targetMode, null)
            refreshResourceSummary()
            if (wasEnvReady && controller?.isRunning == true) {
                bgExecutor.execute {
                    val enc = com.fishbowl.app.JellyfinEncodingConfig.loadEncodingConfig(appCtx)
                    val liveOk = com.fishbowl.app.JellyfinEncodingConfig.syncLiveModeIfRunning(
                        appCtx, enc.hardwareAccelerationType, enc.enableHardwareEncoding, enc.allowHevcEncoding, enc.allowAv1Encoding
                    )
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        refreshResourceSummary()
                        val hint = if (liveOk) " (live)" else " Restart server to activate HW."
                        Toast.makeText(activity, "Mode set to ${targetMode.uppercase(java.util.Locale.ROOT)}.$hint", Toast.LENGTH_LONG).show()
                    }
                }
            } else {
                val restartHint = if (!wasEnvReady && controller?.isRunning == true) " Restart server to activate HW." else ""
                Toast.makeText(activity, "Mode set to ${targetMode.uppercase(java.util.Locale.ROOT)}.$restartHint", Toast.LENGTH_LONG).show()
            }
            return
        }
        shiftVerifyBusy = true
        hwAccelStatusTv?.text = "Verifying 720p H.264 / HEVC hardware support…"
        styleShiftPill(shiftAutoBtn, false, false)
        styleShiftPill(shiftHwBtn, false, false)
        styleShiftPill(shiftSwBtn, false, false)
        bgExecutor.execute {
            val res = com.fishbowl.app.core.HardwareAccelerationPolicy.runMediaCodecSelfCheck(appCtx)
            val ok = res.hasAnyVerified() &&
                com.fishbowl.app.JellyfinEncodingConfig.setShiftModeWithVerified(appCtx, targetMode, res)
            activity.runOnUiThread {
                shiftVerifyBusy = false
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                refreshResourceSummary()
                if (ok) {
                    val restartHint = if (!wasEnvReady && controller?.isRunning == true) " Restart server to activate HW." else ""
                    Toast.makeText(activity, "${targetMode.uppercase(java.util.Locale.ROOT)} enabled (${res.summary}).$restartHint", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, "Kept SW mode: ${res.summary}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun refreshResourceSummary() {
        val appCtx = activity.applicationContext
        val monitor = ResourceMonitor(activity)
        val snap = monitor.captureSnapshot()
        val thermalLabel = monitor.getThermalLabel(snap.thermalStatus)
        val benchLine = controller?.lastStartupTimingSummary?.takeIf { it.isNotEmpty() }?.let { "\n$it" }.orEmpty()
        resourceMonitorSummaryTv?.text = "RAM: ${snap.availRamMb} MB free / ${snap.totalRamMb} MB · Thermal: $thermalLabel$benchLine"

        val shiftMode = com.fishbowl.app.JellyfinEncodingConfig.getShiftMode(appCtx)
        val backendOk = com.fishbowl.app.core.NativeRuntimeCandidate.hasMediaCodecBackend(
            com.fishbowl.app.core.AppPaths.prefixDir
        )
        val encNow = com.fishbowl.app.JellyfinEncodingConfig.loadEncodingConfig(appCtx)
        val runningHw = com.fishbowl.app.JellyfinEncodingConfig.HW_ACCEL_MEDIACODEC.equals(
            encNow.hardwareAccelerationType, ignoreCase = true
        ) && com.fishbowl.app.JellyfinEncodingConfig.isOptInMediaCodecActive(appCtx)
        val lastNote = com.fishbowl.app.JellyfinEncodingConfig.getLastShiftNote(appCtx)
        val lastFallback = com.fishbowl.app.JellyfinEncodingConfig.getLastHwFallbackReason(appCtx)
        val applyLabel = com.fishbowl.app.JellyfinEncodingConfig.formatFallbackApplyLabel(
            com.fishbowl.app.JellyfinEncodingConfig.getRuntimeApplyState(appCtx)
        )
        val pendingSwRestart = com.fishbowl.app.JellyfinEncodingConfig.isPendingSoftwareRestart(appCtx)
        hwAccelStatusTv?.text = buildString {
            when {
                !backendOk -> append("Backend not installed · Software only")
                shiftMode == com.fishbowl.app.JellyfinEncodingConfig.SHIFT_AUTO -> {
                    append("AUTO · currently ").append(if (runningHw) "HW (h264/hevc)" else "SW")
                    append(" · prefers HW for lower CPU/RAM & heat")
                }
                shiftMode == com.fishbowl.app.JellyfinEncodingConfig.SHIFT_HW -> {
                    if (runningHw) {
                        append("Manual HW · ").append(com.fishbowl.app.JellyfinEncodingConfig.getVerifiedMediaCodecSummary(appCtx))
                        append(" (auto-protects on codec error)")
                    } else {
                        append("HW requested · running SW (restart or tap HW to re-verify)")
                    }
                }
                else -> append("Manual SW · VP9/AV1/HDR always stay on software")
            }
            if (lastNote.isNotEmpty() && (shiftMode == com.fishbowl.app.JellyfinEncodingConfig.SHIFT_AUTO || lastFallback.isNotEmpty())) {
                append("\n").append(lastNote)
            }
            if (lastFallback.isNotEmpty()) {
                append("\nLast auto-fallback: ").append(lastFallback)
                if (applyLabel.isNotEmpty()) append(" [").append(applyLabel).append("]")
            } else if (pendingSwRestart && applyLabel.isNotEmpty()) {
                append("\nRuntime apply: ").append(applyLabel)
            }
        }
        styleShiftPill(shiftAutoBtn, shiftMode == com.fishbowl.app.JellyfinEncodingConfig.SHIFT_AUTO, backendOk)
        styleShiftPill(shiftHwBtn, shiftMode == com.fishbowl.app.JellyfinEncodingConfig.SHIFT_HW, backendOk)
        styleShiftPill(shiftSwBtn, shiftMode == com.fishbowl.app.JellyfinEncodingConfig.SHIFT_SW, true)
        bgExecutor.execute {
            val ffVer = runCatching {
                com.fishbowl.app.core.InstalledRuntimeInfo.detectFfmpegVersion(
                    com.fishbowl.app.core.AppPaths.prefixDir
                )
            }.getOrDefault("Unknown")
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    ffmpegVersionTv?.text = ffVer
                }
            }
        }
    }

    private fun buildUpdatesSection(): View {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val manager = UpdateManager.getInstance(activity)

        val channelRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 10))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "Channel"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                updateChannelSubtitle = TextView(activity).apply {
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                }
                addView(updateChannelSubtitle)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            val seg = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiStyle.borderedRoundedDrawable(
                    UiStyle.COLOR_SURFACE_ELEVATED,
                    UiStyle.borderColor(),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 8)
                )
                setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, 2), UiStyle.dp(activity, 2), UiStyle.dp(activity, 2))
            }

            btnChannelStable = createSegmentButton("STABLE") {
                if (UpdateManager.CHANNEL_STABLE != manager.updateChannel) {
                    manager.setUpdateChannel(UpdateManager.CHANNEL_STABLE)
                    updateChannelSelectionUI()
                    manager.checkForUpdates(activity, true)
                }
            }
            seg.addView(btnChannelStable, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)))

            btnChannelBeta = createSegmentButton("BETA") {
                if (UpdateManager.CHANNEL_BETA != manager.updateChannel) {
                    manager.setUpdateChannel(UpdateManager.CHANNEL_BETA)
                    updateChannelSelectionUI()
                    manager.checkForUpdates(activity, true)
                }
            }
            seg.addView(btnChannelBeta, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)))
            addView(seg)
        }
        content.addView(channelRow)
        updateChannelSelectionUI()
        content.addView(UiStyle.createHairlineDivider(activity))

        updateStatusText = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.2f)
            setPadding(0, UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10))
        }
        content.addView(updateStatusText)

        updateActionBtn = UiStyle.createActionButton(activity, "CHECK FOR UPDATES", Color.WHITE, Color.BLACK)
        content.addView(updateActionBtn, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 38)))

        updateForceDownloadBtn = createSecondaryButton("FORCE RE-DOWNLOAD", UiStyle.COLOR_PRIMARY_TEXT).apply {
            visibility = View.GONE
        }
        content.addView(updateForceDownloadBtn, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)).apply {
            topMargin = UiStyle.dp(activity, 8)
        })

        content.addView(UiStyle.createHairlineDivider(activity).apply {
            layoutParams = LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 1)).apply {
                topMargin = UiStyle.dp(activity, 10)
                bottomMargin = UiStyle.dp(activity, 6)
            }
        })

        val matrix = manager.universalServiceVersionMatrix
        matrix.forEachIndexed { idx, svc ->
            if (idx > 0) content.addView(UiStyle.createHairlineDivider(activity))
            content.addView(buildEngineVersionRow(svc, manager))
        }

        return UiStyle.buildCollapsibleCard(
            activity,
            "Updates",
            "",
            content,
            false
        )
    }

    private fun createSegmentButton(label: String, onClick: () -> Unit): Button {
        return Button(activity).apply {
            text = label
            textSize = 9.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(UiStyle.dp(activity, 12), 0, UiStyle.dp(activity, 12), 0)
            gravity = Gravity.CENTER
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            stateListAnimator = null
            background = null
            setOnClickListener { onClick() }
        }
    }


    private fun buildEngineVersionRow(svc: UpdateManager.ServiceVersionInfo, manager: UpdateManager): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 7), 0, UiStyle.dp(activity, 7))

            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = svc.displayName
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = "v${svc.installedVersion} · ${svc.notes}"
                    textSize = 10.5f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                })
            }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 8) })

            addView(TextView(activity).apply {
                text = "v12.4 OK"
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            }, LinearLayout.LayoutParams(-2, -2))

            if ("jellyfin".equals(svc.serviceId, ignoreCase = true)) {
                isClickable = true
                isFocusable = true
                background = UiStyle.rowRippleDrawable(activity)
                setOnClickListener {
                    val report = manager.checkJellyfin124Compatibility(activity)
                    val tv = TextView(activity).apply {
                        text = report.summary
                        textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                        setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
                    }
                    UiStyle.showOledDialog(activity, "Jellyfin v12.4 Compatibility", "Runtime Verification", tv, "CLOSE", 0xFF27272A.toInt(), null, null, null)
                }
            }
        }
    }

    private fun buildMovieImporterSection(): View {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        val btnOpenImporter = UiStyle.createActionButton(activity, "OPEN IMPORTER", Color.WHITE, Color.BLACK).apply {
            UiStyle.applySolidButtonStyle(activity, this, "OPEN IMPORTER", Color.WHITE, Color.BLACK, true)
            setOnClickListener { activity.startActivity(Intent(activity, MovieImportActivity::class.java)) }
        }
        content.addView(btnOpenImporter, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 40)).apply { bottomMargin = UiStyle.dp(activity, 10) })

        val dm = DownloadDetectionManager.getInstance(activity)
        content.addView(buildSwitchRow("Detect New Downloads", "Alert when downloads finish", dm.isDetectionEnabled) { checked ->
            dm.setDetectionEnabled(checked)
        })
        content.addView(UiStyle.createHairlineDivider(activity))

        content.addView(buildSwitchRow("Keep Screen Awake", "Prevent sleep while importing", dm.isKeepScreenOnEnabled) { checked ->
            dm.setKeepScreenOnEnabled(checked)
        })
        content.addView(UiStyle.createHairlineDivider(activity))

        val tmdbRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 4))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "TMDB API Key"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = "Optional metadata lookup"
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                })
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            val btnKey = createSecondaryButton("EDIT", UiStyle.COLOR_PRIMARY_TEXT).apply {
                setOnClickListener { showTmdbKeyDialog() }
            }
            addView(btnKey, LinearLayout.LayoutParams(UiStyle.dp(activity, 60), UiStyle.dp(activity, 32)))
        }
        content.addView(tmdbRow)

        return UiStyle.buildCollapsibleCard(
            activity,
            "Movie & TV Importer",
            "",
            content,
            false
        )
    }

    private fun buildSwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 8))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = title
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = subtitle
                    textSize = 11f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 1), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 10) })

            addView(Switch(activity).apply {
                isChecked = checked
                UiStyle.styleOledSwitch(this)
                setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
            })
        }
    }

    private fun showTmdbKeyDialog() {
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(TextView(activity).apply {
            text = "Optional TMDB v3 API key for posters and metadata during import."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, 0, 0, UiStyle.dp(activity, 10))
        })
        val input = EditText(activity).apply {
            setText(TmdbMetadataProvider.getApiKey(activity).orEmpty())
            isSingleLine = true
            hint = "TMDB v3 API Key"
            setHintTextColor(UiStyle.COLOR_MUTED_TEXT)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 8)
            )
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
            textSize = 13f
            typeface = Typeface.MONOSPACE
        }
        content.addView(input)

        UiStyle.showOledDialog(activity, "TMDB API Key", "Movie & TV Importer", content, "SAVE", 0xFF27272A.toInt(), Runnable {
            val key = input.text.toString().trim()
            TmdbMetadataProvider.setApiKey(activity, key)
            Toast.makeText(activity, if (key.isEmpty()) "TMDB API key cleared" else "TMDB API key saved", Toast.LENGTH_SHORT).show()
        }, "CANCEL", null)
    }

    private fun styleCard(card: View, bottomMarginDp: Int): View {
        card.background = UiStyle.borderedRoundedDrawable(
            UiStyle.COLOR_CARD,
            UiStyle.borderColor(),
            UiStyle.dp(activity, 1),
            UiStyle.dp(activity, 12)
        )
        val lp = (card.layoutParams as? LinearLayout.LayoutParams) ?: LinearLayout.LayoutParams(-1, -2)
        lp.bottomMargin = UiStyle.dp(activity, bottomMarginDp)
        card.layoutParams = lp
        return card
    }

    private fun createSecondaryButton(label: String, textColor: Int): Button {
        return Button(activity).apply {
            UiStyle.styleSecondaryButton(activity, this, label)
            setTextColor(textColor)
        }
    }
}
