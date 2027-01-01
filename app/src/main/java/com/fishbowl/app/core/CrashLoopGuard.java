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
    private static final String KEY_ENTRIES = "unexpected_restart_entries_v2";
    private static final String KEY_LAST_EXIT_KEY = "last_counted_exit_key";
    private static final int MAX_HISTORY_ENTRIES = 10;

    // Android ApplicationExitInfo reason constants kept as ints for plain-JVM unit tests.
    public static final int EXIT_REASON_SIGNALED = 2;
    public static final int EXIT_REASON_LOW_MEMORY = 3;
    public static final int EXIT_REASON_CRASH = 4;
    public static final int EXIT_REASON_CRASH_NATIVE = 5;
    public static final int EXIT_REASON_ANR = 6;
    public static final int EXIT_REASON_PACKAGE_STATE_CHANGE = 15;
    public static final int EXIT_REASON_PACKAGE_UPDATED = 16;

    private CrashLoopGuard() {}

    public static final class RestartEntry {
        public final long timestampMs;
        public final String category;
        public final String detail;
        public final int exitReason;
        public final int importance;

        public RestartEntry(long timestampMs, String category, String detail, int exitReason, int importance) {
            this.timestampMs = timestampMs;
            this.category = category != null && !category.isEmpty() ? category : "unknown";
            this.detail = detail != null ? detail : "";
            this.exitReason = exitReason;
            this.importance = importance;
        }
    }

    public static final class Snapshot {
        public final int activeInWindow;
        public final int maxRestarts;
        public final long windowMs;
        public final long oldestActiveMs;
        public final long newestActiveMs;
        public final long windowExpiresInMs;
        public final List<RestartEntry> entries;

        public Snapshot(int activeInWindow, int maxRestarts, long windowMs,
                        long oldestActiveMs, long newestActiveMs, long windowExpiresInMs,
                        List<RestartEntry> entries) {
            this.activeInWindow = activeInWindow;
            this.maxRestarts = maxRestarts;
            this.windowMs = windowMs;
            this.oldestActiveMs = oldestActiveMs;
            this.newestActiveMs = newestActiveMs;
            this.windowExpiresInMs = windowExpiresInMs;
            this.entries = entries != null ? entries : Collections.emptyList();
        }
    }

    public static final class Decision {
        public final boolean allowRestart;
        public final int attemptsInWindow;
        public final long delayMs;
        public final List<Long> updatedTimestamps;
        public final boolean duplicateIgnored;

        public Decision(boolean allowRestart, int attemptsInWindow, long delayMs, List<Long> updatedTimestamps) {
            this(allowRestart, attemptsInWindow, delayMs, updatedTimestamps, false);
        }

        public Decision(boolean allowRestart, int attemptsInWindow, long delayMs,
                        List<Long> updatedTimestamps, boolean duplicateIgnored) {
            this.allowRestart = allowRestart;
            this.attemptsInWindow = attemptsInWindow;
            this.delayMs = delayMs;
            this.updatedTimestamps = updatedTimestamps;
            this.duplicateIgnored = duplicateIgnored;
        }
    }

    /**
     * Ignores only benign package-update recreations so normal APK updates never consume a
     * crash-loop slot. Genuine OS kills, LMKs, crashes, ANRs and unknown sticky recreations
     * remain strictly rate-limited.
     */
    public static boolean shouldIgnoreStickyExitReason(int androidExitReason) {
        return androidExitReason == EXIT_REASON_PACKAGE_UPDATED
                || androidExitReason == EXIT_REASON_PACKAGE_STATE_CHANGE;
    }

    public static String classifyAndroidExitCategory(int androidExitReason, int importance) {
        if (androidExitReason <= 0) return "sticky_unknown";
        if (androidExitReason == EXIT_REASON_LOW_MEMORY) {
            return (importance <= 0 || importance <= 230) ? "os_lmk_kill" : "os_cached_kill";
        }
        if (androidExitReason == EXIT_REASON_CRASH
                || androidExitReason == EXIT_REASON_CRASH_NATIVE
                || androidExitReason == EXIT_REASON_ANR) {
            return "os_app_crash";
        }
        if (androidExitReason == EXIT_REASON_PACKAGE_UPDATED
                || androidExitReason == EXIT_REASON_PACKAGE_STATE_CHANGE) {
            return "package_update";
        }
        return "os_other_kill";
    }

    public static String sanitizeField(String raw) {
        if (raw == null) return "";
        String clean = raw.replace('|', '/').replace('\n', ' ').replace('\r', ' ').replace(";;;", " ").trim();
        return clean.length() > 140 ? clean.substring(0, 140) : clean;
    }

    public static String serializeEntries(List<RestartEntry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int start = Math.max(0, entries.size() - MAX_HISTORY_ENTRIES);
        for (int i = start; i < entries.size(); i++) {
            RestartEntry e = entries.get(i);
            if (e == null) continue;
            if (sb.length() > 0) sb.append(";;;");
            sb.append(e.timestampMs).append('|')
                    .append(sanitizeField(e.category)).append('|')
                    .append(e.exitReason).append('|')
                    .append(e.importance).append('|')
                    .append(sanitizeField(e.detail));
        }
        return sb.toString();
    }

    public static List<RestartEntry> parseEntries(String raw) {
        List<RestartEntry> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        String[] records = raw.split(";;;");
        for (String rec : records) {
            String t = rec.trim();
            if (t.isEmpty()) continue;
            String[] parts = t.split("\\|", 5);
            if (parts.length < 5) continue;
            try {
                long ts = Long.parseLong(parts[0].trim());
                String cat = parts[1].trim();
                int reason = Integer.parseInt(parts[2].trim());
                int imp = Integer.parseInt(parts[3].trim());
                String detail = parts[4].trim();
                out.add(new RestartEntry(ts, cat, detail, reason, imp));
            } catch (NumberFormatException ignored) {}
        }
        return out;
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
        return recordUnexpectedRestart(context, nowMs, baseDelayMs, "jellyfin_crash", "", -1, -1);
    }

    public static Decision recordUnexpectedRestart(Context context, long nowMs, long baseDelayMs,
                                                   String category, String detail,
                                                   int exitReason, int importance) {
        if (context == null) {
            return recordAndEvaluate(Collections.emptyList(), nowMs,
                    DEFAULT_MAX_RESTARTS, DEFAULT_WINDOW_MS, baseDelayMs, DEFAULT_MAX_DELAY_MS);
        }
        SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        List<Long> prev = parseTimestamps(sp.getString(KEY_TIMESTAMPS, ""));
        Decision d = recordAndEvaluate(prev, nowMs,
                DEFAULT_MAX_RESTARTS, DEFAULT_WINDOW_MS, baseDelayMs, DEFAULT_MAX_DELAY_MS);
        List<RestartEntry> entries = parseEntries(sp.getString(KEY_ENTRIES, ""));
        entries.add(new RestartEntry(nowMs, category, detail, exitReason, importance));
        while (entries.size() > MAX_HISTORY_ENTRIES) {
            entries.remove(0);
        }
        sp.edit()
                .putString(KEY_TIMESTAMPS, serializeTimestamps(d.updatedTimestamps))
                .putString(KEY_ENTRIES, serializeEntries(entries))
                .commit();
        return d;
    }

    public static Decision recordStickyRecreation(Context context, long nowMs) {
        return recordStickyRecreation(context, nowMs, "sticky_unknown", "START_STICKY (no exit info)", -1, -1, null);
    }

    public static Decision recordStickyRecreation(Context context, long nowMs,
                                                  String category, String detail,
                                                  int exitReason, int importance,
                                                  String exitDedupKey) {
        if (context == null) {
            return recordAndEvaluate(Collections.emptyList(), nowMs,
                    DEFAULT_MAX_RESTARTS, DEFAULT_WINDOW_MS, DEFAULT_BASE_DELAY_MS, DEFAULT_MAX_DELAY_MS);
        }
        SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        if (exitDedupKey != null && !exitDedupKey.isEmpty()) {
            String prevKey = sp.getString(KEY_LAST_EXIT_KEY, "");
            if (exitDedupKey.equals(prevKey)) {
                List<Long> active = pruneWindow(parseTimestamps(sp.getString(KEY_TIMESTAMPS, "")), nowMs, DEFAULT_WINDOW_MS);
                boolean allow = active.size() < DEFAULT_MAX_RESTARTS;
                long delay = allow ? backoffDelayMs(Math.max(1, active.size()), DEFAULT_BASE_DELAY_MS, DEFAULT_MAX_DELAY_MS) : 0L;
                return new Decision(allow, active.size(), delay, active, true);
            }
        }
        List<Long> prev = parseTimestamps(sp.getString(KEY_TIMESTAMPS, ""));
        Decision d = recordAndEvaluate(prev, nowMs,
                DEFAULT_MAX_RESTARTS, DEFAULT_WINDOW_MS, DEFAULT_BASE_DELAY_MS, DEFAULT_MAX_DELAY_MS);
        List<RestartEntry> entries = parseEntries(sp.getString(KEY_ENTRIES, ""));
        entries.add(new RestartEntry(nowMs, category, detail, exitReason, importance));
        while (entries.size() > MAX_HISTORY_ENTRIES) {
            entries.remove(0);
        }
        SharedPreferences.Editor ed = sp.edit()
                .putString(KEY_TIMESTAMPS, serializeTimestamps(d.updatedTimestamps))
                .putString(KEY_ENTRIES, serializeEntries(entries));
        if (exitDedupKey != null && !exitDedupKey.isEmpty()) {
            ed.putString(KEY_LAST_EXIT_KEY, exitDedupKey);
        }
        ed.commit();
        return d;
    }

    public static Snapshot getSnapshot(Context context, long nowMs) {
        if (context == null) {
            return new Snapshot(0, DEFAULT_MAX_RESTARTS, DEFAULT_WINDOW_MS, 0L, 0L, 0L, Collections.emptyList());
        }
        SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        List<Long> active = pruneWindow(parseTimestamps(sp.getString(KEY_TIMESTAMPS, "")), nowMs, DEFAULT_WINDOW_MS);
        long oldest = active.isEmpty() ? 0L : active.get(0);
        long newest = active.isEmpty() ? 0L : active.get(active.size() - 1);
        long expiresIn = oldest > 0L ? Math.max(0L, (oldest + DEFAULT_WINDOW_MS) - nowMs) : 0L;
        List<RestartEntry> entries = parseEntries(sp.getString(KEY_ENTRIES, ""));
        return new Snapshot(active.size(), DEFAULT_MAX_RESTARTS, DEFAULT_WINDOW_MS, oldest, newest, expiresIn, entries);
    }

    public static void clear(Context context) {
        if (context == null) return;
        context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_TIMESTAMPS)
                .remove(KEY_LAST_EXIT_KEY)
                .commit();
    }
}
