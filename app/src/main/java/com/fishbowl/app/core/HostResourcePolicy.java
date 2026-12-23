package com.fishbowl.app.core;

/** Pure decisions shared by the Android host; they never change Jellyfin encoding settings. */
public final class HostResourcePolicy {
    private static final long MIB = 1024L * 1024L;
    private static final long MAX_ARTWORK_PIXELS = 2L * 1024L * 1024L;
    private static final long RECENT_FULL_SCAN_MS = 30L * 60L * 1000L;

    private HostResourcePolicy() {}

    /** Unknown RAM (total <= 0) and unknown thermal status (-1) are not reported as pressure. */
    public static String pressureReason(int thermalStatus, long totalRam, long availableRam, boolean lowMemory) {
        if (lowMemory || (totalRam > 0L && availableRam >= 0L && availableRam < 256 * MIB))
            return "low_memory";
        if (thermalStatus >= 2) return "thermal_moderate_or_higher";
        return null;
    }

    /** Never replace server-start, storage-return, configuration-change or manual full scans. */
    public static boolean useQuickAppOpenScan(String reason, boolean hasPendingOps, long lastFullScan, long now) {
        return "app_open".equals(reason) && !hasPendingOps && lastFullScan >= 0L
                && now >= lastFullScan && now - lastFullScan < RECENT_FULL_SCAN_MS;
    }

    /** Preserve stronger deferred work if a routine app-open arrives while a scan is queued. */
    public static String mergeScanReason(String existing, String incoming) {
        if (existing == null) return incoming;
        if (incoming == null) return existing;
        if ("drive_returned".equals(existing) || "drive_returned".equals(incoming)) return "drive_returned";
        if ("drive_recheck".equals(existing) || "drive_recheck".equals(incoming)) return "drive_recheck";
        if ("server_start".equals(existing) || "server_start".equals(incoming)) return "server_start";
        return incoming;
    }

    /** Retain ordinary thumbnail detail, with a hard decoded-pixel and longest-edge safety budget. */
    public static int artworkSampleSize(int width, int height, int requestedWidth, int requestedHeight) {
        if (width <= 0 || height <= 0) return 1;
        int w = Math.max(64, Math.min(2048, requestedWidth));
        int h = Math.max(64, Math.min(2048, requestedHeight));
        long maxEdge = Math.min(4096L, Math.max(w, h) * 2L);
        int sample = 1;
        while (width / 2 / sample >= w && height / 2 / sample >= h) sample *= 2;
        while (true) {
            long sw = ((long) width + sample - 1L) / sample;
            long sh = ((long) height + sample - 1L) / sample;
            if (sw * sh <= MAX_ARTWORK_PIXELS && Math.max(sw, sh) <= maxEdge) return sample;
            sample *= 2;
        }
    }
}
