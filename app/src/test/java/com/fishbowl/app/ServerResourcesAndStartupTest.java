package com.fishbowl.app;

import android.content.Context;
import android.os.PowerManager;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.core.ServerResources;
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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29)
public class ServerResourcesAndStartupTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        AppPaths.init(context);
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
    public void startupThresholdRespondsToMemoryPressure() {
        long gb = 1L << 30;
        assertEquals(80, ServerResources.threshold(0, 0, false));
        assertEquals(65, ServerResources.threshold(3 * gb, gb, false));
        assertEquals(80, ServerResources.threshold(8 * gb, 3 * gb, false));
        assertEquals(65, ServerResources.threshold(8 * gb, gb / 2, false));
        assertEquals(65, ServerResources.threshold(8 * gb, 3 * gb, true));
    }

    @Test
    public void heatAndScreenOffIdleSlowPollingOnlyWhenNoClientActive() {
        assertEquals(5000L, ServerResources.pollDelayMs(true, true));
        assertEquals(5000L, ServerResources.pollDelayMs(true, false));
        assertEquals(5000L, ServerResources.pollDelayMs(true, false, false, 300_000L));
        assertEquals(15000L, ServerResources.pollDelayMs(false, false));
        assertEquals(15000L, ServerResources.pollDelayMs(false, false, false, 30_000L));
        assertEquals(45000L, ServerResources.pollDelayMs(false, false, false, 60_000L));
        assertEquals(15000L, ServerResources.pollDelayMs(false, false, true, 299_999L));
        assertEquals(30000L, ServerResources.pollDelayMs(false, false, true, 300_000L));
        assertEquals(30000L, ServerResources.pollDelayMs(false, true));
    }

    @Test
    public void onlySuccessfulGracefulExitAllowsFastStartup() {
        assertTrue(JellyfinController.canCacheShutdown(true, 0, false));
        assertFalse(JellyfinController.canCacheShutdown(false, 0, false));
        assertFalse(JellyfinController.canCacheShutdown(true, 1, false));
        assertFalse(JellyfinController.canCacheShutdown(true, 0, true));
    }

    @Test
    public void automaticGcUsesHexConservesOnLowRamAndLeavesHeapUncapped() {
        for (int threshold : new int[]{65, 70, 80}) {
            Map<String, String> env = ServerResources.buildDotnetEnv(threshold);
            assertEquals(threshold, Integer.parseInt(env.get("DOTNET_GCHighMemPercent"), 16));
            assertNull(env.get("DOTNET_GCHeapHardLimitPercent"));
            assertNull(env.get("DOTNET_GCConserveMemory"));
            assertEquals("4", env.get("DOTNET_ThreadPool_ForceMinWorkerThreads"));
            assertEquals("30", env.get("DOTNET_ThreadPool_ForceMaxWorkerThreads"));
            assertEquals("200000", env.get("DOTNET_DefaultStackSize"));
        }
        long gb = 1L << 30;
        Map<String, String> low4g = ServerResources.buildDotnetEnv(70, 4 * gb, gb, false);
        assertEquals("5", low4g.get("DOTNET_GCConserveMemory"));
        assertEquals(24, Integer.parseInt(low4g.get("DOTNET_ThreadPool_ForceMaxWorkerThreads"), 16));
        assertNull(low4g.get("DOTNET_GCHeapHardLimitPercent"));

        Map<String, String> tight = ServerResources.buildDotnetEnv(65, 3 * gb, gb / 2, true);
        assertEquals("5", tight.get("DOTNET_GCConserveMemory"));
        assertEquals(16, Integer.parseInt(tight.get("DOTNET_ThreadPool_ForceMaxWorkerThreads"), 16));

        Map<String, String> roomy = ServerResources.buildDotnetEnv(80, 8 * gb, 4 * gb, false);
        assertNull(roomy.get("DOTNET_GCConserveMemory"));
        assertEquals(48, Integer.parseInt(roomy.get("DOTNET_ThreadPool_ForceMaxWorkerThreads"), 16));
        assertEquals(4, Integer.parseInt(roomy.get("DOTNET_ThreadPool_ForceMinWorkerThreads"), 16));

        Map<String, String> tier2g = ServerResources.buildDotnetEnv(65, 2 * gb, gb / 2, false);
        assertEquals("6", tier2g.get("DOTNET_GCConserveMemory"));
        assertEquals(2, Integer.parseInt(tier2g.get("DOTNET_ThreadPool_ForceMinWorkerThreads"), 16));
        assertEquals(16, Integer.parseInt(tier2g.get("DOTNET_ThreadPool_ForceMaxWorkerThreads"), 16));

        Map<String, String> tier6gRoomy = ServerResources.buildDotnetEnv(80, 6 * gb, 3 * gb, false);
        assertNull(tier6gRoomy.get("DOTNET_GCConserveMemory"));
        assertEquals(32, Integer.parseInt(tier6gRoomy.get("DOTNET_ThreadPool_ForceMaxWorkerThreads"), 16));

        Map<String, String> tier6gTight = ServerResources.buildDotnetEnv(80, 6 * gb, gb + gb / 2, false);
        assertEquals("2", tier6gTight.get("DOTNET_GCConserveMemory"));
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
    public void automaticSettingsLeaveCustomEncodingUntouched() throws Exception {
        JellyfinEncodingConfig.ensureDefaultEncodingXml(context);
        JellyfinEncodingConfig.EncodingOptions opts = JellyfinEncodingConfig.loadEncodingConfig(context);
        opts.threadCount = 3;
        opts.enableThrottling = true;
        assertTrue(JellyfinEncodingConfig.saveEncodingXml(opts));
        File xml = JellyfinEncodingConfig.getEncodingXmlFile();
        byte[] before = Files.readAllBytes(xml.toPath());
        ServerResources.buildDotnetEnv(ServerResources.startupThreshold(context));
        org.junit.Assert.assertArrayEquals(before, Files.readAllBytes(xml.toPath()));
    }

    @Test
    public void systemResourceSnapshot_computesRamMetricsAndKeepsLegacyConstructor() {
        long mb = 1024L * 1024L;
        SystemResourceSnapshot legacy = new SystemResourceSnapshot(500L * mb, 1000L * mb, 1);
        assertEquals(500L, legacy.getStorageFreeMb());
        assertEquals(0, legacy.getRamUsedPercent());

        SystemResourceSnapshot full = new SystemResourceSnapshot(
                500L * mb, 1000L * mb, 1, PowerManager.THERMAL_STATUS_SEVERE, 1234L,
                4000L * mb, 1000L * mb
        );
        assertEquals(4000L, full.getTotalRamMb());
        assertEquals(1000L, full.getAvailRamMb());
        assertEquals(75, full.getRamUsedPercent());
    }
}
