package com.fishbowl.app.diagnostics;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.util.AtomicFile;
import android.util.Log;

import com.fishbowl.app.BuildConfig;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * App-private bounded diagnostic rings; no media names, client addresses, tokens or raw logs.
 * Writes occur off the main thread. Separate rings prevent frequent samples evicting crashes.
 */
public final class DiagnosticHistory {
    private static final String TAG = "DiagnosticHistory";
    private static final Object LOCK = new Object();
    private static final long CORE_INIT_ANOMALY_MS = 120_000L;
    private static final java.util.Map<String, CachedRing> RING_CACHE = new java.util.HashMap<>();
    private static final java.util.Map<String, CachedObj> OBJ_CACHE = new java.util.HashMap<>();
    private static final ExecutorService EVENTS = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FishbowlDiagnosticEvents");
        t.setDaemon(true);
        return t;
    });

    private static final class CachedRing {
        final JSONArray data;
        final long lastModified;
        final long length;
        CachedRing(JSONArray data, long lastModified, long length) {
            this.data = data;
            this.lastModified = lastModified;
            this.length = length;
        }
    }

    private static final class CachedObj {
        final JSONObject data;
        final long lastModified;
        final long length;
        CachedObj(JSONObject data, long lastModified, long length) {
            this.data = data;
            this.lastModified = lastModified;
            this.length = length;
        }
    }

    /** Releases cached parsed diagnostic JSON trees when the UI is hidden or under RAM pressure. */
    public static void trimMemoryCaches() {
        synchronized (LOCK) {
            RING_CACHE.clear();
            OBJ_CACHE.clear();
        }
    }

    private DiagnosticHistory() {}

    public static JSONObject entry(String type) {
        JSONObject item = new JSONObject();
        put(item, "type", type);
        put(item, "timeMs", System.currentTimeMillis());
        put(item, "appVersion", BuildConfig.VERSION_NAME);
        put(item, "appVersionCode", BuildConfig.VERSION_CODE);
        put(item, "buildType", BuildConfig.BUILD_TYPE);
        put(item, "appPid", Process.myPid());
        return item;
    }

    public static void put(JSONObject item, String name, Object value) {
        try { item.put(name, value == null ? JSONObject.NULL : value); }
        catch (Exception ignored) {}
    }

    private static AtomicFile file(Context context, String ring) {
        File dir = new File(context.getNoBackupFilesDir(), "diagnostics");
        if (!dir.isDirectory()) dir.mkdirs();
        return new AtomicFile(new File(dir, ring + ".json"));
    }

    private static JSONArray read(AtomicFile file) throws Exception {
        try {
            File base = file.getBaseFile();
            String key = base.getAbsolutePath();
            boolean exists = base.exists();
            if (!exists && !new File(base.getPath() + ".bak").exists()) {
                RING_CACHE.remove(key);
                return new JSONArray();
            }
            long mod = exists ? base.lastModified() : -1L;
            long len = exists ? base.length() : -1L;
            if (exists) {
                CachedRing cached = RING_CACHE.get(key);
                if (cached != null && cached.lastModified == mod && cached.length == len) {
                    return cached.data;
                }
            }
            JSONArray parsed = new JSONArray(new String(file.readFully(), StandardCharsets.UTF_8));
            if (base.exists()) {
                RING_CACHE.put(key, new CachedRing(parsed, base.lastModified(), base.length()));
            }
            return parsed;
        } catch (java.io.FileNotFoundException e) {
            return new JSONArray();
        }
    }

    static JSONArray appendBounded(JSONArray previous, JSONObject item, int limit) {
        JSONArray next = new JSONArray();
        for (int i = Math.max(0, previous.length() - limit + 1); i < previous.length(); i++) {
            next.put(previous.opt(i));
        }
        next.put(item);
        return next;
    }

    private static boolean append(Context context, String ring, int limit, JSONObject item) {
        if (context == null) return false;
        synchronized (LOCK) {
            AtomicFile target = null;
            FileOutputStream stream = null;
            try {
                target = file(context, ring);
                JSONArray previous = read(target);
                String key = item.optString("dedupKey");
                if (!key.isEmpty()) {
                    for (int i = 0; i < previous.length(); i++) {
                        JSONObject existing = previous.optJSONObject(i);
                        if (existing != null && key.equals(existing.optString("dedupKey"))) return true;
                    }
                }
                JSONArray next = appendBounded(previous, item, limit);
                stream = target.startWrite();
                stream.write(next.toString().getBytes(StandardCharsets.UTF_8));
                target.finishWrite(stream);
                File base = target.getBaseFile();
                RING_CACHE.put(base.getAbsolutePath(), new CachedRing(next, base.lastModified(), base.length()));
                return true;
            } catch (Exception e) {
                if (stream != null && target != null) target.failWrite(stream);
                Log.w(TAG, "Could not persist " + ring, e);
                return false;
            }
        }
    }

    private static final int LIMIT_EVENTS = 500;
    private static final int LIMIT_SAMPLES = 1440;
    private static final int LIMIT_BENCHMARKS = 160;
    private static final int LIMIT_REPORTS = 120;

    private static JSONObject readObject(AtomicFile file) {
        try {
            File base = file.getBaseFile();
            String key = base.getAbsolutePath();
            boolean exists = base.exists();
            if (!exists && !new File(base.getPath() + ".bak").exists()) {
                OBJ_CACHE.remove(key);
                return new JSONObject();
            }
            long mod = exists ? base.lastModified() : -1L;
            long len = exists ? base.length() : -1L;
            if (exists) {
                CachedObj cached = OBJ_CACHE.get(key);
                if (cached != null && cached.lastModified == mod && cached.length == len) {
                    return cached.data;
                }
            }
            JSONObject parsed = new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
            if (base.exists()) {
                OBJ_CACHE.put(key, new CachedObj(parsed, base.lastModified(), base.length()));
            }
            return parsed;
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    private static void writeObjectLocked(AtomicFile target, JSONObject obj) {
        FileOutputStream stream = null;
        try {
            stream = target.startWrite();
            stream.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            target.finishWrite(stream);
            File base = target.getBaseFile();
            OBJ_CACHE.put(base.getAbsolutePath(), new CachedObj(obj, base.lastModified(), base.length()));
        } catch (Exception e) {
            if (stream != null) target.failWrite(stream);
            Log.w(TAG, "Could not persist baselines", e);
        }
    }

    private static JSONObject syncBaselinesLocked(Context context, JSONArray events, JSONArray samples,
                                                  JSONArray reports, JSONArray benchmarks) {
        AtomicFile target = file(context, "baselines");
        JSONObject base = readObject(target);
        boolean changed = seedBaselines(base, events, samples, reports, benchmarks);
        if (changed) writeObjectLocked(target, base);
        return base;
    }

    static boolean seedBaselines(JSONObject base, JSONArray events, JSONArray samples,
                                 JSONArray reports, JSONArray benchmarks) {
        if (base == null) return false;
        boolean changed = false;
        if (events != null) {
            for (int i = 0; i < events.length(); i++) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) continue;
                String t = e.optString("type", "");
                if ("startup_http_ready".equals(t) && !base.has("firstStartupHttp")) {
                    put(base, "firstStartupHttp", e);
                    changed = true;
                } else if ("startup_core_complete".equals(t) && !base.has("firstStartupCore")) {
                    put(base, "firstStartupCore", e);
                    changed = true;
                } else if ("library_scan_completed".equals(t) && !base.has("firstLibraryScan")) {
                    put(base, "firstLibraryScan", e);
                    changed = true;
                } else if ("splashscreen_post_scan".equals(t) && !base.has("firstSplashScan")) {
                    put(base, "firstSplashScan", e);
                    changed = true;
                }
            }
        }
        if (samples != null && !base.has("firstIdleSample")) {
            for (int i = 0; i < samples.length(); i++) {
                JSONObject s = samples.optJSONObject(i);
                if (s != null && s.optInt("sessionCount", -1) == 0) {
                    put(base, "firstIdleSample", s);
                    changed = true;
                    break;
                }
            }
        }
        if (reports != null && reports.length() > 0 && !base.has("firstMovieReport")) {
            JSONObject first = reports.optJSONObject(0);
            if (first != null) {
                put(base, "firstMovieReport", first);
                changed = true;
            }
        }
        if (benchmarks != null) {
            JSONObject firstByCodec = base.optJSONObject("firstBenchmarks");
            if (firstByCodec == null) firstByCodec = new JSONObject();
            boolean benchChanged = false;
            for (int i = 0; i < benchmarks.length(); i++) {
                JSONObject b = benchmarks.optJSONObject(i);
                if (b == null || !"completed".equals(b.optString("status"))) continue;
                String type = b.optString("type", "");
                if ("codec_inventory".equals(type) || "decode_fixture".equals(type) || "idle_snapshot".equals(type)) continue;
                String key = nonEmpty(b, "backend", "type") + " · "
                        + nonEmpty(b, "encoder", "decoder", "codec", "sourceCodec");
                if (!firstByCodec.has(key)) {
                    put(firstByCodec, key, b);
                    benchChanged = true;
                }
            }
            if (benchChanged) {
                put(base, "firstBenchmarks", firstByCodec);
                changed = true;
            }
        }
        return changed;
    }

    private static void maybeCaptureBaselineLocked(Context context, String ring, JSONObject item) {
        if (item == null) return;
        AtomicFile target = file(context, "baselines");
        JSONObject base = readObject(target);
        boolean changed = false;
        if ("events".equals(ring)) {
            JSONArray one = new JSONArray().put(item);
            changed = seedBaselines(base, one, null, null, null);
        } else if ("samples".equals(ring)) {
            JSONArray one = new JSONArray().put(item);
            changed = seedBaselines(base, null, one, null, null);
        } else if ("reports".equals(ring)) {
            JSONArray one = new JSONArray().put(item);
            changed = seedBaselines(base, null, null, one, null);
        } else if ("benchmarks".equals(ring)) {
            JSONArray one = new JSONArray().put(item);
            changed = seedBaselines(base, null, null, null, one);
        }
        if (changed) writeObjectLocked(target, base);
    }

    private static final String PREF_LIFETIME_COUNTERS = "diagnostic_lifetime_counters";

    /**
     * Classifies an Android ApplicationExitInfo importance value so harmless cached UI evictions
     * (`importance >= 300`, server stopped) are never conflated with genuine server LMK kills
     * (`importance <= 230`, foreground service / visible host).
     */
    public static boolean isServerForegroundImportance(int importance) {
        return importance > 0 && importance <= 230;
    }

    private static void bumpLifetimeCounter(Context context, String key) {
        if (context == null || key == null || key.isEmpty()) return;
        synchronized (LOCK) {
            try {
                android.content.SharedPreferences p =
                        context.getSharedPreferences(PREF_LIFETIME_COUNTERS, Context.MODE_PRIVATE);
                p.edit().putLong(key, p.getLong(key, 0L) + 1L).apply();
            } catch (RuntimeException ignored) {}
        }
    }

    private static long getLifetimeCounter(Context context, String key) {
        if (context == null || key == null || key.isEmpty()) return 0L;
        try {
            return context.getSharedPreferences(PREF_LIFETIME_COUNTERS, Context.MODE_PRIVATE)
                    .getLong(key, 0L);
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }

    private static int countUniqueMediaTitles(JSONArray reports) {
        if (reports == null || reports.length() == 0) return 0;
        java.util.Set<String> titles = new java.util.HashSet<>();
        for (int i = 0; i < reports.length(); i++) {
            JSONObject r = reports.optJSONObject(i);
            if (r == null) continue;
            String t = nonEmpty(r, "mediaTitle", "mediaType").trim().toLowerCase(java.util.Locale.US);
            if (!t.isEmpty()) titles.add(t);
        }
        return titles.size();
    }

    public static void event(Context context, JSONObject item) {
        if (append(context, "events", LIMIT_EVENTS, item)) {
            String type = item != null ? item.optString("type", "") : "";
            if ("startup_http_ready".equals(type)) bumpLifetimeCounter(context, "starts");
            else if ("jellyfin_auto_restart_scheduled".equals(type)
                    || "sticky_service_recreated".equals(type)
                    || "jellyfin_internal_restart".equals(type)
                    || "restart_scheduled".equals(type)
                    || "native_exit_unexpected".equals(type)) {
                bumpLifetimeCounter(context, "restarts");
            }
            synchronized (LOCK) { maybeCaptureBaselineLocked(context, "events", item); }
        }
    }
    public static void eventUpsert(Context context, String idKey, JSONObject item) {
        if (upsert(context, "events", LIMIT_EVENTS, idKey, item)) {
            synchronized (LOCK) { maybeCaptureBaselineLocked(context, "events", item); }
        }
    }
    public static void sample(Context context, JSONObject item) {
        if (append(context, "samples", LIMIT_SAMPLES, item)) {
            synchronized (LOCK) { maybeCaptureBaselineLocked(context, "samples", item); }
        }
    }
    public static void benchmark(Context context, JSONObject item) {
        if (append(context, "benchmarks", LIMIT_BENCHMARKS, item)) {
            synchronized (LOCK) { maybeCaptureBaselineLocked(context, "benchmarks", item); }
        }
    }
    public static void playbackReport(Context context, JSONObject item) {
        if (upsert(context, "reports", LIMIT_REPORTS, "reportId", item)) {
            synchronized (LOCK) { maybeCaptureBaselineLocked(context, "reports", item); }
        }
    }

    private static boolean upsert(Context context, String ring, int limit, String idKey, JSONObject item) {
        if (context == null || item == null) return false;
        synchronized (LOCK) {
            AtomicFile target = null;
            FileOutputStream stream = null;
            try {
                target = file(context, ring);
                JSONArray previous = read(target);
                String id = item.optString(idKey, "");
                JSONArray next = new JSONArray();
                boolean replaced = false;
                int start = Math.max(0, previous.length() - limit);
                for (int i = start; i < previous.length(); i++) {
                    JSONObject existing = previous.optJSONObject(i);
                    if (existing != null && !id.isEmpty() && id.equals(existing.optString(idKey, ""))) {
                        next.put(item);
                        replaced = true;
                    } else if (existing != null) {
                        next.put(existing);
                    }
                }
                if (!replaced) {
                    next = appendBounded(previous, item, limit);
                }
                stream = target.startWrite();
                stream.write(next.toString().getBytes(StandardCharsets.UTF_8));
                target.finishWrite(stream);
                File base = target.getBaseFile();
                RING_CACHE.put(base.getAbsolutePath(), new CachedRing(next, base.lastModified(), base.length()));
                return true;
            } catch (Exception e) {
                if (stream != null && target != null) target.failWrite(stream);
                Log.w(TAG, "Could not persist " + ring, e);
                return false;
            }
        }
    }

    private static final String PREF_DIAG_CONFIG = "fishbowl_diagnostics";
    private static final String KEY_AUTO_BENCH = "auto_bench_enabled";
    private static final String KEY_AUTO_SUITE_BUILD = "auto_suite_completed_build";

    public static boolean isAutoBenchEnabled(Context context) {
        if (context == null) return true;
        return context.getSharedPreferences(PREF_DIAG_CONFIG, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_BENCH, true);
    }

    public static void setAutoBenchEnabled(Context context, boolean enabled) {
        if (context == null) return;
        context.getSharedPreferences(PREF_DIAG_CONFIG, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_BENCH, enabled).apply();
    }

    private static String currentBuildId() {
        return BuildConfig.VERSION_CODE + ":" + BuildConfig.VERSION_NAME + ":" + BuildConfig.BUILD_TYPE;
    }

    public static boolean shouldRunAutoSuite(Context context) {
        if (context == null || !isAutoBenchEnabled(context)) return false;
        String done = context.getSharedPreferences(PREF_DIAG_CONFIG, Context.MODE_PRIVATE)
                .getString(KEY_AUTO_SUITE_BUILD, "");
        return !currentBuildId().equals(done);
    }

    public static void markAutoSuiteCompleted(Context context) {
        if (context == null) return;
        context.getSharedPreferences(PREF_DIAG_CONFIG, Context.MODE_PRIVATE)
                .edit().putString(KEY_AUTO_SUITE_BUILD, currentBuildId()).apply();
    }

    /**
     * Auto-saves all existing diagnostic data into a timestamped ZIP archive, then clears
     * all four diagnostic rings and re-arms the one-shot auto codec suite for a fresh
     * test session. Leaves the Android exit-history cursor untouched so old kills do not replay.
     * Returns the saved archive File (or null if there was nothing to save).
     */
    public static File resetAll(Context context) {
        if (context == null) return null;
        File saved = null;
        boolean hasData = false;
        synchronized (LOCK) {
            for (String ring : new String[]{"events", "samples", "benchmarks", "reports"}) {
                try {
                    if (read(file(context, ring)).length() > 0) { hasData = true; break; }
                } catch (Exception ignored) {}
            }
        }
        if (hasData) {
            try {
                saved = DiagnosticExport.archiveBeforeReset(context);
            } catch (Exception e) {
                Log.w(TAG, "Auto-save before reset failed; aborting reset to protect data", e);
                throw new IllegalStateException("Auto-save failed; history preserved", e);
            }
        }
        synchronized (LOCK) {
            for (String ring : new String[]{"events", "samples", "benchmarks", "reports", "baselines"}) {
                try {
                    AtomicFile target = file(context, ring);
                    String key = target.getBaseFile().getAbsolutePath();
                    RING_CACHE.remove(key);
                    OBJ_CACHE.remove(key);
                    target.delete();
                } catch (RuntimeException ignored) {}
            }
        }
        context.getSharedPreferences(PREF_DIAG_CONFIG, Context.MODE_PRIVATE)
                .edit().remove(KEY_AUTO_SUITE_BUILD).apply();
        context.getSharedPreferences(PREF_LIFETIME_COUNTERS, Context.MODE_PRIVATE)
                .edit().clear().apply();
        if (saved != null) {
            JSONObject marker = entry("bench_reset_saved");
            put(marker, "archiveName", saved.getName());
            event(context, marker);
        }
        return saved;
    }

    public static void eventAsync(Context context, JSONObject item) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        EVENTS.execute(() -> event(app, item));
    }

    private static final long IDLE_APP_START_THROTTLE_MS = 60_000L;

    public static boolean shouldThrottleIdleProcessStart(boolean previousStackActive,
                                                         long lastRecordedStartMs, long nowMs) {
        if (previousStackActive) return false;
        if (lastRecordedStartMs <= 0L) return false;
        long delta = nowMs - lastRecordedStartMs;
        return delta >= 0L && delta < IDLE_APP_START_THROTTLE_MS;
    }

    public static boolean shouldAppendExitToEventRing(String processName, int exitReasonCode,
                                                      int importance, boolean previousStackActive) {
        if (processName != null && processName.contains(":sandboxed_process")) {
            return false;
        }
        if (exitReasonCode == 3 && !previousStackActive && importance >= 300) {
            return false;
        }
        return true;
    }

    public static void recordProcessStart(Context context) {
        Context app = context.getApplicationContext();
        EVENTS.execute(() -> {
            boolean prevStackActive = app.getSharedPreferences("fishbowl_service", Context.MODE_PRIVATE)
                    .getBoolean("stack_active", false);
            long nowMs = System.currentTimeMillis();
            android.content.SharedPreferences lifePrefs =
                    app.getSharedPreferences(PREF_LIFETIME_COUNTERS, Context.MODE_PRIVATE);
            long lastStartMs = lifePrefs.getLong("lastAppStartedEventMs", 0L);
            if (!shouldThrottleIdleProcessStart(prevStackActive, lastStartMs, nowMs)) {
                JSONObject started = entry("app_started");
                put(started, "androidSdk", Build.VERSION.SDK_INT);
                put(started, "previousStackActivePreference", prevStackActive);
                event(app, started);
                lifePrefs.edit().putLong("lastAppStartedEventMs", nowMs).apply();
            } else {
                bumpLifetimeCounter(app, "idleThrottledStarts");
            }
            if (Build.VERSION.SDK_INT < 30) return;
            importAndroidExits(app, prevStackActive);
        });
    }

    @android.annotation.TargetApi(30)
    private static void importAndroidExits(Context app, boolean prevStackActive) {
        try {
            ActivityManager manager = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) return;
            // Only this package's exit records, not system-wide process history.
            java.util.List<ApplicationExitInfo> exits = manager.getHistoricalProcessExitReasons(null, 0, 32);
            android.content.SharedPreferences cursorPrefs =
                    app.getSharedPreferences("diagnostic_exit_cursor", Context.MODE_PRIVATE);
            long cursor = cursorPrefs.getLong("timeMs", 0L);
            java.util.LinkedHashSet<String> seenKeys = parseExitDedupKeys(cursorPrefs.getString("seenKeysCsv", ""));
            long newest = cursor;
            for (int i = exits.size() - 1; i >= 0; i--) {
                ApplicationExitInfo exit = exits.get(i);
                if (exit.getTimestamp() < cursor) continue;
                String dedupKey = exit.getTimestamp() + ":" + exit.getPid() + ":" + exit.getReason();
                if (seenKeys.contains(dedupKey)) continue;
                JSONObject item = entry("android_process_exit");
                put(item, "timeMs", exit.getTimestamp());
                put(item, "dedupKey", dedupKey);
                put(item, "exitedPid", exit.getPid());
                put(item, "processName", exit.getProcessName());
                put(item, "importance", exit.getImportance());
                put(item, "androidReason", exit.getReason());
                put(item, "reason", exitReason(exit.getReason()));
                put(item, "status", exit.getStatus());
                String desc = exit.getDescription();
                if (desc != null && !desc.trim().isEmpty()) {
                    String safeDesc = desc.trim();
                    if (safeDesc.length() > 120) safeDesc = safeDesc.substring(0, 120);
                    put(item, "description", safeDesc);
                }
                put(item, "pssKiB", exit.getPss() > 0 ? exit.getPss() : null);
                put(item, "rssKiB", exit.getRss() > 0 ? exit.getRss() : null);
                // Version/PID in entry describe the importer, not necessarily the old process.
                put(item, "historicalRecord", true);
                String procName = exit.getProcessName() != null ? exit.getProcessName() : "";
                int exitReasonCode = exit.getReason();
                int exitImportance = exit.getImportance();
                // Keep idle cached evictions (e.g. QS tile respawns) and WebView exits out of the
                // 500-event ring buffer when the server was stopped so real server starts survive.
                if (shouldAppendExitToEventRing(procName, exitReasonCode, exitImportance, prevStackActive)) {
                    if (!append(app, "events", LIMIT_EVENTS, item)) return;
                }
                if (procName.contains(":sandboxed_process")) {
                    bumpLifetimeCounter(app, "webviewSandboxedExits");
                } else if (exitReasonCode == ApplicationExitInfo.REASON_LOW_MEMORY) {
                    if (exitImportance <= 0 || isServerForegroundImportance(exitImportance)) {
                        bumpLifetimeCounter(app, "serverLmk");
                    } else {
                        bumpLifetimeCounter(app, "cachedEvictions");
                    }
                } else if (exitReasonCode == ApplicationExitInfo.REASON_CRASH
                        || exitReasonCode == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                    bumpLifetimeCounter(app, "crashes");
                } else if (exitReasonCode == ApplicationExitInfo.REASON_ANR) {
                    bumpLifetimeCounter(app, "anrs");
                }
                seenKeys.add(dedupKey);
                while (seenKeys.size() > 64) {
                    java.util.Iterator<String> it = seenKeys.iterator();
                    if (it.hasNext()) { it.next(); it.remove(); } else break;
                }
                newest = Math.max(newest, exit.getTimestamp());
            }
            // Persist both cursor timestamp and bounded seen-key set so ring eviction never replays exits.
            cursorPrefs.edit()
                    .putLong("timeMs", newest)
                    .putString("seenKeysCsv", String.join(",", seenKeys))
                    .apply();
        } catch (RuntimeException e) {
            JSONObject unavailable = entry("android_exit_history_unavailable");
            put(unavailable, "reason", e.getClass().getSimpleName());
            event(app, unavailable);
        }
    }

    static java.util.LinkedHashSet<String> parseExitDedupKeys(String csv) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        if (csv == null || csv.trim().isEmpty()) return out;
        for (String part : csv.split(",")) {
            String k = part.trim();
            if (!k.isEmpty()) out.add(k);
        }
        return out;
    }

    public static String exitReason(int reason) {
        switch (reason) {
            case 1: return "exit_self";
            case 2: return "signaled";
            case 3: return "low_memory";
            case 4: return "crash";
            case 5: return "native_crash";
            case 6: return "anr";
            case 7: return "initialization_failure";
            case 8: return "permission_change";
            case 9: return "excessive_resource_usage";
            case 10: return "user_requested";
            case 11: return "user_stopped";
            case 12: return "dependency_died";
            case 13: return "other";
            case 14: return "freezer";
            case 15: return "package_state_change";
            case 16: return "package_updated";
            default: return "unknown_or_unmapped";
        }
    }

    public static String classifyExitRole(String processName, int reason, int importance) {
        if (processName != null && processName.contains(":sandboxed_process")) {
            return "webview";
        }
        if (reason == 15 || reason == 16) {
            return "apk_update";
        }
        if (reason == 4 || reason == 5 || reason == 6) {
            return "app_crash";
        }
        if (reason == 3) {
            return (importance <= 0 || isServerForegroundImportance(importance)) ? "server_fgs_lmk" : "cached_idle_lmk";
        }
        if (reason == 10 || reason == 11) {
            return "user_stop";
        }
        return (importance > 0 && importance >= 300) ? "cached_exit" : "os_exit";
    }

    public static java.util.List<MetricRow> getRecentAndroidExitRows(Context context, int maxItems) {
        java.util.List<MetricRow> rows = new java.util.ArrayList<>();
        if (context == null || Build.VERSION.SDK_INT < 30) return rows;
        int limit = Math.max(1, Math.min(32, maxItems));
        try {
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) return rows;
            java.util.List<ApplicationExitInfo> exits = manager.getHistoricalProcessExitReasons(null, 0, limit);
            java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("MMM d HH:mm:ss", java.util.Locale.US);
            for (ApplicationExitInfo e : exits) {
                String proc = e.getProcessName() != null ? e.getProcessName() : context.getPackageName();
                int r = e.getReason();
                int imp = e.getImportance();
                String role = classifyExitRole(proc, r, imp);
                String reasonText = exitReason(r);
                StringBuilder note = new StringBuilder();
                note.append(df.format(new java.util.Date(e.getTimestamp())))
                        .append(" · pid=").append(e.getPid())
                        .append(" · imp=").append(imp);
                if (e.getPss() > 0 || e.getRss() > 0) {
                    note.append(" · ");
                    if (e.getPss() > 0) note.append(e.getPss() / 1024L).append("MB pss ");
                    if (e.getRss() > 0) note.append(e.getRss() / 1024L).append("MB rss");
                }
                String desc = e.getDescription();
                if (desc != null && !desc.trim().isEmpty()) {
                    String safe = desc.trim();
                    if (safe.length() > 80) safe = safe.substring(0, 80);
                    note.append(" · ").append(safe);
                }
                int tone = ("app_crash".equals(role) || "server_fgs_lmk".equals(role)) ? 3
                        : ("os_exit".equals(role) ? 2 : 0);
                String shortProc = proc.contains(":sandboxed_process") ? "WebView" : "App";
                rows.add(new MetricRow(shortProc + " · " + reasonText, role, note.toString().trim(), tone));
            }
        } catch (RuntimeException ignored) {}
        return rows;
    }

    public static java.util.List<String> getRecentAndroidExitLines(Context context, int maxItems) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (MetricRow row : getRecentAndroidExitRows(context, maxItems)) {
            out.add(row.label + " [" + row.value + "] " + row.note);
        }
        return out;
    }

    static String chipsetLabel() {
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                if (Build.SOC_MODEL != null && !Build.SOC_MODEL.isEmpty()) return Build.SOC_MODEL;
            } catch (RuntimeException ignored) {}
        }
        return Build.HARDWARE != null && !Build.HARDWARE.isEmpty() ? Build.HARDWARE : "unknown";
    }

    private static String nonEmpty(JSONObject item, String... keys) {
        if (item == null) return "";
        for (String key : keys) {
            if (item.has(key) && !item.isNull(key)) {
                String value = item.optString(key, "").trim();
                if (!value.isEmpty()) return value;
            }
        }
        return "";
    }

    static String formatDeltaSeconds(double firstSec, double latestSec) {
        double diff = latestSec - firstSec;
        if (Math.abs(diff) < 0.05) return "About the same";
        return diff < 0
                ? String.format(java.util.Locale.US, "%.2fs faster", -diff)
                : String.format(java.util.Locale.US, "%.2fs slower", diff);
    }

    static String formatDeltaIntSeconds(int firstSec, int latestSec) {
        int diff = latestSec - firstSec;
        if (diff == 0) return "Same";
        return diff < 0 ? (-diff) + "s faster" : diff + "s slower";
    }

    static String buildFirstVsLatestText(JSONObject baselines, JSONArray events, JSONArray samples,
                                         JSONArray benchmarks, JSONArray reports) {
        java.util.List<ComparisonRow> rows = buildFirstVsLatestRows(baselines, events, samples, benchmarks, reports);
        StringBuilder sb = new StringBuilder();
        for (ComparisonRow r : rows) {
            sb.append(r.label).append(": ").append(r.firstLabel)
                    .append(" -> ").append(r.latestLabel)
                    .append(" (").append(r.deltaLabel).append(")\n");
        }
        return sb.toString();
    }

    static java.util.List<ComparisonRow> buildFirstVsLatestRows(JSONObject baselines, JSONArray events,
                                                                JSONArray samples, JSONArray benchmarks,
                                                                JSONArray reports) {
        java.util.List<ComparisonRow> rows = new java.util.ArrayList<>();
        if (baselines == null) baselines = new JSONObject();
        java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("MMM d HH:mm", java.util.Locale.US);

        JSONObject latestHttp = null, latestCore = null, latestScan = null, latestSplash = null;
        if (events != null) {
            for (int i = events.length() - 1; i >= 0; i--) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) continue;
                String t = e.optString("type", "");
                if ("startup_http_ready".equals(t) && latestHttp == null) latestHttp = e;
                else if ("startup_core_complete".equals(t) && latestCore == null
                        && e.optDouble("msFromLaunch", -1.0) <= CORE_INIT_ANOMALY_MS) {
                    latestCore = e;
                }
                else if ("library_scan_completed".equals(t) && latestScan == null) latestScan = e;
                else if ("splashscreen_post_scan".equals(t) && latestSplash == null) latestSplash = e;
            }
        }

        JSONObject firstHttp = baselines.optJSONObject("firstStartupHttp");
        if (firstHttp != null && latestHttp != null && firstHttp.has("totalMs") && latestHttp.has("totalMs")) {
            double f = firstHttp.optDouble("totalMs") / 1000.0;
            double l = latestHttp.optDouble("totalMs") / 1000.0;
            double d = l - f;
            rows.add(new ComparisonRow(
                    "Server Start (ready)",
                    String.format(java.util.Locale.US, "%.2fs (%s)", f, shortTime(df, firstHttp.optLong("timeMs"))),
                    String.format(java.util.Locale.US, "%.2fs (%s)", l, shortTime(df, latestHttp.optLong("timeMs"))),
                    formatDeltaSeconds(f, l),
                    Math.abs(d) < 0.05 ? 0 : (d < 0 ? 1 : 2)));
        }

        JSONObject firstCore = baselines.optJSONObject("firstStartupCore");
        if (firstCore != null && latestCore != null && firstCore.has("msFromLaunch") && latestCore.has("msFromLaunch")) {
            double f = firstCore.optDouble("msFromLaunch") / 1000.0;
            double l = latestCore.optDouble("msFromLaunch") / 1000.0;
            double d = l - f;
            rows.add(new ComparisonRow(
                    "Full Jellyfin Start",
                    String.format(java.util.Locale.US, "%.2fs (%s)", f, shortTime(df, firstCore.optLong("timeMs"))),
                    String.format(java.util.Locale.US, "%.2fs (%s)", l, shortTime(df, latestCore.optLong("timeMs"))),
                    formatDeltaSeconds(f, l),
                    Math.abs(d) < 0.05 ? 0 : (d < 0 ? 1 : 2)));
        }

        JSONObject firstScan = baselines.optJSONObject("firstLibraryScan");
        if (firstScan != null && latestScan != null) {
            int f = firstScan.optInt("durationSeconds", -1);
            int l = latestScan.optInt("durationSeconds", -1);
            if (f >= 0 && l >= 0) {
                rows.add(new ComparisonRow(
                        "Library Scan",
                        f + "s (" + shortTime(df, firstScan.optLong("timeMs")) + ")",
                        l + "s (" + shortTime(df, latestScan.optLong("timeMs")) + ")",
                        formatDeltaIntSeconds(f, l),
                        l == f ? 0 : (l < f ? 1 : 2)));
            }
        }

        JSONObject firstSplash = baselines.optJSONObject("firstSplashScan");
        if (firstSplash != null && latestSplash != null) {
            int f = firstSplash.optInt("durationSeconds", -1);
            int l = latestSplash.optInt("durationSeconds", -1);
            if (f >= 0 && l >= 0) {
                rows.add(new ComparisonRow(
                        "Splash Artwork Task",
                        f + "s (" + shortTime(df, firstSplash.optLong("timeMs")) + ")",
                        l + "s (" + shortTime(df, latestSplash.optLong("timeMs")) + ")",
                        formatDeltaIntSeconds(f, l),
                        l == f ? 0 : (l < f ? 1 : 2)));
            }
        }

        JSONObject firstIdle = baselines.optJSONObject("firstIdleSample");
        JSONObject latestIdle = null;
        if (samples != null) {
            for (int i = samples.length() - 1; i >= 0; i--) {
                JSONObject s = samples.optJSONObject(i);
                if (s != null && s.optInt("sessionCount", -1) == 0) { latestIdle = s; break; }
            }
        }
        if (firstIdle != null && latestIdle != null
                && firstIdle.has("combinedPssKiB") && latestIdle.has("combinedPssKiB")) {
            double fMem = (firstIdle.optDouble("combinedPssKiB", 0) + firstIdle.optDouble("combinedSwapPssKiB", 0)) / 1024.0;
            double lMem = (latestIdle.optDouble("combinedPssKiB", 0) + latestIdle.optDouble("combinedSwapPssKiB", 0)) / 1024.0;
            double diff = lMem - fMem;
            rows.add(new ComparisonRow(
                    "Idle Memory (RAM+Swap)",
                    String.format(java.util.Locale.US, "%.0f MB", fMem),
                    String.format(java.util.Locale.US, "%.0f MB", lMem),
                    Math.abs(diff) < 5.0 ? "About the same"
                            : String.format(java.util.Locale.US, "%.0f MB %s", Math.abs(diff), diff < 0 ? "lower" : "higher"),
                    Math.abs(diff) < 5.0 ? 0 : (diff < 0 ? 1 : 2)));
        }

        if (firstIdle != null && latestIdle != null
                && firstIdle.has("healthLatencyMs") && !firstIdle.isNull("healthLatencyMs")
                && latestIdle.has("healthLatencyMs") && !latestIdle.isNull("healthLatencyMs")) {
            double fMs = firstIdle.optDouble("healthLatencyMs");
            double lMs = latestIdle.optDouble("healthLatencyMs");
            double diff = lMs - fMs;
            rows.add(new ComparisonRow(
                    "Health Response",
                    String.format(java.util.Locale.US, "%.0f ms", fMs),
                    String.format(java.util.Locale.US, "%.0f ms", lMs),
                    Math.abs(diff) < 3.0 ? "About the same"
                            : String.format(java.util.Locale.US, "%.0f ms %s", Math.abs(diff), diff < 0 ? "faster" : "slower"),
                    Math.abs(diff) < 3.0 ? 0 : (diff < 0 ? 1 : 2)));
        }

        JSONObject firstBenchMap = baselines.optJSONObject("firstBenchmarks");
        if (firstBenchMap != null && benchmarks != null && benchmarks.length() > 0) {
            java.util.Map<String, JSONObject> latestByKey = new java.util.LinkedHashMap<>();
            for (int i = benchmarks.length() - 1; i >= 0; i--) {
                JSONObject b = benchmarks.optJSONObject(i);
                if (b == null || !"completed".equals(b.optString("status"))) continue;
                String type = b.optString("type", "");
                if ("codec_inventory".equals(type) || "decode_fixture".equals(type) || "idle_snapshot".equals(type)) continue;
                if (!b.has("speedX") || b.isNull("speedX")) continue;
                String key = nonEmpty(b, "backend", "type") + " · "
                        + nonEmpty(b, "encoder", "decoder", "codec", "sourceCodec");
                if (!latestByKey.containsKey(key)) latestByKey.put(key, b);
            }
            for (java.util.Map.Entry<String, JSONObject> entry : latestByKey.entrySet()) {
                JSONObject firstB = firstBenchMap.optJSONObject(entry.getKey());
                JSONObject latestB = entry.getValue();
                if (firstB == null || !firstB.has("speedX") || firstB.isNull("speedX")) continue;
                double fSp = firstB.optDouble("speedX");
                double lSp = latestB.optDouble("speedX");
                double diff = lSp - fSp;
                if (Math.abs(diff) < 0.01 && firstB.optLong("timeMs") == latestB.optLong("timeMs")) continue;
                String label = friendlyCodecTestName(entry.getKey());
                rows.add(new ComparisonRow(
                        label,
                        String.format(java.util.Locale.US, "%.2fx", fSp),
                        String.format(java.util.Locale.US, "%.2fx", lSp),
                        Math.abs(diff) < 0.05 ? "About the same"
                                : String.format(java.util.Locale.US, "%+.2fx", diff),
                        Math.abs(diff) < 0.05 ? 0 : (diff > 0 ? 1 : 2)));
            }
        }
        return rows;
    }

    private static String shortTime(java.text.SimpleDateFormat df, long ms) {
        return ms > 0L ? df.format(new java.util.Date(ms)) : "n/a";
    }

    private static String friendlyCodecTestName(String rawKey) {
        if (rawKey == null) return "Speed test";
        return rawKey
                .replace("android_mediacodec_encoder", "Android HW Enc")
                .replace("android_mediacodec", "Android HW Probe")
                .replace("ffmpeg_mediacodec", "FFmpeg HW Dec")
                .replace("ffmpeg_v4l2m2m", "FFmpeg V4L2")
                .replace("synthetic_encode", "FFmpeg Enc")
                .replace("software", "FFmpeg SW Dec");
    }

    private static String friendlyHardwareReason(String gate) {
        if (gate == null || gate.isEmpty()) return "Software encoding only";
        if (gate.contains("lacks --enable-mediacodec")) return "This FFmpeg build has no MediaCodec support";
        if (gate.contains("lacks mediacodec backend")) return "Jellyfin backend does not have MediaCodec enabled";
        if (gate.contains("not runtime-verified")) return "Hardware backend installed, turned off until verified";
        if (gate.contains("no Android Codec2")) return "This device does not report hardware video decoders";
        return gate;
    }

    public static final class MetricRow {
        public final String label;
        public final String value;
        public final String note;
        public final int tone; // 0 neutral, 1 good, 2 warn, 3 bad
        public MetricRow(String label, String value, String note, int tone) {
            this.label = label; this.value = value; this.note = note; this.tone = tone;
        }
    }

    public static final class ComparisonRow {
        public final String label;
        public final String firstLabel;
        public final String latestLabel;
        public final String deltaLabel;
        public final String firstTag;
        public final String latestTag;
        public final int tone;
        public ComparisonRow(String label, String firstLabel, String latestLabel, String deltaLabel, int tone) {
            this(label, firstLabel, latestLabel, deltaLabel, "1st", "Latest", tone);
        }
        public ComparisonRow(String label, String firstLabel, String latestLabel, String deltaLabel,
                             String firstTag, String latestTag, int tone) {
            this.label = label; this.firstLabel = firstLabel; this.latestLabel = latestLabel;
            this.deltaLabel = deltaLabel; this.firstTag = firstTag; this.latestTag = latestTag;
            this.tone = tone;
        }
    }

    public static final class MovieCard {
        public final String title;
        public final String whenLabel;
        public final String modeBadge;
        public final String formatLine;
        public final String statsLine;
        public final String deviceLine;
        public final int tone;
        public MovieCard(String title, String whenLabel, String modeBadge, String formatLine,
                         String statsLine, String deviceLine, int tone) {
            this.title = title; this.whenLabel = whenLabel; this.modeBadge = modeBadge;
            this.formatLine = formatLine; this.statsLine = statsLine; this.deviceLine = deviceLine;
            this.tone = tone;
        }
    }

    public static final class StartEntry {
        public final int index;
        public final boolean isFirst;
        public final boolean isLatest;
        public final String whenLabel;
        public final String duration;
        public final String detail;
        public StartEntry(int index, boolean isFirst, boolean isLatest, String whenLabel, String duration, String detail) {
            this.index = index; this.isFirst = isFirst; this.isLatest = isLatest;
            this.whenLabel = whenLabel; this.duration = duration; this.detail = detail;
        }
    }

    public static final class MethodMetric {
        public final String methodLabel;
        public final String backend;
        public final String decoder;
        public final String encoder;
        public final String codec;
        public final String processingPath;
        public final String resolution;
        public final String fpsText;
        public final String speedText;
        public final String cpuText;
        public final String ramText;
        public final String swapText;
        public final String thermalText;
        public final String batteryText;
        public final String whenLabel;

        public MethodMetric(String methodLabel, String backend, String decoder, String encoder,
                            String codec, String processingPath, String resolution,
                            String fpsText, String speedText, String cpuText, String ramText,
                            String swapText, String thermalText, String batteryText, String whenLabel) {
            this.methodLabel = methodLabel;
            this.backend = backend;
            this.decoder = decoder;
            this.encoder = encoder;
            this.codec = codec;
            this.processingPath = processingPath;
            this.resolution = resolution;
            this.fpsText = fpsText;
            this.speedText = speedText;
            this.cpuText = cpuText;
            this.ramText = ramText;
            this.swapText = swapText;
            this.thermalText = thermalText;
            this.batteryText = batteryText;
            this.whenLabel = whenLabel;
        }
    }

    public static final class HwSwComparisonCard {
        public final String title;
        public final String operation;
        public final String codec;
        public final String resolution;
        public final boolean comparable;
        public final MethodMetric hw;
        public final MethodMetric sw;
        public final java.util.List<MetricRow> verdicts;

        public HwSwComparisonCard(String title, String operation, String codec, String resolution,
                                  boolean comparable, MethodMetric hw, MethodMetric sw,
                                  java.util.List<MetricRow> verdicts) {
            this.title = title;
            this.operation = operation;
            this.codec = codec;
            this.resolution = resolution;
            this.comparable = comparable;
            this.hw = hw;
            this.sw = sw;
            this.verdicts = verdicts;
        }
    }

    public static final class ModeDurationTotals {
        public final long directPlayMs;
        public final long directStreamMs;
        public final long audioOnlyMs;
        public final long hwVideoMs;
        public final long swVideoMs;
        public final long unbucketedMs;

        public ModeDurationTotals(long directPlayMs, long directStreamMs, long audioOnlyMs,
                                  long hwVideoMs, long swVideoMs, long unbucketedMs) {
            this.directPlayMs = Math.max(0L, directPlayMs);
            this.directStreamMs = Math.max(0L, directStreamMs);
            this.audioOnlyMs = Math.max(0L, audioOnlyMs);
            this.hwVideoMs = Math.max(0L, hwVideoMs);
            this.swVideoMs = Math.max(0L, swVideoMs);
            this.unbucketedMs = Math.max(0L, unbucketedMs);
        }

        public boolean hasAny() {
            return directPlayMs > 0L || directStreamMs > 0L || audioOnlyMs > 0L
                    || hwVideoMs > 0L || swVideoMs > 0L || unbucketedMs > 0L;
        }
    }

    static ModeDurationTotals buildModeDurationTotals(JSONArray reports) {
        long dp = 0L, ds = 0L, ao = 0L, hw = 0L, sw = 0L, unbucketed = 0L;
        if (reports != null) {
            for (int i = 0; i < reports.length(); i++) {
                JSONObject r = reports.optJSONObject(i);
                if (r == null) continue;
                long rdp = Math.max(0L, r.optLong("directPlayMs", 0L));
                long rds = Math.max(0L, r.optLong("directStreamMs", 0L));
                long rao = Math.max(0L, r.optLong("audioOnlyTranscodeMs", 0L));
                long rhw = Math.max(0L, r.optLong("hwVideoTranscodeMs", 0L));
                long rsw = Math.max(0L, r.optLong("swVideoTranscodeMs", 0L));
                dp += rdp;
                ds += rds;
                ao += rao;
                hw += rhw;
                sw += rsw;
                long bucketSum = rdp + rds + rao + rhw + rsw;
                long totalDur = Math.max(0L, r.optLong("durationMs", 0L));
                if (totalDur > bucketSum + 2_000L) {
                    unbucketed += (totalDur - bucketSum);
                }
            }
        }
        return new ModeDurationTotals(dp, ds, ao, hw, sw, unbucketed);
    }

    public static final class PlaybackPathStat {
        public final String path;
        public final int sessions;
        public final double avgStalls;
        public final Double avgPeakPssMb;
        public final Double avgPeakTempC;
        public final long totalDurationMs;
        public final int tone;

        public PlaybackPathStat(String path, int sessions, double avgStalls, Double avgPeakPssMb,
                                Double avgPeakTempC, long totalDurationMs, int tone) {
            this.path = path;
            this.sessions = sessions;
            this.avgStalls = avgStalls;
            this.avgPeakPssMb = avgPeakPssMb;
            this.avgPeakTempC = avgPeakTempC;
            this.totalDurationMs = totalDurationMs;
            this.tone = tone;
        }
    }

    /** Classifies a playback session strictly from recorded telemetry into the 6 canonical paths. */
    public static String classifyPlaybackPath(JSONObject r) {
        if (r == null) return "Unknown";
        String mode = nonEmpty(r, "overallMode");
        String conv = (nonEmpty(r, "conversionSummary") + " " + nonEmpty(r, "peakConversionSummary")).toLowerCase(java.util.Locale.US);
        boolean hadHw = r.optBoolean("hadHwVideoTranscode", false) || r.optLong("hwVideoTranscodeMs", 0L) > 0L;
        boolean hadSw = r.optBoolean("hadSwVideoTranscode", false) || r.optLong("swVideoTranscodeMs", 0L) > 0L;
        boolean hadAudio = r.optBoolean("hadAudioOnlyTranscode", false) || r.optLong("audioOnlyTranscodeMs", 0L) > 0L;
        long dpMs = r.optLong("directPlayMs", 0L);
        long dsMs = r.optLong("directStreamMs", 0L);
        boolean convMixed = (conv.contains("mediacodec") && (conv.contains("libx264") || conv.contains("libx265") || conv.contains("tonemap") || conv.contains("sw")))
                || (conv.contains("sw decode") && conv.contains("hw encode"))
                || (conv.contains("hw decode") && conv.contains("sw encode"));
        if ((hadHw && hadSw) || (hadHw && convMixed)) return "Hybrid";
        if (hadHw) return "Full HW";
        if (hadSw) return "Full SW";
        if (hadAudio || mode.toLowerCase(java.util.Locale.US).contains("audio")) return "Audio-Only";
        if ("Direct Stream".equalsIgnoreCase(mode) || (dsMs > 0L && dpMs == 0L)) return "Remux";
        if ("Direct Play".equalsIgnoreCase(mode) || dpMs > 0L) return "Direct Play";
        return mode.isEmpty() ? "Unknown" : mode;
    }

    private static MethodMetric buildMethodMetric(JSONObject b, String methodLabel, java.text.SimpleDateFormat df) {
        if (b == null) return null;
        String backend = nonEmpty(b, "backend", "type");
        String codec = nonEmpty(b, "codec", "sourceCodec").toUpperCase(java.util.Locale.US);
        String encoder = nonEmpty(b, "encoder");
        String decoder = nonEmpty(b, "decoder");
        if (encoder.isEmpty()) encoder = "synthetic_encode".equals(b.optString("type")) ? "unknown" : "none (decode only)";
        if (decoder.isEmpty()) decoder = "android_encode".equals(b.optString("type")) ? "synthetic_buffer"
                : ("synthetic_encode".equals(b.optString("type")) ? "lavfi_testsrc2" : "unknown");
        String path = nonEmpty(b, "processingPath");
        if (path.isEmpty()) {
            path = "libx264".equals(encoder) || "software".equals(backend) ? "full_sw"
                    : ("ffmpeg_mediacodec".equals(backend) || "android_mediacodec".equals(backend) || "android_mediacodec_encoder".equals(backend)
                    ? ("synthetic_encode".equals(b.optString("type")) ? "hybrid_encode" : "full_hw")
                    : ("ffmpeg_v4l2m2m".equals(backend) ? "v4l2" : "unknown"));
        }
        String res = (b.optInt("width", 0) > 0 && b.optInt("height", 0) > 0)
                ? (b.optInt("width") + "x" + b.optInt("height")) : "n/a";
        String fpsText = (b.has("fps") && !b.isNull("fps"))
                ? String.format(java.util.Locale.US, "%.1f fps", b.optDouble("fps")) : "n/a";
        String speedText = (b.has("speedX") && !b.isNull("speedX"))
                ? String.format(java.util.Locale.US, "%.2fx", b.optDouble("speedX")) : "n/a";
        String cpuText = "n/a";
        if (b.has("cpuTotalSec") && !b.isNull("cpuTotalSec")) {
            cpuText = String.format(java.util.Locale.US, "%.2fs", b.optDouble("cpuTotalSec"));
            if (b.has("cpuPercentSingleCore") && !b.isNull("cpuPercentSingleCore")) {
                cpuText += String.format(java.util.Locale.US, " (%.0f%%)", b.optDouble("cpuPercentSingleCore"));
            }
        }
        String ramText = (b.has("peakRssKiB") && !b.isNull("peakRssKiB"))
                ? String.format(java.util.Locale.US, "%.0f MB", b.optDouble("peakRssKiB") / 1024.0) : "n/a";
        JSONObject before = b.optJSONObject("deviceBefore");
        JSONObject after = b.optJSONObject("deviceAfter");
        String swapText = "n/a";
        if (before != null && after != null && before.has("swapFreeKiB") && after.has("swapFreeKiB")
                && !before.isNull("swapFreeKiB") && !after.isNull("swapFreeKiB")) {
            double usedDeltaMb = (before.optDouble("swapFreeKiB") - after.optDouble("swapFreeKiB")) / 1024.0;
            swapText = String.format(java.util.Locale.US, "%+.0f MB", usedDeltaMb);
        } else if (after != null && after.has("swapFreeKiB") && !after.isNull("swapFreeKiB")) {
            swapText = String.format(java.util.Locale.US, "%.0f MB free", after.optDouble("swapFreeKiB") / 1024.0);
        }
        String thermalText = "n/a";
        if (before != null && after != null && before.has("thermalStatus") && after.has("thermalStatus")) {
            int tb = before.optInt("thermalStatus", -1);
            int ta = after.optInt("thermalStatus", -1);
            if (tb >= 0 || ta >= 0) thermalText = tb + " -> " + ta;
        }
        String batText = "n/a";
        if (before != null && after != null && before.has("batteryPercent") && after.has("batteryPercent")
                && !before.isNull("batteryPercent") && !after.isNull("batteryPercent")) {
            batText = String.format(java.util.Locale.US, "%.0f%% -> %.0f%%",
                    before.optDouble("batteryPercent"), after.optDouble("batteryPercent"));
            if (before.has("batteryTempC") && after.has("batteryTempC")
                    && !before.isNull("batteryTempC") && !after.isNull("batteryTempC")) {
                batText += String.format(java.util.Locale.US, " (%.1f -> %.1f C)",
                        before.optDouble("batteryTempC"), after.optDouble("batteryTempC"));
            }
        } else if (after != null && after.has("batteryTempC") && !after.isNull("batteryTempC")) {
            batText = String.format(java.util.Locale.US, "%.1f C", after.optDouble("batteryTempC"));
        }
        return new MethodMetric(methodLabel, backend, decoder, encoder, codec, path, res,
                fpsText, speedText, cpuText, ramText, swapText, thermalText, batText,
                shortTime(df, b.optLong("timeMs")));
    }

    private static MetricRow compareNumericMetric(String label, Double hwVal, Double swVal,
                                                  boolean higherIsBetter, double tieEpsilon,
                                                  String fmt, String hwTag, String swTag) {
        if (hwVal == null || swVal == null || Double.isNaN(hwVal) || Double.isNaN(swVal)) {
            String v = (hwVal != null ? String.format(java.util.Locale.US, fmt, hwVal) : "n/a")
                    + " vs "
                    + (swVal != null ? String.format(java.util.Locale.US, fmt, swVal) : "n/a");
            return new MetricRow(label, v, "Not comparable (missing metric)", 0);
        }
        String pair = String.format(java.util.Locale.US, fmt, hwVal) + " vs " + String.format(java.util.Locale.US, fmt, swVal);
        double diff = hwVal - swVal;
        if (Math.abs(diff) <= tieEpsilon) {
            return new MetricRow(label, pair, "Tie", 0);
        }
        boolean hwWins = higherIsBetter ? diff > 0 : diff < 0;
        String note = hwWins
                ? (hwTag + " better")
                : (swTag + " better");
        if (higherIsBetter && swVal > 0 && hwVal > 0) {
            double ratio = hwWins ? hwVal / swVal : swVal / hwVal;
            note += String.format(java.util.Locale.US, " (%.2fx)", ratio);
        } else if (!higherIsBetter) {
            note += String.format(java.util.Locale.US, " (delta %s)", String.format(java.util.Locale.US, fmt, Math.abs(diff)));
        }
        return new MetricRow(label, pair, note, hwWins ? 1 : 2);
    }

    static java.util.List<HwSwComparisonCard> buildHwSwComparisons(JSONArray benchmarks) {
        java.util.List<HwSwComparisonCard> cards = new java.util.ArrayList<>();
        if (benchmarks == null || benchmarks.length() == 0) return cards;
        java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US);

        java.util.Map<String, JSONObject> latestSwDec = new java.util.LinkedHashMap<>();
        java.util.Map<String, JSONObject> latestFfHwDec = new java.util.LinkedHashMap<>();
        java.util.Map<String, JSONObject> latestNativeHwDec = new java.util.LinkedHashMap<>();
        JSONObject latestEncHw = null, latestEncSw = null;

        // Guard against historical *_mediacodec rows where a device lacked genuine HW decode (e.g. AV1 on SM6450).
        java.util.Set<String> inventoryHwDecs = null;
        for (int i = benchmarks.length() - 1; i >= 0; i--) {
            JSONObject inv = benchmarks.optJSONObject(i);
            if (inv != null && "codec_inventory".equals(inv.optString("type"))) {
                JSONArray arr = inv.optJSONArray("androidHardwareCodecs");
                if (arr != null && arr.length() > 0) {
                    inventoryHwDecs = new java.util.HashSet<>();
                    for (int j = 0; j < arr.length(); j++) {
                        JSONObject c = arr.optJSONObject(j);
                        if (c == null || c.optBoolean("encoder")) continue;
                        if (c.has("hardwareAccelerated") && !c.optBoolean("hardwareAccelerated")) continue;
                        if (c.optBoolean("softwareOnly")) continue;
                        String shortC = c.optString("codec", "").toLowerCase(java.util.Locale.US);
                        if (!shortC.isEmpty()) inventoryHwDecs.add(shortC);
                    }
                }
                break;
            }
        }

        for (int i = benchmarks.length() - 1; i >= 0; i--) {
            JSONObject b = benchmarks.optJSONObject(i);
            if (b == null || !"completed".equals(b.optString("status"))) continue;
            String type = b.optString("type", "");
            if ("synthetic_encode".equals(type)) {
                String enc = b.optString("encoder", "");
                if ("h264_mediacodec".equals(enc) && !"sw_codec2_fallback".equals(b.optString("processingPath")) && latestEncHw == null) {
                    latestEncHw = b;
                } else if ("libx264".equals(enc) && latestEncSw == null) {
                    latestEncSw = b;
                }
            } else if ("ffmpeg_decode".equals(type)) {
                String sc = b.optString("sourceCodec", "");
                String be = b.optString("backend", "");
                if (!sc.isEmpty()) {
                    if ("software".equals(be) && !latestSwDec.containsKey(sc)) {
                        latestSwDec.put(sc, b);
                    } else if ("ffmpeg_mediacodec".equals(be) && !latestFfHwDec.containsKey(sc)) {
                        boolean hwSupportedByInv = inventoryHwDecs == null
                                || inventoryHwDecs.contains(sc.toLowerCase(java.util.Locale.US));
                        if (hwSupportedByInv) {
                            latestFfHwDec.put(sc, b);
                        }
                    }
                }
            } else if ("android_decode".equals(type)) {
                String sc = b.optString("sourceCodec", "");
                if (!sc.isEmpty() && !latestNativeHwDec.containsKey(sc)) latestNativeHwDec.put(sc, b);
            }
        }

        if (latestEncHw != null && latestEncSw != null) {
            cards.add(buildSingleComparisonCard("H.264 Encode (FFmpeg HW vs libx264)", "Encode", "H264",
                    latestEncHw, latestEncSw, "HW", "SW", df));
        }
        for (java.util.Map.Entry<String, JSONObject> e : latestFfHwDec.entrySet()) {
            JSONObject sw = latestSwDec.get(e.getKey());
            if (sw == null) continue;
            String codecUpper = e.getKey().toUpperCase(java.util.Locale.US);
            cards.add(buildSingleComparisonCard(codecUpper + " Decode (FFmpeg HW vs SW)", "Decode", codecUpper,
                    e.getValue(), sw, "HW", "SW", df));
        }
        for (java.util.Map.Entry<String, JSONObject> e : latestNativeHwDec.entrySet()) {
            JSONObject sw = latestSwDec.get(e.getKey());
            if (sw == null) continue;
            String codecUpper = e.getKey().toUpperCase(java.util.Locale.US);
            cards.add(buildSingleComparisonCard(codecUpper + " Decode (Android MediaCodec vs FFmpeg SW)", "Decode", codecUpper,
                    e.getValue(), sw, "Android HW", "FFmpeg SW", df));
        }
        return cards;
    }

    private static HwSwComparisonCard buildSingleComparisonCard(
            String title, String op, String codec, JSONObject hwObj, JSONObject swObj,
            String hwTag, String swTag, java.text.SimpleDateFormat df) {
        MethodMetric hw = buildMethodMetric(hwObj, hwTag, df);
        MethodMetric sw = buildMethodMetric(swObj, swTag, df);
        boolean sameRes = hw.resolution.equals(sw.resolution) && !"n/a".equals(hw.resolution);
        java.util.List<MetricRow> verdicts = new java.util.ArrayList<>();
        if (sameRes) {
            verdicts.add(compareNumericMetric("Speed (x)",
                    optDoubleOrNull(hwObj, "speedX"), optDoubleOrNull(swObj, "speedX"),
                    true, 0.02, "%.2fx", hwTag, swTag));
            verdicts.add(compareNumericMetric("FPS",
                    optDoubleOrNull(hwObj, "fps"), optDoubleOrNull(swObj, "fps"),
                    true, 0.5, "%.1f", hwTag, swTag));
            verdicts.add(compareNumericMetric("CPU Time",
                    optDoubleOrNull(hwObj, "cpuTotalSec"), optDoubleOrNull(swObj, "cpuTotalSec"),
                    false, 0.05, "%.2fs", hwTag, swTag));
            Double hwRssMb = optDoubleOrNull(hwObj, "peakRssKiB");
            Double swRssMb = optDoubleOrNull(swObj, "peakRssKiB");
            verdicts.add(compareNumericMetric("Peak RAM",
                    hwRssMb != null ? hwRssMb / 1024.0 : null,
                    swRssMb != null ? swRssMb / 1024.0 : null,
                    false, 2.0, "%.0f MB", hwTag, swTag));
            Double hwTherm = optTempAfter(hwObj, "thermalStatus");
            Double swTherm = optTempAfter(swObj, "thermalStatus");
            if (hwTherm != null || swTherm != null) {
                verdicts.add(compareNumericMetric("Thermal Status (after)",
                        hwTherm, swTherm, false, 0.0, "%.0f", hwTag, swTag));
            }
            Double hwTemp = optTempAfter(hwObj, "batteryTempC");
            Double swTemp = optTempAfter(swObj, "batteryTempC");
            if (hwTemp != null || swTemp != null) {
                verdicts.add(compareNumericMetric("Battery Temp (after)",
                        hwTemp, swTemp, false, 0.2, "%.1f C", hwTag, swTag));
            }
        } else {
            verdicts.add(new MetricRow("Comparability", hw.resolution + " vs " + sw.resolution,
                    "Skipped winner: resolutions do not match", 0));
        }
        return new HwSwComparisonCard(title, op, codec, sameRes ? hw.resolution : (hw.resolution + " vs " + sw.resolution),
                sameRes, hw, sw, verdicts);
    }

    private static Double optDoubleOrNull(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null;
        double v = obj.optDouble(key, Double.NaN);
        return (Double.isNaN(v) || Double.isInfinite(v)) ? null : v;
    }

    private static Double optTempAfter(JSONObject b, String field) {
        if (b == null) return null;
        JSONObject after = b.optJSONObject("deviceAfter");
        if (after == null || !after.has(field) || after.isNull(field)) return null;
        double v = after.optDouble(field, -1.0);
        return v >= 0.0 ? v : null;
    }

    static java.util.List<PlaybackPathStat> buildPlaybackPathBreakdown(JSONArray reports) {
        String[] order = new String[]{"Direct Play", "Remux", "Audio-Only", "Hybrid", "Full HW", "Full SW"};
        java.util.Map<String, int[]> counts = new java.util.LinkedHashMap<>();
        java.util.Map<String, double[]> sums = new java.util.LinkedHashMap<>();
        java.util.Map<String, long[]> durs = new java.util.LinkedHashMap<>();
        for (String p : order) {
            counts.put(p, new int[3]); // sessions, pssN, tempN
            sums.put(p, new double[3]); // stalls, pssMb, tempC
            durs.put(p, new long[1]);
        }
        if (reports != null) {
            for (int i = 0; i < reports.length(); i++) {
                JSONObject r = reports.optJSONObject(i);
                if (r == null) continue;
                String p = classifyPlaybackPath(r);
                if (!counts.containsKey(p)) {
                    counts.put(p, new int[3]);
                    sums.put(p, new double[3]);
                    durs.put(p, new long[1]);
                }
                int[] c = counts.get(p);
                double[] s = sums.get(p);
                long[] d = durs.get(p);
                c[0]++;
                s[0] += r.optInt("stallEvents", 0);
                d[0] += r.optLong("durationMs", 0L);
                if (r.has("combinedPssPeakKiB") && !r.isNull("combinedPssPeakKiB")) {
                    s[1] += r.optDouble("combinedPssPeakKiB") / 1024.0;
                    c[1]++;
                }
                if (r.has("batteryTempPeakC") && !r.isNull("batteryTempPeakC")) {
                    s[2] += r.optDouble("batteryTempPeakC");
                    c[2]++;
                }
            }
        }
        java.util.List<PlaybackPathStat> out = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, int[]> e : counts.entrySet()) {
            int[] c = e.getValue();
            if (c[0] == 0) continue;
            double[] s = sums.get(e.getKey());
            double avgStalls = s[0] / c[0];
            int tone = avgStalls <= 0.2 ? 1 : (avgStalls <= 1.0 ? 0 : 2);
            out.add(new PlaybackPathStat(
                    e.getKey(), c[0], avgStalls,
                    c[1] > 0 ? s[1] / c[1] : null,
                    c[2] > 0 ? s[2] / c[2] : null,
                    durs.get(e.getKey())[0], tone));
        }
        return out;
    }

    static java.util.List<String> buildPerformanceConclusions(
            java.util.List<HwSwComparisonCard> comparisons,
            java.util.List<PlaybackPathStat> pathStats,
            int crashes, int lmk) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (comparisons != null && !comparisons.isEmpty()) {
            for (HwSwComparisonCard card : comparisons) {
                if (!card.comparable) continue;
                MetricRow speed = null, ram = null, cpu = null;
                for (MetricRow v : card.verdicts) {
                    if ("Speed (x)".equals(v.label)) speed = v;
                    else if ("Peak RAM".equals(v.label)) ram = v;
                    else if ("CPU Time".equals(v.label)) cpu = v;
                }
                StringBuilder line = new StringBuilder(card.codec).append(" ").append(card.operation.toLowerCase(java.util.Locale.US)).append(": ");
                java.util.List<String> parts = new java.util.ArrayList<>();
                if (speed != null && !speed.note.startsWith("Not comparable")) parts.add(speed.note);
                if (ram != null && !ram.note.startsWith("Not comparable")) parts.add(ram.note + " RAM");
                if (cpu != null && !cpu.note.startsWith("Not comparable")) parts.add(cpu.note + " CPU");
                if (!parts.isEmpty()) {
                    line.append(android.text.TextUtils.join(" · ", parts));
                    out.add(line.toString());
                }
            }
        } else {
            out.add("No comparable HW vs SW benchmark pairs yet. Stop Jellyfin and tap RUN ALL.");
        }
        if (pathStats != null && !pathStats.isEmpty()) {
            PlaybackPathStat best = null;
            for (PlaybackPathStat ps : pathStats) {
                if (best == null || ps.avgStalls < best.avgStalls) best = ps;
            }
            if (best != null) {
                out.add(String.format(java.util.Locale.US, "Most reliable measured playback path: %s (%.1f avg stalls across %d session%s).",
                        best.path, best.avgStalls, best.sessions, best.sessions == 1 ? "" : "s"));
            }
        }
        if (crashes > 0) out.add(crashes + " crash(es) recorded. Check Server Health & Speed in Details.");
        else if (lmk > 0) out.add("0 crashes, " + lmk + " Android low-memory kill(s) recorded under heavy load.");
        else out.add("0 crashes and 0 server low-memory kills in the rolling window.");
        return out;
    }

    public static final class BenchViewData {
        public final String deviceLabel;
        public final String countsLine;
        public final int totalMovies;
        public final int totalStarts;
        public final java.util.List<String> activeNow;
        public final java.util.List<MetricRow> healthRows;
        public final java.util.List<MetricRow> memoryPowerRows;
        public final java.util.List<MetricRow> libraryTranscodeRows;
        public final java.util.List<MovieCard> movies;
        public final java.util.List<ComparisonRow> firstVsLatest;
        public final java.util.List<ComparisonRow> otherComparisons;
        public final java.util.List<StartEntry> starts;
        public final java.util.List<MetricRow> speedTests;
        public final java.util.List<String> conclusions;
        public final java.util.List<HwSwComparisonCard> hwSwComparisons;
        public final java.util.List<PlaybackPathStat> pathBreakdown;
        public final java.util.List<MetricRow> codecCapabilities;
        public final ModeDurationTotals modeDurationTotals;
        public BenchViewData(String deviceLabel, String countsLine, int totalMovies, int totalStarts,
                             java.util.List<String> activeNow,
                             java.util.List<MetricRow> healthRows,
                             java.util.List<MetricRow> memoryPowerRows,
                             java.util.List<MetricRow> libraryTranscodeRows,
                             java.util.List<MovieCard> movies,
                             java.util.List<ComparisonRow> firstVsLatest,
                             java.util.List<ComparisonRow> otherComparisons,
                             java.util.List<StartEntry> starts,
                             java.util.List<MetricRow> speedTests) {
            this(deviceLabel, countsLine, totalMovies, totalStarts, activeNow, healthRows,
                    memoryPowerRows, libraryTranscodeRows, movies, firstVsLatest, otherComparisons,
                    starts, speedTests, java.util.Collections.emptyList(),
                    java.util.Collections.emptyList(), java.util.Collections.emptyList(),
                    java.util.Collections.emptyList(),
                    new ModeDurationTotals(0L, 0L, 0L, 0L, 0L, 0L));
        }
        public BenchViewData(String deviceLabel, String countsLine, int totalMovies, int totalStarts,
                             java.util.List<String> activeNow,
                             java.util.List<MetricRow> healthRows,
                             java.util.List<MetricRow> memoryPowerRows,
                             java.util.List<MetricRow> libraryTranscodeRows,
                             java.util.List<MovieCard> movies,
                             java.util.List<ComparisonRow> firstVsLatest,
                             java.util.List<ComparisonRow> otherComparisons,
                             java.util.List<StartEntry> starts,
                             java.util.List<MetricRow> speedTests,
                             java.util.List<String> conclusions,
                             java.util.List<HwSwComparisonCard> hwSwComparisons,
                             java.util.List<PlaybackPathStat> pathBreakdown,
                             java.util.List<MetricRow> codecCapabilities) {
            this(deviceLabel, countsLine, totalMovies, totalStarts, activeNow, healthRows,
                    memoryPowerRows, libraryTranscodeRows, movies, firstVsLatest, otherComparisons,
                    starts, speedTests, conclusions, hwSwComparisons, pathBreakdown, codecCapabilities,
                    new ModeDurationTotals(0L, 0L, 0L, 0L, 0L, 0L));
        }
        public BenchViewData(String deviceLabel, String countsLine, int totalMovies, int totalStarts,
                             java.util.List<String> activeNow,
                             java.util.List<MetricRow> healthRows,
                             java.util.List<MetricRow> memoryPowerRows,
                             java.util.List<MetricRow> libraryTranscodeRows,
                             java.util.List<MovieCard> movies,
                             java.util.List<ComparisonRow> firstVsLatest,
                             java.util.List<ComparisonRow> otherComparisons,
                             java.util.List<StartEntry> starts,
                             java.util.List<MetricRow> speedTests,
                             java.util.List<String> conclusions,
                             java.util.List<HwSwComparisonCard> hwSwComparisons,
                             java.util.List<PlaybackPathStat> pathBreakdown,
                             java.util.List<MetricRow> codecCapabilities,
                             ModeDurationTotals modeDurationTotals) {
            this.deviceLabel = deviceLabel; this.countsLine = countsLine;
            this.totalMovies = totalMovies; this.totalStarts = totalStarts;
            this.activeNow = activeNow; this.healthRows = healthRows;
            this.memoryPowerRows = memoryPowerRows; this.libraryTranscodeRows = libraryTranscodeRows;
            this.movies = movies; this.firstVsLatest = firstVsLatest;
            this.otherComparisons = otherComparisons; this.starts = starts; this.speedTests = speedTests;
            this.conclusions = conclusions; this.hwSwComparisons = hwSwComparisons;
            this.pathBreakdown = pathBreakdown; this.codecCapabilities = codecCapabilities;
            this.modeDurationTotals = modeDurationTotals;
        }
    }

    public static BenchViewData buildBenchViewData(Context context, java.util.List<String> activeLines) throws Exception {
        try { TranscodeLogTracker.scanIfDue(context); } catch (RuntimeException ignored) {}
        synchronized (LOCK) {
            JSONArray events = read(file(context, "events"));
            JSONArray samples = read(file(context, "samples"));
            JSONArray benchmarks = read(file(context, "benchmarks"));
            JSONArray reports = read(file(context, "reports"));
            JSONObject baselines = syncBaselinesLocked(context, events, samples, reports, benchmarks);
            java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US);

            java.util.List<MetricRow> healthRows = new java.util.ArrayList<>();
            java.util.List<MetricRow> memoryPowerRows = new java.util.ArrayList<>();
            java.util.List<MetricRow> libraryRows = new java.util.ArrayList<>();
            java.util.List<MovieCard> movieCards = new java.util.ArrayList<>();
            java.util.List<StartEntry> startEntries = new java.util.ArrayList<>();
            java.util.List<ComparisonRow> otherComparisons = new java.util.ArrayList<>();
            java.util.List<MetricRow> speedRows = new java.util.ArrayList<>();

            // Starts + crashes + scans
            java.util.List<JSONObject> startEvents = new java.util.ArrayList<>();
            java.util.List<Double> startSecs = new java.util.ArrayList<>();
            int lmk = 0, cachedEvictions = 0, webviewExits = 0, crashes = 0, anrs = 0, restarts = 0, ffmpegJobCount = 0;
            java.util.Set<String> seenFfmpegJobs = new java.util.HashSet<>();
            java.util.Set<String> seenExitKeys = new java.util.HashSet<>();
            java.util.Set<String> seenHttpKeys = new java.util.HashSet<>();
            JSONObject lastCore = null, lastScan = null, prevScan = null, lastSplash = null;
            for (int i = 0; i < events.length(); i++) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) continue;
                String t = e.optString("type", "");
                if ("startup_http_ready".equals(t) && e.has("totalMs") && !e.isNull("totalMs")) {
                    int appPid = e.optInt("appPid", -1);
                    int gen = e.optInt("launchGeneration", -1);
                    if (appPid > 0 && gen > 0 && !seenHttpKeys.add(appPid + ":" + gen)) continue;
                    startEvents.add(e);
                    startSecs.add(e.optDouble("totalMs") / 1000.0);
                } else if ("startup_core_complete".equals(t)) {
                    if (e.optDouble("msFromLaunch", -1.0) <= CORE_INIT_ANOMALY_MS) lastCore = e;
                } else if ("library_scan_completed".equals(t)) {
                    prevScan = lastScan;
                    lastScan = e;
                } else if ("splashscreen_post_scan".equals(t)) {
                    lastSplash = e;
                } else if ("android_process_exit".equals(t)) {
                    String dk = e.optString("dedupKey", "");
                    if (!dk.isEmpty() && !seenExitKeys.add(dk)) continue;
                    String procName = e.optString("processName", "");
                    if (procName.contains(":sandboxed_process")) {
                        webviewExits++;
                        continue;
                    }
                    String r = e.optString("reason", "");
                    int imp = e.optInt("importance", -1);
                    if ("low_memory".equals(r)) {
                        if (imp <= 0 || isServerForegroundImportance(imp)) lmk++;
                        else cachedEvictions++;
                    }
                    else if ("crash".equals(r) || "native_crash".equals(r)) crashes++;
                    else if ("anr".equals(r)) anrs++;
                } else if ("jellyfin_auto_restart_scheduled".equals(t)
                        || "sticky_service_recreated".equals(t)
                        || "jellyfin_internal_restart".equals(t)
                        || "restart_scheduled".equals(t)
                        || "native_exit_unexpected".equals(t)) {
                    restarts++;
                } else if ("ffmpeg_job_observed".equals(t)) {
                    if (seenFfmpegJobs.add(ffmpegJobIdentity(e))) {
                        ffmpegJobCount++;
                    }
                }
            }

            if (!startEvents.isEmpty()) {
                double latestSec = startSecs.get(startSecs.size() - 1);
                com.fishbowl.app.core.StartupProfiler.Stats httpStats =
                        com.fishbowl.app.core.StartupProfiler.computeStats(startSecs);
                StartupCoreFilter coreFilter = filterValidStartupCoreEvents(events);
                com.fishbowl.app.core.StartupProfiler.Stats coreStats =
                        com.fishbowl.app.core.StartupProfiler.computeStats(coreFilter.validSeconds);
                if (coreFilter.lastValidEvent != null) lastCore = coreFilter.lastValidEvent;
                String note = httpStats != null
                        ? String.format(java.util.Locale.US, "Min %.2fs · Med %.2fs · P95 %.2fs · %d starts",
                                httpStats.min, httpStats.median, httpStats.p95, httpStats.count)
                        : (startSecs.size() + " starts saved");
                if (lastCore != null) {
                    note += String.format(java.util.Locale.US, " · Full %.1fs", lastCore.optDouble("msFromLaunch") / 1000.0);
                    if (coreStats != null && coreStats.count > 1) {
                        note += String.format(java.util.Locale.US, " (med %.1fs)", coreStats.median);
                    }
                }
                healthRows.add(new MetricRow("Server Start Time",
                        String.format(java.util.Locale.US, "%.2fs", latestSec), note,
                        latestSec <= 8.0 ? 1 : (latestSec <= 15.0 ? 0 : 2)));
                for (int i = startEvents.size() - 1; i >= 0; i--) {
                    JSONObject se = startEvents.get(i);
                    boolean fast = se.optBoolean("fastPath", false);
                    String kind = nonEmpty(se, "startupKind");
                    String ctx = se.has("appInForeground") && !se.isNull("appInForeground")
                            ? (se.optBoolean("appInForeground") ? "Foreground" : "Background")
                            : "Unknown";
                    StringBuilder d = new StringBuilder();
                    if (!kind.isEmpty()) d.append(kind.equals("warm") ? "Warm" : "Cold").append(" · ");
                    d.append(fast ? "Fast DB" : "Full DB").append(" · ").append(ctx);
                    if (se.has("prelaunchMs") && !se.isNull("prelaunchMs")) {
                        d.append(" · pre ").append(se.optLong("prelaunchMs")).append("ms");
                    }
                    String skip = nonEmpty(se, "fastPathSkipReason");
                    if (!fast && !skip.isEmpty()) d.append(" (").append(skip).append(')');
                    String ver = nonEmpty(se, "appVersion");
                    if (!ver.isEmpty()) d.append(" · v").append(ver);
                    startEntries.add(new StartEntry(
                            i + 1, i == 0, i == startEvents.size() - 1,
                            shortTime(df, se.optLong("timeMs")),
                            String.format(java.util.Locale.US, "%.2fs", startSecs.get(i)),
                            d.toString()));
                }
                if (startSecs.size() >= 2) {
                    double prevSec = startSecs.get(startSecs.size() - 2);
                    double currSec = startSecs.get(startSecs.size() - 1);
                    otherComparisons.add(new ComparisonRow(
                            "Start (Prev vs Latest)",
                            String.format(java.util.Locale.US, "%.2fs", prevSec),
                            String.format(java.util.Locale.US, "%.2fs", currSec),
                            formatDeltaSeconds(prevSec, currSec),
                            "Prev", "Latest",
                            Math.abs(currSec - prevSec) < 0.05 ? 0 : (currSec < prevSec ? 1 : 2)));
                }
            } else {
                healthRows.add(new MetricRow("Server Start Time", "No starts yet",
                        "Start the server once to begin tracking", 0));
            }

            // Health & uptime & power/memory averages
            int hOk = 0, hTot = 0, hLatN = 0, idleN = 0, playN = 0, scrOnN = 0, scrOffN = 0, chgOnN = 0, chgOffN = 0;
            double hSum = 0, idleCpu = 0, playCpu = 0, scrOnCpu = 0, scrOffCpu = 0, pssSum = 0, swapSum = 0, peakTemp = -1;
            int pssN = 0, swapN = 0;
            long maxUptime = 0L;
            JSONObject lastSample = samples.length() > 0 ? samples.optJSONObject(samples.length() - 1) : null;
            for (int i = 0; i < samples.length(); i++) {
                JSONObject s = samples.optJSONObject(i);
                if (s == null) continue;
                if (s.has("healthHttpStatus") && !s.isNull("healthHttpStatus")) {
                    hTot++;
                    if (s.optInt("healthHttpStatus") == 200) hOk++;
                } else if (s.has("healthProbeError")) hTot++;
                if (s.has("healthLatencyMs") && !s.isNull("healthLatencyMs")) {
                    hSum += s.optDouble("healthLatencyMs");
                    hLatN++;
                }
                maxUptime = Math.max(maxUptime, s.optLong("uptimeSeconds", 0L));
                JSONObject jf = s.optJSONObject("jellyfinProcess");
                double cpu = (jf != null && jf.has("cpuPercentAllCores") && !jf.isNull("cpuPercentAllCores"))
                        ? jf.optDouble("cpuPercentAllCores") : 0.0;
                if (s.has("sessionCount") && !s.isNull("sessionCount")) {
                    if (s.optInt("sessionCount") > 0) { playN++; playCpu += cpu; }
                    else { idleN++; idleCpu += cpu; }
                }
                if (s.has("combinedPssKiB") && !s.isNull("combinedPssKiB")) {
                    pssSum += s.optDouble("combinedPssKiB") / 1024.0; pssN++;
                }
                if (s.has("combinedSwapPssKiB") && !s.isNull("combinedSwapPssKiB")) {
                    swapSum += s.optDouble("combinedSwapPssKiB") / 1024.0; swapN++;
                }
                JSONObject dev = s.optJSONObject("device");
                if (dev != null) {
                    if (dev.has("screenInteractive") && !dev.isNull("screenInteractive")) {
                        if (dev.optBoolean("screenInteractive")) { scrOnN++; scrOnCpu += cpu; }
                        else { scrOffN++; scrOffCpu += cpu; }
                    }
                    if (dev.has("plugged") && !dev.isNull("plugged")) {
                        if (dev.optBoolean("plugged")) chgOnN++;
                        else chgOffN++;
                    }
                    if (dev.has("batteryTempC") && !dev.isNull("batteryTempC")) {
                        peakTemp = Math.max(peakTemp, dev.optDouble("batteryTempC"));
                    }
                }
            }

            if (hTot > 0) {
                double pct = hOk * 100.0 / hTot;
                double avgMs = hLatN > 0 ? (hSum / hLatN) : 0.0;
                String pctStr = (hOk == hTot) ? "100%"
                        : String.format(java.util.Locale.US, "%.1f%%", Math.floor(pct * 10.0) / 10.0);
                String avgPart = hLatN > 0
                        ? String.format(java.util.Locale.US, "Average response %.0f ms", avgMs)
                        : "Average response n/a";
                healthRows.add(new MetricRow("Health Checks",
                        String.format(java.util.Locale.US, "%d / %d OK (%s)", hOk, hTot, pctStr),
                        avgPart + " · Max uptime " + formatDurationShort(maxUptime * 1000L),
                        pct >= 99.0 ? 1 : 2));
            } else {
                healthRows.add(new MetricRow("Health Checks", "Waiting",
                        "Checks run automatically every minute while server is on", 0));
            }

            String stabilityVal = crashes == 0 && anrs == 0 && restarts == 0
                    ? (lmk == 0 ? "Stable (0 server LMK)" : lmk + " server LMK" + (lmk == 1 ? "" : "s"))
                    : crashes + " crash · " + anrs + " freeze · " + lmk + " server LMK";
            long lifeLmk = Math.max(lmk, getLifetimeCounter(context, "serverLmk"));
            long lifeCached = Math.max(cachedEvictions, getLifetimeCounter(context, "cachedEvictions"));
            long lifeRestarts = Math.max(restarts, getLifetimeCounter(context, "restarts"));
            long lifeStarts = Math.max(startEvents.size(), getLifetimeCounter(context, "starts"));
            String stabilityNote = "Unexpected restarts: " + restarts
                    + " · Cached UI evictions: " + cachedEvictions
                    + (webviewExits > 0 ? " · WebView sandbox: " + webviewExits : "")
                    + " (rolling " + LIMIT_EVENTS + " events)";
            if (lifeLmk > lmk || lifeCached > cachedEvictions || lifeRestarts > restarts || lifeStarts > startEvents.size()) {
                stabilityNote += " · Lifetime: " + lifeLmk + " server LMK · " + lifeCached
                        + " UI evictions · " + lifeStarts + " starts";
            }
            healthRows.add(new MetricRow("Stability", stabilityVal, stabilityNote,
                    (crashes > 0 || anrs > 0) ? 3 : (lmk > 0 || restarts > 0 ? 2 : 1)));

            // Memory & power
            if (lastSample != null && lastSample.has("combinedPssKiB") && !lastSample.isNull("combinedPssKiB")) {
                double curPss = lastSample.optDouble("combinedPssKiB") / 1024.0;
                double curSwap = lastSample.optDouble("combinedSwapPssKiB", 0.0) / 1024.0;
                String note = pssN > 0
                        ? String.format(java.util.Locale.US, "Average %.0f MB RAM + %.0f MB swap",
                                pssSum / pssN, swapN > 0 ? swapSum / swapN : 0.0)
                        : "Fishbowl app + Jellyfin combined";
                memoryPowerRows.add(new MetricRow("Memory (Latest)",
                        String.format(java.util.Locale.US, "%.0f MB RAM + %.0f MB swap", curPss, curSwap), note, 0));
            } else {
                memoryPowerRows.add(new MetricRow("Memory", "No samples yet",
                        "Recorded automatically while the server runs", 0));
            }
            if (idleN > 0 || playN > 0) {
                String cpuVal;
                if (idleN > 0 && playN > 0) {
                    cpuVal = String.format(java.util.Locale.US, "Idle %.2f%% · Playing %.2f%%",
                            idleCpu / idleN, playCpu / playN);
                } else if (idleN > 0) {
                    cpuVal = String.format(java.util.Locale.US, "Idle %.2f%%", idleCpu / idleN);
                } else {
                    cpuVal = String.format(java.util.Locale.US, "Playing %.2f%%", playCpu / playN);
                }
                String note = idleN + " min idle · " + playN + " min playing";
                memoryPowerRows.add(new MetricRow("CPU Usage", cpuVal, note, 0));
            }
            if (scrOnN > 0 && scrOffN > 0) {
                otherComparisons.add(new ComparisonRow(
                        "CPU (Screen On vs Off)",
                        String.format(java.util.Locale.US, "%.2f%% (%d min)", scrOnCpu / scrOnN, scrOnN),
                        String.format(java.util.Locale.US, "%.2f%% (%d min)", scrOffCpu / scrOffN, scrOffN),
                        String.format(java.util.Locale.US, "%+.2f%% with screen off",
                                (scrOffCpu / scrOffN) - (scrOnCpu / scrOnN)),
                        "On", "Off",
                        0));
            }
            BatteryDrainStats bds = computeBatteryDrainStats(samples);
            String batVal = formatBatteryDrainValue(bds);
            String batNote = "Unplugged " + chgOffN + " min · Charging " + chgOnN + " min"
                    + (peakTemp > 0 ? String.format(java.util.Locale.US, " · Peak bat %.1f C", peakTemp) : "")
                    + (bds.counterDrainUahPerHr != null ? " · % uses 1% steps; mAh/hr uses charge counter" : "")
                    + " · Therm uses skin headroom";
            memoryPowerRows.add(new MetricRow("Battery & Temp", batVal, batNote,
                    peakTemp >= 42.0 ? 2 : 0));

            // Library & transcoding
            if (lastScan != null) {
                int scanSec = lastScan.optInt("durationSeconds", 0);
                String note = lastSplash != null
                        ? "Splash artwork took " + lastSplash.optInt("durationSeconds", 0) + "s"
                        : "Automatic or manual scan";
                libraryRows.add(new MetricRow("Last Library Scan", scanSec + "s", note, scanSec <= 2 ? 1 : 0));
                if (prevScan != null) {
                    int p = prevScan.optInt("durationSeconds", 0);
                    otherComparisons.add(new ComparisonRow("Library Scan (Prev vs Latest)",
                            p + "s", scanSec + "s", formatDeltaIntSeconds(p, scanSec),
                            "Prev", "Latest",
                            scanSec == p ? 0 : (scanSec < p ? 1 : 2)));
                }
            } else {
                libraryRows.add(new MetricRow("Last Library Scan", "None recorded yet",
                        "Tap Scan Library on Home to measure scan speed", 0));
            }

            try {
                com.fishbowl.app.JellyfinEncodingConfig.EncodingOptions enc =
                        com.fishbowl.app.JellyfinEncodingConfig.loadEncodingConfig(context);
                boolean hwActive = !com.fishbowl.app.JellyfinEncodingConfig.HW_ACCEL_NONE
                        .equalsIgnoreCase(enc.hardwareAccelerationType);
                com.fishbowl.app.core.HardwareAccelerationPolicy.Capabilities caps =
                        com.fishbowl.app.core.HardwareAccelerationPolicy.probeRuntimeCapabilities(context);
                String gate = com.fishbowl.app.core.HardwareAccelerationPolicy.gateSummary(caps);
                libraryRows.add(new MetricRow("Video Transcoding",
                        hwActive ? "Hardware (" + enc.hardwareAccelerationType + ")" : "Software only",
                        friendlyHardwareReason(gate),
                        hwActive ? 1 : 0));
            } catch (RuntimeException ignored) {}

            TranscodeLogTracker.LogIssueCounts logCounts = TranscodeLogTracker.getCachedLogIssueCounts(context);
            if (ffmpegJobCount > 0 || logCounts.scannedAtMs > 0L) {
                String val = ffmpegJobCount + " FFmpeg job" + (ffmpegJobCount == 1 ? "" : "s")
                        + (logCounts.trakt422Count > 0 ? " · " + logCounts.trakt422Count + " Trakt.dll 422s" : "");
                String note = logCounts.trakt422Count > 0
                        ? "Third-party Trakt.dll rejection · check metadata IDs (not a Fishbowl fault)"
                        : (logCounts.fontDirWarnCount > 0
                                ? "Font path warnings: " + logCounts.fontDirWarnCount + " (fallback active)"
                                : "Short jobs do not prove client playback");
                libraryRows.add(new MetricRow("Runtime Log Notes", val, note, 0));
            }

            // All movies (newest first, up to 120)
            int dpN = 0, dpStall = 0, trN = 0, trStall = 0;
            for (int i = reports.length() - 1; i >= 0; i--) {
                JSONObject r = reports.optJSONObject(i);
                if (r == null) continue;
                String mode = r.optString("overallMode", "Unknown");
                boolean hadVideoTranscode = r.optBoolean("hadHwVideoTranscode", false)
                        || r.optBoolean("hadSwVideoTranscode", false)
                        || r.optLong("hwVideoTranscodeMs", 0L) > 0L
                        || r.optLong("swVideoTranscodeMs", 0L) > 0L;
                int stalls = r.optInt("stallEvents");
                if (!hadVideoTranscode && ("Direct Play".equals(mode) || "Direct Stream".equals(mode))) { dpN++; dpStall += stalls; }
                else if ("Transcoding".equals(mode) || hadVideoTranscode) { trN++; trStall += stalls; }
                String title = nonEmpty(r, "mediaTitle", "mediaType");
                if (title.isEmpty()) title = "Playback session";
                String verdict = r.optString("verdict", "Tracking");
                int tone = "Smooth".equals(verdict) ? 1 : (("Throttled".equals(verdict) || "Interrupted".equals(verdict)) ? 3 : 2);
                String fmt = nonEmpty(r, "formatSummary");
                String conv = nonEmpty(r, "conversionSummary");
                if (!conv.isEmpty()) fmt = (fmt.isEmpty() ? "" : fmt + " · ") + "Converted: " + conv;
                StringBuilder st = new StringBuilder();
                st.append(formatDurationShort(r.optLong("durationMs")))
                        .append(" · Stalls: ").append(stalls)
                        .append(" · Pauses: ").append(r.optInt("pauseEvents"));
                if (r.optInt("seekEvents") > 0) st.append(" · Seeks: ").append(r.optInt("seekEvents"));
                StringBuilder devLine = new StringBuilder();
                devLine.append(shortTime(df, r.optLong("startedAtMs")));
                String dn = nonEmpty(r, "deviceName", "clientName");
                if (!dn.isEmpty()) devLine.append(" · ").append(dn);
                if (r.has("batteryStartPct") && !r.isNull("batteryStartPct")
                        && r.has("batteryEndPct") && !r.isNull("batteryEndPct")) {
                    devLine.append(String.format(java.util.Locale.US, " · Battery %.0f%% to %.0f%%",
                            r.optDouble("batteryStartPct"), r.optDouble("batteryEndPct")));
                }
                if (r.has("batteryTempPeakC") && !r.isNull("batteryTempPeakC")) {
                    devLine.append(String.format(java.util.Locale.US, " · Peak %.1f C", r.optDouble("batteryTempPeakC")));
                }
                String pathBadge = classifyPlaybackPath(r);
                movieCards.add(new MovieCard(title, shortTime(df, r.optLong("startedAtMs")),
                        pathBadge + " · " + verdict, fmt, st.toString(), devLine.toString(), tone));
            }
            if (dpN > 0 && trN > 0) {
                otherComparisons.add(new ComparisonRow(
                        "Direct Play vs Transcoding",
                        String.format(java.util.Locale.US, "Direct: %.1f stalls avg (%d)", dpStall / (double) dpN, dpN),
                        String.format(java.util.Locale.US, "Transcode: %.1f stalls avg (%d)", trStall / (double) trN, trN),
                        dpStall / (double) dpN <= trStall / (double) trN ? "Direct Play smoother" : "Check playback",
                        "", "",
                        0));
            }

            // Speed tests (newest first) + FFmpeg MediaCodec vs SW comparisons
            java.util.Map<String, Double> latestSwDec = new java.util.LinkedHashMap<>();
            java.util.Map<String, Double> latestFfHwDec = new java.util.LinkedHashMap<>();
            JSONObject latestEncHw = null, latestEncSw = null;
            for (int i = benchmarks.length() - 1; i >= 0; i--) {
                JSONObject b = benchmarks.optJSONObject(i);
                if (b == null) continue;
                String type = b.optString("type", "");
                if ("codec_inventory".equals(type) || "decode_fixture".equals(type) || "idle_snapshot".equals(type)) continue;
                if ("completed".equals(b.optString("status")) && b.has("speedX") && !b.isNull("speedX")) {
                    if ("synthetic_encode".equals(type)) {
                        String enc = b.optString("encoder", "");
                        if ("h264_mediacodec".equals(enc) && latestEncHw == null) latestEncHw = b;
                        else if ("libx264".equals(enc) && latestEncSw == null) latestEncSw = b;
                    } else {
                        String be = b.optString("backend", "");
                        String sc = b.optString("sourceCodec", "");
                        if ("software".equals(be) && !sc.isEmpty() && !latestSwDec.containsKey(sc)) {
                            latestSwDec.put(sc, b.optDouble("speedX"));
                        } else if ("ffmpeg_mediacodec".equals(be) && !sc.isEmpty() && !latestFfHwDec.containsKey(sc)) {
                            latestFfHwDec.put(sc, b.optDouble("speedX"));
                        }
                    }
                }
                String label = friendlyCodecTestName(nonEmpty(b, "backend", "type") + " · "
                        + nonEmpty(b, "encoder", "decoder", "codec", "sourceCodec"));
                String status = b.optString("status", "unknown");
                String val = b.has("speedX") && !b.isNull("speedX")
                        ? String.format(java.util.Locale.US, "%.2fx", b.optDouble("speedX"))
                        : status.replace('_', ' ');
                String note = shortTime(df, b.optLong("timeMs"));
                if (b.has("peakRssKiB") && !b.isNull("peakRssKiB")) {
                    note += String.format(java.util.Locale.US, " · %.0f MB peak", b.optDouble("peakRssKiB") / 1024.0);
                }
                if (b.has("failureCategory") && !b.isNull("failureCategory")) {
                    note += " · " + b.optString("failureCategory").replace('_', ' ');
                }
                int tone = "completed".equals(status) ? 1 : ("failed".equals(status) ? 3 : 0);
                speedRows.add(new MetricRow(label, val, note, tone));
            }
            for (java.util.Map.Entry<String, Double> e : latestFfHwDec.entrySet()) {
                Double swSpeed = latestSwDec.get(e.getKey());
                if (swSpeed == null || swSpeed <= 0.0) continue;
                double hwSpeed = e.getValue();
                double ratio = hwSpeed / swSpeed;
                String delta = Math.abs(ratio - 1.0) < 0.01 ? "About equal"
                        : (ratio > 1.0 ? String.format(java.util.Locale.US, "%.2fx faster", ratio)
                                       : String.format(java.util.Locale.US, "%.2fx slower", swSpeed / hwSpeed));
                otherComparisons.add(new ComparisonRow(
                        e.getKey().toUpperCase(java.util.Locale.US) + " Decode (FFmpeg HW vs SW)",
                        String.format(java.util.Locale.US, "%.2fx", hwSpeed),
                        String.format(java.util.Locale.US, "%.2fx", swSpeed),
                        delta, "HW", "SW", 0));
            }
            if (latestEncHw != null && latestEncSw != null) {
                double hwSp = latestEncHw.optDouble("speedX");
                double swSp = latestEncSw.optDouble("speedX");
                double diffMb = (latestEncHw.optDouble("peakRssKiB", 0) - latestEncSw.optDouble("peakRssKiB", 0)) / 1024.0;
                String delta = swSp > 0.0
                        ? String.format(java.util.Locale.US, "%.2fx %s%s",
                                hwSp >= swSp ? hwSp / swSp : swSp / hwSp,
                                hwSp >= swSp ? "faster" : "slower",
                                Math.abs(diffMb) >= 1.0 ? String.format(java.util.Locale.US, " · %+.0f MB", diffMb) : "")
                        : "Compared";
                otherComparisons.add(new ComparisonRow(
                        "H264 Encode (FFmpeg HW vs libx264)",
                        String.format(java.util.Locale.US, "%.2fx", hwSp),
                        String.format(java.util.Locale.US, "%.2fx", swSp),
                        delta, "HW", "SW", 0));
            }

            java.util.List<ComparisonRow> firstVsLatest = buildFirstVsLatestRows(baselines, events, samples, benchmarks, reports);
            java.util.List<HwSwComparisonCard> hwSwCards = buildHwSwComparisons(benchmarks);
            java.util.List<PlaybackPathStat> pathStats = buildPlaybackPathBreakdown(reports);
            ModeDurationTotals modeTotals = buildModeDurationTotals(reports);
            java.util.List<String> conclusions = buildPerformanceConclusions(hwSwCards, pathStats, crashes, lmk);
            java.util.List<MetricRow> capRows = new java.util.ArrayList<>();
            JSONObject latestInv = null;
            for (int i = benchmarks.length() - 1; i >= 0; i--) {
                JSONObject b = benchmarks.optJSONObject(i);
                if (b != null && "codec_inventory".equals(b.optString("type"))) {
                    latestInv = b;
                    break;
                }
            }
            JSONArray capArr = latestInv != null ? latestInv.optJSONArray("androidHardwareCodecs") : null;
            if (capArr == null || capArr.length() == 0) {
                try {
                    capArr = NativeDecodeProbe.probeCodecInventory(
                            new String[]{"video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01"});
                } catch (Throwable ignored) {}
            }
            if (capArr != null) {
                for (int i = 0; i < Math.min(20, capArr.length()); i++) {
                    JSONObject c = capArr.optJSONObject(i);
                    if (c == null) continue;
                    String role = c.optBoolean("encoder") ? "ENC" : "DEC";
                    int mw = c.optInt("maxWidth");
                    int mh = c.optInt("maxHeight");
                    String val = (mw > 0 && mh > 0) ? (mw + "x" + mh) : "Advertised";
                    if (c.has("maxFrameRate") && !c.isNull("maxFrameRate")) {
                        val += " @" + c.optInt("maxFrameRate") + "fps";
                    }
                    capRows.add(new MetricRow(
                            role + " · " + c.optString("name"),
                            val,
                            c.optString("mime") + " (advertised capability, not measured speed)",
                            0));
                }
            }
            String deviceLabel = Build.MODEL + " · " + chipsetLabel() + " · Android " + Build.VERSION.RELEASE;
            int uniqueTitles = countUniqueMediaTitles(reports);
            String countsLine = reports.length() + " sessions (" + uniqueTitles + " unique) · "
                    + startEvents.size() + " starts · "
                    + samples.length() + " min data · " + speedRows.size() + " speed tests";
            java.util.List<String> safeActive = activeLines != null
                    ? new java.util.ArrayList<>(activeLines) : java.util.Collections.emptyList();

            return new BenchViewData(deviceLabel, countsLine, reports.length(), startEvents.size(),
                    safeActive, healthRows, memoryPowerRows, libraryRows, movieCards,
                    firstVsLatest, otherComparisons, startEntries, speedRows,
                    conclusions, hwSwCards, pathStats, capRows, modeTotals);
        }
    }

    static String compareLatestBenchmarks(JSONArray benchmarks) {
        if (benchmarks == null || benchmarks.length() < 2) return "";
        java.util.Map<String, JSONObject[]> latestTwo = new java.util.LinkedHashMap<>();
        for (int i = benchmarks.length() - 1; i >= 0; i--) {
            JSONObject item = benchmarks.optJSONObject(i);
            if (item == null) continue;
            String type = item.optString("type", "");
            if ("codec_inventory".equals(type) || "decode_fixture".equals(type) || "idle_snapshot".equals(type)) continue;
            if (!"completed".equals(item.optString("status"))) continue;
            String key = nonEmpty(item, "backend", "type") + " · "
                    + nonEmpty(item, "encoder", "decoder", "codec", "sourceCodec");
            JSONObject[] pair = latestTwo.get(key);
            if (pair == null) {
                pair = new JSONObject[]{item, null};
                latestTwo.put(key, pair);
            } else if (pair[1] == null) {
                pair[1] = item;
            }
        }
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, JSONObject[]> e : latestTwo.entrySet()) {
            JSONObject[] pair = e.getValue();
            if (pair[1] == null) continue;
            if (pair[0].isNull("speedX") || pair[1].isNull("speedX")
                    || !pair[0].has("speedX") || !pair[1].has("speedX")) continue;
            double nowSpeed = pair[0].optDouble("speedX");
            double prevSpeed = pair[1].optDouble("speedX");
            sb.append(e.getKey()).append(": ")
                    .append(String.format(java.util.Locale.US, "%.2fx vs %.2fx (%+.2fx)",
                            nowSpeed, prevSpeed, nowSpeed - prevSpeed));
            if (pair[0].has("peakRssKiB") && pair[1].has("peakRssKiB")
                    && !pair[0].isNull("peakRssKiB") && !pair[1].isNull("peakRssKiB")) {
                double nowRss = pair[0].optDouble("peakRssKiB");
                double prevRss = pair[1].optDouble("peakRssKiB");
                sb.append(String.format(java.util.Locale.US, " · RSS %+.0f KiB", nowRss - prevRss));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    static final class StartupCoreFilter {
        final java.util.List<Double> validSeconds = new java.util.ArrayList<>();
        int duplicateOrRestartCount = 0;
        int anomalousCount = 0;
        double maxFlaggedSec = 0.0;
        JSONObject lastValidEvent = null;
    }

    static StartupCoreFilter filterValidStartupCoreEvents(JSONArray events) {
        StartupCoreFilter result = new StartupCoreFilter();
        if (events == null) return result;
        java.util.Set<String> seenGenKeys = new java.util.HashSet<>();
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e == null || !"startup_core_complete".equals(e.optString("type", ""))) continue;
            if (!e.has("msFromLaunch") || e.isNull("msFromLaunch")) continue;
            double ms = e.optDouble("msFromLaunch", -1.0);
            if (Double.isNaN(ms) || Double.isInfinite(ms) || ms < 0.0) {
                result.anomalousCount++;
                continue;
            }
            double sec = ms / 1000.0;
            int appPid = e.optInt("appPid", -1);
            int gen = e.optInt("launchGeneration", -1);
            if (appPid > 0 && gen > 0) {
                String genKey = appPid + ":" + gen;
                if (!seenGenKeys.add(genKey)) {
                    result.duplicateOrRestartCount++;
                    result.maxFlaggedSec = Math.max(result.maxFlaggedSec, sec);
                    continue;
                }
            }
            if (ms > CORE_INIT_ANOMALY_MS) {
                result.anomalousCount++;
                result.maxFlaggedSec = Math.max(result.maxFlaggedSec, sec);
                continue;
            }
            result.validSeconds.add(sec);
            result.lastValidEvent = e;
        }
        return result;
    }

    static String ffmpegJobIdentity(JSONObject e) {
        if (e == null) return "";
        String jk = nonEmpty(e, "jobKey");
        if (!jk.isEmpty()) return jk;
        return nonEmpty(e, "logStamp") + "|" + nonEmpty(e, "category") + "|"
                + nonEmpty(e, "vcodec") + "|" + nonEmpty(e, "acodec");
    }

    static String buildStartupAndShutdownStats(JSONArray events) {
        if (events == null || events.length() == 0) return "";
        java.util.List<Double> allHttp = new java.util.ArrayList<>();
        java.util.List<Double> coldHttp = new java.util.ArrayList<>();
        java.util.List<Double> warmHttp = new java.util.ArrayList<>();
        java.util.List<Double> recoveryHttp = new java.util.ArrayList<>();
        java.util.List<Double> serverHttpOnly = new java.util.ArrayList<>();
        java.util.List<Double> fastHttp = new java.util.ArrayList<>();
        java.util.List<Double> fullHttp = new java.util.ArrayList<>();
        java.util.Set<String> seenHttpGenKeys = new java.util.HashSet<>();
        int dupHttpCount = 0;
        int fgStarts = 0, bgStarts = 0, failCount = 0, internalRestarts = 0;
        java.util.List<String> recentStarts = new java.util.ArrayList<>();
        java.util.List<Double> stopDurations = new java.util.ArrayList<>();
        int forceKills = 0;
        JSONObject lastStop = null;
        JSONObject lastStart = null;
        JSONObject lastBg = null;
        JSONObject lastSnap = null;
        JSONObject lastFail = null;
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e == null) continue;
            String t = e.optString("type", "");
            if ("startup_http_ready".equals(t) && e.has("totalMs") && !e.isNull("totalMs")) {
                int appPid = e.optInt("appPid", -1);
                int gen = e.optInt("launchGeneration", -1);
                if (appPid > 0 && gen > 0 && !seenHttpGenKeys.add(appPid + ":" + gen)) {
                    dupHttpCount++;
                    continue;
                }
                lastStart = e;
                double sec = e.optDouble("totalMs") / 1000.0;
                allHttp.add(sec);
                if (e.has("httpMsFromLaunch") && !e.isNull("httpMsFromLaunch")) {
                    double hSec = e.optDouble("httpMsFromLaunch") / 1000.0;
                    if (hSec >= 0.0) serverHttpOnly.add(hSec);
                }
                String kind = nonEmpty(e, "startupKind");
                if ("warm".equals(kind)) warmHttp.add(sec);
                else if ("cold".equals(kind)) coldHttp.add(sec);
                if (e.optBoolean("recovery", false)) recoveryHttp.add(sec);
                boolean fast = e.optBoolean("fastPath", false);
                if (fast) fastHttp.add(sec); else fullHttp.add(sec);
                String ctx = "n/a";
                if (e.has("appInForeground") && !e.isNull("appInForeground")) {
                    if (e.optBoolean("appInForeground")) { fgStarts++; ctx = "FG"; }
                    else { bgStarts++; ctx = "BG"; }
                }
                String recTag = e.optBoolean("recovery", false) ? "/rec" : "";
                String tag = (kind.isEmpty() ? (fast ? "fast" : "full") : (kind + "/" + (fast ? "fast" : "full"))) + recTag;
                recentStarts.add(String.format(java.util.Locale.US, "%.2fs(%s/%s)", sec, tag, ctx));
            } else if ("jellyfin_internal_restart".equals(t) || "jellyfin_internal_restart_complete".equals(t)) {
                internalRestarts++;
            } else if ("startup_bg_complete".equals(t)) {
                lastBg = e;
            } else if ("startup_resource_snapshot".equals(t)) {
                lastSnap = e;
            } else if ("startup_failed".equals(t)) {
                failCount++;
                lastFail = e;
            } else if ("jellyfin_stop_requested".equals(t)) {
                lastStop = e;
                if (e.optBoolean("forceKillRequested", false)) forceKills++;
                if (e.has("durationMs") && !e.isNull("durationMs")) {
                    stopDurations.add(e.optDouble("durationMs") / 1000.0);
                }
            }
        }
        StartupCoreFilter coreFilter = filterValidStartupCoreEvents(events);
        StringBuilder sb = new StringBuilder();
        if (!allHttp.isEmpty()) {
            com.fishbowl.app.core.StartupProfiler.Stats allStats =
                    com.fishbowl.app.core.StartupProfiler.computeStats(allHttp);
            sb.append(String.format(java.util.Locale.US,
                    "Starts (%d): min %.2fs · med %.2fs · max %.2fs",
                    allStats.count, allStats.min, allStats.median, allStats.max));
            if (fgStarts > 0 || bgStarts > 0) sb.append(" · FG ").append(fgStarts).append(" / BG ").append(bgStarts);
            sb.append('\n');
            sb.append(allStats.formatLine("HTTP Ready")).append('\n');
            com.fishbowl.app.core.StartupProfiler.Stats launchHttpStats =
                    com.fishbowl.app.core.StartupProfiler.computeStats(serverHttpOnly);
            if (launchHttpStats != null) sb.append(launchHttpStats.formatLine("Server Ready")).append('\n');
            com.fishbowl.app.core.StartupProfiler.Stats warmStats =
                    com.fishbowl.app.core.StartupProfiler.computeStats(warmHttp);
            com.fishbowl.app.core.StartupProfiler.Stats coldStats =
                    com.fishbowl.app.core.StartupProfiler.computeStats(coldHttp);
            com.fishbowl.app.core.StartupProfiler.Stats recStats =
                    com.fishbowl.app.core.StartupProfiler.computeStats(recoveryHttp);
            com.fishbowl.app.core.StartupProfiler.Stats coreStats =
                    com.fishbowl.app.core.StartupProfiler.computeStats(coreFilter.validSeconds);
            if (coldStats != null) sb.append(coldStats.formatLine("Cold Ready")).append('\n');
            if (warmStats != null) sb.append(warmStats.formatLine("Warm Ready")).append('\n');
            if (recStats != null) sb.append(recStats.formatLine("Recovery  ")).append('\n');
            if (coreStats != null) sb.append(coreStats.formatLine("Core Init ")).append('\n');
            if (coreFilter.duplicateOrRestartCount > 0 || coreFilter.anomalousCount > 0
                    || dupHttpCount > 0 || internalRestarts > 0) {
                sb.append("Flagged startup records: ");
                boolean first = true;
                if (coreFilter.duplicateOrRestartCount > 0) {
                    sb.append(coreFilter.duplicateOrRestartCount).append(" duplicate/in-process Core Init");
                    first = false;
                }
                if (coreFilter.anomalousCount > 0) {
                    if (!first) sb.append(" · ");
                    sb.append(coreFilter.anomalousCount).append(" anomalous Core Init (>120s/invalid)");
                    first = false;
                }
                if (coreFilter.maxFlaggedSec > 0.0) {
                    sb.append(String.format(java.util.Locale.US, " [max %.2fs excluded]", coreFilter.maxFlaggedSec));
                }
                if (dupHttpCount > 0) {
                    if (!first) sb.append(" · ");
                    sb.append(dupHttpCount).append(" dup HTTP Ready");
                    first = false;
                }
                if (internalRestarts > 0) {
                    if (!first) sb.append(" · ");
                    sb.append(internalRestarts).append(" internal restart event(s)");
                }
                sb.append('\n');
            }
            if (!fastHttp.isEmpty() || !fullHttp.isEmpty()) {
                sb.append("Fast vs Full: ");
                if (!fastHttp.isEmpty()) sb.append(String.format(java.util.Locale.US, "fast %.2fs (%d)",
                        avg(fastHttp), fastHttp.size()));
                if (!fastHttp.isEmpty() && !fullHttp.isEmpty()) sb.append(" · ");
                if (!fullHttp.isEmpty()) sb.append(String.format(java.util.Locale.US, "full %.2fs (%d)",
                        avg(fullHttp), fullHttp.size()));
                sb.append('\n');
            }
            if (lastStart != null) {
                sb.append("Last stages: ");
                if (lastStart.has("serviceReadyMs") && !lastStart.isNull("serviceReadyMs"))
                    sb.append("svc ").append(lastStart.optLong("serviceReadyMs")).append("ms · ");
                if (lastStart.has("prelaunchMs") && !lastStart.isNull("prelaunchMs"))
                    sb.append("pre ").append(lastStart.optLong("prelaunchMs")).append("ms (")
                      .append("rt ").append(lastStart.optLong("runtimeValidationMs")).append(", ")
                      .append("db ").append(lastStart.optLong("dbVerifyMs")).append(", ")
                      .append("env ").append(lastStart.optLong("directoryPrepMs")).append(", ")
                      .append("sym ").append(lastStart.optLong("journalSymlinkMs")).append(") · ");
                sb.append("proc ").append(lastStart.optLong("processStartMs")).append("ms");
                if (lastStart.has("portMsFromLaunch") && !lastStart.isNull("portMsFromLaunch"))
                    sb.append(" · port ").append(lastStart.optLong("portMsFromLaunch")).append("ms");
                if (lastStart.has("firstHttpMsFromLaunch") && !lastStart.isNull("firstHttpMsFromLaunch"))
                    sb.append(" · firstHttp ").append(lastStart.optLong("firstHttpMsFromLaunch")).append("ms");
                if (lastStart.has("httpMsFromLaunch") && !lastStart.isNull("httpMsFromLaunch"))
                    sb.append(" · ready ").append(lastStart.optLong("httpMsFromLaunch")).append("ms");
                String skip = nonEmpty(lastStart, "fastPathSkipReason");
                if (!skip.isEmpty()) sb.append(" · skip=").append(skip);
                sb.append('\n');
            }
            if (lastBg != null) {
                sb.append("Deferred bg: started +")
                  .append(lastBg.optLong("bgStartAfterReadyMs", -1L))
                  .append("ms after ready · duration ")
                  .append(lastBg.optLong("bgDurationMs", -1L)).append("ms\n");
            }
            if (lastSnap != null) {
                sb.append("Ready snapshot: ");
                if (lastSnap.has("ramAvailableBytes") && lastSnap.optLong("ramAvailableBytes") >= 0L)
                    sb.append(String.format(java.util.Locale.US, "avail %.0f MiB",
                            lastSnap.optLong("ramAvailableBytes") / (1024.0 * 1024.0)));
                if (lastSnap.has("swapFreeKiB") && lastSnap.optLong("swapFreeKiB") >= 0L)
                    sb.append(String.format(java.util.Locale.US, " · swapFree %.0f MiB",
                            lastSnap.optLong("swapFreeKiB") / 1024.0));
                if (lastSnap.has("jellyfinPssKiB") && !lastSnap.isNull("jellyfinPssKiB"))
                    sb.append(String.format(java.util.Locale.US, " · jfPSS %.0f MiB",
                            lastSnap.optDouble("jellyfinPssKiB") / 1024.0));
                if (lastSnap.has("jellyfinSwapPssKiB") && !lastSnap.isNull("jellyfinSwapPssKiB"))
                    sb.append(String.format(java.util.Locale.US, " · jfSwap %.0f MiB",
                            lastSnap.optDouble("jellyfinSwapPssKiB") / 1024.0));
                if (lastSnap.has("thermalStatus"))
                    sb.append(" · therm ").append(lastSnap.optInt("thermalStatus", -1));
                sb.append('\n');
            }
            sb.append("Recent: ");
            int startIdx = Math.max(0, recentStarts.size() - 5);
            for (int i = recentStarts.size() - 1; i >= startIdx; i--) {
                if (i < recentStarts.size() - 1) sb.append(" · ");
                sb.append(recentStarts.get(i));
            }
            sb.append('\n');
        }
        if (failCount > 0 && lastFail != null) {
            sb.append("Startup failures: ").append(failCount)
              .append(" (last: ").append(nonEmpty(lastFail, "reason")).append(")\n");
        }
        if (lastStop != null) {
            sb.append("Shutdowns: ");
            if (!stopDurations.isEmpty()) {
                sb.append(String.format(java.util.Locale.US, "avg %.2fs (last %.2fs)",
                        avg(stopDurations), stopDurations.get(stopDurations.size() - 1)));
            } else {
                sb.append("recorded");
            }
            if (lastStop.has("portReleased") && !lastStop.isNull("portReleased")) {
                sb.append(" · port ").append(lastStop.optBoolean("portReleased") ? "released" : "BUSY");
            }
            if (forceKills > 0) sb.append(" · forceKill ").append(forceKills);
            sb.append('\n');
        }
        return sb.toString();
    }

    private static double avg(java.util.List<Double> values) {
        double sum = 0.0;
        for (double v : values) sum += v;
        return values.isEmpty() ? 0.0 : sum / values.size();
    }

    private static void appendIdleVsPlaying(StringBuilder sb, JSONArray samples) {
        int idleN = 0, playN = 0;
        int idleCpuN = 0, playCpuN = 0;
        double idleCpu = 0, playCpu = 0, idlePss = 0, playPss = 0;
        for (int i = 0; i < samples.length(); i++) {
            JSONObject s = samples.optJSONObject(i);
            if (s == null || !s.has("sessionCount") || s.isNull("sessionCount")) continue;
            boolean playing = s.optInt("sessionCount") > 0;
            JSONObject jf = s.optJSONObject("jellyfinProcess");
            boolean hasCpu = jf != null && jf.has("cpuPercentAllCores") && !jf.isNull("cpuPercentAllCores");
            double pss = (s.has("combinedPssKiB") && !s.isNull("combinedPssKiB"))
                    ? s.optDouble("combinedPssKiB") / 1024.0
                    : (jf != null && jf.has("pssKiB") && !jf.isNull("pssKiB") ? jf.optDouble("pssKiB") / 1024.0 : 0.0);
            if (playing) {
                playN++; playPss += pss;
                if (hasCpu) { playCpu += jf.optDouble("cpuPercentAllCores"); playCpuN++; }
            } else {
                idleN++; idlePss += pss;
                if (hasCpu) { idleCpu += jf.optDouble("cpuPercentAllCores"); idleCpuN++; }
            }
        }
        if (idleN > 0) sb.append(String.format(java.util.Locale.US,
                "Idle (%d min): CPU %.2f%% · PSS %.0f MiB\n", idleN, idleCpuN > 0 ? idleCpu / idleCpuN : 0.0, idlePss / idleN));
        if (playN > 0) sb.append(String.format(java.util.Locale.US,
                "Playing (%d min): CPU %.2f%% · PSS %.0f MiB\n", playN, playCpuN > 0 ? playCpu / playCpuN : 0.0, playPss / playN));
    }

    static String buildComparisons(JSONArray events, JSONArray samples,
                                   JSONArray benchmarks, JSONArray reports) {
        StringBuilder sb = new StringBuilder();

        // 1) Startup latest vs previous
        JSONObject curHttp = null, prevHttp = null;
        JSONObject curScan = null, prevScan = null;
        if (events != null) {
            java.util.Set<String> seenHttpGen = new java.util.HashSet<>();
            for (int i = events.length() - 1; i >= 0; i--) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) continue;
                String t = e.optString("type", "");
                if ("startup_http_ready".equals(t)) {
                    int appPid = e.optInt("appPid", -1);
                    int gen = e.optInt("launchGeneration", -1);
                    if (appPid > 0 && gen > 0 && !seenHttpGen.add(appPid + ":" + gen)) continue;
                    if (curHttp == null) curHttp = e;
                    else if (prevHttp == null) prevHttp = e;
                } else if ("library_scan_completed".equals(t)) {
                    if (curScan == null) curScan = e;
                    else if (prevScan == null) prevScan = e;
                }
            }
        }
        if (curHttp != null && prevHttp != null) {
            double c = curHttp.optDouble("totalMs") / 1000.0;
            double p = prevHttp.optDouble("totalMs") / 1000.0;
            sb.append(String.format(java.util.Locale.US,
                    "Startup HTTP: %.2fs vs %.2fs (%+.2fs)\n", c, p, c - p));
        }
        if (curScan != null && prevScan != null) {
            int c = curScan.optInt("durationSeconds");
            int p = prevScan.optInt("durationSeconds");
            sb.append(String.format(java.util.Locale.US,
                    "Library scan: %ds vs %ds (%+ds)\n", c, p, c - p));
        }

        // 2) Direct Play vs Transcoding movie comparison
        if (reports != null && reports.length() > 0) {
            int dpN = 0, dpStall = 0; double dpPss = 0, dpTemp = 0; int dpPssN = 0, dpTempN = 0;
            int trN = 0, trStall = 0; double trPss = 0, trTemp = 0; int trPssN = 0, trTempN = 0;
            for (int i = 0; i < reports.length(); i++) {
                JSONObject r = reports.optJSONObject(i);
                if (r == null) continue;
                String mode = r.optString("overallMode", "");
                boolean hadVideoTranscode = r.optBoolean("hadHwVideoTranscode", false)
                        || r.optBoolean("hadSwVideoTranscode", false)
                        || r.optLong("hwVideoTranscodeMs", 0L) > 0L
                        || r.optLong("swVideoTranscodeMs", 0L) > 0L;
                if (!hadVideoTranscode && ("Direct Play".equals(mode) || "Direct Stream".equals(mode))) {
                    dpN++; dpStall += stalls_safe(r);
                    if (r.has("combinedPssPeakKiB") && !r.isNull("combinedPssPeakKiB")) {
                        dpPss += r.optDouble("combinedPssPeakKiB") / 1024.0; dpPssN++;
                    }
                    if (r.has("batteryTempPeakC") && !r.isNull("batteryTempPeakC")) {
                        dpTemp += r.optDouble("batteryTempPeakC"); dpTempN++;
                    }
                } else if ("Transcoding".equals(mode) || hadVideoTranscode) {
                    trN++; trStall += stalls_safe(r);
                    if (r.has("combinedPssPeakKiB") && !r.isNull("combinedPssPeakKiB")) {
                        trPss += r.optDouble("combinedPssPeakKiB") / 1024.0; trPssN++;
                    }
                    if (r.has("batteryTempPeakC") && !r.isNull("batteryTempPeakC")) {
                        trTemp += r.optDouble("batteryTempPeakC"); trTempN++;
                    }
                }
            }
            if (dpN > 0) {
                sb.append("Direct Play/Stream (").append(dpN).append("): avg stalls ")
                        .append(String.format(java.util.Locale.US, "%.1f", dpStall / (double) dpN));
                if (dpPssN > 0) sb.append(String.format(java.util.Locale.US, " · PSS %.0fM", dpPss / dpPssN));
                if (dpTempN > 0) sb.append(String.format(java.util.Locale.US, " · %.1f C", dpTemp / dpTempN));
                sb.append('\n');
            }
            if (trN > 0) {
                sb.append("Transcoding (").append(trN).append("): avg stalls ")
                        .append(String.format(java.util.Locale.US, "%.1f", trStall / (double) trN));
                if (trPssN > 0) sb.append(String.format(java.util.Locale.US, " · PSS %.0fM", trPss / trPssN));
                if (trTempN > 0) sb.append(String.format(java.util.Locale.US, " · %.1f C", trTemp / trTempN));
                sb.append('\n');
            }
        }

        // 3) Screen ON vs OFF and Charging ON vs OFF deltas
        appendBucketDelta(sb, "Screen OFF vs ON: ", samples, "screenInteractive", false, true);
        appendBucketDelta(sb, "Battery vs Chg  : ", samples, "plugged", false, true);

        // 4) Hardware vs Software codec decode and encode comparison (both native probe and FFmpeg MediaCodec)
        if (benchmarks != null && benchmarks.length() > 0) {
            java.util.Map<String, Double> sw = new java.util.LinkedHashMap<>();
            java.util.Map<String, Double> hw = new java.util.LinkedHashMap<>();
            java.util.Map<String, Double> ffHw = new java.util.LinkedHashMap<>();
            JSONObject encHw = null, encSw = null;
            for (int i = 0; i < benchmarks.length(); i++) {
                JSONObject b = benchmarks.optJSONObject(i);
                if (b == null || !"completed".equals(b.optString("status"))) continue;
                if (!b.has("speedX") || b.isNull("speedX")) continue;
                String backend = b.optString("backend", "");
                String type = b.optString("type", "");
                String codec = b.optString("sourceCodec", "");
                if ("synthetic_encode".equals(type)) {
                    String encoder = b.optString("encoder", "");
                    if ("h264_mediacodec".equals(encoder)) encHw = b;
                    else if ("libx264".equals(encoder)) encSw = b;
                    continue;
                }
                if (codec.isEmpty()) continue;
                if ("software".equals(backend)) sw.put(codec, b.optDouble("speedX"));
                else if ("android_mediacodec".equals(backend)) hw.put(codec, b.optDouble("speedX"));
                else if ("ffmpeg_mediacodec".equals(backend)) ffHw.put(codec, b.optDouble("speedX"));
            }
            for (java.util.Map.Entry<String, Double> e : sw.entrySet()) {
                Double hwSpeed = hw.get(e.getKey());
                if (hwSpeed != null && e.getValue() > 0.0) {
                    String line = formatHwVsSwComparison(e.getKey(), hwSpeed, e.getValue());
                    if (!line.isEmpty()) sb.append(line).append('\n');
                }
                Double ffHwSpeed = ffHw.get(e.getKey());
                if (ffHwSpeed != null && e.getValue() > 0.0) {
                    String line = formatFfmpegHwVsSwComparison("Decode", e.getKey(), ffHwSpeed, e.getValue(), null, null);
                    if (!line.isEmpty()) sb.append(line).append('\n');
                }
            }
            if (encHw != null && encSw != null) {
                Double hwRss = encHw.has("peakRssKiB") && !encHw.isNull("peakRssKiB") ? encHw.optDouble("peakRssKiB") : null;
                Double swRss = encSw.has("peakRssKiB") && !encSw.isNull("peakRssKiB") ? encSw.optDouble("peakRssKiB") : null;
                String line = formatFfmpegHwVsSwComparison("Encode", "h264",
                        encHw.optDouble("speedX"), encSw.optDouble("speedX"), hwRss, swRss);
                if (!line.isEmpty()) sb.append(line).append('\n');
            }
        }

        // 5) Latest vs previous benchmark runs
        String benchDeltas = compareLatestBenchmarks(benchmarks);
        if (!benchDeltas.isEmpty()) sb.append(benchDeltas);

        return sb.toString();
    }

    static String formatFfmpegHwVsSwComparison(String op, String codec, double hwSpeed, double swSpeed,
                                               Double hwPeakRssKiB, Double swPeakRssKiB) {
        if (swSpeed <= 0.0 || hwSpeed <= 0.0 || codec == null || codec.isEmpty()) return "";
        double ratio = hwSpeed / swSpeed;
        String label = codec.toUpperCase(java.util.Locale.US);
        String swName = "Encode".equals(op) ? "libx264" : "FFmpeg SW";
        String speedClause;
        if (Math.abs(ratio - 1.0) < 0.01) {
            speedClause = "equal ~1.00x";
        } else if (ratio > 1.0) {
            speedClause = String.format(java.util.Locale.US, "%.2fx faster", ratio);
        } else {
            speedClause = String.format(java.util.Locale.US, "%.2fx slower; ratio %.2fx", swSpeed / hwSpeed, ratio);
        }
        String rssClause = "";
        if (hwPeakRssKiB != null && swPeakRssKiB != null && swPeakRssKiB > 0.0) {
            double diffMb = (hwPeakRssKiB - swPeakRssKiB) / 1024.0;
            if (Math.abs(diffMb) >= 1.0) {
                rssClause = String.format(java.util.Locale.US, " · RSS %+.0f MB", diffMb);
            }
        }
        return String.format(java.util.Locale.US,
                "%s %s FFmpeg MediaCodec vs %s: %.2fx vs %.2fx (%s%s)",
                op, label, swName, hwSpeed, swSpeed, speedClause, rssClause);
    }

    static String formatHwVsSwComparison(String codec, double hwSpeed, double swSpeed) {
        if (swSpeed <= 0.0 || hwSpeed <= 0.0 || codec == null || codec.isEmpty()) return "";
        double ratio = hwSpeed / swSpeed;
        String label = codec.toUpperCase(java.util.Locale.US);
        if (Math.abs(ratio - 1.0) < 0.01) {
            return String.format(java.util.Locale.US,
                    "Decode %s native probe vs FFmpeg SW: %.2fx vs %.2fx (equal ~1.00x)",
                    label, hwSpeed, swSpeed);
        }
        if (ratio > 1.0) {
            return String.format(java.util.Locale.US,
                    "Decode %s native probe vs FFmpeg SW: %.2fx vs %.2fx (%.2fx faster)",
                    label, hwSpeed, swSpeed, ratio);
        }
        return String.format(java.util.Locale.US,
                "Decode %s native probe vs FFmpeg SW: %.2fx vs %.2fx (%.2fx slower; ratio %.2fx)",
                label, hwSpeed, swSpeed, swSpeed / hwSpeed, ratio);
    }

    static String formatFfmpegJobLine(JSONObject e) {
        if (e == null) return "";
        String stamp = nonEmpty(e, "logStamp");
        if (stamp.isEmpty()) stamp = "Job";
        String jobClass = nonEmpty(e, "jobClass");
        String vcodec = nonEmpty(e, "vcodec");
        String acodec = nonEmpty(e, "acodec");
        String srcAudio = nonEmpty(e, "sourceAudioCodec");
        String ch = nonEmpty(e, "audioChannels");
        String br = nonEmpty(e, "audioBitrate");
        String hls = nonEmpty(e, "hlsTimeSec");
        String exit = nonEmpty(e, "exitStatus");

        StringBuilder sb = new StringBuilder();
        sb.append(stamp).append(" · ").append(jobClass.isEmpty() ? "unknown" : jobClass);
        sb.append(" · v=").append(vcodec.isEmpty() ? "?" : vcodec);
        if (!acodec.isEmpty()) {
            sb.append(" · a=");
            if (!srcAudio.isEmpty()) sb.append(srcAudio).append("->");
            sb.append(acodec);
            if (!ch.isEmpty()) sb.append(' ').append(ch).append("ch");
            if (!br.isEmpty()) sb.append(' ').append(br);
        }
        if (!hls.isEmpty()) sb.append(" · hls ").append(hls).append('s');
        if (e.optBoolean("usesTonemap", false)) {
            String tm = nonEmpty(e, "tonemapFilter");
            sb.append(" · ").append(tm.isEmpty() ? "tonemap" : tm);
        }
        if (e.optBoolean("usesSubtitleBurnIn", false)) {
            sb.append(" · sub-burn");
        }
        if (e.optBoolean("isSeekOrResume", false)) {
            sb.append(" · seek");
            if (e.has("startNumber") && !e.isNull("startNumber")) {
                sb.append("#").append(e.optInt("startNumber"));
            }
        }
        String playlistId = nonEmpty(e, "hlsPlaylistId");
        if (!playlistId.isEmpty()) {
            sb.append(" · pl=").append(playlistId.length() > 6 ? playlistId.substring(0, 6) : playlistId);
        }
        if (e.has("speedX") && !e.isNull("speedX")) {
            sb.append(String.format(java.util.Locale.US, " · %.2fx", e.optDouble("speedX")));
        }
        if (e.has("exitCode") && !e.isNull("exitCode")) {
            sb.append(" · exit=").append(e.optInt("exitCode"));
        }
        if (!exit.isEmpty()) sb.append(" · ").append(exit);
        return sb.toString();
    }

    private static int stalls_safe(JSONObject r) {
        return r != null ? r.optInt("stallEvents") : 0;
    }

    private static void appendBucketDelta(StringBuilder sb, String label, JSONArray samples,
                                          String field, boolean aVal, boolean bVal) {
        if (samples == null) return;
        double aTemp = 0, bTemp = 0, aCpu = 0, bCpu = 0, aPss = 0, bPss = 0;
        int aTN = 0, bTN = 0, aCN = 0, bCN = 0, aPN = 0, bPN = 0;
        for (int i = 0; i < samples.length(); i++) {
            JSONObject s = samples.optJSONObject(i);
            if (s == null) continue;
            JSONObject dev = s.optJSONObject("device");
            if (dev == null || !dev.has(field) || dev.isNull(field)) continue;
            boolean val = dev.optBoolean(field);
            if (val != aVal && val != bVal) continue;
            JSONObject jf = s.optJSONObject("jellyfinProcess");
            if (dev.has("batteryTempC") && !dev.isNull("batteryTempC")) {
                if (val == aVal) { aTemp += dev.optDouble("batteryTempC"); aTN++; }
                else { bTemp += dev.optDouble("batteryTempC"); bTN++; }
            }
            if (jf != null && jf.has("cpuPercentAllCores") && !jf.isNull("cpuPercentAllCores")) {
                if (val == aVal) { aCpu += jf.optDouble("cpuPercentAllCores"); aCN++; }
                else { bCpu += jf.optDouble("cpuPercentAllCores"); bCN++; }
            }
            Double pss = s.has("combinedPssKiB") && !s.isNull("combinedPssKiB")
                    ? s.optDouble("combinedPssKiB") / 1024.0 : null;
            if (pss != null) {
                if (val == aVal) { aPss += pss; aPN++; }
                else { bPss += pss; bPN++; }
            }
        }
        if ((aCN == 0 || bCN == 0) && (aTN == 0 || bTN == 0) && (aPN == 0 || bPN == 0)) return;
        sb.append(label);
        boolean first = true;
        if (aCN > 0 && bCN > 0) {
            sb.append(String.format(java.util.Locale.US, "CPU %+.2f%%", (aCpu / aCN) - (bCpu / bCN)));
            first = false;
        }
        if (aPN > 0 && bPN > 0) {
            if (!first) sb.append(" · ");
            sb.append(String.format(java.util.Locale.US, "PSS %+.0fM", (aPss / aPN) - (bPss / bPN)));
            first = false;
        }
        if (aTN > 0 && bTN > 0) {
            if (!first) sb.append(" · ");
            sb.append(String.format(java.util.Locale.US, "%+.1f C", (aTemp / aTN) - (bTemp / bTN)));
        }
        sb.append('\n');
    }

    public static String exportJson(Context context) throws Exception {
        synchronized (LOCK) {
            JSONObject report = new JSONObject();
            put(report, "schemaVersion", 2);
            put(report, "exportedAtMs", System.currentTimeMillis());
            put(report, "deviceModel", Build.MODEL);
            put(report, "chipset", chipsetLabel());
            put(report, "hardware", Build.HARDWARE);
            put(report, "board", Build.BOARD);
            put(report, "androidSdk", Build.VERSION.SDK_INT);
            put(report, "abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : null);
            put(report, "cpuCount", Runtime.getRuntime().availableProcessors());
            for (String ring : new String[]{"events", "samples", "benchmarks", "reports"}) {
                report.put(ring, read(file(context, ring)));
            }
            report.put("baselines", readObject(file(context, "baselines")));
            return report.toString(2);
        }
    }

    private static String metric(JSONObject item, String key, String unit) {
        if (item == null || !item.has(key) || item.isNull(key)) return "unavailable";
        Object value = item.opt(key);
        if (value instanceof Number) {
            return String.format(java.util.Locale.US, "%.2f%s", ((Number) value).doubleValue(), unit);
        }
        return value + unit;
    }

    public static String formatDurationShort(long ms) {
        long totalSec = Math.max(0L, ms / 1000L);
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        if (h > 0) return String.format(java.util.Locale.US, "%dh %02dm", h, m);
        return String.format(java.util.Locale.US, "%dm %02ds", m, s);
    }

    static final class BatteryDrainStats {
        final long unpluggedMs;
        final long pluggedMs;
        final long idleUnpluggedMs;
        final long playingUnpluggedMs;
        final double totalDropPct;
        final Double overallDrainPerHr;
        final Double idleDrainPerHr;
        final Double playingDrainPerHr;
        final Double counterDrainUahPerHr;
        final String confidence;

        BatteryDrainStats(long unpluggedMs, long pluggedMs, long idleUnpluggedMs, long playingUnpluggedMs,
                          double totalDropPct, Double overallDrainPerHr, Double idleDrainPerHr,
                          Double playingDrainPerHr, Double counterDrainUahPerHr, String confidence) {
            this.unpluggedMs = unpluggedMs;
            this.pluggedMs = pluggedMs;
            this.idleUnpluggedMs = idleUnpluggedMs;
            this.playingUnpluggedMs = playingUnpluggedMs;
            this.totalDropPct = totalDropPct;
            this.overallDrainPerHr = overallDrainPerHr;
            this.idleDrainPerHr = idleDrainPerHr;
            this.playingDrainPerHr = playingDrainPerHr;
            this.counterDrainUahPerHr = counterDrainUahPerHr;
            this.confidence = confidence;
        }
    }

    static BatteryDrainStats computeBatteryDrainStats(JSONArray samples) {
        if (samples == null || samples.length() < 2) {
            return new BatteryDrainStats(0L, 0L, 0L, 0L, 0.0, null, null, null, null, "insufficient");
        }
        double totalDrop = 0.0, idleDrop = 0.0, playDrop = 0.0;
        long totalMs = 0L, pluggedMs = 0L, idleMs = 0L, playMs = 0L;
        long counterDropUah = 0L, counterMs = 0L;
        Double prevPct = null;
        Long prevCounter = null;
        long prevTime = 0L;
        boolean prevPlugged = true;
        boolean prevPlaying = false;
        for (int i = 0; i < samples.length(); i++) {
            JSONObject s = samples.optJSONObject(i);
            if (s == null) continue;
            JSONObject dev = s.optJSONObject("device");
            long t = s.optLong("timeMs");
            if (dev == null || !dev.has("plugged") || dev.isNull("plugged")) {
                prevPct = null; prevCounter = null; continue;
            }
            boolean plugged = dev.optBoolean("plugged");
            boolean playing = s.has("sessionCount") && !s.isNull("sessionCount") && s.optInt("sessionCount") > 0;
            if (plugged) {
                if (prevTime > 0L && prevPlugged && t > prevTime && t - prevTime <= 180_000L) {
                    pluggedMs += (t - prevTime);
                }
                prevPlugged = true; prevPct = null; prevCounter = null; prevTime = t;
                continue;
            }
            Double pct = (dev.has("batteryPercent") && !dev.isNull("batteryPercent"))
                    ? dev.optDouble("batteryPercent") : null;
            Long counter = (dev.has("batteryChargeCounterUah") && !dev.isNull("batteryChargeCounterUah")
                    && dev.optLong("batteryChargeCounterUah") > 0L)
                    ? dev.optLong("batteryChargeCounterUah") : null;
            if (!prevPlugged && prevTime > 0L && t > prevTime && t - prevTime <= 180_000L) {
                long dt = t - prevTime;
                if (prevPct != null && pct != null && prevPct >= pct) {
                    double dp = prevPct - pct;
                    totalDrop += dp;
                    totalMs += dt;
                    if (prevPlaying || playing) { playDrop += dp; playMs += dt; }
                    else { idleDrop += dp; idleMs += dt; }
                }
                if (prevCounter != null && counter != null && prevCounter >= counter) {
                    long counterDelta = prevCounter - counter;
                    // Reject impossible single-interval resets/glitches (>250 mAh in <=3 min).
                    if (counterDelta <= 250_000L) {
                        counterDropUah += counterDelta;
                        counterMs += dt;
                    }
                }
            }
            prevPlugged = false; prevPlaying = playing; prevPct = pct; prevCounter = counter; prevTime = t;
        }
        Double overallRate = null;
        String confidence = "insufficient";
        if (totalMs >= 5L * 60L * 1000L && (totalDrop > 0.0 || totalMs >= 30L * 60L * 1000L)) {
            overallRate = totalDrop * 3_600_000.0 / totalMs;
            confidence = totalMs >= 30L * 60L * 1000L ? "good" : "low";
        }
        Double idleRate = (idleMs >= 5L * 60L * 1000L && (idleDrop > 0.0 || idleMs >= 30L * 60L * 1000L))
                ? idleDrop * 3_600_000.0 / idleMs : null;
        Double playRate = (playMs >= 5L * 60L * 1000L && (playDrop > 0.0 || playMs >= 30L * 60L * 1000L))
                ? playDrop * 3_600_000.0 / playMs : null;
        Double counterRate = (counterMs >= 5L * 60L * 1000L && counterDropUah > 0L)
                ? counterDropUah * 3_600_000.0 / counterMs : null;
        if ("insufficient".equals(confidence) && counterRate != null) {
            confidence = "counter_only";
        }
        return new BatteryDrainStats(totalMs, pluggedMs, idleMs, playMs, totalDrop,
                overallRate, idleRate, playRate, counterRate, confidence);
    }

    static String formatBatteryDrainValue(BatteryDrainStats bds) {
        if (bds == null) return "insufficient data";
        if (bds.overallDrainPerHr != null) {
            String base = String.format(java.util.Locale.US, "%.1f%%/hr (%s confidence)",
                    bds.overallDrainPerHr, bds.confidence);
            if (bds.counterDrainUahPerHr != null) {
                base += String.format(java.util.Locale.US, " · %.0f mAh/hr", bds.counterDrainUahPerHr / 1000.0);
            }
            return base;
        }
        if (bds.counterDrainUahPerHr != null) {
            return String.format(java.util.Locale.US, "counter %.0f mAh/hr (%% unchanged)",
                    bds.counterDrainUahPerHr / 1000.0);
        }
        long mins = bds.unpluggedMs / 60_000L;
        if (mins < 5L) return "insufficient data (need >=5 min unplugged)";
        return "insufficient data (" + mins + " min unplugged, % unchanged)";
    }

    static Double computeUnpluggedDrainPerHour(JSONArray samples) {
        return computeBatteryDrainStats(samples).overallDrainPerHr;
    }

    private static void appendBucketAverages(StringBuilder sb, String label, JSONArray samples,
                                             String field, boolean expectedValue) {
        int count = 0;
        double sumCpu = 0; int cpuN = 0;
        double sumPss = 0; int pssN = 0;
        double sumSwap = 0; int swapN = 0;
        double sumHealth = 0; int healthN = 0;
        double sumTemp = 0; int tempN = 0;
        for (int i = 0; i < samples.length(); i++) {
            JSONObject s = samples.optJSONObject(i);
            if (s == null) continue;
            JSONObject dev = s.optJSONObject("device");
            if (dev == null || !dev.has(field) || dev.isNull(field)) continue;
            if (dev.optBoolean(field) != expectedValue) continue;
            count++;
            JSONObject jf = s.optJSONObject("jellyfinProcess");
            if (jf != null && jf.has("cpuPercentAllCores") && !jf.isNull("cpuPercentAllCores")) {
                sumCpu += jf.optDouble("cpuPercentAllCores"); cpuN++;
            }
            if (s.has("combinedPssKiB") && !s.isNull("combinedPssKiB")) {
                sumPss += s.optDouble("combinedPssKiB"); pssN++;
            } else if (jf != null && jf.has("pssKiB") && !jf.isNull("pssKiB")) {
                sumPss += jf.optDouble("pssKiB"); pssN++;
            }
            if (s.has("combinedSwapPssKiB") && !s.isNull("combinedSwapPssKiB")) {
                sumSwap += s.optDouble("combinedSwapPssKiB"); swapN++;
            } else if (jf != null && jf.has("swapPssKiB") && !jf.isNull("swapPssKiB")) {
                sumSwap += jf.optDouble("swapPssKiB"); swapN++;
            }
            if (s.has("healthLatencyMs") && !s.isNull("healthLatencyMs")) {
                sumHealth += s.optDouble("healthLatencyMs"); healthN++;
            }
            if (dev.has("batteryTempC") && !dev.isNull("batteryTempC")) {
                sumTemp += dev.optDouble("batteryTempC"); tempN++;
            }
        }
        sb.append(label);
        if (count == 0) {
            sb.append(samples.length() > 0 ? "waiting for new sample\n" : "no samples yet\n");
            return;
        }
        sb.append(count).append(" min");
        if (cpuN > 0) sb.append(String.format(java.util.Locale.US, " · CPU %.2f%%", sumCpu / cpuN));
        if (pssN > 0) sb.append(String.format(java.util.Locale.US, " · PSS %.0f MiB", sumPss / pssN / 1024.0));
        if (swapN > 0) sb.append(String.format(java.util.Locale.US, " · Swap %.0f MiB", sumSwap / swapN / 1024.0));
        if (healthN > 0) sb.append(String.format(java.util.Locale.US, " · Health %.0f ms", sumHealth / healthN));
        if (tempN > 0) sb.append(String.format(java.util.Locale.US, " · %.1f C", sumTemp / tempN));
        sb.append('\n');
    }

    private static void appendHealthReliability(StringBuilder sb, JSONArray samples, JSONArray events) {
        int ok = 0;
        int total = 0;
        long maxUptimeSec = 0L;
        java.util.List<Double> latencies = new java.util.ArrayList<>();
        String lastNet = "";
        for (int i = 0; i < samples.length(); i++) {
            JSONObject s = samples.optJSONObject(i);
            if (s == null) continue;
            if (s.has("healthHttpStatus") && !s.isNull("healthHttpStatus")) {
                total++;
                if (s.optInt("healthHttpStatus") == 200) ok++;
            } else if (s.has("healthProbeError")) {
                total++;
            }
            if (s.has("healthLatencyMs") && !s.isNull("healthLatencyMs")) {
                latencies.add(s.optDouble("healthLatencyMs"));
            }
            maxUptimeSec = Math.max(maxUptimeSec, s.optLong("uptimeSeconds", 0L));
            JSONObject dev = s.optJSONObject("device");
            if (dev != null && dev.has("networkType") && !dev.isNull("networkType")) {
                lastNet = dev.optString("networkType", "");
            }
        }
        int netDrops = 0;
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e != null && "network_lost".equals(e.optString("type"))) netDrops++;
        }
        if (total > 0) {
            String pctStr = (ok == total) ? "100%"
                    : String.format(java.util.Locale.US, "%.1f%%", Math.floor((ok * 100.0 / total) * 10.0) / 10.0);
            sb.append(String.format(java.util.Locale.US, "Health OK: %d/%d (%s)", ok, total, pctStr));
            if (!latencies.isEmpty()) {
                java.util.Collections.sort(latencies);
                double avg = 0.0;
                for (double v : latencies) avg += v;
                avg /= latencies.size();
                double p95 = latencies.get(Math.min(latencies.size() - 1, (int) Math.floor(latencies.size() * 0.95)));
                sb.append(String.format(java.util.Locale.US, " · avg %.0f ms · p95 %.0f ms", avg, p95));
            }
            sb.append('\n');
        }
        if (maxUptimeSec > 0L || !lastNet.isEmpty() || netDrops > 0) {
            sb.append("Max uptime: ").append(formatDurationShort(maxUptimeSec * 1000L));
            if (!lastNet.isEmpty()) sb.append(" · Net ").append(lastNet);
            if (netDrops > 0) sb.append(" · drops ").append(netDrops);
            sb.append('\n');
        }
    }

    public static final String SEC_MOVIES = "movies";
    public static final String SEC_ENV_POWER = "env_power";
    public static final String SEC_STARTUP_CRASH = "startup_crash";
    public static final String SEC_TRANSCODING = "transcoding";
    public static final String SEC_COMPARISONS = "comparisons";
    public static final java.util.Set<String> ALL_SECTIONS = java.util.Collections.unmodifiableSet(
            new java.util.LinkedHashSet<>(java.util.Arrays.asList(
                    SEC_MOVIES, SEC_ENV_POWER, SEC_STARTUP_CRASH, SEC_TRANSCODING, SEC_COMPARISONS)));

    public static String exportSelectedJson(Context context, java.util.Set<String> sections) throws Exception {
        java.util.Set<String> sel = (sections == null || sections.isEmpty()) ? ALL_SECTIONS : sections;
        synchronized (LOCK) {
            JSONObject report = new JSONObject();
            put(report, "schemaVersion", 2);
            put(report, "exportedAtMs", System.currentTimeMillis());
            put(report, "deviceModel", Build.MODEL);
            put(report, "chipset", chipsetLabel());
            put(report, "hardware", Build.HARDWARE);
            put(report, "board", Build.BOARD);
            put(report, "androidSdk", Build.VERSION.SDK_INT);
            put(report, "abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : null);
            put(report, "cpuCount", Runtime.getRuntime().availableProcessors());
            if (sel.contains(SEC_STARTUP_CRASH) || sel.contains(SEC_COMPARISONS)) {
                report.put("events", read(file(context, "events")));
            }
            if (sel.contains(SEC_ENV_POWER) || sel.contains(SEC_COMPARISONS)) {
                report.put("samples", read(file(context, "samples")));
            }
            if (sel.contains(SEC_TRANSCODING) || sel.contains(SEC_COMPARISONS)) {
                report.put("benchmarks", read(file(context, "benchmarks")));
            }
            if (sel.contains(SEC_MOVIES) || sel.contains(SEC_COMPARISONS)) {
                report.put("reports", read(file(context, "reports")));
            }
            if (sel.contains(SEC_COMPARISONS)) {
                report.put("baselines", readObject(file(context, "baselines")));
            }
            return report.toString(2);
        }
    }

    public static JSONObject loadDashboardSnapshot(Context context) throws Exception {
        JSONObject snap = new JSONObject();
        synchronized (LOCK) {
            JSONArray events = read(file(context, "events"));
            JSONArray samples = read(file(context, "samples"));
            JSONArray benchmarks = read(file(context, "benchmarks"));
            JSONArray reports = read(file(context, "reports"));
            JSONObject baselines = syncBaselinesLocked(context, events, samples, reports, benchmarks);
            snap.put("events", events);
            snap.put("samples", samples);
            snap.put("benchmarks", benchmarks);
            snap.put("reports", reports);
            snap.put("baselines", baselines);
        }
        put(snap, "chipset", chipsetLabel());
        put(snap, "model", Build.MODEL);
        put(snap, "sdk", Build.VERSION.SDK_INT);
        put(snap, "liveDevice", PerformanceSampler.deviceState(context));
        put(snap, "hardwareCodecs", NativeDecodeProbe.probeCodecInventory(
                new String[]{"video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01"}));
        try {
            com.fishbowl.app.JellyfinEncodingConfig.EncodingOptions enc =
                    com.fishbowl.app.JellyfinEncodingConfig.loadEncodingConfig(context);
            JSONObject encObj = new JSONObject();
            put(encObj, "hwAccel", enc.hardwareAccelerationType);
            put(encObj, "threads", enc.threadCount);
            put(encObj, "throttle", enc.enableThrottling);
            put(encObj, "subExtract", enc.enableSubtitleExtraction);
            snap.put("encoding", encObj);
        } catch (RuntimeException ignored) {}
        return snap;
    }

    public static String buildAllInOneReport(Context context, java.util.List<String> activeLines) throws Exception {
        return buildSelectedReport(context, activeLines, ALL_SECTIONS);
    }

    public static String buildSelectedReport(Context context, java.util.List<String> activeLines,
                                             java.util.Set<String> sections) throws Exception {
        java.util.Set<String> sel = (sections == null || sections.isEmpty()) ? ALL_SECTIONS : sections;
        try { TranscodeLogTracker.scanIfDue(context); } catch (RuntimeException ignored) {}
        synchronized (LOCK) {
            JSONArray events = read(file(context, "events"));
            JSONArray samples = read(file(context, "samples"));
            JSONArray benchmarks = read(file(context, "benchmarks"));
            JSONArray reports = read(file(context, "reports"));
            JSONObject baselines = syncBaselinesLocked(context, events, samples, reports, benchmarks);
            java.text.SimpleDateFormat tf = new java.text.SimpleDateFormat("MMM d HH:mm", java.util.Locale.US);
            StringBuilder out = new StringBuilder();
            int uniqueTitlesExport = countUniqueMediaTitles(reports);
            out.append("BUILD: ").append(BuildConfig.VERSION_NAME)
                    .append(" (code ").append(BuildConfig.VERSION_CODE).append(", ").append(BuildConfig.BUILD_TYPE).append(")")
                    .append(" · Runtime: Jellyfin ").append(com.fishbowl.app.install.RuntimeManifest.CURRENT_RUNTIME_VERSION)
                    .append(" / .NET ").append(com.fishbowl.app.install.RuntimeManifest.CURRENT_DOTNET_VERSION)
                    .append(" / FFmpeg ").append(com.fishbowl.app.install.RuntimeManifest.CURRENT_FFMPEG_VERSION)
                    .append(" / SQLite ").append(com.fishbowl.app.install.RuntimeManifest.CURRENT_SQLITE_VERSION)
                    .append(" / OpenSSL ").append(com.fishbowl.app.install.RuntimeManifest.CURRENT_OPENSSL_VERSION)
                    .append('\n');
            out.append("CHIPSET: ").append(Build.MODEL).append(" · ").append(chipsetLabel())
                    .append(" · API ").append(Build.VERSION.SDK_INT).append('\n');
            out.append("ADMISSION: ").append(com.fishbowl.app.JellyfinServerService.getGlobalAdmissionSummary()).append('\n');
            out.append("SAVED (rolling ring caps: ").append(LIMIT_REPORTS).append(" sessions / ")
                    .append(LIMIT_SAMPLES).append(" samples / ").append(LIMIT_EVENTS).append(" events): ")
                    .append(reports.length()).append(" sessions (").append(uniqueTitlesExport).append(" unique) · ")
                    .append(samples.length()).append(" min samples · ")
                    .append(benchmarks.length()).append(" tests · ")
                    .append(events.length()).append(" events\n");
            out.append("NOTE: 5-second session polling cannot establish exact seek latency or guarantee zero sub-5s buffering.\n");

            if (sel.contains(SEC_MOVIES)) {
                if (activeLines != null && !activeLines.isEmpty()) {
                    out.append("\nPLAYING NOW (AUTO TRACKING)\n");
                    for (String line : activeLines) out.append(line).append('\n');
                }
                out.append("\nMOVIE & PLAYBACK REPORTS (all ").append(reports.length()).append(" saved)\n");
            if (reports.length() == 0) {
                out.append("None yet. Play any movie/episode and it records automatically.\n");
            } else {
                for (int i = reports.length() - 1; i >= 0; i--) {
                    JSONObject r = reports.optJSONObject(i);
                    if (r == null) continue;
                    String when = tf.format(new java.util.Date(r.optLong("startedAtMs")));
                    String title = nonEmpty(r, "mediaTitle", "mediaType");
                    if (title.isEmpty()) title = "Playback";
                    out.append(when).append(" · ").append(title)
                            .append(" [").append(r.optString("verdict", "Tracking")).append("]\n");
                    out.append("  ").append(r.optString("overallMode", "Unknown"));
                    String fmt = nonEmpty(r, "formatSummary");
                    if (!fmt.isEmpty()) out.append(" · ").append(fmt);
                    out.append('\n');
                    String conv = nonEmpty(r, "conversionSummary");
                    String peakConv = nonEmpty(r, "peakConversionSummary");
                    if (!conv.isEmpty()) out.append("  Convert: ").append(conv).append('\n');
                    else if (!peakConv.isEmpty()) out.append("  Prior convert: ").append(peakConv).append('\n');
                    long dpMs = r.optLong("directPlayMs", 0L);
                    long dsMs = r.optLong("directStreamMs", 0L);
                    long aoMs = r.optLong("audioOnlyTranscodeMs", 0L);
                    long hwMs = r.optLong("hwVideoTranscodeMs", 0L);
                    long swMs = r.optLong("swVideoTranscodeMs", 0L);
                    if (dpMs + dsMs + aoMs + hwMs + swMs > 0L) {
                        java.util.List<String> modes = new java.util.ArrayList<>();
                        if (dpMs > 0L) modes.add("DP " + formatDurationShort(dpMs));
                        if (dsMs > 0L) modes.add("Remux " + formatDurationShort(dsMs));
                        if (aoMs > 0L) modes.add("Audio " + formatDurationShort(aoMs));
                        if (hwMs > 0L) modes.add("HW " + formatDurationShort(hwMs));
                        if (swMs > 0L) modes.add("SW " + formatDurationShort(swMs));
                        out.append("  Modes: ").append(android.text.TextUtils.join(" · ", modes)).append('\n');
                    }
                    out.append("  Dur ").append(formatDurationShort(r.optLong("durationMs")))
                            .append(" (On ").append(formatDurationShort(r.optLong("screenOnMs")))
                            .append(" / Off ").append(formatDurationShort(r.optLong("screenOffMs")))
                            .append(" · Chg ").append(formatDurationShort(r.optLong("pluggedMs")))
                            .append(" / Bat ").append(formatDurationShort(r.optLong("onBatteryMs")))
                            .append(") · ").append(nonEmpty(r, "deviceName", "clientName"));
                    if (r.has("appBgMs") && r.optLong("appBgMs") > 0L) {
                        out.append(" · BG ").append(formatDurationShort(r.optLong("appBgMs")));
                    }
                    String net = nonEmpty(r, "networkType");
                    if (!net.isEmpty() && !"unknown".equals(net)) out.append(" · ").append(net);
                    out.append('\n');
                    out.append("  Est. stalls (~5s poll) ").append(r.optInt("stallEvents"));
                    if (r.optLong("totalStallMs") > 0L) {
                        out.append(" (").append(r.optLong("totalStallMs") / 1000L).append("s)");
                    }
                    out.append(" · P/R ").append(r.optInt("pauseEvents")).append('/').append(r.optInt("resumeEvents"));
                    if (r.optLong("pausedMs") > 0L) {
                        out.append(" (").append(formatDurationShort(r.optLong("pausedMs"))).append(')');
                    }
                    if (r.optInt("seekEvents") > 0) {
                        out.append(" · Seeks ").append(r.optInt("seekEvents"));
                        if (r.has("seekAvgMs") && !r.isNull("seekAvgMs")) {
                            out.append(String.format(java.util.Locale.US, " (avg %.1fs / max %.1fs ~5s)",
                                    r.optDouble("seekAvgMs") / 1000.0, r.optDouble("seekMaxMs", 0.0) / 1000.0));
                        }
                        if (r.has("lastSeekJumpSec") && !r.isNull("lastSeekJumpSec")) {
                            out.append(String.format(java.util.Locale.US, " last %+ds", r.optInt("lastSeekJumpSec")));
                        }
                    }
                    if (r.optLong("scanOverlapMs") > 0L) {
                        out.append(" · Scan ").append(r.optLong("scanOverlapMs") / 1000L).append("s (")
                                .append(r.optInt("stallsDuringScan")).append(" stalls)");
                    }
                    if (r.optInt("modeChanges") > 0) {
                        out.append(" · switches ").append(r.optInt("modeChanges"));
                    }
                    out.append('\n');
                    out.append("  Bat ");
                    if (!r.isNull("batteryStartPct") && !r.isNull("batteryEndPct")
                            && r.has("batteryStartPct") && r.has("batteryEndPct")) {
                        out.append(String.format(java.util.Locale.US, "%.0f%%→%.0f%%",
                                r.optDouble("batteryStartPct"), r.optDouble("batteryEndPct")));
                    } else out.append("n/a");
                    if (!r.isNull("batteryTempPeakC") && r.has("batteryTempPeakC")) {
                        out.append(String.format(java.util.Locale.US, " · peak %.1f C", r.optDouble("batteryTempPeakC")));
                    }
                    out.append(" · therm ").append(r.optInt("thermalPeak", -1));
                    if (!r.isNull("combinedPssPeakKiB") && r.has("combinedPssPeakKiB")) {
                        out.append(String.format(java.util.Locale.US, " · PSS %.0fM / Swap %.0fM",
                                r.optDouble("combinedPssPeakKiB") / 1024.0,
                                r.optDouble("combinedSwapPssPeakKiB", 0.0) / 1024.0));
                    }
                    out.append('\n');
                }
            }
            }

            if (sel.contains(SEC_ENV_POWER)) {
                out.append("\nSCREEN ON vs OFF AVERAGE\n");
                appendBucketAverages(out, "Screen ON : ", samples, "screenInteractive", true);
                appendBucketAverages(out, "Screen OFF: ", samples, "screenInteractive", false);

                out.append("\nCHARGING ON vs OFF & BATTERY\n");
                appendBucketAverages(out, "Charging ON : ", samples, "plugged", true);
                appendBucketAverages(out, "Charging OFF: ", samples, "plugged", false);
                BatteryDrainStats bds = computeBatteryDrainStats(samples);
                out.append("Battery drain (unplugged): ").append(formatBatteryDrainValue(bds)).append('\n');
                if (bds.idleDrainPerHr != null || bds.playingDrainPerHr != null) {
                    out.append("  Split: ");
                    if (bds.idleDrainPerHr != null) {
                        out.append(String.format(java.util.Locale.US, "idle %.1f%%/hr (%dm)",
                                bds.idleDrainPerHr, bds.idleUnpluggedMs / 60_000L));
                    }
                    if (bds.idleDrainPerHr != null && bds.playingDrainPerHr != null) out.append(" · ");
                    if (bds.playingDrainPerHr != null) {
                        out.append(String.format(java.util.Locale.US, "playing %.1f%%/hr (%dm)",
                                bds.playingDrainPerHr, bds.playingUnpluggedMs / 60_000L));
                    }
                    out.append('\n');
                }
                out.append("Thermal note: Android thermalStatus reflects skin headroom, not battery/CPU limits.\n");

                out.append("\nRELIABILITY & NETWORK\n");
                appendHealthReliability(out, samples, events);
                appendIdleVsPlaying(out, samples);
            }

            int lmkCount = 0;
            int cachedEvictCount = 0;
            int webviewExitCount = 0;
            int crashCount = 0;
            int anrCount = 0;
            int restartCount = 0;
            JSONObject lastHttp = null;
            JSONObject lastCore = null;
            JSONObject lastScan = null;
            JSONObject lastSplash = null;
            java.util.Set<String> seenExitKeysExport = new java.util.HashSet<>();
            for (int i = 0; i < events.length(); i++) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) continue;
                String t = e.optString("type", "");
                if ("android_process_exit".equals(t)) {
                    String dk = e.optString("dedupKey", "");
                    if (!dk.isEmpty() && !seenExitKeysExport.add(dk)) continue;
                    String procName = e.optString("processName", "");
                    if (procName.contains(":sandboxed_process")) {
                        webviewExitCount++;
                        continue;
                    }
                    String r = e.optString("reason", "");
                    int imp = e.optInt("importance", -1);
                    if ("low_memory".equals(r)) {
                        if (imp <= 0 || isServerForegroundImportance(imp)) lmkCount++;
                        else cachedEvictCount++;
                    }
                    else if ("crash".equals(r) || "native_crash".equals(r)) crashCount++;
                    else if ("anr".equals(r)) anrCount++;
                } else if ("jellyfin_auto_restart_scheduled".equals(t)
                        || "sticky_service_recreated".equals(t)
                        || "jellyfin_internal_restart".equals(t)
                        || "restart_scheduled".equals(t)
                        || "native_exit_unexpected".equals(t)) {
                    restartCount++;
                } else if ("startup_http_ready".equals(t)) {
                    lastHttp = e;
                } else if ("startup_core_complete".equals(t)) {
                    if (e.optDouble("msFromLaunch", -1.0) <= CORE_INIT_ANOMALY_MS) lastCore = e;
                } else if ("library_scan_completed".equals(t)) {
                    lastScan = e;
                } else if ("splashscreen_post_scan".equals(t)) {
                    lastSplash = e;
                }
            }
            if (sel.contains(SEC_STARTUP_CRASH)) {
                out.append("\nAUTO CRASH & STARTUP SUMMARY\n");
                out.append("Rolling window (last ").append(LIMIT_EVENTS).append(" events): ")
                        .append("Server LMK (imp<=230/unknown) ").append(lmkCount)
                        .append(" · Cached UI evictions (imp>=300) ").append(cachedEvictCount)
                        .append(" · WebView sandbox ").append(webviewExitCount)
                        .append(" · Crash ").append(crashCount)
                        .append(" · ANR ").append(anrCount)
                        .append(" · Unexpected restarts ").append(restartCount).append('\n');
                out.append("Lifetime counters (monotonic since last reset): ")
                        .append("Server LMK ").append(Math.max(lmkCount, getLifetimeCounter(context, "serverLmk")))
                        .append(" · Cached evictions ").append(Math.max(cachedEvictCount, getLifetimeCounter(context, "cachedEvictions")))
                        .append(" · Crashes ").append(Math.max(crashCount, getLifetimeCounter(context, "crashes")))
                        .append(" · ANRs ").append(Math.max(anrCount, getLifetimeCounter(context, "anrs")))
                        .append(" · Restarts ").append(Math.max(restartCount, getLifetimeCounter(context, "restarts")))
                        .append(" · Starts ").append(getLifetimeCounter(context, "starts")).append('\n');
                String multiStats = buildStartupAndShutdownStats(events);
                if (!multiStats.isEmpty()) out.append(multiStats);
                if (lastCore != null) {
                    out.append(String.format(java.util.Locale.US, "Last core startup: %.2fs\n",
                            lastCore.optDouble("msFromLaunch") / 1000.0));
                }
                if (lastScan != null) {
                    out.append("Last scan: ").append(lastScan.optInt("durationSeconds")).append("s");
                    if (lastSplash != null) out.append(" (splash ").append(lastSplash.optInt("durationSeconds")).append("s)");
                    out.append('\n');
                }
            }

            if (sel.contains(SEC_TRANSCODING)) {
                out.append("\nTRANSCODING & ENCODING CONFIG\n");
                try {
                    com.fishbowl.app.JellyfinEncodingConfig.EncodingOptions enc =
                            com.fishbowl.app.JellyfinEncodingConfig.loadEncodingConfig(context);
                    com.fishbowl.app.JellyfinController ctrl = com.fishbowl.app.JellyfinController.getInstance();
                    com.fishbowl.app.JellyfinController.TranscodeStatus ts = ctrl != null ? ctrl.getTranscodeStatus() : null;
                    String threadsLabel = enc.threadCount <= 0 ? "auto" : String.valueOf(enc.threadCount);
                    boolean hwActive = !com.fishbowl.app.JellyfinEncodingConfig.HW_ACCEL_NONE.equalsIgnoreCase(enc.hardwareAccelerationType);
                    out.append("Jellyfin HW Accel: ")
                            .append(hwActive ? "ACTIVE (" + enc.hardwareAccelerationType + ")" : "NONE (SW only)")
                            .append(" · threads ").append(threadsLabel)
                            .append(" · throttle ").append(enc.enableThrottling ? "ON" : "OFF")
                            .append(" · subExtract ").append(enc.enableSubtitleExtraction ? "ON" : "OFF")
                            .append('\n');
                    com.fishbowl.app.core.HardwareAccelerationPolicy.Capabilities hwCaps =
                            com.fishbowl.app.core.HardwareAccelerationPolicy.probeRuntimeCapabilities(context);
                    out.append("HW Accel Gate: ")
                            .append(com.fishbowl.app.core.HardwareAccelerationPolicy.gateSummary(hwCaps))
                            .append('\n');
                    if (ts != null) {
                        out.append(String.format(java.util.Locale.US,
                                "Active transcodes: %d · Cache: %.1f MiB\n",
                                ts.activeSessionCount, ts.cacheBytes / (1024.0 * 1024.0)));
                    }
                    JSONObject liveDev = PerformanceSampler.deviceState(context);
                    out.append("Thermal/RAM guard: ").append(com.fishbowl.app.core.HostResourcePolicy.transcodeAdvisory(
                            liveDev.optInt("cpuCount", 1),
                            liveDev.optInt("thermalStatus", -1),
                            liveDev.optLong("ramTotalBytes", 0L),
                            liveDev.optLong("ramAvailableBytes", -1L),
                            liveDev.optBoolean("lowMemory", false))).append('\n');
                    out.append("FFmpeg Codecs: SW NEON (libx264, libx265, libdav1d, libvpx-vp9, libsvtav1; mediacodec ")
                            .append(hwCaps.ffmpegHwDecoders.isEmpty() ? "NOT built" : "built: " + hwCaps.ffmpegHwDecoders.size())
                            .append(")\n");
                } catch (RuntimeException ignored) {
                    out.append("Unavailable\n");
                }

                // Short-lived FFmpeg job log observations (exit 0 does not prove client playback).
                java.util.List<String> ffmpegJobs = new java.util.ArrayList<>();
                java.util.Set<String> seenJobIds = new java.util.HashSet<>();
                for (int i = events.length() - 1; i >= 0 && ffmpegJobs.size() < 8; i--) {
                    JSONObject ev = events.optJSONObject(i);
                    if (ev != null && "ffmpeg_job_observed".equals(ev.optString("type"))) {
                        if (!seenJobIds.add(ffmpegJobIdentity(ev))) continue;
                        String line = formatFfmpegJobLine(ev);
                        if (!line.isEmpty()) ffmpegJobs.add(line);
                    }
                }
                out.append("\nSHORT-LIVED FFMPEG JOBS (log-observed; exit != playback proof)\n");
                if (ffmpegJobs.isEmpty()) {
                    out.append("None observed in latest FFmpeg logs.\n");
                } else {
                    for (String jobLine : ffmpegJobs) out.append(jobLine).append('\n');
                }

                TranscodeLogTracker.LogIssueCounts logCounts = TranscodeLogTracker.getCachedLogIssueCounts(context);
                if (logCounts.scannedAtMs > 0L) {
                    out.append("\nPLUGIN & RUNTIME LOG OBSERVATIONS\n");
                    out.append("Trakt plugin HTTP 422 (tail 256K): ").append(logCounts.trakt422Count);
                    if (logCounts.trakt422Count > 0) {
                        out.append(" (third-party Trakt.dll rejection; check provider IDs or Scrobble/ExportMediaInfo)");
                    }
                    out.append('\n');
                    out.append("Fallback font dir warnings (tail 256K): ").append(logCounts.fontDirWarnCount).append('\n');
                }

                JSONObject latestInv = null;
                for (int i = benchmarks.length() - 1; i >= 0; i--) {
                    JSONObject b = benchmarks.optJSONObject(i);
                    if (b != null && "codec_inventory".equals(b.optString("type"))) {
                        latestInv = b;
                        break;
                    }
                }
                JSONArray codecs = latestInv != null ? latestInv.optJSONArray("androidHardwareCodecs") : null;
                if (codecs == null || codecs.length() == 0) {
                    codecs = NativeDecodeProbe.probeCodecInventory(
                            new String[]{"video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01"});
                }
                out.append("\nANDROID CODEC2 AVAILABILITY (").append(codecs.length()).append("; NOT JELLYFIN HW ACCEL)\n");
                if (codecs.length() == 0) {
                    out.append("None reported (requires Android 10+ / API 29+)\n");
                } else {
                    for (int i = 0; i < Math.min(16, codecs.length()); i++) {
                        JSONObject c = codecs.optJSONObject(i);
                        if (c == null) continue;
                        out.append(c.optBoolean("encoder") ? "ENC " : "DEC ")
                                .append(c.optString("name"))
                                .append(" (").append(c.optString("mime")).append(")");
                        int mw = c.optInt("maxWidth");
                        int mh = c.optInt("maxHeight");
                        if (mw > 0 && mh > 0) {
                            out.append(" max ").append(mw).append('x').append(mh);
                        }
                        if (c.has("maxFrameRate") && !c.isNull("maxFrameRate")) {
                            out.append(" @").append(c.optInt("maxFrameRate")).append("fps");
                        }
                        out.append('\n');
                    }
                }
            }

            if (sel.contains(SEC_COMPARISONS)) {
                String firstVsLatest = buildFirstVsLatestText(baselines, events, samples, benchmarks, reports);
                if (!firstVsLatest.isEmpty()) {
                    out.append("\nFIRST vs LATEST BASELINE\n").append(firstVsLatest);
                }
                String comparisons = buildComparisons(events, samples, benchmarks, reports);
                if (!comparisons.isEmpty()) {
                    out.append("\nCOMPARISON REPORT\n").append(comparisons);
                }

                java.util.List<HwSwComparisonCard> expHwSw = buildHwSwComparisons(benchmarks);
                if (!expHwSw.isEmpty()) {
                    out.append("\nHW vs SW METHOD COMPARISONS (measured comparable pairs)\n");
                    for (HwSwComparisonCard card : expHwSw) {
                        out.append(card.title).append(" [").append(card.resolution).append("]\n");
                        out.append("  ").append(card.hw.methodLabel)
                                .append(": dec=").append(card.hw.decoder)
                                .append(", enc=").append(card.hw.encoder)
                                .append(", path=").append(card.hw.processingPath)
                                .append(", fps=").append(card.hw.fpsText)
                                .append(", speed=").append(card.hw.speedText)
                                .append(", cpu=").append(card.hw.cpuText)
                                .append(", ram=").append(card.hw.ramText)
                                .append(", swap=").append(card.hw.swapText)
                                .append(", therm=").append(card.hw.thermalText)
                                .append(", bat=").append(card.hw.batteryText).append('\n');
                        out.append("  ").append(card.sw.methodLabel)
                                .append(": dec=").append(card.sw.decoder)
                                .append(", enc=").append(card.sw.encoder)
                                .append(", path=").append(card.sw.processingPath)
                                .append(", fps=").append(card.sw.fpsText)
                                .append(", speed=").append(card.sw.speedText)
                                .append(", cpu=").append(card.sw.cpuText)
                                .append(", ram=").append(card.sw.ramText)
                                .append(", swap=").append(card.sw.swapText)
                                .append(", therm=").append(card.sw.thermalText)
                                .append(", bat=").append(card.sw.batteryText).append('\n');
                        for (MetricRow v : card.verdicts) {
                            out.append("  ").append(v.label).append(": ").append(v.value)
                                    .append(" (").append(v.note).append(")\n");
                        }
                    }
                }
                ModeDurationTotals expModeTotals = buildModeDurationTotals(reports);
                if (expModeTotals.hasAny()) {
                    out.append("\nACTUAL DURATION BY MODE\n");
                    if (expModeTotals.directPlayMs > 0L) out.append("Direct Play: ").append(formatDurationShort(expModeTotals.directPlayMs)).append('\n');
                    if (expModeTotals.directStreamMs > 0L) out.append("Remux: ").append(formatDurationShort(expModeTotals.directStreamMs)).append('\n');
                    if (expModeTotals.audioOnlyMs > 0L) out.append("Audio-Only: ").append(formatDurationShort(expModeTotals.audioOnlyMs)).append('\n');
                    if (expModeTotals.hwVideoMs > 0L) out.append("HW Video Transcode: ").append(formatDurationShort(expModeTotals.hwVideoMs)).append('\n');
                    if (expModeTotals.swVideoMs > 0L) out.append("SW Video Transcode: ").append(formatDurationShort(expModeTotals.swVideoMs)).append('\n');
                    if (expModeTotals.unbucketedMs > 0L) out.append("Legacy/Unbucketed: ").append(formatDurationShort(expModeTotals.unbucketedMs)).append('\n');
                }
                java.util.List<PlaybackPathStat> expPaths = buildPlaybackPathBreakdown(reports);
                if (!expPaths.isEmpty()) {
                    out.append("\nPLAYBACK PATH BREAKDOWN\n");
                    for (PlaybackPathStat ps : expPaths) {
                        out.append(ps.path).append(": ").append(ps.sessions).append(" session(s)")
                                .append(String.format(java.util.Locale.US, " · avg stalls %.1f", ps.avgStalls))
                                .append(" · dur ").append(formatDurationShort(ps.totalDurationMs));
                        if (ps.avgPeakPssMb != null) out.append(String.format(java.util.Locale.US, " · PSS %.0f MB", ps.avgPeakPssMb));
                        if (ps.avgPeakTempC != null) out.append(String.format(java.util.Locale.US, " · %.1f C", ps.avgPeakTempC));
                        out.append('\n');
                    }
                }

                int speedTotal = 0;
                for (int i = 0; i < benchmarks.length(); i++) {
                    JSONObject item = benchmarks.optJSONObject(i);
                    if (item == null) continue;
                    String t = item.optString("type", "");
                    if (!"codec_inventory".equals(t) && !"decode_fixture".equals(t) && !"idle_snapshot".equals(t)) speedTotal++;
                }
                int showCap = Math.min(40, speedTotal);
                out.append("\nSYNTHETIC BENCHMARK SPEEDS (latest ").append(showCap).append(" of ")
                        .append(speedTotal).append("; not real playback)\n");
                if (speedTotal == 0) {
                    out.append("Speed tests pending — stop Jellyfin and tap RUN ALL (or auto-run when cool).\n");
                } else {
                    int shown = 0;
                    for (int i = benchmarks.length() - 1; i >= 0 && shown < 40; i--) {
                        JSONObject item = benchmarks.optJSONObject(i);
                        if (item == null) continue;
                        String type = item.optString("type", "");
                        if ("codec_inventory".equals(type) || "decode_fixture".equals(type) || "idle_snapshot".equals(type)) continue;
                        shown++;
                        out.append(nonEmpty(item, "backend", "type")).append(" · ")
                                .append(nonEmpty(item, "encoder", "decoder", "codec", "sourceCodec"))
                                .append(": ").append(item.optString("status"));
                        if (item.has("speedX") && !item.isNull("speedX")) {
                            out.append(String.format(java.util.Locale.US, " · %.2fx", item.optDouble("speedX")));
                        }
                        if (item.has("peakRssKiB") && !item.isNull("peakRssKiB")) {
                            out.append(String.format(java.util.Locale.US, " · %.0fM", item.optDouble("peakRssKiB") / 1024.0));
                        }
                        if (item.has("failureCategory") && !item.isNull("failureCategory")) {
                            out.append(" · ").append(item.optString("failureCategory"));
                        }
                        out.append('\n');
                    }
                }
            }
            return out.toString();
        }
    }

    public static String summary(Context context) throws Exception {
        synchronized (LOCK) {
            JSONArray events = read(file(context, "events"));
            JSONArray samples = read(file(context, "samples"));
            JSONArray benchmarks = read(file(context, "benchmarks"));
            StringBuilder result = new StringBuilder();
            result.append("Saved: ").append(events.length()).append(" events · ")
                    .append(samples.length()).append(" samples · ")
                    .append(benchmarks.length()).append(" test results\n\n");
            result.append("BENCHMARKS (latest 12)\n");
            for (int i = benchmarks.length() - 1; i >= Math.max(0, benchmarks.length() - 12); i--) {
                JSONObject item = benchmarks.optJSONObject(i);
                if (item == null) continue;
                result.append(new java.util.Date(item.optLong("timeMs"))).append('\n')
                        .append(nonEmpty(item, "backend", "type")).append(" · ")
                        .append(nonEmpty(item, "encoder", "decoder", "codec", "sourceCodec"))
                        .append(": ").append(item.optString("status")).append(" · ")
                        .append(metric(item, "speedX", "x")).append(" · ")
                        .append(metric(item, "fps", " fps")).append(" · peak RSS ")
                        .append(metric(item, "peakRssKiB", " KiB")).append('\n');
                if (item.has("sourceCodec")) {
                    result.append(item.optString("sourceCodec")).append(" ")
                            .append(item.optInt("sourceBitDepth")).append("-bit · frames ")
                            .append(metric(item, "frames", "")).append("/")
                            .append(item.optInt("expectedFrames")).append('\n');
                }
                if (item.has("failureCategory")) result.append(item.optString("failureCategory")).append('\n');
            }
            String comparison = compareLatestBenchmarks(benchmarks);
            if (!comparison.isEmpty()) {
                result.append("\nBENCHMARK DELTAS (latest vs previous)\n").append(comparison);
            }
            result.append("\nLATEST SAMPLE\n");
            JSONObject last = samples.optJSONObject(samples.length() - 1);
            if (last != null) {
                result.append(new java.util.Date(last.optLong("timeMs"))).append('\n');
                result.append("Health: ").append(metric(last, "healthLatencyMs", " ms")).append('\n');
                result.append("Playing: ").append(metric(last, "sessionCount", ""))
                        .append(" · transcodes: ").append(metric(last, "transcodeCount", "")).append('\n');
                for (String key : new String[]{"appProcess", "jellyfinProcess"}) {
                    JSONObject p = last.optJSONObject(key);
                    result.append(key).append(": PSS ").append(metric(p, "pssKiB", " KiB"))
                            .append(" · SwapPSS ").append(metric(p, "swapPssKiB", " KiB"))
                            .append(" · CPU ").append(metric(p, "cpuPercentAllCores", "%")).append('\n');
                }
                if (last.has("combinedPssKiB")) {
                    result.append("Combined: PSS ").append(metric(last, "combinedPssKiB", " KiB"))
                            .append(" · SwapPSS ").append(metric(last, "combinedSwapPssKiB", " KiB")).append('\n');
                }
                JSONObject dev = last.optJSONObject("device");
                if (dev != null) {
                    result.append("RAM avail: ").append(metric(dev, "ramAvailableBytes", " B"))
                            .append(" · Swap free: ").append(metric(dev, "swapFreeKiB", " KiB")).append('\n');
                    if (dev.has("swapInPagesDelta") && !dev.isNull("swapInPagesDelta")) {
                        result.append("Swap delta: in ").append(dev.optLong("swapInPagesDelta"))
                                .append(" · out ").append(dev.optLong("swapOutPagesDelta"))
                                .append(" · majflt ").append(dev.optLong("majorFaultsDelta"))
                                .append(" · compactStall ").append(dev.optLong("compactStallDelta")).append('\n');
                    }
                }
                if (last.has("transcodeAdvisory")) {
                    result.append("Advisory: ").append(last.optString("transcodeAdvisory")).append('\n');
                }
            } else result.append("No samples yet.\n");
            result.append("\nRECENT EVENTS\n");
            for (int i = events.length() - 1; i >= Math.max(0, events.length() - 12); i--) {
                JSONObject item = events.optJSONObject(i);
                if (item == null) continue;
                result.append(new java.util.Date(item.optLong("timeMs"))).append('\n')
                        .append(item.optString("type"));
                if (item.has("reason")) result.append(" · ").append(item.optString("reason"));
                if (item.has("exitCode")) result.append(" · exit ").append(item.optString("exitCode"));
                if (item.has("totalMs")) result.append(" · ").append(metric(item, "totalMs", " ms"));
                if (item.has("msFromLaunch")) result.append(" · ").append(metric(item, "msFromLaunch", " ms from launch"));
                if (item.has("mode")) result.append(" · ").append(item.optString("mode"));
                if (item.has("success")) result.append(item.optBoolean("success") ? " · success" : " · failed");
                if (item.has("suppressed")) result.append(item.optBoolean("suppressed") ? " · reduced" : " · normal");
                if (item.has("durationMs")) result.append(" · ").append(metric(item, "durationMs", " ms"));
                if (item.has("durationSeconds")) result.append(" · ").append(metric(item, "durationSeconds", " s"));
                result.append('\n');
            }
            com.fishbowl.app.core.CrashLoopGuard.Snapshot guard =
                    com.fishbowl.app.core.CrashLoopGuard.getSnapshot(context, System.currentTimeMillis());
            result.append("\nCRASH-LOOP GUARD\n");
            result.append("Window: ").append(guard.activeInWindow).append('/').append(guard.maxRestarts)
                    .append(" active in 10 min");
            if (guard.windowExpiresInMs > 0L) {
                result.append(" (expires in ").append(guard.windowExpiresInMs / 1000L).append("s)");
            }
            result.append('\n');
            for (int i = guard.entries.size() - 1; i >= Math.max(0, guard.entries.size() - 5); i--) {
                com.fishbowl.app.core.CrashLoopGuard.RestartEntry e = guard.entries.get(i);
                result.append(new java.util.Date(e.timestampMs)).append(" · ")
                        .append(e.category).append(" · ").append(e.detail).append('\n');
            }
            java.util.List<String> exitLines = getRecentAndroidExitLines(context, 6);
            if (!exitLines.isEmpty()) {
                result.append("\nANDROID PROCESS EXITS (latest ").append(exitLines.size()).append(")\n");
                for (String line : exitLines) {
                    result.append(line).append('\n');
                }
            }
            return result.toString();
        }
    }
}
