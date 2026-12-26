package com.fishbowl.app.core;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Thread-safe, resource-aware concurrent transcode admission planner with TTL-bounded
 * reservation tokens to prevent simultaneous admission races and memory exhaustion.
 *
 * Workload costs reflect measured ARM64 server behavior (e.g., 1080p HDR/DV software
 * tone mapping carries substantially higher RAM and CPU pressure than H.264 HW transcoding).
 */
public final class TranscodeAdmissionController {
    private static final long MIB = 1024L * 1024L;
    public static final long DEFAULT_RESERVATION_TTL_MS = 15L * 60_000L;

    public enum Action {
        ALLOW("allow"),
        ALLOW_DEGRADED("allow_degraded"),
        PREFER_DIRECT_PLAY("prefer_direct_play"),
        DEFER("defer");

        public final String id;
        Action(String id) { this.id = id; }
    }

    public static final class StreamRequest {
        public final String sessionId;
        public final int width;
        public final int height;
        public final double fps;
        public final int bitDepth;
        public final boolean hdrTonemap;
        public final boolean subtitleBurnIn;
        public final boolean hardwareAccelerated;

        public StreamRequest(String sessionId, int width, int height, double fps,
                             int bitDepth, boolean hdrTonemap, boolean subtitleBurnIn,
                             boolean hardwareAccelerated) {
            this.sessionId = sessionId == null ? "" : sessionId;
            this.width = Math.max(0, width);
            this.height = Math.max(0, height);
            this.fps = Math.max(0.0, fps);
            this.bitDepth = bitDepth <= 0 ? 8 : bitDepth;
            this.hdrTonemap = hdrTonemap;
            this.subtitleBurnIn = subtitleBurnIn;
            this.hardwareAccelerated = hardwareAccelerated;
        }
    }

    public static final class HostState {
        public final long totalRamBytes;
        public final long availRamBytes;
        public final long swapTotalKiB;
        public final long swapFreeKiB;
        public final boolean lowMemory;
        public final boolean lowRamDevice;
        public final int thermalStatus;
        public final double psiSomeAvg10;
        public final int maxHardwareInstances;

        public HostState(long totalRamBytes, long availRamBytes, long swapTotalKiB, long swapFreeKiB,
                         boolean lowMemory, boolean lowRamDevice, int thermalStatus,
                         double psiSomeAvg10, int maxHardwareInstances) {
            this.totalRamBytes = totalRamBytes;
            this.availRamBytes = availRamBytes;
            this.swapTotalKiB = swapTotalKiB;
            this.swapFreeKiB = swapFreeKiB;
            this.lowMemory = lowMemory;
            this.lowRamDevice = lowRamDevice;
            this.thermalStatus = thermalStatus;
            this.psiSomeAvg10 = psiSomeAvg10;
            this.maxHardwareInstances = maxHardwareInstances <= 0 ? 2 : maxHardwareInstances;
        }
    }

    public static final class AdmissionDecision {
        public final Action action;
        public final HostResourcePolicy.PressureLevel pressure;
        public final int estimatedCostScore;
        public final int activeReservations;
        public final boolean reserved;
        public final String reason;

        public AdmissionDecision(Action action, HostResourcePolicy.PressureLevel pressure,
                                 int estimatedCostScore, int activeReservations,
                                 boolean reserved, String reason) {
            this.action = action;
            this.pressure = pressure;
            this.estimatedCostScore = estimatedCostScore;
            this.activeReservations = activeReservations;
            this.reserved = reserved;
            this.reason = reason == null ? "" : reason;
        }
    }

    private static final class Reservation {
        final boolean hardware;
        final int costScore;
        final long expiresAtMs;

        Reservation(boolean hardware, int costScore, long expiresAtMs) {
            this.hardware = hardware;
            this.costScore = costScore;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final long reservationTtlMs;
    private final Map<String, Reservation> reservations = new LinkedHashMap<>();

    public TranscodeAdmissionController() {
        this(DEFAULT_RESERVATION_TTL_MS);
    }

    public TranscodeAdmissionController(long reservationTtlMs) {
        this.reservationTtlMs = Math.max(1_000L, reservationTtlMs);
    }

    /** Computes relative memory/CPU cost score (1=720p, 2=1080p, 4=4K, +HDR/10-bit/burn-in/HFR). */
    public static int estimateCostScore(StreamRequest req) {
        if (req == null) return 2;
        int score;
        if (req.width >= 3200 || req.height >= 1800) {
            score = 4;
        } else if (req.width >= 1600 || req.height >= 900) {
            score = 2;
        } else {
            score = 1;
        }
        if (req.fps > 31.0) score += 1;
        if (req.bitDepth >= 10) score += 1;
        if (req.hdrTonemap) score += 2;
        if (req.subtitleBurnIn) score += 1;
        if (!req.hardwareAccelerated) score += 1;
        return score;
    }

    /**
     * Atomically evaluates host pressure, codec capacity, active reservations, and workload cost.
     * Reserves a slot only when returning ALLOW or ALLOW_DEGRADED.
     */
    public synchronized AdmissionDecision requestAdmission(StreamRequest req, HostState host, long nowMs) {
        pruneExpiredLocked(nowMs);
        int cost = estimateCostScore(req);
        HostResourcePolicy.PressureLevel pressure = HostResourcePolicy.classifyPressure(
                host.thermalStatus, host.totalRamBytes, host.availRamBytes, host.lowMemory,
                host.swapTotalKiB, host.swapFreeKiB, host.lowRamDevice, host.psiSomeAvg10);
        DeviceCapabilityModel.MemoryTier tier = DeviceCapabilityModel.classifyMemoryTier(host.totalRamBytes);
        int maxAllowed = HostResourcePolicy.recommendedMaxConcurrentTranscodes(
                tier, pressure, req.hardwareAccelerated);

        int activeCount = reservations.size();
        int activeHw = 0;
        for (Reservation r : reservations.values()) {
            if (r.hardware) activeHw++;
        }

        if (pressure == HostResourcePolicy.PressureLevel.CRITICAL) {
            return new AdmissionDecision(Action.PREFER_DIRECT_PLAY, pressure, cost, activeCount, false,
                    "critical_memory_or_thermal_pressure");
        }

        // Observed SM6450 ceiling: HDR/DV software tone mapping demands extra RAM headroom.
        if (req.hdrTonemap && host.totalRamBytes > 0L && host.availRamBytes >= 0L
                && host.availRamBytes < 900L * MIB && activeCount >= 1) {
            return new AdmissionDecision(Action.DEFER, pressure, cost, activeCount, false,
                    "hdr_tonemap_insufficient_concurrent_ram");
        }
        if (req.hdrTonemap && host.totalRamBytes > 0L && host.availRamBytes >= 0L
                && host.availRamBytes < 600L * MIB) {
            return new AdmissionDecision(Action.PREFER_DIRECT_PLAY, pressure, cost, activeCount, false,
                    "hdr_tonemap_low_ram_headroom");
        }

        // Prevent dual high-cost transcodes from triggering OOM kills on <=4 GiB devices.
        if (tier == DeviceCapabilityModel.MemoryTier.TIER_2GB
                || tier == DeviceCapabilityModel.MemoryTier.TIER_3_4GB) {
            if (activeCount >= 1 && (cost >= 3 || (host.availRamBytes >= 0L && host.availRamBytes < 850L * MIB))) {
                return new AdmissionDecision(Action.PREFER_DIRECT_PLAY, pressure, cost, activeCount, false,
                        "constrained_tier_concurrent_cap");
            }
        }

        if (req.hardwareAccelerated && activeHw >= host.maxHardwareInstances) {
            return new AdmissionDecision(Action.ALLOW_DEGRADED, pressure, cost, activeCount,
                    reserveIfNamed(req.sessionId, false, cost, nowMs),
                    "hw_instance_limit_sw_degrade");
        }

        if (activeCount >= Math.max(1, maxAllowed) && maxAllowed <= 0) {
            return new AdmissionDecision(Action.DEFER, pressure, cost, activeCount, false,
                    "pressure_blocks_new_transcode");
        }
        if (activeCount >= Math.max(1, maxAllowed)) {
            return new AdmissionDecision(Action.ALLOW_DEGRADED, pressure, cost, activeCount,
                    false, "concurrent_limit_reached");
        }

        boolean degrade = (pressure == HostResourcePolicy.PressureLevel.CONSTRAINED)
                || (pressure == HostResourcePolicy.PressureLevel.MODERATE && cost >= 4);
        boolean didReserve = reserveIfNamed(req.sessionId, req.hardwareAccelerated, cost, nowMs);
        return new AdmissionDecision(
                degrade ? Action.ALLOW_DEGRADED : Action.ALLOW,
                pressure,
                cost,
                reservations.size(),
                didReserve,
                degrade ? "admitted_with_degraded_profile" : "admitted");
    }

    public synchronized void release(String sessionId) {
        if (sessionId != null && !sessionId.isEmpty()) {
            reservations.remove(sessionId);
        }
    }

    public synchronized int activeCount(long nowMs) {
        pruneExpiredLocked(nowMs);
        return reservations.size();
    }

    public synchronized void clear() {
        reservations.clear();
    }

    private boolean reserveIfNamed(String sessionId, boolean hw, int cost, long nowMs) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        reservations.put(sessionId, new Reservation(hw, cost, nowMs + reservationTtlMs));
        return true;
    }

    private void pruneExpiredLocked(long nowMs) {
        Iterator<Map.Entry<String, Reservation>> it = reservations.entrySet().iterator();
        while (it.hasNext()) {
            if (nowMs >= it.next().getValue().expiresAtMs) {
                it.remove();
            }
        }
    }
}
