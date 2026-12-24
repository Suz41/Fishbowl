package com.fishbowl.app.jellyfin

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.fishbowl.app.importer.MovieFilenameParser
import com.fishbowl.app.importer.MovieMetadata
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.regex.Pattern

/**
 * Jellyfin-native playback progress preservation and re-attachment engine.
 *
 * Strictly uses Jellyfin's native `jellyfin.db` tables (`Users`, `BaseItems`, `BaseItemProviders`,
 * `UserData` including Jellyfin's `PLACEHOLDER` item row), sidecar `.nfo` / `[tmdbid-...]` tags,
 * and Jellyfin REST playback APIs (`/Users/{userId}/PlayingItems/{itemId}/Progress`,
 * `DELETE /Users/{userId}/PlayingItems/{itemId}`, `/Users/{userId}/PlayedItems/{itemId}`).
 * Zero separate/duplicate playback database is created.
 */
object PlaybackProgressSync {

    private const val TAG = "PlaybackProgressSync"

    const val PLACEHOLDER_ITEM_ID = "00000000-0000-0000-0000-000000000001"
    const val KEY_MOVIE_PREFIX = "fb_title:"
    const val KEY_EPISODE_PREFIX = "fb_ep:"
    private const val EXTENDED_RETENTION_MILLIS = 3650L * 24L * 60L * 60L * 1000L

    private val DB_SYNC_LOCK = Any()
    private val liveSessionHistory = java.util.concurrent.ConcurrentHashMap<String, UserHistoryIndex>()

    @JvmStatic
    fun resetForTesting() {
        liveSessionHistory.clear()
    }

    private val PATH_TMDB_REGEX = Pattern.compile("(?i)(?:tmdb(?:id)?[-=_ :])(\\d{1,12})")
    private val PATH_IMDB_REGEX = Pattern.compile("(?i)(?:imdb(?:id)?[-=_ :])?(tt\\d{6,12})")
    private val PATH_TVDB_REGEX = Pattern.compile("(?i)(?:tvdb(?:id)?[-=_ :])(\\d{1,12})")
    private val TAG_BRACKET_REGEX = Pattern.compile("\\[[^\\]]*\\]|\\{[^\\}]*\\}")
    private val NON_ALNUM_REGEX = Pattern.compile("[^a-z0-9]+")
    private val EPISODE_KEY_REGEX = Pattern.compile("s(\\d+)e(\\d+)")
    private val SEGMENT_TAG_REGEX = Pattern.compile("\\[([^\\]]+)\\]|\\(([^)]+)\\)|\\{([^}]+)\\}")
    private val MULTIWORD_EDITION_REGEX = Pattern.compile(
        "(?i)\\b(" +
            "director'?s?\\s*cut|" +
            "theatrical\\s*(?:cut|edition)|" +
            "extended\\s*(?:cut|edition|collector'?s?\\s*edition)|" +
            "final\\s*cut|" +
            "ultimate\\s*(?:cut|edition)|" +
            "special\\s*edition|" +
            "unrated\\s*(?:cut|edition)|" +
            "criterion\\s*collection|" +
            "imax\\s*enhanced|" +
            "open\\s*matte|" +
            "rogue\\s*cut|" +
            "assembly\\s*cut|" +
            "collector'?s?\\s*edition|" +
            "anniversary\\s*edition" +
            ")\\b"
    )
    private val BRACKETED_EDITION_REGEX = Pattern.compile(
        "(?i)^(?:extended|theatrical|unrated|uncut|redux|remastered|criterion|imax|workprint)$|" +
            "(?i)\\b(?:extended|theatrical|unrated|uncut|redux|remastered|criterion|imax|workprint)\\b"
    )
    private const val EDITION_KEY_MARKER = "|ed:"
    private const val CRASH_SNAPSHOT_FILE = ".last_active_playback.json"
    private const val MIN_CRASH_SNAPSHOT_TICKS = 300_000_000L // 30 seconds
    private const val MAX_CRASH_SNAPSHOT_FRACTION = 0.90
    private const val CRASH_SNAPSHOT_WRITE_INTERVAL_MS = 10_000L
    private const val CRASH_SNAPSHOT_SEEK_DELTA_TICKS = 100_000_000L // 10 seconds
    private val CRASH_LOCK = Any()
    @Volatile private var lastCrashWriteMs = 0L
    private var lastCrashWrittenMap: Map<String, CrashPlaybackSnapshot> = emptyMap()

    data class CrashPlaybackSnapshot(
        val itemId: String,
        val userId: String,
        val positionTicks: Long,
        val durationTicks: Long,
        val updatedAtMs: Long
    )

    @JvmStatic
    fun hasCrashPlaybackSnapshot(context: Context?): Boolean {
        val dir = context?.filesDir ?: return false
        return listOf(CRASH_SNAPSHOT_FILE, "$CRASH_SNAPSHOT_FILE.pending")
            .any { File(dir, it).let { f -> f.isFile && f.length() > 2L } }
    }

    /**
     * Persists active in-progress playback coordinates from Jellyfin's 5s `/Sessions` poll so an
     * abrupt SIGKILL/LMK/reboot can restore exact resume progress even if the client's final
     * `POST /Sessions/Playing/Progress` never committed.
     *
     * Strictly stores `{itemId, userId, positionTicks, durationTicks, updatedAtMs}` — zero tokens,
     * passwords, or private paths. Never persists items below 30s or at/above 90% completion.
     */
    @JvmStatic
    fun recordActivePlaybackSnapshots(context: Context?, snapshots: List<CrashPlaybackSnapshot>) {
        val dir = context?.filesDir ?: return
        val eligible = LinkedHashMap<String, CrashPlaybackSnapshot>()
        for (s in snapshots) {
            if (s.itemId.isBlank() || s.userId.isBlank()) continue
            if (s.positionTicks < MIN_CRASH_SNAPSHOT_TICKS) continue
            if (s.durationTicks > 0L && s.positionTicks >= (s.durationTicks * MAX_CRASH_SNAPSHOT_FRACTION).toLong()) {
                continue
            }
            eligible["${normalizeUuid(s.userId)}|${normalizeUuid(s.itemId)}"] = s
        }
        synchronized(CRASH_LOCK) {
            val file = File(dir, CRASH_SNAPSHOT_FILE)
            if (eligible.isEmpty()) {
                // Server responded 200 OK to /Sessions with zero active playback -> clean stop.
                lastCrashWrittenMap = emptyMap()
                lastCrashWriteMs = 0L
                if (file.exists()) file.delete()
                return
            }
            val nowMs = System.currentTimeMillis()
            val keysChanged = eligible.keys != lastCrashWrittenMap.keys
            val seekJumped = eligible.any { (k, v) ->
                val prev = lastCrashWrittenMap[k] ?: return@any true
                kotlin.math.abs(v.positionTicks - prev.positionTicks) >= CRASH_SNAPSHOT_SEEK_DELTA_TICKS
            }
            if (!keysChanged && !seekJumped && (nowMs - lastCrashWriteMs) < CRASH_SNAPSHOT_WRITE_INTERVAL_MS) {
                return
            }
            try {
                val arr = org.json.JSONArray()
                for (s in eligible.values) {
                    val obj = org.json.JSONObject()
                    obj.put("itemId", s.itemId)
                    obj.put("userId", s.userId)
                    obj.put("positionTicks", s.positionTicks)
                    obj.put("durationTicks", s.durationTicks)
                    obj.put("updatedAtMs", if (s.updatedAtMs > 0L) s.updatedAtMs else nowMs)
                    arr.put(obj)
                }
                val tmp = File(dir, "$CRASH_SNAPSHOT_FILE.tmp")
                FileOutputStream(tmp).use { it.write(arr.toString().toByteArray(StandardCharsets.UTF_8)); it.flush() }
                if (file.exists()) file.delete()
                if (!tmp.renameTo(file)) tmp.delete()
                lastCrashWrittenMap = eligible
                lastCrashWriteMs = nowMs
            } catch (t: Throwable) {
                Log.d(TAG, "Crash playback snapshot write skipped: ${t.message}")
            }
        }
    }

    /**
     * Restores interrupted active playback positions saved before a server kill/crash into
     * Jellyfin's native `UserData` table while Jellyfin is stopped.
     *
     * Never marks any item watched (`Played` is strictly kept `0`) and never overwrites a live
     * `UserData` row that is already marked watched, has equal/higher progress, or was touched
     * more than 15 seconds after the crash snapshot.
     */
    @JvmStatic
    @JvmOverloads
    fun restoreCrashSnapshotsIntoDbLocked(
        context: Context?,
        dbFileOverride: File? = null,
        allowDuringStartingState: Boolean = false
    ): Int {
        val dir = context?.filesDir ?: return 0
        // Keep failed restores separate so an idle session poll cannot erase them.
        val pending = File(dir, "$CRASH_SNAPSHOT_FILE.pending")
        val previous = restoreSnapshotFile(context, dbFileOverride, pending, allowDuringStartingState)
        synchronized(CRASH_LOCK) {
            val active = File(dir, CRASH_SNAPSHOT_FILE)
            if (pending.exists() || !active.isFile || !active.renameTo(pending)) return previous
            lastCrashWrittenMap = emptyMap()
            lastCrashWriteMs = 0L
        }
        return previous + restoreSnapshotFile(context, dbFileOverride, pending, allowDuringStartingState)
    }

    private fun restoreSnapshotFile(
        context: Context,
        dbFileOverride: File?,
        file: File,
        allowDuringStartingState: Boolean
    ): Int {
        if (!file.isFile) return 0
        if (JellyfinApiClient.isDatabaseWriteBlocked(allowDuringStartingState)) return 0

        val snapshots = ArrayList<CrashPlaybackSnapshot>()
        synchronized(CRASH_LOCK) {
            try {
                val raw = file.readText(Charsets.UTF_8)
                val arr = org.json.JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val itemId = obj.optString("itemId", "").trim()
                    val userId = obj.optString("userId", "").trim()
                    val pos = obj.optLong("positionTicks", 0L)
                    val dur = obj.optLong("durationTicks", 0L)
                    val ts = obj.optLong("updatedAtMs", 0L)
                    if (itemId.isNotEmpty() && userId.isNotEmpty() && pos >= MIN_CRASH_SNAPSHOT_TICKS) {
                        if (dur <= 0L || pos < (dur * MAX_CRASH_SNAPSHOT_FRACTION).toLong()) {
                            snapshots.add(CrashPlaybackSnapshot(itemId, userId, pos, dur, ts))
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is java.io.IOException) return 0
                Log.d(TAG, "Unreadable crash playback snapshot cleared: ${t.message}")
                file.delete()
                return 0
            }
        }
        if (snapshots.isEmpty()) {
            file.delete()
            return 0
        }

        val dbFile = dbFileOverride ?: JellyfinApiClient.resolveJellyfinDatabaseFile(context)
        if (!dbFile.exists() || !dbFile.isFile || dbFile.length() == 0L) return 0

        var restored = 0
        synchronized(DB_SYNC_LOCK) {
            if (JellyfinApiClient.isDatabaseWriteBlocked(allowDuringStartingState)) return 0
            var db: SQLiteDatabase? = null
            try {
                db = SQLiteDatabase.openDatabase(
                    dbFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                )
                executePragma(db, "PRAGMA busy_timeout = 3000;")
                if (!tableExists(db, "UserData") || !tableExists(db, "BaseItems") || !tableExists(db, "Users")) {
                    return 0
                }
                val usersByNorm = readUsersRaw(db)
                val itemsByNorm = HashMap<String, String>()
                db.rawQuery("SELECT Id FROM BaseItems", null).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        itemsByNorm[normalizeUuid(id)] = id
                    }
                }
                data class ExistingRow(
                    val rawKey: String,
                    val ticks: Long,
                    val played: Boolean,
                    val lastPlayedMs: Long
                )
                val rowsByUserItem = HashMap<String, MutableList<ExistingRow>>()
                db.rawQuery(
                    "SELECT ItemId, UserId, CustomDataKey, PlaybackPositionTicks, Played, LastPlayedDate FROM UserData",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        val iNorm = normalizeUuid(c.getString(0) ?: continue)
                        val uNorm = normalizeUuid(c.getString(1) ?: continue)
                        val k = c.getString(2) ?: ""
                        val ticks = c.getLong(3)
                        val played = c.getInt(4) == 1
                        val lastMs = parseIsoTimestampMs(c.getString(5))
                        rowsByUserItem.getOrPut("$uNorm|$iNorm") { ArrayList() }
                            .add(ExistingRow(k, ticks, played, lastMs))
                    }
                }

                db.beginTransaction()
                try {
                    for (snap in snapshots) {
                        val uNorm = normalizeUuid(snap.userId)
                        val iNorm = normalizeUuid(snap.itemId)
                        val rawUserId = usersByNorm[uNorm] ?: continue
                        val rawItemId = itemsByNorm[iNorm] ?: continue
                        val snapIso = JellyfinApiClient.formatJellyfinUtcTimestamp(
                            if (snap.updatedAtMs > 0L) snap.updatedAtMs else System.currentTimeMillis()
                        )
                        val existingRows = rowsByUserItem["$uNorm|$iNorm"].orEmpty()
                        if (existingRows.isNotEmpty()) {
                            // Respect explicit watched state or strictly newer manual resets.
                            if (existingRows.any { it.played }) continue
                            val newestLiveMs = existingRows.maxOf { it.lastPlayedMs }
                            if (newestLiveMs > 0L && snap.updatedAtMs > 0L && newestLiveMs > snap.updatedAtMs + 15_000L) {
                                continue
                            }
                            if (existingRows.any { it.ticks >= snap.positionTicks }) continue
                            for (row in existingRows) {
                                db.execSQL(
                                    "UPDATE UserData SET PlaybackPositionTicks = ?, Played = 0, LastPlayedDate = ? WHERE ItemId = ? AND UserId = ? AND CustomDataKey = ?",
                                    arrayOf<Any>(snap.positionTicks, snapIso, rawItemId, rawUserId, row.rawKey)
                                )
                            }
                            restored++
                        } else {
                            db.execSQL(
                                "INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) VALUES (?, ?, ?, 0, ?, 1, ?, 0, NULL)",
                                arrayOf<Any>(rawItemId, rawUserId, iNorm, snapIso, snap.positionTicks)
                            )
                            restored++
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                executePragma(db, "PRAGMA wal_checkpoint(TRUNCATE);")
            } catch (t: Throwable) {
                Log.w(TAG, "Crash playback snapshot restore skipped: ${t.message}")
                return 0
            } finally {
                try { db?.close() } catch (_: Throwable) {}
            }
        }
        synchronized(CRASH_LOCK) {
            file.delete()
        }
        if (restored > 0) {
            Log.i(TAG, "Restored $restored interrupted playback position(s) from crash snapshot.")
        }
        return restored
    }

    data class SidecarIds(
        val tmdbId: String? = null,
        val imdbId: String? = null,
        val tvdbId: String? = null
    )

    data class PreservedState(
        val normalizedUserId: String,
        val rawUserId: String,
        val tmdbId: String?,
        val imdbId: String?,
        val tvdbId: String?,
        val canonicalTitleKey: String?,
        val normalizedTitle: String,
        val productionYear: Int?,
        val isEpisode: Boolean,
        val seasonNumber: Int?,
        val episodeNumber: Int?,
        val playbackPositionTicks: Long,
        val played: Boolean,
        val playCount: Int,
        val isFavorite: Boolean,
        val lastPlayedDate: String?,
        val primaryCustomDataKey: String,
        val edition: String? = null
    )

    data class DbSyncSummary(
        val preservedKeysWritten: Int = 0,
        val retentionExtendedRows: Int = 0,
        val itemsRestoredInDb: Int = 0
    )

    data class HttpSyncSummary(
        val usersChecked: Int = 0,
        val itemsEvaluated: Int = 0,
        val progressRestoredCount: Int = 0,
        val playedMarkedCount: Int = 0,
        val failures: Int = 0
    )

    private data class HistoricalItemInfo(
        val itemId: String,
        val name: String,
        val path: String?,
        val year: Int?,
        val seriesName: String?,
        val seasonNumber: Int?,
        val episodeNumber: Int?,
        val isEpisode: Boolean,
        val tmdbId: String?,
        val imdbId: String?,
        val tvdbId: String?,
        val edition: String? = null
    )

    private data class DetachedRow(
        val userId: String,
        val customDataKey: String,
        val playbackPositionTicks: Long,
        val played: Boolean,
        val playCount: Int,
        val isFavorite: Boolean,
        val lastPlayedDate: String?,
        val retentionDate: String?
    )

    internal class UserHistoryIndex(
        val byTmdb: HashMap<String, MutableList<PreservedState>> = HashMap(),
        val byImdb: HashMap<String, MutableList<PreservedState>> = HashMap(),
        val byTvdb: HashMap<String, MutableList<PreservedState>> = HashMap(),
        val byCanonicalKey: HashMap<String, PreservedState> = HashMap(),
        val movieByTitleOnly: HashMap<String, MutableList<PreservedState>> = HashMap()
    )

    /**
     * Writes standard `.nfo` provider sidecars next to imported movies/shows so Jellyfin retains
     * exact TMDB identity even during offline scans or subsequent file renames.
     */
    @JvmStatic
    fun writeImportNfoSidecar(
        destFolder: File?,
        finalDestFile: File?,
        metadata: MovieMetadata?,
        title: String?,
        year: Int,
        isTv: Boolean
    ) {
        if (destFolder == null || !destFolder.exists()) return
        val effectiveTitle = metadata?.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: title?.trim()?.takeIf { it.isNotEmpty() }
            ?: return
        val effectiveYear = if (metadata != null && metadata.year > 1800) metadata.year else year
        val tmdbId = metadata?.tmdbId ?: -1L

        try {
            if (isTv) {
                // destFolder is ".../Show Name (Year)/Season 01"; write show NFO in series root if TMDB exists.
                val showDir = destFolder.parentFile ?: destFolder
                val tvShowNfo = File(showDir, "tvshow.nfo")
                if (!tvShowNfo.exists() && tmdbId > 0L) {
                    val xml = buildXmlNfo("tvshow", effectiveTitle, effectiveYear, tmdbId)
                    writeUtf8File(tvShowNfo, xml)
                }
            } else {
                val movieNfo = File(destFolder, "movie.nfo")
                if (!movieNfo.exists()) {
                    val xml = buildXmlNfo("movie", effectiveTitle, effectiveYear, tmdbId)
                    writeUtf8File(movieNfo, xml)
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Skipped writing NFO sidecar in ${destFolder.absolutePath}: ${t.message}")
        }
    }

    private fun buildXmlNfo(rootTag: String, title: String, year: Int, tmdbId: Long): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\"?>\n")
        sb.append("<").append(rootTag).append(">\n")
        sb.append("  <title>").append(escapeXml(title)).append("</title>\n")
        if (year > 1800) {
            sb.append("  <year>").append(year).append("</year>\n")
        }
        if (tmdbId > 0) {
            sb.append("  <tmdbid>").append(tmdbId).append("</tmdbid>\n")
            sb.append("  <uniqueid type=\"tmdb\" default=\"true\">").append(tmdbId).append("</uniqueid>\n")
        }
        sb.append("</").append(rootTag).append(">\n")
        return sb.toString()
    }

    /**
     * Called when Jellyfin server is stopped (e.g., before server launch or DB backup):
     * 1. Extends retention on detached `UserData` rows so progress is never auto-purged.
     * 2. Preserves canonical title/year and provider keys onto Jellyfin's native `PLACEHOLDER` item.
     * 3. Restores `UserData` onto newly re-added `BaseItems` rows with `0` live progress.
     */
    @JvmStatic
    @JvmOverloads
    fun preserveAndRestorePlaybackInDbLocked(
        context: Context?,
        dbFileOverride: File? = null,
        allowDuringStartingState: Boolean = false
    ): DbSyncSummary {
        val dbFile = dbFileOverride ?: JellyfinApiClient.resolveJellyfinDatabaseFile(context)
        if (!dbFile.exists() || !dbFile.isFile || dbFile.length() == 0L) {
            return DbSyncSummary()
        }
        if (JellyfinApiClient.isDatabaseWriteBlocked(allowDuringStartingState)) {
            Log.d(TAG, "Skipping direct UserData DB sync while Jellyfin process is active.")
            return DbSyncSummary()
        }

        synchronized(DB_SYNC_LOCK) {
            if (JellyfinApiClient.isDatabaseWriteBlocked(allowDuringStartingState)) return DbSyncSummary()
            var db: SQLiteDatabase? = null
            try {
                db = SQLiteDatabase.openDatabase(
                    dbFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                )
                executePragma(db, "PRAGMA busy_timeout = 3000;")
                if (!tableExists(db, "UserData") || !tableExists(db, "BaseItems")) {
                    return DbSyncSummary()
                }

                val hasPlaceholder = queryExists(
                    db,
                    "SELECT 1 FROM BaseItems WHERE Id = ? LIMIT 1",
                    arrayOf(PLACEHOLDER_ITEM_ID)
                )
                val futureRetention = JellyfinApiClient.formatJellyfinUtcTimestamp(
                    System.currentTimeMillis() + EXTENDED_RETENTION_MILLIS
                )

                var retentionExtended = 0
                var preservedWritten = 0
                var itemsRestored = 0

                val providersByItem = readProvidersMap(db)
                val baseItems = readBaseMediaItems(db, providersByItem)
                val historyByUser = LinkedHashMap<String, UserHistoryIndex>()
                val existingAttached = HashMap<String, PreservedState>() // "$normUser|$itemIdLower"
                val detachedRows = ArrayList<DetachedRow>()

                readAllUserDataIntoIndexes(
                    db = db,
                    baseItems = baseItems,
                    historyByUser = historyByUser,
                    existingAttached = existingAttached,
                    detachedOut = detachedRows
                )

                db.beginTransaction()
                try {
                    if (hasPlaceholder) {
                        // Step A: Extend detached retention dates so deleted items never lose UserData.
                        for (row in detachedRows) {
                            if (row.playbackPositionTicks > 0L || row.played || row.isFavorite || row.playCount > 0) {
                                if (row.retentionDate == null || row.retentionDate < futureRetention) {
                                    db.execSQL(
                                        "UPDATE UserData SET RetentionDate = ? WHERE ItemId = ? AND UserId = ? AND CustomDataKey = ?",
                                        arrayOf<Any>(futureRetention, PLACEHOLDER_ITEM_ID, row.userId, row.customDataKey)
                                    )
                                    retentionExtended++
                                }
                            }
                        }

                        // Step B: Persist canonical Fishbowl & provider detached fallback keys onto PLACEHOLDER.
                        val detachedLookup = HashMap<String, DetachedRow>()
                        for (row in detachedRows) {
                            detachedLookup["${normalizeUuid(row.userId)}|${row.customDataKey}"] = row
                        }

                        for (attached in existingAttached.values) {
                            val hasContent = attached.playbackPositionTicks > 0L || attached.played || attached.isFavorite
                            val hasTimestamp = parseIsoTimestampMs(attached.lastPlayedDate) > 0L
                            if (!hasContent && !hasTimestamp) continue
                            val keysToEnsure = LinkedHashSet<String>()
                            attached.tmdbId?.let { keysToEnsure.add(it) }
                            attached.imdbId?.let { keysToEnsure.add(it) }
                            attached.tvdbId?.let { keysToEnsure.add(it) }
                            attached.canonicalTitleKey?.let { keysToEnsure.add(it) }

                            for (key in keysToEnsure) {
                                val mapKey = "${attached.normalizedUserId}|$key"
                                val cur = detachedLookup[mapKey]
                                if (cur == null) {
                                    if (!hasContent) continue
                                    db.execSQL(
                                        "INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                        arrayOf<Any?>(
                                            PLACEHOLDER_ITEM_ID,
                                            attached.rawUserId,
                                            key,
                                            if (attached.isFavorite) 1 else 0,
                                            attached.lastPlayedDate,
                                            attached.playCount,
                                            attached.playbackPositionTicks,
                                            if (attached.played) 1 else 0,
                                            futureRetention
                                        )
                                    )
                                    detachedLookup[mapKey] = DetachedRow(
                                        attached.rawUserId,
                                        key,
                                        attached.playbackPositionTicks,
                                        attached.played,
                                        attached.playCount,
                                        attached.isFavorite,
                                        attached.lastPlayedDate,
                                        futureRetention
                                    )
                                    preservedWritten++
                                } else if (isStateSuperior(attached, cur)) {
                                    val attachedTs = parseIsoTimestampMs(attached.lastPlayedDate)
                                    val curTs = parseIsoTimestampMs(cur.lastPlayedDate)
                                    val attachedNewer = attachedTs > 0L && curTs > 0L && attachedTs > curTs
                                    val curNewer = attachedTs > 0L && curTs > 0L && curTs > attachedTs
                                    val mergedPlayed = when {
                                        attachedNewer -> attached.played
                                        curNewer -> cur.played
                                        else -> attached.played
                                    }
                                    val mergedFav = attached.isFavorite || cur.isFavorite
                                    val mergedTicks = when {
                                        attachedNewer -> attached.playbackPositionTicks
                                        curNewer -> cur.playbackPositionTicks
                                        else -> maxOf(attached.playbackPositionTicks, cur.playbackPositionTicks)
                                    }
                                    val mergedCount = maxOf(attached.playCount, cur.playCount)
                                    val mergedDate = pickMoreRecentTimestamp(attached.lastPlayedDate, cur.lastPlayedDate)
                                    db.execSQL(
                                        "UPDATE UserData SET PlaybackPositionTicks = ?, Played = ?, PlayCount = ?, IsFavorite = ?, LastPlayedDate = COALESCE(?, LastPlayedDate), RetentionDate = ? WHERE ItemId = ? AND UserId = ? AND CustomDataKey = ?",
                                        arrayOf<Any?>(
                                            mergedTicks,
                                            if (mergedPlayed) 1 else 0,
                                            mergedCount,
                                            if (mergedFav) 1 else 0,
                                            mergedDate,
                                            futureRetention,
                                            PLACEHOLDER_ITEM_ID,
                                            cur.userId,
                                            key
                                        )
                                    )
                                    preservedWritten++
                                }
                            }
                        }
                    }

                    // Step C: Re-attach preserved progress onto newly added DB BaseItems missing progress.
                    val userRows = readUsersRaw(db)
                    for ((normUser, rawUserId) in userRows) {
                        val userHistory = historyByUser[normUser] ?: continue
                        for (item in baseItems.values) {
                            val existing = existingAttached["$normUser|${normalizeUuid(item.itemId)}"]
                            if (existing != null && (existing.played || existing.playbackPositionTicks > 0L)) {
                                continue
                            }

                            val candidate = findBestMatchInHistory(
                                history = userHistory,
                                tmdbId = item.tmdbId,
                                imdbId = item.imdbId,
                                tvdbId = item.tvdbId,
                                title = item.seriesName ?: item.name,
                                year = item.year,
                                isEpisode = item.isEpisode,
                                seasonNumber = item.seasonNumber,
                                episodeNumber = item.episodeNumber,
                                edition = item.edition
                            ) ?: continue

                            if (!candidate.played && candidate.playbackPositionTicks <= 0L) continue
                            if (existing != null && !isCandidateMoreRecentThanLive(
                                    candidate,
                                    existing.playbackPositionTicks,
                                    existing.played,
                                    existing.lastPlayedDate,
                                    existing.playCount
                                )
                            ) {
                                continue
                            }

                            val targetKey = item.tmdbId
                                ?: item.imdbId
                                ?: candidate.canonicalTitleKey
                                ?: normalizeUuid(item.itemId)

                            if (existing == null) {
                                db.execSQL(
                                    "INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL)",
                                    arrayOf<Any?>(
                                        item.itemId,
                                        rawUserId,
                                        targetKey,
                                        if (candidate.isFavorite) 1 else 0,
                                        candidate.lastPlayedDate,
                                        candidate.playCount,
                                        candidate.playbackPositionTicks,
                                        if (candidate.played) 1 else 0
                                    )
                                )
                            } else {
                                db.execSQL(
                                    "UPDATE UserData SET PlaybackPositionTicks = ?, Played = ?, PlayCount = ?, IsFavorite = ?, LastPlayedDate = COALESCE(?, LastPlayedDate) WHERE ItemId = ? AND UserId = ? AND CustomDataKey = ?",
                                    arrayOf<Any?>(
                                        candidate.playbackPositionTicks,
                                        if (candidate.played) 1 else 0,
                                        candidate.playCount,
                                        if (candidate.isFavorite) 1 else 0,
                                        candidate.lastPlayedDate,
                                        item.itemId,
                                        rawUserId,
                                        existing.primaryCustomDataKey
                                    )
                                )
                            }
                            itemsRestored++
                        }
                    }

                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }

                executePragma(db, "PRAGMA wal_checkpoint(TRUNCATE);")
                return DbSyncSummary(preservedWritten, retentionExtended, itemsRestored)
            } catch (t: Throwable) {
                Log.w(TAG, "Direct UserData sync error: ${t.message}")
                return DbSyncSummary()
            } finally {
                try {
                    db?.close()
                } catch (_: Throwable) {}
            }
        }
    }

    /**
     * Captures live item playback progress in memory immediately prior to a destructive
     * full scan so items deleted on disk remain matchable before DB detachment/WAL flush.
     * No duplicate database or disk file is created.
     */
    @JvmStatic
    fun captureLiveApiSnapshotBeforeRefresh(context: Context) {
        try {
            val usersRes = JellyfinApiClient.getUsers(context)
            if (!usersRes.success) return
            for (user in usersRes.data.orEmpty()) {
                val itemsRes = JellyfinApiClient.getUserItems(context, user.id, "Movie,Episode")
                if (!itemsRes.success) continue
                val normUser = normalizeUuid(user.id)
                val idx = liveSessionHistory.getOrPut(normUser) { UserHistoryIndex() }
                for (item in itemsRes.data.orEmpty()) {
                    if (!item.played && item.playbackPositionTicks <= 0L && !item.isFavorite) continue
                    val isEp = item.type.endsWith(".Episode", ignoreCase = true) ||
                        "Episode".equals(item.type, ignoreCase = true)
                    val sidecar = extractIdsFromPathAndNfo(item.path)
                    val tmdbId = item.providerIds["Tmdb"]?.trim()?.takeIf { it.isNotEmpty() } ?: sidecar.tmdbId
                    val imdbId = item.providerIds["Imdb"]?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: sidecar.imdbId
                    val tvdbId = item.providerIds["Tvdb"]?.trim()?.takeIf { it.isNotEmpty() } ?: sidecar.tvdbId
                    val parsed = parseTitleAndYearFallback(item.name, item.path, item.productionYear)
                    val title = item.seriesName ?: parsed.first
                    val year = parsed.second
                    val edition = if (isEp) null else extractEditionTag(item.name, item.path)
                    val canonical = buildCanonicalKey(title, year, isEp, item.seasonNumber, item.episodeNumber, edition)
                    val state = PreservedState(
                        normalizedUserId = normUser,
                        rawUserId = user.id,
                        tmdbId = tmdbId,
                        imdbId = imdbId,
                        tvdbId = tvdbId,
                        canonicalTitleKey = canonical,
                        normalizedTitle = normalizeTitle(title),
                        productionYear = year,
                        isEpisode = isEp,
                        seasonNumber = item.seasonNumber,
                        episodeNumber = item.episodeNumber,
                        playbackPositionTicks = item.playbackPositionTicks,
                        played = item.played,
                        playCount = item.playCount,
                        isFavorite = item.isFavorite,
                        lastPlayedDate = item.lastPlayedDate,
                        primaryCustomDataKey = tmdbId ?: imdbId ?: canonical ?: item.id,
                        edition = edition
                    )
                    indexAttachedState(idx, state)
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Live API snapshot capture skipped: ${t.message}")
        }
    }

    /**
     * Synchronizes preserved Jellyfin playback history onto newly scanned/re-added items
     * while the Jellyfin server is live using Jellyfin REST APIs + read-only `jellyfin.db` lookup.
     */
    @JvmStatic
    @JvmOverloads
    fun syncProgressAfterLibraryScan(
        context: Context,
        changedPaths: Collection<String>? = null
    ): HttpSyncSummary {
        val usersRes = JellyfinApiClient.getUsers(context)
        if (!usersRes.success) {
            return HttpSyncSummary()
        }
        val users = usersRes.data.orEmpty()
        if (users.isEmpty()) {
            return HttpSyncSummary()
        }

        val historyByUser = loadCombinedUserHistoryReadOnly(context)
        if (historyByUser.isEmpty()) {
            return HttpSyncSummary(usersChecked = users.size)
        }

        val filterSet = changedPaths
            ?.map { normalizePathForCompare(it) }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }

        var evaluated = 0
        var restoredProgress = 0
        var markedPlayed = 0
        var failures = 0

        for (user in users) {
            val userHistory = historyByUser[normalizeUuid(user.id)] ?: continue
            val itemsRes = JellyfinApiClient.getUserItems(context, user.id, "Movie,Episode")
            if (!itemsRes.success) {
                failures++
                continue
            }

            for (item in itemsRes.data.orEmpty()) {
                if (filterSet != null && item.path != null) {
                    val itemPath = normalizePathForCompare(item.path)
                    val pathMatches = filterSet.any { p ->
                        itemPath == p || itemPath.startsWith("$p/") || p.startsWith("$itemPath/")
                    }
                    if (!pathMatches) continue
                }

                evaluated++
                if (item.played || item.playbackPositionTicks > 0L) {
                    continue
                }

                val isEp = item.type.endsWith(".Episode", ignoreCase = true) ||
                    "Episode".equals(item.type, ignoreCase = true)
                val sidecar = extractIdsFromPathAndNfo(item.path)
                val tmdbId = item.providerIds["Tmdb"]?.trim()?.takeIf { it.isNotEmpty() } ?: sidecar.tmdbId
                val imdbId = item.providerIds["Imdb"]?.trim()?.takeIf { it.isNotEmpty() } ?: sidecar.imdbId
                val tvdbId = item.providerIds["Tvdb"]?.trim()?.takeIf { it.isNotEmpty() } ?: sidecar.tvdbId
                val fallbackParsed = parseTitleAndYearFallback(item.name, item.path, item.productionYear)
                val targetEdition = if (isEp) null else extractEditionTag(item.name, item.path)

                val match = findBestMatchInHistory(
                    history = userHistory,
                    tmdbId = tmdbId,
                    imdbId = imdbId,
                    tvdbId = tvdbId,
                    title = item.seriesName ?: fallbackParsed.first,
                    year = fallbackParsed.second,
                    isEpisode = isEp,
                    seasonNumber = item.seasonNumber,
                    episodeNumber = item.episodeNumber,
                    edition = targetEdition
                ) ?: continue

                if (!isCandidateMoreRecentThanLive(
                        match,
                        item.playbackPositionTicks,
                        item.played,
                        item.lastPlayedDate,
                        item.playCount
                    )
                ) {
                    continue
                }

                val directRes = JellyfinApiClient.updateUserItemData(
                    context = context,
                    userId = user.id,
                    itemId = item.id,
                    playbackPositionTicks = match.playbackPositionTicks,
                    played = match.played,
                    playCount = match.playCount,
                    isFavorite = match.isFavorite,
                    lastPlayedDate = match.lastPlayedDate
                )

                if (directRes.success) {
                    if (match.played) markedPlayed++ else restoredProgress++
                } else if (match.played) {
                    val markRes = JellyfinApiClient.markItemPlayed(context, user.id, item.id, true)
                    if (markRes.success) {
                        markedPlayed++
                    } else {
                        failures++
                    }
                } else if (match.playbackPositionTicks > 0L) {
                    val progRes = JellyfinApiClient.reportPlaybackProgress(
                        context = context,
                        userId = user.id,
                        itemId = item.id,
                        positionTicks = match.playbackPositionTicks,
                        isPaused = true
                    )
                    val stopRes = JellyfinApiClient.stopPlaybackWithProgress(
                        context = context,
                        userId = user.id,
                        itemId = item.id,
                        positionTicks = match.playbackPositionTicks
                    )
                    if (progRes.success || stopRes.success) {
                        restoredProgress++
                    } else {
                        failures++
                    }
                }
            }
        }

        return HttpSyncSummary(
            usersChecked = users.size,
            itemsEvaluated = evaluated,
            progressRestoredCount = restoredProgress,
            playedMarkedCount = markedPlayed,
            failures = failures
        )
    }

    @JvmOverloads
    internal fun findBestMatchInHistory(
        history: UserHistoryIndex,
        tmdbId: String?,
        imdbId: String?,
        tvdbId: String?,
        title: String?,
        year: Int?,
        isEpisode: Boolean,
        seasonNumber: Int?,
        episodeNumber: Int?,
        edition: String? = null
    ): PreservedState? {
        val targetEdition = if (isEpisode) null else (edition ?: extractEditionTag(title, null))
        if (!isEpisode) {
            tmdbId?.let { id ->
                selectEditionCompatibleMatch(history.byTmdb[id], targetEdition)?.let { return it }
            }
            imdbId?.let { id ->
                selectEditionCompatibleMatch(history.byImdb[id.lowercase(Locale.US)], targetEdition)?.let { return it }
            }
        }

        val canonical = buildCanonicalKey(
            title = title,
            year = year,
            isEpisode = isEpisode,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            edition = targetEdition
        )
        if (canonical != null) {
            history.byCanonicalKey[canonical]?.let { match ->
                if (areEditionsCompatible(targetEdition, match.edition)) {
                    return match
                }
            }
        }

        if (isEpisode) {
            // Episodes distinguish via series+season+episode; never match series-level provider ID alone.
            return null
        }

        // Strict disambiguation fallback when candidate lacks a release year:
        // only allow match if ALL edition-compatible historical records for this title share ONE unambiguous movie.
        if (year == null || year <= 1800) {
            val normTitle = normalizeTitle(title)
            if (normTitle.isNotEmpty()) {
                val candidates = history.movieByTitleOnly[normTitle]
                    .orEmpty()
                    .filter { areEditionsCompatible(targetEdition, it.edition) }
                if (candidates.isEmpty()) return null
                val distinctYears = candidates.map { it.productionYear?.takeIf { y -> y > 1800 } }.distinct()
                val distinctTmdbs = candidates.mapNotNull { it.tmdbId }.distinct()
                if (candidates.size == 1 || (distinctYears.size == 1 && distinctTmdbs.size <= 1)) {
                    return candidates.maxWithOrNull { a, b -> compareStates(a, b) }
                }
            }
        }
        return null
    }

    internal fun extractIdsFromPathAndNfo(mediaPath: String?): SidecarIds {
        if (mediaPath.isNullOrBlank()) return SidecarIds()
        var tmdb = extractRegexGroup(PATH_TMDB_REGEX, mediaPath)
        var imdb = extractRegexGroup(PATH_IMDB_REGEX, mediaPath)?.lowercase(Locale.US)
        var tvdb = extractRegexGroup(PATH_TVDB_REGEX, mediaPath)

        if (tmdb != null && imdb != null) {
            return SidecarIds(tmdb, imdb, tvdb)
        }

        try {
            val mediaFile = File(mediaPath)
            val parent = mediaFile.parentFile ?: return SidecarIds(tmdb, imdb, tvdb)
            val baseName = mediaFile.nameWithoutExtension
            val candidateNfoFiles = listOfNotNull(
                if (baseName.isNotEmpty()) File(parent, "$baseName.nfo") else null,
                File(parent, "movie.nfo"),
                File(parent, "tvshow.nfo"),
                parent.parentFile?.let { File(it, "tvshow.nfo") }
            )
            for (nfo in candidateNfoFiles) {
                if (!nfo.exists() || !nfo.isFile) continue
                val parsed = parseNfoFile(nfo)
                if (tmdb == null) tmdb = parsed.tmdbId
                if (imdb == null) imdb = parsed.imdbId
                if (tvdb == null) tvdb = parsed.tvdbId
                if (tmdb != null && imdb != null) break
            }
        } catch (t: Throwable) {
            Log.d(TAG, "NFO read skipped for $mediaPath: ${t.message}")
        }

        return SidecarIds(tmdb, imdb, tvdb)
    }

    @JvmStatic
    fun parseNfoFile(nfoFile: File): SidecarIds {
        var tmdb: String? = null
        var imdb: String? = null
        var tvdb: String? = null
        try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val parser = factory.newPullParser()
            FileInputStream(nfoFile).use { fis ->
                parser.setInput(InputStreamReader(fis, StandardCharsets.UTF_8))
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        val tag = parser.name?.lowercase(Locale.US) ?: ""
                        when (tag) {
                            "tmdbid" -> {
                                val text = safeNextText(parser)
                                if (text.all { it.isDigit() } && text.isNotEmpty()) tmdb = text
                            }
                            "imdbid" -> {
                                val text = safeNextText(parser).lowercase(Locale.US)
                                if (text.startsWith("tt")) imdb = text
                            }
                            "tvdbid" -> {
                                val text = safeNextText(parser)
                                if (text.all { it.isDigit() } && text.isNotEmpty()) tvdb = text
                            }
                            "id" -> {
                                val text = safeNextText(parser).lowercase(Locale.US)
                                if (text.startsWith("tt") && imdb == null) imdb = text
                            }
                            "uniqueid" -> {
                                val attrType = parser.getAttributeValue(null, "type")?.lowercase(Locale.US)
                                val text = safeNextText(parser)
                                when (attrType) {
                                    "tmdb" -> if (text.isNotEmpty() && text.all { it.isDigit() }) tmdb = text
                                    "imdb" -> if (text.lowercase(Locale.US).startsWith("tt")) imdb = text.lowercase(Locale.US)
                                    "tvdb" -> if (text.isNotEmpty() && text.all { it.isDigit() }) tvdb = text
                                }
                            }
                        }
                    }
                    event = parser.next()
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Malformed or unreadable NFO ${nfoFile.name}: ${t.message}")
        }
        return SidecarIds(tmdb, imdb, tvdb)
    }

    @JvmOverloads
    internal fun buildCanonicalKey(
        title: String?,
        year: Int?,
        isEpisode: Boolean,
        seasonNumber: Int?,
        episodeNumber: Int?,
        edition: String? = null
    ): String? {
        val norm = normalizeTitle(title)
        if (norm.isEmpty()) return null
        val safeYear = if (year != null && year > 1800) year else 0
        return if (isEpisode && seasonNumber != null && episodeNumber != null) {
            "$KEY_EPISODE_PREFIX$norm|$safeYear|s${seasonNumber}e${episodeNumber}"
        } else {
            val cleanEd = normalizeEditionToken(edition)
            if (cleanEd != null) {
                "$KEY_MOVIE_PREFIX$norm|$safeYear$EDITION_KEY_MARKER$cleanEd"
            } else {
                "$KEY_MOVIE_PREFIX$norm|$safeYear"
            }
        }
    }

    /**
     * Extracts canonical cut/edition metadata (`Director's Cut`, `Extended`, `Theatrical`, `Unrated`,
     * `{edition-...}`) while ignoring codec/resolution/provider tags so alternate cuts never collide.
     */
    @JvmStatic
    @JvmOverloads
    fun extractEditionTag(rawTitle: String?, rawPath: String? = null): String? {
        val sources = listOfNotNull(
            rawTitle?.trim()?.takeIf { it.isNotEmpty() },
            rawPath?.trim()?.takeIf { it.isNotEmpty() }?.let { File(it).nameWithoutExtension },
            rawPath?.trim()?.takeIf { it.isNotEmpty() }?.let { File(it).parentFile?.name }
        )
        for (src in sources) {
            val segMatcher = SEGMENT_TAG_REGEX.matcher(src)
            while (segMatcher.find()) {
                val seg = segMatcher.group(1) ?: segMatcher.group(2) ?: segMatcher.group(3) ?: continue
                if (seg.startsWith("edition-", ignoreCase = true)) {
                    val norm = normalizeEditionToken(seg.substring("edition-".length))
                    if (norm != null) return norm
                }
                val mw = MULTIWORD_EDITION_REGEX.matcher(seg)
                if (mw.find()) {
                    val norm = normalizeEditionToken(mw.group(1))
                    if (norm != null) return norm
                }
                val bw = BRACKETED_EDITION_REGEX.matcher(seg)
                if (bw.find()) {
                    val norm = normalizeEditionToken(bw.group(0))
                    if (norm != null) return norm
                }
            }
            val mwOuter = MULTIWORD_EDITION_REGEX.matcher(src)
            if (mwOuter.find()) {
                val norm = normalizeEditionToken(mwOuter.group(1))
                if (norm != null) return norm
            }
        }
        return null
    }

    private fun normalizeEditionToken(raw: String?): String? {
        val clean = raw?.lowercase(Locale.US)
            ?.replace("'", "")
            ?.replace(Regex("[^a-z0-9]+"), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return when {
            clean == "director cut" || clean == "directors cut" -> "directors cut"
            clean == "extended" || clean == "extended cut" || clean == "extended edition" -> "extended"
            clean == "theatrical" || clean == "theatrical cut" || clean == "theatrical edition" -> "theatrical"
            clean == "unrated" || clean == "unrated cut" || clean == "unrated edition" -> "unrated"
            clean == "criterion" || clean == "criterion collection" -> "criterion"
            clean == "imax" || clean == "imax enhanced" -> "imax"
            else -> clean
        }
    }

    private fun areEditionsCompatible(targetEdition: String?, histEdition: String?): Boolean {
        val a = normalizeEditionToken(targetEdition)
        val b = normalizeEditionToken(histEdition)
        return a == b
    }

    private fun selectEditionCompatibleMatch(
        candidates: List<PreservedState>?,
        targetEdition: String?
    ): PreservedState? {
        if (candidates.isNullOrEmpty()) return null
        return candidates
            .filter { areEditionsCompatible(targetEdition, it.edition) }
            .maxWithOrNull { a, b -> compareStates(a, b) }
    }

    @JvmStatic
    fun normalizeTitle(rawTitle: String?): String {
        if (rawTitle.isNullOrBlank()) return ""
        val withoutBrackets = TAG_BRACKET_REGEX.matcher(rawTitle).replaceAll(" ")
        val withoutEditions = MULTIWORD_EDITION_REGEX.matcher(withoutBrackets).replaceAll(" ").trim()
        val parsed = try {
            val p = MovieFilenameParser.parse(withoutEditions)
            if (!p.title.isNullOrBlank() && !"Unknown Movie".equals(p.title, ignoreCase = true) &&
                !"Unknown Series".equals(p.title, ignoreCase = true)
            ) {
                p.title
            } else {
                withoutEditions
            }
        } catch (_: Throwable) {
            withoutEditions
        }
        val cleaned = TAG_BRACKET_REGEX.matcher(parsed).replaceAll(" ").lowercase(Locale.US)
        return NON_ALNUM_REGEX.matcher(cleaned).replaceAll(" ").trim()
    }

    private fun loadCombinedUserHistoryReadOnly(context: Context): Map<String, UserHistoryIndex> {
        val combined = LinkedHashMap<String, UserHistoryIndex>()
        for ((uid, memIdx) in liveSessionHistory) {
            val copy = UserHistoryIndex()
            copy.byTmdb.putAll(memIdx.byTmdb)
            copy.byImdb.putAll(memIdx.byImdb)
            copy.byTvdb.putAll(memIdx.byTvdb)
            copy.byCanonicalKey.putAll(memIdx.byCanonicalKey)
            for ((k, list) in memIdx.movieByTitleOnly) {
                copy.movieByTitleOnly[k] = ArrayList(list)
            }
            combined[uid] = copy
        }
        val dbHistory = loadUserHistoryReadOnly(context)
        for ((uid, dbIdx) in dbHistory) {
            val target = combined.getOrPut(uid) { UserHistoryIndex() }
            dbIdx.byTmdb.forEach { (k, list) -> list.forEach { mergeListCandidate(target.byTmdb, k, it) } }
            dbIdx.byImdb.forEach { (k, list) -> list.forEach { mergeListCandidate(target.byImdb, k, it) } }
            dbIdx.byTvdb.forEach { (k, list) -> list.forEach { mergeListCandidate(target.byTvdb, k, it) } }
            dbIdx.byCanonicalKey.forEach { (k, v) -> mergeInto(target.byCanonicalKey, k, v) }
            for ((k, list) in dbIdx.movieByTitleOnly) {
                val destList = target.movieByTitleOnly.getOrPut(k) { ArrayList() }
                destList.addAll(list)
            }
        }
        return combined
    }

    private fun loadUserHistoryReadOnly(context: Context): Map<String, UserHistoryIndex> {
        val dbFile = JellyfinApiClient.resolveJellyfinDatabaseFile(context)
        if (!dbFile.exists() || !dbFile.isFile || dbFile.length() == 0L) {
            return emptyMap()
        }
        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            if (!tableExists(db, "UserData") || !tableExists(db, "BaseItems")) {
                emptyMap()
            } else {
                val providers = readProvidersMap(db)
                val items = readBaseMediaItems(db, providers)
                val historyByUser = LinkedHashMap<String, UserHistoryIndex>()
                val dummyAttached = HashMap<String, PreservedState>()
                val dummyDetached = ArrayList<DetachedRow>()
                readAllUserDataIntoIndexes(db, items, historyByUser, dummyAttached, dummyDetached)
                historyByUser
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Read-only playback history load skipped: ${t.message}")
            emptyMap()
        } finally {
            try {
                db?.close()
            } catch (_: Throwable) {}
        }
    }

    private fun readProvidersMap(db: SQLiteDatabase): Map<String, MutableMap<String, String>> {
        val out = HashMap<String, MutableMap<String, String>>()
        if (!tableExists(db, "BaseItemProviders")) return out
        db.rawQuery("SELECT ItemId, ProviderId, ProviderValue FROM BaseItemProviders", null).use { c ->
            while (c.moveToNext()) {
                val itemId = normalizeUuid(c.getString(0) ?: continue)
                val provId = c.getString(1)?.trim() ?: continue
                val provVal = c.getString(2)?.trim() ?: continue
                if (provVal.isEmpty()) continue
                out.getOrPut(itemId) { HashMap() }[provId] = provVal
            }
        }
        return out
    }

    private fun readBaseMediaItems(
        db: SQLiteDatabase,
        providers: Map<String, Map<String, String>>
    ): Map<String, HistoricalItemInfo> {
        val out = LinkedHashMap<String, HistoricalItemInfo>()
        db.rawQuery(
            "SELECT Id, Name, Path, ProductionYear, SeriesName, ParentIndexNumber, IndexNumber, Type, IsFolder, IsMovie " +
                "FROM BaseItems WHERE IsFolder = 0 AND Type != 'PLACEHOLDER'",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val rawId = c.getString(0) ?: continue
                val normId = normalizeUuid(rawId)
                val name = c.getString(1)?.trim() ?: ""
                val path = c.getString(2)?.trim()?.takeIf { it.isNotEmpty() }
                val rawYear = if (!c.isNull(3)) c.getInt(3) else null
                val seriesName = c.getString(4)?.trim()?.takeIf { it.isNotEmpty() }
                val season = if (!c.isNull(5)) c.getInt(5) else null
                val episode = if (!c.isNull(6)) c.getInt(6) else null
                val type = c.getString(7) ?: ""
                val isMovieFlag = c.getInt(9) == 1

                val isEp = type.contains(".Episode", ignoreCase = true) ||
                    (!isMovieFlag && season != null && episode != null)
                val isMovie = isMovieFlag || type.contains(".Movie", ignoreCase = true)
                if (!isEp && !isMovie) continue

                val prov = providers[normId] ?: emptyMap()
                val sidecar = extractIdsFromPathAndNfo(path)
                val parsedYear = if (rawYear != null && rawYear > 1800) rawYear else parseYearFromText(path ?: name)
                val edition = if (isEp) null else extractEditionTag(name, path)

                out[normId] = HistoricalItemInfo(
                    itemId = rawId,
                    name = name,
                    path = path,
                    year = parsedYear,
                    seriesName = seriesName,
                    seasonNumber = season,
                    episodeNumber = episode,
                    isEpisode = isEp,
                    tmdbId = prov["Tmdb"]?.trim()?.takeIf { it.isNotEmpty() } ?: sidecar.tmdbId,
                    imdbId = prov["Imdb"]?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: sidecar.imdbId,
                    tvdbId = prov["Tvdb"]?.trim()?.takeIf { it.isNotEmpty() } ?: sidecar.tvdbId,
                    edition = edition
                )
            }
        }
        return out
    }

    private fun readUsersRaw(db: SQLiteDatabase): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (!tableExists(db, "Users")) return out
        db.rawQuery("SELECT Id FROM Users", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)?.trim() ?: continue
                if (id.isNotEmpty()) out[normalizeUuid(id)] = id
            }
        }
        return out
    }

    private fun readAllUserDataIntoIndexes(
        db: SQLiteDatabase,
        baseItems: Map<String, HistoricalItemInfo>,
        historyByUser: MutableMap<String, UserHistoryIndex>,
        existingAttached: MutableMap<String, PreservedState>,
        detachedOut: MutableList<DetachedRow>
    ) {
        db.rawQuery(
            "SELECT ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate FROM UserData",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val itemId = c.getString(0) ?: continue
                val rawUserId = c.getString(1) ?: continue
                val customKey = c.getString(2) ?: ""
                val isFav = c.getInt(3) == 1
                val lastPlayed = c.getString(4)?.trim()?.takeIf { it.isNotEmpty() }
                val playCount = c.getInt(5)
                val ticks = c.getLong(6).coerceAtLeast(0L)
                val played = c.getInt(7) == 1
                val retention = c.getString(8)?.trim()?.takeIf { it.isNotEmpty() }

                val normUser = normalizeUuid(rawUserId)
                val normItem = normalizeUuid(itemId)
                val idx = historyByUser.getOrPut(normUser) { UserHistoryIndex() }

                if (PLACEHOLDER_ITEM_ID.equals(itemId, ignoreCase = true)) {
                    detachedOut.add(
                        DetachedRow(rawUserId, customKey, ticks, played, playCount, isFav, lastPlayed, retention)
                    )
                    if (!played && ticks <= 0L && !isFav) continue
                    val state = stateFromDetachedRow(normUser, rawUserId, customKey, ticks, played, playCount, isFav, lastPlayed)
                    indexDetachedState(idx, customKey, state)
                } else {
                    val info = baseItems[normItem]
                    val title = info?.seriesName ?: info?.name ?: customKey
                    val canonical = if (info != null) {
                        buildCanonicalKey(title, info.year, info.isEpisode, info.seasonNumber, info.episodeNumber, info.edition)
                    } else {
                        null
                    }
                    val state = PreservedState(
                        normalizedUserId = normUser,
                        rawUserId = rawUserId,
                        tmdbId = info?.tmdbId,
                        imdbId = info?.imdbId,
                        tvdbId = info?.tvdbId,
                        canonicalTitleKey = canonical,
                        normalizedTitle = normalizeTitle(title),
                        productionYear = info?.year,
                        isEpisode = info?.isEpisode == true,
                        seasonNumber = info?.seasonNumber,
                        episodeNumber = info?.episodeNumber,
                        playbackPositionTicks = ticks,
                        played = played,
                        playCount = playCount,
                        isFavorite = isFav,
                        lastPlayedDate = lastPlayed,
                        primaryCustomDataKey = customKey,
                        edition = info?.edition
                    )
                    existingAttached["$normUser|$normItem"] = state
                    if (played || ticks > 0L || isFav) {
                        indexAttachedState(idx, state)
                    }
                }
            }
        }
    }

    private fun stateFromDetachedRow(
        normUser: String,
        rawUserId: String,
        customKey: String,
        ticks: Long,
        played: Boolean,
        playCount: Int,
        isFav: Boolean,
        lastPlayed: String?
    ): PreservedState {
        var tmdb: String? = null
        var imdb: String? = null
        var canonical: String? = null
        var normTitle = ""
        var year: Int? = null
        var isEp = false
        var season: Int? = null
        var ep: Int? = null

        var edition: String? = null

        when {
            customKey.startsWith(KEY_MOVIE_PREFIX) -> {
                canonical = customKey
                val body = customKey.removePrefix(KEY_MOVIE_PREFIX)
                val edIdx = body.indexOf(EDITION_KEY_MARKER)
                val mainPart = if (edIdx >= 0) body.substring(0, edIdx) else body
                if (edIdx >= 0) {
                    edition = normalizeEditionToken(body.substring(edIdx + EDITION_KEY_MARKER.length))
                }
                val parts = mainPart.split('|')
                normTitle = parts.getOrNull(0) ?: ""
                year = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it > 1800 }
            }
            customKey.startsWith(KEY_EPISODE_PREFIX) -> {
                isEp = true
                canonical = customKey
                val body = customKey.removePrefix(KEY_EPISODE_PREFIX)
                val parts = body.split('|')
                normTitle = parts.getOrNull(0) ?: ""
                year = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it > 1800 }
                val se = parts.getOrNull(2) ?: ""
                val m = EPISODE_KEY_REGEX.matcher(se)
                if (m.find()) {
                    season = m.group(1)?.toIntOrNull()
                    ep = m.group(2)?.toIntOrNull()
                }
            }
            customKey.matches(Regex("^\\d+$")) -> tmdb = customKey
            customKey.lowercase(Locale.US).startsWith("tt") && customKey.drop(2).all { it.isDigit() } -> {
                imdb = customKey.lowercase(Locale.US)
            }
        }

        return PreservedState(
            normalizedUserId = normUser,
            rawUserId = rawUserId,
            tmdbId = tmdb,
            imdbId = imdb,
            tvdbId = null,
            canonicalTitleKey = canonical,
            normalizedTitle = normTitle,
            productionYear = year,
            isEpisode = isEp,
            seasonNumber = season,
            episodeNumber = ep,
            playbackPositionTicks = ticks,
            played = played,
            playCount = playCount,
            isFavorite = isFav,
            lastPlayedDate = lastPlayed,
            primaryCustomDataKey = customKey,
            edition = edition
        )
    }

    private fun indexDetachedState(idx: UserHistoryIndex, customKey: String, state: PreservedState) {
        when {
            customKey.startsWith(KEY_MOVIE_PREFIX) -> {
                mergeInto(idx.byCanonicalKey, customKey, state)
                if (state.normalizedTitle.isNotEmpty()) {
                    idx.movieByTitleOnly.getOrPut(state.normalizedTitle) { ArrayList() }.add(state)
                }
            }
            customKey.startsWith(KEY_EPISODE_PREFIX) -> {
                mergeInto(idx.byCanonicalKey, customKey, state)
            }
            state.tmdbId != null -> mergeListCandidate(idx.byTmdb, state.tmdbId, state)
            state.imdbId != null -> mergeListCandidate(idx.byImdb, state.imdbId, state)
        }
    }

    private fun indexAttachedState(idx: UserHistoryIndex, state: PreservedState) {
        if (!state.isEpisode) {
            state.tmdbId?.let { mergeListCandidate(idx.byTmdb, it, state) }
            state.imdbId?.let { mergeListCandidate(idx.byImdb, it.lowercase(Locale.US), state) }
            if (state.normalizedTitle.isNotEmpty()) {
                idx.movieByTitleOnly.getOrPut(state.normalizedTitle) { ArrayList() }.add(state)
            }
        }
        state.canonicalTitleKey?.let { mergeInto(idx.byCanonicalKey, it, state) }
    }

    private fun mergeListCandidate(
        map: MutableMap<String, MutableList<PreservedState>>,
        key: String,
        candidate: PreservedState
    ) {
        val list = map.getOrPut(key) { ArrayList() }
        val existingIdx = list.indexOfFirst { areEditionsCompatible(it.edition, candidate.edition) }
        if (existingIdx < 0) {
            list.add(candidate)
        } else if (compareStates(candidate, list[existingIdx]) > 0) {
            list[existingIdx] = candidate
        }
    }

    private fun mergeInto(map: MutableMap<String, PreservedState>, key: String, candidate: PreservedState) {
        val existing = map[key]
        if (existing == null || compareStates(candidate, existing) > 0) {
            map[key] = candidate
        }
    }

    private fun scoreState(s: PreservedState): Long {
        // Never inflate Played=1 by 1e15 over an active resume position on equal/missing timestamps.
        return s.playbackPositionTicks
    }

    /**
     * Prefers strictly newer playback timestamps before comparing progress ticks so stale history
     * never overwrites fresher watch activity or auto-marks an unwatched movie watched.
     */
    private fun compareStates(candidate: PreservedState, existing: PreservedState): Int {
        val candTs = parseIsoTimestampMs(candidate.lastPlayedDate)
        val existTs = parseIsoTimestampMs(existing.lastPlayedDate)
        if (candTs > 0L && existTs > 0L && candTs != existTs) {
            return candTs.compareTo(existTs)
        }
        val tickCmp = scoreState(candidate).compareTo(scoreState(existing))
        if (tickCmp != 0) return tickCmp
        if (candidate.played == existing.played) return 0
        // Tie-breaker: prefer unwatched only when neither timestamp proves completion later.
        return if (!candidate.played) 1 else -1
    }

    private fun isCandidateMoreRecentThanLive(
        candidate: PreservedState,
        liveTicks: Long,
        livePlayed: Boolean,
        liveLastPlayedDate: String?,
        livePlayCount: Int = 0
    ): Boolean {
        val liveTs = parseIsoTimestampMs(liveLastPlayedDate)
        val candTs = parseIsoTimestampMs(candidate.lastPlayedDate)
        if (liveTs > 0L && candTs > 0L && candTs < liveTs) {
            return false
        }
        // Protect an explicitly unmarked/reset live row from being auto-marked watched by stale history.
        if (candidate.played && !livePlayed && (livePlayCount > 0 || liveTs > 0L)) {
            if (liveTs <= 0L || candTs <= liveTs) {
                return false
            }
        }
        if (livePlayed && !candidate.played) return false
        if (liveTicks > 0L && !livePlayed && candidate.playbackPositionTicks <= liveTicks && !candidate.played) {
            return false
        }
        return true
    }

    private fun isStateSuperior(attached: PreservedState, detached: DetachedRow): Boolean {
        val attachedTs = parseIsoTimestampMs(attached.lastPlayedDate)
        val detachedTs = parseIsoTimestampMs(detached.lastPlayedDate)
        if (attachedTs > 0L && detachedTs > 0L && attachedTs < detachedTs) {
            return false
        }
        if (attachedTs > 0L && detachedTs > 0L && attachedTs > detachedTs) {
            return true
        }
        if (attached.playbackPositionTicks > detached.playbackPositionTicks) return true
        if (attached.isFavorite && !detached.isFavorite) return true
        return false
    }

    private fun pickMoreRecentTimestamp(a: String?, b: String?): String? {
        val tsA = parseIsoTimestampMs(a)
        val tsB = parseIsoTimestampMs(b)
        return when {
            tsA > 0L && tsB > 0L -> if (tsA >= tsB) a else b
            !a.isNullOrBlank() -> a
            else -> b
        }
    }

    internal fun parseIsoTimestampMs(raw: String?): Long {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return -1L
        val normalized = text.replace(Regex("\\.(\\d{3})\\d+"), ".$1")
        val patterns = arrayOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSS",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd HH:mm:ss.SSS",
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd"
        )
        for (p in patterns) {
            try {
                val fmt = SimpleDateFormat(p, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                    isLenient = false
                }
                val parsed = fmt.parse(normalized)
                if (parsed != null) return parsed.time
            } catch (_: Throwable) {}
        }
        return -1L
    }

    private fun parseTitleAndYearFallback(
        apiName: String?,
        path: String?,
        apiYear: Int?
    ): Pair<String, Int?> {
        val validApiYear = apiYear?.takeIf { it > 1800 }
        val fileOrName = path?.let { File(it).nameWithoutExtension } ?: apiName ?: ""
        val parsed = try {
            MovieFilenameParser.parse(fileOrName)
        } catch (_: Throwable) {
            null
        }
        val title = apiName?.trim()?.takeIf { it.isNotEmpty() }
            ?: parsed?.title?.takeIf { it.isNotEmpty() }
            ?: fileOrName
        val year = validApiYear ?: parsed?.year?.takeIf { it > 1800 }
        return title to year
    }

    private fun parseYearFromText(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        return try {
            val y = MovieFilenameParser.parse(File(text).name).year
            if (y > 1800) y else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun safeNextText(parser: XmlPullParser): String {
        return try {
            parser.nextText()?.trim() ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun extractRegexGroup(pattern: Pattern, input: String): String? {
        val m = pattern.matcher(input)
        return if (m.find()) m.group(1)?.trim()?.takeIf { it.isNotEmpty() } else null
    }

    private fun writeUtf8File(file: File, content: String) {
        FileOutputStream(file).use { fos ->
            fos.write(content.toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun escapeXml(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    private fun normalizeUuid(raw: String): String {
        return raw.trim().replace("-", "").lowercase(Locale.US)
    }

    private fun normalizePathForCompare(path: String): String {
        return path.trim().replace('\\', '/').trimEnd('/')
    }

    private fun tableExists(db: SQLiteDatabase, tableName: String): Boolean {
        return queryExists(db, "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1", arrayOf(tableName))
    }

    private fun queryExists(db: SQLiteDatabase, sql: String, args: Array<String>): Boolean {
        return try {
            db.rawQuery(sql, args).use { it.moveToFirst() }
        } catch (_: Throwable) {
            false
        }
    }

    private fun executePragma(db: SQLiteDatabase?, sql: String) {
        if (db == null) return
        try {
            db.rawQuery(sql, null).use { it.moveToFirst() }
        } catch (_: Throwable) {}
    }
}
