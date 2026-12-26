package com.fishbowl.app.devices

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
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
import com.fishbowl.app.R
import com.fishbowl.app.jellyfin.JellyfinApiClient
import com.fishbowl.app.ui.HomeJellyfinFormatter
import com.fishbowl.app.ui.UiStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Detailed view for a connected Jellyfin client powered by the shared `PlaybackSession` model.
 * Strictly displays actual Jellyfin `/Sessions` & media-stream metadata (never fabricates
 * codec, HDR, Dolby Atmos, or hardware-acceleration values).
 */
class DeviceDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SESSION_JSON = "extra_session_json"

        @JvmStatic
        fun createIntent(context: Context, session: JellyfinApiClient.SessionInfo): Intent {
            return Intent(context, DeviceDetailActivity::class.java).apply {
                putExtra(EXTRA_SESSION_JSON, JellyfinApiClient.serializeSessionInfoNonSensitive(session))
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val playbackExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-device-playback").apply { isDaemon = true }
    }

    private var currentSession: JellyfinApiClient.SessionInfo? = null
    private var currentPlaybackSession: PlaybackSession? = null
    private var currentJfPlayback: JellyfinPlaybackInfo? = null
    private var isAdminUser = false
    private var clientDisconnected = false
    private var staleFromCache = false
    private var fetchedAtMs = 0L

    private lateinit var deviceInfoContainer: LinearLayout
    private lateinit var playbackContainer: LinearLayout
    private var headerStatusTv: TextView? = null
    private var livePosTv: TextView? = null
    private var liveRemTv: TextView? = null
    private var liveProgressBar: ProgressBar? = null
    private var liveAnchorItemKey: String = ""
    private var liveAnchorTicks: Long = 0L
    private var liveAnchorElapsedMs: Long = 0L
    private var liveDurationTicks: Long? = null
    private var liveIsPaused: Boolean = true

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || clientDisconnected) return
            currentSession?.let { refreshSession(it) }
            mainHandler.postDelayed(this, 5_000L)
        }
    }

    private val playbackTickerRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || clientDisconnected || liveIsPaused) return
            val pb = currentPlaybackSession ?: return
            if (!pb.hasActivePlayback) return
            updateLiveProgressViews()
            val nowMs = android.os.SystemClock.elapsedRealtime()
            mainHandler.postDelayed(this, (1000L - (nowMs % 1000L)).coerceIn(250L, 1000L))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()

        val initialJson = intent.getStringExtra(EXTRA_SESSION_JSON)
        currentSession = JellyfinApiClient.parseSessionInfoJsonString(initialJson)

        setContentView(buildRootView())

        val initial = currentSession ?: return
        currentPlaybackSession = PlaybackSession.fromSession(initial)
        currentJfPlayback = JellyfinPlaybackDetector.detectFromSession(initial)
        fetchedAtMs = System.currentTimeMillis()
        renderAll()
        refreshSession(initial)
    }

    override fun onStart() {
        super.onStart()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(playbackTickerRunnable)
        if (currentSession != null && !clientDisconnected) {
            mainHandler.postDelayed(pollRunnable, 5_000L)
            if (!liveIsPaused) {
                mainHandler.postDelayed(playbackTickerRunnable, 1000L)
            }
        }
    }

    override fun onStop() {
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(playbackTickerRunnable)
        super.onStop()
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
            deviceInfoContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            playbackContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) }
            }
            content.addView(deviceInfoContainer)
            content.addView(playbackContainer)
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
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                dp(1),
                dp(10)
            )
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

        if (currentSession != null) {
            val refreshBtn = TextView(this).apply {
                text = "REFRESH"
                textSize = 9.5f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = UiStyle.borderedRoundedDrawable(
                    UiStyle.COLOR_SURFACE_ELEVATED,
                    UiStyle.borderColor(),
                    dp(1),
                    dp(6)
                )
                setOnClickListener { currentSession?.let { refreshSession(it) } }
            }
            row.addView(refreshBtn)
        }

        wrap.addView(row)
        wrap.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10) }
        })
        return wrap
    }

    private fun refreshSession(baseSession: JellyfinApiClient.SessionInfo) {
        headerStatusTv?.text = "Refreshing..."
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

            val pbSession: PlaybackSession
            val jfPb: JellyfinPlaybackInfo
            val isStale: Boolean

            if (!sessionsCallSucceeded) {
                isStale = true
                pbSession = currentPlaybackSession ?: PlaybackSession.fromSession(baseSession)
                val cached = DeviceCapabilityStore.loadLastJellyfinPlaybackInfo(this, deviceId)
                    ?: currentJfPlayback
                jfPb = (cached ?: JellyfinPlaybackDetector.detectFromSession(baseSession)).copy(
                    staleFromCache = true
                )
            } else {
                isStale = false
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
                pbSession = PlaybackSession.fromSession(
                    session = session,
                    streamsOverride = streamsOverride,
                    containerOverride = containerOverride,
                    disconnected = disconnected
                )
                jfPb = JellyfinPlaybackDetector.detectFromSession(
                    session = session,
                    streamsOverride = streamsOverride,
                    containerOverride = containerOverride,
                    disconnected = disconnected
                )
                if (!disconnected) {
                    DeviceCapabilityStore.saveLastJellyfinPlaybackInfo(this, deviceId, jfPb)
                }
            }

            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (sessionsCallSucceeded) {
                    currentSession = session
                    fetchedAtMs = System.currentTimeMillis()
                }
                currentPlaybackSession = pbSession
                currentJfPlayback = jfPb
                isAdminUser = admin
                clientDisconnected = disconnected
                staleFromCache = isStale
                if (disconnected) {
                    mainHandler.removeCallbacks(pollRunnable)
                }
                renderAll()
            }
        }
    }

    private fun renderAll() {
        val session = currentSession ?: return
        val pb = currentPlaybackSession ?: PlaybackSession.fromSession(session, disconnected = clientDisconnected)
        renderDeviceInfoSection(pb)
        renderPlaybackSection(pb)
    }

    private fun renderDeviceInfoSection(pb: PlaybackSession) {
        deviceInfoContainer.removeAllViews()
        deviceInfoContainer.addView(buildSectionTitleWithStatus("DEVICE INFO", "").first)

        val panel = createCardPanel()
        val clientLabel = if (pb.applicationVersion != "Unknown") {
            "${pb.clientName} ${pb.applicationVersion}"
        } else {
            pb.clientName
        }

        val statusColor = when (pb.connectionState) {
            "Playing" -> PlaybackSession.COLOR_DIRECT_PLAY
            "Paused" -> PlaybackSession.COLOR_TRANSCODING
            "Disconnected" -> 0xFFF43F5E.toInt()
            else -> PlaybackSession.COLOR_MUTED
        }

        addRow(panel, "Device Name", pb.deviceName, isFirst = true)
        addRow(panel, "Device Type", pb.deviceType)
        addRow(panel, "Client", clientLabel)
        addRow(panel, "User", pb.userName)
        addRow(panel, "Connection", pb.connectionType)
        addRow(panel, "IP Address", pb.ipAddress)
        addRow(panel, "Status", pb.connectionState, valueColor = statusColor)
        deviceInfoContainer.addView(panel)
    }

    private fun renderPlaybackSection(pb: PlaybackSession) {
        playbackContainer.removeAllViews()
        val metaText = when {
            staleFromCache -> "Cached"
            fetchedAtMs > 0L -> formatClock(fetchedAtMs)
            else -> ""
        }
        val (hdr, statusTv) = buildSectionTitleWithStatus("PLAYBACK & TRANSCODING", metaText)
        headerStatusTv = statusTv
        playbackContainer.addView(hdr)

        val panel = createCardPanel()

        if (staleFromCache) {
            panel.addView(TextView(this).apply {
                text = "Connection issue: showing last available playback telemetry."
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(0xFFF59E0B.toInt())
                setPadding(0, 0, 0, dp(8))
            })
        }

        if (!pb.hasActivePlayback) {
            val pillColor = if (clientDisconnected) 0xFFF43F5E.toInt() else UiStyle.COLOR_MUTED_TEXT
            panel.addView(buildTitlePillRow("Nothing Playing", pb.connectionState, pillColor))
            panel.addView(TextView(this).apply {
                text = if (clientDisconnected) {
                    "This device is no longer connected."
                } else {
                    "No active media stream on this device."
                }
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, dp(6), 0, dp(2))
            })
            playbackContainer.addView(panel)
            return
        }

        val modeColor = pb.overallMode.colorHex
        panel.addView(buildTitlePillRow(pb.mediaTitle, pb.overallMode.label, modeColor))
        addProgressBlock(panel, pb)

        if (pb.overallMode == PlaybackSession.PlaybackMode.TRANSCODING || pb.transcodeReasons.isNotEmpty()) {
            addSubheader(panel, if (pb.overallMode == PlaybackSession.PlaybackMode.DIRECT_STREAM) "WHY REMUXING" else "WHY TRANSCODING")
            pb.conversionSummaryColored()?.let { conv ->
                panel.addView(TextView(this).apply {
                    text = conv
                    textSize = 11f
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setPadding(0, dp(2), 0, dp(6))
                })
            }
            if (pb.transcodeReasons.isNotEmpty()) {
                for (reason in pb.transcodeReasons) {
                    panel.addView(TextView(this).apply {
                        text = "• $reason"
                        textSize = 11.5f
                        setTextColor(PlaybackSession.COLOR_TRANSCODING)
                        setPadding(0, dp(2), 0, dp(2))
                    })
                }
            } else {
                addRow(panel, "Reason", "Not reported by Jellyfin", isFirst = true)
            }
        }

        // Stream pipeline modes
        addSubheader(panel, "STREAMS")
        addRow(panel, "Overall Mode", pb.overallMode.label, isFirst = true, valueColor = modeColor)
        addRow(panel, "Video", pb.videoMode.label, valueColor = streamModeColor(pb.videoMode))
        addRow(panel, "Audio", pb.audioMode.label, valueColor = streamModeColor(pb.audioMode))
        addRow(panel, "Subtitle", pb.subtitleMode.label, valueColor = subtitleModeColor(pb.subtitleMode))

        // Video diagnostics
        addSubheader(panel, "VIDEO")
        addRow(panel, "Container", pb.sourceVideo.container, isFirst = true)
        addRow(
            panel,
            "Source Codec",
            pb.sourceVideo.codec,
            valueColor = if (pb.sourceVideo.codec != "Unknown") PlaybackSession.COLOR_VIDEO else null
        )
        addRow(
            panel,
            "Resolution",
            pb.sourceVideo.resolution,
            valueColor = if (pb.sourceVideo.resolution != "Unknown") PlaybackSession.COLOR_RES else null
        )
        addRow(
            panel,
            "Aspect Ratio",
            pb.sourceVideo.aspectRatio,
            valueColor = if (pb.sourceVideo.aspectRatio != "Unknown") PlaybackSession.COLOR_RES else null
        )
        addRow(panel, "Bitrate", pb.sourceVideo.bitrate)
        addRow(panel, "Frame Rate", pb.sourceVideo.frameRate)
        addRow(panel, "Bit Depth", pb.sourceVideo.bitDepth)
        addRow(
            panel,
            "HDR Format",
            pb.sourceVideo.hdrFormat,
            valueColor = when {
                pb.sourceVideo.hdrFormat == "Unknown" -> null
                pb.sourceVideo.hdrFormat == "SDR" -> PlaybackSession.COLOR_SDR
                else -> PlaybackSession.COLOR_HDR
            }
        )
        pb.outputVideo?.let { ov ->
            addRow(panel, "Output Codec", ov.codec, valueColor = PlaybackSession.COLOR_TRANSCODING)
            addRow(panel, "Output Resolution", ov.resolution)
            addRow(panel, "Output Bitrate", ov.bitrate)
            ov.hdrConversionLabel?.let { hdrConv ->
                addRow(panel, "HDR Output", hdrConv, valueColor = if (hdrConv.contains("SDR")) PlaybackSession.COLOR_HDR else PlaybackSession.COLOR_TRANSCODING)
            }
            addRow(panel, "Encoding", ov.encodingMode)
            ov.transcodeProgress?.let { addRow(panel, "Transcode Progress", it) }
        }

        // Audio diagnostics
        addSubheader(panel, "AUDIO")
        addRow(
            panel,
            "Source Codec",
            pb.sourceAudio.codec,
            isFirst = true,
            valueColor = if (pb.sourceAudio.codec != "Unknown") PlaybackSession.COLOR_AUDIO else null
        )
        addRow(
            panel,
            "Channels",
            pb.sourceAudio.channelsLabel,
            valueColor = if (pb.sourceAudio.channelsLabel != "Unknown") PlaybackSession.COLOR_AUDIO else null
        )
        addRow(panel, "Bitrate", pb.sourceAudio.bitrate)
        addRow(panel, "Selected Track", pb.sourceAudio.trackLabel)
        addRow(panel, "Language", pb.sourceAudio.language)
        addRow(
            panel,
            "Dolby Atmos",
            if (pb.sourceAudio.dolbyAtmosExplicit) "Reported" else "Not reported",
            valueColor = if (pb.sourceAudio.dolbyAtmosExplicit) PlaybackSession.COLOR_AUDIO else null
        )
        pb.outputAudio?.let { oa ->
            addRow(panel, "Output Codec", oa.codec, valueColor = PlaybackSession.COLOR_TRANSCODING)
            addRow(panel, "Output Channels", oa.channelsLabel)
            addRow(panel, "Output Bitrate", oa.bitrate)
        }

        // Subtitle diagnostics
        addSubheader(panel, "SUBTITLES")
        addRow(panel, "Selected Track", pb.subtitle.trackLabel, isFirst = true)
        addRow(
            panel,
            "Format",
            pb.subtitle.format,
            valueColor = if (pb.subtitle.format != "None" && pb.subtitle.format != "Unknown") subtitleModeColor(pb.subtitle.mode) else null
        )
        addRow(panel, "Language", pb.subtitle.language)
        addRow(panel, "Source", pb.subtitle.sourceKind)
        addRow(panel, "Delivery", pb.subtitle.mode.label, valueColor = subtitleModeColor(pb.subtitle.mode))

        // Hardware acceleration & transcode reasons
        addSubheader(panel, "HARDWARE ACCELERATION")
        val enabledStr = when (pb.hardwareAccel.enabled) {
            true -> "Enabled"
            false -> "Disabled (Software)"
            null -> pb.hardwareAccel.backend
        }
        addRow(panel, "HW Acceleration", enabledStr, isFirst = true)
        addRow(panel, "Backend", pb.hardwareAccel.backend)
        addRow(panel, "Decoder", pb.hardwareAccel.decoder)
        addRow(panel, "Encoder", pb.hardwareAccel.encoder)
        pb.transcodingProgressLabel?.let { addRow(panel, "Transcode Progress", it) }
        addRow(
            panel,
            "Transcode Reason",
            if (pb.transcodeReasons.isNotEmpty()) pb.transcodeReasons.joinToString("; ") else "None"
        )

        playbackContainer.addView(panel)

        if (isAdminUser && currentSession != null && !clientDisconnected) {
            val termBtn = UiStyle.createActionButton(
                this,
                "TERMINATE SESSION",
                0xFF3F1D24.toInt(),
                0xFFF43F5E.toInt()
            ).apply {
                setOnClickListener { confirmTerminate(currentSession!!) }
            }
            playbackContainer.addView(termBtn, LinearLayout.LayoutParams(-1, dp(40)).apply {
                topMargin = dp(12)
            })
        }
    }

    private fun buildSectionTitleWithStatus(title: String, meta: String): Pair<View, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        row.addView(TextView(this).apply {
            text = title
            textSize = 11f
            letterSpacing = 0.1f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        val statusTv = TextView(this).apply {
            text = meta
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        }
        row.addView(statusTv)
        return row to statusTv
    }

    private fun createCardPanel(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
    }

    private fun buildTitlePillRow(title: String, pillText: String, pillColor: Int): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(4))
        }
        row.addView(TextView(this).apply {
            text = title
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(10) })

        row.addView(TextView(this).apply {
            text = pillText.uppercase(Locale.ROOT)
            textSize = 9f
            letterSpacing = 0.06f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(pillColor)
        })
        return row
    }

    private fun addProgressBlock(container: LinearLayout, pb: PlaybackSession) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val itemKey = "${pb.sessionId}:${pb.mediaTitle}"
        if (liveAnchorItemKey == itemKey && !liveIsPaused && !pb.isPaused) {
            val prevElapsedMs = (nowMs - liveAnchorElapsedMs).coerceAtLeast(0L)
            val predicted = liveAnchorTicks +
                (prevElapsedMs * (HomeJellyfinFormatter.TICKS_PER_SECOND / 1000L))
            if (kotlin.math.abs(pb.positionTicks - predicted) > 3L * HomeJellyfinFormatter.TICKS_PER_SECOND) {
                liveAnchorTicks = pb.positionTicks
                liveAnchorElapsedMs = nowMs
            } else if (prevElapsedMs >= 15_000L) {
                liveAnchorTicks = maxOf(pb.positionTicks, predicted)
                liveAnchorElapsedMs = nowMs
            }
        } else {
            liveAnchorItemKey = itemKey
            liveAnchorTicks = pb.positionTicks
            liveAnchorElapsedMs = nowMs
        }
        liveDurationTicks = pb.durationTicks
        liveIsPaused = pb.isPaused

        livePosTv = TextView(this).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, dp(4), 0, dp(2))
        }
        container.addView(livePosTv)

        liveRemTv = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, 0, 0, dp(6))
            visibility = if (pb.durationTicks != null && pb.durationTicks > 0L) View.VISIBLE else View.GONE
        }
        container.addView(liveRemTv)

        liveProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(pb.overallMode.colorHex)
            progressBackgroundTintList = ColorStateList.valueOf(0xFF27272A.toInt())
        }
        container.addView(liveProgressBar, LinearLayout.LayoutParams(-1, dp(3)).apply { bottomMargin = dp(8) })
        updateLiveProgressViews()
        mainHandler.removeCallbacks(playbackTickerRunnable)
        if (!liveIsPaused && !clientDisconnected) {
            mainHandler.postDelayed(playbackTickerRunnable, 1000L)
        }
    }

    private fun updateLiveProgressViews() {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val rawTicks = if (liveIsPaused) {
            liveAnchorTicks
        } else {
            liveAnchorTicks + ((nowMs - liveAnchorElapsedMs).coerceAtLeast(0L) * (HomeJellyfinFormatter.TICKS_PER_SECOND / 1000L))
        }
        val total = liveDurationTicks
        val capped = if (total != null && total > 0L) rawTicks.coerceIn(0L, total) else rawTicks.coerceAtLeast(0L)
        val durLabel = if (total != null && total > 0L) HomeJellyfinFormatter.formatTicksHms(total) else "Unknown"
        val permille = HomeJellyfinFormatter.formatProgressPermille(capped, total)
        val pct = (permille / 10).coerceIn(0, 100)
        livePosTv?.text = "${HomeJellyfinFormatter.formatTicksHms(capped)} / $durLabel  ($pct%)"
        if (total != null && total > 0L) {
            liveRemTv?.visibility = View.VISIBLE
            liveRemTv?.text = "Remaining: ${HomeJellyfinFormatter.formatTicksHms((total - capped).coerceAtLeast(0L))}"
        } else {
            liveRemTv?.visibility = View.GONE
        }
        liveProgressBar?.progress = permille
    }

    private fun addSubheader(container: LinearLayout, title: String) {
        container.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        })
        container.addView(TextView(this).apply {
            text = title
            textSize = 10f
            letterSpacing = 0.1f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, 0, 0, dp(4))
        })
    }

    private fun addRow(
        container: LinearLayout,
        label: String,
        value: String,
        isFirst: Boolean = false,
        valueColor: Int? = null
    ) {
        if (!isFirst) {
            container.addView(UiStyle.createHairlineDivider(this))
        }
        val muted = value == "Unknown" || value == "None" || value == "Not reported" || value == "Not applicable"
        val resolvedColor = valueColor ?: if (muted) UiStyle.COLOR_MUTED_TEXT else UiStyle.COLOR_PRIMARY_TEXT
        container.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))

            addView(TextView(this@DeviceDetailActivity).apply {
                text = label
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 0.44f).apply { rightMargin = dp(8) })

            addView(TextView(this@DeviceDetailActivity).apply {
                text = value
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(resolvedColor)
                gravity = Gravity.END
            }, LinearLayout.LayoutParams(0, -2, 0.56f))
        })
    }

    private fun streamModeColor(mode: PlaybackSession.StreamMode): Int {
        return when (mode) {
            PlaybackSession.StreamMode.DIRECT_PLAY -> PlaybackSession.COLOR_DIRECT_PLAY
            PlaybackSession.StreamMode.DIRECT_STREAM -> PlaybackSession.COLOR_DIRECT_STREAM
            PlaybackSession.StreamMode.TRANSCODING -> PlaybackSession.COLOR_TRANSCODING
            else -> PlaybackSession.COLOR_MUTED
        }
    }

    private fun subtitleModeColor(mode: PlaybackSession.SubtitleMode): Int {
        return when (mode) {
            PlaybackSession.SubtitleMode.DIRECT -> PlaybackSession.COLOR_SUB_DIRECT
            PlaybackSession.SubtitleMode.TRANSCODING,
            PlaybackSession.SubtitleMode.BURNED_IN -> PlaybackSession.COLOR_SUB_BURN
            else -> PlaybackSession.COLOR_MUTED
        }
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

    private fun formatClock(epochMs: Long): String {
        return try {
            SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(epochMs))
        } catch (_: Throwable) {
            ""
        }
    }

    private fun dp(value: Int): Int = UiStyle.dp(this, value)

    override fun onDestroy() {
        mainHandler.removeCallbacks(pollRunnable)
        super.onDestroy()
        playbackExecutor.shutdownNow()
    }
}
