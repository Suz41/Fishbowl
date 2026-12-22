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
}
