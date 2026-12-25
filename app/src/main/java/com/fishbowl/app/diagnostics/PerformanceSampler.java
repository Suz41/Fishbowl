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
    private Map<String, Long> previousVmstat;

    private static final class CpuPoint {
        final long ticks, startTicks, timeMs;
        CpuPoint(long ticks, long startTicks, long timeMs) {
            this.ticks = ticks; this.startTicks = startTicks; this.timeMs = timeMs;
        }
    }

    static Map<String, Long> parseVmstat(java.util.List<String> lines) {
        Map<String, Long> result = new HashMap<>();
        if (lines == null) return result;
        for (String line : lines) {
            if (line == null) continue;
            if (line.startsWith("pswpin ") || line.startsWith("pswpout ")
                    || line.startsWith("pgmajfault ") || line.startsWith("compact_stall ")
                    || line.startsWith("compact_fail ")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2) {
                    try { result.put(parts[0], Long.parseLong(parts[1])); }
                    catch (NumberFormatException ignored) {}
                }
            }
        }
        return result;
    }

    static Long counterDelta(Map<String, Long> previous, Map<String, Long> current, String key) {
        if (previous == null || current == null) return null;
        Long before = previous.get(key);
        Long after = current.get(key);
        if (before == null || after == null || after < before) return null;
        return after - before;
    }

    // Linux stat's command may contain spaces or parentheses; split only after the last ')'.
    static long[] parseProcStat(String line) {
        int close = line.lastIndexOf(')');
        if (close < 0) throw new IllegalArgumentException("Malformed stat");
        String[] fields = line.substring(close + 1).trim().split("\\s+");
        return new long[]{Long.parseLong(fields[11]) + Long.parseLong(fields[12]),
                Long.parseLong(fields[19])};
    }

    static String batteryStatusLabel(int status) {
        switch (status) {
            case BatteryManager.BATTERY_STATUS_CHARGING: return "charging";
            case BatteryManager.BATTERY_STATUS_DISCHARGING: return "discharging";
            case BatteryManager.BATTERY_STATUS_FULL: return "full";
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING: return "not_charging";
            default: return "unknown";
        }
    }

    static Double cpuPercent(long deltaTicks, long clockTicks, long deltaMs) {
        if (deltaTicks < 0 || clockTicks <= 0 || deltaMs <= 0) return null;
        return deltaTicks * 100_000.0 / clockTicks / deltaMs;
    }

    public static JSONObject readProcessMemory(int pid) {
        JSONObject item = new JSONObject();
        if (pid <= 0) return item;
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

    public static boolean isAppForeground() {
        try {
            ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
            ActivityManager.getMyMemoryState(info);
            return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean isScreenInteractive(Context context) {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    static String networkTransport(Context context) {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "unknown";
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                android.net.Network net = cm.getActiveNetwork();
                if (net == null) return "offline";
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps == null) return "offline";
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) return "ethernet";
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) return "cellular";
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) return "vpn";
                return "other";
            }
            return "unknown";
        } catch (RuntimeException ignored) {
            return "unknown";
        }
    }

    public static JSONObject deviceState(Context context) {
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
        try { thermal = ResourceMonitor.getThermalStatus(context); }
        catch (RuntimeException ignored) {}
        DiagnosticHistory.put(item, "thermalStatus", thermal >= 0 ? thermal : null);
        try {
            Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                int temp = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                int voltageMv = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1);
                int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                DiagnosticHistory.put(item, "batteryPercent", level >= 0 && scale > 0 ? level * 100.0 / scale : null);
                DiagnosticHistory.put(item, "batteryTempC", temp != Integer.MIN_VALUE ? temp / 10.0 : null);
                DiagnosticHistory.put(item, "batteryVoltageMv", voltageMv > 0 ? voltageMv : null);
                DiagnosticHistory.put(item, "batteryStatus", batteryStatusLabel(status));
                DiagnosticHistory.put(item, "plugged", battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0);
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                BatteryManager bm = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
                if (bm != null) {
                    int chargeUah = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
                    if (chargeUah > 0 && chargeUah != Integer.MIN_VALUE) {
                        DiagnosticHistory.put(item, "batteryChargeCounterUah", chargeUah);
                    }
                    long energyNwh = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER);
                    if (energyNwh > 0L && energyNwh != Long.MIN_VALUE) {
                        DiagnosticHistory.put(item, "batteryEnergyCounterNwh", energyNwh);
                    }
                    int currentNowUa = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                    if (currentNowUa != Integer.MIN_VALUE && currentNowUa != 0) {
                        DiagnosticHistory.put(item, "batteryCurrentNowUa", currentNowUa);
                    }
                }
            }
        } catch (RuntimeException ignored) {}
        DiagnosticHistory.put(item, "cpuCount", Runtime.getRuntime().availableProcessors());
        DiagnosticHistory.put(item, "screenInteractive", isScreenInteractive(context));
        DiagnosticHistory.put(item, "appInForeground", isAppForeground());
        DiagnosticHistory.put(item, "networkType", networkTransport(context));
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
        JSONObject mem = readProcessMemory(pid);
        if (mem.has("rssKiB")) DiagnosticHistory.put(item, "rssKiB", mem.optLong("rssKiB"));
        if (mem.has("pssKiB")) DiagnosticHistory.put(item, "pssKiB", mem.optLong("pssKiB"));
        if (mem.has("swapPssKiB")) DiagnosticHistory.put(item, "swapPssKiB", mem.optLong("swapPssKiB"));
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
                    String arg0 = new String(buffer, 0, end, StandardCharsets.UTF_8);
                    if (!binary.equals(arg0) && !arg0.endsWith("/libffmpeg.so")) continue;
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
            previousVmstat = null;
            return;
        }
        JSONObject item = DiagnosticHistory.entry("performance_sample");
        JSONObject device = deviceState(context);
        try {
            java.util.List<String> lines = new java.util.ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new FileReader("/proc/vmstat"))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("pswpin ") || line.startsWith("pswpout ")
                            || line.startsWith("pgmajfault ") || line.startsWith("compact_stall ")
                            || line.startsWith("compact_fail ")) {
                        lines.add(line);
                    }
                }
            }
            Map<String, Long> currentVmstat = parseVmstat(lines);
            if (!currentVmstat.isEmpty()) {
                DiagnosticHistory.put(device, "swapInPagesDelta", counterDelta(previousVmstat, currentVmstat, "pswpin"));
                DiagnosticHistory.put(device, "swapOutPagesDelta", counterDelta(previousVmstat, currentVmstat, "pswpout"));
                DiagnosticHistory.put(device, "majorFaultsDelta", counterDelta(previousVmstat, currentVmstat, "pgmajfault"));
                DiagnosticHistory.put(device, "compactStallDelta", counterDelta(previousVmstat, currentVmstat, "compact_stall"));
                DiagnosticHistory.put(device, "compactFailDelta", counterDelta(previousVmstat, currentVmstat, "compact_fail"));
                previousVmstat = currentVmstat;
            }
        } catch (Exception ignored) {}
        DiagnosticHistory.put(item, "device", device);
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
        JSONObject appProc = process(android.os.Process.myPid(), current);
        JSONObject jfProc = process(controller.getDiagnosticProcessId(), current);
        DiagnosticHistory.put(item, "appProcess", appProc);
        DiagnosticHistory.put(item, "jellyfinProcess", jfProc);
        if (!appProc.isNull("pssKiB") && !jfProc.isNull("pssKiB") && appProc.has("pssKiB") && jfProc.has("pssKiB")) {
            DiagnosticHistory.put(item, "combinedPssKiB", appProc.optLong("pssKiB") + jfProc.optLong("pssKiB"));
        }
        if (!appProc.isNull("swapPssKiB") && !jfProc.isNull("swapPssKiB") && appProc.has("swapPssKiB") && jfProc.has("swapPssKiB")) {
            DiagnosticHistory.put(item, "combinedSwapPssKiB", appProc.optLong("swapPssKiB") + jfProc.optLong("swapPssKiB"));
        }
        DiagnosticHistory.put(item, "transcodeAdvisory", com.fishbowl.app.core.HostResourcePolicy.transcodeAdvisory(
                device.optInt("cpuCount", 1),
                device.optInt("thermalStatus", -1),
                device.optLong("ramTotalBytes", 0L),
                device.optLong("ramAvailableBytes", -1L),
                device.optBoolean("lowMemory", false)));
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
