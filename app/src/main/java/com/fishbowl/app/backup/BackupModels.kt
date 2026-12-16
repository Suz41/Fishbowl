package com.fishbowl.app.backup

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.EnumSet

/**
 * Selective archive components modeled after MedRAM-RAM/Aurel.
 * Cache, logs, and reinstallable runtime binaries (`usr/`) are intentionally excluded.
 */
enum class BackupPart(val zipFolder: String, val label: String) {
    PREFERENCES("shared_prefs", "Fishbowl App Preferences"),
    CONFIG("config", "Jellyfin Server Configuration (.config/jellyfin)"),
    LIBRARIES("jellyfin_root", "Jellyfin Library Folders & Options (root/)"),
    DATABASE("jellyfin_data", "Users, Playback History & Plugin Data (data/)"),
    PLUGINS("jellyfin_plugins", "Installed Jellyfin Plugins & Plugin Configs"),
    PLUGINS_AND_METADATA("jellyfin_plugins_meta", "Cached Artwork & Metadata (metadata/)");

    companion object {
        @JvmStatic
        fun coreDefaults(): EnumSet<BackupPart> =
            EnumSet.of(PREFERENCES, CONFIG, LIBRARIES, DATABASE, PLUGINS)

        @JvmStatic
        fun all(): EnumSet<BackupPart> = EnumSet.allOf(BackupPart::class.java)
    }
}

data class BackupRequest(
    val parts: Set<BackupPart> = BackupPart.coreDefaults(),
    val stopServerForConsistency: Boolean = true,
    val destinationTreeUri: Uri? = null,
    val destinationDirOverride: File? = null,
    val retentionCount: Int = DEFAULT_RETENTION_COUNT,
    val labelPrefix: String = "FishBowl_Backup"
) {
    companion object {
        const val DEFAULT_RETENTION_COUNT = 5
    }
}

data class BackupArchiveEntry(
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val file: File?,
    val contentUri: Uri?
)

/**
 * Validated metadata summary for a discovered backup archive or persisted database snapshot.
 */
data class BackupInspection(
    val name: String,
    val sizeBytes: Long,
    val createdAtMs: Long,
    val formatVersion: Int,
    val appVersion: String,
    val includedParts: List<String>,
    val itemsCount: Int,
    val isValid: Boolean,
    val validationMessage: String,
    val file: File? = null,
    val contentUri: Uri? = null,
    val isSafSource: Boolean = false
) {
    val isCompatible: Boolean
        get() = formatVersion in 1..4 && isValid
}

/**
 * User configuration & persistence for backup destination, retention, and schedule.
 */
object BackupPreferences {
    const val PREFS_NAME = "fishbowl_settings"
    const val KEY_DEST_TREE_URI = "backup_dest_tree_uri"
    const val KEY_DEST_DISPLAY_NAME = "backup_dest_display_name"
    const val KEY_RETENTION_COUNT = "backup_retention_count"
    const val KEY_SCHEDULE_HOURS = "backup_schedule_hours"
    const val KEY_INCLUDE_PLUGINS_META = "backup_include_plugins_meta"

    @JvmStatic
    fun getDestinationTreeUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_DEST_TREE_URI, null)
            ?.trim()
            ?: return null
        if (raw.isEmpty()) return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    @JvmStatic
    fun setDestinationTreeUri(context: Context, uri: Uri?, displayName: String?) {
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (uri == null) {
            editor.remove(KEY_DEST_TREE_URI)
            editor.remove(KEY_DEST_DISPLAY_NAME)
        } else {
            editor.putString(KEY_DEST_TREE_URI, uri.toString())
            editor.putString(KEY_DEST_DISPLAY_NAME, displayName ?: uri.lastPathSegment ?: "Selected SAF Folder")
        }
        editor.apply()
    }

    @JvmStatic
    fun getDestinationDisplayLabel(context: Context): String? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_DEST_DISPLAY_NAME, null)
    }

    @JvmStatic
    fun getRetentionCount(context: Context): Int {
        val count = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_RETENTION_COUNT, BackupRequest.DEFAULT_RETENTION_COUNT)
        return count.coerceIn(1, 20)
    }

    @JvmStatic
    fun setRetentionCount(context: Context, count: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_RETENTION_COUNT, count.coerceIn(1, 20))
            .apply()
    }

    @JvmStatic
    fun getScheduleIntervalHours(context: Context): Int {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_SCHEDULE_HOURS, 0)
            .coerceAtLeast(0)
    }

    @JvmStatic
    fun setScheduleIntervalHours(context: Context, hours: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SCHEDULE_HOURS, hours.coerceAtLeast(0))
            .apply()
    }

    @JvmStatic
    fun isIncludePluginsAndMetadata(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_INCLUDE_PLUGINS_META, false)
    }

    @JvmStatic
    fun setIncludePluginsAndMetadata(context: Context, include: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_INCLUDE_PLUGINS_META, include)
            .apply()
    }
}
