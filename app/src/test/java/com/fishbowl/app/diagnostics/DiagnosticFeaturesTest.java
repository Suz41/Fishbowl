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
        String ffmpegLib = new File(prefix, "opt/jellyfin/lib").getAbsolutePath();
        String genericLib = new File(prefix, "lib").getAbsolutePath();
        String duplicate = genericLib.indexOf(':') < 0 ? genericLib : "/system/lib64";
        String actual = NativeRuntimeEnvironment.libraryPath(prefix, ":/system/lib64:" + duplicate + ":", true);
        assertEquals(ffmpegLib + ":" + genericLib + ":/system/lib64", actual);
        Map<String, String> env = new HashMap<>();
        NativeRuntimeEnvironment.apply(env, prefix, false);
        assertEquals(genericLib + ":" + ffmpegLib, env.get("LD_LIBRARY_PATH"));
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

    @Test public void parsesVmstatDeltasAndHandlesCounterReset() {
        java.util.List<String> firstLines = java.util.Arrays.asList(
                "pswpin 100", "pswpout 200", "pgmajfault 300", "compact_stall 40", "compact_fail 10", "ignored 99");
        java.util.List<String> secondLines = java.util.Arrays.asList(
                "pswpin 145", "pswpout 260", "pgmajfault 315", "compact_stall 42", "compact_fail 5");
        java.util.Map<String, Long> first = PerformanceSampler.parseVmstat(firstLines);
        java.util.Map<String, Long> second = PerformanceSampler.parseVmstat(secondLines);
        assertNull(PerformanceSampler.counterDelta(null, first, "pswpin"));
        assertEquals(Long.valueOf(45L), PerformanceSampler.counterDelta(first, second, "pswpin"));
        assertEquals(Long.valueOf(60L), PerformanceSampler.counterDelta(first, second, "pswpout"));
        assertEquals(Long.valueOf(15L), PerformanceSampler.counterDelta(first, second, "pgmajfault"));
        assertEquals(Long.valueOf(2L), PerformanceSampler.counterDelta(first, second, "compact_stall"));
        assertNull(PerformanceSampler.counterDelta(first, second, "compact_fail"));
    }

    @Test public void supportsVp9Av1DecodeAndNativeEncodeChecks() {
        File webm = new File("/tmp/fixture.webm");
        File mp4 = new File("/tmp/fixture.mp4");
        java.util.List<String> vp9Args = BenchmarkRunner.fixtureArguments("vp9", webm);
        assertTrue(vp9Args.contains("libvpx-vp9"));
        assertTrue(vp9Args.contains("webm"));
        java.util.List<String> av1Args = BenchmarkRunner.fixtureArguments("av1", mp4);
        assertTrue(av1Args.contains("libsvtav1"));
        assertEquals("libdav1d", BenchmarkRunner.softwareDecoderForCodec("av1"));
        assertEquals("video/x-vnd.on2.vp9", BenchmarkRunner.mimeForCodec("vp9"));
        assertEquals("video/av01", BenchmarkRunner.mimeForCodec("av1"));
        assertTrue(NativeEncodeProbe.complete(48, 102400L, true));
        assertFalse(NativeEncodeProbe.complete(0, 102400L, true));
        assertFalse(NativeEncodeProbe.complete(48, 0L, true));
        assertFalse(NativeEncodeProbe.complete(48, 102400L, false));
    }

    @Test public void comparesLatestAndPreviousBenchmarks() throws Exception {
        JSONArray rows = new JSONArray();
        rows.put(new JSONObject().put("type", "synthetic_encode").put("encoder", "libx264")
                .put("status", "completed").put("speedX", 1.20).put("peakRssKiB", 300000));
        rows.put(new JSONObject().put("type", "codec_inventory").put("status", "completed"));
        rows.put(new JSONObject().put("type", "synthetic_encode").put("encoder", "libx264")
                .put("status", "completed").put("speedX", 1.55).put("peakRssKiB", 280000));
        String delta = DiagnosticHistory.compareLatestBenchmarks(rows);
        assertTrue(delta.contains("1.55x vs 1.20x (+0.35x)"));
        assertTrue(delta.contains("RSS -20000 KiB"));
    }

    @Test public void computesPlaybackVerdictsAndReports() {
        assertEquals("Smooth", PlaybackReportTracker.computeVerdict(0, 0, false, false));
        assertEquals("Warm", PlaybackReportTracker.computeVerdict(2, 0, false, false));
        assertEquals("Warm", PlaybackReportTracker.computeVerdict(1, 1, false, false));
        assertEquals("Stalled", PlaybackReportTracker.computeVerdict(1, 2, false, false));
        assertEquals("Throttled", PlaybackReportTracker.computeVerdict(3, 0, false, false));
        assertEquals("Throttled", PlaybackReportTracker.computeVerdict(0, 0, false, true));
        assertEquals("Interrupted", PlaybackReportTracker.computeVerdict(0, 0, true, false));
    }

    @Test public void computesUnpluggedBatteryDrainRate() throws Exception {
        JSONArray rows = new JSONArray();
        long t0 = 1_000_000L;
        for (int i = 0; i <= 6; i++) {
            JSONObject dev = new JSONObject().put("plugged", false).put("batteryPercent", 80.0 - i * 0.5);
            rows.put(new JSONObject().put("timeMs", t0 + i * 60_000L).put("device", dev));
        }
        Double rate = DiagnosticHistory.computeUnpluggedDrainPerHour(rows);
        assertNotNull(rate);
        assertEquals(30.0, rate, 0.1);
        JSONArray tooShort = new JSONArray();
        tooShort.put(rows.get(0));
        tooShort.put(rows.get(1));
        assertNull(DiagnosticHistory.computeUnpluggedDrainPerHour(tooShort));
    }

    @Test public void buildsComparisonReportAcrossStartupModesAndCodecs() throws Exception {
        JSONArray events = new JSONArray()
                .put(new JSONObject().put("type", "startup_http_ready").put("totalMs", 12000))
                .put(new JSONObject().put("type", "startup_http_ready").put("totalMs", 9500))
                .put(new JSONObject().put("type", "library_scan_completed").put("durationSeconds", 14))
                .put(new JSONObject().put("type", "library_scan_completed").put("durationSeconds", 10));
        JSONArray reports = new JSONArray()
                .put(new JSONObject().put("overallMode", "Direct Play").put("stallEvents", 0)
                        .put("combinedPssPeakKiB", 102400).put("batteryTempPeakC", 34.0))
                .put(new JSONObject().put("overallMode", "Transcoding").put("stallEvents", 2)
                        .put("combinedPssPeakKiB", 307200).put("batteryTempPeakC", 40.0));
        JSONArray benchmarks = new JSONArray()
                .put(new JSONObject().put("backend", "software").put("sourceCodec", "hevc")
                        .put("status", "completed").put("speedX", 1.25))
                .put(new JSONObject().put("backend", "android_mediacodec").put("sourceCodec", "hevc")
                        .put("status", "completed").put("speedX", 3.75));
        String out = DiagnosticHistory.buildComparisons(events, new JSONArray(), benchmarks, reports);
        assertTrue(out.contains("Startup HTTP: 9.50s vs 12.00s (-2.50s)"));
        assertTrue(out.contains("Library scan: 10s vs 14s (-4s)"));
        assertTrue(out.contains("Direct Play/Stream (1): avg stalls 0.0"));
        assertTrue(out.contains("Transcoding (1): avg stalls 2.0"));
        assertTrue(out.contains("Decode HEVC native probe vs FFmpeg SW: 3.75x vs 1.25x (3.00x faster)"));
        assertEquals("Decode HEVC native probe vs FFmpeg SW: 0.22x vs 1.00x (4.55x slower; ratio 0.22x)",
                DiagnosticHistory.formatHwVsSwComparison("hevc", 0.22, 1.00));
        assertFalse(DiagnosticHistory.formatHwVsSwComparison("hevc", 0.22, 1.00).contains("faster"));
        assertTrue(DiagnosticHistory.formatHwVsSwComparison("vp9", 2.00, 2.01).contains("equal ~1.00x"));
    }

    @Test public void parsesShortLivedDirectStreamAudioTranscodeAndLogIssues() {
        String headerJson = "{\"MediaStreams\":["
                + "{\"Codec\":\"hevc\",\"Type\":1,\"Index\":0,\"Path\":\"/secret/movie.mkv\"},"
                + "{\"Codec\":\"eac3\",\"Type\":0,\"Index\":1,\"Title\":\"Secret Hindi\"},"
                + "{\"Codec\":\"aac\",\"Type\":0,\"Index\":2}]}";
        String cmd = "/data/user/0/com.fishbowl.app/files/usr/opt/jellyfin/bin/ffmpeg "
                + "-analyzeduration 200M -i file:\"/secret/movie.mkv\" -map 0:0 -map 0:1 -map -0:s "
                + "-codec:v:0 copy -tag:v:0 hvc1 -codec:a:0 ac3 -ac 6 -ab 640000 "
                + "-f hls -hls_time 6 -y \"/cache/out.m3u8\"";
        String head = headerJson + "\n\n" + cmd + "\n";
        String tail = "frame= 974 fps=243 speed=3.74x\n\n[q] command received. Exiting.\n"
                + "frame= 1095 fps=238 q=-1.0 Lsize=N/A time=00:00:20.02 bitrate=N/A speed=4.35x\n";

        JSONObject parsed = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.DirectStream-2026-12-23_15-12-38_deadbeef_10bed5d3.log", 123456L, 54227L, head, tail);
        assertNotNull(parsed);
        assertEquals("audio_only_transcode", parsed.optString("jobClass"));
        assertEquals("graceful_stop_unconfirmed", parsed.optString("exitStatus"));
        assertFalse(parsed.optBoolean("playbackConfirmed"));
        assertEquals("hevc", parsed.optString("sourceVideoCodec"));
        assertEquals("eac3", parsed.optString("sourceAudioCodec"));
        assertEquals("copy", parsed.optString("vcodec"));
        assertEquals("ac3", parsed.optString("acodec"));
        assertEquals("6", parsed.optString("audioChannels"));
        assertEquals("640k", parsed.optString("audioBitrate"));
        assertEquals("6", parsed.optString("hlsTimeSec"));
        assertEquals(4.35, parsed.optDouble("speedX"), 0.001);
        assertFalse(parsed.toString().contains("movie.mkv"));
        assertFalse(parsed.toString().contains("Secret Hindi"));

        String line = DiagnosticHistory.formatFfmpegJobLine(parsed);
        assertTrue(line.contains("audio_only_transcode"));
        assertTrue(line.contains("eac3->ac3 6ch 640k"));
        assertTrue(line.contains("graceful_stop_unconfirmed"));

        assertEquals("video_transcode", TranscodeLogTracker.classifyJob("libx264", "aac", false));
        assertEquals("container_remux", TranscodeLogTracker.classifyJob("copy", "copy", false));
        assertEquals("failed_or_abandoned", TranscodeLogTracker.classifyJob("copy", "ac3", true));

        String serverLog = "[ERR] Trakt.Api.TraktApi: Exception handled in PostToTrakt\n"
                + "System.Net.Http.HttpRequestException: Response status code does not indicate success: 422 (Unprocessable Entity).\n"
                + "[ERR] Other.Service: 422 (Unprocessable Entity)\n"
                + "[WRN] ManagedFileSystem: Directory does not exist: \"/system/fonts/Roboto-Regular.ttf\"\n"
                + "[ERR] Trakt.ServerMediator: Exception occurred while sending a playback status update\n"
                + "Response status code does not indicate success: 422 (Unprocessable Entity).\n";
        assertEquals(2, TranscodeLogTracker.countTrakt422Errors(serverLog));
        assertEquals(1, TranscodeLogTracker.countFontDirWarnings(serverLog));
        assertFalse(TranscodeLogTracker.shouldRescanFile("log_20261223.log:100:5000", "log_20261223.log", 100L, 5000L));
        assertTrue(TranscodeLogTracker.shouldRescanFile("log_20261223.log:100:5000", "log_20261223.log", 120L, 5000L));
        assertTrue(TranscodeLogTracker.shouldRescanFile("log_20261223.log:100:5000", "log_20261224.log", 100L, 5000L));
    }

    @Test public void detectsSeekJumpsAndSummarizesMultipleStartsAndStops() throws Exception {
        assertEquals(120, PlaybackReportTracker.detectSeekJumpSeconds(100_000_000L, 1_300_000_000L, false, false));
        assertEquals(-60, PlaybackReportTracker.detectSeekJumpSeconds(1_300_000_000L, 700_000_000L, false, false));
        assertEquals(0, PlaybackReportTracker.detectSeekJumpSeconds(100_000_000L, 150_000_000L, false, false));
        assertEquals(0, PlaybackReportTracker.detectSeekJumpSeconds(100_000_000L, 1_300_000_000L, true, false));
        JSONArray events = new JSONArray()
                .put(new JSONObject().put("type", "startup_http_ready").put("totalMs", 8000).put("fastPath", true).put("appInForeground", true))
                .put(new JSONObject().put("type", "startup_http_ready").put("totalMs", 10000).put("fastPath", false).put("appInForeground", false))
                .put(new JSONObject().put("type", "startup_http_ready").put("totalMs", 12000).put("fastPath", false).put("appInForeground", false))
                .put(new JSONObject().put("type", "jellyfin_stop_requested").put("durationMs", 1500).put("portReleased", true));
        String stats = DiagnosticHistory.buildStartupAndShutdownStats(events);
        assertTrue(stats.contains("Starts (3): min 8.00s · med 10.00s · max 12.00s"));
        assertTrue(stats.contains("FG 1 / BG 2"));
        assertTrue(stats.contains("fast 8.00s (1)"));
        assertTrue(stats.contains("full 11.00s (2)"));
        assertTrue(stats.contains("avg 1.50s (last 1.50s) · port released"));
    }
}
