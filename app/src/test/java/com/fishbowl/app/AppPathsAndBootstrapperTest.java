package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fishbowl.app.core.AppPaths;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Unit tests for AppPaths continuity and JellyfinBootstrapper initialization/network.xml preservation.
 */
public class AppPathsAndBootstrapperTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @After
    public void tearDown() {
        AppPaths.resetForTesting();
        JellyfinBootstrapper.resetCachedStateForTesting();
    }

    @Test
    public void testDefaultPathsPreserveLegacySandboxHierarchy() {
        AppPaths.resetForTesting();
        File expectedFiles = new File("/data/data/com.fishbowl.app/files");
        assertEquals(expectedFiles, AppPaths.getFilesDir());
        assertEquals(new File(expectedFiles, "usr"), AppPaths.getPrefixDir());
        assertEquals(new File(expectedFiles, "home"), AppPaths.getHomeDir());
        assertEquals(new File(expectedFiles, "home/.config/jellyfin"), AppPaths.getJellyfinConfigDir());
        assertEquals(new File(expectedFiles, "home/.local/share/jellyfin/data/jellyfin.db"), AppPaths.getJellyfinDbFile());
        assertEquals(new File(expectedFiles, "usr/lib/dotnet/dotnet"), AppPaths.getDotnetBinary());
        assertEquals(new File(expectedFiles, "usr/opt/jellyfin/bin/ffmpeg"), AppPaths.getFfmpegBinary());
    }

    @Test
    public void testOverrideFilesDirUpdatesDerivedLocations() throws Exception {
        File customRoot = tempFolder.newFolder("user10_files");
        AppPaths.setFilesDirForTesting(customRoot);

        assertEquals(customRoot, AppPaths.getFilesDir());
        assertEquals(new File(customRoot, "usr"), AppPaths.getPrefixDir());
        assertEquals(new File(customRoot, "home"), AppPaths.getHomeDir());
        assertEquals(new File(customRoot, "usr/lib/jellyfin"), AppPaths.getJellyfinLibDir());
        assertEquals(new File(customRoot, "home/.cache/jellyfin/transcodes"), AppPaths.getJellyfinTranscodesDir());
    }

    @Test
    public void testEnsureJellyfinNetworkXmlCreatesWhenMissingAndPreservesUserEdits() throws Exception {
        File root = tempFolder.newFolder("app_files");
        AppPaths.setFilesDirForTesting(root);

        File networkXml = new File(AppPaths.getJellyfinConfigDir(), "network.xml");
        assertFalse(networkXml.exists());

        JellyfinBootstrapper.ensureJellyfinNetworkXml();
        assertTrue(networkXml.exists());
        String initial = new String(Files.readAllBytes(networkXml.toPath()), StandardCharsets.UTF_8);
        assertTrue(initial.contains("<InternalHttpPort>8096</InternalHttpPort>"));

        String customConfig = "<NetworkConfiguration><PublicHttpPort>9999</PublicHttpPort></NetworkConfiguration>";
        Files.write(networkXml.toPath(), customConfig.getBytes(StandardCharsets.UTF_8));

        JellyfinBootstrapper.ensureJellyfinNetworkXml();
        String afterSecondCall = new String(Files.readAllBytes(networkXml.toPath()), StandardCharsets.UTF_8);
        assertEquals("Existing custom network.xml must not be overwritten", customConfig, afterSecondCall);
    }

    @Test
    public void testInitializeIfNeededShortCircuitsWhenAlreadyInitialized() throws Exception {
        File root = tempFolder.newFolder("initialized_files");
        AppPaths.setFilesDirForTesting(root);
        JellyfinBootstrapper.resetCachedStateForTesting();

        assertFalse(JellyfinBootstrapper.isInitialized(null));

        assertTrue(new File(root, ".jellyfin_initialized_v12.4.0").createNewFile());
        assertTrue(new File(AppPaths.getJellyfinLibDir(), "").mkdirs());
        assertTrue(new File(AppPaths.getJellyfinLibDir(), "jellyfin.dll").createNewFile());
        assertTrue(AppPaths.getDotnetBinary().getParentFile().mkdirs());
        Files.write(AppPaths.getDotnetBinary().toPath(), new byte[]{0x7F, 'E', 'L', 'F'});
        assertTrue(AppPaths.getFfmpegBinary().getParentFile().mkdirs());
        assertTrue(AppPaths.getFfmpegBinary().createNewFile());

        File configDir = AppPaths.getJellyfinConfigDir();
        assertTrue(configDir.mkdirs());
        File networkXml = new File(configDir, "network.xml");
        String customConfig = "<NetworkConfiguration><KnownProxies><string>10.0.0.1</string></KnownProxies></NetworkConfiguration>";
        Files.write(networkXml.toPath(), customConfig.getBytes(StandardCharsets.UTF_8));

        assertTrue(JellyfinBootstrapper.isInitialized(null));
        assertTrue(JellyfinBootstrapper.initializeIfNeeded(null));

        String afterInit = new String(Files.readAllBytes(networkXml.toPath()), StandardCharsets.UTF_8);
        assertEquals("Warm initializeIfNeeded must preserve user network.xml", customConfig, afterInit);
        assertFalse("Warm initializeIfNeeded must not rescan/patch already-initialized runtime",
                new File(AppPaths.getJellyfinLibDir(), ".version_12_4_0_patched").exists());
    }
}
