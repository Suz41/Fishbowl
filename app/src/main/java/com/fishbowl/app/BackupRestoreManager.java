package com.fishbowl.app;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.core.content.FileProvider;
import androidx.documentfile.provider.DocumentFile;

import com.fishbowl.app.backup.BackupArchiveEntry;
import com.fishbowl.app.backup.BackupDiscovery;
import com.fishbowl.app.backup.BackupInspection;
import com.fishbowl.app.backup.BackupPart;
import com.fishbowl.app.backup.BackupPreferences;
import com.fishbowl.app.backup.BackupRequest;
import com.fishbowl.app.backup.BackupScheduler;
import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.process.ProcessPortHelper;
import com.fishbowl.app.storage.StorageHealthChecker;
import com.fishbowl.app.ui.StorageScreen;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * FishBowl backup, portability, crash-safe restore, and persistent database guardian.
 * Protects preferences, Jellyfin config (.config/jellyfin), library paths/options (root/),
 * WAL-checkpointed databases (data/), plugins + plugin configs, and optional artwork metadata.
 */
public final class BackupRestoreManager {
    private static final String TAG = "BackupRestoreManager";
    public static final String BACKUP_DIR_NAME = "Backups";
    public static final String LEGACY_BACKUP_DIR_NAME = "FishBowl_Backups";
    public static final String META_FILENAME = "fishbowl_backup_meta.json";
    public static final String PREUPDATE_PREFIX = "FishBowl_PreUpdate";
    public static final int CURRENT_FORMAT_VERSION = 4;

    public static final String PREF_LAST_BACKUP_TIME = "last_backup_timestamp";
    public static final String PREF_LAST_BACKUP_PATH = "last_backup_path";
    public static final String PREF_LAST_BACKUP_SIZE = "last_backup_size";

    private static final String RESTORE_JOURNAL_NAME = ".fishbowl_restore_journal.json";
    private static final long MAX_BACKUP_FILE_BYTES = 64L * 1024L * 1024L;
    private static final long STOP_TIMEOUT_MS = 10_000L;

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Object DB_MAINTENANCE_LOCK = new Object();

    private static final Set<String> ALLOWED_CONFIG_EXTENSIONS = new HashSet<>(Arrays.asList(
            ".xml", ".json", ".yaml", ".yml", ".conf", ".ini"
    ));

    private static final Set<String> IGNORED_NAMES = new HashSet<>(Arrays.asList(
            "cache", "logs", "log", "temp", "tmp", "mediacover", "backups", "update"
    ));

    public interface BackupCallback {
        void onProgress(String message);
        void onSuccess(File backupFile, long fileSizeBytes, int itemsCount);
        void onError(String error);
    }

    public interface RestoreCallback {
        void onProgress(String message);
        void onSuccess(int restoredPrefsCount, int restoredConfigsCount);
        void onError(String error);
    }

    private BackupRestoreManager() {}

    private static void postOnMainThread(Runnable r) {
        if (r == null) return;
        try {
            if (Looper.getMainLooper() != null) {
                new Handler(Looper.getMainLooper()).post(r);
                return;
            }
        } catch (Throwable ignored) {}
        r.run();
    }

    public static final String PRIVATE_AUTO_BACKUP_DIR_NAME = "auto_backups";
    private static final String EXCLUDED_EXTERNAL_PREFS_API = "fishbowl_jellyfin_api.xml";

    /**
     * App-private directory (owner-only) for automatic backups containing database/config state.
     * Prevents unintended exposure of server credentials and tokens on shared external storage.
     */
    public static File getPrivateAutoBackupDirectory(Context context) {
        File base = (context != null && context.getFilesDir() != null)
                ? context.getFilesDir()
                : AppPaths.getFilesDir();
        File dir = new File(base, PRIVATE_AUTO_BACKUP_DIR_NAME);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        try {
            dir.setReadable(false, false);
            dir.setReadable(true, true);
            dir.setWritable(false, false);
            dir.setWritable(true, true);
            dir.setExecutable(false, false);
            dir.setExecutable(true, true);
        } catch (Throwable ignored) {}
        return dir;
    }

    static boolean shouldIncludePrefInExport(String fileName, boolean isPrivateDestination) {
        if (fileName == null || !fileName.endsWith(".xml")) return false;
        if (!isPrivateDestination && EXCLUDED_EXTERNAL_PREFS_API.equals(fileName)) {
            return false;
        }
        return true;
    }

    /**
     * Resolves a writable backup directory preferring the configured FishbowlMedia root.
     */
    public static File getBackupDirectory(Context context) {
        List<File> candidates = new ArrayList<>();
        if (context != null) {
            try {
                File customRoot = MediaStorageManager.getInstance(context).getMediaRoot();
                if (customRoot != null) {
                    candidates.add(new File(customRoot, BACKUP_DIR_NAME));
                }
            } catch (Throwable ignored) {}
        }
        candidates.add(new File(MediaStorageManager.DEFAULT_MEDIA_ROOT, BACKUP_DIR_NAME));
        candidates.add(new File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                LEGACY_BACKUP_DIR_NAME
        ));
        if (context != null && context.getExternalFilesDir(null) != null) {
            candidates.add(new File(context.getExternalFilesDir(null), BACKUP_DIR_NAME));
        }

        for (File dir : candidates) {
            if ((dir.exists() || dir.mkdirs()) && dir.isDirectory() && dir.canWrite()) {
                return dir;
            }
        }
        return candidates.get(candidates.size() - 1);
    }

    public static List<File> listExistingBackups(Context context) {
        Set<String> seenCanonical = new HashSet<>();
        List<File> list = new ArrayList<>();
        List<File> dirs = context != null
                ? BackupDiscovery.collectCandidateBackupDirs(context)
                : Collections.singletonList(new File(MediaStorageManager.DEFAULT_MEDIA_ROOT, BACKUP_DIR_NAME));

        for (File dir : dirs) {
            if (dir == null || !dir.exists() || !dir.isDirectory()) continue;
            File[] files = dir.listFiles((d, name) -> {
                if (name == null) return false;
                String lower = name.toLowerCase(Locale.ROOT);
                return lower.endsWith(".zip") && !lower.endsWith(".tmp.zip");
            });
            if (files != null) {
                for (File f : files) {
                    String key;
                    try {
                        key = f.getCanonicalPath();
                    } catch (Throwable t) {
                        key = f.getAbsolutePath();
                    }
                    if (seenCanonical.add(key)) {
                        list.add(f);
                    }
                }
            }
        }

        Collections.sort(list, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return list;
    }

    public static List<BackupArchiveEntry> listBackupEntries(Context context) {
        List<BackupArchiveEntry> entries = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        for (File f : listExistingBackups(context)) {
            String key;
            try {
                key = "file:" + f.getCanonicalPath();
            } catch (Throwable t) {
                key = "file:" + f.getAbsolutePath();
            }
            if (seenKeys.add(key)) {
                entries.add(new BackupArchiveEntry(f.getName(), f.length(), f.lastModified(), f, null));
            }
        }

        if (context != null) {
            Uri treeUri = BackupPreferences.getDestinationTreeUri(context);
            if (treeUri != null) {
                try {
                    DocumentFile tree = DocumentFile.fromTreeUri(context, treeUri);
                    if (tree != null && tree.exists() && tree.isDirectory()) {
                        for (DocumentFile doc : tree.listFiles()) {
                            String name = doc.getName();
                            if (name == null) continue;
                            String lower = name.toLowerCase(Locale.ROOT);
                            if (doc.isFile() && lower.endsWith(".zip") && !lower.endsWith(".tmp.zip")) {
                                String key = "saf:" + doc.getUri();
                                if (seenKeys.add(key)) {
                                    entries.add(new BackupArchiveEntry(name, doc.length(), doc.lastModified(), null, doc.getUri()));
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Unable to query SAF backup directory: " + t.getMessage());
                }
            }
        }

        Collections.sort(entries, (a, b) -> Long.compare(b.getLastModifiedMs(), a.getLastModifiedMs()));
        return entries;
    }

    public static void exportBackup(Context context, BackupCallback callback) {
        Set<BackupPart> parts = BackupPreferences.isIncludePluginsAndMetadata(context)
                ? BackupPart.all()
                : BackupPart.coreDefaults();
        BackupRequest req = new BackupRequest(
                parts,
                true,
                BackupPreferences.getDestinationTreeUri(context),
                null,
                BackupPreferences.getRetentionCount(context),
                "FishBowl_Backup"
        );
        exportBackup(context, req, callback);
    }

    public static void exportBackup(Context context, BackupRequest request, BackupCallback callback) {
        final BackupRequest req = request != null ? request : new BackupRequest();
        EXECUTOR.execute(() -> exportBackupInternal(context, req, callback));
    }

    /**
     * Synchronously creates a safety backup before updates or migrations when configured data exists.
     */
    public static boolean createPreOperationBackupBlocking(Context context, String reasonLabel) {
        if (context == null || !hasConfiguredLocalDatabase()) {
            return true;
        }
        final boolean[] ok = {false};
        CountDownLatch latch = new CountDownLatch(1);
        BackupRequest req = new BackupRequest(
                BackupPart.coreDefaults(),
                true,
                BackupPreferences.getDestinationTreeUri(context),
                getPrivateAutoBackupDirectory(context),
                3,
                PREUPDATE_PREFIX
        );
        EXECUTOR.execute(() -> {
            exportBackupInternal(context, req, new BackupCallback() {
                @Override
                public void onProgress(String message) {}

                @Override
                public void onSuccess(File backupFile, long fileSizeBytes, int itemsCount) {
                    Log.i(TAG, "Pre-operation backup created (" + reasonLabel + "): " + fileSizeBytes + " bytes");
                    ok[0] = true;
                    latch.countDown();
                }

                @Override
                public void onError(String error) {
                    Log.w(TAG, "Pre-operation backup skipped/failed (" + reasonLabel + "): " + error);
                    latch.countDown();
                }
            });
        });
        try {
            latch.await(45, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return ok[0];
    }

    public static void createPreOperationBackupAsync(Context context, String reasonLabel) {
        if (context == null || !hasConfiguredLocalDatabase()) return;
        BackupRequest req = new BackupRequest(
                BackupPart.coreDefaults(),
                true,
                BackupPreferences.getDestinationTreeUri(context),
                getPrivateAutoBackupDirectory(context),
                3,
                PREUPDATE_PREFIX
        );
        exportBackup(context.getApplicationContext(), req, new BackupCallback() {
            @Override
            public void onProgress(String message) {}

            @Override
            public void onSuccess(File backupFile, long fileSizeBytes, int itemsCount) {
                Log.i(TAG, "Async pre-operation backup ready (" + reasonLabel + ")");
            }

            @Override
            public void onError(String error) {
                Log.w(TAG, "Async pre-operation backup failed (" + reasonLabel + "): " + error);
            }
        });
    }

    private static void exportBackupInternal(Context context, BackupRequest req, BackupCallback callback) {
        postProgress(callback, "Checking available storage...");
        long usableCache = context.getCacheDir().getUsableSpace();
        File localDestDir = req.getDestinationDirOverride() != null
                ? req.getDestinationDirOverride()
                : getBackupDirectory(context);
        long usableDest = localDestDir != null ? localDestDir.getUsableSpace() : usableCache;
        boolean isPrivateDest = false;
        if (req.getDestinationTreeUri() == null && localDestDir != null && context != null) {
            try {
                File privateRoot = getPrivateAutoBackupDirectory(context).getCanonicalFile();
                isPrivateDest = localDestDir.getCanonicalFile().equals(privateRoot);
            } catch (Throwable ignored) {}
        }

        if (usableCache < 50 * 1024 * 1024L || (req.getDestinationTreeUri() == null && usableDest < 50 * 1024 * 1024L)) {
            long minMb = Math.min(usableCache, usableDest) / (1024 * 1024);
            if (callback != null) {
                postOnMainThread(() -> callback.onError("Insufficient storage: only " + minMb + " MB available. At least 50 MB required."));
            }
            return;
        }

        postProgress(callback, "Preparing FishBowl backup staging...");
        File stagingDir = new File(context.getCacheDir(), "fishbowl_backup_staging_" + System.currentTimeMillis());
        if (!stagingDir.exists() && !stagingDir.mkdirs()) {
            if (callback != null) postOnMainThread(() -> callback.onError("Unable to create cache staging directory."));
            return;
        }
        File tempZipFile = null;
        File localPartFile = null;
        DocumentFile createdSafDoc = null;
        boolean stoppedServerForBackup = false;

        final boolean isPrivateDestFinal = isPrivateDest;
        try {
            synchronized (DB_MAINTENANCE_LOCK) {
                boolean wasRunning = isJellyfinProcessRunning();
                if (req.getStopServerForConsistency() && wasRunning) {
                    postProgress(callback, "Stopping Jellyfin for consistent database snapshot...");
                    if (!stopJellyfinCleanly(STOP_TIMEOUT_MS)) {
                        throw new IllegalStateException("Jellyfin did not stop cleanly within 10s; aborting backup to prevent database inconsistency.");
                    }
                    stoppedServerForBackup = true;
                }

                int totalCount = 0;
                JSONArray itemsArray = new JSONArray();
                Set<BackupPart> selectedParts = req.getParts().isEmpty() ? BackupPart.coreDefaults() : req.getParts();

                if (selectedParts.contains(BackupPart.PREFERENCES)) {
                    postProgress(callback, "Backing up FishBowl preferences...");
                    File prefsDir = new File(context.getApplicationInfo().dataDir, "shared_prefs");
                    File stagingPrefs = new File(stagingDir, BackupPart.PREFERENCES.getZipFolder());
                    if (prefsDir.exists() && prefsDir.isDirectory()) {
                        File[] prefFiles = prefsDir.listFiles((d, name) -> shouldIncludePrefInExport(name, isPrivateDestFinal));
                        if (prefFiles != null) {
                            for (File pf : prefFiles) {
                                if (!stagingPrefs.exists()) stagingPrefs.mkdirs();
                                File destFile = new File(stagingPrefs, pf.getName());
                                copyFile(pf, destFile);
                                totalCount++;
                                appendManifestItem(itemsArray, BackupPart.PREFERENCES.getZipFolder() + "/" + pf.getName(), destFile, "prefs");
                            }
                        }
                    }
                }

                File homeDir = AppPaths.getHomeDir();
                if (selectedParts.contains(BackupPart.CONFIG)) {
                    postProgress(callback, "Backing up Jellyfin server configs...");
                    File configDir = new File(homeDir, ".config");
                    File stagingConfig = new File(stagingDir, BackupPart.CONFIG.getZipFolder());
                    if (configDir.exists() && configDir.isDirectory()) {
                        totalCount += stageFilteredDir(
                                configDir,
                                stagingConfig,
                                BackupPart.CONFIG.getZipFolder(),
                                itemsArray,
                                "config",
                                ALLOWED_CONFIG_EXTENSIONS
                        );
                    }
                }

                File jfShareDir = AppPaths.getJellyfinDataDir();
                if (selectedParts.contains(BackupPart.LIBRARIES)) {
                    postProgress(callback, "Backing up library folder definitions...");
                    File rootDir = new File(jfShareDir, "root");
                    File stagingRoot = new File(stagingDir, BackupPart.LIBRARIES.getZipFolder());
                    if (rootDir.exists() && rootDir.isDirectory()) {
                        totalCount += stageFilteredDir(
                                rootDir,
                                stagingRoot,
                                BackupPart.LIBRARIES.getZipFolder(),
                                itemsArray,
                                "libraries",
                                null
                        );
                    }
                }

                if (selectedParts.contains(BackupPart.DATABASE)) {
                    postProgress(callback, "Checkpointing & backing up Jellyfin database...");
                    File jfDataDir = new File(jfShareDir, "data");
                    File stagingJfData = new File(stagingDir, BackupPart.DATABASE.getZipFolder());
                    if (jfDataDir.exists() && jfDataDir.isDirectory()) {
                        checkpointAndVerifyNestedDbs(jfDataDir);
                        totalCount += stageDatabaseDir(jfDataDir, stagingJfData, BackupPart.DATABASE.getZipFolder(), itemsArray);
                    }
                }

                if (selectedParts.contains(BackupPart.PLUGINS)) {
                    postProgress(callback, "Backing up installed plugins & plugin configs...");
                    File pluginsDir = new File(jfShareDir, "plugins");
                    File stagingPlugins = new File(stagingDir, BackupPart.PLUGINS.getZipFolder());
                    if (pluginsDir.exists() && pluginsDir.isDirectory()) {
                        totalCount += stageFilteredDir(
                                pluginsDir,
                                stagingPlugins,
                                BackupPart.PLUGINS.getZipFolder(),
                                itemsArray,
                                "plugins",
                                null
                        );
                    }
                }

                if (selectedParts.contains(BackupPart.PLUGINS_AND_METADATA)) {
                    postProgress(callback, "Backing up cached Jellyfin metadata artwork...");
                    File metaDir = new File(jfShareDir, "metadata");
                    File stagingMeta = new File(stagingDir, BackupPart.PLUGINS_AND_METADATA.getZipFolder() + "/metadata");
                    if (metaDir.exists() && metaDir.isDirectory()) {
                        totalCount += stageFilteredDir(
                                metaDir,
                                stagingMeta,
                                BackupPart.PLUGINS_AND_METADATA.getZipFolder() + "/metadata",
                                itemsArray,
                                "metadata",
                                null
                        );
                    }
                }

                String appVersion = BuildConfig.VERSION_NAME;
                long appVersionCode = BuildConfig.VERSION_CODE;
                if (context != null) {
                    try {
                        android.content.pm.PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                        if (pi.versionName != null && !pi.versionName.isEmpty()) {
                            appVersion = pi.versionName;
                        }
                        appVersionCode = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi);
                    } catch (Throwable ignored) {}
                }

                JSONArray partsArr = new JSONArray();
                for (BackupPart part : selectedParts) {
                    partsArr.put(part.name());
                }

                JSONObject meta = new JSONObject();
                meta.put("formatVersion", CURRENT_FORMAT_VERSION);
                meta.put("app", "FishBowl");
                meta.put("packageName", context != null ? context.getPackageName() : BuildConfig.APPLICATION_ID);
                meta.put("version", appVersion);
                meta.put("versionCode", appVersionCode);
                meta.put("timestamp", System.currentTimeMillis());
                meta.put("date", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
                meta.put("includedParts", partsArr);
                meta.put("itemsCount", totalCount);
                meta.put("items", itemsArray);

                File metaFile = new File(stagingDir, META_FILENAME);
                try (FileOutputStream fos = new FileOutputStream(metaFile)) {
                    fos.write(meta.toString(2).getBytes(StandardCharsets.UTF_8));
                    fos.getFD().sync();
                }

                postProgress(callback, "Compressing & verifying backup archive...");
                String prefix = req.getLabelPrefix().isEmpty() ? "FishBowl_Backup" : req.getLabelPrefix();
                String archiveName = buildTimestampedBackupName(prefix);
                tempZipFile = new File(context.getCacheDir(), prefix + "_staging_" + System.currentTimeMillis() + ".tmp.zip");
                zipDirectory(stagingDir, tempZipFile);
                verifyGeneratedBackupZip(tempZipFile);

                long archiveSize = tempZipFile.length();
                File reportedFile;
                String reportedPath;

                Uri safDestUri = req.getDestinationTreeUri();
                if (safDestUri != null) {
                    postProgress(callback, "Writing backup to selected SAF destination...");
                    DocumentFile tree = DocumentFile.fromTreeUri(context, safDestUri);
                    if (tree == null || !tree.exists() || !tree.canWrite()) {
                        throw new IOException("Selected backup SAF folder is unavailable or write permission was revoked.");
                    }
                    createdSafDoc = tree.createFile("application/zip", archiveName);
                    if (createdSafDoc == null) {
                        throw new IOException("Unable to create backup file inside selected SAF folder.");
                    }
                    try (InputStream zipIn = new BufferedInputStream(new FileInputStream(tempZipFile), 32768);
                         OutputStream docOut = context.getContentResolver().openOutputStream(createdSafDoc.getUri(), "w")) {
                        if (docOut == null) {
                            throw new IOException("ContentResolver refused output stream for SAF backup destination.");
                        }
                        byte[] buf = new byte[32768];
                        int r;
                        while ((r = zipIn.read(buf)) > 0) {
                            docOut.write(buf, 0, r);
                        }
                        docOut.flush();
                        if (docOut instanceof FileOutputStream) {
                            ((FileOutputStream) docOut).getFD().sync();
                        }
                    }
                    // Verify SAF readback CRC before declaring success
                    try (InputStream verifyIn = context.getContentResolver().openInputStream(createdSafDoc.getUri())) {
                        if (verifyIn == null) {
                            throw new IOException("SAF destination failed read-back verification.");
                        }
                        BackupInspection check = BackupDiscovery.inspectZipStream(
                                verifyIn,
                                createdSafDoc.getName() != null ? createdSafDoc.getName() : archiveName,
                                createdSafDoc.length(),
                                System.currentTimeMillis(),
                                null,
                                createdSafDoc.getUri(),
                                true
                        );
                        if (!check.isValid()) {
                            throw new IOException("SAF backup failed read-back check: " + check.getValidationMessage());
                        }
                    }
                    pruneOldSafBackups(tree, prefix, Math.max(1, req.getRetentionCount()));
                    createdSafDoc = null; // Committed safely
                    reportedFile = null;
                    reportedPath = safDestUri.toString();
                } else {
                    if (localDestDir == null) {
                        throw new IOException("Backup directory unavailable.");
                    }
                    if (!localDestDir.exists() && !localDestDir.mkdirs()) {
                        throw new IOException("Unable to create backup directory: " + localDestDir.getAbsolutePath());
                    }
                    File finalZipFile = new File(localDestDir, archiveName);
                    localPartFile = new File(localDestDir, archiveName + ".part");
                    copyFile(tempZipFile, localPartFile);
                    if (!localPartFile.renameTo(finalZipFile)) {
                        moveFileAtomicallyOrCopy(localPartFile, finalZipFile);
                    }
                    localPartFile = null;
                    if (!finalZipFile.exists()) {
                        throw new IOException("Failed to promote verified backup archive to target location.");
                    }
                    pruneOldBackupsMatching(localDestDir, prefix, Math.max(1, req.getRetentionCount()));
                    flushDisk(localDestDir);
                    reportedFile = finalZipFile;
                    reportedPath = finalZipFile.getAbsolutePath();
                }

                if ("FishBowl_Backup".equals(prefix)) {
                    SharedPreferences sp = context.getSharedPreferences(BackupPreferences.PREFS_NAME, Context.MODE_PRIVATE);
                    sp.edit()
                            .putLong(PREF_LAST_BACKUP_TIME, System.currentTimeMillis())
                            .putString(PREF_LAST_BACKUP_PATH, reportedPath)
                            .putLong(PREF_LAST_BACKUP_SIZE, archiveSize)
                            .apply();
                }

                final int finalCount = totalCount;
                final File finalResultFile = reportedFile;
                final long finalResultSize = archiveSize;
                if (callback != null) {
                    postOnMainThread(() -> callback.onSuccess(finalResultFile, finalResultSize, finalCount));
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Export backup failed", t);
            if (createdSafDoc != null) {
                try { createdSafDoc.delete(); } catch (Throwable ignored) {}
            }
            if (localPartFile != null && localPartFile.exists()) {
                try { localPartFile.delete(); } catch (Throwable ignored) {}
            }
            if (callback != null) {
                postOnMainThread(() -> callback.onError("Backup failed: " + t.getMessage()));
            }
        } finally {
            if (stoppedServerForBackup) {
                try {
                    JellyfinController jc = JellyfinController.getInstance();
                    if (jc != null && !jc.isProcessActive()) {
                        jc.start(context.getApplicationContext());
                    }
                } catch (Throwable ignored) {}
            }
            if (tempZipFile != null && tempZipFile.exists()) {
                try { tempZipFile.delete(); } catch (Throwable ignored) {}
            }
            deleteRecursively(stagingDir);
            cleanStaleStagingDirs(context);
        }
    }

    public static String buildTimestampedBackupName() {
        return buildTimestampedBackupName("FishBowl_Backup");
    }

    public static String buildTimestampedBackupName(String prefix) {
        String safePrefix = (prefix == null || prefix.trim().isEmpty()) ? "FishBowl_Backup" : prefix.trim();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        return safePrefix + "_" + ts + ".zip";
    }

    private static void appendManifestItem(JSONArray itemsArray, String relPath, File file, String component) throws Exception {
        if (itemsArray == null) return;
        JSONObject itemObj = new JSONObject();
        itemObj.put("path", relPath);
        itemObj.put("size", file.length());
        itemObj.put("sha256", computeSHA256(file));
        itemObj.put("component", component);
        itemsArray.put(itemObj);
    }

    private static void moveFileAtomicallyOrCopy(File src, File dst) throws Exception {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                java.nio.file.Files.move(
                        src.toPath(),
                        dst.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                );
                return;
            } catch (Throwable ignored) {}
            try {
                java.nio.file.Files.move(
                        src.toPath(),
                        dst.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                );
                return;
            } catch (Throwable ignored) {}
        }
        if (dst.exists()) dst.delete();
        if (!src.renameTo(dst)) {
            copyFile(src, dst);
            src.delete();
        }
    }

    private static void pruneOldSafBackups(DocumentFile tree, String prefix, int keepLatest) {
        if (tree == null || !tree.exists()) return;
        String matchPrefix = prefix.toLowerCase(Locale.ROOT) + "_";
        try {
            List<DocumentFile> matching = new ArrayList<>();
            for (DocumentFile doc : tree.listFiles()) {
                String name = doc.getName();
                if (doc.isFile() && name != null) {
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (lower.startsWith(matchPrefix) && lower.endsWith(".zip") && !lower.endsWith(".tmp.zip")) {
                        matching.add(doc);
                    }
                }
            }
            if (matching.size() <= keepLatest) return;
            Collections.sort(matching, (a, b) -> {
                String na = a.getName() != null ? a.getName() : "";
                String nb = b.getName() != null ? b.getName() : "";
                int cmpName = nb.compareToIgnoreCase(na);
                return cmpName != 0 ? cmpName : Long.compare(b.lastModified(), a.lastModified());
            });
            for (int i = keepLatest; i < matching.size(); i++) {
                matching.get(i).delete();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error pruning SAF backups: " + t.getMessage());
        }
    }

    public static void verifyGeneratedBackupZip(File zipFile) throws Exception {
        if (zipFile == null || !zipFile.exists() || zipFile.length() < 100) {
            throw new IOException("Backup zip file is missing or empty.");
        }
        String metaContent = null;
        Set<String> zipEntries = new HashSet<>();
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile), 32768))) {
            ZipEntry entry;
            byte[] buf = new byte[16384];
            while ((entry = zis.getNextEntry()) != null) {
                zipEntries.add(entry.getName());
                if (META_FILENAME.equals(entry.getName())) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    int read;
                    while ((read = zis.read(buf)) > 0) {
                        baos.write(buf, 0, read);
                    }
                    metaContent = new String(baos.toByteArray(), StandardCharsets.UTF_8);
                } else {
                    while (zis.read(buf) > 0) {}
                }
                zis.closeEntry();
            }
        }
        if (metaContent == null) {
            throw new IOException("Backup archive is missing metadata manifest: " + META_FILENAME);
        }
        JSONObject obj = new JSONObject(metaContent);
        if (!"FishBowl".equalsIgnoreCase(obj.optString("app", ""))) {
            throw new IOException("Backup archive manifest does not identify FishBowl.");
        }
        int fmt = obj.optInt("formatVersion", 1);
        if (fmt < 1 || fmt > CURRENT_FORMAT_VERSION) {
            throw new IOException("Unsupported generated backup manifest version: " + fmt);
        }
        JSONArray items = obj.optJSONArray("items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                String path = item != null ? item.optString("path", "") : "";
                if (!path.isEmpty() && !zipEntries.contains(path)) {
                    throw new IOException("Generated archive missing manifest entry: " + path);
                }
            }
        }
    }

    public static void pruneOldBackups(File backupDir, int keepLatest) {
        pruneOldBackupsMatching(backupDir, "FishBowl_Backup", keepLatest);
    }

    public static void pruneOldBackupsMatching(File backupDir, String prefix, int keepLatest) {
        if (backupDir == null || !backupDir.exists()) return;
        String matchPrefix = prefix.toLowerCase(Locale.ROOT) + "_";
        try {
            File[] files = backupDir.listFiles((dir, name) -> {
                if (name == null) return false;
                String lower = name.toLowerCase(Locale.ROOT);
                return lower.startsWith(matchPrefix) && lower.endsWith(".zip") && !lower.endsWith(".tmp.zip");
            });
            if (files == null || files.length <= keepLatest) return;

            Arrays.sort(files, (a, b) -> {
                int timeCmp = Long.compare(b.lastModified(), a.lastModified());
                return timeCmp != 0 ? timeCmp : b.getName().compareToIgnoreCase(a.getName());
            });
            for (int i = keepLatest; i < files.length; i++) {
                File oldFile = files[i];
                boolean deleted = false;
                try {
                    deleted = oldFile.delete();
                } catch (Throwable ignored) {}
                if (!deleted && oldFile.exists()) {
                    try {
                        android.system.Os.remove(oldFile.getAbsolutePath());
                        deleted = true;
                    } catch (Throwable ignored) {}
                }
                if (deleted) {
                    Log.i(TAG, "Pruned older backup: " + oldFile.getName());
                } else {
                    Log.w(TAG, "Could not delete old backup: " + oldFile.getName());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error pruning old backups: " + t.getMessage());
        }
    }

    public static void cleanStaleStagingDirs(Context context) {
        if (context == null) return;
        File cacheDir = context.getCacheDir();
        if (cacheDir != null && cacheDir.exists()) {
            try {
                File[] stale = cacheDir.listFiles((d, name) ->
                        name != null && (
                                name.startsWith("fishbowl_backup_staging_") ||
                                name.startsWith("fishbowl_restore_staging_") ||
                                name.endsWith(".tmp.zip")
                        )
                );
                if (stale != null) {
                    for (File item : stale) {
                        deleteRecursively(item);
                    }
                }
            } catch (Throwable ignored) {}
        }
        try {
            File destDir = getBackupDirectory(context);
            if (destDir != null && destDir.exists()) {
                File[] staleTmps = destDir.listFiles((d, name) ->
                        name != null && (name.endsWith(".tmp.zip") || name.endsWith(".zip.part"))
                );
                if (staleTmps != null) {
                    for (File f : staleTmps) {
                        try { f.delete(); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Checks if an interrupted restore left an active pre-restore snapshot journal and rolls it back cleanly.
     */
    public static boolean recoverInterruptedRestoreIfNeeded(Context context) {
        if (context == null) return false;
        File filesDir = context.getFilesDir();
        if (filesDir == null) return false;
        File journalFile = new File(filesDir, RESTORE_JOURNAL_NAME);
        if (!journalFile.exists()) {
            // Also clean any leftover snapshot directories when no journal exists
            File[] orphanedSnaps = filesDir.listFiles((d, name) -> name != null && name.startsWith("backup_prerestore_snapshot_"));
            if (orphanedSnaps != null) {
                for (File snap : orphanedSnaps) deleteRecursively(snap);
            }
            return false;
        }
        synchronized (DB_MAINTENANCE_LOCK) {
            try {
                JSONObject obj = new JSONObject(readFileToString(journalFile));
                String snapPath = obj.optString("snapshotDir", "");
                File snapshotDir = snapPath.isEmpty() ? null : new File(snapPath);
                if (snapshotDir != null && snapshotDir.exists() && snapshotDir.isDirectory()) {
                    Log.w(TAG, "Detected interrupted restore journal; rolling back pre-restore snapshot...");
                    applyPreRestoreSnapshot(context, snapshotDir);
                }
                deleteRecursively(snapshotDir);
                journalFile.delete();
                return true;
            } catch (Throwable t) {
                Log.e(TAG, "Failed recovering interrupted restore journal: " + t.getMessage(), t);
                return false;
            }
        }
    }

    private static void writeRestoreJournal(Context context, File snapshotDir) throws Exception {
        File filesDir = context.getFilesDir();
        if (filesDir == null) return;
        JSONObject obj = new JSONObject();
        obj.put("snapshotDir", snapshotDir.getAbsolutePath());
        obj.put("timestamp", System.currentTimeMillis());
        File journalFile = new File(filesDir, RESTORE_JOURNAL_NAME);
        try (FileOutputStream fos = new FileOutputStream(journalFile)) {
            fos.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        }
    }

    private static void clearRestoreJournal(Context context) {
        if (context == null || context.getFilesDir() == null) return;
        File journalFile = new File(context.getFilesDir(), RESTORE_JOURNAL_NAME);
        if (journalFile.exists()) journalFile.delete();
    }

    private static int stageFilteredDir(
            File source,
            File dest,
            String relativeParent,
            JSONArray itemsArray,
            String component,
            Set<String> allowedExtensionsOrNull
    ) throws Exception {
        int count = 0;
        File[] files = source.listFiles();
        if (files == null) return 0;

        for (File f : files) {
            if (StorageScreen.isSymbolicLink(f)) continue;
            String nameLower = f.getName().toLowerCase(Locale.ROOT);
            if (IGNORED_NAMES.contains(nameLower) || nameLower.contains(".corrupt.")) continue;

            if (f.isDirectory()) {
                count += stageFilteredDir(
                        f,
                        new File(dest, f.getName()),
                        relativeParent + "/" + f.getName(),
                        itemsArray,
                        component,
                        allowedExtensionsOrNull
                );
            } else if (f.isFile() && f.length() < MAX_BACKUP_FILE_BYTES) {
                if (allowedExtensionsOrNull != null) {
                    boolean allowed = false;
                    for (String ext : allowedExtensionsOrNull) {
                        if (nameLower.endsWith(ext)) {
                            allowed = true;
                            break;
                        }
                    }
                    if (!allowed) continue;
                }
                if (!dest.exists() && !dest.mkdirs()) {
                    throw new IOException("Failed creating staging directory: " + dest.getAbsolutePath());
                }
                File destFile = new File(dest, f.getName());
                copyFile(f, destFile);
                count++;
                appendManifestItem(itemsArray, relativeParent + "/" + f.getName(), destFile, component);
            }
        }
        return count;
    }

    private static void checkpointAndVerifyNestedDbs(File dir) throws Exception {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (StorageScreen.isSymbolicLink(f)) continue;
            String lower = f.getName().toLowerCase(Locale.ROOT);
            if (IGNORED_NAMES.contains(lower) || lower.contains(".corrupt.")) continue;
            if (f.isDirectory()) {
                checkpointAndVerifyNestedDbs(f);
            } else if (f.isFile() && lower.endsWith(".db")) {
                checkpointDatabaseWal(f);
                verifySqliteIntegrity(f);
            }
        }
    }

    private static int stageDatabaseDir(File source, File dest, String relativeParent, JSONArray itemsArray) throws Exception {
        int count = 0;
        File[] files = source.listFiles();
        if (files == null) return 0;

        for (File f : files) {
            if (StorageScreen.isSymbolicLink(f)) continue;
            String nameLower = f.getName().toLowerCase(Locale.ROOT);
            if (IGNORED_NAMES.contains(nameLower) || nameLower.contains(".corrupt.")) continue;
            if ((nameLower.endsWith("-wal") || nameLower.endsWith("-shm")) && f.length() == 0L) {
                continue;
            }
            if (f.isDirectory()) {
                count += stageDatabaseDir(f, new File(dest, f.getName()), relativeParent + "/" + f.getName(), itemsArray);
            } else if (f.isFile() && f.length() < MAX_BACKUP_FILE_BYTES) {
                if (!dest.exists() && !dest.mkdirs()) {
                    throw new IOException("Failed creating database staging directory: " + dest.getAbsolutePath());
                }
                File destFile = new File(dest, f.getName());
                copyFile(f, destFile);
                count++;
                appendManifestItem(itemsArray, relativeParent + "/" + f.getName(), destFile, "database");
            }
        }
        return count;
    }

    public static void restoreBackup(Context context, File backupFile, RestoreCallback callback) {
        restoreBackup(context, backupFile, null, callback);
    }

    public static void restoreBackup(Context context, File backupFile, Set<BackupPart> selectedParts, RestoreCallback callback) {
        try {
            FileInputStream fis = new FileInputStream(backupFile);
            restoreFromInputStream(context, fis, selectedParts, false, callback);
        } catch (Throwable t) {
            if (callback != null) postOnMainThread(() -> callback.onError("Cannot open backup file: " + t.getMessage()));
        }
    }

    public static void restoreBackup(Context context, Uri backupUri, RestoreCallback callback) {
        restoreBackup(context, backupUri, null, callback);
    }

    public static void restoreBackup(Context context, Uri backupUri, Set<BackupPart> selectedParts, RestoreCallback callback) {
        try {
            InputStream is = context.getContentResolver().openInputStream(backupUri);
            if (is == null) {
                if (callback != null) postOnMainThread(() -> callback.onError("Failed to read selected backup stream."));
                return;
            }
            restoreFromInputStream(context, is, selectedParts, false, callback);
        } catch (Throwable t) {
            if (callback != null) postOnMainThread(() -> callback.onError("Failed to open backup URI: " + t.getMessage()));
        }
    }

    public static void restoreInspection(
            Context context,
            BackupInspection inspection,
            Set<BackupPart> selectedParts,
            boolean autoRestartServer,
            RestoreCallback callback
    ) {
        if (inspection == null) {
            if (callback != null) postOnMainThread(() -> callback.onError("No backup selected."));
            return;
        }
        if (inspection.getFile() != null) {
            try {
                FileInputStream fis = new FileInputStream(inspection.getFile());
                restoreFromInputStream(context, fis, selectedParts, autoRestartServer, callback);
            } catch (Throwable t) {
                if (callback != null) postOnMainThread(() -> callback.onError("Cannot open backup file: " + t.getMessage()));
            }
        } else if (inspection.getContentUri() != null) {
            try {
                InputStream is = context.getContentResolver().openInputStream(inspection.getContentUri());
                if (is == null) {
                    if (callback != null) postOnMainThread(() -> callback.onError("Failed to read selected SAF backup."));
                    return;
                }
                restoreFromInputStream(context, is, selectedParts, autoRestartServer, callback);
            } catch (Throwable t) {
                if (callback != null) postOnMainThread(() -> callback.onError("Failed to open SAF URI: " + t.getMessage()));
            }
        } else {
            if (callback != null) postOnMainThread(() -> callback.onError("Backup location is unavailable."));
        }
    }

    private static void restoreFromInputStream(
            Context context,
            InputStream is,
            Set<BackupPart> selectedPartsFilter,
            boolean restartServerAfter,
            RestoreCallback callback
    ) {
        EXECUTOR.execute(() -> {
            postProgress(callback, "Checking usable storage...");
            long usableCache = context.getCacheDir().getUsableSpace();
            if (usableCache < 50 * 1024 * 1024L) {
                postOnMainThread(() -> {
                    if (callback != null) {
                        callback.onError("Insufficient storage for restore: only " + (usableCache / (1024 * 1024)) + " MB available in cache. At least 50 MB required.");
                    }
                });
                try { is.close(); } catch (Throwable ignored) {}
                return;
            }

            postProgress(callback, "Unpacking backup archive...");
            File stagingDir = new File(context.getCacheDir(), "fishbowl_restore_staging_" + System.currentTimeMillis());
            if (!stagingDir.exists()) stagingDir.mkdirs();

            File snapshotDir = new File(context.getFilesDir(), "backup_prerestore_snapshot_" + System.currentTimeMillis());
            boolean snapshotCreated = false;
            boolean wasServerRunning = false;
            Set<BackupPart> activeParts = (selectedPartsFilter == null || selectedPartsFilter.isEmpty())
                    ? BackupPart.all()
                    : selectedPartsFilter;

            try {
                unzip(is, stagingDir);

                postProgress(callback, "Checking compatibility & cryptographic manifest...");
                checkBackupCompatibility(stagingDir);
                validateManifestIntegrity(stagingDir);

                synchronized (DB_MAINTENANCE_LOCK) {
                    wasServerRunning = isJellyfinProcessRunning();
                    if (wasServerRunning) {
                        postProgress(callback, "Stopping Jellyfin server...");
                        if (!stopJellyfinCleanly(STOP_TIMEOUT_MS)) {
                            throw new IllegalStateException("Jellyfin did not stop cleanly within 10s; aborting restore to preserve database safety.");
                        }
                    }

                    postProgress(callback, "Creating pre-restore safety snapshot...");
                    createPreRestoreSnapshot(context, snapshotDir, activeParts);
                    writeRestoreJournal(context, snapshotDir);
                    snapshotCreated = true;

                    int prefsCount = 0;
                    int configCount = 0;

                    File stagingPrefs = new File(stagingDir, BackupPart.PREFERENCES.getZipFolder());
                    if (activeParts.contains(BackupPart.PREFERENCES) && stagingPrefs.exists() && stagingPrefs.isDirectory()) {
                        postProgress(callback, "Restoring preferences...");
                        File destPrefs = new File(context.getApplicationInfo().dataDir, "shared_prefs");
                        if (!destPrefs.exists()) destPrefs.mkdirs();
                        prefsCount += copyDirectory(stagingPrefs, destPrefs);
                    }

                    File homeDir = AppPaths.getHomeDir();
                    File jfShare = AppPaths.getJellyfinDataDir();
                    File targetConfig = new File(homeDir, ".config");
                    if (activeParts.contains(BackupPart.CONFIG)) {
                        File stagingConfig = new File(stagingDir, BackupPart.CONFIG.getZipFolder());
                        if (stagingConfig.exists() && stagingConfig.isDirectory()) {
                            postProgress(callback, "Restoring Jellyfin configurations...");
                            rewriteLegacyPackagePaths(stagingConfig, context.getPackageName());
                            if (!targetConfig.exists()) targetConfig.mkdirs();
                            configCount += copyDirectory(stagingConfig, targetConfig);
                        }
                    }

                    File targetLibraries = new File(jfShare, "root");
                    if (activeParts.contains(BackupPart.LIBRARIES)) {
                        File stagingLibraries = new File(stagingDir, BackupPart.LIBRARIES.getZipFolder());
                        if (stagingLibraries.exists() && stagingLibraries.isDirectory()) {
                            postProgress(callback, "Restoring library paths & options...");
                            rewriteLegacyPackagePaths(stagingLibraries, context.getPackageName());
                            if (!targetLibraries.exists()) targetLibraries.mkdirs();
                            configCount += copyDirectory(stagingLibraries, targetLibraries);
                        }
                    }

                    File targetJfData = new File(jfShare, "data");
                    if (activeParts.contains(BackupPart.DATABASE)) {
                        File stagingJfData = new File(stagingDir, BackupPart.DATABASE.getZipFolder());
                        if (stagingJfData.exists() && stagingJfData.isDirectory()) {
                            postProgress(callback, "Restoring Jellyfin user database & history...");
                            if (!targetJfData.exists()) targetJfData.mkdirs();
                            if (!hasWalOrShmFiles(stagingJfData)) {
                                dropStaleWal(targetJfData);
                            }
                            configCount += copyDirectory(stagingJfData, targetJfData);

                            postProgress(callback, "Verifying restored SQLite database integrity...");
                            verifyNestedDbs(targetJfData);
                        }
                    }

                    File targetPlugins = new File(jfShare, "plugins");
                    if (activeParts.contains(BackupPart.PLUGINS)) {
                        File stagingPlugins = new File(stagingDir, BackupPart.PLUGINS.getZipFolder());
                        if (stagingPlugins.exists() && stagingPlugins.isDirectory()) {
                            postProgress(callback, "Restoring installed plugins & plugin configs...");
                            rewriteLegacyPackagePaths(stagingPlugins, context.getPackageName());
                            if (!targetPlugins.exists()) targetPlugins.mkdirs();
                            configCount += copyDirectory(stagingPlugins, targetPlugins);
                        }
                        // Backward compatibility with v3 archives storing plugins under jellyfin_plugins_meta/plugins
                        File legacyPlugins = new File(stagingDir, BackupPart.PLUGINS_AND_METADATA.getZipFolder() + "/plugins");
                        if (legacyPlugins.exists() && legacyPlugins.isDirectory()) {
                            rewriteLegacyPackagePaths(legacyPlugins, context.getPackageName());
                            if (!targetPlugins.exists()) targetPlugins.mkdirs();
                            configCount += copyDirectory(legacyPlugins, targetPlugins);
                        }
                    }

                    if (activeParts.contains(BackupPart.PLUGINS_AND_METADATA)) {
                        File stagingMetaOnly = new File(stagingDir, BackupPart.PLUGINS_AND_METADATA.getZipFolder() + "/metadata");
                        if (stagingMetaOnly.exists() && stagingMetaOnly.isDirectory()) {
                            postProgress(callback, "Restoring cached artwork & metadata...");
                            File targetMeta = new File(jfShare, "metadata");
                            if (!targetMeta.exists()) targetMeta.mkdirs();
                            configCount += copyDirectory(stagingMetaOnly, targetMeta);
                        }
                    }

                    flushDisk(targetConfig, targetLibraries, targetJfData, targetPlugins);

                    // Reload preferences cleanly & re-arm scheduled jobs if enabled
                    BackupScheduler.rearmIfNeeded(context);
                    clearRestoreJournal(context);
                    deleteRecursively(snapshotDir);

                    final int finalPrefs = prefsCount;
                    final int finalConfigs = configCount;
                    postOnMainThread(() -> {
                        if (callback != null) callback.onSuccess(finalPrefs, finalConfigs);
                    });

                    if (restartServerAfter || wasServerRunning) {
                        try {
                            JellyfinController jc = JellyfinController.getInstance();
                            if (jc != null && !jc.isProcessActive()) {
                                jc.start(context.getApplicationContext());
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "Restore backup failed. Reverting to pre-restore snapshot...", t);
                if (snapshotCreated) {
                    try {
                        applyPreRestoreSnapshot(context, snapshotDir);
                        clearRestoreJournal(context);
                        Log.i(TAG, "Successfully rolled back to pre-restore snapshot.");
                    } catch (Throwable rollbackErr) {
                        Log.e(TAG, "Rollback error: " + rollbackErr.getMessage(), rollbackErr);
                    }
                }
                postOnMainThread(() -> {
                    if (callback != null) {
                        callback.onError("Restore failed (original data preserved): " + t.getMessage());
                    }
                });
            } finally {
                deleteRecursively(snapshotDir);
                deleteRecursively(stagingDir);
                cleanStaleStagingDirs(context);
                try { is.close(); } catch (Throwable ignored) {}
            }
        });
    }

    private static void createPreRestoreSnapshot(Context context, File snapshotDir, Set<BackupPart> activeParts) throws Exception {
        if (!snapshotDir.exists() && !snapshotDir.mkdirs()) {
            throw new IOException("Unable to create pre-restore snapshot dir.");
        }
        File livePrefs = new File(context.getApplicationInfo().dataDir, "shared_prefs");
        if (activeParts.contains(BackupPart.PREFERENCES)) {
            snapshotDirOrAbsentMarker(livePrefs, new File(snapshotDir, BackupPart.PREFERENCES.getZipFolder()));
        }
        File liveConfig = new File(AppPaths.getHomeDir(), ".config");
        if (activeParts.contains(BackupPart.CONFIG)) {
            snapshotDirOrAbsentMarker(liveConfig, new File(snapshotDir, BackupPart.CONFIG.getZipFolder()));
        }
        File jfShare = AppPaths.getJellyfinDataDir();
        File liveRoot = new File(jfShare, "root");
        if (activeParts.contains(BackupPart.LIBRARIES)) {
            snapshotDirOrAbsentMarker(liveRoot, new File(snapshotDir, BackupPart.LIBRARIES.getZipFolder()));
        }
        File liveJfData = new File(jfShare, "data");
        if (activeParts.contains(BackupPart.DATABASE)) {
            snapshotDirOrAbsentMarker(liveJfData, new File(snapshotDir, BackupPart.DATABASE.getZipFolder()));
        }
        File livePlugins = new File(jfShare, "plugins");
        if (activeParts.contains(BackupPart.PLUGINS)) {
            snapshotDirOrAbsentMarker(livePlugins, new File(snapshotDir, BackupPart.PLUGINS.getZipFolder()));
        }
        if (activeParts.contains(BackupPart.PLUGINS_AND_METADATA)) {
            File liveMeta = new File(jfShare, "metadata");
            snapshotDirOrAbsentMarker(liveMeta, new File(snapshotDir, BackupPart.PLUGINS_AND_METADATA.getZipFolder() + "/metadata"));
        }
    }

    private static void snapshotDirOrAbsentMarker(File liveDir, File snapDestDir) throws Exception {
        if (liveDir.exists() && liveDir.isDirectory()) {
            copyDirectory(liveDir, snapDestDir);
        } else {
            if (!snapDestDir.exists()) snapDestDir.mkdirs();
            // Record pre-restore absence so rollback removes files partially created by an aborted restore.
            try (FileOutputStream fos = new FileOutputStream(new File(snapDestDir, ".fishbowl_originally_absent"))) {
                fos.write('1');
            }
        }
    }

    private static void restoreDirFromSnapshot(File snapDir, File liveDir, boolean clearWalFirst) throws Exception {
        if (!snapDir.exists()) return;
        File absentMarker = new File(snapDir, ".fishbowl_originally_absent");
        if (absentMarker.exists()) {
            deleteRecursively(liveDir);
            return;
        }
        if (clearWalFirst && !hasWalOrShmFiles(snapDir)) {
            dropStaleWal(liveDir);
        }
        // Clear partially written files from the aborted restore before restoring snapshot state cleanly.
        if (liveDir.exists()) {
            File[] existing = liveDir.listFiles();
            if (existing != null) {
                for (File child : existing) {
                    deleteRecursively(child);
                }
            }
        } else {
            liveDir.mkdirs();
        }
        copyDirectory(snapDir, liveDir);
    }

    private static void applyPreRestoreSnapshot(Context context, File snapshotDir) throws Exception {
        restoreDirFromSnapshot(
                new File(snapshotDir, BackupPart.PREFERENCES.getZipFolder()),
                new File(context.getApplicationInfo().dataDir, "shared_prefs"),
                false
        );
        restoreDirFromSnapshot(
                new File(snapshotDir, BackupPart.CONFIG.getZipFolder()),
                new File(AppPaths.getHomeDir(), ".config"),
                false
        );
        File jfShare = AppPaths.getJellyfinDataDir();
        restoreDirFromSnapshot(
                new File(snapshotDir, BackupPart.LIBRARIES.getZipFolder()),
                new File(jfShare, "root"),
                false
        );
        restoreDirFromSnapshot(
                new File(snapshotDir, BackupPart.DATABASE.getZipFolder()),
                new File(jfShare, "data"),
                true
        );
        restoreDirFromSnapshot(
                new File(snapshotDir, BackupPart.PLUGINS.getZipFolder()),
                new File(jfShare, "plugins"),
                false
        );
        restoreDirFromSnapshot(
                new File(snapshotDir, BackupPart.PLUGINS_AND_METADATA.getZipFolder() + "/metadata"),
                new File(jfShare, "metadata"),
                false
        );
        flushDisk(AppPaths.getJellyfinDataDir(), AppPaths.getJellyfinConfigDir());
    }

    private static void verifyNestedDbs(File dir) throws IOException {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                verifyNestedDbs(f);
            } else if (f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".db")) {
                verifySqliteIntegrity(f);
            }
        }
    }

    public static boolean hasWalOrShmFiles(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return false;
        File[] files = dir.listFiles();
        if (files == null) return false;
        for (File f : files) {
            if (f.getName().endsWith("-wal") || f.getName().endsWith("-shm")) {
                return true;
            }
        }
        return false;
    }

    public static void dropStaleWal(File dbDir) {
        if (dbDir == null || !dbDir.exists() || !dbDir.isDirectory()) return;
        File[] files = dbDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.getName().endsWith("-wal") || f.getName().endsWith("-shm")) {
                f.delete();
            }
        }
    }

    public static void checkBackupCompatibility(File stagingDir) throws Exception {
        File metaFile = new File(stagingDir, META_FILENAME);
        if (!metaFile.exists()) {
            throw new IllegalArgumentException("Invalid backup: Missing " + META_FILENAME);
        }
        String raw = readFileToString(metaFile);
        JSONObject obj;
        try {
            obj = new JSONObject(raw);
        } catch (Throwable t) {
            throw new IllegalArgumentException("Corrupt backup manifest: invalid JSON.");
        }
        int fmtVer = obj.optInt("formatVersion", 1);
        if (fmtVer < 1 || fmtVer > CURRENT_FORMAT_VERSION) {
            throw new IllegalArgumentException("Backup format v" + fmtVer + " requires a newer version of Fishbowl.");
        }
    }

    public static void rewriteLegacyPackagePaths(File dir, String currentPackageName) {
        if (dir == null || !dir.exists() || currentPackageName == null || currentPackageName.isEmpty()) return;
        if ("com.termux".equals(currentPackageName)) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        String oldPrefix = "/data/data/com.termux/";
        String newPrefix = "/data/data/" + currentPackageName + "/";
        for (File f : files) {
            if (f.isDirectory()) {
                rewriteLegacyPackagePaths(f, currentPackageName);
            } else if (f.isFile()) {
                String lower = f.getName().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".xml") || lower.endsWith(".json") || lower.endsWith(".conf")
                        || lower.endsWith(".ini") || lower.endsWith(".mblink")) {
                    try {
                        String text = readFileToString(f);
                        if (text.contains(oldPrefix)) {
                            String updated = text.replace(oldPrefix, newPrefix);
                            try (FileOutputStream fos = new FileOutputStream(f)) {
                                fos.write(updated.getBytes(StandardCharsets.UTF_8));
                                fos.getFD().sync();
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }
    }

    private static boolean stopJellyfinCleanly(long timeoutMs) {
        try {
            JellyfinController jc = JellyfinController.getInstance();
            if (jc != null) jc.stop();
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                boolean procActive = jc != null && jc.isProcessActive();
                boolean portBusy = ProcessPortHelper.isPortOccupied(8096);
                if (!procActive && !portBusy) {
                    return true;
                }
                Thread.sleep(250L);
            }
            boolean procActive = jc != null && jc.isProcessActive();
            boolean portBusy = ProcessPortHelper.isPortOccupied(8096);
            return !procActive && !portBusy;
        } catch (Throwable t) {
            Log.w(TAG, "Service quiesce note: " + t.getMessage());
            return false;
        }
    }

    public static void checkpointDatabaseWal(File dbFile) {
        if (dbFile == null || !dbFile.exists() || dbFile.length() < 100) return;
        if (android.os.Build.VERSION.SDK_INT == 0) return;
        SQLiteDatabase db = null;
        Cursor cursor = null;
        try {
            db = SQLiteDatabase.openDatabase(
                    dbFile.getAbsolutePath(),
                    null,
                    SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS
            );
            cursor = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE);", null);
            if (cursor != null) {
                cursor.moveToFirst();
            }
        } catch (Throwable t) {
            Log.d(TAG, "checkpointDatabaseWal skipped for " + dbFile.getName() + ": " + t.getMessage());
        } finally {
            if (cursor != null) try { cursor.close(); } catch (Throwable ignored) {}
            if (db != null) try { db.close(); } catch (Throwable ignored) {}
        }
    }

    public static void shareBackupFile(Context context, File backupFile) {
        try {
            Uri contentUri = FileProvider.getUriForFile(
                    context,
                    context.getPackageName() + ".fileprovider",
                    backupFile
            );
            Intent shareIntent = new Intent(Intent.ACTION_SEND);
            shareIntent.setType("application/zip");
            shareIntent.putExtra(Intent.EXTRA_STREAM, contentUri);
            shareIntent.putExtra(Intent.EXTRA_SUBJECT, "FishBowl Configuration Backup");
            shareIntent.putExtra(Intent.EXTRA_TEXT, "FishBowl System Backup: " + backupFile.getName());
            shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(Intent.createChooser(shareIntent, "Share / Save FishBowl Backup"));
        } catch (Throwable t) {
            Log.e(TAG, "Share backup failed", t);
        }
    }

    private static void postProgress(BackupCallback callback, String msg) {
        if (callback != null) postOnMainThread(() -> callback.onProgress(msg));
    }

    private static void postProgress(RestoreCallback callback, String msg) {
        if (callback != null) postOnMainThread(() -> callback.onProgress(msg));
    }

    public static void verifySqliteIntegrity(File dbFile) throws IOException {
        if (dbFile == null || !dbFile.exists() || dbFile.length() == 0) return;
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            if (db == null) return;
            try (Cursor c = db.rawQuery("PRAGMA integrity_check;", null)) {
                if (c != null && c.moveToFirst()) {
                    String result = c.getString(0);
                    if (!"ok".equalsIgnoreCase(result)) {
                        throw new IOException("SQLite integrity check failed for " + dbFile.getName() + ": " + result);
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException("SQLite database verification failed for " + dbFile.getName() + ": " + t.getMessage(), t);
        } finally {
            if (db != null) {
                try { db.close(); } catch (Throwable ignored) {}
            }
        }
    }

    public static String computeSHA256(File file) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (InputStream fis = new BufferedInputStream(new FileInputStream(file), 32768)) {
            byte[] buf = new byte[16384];
            int read;
            while ((read = fis.read(buf)) > 0) {
                md.update(buf, 0, read);
            }
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    public static class ManifestEntry {
        public String path;
        public long size = -1;
        public String sha256 = "";
    }

    public static void validateManifestIntegrity(File stagingDir) throws Exception {
        File metaFile = new File(stagingDir, META_FILENAME);
        if (!metaFile.exists()) {
            throw new IllegalArgumentException("Invalid backup: Missing " + META_FILENAME);
        }
        String metaContent = readFileToString(metaFile);
        JSONObject metaJson;
        try {
            metaJson = new JSONObject(metaContent);
        } catch (Throwable t) {
            throw new IllegalArgumentException("Invalid backup manifest JSON: " + t.getMessage());
        }

        if (!metaJson.has("app") || !"FishBowl".equalsIgnoreCase(metaJson.optString("app", ""))) {
            throw new IllegalArgumentException("Incompatible backup archive (Not a FishBowl backup).");
        }

        List<ManifestEntry> entries = new ArrayList<>();
        Set<String> declaredPaths = new HashSet<>();
        if (metaJson.has("items")) {
            JSONArray items = metaJson.getJSONArray("items");
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                ManifestEntry e = new ManifestEntry();
                e.path = item.optString("path");
                e.size = item.optLong("size", -1);
                e.sha256 = item.optString("sha256", "");
                if (e.path != null && !e.path.isEmpty()) {
                    entries.add(e);
                    declaredPaths.add(e.path.replace('\\', '/'));
                }
            }
        }

        for (ManifestEntry entry : entries) {
            String relPath = entry.path;
            if (relPath.startsWith("/") || relPath.startsWith("\\") || relPath.contains("..")) {
                throw new SecurityException("Malicious path in backup manifest: " + relPath);
            }
            File stagedItem = new File(stagingDir, relPath);
            if (!stagedItem.exists() || !stagedItem.isFile()) {
                throw new IllegalArgumentException("Corrupt archive: Missing declared manifest item: " + relPath);
            }
            if (entry.size >= 0 && stagedItem.length() != entry.size) {
                throw new IllegalArgumentException("Corrupt archive: Size mismatch for item: " + relPath);
            }
            if (!entry.sha256.isEmpty()) {
                String actualHash = computeSHA256(stagedItem);
                if (!actualHash.equalsIgnoreCase(entry.sha256)) {
                    throw new IllegalArgumentException("Corrupt archive: SHA-256 verification failed for: " + relPath);
                }
            }
        }

        // Reject any unexpected stray payload files not listed in manifest (when manifest declares items)
        if (metaJson.has("items")) {
            List<String> actualFiles = new ArrayList<>();
            collectRelativeFiles(stagingDir, "", actualFiles);
            for (String rel : actualFiles) {
                if (META_FILENAME.equals(rel)) continue;
                if (!declaredPaths.contains(rel)) {
                    throw new IllegalArgumentException("Corrupt or tampered archive: undeclared entry " + rel);
                }
            }
        }
    }

    private static void collectRelativeFiles(File dir, String relPrefix, List<String> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            String rel = relPrefix.isEmpty() ? child.getName() : relPrefix + "/" + child.getName();
            if (child.isDirectory()) {
                collectRelativeFiles(child, rel, out);
            } else if (child.isFile()) {
                out.add(rel);
            }
        }
    }

    public static void zipDirectory(File sourceDir, File zipFile) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(zipFile), 32768))) {
            zipSubDir("", sourceDir, zos);
        }
    }

    private static void zipSubDir(String parentPath, File currentDir, ZipOutputStream zos) throws Exception {
        File[] files = currentDir.listFiles();
        if (files == null) return;
        byte[] buffer = new byte[16384];

        for (File file : files) {
            if (StorageScreen.isSymbolicLink(file)) continue;
            String entryName = parentPath.isEmpty() ? file.getName() : parentPath + "/" + file.getName();
            if (file.isDirectory()) {
                zipSubDir(entryName, file, zos);
            } else {
                ZipEntry entry = new ZipEntry(entryName);
                entry.setTime(file.lastModified());
                zos.putNextEntry(entry);
                try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(file), 32768)) {
                    int read;
                    while ((read = bis.read(buffer)) != -1) {
                        zos.write(buffer, 0, read);
                    }
                }
                zos.closeEntry();
            }
        }
    }

    public static void unzip(InputStream is, File targetDir) throws Exception {
        byte[] buffer = new byte[16384];
        String targetCanonical = targetDir.getCanonicalPath();
        int entryCount = 0;
        long totalExtractedBytes = 0L;
        final int maxEntries = 20_000;
        final long maxTotalBytes = 512L * 1024L * 1024L;
        final long maxSingleEntryBytes = 64L * 1024L * 1024L;

        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(is, 32768))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > maxEntries) {
                    throw new SecurityException("Backup archive exceeds maximum entry count.");
                }
                String name = entry.getName();
                if (name == null || name.startsWith("/") || name.startsWith("\\") || name.contains("..")) {
                    throw new SecurityException("Malicious zip entry path detected: " + name);
                }

                File file = new File(targetDir, name);
                String fileCanonical = file.getCanonicalPath();
                if (!fileCanonical.equals(targetCanonical) && !fileCanonical.startsWith(targetCanonical + File.separator)) {
                    throw new SecurityException("Zip entry outside target directory: " + name);
                }

                if (entry.isDirectory()) {
                    file.mkdirs();
                } else {
                    File parent = file.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    long entryBytes = 0L;
                    try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(file), 32768)) {
                        int count;
                        while ((count = zis.read(buffer)) != -1) {
                            entryBytes += count;
                            totalExtractedBytes += count;
                            if (entryBytes > maxSingleEntryBytes || totalExtractedBytes > maxTotalBytes) {
                                throw new SecurityException("Backup archive exceeds safe extraction size limits.");
                            }
                            bos.write(buffer, 0, count);
                        }
                    }
                }
                zis.closeEntry();
            }
        }
    }

    public static int copyDirectory(File source, File dest) throws Exception {
        int count = 0;
        File[] files = source.listFiles();
        if (files == null) return 0;
        if (!dest.exists() && !dest.mkdirs()) {
            throw new IOException("Failed to create destination directory: " + dest.getAbsolutePath());
        }

        for (File f : files) {
            if (StorageScreen.isSymbolicLink(f)) continue;
            File target = new File(dest, f.getName());
            if (f.isDirectory()) {
                count += copyDirectory(f, target);
            } else {
                copyFile(f, target);
                count++;
            }
        }
        return count;
    }

    public static void copyFile(File src, File dst) throws Exception {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (InputStream in = new BufferedInputStream(new FileInputStream(src), 32768);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[32768];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
            out.flush();
            try {
                out.getFD().sync();
            } catch (Throwable ignored) {}
        }
    }

    public static String readFileToString(File file) throws Exception {
        try (FileInputStream fis = new FileInputStream(file)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.max(256, Math.min(file.length(), 4 * 1024 * 1024)));
            byte[] buf = new byte[8192];
            int len;
            while ((len = fis.read(buf)) > 0) {
                baos.write(buf, 0, len);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    public static boolean isDatabaseHealthy(File dbFile) {
        if (dbFile == null || !dbFile.exists() || dbFile.length() < 100) return false;

        try (FileInputStream fis = new FileInputStream(dbFile)) {
            byte[] header = new byte[16];
            int read = fis.read(header);
            if (read < 16) return false;
            String magic = new String(header, StandardCharsets.US_ASCII);
            if (!magic.startsWith("SQLite format 3")) {
                return false;
            }
        } catch (Throwable t) {
            return false;
        }

        if (android.os.Build.VERSION.SDK_INT == 0) {
            return true;
        }

        SQLiteDatabase db = null;
        Cursor cursor = null;
        try {
            db = SQLiteDatabase.openDatabase(
                    dbFile.getAbsolutePath(),
                    null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS
            );
            cursor = db.rawQuery("PRAGMA quick_check(1);", null);
            if (cursor != null && cursor.moveToFirst()) {
                String result = cursor.getString(0);
                return "ok".equalsIgnoreCase(result);
            }
            return false;
        } catch (Throwable t) {
            if (t.getMessage() != null && t.getMessage().contains("Stub")) {
                return true;
            }
            Log.w(TAG, "Database health check failed for " + dbFile.getName() + ": " + t.getMessage());
            return false;
        } finally {
            if (cursor != null) try { cursor.close(); } catch (Throwable ignored) {}
            if (db != null) try { db.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Returns true when a Jellyfin DB contains at least one configured user or library folder
     * (distinguishing active user data from a newly created empty bootstrap DB).
     */
    public static boolean isConfiguredJellyfinDatabase(File dbFile) {
        if (!isDatabaseHealthy(dbFile)) return false;
        if (android.os.Build.VERSION.SDK_INT == 0) {
            return true;
        }
        SQLiteDatabase db = null;
        Cursor c = null;
        try {
            db = SQLiteDatabase.openDatabase(
                    dbFile.getAbsolutePath(),
                    null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS
            );
            c = db.rawQuery("SELECT COUNT(*) FROM Users;", null);
            if (c != null && c.moveToFirst() && c.getInt(0) > 0) {
                return true;
            }
        } catch (Throwable t) {
            if (t.getMessage() != null && t.getMessage().contains("Stub")) return true;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
            if (db != null) try { db.close(); } catch (Throwable ignored) {}
        }
        return false;
    }

    public static boolean hasConfiguredLocalDatabase() {
        File liveDb = new File(AppPaths.getJellyfinDataDir(), "data/jellyfin.db");
        return isConfiguredJellyfinDatabase(liveDb);
    }

    public static boolean isOlderThanLiveDatabase(long archiveTimestampMs) {
        if (archiveTimestampMs <= 0L) return false;
        File liveDb = new File(AppPaths.getJellyfinDataDir(), "data/jellyfin.db");
        if (!isConfiguredJellyfinDatabase(liveDb)) return false;
        return archiveTimestampMs < liveDb.lastModified();
    }

    public static boolean isJellyfinProcessRunning() {
        return isJellyfinProcessRunning(false);
    }

    public static boolean isJellyfinProcessRunning(boolean ignoreStartingState) {
        try {
            JellyfinController jc = JellyfinController.getInstance();
            if (jc != null && (ignoreStartingState ? jc.hasLiveProcess() : jc.isProcessActive())) {
                return true;
            }
            if (ProcessPortHelper.isPortOccupied(8096)) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean verifyAndHealJellyfinDatabase(Context context) {
        return verifyAndHealJellyfinDatabase(context, false);
    }

    public static boolean verifyAndHealJellyfinDatabase(Context context, boolean allowDuringStartingState) {
        synchronized (DB_MAINTENANCE_LOCK) {
            try {
                if (isJellyfinProcessRunning(allowDuringStartingState)) {
                    Log.w(TAG, "verifyAndHealJellyfinDatabase: Jellyfin process/port is active. Aborting.");
                    return false;
                }

                File jfDataDir = new File(AppPaths.getJellyfinDataDir(), "data");
                File liveDb = new File(jfDataDir, "jellyfin.db");
                File liveWal = new File(jfDataDir, "jellyfin.db-wal");
                File liveShm = new File(jfDataDir, "jellyfin.db-shm");

                if (!liveDb.exists()) {
                    return restoreFromBestBackup(context, jfDataDir, liveDb);
                }

                if (isDatabaseHealthy(liveDb)) {
                    return true;
                }

                Log.w(TAG, "verifyAndHealJellyfinDatabase: Corrupted SQLite state detected on live database.");
                long ts = System.currentTimeMillis();

                File corruptDb = new File(jfDataDir, "jellyfin.db.corrupt." + ts);
                File corruptWal = new File(jfDataDir, "jellyfin.db-wal.corrupt." + ts);
                File corruptShm = new File(jfDataDir, "jellyfin.db-shm.corrupt." + ts);
                try {
                    copyFile(liveDb, corruptDb);
                    if (liveWal.exists()) copyFile(liveWal, corruptWal);
                    if (liveShm.exists()) copyFile(liveShm, corruptShm);
                    pruneOldCorruptSnapshots(jfDataDir);
                } catch (Throwable t) {
                    Log.w(TAG, "Could not create preservation copy before repair: " + t.getMessage());
                }

                if (liveWal.exists() && android.os.Build.VERSION.SDK_INT > 0) {
                    try {
                        SQLiteDatabase db = SQLiteDatabase.openDatabase(
                                liveDb.getAbsolutePath(),
                                null,
                                SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS
                        );
                        Cursor c = db.rawQuery("PRAGMA wal_checkpoint(PASSIVE);", null);
                        if (c != null) {
                            c.moveToFirst();
                            c.close();
                        }
                        db.close();

                        if (isDatabaseHealthy(liveDb)) {
                            Log.i(TAG, "Recovered database via SQLite WAL checkpoint.");
                            flushDisk();
                            return true;
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "SQLite WAL checkpoint recovery attempt failed: " + t.getMessage());
                    }
                }

                liveDb.delete();
                if (liveWal.exists()) liveWal.delete();
                if (liveShm.exists()) liveShm.delete();

                boolean restored = restoreFromBestBackup(context, jfDataDir, liveDb);
                flushDisk();
                return restored;
            } catch (Throwable t) {
                Log.e(TAG, "Error during verifyAndHealJellyfinDatabase", t);
                return false;
            }
        }
    }

    private static void pruneOldCorruptSnapshots(File jfDataDir) {
        try {
            File[] corrupt = jfDataDir.listFiles((d, name) -> name != null && name.contains(".corrupt."));
            if (corrupt == null || corrupt.length <= 6) return;
            Arrays.sort(corrupt, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (int i = 6; i < corrupt.length; i++) {
                corrupt[i].delete();
            }
        } catch (Throwable ignored) {}
    }

    private static final class RecoveryCandidate {
        final long timestampMs;
        final boolean configured;
        final BackupInspection zipInspection;
        final File dbFile;

        RecoveryCandidate(long ts, boolean configured, BackupInspection zip, File dbFile) {
            this.timestampMs = ts;
            this.configured = configured;
            this.zipInspection = zip;
            this.dbFile = dbFile;
        }
    }

    private static boolean restoreFromBestBackup(Context context, File jfDataDir, File liveDb) {
        if (context == null) return false;
        BackupDiscovery.DiscoveryResult discovery = BackupDiscovery.discoverRecoverableBackups(context);
        List<RecoveryCandidate> candidates = new ArrayList<>();

        for (BackupInspection ins : discovery.getArchives()) {
            if (ins.isCompatible() && (ins.getIncludedParts().isEmpty()
                    || ins.getIncludedParts().contains(BackupPart.DATABASE.name()))) {
                candidates.add(new RecoveryCandidate(ins.getCreatedAtMs(), true, ins, null));
            }
        }
        for (BackupDiscovery.DbCandidate dbc : discovery.getStandaloneDbCandidates()) {
            candidates.add(new RecoveryCandidate(dbc.getTimestampMs(), dbc.isConfigured(), null, dbc.getFile()));
        }

        // Prefer configured valid sources sorted by newest creation/modification timestamp
        Collections.sort(candidates, (a, b) -> {
            int cfg = Boolean.compare(b.configured, a.configured);
            if (cfg != 0) return cfg;
            return Long.compare(b.timestampMs, a.timestampMs);
        });

        for (RecoveryCandidate cand : candidates) {
            if (cand.zipInspection != null && cand.zipInspection.getFile() != null) {
                if (restoreJellyfinFromZip(cand.zipInspection.getFile(), jfDataDir, liveDb)) {
                    Log.i(TAG, "Restored healthy jellyfin.db from newest valid archive: " + cand.zipInspection.getName());
                    return true;
                }
            } else if (cand.dbFile != null) {
                if (restoreStandaloneDbFile(cand.dbFile, jfDataDir, liveDb)) {
                    Log.i(TAG, "Restored healthy jellyfin.db from newest standalone DB: " + cand.dbFile.getAbsolutePath());
                    return true;
                }
            }
        }

        Log.w(TAG, "No valid backup candidates found; database recovery failed.");
        return false;
    }

    private static boolean restoreStandaloneDbFile(File sourceDb, File jfDataDir, File liveDb) {
        try {
            if (!jfDataDir.exists()) jfDataDir.mkdirs();
            dropStaleWal(jfDataDir);
            copyFile(sourceDb, liveDb);
            File siblingWal = new File(sourceDb.getParentFile(), "jellyfin.db-wal");
            if (sourceDb.getName().equals("jellyfin.db") && siblingWal.exists()) {
                copyFile(siblingWal, new File(jfDataDir, "jellyfin.db-wal"));
            }
            if (isDatabaseHealthy(liveDb)) {
                return true;
            }
            dropStaleWal(jfDataDir);
            return isDatabaseHealthy(liveDb);
        } catch (Throwable t) {
            Log.w(TAG, "Failed restoring standalone DB candidate " + sourceDb.getName() + ": " + t.getMessage());
            return false;
        }
    }

    private static boolean restoreJellyfinFromZip(File zipFile, File jfDataDir, File liveDb) {
        if (zipFile == null || !zipFile.exists()) return false;
        File tempStaging = new File(jfDataDir, "staging_restore_" + System.currentTimeMillis());
        try {
            tempStaging.mkdirs();
            File tempDb = new File(tempStaging, "jellyfin.db");
            File tempWal = new File(tempStaging, "jellyfin.db-wal");
            File tempShm = new File(tempStaging, "jellyfin.db-shm");

            boolean foundInZip = false;
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile), 32768))) {
                ZipEntry entry;
                byte[] buf = new byte[16384];
                while ((entry = zis.getNextEntry()) != null) {
                    String name = entry.getName();
                    if ("jellyfin_data/jellyfin.db".equals(name) || "jellyfin.db".equals(name)) {
                        try (FileOutputStream fos = new FileOutputStream(tempDb)) {
                            int len;
                            while ((len = zis.read(buf)) > 0) fos.write(buf, 0, len);
                        }
                        foundInZip = true;
                    } else if ("jellyfin_data/jellyfin.db-wal".equals(name) || "jellyfin.db-wal".equals(name)) {
                        try (FileOutputStream fos = new FileOutputStream(tempWal)) {
                            int len;
                            while ((len = zis.read(buf)) > 0) fos.write(buf, 0, len);
                        }
                    } else if ("jellyfin_data/jellyfin.db-shm".equals(name) || "jellyfin.db-shm".equals(name)) {
                        try (FileOutputStream fos = new FileOutputStream(tempShm)) {
                            int len;
                            while ((len = zis.read(buf)) > 0) fos.write(buf, 0, len);
                        }
                    } else {
                        while (zis.read(buf) > 0) {}
                    }
                    zis.closeEntry();
                }
            }

            if (!foundInZip || !tempDb.exists()) return false;

            if (!isDatabaseHealthy(tempDb)) {
                if (tempWal.exists()) tempWal.delete();
                if (tempShm.exists()) tempShm.delete();
                if (!isDatabaseHealthy(tempDb)) {
                    Log.w(TAG, "Extracted jellyfin.db from " + zipFile.getName() + " failed integrity check.");
                    return false;
                }
            }

            if (!jfDataDir.exists()) jfDataDir.mkdirs();
            dropStaleWal(jfDataDir);
            copyFile(tempDb, liveDb);
            if (tempWal.exists()) copyFile(tempWal, new File(jfDataDir, "jellyfin.db-wal"));
            if (tempShm.exists()) copyFile(tempShm, new File(jfDataDir, "jellyfin.db-shm"));
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Error restoring from zip " + zipFile.getName() + ": " + t.getMessage());
            return false;
        } finally {
            deleteRecursively(tempStaging);
        }
    }

    public static void autoBackupJellyfinDatabase(Context context) {
        EXECUTOR.execute(() -> {
            synchronized (DB_MAINTENANCE_LOCK) {
                try {
                    if (isJellyfinProcessRunning()) {
                        Log.d(TAG, "Skipping autoBackupJellyfinDatabase while Jellyfin server is active.");
                        return;
                    }
                    File jfDataDir = new File(AppPaths.getJellyfinDataDir(), "data");
                    File liveDb = new File(jfDataDir, "jellyfin.db");
                    if (!liveDb.exists() || liveDb.length() == 0) return;

                    checkpointDatabaseWal(liveDb);

                    if (!isDatabaseHealthy(liveDb)) {
                        Log.w(TAG, "Skipping autoBackupJellyfinDatabase: live database failed integrity check.");
                        return;
                    }

                    boolean liveConfigured = isConfiguredJellyfinDatabase(liveDb);

                    File autoDir = getPrivateAutoBackupDirectory(context);
                    File targetDb = new File(autoDir, "auto_jellyfin_backup.db");
                    if (autoDir.exists() && autoDir.isDirectory()) {
                        File[] staleDbs = autoDir.listFiles((d, name) -> name != null && (name.startsWith("auto_jellyfin_backup_") || name.contains(".tmp-")));
                        if (staleDbs != null) {
                            for (File stale : staleDbs) {
                                try { stale.delete(); } catch (Throwable ignored) {}
                            }
                        }
                    }
                    if (!liveConfigured && isConfiguredJellyfinDatabase(targetDb)) {
                        Log.w(TAG, "Refusing to overwrite configured auto_jellyfin_backup.db with empty live DB.");
                    } else if (autoDir.canWrite()) {
                        File targetTmp = new File(autoDir, "auto_jellyfin_backup.db.tmp");
                        copyFile(liveDb, targetTmp);
                        if (isDatabaseHealthy(targetTmp)) {
                            moveFileAtomicallyOrCopy(targetTmp, targetDb);
                            try {
                                targetDb.setReadable(false, false);
                                targetDb.setReadable(true, true);
                                targetDb.setWritable(false, false);
                                targetDb.setWritable(true, true);
                            } catch (Throwable ignored) {}
                        } else {
                            targetTmp.delete();
                        }
                    }

                    flushDisk(autoDir);
                    Log.i(TAG, "Auto-backup of Jellyfin database completed safely in app-private storage (" + liveDb.length() + " bytes)");
                } catch (Throwable t) {
                    Log.w(TAG, "Auto-backup of Jellyfin database failed: " + t.getMessage());
                }
            }
        });
    }

    public static boolean autoRestoreJellyfinDatabaseIfNeeded(Context context) {
        return verifyAndHealJellyfinDatabase(context);
    }

    public static void deleteRecursively(File fileOrDir) {
        if (fileOrDir == null) return;
        if (StorageScreen.isSymbolicLink(fileOrDir)) {
            fileOrDir.delete();
            return;
        }
        if (!fileOrDir.exists()) return;
        if (fileOrDir.isDirectory()) {
            File[] children = fileOrDir.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        fileOrDir.delete();
    }

    private static void flushDisk(File... extraDirs) {
        try {
            StorageHealthChecker.fsyncDirectories(
                    AppPaths.getFilesDir(),
                    AppPaths.getJellyfinDataDir(),
                    AppPaths.getJellyfinConfigDir()
            );
            if (extraDirs != null && extraDirs.length > 0) {
                StorageHealthChecker.fsyncDirectories(extraDirs);
            }
        } catch (Throwable ignored) {}
    }
}
