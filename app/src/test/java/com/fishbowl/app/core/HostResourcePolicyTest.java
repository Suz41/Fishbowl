package com.fishbowl.app.core;

import org.junit.Test;
import static org.junit.Assert.*;

public class HostResourcePolicyTest {
    private static final long MIB = 1024L * 1024L;

    @Test public void recognizesPressureWithoutTreatingUnknownRamAsLow() {
        assertNull(HostResourcePolicy.pressureReason(-1, 0, 0, false));
        assertNull(HostResourcePolicy.pressureReason(1, 4096 * MIB, 256 * MIB, false));
        assertEquals("low_memory", HostResourcePolicy.pressureReason(0, 4096 * MIB, 255 * MIB, false));
        assertEquals("low_memory", HostResourcePolicy.pressureReason(-1, 0, 0, true));
        assertEquals("thermal_moderate_or_higher", HostResourcePolicy.pressureReason(2, 4096 * MIB, 512 * MIB, false));
    }

    @Test public void onlyRecentConfirmedFullScansPermitQuickAppOpen() {
        long full = 100_000;
        assertTrue(HostResourcePolicy.useQuickAppOpenScan("app_open", false, full, full + 1_799_999));
        assertFalse(HostResourcePolicy.useQuickAppOpenScan("app_open", false, full, full + 1_800_000));
        assertFalse(HostResourcePolicy.useQuickAppOpenScan("app_open", true, full, full));
        assertFalse(HostResourcePolicy.useQuickAppOpenScan("app_open", false, -1, full));
        assertFalse(HostResourcePolicy.useQuickAppOpenScan("app_open", false, full, full - 1));
        for (String reason : new String[]{"manual", "server_start", "drive_returned", "drive_recheck"})
            assertFalse(HostResourcePolicy.useQuickAppOpenScan(reason, false, full, full));
    }

    @Test public void preservesImportantQueuedScans() {
        assertEquals("server_start", HostResourcePolicy.mergeScanReason("server_start", "app_open"));
        assertEquals("drive_returned", HostResourcePolicy.mergeScanReason("server_start", "drive_returned"));
        assertEquals("drive_returned", HostResourcePolicy.mergeScanReason("drive_returned", "drive_recheck"));
        assertEquals("drive_recheck", HostResourcePolicy.mergeScanReason("drive_recheck", "app_open"));
        assertEquals("app_open", HostResourcePolicy.mergeScanReason(null, "app_open"));
    }

    @Test public void artworkSamplingRespectsPixelAndEdgeLimits() {
        assertEquals(1, HostResourcePolicy.artworkSampleSize(180, 270, 180, 270));
        assertEquals(4, HostResourcePolicy.artworkSampleSize(720, 1080, 180, 270));
        for (int[] dims : new int[][]{{20000, 5}, {5, 20000}, {8000, 8000}, {Integer.MAX_VALUE, Integer.MAX_VALUE}}) {
            int sample = HostResourcePolicy.artworkSampleSize(dims[0], dims[1], 2048, 2048);
            assertTrue(sample > 0 && (sample & (sample - 1)) == 0);
            long w = (dims[0] + (long) sample - 1) / sample;
            long h = (dims[1] + (long) sample - 1) / sample;
            assertTrue(w * h <= 2 * MIB);
            assertTrue(Math.max(w, h) <= 4096);
        }
    }

    @Test public void logBufferCapsLinesBytesAndIndividualEntries() {
        BoundedLogBuffer buffer = new BoundedLogBuffer(3, 12, 5);
        buffer.add("one");
        buffer.add("two");
        buffer.add("three");
        assertEquals("two\nthree\n", buffer.tail(100));
        buffer.add("oversized");
        assertEquals("three\novers\n", buffer.tail(3));
        assertEquals("overs\n", buffer.tail(1));
        assertEquals("", buffer.tail(0));
        assertEquals(12, buffer.charCount());
        buffer.clear();
        for (int i = 0; i < 10_000; i++) buffer.add("x");
        assertEquals(3, buffer.size());
        assertEquals("x\nx\nx\n", buffer.tail(100));
        buffer.clear();
        assertEquals(0, buffer.charCount());
    }

    @Test public void recommendsSafeSoftwareThreadsAndAdvisory() {
        assertEquals(2, HostResourcePolicy.recommendedSoftwareThreads(8, 3, 4096 * MIB, 1024 * MIB, false));
        assertEquals(2, HostResourcePolicy.recommendedSoftwareThreads(8, 0, 4096 * MIB, 256 * MIB, false));
        assertEquals(2, HostResourcePolicy.recommendedSoftwareThreads(8, 0, 4096 * MIB, 1024 * MIB, true));
        assertEquals(4, HostResourcePolicy.recommendedSoftwareThreads(8, 2, 4096 * MIB, 1024 * MIB, false));
        assertEquals(4, HostResourcePolicy.recommendedSoftwareThreads(8, 0, 8192 * MIB, 4096 * MIB, false));
        assertEquals(1, HostResourcePolicy.recommendedSoftwareThreads(1, 3, 2048 * MIB, 128 * MIB, true));
        assertTrue(HostResourcePolicy.transcodeAdvisory(8, 3, 4096 * MIB, 1024 * MIB, false).contains("Constrained"));
        assertTrue(HostResourcePolicy.transcodeAdvisory(8, 2, 4096 * MIB, 1024 * MIB, false).contains("Moderate"));
        assertTrue(HostResourcePolicy.transcodeAdvisory(8, 0, 8192 * MIB, 4096 * MIB, false).contains("Normal"));
    }

    @Test public void correlatesSwapWithRamWithoutPanickingOnLowSwapAlone() {
        long swapTotal = 2097148L;
        // Abundant RAM + tiny SwapFree stays NORMAL.
        assertEquals(HostResourcePolicy.PressureLevel.NORMAL,
                HostResourcePolicy.classifyPressure(1, 8192 * MIB, 2048 * MIB, false, swapTotal, 10 * 1024L, false));
        // Constrained RAM + low SwapFree escalates to CONSTRAINED/CRITICAL.
        assertEquals(HostResourcePolicy.PressureLevel.CONSTRAINED,
                HostResourcePolicy.classifyPressure(1, 3500 * MIB, 500 * MIB, false, swapTotal, 96 * 1024L, false));
        assertEquals(HostResourcePolicy.PressureLevel.CRITICAL,
                HostResourcePolicy.classifyPressure(1, 3500 * MIB, 400 * MIB, false, swapTotal, 32 * 1024L, false));
        assertEquals("correlated_ram_swap_pressure",
                HostResourcePolicy.pressureReason(1, 3500 * MIB, 500 * MIB, false, swapTotal, 96 * 1024L, false));
    }

    @Test public void hysteresisEscalatesImmediatelyAndDeescalatesAfterHold() {
        long t0 = 100_000L;
        assertEquals(HostResourcePolicy.PressureLevel.CRITICAL,
                HostResourcePolicy.applyHysteresis(
                        HostResourcePolicy.PressureLevel.NORMAL,
                        HostResourcePolicy.PressureLevel.CRITICAL, t0, t0 + 100L, 60_000L));
        assertEquals(HostResourcePolicy.PressureLevel.CONSTRAINED,
                HostResourcePolicy.applyHysteresis(
                        HostResourcePolicy.PressureLevel.CONSTRAINED,
                        HostResourcePolicy.PressureLevel.NORMAL, t0, t0 + 30_000L, 60_000L));
        assertEquals(HostResourcePolicy.PressureLevel.NORMAL,
                HostResourcePolicy.applyHysteresis(
                        HostResourcePolicy.PressureLevel.CONSTRAINED,
                        HostResourcePolicy.PressureLevel.NORMAL, t0, t0 + 60_000L, 60_000L));
    }

    @Test public void concurrentTranscodeCapsAdaptByMemoryTierAndPressure() {
        assertEquals(1, HostResourcePolicy.recommendedMaxConcurrentTranscodes(
                DeviceCapabilityModel.MemoryTier.TIER_2GB, HostResourcePolicy.PressureLevel.NORMAL, true));
        assertEquals(2, HostResourcePolicy.recommendedMaxConcurrentTranscodes(
                DeviceCapabilityModel.MemoryTier.TIER_3_4GB, HostResourcePolicy.PressureLevel.NORMAL, true));
        assertEquals(1, HostResourcePolicy.recommendedMaxConcurrentTranscodes(
                DeviceCapabilityModel.MemoryTier.TIER_3_4GB, HostResourcePolicy.PressureLevel.NORMAL, false));
        assertEquals(1, HostResourcePolicy.recommendedMaxConcurrentTranscodes(
                DeviceCapabilityModel.MemoryTier.TIER_3_4GB, HostResourcePolicy.PressureLevel.MODERATE, true));
        assertEquals(0, HostResourcePolicy.recommendedMaxConcurrentTranscodes(
                DeviceCapabilityModel.MemoryTier.TIER_3_4GB, HostResourcePolicy.PressureLevel.CONSTRAINED, false));
        assertEquals(0, HostResourcePolicy.recommendedMaxConcurrentTranscodes(
                DeviceCapabilityModel.MemoryTier.TIER_8GB_PLUS, HostResourcePolicy.PressureLevel.CRITICAL, true));
    }
}
