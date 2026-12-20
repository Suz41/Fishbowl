package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.content.ContextWrapper;

import com.fishbowl.app.backup.BackupDiscovery;
import com.fishbowl.app.backup.BackupInspection;
import com.fishbowl.app.backup.BackupPart;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Regression tests for Phase 1 (v1.4.11-beta.1):
 * Archive completeness (libraries + plugins), manifest inspection, undeclared entry rejection,
 * stale cache temp cleanup, and pre-update naming.
 */
public class BackupRecoveryHardeningTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void testInspectZipFileValidAndCorrupt() throws Exception {
        File staging = tempFolder.newFolder("inspect_staging");
        File pluginDll = new File(staging, "jellyfin_plugins/Trakt_33.0.0.0/Trakt.dll");
        File libraryLink = new File(staging, "jellyfin_root/default/Movies/Movies.mblink");
        assertTrue(pluginDll.getParentFile().mkdirs());
        assertTrue(libraryLink.getParentFile().mkdirs());

        byte[] dllData = "MZ_DUMMY_PLUGIN_BYTES".getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream fos = new FileOutputStream(pluginDll)) {
            fos.write(dllData);
        }
        byte[] linkData = "/storage/emulated/0/FishbowlMedia/Movies".getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream fos = new FileOutputStream(libraryLink)) {
            fos.write(linkData);
        }

        JSONArray items = new JSONArray();
        items.put(new JSONObject()
                .put("path", "jellyfin_plugins/Trakt_33.0.0.0/Trakt.dll")
                .put("size", pluginDll.length())
                .put("sha256", BackupRestoreManager.computeSHA256(pluginDll))
                .put("component", "plugins"));
        items.put(new JSONObject()
                .put("path", "jellyfin_root/default/Movies/Movies.mblink")
                .put("size", libraryLink.length())
                .put("sha256", BackupRestoreManager.computeSHA256(libraryLink))
                .put("component", "libraries"));

        JSONArray parts = new JSONArray(Arrays.asList(
                BackupPart.LIBRARIES.name(),
                BackupPart.PLUGINS.name()
        ));

        long ts = 1_765_000_000_000L;
        JSONObject meta = new JSONObject()
                .put("formatVersion", BackupRestoreManager.CURRENT_FORMAT_VERSION)
                .put("app", "FishBowl")
                .put("version", "1.4.10-beta.2")
                .put("timestamp", ts)
                .put("includedParts", parts)
                .put("itemsCount", 2)
                .put("items", items);

        File metaFile = new File(staging, BackupRestoreManager.META_FILENAME);
        try (FileOutputStream fos = new FileOutputStream(metaFile)) {
            fos.write(meta.toString(2).getBytes(StandardCharsets.UTF_8));
        }

        File validZip = tempFolder.newFile("FishBowl_Backup_20261216_120000.zip");
        BackupRestoreManager.zipDirectory(staging, validZip);
        BackupRestoreManager.verifyGeneratedBackupZip(validZip);

        BackupInspection ins = BackupDiscovery.inspectZipFile(validZip);
        assertTrue(ins.isValid());
        assertTrue(ins.isCompatible());
        assertEquals(4, ins.getFormatVersion());
        assertEquals("1.4.10-beta.2", ins.getAppVersion());
        assertEquals(ts, ins.getCreatedAtMs());
        assertEquals(2, ins.getItemsCount());
        assertTrue(ins.getIncludedParts().contains(BackupPart.PLUGINS.name()));
        assertTrue(ins.getIncludedParts().contains(BackupPart.LIBRARIES.name()));

        // Incompatible future format version is flagged invalid/incompatible
        File badVerZip = tempFolder.newFile("FishBowl_Backup_future.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(badVerZip))) {
            zos.putNextEntry(new ZipEntry(BackupRestoreManager.META_FILENAME));
            zos.write("{\"formatVersion\":99,\"app\":\"FishBowl\",\"version\":\"9.9.9\",\"items\":[]}".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        BackupInspection badIns = BackupDiscovery.inspectZipFile(badVerZip);
        assertFalse(badIns.isCompatible());
        assertTrue(badIns.getValidationMessage().contains("v99"));

        // Truncated/corrupt ZIP fails safely
        File corruptZip = tempFolder.newFile("FishBowl_Backup_corrupt.zip");
        try (FileOutputStream fos = new FileOutputStream(corruptZip)) {
            fos.write("NOT_A_VALID_ZIP_HEADER_1234567890".getBytes(StandardCharsets.UTF_8));
        }
        BackupInspection corruptIns = BackupDiscovery.inspectZipFile(corruptZip);
        assertFalse(corruptIns.isValid());
        assertFalse(corruptIns.isCompatible());
    }

    @Test
    public void testValidateManifestRejectsUndeclaredEntriesAndInvalidJson() throws Exception {
        File staging = tempFolder.newFolder("strict_manifest");
        File meta = new File(staging, BackupRestoreManager.META_FILENAME);

        try (FileOutputStream fos = new FileOutputStream(meta)) {
            fos.write("{not-valid-json".getBytes(StandardCharsets.UTF_8));
        }
        try {
            BackupRestoreManager.checkBackupCompatibility(staging);
            fail("Malformed JSON must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected
        }

        File legitimate = new File(staging, "shared_prefs/a.xml");
        assertTrue(legitimate.getParentFile().mkdirs());
        try (FileOutputStream fos = new FileOutputStream(legitimate)) {
            fos.write("<map/>".getBytes(StandardCharsets.UTF_8));
        }

        File stray = new File(staging, "shared_prefs/stray_unlisted.xml");
        try (FileOutputStream fos = new FileOutputStream(stray)) {
            fos.write("<evil/>".getBytes(StandardCharsets.UTF_8));
        }

        JSONArray items = new JSONArray().put(
                new JSONObject()
                        .put("path", "shared_prefs/a.xml")
                        .put("size", legitimate.length())
                        .put("sha256", BackupRestoreManager.computeSHA256(legitimate))
        );
        JSONObject validMeta = new JSONObject()
                .put("formatVersion", 4)
                .put("app", "FishBowl")
                .put("items", items);
        try (FileOutputStream fos = new FileOutputStream(meta)) {
            fos.write(validMeta.toString().getBytes(StandardCharsets.UTF_8));
        }

        try {
            BackupRestoreManager.validateManifestIntegrity(staging);
            fail("Undeclared payload file must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("undeclared entry"));
        }
    }

    @Test
    public void testCleanStaleStagingDirsRemovesCacheTempZips() throws Exception {
        final File cacheDir = tempFolder.newFolder("cache");
        final File filesDir = tempFolder.newFolder("files");
        final File extFiles = tempFolder.newFolder("ext_files");

        File staleTmpZip = new File(cacheDir, "FishBowl_Backup_staging_12345.tmp.zip");
        File staleStageDir = new File(cacheDir, "fishbowl_backup_staging_12345");
        assertTrue(staleStageDir.mkdirs());
        assertTrue(staleTmpZip.createNewFile());

        File snapDir = new File(filesDir, "backup_prerestore_snapshot_999");
        assertTrue(snapDir.mkdirs());

        Context ctx = new ContextWrapper(null) {
            @Override
            public File getCacheDir() {
                return cacheDir;
            }

            @Override
            public File getFilesDir() {
                return filesDir;
            }

            @Override
            public File getExternalFilesDir(String type) {
                return extFiles;
            }
        };

        BackupRestoreManager.cleanStaleStagingDirs(ctx);
        assertFalse("Temp staging zip in cacheDir must be removed", staleTmpZip.exists());
        assertFalse("Temp staging dir in cacheDir must be removed", staleStageDir.exists());

        assertFalse(BackupRestoreManager.recoverInterruptedRestoreIfNeeded(ctx));
        assertFalse("Orphaned snapshot without journal must be cleaned", snapDir.exists());

        String name = BackupRestoreManager.buildTimestampedBackupName(BackupRestoreManager.PREUPDATE_PREFIX);
        assertTrue(name.startsWith("FishBowl_PreUpdate_"));
        assertTrue(name.endsWith(".zip"));
        assertNotNull(BackupPart.LIBRARIES.getZipFolder());
        assertNotNull(BackupPart.PLUGINS.getZipFolder());
    }

    @Test
    public void testInterruptedRestoreRollbackReplacesPartialFilesAndRemovesOriginallyAbsentDirs() throws Exception {
        final File fakeDataDir = tempFolder.newFolder("data_dir");
        final File filesDir = tempFolder.newFolder("files_root");
        final File sharedPrefs = new File(fakeDataDir, "shared_prefs");
        assertTrue(sharedPrefs.mkdirs());
        File origPref = new File(sharedPrefs, "fishbowl.xml");
        try (FileOutputStream fos = new FileOutputStream(origPref)) {
            fos.write("<map><boolean name=\"ok\" value=\"true\"/></map>".getBytes(StandardCharsets.UTF_8));
        }

        // Emulate pre-restore snapshot capturing shared_prefs cleanly + absent .config marker
        File snapDir = new File(filesDir, "backup_prerestore_snapshot_777");
        File snapPrefs = new File(snapDir, BackupPart.PREFERENCES.getZipFolder());
        assertTrue(snapPrefs.mkdirs());
        try (FileOutputStream fos = new FileOutputStream(new File(snapPrefs, "fishbowl.xml"))) {
            fos.write("<map><boolean name=\"ok\" value=\"true\"/></map>".getBytes(StandardCharsets.UTF_8));
        }

        // Write partial corrupt extra file from an aborted restore into shared_prefs
        File corruptExtra = new File(sharedPrefs, "aborted_partial.xml");
        assertTrue(corruptExtra.createNewFile());
        try (FileOutputStream fos = new FileOutputStream(origPref)) {
            fos.write("<corrupt/>".getBytes(StandardCharsets.UTF_8));
        }

        File journalFile = new File(filesDir, ".fishbowl_restore_journal.json");
        JSONObject journal = new JSONObject();
        journal.put("snapshotDir", snapDir.getAbsolutePath());
        journal.put("timestamp", System.currentTimeMillis());
        try (FileOutputStream fos = new FileOutputStream(journalFile)) {
            fos.write(journal.toString().getBytes(StandardCharsets.UTF_8));
        }

        Context ctx = new ContextWrapper(null) {
            @Override
            public File getFilesDir() {
                return filesDir;
            }

            @Override
            public File getCacheDir() {
                return filesDir;
            }

            @Override
            public android.content.pm.ApplicationInfo getApplicationInfo() {
                android.content.pm.ApplicationInfo info = new android.content.pm.ApplicationInfo();
                info.dataDir = fakeDataDir.getAbsolutePath();
                return info;
            }
        };

        assertTrue(BackupRestoreManager.recoverInterruptedRestoreIfNeeded(ctx));
        assertFalse("Partial file added during aborted restore must be removed on rollback", corruptExtra.exists());
        assertTrue("Original preferences file must be restored", origPref.exists());
        assertFalse("Restore journal must be cleared after rollback", journalFile.exists());
    }
}
