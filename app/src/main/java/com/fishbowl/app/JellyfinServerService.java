package com.fishbowl.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.Context;
import android.content.IntentFilter;
import android.content.BroadcastReceiver;
import com.fishbowl.app.core.HostMaintenance;
import com.fishbowl.app.jellyfin.PendingLibraryStore;
import com.fishbowl.app.jellyfin.JellyfinLibrarySync;
import com.fishbowl.app.devices.PlaybackSession;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Android Background Survival Foreground Service for Jellyfin.
 *
 * Holds PARTIAL_WAKE_LOCK while Jellyfin is starting or running.
 * Activity does not own service lifetime.
 */
public class JellyfinServerService extends Service implements JellyfinController.Listener {

    private static final String TAG              = "JellyfinServerService";
    public  static final String ACTION_START          = "com.fishbowl.app.START";
    public  static final String ACTION_START_JELLYFIN = "com.fishbowl.app.START_JELLYFIN";
    public  static final String ACTION_STOP_JELLYFIN  = "com.fishbowl.app.STOP_JELLYFIN";
    public  static final String ACTION_START_ALL      = "com.fishbowl.app.START_ALL";
    public  static final String ACTION_RESTART_ALL    = "com.fishbowl.app.RESTART_ALL";
    public  static final String ACTION_STOP           = "com.fishbowl.app.STOP";
    public  static final String ACTION_STOP_ALL       = "com.fishbowl.app.STOP_ALL";
    public  static final String ACTION_KEEP_ALIVE     = "com.fishbowl.app.KEEP_ALIVE";
    public  static final String CHANNEL_ID            = "fishbowl_server_service_v2";
    private static final String LEGACY_CHANNEL_ID     = "fishbowl_server_service";
    private static final String LEGACY_PLAYBACK_CHANNEL_ID = "fishbowl_playback_monitor";
    private static final int    NOTIFICATION_ID       = 1001;
    private static final int    LEGACY_PLAYBACK_NOTIF_ID = 1002;
    private final com.fishbowl.app.core.DeferredStartupScheduler deferredScheduler =
            new com.fishbowl.app.core.DeferredStartupScheduler();
    private final com.fishbowl.app.core.TranscodeAdmissionController admissionController =
            new com.fishbowl.app.core.TranscodeAdmissionController();
    private final java.util.Map<String, String> admittedTranscodeSignatures = new java.util.HashMap<>();
    private volatile boolean adaptiveThrottleApplied = false;
    private volatile boolean adaptiveThrottlePrevEnabled = false;
    private volatile int adaptiveThrottlePrevDelay = 180;
    private volatile long adaptiveThrottleSinceElapsedMs = 0L;
    private static final String PREF_TRANSCODING = "fishbowl_transcoding";
    private static final String KEY_ADAPTIVE_THROTTLE_APPLIED = "adaptive_throttle_applied";
    private static final String KEY_ADAPTIVE_THROTTLE_PREV_ENABLED = "adaptive_throttle_prev_enabled";
    private static final String KEY_ADAPTIVE_THROTTLE_PREV_DELAY = "adaptive_throttle_prev_delay";
    private volatile String lastAdmissionSummary = "idle";
    private static volatile String globalAdmissionSummary = "idle";

    public static String getGlobalAdmissionSummary() {
        return globalAdmissionSummary;
    }
    private volatile boolean playbackMonitorActive = false;
    private volatile boolean lastWasRunning = false;
    private volatile long lastScanNotifUpdateMs = 0L;
    private volatile int lastScanNotifPct = Integer.MIN_VALUE;
    private final com.fishbowl.app.jellyfin.PendingLibraryStore.LiveStatusListener scanNotifListener =
            this::onLibraryScanStatusChanged;

    private void onLibraryScanStatusChanged(com.fishbowl.app.jellyfin.PendingLibraryStore.LiveScanStatus status) {
        if (controller == null || !controller.isRunning()) return;
        java.util.List<com.fishbowl.app.devices.PlaybackSession> playing = activePlaybackSessions;
        if (playing != null && !playing.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (status.getActive()) {
            int pct = status.getPercent();
            if (pct >= 100 && !status.isSyncingLibs()
                    && !com.fishbowl.app.jellyfin.JellyfinLibrarySync.isScanInProgress()) {
                lastScanNotifPct = Integer.MIN_VALUE;
                lastScanNotifUpdateMs = 0L;
                updateNotificationState();
                return;
            }
            boolean pctJump = pct >= 0 && lastScanNotifPct >= 0 && Math.abs(pct - lastScanNotifPct) >= 2;
            if (lastScanNotifPct != Integer.MIN_VALUE && !pctJump && (now - lastScanNotifUpdateMs) < 450L) {
                return;
            }
            lastScanNotifUpdateMs = now;
            lastScanNotifPct = pct;
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && canPostNotifications()) {
                nm.notify(NOTIFICATION_ID, buildLibraryScanNotification(status));
            }
        } else {
            lastScanNotifPct = Integer.MIN_VALUE;
            lastScanNotifUpdateMs = 0L;
            updateNotificationState();
        }
    }
    private static volatile int activePlaybackSessionCount = 0;

    public static int getActivePlaybackSessionCount() {
        return activePlaybackSessionCount;
    }

    private volatile java.util.List<com.fishbowl.app.devices.PlaybackSession> activePlaybackSessions = java.util.Collections.emptyList();
    private volatile String notifAnchorKey = "";
    private volatile long notifAnchorTicks = 0L;
    private volatile long notifAnchorElapsedMs = 0L;
    private volatile String cachedNotifPosterId = null;
    private volatile String cachedNotifPosterTag = null;
    private volatile android.graphics.Bitmap cachedNotifPortraitBmp = null;
    private volatile android.graphics.Bitmap cachedNotifSquareBmp = null;
    private final Runnable notificationTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!playbackMonitorActive || controller == null || !controller.isRunning()) return;
            java.util.List<com.fishbowl.app.devices.PlaybackSession> snap = activePlaybackSessions;
            if (snap.size() != 1) return;
            com.fishbowl.app.devices.PlaybackSession pb = snap.get(0);
            if (pb.isPaused()) return;
            if (!isScreenInteractive() || HostMaintenance.underPressure()) {
                // Five-second session polling keeps progress current during resource pressure.
                // Polling restarts lightweight ticks after recovery.
                return;
            }
            long nowMs = android.os.SystemClock.elapsedRealtime();
            long elapsedMs = Math.max(0L, Math.min(60_000L, nowMs - notifAnchorElapsedMs));
            long liveTicks = notifAnchorTicks + (elapsedMs * (com.fishbowl.app.ui.HomeJellyfinFormatter.TICKS_PER_SECOND / 1000L));
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null && canPostNotifications()) {
                    nm.notify(NOTIFICATION_ID, buildUnifiedPlaybackNotification(snap, liveTicks));
                }
            } catch (Throwable ignored) {}
            long delayMs = Math.max(250L, Math.min(1000L, 1000L - (nowMs % 1000L)));
            lockHandler.postDelayed(this, delayMs);
        }
    };
    private final Runnable playbackPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!playbackMonitorActive || controller == null || !controller.isRunning()) {
                activePlaybackSessions = java.util.Collections.emptyList();
                activePlaybackSessionCount = 0;
                cancelLegacyPlaybackNotification();
                return;
            }
            if (!destroyed && !networkExecutor.isShutdown()) {
                try {
                    networkExecutor.execute(JellyfinServerService.this::pollAndUpdatePlaybackNotification);
                } catch (java.util.concurrent.RejectedExecutionException ignored) {}
            }
        }
    };

    /**
     * Ensures the foreground service is running so status-bar and lock-screen notifications
     * appear even when Jellyfin is started or reinstalled directly via JellyfinController.
     */
    public static void ensureForeground(android.content.Context context) {
        if (context == null) return;
        try {
            Intent svc = new Intent(context.getApplicationContext(), JellyfinServerService.class);
            svc.setAction(ACTION_KEEP_ALIVE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.getApplicationContext().startForegroundService(svc);
            } else {
                context.getApplicationContext().startService(svc);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not start foreground notification service: " + t.getMessage());
        }
    }

    private JellyfinController controller;
    private PowerManager.WakeLock wakeLock;
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private android.net.wifi.WifiManager.MulticastLock multicastLock;
    private android.os.FileObserver ffmpegLogObserver;
    private String ffmpegLogObserverPath = "";
    private boolean idleOffSampleToggle = false;
    private final android.os.Handler lockHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private static final long DISCOVERY_WINDOW_MS = 60_000L; // 60 seconds SSDP/mDNS discovery window
    private final Runnable multicastReleaseRunnable = () -> {
        synchronized (JellyfinServerService.this) {
            if (multicastLock != null && multicastLock.isHeld()) {
                try {
                    multicastLock.release();
                    Log.i(TAG, "Wi-Fi MulticastLock released after discovery window (battery optimization)");
                } catch (Exception e) {
                    Log.w(TAG, "Failed to release MulticastLock: " + e.getMessage());
                }
            }
        }
    };
    private boolean hasStarted = false;
    private volatile boolean stickyRecoveryPending = false;
    private long serviceStartTimeMs = 0;
    private ConnectivityManager.NetworkCallback networkCallback;
    private volatile String lastNetworkSignature = "";
    private volatile String lastDnsSignature = "";
    private final ExecutorService networkExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FishbowlServiceNetwork");
        t.setDaemon(true);
        return t;
    });
    private final Runnable debouncedNetworkRefreshRunnable = () -> {
        if (!networkExecutor.isShutdown()) networkExecutor.execute(this::evaluateNetworkTransition);
    };

    private static final String PREF_NAME = "fishbowl_service";
    private static final String KEY_STACK_ACTIVE = "stack_active";

    private boolean isStackActivePref() {
        return getSharedPreferences(PREF_NAME, MODE_PRIVATE).getBoolean(KEY_STACK_ACTIVE, false);
    }

    private void setStackActivePref(boolean active) {
        getSharedPreferences(PREF_NAME, MODE_PRIVATE).edit().putBoolean(KEY_STACK_ACTIVE, active).apply();
    }

    private final com.fishbowl.app.diagnostics.PerformanceSampler performanceSampler =
            new com.fishbowl.app.diagnostics.PerformanceSampler();
    private final com.fishbowl.app.diagnostics.PlaybackReportTracker playbackReportTracker =
            new com.fishbowl.app.diagnostics.PlaybackReportTracker();
    private boolean monitoringScreen;
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (destroyed || intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_SCREEN_OFF.equals(action)) {
                boolean on = Intent.ACTION_SCREEN_ON.equals(action);
                if (!destroyed && !networkExecutor.isShutdown()) {
                    try {
                        networkExecutor.execute(() -> {
                            if (!destroyed) playbackReportTracker.onScreenChanged(on);
                        });
                    } catch (java.util.concurrent.RejectedExecutionException ignored) {}
                }
                org.json.JSONObject evt = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("screen_state");
                com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "interactive", on);
                com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(getApplicationContext(), evt);
            } else if (Intent.ACTION_POWER_CONNECTED.equals(action) || Intent.ACTION_POWER_DISCONNECTED.equals(action)) {
                boolean charging = Intent.ACTION_POWER_CONNECTED.equals(action);
                if (!destroyed && !networkExecutor.isShutdown()) {
                    try {
                        networkExecutor.execute(() -> {
                            if (!destroyed) playbackReportTracker.onPowerChanged(charging);
                        });
                    } catch (java.util.concurrent.RejectedExecutionException ignored) {}
                }
                org.json.JSONObject evt = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("power_state");
                com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "plugged", charging);
                com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(getApplicationContext(), evt);
            }
        }
    };
    private final java.util.concurrent.ScheduledExecutorService diagnosticsExecutor =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "FishbowlPerformanceSampler");
                t.setDaemon(true);
                return t;
            });
    private static final class SessionMetrics {
        final int total, transcode, directPlay, directStream;
        final long observedAt = android.os.SystemClock.elapsedRealtime();
        SessionMetrics(int total, int transcode, int directPlay, int directStream) {
            this.total = total; this.transcode = transcode;
            this.directPlay = directPlay; this.directStream = directStream;
        }
    }
    private volatile SessionMetrics lastSessionMetrics;
    private boolean optionalWorkSuppressed; // accessed only on the network executor

    private volatile boolean destroyed;
    private final Runnable debouncedFfmpegLogScanRunnable = () -> {
        if (!destroyed && !networkExecutor.isShutdown()) {
            try {
                networkExecutor.execute(() -> {
                    if (destroyed) return;
                    com.fishbowl.app.diagnostics.TranscodeLogTracker.scanFfmpegLogsIfDue(getApplicationContext());
                    syncFfmpegLogObserver();
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {}
        }
    };
    private final Runnable stickyRecoveryStartRunnable = () -> {
        stickyRecoveryPending = false;
        if (destroyed || !isStackActivePref() || controller == null) return;
        hasStarted = true;
        acquireLocks();
        acquireDiscoveryMulticastLock(DISCOVERY_WINDOW_MS);
        promoteToForeground(buildNotification("Jellyfin Server", "Recovering...", false));
        controller.markServiceReady();
        controller.start(getApplicationContext());
        updateNotificationState();
    };
    private boolean monitoringVolumes;
    private boolean storageLow;
    private com.fishbowl.app.diagnostics.ResourceMonitor resourceMonitor;
    private boolean cachedIsLowRamDevice;
    private long idleSinceElapsedMs;
    private boolean idleCachesTrimmed;
    private final BroadcastReceiver volumeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (destroyed || intent.getData() == null || intent.getData().getPath() == null) return;
            boolean mounted = Intent.ACTION_MEDIA_MOUNTED.equals(intent.getAction());
            boolean changed = HostMaintenance.volumeChanged(intent.getData().getPath(), mounted);
            if (!mounted && JellyfinLibrarySync.isScanInProgress()) {
                JellyfinLibrarySync.cancelCurrentScan();
                PendingLibraryStore.requestAutoScan("drive_recheck");
            }
            if (mounted && changed) PendingLibraryStore.requestAutoScan("drive_returned");
        }
    };

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_MODERATE) {
            com.fishbowl.app.ui.HomeImageCache.clearMemory();
            if (activePlaybackSessions.isEmpty() || level >= TRIM_MEMORY_RUNNING_CRITICAL) {
                cachedNotifPortraitBmp = null;
                cachedNotifSquareBmp = null;
                cachedNotifPosterId = null;
                cachedNotifPosterTag = null;
            }
        }
        if (level >= TRIM_MEMORY_UI_HIDDEN || level >= TRIM_MEMORY_BACKGROUND) {
            com.fishbowl.app.diagnostics.DiagnosticHistory.trimMemoryCaches();
        }
        if ((level >= TRIM_MEMORY_RUNNING_LOW && level != TRIM_MEMORY_UI_HIDDEN)
                || level >= TRIM_MEMORY_BACKGROUND) {
            HostMaintenance.memoryPressure();
        }
    }

    private void checkMaintenance(boolean active, boolean hot, boolean lowMemory) {
        long free = JellyfinController.getAvailableInternalStorageMb();
        if (free < 200 && !storageLow) Log.w(TAG, "Low server storage, postponing automatic scans: " + free + " MiB");
        storageLow = free < 200;
        boolean idle = HostMaintenance.canRun(active, hot, lowMemory,
                free, android.os.SystemClock.elapsedRealtime());
        if (idle && !destroyed && playbackMonitorActive && controller.isRunning()) {
            PendingLibraryStore.runDeferredScan(getApplicationContext());
        }
    }

    // -- Lifecycle -------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        controller = JellyfinController.getInstance();
        controller.setContext(getApplicationContext());
        controller.addListener(this);
        android.content.SharedPreferences tcPrefs = getSharedPreferences(PREF_TRANSCODING, MODE_PRIVATE);
        adaptiveThrottleApplied = tcPrefs.getBoolean(KEY_ADAPTIVE_THROTTLE_APPLIED, false);
        adaptiveThrottlePrevEnabled = tcPrefs.getBoolean(KEY_ADAPTIVE_THROTTLE_PREV_ENABLED, false);
        adaptiveThrottlePrevDelay = tcPrefs.getInt(KEY_ADAPTIVE_THROTTLE_PREV_DELAY, 180);
        if (adaptiveThrottleApplied) {
            adaptiveThrottleSinceElapsedMs = android.os.SystemClock.elapsedRealtime();
        }
        resourceMonitor = new com.fishbowl.app.diagnostics.ResourceMonitor(getApplicationContext());
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) cachedIsLowRamDevice = am.isLowRamDevice();
        } catch (RuntimeException ignored) {}
        diagnosticsExecutor.scheduleWithFixedDelay(() -> {
            if (destroyed) return;
            try {
                SessionMetrics m = lastSessionMetrics;
                boolean activeNow = m != null && m.total > 0;
                boolean idleScreenOff = !activeNow && !isScreenInteractive();
                if (idleScreenOff) {
                    idleOffSampleToggle = !idleOffSampleToggle;
                    if (idleOffSampleToggle) {
                        return;
                    }
                } else {
                    idleOffSampleToggle = false;
                }
                performanceSampler.capture(getApplicationContext(), controller,
                        m != null ? m.total : 0, m != null ? m.transcode : 0,
                        m != null ? m.directPlay : 0, m != null ? m.directStream : 0,
                        m != null ? m.observedAt : 0L);
                if (controller.isRunning() || activeNow) {
                    com.fishbowl.app.diagnostics.TranscodeLogTracker.scanIfDue(getApplicationContext(), idleScreenOff);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Optional diagnostic sample failed", e);
            }
        }, 60, 60, java.util.concurrent.TimeUnit.SECONDS);
        registerNetworkMonitor();
        IntentFilter volumes = new IntentFilter();
        volumes.addDataScheme("file");
        volumes.addAction(Intent.ACTION_MEDIA_MOUNTED);
        volumes.addAction(Intent.ACTION_MEDIA_EJECT);
        volumes.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        volumes.addAction(Intent.ACTION_MEDIA_REMOVED);
        volumes.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(volumeReceiver, volumes, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(volumeReceiver, volumes);
            monitoringVolumes = true;
        } catch (RuntimeException ex) { Log.w(TAG, "Storage monitoring unavailable", ex); }
        try {
            IntentFilter screenFilter = new IntentFilter();
            screenFilter.addAction(Intent.ACTION_SCREEN_ON);
            screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
            screenFilter.addAction(Intent.ACTION_POWER_CONNECTED);
            screenFilter.addAction(Intent.ACTION_POWER_DISCONNECTED);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(screenReceiver, screenFilter);
            monitoringScreen = true;
        } catch (RuntimeException ex) { Log.w(TAG, "Screen/power monitoring unavailable", ex); }
        com.fishbowl.app.jellyfin.PendingLibraryStore.addLiveStatusListener(scanNotifListener);
        promoteToForeground(buildNotification("Jellyfin Server", "Starting...", false));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_START_JELLYFIN.equals(action) || ACTION_START.equals(action) || ACTION_START_ALL.equals(action)) {
                Log.i(TAG, "Service received start action (" + action + ") - launching Jellyfin server");
                stickyRecoveryPending = false;
                lockHandler.removeCallbacks(stickyRecoveryStartRunnable);
                com.fishbowl.app.core.CrashLoopGuard.clear(getApplicationContext());
                setStackActivePref(true);
                hasStarted = true;
                promoteToForeground(buildNotification("Jellyfin Server", "Starting...", false));
                controller.markServiceReady();
                acquireLocks();
                controller.start(getApplicationContext());
                updateNotificationState();
            } else if (ACTION_STOP_JELLYFIN.equals(action) || ACTION_STOP_ALL.equals(action) || ACTION_STOP.equals(action)) {
                Log.i(TAG, "Service received stop action (" + action + ") - stopping Jellyfin server");
                stickyRecoveryPending = false;
                lockHandler.removeCallbacks(stickyRecoveryStartRunnable);
                setStackActivePref(false);
                hasStarted = false;
                deferredScheduler.cancelAll();
                stopFfmpegLogObserver();
                releaseLocks();
                controller.stop();
                updateNotificationState();
                stopSelf(startId);
            } else if (ACTION_RESTART_ALL.equals(action)) {
                Log.i(TAG, "Service received restart action - restarting Jellyfin server");
                stickyRecoveryPending = false;
                lockHandler.removeCallbacks(stickyRecoveryStartRunnable);
                com.fishbowl.app.core.CrashLoopGuard.clear(getApplicationContext());
                setStackActivePref(true);
                hasStarted = true;
                deferredScheduler.cancelAll();
                promoteToForeground(buildNotification("Jellyfin Server", "Restarting...", false));
                controller.markServiceReady();
                acquireLocks();
                controller.restart(getApplicationContext());
                updateNotificationState();
            } else if (ACTION_KEEP_ALIVE.equals(action)) {
                setStackActivePref(true);
                hasStarted = true;
                acquireLocks();
                promoteToForeground(buildNotification("Jellyfin Server", "Starting...", false));
                updateNotificationState();
            }
        } else {
            // Null intent means START_STICKY recreation; inspect ApplicationExitInfo off the main
            // thread while holding foreground-service protection so Android 16 FGS deadlines hold.
            boolean wasActive = isStackActivePref();
            Log.i(TAG, "JellyfinServerService recreated (intent=null, wasActive=" + wasActive + ")");
            if (wasActive) {
                if (controller != null && (controller.isRunning()
                        || controller.getState() == JellyfinController.State.STARTING
                        || controller.getState() == JellyfinController.State.INITIALIZING)) {
                    hasStarted = true;
                    updateNotificationState();
                    return START_STICKY;
                }
                stickyRecoveryPending = true;
                hasStarted = true;
                acquireLocks();
                promoteToForeground(buildNotification("Jellyfin Server", "Checking server...", false));
                if (!destroyed && !networkExecutor.isShutdown()) {
                    try {
                        networkExecutor.execute(this::handleStickyRecreationAsync);
                    } catch (java.util.concurrent.RejectedExecutionException ignored) {}
                }
            } else {
                org.json.JSONObject recreation = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("sticky_service_recreated");
                com.fishbowl.app.diagnostics.DiagnosticHistory.put(recreation, "wasActive", false);
                com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(getApplicationContext(), recreation);
                Log.i(TAG, "Jellyfin was stopped prior to OS kill; releasing resources and terminating service.");
                releaseLocks();
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        stopForeground(STOP_FOREGROUND_REMOVE);
                    } else {
                        stopForeground(true);
                    }
                    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                    if (nm != null) {
                        nm.cancel(NOTIFICATION_ID);
                    }
                } catch (Throwable ignored) {}
                stopSelf();
            }
        }

        return START_STICKY; // Restart service if killed by the OS
    }

    private void handleStickyRecreationAsync() {
        if (destroyed || !isStackActivePref() || controller == null) {
            stickyRecoveryPending = false;
            return;
        }
        final Context appCtx = getApplicationContext();
        // If the Jellyfin child process survived a host-process kill, adopt it without burning a guard slot.
        if (controller.isPortListening(8096, 120) && controller.isHealthy()) {
            Log.i(TAG, "START_STICKY recreation adopted already-healthy Jellyfin on port 8096");
            stickyRecoveryPending = false;
            controller.reconcileStateAsync();
            lockHandler.post(this::updateNotificationState);
            return;
        }

        int exitReason = -1;
        int importance = -1;
        int exitedPid = -1;
        String exitDesc = "";
        String dedupKey = null;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                android.app.ActivityManager am = (android.app.ActivityManager) appCtx.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    long nowMs = System.currentTimeMillis();
                    java.util.List<android.app.ApplicationExitInfo> exits =
                            am.getHistoricalProcessExitReasons(appCtx.getPackageName(), 0, 8);
                    for (android.app.ApplicationExitInfo e : exits) {
                        String pn = e.getProcessName();
                        if (pn != null && !pn.equals(appCtx.getPackageName())) continue;
                        if (e.getTimestamp() > 0L && (nowMs - e.getTimestamp()) > 15L * 60_000L) continue;
                        exitReason = e.getReason();
                        importance = e.getImportance();
                        exitedPid = e.getPid();
                        exitDesc = e.getDescription() != null ? e.getDescription().trim() : "";
                        dedupKey = e.getTimestamp() + ":" + exitedPid;
                        break;
                    }
                }
            } catch (Throwable ignored) {}
        }

        String category = com.fishbowl.app.core.CrashLoopGuard.classifyAndroidExitCategory(exitReason, importance);
        String reasonLabel = exitReason > 0
                ? com.fishbowl.app.diagnostics.DiagnosticHistory.exitReason(exitReason).toUpperCase(java.util.Locale.US)
                : "UNKNOWN";
        String detail = (exitReason > 0
                ? (reasonLabel + " imp=" + importance + " pid=" + exitedPid + (exitDesc.isEmpty() ? "" : " " + exitDesc))
                : "START_STICKY (no exit info)");

        org.json.JSONObject recreation = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("sticky_service_recreated");
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(recreation, "wasActive", true);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(recreation, "exitReason", exitReason > 0 ? exitReason : null);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(recreation, "exitReasonLabel", reasonLabel);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(recreation, "exitCategory", category);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(recreation, "importance", importance > 0 ? importance : null);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(recreation, "exitedPid", exitedPid > 0 ? exitedPid : null);
        com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(appCtx, recreation);

        long freeMb = JellyfinController.getAvailableInternalStorageMb();
        if (freeMb < 50L) {
            stickyRecoveryPending = false;
            releaseLocks();
            controller.enterCrashLoopForExternalGuard(appCtx,
                    "Storage full (" + freeMb + " MB free): auto-recovery paused.");
            lockHandler.post(this::updateNotificationState);
            return;
        }

        // Benign APK updates should recover cleanly without consuming a crash-loop slot.
        if (com.fishbowl.app.core.CrashLoopGuard.shouldIgnoreStickyExitReason(exitReason)) {
            Log.i(TAG, "Recovering cleanly after " + reasonLabel + " without counting crash-loop slot");
            lockHandler.removeCallbacks(stickyRecoveryStartRunnable);
            lockHandler.postDelayed(stickyRecoveryStartRunnable, 1_000L);
            return;
        }

        com.fishbowl.app.core.CrashLoopGuard.Decision guard =
                com.fishbowl.app.core.CrashLoopGuard.recordStickyRecreation(
                        appCtx, System.currentTimeMillis(), category, detail, exitReason, importance, dedupKey);
        if (destroyed) return;
        if (!guard.allowRestart) {
            stickyRecoveryPending = false;
            releaseLocks();
            controller.enterCrashLoopForExternalGuard(appCtx,
                    "CRASH LOOP DETECTED: repeated OS kills/restarts (" + guard.attemptsInWindow
                            + " in 10 min, last: " + detail + "). Tap Reset to resume.");
            lockHandler.post(this::updateNotificationState);
        } else {
            promoteToForeground(buildNotification("Jellyfin Server",
                    "Recovering in " + (guard.delayMs / 1000L) + "s...", false));
            lockHandler.removeCallbacks(stickyRecoveryStartRunnable);
            lockHandler.postDelayed(stickyRecoveryStartRunnable, guard.delayMs);
        }
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        stickyRecoveryPending = false;
        lockHandler.removeCallbacks(stickyRecoveryStartRunnable);
        stopFfmpegLogObserver();
        deferredScheduler.shutdown();
        diagnosticsExecutor.shutdownNow();
        if (monitoringVolumes) unregisterReceiver(volumeReceiver);
        if (monitoringScreen) {
            try { unregisterReceiver(screenReceiver); } catch (RuntimeException ignored) {}
            monitoringScreen = false;
        }
        try { playbackReportTracker.flushAll(getApplicationContext(), "server_stopped"); }
        catch (RuntimeException ignored) {}
        HostMaintenance.resetVolumeEvents();
        stopPlaybackMonitoring();
        admissionController.clear();
        admittedTranscodeSignatures.clear();
        globalAdmissionSummary = "stopped";
        com.fishbowl.app.jellyfin.PendingLibraryStore.removeLiveStatusListener(scanNotifListener);
        unregisterNetworkMonitor();
        networkExecutor.shutdownNow();
        controller.removeListener(this);
        PasswordResetManager.getInstance(getApplicationContext()).stopMonitoring();
        releaseLocks();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIFICATION_ID);
            }
        } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Log.i(TAG, "Fishbowl task removed from recents - preserving foreground server");
        super.onTaskRemoved(rootIntent);
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) { return null; }

    // -- Listeners -------------------------------------------------------------

    @Override
    public void onServerChanged(final JellyfinController.State state) {
        updateNotificationState();
        FishbowlQuickSettingsTileService.requestTileUpdate(this, state);
    }

    @Override
    public void onBootstrapProgress(final String message, final int percent) {
        updateNotificationState();
    }

    private void scheduleDeferredPostStartupTasks(final int generation) {
        final Context appCtx = getApplicationContext();
        java.util.List<com.fishbowl.app.core.DeferredStartupScheduler.Task> tasks = new java.util.ArrayList<>();
        tasks.add(new com.fishbowl.app.core.DeferredStartupScheduler.Task(
                "host_discovery_and_reset_monitor", 2_000L, false, () -> {
            acquireDiscoveryMulticastLock(DISCOVERY_WINDOW_MS);
            PasswordResetManager.getInstance(appCtx).startMonitoring();
        }));
        tasks.add(new com.fishbowl.app.core.DeferredStartupScheduler.Task(
                "runtime_artifact_cleanup", 5_000L, true, () -> {
            // Only walk usr/ once per runtime version signature to avoid wasted I/O on repeat boots.
            java.io.File prefix = com.fishbowl.app.core.AppPaths.getPrefixDir();
            java.io.File dotnet = new java.io.File(prefix, "lib/dotnet/dotnet");
            java.io.File jf = new java.io.File(prefix, "lib/jellyfin/jellyfin.dll");
            String sig = dotnet.length() + ":" + dotnet.lastModified() + ":" + jf.length() + ":" + jf.lastModified();
            android.content.SharedPreferences sp = appCtx.getSharedPreferences("fishbowl_startup_cache", MODE_PRIVATE);
            if (!sig.equals(sp.getString("pruned_runtime_sig", ""))) {
                long freed = HostMaintenance.pruneUnusedRuntimeArtifacts(
                        appCtx.getFilesDir(), appCtx.getCacheDir(), System.currentTimeMillis());
                sp.edit().putString("pruned_runtime_sig", sig).apply();
                if (freed > 0L) Log.i(TAG, "Deferred cleanup freed " + (freed / (1024L * 1024L)) + " MiB");
            }
            boolean repairBusy = com.fishbowl.app.repair.MkvRepairService.getState().isBusy();
            long repairFreed = HostMaintenance.pruneStaleMkvRepairTemp(
                    appCtx.getExternalFilesDir(null), appCtx.getCacheDir(), repairBusy, System.currentTimeMillis());
            if (repairFreed > 0L) {
                Log.i(TAG, "Cleared stale MKV repair temp files: " + (repairFreed / (1024L * 1024L)) + " MiB");
            }
        }));
        tasks.add(new com.fishbowl.app.core.DeferredStartupScheduler.Task(
                "capabilities_and_log_refresh", 8_000L, true, () -> {
            com.fishbowl.app.diagnostics.TranscodeLogTracker.scanIfDue(appCtx, !isScreenInteractive());
            com.fishbowl.app.core.HardwareAccelerationPolicy.probeRuntimeCapabilities(appCtx);
            if (JellyfinEncodingConfig.needsHwReverify(appCtx)) {
                com.fishbowl.app.core.HardwareAccelerationPolicy.SelfCheckResult check =
                        com.fishbowl.app.core.HardwareAccelerationPolicy.runMediaCodecSelfCheck(appCtx);
                JellyfinEncodingConfig.clearNeedsHwReverify(appCtx);
                String mode = JellyfinEncodingConfig.getShiftMode(appCtx);
                if (check.hasAnyVerified()
                        && (JellyfinEncodingConfig.SHIFT_HW.equals(mode)
                        || JellyfinEncodingConfig.SHIFT_AUTO.equals(mode))) {
                    JellyfinEncodingConfig.setShiftModeWithVerified(appCtx, mode, check);
                    Log.i(TAG, "Auto re-verified MediaCodec after runtime change: " + check.summary);
                } else {
                    Log.w(TAG, "MediaCodec re-verify stayed on software: " + check.summary);
                }
            }
        }));
        tasks.add(new com.fishbowl.app.core.DeferredStartupScheduler.Task(
                "deferred_auto_scan", 15_000L, true, () -> {
            com.fishbowl.app.jellyfin.PendingLibraryStore.requestAutoScan("server_start");
            com.fishbowl.app.jellyfin.PendingLibraryStore.runDeferredScan(appCtx);
        }));

        deferredScheduler.scheduleBatch(generation, tasks,
                new com.fishbowl.app.core.DeferredStartupScheduler.Gate() {
                    @Override
                    public boolean isStillActive(int gen) {
                        return !destroyed && controller != null && controller.isRunning()
                                && controller.getLaunchGeneration() == gen;
                    }

                    @Override
                    public boolean shouldDeferHeavyWork() {
                        java.util.List<com.fishbowl.app.devices.PlaybackSession> playing = activePlaybackSessions;
                        if (playing != null && !playing.isEmpty()) return true;
                        int transcodes = (controller != null && controller.getTranscodeStatus() != null)
                                ? controller.getTranscodeStatus().activeSessionCount : 0;
                        if (transcodes > 0) return true;
                        return HostMaintenance.underPressure()
                                || JellyfinController.getAvailableInternalStorageMb() < 200L;
                    }
                },
                new com.fishbowl.app.core.DeferredStartupScheduler.CompletionCallback() {
                    @Override
                    public void onBatchStarted(int gen, long nowNano) {
                        if (controller != null) controller.recordDeferredBatchTiming(gen, false, nowNano);
                    }

                    @Override
                    public void onBatchCompleted(int gen, long nowNano) {
                        if (controller != null) controller.recordDeferredBatchTiming(gen, true, nowNano);
                    }
                });
    }

    private void updateNotificationState() {
        lockHandler.post(() -> {
            if (destroyed) return;
            JellyfinController.State jfState = controller != null ? controller.getState() : JellyfinController.State.STOPPED;
            boolean jfRunning = (jfState == JellyfinController.State.RUNNING);
            boolean isInitializing = (jfState == JellyfinController.State.INITIALIZING);
            boolean isStarting = (jfState == JellyfinController.State.STARTING || isInitializing || stickyRecoveryPending);
            boolean isFailed = (jfState == JellyfinController.State.FAILED || jfState == JellyfinController.State.CRASHED || jfState == JellyfinController.State.CRASH_LOOP);

            if (jfRunning) {
                if (serviceStartTimeMs == 0) {
                    serviceStartTimeMs = System.currentTimeMillis();
                }
            } else if (!isStarting) {
                serviceStartTimeMs = 0;
            }

            if (jfRunning || isStarting) {
                hasStarted = true;
                acquireLocks();

                String lan = getLanAddress();
                String fullUrl = (lan != null) ? lan : "http://127.0.0.1:8096";

                String title;
                String shortText;
                String expandedText;
                String subText;
                int iconRes = R.drawable.ic_notification_jellyfin;

                if (isInitializing) {
                    int pct = controller != null ? controller.getBootstrapProgressPercent() : 0;
                    String bMsg = controller != null ? controller.getBootstrapProgressMessage() : "Extracting runtime...";
                    int displayPct = Math.max(5, pct);
                    title = "Jellyfin Setup (" + displayPct + "%)";
                    shortText = (bMsg != null && !bMsg.isEmpty()) ? bMsg : "Configuring server environment...";
                    expandedText = shortText;
                    subText = displayPct + "%";
                } else if (isStarting) {
                    title = "Jellyfin Server";
                    shortText = "Starting server...";
                    expandedText = "Starting server...";
                    subText = "Starting";
                } else {
                    title = "Jellyfin Server";
                    shortText = fullUrl;
                    subText = "Online";
                    expandedText = fullUrl;
                }

                Notification notification;
                java.util.List<com.fishbowl.app.devices.PlaybackSession> playing = activePlaybackSessions;
                com.fishbowl.app.jellyfin.PendingLibraryStore.LiveScanStatus scanStatus =
                        com.fishbowl.app.jellyfin.PendingLibraryStore.getLiveStatus();
                if (jfRunning && playing != null && !playing.isEmpty()) {
                    notification = buildUnifiedPlaybackNotification(playing);
                } else if (jfRunning && scanStatus.getActive()) {
                    notification = buildLibraryScanNotification(scanStatus);
                } else {
                    notification = buildNotification(title, shortText, expandedText, subText, iconRes, jfRunning, jfRunning, isInitializing, isFailed);
                }
                cancelLegacyPlaybackNotification();
                promoteToForeground(notification);
                if (jfRunning) {
                    startPlaybackMonitoring();
                    syncFfmpegLogObserver();
                    if (!lastWasRunning) {
                        lastWasRunning = true;
                        scheduleDeferredPostStartupTasks(controller.getLaunchGeneration());
                    }
                } else {
                    if (lastWasRunning) deferredScheduler.cancelAll();
                    lastWasRunning = false;
                    stopFfmpegLogObserver();
                    stopPlaybackMonitoring();
                }
                com.fishbowl.app.widget.FishbowlWidgetProvider.updateAllWidgets(getApplicationContext());
            } else if (isFailed && hasStarted) {
                deferredScheduler.cancelAll();
                stopPlaybackMonitoring();
                serviceStartTimeMs = 0;
                releaseLocks();
                String err = (controller != null && controller.getLastError() != null) ? controller.getLastError() : "Server stopped unexpectedly";
                String title = (jfState == JellyfinController.State.CRASH_LOOP) ? "Jellyfin: Crash Loop" : "Jellyfin: Server Error";
                Notification failNotif = buildNotification(title, err, err, "Error", R.drawable.ic_notification_jellyfin, false, false, false, true);
                promoteToForeground(failNotif);
                com.fishbowl.app.widget.FishbowlWidgetProvider.updateAllWidgets(getApplicationContext());
            } else if (hasStarted) {
                deferredScheduler.cancelAll();
                stopPlaybackMonitoring();
                serviceStartTimeMs = 0;
                hasStarted = false;
                releaseLocks();
                com.fishbowl.app.widget.FishbowlWidgetProvider.updateAllWidgets(getApplicationContext());
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        stopForeground(STOP_FOREGROUND_REMOVE);
                    } else {
                        stopForeground(true);
                    }
                    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                    if (nm != null) {
                        nm.cancel(NOTIFICATION_ID);
                    }
                } catch (Throwable ignored) {}
                stopSelf();
            }
        });
    }

    /**
     * Resolves the foreground service type matching the manifest declaration for the given API level.
     * On API 34+, `specialUse` is mandatory and matches AndroidManifest.xml.
     * On API 21-33, untyped startForeground() is used because `specialUse` did not exist yet.
     */
    public static int resolveForegroundServiceType(int sdkInt) {
        if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        }
        return 0;
    }

    private void promoteToForeground(Notification notification) {
        try {
            int type = resolveForegroundServiceType(Build.VERSION.SDK_INT);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && type != 0) {
                startForeground(NOTIFICATION_ID, notification, type);
                return;
            }
            startForeground(NOTIFICATION_ID, notification);
        } catch (Throwable e) {
            Log.e(TAG, "startForeground error: " + e.getMessage(), e);
        }
    }

    // -- Network Recovery Callback (Event-driven, Zero Polling / Zero WakeLock) --

    private void registerNetworkMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                scheduleNetworkTransitionCheck();
            }

            @Override
            public void onLost(@NonNull Network network) {
                scheduleNetworkTransitionCheck();
            }

            @Override
            public void onLinkPropertiesChanged(@NonNull Network network, @NonNull LinkProperties linkProperties) {
                scheduleNetworkTransitionCheck();
            }

            @Override
            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities caps) {
                scheduleNetworkTransitionCheck();
            }
        };
        try {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .build();
            cm.registerNetworkCallback(req, networkCallback);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to register service NetworkCallback: " + t.getMessage());
        }
    }

    private void unregisterNetworkMonitor() {
        lockHandler.removeCallbacks(debouncedNetworkRefreshRunnable);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && networkCallback != null) {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                try {
                    cm.unregisterNetworkCallback(networkCallback);
                } catch (Throwable ignored) {}
            }
            networkCallback = null;
        }
    }

    private void scheduleNetworkTransitionCheck() {
        if (destroyed) return;
        lockHandler.removeCallbacks(debouncedNetworkRefreshRunnable);
        lockHandler.postDelayed(debouncedNetworkRefreshRunnable, 350L);
    }

    private void evaluateNetworkTransition() {
        if (destroyed) return;
        // Always refresh Wi-Fi lock state even if the IP signature stayed unchanged.
        if (controller != null && controller.isRunning()) {
            updatePlaybackWifiLock(!activePlaybackSessions.isEmpty());
        }
        // Always keep etc/resolv.conf synced to active Android LinkProperties DNS servers,
        // even when LAN IP stays null (cellular) or unchanged (DHCP/VPN DNS renewal).
        java.util.List<String> dnsList = NetworkUtils.getAndroidDnsServers(getApplicationContext());
        String dnsSig = android.text.TextUtils.join(",", dnsList);
        if (!Objects.equals(dnsSig, lastDnsSignature)) {
            lastDnsSignature = dnsSig;
            JellyfinBootstrapper.refreshResolvConf(getApplicationContext());
        }
        String lan = NetworkUtils.getRawLanIp();
        String tailscale = NetworkUtils.getRawTailscaleIp();
        String signature = (lan != null ? lan : "") + "|" + (tailscale != null ? tailscale : "");
        String previous = lastNetworkSignature;
        if (Objects.equals(signature, previous)) {
            return;
        }
        lastNetworkSignature = signature;
        boolean hadIp = previous != null && !previous.isEmpty() && !previous.equals("|");
        boolean hasIp = (lan != null && !lan.isEmpty()) || (tailscale != null && !tailscale.isEmpty());
        if (hadIp && !hasIp) {
            org.json.JSONObject lost = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("network_lost");
            com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(getApplicationContext(), lost);
        }
        if (!destroyed && controller != null && controller.isRunning()) {
            controller.onNetworkChanged(getApplicationContext(), lan != null ? lan : "offline");
            updateNotificationState();
            if (lan != null) {
                acquireDiscoveryMulticastLock(30_000L);
            }
        }
    }

    private boolean isWifiConnected() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private synchronized void updatePlaybackWifiLock(boolean hasActivePlayback) {
        boolean shouldHold = !destroyed && hasActivePlayback && isWifiConnected();
        if (shouldHold) {
            if (wifiLock == null) {
                try {
                    android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                    if (wm != null) {
                        int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                                ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                                : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                        wifiLock = wm.createWifiLock(mode, "Fishbowl:PlaybackWifiLock");
                        wifiLock.setReferenceCounted(false);
                    }
                } catch (Throwable ignored) {}
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                try { wifiLock.acquire(); } catch (Throwable ignored) {}
            }
        } else if (wifiLock != null && wifiLock.isHeld()) {
            try { wifiLock.release(); } catch (Throwable ignored) {}
        }
    }

    private synchronized void syncFfmpegLogObserver() {
        boolean shouldWatch = !destroyed
                && controller != null && controller.isRunning()
                && JellyfinEncodingConfig.isActiveEngineHw(getApplicationContext());
        if (!shouldWatch) {
            stopFfmpegLogObserver();
            return;
        }
        java.io.File logDir = new java.io.File(com.fishbowl.app.core.AppPaths.getJellyfinDataDir(), "log");
        if (!logDir.isDirectory() || !logDir.canRead()) return;
        String path = logDir.getAbsolutePath();
        if (ffmpegLogObserver != null && path.equals(ffmpegLogObserverPath)) return;
        stopFfmpegLogObserver();
        int mask = android.os.FileObserver.CLOSE_WRITE
                | android.os.FileObserver.MOVED_TO;
        @SuppressWarnings("deprecation")
        android.os.FileObserver observer = new android.os.FileObserver(path, mask) {
            @Override
            public void onEvent(int event, @Nullable String name) {
                if (name == null || !name.startsWith("FFmpeg.") || !name.endsWith(".log")) return;
                lockHandler.removeCallbacks(debouncedFfmpegLogScanRunnable);
                lockHandler.postDelayed(debouncedFfmpegLogScanRunnable, 400L);
            }
        };
        try {
            observer.startWatching();
            ffmpegLogObserver = observer;
            ffmpegLogObserverPath = path;
        } catch (Throwable t) {
            Log.w(TAG, "FFmpeg log FileObserver unavailable: " + t.getMessage());
        }
    }

    private synchronized void stopFfmpegLogObserver() {
        lockHandler.removeCallbacks(debouncedFfmpegLogScanRunnable);
        if (ffmpegLogObserver != null) {
            try { ffmpegLogObserver.stopWatching(); } catch (Throwable ignored) {}
            ffmpegLogObserver = null;
            ffmpegLogObserverPath = "";
        }
    }

    // -- WakeLock & MulticastLock Management -----------------------------------

    private final Runnable renewWakeLock = () -> {
        synchronized (this) {
            if (!destroyed && hasStarted && wakeLock != null) {
                // Non-reference-counted acquire resets Android's timeout without a release gap.
                wakeLock.acquire(24L * 60 * 60 * 1000);
                scheduleRenewal();
            }
        }
    };

    private void scheduleRenewal() {
        lockHandler.removeCallbacks(renewWakeLock);
        lockHandler.postDelayed(renewWakeLock, 23L * 60 * 60 * 1000);
    }

    private synchronized void acquireLocks() {
        if (destroyed) return;
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Fishbowl:ServerWakeLock");
                wakeLock.setReferenceCounted(false);
            }
        }
        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire(24 * 60 * 60 * 1000L); // 24 hours
            scheduleRenewal();
            Log.i(TAG, "CPU WakeLock acquired for Jellyfin background supervision");
        }
    }

    public synchronized void acquireDiscoveryMulticastLock(long durationMs) {
        if (multicastLock == null) {
            try {
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    multicastLock = wm.createMulticastLock("Fishbowl:SmartTvMulticastLock");
                    multicastLock.setReferenceCounted(false);
                }
            } catch (Exception e) {
                Log.w(TAG, "Could not initialize Wi-Fi MulticastLock: " + e.getMessage());
            }
        }
        if (multicastLock != null) {
            try {
                if (!multicastLock.isHeld()) {
                    multicastLock.acquire();
                    Log.i(TAG, "Wi-Fi MulticastLock acquired for " + (durationMs / 1000) + "s discovery window");
                }
                lockHandler.removeCallbacks(multicastReleaseRunnable);
                lockHandler.postDelayed(multicastReleaseRunnable, durationMs);
            } catch (Exception e) {
                Log.w(TAG, "Failed to acquire MulticastLock: " + e.getMessage());
            }
        }
    }

    private synchronized void releaseLocks() {
        lockHandler.removeCallbacks(renewWakeLock);
        lockHandler.removeCallbacks(multicastReleaseRunnable);
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            Log.i(TAG, "CPU WakeLock released");
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            try { wifiLock.release(); } catch (Throwable ignored) {}
        }
        if (multicastLock != null && multicastLock.isHeld()) {
            try {
                multicastLock.release();
                Log.i(TAG, "Wi-Fi MulticastLock released");
            } catch (Exception e) {
                Log.w(TAG, "Failed to release MulticastLock: " + e.getMessage());
            }
        }
    }

    // -- Notification helpers --------------------------------------------------

    private Notification buildLibraryScanNotification(com.fishbowl.app.jellyfin.PendingLibraryStore.LiveScanStatus status) {
        Intent storageIntent = new Intent(this, JellyfinStorageActivity.class);
        storageIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 20, storageIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, JellyfinServerService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        int pct = status.getPercent();
        boolean indeterminate = pct <= 0;
        String title = status.isSyncingLibs() ? "Syncing Jellyfin Libraries" : "Scanning Jellyfin Library";
        String body = status.getMessage().isEmpty() ? "Updating media library..." : status.getMessage();
        String sub = indeterminate ? (status.isSyncingLibs() ? "Syncing" : "Scanning") : (pct + "%");

        Notification publicVersion = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(R.drawable.ic_notification_jellyfin)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .build();

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(body)
                .setSubText(sub)
                .setSmallIcon(R.drawable.ic_notification_jellyfin)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setColor(0xFFFACC15)
                .setProgress(100, Math.max(0, Math.min(100, pct)), indeterminate)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setPublicVersion(publicVersion)
                .addAction(R.drawable.ic_stop, "Stop", stopPi)
                .build();
    }

    private Notification buildNotification(String title, String text, boolean isRunning) {
        return buildNotification(title, text, null, isRunning ? "Online" : "Starting", R.drawable.ic_notification_jellyfin, isRunning, isRunning, false, false);
    }

    private Notification buildNotification(String title, String shortText, String expandedText, boolean isRunning) {
        return buildNotification(title, shortText, expandedText, isRunning ? "Online" : "Starting", R.drawable.ic_notification_jellyfin, isRunning, isRunning, false, false);
    }

    private Notification buildNotification(String title, String shortText, String expandedText, boolean isRunning, boolean isInitializing, boolean isFailed) {
        String subText = isFailed ? "Error" : (isInitializing ? "Installing" : (isRunning ? "Online" : "Starting"));
        return buildNotification(title, shortText, expandedText, subText, R.drawable.ic_notification_jellyfin, isRunning, isRunning, isInitializing, isFailed);
    }

    private Notification buildNotification(String title, String shortText, String expandedText, String subText, int iconRes, boolean isJfRunning, boolean isAnyRunning, boolean isInitializing, boolean isFailed) {
        Intent openIntent = new Intent(this, FishbowlActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, JellyfinServerService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(shortText)
                .setSmallIcon(iconRes != 0 ? iconRes : R.drawable.ic_notification_jellyfin)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT);

        if (subText != null && !subText.isEmpty()) {
            builder.setSubText(subText);
        }

        if (isAnyRunning) {
            builder.setColor(Color.WHITE);
            if (serviceStartTimeMs > 0) {
                builder.setWhen(serviceStartTimeMs);
                builder.setUsesChronometer(true);
            }
        } else if (isInitializing) {
            builder.setColor(0xFFF59E0B); // Amber while installing
            int pct = controller != null ? controller.getBootstrapProgressPercent() : 0;
            builder.setProgress(100, Math.max(5, pct), false);
        } else if (isFailed) {
            builder.setColor(0xFFEF4444); // Crimson for error
        } else {
            builder.setColor(0xFFF59E0B); // Amber for starting
        }

        // Explicit public version so strict OEM lock screens display title & status
        Notification publicVersion = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(shortText)
                .setSmallIcon(iconRes != 0 ? iconRes : R.drawable.ic_notification_jellyfin)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
        builder.setPublicVersion(publicVersion);

        if (expandedText != null && !expandedText.isEmpty()) {
            builder.setStyle(new NotificationCompat.BigTextStyle()
                    .setBigContentTitle(title)
                    .bigText(expandedText));
        }

        if (isJfRunning) {
            Intent webIntent = new Intent(this, JellyfinWebActivity.class);
            webIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent webPi = PendingIntent.getActivity(
                    this, 2, webIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(R.drawable.ic_open_in_browser, "Open", webPi);
            builder.addAction(R.drawable.ic_stop, "Stop", stopPi);
        } else if (isFailed) {
            Intent retryIntent = new Intent(this, JellyfinServerService.class);
            retryIntent.setAction(ACTION_START);
            PendingIntent retryPi = PendingIntent.getService(
                    this, 3, retryIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(R.drawable.ic_restart, "Retry", retryPi);
            builder.addAction(R.drawable.ic_fishbowl_logo, "Dashboard", openPi);
        } else {
            builder.addAction(R.drawable.ic_stop, "Stop", stopPi);
        }

        return builder.build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                try {
                    nm.deleteNotificationChannel("jellyfin_server");
                } catch (Throwable ignored) {}
                try {
                    // Replace old channel whose lockscreen visibility was cached as VISIBILITY_NO_OVERRIDE (-1000)
                    nm.deleteNotificationChannel(LEGACY_CHANNEL_ID);
                } catch (Throwable ignored) {}
                try {
                    // Remove legacy second playback notification channel (merged into NOTIFICATION_ID 1001)
                    nm.deleteNotificationChannel(LEGACY_PLAYBACK_CHANNEL_ID);
                } catch (Throwable ignored) {}
                try {
                    nm.cancel(LEGACY_PLAYBACK_NOTIF_ID);
                } catch (Throwable ignored) {}
            }
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Jellyfin Media Server",
                    NotificationManager.IMPORTANCE_DEFAULT
            );
            channel.setDescription("Jellyfin media server and active client playback status");
            channel.setShowBadge(false);
            channel.enableVibration(false);
            channel.enableLights(false);
            channel.setSound(null, null);
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private void startPlaybackMonitoring() {
        if (playbackMonitorActive) return;
        playbackMonitorActive = true;
        lockHandler.removeCallbacks(playbackPollRunnable);
        lockHandler.postDelayed(playbackPollRunnable, 2000L);
    }

    private void stopPlaybackMonitoring() {
        playbackMonitorActive = false;
        if (controller != null) controller.recordTranscodes(0);
        lastSessionMetrics = null;
        activePlaybackSessions = java.util.Collections.emptyList();
        activePlaybackSessionCount = 0;
        updatePlaybackWifiLock(false);
        stopFfmpegLogObserver();
        notifAnchorKey = "";
        cachedNotifPosterId = null;
        cachedNotifPosterTag = null;
        cachedNotifPortraitBmp = null;
        cachedNotifSquareBmp = null;
        lockHandler.removeCallbacks(playbackPollRunnable);
        lockHandler.removeCallbacks(notificationTickRunnable);
        cancelLegacyPlaybackNotification();
    }

    private boolean isScreenInteractive() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void cancelLegacyPlaybackNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(LEGACY_PLAYBACK_NOTIF_ID);
        } catch (Throwable ignored) {}
    }

    private boolean canPostNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void pollAndUpdatePlaybackNotification() {
        SessionMetrics previous = lastSessionMetrics;
        boolean hasActive = previous != null && previous.total > 0
                && android.os.SystemClock.elapsedRealtime() - previous.observedAt < 45_000L;
        boolean hot = false;
        try {
            cancelLegacyPlaybackNotification();
            if (controller == null || !controller.isRunning()) {
                activePlaybackSessions = java.util.Collections.emptyList();
                return;
            }
            // Observe pressure even if the Sessions request subsequently fails.
            boolean lowMemory = false;
            int thermal = -1;
            com.fishbowl.app.diagnostics.DiagnosticsOptimizer.RamHealthInfo ram = null;
            long[] swap = new long[]{-1L, -1L};
            double psiSomeAvg10 = -1.0;
            try {
                if (resourceMonitor == null) {
                    resourceMonitor = new com.fishbowl.app.diagnostics.ResourceMonitor(getApplicationContext());
                    try {
                        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
                        if (am != null) cachedIsLowRamDevice = am.isLowRamDevice();
                    } catch (RuntimeException ignored) {}
                }
                thermal = resourceMonitor.getThermalStatus();
                ram = com.fishbowl.app.diagnostics.DiagnosticsOptimizer.getRamHealth(this);
                swap = HostMaintenance.readSwapInfoKiB();
                boolean isLowRamDev = cachedIsLowRamDevice;
                lowMemory = ram.isLowMemory();
                hot = thermal >= 2;
                psiSomeAvg10 = HostMaintenance.readMemoryPsiSomeAvg10();
                String reason = HostMaintenance.observeResources(thermal, ram.getTotalBytes(),
                        ram.getAvailBytes(), lowMemory, swap[0], swap[1], isLowRamDev,
                        psiSomeAvg10, android.os.SystemClock.elapsedRealtime());
                int activeTranscodes = (controller != null && controller.getTranscodeStatus() != null)
                        ? controller.getTranscodeStatus().activeSessionCount : 0;
                if (activeTranscodes > 0 && JellyfinEncodingConfig.isActiveEngineHw(getApplicationContext())) {
                    com.fishbowl.app.diagnostics.TranscodeLogTracker.scanIfDue(getApplicationContext(), false);
                }
                if (JellyfinEncodingConfig.isPendingSoftwareRestart(getApplicationContext())) {
                    JellyfinEncodingConfig.retryPendingSoftwareFallbackIfNeeded(
                            getApplicationContext(), activePlaybackSessionCount, activeTranscodes, System.currentTimeMillis());
                }
                long pollWallNow = System.currentTimeMillis();
                JellyfinEncodingConfig.restoreHardwareAfterCooldownIfDue(
                        getApplicationContext(), activeTranscodes, pollWallNow);
                JellyfinEncodingConfig.evaluateAutoShift(getApplicationContext(), activeTranscodes,
                        thermal, ram.getTotalBytes(), ram.getAvailBytes(), lowMemory, pollWallNow);
                boolean suppressed = HostMaintenance.underPressure();
                if (suppressed != optionalWorkSuppressed) {
                    optionalWorkSuppressed = suppressed;
                    if (suppressed) {
                        com.fishbowl.app.ui.HomeImageCache.clearMemory();
                        // Preserve the single active movie poster (~194 KB) while playback is active
                        // so the Now Playing notification never flashes back to the generic logo.
                        if (activePlaybackSessions.isEmpty()) {
                            cachedNotifPosterId = null;
                            cachedNotifPosterTag = null;
                            cachedNotifPortraitBmp = null;
                            cachedNotifSquareBmp = null;
                        }
                    }
                    org.json.JSONObject policy = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("host_optional_work");
                    com.fishbowl.app.diagnostics.DiagnosticHistory.put(policy, "suppressed", suppressed);
                    com.fishbowl.app.diagnostics.DiagnosticHistory.put(policy, "reason",
                            reason != null ? reason : suppressed ? "cooldown" : "recovered");
                    com.fishbowl.app.diagnostics.DiagnosticHistory.put(policy, "thermalStatus", thermal);
                    com.fishbowl.app.diagnostics.DiagnosticHistory.put(policy, "pressureLevel", HostMaintenance.currentPressureLevel().id);
                    com.fishbowl.app.diagnostics.DiagnosticHistory.put(policy, "ramAvailableBytes", ram.getAvailBytes());
                    if (swap[1] >= 0L) com.fishbowl.app.diagnostics.DiagnosticHistory.put(policy, "swapFreeKiB", swap[1]);
                    com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(getApplicationContext(), policy);
                }
            } catch (RuntimeException e) {
                Log.d(TAG, "Optional resource observation unavailable");
            }
            com.fishbowl.app.jellyfin.JellyfinApiClient.ApiResult<java.util.List<com.fishbowl.app.jellyfin.JellyfinApiClient.SessionInfo>> res =
                    com.fishbowl.app.jellyfin.JellyfinApiClient.getSessions(getApplicationContext());
            if (!res.getSuccess() || res.getData() == null) {
                return;
            }
            java.util.List<com.fishbowl.app.devices.PlaybackSession> active = new java.util.ArrayList<>();
            java.util.List<com.fishbowl.app.jellyfin.PlaybackProgressSync.CrashPlaybackSnapshot> crashSnapshots =
                    new java.util.ArrayList<>();
            long snapNowMs = System.currentTimeMillis();
            for (com.fishbowl.app.jellyfin.JellyfinApiClient.SessionInfo s :
                    com.fishbowl.app.devices.DeviceCapabilityAnalyzer.deduplicateSessions(res.getData())) {
                if (s.getNowPlaying() != null) {
                    com.fishbowl.app.devices.PlaybackSession pb = com.fishbowl.app.devices.PlaybackSession.fromSession(s);
                    active.add(pb);
                    String uid = s.getUserId();
                    String iid = s.getNowPlaying().getItemId();
                    Long dur = s.getNowPlaying().getRunTimeTicks();
                    long pos = pb.getPositionTicks();
                    if (uid != null && !uid.isEmpty() && iid != null && !iid.isEmpty() && pos > 0L) {
                        crashSnapshots.add(new com.fishbowl.app.jellyfin.PlaybackProgressSync.CrashPlaybackSnapshot(
                                iid, uid, pos, dur != null ? dur : 0L, snapNowMs
                        ));
                    }
                }
            }
            if (destroyed || !playbackMonitorActive || !controller.isRunning()) return;
            hasActive = !active.isEmpty();
            activePlaybackSessionCount = active.size();
            boolean changedFromEmpty = activePlaybackSessions.isEmpty() != active.isEmpty();
            activePlaybackSessions = active;
            updatePlaybackWifiLock(hasActive);
            syncFfmpegLogObserver();
            long pollNowElapsed = android.os.SystemClock.elapsedRealtime();
            if (hasActive) {
                idleSinceElapsedMs = 0L;
                idleCachesTrimmed = false;
            } else {
                if (idleSinceElapsedMs == 0L) idleSinceElapsedMs = pollNowElapsed;
                long idleMs = Math.max(0L, pollNowElapsed - idleSinceElapsedMs);
                long trimAfterMs = isScreenInteractive() ? 5L * 60_000L : 2L * 60_000L;
                if (!idleCachesTrimmed && idleMs >= trimAfterMs) {
                    idleCachesTrimmed = true;
                    com.fishbowl.app.ui.HomeImageCache.clearMemory();
                    com.fishbowl.app.diagnostics.DiagnosticHistory.trimMemoryCaches();
                    cachedNotifPortraitBmp = null;
                    cachedNotifSquareBmp = null;
                    cachedNotifPosterId = null;
                    cachedNotifPosterTag = null;
                }
            }
            int transcodes = 0, directPlay = 0, directStream = 0;
            java.util.Set<String> liveTranscodeIds = new java.util.HashSet<>();
            for (PlaybackSession session : active) {
                if (session.getOverallMode() == PlaybackSession.PlaybackMode.TRANSCODING) {
                    transcodes++;
                    liveTranscodeIds.add(session.getSessionId());
                } else if (session.getOverallMode() == PlaybackSession.PlaybackMode.DIRECT_PLAY) {
                    directPlay++;
                } else if (session.getOverallMode() == PlaybackSession.PlaybackMode.DIRECT_STREAM) {
                    directStream++;
                }
            }
            reconcileAdmissionAndAdaptiveThrottling(
                    active, liveTranscodeIds, transcodes, hot, lowMemory,
                    ram, swap, psiSomeAvg10, thermal, cachedIsLowRamDevice);
            lastSessionMetrics = new SessionMetrics(active.size(), transcodes, directPlay, directStream);
            controller.recordTranscodes(transcodes);
            // Only runs after HTTP 200 /Sessions succeeded; on kill/network error the saved snapshot survives.
            com.fishbowl.app.jellyfin.PlaybackProgressSync.recordActivePlaybackSnapshots(
                    getApplicationContext(), crashSnapshots
            );
            try {
                playbackReportTracker.update(getApplicationContext(), controller, active, isScreenInteractive());
            } catch (RuntimeException e) {
                Log.w(TAG, "Playback report update failed", e);
            }
            try {
                checkMaintenance(hasActive, hot, lowMemory);
            } catch (RuntimeException e) {
                Log.w(TAG, "Skipping optional maintenance", e);
            }
            if (!canPostNotifications()) {
                lockHandler.removeCallbacks(notificationTickRunnable);
                notifAnchorKey = "";
                return;
            }
            if (active.isEmpty()) {
                cachedNotifPosterId = null;
                cachedNotifPosterTag = null;
                cachedNotifPortraitBmp = null;
                cachedNotifSquareBmp = null;
                lockHandler.removeCallbacks(notificationTickRunnable);
                notifAnchorKey = "";
                if (changedFromEmpty) {
                    updateNotificationState();
                }
            } else {
                Long overrideTicks = null;
                if (active.size() == 1) {
                    com.fishbowl.app.devices.PlaybackSession pb = active.get(0);
                    long nowMs = android.os.SystemClock.elapsedRealtime();
                    String key = pb.getSessionId() + ":" + pb.getMediaTitle();
                    if (key.equals(notifAnchorKey) && !pb.isPaused()) {
                        long prevElapsedMs = Math.max(0L, nowMs - notifAnchorElapsedMs);
                        long predicted = notifAnchorTicks + (prevElapsedMs
                                * (com.fishbowl.app.ui.HomeJellyfinFormatter.TICKS_PER_SECOND / 1000L));
                        if (Math.abs(pb.getPositionTicks() - predicted) > 3L * com.fishbowl.app.ui.HomeJellyfinFormatter.TICKS_PER_SECOND) {
                            notifAnchorTicks = pb.getPositionTicks();
                            notifAnchorElapsedMs = nowMs;
                        } else if (prevElapsedMs >= 15_000L) {
                            notifAnchorTicks = Math.max(pb.getPositionTicks(), predicted);
                            notifAnchorElapsedMs = nowMs;
                        }
                        long cappedElapsedMs = Math.max(0L, Math.min(60_000L, nowMs - notifAnchorElapsedMs));
                        overrideTicks = notifAnchorTicks + (cappedElapsedMs
                                * (com.fishbowl.app.ui.HomeJellyfinFormatter.TICKS_PER_SECOND / 1000L));
                    } else {
                        notifAnchorKey = key;
                        notifAnchorTicks = pb.getPositionTicks();
                        notifAnchorElapsedMs = nowMs;
                        overrideTicks = pb.getPositionTicks();
                    }
                    lockHandler.removeCallbacks(notificationTickRunnable);
                    if (!pb.isPaused() && isScreenInteractive() && !HostMaintenance.underPressure()) {
                        lockHandler.postDelayed(notificationTickRunnable, 1000L);
                    }
                } else {
                    lockHandler.removeCallbacks(notificationTickRunnable);
                    notifAnchorKey = "";
                }
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.notify(NOTIFICATION_ID, buildUnifiedPlaybackNotification(active, overrideTicks));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Playback notification poll failed: " + t.getMessage());
        } finally {
            if (playbackMonitorActive && controller != null && controller.isRunning()) {
                boolean screenOn = isScreenInteractive();
                long idleMs = (!hasActive && idleSinceElapsedMs > 0L)
                        ? Math.max(0L, android.os.SystemClock.elapsedRealtime() - idleSinceElapsedMs) : 0L;
                long delay = com.fishbowl.app.core.ServerResources.pollDelayMs(
                        hasActive, hot, screenOn, idleMs);
                lockHandler.removeCallbacks(playbackPollRunnable);
                lockHandler.postDelayed(playbackPollRunnable, delay);
            }
        }
    }

    private void reconcileAdmissionAndAdaptiveThrottling(
            java.util.List<PlaybackSession> active,
            java.util.Set<String> liveTranscodeIds,
            int activeTranscodes,
            boolean hot,
            boolean lowMemory,
            com.fishbowl.app.diagnostics.DiagnosticsOptimizer.RamHealthInfo ram,
            long[] swap,
            double psi,
            int thermal,
            boolean isLowRamDev
    ) {
        try {
            long nowMs = System.currentTimeMillis();
            long nowElapsed = android.os.SystemClock.elapsedRealtime();
            java.util.Iterator<java.util.Map.Entry<String, String>> it = admittedTranscodeSignatures.entrySet().iterator();
            while (it.hasNext()) {
                String oldId = it.next().getKey();
                if (!liveTranscodeIds.contains(oldId)) {
                    admissionController.release(oldId);
                    it.remove();
                }
            }
            if (ram == null) {
                ram = com.fishbowl.app.diagnostics.DiagnosticsOptimizer.getRamHealth(this);
                swap = HostMaintenance.readSwapInfoKiB();
                psi = HostMaintenance.readMemoryPsiSomeAvg10();
                thermal = resourceMonitor != null ? resourceMonitor.getThermalStatus() : -1;
            }

            com.fishbowl.app.core.DeviceCapabilityModel.MemoryTier memTier =
                    com.fishbowl.app.core.DeviceCapabilityModel.classifyMemoryTier(ram.getTotalBytes());
            int maxHwInstances = (memTier == com.fishbowl.app.core.DeviceCapabilityModel.MemoryTier.TIER_2GB) ? 1
                    : (memTier == com.fishbowl.app.core.DeviceCapabilityModel.MemoryTier.TIER_8GB_PLUS ? 3 : 2);
            com.fishbowl.app.core.TranscodeAdmissionController.HostState hostState =
                    new com.fishbowl.app.core.TranscodeAdmissionController.HostState(
                            ram.getTotalBytes(), ram.getAvailBytes(), swap[0], swap[1],
                            lowMemory, isLowRamDev, thermal, psi, maxHwInstances);

            boolean hasHeavyHdrTonemap = false;
            for (PlaybackSession pb : active) {
                if (pb.getOverallMode() != PlaybackSession.PlaybackMode.TRANSCODING) continue;
                String sid = pb.getSessionId();
                int w = parseFirstDimension(pb.getSourceVideo().getResolution(), true);
                int h = parseFirstDimension(pb.getSourceVideo().getResolution(), false);
                double fps = parseLeadingDouble(pb.getSourceVideo().getFrameRate(), 24.0);
                int bitDepth = parseLeadingInt(pb.getSourceVideo().getBitDepth(), 8);
                String hdr = pb.getSourceVideo().getHdrFormat();
                boolean hdrTonemap = hdr != null && !hdr.isEmpty()
                        && !"SDR".equalsIgnoreCase(hdr)
                        && !"Unknown".equalsIgnoreCase(hdr)
                        && pb.getVideoMode() == PlaybackSession.StreamMode.TRANSCODING;
                if (hdrTonemap) hasHeavyHdrTonemap = true;
                boolean burnIn = pb.getSubtitle().getMode() == PlaybackSession.SubtitleMode.BURNED_IN;
                boolean hw = Boolean.TRUE.equals(pb.getHardwareAccel().getEnabled());
                String sig = w + "x" + h + ":" + hdrTonemap + ":" + burnIn + ":" + hw;
                if (sig.equals(admittedTranscodeSignatures.get(sid))) continue;
                // Re-score on workload escalation (e.g., SDR -> HDR tonemap or direct sub -> burn-in).
                if (admittedTranscodeSignatures.containsKey(sid)) {
                    admissionController.release(sid);
                }
                admittedTranscodeSignatures.put(sid, sig);
                com.fishbowl.app.core.TranscodeAdmissionController.StreamRequest req =
                        new com.fishbowl.app.core.TranscodeAdmissionController.StreamRequest(
                                sid, w, h, fps, bitDepth, hdrTonemap, burnIn, hw);
                com.fishbowl.app.core.TranscodeAdmissionController.AdmissionDecision dec =
                        admissionController.requestAdmission(req, hostState, nowMs);
                lastAdmissionSummary = dec.action.id + " (" + dec.pressure.id + ", cost=" + dec.estimatedCostScore
                        + ", active=" + dec.activeReservations + ")";
                globalAdmissionSummary = lastAdmissionSummary;
                org.json.JSONObject evt = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("transcode_admission");
                com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "action", dec.action.id);
                com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "pressure", dec.pressure.id);
                com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "costScore", dec.estimatedCostScore);
                com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "activeCount", dec.activeReservations);
                com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "reason", dec.reason);
                com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(getApplicationContext(), evt);
            }
            if (activeTranscodes == 0) {
                lastAdmissionSummary = "idle (" + HostMaintenance.currentPressureLevel().id + ")";
                globalAdmissionSummary = lastAdmissionSummary;
            }

            // Adaptive live throttling: enable under CONSTRAINED/CRITICAL pressure, >=2 concurrent
            // transcodes on <=4 GiB devices, or HDR/DV tonemap under MODERATE+ pressure on <=4 GiB.
            // Persist previous user throttling state so LMK kills/restarts cannot leave 60s stuck ON.
            com.fishbowl.app.core.HostResourcePolicy.PressureLevel pLevel = HostMaintenance.currentPressureLevel();
            boolean constrainedHost = ram.getTotalBytes() > 0L && ram.getTotalBytes() <= 4L * 1024L * 1024L * 1024L;
            boolean wantThrottle = (pLevel.ordinal() >= com.fishbowl.app.core.HostResourcePolicy.PressureLevel.CONSTRAINED.ordinal()
                    && activeTranscodes > 0)
                    || (constrainedHost && activeTranscodes >= 2)
                    || (constrainedHost && hasHeavyHdrTonemap
                    && pLevel.ordinal() >= com.fishbowl.app.core.HostResourcePolicy.PressureLevel.MODERATE.ordinal())
                    || (hot && lowMemory && activeTranscodes > 0);
            if (wantThrottle && !adaptiveThrottleApplied) {
                JellyfinEncodingConfig.EncodingOptions enc = JellyfinEncodingConfig.loadEncodingConfig(getApplicationContext());
                if (!enc.enableThrottling) {
                    com.fishbowl.app.jellyfin.JellyfinApiClient.ApiResult<Boolean> r =
                            com.fishbowl.app.jellyfin.JellyfinApiClient.applyLiveThrottlingMode(
                                    getApplicationContext(), true, 60);
                    if (r.getSuccess() && Boolean.TRUE.equals(r.getData())) {
                        adaptiveThrottlePrevEnabled = false;
                        adaptiveThrottlePrevDelay = enc.throttleDelaySeconds > 0 ? enc.throttleDelaySeconds : 180;
                        adaptiveThrottleApplied = true;
                        adaptiveThrottleSinceElapsedMs = nowElapsed;
                        getSharedPreferences(PREF_TRANSCODING, MODE_PRIVATE).edit()
                                .putBoolean(KEY_ADAPTIVE_THROTTLE_APPLIED, true)
                                .putBoolean(KEY_ADAPTIVE_THROTTLE_PREV_ENABLED, adaptiveThrottlePrevEnabled)
                                .putInt(KEY_ADAPTIVE_THROTTLE_PREV_DELAY, adaptiveThrottlePrevDelay)
                                .apply();
                        Log.i(TAG, "Enabled adaptive live transcode throttling (pressure=" + pLevel.id
                                + ", activeTranscodes=" + activeTranscodes + ", hdrTonemap=" + hasHeavyHdrTonemap + ")");
                    }
                }
            } else if (!wantThrottle && adaptiveThrottleApplied
                    && (nowElapsed - adaptiveThrottleSinceElapsedMs) >= com.fishbowl.app.core.HostResourcePolicy.PRESSURE_RECOVERY_HOLD_MS
                    && activeTranscodes <= 1) {
                com.fishbowl.app.jellyfin.JellyfinApiClient.ApiResult<Boolean> r =
                        com.fishbowl.app.jellyfin.JellyfinApiClient.applyLiveThrottlingMode(
                                getApplicationContext(), adaptiveThrottlePrevEnabled, adaptiveThrottlePrevDelay);
                if (r.getSuccess() && Boolean.TRUE.equals(r.getData())) {
                    adaptiveThrottleApplied = false;
                    adaptiveThrottleSinceElapsedMs = 0L;
                    getSharedPreferences(PREF_TRANSCODING, MODE_PRIVATE).edit()
                            .putBoolean(KEY_ADAPTIVE_THROTTLE_APPLIED, false)
                            .remove(KEY_ADAPTIVE_THROTTLE_PREV_ENABLED)
                            .remove(KEY_ADAPTIVE_THROTTLE_PREV_DELAY)
                            .apply();
                    Log.i(TAG, "Restored transcode throttling (enabled=" + adaptiveThrottlePrevEnabled
                            + ", delay=" + adaptiveThrottlePrevDelay + "s) after pressure recovery.");
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "Admission reconciliation skipped: " + t.getMessage());
        }
    }

    private static int parseFirstDimension(String res, boolean width) {
        if (res == null || res.isEmpty()) return 0;
        String[] parts = res.toLowerCase(java.util.Locale.US).split("x");
        if (parts.length < 2) return 0;
        return parseLeadingInt(width ? parts[0] : parts[1], 0);
    }

    private static int parseLeadingInt(String raw, int fallback) {
        if (raw == null || raw.isEmpty()) return fallback;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)").matcher(raw);
        if (!m.find()) return fallback;
        try { return Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) { return fallback; }
    }

    private static double parseLeadingDouble(String raw, double fallback) {
        if (raw == null || raw.isEmpty()) return fallback;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)?)").matcher(raw);
        if (!m.find()) return fallback;
        try { return Double.parseDouble(m.group(1)); } catch (NumberFormatException ignored) { return fallback; }
    }

    private Notification buildUnifiedPlaybackNotification(
            java.util.List<com.fishbowl.app.devices.PlaybackSession> sessions
    ) {
        Long overrideTicks = null;
        if (sessions.size() == 1) {
            com.fishbowl.app.devices.PlaybackSession pb = sessions.get(0);
            String key = pb.getSessionId() + ":" + pb.getMediaTitle();
            if (key.equals(notifAnchorKey) && !pb.isPaused()) {
                long nowMs = android.os.SystemClock.elapsedRealtime();
                overrideTicks = notifAnchorTicks + (Math.max(0L, Math.min(60_000L, nowMs - notifAnchorElapsedMs))
                        * (com.fishbowl.app.ui.HomeJellyfinFormatter.TICKS_PER_SECOND / 1000L));
            }
        }
        return buildUnifiedPlaybackNotification(sessions, overrideTicks);
    }

    private Notification buildUnifiedPlaybackNotification(
            java.util.List<com.fishbowl.app.devices.PlaybackSession> sessions,
            Long overridePositionTicks
    ) {
        Intent stopIntent = new Intent(this, JellyfinServerService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent webIntent = new Intent(this, JellyfinWebActivity.class);
        webIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent webPi = PendingIntent.getActivity(
                this, 2, webIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        if (sessions.size() == 1) {
            com.fishbowl.app.devices.PlaybackSession pb = sessions.get(0);
            Intent detailIntent = com.fishbowl.app.devices.DeviceDetailActivity.createIntent(this, pb.getSourceSession());
            detailIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(
                    this, 10, detailIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            int uiNightMask = getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            boolean isLightShade = (uiNightMask == android.content.res.Configuration.UI_MODE_NIGHT_NO);

            String modeLabel = pb.modeWithAccelLabel(pb.isPaused());
            boolean isHwVideoTranscode = pb.getVideoMode() == com.fishbowl.app.devices.PlaybackSession.StreamMode.TRANSCODING
                    && Boolean.TRUE.equals(pb.getHardwareAccel().getEnabled());
            int modeColor;
            if (isLightShade) {
                modeColor = (pb.isPaused() || (!isHwVideoTranscode && pb.getOverallMode() == com.fishbowl.app.devices.PlaybackSession.PlaybackMode.TRANSCODING))
                        ? 0xFFB45309
                        : (isHwVideoTranscode || pb.getOverallMode() == com.fishbowl.app.devices.PlaybackSession.PlaybackMode.DIRECT_STREAM
                        ? 0xFF0369A1
                        : 0xFF15803D);
            } else {
                modeColor = pb.isPaused()
                        ? com.fishbowl.app.devices.PlaybackSession.COLOR_TRANSCODING
                        : (isHwVideoTranscode ? com.fishbowl.app.devices.PlaybackSession.COLOR_DIRECT_STREAM : pb.getOverallMode().getColorHex());
            }
            Long totalTicks = pb.getDurationTicks();
            long rawPosTicks = overridePositionTicks != null ? overridePositionTicks : pb.getPositionTicks();
            long cappedPosTicks = (totalTicks != null && totalTicks > 0L)
                    ? Math.max(0L, Math.min(rawPosTicks, totalTicks))
                    : Math.max(0L, rawPosTicks);
            String livePosLabel = com.fishbowl.app.ui.HomeJellyfinFormatter.formatTicksHms(cappedPosTicks);
            String liveDurLabel = (totalTicks != null && totalTicks > 0L)
                    ? com.fishbowl.app.ui.HomeJellyfinFormatter.formatTicksHms(totalTicks)
                    : pb.getDurationLabel();
            int permille = com.fishbowl.app.ui.HomeJellyfinFormatter.formatProgressPermille(cappedPosTicks, totalTicks);
            int livePct = Math.max(0, Math.min(100, permille / 10));
            String liveRemLabel = (totalTicks != null && totalTicks > 0L)
                    ? com.fishbowl.app.ui.HomeJellyfinFormatter.formatTicksHms(Math.max(0L, totalTicks - cappedPosTicks))
                    : "Unknown";
            String remText = "Unknown".equals(liveRemLabel) ? "" : " · Rem " + liveRemLabel;
            String timeLine = livePosLabel + " / " + liveDurLabel + " · " + livePct + "%" + remText;
            String deviceLine = pb.getDeviceName() + " · " + pb.getClientName();
            CharSequence coloredSpecs = pb.coloredTechnicalSummary(isLightShade);
            CharSequence coloredConv = pb.conversionSummaryColored(isLightShade);
            String line1 = pb.getDeviceName() + " · " + (pb.isPaused() ? "Paused" : pb.getOverallMode().getLabel()) + remText;

            android.graphics.Bitmap portraitPoster = null;
            android.graphics.Bitmap squarePoster = null;
            String posterId = pb.getPosterItemId();
            String posterTag = pb.getPosterImageTag();
            if (posterId != null && !posterId.isEmpty()) {
                android.graphics.Bitmap cached = cachedNotifPortraitBmp;
                if (Objects.equals(posterId, cachedNotifPosterId)
                        && Objects.equals(posterTag, cachedNotifPosterTag)
                        && cached != null && !cached.isRecycled()) {
                    portraitPoster = cached;
                    squarePoster = cachedNotifSquareBmp;
                } else if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                    android.graphics.Bitmap rawPortrait = com.fishbowl.app.ui.HomeImageCache.loadOrFetchPosterPortraitSync(
                            getApplicationContext(), posterId, posterTag, 180, 270);
                    if (rawPortrait == null && posterTag != null && !posterTag.isEmpty()) {
                        rawPortrait = com.fishbowl.app.ui.HomeImageCache.loadOrFetchPosterPortraitSync(
                                getApplicationContext(), posterId, null, 180, 270);
                    }
                    portraitPoster = roundBitmapCorners(rawPortrait, 16f);
                    android.graphics.Bitmap rawSquare = com.fishbowl.app.ui.HomeImageCache.loadOrFetchPosterSync(
                            getApplicationContext(), posterId, posterTag, 192);
                    if (rawSquare == null && posterTag != null && !posterTag.isEmpty()) {
                        rawSquare = com.fishbowl.app.ui.HomeImageCache.loadOrFetchPosterSync(
                                getApplicationContext(), posterId, null, 192);
                    }
                    squarePoster = rawSquare;
                    if (portraitPoster != null) {
                        cachedNotifPosterId = posterId;
                        cachedNotifPosterTag = posterTag;
                        cachedNotifPortraitBmp = portraitPoster;
                        cachedNotifSquareBmp = squarePoster;
                    }
                }
            }

            int activeBarId = (pb.isPaused() || pb.getOverallMode() == com.fishbowl.app.devices.PlaybackSession.PlaybackMode.TRANSCODING)
                    ? R.id.np_progress_yellow
                    : (pb.getOverallMode() == com.fishbowl.app.devices.PlaybackSession.PlaybackMode.DIRECT_STREAM
                    ? R.id.np_progress_blue
                    : R.id.np_progress_green);

            android.widget.RemoteViews compactRv = new android.widget.RemoteViews(getPackageName(), R.layout.notification_now_playing);
            compactRv.setTextViewText(R.id.np_title, pb.getMediaTitle());
            compactRv.setTextViewText(R.id.np_mode, modeLabel);
            compactRv.setTextColor(R.id.np_mode, modeColor);
            compactRv.setTextViewText(R.id.np_specs, coloredConv != null ? coloredConv : coloredSpecs);
            compactRv.setTextViewText(R.id.np_time, livePosLabel + " / " + liveDurLabel + remText);
            compactRv.setViewVisibility(R.id.np_progress_green, android.view.View.GONE);
            compactRv.setViewVisibility(R.id.np_progress_blue, android.view.View.GONE);
            compactRv.setViewVisibility(R.id.np_progress_yellow, android.view.View.GONE);
            if (pb.getDurationTicks() != null && pb.getDurationTicks() > 0L) {
                compactRv.setViewVisibility(activeBarId, android.view.View.VISIBLE);
                compactRv.setProgressBar(activeBarId, 1000, permille, false);
            }
            if (portraitPoster != null && !portraitPoster.isRecycled()) {
                compactRv.setImageViewBitmap(R.id.np_poster, portraitPoster);
                compactRv.setViewVisibility(R.id.np_poster, android.view.View.VISIBLE);
            } else {
                compactRv.setImageViewResource(R.id.np_poster, R.drawable.ic_notification_jellyfin);
            }

            android.widget.RemoteViews bigRv = new android.widget.RemoteViews(getPackageName(), R.layout.notification_now_playing_big);
            bigRv.setTextViewText(R.id.np_title, pb.getMediaTitle());
            bigRv.setTextViewText(R.id.np_mode, modeLabel);
            bigRv.setTextColor(R.id.np_mode, modeColor);
            bigRv.setTextViewText(R.id.np_device, deviceLine);
            bigRv.setTextViewText(R.id.np_specs, coloredSpecs);
            if (coloredConv != null) {
                bigRv.setTextViewText(R.id.np_conversion, coloredConv);
                bigRv.setViewVisibility(R.id.np_conversion, android.view.View.VISIBLE);
            } else {
                bigRv.setViewVisibility(R.id.np_conversion, android.view.View.GONE);
            }
            bigRv.setTextViewText(R.id.np_time, timeLine);
            bigRv.setViewVisibility(R.id.np_progress_green, android.view.View.GONE);
            bigRv.setViewVisibility(R.id.np_progress_blue, android.view.View.GONE);
            bigRv.setViewVisibility(R.id.np_progress_yellow, android.view.View.GONE);
            if (pb.getDurationTicks() != null && pb.getDurationTicks() > 0L) {
                bigRv.setViewVisibility(activeBarId, android.view.View.VISIBLE);
                bigRv.setProgressBar(activeBarId, 1000, permille, false);
            }
            if (portraitPoster != null && !portraitPoster.isRecycled()) {
                bigRv.setImageViewBitmap(R.id.np_poster, portraitPoster);
                bigRv.setViewVisibility(R.id.np_poster, android.view.View.VISIBLE);
            } else {
                bigRv.setImageViewResource(R.id.np_poster, R.drawable.ic_notification_jellyfin);
            }

            NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle(pb.getMediaTitle())
                    .setContentText(line1)
                    .setSmallIcon(R.drawable.ic_notification_jellyfin)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setSilent(true)
                    .setColor(modeColor)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setStyle(new NotificationCompat.DecoratedCustomViewStyle())
                    .setCustomContentView(compactRv)
                    .setCustomBigContentView(bigRv)
                    .addAction(R.drawable.ic_open_in_browser, "Open", webPi)
                    .addAction(R.drawable.ic_stop, "Stop", stopPi);

            NotificationCompat.Builder pubBuilder = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle(pb.getMediaTitle())
                    .setContentText(line1)
                    .setSmallIcon(R.drawable.ic_notification_jellyfin)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setCategory(NotificationCompat.CATEGORY_SERVICE);
            if (squarePoster != null && !squarePoster.isRecycled()) {
                pubBuilder.setLargeIcon(squarePoster);
            }
            b.setPublicVersion(pubBuilder.build());
            return b.build();
        } else {
            Intent openIntent = new Intent(this, FishbowlActivity.class);
            openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(
                    this, 11, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            NotificationCompat.InboxStyle inbox = new NotificationCompat.InboxStyle()
                    .setBigContentTitle(sessions.size() + " playing");
            for (int i = 0; i < Math.min(sessions.size(), 5); i++) {
                com.fishbowl.app.devices.PlaybackSession pb = sessions.get(i);
                String modeLabel = pb.isPaused() ? "Paused" : pb.getOverallMode().getLabel();
                String rem = "Unknown".equals(pb.getRemainingLabel()) ? "" : " · -" + pb.getRemainingLabel();
                inbox.addLine(pb.getMediaTitle() + " · " + pb.getDeviceName() + " · " + modeLabel + rem);
            }

            Notification publicVersion = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle(sessions.size() + " streams playing")
                    .setContentText("Connected clients streaming media")
                    .setSmallIcon(R.drawable.ic_notification_jellyfin)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .build();

            return new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle(sessions.size() + " streams playing")
                    .setContentText("Connected clients streaming media")
                    .setSubText("Now Playing")
                    .setSmallIcon(R.drawable.ic_notification_jellyfin)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setSilent(true)
                    .setColor(Color.WHITE)
                    .setStyle(inbox)
                    .setPublicVersion(publicVersion)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .addAction(R.drawable.ic_open_in_browser, "Open", webPi)
                    .addAction(R.drawable.ic_stop, "Stop", stopPi)
                    .build();
        }
    }

    private android.graphics.Bitmap roundBitmapCorners(android.graphics.Bitmap src, float radiusPx) {
        if (src == null || src.isRecycled()) return null;
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(out);
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            android.graphics.RectF rect = new android.graphics.RectF(0f, 0f, w, h);
            canvas.drawRoundRect(rect, radiusPx, radiusPx, paint);
            paint.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN));
            canvas.drawBitmap(src, 0f, 0f, paint);
            return out;
        } catch (Throwable ignored) {
            return src;
        }
    }

    private String getLanAddress() {
        return NetworkUtils.getLanAddress();
    }
}
