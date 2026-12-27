package com.fishbowl.app.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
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
 * Minimal pure-black OLED runtime installation screen modeled directly after
 * fishbowl_runtime_setup.html:
 * - Top minimal header: white Fishbowl mark + FISHBOWL on left, SETUP on right.
 * - Centered vertical focus: pulsing status dot + label, bold display percentage,
 *   sleek 4dp progress bar with animated sheen sweep, current step title + substatus.
 * - Bottom dock: compact PERMISSIONS header (X / 4 READY) with 1 actionable row by default
 *   (tap header to expand all 4 rows), full-width action button, and arm64 footer note.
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
    private var rootLayout: LinearLayout? = null
    private var logoHero: LinearLayout? = null
    private var logoHeroTitle: TextView? = null
    private var logoHeroSubtitle: TextView? = null
    private var progressHero: LinearLayout? = null
    private var activeHeroMode: String = ""

    private var statusDot: View? = null
    private var statusLabel: TextView? = null
    private var progressPercentText: TextView? = null
    private var progressBar: SheenProgressBar? = null
    private var stepHeadingText: TextView? = null
    private var stepSubstatusText: TextView? = null

    private var recoverySection: LinearLayout? = null

    private var permCountText: TextView? = null
    private var permStorageStatus: TextView? = null
    private var permBatteryStatus: TextView? = null
    private var permNotifStatus: TextView? = null

    private var actionPrimaryBtn: Button? = null
    private var reinstallBtn: Button? = null

    private var dotPulseAnimator: ValueAnimator? = null

    var isManuallyOpened: Boolean = false

    fun buildOverlay(topInsetPx: Int, bottomInsetPx: Int): View {
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
            visibility = if (JellyfinBootstrapper.isInitialized(activity)) View.GONE else View.VISIBLE
            val topPad = if (topInsetPx > 0) topInsetPx + UiStyle.dp(activity, 10) else UiStyle.dp(activity, 12)
            val btmPad = if (bottomInsetPx > 0) bottomInsetPx + UiStyle.dp(activity, 14) else UiStyle.dp(activity, 18)
            setPadding(UiStyle.dp(activity, 20), topPad, UiStyle.dp(activity, 20), btmPad)
        }
        rootLayout = outer

        // 1. Top Minimal Header (aligned to FishbowlActivity Home header height)
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 8))

            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_fishbowl_logo)
                setColorFilter(Color.WHITE)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(UiStyle.dp(activity, 22), UiStyle.dp(activity, 22)).apply {
                rightMargin = UiStyle.dp(activity, 10)
            })

            addView(TextView(activity).apply {
                text = "FISHBOWL"
                textSize = 15f
                letterSpacing = 0.12f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            addView(TextView(activity).apply {
                text = "SETUP"
                textSize = 11f
                letterSpacing = 0.08f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            })
        }
        outer.addView(header, LinearLayout.LayoutParams(-1, -2))

        // 2. Centered Minimal Loading Focus
        val centerScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
        }
        val centerWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, UiStyle.dp(activity, 16), 0, UiStyle.dp(activity, 16))
        }

        // Hero A: Logo-first splash & "INSTALLED" state (no cards, no pills)
        logoHero = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.VISIBLE

            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_fishbowl_logo)
                setColorFilter(Color.WHITE)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(UiStyle.dp(activity, 72), UiStyle.dp(activity, 72)).apply {
                bottomMargin = UiStyle.dp(activity, 18)
            })

            logoHeroTitle = TextView(activity).apply {
                text = "FISHBOWL"
                textSize = 18f
                letterSpacing = 0.14f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                gravity = Gravity.CENTER
            }
            addView(logoHeroTitle, LinearLayout.LayoutParams(-2, -2).apply {
                bottomMargin = UiStyle.dp(activity, 6)
            })

            logoHeroSubtitle = TextView(activity).apply {
                text = "Preparing setup"
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                gravity = Gravity.CENTER
            }
            addView(logoHeroSubtitle, LinearLayout.LayoutParams(-1, -2))
        }
        centerWrap.addView(logoHero, LinearLayout.LayoutParams(-1, -2))

        // Hero B: Active installation animation / failure state
        progressHero = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }

        val statusRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, UiStyle.dp(activity, 22))
        }
        statusDot = View(activity).apply {
            background = UiStyle.circleDrawable(0xFFFACC15.toInt())
        }
        statusRow.addView(statusDot, LinearLayout.LayoutParams(UiStyle.dp(activity, 6), UiStyle.dp(activity, 6)).apply {
            rightMargin = UiStyle.dp(activity, 8)
        })
        statusLabel = TextView(activity).apply {
            text = "INSTALLING RUNTIME"
            textSize = 11f
            letterSpacing = 0.12f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }
        statusRow.addView(statusLabel)
        progressHero?.addView(statusRow)

        progressPercentText = TextView(activity).apply {
            text = "0%"
            textSize = 40f
            letterSpacing = 0.03f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        progressHero?.addView(progressPercentText, LinearLayout.LayoutParams(-2, -2).apply {
            bottomMargin = UiStyle.dp(activity, 22)
        })

        progressBar = SheenProgressBar(activity)
        progressHero?.addView(progressBar, LinearLayout.LayoutParams(UiStyle.dp(activity, 256), UiStyle.dp(activity, 5)).apply {
            bottomMargin = UiStyle.dp(activity, 22)
        })

        stepHeadingText = TextView(activity).apply {
            text = "Preparing runtime environment"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        progressHero?.addView(stepHeadingText, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = UiStyle.dp(activity, 6)
        })

        stepSubstatusText = TextView(activity).apply {
            text = "1 of 5"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        progressHero?.addView(stepSubstatusText, LinearLayout.LayoutParams(-1, -2))
        centerWrap.addView(progressHero, LinearLayout.LayoutParams(-1, -2))

        // Optional flat Backup Recovery section (only visible on fresh install when needed)
        recoverySection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, UiStyle.dp(activity, 24), 0, 0)
        }
        centerWrap.addView(recoverySection, LinearLayout.LayoutParams(-1, -2))

        centerScroll.addView(centerWrap)
        outer.addView(centerScroll, LinearLayout.LayoutParams(-1, 0, 1.0f))

        // 3. Bottom Minimal Permissions + Action Dock
        outer.addView(buildBottomDock(), LinearLayout.LayoutParams(-1, -2))

        outer.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                stopAnimations()
            }
        })
        activeHeroMode = "logo"
        rootView = outer
        return outer
    }

    private fun buildBottomDock(): View {
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiStyle.dp(activity, 12), 0, 0)
        }

        // Permissions header row
        val permHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 6))

            addView(TextView(activity).apply {
                text = "PERMISSIONS"
                textSize = 10.5f
                letterSpacing = 0.1f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            permCountText = TextView(activity).apply {
                text = "0 / 4 READY"
                textSize = 10.5f
                letterSpacing = 0.04f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }
            addView(permCountText)
        }
        footer.addView(permHeader)

        // All 4 permissions shown directly as flat hairline-separated rows (no cards, no pills)
        val permList = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 12))
        }
        permStorageStatus = TextView(activity)
        permList.addView(buildPermRow("All Files Access", permStorageStatus!!) {
            AppPermissionManager.requestStorage(activity)
        })
        permList.addView(UiStyle.createHairlineDivider(activity))
        permNotifStatus = TextView(activity)
        permList.addView(buildPermRow("Notifications", permNotifStatus!!) {
            AppPermissionManager.requestNotification(activity)
        })
        permList.addView(UiStyle.createHairlineDivider(activity))
        permBatteryStatus = TextView(activity)
        permList.addView(buildPermRow("Battery Exemption", permBatteryStatus!!) {
            AppPermissionManager.requestBatteryOptimizationExemption(activity)
        })
        permList.addView(UiStyle.createHairlineDivider(activity))
        val oemStatus = TextView(activity).apply {
            text = "OPEN ›"
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }
        permList.addView(buildPermRow("OEM Autostart", oemStatus) {
            AppPermissionManager.openOemBackgroundSettings(activity)
        })
        footer.addView(permList)

        // Primary full-width dock button (disabled dark while installing, solid white when ready/retry)
        actionPrimaryBtn = Button(activity).apply {
            isAllCaps = true
            isEnabled = false
            text = "INSTALLING..."
            textSize = 12f
            letterSpacing = 0.06f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            minHeight = 0
            minimumHeight = 0
            includeFontPadding = false
            stateListAnimator = null
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER
            background = UiStyle.roundedDrawable(0xFF141417.toInt(), UiStyle.dp(activity, 10))
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }
        footer.addView(actionPrimaryBtn, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 48)))

        reinstallBtn = Button(activity).apply {
            text = "CLEAN REINSTALL"
            textSize = 10.5f
            letterSpacing = 0.08f
            isAllCaps = true
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            minHeight = 0
            minimumHeight = 0
            stateListAnimator = null
            background = UiStyle.rowRippleDrawable(activity)
            visibility = View.GONE
            setOnClickListener { onCleanReinstall.run() }
        }
        footer.addView(reinstallBtn, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)).apply {
            topMargin = UiStyle.dp(activity, 6)
        })

        val primaryAbi = Build.SUPPORTED_ABIS?.firstOrNull() ?: "arm64-v8a"
        footer.addView(TextView(activity).apply {
            text = "Keep app open · $primaryAbi"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            gravity = Gravity.CENTER
            setPadding(0, UiStyle.dp(activity, 12), 0, 0)
        })

        return footer
    }

    private fun buildPermRow(title: String, statusTv: TextView, onClick: View.OnClickListener): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 7), 0, UiStyle.dp(activity, 7))
            isClickable = true
            isFocusable = true
            background = UiStyle.rowRippleDrawable(activity)
            setOnClickListener(onClick)

            addView(TextView(activity).apply {
                text = title
                textSize = 13f
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            statusTv.textSize = 11f
            statusTv.letterSpacing = 0.06f
            statusTv.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            addView(statusTv)
        }
    }

    fun updateInsets(topInsetPx: Int, bottomInsetPx: Int) {
        val topPad = if (topInsetPx > 0) topInsetPx + UiStyle.dp(activity, 10) else UiStyle.dp(activity, 12)
        val btmPad = if (bottomInsetPx > 0) bottomInsetPx + UiStyle.dp(activity, 14) else UiStyle.dp(activity, 18)
        rootLayout?.setPadding(
            UiStyle.dp(activity, 20),
            topPad,
            UiStyle.dp(activity, 20),
            btmPad
        )
    }

    fun isVisible(): Boolean = rootView?.visibility == View.VISIBLE

    fun show(allowDismiss: Boolean) {
        isManuallyOpened = allowDismiss
        onChromeVisibilityChanged.onChanged(true)
        rootView?.apply {
            visibility = View.VISIBLE
            bringToFront()
        }
        renderState()
    }

    fun hide(manualClose: Boolean) {
        isManuallyOpened = false
        stopAnimations()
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
        val hasFailed = isFailed || (!initialized && !lastErr.isNullOrEmpty() && !isInitializing && !isStarting)

        if (hasFailed) {
            showHero("progress")
            stopDotPulse()
            statusDot?.background = UiStyle.circleDrawable(UiStyle.COLOR_DANGER)
            statusLabel?.text = "SETUP FAILED"
            statusLabel?.setTextColor(UiStyle.COLOR_DANGER)
            progressPercentText?.text = "!"
            progressPercentText?.setTextColor(UiStyle.COLOR_DANGER)
            progressBar?.setState(pct.coerceIn(0, 100), SheenProgressBar.Mode.FAILED)
            stepHeadingText?.text = "Installation interrupted"
            stepSubstatusText?.text = if (!lastErr.isNullOrEmpty()) lastErr else "Tap Retry Setup to unpack fresh files"
            setPrimaryButtonEnabled("RETRY SETUP") { onRetrySetup.run() }
            reinstallBtn?.visibility = View.VISIBLE
        } else if (initialized && !isInitializing) {
            stopAnimations()
            showHero("logo")
            logoHeroTitle?.text = "INSTALLED"
            logoHeroTitle?.setTextColor(Color.WHITE)
            logoHeroSubtitle?.text = "Runtime verified"
            setPrimaryButtonEnabled("CONTINUE") { hide(manualClose = true) }
            reinstallBtn?.visibility = View.GONE
        } else if (pct <= 0) {
            // Logo-first state before extraction progress starts
            stopAnimations()
            showHero("logo")
            logoHeroTitle?.text = "FISHBOWL"
            logoHeroTitle?.setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            logoHeroSubtitle?.text = if (isInitializing) "Starting setup..." else "Ready to install"
            if (isManuallyOpened) {
                setPrimaryButtonEnabled("CONTINUE") { hide(manualClose = true) }
            } else {
                setPrimaryButtonDisabled("PREPARING...")
            }
            reinstallBtn?.visibility = View.GONE
        } else {
            val displayPct = pct.coerceIn(1, 99)
            showHero("progress")
            startDotPulse()
            statusDot?.background = UiStyle.circleDrawable(0xFFFACC15.toInt())
            statusLabel?.text = "INSTALLING RUNTIME"
            statusLabel?.setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            progressPercentText?.text = "$displayPct%"
            progressPercentText?.setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            progressBar?.setState(displayPct, SheenProgressBar.Mode.ACTIVE)

            val (stepTitle, stepIndex) = resolveStep(displayPct, msg)
            stepHeadingText?.text = stepTitle
            stepSubstatusText?.text = buildSubstatus(stepIndex, stepTitle, msg)

            if (isManuallyOpened) {
                setPrimaryButtonEnabled("CONTINUE") { hide(manualClose = true) }
            } else {
                setPrimaryButtonDisabled("INSTALLING...")
            }
            reinstallBtn?.visibility = View.GONE
        }
    }

    fun updateProgress(message: String, percent: Int, onCompletedCallback: Runnable) {
        val overlay = rootView ?: return
        val clamped = percent.coerceIn(0, 100)
        // Never pop the overlay open solely for an error/0% callback when an existing runtime is healthy.
        if (!isVisible() && clamped in 1..99 && !JellyfinBootstrapper.isInitialized(activity)) {
            overlay.visibility = View.VISIBLE
            onChromeVisibilityChanged.onChanged(true)
            overlay.bringToFront()
        }
        if (clamped >= 100) {
            stopAnimations()
            showHero("logo")
            logoHeroTitle?.text = "INSTALLED"
            logoHeroTitle?.setTextColor(Color.WHITE)
            logoHeroSubtitle?.text = "Runtime verified"
            setPrimaryButtonEnabled("CONTINUE") { hide(manualClose = true) }

            overlay.postDelayed({
                if (!JellyfinBootstrapper.isInstallInProgress() && JellyfinBootstrapper.isInitialized(activity)) {
                    hide(manualClose = true)
                }
                onCompletedCallback.run()
            }, 600)
        } else if (clamped <= 0) {
            if (!JellyfinBootstrapper.getLastError().isNullOrEmpty()) {
                renderState()
                return
            }
            stopAnimations()
            showHero("logo")
            logoHeroTitle?.text = "FISHBOWL"
            logoHeroTitle?.setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            logoHeroSubtitle?.text = if (message.isNotBlank()) message else "Starting setup..."
            setPrimaryButtonDisabled("PREPARING...")
        } else {
            showHero("progress")
            startDotPulse()
            statusDot?.background = UiStyle.circleDrawable(0xFFFACC15.toInt())
            statusLabel?.text = "INSTALLING RUNTIME"
            statusLabel?.setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            progressPercentText?.text = "$clamped%"
            progressPercentText?.setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            progressBar?.setState(clamped, SheenProgressBar.Mode.ACTIVE)

            val (stepTitle, stepIndex) = resolveStep(clamped, message)
            stepHeadingText?.text = stepTitle
            stepSubstatusText?.text = buildSubstatus(stepIndex, stepTitle, message)
            setPrimaryButtonDisabled("INSTALLING...")
        }
    }

    private fun showHero(mode: String) {
        if (activeHeroMode == mode) return
        activeHeroMode = mode
        val showLogo = (mode == "logo")
        val incoming: View? = if (showLogo) logoHero else progressHero
        val outgoing: View? = if (showLogo) progressHero else logoHero

        outgoing?.animate()?.cancel()
        incoming?.animate()?.cancel()
        outgoing?.visibility = View.GONE
        outgoing?.alpha = 1f

        incoming?.apply {
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(180L).start()
        }
    }

    private fun resolveStep(pct: Int, msg: String?): Pair<String, Int> {
        return when {
            pct >= 94 -> "Finalize runtime" to 5
            pct >= 85 -> "Check libraries and permissions" to 4
            pct >= 55 -> "Unpack .NET 10 and FFmpeg 8.1.3" to 3
            pct >= 20 -> "Extract Jellyfin Core 12.4.0" to 2
            !msg.isNullOrBlank() -> msg to 1
            else -> "Verify runtime archive" to 1
        }
    }

    private fun buildSubstatus(stepIndex: Int, stepTitle: String, msg: String?): String {
        val cleanMsg = msg?.trim().orEmpty()
        return if (cleanMsg.isNotEmpty() && !cleanMsg.equals(stepTitle, ignoreCase = true) && cleanMsg.length <= 36) {
            "$stepIndex of 5 · $cleanMsg"
        } else {
            "$stepIndex of 5"
        }
    }

    // Retained as safe compatibility hook for FishbowlActivity.
    fun updateLogSummary() {}

    fun refreshPermissions(
        allEssentialGranted: Boolean,
        storageGranted: Boolean,
        batteryExempt: Boolean,
        notifGranted: Boolean
    ) {
        val readyCount = (if (storageGranted) 1 else 0) +
            (if (batteryExempt) 1 else 0) +
            (if (notifGranted) 1 else 0)
        // 3 essential + optional OEM autostart
        val displayReady = if (allEssentialGranted) 3 else readyCount
        permCountText?.text = if (allEssentialGranted) "3 / 4 READY" else "$displayReady / 4 READY"
        permCountText?.setTextColor(if (allEssentialGranted) Color.WHITE else UiStyle.COLOR_SECONDARY_TEXT)

        updatePermText(permStorageStatus, storageGranted, "READY", "GRANT ›", Color.WHITE, UiStyle.COLOR_DANGER)
        updatePermText(permNotifStatus, notifGranted, "READY", "GRANT ›", Color.WHITE, UiStyle.COLOR_DANGER)
        updatePermText(permBatteryStatus, batteryExempt, "EXEMPT", "ALLOW ›", Color.WHITE, UiStyle.COLOR_WARNING)
    }

    private fun updatePermText(
        tv: TextView?,
        granted: Boolean,
        okLabel: String,
        missingLabel: String,
        okColor: Int,
        missingColor: Int
    ) {
        tv ?: return
        tv.text = if (granted) okLabel else missingLabel
        tv.setTextColor(if (granted) okColor else missingColor)
    }

    fun showStorageRecoveryWaiting(
        onGrantStorage: Runnable,
        onPickSafArchive: Runnable,
        onStartFresh: Runnable
    ) {
        val section = recoverySection ?: return
        section.removeAllViews()
        section.visibility = View.VISIBLE

        section.addView(UiStyle.createHairlineDivider(activity).apply {
            layoutParams = LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 1)).apply {
                bottomMargin = UiStyle.dp(activity, 14)
            }
        })
        section.addView(TextView(activity).apply {
            text = "BACKUP RECOVERY"
            textSize = 10f
            letterSpacing = 0.12f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            gravity = Gravity.CENTER
        })
        section.addView(TextView(activity).apply {
            text = "Grant storage access to check FishbowlMedia/Backups before starting fresh."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            gravity = Gravity.CENTER
            setPadding(UiStyle.dp(activity, 8), UiStyle.dp(activity, 6), UiStyle.dp(activity, 8), UiStyle.dp(activity, 12))
        })

        section.addView(createFlatPrimaryButton("SCAN FOR BACKUPS") { onGrantStorage.run() },
            LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 40)).apply { bottomMargin = UiStyle.dp(activity, 6) })
        section.addView(createFlatTextButton("CHOOSE BACKUP FILE (SAF)", UiStyle.COLOR_PRIMARY_TEXT) { onPickSafArchive.run() },
            LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)))
        section.addView(createFlatTextButton("START FRESH", UiStyle.COLOR_MUTED_TEXT) {
            hideRecoveryCard()
            onStartFresh.run()
        }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)))
    }

    fun showBackupDiscovery(
        discovery: BackupDiscovery.DiscoveryResult,
        onRestoreNewest: BackupRestoreSelectionCallback,
        onPickSafArchive: Runnable,
        onStartFresh: Runnable
    ) {
        val section = recoverySection ?: return
        val newest = discovery.newestValidArchive
        section.removeAllViews()
        section.visibility = View.VISIBLE

        section.addView(UiStyle.createHairlineDivider(activity).apply {
            layoutParams = LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 1)).apply {
                bottomMargin = UiStyle.dp(activity, 14)
            }
        })
        section.addView(TextView(activity).apply {
            text = if (newest != null) "BACKUP FOUND" else "BACKUP ISSUE"
            textSize = 10f
            letterSpacing = 0.12f
            typeface = Typeface.MONOSPACE
            setTextColor(if (newest != null) Color.WHITE else UiStyle.COLOR_WARNING)
            gravity = Gravity.CENTER
        })

        val fmt = SimpleDateFormat("MMM dd · HH:mm", Locale.getDefault())
        if (newest != null) {
            section.addView(TextView(activity).apply {
                text = "${newest.name}\n${fmt.format(Date(newest.createdAtMs))} · ${MediaStorageManager.formatBytes(newest.sizeBytes)}"
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                gravity = Gravity.CENTER
                setPadding(UiStyle.dp(activity, 8), UiStyle.dp(activity, 6), UiStyle.dp(activity, 8), UiStyle.dp(activity, 12))
            })
            section.addView(createFlatPrimaryButton("RESTORE BACKUP") { onRestoreNewest.onRestore(newest) },
                LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 40)).apply { bottomMargin = UiStyle.dp(activity, 6) })
        } else {
            val firstBad = discovery.archives.firstOrNull()
            section.addView(TextView(activity).apply {
                text = "Could not verify ${firstBad?.name ?: "archive"} (${firstBad?.validationMessage ?: "corrupt"})."
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                gravity = Gravity.CENTER
                setPadding(UiStyle.dp(activity, 8), UiStyle.dp(activity, 6), UiStyle.dp(activity, 8), UiStyle.dp(activity, 12))
            })
        }

        section.addView(createFlatTextButton("CHOOSE BACKUP FILE (SAF)", UiStyle.COLOR_PRIMARY_TEXT) { onPickSafArchive.run() },
            LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)))
        section.addView(createFlatTextButton("START FRESH", UiStyle.COLOR_MUTED_TEXT) {
            hideRecoveryCard()
            onStartFresh.run()
        }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)))
    }

    fun hideRecoveryCard() {
        recoverySection?.apply {
            removeAllViews()
            visibility = View.GONE
        }
    }

    private fun setPrimaryButtonEnabled(label: String, onClick: () -> Unit) {
        actionPrimaryBtn?.apply {
            isEnabled = true
            UiStyle.applySolidButtonStyle(activity, this, label, Color.WHITE, Color.BLACK, true)
            setOnClickListener { onClick() }
        }
    }

    private fun setPrimaryButtonDisabled(label: String) {
        actionPrimaryBtn?.apply {
            isEnabled = false
            text = label
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            background = UiStyle.roundedDrawable(0xFF141417.toInt(), UiStyle.dp(activity, 10))
            setOnClickListener(null)
        }
    }

    private fun createFlatPrimaryButton(label: String, onClick: () -> Unit): Button {
        return Button(activity).apply {
            UiStyle.stylePrimaryButton(activity, this, label)
            setOnClickListener { onClick() }
        }
    }

    private fun createFlatTextButton(label: String, textColor: Int, onClick: () -> Unit): Button {
        return Button(activity).apply {
            text = label
            textSize = 10.5f
            letterSpacing = 0.08f
            isAllCaps = true
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(textColor)
            minHeight = 0
            minimumHeight = 0
            stateListAnimator = null
            background = UiStyle.rowRippleDrawable(activity)
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
        }
    }

    private fun startDotPulse() {
        val dot = statusDot ?: return
        if (dotPulseAnimator?.isRunning == true) return
        if (dotPulseAnimator == null) {
            dotPulseAnimator = ValueAnimator.ofFloat(1.0f, 0.3f).apply {
                duration = 900L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { dot.alpha = it.animatedValue as Float }
            }
        }
        dotPulseAnimator?.start()
    }

    private fun stopDotPulse() {
        dotPulseAnimator?.cancel()
        statusDot?.alpha = 1.0f
    }

    private fun stopAnimations() {
        stopDotPulse()
        progressBar?.stopAnimations()
    }

    /**
     * Minimal 5dp rounded progress bar reproducing the animated loading sheen sweep
     * from fishbowl_runtime_setup.html.
     */
    private class SheenProgressBar(context: Context) : View(context) {
        enum class Mode { ACTIVE, COMPLETE, FAILED }

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFF1C1C20.toInt()
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val sheenMatrix = Matrix()
        private var cachedSheenWidth = -1f
        private var cachedSheenShader: LinearGradient? = null
        private val trackRect = RectF()
        private val fillRect = RectF()
        private val clipPath = Path()

        private var mode: Mode = Mode.ACTIVE
        private var displayedProgress = 0f
        private var sheenFraction = -0.5f

        private var progressAnimator: ValueAnimator? = null
        private var sheenAnimator: ValueAnimator? = null

        fun setState(percent: Int, newMode: Mode) {
            val target = percent.coerceIn(0, 100).toFloat()
            mode = newMode

            progressAnimator?.cancel()
            if (kotlin.math.abs(target - displayedProgress) > 0.25f) {
                progressAnimator = ValueAnimator.ofFloat(displayedProgress, target).apply {
                    duration = 380L
                    interpolator = AccelerateDecelerateInterpolator()
                    addUpdateListener {
                        displayedProgress = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                displayedProgress = target
            }

            if (mode == Mode.ACTIVE) {
                startSheen()
            } else {
                stopSheen()
            }
            invalidate()
        }

        private fun startSheen() {
            if (visibility != VISIBLE || !isAttachedToWindow) return
            if (sheenAnimator == null) {
                val interpolator: android.animation.TimeInterpolator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    PathInterpolator(0.4f, 0f, 0.2f, 1f)
                } else {
                    AccelerateDecelerateInterpolator()
                }
                sheenAnimator = ValueAnimator.ofFloat(-0.6f, 1.4f).apply {
                    duration = 1800L
                    repeatCount = ValueAnimator.INFINITE
                    this.interpolator = interpolator
                    addUpdateListener {
                        sheenFraction = it.animatedValue as Float
                        invalidate()
                    }
                }
            }
            if (sheenAnimator?.isRunning != true) sheenAnimator?.start()
        }

        private fun stopSheen() {
            sheenAnimator?.cancel()
        }

        fun stopAnimations() {
            progressAnimator?.cancel()
            stopSheen()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (mode == Mode.ACTIVE && visibility == VISIBLE) startSheen()
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            stopAnimations()
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == VISIBLE && mode == Mode.ACTIVE) startSheen() else stopSheen()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f
            trackRect.set(0f, 0f, w, h)
            canvas.drawRoundRect(trackRect, r, r, trackPaint)

            val fillW = when (mode) {
                Mode.COMPLETE -> w
                Mode.FAILED -> maxOf(w * 0.12f, w * (displayedProgress / 100f))
                Mode.ACTIVE -> maxOf(w * 0.04f, w * (displayedProgress / 100f))
            }
            fillPaint.color = if (mode == Mode.FAILED) UiStyle.COLOR_DANGER else Color.WHITE
            fillRect.set(0f, 0f, fillW, h)

            clipPath.reset()
            clipPath.addRoundRect(fillRect, r, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawRect(fillRect, fillPaint)

            if (mode == Mode.ACTIVE && fillW > 0f) {
                val sheenWidth = fillW * 0.55f
                val startX = fillW * sheenFraction
                if (cachedSheenShader == null || kotlin.math.abs(sheenWidth - cachedSheenWidth) > 0.5f) {
                    cachedSheenWidth = sheenWidth
                    cachedSheenShader = LinearGradient(
                        0f, 0f, sheenWidth.coerceAtLeast(1f), 0f,
                        intArrayOf(
                            Color.TRANSPARENT,
                            Color.argb(115, 28, 28, 32),
                            Color.TRANSPARENT
                        ),
                        floatArrayOf(0f, 0.5f, 1f),
                        Shader.TileMode.CLAMP
                    )
                    sheenPaint.shader = cachedSheenShader
                }
                sheenMatrix.setTranslate(startX, 0f)
                cachedSheenShader?.setLocalMatrix(sheenMatrix)
                canvas.drawRect(startX, 0f, startX + sheenWidth, h, sheenPaint)
            }
            canvas.restore()
        }
    }
}
