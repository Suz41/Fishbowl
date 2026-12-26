package com.fishbowl.app.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Persistent sliding-window crash-loop guard shared by JellyfinController and
 * JellyfinServerService (including START_STICKY recreation after Android LMK kills).
 *
 * Uses sustained healthy uptime (not instant HTTP readiness) to clear the window,
 * preventing rapid "start -> ready -> crash -> infinite restart" thrashing loops.
 */
public final class CrashLoopGuard {
    public static final int DEFAULT_MAX_RESTARTS = 3;
    public static final long DEFAULT_WINDOW_MS = 10L * 60_000L;
    public static final long DEFAULT_SUSTAINED_UPTIME_RESET_MS = 2L * 60_000L;
    public static final long DEFAULT_BASE_DELAY_MS = 3_000L;
    public static final long DEFAULT_MAX_DELAY_MS = 30_000L;

    private static final String PREF_NAME = "fishbowl_service";
    private static final String KEY_TIMESTAMPS = "unexpected_restart_timestamps_csv";

    private CrashLoopGuard() {}

    public static final class Decision {
        public final boolean allowRestart;
        public final int attemptsInWindow;
        public final long delayMs;
        public final List<Long> updatedTimestamps;

        public Decision(boolean allowRestart, int attemptsInWindow, long delayMs, List<Long> updatedTimestamps) {
            this.allowRestart = allowRestart;
            this.attemptsInWindow = attemptsInWindow;
            this.delayMs = delayMs;
            this.updatedTimestamps = updatedTimestamps;
        }
    }

    public static List<Long> pruneWindow(List<Long> timestamps, long nowMs, long windowMs) {
        if (timestamps == null || timestamps.isEmpty()) return new ArrayList<>();
        long cutoff = nowMs - Math.max(1L, windowMs);
        List<Long> kept = new ArrayList<>();
        for (Long ts : timestamps) {
            if (ts != null && ts >= cutoff && ts <= nowMs + 60_000L) {
                kept.add(ts);
            }
        }
        Collections.sort(kept);
        return kept;
    }

    public static long backoffDelayMs(int attempt, long baseDelayMs, long maxDelayMs) {
        int safeAttempt = Math.max(1, attempt);
        long base = Math.max(0L, baseDelayMs);
        long cap = Math.max(base, maxDelayMs);
        int shift = Math.min(safeAttempt - 1, 10);
        long raw = base * (1L << shift);
        return Math.min(raw < 0L ? cap : raw, cap);
    }

    public static boolean shouldResetOnSustainedUptime(long healthyDurationMs, long resetThresholdMs) {
        return healthyDurationMs >= Math.max(0L, resetThresholdMs);
    }

    public static Decision recordAndEvaluate(List<Long> existingTimestamps, long nowMs,
                                             int maxRestarts, long windowMs,
                                             long baseDelayMs, long maxDelayMs) {
        List<Long> active = pruneWindow(existingTimestamps, nowMs, windowMs);
        int nextAttempt = active.size() + 1;
        if (nextAttempt > Math.max(1, maxRestarts)) {
            return new Decision(false, active.size(), 0L, active);
        }
        active.add(nowMs);
        long delay = backoffDelayMs(nextAttempt, baseDelayMs, maxDelayMs);
        return new Decision(true, nextAttempt, delay, active);
    }

    public static String serializeTimestamps(List<Long> timestamps) {
        if (timestamps == null || timestamps.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < timestamps.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(timestamps.get(i));
        }
        return sb.toString();
    }

    public static List<Long> parseTimestamps(String csv) {
        List<Long> out = new ArrayList<>();
        if (csv == null || csv.trim().isEmpty()) return out;
        String[] parts = csv.split(",");
        for (String p : parts) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            try {
                out.add(Long.parseLong(t));
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    public static Decision recordUnexpectedRestart(Context context, long nowMs, long baseDelayMs) {
        if (context == null) {
            return recordAndEvaluate(Collections.emptyList(), nowMs,
                    DEFAULT_MAX_RESTARTS, DEFAULT_WINDOW_MS, baseDelayMs, DEFAULT_MAX_DELAY_MS);
        }
        SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        List<Long> prev = parseTimestamps(sp.getString(KEY_TIMESTAMPS, ""));
        Decision d = recordAndEvaluate(prev, nowMs,
                DEFAULT_MAX_RESTARTS, DEFAULT_WINDOW_MS, baseDelayMs, DEFAULT_MAX_DELAY_MS);
        sp.edit().putString(KEY_TIMESTAMPS, serializeTimestamps(d.updatedTimestamps)).commit();
        return d;
    }

    public static Decision recordStickyRecreation(Context context, long nowMs) {
        return recordUnexpectedRestart(context, nowMs, DEFAULT_BASE_DELAY_MS);
    }

    public static void clear(Context context) {
        if (context == null) return;
        context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_TIMESTAMPS)
                .commit();
    }
}
