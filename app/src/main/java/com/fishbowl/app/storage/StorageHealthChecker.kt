package com.fishbowl.app.storage

import android.content.Context
import android.content.UriPermission
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.fishbowl.app.StorageDriveHelper
import java.io.File

/**
 * Verifies health, permissions, and mount availability of saved Jellyfin media folders
 * without mutating external storage or deleting user media files.
 */
object StorageHealthChecker {
    private const val TAG = "StorageHealthChecker"

    enum class FolderStatus {
        READY_POSIX,
        SAF_ONLY_POSIX_BLOCKED,
        PERMISSION_REVOKED,
        DRIVE_UNAVAILABLE,
        MISSING_DIRECTORY,
        INVALID
    }

    data class FolderHealth(
        val path: String,
        val status: FolderStatus,
        val isRemovable: Boolean,
        val detail: String
    )

    data class StorageAuditSummary(
        val hasAllFilesPermission: Boolean,
        val mountedDrives: List<StorageDriveHelper.DriveInfo>,
        val savedFolders: List<FolderHealth>,
        val revokedOrBlockedCount: Int,
        val unavailableDriveCount: Int
    ) {
        val hasAlerts: Boolean
            get() = !hasAllFilesPermission || revokedOrBlockedCount > 0 || unavailableDriveCount > 0
    }

    @JvmStatic
    fun deduplicateAndNormalizePaths(paths: Collection<String>?): List<String> {
        if (paths.isNullOrEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        for (raw in paths) {
            val norm = StorageDriveHelper.normalizeStoragePath(raw)
            if (!norm.isNullOrBlank()) {
                seen.add(norm)
            }
        }
        return seen.toList().sorted()
    }

    @JvmStatic
    fun hasAllFilesAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Environment.isExternalStorageManager()
            } catch (_: Throwable) {
                false
            }
        } else {
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    @JvmStatic
    fun inspectFolder(
        context: Context?,
        rawPath: String?,
        mountedDrives: List<StorageDriveHelper.DriveInfo>? = null
    ): FolderHealth {
        val normalized = StorageDriveHelper.normalizeStoragePath(rawPath)
        if (normalized.isNullOrBlank() || normalized.contains("..") || normalized.contains('\u0000') || !normalized.startsWith("/")) {
            return FolderHealth(normalized ?: "", FolderStatus.INVALID, false, "Invalid path format")
        }

        val isUsb = normalized.startsWith("/storage/") && !normalized.startsWith("/storage/emulated/")
        if (isUsb && mountedDrives != null) {
            val uuid = extractStorageUuid(normalized)
            val isMounted = mountedDrives.any { drive ->
                (uuid != null && uuid.equals(drive.uuid, ignoreCase = true)) ||
                    normalized.startsWith(drive.rootPath, ignoreCase = true)
            }
            if (!isMounted && !File(normalized).exists()) {
                return FolderHealth(
                    normalized,
                    FolderStatus.DRIVE_UNAVAILABLE,
                    true,
                    "External drive disconnected or unmounted (folder reference preserved)"
                )
            }
        }

        val ver = StorageDriveHelper.verifyPath(context, normalized)
        return when {
            ver.posixAccessible -> FolderHealth(
                normalized,
                FolderStatus.READY_POSIX,
                isUsb || ver.isUsbStorage,
                ver.note.ifBlank { "Verified POSIX read access" }
            )
            ver.isSafVerified && !ver.posixAccessible -> FolderHealth(
                normalized,
                FolderStatus.SAF_ONLY_POSIX_BLOCKED,
                isUsb || ver.isUsbStorage,
                "SAF granted only; native Jellyfin POSIX access blocked by Scoped Storage"
            )
            !ver.exists && isUsb && hasPersistedSafForPath(context, normalized) -> FolderHealth(
                normalized,
                FolderStatus.DRIVE_UNAVAILABLE,
                true,
                "External drive currently unavailable"
            )
            !ver.exists && isUsb -> FolderHealth(
                normalized,
                FolderStatus.PERMISSION_REVOKED,
                true,
                "Storage permission missing or drive disconnected"
            )
            !ver.exists && File.separatorChar == '/' && (ver.note.contains("Invalid", ignoreCase = true) || ver.note.contains("not allowed", ignoreCase = true)) -> FolderHealth(
                normalized,
                FolderStatus.INVALID,
                false,
                ver.note
            )
            !ver.exists -> FolderHealth(
                normalized,
                FolderStatus.MISSING_DIRECTORY,
                false,
                "Directory does not exist on disk"
            )
            ver.hasPermissionError || !ver.canRead -> FolderHealth(
                normalized,
                FolderStatus.PERMISSION_REVOKED,
                isUsb || ver.isUsbStorage,
                "Permission revoked or blocked by Android Scoped Storage"
            )
            else -> FolderHealth(normalized, FolderStatus.INVALID, isUsb, ver.note)
        }
    }

    @JvmStatic
    fun auditStorage(context: Context, savedPaths: Collection<String>?): StorageAuditSummary {
        val drives = StorageDriveHelper.getMountedDrives(context)
        val normalized = deduplicateAndNormalizePaths(savedPaths)
        val healthList = normalized.map { inspectFolder(context, it, drives) }
        val revoked = healthList.count {
            it.status == FolderStatus.PERMISSION_REVOKED || it.status == FolderStatus.SAF_ONLY_POSIX_BLOCKED
        }
        val unavailable = healthList.count { it.status == FolderStatus.DRIVE_UNAVAILABLE }
        return StorageAuditSummary(
            hasAllFilesPermission = hasAllFilesAccess(context),
            mountedDrives = drives,
            savedFolders = healthList,
            revokedOrBlockedCount = revoked,
            unavailableDriveCount = unavailable
        )
    }

    @JvmStatic
    fun fsyncDirectories(vararg dirs: File?): Boolean {
        var anySynced = false
        for (dir in dirs) {
            if (dir == null || !dir.exists() || !dir.isDirectory) continue
            runCatching {
                val fd = Os.open(dir.absolutePath, OsConstants.O_RDONLY, 0)
                try {
                    Os.fsync(fd)
                    anySynced = true
                } finally {
                    Os.close(fd)
                }
            }.onFailure { err ->
                Log.d(TAG, "fsync skipped for ${dir.absolutePath}: ${err.message}")
            }
        }
        return anySynced
    }

    private fun extractStorageUuid(normalizedPath: String): String? {
        if (!normalizedPath.startsWith("/storage/")) return null
        val rest = normalizedPath.removePrefix("/storage/")
        val slash = rest.indexOf('/')
        val candidate = if (slash >= 0) rest.substring(0, slash) else rest
        return candidate.takeIf { it.isNotEmpty() && !it.equals("emulated", ignoreCase = true) }
    }

    private fun hasPersistedSafForPath(context: Context?, normalizedPath: String): Boolean {
        if (context == null) return false
        val uuid = extractStorageUuid(normalizedPath) ?: return false
        return runCatching {
            val perms: List<UriPermission> = context.contentResolver.persistedUriPermissions
            perms.any { perm ->
                perm.isReadPermission &&
                    "com.android.externalstorage.documents" == perm.uri.authority &&
                    (DocumentsContract.getTreeDocumentId(perm.uri)?.startsWith("$uuid:", ignoreCase = true) == true)
            }
        }.getOrDefault(false)
    }
}
