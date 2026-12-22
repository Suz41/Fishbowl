package com.fishbowl.app;

import android.content.Context;
import android.os.PowerManager;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.core.ResourceProfile;
import com.fishbowl.app.diagnostics.SystemResourceSnapshot;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29)
public class ResourceProfileAndStartupTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        AppPaths.init(context);
        context.getSharedPreferences(ResourceProfile.PREF_NAME, Context.MODE_PRIVATE).edit().clear().commit();
        JellyfinBootstrapper.resetCachedStateForTesting();
    }

    @After
    public void tearDown() {
        File xml = JellyfinEncodingConfig.getEncodingXmlFile();
        if (xml.exists()) xml.delete();
        File netXml = new File(AppPaths.getJellyfinConfigDir(), "network.xml");
        if (netXml.exists()) netXml.delete();
        JellyfinBootstrapper.resetCachedStateForTesting();
    }

    @Test
    public void recommendForDevice_selectsAppropriateMemoryTier() {
        long gb = 1024L * 1024L * 1024L;
        assertEquals(ResourceProfile.ULTRA_LOW, ResourceProfile.recommendForDevice(3L * gb));
        assertEquals(ResourceProfile.LOW, ResourceProfile.recommendForDevice((long) (3.55 * gb)));
        assertEquals(ResourceProfile.BALANCED, ResourceProfile.recommendForDevice(5L * gb));
        assertEquals(ResourceProfile.PERFORMANCE, ResourceProfile.recommendForDevice(8L * gb));
        assertEquals(ResourceProfile.BALANCED, ResourceProfile.recommendForDevice(0L));
    }

    @Test
    public void resolveEffectiveProfile_respectsThermalCapToggleAndNeverBreaksLow() {
        assertEquals(ResourceProfile.BALANCED,
                ResourceProfile.resolveEffectiveProfile(ResourceProfile.PERFORMANCE, PowerManager.THERMAL_STATUS_MODERATE, true));
        assertEquals(ResourceProfile.LOW,
                ResourceProfile.resolveEffectiveProfile(ResourceProfile.BALANCED, PowerManager.THERMAL_STATUS_SEVERE, true));
        assertEquals(ResourceProfile.ULTRA_LOW,
                ResourceProfile.resolveEffectiveProfile(ResourceProfile.ULTRA_LOW, PowerManager.THERMAL_STATUS_SEVERE, true));
        assertEquals(ResourceProfile.PERFORMANCE,
                ResourceProfile.resolveEffectiveProfile(ResourceProfile.PERFORMANCE, PowerManager.THERMAL_STATUS_SEVERE, false));
    }

    @Test
    public void onlySuccessfulGracefulExitAllowsFastStartup() {
        assertTrue(JellyfinController.canCacheShutdown(true, 0, false));
        assertFalse(JellyfinController.canCacheShutdown(false, 0, false));
        assertFalse(JellyfinController.canCacheShutdown(true, 1, false));
        assertFalse(JellyfinController.canCacheShutdown(true, 0, true));
    }

    @Test
    public void buildDotnetEnv_configuresGcHeapStackAndThreadPoolsPerProfile() {
        Map<String, String> low = ResourceProfile.buildDotnetEnv(ResourceProfile.LOW);
        assertEquals("46", low.get("DOTNET_GCHighMemPercent"));
        assertEquals("2d", low.get("DOTNET_GCHeapHardLimitPercent"));
        assertEquals("2", low.get("DOTNET_ThreadPool_ForceMinWorkerThreads"));
        assertEquals("18", low.get("DOTNET_ThreadPool_ForceMaxWorkerThreads"));

        Map<String, String> ultra = ResourceProfile.buildDotnetEnv(ResourceProfile.ULTRA_LOW);
        assertEquals("3c", ultra.get("DOTNET_GCHighMemPercent"));
        assertEquals("23", ultra.get("DOTNET_GCHeapHardLimitPercent"));
        assertEquals("2", ultra.get("DOTNET_ThreadPool_ForceMinWorkerThreads"));
        assertEquals("10", ultra.get("DOTNET_ThreadPool_ForceMaxWorkerThreads"));
        assertEquals("100000", ultra.get("DOTNET_DefaultStackSize"));
        assertEquals("1", ultra.get("DOTNET_TieredCompilation_QuickJitForLoops"));

        Map<String, String> balanced = ResourceProfile.buildDotnetEnv(ResourceProfile.BALANCED);
        assertEquals("50", balanced.get("DOTNET_GCHighMemPercent"));
        assertNull(balanced.get("DOTNET_GCHeapHardLimitPercent"));
        assertEquals("4", balanced.get("DOTNET_ThreadPool_ForceMinWorkerThreads"));
        assertEquals("30", balanced.get("DOTNET_ThreadPool_ForceMaxWorkerThreads"));
        assertEquals("200000", balanced.get("DOTNET_DefaultStackSize"));

        Map<String, String> perf = ResourceProfile.buildDotnetEnv(ResourceProfile.PERFORMANCE);
        assertEquals("55", perf.get("DOTNET_GCHighMemPercent"));
        assertEquals("4", perf.get("DOTNET_ThreadPool_ForceMinWorkerThreads"));
        assertEquals("40", perf.get("DOTNET_ThreadPool_ForceMaxWorkerThreads"));
    }

    @Test
    public void patchRemoteAccessXml_togglesAndPreservesTags_andDefaultIsDisabled() {
        JellyfinBootstrapper.ensureJellyfinNetworkXml();
        assertFalse(JellyfinBootstrapper.isRemoteAccessEnabled());

        String sample = "<NetworkConfiguration>\n  <InternalHttpPort>8096</InternalHttpPort>\n  <EnableRemoteAccess>false</EnableRemoteAccess>\n</NetworkConfiguration>";
        String enabled = JellyfinBootstrapper.patchRemoteAccessXml(sample, true);
        assertTrue(enabled.contains("<EnableRemoteAccess>true</EnableRemoteAccess>"));
        assertTrue(enabled.contains("<InternalHttpPort>8096</InternalHttpPort>"));

        String disabled = JellyfinBootstrapper.patchRemoteAccessXml(enabled, false);
        assertTrue(disabled.contains("<EnableRemoteAccess>false</EnableRemoteAccess>"));

        String missingTag = "<NetworkConfiguration>\n  <InternalHttpPort>8096</InternalHttpPort>\n</NetworkConfiguration>";
        String inserted = JellyfinBootstrapper.patchRemoteAccessXml(missingTag, false);
        assertTrue(inserted.contains("<EnableRemoteAccess>false</EnableRemoteAccess>"));
    }

    @Test
    public void applyResourceProfile_updatesEncodingSafelyAndKeepsSubtitlesEnabled() throws Exception {
        JellyfinEncodingConfig.ensureDefaultEncodingXml(context);
        assertTrue(JellyfinEncodingConfig.applyResourceProfile(context, ResourceProfile.BALANCED));
        JellyfinEncodingConfig.EncodingOptions bal = JellyfinEncodingConfig.loadEncodingConfig(context);
        assertEquals(-1, bal.threadCount);
        assertFalse(bal.enableThrottling);
        assertTrue(bal.enableSubtitleExtraction);

        assertTrue(JellyfinEncodingConfig.applyResourceProfile(context, ResourceProfile.LOW));
        JellyfinEncodingConfig.EncodingOptions low = JellyfinEncodingConfig.loadEncodingConfig(context);
        assertEquals(2, low.threadCount);
        assertTrue(low.enableThrottling);
        assertFalse(low.enableHardwareEncoding);
        assertTrue(low.enableSubtitleExtraction);
        assertNotNull(low.fallbackFontPath);

        // Verify persisted on disk in encoding.xml
        File xml = JellyfinEncodingConfig.getEncodingXmlFile();
        String content = new String(Files.readAllBytes(xml.toPath()), StandardCharsets.UTF_8);
        assertTrue(content.contains("<EncodingThreadCount>2</EncodingThreadCount>"));
        assertTrue(content.contains("<ThrottleDelaySeconds>120</ThrottleDelaySeconds>"));
    }

    @Test
    public void systemResourceSnapshot_computesRamMetricsAndKeepsLegacyConstructor() {
        long mb = 1024L * 1024L;
        SystemResourceSnapshot legacy = new SystemResourceSnapshot(500L * mb, 1000L * mb, 1);
        assertEquals(500L, legacy.getStorageFreeMb());
        assertEquals(0, legacy.getRamUsedPercent());

        SystemResourceSnapshot full = new SystemResourceSnapshot(
                500L * mb, 1000L * mb, 1, PowerManager.THERMAL_STATUS_SEVERE, 1234L,
                4000L * mb, 1000L * mb, "Low memory"
        );
        assertEquals(4000L, full.getTotalRamMb());
        assertEquals(1000L, full.getAvailRamMb());
        assertEquals(75, full.getRamUsedPercent());
        assertEquals("Low memory", full.getActiveProfileName());
    }
}
