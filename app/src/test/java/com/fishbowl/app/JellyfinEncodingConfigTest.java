package com.fishbowl.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class JellyfinEncodingConfigTest {

    @Test
    public void defaultEncodingOptionsMatchOriginalReliableDefaults() {
        JellyfinEncodingConfig.EncodingOptions opts = new JellyfinEncodingConfig.EncodingOptions();
        assertEquals(-1, opts.threadCount);
        assertFalse(opts.enableThrottling);
        assertEquals(180, opts.throttleDelaySeconds);
        assertEquals(2048, opts.maxMuxingQueueSize);
        assertEquals(720, opts.segmentKeepSeconds);
        assertTrue(opts.enableHardwareEncoding);
        assertTrue(opts.enableSubtitleExtraction);
    }

    @Test
    public void restorePatchRollsBackTestOptValuesAndPreservesOtherTags() {
        String migrated = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<EncodingOptions>\n"
                + "  <EncodingThreadCount>2</EncodingThreadCount>\n"
                + "  <MaxMuxingQueueSize>512</MaxMuxingQueueSize>\n"
                + "  <EnableThrottling>true</EnableThrottling>\n"
                + "  <ThrottleDelaySeconds>60</ThrottleDelaySeconds>\n"
                + "  <SegmentKeepSeconds>180</SegmentKeepSeconds>\n"
                + "  <HardwareAccelerationType>none</HardwareAccelerationType>\n"
                + "  <TonemappingAlgorithm>bt2390</TonemappingAlgorithm>\n"
                + "  <H264Crf>23</H264Crf>\n"
                + "  <EncoderPreset>ultrafast</EncoderPreset>\n"
                + "  <EnableHardwareEncoding>false</EnableHardwareEncoding>\n"
                + "  <EnableSubtitleExtraction>false</EnableSubtitleExtraction>\n"
                + "  <AllowOnDemandMetadataBasedKeyframeExtractionForExtensions>\n"
                + "    <string>mkv</string>\n"
                + "  </AllowOnDemandMetadataBasedKeyframeExtractionForExtensions>\n"
                + "</EncodingOptions>\n";

        String restored = JellyfinEncodingConfig.restoreReliableEncodingPatch(migrated);
        assertTrue(restored.contains("<EncodingThreadCount>-1</EncodingThreadCount>"));
        assertTrue(restored.contains("<MaxMuxingQueueSize>2048</MaxMuxingQueueSize>"));
        assertTrue(restored.contains("<EnableThrottling>false</EnableThrottling>"));
        assertTrue(restored.contains("<ThrottleDelaySeconds>180</ThrottleDelaySeconds>"));
        assertTrue(restored.contains("<SegmentKeepSeconds>720</SegmentKeepSeconds>"));
        assertTrue(restored.contains("<EncoderPreset>auto</EncoderPreset>"));
        assertTrue(restored.contains("<EnableHardwareEncoding>true</EnableHardwareEncoding>"));
        assertTrue(restored.contains("<EnableSubtitleExtraction>true</EnableSubtitleExtraction>"));
        assertTrue(restored.contains("<TonemappingAlgorithm>bt2390</TonemappingAlgorithm>"));
        assertTrue(restored.contains("<H264Crf>23</H264Crf>"));
        assertTrue(restored.contains("<string>mkv</string>"));
    }

    @Test
    public void restorePatchLeavesCustomHardwareAccelUntouched() {
        String custom = "<EncodingOptions>\n"
                + "  <EncodingThreadCount>2</EncodingThreadCount>\n"
                + "  <EnableThrottling>true</EnableThrottling>\n"
                + "  <HardwareAccelerationType>mediacodec</HardwareAccelerationType>\n"
                + "  <EnableHardwareEncoding>true</EnableHardwareEncoding>\n"
                + "</EncodingOptions>\n";

        assertEquals(custom, JellyfinEncodingConfig.restoreReliableEncodingPatch(custom));
    }

    @Test
    public void restorePatchPreservesExplicitCustomValues() {
        String custom = "<EncodingOptions>\n"
                + "  <EncodingThreadCount>4</EncodingThreadCount>\n"
                + "  <EncoderPreset>superfast</EncoderPreset>\n"
                + "  <MaxMuxingQueueSize>512</MaxMuxingQueueSize>\n"
                + "  <HardwareAccelerationType>none</HardwareAccelerationType>\n"
                + "</EncodingOptions>\n";

        String restored = JellyfinEncodingConfig.restoreReliableEncodingPatch(custom);
        assertTrue(restored.contains("<EncodingThreadCount>4</EncodingThreadCount>"));
        assertTrue(restored.contains("<EncoderPreset>superfast</EncoderPreset>"));
        assertTrue(restored.contains("<MaxMuxingQueueSize>2048</MaxMuxingQueueSize>"));
    }

    @Test
    public void repairFallbackFontConvertsFilePathToDirectoryAndPreservesTags() {
        String broken = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<EncodingOptions>\n"
                + "  <FallbackFontPath>/system/fonts/Roboto-Regular.ttf</FallbackFontPath>\n"
                + "  <EnableFallbackFont>true</EnableFallbackFont>\n"
                + "  <TonemappingAlgorithm>bt2390</TonemappingAlgorithm>\n"
                + "  <AllowOnDemandMetadataBasedKeyframeExtractionForExtensions>\n"
                + "    <string>mkv</string>\n"
                + "  </AllowOnDemandMetadataBasedKeyframeExtractionForExtensions>\n"
                + "</EncodingOptions>\n";

        String repaired = JellyfinEncodingConfig.repairFallbackFontXml(broken, "/system/fonts");
        assertTrue(repaired.contains("<FallbackFontPath>/system/fonts</FallbackFontPath>"));
        assertFalse(repaired.contains("Roboto-Regular.ttf"));
        assertTrue(repaired.contains("<EnableFallbackFont>true</EnableFallbackFont>"));
        assertTrue(repaired.contains("<TonemappingAlgorithm>bt2390</TonemappingAlgorithm>"));
        assertTrue(repaired.contains("<string>mkv</string>"));
    }

    @Test
    public void repairFallbackFontFillsEmptyTagAndPreservesCustomDirectory() {
        String emptyTag = "<EncodingOptions>\n  <FallbackFontPath />\n  <EnableFallbackFont>false</EnableFallbackFont>\n</EncodingOptions>\n";
        String filled = JellyfinEncodingConfig.repairFallbackFontXml(emptyTag, "/product/fonts");
        assertTrue(filled.contains("<FallbackFontPath>/product/fonts</FallbackFontPath>"));
        assertTrue(filled.contains("<EnableFallbackFont>true</EnableFallbackFont>"));

        String customDir = "<EncodingOptions>\n  <FallbackFontPath>/sdcard/CustomFonts</FallbackFontPath>\n  <EnableFallbackFont>true</EnableFallbackFont>\n</EncodingOptions>\n";
        assertEquals(customDir, JellyfinEncodingConfig.repairFallbackFontXml(customDir, "/system/fonts"));

        String explicitOff = "<EncodingOptions>\n  <FallbackFontPath>/system/fonts/Roboto-Regular.ttf</FallbackFontPath>\n  <EnableFallbackFont>false</EnableFallbackFont>\n</EncodingOptions>\n";
        String fixedOff = JellyfinEncodingConfig.repairFallbackFontXml(explicitOff, "/system/fonts");
        assertTrue(fixedOff.contains("<FallbackFontPath>/system/fonts</FallbackFontPath>"));
        assertTrue(fixedOff.contains("<EnableFallbackFont>false</EnableFallbackFont>"));
    }

    @Test
    public void detectSystemFallbackFontDirRequiresReadableFontFile() throws Exception {
        java.io.File tempRoot = java.nio.file.Files.createTempDirectory("fb_fonts").toFile();
        java.io.File emptyDir = new java.io.File(tempRoot, "empty");
        java.io.File validDir = new java.io.File(tempRoot, "valid");
        assertTrue(emptyDir.mkdirs());
        assertTrue(validDir.mkdirs());
        java.io.File ttf = new java.io.File(validDir, "TestFont.ttf");
        assertTrue(ttf.createNewFile());
        try {
            assertEquals("", JellyfinEncodingConfig.detectSystemFallbackFontDir(new String[]{emptyDir.getAbsolutePath()}));
            assertEquals(validDir.getAbsolutePath(),
                    JellyfinEncodingConfig.detectSystemFallbackFontDir(new String[]{emptyDir.getAbsolutePath(), validDir.getAbsolutePath()}));
        } finally {
            ttf.delete();
            emptyDir.delete();
            validDir.delete();
            tempRoot.delete();
        }
    }

    @Test
    public void decideAutoShiftTargetPrefersHwUnderHeatAndLowRam() {
        long mib = 1024L * 1024L;
        long total = 3500L * mib;
        // SM6450 empirical data: MediaCodec HW uses ~87-95% CPU and ~87-91 MiB RAM vs SW ~616-664% CPU / ~243 MiB RAM.
        assertEquals("hw", JellyfinEncodingConfig.decideAutoShiftTarget(0, total, 300L * mib, false));
        assertEquals("hw", JellyfinEncodingConfig.decideAutoShiftTarget(3, total, 900L * mib, false));
        assertEquals("hw", JellyfinEncodingConfig.decideAutoShiftTarget(0, total, 900L * mib, true));
        assertEquals("hw", JellyfinEncodingConfig.decideAutoShiftTarget(1, total, 450L * mib, false));
        assertEquals("hw", JellyfinEncodingConfig.decideAutoShiftTarget(2, total, 900L * mib, false));
        assertEquals("hw", JellyfinEncodingConfig.decideAutoShiftTarget(1, total, 600L * mib, false));
        assertEquals("hw", JellyfinEncodingConfig.decideAutoShiftTarget(0, total, 512L * mib, false));
    }

    @Test
    public void mergeEncodingXmlPreservesExtraJellyfin124Tags() {
        String existing = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<EncodingOptions>\n"
                + "  <EncodingThreadCount>-1</EncodingThreadCount>\n"
                + "  <HardwareAccelerationType>mediacodec</HardwareAccelerationType>\n"
                + "  <EnableHardwareEncoding>true</EnableHardwareEncoding>\n"
                + "  <EnableTonemapping>true</EnableTonemapping>\n"
                + "  <TonemappingAlgorithm>hable</TonemappingAlgorithm>\n"
                + "  <H264Crf>19</H264Crf>\n"
                + "  <EncoderPreset>fast</EncoderPreset>\n"
                + "  <EncoderAppPathDisplay>/data/user/0/com.fishbowl.app/files/usr/opt/jellyfin/bin/ffmpeg</EncoderAppPathDisplay>\n"
                + "  <AllowOnDemandMetadataBasedKeyframeExtractionForExtensions>\n"
                + "    <string>mkv</string>\n"
                + "  </AllowOnDemandMetadataBasedKeyframeExtractionForExtensions>\n"
                + "</EncodingOptions>\n";
        JellyfinEncodingConfig.EncodingOptions opts = new JellyfinEncodingConfig.EncodingOptions();
        opts.hardwareAccelerationType = JellyfinEncodingConfig.HW_ACCEL_NONE;
        opts.enableHardwareEncoding = false;
        opts.threadCount = 4;
        String merged = JellyfinEncodingConfig.mergeEncodingXml(existing, opts, "/opt/ffmpeg");
        assertTrue(merged.contains("<HardwareAccelerationType>none</HardwareAccelerationType>"));
        assertTrue(merged.contains("<EnableHardwareEncoding>false</EnableHardwareEncoding>"));
        assertTrue(merged.contains("<EncodingThreadCount>4</EncodingThreadCount>"));
        assertTrue(merged.contains("<EnableTonemapping>true</EnableTonemapping>"));
        assertTrue(merged.contains("<TonemappingAlgorithm>hable</TonemappingAlgorithm>"));
        assertTrue(merged.contains("<H264Crf>19</H264Crf>"));
        assertTrue(merged.contains("<EncoderPreset>fast</EncoderPreset>"));
        assertTrue(merged.contains("<EncoderAppPathDisplay>/data/user/0/com.fishbowl.app/files/usr/opt/jellyfin/bin/ffmpeg</EncoderAppPathDisplay>"));
        assertTrue(merged.contains("<string>mkv</string>"));
    }

    @Test
    public void fallbackShiftModeAndApplyActionGuardRestartsAndClients() {
        assertEquals("auto", JellyfinEncodingConfig.resolveFallbackShiftMode("auto"));
        assertEquals("sw", JellyfinEncodingConfig.resolveFallbackShiftMode("hw"));
        assertEquals("sw", JellyfinEncodingConfig.resolveFallbackShiftMode("sw"));

        assertEquals("AUTO → SW", JellyfinEncodingConfig.formatEngineBadge(
                JellyfinEncodingConfig.resolveFallbackShiftMode("auto"), "none"));
        assertEquals("SW", JellyfinEncodingConfig.formatEngineBadge(
                JellyfinEncodingConfig.resolveFallbackShiftMode("hw"), "none"));

        long t0 = 1_000_000_000L;
        assertEquals(JellyfinEncodingConfig.FallbackApplyAction.APPLIED_OFFLINE,
                JellyfinEncodingConfig.decideFallbackApplyAction(false, false, 0, t0, 0L, 0, 0L));
        assertEquals(JellyfinEncodingConfig.FallbackApplyAction.APPLIED_LIVE,
                JellyfinEncodingConfig.decideFallbackApplyAction(true, true, 3, t0, t0 - 1000L, 5, t0));
        assertEquals(JellyfinEncodingConfig.FallbackApplyAction.DEFERRED_ACTIVE_CLIENTS,
                JellyfinEncodingConfig.decideFallbackApplyAction(true, false, 1, t0, 0L, 0, 0L));
        assertEquals(JellyfinEncodingConfig.FallbackApplyAction.RESTART_NOW,
                JellyfinEncodingConfig.decideFallbackApplyAction(true, false, 0, t0, 0L, 0, 0L));
        // Cooldown blocks rapid repeated restart even with zero active clients.
        assertEquals(JellyfinEncodingConfig.FallbackApplyAction.SKIPPED_LOOP_GUARD,
                JellyfinEncodingConfig.decideFallbackApplyAction(
                        true, false, 0, t0 + 60_000L, t0, 1, t0));
        // Hourly cap blocks third restart within the same 60-minute window.
        assertEquals(JellyfinEncodingConfig.FallbackApplyAction.SKIPPED_LOOP_GUARD,
                JellyfinEncodingConfig.decideFallbackApplyAction(
                        true, false, 0, t0 + 20L * 60_000L, t0, 2, t0));
        // After the 60-minute window resets, restart is allowed again when idle.
        assertEquals(JellyfinEncodingConfig.FallbackApplyAction.RESTART_NOW,
                JellyfinEncodingConfig.decideFallbackApplyAction(
                        true, false, 0, t0 + 61L * 60_000L, t0, 2, t0));

        assertEquals("applied live", JellyfinEncodingConfig.formatFallbackApplyLabel(JellyfinEncodingConfig.APPLY_LIVE));
        assertEquals("pending restart (active playback)", JellyfinEncodingConfig.formatFallbackApplyLabel(JellyfinEncodingConfig.APPLY_DEFERRED));
        assertEquals("pending restart (loop guard)", JellyfinEncodingConfig.formatFallbackApplyLabel(JellyfinEncodingConfig.APPLY_SKIPPED_LOOP));
    }

    @Test
    public void patchEncodingJsonForSoftwareFallbackPreservesUnrelatedFields() throws Exception {
        org.json.JSONObject input = new org.json.JSONObject()
                .put("HardwareAccelerationType", "mediacodec")
                .put("EnableHardwareEncoding", true)
                .put("AllowHevcEncoding", true)
                .put("AllowAv1Encoding", true)
                .put("TonemappingAlgorithm", "bt2390")
                .put("H264Crf", 23)
                .put("H265Crf", 28)
                .put("EncoderPreset", "auto")
                .put("FallbackFontPath", "/system/fonts")
                .put("HlsAudioSeekStrategy", "TrimCopiedAudio")
                .put("AllowOnDemandMetadataBasedKeyframeExtractionForExtensions",
                        new org.json.JSONArray().put("mkv"));

        org.json.JSONObject patched = com.fishbowl.app.jellyfin.JellyfinApiClient
                .patchEncodingJsonForSoftwareFallback(input);

        assertEquals("none", patched.getString("HardwareAccelerationType"));
        assertFalse(patched.getBoolean("EnableHardwareEncoding"));
        assertFalse(patched.getBoolean("AllowHevcEncoding"));
        assertFalse(patched.getBoolean("AllowAv1Encoding"));
        assertEquals("bt2390", patched.getString("TonemappingAlgorithm"));
        assertEquals(23, patched.getInt("H264Crf"));
        assertEquals(28, patched.getInt("H265Crf"));
        assertEquals("auto", patched.getString("EncoderPreset"));
        assertEquals("/system/fonts", patched.getString("FallbackFontPath"));
        assertEquals("TrimCopiedAudio", patched.getString("HlsAudioSeekStrategy"));
        assertEquals("mkv", patched.getJSONArray("AllowOnDemandMetadataBasedKeyframeExtractionForExtensions").getString(0));
        // Input object must remain unmutated.
        assertEquals("mediacodec", input.getString("HardwareAccelerationType"));
    }

    @Test
    public void patchEncodingJsonForThrottlingPreservesHardwareAndClampsDelay() throws Exception {
        org.json.JSONObject input = new org.json.JSONObject()
                .put("HardwareAccelerationType", "mediacodec")
                .put("EnableHardwareEncoding", true)
                .put("AllowHevcEncoding", true)
                .put("EnableThrottling", false)
                .put("ThrottleDelaySeconds", 180)
                .put("H264Crf", 23);

        org.json.JSONObject on = com.fishbowl.app.jellyfin.JellyfinApiClient
                .patchEncodingJsonForThrottling(input, true, 10);
        assertTrue(on.getBoolean("EnableThrottling"));
        assertEquals(30, on.getInt("ThrottleDelaySeconds"));
        assertEquals("mediacodec", on.getString("HardwareAccelerationType"));
        assertTrue(on.getBoolean("EnableHardwareEncoding"));
        assertEquals(23, on.getInt("H264Crf"));
        assertFalse(input.getBoolean("EnableThrottling"));

        org.json.JSONObject clampedHigh = com.fishbowl.app.jellyfin.JellyfinApiClient
                .patchEncodingJsonForThrottling(on, false, 9999);
        assertFalse(clampedHigh.getBoolean("EnableThrottling"));
        assertEquals(600, clampedHigh.getInt("ThrottleDelaySeconds"));
    }

    @Test
    public void shouldRestoreHardwareAfterCooldownRespectsModeActivityAndExpiry() {
        long t0 = 1_700_000_000_000L;
        long until = t0 + 900_000L;
        // Restores in both AUTO and manual HW once idle and expired
        assertTrue(JellyfinEncodingConfig.shouldRestoreHardwareAfterCooldown("auto", true, until, 0, until));
        assertTrue(JellyfinEncodingConfig.shouldRestoreHardwareAfterCooldown("hw", true, until, 0, until + 5_000L));
        // Does not interrupt active transcodes, pre-expiry, manual SW, or unverified runtime
        assertFalse(JellyfinEncodingConfig.shouldRestoreHardwareAfterCooldown("auto", true, until, 1, until + 5_000L));
        assertFalse(JellyfinEncodingConfig.shouldRestoreHardwareAfterCooldown("hw", true, until, 0, until - 1L));
        assertFalse(JellyfinEncodingConfig.shouldRestoreHardwareAfterCooldown("sw", true, until, 0, until + 5_000L));
        assertFalse(JellyfinEncodingConfig.shouldRestoreHardwareAfterCooldown("auto", false, until, 0, until + 5_000L));
        assertFalse(JellyfinEncodingConfig.shouldRestoreHardwareAfterCooldown("auto", true, 0L, 0, until + 5_000L));
    }
}
