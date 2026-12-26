package com.fishbowl.app.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Monotonic startup stage profiler and pure statistical aggregator (min, mean, median, P95, max).
 * Never runs blocking I/O or waits; safe to update across launch, health, and deferred threads.
 */
public final class StartupProfiler {
    private static final long WARM_WINDOW_MS = 5L * 60L * 1000L;

    private volatile boolean hasCompletedStartInProcess = false;
    private volatile long lastStopNano = 0L;

    public static final class Trace {
        public final int generation;
        public final boolean foregroundLaunch;
        public final boolean warmStart;
        public final long startPressedNano;
        public volatile long serviceReadyNano;
        public volatile long runtimeValidatedNano;
        public volatile long envPreparedNano;
        public volatile long dbCheckedNano;
        public volatile long processLaunchedNano;
        public volatile long portListeningNano;
        public volatile long firstHttpResponseNano;
        public volatile long genuineReadyNano;
        public volatile long coreCompleteNano;
        public volatile long bgTasksStartedNano;
        public volatile long bgTasksCompletedNano;
        public volatile boolean fastPath;
        public volatile String failureReason;

        public Trace(int generation, boolean foregroundLaunch, boolean warmStart, long startPressedNano) {
            this.generation = generation;
            this.foregroundLaunch = foregroundLaunch;
            this.warmStart = warmStart;
            this.startPressedNano = startPressedNano;
        }

        public long deltaMs(long fromNano, long toNano) {
            if (fromNano <= 0L || toNano <= 0L || toNano < fromNano) return -1L;
            return (toNano - fromNano) / 1_000_000L;
        }

        public long serviceReadyMs() { return deltaMs(startPressedNano, serviceReadyNano); }
        public long runtimeValidationMs() { return deltaMs(startPressedNano, runtimeValidatedNano); }
        public long prelaunchMs() { return deltaMs(startPressedNano, processLaunchedNano); }
        public long portFromLaunchMs() { return deltaMs(processLaunchedNano, portListeningNano); }
        public long firstHttpFromLaunchMs() { return deltaMs(processLaunchedNano, firstHttpResponseNano); }
        public long genuineReadyFromLaunchMs() { return deltaMs(processLaunchedNano, genuineReadyNano); }
        public long totalReadyMs() { return deltaMs(startPressedNano, genuineReadyNano); }
        public long coreFromLaunchMs() { return deltaMs(processLaunchedNano, coreCompleteNano); }
        public long bgStartedFromReadyMs() { return deltaMs(genuineReadyNano, bgTasksStartedNano); }
        public long bgDurationMs() { return deltaMs(bgTasksStartedNano, bgTasksCompletedNano); }
        public String startupKind() { return warmStart ? "warm" : "cold"; }
    }

    public static final class Stats {
        public final int count;
        public final double min;
        public final double mean;
        public final double median;
        public final double p95;
        public final double max;

        public Stats(int count, double min, double mean, double median, double p95, double max) {
            this.count = count;
            this.min = min;
            this.mean = mean;
            this.median = median;
            this.p95 = p95;
            this.max = max;
        }

        public String formatLine(String label) {
            return String.format(Locale.US,
                    "%s (n=%d): min %.2fs · mean %.2fs · med %.2fs · p95 %.2fs · max %.2fs",
                    label, count, min, mean, median, p95, max);
        }
    }

    public Trace begin(int generation, boolean foregroundLaunch, long nowNano) {
        boolean warm = isWarmStart(hasCompletedStartInProcess, lastStopNano, nowNano, WARM_WINDOW_MS * 1_000_000L);
        return new Trace(generation, foregroundLaunch, warm, nowNano);
    }

    public void markReady(long nowNano) {
        hasCompletedStartInProcess = true;
    }

    public void markStopped(long nowNano) {
        lastStopNano = nowNano;
    }

    public static boolean isWarmStart(boolean priorReadyInProcess, long lastStopNano, long nowNano, long warmWindowNano) {
        if (!priorReadyInProcess) return false;
        if (lastStopNano <= 0L) return true;
        return (nowNano - lastStopNano) <= warmWindowNano;
    }

    /**
     * Adaptive readiness poll delay: responsive right around typical port/HTTP transitions
     * without busy-spinning on slow cold boots.
     */
    public static long nextPollDelayMs(boolean portListening, long sinceLaunchMs, long sincePortMs) {
        if (portListening) {
            if (sincePortMs < 1_500L) return 80L;
            if (sincePortMs < 8_000L) return 120L;
            if (sincePortMs < 20_000L) return 220L;
            return 450L;
        }
        if (sinceLaunchMs < 3_000L) return 100L;
        if (sinceLaunchMs < 10_000L) return 180L;
        if (sinceLaunchMs < 20_000L) return 300L;
        return 500L;
    }

    public static boolean isHealthyBody(String body) {
        return body != null && "healthy".equalsIgnoreCase(body.trim());
    }

    public static boolean isValidPublicInfoJson(String contentType, String body) {
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("application/json")) {
            return false;
        }
        if (body == null) return false;
        String trimmed = body.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return lower.contains("\"id\"") && lower.contains("\"version\"")
                && (lower.contains("jellyfin") || lower.contains("\"servername\""));
    }

    public static boolean isValidUsersPublicJson(String contentType, String body) {
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("application/json")) {
            return false;
        }
        if (body == null) return false;
        String trimmed = body.trim();
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return false;
        String inner = trimmed.substring(1, trimmed.length() - 1).trim();
        return inner.isEmpty() || inner.startsWith("{");
    }

    public static boolean isValidWebIndexHtml(String contentType, String body) {
        if (contentType != null) {
            String ct = contentType.toLowerCase(Locale.ROOT);
            if (!ct.isEmpty() && !ct.contains("text/html") && !ct.contains("application/xhtml")) {
                return false;
            }
        }
        if (body == null || body.isEmpty()) return false;
        String lower = body.toLowerCase(Locale.ROOT);
        return lower.contains("jellyfin") || lower.contains("<html") || lower.contains("<!doctype html");
    }

    public static Stats computeStats(List<Double> values) {
        if (values == null || values.isEmpty()) return null;
        List<Double> sorted = new ArrayList<>();
        double sum = 0.0;
        for (Double v : values) {
            if (v == null || Double.isNaN(v) || Double.isInfinite(v) || v < 0.0) continue;
            sorted.add(v);
            sum += v;
        }
        if (sorted.isEmpty()) return null;
        Collections.sort(sorted);
        int n = sorted.size();
        double min = sorted.get(0);
        double max = sorted.get(n - 1);
        double mean = sum / n;
        double median = (n % 2 == 1)
                ? sorted.get(n / 2)
                : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0;
        int p95Idx = Math.min(n - 1, Math.max(0, (int) Math.ceil(n * 0.95) - 1));
        double p95 = sorted.get(p95Idx);
        return new Stats(n, min, mean, median, p95, max);
    }
}
