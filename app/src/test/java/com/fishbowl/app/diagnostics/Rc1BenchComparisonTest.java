package com.fishbowl.app.diagnostics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class Rc1BenchComparisonTest {

    @Test
    public void benchmarkRunnerParsesCpuAndExplainsBlockReasons() throws Exception {
        JSONObject item = new JSONObject();
        BenchmarkRunner.applyBenchCpuMetrics(item, "bench: utime=1.500s stime=0.500s rtime=1.000s\n");
        assertEquals(1.5, item.optDouble("cpuUserSec"), 0.001);
        assertEquals(0.5, item.optDouble("cpuSysSec"), 0.001);
        assertEquals(2.0, item.optDouble("cpuTotalSec"), 0.001);
        assertEquals(200.0, item.optDouble("cpuPercentSingleCore"), 0.1);

        assertTrue(BenchmarkRunner.explainBlockReason("thermal_severe").toLowerCase().contains("warm"));
        assertTrue(BenchmarkRunner.explainBlockReason("server_active").toLowerCase().contains("stop jellyfin"));
        assertTrue(BenchmarkRunner.explainBlockReason("low_memory").toLowerCase().contains("384"));
    }

    @Test
    public void classifyPlaybackPathDistinguishesAllSixModes() throws Exception {
        assertEquals("Direct Play", DiagnosticHistory.classifyPlaybackPath(
                new JSONObject().put("overallMode", "Direct Play").put("directPlayMs", 60_000L)));
        assertEquals("Remux", DiagnosticHistory.classifyPlaybackPath(
                new JSONObject().put("overallMode", "Direct Stream").put("directStreamMs", 60_000L)));
        assertEquals("Audio-Only", DiagnosticHistory.classifyPlaybackPath(
                new JSONObject().put("overallMode", "Audio Only").put("hadAudioOnlyTranscode", true)));
        assertEquals("Full HW", DiagnosticHistory.classifyPlaybackPath(
                new JSONObject().put("overallMode", "Transcoding").put("hadHwVideoTranscode", true)));
        assertEquals("Full SW", DiagnosticHistory.classifyPlaybackPath(
                new JSONObject().put("overallMode", "Transcoding").put("hadSwVideoTranscode", true)));
        assertEquals("Hybrid", DiagnosticHistory.classifyPlaybackPath(
                new JSONObject().put("overallMode", "Transcoding")
                        .put("hadHwVideoTranscode", true)
                        .put("conversionSummary", "hevc SW decode -> tonemapx -> h264_mediacodec")));
    }

    @Test
    public void hwSwComparisonsDeclareHonestWinnersAndSkipMismatchedResolutions() throws Exception {
        JSONArray benchmarks = new JSONArray();
        JSONObject hwDec = new JSONObject()
                .put("type", "ffmpeg_decode")
                .put("status", "completed")
                .put("backend", "ffmpeg_mediacodec")
                .put("sourceCodec", "h264")
                .put("decoder", "h264_mediacodec")
                .put("width", 1280).put("height", 720)
                .put("fps", 120.0).put("speedX", 5.0).put("cpuTotalSec", 0.6).put("peakRssKiB", 102400)
                .put("deviceBefore", new JSONObject().put("swapFreeKiB", 204800).put("thermalStatus", 1).put("batteryPercent", 80).put("batteryTempC", 34.0))
                .put("deviceAfter", new JSONObject().put("swapFreeKiB", 200000).put("thermalStatus", 1).put("batteryPercent", 80).put("batteryTempC", 34.2));
        JSONObject swDec = new JSONObject()
                .put("type", "ffmpeg_decode")
                .put("status", "completed")
                .put("backend", "software")
                .put("sourceCodec", "h264")
                .put("decoder", "h264")
                .put("width", 1280).put("height", 720)
                .put("fps", 60.0).put("speedX", 2.5).put("cpuTotalSec", 2.4).put("peakRssKiB", 204800)
                .put("deviceAfter", new JSONObject().put("thermalStatus", 2).put("batteryTempC", 36.0));
        benchmarks.put(hwDec).put(swDec);

        List<DiagnosticHistory.HwSwComparisonCard> cards = DiagnosticHistory.buildHwSwComparisons(benchmarks);
        assertEquals(1, cards.size());
        DiagnosticHistory.HwSwComparisonCard card = cards.get(0);
        assertTrue(card.comparable);
        assertEquals("h264_mediacodec", card.hw.decoder);
        assertEquals("h264", card.sw.decoder);
        assertTrue(card.verdicts.stream().anyMatch(v -> v.label.equals("Speed (x)") && v.note.contains("HW better")));
        assertTrue(card.verdicts.stream().anyMatch(v -> v.label.equals("CPU Time") && v.note.contains("HW better")));
        assertTrue(card.verdicts.stream().anyMatch(v -> v.label.equals("Peak RAM") && v.note.contains("HW better")));

        // Mismatched resolution must NOT declare a winner.
        JSONArray mismatch = new JSONArray()
                .put(new JSONObject(hwDec.toString()).put("width", 1920).put("height", 1080))
                .put(swDec);
        List<DiagnosticHistory.HwSwComparisonCard> mmCards = DiagnosticHistory.buildHwSwComparisons(mismatch);
        assertEquals(1, mmCards.size());
        assertFalse(mmCards.get(0).comparable);
        assertEquals("Comparability", mmCards.get(0).verdicts.get(0).label);

        // Missing CPU metric must report Not comparable, never fabricate 0.
        JSONObject noCpuSw = new JSONObject(swDec.toString());
        noCpuSw.remove("cpuTotalSec");
        List<DiagnosticHistory.HwSwComparisonCard> partial = DiagnosticHistory.buildHwSwComparisons(
                new JSONArray().put(hwDec).put(noCpuSw));
        assertTrue(partial.get(0).verdicts.stream().anyMatch(
                v -> v.label.equals("CPU Time") && v.note.contains("Not comparable")));
        assertEquals("n/a", partial.get(0).sw.cpuText);

        JSONArray reports = new JSONArray()
                .put(new JSONObject().put("overallMode", "Direct Play").put("directPlayMs", 60_000L).put("stallEvents", 0))
                .put(new JSONObject().put("overallMode", "Transcoding").put("hadSwVideoTranscode", true).put("stallEvents", 2));
        List<DiagnosticHistory.PlaybackPathStat> stats = DiagnosticHistory.buildPlaybackPathBreakdown(reports);
        assertEquals(2, stats.size());
        List<String> conclusions = DiagnosticHistory.buildPerformanceConclusions(cards, stats, 0, 0);
        assertTrue(conclusions.stream().anyMatch(s -> s.contains("Direct Play")));
        assertTrue(conclusions.stream().anyMatch(s -> s.contains("0 crashes")));
    }

    @Test
    public void benchmarkRunnerParsesChildPidAndVmHwm() {
        assertEquals(12345, BenchmarkRunner.parseProcessPid("Process[pid=12345, hasExited=false]"));
        assertEquals(-1, BenchmarkRunner.parseProcessPid("no pid here"));
        assertEquals(42112L, BenchmarkRunner.parseVmHwmKiB("VmHWM:\t   42112 kB\nVmRSS:\t   31000 kB\n"));
        assertEquals(31000L, BenchmarkRunner.parseVmHwmKiB("VmRSS:\t   31000 kB\n"));
        assertEquals(-1L, BenchmarkRunner.parseVmHwmKiB("Name:\tffmpeg\n"));
    }

    @Test
    public void modeDurationTotalsSeparateActualBucketsAndLegacyUnbucketed() throws Exception {
        JSONArray reports = new JSONArray()
                .put(new JSONObject()
                        .put("durationMs", 120_000L)
                        .put("directPlayMs", 90_000L)
                        .put("audioOnlyTranscodeMs", 30_000L))
                .put(new JSONObject()
                        .put("durationMs", 100_000L)
                        .put("hwVideoTranscodeMs", 40_000L)
                        .put("swVideoTranscodeMs", 60_000L))
                .put(new JSONObject()
                        .put("durationMs", 50_000L)
                        .put("directStreamMs", 10_000L));
        DiagnosticHistory.ModeDurationTotals totals = DiagnosticHistory.buildModeDurationTotals(reports);
        assertTrue(totals.hasAny());
        assertEquals(90_000L, totals.directPlayMs);
        assertEquals(10_000L, totals.directStreamMs);
        assertEquals(30_000L, totals.audioOnlyMs);
        assertEquals(40_000L, totals.hwVideoMs);
        assertEquals(60_000L, totals.swVideoMs);
        assertEquals(40_000L, totals.unbucketedMs);
    }

    @Test
    public void mediaCodecClassificationExcludesSoftwareFallbackAndAv1WithoutHw() throws Exception {
        assertEquals("software", BenchmarkRunner.classifyMediaCodecDecodeBackend("libdav1d", "libdav1d", "", false));
        assertEquals("ffmpeg_mediacodec_sw_fallback",
                BenchmarkRunner.classifyMediaCodecDecodeBackend("av1_mediacodec", "libdav1d", "", false));
        assertEquals("ffmpeg_mediacodec_sw_fallback",
                BenchmarkRunner.classifyMediaCodecDecodeBackend("h264_mediacodec", "h264", "Using c2.android.avc.decoder", true));
        assertEquals("ffmpeg_mediacodec",
                BenchmarkRunner.classifyMediaCodecDecodeBackend("vp9_mediacodec", "vp9", "Using c2.qti.vp9.decoder", true));
        assertEquals("sw_codec2_fallback",
                BenchmarkRunner.classifyMediaCodecEncodePath("h264_mediacodec", "Using c2.android.avc.encoder", true));
        assertEquals("hybrid_encode",
                BenchmarkRunner.classifyMediaCodecEncodePath("h264_mediacodec", "Using c2.qti.avc.encoder", true));

        JSONArray arr = new JSONArray()
                .put(new JSONObject().put("type", "codec_inventory").put("androidHardwareCodecs", new JSONArray()
                        .put(new JSONObject().put("codec", "vp9").put("encoder", false).put("hardwareAccelerated", true).put("softwareOnly", false))))
                .put(new JSONObject().put("type", "ffmpeg_decode").put("status", "completed").put("backend", "software")
                        .put("sourceCodec", "av1").put("decoder", "libdav1d").put("width", 1280).put("height", 720).put("speedX", 4.0))
                .put(new JSONObject().put("type", "ffmpeg_decode").put("status", "completed").put("backend", "ffmpeg_mediacodec")
                        .put("sourceCodec", "av1").put("decoder", "av1_mediacodec").put("width", 1280).put("height", 720).put("speedX", 1.8))
                .put(new JSONObject().put("type", "ffmpeg_decode").put("status", "completed").put("backend", "software")
                        .put("sourceCodec", "vp9").put("decoder", "vp9").put("width", 1280).put("height", 720).put("speedX", 15.0))
                .put(new JSONObject().put("type", "ffmpeg_decode").put("status", "completed").put("backend", "ffmpeg_mediacodec")
                        .put("sourceCodec", "vp9").put("decoder", "vp9_mediacodec").put("width", 1280).put("height", 720).put("speedX", 6.0));
        List<DiagnosticHistory.HwSwComparisonCard> cards = DiagnosticHistory.buildHwSwComparisons(arr);
        assertEquals(1, cards.size());
        assertEquals("VP9", cards.get(0).codec);
    }
}
