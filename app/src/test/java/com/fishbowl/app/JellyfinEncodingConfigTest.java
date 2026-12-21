package com.fishbowl.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class JellyfinEncodingConfigTest {

    @Test
    public void defaultEncodingOptionsUseBoundedMobileDefaults() {
        JellyfinEncodingConfig.EncodingOptions opts = new JellyfinEncodingConfig.EncodingOptions();
        assertEquals(2, opts.threadCount);
        assertTrue(opts.enableThrottling);
        assertEquals(60, opts.throttleDelaySeconds);
        assertEquals(512, opts.maxMuxingQueueSize);
        assertEquals(180, opts.segmentKeepSeconds);
        assertFalse(opts.enableHardwareEncoding);
        assertEquals("ultrafast", opts.encoderPreset);
        assertFalse(opts.enableSubtitleExtraction);
    }

    @Test
    public void patchMigratesLegacySoftwareDefaultsAndPreservesOtherTags() {
        String legacy = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<EncodingOptions>\n"
                + "  <EncodingThreadCount>-1</EncodingThreadCount>\n"
                + "  <MaxMuxingQueueSize>2048</MaxMuxingQueueSize>\n"
                + "  <EnableThrottling>false</EnableThrottling>\n"
                + "  <ThrottleDelaySeconds>180</ThrottleDelaySeconds>\n"
                + "  <SegmentKeepSeconds>720</SegmentKeepSeconds>\n"
                + "  <HardwareAccelerationType>none</HardwareAccelerationType>\n"
                + "  <TonemappingAlgorithm>bt2390</TonemappingAlgorithm>\n"
                + "  <H264Crf>23</H264Crf>\n"
                + "  <EncoderPreset>auto</EncoderPreset>\n"
                + "  <EnableHardwareEncoding>true</EnableHardwareEncoding>\n"
                + "  <EnableSubtitleExtraction>true</EnableSubtitleExtraction>\n"
                + "  <AllowOnDemandMetadataBasedKeyframeExtractionForExtensions>\n"
                + "    <string>mkv</string>\n"
                + "  </AllowOnDemandMetadataBasedKeyframeExtractionForExtensions>\n"
                + "</EncodingOptions>\n";

        String patched = JellyfinEncodingConfig.applySafeMobileEncodingPatch(legacy);
        assertTrue(patched.contains("<EncodingThreadCount>2</EncodingThreadCount>"));
        assertTrue(patched.contains("<MaxMuxingQueueSize>512</MaxMuxingQueueSize>"));
        assertTrue(patched.contains("<EnableThrottling>true</EnableThrottling>"));
        assertTrue(patched.contains("<ThrottleDelaySeconds>60</ThrottleDelaySeconds>"));
        assertTrue(patched.contains("<SegmentKeepSeconds>180</SegmentKeepSeconds>"));
        assertTrue(patched.contains("<EncoderPreset>ultrafast</EncoderPreset>"));
        assertTrue(patched.contains("<EnableHardwareEncoding>false</EnableHardwareEncoding>"));
        assertTrue(patched.contains("<EnableSubtitleExtraction>false</EnableSubtitleExtraction>"));
        assertTrue(patched.contains("<TonemappingAlgorithm>bt2390</TonemappingAlgorithm>"));
        assertTrue(patched.contains("<H264Crf>23</H264Crf>"));
        assertTrue(patched.contains("<string>mkv</string>"));
    }

    @Test
    public void patchLeavesCustomHardwareAccelUntouched() {
        String custom = "<EncodingOptions>\n"
                + "  <EncodingThreadCount>-1</EncodingThreadCount>\n"
                + "  <EnableThrottling>false</EnableThrottling>\n"
                + "  <HardwareAccelerationType>mediacodec</HardwareAccelerationType>\n"
                + "  <EnableHardwareEncoding>true</EnableHardwareEncoding>\n"
                + "</EncodingOptions>\n";

        assertEquals(custom, JellyfinEncodingConfig.applySafeMobileEncodingPatch(custom));
    }

    @Test
    public void patchPreservesExplicitThreadCountAndCustomPreset() {
        String custom = "<EncodingOptions>\n"
                + "  <EncodingThreadCount>4</EncodingThreadCount>\n"
                + "  <EncoderPreset>superfast</EncoderPreset>\n"
                + "  <EnableThrottling>false</EnableThrottling>\n"
                + "  <HardwareAccelerationType>none</HardwareAccelerationType>\n"
                + "  <EnableHardwareEncoding>false</EnableHardwareEncoding>\n"
                + "</EncodingOptions>\n";

        String patched = JellyfinEncodingConfig.applySafeMobileEncodingPatch(custom);
        assertTrue(patched.contains("<EncodingThreadCount>4</EncodingThreadCount>"));
        assertTrue(patched.contains("<EncoderPreset>superfast</EncoderPreset>"));
        assertTrue(patched.contains("<EnableThrottling>true</EnableThrottling>"));
    }
}
