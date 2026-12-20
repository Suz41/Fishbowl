package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.fishbowl.app.devices.CapabilitySource;
import com.fishbowl.app.devices.DeviceCapabilityStore;
import com.fishbowl.app.devices.HardwareDecoderInfo;
import com.fishbowl.app.devices.HardwareFieldStatus;
import com.fishbowl.app.devices.JellyfinPlaybackDetector;
import com.fishbowl.app.devices.JellyfinPlaybackInfo;
import com.fishbowl.app.devices.NativeDeviceDetector;
import com.fishbowl.app.devices.NativeHardwareInfo;
import com.fishbowl.app.devices.OshiHardwareInspector;
import com.fishbowl.app.devices.OshiHardwareSnapshot;
import com.fishbowl.app.devices.RemoteNativeDeviceReport;
import com.fishbowl.app.devices.VerifiedSupport;
import com.fishbowl.app.jellyfin.JellyfinApiClient;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class OshiHardwareInspectorTest {

    @After
    public void tearDown() {
        OshiHardwareInspector.release();
    }

    @Test
    public void oshiInitialization_onApi26Plus_succeedsAndLabelsAllEntries() {
        OshiHardwareSnapshot snap = OshiHardwareInspector.inspectLocal(true, 1000L, 28);
        assertNotNull(snap);
        assertEquals(OshiHardwareInspector.PROVIDER_LABEL, snap.getProviderLabel());
        assertEquals(21, snap.allEntries().size());
        assertTrue(snap.allEntries().stream().allMatch(e -> e.getProvider().equals(OshiHardwareInspector.PROVIDER_LABEL)));
        assertTrue(snap.allEntries().stream().allMatch(e -> e.getStatus() != null));
    }

    @Test
    public void oshiBelowApi26_safelyReportsUnsupported() {
        OshiHardwareSnapshot snap = OshiHardwareInspector.inspectLocal(true, 2000L, 21);
        assertFalse(snap.getAvailable());
        assertEquals(HardwareFieldStatus.UNSUPPORTED, snap.getStatus());
        assertTrue(snap.allEntries().stream().allMatch(e -> e.getStatus() == HardwareFieldStatus.UNSUPPORTED));
        assertFalse(snap.getErrors().isEmpty());
    }

    @Test
    public void missingProcAndSysData_reportsNotExposedWithoutFabricatingValues() {
        OshiHardwareInspector.CollectorBackend empty = new OshiHardwareInspector.CollectorBackend() {
            @Override
            public OshiHardwareInspector.CpuRaw readCpu() {
                return new OshiHardwareInspector.CpuRaw("", "", null, "unknown", 0, 0, -1L, new long[0]);
            }

            @Override
            public OshiHardwareInspector.MemoryRaw readMemory() {
                return new OshiHardwareInspector.MemoryRaw(0L, 0L);
            }

            @Override
            public OshiHardwareInspector.OsRaw readOs() {
                return new OshiHardwareInspector.OsRaw("", "", "", "", "", 0L);
            }

            @Override
            public List<OshiHardwareInspector.DiskRaw> readDisks() {
                return Collections.emptyList();
            }

            @Override
            public List<OshiHardwareInspector.FileStoreRaw> readFileStores() {
                return Collections.emptyList();
            }

            @Override
            public List<OshiHardwareInspector.NetIfRaw> readNetworkIfs() {
                return Collections.emptyList();
            }

            @Override
            public List<OshiHardwareInspector.UsbRaw> readUsbDevices() {
                return Collections.emptyList();
            }

            @Override
            public List<OshiHardwareInspector.GraphicsRaw> readGraphicsCards() {
                return Collections.emptyList();
            }
        };

        OshiHardwareSnapshot snap = OshiHardwareInspector.collectWithBackend(empty, 3000L);
        assertFalse(snap.getAvailable());
        assertEquals(HardwareFieldStatus.NOT_EXPOSED, snap.getStatus());
        assertTrue(snap.allEntries().stream().allMatch(e -> e.getStatus() == HardwareFieldStatus.NOT_EXPOSED));
        assertTrue(snap.getErrors().isEmpty());
    }

    @Test
    public void restrictedHardwareAccessAndFailures_isolateAffectedFields() {
        OshiHardwareInspector.CollectorBackend partial = new OshiHardwareInspector.CollectorBackend() {
            @Override
            public OshiHardwareInspector.CpuRaw readCpu() {
                return new OshiHardwareInspector.CpuRaw(
                        "Qualcomm", "Snapdragon 8 Gen 2", "aarch64", "ARMv8",
                        8, 8, 3_200_000_000L, new long[]{2_400_000_000L, 3_200_000_000L}
                );
            }

            @Override
            public OshiHardwareInspector.MemoryRaw readMemory() {
                throw new IllegalStateException("meminfo parse failure");
            }

            @Override
            public OshiHardwareInspector.OsRaw readOs() {
                return new OshiHardwareInspector.OsRaw("Android", "vivo", "16", "6.1.75-android14", "aarch64", 7200L);
            }

            @Override
            public List<OshiHardwareInspector.DiskRaw> readDisks() {
                throw new SecurityException("Permission denied reading /sys/block");
            }

            @Override
            public List<OshiHardwareInspector.FileStoreRaw> readFileStores() {
                return Collections.singletonList(
                        new OshiHardwareInspector.FileStoreRaw("/dev/block/dm-5", "/data", "f2fs", 128L * 1024 * 1024 * 1024, 64L * 1024 * 1024 * 1024)
                );
            }

            @Override
            public List<OshiHardwareInspector.NetIfRaw> readNetworkIfs() {
                return Arrays.asList(
                        new OshiHardwareInspector.NetIfRaw("lo", "00:00:00:00:00:00", 0L, Collections.singletonList("127.0.0.1")),
                        new OshiHardwareInspector.NetIfRaw("wlan0", "02:00:00:00:00:00", 866_000_000L, Collections.singletonList("192.168.1.10"))
                );
            }

            @Override
            public List<OshiHardwareInspector.UsbRaw> readUsbDevices() {
                throw new SecurityException("Permission denied reading /sys/bus/usb");
            }

            @Override
            public List<OshiHardwareInspector.GraphicsRaw> readGraphicsCards() {
                return Collections.singletonList(
                        new OshiHardwareInspector.GraphicsRaw("Adreno 740", "Qualcomm", "DRM")
                );
            }
        };

        OshiHardwareSnapshot snap = OshiHardwareInspector.collectWithBackend(partial, 4000L);
        assertTrue(snap.getAvailable());
        assertEquals(HardwareFieldStatus.DETECTED, snap.getCpuModel().getStatus());
        assertEquals("Snapdragon 8 Gen 2", snap.getCpuModel().getValue());
        assertTrue(snap.getCpuFrequency().getValue().contains("3.20 GHz"));
        assertEquals(HardwareFieldStatus.DETECTION_FAILED, snap.getMemoryTotal().getStatus());
        assertEquals(HardwareFieldStatus.PERMISSION_DENIED, snap.getPhysicalDisks().getStatus());
        assertEquals(HardwareFieldStatus.PERMISSION_DENIED, snap.getUsbDevices().getStatus());
        assertEquals(HardwareFieldStatus.DETECTED, snap.getFilesystems().getStatus());
        assertEquals("wlan0", snap.getNetworkInterfaces().getValue());
        // Randomized Android placeholder MAC 02:00:00:00:00:00 MUST NOT be reported as real MAC!
        assertEquals(HardwareFieldStatus.NOT_EXPOSED, snap.getMacAddresses().getStatus());
        assertEquals("wlan0: 866 Mbps", snap.getLinkSpeeds().getValue());
        assertEquals(HardwareFieldStatus.DETECTED, snap.getGraphicsAndDisplay().getStatus());
        assertEquals(3, snap.getErrors().size());
    }

    @Test
    public void mergeLocalWithOshi_neverOverwritesAndroidDisplayHdrAudioOrDecoders() {
        NativeHardwareInfo androidInfo = new NativeHardwareInfo(
                "local-1", 5000L, true, CapabilitySource.NATIVE_OS,
                "Android API 36 (DisplayManager, AudioManager, MediaCodecList)",
                "vivo", "I2219", "Android", "16",
                "1080x2408", "1080x2408", "60.0 Hz, 120.0 Hz",
                VerifiedSupport.YES, VerifiedSupport.YES, VerifiedSupport.NO, VerifiedSupport.NO, VerifiedSupport.YES,
                "Wide gamut space: DISPLAY_P3", NativeDeviceDetector.NOT_EXPOSED, VerifiedSupport.YES,
                Collections.singletonList(new HardwareDecoderInfo("HEVC", "video/hevc", true, "Main 10", 10, 3840, 2160, 60.0)),
                Collections.emptyList(),
                "Max 2 ch · 48kHz", null, null, null, null
        );
        OshiHardwareSnapshot oshi = OshiHardwareInspector.collectWithBackend(new OshiHardwareInspector.CollectorBackend() {
            @Override public OshiHardwareInspector.CpuRaw readCpu() {
                return new OshiHardwareInspector.CpuRaw("QTI", "SM8550", "aarch64", "ARM", 8, 8, 3_000_000_000L, new long[0]);
            }
            @Override public OshiHardwareInspector.MemoryRaw readMemory() {
                return new OshiHardwareInspector.MemoryRaw(8L * 1024 * 1024 * 1024, 3L * 1024 * 1024 * 1024);
            }
            @Override public OshiHardwareInspector.OsRaw readOs() {
                return new OshiHardwareInspector.OsRaw("Linux", "Other", "99", "6.1.0", "aarch64", 120L);
            }
            @Override public List<OshiHardwareInspector.DiskRaw> readDisks() { return Collections.emptyList(); }
            @Override public List<OshiHardwareInspector.FileStoreRaw> readFileStores() { return Collections.emptyList(); }
            @Override public List<OshiHardwareInspector.NetIfRaw> readNetworkIfs() { return Collections.emptyList(); }
            @Override public List<OshiHardwareInspector.UsbRaw> readUsbDevices() { return Collections.emptyList(); }
            @Override public List<OshiHardwareInspector.GraphicsRaw> readGraphicsCards() { return Collections.emptyList(); }
        }, 5000L);

        NativeHardwareInfo merged = NativeDeviceDetector.mergeLocalWithOshi(androidInfo, oshi);
        assertEquals("vivo", merged.getManufacturer());
        assertEquals("I2219", merged.getModel());
        assertEquals("Android", merged.getOsName());
        assertEquals("16", merged.getOsVersion());
        assertEquals("1080x2408", merged.getPhysicalDisplayResolution());
        assertEquals(VerifiedSupport.YES, merged.getHdr10());
        assertEquals(1, merged.getHardwareVideoDecoders().size());
        assertEquals("Max 2 ch · 48kHz", merged.getAudioOutputCapabilities());
        assertNotNull(merged.getOshiHardware());
        assertEquals("SM8550", merged.getOshiHardware().getCpuModel().getValue());
        assertTrue(merged.getSourceDetail().contains("OSHI 7.9.0"));

        // Persistence round-trip preserves OSHI snapshot cleanly.
        Context ctx = RuntimeEnvironment.getApplication();
        assertTrue(DeviceCapabilityStore.saveLastNativeHardwareInfo(ctx, "local-1", merged));
        NativeHardwareInfo reloaded = DeviceCapabilityStore.loadLastNativeHardwareInfo(ctx, "local-1");
        assertNotNull(reloaded);
        assertNotNull(reloaded.getOshiHardware());
        assertEquals("SM8550", reloaded.getOshiHardware().getCpuModel().getValue());
        assertEquals("8.00 GiB", reloaded.getOshiHardware().getMemoryTotal().getValue());

        // Remote device reports and JellyfinPlaybackDetector remain completely isolated from OSHI.
        RemoteNativeDeviceReport remote = new RemoteNativeDeviceReport(
                1, "tv-1", null, 6000L, "Samsung Tizen TV", "Samsung", "Q60T", null,
                "Tizen", "5.5", null, "UHD", null, null, Collections.emptyList(),
                true, null, null, null, null, Collections.emptyList(), null, null,
                Collections.emptyList(), Collections.emptyList(), null, null
        );
        NativeHardwareInfo remoteHw = NativeDeviceDetector.fromRemoteClientReport(remote);
        assertNull(remoteHw.getOshiHardware());

        JellyfinApiClient.SessionInfo idle = new JellyfinApiClient.SessionInfo(
                "s1", "local-1", "I2219", "Fishbowl Android", "1.4.11", "u1", "suz",
                "127.0.0.1:8096", true, null, null, false, null, null, null, null
        );
        JellyfinPlaybackInfo pb = JellyfinPlaybackDetector.detectFromSession(idle);
        assertFalse(pb.getHasActivePlayback());
        assertEquals("Idle", pb.getPlaybackState());
    }

    @Test
    public void unknownOsPairAndSilentlyDeniedSysPaths_classifiedHonestly() {
        OshiHardwareInspector.CollectorBackend backend = new OshiHardwareInspector.CollectorBackend() {
            @Override public OshiHardwareInspector.CpuRaw readCpu() {
                return new OshiHardwareInspector.CpuRaw("ARM", "Cortex-A78", "aarch64", "ARMv8", 8, 8, 2_210_000_000L, new long[0]);
            }
            @Override public OshiHardwareInspector.MemoryRaw readMemory() {
                return new OshiHardwareInspector.MemoryRaw(0L, 0L);
            }
            @Override public OshiHardwareInspector.OsRaw readOs() {
                return new OshiHardwareInspector.OsRaw("Unknown", "Unknown", "unknown", "5.10.0", "aarch64", 0L);
            }
            @Override public List<OshiHardwareInspector.DiskRaw> readDisks() { return Collections.emptyList(); }
            @Override public List<OshiHardwareInspector.FileStoreRaw> readFileStores() { return Collections.emptyList(); }
            @Override public List<OshiHardwareInspector.NetIfRaw> readNetworkIfs() { return Collections.emptyList(); }
            @Override public List<OshiHardwareInspector.UsbRaw> readUsbDevices() { return Collections.emptyList(); }
            @Override public List<OshiHardwareInspector.GraphicsRaw> readGraphicsCards() { return Collections.emptyList(); }
        };

        OshiHardwareSnapshot snap = OshiHardwareInspector.collectWithBackend(backend, 7000L, p -> true);
        assertEquals(HardwareFieldStatus.NOT_EXPOSED, snap.getOsNameAndVersion().getStatus());
        assertEquals(HardwareFieldStatus.PERMISSION_DENIED, snap.getPhysicalDisks().getStatus());
        assertEquals(HardwareFieldStatus.PERMISSION_DENIED, snap.getNetworkInterfaces().getStatus());
        assertEquals(HardwareFieldStatus.PERMISSION_DENIED, snap.getMacAddresses().getStatus());
        assertEquals(HardwareFieldStatus.PERMISSION_DENIED, snap.getLinkSpeeds().getStatus());
        assertEquals(HardwareFieldStatus.PERMISSION_DENIED, snap.getUsbDevices().getStatus());
        assertEquals(HardwareFieldStatus.PERMISSION_DENIED, snap.getGraphicsAndDisplay().getStatus());
        assertEquals("aarch64", snap.getCpuArchitecture().getValue());
        assertTrue(snap.getErrors().size() >= 4);
    }
}
