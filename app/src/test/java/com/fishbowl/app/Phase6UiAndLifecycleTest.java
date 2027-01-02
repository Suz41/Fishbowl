package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Color;

import com.fishbowl.app.ui.HomeScreen;
import com.fishbowl.app.ui.StorageScreen;
import com.fishbowl.app.ui.UiStyle;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;

/**
 * Unit tests for Fishbowl 2.0 Phase 6:
 * Modular Kotlin UI screen presence, UiStyle tokens, HomeScreen uptime formatting,
 * user-friendly error classification, and removal of bloated Diagnostic Center symbols.
 */
public class Phase6UiAndLifecycleTest {

    @Test
    public void testModularKotlinUiScreensExistOnClasspath() throws Exception {
        String[] modules = new String[]{
                "com.fishbowl.app.ui.UiStyle",
                "com.fishbowl.app.ui.HomeScreen",
                "com.fishbowl.app.ui.StorageScreen",
                "com.fishbowl.app.ui.BackupScreen",
                "com.fishbowl.app.ui.SettingsScreen",
                "com.fishbowl.app.ui.LogsScreen",
                "com.fishbowl.app.ui.SetupScreen",
                "com.fishbowl.app.ui.AboutScreen"
        };
        for (String name : modules) {
            Class<?> cls = Class.forName(name);
            assertNotNull("Expected modular UI class " + name, cls);
        }
    }

    @Test
    public void testLegacyDiagnosticsCenterRemovedFromFishbowlActivity() {
        for (Method m : FishbowlActivity.class.getDeclaredMethods()) {
            assertFalse(
                    "Legacy diagnostic center method must not remain: " + m.getName(),
                    m.getName().equals("showDiagnosticsModal")
                            || m.getName().equals("performSystemDiagnostics")
                            || m.getName().equals("buildDiagnosticsSection")
                            || m.getName().equals("buildServerHealthCard")
                            || m.getName().equals("refreshKillTrackerUI")
            );
        }
        for (Class<?> nested : FishbowlActivity.class.getDeclaredClasses()) {
            assertFalse(
                    "Legacy DiagnosticItem inner class must not remain",
                    nested.getSimpleName().equals("DiagnosticItem")
            );
        }
    }

    @Test
    public void testUiStyleTokensAndHelpers() {
        assertEquals(0xFF000000, UiStyle.COLOR_BG);
        assertEquals(0xFF38BDF8, UiStyle.COLOR_ACCENT);
        assertEquals(0xFF34D399, UiStyle.COLOR_SUCCESS);
        assertEquals(0xFFFFD51E, UiStyle.COLOR_WARNING);
        assertEquals(0xFFFF1744, UiStyle.COLOR_DANGER);
        assertEquals(0xFF55A9A0, UiStyle.COLOR_TEAL);

        int halfAlphaWhite = UiStyle.colorWithAlpha(Color.WHITE, 128);
        assertEquals(128, (halfAlphaWhite >>> 24) & 0xFF);
        assertEquals("0 B", UiStyle.formatBytes(0L));
        assertEquals("512 B", UiStyle.formatBytes(512L));
        assertEquals("1.50 MB", UiStyle.formatBytes(1572864L));
    }

    @Test
    public void testHomeScreenFormatUptime() {
        assertEquals("0s", HomeScreen.formatUptime(-10L));
        assertEquals("0s", HomeScreen.formatUptime(0L));
        assertEquals("45s", HomeScreen.formatUptime(45L));
        assertEquals("2m 5s", HomeScreen.formatUptime(125L));
        assertEquals("1h 1m 1s", HomeScreen.formatUptime(3661L));
    }

    @Test
    public void testHomeScreenIdleUptimeFormattingAndTickBackoff() {
        assertEquals("0s", HomeScreen.formatIdleUptime(-5L));
        assertEquals("45s", HomeScreen.formatIdleUptime(45L));
        assertEquals("2m", HomeScreen.formatIdleUptime(125L));
        assertEquals("1h 1m", HomeScreen.formatIdleUptime(3661L));
        assertEquals(5000L, HomeScreen.nextUptimeTickDelayMs(10L, 0L));
        assertEquals(3000L, HomeScreen.nextUptimeTickDelayMs(12L, 2000L));
        assertEquals(60000L, HomeScreen.nextUptimeTickDelayMs(60L, 0L));
        assertEquals(45000L, HomeScreen.nextUptimeTickDelayMs(75L, 0L));
        assertEquals(44500L, HomeScreen.nextUptimeTickDelayMs(75L, 500L));
    }

    @Test
    public void testHomeScreenStopConfirmationOnlyWhenPlaying() {
        assertFalse(HomeScreen.shouldConfirmStop(0));
        assertFalse(HomeScreen.shouldConfirmStop(-1));
        assertTrue(HomeScreen.shouldConfirmStop(1));
        assertTrue(HomeScreen.shouldConfirmStop(3));
        assertTrue(HomeScreen.formatStopConfirmMessage(1).contains("1 client"));
        assertTrue(HomeScreen.formatStopConfirmMessage(3).contains("3 clients"));
    }

    @Test
    public void testHomeScreenClassifyErrorUserFriendlyMessages() {
        HomeScreen.ErrorSummary lowSpace = HomeScreen.classifyError(
                JellyfinController.State.FAILED,
                "generic failure",
                20L
        );
        assertTrue(lowSpace.isStorageFull());
        assertEquals("STORAGE FULL", lowSpace.getCategory());

        HomeScreen.ErrorSummary sqliteFull = HomeScreen.classifyError(
                JellyfinController.State.CRASHED,
                "SQLITE_FULL: database or disk is full",
                500L
        );
        assertTrue(sqliteFull.isStorageFull());
        assertEquals("STORAGE FULL", sqliteFull.getCategory());

        HomeScreen.ErrorSummary portInUse = HomeScreen.classifyError(
                JellyfinController.State.FAILED,
                "Address already in use on port 8096",
                2048L
        );
        assertFalse(portInUse.isStorageFull());
        assertEquals("PORT IN USE", portInUse.getCategory());

        HomeScreen.ErrorSummary crashLoop = HomeScreen.classifyError(
                JellyfinController.State.CRASH_LOOP,
                "",
                2048L
        );
        assertEquals("CRASH LOOP", crashLoop.getCategory());

        HomeScreen.ErrorSummary setupErr = HomeScreen.classifyError(
                JellyfinController.State.FAILED,
                "runtime extract failed due to IO",
                2048L
        );
        assertEquals("SETUP ERROR", setupErr.getCategory());

        HomeScreen.ErrorSummary lmk = HomeScreen.classifyError(
                JellyfinController.State.CRASHED,
                "Process killed (SIGKILL exit 137)",
                2048L
        );
        assertEquals("STOPPED BY ANDROID", lmk.getCategory());

        HomeScreen.ErrorSummary fallback = HomeScreen.classifyError(
                JellyfinController.State.FAILED,
                "",
                2048L
        );
        assertEquals("STARTUP ISSUE", fallback.getCategory());
    }

    @Test
    public void testStorageScreenSkipsSymlinksInSizeCalculation() throws Exception {
        File root = Files.createTempDirectory("fishbowl_storage_test").toFile();
        File outside = Files.createTempDirectory("fishbowl_outside_test").toFile();
        File inside = new File(root, "inside");
        assertTrue(inside.mkdirs());

        File realFile = new File(inside, "real.bin");
        byte[] insideBytes = new byte[100];
        try (FileOutputStream fos = new FileOutputStream(realFile)) {
            fos.write(insideBytes);
        }

        File outsideFile = new File(outside, "external.bin");
        byte[] outsideBytes = new byte[2048];
        try (FileOutputStream fos = new FileOutputStream(outsideFile)) {
            fos.write(outsideBytes);
        }

        assertEquals(0L, StorageScreen.calculateDirectorySize(null));
        assertFalse(StorageScreen.isSymbolicLink(inside));
        assertFalse(StorageScreen.isSymbolicLink(realFile));
        assertEquals(100L, StorageScreen.calculateDirectorySize(inside));

        File sharedLink = new File(inside, "shared");
        boolean linkCreated = false;
        try {
            Files.createSymbolicLink(sharedLink.toPath(), outside.toPath());
            linkCreated = true;
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            // Unprivileged Windows environments can fall back to an NTFS directory junction
            if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                Process proc = new ProcessBuilder(
                        "cmd.exe", "/c", "mklink", "/J",
                        sharedLink.getAbsolutePath(),
                        outside.getAbsolutePath()
                ).start();
                linkCreated = proc.waitFor() == 0 && sharedLink.exists();
            }
        }

        try {
            if (linkCreated) {
                assertTrue(
                        "Symlink / junction should be detected and excluded",
                        StorageScreen.isSymbolicLink(sharedLink)
                );
                assertEquals(
                        "Symlink target bytes must not be included in directory size",
                        100L,
                        StorageScreen.calculateDirectorySize(inside)
                );
                assertEquals(0L, StorageScreen.calculateDirectorySize(sharedLink));
            }
        } finally {
            if (sharedLink.exists()) {
                sharedLink.delete();
            }
            assertTrue("Outside target file must remain intact", outsideFile.exists());
            realFile.delete();
            inside.delete();
            root.delete();
            outsideFile.delete();
            outside.delete();
        }
    }
}
