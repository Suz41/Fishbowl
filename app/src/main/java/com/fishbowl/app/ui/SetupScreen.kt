package com.fishbowl.app.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.fishbowl.app.JellyfinBootstrapper
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.MediaStorageManager
import com.fishbowl.app.R
import com.fishbowl.app.backup.BackupDiscovery
import com.fishbowl.app.backup.BackupInspection
import com.fishbowl.app.permissions.AppPermissionManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modular Kotlin UI screen for the first-launch / runtime extraction Setup Overlay.
 * Displays extraction progress, stage checklist, permissions onboarding, and recent log preview.
 */
class SetupScreen(
    private val activity: Activity,
    private val controller: JellyfinController?,
    private val onRetrySetup: Runnable,
    private val onCleanReinstall: Runnable,
    private val onChromeVisibilityChanged: ChromeVisibilityCallback,
    private val onSetupDismissed: Runnable
) {
    fun interface ChromeVisibilityCallback {
        fun onChanged(setupActive: Boolean)
    }

    fun interface BackupRestoreSelectionCallback {
        fun onRestore(inspection: BackupInspection)
    }
    var rootView: View? = null
        private set
    private var containerLayout: LinearLayout? = null
    private var progressBar: ProgressBar? = null
    private var progressText: TextView? = null
    private var detailText: TextView? = null
    private var retryBtn: Button? = null
    private var reinstallBtn: Button? = null
    private var dismissBtn: Button? = null
    private var logSummaryText: TextView? = null

    private var setupPermStorageBadge: TextView? = null
    private var setupPermBatteryBadge: TextView? = null
    private var setupPermNotifBadge: TextView? = null
    private var setupBtnGrantAll: Button? = null
    private var recoveryCard: LinearLayout? = null

    var isManuallyOpened: Boolean = false

    fun buildOverlay(topInsetPx: Int, bottomInsetPx: Int): View {
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isSmoothScrollingEnabled = true
            isFillViewport = true
            setBackgroundColor(UiStyle.COLOR_BG)
            visibility = if (JellyfinBootstrapper.isInitialized(activity)) View.GONE else View.VISIBLE
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val topPad = if (topInsetPx > 0) topInsetPx + UiStyle.dp(activity, 28) else UiStyle.dp(activity, 48)
            val btmPad = if (bottomInsetPx > 0) bottomInsetPx + UiStyle.dp(activity, 24) else UiStyle.dp(activity, 32)
            setPadding(UiStyle.dp(activity, 24), topPad, UiStyle.dp(activity, 24), btmPad)
        }
        containerLayout = container

        container.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_fishbowl_logo)
            setColorFilter(Color.WHITE)
        }, LinearLayout.LayoutParams(UiStyle.dp(activity, 58), UiStyle.dp(activity, 58)).apply {
            bottomMargin = UiStyle.dp(activity, 14)
        })

        container.addView(TextView(activity).apply {
            text = "FishBowl System Setup"
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            gravity = Gravity.CENTER
        })

        detailText = TextView(activity).apply {
            text = "Preparing runtime environment..."
            textSize = 12.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            gravity = Gravity.CENTER
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 18))
        }
        container.addView(detailText)

        // Progress Card Container
        val progressCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 16), UiStyle.dp(activity, 14), UiStyle.dp(activity, 16), UiStyle.dp(activity, 14))
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = UiStyle.dp(activity, 12)
            }
        }

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = "INSTALLATION & RUNTIME SETUP"
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            progressText = TextView(activity).apply {
                text = "0%"
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_ACCENT)
            }
            addView(progressText)
        }
        progressCard.addView(topRow)

        progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
        }
        progressCard.addView(progressBar, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 8)).apply {
            topMargin = UiStyle.dp(activity, 10)
            bottomMargin = UiStyle.dp(activity, 14)
        })

        val stepLabels = arrayOf(
            "1. Streaming & verifying runtime package archive",
            "2. Extracting FishBowl & Jellyfin Core 12.4.0 ARM64 into staging",
            "3. Unpacking Microsoft .NET 10 & FFmpeg 7.1.4 transcoder",
            "4. Checking ELF shared libraries & POSIX permissions",
            "5. Committing staged runtime & verifying readiness"
        )
        stepLabels.forEachIndexed { idx, label ->
            progressCard.addView(TextView(activity).apply {
                text = "○  $label"
                textSize = 12f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))
                tag = "setup_step_${idx + 1}"
            })
        }
        container.addView(progressCard)

        // Optional Recovery Card (shown automatically on fresh install when backups exist or permission awaits)
        recoveryCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(UiStyle.dp(activity, 16), UiStyle.dp(activity, 14), UiStyle.dp(activity, 16), UiStyle.dp(activity, 14))
            background = UiStyle.borderedRoundedDrawable(
                0xFF0E1D21.toInt(),
                UiStyle.COLOR_TEAL,
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = UiStyle.dp(activity, 12)
            }
        }
        container.addView(recoveryCard)

        // Permissions Onboarding Card
        container.addView(buildPermissionsCard())

        // Live Log Preview Card
        val logCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 16), UiStyle.dp(activity, 12), UiStyle.dp(activity, 16), UiStyle.dp(activity, 12))
            background = UiStyle.borderedRoundedDrawable(
                0xFF08090C.toInt(),
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 10)
            )
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = UiStyle.dp(activity, 12)
            }
        }
        logCard.addView(TextView(activity).apply {
            text = "LIVE EXTRACTION LOG"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, 0, 0, UiStyle.dp(activity, 4))
        })
        logSummaryText = TextView(activity).apply {
            text = "Initializing unpacker engine..."
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFF10B981.toInt())
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
        }
        logCard.addView(logSummaryText)
        container.addView(logCard)

        val primaryAbi = Build.SUPPORTED_ABIS?.firstOrNull() ?: "arm64-v8a"
        container.addView(TextView(activity).apply {
            text = "Please keep FishBowl open while runtime extraction completes ($primaryAbi).\nThis setup process only runs once."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            gravity = Gravity.CENTER
            setPadding(UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 8), UiStyle.dp(activity, 14))
        })

        dismissBtn = UiStyle.createActionButton(activity, "CONTINUE TO FISHBOWL", UiStyle.COLOR_ACCENT, Color.WHITE).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            visibility = View.GONE
            setOnClickListener { hide(manualClose = true) }
        }
        container.addView(dismissBtn, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 40)).apply {
            bottomMargin = UiStyle.dp(activity, 8)
        })

        retryBtn = UiStyle.createActionButton(activity, "RETRY SETUP", UiStyle.COLOR_ACCENT, Color.WHITE).apply {
            visibility = View.GONE
            setOnClickListener {
                visibility = View.GONE
                onRetrySetup.run()
            }
        }
        container.addView(retryBtn, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 40)).apply {
            bottomMargin = UiStyle.dp(activity, 8)
        })

        reinstallBtn = UiStyle.createActionButton(activity, "CLEAN REINSTALL", 0xFF455A64.toInt(), Color.WHITE).apply {
            visibility = View.GONE
            setOnClickListener { onCleanReinstall.run() }
        }
        container.addView(reinstallBtn, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 40)).apply {
            bottomMargin = UiStyle.dp(activity, 8)
        })

        scroll.addView(container)
        rootView = scroll
        return scroll
    }

    fun updateInsets(topInsetPx: Int, bottomInsetPx: Int) {
        containerLayout?.setPadding(
            UiStyle.dp(activity, 24),
            topInsetPx + UiStyle.dp(activity, 28),
            UiStyle.dp(activity, 24),
            bottomInsetPx + UiStyle.dp(activity, 24)
        )
    }

    fun isVisible(): Boolean = rootView?.visibility == View.VISIBLE

    fun show(allowDismiss: Boolean) {
        isManuallyOpened = allowDismiss
        onChromeVisibilityChanged.onChanged(true)
        dismissBtn?.let { btn ->
            val showDismiss = allowDismiss || JellyfinBootstrapper.isInitialized(activity)
            btn.visibility = if (showDismiss) View.VISIBLE else View.GONE
            if (showDismiss) btn.post { btn.requestFocus() }
        }
        rootView?.apply {
            visibility = View.VISIBLE
            bringToFront()
        }
        renderState()
    }

    fun hide(manualClose: Boolean) {
        isManuallyOpened = false
        dismissBtn?.visibility = View.GONE
        rootView?.visibility = View.GONE
        onChromeVisibilityChanged.onChanged(false)
        if (manualClose) {
            onSetupDismissed.run()
        }
    }

    fun renderState() {
        val ctrl = controller ?: return
        val state = ctrl.state
        val initialized = JellyfinBootstrapper.isInitialized(activity)
        val isInitializing = state == JellyfinController.State.INITIALIZING
        val isStarting = state == JellyfinController.State.STARTING
        val isRunning = state == JellyfinController.State.RUNNING
        val isFailed = state == JellyfinController.State.FAILED || state == JellyfinController.State.CRASHED

        val showOverlay = (!initialized && (isInitializing || !isRunning)) || isManuallyOpened
        if (!showOverlay) {
            hide(manualClose = false)
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            return
        }

        rootView?.visibility = View.VISIBLE
        onChromeVisibilityChanged.onChanged(true)
        if (isInitializing || isStarting) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        rootView?.bringToFront()

        val pct = ctrl.bootstrapProgressPercent
        val msg = ctrl.bootstrapProgressMessage
        val lastErr = JellyfinBootstrapper.getLastError()
        val hasFailed = isFailed || (!lastErr.isNullOrEmpty() && !isInitializing && !isStarting)

        if (hasFailed) {
            val errSummary = if (!lastErr.isNullOrEmpty()) lastErr else "Installation failed or incomplete."
            detailText?.text = "$errSummary\nTap RETRY SETUP or CLEAN REINSTALL to unpack fresh binaries."
            detailText?.setTextColor(0xFFE57373.toInt())
            progressText?.text = "FAILED"
            progressText?.setTextColor(0xFFE57373.toInt())
            retryBtn?.apply {
                visibility = View.VISIBLE
                isEnabled = true
            }
            reinstallBtn?.apply {
                visibility = View.VISIBLE
                isEnabled = true
            }
            dismissBtn?.visibility = View.GONE
        } else {
            val displayPct = maxOf(if (isInitializing) 5 else 0, pct)
            progressBar?.let { pb ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    pb.setProgress(displayPct, true)
                } else {
                    pb.progress = displayPct
                }
            }
            progressText?.text = "$displayPct%"
            progressText?.setTextColor(UiStyle.COLOR_ACCENT)
            detailText?.text = when {
                !msg.isNullOrEmpty() -> msg
                initialized -> "Runtime components fully verified & ready."
                else -> "Configuring runtime files..."
            }
            detailText?.setTextColor(if (initialized) 0xFF10B981.toInt() else UiStyle.COLOR_SECONDARY_TEXT)
            retryBtn?.visibility = View.GONE
            reinstallBtn?.visibility = View.GONE
            dismissBtn?.let { btn ->
                val showDismiss = initialized || isManuallyOpened
                btn.visibility = if (showDismiss) View.VISIBLE else View.GONE
                if (showDismiss) btn.post { btn.requestFocus() }
            }

            updateStageItem("setup_step_1", "1. Streaming & verifying runtime package archive", pct >= 20 || initialized, pct in 1..19)
            updateStageItem("setup_step_2", "2. Extracting FishBowl & Jellyfin Core 12.4.0 ARM64 into staging", pct >= 55 || initialized, pct in 20..54)
            updateStageItem("setup_step_3", "3. Unpacking Microsoft .NET 10 & FFmpeg 7.1.4 transcoder", pct >= 85 || initialized, pct in 55..84)
            updateStageItem("setup_step_4", "4. Checking ELF shared libraries & POSIX permissions", pct >= 94 || initialized, pct in 85..93)
            updateStageItem("setup_step_5", "5. Committing staged runtime & verifying readiness", initialized || pct >= 100, pct in 94..99 && !initialized)
        }

        updateLogSummary()
    }

    fun updateProgress(message: String, percent: Int, onCompletedCallback: Runnable) {
        val overlay = rootView ?: return
        if (!isVisible() && !JellyfinBootstrapper.isInitialized(activity)) {
            overlay.visibility = View.VISIBLE
            onChromeVisibilityChanged.onChanged(true)
            overlay.bringToFront()
        }
        progressBar?.let { pb ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) pb.setProgress(percent, true) else pb.progress = percent
        }
        progressText?.apply {
            text = "$percent%"
            setTextColor(UiStyle.COLOR_ACCENT)
        }
        detailText?.apply {
            text = message
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }
        logSummaryText?.text = message

        updateStageItem("setup_step_1", "1. Streaming & verifying runtime package archive", percent >= 20, percent in 1..19)
        updateStageItem("setup_step_2", "2. Extracting FishBowl & Jellyfin Core 12.4.0 ARM64 into staging", percent >= 55, percent in 20..54)
        updateStageItem("setup_step_3", "3. Unpacking Microsoft .NET 10 & FFmpeg 7.1.4 transcoder", percent >= 85, percent in 55..84)
        updateStageItem("setup_step_4", "4. Checking ELF shared libraries & POSIX permissions", percent >= 94, percent in 85..93)
        updateStageItem("setup_step_5", "5. Committing staged runtime & verifying readiness", percent >= 100, percent in 94..99)

        if (percent >= 100) {
            overlay.postDelayed({
                if (JellyfinBootstrapper.isInitialized(activity)) {
                    hide(manualClose = true)
                }
                onCompletedCallback.run()
            }, 600)
        }
    }

    fun updateLogSummary() {
        val logTv = logSummaryText ?: return
        val logs = controller?.logs ?: return
        if (logs.isEmpty()) return
        val lines = logs.split("\n")
        val start = maxOf(0, lines.size - 4)
        val lastFew = StringBuilder()
        for (i in start until lines.size) {
            val trimmed = lines[i].trim()
            if (trimmed.isEmpty()) continue
            if (lastFew.isNotEmpty()) lastFew.append("\n")
            lastFew.append(trimmed)
        }
        logTv.text = lastFew.toString()
    }

    fun refreshPermissions(
        allEssentialGranted: Boolean,
        storageGranted: Boolean,
        batteryExempt: Boolean,
        notifGranted: Boolean
    ) {
        updatePermBadge(setupPermStorageBadge, storageGranted, "GRANTED", UiStyle.COLOR_SUCCESS, UiStyle.COLOR_DANGER)
        updatePermBadge(setupPermBatteryBadge, batteryExempt, "EXEMPT", UiStyle.COLOR_SUCCESS, UiStyle.COLOR_WARNING)
        updatePermBadge(setupPermNotifBadge, notifGranted, "GRANTED", UiStyle.COLOR_SUCCESS, UiStyle.COLOR_DANGER)

        val nextLabel = when {
            !storageGranted -> "GRANT STORAGE ACCESS"
            !notifGranted -> "GRANT FOREGROUND NOTIFICATIONS"
            else -> "DISABLE BATTERY RESTRICTIONS"
        }
        setupBtnGrantAll?.let { btn ->
            btn.visibility = View.VISIBLE
            if (allEssentialGranted) {
                btn.isEnabled = false
                btn.text = "ALL PERMISSIONS GRANTED ✓"
                btn.background = UiStyle.borderedRoundedDrawable(0xFF142A1E.toInt(), 0xFF10B981.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 10))
                btn.setTextColor(0xFF10B981.toInt())
            } else {
                btn.isEnabled = true
                btn.text = nextLabel
                btn.background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_ACCENT, Color.argb(45, 255, 255, 255), UiStyle.dp(activity, 1), UiStyle.dp(activity, 10))
                btn.setTextColor(Color.WHITE)
            }
        }
    }

    private fun updatePermBadge(badge: TextView?, granted: Boolean, okLabel: String, okColor: Int, missingColor: Int) {
        badge ?: return
        badge.text = if (granted) okLabel else "REQUIRED"
        val c = if (granted) okColor else missingColor
        badge.setTextColor(c)
        badge.background = UiStyle.borderedRoundedDrawable(
            UiStyle.colorWithAlpha(c, 45),
            UiStyle.colorWithAlpha(c, 120),
            UiStyle.dp(activity, 1),
            UiStyle.dp(activity, 6)
        )
    }

    private fun buildPermissionsCard(): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 16), UiStyle.dp(activity, 12), UiStyle.dp(activity, 16), UiStyle.dp(activity, 12))
            background = UiStyle.borderedRoundedDrawable(
                0xFF0B0D12.toInt(),
                0xFF1B222C.toInt(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = UiStyle.dp(activity, 12)
            }
        }

        card.addView(TextView(activity).apply {
            text = "REQUIRED PERMISSIONS ONBOARDING"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_ACCENT)
        })
        card.addView(TextView(activity).apply {
            text = "Grant permissions now to enable 24/7 background streaming and external drive access."
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 8))
        })

        setupPermStorageBadge = TextView(activity)
        card.addView(buildPermItem("All Files & Media Access", "Internal & external media drives", setupPermStorageBadge!!) {
            AppPermissionManager.requestStorage(activity)
        })
        card.addView(UiStyle.createDivider(activity))

        setupPermBatteryBadge = TextView(activity)
        card.addView(buildPermItem("Battery Optimization Exemption", "Continuous playback when screen is off", setupPermBatteryBadge!!) {
            AppPermissionManager.requestBatteryOptimizationExemption(activity)
        })
        card.addView(UiStyle.createDivider(activity))

        setupPermNotifBadge = TextView(activity)
        card.addView(buildPermItem("Foreground Notifications", "System service protection & status", setupPermNotifBadge!!) {
            AppPermissionManager.requestNotification(activity)
        })
        card.addView(UiStyle.createDivider(activity))

        val oemBadge = TextView(activity).apply {
            text = "CONFIGURE"
            setTextColor(0xFFF59E0B.toInt())
            background = UiStyle.roundedDrawable(0xFF3A2E1A.toInt(), UiStyle.dp(activity, 6))
        }
        card.addView(buildPermItem("OEM Autostart & Background Survival", "Power manager settings (Vivo, Xiaomi, Samsung)", oemBadge) {
            AppPermissionManager.openOemBackgroundSettings(activity)
        })

        setupBtnGrantAll = UiStyle.createActionButton(activity, "GRANT ALL PERMISSIONS", UiStyle.COLOR_ACCENT, Color.WHITE).apply {
            textSize = 10.5f
            setOnClickListener { AppPermissionManager.grantNextUngrantedPermission(activity) }
        }
        card.addView(setupBtnGrantAll, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply {
            topMargin = UiStyle.dp(activity, 10)
        })

        return card
    }

    private fun buildPermItem(title: String, desc: String, badge: TextView, onClick: View.OnClickListener): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 6))
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)

            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = title
                    textSize = 12f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                    setTextColor(Color.WHITE)
                })
                addView(TextView(activity).apply {
                    text = desc
                    textSize = 10f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                })
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            badge.textSize = 9f
            badge.typeface = Typeface.MONOSPACE
            badge.setTypeface(badge.typeface, Typeface.BOLD)
            badge.setPadding(UiStyle.dp(activity, 6), UiStyle.dp(activity, 2), UiStyle.dp(activity, 6), UiStyle.dp(activity, 2))
            addView(badge, LinearLayout.LayoutParams(-2, -2))
        }
    }

    fun showStorageRecoveryWaiting(
        onGrantStorage: Runnable,
        onPickSafArchive: Runnable,
        onStartFresh: Runnable
    ) {
        val card = recoveryCard ?: return
        card.removeAllViews()
        card.visibility = View.VISIBLE

        card.addView(TextView(activity).apply {
            text = "CHECK FOR PREVIOUS BACKUPS BEFORE STARTING"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_TEAL)
        })
        card.addView(TextView(activity).apply {
            text = "Android deletes private app data on uninstall. Grant Storage Access so Fishbowl can check FishbowlMedia/Backups for saved accounts, libraries, playback history, and plugins — or pick a SAF backup file before initializing a new server."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 10))
        })

        card.addView(UiStyle.createActionButton(activity, "GRANT STORAGE ACCESS TO SCAN BACKUPS", UiStyle.COLOR_TEAL, Color.BLACK).apply {
            setOnClickListener { onGrantStorage.run() }
        }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 38)).apply { bottomMargin = UiStyle.dp(activity, 8) })

        card.addView(UiStyle.createActionButton(activity, "CHOOSE BACKUP FILE (SAF)...", 0xFF18181B.toInt(), UiStyle.COLOR_TEAL).apply {
            setOnClickListener { onPickSafArchive.run() }
        }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply { bottomMargin = UiStyle.dp(activity, 8) })

        card.addView(UiStyle.createActionButton(activity, "START FRESH SERVER", 0xFF27272A.toInt(), UiStyle.COLOR_SECONDARY_TEXT).apply {
            setOnClickListener {
                hideRecoveryCard()
                onStartFresh.run()
            }
        }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)))
    }

    fun showBackupDiscovery(
        discovery: BackupDiscovery.DiscoveryResult,
        onRestoreNewest: BackupRestoreSelectionCallback,
        onPickSafArchive: Runnable,
        onStartFresh: Runnable
    ) {
        val card = recoveryCard ?: return
        val newest = discovery.newestValidArchive
        card.removeAllViews()
        card.visibility = View.VISIBLE

        card.addView(TextView(activity).apply {
            text = if (newest != null) "PREVIOUS FISHBOWL BACKUP FOUND" else "BACKUP ARCHIVE ISSUE DETECTED"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(if (newest != null) UiStyle.COLOR_TEAL else UiStyle.COLOR_WARNING)
        })

        val fmt = SimpleDateFormat("MMM dd, yyyy • HH:mm", Locale.getDefault())
        if (newest != null) {
            val parts = if (newest.includedParts.isNotEmpty()) newest.includedParts.joinToString(", ") else "Full Core"
            card.addView(TextView(activity).apply {
                text = "Found ${discovery.archives.size} backup(s). Newest verified backup:\n" +
                    "${newest.name} • v${newest.appVersion} (fmt v${newest.formatVersion})\n" +
                    "${fmt.format(Date(newest.createdAtMs))} • ${MediaStorageManager.formatBytes(newest.sizeBytes)}\n" +
                    "Contents: $parts"
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
                setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 10))
            })

            card.addView(UiStyle.createActionButton(activity, "RESTORE NEWEST BACKUP & START", UiStyle.COLOR_TEAL, Color.BLACK).apply {
                setOnClickListener { onRestoreNewest.onRestore(newest) }
            }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 40)).apply { bottomMargin = UiStyle.dp(activity, 8) })
        } else {
            val firstBad = discovery.archives.firstOrNull()
            card.addView(TextView(activity).apply {
                text = "Found archive(s) but could not verify latest (${firstBad?.name ?: ""}: ${firstBad?.validationMessage ?: "corrupt"})."
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 10))
            })
        }

        card.addView(UiStyle.createActionButton(activity, "CHOOSE DIFFERENT / SAF ARCHIVE...", 0xFF18181B.toInt(), UiStyle.COLOR_TEAL).apply {
            setOnClickListener { onPickSafArchive.run() }
        }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply { bottomMargin = UiStyle.dp(activity, 8) })

        card.addView(UiStyle.createActionButton(activity, "START FRESH INSTEAD", 0xFF27272A.toInt(), UiStyle.COLOR_SECONDARY_TEXT).apply {
            setOnClickListener {
                hideRecoveryCard()
                onStartFresh.run()
            }
        }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)))
    }

    fun hideRecoveryCard() {
        recoveryCard?.apply {
            removeAllViews()
            visibility = View.GONE
        }
    }

    private fun updateStageItem(tag: String, label: String, completed: Boolean, active: Boolean) {
        val tv = rootView?.findViewWithTag<TextView>(tag) ?: return
        when {
            completed -> {
                tv.text = "✓  $label"
                tv.setTextColor(0xFF10B981.toInt())
            }
            active -> {
                tv.text = "●  $label"
                tv.setTextColor(UiStyle.COLOR_WARNING)
            }
            else -> {
                tv.text = "○  $label"
                tv.setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }
        }
    }
}
