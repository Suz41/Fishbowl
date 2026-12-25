package com.fishbowl.app;

import android.os.SystemClock;
import com.fishbowl.app.core.HostMaintenance;
import java.io.File;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class HostMaintenanceTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void automaticWorkWaitsForStableIdleAndHeadroom() {
        long now = SystemClock.elapsedRealtime() + 120000;
        assertFalse(HostMaintenance.canRun(true, false, false, 500, now));
        assertFalse(HostMaintenance.canRun(false, false, false, 500, now + 59999));
        now += 60000;
        assertFalse(HostMaintenance.canRun(false, true, false, 500, now));
        assertFalse(HostMaintenance.canRun(false, false, true, 500, now));
        assertFalse(HostMaintenance.canRun(false, false, false, 199, now));
        assertTrue(HostMaintenance.canRun(false, false, false, 200, now));
    }

    @Test public void memoryPressurePausesPosterLoadingTemporarily() {
        HostMaintenance.memoryPressure();
        assertTrue(HostMaintenance.underPressure());
        ShadowSystemClock.advanceBy(61, TimeUnit.SECONDS);
        assertFalse(HostMaintenance.underPressure());
    }

    @Test public void remountMustMatchVolumeAndRespectPathBoundaries() {
        String root = "/storage/ABCD-1234";
        assertTrue(HostMaintenance.volumeChanged(root, false));
        try {
            assertFalse(HostMaintenance.volumeChanged(root + "5", true));
            assertTrue(HostMaintenance.offline(Collections.singletonList(root + "/Movies")));
            assertFalse(HostMaintenance.offline(Collections.singletonList(root + "5/Movies")));
        } finally {
            assertTrue(HostMaintenance.volumeChanged(root, true));
        }
        assertFalse(HostMaintenance.offline(Collections.singletonList(root)));
    }

    @Test public void cleanupRefusesDisconnectedVolumeEvenIfDirectoryStillExists() throws Exception {
        File root = temp.newFolder("disk");
        File library = new File(root, "Movies");
        assertTrue(library.mkdir());
        assertTrue(MediaStorageManager.isStorageAccessReliable(library));
        HostMaintenance.volumeChanged(root.getAbsolutePath(), false);
        try {
            assertFalse(MediaStorageManager.isStorageAccessReliable(library));
        } finally {
            HostMaintenance.resetVolumeEvents();
        }
        assertTrue(MediaStorageManager.isStorageAccessReliable(library));
    }

    @Test public void onlyOldGeneratedSegmentsArePruned() throws Exception {
        File dir = temp.newFolder(".cache", "jellyfin", "transcodes");
        String id = "abcdef0123456789abcdef0123456789";
        File old = new File(dir, id + "0.ts");
        File recent = new File(dir, id + "1.ts");
        File media = new File(dir, "film.ts");
        File link = new File(dir, id + "2.ts");
        assertTrue(old.createNewFile());
        assertTrue(recent.createNewFile());
        assertTrue(media.createNewFile());
        assertTrue(old.setLastModified(1000));
        assertTrue(media.setLastModified(1000));
        boolean symlinkCreated = false;
        try {
            Files.createSymbolicLink(link.toPath(), media.toPath());
            symlinkCreated = true;
        } catch (java.nio.file.FileSystemException e) {
            // Unprivileged Windows hosts disallow symlinks; Linux CI still enforces symlink safety.
            if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) throw e;
        }
        assertEquals(1, HostMaintenance.pruneSegments(temp.getRoot(), System.currentTimeMillis()));
        assertFalse(old.exists());
        assertTrue(recent.exists());
        if (symlinkCreated) assertTrue(link.exists());
        assertTrue(media.exists());
    }

    @Test public void excessRecentSegmentsAreTrimmedOldestFirstDownToTarget() throws Exception {
        File dir = temp.newFolder(".cache", "jellyfin", "transcodes");
        String id = "0123456789abcdef0123456789abcdef";
        long now = System.currentTimeMillis();
        File s1 = new File(dir, id + "1.ts");
        File s2 = new File(dir, id + "2.ts");
        File s3 = new File(dir, id + "3.ts");
        File keep = new File(dir, "keep.ts");
        byte[] chunk = new byte[100];
        java.nio.file.Files.write(s1.toPath(), chunk);
        java.nio.file.Files.write(s2.toPath(), chunk);
        java.nio.file.Files.write(s3.toPath(), chunk);
        java.nio.file.Files.write(keep.toPath(), chunk);
        assertTrue(s1.setLastModified(now - 30_000L));
        assertTrue(s2.setLastModified(now - 20_000L));
        assertTrue(s3.setLastModified(now - 10_000L));
        assertTrue(keep.setLastModified(now - 40_000L));
        assertEquals(2, HostMaintenance.pruneSegments(temp.getRoot(), now, 250L, 150L));
        assertFalse(s1.exists());
        assertFalse(s2.exists());
        assertTrue(s3.exists());
        assertTrue(keep.exists());
    }

    @Test public void pruneSegmentsAlsoCleansFmp4MediaAndInitSegments() throws Exception {
        File dir = temp.newFolder(".cache", "jellyfin", "transcodes");
        String id = "3dfa8c466dee2f91c72add10d09c38da";
        long now = System.currentTimeMillis();
        File initMp4 = new File(dir, id + "-1.mp4");
        File segMp4 = new File(dir, id + "208.mp4");
        File m3u8 = new File(dir, id + ".m3u8");
        File userMovie = new File(dir, "movie.mp4");
        Files.write(initMp4.toPath(), new byte[100]);
        Files.write(segMp4.toPath(), new byte[100]);
        Files.write(m3u8.toPath(), new byte[50]);
        Files.write(userMovie.toPath(), new byte[100]);
        assertTrue(initMp4.setLastModified(now - 90_000_000L));
        assertTrue(segMp4.setLastModified(now - 90_000_000L));
        assertTrue(m3u8.setLastModified(now - 90_000_000L));
        assertTrue(userMovie.setLastModified(now - 90_000_000L));

        assertEquals(3, HostMaintenance.pruneSegments(temp.getRoot(), now));
        assertFalse(initMp4.exists());
        assertFalse(segMp4.exists());
        assertFalse(m3u8.exists());
        assertTrue(userMovie.exists());
    }

    @Test public void pruneUnusedRuntimeArtifactsRemovesOnlyStaticAndStaleTempFiles() throws Exception {
        long now = System.currentTimeMillis();
        File filesDir = temp.newFolder("files");
        File cacheDir = temp.newFolder("cache");
        File usrLib = new File(filesDir, "usr/lib/dotnet/shared");
        assertTrue(usrLib.mkdirs());
        File staticArchive = new File(usrLib, "libcoreclr_static.a");
        File sharedSo = new File(usrLib, "libcoreclr.so");
        File manualBak = new File(filesDir, "usr.orig_p65");
        assertTrue(manualBak.mkdirs());
        File bakFile = new File(manualBak, "keep.so");
        File oldStage = new File(filesDir, "usr.staging_old");
        assertTrue(oldStage.mkdirs());
        File oldStageFile = new File(oldStage, "half.bin");
        File exportDir = new File(cacheDir, "diagnostic-exports");
        assertTrue(exportDir.mkdirs());
        File oldZip = new File(exportDir, "old.zip");
        File newZip = new File(exportDir, "new.zip");

        Files.write(staticArchive.toPath(), new byte[100]);
        Files.write(sharedSo.toPath(), new byte[50]);
        Files.write(bakFile.toPath(), new byte[50]);
        Files.write(oldStageFile.toPath(), new byte[40]);
        Files.write(oldZip.toPath(), new byte[30]);
        Files.write(newZip.toPath(), new byte[30]);
        assertTrue(oldStage.setLastModified(now - 7_200_000L));
        assertTrue(oldZip.setLastModified(now - 90_000_000L));
        assertTrue(newZip.setLastModified(now - 1_000L));

        long freed = HostMaintenance.pruneUnusedRuntimeArtifacts(filesDir, cacheDir, now);
        assertEquals(170L, freed);
        assertFalse(staticArchive.exists());
        assertFalse(oldStage.exists());
        assertFalse(oldZip.exists());
        assertTrue(sharedSo.exists());
        assertTrue(bakFile.exists());
        assertTrue(newZip.exists());
    }

    @Test public void pruneStaleMkvRepairTempRespectsBusyAgeAndFilePatterns() throws Exception {
        long now = System.currentTimeMillis();
        File extFiles = temp.newFolder("ext_files");
        File cacheDir = temp.newFolder("cache_mkv");
        File tmpDir = new File(extFiles, "mkv_repair_tmp");
        File stagingDir = new File(cacheDir, "mkv_repair_staging");
        assertTrue(tmpDir.mkdirs() && stagingDir.mkdirs());

        File staleTmp = new File(tmpDir, ".repair_100_old.tmp.mkv");
        File recentTmp = new File(tmpDir, ".repair_200_new.tmp.mkv");
        File keepMedia = new File(tmpDir, "movie.mkv");
        File staleStage = new File(stagingDir, "src_100_old.mkv");
        File recentStage = new File(stagingDir, "src_200_new.mkv");

        Files.write(staleTmp.toPath(), new byte[120]);
        Files.write(recentTmp.toPath(), new byte[60]);
        Files.write(keepMedia.toPath(), new byte[50]);
        Files.write(staleStage.toPath(), new byte[80]);
        Files.write(recentStage.toPath(), new byte[40]);
        assertTrue(staleTmp.setLastModified(now - 2_000_000L));
        assertTrue(recentTmp.setLastModified(now - 600_000L));
        assertTrue(keepMedia.setLastModified(now - 2_000_000L));
        assertTrue(staleStage.setLastModified(now - 2_000_000L));
        assertTrue(recentStage.setLastModified(now - 600_000L));

        assertEquals(300L, HostMaintenance.measureMkvRepairTemp(extFiles, cacheDir));

        // Never delete while a repair job is active.
        assertEquals(0L, HostMaintenance.pruneStaleMkvRepairTemp(extFiles, cacheDir, true, now));
        assertTrue(staleTmp.exists());
        assertTrue(staleStage.exists());

        // Default idle auto-cleanup removes only >30 min .repair_*.tmp.mkv and src_* leftovers.
        assertEquals(200L, HostMaintenance.pruneStaleMkvRepairTemp(extFiles, cacheDir, false, now));
        assertFalse(staleTmp.exists());
        assertFalse(staleStage.exists());
        assertTrue(recentTmp.exists());
        assertTrue(recentStage.exists());
        assertTrue(keepMedia.exists());

        // Explicit manual clear (maxAgeMs=0) removes remaining idle leftovers while keeping media files.
        assertEquals(100L, HostMaintenance.pruneStaleMkvRepairTemp(extFiles, cacheDir, false, now, 0L));
        assertFalse(recentTmp.exists());
        assertFalse(recentStage.exists());
        assertTrue(keepMedia.exists());
        assertEquals(0L, HostMaintenance.measureMkvRepairTemp(extFiles, cacheDir));
    }

    @Test public void transcodeCountExpiresWhenSessionPollingFails() {
        JellyfinController controller = JellyfinController.getInstance();
        controller.recordTranscodes(2);
        assertTrue(controller.isTranscodingActive());
        assertEquals(2, controller.getTranscodeStatus().activeSessionCount);
        ShadowSystemClock.advanceBy(46, TimeUnit.SECONDS);
        assertFalse(controller.isTranscodingActive());
        controller.recordTranscodes(0);
    }

    @Test public void multitaskingKeepsLockButServiceTeardownPreventsRenewal() throws Exception {
        org.robolectric.android.controller.ServiceController<JellyfinServerService> lifecycle =
                org.robolectric.Robolectric.buildService(JellyfinServerService.class).create();
        JellyfinServerService service = lifecycle.get();
        android.content.Intent keep = new android.content.Intent(JellyfinServerService.ACTION_KEEP_ALIVE);
        assertEquals(android.app.Service.START_STICKY, service.onStartCommand(keep, 0, 1));
        android.os.PowerManager.WakeLock lock =
                org.robolectric.util.ReflectionHelpers.getField(service, "wakeLock");
        Runnable renew = org.robolectric.util.ReflectionHelpers.getField(service, "renewWakeLock");
        assertTrue(lock.isHeld());
        service.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW);
        service.onTaskRemoved(keep);
        assertTrue(lock.isHeld());
        assertTrue(HostMaintenance.underPressure());
        lock.release();
        renew.run();
        assertTrue(lock.isHeld());
        lifecycle.destroy();
        assertFalse(lock.isHeld());
        renew.run();
        assertFalse(lock.isHeld());
    }
}
