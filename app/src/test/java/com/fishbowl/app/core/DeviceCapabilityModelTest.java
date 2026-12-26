package com.fishbowl.app.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class DeviceCapabilityModelTest {
    private static final long GIB = 1024L * 1024L * 1024L;

    @Test
    public void classifiesMajorArm64SocFamilies() {
        assertEquals(DeviceCapabilityModel.SocVendor.QUALCOMM,
                DeviceCapabilityModel.classifySocVendor("QTI", "SM6450", "qcom", "parrot", "parrot"));
        assertEquals(DeviceCapabilityModel.SocVendor.MEDIATEK,
                DeviceCapabilityModel.classifySocVendor("MediaTek", "MT6895", "mt6895", "dimensity", ""));
        assertEquals(DeviceCapabilityModel.SocVendor.MEDIATEK,
                DeviceCapabilityModel.classifySocVendor("", "Helio G99", "mt6789", "", ""));
        assertEquals(DeviceCapabilityModel.SocVendor.EXYNOS,
                DeviceCapabilityModel.classifySocVendor("Samsung", "s5e8835", "exynos1380", "", ""));
        assertEquals(DeviceCapabilityModel.SocVendor.TENSOR,
                DeviceCapabilityModel.classifySocVendor("Google", "Tensor G3", "zuma", "", ""));
        assertEquals(DeviceCapabilityModel.SocVendor.UNISOC,
                DeviceCapabilityModel.classifySocVendor("Unisoc", "UMS9230", "ums9230", "", ""));
        assertEquals(DeviceCapabilityModel.SocVendor.OTHER,
                DeviceCapabilityModel.classifySocVendor("UnknownVendor", "XYZ99", "", "", ""));
    }

    @Test
    public void classifiesKernelMemTotalIntoPracticalTiers() {
        assertEquals(DeviceCapabilityModel.MemoryTier.UNKNOWN, DeviceCapabilityModel.classifyMemoryTier(0L));
        assertEquals(DeviceCapabilityModel.MemoryTier.TIER_2GB,
                DeviceCapabilityModel.classifyMemoryTier((long) (1.85 * GIB)));
        // SM6450 I2219 (4 GB nominal) reports ~3.39 GiB usable.
        assertEquals(DeviceCapabilityModel.MemoryTier.TIER_3_4GB,
                DeviceCapabilityModel.classifyMemoryTier(3_635_027_968L));
        assertEquals(DeviceCapabilityModel.MemoryTier.TIER_6GB,
                DeviceCapabilityModel.classifyMemoryTier((long) (5.6 * GIB)));
        assertEquals(DeviceCapabilityModel.MemoryTier.TIER_8GB_PLUS,
                DeviceCapabilityModel.classifyMemoryTier((long) (7.4 * GIB)));
    }

    @Test
    public void deduplicatesOmxAndCodec2AliasesAndRejectsSoftwareCodecs() {
        List<DeviceCapabilityModel.CodecEntry> raw = Arrays.asList(
                new DeviceCapabilityModel.CodecEntry(
                        "c2.android.avc.decoder", "c2.android.avc.decoder", "video/avc", "h264",
                        false, false, false, true, false, 1920, 1080, 60.0, 16, false, false, "yuv420_flex"),
                new DeviceCapabilityModel.CodecEntry(
                        "c2.google.hevc.decoder", "c2.google.hevc.decoder", "video/hevc", "hevc",
                        false, false, true, false, false, 1920, 1080, 60.0, 16, false, false, "yuv420_flex"),
                new DeviceCapabilityModel.CodecEntry(
                        "c2.qti.avc.decoder", "c2.qti.avc.decoder", "video/avc", "h264",
                        false, false, true, false, true, 3840, 2160, 60.0, 16, false, false, "nv12,surface"),
                new DeviceCapabilityModel.CodecEntry(
                        "c2.qti.avc.decoder.alias", "c2.qti.avc.decoder", "video/avc", "h264",
                        false, true, true, false, true, 4096, 2160, 120.0, 16, false, false, "nv12,surface"),
                new DeviceCapabilityModel.CodecEntry(
                        "OMX.qcom.video.decoder.avc", "OMX.qcom.video.decoder.avc", "video/avc", "h264",
                        false, false, true, false, true, 3840, 2160, 60.0, 16, false, false, "nv12"),
                // Older OMX-only codec with no Codec2 equivalent should be retained.
                new DeviceCapabilityModel.CodecEntry(
                        "OMX.Exynos.vp9.dec", "OMX.Exynos.vp9.dec", "video/x-vnd.on2.vp9", "vp9",
                        false, false, true, false, true, 3840, 2160, 60.0, 8, true, true, "nv12")
        );

        List<DeviceCapabilityModel.CodecEntry> deduped = DeviceCapabilityModel.deduplicateCodecs(raw);
        assertEquals(2, deduped.size());
        assertEquals("c2.qti.avc.decoder", deduped.get(0).name);
        assertEquals(4096, deduped.get(0).maxWidth);
        assertEquals(120.0, deduped.get(0).maxFrameRate, 0.01);
        assertEquals("omx.exynos.vp9.dec", deduped.get(1).name);
        assertTrue(deduped.get(1).supports10Bit);
        assertTrue(deduped.get(1).supportsHdr10);
    }

    @Test
    public void parsesCpuFlagsAndPossibleCpuCount() {
        String cpuInfo = "processor\t: 0\nFeatures\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 asimdhp asimddp\n";
        String flags = DeviceCapabilityModel.buildCpuFlagsSummary(cpuInfo);
        assertTrue(flags.contains("asimd"));
        assertTrue(flags.contains("asimddp"));
        assertTrue(DeviceCapabilityModel.hasNeonOrAsimd("arm64-v8a", flags));
        assertEquals(8, DeviceCapabilityModel.parsePossibleCpuCount("0-7\n"));
        assertEquals(6, DeviceCapabilityModel.parsePossibleCpuCount("0-3,6-7"));
        assertEquals(0, DeviceCapabilityModel.parsePossibleCpuCount(""));
    }

    @Test
    public void fingerprintChangesOnOsSocRuntimeOrConfigUpdate() {
        String base = DeviceCapabilityModel.buildCapabilityFingerprint(
                1, "vivo", "I2219", "fp1", 36, "2026-07-01", "QTI", "SM6450",
                "sha256:aaa", "sha256:bbb", "sha256:ccc", "cfg1");
        assertTrue(base.startsWith("capv1:"));
        assertEquals(base, DeviceCapabilityModel.buildCapabilityFingerprint(
                1, "vivo", "I2219", "fp1", 36, "2026-07-01", "QTI", "SM6450",
                "sha256:aaa", "sha256:bbb", "sha256:ccc", "cfg1"));
        assertNotEquals(base, DeviceCapabilityModel.buildCapabilityFingerprint(
                1, "vivo", "I2219", "fp2", 36, "2026-07-01", "QTI", "SM6450",
                "sha256:aaa", "sha256:bbb", "sha256:ccc", "cfg1"));
        assertNotEquals(base, DeviceCapabilityModel.buildCapabilityFingerprint(
                1, "vivo", "I2219", "fp1", 36, "2026-08-01", "QTI", "SM6450",
                "sha256:aaa", "sha256:bbb", "sha256:ccc", "cfg1"));
        assertNotEquals(base, DeviceCapabilityModel.buildCapabilityFingerprint(
                1, "vivo", "I2219", "fp1", 36, "2026-07-01", "QTI", "SM6450",
                "sha256:ddd", "sha256:bbb", "sha256:ccc", "cfg1"));
        assertNotEquals(base, DeviceCapabilityModel.buildCapabilityFingerprint(
                2, "vivo", "I2219", "fp1", 36, "2026-07-01", "QTI", "SM6450",
                "sha256:aaa", "sha256:bbb", "sha256:ccc", "cfg1"));
    }

    @Test
    public void detectsSoftwareCodecFallbackPrefixes() {
        assertTrue(DeviceCapabilityModel.isSoftwareCodecName("c2.android.avc.decoder"));
        assertTrue(DeviceCapabilityModel.isSoftwareCodecName("c2.google.hevc.decoder"));
        assertTrue(DeviceCapabilityModel.isSoftwareCodecName("OMX.google.h264.decoder"));
        assertTrue(DeviceCapabilityModel.isSoftwareCodecName("OMX.ffmpeg.vp9.decoder"));
        assertFalse(DeviceCapabilityModel.isSoftwareCodecName("c2.qti.avc.decoder"));
        assertFalse(DeviceCapabilityModel.isSoftwareCodecName("c2.mtk.hevc.encoder"));
        assertEquals("c2.qti.avc.encoder",
                HardwareAccelerationPolicy.extractMediaCodecComponentName(
                        "[h264_mediacodec @ 0x1] MediaCodec started successfully: codec = c2.qti.avc.encoder, ret = 0"));
        assertTrue(HardwareAccelerationPolicy.mentionsSoftwareMediaCodecFallback("codec = c2.google.avc.decoder"));
    }
}
