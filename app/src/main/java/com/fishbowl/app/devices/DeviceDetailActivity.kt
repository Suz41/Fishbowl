package com.fishbowl.app.devices

import android.content.ClipData
import android.content.ClipboardManager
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
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.fishbowl.app.NetworkUtils
import com.fishbowl.app.R
import com.fishbowl.app.jellyfin.JellyfinApiClient
import com.fishbowl.app.ui.UiStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Connected Device Detail Screen implementing Fishbowl's Dual Device & Display Capability Detection:
 *   A. Native Hardware Information   (from [NativeDeviceDetector])
 *   B. Jellyfin Playback Information (from [JellyfinPlaybackDetector])
 *
 * Uses Fishbowl's existing pure-black OLED design language, white/grey typography,
 * green accents for verified Yes states, hairline dividers, and independent refresh flows.
 * Retains the last successful detection whenever a temporary API or connection request fails.
 */
class DeviceDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SESSION_JSON = "extra_session_json"
        const val EXTRA_LOCAL_HOST = "extra_local_host"

        @JvmStatic
        fun createIntent(context: Context, session: JellyfinApiClient.SessionInfo): Intent {
            return Intent(context, DeviceDetailActivity::class.java).apply {
                putExtra(EXTRA_SESSION_JSON, JellyfinApiClient.serializeSessionInfoNonSensitive(session))
            }
        }

        @JvmStatic
        fun createLocalHostIntent(context: Context): Intent {
            val hostSession = JellyfinApiClient.SessionInfo(
                id = "local-android-host",
                deviceId = JellyfinApiClient.FISHBOWL_DEVICE_ID,
                deviceName = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "This Device",
                client = "Fishbowl Android",
                applicationVersion = com.fishbowl.app.BuildConfig.VERSION_NAME,
                userId = null,
                userName = "Local Host",
                remoteEndPoint = "127.0.0.1:8096",
                isActive = true,
                lastActivityDate = null,
                lastActivityEpochMs = System.currentTimeMillis(),
                supportsRemoteControl = false,
                nowPlaying = null,
                playState = null,
                transcodingVideoCodec = null,
                transcodingAudioCodec = null
            )
            return Intent(context, DeviceDetailActivity::class.java).apply {
                putExtra(EXTRA_LOCAL_HOST, true)
                putExtra(EXTRA_SESSION_JSON, JellyfinApiClient.serializeSessionInfoNonSensitive(hostSession))
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val nativeExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-device-native").apply { isDaemon = true }
    }
    private val playbackExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-device-playback").apply { isDaemon = true }
    }

    private var isLocalHostMode = false

    private var currentSession: JellyfinApiClient.SessionInfo? = null
    private var currentNativeInfo: NativeHardwareInfo? = null
    private var currentPlaybackInfo: JellyfinPlaybackInfo? = null
    private var isAdminUser = false
    private var clientDisconnected = false

    private lateinit var nativeSectionContainer: LinearLayout
    private lateinit var playbackSectionContainer: LinearLayout
    private var nativeStatusTv: TextView? = null
    private var playbackStatusTv: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()

        isLocalHostMode = intent.getBooleanExtra(EXTRA_LOCAL_HOST, false)
        val initialJson = intent.getStringExtra(EXTRA_SESSION_JSON)
        currentSession = JellyfinApiClient.parseSessionInfoJsonString(initialJson)

        setContentView(buildRootView())

        val initial = currentSession ?: return
        val deviceId = initial.deviceId.ifBlank { DeviceCapabilityAnalyzer.buildIdentityKey(initial) }

        // Render last successful persisted values immediately so UI never flashes empty.
        val lastNative = DeviceCapabilityStore.loadLastNativeHardwareInfo(this, deviceId)
        if (lastNative != null) {
            currentNativeInfo = lastNative
            renderNativeSection(lastNative)
        } else {
            val initialNative = NativeDeviceDetector.unavailable(
                deviceId = deviceId,
                reason = "Detecting native hardware capabilities..."
            )
            currentNativeInfo = initialNative
            renderNativeSection(initialNative)
        }

        val initialPlayback = JellyfinPlaybackDetector.detectFromSession(initial)
        currentPlaybackInfo = initialPlayback
        renderPlaybackSection(initialPlayback)

        // Run both independent detectors asynchronously.
        refreshNativeHardware(initial, forceProbeLan = false)
        refreshJellyfinPlayback(initial)
    }

    @Suppress("DEPRECATION")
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

        if (currentSession == null) {
            content.addView(TextView(this).apply {
                text = "Session details unavailable."
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            })
        } else {
            nativeSectionContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            playbackSectionContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(22) }
            }
            content.addView(nativeSectionContainer)
            content.addView(playbackSectionContainer)
        }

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
            text = "CONNECTED DEVICE"
            textSize = 13f
            letterSpacing = 0.1f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        wrap.addView(row)
        wrap.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10) }
        })
        return wrap
    }

    /**
     * Independent refresh for Section A (Native Hardware Information).
     * Never reads or modifies Jellyfin playback information.
     */
    private fun refreshNativeHardware(baseSession: JellyfinApiClient.SessionInfo, forceProbeLan: Boolean) {
        nativeStatusTv?.text = if (forceProbeLan) "Scanning native OS / LAN sources..." else "Checking native hardware..."
        nativeExecutor.execute {
            val detected = NativeDeviceDetector.detectForSession(
                context = this,
                session = baseSession,
                forceProbeLan = forceProbeLan
            )
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                currentNativeInfo = detected
                renderNativeSection(detected)
            }
        }
    }

    /**
     * Independent refresh for Section B (Jellyfin Playback Information).
     * Never triggers local or LAN hardware rediscovery. Preserves the last successful
     * detection when Jellyfin /Sessions fails temporarily.
     */
    private fun refreshJellyfinPlayback(baseSession: JellyfinApiClient.SessionInfo) {
        if (isLocalHostMode) {
            val localPlayback = JellyfinPlaybackDetector.detectFromSession(baseSession)
            currentPlaybackInfo = localPlayback
            renderPlaybackSection(localPlayback)
            return
        }
        playbackStatusTv?.text = "Refreshing Jellyfin session..."
        val deviceId = baseSession.deviceId.ifBlank { DeviceCapabilityAnalyzer.buildIdentityKey(baseSession) }
        playbackExecutor.execute {
            val admin = try {
                JellyfinApiClient.isCurrentUserAdmin(this)
            } catch (_: Throwable) {
                false
            }
            var session = baseSession
            var disconnected = false
            var sessionsCallSucceeded = false

            try {
                val liveSessions = JellyfinApiClient.getSessions(this)
                if (liveSessions.success && liveSessions.data != null) {
                    sessionsCallSucceeded = true
                    val found = liveSessions.data.firstOrNull { it.id == baseSession.id }
                        ?: liveSessions.data.firstOrNull { it.deviceId.isNotBlank() && it.deviceId == baseSession.deviceId }
                    if (found != null) {
                        session = found
                    } else {
                        disconnected = true
                    }
                }
            } catch (_: Throwable) {}

            val playbackInfo: JellyfinPlaybackInfo
            if (!sessionsCallSucceeded) {
                val last = DeviceCapabilityStore.loadLastJellyfinPlaybackInfo(this, deviceId)
                    ?: currentPlaybackInfo
                playbackInfo = (last ?: JellyfinPlaybackDetector.detectFromSession(baseSession)).copy(
                    staleFromCache = true
                )
            } else {
                var streamsOverride: List<JellyfinApiClient.MediaStreamInfo>? = null
                var containerOverride: String? = null
                val np = session.nowPlaying
                if (!disconnected && np != null && np.mediaStreams.isEmpty() && np.itemId.isNotBlank()) {
                    try {
                        val itemRes = JellyfinApiClient.getItemDetails(this, np.itemId)
                        val src = itemRes.data?.mediaSources?.firstOrNull()
                        if (itemRes.success && src != null && src.streams.isNotEmpty()) {
                            streamsOverride = src.streams
                            containerOverride = src.container
                        }
                    } catch (_: Throwable) {}
                }
                playbackInfo = JellyfinPlaybackDetector.detectFromSession(
                    session = session,
                    streamsOverride = streamsOverride,
                    containerOverride = containerOverride,
                    disconnected = disconnected
                )
                if (!disconnected) {
                    DeviceCapabilityStore.saveLastJellyfinPlaybackInfo(this, deviceId, playbackInfo)
                }
            }

            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (sessionsCallSucceeded) currentSession = session
                currentPlaybackInfo = playbackInfo
                isAdminUser = admin
                clientDisconnected = disconnected
                renderPlaybackSection(playbackInfo)
            }
        }
    }

    private fun buildSectionHeader(
        title: String,
        subtitle: String,
        onRefresh: () -> Unit
    ): Pair<View, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(TextView(this).apply {
            text = title
            textSize = 11f
            letterSpacing = 0.1f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        })
        val subTv = TextView(this).apply {
            text = subtitle
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, dp(2), 0, 0)
        }
        left.addView(subTv)
        row.addView(left, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(8) })

        val refreshBtn = TextView(this).apply {
            text = "REFRESH"
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.borderColor(), dp(1), dp(6))
            setOnClickListener { onRefresh() }
        }
        row.addView(refreshBtn)
        return row to subTv
    }

    private fun renderNativeSection(hw: NativeHardwareInfo) {
        nativeSectionContainer.removeAllViews()
        val timeNote = if (hw.detectedAtMs > 0L) " · ${formatClock(hw.detectedAtMs)}" else ""
        val (hdr, statusTv) = buildSectionHeader(
            title = "A. NATIVE HARDWARE INFORMATION",
            subtitle = "Source: ${hw.source.label}$timeNote"
        ) {
            currentSession?.let { refreshNativeHardware(it, forceProbeLan = true) }
        }
        nativeStatusTv = statusTv
        nativeSectionContainer.addView(hdr)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_CARD, UiStyle.borderColor(), dp(1), dp(10))
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }

        val src = hw.source.label
        addInfoRow(panel, "Detection Source", hw.sourceDetail, src, isFirst = true)
        addInfoRow(panel, "Manufacturer", hw.manufacturer, src)
        addInfoRow(panel, "Model", hw.model, src)
        addInfoRow(panel, "Operating System", hw.osName, src)
        addInfoRow(panel, "OS Version", hw.osVersion, src)
        hw.firmwareVersion?.let { addInfoRow(panel, "Firmware Version", it, src) }
        hw.panelTypeLabel?.let { addInfoRow(panel, "Panel Type", it, src) }
        addInfoRow(panel, "Physical Resolution", hw.physicalDisplayResolution, src)
        addInfoRow(panel, "Current Resolution", hw.currentDisplayResolution, src)
        addInfoRow(panel, "Supported Refresh Rates", hw.supportedRefreshRates, src)
        addSupportRow(panel, "HDR Support", hw.hdrSupported, src)
        addSupportRow(panel, "HDR10", hw.hdr10, src)
        addSupportRow(panel, "HDR10+", hw.hdr10Plus, src)
        addSupportRow(panel, "Dolby Vision", hw.dolbyVision, src)
        addSupportRow(panel, "HLG", hw.hlg, src)
        addInfoRow(panel, "Display Colour Modes", hw.displayColourModes, src)
        addInfoRow(panel, "Colour Depth", hw.colourDepth, src)
        addSupportRow(panel, "Wide Colour Gamut", hw.wideColorGamut, src)

        val videoList = hw.hardwareVideoDecoders.takeIf { it.isNotEmpty() }
            ?.joinToString(", ") { d ->
                val maxRes = if (d.maxWidth != null && d.maxHeight != null) " (${d.maxWidth}x${d.maxHeight})" else ""
                "${d.canonicalKey}$maxRes"
            } ?: NativeDeviceDetector.NOT_EXPOSED
        val audioList = hw.hardwareAudioDecoders.takeIf { it.isNotEmpty() }
            ?.joinToString(", ") { it.canonicalKey }
            ?: NativeDeviceDetector.NOT_EXPOSED
        addInfoRow(panel, "HW Video Decoders", videoList, src)
        addInfoRow(panel, "HW Audio Decoders", audioList, src)
        addInfoRow(panel, "Audio Output", hw.audioOutputCapabilities, src)

        hw.oshiHardware?.let { oshi ->
            panel.addView(UiStyle.createHairlineDivider(this).apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10) }
            })
            val oshiTime = if (oshi.detectedAtMs > 0L) " · ${formatClock(oshi.detectedAtMs)}" else ""
            panel.addView(TextView(this).apply {
                text = "LINUX HARDWARE (${oshi.providerLabel} · ${oshi.status.label}$oshiTime)"
                textSize = 9.5f
                letterSpacing = 0.08f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    when (oshi.status) {
                        HardwareFieldStatus.DETECTED -> UiStyle.COLOR_SUCCESS
                        HardwareFieldStatus.PERMISSION_DENIED, HardwareFieldStatus.DETECTION_FAILED -> UiStyle.COLOR_WARNING
                        else -> UiStyle.COLOR_MUTED_TEXT
                    }
                )
                setPadding(0, dp(10), 0, dp(4))
            })
            oshi.allEntries().forEach { entry ->
                val color = when (entry.status) {
                    HardwareFieldStatus.DETECTED -> UiStyle.COLOR_PRIMARY_TEXT
                    HardwareFieldStatus.PERMISSION_DENIED -> UiStyle.COLOR_WARNING
                    HardwareFieldStatus.DETECTION_FAILED -> UiStyle.COLOR_DANGER
                    else -> UiStyle.COLOR_MUTED_TEXT
                }
                addInfoRow(
                    container = panel,
                    label = entry.label,
                    value = entry.value,
                    sourceLabel = "${entry.provider} · ${entry.status.label}",
                    valueColor = color
                )
            }
            if (oshi.errors.isNotEmpty()) {
                panel.addView(TextView(this).apply {
                    text = "Provider notes: ${oshi.errors.joinToString("; ")}"
                    textSize = 9.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(UiStyle.COLOR_WARNING)
                    setPadding(0, dp(6), 0, 0)
                })
            }
        }

        hw.notes?.let {
            panel.addView(UiStyle.createHairlineDivider(this).apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(8) }
            })
            panel.addView(TextView(this).apply {
                text = it
                textSize = 10.5f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, dp(8), 0, 0)
            })
        }

        // For remote devices (e.g. Samsung Tizen 5.5 TV), expose opt-in authenticated receiver controls.
        if (!hw.isLocalHost) {
            panel.addView(buildRemoteReceiverControls())
        }

        nativeSectionContainer.addView(panel)
    }

    private fun buildRemoteReceiverControls(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        box.addView(UiStyle.createHairlineDivider(this))
        val isOn = RemoteCapabilityReceiver.isRunning()
        val statusText = if (isOn) {
            "Receiver active on port ${RemoteCapabilityReceiver.getActivePort()} (LAN only, Bearer auth)"
        } else {
            "Tizen / Remote OS reporter receiver is off"
        }
        box.addView(TextView(this).apply {
            text = statusText
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(if (isOn) UiStyle.COLOR_SUCCESS else UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, dp(8), 0, dp(4))
        })

        if (isOn) {
            val token = RemoteCapabilityReceiver.getOrCreatePairingToken(this)
            val ipHint = NetworkUtils.getAllAvailableLanEndpoints().firstOrNull()?.ip ?: "<PHONE_LAN_IP>"
            val endpoint = "http://$ipHint:${RemoteCapabilityReceiver.getActivePort()}${RemoteCapabilityReceiver.ENDPOINT_REPORT}"
            box.addView(TextView(this).apply {
                text = "POST $endpoint\nTap to copy pairing token"
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                setPadding(0, dp(2), 0, dp(6))
                setOnClickListener {
                    copyText("Fishbowl Pairing Token", token)
                    Toast.makeText(this@DeviceDetailActivity, "Pairing token copied.", Toast.LENGTH_SHORT).show()
                }
            })
        }

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val toggleBtn = TextView(this).apply {
            text = if (isOn) "STOP RECEIVER" else "ENABLE NATIVE RECEIVER"
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (isOn) UiStyle.COLOR_SECONDARY_TEXT else UiStyle.COLOR_SUCCESS)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.borderColor(), dp(1), dp(6))
            setOnClickListener {
                if (RemoteCapabilityReceiver.isRunning()) {
                    RemoteCapabilityReceiver.stop()
                } else {
                    val ok = RemoteCapabilityReceiver.start(this@DeviceDetailActivity)
                    if (!ok) {
                        Toast.makeText(this@DeviceDetailActivity, "Could not bind port ${RemoteCapabilityReceiver.DEFAULT_PORT}.", Toast.LENGTH_SHORT).show()
                    }
                }
                currentNativeInfo?.let { renderNativeSection(it) }
            }
        }
        btnRow.addView(toggleBtn)

        if (isOn) {
            val rotateBtn = TextView(this).apply {
                text = "ROTATE TOKEN"
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.borderColor(), dp(1), dp(6))
                setOnClickListener {
                    val fresh = RemoteCapabilityReceiver.rotatePairingToken(this@DeviceDetailActivity)
                    copyText("Fishbowl Pairing Token", fresh)
                    Toast.makeText(this@DeviceDetailActivity, "Token rotated and copied.", Toast.LENGTH_SHORT).show()
                }
            }
            btnRow.addView(rotateBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        }
        box.addView(btnRow)
        return box
    }

    private fun renderPlaybackSection(pb: JellyfinPlaybackInfo) {
        playbackSectionContainer.removeAllViews()
        val cacheSuffix = if (pb.staleFromCache) " · Cached (API unreachable)" else if (pb.fetchedAtMs > 0L) " · ${formatClock(pb.fetchedAtMs)}" else ""
        val (hdr, statusTv) = buildSectionHeader(
            title = "B. JELLYFIN PLAYBACK INFORMATION",
            subtitle = "State: ${pb.playbackState}$cacheSuffix"
        ) {
            currentSession?.let { refreshJellyfinPlayback(it) }
        }
        playbackStatusTv = statusTv
        playbackSectionContainer.addView(hdr)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_CARD, UiStyle.borderColor(), dp(1), dp(10))
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }

        if (pb.staleFromCache) {
            panel.addView(TextView(this).apply {
                text = "Temporary Jellyfin connection issue. Keeping last successful detection."
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_WARNING)
                setPadding(0, 0, 0, dp(6))
            })
        }

        val srcClient = CapabilitySource.JELLYFIN_CLIENT.label
        val srcSession = CapabilitySource.JELLYFIN_SESSION.label
        val srcMedia = CapabilitySource.MEDIA_FILE.label

        addInfoRow(panel, "Client / Device Name", pb.clientDeviceName, srcClient, isFirst = true)
        addInfoRow(panel, "Client App & Version", "${pb.clientAppName} ${pb.clientAppVersion}", srcClient)
        addInfoRow(panel, "Connected Username", pb.connectedUsername, srcSession)
        addInfoRow(panel, "Media Currently Playing", pb.mediaTitle, srcSession)
        addInfoRow(panel, "Playback State", pb.playbackState, srcSession)

        if (pb.hasActivePlayback) {
            panel.addView(TextView(this).apply {
                text = "${pb.playbackPosition} / ${pb.playbackDuration}"
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                setPadding(0, dp(6), 0, dp(3))
            })
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = pb.progressPermille
            }
            panel.addView(bar, LinearLayout.LayoutParams(-1, dp(5)).apply { bottomMargin = dp(6) })
            addInfoRow(panel, "Source Video Resolution", pb.sourceVideoResolution, srcMedia)
            addInfoRow(panel, "Video Codec", pb.videoCodec, srcMedia)
            addInfoRow(panel, "HDR Format (Media)", pb.mediaHdrFormat, srcMedia)
            addInfoRow(panel, "Audio Codec & Channels", pb.audioCodecAndChannels, srcMedia)
            addInfoRow(panel, "Subtitle Format", pb.subtitleFormat, srcMedia)
            addInfoRow(panel, "Selected Subtitle Track", pb.selectedSubtitleTrack, srcSession)
            addInfoRow(panel, "Container", pb.sourceContainer, srcMedia)
            addInfoRow(panel, "Playback Method", pb.playMethod, srcSession)
            addInfoRow(panel, "Actual Output Resolution", pb.actualOutputResolution, srcSession)
            val reasonWithPct = if (pb.transcodingProgress != null) {
                "${pb.transcodingReason} (${pb.transcodingProgress})"
            } else {
                pb.transcodingReason
            }
            addInfoRow(panel, "Transcoding Reason", reasonWithPct, srcSession)
        } else {
            panel.addView(TextView(this).apply {
                text = "No active media playback on this device."
                textSize = 11f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, dp(8), 0, dp(2))
            })
        }

        pb.advertisedProfileSummary?.let { summary ->
            addInfoRow(
                panel,
                "Advertised Profile (Client Only)",
                "$summary (not proof of physical display support)",
                srcClient
            )
        }

        playbackSectionContainer.addView(panel)

        if (isAdminUser && !isLocalHostMode && currentSession != null && !clientDisconnected) {
            val termBtn = UiStyle.createActionButton(
                this,
                "TERMINATE SESSION",
                0xFF3F1D24.toInt(),
                0xFFF43F5E.toInt()
            ).apply {
                setOnClickListener { confirmTerminate(currentSession!!) }
            }
            playbackSectionContainer.addView(termBtn, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(10) })
        }
    }

    private fun addSupportRow(
        container: LinearLayout,
        label: String,
        support: VerifiedSupport,
        sourceLabel: String
    ) {
        val color = when (support) {
            VerifiedSupport.YES -> UiStyle.COLOR_SUCCESS
            VerifiedSupport.NO -> UiStyle.COLOR_SECONDARY_TEXT
            VerifiedSupport.NOT_EXPOSED -> UiStyle.COLOR_MUTED_TEXT
        }
        addInfoRow(container, label, support.label, sourceLabel, valueColor = color)
    }

    private fun addInfoRow(
        container: LinearLayout,
        label: String,
        value: String,
        sourceLabel: String,
        isFirst: Boolean = false,
        valueColor: Int = if (value == NativeDeviceDetector.NOT_EXPOSED) UiStyle.COLOR_MUTED_TEXT else UiStyle.COLOR_PRIMARY_TEXT
    ) {
        if (!isFirst) {
            container.addView(UiStyle.createHairlineDivider(this))
        }
        container.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(7), 0, dp(7))

            val left = LinearLayout(this@DeviceDetailActivity).apply { orientation = LinearLayout.VERTICAL }
            left.addView(TextView(this@DeviceDetailActivity).apply {
                text = label
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            })
            left.addView(TextView(this@DeviceDetailActivity).apply {
                text = sourceLabel
                textSize = 9f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
            })
            addView(left, LinearLayout.LayoutParams(0, -2, 0.46f).apply { rightMargin = dp(8) })

            addView(TextView(this@DeviceDetailActivity).apply {
                text = value
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(valueColor)
                gravity = Gravity.END
            }, LinearLayout.LayoutParams(0, -2, 0.54f))
        })
    }

    private fun confirmTerminate(session: JellyfinApiClient.SessionInfo) {
        val msg = TextView(this).apply {
            text = "Disconnect \"${session.deviceName}\" (${session.userName ?: session.client}) and stop any active playback?"
            textSize = 12f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }
        UiStyle.showOledDialog(
            this,
            "Terminate Session",
            "Administrator Action",
            msg,
            "TERMINATE",
            UiStyle.COLOR_DANGER,
            Runnable {
                playbackExecutor.execute {
                    val res = JellyfinApiClient.terminateSession(
                        context = this,
                        sessionId = session.id,
                        deviceId = session.deviceId,
                        hasActivePlayback = session.nowPlaying != null
                    )
                    mainHandler.post {
                        if (res.success) {
                            Toast.makeText(this, "Session terminated.", Toast.LENGTH_SHORT).show()
                            finish()
                        } else {
                            Toast.makeText(this, "Failed: ${res.errorMessage}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            },
            "CANCEL",
            null
        )
    }

    private fun copyText(label: String, text: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        } catch (_: Throwable) {}
    }

    private fun formatClock(epochMs: Long): String {
        return try {
            SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(epochMs))
        } catch (_: Throwable) {
            ""
        }
    }

    private fun dp(value: Int): Int = UiStyle.dp(this, value)

    override fun onDestroy() {
        super.onDestroy()
        nativeExecutor.shutdownNow()
        playbackExecutor.shutdownNow()
    }
}
