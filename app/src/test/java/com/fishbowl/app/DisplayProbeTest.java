package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.fishbowl.app.devices.AudioCodecCapability;
import com.fishbowl.app.devices.CapabilityStatus;
import com.fishbowl.app.devices.DataProvenance;
import com.fishbowl.app.devices.DeviceCapabilityAnalyzer;
import com.fishbowl.app.devices.DeviceCapabilityReport;
import com.fishbowl.app.devices.DeviceCapabilityStore;
import com.fishbowl.app.devices.HdrFormatCapability;
import com.fishbowl.app.devices.LanDeviceProbeResult;
import com.fishbowl.app.devices.NativeDisplayProbeEngine;
import com.fishbowl.app.devices.VideoCodecCapability;
import com.fishbowl.app.jellyfin.JellyfinApiClient;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class DisplayProbeTest {

    @Test
    public void isAllowedLanTargetIp_allowsPrivateAndBlocksPublicOrMalformed() {
        assertTrue(NativeDisplayProbeEngine.isAllowedLanTargetIp("192.168.1.50"));
        assertTrue(NativeDisplayProbeEngine.isAllowedLanTargetIp("10.117.71.34"));
        assertTrue(NativeDisplayProbeEngine.isAllowedLanTargetIp("172.16.0.5"));
        assertTrue(NativeDisplayProbeEngine.isAllowedLanTargetIp("100.100.50.10"));
        assertTrue(NativeDisplayProbeEngine.isAllowedLanTargetIp("127.0.0.1"));
        assertFalse(NativeDisplayProbeEngine.isAllowedLanTargetIp("8.8.8.8"));
        assertFalse(NativeDisplayProbeEngine.isAllowedLanTargetIp("1.1.1.1"));
        assertFalse(NativeDisplayProbeEngine.isAllowedLanTargetIp("not-an-ip"));
        assertFalse(NativeDisplayProbeEngine.isAllowedLanTargetIp("192.168.1.999"));
        assertEquals("192.168.43", NativeDisplayProbeEngine.ipv4Prefix("192.168.43.1"));
        assertEquals("10.117.71", NativeDisplayProbeEngine.ipv4Prefix("10.117.71.24"));
        assertNull(NativeDisplayProbeEngine.ipv4Prefix("127.0.0.1"));
        assertNull(NativeDisplayProbeEngine.ipv4Prefix("100.100.50.10"));
    }

    @Test
    public void parseSamsungTizenJson_extractsModelResolutionAndOs() {
        String json = "{\"device\":{\"name\":\"Living Room QN90\",\"modelName\":\"QA55QN90CAKXXL\",\"resolution\":\"3840x2160\",\"OS\":\"Tizen\",\"FrameTVSupport\":\"false\",\"GamePadSupport\":\"true\"}}";
        LanDeviceProbeResult res = NativeDisplayProbeEngine.parseSamsungTizenJson(json);
        assertNotNull(res);
        assertEquals("Living Room QN90", res.getFriendlyName());
        assertEquals("Samsung", res.getManufacturer());
        assertEquals("QA55QN90CAKXXL", res.getModel());
        assertEquals("3840x2160", res.getReportedResolution());
        assertEquals("Tizen", res.getOs());
        assertTrue(res.getNotes().stream().anyMatch(n -> n.contains("Game")));
    }

    @Test
    public void parseRokuDeviceInfoXml_extractsHdrAndAtmos() {
        String xml = "<device-info><friendly-device-name>Roku Ultra</friendly-device-name><vendor-name>Roku</vendor-name><model-name>4802X</model-name><ui-resolution>2160p</ui-resolution><supports-hdr>true</supports-hdr><supports-dolby-vision>true</supports-dolby-vision><supports-hdr10-plus>true</supports-hdr10-plus><supports-atmos>true</supports-atmos><audio-format>ddplus</audio-format></device-info>";
        LanDeviceProbeResult res = NativeDisplayProbeEngine.parseRokuDeviceInfoXml(xml);
        assertNotNull(res);
        assertEquals("Roku Ultra", res.getFriendlyName());
        assertEquals("2160p", res.getReportedResolution());
        assertEquals(CapabilityStatus.SUPPORTED, res.getHdrFormats().get("hdr10"));
        assertEquals(CapabilityStatus.SUPPORTED, res.getHdrFormats().get("dolbyvision"));
        assertEquals(CapabilityStatus.SUPPORTED, res.getHdrFormats().get("hdr10plus"));
        assertEquals(CapabilityStatus.SUPPORTED, res.getAudioCodecs().get("atmos"));
    }

    @Test
    public void parseDlnaProtocolInfoXml_extractsSupportedContainersAndCodecs() {
        String soap = "<s:Envelope><s:Body><u:GetProtocolInfoResponse><Source></Source><Sink>http-get:*:video/x-matroska:*,http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_MP_HD_720p,http-get:*:audio/eac3:*,http-get:*:audio/flac:*</Sink></u:GetProtocolInfoResponse></s:Body></s:Envelope>";
        LanDeviceProbeResult res = NativeDisplayProbeEngine.parseDlnaProtocolInfoXml(soap);
        assertEquals(CapabilityStatus.SUPPORTED, res.getContainers().get("mkv"));
        assertEquals(CapabilityStatus.SUPPORTED, res.getContainers().get("mp4"));
        assertEquals(CapabilityStatus.SUPPORTED, res.getVideoCodecs().get("h264"));
        assertEquals(CapabilityStatus.SUPPORTED, res.getAudioCodecs().get("eac3"));
        assertEquals(CapabilityStatus.SUPPORTED, res.getAudioCodecs().get("flac"));
    }

    @Test
    public void parseEurekaInfoJson_extractsAndroidTvCastInfo() {
        String json = "{\"name\":\"Skyworth TV\",\"manufacturer\":\"Skyworth\",\"model_name\":\"SPPL 4K\",\"cast_build_revision\":\"1.56\"}";
        LanDeviceProbeResult res = NativeDisplayProbeEngine.parseEurekaInfoJson(json);
        assertNotNull(res);
        assertEquals("Skyworth TV", res.getFriendlyName());
        assertEquals("Skyworth", res.getManufacturer());
        assertEquals("SPPL 4K", res.getModel());
    }

    @Test
    public void lanProbeResult_persistsAndEnrichesDeviceDetailAutomatically() {
        Map<String, CapabilityStatus> v = new HashMap<>();
        v.put("h264", CapabilityStatus.SUPPORTED);
        v.put("hevc", CapabilityStatus.SUPPORTED);
        Map<String, CapabilityStatus> a = new HashMap<>();
        a.put("eac3", CapabilityStatus.SUPPORTED);
        a.put("atmos", CapabilityStatus.SUPPORTED);
        Map<String, CapabilityStatus> h = new HashMap<>();
        h.put("hdr10", CapabilityStatus.SUPPORTED);
        Map<String, CapabilityStatus> c = new HashMap<>();
        c.put("mkv", CapabilityStatus.SUPPORTED);

        LanDeviceProbeResult lanRes = new LanDeviceProbeResult(
                "192.168.43.50", "Living Room TV", "Samsung", "QA55QN90CAKXXL", "Tizen",
                Arrays.asList("Samsung Tizen API (:8001)", "DLNA GetProtocolInfo"),
                "3840x2160", v, a, h, c, Collections.emptyList(), Collections.emptyList(), null
        );

        Context ctx = RuntimeEnvironment.getApplication();
        assertTrue(DeviceCapabilityStore.saveLanProbeResult(ctx, "tv-lan-1", lanRes));
        LanDeviceProbeResult loaded = DeviceCapabilityStore.loadLanProbeResult(ctx, "tv-lan-1");
        assertNotNull(loaded);
        assertEquals("QA55QN90CAKXXL", loaded.getModel());
        assertEquals("3840x2160", loaded.getReportedResolution());

        JellyfinApiClient.SessionInfo session = new JellyfinApiClient.SessionInfo(
                "s-tv", "tv-lan-1", "Samsung TV", "Litefin", "2.12.0", null, null,
                "192.168.43.50", true, null, null, false, null, null, null, null
        );
        DeviceCapabilityReport report = DeviceCapabilityAnalyzer.analyze(
                session, false, null, null, null, null, System.currentTimeMillis(), null, loaded
        );
        assertEquals("Samsung", report.getIdentity().getManufacturer());
        assertEquals("QA55QN90CAKXXL", report.getIdentity().getModel());
        assertEquals("Tizen", report.getIdentity().getOsName());
        assertEquals("3840x2160", report.getDisplay().getNativeResolution());

        VideoCodecCapability hevc = report.getVideoCodecs().stream().filter(x -> x.getCodecKey().equals("hevc")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.SUPPORTED, hevc.getStatus());
        assertEquals(DataProvenance.REPORTED, hevc.getProvenance());

        AudioCodecCapability atmos = report.getAudioCodecs().stream().filter(x -> x.getCodecKey().equals("atmos")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.SUPPORTED, atmos.getStatus());

        HdrFormatCapability hdr10 = report.getDisplay().getHdrFormats().stream().filter(x -> x.getFormatKey().equals("hdr10")).findFirst().orElse(null);
        assertEquals(CapabilityStatus.SUPPORTED, hdr10.getStatus());
    }
}
