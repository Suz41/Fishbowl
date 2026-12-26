package com.fishbowl.app.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HybridTranscodePolicyTest {

    @Test
    public void distinguishesInitMidstreamStallAndResourceExhaustion() {
        assertEquals(HybridTranscodePolicy.FailurePhase.HLS_NO_SEGMENTS_STALL,
                HybridTranscodePolicy.classifyFailurePhase("", 300.0, "mediacodec_hls_no_segments"));
        assertEquals(HybridTranscodePolicy.FailurePhase.RESOURCE_EXHAUSTION,
                HybridTranscodePolicy.classifyFailurePhase("OMX_ErrorInsufficientResources", 10.0, "ffmpeg_error"));
        assertEquals(HybridTranscodePolicy.FailurePhase.INIT_FAILURE,
                HybridTranscodePolicy.classifyFailurePhase("MediaCodec configure failed", 0.0, "ffmpeg_error"));
        assertEquals(HybridTranscodePolicy.FailurePhase.MIDSTREAM_FAILURE,
                HybridTranscodePolicy.classifyFailurePhase("Conversion failed!", 120.0, "ffmpeg_error"));
        assertEquals(HybridTranscodePolicy.FailurePhase.UNSUPPORTED_FORMAT,
                HybridTranscodePolicy.classifyFailurePhase("invalid pixel format p010", 0.0, "ffmpeg_error"));
    }

    @Test
    public void prefersSingleStageFallbackBeforeFullSoftware() {
        // HEVC encoder failure keeps H.264 HW encode + HW decode alive.
        HybridTranscodePolicy.FallbackPlan hevcEnc = HybridTranscodePolicy.planFallback(
                "hevc_mediacodec", "encoder", HybridTranscodePolicy.FailurePhase.INIT_FAILURE,
                1, true, true, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.DISABLE_HEVC_ENCODE_ONLY, hevcEnc.action);
        assertEquals("mediacodec", hevcEnc.targetHwAccelType);
        assertTrue(hevcEnc.enableHardwareEncoding);
        assertFalse(hevcEnc.allowHevcEncoding);
        assertFalse(hevcEnc.clearVerifiedAllowlist);

        // H.264 encoder failure keeps HW decode alive (HW_DECODE_SW_ENCODE).
        HybridTranscodePolicy.FallbackPlan h264Enc = HybridTranscodePolicy.planFallback(
                "h264_mediacodec", "encoder", HybridTranscodePolicy.FailurePhase.HLS_NO_SEGMENTS_STALL,
                1, true, false, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.HW_DECODE_SW_ENCODE, h264Enc.action);
        assertEquals("mediacodec", h264Enc.targetHwAccelType);
        assertFalse(h264Enc.enableHardwareEncoding);
        assertFalse(h264Enc.clearVerifiedAllowlist);

        // Transient resource exhaustion does not wipe verified hardware allowlist.
        HybridTranscodePolicy.FallbackPlan exhausted = HybridTranscodePolicy.planFallback(
                "h264_mediacodec", "decoder", HybridTranscodePolicy.FailurePhase.RESOURCE_EXHAUSTION,
                1, true, true, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.COOLDOWN_TEMP_SW, exhausted.action);
        assertEquals("none", exhausted.targetHwAccelType);
        assertFalse(exhausted.clearVerifiedAllowlist);

        // Retry limit cleanly triggers full SW fallback to prevent loops.
        HybridTranscodePolicy.FallbackPlan capped = HybridTranscodePolicy.planFallback(
                "hevc_mediacodec", "encoder", HybridTranscodePolicy.FailurePhase.INIT_FAILURE,
                2, true, true, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.FULL_SW_FALLBACK, capped.action);
        assertTrue(capped.clearVerifiedAllowlist);
    }

    @Test
    public void infersFailedStageAccurately() {
        assertEquals("encoder", HybridTranscodePolicy.inferFailedStage("h264", "hevc_mediacodec", ""));
        assertEquals("decoder", HybridTranscodePolicy.inferFailedStage("hevc_mediacodec", "libx264", ""));
        assertEquals("encoder", HybridTranscodePolicy.inferFailedStage(
                "h264_mediacodec", "h264_mediacodec", "Error while opening encoder for output stream"));
        assertEquals("decoder", HybridTranscodePolicy.inferFailedStage(
                "h264_mediacodec", "h264_mediacodec", "Error while decoding stream #0:0"));
        assertEquals("both", HybridTranscodePolicy.inferFailedStage("h264_mediacodec", "h264_mediacodec", ""));
    }

    @Test
    public void failureCacheExpiresAndClearsOnSuccess() {
        HybridTranscodePolicy.ComboFailureCache cache =
                new HybridTranscodePolicy.ComboFailureCache(60_000L);
        assertEquals(1, cache.recordFailure("hevc_mediacodec:encoder",
                HybridTranscodePolicy.FailurePhase.INIT_FAILURE, 10_000L));
        assertFalse(cache.shouldAvoid("hevc_mediacodec:encoder", 11_000L));
        assertEquals(2, cache.recordFailure("hevc_mediacodec:encoder",
                HybridTranscodePolicy.FailurePhase.INIT_FAILURE, 20_000L));
        assertTrue(cache.shouldAvoid("hevc_mediacodec:encoder", 21_000L));
        // Expires cleanly after cooldown without poisoning hardware forever.
        assertFalse(cache.shouldAvoid("hevc_mediacodec:encoder", 85_000L));
        assertEquals(1, cache.recordFailure("h264_mediacodec:decoder",
                HybridTranscodePolicy.FailurePhase.MIDSTREAM_FAILURE, 90_000L));
        cache.recordSuccess("h264_mediacodec:decoder");
        assertEquals(0, cache.activeFailureCount("h264_mediacodec:decoder", 91_000L));
    }
}
