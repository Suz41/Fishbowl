package com.fishbowl.app.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.fishbowl.app.BuildConfig
import com.fishbowl.app.JellyfinBootstrapper
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.core.InstalledRuntimeInfo
import com.fishbowl.app.install.RuntimeManifest
import com.fishbowl.app.install.RuntimeUpdater
import com.fishbowl.app.install.StagedInstall
import java.util.Locale
import java.util.concurrent.ExecutorService

/**
 * Modular Kotlin UI screen for runtime status, clean architecture specs, and open-source notices.
 */
class AboutScreen(
    private val activity: Activity,
    private val controller: JellyfinController?,
    private val bgExecutor: ExecutorService,
    private val onShowSetupOverlay: Runnable
) {
    private var runtimeStatusDot: View? = null
    private var runtimeStatusBadge: TextView? = null
    private var runtimeStatusText: TextView? = null
    private var runtimeChecklistContainer: LinearLayout? = null
    private var specsContainer: LinearLayout? = null
    private var btnSettingsRetry: Button? = null
    private var btnSettingsReinstall: Button? = null
    private var btnCheckRuntimeUpdate: Button? = null
    @Volatile
    private var cachedRuntimeInfo: InstalledRuntimeInfo.Snapshot? = null

    fun buildSection(): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Minimal hero header
        val heroRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 2))
            addView(TextView(activity).apply {
                text = "Fishbowl"
                textSize = 16f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = UiStyle.dp(activity, 8) })
            addView(TextView(activity).apply {
                text = "v${BuildConfig.VERSION_NAME}"
                textSize = 10.5f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                background = UiStyle.roundedDrawable(UiStyle.controlBg(activity), UiStyle.dp(activity, 4))
                setPadding(UiStyle.dp(activity, 6), UiStyle.dp(activity, 2), UiStyle.dp(activity, 6), UiStyle.dp(activity, 2))
            })
        }
        content.addView(heroRow)

        content.addView(TextView(activity).apply {
            text = "Standalone local Jellyfin server for Android · Zero trackers"
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 12))
        })

        content.addView(buildRuntimeStatusCard())

        content.addView(TextView(activity).apply {
            text = "OPEN SOURCE"
            textSize = 9.5f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            letterSpacing = 0.09f
            setPadding(0, UiStyle.dp(activity, 12), 0, UiStyle.dp(activity, 4))
        })

        val licenses = listOf(
            "Fishbowl" to "GPL-3.0",
            "Jellyfin Core" to "GPL-2.0",
            "FFmpeg" to "GPL-3.0+",
            ".NET Runtime" to "MIT"
        )
        licenses.forEachIndexed { idx, (k, v) ->
            if (idx > 0) content.addView(UiStyle.createHairlineDivider(activity))
            content.addView(specRow(k, v, UiStyle.COLOR_SECONDARY_TEXT))
        }

        content.addView(UiStyle.createHairlineDivider(activity))
        val licActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 2))

            addView(TextView(activity).apply {
                text = "Notices & Disclaimers"
                textSize = 12f
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            addView(Button(activity).apply {
                UiStyle.styleSecondaryButton(activity, this, "VIEW")
                textSize = 9.5f
                setPadding(UiStyle.dp(activity, 12), 0, UiStyle.dp(activity, 12), 0)
                setOnClickListener { showLicensesDialog() }
            }, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 30)))
        }
        content.addView(licActionRow)

        return UiStyle.buildCollapsibleCard(
            activity,
            "About Fishbowl",
            "",
            content,
            false
        )
    }

    fun buildRuntimeStatusCard(): View {
        val item = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 14), UiStyle.dp(activity, 12), UiStyle.dp(activity, 14), UiStyle.dp(activity, 12))
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 10)
            )
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(activity).apply {
            text = "RUNTIME & SPECS"
            textSize = 9.5f
            letterSpacing = 0.09f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        val badgeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        runtimeStatusDot = View(activity).apply {
            background = UiStyle.circleDrawable(UiStyle.COLOR_SUCCESS)
        }
        badgeRow.addView(runtimeStatusDot, LinearLayout.LayoutParams(UiStyle.dp(activity, 6), UiStyle.dp(activity, 6)).apply {
            rightMargin = UiStyle.dp(activity, 5)
        })
        runtimeStatusBadge = TextView(activity).apply {
            textSize = 9.5f
            letterSpacing = 0.08f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        badgeRow.addView(runtimeStatusBadge)
        headerRow.addView(badgeRow)
        item.addView(headerRow)

        runtimeStatusText = TextView(activity).apply {
            textSize = 11f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 4))
            visibility = View.GONE
        }
        item.addView(runtimeStatusText)

        specsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 8))
        }
        runtimeChecklistContainer = specsContainer
        item.addView(specsContainer)

        btnSettingsRetry = UiStyle.createActionButton(activity, "RETRY SETUP", Color.WHITE, Color.BLACK).apply {
            visibility = View.GONE
            setOnClickListener {
                Toast.makeText(activity, "Retrying Fishbowl setup...", Toast.LENGTH_SHORT).show()
                com.fishbowl.app.JellyfinServerService.ensureForeground(activity)
                controller?.reinstallRuntime(activity)
            }
        }
        item.addView(btnSettingsRetry, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)).apply {
            bottomMargin = UiStyle.dp(activity, 6)
        })

        val actionPair = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34))
        }
        val checkBtn = Button(activity).apply {
            UiStyle.styleSecondaryButton(activity, this, "CHECK UPDATE")
            textSize = 9.5f
        }
        btnCheckRuntimeUpdate = checkBtn
        checkBtn.setOnClickListener {
            if (JellyfinBootstrapper.hasBundledComponentUpdates(activity.applicationContext)) {
                Toast.makeText(activity, "Applying incremental component update...", Toast.LENGTH_SHORT).show()
                com.fishbowl.app.JellyfinServerService.ensureForeground(activity)
                controller?.updateBundledRuntimeIncremental(activity)
            } else {
                checkForRuntimeUpdateAsync(checkBtn)
            }
        }
        if (JellyfinBootstrapper.hasBundledComponentUpdates(activity.applicationContext)) {
            checkBtn.text = "UPDATE BUNDLE"
        }
        actionPair.addView(checkBtn, LinearLayout.LayoutParams(0, -1, 1.0f).apply {
            rightMargin = UiStyle.dp(activity, 4)
        })

        btnSettingsReinstall = Button(activity).apply {
            UiStyle.styleSecondaryButton(activity, this, "REINSTALL")
            textSize = 9.5f
            setOnClickListener { showReinstallConfirmation() }
        }
        actionPair.addView(btnSettingsReinstall, LinearLayout.LayoutParams(0, -1, 1.0f).apply {
            leftMargin = UiStyle.dp(activity, 4)
        })
        item.addView(actionPair)

        val btnViewSetup = Button(activity).apply {
            UiStyle.styleSecondaryButton(activity, this, "SETUP & LOGS")
            textSize = 9.5f
            setOnClickListener { onShowSetupOverlay.run() }
        }
        item.addView(btnViewSetup, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 32)).apply {
            topMargin = UiStyle.dp(activity, 6)
        })

        refreshRuntimeStatusUI()
        refreshRuntimeInfoAsync()
        return item
    }

    fun refreshRuntimeStatusUI() {
        val statusTv = runtimeStatusText ?: return
        val badgeTv = runtimeStatusBadge
        val dot = runtimeStatusDot
        val specsBox = specsContainer
        val initialized = JellyfinBootstrapper.isInitialized(activity)
        val lastErr = JellyfinBootstrapper.getLastError()
        val state = controller?.state ?: JellyfinController.State.UNINITIALIZED

        when {
            state == JellyfinController.State.INITIALIZING -> {
                dot?.background = UiStyle.circleDrawable(UiStyle.COLOR_WARNING)
                badgeTv?.text = "INSTALLING"
                badgeTv?.setTextColor(UiStyle.COLOR_WARNING)
                val bMsg = controller?.bootstrapProgressMessage
                val bPct = controller?.bootstrapProgressPercent ?: 0
                statusTv.text = if (!bMsg.isNullOrEmpty()) "$bMsg ($bPct%)" else "Installing runtime..."
                statusTv.setTextColor(UiStyle.COLOR_WARNING)
                statusTv.visibility = View.VISIBLE
                specsBox?.visibility = View.GONE
            }
            initialized -> {
                if (!lastErr.isNullOrEmpty()) {
                    dot?.background = UiStyle.circleDrawable(UiStyle.COLOR_WARNING)
                    badgeTv?.text = "VERIFIED"
                    badgeTv?.setTextColor(UiStyle.COLOR_WARNING)
                    statusTv.text = "Previous runtime preserved · $lastErr"
                    statusTv.setTextColor(UiStyle.COLOR_WARNING)
                    statusTv.visibility = View.VISIBLE
                } else {
                    dot?.background = UiStyle.circleDrawable(UiStyle.COLOR_SUCCESS)
                    badgeTv?.text = "VERIFIED"
                    badgeTv?.setTextColor(UiStyle.COLOR_SUCCESS)
                    statusTv.visibility = View.GONE
                }
                specsBox?.visibility = View.VISIBLE
                renderSpecsRows(cachedRuntimeInfo)
                if (cachedRuntimeInfo == null) refreshRuntimeInfoAsync()
            }
            else -> {
                dot?.background = UiStyle.circleDrawable(UiStyle.COLOR_DANGER)
                badgeTv?.text = "INCOMPLETE"
                badgeTv?.setTextColor(UiStyle.COLOR_DANGER)
                statusTv.text = if (!lastErr.isNullOrEmpty()) {
                    "Error: $lastErr"
                } else {
                    "Runtime files missing. Tap RETRY SETUP or REINSTALL."
                }
                statusTv.setTextColor(UiStyle.COLOR_DANGER)
                statusTv.visibility = View.VISIBLE
                specsBox?.visibility = View.GONE
            }
        }

        val failed = !initialized && state != JellyfinController.State.INITIALIZING && state != JellyfinController.State.STARTING
        val busy = state == JellyfinController.State.INITIALIZING || state == JellyfinController.State.STARTING || state == JellyfinController.State.STOPPING

        btnSettingsRetry?.apply {
            visibility = if (failed) View.VISIBLE else View.GONE
            isEnabled = !busy
        }
        btnSettingsReinstall?.isEnabled = !busy
        btnCheckRuntimeUpdate?.let { btn ->
            btn.isEnabled = !busy
            if (!busy && (btn.text == "UPDATE BUNDLE" || btn.text == "CHECK UPDATE")) {
                btn.text = if (JellyfinBootstrapper.hasBundledComponentUpdates(activity.applicationContext)) {
                    "UPDATE BUNDLE"
                } else {
                    "CHECK UPDATE"
                }
            }
        }
    }

    private fun refreshRuntimeInfoAsync() {
        val appCtx = activity.applicationContext
        bgExecutor.execute {
            val info = runCatching { InstalledRuntimeInfo.detect(appCtx) }.getOrNull() ?: return@execute
            cachedRuntimeInfo = info
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                renderSpecsRows(info)
                refreshRuntimeStatusUI()
            }
        }
    }

    private fun renderSpecsRows(info: InstalledRuntimeInfo.Snapshot?) {
        val box = specsContainer ?: return
        box.removeAllViews()
        val jfText = when {
            info != null && info.mediaCodecBackendInstalled -> "${info.jellyfinVersion} (HW gated)"
            info != null -> info.jellyfinVersion
            else -> RuntimeManifest.CURRENT_RUNTIME_VERSION
        }
        val manifest = JellyfinBootstrapper.getInstalledRuntimeManifest()
        val bundleLabel = manifest?.let {
            val fmt = it.archiveFormat.uppercase(Locale.ROOT)
            if (it.entryCount > 0) String.format(Locale.US, "%s · %,d files", fmt, it.entryCount) else fmt
        }
        val rows = buildList {
            add("Jellyfin" to jfText)
            add(".NET" to (info?.dotnetVersion ?: "—"))
            add("FFmpeg" to (info?.ffmpegVersion ?: "—"))
            add("SQLite" to (info?.sqliteVersion ?: "—"))
            add("OpenSSL" to (info?.openSslLabel ?: "—"))
            add("HW Accel" to (info?.hwAccelLabel ?: "—"))
            if (!bundleLabel.isNullOrBlank()) add("Bundle" to bundleLabel)
            add("Device" to (info?.let { "${it.androidLabel} · ${it.archLabel}" } ?: "Android ${Build.VERSION.RELEASE}"))
            add("Package" to activity.packageName)
        }
        rows.forEachIndexed { idx, (k, v) ->
            if (idx > 0) box.addView(UiStyle.createHairlineDivider(activity))
            box.addView(specRow(k, v, UiStyle.COLOR_PRIMARY_TEXT))
        }
    }

    private fun specRow(label: String, value: String, valueColor: Int): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 7), 0, UiStyle.dp(activity, 7))
            addView(TextView(activity).apply {
                text = label
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 0.34f).apply { rightMargin = UiStyle.dp(activity, 10) })
            addView(TextView(activity).apply {
                text = value
                textSize = 11f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(valueColor)
                gravity = Gravity.END
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 0.66f))
        }
    }

    fun showReinstallConfirmation() {
        val tv = TextView(activity).apply {
            text = "This extracts a fresh copy of the Fishbowl and FFmpeg runtime files.\n\nYour media libraries, accounts, database, and settings will NOT be deleted."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
        }
        UiStyle.showOledDialog(
            activity,
            "Reinstall Fishbowl Runtime?",
            "Clean runtime re-extraction",
            tv,
            "REINSTALL",
            0xFF27272A.toInt(),
            Runnable {
                Toast.makeText(activity, "Beginning clean runtime extraction...", Toast.LENGTH_SHORT).show()
                com.fishbowl.app.JellyfinServerService.ensureForeground(activity)
                controller?.reinstallRuntime(activity)
            },
            "CANCEL",
            null
        )
    }

    private fun checkForRuntimeUpdateAsync(triggerBtn: Button) {
        triggerBtn.isEnabled = false
        triggerBtn.text = "CHECKING..."
        bgExecutor.execute {
            val res = JellyfinBootstrapper.checkForRuntimeUpdate(activity.applicationContext)
            activity.runOnUiThread {
                triggerBtn.isEnabled = true
                triggerBtn.text = "CHECK UPDATE"
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                when (res) {
                    is RuntimeUpdater.UpdateCheckResult.UpdateAvailable -> {
                        val pkg = res.pkg
                        val sizeLabel = if (pkg.sizeBytes > 0) StagedInstall.formatSize(pkg.sizeBytes) else "Unknown size"
                        val tv = TextView(activity).apply {
                            text = "New Jellyfin runtime v${pkg.version} is available (current v${res.currentVersion}).\n\n" +
                                "Package: ${pkg.assetName}\nSize: $sizeLabel (${pkg.format.name})\n\n" +
                                "Existing libraries, accounts, database, and configs remain untouched."
                            textSize = 11.5f
                            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                        }
                        UiStyle.showOledDialog(
                            activity,
                            "Runtime Update Available",
                            "Independent Runtime Updater",
                            tv,
                            "UPDATE RUNTIME",
                            0xFF27272A.toInt(),
                            Runnable {
                                Toast.makeText(activity, "Downloading & staging runtime update...", Toast.LENGTH_SHORT).show()
                                controller?.updateRuntime(activity, pkg)
                            },
                            "CANCEL",
                            null
                        )
                    }
                    is RuntimeUpdater.UpdateCheckResult.UpToDate -> {
                        Toast.makeText(activity, "Jellyfin runtime is up to date.", Toast.LENGTH_SHORT).show()
                    }
                    is RuntimeUpdater.UpdateCheckResult.Unavailable -> {
                        Toast.makeText(activity, res.reason, Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        Toast.makeText(activity, "No independent runtime update available", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun showLicensesDialog() {
        val tv = TextView(activity).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFD4D4D8.toInt())
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
            text = """
                FISHBOWL OPEN SOURCE LICENSES & NOTICES

                1. Fishbowl (GPL-3.0)
                Copyright (c) 2026 Fishbowl Contributors
                Licensed under the GNU General Public License v3.0.

                2. Jellyfin Server (GPL-2.0)
                Copyright (c) Jellyfin Contributors
                Licensed under the GNU General Public License v2.0.

                3. FFmpeg (GPL-3.0+ with --enable-gpl --enable-version3)
                Copyright (c) FFmpeg Developers

                4. Microsoft .NET Runtime (MIT)
                Copyright (c) .NET Foundation and Contributors

                5. Legal & Anti-Piracy Policy
                Fishbowl is a personal homelab management utility and does not host, index, or distribute copyrighted media. End users are solely responsible for ensuring compliance with all applicable copyright and intellectual property laws.

                6. AI-Assisted Development Disclosure
                Fishbowl is developed and maintained with the assistance of artificial intelligence systems (Google DeepMind Antigravity and Gemini CLI) and empirically verified on physical hardware.
            """.trimIndent()
        }
        val sc = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            setPadding(0, UiStyle.dp(activity, 4), 0, 0)
            addView(tv)
        }
        UiStyle.showOledDialog(
            activity,
            "Open Source Licenses",
            "Third-party software components and legal notices",
            sc,
            "CLOSE",
            0xFF27272A.toInt(),
            null,
            null,
            null
        )
    }
}
