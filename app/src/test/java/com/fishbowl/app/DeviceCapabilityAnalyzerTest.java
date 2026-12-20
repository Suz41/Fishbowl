package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.fishbowl.app.devices.CapabilityStatus;
import com.fishbowl.app.devices.ContainerCapability;
import com.fishbowl.app.devices.DataProvenance;
import com.fishbowl.app.devices.DeviceCapabilitiesSnapshot;
import com.fishbowl.app.devices.DeviceCapabilityAnalyzer;
import com.fishbowl.app.devices.DeviceCapabilityReport;
import com.fishbowl.app.devices.DeviceCapabilityStore;
import com.fishbowl.app.devices.LanDeviceProbeResult;
import com.fishbowl.app.devices.LocalAudioCodecProbe;
import com.fishbowl.app.devices.LocalDeviceHardwareSnapshot;
import com.fishbowl.app.devices.LocalVideoCodecProbe;
import com.fishbowl.app.devices.ObservedDeviceCapabilities;
import com.fishbowl.app.devices.PlaybackCompatibilityReport;
import com.fishbowl.app.devices.UserConfirmedDeviceSpecs;
import com.fishbowl.app.devices.VideoCodecCapability;
import com.fishbowl.app.devices.AudioCodecCapability;
import com.fishbowl.app.devices.HdrFormatCapability;
import com.fishbowl.app.devices.SubtitleCapability;
import com.fishbowl.app.jellyfin.JellyfinApiClient;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class DeviceCapabilityAnalyzerTest {

    @After
    public void tearDown() {
        DeviceCapabilityStore.clearMemoryCache();
    }

    private LocalDeviceHardwareSnapshot sampleAndroidSnapshot(boolean includeAtmosJoc) {
        Map<String, LocalVideoCodecProbe> v = new HashMap<>();
        v.put("h264", new LocalVideoCodecProbe("h264", "video/avc", true, "High", 8, 3840, 2160, 60.0));
        v.put("hevc", new LocalVideoCodecProbe("hevc", "video/hevc", true, "Main 10 HDR10", 10, 3840, 2160, 60.0));
        v.put("vp9", new LocalVideoCodecProbe("vp9", "video/x-vnd.on2.vp9", false, "Profile 0 (8-bit)", 8, 1920, 1080, 60.0));

        Map<String, LocalAudioCodecProbe> a = new HashMap<>();
        a.put("aac", new LocalAudioCodecProbe("aac", "audio/mp4a-latm", true, 6, Arrays.asList(44100, 48000)));
        a.put("eac3", new LocalAudioCodecProbe("eac3", "audio/eac3", true, 6, Collections.singletonList(48000)));

        Set<String> pt = new HashSet<>();
        pt.add("ac3");
        pt.add("eac3");
        if (includeAtmosJoc) pt.add("atmos");

        return new LocalDeviceHardwareSnapshot(
                "vivo", "I2219", "16",
                v, Collections.emptyList(), a, pt,
                6, Arrays.asList(44100, 48000), Arrays.asList("16-bit", "24-bit"),
                1080, 2408, 1080, 2408,
                Collections.singletonList("1080x2408"),
                Arrays.asList(60.0, 120.0), 120.0,
                true, false, false, true, true
        );
    }

    private JellyfinApiClient.MediaStreamInfo hevcHdrVideo() {
        return new JellyfinApiClient.MediaStreamInfo(
                "Video", "hevc", "Main 10", null, null, null,
                3840, 2160, 10, "HDR", "HDR10", 23.976, 15_000_000L,
                null, null, null, true, false, false
        );
    }

    private JellyfinApiClient.MediaStreamInfo eac3Audio(int channels) {
        return new JellyfinApiClient.MediaStreamInfo(
                "Audio", "eac3", null, "eng", "DD+ 5.1", null,
                null, null, null, null, null, null, 640_000L,
                channels, channels == 6 ? "5.1" : "2.0", 48000, true, false, false
        );
    }

    private JellyfinApiClient.MediaStreamInfo pgsSub() {
        return new JellyfinApiClient.MediaStreamInfo(
                "Subtitle", "pgssub", null, "eng", null, null,
                null, null, null, null, null, null, null,
                null, null, null, true, false, false
        );
    }

    private JellyfinApiClient.SessionInfo makeSession(
            String id,
            String deviceId,
            String deviceName,
            String client,
            String version,
            String endpoint,
            JellyfinApiClient.NowPlayingInfo np,
            JellyfinApiClient.PlayStateInfo ps,
            JellyfinApiClient.TranscodingInfoDetails ti,
            JellyfinApiClient.ClientProfileHints hints
    ) {
        return new JellyfinApiClient.SessionInfo(
                id, deviceId, deviceName, client, version, "u1", "admin",
                endpoint, true, "2026-12-19T12:00:00Z", System.currentTimeMillis(),
                true, np, ps,
                ti != null ? ti.getVideoCodec() : null,
                ti != null ? ti.getAudioCodec() : null,
                Collections.singletonList("Video"),
                Collections.singletonList("Play"),
                true, ti, hints
        );
    }

    @Test
    public void localAndroidClient_detectsHardwareAndDoesNotFabricateAtmos() {
        JellyfinApiClient.SessionInfo androidSession = makeSession(
                "s-android", JellyfinApiClient.FISHBOWL_DEVICE_ID, "I2219", "Fishbowl Android", "1.4.11",
                "127.0.0.1:45555", null, null, null, null
        );
        DeviceCapabilityReport report = DeviceCapabilityAnalyzer.analyze(
                androidSession, true, sampleAndroidSnapshot(false), null, null, null, System.currentTimeMillis()
        );

        VideoCodecCapability hevc = report.getVideoCodecs().stream().filter(c -> c.getCodecKey().equals("hevc")).findFirst().orElse(null);
        assertNotNull(hevc);
        assertEquals(CapabilityStatus.SUPPORTED, hevc.getStatus());
        assertEquals(DataProvenance.DETECTED, hevc.getProvenance());
        assertEquals("Hardware", hevc.getDecodingMode());
        assertEquals("10-bit", hevc.getMaxBitDepth());

        // E-AC3 alone MUST NOT mark Dolby Atmos supported!
        AudioCodecCapability atmos = report.getAudioCodecs().stream().filter(c -> c.getCodecKey().equals("atmos")).findFirst().orElse(null);
        assertNotNull(atmos);
        assertEquals(CapabilityStatus.UNKNOWN, atmos.getStatus());

        // HDR10 detected, HDR10+ false, Dolby Vision false, HLG true
        HdrFormatCapability hdr10 = report.getDisplay().getHdrFormats().stream().filter(h -> h.getFormatKey().equals("hdr10")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.SUPPORTED, hdr10.getStatus());
        HdrFormatCapability dv = report.getDisplay().getHdrFormats().stream().filter(h -> h.getFormatKey().equals("dolbyvision")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.UNSUPPORTED, dv.getStatus());

        // Now verify Atmos IS detected only when explicit JOC passthrough is present
        DeviceCapabilityReport jocReport = DeviceCapabilityAnalyzer.analyze(
                androidSession, true, sampleAndroidSnapshot(true), null, null, null, System.currentTimeMillis()
        );
        AudioCodecCapability jocAtmos = jocReport.getAudioCodecs().stream().filter(c -> c.getCodecKey().equals("atmos")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.SUPPORTED, jocAtmos.getStatus());
    }

    @Test
    public void samsungTizenClient_neverInheritsLocalAndroidSpecsAndHonorsUserConfirmedSpecs() {
        JellyfinApiClient.SessionInfo tvSession = makeSession(
                "s-tv", "tizen-tv-1", "Samsung QN90", "Jellyfin for Tizen", "0.1.0",
                "192.168.1.50:55555", null, null, null, null
        );

        Map<String, CapabilityStatus> manualVideo = Collections.singletonMap("hevc", CapabilityStatus.SUPPORTED);
        UserConfirmedDeviceSpecs specs = new UserConfirmedDeviceSpecs(
                "tizen-tv-1", manualVideo, Collections.emptyMap(), Collections.emptyMap(),
                Collections.emptyMap(), Collections.emptyMap(), "3840x2160", "E-AC3 via ARC", null, 123L
        );

        DeviceCapabilityReport report = DeviceCapabilityAnalyzer.analyze(
                tvSession, false, sampleAndroidSnapshot(true), specs, null, null, System.currentTimeMillis()
        );
        assertEquals("Samsung", report.getIdentity().getManufacturer());
        assertEquals("Tizen", report.getIdentity().getOsName());
        // Native resolution MUST remain Unknown (never phone's 1080x2408!)
        assertEquals("Unknown", report.getDisplay().getNativeResolution());
        assertEquals("3840x2160", report.getDisplay().getMaxOutputResolution());
        // AV1 / VP9 not reported -> Unknown
        VideoCodecCapability vp9 = report.getVideoCodecs().stream().filter(c -> c.getCodecKey().equals("vp9")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.UNKNOWN, vp9.getStatus());
        // User-confirmed HEVC marked USER_CONFIRMED
        VideoCodecCapability hevc = report.getVideoCodecs().stream().filter(c -> c.getCodecKey().equals("hevc")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.SUPPORTED, hevc.getStatus());
        assertEquals(DataProvenance.USER_CONFIRMED, hevc.getProvenance());
    }

    @Test
    public void browserDirectPlay_doesNotOverwriteDeviceCapabilitiesWithActivePlayback() {
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m1", "Dune", "Movie", 2021, null, null, null, null,
                null, null, Collections.emptyList(), null, 9_000_000_000L,
                null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), eac3Audio(6))
        );
        JellyfinApiClient.PlayStateInfo ps = new JellyfinApiClient.PlayStateInfo(false, 100L, "DirectPlay", false);
        JellyfinApiClient.SessionInfo session = makeSession(
                "s-web", "chrome-1", "Chrome", "Jellyfin Web", "10.10.0",
                "192.168.1.25:44000", np, ps, null, null
        );

        DeviceCapabilityReport report = DeviceCapabilityAnalyzer.analyze(session, false);
        assertEquals("Direct Play", report.getPlaybackCompatibility().getVerdictLabel());
        assertEquals(CapabilityStatus.SUPPORTED, report.getPlaybackCompatibility().getVerdictStatus());
        assertTrue(report.getPlaybackCompatibility().getAuthoritativeFromJellyfin());
        assertTrue(report.getPlaybackCompatibility().getSourceVideoCodec().contains("HEVC"));
        assertEquals("EAC3", report.getPlaybackCompatibility().getSourceAudioCodec());

        // Active playback MUST NOT overwrite persistent device capabilities or display specs.
        VideoCodecCapability hevc = report.getVideoCodecs().stream().filter(c -> c.getCodecKey().equals("hevc")).findFirst().orElse(null);
        assertNotNull(hevc);
        assertEquals(CapabilityStatus.PARTIAL, hevc.getStatus());
        assertEquals(DataProvenance.INFERRED, hevc.getProvenance());
        HdrFormatCapability hdr10 = report.getDisplay().getHdrFormats().stream().filter(h -> h.getFormatKey().equals("hdr10")).findFirst().orElse(null);
        assertNotNull(hdr10);
        assertEquals(CapabilityStatus.UNKNOWN, hdr10.getStatus());
        ContainerCapability mkv = report.getContainers().stream().filter(c -> c.getContainerKey().equals("mkv")).findFirst().orElse(null);
        assertNotNull(mkv);
        assertEquals(CapabilityStatus.PARTIAL, mkv.getStatus());
        assertEquals("Unknown", report.getDisplay().getNativeResolution());
    }

    @Test
    public void audioTranscoding_usesTranscodingInfoAuthoritativelyWithoutMutatingDeviceSpecs() {
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m2", "Heat", "Movie", 1995, null, null, null, null,
                null, null, Collections.emptyList(), null, 9_000_000_000L,
                null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), eac3Audio(6))
        );
        JellyfinApiClient.TranscodingInfoDetails ti = new JellyfinApiClient.TranscodingInfoDetails(
                "aac", "hevc", "ts", true, false, 8_000_000L, 24.0, 12.0,
                3840, 2160, 2, "none", Collections.singletonList("AudioCodecNotSupported")
        );
        JellyfinApiClient.SessionInfo session = makeSession(
                "s-aud", "browser-2", "Safari", "Jellyfin Web", "10.10.0",
                "192.168.1.22:41000", np,
                new JellyfinApiClient.PlayStateInfo(false, 100L, "Transcode", false),
                ti, null
        );

        DeviceCapabilityReport report = DeviceCapabilityAnalyzer.analyze(session, false);
        assertEquals("Audio Transcoding", report.getPlaybackCompatibility().getVerdictLabel());
        assertEquals("Transcoding", report.getPlaybackCompatibility().getPlayMethod());
        assertEquals("Direct Copy", report.getPlaybackCompatibility().getVideoAction());
        assertTrue(report.getPlaybackCompatibility().getAudioAction().contains("AAC"));
        assertTrue(report.getPlaybackCompatibility().getExplanation().contains("Audio format unsupported"));
        assertEquals("12.0%", report.getPlaybackCompatibility().getTranscodingProgress());

        // Safari baseline remains UNSUPPORTED (from Safari engine baseline), never altered to REPORTED by Now Playing.
        AudioCodecCapability eac3 = report.getAudioCodecs().stream().filter(c -> c.getCodecKey().equals("eac3")).findFirst().orElse(null);
        assertNotNull(eac3);
        assertEquals(DataProvenance.INFERRED, eac3.getProvenance());
    }

    @Test
    public void videoTranscodingAndSubtitleBurnIn_reportedClearlyWithoutMutatingDeviceSubtitles() {
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m3", "Anime Film", "Movie", 2024, null, null, null, null,
                null, null, Collections.emptyList(), null, 7_000_000_000L,
                null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), eac3Audio(2), pgsSub())
        );
        JellyfinApiClient.TranscodingInfoDetails ti = new JellyfinApiClient.TranscodingInfoDetails(
                "aac", "h264", "ts", false, true, 5_000_000L, 24.0, 5.0,
                1920, 1080, 2, "none", Arrays.asList("SubtitleCodecNotSupported", "VideoRangeTypeNotSupported")
        );
        JellyfinApiClient.SessionInfo session = makeSession(
                "s-sub", "browser-3", "Firefox", "Jellyfin Web", "10.10.0",
                "10.0.0.5:38000", np,
                new JellyfinApiClient.PlayStateInfo(false, 100L, "Transcode", false),
                ti, null
        );

        DeviceCapabilityReport report = DeviceCapabilityAnalyzer.analyze(session, false);
        assertEquals("Subtitle Burn-in", report.getPlaybackCompatibility().getVerdictLabel());
        assertEquals("Server-side burn-in", report.getPlaybackCompatibility().getSubtitleAction());
        assertTrue(report.getPlaybackCompatibility().getVideoAction().contains("Burn-in"));
        assertEquals("PGS", report.getPlaybackCompatibility().getSourceSubtitleFormat());
        assertEquals("5.0%", report.getPlaybackCompatibility().getTranscodingProgress());

        // Device subtitle baseline stays INFERRED and independent of live playback telemetry.
        SubtitleCapability pgs = report.getSubtitles().stream().filter(s -> s.getFormatKey().equals("pgs")).findFirst().orElse(null);
        assertNotNull(pgs);
        assertEquals(DataProvenance.INFERRED, pgs.getProvenance());
    }

    @Test
    public void multipleSessionsDeduplicatedAndCacheInvalidatesOnVersionChange() {
        JellyfinApiClient.SessionInfo oldS = makeSession("s1", "d1", "Phone", "Android", "1.0.0", "192.168.1.9", null, null, null, null);
        JellyfinApiClient.SessionInfo newerDup = makeSession("s1", "d1", "Phone", "Android", "1.0.0", "192.168.1.9",
                new JellyfinApiClient.NowPlayingInfo("m1", "Film", "Movie"), null, null, null);
        JellyfinApiClient.SessionInfo otherS = makeSession("s2", "d2", "TV", "Tizen", "0.1.0", "192.168.1.10", null, null, null, null);

        List<JellyfinApiClient.SessionInfo> deduped = DeviceCapabilityAnalyzer.deduplicateSessions(Arrays.asList(oldS, newerDup, otherS));
        assertEquals(2, deduped.size());
        assertNotNull(deduped.get(0).getNowPlaying());

        DeviceCapabilityReport r1 = DeviceCapabilityAnalyzer.analyze(oldS, false);
        DeviceCapabilityStore.putCachedReport(r1);
        assertNotNull(DeviceCapabilityStore.getCachedReport(r1.getIdentityKey(), "1.0.0", "s1", r1.getGeneratedAtMs() + 1000L));
        // Version change invalidates cache entry
        assertNull(DeviceCapabilityStore.getCachedReport(r1.getIdentityKey(), "1.1.0", "s1", r1.getGeneratedAtMs() + 1000L));
        // New sessionId invalidates cache entry
        assertNull(DeviceCapabilityStore.getCachedReport(r1.getIdentityKey(), "1.0.0", "s2", r1.getGeneratedAtMs() + 1000L));
    }

    @Test
    public void userSpecsPersistenceAndNonSensitiveSerializationRoundTrip() {
        Context ctx = RuntimeEnvironment.getApplication();
        UserConfirmedDeviceSpecs specs = new UserConfirmedDeviceSpecs(
                "tv-abc",
                Collections.singletonMap("av1", CapabilityStatus.SUPPORTED),
                Collections.singletonMap("dts", CapabilityStatus.UNSUPPORTED),
                Collections.singletonMap("dolbyvision", CapabilityStatus.SUPPORTED),
                Collections.singletonMap("ass", CapabilityStatus.PARTIAL),
                Collections.singletonMap("mkv", CapabilityStatus.SUPPORTED),
                "3840x2160", "ARC DD+", "Living room TV", 1000L
        );
        assertTrue(DeviceCapabilityStore.saveUserConfirmedSpecs(ctx, specs));
        UserConfirmedDeviceSpecs loaded = DeviceCapabilityStore.loadUserConfirmedSpecs(ctx, "tv-abc");
        assertNotNull(loaded);
        assertEquals(CapabilityStatus.SUPPORTED, loaded.getVideoCodecs().get("av1"));
        assertEquals(CapabilityStatus.UNSUPPORTED, loaded.getAudioCodecs().get("dts"));
        assertEquals("3840x2160", loaded.getMaxResolution());

        JellyfinApiClient.ClientProfileHints hints = new JellyfinApiClient.ClientProfileHints(
                20_000_000L,
                Collections.singleton("mkv"),
                Collections.singleton("h264"),
                Collections.singleton("aac"),
                Collections.singleton("srt"),
                Collections.singleton("ts"),
                Collections.emptySet(),
                Collections.singleton("pgs")
        );
        JellyfinApiClient.SessionInfo original = makeSession(
                "s-rt", "dev-rt", "Living Room TV", "Tizen", "0.2.0", "192.168.1.33:8096",
                null, null, null, hints
        );
        String json = JellyfinApiClient.serializeSessionInfoNonSensitive(original);
        assertFalse(json.toLowerCase().contains("api_token"));
        assertFalse(json.toLowerCase().contains("accesstoken"));

        JellyfinApiClient.SessionInfo parsed = JellyfinApiClient.parseSessionInfoJsonString(json);
        assertNotNull(parsed);
        assertEquals("dev-rt", parsed.getDeviceId());
        assertEquals("0.2.0", parsed.getApplicationVersion());
        assertNotNull(parsed.getClientProfileHints());
        assertTrue(parsed.getClientProfileHints().getDirectPlayVideoCodecs().contains("h264"));
        assertTrue(parsed.getClientProfileHints().getBurnInSubtitleFormats().contains("pgs"));
    }

    @Test
    public void unknownCapabilitiesNeverInventSpecs() {
        JellyfinApiClient.SessionInfo bare = new JellyfinApiClient.SessionInfo(
                "s-bare", "d-bare", "Unknown Box", "Custom Player", null, null, null,
                null, true, null, null, false, null, null, null, null
        );
        DeviceCapabilityReport report = DeviceCapabilityAnalyzer.analyze(bare, false);
        assertEquals("Unknown", report.getDisplay().getNativeResolution());
        assertEquals("Unknown", report.getAudioSummary().getMaxChannels());
        assertTrue(report.getVideoCodecs().stream().allMatch(v -> v.getStatus() == CapabilityStatus.UNKNOWN));
        assertTrue(report.getContainers().stream().allMatch(c -> c.getStatus() == CapabilityStatus.UNKNOWN));
        assertFalse(report.getPlaybackCompatibility().getHasActivePlayback());
    }

    @Test
    public void chromeBase64DeviceId_decodesRealOsAndProvidesHonestInferredBaseline() {
        String chromeDevId = "TW96aWxsYS81LjAgKFdpbmRvd3MgTlQgMTAuMDsgV2luNjQ7IHg2NCkgQXBwbGVXZWJLaXQvNTM3LjM2IChLSFRNTCwgbGlrZSBHZWNrbykgQ2hyb21lLzE1Ni4wLjAuMCBTYWZhcmkvNTM3LjM2fDE3OTMwODY2OTI5MDI1";
        JellyfinApiClient.SessionInfo chrome = makeSession(
                "s-ch", chromeDevId, "Chrome", "Jellyfin Web", "12.4.0",
                "10.117.71.48", null, null, null, null
        );
        DeviceCapabilityReport report = DeviceCapabilityAnalyzer.analyze(chrome, false);
        assertEquals("Windows", report.getIdentity().getOsName());
        assertEquals("10/11 (NT 10.0), x64", report.getIdentity().getOsVersion());
        assertEquals("Chrome 156.0.0.0", report.getIdentity().getDecodedRuntime());
        assertEquals("Web Browser (Desktop)", report.getIdentity().getCategory());

        VideoCodecCapability h264 = report.getVideoCodecs().stream().filter(v -> v.getCodecKey().equals("h264")).findFirst().orElse(null);
        assertNotNull(h264);
        assertEquals(CapabilityStatus.SUPPORTED, h264.getStatus());
        assertEquals(DataProvenance.INFERRED, h264.getProvenance());

        VideoCodecCapability hevc = report.getVideoCodecs().stream().filter(v -> v.getCodecKey().equals("hevc")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.PARTIAL, hevc.getStatus());
        assertEquals(DataProvenance.INFERRED, hevc.getProvenance());

        AudioCodecCapability atmos = report.getAudioCodecs().stream().filter(a -> a.getCodecKey().equals("atmos")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.UNKNOWN, atmos.getStatus());
        assertEquals("Unknown", report.getDisplay().getNativeResolution());
        assertEquals(CapabilityStatus.SUPPORTED, report.getAudioSummary().getStereo());
    }

    @Test
    public void jellyfinMediaPlayerBase64DeviceId_decodesAndInfersMpvBaselineWithoutAtmos() {
        String jmpDevId = "SmVsbHlmaW5NZWRpYVBsYXllciAxLjEyLjAgKHdpbmRvd3MteDg2XzY0IDEwKXwxNzk3NjgxMTA3Njg1";
        JellyfinApiClient.SessionInfo jmp = makeSession(
                "s-jmp", jmpDevId, "DESKTOP-RBJLNPU", "Jellyfin Media Player", "1.12.0",
                "192.168.1.40", null, null, null, null
        );
        DeviceCapabilityReport report = DeviceCapabilityAnalyzer.analyze(jmp, false);
        assertEquals("Windows", report.getIdentity().getOsName());
        assertEquals("10 (x86_64)", report.getIdentity().getOsVersion());
        assertEquals("Jellyfin Media Player 1.12.0", report.getIdentity().getDecodedRuntime());
        assertEquals("Desktop Player", report.getIdentity().getCategory());

        VideoCodecCapability hevc = report.getVideoCodecs().stream().filter(v -> v.getCodecKey().equals("hevc")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.SUPPORTED, hevc.getStatus());
        assertEquals(DataProvenance.INFERRED, hevc.getProvenance());
        AudioCodecCapability truehd = report.getAudioCodecs().stream().filter(a -> a.getCodecKey().equals("truehd")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.SUPPORTED, truehd.getStatus());
        assertEquals(DataProvenance.INFERRED, truehd.getProvenance());
        // Atmos and panel HDR MUST stay Unknown!
        AudioCodecCapability atmos = report.getAudioCodecs().stream().filter(a -> a.getCodecKey().equals("atmos")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.UNKNOWN, atmos.getStatus());
        assertEquals("Unknown", report.getDisplay().getNativeResolution());
    }

    @Test
    public void observedPlaybackRemainsDistinguishableAndNeverOverwritesInferredDeviceSpecs() {
        Context ctx = RuntimeEnvironment.getApplication();
        String chromeDevId = "obs-chrome-dev";
        JellyfinApiClient.MediaStreamInfo h264Stream = new JellyfinApiClient.MediaStreamInfo(
                "Video", "h264", "Main", null, null, null, 1920, 872, 8, "SDR", "SDR", 25.0, 2_500_000L,
                null, null, null, true, false, false
        );
        JellyfinApiClient.MediaStreamInfo aacStream = new JellyfinApiClient.MediaStreamInfo(
                "Audio", "aac", "HE-AAC", "hin", null, null, null, null, null, null, null, null, 128_000L,
                2, "stereo", 48000, true, false, false
        );
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "u1", "Ugramm", "Movie", 2014, null, null, null, null, null, null,
                Collections.emptyList(), null, 78_265_600_000L, null, null, null, "mkv",
                Arrays.asList(h264Stream, aacStream)
        );
        JellyfinApiClient.SessionInfo playing = makeSession(
                "s-obs-1", chromeDevId, "Chrome", "Jellyfin Web", "12.4.0", "10.117.71.48",
                np, new JellyfinApiClient.PlayStateInfo(false, 100L, "DirectStream", false),
                new JellyfinApiClient.TranscodingInfoDetails(
                        "aac", "h264", "mp4", true, true, 2_700_000L, 25.0, 10.0, 1920, 872, 2, "none",
                        Collections.singletonList("ContainerNotSupported")
                ), null
        );
        DeviceCapabilityStore.recordPlaybackObservation(ctx, playing);

        JellyfinApiClient.SessionInfo idleLater = makeSession(
                "s-obs-2", chromeDevId, "Chrome", "Jellyfin Web", "12.4.0", "10.117.71.48",
                null, null, null, null
        );
        ObservedDeviceCapabilities obs = DeviceCapabilityStore.loadObservedCapabilities(ctx, chromeDevId, "12.4.0");
        assertNotNull(obs);
        DeviceCapabilitiesSnapshot snapshot = DeviceCapabilityAnalyzer.analyzeDeviceCapabilities(
                idleLater, false, null, null, null, obs, System.currentTimeMillis()
        );
        VideoCodecCapability h264 = snapshot.getVideoCodecs().stream().filter(v -> v.getCodecKey().equals("h264")).findFirst().orElse(null);
        assertNotNull(h264);
        assertEquals(DataProvenance.INFERRED, h264.getProvenance());
        assertNotNull(snapshot.getObservedHistory());
        assertEquals(CapabilityStatus.SUPPORTED, snapshot.getObservedHistory().getVideoCodecs().get("h264"));
        assertNull(DeviceCapabilityStore.loadObservedCapabilities(ctx, chromeDevId, "12.5.0"));
    }

    private LanDeviceProbeResult sampleTvLanProbe() {
        Map<String, CapabilityStatus> v = new HashMap<>();
        v.put("h264", CapabilityStatus.SUPPORTED);
        v.put("hevc", CapabilityStatus.SUPPORTED);
        Map<String, CapabilityStatus> a = new HashMap<>();
        a.put("aac", CapabilityStatus.SUPPORTED);
        a.put("eac3", CapabilityStatus.SUPPORTED);
        Map<String, CapabilityStatus> h = new HashMap<>();
        h.put("hdr10", CapabilityStatus.SUPPORTED);
        h.put("hlg", CapabilityStatus.SUPPORTED);
        Map<String, CapabilityStatus> c = new HashMap<>();
        c.put("mkv", CapabilityStatus.SUPPORTED);
        c.put("mp4", CapabilityStatus.SUPPORTED);
        return new LanDeviceProbeResult(
                "192.168.1.50", "Samsung QN90", "Samsung", "QA55QN90", "Tizen",
                Collections.singletonList("Samsung Tizen API (:8001)"),
                "3840x2160", v, a, h, c, Collections.emptyList(), Collections.emptyList(), null
        );
    }

    @Test
    public void scenario1to4_tvIdlePlayStopAndSwitchMovie_keepsDeviceInfoImmutableAndUpdatesOnlyNowPlaying() {
        Context ctx = RuntimeEnvironment.getApplication();
        LanDeviceProbeResult tvProbe = sampleTvLanProbe();
        DeviceCapabilityStore.saveLanProbeResult(ctx, "tv-qn90", tvProbe);
        long t0 = 1_700_000_000_000L;

        // Scenario 1: Connected TV with no active playback
        JellyfinApiClient.SessionInfo idleTv = makeSession(
                "s-tv-1", "tv-qn90", "Samsung QN90", "Jellyfin for Tizen", "0.2.0",
                "192.168.1.50:55555", null, null, null, null
        );
        DeviceCapabilitiesSnapshot idleDeviceCaps = DeviceCapabilityAnalyzer.analyzeDeviceCapabilities(
                idleTv, false, null, null, tvProbe, null, t0
        );
        PlaybackCompatibilityReport idlePlayback = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(idleTv);
        assertFalse(idlePlayback.getHasActivePlayback());
        assertEquals("Nothing Playing", idlePlayback.getVerdictLabel());
        assertEquals("Idle", idlePlayback.getPlaybackStatus());
        assertEquals("Samsung", idleDeviceCaps.getIdentity().getManufacturer());
        assertEquals("3840x2160", idleDeviceCaps.getDisplay().getNativeResolution());

        // Scenario 2: TV playing Movie A (with selected subtitle & audio track indices)
        JellyfinApiClient.MediaStreamInfo movieVideo = new JellyfinApiClient.MediaStreamInfo(
                "Video", "av1", "Main", null, null, null, 1920, 1080, 8,
                "SDR", "SDR", 24.0, 12_500_000L, null, null, null, true, false, false, 0
        );
        JellyfinApiClient.MediaStreamInfo movieAudio = new JellyfinApiClient.MediaStreamInfo(
                "Audio", "dts", null, "eng", "English DTS 5.1", null, null, null, null,
                null, null, null, 1_536_000L, 6, "5.1", 48000, false, false, false, 1
        );
        JellyfinApiClient.MediaStreamInfo movieSub = new JellyfinApiClient.MediaStreamInfo(
                "Subtitle", "subrip", null, "eng", "English SRT", "English (SRT)", null, null, null,
                null, null, null, null, null, null, null, false, false, true, 2
        );
        JellyfinApiClient.NowPlayingInfo movieA = new JellyfinApiClient.NowPlayingInfo(
                "mov-a", "Blade Runner 2049", "Movie", 2017, null, null, null, null, null, null,
                Collections.emptyList(), null, 98_000_000_000L, null, null, null, "mkv",
                Arrays.asList(movieVideo, movieAudio, movieSub)
        );
        JellyfinApiClient.PlayStateInfo psA = new JellyfinApiClient.PlayStateInfo(
                false, 12_000_000_000L, "DirectPlay", false, 1, 2
        );
        JellyfinApiClient.SessionInfo playingA = makeSession(
                "s-tv-1", "tv-qn90", "Samsung QN90", "Jellyfin for Tizen", "0.2.0",
                "192.168.1.50:55555", movieA, psA, null, null
        );
        DeviceCapabilitiesSnapshot playingDeviceCaps = DeviceCapabilityAnalyzer.analyzeDeviceCapabilities(
                playingA, false, null, null, tvProbe, null, t0
        );
        PlaybackCompatibilityReport playingNow = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(playingA);

        assertEquals(idleDeviceCaps, playingDeviceCaps);
        assertEquals("3840x2160", playingDeviceCaps.getDisplay().getNativeResolution());
        VideoCodecCapability av1 = playingDeviceCaps.getVideoCodecs().stream().filter(c -> c.getCodecKey().equals("av1")).findFirst().orElse(null);
        assertNotNull(av1);
        assertEquals(CapabilityStatus.UNKNOWN, av1.getStatus());

        assertTrue(playingNow.getHasActivePlayback());
        assertEquals("Blade Runner 2049 (2017)", playingNow.getMediaTitle());
        assertEquals("Playing", playingNow.getPlaybackStatus());
        assertEquals("00:20:00", playingNow.getPlaybackPosition());
        assertEquals("02:43:20", playingNow.getPlaybackDuration());
        assertTrue(playingNow.getSourceVideoCodec().contains("AV1"));
        assertTrue(playingNow.getSourceResolution().contains("1920x1080"));
        assertEquals("12.5 Mbps", playingNow.getSourceVideoBitrate());
        assertEquals("24 fps", playingNow.getSourceFrameRate());
        assertEquals("DTS", playingNow.getSourceAudioCodec());
        assertEquals("5.1", playingNow.getSourceAudioChannels());
        assertEquals("1.5 Mbps", playingNow.getSourceAudioBitrate());
        assertEquals("English (SRT)", playingNow.getSelectedSubtitleTrack());
        assertEquals("SRT", playingNow.getSourceSubtitleFormat());
        assertEquals("Direct Play", playingNow.getPlayMethod());

        // Scenario 3: Playback stops -> Now Playing clears without deleting device capabilities
        DeviceCapabilityStore.recordPlaybackObservation(ctx, playingA);
        assertNotNull(DeviceCapabilityStore.loadLanProbeResult(ctx, "tv-qn90"));
        PlaybackCompatibilityReport stoppedNow = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(idleTv);
        assertFalse(stoppedNow.getHasActivePlayback());
        assertEquals("Idle", stoppedNow.getPlaybackStatus());
        DeviceCapabilitiesSnapshot afterStopCaps = DeviceCapabilityAnalyzer.analyzeDeviceCapabilities(
                idleTv, false, null, null, tvProbe, null, t0
        );
        assertEquals(idleDeviceCaps, afterStopCaps);

        // Scenario 4: Different movie starts (with subtitles disabled via index -1) -> only Now Playing updates
        JellyfinApiClient.NowPlayingInfo movieB = new JellyfinApiClient.NowPlayingInfo(
                "mov-b", "Arrival", "Movie", 2016, null, null, null, null, null, null,
                Collections.emptyList(), null, 69_600_000_000L, null, null, null, "mp4",
                Arrays.asList(hevcHdrVideo(), eac3Audio(6), movieSub)
        );
        JellyfinApiClient.SessionInfo playingB = makeSession(
                "s-tv-1", "tv-qn90", "Samsung QN90", "Jellyfin for Tizen", "0.2.0",
                "192.168.1.50:55555", movieB,
                new JellyfinApiClient.PlayStateInfo(true, 6_000_000_000L, "DirectStream", false, 0, -1),
                null, null
        );
        PlaybackCompatibilityReport nowB = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(playingB);
        assertTrue(nowB.getHasActivePlayback());
        assertEquals("Arrival (2016)", nowB.getMediaTitle());
        assertEquals("Paused", nowB.getPlaybackStatus());
        assertEquals("Direct Stream", nowB.getPlayMethod());
        assertEquals("None", nowB.getSelectedSubtitleTrack());
        assertEquals("None", nowB.getSourceSubtitleFormat());
        assertEquals(idleDeviceCaps, DeviceCapabilityAnalyzer.analyzeDeviceCapabilities(playingB, false, null, null, tvProbe, null, t0));
    }

    @Test
    public void scenario5and6_unknownDeviceSpecsNeverInventedAndMultipleDevicesIsolated() {
        // Scenario 5: Device with no hardware/LAN/profile info stays Unknown even while playing 4K HDR HEVC
        JellyfinApiClient.NowPlayingInfo np4k = new JellyfinApiClient.NowPlayingInfo(
                "m4k", "Interstellar", "Movie", 2014, null, null, null, null, null, null,
                Collections.emptyList(), null, 100_000_000_000L, null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), eac3Audio(6))
        );
        JellyfinApiClient.SessionInfo mysteryBox = makeSession(
                "s-m1", "mystery-1", "Living Room Box", "Custom Client", "1.0",
                null, np4k, new JellyfinApiClient.PlayStateInfo(false, 100L, "DirectPlay", false), null, null
        );
        DeviceCapabilitiesSnapshot mysteryCaps = DeviceCapabilityAnalyzer.analyzeDeviceCapabilities(mysteryBox, false);
        assertEquals("Unknown", mysteryCaps.getIdentity().getManufacturer());
        assertEquals("Unknown", mysteryCaps.getIdentity().getModel());
        assertEquals("Unknown", mysteryCaps.getIdentity().getOsName());
        assertEquals("Unknown", mysteryCaps.getDisplay().getNativeResolution());
        assertEquals("Unknown", mysteryCaps.getDisplay().getRefreshRates());
        assertEquals("Unknown", mysteryCaps.getDisplay().getColourDepths());
        assertEquals("Unknown", mysteryCaps.getDisplay().getColourGamuts());
        assertTrue(mysteryCaps.getVideoCodecs().stream().allMatch(v -> v.getStatus() == CapabilityStatus.UNKNOWN));

        // Scenario 6: Multiple connected devices remain strictly isolated
        JellyfinApiClient.SessionInfo phoneSession = makeSession(
                "s-phone", JellyfinApiClient.FISHBOWL_DEVICE_ID, "I2219", "Fishbowl Android", "1.4.11",
                "127.0.0.1:45555", null, null, null, null
        );
        DeviceCapabilityReport phoneReport = DeviceCapabilityAnalyzer.analyze(
                phoneSession, true, sampleAndroidSnapshot(false)
        );
        DeviceCapabilityReport mysteryReport = DeviceCapabilityAnalyzer.analyze(mysteryBox, false);

        assertEquals("1080x2408", phoneReport.getDisplay().getNativeResolution());
        assertFalse(phoneReport.getPlaybackCompatibility().getHasActivePlayback());
        assertEquals("Unknown", mysteryReport.getDisplay().getNativeResolution());
        assertTrue(mysteryReport.getPlaybackCompatibility().getHasActivePlayback());
        assertEquals("Interstellar (2014)", mysteryReport.getPlaybackCompatibility().getMediaTitle());
    }

    @Test
    public void scenario7_playbackObservationAndRefreshNeverInvalidateCachedDeviceSnapshot() {
        Context ctx = RuntimeEnvironment.getApplication();
        long t0 = 1_700_000_000_000L;
        JellyfinApiClient.SessionInfo idleTv = makeSession(
                "s-ref-1", "tv-cache-1", "LG C3", "Jellyfin for webOS", "1.0.0",
                "192.168.1.77:3000", null, null, null, null
        );
        DeviceCapabilitiesSnapshot cached = DeviceCapabilityAnalyzer.analyzeDeviceCapabilities(
                idleTv, false, null, null, sampleTvLanProbe(), null, t0
        );
        DeviceCapabilityStore.putCachedDeviceSnapshot(cached);
        assertNotNull(DeviceCapabilityStore.getCachedDeviceSnapshot(cached.getIdentityKey(), "1.0.0", t0 + 1_000L));

        // Playback starts and recordPlaybackObservation is called on playback refresh -> Device cache MUST remain valid!
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "m-ref", "Top Gun", "Movie", 2022, null, null, null, null, null, null,
                Collections.emptyList(), null, 50_000_000_000L, null, null, null, "mkv",
                Arrays.asList(hevcHdrVideo(), eac3Audio(6))
        );
        JellyfinApiClient.SessionInfo playingTv = makeSession(
                "s-ref-2", "tv-cache-1", "LG C3", "Jellyfin for webOS", "1.0.0",
                "192.168.1.77:3000", np, new JellyfinApiClient.PlayStateInfo(false, 500L, "DirectPlay", false), null, null
        );
        DeviceCapabilityStore.recordPlaybackObservation(ctx, playingTv);
        PlaybackCompatibilityReport pb = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(playingTv);

        assertTrue(pb.getHasActivePlayback());
        // Cached device snapshot must still be intact across sessionId/playback change without hardware/LAN rediscovery
        DeviceCapabilitiesSnapshot afterPlaybackRefresh = DeviceCapabilityStore.getCachedDeviceSnapshot(cached.getIdentityKey(), "1.0.0", t0 + 2_000L);
        assertNotNull(afterPlaybackRefresh);
        assertEquals(cached, afterPlaybackRefresh);
    }
}
