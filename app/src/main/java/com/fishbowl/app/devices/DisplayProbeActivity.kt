package com.fishbowl.app.devices

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.fishbowl.app.NetworkUtils
import com.fishbowl.app.R
import com.fishbowl.app.ui.UiStyle
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Unified Automatic Native Display & TV Detector (works without Jellyfin or root).
 * Automatically runs on open and on REFRESH:
 * 1. Inspects all attached hardware/wireless displays (built-in, HDMI, USB-C DP, Miracast)
 *    plus AudioDeviceInfo sinks and local MediaCodec decoders.
 * 2. Automatically scans Wi-Fi, Hotspot, and USB Tether networks via SSDP/DLNA GetProtocolInfo,
 *    Samsung Tizen (:8001), Cast/Android TV (:8008), and Roku (:8060).
 */
class DisplayProbeActivity : AppCompatActivity() {

    companion object {
        @JvmStatic
        fun createIntent(context: Context): Intent = Intent(context, DisplayProbeActivity::class.java)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val probeExecutor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "fishbowl-auto-display").apply { isDaemon = true }
    }

    private lateinit var localDisplaysContainer: LinearLayout
    private lateinit var lanResultsContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()
        setContentView(buildRootView())
        runAutoScan()
    }

    private fun configureSystemBars() {
        window.statusBarColor = UiStyle.COLOR_BG
        window.navigationBarColor = UiStyle.COLOR_BG
        WindowCompat.getInsetsController(window, window.decorView)?.apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun buildRootView(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
        }
        ViewCompat.setOnApplyWindowInsetsListener(outer) { v, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(0, sb.top, 0, nb.bottom)
            insets
        }

        outer.addView(buildHeaderBar())

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setFillViewport(true)
            setBackgroundColor(UiStyle.COLOR_BG)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(36))
        }

        // Local Host Full Hardware Inspector (Android APIs + OSHI 7.9.0)
        val localHostBtn = UiStyle.createActionButton(
            this,
            "THIS DEVICE DETAILS (ANDROID + OSHI)",
            UiStyle.COLOR_SURFACE_ELEVATED,
            UiStyle.COLOR_PRIMARY_TEXT
        ).apply {
            setOnClickListener { startActivity(DeviceDetailActivity.createLocalHostIntent(this@DisplayProbeActivity)) }
        }
        content.addView(localHostBtn, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(14) })

        // Card 1: Attached / Wireless Displays + Audio Sinks + Local Decoders
        val localCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.cardDrawable(this@DisplayProbeActivity, UiStyle.COLOR_CARD, 12)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) }
        }
        localCard.addView(sectionHeader("CONNECTED HARDWARE DISPLAYS"))
        localDisplaysContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        localCard.addView(localDisplaysContainer)
        content.addView(localCard)

        // Card 2: Auto-Discovered LAN & Hotspot Displays
        val lanCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.cardDrawable(this@DisplayProbeActivity, UiStyle.COLOR_CARD, 12)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        lanCard.addView(sectionHeader("LAN & HOTSPOT DISPLAYS (AUTO)"))
        lanResultsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        lanCard.addView(lanResultsContainer)
        content.addView(lanCard)

        scroll.addView(content)
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1.0f))
        return outer
    }

    private fun buildHeaderBar(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnBack = ImageView(this).apply {
            setImageResource(R.drawable.ic_back)
            setColorFilter(UiStyle.COLOR_PRIMARY_TEXT)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(7), dp(7), dp(7), dp(7))
            isClickable = true
            isFocusable = true
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.borderColor(), dp(1), dp(10))
            setOnClickListener { finish() }
        }
        row.addView(btnBack, LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(10) })

        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_fishbowl_logo)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        row.addView(logo, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(10) })

        row.addView(TextView(this).apply {
            text = "DISPLAYS"
            textSize = 13.5f
            letterSpacing = 0.12f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        row.addView(TextView(this).apply {
            text = "REFRESH"
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.borderColor(), dp(1), dp(6))
            setOnClickListener { runAutoScan() }
        })
        wrap.addView(row)
        wrap.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10) }
        })
        return wrap
    }

    private fun runAutoScan() {
        localDisplaysContainer.removeAllViews()
        localDisplaysContainer.addView(infoLine("Detecting attached displays and audio outputs...", UiStyle.COLOR_SECONDARY_TEXT))
        lanResultsContainer.removeAllViews()
        lanResultsContainer.addView(infoLine("Auto-scanning Wi-Fi, Hotspot, and USB Tether displays...", UiStyle.COLOR_SECONDARY_TEXT))

        probeExecutor.execute {
            val snap = NativeDisplayProbeEngine.inspectAllAndroidDisplays(this)
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    renderLocalDisplays(snap)
                }
            }
        }

        probeExecutor.execute {
            val hints = NetworkUtils.getAllAvailableLanEndpoints().map { it.ip }
            val list = NativeDisplayProbeEngine.discoverLanDevices(2500, hints)
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    renderLanDisplays(list)
                }
            }
        }
    }

    private fun renderLocalDisplays(snap: LocalDisplaysSnapshot) {
        localDisplaysContainer.removeAllViews()
        snap.displays.forEachIndexed { idx, d ->
            if (idx > 0) localDisplaysContainer.addView(UiStyle.createDivider(this, 8))
            localDisplaysContainer.addView(infoLine("${d.name} (${d.typeLabel})", UiStyle.COLOR_PRIMARY_TEXT))
            addSpec(localDisplaysContainer, "Native Resolution", d.nativeResolution)
            addSpec(localDisplaysContainer, "Max Resolution", d.maxResolution)
            if (d.supportedResolutions.isNotEmpty()) addSpec(localDisplaysContainer, "Modes", d.supportedResolutions.joinToString(", "))
            if (d.refreshRatesHz.isNotEmpty()) addSpec(localDisplaysContainer, "Refresh Rates", d.refreshRatesHz.joinToString(", ") { "$it Hz" })
            val hdrTags = listOfNotNull(
                if (d.hdr10 == true) "HDR10" else null,
                if (d.hdr10Plus == true) "HDR10+" else null,
                if (d.dolbyVision == true) "Dolby Vision" else null,
                if (d.hlg == true) "HLG" else null
            ).joinToString(", ").ifEmpty { "SDR only / None reported" }
            addSpec(localDisplaysContainer, "HDR", hdrTags)
            addSpec(localDisplaysContainer, "Wide Gamut", when (d.wideColorGamut) { true -> "Yes (DCI-P3+)"; false -> "No (sRGB)"; null -> "Unknown" })
            d.maxLuminanceNits?.let { addSpec(localDisplaysContainer, "Peak Luminance", "${it.toInt()} nits") }
        }
        if (snap.audioSinks.isNotEmpty()) {
            localDisplaysContainer.addView(UiStyle.createDivider(this, 8))
            localDisplaysContainer.addView(sectionHeader("AUDIO OUTPUT SINKS (${snap.audioSinks.size})"))
            snap.audioSinks.forEach { sink ->
                val ch = sink.maxChannels?.let { "${it}ch" } ?: "?"
                val enc = if (sink.encodings.isNotEmpty()) sink.encodings.joinToString(", ") else "PCM"
                localDisplaysContainer.addView(infoLine("${sink.typeLabel} · $ch · $enc", UiStyle.COLOR_SECONDARY_TEXT))
            }
        }
        localDisplaysContainer.addView(UiStyle.createDivider(this, 8))
        localDisplaysContainer.addView(sectionHeader("LOCAL HW / SW VIDEO DECODERS"))
        snap.localHardware.videoDecoders.values.sortedBy { it.canonicalKey }.forEach { p ->
            val mode = if (p.isHardware) "HW" else "SW"
            val res = if (p.maxWidth != null && p.maxHeight != null) "${p.maxWidth}x${p.maxHeight}" else ""
            localDisplaysContainer.addView(infoLine("${p.canonicalKey.uppercase(Locale.ROOT)} · $mode ${p.maxProfileLabel.orEmpty()} $res".trim(), UiStyle.COLOR_SECONDARY_TEXT))
        }
    }

    private fun renderLanDisplays(list: List<LanDeviceProbeResult>) {
        lanResultsContainer.removeAllViews()
        if (list.isEmpty()) {
            lanResultsContainer.addView(
                infoLine("No Smart TV, Cast, Roku, or DLNA displays responded automatically on Wi-Fi or Hotspot right now.", UiStyle.COLOR_MUTED_TEXT)
            )
            return
        }
        list.forEachIndexed { idx, res ->
            if (idx > 0) lanResultsContainer.addView(UiStyle.createDivider(this, 8))
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.borderColor(), dp(1), dp(8))
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            box.addView(TextView(this).apply {
                text = res.friendlyName
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            })
            addSpec(box, "IP", res.ip)
            addSpec(box, "Manufacturer", res.manufacturer)
            addSpec(box, "Model", res.model)
            addSpec(box, "OS", res.os)
            res.reportedResolution?.let { addSpec(box, "Resolution", it) }
            addSpec(box, "Sources", res.protocolSources.joinToString(", "))
            if (res.videoCodecs.isNotEmpty()) addSpec(box, "Video (DLNA)", res.videoCodecs.keys.joinToString(", ") { it.uppercase(Locale.ROOT) })
            if (res.audioCodecs.isNotEmpty()) addSpec(box, "Audio (DLNA)", res.audioCodecs.keys.joinToString(", ") { it.uppercase(Locale.ROOT) })
            if (res.hdrFormats.isNotEmpty()) addSpec(box, "HDR (Reported)", res.hdrFormats.keys.joinToString(", ") { it.uppercase(Locale.ROOT) })
            if (res.containers.isNotEmpty()) addSpec(box, "Containers", res.containers.keys.joinToString(", ") { it.uppercase(Locale.ROOT) })
            res.notes.forEach { box.addView(infoLine(it, UiStyle.COLOR_MUTED_TEXT)) }
            lanResultsContainer.addView(box)
        }
    }

    private fun sectionHeader(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 10f
        typeface = Typeface.MONOSPACE
        setTypeface(typeface, Typeface.BOLD)
        letterSpacing = 0.06f
        setTextColor(UiStyle.COLOR_MUTED_TEXT)
        setPadding(0, 0, 0, dp(4))
    }

    private fun infoLine(text: String, color: Int): TextView = TextView(this).apply {
        this.text = text
        textSize = 11f
        typeface = Typeface.MONOSPACE
        setTextColor(color)
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun addSpec(container: LinearLayout, label: String, value: String) {
        container.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(3), 0, dp(3))
            addView(TextView(this@DisplayProbeActivity).apply {
                text = label
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 0.44f).apply { rightMargin = dp(8) })
            addView(TextView(this@DisplayProbeActivity).apply {
                text = value
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                gravity = Gravity.END
            }, LinearLayout.LayoutParams(0, -2, 0.56f))
        })
    }

    private fun dp(value: Int): Int = UiStyle.dp(this, value)

    override fun onDestroy() {
        super.onDestroy()
        probeExecutor.shutdownNow()
    }
}
