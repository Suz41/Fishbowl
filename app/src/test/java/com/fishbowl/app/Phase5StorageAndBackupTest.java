package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import com.fishbowl.app.backup.BackupPart;
import com.fishbowl.app.backup.BackupPreferences;
import com.fishbowl.app.backup.BackupRequest;
import com.fishbowl.app.storage.StorageHealthChecker;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Unit tests for Fishbowl 2.0 Phase 5:
 * Storage simplification, non-mutating diagnostics, StorageHealthChecker,
 * BackupPreferences, BackupPart defaults, WAL cleanup, package path rewriting,
 * format compatibility validation, and retention pruning.
 */
public class Phase5StorageAndBackupTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void testStorageHealthCheckerDeduplicatesAndNormalizes() {
        List<String> input = Arrays.asList(
                "/mnt/media_rw/ABCD-1234/Movies/",
                "/storage/ABCD-1234/Movies",
                "/mnt/pass_through/0/ABCD-1234/Movies/",
                "",
                "   ",
                null,
                "/storage/emulated/0/TV/",
                "/storage/emulated/0/TV"
        );

        List<String> actual = StorageHealthChecker.deduplicateAndNormalizePaths(input);
        assertEquals(
                Arrays.asList("/storage/ABCD-1234/Movies", "/storage/emulated/0/TV"),
                actual
        );
    }

    @Test
    public void testStorageHealthCheckerInspectFolderStatuses() {
        StorageHealthChecker.FolderHealth blank =
                StorageHealthChecker.inspectFolder(null, "   ", Collections.emptyList());
        assertEquals(StorageHealthChecker.FolderStatus.INVALID, blank.getStatus());

        StorageHealthChecker.FolderHealth traversal =
                StorageHealthChecker.inspectFolder(null, "/storage/emulated/0/../Movies", Collections.emptyList());
        assertEquals(StorageHealthChecker.FolderStatus.INVALID, traversal.getStatus());

        StorageHealthChecker.FolderHealth unmountedUsb =
                StorageHealthChecker.inspectFolder(null, "/storage/12AB-34CD/Movies", Collections.emptyList());
        assertEquals(StorageHealthChecker.FolderStatus.DRIVE_UNAVAILABLE, unmountedUsb.getStatus());
        assertTrue(unmountedUsb.isRemovable());

        List<StorageDriveHelper.DriveInfo> mountedUsbDrives = Collections.singletonList(
                new StorageDriveHelper.DriveInfo(
                        "12AB-34CD",
                        "USB Drive",
                        "/storage/12AB-34CD",
                        false,
                        true,
                        "mounted",
                        0L,
                        0L,
                        Collections.emptyList()
                )
        );
        StorageHealthChecker.FolderHealth mountedWithoutPermission =
                StorageHealthChecker.inspectFolder(null, "/storage/12AB-34CD/Movies", mountedUsbDrives);
        assertEquals(StorageHealthChecker.FolderStatus.PERMISSION_REVOKED, mountedWithoutPermission.getStatus());

        StorageHealthChecker.FolderHealth missingInternal =
                StorageHealthChecker.inspectFolder(null, "/storage/emulated/0/FishbowlMissingDirCheck", Collections.emptyList());
        assertEquals(StorageHealthChecker.FolderStatus.MISSING_DIRECTORY, missingInternal.getStatus());
        assertFalse(missingInternal.isRemovable());
    }

    @Test
    public void testBackupPreferencesPersistenceAndClamping() {
        InMemoryContext ctx = new InMemoryContext();

        assertEquals(BackupRequest.DEFAULT_RETENTION_COUNT, BackupPreferences.getRetentionCount(ctx));
        assertEquals(0, BackupPreferences.getScheduleIntervalHours(ctx));
        assertFalse(BackupPreferences.isIncludePluginsAndMetadata(ctx));
        assertNull(BackupPreferences.getDestinationTreeUri(ctx));
        assertNull(BackupPreferences.getDestinationDisplayLabel(ctx));

        BackupPreferences.setRetentionCount(ctx, 0);
        assertEquals(1, BackupPreferences.getRetentionCount(ctx));

        BackupPreferences.setRetentionCount(ctx, 99);
        assertEquals(20, BackupPreferences.getRetentionCount(ctx));

        BackupPreferences.setRetentionCount(ctx, 10);
        assertEquals(10, BackupPreferences.getRetentionCount(ctx));

        BackupPreferences.setScheduleIntervalHours(ctx, -5);
        assertEquals(0, BackupPreferences.getScheduleIntervalHours(ctx));

        BackupPreferences.setScheduleIntervalHours(ctx, 24);
        assertEquals(24, BackupPreferences.getScheduleIntervalHours(ctx));

        BackupPreferences.setIncludePluginsAndMetadata(ctx, true);
        assertTrue(BackupPreferences.isIncludePluginsAndMetadata(ctx));

        ctx.getSharedPreferences(BackupPreferences.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(BackupPreferences.KEY_DEST_DISPLAY_NAME, "Custom Folder")
                .apply();
        BackupPreferences.setDestinationTreeUri(ctx, null, "Ignored");
        assertNull(BackupPreferences.getDestinationDisplayLabel(ctx));
    }

    @Test
    public void testBackupPartDefaults() {
        Set<BackupPart> core = BackupPart.coreDefaults();
        assertEquals(5, core.size());
        assertTrue(core.contains(BackupPart.PREFERENCES));
        assertTrue(core.contains(BackupPart.CONFIG));
        assertTrue(core.contains(BackupPart.LIBRARIES));
        assertTrue(core.contains(BackupPart.DATABASE));
        assertTrue(core.contains(BackupPart.PLUGINS));
        assertFalse(core.contains(BackupPart.PLUGINS_AND_METADATA));

        Set<BackupPart> all = BackupPart.all();
        assertEquals(6, all.size());
        assertTrue(all.contains(BackupPart.PLUGINS_AND_METADATA));

        BackupRequest defReq = new BackupRequest();
        assertEquals(core, defReq.getParts());
        assertTrue(defReq.getStopServerForConsistency());
        assertEquals(5, defReq.getRetentionCount());
    }

    @Test
    public void testDropStaleWal() throws Exception {
        File dbDir = tempFolder.newFolder("jf_data");
        File db = new File(dbDir, "jellyfin.db");
        File wal = new File(dbDir, "jellyfin.db-wal");
        File shm = new File(dbDir, "jellyfin.db-shm");
        File libWal = new File(dbDir, "library.db-wal");
        File keep = new File(dbDir, "keep.txt");

        for (File f : new File[]{db, wal, shm, libWal, keep}) {
            assertTrue(f.createNewFile());
        }

        assertTrue(BackupRestoreManager.hasWalOrShmFiles(dbDir));
        BackupRestoreManager.dropStaleWal(dbDir);

        assertFalse(BackupRestoreManager.hasWalOrShmFiles(dbDir));
        assertFalse(wal.exists());
        assertFalse(shm.exists());
        assertFalse(libWal.exists());
        assertTrue(db.exists());
        assertTrue(keep.exists());
    }

    @Test
    public void testRewriteLegacyPackagePaths() throws Exception {
        File cfgDir = tempFolder.newFolder("config");
        File subDir = new File(cfgDir, "jellyfin");
        assertTrue(subDir.mkdirs());

        File xmlFile = new File(subDir, "system.xml");
        File jsonFile = new File(cfgDir, "settings.json");
        File binaryFile = new File(subDir, "thumb.jpg");

        writeText(xmlFile, "<Path>/data/data/com.termux/files/home/Movies</Path>");
        writeText(jsonFile, "{\"root\":\"/data/data/com.termux/files/usr/lib\"}");
        writeText(binaryFile, "/data/data/com.termux/should_not_change");

        BackupRestoreManager.rewriteLegacyPackagePaths(cfgDir, "com.fishbowl.app");

        assertEquals(
                "<Path>/data/data/com.fishbowl.app/files/home/Movies</Path>",
                new String(Files.readAllBytes(xmlFile.toPath()), StandardCharsets.UTF_8)
        );
        assertEquals(
                "{\"root\":\"/data/data/com.fishbowl.app/files/usr/lib\"}",
                new String(Files.readAllBytes(jsonFile.toPath()), StandardCharsets.UTF_8)
        );
        assertEquals(
                "/data/data/com.termux/should_not_change",
                new String(Files.readAllBytes(binaryFile.toPath()), StandardCharsets.UTF_8)
        );
    }

    @Test
    public void testCheckBackupCompatibilityVersions() throws Exception {
        File staging = tempFolder.newFolder("staging");
        File meta = new File(staging, BackupRestoreManager.META_FILENAME);

        try {
            BackupRestoreManager.checkBackupCompatibility(staging);
            fail("Missing meta file must throw IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // Expected
        }

        for (int ver : new int[]{1, 2, 3, 4}) {
            writeText(meta, "{\"formatVersion\":" + ver + "}");
            BackupRestoreManager.checkBackupCompatibility(staging);
        }

        writeText(meta, "{\"formatVersion\":99}");
        try {
            BackupRestoreManager.checkBackupCompatibility(staging);
            fail("Future format version 99 must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("v99"));
        }
    }

    @Test
    public void testPruneOldBackupsKeepsLatest3() throws Exception {
        File backupDir = tempFolder.newFolder("Backups");
        long baseTime = 1_700_000_000_000L;

        List<File> created = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            File f = new File(backupDir, "FishBowl_Backup_2026010" + i + "_120000.zip");
            assertTrue(f.createNewFile());
            assertTrue(f.setLastModified(baseTime + (i * 10_000L)));
            created.add(f);
        }
        File unrelatedZip = new File(backupDir, "user_notes.zip");
        File readme = new File(backupDir, "README.txt");
        assertTrue(unrelatedZip.createNewFile());
        assertTrue(readme.createNewFile());

        BackupRestoreManager.pruneOldBackups(backupDir, 3);

        assertFalse("Oldest backup 1 should be pruned", created.get(0).exists());
        assertFalse("Oldest backup 2 should be pruned", created.get(1).exists());
        assertTrue("Backup 3 should be kept", created.get(2).exists());
        assertTrue("Backup 4 should be kept", created.get(3).exists());
        assertTrue("Newest backup 5 should be kept", created.get(4).exists());
        assertTrue("Non-FishBowl zip should not be touched", unrelatedZip.exists());
        assertTrue("Non-zip file should not be touched", readme.exists());
    }

    @Test
    public void testMediaStorageSubdirectoriesAndNonMutatingDiagnostics() throws Exception {
        Set<String> required = new HashSet<>(Arrays.asList(MediaStorageManager.REQUIRED_SUBDIRECTORIES));
        assertTrue(required.contains(MediaStorageManager.SUB_DOWNLOADS));
        assertTrue(required.contains(MediaStorageManager.SUB_MOVIES));
        assertTrue(required.contains(MediaStorageManager.SUB_TV));
        assertTrue(required.contains(MediaStorageManager.SUB_MUSIC));
        assertTrue(required.contains(MediaStorageManager.SUB_DATA));
        assertTrue(required.contains(MediaStorageManager.SUB_PASSWORD));
        assertTrue(required.contains(MediaStorageManager.SUB_BACKUPS));

        assertFalse(required.contains(MediaStorageManager.SUB_DOWNLOADS_RADARR));
        assertFalse(required.contains(MediaStorageManager.SUB_DOWNLOADS_SONARR));
        assertFalse(required.contains(MediaStorageManager.SUB_DOWNLOADS_TORRENTS));

        File mediaRoot = tempFolder.newFolder("FishbowlMedia");
        assertTrue(new File(mediaRoot, MediaStorageManager.SUB_MOVIES).mkdirs());
        assertTrue(new File(mediaRoot, MediaStorageManager.SUB_TV).mkdirs());
        assertTrue(new File(mediaRoot, MediaStorageManager.SUB_MUSIC).mkdirs());
        FileDownloadsCheck(mediaRoot);

        InMemoryContext ctx = new InMemoryContext();
        SharedPreferences prefs = ctx.getSharedPreferences("fishbowl_storage", Context.MODE_PRIVATE);
        prefs.edit().putString("media_root", mediaRoot.getAbsolutePath()).apply();

        int fileCountBefore = countEntriesRecursive(mediaRoot);
        MediaStorageManager manager = MediaStorageManager.getInstance(ctx);
        MediaStorageManager.StorageDiagnosticResult diag = manager.runDiagnostics();
        int fileCountAfter = countEntriesRecursive(mediaRoot);

        assertTrue(diag.rootExists);
        assertTrue(diag.jellyfinAccess);
        assertFalse(diag.radarrAccess);
        assertFalse(diag.sonarrAccess);
        assertFalse(diag.transmissionAccess);
        assertEquals("runDiagnostics must not create probe or companion files", fileCountBefore, fileCountAfter);
    }

    private static void FileDownloadsCheck(File root) {
        assertFalse(new File(root, MediaStorageManager.SUB_DOWNLOADS_RADARR).exists());
        assertFalse(new File(root, MediaStorageManager.SUB_DOWNLOADS_SONARR).exists());
    }

    private static int countEntriesRecursive(File dir) {
        if (dir == null || !dir.exists()) return 0;
        File[] children = dir.listFiles();
        if (children == null) return 0;
        int total = children.length;
        for (File child : children) {
            if (child.isDirectory()) {
                total += countEntriesRecursive(child);
            }
        }
        return total;
    }

    private static void writeText(File file, String content) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static final class InMemoryContext extends ContextWrapper {
        private final Map<String, InMemorySharedPreferences> prefsMap = new HashMap<>();

        InMemoryContext() {
            super(null);
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            InMemorySharedPreferences sp = prefsMap.get(name);
            if (sp == null) {
                sp = new InMemorySharedPreferences();
                prefsMap.put(name, sp);
            }
            return sp;
        }
    }

    private static final class InMemorySharedPreferences implements SharedPreferences {
        private final Map<String, Object> data = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String key, String defValue) { Object v = data.get(key); return v instanceof String ? (String) v : defValue; }
        @Override @SuppressWarnings("unchecked") public Set<String> getStringSet(String key, Set<String> defValues) { Object v = data.get(key); return v instanceof Set ? new HashSet<>((Set<String>) v) : defValues; }
        @Override public int getInt(String key, int defValue) { Object v = data.get(key); return v instanceof Integer ? (Integer) v : defValue; }
        @Override public long getLong(String key, long defValue) { Object v = data.get(key); return v instanceof Long ? (Long) v : defValue; }
        @Override public float getFloat(String key, float defValue) { Object v = data.get(key); return v instanceof Float ? (Float) v : defValue; }
        @Override public boolean getBoolean(String key, boolean defValue) { Object v = data.get(key); return v instanceof Boolean ? (Boolean) v : defValue; }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> pending = new HashMap<>();
                private final Set<String> removals = new HashSet<>();
                private boolean clearAll = false;

                @Override public Editor putString(String key, String value) { if (value == null) removals.add(key); else pending.put(key, value); return this; }
                @Override public Editor putStringSet(String key, Set<String> values) { if (values == null) removals.add(key); else pending.put(key, new HashSet<>(values)); return this; }
                @Override public Editor putInt(String key, int value) { pending.put(key, value); return this; }
                @Override public Editor putLong(String key, long value) { pending.put(key, value); return this; }
                @Override public Editor putFloat(String key, float value) { pending.put(key, value); return this; }
                @Override public Editor putBoolean(String key, boolean value) { pending.put(key, value); return this; }
                @Override public Editor remove(String key) { removals.add(key); return this; }
                @Override public Editor clear() { clearAll = true; return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    if (clearAll) data.clear();
                    for (String k : removals) data.remove(k);
                    data.putAll(pending);
                }
            };
        }
    }
}
