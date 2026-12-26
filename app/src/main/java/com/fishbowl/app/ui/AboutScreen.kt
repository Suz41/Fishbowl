package com.fishbowl.app.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.fishbowl.app.BuildConfig
import com.fishbowl.app.FishbowlQuickSettingsTileService
import com.fishbowl.app.JellyfinBootstrapper
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.UpdateManager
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
    private var runtimeStatusBadge: TextView? = null
    private var runtimeStatusText: TextView? = null
    private var runtimeChecklistContainer: LinearLayout? = null
    private var specsContainer: LinearLayout? = null
    private var btnSettingsRetry: Button? = null
    private var btnSettingsReinstall: Button? = null
    @Volatile
    private var cachedRuntimeInfo: InstalledRuntimeInfo.Snapshot? = null

    fun buildSection(): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        content.addView(TextView(activity).apply {
            text = "Fishbowl is an all-in-one local Jellyfin media server for Android, bundling Jellyfin Server, .NET 10 runtime, and native FFmpeg transcoding with zero trackers."
            textSize = 12f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 3).toFloat(), 1.15f)
            setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 10))
        })

        content.addView(buildRuntimeStatusCard())

        content.addView(TextView(activity).apply {
            text = "SYSTEM ARCHITECTURE & SPECS"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            letterSpacing = 0.1f
            setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 6))
        })

        specsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(specsContainer)
        renderSpecsRows(cachedRuntimeInfo)
        refreshRuntimeInfoAsync()

        content.addView(TextView(activity).apply {
            text = "OPEN SOURCE LICENSING"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFC084FC.toInt())
            letterSpacing = 0.1f
            setPadding(0, UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 6))
        })

        val licenses = listOf(
            Triple("Fishbowl", "GNU GPL v3.0", 0xFFC084FC.toInt()),
            Triple("Jellyfin Server Core", "GNU GPL v2.0", 0xFF60A5FA.toInt()),
            Triple("FFmpeg Transcoder", "LGPL v2.1+ / GPL v2.0+", 0xFFFB923C.toInt()),
            Triple("Microsoft .NET Runtime", "MIT License", 0xFF2DD4BF.toInt())
        )
        for ((k, v, c) in licenses) {
            content.addView(coloredSpecRow(k, v, c))
            content.addView(UiStyle.createDivider(activity))
        }

        val licActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = "License Text & Notices"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = "View third-party notices and legal disclaimers"
                    textSize = 10.5f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 1), 0, 0)
                })
            }
            addView(textCol, LinearLayout.LayoutParams(0, -2, 1.0f))

            val btnViewLicenses = Button(activity).apply {
                UiStyle.styleSecondaryButton(activity, this, "VIEW NOTICES")
                textSize = 10f
                setOnClickListener { showLicensesDialog() }
            }
            addView(btnViewLicenses, LinearLayout.LayoutParams(UiStyle.dp(activity, 110), UiStyle.dp(activity, 32)))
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
                UiStyle.dp(activity, 8)
            )
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiStyle.dp(activity, 6)
                bottomMargin = UiStyle.dp(activity, 8)
            }
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(activity).apply {
            text = "Runtime Components Status"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        runtimeStatusBadge = TextView(activity).apply {
            textSize = 9.5f
            letterSpacing = 0.08f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        }
        headerRow.addView(runtimeStatusBadge)
        item.addView(headerRow)

        runtimeStatusText = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, UiStyle.dp(activity, 5), 0, UiStyle.dp(activity, 6))
        }
        item.addView(runtimeStatusText)

        runtimeChecklistContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 8))
        }
        item.addView(runtimeChecklistContainer)

        btnSettingsRetry = UiStyle.createActionButton(activity, "RETRY SETUP", Color.WHITE, Color.BLACK).apply {
            visibility = View.GONE
            setOnClickListener {
                Toast.makeText(activity, "Retrying Fishbowl setup...", Toast.LENGTH_SHORT).show()
                com.fishbowl.app.JellyfinServerService.ensureForeground(activity)
                controller?.reinstallRuntime(activity)
            }
        }
        item.addView(btnSettingsRetry)

        val btnViewSetup = Button(activity).apply {
            UiStyle.styleSecondaryButton(activity, this, "VIEW SETUP OVERVIEW & LOGS")
            textSize = 10f
            setOnClickListener { onShowSetupOverlay.run() }
        }
        item.addView(btnViewSetup, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply {
            bottomMargin = UiStyle.dp(activity, 6)
        })

        btnSettingsReinstall = Button(activity).apply {
            UiStyle.styleSecondaryButton(activity, this, "REINSTALL RUNTIME")
            textSize = 10f
            setOnClickListener { showReinstallConfirmation() }
        }
        item.addView(btnSettingsReinstall, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)))

        val btnCheckRuntimeUpdate = Button(activity).apply {
            UiStyle.styleSecondaryButton(activity, this, "CHECK RUNTIME UPDATE")
            textSize = 10f
        }
        btnCheckRuntimeUpdate.setOnClickListener { checkForRuntimeUpdateAsync(btnCheckRuntimeUpdate) }
        item.addView(btnCheckRuntimeUpdate, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply {
            topMargin = UiStyle.dp(activity, 6)
        })

        refreshRuntimeStatusUI()
        return item
    }

    fun refreshRuntimeStatusUI() {
        val statusTv = runtimeStatusText ?: return
        val badgeTv = runtimeStatusBadge
        val checklist = runtimeChecklistContainer
        checklist?.removeAllViews()
        val initialized = JellyfinBootstrapper.isInitialized(activity)
        val lastErr = JellyfinBootstrapper.getLastError()
        val state = controller?.state ?: JellyfinController.State.UNINITIALIZED

        when {
            state == JellyfinController.State.INITIALIZING -> {
                badgeTv?.text = "INSTALLING"
                badgeTv?.setTextColor(0xFFFACC15.toInt())
                val bMsg = controller?.bootstrapProgressMessage
                val bPct = controller?.bootstrapProgressPercent ?: 0
                val msg = if (!bMsg.isNullOrEmpty()) {
                    "$bMsg ($bPct%)\nPlease keep the application open until installation finishes."
                } else {
                    "Extracting & configuring runtime components..."
                }
                statusTv.text = msg
                statusTv.setTextColor(0xFFFACC15.toInt())
                checklist?.visibility = View.GONE
            }
            initialized -> {
                badgeTv?.text = "VERIFIED"
                badgeTv?.setTextColor(0xFF22C55E.toInt())
                statusTv.text = if (!lastErr.isNullOrEmpty()) {
                    "Previous runtime verified and preserved.\nLast operation error: $lastErr"
                } else {
                    "Runtime binaries are verified in application storage."
                }
                statusTv.setTextColor(if (!lastErr.isNullOrEmpty()) 0xFFFACC15.toInt() else UiStyle.COLOR_SECONDARY_TEXT)
                checklist?.visibility = View.VISIBLE
                val info = cachedRuntimeInfo
                val jfBadge = when {
                    info != null && info.mediaCodecBackendInstalled -> "${info.jellyfinVersion} (HW gated)"
                    info != null -> info.jellyfinVersion
                    else -> RuntimeManifest.CURRENT_RUNTIME_VERSION
                }
                val dotnetBadge = info?.dotnetVersion ?: "Detecting..."
                val ffmpegBadge = info?.ffmpegVersion ?: "Detecting..."
                val dbTlsBadge = if (info != null) "SQLite ${info.sqliteVersion}" else "Detecting..."
                checklist?.addView(runtimeComponentRow("Fishbowl App", BuildConfig.VERSION_NAME, Color.WHITE))
                checklist?.addView(runtimeComponentRow("Jellyfin Core", jfBadge, 0xFFE4E4E7.toInt()))
                checklist?.addView(runtimeComponentRow(".NET Runtime", dotnetBadge, 0xFFE4E4E7.toInt()))
                checklist?.addView(runtimeComponentRow("FFmpeg", ffmpegBadge, 0xFFE4E4E7.toInt()))
                checklist?.addView(runtimeComponentRow("Database", dbTlsBadge, 0xFFE4E4E7.toInt()))
                JellyfinBootstrapper.getInstalledRuntimeManifest()?.let { manifest ->
                    val pkgInfo = buildString {
                        append(manifest.archiveFormat.uppercase(Locale.ROOT))
                        append(" (").append(manifest.sourceType)
                        if (manifest.layout.isNotBlank()) {
                            append(" · ").append(manifest.layout)
                        }
                        append(")")
                        if (manifest.entryCount > 0) {
                            append(" · ").append(manifest.entryCount).append(" entries")
                        }
                    }
                    checklist?.addView(runtimeComponentRow("Package", pkgInfo, UiStyle.COLOR_SECONDARY_TEXT))
                }
                if (info == null) refreshRuntimeInfoAsync()
            }
            else -> {
                badgeTv?.text = "INCOMPLETE"
                badgeTv?.setTextColor(0xFFF43F5E.toInt())
                val msg = if (!lastErr.isNullOrEmpty()) {
                    "Error detail: $lastErr\nTap RETRY SETUP or REINSTALL RUNTIME to unpack fresh runtime binaries."
                } else {
                    "One or more runtime components are missing from storage.\nTap RETRY SETUP or REINSTALL RUNTIME to unpack fresh runtime binaries."
                }
                statusTv.text = msg
                statusTv.setTextColor(0xFFF43F5E.toInt())
                checklist?.visibility = View.GONE
            }
        }

        val failed = !initialized && state != JellyfinController.State.INITIALIZING && state != JellyfinController.State.STARTING
        val busy = state == JellyfinController.State.INITIALIZING || state == JellyfinController.State.STARTING || state == JellyfinController.State.STOPPING

        btnSettingsRetry?.apply {
            visibility = if (failed) View.VISIBLE else View.GONE
            isEnabled = !busy
        }
        btnSettingsReinstall?.isEnabled = !busy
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
            info != null && info.mediaCodecBackendInstalled -> "v${info.jellyfinVersion} (MediaCodec backend gated)"
            info != null -> "v${info.jellyfinVersion} (.NET 10)"
            else -> "v${RuntimeManifest.CURRENT_RUNTIME_VERSION}"
        }
        val specs = listOf(
            Pair("Fishbowl App", "v${BuildConfig.VERSION_NAME}"),
            Pair("Jellyfin Server", jfText),
            Pair(".NET Runtime", info?.let { "v${it.dotnetVersion}" } ?: "Detecting..."),
            Pair("FFmpeg", info?.ffmpegVersion ?: "Detecting..."),
            Pair("Hardware Accel", info?.hwAccelLabel ?: "Checking..."),
            Pair("Database Engine", info?.let { "SQLite ${it.sqliteVersion}" } ?: "Detecting..."),
            Pair("TLS / OpenSSL", info?.openSslLabel ?: "Detecting..."),
            Pair("Device / ABI", info?.let { "${it.androidLabel} · ${it.archLabel}" } ?: "Android ${Build.VERSION.RELEASE}"),
            Pair("Package ID", activity.packageName),
            Pair("Privacy", "100% local · Zero trackers")
        )
        for ((k, v) in specs) {
            box.addView(coloredSpecRow(k, v, UiStyle.COLOR_PRIMARY_TEXT))
            box.addView(UiStyle.createDivider(activity))
        }
    }

    private fun coloredSpecRow(label: String, value: String, valueColor: Int): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 8))
            addView(TextView(activity).apply {
                text = label
                textSize = 12f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 0.42f).apply { rightMargin = UiStyle.dp(activity, 8) })
            addView(TextView(activity).apply {
                text = value
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(valueColor)
                gravity = Gravity.END
                maxLines = 2
            }, LinearLayout.LayoutParams(0, -2, 0.58f))
        }
    }

    private fun runtimeComponentRow(name: String, badge: String, color: Int): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 3), 0, UiStyle.dp(activity, 3))
            addView(View(activity).apply {
                background = UiStyle.roundedDrawable(color, UiStyle.dp(activity, 3))
            }, LinearLayout.LayoutParams(UiStyle.dp(activity, 6), UiStyle.dp(activity, 6)).apply {
                rightMargin = UiStyle.dp(activity, 8)
            })
            addView(TextView(activity).apply {
                text = name
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 8) })
            addView(TextView(activity).apply {
                text = badge
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color)
            })
        }
    }

    fun showReinstallConfirmation() {
        val tv = TextView(activity).apply {
            text = "This will extract a fresh copy of FishBowl and FFmpeg runtime files.\n\nYour existing media libraries, user accounts, database, and configurations will NOT be deleted."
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
        triggerBtn.text = "CHECKING RUNTIME..."
        bgExecutor.execute {
            val res = JellyfinBootstrapper.checkForRuntimeUpdate(activity.applicationContext)
            activity.runOnUiThread {
                triggerBtn.isEnabled = true
                triggerBtn.text = "CHECK RUNTIME UPDATE"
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

    private fun requestQuickSettingsTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            FishbowlQuickSettingsTileService.requestAddTile(
                activity,
                { Toast.makeText(activity, "Fishbowl Quick Settings tile added!", Toast.LENGTH_SHORT).show() },
                { Toast.makeText(activity, "Quick Settings tile request cancelled or already present.", Toast.LENGTH_SHORT).show() }
            )
        } else {
            Toast.makeText(
                activity,
                "To add the Fishbowl tile: swipe down twice from the top of your screen, tap Edit (pencil icon), and drag the Fishbowl tile into active tiles.",
                Toast.LENGTH_LONG
            ).show()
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

                3. FFmpeg (LGPL-2.1+ / GPL-2.0+)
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
