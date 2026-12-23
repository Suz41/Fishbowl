package com.fishbowl.app.core;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import static org.junit.Assert.*;

public class HardwareAccelerationPolicyTest {
    private static final long MIB = 1024L * 1024L;

    private static Set<String> set(String... items) {
        return new HashSet<>(Arrays.asList(items));
    }

    @Test
    public void parsesOnlyMediaCodecNamesFromFfmpegOutput() {
        String output = " V..... h264                 H.264 / AVC\n"
                + " V..... h264_mediacodec      H.264 Android MediaCodec decoder (codec h264)\n"
                + " V..... hevc_mediacodec      H.265 Android MediaCodec decoder (codec hevc)\n"
                + " V..... vp9_v4l2m2m          V4L2 VP9\n";
        assertEquals(set("h264_mediacodec", "hevc_mediacodec"),
                HardwareAccelerationPolicy.parseFfmpegMediaCodecCodecs(output));
    }

    @Test
    public void refusesHardwareWhenAnyLayerIsMissing() {
        HardwareAccelerationPolicy.Capabilities noFfmpeg = new HardwareAccelerationPolicy.Capabilities(
                set("h264", "hevc", "vp9"), set("h264", "hevc"),
                Collections.emptySet(), Collections.emptySet(),
                false, false, false);
        assertFalse(HardwareAccelerationPolicy.canEnableJellyfinMediaCodec(noFfmpeg));
        assertTrue(HardwareAccelerationPolicy.gateSummary(noFfmpeg).contains("FFmpeg lacks"));

        HardwareAccelerationPolicy.Decision d1 = HardwareAccelerationPolicy.selectPipeline(
                noFfmpeg, "hevc", 10, false, false, true, "h264", true, false,
                8, 0, 4096 * MIB, 1500 * MIB, false);
        assertEquals(HardwareAccelerationPolicy.Pipeline.SW_ONLY, d1.pipeline);
        assertTrue(d1.fallbackToSoftware);
        assertEquals("ffmpeg_missing_mediacodec", d1.reason);

        HardwareAccelerationPolicy.Capabilities noJellyfin = new HardwareAccelerationPolicy.Capabilities(
                set("hevc"), set("h264"),
                set("hevc_mediacodec"), set("h264_mediacodec"),
                false, false, false);
        assertFalse(HardwareAccelerationPolicy.canEnableJellyfinMediaCodec(noJellyfin));
        HardwareAccelerationPolicy.Decision d2 = HardwareAccelerationPolicy.selectPipeline(
                noJellyfin, "hevc", 10, false, false, true, "h264", true, false,
                8, 0, 4096 * MIB, 1500 * MIB, false);
        assertEquals(HardwareAccelerationPolicy.Pipeline.SW_ONLY, d2.pipeline);
        assertEquals("jellyfin_backend_missing", d2.reason);
    }

    @Test
    public void prefersDirectPlayRemuxAndAudioOnlyOverVideoTranscode() {
        HardwareAccelerationPolicy.Capabilities verified = new HardwareAccelerationPolicy.Capabilities(
                set("h264", "hevc", "vp9"), set("h264", "hevc"),
                set("h264_mediacodec", "hevc_mediacodec", "vp9_mediacodec"),
                set("h264_mediacodec", "hevc_mediacodec"),
                true, true, false);

        assertEquals(HardwareAccelerationPolicy.Pipeline.DIRECT_PLAY,
                HardwareAccelerationPolicy.selectPipeline(verified, "hevc", 10, false, true, false, "h264",
                        false, false, 8, 0, 4096 * MIB, 1500 * MIB, false).pipeline);
        assertEquals(HardwareAccelerationPolicy.Pipeline.CONTAINER_REMUX,
                HardwareAccelerationPolicy.selectPipeline(verified, "hevc", 10, false, true, false, "h264",
                        false, true, 8, 0, 4096 * MIB, 1500 * MIB, false).pipeline);
        assertEquals(HardwareAccelerationPolicy.Pipeline.AUDIO_ONLY_TRANSCODE,
                HardwareAccelerationPolicy.selectPipeline(verified, "hevc", 10, false, true, false, "h264",
                        true, true, 8, 0, 4096 * MIB, 1500 * MIB, false).pipeline);
    }

    @Test
    public void supportsHybridHwPipelinesHdrSafetyAndThermalGuard() {
        HardwareAccelerationPolicy.Capabilities verified = new HardwareAccelerationPolicy.Capabilities(
                set("h264", "hevc", "vp9"), set("h264"),
                set("h264_mediacodec", "hevc_mediacodec", "vp9_mediacodec"),
                set("h264_mediacodec"),
                true, true, false);

        assertTrue(HardwareAccelerationPolicy.canEnableJellyfinMediaCodec(verified));

        // HW decode + HW encode
        HardwareAccelerationPolicy.Decision both = HardwareAccelerationPolicy.selectPipeline(
                verified, "hevc", 10, false, false, true, "h264", true, false,
                8, 3, 4096 * MIB, 1500 * MIB, false);
        assertEquals(HardwareAccelerationPolicy.Pipeline.HW_DECODE_HW_ENCODE, both.pipeline);
        assertEquals("hevc_mediacodec", both.decoder);
        assertEquals("h264_mediacodec", both.encoder);
        assertTrue(both.preferDirectPlayOnly);
        assertEquals(2, both.advisorySwThreads);

        // HW decode + SW encode (HEVC encode missing)
        HardwareAccelerationPolicy.Decision decOnly = HardwareAccelerationPolicy.selectPipeline(
                verified, "hevc", 10, false, false, true, "hevc", false, false,
                8, 0, 4096 * MIB, 1500 * MIB, false);
        assertEquals(HardwareAccelerationPolicy.Pipeline.HW_DECODE_SW_ENCODE, decOnly.pipeline);
        assertEquals("libx265", decOnly.encoder);

        // SW decode (AV1 unsupported in HW) + HW encode
        HardwareAccelerationPolicy.Decision encOnly = HardwareAccelerationPolicy.selectPipeline(
                verified, "av1", 8, false, false, true, "h264", false, false,
                8, 0, 4096 * MIB, 1500 * MIB, false);
        assertEquals(HardwareAccelerationPolicy.Pipeline.SW_DECODE_HW_ENCODE, encOnly.pipeline);
        assertEquals("libdav1d", encOnly.decoder);
        assertEquals("h264_mediacodec", encOnly.encoder);

        // HDR tone mapping stays on SW until verified safe
        HardwareAccelerationPolicy.Decision hdr = HardwareAccelerationPolicy.selectPipeline(
                verified, "hevc", 10, true, false, true, "h264", false, false,
                8, 0, 4096 * MIB, 1500 * MIB, false);
        assertEquals(HardwareAccelerationPolicy.Pipeline.SW_ONLY, hdr.pipeline);
        assertEquals("hdr_tonemap_sw_safety", hdr.reason);
    }
}
