package com.fishbowl.app.core;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure hybrid HW/SW fallback planner and bounded codec-failure cache.
 *
 * Prefers disabling only the failing stage (HEVC encode -> H.264 HW encode -> HW decode + SW encode
 * -> full SW) using Jellyfin's live encoding configuration API without restarting the server.
 * Cooldowns ensure transient resource exhaustion never permanently poisons working hardware.
 */
public final class HybridTranscodePolicy {
    public static final int MAX_RETRIES_PER_SESSION = 2;
    public static final long DEFAULT_FAILURE_COOLDOWN_MS = 15L * 60_000L;
    public static final int MAX_CACHE_ENTRIES = 48;

    private HybridTranscodePolicy() {}

    public enum FailurePhase {
        INIT_FAILURE("init_failure"),
        MIDSTREAM_FAILURE("midstream_failure"),
        HLS_NO_SEGMENTS_STALL("hls_no_segments_stall"),
        RESOURCE_EXHAUSTION("resource_exhaustion"),
        UNSUPPORTED_FORMAT("unsupported_format"),
        FILTER_INIT_FAILURE("filter_init_failure"),
        TONEMAP_FAILURE("tonemap_failure"),
        CORRUPT_MEDIA("corrupt_media"),
        UNKNOWN("unknown");

        public final String id;
        FailurePhase(String id) { this.id = id; }
    }

    public enum FallbackStageAction {
        DISABLE_HEVC_ENCODE_ONLY("disable_hevc_encode_only"),
        HW_DECODE_SW_ENCODE("hw_decode_sw_encode"),
        SW_DECODE_HW_ENCODE("sw_decode_hw_encode"),
        FULL_SW_FALLBACK("full_sw_fallback"),
        COOLDOWN_TEMP_SW("cooldown_temp_sw"),
        NO_FALLBACK_CORRUPT_MEDIA("no_fallback_corrupt_media");

        public final String id;
        FallbackStageAction(String id) { this.id = id; }
    }

    public static final class FallbackPlan {
        public final FallbackStageAction action;
        public final String targetHwAccelType;
        public final boolean enableHardwareEncoding;
        public final boolean allowHevcEncoding;
        public final boolean allowAv1Encoding;
        public final boolean clearVerifiedAllowlist;
        public final boolean disableHardwareDecodingOnly;
        public final FailurePhase phase;
        public final String reason;

        public FallbackPlan(FallbackStageAction action, String targetHwAccelType,
                            boolean enableHardwareEncoding, boolean allowHevcEncoding,
                            boolean allowAv1Encoding, boolean clearVerifiedAllowlist,
                            FailurePhase phase, String reason) {
            this(action, targetHwAccelType, enableHardwareEncoding, allowHevcEncoding,
                    allowAv1Encoding, clearVerifiedAllowlist, false, phase, reason);
        }

        public FallbackPlan(FallbackStageAction action, String targetHwAccelType,
                            boolean enableHardwareEncoding, boolean allowHevcEncoding,
                            boolean allowAv1Encoding, boolean clearVerifiedAllowlist,
                            boolean disableHardwareDecodingOnly,
                            FailurePhase phase, String reason) {
            this.action = action;
            this.targetHwAccelType = targetHwAccelType;
            this.enableHardwareEncoding = enableHardwareEncoding;
            this.allowHevcEncoding = allowHevcEncoding;
            this.allowAv1Encoding = allowAv1Encoding;
            this.clearVerifiedAllowlist = clearVerifiedAllowlist;
            this.disableHardwareDecodingOnly = disableHardwareDecodingOnly;
            this.phase = phase == null ? FailurePhase.UNKNOWN : phase;
            this.reason = reason == null ? "" : reason;
        }
    }

    /** Distinguishes initialization failure, midstream failure, HLS stall, and resource exhaustion. */
    public static FailurePhase classifyFailurePhase(String logTail, Double frames, String failureCategory) {
        String cat = safeLower(failureCategory);
        String tail = safeLower(logTail);

        if ("mediacodec_hls_no_segments".equals(cat)) {
            return FailurePhase.HLS_NO_SEGMENTS_STALL;
        }
        if (tail.contains("moov atom not found")
                || tail.contains("invalid data found when processing input")
                || tail.contains("header missing")
                || tail.contains("corrupt")) {
            return FailurePhase.CORRUPT_MEDIA;
        }
        if ((tail.contains("tonemapx") || tail.contains("tonemap_opencl") || tail.contains("tonemap"))
                && (tail.contains("error") || tail.contains("failed") || tail.contains("invalid"))) {
            return FailurePhase.TONEMAP_FAILURE;
        }
        if (tail.contains("error reinitializing filters")
                || tail.contains("failed to inject frame into filter network")
                || tail.contains("no such filter")
                || tail.contains("impossible to convert between the formats")) {
            return FailurePhase.FILTER_INIT_FAILURE;
        }
        if (tail.contains("insufficient resources")
                || tail.contains("omx_errorinsufficientresources")
                || tail.contains("no free buffer")
                || tail.contains("resource exhausted")
                || tail.contains("max supported instances")
                || tail.contains("codec2: no memory")) {
            return FailurePhase.RESOURCE_EXHAUSTION;
        }
        if (tail.contains("unsupported")
                || tail.contains("not supported")
                || tail.contains("unknown decoder")
                || tail.contains("unknown encoder")
                || tail.contains("invalid pixel format")) {
            return FailurePhase.UNSUPPORTED_FORMAT;
        }
        if (frames != null && frames >= 5.0) {
            return FailurePhase.MIDSTREAM_FAILURE;
        }
        if (tail.contains("configure failed")
                || tail.contains("error while opening")
                || tail.contains("failed to getcodecnamebytype")
                || tail.contains("initialization failed")
                || tail.contains("open failed")
                || (frames == null || frames < 5.0)) {
            return FailurePhase.INIT_FAILURE;
        }
        return FailurePhase.UNKNOWN;
    }

    /**
     * Infers whether a failed MediaCodec job failed on the decoder stage, encoder stage, or both.
     * Prefer explicit stage hints from FFmpeg error lines before falling back to command codecs.
     */
    public static String inferFailedStage(String inputVcodec, String outputVcodec, String logTail) {
        String inVc = safeLower(inputVcodec);
        String outVc = safeLower(outputVcodec);
        String tail = safeLower(logTail);
        boolean inHw = inVc.endsWith("_mediacodec");
        boolean outHw = outVc.endsWith("_mediacodec");

        if (outHw && !inHw) return "encoder";
        if (inHw && !outHw) return "decoder";
        if (tail.contains("error while opening encoder")
                || tail.contains("encoder") && tail.contains("configure failed")
                || tail.contains("mediacodec_hls_no_segments")) {
            return "encoder";
        }
        if (tail.contains("error while opening decoder")
                || tail.contains("decoder") && tail.contains("configure failed")
                || tail.contains("error while decoding")) {
            return "decoder";
        }
        if (outHw && inHw) return "both";
        return "unknown";
    }

    /**
     * Plans the least disruptive live-applicable fallback for a failing MediaCodec job.
     * Respects session retry caps and avoids disabling working H.264 HW or HW decoding needlessly.
     */
    public static FallbackPlan planFallback(String failingCodec,
                                            String failedStage,
                                            FailurePhase phase,
                                            int failuresInCooldown,
                                            boolean h264HwEncoderVerified,
                                            boolean hevcHwEncoderEnabled,
                                            boolean hwDecodeVerified,
                                            boolean hwEncodeEnabled) {
        String codec = safeLower(failingCodec);
        String stage = safeLower(failedStage);
        FailurePhase safePhase = phase == null ? FailurePhase.UNKNOWN : phase;

        // Corrupt or unreadable source media must never disable working hardware acceleration.
        if (safePhase == FailurePhase.CORRUPT_MEDIA) {
            return new FallbackPlan(
                    FallbackStageAction.NO_FALLBACK_CORRUPT_MEDIA,
                    "mediacodec", hwEncodeEnabled, hevcHwEncoderEnabled, false, false, false, safePhase,
                    "corrupt_media_preserve_hw");
        }

        // Tone-mapping filter failures fall back temporarily without erasing verified H.264/HEVC allowlists.
        if (safePhase == FailurePhase.TONEMAP_FAILURE) {
            return new FallbackPlan(
                    FallbackStageAction.COOLDOWN_TEMP_SW,
                    "none", false, false, false, false, false, safePhase,
                    "tonemap_failure_preserve_allowlist");
        }

        // Filter-graph init errors often stem from HW frame format mismatches: try SW decode + HW encode first.
        if (safePhase == FailurePhase.FILTER_INIT_FAILURE
                && hwEncodeEnabled
                && (h264HwEncoderVerified || hevcHwEncoderEnabled)) {
            return new FallbackPlan(
                    FallbackStageAction.SW_DECODE_HW_ENCODE,
                    "mediacodec", true, hevcHwEncoderEnabled, false, false, true, safePhase,
                    "filter_init_sw_decode_keep_hw_encode");
        }

        // Bound retries: repeated failures on the same server go cleanly to full SW.
        if (failuresInCooldown >= MAX_RETRIES_PER_SESSION) {
            return new FallbackPlan(
                    FallbackStageAction.FULL_SW_FALLBACK,
                    "none", false, false, false, true, safePhase,
                    "retry_limit_reached");
        }

        // Transient resource exhaustion uses temporary SW without erasing verified allowlists.
        if (safePhase == FailurePhase.RESOURCE_EXHAUSTION) {
            return new FallbackPlan(
                    FallbackStageAction.COOLDOWN_TEMP_SW,
                    "none", false, false, false, false, safePhase,
                    "mediacodec_resource_exhaustion");
        }

        // Single-stage encoder fallback: HEVC encoder failed while H.264 HW encoder is verified.
        if (("encoder".equals(stage) || safePhase == FailurePhase.HLS_NO_SEGMENTS_STALL)
                && "hevc_mediacodec".equals(codec)
                && hevcHwEncoderEnabled
                && h264HwEncoderVerified) {
            return new FallbackPlan(
                    FallbackStageAction.DISABLE_HEVC_ENCODE_ONLY,
                    "mediacodec", true, false, false, false, safePhase,
                    "hevc_encoder_disabled_keep_h264_hw");
        }

        // Single-stage encoder fallback: keep HW decoding alive, switch encoding to SW.
        if (("encoder".equals(stage) || safePhase == FailurePhase.HLS_NO_SEGMENTS_STALL)
                && hwEncodeEnabled
                && hwDecodeVerified) {
            return new FallbackPlan(
                    FallbackStageAction.HW_DECODE_SW_ENCODE,
                    "mediacodec", false, false, false, false, safePhase,
                    "hw_encoder_disabled_keep_hw_decode");
        }

        // Single-stage decoder fallback: keep verified HW encoding active (SW decode + HW encode).
        // Empirically validated at 3.77x on SM6450 before escalating to full software.
        if ("decoder".equals(stage)
                && hwEncodeEnabled
                && (h264HwEncoderVerified || hevcHwEncoderEnabled)) {
            return new FallbackPlan(
                    FallbackStageAction.SW_DECODE_HW_ENCODE,
                    "mediacodec", true, hevcHwEncoderEnabled, false, false, true, safePhase,
                    "hw_decoder_disabled_keep_hw_encode");
        }

        // Both stages failed or no verified single-stage fallback remains: live full SW fallback (zero server restart).
        return new FallbackPlan(
                FallbackStageAction.FULL_SW_FALLBACK,
                "none", false, false, false, true, false, safePhase,
                "decoder_or_combined_failure");
    }

    /** Bounded in-memory cache of recent codec/pipeline failures with automatic TTL expiry. */
    public static final class ComboFailureCache {
        private final long cooldownMs;
        private final LinkedHashMap<String, ComboRecord> entries;

        static final class ComboRecord {
            int failureCount;
            long lastFailureMs;
            FailurePhase lastPhase;
        }

        public ComboFailureCache(long cooldownMs) {
            this.cooldownMs = Math.max(1_000L, cooldownMs);
            this.entries = new LinkedHashMap<String, ComboRecord>(MAX_CACHE_ENTRIES + 4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ComboRecord> eldest) {
                    return size() > MAX_CACHE_ENTRIES;
                }
            };
        }

        public synchronized int recordFailure(String key, FailurePhase phase, long nowMs) {
            String k = normalizeKey(key);
            if (k.isEmpty()) return 1;
            ComboRecord e = entries.get(k);
            if (e == null || nowMs - e.lastFailureMs >= cooldownMs) {
                e = new ComboRecord();
                e.failureCount = 1;
            } else {
                e.failureCount++;
            }
            e.lastFailureMs = nowMs;
            e.lastPhase = phase == null ? FailurePhase.UNKNOWN : phase;
            entries.put(k, e);
            return e.failureCount;
        }

        public synchronized void recordSuccess(String key) {
            String k = normalizeKey(key);
            if (!k.isEmpty()) entries.remove(k);
        }

        public synchronized int activeFailureCount(String key, long nowMs) {
            String k = normalizeKey(key);
            ComboRecord e = entries.get(k);
            if (e == null) return 0;
            if (nowMs - e.lastFailureMs >= cooldownMs) {
                entries.remove(k);
                return 0;
            }
            return e.failureCount;
        }

        public synchronized boolean shouldAvoid(String key, long nowMs) {
            return activeFailureCount(key, nowMs) >= MAX_RETRIES_PER_SESSION;
        }

        public synchronized void clear() {
            entries.clear();
        }

        private static String normalizeKey(String key) {
            return key == null ? "" : key.trim().toLowerCase(Locale.US);
        }
    }

    private static String safeLower(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.US);
    }
}
