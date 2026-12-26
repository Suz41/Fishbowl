package com.fishbowl.app.backup

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.fishbowl.app.BackupRestoreManager
import com.fishbowl.app.MediaStorageManager
import com.fishbowl.app.StorageDriveHelper
import com.fishbowl.app.core.AppPaths
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Discovers, inspects, and ranks recoverable Fishbowl backups and external database snapshots
 * across local folders, removable storage drives, and configured SAF directories.
 */
object BackupDiscovery {
    private const val TAG = "BackupDiscovery"
    private const val MAX_META_BYTES = 2 * 1024 * 1024

    data class DbCandidate(
        val file: File,
        val timestampMs: Long,
        val isConfigured: Boolean,
        val label: String
    )

    data class DiscoveryResult(
        val localDataConfigured: Boolean,
        val localDbTimestampMs: Long,
        val archives: List<BackupInspection>,
        val newestValidArchive: BackupInspection?,
        val standaloneDbCandidates: List<DbCandidate>
    ) {
        val hasRecoverableData: Boolean
            get() = newestValidArchive != null || standaloneDbCandidates.isNotEmpty()
    }

    @JvmStatic
    fun inspectZipFile(zipFile: File): BackupInspection {
        if (!zipFile.isFile || zipFile.length() < 22) {
            return BackupInspection(
                name = zipFile.name,
                sizeBytes = zipFile.length(),
                createdAtMs = zipFile.lastModified(),
                formatVersion = 0,
                appVersion = "Unknown",
                includedParts = emptyList(),
                itemsCount = 0,
                isValid = false,
                validationMessage = "Incomplete or unreadable archive",
                file = zipFile,
                contentUri = null,
                isSafSource = false
            )
        }
        return try {
            FileInputStream(zipFile).use { fis ->
                inspectZipStream(
                    rawStream = fis,
                    name = zipFile.name,
                    sizeBytes = zipFile.length(),
                    fallbackTimeMs = zipFile.lastModified(),
                    file = zipFile,
                    contentUri = null,
                    isSafSource = false
                )
            }
        } catch (t: Throwable) {
            BackupInspection(
                name = zipFile.name,
                sizeBytes = zipFile.length(),
                createdAtMs = zipFile.lastModified(),
                formatVersion = 0,
                appVersion = "Unknown",
                includedParts = emptyList(),
                itemsCount = 0,
                isValid = false,
                validationMessage = t.message ?: "Archive verification failed",
                file = zipFile,
                contentUri = null,
                isSafSource = false
            )
        }
    }

    @JvmStatic
    fun inspectUri(context: Context, uri: Uri): BackupInspection {
        val doc = DocumentFile.fromSingleUri(context, uri)
        val name = doc?.name ?: uri.lastPathSegment ?: "Selected Backup.zip"
        val size = doc?.length() ?: 0L
        val mtime = doc?.lastModified() ?: 0L
        return try {
            val stream = context.contentResolver.openInputStream(uri)
                ?: return invalidInspection(name, size, mtime, null, uri, true, "Cannot open backup URI stream")
            stream.use { input ->
                inspectZipStream(input, name, size, mtime, null, uri, true)
            }
        } catch (t: Throwable) {
            invalidInspection(name, size, mtime, null, uri, true, t.message ?: "Unreadable SAF archive")
        }
    }

    @JvmStatic
    fun inspectZipStream(
        rawStream: InputStream,
        name: String,
        sizeBytes: Long,
        fallbackTimeMs: Long,
        file: File?,
        contentUri: Uri?,
        isSafSource: Boolean
    ): BackupInspection {
        var metaJsonText: String? = null
        val entryNames = LinkedHashSet<String>()
        val buf = ByteArray(8192)

        ZipInputStream(BufferedInputStream(rawStream, 32768)).use { zis ->
            var entryCount = 0
            var drainedBytes = 0L
            val maxEntries = 20_000
            val maxDrainedBytes = 512L * 1024L * 1024L
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > maxEntries) {
                    return invalidInspection(
                        name, sizeBytes, fallbackTimeMs, file, contentUri, isSafSource,
                        "Archive exceeds maximum entry count"
                    )
                }
                val entryName = entry.name.orEmpty()
                if (entryName.startsWith("/") || entryName.startsWith("\\") || entryName.contains("..")) {
                    return invalidInspection(
                        name, sizeBytes, fallbackTimeMs, file, contentUri, isSafSource,
                        "Unsafe path entry: $entryName"
                    )
                }
                entryNames.add(entryName)
                if (BackupRestoreManager.META_FILENAME == entryName) {
                    val baos = ByteArrayOutputStream()
                    while (true) {
                        val read = zis.read(buf)
                        if (read <= 0) break
                        if (baos.size() + read > MAX_META_BYTES) {
                            return invalidInspection(
                                name, sizeBytes, fallbackTimeMs, file, contentUri, isSafSource,
                                "Manifest exceeds maximum size"
                            )
                        }
                        baos.write(buf, 0, read)
                    }
                    metaJsonText = String(baos.toByteArray(), StandardCharsets.UTF_8)
                } else if (!entry.isDirectory) {
                    while (true) {
                        val read = zis.read(buf)
                        if (read <= 0) break
                        drainedBytes += read
                        if (drainedBytes > maxDrainedBytes) {
                            return invalidInspection(
                                name, sizeBytes, fallbackTimeMs, file, contentUri, isSafSource,
                                "Archive exceeds safe uncompressed size limit"
                            )
                        }
                    }
                }
                zis.closeEntry()
            }
        }

        val rawMeta = metaJsonText
            ?: return invalidInspection(
                name, sizeBytes, fallbackTimeMs, file, contentUri, isSafSource,
                "Missing ${BackupRestoreManager.META_FILENAME}"
            )

        return try {
            val meta = JSONObject(rawMeta)
            val app = meta.optString("app", "")
            if (!"FishBowl".equals(app, ignoreCase = true)) {
                return invalidInspection(
                    name, sizeBytes, fallbackTimeMs, file, contentUri, isSafSource,
                    "Not a FishBowl backup archive"
                )
            }
            val fmtVer = meta.optInt("formatVersion", 0)
            if (fmtVer !in 1..BackupRestoreManager.CURRENT_FORMAT_VERSION) {
                return BackupInspection(
                    name = name,
                    sizeBytes = sizeBytes,
                    createdAtMs = meta.optLong("timestamp", fallbackTimeMs).let { if (it > 0) it else fallbackTimeMs },
                    formatVersion = fmtVer,
                    appVersion = meta.optString("version", "Unknown"),
                    includedParts = parseParts(meta, entryNames),
                    itemsCount = meta.optInt("itemsCount", 0),
                    isValid = false,
                    validationMessage = if (fmtVer > BackupRestoreManager.CURRENT_FORMAT_VERSION) {
                        "Incompatible newer format v$fmtVer"
                    } else {
                        "Invalid manifest format version"
                    },
                    file = file,
                    contentUri = contentUri,
                    isSafSource = isSafSource
                )
            }

            val itemsArr = meta.optJSONArray("items")
            if (itemsArr != null) {
                for (i in 0 until itemsArr.length()) {
                    val path = itemsArr.optJSONObject(i)?.optString("path", "").orEmpty()
                    if (path.isNotEmpty() && !entryNames.contains(path)) {
                        return invalidInspection(
                            name, sizeBytes, fallbackTimeMs, file, contentUri, isSafSource,
                            "Incomplete archive: missing $path"
                        )
                    }
                }
            }

            val createdAt = meta.optLong("timestamp", fallbackTimeMs).let { if (it > 0) it else fallbackTimeMs }
            val parts = parseParts(meta, entryNames)
            val count = meta.optInt("itemsCount", itemsArr?.length() ?: entryNames.size - 1)
            BackupInspection(
                name = name,
                sizeBytes = sizeBytes,
                createdAtMs = createdAt,
                formatVersion = fmtVer,
                appVersion = meta.optString("version", "1.4.x"),
                includedParts = parts,
                itemsCount = count,
                isValid = true,
                validationMessage = "Verified v$fmtVer",
                file = file,
                contentUri = contentUri,
                isSafSource = isSafSource
            )
        } catch (t: Throwable) {
            invalidInspection(
                name, sizeBytes, fallbackTimeMs, file, contentUri, isSafSource,
                "Corrupt backup manifest JSON"
            )
        }
    }

    @JvmStatic
    fun discoverRecoverableBackups(context: Context): DiscoveryResult {
        val appContext = context.applicationContext
        val liveDb = AppPaths.jellyfinDbFile
        val localConfigured = BackupRestoreManager.isConfiguredJellyfinDatabase(liveDb)
        val localTimestamp = if (liveDb.isFile) liveDb.lastModified() else 0L

        val inspections = ArrayList<BackupInspection>()
        val seenKeys = HashSet<String>()

        for (dir in collectCandidateBackupDirs(appContext)) {
            if (!dir.exists() || !dir.isDirectory || !dir.canRead()) continue
            val zips = dir.listFiles { _, name ->
                name != null &&
                    name.lowercase(Locale.ROOT).endsWith(".zip") &&
                    !name.lowercase(Locale.ROOT).endsWith(".tmp.zip")
            } ?: continue
            for (zip in zips) {
                val key = runCatching { zip.canonicalPath }.getOrDefault(zip.absolutePath)
                if (seenKeys.add(key)) {
                    inspections.add(inspectZipFile(zip))
                }
            }
        }

        // Also inspect any readable persisted SAF tree configured for backups
        val treeUri = BackupPreferences.getDestinationTreeUri(appContext)
        if (treeUri != null) {
            runCatching {
                val tree = DocumentFile.fromTreeUri(appContext, treeUri)
                if (tree != null && tree.exists() && tree.isDirectory) {
                    for (doc in tree.listFiles()) {
                        val docName = doc.name ?: continue
                        val lower = docName.lowercase(Locale.ROOT)
                        if (doc.isFile && lower.endsWith(".zip") && !lower.endsWith(".tmp.zip")) {
                            val key = "saf:${doc.uri}"
                            if (seenKeys.add(key)) {
                                inspections.add(inspectUri(appContext, doc.uri))
                            }
                        }
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "Unable to scan SAF backup folder: ${err.message}")
            }
        }

        inspections.sortWith(
            compareByDescending<BackupInspection> { it.isCompatible }
                .thenByDescending { it.createdAtMs }
                .thenByDescending { it.sizeBytes }
        )

        val newestValid = inspections.firstOrNull { it.isCompatible }
        val dbCandidates = collectStandaloneDbCandidates(appContext)

        return DiscoveryResult(
            localDataConfigured = localConfigured,
            localDbTimestampMs = localTimestamp,
            archives = inspections,
            newestValidArchive = newestValid,
            standaloneDbCandidates = dbCandidates
        )
    }

    @JvmStatic
    fun collectCandidateBackupDirs(context: Context): List<File> {
        val dirs = LinkedHashSet<File>()
        runCatching { BackupRestoreManager.getPrivateAutoBackupDirectory(context).let { dirs.add(it) } }
        runCatching { BackupRestoreManager.getBackupDirectory(context)?.let { dirs.add(it) } }
        runCatching {
            val mediaRoot = MediaStorageManager.getInstance(context).mediaRoot
            if (mediaRoot != null) {
                dirs.add(File(mediaRoot, BackupRestoreManager.BACKUP_DIR_NAME))
            }
        }
        dirs.add(File(MediaStorageManager.DEFAULT_MEDIA_ROOT, BackupRestoreManager.BACKUP_DIR_NAME))
        dirs.add(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), BackupRestoreManager.LEGACY_BACKUP_DIR_NAME))
        context.getExternalFilesDir(null)?.let { dirs.add(File(it, BackupRestoreManager.BACKUP_DIR_NAME)) }

        runCatching {
            for (drive in StorageDriveHelper.getMountedDrives(context)) {
                val root = drive.rootPath ?: continue
                dirs.add(File(root, "FishbowlMedia/${BackupRestoreManager.BACKUP_DIR_NAME}"))
                dirs.add(File(root, BackupRestoreManager.BACKUP_DIR_NAME))
                dirs.add(File(root, BackupRestoreManager.LEGACY_BACKUP_DIR_NAME))
            }
        }
        return dirs.toList()
    }

    @JvmStatic
    fun collectStandaloneDbCandidates(context: Context?): List<DbCandidate> {
        val files = LinkedHashMap<String, String>()
        if (context != null) {
            runCatching {
                val privDb = File(BackupRestoreManager.getPrivateAutoBackupDirectory(context), "auto_jellyfin_backup.db")
                files[privDb.absolutePath] = "Private Auto DB Backup"
            }
            runCatching {
                val mediaRoot = MediaStorageManager.getInstance(context).mediaRoot
                if (mediaRoot != null) {
                    val dataDb = File(mediaRoot, "data/jellyfin.db")
                    files[dataDb.absolutePath] = "External Data Mirror"
                    val backDb = File(mediaRoot, "${BackupRestoreManager.BACKUP_DIR_NAME}/auto_jellyfin_backup.db")
                    files[backDb.absolutePath] = "Auto DB Backup"
                }
            }
            BackupRestoreManager.getBackupDirectory(context)?.let { primaryDir ->
                val f = File(primaryDir, "auto_jellyfin_backup.db")
                if (!files.containsKey(f.absolutePath)) files[f.absolutePath] = "Auto DB Backup"
            }
        }

        val defaultMirror = File(MediaStorageManager.DEFAULT_MEDIA_ROOT, "data/jellyfin.db")
        if (!files.containsKey(defaultMirror.absolutePath)) files[defaultMirror.absolutePath] = "FishbowlMedia Data Mirror"
        val legacyMirror = File(Environment.getExternalStorageDirectory(), "Fishbowl/data/jellyfin.db")
        if (!files.containsKey(legacyMirror.absolutePath)) files[legacyMirror.absolutePath] = "Legacy Data Mirror"
        val defaultAuto = File(MediaStorageManager.DEFAULT_MEDIA_ROOT, "Backups/auto_jellyfin_backup.db")
        if (!files.containsKey(defaultAuto.absolutePath)) files[defaultAuto.absolutePath] = "Default Auto DB Backup"
        val dlAuto = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "FishBowl_Backups/auto_jellyfin_backup.db")
        if (!files.containsKey(dlAuto.absolutePath)) files[dlAuto.absolutePath] = "Downloads Auto DB Backup"

        val out = ArrayList<DbCandidate>()
        for ((path, label) in files) {
            val f = File(path)
            if (f.isFile && BackupRestoreManager.isDatabaseHealthy(f)) {
                out.add(
                    DbCandidate(
                        file = f,
                        timestampMs = f.lastModified(),
                        isConfigured = BackupRestoreManager.isConfiguredJellyfinDatabase(f),
                        label = label
                    )
                )
            }
        }
        out.sortWith(
            compareByDescending<DbCandidate> { it.isConfigured }
                .thenByDescending { it.timestampMs }
        )
        return out
    }

    private fun parseParts(meta: JSONObject, entryNames: Set<String>): List<String> {
        val explicit = meta.optJSONArray("includedParts")
        if (explicit != null && explicit.length() > 0) {
            val out = ArrayList<String>(explicit.length())
            for (i in 0 until explicit.length()) {
                val p = explicit.optString(i, "")
                if (p.isNotEmpty()) out.add(p)
            }
            if (out.isNotEmpty()) return out
        }
        val inferred = ArrayList<String>()
        for (part in BackupPart.values()) {
            val prefix = part.zipFolder + "/"
            if (entryNames.any { it.startsWith(prefix) }) {
                inferred.add(part.name)
            }
        }
        if (entryNames.any { it.startsWith("jellyfin_plugins_meta/plugins/") } &&
            !inferred.contains(BackupPart.PLUGINS.name)
        ) {
            inferred.add(BackupPart.PLUGINS.name)
        }
        return inferred
    }

    private fun invalidInspection(
        name: String,
        sizeBytes: Long,
        fallbackTimeMs: Long,
        file: File?,
        contentUri: Uri?,
        isSafSource: Boolean,
        message: String
    ): BackupInspection {
        return BackupInspection(
            name = name,
            sizeBytes = sizeBytes,
            createdAtMs = fallbackTimeMs,
            formatVersion = 0,
            appVersion = "Unknown",
            includedParts = emptyList(),
            itemsCount = 0,
            isValid = false,
            validationMessage = message,
            file = file,
            contentUri = contentUri,
            isSafSource = isSafSource
        )
    }
}
