package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fishbowl.app.core.HostResourcePolicy;
import com.fishbowl.app.core.HybridTranscodePolicy;
import com.fishbowl.app.core.TranscodeAdmissionController;
import com.fishbowl.app.diagnostics.DiagnosticsOptimizer;
import com.fishbowl.app.jellyfin.JellyfinApiClient;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

/**
 * Unit tests for Phase 8C (PSI pressure correlation), 8D/8F (adaptive concurrent stream admission
 * and HDR/DV cost scoring), 8E (SW_DECODE_HW_ENCODE and all 4 HW/SW fallback paths),
 * and 8I (diagnostics report redaction and UTF-8 safe truncation).
 */
public class Phase8AdaptiveAndFallbackTest {

    private static final long MIB = 1024L * 1024L;
    private static final long GIB = 1024L * MIB;

    @Test
    public void testPsiParsingAndPressureCorrelation() {
        String sample = "some avg10=28.40 avg60=15.10 avg300=4.20 total=123456\nfull avg10=1.20 avg60=0.50 avg300=0.10 total=99";
        assertEquals(28.40, HostResourcePolicy.parseMemoryPsiSomeAvg10(sample), 0.001);
        assertEquals(-1.0, HostResourcePolicy.parseMemoryPsiSomeAvg10(""), 0.001);
        assertEquals(-1.0, HostResourcePolicy.parseMemoryPsiSomeAvg10("Permission denied"), 0.001);

        // Unavailable PSI (-1.0) leaves healthy 3.4 GiB host at NORMAL.
        assertEquals(
                HostResourcePolicy.PressureLevel.NORMAL,
                HostResourcePolicy.classifyPressure(0, 3500L * MIB, 1200L * MIB, false, 2048L * 1024L, 1200L * 1024L, false, -1.0)
        );
        // Elevated PSI >= 25 escalates to CONSTRAINED even with moderate free RAM.
        assertEquals(
                HostResourcePolicy.PressureLevel.CONSTRAINED,
                HostResourcePolicy.classifyPressure(0, 3500L * MIB, 1200L * MIB, false, 2048L * 1024L, 1200L * 1024L, false, 28.4)
        );
        // High PSI >= 50 with < 600 MiB RAM escalates to CRITICAL.
        assertEquals(
                HostResourcePolicy.PressureLevel.CRITICAL,
                HostResourcePolicy.classifyPressure(0, 3500L * MIB, 500L * MIB, false, 2048L * 1024L, 1200L * 1024L, false, 55.0)
        );
        // Hysteresis holds higher tier until recovery hold elapses.
        assertEquals(
                HostResourcePolicy.PressureLevel.CRITICAL,
                HostResourcePolicy.applyHysteresis(
                        HostResourcePolicy.PressureLevel.CRITICAL,
                        HostResourcePolicy.PressureLevel.NORMAL,
                        10_000L, 40_000L, HostResourcePolicy.PRESSURE_RECOVERY_HOLD_MS)
        );
        assertEquals(
                HostResourcePolicy.PressureLevel.NORMAL,
                HostResourcePolicy.applyHysteresis(
                        HostResourcePolicy.PressureLevel.CRITICAL,
                        HostResourcePolicy.PressureLevel.NORMAL,
                        10_000L, 80_000L, HostResourcePolicy.PRESSURE_RECOVERY_HOLD_MS)
        );
    }

    @Test
    public void testConcurrentStreamAdmissionAndHdrCostAndTtl() {
        TranscodeAdmissionController controller = new TranscodeAdmissionController(60_000L);
        TranscodeAdmissionController.HostState sm6450Healthy = new TranscodeAdmissionController.HostState(
                3500L * MIB, 1100L * MIB, 2048L * 1024L, 1000L * 1024L, false, false, 1, -1.0, 2);

        TranscodeAdmissionController.StreamRequest sdr1080 = new TranscodeAdmissionController.StreamRequest(
                "s1", 1920, 1080, 24.0, 8, false, false, true);
        TranscodeAdmissionController.StreamRequest hdr1080 = new TranscodeAdmissionController.StreamRequest(
                "s2", 1920, 1080, 24.0, 10, true, false, false);

        assertTrue(TranscodeAdmissionController.estimateCostScore(hdr1080)
                > TranscodeAdmissionController.estimateCostScore(sdr1080));

        TranscodeAdmissionController.AdmissionDecision d1 = controller.requestAdmission(sdr1080, sm6450Healthy, 1_000L);
        assertEquals(TranscodeAdmissionController.Action.ALLOW, d1.action);
        assertTrue(d1.reserved);
        assertEquals(1, controller.activeCount(1_000L));

        // Second high-cost HDR/DV SW tonemap stream under tight RAM must be deferred (prevents LMK).
        TranscodeAdmissionController.HostState tight = new TranscodeAdmissionController.HostState(
                3500L * MIB, 750L * MIB, 2048L * 1024L, 400L * 1024L, false, false, 2, -1.0, 2);
        TranscodeAdmissionController.AdmissionDecision d2 = controller.requestAdmission(hdr1080, tight, 2_000L);
        assertEquals(TranscodeAdmissionController.Action.DEFER, d2.action);
        assertFalse(d2.reserved);

        // Second 1080p stream on <=4 GiB tier when free RAM < 850 MiB prefers Direct Play.
        TranscodeAdmissionController.StreamRequest sdr1080Second = new TranscodeAdmissionController.StreamRequest(
                "s3", 1920, 1080, 24.0, 8, false, false, true);
        TranscodeAdmissionController.AdmissionDecision d3 = controller.requestAdmission(sdr1080Second, tight, 3_000L);
        assertEquals(TranscodeAdmissionController.Action.PREFER_DIRECT_PLAY, d3.action);

        // Critical pressure blocks new transcode immediately.
        TranscodeAdmissionController.HostState critical = new TranscodeAdmissionController.HostState(
                4L * GIB, 180L * MIB, 2048L * 1024L, 60L * 1024L, true, false, 4, -1.0, 2);
        assertEquals(
                TranscodeAdmissionController.Action.PREFER_DIRECT_PLAY,
                controller.requestAdmission(sdr1080Second, critical, 4_000L).action
        );

        // TTL expiry reclaims leaked reservations cleanly.
        assertEquals(0, controller.activeCount(62_000L));
    }

    @Test
    public void testAllFourHybridFallbackTransitionsAndPatchPreservation() throws Exception {
        // 1. HEVC encode fails while H.264 HW encode is verified -> disable HEVC encode only.
        HybridTranscodePolicy.FallbackPlan pHevc = HybridTranscodePolicy.planFallback(
                "hevc_mediacodec", "encoder", HybridTranscodePolicy.FailurePhase.INIT_FAILURE,
                1, true, true, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.DISABLE_HEVC_ENCODE_ONLY, pHevc.action);
        assertTrue(pHevc.enableHardwareEncoding);
        assertFalse(pHevc.allowHevcEncoding);
        assertFalse(pHevc.disableHardwareDecodingOnly);

        // 2. Encoder fails with no alternate HW encoder -> HW_DECODE_SW_ENCODE.
        HybridTranscodePolicy.FallbackPlan pEnc = HybridTranscodePolicy.planFallback(
                "h264_mediacodec", "encoder", HybridTranscodePolicy.FailurePhase.INIT_FAILURE,
                1, true, false, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.HW_DECODE_SW_ENCODE, pEnc.action);
        assertFalse(pEnc.enableHardwareEncoding);
        assertFalse(pEnc.disableHardwareDecodingOnly);

        // 3. Decoder fails while HW encoder is verified -> SW_DECODE_HW_ENCODE (proven 3.77x on SM6450).
        HybridTranscodePolicy.FallbackPlan pDec = HybridTranscodePolicy.planFallback(
                "hevc_mediacodec", "decoder", HybridTranscodePolicy.FailurePhase.MIDSTREAM_FAILURE,
                1, true, false, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.SW_DECODE_HW_ENCODE, pDec.action);
        assertEquals("mediacodec", pDec.targetHwAccelType);
        assertTrue(pDec.enableHardwareEncoding);
        assertTrue(pDec.disableHardwareDecodingOnly);

        // 4. Retry cap reached -> FULL_SW_FALLBACK (breaks retry loops).
        HybridTranscodePolicy.FallbackPlan pCap = HybridTranscodePolicy.planFallback(
                "h264_mediacodec", "decoder", HybridTranscodePolicy.FailurePhase.INIT_FAILURE,
                HybridTranscodePolicy.MAX_RETRIES_PER_SESSION, true, false, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.FULL_SW_FALLBACK, pCap.action);
        assertEquals("none", pCap.targetHwAccelType);
        assertFalse(pCap.enableHardwareEncoding);

        // Verify patchEncodingJsonForMode clears HardwareDecodingCodecs when requested while preserving other fields.
        JSONObject live = new JSONObject();
        live.put("HardwareAccelerationType", "mediacodec");
        live.put("EnableHardwareEncoding", true);
        live.put("AllowHevcEncoding", false);
        live.put("AllowAv1Encoding", false);
        live.put("HardwareDecodingCodecs", new JSONArray().put("h264").put("hevc"));
        live.put("EncodingThreadCount", 4);
        live.put("EnableTonemapping", true);

        JSONObject patched = JellyfinApiClient.patchEncodingJsonForMode(
                live, "mediacodec", true, false, false, true);
        assertEquals(0, patched.getJSONArray("HardwareDecodingCodecs").length());
        assertTrue(patched.getBoolean("EnableHardwareEncoding"));
        assertEquals(4, patched.getInt("EncodingThreadCount"));
        assertTrue(patched.getBoolean("EnableTonemapping"));
    }

    @Test
    public void testDiagnosticsReportRedactsSecretsAndTruncatesUtf8Safely() {
        String raw = "GET /Items?api_key=MYSECRETKEY&token=MYTOKEN\nAuthorization: Bearer JWTVALUE\n"
                + "Line with multibyte \u2022 bullet repeated: ";
        StringBuilder sb = new StringBuilder(raw);
        for (int i = 0; i < 60; i++) {
            sb.append("sample\u2022data ");
        }
        String bounded = DiagnosticsOptimizer.buildBoundedDiagnosticsReport(sb.toString(), 400);
        assertFalse(bounded.contains("MYSECRETKEY"));
        assertFalse(bounded.contains("MYTOKEN"));
        assertFalse(bounded.contains("JWTVALUE"));
        assertTrue(bounded.contains("<redacted>"));
        assertTrue(bounded.contains("TRUNCATED"));
        assertTrue(bounded.getBytes(StandardCharsets.UTF_8).length <= 450);
    }
}
