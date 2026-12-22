package com.fishbowl.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.storage.StorageHealthChecker;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Fishbowl Media Storage Manager
 *
 * Centralizes management of shared Internal Storage at /storage/emulated/0/FishbowlMedia/,
 * directory scaffolding, legacy media migration, quarantine cleanup,
 * external drive health checks, and crash-safe atomic writes.
 */
public final class MediaStorageManager {

    private static final String TAG = "MediaStorageManager";
    private static final String PREFS_NAME = "fishbowl_storage";
    private static final String PREF_MEDIA_ROOT = "media_root";
    private static final String PREF_MIGRATION_DONE = "legacy_migration_done";
    public static final String PREF_RETENTION_POLICY = "staging_retention_policy";

    // Download staging retention policies (Spec Section 17)
    public static final String RETENTION_IMMEDIATE_ON_IMPORT = "immediate"; // Zero duplicates: purge staging duplicate upon library import
    public static final String RETENTION_UNTIL_TORRENT_REMOVED = "torrent_removed";
    public static final String RETENTION_24_HOURS = "24h";
    public static final String RETENTION_3_DAYS = "3d";
    public static final String RETENTION_7_DAYS = "7d";
    public static final String RETENTION_MANUAL = "manual";

    public static final String DEFAULT_MEDIA_ROOT = "/storage/emulated/0/FishbowlMedia";
    public static final String LEGACY_MEDIA_ROOT = "/data/data/com.fishbowl.app/files/home/FishbowlMedia";

    // Required subdirectories according to specification
    public static final String SUB_DOWNLOADS = "Downloads";
    public static final String SUB_DOWNLOADS_RADARR = "Downloads/radarr";
    public static final String SUB_DOWNLOADS_SONARR = "Downloads/sonarr";
    public static final String SUB_DOWNLOADS_TORRENTS = "Downloads/torrents";
    public static final String SUB_MOVIES = "Movies";
    public static final String SUB_TV = "TV";
    public static final String SUB_MUSIC = "Music";
    public static final String SUB_BOOKS = "Books";
    public static final String SUB_OTHER = "Other";
    public static final String SUB_DATA = "data";
    public static final String SUB_PASSWORD = "password";
    public static final String SUB_BACKUPS = "Backups";

    public static final String[] REQUIRED_SUBDIRECTORIES = new String[]{
            SUB_DOWNLOADS,
            SUB_MOVIES,
            SUB_TV,
            SUB_MUSIC,
            SUB_DATA,
            SUB_PASSWORD,
            SUB_BACKUPS
    };

    private static MediaStorageManager sInstance;

    public static synchronized void resetForTesting() {
        sInstance = null;
    }
    private final Context appContext;
    private final SharedPreferences prefs;

    public static synchronized MediaStorageManager getInstance(Context context) {
        if (sInstance == null && context != null) {
            sInstance = new MediaStorageManager(context.getApplicationContext());
        }
        return sInstance;
    }

    private MediaStorageManager(Context context) {
        this.appContext = context;
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /**
     * Resolves the configured media root, defaulting to /storage/emulated/0/FishbowlMedia.
     */
    public File getMediaRoot() {
        String saved = prefs.getString(PREF_MEDIA_ROOT, DEFAULT_MEDIA_ROOT);
        if (saved == null || saved.trim().isEmpty()) {
            saved = DEFAULT_MEDIA_ROOT;
        }
        return new File(StorageDriveHelper.normalizeStoragePath(saved));
    }

    public File getDownloadsDir() {
        return new File(getMediaRoot(), SUB_DOWNLOADS);
    }

    public File getMoviesDir() {
        return new File(getMediaRoot(), SUB_MOVIES);
    }

    public File getTvDir() {
        return new File(getMediaRoot(), SUB_TV);
    }

    public File getMusicDir() {
        return new File(getMediaRoot(), SUB_MUSIC);
    }

    public File getBooksDir() {
        return new File(getMediaRoot(), SUB_BOOKS);
    }

    public File getDataDir() {
        return new File(getMediaRoot(), SUB_DATA);
    }

    public File getPasswordDir() {
        return new File(getMediaRoot(), SUB_PASSWORD);
    }

    public File getBackupsDir() {
        return new File(getMediaRoot(), SUB_BACKUPS);
    }

    public File getOtherDir() {
        return new File(getMediaRoot(), SUB_OTHER);
    }

    // Canonical Media Storage API (Spec Section 28)
    public File getRoot() { return getMediaRoot(); }
    public File getDownloads() { return getDownloadsDir(); }
    public File getMovies() { return getMoviesDir(); }
    public File getTv() { return getTvDir(); }
    public File getMusic() { return getMusicDir(); }
    public File getBooks() { return getBooksDir(); }
    public File getOther() { return getOtherDir(); }

    public String getRetentionPolicy() {
        return prefs.getString(PREF_RETENTION_POLICY, RETENTION_IMMEDIATE_ON_IMPORT);
    }

    public void setRetentionPolicy(String policy) {
        if (policy != null) {
            prefs.edit().putString(PREF_RETENTION_POLICY, policy).apply();
        }
    }

    public String getRetentionPolicyDisplayName() {
        String p = getRetentionPolicy();
        switch (p) {
            case RETENTION_IMMEDIATE_ON_IMPORT: return "Immediate upon import (Zero duplicates - Recommended)";
            case RETENTION_24_HOURS: return "Keep for 24 hours after import";
            case RETENTION_3_DAYS: return "Keep for 3 days after import";
            case RETENTION_7_DAYS: return "Keep for 7 days after import";
            case RETENTION_MANUAL: return "Manual cleanup";
            case RETENTION_UNTIL_TORRENT_REMOVED:
            default: return "Keep until torrent removed";
        }
    }

    /**
     * Checks whether storage permission is granted for raw POSIX access.
     */
    public boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        } else {
            return ContextCompat.checkSelfPermission(appContext, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        }
    }

    /**
     * Requests user storage permission.
     */
    public void requestStoragePermission(Activity activity) {
        if (activity == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(intent);
            } catch (Throwable t) {
                try {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                    activity.startActivity(intent);
                } catch (Throwable ignored) {}
            }
        } else {
            ActivityCompat.requestPermissions(activity, new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, 1001);
        }
    }

    /**
     * First launch initialization:
     * 1. Detect if media root exists.
     * 2. If not, create it and all subfolders.
     * 3. Probe read and write.
     * 4. Persist media root.
     * 5. Check and migrate legacy media if present.
     */
    public StorageDiagnosticResult initializeOnLaunch(Context context) {
        File root = getMediaRoot();
        Log.i(TAG, "Initializing media storage at: " + root.getAbsolutePath());

        boolean perm = hasStoragePermission();
        if (!perm) {
            Log.w(TAG, "Storage permission not yet granted. Attempting creation anyway (targetSdk compatibility)...");
        }

        boolean rootCreated = false;
        if (!root.exists()) {
            rootCreated = root.mkdirs();
            Log.i(TAG, "Created media root: " + root.getAbsolutePath() + " (success=" + rootCreated + ")");
        } else {
            rootCreated = true;
        }

        // Create all required subdirectories
        for (String sub : REQUIRED_SUBDIRECTORIES) {
            File subDir = new File(root, sub);
            if (!subDir.exists()) {
                boolean ok = subDir.mkdirs();
                Log.d(TAG, "Created subdirectory: " + subDir.getAbsolutePath() + " (success=" + ok + ")");
            }
        }

        // Persist media root
        prefs.edit().putString(PREF_MEDIA_ROOT, root.getAbsolutePath()).apply();

        // Automatic startup recovery for any atomic files interrupted during prior OS kill
        recoverOrphanedAtomicBackups(root);

        // Consolidate legacy separate folders (/sdcard/Fishbowl & /sdcard/Download/FishBowl_Backups) into FishbowlMedia
        consolidateLegacyExternalFolders();

        // Check and migrate legacy internal media if present
        if (hasLegacyMedia()) {
            Log.i(TAG, "Legacy media detected in private app storage. Triggering automatic migration...");
            performLegacyMigration();
        }

        return runDiagnostics();
    }

    private void recoverOrphanedAtomicBackups(File mediaRoot) {
        if (mediaRoot == null || !mediaRoot.exists()) return;
        try {
            File[] dirs = new File[] {
                    new File(mediaRoot, "data"),
                    new File(mediaRoot, "password"),
                    new File(mediaRoot, "Backups")
            };
            for (File d : dirs) {
                if (d.exists() && d.isDirectory()) {
                    File[] baks = d.listFiles((dir, name) -> name.endsWith(".bak"));
                    if (baks != null) {
                        for (File bak : baks) {
                            String baseName = bak.getName().substring(0, bak.getName().length() - 4);
                            if (baseName.startsWith(".")) {
                                baseName = baseName.substring(1);
                            }
                            File baseFile = new File(d, baseName);
                            recoverAtomicFile(baseFile);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "recoverOrphanedAtomicBackups notice: " + t.getMessage());
        }
    }

    /**
     * Consolidates disparate legacy root folders (/sdcard/Fishbowl and /sdcard/Download/FishBowl_Backups)
     * into the unified core root /sdcard/FishbowlMedia/.
     */
    public void consolidateLegacyExternalFolders() {
        try {
            File mediaRoot = getMediaRoot();
            if (!mediaRoot.exists()) {
                mediaRoot.mkdirs();
            }

            // 1. Migrate /sdcard/Fishbowl -> /sdcard/FishbowlMedia
            File legacyFishbowl = new File(Environment.getExternalStorageDirectory(), "Fishbowl");
            if (legacyFishbowl.exists() && legacyFishbowl.isDirectory()) {
                Log.i(TAG, "Legacy /sdcard/Fishbowl detected. Consolidating into " + mediaRoot.getAbsolutePath() + "...");

                // Migrate legacyFishbowl/data
                File legacyData = new File(legacyFishbowl, "data");
                if (legacyData.exists() && legacyData.isDirectory()) {
                    File targetData = new File(mediaRoot, SUB_DATA);
                    if (!targetData.exists()) targetData.mkdirs();
                    File[] files = legacyData.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            File targetFile = new File(targetData, f.getName());
                            if (!targetFile.exists() || f.lastModified() > targetFile.lastModified()) {
                                copyOrMoveFile(f, targetFile);
                            } else {
                                f.delete();
                            }
                        }
                    }
                    legacyData.delete();
                }

                // Migrate legacyFishbowl/password
                File legacyPass = new File(legacyFishbowl, "password");
                if (legacyPass.exists() && legacyPass.isDirectory()) {
                    File targetPass = new File(mediaRoot, SUB_PASSWORD);
                    if (!targetPass.exists()) targetPass.mkdirs();
                    File[] files = legacyPass.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            File targetFile = new File(targetPass, f.getName());
                            if (!targetFile.exists() || f.lastModified() > targetFile.lastModified()) {
                                copyOrMoveFile(f, targetFile);
                            } else {
                                f.delete();
                            }
                        }
                    }
                    legacyPass.delete();
                }

                // Delete any remaining files or empty legacy directory
                deleteDirectoryRecursively(legacyFishbowl);
                Log.i(TAG, "Legacy /sdcard/Fishbowl consolidation complete.");
            }

            // 2. Migrate /sdcard/Download/FishBowl_Backups -> /sdcard/FishbowlMedia/Backups
            File legacyBackups = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "FishBowl_Backups");
            if (legacyBackups.exists() && legacyBackups.isDirectory()) {
                Log.i(TAG, "Legacy FishBowl_Backups in Downloads detected. Consolidating into " + mediaRoot.getAbsolutePath() + "/Backups...");
                File targetBackups = new File(mediaRoot, SUB_BACKUPS);
                if (!targetBackups.exists()) targetBackups.mkdirs();
                File[] files = legacyBackups.listFiles();
                if (files != null) {
                    for (File f : files) {
                        File targetFile = new File(targetBackups, f.getName());
                        if (!targetFile.exists() || f.lastModified() > targetFile.lastModified()) {
                            copyOrMoveFile(f, targetFile);
                        } else {
                            f.delete();
                        }
                    }
                }
                legacyBackups.delete();
                Log.i(TAG, "Legacy Download/FishBowl_Backups consolidation complete.");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error consolidating legacy external folders: " + t.getMessage(), t);
        }
    }

    private static void copyOrMoveFile(File src, File dst) {
        if (src == null || dst == null || !src.exists()) return;
        boolean moved = src.renameTo(dst);
        if (!moved) {
            try {
                try (FileInputStream in = new FileInputStream(src);
                     FileOutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[8192];
                    int len;
                    while ((len = in.read(buf)) > 0) {
                        out.write(buf, 0, len);
                    }
                    out.flush();
                }
                src.delete();
            } catch (Throwable ignored) {}
        }
    }

    private static void deleteDirectoryRecursively(File dir) {
        if (dir == null || !dir.exists()) return;
        if (dir.isDirectory()) {
            File[] children = dir.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteDirectoryRecursively(child);
                }
            }
        }
        dir.delete();
    }

    public static final String QUARANTINE_DIR_NAME = ".quarantine";
    public static final long QUARANTINE_RETENTION_MS = 7 * 24 * 60 * 60 * 1000L; // 7-day retention guarantee

    public static final Set<String> MEDIA_VIDEO_EXTENSIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            ".mkv", ".mp4", ".avi", ".mov", ".wmv", ".flv", ".m4v", ".webm",
            ".ts", ".m2ts", ".vob", ".ogv", ".iso", ".3gp", ".rmvb", ".divx",
            ".asf", ".mpg", ".mpeg", ".mpe", ".mpv", ".m4p", ".m2v", ".mts", ".f4v",
            ".strm"
    )));

    public static final Set<String> MEDIA_AUDIO_EXTENSIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            ".mp3", ".flac", ".aac", ".m4a", ".wav", ".ogg", ".opus", ".wma", ".alac", ".aiff",
            ".mka", ".ape", ".dsf", ".dff"
    )));

    public static final Set<String> INCOMPLETE_OR_ACTIVE_EXTENSIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            ".part", ".aria2", ".crdownload", ".incomplete", "!ut", ".tmp", ".downloading", ".temp", ".rar"
    )));

    public static class OrphanCandidate {
        public final String folderPath;
        public final int fileCount;
        public final long totalSizeBytes;
        public final String reason;

        public OrphanCandidate(String folderPath, int fileCount, long totalSizeBytes, String reason) {
            this.folderPath = folderPath;
            this.fileCount = fileCount;
            this.totalSizeBytes = totalSizeBytes;
            this.reason = reason;
        }
    }

    public static class OrphanFolderReport {
        public int foldersDeleted = 0;       // Maintained for backward compatibility (maps to quarantined)
        public int foldersQuarantined = 0;
        public int filesDeleted = 0;         // Maintained for backward compatibility (maps to quarantined)
        public int filesQuarantined = 0;
        public long bytesReclaimed = 0;
        public final List<String> quarantinedPaths = new ArrayList<>();

        @Override
        public String toString() {
            return "OrphanFolderReport{" +
                    "foldersQuarantined=" + foldersQuarantined +
                    ", filesQuarantined=" + filesQuarantined +
                    ", bytesReclaimed=" + bytesReclaimed +
                    ", quarantinedPaths=" + quarantinedPaths.size() +
                    '}';
        }
    }

    /**
     * Verifies that the media storage root is reliably mounted, accessible, and writable.
     * Guards against USB disconnects or storage unmounts during cleanup.
     */
    public static boolean isStorageAccessReliable(File mediaRoot) {
        if (mediaRoot == null || !mediaRoot.exists() || !mediaRoot.isDirectory() || !mediaRoot.canRead() || !mediaRoot.canWrite()) {
            return false;
        }
        try {
            String abs = mediaRoot.getAbsolutePath();
            if (com.fishbowl.app.core.HostMaintenance.offline(java.util.Collections.singletonList(abs))) return false;
            String volumeState = Environment.getExternalStorageState(mediaRoot);
            if (volumeState != null && !volumeState.isEmpty() && !Environment.MEDIA_UNKNOWN.equals(volumeState)) {
                if (!Environment.MEDIA_MOUNTED.equals(volumeState) && (abs.startsWith("/storage") || abs.startsWith("/sdcard"))) {
                    return false;
                }
            } else {
                String state = Environment.getExternalStorageState();
                if (state != null && !state.isEmpty() && !Environment.MEDIA_MOUNTED.equals(state)) {
                    if (abs.startsWith("/storage") || abs.startsWith("/sdcard")) {
                        return false;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return true;
    }

    /**
     * Checks if directory contains any in-progress downloads, incomplete parts, or archives (.part, .aria2, etc.).
     */
    public static boolean hasActiveDownloadArtifacts(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return false;
        File[] children = dir.listFiles();
        if (children == null) return true; // Safety safeguard: inaccessible/unreadable folder -> assume active
        for (File child : children) {
            if (child.isDirectory()) {
                if (hasActiveDownloadArtifacts(child)) return true;
            } else {
                String name = child.getName().toLowerCase(Locale.ROOT);
                for (String ext : INCOMPLETE_OR_ACTIVE_EXTENSIONS) {
                    if (name.endsWith(ext)) return true;
                }
            }
        }
        return false;
    }

    /**
     * Legacy alias for hasActiveDownloadArtifacts.
     */
    public static boolean hasActiveOrRecentFiles(File dir) {
        return hasActiveDownloadArtifacts(dir);
    }

    /**
     * Determines whether a directory contains any valid media/video files.
     * Recursively traverses subdirectories. Returns true if inaccessible or contains valid media.
     */
    public static boolean containsMediaFile(File dir, boolean allowAudio) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return false;
        File[] children = dir.listFiles();
        if (children == null) {
            // Safety: Directory unreadable or permission denied; protect it from cleanup
            return true;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                if (containsMediaFile(child, allowAudio)) {
                    return true;
                }
            } else {
                String name = child.getName().toLowerCase(Locale.ROOT);
                for (String ext : MEDIA_VIDEO_EXTENSIONS) {
                    if (name.endsWith(ext)) {
                        return true;
                    }
                }
                if (allowAudio) {
                    for (String ext : MEDIA_AUDIO_EXTENSIONS) {
                        if (name.endsWith(ext)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /**
     * Evaluates whether a directory is an orphan candidate (exists, readable, no active/recent files, no media files).
     */
    public static boolean isOrphanFolder(File dir, boolean allowAudio) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return false;
        if (QUARANTINE_DIR_NAME.equals(dir.getName()) || dir.getName().startsWith(".")) return false;
        if (!dir.canRead() || !dir.canWrite()) return false;
        File[] children = dir.listFiles();
        if (children == null) return false;
        if (hasActiveOrRecentFiles(dir)) return false;
        if (containsMediaFile(dir, allowAudio)) return false;
        return true;
    }

    /**
     * Resolves or scaffolds the quarantine directory (.quarantine) under the media root.
     */
    public static File getQuarantineDirectory(File mediaRoot) {
        File qDir = new File(mediaRoot, QUARANTINE_DIR_NAME);
        if (!qDir.exists()) {
            qDir.mkdirs();
        }
        return qDir;
    }

    private static int countFilesInDir(File dir) {
        if (dir == null || !dir.exists()) return 0;
        if (!dir.isDirectory()) return 1;
        int count = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) count += countFilesInDir(f);
        }
        return count;
    }

    private static long countBytesInDir(File dir) {
        if (dir == null || !dir.exists()) return 0L;
        if (!dir.isDirectory()) return dir.length();
        long total = 0L;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) total += countBytesInDir(f);
        }
        return total;
    }

    /**
     * Moves an orphan folder safely into the quarantine directory with manifest tracking and audit logging.
     * Never permanently deletes media files automatically.
     */
    private static boolean quarantineDirectory(File orphanDir, File mediaRoot, OrphanFolderReport report) {
        if (orphanDir == null || !orphanDir.exists() || mediaRoot == null) return false;
        File quarantineDir = getQuarantineDirectory(mediaRoot);
        String quarantineId = System.currentTimeMillis() + "_" + orphanDir.getName().replaceAll("[^a-zA-Z0-9._-]", "_");
        File targetQuarantine = new File(quarantineDir, quarantineId);

        int fileCount = countFilesInDir(orphanDir);
        long byteCount = countBytesInDir(orphanDir);

        boolean moved = orphanDir.renameTo(targetQuarantine);
        if (!moved) {
            try {
                java.nio.file.Files.move(orphanDir.toPath(), targetQuarantine.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                moved = true;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to move orphan to quarantine: " + t.getMessage());
            }
        }

        if (moved) {
            report.foldersDeleted++;
            report.foldersQuarantined++;
            report.filesDeleted += fileCount;
            report.filesQuarantined += fileCount;
            report.bytesReclaimed += byteCount;
            report.quarantinedPaths.add(targetQuarantine.getAbsolutePath());

            recordQuarantineEntry(mediaRoot, quarantineId, orphanDir.getAbsolutePath(), targetQuarantine.getAbsolutePath(), fileCount, byteCount);
            Log.i(TAG, "Quarantined orphan media folder (no media files found): " + orphanDir.getAbsolutePath() + " -> " + targetQuarantine.getName());
            return true;
        }
        return false;
    }

    private static synchronized void recordQuarantineEntry(File mediaRoot, String quarantineId, String originalPath,
                                                           String quarantinedPath, int fileCount, long byteCount) {
        try {
            File qDir = getQuarantineDirectory(mediaRoot);

            // 1. Append to cleanup history log
            File historyLog = new File(qDir, "cleanup_history.log");
            String logEntry = String.format(Locale.ROOT, "[%s] QUARANTINED: %s -> %s (%d files, %d bytes)\n",
                    new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()),
                    originalPath, quarantineId, fileCount, byteCount);
            try (FileOutputStream fos = new FileOutputStream(historyLog, true)) {
                fos.write(logEntry.getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) {}

            // 2. Update quarantine manifest JSON
            File manifestFile = new File(qDir, "quarantine_manifest.json");
            JSONArray array = new JSONArray();
            if (manifestFile.exists()) {
                try {
                    String existing = new String(Files.readAllBytes(manifestFile.toPath()), StandardCharsets.UTF_8);
                    array = new JSONArray(existing);
                } catch (Throwable ignored) {}
            }

            JSONObject record = new JSONObject();
            record.put("quarantineId", quarantineId);
            record.put("originalPath", originalPath);
            record.put("quarantinedPath", quarantinedPath);
            record.put("timestamp", System.currentTimeMillis());
            record.put("fileCount", fileCount);
            record.put("byteCount", byteCount);
            array.put(record);

            safeAtomicWrite(manifestFile, array.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "Failed to record quarantine entry: " + t.getMessage());
        }
    }

    /**
     * Restores a previously quarantined folder back to its original location.
     */
    public static synchronized boolean restoreFromQuarantine(File mediaRoot, String quarantineId) {
        if (mediaRoot == null || quarantineId == null || quarantineId.trim().isEmpty()) return false;
        try {
            File qDir = getQuarantineDirectory(mediaRoot);
            File manifestFile = new File(qDir, "quarantine_manifest.json");
            if (!manifestFile.exists()) return false;

            String content = new String(Files.readAllBytes(manifestFile.toPath()), StandardCharsets.UTF_8);
            JSONArray array = new JSONArray(content);
            JSONArray updated = new JSONArray();
            boolean restored = false;

            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.getJSONObject(i);
                if (quarantineId.equals(obj.optString("quarantineId"))) {
                    File qPath = new File(obj.optString("quarantinedPath"));
                    File origPath = new File(obj.optString("originalPath"));
                    if (qPath.exists()) {
                        File origParent = origPath.getParentFile();
                        if (origParent != null && !origParent.exists()) {
                            origParent.mkdirs();
                        }
                        boolean ok = qPath.renameTo(origPath);
                        if (!ok) {
                            try {
                                Files.move(qPath.toPath(), origPath.toPath(), StandardCopyOption.REPLACE_EXISTING);
                                ok = true;
                            } catch (Throwable ignored) {}
                        }
                        if (ok) {
                            restored = true;
                            File historyLog = new File(qDir, "cleanup_history.log");
                            String logEntry = String.format(Locale.ROOT, "[%s] RESTORED: %s -> %s\n",
                                    new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()),
                                    quarantineId, origPath.getAbsolutePath());
                            try (FileOutputStream fos = new FileOutputStream(historyLog, true)) {
                                fos.write(logEntry.getBytes(StandardCharsets.UTF_8));
                            } catch (Throwable ignored) {}
                            continue; // Skip adding back to manifest
                        }
                    }
                }
                updated.put(obj);
            }

            if (restored) {
                safeAtomicWrite(manifestFile, updated.toString(2).getBytes(StandardCharsets.UTF_8));
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "restoreFromQuarantine failed: " + t.getMessage(), t);
        }
        return false;
    }

    /**
     * Purges quarantined entries that have exceeded the retention policy duration (default 7 days).
     */
    public static synchronized int purgeExpiredQuarantine(File mediaRoot, long maxAgeMs) {
        if (mediaRoot == null) return 0;
        int purgedCount = 0;
        try {
            File qDir = getQuarantineDirectory(mediaRoot);
            File manifestFile = new File(qDir, "quarantine_manifest.json");
            if (!manifestFile.exists()) return 0;

            String content = new String(Files.readAllBytes(manifestFile.toPath()), StandardCharsets.UTF_8);
            JSONArray array = new JSONArray(content);
            JSONArray active = new JSONArray();
            long now = System.currentTimeMillis();

            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.getJSONObject(i);
                long timestamp = obj.optLong("timestamp", 0L);
                File qPath = new File(obj.optString("quarantinedPath"));
                if (now - timestamp > maxAgeMs) {
                    if (qPath.exists()) {
                        deleteDirectoryRecursively(qPath);
                    }
                    purgedCount++;
                    File historyLog = new File(qDir, "cleanup_history.log");
                    String logEntry = String.format(Locale.ROOT, "[%s] PURGED_EXPIRED: %s (exceeded %d days retention)\n",
                            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()),
                            obj.optString("quarantineId"), maxAgeMs / (24 * 3600 * 1000L));
                    try (FileOutputStream fos = new FileOutputStream(historyLog, true)) {
                        fos.write(logEntry.getBytes(StandardCharsets.UTF_8));
                    } catch (Throwable ignored) {}
                } else {
                    active.put(obj);
                }
            }

            if (purgedCount > 0) {
                safeAtomicWrite(manifestFile, active.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.w(TAG, "purgeExpiredQuarantine error: " + t.getMessage());
        }
        return purgedCount;
    }

    /**
     * Scans and returns a non-destructive preview of folders eligible for quarantine cleanup.
     */
    public static List<OrphanCandidate> previewOrphanMediaFolders(File mediaRoot) {
        List<OrphanCandidate> candidates = new ArrayList<>();
        if (!isStorageAccessReliable(mediaRoot)) return candidates;

        File[] scanDirs = new File[] {
                new File(mediaRoot, SUB_MOVIES),
                new File(mediaRoot, SUB_TV),
                new File(mediaRoot, SUB_MUSIC),
                new File(mediaRoot, SUB_DOWNLOADS_RADARR),
                new File(mediaRoot, SUB_DOWNLOADS_SONARR)
        };

        for (File dir : scanDirs) {
            if (dir.exists() && dir.isDirectory()) {
                boolean allowAudio = dir.getName().equals(SUB_MUSIC);
                previewDirRecursive(dir, allowAudio, candidates);
            }
        }
        return candidates;
    }

    private static void previewDirRecursive(File dir, boolean allowAudio, List<OrphanCandidate> candidates) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;

        for (File child : children) {
            if (!child.isDirectory()) continue;
            if (isOrphanFolder(child, allowAudio)) {
                candidates.add(new OrphanCandidate(
                        child.getAbsolutePath(),
                        countFilesInDir(child),
                        countBytesInDir(child),
                        "Folder contains only non-media metadata (.nfo, posters, subtitles) or is empty"
                ));
            } else {
                previewDirRecursive(child, allowAudio, candidates);
            }
        }
    }

    /**
     * Clean subfolders in a media directory if they contain no media files.
     * Quarantines all orphan metadata files (.nfo, .jpg, subtitles, etc.) and moves the folder safely.
     */
    public static OrphanFolderReport cleanMediaSubfolders(File parentDir, boolean allowAudio) {
        OrphanFolderReport report = new OrphanFolderReport();
        File mediaRoot = resolveMediaRoot(parentDir);
        cleanMediaSubfoldersInternal(parentDir, allowAudio, report, mediaRoot);
        return report;
    }

    public static File resolveMediaRoot(File dir) {
        if (dir == null) return null;
        File curr = dir;
        while (curr != null) {
            if ("FishbowlMedia".equals(curr.getName())) {
                return curr;
            }
            curr = curr.getParentFile();
        }
        return dir;
    }

    private static void cleanMediaSubfoldersInternal(File parentDir, boolean allowAudio, OrphanFolderReport report, File mediaRoot) {
        if (parentDir == null || !parentDir.exists() || !parentDir.isDirectory() || !parentDir.canRead() || !parentDir.canWrite()) return;
        File[] children = parentDir.listFiles();
        if (children == null) return;

        for (File child : children) {
            if (!child.isDirectory()) continue;
            if (QUARANTINE_DIR_NAME.equals(child.getName()) || child.getName().startsWith(".")) continue;

            // Bottom-up recursion for nested structures (e.g. TV/Show/Season)
            File[] grandChildren = child.listFiles(File::isDirectory);
            if (grandChildren != null && grandChildren.length > 0) {
                for (File grandChild : grandChildren) {
                    if (isOrphanFolder(grandChild, allowAudio)) {
                        quarantineDirectory(grandChild, mediaRoot, report);
                    }
                }
            }

            // Now check child directory itself (e.g. Movies/MovieName or TV/Show after seasons cleaned)
            if (isOrphanFolder(child, allowAudio)) {
                quarantineDirectory(child, mediaRoot, report);
            }
        }
    }

    /**
     * Scans all standard media library directories (Movies, TV, Downloads/radarr, Downloads/sonarr)
     * and safely quarantines any empty movie folders or folders containing only .nfo/artwork/subtitles.
     */
    public static OrphanFolderReport cleanupOrphanMediaFolders(File mediaRoot) {
        OrphanFolderReport report = new OrphanFolderReport();
        if (!isStorageAccessReliable(mediaRoot)) return report;
        try {
            // 1. Movies: /sdcard/FishbowlMedia/Movies/<MovieTitle>
            File moviesDir = new File(mediaRoot, SUB_MOVIES);
            cleanMediaSubfoldersInternal(moviesDir, false, report, mediaRoot);

            // 2. TV Shows: /sdcard/FishbowlMedia/TV/<ShowTitle>/<Season>
            File tvDir = new File(mediaRoot, SUB_TV);
            cleanMediaSubfoldersInternal(tvDir, false, report, mediaRoot);

            // 3. Staging downloads: /sdcard/FishbowlMedia/Downloads/radarr & sonarr
            File radarrDir = new File(mediaRoot, SUB_DOWNLOADS_RADARR);
            cleanMediaSubfoldersInternal(radarrDir, false, report, mediaRoot);
            File sonarrDir = new File(mediaRoot, SUB_DOWNLOADS_SONARR);
            cleanMediaSubfoldersInternal(sonarrDir, false, report, mediaRoot);

            // 4. Music: /sdcard/FishbowlMedia/Music/<Artist>/<Album>
            File musicDir = new File(mediaRoot, SUB_MUSIC);
            cleanMediaSubfoldersInternal(musicDir, true, report, mediaRoot);

            // 5. Purge expired quarantined entries older than 7 days
            purgeExpiredQuarantine(mediaRoot, QUARANTINE_RETENTION_MS);
        } catch (Throwable t) {
            Log.w(TAG, "cleanupOrphanMediaFolders notice: " + t.getMessage());
        }
        return report;
    }

    public OrphanFolderReport cleanupOrphanMediaFolders() {
        OrphanFolderReport report = cleanupOrphanMediaFolders(getMediaRoot());
        // Also clean external USB drives if mounted
        try {
            List<StorageDriveHelper.DriveInfo> drives = StorageDriveHelper.getMountedDrives(appContext);
            if (drives != null) {
                for (StorageDriveHelper.DriveInfo drive : drives) {
                    if (drive != null && drive.isRemovable && drive.rootPath != null) {
                        File extRoot = new File(drive.rootPath);
                        if (isStorageAccessReliable(extRoot)) {
                            File extMovies = new File(extRoot, SUB_MOVIES);
                            cleanMediaSubfoldersInternal(extMovies, false, report, extRoot);
                            File extTv = new File(extRoot, SUB_TV);
                            cleanMediaSubfoldersInternal(extTv, false, report, extRoot);
                            purgeExpiredQuarantine(extRoot, QUARANTINE_RETENTION_MS);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return report;
    }

    /**
     * Tests whether legacy media folder exists and has files.
     */
    public boolean hasLegacyMedia() {
        File legacy = new File(LEGACY_MEDIA_ROOT);
        if (!legacy.exists() || !legacy.isDirectory()) return false;
        File[] files = legacy.listFiles();
        if (files == null || files.length == 0) return false;

        // Check if there are actual media files or non-empty subdirectories
        for (File f : files) {
            if (f.isFile() && f.length() > 0) return true;
            if (f.isDirectory()) {
                File[] subs = f.listFiles();
                if (subs != null && subs.length > 0) return true;
            }
        }
        return false;
    }

    public static class MigrationResult {
        public final boolean success;
        public final int filesMigrated;
        public final long bytesMigrated;
        public final String message;

        public MigrationResult(boolean success, int filesMigrated, long bytesMigrated, String message) {
            this.success = success;
            this.filesMigrated = filesMigrated;
            this.bytesMigrated = bytesMigrated;
            this.message = message;
        }
    }

    /**
     * Seamlessly migrates existing movies, TV, music, downloads, and torrents from
     * /data/data/com.fishbowl.app/files/home/FishbowlMedia/ to /storage/emulated/0/FishbowlMedia/.
     * Old files are ONLY removed after each file is verified with matching size.
     */
    public synchronized MigrationResult performLegacyMigration() {
        File legacyRoot = new File(LEGACY_MEDIA_ROOT);
        File targetRoot = getMediaRoot();

        if (!legacyRoot.exists() || !legacyRoot.isDirectory()) {
            return new MigrationResult(true, 0, 0, "No legacy media directory found.");
        }

        if (!targetRoot.exists() && !targetRoot.mkdirs()) {
            return new MigrationResult(false, 0, 0, "Failed to create target media directory: " + targetRoot.getAbsolutePath());
        }

        int migratedCount = 0;
        long totalBytes = 0;
        List<File> toDeleteAfterVerification = new ArrayList<>();

        try {
            // Traverse legacy directory recursively
            List<File> allFiles = new ArrayList<>();
            collectFilesRecursive(legacyRoot, allFiles);

            for (File src : allFiles) {
                // Compute relative path
                String relPath = src.getAbsolutePath().substring(legacyRoot.getAbsolutePath().length());
                if (relPath.startsWith("/")) relPath = relPath.substring(1);

                // Map legacy subfolders to target structure:
                // If in Downloads/radarr -> Downloads/radarr
                // If in Downloads/sonarr -> Downloads/sonarr
                // If in Downloads root -> Downloads/torrents
                File dst;
                if (relPath.startsWith("Downloads/") && !relPath.startsWith("Downloads/radarr/")
                        && !relPath.startsWith("Downloads/sonarr/") && !relPath.startsWith("Downloads/torrents/")) {
                    String sub = relPath.substring("Downloads/".length());
                    dst = new File(targetRoot, "Downloads/torrents/" + sub);
                } else {
                    dst = new File(targetRoot, relPath);
                }

                File dstParent = dst.getParentFile();
                if (dstParent != null && !dstParent.exists()) {
                    dstParent.mkdirs();
                }

                boolean fileOk = false;
                if (dst.exists() && dst.length() == src.length()) {
                    // Already copied and verified
                    fileOk = true;
                } else {
                    Log.i(TAG, "Migrating file: " + src.getName() + " (" + (src.length() / (1024 * 1024)) + " MB)");
                    if (copyFileWithChannel(src, dst)) {
                        if (dst.exists() && dst.length() == src.length()) {
                            fileOk = true;
                            migratedCount++;
                            totalBytes += src.length();
                        } else {
                            Log.e(TAG, "Verification failed for migrated file: " + dst.getAbsolutePath());
                        }
                    }
                }

                if (fileOk) {
                    toDeleteAfterVerification.add(src);
                }
            }

            // Only delete verified files from old location
            for (File oldFile : toDeleteAfterVerification) {
                try {
                    oldFile.delete();
                } catch (Throwable ignored) {}
            }

            // Clean up empty directories in legacy root
            cleanEmptyDirsRecursive(legacyRoot);

            prefs.edit().putBoolean(PREF_MIGRATION_DONE, true).apply();
            String msg = "Successfully migrated " + migratedCount + " file(s) (" + (totalBytes / (1024 * 1024)) + " MB) to " + targetRoot.getAbsolutePath();
            Log.i(TAG, msg);
            return new MigrationResult(true, migratedCount, totalBytes, msg);

        } catch (Throwable t) {
            Log.e(TAG, "Migration encountered an error: " + t.getMessage(), t);
            return new MigrationResult(false, migratedCount, totalBytes, "Migration error: " + t.getMessage());
        }
    }

    private void collectFilesRecursive(File dir, List<File> list) {
        if (dir == null || !dir.exists()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile()) {
                list.add(f);
            } else if (f.isDirectory()) {
                collectFilesRecursive(f, list);
            }
        }
    }

    public void cleanEmptyDirsRecursive(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    cleanEmptyDirsRecursive(f);
                }
            }
        }
        File[] remaining = dir.listFiles();
        if (remaining != null && remaining.length == 0) {
            String path = dir.getAbsolutePath();
            if (!path.equals(LEGACY_MEDIA_ROOT) &&
                    !path.equals(getMediaRoot().getAbsolutePath()) &&
                    !path.equals(getDownloadsDir().getAbsolutePath()) &&
                    !path.equals(getMoviesDir().getAbsolutePath()) &&
                    !path.equals(getTvDir().getAbsolutePath()) &&
                    !path.equals(getMusicDir().getAbsolutePath())) {
                dir.delete();
            }
        }
    }

    private boolean copyFileWithChannel(File src, File dst) {
        try (FileChannel in = new FileInputStream(src).getChannel();
             FileChannel out = new FileOutputStream(dst).getChannel()) {
            long size = in.size();
            long transferred = 0;
            while (transferred < size) {
                long chunk = in.transferTo(transferred, size - transferred, out);
                if (chunk <= 0) break;
                transferred += chunk;
            }
            return transferred == size;
        } catch (IOException e) {
            Log.e(TAG, "copyFileWithChannel failed: " + e.getMessage());
            return false;
        }
    }

    // =========================================================================
    // STAGING PATH & CONTENT INTEGRITY HELPERS
    // =========================================================================

    public boolean isFileInStagingDirectory(File file) {
        return isPathInStagingRoots(file, getMediaRoot());
    }

    public static boolean isPathInStagingRoots(File file, File mediaRoot) {
        if (file == null || mediaRoot == null) return false;
        try {
            String targetPath = file.getCanonicalPath();
            File[] approvedRoots = new File[]{
                    new File(mediaRoot, SUB_DOWNLOADS_RADARR).getCanonicalFile(),
                    new File(mediaRoot, SUB_DOWNLOADS_SONARR).getCanonicalFile(),
                    new File(mediaRoot, SUB_DOWNLOADS_TORRENTS).getCanonicalFile(),
                    new File(mediaRoot, SUB_DOWNLOADS).getCanonicalFile()
            };
            for (File root : approvedRoots) {
                String rootPath = root.getCanonicalPath();
                if (targetPath.equals(rootPath) || targetPath.startsWith(rootPath + File.separator)) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            Log.w(TAG, "Failed to resolve canonical path for staging check: " + file.getAbsolutePath(), e);
            return false;
        }
    }

    public static boolean verifyFileContentMatch(File src, File dst) {
        if (src == null || dst == null) return false;
        if (!src.exists() || !dst.exists() || !src.isFile() || !dst.isFile()) return false;
        long srcLen = src.length();
        long dstLen = dst.length();
        if (srcLen <= 0 || dstLen <= 0 || srcLen != dstLen) return false;

        try {
            // Source and destination must never be the same canonical file
            if (src.getCanonicalFile().equals(dst.getCanonicalFile())) {
                Log.w(TAG, "verifyFileContentMatch: Source and destination resolve to identical canonical file!");
                return false;
            }
        } catch (IOException e) {
            Log.e(TAG, "verifyFileContentMatch canonical check error: " + e.getMessage());
            return false;
        }

        // Stream SHA-256 with 64KB buffer without loading large media into memory
        try {
            java.security.MessageDigest mdSrc = java.security.MessageDigest.getInstance("SHA-256");
            java.security.MessageDigest mdDst = java.security.MessageDigest.getInstance("SHA-256");
            byte[] bufSrc = new byte[65536];
            byte[] bufDst = new byte[65536];
            try (InputStream inSrc = new java.io.BufferedInputStream(new FileInputStream(src));
                 InputStream inDst = new java.io.BufferedInputStream(new FileInputStream(dst))) {
                int readSrc;
                while ((readSrc = inSrc.read(bufSrc)) > 0) {
                    int readDst = inDst.read(bufDst, 0, readSrc);
                    if (readDst != readSrc) return false;
                    mdSrc.update(bufSrc, 0, readSrc);
                    mdDst.update(bufDst, 0, readDst);
                }
            }
            return java.security.MessageDigest.isEqual(mdSrc.digest(), mdDst.digest());
        } catch (Throwable t) {
            Log.e(TAG, "verifyFileContentMatch calculation error: " + t.getMessage(), t);
            return false;
        }
    }

    private static final Set<String> MEDIA_EXTENSIONS = new HashSet<>(Arrays.asList(
            ".mp4", ".mkv", ".avi", ".mov", ".wmv", ".webm", ".flv", ".m4v",
            ".ts", ".m2ts", ".vob", ".iso", ".mp3", ".flac", ".m4a", ".aac",
            ".ogg", ".wav", ".opus", ".strm"
    ));

    private static final Set<String> IN_PROGRESS_OR_ARCHIVE_EXTENSIONS = new HashSet<>(Arrays.asList(
            ".part", ".aria2", ".tmp", ".crdownload", ".download", ".torrent",
            ".rar", ".zip", ".7z", ".tar", ".gz", ".xz", ".bz2", ".r00", ".r01"
    ));

    public boolean containsMediaFiles(File dir) {
        return dirContainsMediaFiles(dir);
    }

    public static boolean dirContainsMediaFiles(File dir) {
        if (dir == null || com.fishbowl.app.ui.StorageScreen.isSymbolicLink(dir)
                || !dir.exists() || !dir.isDirectory()) return false;
        File[] files = dir.listFiles();
        if (files == null) return false;
        for (File f : files) {
            if (com.fishbowl.app.ui.StorageScreen.isSymbolicLink(f)) continue;
            if (f.isDirectory()) {
                if (dirContainsMediaFiles(f)) return true;
            } else if (f.isFile()) {
                String name = f.getName().toLowerCase(Locale.US);
                for (String ext : MEDIA_EXTENSIONS) {
                    if (name.endsWith(ext)) return true;
                }
                for (String ext : IN_PROGRESS_OR_ARCHIVE_EXTENSIONS) {
                    if (name.endsWith(ext)) return true;
                }
            }
        }
        return false;
    }

    // =========================================================================
    // STORAGE BREAKDOWN & USAGE CALCULATION
    // =========================================================================

    public static class StorageSizeBreakdown {
        public final long moviesBytes;
        public final long tvBytes;
        public final long downloadsBytes;
        public final long musicBytes;
        public final long booksBytes;
        public final long otherBytes;
        public final long totalLogicalBytes;
        public final long totalPhysicalBytes;
        public final Map<String, Long> directorySizes;

        public StorageSizeBreakdown(long moviesBytes, long tvBytes, long downloadsBytes,
                                    long musicBytes, long booksBytes, long otherBytes,
                                    long totalLogicalBytes, long totalPhysicalBytes,
                                    Map<String, Long> directorySizes) {
            this.moviesBytes = moviesBytes;
            this.tvBytes = tvBytes;
            this.downloadsBytes = downloadsBytes;
            this.musicBytes = musicBytes;
            this.booksBytes = booksBytes;
            this.otherBytes = otherBytes;
            this.totalLogicalBytes = totalLogicalBytes;
            this.totalPhysicalBytes = totalPhysicalBytes;
            this.directorySizes = directorySizes;
        }
    }

    public StorageSizeBreakdown calculateStorageBreakdown() {
        Map<String, Long> sizes = new LinkedHashMap<>();
        long movies = calculateDirLogicalSize(getMoviesDir());
        long tv = calculateDirLogicalSize(getTvDir());
        long downloads = calculateDirLogicalSize(getDownloadsDir());
        long music = calculateDirLogicalSize(getMusicDir());
        long books = calculateDirLogicalSize(getBooksDir());
        long other = calculateDirLogicalSize(getOtherDir());

        sizes.put("Movies", movies);
        sizes.put("TV", tv);
        sizes.put("Downloads", downloads);
        sizes.put("Music", music);
        sizes.put("Books", books);
        sizes.put("Other", other);

        long logical = movies + tv + downloads + music + books + other;
        long physical = calculatePhysicalSizeDeduplicated(getMediaRoot());

        return new StorageSizeBreakdown(movies, tv, downloads, music, books, other, logical, physical, sizes);
    }

    private long calculateDirLogicalSize(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return 0;
        List<File> files = new ArrayList<>();
        collectFilesRecursive(dir, files);
        long sum = 0;
        for (File f : files) sum += f.length();
        return sum;
    }

    private long calculatePhysicalSizeDeduplicated(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return 0;
        List<File> files = new ArrayList<>();
        collectFilesRecursive(dir, files);
        Set<String> seenInodes = new HashSet<>();
        long physicalSum = 0;

        for (File f : files) {
            try {
                StructStat stat = Os.stat(f.getAbsolutePath());
                String key = stat.st_dev + ":" + stat.st_ino;
                if (seenInodes.add(key)) {
                    physicalSum += stat.st_size;
                }
            } catch (Throwable t) {
                physicalSum += f.length();
            }
        }
        return physicalSum;
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    public static class StorageDiagnosticResult {
        public final String mediaRoot;
        public final boolean rootExists;
        public final boolean rootReadable;
        public final boolean rootWritable;
        public final Map<String, Boolean> directoryStatus;
        public final boolean transmissionAccess;
        public final boolean radarrAccess;
        public final boolean sonarrAccess;
        public final boolean jellyfinAccess;
        public final String summary;

        // Extended diagnostic properties (v1.4.8-beta.1)
        public final boolean hardlinkSupported;
        public final String hardlinkReason;
        public final boolean sameFilesystem;
        public final Map<String, Long> directorySizes;
        public final long totalLogicalBytes;
        public final long totalPhysicalBytes;
        public final long potentialSavingsBytes;

        public StorageDiagnosticResult(String mediaRoot, boolean rootExists, boolean rootReadable,
                                       boolean rootWritable, Map<String, Boolean> directoryStatus,
                                       boolean transmissionAccess, boolean radarrAccess,
                                       boolean sonarrAccess, boolean jellyfinAccess, String summary) {
            this(mediaRoot, rootExists, rootReadable, rootWritable, directoryStatus,
                    transmissionAccess, radarrAccess, sonarrAccess, jellyfinAccess, summary,
                    false, "Not probed", true, Collections.emptyMap(), 0, 0, 0);
        }

        public StorageDiagnosticResult(String mediaRoot, boolean rootExists, boolean rootReadable,
                                       boolean rootWritable, Map<String, Boolean> directoryStatus,
                                       boolean transmissionAccess, boolean radarrAccess,
                                       boolean sonarrAccess, boolean jellyfinAccess, String summary,
                                       boolean hardlinkSupported, String hardlinkReason, boolean sameFilesystem,
                                       Map<String, Long> directorySizes, long totalLogicalBytes,
                                       long totalPhysicalBytes, long potentialSavingsBytes) {
            this.mediaRoot = mediaRoot;
            this.rootExists = rootExists;
            this.rootReadable = rootReadable;
            this.rootWritable = rootWritable;
            this.directoryStatus = directoryStatus;
            this.transmissionAccess = transmissionAccess;
            this.radarrAccess = radarrAccess;
            this.sonarrAccess = sonarrAccess;
            this.jellyfinAccess = jellyfinAccess;
            this.summary = summary;
            this.hardlinkSupported = hardlinkSupported;
            this.hardlinkReason = hardlinkReason;
            this.sameFilesystem = sameFilesystem;
            this.directorySizes = directorySizes;
            this.totalLogicalBytes = totalLogicalBytes;
            this.totalPhysicalBytes = totalPhysicalBytes;
            this.potentialSavingsBytes = potentialSavingsBytes;
        }
    }

    /**
     * Executes non-mutating Jellyfin storage diagnostics without creating startup probe files.
     */
    public StorageDiagnosticResult runDiagnostics() {
        File root = getMediaRoot();
        boolean rExists = root.exists() && root.isDirectory();
        boolean rReadable = rExists && root.canRead();
        boolean rWritable = rExists && root.canWrite();

        Map<String, Boolean> dirStatus = new LinkedHashMap<>();
        for (String sub : REQUIRED_SUBDIRECTORIES) {
            File d = new File(root, sub);
            boolean ok = d.exists() && d.isDirectory() && d.canRead() && d.canWrite();
            dirStatus.put(sub, ok);
        }

        File moviesDir = new File(root, SUB_MOVIES);
        File tvDir = new File(root, SUB_TV);
        File musicDir = new File(root, SUB_MUSIC);
        boolean jfOk = moviesDir.exists() && tvDir.exists() && musicDir.exists() && moviesDir.canRead();

        StorageSizeBreakdown breakdown = calculateStorageBreakdown();

        StringBuilder sb = new StringBuilder();
        sb.append("MEDIA STORAGE\n\n");
        sb.append("Root: ").append(root.getAbsolutePath()).append("\n\n");
        sb.append("Status:\n");
        sb.append(rExists ? "  [OK] Exists\n" : "  [FAIL] Exists (Missing)\n");
        sb.append(rReadable ? "  [OK] Readable\n" : "  [FAIL] Readable (Permission denied)\n");
        sb.append(rWritable ? "  [OK] Writable\n\n" : "  [FAIL] Writable (Permission denied)\n\n");
        sb.append("Jellyfin Access: ").append(jfOk ? "[OK]\n" : "[CHECK PERMISSIONS]\n");

        return new StorageDiagnosticResult(
                root.getAbsolutePath(),
                rExists,
                rReadable,
                rWritable,
                dirStatus,
                false,
                false,
                false,
                jfOk,
                sb.toString(),
                false,
                "Disabled",
                true,
                breakdown.directorySizes,
                breakdown.totalLogicalBytes,
                breakdown.totalPhysicalBytes,
                0L
        );
    }

    // =========================================================================
    // EXTERNAL STORAGE DETECTION & ANTI-CORRUPTION SAFEGUARDS
    // =========================================================================

    /**
     * Retrieves all detected external (removable/OTG/SD) storage drives that are currently mounted.
     * Returns an empty list if no external drives are connected.
     */
    public static List<StorageDriveHelper.DriveInfo> getConnectedExternalDrives(Context context) {
        List<StorageDriveHelper.DriveInfo> externalList = new ArrayList<>();
        if (context == null) return externalList;
        try {
            List<StorageDriveHelper.DriveInfo> allDrives = StorageDriveHelper.getMountedDrives(context);
            if (allDrives != null) {
                for (StorageDriveHelper.DriveInfo drive : allDrives) {
                    if (drive == null) continue;
                    // Filter: must be non-primary (removable SD card or USB OTG) and currently mounted
                    if (!drive.isPrimary && (drive.isRemovable || !drive.rootPath.startsWith("/storage/emulated/"))) {
                        if (Environment.MEDIA_MOUNTED.equalsIgnoreCase(drive.state) ||
                                Environment.MEDIA_MOUNTED_READ_ONLY.equalsIgnoreCase(drive.state) ||
                                "mounted".equalsIgnoreCase(drive.state)) {
                            externalList.add(drive);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to query connected external storage: " + t.getMessage());
        }
        return externalList;
    }

    /**
     * Checks if a given path resides on a removable external drive.
     */
    public static boolean isPathOnExternalStorage(String path) {
        if (path == null) return false;
        String normalized = StorageDriveHelper.normalizeStoragePath(path);
        return normalized.startsWith("/storage/") && !normalized.startsWith("/storage/emulated/");
    }

    /**
     * Flushes modified file descriptors and directories to flash storage via POSIX fsync()
     * instead of invoking a shell sync process.
     */
    public static boolean flushAndSyncStorage() {
        try {
            File filesDir = AppPaths.getFilesDir();
            File defaultMedia = new File(DEFAULT_MEDIA_ROOT);
            boolean ok = StorageHealthChecker.fsyncDirectories(
                    filesDir,
                    new File(AppPaths.getJellyfinDataDir(), "data"),
                    AppPaths.getJellyfinConfigDir(),
                    defaultMedia,
                    new File(defaultMedia, SUB_BACKUPS),
                    new File(defaultMedia, SUB_DATA)
            );
            Log.i(TAG, "Storage directory fsync completed (synced=" + ok + ")");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Storage fsync notice: " + t.getMessage());
            return false;
        }
    }

    private static final Object sStorageLock = new Object();

    /**
     * Idempotently recovers an atomic file if a previous write operation was interrupted by an
     * OS process termination or system power loss.
     *
     * <p>Recovery Rules:
     * 1. If both destination and backup exist: The crash occurred after the temporary file was successfully
     *    promoted to destination, but before the backup was deleted. The destination contains the complete
     *    new content, so the obsolete backup is deleted.
     * 2. If destination is missing and backup exists: The crash occurred while the original destination
     *    was backed up prior to temporary promotion. The backup contains the last valid content, so it
     *    is immediately restored to destination.
     * 3. Any abandoned unpromoted temporary file (.tmp) is safely removed.
     *
     * @param destFile Target file to check and recover.
     * @return true if destination file exists and is in a verified consistent state.
     */
    public static boolean recoverAtomicFile(File destFile) {
        if (destFile == null) return false;
        synchronized (sStorageLock) {
            File parent = destFile.getParentFile();
            if (parent == null) {
                parent = destFile.getAbsoluteFile().getParentFile();
            }
            File backupFile = new File(destFile.getPath() + ".bak");
            File hiddenBackupFile = new File(parent, "." + destFile.getName() + ".bak");
            File activeBackup = backupFile.exists() ? backupFile : (hiddenBackupFile.exists() ? hiddenBackupFile : null);

            if (activeBackup != null && activeBackup.exists()) {
                if (destFile.exists() && (destFile.length() > 0 || activeBackup.length() == 0)) {
                    // Scenario B: Temporary file was already promoted to destFile; destFile is valid with data.
                    // The backup is obsolete and safe to delete.
                    Log.i(TAG, "recoverAtomicFile: Destination exists with valid data; clearing obsolete backup: " + activeBackup.getName());
                    deleteSilently(activeBackup);
                } else {
                    // Scenario A: Crash occurred after original was renamed to backup,
                    // or destination exists but was truncated/left at 0-bytes during an interrupted write.
                    // Restore backup to destination immediately!
                    Log.w(TAG, "recoverAtomicFile: Destination missing or 0-bytes; restoring last valid state from backup: " + activeBackup.getName());
                    deleteSilently(destFile);
                    boolean restored = activeBackup.renameTo(destFile);
                    if (!restored) {
                        Log.e(TAG, "recoverAtomicFile CRITICAL: Failed to rename backup to destination: " + destFile.getAbsolutePath());
                        return false;
                    }
                }
            }

            // Remove any abandoned unpromoted temporary files for this destination
            File tmpFile = new File(destFile.getPath() + ".tmp");
            if (tmpFile.exists()) {
                deleteSilently(tmpFile);
            }
            File hiddenTmp = new File(parent, "." + destFile.getName() + ".tmp");
            if (hiddenTmp.exists()) {
                deleteSilently(hiddenTmp);
            }

            return destFile.exists();
        }
    }

    /**
     * Writes binary data atomically to disk with explicit sync to prevent file or directory corruption.
     *
     * <p>Strategy:
     * 1. Validates destination and creates parent directory if absent.
     * 2. Synchronizes on {@code sStorageLock} and reconciles any previous crash state via {@link #recoverAtomicFile(File)}.
     * 3. Writes data into a temporary file in the destination directory and commits via {@code FileDescriptor.sync()}.
     * 4. Attempts atomic POSIX replacement via {@link java.nio.file.Files#move(java.nio.file.Path, java.nio.file.Path, java.nio.file.CopyOption...)}
     *    with {@link java.nio.file.StandardCopyOption#ATOMIC_MOVE} and {@link java.nio.file.StandardCopyOption#REPLACE_EXISTING}.
     * 5. If atomic move is unsupported (e.g. cross-volume or FAT external storage), executes a deterministic crash-safe
     *    backup protocol:
     *    - Renames destination to deterministic backup (destFile + ".bak").
     *    - Promotes temporary file to destination.
     *    - If promotion succeeds, deletes the backup file.
     *    - If promotion fails, immediately restores the backup file back to destination.
     * 6. Cleans up temporary files without touching valid backups.
     *
     * @param destFile Target destination file.
     * @param data     Bytes to write.
     * @return true if write and atomic/safe replacement succeeded; false otherwise.
     */
    public static boolean safeAtomicWrite(File destFile, byte[] data) {
        if (destFile == null || data == null) return false;

        File parent = destFile.getParentFile();
        if (parent == null) {
            parent = destFile.getAbsoluteFile().getParentFile();
        }
        if (parent != null && !parent.exists()) {
            if (!parent.mkdirs() && !parent.exists()) {
                Log.e(TAG, "safeAtomicWrite: Failed to create parent directories: " + parent.getAbsolutePath());
                return false;
            }
        }
        if (parent != null && (!parent.isDirectory() || !parent.canWrite())) {
            Log.e(TAG, "safeAtomicWrite: Parent directory not writable: " + parent.getAbsolutePath());
            return false;
        }

        synchronized (sStorageLock) {
            // Check available storage to prevent incomplete writes on low memory
            long requiredSpace = (data != null ? data.length : 0) + 1048576L; // payload + 1MB safety buffer
            if (parent != null && parent.getUsableSpace() > 0 && parent.getUsableSpace() < requiredSpace) {
                Log.e(TAG, "safeAtomicWrite: Insufficient storage space in " + parent.getAbsolutePath()
                        + " (available: " + parent.getUsableSpace() + ", required: " + requiredSpace + ")");
                return false;
            }

            // Step 1: Reconcile any prior crashed state for this destination first
            recoverAtomicFile(destFile);

            // Clean up old abandoned scratch .tmp files (NEVER delete .bak files here!)
            cleanupStaleTempFiles(parent, destFile.getName());

            File backupFile = new File(destFile.getPath() + ".bak");
            File tmpFile = new File(destFile.getPath() + ".tmp");

            // Ensure no leftover tmp file from immediate prior failed write
            deleteSilently(tmpFile);

            // Step 2: Write all bytes to temporary file
            FileOutputStream fos = null;
            boolean writeComplete = false;
            try {
                fos = new FileOutputStream(tmpFile);
                fos.write(data);
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable syncErr) {
                    Log.d(TAG, "safeAtomicWrite: sync() non-fatal notice: " + syncErr.getMessage());
                }
                fos.close();
                fos = null;
                writeComplete = true;
            } catch (Throwable t) {
                Log.e(TAG, "safeAtomicWrite error for " + destFile.getAbsolutePath() + ": " + t.getMessage(), t);
                if (fos != null) {
                    try { fos.close(); } catch (Throwable ignored) {}
                }
                deleteSilently(tmpFile);
                return false;
            }

            // Step 3: Promote temporary file to destination
            // Strategy A: Modern Android NIO Atomic Move with atomic replace
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    Files.move(tmpFile.toPath(), destFile.toPath(),
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                    deleteSilently(backupFile);
                    syncParentDirectory(parent);
                    return true;
                } catch (AtomicMoveNotSupportedException e) {
                    Log.d(TAG, "safeAtomicWrite: Filesystem does not support ATOMIC_MOVE, using crash-safe backup swap: " + e.getMessage());
                } catch (Throwable nioErr) {
                    Log.d(TAG, "safeAtomicWrite: NIO move attempt threw (" + nioErr.getMessage() + "), falling back to safe swap");
                }
            }

            // Strategy B: If destination does not exist yet, direct rename is atomic on POSIX
            if (!destFile.exists()) {
                if (tmpFile.renameTo(destFile)) {
                    syncParentDirectory(parent);
                    return true;
                }
            }

            // Strategy C: Deterministic Crash-Safe Backup Protocol
            // 1. Move existing destination to deterministic backup
            if (destFile.exists()) {
                if (!destFile.renameTo(backupFile)) {
                    Log.w(TAG, "safeAtomicWrite: Could not rename existing destination to backup file. Aborting replace to preserve data.");
                    deleteSilently(tmpFile);
                    return false;
                }
            }

            // 2. Rename temporary file to destination
            boolean replaced = tmpFile.renameTo(destFile);
            if (replaced) {
                // Success: delete backup file
                deleteSilently(backupFile);
                syncParentDirectory(parent);
                return true;
            } else {
                // Failure: restore original destination from backup immediately
                Log.e(TAG, "safeAtomicWrite: Failed to rename tmp to destination. Restoring original file.");
                if (backupFile.exists()) {
                    if (!backupFile.renameTo(destFile)) {
                        Log.e(TAG, "safeAtomicWrite CRITICAL: Failed to restore destination from backup: " + backupFile.getAbsolutePath());
                    }
                }
                deleteSilently(tmpFile);
                return false;
            }
        }
    }

    private static void deleteSilently(File f) {
        if (f != null && f.exists()) {
            try { f.delete(); } catch (Throwable ignored) {}
        }
    }

    private static void syncParentDirectory(File parentDir) {
        if (parentDir == null || !parentDir.exists() || !parentDir.isDirectory()) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                java.io.FileDescriptor fd = Os.open(parentDir.getAbsolutePath(), OsConstants.O_RDONLY, 0);
                try {
                    Os.fsync(fd);
                } finally {
                    Os.close(fd);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void cleanupStaleTempFiles(File parentDir, String baseName) {
        if (parentDir == null || !parentDir.exists() || !parentDir.isDirectory()) return;
        try {
            File[] files = parentDir.listFiles((dir, name) ->
                    (name.startsWith("." + baseName + ".fb_tmp_") ||
                     name.startsWith(baseName + ".fb_tmp_") ||
                     name.equals(baseName + ".tmp") ||
                     name.equals("." + baseName + ".tmp")) &&
                    !name.endsWith(".bak") // CRITICAL: NEVER delete .bak files in temp cleanup!
            );
            if (files != null) {
                long now = System.currentTimeMillis();
                for (File f : files) {
                    // Stale if older than 1 hour (3600000 ms)
                    if (now - f.lastModified() > 3600000) {
                        deleteSilently(f);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }
}
