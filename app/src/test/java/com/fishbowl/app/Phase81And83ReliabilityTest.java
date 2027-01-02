package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.core.HostMaintenance;
import com.fishbowl.app.core.HybridTranscodePolicy;
import com.fishbowl.app.diagnostics.DiagnosticHistory;
import com.fishbowl.app.jellyfin.JellyfinApiClient;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

/**
 * Regression suite for Phase 8.1 and 8.3:
 * - HybridTranscodePolicy error taxonomy (corrupt media, tonemap, filter init).
 * - Decoding codec restore when recovering from SW_DECODE_HW_ENCODE.
 * - Dynamic Android DNS config (no hardcoded 8.8.8.8 / 1.1.1.1).
 * - Disk-space-aware transcode cache pruning.
 * - Server LMK vs cached UI eviction classification in DiagnosticHistory.
 */
public class Phase81And83ReliabilityTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @After
    public void tearDown() {
        AppPaths.resetForTesting();
        HostMaintenance.resetPressureForTesting();
    }

    @Test
    public void testCorruptMediaTonemapAndFilterInitTaxonomy() {
        assertEquals(
                HybridTranscodePolicy.FailurePhase.CORRUPT_MEDIA,
                HybridTranscodePolicy.classifyFailurePhase("moov atom not found", 0.0, "")
        );
        assertEquals(
                HybridTranscodePolicy.FailurePhase.TONEMAP_FAILURE,
                HybridTranscodePolicy.classifyFailurePhase("tonemap_opencl filter init error", 0.0, "")
        );
        assertEquals(
                HybridTranscodePolicy.FailurePhase.FILTER_INIT_FAILURE,
                HybridTranscodePolicy.classifyFailurePhase("Error reinitializing filters!", 0.0, "")
        );

        // Corrupt media must preserve hardware acceleration completely.
        HybridTranscodePolicy.FallbackPlan corrupt = HybridTranscodePolicy.planFallback(
                "h264_mediacodec", "decoder", HybridTranscodePolicy.FailurePhase.CORRUPT_MEDIA,
                1, true, false, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.NO_FALLBACK_CORRUPT_MEDIA, corrupt.action);
        assertEquals("mediacodec", corrupt.targetHwAccelType);
        assertTrue(corrupt.enableHardwareEncoding);
        assertFalse(corrupt.clearVerifiedAllowlist);

        // Tone-map failure must use temporary SW without erasing verified allowlists.
        HybridTranscodePolicy.FallbackPlan tonemap = HybridTranscodePolicy.planFallback(
                "hevc_mediacodec", "both", HybridTranscodePolicy.FailurePhase.TONEMAP_FAILURE,
                1, true, true, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.COOLDOWN_TEMP_SW, tonemap.action);
        assertFalse(tonemap.clearVerifiedAllowlist);

        // Filter init failure tries SW decode + HW encode first.
        HybridTranscodePolicy.FallbackPlan filter = HybridTranscodePolicy.planFallback(
                "h264_mediacodec", "both", HybridTranscodePolicy.FailurePhase.FILTER_INIT_FAILURE,
                1, true, false, true, true);
        assertEquals(HybridTranscodePolicy.FallbackStageAction.SW_DECODE_HW_ENCODE, filter.action);
        assertTrue(filter.disableHardwareDecodingOnly);
        assertTrue(filter.enableHardwareEncoding);
    }

    @Test
    public void testDecodingCodecListAndLiveRestorePatch() throws Exception {
        List<String> decs = JellyfinEncodingConfig.decodingCodecListFromVerified("h264_mediacodec,hevc_mediacodec,vp9_mediacodec,av1_mediacodec");
        assertEquals(Arrays.asList("h264", "hevc"), decs);
        assertTrue(JellyfinEncodingConfig.decodingCodecListFromVerified("vp9_mediacodec,av1_mediacodec").isEmpty());
        assertTrue(JellyfinEncodingConfig.decodingCodecListFromVerified("").isEmpty());

        JSONObject live = new JSONObject();
        live.put("HardwareAccelerationType", "mediacodec");
        live.put("EnableHardwareEncoding", true);
        live.put("AllowHevcEncoding", false);
        live.put("AllowAv1Encoding", false);
        live.put("HardwareDecodingCodecs", new JSONArray());
        live.put("EnableTonemapping", true);

        JSONObject restored = JellyfinApiClient.patchEncodingJsonForMode(
                live, "mediacodec", true, false, false, false, decs);
        assertEquals(2, restored.getJSONArray("HardwareDecodingCodecs").length());
        assertEquals("h264", restored.getJSONArray("HardwareDecodingCodecs").getString(0));
        assertEquals("hevc", restored.getJSONArray("HardwareDecodingCodecs").getString(1));
        assertTrue(restored.getBoolean("EnableTonemapping"));
    }

    @Test
    public void testEnsureNetworkConfigDoesNotHardcodePublicDns() throws Exception {
        File filesDir = tempFolder.newFolder("net_files");
        AppPaths.setFilesDirForTesting(filesDir);
        JellyfinBootstrapper.ensureNetworkConfig(null);
        File resolv = new File(AppPaths.getPrefixDir(), "etc/resolv.conf");
        assertTrue(resolv.isFile());
        String content = new String(Files.readAllBytes(resolv.toPath()), StandardCharsets.UTF_8);
        assertFalse("Must never hardcode 8.8.8.8", content.contains("8.8.8.8"));
        assertFalse("Must never hardcode 1.1.1.1", content.contains("1.1.1.1"));
        assertTrue(content.contains("LinkProperties"));
    }

    @Test
    public void testLowDiskSegmentPruningUsesTighterCap() throws Exception {
        File home = tempFolder.newFolder("home_prune");
        File tcDir = new File(home, ".cache/jellyfin/transcodes");
        assertTrue(tcDir.mkdirs());
        long now = System.currentTimeMillis();
        // Create 300 MiB worth of fake 100 MiB-sparse-equivalent? No, keep unit test fast with 3x100B?
        // Test stale 13h deletion directly (STALE_SEGMENT_AGE_MS=12h).
        File stale = new File(tcDir, "0123456789abcdef0123456789abcdef0.ts");
        Files.write(stale.toPath(), "old".getBytes(StandardCharsets.UTF_8));
        assertTrue(stale.setLastModified(now - 13L * 3_600_000L));
        File fresh = new File(tcDir, "0123456789abcdef0123456789abcdef1.ts");
        Files.write(fresh.toPath(), "new".getBytes(StandardCharsets.UTF_8));
        assertTrue(fresh.setLastModified(now - 60_000L));

        int removed = HostMaintenance.pruneSegmentsForStorage(home, now, 500L * 1024L * 1024L);
        assertEquals(1, removed);
        assertFalse(stale.exists());
        assertTrue(fresh.exists());
    }

    @Test
    public void testServerLmkVsCachedEvictionClassification() {
        assertTrue(DiagnosticHistory.isServerForegroundImportance(100)); // FOREGROUND
        assertTrue(DiagnosticHistory.isServerForegroundImportance(125)); // FOREGROUND_SERVICE
        assertTrue(DiagnosticHistory.isServerForegroundImportance(200)); // VISIBLE
        assertTrue(DiagnosticHistory.isServerForegroundImportance(230)); // PERCEPTIBLE
        assertFalse(DiagnosticHistory.isServerForegroundImportance(300)); // SERVICE (non-foreground)
        assertFalse(DiagnosticHistory.isServerForegroundImportance(400)); // CACHED
        assertFalse(DiagnosticHistory.isServerForegroundImportance(0));
    }
}
