package com.fishbowl.app.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.fishbowl.app.BackupRestoreManager
import com.fishbowl.app.BuildConfig
import com.fishbowl.app.JellyfinBootstrapper
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.JellyfinServerService
import com.fishbowl.app.JellyfinWebActivity
import com.fishbowl.app.NetworkUtils
import com.fishbowl.app.PasswordResetManager
import com.fishbowl.app.R
import com.fishbowl.app.core.AppPaths
import com.fishbowl.app.importer.MovieImportActivity
import com.fishbowl.app.jellyfin.JellyfinApiClient
import com.fishbowl.app.jellyfin.JellyfinLibrarySync
import com.fishbowl.app.jellyfin.PendingLibraryStore
import com.fishbowl.app.repair.MkvRepairService
import com.fishbowl.app.security.FishbowlSecurityManager
import com.fishbowl.app.widget.FishbowlWidgetProvider
import com.fishbowl.app.FishbowlQuickSettingsTileService
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Modular Kotlin UI screen for Tab 0 (Home Dashboard, streaming endpoints, startup progress,
 * error explanation banner, and bottom server control dock).
 */
class HomeScreen(
    private val activity: Activity,
    private val controller: JellyfinController?,
    private val bgExecutor: ExecutorService,
    private val onServerAction: ServerActionCallback,
    private val onReinstallRuntime: Runnable,
    private val onClearCache: Runnable,
    private val onOpenLogsTab: Runnable
) {
    fun interface ServerActionCallback {
        fun onAction(action: String)
    }

    data class ErrorSummary(
        val category: String,
        val whatHappened: String,
        val whyItHappened: String,
        val howToFix: String,
        val isStorageFull: Boolean
    )

    companion object {
        private const val BUTTON_DEBOUNCE_MS = 1500L
        private const val STARTUP_READY_GRACE_MS = 1500L

        @JvmStatic
        fun formatUptime(uptimeSeconds: Long): String {
            val safe = maxOf(0L, uptimeSeconds)
            val h = safe / 3600
            val m = (safe % 3600) / 60
            val s = safe % 60
            return when {
                h > 0 -> String.format(Locale.ROOT, "%dh %dm %ds", h, m, s)
                m > 0 -> String.format(Locale.ROOT, "%dm %ds", m, s)
                else -> String.format(Locale.ROOT, "%ds", s)
            }
        }

        @JvmStatic
        fun classifyError(
            state: JellyfinController.State,
            lastError: String?,
            availableInternalMb: Long
        ): ErrorSummary {
            val errStr = lastError.orEmpty()
            val lower = errStr.lowercase(Locale.ROOT)
            val isStorageFull = availableInternalMb < 50 ||
                lower.contains("storage is full") ||
                lower.contains("disk is full") ||
                lower.contains("sqlite_full") ||
                lower.contains("enospc")

            if (isStorageFull) {
                return ErrorSummary(
                    category = "STORAGE FULL",
                    whatHappened = "Phone internal storage is nearly full (< 50 MB free).",
                    whyItHappened = "Jellyfin needs free storage to write its database and logs safely.",
                    howToFix = "1. Tap CLEAR CACHE & FREE SPACE below.\n2. Free space in Android Storage Settings.\n3. Start the server again once at least 100 MB is free.",
                    isStorageFull = true
                )
            }

            return when {
                errStr.contains("8096") || lower.contains("port") -> ErrorSummary(
                    category = "PORT IN USE",
                    whatHappened = "Jellyfin port 8096 is already being used by another process.",
                    whyItHappened = "A previous server instance or another app is holding TCP port 8096.",
                    howToFix = "1. Tap START SERVER or RESTART to reclaim the port.\n2. Close any duplicate media server apps.",
                    isStorageFull = false
                )
                state == JellyfinController.State.CRASH_LOOP || lower.contains("crash loop") -> ErrorSummary(
                    category = "CRASH LOOP",
                    whatHappened = "Jellyfin stopped repeatedly during startup.",
                    whyItHappened = "Repeated startup failures triggered crash-loop protection to avoid battery drain.",
                    howToFix = "1. Tap RESET CRASH LOOP below.\n2. Check the Logs tab for details.\n3. Use Settings -> Clean Reinstall Runtime if runtime files look damaged.",
                    isStorageFull = false
                )
                lower.contains("bootstrap") || lower.contains("extract") || lower.contains("runtime") -> ErrorSummary(
                    category = "SETUP ERROR",
                    whatHappened = "Jellyfin runtime setup did not finish cleanly.",
                    whyItHappened = "Archive extraction was interrupted or device storage ran low.",
                    howToFix = "1. Keep at least 1 GB free internal storage.\n2. Check Storage permission in Settings.\n3. Tap REINSTALL RUNTIME to unpack fresh files.",
                    isStorageFull = false
                )
                errStr.contains("139") || errStr.contains("137") || lower.contains("sigkill") || lower.contains("sigsegv") -> ErrorSummary(
                    category = "STOPPED BY ANDROID",
                    whatHappened = "Android stopped the Jellyfin process in the background.",
                    whyItHappened = "Android battery management or low RAM closed the background server.",
                    howToFix = "1. Tap START SERVER to launch again.\n2. Enable Battery Optimization Exemption in Settings.",
                    isStorageFull = false
                )
                else -> ErrorSummary(
                    category = "STARTUP ISSUE",
                    whatHappened = "Jellyfin exited before finishing startup (${state.name}).",
                    whyItHappened = if (errStr.isEmpty()) "The server did not finish responding on port 8096." else errStr,
                    howToFix = "1. Tap START SERVER to try again.\n2. Review the Logs tab or copy details for support.",
                    isStorageFull = false
                )
            }
        }
    }

    private var statusBadge: TextView? = null
    private var healthUptimeText: TextView? = null
    private var clientEndpointsContainer: LinearLayout? = null
    private var lanIpValueText: TextView? = null
    private var homeLinkedAccountValueText: TextView? = null
    private var rowAccountView: View? = null

    private var startupProgressCard: View? = null
    private var startupProgressHeader: TextView? = null
    private var startupProgressBar: ProgressBar? = null
    private var txtStage1: TextView? = null
    private var txtStage2: TextView? = null
    private var txtStage3: TextView? = null
    private var txtStage4: TextView? = null
    private var txtStage5: TextView? = null

    private var errorDiagnosticCard: View? = null
    private var errorCardCategoryText: TextView? = null
    private var errorCardWhatText: TextView? = null
    private var errorCardWhyText: TextView? = null
    private var errorCardFixText: TextView? = null
    private var errorCardRawText: TextView? = null
    private var btnErrorClearCache: Button? = null
    private var btnErrorOpenStorage: Button? = null

    private var btnOpenJellyfin: Button? = null
    private var btnPrimaryServer: Button? = null
    private var btnScanLibrary: Button? = null
    private var scanDockContainer: LinearLayout? = null
    private var scanDockLabelTv: TextView? = null
    private var scanDockPctTv: TextView? = null
    private var scanDockProgressBar: ProgressBar? = null
    private var liveScanListenerRegistered = false
    private val liveScanListener = object : PendingLibraryStore.LiveStatusListener {
        override fun onLiveStatusChanged(status: PendingLibraryStore.LiveScanStatus) {
            if (activity.isFinishing || activity.isDestroyed) return
            if (status.active) {
                scanStatusText = if (status.percent in 1..99) "SCANNING ${status.percent}%" else "SCANNING..."
            } else if (!isScanInProgress) {
                scanStatusText = "SCAN LIBRARY"
            }
            renderState()
        }
    }
    private var btnStopServer: Button? = null
    private var btnResetCrash: Button? = null
    private var btnReinstallRuntime: Button? = null

    private var jellyfinSections: HomeJellyfinSections? = null

    private var homePasswordResetBanner: View? = null
    private var resetBannerUserText: TextView? = null
    private var resetBannerPinText: TextView? = null
    private var resetBannerTimerText: TextView? = null
    private val countdownHandler = Handler(Looper.getMainLooper())
    private var countdownRunnable: Runnable? = null

    private val startupPollerHandler = Handler(Looper.getMainLooper())
    private val startupProgressPoller = Runnable { renderState() }

    private val uptimeHandler = Handler(Looper.getMainLooper())
    private var uptimeAnchorSeconds = -1L
    private var uptimeAnchorElapsedMs = 0L
    private val uptimeTickerRunnable = object : Runnable {
        override fun run() {
            if (activity.isFinishing || activity.isDestroyed) return
            val ctrl = controller
            if (ctrl == null || ctrl.state != JellyfinController.State.RUNNING || uptimeAnchorSeconds < 0L) {
                return
            }
            val elapsedMs = (SystemClock.elapsedRealtime() - uptimeAnchorElapsedMs).coerceAtLeast(0L)
            val liveSec = uptimeAnchorSeconds + (elapsedMs / 1000L)
            healthUptimeText?.text = formatUptime(liveSec)
            val nextTickMs = (1000L - (elapsedMs % 1000L)).coerceIn(200L, 1000L)
            uptimeHandler.postDelayed(this, nextTickMs)
        }
    }

    private var lastButtonActionTimestamp = 0L
    private var startupCompletedTimeMs = 0L
    private var errorCardDismissed = false
    private var hasShownErrorPopupForIncident = false
    private var lastPoppedIncident = ""

    @Volatile
    private var isRestartInProgress = false
    @Volatile
    private var hasObservedRestartStopPhase = false
    @Volatile
    private var restartRequestedAtMs = 0L
    @Volatile
    private var isScanInProgress = false
    @Volatile
    private var scanStatusText: String = "SCAN LIBRARY"

    private val libraryFetchInFlight = AtomicBoolean(false)
    private val episodeSnapshotSyncInFlight = AtomicBoolean(false)
    private val sessionsFetchInFlight = AtomicBoolean(false)
    private val scanExecutor: ExecutorService = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-home-scan").apply { isDaemon = true }
    }
    @Volatile
    private var lastLibraryFetchElapsedMs = 0L
    @Volatile
    private var lastEpisodeSnapshotSyncElapsedMs = 0L
    @Volatile
    private var hasFetchedLibraryForCurrentRun = false
    @Volatile
    private var lastAuthRequiredPromptElapsedMs = 0L

    @Volatile
    private var cachedCleanAccountUsername: String? = null
    private var cachedRawLanIp: String? = null
    private var cachedRawTailscaleIp: String? = null

    fun buildView(): View {
        val root = FrameLayout(activity).apply {
            setBackgroundColor(UiStyle.COLOR_BG)
        }

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isSmoothScrollingEnabled = true
            isFillViewport = true
            setBackgroundColor(UiStyle.COLOR_BG)
            setPadding(UiStyle.dp(activity, 20), UiStyle.dp(activity, 16), UiStyle.dp(activity, 20), UiStyle.dp(activity, 136))
            clipToPadding = false
        }

        val layout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        homePasswordResetBanner = buildPasswordResetBanner()
        layout.addView(homePasswordResetBanner)
        layout.addView(buildServerHeroSection())
        layout.addView(UiStyle.createSpacer(activity, 14))
        layout.addView(buildClientStreamingIpsSection())
        layout.addView(buildToolsSection())

        startupProgressCard = buildRealStartupProgressCard()
        layout.addView(startupProgressCard)

        errorDiagnosticCard = buildErrorDiagnosticCard()
        layout.addView(errorDiagnosticCard)

        val bottomDockWrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
        }
        val nowPlayingDockHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 16), 0, UiStyle.dp(activity, 16), UiStyle.dp(activity, 8))
            visibility = View.GONE
        }
        bottomDockWrapper.addView(nowPlayingDockHost, LinearLayout.LayoutParams(-1, -2))

        jellyfinSections = HomeJellyfinSections(
            activity = activity,
            bgExecutor = bgExecutor,
            onRequestLibraryRefresh = { refreshJellyfinLibraryAsync(force = true) },
            onRequestSessionRefresh = { refreshJellyfinSessionsAsync() },
            isServerReady = {
                val c = controller
                c != null && c.state == JellyfinController.State.RUNNING &&
                    c.startupStage == JellyfinController.StartupStage.READY
            }
        ).also {
            it.attachSections(layout, nowPlayingDockHost)
        }
        loadOfflineLibrarySnapshotAsync()

        scroll.addView(layout)
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val dock = buildActionDock()
        bottomDockWrapper.addView(dock, LinearLayout.LayoutParams(-1, -2))
        bottomDockWrapper.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val targetBottom = (v.height + UiStyle.dp(activity, 12)).coerceAtLeast(UiStyle.dp(activity, 136))
            if (scroll.paddingBottom != targetBottom) {
                scroll.setPadding(UiStyle.dp(activity, 20), UiStyle.dp(activity, 16), UiStyle.dp(activity, 20), targetBottom)
            }
        }
        root.addView(bottomDockWrapper, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM
        })

        return root
    }

    fun cancelTimers() {
        countdownRunnable?.let { countdownHandler.removeCallbacks(it) }
        countdownHandler.removeCallbacksAndMessages(null)
        startupPollerHandler.removeCallbacksAndMessages(null)
        uptimeHandler.removeCallbacksAndMessages(null)
        if (liveScanListenerRegistered) {
            PendingLibraryStore.removeLiveStatusListener(liveScanListener)
            liveScanListenerRegistered = false
        }
        jellyfinSections?.cancelTimers()
    }

    fun onServerActionTriggered(action: String) {
        if (JellyfinServerService.ACTION_STOP_JELLYFIN == action || JellyfinServerService.ACTION_STOP_ALL == action) {
            isRestartInProgress = false
            hasObservedRestartStopPhase = false
            startupCompletedTimeMs = 0L
            hasFetchedLibraryForCurrentRun = false
            startupPollerHandler.removeCallbacks(startupProgressPoller)
            jellyfinSections?.clearLiveRuntimeSessions()
        } else if (JellyfinServerService.ACTION_RESTART_ALL == action) {
            hasFetchedLibraryForCurrentRun = false
            jellyfinSections?.clearLiveRuntimeSessions()
        }
    }

    fun refreshJellyfinDashboardOnPoll() {
        val ctrl = controller ?: return
        if (ctrl.state != JellyfinController.State.RUNNING || ctrl.startupStage != JellyfinController.StartupStage.READY) {
            return
        }
        refreshJellyfinSessionsAsync()
        val elapsedSinceLib = SystemClock.elapsedRealtime() - lastLibraryFetchElapsedMs
        if (!hasFetchedLibraryForCurrentRun || elapsedSinceLib >= 60_000L) {
            refreshJellyfinLibraryAsync(force = false)
        }
    }

    private fun loadOfflineLibrarySnapshotAsync() {
        bgExecutor.execute {
            val snap = HomeLibrarySnapshotCache.load(activity)
            if (!snap.hasMovies && !snap.hasSeries) return@execute
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (hasFetchedLibraryForCurrentRun) return@runOnUiThread
                if (snap.hasMovies) {
                    jellyfinSections?.updateMovies(snap.movies)
                }
                if (snap.hasSeries) {
                    jellyfinSections?.updateSeries(snap.series)
                }
            }
        }
    }

    fun refreshJellyfinLibraryAsync(force: Boolean = false) {
        val ctrl = controller ?: return
        if (ctrl.state != JellyfinController.State.RUNNING || ctrl.startupStage != JellyfinController.StartupStage.READY) {
            return
        }
        if (!force && hasFetchedLibraryForCurrentRun &&
            SystemClock.elapsedRealtime() - lastLibraryFetchElapsedMs < 15_000L
        ) {
            return
        }
        if (!libraryFetchInFlight.compareAndSet(false, true)) return

        bgExecutor.execute {
            try {
                val moviesRes = JellyfinApiClient.getHomeLibraryItems(activity, "Movie", 24)
                val seriesRes = JellyfinApiClient.getHomeLibraryItems(activity, "Series", 24)
                if (moviesRes.success || seriesRes.success) {
                    HomeLibrarySnapshotCache.savePartial(
                        activity,
                        movies = if (moviesRes.success && moviesRes.data != null) moviesRes.data else null,
                        series = if (seriesRes.success && seriesRes.data != null) seriesRes.data else null
                    )
                }
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (moviesRes.success && moviesRes.data != null) {
                        jellyfinSections?.updateMovies(moviesRes.data)
                    } else {
                        jellyfinSections?.onMediaRefreshError()
                    }
                    if (seriesRes.success && seriesRes.data != null) {
                        jellyfinSections?.updateSeries(seriesRes.data)
                    } else {
                        jellyfinSections?.onMediaRefreshError()
                    }
                    if (moviesRes.success || seriesRes.success) {
                        hasFetchedLibraryForCurrentRun = true
                        lastLibraryFetchElapsedMs = SystemClock.elapsedRealtime()
                    } else if (moviesRes.authStatus == JellyfinApiClient.AuthStatus.AUTH_REQUIRED ||
                        seriesRes.authStatus == JellyfinApiClient.AuthStatus.AUTH_REQUIRED
                    ) {
                        maybeNotifyAuthRequired()
                    }
                }
                if (seriesRes.success && !seriesRes.data.isNullOrEmpty()) {
                    syncSeriesEpisodesSnapshotAsync(seriesRes.data)
                }
            } finally {
                libraryFetchInFlight.set(false)
            }
        }
    }

    private fun syncSeriesEpisodesSnapshotAsync(seriesList: List<JellyfinApiClient.HomeMediaItem>) {
        val ctrl = controller ?: return
        if (ctrl.state != JellyfinController.State.RUNNING || ctrl.startupStage != JellyfinController.StartupStage.READY) {
            return
        }
        val cappedSeries = seriesList.take(24)
        if (cappedSeries.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val dueFullSync = lastEpisodeSnapshotSyncElapsedMs == 0L || (now - lastEpisodeSnapshotSyncElapsedMs) >= 5 * 60_000L
        if (!episodeSnapshotSyncInFlight.compareAndSet(false, true)) return
        bgExecutor.execute {
            try {
                val existingEpisodes = HomeLibrarySnapshotCache.load(activity).seriesEpisodes
                val toSync = if (dueFullSync) {
                    cappedSeries
                } else {
                    cappedSeries.filter { existingEpisodes[it.id].isNullOrEmpty() }
                }
                if (toSync.isEmpty()) return@execute
                val updates = LinkedHashMap<String, List<JellyfinApiClient.HomeMediaItem>>()
                for (show in toSync) {
                    val activeCtrl = controller ?: break
                    if (activeCtrl.state != JellyfinController.State.RUNNING ||
                        activeCtrl.startupStage != JellyfinController.StartupStage.READY
                    ) {
                        break
                    }
                    val epRes = JellyfinApiClient.getSeriesEpisodes(activity, show.id, 100, 0)
                    if (epRes.success && epRes.data != null) {
                        updates[show.id] = epRes.data
                    }
                }
                if (updates.isNotEmpty()) {
                    HomeLibrarySnapshotCache.saveSeriesEpisodesBatch(activity, updates)
                    if (dueFullSync) {
                        lastEpisodeSnapshotSyncElapsedMs = SystemClock.elapsedRealtime()
                    }
                }
            } finally {
                episodeSnapshotSyncInFlight.set(false)
            }
        }
    }

    fun refreshJellyfinSessionsAsync() {
        val ctrl = controller ?: return
        if (ctrl.state != JellyfinController.State.RUNNING || ctrl.startupStage != JellyfinController.StartupStage.READY) {
            return
        }
        if (!sessionsFetchInFlight.compareAndSet(false, true)) return

        bgExecutor.execute {
            try {
                val sessionsRes = JellyfinApiClient.getSessions(activity)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (sessionsRes.success && sessionsRes.data != null) {
                        val active = HomeJellyfinFormatter.filterActiveSessions(sessionsRes.data)
                        jellyfinSections?.updateSessions(active)
                    } else if (sessionsRes.authStatus == JellyfinApiClient.AuthStatus.AUTH_REQUIRED) {
                        maybeNotifyAuthRequired()
                    }
                }
            } finally {
                sessionsFetchInFlight.set(false)
            }
        }
    }

    private fun maybeNotifyAuthRequired() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAuthRequiredPromptElapsedMs < 120_000L) return
        lastAuthRequiredPromptElapsedMs = now
        android.util.Log.w("HomeScreen", "Jellyfin API authentication required; verify local account credentials.")
    }

    fun updateUptime(uptimeSeconds: Long) {
        val safeSec = maxOf(0L, uptimeSeconds)
        val ctrl = controller
        if (ctrl == null || ctrl.state != JellyfinController.State.RUNNING || safeSec == 0L) {
            uptimeHandler.removeCallbacks(uptimeTickerRunnable)
            uptimeAnchorSeconds = if (ctrl?.state == JellyfinController.State.RUNNING) safeSec else -1L
            uptimeAnchorElapsedMs = SystemClock.elapsedRealtime()
            healthUptimeText?.text = formatUptime(safeSec)
            if (ctrl?.state == JellyfinController.State.RUNNING && safeSec == 0L) {
                uptimeHandler.postDelayed(uptimeTickerRunnable, 1000L)
            }
            return
        }
        val nowMs = SystemClock.elapsedRealtime()
        val predictedSec = if (uptimeAnchorSeconds >= 0L) {
            uptimeAnchorSeconds + ((nowMs - uptimeAnchorElapsedMs).coerceAtLeast(0L) / 1000L)
        } else {
            -10L
        }
        // Keep the smooth 1s anchor unless the server actually drifted >2s or restarted.
        if (uptimeAnchorSeconds < 0L || kotlin.math.abs(safeSec - predictedSec) > 2L) {
            uptimeAnchorSeconds = safeSec
            uptimeAnchorElapsedMs = nowMs
            healthUptimeText?.text = formatUptime(safeSec)
        }
        uptimeHandler.removeCallbacks(uptimeTickerRunnable)
        val elapsedMs = (SystemClock.elapsedRealtime() - uptimeAnchorElapsedMs).coerceAtLeast(0L)
        val nextTickMs = (1000L - (elapsedMs % 1000L)).coerceIn(200L, 1000L)
        uptimeHandler.postDelayed(uptimeTickerRunnable, nextTickMs)
    }

    fun updateEndpoints(rawLan: String?, rawTailscale: String?) {
        cachedRawLanIp = rawLan
        cachedRawTailscaleIp = rawTailscale
        if (clientEndpointsContainer != null) {
            renderClientStreamingEndpoints(rawLan, rawTailscale)
        } else if (lanIpValueText != null) {
            lanIpValueText?.text = if (rawLan.isNullOrEmpty()) "Wi-Fi not connected" else "$rawLan:8096"
        }
    }

    fun refreshAccountsAsync() {
        if (homeLinkedAccountValueText == null) return
        bgExecutor.execute {
            val users = FishbowlSecurityManager.getRegisteredUsers(activity)
            activity.runOnUiThread {
                val tv = homeLinkedAccountValueText ?: return@runOnUiThread
                if (users.isNullOrEmpty()) {
                    cachedCleanAccountUsername = null
                    tv.text = "No account configured"
                    setEndpointCopyState(rowAccountView, tv, false)
                } else {
                    val sb = StringBuilder()
                    val cleanSb = StringBuilder()
                    users.forEachIndexed { i, u ->
                        if (i > 0) {
                            sb.append(", ")
                            cleanSb.append(", ")
                        }
                        sb.append(u.username)
                        cleanSb.append(u.username)
                        if (u.isAdmin) sb.append(" (Admin)")
                    }
                    cachedCleanAccountUsername = cleanSb.toString()
                    tv.text = sb.toString()
                    setEndpointCopyState(rowAccountView, tv, true)
                }
            }
        }
    }

    fun updatePasswordResetBanner(info: PasswordResetManager.ActiveResetInfo?) {
        val banner = homePasswordResetBanner ?: return
        countdownRunnable?.let { countdownHandler.removeCallbacks(it) }
        countdownRunnable = null

        if (info == null || info.isExpired) {
            banner.visibility = View.GONE
            return
        }

        banner.visibility = View.VISIBLE
        resetBannerUserText?.text = "Password reset requested for user: ${info.userName?.takeIf { it.isNotEmpty() } ?: "Administrator"}"
        resetBannerPinText?.text = info.pin ?: "----"

        val tick = object : Runnable {
            override fun run() {
                val current = PasswordResetManager.getActiveResetInfo()
                if (current == null || current.isExpired) {
                    banner.visibility = View.GONE
                    return
                }
                val remSec = current.remainingSeconds
                resetBannerTimerText?.text = String.format(Locale.ROOT, "Expires in %02d:%02d", remSec / 60, remSec % 60)
                if (remSec > 0) {
                    countdownHandler.postDelayed(this, 1000)
                } else {
                    banner.visibility = View.GONE
                }
            }
        }
        countdownRunnable = tick
        tick.run()
    }

    fun renderState() {
        val ctrl = controller ?: return
        val state = ctrl.state
        val stage = ctrl.startupStage

        statusBadge?.let { badge ->
            val (color, label) = when (state) {
                JellyfinController.State.RUNNING -> UiStyle.COLOR_SUCCESS to "SERVER RUNNING"
                JellyfinController.State.STARTING -> UiStyle.COLOR_WARNING to "STARTING SERVER"
                JellyfinController.State.INITIALIZING -> UiStyle.COLOR_WARNING to "INITIALIZING RUNTIME"
                JellyfinController.State.STOPPING -> 0xFFF97316.toInt() to "STOPPING SERVER"
                JellyfinController.State.UNINITIALIZED, JellyfinController.State.STOPPED -> 0xFFA1A1AA.toInt() to "SERVER STOPPED"
                JellyfinController.State.CRASHED, JellyfinController.State.FAILED -> UiStyle.COLOR_DANGER to "SERVER FAILED"
                JellyfinController.State.CRASH_LOOP -> UiStyle.COLOR_DANGER to "CRASH LOOP DETECTED"
                else -> UiStyle.COLOR_WARNING to state.name
            }
            badge.text = "● $label"
            badge.setTextColor(color)
            badge.background = null
            badge.setPadding(0, 0, 0, 0)
        }

        renderStartupProgressCard(state, stage)
        updateErrorDiagnosticCard(state)
        checkAndShowErrorPopup(state, ctrl.lastError)

        val isReady = state == JellyfinController.State.RUNNING && stage == JellyfinController.StartupStage.READY
        val busy = state == JellyfinController.State.INITIALIZING || state == JellyfinController.State.STARTING || state == JellyfinController.State.STOPPING
        val crashLoop = state == JellyfinController.State.CRASH_LOOP
        val failed = state == JellyfinController.State.FAILED || state == JellyfinController.State.CRASHED

        if (isRestartInProgress) {
            if (state == JellyfinController.State.STOPPING ||
                state == JellyfinController.State.STOPPED ||
                state == JellyfinController.State.STARTING ||
                state == JellyfinController.State.INITIALIZING
            ) {
                hasObservedRestartStopPhase = true
            }
            val elapsedRestart = SystemClock.elapsedRealtime() - restartRequestedAtMs
            if ((hasObservedRestartStopPhase && isReady) || crashLoop || failed || elapsedRestart > 30_000L) {
                isRestartInProgress = false
                hasObservedRestartStopPhase = false
            }
        }

        if (state == JellyfinController.State.STOPPED || crashLoop || failed || state == JellyfinController.State.UNINITIALIZED) {
            hasFetchedLibraryForCurrentRun = false
            uptimeAnchorSeconds = -1L
            uptimeHandler.removeCallbacks(uptimeTickerRunnable)
            healthUptimeText?.text = "0s"
            if (!isRestartInProgress) {
                jellyfinSections?.clearLiveRuntimeSessions()
            }
        }

        if (isReady && !isRestartInProgress) {
            refreshJellyfinDashboardOnPoll()
        }

        btnOpenJellyfin?.let { btn ->
            btn.isEnabled = isReady && !isRestartInProgress
            btn.alpha = if (btn.isEnabled) 1.0f else 0.45f
            btn.setTextColor(if (btn.isEnabled) Color.WHITE else UiStyle.COLOR_MUTED_TEXT)
        }

        if (!liveScanListenerRegistered && !activity.isFinishing && !activity.isDestroyed) {
            liveScanListenerRegistered = true
            PendingLibraryStore.addLiveStatusListener(liveScanListener)
        }

        val liveStatus = PendingLibraryStore.getLiveStatus()
        val activeScan = isScanInProgress || JellyfinLibrarySync.isScanInProgress() || liveStatus.active
        scanDockContainer?.visibility = if (activeScan) View.VISIBLE else View.GONE
        if (activeScan) {
            scanDockLabelTv?.text = liveStatus.message.ifBlank { "Scanning library..." }
            val ind = liveStatus.percent <= 0
            scanDockProgressBar?.isIndeterminate = ind
            if (ind) {
                scanDockPctTv?.text = "WAIT"
            } else {
                scanDockProgressBar?.progress = liveStatus.percent.coerceIn(0, 100)
                scanDockPctTv?.text = "${liveStatus.percent.coerceIn(0, 100)}%"
            }
        }
        btnPrimaryServer?.let { btn ->
            val justReady = state == JellyfinController.State.RUNNING &&
                stage == JellyfinController.StartupStage.READY &&
                startupCompletedTimeMs > 0 &&
                (System.currentTimeMillis() - startupCompletedTimeMs < STARTUP_READY_GRACE_MS)
            when {
                isRestartInProgress ->
                    UiStyle.applySolidButtonStyle(activity, btn, "RESTARTING...", 0xFF27272A.toInt(), UiStyle.COLOR_WARNING, false)
                state == JellyfinController.State.INITIALIZING ->
                    UiStyle.applySolidButtonStyle(activity, btn, "INITIALIZING", 0xFF27272A.toInt(), UiStyle.COLOR_WARNING, false)
                state == JellyfinController.State.STARTING &&
                    stage == JellyfinController.StartupStage.CHECKING_READINESS ->
                    UiStyle.applySolidButtonStyle(activity, btn, "LOADING JELLYFIN", 0xFF27272A.toInt(), UiStyle.COLOR_WARNING, false)
                state == JellyfinController.State.STARTING &&
                    stage == JellyfinController.StartupStage.WAITING_FOR_SERVER ->
                    UiStyle.applySolidButtonStyle(activity, btn, "STARTING JELLYFIN", 0xFF27272A.toInt(), UiStyle.COLOR_WARNING, false)
                state == JellyfinController.State.STARTING ->
                    UiStyle.applySolidButtonStyle(activity, btn, "STARTING", 0xFF27272A.toInt(), UiStyle.COLOR_WARNING, false)
                state == JellyfinController.State.STOPPING ->
                    UiStyle.applySolidButtonStyle(activity, btn, "STOPPING...", 0xFF27272A.toInt(), 0xFFF43F5E.toInt(), false)
                crashLoop ->
                    UiStyle.applySolidButtonStyle(activity, btn, "FAILED / RETRY", 0xFF3F1D24.toInt(), UiStyle.COLOR_DANGER, false)
                failed ->
                    UiStyle.applySolidButtonStyle(activity, btn, "FAILED / RETRY", UiStyle.COLOR_DANGER, Color.WHITE, true)
                !JellyfinBootstrapper.isInitialized(activity) ->
                    UiStyle.applySolidButtonStyle(activity, btn, "SETUP / RETRY INSTALL", Color.WHITE, Color.BLACK, true)
                state == JellyfinController.State.RUNNING -> {
                    if (activeScan) {
                        val pauseLabel = if (liveStatus.percent in 1..99) {
                            "RESTART PAUSED · SCANNING (${liveStatus.percent}%)"
                        } else {
                            "RESTART PAUSED · SCANNING LIBRARY"
                        }
                        UiStyle.applySolidButtonStyle(activity, btn, pauseLabel, 0xFF27272A.toInt(), 0xFFFACC15.toInt(), false)
                    } else if (justReady) {
                        UiStyle.applySolidButtonStyle(activity, btn, "SERVER READY", 0xFF14532D.toInt(), 0xFF22C55E.toInt(), false)
                    } else {
                        UiStyle.applySolidButtonStyle(activity, btn, "RESTART SERVER", Color.WHITE, Color.BLACK, !busy)
                    }
                }
                else ->
                    UiStyle.applySolidButtonStyle(activity, btn, "START SERVER", Color.WHITE, Color.BLACK, true)
            }
        }

        btnScanLibrary?.let { btn ->
            when {
                activeScan -> {
                    val scanLbl = if (liveStatus.percent in 1..99) "SCANNING ${liveStatus.percent}%" else scanStatusText.ifBlank { "SCANNING..." }
                    UiStyle.applyDockButtonStyle(activity, btn, scanLbl, 0xFF27272A.toInt(), 0xFFFACC15.toInt(), false)
                }
                isReady && !busy && !isRestartInProgress ->
                    UiStyle.applyDockButtonStyle(activity, btn, "SCAN LIBRARY", 0xFF27272A.toInt(), Color.WHITE, true)
                else ->
                    UiStyle.applyDockButtonStyle(activity, btn, "SCAN LIBRARY", 0xFF18181B.toInt(), 0xFF52525B.toInt(), false)
            }
        }

        btnStopServer?.let { btn ->
            when {
                state == JellyfinController.State.STOPPING && !isRestartInProgress ->
                    UiStyle.applyDockButtonStyle(activity, btn, "STOPPING...", 0xFF3F1D24.toInt(), 0xFFF43F5E.toInt(), false)
                state == JellyfinController.State.RUNNING && !isRestartInProgress ->
                    UiStyle.applyDockButtonStyle(activity, btn, "STOP", 0xFFE11D48.toInt(), Color.WHITE, true)
                else ->
                    UiStyle.applyDockButtonStyle(activity, btn, "STOP", 0xFF18181B.toInt(), 0xFF52525B.toInt(), false)
            }
        }

        btnResetCrash?.let { btn ->
            if (crashLoop) {
                btn.visibility = View.VISIBLE
                val dbCorrupt = !BackupRestoreManager.isDatabaseHealthy(File(AppPaths.homeDir, ".local/share/jellyfin/data/jellyfin.db"))
                btn.text = if (dbCorrupt) "AUTO-HEAL DATABASE & RESTART" else "RESET CRASH LOOP & RESTART"
            } else {
                btn.visibility = View.GONE
            }
        }

        btnReinstallRuntime?.let { btn ->
            val showReinstall = failed || !JellyfinBootstrapper.isInitialized(activity)
            btn.visibility = if (showReinstall) View.VISIBLE else View.GONE
            btn.isEnabled = !busy
        }

        FishbowlWidgetProvider.updateAllWidgets(activity)
        FishbowlQuickSettingsTileService.requestTileUpdate(activity)
    }

    private fun renderStartupProgressCard(state: JellyfinController.State, stage: JellyfinController.StartupStage) {
        val card = startupProgressCard ?: return
        val ctrl = controller ?: return
        val initialized = JellyfinBootstrapper.isInitialized(activity)
        val isStarting = state == JellyfinController.State.INITIALIZING || state == JellyfinController.State.STARTING

        if (state != JellyfinController.State.RUNNING) {
            if (!isStarting) startupCompletedTimeMs = 0L
        } else if (stage == JellyfinController.StartupStage.READY && startupCompletedTimeMs == 0L) {
            startupCompletedTimeMs = System.currentTimeMillis()
        }

        val isJustReady = state == JellyfinController.State.RUNNING &&
            stage == JellyfinController.StartupStage.READY &&
            startupCompletedTimeMs > 0 &&
            (System.currentTimeMillis() - startupCompletedTimeMs < STARTUP_READY_GRACE_MS)

        val showStartupProgress = isStarting || isJustReady
        card.visibility = if (showStartupProgress) View.VISIBLE else View.GONE
        if (!showStartupProgress) return

        startupProgressHeader?.text = if (isJustReady) "FishBowl Server Ready" else "Starting FishBowl Server..."
        startupProgressBar?.let { pb ->
            if (isJustReady) {
                pb.isIndeterminate = false
                pb.progress = 100
            } else {
                pb.isIndeterminate = true
            }
        }

        val bMsg = ctrl.bootstrapProgressMessage
        val bPct = ctrl.bootstrapProgressPercent
        val isRuntimeDone = initialized || bPct == 100 || stage.ordinal > JellyfinController.StartupStage.STARTING_RUNTIME.ordinal || state == JellyfinController.State.RUNNING
        val stage1Label = when {
            !bMsg.isNullOrEmpty() -> "1. $bMsg ($bPct%)"
            initialized -> "1. Runtime environment ready"
            else -> "1. Starting runtime environment"
        }

        updateStageRow(txtStage1, stage1Label, isRuntimeDone, !isRuntimeDone && (stage == JellyfinController.StartupStage.STARTING_RUNTIME || state == JellyfinController.State.INITIALIZING))
        updateStageRow(txtStage2, "2. Launching FishBowl core server process", stage.ordinal > JellyfinController.StartupStage.LAUNCHING_SERVER.ordinal || state == JellyfinController.State.RUNNING, stage == JellyfinController.StartupStage.LAUNCHING_SERVER && state != JellyfinController.State.RUNNING)
        updateStageRow(txtStage3, "3. Waiting for server (binding port 8096)", stage.ordinal > JellyfinController.StartupStage.WAITING_FOR_SERVER.ordinal || state == JellyfinController.State.RUNNING, stage == JellyfinController.StartupStage.WAITING_FOR_SERVER && state != JellyfinController.State.RUNNING)
        updateStageRow(txtStage4, "4. Checking readiness & migrating database", stage.ordinal > JellyfinController.StartupStage.CHECKING_READINESS.ordinal || state == JellyfinController.State.RUNNING, stage == JellyfinController.StartupStage.CHECKING_READINESS && state != JellyfinController.State.RUNNING)
        updateStageRow(txtStage5, "5. Ready (Server running)", stage == JellyfinController.StartupStage.READY || state == JellyfinController.State.RUNNING, false)

        if (isStarting) {
            startupPollerHandler.removeCallbacks(startupProgressPoller)
            startupPollerHandler.postDelayed(startupProgressPoller, 500)
        } else if (isJustReady) {
            val remaining = STARTUP_READY_GRACE_MS - (System.currentTimeMillis() - startupCompletedTimeMs)
            startupPollerHandler.removeCallbacks(startupProgressPoller)
            startupPollerHandler.postDelayed(startupProgressPoller, maxOf(100L, remaining + 50L))
        }
    }

    private fun updateStageRow(tv: TextView?, label: String, completed: Boolean, active: Boolean) {
        tv ?: return
        when {
            completed -> {
                tv.text = "[READY]  $label"
                tv.setTextColor(0xFF81C784.toInt())
            }
            active -> {
                tv.text = "[IN PROGRESS]  $label"
                tv.setTextColor(UiStyle.COLOR_WARNING)
            }
            else -> {
                tv.text = "[WAITING]  $label"
                tv.setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }
        }
    }

    private fun buildPasswordResetBanner(): View {
        val banner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 16), UiStyle.dp(activity, 14), UiStyle.dp(activity, 16), UiStyle.dp(activity, 14))
            background = UiStyle.borderedRoundedDrawable(0xFF1C1917.toInt(), 0xFFEF4444.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiStyle.dp(activity, 14) }
            visibility = View.GONE
        }

        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = "EMERGENCY PASSWORD RESET ACTIVE"
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(0xFFF87171.toInt())
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            resetBannerTimerText = TextView(activity).apply {
                text = "Expires in 05:00"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFFEF4444.toInt())
                setPadding(UiStyle.dp(activity, 6), UiStyle.dp(activity, 2), UiStyle.dp(activity, 6), UiStyle.dp(activity, 2))
                background = UiStyle.borderedRoundedDrawable(0xFF450A0A.toInt(), 0xFFDC2626.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 4))
            }
            addView(resetBannerTimerText)
        }
        banner.addView(top)

        resetBannerUserText = TextView(activity).apply {
            text = "Password reset requested on Jellyfin Web client."
            textSize = 11.5f
            setTextColor(0xFFD4D4D8.toInt())
            setPadding(0, UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 6))
        }
        banner.addView(resetBannerUserText)

        val pinBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 8), UiStyle.dp(activity, 12), UiStyle.dp(activity, 8))
            background = UiStyle.borderedRoundedDrawable(0xFF09090B.toInt(), 0xFF7F1D1D.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiStyle.dp(activity, 4)
                bottomMargin = UiStyle.dp(activity, 10)
            }
            addView(TextView(activity).apply {
                text = "ONE-TIME RESET PIN CODE"
                textSize = 9f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                letterSpacing = 0.08f
            })
            resetBannerPinText = TextView(activity).apply {
                text = "----"
                textSize = 24f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFFFCA5A5.toInt())
                letterSpacing = 0.2f
                setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 2))
            }
            addView(resetBannerPinText)
        }
        banner.addView(pinBox)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnCopyPin = UiStyle.createActionButton(activity, "COPY PIN", 0xFFDC2626.toInt(), Color.WHITE).apply {
            textSize = 10f
            setOnClickListener {
                val pin = resetBannerPinText?.text?.toString().orEmpty()
                if (pin.isNotEmpty() && !pin.contains("-")) {
                    UiStyle.copyToClipboard(activity, "Reset PIN", pin.trim(), "Copied Reset PIN to clipboard")
                }
            }
        }
        btnRow.addView(btnCopyPin, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 34), 1.0f))
        btnRow.addView(View(activity), LinearLayout.LayoutParams(UiStyle.dp(activity, 8), 1))

        val btnOpenReset = UiStyle.createActionButton(activity, "OPEN RESET PAGE", 0xFF27272A.toInt(), Color.WHITE).apply {
            textSize = 10f
            setOnClickListener {
                val resetUrl = "http://127.0.0.1:8096/web/index.html#!/forgotpasswordpin.html"
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(resetUrl)))
                } catch (_: Throwable) {
                    UiStyle.copyToClipboard(activity, "Reset URL", resetUrl, "Copied Reset URL to clipboard")
                }
            }
        }
        btnRow.addView(btnOpenReset, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 34), 1.0f))
        btnRow.addView(View(activity), LinearLayout.LayoutParams(UiStyle.dp(activity, 8), 1))

        val btnDismiss = UiStyle.createActionButton(activity, "DISMISS", 0xFF18181B.toInt(), UiStyle.COLOR_SECONDARY_TEXT).apply {
            textSize = 10f
            setOnClickListener {
                PasswordResetManager.clearActiveResetInfo()
                updatePasswordResetBanner(null)
            }
        }
        btnRow.addView(btnDismiss, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 34), 0.8f))

        banner.addView(btnRow)
        return banner
    }

    private fun buildServerHeroSection(): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 4))
        }

        statusBadge = TextView(activity).apply {
            text = "● SERVER STOPPED"
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.06f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }
        row.addView(statusBadge, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f))

        val uptimeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            addView(TextView(activity).apply {
                text = "UPTIME  "
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                letterSpacing = 0.08f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
            })
            healthUptimeText = TextView(activity).apply {
                text = "0s"
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
            }
            addView(healthUptimeText)
        }
        row.addView(uptimeRow)
        return row
    }

    private fun buildClientStreamingIpsSection(): View {
        val section = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        clientEndpointsContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        section.addView(clientEndpointsContainer)
        renderClientStreamingEndpoints(cachedRawLanIp, cachedRawTailscaleIp)
        return section
    }

    private fun renderClientStreamingEndpoints(rawLan: String?, rawTailscale: String?) {
        val container = clientEndpointsContainer ?: return
        container.removeAllViews()

        val activeLan = NetworkUtils.getActiveLanEndpoint()
        val autoLanIp = activeLan?.ip ?: rawLan
        val autoLanLabel = activeLan?.label ?: "LAN"
        val config = com.fishbowl.app.core.ConnectionAddressManager.load(activity)
        val entries = com.fishbowl.app.core.ConnectionAddressManager.resolveEndpoints(
            config = config,
            autoDefaultIp = NetworkUtils.getDefaultIp(),
            autoLanIp = autoLanIp,
            autoLanLabel = autoLanLabel,
            autoTailscaleIp = rawTailscale
        )

        lanIpValueText = null
        entries.forEachIndexed { idx, entry ->
            if (idx > 0) container.addView(UiStyle.createHairlineDivider(activity))
            val tv = TextView(activity).apply { text = entry.displayValue }
            if (!entry.isCustom && (entry.label == autoLanLabel.uppercase(Locale.ROOT) || entry.label == "LAN")) {
                lanIpValueText = tv
            }
            val qrAction: (() -> Unit)? = if (entry.operable && entry.fullUrl.isNotEmpty()) {
                { showEndpointQrDialog(entry.label, entry.fullUrl) }
            } else {
                null
            }
            val row = buildEndpointRow(entry.label, tv, qrAction) {
                if (entry.operable && entry.fullUrl.isNotEmpty()) {
                    UiStyle.copyToClipboard(
                        activity,
                        "${entry.label} Endpoint",
                        entry.fullUrl,
                        "Copied ${entry.label} Endpoint to clipboard"
                    )
                }
            }
            setEndpointCopyState(row, tv, entry.operable)
            container.addView(row)
        }

        container.addView(UiStyle.createHairlineDivider(activity))
        val accountTv = TextView(activity).apply { text = "Checking..." }
        homeLinkedAccountValueText = accountTv
        val rowAcc = buildEndpointRow("ACCOUNT", accountTv) {
            val clean = cachedCleanAccountUsername
            if (!clean.isNullOrEmpty()) {
                UiStyle.copyToClipboard(activity, "Linked Account", clean, "Copied Linked Account to clipboard")
            } else {
                val v = accountTv.text.toString()
                if (!v.contains("No account") && !v.contains("Checking")) {
                    UiStyle.copyToClipboard(activity, "Linked Account", v.replace(" (Admin)", "").trim(), "Copied Linked Account to clipboard")
                }
            }
        }
        rowAccountView = rowAcc
        setEndpointCopyState(rowAcc, accountTv, false)
        container.addView(rowAcc)

        refreshAccountsAsync()
    }

    private fun showEndpointQrDialog(label: String, url: String) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(UiStyle.COLOR_CARD)
            setPadding(UiStyle.dp(activity, 20), UiStyle.dp(activity, 18), UiStyle.dp(activity, 20), UiStyle.dp(activity, 14))
        }
        val bmp = com.fishbowl.app.core.QrCodeEncoder.toBitmap(url, UiStyle.dp(activity, 220))
        if (bmp != null) {
            box.addView(ImageView(activity).apply {
                setImageBitmap(bmp)
                adjustViewBounds = true
                setBackgroundColor(Color.WHITE)
                setPadding(UiStyle.dp(activity, 6), UiStyle.dp(activity, 6), UiStyle.dp(activity, 6), UiStyle.dp(activity, 6))
            }, LinearLayout.LayoutParams(UiStyle.dp(activity, 220), UiStyle.dp(activity, 220)))
        }
        box.addView(TextView(activity).apply {
            text = url
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, UiStyle.dp(activity, 12), 0, UiStyle.dp(activity, 4))
        })
        val statusTv = TextView(activity).apply {
            text = "Tap VERIFY to check reachability and server ID."
            textSize = 11f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            gravity = Gravity.CENTER
            setPadding(0, UiStyle.dp(activity, 4), 0, UiStyle.dp(activity, 10))
        }
        box.addView(statusTv)
        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnVerify = UiStyle.createActionButton(activity, "VERIFY", UiStyle.COLOR_SURFACE_ELEVATED, Color.WHITE).apply {
            setOnClickListener {
                statusTv.text = "Checking..."
                bgExecutor.execute {
                    val expectedId = com.fishbowl.app.core.ServerReachabilityVerifier.fetchLocalServerId()
                    val res = com.fishbowl.app.core.ServerReachabilityVerifier.verify(url, expectedId)
                    activity.runOnUiThread {
                        val ms = if (res.latencyMs >= 0) " (${res.latencyMs}ms)" else ""
                        statusTv.text = "${res.status.label}$ms" +
                            if (res.detail.isNotEmpty()) "\n${res.detail}" else ""
                    }
                }
            }
        }
        val btnCopy = UiStyle.createActionButton(activity, "COPY", Color.WHITE, Color.BLACK).apply {
            setOnClickListener {
                UiStyle.copyToClipboard(activity, "$label Endpoint", url, "Copied $label Endpoint to clipboard")
            }
        }
        btnRow.addView(btnVerify, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f).apply { rightMargin = UiStyle.dp(activity, 6) })
        btnRow.addView(btnCopy, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f))
        box.addView(btnRow, LinearLayout.LayoutParams(-1, -2))

        android.app.AlertDialog.Builder(activity)
            .setTitle("$label QR")
            .setView(box)
            .setPositiveButton("CLOSE", null)
            .show()
    }

    private fun buildEndpointRow(
        typeLabel: String,
        valueView: TextView,
        onQr: (() -> Unit)? = null,
        onCopy: () -> Unit
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, 11), UiStyle.dp(activity, 2), UiStyle.dp(activity, 11))
            isClickable = true
            isFocusable = true
            UiStyle.rowRippleDrawable(activity)?.let { background = it }
        }

        row.addView(TextView(activity).apply {
            text = typeLabel
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.06f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = UiStyle.dp(activity, 12)
        })

        valueView.apply {
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFE4E4E7.toInt())
            gravity = Gravity.END
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(valueView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f))

        if (onQr != null) {
            row.addView(TextView(activity).apply {
                text = "QR"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                setPadding(UiStyle.dp(activity, 8), UiStyle.dp(activity, 3), UiStyle.dp(activity, 8), UiStyle.dp(activity, 3))
                background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.borderColor(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 6))
                isClickable = true
                isFocusable = true
                setOnClickListener { onQr() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = UiStyle.dp(activity, 8)
            })
        }

        row.setOnClickListener { if (row.isEnabled) onCopy() }
        return row
    }

    private fun setEndpointCopyState(row: View?, valueView: TextView?, operable: Boolean) {
        row?.isEnabled = operable
        valueView?.setTextColor(if (operable) 0xFFE4E4E7.toInt() else UiStyle.COLOR_MUTED_TEXT)
    }

    private fun buildToolsSection(): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 14) }
        }
        val gap = UiStyle.dp(activity, 4)

        val btnImporter = UiStyle.createActionButton(activity, "MOVIE IMPORTER", UiStyle.COLOR_SURFACE_ELEVATED, Color.WHITE).apply {
            textSize = 9.5f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 6), 0)
            setOnClickListener { activity.startActivity(Intent(activity, MovieImportActivity::class.java)) }
        }
        row.addView(btnImporter, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f).apply {
            rightMargin = gap
        })

        val btnStorage = UiStyle.createActionButton(activity, "MEDIA STORAGE", UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.COLOR_PRIMARY_TEXT).apply {
            textSize = 9.5f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 6), 0)
            setOnClickListener { StorageScreen.openStorageHub(activity) }
        }
        row.addView(btnStorage, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f).apply {
            leftMargin = gap / 2
            rightMargin = gap / 2
        })

        btnOpenJellyfin = UiStyle.createActionButton(activity, "OPEN JELLYFIN", UiStyle.COLOR_SURFACE_ELEVATED, Color.WHITE).apply {
            textSize = 9.5f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(UiStyle.dp(activity, 6), 0, UiStyle.dp(activity, 6), 0)
            isEnabled = false
            alpha = 0.45f
            setOnClickListener { activity.startActivity(Intent(activity, JellyfinWebActivity::class.java)) }
        }
        row.addView(btnOpenJellyfin, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 36), 1.0f).apply {
            leftMargin = gap
        })

        return row
    }

    private fun buildActionDock(): View {
        val dock = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
        }
        dock.addView(View(activity).apply { setBackgroundColor(Color.argb(10, 255, 255, 255)) }, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 1)))

        val inner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 20), UiStyle.dp(activity, 10), UiStyle.dp(activity, 20), UiStyle.dp(activity, 12))
        }

        scanDockContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiStyle.dp(activity, 8) }
        }
        val scanHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scanDockLabelTv = TextView(activity).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFFACC15.toInt())
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        scanHeaderRow.addView(scanDockLabelTv, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 8) })
        scanDockPctTv = TextView(activity).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFACC15.toInt())
        }
        scanHeaderRow.addView(scanDockPctTv)
        scanDockContainer?.addView(scanHeaderRow)
        scanDockProgressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(0xFFFACC15.toInt())
            indeterminateTintList = android.content.res.ColorStateList.valueOf(0xFFFACC15.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF27272A.toInt())
        }
        scanDockContainer?.addView(scanDockProgressBar, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 3)).apply { topMargin = UiStyle.dp(activity, 4) })
        inner.addView(scanDockContainer)

        btnPrimaryServer = UiStyle.createActionButton(activity, "START SERVER", Color.WHITE, Color.BLACK).apply {
            setOnClickListener {
                if (!debouncePass()) return@setOnClickListener
                val ctrl = controller ?: return@setOnClickListener
                val state = ctrl.state
                errorCardDismissed = false
                if (state == JellyfinController.State.RUNNING) {
                    if (isRestartInProgress) return@setOnClickListener
                    isRestartInProgress = true
                    hasObservedRestartStopPhase = false
                    restartRequestedAtMs = SystemClock.elapsedRealtime()
                    renderState()
                    onServerAction.onAction(JellyfinServerService.ACTION_RESTART_ALL)
                } else if (state != JellyfinController.State.STARTING &&
                    state != JellyfinController.State.INITIALIZING &&
                    state != JellyfinController.State.STOPPING &&
                    state != JellyfinController.State.CRASH_LOOP
                ) {
                    UiStyle.applySolidButtonStyle(activity, this, "STARTING", 0xFF27272A.toInt(), UiStyle.COLOR_WARNING, false)
                    btnScanLibrary?.isEnabled = false
                    btnStopServer?.isEnabled = false
                    onServerAction.onAction(JellyfinServerService.ACTION_START_JELLYFIN)
                }
            }
        }
        UiStyle.applySolidButtonStyle(activity, btnPrimaryServer, "START SERVER", Color.WHITE, Color.BLACK, true)
        inner.addView(btnPrimaryServer, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 44)))

        val subControls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 8) }
        }

        btnScanLibrary = UiStyle.createActionButton(activity, "SCAN LIBRARY", 0xFF18181B.toInt(), 0xFF52525B.toInt()).apply {
            setOnClickListener {
                if (!debouncePass()) return@setOnClickListener
                triggerLibraryScan()
            }
        }
        UiStyle.applyDockButtonStyle(activity, btnScanLibrary, "SCAN LIBRARY", 0xFF18181B.toInt(), 0xFF52525B.toInt(), false)
        subControls.addView(btnScanLibrary, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 44), 1.0f).apply { rightMargin = UiStyle.dp(activity, 4) })

        btnStopServer = UiStyle.createActionButton(activity, "STOP", Color.TRANSPARENT, Color.WHITE).apply {
            setOnClickListener {
                if (!debouncePass()) return@setOnClickListener
                isRestartInProgress = false
                hasObservedRestartStopPhase = false
                UiStyle.applyDockButtonStyle(activity, this, "STOPPING...", 0xFF3F1D24.toInt(), 0xFFF43F5E.toInt(), false)
                btnPrimaryServer?.isEnabled = false
                btnScanLibrary?.isEnabled = false
                onServerAction.onAction(JellyfinServerService.ACTION_STOP_JELLYFIN)
            }
        }
        UiStyle.applyDockButtonStyle(activity, btnStopServer, "STOP", 0xFF18181B.toInt(), 0xFF52525B.toInt(), false)
        subControls.addView(btnStopServer, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 44), 1.0f).apply { leftMargin = UiStyle.dp(activity, 4) })
        inner.addView(subControls)

        btnResetCrash = UiStyle.createActionButton(activity, "RESET CRASH LOOP", UiStyle.COLOR_DANGER, Color.WHITE).apply {
            visibility = View.GONE
            setOnClickListener {
                if (!debouncePass()) return@setOnClickListener
                controller?.resetCrashLoop(activity)
            }
        }
        inner.addView(btnResetCrash, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 38)).apply { topMargin = UiStyle.dp(activity, 6) })

        btnReinstallRuntime = UiStyle.createActionButton(activity, "REINSTALL RUNTIME", 0xFF455A64.toInt(), Color.WHITE).apply {
            visibility = View.GONE
            setOnClickListener { onReinstallRuntime.run() }
        }
        inner.addView(btnReinstallRuntime, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 38)).apply { topMargin = UiStyle.dp(activity, 6) })

        dock.addView(inner)
        return dock
    }

    private fun triggerLibraryScan() {
        val ctrl = controller ?: return
        val isReady = ctrl.state == JellyfinController.State.RUNNING && ctrl.startupStage == JellyfinController.StartupStage.READY
        if (!isReady || isRestartInProgress || isScanInProgress || JellyfinLibrarySync.isScanInProgress()) {
            return
        }
        isScanInProgress = true
        scanStatusText = "SCANNING..."
        PendingLibraryStore.publishExternalScanProgress(true, -1, "Scanning Jellyfin libraries...")
        renderState()

        scanExecutor.execute {
            val report = try {
                JellyfinLibrarySync.runFullScan(
                    activity.applicationContext,
                    object : JellyfinLibrarySync.ProgressListener {
                        override fun onProgress(progress: JellyfinLibrarySync.ScanProgress) {
                            if (!PendingLibraryStore.isScanActiveState(progress.state)) {
                                PendingLibraryStore.publishExternalScanProgress(false, 0, "")
                                return
                            }
                            val pct = progress.progressPercent
                            scanStatusText = if (pct > 0 && pct < 100) "SCANNING $pct%" else "SCANNING..."
                            PendingLibraryStore.publishExternalScanProgress(
                                true,
                                if (pct > 0) pct else -1,
                                progress.stageMessage.ifBlank { "Scanning Jellyfin libraries..." }
                            )
                            activity.runOnUiThread {
                                if (!activity.isFinishing && !activity.isDestroyed) {
                                    renderState()
                                }
                            }
                        }
                    }
                )
            } finally {
                PendingLibraryStore.publishExternalScanProgress(false, 0, "")
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                isScanInProgress = false
                scanStatusText = "SCAN LIBRARY"
                PendingLibraryStore.publishExternalScanProgress(false, 0, "")
                renderState()
                if (report.success) {
                    val healthStarted = !MkvRepairService.getState().isBusy
                    if (healthStarted) {
                        MkvRepairService.startLibraryHealthScan(activity.applicationContext)
                    }
                    val baseMsg = if (report.newItems > 0 || report.removedPaths > 0) {
                        "Library scan complete (+${report.newItems}, -${report.removedPaths})"
                    } else {
                        "Library scan complete"
                    }
                    val msg = if (healthStarted) "$baseMsg · Checking file health..." else baseMsg
                    android.widget.Toast.makeText(activity, msg, android.widget.Toast.LENGTH_SHORT).show()
                    refreshJellyfinLibraryAsync(force = true)
                } else {
                    val err = report.errors.firstOrNull()?.takeIf { it.isNotBlank() }
                        ?: "Library scan failed"
                    android.widget.Toast.makeText(activity, err, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun buildRealStartupProgressCard(): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 16), UiStyle.dp(activity, 14), UiStyle.dp(activity, 16), UiStyle.dp(activity, 14))
            background = UiStyle.cardDrawable(activity, UiStyle.COLOR_SURFACE_ELEVATED, 14)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 12) }
        }

        startupProgressHeader = TextView(activity).apply {
            text = "Starting FishBowl Server"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        }
        card.addView(startupProgressHeader)

        startupProgressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true }
        card.addView(startupProgressBar, LinearLayout.LayoutParams(-1, UiStyle.dp(activity, 4)).apply {
            topMargin = UiStyle.dp(activity, 8)
            bottomMargin = UiStyle.dp(activity, 10)
        })

        txtStage1 = createStageText("1. Starting runtime environment").also { card.addView(it) }
        txtStage2 = createStageText("2. Launching FishBowl core server process").also { card.addView(it) }
        txtStage3 = createStageText("3. Waiting for server (binding port 8096)").also { card.addView(it) }
        txtStage4 = createStageText("4. Checking readiness & migrating database").also { card.addView(it) }
        txtStage5 = createStageText("5. Ready").also { card.addView(it) }
        return card
    }

    private fun createStageText(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 13f
        setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 2))
    }

    private fun buildErrorDiagnosticCard(): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 16), UiStyle.dp(activity, 14), UiStyle.dp(activity, 16), UiStyle.dp(activity, 14))
            background = UiStyle.borderedRoundedDrawable(0xFF1B1214.toInt(), 0xFF3C1B1F.toInt(), UiStyle.dp(activity, 1), UiStyle.dp(activity, 14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 12) }
            visibility = View.GONE
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = "SERVER ISSUE DETECTED"
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(0xFFEF5350.toInt())
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            errorCardCategoryText = TextView(activity).apply {
                text = "NOTICE"
                textSize = 10f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(0xFFEF5350.toInt())
                background = UiStyle.roundedDrawable(0xFF3C1B1F.toInt(), UiStyle.dp(activity, 6))
                setPadding(UiStyle.dp(activity, 8), UiStyle.dp(activity, 3), UiStyle.dp(activity, 8), UiStyle.dp(activity, 3))
            }
            addView(errorCardCategoryText, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = UiStyle.dp(activity, 8) })

            addView(UiStyle.createPillCopyButton(activity).apply {
                text = "DISMISS"
                setOnClickListener {
                    errorCardDismissed = true
                    card.visibility = View.GONE
                }
            })
        }
        card.addView(headerRow)

        card.addView(sectionLabel("WHAT HAPPENED"))
        errorCardWhatText = TextView(activity).apply {
            text = "Server process exited unexpectedly."
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        }
        card.addView(errorCardWhatText)

        card.addView(sectionLabel("WHY IT HAPPENED"))
        errorCardWhyText = TextView(activity).apply {
            text = "Jellyfin could not complete startup."
            textSize = 12f
            setTextColor(0xFFFFCDD2.toInt())
        }
        card.addView(errorCardWhyText)

        card.addView(sectionLabel("HOW TO FIX IT"))
        errorCardFixText = TextView(activity).apply {
            text = "1. Tap RESTART SERVER to relaunch.\n2. Open the Logs tab to view details."
            textSize = 12f
            setTextColor(0xFFC8E6C9.toInt())
        }
        card.addView(errorCardFixText)

        val rawContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiStyle.dp(activity, 10), UiStyle.dp(activity, 8), UiStyle.dp(activity, 10), UiStyle.dp(activity, 8))
            background = UiStyle.roundedDrawable(0xFF140D0F.toInt(), UiStyle.dp(activity, 8))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 8) }
        }
        errorCardRawText = TextView(activity).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFEF9A9A.toInt())
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        }
        rawContainer.addView(errorCardRawText)
        card.addView(rawContainer)

        val storageBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 8) }
        }
        btnErrorClearCache = UiStyle.createActionButton(activity, "CLEAR CACHE & FREE SPACE", 0xFFD32F2F.toInt(), Color.WHITE).apply {
            visibility = View.GONE
            setOnClickListener { onClearCache.run() }
        }
        storageBtnRow.addView(btnErrorClearCache, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 38), 1.0f))
        storageBtnRow.addView(View(activity), LinearLayout.LayoutParams(UiStyle.dp(activity, 8), 1))
        btnErrorOpenStorage = UiStyle.createActionButton(activity, "OPEN STORAGE SETTINGS", UiStyle.COLOR_SURFACE_ELEVATED, 0xFFFFB74D.toInt()).apply {
            visibility = View.GONE
            setOnClickListener { StorageScreen.openSystemStorageSettings(activity) }
        }
        storageBtnRow.addView(btnErrorOpenStorage, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 38), 1.0f))
        card.addView(storageBtnRow)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiStyle.dp(activity, 10) }
        }
        val btnCopyReport = UiStyle.createActionButton(activity, "COPY DETAILS", 0xFF3C1B1F.toInt(), 0xFFEF5350.toInt()).apply {
            setOnClickListener { copyErrorReportToClipboard() }
        }
        btnRow.addView(btnCopyReport, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 6) })
        val btnLogs = UiStyle.createActionButton(activity, "VIEW LOGS", UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.COLOR_PRIMARY_TEXT).apply {
            setOnClickListener { onOpenLogsTab.run() }
        }
        btnRow.addView(btnLogs, LinearLayout.LayoutParams(0, -2, 1.0f))
        card.addView(btnRow)

        return card
    }

    private fun sectionLabel(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 10f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        setPadding(0, UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 2))
    }

    private fun updateErrorDiagnosticCard(state: JellyfinController.State) {
        val card = errorDiagnosticCard ?: return
        val ctrl = controller ?: return

        val isError = state == JellyfinController.State.CRASHED ||
            state == JellyfinController.State.CRASH_LOOP ||
            state == JellyfinController.State.FAILED
        val lastErr = ctrl.lastError
        val hasErrorMsg = !lastErr.isNullOrBlank() &&
            state != JellyfinController.State.RUNNING &&
            state != JellyfinController.State.STOPPED

        if (state == JellyfinController.State.RUNNING) {
            errorCardDismissed = false
            card.visibility = View.GONE
            return
        }
        if ((!isError && !hasErrorMsg) || errorCardDismissed) {
            card.visibility = View.GONE
            return
        }

        card.visibility = View.VISIBLE
        val errStr = lastErr.orEmpty()
        val summary = classifyError(state, lastErr, JellyfinController.getAvailableInternalStorageMb())
        btnErrorClearCache?.visibility = if (summary.isStorageFull) View.VISIBLE else View.GONE
        btnErrorOpenStorage?.visibility = if (summary.isStorageFull) View.VISIBLE else View.GONE

        errorCardCategoryText?.text = summary.category
        errorCardWhatText?.text = summary.whatHappened
        errorCardWhyText?.text = summary.whyItHappened
        errorCardFixText?.text = summary.howToFix

        val logs = ctrl.logs
        val logSnippet = if (!logs.isNullOrEmpty()) {
            logs.split("\n").takeLast(4).map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        } else ""
        errorCardRawText?.text = buildString {
            append("State: ").append(state.name)
            if (errStr.isNotEmpty()) append("\nError: ").append(errStr)
            if (logSnippet.isNotEmpty()) append("\nLogs:\n").append(logSnippet)
        }
    }

    private fun checkAndShowErrorPopup(state: JellyfinController.State, lastError: String?) {
        if (state == JellyfinController.State.RUNNING || state == JellyfinController.State.STOPPED || state == JellyfinController.State.UNINITIALIZED) {
            hasShownErrorPopupForIncident = false
            lastPoppedIncident = ""
            return
        }
        val isCritical = state == JellyfinController.State.CRASHED || state == JellyfinController.State.CRASH_LOOP || state == JellyfinController.State.FAILED
        val isStorageFull = classifyError(state, lastError, JellyfinController.getAvailableInternalStorageMb()).isStorageFull
        if (!isCritical && !isStorageFull) return

        val incidentKey = "${state.name}:${lastError.orEmpty()}:${if (isStorageFull) "storage" else "normal"}"
        if (hasShownErrorPopupForIncident && incidentKey == lastPoppedIncident) return
        hasShownErrorPopupForIncident = true
        lastPoppedIncident = incidentKey

        if (activity.isFinishing || activity.isDestroyed) return

        val tv = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
        }
        if (isStorageFull) {
            tv.text = "Device internal storage has less than 50 MB remaining. The server cannot safely write to SQLite or log files.\n\nPlease free up internal storage space."
            UiStyle.showOledDialog(activity, "Critical: Storage Full", "Device storage space exhausted", tv, "CLEAR CACHE", 0xFFEF4444.toInt(), onClearCache, "DISMISS", null)
        } else {
            val msg = if (!lastError.isNullOrEmpty()) lastError else "The server process exited unexpectedly."
            tv.text = "$msg\n\nError details can be copied or shared for bug reports."
            UiStyle.showOledDialog(activity, "Server Stopped Unexpectedly", "State: ${state.name}", tv, "COPY DETAILS", UiStyle.COLOR_ACCENT, Runnable { copyErrorReportToClipboard() }, "DISMISS", null)
        }
    }

    private fun copyErrorReportToClipboard() {
        val sb = StringBuilder()
        sb.append("Fishbowl Jellyfin Issue Report\n")
        sb.append("App Version: ").append(BuildConfig.VERSION_NAME).append(" (Build ").append(BuildConfig.VERSION_CODE).append(")\n")
        sb.append("Jellyfin Core: 12.4.0 ARM64\n")
        sb.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n")
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        controller?.let { ctrl ->
            sb.append("Server State: ").append(ctrl.state.name).append("\n")
            sb.append("Last Error: ").append(ctrl.lastError).append("\n")
            val logs = ctrl.logs
            if (!logs.isNullOrEmpty()) {
                sb.append("\n--- Log Tail ---\n")
                logs.split("\n").takeLast(20).forEach { sb.append(it).append("\n") }
            }
        }
        UiStyle.copyToClipboard(activity, "Fishbowl Error Details", sb.toString(), "Error details copied to clipboard")
    }

    private fun debouncePass(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastButtonActionTimestamp < BUTTON_DEBOUNCE_MS) return false
        lastButtonActionTimestamp = now
        return true
    }
}
