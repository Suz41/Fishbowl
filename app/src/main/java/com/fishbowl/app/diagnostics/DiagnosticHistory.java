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
    private static final ExecutorService EVENTS = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FishbowlDiagnosticEvents");
        t.setDaemon(true);
        return t;
    });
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
            if (!file.getBaseFile().exists() && !new File(file.getBaseFile().getPath() + ".bak").exists()) {
                return new JSONArray();
            }
            return new JSONArray(new String(file.readFully(), StandardCharsets.UTF_8));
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
                return true;
            } catch (Exception e) {
                if (stream != null && target != null) target.failWrite(stream);
                Log.w(TAG, "Could not persist " + ring, e);
                return false;
            }
        }
    }

    public static void event(Context context, JSONObject item) { append(context, "events", 250, item); }
    public static void sample(Context context, JSONObject item) { append(context, "samples", 720, item); }
    public static void benchmark(Context context, JSONObject item) { append(context, "benchmarks", 80, item); }

    public static void eventAsync(Context context, JSONObject item) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        EVENTS.execute(() -> event(app, item));
    }

    public static void recordProcessStart(Context context) {
        Context app = context.getApplicationContext();
        EVENTS.execute(() -> {
            JSONObject started = entry("app_started");
            put(started, "androidSdk", Build.VERSION.SDK_INT);
            put(started, "previousStackActivePreference",
                    app.getSharedPreferences("fishbowl_service", Context.MODE_PRIVATE).getBoolean("stack_active", false));
            event(app, started);
            if (Build.VERSION.SDK_INT < 30) return;
            importAndroidExits(app);
        });
    }

    @android.annotation.TargetApi(30)
    private static void importAndroidExits(Context app) {
        try {
            ActivityManager manager = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) return;
            // Only this package's exit records, not system-wide process history.
            java.util.List<ApplicationExitInfo> exits = manager.getHistoricalProcessExitReasons(null, 0, 32);
            long cursor = app.getSharedPreferences("diagnostic_exit_cursor", Context.MODE_PRIVATE)
                    .getLong("timeMs", 0L);
            long newest = cursor;
            for (int i = exits.size() - 1; i >= 0; i--) {
                ApplicationExitInfo exit = exits.get(i);
                if (exit.getTimestamp() < cursor) continue;
                JSONObject item = entry("android_process_exit");
                put(item, "timeMs", exit.getTimestamp());
                put(item, "dedupKey", exit.getTimestamp() + ":" + exit.getPid() + ":" + exit.getReason());
                put(item, "exitedPid", exit.getPid());
                put(item, "androidReason", exit.getReason());
                put(item, "reason", exitReason(exit.getReason()));
                put(item, "status", exit.getStatus());
                put(item, "pssKiB", exit.getPss() > 0 ? exit.getPss() : null);
                put(item, "rssKiB", exit.getRss() > 0 ? exit.getRss() : null);
                // Version/PID in entry describe the importer, not necessarily the old process.
                put(item, "historicalRecord", true);
                if (!append(app, "events", 250, item)) return;
                newest = Math.max(newest, exit.getTimestamp());
            }
            // Keep the most recent timestamp inclusive so equal-time records can be deduplicated.
            app.getSharedPreferences("diagnostic_exit_cursor", Context.MODE_PRIVATE)
                    .edit().putLong("timeMs", newest).apply();
        } catch (RuntimeException e) {
            JSONObject unavailable = entry("android_exit_history_unavailable");
            put(unavailable, "reason", e.getClass().getSimpleName());
            event(app, unavailable);
        }
    }

    static String exitReason(int reason) {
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

    public static String exportJson(Context context) throws Exception {
        synchronized (LOCK) {
            JSONObject report = new JSONObject();
            put(report, "schemaVersion", 1);
            put(report, "exportedAtMs", System.currentTimeMillis());
            put(report, "deviceModel", Build.MODEL);
            put(report, "androidSdk", Build.VERSION.SDK_INT);
            put(report, "abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : null);
            put(report, "cpuCount", Runtime.getRuntime().availableProcessors());
            for (String ring : new String[]{"events", "samples", "benchmarks"}) {
                report.put(ring, read(file(context, ring)));
            }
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
                        .append(item.optString("backend", item.optString("type"))).append(" · ")
                        .append(item.optString("encoder", item.optString("decoder", item.optString("sourceCodec", ""))))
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
            return result.toString();
        }
    }
}
