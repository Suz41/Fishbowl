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
import com.fishbowl.app.ui.UiStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Simple Connected Device view showing only:
 * 1. Basic Jellyfin session device info
 * 2. Active playback info, playback codecs, and transcoding details
 *
 * Performs zero device hardware probing, zero codec catalog inference, and zero LAN listeners.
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
    private var currentConn: ConnectionSessionInfo? = null
    private var currentPlayback: PlaybackCompatibilityReport? = null
    private var currentJfPlayback: JellyfinPlaybackInfo? = null
    private var isAdminUser = false
    private var clientDisconnected = false
    private var staleFromCache = false

    private lateinit var deviceInfoContainer: LinearLayout
    private lateinit var playbackContainer: LinearLayout
    private var headerStatusTv: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()

        val initialJson = intent.getStringExtra(EXTRA_SESSION_JSON)
        currentSession = JellyfinApiClient.parseSessionInfoJsonString(initialJson)

        setContentView(buildRootView())

        val initial = currentSession ?: return
        currentConn = DeviceCapabilityAnalyzer.buildConnectionInfo(initial)
        currentPlayback = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(initial)
        currentJfPlayback = JellyfinPlaybackDetector.detectFromSession(initial)
        renderAll()

        refreshSession(initial)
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
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = UiStyle.borderedRoundedDrawable(
                    UiStyle.COLOR_SURFACE_ELEVATED,
                    UiStyle.borderColor(),
                    dp(1),
                    dp(6)
                )
                setOnClickListener {
                    currentSession?.let { refreshSession(it) }
                }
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

            val conn: ConnectionSessionInfo
            val pb: PlaybackCompatibilityReport?
            val jfPb: JellyfinPlaybackInfo
            val isStale: Boolean

            if (!sessionsCallSucceeded) {
                isStale = true
                conn = currentConn ?: DeviceCapabilityAnalyzer.buildConnectionInfo(baseSession)
                val cached = DeviceCapabilityStore.loadLastJellyfinPlaybackInfo(this, deviceId)
                    ?: currentJfPlayback
                jfPb = (cached ?: JellyfinPlaybackDetector.detectFromSession(baseSession)).copy(
                    staleFromCache = true
                )
                pb = currentPlayback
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
                conn = DeviceCapabilityAnalyzer.buildConnectionInfo(session, disconnected = disconnected)
                pb = if (disconnected) {
                    PlaybackCompatibilityReport(
                        hasActivePlayback = false,
                        playbackStatus = "Disconnected",
                        verdictLabel = "Nothing Playing",
                        explanation = "This device is no longer connected."
                    )
                } else {
                    DeviceCapabilityAnalyzer.analyzeCurrentPlayback(
                        session = session,
                        nowPlayingStreamsOverride = streamsOverride,
                        nowPlayingContainerOverride = containerOverride
                    )
                }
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
                if (sessionsCallSucceeded) currentSession = session
                currentConn = conn
                currentPlayback = pb
                currentJfPlayback = jfPb
                isAdminUser = admin
                clientDisconnected = disconnected
                staleFromCache = isStale
                renderAll()
            }
        }
    }

    private fun renderAll() {
        val session = currentSession ?: return
        val conn = currentConn ?: DeviceCapabilityAnalyzer.buildConnectionInfo(session)
        val jfPb = currentJfPlayback ?: JellyfinPlaybackDetector.detectFromSession(session)
        renderDeviceInfoSection(session, conn)
        renderPlaybackSection(currentPlayback, jfPb)
    }

    private fun renderDeviceInfoSection(
        session: JellyfinApiClient.SessionInfo,
        conn: ConnectionSessionInfo
    ) {
        deviceInfoContainer.removeAllViews()
        deviceInfoContainer.addView(buildSectionTitle("DEVICE INFO", null))

        val panel = createCardPanel()
        val clientLabel = listOfNotNull(
            session.client.takeIf { it.isNotBlank() },
            session.applicationVersion?.takeIf { it.isNotBlank() }
        ).joinToString(" ").ifBlank { "Unknown" }

        val statusColor = when (conn.connectionStatus) {
            "Playing" -> UiStyle.COLOR_SUCCESS
            "Paused" -> UiStyle.COLOR_WARNING
            "Disconnected" -> UiStyle.COLOR_DANGER
            else -> UiStyle.COLOR_PRIMARY_TEXT
        }

        addRow(panel, "Device Name", session.deviceName.ifBlank { "Unknown" }, isFirst = true)
        addRow(panel, "Client", clientLabel)
        addRow(panel, "User", conn.userName)
        addRow(panel, "Connection", conn.connectionType)
        addRow(panel, "IP Address", conn.ipAddress)
        addRow(panel, "Status", conn.connectionStatus, valueColor = statusColor)
        addRow(panel, "Last Activity", conn.lastActivityLabel)
        deviceInfoContainer.addView(panel)
    }

    private fun renderPlaybackSection(
        pb: PlaybackCompatibilityReport?,
        jfPb: JellyfinPlaybackInfo
    ) {
        playbackContainer.removeAllViews()
        val metaText = when {
            staleFromCache -> "Cached"
            jfPb.fetchedAtMs > 0L -> formatClock(jfPb.fetchedAtMs)
            else -> ""
        }
        val (hdr, statusTv) = buildSectionTitleWithStatus("PLAYBACK & TRANSCODING", metaText)
        headerStatusTv = statusTv
        playbackContainer.addView(hdr)

        val panel = createCardPanel()

        if (staleFromCache) {
            panel.addView(TextView(this).apply {
                text = "Connection issue: showing last saved playback info."
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_WARNING)
                setPadding(0, 0, 0, dp(8))
            })
        }

        val useCachedJfOnly = staleFromCache && jfPb.hasActivePlayback && (pb == null || !pb.hasActivePlayback)
        val hasPlayback = if (useCachedJfOnly) jfPb.hasActivePlayback else (pb?.hasActivePlayback == true)

        if (!hasPlayback) {
            val stateLabel = if (clientDisconnected) "Disconnected" else (pb?.playbackStatus ?: jfPb.playbackState)
            val pillColor = if (clientDisconnected) UiStyle.COLOR_DANGER else UiStyle.COLOR_SECONDARY_TEXT
            panel.addView(buildTitlePillRow("Nothing Playing", stateLabel, pillColor))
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
        } else if (useCachedJfOnly) {
            val pillColor = if (jfPb.playbackState.equals("Paused", ignoreCase = true)) {
                UiStyle.COLOR_WARNING
            } else {
                UiStyle.COLOR_SUCCESS
            }
            panel.addView(buildTitlePillRow(jfPb.mediaTitle, jfPb.playbackState, pillColor))
            addProgressBlock(panel, jfPb.playbackPosition, jfPb.playbackDuration, jfPb.progressPermille)

            addRow(panel, "Playback Method", jfPb.playMethod, valueColor = playMethodColor(jfPb.playMethod))
            addRow(panel, "Container", cleanUnknown(jfPb.sourceContainer))
            addRow(panel, "Video Codec", cleanUnknown(jfPb.videoCodec))
            addRow(panel, "Source Resolution", cleanUnknown(jfPb.sourceVideoResolution))
            addRow(panel, "Output Resolution", cleanUnknown(jfPb.actualOutputResolution))
            addRow(panel, "HDR Format", cleanUnknown(jfPb.mediaHdrFormat))
            addRow(panel, "Audio", cleanUnknown(jfPb.audioCodecAndChannels))
            addRow(panel, "Subtitle Track", cleanUnknown(jfPb.selectedSubtitleTrack))
            addRow(panel, "Subtitle Format", cleanUnknown(jfPb.subtitleFormat))

            addTranscodingSubheader(panel)
            jfPb.transcodingProgress?.takeIf { it.isNotBlank() }?.let {
                addRow(panel, "Transcoding Progress", it)
            }
            addRow(panel, "Transcoding Reason", jfPb.transcodingReason.ifBlank { "None" })
        } else if (pb != null) {
            val pillColor = if (pb.playbackStatus.equals("Paused", ignoreCase = true)) {
                UiStyle.COLOR_WARNING
            } else {
                UiStyle.COLOR_SUCCESS
            }
            panel.addView(buildTitlePillRow(pb.mediaTitle ?: jfPb.mediaTitle, pb.playbackStatus, pillColor))
            addProgressBlock(panel, pb.playbackPosition, pb.playbackDuration, pb.playbackProgressPermille)

            val bitDepthAndHdr = formatBitDepthAndHdr(pb.sourceBitDepth, pb.sourceHdrFormat)
            val reasonText = when {
                pb.transcodeReasons.isNotEmpty() -> pb.transcodeReasons.joinToString("; ")
                jfPb.transcodingReason.isNotBlank() && jfPb.transcodingReason != "None" -> jfPb.transcodingReason
                else -> "None"
            }

            addRow(panel, "Playback Method", pb.playMethod, valueColor = playMethodColor(pb.playMethod))
            addRow(panel, "Container", cleanUnknown(pb.sourceContainer))
            addRow(panel, "Video Codec", cleanUnknown(pb.sourceVideoCodec))
            addRow(panel, "Source Resolution", cleanUnknown(pb.sourceResolution))
            addRow(panel, "Output Resolution", cleanUnknown(jfPb.actualOutputResolution))
            addRow(panel, "Video Bitrate", cleanUnknown(pb.sourceVideoBitrate))
            addRow(panel, "Frame Rate", cleanUnknown(pb.sourceFrameRate))
            addRow(panel, "Bit Depth / HDR", bitDepthAndHdr)
            addRow(panel, "Audio Codec", cleanUnknown(pb.sourceAudioCodec))
            addRow(panel, "Audio Channels", cleanUnknown(pb.sourceAudioChannels))
            addRow(panel, "Audio Bitrate", cleanUnknown(pb.sourceAudioBitrate))
            addRow(panel, "Subtitle Track", cleanUnknown(pb.selectedSubtitleTrack))
            addRow(panel, "Subtitle Format", cleanUnknown(pb.sourceSubtitleFormat))

            addTranscodingSubheader(panel)
            val verdictColor = when (pb.verdictStatus) {
                CapabilityStatus.SUPPORTED -> UiStyle.COLOR_SUCCESS
                CapabilityStatus.PARTIAL -> UiStyle.COLOR_WARNING
                else -> UiStyle.COLOR_PRIMARY_TEXT
            }
            addRow(panel, "Stream Verdict", pb.verdictLabel, valueColor = verdictColor)
            addRow(panel, "Video Pipeline", cleanUnknown(pb.videoAction))
            addRow(panel, "Audio Pipeline", cleanUnknown(pb.audioAction))
            addRow(panel, "Subtitle Pipeline", cleanUnknown(pb.subtitleAction))
            pb.hardwareAccel?.takeIf { it.isNotBlank() }?.let {
                addRow(panel, "HW Acceleration", it)
            }
            pb.transcodingProgress?.takeIf { it.isNotBlank() }?.let {
                addRow(panel, "Transcoding Progress", it)
            }
            pb.transcodeOutputSummary?.takeIf { it.isNotBlank() }?.let {
                addRow(panel, "Transcode Output", it)
            }
            addRow(panel, "Transcoding Reason", reasonText)
        }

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

    private fun buildSectionTitle(title: String, meta: String?): View {
        return buildSectionTitleWithStatus(title, meta ?: "").first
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
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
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
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_CARD,
                UiStyle.borderColor(),
                dp(1),
                dp(10)
            )
            setPadding(dp(14), dp(10), dp(14), dp(12))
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
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(10) })

        row.addView(TextView(this).apply {
            text = pillText.uppercase(Locale.ROOT)
            textSize = 9f
            letterSpacing = 0.06f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(pillColor)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.colorWithAlpha(pillColor, 28),
                UiStyle.colorWithAlpha(pillColor, 90),
                dp(1),
                dp(6)
            )
        })
        return row
    }

    private fun addProgressBlock(container: LinearLayout, position: String, duration: String, permille: Int) {
        container.addView(TextView(this).apply {
            text = "$position / $duration"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, dp(4), 0, dp(4))
        })
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = permille.coerceIn(0, 1000)
            progressTintList = ColorStateList.valueOf(UiStyle.COLOR_SUCCESS)
            progressBackgroundTintList = ColorStateList.valueOf(UiStyle.borderColor())
        }
        container.addView(bar, LinearLayout.LayoutParams(-1, dp(5)).apply { bottomMargin = dp(8) })
    }

    private fun addTranscodingSubheader(container: LinearLayout) {
        container.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
                topMargin = dp(6)
                bottomMargin = dp(8)
            }
        })
        container.addView(TextView(this).apply {
            text = "TRANSCODING"
            textSize = 10f
            letterSpacing = 0.1f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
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
        val resolvedColor = valueColor ?: if (value == "Unknown" || value == "None") {
            UiStyle.COLOR_MUTED_TEXT
        } else {
            UiStyle.COLOR_PRIMARY_TEXT
        }
        container.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(7))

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

    private fun playMethodColor(method: String): Int {
        return when {
            method.contains("Direct", ignoreCase = true) -> UiStyle.COLOR_SUCCESS
            method.contains("Transcod", ignoreCase = true) -> UiStyle.COLOR_WARNING
            else -> UiStyle.COLOR_PRIMARY_TEXT
        }
    }

    private fun formatBitDepthAndHdr(bitDepth: String, hdr: String): String {
        val parts = listOfNotNull(
            bitDepth.takeIf { it.isNotBlank() && it != "Unknown" },
            hdr.takeIf { it.isNotBlank() && it != "Unknown" }
        )
        return if (parts.isEmpty()) "Unknown" else parts.joinToString(" · ")
    }

    private fun cleanUnknown(value: String): String {
        return if (value.isBlank() || value == "Not exposed by device API") "Unknown" else value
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
        super.onDestroy()
        playbackExecutor.shutdownNow()
    }
}
