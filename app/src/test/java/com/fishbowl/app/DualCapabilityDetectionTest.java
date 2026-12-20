package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.fishbowl.app.devices.CapabilitySource;
import com.fishbowl.app.devices.DeviceCapabilityStore;
import com.fishbowl.app.devices.JellyfinPlaybackDetector;
import com.fishbowl.app.devices.JellyfinPlaybackInfo;
import com.fishbowl.app.devices.LanDeviceProbeResult;
import com.fishbowl.app.devices.NativeDeviceDetector;
import com.fishbowl.app.devices.NativeHardwareInfo;
import com.fishbowl.app.devices.RemoteCapabilityReceiver;
import com.fishbowl.app.devices.RemoteNativeDeviceReport;
import com.fishbowl.app.devices.VerifiedSupport;
import com.fishbowl.app.jellyfin.JellyfinApiClient;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class DualCapabilityDetectionTest {

    @Test
    public void remoteTizenLanProbe_doesNotFabricateHdrRefreshColourOrDecoders() {
        LanDeviceProbeResult tizenProbe = new LanDeviceProbeResult(
                "192.168.1.50", "Samsung Q60T", "Samsung", "QA55Q60T", "Tizen",
                Collections.singletonList("Samsung Tizen API (:8001)"),
                "3840x2160",
                Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(),
                Collections.emptyList(), Collections.emptyList(), null
        );

        NativeHardwareInfo hw = NativeDeviceDetector.fromVerifiedLanProbe("tizen-1", tizenProbe, 12345L);
        assertEquals(CapabilitySource.NATIVE_OS_TIZEN_LAN, hw.getSource());
        assertEquals("Samsung", hw.getManufacturer());
        assertEquals("QA55Q60T", hw.getModel());
        assertEquals("Tizen", hw.getOsName());
        assertEquals(NativeDeviceDetector.NOT_EXPOSED, hw.getOsVersion());
        assertEquals("3840x2160", hw.getPhysicalDisplayResolution());
        assertEquals(NativeDeviceDetector.NOT_EXPOSED, hw.getCurrentDisplayResolution());
        assertEquals(NativeDeviceDetector.NOT_EXPOSED, hw.getSupportedRefreshRates());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getHdrSupported());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getHdr10());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getHdr10Plus());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getDolbyVision());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getHlg());
        assertEquals(NativeDeviceDetector.NOT_EXPOSED, hw.getDisplayColourModes());
        assertEquals(NativeDeviceDetector.NOT_EXPOSED, hw.getColourDepth());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getWideColorGamut());
        assertTrue(hw.getHardwareVideoDecoders().isEmpty());
        assertTrue(hw.getHardwareAudioDecoders().isEmpty());
    }

    @Test
    public void remoteClientReport_tizen55Payload_mapsVerifiedFieldsAndKeepsUnexposedNullsHonest() {
        Context ctx = RuntimeEnvironment.getApplication();
        String json = "{"
                + "\"schemaVersion\":1,"
                + "\"deviceId\":\"tv-tizen-55\","
                + "\"sessionId\":\"sess-99\","
                + "\"clientPlatform\":\"Samsung Tizen TV\","
                + "\"manufacturer\":\"Samsung\","
                + "\"model\":\"QA55Q60TAKXXL\","
                + "\"modelCode\":\"20_KANTS2_UHD\","
                + "\"osName\":\"Tizen\","
                + "\"osVersion\":\"5.5\","
                + "\"firmwareVersion\":\"T-NKLAKUC-2501.1\","
                + "\"physicalDisplayResolution\":\"UHD / 4K panel (isUdPanelSupported=true)\","
                + "\"currentDisplayResolution\":\"1920x1080 (Tizen UI canvas)\","
                + "\"panelTypeLabel\":\"Non-OLED\","
                + "\"hdrSupported\":true,"
                + "\"hdr10\":null,"
                + "\"hdr10Plus\":null,"
                + "\"dolbyVision\":null,"
                + "\"hlg\":null,"
                + "\"colourDepth\":null,"
                + "\"wideColorGamut\":null"
                + "}";
        RemoteNativeDeviceReport parsed = RemoteCapabilityReceiver.parseAndValidateReportJson(json, 5555L);
        assertNotNull(parsed);
        assertTrue(DeviceCapabilityStore.saveRemoteNativeReport(ctx, parsed));

        RemoteNativeDeviceReport byDevice = DeviceCapabilityStore.loadRemoteNativeReport(ctx, "tv-tizen-55");
        RemoteNativeDeviceReport bySession = DeviceCapabilityStore.loadRemoteNativeReport(ctx, "sess-99");
        assertNotNull(byDevice);
        assertNotNull(bySession);

        NativeHardwareInfo hw = NativeDeviceDetector.fromRemoteClientReport(byDevice);
        assertEquals(CapabilitySource.NATIVE_OS_REMOTE, hw.getSource());
        assertEquals("Samsung", hw.getManufacturer());
        assertTrue(hw.getModel().contains("QA55Q60TAKXXL"));
        assertEquals("Tizen", hw.getOsName());
        assertEquals("5.5", hw.getOsVersion());
        assertEquals("T-NKLAKUC-2501.1", hw.getFirmwareVersion());
        assertEquals("Non-OLED", hw.getPanelTypeLabel());
        assertEquals("UHD / 4K panel (isUdPanelSupported=true)", hw.getPhysicalDisplayResolution());
        assertEquals("1920x1080 (Tizen UI canvas)", hw.getCurrentDisplayResolution());
        assertEquals(VerifiedSupport.YES, hw.getHdrSupported());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getHdr10());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getHdr10Plus());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getDolbyVision());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getHlg());
        assertEquals(NativeDeviceDetector.NOT_EXPOSED, hw.getSupportedRefreshRates());
        assertEquals(NativeDeviceDetector.NOT_EXPOSED, hw.getColourDepth());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getWideColorGamut());
    }

    @Test
    public void jellyfinPlaybackDetector_separatesMediaHdrAndTranscodedOutputResolutionFromDisplay() {
        JellyfinApiClient.MediaStreamInfo video = new JellyfinApiClient.MediaStreamInfo(
                "Video", "hevc", "Main 10", null, null, null,
                3840, 2160, 10, "HDR", "HDR10", 23.976, 18_000_000L,
                null, null, null, true, false, false, 0
        );
        JellyfinApiClient.MediaStreamInfo audio = new JellyfinApiClient.MediaStreamInfo(
                "Audio", "eac3", null, "eng", "DD+ 5.1", null,
                null, null, null, null, null, null, 640_000L,
                6, "5.1", 48000, true, false, false, 1
        );
        JellyfinApiClient.MediaStreamInfo sub = new JellyfinApiClient.MediaStreamInfo(
                "Subtitle", "subrip", null, "eng", "English", "English (SRT)",
                null, null, null, null, null, null, null,
                null, null, null, false, false, true, 2
        );
        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "mov-1", "Dune", "Movie", 2021, null, null, null, null, null, null,
                Collections.emptyList(), null, 93_000_000_000L, null, null, null, "mkv",
                java.util.Arrays.asList(video, audio, sub)
        );
        JellyfinApiClient.TranscodingInfoDetails ti = new JellyfinApiClient.TranscodingInfoDetails(
                "aac", "h264", "ts", false, false, 8_000_000L, 24.0, 34.2,
                1920, 1080, 2, "none", Collections.singletonList("VideoRangeTypeNotSupported")
        );
        JellyfinApiClient.ClientProfileHints hints = new JellyfinApiClient.ClientProfileHints(
                20_000_000L, Collections.singleton("mp4"), Collections.singleton("h264"),
                Collections.singleton("aac"), Collections.singleton("srt"),
                Collections.emptySet(), Collections.emptySet(), Collections.emptySet()
        );
        JellyfinApiClient.SessionInfo session = new JellyfinApiClient.SessionInfo(
                "s1", "tv-remote", "Samsung TV", "Jellyfin Tizen", "1.0.0", "u1", "suz",
                "192.168.1.50:5000", true, null, null, true, np,
                new JellyfinApiClient.PlayStateInfo(false, 18_000_000_000L, "Transcode", false, 1, 2),
                "h264", "aac", Collections.singletonList("Video"), Collections.emptyList(), true, ti, hints
        );

        JellyfinPlaybackInfo pb = JellyfinPlaybackDetector.detectFromSession(session);
        assertTrue(pb.getHasActivePlayback());
        assertEquals("Samsung TV", pb.getClientDeviceName());
        assertEquals("Jellyfin Tizen", pb.getClientAppName());
        assertEquals("1.0.0", pb.getClientAppVersion());
        assertEquals("suz", pb.getConnectedUsername());
        assertEquals("Dune (2021)", pb.getMediaTitle());
        assertEquals("3840x2160", pb.getSourceVideoResolution());
        assertEquals("1920x1080 (Transcoded)", pb.getActualOutputResolution());
        assertEquals("HDR10", pb.getMediaHdrFormat());
        assertEquals("EAC3 · 5.1", pb.getAudioCodecAndChannels());
        assertEquals("SRT", pb.getSubtitleFormat());
        assertEquals("Transcoding", pb.getPlayMethod());
        assertEquals("34.2%", pb.getTranscodingProgress());
        assertTrue(pb.getTranscodingReason().contains("dynamic range"));
        assertNotNull(pb.getAdvertisedProfileSummary());

        // Remote device with no OS report must NOT inherit 4K/HDR10 from Jellyfin media or profile.
        NativeHardwareInfo hw = NativeDeviceDetector.unavailable("tv-remote", "No native source");
        assertEquals(NativeDeviceDetector.NOT_EXPOSED, hw.getPhysicalDisplayResolution());
        assertEquals(VerifiedSupport.NOT_EXPOSED, hw.getHdr10());
    }

    @Test
    public void persistence_keepsLastSuccessfulNativeAndPlaybackReports() {
        Context ctx = RuntimeEnvironment.getApplication();
        NativeHardwareInfo hw = NativeDeviceDetector.unavailable("persist-dev", "Initial", 100L);
        assertTrue(DeviceCapabilityStore.saveLastNativeHardwareInfo(ctx, "persist-dev", hw));
        NativeHardwareInfo loadedHw = DeviceCapabilityStore.loadLastNativeHardwareInfo(ctx, "persist-dev");
        assertNotNull(loadedHw);
        assertEquals("persist-dev", loadedHw.getDeviceId());
        assertEquals(CapabilitySource.NOT_EXPOSED, loadedHw.getSource());

        JellyfinApiClient.SessionInfo idle = new JellyfinApiClient.SessionInfo(
                "s-idle", "persist-dev", "Living Room", "Web", "1.0", "u1", "admin",
                "192.168.1.9", true, null, null, false, null, null, null, null
        );
        JellyfinPlaybackInfo pb = JellyfinPlaybackDetector.detectFromSession(idle);
        assertTrue(DeviceCapabilityStore.saveLastJellyfinPlaybackInfo(ctx, "persist-dev", pb));
        JellyfinPlaybackInfo loadedPb = DeviceCapabilityStore.loadLastJellyfinPlaybackInfo(ctx, "persist-dev");
        assertNotNull(loadedPb);
        assertTrue(loadedPb.getStaleFromCache());
        assertEquals("Living Room", loadedPb.getClientDeviceName());
        assertEquals("Idle", loadedPb.getPlaybackState());
    }

    @Test
    public void androidLocalHardware_neverFabricatesPanelColourDepth() {
        Context ctx = RuntimeEnvironment.getApplication();
        NativeHardwareInfo hw = NativeDeviceDetector.detectLocalAndroid(ctx, "local-android", 999L);
        assertEquals(CapabilitySource.NATIVE_OS, hw.getSource());
        assertEquals("Android", hw.getOsName());
        assertEquals(NativeDeviceDetector.NOT_EXPOSED, hw.getColourDepth());
        assertEquals("Not exposed by this platform API", NativeDeviceDetector.NOT_EXPOSED);
        assertEquals("Media File", CapabilitySource.MEDIA_FILE.getLabel());
        assertEquals("Jellyfin Client", CapabilitySource.JELLYFIN_CLIENT.getLabel());
        assertEquals("Jellyfin Session", CapabilitySource.JELLYFIN_SESSION.getLabel());
    }

    @Test
    public void universalCrossDeviceIsolation_andLgWebOsAudioOutputReport() {
        Context ctx = RuntimeEnvironment.getApplication();
        String lgJson = "{"
                + "\"schemaVersion\":1,"
                + "\"deviceId\":\"lg-c3-1\","
                + "\"sessionId\":\"shared-sess-1\","
                + "\"clientPlatform\":\"LG webOS TV\","
                + "\"manufacturer\":\"LG\","
                + "\"model\":\"OLED55C3\","
                + "\"osName\":\"webOS\","
                + "\"osVersion\":\"8.3.0\","
                + "\"hdr10\":true,"
                + "\"dolbyVision\":true,"
                + "\"audioOutputCapabilities\":\"Dolby Atmos: Yes\""
                + "}";
        RemoteNativeDeviceReport lg = RemoteCapabilityReceiver.parseAndValidateReportJson(lgJson, 100L);
        assertNotNull(lg);
        assertTrue(DeviceCapabilityStore.saveRemoteNativeReport(ctx, lg));

        NativeHardwareInfo lgHw = NativeDeviceDetector.fromRemoteClientReport(lg);
        assertEquals("Dolby Atmos: Yes", lgHw.getAudioOutputCapabilities());
        assertEquals(VerifiedSupport.YES, lgHw.getHdr10());
        assertEquals(VerifiedSupport.YES, lgHw.getDolbyVision());
        assertEquals(VerifiedSupport.NOT_EXPOSED, lgHw.getHdr10Plus());

        // Another device MUST NOT overwrite lg-c3-1's bound session report!
        String spoofJson = "{\"schemaVersion\":1,\"deviceId\":\"other-device-2\",\"sessionId\":\"shared-sess-1\",\"clientPlatform\":\"Web Browser\"}";
        RemoteNativeDeviceReport spoof = RemoteCapabilityReceiver.parseAndValidateReportJson(spoofJson, 200L);
        assertNotNull(spoof);
        assertFalse(DeviceCapabilityStore.saveRemoteNativeReport(ctx, spoof));
        assertEquals("lg-c3-1", DeviceCapabilityStore.loadRemoteNativeReport(ctx, "shared-sess-1").getDeviceId());
    }

    @Test
    public void remoteCapabilityReceiver_enforcesBearerAuthAndAcceptsValidPayload() throws Exception {
        String token = "0123456789abcdef0123456789abcdef";
        AtomicReference<RemoteNativeDeviceReport> accepted = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread t = new Thread(() -> {
                for (int i = 0; i < 4; i++) {
                    try {
                        Socket s = server.accept();
                        RemoteCapabilityReceiver.handleClient(s, () -> token, r -> {
                            accepted.set(r);
                            return true;
                        });
                    } catch (Exception ignored) {
                        break;
                    }
                }
            });
            t.setDaemon(true);
            t.start();

            // 1. Health endpoint
            HttpURLConnection statusConn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + RemoteCapabilityReceiver.ENDPOINT_STATUS).openConnection();
            assertEquals(200, statusConn.getResponseCode());
            statusConn.disconnect();

            // 2. Unauthorized POST without Bearer token
            HttpURLConnection unauth = (HttpURLConnection) new URL("http://127.0.0.1:" + port + RemoteCapabilityReceiver.ENDPOINT_REPORT).openConnection();
            unauth.setRequestMethod("POST");
            unauth.setDoOutput(true);
            byte[] body = "{\"schemaVersion\":1,\"deviceId\":\"tv-1\",\"clientPlatform\":\"Samsung Tizen TV\",\"hdrSupported\":true}".getBytes(StandardCharsets.UTF_8);
            unauth.setRequestProperty("Content-Length", String.valueOf(body.length));
            try (OutputStream os = unauth.getOutputStream()) { os.write(body); }
            assertEquals(401, unauth.getResponseCode());
            assertNull(accepted.get());
            unauth.disconnect();

            // 3. Invalid token POST
            HttpURLConnection badTok = (HttpURLConnection) new URL("http://127.0.0.1:" + port + RemoteCapabilityReceiver.ENDPOINT_REPORT).openConnection();
            badTok.setRequestMethod("POST");
            badTok.setDoOutput(true);
            badTok.setRequestProperty("Authorization", "Bearer deadbeef");
            try (OutputStream os = badTok.getOutputStream()) { os.write(body); }
            assertEquals(401, badTok.getResponseCode());
            assertNull(accepted.get());
            badTok.disconnect();

            // 4. Authorized valid Tizen payload
            HttpURLConnection ok = (HttpURLConnection) new URL("http://127.0.0.1:" + port + RemoteCapabilityReceiver.ENDPOINT_REPORT).openConnection();
            ok.setRequestMethod("POST");
            ok.setDoOutput(true);
            ok.setRequestProperty("Content-Type", "application/json");
            ok.setRequestProperty("Authorization", "Bearer " + token);
            try (OutputStream os = ok.getOutputStream()) { os.write(body); }
            assertEquals(200, ok.getResponseCode());
            BufferedReader br = new BufferedReader(new InputStreamReader(ok.getInputStream(), StandardCharsets.UTF_8));
            assertTrue(br.readLine().contains("\"ok\":true"));
            ok.disconnect();
            t.join(2000);
        }

        assertNotNull(accepted.get());
        assertEquals("tv-1", accepted.get().getDeviceId());
        assertEquals(Boolean.TRUE, accepted.get().getHdrSupported());
        assertNull(accepted.get().getHdr10Plus());

        assertTrue(RemoteCapabilityReceiver.isAllowedPeerIp("127.0.0.1"));
        assertTrue(RemoteCapabilityReceiver.isAllowedPeerIp("192.168.1.50"));
        assertFalse(RemoteCapabilityReceiver.isAllowedPeerIp("8.8.8.8"));
    }
}
