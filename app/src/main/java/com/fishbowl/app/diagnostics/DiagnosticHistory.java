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
    public static void playbackReport(Context context, JSONObject item) {
        upsert(context, "reports", 60, "reportId", item);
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
            for (String ring : new String[]{"events", "samples", "benchmarks", "reports"}) {
                try {
                    AtomicFile target = file(context, ring);
                    target.delete();
                } catch (RuntimeException ignored) {}
            }
        }
        context.getSharedPreferences(PREF_DIAG_CONFIG, Context.MODE_PRIVATE)
                .edit().remove(KEY_AUTO_SUITE_BUILD).apply();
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

    static String buildStartupAndShutdownStats(JSONArray events) {
        if (events == null || events.length() == 0) return "";
        java.util.List<Double> allHttp = new java.util.ArrayList<>();
        java.util.List<Double> fastHttp = new java.util.ArrayList<>();
        java.util.List<Double> fullHttp = new java.util.ArrayList<>();
        int fgStarts = 0, bgStarts = 0;
        java.util.List<String> recentStarts = new java.util.ArrayList<>();
        java.util.List<Double> stopDurations = new java.util.ArrayList<>();
        int forceKills = 0;
        JSONObject lastStop = null;
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e == null) continue;
            String t = e.optString("type", "");
            if ("startup_http_ready".equals(t) && e.has("totalMs") && !e.isNull("totalMs")) {
                double sec = e.optDouble("totalMs") / 1000.0;
                allHttp.add(sec);
                boolean fast = e.optBoolean("fastPath", false);
                if (fast) fastHttp.add(sec); else fullHttp.add(sec);
                String ctx = "n/a";
                if (e.has("appInForeground") && !e.isNull("appInForeground")) {
                    if (e.optBoolean("appInForeground")) { fgStarts++; ctx = "FG"; }
                    else { bgStarts++; ctx = "BG"; }
                }
                recentStarts.add(String.format(java.util.Locale.US, "%.2fs(%s/%s)",
                        sec, fast ? "fast" : "full", ctx));
            } else if ("jellyfin_stop_requested".equals(t)) {
                lastStop = e;
                if (e.optBoolean("forceKillRequested", false)) forceKills++;
                if (e.has("durationMs") && !e.isNull("durationMs")) {
                    stopDurations.add(e.optDouble("durationMs") / 1000.0);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!allHttp.isEmpty()) {
            java.util.Collections.sort(allHttp);
            double min = allHttp.get(0);
            double med = allHttp.get(allHttp.size() / 2);
            double max = allHttp.get(allHttp.size() - 1);
            sb.append(String.format(java.util.Locale.US,
                    "Starts (%d): min %.2fs · med %.2fs · max %.2fs", allHttp.size(), min, med, max));
            if (fgStarts > 0 || bgStarts > 0) sb.append(" · FG ").append(fgStarts).append(" / BG ").append(bgStarts);
            sb.append('\n');
            if (!fastHttp.isEmpty() || !fullHttp.isEmpty()) {
                sb.append("Fast vs Full: ");
                if (!fastHttp.isEmpty()) sb.append(String.format(java.util.Locale.US, "fast %.2fs (%d)",
                        avg(fastHttp), fastHttp.size()));
                if (!fastHttp.isEmpty() && !fullHttp.isEmpty()) sb.append(" · ");
                if (!fullHttp.isEmpty()) sb.append(String.format(java.util.Locale.US, "full %.2fs (%d)",
                        avg(fullHttp), fullHttp.size()));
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
        double idleCpu = 0, playCpu = 0, idlePss = 0, playPss = 0;
        for (int i = 0; i < samples.length(); i++) {
            JSONObject s = samples.optJSONObject(i);
            if (s == null || !s.has("sessionCount") || s.isNull("sessionCount")) continue;
            boolean playing = s.optInt("sessionCount") > 0;
            JSONObject jf = s.optJSONObject("jellyfinProcess");
            double cpu = (jf != null && jf.has("cpuPercentAllCores") && !jf.isNull("cpuPercentAllCores"))
                    ? jf.optDouble("cpuPercentAllCores") : 0.0;
            double pss = (s.has("combinedPssKiB") && !s.isNull("combinedPssKiB"))
                    ? s.optDouble("combinedPssKiB") / 1024.0
                    : (jf != null && jf.has("pssKiB") && !jf.isNull("pssKiB") ? jf.optDouble("pssKiB") / 1024.0 : 0.0);
            if (playing) { playN++; playCpu += cpu; playPss += pss; }
            else { idleN++; idleCpu += cpu; idlePss += pss; }
        }
        if (idleN > 0) sb.append(String.format(java.util.Locale.US,
                "Idle (%d min): CPU %.2f%% · PSS %.0f MiB\n", idleN, idleCpu / idleN, idlePss / idleN));
        if (playN > 0) sb.append(String.format(java.util.Locale.US,
                "Playing (%d min): CPU %.2f%% · PSS %.0f MiB\n", playN, playCpu / playN, playPss / playN));
    }

    static String buildComparisons(JSONArray events, JSONArray samples,
                                   JSONArray benchmarks, JSONArray reports) {
        StringBuilder sb = new StringBuilder();

        // 1) Startup latest vs previous
        JSONObject curHttp = null, prevHttp = null;
        JSONObject curScan = null, prevScan = null;
        if (events != null) {
            for (int i = events.length() - 1; i >= 0; i--) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) continue;
                String t = e.optString("type", "");
                if ("startup_http_ready".equals(t)) {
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
                if ("Direct Play".equals(mode) || "Direct Stream".equals(mode)) {
                    dpN++; dpStall += r.optInt("stallEvents");
                    if (r.has("combinedPssPeakKiB") && !r.isNull("combinedPssPeakKiB")) {
                        dpPss += r.optDouble("combinedPssPeakKiB") / 1024.0; dpPssN++;
                    }
                    if (r.has("batteryTempPeakC") && !r.isNull("batteryTempPeakC")) {
                        dpTemp += r.optDouble("batteryTempPeakC"); dpTempN++;
                    }
                } else if ("Transcoding".equals(mode)) {
                    trN++; trStall += r.optInt("stallEvents");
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

        // 4) Hardware vs Software codec decode comparison
        if (benchmarks != null && benchmarks.length() > 0) {
            java.util.Map<String, Double> sw = new java.util.LinkedHashMap<>();
            java.util.Map<String, Double> hw = new java.util.LinkedHashMap<>();
            for (int i = 0; i < benchmarks.length(); i++) {
                JSONObject b = benchmarks.optJSONObject(i);
                if (b == null || !"completed".equals(b.optString("status"))) continue;
                if (!b.has("speedX") || b.isNull("speedX")) continue;
                String backend = b.optString("backend", "");
                String codec = b.optString("sourceCodec", "");
                if (codec.isEmpty()) continue;
                if ("software".equals(backend)) sw.put(codec, b.optDouble("speedX"));
                else if ("android_mediacodec".equals(backend)) hw.put(codec, b.optDouble("speedX"));
            }
            for (java.util.Map.Entry<String, Double> e : sw.entrySet()) {
                Double hwSpeed = hw.get(e.getKey());
                if (hwSpeed != null && e.getValue() > 0.0) {
                    String line = formatHwVsSwComparison(e.getKey(), hwSpeed, e.getValue());
                    if (!line.isEmpty()) sb.append(line).append('\n');
                }
            }
        }

        // 5) Latest vs previous benchmark runs
        String benchDeltas = compareLatestBenchmarks(benchmarks);
        if (!benchDeltas.isEmpty()) sb.append(benchDeltas);

        return sb.toString();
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
        if (e.has("speedX") && !e.isNull("speedX")) {
            sb.append(String.format(java.util.Locale.US, " · %.2fx", e.optDouble("speedX")));
        }
        if (!exit.isEmpty()) sb.append(" · ").append(exit);
        return sb.toString();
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

    private static String formatDurationShort(long ms) {
        long totalSec = Math.max(0L, ms / 1000L);
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        if (h > 0) return String.format(java.util.Locale.US, "%dh %02dm", h, m);
        return String.format(java.util.Locale.US, "%dm %02ds", m, s);
    }

    static Double computeUnpluggedDrainPerHour(JSONArray samples) {
        if (samples == null || samples.length() < 2) return null;
        double totalDrop = 0.0;
        long totalMs = 0L;
        Double prevPct = null;
        long prevTime = 0L;
        for (int i = 0; i < samples.length(); i++) {
            JSONObject s = samples.optJSONObject(i);
            if (s == null) continue;
            JSONObject dev = s.optJSONObject("device");
            if (dev == null || !dev.has("plugged") || dev.isNull("plugged") || dev.optBoolean("plugged")) {
                prevPct = null;
                continue;
            }
            if (!dev.has("batteryPercent") || dev.isNull("batteryPercent")) {
                prevPct = null;
                continue;
            }
            double pct = dev.optDouble("batteryPercent");
            long t = s.optLong("timeMs");
            if (prevPct != null && t > prevTime && t - prevTime <= 180_000L && prevPct >= pct) {
                totalDrop += (prevPct - pct);
                totalMs += (t - prevTime);
            }
            prevPct = pct;
            prevTime = t;
        }
        if (totalMs < 5L * 60L * 1000L) return null;
        return totalDrop * 3_600_000.0 / totalMs;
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
            sb.append(String.format(java.util.Locale.US, "Health OK: %d/%d (%.1f%%)",
                    ok, total, ok * 100.0 / total));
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
            return report.toString(2);
        }
    }

    public static JSONObject loadDashboardSnapshot(Context context) throws Exception {
        JSONObject snap = new JSONObject();
        synchronized (LOCK) {
            snap.put("events", read(file(context, "events")));
            snap.put("samples", read(file(context, "samples")));
            snap.put("benchmarks", read(file(context, "benchmarks")));
            snap.put("reports", read(file(context, "reports")));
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
            java.text.SimpleDateFormat tf = new java.text.SimpleDateFormat("MMM d HH:mm", java.util.Locale.US);
            StringBuilder out = new StringBuilder();
            out.append("CHIPSET: ").append(Build.MODEL).append(" · ").append(chipsetLabel())
                    .append(" · API ").append(Build.VERSION.SDK_INT).append('\n');
            out.append("SAVED: ").append(reports.length()).append(" movies · ")
                    .append(samples.length()).append(" min samples · ")
                    .append(benchmarks.length()).append(" tests · ")
                    .append(events.length()).append(" events\n");

            if (sel.contains(SEC_MOVIES)) {
                if (activeLines != null && !activeLines.isEmpty()) {
                    out.append("\nPLAYING NOW (AUTO TRACKING)\n");
                    for (String line : activeLines) out.append(line).append('\n');
                }
                out.append("\nMOVIE & PLAYBACK REPORTS (latest 10)\n");
            if (reports.length() == 0) {
                out.append("None yet. Play any movie/episode and it records automatically.\n");
            } else {
                for (int i = reports.length() - 1; i >= Math.max(0, reports.length() - 10); i--) {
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
                    if (!conv.isEmpty()) out.append("  Convert: ").append(conv).append('\n');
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
                Double drainPerHr = computeUnpluggedDrainPerHour(samples);
                out.append("Battery drain (unplugged): ")
                        .append(drainPerHr != null
                                ? String.format(java.util.Locale.US, "%.1f%%/hr\n", drainPerHr)
                                : "need >=5 min unplugged\n");

                out.append("\nRELIABILITY & NETWORK\n");
                appendHealthReliability(out, samples, events);
                appendIdleVsPlaying(out, samples);
            }

            int lmkCount = 0;
            int crashCount = 0;
            int anrCount = 0;
            int restartCount = 0;
            JSONObject lastHttp = null;
            JSONObject lastCore = null;
            JSONObject lastScan = null;
            JSONObject lastSplash = null;
            for (int i = 0; i < events.length(); i++) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) continue;
                String t = e.optString("type", "");
                if ("android_process_exit".equals(t)) {
                    String r = e.optString("reason", "");
                    if ("low_memory".equals(r)) lmkCount++;
                    else if ("crash".equals(r) || "native_crash".equals(r)) crashCount++;
                    else if ("anr".equals(r)) anrCount++;
                } else if ("restart_scheduled".equals(t) || "native_exit_unexpected".equals(t)) {
                    restartCount++;
                } else if ("startup_http_ready".equals(t)) {
                    lastHttp = e;
                } else if ("startup_core_complete".equals(t)) {
                    lastCore = e;
                } else if ("library_scan_completed".equals(t)) {
                    lastScan = e;
                } else if ("splashscreen_post_scan".equals(t)) {
                    lastSplash = e;
                }
            }
            if (sel.contains(SEC_STARTUP_CRASH)) {
                out.append("\nAUTO CRASH & STARTUP SUMMARY\n");
                out.append("Exits: LMK ").append(lmkCount).append(" · Crash ").append(crashCount)
                        .append(" · ANR ").append(anrCount).append(" · Unexpected restarts ").append(restartCount).append('\n');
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
                for (int i = events.length() - 1; i >= 0 && ffmpegJobs.size() < 6; i--) {
                    JSONObject ev = events.optJSONObject(i);
                    if (ev != null && "ffmpeg_job_observed".equals(ev.optString("type"))) {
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
                String comparisons = buildComparisons(events, samples, benchmarks, reports);
                if (!comparisons.isEmpty()) {
                    out.append("\nCOMPARISON REPORT\n").append(comparisons);
                }

                out.append("\nSYNTHETIC BENCHMARK SPEEDS (latest 14; not real playback)\n");
                if (benchmarks.length() == 0) {
                    out.append("Speed tests pending — stop Jellyfin and tap RUN ALL (or auto-run when cool).\n");
                } else {
                    int shown = 0;
                    for (int i = benchmarks.length() - 1; i >= 0 && shown < 14; i--) {
                        JSONObject item = benchmarks.optJSONObject(i);
                        if (item == null) continue;
                        String type = item.optString("type", "");
                        if ("codec_inventory".equals(type) || "decode_fixture".equals(type)) continue;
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
            return result.toString();
        }
    }
}
