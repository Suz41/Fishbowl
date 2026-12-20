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
import android.widget.EditText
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
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Connected Device Detail Screen separating two strictly independent domains:
 * 1. DEVICE & DISPLAY: Persistent device specs, panel capabilities, codecs, audio, subtitles, and containers.
 * 2. NOW PLAYING: Live active playback stream, position, play method, and transcoding telemetry.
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
    private var currentDeviceCaps: DeviceCapabilitiesSnapshot? = null
    private var currentConnection: ConnectionSessionInfo? = null
    private var currentPlayback: PlaybackCompatibilityReport? = null
    private var isAdminUser = false
    private var clientDisconnected = false

    private lateinit var contentContainer: LinearLayout
    private lateinit var deviceSectionContainer: LinearLayout
    private lateinit var nowPlayingSectionContainer: LinearLayout
    private var deviceStatusTv: TextView? = null
    private var nowPlayingStatusTv: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()

        val initialJson = intent.getStringExtra(EXTRA_SESSION_JSON)
        currentSession = JellyfinApiClient.parseSessionInfoJsonString(initialJson)

        setContentView(buildRootView())

        val initial = currentSession
        if (initial == null) {
            contentContainer.addView(TextView(this).apply {
                text = "Session details unavailable."
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            })
            return
        }

        // Render independent initial states cleanly without blocking UI.
        val idKey = DeviceCapabilityAnalyzer.buildIdentityKey(initial)
        val cachedDevice = DeviceCapabilityStore.getCachedDeviceSnapshot(idKey, initial.applicationVersion ?: "Unknown")
        if (cachedDevice != null) {
            currentDeviceCaps = cachedDevice
            renderDeviceSection(cachedDevice)
        } else {
            val userSpecs = DeviceCapabilityStore.loadUserConfirmedSpecs(this, initial.deviceId)
            val cleanIp = HomeJellyfinFormatter.formatCleanIp(initial.remoteEndPoint)
            val cachedLanProbe = DeviceCapabilityStore.loadLanProbeResult(this, initial.deviceId)
                ?: cleanIp?.let { DeviceCapabilityStore.loadLanProbeResult(this, it) }
            val observedCaps = DeviceCapabilityStore.loadObservedCapabilities(this, initial.deviceId, initial.applicationVersion)
            val quickCaps = DeviceCapabilityAnalyzer.analyzeDeviceCapabilities(
                session = initial,
                isLocalFishbowlHost = AndroidLocalDeviceInspector.isSessionLocalFishbowlAndroid(initial),
                localSnapshot = null,
                userSpecs = userSpecs,
                lanProbe = cachedLanProbe,
                observedCaps = observedCaps
            )
            currentDeviceCaps = quickCaps
            renderDeviceSection(quickCaps)
        }

        currentConnection = DeviceCapabilityAnalyzer.buildConnectionInfo(initial)
        currentPlayback = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(initial)
        renderNowPlayingSection(currentConnection!!, currentPlayback!!)

        // Load independent sections asynchronously:
        // 1) Refresh Now Playing directly from Jellyfin /Sessions.
        refreshNowPlayingOnly(initial)
        // 2) Load Device & Display hardware/LAN telemetry only if uncached.
        if (cachedDevice == null) {
            loadOrRefreshDeviceCapabilities(initial, forceDiscovery = false)
        }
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
        deviceSectionContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        nowPlayingSectionContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) }
        }
        contentContainer.addView(deviceSectionContainer)
        contentContainer.addView(nowPlayingSectionContainer)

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
     * Loads or refreshes only Device & Display specifications and capabilities.
     * Never alters active playback state or blocks on playback telemetry.
     */
    private fun loadOrRefreshDeviceCapabilities(
        baseSession: JellyfinApiClient.SessionInfo,
        forceDiscovery: Boolean
    ) {
        deviceStatusTv?.text = if (forceDiscovery) "Scanning device & display capabilities..." else "Loading device specs..."
        detailExecutor.execute {
            val idKey = DeviceCapabilityAnalyzer.buildIdentityKey(baseSession)
            val version = baseSession.applicationVersion ?: "Unknown"
            if (forceDiscovery) {
                DeviceCapabilityStore.invalidateDevice(idKey)
            }

            val isLocal = AndroidLocalDeviceInspector.isSessionLocalFishbowlAndroid(baseSession)
            val localSnapshot = if (isLocal) AndroidLocalDeviceInspector.getOrInspect(this) else null
            val cleanIp = HomeJellyfinFormatter.formatCleanIp(baseSession.remoteEndPoint)
            var lanProbe = DeviceCapabilityStore.loadLanProbeResult(this, baseSession.deviceId)
                ?: cleanIp?.let { DeviceCapabilityStore.loadLanProbeResult(this, it) }
            val userSpecs = DeviceCapabilityStore.loadUserConfirmedSpecs(this, baseSession.deviceId)
            val observedCaps = DeviceCapabilityStore.loadObservedCapabilities(this, baseSession.deviceId, baseSession.applicationVersion)

            val initialCaps = DeviceCapabilityAnalyzer.analyzeDeviceCapabilities(
                session = baseSession,
                isLocalFishbowlHost = isLocal,
                localSnapshot = localSnapshot,
                userSpecs = userSpecs,
                lanProbe = lanProbe,
                observedCaps = observedCaps
            )
            DeviceCapabilityStore.putCachedDeviceSnapshot(initialCaps)

            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    currentDeviceCaps = initialCaps
                    renderDeviceSection(initialCaps)
                }
            }

            // Probe LAN/TV display APIs only if uncached or explicitly refreshed by the user.
            val shouldProbeLan = !isLocal && cleanIp != null &&
                NativeDisplayProbeEngine.isAllowedLanTargetIp(cleanIp) &&
                (forceDiscovery || lanProbe == null)
            if (shouldProbeLan && cleanIp != null) {
                val lanRes = NativeDisplayProbeEngine.probeDeviceByIpAuto(cleanIp)
                if (lanRes.protocolSources.isNotEmpty()) {
                    lanProbe = lanRes
                    DeviceCapabilityStore.saveLanProbeResult(this, baseSession.deviceId, lanRes)
                    DeviceCapabilityStore.saveLanProbeResult(this, cleanIp, lanRes)
                    val enriched = DeviceCapabilityAnalyzer.analyzeDeviceCapabilities(
                        session = baseSession,
                        isLocalFishbowlHost = false,
                        localSnapshot = null,
                        userSpecs = userSpecs,
                        lanProbe = lanProbe,
                        observedCaps = observedCaps
                    )
                    DeviceCapabilityStore.putCachedDeviceSnapshot(enriched)
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            currentDeviceCaps = enriched
                            renderDeviceSection(enriched)
                        }
                    }
                }
            }
        }
    }

    /**
     * Refreshes ONLY Now Playing and session connection state directly from Jellyfin /Sessions.
     * Strictly avoids hardware or LAN rediscovery and never modifies DEVICE & DISPLAY state.
     */
    private fun refreshNowPlayingOnly(baseSession: JellyfinApiClient.SessionInfo) {
        nowPlayingStatusTv?.text = "Refreshing playback..."
        detailExecutor.execute {
            val admin = try {
                JellyfinApiClient.isCurrentUserAdmin(this)
            } catch (_: Throwable) {
                false
            }
            var session = baseSession
            var disconnected = false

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

            if (!disconnected && np != null) {
                val obsSession = if (streamsOverride != null) {
                    session.copy(
                        nowPlaying = np.copy(
                            container = containerOverride ?: np.container,
                            mediaStreams = streamsOverride
                        )
                    )
                } else {
                    session
                }
                DeviceCapabilityStore.recordPlaybackObservation(this, obsSession)
            }

            val conn = DeviceCapabilityAnalyzer.buildConnectionInfo(session, disconnected = disconnected)
            val playback = if (disconnected) {
                PlaybackCompatibilityReport(
                    hasActivePlayback = false,
                    playbackStatus = "Disconnected",
                    verdictLabel = "Nothing Playing",
                    explanation = "Client session is no longer connected."
                )
            } else {
                DeviceCapabilityAnalyzer.analyzeCurrentPlayback(
                    session = session,
                    nowPlayingStreamsOverride = streamsOverride,
                    nowPlayingContainerOverride = containerOverride
                )
            }

            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                currentSession = session
                currentConnection = conn
                currentPlayback = playback
                isAdminUser = admin
                clientDisconnected = disconnected
                renderNowPlayingSection(conn, playback)
            }
        }
    }

    private fun buildSectionBar(
        title: String,
        subtitle: String,
        onRefresh: () -> Unit
    ): Pair<View, TextView> {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = title
            textSize = 11.5f
            letterSpacing = 0.12f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        })
        val subTv = TextView(this).apply {
            text = subtitle
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(subTv)
        row.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(8) })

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
        wrap.addView(row)
        return wrap to subTv
    }

    private fun renderDeviceSection(snapshot: DeviceCapabilitiesSnapshot) {
        deviceSectionContainer.removeAllViews()
        val (headerBar, statusTv) = buildSectionBar(
            title = "DEVICE & DISPLAY",
            subtitle = "Persistent hardware & format support"
        ) {
            currentSession?.let { loadOrRefreshDeviceCapabilities(it, forceDiscovery = true) }
        }
        deviceStatusTv = statusTv
        deviceSectionContainer.addView(headerBar)

        // Compact overview card for DEVICE & DISPLAY
        val summaryCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.cardDrawable(this@DeviceDetailActivity, UiStyle.COLOR_CARD, 12)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
        }
        summaryCard.addView(TextView(this).apply {
            text = snapshot.identity.deviceName
            textSize = 15.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        })
        summaryCard.addView(TextView(this).apply {
            text = "${snapshot.identity.clientName} (${snapshot.identity.clientVersion}) · ${snapshot.identity.category}"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, dp(4), 0, 0)
        })
        summaryCard.addView(TextView(this).apply {
            text = "Sources: ${snapshot.sourcesUsed.joinToString(" · ")}"
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, dp(6), 0, 0)
        })
        summaryCard.addView(TextView(this).apply {
            text = snapshot.limitationsNote
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, dp(4), 0, 0)
        })

        if (!snapshot.identity.isLocalFishbowlHost) {
            val editBtn = UiStyle.createActionButton(this, "CONFIRM EXTERNAL DEVICE SPECS", 0xFF18181B.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
                setOnClickListener { showManualSpecsDialog(snapshot) }
            }
            summaryCard.addView(editBtn, LinearLayout.LayoutParams(-1, dp(36)).apply { topMargin = dp(10) })
        }
        deviceSectionContainer.addView(summaryCard)

        // 1. Device Specifications
        val deviceInfoBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        addSpec(deviceInfoBody, "Device Name", snapshot.identity.deviceName)
        addSpec(deviceInfoBody, "Manufacturer", snapshot.identity.manufacturer)
        addSpec(deviceInfoBody, "Model", snapshot.identity.model)
        addSpec(deviceInfoBody, "Device Type", snapshot.identity.category)
        addSpec(deviceInfoBody, "Operating System", snapshot.identity.osName)
        addSpec(deviceInfoBody, "OS Version", snapshot.identity.osVersion)
        snapshot.identity.decodedRuntime?.let { addSpec(deviceInfoBody, "Browser / Runtime", it) }
        addSpec(deviceInfoBody, "Jellyfin Client", snapshot.identity.clientName)
        addSpec(deviceInfoBody, "Client Version", snapshot.identity.clientVersion)
        addSpec(deviceInfoBody, "Device ID", snapshot.identity.deviceId)
        addSpec(deviceInfoBody, "Playable Types", snapshot.playableMediaTypes.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "Unknown")
        snapshot.maxStreamingBitrate?.let { br ->
            addSpec(deviceInfoBody, "Max Stream Bitrate", String.format(Locale.US, "%.1f Mbps", br / 1_000_000.0))
        }
        deviceSectionContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Device Specifications", "${snapshot.identity.manufacturer} · ${snapshot.identity.osName}", deviceInfoBody, true)
        )

        // 2. Display & HDR Capabilities
        val displayBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val d = snapshot.display
        addSpec(displayBody, "Display Resolution", d.nativeResolution)
        addSpec(displayBody, "Max Output Resolution", d.maxOutputResolution)
        addSpec(displayBody, "Supported Resolutions", d.supportedResolutions)
        addSpec(displayBody, "Aspect Ratio", d.aspectRatios)
        addSpec(displayBody, "Refresh Rate", d.refreshRates)
        addSpec(displayBody, "Max Frame Rate", d.maxFrameRate)
        addSpec(displayBody, "Colour Depth", d.colourDepths)
        addSpec(displayBody, "Colour Space / Gamut", d.colourGamuts)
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
        deviceSectionContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Display & HDR", "${d.nativeResolution} · ${d.provenance.label}", displayBody, false)
        )

        // 3. Supported Video Codecs
        val videoBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val videoDirect = snapshot.videoCodecs.count {
            it.status == CapabilityStatus.SUPPORTED && it.provenance != DataProvenance.INFERRED
        }
        val videoInferred = snapshot.videoCodecs.count {
            it.status == CapabilityStatus.SUPPORTED && it.provenance == DataProvenance.INFERRED
        }
        val videoSubtitle = when {
            videoDirect > 0 && videoInferred > 0 -> "$videoDirect verified · $videoInferred inferred of ${snapshot.videoCodecs.size}"
            videoDirect > 0 -> "$videoDirect verified of ${snapshot.videoCodecs.size} codecs"
            videoInferred > 0 -> "$videoInferred inferred (baseline) of ${snapshot.videoCodecs.size} codecs"
            else -> "0 verified of ${snapshot.videoCodecs.size} codecs"
        }
        snapshot.videoCodecs.forEachIndexed { idx, vc ->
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
        deviceSectionContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Video Codecs", videoSubtitle, videoBody, false)
        )

        // 4. Supported Audio Codecs & Output Capabilities
        val audioBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sum = snapshot.audioSummary
        addSpec(audioBody, "Stereo (2.0)", sum.stereo.label)
        addSpec(audioBody, "Surround 5.1", sum.surround51.label)
        addSpec(audioBody, "Surround 7.1", sum.surround71.label)
        addSpec(audioBody, "Max Channels", sum.maxChannels)
        addSpec(audioBody, "Passthrough", sum.passthroughSummary)
        addSpec(audioBody, "Sample Rates", sum.sampleRates)
        addSpec(audioBody, "Bit Depths", sum.bitDepths)
        audioBody.addView(UiStyle.createDivider(this, 8))
        val audioDirect = snapshot.audioCodecs.count {
            it.status == CapabilityStatus.SUPPORTED && it.provenance != DataProvenance.INFERRED
        }
        val audioInferred = snapshot.audioCodecs.count {
            it.status == CapabilityStatus.SUPPORTED && it.provenance == DataProvenance.INFERRED
        }
        val audioSubtitle = when {
            audioDirect > 0 && audioInferred > 0 -> "$audioDirect verified · $audioInferred inferred · Max ${sum.maxChannels}"
            audioDirect > 0 -> "$audioDirect verified · Max ${sum.maxChannels}"
            audioInferred > 0 -> "$audioInferred inferred (baseline) · Max ${sum.maxChannels}"
            else -> "0 verified · Max ${sum.maxChannels}"
        }
        snapshot.audioCodecs.forEachIndexed { idx, ac ->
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
        deviceSectionContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Audio Codecs & Output", audioSubtitle, audioBody, false)
        )

        // 5. Subtitle Format Support
        val subBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        snapshot.subtitles.forEachIndexed { idx, sc ->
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
        deviceSectionContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Subtitle Format Support", "Client rendering vs server burn-in", subBody, false)
        )

        // 6. Container Format Support
        val contBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        snapshot.containers.forEachIndexed { idx, cc ->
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
        deviceSectionContainer.addView(
            UiStyle.buildCollapsibleCard(this, "Container Format Support", "MKV, MP4, MOV, WebM, AVI, MPEG-TS", contBody, false)
        )

        // Optional segregated historical playback observations (never mixed into device hardware lists)
        val obs = snapshot.observedHistory
        if (obs != null && (obs.videoCodecs.isNotEmpty() || obs.audioCodecs.isNotEmpty() || obs.hdrFormats.isNotEmpty() || obs.containers.isNotEmpty())) {
            val obsBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            obsBody.addView(TextView(this).apply {
                text = "Historical stream observations only. Never treated as complete device specs."
                textSize = 10.5f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, 0, 0, dp(6))
            })
            obs.lastMediaSummary?.let { addSpec(obsBody, "Last Observed Stream", it) }
            if (obs.videoCodecs.isNotEmpty()) {
                addSpec(obsBody, "Observed Video", obs.videoCodecs.entries.joinToString(", ") { "${it.key.uppercase(Locale.ROOT)} (${it.value.label})" })
            }
            if (obs.audioCodecs.isNotEmpty()) {
                addSpec(obsBody, "Observed Audio", obs.audioCodecs.entries.joinToString(", ") { "${it.key.uppercase(Locale.ROOT)} (${it.value.label})" })
            }
            if (obs.hdrFormats.isNotEmpty()) {
                addSpec(obsBody, "Observed HDR", obs.hdrFormats.entries.joinToString(", ") { "${it.key.uppercase(Locale.ROOT)} (${it.value.label})" })
            }
            if (obs.containers.isNotEmpty()) {
                addSpec(obsBody, "Observed Containers", obs.containers.entries.joinToString(", ") { "${it.key.uppercase(Locale.ROOT)} (${it.value.label})" })
            }
            deviceSectionContainer.addView(
                UiStyle.buildCollapsibleCard(this, "Observed Playback History", DataProvenance.OBSERVED.label, obsBody, false)
            )
        }
    }

    private fun renderNowPlayingSection(
        conn: ConnectionSessionInfo,
        pb: PlaybackCompatibilityReport
    ) {
        nowPlayingSectionContainer.removeAllViews()
        val statusText = if (clientDisconnected) "Disconnected" else pb.playbackStatus
        val (headerBar, statusTv) = buildSectionBar(
            title = "NOW PLAYING",
            subtitle = "Live Jellyfin /Sessions stream ($statusText)"
        ) {
            currentSession?.let { refreshNowPlayingOnly(it) }
        }
        nowPlayingStatusTv = statusTv
        nowPlayingSectionContainer.addView(headerBar)

        val pbCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.cardDrawable(this@DeviceDetailActivity, UiStyle.COLOR_CARD, 12)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(this).apply {
            text = if (pb.hasActivePlayback) (pb.mediaTitle ?: "Active Media") else "Nothing Playing"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(8) })

        val pillColor = when {
            clientDisconnected -> UiStyle.COLOR_DANGER
            pb.playbackStatus == "Playing" -> UiStyle.COLOR_SUCCESS
            pb.playbackStatus == "Paused" -> UiStyle.COLOR_WARNING
            else -> UiStyle.COLOR_MUTED_TEXT
        }
        topRow.addView(badgePill(statusText, pillColor))
        pbCard.addView(topRow)

        if (!pb.hasActivePlayback) {
            pbCard.addView(TextView(this).apply {
                text = pb.explanation
                textSize = 11.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                setPadding(0, dp(8), 0, 0)
            })
        } else {
            pbCard.addView(TextView(this).apply {
                text = "${pb.playbackPosition} / ${pb.playbackDuration}"
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                setPadding(0, dp(6), 0, dp(4))
            })
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = pb.playbackProgressPermille
            }
            pbCard.addView(bar, LinearLayout.LayoutParams(-1, dp(6)).apply { bottomMargin = dp(10) })

            addSpec(pbCard, "Playback Status", pb.playbackStatus)
            addSpec(pbCard, "Position / Duration", "${pb.playbackPosition} / ${pb.playbackDuration}")
            addSpec(pbCard, "Playback Method", pb.playMethod)
            addSpec(pbCard, "Container", pb.sourceContainer)
            pbCard.addView(UiStyle.createDivider(this, 8))

            addSpec(pbCard, "Video Codec", pb.sourceVideoCodec)
            addSpec(pbCard, "Video Resolution", pb.sourceResolution)
            addSpec(pbCard, "Video Bitrate", pb.sourceVideoBitrate)
            addSpec(pbCard, "Frame Rate", pb.sourceFrameRate)
            addSpec(pbCard, "Bit Depth / HDR", "${pb.sourceBitDepth} · ${pb.sourceHdrFormat}")
            pbCard.addView(UiStyle.createDivider(this, 8))

            addSpec(pbCard, "Audio Codec", pb.sourceAudioCodec)
            addSpec(pbCard, "Audio Channels", pb.sourceAudioChannels)
            addSpec(pbCard, "Audio Bitrate", pb.sourceAudioBitrate)
            addSpec(pbCard, "Subtitle Track", pb.selectedSubtitleTrack)
            addSpec(pbCard, "Subtitle Format", pb.sourceSubtitleFormat)
            pbCard.addView(UiStyle.createDivider(this, 8))

            addSpec(pbCard, "Stream Verdict", pb.verdictLabel)
            addSpec(pbCard, "Video Pipeline", pb.videoAction)
            addSpec(pbCard, "Audio Pipeline", pb.audioAction)
            addSpec(pbCard, "Subtitle Pipeline", pb.subtitleAction)
            pb.hardwareAccel?.let { addSpec(pbCard, "HW Acceleration", it) }
            pb.transcodingProgress?.let { addSpec(pbCard, "Transcoding Progress", it) }
            pb.transcodeOutputSummary?.let { addSpec(pbCard, "Transcode Output", it) }

            pbCard.addView(TextView(this).apply {
                text = pb.explanation
                textSize = 11f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                setPadding(0, dp(8), 0, 0)
            })
            if (pb.transcodeReasons.isNotEmpty()) {
                addSpec(pbCard, "Transcoding Reason", pb.transcodeReasons.joinToString("; "))
            }
        }
        nowPlayingSectionContainer.addView(pbCard)

        // Session Connection Telemetry
        val connBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        addSpec(connBody, "User Account", conn.userName)
        addSpec(connBody, "Connection Type", conn.connectionType)
        addSpec(connBody, "IP Address", conn.ipAddress)
        addSpec(connBody, "Session Status", conn.connectionStatus)
        addSpec(connBody, "Last Activity", conn.lastActivityLabel)
        addSpec(connBody, "Remote Control", if (conn.supportsRemoteControl) "Supported" else "Not reported")
        addSpec(connBody, "Media Control", if (conn.supportsMediaControl) "Yes" else "Not reported")
        addSpec(connBody, "Supported Commands", conn.supportedCommandsCount.toString())
        nowPlayingSectionContainer.addView(
            UiStyle.buildCollapsibleCard(
                this,
                "Session Connection",
                "${conn.connectionType} · ${conn.ipAddress}",
                connBody,
                false
            )
        )

        if (isAdminUser && currentSession != null && !clientDisconnected) {
            val termBtn = UiStyle.createActionButton(
                this,
                "TERMINATE SESSION",
                0xFF3F1D24.toInt(),
                0xFFF43F5E.toInt()
            ).apply {
                setOnClickListener { confirmTerminate(currentSession!!) }
            }
            nowPlayingSectionContainer.addView(termBtn, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(4) })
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

    private fun showManualSpecsDialog(snapshot: DeviceCapabilitiesSnapshot) {
        val existing = DeviceCapabilityStore.loadUserConfirmedSpecs(this, snapshot.identity.deviceId)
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
            snapshot.identity.deviceName,
            scroll,
            "SAVE",
            0xFF15803D.toInt(),
            Runnable {
                val specs = UserConfirmedDeviceSpecs(
                    deviceId = snapshot.identity.deviceId,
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
                currentSession?.let { loadOrRefreshDeviceCapabilities(it, forceDiscovery = false) }
            },
            "CLEAR",
            Runnable {
                DeviceCapabilityStore.clearUserConfirmedSpecs(this, snapshot.identity.deviceId)
                currentSession?.let { loadOrRefreshDeviceCapabilities(it, forceDiscovery = false) }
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
        DataProvenance.OBSERVED -> 0xFFA78BFA.toInt()
        DataProvenance.UNKNOWN -> UiStyle.COLOR_MUTED_TEXT
    }

    private fun dp(value: Int): Int = UiStyle.dp(this, value)

    override fun onDestroy() {
        super.onDestroy()
        detailExecutor.shutdownNow()
    }
}
