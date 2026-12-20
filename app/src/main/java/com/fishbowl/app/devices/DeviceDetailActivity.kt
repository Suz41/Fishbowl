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
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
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
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Dedicated Connected Device Capability & Playback Compatibility Detail Screen.
 * Preserves Fishbowl's pure-black OLED visual language with 8 compact expandable sections,
 * explicit status labels, data provenance, optional manual spec confirmation for external
 * TVs/clients, and admin-only session termination.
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
    private val detailExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-device-detail").apply { isDaemon = true }
    }

    private var currentSession: JellyfinApiClient.SessionInfo? = null
    private var currentReport: DeviceCapabilityReport? = null
    private var isAdminUser = false
    private var clientDisconnected = false

    private lateinit var contentContainer: LinearLayout
    private lateinit var statusLineTv: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()

        val initialJson = intent.getStringExtra(EXTRA_SESSION_JSON)
        currentSession = JellyfinApiClient.parseSessionInfoJsonString(initialJson)

        setContentView(buildRootView())

        val initial = currentSession
        if (initial == null) {
            statusLineTv.text = "Session details unavailable."
            return
        }

        // Show cached report immediately if identity + version + session match.
        val idKey = DeviceCapabilityAnalyzer.buildIdentityKey(initial)
        val cached = DeviceCapabilityStore.getCachedReport(idKey, initial.applicationVersion ?: "Unknown", initial.id)
        if (cached != null) {
            currentReport = cached
            renderReport(cached)
        }
        loadAndAnalyze(initial, forceRefresh = false)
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
        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(36))
        }
        statusLineTv = TextView(this).apply {
            text = "Analyzing device capabilities..."
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, dp(4), 0, dp(10))
        }
        contentContainer.addView(statusLineTv)

        scroll.addView(contentContainer)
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
            text = "DEVICE CAPABILITIES"
            textSize = 13f
            letterSpacing = 0.1f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        val refreshBtn = TextView(this).apply {
            text = "REFRESH"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.borderColor(), dp(1), dp(6))
            setOnClickListener {
                currentSession?.let { loadAndAnalyze(it, forceRefresh = true) }
            }
        }
        row.addView(refreshBtn)
        wrap.addView(row)
        wrap.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10) }
        })
        return wrap
    }

    private fun loadAndAnalyze(baseSession: JellyfinApiClient.SessionInfo, forceRefresh: Boolean) {
        statusLineTv.text = "Refreshing session telemetry..."
        detailExecutor.execute {
            val admin = try {
                JellyfinApiClient.isCurrentUserAdmin(this)
            } catch (_: Throwable) {
                false
            }
            var session = baseSession
            var disconnected = false

            // Pull live session snapshot so TranscodingInfo and NowPlayingItem streams are fresh.
            try {
                val liveSessions = JellyfinApiClient.getSessions(this)
                if (liveSessions.success && liveSessions.data != null) {
                    val found = liveSessions.data.firstOrNull { it.id == baseSession.id }
                        ?: liveSessions.data.firstOrNull { it.deviceId.isNotBlank() && it.deviceId == baseSession.deviceId }
                    if (found != null) {
                        session = found
                    } else {
                        disconnected = true
                    }
                }
            } catch (_: Throwable) {}

            // Enrich NowPlaying streams if /Sessions omitted MediaStreams.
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

            val isLocal = AndroidLocalDeviceInspector.isSessionLocalFishbowlAndroid(session)
            val localSnapshot = if (isLocal) AndroidLocalDeviceInspector.getOrInspect(this) else null
            if (!disconnected && session.nowPlaying != null) {
                val obsSession = if (streamsOverride != null) {
                    session.copy(
                        nowPlaying = session.nowPlaying!!.copy(
                            container = containerOverride ?: session.nowPlaying!!.container,
                            mediaStreams = streamsOverride
                        )
                    )
                } else {
                    session
                }
                DeviceCapabilityStore.recordPlaybackObservation(this, obsSession)
            }
            val observedCaps = DeviceCapabilityStore.loadObservedCapabilities(this, session.deviceId, session.applicationVersion)
            val cleanIp = com.fishbowl.app.ui.HomeJellyfinFormatter.formatCleanIp(session.remoteEndPoint)
            val cachedLanProbe = DeviceCapabilityStore.loadLanProbeResult(this, session.deviceId)
                ?: cleanIp?.let { DeviceCapabilityStore.loadLanProbeResult(this, it) }
            val userSpecs = DeviceCapabilityStore.loadUserConfirmedSpecs(this, session.deviceId)

            val idKey = DeviceCapabilityAnalyzer.buildIdentityKey(session)
            if (forceRefresh) {
                DeviceCapabilityStore.invalidateDevice(idKey)
            }

            val report = DeviceCapabilityAnalyzer.analyze(
                session = session,
                isLocalFishbowlHost = isLocal,
                localSnapshot = localSnapshot,
                userSpecs = userSpecs,
                nowPlayingStreamsOverride = streamsOverride,
                nowPlayingContainerOverride = containerOverride,
                observedCaps = observedCaps,
                lanProbe = cachedLanProbe
            )
            DeviceCapabilityStore.putCachedReport(report)

            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                currentSession = session
                currentReport = report
                isAdminUser = admin
                clientDisconnected = disconnected
                renderReport(report)
            }

            // Automatically run native LAN/TV probe in parallel (SSDP/DLNA, Tizen, Cast, Roku)
            // so hardware display & codec details appear automatically with zero tester buttons.
            if (!isLocal && cleanIp != null && NativeDisplayProbeEngine.isAllowedLanTargetIp(cleanIp)) {
                val lanRes = NativeDisplayProbeEngine.probeDeviceByIpAuto(cleanIp)
                if (lanRes.protocolSources.isNotEmpty()) {
                    DeviceCapabilityStore.saveLanProbeResult(this, session.deviceId, lanRes)
                    DeviceCapabilityStore.saveLanProbeResult(this, cleanIp, lanRes)
                    val enriched = DeviceCapabilityAnalyzer.analyze(
                        session = session,
                        isLocalFishbowlHost = false,
                        localSnapshot = null,
                        userSpecs = userSpecs,
                        nowPlayingStreamsOverride = streamsOverride,
                        nowPlayingContainerOverride = containerOverride,
                        observedCaps = observedCaps,
                        lanProbe = lanRes
                    )
                    DeviceCapabilityStore.putCachedReport(enriched)
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            currentReport = enriched
                            renderReport(enriched)
                        }
                    }
                }
            }
        }
    }

    private fun renderReport(report: DeviceCapabilityReport) {
        contentContainer.removeAllViews()

        // Summary header card
        val summaryCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.cardDrawable(this@DeviceDetailActivity, UiStyle.COLOR_CARD, 12)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) }
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = report.identity.deviceName
            textSize = 15.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(8) })

        val statusLabel = if (clientDisconnected) "Disconnected" else report.identity.connectionStatus
        val statusColor = when {
            clientDisconnected -> UiStyle.COLOR_DANGER
            statusLabel.startsWith("Playing") -> UiStyle.COLOR_SUCCESS
            statusLabel.startsWith("Paused") -> UiStyle.COLOR_WARNING
            else -> UiStyle.COLOR_SECONDARY_TEXT
        }
        titleRow.addView(badgePill(statusLabel, statusColor))
        summaryCard.addView(titleRow)

        summaryCard.addView(TextView(this).apply {
            text = "${report.identity.clientName} (${report.identity.clientVersion}) · ${report.identity.category}"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, dp(4), 0, 0)
        })
        summaryCard.addView(TextView(this).apply {
            text = "Sources: ${report.sourcesUsed.joinToString(" · ")}"
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, dp(6), 0, 0)
        })
        summaryCard.addView(TextView(this).apply {
            text = report.limitationsNote
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, dp(4), 0, 0)
        })

        if (!report.identity.isLocalFishbowlHost) {
            val editBtn = UiStyle.createActionButton(this, "CONFIRM EXTERNAL DEVICE SPECS", 0xFF18181B.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
                setOnClickListener { showManualSpecsDialog(report) }
            }
            summaryCard.addView(editBtn, LinearLayout.LayoutParams(-1, dp(36)).apply { topMargin = dp(10) })
        }
        contentContainer.addView(summaryCard)

        // 1. Device Information
        val deviceInfoBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        addSpec(deviceInfoBody, "Device Name", report.identity.deviceName)
        addSpec(deviceInfoBody, "Manufacturer", report.identity.manufacturer)
        addSpec(deviceInfoBody, "Model", report.identity.model)
        addSpec(deviceInfoBody, "Category", report.identity.category)
        addSpec(deviceInfoBody, "Operating System", report.identity.osName)
        addSpec(deviceInfoBody, "OS Version", report.identity.osVersion)
        report.identity.decodedRuntime?.let { addSpec(deviceInfoBody, "Browser / Runtime", it) }
        addSpec(deviceInfoBody, "Jellyfin Client", report.identity.clientName)
        addSpec(deviceInfoBody, "Client Version", report.identity.clientVersion)
        addSpec(deviceInfoBody, "Device ID", report.identity.deviceId)
        addSpec(deviceInfoBody, "User Account", report.identity.userName)
        addSpec(deviceInfoBody, "Playable Types", report.playableMediaTypes.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "Unknown")
        addSpec(deviceInfoBody, "Remote Control", if (report.supportsRemoteControl) "Supported" else "Not reported")
        contentContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Device Information", "${report.identity.category} · ${report.identity.osName}", deviceInfoBody, true)
        )

        // 2. Video Decoding
        val videoBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val videoDirect = report.videoCodecs.count {
            (it.status == CapabilityStatus.SUPPORTED || it.status == CapabilityStatus.CURRENTLY_USED) &&
                it.provenance != DataProvenance.INFERRED
        }
        val videoInferred = report.videoCodecs.count {
            it.status == CapabilityStatus.SUPPORTED && it.provenance == DataProvenance.INFERRED
        }
        val videoSubtitle = when {
            videoDirect > 0 && videoInferred > 0 -> "$videoDirect verified · $videoInferred inferred of ${report.videoCodecs.size}"
            videoDirect > 0 -> "$videoDirect verified / active of ${report.videoCodecs.size} codecs"
            videoInferred > 0 -> "$videoInferred inferred (baseline) of ${report.videoCodecs.size} codecs"
            else -> "0 verified / active of ${report.videoCodecs.size} codecs"
        }
        report.videoCodecs.forEachIndexed { idx, vc ->
            if (idx > 0) videoBody.addView(UiStyle.createHairlineDivider(this))
            videoBody.addView(
                expandableCapabilityRow(
                    title = vc.displayName,
                    status = vc.status,
                    provenance = vc.provenance,
                    details = listOfNotNull(
                        "Decoding" to vc.decodingMode,
                        "Max Profile" to vc.maxProfile,
                        "Max Bit Depth" to vc.maxBitDepth,
                        "Max Chroma" to vc.maxChroma,
                        "Max Resolution" to vc.maxResolution,
                        "Max Frame Rate" to vc.maxFrameRate,
                        "Direct Play" to vc.directPlay,
                        "Direct Stream" to vc.directStream,
                        "Transcode Required" to vc.transcodeRequired,
                        vc.note?.let { "Note" to it }
                    )
                )
            )
        }
        contentContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Video Decoding", videoSubtitle, videoBody, false)
        )

        // 3. Audio Decoding
        val audioBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sum = report.audioSummary
        addSpec(audioBody, "Stereo (2.0)", sum.stereo.label)
        addSpec(audioBody, "Surround 5.1", sum.surround51.label)
        addSpec(audioBody, "Surround 7.1", sum.surround71.label)
        addSpec(audioBody, "Max Channels", sum.maxChannels)
        addSpec(audioBody, "Passthrough", sum.passthroughSummary)
        addSpec(audioBody, "Sample Rates", sum.sampleRates)
        addSpec(audioBody, "Bit Depths", sum.bitDepths)
        audioBody.addView(UiStyle.createDivider(this, 8))
        val audioDirect = report.audioCodecs.count {
            (it.status == CapabilityStatus.SUPPORTED || it.status == CapabilityStatus.CURRENTLY_USED) &&
                it.provenance != DataProvenance.INFERRED
        }
        val audioInferred = report.audioCodecs.count {
            it.status == CapabilityStatus.SUPPORTED && it.provenance == DataProvenance.INFERRED
        }
        val audioSubtitle = when {
            audioDirect > 0 && audioInferred > 0 -> "$audioDirect verified · $audioInferred inferred · Max ${sum.maxChannels}"
            audioDirect > 0 -> "$audioDirect verified / active · Max ${sum.maxChannels}"
            audioInferred > 0 -> "$audioInferred inferred (baseline) · Max ${sum.maxChannels}"
            else -> "0 verified / active · Max ${sum.maxChannels}"
        }
        report.audioCodecs.forEachIndexed { idx, ac ->
            if (idx > 0) audioBody.addView(UiStyle.createHairlineDivider(this))
            audioBody.addView(
                expandableCapabilityRow(
                    title = ac.displayName,
                    status = ac.status,
                    provenance = ac.provenance,
                    details = listOfNotNull(
                        "Decoding" to ac.decodingSupport,
                        "Passthrough" to ac.passthroughSupport,
                        "Max Channels" to ac.maxChannels,
                        "Sample Rates" to ac.sampleRates,
                        "Bit Depths" to ac.bitDepths,
                        "Transcode Required" to ac.transcodeRequired,
                        ac.note?.let { "Note" to it }
                    )
                )
            )
        }
        contentContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Audio Decoding", audioSubtitle, audioBody, false)
        )

        // 4. Display & HDR
        val displayBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val d = report.display
        addSpec(displayBody, "Native Resolution", d.nativeResolution)
        addSpec(displayBody, "Max Output Resolution", d.maxOutputResolution)
        addSpec(displayBody, "Supported Resolutions", d.supportedResolutions)
        addSpec(displayBody, "Aspect Ratio", d.aspectRatios)
        addSpec(displayBody, "Refresh Rates", d.refreshRates)
        addSpec(displayBody, "Max Frame Rate", d.maxFrameRate)
        addSpec(displayBody, "Colour Depth", d.colourDepths)
        addSpec(displayBody, "Colour Gamut", d.colourGamuts)
        addSpec(displayBody, "Chroma Formats", d.chromaFormats)
        addSpec(displayBody, "HDR Tone Mapping", d.toneMapping)
        displayBody.addView(UiStyle.createDivider(this, 8))
        d.hdrFormats.forEachIndexed { idx, hf ->
            if (idx > 0) displayBody.addView(UiStyle.createHairlineDivider(this))
            displayBody.addView(
                expandableCapabilityRow(
                    title = hf.displayName,
                    status = hf.status,
                    provenance = hf.provenance,
                    details = listOfNotNull(
                        hf.profiles?.let { "Profile" to it },
                        hf.note?.let { "Note" to it }
                    )
                )
            )
        }
        d.note?.let {
            displayBody.addView(TextView(this).apply {
                text = it
                textSize = 10.5f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, dp(8), 0, 0)
            })
        }
        contentContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Display & HDR", "${d.nativeResolution} · ${d.provenance.label}", displayBody, false)
        )

        // 5. Subtitle Support
        val subBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        report.subtitles.forEachIndexed { idx, sc ->
            if (idx > 0) subBody.addView(UiStyle.createHairlineDivider(this))
            subBody.addView(
                expandableCapabilityRow(
                    title = sc.displayName,
                    status = sc.status,
                    provenance = sc.provenance,
                    details = listOfNotNull(
                        "Rendering" to sc.renderingMethod,
                        "Direct Play" to sc.directPlay,
                        "Styling" to sc.stylingSupport,
                        "Fonts" to sc.fontSupport,
                        "Forced Support" to sc.forcedSupport,
                        "Selection" to sc.selectionSupport,
                        "Transcoding" to sc.transcodeRequirement,
                        sc.note?.let { "Note" to it }
                    )
                )
            )
        }
        contentContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Subtitle Support", "Client rendering vs server burn-in", subBody, false)
        )

        // 6. Container Support
        val contBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        report.containers.forEachIndexed { idx, cc ->
            if (idx > 0) contBody.addView(UiStyle.createHairlineDivider(this))
            contBody.addView(
                expandableCapabilityRow(
                    title = cc.displayName,
                    status = cc.status,
                    provenance = cc.provenance,
                    details = listOfNotNull(cc.note?.let { "Note" to it })
                )
            )
        }
        contentContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Container Support", "MKV, MP4, MOV, WebM, AVI, MPEG-TS", contBody, false)
        )

        // 7. Current Playback Compatibility
        val pb = report.playbackCompatibility
        val pbBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (!pb.hasActivePlayback) {
            pbBody.addView(TextView(this).apply {
                text = pb.explanation
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            })
        } else {
            pb.mediaTitle?.let { addSpec(pbBody, "Media", it) }
            addSpec(pbBody, "Compatibility", pb.verdictLabel)
            addSpec(pbBody, "Play Method", pb.playMethod)
            addSpec(pbBody, "Video Pipeline", pb.videoAction)
            addSpec(pbBody, "Audio Pipeline", pb.audioAction)
            addSpec(pbBody, "Subtitle Pipeline", pb.subtitleAction)
            pb.hardwareAccel?.let { addSpec(pbBody, "HW Acceleration", it) }
            pbBody.addView(UiStyle.createDivider(this, 8))
            addSpec(pbBody, "Source Container", pb.sourceContainer)
            addSpec(pbBody, "Source Video", pb.sourceVideoCodec)
            addSpec(pbBody, "Source Resolution", pb.sourceResolution)
            addSpec(pbBody, "Source Frame Rate", pb.sourceFrameRate)
            addSpec(pbBody, "Source Bit Depth", pb.sourceBitDepth)
            addSpec(pbBody, "Source HDR", pb.sourceHdrFormat)
            addSpec(pbBody, "Source Audio", "${pb.sourceAudioCodec} · ${pb.sourceAudioChannels}")
            addSpec(pbBody, "Source Subtitle", pb.sourceSubtitleFormat)
            pbBody.addView(UiStyle.createDivider(this, 8))
            pbBody.addView(TextView(this).apply {
                text = pb.explanation
                textSize = 11f
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            })
            if (pb.transcodeReasons.isNotEmpty()) {
                pb.transcodeReasons.forEach { reason ->
                    pbBody.addView(TextView(this).apply {
                        text = reason
                        textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setTextColor(UiStyle.COLOR_WARNING)
                        setPadding(0, dp(3), 0, 0)
                    })
                }
            }
        }
        contentContainer.addView(
            UiStyle.buildCollapsibleCard(
                this,
                "Current Playback Compatibility",
                if (pb.hasActivePlayback) pb.verdictLabel else "Idle",
                pbBody,
                pb.hasActivePlayback
            )
        )

        // 8. Connection Information
        val connBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        addSpec(connBody, "Connection Type", report.identity.connectionType)
        addSpec(connBody, "IP Address", report.identity.ipAddress)
        addSpec(connBody, "Connection Status", if (clientDisconnected) "Disconnected" else report.identity.connectionStatus)
        addSpec(connBody, "Last Activity", report.identity.lastActivityLabel)
        addSpec(connBody, "Playback State", report.identity.playbackState)
        report.maxStreamingBitrate?.let { br ->
            addSpec(connBody, "Max Stream Bitrate", String.format(Locale.US, "%.1f Mbps", br / 1_000_000.0))
        }
        addSpec(connBody, "Supported Commands", report.supportedCommandsCount.toString())
        addSpec(connBody, "Media Control", if (report.supportsMediaControl) "Yes" else "Not reported")
        contentContainer.addView(
            UiStyle.buildCollapsibleCard(
                this,
                "Connection Information",
                "${report.identity.connectionType} · ${report.identity.ipAddress}",
                connBody,
                false
            )
        )

        // Admin action: Terminate Session
        if (isAdminUser && currentSession != null && !clientDisconnected) {
            val termBtn = UiStyle.createActionButton(
                this,
                "TERMINATE SESSION",
                0xFF3F1D24.toInt(),
                0xFFF43F5E.toInt()
            ).apply {
                setOnClickListener { confirmTerminate(currentSession!!) }
            }
            contentContainer.addView(termBtn, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(6) })
        }
    }

    private fun expandableCapabilityRow(
        title: String,
        status: CapabilityStatus,
        provenance: DataProvenance,
        details: List<Pair<String, String>>
    ): View {
        val wrapper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            isClickable = true
            isFocusable = true
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = title
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        })
        titleCol.addView(TextView(this).apply {
            text = provenance.label
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(provenanceColor(provenance))
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(8) })
        header.addView(badgePill(status.label, statusColor(status)))
        wrapper.addView(header)

        if (details.isNotEmpty()) {
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(dp(8), 0, dp(4), dp(8))
            }
            details.forEach { (k, v) ->
                body.addView(TextView(this).apply {
                    text = "$k: $v"
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                    setPadding(0, dp(1), 0, dp(1))
                })
            }
            wrapper.addView(body)
            header.setOnClickListener {
                body.visibility = if (body.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        return wrapper
    }

    private fun showManualSpecsDialog(report: DeviceCapabilityReport) {
        val existing = DeviceCapabilityStore.loadUserConfirmedSpecs(this, report.identity.deviceId)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }

        body.addView(TextView(this).apply {
            text = "Only confirm specs you have verified on this device. Unset items remain Unknown."
            textSize = 11f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, 0, 0, dp(8))
        })

        val resInput = EditText(this).apply {
            hint = "Max resolution (e.g. 3840x2160)"
            setText(existing?.maxResolution.orEmpty())
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            setHintTextColor(UiStyle.COLOR_MUTED_TEXT)
            textSize = 12f
        }
        body.addView(resInput)

        val passInput = EditText(this).apply {
            hint = "Passthrough notes (e.g. AC3, E-AC3 via HDMI ARC)"
            setText(existing?.passthroughSummary.orEmpty())
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            setHintTextColor(UiStyle.COLOR_MUTED_TEXT)
            textSize = 12f
        }
        body.addView(passInput)

        val videoMap = LinkedHashMap<String, CapabilityStatus>(existing?.videoCodecs.orEmpty())
        val audioMap = LinkedHashMap<String, CapabilityStatus>(existing?.audioCodecs.orEmpty())
        val hdrMap = LinkedHashMap<String, CapabilityStatus>(existing?.hdrFormats.orEmpty())
        val subMap = LinkedHashMap<String, CapabilityStatus>(existing?.subtitleFormats.orEmpty())
        val contMap = LinkedHashMap<String, CapabilityStatus>(existing?.containers.orEmpty())

        fun addCycleSection(label: String, items: List<Pair<String, String>>, map: MutableMap<String, CapabilityStatus>) {
            body.addView(UiStyle.createDivider(this, 6))
            body.addView(TextView(this).apply {
                text = label
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
            })
            val cycle = listOf(null, CapabilityStatus.SUPPORTED, CapabilityStatus.UNSUPPORTED, CapabilityStatus.PARTIAL)
            items.forEach { (key, title) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(5), 0, dp(5))
                    isClickable = true
                }
                val nameTv = TextView(this).apply {
                    text = title
                    textSize = 12f
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                }
                val st = map[key] ?: CapabilityStatus.UNKNOWN
                val pill = badgePill(st.label, statusColor(st))
                row.addView(nameTv, LinearLayout.LayoutParams(0, -2, 1.0f))
                row.addView(pill)
                row.setOnClickListener {
                    val cur = map[key]
                    val nextIdx = (cycle.indexOf(cur) + 1) % cycle.size
                    val next = cycle[nextIdx]
                    if (next == null) {
                        map.remove(key)
                        pill.text = CapabilityStatus.UNKNOWN.label
                        pill.setTextColor(statusColor(CapabilityStatus.UNKNOWN))
                    } else {
                        map[key] = next
                        pill.text = next.label
                        pill.setTextColor(statusColor(next))
                    }
                }
                body.addView(row)
            }
        }

        addCycleSection("VIDEO CODECS (TAP TO CYCLE)", listOf("h264" to "H.264", "hevc" to "HEVC", "av1" to "AV1", "vp9" to "VP9"), videoMap)
        addCycleSection("AUDIO CODECS", listOf("aac" to "AAC", "ac3" to "AC3", "eac3" to "E-AC3", "dts" to "DTS", "truehd" to "TrueHD", "atmos" to "Dolby Atmos"), audioMap)
        addCycleSection("HDR FORMATS", listOf("hdr10" to "HDR10", "hdr10plus" to "HDR10+", "dolbyvision" to "Dolby Vision", "hlg" to "HLG"), hdrMap)
        addCycleSection("SUBTITLES", listOf("srt" to "SRT", "ass" to "ASS/SSA", "pgs" to "PGS", "vobsub" to "VobSub"), subMap)
        addCycleSection("CONTAINERS", listOf("mkv" to "MKV", "mp4" to "MP4", "webm" to "WebM"), contMap)

        UiStyle.showOledDialog(
            this,
            "Confirm External Specs",
            report.identity.deviceName,
            scroll,
            "SAVE",
            0xFF15803D.toInt(),
            Runnable {
                val specs = UserConfirmedDeviceSpecs(
                    deviceId = report.identity.deviceId,
                    videoCodecs = videoMap,
                    audioCodecs = audioMap,
                    hdrFormats = hdrMap,
                    subtitleFormats = subMap,
                    containers = contMap,
                    maxResolution = resInput.text.toString().trim().takeIf { it.isNotEmpty() },
                    passthroughSummary = passInput.text.toString().trim().takeIf { it.isNotEmpty() },
                    updatedAtMs = System.currentTimeMillis()
                )
                DeviceCapabilityStore.saveUserConfirmedSpecs(this, specs)
                currentSession?.let { loadAndAnalyze(it, forceRefresh = true) }
            },
            "CLEAR",
            Runnable {
                DeviceCapabilityStore.clearUserConfirmedSpecs(this, report.identity.deviceId)
                currentSession?.let { loadAndAnalyze(it, forceRefresh = true) }
            }
        )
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
                detailExecutor.execute {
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

    private fun addSpec(container: LinearLayout, label: String, value: String) {
        container.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(4), 0, dp(4))
            addView(TextView(this@DeviceDetailActivity).apply {
                text = label
                textSize = 12f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }, LinearLayout.LayoutParams(0, -2, 0.44f).apply { rightMargin = dp(8) })
            addView(TextView(this@DeviceDetailActivity).apply {
                text = value
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                gravity = Gravity.END
            }, LinearLayout.LayoutParams(0, -2, 0.56f))
        })
    }

    private fun badgePill(label: String, color: Int): TextView = TextView(this).apply {
        text = label
        textSize = 9.5f
        typeface = Typeface.MONOSPACE
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(color)
        setPadding(dp(8), dp(3), dp(8), dp(3))
        background = UiStyle.borderedRoundedDrawable(0xFF141418.toInt(), color, dp(1), dp(6))
    }

    private fun statusColor(status: CapabilityStatus): Int = when (status) {
        CapabilityStatus.CURRENTLY_USED -> UiStyle.COLOR_ACCENT
        CapabilityStatus.SUPPORTED -> UiStyle.COLOR_SUCCESS
        CapabilityStatus.PARTIAL -> UiStyle.COLOR_WARNING
        CapabilityStatus.UNSUPPORTED -> UiStyle.COLOR_DANGER
        CapabilityStatus.UNKNOWN -> UiStyle.COLOR_MUTED_TEXT
    }

    private fun provenanceColor(provenance: DataProvenance): Int = when (provenance) {
        DataProvenance.REPORTED -> UiStyle.COLOR_ACCENT
        DataProvenance.DETECTED -> UiStyle.COLOR_SUCCESS
        DataProvenance.USER_CONFIRMED -> UiStyle.COLOR_PRIMARY_TEXT
        DataProvenance.INFERRED -> UiStyle.COLOR_WARNING
        DataProvenance.UNKNOWN -> UiStyle.COLOR_MUTED_TEXT
    }

    private fun dp(value: Int): Int = UiStyle.dp(this, value)

    override fun onDestroy() {
        super.onDestroy()
        detailExecutor.shutdownNow()
    }
}
