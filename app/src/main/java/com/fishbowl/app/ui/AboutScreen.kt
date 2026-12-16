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
    private var runtimeStatusText: TextView? = null
    private var btnSettingsRetry: Button? = null
    private var btnSettingsReinstall: Button? = null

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
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_ACCENT)
            letterSpacing = 0.06f
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 6))
        })

        val specs = listOf(
            "Jellyfin Server Core" to "v12.4.0 (.NET 10 ARM64)",
            "Microsoft .NET Runtime" to "v10.0.12 Linux Bionic",
            "Hardware Transcoder" to "FFmpeg 7.1.4-Jellyfin ARM64",
            "CPU Architecture" to "ARM64 (aarch64)",
            "Database Engine" to "SQLite3 (Embedded Local)",
            "Security & TLS Stack" to "OpenSSL 3.x System Native",
            "Package Scope" to activity.packageName,
            "Privacy & Telemetry" to "100% Local • Zero Trackers"
        )
        for ((k, v) in specs) {
            content.addView(UiStyle.createSpecRow(activity, k, v))
            content.addView(UiStyle.createDivider(activity))
        }

        content.addView(TextView(activity).apply {
            text = "OPEN SOURCE LICENSING"
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFF8B5CF6.toInt())
            letterSpacing = 0.06f
            setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 6))
        })

        val licenses = listOf(
            "Fishbowl" to "GNU GPL v3.0",
            "Jellyfin Server Core" to "GNU GPL v2.0",
            "FFmpeg Transcoder" to "LGPL v2.1+ / GPL v2.0+",
            "Microsoft .NET Runtime" to "MIT License"
        )
        for ((k, v) in licenses) {
            content.addView(UiStyle.createSpecRow(activity, k, v))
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

            val btnViewLicenses = UiStyle.createActionButton(
                activity,
                "VIEW NOTICES",
                UiStyle.COLOR_SURFACE_ELEVATED,
                0xFF8B5CF6.toInt()
            ).apply {
                textSize = 10f
                setOnClickListener { showLicensesDialog() }
            }
            addView(btnViewLicenses, LinearLayout.LayoutParams(UiStyle.dp(activity, 110), UiStyle.dp(activity, 32)))
        }
        content.addView(licActionRow)

        return UiStyle.buildCollapsibleCard(
            activity,
            "About Fishbowl",
            "v${BuildConfig.VERSION_NAME} • Architecture, Specs & Licenses",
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

        item.addView(TextView(activity).apply {
            text = "Runtime Components Status"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        })

        runtimeStatusText = TextView(activity).apply {
            textSize = 12f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 8))
        }
        item.addView(runtimeStatusText)

        btnSettingsRetry = UiStyle.createActionButton(activity, "RETRY SETUP", UiStyle.COLOR_ACCENT, Color.WHITE).apply {
            visibility = View.GONE
            setOnClickListener {
                Toast.makeText(activity, "Retrying FishBowl setup...", Toast.LENGTH_SHORT).show()
                controller?.reinstallRuntime(activity)
            }
        }
        item.addView(btnSettingsRetry)

        val btnViewSetup = UiStyle.createActionButton(activity, "VIEW SETUP OVERVIEW & LOGS", 0xFF18191E.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
            textSize = 10f
            setOnClickListener { onShowSetupOverlay.run() }
        }
        item.addView(btnViewSetup, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply {
            bottomMargin = UiStyle.dp(activity, 6)
        })

        btnSettingsReinstall = UiStyle.createActionButton(activity, "REINSTALL RUNTIME", 0xFF455A64.toInt(), Color.WHITE).apply {
            setOnClickListener { showReinstallConfirmation() }
        }
        item.addView(btnSettingsReinstall)

        val btnCheckRuntimeUpdate = UiStyle.createActionButton(activity, "CHECK RUNTIME UPDATE", 0xFF18191E.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
            textSize = 10f
        }
        btnCheckRuntimeUpdate.setOnClickListener { checkForRuntimeUpdateAsync(btnCheckRuntimeUpdate) }
        item.addView(btnCheckRuntimeUpdate, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply {
            topMargin = UiStyle.dp(activity, 6)
        })

        val btnAddQsTile = UiStyle.createActionButton(activity, "ADD QUICK SETTINGS TILE", 0xFF18191E.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
            textSize = 10f
            setOnClickListener { requestQuickSettingsTile() }
        }
        item.addView(btnAddQsTile, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 36)).apply {
            topMargin = UiStyle.dp(activity, 6)
        })

        refreshRuntimeStatusUI()
        return item
    }

    fun refreshRuntimeStatusUI() {
        val statusTv = runtimeStatusText ?: return
        val initialized = JellyfinBootstrapper.isInitialized(activity)
        val lastErr = JellyfinBootstrapper.getLastError()
        val state = controller?.state ?: JellyfinController.State.UNINITIALIZED

        val sb = StringBuilder()
        when {
            state == JellyfinController.State.INITIALIZING -> {
                sb.append("STATUS: EXTRACTING & CONFIGURING...\n")
                val bMsg = controller?.bootstrapProgressMessage
                val bPct = controller?.bootstrapProgressPercent ?: 0
                if (!bMsg.isNullOrEmpty()) {
                    sb.append(bMsg).append(" (").append(bPct).append("%)\n")
                }
                sb.append("Please keep the application open until installation finishes.")
                statusTv.setTextColor(0xFFFFD54F.toInt())
            }
            initialized -> {
                sb.append("STATUS: INSTALLED & VERIFIED\n")
                sb.append("- FishBowl & Jellyfin Core 12.4.0\n")
                sb.append("- Microsoft .NET 10.0.12 Runtime Engine\n")
                sb.append("- FFmpeg 7.1.4-Jellyfin Transcoder\n")
                sb.append("- OpenSSL & SQLite3 System Libraries\n")
                JellyfinBootstrapper.getInstalledRuntimeManifest()?.let { manifest ->
                    sb.append("- Package: ").append(manifest.archiveFormat.uppercase(Locale.ROOT))
                        .append(" (").append(manifest.sourceType).append(")")
                    if (manifest.entryCount > 0) {
                        sb.append(" • ").append(manifest.entryCount).append(" entries")
                    }
                    sb.append("\n")
                }
                sb.append("Runtime binaries are fully verified in application storage.")
                statusTv.setTextColor(0xFF81C784.toInt())
            }
            else -> {
                sb.append("STATUS: INSTALLATION FAILED / INCOMPLETE\n")
                if (!lastErr.isNullOrEmpty()) {
                    sb.append("Error detail: ").append(lastErr).append("\n")
                } else {
                    sb.append("One or more runtime components are missing from storage.\n")
                }
                sb.append("Tap RETRY SETUP or REINSTALL RUNTIME to unpack fresh runtime binaries.")
                statusTv.setTextColor(0xFFE57373.toInt())
            }
        }
        statusTv.text = sb.toString()

        val failed = !initialized && state != JellyfinController.State.INITIALIZING && state != JellyfinController.State.STARTING
        val busy = state == JellyfinController.State.INITIALIZING || state == JellyfinController.State.STARTING || state == JellyfinController.State.STOPPING

        btnSettingsRetry?.apply {
            visibility = if (failed) View.VISIBLE else View.GONE
            isEnabled = !busy
        }
        btnSettingsReinstall?.isEnabled = !busy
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
            "Reinstall FishBowl Runtime?",
            "Clean runtime re-extraction",
            tv,
            "REINSTALL",
            UiStyle.COLOR_ACCENT,
            Runnable {
                Toast.makeText(activity, "Beginning clean runtime extraction...", Toast.LENGTH_SHORT).show()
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
                            UiStyle.COLOR_ACCENT,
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
            UiStyle.COLOR_ACCENT,
            null,
            null,
            null
        )
    }
}
