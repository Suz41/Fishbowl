package com.fishbowl.app.diagnostics;

import com.fishbowl.app.core.NativeRuntimeEnvironment;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.io.File;
import java.util.HashMap;
import java.util.Map;
import static org.junit.Assert.*;

public class DiagnosticFeaturesTest {
    @Test public void environmentPrefersBundledFfmpegAndDeduplicates() {
        File prefix = new File("/data/fishbowl/usr");
        String actual = NativeRuntimeEnvironment.libraryPath(prefix, ":/system/lib64:/data/fishbowl/usr/lib:", true);
        assertEquals("/data/fishbowl/usr/opt/jellyfin/lib:/data/fishbowl/usr/lib:/system/lib64", actual);
        Map<String, String> env = new HashMap<>();
        NativeRuntimeEnvironment.apply(env, prefix, false);
        assertEquals("/data/fishbowl/usr/lib:/data/fishbowl/usr/opt/jellyfin/lib", env.get("LD_LIBRARY_PATH"));
    }

    @Test public void statParsingHandlesSpacesAndParentheses() {
        String[] fields = new String[20];
        java.util.Arrays.fill(fields, "0");
        fields[0] = "S";
        fields[11] = "150";
        fields[12] = "50";
        fields[19] = "12345";
        assertArrayEquals(new long[]{200, 12345},
                PerformanceSampler.parseProcStat("123 (a strange ) name) " + String.join(" ", fields)));
        assertEquals(200.0, PerformanceSampler.cpuPercent(200, 100, 1000), 0.001);
        assertNull(PerformanceSampler.cpuPercent(-1, 100, 1000));
        assertNull(PerformanceSampler.cpuPercent(200, 100, 0));
    }

    @Test public void parsesFinalFfmpegProgressAndFailure() {
        String progress = "frame=0\nfps=0.0\nspeed=N/A\nframe=90\nfps=50.2\nspeed=1.64x\nbench: maxrss=411340KiB";
        assertEquals(90.0, BenchmarkRunner.lastNumber(progress, "frame"), 0.01);
        assertEquals(1.64, BenchmarkRunner.lastNumber(progress, "speed"), 0.001);
        assertEquals(411340.0, BenchmarkRunner.lastNumber(progress, "maxrss"), 0.01);
        assertNull(BenchmarkRunner.lastNumber("speed=N/A", "speed"));
        assertEquals("permission_denied", BenchmarkRunner.failureCategory("Permission denied"));
        assertEquals("encoder_not_built", BenchmarkRunner.failureCategory("Unknown encoder 'h264_mediacodec'"));
    }

    @Test public void decoderTestSelectsExplicitInputDecoderAndMain10Fixture() {
        File fixture = new File("/tmp/fixture.mp4");
        java.util.List<String> args = BenchmarkRunner.decoderArguments("hevc_mediacodec", fixture);
        assertTrue(args.indexOf("-c:v") < args.indexOf("-i"));
        assertEquals("hevc_mediacodec", args.get(args.indexOf("-c:v") + 1));
        assertEquals(fixture.getAbsolutePath(), args.get(args.indexOf("-i") + 1));
        assertTrue(args.contains("-xerror"));
        assertTrue(BenchmarkRunner.fixtureArguments("hevc", fixture).contains("yuv420p10le"));
        assertTrue(BenchmarkRunner.fixtureArguments("hevc", fixture).contains("main10"));
        assertTrue(BenchmarkRunner.fixtureArguments("h264", fixture).contains("yuv420p"));
        assertEquals("decoder_not_built", BenchmarkRunner.failureCategory("Unknown decoder 'hevc_mediacodec'"));
        assertEquals("decoder_initialization_failed", BenchmarkRunner.failureCategory("can't configure decoder"));
        assertTrue(NativeDecodeProbe.complete(48, 48, true));
        assertFalse(NativeDecodeProbe.complete(47, 48, true));
        assertFalse(NativeDecodeProbe.complete(48, 48, false));
        assertFalse(NativeDecodeProbe.complete(49, 48, true));
    }

    @Test public void ringsPreserveNewestRecords() throws Exception {
        JSONArray old = new JSONArray();
        old.put(new JSONObject().put("n", 1));
        old.put(new JSONObject().put("n", 2));
        JSONArray result = DiagnosticHistory.appendBounded(old, new JSONObject().put("n", 3), 2);
        assertEquals(2, result.length());
        assertEquals(2, result.getJSONObject(0).getInt("n"));
        assertEquals(3, result.getJSONObject(1).getInt("n"));
        assertEquals("low_memory", DiagnosticHistory.exitReason(3));
        assertEquals("signaled", DiagnosticHistory.exitReason(2));
    }

    @Test public void exportEscapesAndFlattens() throws Exception {
        JSONArray rows = new JSONArray();
        rows.put(new JSONObject().put("name", "=1+1").put("app", new JSONObject().put("pssKiB", 123)));
        rows.put(new JSONObject().put("name", "a,\"b").put("app", new JSONObject().put("pssKiB", JSONObject.NULL)));
        String csv = DiagnosticExport.csv(rows);
        assertTrue(csv.contains("\"app.pssKiB\""));
        assertTrue(csv.contains("\"'=1+1\""));
        assertTrue(csv.contains("\"a,\"\"b\""));
        assertTrue(csv.contains("\"123\""));
    }
}
