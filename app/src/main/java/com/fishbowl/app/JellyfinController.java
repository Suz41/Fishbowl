package com.fishbowl.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.StatFs;
import android.util.Log;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.core.NativeRuntimeEnvironment;
import com.fishbowl.app.core.NativeRuntimeCandidate;
import com.fishbowl.app.core.StartupProfiler;
import com.fishbowl.app.diagnostics.DiagnosticHistory;
import org.json.JSONObject;
import com.fishbowl.app.install.InstallJournal;
import com.fishbowl.app.install.RemoteRuntimePackage;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Phase 9: Reliability & Production Hardening
 *
 * Single-process Jellyfin server controller.
 *
 *  - Duplicate-start protection: only one dotnet process ever
 *  - Full state machine: UNINITIALIZED→INITIALIZING→STARTING→RUNNING
 *                        →STOPPING→STOPPED / FAILED / CRASHED / CRASH_LOOP
 *  - Health check = sole RUNNING signal; polling stops once healthy
 *  - Crash vs. normal-stop differentiation
 *  - Crash recovery: max 3 auto-retries, then CRASH_LOOP
 *  - STOP kills process tree (Jellyfin + child FFmpeg)
 *  - Port-conflict pre-check
 *  - Persistent Jellyfin data separated from replaceable runtime via --datadir
 *  - No leaked executors on re-launch
 *  - Timestamped structured logging; clearDisplayedLogs only clears UI buffer
 *  - All ProcessBuilder, no shell invocation
 */
public class JellyfinController {

    private static final String TAG = "JellyfinController";
    private static final int MAX_LOG_CHARS      = 128 * 1024;
    private static final int MAX_AUTO_RESTARTS  = 3;
    private static final int HEALTH_INITIAL_DELAY_MS = 100;
    private static final int STOP_TIMEOUT_S          = 15;
    private static final int PORT_RELEASE_TIMEOUT_S = 10;
    private static final String STARTUP_CACHE_PREF   = "fishbowl_startup_cache";
    private static final String KEY_CLEAN_DB_SIG     = "clean_db_sig";
    private static final String BENCH_FILE_NAME      = ".last_startup_bench.txt";

    private static JellyfinController instance;

    // ── State machine ──────────────────────────────────────────────────────────
    public enum State {
        UNINITIALIZED,
        INITIALIZING,
        STARTING,
        RUNNING,
        STOPPING,
        STOPPED,
        FAILED,
        CRASHED,
        CRASH_LOOP
    }

    public enum StartupStage {
        NONE,
        STARTING_RUNTIME,
        LAUNCHING_SERVER,
        WAITING_FOR_SERVER,
        CHECKING_READINESS,
        READY,
        FAILED
    }

    public interface Listener {
        void onServerChanged(State state);
        default void onBootstrapProgress(String message, int percent) {}
    }
    public interface LogListener { void onLogAppended(); }

    // ── Singleton ──────────────────────────────────────────────────────────────
    public static synchronized JellyfinController getInstance() {
        if (instance == null) instance = new JellyfinController();
        return instance;
    }

    // ── Fields ─────────────────────────────────────────────────────────────────
    /** Single-threaded command executor — serializes start/stop/restart. */
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    /** Per-launch workers for output reader + exit monitor. */
    private ExecutorService processWorkers;

    /** Schedules delayed crash-recovery retries without blocking the command executor. */
    private final ScheduledExecutorService recoveryScheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "JellyfinRecoveryScheduler");
                t.setDaemon(true);
                return t;
            });
    private final AtomicInteger launchGeneration = new AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicBoolean runtimeReplacementInProgress = new java.util.concurrent.atomic.AtomicBoolean(false);
    private ScheduledFuture<?> pendingRecoveryFuture;
    private ScheduledFuture<?> sustainedUptimeResetFuture;
    private volatile long runningSinceElapsedMs = 0L;
    private volatile long recoveryBaseDelayMs = 3000L;

    /** Health-check scheduler. */
    private ScheduledExecutorService healthCheckExecutor;
    private ScheduledFuture<?> healthCheckFuture;

    private final CopyOnWriteArraySet<Listener> listeners = new CopyOnWriteArraySet<>();
    private final CopyOnWriteArraySet<LogListener> logListeners = new CopyOnWriteArraySet<>();
    private final com.fishbowl.app.core.BoundedLogBuffer liveLines =
            new com.fishbowl.app.core.BoundedLogBuffer(1000, MAX_LOG_CHARS, 8192);
    private static final int MAX_PRESERVED_ERRORS = 500;
    private final com.fishbowl.app.core.BoundedLogBuffer preservedErrorLogs =
            new com.fishbowl.app.core.BoundedLogBuffer(MAX_PRESERVED_ERRORS, MAX_LOG_CHARS, 8192);
    private final SimpleDateFormat sdf =
            new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private State currentState = State.UNINITIALIZED;
    private StartupStage currentStage = StartupStage.NONE;
    private Process jellyfinProcess;
    private int diagnosticProcessId = -1;
    public synchronized int getDiagnosticProcessId() {
        if (jellyfinProcess == null) return -1;
        boolean alive;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            alive = com.fishbowl.app.core.AndroidCompat.isAlive(jellyfinProcess);
        } else {
            try {
                jellyfinProcess.exitValue();
                alive = false;
            } catch (IllegalThreadStateException e) {
                alive = true;
            }
        }
        return alive ? diagnosticProcessId : -1;
    }
    private boolean stopRequested;
    private Integer lastExitCode;
    private String  lastError;
    private String  bootstrapProgressMessage = "";
    private int     bootstrapProgressPercent = 0;
    private final AtomicInteger autoRestartCount = new AtomicInteger(0);
    private final AtomicInteger healthPollAttempt = new AtomicInteger(0);
    private long serverStartTimeMs = 0;
    private long startupStartTimeMs = 0;
    private long listeningStartTimeMs = 0;
    private long stopStartTimeMs = 0;
    private long lastSuccessfulHealthCheckMs = 0;
    private final StartupProfiler startupProfiler = new StartupProfiler();
    private volatile StartupProfiler.Trace activeTrace = null;
    private volatile long lastServiceReadyNano = 0L;
    private volatile String benchFastPathSkipReason = "";
    private volatile long benchFirstHttpMs = -1L;
    private volatile long startupRequestNano = 0L;
    private volatile long processLaunchedNano = 0L;
    private volatile long portFirstSeenNano = 0L;
    private volatile long benchQueueWaitMs = 0L;
    private volatile long benchRuntimeValidateMs = 0L;
    private volatile long benchDbVerifyMs = 0L;
    private volatile long benchApiKeyMs = 0L;
    private volatile long benchPlaybackSyncMs = 0L;
    private volatile long benchJournalSymlinkMs = 0L;
    private volatile long benchDirEnvMs = 0L;
    private volatile long benchProcessStartMs = 0L;
    private volatile long benchPrelaunchMs = 0L;
    private volatile boolean benchFastPathUsed = false;
    private int coreCompleteReportedGen = -1;
    private boolean internalRestartInGen = false;
    private volatile String lastStartupTimingSummary = "";
    private static final long MAX_STARTUP_DEADLINE_MS = 90_000L;
    private static final long HEALTH_RESPONSE_DEADLINE_MS = 45_000L;
    private volatile Context appContext;

    public String getLastStartupTimingSummary() {
        String s = lastStartupTimingSummary;
        if (s != null && !s.isEmpty()) return s;
        try {
            File f = new File(AppPaths.getFilesDir(), BENCH_FILE_NAME);
            if (f.isFile() && f.length() > 0L && f.length() <= 1024L) {
                byte[] buf = new byte[(int) f.length()];
                try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
                    int n = fis.read(buf);
                    if (n > 0) {
                        s = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8).trim();
                        lastStartupTimingSummary = s;
                        return s;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static long elapsedMsSince(long startNano) {
        if (startNano <= 0L) return 0L;
        return Math.max(0L, (System.nanoTime() - startNano) / 1_000_000L);
    }

    private static String computeCleanDbSignature() {
        try {
            File dataDir = new File(AppPaths.getHomeDir(), ".local/share/jellyfin/data");
            File db = new File(dataDir, "jellyfin.db");
            File wal = new File(dataDir, "jellyfin.db-wal");
            File shm = new File(dataDir, "jellyfin.db-shm");
            File rollbackJournal = new File(dataDir, "jellyfin.db-journal");
            if (!db.isFile() || db.length() <= 0L || wal.exists() || shm.exists() || rollbackJournal.exists()) {
                return null;
            }
            File prefix = AppPaths.getPrefixDir();
            File dotnet = new File(prefix, "lib/dotnet/dotnet");
            File jellyfin = new File(prefix, "lib/jellyfin/jellyfin.dll");
            if (!dotnet.isFile() || !jellyfin.isFile()) return null;
            return "v2:" + db.length() + ":" + db.lastModified()
                    + ":" + dotnet.length() + ":" + dotnet.lastModified()
                    + ":" + jellyfin.length() + ":" + jellyfin.lastModified();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean clearCleanDbSignature(Context ctx) {
        if (ctx == null) return false;
        try {
            SharedPreferences preferences = ctx.getSharedPreferences(STARTUP_CACHE_PREF, Context.MODE_PRIVATE);
            return preferences.edit().remove(KEY_CLEAN_DB_SIG).commit();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static void recordCleanDbSignature(Context ctx) {
        if (ctx == null) return;
        try {
            String sig = computeCleanDbSignature();
            SharedPreferences sp = ctx.getSharedPreferences(STARTUP_CACHE_PREF, Context.MODE_PRIVATE);
            if (sig != null) {
                sp.edit().putString(KEY_CLEAN_DB_SIG, sig).commit();
            } else {
                sp.edit().remove(KEY_CLEAN_DB_SIG).commit();
            }
        } catch (Throwable ignored) {}
    }

    public void markServiceReady() {
        long now = System.nanoTime();
        lastServiceReadyNano = now;
        StartupProfiler.Trace t = activeTrace;
        if (t != null && t.serviceReadyNano == 0L) {
            t.serviceReadyNano = now;
        }
    }

    public int getLaunchGeneration() {
        return launchGeneration.get();
    }

    public synchronized boolean hasLiveProcess() {
        return jellyfinProcess != null && com.fishbowl.app.core.AndroidCompat.isAlive(jellyfinProcess);
    }

    public void recordDeferredBatchTiming(int generation, boolean completed, long nowNano) {
        StartupProfiler.Trace t = activeTrace;
        if (t == null || t.generation != generation) return;
        if (!completed) {
            if (t.bgTasksStartedNano == 0L) t.bgTasksStartedNano = nowNano;
        } else {
            t.bgTasksCompletedNano = nowNano;
            JSONObject bg = DiagnosticHistory.entry("startup_bg_complete");
            DiagnosticHistory.put(bg, "launchGeneration", generation);
            DiagnosticHistory.put(bg, "bgStartAfterReadyMs", t.bgStartedFromReadyMs() >= 0 ? t.bgStartedFromReadyMs() : null);
            DiagnosticHistory.put(bg, "bgDurationMs", t.bgDurationMs() >= 0 ? t.bgDurationMs() : null);
            DiagnosticHistory.eventAsync(appContext, bg);
        }
    }

    private void recordStartupFailure(Context ctx, String reason) {
        StartupProfiler.Trace t = activeTrace;
        if (t != null) t.failureReason = reason;
        JSONObject ev = DiagnosticHistory.entry("startup_failed");
        DiagnosticHistory.put(ev, "launchGeneration", launchGeneration.get());
        DiagnosticHistory.put(ev, "reason", reason);
        if (t != null) {
            DiagnosticHistory.put(ev, "startupKind", t.startupKind());
            DiagnosticHistory.put(ev, "elapsedMs", t.deltaMs(t.startPressedNano, System.nanoTime()));
        }
        DiagnosticHistory.eventAsync(ctx != null ? ctx : appContext, ev);
    }

    private void recordStartupBenchmark(String memoryLabel, long readyNano) {
        StartupProfiler.Trace t = activeTrace;
        long portMs = portFirstSeenNano > 0L && processLaunchedNano > 0L
                ? Math.max(0L, (portFirstSeenNano - processLaunchedNano) / 1_000_000L) : -1L;
        long firstHttpMs = benchFirstHttpMs;
        long httpMs = processLaunchedNano > 0L
                ? Math.max(0L, (readyNano - processLaunchedNano) / 1_000_000L) : -1L;
        long totalMs = startupRequestNano > 0L
                ? Math.max(0L, (readyNano - startupRequestNano) / 1_000_000L) : -1L;
        String kind = t != null ? t.startupKind() : "cold";
        long svcMs = t != null ? Math.max(0L, t.serviceReadyMs()) : 0L;
        String summary = String.format(Locale.US,
                "Last start (%s, %s%s): total %.2fs · pre-launch %dms (svc=%dms rt=%dms db=%dms api=%dms sync=%dms sym=%dms env=%dms) · proc=%dms · port=%dms · http=%dms",
                kind,
                memoryLabel,
                benchFastPathUsed ? ", fast" : "",
                totalMs / 1000.0,
                benchPrelaunchMs,
                svcMs,
                benchRuntimeValidateMs,
                benchDbVerifyMs,
                benchApiKeyMs,
                benchPlaybackSyncMs,
                benchJournalSymlinkMs,
                benchDirEnvMs,
                benchProcessStartMs,
                portMs,
                httpMs
        );
        lastStartupTimingSummary = summary;
        JSONObject entry = DiagnosticHistory.entry("startup_http_ready");
        DiagnosticHistory.put(entry, "launchGeneration", launchGeneration.get());
        DiagnosticHistory.put(entry, "startupKind", kind);
        DiagnosticHistory.put(entry, "totalMs", totalMs >= 0 ? totalMs : null);
        DiagnosticHistory.put(entry, "serviceReadyMs", svcMs >= 0 ? svcMs : null);
        DiagnosticHistory.put(entry, "portMsFromLaunch", portMs >= 0 ? portMs : null);
        DiagnosticHistory.put(entry, "firstHttpMsFromLaunch", firstHttpMs >= 0 ? firstHttpMs : null);
        DiagnosticHistory.put(entry, "httpMsFromLaunch", httpMs >= 0 ? httpMs : null);
        DiagnosticHistory.put(entry, "prelaunchMs", benchPrelaunchMs);
        DiagnosticHistory.put(entry, "queueWaitMs", benchQueueWaitMs);
        DiagnosticHistory.put(entry, "runtimeValidationMs", benchRuntimeValidateMs);
        DiagnosticHistory.put(entry, "dbVerifyMs", benchDbVerifyMs);
        DiagnosticHistory.put(entry, "apiKeyMs", benchApiKeyMs);
        DiagnosticHistory.put(entry, "playbackSyncMs", benchPlaybackSyncMs);
        DiagnosticHistory.put(entry, "journalSymlinkMs", benchJournalSymlinkMs);
        DiagnosticHistory.put(entry, "directoryPrepMs", benchDirEnvMs);
        DiagnosticHistory.put(entry, "processStartMs", benchProcessStartMs);
        DiagnosticHistory.put(entry, "fastPath", benchFastPathUsed);
        DiagnosticHistory.put(entry, "recovery", autoRestartCount.get() > 0);
        int jfPidForEntry = getDiagnosticProcessId();
        DiagnosticHistory.put(entry, "serverPid", jfPidForEntry > 0 ? jfPidForEntry : null);
        if (!benchFastPathSkipReason.isEmpty()) {
            DiagnosticHistory.put(entry, "fastPathSkipReason", benchFastPathSkipReason);
        }
        DiagnosticHistory.put(entry, "appInForeground", com.fishbowl.app.diagnostics.PerformanceSampler.isAppForeground());
        DiagnosticHistory.put(entry, "memoryProfile", memoryLabel);
        DiagnosticHistory.eventAsync(appContext, entry);
        // Capture post-readiness RAM/Swap/thermal off the critical path (0ms startup impact).
        // Do NOT submit to processWorkers: its 2 threads are blocked reading stdout/stderr.
        final Context snapCtx = appContext;
        final int snapGen = launchGeneration.get();
        if (snapCtx != null) {
            Thread snapThread = new Thread(() -> {
                try {
                    JSONObject dev = com.fishbowl.app.diagnostics.PerformanceSampler.deviceState(snapCtx);
                    JSONObject snap = DiagnosticHistory.entry("startup_resource_snapshot");
                    DiagnosticHistory.put(snap, "launchGeneration", snapGen);
                    DiagnosticHistory.put(snap, "startupKind", kind);
                    DiagnosticHistory.put(snap, "ramAvailableBytes", dev.optLong("ramAvailableBytes", -1L));
                    DiagnosticHistory.put(snap, "thermalStatus", dev.optInt("thermalStatus", -1));
                    DiagnosticHistory.put(snap, "swapFreeKiB", dev.optLong("swapFreeKiB", -1L));
                    int jfPid = getDiagnosticProcessId();
                    if (jfPid > 0) {
                        JSONObject proc = com.fishbowl.app.diagnostics.PerformanceSampler.readProcessMemory(jfPid);
                        DiagnosticHistory.put(snap, "jellyfinPssKiB", proc.has("pssKiB") ? proc.opt("pssKiB") : null);
                        DiagnosticHistory.put(snap, "jellyfinSwapPssKiB", proc.has("swapPssKiB") ? proc.opt("swapPssKiB") : null);
                    }
                    DiagnosticHistory.eventAsync(snapCtx, snap);
                } catch (Throwable ignored) {}
            }, "FishbowlStartupSnap");
            snapThread.setDaemon(true);
            snapThread.start();
        }
        try {
            File f = new File(AppPaths.getFilesDir(), BENCH_FILE_NAME);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f)) {
                fos.write(summary.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
        synchronized (this) {
            appendLogLocked("[STARTUP_BENCH] " + summary);
        }
    }

    public void setContext(Context context) {
        if (context != null) {
            this.appContext = context.getApplicationContext();
        }
    }

    public boolean isDiskLogActivelyProgressing() {
        try {
            File dataDir = getProgramDataDir();
            File logDir = new File(dataDir, "log");
            if (logDir.exists() && logDir.isDirectory()) {
                File[] files = logDir.listFiles();
                if (files != null) {
                    long now = System.currentTimeMillis();
                    for (File f : files) {
                        if (now - f.lastModified() < 15_000L) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static class KillEvent {
        public final long timestamp;
        public final String reason;
        public final int exitCode;
        public final long uptimeSeconds;
        public final long freeStorageMb;
        public final long freeRamMb;

        public KillEvent(long timestamp, String reason, int exitCode, long uptimeSeconds, long freeStorageMb, long freeRamMb) {
            this.timestamp = timestamp;
            this.reason = reason;
            this.exitCode = exitCode;
            this.uptimeSeconds = uptimeSeconds;
            this.freeStorageMb = freeStorageMb;
            this.freeRamMb = freeRamMb;
        }

        public String toFormattedString() {
            SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
            return df.format(new Date(timestamp)) + " | " + reason +
                    (exitCode != 0 ? " (Exit " + exitCode + ")" : "") +
                    " | Uptime: " + uptimeSeconds + "s | Free Disk: " + freeStorageMb + " MB | Free RAM: " + freeRamMb + " MB";
        }
    }

    public static class ServerHealth {
        public final boolean isHealthy;
        public final String status;
        public final long uptimeSeconds;
        public final long totalRamMb;
        public final long usedRamMb;
        public final int ramUsagePercent;
        public final long storageFreeMb;
        public final long storageTotalMb;
        public final boolean isTranscodingActive;
        public final int activeTranscodeCount;

        public ServerHealth(boolean isHealthy, String status, long uptimeSeconds, long totalRamMb, long usedRamMb, int ramUsagePercent, long storageFreeMb, long storageTotalMb, boolean isTranscodingActive, int activeTranscodeCount) {
            this.isHealthy = isHealthy;
            this.status = status;
            this.uptimeSeconds = uptimeSeconds;
            this.totalRamMb = totalRamMb;
            this.usedRamMb = usedRamMb;
            this.ramUsagePercent = ramUsagePercent;
            this.storageFreeMb = storageFreeMb;
            this.storageTotalMb = storageTotalMb;
            this.isTranscodingActive = isTranscodingActive;
            this.activeTranscodeCount = activeTranscodeCount;
        }
    }

    public static class TranscodeStatus {
        public final boolean isActive;
        public final int activeSessionCount;
        public final long cacheBytes;

        public TranscodeStatus(boolean isActive, int activeSessionCount, long cacheBytes) {
            this.isActive = isActive;
            this.activeSessionCount = activeSessionCount;
            this.cacheBytes = cacheBytes;
        }
    }

    private volatile int sessionCount;
    private volatile long sessionSampleMs;

    void recordTranscodes(int count) {
        sessionCount = count;
        sessionSampleMs = android.os.SystemClock.elapsedRealtime();
    }

    private int recentTranscodeCount() {
        return android.os.SystemClock.elapsedRealtime() - sessionSampleMs < 45000L ? sessionCount : 0;
    }

    public TranscodeStatus getTranscodeStatus() {
        int activeCount = recentTranscodeCount();
        long totalBytes = 0;
        try {
            File transcodeDir = new File(AppPaths.getHomeDir(), ".cache/jellyfin/transcodes");
            if (transcodeDir.exists() && transcodeDir.isDirectory()) {
                File[] files = transcodeDir.listFiles();
                if (files != null) {
                    for (File f : files) totalBytes += f.length();
                }
            }
        } catch (Throwable ignored) {}
        return new TranscodeStatus(activeCount > 0, activeCount, totalBytes);
    }

    public boolean isTranscodingActive() {
        return recentTranscodeCount() > 0;
    }

    /** Real-time server health and system resource sampler (ultra-lightweight, zero CPU pressure). */
    public ServerHealth getServerHealth() {
        boolean healthy = isHealthy();
        String status = healthy ? "Healthy" : (currentState == State.RUNNING ? "Responding" : currentState.name());
        long uptime = 0;
        if (serverStartTimeMs > 0 && (currentState == State.RUNNING || healthy)) {
            uptime = Math.max(0, (System.currentTimeMillis() - serverStartTimeMs) / 1000);
        }

        long totalKb = 0;
        long availKb = 0;
        try (BufferedReader br = new BufferedReader(new java.io.FileReader("/proc/meminfo"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("MemTotal:")) {
                    totalKb = parseMemKb(line);
                } else if (line.startsWith("MemAvailable:")) {
                    availKb = parseMemKb(line);
                }
                if (totalKb > 0 && availKb > 0) break;
            }
        } catch (Throwable ignored) {}

        long totalMb = totalKb / 1024;
        long usedMb = Math.max(0, (totalKb - availKb) / 1024);
        int percent = totalMb > 0 ? (int) ((usedMb * 100) / totalMb) : 0;

        long storageFreeMb = 0;
        long storageTotalMb = 0;
        try {
            android.os.StatFs stat = new android.os.StatFs(AppPaths.getFilesDir().getAbsolutePath());
            storageFreeMb = stat.getAvailableBytes() / (1024 * 1024);
            storageTotalMb = stat.getTotalBytes() / (1024 * 1024);
        } catch (Throwable ignored) {}

        int activeCount = recentTranscodeCount();
        return new ServerHealth(healthy, status, uptime, totalMb, usedMb, percent, storageFreeMb, storageTotalMb, activeCount > 0, activeCount);
    }

    private static long parseMemKb(String line) {
        try {
            String[] parts = line.split("\\s+");
            if (parts.length >= 2) {
                return Long.parseLong(parts[1]);
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    // ── Public accessors ───────────────────────────────────────────────────────
    public synchronized State getState()           { return currentState; }
    public synchronized StartupStage getStartupStage() { return currentStage; }
    public synchronized boolean isRunning()        { return currentState == State.RUNNING; }
    public synchronized boolean isProcessActive() {
        return currentState == State.STARTING || currentState == State.RUNNING || currentState == State.STOPPING
                || (jellyfinProcess != null && com.fishbowl.app.core.AndroidCompat.isAlive(jellyfinProcess));
    }
    public synchronized Integer getLastExitCode()  { return lastExitCode; }
    public synchronized String  getLastError()     { return lastError; }
    public synchronized String  getBootstrapProgressMessage() { return bootstrapProgressMessage; }
    public synchronized int     getBootstrapProgressPercent() { return bootstrapProgressPercent; }
    public synchronized String getLogs() {
        return liveLines.tail(Integer.MAX_VALUE);
    }

    public synchronized String getRecentLogs(int count) {
        return liveLines.tail(count);
    }

    public synchronized String getPreservedErrorLogs() {
        if (preservedErrorLogs.size() == 0) return "--- No server errors recorded ---";
        return preservedErrorLogs.tail(Integer.MAX_VALUE);
    }

    public synchronized int getPreservedErrorCount() {
        return preservedErrorLogs.size();
    }

    public synchronized int getRestartCount()  { return autoRestartCount.get(); }
    public com.fishbowl.app.core.CrashLoopGuard.Snapshot getCrashLoopSnapshot(Context ctx) {
        Context eff = ctx != null ? ctx.getApplicationContext() : appContext;
        return com.fishbowl.app.core.CrashLoopGuard.getSnapshot(eff, System.currentTimeMillis());
    }
    public synchronized long    getServerStartTimeMs() { return serverStartTimeMs; }

    public static long getAvailableInternalStorageMb() {
        try {
            File dir = AppPaths.getFilesDir();
            StatFs stat = new StatFs(dir.getAbsolutePath());
            if (stat.getTotalBytes() > 0L) {
                return stat.getAvailableBytes() / (1024L * 1024L);
            }
            long usable = dir.getUsableSpace();
            return usable > 0L ? (usable / (1024L * 1024L)) : 1024L;
        } catch (Throwable t) {
            return 1024L;
        }
    }

    public static void recordKillEvent(Context ctx, String reason, int exitCode, long uptimeSeconds) {
        if (ctx == null) return;
        JSONObject event = DiagnosticHistory.entry("jellyfin_termination");
        DiagnosticHistory.put(event, "reason", reason);
        DiagnosticHistory.put(event, "exitCode", exitCode >= 0 ? exitCode : null);
        DiagnosticHistory.put(event, "uptimeSeconds", uptimeSeconds);
        DiagnosticHistory.event(ctx, event);
        try {
            long freeStorage = getAvailableInternalStorageMb();
            long freeRam = 0;
            try (BufferedReader br = new BufferedReader(new java.io.FileReader("/proc/meminfo"))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("MemAvailable:")) {
                        freeRam = parseMemKb(line) / 1024;
                        break;
                    }
                }
            } catch (Throwable ignored) {}

            SharedPreferences sp = ctx.getSharedPreferences("jellyfin_kill_history", Context.MODE_PRIVATE);
            String existing = sp.getString("events", "");
            long now = System.currentTimeMillis();
            String entry = now + "::" + reason + "::" + exitCode + "::" + uptimeSeconds + "::" + freeStorage + "::" + freeRam;
            String updated;
            if (existing.isEmpty()) {
                updated = entry;
            } else {
                String[] items = existing.split(";;;");
                StringBuilder sb = new StringBuilder(entry);
                int limit = Math.min(items.length, 9); // keep last 10
                for (int i = 0; i < limit; i++) {
                    sb.append(";;;").append(items[i]);
                }
                updated = sb.toString();
            }
            sp.edit().putString("events", updated).apply();
            Log.w(TAG, "Recorded kill event: " + entry);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to record kill event", t);
        }
    }

    public static List<KillEvent> getKillHistory(Context ctx) {
        List<KillEvent> list = new ArrayList<>();
        if (ctx == null) return list;
        try {
            SharedPreferences sp = ctx.getSharedPreferences("jellyfin_kill_history", Context.MODE_PRIVATE);
            String raw = sp.getString("events", "");
            if (raw.isEmpty()) return list;
            String[] items = raw.split(";;;");
            for (String item : items) {
                String[] parts = item.split("::");
                if (parts.length >= 6) {
                    list.add(new KillEvent(
                            Long.parseLong(parts[0]),
                            parts[1],
                            Integer.parseInt(parts[2]),
                            Long.parseLong(parts[3]),
                            Long.parseLong(parts[4]),
                            Long.parseLong(parts[5])
                    ));
                }
            }
        } catch (Throwable ignored) {}
        return list;
    }

    public static void clearKillHistory(Context ctx) {
        if (ctx == null) return;
        ctx.getSharedPreferences("jellyfin_kill_history", Context.MODE_PRIVATE)
                .edit().clear().apply();
    }

    /**
     * §9: CLEAR DISPLAY only clears the UI log buffer.
     * Actual Jellyfin logs on disk are preserved.
     */
    public synchronized void clearDisplayedLogs() {
        liveLines.clear();
        preservedErrorLogs.clear();
        truncateDiskLogs();
        notifyListeners();
        notifyLogListeners();
    }

    public synchronized void truncateDiskLogs() {
        try {
            File dataDir = getProgramDataDir();
            File logDir = new File(dataDir, "log");
            if (logDir.exists() && logDir.isDirectory()) {
                File[] files = logDir.listFiles((dir, name) -> name.endsWith(".log"));
                if (files != null) {
                    for (File f : files) {
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f)) {
                            // Truncate file to 0 bytes
                        } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public void addListener(Listener l) {
        listeners.add(l);
        l.onServerChanged(getState());
    }
    public void removeListener(Listener l) { listeners.remove(l); }

    public void addLogListener(LogListener l) { logListeners.add(l); }
    public void removeLogListener(LogListener l) { logListeners.remove(l); }

    /**
     * §18.5: Immediate server state hydration / reconciliation.
     * Synchronizes internal controller state with actual background process & HTTP endpoint status.
     * Runs asynchronously on command executor to avoid UI thread blocking.
     */
    public void reconcileStateAsync() {
        executor.execute(() -> {
            synchronized (JellyfinController.this) {
                if (currentState == State.STARTING || currentState == State.INITIALIZING) {
                    long elapsed = (startupStartTimeMs > 0) ? (System.currentTimeMillis() - startupStartTimeMs) : 0;
                    boolean logActive = isDiskLogActivelyProgressing();
                    boolean processAlive = (jellyfinProcess != null && com.fishbowl.app.core.AndroidCompat.isAlive(jellyfinProcess));

                    if (currentState == State.INITIALIZING) {
                        // Bootstrap extraction in progress: legitimate startup transition while within deadline
                        if (elapsed < MAX_STARTUP_DEADLINE_MS) {
                            return;
                        }
                    } else if (currentState == State.STARTING) {
                        // Server process is starting up: legitimate if process is alive and within startup deadline, or log actively progressing
                        if (processAlive && elapsed < MAX_STARTUP_DEADLINE_MS) {
                            return; // Legitimate active startup transition
                        }
                        if (logActive) {
                            return; // DB migration or heavy startup actively writing to disk logs
                        }
                    }

                    appendLogLocked("reconcileStateAsync: Transitional state " + currentState + " stuck beyond deadline (" + (elapsed / 1000) + "s, logActive=" + logActive + "). Executing safe recovery.");
                    if (!processAlive) {
                        int code = -1;
                        if (jellyfinProcess != null) {
                            try { code = jellyfinProcess.exitValue(); } catch (Throwable ignored) {}
                        }
                        lastExitCode = code;
                        jellyfinProcess = null;
                        cancelHealthCheckLocked();
                        setStateLocked(State.FAILED);
                        return;
                    } else {
                        if (isReady()) {
                            setStateLocked(State.RUNNING);
                            cancelHealthCheckLocked();
                            return;
                        }
                        // Hung process beyond deadline
                        com.fishbowl.app.core.AndroidCompat.destroyForcibly(jellyfinProcess);
                        jellyfinProcess = null;
                        cancelHealthCheckLocked();
                        lastError = "STARTUP TIMEOUT (Process hung in " + currentState + " for " + (elapsed / 1000) + "s)";
                        setStateLocked(State.FAILED);
                        return;
                    }
                } else if (currentState == State.STOPPING) {
                    long elapsed = (stopStartTimeMs > 0) ? (System.currentTimeMillis() - stopStartTimeMs) : 0;
                    if (elapsed < 15_000L && jellyfinProcess != null && com.fishbowl.app.core.AndroidCompat.isAlive(jellyfinProcess)) {
                        return;
                    }
                    appendLogLocked("reconcileStateAsync: STOPPING stuck beyond deadline. Forcing STOPPED.");
                    if (jellyfinProcess != null) {
                        com.fishbowl.app.core.AndroidCompat.destroyForcibly(jellyfinProcess);
                        jellyfinProcess = null;
                    }
                    setStateLocked(State.STOPPED);
                    return;
                }
            }
            if (!JellyfinBootstrapper.isInitialized(null)) {
                synchronized (JellyfinController.this) {
                    if (currentState != State.INITIALIZING && currentState != State.STARTING) {
                        setStateLocked(State.UNINITIALIZED);
                    }
                }
                return;
            }
            boolean ready = isReady();
            synchronized (JellyfinController.this) {
                if (ready) {
                    if (currentState != State.RUNNING) {
                        appendLogLocked("State reconciled -> HTTP 200 JSON confirmed (SERVER RUNNING)");
                        setStateLocked(State.RUNNING);
                    }
                } else {
                    // Do not mark STOPPED if the process is actually running or starting
                    if (jellyfinProcess != null && com.fishbowl.app.core.AndroidCompat.isAlive(jellyfinProcess)) {
                        Log.d(TAG, "reconcileStateAsync: process is alive, waiting for HTTP readiness without marking STOPPED");
                        return;
                    }
                    if (currentState == State.UNINITIALIZED || currentState == State.RUNNING) {
                        setStateLocked(State.STOPPED);
                    }
                }
            }
        });
    }

    // ── Persistent data directory ──────────────────────────────────────────────

    /**
     * §7: Separate persistent Jellyfin data from the replaceable runtime.
     *
     * Runtime: $PREFIX/lib/jellyfin, $PREFIX/lib/dotnet, $PREFIX/opt/jellyfin
     *    → can be re-extracted on update
     *
     * Persistent: $FILES/home/.local/share/jellyfin
     *    → users, database, libraries, metadata, configuration, plugins
     *    → survives app restart, server restart, runtime re-bootstrap, APK update
     */
    private static File getProgramDataDir() {
        return new File(AppPaths.getHomeDir(), ".local/share/jellyfin");
    }

    // ── Commands ───────────────────────────────────────────────────────────────

    /** §1: Start with duplicate-process protection. Idempotent. */
    public void start(final Context context) {
        setContext(context);
        synchronized (this) {
            if (currentState == State.RUNNING) {
                appendLogLocked("SERVER ALREADY RUNNING — ignoring duplicate start");
                return;
            }
            if (currentState == State.STARTING || currentState == State.INITIALIZING) {
                appendLogLocked("Server is already starting — ignoring request");
                return;
            }
            if (currentState == State.STOPPING) {
                appendLogLocked("Server is stopping — ignoring start request");
                return;
            }
            if (currentState == State.CRASH_LOOP) {
                appendLogLocked("CRASH LOOP DETECTED — use RESET CRASH LOOP first");
                return;
            }
            stopRequested = false;
            lastError = null;
            int gen = launchGeneration.incrementAndGet();
            cancelPendingRecoveryLocked();
            startupStartTimeMs = System.currentTimeMillis();
            startupRequestNano = System.nanoTime();
            processLaunchedNano = 0L;
            portFirstSeenNano = 0L;
            benchFirstHttpMs = -1L;
            StartupProfiler.Trace trace = startupProfiler.begin(
                    gen, com.fishbowl.app.diagnostics.PerformanceSampler.isAppForeground(), startupRequestNano);
            if (lastServiceReadyNano > 0L && (startupRequestNano - lastServiceReadyNano) < 5_000_000_000L) {
                trace.serviceReadyNano = Math.max(startupRequestNano, lastServiceReadyNano);
            }
            activeTrace = trace;
            setStateLocked(State.INITIALIZING);
            appendLogLocked("Initializing Jellyfin runtime (" + trace.startupKind() + " start)");
        }

        executor.execute(() -> {
            benchQueueWaitMs = elapsedMsSince(startupRequestNano);
            synchronized (JellyfinController.this) {
                if (stopRequested || currentState != State.INITIALIZING) {
                    return;
                }
            }

            // §11: Single fast TCP pre-check (only hits HTTP if port 8096 actually listens)
            final boolean portAlreadyOpen = isPortListening(8096, 80);
            if (portAlreadyOpen && !isReady()) {
                synchronized (JellyfinController.this) {
                    lastError = "PORT 8096 UNAVAILABLE — another process is using it";
                    appendLogLocked("ERROR: " + lastError);
                    setStateLocked(State.FAILED);
                }
                recordStartupFailure(context, "port_occupied");
                return;
            }

            final Context ctx = (context != null) ? context.getApplicationContext() : this.appContext;
            if (ctx == null) {
                synchronized (JellyfinController.this) {
                    lastError = "Cannot initialize runtime without context";
                    appendLogLocked("ERROR: " + lastError);
                    setStateLocked(State.FAILED);
                }
                recordStartupFailure(null, "missing_context");
                return;
            }

            long rtStart = System.nanoTime();
            boolean initialized = JellyfinBootstrapper.initializeIfNeeded(ctx, (msg, pct) -> {
                synchronized (JellyfinController.this) {
                    bootstrapProgressMessage = msg;
                    bootstrapProgressPercent = pct;
                    appendLogLocked("[BOOTSTRAP " + pct + "%] " + msg);
                }
                notifyBootstrapProgress(msg, pct);
            });
            benchRuntimeValidateMs = elapsedMsSince(rtStart);
            if (activeTrace != null) activeTrace.runtimeValidatedNano = System.nanoTime();

            if (!initialized) {
                synchronized (JellyfinController.this) {
                    String detail = JellyfinBootstrapper.getLastError();
                    lastError = (detail != null && !detail.isEmpty())
                            ? "Runtime initialization failed — " + detail
                            : "Runtime initialization failed — bootstrap error";
                    appendLogLocked("ERROR: " + lastError);
                    setStateLocked(State.FAILED);
                }
                recordStartupFailure(ctx, "bootstrap_failed");
                return;
            }
            launchServer(appContext, portAlreadyOpen);
        });
    }

    @FunctionalInterface
    private interface RuntimeTask {
        boolean run(Context appContext, JellyfinBootstrapper.ProgressCallback callback);
    }

    /** Reinstall Jellyfin runtime from scratch without losing media, database, or settings. */
    public void reinstallRuntime(final Context context) {
        runRuntimeReplacementTask(
                context,
                "Reinstalling Jellyfin runtime from bundled packages...",
                "REINSTALL",
                "Runtime reinstallation failed",
                JellyfinBootstrapper::reinstallRuntime
        );
    }

    /** Incrementally update only changed bundled runtime components using SHA-256 verification. */
    public void updateBundledRuntimeIncremental(final Context context) {
        runRuntimeReplacementTask(
                context,
                "Updating changed Jellyfin runtime components...",
                "INCREMENTAL_UPDATE",
                "Incremental runtime update failed",
                JellyfinBootstrapper::updateChangedRuntimeComponents
        );
    }

    /** Download and atomically install an independent runtime package update. */
    public void updateRuntime(final Context context, final RemoteRuntimePackage pkg) {
        if (pkg == null) return;
        runRuntimeReplacementTask(
                context,
                "Updating Jellyfin runtime to v" + pkg.getVersion() + " (" + pkg.getAssetName() + ")...",
                "RUNTIME_UPDATE",
                "Runtime update failed",
                (appCtx, cb) -> JellyfinBootstrapper.updateRuntimeFromRemote(appCtx, pkg, cb)
        );
    }

    private void runRuntimeReplacementTask(
            final Context context,
            final String startLog,
            final String logPrefix,
            final String failurePrefix,
            final RuntimeTask task) {
        setContext(context);
        if (!runtimeReplacementInProgress.compareAndSet(false, true)) {
            synchronized (this) {
                appendLogLocked("Ignoring duplicate runtime replacement request — operation already in progress");
            }
            return;
        }
        final boolean wasActive;
        synchronized (this) {
            wasActive = (currentState == State.RUNNING || currentState == State.STARTING);
            launchGeneration.incrementAndGet();
            cancelPendingRecoveryLocked();
        }
        executor.execute(() -> {
            try {
                stopAndWait();
                waitForPortRelease();
                final Context appContext = context.getApplicationContext();
                BackupRestoreManager.createPreOperationBackupBlocking(appContext, logPrefix);
                synchronized (JellyfinController.this) {
                    stopRequested = false;
                    lastError = null;
                    startupStartTimeMs = System.currentTimeMillis();
                    startupRequestNano = System.nanoTime();
                    benchQueueWaitMs = 0L;
                    benchRuntimeValidateMs = 0L;
                    // Runtime replacement must not reuse a clean signature from the old runtime.
                    clearCleanDbSignature(appContext);
                    setStateLocked(State.INITIALIZING);
                    appendLogLocked(startLog);
                }
                JellyfinServerService.ensureForeground(appContext);
                long runtimeTaskStart = System.nanoTime();
                boolean ok = task.run(appContext, (msg, pct) -> {
                    synchronized (JellyfinController.this) {
                        bootstrapProgressMessage = msg;
                        bootstrapProgressPercent = pct;
                        appendLogLocked("[" + logPrefix + " " + pct + "%] " + msg);
                    }
                    notifyBootstrapProgress(msg, pct);
                });
                benchRuntimeValidateMs = elapsedMsSince(runtimeTaskStart);
                if (!ok) {
                    String detail = JellyfinBootstrapper.getLastError();
                    String smokeDiag = JellyfinBootstrapper.getLastSmokeDiagnostics();
                    boolean previousHealthy = JellyfinBootstrapper.isInitialized(appContext);
                    synchronized (JellyfinController.this) {
                        lastError = (detail != null && !detail.isEmpty())
                                ? failurePrefix + " — " + detail
                                : failurePrefix;
                        appendLogLocked("ERROR: " + lastError);
                        if (smokeDiag != null && !smokeDiag.isEmpty()) {
                            appendLogLocked("Smoke diagnostics: " + smokeDiag.replace('\n', ' '));
                        }
                        if (previousHealthy) {
                            appendLogLocked("Previous verified runtime remained intact; symlinks refreshed.");
                        }
                    }
                    if (previousHealthy && wasActive && !stopRequested) {
                        com.fishbowl.app.core.NativeExecutables.syncNativeExecutableLinks(appContext, AppPaths.getPrefixDir());
                        JellyfinBootstrapper.ensureNativeLibrarySymlinks();
                        synchronized (JellyfinController.this) {
                            appendLogLocked("Restarting previous verified runtime after failed " + logPrefix + "...");
                            startupStartTimeMs = System.currentTimeMillis();
                            startupRequestNano = System.nanoTime();
                            benchQueueWaitMs = 0L;
                            benchRuntimeValidateMs = 0L;
                        }
                        launchServer(appContext);
                        return;
                    }
                    synchronized (JellyfinController.this) {
                        setStateLocked(State.FAILED);
                    }
                    return;
                }
                synchronized (JellyfinController.this) {
                    // Exclude multi-second archive extraction from Jellyfin startup timing metrics.
                    appendLogLocked(logPrefix + " completed in " + benchRuntimeValidateMs + "ms; starting server...");
                    startupStartTimeMs = System.currentTimeMillis();
                    startupRequestNano = System.nanoTime();
                    benchQueueWaitMs = 0L;
                    benchRuntimeValidateMs = 0L;
                }
                launchServer(appContext);
            } finally {
                runtimeReplacementInProgress.set(false);
            }
        });
    }

    /** §1: Restart is stop + start. Idempotent. Resets crash-loop. */
    public void restart(final Context context) {
        setContext(context);
        synchronized (this) {
            launchGeneration.incrementAndGet();
            cancelPendingRecoveryLocked();
        }
        executor.execute(() -> {
            synchronized (JellyfinController.this) {
                if (currentState == State.CRASH_LOOP) {
                    autoRestartCount.set(0);
                    appendLogLocked("Manual restart — crash loop counter reset");
                }
            }
            com.fishbowl.app.core.CrashLoopGuard.clear(context != null ? context : appContext);
            stopAndWait();
            waitForPortRelease();
            start(context);
        });
    }

    /** §1: Stop is idempotent. */
    public void stop() {
        boolean cancelBootstrap = false;
        synchronized (this) {
            stopRequested = true;
            launchGeneration.incrementAndGet();
            cancelPendingRecoveryLocked();
            cancelBootstrap = (currentState == State.INITIALIZING);
        }
        if (cancelBootstrap) {
            JellyfinBootstrapper.cancelOngoingInstall();
        }
        executor.execute(() -> {
            synchronized (JellyfinController.this) {
                stopRequested = true;
            }
            // Clear persisted stack_active on intentional stops regardless of caller (UI, Terminal, service)
            // so future START_STICKY recreations never treat an intentional stop as a crash.
            if (appContext != null) {
                appContext.getSharedPreferences("fishbowl_service", Context.MODE_PRIVATE)
                        .edit().putBoolean("stack_active", false).apply();
            }
            stopAndWait();
        });
    }

    /**
     * Handles system Wi-Fi/LAN network transitions without polling or WakeLocks.
     * Refreshes UI/notification listeners cleanly while preserving --nonetchange runtime.
     */
    public void onNetworkChanged(final Context context, final String endpointSummary) {
        setContext(context);
        executor.execute(() -> {
            synchronized (JellyfinController.this) {
                if (currentState == State.RUNNING && !stopRequested) {
                    appendLogLocked("Network interface updated (" + (endpointSummary != null ? endpointSummary : "reconfigured") + ")");
                    notifyListeners();
                }
            }
        });
    }

    /** Reset crash-loop state and start. */
    public void resetCrashLoop(Context context) {
        setContext(context);
        synchronized (this) {
            launchGeneration.incrementAndGet();
            cancelPendingRecoveryLocked();
        }
        executor.execute(() -> {
            try {
                BackupRestoreManager.verifyAndHealJellyfinDatabase(context != null ? context : appContext);
            } catch (Throwable ignored) {}
            synchronized (JellyfinController.this) {
                if (currentState == State.CRASH_LOOP) {
                    autoRestartCount.set(0);
                    appendLogLocked("Crash loop manually reset & database verified — ready to start");
                    setStateLocked(State.STOPPED);
                }
            }
            com.fishbowl.app.core.CrashLoopGuard.clear(context != null ? context : appContext);
            start(context);
        });
    }

    public void setStateForTest(State state) {
        synchronized (this) {
            if (state != State.STOPPED && state != State.STOPPING) {
                stopRequested = false;
            }
            setStateLocked(state);
        }
    }

    void resetForTest(State state) {
        synchronized (this) {
            stopRequested = false;
            lastError = null;
            jellyfinProcess = null;
            autoRestartCount.set(0);
            runningSinceElapsedMs = 0L;
            launchGeneration.incrementAndGet();
            cancelPendingRecoveryLocked();
            setStateLocked(state);
        }
    }

    public int getAutoRestartCount() {
        return autoRestartCount.get();
    }

    public int incrementAutoRestartCountForTest() {
        return autoRestartCount.incrementAndGet();
    }

    public void resetAutoRestartCountForTest() {
        autoRestartCount.set(0);
    }

    public static int getMaxAutoRestarts() {
        return MAX_AUTO_RESTARTS;
    }

    // ── Launch ─────────────────────────────────────────────────────────────────

    private void launchServer(Context ctx) {
        launchServer(ctx, isPortListening(8096, 80));
    }

    private void launchServer(Context ctx, boolean portAlreadyOpen) {
        final Context effectiveCtx = (ctx != null) ? ctx.getApplicationContext() : this.appContext;
        final int generation;
        synchronized (this) {
            if (stopRequested) { setStateLocked(State.STOPPED); return; }
            if (jellyfinProcess != null && com.fishbowl.app.core.AndroidCompat.isAlive(jellyfinProcess)) {
                if (isReady()) {
                    appendLogLocked("launchServer: Process is already alive and HTTP ready — marking RUNNING");
                    setStateLocked(State.RUNNING);
                    return;
                }
                appendLogLocked("launchServer: Terminating previous deadlocked/stale Jellyfin process before launching new instance");
                com.fishbowl.app.core.AndroidCompat.destroyForcibly(jellyfinProcess);
                jellyfinProcess = null;
            }
            generation = launchGeneration.incrementAndGet();
            coreCompleteReportedGen = -1;
            internalRestartInGen = false;
            cancelPendingRecoveryLocked();
            startupStartTimeMs = System.currentTimeMillis();
            // Retries have their own request-to-ready interval; do not include prior failed attempt/backoff.
            if (startupRequestNano <= 0L || autoRestartCount.get() > 0) {
                startupRequestNano = System.nanoTime();
                benchQueueWaitMs = 0L;
                benchRuntimeValidateMs = 0L;
                activeTrace = startupProfiler.begin(
                        generation, com.fishbowl.app.diagnostics.PerformanceSampler.isAppForeground(), startupRequestNano);
            } else if (activeTrace != null) {
                StartupProfiler.Trace prev = activeTrace;
                activeTrace = new StartupProfiler.Trace(generation, prev.foregroundLaunch, prev.warmStart, prev.startPressedNano);
                activeTrace.serviceReadyNano = prev.serviceReadyNano;
                activeTrace.runtimeValidatedNano = prev.runtimeValidatedNano;
            }
            listeningStartTimeMs = 0;
            portFirstSeenNano = 0L;
            benchFirstHttpMs = -1L;
            setStateLocked(State.STARTING);
            appendLogLocked("Launching Jellyfin server process");
        }

        // Reclaim stale port or stray jellyfin.dll processes (and any orphan transcode FFmpeg) before launch.
        if (portAlreadyOpen) {
            synchronized (this) {
                appendLogLocked("launchServer: Port 8096 occupied by external or unmanaged process. Reclaiming port before launch...");
            }
            try {
                if (isHealthy()) {
                    com.fishbowl.app.process.ProcessPortHelper.killProcessByPattern("jellyfin.dll");
                } else {
                    com.fishbowl.app.process.ProcessPortHelper.reclaimJellyfinPort();
                }
            } catch (Throwable ignored) {}
            waitForPortRelease();
        } else {
            try {
                int stray = com.fishbowl.app.process.ProcessPortHelper.terminateDuplicateJellyfinProcesses();
                if (stray > 0) {
                    synchronized (this) {
                        appendLogLocked("launchServer: Terminated " + stray + " stray jellyfin.dll process(es) before launch");
                    }
                }
            } catch (Throwable ignored) {}
        }
        try {
            java.util.Set<Integer> liveJfPids = portAlreadyOpen
                    ? com.fishbowl.app.process.ProcessPortHelper.findJellyfinServerPids()
                    : java.util.Collections.emptySet();
            int orphans = com.fishbowl.app.process.ProcessPortHelper.cleanupOrphanJellyfinFfmpeg(liveJfPids);
            if (orphans > 0) {
                synchronized (this) {
                    appendLogLocked("launchServer: Cleaned " + orphans + " orphan FFmpeg transcode process(es)");
                }
            }
        } catch (Throwable ignored) {}

        synchronized (this) {
            if (stopRequested || generation != launchGeneration.get()) return;
        }
        if (effectiveCtx != null) {
            JellyfinServerService.ensureForeground(effectiveCtx);
        }

        try {
            // Critical path: only run urgent segment cleanup if storage is critically low.
            // Full runtime artifact pruning runs deferred after genuine server readiness.
            long freeStorageMb = getAvailableInternalStorageMb();
            if (freeStorageMb < 150 && !portAlreadyOpen) {
                try {
                    int removed = com.fishbowl.app.core.HostMaintenance.pruneSegments(AppPaths.getHomeDir(), System.currentTimeMillis());
                    if (removed > 0) Log.i(TAG, "Urgent low-storage cleanup removed " + removed + " stale transcode files");
                    freeStorageMb = getAvailableInternalStorageMb();
                } catch (Exception ex) { Log.w(TAG, "Urgent transcode cleanup skipped", ex); }
            }
            if (freeStorageMb < 50) {
                synchronized (this) {
                    lastError = "STORAGE IS FULL (" + freeStorageMb + " MB free). Jellyfin requires at least 150 MB free space to launch. Clear cache or free device space to proceed.";
                    appendLogLocked("CRITICAL: " + lastError);
                    setStateLocked(State.FAILED);
                }
                recordStartupFailure(effectiveCtx, "storage_full");
                recordKillEvent(effectiveCtx, "Storage Full Launch Abort (<50MB free)", 1, 0);
                return;
            }

            File filesDir    = AppPaths.getFilesDir();
            File prefixDir   = AppPaths.getPrefixDir();
            File nativeLibDir = com.fishbowl.app.core.NativeExecutables.nativeLibraryDir(effectiveCtx);
            File dotnetBin   = new File(prefixDir, "lib/dotnet/dotnet");
            File jellyfinDll = new File(prefixDir, "lib/jellyfin/jellyfin.dll");
            File ffmpegBin   = new File(prefixDir, "opt/jellyfin/bin/ffmpeg");
            File dataDir     = getProgramDataDir();
            File homeDir     = AppPaths.getHomeDir();
            File configDir   = new File(homeDir, ".config/jellyfin");
            File cacheDir    = new File(homeDir, ".cache/jellyfin");
            File logDir      = new File(dataDir, "log");
            File tmpDir      = new File(prefixDir, "tmp");

            // Recover incomplete staged install journal only when a journal file actually exists
            long jsStart = System.nanoTime();
            if (InstallJournal.getJournalFile(filesDir).exists()) {
                InstallJournal.recoverIfNeeded(filesDir);
            }
            // Keep opt/jellyfin/bin/{ffmpeg,ffprobe} linked to the current APK's nativeLibraryDir.
            com.fishbowl.app.core.NativeExecutables.LinkSyncResult linkResult =
                    com.fishbowl.app.core.NativeExecutables.syncNativeExecutableLinks(effectiveCtx, prefixDir);
            if (!linkResult.getOk()) {
                Log.w(TAG, "Native executable link warnings: " + linkResult.getErrors());
            }
            com.fishbowl.app.core.NativeExecutables.CompatibilityResult compat =
                    com.fishbowl.app.core.NativeExecutables.checkCompatibility(
                            nativeLibDir, prefixDir, JellyfinBootstrapper.getInstalledRuntimeManifest(), false);
            if (!compat.getCompatible()) {
                throw new RuntimeException("Incompatible native runtime (" + compat.getReason() + ")");
            }
            // §2: Always verify core runtime binaries exist before launch
            if (!com.fishbowl.app.core.NativeExecutables.isDotnetRuntimePresent(nativeLibDir, prefixDir)) {
                throw new RuntimeException("dotnet host/runtime not found: " + dotnetBin.getAbsolutePath());
            }
            if (!jellyfinDll.exists()) {
                throw new RuntimeException("jellyfin.dll not found: " + jellyfinDll.getAbsolutePath());
            }
            File resolvedFfmpeg = com.fishbowl.app.core.NativeExecutables.resolveFfmpegExecutable(effectiveCtx, prefixDir);
            if (!resolvedFfmpeg.exists()) {
                throw new RuntimeException("ffmpeg not found: " + resolvedFfmpeg.getAbsolutePath());
            }
            ffmpegBin = resolvedFfmpeg;
            JellyfinBootstrapper.ensureNativeLibrarySymlinksIfNeeded();
            benchJournalSymlinkMs = elapsedMsSince(jsStart);

            // Lightweight inline directory & cached encoding.xml check (no thread-pool churn).
            final long dirStart = System.nanoTime();
            if (!dataDir.exists()) dataDir.mkdirs();
            if (!configDir.exists()) configDir.mkdirs();
            if (!cacheDir.exists()) cacheDir.mkdirs();
            if (!logDir.exists()) logDir.mkdirs();
            if (!tmpDir.exists()) tmpDir.mkdirs();
            try {
                JellyfinEncodingConfig.restoreLegacyEncodingIfMigrated(effectiveCtx);
                JellyfinEncodingConfig.repairFallbackFontIfNeeded();
            } catch (Throwable t) {
                Log.w(TAG, "Encoding rollback/font check skipped: " + t.getMessage());
            }
            benchDirEnvMs = elapsedMsSince(dirStart);
            if (activeTrace != null) activeTrace.envPreparedNano = System.nanoTime();

            // Check clean-shutdown DB signature outside synchronized(this)
            final String savedCleanSig = effectiveCtx != null
                    ? effectiveCtx.getSharedPreferences(STARTUP_CACHE_PREF, Context.MODE_PRIVATE).getString(KEY_CLEAN_DB_SIG, null)
                    : null;
            final String currentCleanSig = computeCleanDbSignature();
            final boolean hasCachedToken = effectiveCtx != null
                    && com.fishbowl.app.jellyfin.JellyfinApiClient.getCachedToken(effectiveCtx) != null;
            final boolean hasCrashPlayback = com.fishbowl.app.jellyfin.PlaybackProgressSync.hasCrashPlaybackSnapshot(effectiveCtx);
            final boolean markerConsumed = clearCleanDbSignature(effectiveCtx);
            final boolean dbFastPath = (markerConsumed && savedCleanSig != null && savedCleanSig.equals(currentCleanSig)
                    && hasCachedToken && !hasCrashPlayback);
            benchFastPathUsed = dbFastPath;
            if (dbFastPath) {
                benchFastPathSkipReason = "";
            } else if (savedCleanSig == null) {
                benchFastPathSkipReason = "no_clean_sig";
            } else if (currentCleanSig == null) {
                benchFastPathSkipReason = "db_wal_or_missing";
            } else if (!savedCleanSig.equals(currentCleanSig)) {
                benchFastPathSkipReason = "sig_mismatch";
            } else if (!hasCachedToken) {
                benchFastPathSkipReason = "no_cached_token";
            } else if (hasCrashPlayback) {
                benchFastPathSkipReason = "crash_playback_snapshot";
            } else {
                benchFastPathSkipReason = "marker_clear_failed";
            }
            if (activeTrace != null) activeTrace.fastPath = dbFastPath;

            if (dbFastPath) {
                benchDbVerifyMs = 0L;
                benchApiKeyMs = 0L;
                benchPlaybackSyncMs = 0L;
            } else {
                long tDb = System.nanoTime();
                try {
                    // Check live process/port rather than State.STARTING so DB recovery truly runs when needed.
                    BackupRestoreManager.verifyAndHealJellyfinDatabase(effectiveCtx, true);
                } catch (Throwable t) {
                    Log.w(TAG, "Pre-flight database healing error: " + t.getMessage());
                }
                benchDbVerifyMs = elapsedMsSince(tDb);

                long tApi = System.nanoTime();
                try {
                    com.fishbowl.app.jellyfin.JellyfinApiClient.ensureLocalApiKeyIfStopped(effectiveCtx, null, true);
                } catch (Throwable t) {
                    Log.w(TAG, "Local API key pre-provisioning skipped: " + t.getMessage());
                }
                benchApiKeyMs = elapsedMsSince(tApi);

                long tSync = System.nanoTime();
                try {
                    com.fishbowl.app.jellyfin.PlaybackProgressSync.restoreCrashSnapshotsIntoDbLocked(effectiveCtx, null, true);
                    com.fishbowl.app.jellyfin.PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(effectiveCtx, null, true);
                } catch (Throwable t) {
                    Log.w(TAG, "Native playback progress pre-launch sync skipped: " + t.getMessage());
                }
                benchPlaybackSyncMs = elapsedMsSince(tSync);
            }
            if (activeTrace != null) activeTrace.dbCheckedNano = System.nanoTime();

            synchronized (this) {
                if (stopRequested || generation != launchGeneration.get()) return;
                appendLogLocked("DB fast-path: " + (dbFastPath ? "clean signature match (skipped redundant DB opens)"
                        : "full verification (" + benchFastPathSkipReason + ")"));
                appendLogLocked("dotnet: " + dotnetBin.getAbsolutePath());
                appendLogLocked("jellyfin.dll: " + jellyfinDll.getAbsolutePath());
                appendLogLocked("ffmpeg: " + ffmpegBin.getAbsolutePath());
                appendLogLocked("DATA_DIR: " + dataDir.getAbsolutePath());
            }

            final com.fishbowl.app.diagnostics.DiagnosticsOptimizer.RamHealthInfo launchRam = effectiveCtx != null
                    ? com.fishbowl.app.diagnostics.DiagnosticsOptimizer.getRamHealth(effectiveCtx) : null;
            int gcThreshold = launchRam != null
                    ? com.fishbowl.app.core.ServerResources.threshold(
                            launchRam.getTotalBytes(), launchRam.getAvailBytes(), launchRam.isLowMemory())
                    : 80;
            synchronized (this) {
                appendLogLocked("Automatic GC high memory threshold: " + gcThreshold + "%");
            }

            // §2: Direct ProcessBuilder, no shell invocation, explicit arguments.
            // Gate A (Phase 6): prefer nativeLibraryDir/libdotnethost.so + libhostfxr.so for API 29+ W^X compliance.
            java.util.List<String> jfArgs = java.util.Arrays.asList(
                    "--nonetchange",
                    "--ffmpeg", ffmpegBin.getAbsolutePath(),
                    "--datadir", dataDir.getAbsolutePath(),
                    "--configdir", configDir.getAbsolutePath(),
                    "--cachedir", cacheDir.getAbsolutePath(),
                    "--logdir", logDir.getAbsolutePath()
            );
            java.util.List<String> launchCmd = com.fishbowl.app.core.NativeExecutables.buildDotnetCommand(
                    nativeLibDir, prefixDir, jellyfinDll, jfArgs);
            synchronized (this) {
                appendLogLocked("Native exec mode: " + compat.getExecutionMode()
                        + " (hostfxr=" + (compat.getHostfxrVersion() != null ? compat.getHostfxrVersion() : "n/a")
                        + ", ffmpeg=" + ffmpegBin.getName() + ")");
            }
            ProcessBuilder pb = new ProcessBuilder(launchCmd);

            // §2: Set required environment variables every time
            Map<String, String> env = pb.environment();
            env.put("HOME", homeDir.getAbsolutePath());
            env.put("DOTNET_ROOT", new File(prefixDir, "lib/dotnet").getAbsolutePath());
            env.put("TMPDIR", tmpDir.getAbsolutePath());
            String existingPath = env.getOrDefault("PATH", "");
            env.put("PATH", new File(prefixDir, "lib/dotnet").getAbsolutePath()
                    + ":" + new File(prefixDir, "opt/jellyfin/bin").getAbsolutePath()
                    + ":" + new File(prefixDir, "bin").getAbsolutePath()
                    + (existingPath.isEmpty() ? "" : ":" + existingPath));

            // Phase 14: LD_LIBRARY_PATH must include $PREFIX/lib for native libs
            // (e_sqlite3.so, libSkiaSharp.so, etc.) and $PREFIX/opt/jellyfin/lib
            // for ffmpeg shared libraries (libavdevice, libavcodec, etc.)
            NativeRuntimeEnvironment.apply(env, prefixDir, false);
            JellyfinEncodingConfig.applyOptInEnv(effectiveCtx, env, prefixDir);

            // Export real Android interface addresses and LinkProperties DNS servers (no Termux paths).
            java.util.List<String> lanAddrs = NetworkUtils.getActiveInterfaceAddresses();
            if (!lanAddrs.isEmpty()) {
                env.put("FISHBOWL_LOCAL_ADDRESSES", String.join(",", lanAddrs));
            }
            java.util.List<String> dnsAddrs = NetworkUtils.getAndroidDnsServers(effectiveCtx);
            if (!dnsAddrs.isEmpty()) {
                env.put("FISHBOWL_DNS_SERVERS", String.join(",", dnsAddrs));
            }

            // SSL CA Certificate bundle for .NET SslStream outbound HTTPS connections (TMDb, OMDb, etc.)
            File certFile = new File(prefixDir, "etc/tls/cert.pem");
            if (certFile.exists()) {
                env.put("SSL_CERT_FILE", certFile.getAbsolutePath());
                env.put("SSL_CERT_DIR", certFile.getParentFile().getAbsolutePath());
            }
            File sslCnf = new File(prefixDir, "etc/tls/openssl.cnf");
            if (sslCnf.exists()) {
                env.put("OPENSSL_CONF", sslCnf.getAbsolutePath());
            } else {
                env.put("OPENSSL_CONF", "/dev/null");
            }
            env.putAll(com.fishbowl.app.core.ServerResources.startupDotnetEnv(gcThreshold, launchRam));

            // §2: Merge stdout+stderr to prevent blocked pipe
            pb.redirectErrorStream(true);

            if (!markerConsumed && savedCleanSig != null && !clearCleanDbSignature(effectiveCtx)) {
                throw new IllegalStateException("Cannot safely invalidate the clean-shutdown database marker");
            }
            long procStart = System.nanoTime();
            benchPrelaunchMs = startupRequestNano > 0L
                    ? Math.max(0L, (procStart - startupRequestNano) / 1_000_000L) : 0L;
            final Process process = pb.start();
            processLaunchedNano = System.nanoTime();
            if (activeTrace != null) activeTrace.processLaunchedNano = processLaunchedNano;
            benchProcessStartMs = elapsedMsSince(procStart);
            int observedPid = -1;
            try {
                java.lang.reflect.Field f = process.getClass().getDeclaredField("pid");
                f.setAccessible(true);
                long jfPid = f.getLong(process);
                if (jfPid > 0) {
                    observedPid = (int) jfPid;
                    android.os.Process.setThreadPriority((int) jfPid, android.os.Process.THREAD_PRIORITY_DEFAULT);
                }
            } catch (Throwable ignored) {}

            // §12: Clean up previous workers before creating new ones
            shutdownProcessWorkers();
            processWorkers = Executors.newFixedThreadPool(2);

            synchronized (this) {
                if (generation != launchGeneration.get() || stopRequested) {
                    com.fishbowl.app.core.AndroidCompat.destroyForcibly(process);
                    return;
                }
                jellyfinProcess = process;
                diagnosticProcessId = observedPid;
            }
            JSONObject launched = DiagnosticHistory.entry("jellyfin_launched");
            DiagnosticHistory.put(launched, "launchGeneration", generation);
            DiagnosticHistory.put(launched, "jellyfinPid", observedPid > 0 ? observedPid : null);
            DiagnosticHistory.put(launched, "gcHighMemoryPercent", gcThreshold);
            DiagnosticHistory.put(launched, "appInForeground", com.fishbowl.app.diagnostics.PerformanceSampler.isAppForeground());
            DiagnosticHistory.eventAsync(effectiveCtx, launched);

            readOutput(process, generation);
            monitorExit(process, generation, effectiveCtx);
            startHealthCheck(process, generation, "GC " + gcThreshold + "%");

        } catch (Exception e) {
            synchronized (this) {
                lastError = "Failed to start Jellyfin: " + e.getMessage();
                appendLogLocked("ERROR: " + lastError);
                setStateLocked(State.FAILED);
            }
            Log.e(TAG, "Failed to start Jellyfin process", e);
        }
    }

    // ── Output reader (§2: capture stdout+stderr safely) ───────────────────────

    private void readOutput(final Process process, final int processGen) {
        processWorkers.execute(() -> {
            try (BufferedReader reader =
                         new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    final String logLine = line;
                    synchronized (JellyfinController.this) {
                        appendLogLocked(logLine);
                        if (process == jellyfinProcess
                                && logLine.contains("Preparing the database for shutdown...")) {
                            internalRestartInGen = true;
                            JSONObject ir = DiagnosticHistory.entry("jellyfin_internal_restart");
                            DiagnosticHistory.put(ir, "launchGeneration", processGen);
                            DiagnosticHistory.put(ir, "serverPid", diagnosticProcessId > 0 ? diagnosticProcessId : null);
                            DiagnosticHistory.put(ir, "msFromLaunch", elapsedMsSince(processLaunchedNano));
                            DiagnosticHistory.eventAsync(appContext, ir);
                        }
                        if (process == jellyfinProcess && logLine.contains("Core startup complete")) {
                            long coreNano = System.nanoTime();
                            long msFromLaunch = elapsedMsSince(processLaunchedNano);
                            if (internalRestartInGen || coreCompleteReportedGen == processGen) {
                                JSONObject irc = DiagnosticHistory.entry("jellyfin_internal_restart_complete");
                                DiagnosticHistory.put(irc, "launchGeneration", processGen);
                                DiagnosticHistory.put(irc, "serverPid", diagnosticProcessId > 0 ? diagnosticProcessId : null);
                                DiagnosticHistory.put(irc, "msFromLaunch", msFromLaunch);
                                DiagnosticHistory.put(irc, "reason",
                                        internalRestartInGen ? "in_process_restart" : "duplicate_in_generation");
                                DiagnosticHistory.eventAsync(appContext, irc);
                            } else {
                                coreCompleteReportedGen = processGen;
                                StartupProfiler.Trace trace = activeTrace;
                                if (trace != null) trace.coreCompleteNano = coreNano;
                                JSONObject core = DiagnosticHistory.entry("startup_core_complete");
                                DiagnosticHistory.put(core, "launchGeneration", processGen);
                                DiagnosticHistory.put(core, "serverPid", diagnosticProcessId > 0 ? diagnosticProcessId : null);
                                DiagnosticHistory.put(core, "msFromLaunch", msFromLaunch);
                                DiagnosticHistory.put(core, "fastPath", benchFastPathUsed);
                                DiagnosticHistory.put(core, "recovery", autoRestartCount.get() > 0);
                                if (trace != null) {
                                    DiagnosticHistory.put(core, "startupKind", trace.startupKind());
                                    DiagnosticHistory.put(core, "totalFromRequestMs", trace.deltaMs(trace.startPressedNano, coreNano));
                                }
                                DiagnosticHistory.eventAsync(appContext, core);
                            }
                        }
                        if (process == jellyfinProcess && logLine.contains("SplashscreenPostScanTask")
                                && logLine.contains("completed after")) {
                            JSONObject splash = DiagnosticHistory.entry("splashscreen_post_scan");
                            java.util.regex.Matcher duration = java.util.regex.Pattern
                                    .compile("completed after (\\d+) minute\\(s\\) and (\\d+) seconds")
                                    .matcher(logLine);
                            if (duration.find()) {
                                DiagnosticHistory.put(splash, "durationSeconds",
                                        Long.parseLong(duration.group(1)) * 60 + Long.parseLong(duration.group(2)));
                            }
                            DiagnosticHistory.eventAsync(appContext, splash);
                        }
                        if (process == jellyfinProcess && logLine.contains("Scan Media Library")
                                && logLine.contains("Completed after")) {
                            JSONObject scan = DiagnosticHistory.entry("library_scan_completed");
                            // Persist only duration, never arbitrary log text.
                            java.util.regex.Matcher duration = java.util.regex.Pattern
                                    .compile("Completed after (\\d+) minute\\(s\\) and (\\d+) seconds")
                                    .matcher(logLine);
                            if (duration.find()) {
                                DiagnosticHistory.put(scan, "durationSeconds",
                                        Long.parseLong(duration.group(1)) * 60 + Long.parseLong(duration.group(2)));
                            }
                            DiagnosticHistory.eventAsync(appContext, scan);
                        }
                    }
                    if (BuildConfig.DEBUG) {
                        Log.d("JellyfinOut", logLine);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Jellyfin output reader ended: " + e.getMessage());
            }
        });
    }

    // ── Exit monitor (§1: crash detection & differentiation) ───────────────────

    private void monitorExit(final Process process, final int generation, final Context ctx) {
        processWorkers.execute(() -> {
            try {
                int exitCode = process.waitFor();
                // Pre-read disk/storage diagnostics outside synchronized lock to prevent lock contention.
                final boolean wasStopRequested;
                synchronized (JellyfinController.this) {
                    if (process != jellyfinProcess || generation != launchGeneration.get()) return; // stale
                    wasStopRequested = stopRequested;
                }
                long freeMb = wasStopRequested ? -1L : getAvailableInternalStorageMb();
                String diskLog = wasStopRequested ? "" : getDiskLogs().toLowerCase(Locale.ROOT);
                final boolean shouldRecover;
                final String killReason;
                final long killUptime;
                synchronized (JellyfinController.this) {
                    if (process != jellyfinProcess || generation != launchGeneration.get()) return; // stale
                    lastExitCode = exitCode;
                    jellyfinProcess = null;
                    cancelHealthCheckLocked();

                    long uptime = (serverStartTimeMs > 0) ? (System.currentTimeMillis() - serverStartTimeMs) / 1000 : 0;
                    killUptime = uptime;

                    if (stopRequested) {
                        shouldRecover = false;
                        if (exitCode == 137 || exitCode == 143) {
                            appendLogLocked("Jellyfin force-killed upon user stop request (exit " + exitCode + ")");
                            setStateLocked(State.STOPPED);
                            killReason = "Manual Force-Stop (destroyForcibly / exit " + exitCode + ")";
                        } else {
                            appendLogLocked("Jellyfin stopped normally (exit " + exitCode + ")");
                            setStateLocked(State.STOPPED);
                            killReason = "Manual Stop by User (exit " + exitCode + ")";
                        }
                    } else {
                        shouldRecover = true;
                        boolean diskFull = (freeMb >= 0L && freeMb < 50L);
                        if (diskLog.contains("database or disk is full") || diskLog.contains("sqlite_full")
                                || diskLog.contains("no space left") || diskLog.contains("not enough space")
                                || diskLog.contains("enospc")) {
                            diskFull = true;
                        }

                        if (diskFull) {
                            lastError = "STORAGE IS FULL — Device internal storage is full (" + freeMb + " MB free). SQLite database or disk is full.";
                            appendLogLocked("CRITICAL: " + lastError);
                            setStateLocked(State.FAILED);
                            killReason = "Storage Full (SQLite ENOSPC)";
                        } else if (exitCode == 137 || exitCode == 143) {
                            lastError = "PROCESS TERMINATED (exit " + exitCode + " - cause unconfirmed)";
                            appendLogLocked("ERROR: " + lastError);
                            setStateLocked(State.CRASHED);
                            killReason = "Unexpected signal-like exit; cause unconfirmed";
                        } else if (currentState == State.STARTING) {
                            lastError = "JELLYFIN FAILED TO START (exit " + exitCode + ")";
                            appendLogLocked("ERROR: " + lastError);
                            setStateLocked(State.FAILED);
                            killReason = "Startup Sequence Failure";
                        } else {
                            lastError = "JELLYFIN CRASHED (exit " + exitCode + ")";
                            appendLogLocked("ERROR: " + lastError);
                            setStateLocked(State.CRASHED);
                            killReason = "Process Crash";
                        }
                    }
                }
                recordKillEvent(ctx, killReason, exitCode, killUptime);

                // Clean up any orphaned FFmpeg transcode jobs left behind by unexpected termination.
                if (shouldRecover) {
                    try {
                        int orphans = com.fishbowl.app.process.ProcessPortHelper.cleanupOrphanJellyfinFfmpeg();
                        if (orphans > 0) {
                            synchronized (JellyfinController.this) {
                                appendLogLocked("Cleaned up " + orphans + " orphan FFmpeg process(es) after unexpected exit");
                            }
                        }
                    } catch (Throwable ignored) {}
                    dispatchCrashRecovery(generation, ctx);
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    // ── Health check (§3: sole RUNNING signal; stop polling once healthy) ──────

    private synchronized void startHealthCheck(final Process process, final int generation, final String memoryLabel) {
        cancelHealthCheckLocked();
        healthPollAttempt.set(0);
        listeningStartTimeMs = 0;
        healthCheckExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "JellyfinHealthPoller");
            t.setDaemon(true);
            return t;
        });
        final Context ctx = appContext;
        final ScheduledExecutorService poller = healthCheckExecutor;
        final Runnable[] tickHolder = new Runnable[1];
        tickHolder[0] = () -> {
            // Single lightweight probe per tick: TCP check first; only hit HTTP once port 8096 listens.
            boolean listening = isPortListening(8096, 100);
            long observedPortNano = listening ? System.nanoTime() : 0L;
            int httpCode = listening ? probeClientReadinessStatus() : -1;
            boolean ready = (httpCode == 200);
            int attempt = healthPollAttempt.incrementAndGet();
            boolean dispatchRecovery = false;
            boolean scheduleNext = false;
            long nextDelayMs = 120L;
            synchronized (JellyfinController.this) {
                if (process != jellyfinProcess || generation != launchGeneration.get() || stopRequested) return;
                if (listening && portFirstSeenNano == 0L) {
                    portFirstSeenNano = observedPortNano;
                    if (activeTrace != null) activeTrace.portListeningNano = observedPortNano;
                }
                if (httpCode > 0 && benchFirstHttpMs < 0L && processLaunchedNano > 0L) {
                    long firstNano = System.nanoTime();
                    benchFirstHttpMs = Math.max(0L, (firstNano - processLaunchedNano) / 1_000_000L);
                    if (activeTrace != null) activeTrace.firstHttpResponseNano = firstNano;
                }

                // 1. Process termination detection during startup sequence
                if (!com.fishbowl.app.core.AndroidCompat.isAlive(process)) {
                    int exitCode = -1;
                    try { exitCode = process.exitValue(); } catch (Throwable ignored) {}
                    lastExitCode = exitCode;
                    jellyfinProcess = null;
                    cancelHealthCheckLocked();
                    appendLogLocked("Jellyfin process terminated unexpectedly during startup (exit " + exitCode + ")");
                    if (exitCode == 137 || exitCode == 143) {
                        lastError = "PROCESS TERMINATED (exit " + exitCode + " - cause unconfirmed)";
                        setStateLocked(State.CRASHED);
                    } else {
                        lastError = "JELLYFIN FAILED TO START (exit " + exitCode + ")";
                        setStateLocked(State.FAILED);
                    }
                    if (JellyfinBootstrapper.rollbackPendingRuntimeIfAvailable(ctx)) {
                        appendLogLocked("Rolled back failed runtime update to previous working runtime.");
                        lastError = "NEW RUNTIME FAILED (exit " + exitCode + ") — rolled back to previous working runtime.";
                    }
                    recordStartupFailure(ctx, "process_exit_" + exitCode);
                    recordKillEvent(ctx, "Startup Sequence Process Exit", exitCode, 0);
                    dispatchRecovery = true;
                } else if (ready && currentState == State.STARTING) {
                    // 2. Genuine Client Readiness Confirmation:
                    // /health == Healthy + /System/Info/Public JSON + /Users/Public JSON array + /web/index.html 200 HTML.
                    long readyNano = System.nanoTime();
                    lastSuccessfulHealthCheckMs = System.currentTimeMillis();
                    runningSinceElapsedMs = android.os.SystemClock.elapsedRealtime();
                    scheduleSustainedUptimeResetLocked(generation, ctx);
                    startupProfiler.markReady(readyNano);
                    if (activeTrace != null) activeTrace.genuineReadyNano = readyNano;
                    appendLogLocked("Health=Healthy, PublicInfo, Users/Public & Web UI -> HTTP 200 - server is RUNNING (READY)");
                    setStateLocked(State.RUNNING);
                    // §3/§12: Stop polling once healthy — zero steady-state polling overhead
                    cancelHealthCheckLocked();
                    recordStartupBenchmark(memoryLabel, readyNano);
                    if (InstallJournal.getJournalFile(AppPaths.getFilesDir()).exists()) {
                        final Context verifyCtx = ctx;
                        new Thread(() -> {
                            if (JellyfinBootstrapper.confirmPendingRuntimeVerified(verifyCtx)) {
                                synchronized (JellyfinController.this) {
                                    appendLogLocked("Pending runtime upgrade verified & committed; previous backup removed.");
                                }
                            }
                        }, "RuntimeCommitConfirm").start();
                    }
                    return;
                } else if (currentState == State.STARTING) {
                    StartupStage previousStage = currentStage;
                    long sinceLaunch = elapsedMsSince(processLaunchedNano);
                    long sincePort = portFirstSeenNano > 0L ? elapsedMsSince(portFirstSeenNano) : 0L;
                    if (listening) {
                        if (listeningStartTimeMs == 0) {
                            listeningStartTimeMs = System.currentTimeMillis();
                        }
                        currentStage = StartupStage.CHECKING_READINESS;
                        // Only inspect disk logs when needed for timeout or periodic status output.
                        boolean logProgressing = (sincePort > HEALTH_RESPONSE_DEADLINE_MS || attempt % 25 == 0)
                                && isDiskLogActivelyProgressing();

                        // Bounded Health Response Deadline: Port listening but HTTP readiness unresponsive
                        if (sincePort > HEALTH_RESPONSE_DEADLINE_MS && !logProgressing) {
                            appendLogLocked("HEALTH TIMEOUT: Port 8096 listening but /health, /System/Info/Public, /Users/Public, and /web/index.html not ready for "
                                    + (sincePort / 1000) + "s. No active log writes. Server hung.");
                            cancelHealthCheckLocked();
                            com.fishbowl.app.core.AndroidCompat.destroyForcibly(process);
                            jellyfinProcess = null;
                            lastError = "SERVER UNRESPONSIVE (Health check timed out after " + (sincePort / 1000) + "s)";
                            if (JellyfinBootstrapper.rollbackPendingRuntimeIfAvailable(ctx)) {
                                appendLogLocked("Rolled back unresponsive runtime update to previous working runtime.");
                                lastError = "NEW RUNTIME UNRESPONSIVE — rolled back to previous working runtime.";
                            }
                            setStateLocked(State.FAILED);
                            recordStartupFailure(ctx, "health_timeout");
                            recordKillEvent(ctx, "HTTP Readiness Timeout (Hung Server)", -1, sincePort / 1000);
                            dispatchRecovery = true;
                        } else if (attempt % 25 == 0) {
                            appendLogLocked("Port 8096 listening — database migration & startup in progress ("
                                    + (sincePort / 1000) + "s, log active: " + logProgressing + ")...");
                        }
                    } else {
                        currentStage = StartupStage.WAITING_FOR_SERVER;
                        boolean logProgressing = sinceLaunch > MAX_STARTUP_DEADLINE_MS
                                && isDiskLogActivelyProgressing();

                        // Bounded Startup Deadline: Process did not open port within deadline
                        if (sinceLaunch > MAX_STARTUP_DEADLINE_MS && !logProgressing) {
                            appendLogLocked("STARTUP TIMEOUT: Jellyfin process did not open port 8096 within "
                                    + (sinceLaunch / 1000) + "s. No active log writes.");
                            cancelHealthCheckLocked();
                            com.fishbowl.app.core.AndroidCompat.destroyForcibly(process);
                            jellyfinProcess = null;
                            lastError = "STARTUP TIMEOUT (Process did not open port within 90s)";
                            if (JellyfinBootstrapper.rollbackPendingRuntimeIfAvailable(ctx)) {
                                appendLogLocked("Rolled back timed-out runtime update to previous working runtime.");
                                lastError = "NEW RUNTIME TIMED OUT — rolled back to previous working runtime.";
                            }
                            setStateLocked(State.FAILED);
                            recordStartupFailure(ctx, "startup_timeout");
                            recordKillEvent(ctx, "Startup Timeout (Port 8096 not opened)", -1, sinceLaunch / 1000);
                            dispatchRecovery = true;
                        }
                    }
                    if (!dispatchRecovery) {
                        scheduleNext = true;
                        nextDelayMs = StartupProfiler.nextPollDelayMs(listening, sinceLaunch, sincePort);
                        if (currentStage != previousStage || attempt % 25 == 0) {
                            notifyListeners();
                        }
                    }
                }
            }
            if (dispatchRecovery) {
                dispatchCrashRecovery(generation, ctx);
            } else if (scheduleNext && !poller.isShutdown()) {
                synchronized (JellyfinController.this) {
                    if (poller == healthCheckExecutor && generation == launchGeneration.get() && !stopRequested) {
                        try {
                            healthCheckFuture = poller.schedule(tickHolder[0], nextDelayMs, TimeUnit.MILLISECONDS);
                        } catch (Throwable ignored) {}
                    }
                }
            }
        };
        healthCheckFuture = poller.schedule(tickHolder[0], HEALTH_INITIAL_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    // ── Stop (§1: kills process tree including child FFmpeg) ───────────────────

    static boolean canCacheShutdown(boolean exitedBeforeTimeout, int exitCode, boolean portStillBound) {
        return exitedBeforeTimeout && exitCode == 0 && !portStillBound;
    }

    private void stopAndWait() {
        long stopBeginNs = System.nanoTime();
        Process process;
        synchronized (this) {
            stopRequested = true;
            launchGeneration.incrementAndGet();
            cancelPendingRecoveryLocked();
            stopStartTimeMs = System.currentTimeMillis();
            cancelHealthCheckLocked();
            process = jellyfinProcess;
            if (process == null || !com.fishbowl.app.core.AndroidCompat.isAlive(process)) {
                jellyfinProcess = null;
                shutdownProcessWorkers();
                boolean portOpen = isPortListening(8096, 150);
                if (portOpen) clearCleanDbSignature(appContext);
                if (portOpen && isHealthy()) {
                    try {
                        com.fishbowl.app.process.ProcessPortHelper.killProcessByPattern("jellyfin.dll");
                    } catch (Throwable ignored) {}
                }
                if (currentState != State.STOPPED) setStateLocked(State.STOPPED);
                return;
            }
            clearCleanDbSignature(appContext);
            appendLogLocked("STOPPING — requesting process termination");
            setStateLocked(State.STOPPING);
        }

        // §1: destroy() sends SIGTERM to the process group,
        // which terminates Jellyfin and its child FFmpeg processes
        process.destroy();

        boolean exited = false;
        long sigtermBeginNs = System.nanoTime();
        try {
            exited = com.fishbowl.app.core.AndroidCompat.waitFor(process, STOP_TIMEOUT_S, TimeUnit.SECONDS);
            if (!exited) {
                synchronized (this) { appendLogLocked("Process did not exit in time — force killing"); }
                com.fishbowl.app.core.AndroidCompat.destroyForcibly(process);
                com.fishbowl.app.core.AndroidCompat.waitFor(process, 3, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        long sigtermWaitMs = Math.max(0L, (System.nanoTime() - sigtermBeginNs) / 1_000_000L);

        boolean portStillBound;
        synchronized (this) {
            jellyfinProcess = null;
            shutdownProcessWorkers();
            portStillBound = isPortListening(8096, 150);
            appendLogLocked("Server stopped. Port 8096 released: " + !portStillBound);
            lastError = null;
            setStateLocked(State.STOPPED);
        }
        JSONObject stopEvent = DiagnosticHistory.entry("jellyfin_stop_requested");
        Integer observedExit = null;
        try { observedExit = process.exitValue(); } catch (IllegalThreadStateException ignored) {}
        BackupRestoreManager.autoBackupJellyfinDatabase(appContext);
        long orphanBeginNs = System.nanoTime();
        try {
            int orphans = com.fishbowl.app.process.ProcessPortHelper.cleanupOrphanJellyfinFfmpeg();
            if (orphans > 0) Log.i(TAG, "Cleaned up " + orphans + " orphan FFmpeg process(es) after stop");
        } catch (Throwable ignored) {}
        long orphanCleanupMs = Math.max(0L, (System.nanoTime() - orphanBeginNs) / 1_000_000L);
        long pruneMs = 0L;
        if (!portStillBound) {
            long pruneBeginNs = System.nanoTime();
            try {
                long freeBytes = getAvailableInternalStorageMb() * 1024L * 1024L;
                int removed = com.fishbowl.app.core.HostMaintenance.pruneSegmentsForStorage(
                        AppPaths.getHomeDir(), System.currentTimeMillis(), freeBytes);
                if (removed > 0) Log.i(TAG, "Pruned " + removed + " expired/excess transcode segment(s) after stop");
            } catch (Exception ex) {
                Log.w(TAG, "Post-stop transcode cleanup skipped", ex);
            }
            pruneMs = Math.max(0L, (System.nanoTime() - pruneBeginNs) / 1_000_000L);
        }
        long stopDurationMs = Math.max(0L, (System.nanoTime() - stopBeginNs) / 1_000_000L);
        DiagnosticHistory.put(stopEvent, "exitCode", observedExit);
        DiagnosticHistory.put(stopEvent, "durationMs", stopDurationMs);
        DiagnosticHistory.put(stopEvent, "sigtermWaitMs", sigtermWaitMs);
        DiagnosticHistory.put(stopEvent, "orphanCleanupMs", orphanCleanupMs);
        DiagnosticHistory.put(stopEvent, "pruneMs", pruneMs);
        DiagnosticHistory.put(stopEvent, "portReleased", !portStillBound);
        DiagnosticHistory.put(stopEvent, "appInForeground", com.fishbowl.app.diagnostics.PerformanceSampler.isAppForeground());
        DiagnosticHistory.put(stopEvent, "forceKillRequested", !exited);
        DiagnosticHistory.eventAsync(appContext, stopEvent);
        if (canCacheShutdown(exited, exited ? process.exitValue() : -1, portStillBound)) {
            recordCleanDbSignature(appContext);
        }
        startupProfiler.markStopped(System.nanoTime());
    }

    /** Wait until port 8096 is released before restart (fast 50ms backoff loop). */
    private void waitForPortRelease() {
        if (!isPortListening(8096, 80)) return;
        try {
            com.fishbowl.app.process.ProcessPortHelper.reclaimJellyfinPort();
        } catch (Throwable ignored) {}
        long deadline = System.currentTimeMillis() + PORT_RELEASE_TIMEOUT_S * 1000L;
        long sleepMs = 50L;
        while (System.currentTimeMillis() < deadline) {
            if (!isPortListening(8096, 80)) return;
            try { Thread.sleep(sleepMs); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); return;
            }
            sleepMs = Math.min(250L, sleepMs + 50L);
        }
        synchronized (this) { appendLogLocked("WARNING: port 8096 may still be in use"); }
    }

    // ── Crash recovery (serialized via command executor) ───────────────────────

    private void dispatchCrashRecovery(final int failedGeneration, final Context ctx) {
        executor.execute(() -> {
            synchronized (JellyfinController.this) {
                if (stopRequested || failedGeneration != launchGeneration.get()) {
                    return;
                }
                if (pendingRecoveryFuture != null && !pendingRecoveryFuture.isDone()) {
                    return;
                }
            }
            handleCrashRecovery(failedGeneration, ctx);
        });
    }

    private void cancelPendingRecoveryLocked() {
        if (pendingRecoveryFuture != null) {
            pendingRecoveryFuture.cancel(false);
            pendingRecoveryFuture = null;
        }
        if (sustainedUptimeResetFuture != null) {
            sustainedUptimeResetFuture.cancel(false);
            sustainedUptimeResetFuture = null;
        }
    }

    private void scheduleSustainedUptimeResetLocked(final int generation, final Context ctx) {
        if (sustainedUptimeResetFuture != null) {
            sustainedUptimeResetFuture.cancel(false);
        }
        final Context effectiveCtx = ctx != null ? ctx.getApplicationContext() : appContext;
        sustainedUptimeResetFuture = recoveryScheduler.schedule(() -> {
            synchronized (JellyfinController.this) {
                if (stopRequested || currentState != State.RUNNING || generation != launchGeneration.get()) {
                    return;
                }
                long elapsed = runningSinceElapsedMs > 0L
                        ? android.os.SystemClock.elapsedRealtime() - runningSinceElapsedMs : 0L;
                if (com.fishbowl.app.core.CrashLoopGuard.shouldResetOnSustainedUptime(
                        elapsed, com.fishbowl.app.core.CrashLoopGuard.DEFAULT_SUSTAINED_UPTIME_RESET_MS)) {
                    autoRestartCount.set(0);
                    com.fishbowl.app.core.CrashLoopGuard.clear(effectiveCtx);
                }
                sustainedUptimeResetFuture = null;
            }
        }, com.fishbowl.app.core.CrashLoopGuard.DEFAULT_SUSTAINED_UPTIME_RESET_MS, TimeUnit.MILLISECONDS);
    }

    public void enterCrashLoopForExternalGuard(Context ctx, String reason) {
        setContext(ctx);
        synchronized (this) {
            launchGeneration.incrementAndGet();
            cancelPendingRecoveryLocked();
            runningSinceElapsedMs = 0L;
            lastError = (reason != null && !reason.isEmpty())
                    ? reason
                    : "CRASH LOOP DETECTED — repeated unexpected restarts. Auto-restart disabled.";
            appendLogLocked("ERROR: " + lastError);
            setStateLocked(State.CRASH_LOOP);
        }
    }

    void setRecoveryBaseDelayMsForTest(long delayMs) {
        this.recoveryBaseDelayMs = Math.max(0L, delayMs);
    }

    int getLaunchGenerationForTest() {
        return launchGeneration.get();
    }

    void dispatchCrashRecoveryForTest(Context ctx) {
        dispatchCrashRecovery(launchGeneration.get(), ctx);
    }

    boolean hasPendingRecoveryForTest() {
        synchronized (this) {
            return pendingRecoveryFuture != null && !pendingRecoveryFuture.isDone();
        }
    }

    public static boolean shouldAttemptLastResortDbHeal(boolean dbExists, boolean dbHealthy) {
        return !dbExists || !dbHealthy;
    }

    private void handleCrashRecovery(final int failedGeneration, final Context ctx) {
        try {
            int orphans = com.fishbowl.app.process.ProcessPortHelper.cleanupOrphanJellyfinFfmpeg();
            if (orphans > 0) {
                synchronized (this) {
                    appendLogLocked("Crash recovery cleaned " + orphans + " orphan FFmpeg process(es)");
                }
            }
        } catch (Throwable ignored) {}
        if (getAvailableInternalStorageMb() < 50 || (lastError != null && lastError.contains("STORAGE IS FULL"))) {
            synchronized (this) {
                if (stopRequested || failedGeneration != launchGeneration.get()) return;
                appendLogLocked("Halting auto-restart loop: Storage is full (" + getAvailableInternalStorageMb() + " MB free). Please clear cache or free device space.");
                setStateLocked(State.FAILED);
            }
            return;
        }

        // Automatic SQLite database health check & healing during crash recovery
        try {
            File dbFile = new File(AppPaths.getHomeDir(), ".local/share/jellyfin/data/jellyfin.db");
            if (dbFile.exists() && !BackupRestoreManager.isDatabaseHealthy(dbFile)) {
                synchronized (this) {
                    if (stopRequested || failedGeneration != launchGeneration.get()) return;
                    appendLogLocked("Detected corrupted SQLite database or torn WAL log. Auto-healing before restart...");
                }
                boolean healed = BackupRestoreManager.verifyAndHealJellyfinDatabase(ctx != null ? ctx : appContext);
                if (healed) {
                    synchronized (this) {
                        appendLogLocked("Database auto-healed successfully. Resetting crash counter.");
                    }
                    autoRestartCount.set(0);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Database recovery error during crash handling: " + t.getMessage());
        }

        synchronized (this) {
            if (stopRequested || failedGeneration != launchGeneration.get()) return;
        }

        int attempt = autoRestartCount.incrementAndGet();
        final String crashCat;
        final String crashDetail;
        synchronized (this) {
            int ec = lastExitCode != null ? lastExitCode : -1;
            crashCat = (ec == 137 || ec == 143) ? "jellyfin_signal" : "jellyfin_crash";
            crashDetail = (lastError != null && !lastError.isEmpty() ? lastError : ("Jellyfin exit " + ec));
        }
        com.fishbowl.app.core.CrashLoopGuard.Decision guard =
                com.fishbowl.app.core.CrashLoopGuard.recordUnexpectedRestart(
                        ctx != null ? ctx : appContext, System.currentTimeMillis(), recoveryBaseDelayMs,
                        crashCat, crashDetail, lastExitCode != null ? lastExitCode : -1, -1);
        int effectiveAttempt = Math.max(attempt, guard.attemptsInWindow);
        if (attempt > MAX_AUTO_RESTARTS || !guard.allowRestart) {
            // Only attempt last-resort DB healing when the database is actually missing or corrupted.
            // Previously verifyAndHealJellyfinDatabase() returned true on healthy databases, which
            // cleared CrashLoopGuard and bypassed CRASH_LOOP completely (infinite restart loop).
            try {
                File dbFile = new File(AppPaths.getHomeDir(), ".local/share/jellyfin/data/jellyfin.db");
                boolean dbNeedsRepair = shouldAttemptLastResortDbHeal(
                        dbFile.exists(), dbFile.exists() && BackupRestoreManager.isDatabaseHealthy(dbFile));
                if (dbNeedsRepair) {
                    boolean healed = BackupRestoreManager.verifyAndHealJellyfinDatabase(ctx != null ? ctx : appContext);
                    if (healed) {
                        synchronized (this) {
                            if (stopRequested || failedGeneration != launchGeneration.get()) return;
                            appendLogLocked("Last-resort database healing succeeded. Retrying server launch...");
                        }
                        autoRestartCount.set(0);
                        com.fishbowl.app.core.CrashLoopGuard.clear(ctx != null ? ctx : appContext);
                        launchServer(ctx);
                        return;
                    }
                }
            } catch (Throwable ignored) {}

            synchronized (this) {
                if (stopRequested || failedGeneration != launchGeneration.get()) return;
                lastError = "CRASH LOOP DETECTED: " + effectiveAttempt
                        + " unexpected restarts within 10 min (last: " + crashDetail + "). Auto-restart disabled.";
                appendLogLocked("ERROR: " + lastError);
                setStateLocked(State.CRASH_LOOP);
            }
            return;
        }

        final long delayMs = com.fishbowl.app.core.CrashLoopGuard.backoffDelayMs(
                effectiveAttempt, recoveryBaseDelayMs,
                com.fishbowl.app.core.CrashLoopGuard.DEFAULT_MAX_DELAY_MS);
        synchronized (this) {
            if (stopRequested || failedGeneration != launchGeneration.get()) return;
            cancelPendingRecoveryLocked();
            JSONObject retry = DiagnosticHistory.entry("jellyfin_auto_restart_scheduled");
            DiagnosticHistory.put(retry, "attempt", effectiveAttempt);
            DiagnosticHistory.put(retry, "delayMs", delayMs);
            DiagnosticHistory.put(retry, "windowAttempts", guard.attemptsInWindow);
            DiagnosticHistory.eventAsync(ctx != null ? ctx : appContext, retry);
            appendLogLocked("Auto-restart attempt " + effectiveAttempt + "/" + MAX_AUTO_RESTARTS + " (scheduled in " + (delayMs / 1000) + "s)");
            pendingRecoveryFuture = recoveryScheduler.schedule(() -> executor.execute(() -> {
                synchronized (JellyfinController.this) {
                    if (stopRequested || failedGeneration != launchGeneration.get()) {
                        return;
                    }
                    pendingRecoveryFuture = null;
                }
                launchServer(ctx);
            }), delayMs, TimeUnit.MILLISECONDS);
        }
    }

    // ── Port conflict detection ────────────────────────────────────────────────

    private boolean isPortOccupied() {
        if (jellyfinProcess != null && com.fishbowl.app.core.AndroidCompat.isAlive(jellyfinProcess)) {
            return false;
        }
        if (isReady()) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", 8096), 500);
            return true; // Connection succeeded, another application is holding port 8096
        } catch (Exception e) {
            return false; // Port is available
        }
    }

    public boolean isPortListening(int port) {
        return isPortListening(port, 250);
    }

    public boolean isPortListening(int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isReady() {
        return probeClientReadinessStatus() == 200;
    }

    /**
     * Client-connectable readiness gate to avoid premature RUNNING / "Server Unavailable":
     *  1) /health must return 200 with "Healthy" (rejects SetupServer "Degraded" and Main 503).
     *  2) /System/Info/Public must return 200 JSON with jellyfin, id, and version.
     *  3) /Users/Public must return 200 JSON array (confirms API pipeline is past startup 503 gate).
     * Returns -1 when unreachable, 503 when loading/degraded, 202 when incomplete, or 200 when ready.
     */
    private int probeClientReadinessStatus() {
        HttpResponse health = httpGetShort("http://127.0.0.1:8096/health", 800, 800, 4096);
        if (health.code < 0) return -1;
        if (health.code != 200) return health.code;
        if (!StartupProfiler.isHealthyBody(health.body)) {
            return 503; // SetupServer reports "Degraded" before Main is ready.
        }
        HttpResponse pub = httpGetShort("http://127.0.0.1:8096/System/Info/Public", 1000, 1200, 16384);
        if (pub.code < 0) return -1;
        if (pub.code != 200) return pub.code;
        if (!StartupProfiler.isValidPublicInfoJson(pub.contentType, pub.body)) {
            return 202;
        }
        HttpResponse users = httpGetShort("http://127.0.0.1:8096/Users/Public", 1000, 1200, 65536);
        if (users.code < 0) return -1;
        if (users.code != 200) return users.code;
        if (!StartupProfiler.isValidUsersPublicJson(users.contentType, users.body)) {
            return 202;
        }
        HttpResponse web = httpGetShort("http://127.0.0.1:8096/web/index.html", 1000, 1200, 8192);
        if (web.code < 0) return -1;
        if (web.code != 200) return web.code;
        if (!StartupProfiler.isValidWebIndexHtml(web.contentType, web.body)) {
            return 202;
        }
        return 200;
    }

    private static final class HttpResponse {
        final int code;
        final String contentType;
        final String body;
        HttpResponse(int code, String contentType, String body) {
            this.code = code; this.contentType = contentType; this.body = body;
        }
    }

    private static HttpResponse httpGetShort(String url, int connectTimeoutMs, int readTimeoutMs, int maxChars) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            String contentType = conn.getContentType();
            StringBuilder sb = new StringBuilder();
            if (code == 200) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                    char[] buf = new char[1024];
                    int total = 0;
                    int n;
                    while ((n = reader.read(buf)) != -1 && total < maxChars) {
                        sb.append(buf, 0, n);
                        total += n;
                    }
                }
            }
            return new HttpResponse(code, contentType, sb.toString());
        } catch (Exception e) {
            return new HttpResponse(-1, null, "");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ── Health check ───────────────────────────────────────────────────────────

    public boolean isHealthy() {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:8096/health").openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() == 200) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                    String line = reader.readLine();
                    return line != null && line.contains("Healthy");
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Read the latest Jellyfin server log file directly from disk ($DATA_DIR/log).
     * Provides immediate visibility into database migrations, SQLite errors, and startup details.
     */
    public synchronized String getDiskLogs() {
        File dataDir = getProgramDataDir();
        File logDir = new File(dataDir, "log");
        if (!logDir.exists() || !logDir.isDirectory()) return "";
        // Prioritize official Jellyfin server log files (log_YYYYMMDD.log)
        File[] files = logDir.listFiles((dir, name) -> name.startsWith("log_") && name.endsWith(".log"));
        if (files == null || files.length == 0) {
            // Fall back to server logs excluding FFmpeg transcode artifacts
            files = logDir.listFiles((dir, name) -> name.endsWith(".log") && !name.startsWith("FFmpeg") && !name.startsWith("JellyfinEnhanced"));
        }
        if (files == null || files.length == 0) {
            files = logDir.listFiles((dir, name) -> name.endsWith(".log"));
        }
        if (files == null || files.length == 0) return "";
        File latest = files[0];
        for (File f : files) {
            if (f.lastModified() > latest.lastModified()) {
                latest = f;
            }
        }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(latest, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - 131072);
            raf.seek(start);
            byte[] bytes = new byte[(int) (len - start)];
            raf.readFully(bytes);
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return "Error reading disk log: " + e.getMessage();
        }
    }

    // ── Resource cleanup (§12) ─────────────────────────────────────────────────

    private void cancelHealthCheckLocked() {
        if (healthCheckFuture != null) {
            healthCheckFuture.cancel(false);
            healthCheckFuture = null;
        }
        if (healthCheckExecutor != null) {
            healthCheckExecutor.shutdownNow();
            healthCheckExecutor = null;
        }
    }

    private void shutdownProcessWorkers() {
        if (processWorkers != null) {
            processWorkers.shutdownNow();
            processWorkers = null;
        }
    }

    // ── Logging (§9) ───────────────────────────────────────────────────────────

    public synchronized void appendLog(String message) {
        appendLogLocked(message);
    }

    private void appendLogLocked(String message) {
        if (BuildConfig.DEBUG) {
            Log.i(TAG, message);
        } else {
            String quickLower = message != null ? message.toLowerCase(Locale.ROOT) : "";
            if (quickLower.startsWith("error:") || quickLower.startsWith("critical:")
                    || quickLower.startsWith("health timeout:") || quickLower.startsWith("startup timeout:")
                    || quickLower.contains("[ftl]") || quickLower.contains("[fatal]")) {
                Log.w(TAG, "Server lifecycle error recorded (inspect in-app logs)");
            }
        }
        String ts = sdf.format(new Date());
        String entry = ts + "  " + message;

        // Keep a separate bounded error tail when normal live lines scroll past.
        String lower = message.toLowerCase(Locale.ROOT);
        if (lower.contains("[err]") || lower.contains("[error]") || lower.contains("[ftl]")
                || lower.contains("[fatal]") || lower.contains("exception") || lower.contains("error:")
                || lower.contains("sqlite_full") || lower.contains("database or disk is full")
                || lower.contains("no space left") || lower.contains("not enough space")
                || lower.contains("fail")) {
            preservedErrorLogs.add(entry);
        }

        // Bounded recent tail; Jellyfin continues writing its own disk logs.
        liveLines.add(entry);

        notifyLogListeners();
    }

    private void notifyLogListeners() {
        for (LogListener l : logListeners) l.onLogAppended();
    }

    private void setStateLocked(State state) {
        currentState = state;
        switch (state) {
            case INITIALIZING:
                currentStage = StartupStage.STARTING_RUNTIME;
                break;
            case STARTING:
                currentStage = StartupStage.LAUNCHING_SERVER;
                break;
            case RUNNING:
                currentStage = StartupStage.READY;
                if (serverStartTimeMs == 0) {
                    serverStartTimeMs = System.currentTimeMillis();
                }
                break;
            case FAILED:
            case CRASHED:
            case CRASH_LOOP:
                currentStage = StartupStage.FAILED;
                serverStartTimeMs = 0;
                break;
            case STOPPED:
            case STOPPING:
            default:
                currentStage = StartupStage.NONE;
                serverStartTimeMs = 0;
                break;
        }
        Log.i(TAG, "State → " + state + " (Stage: " + currentStage + ")");
        notifyListeners();
        Context ctx = appContext;
        if (ctx != null) {
            try {
                com.fishbowl.app.widget.FishbowlWidgetProvider.updateAllWidgets(ctx);
            } catch (Throwable ignored) {}
        }
    }

    private void notifyListeners() {
        for (Listener l : listeners) l.onServerChanged(currentState);
    }

    private void notifyBootstrapProgress(String message, int percent) {
        for (Listener l : listeners) {
            try {
                l.onBootstrapProgress(message, percent);
            } catch (Throwable ignored) {}
        }
    }
}
