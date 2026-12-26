package com.fishbowl.app.core;

/** Pure decisions shared by the Android host; they never change Jellyfin encoding settings. */
public final class HostResourcePolicy {
    private static final long MIB = 1024L * 1024L;
    private static final long MAX_ARTWORK_PIXELS = 2L * 1024L * 1024L;
    private static final long RECENT_FULL_SCAN_MS = 30L * 60L * 1000L;
    public static final long PRESSURE_RECOVERY_HOLD_MS = 60_000L;

    private HostResourcePolicy() {}

    public enum PressureLevel {
        NORMAL("normal"),
        MODERATE("moderate"),
        CONSTRAINED("constrained"),
        CRITICAL("critical");

        public final String id;
        PressureLevel(String id) { this.id = id; }
    }

    public static final class AdaptiveActionPlan {
        public final DeviceCapabilityModel.MemoryTier memoryTier;
        public final PressureLevel pressureLevel;
        public final int maxConcurrentTranscodes;
        public final int recommendedSwThreads;
        public final boolean preferDirectPlay;
        public final boolean deferMaintenance;
        public final boolean deferMetadataAndArt;
        public final boolean throttleRecommended;
        public final boolean deferExtraction;
        public final String reason;

        public AdaptiveActionPlan(DeviceCapabilityModel.MemoryTier memoryTier,
                                  PressureLevel pressureLevel,
                                  int maxConcurrentTranscodes,
                                  int recommendedSwThreads,
                                  boolean preferDirectPlay,
                                  boolean deferMaintenance,
                                  boolean deferMetadataAndArt,
                                  boolean throttleRecommended,
                                  boolean deferExtraction,
                                  String reason) {
            this.memoryTier = memoryTier;
            this.pressureLevel = pressureLevel;
            this.maxConcurrentTranscodes = maxConcurrentTranscodes;
            this.recommendedSwThreads = recommendedSwThreads;
            this.preferDirectPlay = preferDirectPlay;
            this.deferMaintenance = deferMaintenance;
            this.deferMetadataAndArt = deferMetadataAndArt;
            this.throttleRecommended = throttleRecommended;
            this.deferExtraction = deferExtraction;
            this.reason = reason == null ? "" : reason;
        }
    }

    /**
     * Parses Linux PSI `some avg10=<val>` from `/proc/pressure/memory`.
     * Returns `-1.0` when unavailable (for example, denied by SELinux on Android 16).
     */
    public static double parseMemoryPsiSomeAvg10(String raw) {
        if (raw == null || raw.isEmpty()) return -1.0;
        for (String line : raw.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("some ")) continue;
            for (String token : trimmed.split("\\s+")) {
                if (token.startsWith("avg10=")) {
                    try {
                        double val = Double.parseDouble(token.substring(6));
                        if (!Double.isNaN(val) && !Double.isInfinite(val) && val >= 0.0) {
                            return val;
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return -1.0;
    }

    /**
     * Multi-signal pressure classification correlating RAM, swap, thermal status, and low-RAM flag.
     * Low SwapFree alone is never treated as kill proof when abundant physical RAM remains.
     */
    public static PressureLevel classifyPressure(int thermalStatus, long totalRam, long availableRam,
                                                 boolean lowMemory, long swapTotalKiB, long swapFreeKiB,
                                                 boolean lowRamDevice) {
        return classifyPressure(thermalStatus, totalRam, availableRam, lowMemory,
                swapTotalKiB, swapFreeKiB, lowRamDevice, -1.0);
    }

    /**
     * Multi-signal pressure classification adding optional Linux memory PSI (`some avg10`).
     * Unknown PSI (`< 0.0`) is safely ignored so hosts that hide `/proc/pressure/memory` keep working.
     */
    public static PressureLevel classifyPressure(int thermalStatus, long totalRam, long availableRam,
                                                 boolean lowMemory, long swapTotalKiB, long swapFreeKiB,
                                                 boolean lowRamDevice, double psiSomeAvg10) {
        boolean ramKnown = totalRam > 0L && availableRam >= 0L;
        boolean swapKnown = swapTotalKiB > 0L && swapFreeKiB >= 0L;
        long swapFreeMiB = swapKnown ? (swapFreeKiB / 1024L) : -1L;
        boolean psiKnown = psiSomeAvg10 >= 0.0 && !Double.isNaN(psiSomeAvg10) && !Double.isInfinite(psiSomeAvg10);

        if (lowMemory
                || (ramKnown && availableRam < 256L * MIB)
                || thermalStatus >= 4
                || (swapKnown && ramKnown && swapFreeMiB < 64L && availableRam < 450L * MIB)
                || (psiKnown && psiSomeAvg10 >= 50.0 && ramKnown && availableRam < 600L * MIB)) {
            return PressureLevel.CRITICAL;
        }
        if (thermalStatus >= 3
                || (ramKnown && availableRam < 384L * MIB)
                || (lowRamDevice && ramKnown && availableRam < 512L * MIB)
                || (swapKnown && ramKnown && swapFreeMiB < 128L && availableRam < 600L * MIB)
                || (psiKnown && psiSomeAvg10 >= 25.0)) {
            return PressureLevel.CONSTRAINED;
        }
        if (thermalStatus == 2
                || (ramKnown && availableRam < 768L * MIB)
                || (swapKnown && ramKnown && swapFreeMiB < 256L && availableRam < 900L * MIB)
                || (psiKnown && psiSomeAvg10 >= 10.0 && ramKnown && availableRam < 900L * MIB)) {
            return PressureLevel.MODERATE;
        }
        return PressureLevel.NORMAL;
    }

    /**
     * Hysteresis guard: escalates immediately for safety, steps down only after holding
     * at lower pressure for recoveryHoldMs to eliminate policy oscillation.
     */
    public static PressureLevel applyHysteresis(PressureLevel previous, PressureLevel raw,
                                                long lastHigherPressureElapsedMs,
                                                long nowElapsedMs, long recoveryHoldMs) {
        PressureLevel prev = previous == null ? PressureLevel.NORMAL : previous;
        PressureLevel curr = raw == null ? PressureLevel.NORMAL : raw;
        if (curr.ordinal() >= prev.ordinal()) return curr;
        long hold = Math.max(0L, recoveryHoldMs);
        if (lastHigherPressureElapsedMs <= 0L || nowElapsedMs - lastHigherPressureElapsedMs >= hold) {
            return curr;
        }
        return prev;
    }

    public static int recommendedMaxConcurrentTranscodes(DeviceCapabilityModel.MemoryTier tier,
                                                         PressureLevel pressure,
                                                         boolean hwAvailable) {
        PressureLevel p = pressure == null ? PressureLevel.NORMAL : pressure;
        if (p == PressureLevel.CRITICAL) return 0;
        if (p == PressureLevel.CONSTRAINED) return hwAvailable ? 1 : 0;
        if (p == PressureLevel.MODERATE) return 1;
        switch (tier == null ? DeviceCapabilityModel.MemoryTier.UNKNOWN : tier) {
            case TIER_2GB:
                return 1;
            case TIER_3_4GB:
                return hwAvailable ? 2 : 1;
            case TIER_6GB:
            case TIER_8GB_PLUS:
            case UNKNOWN:
            default:
                return 2;
        }
    }

    public static AdaptiveActionPlan buildActionPlan(int cpuCores, int thermalStatus,
                                                     long totalRam, long availableRam,
                                                     boolean lowMemory, long swapTotalKiB,
                                                     long swapFreeKiB, boolean lowRamDevice,
                                                     boolean hwAvailable) {
        DeviceCapabilityModel.MemoryTier tier = DeviceCapabilityModel.classifyMemoryTier(totalRam);
        PressureLevel level = classifyPressure(
                thermalStatus, totalRam, availableRam, lowMemory, swapTotalKiB, swapFreeKiB, lowRamDevice);
        int maxTc = recommendedMaxConcurrentTranscodes(tier, level, hwAvailable);
        int threads = recommendedSoftwareThreads(cpuCores, thermalStatus, totalRam, availableRam, lowMemory);
        String reason = pressureReason(thermalStatus, totalRam, availableRam, lowMemory,
                swapTotalKiB, swapFreeKiB, lowRamDevice);
        if (reason == null) reason = "normal_headroom";
        boolean moderateOrHigher = level.ordinal() >= PressureLevel.MODERATE.ordinal();
        boolean constrainedOrHigher = level.ordinal() >= PressureLevel.CONSTRAINED.ordinal();
        return new AdaptiveActionPlan(
                tier, level, maxTc, threads,
                moderateOrHigher,
                moderateOrHigher,
                constrainedOrHigher,
                constrainedOrHigher,
                constrainedOrHigher,
                reason);
    }

    /** Unknown RAM (total <= 0) and unknown thermal status (-1) are not reported as pressure. */
    public static String pressureReason(int thermalStatus, long totalRam, long availableRam, boolean lowMemory) {
        if (lowMemory || (totalRam > 0L && availableRam >= 0L && availableRam < 256 * MIB))
            return "low_memory";
        if (thermalStatus >= 2) return "thermal_moderate_or_higher";
        return null;
    }

    public static String pressureReason(int thermalStatus, long totalRam, long availableRam,
                                        boolean lowMemory, long swapTotalKiB, long swapFreeKiB,
                                        boolean lowRamDevice) {
        String base = pressureReason(thermalStatus, totalRam, availableRam, lowMemory);
        if (base != null) return base;
        boolean ramKnown = totalRam > 0L && availableRam >= 0L;
        boolean swapKnown = swapTotalKiB > 0L && swapFreeKiB >= 0L;
        if (swapKnown && ramKnown && (swapFreeKiB / 1024L) < 128L && availableRam < 600L * MIB) {
            return "correlated_ram_swap_pressure";
        }
        if (lowRamDevice && ramKnown && availableRam < 512L * MIB) {
            return "low_ram_device_pressure";
        }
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

    /**
     * Advisory software encoding thread cap under current memory/thermal headroom.
     * Never modifies active FFmpeg jobs or restarts Jellyfin.
     */
    public static int recommendedSoftwareThreads(int cpuCores, int thermalStatus,
                                                 long totalRam, long availableRam, boolean lowMemory) {
        int cores = Math.max(1, cpuCores);
        if (lowMemory || thermalStatus >= 3
                || (totalRam > 0L && availableRam >= 0L && availableRam < 384L * MIB)) {
            return Math.min(2, cores);
        }
        if (thermalStatus == 2
                || (totalRam > 0L && totalRam <= 4L * 1024L * MIB)
                || (totalRam > 0L && availableRam >= 0L && availableRam < 768L * MIB)) {
            return Math.max(Math.min(2, cores), Math.min(4, cores / 2));
        }
        return Math.min(4, cores);
    }

    /** Human-readable guidance for idle configuration; leaves encoding.xml untouched. */
    public static String transcodeAdvisory(int cpuCores, int thermalStatus,
                                           long totalRam, long availableRam, boolean lowMemory) {
        int threads = recommendedSoftwareThreads(cpuCores, thermalStatus, totalRam, availableRam, lowMemory);
        if (lowMemory || thermalStatus >= 3
                || (totalRam > 0L && availableRam >= 0L && availableRam < 384L * MIB)) {
            return "Constrained: prefer Direct Play, max 1 SW transcode, " + threads + " threads, throttling ON";
        }
        if (thermalStatus == 2
                || (totalRam > 0L && availableRam >= 0L && availableRam < 768L * MIB)) {
            return "Moderate pressure: prefer Direct Play, up to " + threads + " SW threads";
        }
        return "Normal headroom: up to " + threads + " SW threads";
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
