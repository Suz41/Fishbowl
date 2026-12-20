package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.fishbowl.app.devices.CapabilityStatus;
import com.fishbowl.app.devices.DataProvenance;
import com.fishbowl.app.devices.DeviceCapabilityAnalyzer;
import com.fishbowl.app.devices.DeviceCapabilityReport;
import com.fishbowl.app.devices.DeviceCapabilityStore;
import com.fishbowl.app.devices.LocalAudioCodecProbe;
import com.fishbowl.app.devices.LocalDeviceHardwareSnapshot;
import com.fishbowl.app.devices.LocalVideoCodecProbe;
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
    public void browserDirectPlay_marksActiveCodecContainerAndHdrCurrentlyUsed() {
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

        VideoCodecCapability hevc = report.getVideoCodecs().stream().filter(c -> c.getCodecKey().equals("hevc")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.CURRENTLY_USED, hevc.getStatus());
        HdrFormatCapability hdr10 = report.getDisplay().getHdrFormats().stream().filter(h -> h.getFormatKey().equals("hdr10")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.CURRENTLY_USED, hdr10.getStatus());
    }

    @Test
    public void audioTranscoding_usesTranscodingInfoAuthoritatively() {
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
        assertEquals("Direct Copy", report.getPlaybackCompatibility().getVideoAction());
        assertTrue(report.getPlaybackCompatibility().getAudioAction().contains("AAC"));
        assertTrue(report.getPlaybackCompatibility().getExplanation().contains("Audio format unsupported"));
        AudioCodecCapability eac3 = report.getAudioCodecs().stream().filter(c -> c.getCodecKey().equals("eac3")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.UNSUPPORTED, eac3.getStatus());
    }

    @Test
    public void videoTranscodingAndSubtitleBurnIn_reportedClearly() {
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
        SubtitleCapability pgs = report.getSubtitles().stream().filter(s -> s.getFormatKey().equals("pgs")).findFirst().orElse(null);
        assertEquals("Server-side burn-in", pgs.getRenderingMethod());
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
    public void observedPlaybackPersistsAcrossIdleAndUpgradesInferredToReported() {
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
        com.fishbowl.app.devices.ObservedDeviceCapabilities obs = DeviceCapabilityStore.loadObservedCapabilities(ctx, chromeDevId, "12.4.0");
        assertNotNull(obs);
        DeviceCapabilityReport report = DeviceCapabilityAnalyzer.analyze(
                idleLater, false, null, null, null, null, System.currentTimeMillis(), obs
        );
        VideoCodecCapability h264 = report.getVideoCodecs().stream().filter(v -> v.getCodecKey().equals("h264")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.SUPPORTED, h264.getStatus());
        assertEquals(DataProvenance.REPORTED, h264.getProvenance());
        assertNull(DeviceCapabilityStore.loadObservedCapabilities(ctx, chromeDevId, "12.5.0"));
    }
}
