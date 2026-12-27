package com.fishbowl.app.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.fishbowl.app.R
import com.fishbowl.app.devices.DeviceCapabilityAnalyzer
import com.fishbowl.app.devices.DeviceCapabilityStore
import com.fishbowl.app.devices.DeviceDetailActivity
import com.fishbowl.app.devices.PlaybackSession
import com.fishbowl.app.jellyfin.JellyfinApiClient
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Modular monochrome homepage sections for Jellyfin integration:
 * Movies, TV Series, Connected Devices, Now Playing monitor, and interactive OLED dialogs
 * (Poster Contextual Menu, Poster Picker, Item Details, and Device Session Details).
 */
class HomeJellyfinSections @JvmOverloads constructor(
    private val activity: Activity,
    private val bgExecutor: ExecutorService,
    private val onRequestLibraryRefresh: () -> Unit,
    private val onRequestSessionRefresh: () -> Unit,
    private val isServerReady: () -> Boolean = { true }
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val uiApiExecutor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "fishbowl-home-dialog").apply { isDaemon = true }
    }

    // Section containers
    private var moviesSection: LinearLayout? = null
    private var moviesRow: LinearLayout? = null
    private var seriesSection: LinearLayout? = null
    private var seriesRow: LinearLayout? = null
    private var devicesSection: LinearLayout? = null
    private var devicesListContainer: LinearLayout? = null
    private var nowPlayingSection: LinearLayout? = null
    private var nowPlayingCountText: TextView? = null
    private var nowPlayingClientScroll: HorizontalScrollView? = null
    private var nowPlayingClientStrip: LinearLayout? = null
    private var nowPlayingListContainer: LinearLayout? = null

    // Authoritative state (transient API failures preserve prior library visibility)
    private var hasLoadedMovies = false
    private var cachedMovies: List<JellyfinApiClient.HomeMediaItem> = emptyList()
    private var hasLoadedSeries = false
    private var cachedSeries: List<JellyfinApiClient.HomeMediaItem> = emptyList()
    private var cachedSessions: List<JellyfinApiClient.SessionInfo> = emptyList()
    private val sessionAnchors = HashMap<String, PositionAnchor>()
    private val expandedSessionIds = HashSet<String>()
    private var selectedSessionKey: String? = null
    private var selectedDeviceId: String? = null

    private data class PositionAnchor(
        val itemKey: String,
        val baseTicks: Long,
        val anchorElapsedMs: Long,
        val isPaused: Boolean
    )

    // Smooth 1s playback progress ticker while active playback is running
    private val nowPlayingRenderers = ArrayList<NowPlayingCardHolder>()
    private val tickerRunnable = object : Runnable {
        override fun run() {
            if (activity.isFinishing || activity.isDestroyed) return
            var anyPlaying = false
            val nowMs = android.os.SystemClock.elapsedRealtime()
            for (holder in nowPlayingRenderers) {
                val np = holder.nowPlaying
                val isPaused = holder.isPaused
                if (!isPaused) anyPlaying = true
                val elapsedSinceAnchorMs = (nowMs - holder.anchorElapsedMs).coerceIn(0L, 60_000L)
                val interpolatedTicks = if (isPaused) {
                    holder.basePositionTicks
                } else {
                    holder.basePositionTicks + (elapsedSinceAnchorMs * (HomeJellyfinFormatter.TICKS_PER_SECOND / 1000L))
                }
                val totalTicks = np.runTimeTicks
                val cappedTicks = if (totalTicks != null && totalTicks > 0L) {
                    interpolatedTicks.coerceIn(0L, totalTicks)
                } else {
                    interpolatedTicks.coerceAtLeast(0L)
                }
                val durStr = if (totalTicks != null && totalTicks > 0L) {
                    HomeJellyfinFormatter.formatTicksHms(totalTicks)
                } else {
                    "Unknown"
                }
                val permille = HomeJellyfinFormatter.formatProgressPermille(cappedTicks, totalTicks)
                val pct = (permille / 10).coerceIn(0, 100)
                holder.elapsedText.text = "${HomeJellyfinFormatter.formatTicksHms(cappedTicks)} / $durStr · $pct%"
                holder.remainingText.text = if (totalTicks != null && totalTicks > 0L) {
                    "Rem ${HomeJellyfinFormatter.formatTicksHms((totalTicks - cappedTicks).coerceAtLeast(0L))}"
                } else {
                    ""
                }
                holder.progressBar.progress = permille
            }
            if (anyPlaying) {
                val delayMs = (1000L - (nowMs % 1000L)).coerceIn(250L, 1000L)
                mainHandler.postDelayed(this, delayMs)
            }
        }
    }

    private data class NowPlayingCardHolder(
        val nowPlaying: JellyfinApiClient.NowPlayingInfo,
        val basePositionTicks: Long,
        val anchorElapsedMs: Long,
        val isPaused: Boolean,
        val progressBar: ProgressBar,
        val elapsedText: TextView,
        val remainingText: TextView
    )

    private var nowPlayingDockHost: LinearLayout? = null

    @JvmOverloads
    fun attachSections(parentLayout: LinearLayout, nowPlayingHost: LinearLayout? = null) {
        nowPlayingDockHost = nowPlayingHost
        moviesSection = buildMediaStripSection("MOVIES") { moviesRow = it }.also {
            it.visibility = View.GONE
            parentLayout.addView(it)
        }
        seriesSection = buildMediaStripSection("TV SERIES") { seriesRow = it }.also {
            it.visibility = View.GONE
            parentLayout.addView(it)
        }
        devicesSection = buildDevicesSection().also {
            it.visibility = View.GONE
            parentLayout.addView(it)
        }
        val npTarget = nowPlayingHost ?: parentLayout
        nowPlayingSection = buildNowPlayingSection(compactDocked = nowPlayingHost != null).also {
            it.visibility = View.GONE
            npTarget.addView(it)
        }
        renderDevices(emptyList())
        renderNowPlaying(emptyList())
    }

    fun cancelTimers() {
        mainHandler.removeCallbacks(tickerRunnable)
    }

    fun updateMovies(items: List<JellyfinApiClient.HomeMediaItem>) {
        hasLoadedMovies = true
        val ordered = HomeJellyfinFormatter.sortUnwatchedFirst(items)
        cachedMovies = ordered
        renderMediaStrip(moviesSection, moviesRow, ordered, "Movie")
    }

    fun updateSeries(items: List<JellyfinApiClient.HomeMediaItem>) {
        hasLoadedSeries = true
        val ordered = HomeJellyfinFormatter.sortUnwatchedFirst(items)
        cachedSeries = ordered
        renderMediaStrip(seriesSection, seriesRow, ordered, "Series")
    }

    fun onMediaRefreshError() {
        // Spec §10: Do not treat network errors, timeouts, or auth failures as an empty library.
        if (!hasLoadedMovies) {
            moviesSection?.visibility = View.GONE
        }
        if (!hasLoadedSeries) {
            seriesSection?.visibility = View.GONE
        }
    }

    fun updateSessions(activeSessions: List<JellyfinApiClient.SessionInfo>) {
        val deduped = DeviceCapabilityAnalyzer.deduplicateSessions(activeSessions)
        // Passively record empirical codec/container playback observations per device.
        deduped.forEach { s ->
            if (s.nowPlaying != null) {
                uiApiExecutor.execute { DeviceCapabilityStore.recordPlaybackObservation(activity, s) }
            }
        }
        cachedSessions = deduped
        renderDevices(deduped)
        renderNowPlaying(deduped)
    }

    fun clearLiveRuntimeSessions() {
        cachedSessions = emptyList()
        sessionAnchors.clear()
        selectedSessionKey = null
        selectedDeviceId = null
        mainHandler.removeCallbacks(tickerRunnable)
        renderDevices(emptyList())
        renderNowPlaying(emptyList())
    }

    private fun buildMediaStripSection(
        headerTitle: String,
        bindRow: (LinearLayout) -> Unit
    ): LinearLayout {
        val section = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiStyle.dp(activity, 16)
            }
        }
        section.addView(buildSectionHeader(headerTitle))

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        bindRow(row)

        val hScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(row, FrameLayout.LayoutParams(-2, -2))
        }
        section.addView(hScroll, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiStyle.dp(activity, 8)
        })
        return section
    }

    private fun buildDevicesSection(): LinearLayout {
        val section = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiStyle.dp(activity, 16)
            }
        }
        section.addView(buildSectionHeader("CONNECTED DEVICES"))
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiStyle.dp(activity, 6)
            }
        }
        devicesListContainer = container
        section.addView(container)
        return section
    }

    private fun buildNowPlayingSection(compactDocked: Boolean = false): LinearLayout {
        val section = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = if (compactDocked) 0 else UiStyle.dp(activity, 16)
            }
        }
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(buildSectionHeader("NOW PLAYING"), LinearLayout.LayoutParams(0, -2, 1.0f))
        nowPlayingCountText = TextView(activity).apply {
            textSize = 9.5f
            letterSpacing = 0.06f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            visibility = View.GONE
        }
        headerRow.addView(nowPlayingCountText)
        section.addView(headerRow)

        val strip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        nowPlayingClientStrip = strip
        nowPlayingClientScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
            addView(strip, FrameLayout.LayoutParams(-2, -2))
        }
        section.addView(nowPlayingClientScroll, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiStyle.dp(activity, 6)
        })

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiStyle.dp(activity, 6)
            }
        }
        nowPlayingListContainer = container
        section.addView(container)
        return section
    }

    private fun buildSectionHeader(title: String): TextView {
        return TextView(activity).apply {
            text = title
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        }
    }

    private fun renderMediaStrip(
        section: LinearLayout?,
        row: LinearLayout?,
        items: List<JellyfinApiClient.HomeMediaItem>,
        fallbackType: String
    ) {
        if (section == null || row == null) return
        if (items.isEmpty()) {
            row.removeAllViews()
            section.visibility = View.GONE
            return
        }

        section.visibility = View.VISIBLE
        row.removeAllViews()

        val dm = activity.resources.displayMetrics
        val usableWidthPx = (dm.widthPixels - UiStyle.dp(activity, 40)).coerceAtLeast(UiStyle.dp(activity, 260))
        val usableWidthDp = (usableWidthPx / dm.density).toInt()
        val targetSlots = HomeJellyfinFormatter.computeVisiblePosterCount(usableWidthDp)
        val gapPx = UiStyle.dp(activity, 8)
        val slotWidthPx = ((usableWidthPx - (gapPx * (targetSlots - 1))) / targetSlots)
            .coerceIn(UiStyle.dp(activity, 68), UiStyle.dp(activity, 112))

        val itemList = items.take(12)
        itemList.forEachIndexed { index, item ->
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                isFocusable = true
                UiStyle.rowRippleDrawable(activity)?.let { foreground ->
                    // Use ripple background gently without changing pure black base
                    background = foreground
                }
                setOnClickListener {
                    showPosterActionMenu(item, fallbackType)
                }
                setOnLongClickListener {
                    openItemDetailsDialog(item)
                    true
                }
            }

            // Preserve aspect ratio cleanly while keeping row alignment neat
            val ratio = item.primaryImageAspectRatio?.takeIf { it > 0.3 && it < 2.0 } ?: 0.6667
            val posterHeightPx = kotlin.math.round(slotWidthPx / ratio).toInt()
                .coerceIn(UiStyle.dp(activity, 72), UiStyle.dp(activity, 168))

            val posterFrame = FrameLayout(activity).apply {
                background = UiStyle.borderedRoundedDrawable(
                    UiStyle.COLOR_SURFACE_ELEVATED,
                    UiStyle.borderColor(),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 8)
                )
                clipToPadding = true
                clipChildren = true
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                    clipToOutline = true
                }
            }

            val fallbackInitial = TextView(activity).apply {
                text = item.name.take(1).uppercase(Locale.ROOT)
                textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                gravity = Gravity.CENTER
            }
            posterFrame.addView(fallbackInitial, FrameLayout.LayoutParams(-1, -1))

            val imageView = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = false
                setPadding(UiStyle.dp(activity, 1), UiStyle.dp(activity, 1), UiStyle.dp(activity, 1), UiStyle.dp(activity, 1))
            }
            posterFrame.addView(imageView, FrameLayout.LayoutParams(-1, -1))

            val allowNet = isServerReady()
            if (!item.primaryImageTag.isNullOrBlank() && item.id.isNotBlank()) {
                val ep = JellyfinApiClient.buildPrimaryImageEndpoint(item.id, item.primaryImageTag, posterHeightPx * 2)
                HomeImageCache.loadImageIntoView(
                    context = activity,
                    executor = bgExecutor,
                    imageView = imageView,
                    itemId = item.id,
                    endpointOrUrl = ep,
                    tag = item.primaryImageTag,
                    reqWidthPx = slotWidthPx,
                    reqHeightPx = posterHeightPx,
                    allowNetwork = allowNet
                )
            } else if (item.id.isNotBlank()) {
                val ep = JellyfinApiClient.buildPrimaryImageEndpoint(item.id, null, posterHeightPx * 2)
                HomeImageCache.loadImageIntoView(
                    context = activity,
                    executor = bgExecutor,
                    imageView = imageView,
                    itemId = item.id,
                    endpointOrUrl = ep,
                    tag = "default",
                    reqWidthPx = slotWidthPx,
                    reqHeightPx = posterHeightPx,
                    allowNetwork = allowNet
                )
            }

            if (item.played) {
                imageView.alpha = 0.72f
                val badgeSize = UiStyle.dp(activity, 15)
                val tickBadge = ImageView(activity).apply {
                    setImageResource(R.drawable.ic_check)
                    setColorFilter(Color.BLACK)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    val pad = UiStyle.dp(activity, 2)
                    setPadding(pad, pad, pad, pad)
                    background = UiStyle.roundedDrawable(0xEBFFFFFF.toInt(), UiStyle.dp(activity, 4))
                    contentDescription = "Watched"
                }
                val badgeLp = FrameLayout.LayoutParams(badgeSize, badgeSize).apply {
                    gravity = Gravity.TOP or Gravity.END
                    topMargin = UiStyle.dp(activity, 5)
                    rightMargin = UiStyle.dp(activity, 5)
                }
                posterFrame.addView(tickBadge, badgeLp)
            }

            card.addView(posterFrame, LinearLayout.LayoutParams(slotWidthPx, posterHeightPx))

            val titleTv = TextView(activity).apply {
                text = item.name
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (item.played) UiStyle.COLOR_SECONDARY_TEXT else UiStyle.COLOR_PRIMARY_TEXT)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(UiStyle.dp(activity, 1), UiStyle.dp(activity, 5), UiStyle.dp(activity, 1), 0)
            }
            card.addView(titleTv, LinearLayout.LayoutParams(slotWidthPx, -2))

            val cardLp = LinearLayout.LayoutParams(slotWidthPx, -2)
            if (index < itemList.size - 1) {
                cardLp.rightMargin = gapPx
            }
            row.addView(card, cardLp)
        }
    }

    private fun renderDevices(sessions: List<JellyfinApiClient.SessionInfo>) {
        // Connected Devices list moved into the top-right Connect Device screen (QuickConnectActivity).
        val section = devicesSection ?: return
        val container = devicesListContainer ?: return
        container.removeAllViews()
        section.visibility = View.GONE
    }

    private fun renderNowPlaying(sessions: List<JellyfinApiClient.SessionInfo>) {
        val section = nowPlayingSection ?: return
        val container = nowPlayingListContainer ?: return
        mainHandler.removeCallbacks(tickerRunnable)
        nowPlayingRenderers.clear()
        container.removeAllViews()

        val playingSessions = sessions.filter { it.nowPlaying != null }
        if (playingSessions.isEmpty()) {
            selectedSessionKey = null
            selectedDeviceId = null
            nowPlayingCountText?.visibility = View.GONE
            nowPlayingClientScroll?.visibility = View.GONE
            nowPlayingClientStrip?.removeAllViews()
            section.visibility = View.GONE
            nowPlayingDockHost?.visibility = View.GONE
            return
        }
        section.visibility = View.VISIBLE
        nowPlayingDockHost?.visibility = View.VISIBLE

        val nowMs = android.os.SystemClock.elapsedRealtime()
        val parsedSessions = playingSessions.map { s ->
            val pb = PlaybackSession.fromSession(s)
            Triple(s, pb, pb.sessionId.ifBlank { pb.deviceId })
        }
        val currentIds = parsedSessions.mapTo(HashSet()) { it.third }

        // Keep anchors fresh for every active client so switching chips never jumps timestamps.
        val resolvedAnchors = HashMap<String, PositionAnchor>(parsedSessions.size)
        for ((session, pb, sessionKey) in parsedSessions) {
            val np = session.nowPlaying ?: continue
            val isPaused = pb.isPaused
            val itemKey = "${np.itemId}:${np.name}"
            val prevAnchor = sessionAnchors[sessionKey]
            val resolvedAnchor = if (
                prevAnchor != null &&
                prevAnchor.itemKey == itemKey &&
                !prevAnchor.isPaused &&
                !isPaused
            ) {
                val prevElapsedMs = (nowMs - prevAnchor.anchorElapsedMs).coerceAtLeast(0L)
                val predictedTicks = prevAnchor.baseTicks +
                    (prevElapsedMs * (HomeJellyfinFormatter.TICKS_PER_SECOND / 1000L))
                val driftTicks = kotlin.math.abs(pb.positionTicks - predictedTicks)
                if (driftTicks <= 3L * HomeJellyfinFormatter.TICKS_PER_SECOND) {
                    if (prevElapsedMs >= 15_000L) {
                        PositionAnchor(itemKey, maxOf(pb.positionTicks, predictedTicks), nowMs, isPaused)
                    } else {
                        prevAnchor
                    }
                } else {
                    PositionAnchor(itemKey, pb.positionTicks, nowMs, isPaused)
                }
            } else {
                PositionAnchor(itemKey, pb.positionTicks, nowMs, isPaused)
            }
            sessionAnchors[sessionKey] = resolvedAnchor
            resolvedAnchors[sessionKey] = resolvedAnchor
        }
        expandedSessionIds.retainAll(currentIds)
        sessionAnchors.keys.retainAll(currentIds)

        val selectedIdx = parsedSessions.indexOfFirst { it.third == selectedSessionKey }
            .takeIf { it >= 0 }
            ?: parsedSessions.indexOfFirst {
                !selectedDeviceId.isNullOrBlank() && it.second.deviceId == selectedDeviceId
            }.takeIf { it >= 0 }
            ?: 0
        val (selectedSession, selectedPb, activeSessionKey) = parsedSessions[selectedIdx]
        selectedSessionKey = activeSessionKey
        selectedDeviceId = selectedPb.deviceId.takeIf { it.isNotBlank() }

        val clientStrip = nowPlayingClientStrip
        val clientScroll = nowPlayingClientScroll
        if (parsedSessions.size > 1 && clientStrip != null && clientScroll != null) {
            nowPlayingCountText?.apply {
                text = "${selectedIdx + 1} / ${parsedSessions.size} CLIENTS"
                visibility = View.VISIBLE
            }
            clientScroll.visibility = View.VISIBLE
            clientStrip.removeAllViews()
            val nameCounts = parsedSessions.groupingBy { (_, pb, _) ->
                pb.deviceName.takeIf { it.isNotBlank() && it != "Unknown Device" } ?: pb.clientName
            }.eachCount()

            parsedSessions.forEachIndexed { idx, (_, chipPb, chipKey) ->
                val isSelected = idx == selectedIdx
                val baseLabel = chipPb.deviceName.takeIf { it.isNotBlank() && it != "Unknown Device" } ?: chipPb.clientName
                val chipLabel = if ((nameCounts[baseLabel] ?: 0) > 1 && chipPb.clientName != "Unknown Client") {
                    "$baseLabel · ${chipPb.clientName}"
                } else {
                    baseLabel
                }
                val isHw = chipPb.videoMode == PlaybackSession.StreamMode.TRANSCODING && chipPb.hardwareAccel.enabled == true
                val dotColor = when {
                    chipPb.isPaused -> PlaybackSession.COLOR_TRANSCODING
                    isHw -> PlaybackSession.COLOR_DIRECT_STREAM
                    else -> chipPb.overallMode.colorHex
                }
                val chip = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    isFocusable = true
                    contentDescription = "Select client $chipLabel"
                    tag = "np_client_chip_$chipKey"
                    setPadding(UiStyle.dp(activity, 10), UiStyle.dp(activity, 5), UiStyle.dp(activity, 10), UiStyle.dp(activity, 5))
                    background = UiStyle.borderedRoundedDrawable(
                        if (isSelected) 0xFFF4F4F5.toInt() else 0xFF121215.toInt(),
                        if (isSelected) 0xFFF4F4F5.toInt() else 0xFF27272A.toInt(),
                        UiStyle.dp(activity, 1),
                        UiStyle.dp(activity, 8)
                    )
                    addView(View(activity).apply {
                        background = UiStyle.circleDrawable(dotColor)
                    }, LinearLayout.LayoutParams(UiStyle.dp(activity, 5), UiStyle.dp(activity, 5)).apply {
                        rightMargin = UiStyle.dp(activity, 6)
                    })
                    addView(TextView(activity).apply {
                        text = chipLabel
                        textSize = 10.5f
                        typeface = Typeface.create("sans-serif-medium", if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                        setTextColor(if (isSelected) Color.BLACK else UiStyle.COLOR_SECONDARY_TEXT)
                        isSingleLine = true
                        maxWidth = UiStyle.dp(activity, 150)
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    setOnClickListener {
                        if (selectedSessionKey != chipKey) {
                            selectedSessionKey = chipKey
                            selectedDeviceId = chipPb.deviceId.takeIf { it.isNotBlank() }
                            renderNowPlaying(cachedSessions)
                        }
                    }
                }
                clientStrip.addView(chip, LinearLayout.LayoutParams(-2, -2).apply {
                    if (idx < parsedSessions.size - 1) rightMargin = UiStyle.dp(activity, 6)
                })
            }
        } else {
            nowPlayingCountText?.visibility = View.GONE
            clientScroll?.visibility = View.GONE
            clientStrip?.removeAllViews()
        }

        var anyUnpaused = false
        listOf(Triple(selectedSession, selectedPb, activeSessionKey)).forEach { (session, pb, sessionKey) ->
            val np = session.nowPlaying ?: return@forEach
            val isPaused = pb.isPaused
            if (!isPaused) anyUnpaused = true
            val modeColor = pb.overallMode.colorHex

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = UiStyle.borderedRoundedDrawable(
                    UiStyle.COLOR_CARD,
                    UiStyle.borderColor(),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 12)
                )
                setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 12), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }

            // Balanced Now Playing card: crisp poster + title/mode + device + color-coded codecs + progress
            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                UiStyle.rowRippleDrawable(activity)?.let { background = it }
                setOnClickListener { openDeviceDetail(session) }
            }

            val isMusic = np.type.equals("Audio", ignoreCase = true)
            val artW = UiStyle.dp(activity, if (isMusic) 64 else 58)
            val artH = UiStyle.dp(activity, if (isMusic) 64 else 86)

            val artFrame = FrameLayout(activity).apply {
                background = UiStyle.borderedRoundedDrawable(
                    UiStyle.COLOR_BG,
                    UiStyle.borderColor(),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 7)
                )
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                    clipToOutline = true
                }
            }
            val artIv = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            artFrame.addView(artIv, FrameLayout.LayoutParams(-1, -1))
            val artTarget = np.artworkTarget()
            if (artTarget != null) {
                val (targetItemId, targetTag) = artTarget
                val ep = JellyfinApiClient.buildPrimaryImageEndpoint(targetItemId, targetTag, artH * 2)
                HomeImageCache.loadImageIntoView(
                    context = activity,
                    executor = bgExecutor,
                    imageView = artIv,
                    itemId = targetItemId,
                    endpointOrUrl = ep,
                    tag = targetTag,
                    reqWidthPx = artW,
                    reqHeightPx = artH,
                    variant = if (isMusic) "album" else "nowplaying"
                )
            }
            if (np.itemId.isNotBlank()) {
                artFrame.isLongClickable = true
                artFrame.setOnLongClickListener {
                    val npItem = JellyfinApiClient.HomeMediaItem(
                        id = np.itemId,
                        name = np.name,
                        type = np.type,
                        productionYear = np.productionYear,
                        runTimeTicks = np.runTimeTicks,
                        primaryImageTag = np.primaryImageTag,
                        container = np.container,
                        seriesId = np.seriesId,
                        seriesName = np.seriesName,
                        parentIndexNumber = np.seasonNumber,
                        indexNumber = np.episodeNumber,
                        seriesPrimaryImageTag = np.seriesPrimaryImageTag,
                        playbackPositionTicks = pb.positionTicks
                    )
                    openItemDetailsDialog(npItem)
                    true
                }
            }
            topRow.addView(artFrame, LinearLayout.LayoutParams(artW, artH).apply {
                rightMargin = UiStyle.dp(activity, 12)
            })

            val infoCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val headlineRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            headlineRow.addView(TextView(activity).apply {
                text = pb.mediaTitle
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 8) })

            val modeLabel = pb.modeWithAccelLabel(isPaused)
            val isHwVideoTranscode = pb.videoMode == PlaybackSession.StreamMode.TRANSCODING && pb.hardwareAccel.enabled == true
            val modeTextColor = when {
                isPaused -> PlaybackSession.COLOR_TRANSCODING
                isHwVideoTranscode -> PlaybackSession.COLOR_DIRECT_STREAM
                else -> modeColor
            }
            val engineBadgeText = com.fishbowl.app.JellyfinEncodingConfig.getActiveEngineBadgeText(activity)
            val engineIsHw = com.fishbowl.app.JellyfinEncodingConfig.isActiveEngineHw(activity)
            val engineTextColor = if (engineIsHw) PlaybackSession.COLOR_DIRECT_STREAM else PlaybackSession.COLOR_TRANSCODING
            val badgeCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
            }
            badgeCol.addView(TextView(activity).apply {
                text = modeLabel
                textSize = 9.5f
                letterSpacing = 0.05f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(modeTextColor)
                setPadding(0, UiStyle.dp(activity, 2), 0, 0)
            })
            badgeCol.addView(TextView(activity).apply {
                text = engineBadgeText
                textSize = 8.5f
                letterSpacing = 0.04f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(engineTextColor)
                setPadding(0, UiStyle.dp(activity, 2), 0, 0)
            })
            headlineRow.addView(badgeCol)
            infoCol.addView(headlineRow)

            val deviceMeta = listOfNotNull(
                pb.deviceName,
                pb.clientName.takeIf { it != "Unknown Client" },
                HomeJellyfinFormatter.formatNowPlayingMusicMeta(np)
            ).joinToString(" · ")
            infoCol.addView(TextView(activity).apply {
                text = deviceMeta
                textSize = 10.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, UiStyle.dp(activity, 3), 0, 0)
            })

            infoCol.addView(TextView(activity).apply {
                text = pb.coloredTechnicalSummary()
                textSize = 10f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, UiStyle.dp(activity, 4), 0, 0)
            })

            pb.conversionSummaryColored()?.let { conv ->
                infoCol.addView(TextView(activity).apply {
                    text = conv
                    textSize = 9.5f
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                })
            }

            val barColor = if (isPaused) PlaybackSession.COLOR_TRANSCODING else modeColor
            val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = pb.progressPermille
                progressTintList = android.content.res.ColorStateList.valueOf(barColor)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF27272A.toInt())
            }
            infoCol.addView(progressBar, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 4)).apply {
                topMargin = UiStyle.dp(activity, 8)
            })

            val timeRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = UiStyle.dp(activity, 4)
                }
            }
            val elapsedTv = TextView(activity).apply {
                text = "${pb.positionLabel} / ${pb.durationLabel} · ${pb.progressPercent}%"
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }
            val remainingTv = TextView(activity).apply {
                text = if (pb.remainingLabel != "Unknown") "Rem ${pb.remainingLabel}" else ""
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                gravity = Gravity.END
            }
            timeRow.addView(elapsedTv, LinearLayout.LayoutParams(0, -2, 1.0f))
            timeRow.addView(remainingTv, LinearLayout.LayoutParams(-2, -2))
            infoCol.addView(timeRow)

            topRow.addView(infoCol, LinearLayout.LayoutParams(0, -2, 1.0f))
            card.addView(topRow)

            val isExpanded = expandedSessionIds.contains(sessionKey)
            val rawDetails = buildExpandablePlaybackDetails(pb)
            val detailsContainer: View = if (nowPlayingDockHost != null) {
                createBoundedScrollView(UiStyle.dp(activity, 220)).apply {
                    addView(rawDetails)
                    visibility = if (isExpanded) View.VISIBLE else View.GONE
                }
            } else {
                rawDetails.apply {
                    visibility = if (isExpanded) View.VISIBLE else View.GONE
                }
            }
            val footerBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 2))
                isClickable = true
                isFocusable = true
                UiStyle.rowRippleDrawable(activity)?.let { background = it }
            }
            val toggleTv = TextView(activity).apply {
                text = if (isExpanded) "HIDE DIAGNOSTICS ▴" else "DETAILS ▾"
                textSize = 9f
                letterSpacing = 0.06f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
            }
            footerBar.addView(toggleTv, LinearLayout.LayoutParams(0, -2, 1.0f))
            val fullViewTv = TextView(activity).apply {
                text = "FULL VIEW ›"
                textSize = 9f
                letterSpacing = 0.06f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                setPadding(UiStyle.dp(activity, 10), 0, 0, 0)
                setOnClickListener { openDeviceDetail(session) }
            }
            footerBar.addView(fullViewTv)
            footerBar.setOnClickListener {
                val nowExpanded = detailsContainer.visibility != View.VISIBLE
                detailsContainer.visibility = if (nowExpanded) View.VISIBLE else View.GONE
                toggleTv.text = if (nowExpanded) "HIDE DIAGNOSTICS ▴" else "DETAILS ▾"
                if (nowExpanded) expandedSessionIds.add(sessionKey) else expandedSessionIds.remove(sessionKey)
            }
            card.addView(UiStyle.createHairlineDivider(activity).apply {
                layoutParams = LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 1)).apply {
                    topMargin = UiStyle.dp(activity, 8)
                }
            })
            card.addView(footerBar)
            card.addView(detailsContainer)

            val resolvedAnchor = resolvedAnchors[sessionKey] ?: PositionAnchor(
                "${np.itemId}:${np.name}",
                pb.positionTicks,
                nowMs,
                isPaused
            )
            val liveInitialTicks = if (isPaused) {
                resolvedAnchor.baseTicks
            } else {
                val elapsedMs = (nowMs - resolvedAnchor.anchorElapsedMs).coerceIn(0L, 60_000L)
                resolvedAnchor.baseTicks + (elapsedMs * (HomeJellyfinFormatter.TICKS_PER_SECOND / 1000L))
            }
            val liveCappedTicks = if (pb.durationTicks != null && pb.durationTicks > 0L) {
                liveInitialTicks.coerceIn(0L, pb.durationTicks)
            } else {
                liveInitialTicks.coerceAtLeast(0L)
            }
            val livePermille = HomeJellyfinFormatter.formatProgressPermille(liveCappedTicks, pb.durationTicks)
            val livePct = (livePermille / 10).coerceIn(0, 100)
            elapsedTv.text = "${HomeJellyfinFormatter.formatTicksHms(liveCappedTicks)} / ${pb.durationLabel} · $livePct%"
            remainingTv.text = if (pb.durationTicks != null && pb.durationTicks > 0L) {
                "Rem ${HomeJellyfinFormatter.formatTicksHms((pb.durationTicks - liveCappedTicks).coerceAtLeast(0L))}"
            } else {
                ""
            }
            progressBar.progress = livePermille

            nowPlayingRenderers.add(
                NowPlayingCardHolder(
                    nowPlaying = np,
                    basePositionTicks = resolvedAnchor.baseTicks,
                    anchorElapsedMs = resolvedAnchor.anchorElapsedMs,
                    isPaused = isPaused,
                    progressBar = progressBar,
                    elapsedText = elapsedTv,
                    remainingText = remainingTv
                )
            )
            container.addView(card)
        }

        if (anyUnpaused) {
            mainHandler.postDelayed(tickerRunnable, 1000L)
        }
    }

    private fun buildExpandablePlaybackDetails(pb: PlaybackSession): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 2))
        }
        box.addView(UiStyle.createHairlineDivider(activity))

        fun addMiniGroup(title: String) {
            box.addView(TextView(activity).apply {
                text = title
                textSize = 9f
                letterSpacing = 0.08f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 2))
            })
        }

        fun addSpecLine(label: String, value: String, valueColor: Int = UiStyle.COLOR_PRIMARY_TEXT) {
            box.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 2))
                addView(TextView(activity).apply {
                    text = label
                    textSize = 10.5f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                }, LinearLayout.LayoutParams(0, -2, 0.42f))
                addView(TextView(activity).apply {
                    text = value
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(if (value == "Unknown" || value == "Not reported" || value == "Not applicable") UiStyle.COLOR_MUTED_TEXT else valueColor)
                    gravity = Gravity.END
                }, LinearLayout.LayoutParams(0, -2, 0.58f))
            })
        }

        val vColor = when (pb.videoMode) {
            PlaybackSession.StreamMode.DIRECT_PLAY -> PlaybackSession.COLOR_DIRECT_PLAY
            PlaybackSession.StreamMode.DIRECT_STREAM -> PlaybackSession.COLOR_DIRECT_STREAM
            PlaybackSession.StreamMode.TRANSCODING -> PlaybackSession.COLOR_TRANSCODING
            else -> PlaybackSession.COLOR_MUTED
        }
        val aColor = when (pb.audioMode) {
            PlaybackSession.StreamMode.DIRECT_PLAY -> PlaybackSession.COLOR_AUDIO
            PlaybackSession.StreamMode.DIRECT_STREAM -> PlaybackSession.COLOR_DIRECT_STREAM
            PlaybackSession.StreamMode.TRANSCODING -> PlaybackSession.COLOR_TRANSCODING
            else -> PlaybackSession.COLOR_MUTED
        }
        val sColor = when (pb.subtitleMode) {
            PlaybackSession.SubtitleMode.DIRECT -> PlaybackSession.COLOR_SUB_DIRECT
            PlaybackSession.SubtitleMode.TRANSCODING, PlaybackSession.SubtitleMode.BURNED_IN -> PlaybackSession.COLOR_SUB_BURN
            else -> PlaybackSession.COLOR_MUTED
        }

        if (pb.overallMode == PlaybackSession.PlaybackMode.TRANSCODING || pb.transcodeReasons.isNotEmpty()) {
            addMiniGroup(if (pb.overallMode == PlaybackSession.PlaybackMode.DIRECT_STREAM) "WHY REMUXING" else "WHY TRANSCODING")
            if (pb.transcodeReasons.isNotEmpty()) {
                for (reason in pb.transcodeReasons) {
                    box.addView(TextView(activity).apply {
                        text = "• $reason"
                        textSize = 10.5f
                        typeface = Typeface.MONOSPACE
                        setTextColor(PlaybackSession.COLOR_TRANSCODING)
                        setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 2))
                    })
                }
            } else {
                addSpecLine("Reason", "Not reported by Jellyfin", UiStyle.COLOR_MUTED_TEXT)
            }
            pb.conversionSummaryColored()?.let { conv ->
                box.addView(TextView(activity).apply {
                    text = conv
                    textSize = 10f
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setPadding(0, UiStyle.dp(activity, 3), 0, UiStyle.dp(activity, 2))
                })
            }
        }

        addMiniGroup("STREAM STATUS")
        addSpecLine("Video", pb.videoMode.label, vColor)
        addSpecLine("Audio", pb.audioMode.label, aColor)
        addSpecLine("Subtitle", pb.subtitleMode.label, sColor)

        addMiniGroup("VIDEO")
        addSpecLine("Source", "${pb.sourceVideo.codec} · ${pb.sourceVideo.resolution}", PlaybackSession.COLOR_VIDEO)
        addSpecLine("Aspect Ratio", pb.sourceVideo.aspectRatio, PlaybackSession.COLOR_RES)
        addSpecLine("Details", listOf(pb.sourceVideo.container, pb.sourceVideo.bitrate, pb.sourceVideo.frameRate, pb.sourceVideo.bitDepth).filter { it != "Unknown" }.joinToString(" · ").ifEmpty { "Unknown" })
        val hdrLineColor = when {
            pb.sourceVideo.hdrFormat == "Unknown" -> UiStyle.COLOR_MUTED_TEXT
            pb.sourceVideo.hdrFormat == "SDR" -> PlaybackSession.COLOR_SDR
            else -> PlaybackSession.COLOR_HDR
        }
        addSpecLine("HDR", pb.sourceVideo.hdrFormat, hdrLineColor)
        pb.outputVideo?.let { ov ->
            addSpecLine("Output", "${ov.codec} · ${ov.resolution} · ${ov.bitrate}", PlaybackSession.COLOR_TRANSCODING)
            ov.hdrConversionLabel?.let { hdrConv ->
                addSpecLine("HDR Output", hdrConv, if (hdrConv.contains("SDR")) PlaybackSession.COLOR_HDR else PlaybackSession.COLOR_TRANSCODING)
            }
        }

        addMiniGroup("AUDIO")
        val atmosTag = if (pb.sourceAudio.dolbyAtmosExplicit) " · Dolby Atmos" else ""
        addSpecLine("Source", "${pb.sourceAudio.codec} · ${pb.sourceAudio.channelsLabel}$atmosTag", PlaybackSession.COLOR_AUDIO)
        addSpecLine("Track", "${pb.sourceAudio.trackLabel} (${pb.sourceAudio.bitrate})")
        pb.outputAudio?.let { oa ->
            addSpecLine("Output", "${oa.codec} · ${oa.channelsLabel} · ${oa.bitrate}", PlaybackSession.COLOR_TRANSCODING)
        }

        addMiniGroup("SUBTITLE")
        addSpecLine("Track", pb.subtitle.trackLabel)
        addSpecLine("Format", "${pb.subtitle.format} · ${pb.subtitle.sourceKind}", if (pb.subtitle.format != "None" && pb.subtitle.format != "Unknown") sColor else UiStyle.COLOR_MUTED_TEXT)

        addMiniGroup("TRANSCODING & HW ACCEL")
        val hwStr = when (pb.hardwareAccel.enabled) {
            true -> "Enabled (${pb.hardwareAccel.backend})"
            false -> "Disabled (Software)"
            null -> pb.hardwareAccel.backend
        }
        addSpecLine("HW Accel", hwStr)
        addSpecLine("Decoder / Encoder", "${pb.hardwareAccel.decoder} / ${pb.hardwareAccel.encoder}")
        pb.transcodingProgressLabel?.let { addSpecLine("Progress", it) }
        if (pb.transcodeReasons.isNotEmpty()) {
            addSpecLine("Reason", pb.transcodeReasons.joinToString("; "), 0xFFF59E0B.toInt())
        }
        return box
    }

    private fun showPosterActionMenu(item: JellyfinApiClient.HomeMediaItem, fallbackType: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        val isEp = item.isEpisode() || fallbackType.equals("Episode", ignoreCase = true)
        val isSeries = item.isSeries() || fallbackType.equals("Series", ignoreCase = true)
        val typeLabel = HomeJellyfinFormatter.formatItemTypeLabel(item, fallbackType)
        val subtitle = buildString {
            if (isEp) {
                append(HomeJellyfinFormatter.formatEpisodeSeriesLine(item))
                HomeJellyfinFormatter.formatEpisodeCode(item.parentIndexNumber, item.indexNumber, item.indexNumberEnd)?.let {
                    append(" · ").append(it)
                }
                append(" · ").append(typeLabel)
            } else {
                append(typeLabel)
                if (item.productionYear != null && item.productionYear > 0) {
                    append(" · ").append(item.productionYear)
                }
            }
        }
        val displayTitle = if (isEp) HomeJellyfinFormatter.formatEpisodeTitleLine(item) else item.name

        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var dialogRef: Dialog? = null

        fun addActionRow(label: String, desc: String, onClick: () -> Unit): View {
            return LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = UiStyle.borderedRoundedDrawable(
                    UiStyle.COLOR_SURFACE_ELEVATED,
                    UiStyle.borderColor(),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 8)
                )
                setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
                isClickable = true
                isFocusable = true
                addView(TextView(activity).apply {
                    text = label
                    textSize = 12f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                })
                addView(TextView(activity).apply {
                    text = desc
                    textSize = 10.5f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                })
                setOnClickListener {
                    dialogRef?.dismiss()
                    onClick()
                }
            }
        }

        list.addView(addActionRow(
            "View Item Details",
            if (isSeries) "Inspect show seasons, episodes, and sizes"
            else "Inspect video quality, format, codecs, audio, and subtitles"
        ) {
            openItemDetailsDialog(item)
        }, LinearLayout.LayoutParams(-1, -2))

        list.addView(addActionRow("Refresh Metadata", "Trigger Jellyfin metadata and artwork refresh") {
            performMetadataRefresh(item)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 8) })

        list.addView(addActionRow(
            if (isEp) "Change Thumbnail" else "Change Poster",
            "Browse and apply alternative artwork from Jellyfin"
        ) {
            openChangePosterDialog(item)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 8) })

        val deleteLabel = when {
            isEp -> "Delete Episode"
            isSeries -> "Delete TV Series"
            else -> "Delete Movie"
        }
        val deleteRow = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(
                0xFF1B1214.toInt(),
                0xFF3F1D24.toInt(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 8)
            )
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
            isClickable = true
            isFocusable = true
            addView(TextView(activity).apply {
                text = deleteLabel
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(0xFFF43F5E.toInt())
            })
            addView(TextView(activity).apply {
                text = "Remove this item from Jellyfin library and storage"
                textSize = 10.5f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, UiStyle.dp(activity, 2), 0, 0)
            })
            setOnClickListener {
                dialogRef?.dismiss()
                confirmAndDeleteLibraryItem(item, fallbackType)
            }
        }
        list.addView(deleteRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 8) })

        dialogRef = UiStyle.showOledDialog(
            activity,
            displayTitle,
            subtitle,
            list,
            null,
            0,
            null,
            "CLOSE",
            null
        )
    }

    private fun performMetadataRefresh(item: JellyfinApiClient.HomeMediaItem) {
        if (!isServerReady()) {
            Toast.makeText(activity, "Start the Jellyfin server to refresh metadata.", Toast.LENGTH_SHORT).show()
            return
        }
        val progressDialog = UiStyle.showOledProgressDialog(
            activity,
            "Refreshing Metadata",
            "Requesting Jellyfin metadata refresh for ${item.name}..."
        )
        uiApiExecutor.execute {
            val res = JellyfinApiClient.refreshItemMetadata(activity, item.id, replaceAllImages = false)
            if (!res.success) {
                activity.runOnUiThread {
                    progressDialog.dismiss()
                    Toast.makeText(activity, "Metadata refresh failed: ${res.errorMessage}", Toast.LENGTH_LONG).show()
                }
                return@execute
            }

            try {
                Thread.sleep(1200L)
            } catch (_: InterruptedException) {}

            HomeImageCache.invalidateItem(activity, item.id)
            JellyfinApiClient.getItemDetails(activity, item.id)
            activity.runOnUiThread {
                progressDialog.dismiss()
                Toast.makeText(activity, "Metadata refreshed for ${item.name}", Toast.LENGTH_SHORT).show()
                onRequestLibraryRefresh()
            }
        }
    }

    private fun openChangePosterDialog(item: JellyfinApiClient.HomeMediaItem) {
        if (!isServerReady()) {
            Toast.makeText(activity, "Start the Jellyfin server to change poster.", Toast.LENGTH_SHORT).show()
            return
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        val statusTv = TextView(activity).apply {
            text = "Fetching available posters from Jellyfin..."
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 8))
        }
        content.addView(statusTv)

        val pb = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF1C1C20.toInt())
        }
        content.addView(pb, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 4)))

        val scroll = createBoundedScrollView((activity.resources.displayMetrics.heightPixels * 0.45).toInt())
        val choicesContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(choicesContainer)
        content.addView(scroll, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiStyle.dp(activity, 8)
        })

        val dialog = UiStyle.showOledDialog(
            activity,
            "Change Poster",
            item.name,
            content,
            null,
            0,
            null,
            "CANCEL",
            null
        )

        uiApiExecutor.execute {
            val remoteRes = JellyfinApiClient.getRemoteImages(activity, item.id, "Primary")
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                pb.visibility = View.GONE
                if (!remoteRes.success) {
                    statusTv.text = "Unable to retrieve artwork from Jellyfin: ${remoteRes.errorMessage}"
                    return@runOnUiThread
                }
                val images = remoteRes.data.orEmpty()
                if (images.isEmpty()) {
                    statusTv.text = "No alternative posters returned by Jellyfin providers."
                    return@runOnUiThread
                }
                statusTv.text = "Tap a poster below to apply it in Jellyfin:"
                val limited = images.take(18)
                limited.forEachIndexed { idx, img ->
                    val optionRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = UiStyle.borderedRoundedDrawable(
                            UiStyle.COLOR_SURFACE_ELEVATED,
                            UiStyle.borderColor(),
                            UiStyle.dp(activity, 1),
                            UiStyle.dp(activity, 8)
                        )
                        setPadding(UiStyle.dp(activity, 10), UiStyle.dp(activity, 8), UiStyle.dp(activity, 10), UiStyle.dp(activity, 8))
                        isClickable = true
                        isFocusable = true
                        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                            if (idx > 0) topMargin = UiStyle.dp(activity, 8)
                        }
                    }

                    val thumbW = UiStyle.dp(activity, 48)
                    val thumbH = UiStyle.dp(activity, 72)
                    val thumbIv = ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        background = UiStyle.roundedDrawable(UiStyle.COLOR_BG, UiStyle.dp(activity, 6))
                    }
                    HomeImageCache.loadPreviewIntoView(
                        context = activity,
                        executor = bgExecutor,
                        imageView = thumbIv,
                        itemId = item.id,
                        imageUrl = img.url,
                        reqWidthPx = thumbW * 2,
                        reqHeightPx = thumbH * 2
                    )
                    optionRow.addView(thumbIv, LinearLayout.LayoutParams(thumbW, thumbH).apply {
                        rightMargin = UiStyle.dp(activity, 12)
                    })

                    val metaCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    metaCol.addView(TextView(activity).apply {
                        text = img.providerName ?: "Jellyfin Poster #${idx + 1}"
                        textSize = 12.5f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                    })
                    val dims = if (img.width != null && img.height != null && img.width > 0) "${img.width}x${img.height}" else null
                    val lang = img.language?.uppercase(Locale.ROOT)
                    val rating = img.communityRating?.takeIf { it > 0.0 }?.let { String.format(Locale.US, "%.1f★", it) }
                    val sub = listOfNotNull(dims, lang, rating).joinToString(" · ").ifEmpty { "Primary poster" }
                    metaCol.addView(TextView(activity).apply {
                        text = sub
                        textSize = 11f
                        setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                        setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                    })
                    optionRow.addView(metaCol, LinearLayout.LayoutParams(0, -2, 1.0f))

                    optionRow.setOnClickListener {
                        dialog.dismiss()
                        applySelectedPoster(item, img)
                    }
                    choicesContainer.addView(optionRow)
                }
            }
        }
    }

    private fun applySelectedPoster(item: JellyfinApiClient.HomeMediaItem, image: JellyfinApiClient.RemoteImageInfo) {
        val progress = UiStyle.showOledProgressDialog(
            activity,
            "Updating Poster",
            "Applying selected poster through Jellyfin..."
        )
        uiApiExecutor.execute {
            val applyRes = JellyfinApiClient.applyRemoteImage(activity, item.id, image.url, "Primary")
            if (applyRes.success) {
                HomeImageCache.invalidateItem(activity, item.id)
                try {
                    Thread.sleep(500L)
                } catch (_: InterruptedException) {}
            }
            activity.runOnUiThread {
                progress.dismiss()
                if (applyRes.success) {
                    Toast.makeText(activity, "Poster updated for ${item.name}", Toast.LENGTH_SHORT).show()
                    onRequestLibraryRefresh()
                } else {
                    Toast.makeText(activity, "Failed to update poster: ${applyRes.errorMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun openItemDetailsDialog(initialItem: JellyfinApiClient.HomeMediaItem) {
        val bodyLayout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val isSeriesRoot = initialItem.isSeries()
        val maxScrollRatio = if (isSeriesRoot) 0.62 else 0.54
        val scroll = createBoundedScrollView((activity.resources.displayMetrics.heightPixels * maxScrollRatio).toInt()).apply {
            addView(bodyLayout)
        }

        val loadedEpisodes = ArrayList<JellyfinApiClient.HomeMediaItem>()
        val expandedSeasonKeys = HashSet<String>()
        val serverOnline = isServerReady()
        var episodesLoaded = false
        var episodesLoading = isSeriesRoot && serverOnline
        var cacheEpisodesLoading = isSeriesRoot && !serverOnline
        var episodesError: String? = null
        var hasMoreEpisodes = false
        var latestDetailItem = initialItem
        var dialogRef: Dialog? = null
        var renderRef: ((JellyfinApiClient.HomeMediaItem, Boolean, String?) -> Unit)? = null

        fun addMiniSectionTitle(label: String) {
            bodyLayout.addView(TextView(activity).apply {
                text = label
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                letterSpacing = 0.06f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, 0, 0, UiStyle.dp(activity, 4))
            })
        }

        fun addDetailLine(textValue: String, muted: Boolean = false) {
            bodyLayout.addView(TextView(activity).apply {
                text = textValue
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(if (muted) UiStyle.COLOR_MUTED_TEXT else 0xFFE4E4E7.toInt())
                setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 2))
            })
        }

        fun fetchSeriesEpisodesPage(startIndex: Int) {
            val d = dialogRef ?: return
            if (!d.isShowing) return
            episodesLoading = true
            episodesError = null
            renderRef?.invoke(latestDetailItem, false, null)
            uiApiExecutor.execute {
                val pageSize = 100
                val res = JellyfinApiClient.getSeriesEpisodes(activity, initialItem.id, pageSize, startIndex)
                activity.runOnUiThread {
                    if (!d.isShowing) return@runOnUiThread
                    episodesLoading = false
                    if (res.success && res.data != null) {
                        if (startIndex == 0) {
                            loadedEpisodes.clear()
                        }
                        val existingIds = loadedEpisodes.map { it.id }.toHashSet()
                        for (ep in res.data) {
                            if (existingIds.add(ep.id)) loadedEpisodes.add(ep)
                        }
                        episodesLoaded = true
                        cacheEpisodesLoading = false
                        hasMoreEpisodes = res.data.size >= pageSize
                        if (expandedSeasonKeys.isEmpty() && loadedEpisodes.isNotEmpty()) {
                            val groups = HomeJellyfinFormatter.groupEpisodesBySeason(loadedEpisodes)
                            if (groups.isNotEmpty()) expandedSeasonKeys.add(groups.first().key)
                        }
                        val snapshotCopy = ArrayList(loadedEpisodes)
                        bgExecutor.execute {
                            HomeLibrarySnapshotCache.saveSeriesEpisodes(activity, initialItem.id, snapshotCopy)
                        }
                    } else {
                        episodesError = res.errorMessage.ifBlank { "Unable to load episodes." }
                    }
                    renderRef?.invoke(latestDetailItem, false, null)
                }
            }
        }

        fun renderSeasonsAndEpisodes() {
            bodyLayout.addView(UiStyle.createDivider(activity, 10))
            addMiniSectionTitle("SEASONS & EPISODES")
            if ((episodesLoading || cacheEpisodesLoading) && loadedEpisodes.isEmpty()) {
                addDetailLine(
                    if (episodesLoading) "Loading seasons and episodes..." else "Loading cached seasons and episodes...",
                    muted = true
                )
                return
            }
            if (!episodesError.isNullOrBlank() && loadedEpisodes.isEmpty()) {
                addDetailLine(episodesError!!, muted = true)
                return
            }
            if (!isServerReady() && loadedEpisodes.isEmpty()) {
                addDetailLine("Start the Jellyfin server to browse seasons and episodes.", muted = true)
                return
            }
            if (loadedEpisodes.isEmpty()) {
                addDetailLine(if (episodesLoaded) "No episodes found." else "Loading...", muted = true)
                return
            }

            val groups = HomeJellyfinFormatter.groupEpisodesBySeason(loadedEpisodes)
            val thumbW = UiStyle.dp(activity, 76)
            val thumbH = UiStyle.dp(activity, 43)

            groups.forEachIndexed { gIdx, group ->
                val isExpanded = expandedSeasonKeys.contains(group.key)
                val header = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = UiStyle.borderedRoundedDrawable(
                        UiStyle.COLOR_SURFACE_ELEVATED,
                        UiStyle.borderColor(),
                        UiStyle.dp(activity, 1),
                        UiStyle.dp(activity, 8)
                    )
                    setPadding(UiStyle.dp(activity, 10), UiStyle.dp(activity, 8), UiStyle.dp(activity, 10), UiStyle.dp(activity, 8))
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                        if (gIdx > 0) topMargin = UiStyle.dp(activity, 8)
                    }
                    setOnClickListener {
                        if (expandedSeasonKeys.contains(group.key)) {
                            expandedSeasonKeys.remove(group.key)
                        } else {
                            expandedSeasonKeys.add(group.key)
                        }
                        renderRef?.invoke(latestDetailItem, false, null)
                    }
                }
                header.addView(TextView(activity).apply {
                    text = group.title
                    textSize = 11.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                }, LinearLayout.LayoutParams(0, -2, 1.0f))
                val epCountLabel = if (group.episodes.size == 1) "1 ep" else "${group.episodes.size} eps"
                val seasonBytes = group.episodes.sumOf { it.sizeBytes() ?: 0L }
                val seasonMeta = if (seasonBytes > 0L) {
                    "$epCountLabel · ${UiStyle.formatBytes(seasonBytes)}"
                } else {
                    epCountLabel
                }
                header.addView(TextView(activity).apply {
                    text = "$seasonMeta  ${if (isExpanded) "▾" else "▸"}"
                    textSize = 10f
                    typeface = Typeface.MONOSPACE
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                })
                bodyLayout.addView(header)

                if (isExpanded) {
                    group.episodes.forEach { ep ->
                        val epRow = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            background = UiStyle.borderedRoundedDrawable(
                                UiStyle.COLOR_BG,
                                UiStyle.borderColor(),
                                UiStyle.dp(activity, 1),
                                UiStyle.dp(activity, 8)
                            )
                            setPadding(UiStyle.dp(activity, 8), UiStyle.dp(activity, 7), UiStyle.dp(activity, 8), UiStyle.dp(activity, 7))
                            isClickable = true
                            isFocusable = true
                            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                                topMargin = UiStyle.dp(activity, 5)
                            }
                            setOnClickListener {
                                openItemDetailsDialog(ep)
                            }
                        }

                        val thumbFrame = FrameLayout(activity).apply {
                            background = UiStyle.roundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.dp(activity, 5))
                            clipToPadding = true
                            clipChildren = true
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                                clipToOutline = true
                            }
                        }
                        val epIv = ImageView(activity).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                        }
                        thumbFrame.addView(epIv, FrameLayout.LayoutParams(-1, -1))
                        val primaryTarget = ep.episodeArtworkTarget()
                        val fbTarget = ep.seriesFallbackArtworkTarget()
                        if (primaryTarget != null) {
                            val (tId, tTag) = primaryTarget
                            val reqEp = JellyfinApiClient.buildPrimaryImageEndpoint(tId, tTag, thumbH * 2)
                            val fbEp = fbTarget?.let { (fId, fTag) ->
                                JellyfinApiClient.buildPrimaryImageEndpoint(fId, fTag, thumbH * 2)
                            }
                            HomeImageCache.loadImageIntoView(
                                context = activity,
                                executor = bgExecutor,
                                imageView = epIv,
                                itemId = tId,
                                endpointOrUrl = reqEp,
                                tag = tTag ?: "default",
                                reqWidthPx = thumbW,
                                reqHeightPx = thumbH,
                                variant = "ep_list",
                                allowNetwork = isServerReady(),
                                fallbackItemId = fbTarget?.first,
                                fallbackEndpointOrUrl = fbEp,
                                fallbackTag = fbTarget?.second
                            )
                        }
                        if (ep.played) {
                            epIv.alpha = 0.72f
                            val tickBadge = ImageView(activity).apply {
                                setImageResource(R.drawable.ic_check)
                                setColorFilter(Color.BLACK)
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                val pad = UiStyle.dp(activity, 1)
                                setPadding(pad, pad, pad, pad)
                                background = UiStyle.roundedDrawable(0xEBFFFFFF.toInt(), UiStyle.dp(activity, 3))
                                contentDescription = "Watched"
                            }
                            thumbFrame.addView(tickBadge, FrameLayout.LayoutParams(UiStyle.dp(activity, 12), UiStyle.dp(activity, 12)).apply {
                                gravity = Gravity.TOP or Gravity.END
                                topMargin = UiStyle.dp(activity, 3)
                                rightMargin = UiStyle.dp(activity, 3)
                            })
                        }
                        val epPermille = HomeJellyfinFormatter.computeItemProgressPermille(ep)
                        if (epPermille in 1..999) {
                            val pb = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                                max = 1000
                                progress = epPermille
                                progressTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
                                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x88000000.toInt())
                            }
                            thumbFrame.addView(pb, FrameLayout.LayoutParams(-1, UiStyle.dp(activity, 2)).apply {
                                gravity = Gravity.BOTTOM
                            })
                        }
                        epRow.addView(thumbFrame, LinearLayout.LayoutParams(thumbW, thumbH).apply {
                            rightMargin = UiStyle.dp(activity, 10)
                        })

                        val epCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                        epCol.addView(TextView(activity).apply {
                            text = HomeJellyfinFormatter.formatEpisodeTitleLine(ep)
                            textSize = 11f
                            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                            setTextColor(if (ep.played) UiStyle.COLOR_SECONDARY_TEXT else UiStyle.COLOR_PRIMARY_TEXT)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        epCol.addView(TextView(activity).apply {
                            val sizeLabel = ep.sizeBytes()?.let { UiStyle.formatBytes(it) }
                            val baseMeta = HomeJellyfinFormatter.formatItemMetaLine(ep)
                            text = if (sizeLabel != null) "$baseMeta · $sizeLabel" else baseMeta
                            textSize = 9.5f
                            typeface = Typeface.MONOSPACE
                            setTextColor(UiStyle.COLOR_MUTED_TEXT)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                        })
                        epRow.addView(epCol, LinearLayout.LayoutParams(0, -2, 1.0f))

                        epRow.addView(TextView(activity).apply {
                            text = "›"
                            textSize = 14f
                            setTextColor(UiStyle.COLOR_MUTED_TEXT)
                            setPadding(UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 2), 0)
                        })
                        bodyLayout.addView(epRow)
                    }
                }
            }

            if (hasMoreEpisodes) {
                val loadMore = UiStyle.createActionButton(
                    activity,
                    if (episodesLoading) "LOADING..." else "LOAD MORE EPISODES",
                    UiStyle.COLOR_SURFACE_ELEVATED,
                    UiStyle.COLOR_PRIMARY_TEXT
                ).apply {
                    isEnabled = !episodesLoading
                    setOnClickListener { fetchSeriesEpisodesPage(loadedEpisodes.size) }
                }
                bodyLayout.addView(loadMore, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 34)).apply {
                    topMargin = UiStyle.dp(activity, 8)
                })
            }
        }

        fun renderDetails(item: JellyfinApiClient.HomeMediaItem, isLoading: Boolean, errorMsg: String? = null) {
            latestDetailItem = item
            bodyLayout.removeAllViews()
            val primarySource = item.mediaSources.firstOrNull()
            val streams = primarySource?.streams.orEmpty()
            val videoStream = streams.firstOrNull { it.type.equals("Video", ignoreCase = true) }
            val audioStreams = streams.filter { it.type.equals("Audio", ignoreCase = true) }
            val subtitleStreams = streams.filter { it.type.equals("Subtitle", ignoreCase = true) }

            if (item.isEpisode()) {
                val epThumbW = UiStyle.dp(activity, 132)
                val epThumbH = UiStyle.dp(activity, 74)
                val epHeader = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, UiStyle.dp(activity, 8))
                }
                val epThumbFrame = FrameLayout(activity).apply {
                    background = UiStyle.roundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.dp(activity, 6))
                    clipToPadding = true
                    clipChildren = true
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                        clipToOutline = true
                    }
                }
                val epIv = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                epThumbFrame.addView(epIv, FrameLayout.LayoutParams(-1, -1))
                val primaryTarget = item.episodeArtworkTarget()
                val fbTarget = item.seriesFallbackArtworkTarget()
                if (primaryTarget != null) {
                    val (tId, tTag) = primaryTarget
                    val reqEp = JellyfinApiClient.buildPrimaryImageEndpoint(tId, tTag, epThumbH * 2)
                    val fbEp = fbTarget?.let { (fId, fTag) ->
                        JellyfinApiClient.buildPrimaryImageEndpoint(fId, fTag, epThumbH * 2)
                    }
                    HomeImageCache.loadImageIntoView(
                        context = activity,
                        executor = bgExecutor,
                        imageView = epIv,
                        itemId = tId,
                        endpointOrUrl = reqEp,
                        tag = tTag ?: "default",
                        reqWidthPx = epThumbW,
                        reqHeightPx = epThumbH,
                        variant = "ep_detail",
                        allowNetwork = isServerReady(),
                        fallbackItemId = fbTarget?.first,
                        fallbackEndpointOrUrl = fbEp,
                        fallbackTag = fbTarget?.second
                    )
                }
                epHeader.addView(epThumbFrame, LinearLayout.LayoutParams(epThumbW, epThumbH).apply {
                    rightMargin = UiStyle.dp(activity, 12)
                })
                val epHeadCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                epHeadCol.addView(TextView(activity).apply {
                    text = HomeJellyfinFormatter.formatEpisodeSeriesLine(item)
                    textSize = 10f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                })
                epHeadCol.addView(TextView(activity).apply {
                    text = HomeJellyfinFormatter.formatEpisodeTitleLine(item)
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, UiStyle.dp(activity, 2), 0, 0)
                })
                epHeadCol.addView(TextView(activity).apply {
                    text = HomeJellyfinFormatter.formatItemMetaLine(item)
                    textSize = 10f
                    typeface = Typeface.MONOSPACE
                    setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                    setPadding(0, UiStyle.dp(activity, 3), 0, 0)
                })
                epHeader.addView(epHeadCol, LinearLayout.LayoutParams(0, -2, 1.0f))
                bodyLayout.addView(epHeader)
            }

            if (item.isSeries()) {
                item.childCount?.let { bodyLayout.addView(UiStyle.createSpecRow(activity, "Seasons", it.toString())) }
                val epTotal = item.recursiveItemCount ?: loadedEpisodes.size.takeIf { episodesLoaded && it > 0 }
                epTotal?.let { bodyLayout.addView(UiStyle.createSpecRow(activity, "Episodes", it.toString())) }
                val totalSeriesBytes = loadedEpisodes.sumOf { it.sizeBytes() ?: 0L }
                if (totalSeriesBytes > 0L) {
                    bodyLayout.addView(UiStyle.createSpecRow(activity, "Total Size", UiStyle.formatBytes(totalSeriesBytes)))
                }
                renderSeasonsAndEpisodes()
                return
            }

            if (item.isEpisode()) {
                item.seriesName?.let { bodyLayout.addView(UiStyle.createSpecRow(activity, "Series", it)) }
                HomeJellyfinFormatter.formatEpisodeCode(item.parentIndexNumber, item.indexNumber, item.indexNumberEnd)?.let {
                    bodyLayout.addView(UiStyle.createSpecRow(activity, "Episode", it))
                }
                item.seasonName?.let { bodyLayout.addView(UiStyle.createSpecRow(activity, "Season", it)) }
            }

            val permille = HomeJellyfinFormatter.computeItemProgressPermille(item)
            val totalTicks = primarySource?.runTimeTicks ?: item.runTimeTicks
            if (permille in 1..999) {
                val posStr = if (item.playbackPositionTicks > 0L) HomeJellyfinFormatter.formatTicksHms(item.playbackPositionTicks) else null
                val totalStr = totalTicks?.takeIf { it > 0L }?.let { HomeJellyfinFormatter.formatTicksHms(it) }
                val progLabel = if (posStr != null && totalStr != null) {
                    "${permille / 10}% ($posStr / $totalStr)"
                } else {
                    "${permille / 10}%"
                }
                bodyLayout.addView(UiStyle.createSpecRow(activity, "Progress", progLabel))
                HomeJellyfinFormatter.computeRemainingTicks(item.playbackPositionTicks, totalTicks)?.let { rem ->
                    bodyLayout.addView(UiStyle.createSpecRow(activity, "Remaining", HomeJellyfinFormatter.formatTicksHms(rem)))
                }
            }

            val containerRaw = (primarySource?.container ?: item.container)?.uppercase(Locale.ROOT)
            containerRaw?.let { bodyLayout.addView(UiStyle.createSpecRow(activity, "Format / Container", it)) }

            val qualityLabel = if (videoStream != null) {
                HomeJellyfinFormatter.formatResolutionQuality(videoStream.width, videoStream.height)
            } else {
                null
            }
            qualityLabel?.let { bodyLayout.addView(UiStyle.createSpecRow(activity, "Video Quality", it)) }

            if (videoStream != null) {
                bodyLayout.addView(
                    UiStyle.createSpecRow(activity, "Video Codec", HomeJellyfinFormatter.formatVideoCodecSummary(videoStream))
                )
                val ratioLabel = PlaybackSession.resolveAspectRatio(videoStream)
                if (ratioLabel != "Unknown") {
                    bodyLayout.addView(UiStyle.createSpecRow(activity, "Aspect Ratio", ratioLabel))
                }
                val rateParts = listOfNotNull(
                    HomeJellyfinFormatter.formatBitrate(videoStream.bitRate ?: primarySource?.bitrate),
                    HomeJellyfinFormatter.formatFrameRate(videoStream.frameRate)
                ).joinToString(" · ").takeIf { it.isNotEmpty() }
                rateParts?.let { bodyLayout.addView(UiStyle.createSpecRow(activity, "Stream Rate", it)) }
            }

            primarySource?.sizeBytes?.let { bytes ->
                bodyLayout.addView(UiStyle.createSpecRow(activity, "File Size", UiStyle.formatBytes(bytes)))
            }
            HomeJellyfinFormatter.formatRuntimeShort(primarySource?.runTimeTicks ?: item.runTimeTicks)?.let { rt ->
                bodyLayout.addView(UiStyle.createSpecRow(activity, "Duration", rt))
            }

            if (audioStreams.isNotEmpty()) {
                bodyLayout.addView(UiStyle.createDivider(activity, 8))
                addMiniSectionTitle("AUDIO CODECS (${audioStreams.size})")
                audioStreams.forEachIndexed { idx, s ->
                    addDetailLine(HomeJellyfinFormatter.formatAudioTrackSummary(s, idx))
                }
            } else if (!isLoading && !item.isSeries()) {
                bodyLayout.addView(UiStyle.createDivider(activity, 8))
                addMiniSectionTitle("AUDIO CODECS")
                addDetailLine("Unavailable", muted = true)
            }

            if (!item.isSeries() || subtitleStreams.isNotEmpty()) {
                bodyLayout.addView(UiStyle.createDivider(activity, 8))
                addMiniSectionTitle("SUBTITLE CODECS (${subtitleStreams.size})")
                if (subtitleStreams.isEmpty()) {
                    addDetailLine(if (isLoading) "Loading..." else "None", muted = true)
                } else {
                    subtitleStreams.forEachIndexed { idx, s ->
                        addDetailLine(HomeJellyfinFormatter.formatSubtitleTrackSummary(s, idx))
                    }
                }
            }

            val filePath = primarySource?.path ?: item.path
            if (!filePath.isNullOrBlank()) {
                bodyLayout.addView(UiStyle.createDivider(activity, 8))
                addMiniSectionTitle("MEDIA FILE")
                val fileName = filePath.substringAfterLast('/').substringAfterLast('\\')
                if (fileName.isNotBlank() && fileName != filePath) {
                    addDetailLine(fileName)
                }
                addDetailLine(filePath, muted = true)
            }

            if (isLoading && primarySource == null) {
                bodyLayout.addView(UiStyle.createDivider(activity, 8))
                addDetailLine("Loading codec and stream details...", muted = true)
            } else if (!errorMsg.isNullOrBlank() && primarySource == null) {
                bodyLayout.addView(UiStyle.createDivider(activity, 8))
                addDetailLine(errorMsg, muted = true)
            }
        }
        renderRef = ::renderDetails

        val isEp = initialItem.isEpisode()
        renderDetails(
            initialItem,
            isLoading = serverOnline && initialItem.mediaSources.isEmpty(),
            errorMsg = if (!serverOnline && initialItem.mediaSources.isEmpty()) "Start the Jellyfin server to load stream details." else null
        )
        val dialogTitle = if (isEp) HomeJellyfinFormatter.formatEpisodeTitleLine(initialItem) else initialItem.name
        val subtitleText = buildString {
            if (isEp) {
                append(HomeJellyfinFormatter.formatEpisodeSeriesLine(initialItem))
                append(" · ").append(HomeJellyfinFormatter.formatItemTypeLabel(initialItem))
            } else {
                append(HomeJellyfinFormatter.formatItemTypeLabel(initialItem))
                initialItem.productionYear?.takeIf { it > 0 }?.let { append(" · ").append(it) }
            }
            append(" · Media Info")
        }

        val dialogHolder = arrayOfNulls<Dialog>(1)
        val wrapper = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        wrapper.addView(scroll, LinearLayout.LayoutParams(-1, -2))
        val btnDeleteInline = UiStyle.createActionButton(
            activity,
            "DELETE FROM LIBRARY",
            0xFF3F1D24.toInt(),
            0xFFF43F5E.toInt()
        ).apply {
            setOnClickListener {
                dialogHolder[0]?.dismiss()
                confirmAndDeleteLibraryItem(initialItem, initialItem.type)
            }
        }
        wrapper.addView(btnDeleteInline, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 38)).apply {
            topMargin = UiStyle.dp(activity, 10)
        })

        val dialog = UiStyle.showOledDialog(
            activity,
            dialogTitle,
            subtitleText,
            wrapper,
            null,
            0,
            null,
            "CLOSE",
            null
        )
        dialogHolder[0] = dialog
        dialogRef = dialog

        if (isSeriesRoot) {
            bgExecutor.execute {
                val cached = HomeLibrarySnapshotCache.loadSeriesEpisodes(activity, initialItem.id)
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    cacheEpisodesLoading = false
                    if (!episodesLoaded && cached.isNotEmpty()) {
                        loadedEpisodes.clear()
                        loadedEpisodes.addAll(cached)
                        episodesLoaded = true
                        if (expandedSeasonKeys.isEmpty()) {
                            val groups = HomeJellyfinFormatter.groupEpisodesBySeason(loadedEpisodes)
                            if (groups.isNotEmpty()) expandedSeasonKeys.add(groups.first().key)
                        }
                        renderDetails(latestDetailItem, isLoading = false)
                    } else if (loadedEpisodes.isEmpty()) {
                        renderDetails(latestDetailItem, isLoading = false)
                    }
                }
            }
        } else if (!serverOnline && isEp && initialItem.mediaSources.isEmpty() && !initialItem.seriesId.isNullOrBlank()) {
            bgExecutor.execute {
                val cachedMatch = HomeLibrarySnapshotCache.loadSeriesEpisodes(activity, initialItem.seriesId)
                    .firstOrNull { it.id == initialItem.id && it.mediaSources.isNotEmpty() }
                if (cachedMatch != null) {
                    activity.runOnUiThread {
                        if (dialog.isShowing) {
                            renderDetails(cachedMatch, isLoading = false)
                        }
                    }
                }
            }
        }

        if (serverOnline) {
            if (isSeriesRoot) {
                fetchSeriesEpisodesPage(0)
            }
            uiApiExecutor.execute {
                val fresh = JellyfinApiClient.getItemDetails(activity, initialItem.id)
                activity.runOnUiThread {
                    if (dialog.isShowing) {
                        if (fresh.success && fresh.data != null) {
                            val merged = HomeJellyfinFormatter.mergeEpisodeDetailsPreservingIdentity(initialItem, fresh.data)
                            renderDetails(merged, isLoading = false)
                            if (merged.isEpisode()) {
                                bgExecutor.execute {
                                    HomeLibrarySnapshotCache.updateCachedEpisode(activity, merged)
                                }
                            }
                        } else {
                            renderDetails(
                                initialItem,
                                isLoading = false,
                                errorMsg = fresh.errorMessage.takeIf { it.isNotBlank() }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun confirmAndDeleteLibraryItem(item: JellyfinApiClient.HomeMediaItem, fallbackType: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!isServerReady()) {
            Toast.makeText(activity, "Start the Jellyfin server to delete this item.", Toast.LENGTH_SHORT).show()
            return
        }
        val typeName = when {
            item.isEpisode() || fallbackType.equals("Episode", ignoreCase = true) -> "episode"
            item.isSeries() || fallbackType.equals("Series", ignoreCase = true) -> "TV series"
            else -> "movie"
        }
        val msg = TextView(activity).apply {
            text = "Delete $typeName \"${item.name}\" from Jellyfin library and remove its files from storage? This cannot be undone."
            textSize = 12f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
        }
        UiStyle.showOledDialog(
            activity,
            "Delete Item",
            item.name,
            msg,
            "DELETE",
            UiStyle.COLOR_DANGER,
            Runnable {
                val progress = UiStyle.showOledProgressDialog(
                    activity,
                    "Deleting Item",
                    "Removing ${item.name} from Jellyfin..."
                )
                uiApiExecutor.execute {
                    val res = JellyfinApiClient.deleteLibraryItem(activity, item.id)
                    if (res.success) {
                        HomeImageCache.invalidateItem(activity, item.id)
                    }
                    activity.runOnUiThread {
                        progress.dismiss()
                        if (res.success) {
                            Toast.makeText(activity, "Deleted ${item.name}", Toast.LENGTH_SHORT).show()
                            onRequestLibraryRefresh()
                        } else {
                            Toast.makeText(activity, "Delete failed: ${res.errorMessage}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            },
            "CANCEL",
            null
        )
    }

    private fun openDeviceDetail(session: JellyfinApiClient.SessionInfo) {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            activity.startActivity(DeviceDetailActivity.createIntent(activity, session))
        } catch (t: Throwable) {
            Toast.makeText(activity, "Unable to open device details: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun createBoundedScrollView(maxHeightPx: Int): ScrollView {
        return object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxSpec = View.MeasureSpec.makeMeasureSpec(maxHeightPx, View.MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, maxSpec)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
    }
}
