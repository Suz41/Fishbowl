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
import com.fishbowl.app.devices.PlaybackSession;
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

    @Test
    public void playbackSession_directStreamRemux_identifiedAsBlueDirectStream() {
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m-ds", "Inception", "Movie", 2010, null, null, null, null,
                null, null, Collections.emptyList(), null, 88_000_000_000L,
                null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), eac3Audio())
        );
        JellyfinApiClient.TranscodingInfoDetails ti = new JellyfinApiClient.TranscodingInfoDetails(
                "eac3", "hevc", "ts", true, true, 12_000_000L, 24.0, 50.0,
                3840, 2160, 6, "none", Collections.singletonList("ContainerNotSupported")
        );
        JellyfinApiClient.SessionInfo s = makeSession(
                "s-ds", "dev-ds", "LG TV", "Jellyfin WebOS", "1.0",
                np, new JellyfinApiClient.PlayStateInfo(false, 44_000_000_000L, "DirectStream", false), ti
        );

        PlaybackSession pb = PlaybackSession.fromSession(s);
        assertEquals(PlaybackSession.PlaybackMode.DIRECT_STREAM, pb.getOverallMode());
        assertEquals(PlaybackSession.StreamMode.DIRECT_STREAM, pb.getVideoMode());
        assertEquals(PlaybackSession.StreamMode.DIRECT_STREAM, pb.getAudioMode());
        assertEquals(PlaybackSession.COLOR_DIRECT_STREAM, pb.getOverallMode().getColorHex());
        assertEquals(PlaybackSession.COLOR_DIRECT_PLAY, PlaybackSession.PlaybackMode.DIRECT_PLAY.getColorHex());
        assertEquals(PlaybackSession.COLOR_TRANSCODING, PlaybackSession.PlaybackMode.TRANSCODING.getColorHex());
        assertEquals(50, pb.getProgressPercent());
        assertEquals("01:13:20", pb.getRemainingLabel());
    }

    @Test
    public void playbackSession_videoOnlyTranscode_andSubtitleBurnIn_areAccurate() {
        JellyfinApiClient.MediaStreamInfo assSub = new JellyfinApiClient.MediaStreamInfo(
                "Subtitle", "ass", null, "jpn", "Japanese Styled", null,
                null, null, null, null, null, null, null,
                null, null, null, true, false, false, 2
        );
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m-vt", "Akira", "Movie", 1988, null, null, null, null,
                null, null, Collections.emptyList(), null, 74_000_000_000L,
                null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), eac3Audio(), assSub)
        );
        JellyfinApiClient.TranscodingInfoDetails ti = new JellyfinApiClient.TranscodingInfoDetails(
                "eac3", "h264", "ts", false, true, 6_500_000L, 24.0, 12.3,
                1920, 1080, 6, "vaapi", Collections.singletonList("SubtitleCodecNotSupported")
        );
        JellyfinApiClient.SessionInfo s = makeSession(
                "s-vt", "dev-vt", "Browser", "Jellyfin Web", "10.10.0",
                np, new JellyfinApiClient.PlayStateInfo(false, 10_000_000_000L, "Transcode", false, 1, 2), ti
        );

        PlaybackSession pb = PlaybackSession.fromSession(s);
        assertEquals(PlaybackSession.PlaybackMode.TRANSCODING, pb.getOverallMode());
        assertEquals(PlaybackSession.StreamMode.TRANSCODING, pb.getVideoMode());
        assertEquals(PlaybackSession.StreamMode.DIRECT_STREAM, pb.getAudioMode());
        assertEquals(PlaybackSession.SubtitleMode.BURNED_IN, pb.getSubtitleMode());
        assertEquals("ASS", pb.getSubtitle().getFormat());
        assertEquals("Internal", pb.getSubtitle().getSourceKind());
        assertEquals(Boolean.TRUE, pb.getHardwareAccel().getEnabled());
        assertEquals("VAAPI", pb.getHardwareAccel().getBackend());
        assertEquals("Not reported", pb.getHardwareAccel().getDecoder());
    }

    @Test
    public void playbackSession_externalSubtitleAndMissingMetadata_neverFabricates() {
        JellyfinApiClient.MediaStreamInfo extVtt = new JellyfinApiClient.MediaStreamInfo(
                "Subtitle", "webvtt", null, "eng", "External EN", null,
                null, null, null, null, null, null, null,
                null, null, null, false, false, true, 3
        );
        JellyfinApiClient.MediaStreamInfo bareHevc = new JellyfinApiClient.MediaStreamInfo(
                "Video", "hevc", null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, true, false, false, 0
        );
        JellyfinApiClient.MediaStreamInfo bareAudio = new JellyfinApiClient.MediaStreamInfo(
                "Audio", "eac3", null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, true, false, false, 1
        );
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "ep-1", "Pilot", "Episode", 2025, "ser-1", "Show", 1, 2,
                null, null, Collections.emptyList(), null, null,
                null, null, null, null,
                Arrays.asList(bareHevc, bareAudio, extVtt)
        );
        JellyfinApiClient.SessionInfo s = makeSession(
                "s-min", "dev-min", "TV", "Jellyfin", null,
                np, new JellyfinApiClient.PlayStateInfo(false, 0L, "DirectPlay", false, 1, 3), null
        );

        PlaybackSession pb = PlaybackSession.fromSession(s);
        assertEquals(PlaybackSession.PlaybackMode.DIRECT_PLAY, pb.getOverallMode());
        assertEquals("Unknown", pb.getSourceVideo().getHdrFormat());
        assertEquals("Unknown", pb.getSourceAudio().getChannelsLabel());
        assertFalse(pb.getSourceAudio().getDolbyAtmosExplicit());
        assertEquals("External", pb.getSubtitle().getSourceKind());
        assertEquals("VTT", pb.getSubtitle().getFormat());
        assertEquals(PlaybackSession.SubtitleMode.DIRECT, pb.getSubtitleMode());
        assertEquals("Unknown", pb.getDurationLabel());
        assertEquals("Unknown", pb.getRemainingLabel());
        assertTrue(pb.getMediaTitle().contains("S01E02"));
    }

    @Test
    public void playbackSession_explicitAtmosAndSoftwareTranscoding_detectedTruthfully() {
        JellyfinApiClient.MediaStreamInfo atmos = new JellyfinApiClient.MediaStreamInfo(
                "Audio", "truehd", "Dolby TrueHD + Atmos", "eng", "TrueHD 7.1 Atmos", null,
                null, null, null, null, null, null, 4_000_000L,
                8, "7.1", 48000, true, false, false, 1
        );
        assertTrue(PlaybackSession.isDolbyAtmosExplicit(atmos));
        assertFalse(PlaybackSession.isDolbyAtmosExplicit(eac3Audio()));

        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m-sw", "Dune 2", "Movie", 2024, null, null, null, null,
                null, null, Collections.emptyList(), null, 100_000_000_000L,
                null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), atmos)
        );
        JellyfinApiClient.TranscodingInfoDetails swTi = new JellyfinApiClient.TranscodingInfoDetails(
                "aac", "h264", "ts", false, false, 5_000_000L, 24.0, 80.0,
                1280, 720, 2, "none", Arrays.asList("VideoCodecNotSupported", "AudioCodecNotSupported")
        );
        JellyfinApiClient.SessionInfo s = makeSession(
                "s-sw", "dev-sw", "Phone", "Jellyfin Android", "2.6",
                np, new JellyfinApiClient.PlayStateInfo(true, 99_000_000_000L, "Transcode", false), swTi
        );
        PlaybackSession pb = PlaybackSession.fromSession(s);
        assertEquals(Boolean.FALSE, pb.getHardwareAccel().getEnabled());
        assertEquals("Software", pb.getHardwareAccel().getEncoder());
        assertEquals("7.1", pb.getSourceAudio().getChannelsLabel());
        assertEquals("2.0", pb.getOutputAudio().getChannelsLabel());
        assertEquals("Paused", pb.getConnectionState());
    }

    @Test
    public void playbackSession_hdrMapping_coversAllExplicitFormatsAndSdr() {
        assertEquals("Dolby Vision / HDR10", PlaybackSession.resolveStrictHdrFormat(
                new JellyfinApiClient.MediaStreamInfo("Video", "hevc", null, null, null, null, 3840, 2160, 10, "HDR", "DOVIWithHDR10", null, null, null, null, null, true, false, false)));
        assertEquals("HDR10+", PlaybackSession.resolveStrictHdrFormat(
                new JellyfinApiClient.MediaStreamInfo("Video", "hevc", null, null, null, null, 3840, 2160, 10, "HDR", "HDR10Plus", null, null, null, null, null, true, false, false)));
        assertEquals("HLG", PlaybackSession.resolveStrictHdrFormat(
                new JellyfinApiClient.MediaStreamInfo("Video", "hevc", null, null, null, null, 3840, 2160, 10, "HDR", "HLG", null, null, null, null, null, true, false, false)));
        assertEquals("SDR", PlaybackSession.resolveStrictHdrFormat(
                new JellyfinApiClient.MediaStreamInfo("Video", "h264", null, null, null, null, 1920, 1080, 8, "SDR", "SDR", null, null, null, null, null, true, false, false)));
    }

    @Test
    public void playbackSession_transcodeWithoutTranscodingInfo_selectedSrt_monoChannels_andDedup() {
        JellyfinApiClient.MediaStreamInfo mono = new JellyfinApiClient.MediaStreamInfo(
                "Audio", "aac", null, "eng", "Mono AAC", null,
                null, null, null, null, null, null, 96_000L,
                1, "mono", 48000, true, false, false, 1
        );
        JellyfinApiClient.MediaStreamInfo sub = new JellyfinApiClient.MediaStreamInfo(
                "Subtitle", "subrip", null, "eng", "English SRT", null,
                null, null, null, null, null, null, null,
                null, null, null, true, false, false, 2
        );
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m-mono", "Classic", "Movie", 1954, null, null, null, null,
                null, null, Collections.emptyList(), null, 60_000_000_000L,
                null, null, null, "mp4",
                Arrays.asList(mono, sub)
        );
        JellyfinApiClient.SessionInfo s1 = makeSession(
                "s-1", "dev-1", "TV A", "Jellyfin TV", "1.0",
                np, new JellyfinApiClient.PlayStateInfo(false, 6_000_000_000L, "Transcode", false, 1, 2), null
        );
        JellyfinApiClient.SessionInfo s1Dup = makeSession(
                "s-1", "dev-1", "TV A", "Jellyfin TV", "1.0",
                np, new JellyfinApiClient.PlayStateInfo(false, 6_000_000_000L, "Transcode", false, 1, 2), null
        );
        JellyfinApiClient.SessionInfo s2 = makeSession(
                "s-2", "dev-2", "Phone B", "Jellyfin Android", "2.6",
                new JellyfinApiClient.NowPlayingInfo(
                        "m-bare", "Mystery", "Movie", 2020, null, null, null, null,
                        null, null, Collections.emptyList(), null, null,
                        null, null, null, null, Collections.emptyList()
                ),
                new JellyfinApiClient.PlayStateInfo(false, 0L, "DirectPlay", false), null
        );

        PlaybackSession pb = PlaybackSession.fromSession(s1);
        assertEquals(PlaybackSession.PlaybackMode.TRANSCODING, pb.getOverallMode());
        assertEquals(PlaybackSession.StreamMode.UNKNOWN, pb.getVideoMode());
        assertEquals(PlaybackSession.StreamMode.UNKNOWN, pb.getAudioMode());
        assertEquals(PlaybackSession.SubtitleMode.DIRECT, pb.getSubtitleMode());
        assertEquals("1.0", pb.getSourceAudio().getChannelsLabel());
        assertEquals("Not reported", pb.getHardwareAccel().getBackend());

        assertEquals("Metadata unavailable", PlaybackSession.fromSession(s2).compactTechnicalSummary());
        assertEquals(2, DeviceCapabilityAnalyzer.deduplicateSessions(Arrays.asList(s1, s1Dup, s2)).size());

        // Verify distinct semantic colors for Direct Play, Direct Stream, Transcoding, HDR, Audio, Subtitle
        CharSequence colored = PlaybackSession.fromSession(
                makeSession(
                        "s-col", "dev-col", "TV", "Jellyfin TV", "1.0",
                        new JellyfinApiClient.NowPlayingInfo(
                                "m-col", "Dune", "Movie", 2021, null, null, null, null,
                                null, null, Collections.emptyList(), null, 90_000_000_000L,
                                null, null, null, "mkv",
                                Arrays.asList(hevcHdrVideo(), eac3Audio(), srtSub())
                        ),
                        new JellyfinApiClient.PlayStateInfo(false, 10_000_000_000L, "DirectPlay", false, 1, 2),
                        null
                )
        ).coloredTechnicalSummary();
        android.text.Spanned spanned = (android.text.Spanned) colored;
        android.text.style.ForegroundColorSpan[] spans =
                spanned.getSpans(0, spanned.length(), android.text.style.ForegroundColorSpan.class);
        boolean sawHdr = false;
        boolean sawAudio = false;
        boolean sawVideo = false;
        boolean sawRes = false;
        for (android.text.style.ForegroundColorSpan span : spans) {
            int c = span.getForegroundColor();
            if (c == PlaybackSession.COLOR_HDR) sawHdr = true;
            if (c == PlaybackSession.COLOR_AUDIO) sawAudio = true;
            if (c == PlaybackSession.COLOR_VIDEO) sawVideo = true;
            if (c == PlaybackSession.COLOR_RES) sawRes = true;
        }
        assertTrue(sawVideo);
        assertTrue(sawRes);
        assertTrue(sawHdr);
        assertTrue(sawAudio);
        assertEquals(0xFF22C55E, PlaybackSession.COLOR_DIRECT_PLAY);
        assertEquals(0xFFFACC15, PlaybackSession.COLOR_TRANSCODING);
        assertTrue(PlaybackSession.COLOR_VIDEO != PlaybackSession.COLOR_RES);
        assertTrue(PlaybackSession.COLOR_HDR != PlaybackSession.COLOR_SDR);
        assertTrue(PlaybackSession.COLOR_SDR != PlaybackSession.COLOR_MUTED);
        assertTrue(PlaybackSession.COLOR_SUB_DIRECT != PlaybackSession.COLOR_MUTED);

        // Verify aspect ratio resolution (explicit + computed) and truthful HDR/DV -> SDR detection
        assertEquals("16:9", PlaybackSession.resolveAspectRatio(hevcHdrVideo()));
        JellyfinApiClient.MediaStreamInfo scope = new JellyfinApiClient.MediaStreamInfo(
                "Video", "hevc", null, null, null, null,
                3840, 1600, 10, "HDR", "DOVIWithHDR10", null, null,
                null, null, null, true, false, false, 0, "2.40:1"
        );
        assertEquals("2.40:1", PlaybackSession.resolveAspectRatio(scope));
        assertEquals("Dolby Vision / HDR10 → SDR (tone-mapped)", PlaybackSession.resolveHdrConversionLabel(
                "Dolby Vision / HDR10", true, "H.264", Collections.emptyList()
        ));
        assertEquals("HDR10 → Transcoded (output HDR not reported)", PlaybackSession.resolveHdrConversionLabel(
                "HDR10", true, "HEVC", Collections.emptyList()
        ));
        assertEquals("HDR10 → SDR (tone-mapped)", PlaybackSession.resolveHdrConversionLabel(
                "HDR10", true, "HEVC", Collections.singletonList("VideoRangeTypeNotSupported")
        ));
    }
}
