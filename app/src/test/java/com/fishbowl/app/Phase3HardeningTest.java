package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.fishbowl.app.core.AppPaths;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unit tests for Phase 3 hardening:
 * - JellyfinController serialized non-blocking crash recovery & generation cancellation
 * - JellyfinAccountManager live DB scoping, active-process write guard, and hash validation
 * - PasswordResetManager app-private directory continuity
 */
public class Phase3HardeningTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private File testFilesDir;

    @Before
    public void setUp() throws Exception {
        testFilesDir = tempFolder.newFolder("fishbowl_files");
        AppPaths.setFilesDirForTesting(testFilesDir);
        JellyfinAccountManager.setBypassProcessGuardForTesting(false);
        JellyfinController jc = JellyfinController.getInstance();
        jc.resetForTest(JellyfinController.State.STOPPED);
        jc.setRecoveryBaseDelayMsForTest(3000L);
    }

    @After
    public void tearDown() {
        JellyfinController jc = JellyfinController.getInstance();
        jc.setRecoveryBaseDelayMsForTest(3000L);
        jc.resetForTest(JellyfinController.State.STOPPED);
        JellyfinAccountManager.setBypassProcessGuardForTesting(false);
        AppPaths.resetForTesting();
    }

    @Test
    public void testCrashRecoveryIsNonBlockingAndCancelledImmediatelyByStop() throws Exception {
        JellyfinController jc = JellyfinController.getInstance();
        jc.setRecoveryBaseDelayMsForTest(10_000L);
        jc.setStateForTest(JellyfinController.State.CRASHED);

        int initialGen = jc.getLaunchGenerationForTest();
        jc.dispatchCrashRecoveryForTest(null);

        long deadline = System.currentTimeMillis() + 3000L;
        while (!jc.hasPendingRecoveryForTest() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15);
        }
        assertTrue("Crash recovery retry should be scheduled cleanly", jc.hasPendingRecoveryForTest());

        long stopStart = System.currentTimeMillis();
        jc.stop();
        long stopElapsed = System.currentTimeMillis() - stopStart;

        assertTrue("stop() must never block on recovery backoff sleep", stopElapsed < 1000L);
        assertFalse("stop() must cancel scheduled crash recovery immediately", jc.hasPendingRecoveryForTest());
        assertTrue("stop() must bump launch generation to invalidate stale retries",
                jc.getLaunchGenerationForTest() > initialGen);
    }

    @Test
    public void testCrashRecoveryTransitionsToCrashLoopWhenRetriesExhausted() throws Exception {
        JellyfinController jc = JellyfinController.getInstance();
        jc.setStateForTest(JellyfinController.State.CRASHED);
        for (int i = 0; i < JellyfinController.getMaxAutoRestarts(); i++) {
            jc.incrementAutoRestartCountForTest();
        }

        CountDownLatch crashLoopLatch = new CountDownLatch(1);
        JellyfinController.Listener listener = state -> {
            if (state == JellyfinController.State.CRASH_LOOP) {
                crashLoopLatch.countDown();
            }
        };
        jc.addListener(listener);
        try {
            jc.dispatchCrashRecoveryForTest(null);
            assertTrue("Controller must transition to CRASH_LOOP once max restarts are exhausted",
                    crashLoopLatch.await(5, TimeUnit.SECONDS));
        } finally {
            jc.removeListener(listener);
        }
    }

    @Test
    public void testOnNetworkChangedNotifiesListenersWhileRunning() throws Exception {
        JellyfinController jc = JellyfinController.getInstance();
        jc.setStateForTest(JellyfinController.State.RUNNING);

        CountDownLatch latch = new CountDownLatch(2);
        AtomicBoolean sawRunning = new AtomicBoolean(false);
        JellyfinController.Listener listener = state -> {
            if (state == JellyfinController.State.RUNNING) {
                sawRunning.set(true);
            }
            latch.countDown();
        };
        jc.addListener(listener);
        try {
            jc.onNetworkChanged(null, "192.168.1.42");
            assertTrue(latch.await(3, TimeUnit.SECONDS));
            assertTrue(sawRunning.get());
        } finally {
            jc.removeListener(listener);
        }
    }

    @Test
    public void testAccountManagerLiveDbScopingAndWriteGuard() {
        assertEquals(AppPaths.getJellyfinDbFile(), JellyfinAccountManager.getLiveDatabaseFile());
        assertEquals(JellyfinAccountManager.AdminSetupState.NO_DATABASE, JellyfinAccountManager.detectAdminSetupState());
        assertFalse(JellyfinAccountManager.isAdminConfigured());

        JellyfinController jc = JellyfinController.getInstance();
        jc.setStateForTest(JellyfinController.State.RUNNING);
        assertFalse("Password writes must be blocked while Jellyfin is running",
                JellyfinAccountManager.setPassword(null, "admin", "newSecret123"));
        assertFalse("Blank resets must be blocked while Jellyfin is running",
                JellyfinAccountManager.resetPasswordToBlank(null, "admin"));
    }

    @Test
    public void testAccountManagerPbkdf2ValidationAndMalformedInputs() {
        String validHash = JellyfinAccountManager.hashJellyfinPassword("SecretPass#2026");
        assertNotNull(validHash);
        assertTrue(JellyfinAccountManager.isRecognizedPbkdf2Hash(validHash));
        assertTrue(JellyfinAccountManager.verifyPasswordHash("SecretPass#2026", validHash));
        assertFalse(JellyfinAccountManager.verifyPasswordHash("WrongPass", validHash));

        // Alternate iteration encoding format without "iterations=" prefix
        String noPrefixHash = validHash.replace("iterations=", "");
        assertTrue(JellyfinAccountManager.verifyPasswordHash("SecretPass#2026", noPrefixHash));

        // Malformed hex, unrecognized hash formats, and empty inputs must fail safely without throwing
        assertFalse(JellyfinAccountManager.isRecognizedPbkdf2Hash("$argon2id$v=19$abc"));
        assertFalse(JellyfinAccountManager.verifyPasswordHash("SecretPass#2026", "$PBKDF2-SHA512$iterations=210000$ODD$ZZZZ"));
        assertFalse(JellyfinAccountManager.verifyPasswordHash("SecretPass#2026", "$PBKDF2-SHA512$iterations=0$AA$BB"));
        assertFalse(JellyfinAccountManager.verifyPasswordHash(null, validHash));
        assertFalse(JellyfinAccountManager.verifyPasswordHash("SecretPass#2026", null));
    }

    @Test
    public void testPasswordResetDirectoryUsesAppPrivatePath() {
        File dir = PasswordResetManager.getPasswordDirectory(null);
        assertTrue(dir.getAbsolutePath().endsWith("password_resets"));
        assertFalse(dir.getAbsolutePath().contains("/sdcard/FishbowlMedia"));
    }
}
