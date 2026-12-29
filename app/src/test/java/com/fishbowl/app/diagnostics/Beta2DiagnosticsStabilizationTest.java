package com.fishbowl.app.diagnostics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.util.List;

/**
 * Package-local regression tests for v1.5.0-beta.2 diagnostics fixes:
 * - FFmpeg HDR tonemap / subtitle burn-in telemetry & fatal filter/resource failure detection
 * - BenchmarkRunner MediaCodec decoder flags
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class Beta2DiagnosticsStabilizationTest {

    @Test
    public void transcodeLogTrackerDetectsTonemapSubtitleBurnAndFilterErrors() throws Exception {
        String cmd = "ffmpeg -c:v hevc_mediacodec -i /media/movie.mkv -vf \"tonemapx=tonemap=hable,subtitles=f='/subs/a.srt'\" -c:v libx264 -f hls -hls_time 6 /tmp/abc123def456.m3u8";
        String tail = "Error reinitializing filters!\nFailed to inject frame into filter network: Invalid argument\n";
        JSONObject parsed = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-28_12-00-00_abc.log",
                1_700_000_000_000L, 12_000L, cmd + "\n", tail, 1_700_000_020_000L);
        assertTrue(parsed.optBoolean("usesTonemap"));
        assertEquals("tonemapx", parsed.optString("tonemapFilter"));
        assertTrue(parsed.optBoolean("usesSubtitleBurnIn"));
        assertEquals("error", parsed.optString("exitStatus"));
        assertEquals("filter_init_failure", parsed.optString("failurePhase"));

        String line = DiagnosticHistory.formatFfmpegJobLine(parsed);
        assertTrue(line.contains("tonemapx"));
        assertTrue(line.contains("sub-burn"));

        // Plain filename containing 'bass=' or 'tonemap' must NOT false-positive.
        assertEquals("", TranscodeLogTracker.detectTonemapFilter("-i /media/tonemap_test.mkv -c:v copy /tmp/out.m3u8"));
        assertFalse(TranscodeLogTracker.detectSubtitleBurnIn("-i /media/bass=1.mkv -c:v copy /tmp/out.m3u8"));

        // Resource exhaustion without "Conversion failed" still sets error + resource_exhaustion.
        String oomTail = "OMX_ErrorInsufficientResources while allocating buffers\n";
        JSONObject oomParsed = TranscodeLogTracker.parseFfmpegLog(
                "FFmpeg.Transcode-2026-12-28_12-05-00_def.log",
                1_700_000_100_000L, 4_000L,
                "ffmpeg -c:v h264_mediacodec -i /media/m.mkv -c:v h264_mediacodec -f hls -hls_time 6 /tmp/def456abc123.m3u8\n",
                oomTail, 1_700_000_120_000L);
        assertEquals("error", oomParsed.optString("exitStatus"));
        assertEquals("resource_exhaustion", oomParsed.optString("failurePhase"));
    }

    @Test
    public void benchmarkRunnerDecoderArgumentsIncludeNdkCodecForMediaCodecOnly() {
        File dummy = new File("fixture.mp4");
        List<String> hwArgs = BenchmarkRunner.decoderArguments("hevc_mediacodec", dummy);
        assertTrue(hwArgs.contains("-ndk_codec"));
        assertTrue(hwArgs.indexOf("-ndk_codec") < hwArgs.indexOf("-i"));
        List<String> swArgs = BenchmarkRunner.decoderArguments("hevc", dummy);
        assertFalse(swArgs.contains("-ndk_codec"));
    }
}
