package com.fishbowl.app.install

import android.util.Log
import com.fishbowl.app.core.AppPaths
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Crash-recovery transaction journal for staged prefix swaps (`usr.staging` <-> `usr`).
 * Ensures power loss or process death mid-swap never leaves [AppPaths.prefixDir] missing,
 * and keeps the previous working runtime (`usr.old.*`) intact while `phase == PENDING_VERIFICATION`
 * until strict server readiness checks pass.
 */
object InstallJournal {
    private const val TAG = "InstallJournal"
    private const val JOURNAL_FILE_NAME = ".fishbowl_install_journal.json"
    const val LOCK_FILE_NAME = ".fishbowl_install.lock"

    enum class Phase {
        IDLE,
        STAGING,
        SWAPPING,
        PENDING_VERIFICATION,
        COMMITTED,
        ROLLED_BACK
    }

    data class Entry @JvmOverloads constructor(
        val phase: Phase,
        val stagingPath: String,
        val livePath: String,
        val backupPath: String,
        val targetVersion: String,
        val timestampMs: Long,
        val previousManifestPath: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("phase", phase.name)
            put("stagingPath", stagingPath)
            put("livePath", livePath)
            put("backupPath", backupPath)
            put("targetVersion", targetVersion)
            put("timestampMs", timestampMs)
            if (previousManifestPath.isNotEmpty()) {
                put("previousManifestPath", previousManifestPath)
            }
        }

        companion object {
            fun fromJson(obj: JSONObject): Entry = Entry(
                phase = runCatching { Phase.valueOf(obj.optString("phase", "IDLE")) }.getOrDefault(Phase.IDLE),
                stagingPath = obj.optString("stagingPath", ""),
                livePath = obj.optString("livePath", ""),
                backupPath = obj.optString("backupPath", ""),
                targetVersion = obj.optString("targetVersion", ""),
                timestampMs = obj.optLong("timestampMs", 0L),
                previousManifestPath = obj.optString("previousManifestPath", "")
            )
        }
    }

    @JvmStatic
    fun getJournalFile(filesDir: File = AppPaths.filesDir): File = File(filesDir, JOURNAL_FILE_NAME)

    @JvmStatic
    fun getLockFile(filesDir: File = AppPaths.filesDir): File = File(filesDir, LOCK_FILE_NAME)

    /**
     * Atomically writes UTF-8 text via `.tmp` + `flush` + `fd.sync()` + `renameTo`.
     */
    @JvmStatic
    fun writeAtomically(target: File, text: String): Boolean {
        return try {
            val parent = target.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                return false
            }
            val tmp = File(parent, "${target.name}.tmp")
            val bytes = text.toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!tmp.renameTo(target)) {
                if (target.exists() && !target.delete()) {
                    Log.w(TAG, "Unable to replace existing file: ${target.name}")
                }
                if (!tmp.renameTo(target)) {
                    FileOutputStream(target).use { out ->
                        out.write(bytes)
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                    tmp.delete()
                }
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to persist ${target.name}: ${t.message}")
            false
        }
    }

    @JvmStatic
    fun write(entry: Entry, filesDir: File = AppPaths.filesDir): Boolean {
        return writeAtomically(getJournalFile(filesDir), entry.toJson().toString())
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
    fun hasPendingVerification(filesDir: File = AppPaths.filesDir): Boolean {
        val entry = read(filesDir) ?: return false
        return entry.phase == Phase.PENDING_VERIFICATION &&
            entry.backupPath.isNotBlank() &&
            isPrefixHealthy(File(entry.backupPath))
    }

    /**
     * Finalizes a pending runtime upgrade after strict server readiness checks succeed:
     * deletes the preserved previous runtime (`usr.old.*`) and manifest backup, then clears the journal.
     */
    @JvmStatic
    fun confirmPendingCommit(filesDir: File = AppPaths.filesDir): Boolean {
        val entry = read(filesDir) ?: return false
        if (entry.phase != Phase.PENDING_VERIFICATION) return false
        write(entry.copy(phase = Phase.COMMITTED, timestampMs = System.currentTimeMillis()), filesDir)
        if (entry.backupPath.isNotBlank()) {
            deleteRecursively(File(entry.backupPath))
        }
        if (entry.previousManifestPath.isNotBlank()) {
            runCatching { File(entry.previousManifestPath).delete() }
        }
        clear(filesDir)
        Log.i(TAG, "Pending runtime upgrade confirmed after strict readiness checks; removed backup.")
        return true
    }

    /**
     * Rolls back a `PENDING_VERIFICATION` runtime upgrade to the preserved previous working runtime
     * and restores its manifest without touching `files/home` user data.
     */
    @JvmStatic
    fun rollbackPending(filesDir: File = AppPaths.filesDir): Boolean {
        val entry = read(filesDir) ?: return false
        val backupDir = if (entry.backupPath.isNotBlank()) File(entry.backupPath) else null
        if (backupDir == null || !isPrefixHealthy(backupDir)) {
            return false
        }
        val liveDir = if (entry.livePath.isNotBlank()) File(entry.livePath) else File(filesDir, "usr")
        val failedDir = File(filesDir, "usr.failed.${System.currentTimeMillis()}")
        var movedLive = false
        if (liveDir.exists()) {
            movedLive = liveDir.renameTo(failedDir)
            if (!movedLive) {
                deleteRecursively(liveDir)
            }
        }
        if (!backupDir.renameTo(liveDir)) {
            if (movedLive && failedDir.exists()) {
                failedDir.renameTo(liveDir)
            }
            Log.e(TAG, "Failed to restore backup ${backupDir.name} during pending rollback")
            return false
        }
        if (entry.previousManifestPath.isNotBlank()) {
            val prevManifest = File(entry.previousManifestPath)
            if (prevManifest.isFile) {
                val manifestTarget = File(filesDir, ".fishbowl_runtime_manifest.json")
                runCatching {
                    val content = prevManifest.readText(Charsets.UTF_8)
                    writeAtomically(manifestTarget, content)
                    prevManifest.delete()
                }
            }
        }
        if (failedDir.exists()) {
            deleteRecursively(failedDir)
        }
        write(entry.copy(phase = Phase.ROLLED_BACK, timestampMs = System.currentTimeMillis()), filesDir)
        clear(filesDir)
        Log.w(TAG, "Rolled back pending runtime upgrade to preserved backup ${backupDir.name}")
        return true
    }

    @JvmStatic
    fun clear(filesDir: File = AppPaths.filesDir) {
        runCatching { getJournalFile(filesDir).delete() }
    }

    /**
     * Reconciles any incomplete staged install left over from an interrupted process kill:
     * - If killed during [Phase.SWAPPING] and `livePath` is missing/broken while `backupPath` is healthy, restores backup.
     * - If `phase == Phase.PENDING_VERIFICATION` and live prefix is healthy, preserves `backupPath` until strict readiness passes.
     * - If journal is corrupt/lost and live prefix is missing/broken while `usr.old.*` is healthy, restores backup.
     * - Cleans up orphaned `usr.staging.*` and `usr.failed.*` directories (and `usr.old.*` once not pending verification).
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
                    if (entry.previousManifestPath.isNotBlank()) {
                        val prevManifest = File(entry.previousManifestPath)
                        if (prevManifest.isFile) {
                            runCatching {
                                writeAtomically(File(filesDir, ".fishbowl_runtime_manifest.json"), prevManifest.readText(Charsets.UTF_8))
                                prevManifest.delete()
                            }
                        }
                    }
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

        val pendingVerification = entry?.phase == Phase.PENDING_VERIFICATION
        val liveHealthy = isPrefixHealthy(liveDirDefault)
        for (f in siblings) {
            val name = f.name
            if (name.startsWith("usr.staging.") || name.startsWith("usr.failed.")) {
                Log.i(TAG, "Removing stale directory: $name")
                deleteRecursively(f)
            } else if (name.startsWith("usr.old.") && liveHealthy && !pendingVerification) {
                Log.i(TAG, "Removing obsolete backup prefix directory: $name")
                deleteRecursively(f)
            }
        }
        if (entry != null && !pendingVerification && (entry.phase == Phase.COMMITTED || entry.phase == Phase.STAGING || liveHealthy)) {
            if (entry.previousManifestPath.isNotBlank()) {
                runCatching { File(entry.previousManifestPath).delete() }
            }
            clear(filesDir)
        }
        return recovered
    }

    @JvmStatic
    fun isPrefixHealthy(dir: File): Boolean =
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
