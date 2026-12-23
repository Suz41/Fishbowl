package com.fishbowl.app.diagnostics;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.PowerManager;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import com.fishbowl.app.JellyfinController;
import com.fishbowl.app.core.AppPaths;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** One lightweight snapshot per minute while the foreground service owns a running server. */
public final class PerformanceSampler {
    private final Map<Integer, CpuPoint> previous = new HashMap<>();

    private static final class CpuPoint {
        final long ticks, startTicks, timeMs;
        CpuPoint(long ticks, long startTicks, long timeMs) {
            this.ticks = ticks; this.startTicks = startTicks; this.timeMs = timeMs;
        }
    }

    // Linux stat's command may contain spaces or parentheses; split only after the last ')'.
    static long[] parseProcStat(String line) {
        int close = line.lastIndexOf(')');
        if (close < 0) throw new IllegalArgumentException("Malformed stat");
        String[] fields = line.substring(close + 1).trim().split("\\s+");
        return new long[]{Long.parseLong(fields[11]) + Long.parseLong(fields[12]),
                Long.parseLong(fields[19])};
    }

    static Double cpuPercent(long deltaTicks, long clockTicks, long deltaMs) {
        if (deltaTicks < 0 || clockTicks <= 0 || deltaMs <= 0) return null;
        return deltaTicks * 100_000.0 / clockTicks / deltaMs;
    }

    static JSONObject deviceState(Context context) {
        JSONObject item = new JSONObject();
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(info);
                DiagnosticHistory.put(item, "ramTotalBytes", info.totalMem);
                DiagnosticHistory.put(item, "ramAvailableBytes", info.availMem);
                DiagnosticHistory.put(item, "lowMemory", info.lowMemory);
            }
        } catch (RuntimeException ignored) {}
        int thermal = -1;
        try { thermal = new ResourceMonitor(context).getThermalStatus(); }
        catch (RuntimeException ignored) {}
        DiagnosticHistory.put(item, "thermalStatus", thermal >= 0 ? thermal : null);
        try {
            Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                int temp = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                DiagnosticHistory.put(item, "batteryPercent", level >= 0 && scale > 0 ? level * 100.0 / scale : null);
                DiagnosticHistory.put(item, "batteryTempC", temp != Integer.MIN_VALUE ? temp / 10.0 : null);
                DiagnosticHistory.put(item, "plugged", battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0);
            }
        } catch (RuntimeException ignored) {}
        DiagnosticHistory.put(item, "cpuCount", Runtime.getRuntime().availableProcessors());
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("SwapTotal:") || line.startsWith("SwapFree:")) {
                    String[] fields = line.split("\\s+");
                    DiagnosticHistory.put(item, fields[0].startsWith("SwapTotal") ? "swapTotalKiB" : "swapFreeKiB",
                            Long.parseLong(fields[1]));
                }
            }
        } catch (Exception ignored) {}
        return item;
    }

    private JSONObject process(int pid, Map<Integer, CpuPoint> current) {
        JSONObject item = new JSONObject();
        DiagnosticHistory.put(item, "pid", pid > 0 ? pid : null);
        if (pid <= 0) return item;
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/" + pid + "/stat"))) {
            long[] stat = parseProcStat(reader.readLine());
            CpuPoint point = new CpuPoint(stat[0], stat[1], SystemClock.elapsedRealtime());
            current.put(pid, point);
            CpuPoint old = previous.get(pid);
            if (old != null && old.startTicks == point.startTicks) {
                Double raw = cpuPercent(point.ticks - old.ticks, Os.sysconf(OsConstants._SC_CLK_TCK),
                        point.timeMs - old.timeMs);
                DiagnosticHistory.put(item, "cpuPercentOneCore", raw);
                DiagnosticHistory.put(item, "cpuPercentAllCores",
                        raw == null ? null : raw / Runtime.getRuntime().availableProcessors());
            }
        } catch (Exception ignored) {}
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/" + pid + "/smaps_rollup"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] fields = line.split("\\s+");
                if (fields.length < 2) continue;
                switch (fields[0]) {
                    case "Rss:": DiagnosticHistory.put(item, "rssKiB", Long.parseLong(fields[1])); break;
                    case "Pss:": DiagnosticHistory.put(item, "pssKiB", Long.parseLong(fields[1])); break;
                    case "SwapPss:": DiagnosticHistory.put(item, "swapPssKiB", Long.parseLong(fields[1])); break;
                }
            }
        } catch (Exception ignored) {}
        return item;
    }

    private JSONArray visibleFfmpeg(Map<Integer, CpuPoint> current) {
        JSONArray result = new JSONArray();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return result;
        String binary = AppPaths.getFfmpegBinary().getAbsolutePath();
        byte[] buffer = new byte[1024];
        for (File dir : entries) {
            if (result.length() >= 16) break;
            try {
                int pid = Integer.parseInt(dir.getName());
                try (FileInputStream stream = new FileInputStream(new File(dir, "cmdline"))) {
                    int count = stream.read(buffer);
                    if (count <= 0) continue;
                    int end = 0;
                    while (end < count && buffer[end] != 0) end++;
                    if (!binary.equals(new String(buffer, 0, end, StandardCharsets.UTF_8))) continue;
                }
                result.put(process(pid, current));
            } catch (Exception ignored) {}
        }
        return result;
    }

    public void capture(Context context, JellyfinController controller, int sessionCount,
                        int transcodeCount, int directPlayCount, int directStreamCount, long sessionsAtMs) {
        if (controller == null || !controller.isRunning()) {
            previous.clear();
            return;
        }
        JSONObject item = DiagnosticHistory.entry("performance_sample");
        DiagnosticHistory.put(item, "device", deviceState(context));
        DiagnosticHistory.put(item, "serverState", controller.getState().name());
        DiagnosticHistory.put(item, "serverStage", controller.getStartupStage().name());
        DiagnosticHistory.put(item, "restartCounter", controller.getRestartCount());
        DiagnosticHistory.put(item, "uptimeSeconds", Math.max(0,
                (System.currentTimeMillis() - controller.getServerStartTimeMs()) / 1000));
        boolean fresh = sessionsAtMs > 0 && SystemClock.elapsedRealtime() - sessionsAtMs <= 60_000L;
        DiagnosticHistory.put(item, "sessionCount", fresh ? sessionCount : null);
        DiagnosticHistory.put(item, "transcodeCount", fresh ? transcodeCount : null);
        DiagnosticHistory.put(item, "directPlayCount", fresh ? directPlayCount : null);
        DiagnosticHistory.put(item, "directStreamCount", fresh ? directStreamCount : null);
        DiagnosticHistory.put(item, "knownLibraryScanActive", com.fishbowl.app.jellyfin.JellyfinLibrarySync.isScanInProgress());
        Map<Integer, CpuPoint> current = new HashMap<>();
        DiagnosticHistory.put(item, "appProcess", process(android.os.Process.myPid(), current));
        DiagnosticHistory.put(item, "jellyfinProcess", process(controller.getDiagnosticProcessId(), current));
        // An empty list is not proof of no FFmpeg processes (Android procfs restrictions).
        if (!fresh || transcodeCount > 0) {
            DiagnosticHistory.put(item, "visibleFfmpegProcesses", visibleFfmpeg(current));
        }
        previous.clear();
        previous.putAll(current);

        HttpURLConnection connection = null;
        long start = SystemClock.elapsedRealtime();
        try {
            connection = (HttpURLConnection) new URL("http://127.0.0.1:8096/health").openConnection();
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(1000);
            connection.setInstanceFollowRedirects(false);
            int status = connection.getResponseCode();
            DiagnosticHistory.put(item, "healthHttpStatus", status);
            DiagnosticHistory.put(item, "healthLatencyMs", SystemClock.elapsedRealtime() - start);
        } catch (Exception e) {
            DiagnosticHistory.put(item, "healthProbeError", e.getClass().getSimpleName());
        } finally {
            if (connection != null) connection.disconnect();
        }
        DiagnosticHistory.sample(context, item);
    }
}
