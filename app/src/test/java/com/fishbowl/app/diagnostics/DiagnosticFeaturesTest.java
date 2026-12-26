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

    @Test public void seedsPermanentBaselinesAndFormatsFirstVsLatest() throws Exception {
        JSONObject base = new JSONObject();
        JSONArray firstEvents = new JSONArray()
                .put(new JSONObject().put("type", "startup_http_ready").put("totalMs", 16000).put("timeMs", 1_700_000_000_000L))
                .put(new JSONObject().put("type", "library_scan_completed").put("durationSeconds", 12).put("timeMs", 1_700_000_000_000L))
                .put(new JSONObject().put("type", "splashscreen_post_scan").put("durationSeconds", 9).put("timeMs", 1_700_000_000_000L));
        JSONArray firstSamples = new JSONArray()
                .put(new JSONObject().put("sessionCount", 0).put("combinedPssKiB", 110 * 1024.0)
                        .put("combinedSwapPssKiB", 360 * 1024.0).put("healthLatencyMs", 40.0));
        assertTrue(DiagnosticHistory.seedBaselines(base, firstEvents, firstSamples, null, null));

        // Later faster events must NOT overwrite the locked first baselines.
        JSONArray newerEvents = new JSONArray()
                .put(new JSONObject().put("type", "startup_http_ready").put("totalMs", 7000).put("timeMs", 1_700_010_000_000L))
                .put(new JSONObject().put("type", "library_scan_completed").put("durationSeconds", 0).put("timeMs", 1_700_010_000_000L))
                .put(new JSONObject().put("type", "splashscreen_post_scan").put("durationSeconds", 0).put("timeMs", 1_700_010_000_000L));
        JSONArray newerSamples = new JSONArray()
                .put(new JSONObject().put("sessionCount", 0).put("combinedPssKiB", 60 * 1024.0)
                        .put("combinedSwapPssKiB", 300 * 1024.0).put("healthLatencyMs", 15.0));
        assertFalse(DiagnosticHistory.seedBaselines(base, newerEvents, newerSamples, null, null));
        assertEquals(16000, base.getJSONObject("firstStartupHttp").getInt("totalMs"));

        String diff = DiagnosticHistory.buildFirstVsLatestText(base, newerEvents, newerSamples, new JSONArray(), new JSONArray());
        assertTrue(diff.contains("Server Start (ready)"));
        assertTrue(diff.contains("9.00s faster"));
        assertTrue(diff.contains("Library Scan"));
        assertTrue(diff.contains("12s faster"));
        assertTrue(diff.contains("Splash Artwork Task"));
        assertTrue(diff.contains("9s faster"));
        assertTrue(diff.contains("110 MB lower"));
        assertTrue(diff.contains("25 ms faster"));
    }

    @Test public void installedRuntimeInfoParsesVersionsDynamically() throws Exception {
        assertEquals("8.1.3-Jellyfin (Fishbowl 8.1.3-2)",
                com.fishbowl.app.core.InstalledRuntimeInfo.parseFfmpegVersionLine(
                        "ffmpeg version 8.1.3-Jellyfin-Fishbowl-8.1.3-2 Copyright (c)"));
        assertEquals("8.1.3-Jellyfin",
                com.fishbowl.app.core.InstalledRuntimeInfo.parseFfmpegVersionFromLog(
                        "[INF] MediaEncoder: Found ffmpeg version \"8.1.3\""));

        File prefix = java.nio.file.Files.createTempDirectory("fb-runtime-info").toFile();
        try {
            File dotnetDir = new File(prefix, "lib/dotnet/shared/Microsoft.NETCore.App/10.0.16");
            File dotnetOld = new File(prefix, "lib/dotnet/shared/Microsoft.NETCore.App/10.0.12");
            assertTrue(dotnetDir.mkdirs() && dotnetOld.mkdirs());
            File libDir = new File(prefix, "lib");
            assertTrue(libDir.isDirectory());
            assertTrue(new File(libDir, "libsqlite3.so.3.55.0").createNewFile());
            assertTrue(new File(libDir, ".fishbowl-sqlite-3.55.0").createNewFile());
            assertTrue(new File(libDir, "libssl.so.4").createNewFile());

            assertEquals("10.0.16", com.fishbowl.app.core.InstalledRuntimeInfo.detectDotnetVersion(prefix));
            assertEquals("3.55.0 (verified)", com.fishbowl.app.core.InstalledRuntimeInfo.detectSqliteVersion(prefix));
            assertEquals("OpenSSL 3 (libssl.so.4)", com.fishbowl.app.core.InstalledRuntimeInfo.detectOpenSslLabel(prefix));
            assertTrue(new File(libDir, ".fishbowl-openssl-3.5.10").createNewFile());
            assertEquals("OpenSSL 3.5.10 (verified)", com.fishbowl.app.core.InstalledRuntimeInfo.detectOpenSslLabel(prefix));
        } finally {
            deleteRec(prefix);
        }
    }

    @Test public void buildsFfmpegMediaCodecVsSwComparisonsIncludingEncodeRss() throws Exception {
        JSONArray benchmarks = new JSONArray()
                .put(new JSONObject().put("backend", "software").put("sourceCodec", "h264")
                        .put("status", "completed").put("speedX", 30.40))
                .put(new JSONObject().put("backend", "ffmpeg_mediacodec").put("sourceCodec", "h264")
                        .put("status", "completed").put("speedX", 7.57))
                .put(new JSONObject().put("type", "synthetic_encode").put("encoder", "h264_mediacodec")
                        .put("status", "completed").put("speedX", 1.82).put("peakRssKiB", 171 * 1024.0))
                .put(new JSONObject().put("type", "synthetic_encode").put("encoder", "libx264")
                        .put("status", "completed").put("speedX", 4.72).put("peakRssKiB", 234 * 1024.0));
        String out = DiagnosticHistory.buildComparisons(new JSONArray(), new JSONArray(), benchmarks, new JSONArray());
        assertTrue(out.contains("Decode H264 FFmpeg MediaCodec vs FFmpeg SW: 7.57x vs 30.40x (4.02x slower; ratio 0.25x)"));
        assertTrue(out.contains("Encode H264 FFmpeg MediaCodec vs libx264: 1.82x vs 4.72x (2.59x slower; ratio 0.39x · RSS -63 MB)"));
    }

    @Test public void detectsFailedMediaCodecDecodeAndEncodeLogsForAutoFallback() {
        String decCmd = "/bin/ffmpeg -c:v h264_mediacodec -ndk_codec 1 -i file:\"/secret/a.mkv\" -codec:v:0 libx264 -f hls \"/cache/o.m3u8\"\n";
        JSONObject decFail = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-23_20-00-00_aa_bb.log", 1L, 100L, decCmd,
                "[h264_mediacodec @ 0x1] Failed to configure: -542398533\nConversion failed!\n");
        assertNotNull(decFail);
        assertEquals("h264_mediacodec", TranscodeLogTracker.detectFailedMediaCodec(decFail));

        String encCmd = "/bin/ffmpeg -i file:\"/secret/a.mkv\" -codec:v:0 hevc_mediacodec -ndk_codec 1 -f hls \"/cache/o.m3u8\"\n";
        JSONObject encFail = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-23_20-00-01_aa_bb.log", 2L, 100L, encCmd,
                "[hevc_mediacodec @ 0x2] Configure failed\n");
        assertNotNull(encFail);
        assertEquals("hevc_mediacodec", TranscodeLogTracker.detectFailedMediaCodec(encFail));

        JSONObject okJob = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-23_20-00-02_aa_bb.log", 3L, 100L, encCmd,
                "[q] command received. Exiting.\nframe=100 speed=1.4x\n");
        assertNotNull(okJob);
        assertEquals("", TranscodeLogTracker.detectFailedMediaCodec(okJob));
    }

    @Test public void detectsMediaCodecHlsNoSegmentsStallWithoutFalsePositives() {
        String head = "/data/user/0/com.fishbowl.app/files/usr/opt/jellyfin/bin/ffmpeg -c:v h264_mediacodec -ndk_codec 1 -i file:\"x.mkv\" -codec:v:0 h264_mediacodec -b:v 4000000 -f hls -hls_time 3 out.m3u8\n";
        String stalledTail = "[q] command received. Exiting.\n"
                + "[hls @ 0x1] Opening '/data/cache/abc0.ts' for writing\n"
                + "frame= 1032 fps= 34 q=-0.0 Lsize=N/A time=00:00:42.50 speed=1.39x\n";
        JSONObject stalled = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-24_20-59-29_abc_123.log", 1000L, 4096L, head, stalledTail);
        assertNotNull(stalled);
        assertEquals("error", stalled.optString("exitStatus"));
        assertEquals("mediacodec_hls_no_segments", stalled.optString("failureCategory"));
        assertEquals("h264_mediacodec", TranscodeLogTracker.detectFailedMediaCodec(stalled));

        // Healthy job that already opened segments before quit must NOT trigger fallback.
        String healthyTail = "[hls @ 0x1] Opening '/data/cache/abc120.ts' for writing\n"
                + "[q] command received. Exiting.\n"
                + "[hls @ 0x1] Opening '/data/cache/abc121.ts' for writing\n"
                + "frame= 8640 fps= 41 q=-0.0 Lsize=N/A time=00:06:00.00 speed=1.70x\n";
        JSONObject healthy = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-24_21-15-00_abc_124.log", 2000L, 8192L, head, healthyTail);
        assertNotNull(healthy);
        assertEquals("graceful_stop_unconfirmed", healthy.optString("exitStatus"));
        assertEquals("", TranscodeLogTracker.detectFailedMediaCodec(healthy));
        assertFalse(TranscodeLogTracker.shouldTriggerFallbackForLog(900L, 1000L));
        assertTrue(TranscodeLogTracker.shouldTriggerFallbackForLog(1000L, 1000L));
        assertTrue(TranscodeLogTracker.shouldTriggerFallbackForLog(1500L, 1000L));
        assertTrue(TranscodeLogTracker.shouldTriggerFallbackForLog(500L, 0L));
    }

    @Test public void recognizesFmp4Mp4AndM4sSegmentsScopedToJobWithoutFalseFallback() {
        String prefix = "/data/data/com.fishbowl.app/files/home/.cache/jellyfin/transcodes/6fd8f3b55d4a78874629569b64d8e044";
        String fmp4Head = "/data/user/0/com.fishbowl.app/files/usr/opt/jellyfin/bin/ffmpeg "
                + "-c:v h264_mediacodec -ndk_codec 1 -i file:\"/storage/Movies/sample.mp4\" "
                + "-codec:v:0 h264_mediacodec -b:v 4000000 -ndk_codec 1 -ndk_async 1 "
                + "-f hls -hls_time 3 -hls_segment_type fmp4 "
                + "-hls_fmp4_init_filename \"6fd8f3b55d4a78874629569b64d8e044-1.mp4\" "
                + "-hls_segment_filename \"" + prefix + "%d.mp4\" "
                + "-y \"" + prefix + ".m3u8\"\n";

        // Healthy 5-min fMP4 job: init (-1.mp4) excluded, media segments 93..97.mp4 counted.
        String fmp4HealthyTail = "[hls @ 0x1] Opening '" + prefix + "-1.mp4' for writing\n"
                + "[hls @ 0x1] Opening '" + prefix + "93.mp4' for writing\n"
                + "[hls @ 0x1] Opening '" + prefix + "97.mp4' for writing\n"
                + "[q] command received. Exiting.\n"
                + "frame= 7000 fps= 34 q=-0.0 Lsize=N/A time=00:04:51.16 speed=1.43x\n";
        JSONObject healthyFmp4 = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-25_13-36-28_abc_111.log", 5000L, 65536L, fmp4Head, fmp4HealthyTail);
        assertNotNull(healthyFmp4);
        assertEquals("graceful_stop_unconfirmed", healthyFmp4.optString("exitStatus"));
        assertEquals("", TranscodeLogTracker.detectFailedMediaCodec(healthyFmp4));
        assertEquals(2, healthyFmp4.optInt("openedSegmentsTail"));

        // Seek job starting at index 200: 208.mp4 counted before [q], no false fallback.
        String seekTail = "[hls @ 0x1] Opening '" + prefix + "208.mp4' for writing\n"
                + "[q] command received. Exiting.\n"
                + "frame= 911 fps= 34 q=-0.0 Lsize=N/A time=00:00:37.49 speed=1.39x\n";
        JSONObject healthySeek = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-25_13-39-52_abc_112.log", 5001L, 32768L, fmp4Head, seekTail);
        assertNotNull(healthySeek);
        assertEquals("graceful_stop_unconfirmed", healthySeek.optString("exitStatus"));
        assertEquals("", TranscodeLogTracker.detectFailedMediaCodec(healthySeek));

        // Genuine fMP4 stall: init (-1.mp4) and unrelated job segment before [q] MUST NOT mask 0 media segments!
        String otherJobPrefix = "/data/data/com.fishbowl.app/files/home/.cache/jellyfin/transcodes/other999";
        String stalledFmp4Tail = "[hls @ 0x1] Opening '" + prefix + "-1.mp4' for writing\n"
                + "[hls @ 0x1] Opening '" + otherJobPrefix + "5.mp4' for writing\n"
                + "[hls @ 0x1] Opening '" + prefix + "init.mp4' for writing\n"
                + "[hls @ 0x1] Opening '" + prefix + "_init.mp4' for writing\n"
                + "[q] command received. Exiting.\n"
                + "[hls @ 0x1] Opening '" + prefix + "0.mp4' for writing\n"
                + "frame= 420 fps= 34 q=-0.0 Lsize=N/A time=00:00:17.50 speed=1.39x\n";
        JSONObject stalledFmp4 = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-25_14-00-00_abc_113.log", 5002L, 8192L, fmp4Head, stalledFmp4Tail);
        assertNotNull(stalledFmp4);
        assertEquals("error", stalledFmp4.optString("exitStatus"));
        assertEquals("mediacodec_hls_no_segments", stalledFmp4.optString("failureCategory"));
        assertEquals("h264_mediacodec", TranscodeLogTracker.detectFailedMediaCodec(stalledFmp4));
        assertEquals(1, stalledFmp4.optInt("openedSegmentsTail"));

        // Cancellation (<240 frames) and normal termination (no [q]) must NOT trigger fallback.
        String cancelledTail = "[hls @ 0x1] Opening '" + prefix + "-1.mp4' for writing\n"
                + "[q] command received. Exiting.\nframe= 120 speed=1.40x\n";
        JSONObject cancelled = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-25_14-01-00_abc_114.log", 5003L, 4096L, fmp4Head, cancelledTail);
        assertEquals("", TranscodeLogTracker.detectFailedMediaCodec(cancelled));

        String normalEofTail = "[hls @ 0x1] Opening '" + prefix + "-1.mp4' for writing\n"
                + "frame= 500 speed=1.40x\n";
        JSONObject normalEof = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-25_14-02-00_abc_115.log", 5004L, 4096L, fmp4Head, normalEofTail);
        assertEquals("", TranscodeLogTracker.detectFailedMediaCodec(normalEof));

        // Preserve .ts and .m4s detection scoped to the job pattern.
        String m4sHead = "/bin/ffmpeg -i file:\"x.mkv\" -codec:v:0 hevc_mediacodec -f hls -hls_time 3 "
                + "-hls_segment_filename \"/cache/job_%03d.m4s\" -y \"/cache/job.m3u8\"\n";
        String m4sTail = "[hls @ 0x1] Opening '/cache/job_000.m4s' for writing\n"
                + "[hls @ 0x1] Opening '/cache/other_001.m4s' for writing\n"
                + "[q] command received. Exiting.\nframe= 400 speed=1.50x\n";
        JSONObject m4sOk = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-25_14-03-00_abc_116.log", 5005L, 4096L, m4sHead, m4sTail);
        assertEquals("graceful_stop_unconfirmed", m4sOk.optString("exitStatus"));
        assertEquals(1, m4sOk.optInt("openedSegmentsTail"));

        // Direct path helper assertions.
        assertTrue(TranscodeLogTracker.isMediaSegmentPath(prefix + "0.mp4", prefix, "6fd8f3b55d4a78874629569b64d8e044-1.mp4"));
        assertFalse(TranscodeLogTracker.isMediaSegmentPath(prefix + "-1.mp4", prefix, "6fd8f3b55d4a78874629569b64d8e044-1.mp4"));
        assertFalse(TranscodeLogTracker.isMediaSegmentPath(prefix + "0-init.mp4", prefix, ""));
        assertFalse(TranscodeLogTracker.isMediaSegmentPath("/storage/Movies/sample.mp4", prefix, ""));
        assertTrue(TranscodeLogTracker.isMediaSegmentPath("/cache/job_007.ts", "/cache/job_", ""));
        assertFalse(TranscodeLogTracker.isMediaSegmentPath("/cache/job_abc.ts", "/cache/job_", ""));

        // File-level verification: an early media segment pushed past the 16 KiB tail still prevents false fallback.
        try {
            File tmp = java.nio.file.Files.createTempFile("fb-hls-verify-", ".log").toFile();
            try {
                StringBuilder sb = new StringBuilder();
                sb.append(fmp4Head);
                sb.append("[hls @ 0x1] Opening '").append(prefix).append("0.mp4' for writing\n");
                for (int i = 0; i < 400; i++) {
                    sb.append("[aac @ 0x2] padding warning line number ").append(i).append(" xxxxxxxxxxxxxxxxxxxxxxxxxxxxxx\n");
                }
                sb.append("[q] command received. Exiting.\nframe= 600 speed=1.40x\n");
                java.nio.file.Files.write(tmp.toPath(), sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                TranscodeLogTracker.HlsJobScope scope = TranscodeLogTracker.extractHlsJobScope(fmp4Head.trim());
                assertTrue(TranscodeLogTracker.hasJobMediaSegmentBeforeQuitInFile(tmp, scope.segmentPrefix, scope.initFilename));
            } finally {
                tmp.delete();
            }
        } catch (Exception e) {
            fail("Unexpected temp file error: " + e.getMessage());
        }
    }

    @Test public void phase5StartupFilterExcludesInternalRestartDuplicatesAndFlagsAnomalies() throws Exception {
        JSONArray events = new JSONArray()
                .put(new JSONObject().put("type", "startup_http_ready").put("appPid", 100)
                        .put("launchGeneration", 2).put("totalMs", 9000).put("httpMsFromLaunch", 8500)
                        .put("startupKind", "cold").put("fastPath", false))
                .put(new JSONObject().put("type", "startup_http_ready").put("appPid", 100)
                        .put("launchGeneration", 2).put("totalMs", 9100).put("httpMsFromLaunch", 8600)
                        .put("startupKind", "cold").put("fastPath", false))
                .put(new JSONObject().put("type", "startup_http_ready").put("appPid", 100)
                        .put("launchGeneration", 8).put("totalMs", 10851).put("httpMsFromLaunch", 10537)
                        .put("startupKind", "warm").put("recovery", true).put("fastPath", false))
                .put(new JSONObject().put("type", "startup_core_complete").put("appPid", 100)
                        .put("launchGeneration", 2).put("msFromLaunch", 8800))
                .put(new JSONObject().put("type", "startup_core_complete").put("appPid", 100)
                        .put("launchGeneration", 8).put("msFromLaunch", 9895))
                // Exact SM6450 in-process restart duplicates (1552.16s and 1558.22s on generation 8)
                .put(new JSONObject().put("type", "startup_core_complete").put("appPid", 100)
                        .put("launchGeneration", 8).put("msFromLaunch", 1552155))
                .put(new JSONObject().put("type", "startup_core_complete").put("appPid", 100)
                        .put("launchGeneration", 8).put("msFromLaunch", 1558224))
                // Different appPid with same launchGeneration=2 MUST NOT be treated as duplicate
                .put(new JSONObject().put("type", "startup_core_complete").put("appPid", 200)
                        .put("launchGeneration", 2).put("msFromLaunch", 7500))
                // Non-duplicate anomaly (>120s) is flagged rather than silently dropped
                .put(new JSONObject().put("type", "startup_core_complete").put("appPid", 300)
                        .put("launchGeneration", 3).put("msFromLaunch", 240000));

        DiagnosticHistory.StartupCoreFilter filter = DiagnosticHistory.filterValidStartupCoreEvents(events);
        assertEquals(3, filter.validSeconds.size());
        assertEquals(2, filter.duplicateOrRestartCount);
        assertEquals(1, filter.anomalousCount);
        assertEquals(1558.224, filter.maxFlaggedSec, 0.01);

        String stats = DiagnosticHistory.buildStartupAndShutdownStats(events);
        assertTrue(stats.contains("Starts (2):"));
        assertTrue(stats.contains("Server Ready (n=2):"));
        assertTrue(stats.contains("Recovery   (n=1):"));
        assertTrue(stats.contains("Core Init  (n=3):"));
        assertTrue(stats.contains("2 duplicate/in-process Core Init"));
        assertTrue(stats.contains("1 anomalous Core Init (>120s/invalid)"));
        assertTrue(stats.contains("1558.22s excluded"));
        assertTrue(stats.contains("1 dup HTTP Ready"));
    }

    @Test public void phase5SamsungTvFfmpegSequenceCorrelatesAndDeduplicates() {
        // Reproduces real 15:27:53 pos=0 -> 15:28:00 -ss resume pair on same playlist 8d13ec...
        String playlist = "8d13ec053e3952f7ee45ca35ca1a36a8";
        String headZero = "/bin/ffmpeg -c:v h264_mediacodec -ndk_codec 1 -i file:\"/storage/TV/ep1.mkv\" "
                + "-codec:v:0 h264_mediacodec -b:v 292000 -ndk_codec 1 -ndk_async 1 -codec:a:0 ac3 -ac 2 -ab 128000 "
                + "-f hls -hls_time 6 -hls_segment_type mpegts -start_number 0 "
                + "-hls_segment_filename \"/cache/" + playlist + "%d.ts\" -y \"/cache/" + playlist + ".m3u8\"\n";
        String headResume = "/bin/ffmpeg -ss 00:03:00.180 -c:v h264_mediacodec -ndk_codec 1 -i file:\"/storage/TV/ep1.mkv\" "
                + "-codec:v:0 h264_mediacodec -b:v 292000 -ndk_codec 1 -ndk_async 1 -codec:a:0 ac3 -ac 2 -ab 128000 "
                + "-f hls -hls_time 6 -hls_segment_type mpegts -start_number 30 "
                + "-hls_segment_filename \"/cache/" + playlist + "%d.ts\" -y \"/cache/" + playlist + ".m3u8\"\n";

        long baseMs = 1_798_192_680_000L;
        // Partial log read while active (<15s old) -> in_progress (NOT incomplete_or_abandoned)
        JSONObject activeResume = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-25_15-28-00_0df_abec6f77.log",
                baseMs, 4096L, headResume, "frame=0 fps=0.0", baseMs + 5_000L);
        assertEquals("in_progress", activeResume.optString("exitStatus"));
        assertTrue(activeResume.optBoolean("isSeekOrResume"));
        assertEquals(30, activeResume.optInt("startNumber"));
        assertEquals(playlist, activeResume.optString("hlsPlaylistId"));
        assertEquals("mpegts", activeResume.optString("segmentType"));
        assertTrue(activeResume.optBoolean("ndkCodec"));
        assertTrue(activeResume.optBoolean("ndkAsync"));
        assertFalse(activeResume.optBoolean("playbackConfirmed"));

        // Final log read after completion keeps identical jobKey so ring upserts instead of duplicating
        JSONObject finishedResume = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-25_15-28-00_0df_abec6f77.log",
                baseMs + 20_000L, 27181L, headResume,
                "[hls @ 0x1] Opening '/cache/" + playlist + "30.ts' for writing\n"
                        + "[q] command received. Exiting.\nframe=1910 speed=3.93x\n",
                baseMs + 22_000L);
        assertEquals(activeResume.optString("jobKey"), finishedResume.optString("jobKey"));
        assertEquals("graceful_stop_unconfirmed", finishedResume.optString("exitStatus"));
        assertFalse(finishedResume.optBoolean("playbackConfirmed"));

        // Distinct pos=0 job sharing the same playlist gets a DIFFERENT jobKey
        JSONObject zeroJob = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-25_15-27-53_0df_06b8c991.log",
                baseMs - 7_000L, 23106L, headZero,
                "[hls @ 0x1] Opening '/cache/" + playlist + "0.ts' for writing\n"
                        + "[q] command received. Exiting.\nframe=585 speed=3.77x\n",
                baseMs + 22_000L);
        assertNotEquals(zeroJob.optString("jobKey"), finishedResume.optString("jobKey"));
        assertFalse(zeroJob.optBoolean("isSeekOrResume"));
        assertEquals(0, zeroJob.optInt("startNumber"));
        assertFalse(zeroJob.toString().contains("ep1.mkv"));

        // Server log correlation parses graceful [q] + exit code 0
        String serverLog = "[2026-12-25 15:28:00.515 +05:30] [INF] [16] TranscodingJob: Stopping ffmpeg process with q command for \"/data/cache/" + playlist + ".m3u8\"\n"
                + "[2026-12-25 15:28:00.863 +05:30] [INF] [16] TranscodeManager: FFmpeg exited with code 0\n";
        Map<String, TranscodeLogTracker.CorrelatedStop> stops = TranscodeLogTracker.parseCorrelatedFfmpegStops(serverLog);
        assertTrue(stops.containsKey(playlist));
        assertTrue(stops.get(playlist).gracefulQuitRequested);
        assertEquals(Integer.valueOf(0), stops.get(playlist).exitCode);

        // Stale partial log (>15s old) still classifies as incomplete_or_abandoned
        JSONObject abandoned = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-25_15-29-00_0df_dead9999.log",
                baseMs, 2048L, headZero, "frame=0", baseMs + 45_000L);
        assertEquals("incomplete_or_abandoned", abandoned.optString("exitStatus"));

        // Timestamped TraktApi + ServerMediator HTTP 422 pair counts as 1 (not 2)
        String traktPair = "[2026-12-25 13:37:26.366 +05:30] [ERR] [22] Trakt.Api.TraktApi: Exception handled in PostToTrakt\n"
                + "System.Net.Http.HttpRequestException: Response status code does not indicate success: 422 (Unprocessable Entity).\n"
                + "[2026-12-25 13:37:26.419 +05:30] [ERR] [22] Trakt.ServerMediator: Exception occurred while sending a playback status update to trakt.tv for user \"suz\".\n"
                + "System.Net.Http.HttpRequestException: Response status code does not indicate success: 422 (Unprocessable Entity).\n"
                + "[2026-12-25 13:39:10.100 +05:30] [ERR] [22] Trakt.Api.TraktApi: Exception handled in PostToTrakt\n"
                + "System.Net.Http.HttpRequestException: Response status code does not indicate success: 422 (Unprocessable Entity).\n"
                + "[2026-12-25 13:39:10.145 +05:30] [ERR] [22] Trakt.ServerMediator: Exception occurred while sending a playback status update to trakt.tv for user \"suz\".\n"
                + "System.Net.Http.HttpRequestException: Response status code does not indicate success: 422 (Unprocessable Entity).\n";
        assertEquals(2, TranscodeLogTracker.countTrakt422Errors(traktPair));
    }

    @Test public void phase5PlaybackModesAndBatteryConfidenceAvoidMisattribution() throws Exception {
        PlaybackReportTracker.ActiveRecord rec = new PlaybackReportTracker.ActiveRecord();
        rec.overallMode = "Transcoding";
        rec.currentBucket = "hw_video_transcode";
        PlaybackReportTracker.applyBucketDelta(rec, 18_000L);
        PlaybackReportTracker.recordBucketTransition(rec, "direct_play", "Direct Play");
        PlaybackReportTracker.applyBucketDelta(rec, 42_000L);
        assertEquals(18_000L, rec.hwVideoTranscodeMs);
        assertEquals(42_000L, rec.directPlayMs);
        assertEquals(60_000L, rec.hwVideoTranscodeMs + rec.directPlayMs + rec.directStreamMs
                + rec.audioOnlyTranscodeMs + rec.swVideoTranscodeMs);
        assertTrue(rec.hadHwVideoTranscode);
        assertEquals(1, rec.modeChanges);
        assertEquals(1, rec.modeTransitions.size());
        assertTrue(rec.modeTransitions.get(0).contains("hw_video_transcode->direct_play"));

        // Comparison report must NOT classify a session with prior HW transcoding as pure Direct Play
        JSONArray reports = new JSONArray()
                .put(new JSONObject().put("overallMode", "Direct Play").put("hadHwVideoTranscode", true)
                        .put("hwVideoTranscodeMs", 18000L).put("directPlayMs", 42000L).put("stallEvents", 0));
        String cmp = DiagnosticHistory.buildComparisons(new JSONArray(), new JSONArray(), new JSONArray(), reports);
        assertFalse(cmp.contains("Direct Play/Stream (1)"));
        assertTrue(cmp.contains("Transcoding (1)"));

        // Unchanged battery % over 9 min unplugged must return null / insufficient data (NOT 0.0%/hr)
        JSONArray flat9Min = new JSONArray();
        long t0 = 2_000_000L;
        for (int i = 0; i < 10; i++) {
            JSONObject dev = new JSONObject().put("plugged", false).put("batteryPercent", 99.0);
            flat9Min.put(new JSONObject().put("timeMs", t0 + i * 60_000L).put("sessionCount", 0).put("device", dev));
        }
        DiagnosticHistory.BatteryDrainStats flatStats = DiagnosticHistory.computeBatteryDrainStats(flat9Min);
        assertNull(flatStats.overallDrainPerHr);
        assertEquals("insufficient", flatStats.confidence);
        assertTrue(DiagnosticHistory.formatBatteryDrainValue(flatStats).contains("insufficient data"));

        // Charge counter delta gives real rate even when integer % stays flat
        JSONArray counterOnly = new JSONArray();
        for (int i = 0; i < 10; i++) {
            JSONObject dev = new JSONObject().put("plugged", false).put("batteryPercent", 100.0)
                    .put("batteryChargeCounterUah", 5_000_000L - i * 20_000L);
            counterOnly.put(new JSONObject().put("timeMs", t0 + i * 60_000L).put("sessionCount", 1).put("device", dev));
        }
        DiagnosticHistory.BatteryDrainStats counterStats = DiagnosticHistory.computeBatteryDrainStats(counterOnly);
        assertNull(counterStats.overallDrainPerHr);
        assertEquals("counter_only", counterStats.confidence);
        assertNotNull(counterStats.counterDrainUahPerHr);
        assertEquals(1_200_000.0, counterStats.counterDrainUahPerHr, 1000.0);
        assertTrue(DiagnosticHistory.formatBatteryDrainValue(counterStats).contains("1200 mAh/hr"));

        // 35-min unplugged idle + playing split reports good confidence
        JSONArray split35 = new JSONArray();
        for (int i = 0; i <= 35; i++) {
            boolean playing = i >= 20;
            double pct = i < 20 ? 90.0 - i * 0.1 : 88.0 - (i - 20) * 0.2;
            JSONObject dev = new JSONObject().put("plugged", false).put("batteryPercent", pct);
            split35.put(new JSONObject().put("timeMs", t0 + i * 60_000L).put("sessionCount", playing ? 1 : 0).put("device", dev));
        }
        DiagnosticHistory.BatteryDrainStats splitStats = DiagnosticHistory.computeBatteryDrainStats(split35);
        assertEquals("good", splitStats.confidence);
        assertNotNull(splitStats.idleDrainPerHr);
        assertNotNull(splitStats.playingDrainPerHr);
        assertTrue(splitStats.playingDrainPerHr > splitStats.idleDrainPerHr);

        assertEquals("charging", PerformanceSampler.batteryStatusLabel(android.os.BatteryManager.BATTERY_STATUS_CHARGING));
        assertEquals("discharging", PerformanceSampler.batteryStatusLabel(android.os.BatteryManager.BATTERY_STATUS_DISCHARGING));
        assertEquals("full", PerformanceSampler.batteryStatusLabel(android.os.BatteryManager.BATTERY_STATUS_FULL));

        // Charge counter reset/glitch (>250 mAh drop in 1 min) and increase must NOT produce false rate
        JSONArray resetRows = new JSONArray();
        long[] glitchCounters = {5_000_000L, 100_000L, 4_500_000L, 4_490_000L, 4_480_000L, 4_470_000L, 4_460_000L, 4_450_000L};
        for (int i = 0; i < glitchCounters.length; i++) {
            JSONObject dev = new JSONObject().put("plugged", false).put("batteryPercent", 100.0)
                    .put("batteryChargeCounterUah", glitchCounters[i]);
            resetRows.put(new JSONObject().put("timeMs", t0 + i * 60_000L).put("sessionCount", 0).put("device", dev));
        }
        DiagnosticHistory.BatteryDrainStats resetStats = DiagnosticHistory.computeBatteryDrainStats(resetRows);
        assertNotNull(resetStats.counterDrainUahPerHr);
        assertEquals(600_000.0, resetStats.counterDrainUahPerHr, 1000.0);
    }

    @Test public void phase5SimultaneousAndSequentialFfmpegStopCorrelation() {
        String plA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String plB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        String interleaved =
                "[2026-12-25 16:00:01.100 +05:30] [INF] [16] TranscodingJob: Stopping ffmpeg process with q command for \"/cache/" + plA + ".m3u8\"\n"
                + "[2026-12-25 16:00:01.200 +05:30] [INF] [21] TranscodingJob: Stopping ffmpeg process with q command for \"/cache/" + plB + ".m3u8\"\n"
                + "[2026-12-25 16:00:01.400 +05:30] [INF] [16] TranscodeManager: FFmpeg exited with code 1\n"
                + "[2026-12-25 16:00:01.500 +05:30] [INF] [21] TranscodeManager: FFmpeg exited with code 0\n";
        Map<String, TranscodeLogTracker.CorrelatedStop> sim = TranscodeLogTracker.parseCorrelatedFfmpegStops(interleaved);
        assertEquals(Integer.valueOf(1), sim.get(plA).exitCode);
        assertEquals(Integer.valueOf(0), sim.get(plB).exitCode);

        // Same playlist sequential stops: closest stop timestamp matches each job accurately
        String seq =
                "[2026-12-25 15:28:00.515 +05:30] [INF] [16] TranscodingJob: Stopping ffmpeg process with q command for \"/cache/" + plA + ".m3u8\"\n"
                + "[2026-12-25 15:28:00.863 +05:30] [INF] [16] TranscodeManager: FFmpeg exited with code 0\n"
                + "[2026-12-25 15:28:20.100 +05:30] [INF] [16] TranscodingJob: Stopping ffmpeg process with q command for \"/cache/" + plA + ".m3u8\"\n"
                + "[2026-12-25 15:28:20.400 +05:30] [INF] [16] TranscodeManager: FFmpeg exited with code 1\n";
        Map<String, java.util.List<TranscodeLogTracker.CorrelatedStop>> hist =
                TranscodeLogTracker.parseCorrelatedFfmpegStopHistory(seq);
        assertEquals(2, hist.get(plA).size());
        long tFirst = TranscodeLogTracker.parseLogTimestampMs("[2026-12-25 15:28:00.863 +05:30]");
        long tSecond = TranscodeLogTracker.parseLogTimestampMs("[2026-12-25 15:28:20.400 +05:30]");
        assertEquals(Integer.valueOf(0), TranscodeLogTracker.findClosestStop(hist.get(plA), tFirst).exitCode);
        assertEquals(Integer.valueOf(1), TranscodeLogTracker.findClosestStop(hist.get(plA), tSecond).exitCode);
    }

    @Test public void phase66DiagnosticsAccuracyRegressions() {
        // Low multichannel audio bitrate warning
        assertEquals("ac3_multichannel_below_192kbps",
                TranscodeLogTracker.detectLowMultichannelAudioBitrateWarning("ac3", "6", "128k"));
        assertEquals("", TranscodeLogTracker.detectLowMultichannelAudioBitrateWarning("ac3", "6", "384k"));
        assertEquals("", TranscodeLogTracker.detectLowMultichannelAudioBitrateWarning("aac", "2", "128k"));

        // Playback mode transition counter matches modeTransitions list (hw -> sw -> direct_play == 2)
        PlaybackReportTracker.ActiveRecord rec = new PlaybackReportTracker.ActiveRecord();
        PlaybackReportTracker.recordBucketTransition(rec, "hw_video_transcode", "Transcoding");
        PlaybackReportTracker.recordBucketTransition(rec, "sw_video_transcode", "Transcoding");
        PlaybackReportTracker.recordBucketTransition(rec, "direct_play", "Direct Play");
        assertEquals(2, rec.modeTransitions.size());
        assertEquals(2, rec.modeChanges);

        // Exit dedup key round-trip
        java.util.LinkedHashSet<String> keys = DiagnosticHistory.parseExitDedupKeys("1:100:3, 2:200:10, ,1:100:3");
        assertEquals(2, keys.size());
        assertTrue(keys.contains("1:100:3"));
        assertTrue(keys.contains("2:200:10"));
    }

    @Test public void phase7CrossDayStopHistoryMergeDedupAndCap() {
        String pl = "cccccccccccccccccccccccccccccccc";
        String day1 =
                "[2026-12-25 23:58:10.000 +05:30] [INF] [16] TranscodingJob: Stopping ffmpeg process with q command for \"/cache/" + pl + ".m3u8\"\n"
                + "[2026-12-25 23:59:58.000 +05:30] [INF] [16] TranscodingJob: Stopping ffmpeg process with q command for \"/cache/" + pl + ".m3u8\"\n";
        String day2 =
                "[2026-12-25 23:59:58.000 +05:30] [INF] [16] TranscodingJob: Stopping ffmpeg process with q command for \"/cache/" + pl + ".m3u8\"\n"
                + "[2026-12-25 23:59:58.400 +05:30] [INF] [16] TranscodeManager: FFmpeg exited with code 0\n"
                + "[2026-12-26 00:01:00.000 +05:30] [INF] [16] TranscodingJob: Stopping ffmpeg process with q command for \"/cache/" + pl + ".m3u8\"\n"
                + "[2026-12-26 00:01:00.300 +05:30] [INF] [16] TranscodeManager: FFmpeg exited with code 0\n"
                + "[2026-12-26 00:02:00.000 +05:30] [INF] [16] TranscodingJob: Stopping ffmpeg process with q command for \"/cache/" + pl + ".m3u8\"\n"
                + "[2026-12-26 00:03:00.000 +05:30] [INF] [16] TranscodingJob: Stopping ffmpeg process with q command for \"/cache/" + pl + ".m3u8\"\n";

        java.util.Map<String, java.util.List<TranscodeLogTracker.CorrelatedStop>> target = new java.util.HashMap<>();
        TranscodeLogTracker.mergeStopHistoryInto(target, TranscodeLogTracker.parseCorrelatedFfmpegStopHistory(day1));
        TranscodeLogTracker.mergeStopHistoryInto(target, TranscodeLogTracker.parseCorrelatedFfmpegStopHistory(day2));
        java.util.List<TranscodeLogTracker.CorrelatedStop> list = target.get(pl);
        assertNotNull(list);
        // 5 unique stops capped to MAX_STOPS_PER_PLAYLIST=4, preserving newest and exitCode=0 on 23:59:58
        assertEquals(4, list.size());
        long midnightStop = TranscodeLogTracker.parseLogTimestampMs("[2026-12-25 23:59:58.000 +05:30]");
        TranscodeLogTracker.CorrelatedStop matched = TranscodeLogTracker.findClosestStop(list, midnightStop);
        assertNotNull(matched);
        assertEquals(Integer.valueOf(0), matched.exitCode);
    }

    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        f.delete();
    }
}
