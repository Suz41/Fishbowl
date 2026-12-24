package com.fishbowl.app.install

import android.util.Log
import com.fishbowl.app.core.AppPaths
import org.json.JSONObject
import java.io.File

/**
 * Crash-recovery transaction journal for staged prefix swaps (`usr.staging` <-> `usr`).
 * Ensures power loss or process death mid-swap never leaves [AppPaths.prefixDir] missing.
 */
object InstallJournal {
    private const val TAG = "InstallJournal"
    private const val JOURNAL_FILE_NAME = ".fishbowl_install_journal.json"

    enum class Phase {
        IDLE,
        STAGING,
        SWAPPING,
        COMMITTED,
        ROLLED_BACK
    }

    data class Entry(
        val phase: Phase,
        val stagingPath: String,
        val livePath: String,
        val backupPath: String,
        val targetVersion: String,
        val timestampMs: Long
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("phase", phase.name)
            put("stagingPath", stagingPath)
            put("livePath", livePath)
            put("backupPath", backupPath)
            put("targetVersion", targetVersion)
            put("timestampMs", timestampMs)
        }

        companion object {
            fun fromJson(obj: JSONObject): Entry = Entry(
                phase = runCatching { Phase.valueOf(obj.optString("phase", "IDLE")) }.getOrDefault(Phase.IDLE),
                stagingPath = obj.optString("stagingPath", ""),
                livePath = obj.optString("livePath", ""),
                backupPath = obj.optString("backupPath", ""),
                targetVersion = obj.optString("targetVersion", ""),
                timestampMs = obj.optLong("timestampMs", 0L)
            )
        }
    }

    @JvmStatic
    fun getJournalFile(filesDir: File = AppPaths.filesDir): File = File(filesDir, JOURNAL_FILE_NAME)

    @JvmStatic
    fun write(entry: Entry, filesDir: File = AppPaths.filesDir) {
        try {
            if (!filesDir.exists()) filesDir.mkdirs()
            val target = getJournalFile(filesDir)
            val tmp = File(filesDir, "$JOURNAL_FILE_NAME.tmp")
            tmp.writeText(entry.toJson().toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(entry.toJson().toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to persist install journal: ${t.message}")
        }
    }

    @JvmStatic
    fun read(filesDir: File = AppPaths.filesDir): Entry? {
        val file = getJournalFile(filesDir)
        if (!file.isFile) return null
        return try {
            Entry.fromJson(JSONObject(file.readText(Charsets.UTF_8)))
        } catch (t: Throwable) {
            Log.w(TAG, "Corrupt install journal discarded: ${t.message}")
            null
        }
    }

    @JvmStatic
    fun clear(filesDir: File = AppPaths.filesDir) {
        runCatching { getJournalFile(filesDir).delete() }
    }

    /**
     * Reconciles any incomplete staged install left over from an interrupted process kill:
     * - If killed during [Phase.SWAPPING] and `livePath` is missing while `backupPath` exists, restores backup.
     * - Cleans up orphaned `usr.staging.*` and `usr.old.*` directories once `livePath` is healthy.
     */
    @JvmStatic
    fun recoverIfNeeded(filesDir: File = AppPaths.filesDir): Boolean {
        var recovered = false
        val entry = read(filesDir)
        val liveDirDefault = File(filesDir, "usr")
        if (entry != null && entry.phase == Phase.SWAPPING) {
            val liveDir = if (entry.livePath.isNotBlank()) File(entry.livePath) else liveDirDefault
            val backupDir = if (entry.backupPath.isNotBlank()) File(entry.backupPath) else null
            val liveCoreHealthy = isPrefixHealthy(liveDir)

            if (!liveCoreHealthy && backupDir != null && isPrefixHealthy(backupDir)) {
                Log.w(TAG, "Recovering interrupted install: restoring backup ${backupDir.name} -> ${liveDir.name}")
                if (liveDir.exists()) {
                    deleteRecursively(liveDir)
                }
                if (backupDir.renameTo(liveDir)) {
                    recovered = true
                    write(entry.copy(phase = Phase.ROLLED_BACK, timestampMs = System.currentTimeMillis()), filesDir)
                } else {
                    Log.e(TAG, "Failed to restore backup directory during journal recovery")
                }
            }
        }

        val siblings = filesDir.listFiles() ?: return recovered
        // Even if the journal file itself was corrupt or lost mid-swap, restore a healthy backup if live prefix is missing/broken.
        if (!isPrefixHealthy(liveDirDefault)) {
            val backupCandidate = siblings
                .filter { it.isDirectory && it.name.startsWith("usr.old.") && isPrefixHealthy(it) }
                .maxByOrNull { it.lastModified() }
            if (backupCandidate != null) {
                Log.w(TAG, "Journal-less recovery: restoring healthy backup ${backupCandidate.name} -> usr")
                if (liveDirDefault.exists()) {
                    deleteRecursively(liveDirDefault)
                }
                if (backupCandidate.renameTo(liveDirDefault)) {
                    recovered = true
                }
            }
        }

        // Remove leftover incomplete staging / backup directories when live prefix is healthy (or staging dead)
        val liveHealthy = isPrefixHealthy(liveDirDefault)
        for (f in siblings) {
            val name = f.name
            if (name.startsWith("usr.staging.")) {
                Log.i(TAG, "Removing stale staging directory: $name")
                deleteRecursively(f)
            } else if (name.startsWith("usr.old.") && liveHealthy) {
                Log.i(TAG, "Removing obsolete backup prefix directory: $name")
                deleteRecursively(f)
            }
        }
        if (entry != null && (entry.phase == Phase.COMMITTED || entry.phase == Phase.STAGING || liveHealthy)) {
            clear(filesDir)
        }
        return recovered
    }

    private fun isPrefixHealthy(dir: File): Boolean =
        File(dir, "lib/jellyfin/jellyfin.dll").isFile && File(dir, "lib/dotnet/dotnet").isFile

    @JvmStatic
    fun deleteRecursively(fileOrDir: File?): Boolean {
        if (fileOrDir == null) return true
        val isSymlink = Archives.isSymbolicLinkCompat(fileOrDir)
        if (!isSymlink && !fileOrDir.exists()) return true
        if (!isSymlink && fileOrDir.isDirectory) {
            runCatching {
                fileOrDir.setWritable(true, true)
                fileOrDir.setExecutable(true, true)
            }
            val children = fileOrDir.listFiles()
            if (children != null) {
                for (child in children) {
                    deleteRecursively(child)
                }
            }
        }
        runCatching { fileOrDir.setWritable(true, true) }
        return fileOrDir.delete() || (!isSymlink && !fileOrDir.exists())
    }
}
