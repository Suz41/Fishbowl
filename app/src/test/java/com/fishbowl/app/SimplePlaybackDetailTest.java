package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.fishbowl.app.devices.ConnectionSessionInfo;
import com.fishbowl.app.devices.DeviceCapabilityAnalyzer;
import com.fishbowl.app.devices.DeviceCapabilityStore;
import com.fishbowl.app.devices.JellyfinPlaybackDetector;
import com.fishbowl.app.devices.JellyfinPlaybackInfo;
import com.fishbowl.app.devices.PlaybackCompatibilityReport;
import com.fishbowl.app.jellyfin.JellyfinApiClient;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class SimplePlaybackDetailTest {

    private JellyfinApiClient.SessionInfo makeSession(
            String id,
            String deviceId,
            String deviceName,
            String client,
            String version,
            JellyfinApiClient.NowPlayingInfo np,
            JellyfinApiClient.PlayStateInfo ps,
            JellyfinApiClient.TranscodingInfoDetails ti
    ) {
        return new JellyfinApiClient.SessionInfo(
                id, deviceId, deviceName, client, version, "u1", "admin",
                "192.168.1.42:51234", true, "2026-12-20T10:00:00Z", System.currentTimeMillis(),
                true, np, ps,
                ti != null ? ti.getVideoCodec() : null,
                ti != null ? ti.getAudioCodec() : null,
                Collections.singletonList("Video"),
                Collections.singletonList("Play"),
                true, ti, null
        );
    }

    private JellyfinApiClient.MediaStreamInfo hevcHdrVideo() {
        return new JellyfinApiClient.MediaStreamInfo(
                "Video", "hevc", "Main 10", null, null, null,
                3840, 2160, 10, "HDR", "HDR10", 23.976, 15_000_000L,
                null, null, null, true, false, false
        );
    }

    private JellyfinApiClient.MediaStreamInfo eac3Audio() {
        return new JellyfinApiClient.MediaStreamInfo(
                "Audio", "eac3", null, "eng", "DD+ 5.1", null,
                null, null, null, null, null, null, 640_000L,
                6, "5.1", 48000, true, false, false
        );
    }

    private JellyfinApiClient.MediaStreamInfo srtSub() {
        return new JellyfinApiClient.MediaStreamInfo(
                "Subtitle", "subrip", null, "eng", "English SRT", null,
                null, null, null, null, null, null, null,
                null, null, null, true, false, false
        );
    }

    @Test
    public void idleDevice_showsNothingPlayingAndNoCodecGuesses() {
        JellyfinApiClient.SessionInfo session = makeSession(
                "s-idle", "dev-idle", "Living Room TV", "Jellyfin Tizen", "0.2.0",
                null, null, null
        );

        ConnectionSessionInfo conn = DeviceCapabilityAnalyzer.buildConnectionInfo(session);
        PlaybackCompatibilityReport pb = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(session);
        JellyfinPlaybackInfo jfPb = JellyfinPlaybackDetector.detectFromSession(session);

        assertEquals("Active (Idle)", conn.getConnectionStatus());
        assertFalse(pb.getHasActivePlayback());
        assertEquals("Nothing Playing", pb.getVerdictLabel());
        assertEquals("Idle", pb.getPlaybackStatus());
        assertFalse(jfPb.getHasActivePlayback());
        assertEquals("Nothing Playing", jfPb.getMediaTitle());
        assertEquals("Idle", jfPb.getPlaybackState());
        assertEquals("None", jfPb.getActualOutputResolution());
    }

    @Test
    public void directPlayMovie_exposesExactPlaybackCodecsAndDirectOutput() {
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m-dp", "Dune", "Movie", 2021, null, null, null, null,
                null, null, Collections.emptyList(), null, 93_000_000_000L,
                null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), eac3Audio(), srtSub())
        );
        JellyfinApiClient.SessionInfo session = makeSession(
                "s-dp", "dev-dp", "DESKTOP-RBJLNPU", "Jellyfin Web", "10.10.0",
                np,
                new JellyfinApiClient.PlayStateInfo(false, 18_000_000_000L, "DirectPlay", false),
                null
        );

        PlaybackCompatibilityReport pb = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(session);
        JellyfinPlaybackInfo jfPb = JellyfinPlaybackDetector.detectFromSession(session);

        assertTrue(pb.getHasActivePlayback());
        assertEquals("Playing", pb.getPlaybackStatus());
        assertEquals("Direct Play", pb.getPlayMethod());
        assertEquals("MKV", pb.getSourceContainer());
        assertTrue(pb.getSourceVideoCodec().toUpperCase().contains("HEVC"));
        assertEquals("10-bit", pb.getSourceBitDepth());
        assertEquals("HDR10", pb.getSourceHdrFormat());
        assertTrue(pb.getSourceVideoBitrate().contains("15"));
        assertTrue(pb.getSourceFrameRate().contains("23.9"));
        assertEquals("EAC3", pb.getSourceAudioCodec());
        assertTrue(pb.getSourceAudioChannels().contains("5.1"));
        assertEquals("SRT", pb.getSourceSubtitleFormat());
        assertEquals("Direct Play", pb.getVideoAction());
        assertEquals("Direct Play", pb.getAudioAction());
        assertTrue(pb.getTranscodeReasons().isEmpty());
        assertEquals("3840x2160 (Direct)", jfPb.getActualOutputResolution());
        assertEquals("None", jfPb.getTranscodingReason());
    }

    @Test
    public void transcodingMovie_reportsPipelineReasonsProgressAndHwAccel() {
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m-tc", "Blade Runner 2049", "Movie", 2017, null, null, null, null,
                null, null, Collections.emptyList(), null, 98_000_000_000L,
                null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), eac3Audio(), srtSub())
        );
        JellyfinApiClient.TranscodingInfoDetails ti = new JellyfinApiClient.TranscodingInfoDetails(
                "aac", "h264", "ts", false, false, 8_000_000L, 48.0, 27.5,
                1920, 1080, 2, "vaapi", Arrays.asList("VideoCodecNotSupported", "AudioCodecNotSupported")
        );
        JellyfinApiClient.SessionInfo session = makeSession(
                "s-tc", "dev-tc", "Chrome", "Jellyfin Web", "10.10.0",
                np,
                new JellyfinApiClient.PlayStateInfo(true, 12_000_000_000L, "Transcode", false),
                ti
        );

        PlaybackCompatibilityReport pb = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(session);
        JellyfinPlaybackInfo jfPb = JellyfinPlaybackDetector.detectFromSession(session);

        assertTrue(pb.getHasActivePlayback());
        assertEquals("Paused", pb.getPlaybackStatus());
        assertEquals("Transcoding", pb.getPlayMethod());
        assertTrue(pb.getVideoAction().contains("H264"));
        assertTrue(pb.getAudioAction().contains("AAC"));
        assertEquals("vaapi", pb.getHardwareAccel());
        assertEquals("27.5%", pb.getTranscodingProgress());
        assertNotNull(pb.getTranscodeOutputSummary());
        assertTrue(pb.getTranscodeOutputSummary().contains("1920x1080"));
        assertEquals(2, pb.getTranscodeReasons().size());
        assertEquals("1920x1080 (Transcoded)", jfPb.getActualOutputResolution());
        assertTrue(jfPb.getTranscodingReason().contains("Video codec unsupported"));
    }

    @Test
    public void audioOnlyTranscode_labelsVideoOutputResolutionAsDirect() {
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m-aud", "Steps", "Movie", 2026, null, null, null, null,
                null, null, Collections.emptyList(), null, 63_950_000_000L,
                null, null, null, "mkv",
                Arrays.asList(
                        new JellyfinApiClient.MediaStreamInfo(
                                "Video", "hevc", "Main 10", null, null, null,
                                1920, 1080, 10, "HDR", "DOVIWithHDR10", 24.0, 4_200_000L,
                                null, null, null, true, false, false
                        ),
                        eac3Audio(),
                        srtSub()
                )
        );
        JellyfinApiClient.TranscodingInfoDetails ti = new JellyfinApiClient.TranscodingInfoDetails(
                "aac", "hevc", "ts", true, false, 8_700_000L, 24.0, 0.8,
                1920, 1080, 2, "none", Collections.singletonList("AudioCodecNotSupported")
        );
        JellyfinApiClient.SessionInfo session = makeSession(
                "s-aud", "dev-aud", "Chrome", "Jellyfin Web", "10.10.0",
                np,
                new JellyfinApiClient.PlayStateInfo(false, 30_000_000L, "Transcode", false),
                ti
        );

        PlaybackCompatibilityReport pb = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(session);
        JellyfinPlaybackInfo jfPb = JellyfinPlaybackDetector.detectFromSession(session);

        assertEquals("Audio Transcoding", pb.getVerdictLabel());
        assertEquals("Direct Copy", pb.getVideoAction());
        assertTrue(pb.getAudioAction().contains("AAC"));
        assertEquals("1920x1080 (Direct)", jfPb.getActualOutputResolution());
    }

    @Test
    public void cachedPlaybackRoundTrip_marksStaleFromCache() {
        Context ctx = RuntimeEnvironment.getApplication();
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m-cache", "Interstellar", "Movie", 2014, null, null, null, null,
                null, null, Collections.emptyList(), null, 100_000_000_000L,
                null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), eac3Audio())
        );
        JellyfinApiClient.SessionInfo session = makeSession(
                "s-cache", "dev-cache", "Bedroom TV", "Jellyfin Android TV", "0.17.0",
                np,
                new JellyfinApiClient.PlayStateInfo(false, 5_000_000_000L, "DirectPlay", false),
                null
        );

        JellyfinPlaybackInfo original = JellyfinPlaybackDetector.detectFromSession(session);
        assertTrue(DeviceCapabilityStore.saveLastJellyfinPlaybackInfo(ctx, "dev-cache", original));

        JellyfinPlaybackInfo loaded = DeviceCapabilityStore.loadLastJellyfinPlaybackInfo(ctx, "dev-cache");
        assertNotNull(loaded);
        assertTrue(loaded.getStaleFromCache());
        assertEquals(original.getMediaTitle(), loaded.getMediaTitle());
        assertEquals(original.getVideoCodec(), loaded.getVideoCodec());
        assertEquals(original.getAudioCodecAndChannels(), loaded.getAudioCodecAndChannels());
        assertEquals(original.getActualOutputResolution(), loaded.getActualOutputResolution());
        assertEquals(original.getPlayMethod(), loaded.getPlayMethod());
    }

    @Test
    public void disconnectedDevice_reportsDisconnectedAndNoPlayback() {
        JellyfinApiClient.SessionInfo session = makeSession(
                "s-off", "dev-off", "Old Browser", "Jellyfin Web", "10.10.0",
                null, null, null
        );

        ConnectionSessionInfo conn = DeviceCapabilityAnalyzer.buildConnectionInfo(session, System.currentTimeMillis(), true);
        JellyfinPlaybackInfo jfPb = JellyfinPlaybackDetector.detectFromSession(session, null, null, System.currentTimeMillis(), true);

        assertEquals("Disconnected", conn.getConnectionStatus());
        assertFalse(jfPb.getHasActivePlayback());
        assertEquals("Disconnected", jfPb.getPlaybackState());
        assertEquals("Nothing Playing", jfPb.getMediaTitle());
    }
}
