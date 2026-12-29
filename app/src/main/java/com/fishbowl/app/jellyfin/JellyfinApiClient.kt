package com.fishbowl.app.jellyfin

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.fishbowl.app.BackupRestoreManager
import com.fishbowl.app.BuildConfig
import com.fishbowl.app.JellyfinAccountManager
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.core.AppPaths
import com.fishbowl.app.process.ProcessPortHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Authenticated local HTTP client and offline API-key provisioner for Jellyfin.
 *
 * Authentication chain:
 * 1. Cached token stored in SharedPreferences.
 * 2. Read-only lookup against Jellyfin's native `ApiKeys` SQLite table.
 * 3. Credential authentication (`/Users/AuthenticateByName`) using stored local account passwords
 *    or blank default setup passwords, then promoting the session to a `"FishBowl"` API key.
 * 4. If Jellyfin is stopped, `ensureLocalApiKeyInDb` provisions a dedicated `"FishBowl"` API key
 *    directly inside `jellyfin.db` under process guards before server launch.
 */
object JellyfinApiClient {

    private const val TAG = "JellyfinApiClient"

    const val PREFS_NAME = "fishbowl_jellyfin_api"
    private const val KEY_API_TOKEN = "api_token"
    private const val ENC_TOKEN_PREFIX = "enc1:"
    private const val KEY_API_KEY_NAME = "api_key_name"
    private const val KEY_LAST_USER_ID = "last_user_id"
    private const val KEY_LAST_USERNAME = "last_username"
    private const val KEY_LAST_AUTH_STATUS = "last_auth_status"

    const val FISHBOWL_APP_NAME = "Fishbowl"
    const val FISHBOWL_API_KEY_NAME = "FishBowl"
    const val FISHBOWL_DEVICE_NAME = "Android"
    const val FISHBOWL_DEVICE_ID = "fishbowl-android-host"
    const val DEFAULT_BASE_URL = "http://127.0.0.1:8096"

    private const val CONNECT_TIMEOUT_MS = 2500
    private const val READ_TIMEOUT_MS = 10000

    private val DB_WRITE_LOCK = Any()

    @Volatile
    private var baseUrlOverride: String? = null

    @Volatile
    private var dbFileOverrideForTesting: File? = null

    @Volatile
    private var bypassProcessGuardForTesting: Boolean = false

    enum class AuthStatus {
        READY,
        AUTH_REQUIRED,
        SERVER_OFFLINE,
        FAILED
    }

    data class AuthResolution(
        val status: AuthStatus,
        val token: String? = null,
        val userId: String? = null,
        val username: String? = null,
        val message: String = ""
    )

    data class ApiResult<T>(
        val success: Boolean,
        val statusCode: Int,
        val authStatus: AuthStatus,
        val data: T? = null,
        val errorMessage: String = ""
    )

    data class MediaUpdateItem(
        val path: String,
        val updateType: String = "Created" // Created, Modified, Deleted
    )

    data class ScheduledTaskInfo(
        val id: String,
        val key: String,
        val name: String,
        val state: String,
        val currentProgressPercentage: Double?,
        val lastExecutionResultStatus: String?
    )

    data class VirtualFolderInfo(
        val name: String,
        val collectionType: String,
        val itemId: String,
        val locations: List<String>
    )

    data class ApiUserInfo(
        val id: String,
        val name: String,
        val isAdmin: Boolean
    )

    data class MediaStreamInfo @JvmOverloads constructor(
        val type: String,
        val codec: String? = null,
        val profile: String? = null,
        val language: String? = null,
        val title: String? = null,
        val displayTitle: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val bitDepth: Int? = null,
        val videoRange: String? = null,
        val videoRangeType: String? = null,
        val frameRate: Double? = null,
        val bitRate: Long? = null,
        val channels: Int? = null,
        val channelLayout: String? = null,
        val sampleRate: Int? = null,
        val isDefault: Boolean = false,
        val isForced: Boolean = false,
        val isExternal: Boolean = false,
        val index: Int? = null,
        val aspectRatio: String? = null
    )

    data class MediaSourceInfo(
        val container: String? = null,
        val path: String? = null,
        val sizeBytes: Long? = null,
        val bitrate: Long? = null,
        val runTimeTicks: Long? = null,
        val streams: List<MediaStreamInfo> = emptyList()
    )

    data class HomeMediaItem @JvmOverloads constructor(
        val id: String,
        val name: String,
        val type: String,
        val productionYear: Int? = null,
        val runTimeTicks: Long? = null,
        val overview: String? = null,
        val officialRating: String? = null,
        val communityRating: Double? = null,
        val genres: List<String> = emptyList(),
        val path: String? = null,
        val primaryImageTag: String? = null,
        val primaryImageAspectRatio: Double? = null,
        val dateCreated: String? = null,
        val childCount: Int? = null,
        val recursiveItemCount: Int? = null,
        val container: String? = null,
        val mediaSources: List<MediaSourceInfo> = emptyList(),
        val sampleEpisodeLabel: String? = null,
        val played: Boolean = false,
        val seriesId: String? = null,
        val seriesName: String? = null,
        val seasonId: String? = null,
        val seasonName: String? = null,
        val parentIndexNumber: Int? = null,
        val indexNumber: Int? = null,
        val indexNumberEnd: Int? = null,
        val seriesPrimaryImageTag: String? = null,
        val playbackPositionTicks: Long = 0L,
        val playedPercentage: Double? = null,
        val playCount: Int = 0,
        val isFavorite: Boolean = false,
        val lastPlayedDate: String? = null
    ) {
        fun isEpisode(): Boolean = type.equals("Episode", ignoreCase = true)
        fun isSeries(): Boolean = type.equals("Series", ignoreCase = true)
        fun isMovie(): Boolean = type.equals("Movie", ignoreCase = true)
        fun sizeBytes(): Long? = mediaSources.firstOrNull()?.sizeBytes?.takeIf { it > 0L }

        /**
         * Episode-specific artwork target: prefers the episode's own thumbnail,
         * falling back to the parent series artwork when no episode thumbnail exists.
         */
        fun episodeArtworkTarget(): Pair<String, String?>? {
            if (isEpisode()) {
                if (id.isNotBlank() && !primaryImageTag.isNullOrBlank()) {
                    return id to primaryImageTag
                }
                val sid = seriesId?.takeIf { it.isNotBlank() }
                if (sid != null) {
                    return sid to seriesPrimaryImageTag
                }
            }
            return if (id.isNotBlank()) id to primaryImageTag else null
        }

        fun seriesFallbackArtworkTarget(): Pair<String, String?>? {
            if (!isEpisode()) return null
            val sid = seriesId?.takeIf { it.isNotBlank() } ?: return null
            return if (sid != id) sid to seriesPrimaryImageTag else null
        }
    }

    data class RemoteImageInfo(
        val url: String,
        val providerName: String? = null,
        val type: String = "Primary",
        val width: Int? = null,
        val height: Int? = null,
        val language: String? = null,
        val communityRating: Double? = null,
        val voteCount: Int? = null
    )

    data class NowPlayingInfo @JvmOverloads constructor(
        val itemId: String,
        val name: String,
        val type: String,
        val productionYear: Int? = null,
        val seriesId: String? = null,
        val seriesName: String? = null,
        val seasonNumber: Int? = null,
        val episodeNumber: Int? = null,
        val albumId: String? = null,
        val album: String? = null,
        val artists: List<String> = emptyList(),
        val albumArtist: String? = null,
        val runTimeTicks: Long? = null,
        val primaryImageTag: String? = null,
        val seriesPrimaryImageTag: String? = null,
        val albumPrimaryImageTag: String? = null,
        val container: String? = null,
        val mediaStreams: List<MediaStreamInfo> = emptyList()
    ) {
        fun artworkTarget(): Pair<String, String?>? {
            if (type.equals("Audio", ignoreCase = true)) {
                val aid = albumId?.takeIf { it.isNotBlank() }
                if (aid != null && !albumPrimaryImageTag.isNullOrBlank()) {
                    return aid to albumPrimaryImageTag
                }
                if (itemId.isNotBlank() && !primaryImageTag.isNullOrBlank()) {
                    return itemId to primaryImageTag
                }
                if (aid != null) return aid to albumPrimaryImageTag
                return if (itemId.isNotBlank()) itemId to primaryImageTag else null
            }
            if (type.equals("Episode", ignoreCase = true)) {
                val sid = seriesId?.takeIf { it.isNotBlank() }
                if (sid != null && !seriesPrimaryImageTag.isNullOrBlank()) {
                    return sid to seriesPrimaryImageTag
                }
                if (itemId.isNotBlank() && !primaryImageTag.isNullOrBlank()) {
                    return itemId to primaryImageTag
                }
                if (sid != null) return sid to null
            }
            return if (itemId.isNotBlank()) itemId to primaryImageTag else null
        }
    }

    data class PlayStateInfo @JvmOverloads constructor(
        val isPaused: Boolean = false,
        val positionTicks: Long = 0L,
        val playMethod: String? = null,
        val isMuted: Boolean = false,
        val audioStreamIndex: Int? = null,
        val subtitleStreamIndex: Int? = null
    )

    data class TranscodingInfoDetails(
        val audioCodec: String? = null,
        val videoCodec: String? = null,
        val container: String? = null,
        val isVideoDirect: Boolean? = null,
        val isAudioDirect: Boolean? = null,
        val bitrate: Long? = null,
        val framerate: Double? = null,
        val completionPercentage: Double? = null,
        val width: Int? = null,
        val height: Int? = null,
        val audioChannels: Int? = null,
        val hardwareAccelerationType: String? = null,
        val transcodeReasons: List<String> = emptyList()
    )

    data class ClientProfileHints(
        val maxStreamingBitrate: Long? = null,
        val directPlayContainers: Set<String> = emptySet(),
        val directPlayVideoCodecs: Set<String> = emptySet(),
        val directPlayAudioCodecs: Set<String> = emptySet(),
        val directPlaySubtitles: Set<String> = emptySet(),
        val transcodingContainers: Set<String> = emptySet(),
        val externalSubtitleFormats: Set<String> = emptySet(),
        val burnInSubtitleFormats: Set<String> = emptySet()
    ) {
        val hasAnyProfileData: Boolean
            get() = maxStreamingBitrate != null ||
                directPlayContainers.isNotEmpty() ||
                directPlayVideoCodecs.isNotEmpty() ||
                directPlayAudioCodecs.isNotEmpty() ||
                directPlaySubtitles.isNotEmpty() ||
                transcodingContainers.isNotEmpty() ||
                externalSubtitleFormats.isNotEmpty() ||
                burnInSubtitleFormats.isNotEmpty()
    }

    data class SessionInfo @JvmOverloads constructor(
        val id: String,
        val deviceId: String,
        val deviceName: String,
        val client: String,
        val applicationVersion: String? = null,
        val userId: String? = null,
        val userName: String? = null,
        val remoteEndPoint: String? = null,
        val isActive: Boolean = false,
        val lastActivityDate: String? = null,
        val lastActivityEpochMs: Long? = null,
        val supportsRemoteControl: Boolean = false,
        val nowPlaying: NowPlayingInfo? = null,
        val playState: PlayStateInfo? = null,
        val transcodingVideoCodec: String? = null,
        val transcodingAudioCodec: String? = null,
        val playableMediaTypes: List<String> = emptyList(),
        val supportedCommands: List<String> = emptyList(),
        val supportsMediaControl: Boolean = false,
        val transcodingInfo: TranscodingInfoDetails? = null,
        val clientProfileHints: ClientProfileHints? = null
    )

    data class ApiUserItem(
        val id: String,
        val name: String,
        val path: String?,
        val type: String,
        val productionYear: Int?,
        val runTimeTicks: Long?,
        val providerIds: Map<String, String>,
        val played: Boolean,
        val playbackPositionTicks: Long,
        val playCount: Int,
        val isFavorite: Boolean,
        val lastPlayedDate: String?,
        val seriesName: String? = null,
        val seasonNumber: Int? = null,
        val episodeNumber: Int? = null
    )

    @JvmStatic
    fun setBaseUrlForTesting(baseUrl: String?) {
        baseUrlOverride = baseUrl?.trim()?.trimEnd('/')
    }

    @JvmStatic
    fun setDbFileForTesting(dbFile: File?) {
        dbFileOverrideForTesting = dbFile
    }

    @JvmStatic
    fun setBypassProcessGuardForTesting(bypass: Boolean) {
        bypassProcessGuardForTesting = bypass
    }

    @JvmStatic
    fun resetForTesting() {
        baseUrlOverride = null
        dbFileOverrideForTesting = null
        bypassProcessGuardForTesting = false
    }

    @JvmStatic
    fun getBaseUrl(): String {
        return baseUrlOverride?.takeIf { it.isNotEmpty() } ?: DEFAULT_BASE_URL
    }

    @JvmStatic
    fun resolveJellyfinDatabaseFile(context: Context?): File {
        val override = dbFileOverrideForTesting
        if (override != null) return override
        if (context != null) {
            AppPaths.init(context)
        }
        return AppPaths.jellyfinDbFile
    }

    @JvmStatic
    @JvmOverloads
    fun isDatabaseWriteBlocked(allowDuringStartingState: Boolean = false): Boolean {
        if (bypassProcessGuardForTesting) return false
        try {
            val jc = JellyfinController.getInstance()
            if (jc != null && (if (allowDuringStartingState) jc.hasLiveProcess() else jc.isProcessActive)) return true
        } catch (_: Throwable) {}
        try {
            if (BackupRestoreManager.isJellyfinProcessRunning(allowDuringStartingState)) return true
        } catch (_: Throwable) {}
        return try {
            ProcessPortHelper.isPortOccupied(ProcessPortHelper.JELLYFIN_PORT, 200)
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun buildMediaBrowserAuthHeader(token: String? = null): String {
        val version = try {
            BuildConfig.VERSION_NAME
        } catch (_: Throwable) {
            "1.4.11"
        }
        val sb = StringBuilder()
        sb.append("MediaBrowser Client=\"").append(FISHBOWL_APP_NAME).append('"')
        sb.append(", Device=\"").append(FISHBOWL_DEVICE_NAME).append('"')
        sb.append(", DeviceId=\"").append(FISHBOWL_DEVICE_ID).append('"')
        sb.append(", Version=\"").append(version).append('"')
        if (!token.isNullOrBlank()) {
            sb.append(", Token=\"").append(token.trim()).append('"')
        }
        return sb.toString()
    }

    @JvmStatic
    @JvmOverloads
    fun ensureLocalApiKeyIfStopped(
        context: Context?,
        dbFileOverride: File? = null,
        allowDuringStartingState: Boolean = false
    ): String? {
        val dbFile = dbFileOverride ?: resolveJellyfinDatabaseFile(context)
        return ensureLocalApiKeyInDb(dbFile, context, allowDuringStartingState)
    }

    /**
     * Inserts or returns Fishbowl's dedicated `"FishBowl"` token from Jellyfin's `ApiKeys` table.
     * Refuses writes if Jellyfin is currently running to protect SQLite consistency.
     */
    @JvmStatic
    @JvmOverloads
    fun ensureLocalApiKeyInDb(
        dbFile: File,
        context: Context? = null,
        allowDuringStartingState: Boolean = false
    ): String? {
        if (!dbFile.exists() || !dbFile.isFile || dbFile.length() == 0L) {
            return null
        }
        if (isDatabaseWriteBlocked(allowDuringStartingState)) {
            Log.w(TAG, "Refusing direct ApiKeys write while Jellyfin process is active.")
            return null
        }

        synchronized(DB_WRITE_LOCK) {
            if (isDatabaseWriteBlocked(allowDuringStartingState)) return null
            var db: SQLiteDatabase? = null
            try {
                db = SQLiteDatabase.openDatabase(
                    dbFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                )
                executePragmaIgnoreError(db, "PRAGMA busy_timeout = 3000;")
                if (!tableExists(db, "ApiKeys")) {
                    return null
                }

                querySingleString(
                    db,
                    "SELECT AccessToken FROM ApiKeys WHERE Name = ? ORDER BY Id DESC LIMIT 1",
                    arrayOf(FISHBOWL_API_KEY_NAME)
                )?.let { existing ->
                    persistToken(context, existing, null, null, AuthStatus.READY)
                    return existing
                }

                val token = generateAccessToken()
                val timestamp = formatJellyfinUtcTimestamp(System.currentTimeMillis())

                db.beginTransaction()
                try {
                    val stmt = db.compileStatement(
                        "INSERT INTO ApiKeys (DateCreated, DateLastActivity, Name, AccessToken) VALUES (?, ?, ?, ?)"
                    )
                    stmt.bindString(1, timestamp)
                    stmt.bindString(2, timestamp)
                    stmt.bindString(3, FISHBOWL_API_KEY_NAME)
                    stmt.bindString(4, token)
                    val rowId = stmt.executeInsert()
                    stmt.close()
                    if (rowId <= 0L) {
                        return null
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }

                executePragmaIgnoreError(db, "PRAGMA wal_checkpoint(TRUNCATE);")
                persistToken(context, token, null, null, AuthStatus.READY)
                Log.i(TAG, "Provisioned local FishBowl API key in jellyfin.db.")
                return token
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to provision local ApiKeys row: ${t.message}")
                return null
            } finally {
                try {
                    db?.close()
                } catch (_: Throwable) {}
            }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun readApiKeyFromDbReadOnly(context: Context?, dbFileOverride: File? = null): String? {
        val dbFile = dbFileOverride ?: resolveJellyfinDatabaseFile(context)
        if (!dbFile.exists() || !dbFile.isFile || dbFile.length() == 0L) {
            return null
        }
        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            if (!tableExists(db, "ApiKeys")) {
                null
            } else {
                val token = querySingleString(
                    db,
                    "SELECT AccessToken FROM ApiKeys WHERE Name = ? ORDER BY Id DESC LIMIT 1",
                    arrayOf(FISHBOWL_API_KEY_NAME)
                ) ?: querySingleString(
                    db,
                    "SELECT AccessToken FROM ApiKeys ORDER BY Id DESC LIMIT 1",
                    emptyArray()
                )
                if (!token.isNullOrBlank()) {
                    persistToken(context, token, null, null, AuthStatus.READY)
                }
                token
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Read-only ApiKeys lookup skipped: ${t.message}")
            null
        } finally {
            try {
                db?.close()
            } catch (_: Throwable) {}
        }
    }

    @JvmStatic
    fun getCachedToken(context: Context?): String? {
        if (context == null) return null
        val prefs = getPrefs(context)
        val raw = prefs.getString(KEY_API_TOKEN, null)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (raw.startsWith(ENC_TOKEN_PREFIX)) {
            com.fishbowl.app.security.FishbowlKeystoreCrypto.decrypt(context, raw.removePrefix(ENC_TOKEN_PREFIX))
                ?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            // Transparently migrate legacy plaintext cached token to Keystore AES-256-GCM.
            val encrypted = com.fishbowl.app.security.FishbowlKeystoreCrypto.encrypt(context, raw)
            if (!encrypted.isNullOrBlank()) {
                prefs.edit().putString(KEY_API_TOKEN, "$ENC_TOKEN_PREFIX$encrypted").apply()
            }
            raw
        }
    }

    @JvmStatic
    fun clearCachedToken(context: Context?) {
        if (context == null) return
        getPrefs(context).edit().remove(KEY_API_TOKEN).apply()
    }

    @JvmStatic
    fun getCachedUserId(context: Context?): String? {
        if (context == null) return null
        return getPrefs(context).getString(KEY_LAST_USER_ID, null)?.trim()?.takeIf { it.isNotEmpty() }
    }

    @JvmStatic
    fun getCachedUsername(context: Context?): String? {
        if (context == null) return null
        return getPrefs(context).getString(KEY_LAST_USERNAME, null)?.trim()?.takeIf { it.isNotEmpty() }
    }

    @JvmStatic
    fun getLastAuthStatus(context: Context?): AuthStatus {
        if (context == null) return AuthStatus.SERVER_OFFLINE
        val raw = getPrefs(context).getString(KEY_LAST_AUTH_STATUS, AuthStatus.SERVER_OFFLINE.name)
        return try {
            AuthStatus.valueOf(raw ?: AuthStatus.SERVER_OFFLINE.name)
        } catch (_: Throwable) {
            AuthStatus.SERVER_OFFLINE
        }
    }

    @JvmStatic
    fun isServerReachable(): Boolean {
        val resp = rawRequest("GET", "/System/Info/Public", null, null, 1500, 2000)
        return resp.code in 200..299
    }

    /**
     * Resolves a usable auth token via cached prefs, read-only DB `ApiKeys`, or
     * `/Users/AuthenticateByName` for known local accounts.
     */
    @JvmStatic
    @JvmOverloads
    fun resolveAuthToken(context: Context?, forceRefresh: Boolean = false): AuthResolution {
        if (!forceRefresh) {
            getCachedToken(context)?.let { cached ->
                return AuthResolution(
                    status = AuthStatus.READY,
                    token = cached,
                    userId = getCachedUserId(context),
                    message = "Using cached local API token."
                )
            }
        } else {
            clearCachedToken(context)
        }

        // If Jellyfin stopped before a cached token existed, provision cleanly first.
        if (!isDatabaseWriteBlocked()) {
            ensureLocalApiKeyIfStopped(context)?.let { provisioned ->
                return AuthResolution(
                    status = AuthStatus.READY,
                    token = provisioned,
                    userId = getCachedUserId(context),
                    message = "Provisioned FishBowl API key."
                )
            }
        }

        // Try read-only lookup against existing ApiKeys table (works even if live DB is readable).
        readApiKeyFromDbReadOnly(context)?.let { dbToken ->
            // Verify token works if forceRefresh was requested so stale DB tokens aren't reused silently.
            if (!forceRefresh || pingAuthenticated(dbToken)) {
                return AuthResolution(
                    status = AuthStatus.READY,
                    token = dbToken,
                    userId = getCachedUserId(context),
                    message = "Loaded API token from jellyfin.db."
                )
            }
        }

        if (!isServerReachable()) {
            persistStatus(context, AuthStatus.SERVER_OFFLINE)
            return AuthResolution(
                status = AuthStatus.SERVER_OFFLINE,
                message = "Jellyfin server is offline or unreachable."
            )
        }

        // Fall back to /Users/AuthenticateByName for registered accounts with known/blank passwords.
        if (context != null) {
            val autoAuth = tryAutoAuthenticateKnownUsers(context)
            if (autoAuth != null) {
                return autoAuth
            }
        }

        persistStatus(context, AuthStatus.AUTH_REQUIRED)
        return AuthResolution(
            status = AuthStatus.AUTH_REQUIRED,
            message = "Jellyfin authentication required. Sign in to generate a local API key."
        )
    }

    /**
     * Authenticates explicitly with username/password, stores session/persistent API token,
     * and returns the result.
     */
    @JvmStatic
    fun authenticateWithCredentials(
        context: Context?,
        username: String,
        password: String
    ): AuthResolution {
        val trimmedUser = username.trim()
        if (trimmedUser.isEmpty()) {
            return AuthResolution(AuthStatus.AUTH_REQUIRED, message = "Username is required.")
        }

        val payload = JSONObject().apply {
            put("Username", trimmedUser)
            put("Pw", password)
        }.toString()

        val resp = rawRequest("POST", "/Users/AuthenticateByName", null, payload)
        if (resp.code in 200..299 && resp.body.isNotEmpty()) {
            return try {
                val json = JSONObject(resp.body)
                val accessToken = json.optString("AccessToken", "").trim()
                val userObj = json.optJSONObject("User")
                val userId = userObj?.optString("Id", "")?.trim()?.takeIf { it.isNotEmpty() }
                val resolvedName = userObj?.optString("Name", trimmedUser)?.trim() ?: trimmedUser
                if (accessToken.isEmpty()) {
                    AuthResolution(AuthStatus.FAILED, message = "Jellyfin returned an empty access token.")
                } else {
                    val finalToken = upgradeSessionToPersistentApiKey(accessToken) ?: accessToken
                    persistToken(context, finalToken, userId, resolvedName, AuthStatus.READY)
                    AuthResolution(
                        status = AuthStatus.READY,
                        token = finalToken,
                        userId = userId,
                        username = resolvedName,
                        message = "Authenticated as $resolvedName."
                    )
                }
            } catch (t: Throwable) {
                AuthResolution(AuthStatus.FAILED, message = "Invalid auth JSON: ${t.message}")
            }
        }

        if (resp.code == 401 || resp.code == 400 || resp.code == 403) {
            persistStatus(context, AuthStatus.AUTH_REQUIRED)
            return AuthResolution(
                status = AuthStatus.AUTH_REQUIRED,
                message = "Invalid Jellyfin username or password (HTTP ${resp.code})."
            )
        }
        if (resp.code <= 0) {
            persistStatus(context, AuthStatus.SERVER_OFFLINE)
            return AuthResolution(AuthStatus.SERVER_OFFLINE, message = "Jellyfin server is offline.")
        }
        return AuthResolution(AuthStatus.FAILED, message = "Auth failed (HTTP ${resp.code}).")
    }

    @JvmStatic
    fun getSystemInfo(context: Context?): ApiResult<JSONObject> {
        return executeAuthenticated(context, "GET", "/System/Info", null) { body ->
            JSONObject(body)
        }
    }

    @JvmStatic
    fun triggerFullLibraryRefresh(context: Context?): ApiResult<Boolean> {
        return executeAuthenticated(context, "POST", "/Library/Refresh", "") {
            true
        }
    }

    @JvmStatic
    fun notifyMediaUpdated(context: Context?, updates: List<MediaUpdateItem>): ApiResult<Boolean> {
        if (updates.isEmpty()) {
            return ApiResult(true, 204, AuthStatus.READY, true, "No paths to update.")
        }
        val array = JSONArray()
        for (u in updates) {
            if (u.path.isBlank()) continue
            array.put(JSONObject().apply {
                put("Path", u.path)
                put("UpdateType", u.updateType)
            })
        }
        if (array.length() == 0) {
            return ApiResult(true, 204, AuthStatus.READY, true, "No valid paths to update.")
        }
        val body = JSONObject().put("Updates", array).toString()
        return executeAuthenticated(context, "POST", "/Library/Media/Updated", body) {
            true
        }
    }

    @JvmStatic
    fun getScheduledTasks(context: Context?): ApiResult<List<ScheduledTaskInfo>> {
        return executeAuthenticated(context, "GET", "/ScheduledTasks", null) { body ->
            val arr = if (body.isBlank()) JSONArray() else JSONArray(body)
            val result = ArrayList<ScheduledTaskInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val progress = if (obj.has("CurrentProgressPercentage") && !obj.isNull("CurrentProgressPercentage")) {
                    obj.optDouble("CurrentProgressPercentage")
                } else {
                    null
                }
                val lastExecStatus = obj.optJSONObject("LastExecutionResult")?.optString("Status", "")
                    ?.trim()?.takeIf { it.isNotEmpty() }
                result.add(
                    ScheduledTaskInfo(
                        id = obj.optString("Id", ""),
                        key = obj.optString("Key", ""),
                        name = obj.optString("Name", ""),
                        state = obj.optString("State", ""),
                        currentProgressPercentage = progress,
                        lastExecutionResultStatus = lastExecStatus
                    )
                )
            }
            result
        }
    }

    @JvmStatic
    fun getVirtualFolders(context: Context?): ApiResult<List<VirtualFolderInfo>> {
        return executeAuthenticated(context, "GET", "/Library/VirtualFolders", null) { body ->
            val arr = if (body.isBlank()) JSONArray() else JSONArray(body)
            val list = ArrayList<VirtualFolderInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val locsJson = obj.optJSONArray("Locations")
                val locations = ArrayList<String>()
                if (locsJson != null) {
                    for (j in 0 until locsJson.length()) {
                        val loc = locsJson.optString(j, "").trim()
                        if (loc.isNotEmpty()) locations.add(loc)
                    }
                }
                list.add(
                    VirtualFolderInfo(
                        name = obj.optString("Name", ""),
                        collectionType = obj.optString("CollectionType", ""),
                        itemId = obj.optString("ItemId", ""),
                        locations = locations
                    )
                )
            }
            list
        }
    }

    @JvmStatic
    @JvmOverloads
    fun addVirtualFolder(
        context: Context?,
        name: String,
        collectionType: String?,
        paths: List<String>,
        refreshLibrary: Boolean = true
    ): ApiResult<Boolean> {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Library name cannot be empty.")
        }
        val cleanPaths = paths.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanPaths.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "At least one folder path is required.")
        }
        val params = ArrayList<String>()
        params.add("name=${URLEncoder.encode(cleanName, "UTF-8")}")
        val ct = collectionType?.trim()?.lowercase(Locale.ROOT)
        if (!ct.isNullOrEmpty() && ct != "mixed") {
            params.add("collectionType=${URLEncoder.encode(ct, "UTF-8")}")
        }
        params.add("refreshLibrary=$refreshLibrary")
        for (p in cleanPaths) {
            params.add("paths=${URLEncoder.encode(p, "UTF-8")}")
        }
        val pathInfos = JSONArray()
        for (p in cleanPaths) {
            pathInfos.put(JSONObject().put("Path", p))
        }
        val libOpts = JSONObject()
            .put("Enabled", true)
            .put("EnableRealtimeMonitor", true)
            .put("PathInfos", pathInfos)
        val body = JSONObject().put("LibraryOptions", libOpts).toString()
        val endpoint = "/Library/VirtualFolders?${params.joinToString("&")}"
        return executeAuthenticated(context, "POST", endpoint, body) { true }
    }

    @JvmStatic
    @JvmOverloads
    fun addPathToVirtualFolder(
        context: Context?,
        name: String,
        path: String,
        refreshLibrary: Boolean = true
    ): ApiResult<Boolean> {
        val cleanName = name.trim()
        val cleanPath = path.trim()
        if (cleanName.isEmpty() || cleanPath.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Library name and path are required.")
        }
        val body = JSONObject()
            .put("Name", cleanName)
            .put("PathInfo", JSONObject().put("Path", cleanPath))
            .toString()
        val endpoint = "/Library/VirtualFolders/Paths?refreshLibrary=$refreshLibrary"
        return executeAuthenticated(context, "POST", endpoint, body) { true }
    }

    @JvmStatic
    @JvmOverloads
    fun removePathFromVirtualFolder(
        context: Context?,
        name: String,
        path: String,
        refreshLibrary: Boolean = true
    ): ApiResult<Boolean> {
        val cleanName = name.trim()
        val cleanPath = path.trim()
        if (cleanName.isEmpty() || cleanPath.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Library name and path are required.")
        }
        val endpoint = "/Library/VirtualFolders/Paths?name=${URLEncoder.encode(cleanName, "UTF-8")}" +
            "&path=${URLEncoder.encode(cleanPath, "UTF-8")}&refreshLibrary=$refreshLibrary"
        return executeAuthenticated(context, "DELETE", endpoint, null) { true }
    }

    @JvmStatic
    @JvmOverloads
    fun removeVirtualFolder(
        context: Context?,
        name: String,
        refreshLibrary: Boolean = true
    ): ApiResult<Boolean> {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Library name cannot be empty.")
        }
        val endpoint = "/Library/VirtualFolders?name=${URLEncoder.encode(cleanName, "UTF-8")}&refreshLibrary=$refreshLibrary"
        return executeAuthenticated(context, "DELETE", endpoint, null) { true }
    }

    @JvmStatic
    fun getUsers(context: Context?): ApiResult<List<ApiUserInfo>> {
        return executeAuthenticated(context, "GET", "/Users", null) { body ->
            val arr = if (body.isBlank()) JSONArray() else JSONArray(body)
            val users = ArrayList<ApiUserInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val policy = obj.optJSONObject("Policy")
                users.add(
                    ApiUserInfo(
                        id = obj.optString("Id", ""),
                        name = obj.optString("Name", ""),
                        isAdmin = policy?.optBoolean("IsAdministrator", false) == true
                    )
                )
            }
            users
        }
    }

    @JvmStatic
    @JvmOverloads
    fun getUserItems(
        context: Context?,
        userId: String,
        includeItemTypes: String = "Movie,Series,Episode"
    ): ApiResult<List<ApiUserItem>> {
        val encTypes = URLEncoder.encode(includeItemTypes, "UTF-8")
        val path = "/Users/$userId/Items?Recursive=true&IncludeItemTypes=$encTypes&Fields=Path,ProviderIds,UserData,SeriesName,ParentIndexNumber,IndexNumber"
        return executeAuthenticated(context, "GET", path, null) { body ->
            val root = if (body.isBlank()) JSONObject() else JSONObject(body)
            val itemsJson = root.optJSONArray("Items") ?: JSONArray()
            val out = ArrayList<ApiUserItem>(itemsJson.length())
            for (i in 0 until itemsJson.length()) {
                val obj = itemsJson.optJSONObject(i) ?: continue
                val providers = LinkedHashMap<String, String>()
                val provObj = obj.optJSONObject("ProviderIds")
                if (provObj != null) {
                    val keys = provObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = provObj.optString(k, "").trim()
                        if (v.isNotEmpty()) providers[k] = v
                    }
                }
                val userData = obj.optJSONObject("UserData")
                val year = if (obj.has("ProductionYear") && !obj.isNull("ProductionYear")) {
                    obj.optInt("ProductionYear")
                } else {
                    null
                }
                val runtime = if (obj.has("RunTimeTicks") && !obj.isNull("RunTimeTicks")) {
                    obj.optLong("RunTimeTicks")
                } else {
                    null
                }
                out.add(
                    ApiUserItem(
                        id = obj.optString("Id", ""),
                        name = obj.optString("Name", ""),
                        path = obj.optString("Path", "").trim().takeIf { it.isNotEmpty() },
                        type = obj.optString("Type", ""),
                        productionYear = year,
                        runTimeTicks = runtime,
                        providerIds = providers,
                        played = userData?.optBoolean("Played", false) == true,
                        playbackPositionTicks = userData?.optLong("PlaybackPositionTicks", 0L) ?: 0L,
                        playCount = userData?.optInt("PlayCount", 0) ?: 0,
                        isFavorite = userData?.optBoolean("IsFavorite", false) == true,
                        lastPlayedDate = userData?.optString("LastPlayedDate", "")
                            ?.trim()?.takeIf { it.isNotEmpty() },
                        seriesName = obj.optString("SeriesName", "").trim().takeIf { it.isNotEmpty() },
                        seasonNumber = if (obj.has("ParentIndexNumber") && !obj.isNull("ParentIndexNumber")) {
                            obj.optInt("ParentIndexNumber")
                        } else {
                            null
                        },
                        episodeNumber = if (obj.has("IndexNumber") && !obj.isNull("IndexNumber")) {
                            obj.optInt("IndexNumber")
                        } else {
                            null
                        }
                    )
                )
            }
            out
        }
    }

    @JvmStatic
    @JvmOverloads
    fun updateUserItemData(
        context: Context?,
        userId: String,
        itemId: String,
        playbackPositionTicks: Long,
        played: Boolean,
        playCount: Int? = null,
        isFavorite: Boolean? = null,
        lastPlayedDate: String? = null
    ): ApiResult<Boolean> {
        val body = JSONObject().apply {
            put("PlaybackPositionTicks", playbackPositionTicks.coerceAtLeast(0L))
            put("Played", played)
            if (playCount != null) put("PlayCount", playCount.coerceAtLeast(0))
            if (isFavorite != null) put("IsFavorite", isFavorite)
            if (!lastPlayedDate.isNullOrBlank()) put("LastPlayedDate", lastPlayedDate)
        }.toString()
        return executeAuthenticated(
            context,
            "POST",
            "/Users/$userId/Items/$itemId/UserData",
            body
        ) { true }
    }

    @JvmStatic
    fun reportPlaybackProgress(
        context: Context?,
        userId: String,
        itemId: String,
        positionTicks: Long,
        isPaused: Boolean = true
    ): ApiResult<Boolean> {
        val body = JSONObject().apply {
            put("ItemId", itemId)
            put("PositionTicks", positionTicks.coerceAtLeast(0L))
            put("IsPaused", isPaused)
        }.toString()
        return executeAuthenticated(
            context,
            "POST",
            "/Users/$userId/PlayingItems/$itemId/Progress",
            body
        ) { true }
    }

    @JvmStatic
    fun stopPlaybackWithProgress(
        context: Context?,
        userId: String,
        itemId: String,
        positionTicks: Long
    ): ApiResult<Boolean> {
        val safeTicks = positionTicks.coerceAtLeast(0L)
        return executeAuthenticated(
            context,
            "DELETE",
            "/Users/$userId/PlayingItems/$itemId?positionTicks=$safeTicks",
            null
        ) { true }
    }

    @JvmStatic
    fun markItemPlayed(
        context: Context?,
        userId: String,
        itemId: String,
        played: Boolean
    ): ApiResult<Boolean> {
        val method = if (played) "POST" else "DELETE"
        return executeAuthenticated(context, method, "/Users/$userId/PlayedItems/$itemId", if (played) "" else null) {
            true
        }
    }

    @JvmStatic
    fun resolveActiveUserId(context: Context?): ApiResult<String> {
        val cached = getCachedUserId(context)
        if (!cached.isNullOrBlank()) {
            return ApiResult(true, 200, AuthStatus.READY, cached)
        }
        val usersRes = getUsers(context)
        if (!usersRes.success) {
            return ApiResult(false, usersRes.statusCode, usersRes.authStatus, errorMessage = usersRes.errorMessage)
        }
        val users = usersRes.data.orEmpty()
        val cachedName = getCachedUsername(context)
        val picked = (if (!cachedName.isNullOrBlank()) {
            users.firstOrNull { it.name.equals(cachedName, ignoreCase = true) }
        } else null)
            ?: users.firstOrNull { it.isAdmin }
            ?: users.firstOrNull()
        if (picked == null || picked.id.isBlank()) {
            return ApiResult(false, 404, AuthStatus.FAILED, errorMessage = "No Jellyfin user found.")
        }
        if (context != null) {
            getPrefs(context).edit()
                .putString(KEY_LAST_USER_ID, picked.id)
                .apply()
        }
        return ApiResult(true, 200, AuthStatus.READY, picked.id)
    }

    @JvmStatic
    fun isCurrentUserAdmin(context: Context?): Boolean {
        val cachedName = getCachedUsername(context)
        val cachedId = getCachedUserId(context)
        val usersRes = getUsers(context)
        if (usersRes.success) {
            val users = usersRes.data.orEmpty()
            val matched = when {
                !cachedId.isNullOrBlank() -> users.firstOrNull { it.id == cachedId }
                !cachedName.isNullOrBlank() -> users.firstOrNull { it.name.equals(cachedName, ignoreCase = true) }
                else -> users.firstOrNull { it.isAdmin } ?: users.firstOrNull()
            }
            if (matched != null) return matched.isAdmin
        }
        if (context != null) {
            try {
                val localUsers = JellyfinAccountManager.getRegisteredUsers(context)
                val matched = when {
                    !cachedName.isNullOrBlank() -> localUsers.firstOrNull { it.username.equals(cachedName, ignoreCase = true) }
                    else -> localUsers.firstOrNull { it.isAdmin } ?: localUsers.firstOrNull()
                }
                if (matched != null) return matched.isAdmin
            } catch (_: Throwable) {}
        }
        return false
    }

    private const val HOME_LIBRARY_FIELDS =
        "PrimaryImageAspectRatio,DateCreated,Overview,Genres,RunTimeTicks,Path,ImageTags,ProductionYear,OfficialRating,CommunityRating,RecursiveItemCount,ChildCount,UserData,MediaSources,SeriesId,SeriesName,SeasonId,SeasonName,ParentIndexNumber,IndexNumber,IndexNumberEnd,SeriesPrimaryImageTag"
    private const val HOME_EPISODE_FEED_FIELDS =
        "PrimaryImageAspectRatio,DateCreated,RunTimeTicks,Path,ImageTags,ProductionYear,UserData,MediaSources,SeriesId,SeriesName,SeasonId,SeasonName,ParentIndexNumber,IndexNumber,IndexNumberEnd,SeriesPrimaryImageTag"

    @JvmStatic
    @JvmOverloads
    fun getHomeLibraryItems(
        context: Context?,
        itemType: String,
        limit: Int = 8,
        startIndex: Int = 0
    ): ApiResult<List<HomeMediaItem>> {
        val userRes = resolveActiveUserId(context)
        if (!userRes.success || userRes.data.isNullOrBlank()) {
            return ApiResult(false, userRes.statusCode, userRes.authStatus, errorMessage = userRes.errorMessage)
        }
        val uid = URLEncoder.encode(userRes.data, "UTF-8")
        val encType = URLEncoder.encode(itemType, "UTF-8")
        val safeLimit = limit.coerceIn(1, 32)
        val safeStart = startIndex.coerceAtLeast(0)
        val primarySort = if (itemType.equals("Series", ignoreCase = true)) {
            "DateLastContentAdded,DateCreated,SortName"
        } else {
            "DateCreated,SortName"
        }

        fun fetchSorted(sortBy: String): ApiResult<List<HomeMediaItem>> {
            val encSort = URLEncoder.encode(sortBy, "UTF-8")
            val encFields = URLEncoder.encode(HOME_LIBRARY_FIELDS, "UTF-8")
            val path = "/Users/$uid/Items?Recursive=true&IncludeItemTypes=$encType&SortBy=$encSort&SortOrder=Descending&StartIndex=$safeStart&Limit=$safeLimit&Fields=$encFields&ImageTypeLimit=1&EnableImageTypes=Primary"
            return executeAuthenticated(context, "GET", path, null) { body ->
                parseHomeMediaItemListResponse(body)
            }
        }

        val res = fetchSorted(primarySort)
        if (!res.success && res.statusCode == 400 && primarySort != "DateCreated,SortName") {
            return fetchSorted("DateCreated,SortName")
        }
        return res
    }

    /**
     * Batched paginated query returning all episodes belonging to a TV series, sorted by
     * season and episode number. Includes MediaSources so series/season sizes and offline
     * episode details work without extra per-episode requests.
     */
    @JvmStatic
    @JvmOverloads
    fun getSeriesEpisodes(
        context: Context?,
        seriesId: String,
        limit: Int = 100,
        startIndex: Int = 0
    ): ApiResult<List<HomeMediaItem>> {
        val cleanSeriesId = seriesId.trim()
        if (cleanSeriesId.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Invalid series ID.")
        }
        val userRes = resolveActiveUserId(context)
        if (!userRes.success || userRes.data.isNullOrBlank()) {
            return ApiResult(false, userRes.statusCode, userRes.authStatus, errorMessage = userRes.errorMessage)
        }
        val uid = URLEncoder.encode(userRes.data, "UTF-8")
        val sid = URLEncoder.encode(cleanSeriesId, "UTF-8")
        val safeLimit = limit.coerceIn(1, 200)
        val safeStart = startIndex.coerceAtLeast(0)
        val encSort = URLEncoder.encode("ParentIndexNumber,IndexNumber,SortName", "UTF-8")
        val encFields = URLEncoder.encode(HOME_EPISODE_FEED_FIELDS, "UTF-8")
        val path = "/Users/$uid/Items?ParentId=$sid&Recursive=true&IncludeItemTypes=Episode&SortBy=$encSort&StartIndex=$safeStart&Limit=$safeLimit&Fields=$encFields&ImageTypeLimit=1&EnableImageTypes=Primary"
        return executeAuthenticated(context, "GET", path, null) { body ->
            parseHomeMediaItemListResponse(body)
        }
    }

    private fun parseHomeMediaItemListResponse(body: String): List<HomeMediaItem> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()
        val arr = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            JSONObject(trimmed).optJSONArray("Items") ?: JSONArray()
        }
        val items = ArrayList<HomeMediaItem>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            items.add(parseHomeMediaItem(obj))
        }
        return items
    }

    @JvmStatic
    fun getItemDetails(context: Context?, itemId: String): ApiResult<HomeMediaItem> {
        val cleanId = itemId.trim()
        if (cleanId.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Invalid item ID.")
        }
        val userRes = resolveActiveUserId(context)
        if (!userRes.success || userRes.data.isNullOrBlank()) {
            return ApiResult(false, userRes.statusCode, userRes.authStatus, errorMessage = userRes.errorMessage)
        }
        val uid = URLEncoder.encode(userRes.data, "UTF-8")
        val eid = URLEncoder.encode(cleanId, "UTF-8")
        return executeAuthenticated(context, "GET", "/Users/$uid/Items/$eid", null) { body ->
            parseHomeMediaItem(JSONObject(body))
        }
    }

    @JvmStatic
    @JvmOverloads
    fun refreshItemMetadata(
        context: Context?,
        itemId: String,
        replaceAllImages: Boolean = false
    ): ApiResult<Boolean> {
        val cleanId = itemId.trim()
        if (cleanId.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Invalid item ID.")
        }
        val eid = URLEncoder.encode(cleanId, "UTF-8")
        val path = "/Items/$eid/Refresh?MetadataRefreshMode=FullRefresh&ImageRefreshMode=Default&ReplaceAllMetadata=true&ReplaceAllImages=$replaceAllImages"
        return executeAuthenticated(context, "POST", path, "") { true }
    }

    @JvmStatic
    @JvmOverloads
    fun getRemoteImages(
        context: Context?,
        itemId: String,
        imageType: String = "Primary"
    ): ApiResult<List<RemoteImageInfo>> {
        val cleanId = itemId.trim()
        if (cleanId.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Invalid item ID.")
        }
        val eid = URLEncoder.encode(cleanId, "UTF-8")
        val encType = URLEncoder.encode(imageType, "UTF-8")
        val path = "/Items/$eid/RemoteImages?Type=$encType&IncludeAllLanguages=true"
        return executeAuthenticated(context, "GET", path, null) { body ->
            val root = if (body.isBlank()) JSONObject() else JSONObject(body)
            val arr = root.optJSONArray("Images") ?: JSONArray()
            val out = ArrayList<RemoteImageInfo>(arr.length())
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("Url", "").trim()
                if (url.isEmpty() || !seen.add(url)) continue
                out.add(
                    RemoteImageInfo(
                        url = url,
                        providerName = obj.optString("ProviderName", "").trim().takeIf { it.isNotEmpty() },
                        type = obj.optString("Type", imageType).ifBlank { imageType },
                        width = if (obj.has("Width") && !obj.isNull("Width")) obj.optInt("Width") else null,
                        height = if (obj.has("Height") && !obj.isNull("Height")) obj.optInt("Height") else null,
                        language = obj.optString("Language", "").trim().takeIf { it.isNotEmpty() },
                        communityRating = if (obj.has("CommunityRating") && !obj.isNull("CommunityRating")) obj.optDouble("CommunityRating") else null,
                        voteCount = if (obj.has("VoteCount") && !obj.isNull("VoteCount")) obj.optInt("VoteCount") else null
                    )
                )
            }
            out
        }
    }

    @JvmStatic
    @JvmOverloads
    fun applyRemoteImage(
        context: Context?,
        itemId: String,
        imageUrl: String,
        imageType: String = "Primary"
    ): ApiResult<Boolean> {
        val cleanId = itemId.trim()
        val cleanUrl = imageUrl.trim()
        if (cleanId.isEmpty() || cleanUrl.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Item ID and image URL are required.")
        }
        val eid = URLEncoder.encode(cleanId, "UTF-8")
        val encType = URLEncoder.encode(imageType, "UTF-8")
        val encUrl = URLEncoder.encode(cleanUrl, "UTF-8")
        val path = "/Items/$eid/RemoteImages/Download?Type=$encType&ImageUrl=$encUrl"
        return executeAuthenticated(context, "POST", path, "") { true }
    }

    @JvmStatic
    fun deleteLibraryItem(context: Context?, itemId: String): ApiResult<Boolean> {
        if (!isCurrentUserAdmin(context)) {
            return ApiResult(
                success = false,
                statusCode = 403,
                authStatus = AuthStatus.AUTH_REQUIRED,
                errorMessage = "Administrator permission required to delete items."
            )
        }
        val cleanId = itemId.trim()
        if (cleanId.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Invalid item ID.")
        }
        val eid = URLEncoder.encode(cleanId, "UTF-8")
        return executeAuthenticated(context, "DELETE", "/Items/$eid", null) { true }
    }

    @JvmStatic
    fun isQuickConnectEnabled(context: Context?): ApiResult<Boolean> {
        val resp = rawRequest("GET", "/QuickConnect/Enabled", null, null, CONNECT_TIMEOUT_MS, 5000)
        if (resp.code in 200..299) {
            val enabled = resp.body.trim().equals("true", ignoreCase = true)
            return ApiResult(true, resp.code, AuthStatus.READY, enabled)
        }
        if (resp.code <= 0) {
            return ApiResult(
                success = false,
                statusCode = if (resp.timedOut) 408 else 0,
                authStatus = AuthStatus.SERVER_OFFLINE,
                errorMessage = resp.error.ifEmpty { "Jellyfin server unreachable." }
            )
        }
        return ApiResult(
            success = false,
            statusCode = resp.code,
            authStatus = AuthStatus.FAILED,
            errorMessage = resp.error
        )
    }

    /**
     * Resolves the Jellyfin user ID to authorize a Quick Connect request for.
     * Required when authenticating with Fishbowl's persistent API key, since API keys
     * are not bound to a single user session.
     */
    @JvmStatic
    fun resolveQuickConnectUser(context: Context?): ApiUserInfo? {
        val cachedId = getCachedUserId(context)
        val cachedName = getCachedUsername(context)
        val usersRes = getUsers(context)
        if (usersRes.success) {
            val users = usersRes.data.orEmpty()
            val match = when {
                !cachedId.isNullOrBlank() -> users.firstOrNull { it.id == cachedId }
                !cachedName.isNullOrBlank() -> users.firstOrNull { it.name.equals(cachedName, ignoreCase = true) }
                else -> null
            } ?: users.firstOrNull { it.isAdmin } ?: users.firstOrNull()
            if (match != null) return match
        }
        return if (!cachedId.isNullOrBlank()) {
            ApiUserInfo(cachedId, cachedName.orEmpty().ifBlank { "Admin" }, true)
        } else {
            null
        }
    }

    /**
     * Authorizes a pending client Quick Connect code on the local Jellyfin server using
     * Fishbowl's existing authenticated API client. Never logs tokens, passwords, or codes.
     */
    @JvmStatic
    @JvmOverloads
    fun authorizeQuickConnect(
        context: Context?,
        code: String,
        userId: String? = null
    ): ApiResult<Boolean> {
        val cleanCode = QuickConnectHelper.normalizeCode(code)
        if (cleanCode.isEmpty()) {
            return ApiResult(false, 400, AuthStatus.READY, false, "Quick Connect code is empty.")
        }
        val targetUserId = userId?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolveQuickConnectUser(context)?.id?.trim()?.takeIf { it.isNotEmpty() }
        val encodedCode = URLEncoder.encode(cleanCode, "UTF-8")
        val endpoint = if (!targetUserId.isNullOrEmpty()) {
            "/QuickConnect/Authorize?code=$encodedCode&userId=${URLEncoder.encode(targetUserId, "UTF-8")}"
        } else {
            "/QuickConnect/Authorize?code=$encodedCode"
        }
        return executeAuthenticated(context, "POST", endpoint, "") { body ->
            val trimmed = body.trim()
            if (trimmed.equals("true", ignoreCase = true)) {
                true
            } else if (trimmed.equals("false", ignoreCase = true)) {
                false
            } else {
                throw IllegalStateException("Unexpected response from Jellyfin")
            }
        }
    }

    @JvmStatic
    fun getSessions(context: Context?): ApiResult<List<SessionInfo>> {
        return executeAuthenticated(context, "GET", "/Sessions", null) { body ->
            val arr = if (body.isBlank()) JSONArray() else JSONArray(body)
            val sessions = ArrayList<SessionInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                sessions.add(parseSessionInfo(obj))
            }
            sessions
        }
    }

    @JvmStatic
    @JvmOverloads
    fun terminateSession(
        context: Context?,
        sessionId: String,
        deviceId: String? = null,
        hasActivePlayback: Boolean = false
    ): ApiResult<Boolean> {
        if (!isCurrentUserAdmin(context)) {
            return ApiResult(
                success = false,
                statusCode = 403,
                authStatus = AuthStatus.AUTH_REQUIRED,
                errorMessage = "Administrator permission required to terminate sessions."
            )
        }
        val cleanSessionId = sessionId.trim()
        if (cleanSessionId.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Invalid session ID.")
        }
        if (hasActivePlayback) {
            executeAuthenticated(
                context,
                "POST",
                "/Sessions/${URLEncoder.encode(cleanSessionId, "UTF-8")}/Playing/Stop",
                ""
            ) { true }
        }
        val cleanDeviceId = deviceId?.trim().orEmpty()
        if (cleanDeviceId.isNotEmpty()) {
            val delRes = executeAuthenticated(
                context,
                "DELETE",
                "/Devices?id=${URLEncoder.encode(cleanDeviceId, "UTF-8")}",
                null
            ) { true }
            if (delRes.success || delRes.statusCode == 401 || delRes.statusCode == 403 || delRes.statusCode <= 0) {
                return delRes
            }
        }
        return executeAuthenticated(
            context,
            "POST",
            "/Sessions/${URLEncoder.encode(cleanSessionId, "UTF-8")}/Playing/Stop",
            ""
        ) { true }
    }

    @JvmStatic
    @JvmOverloads
    fun buildPrimaryImageEndpoint(itemId: String, tag: String? = null, fillHeightPx: Int = 360): String {
        val eid = URLEncoder.encode(itemId.trim(), "UTF-8")
        val sb = StringBuilder("/Items/").append(eid).append("/Images/Primary?fillHeight=").append(fillHeightPx.coerceIn(64, 1080)).append("&quality=88")
        if (!tag.isNullOrBlank()) {
            sb.append("&tag=").append(URLEncoder.encode(tag.trim(), "UTF-8"))
        }
        return sb.toString()
    }

    @JvmStatic
    @JvmOverloads
    fun downloadImageBytes(
        context: Context?,
        endpointOrUrl: String,
        maxBytes: Int = 4 * 1024 * 1024
    ): ApiResult<ByteArray> {
        val trimmed = endpointOrUrl.trim()
        if (trimmed.isEmpty()) {
            return ApiResult(false, 0, AuthStatus.FAILED, errorMessage = "Empty image path.")
        }
        val isAbsoluteHttp = trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)
        val isExternal = if (isAbsoluteHttp) {
            try {
                val baseUri = URL(getBaseUrl())
                val reqUri = URL(trimmed)
                !baseUri.host.equals(reqUri.host, ignoreCase = true) || baseUri.port != reqUri.port
            } catch (_: Throwable) {
                true
            }
        } else {
            false
        }

        val targetUrl = when {
            isAbsoluteHttp -> trimmed
            trimmed.startsWith("/") -> getBaseUrl() + trimmed
            else -> getBaseUrl() + "/" + trimmed
        }

        fun fetchOnce(forceRefreshToken: Boolean): ApiResult<ByteArray> {
            var token: String? = null
            if (!isExternal) {
                val auth = resolveAuthToken(context, forceRefresh = forceRefreshToken)
                if (auth.status != AuthStatus.READY || auth.token.isNullOrBlank()) {
                    return ApiResult(false, if (auth.status == AuthStatus.AUTH_REQUIRED) 401 else 0, auth.status, errorMessage = auth.message)
                }
                token = auth.token
            }

            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = true
                    if (!isExternal && !token.isNullOrBlank()) {
                        setRequestProperty("Authorization", buildMediaBrowserAuthHeader(token))
                        setRequestProperty("X-Emby-Token", token.trim())
                    }
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    val bytes = readBinaryStreamBounded(conn.inputStream, maxBytes)
                    if (bytes == null) {
                        ApiResult(false, code, AuthStatus.FAILED, errorMessage = "Image exceeded max allowed size.")
                    } else {
                        ApiResult(true, code, AuthStatus.READY, bytes)
                    }
                } else if (!isExternal && (code == 401 || code == 403)) {
                    ApiResult(false, code, AuthStatus.AUTH_REQUIRED, errorMessage = "HTTP $code")
                } else {
                    ApiResult(false, code, if (code <= 0) AuthStatus.SERVER_OFFLINE else AuthStatus.FAILED, errorMessage = "HTTP $code")
                }
            } catch (t: Throwable) {
                ApiResult(false, 0, AuthStatus.SERVER_OFFLINE, errorMessage = t.message ?: t.javaClass.simpleName)
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {}
            }
        }

        val first = fetchOnce(forceRefreshToken = false)
        if (!isExternal && !first.success && first.statusCode == 401) {
            return fetchOnce(forceRefreshToken = true)
        }
        return first
    }

    private fun readBinaryStreamBounded(stream: InputStream?, maxBytes: Int): ByteArray? {
        if (stream == null) return null
        return stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun parseHomeMediaItem(obj: JSONObject): HomeMediaItem {
        val genresArr = obj.optJSONArray("Genres")
        val genres = ArrayList<String>()
        if (genresArr != null) {
            for (i in 0 until genresArr.length()) {
                val g = genresArr.optString(i, "").trim()
                if (g.isNotEmpty()) genres.add(g)
            }
        }
        val imageTags = obj.optJSONObject("ImageTags")
        val primaryTag = imageTags?.optString("Primary", "")?.trim()?.takeIf { it.isNotEmpty() }
        val container = obj.optString("Container", "").trim().takeIf { it.isNotEmpty() }
        val path = obj.optString("Path", "").trim().takeIf { it.isNotEmpty() }
        val rawRunTimeTicks = if (obj.has("RunTimeTicks") && !obj.isNull("RunTimeTicks")) obj.optLong("RunTimeTicks") else null
        val runTimeTicks = rawRunTimeTicks?.takeIf { it > 0L }
        val userData = obj.optJSONObject("UserData")
        val isPlayed = userData?.optBoolean("Played", false) == true
        val playbackPositionTicks = userData?.optLong("PlaybackPositionTicks", 0L)?.coerceAtLeast(0L) ?: 0L
        val playedPercentage = if (userData != null && userData.has("PlayedPercentage") && !userData.isNull("PlayedPercentage")) {
            userData.optDouble("PlayedPercentage").takeIf { !it.isNaN() && it >= 0.0 }
        } else {
            null
        }
        val playCount = userData?.optInt("PlayCount", 0)?.coerceAtLeast(0) ?: 0
        val isFavorite = userData?.optBoolean("IsFavorite", false) == true
        val lastPlayedDate = userData?.optString("LastPlayedDate", "")?.trim()?.takeIf { it.isNotEmpty() }
        val mediaSources = parseMediaSources(obj, container, path, runTimeTicks)
        val seriesId = obj.optString("SeriesId", "").trim().takeIf { it.isNotEmpty() }
        val seriesName = obj.optString("SeriesName", "").trim().takeIf { it.isNotEmpty() }
        val seasonId = obj.optString("SeasonId", "").trim().takeIf { it.isNotEmpty() }
        val seasonName = obj.optString("SeasonName", "").trim().takeIf { it.isNotEmpty() }
        val parentIndexNumber = if (obj.has("ParentIndexNumber") && !obj.isNull("ParentIndexNumber")) obj.optInt("ParentIndexNumber") else null
        val indexNumber = if (obj.has("IndexNumber") && !obj.isNull("IndexNumber")) obj.optInt("IndexNumber") else null
        val indexNumberEnd = if (obj.has("IndexNumberEnd") && !obj.isNull("IndexNumberEnd")) obj.optInt("IndexNumberEnd") else null
        val seriesPrimaryImageTag = obj.optString("SeriesPrimaryImageTag", "").trim().takeIf { it.isNotEmpty() }
        return HomeMediaItem(
            id = obj.optString("Id", ""),
            name = obj.optString("Name", ""),
            type = obj.optString("Type", ""),
            productionYear = if (obj.has("ProductionYear") && !obj.isNull("ProductionYear")) obj.optInt("ProductionYear") else null,
            runTimeTicks = runTimeTicks,
            overview = obj.optString("Overview", "").trim().takeIf { it.isNotEmpty() },
            officialRating = obj.optString("OfficialRating", "").trim().takeIf { it.isNotEmpty() },
            communityRating = if (obj.has("CommunityRating") && !obj.isNull("CommunityRating")) obj.optDouble("CommunityRating") else null,
            genres = genres,
            path = path,
            primaryImageTag = primaryTag,
            primaryImageAspectRatio = if (obj.has("PrimaryImageAspectRatio") && !obj.isNull("PrimaryImageAspectRatio")) {
                obj.optDouble("PrimaryImageAspectRatio").takeIf { it > 0.05 && it < 10.0 }
            } else {
                null
            },
            dateCreated = obj.optString("DateCreated", "").trim().takeIf { it.isNotEmpty() },
            childCount = if (obj.has("ChildCount") && !obj.isNull("ChildCount")) obj.optInt("ChildCount") else null,
            recursiveItemCount = if (obj.has("RecursiveItemCount") && !obj.isNull("RecursiveItemCount")) obj.optInt("RecursiveItemCount") else null,
            container = container ?: mediaSources.firstOrNull()?.container,
            mediaSources = mediaSources,
            played = isPlayed,
            seriesId = seriesId,
            seriesName = seriesName,
            seasonId = seasonId,
            seasonName = seasonName,
            parentIndexNumber = parentIndexNumber,
            indexNumber = indexNumber,
            indexNumberEnd = indexNumberEnd,
            seriesPrimaryImageTag = seriesPrimaryImageTag,
            playbackPositionTicks = playbackPositionTicks,
            playedPercentage = playedPercentage,
            playCount = playCount,
            isFavorite = isFavorite,
            lastPlayedDate = lastPlayedDate
        )
    }

    private fun parseMediaSources(
        itemObj: JSONObject,
        fallbackContainer: String?,
        fallbackPath: String?,
        fallbackRunTimeTicks: Long?
    ): List<MediaSourceInfo> {
        val sourcesArr = itemObj.optJSONArray("MediaSources")
        val out = ArrayList<MediaSourceInfo>()
        if (sourcesArr != null && sourcesArr.length() > 0) {
            for (i in 0 until sourcesArr.length()) {
                val srcObj = sourcesArr.optJSONObject(i) ?: continue
                val streams = parseMediaStreams(srcObj.optJSONArray("MediaStreams"))
                out.add(
                    MediaSourceInfo(
                        container = srcObj.optString("Container", "").trim().takeIf { it.isNotEmpty() } ?: fallbackContainer,
                        path = srcObj.optString("Path", "").trim().takeIf { it.isNotEmpty() } ?: fallbackPath,
                        sizeBytes = if (srcObj.has("Size") && !srcObj.isNull("Size")) srcObj.optLong("Size").takeIf { it > 0L } else null,
                        bitrate = if (srcObj.has("Bitrate") && !srcObj.isNull("Bitrate")) srcObj.optLong("Bitrate").takeIf { it > 0L } else null,
                        runTimeTicks = if (srcObj.has("RunTimeTicks") && !srcObj.isNull("RunTimeTicks")) srcObj.optLong("RunTimeTicks").takeIf { it > 0L } else fallbackRunTimeTicks,
                        streams = streams
                    )
                )
            }
            return out
        }

        val topStreams = parseMediaStreams(itemObj.optJSONArray("MediaStreams"))
        if (topStreams.isNotEmpty() || fallbackContainer != null) {
            out.add(
                MediaSourceInfo(
                    container = fallbackContainer,
                    path = fallbackPath,
                    runTimeTicks = fallbackRunTimeTicks,
                    streams = topStreams
                )
            )
        }
        return out
    }

    private fun parseMediaStreams(arr: JSONArray?): List<MediaStreamInfo> {
        if (arr == null || arr.length() == 0) return emptyList()
        val streams = ArrayList<MediaStreamInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val fps = when {
                s.has("AverageFrameRate") && !s.isNull("AverageFrameRate") -> s.optDouble("AverageFrameRate").takeIf { it > 0.0 }
                s.has("RealFrameRate") && !s.isNull("RealFrameRate") -> s.optDouble("RealFrameRate").takeIf { it > 0.0 }
                else -> null
            }
            streams.add(
                MediaStreamInfo(
                    type = s.optString("Type", "").trim(),
                    codec = s.optString("Codec", "").trim().takeIf { it.isNotEmpty() },
                    profile = s.optString("Profile", "").trim().takeIf { it.isNotEmpty() },
                    language = s.optString("Language", "").trim().takeIf { it.isNotEmpty() },
                    title = s.optString("Title", "").trim().takeIf { it.isNotEmpty() },
                    displayTitle = s.optString("DisplayTitle", "").trim().takeIf { it.isNotEmpty() },
                    width = if (s.has("Width") && !s.isNull("Width")) s.optInt("Width").takeIf { it > 0 } else null,
                    height = if (s.has("Height") && !s.isNull("Height")) s.optInt("Height").takeIf { it > 0 } else null,
                    bitDepth = if (s.has("BitDepth") && !s.isNull("BitDepth")) s.optInt("BitDepth").takeIf { it > 0 } else null,
                    videoRange = s.optString("VideoRange", "").trim().takeIf { it.isNotEmpty() },
                    videoRangeType = s.optString("VideoRangeType", "").trim().takeIf { it.isNotEmpty() },
                    frameRate = fps,
                    bitRate = if (s.has("BitRate") && !s.isNull("BitRate")) s.optLong("BitRate").takeIf { it > 0L } else null,
                    channels = if (s.has("Channels") && !s.isNull("Channels")) s.optInt("Channels").takeIf { it > 0 } else null,
                    channelLayout = s.optString("ChannelLayout", "").trim().takeIf { it.isNotEmpty() },
                    sampleRate = if (s.has("SampleRate") && !s.isNull("SampleRate")) s.optInt("SampleRate").takeIf { it > 0 } else null,
                    isDefault = s.optBoolean("IsDefault", false),
                    isForced = s.optBoolean("IsForced", false),
                    isExternal = s.optBoolean("IsExternal", false),
                    index = if (s.has("Index") && !s.isNull("Index")) s.optInt("Index") else null,
                    aspectRatio = s.optString("AspectRatio", "").trim().takeIf { it.isNotEmpty() }
                )
            )
        }
        return streams
    }

    @JvmStatic
    fun parseSessionInfoJsonString(rawJson: String?): SessionInfo? {
        val text = rawJson?.trim().orEmpty()
        if (text.isEmpty()) return null
        return try {
            parseSessionInfo(JSONObject(text))
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun serializeSessionInfoNonSensitive(session: SessionInfo): String {
        val obj = JSONObject()
        obj.put("Id", session.id)
        obj.put("DeviceId", session.deviceId)
        obj.put("DeviceName", session.deviceName)
        obj.put("Client", session.client)
        session.applicationVersion?.let { obj.put("ApplicationVersion", it) }
        session.userId?.let { obj.put("UserId", it) }
        session.userName?.let { obj.put("UserName", it) }
        session.remoteEndPoint?.let { obj.put("RemoteEndPoint", it) }
        obj.put("IsActive", session.isActive)
        session.lastActivityDate?.let { obj.put("LastActivityDate", it) }
        obj.put("SupportsRemoteControl", session.supportsRemoteControl)
        obj.put("SupportsMediaControl", session.supportsMediaControl)
        if (session.playableMediaTypes.isNotEmpty()) {
            obj.put("PlayableMediaTypes", JSONArray(session.playableMediaTypes))
        }
        if (session.supportedCommands.isNotEmpty()) {
            obj.put("SupportedCommands", JSONArray(session.supportedCommands))
        }
        session.nowPlaying?.let { np ->
            val npObj = JSONObject()
            npObj.put("Id", np.itemId)
            npObj.put("Name", np.name)
            npObj.put("Type", np.type)
            np.productionYear?.let { npObj.put("ProductionYear", it) }
            np.seriesId?.let { npObj.put("SeriesId", it) }
            np.seriesName?.let { npObj.put("SeriesName", it) }
            np.seasonNumber?.let { npObj.put("ParentIndexNumber", it) }
            np.episodeNumber?.let { npObj.put("IndexNumber", it) }
            np.albumId?.let { npObj.put("AlbumId", it) }
            np.album?.let { npObj.put("Album", it) }
            if (np.artists.isNotEmpty()) npObj.put("Artists", JSONArray(np.artists))
            np.albumArtist?.let { npObj.put("AlbumArtist", it) }
            np.runTimeTicks?.let { npObj.put("RunTimeTicks", it) }
            np.container?.let { npObj.put("Container", it) }
            if (np.mediaStreams.isNotEmpty()) {
                val streamsArr = JSONArray()
                for (s in np.mediaStreams) {
                    val sObj = JSONObject()
                    sObj.put("Type", s.type)
                    s.codec?.let { sObj.put("Codec", it) }
                    s.profile?.let { sObj.put("Profile", it) }
                    s.language?.let { sObj.put("Language", it) }
                    s.title?.let { sObj.put("Title", it) }
                    s.displayTitle?.let { sObj.put("DisplayTitle", it) }
                    s.width?.let { sObj.put("Width", it) }
                    s.height?.let { sObj.put("Height", it) }
                    s.bitDepth?.let { sObj.put("BitDepth", it) }
                    s.videoRange?.let { sObj.put("VideoRange", it) }
                    s.videoRangeType?.let { sObj.put("VideoRangeType", it) }
                    s.frameRate?.let { sObj.put("AverageFrameRate", it) }
                    s.bitRate?.let { sObj.put("BitRate", it) }
                    s.channels?.let { sObj.put("Channels", it) }
                    s.channelLayout?.let { sObj.put("ChannelLayout", it) }
                    s.sampleRate?.let { sObj.put("SampleRate", it) }
                    sObj.put("IsDefault", s.isDefault)
                    sObj.put("IsForced", s.isForced)
                    sObj.put("IsExternal", s.isExternal)
                    s.index?.let { sObj.put("Index", it) }
                    streamsArr.put(sObj)
                }
                npObj.put("MediaStreams", streamsArr)
            }
            obj.put("NowPlayingItem", npObj)
        }
        session.playState?.let { ps ->
            val psObj = JSONObject()
            psObj.put("IsPaused", ps.isPaused)
            psObj.put("PositionTicks", ps.positionTicks)
            ps.playMethod?.let { psObj.put("PlayMethod", it) }
            psObj.put("IsMuted", ps.isMuted)
            ps.audioStreamIndex?.let { psObj.put("AudioStreamIndex", it) }
            ps.subtitleStreamIndex?.let { psObj.put("SubtitleStreamIndex", it) }
            obj.put("PlayState", psObj)
        }
        session.transcodingInfo?.let { ti ->
            val tObj = JSONObject()
            ti.audioCodec?.let { tObj.put("AudioCodec", it) }
            ti.videoCodec?.let { tObj.put("VideoCodec", it) }
            ti.container?.let { tObj.put("Container", it) }
            ti.isVideoDirect?.let { tObj.put("IsVideoDirect", it) }
            ti.isAudioDirect?.let { tObj.put("IsAudioDirect", it) }
            ti.bitrate?.let { tObj.put("Bitrate", it) }
            ti.framerate?.let { tObj.put("Framerate", it) }
            ti.completionPercentage?.let { tObj.put("CompletionPercentage", it) }
            ti.width?.let { tObj.put("Width", it) }
            ti.height?.let { tObj.put("Height", it) }
            ti.audioChannels?.let { tObj.put("AudioChannels", it) }
            ti.hardwareAccelerationType?.let { tObj.put("HardwareAccelerationType", it) }
            if (ti.transcodeReasons.isNotEmpty()) tObj.put("TranscodeReasons", JSONArray(ti.transcodeReasons))
            obj.put("TranscodingInfo", tObj)
        }
        session.clientProfileHints?.takeIf { it.hasAnyProfileData }?.let { hints ->
            val dpObj = JSONObject()
            hints.maxStreamingBitrate?.let { dpObj.put("MaxStreamingBitrate", it) }
            val dpp = JSONArray()
            if (hints.directPlayContainers.isNotEmpty() || hints.directPlayVideoCodecs.isNotEmpty() || hints.directPlayAudioCodecs.isNotEmpty()) {
                val entry = JSONObject()
                if (hints.directPlayContainers.isNotEmpty()) entry.put("Container", hints.directPlayContainers.joinToString(","))
                if (hints.directPlayVideoCodecs.isNotEmpty()) entry.put("VideoCodec", hints.directPlayVideoCodecs.joinToString(","))
                if (hints.directPlayAudioCodecs.isNotEmpty()) entry.put("AudioCodec", hints.directPlayAudioCodecs.joinToString(","))
                dpp.put(entry)
            }
            if (dpp.length() > 0) dpObj.put("DirectPlayProfiles", dpp)
            if (hints.transcodingContainers.isNotEmpty()) {
                val tp = JSONArray()
                hints.transcodingContainers.forEach { c -> tp.put(JSONObject().put("Container", c)) }
                dpObj.put("TranscodingProfiles", tp)
            }
            val sp = JSONArray()
            hints.directPlaySubtitles.forEach { fmt -> sp.put(JSONObject().put("Format", fmt).put("Method", "Embed")) }
            hints.externalSubtitleFormats.forEach { fmt -> sp.put(JSONObject().put("Format", fmt).put("Method", "External")) }
            hints.burnInSubtitleFormats.forEach { fmt -> sp.put(JSONObject().put("Format", fmt).put("Method", "Encode")) }
            if (sp.length() > 0) dpObj.put("SubtitleProfiles", sp)
            obj.put("Capabilities", JSONObject().put("DeviceProfile", dpObj))
        }
        return obj.toString()
    }

    private fun parseSessionInfo(obj: JSONObject): SessionInfo {
        val lastActivity = obj.optString("LastActivityDate", "").trim().takeIf { it.isNotEmpty() }
        val nowPlayingObj = obj.optJSONObject("NowPlayingItem")
        val nowPlaying = if (nowPlayingObj != null) {
            val npImageTags = nowPlayingObj.optJSONObject("ImageTags")
            val artistsArr = nowPlayingObj.optJSONArray("Artists")
            val artists = ArrayList<String>()
            if (artistsArr != null) {
                for (i in 0 until artistsArr.length()) {
                    val a = artistsArr.optString(i, "").trim()
                    if (a.isNotEmpty()) artists.add(a)
                }
            }
            val npContainer = nowPlayingObj.optString("Container", "").trim().takeIf { it.isNotEmpty() }
            val npStreams = parseMediaStreams(nowPlayingObj.optJSONArray("MediaStreams"))
            NowPlayingInfo(
                itemId = nowPlayingObj.optString("Id", ""),
                name = nowPlayingObj.optString("Name", ""),
                type = nowPlayingObj.optString("Type", ""),
                productionYear = if (nowPlayingObj.has("ProductionYear") && !nowPlayingObj.isNull("ProductionYear")) nowPlayingObj.optInt("ProductionYear") else null,
                seriesId = nowPlayingObj.optString("SeriesId", "").trim().takeIf { it.isNotEmpty() },
                seriesName = nowPlayingObj.optString("SeriesName", "").trim().takeIf { it.isNotEmpty() },
                seasonNumber = if (nowPlayingObj.has("ParentIndexNumber") && !nowPlayingObj.isNull("ParentIndexNumber")) nowPlayingObj.optInt("ParentIndexNumber") else null,
                episodeNumber = if (nowPlayingObj.has("IndexNumber") && !nowPlayingObj.isNull("IndexNumber")) nowPlayingObj.optInt("IndexNumber") else null,
                albumId = nowPlayingObj.optString("AlbumId", "").trim().takeIf { it.isNotEmpty() },
                album = nowPlayingObj.optString("Album", "").trim().takeIf { it.isNotEmpty() },
                artists = artists,
                albumArtist = nowPlayingObj.optString("AlbumArtist", "").trim().takeIf { it.isNotEmpty() },
                runTimeTicks = if (nowPlayingObj.has("RunTimeTicks") && !nowPlayingObj.isNull("RunTimeTicks")) nowPlayingObj.optLong("RunTimeTicks") else null,
                primaryImageTag = npImageTags?.optString("Primary", "")?.trim()?.takeIf { it.isNotEmpty() },
                seriesPrimaryImageTag = nowPlayingObj.optString("SeriesPrimaryImageTag", "").trim().takeIf { it.isNotEmpty() },
                albumPrimaryImageTag = nowPlayingObj.optString("AlbumPrimaryImageTag", "").trim().takeIf { it.isNotEmpty() },
                container = npContainer,
                mediaStreams = npStreams
            )
        } else {
            null
        }

        val playStateObj = obj.optJSONObject("PlayState")
        val playState = if (playStateObj != null) {
            PlayStateInfo(
                isPaused = playStateObj.optBoolean("IsPaused", false),
                positionTicks = playStateObj.optLong("PositionTicks", 0L).coerceAtLeast(0L),
                playMethod = playStateObj.optString("PlayMethod", "").trim().takeIf { it.isNotEmpty() },
                isMuted = playStateObj.optBoolean("IsMuted", false),
                audioStreamIndex = if (playStateObj.has("AudioStreamIndex") && !playStateObj.isNull("AudioStreamIndex")) playStateObj.optInt("AudioStreamIndex") else null,
                subtitleStreamIndex = if (playStateObj.has("SubtitleStreamIndex") && !playStateObj.isNull("SubtitleStreamIndex")) playStateObj.optInt("SubtitleStreamIndex") else null
            )
        } else {
            null
        }

        val transcodingObj = obj.optJSONObject("TranscodingInfo")
        val transcodingDetails = transcodingObj?.let { parseTranscodingInfo(it) }

        val capsObj = obj.optJSONObject("Capabilities")
        val playableTypes = readStringList(obj.optJSONArray("PlayableMediaTypes"))
            .ifEmpty { readStringList(capsObj?.optJSONArray("PlayableMediaTypes")) }
            .ifEmpty { readStringList(obj.optJSONArray("SupportedMediaTypes")) }
        val supportedCommands = readStringList(obj.optJSONArray("SupportedCommands"))
            .ifEmpty { readStringList(capsObj?.optJSONArray("SupportedCommands")) }
        val supportsMediaControl = obj.optBoolean("SupportsMediaControl", capsObj?.optBoolean("SupportsMediaControl", false) == true)
        val profileObj = obj.optJSONObject("DeviceProfile") ?: capsObj?.optJSONObject("DeviceProfile")
        val profileHints = profileObj?.let { parseClientProfileHints(it) }?.takeIf { it.hasAnyProfileData }

        return SessionInfo(
            id = obj.optString("Id", ""),
            deviceId = obj.optString("DeviceId", ""),
            deviceName = obj.optString("DeviceName", "").trim().ifEmpty { "Unknown Device" },
            client = obj.optString("Client", "").trim().ifEmpty { "Jellyfin Client" },
            applicationVersion = obj.optString("ApplicationVersion", "").trim().takeIf { it.isNotEmpty() },
            userId = obj.optString("UserId", "").trim().takeIf { it.isNotEmpty() },
            userName = obj.optString("UserName", "").trim().takeIf { it.isNotEmpty() },
            remoteEndPoint = obj.optString("RemoteEndPoint", "").trim().takeIf { it.isNotEmpty() },
            isActive = obj.optBoolean("IsActive", false),
            lastActivityDate = lastActivity,
            lastActivityEpochMs = parseIso8601UtcMillis(lastActivity),
            supportsRemoteControl = obj.optBoolean("SupportsRemoteControl", false),
            nowPlaying = nowPlaying,
            playState = playState,
            transcodingVideoCodec = transcodingDetails?.videoCodec,
            transcodingAudioCodec = transcodingDetails?.audioCodec,
            playableMediaTypes = playableTypes,
            supportedCommands = supportedCommands,
            supportsMediaControl = supportsMediaControl,
            transcodingInfo = transcodingDetails,
            clientProfileHints = profileHints
        )
    }

    private fun parseTranscodingInfo(t: JSONObject): TranscodingInfoDetails {
        val reasons = readStringList(t.optJSONArray("TranscodeReasons"))
        return TranscodingInfoDetails(
            audioCodec = t.optString("AudioCodec", "").trim().takeIf { it.isNotEmpty() },
            videoCodec = t.optString("VideoCodec", "").trim().takeIf { it.isNotEmpty() },
            container = t.optString("Container", "").trim().takeIf { it.isNotEmpty() },
            isVideoDirect = if (t.has("IsVideoDirect") && !t.isNull("IsVideoDirect")) t.optBoolean("IsVideoDirect") else null,
            isAudioDirect = if (t.has("IsAudioDirect") && !t.isNull("IsAudioDirect")) t.optBoolean("IsAudioDirect") else null,
            bitrate = if (t.has("Bitrate") && !t.isNull("Bitrate")) t.optLong("Bitrate").takeIf { it > 0L } else null,
            framerate = if (t.has("Framerate") && !t.isNull("Framerate")) t.optDouble("Framerate").takeIf { it > 0.0 } else null,
            completionPercentage = if (t.has("CompletionPercentage") && !t.isNull("CompletionPercentage")) t.optDouble("CompletionPercentage") else null,
            width = if (t.has("Width") && !t.isNull("Width")) t.optInt("Width").takeIf { it > 0 } else null,
            height = if (t.has("Height") && !t.isNull("Height")) t.optInt("Height").takeIf { it > 0 } else null,
            audioChannels = if (t.has("AudioChannels") && !t.isNull("AudioChannels")) t.optInt("AudioChannels").takeIf { it > 0 } else null,
            hardwareAccelerationType = t.optString("HardwareAccelerationType", "").trim().takeIf { it.isNotEmpty() },
            transcodeReasons = reasons
        )
    }

    private fun parseClientProfileHints(profile: JSONObject): ClientProfileHints {
        val maxBitrate = if (profile.has("MaxStreamingBitrate") && !profile.isNull("MaxStreamingBitrate")) {
            profile.optLong("MaxStreamingBitrate").takeIf { it > 0L }
        } else null
        val dpContainers = LinkedHashSet<String>()
        val dpVideo = LinkedHashSet<String>()
        val dpAudio = LinkedHashSet<String>()
        val dpSubs = LinkedHashSet<String>()
        val tcContainers = LinkedHashSet<String>()
        val extSubs = LinkedHashSet<String>()
        val burnSubs = LinkedHashSet<String>()

        val dpArr = profile.optJSONArray("DirectPlayProfiles")
        if (dpArr != null) {
            for (i in 0 until dpArr.length()) {
                val p = dpArr.optJSONObject(i) ?: continue
                splitCsvLower(p.optString("Container", "")).forEach { dpContainers.add(it) }
                splitCsvLower(p.optString("VideoCodec", "")).forEach { dpVideo.add(it) }
                splitCsvLower(p.optString("AudioCodec", "")).forEach { dpAudio.add(it) }
            }
        }
        val tcArr = profile.optJSONArray("TranscodingProfiles")
        if (tcArr != null) {
            for (i in 0 until tcArr.length()) {
                val p = tcArr.optJSONObject(i) ?: continue
                splitCsvLower(p.optString("Container", "")).forEach { tcContainers.add(it) }
            }
        }
        val subArr = profile.optJSONArray("SubtitleProfiles")
        if (subArr != null) {
            for (i in 0 until subArr.length()) {
                val p = subArr.optJSONObject(i) ?: continue
                val fmt = p.optString("Format", "").trim().lowercase(Locale.ROOT)
                val method = p.optString("Method", "").trim().lowercase(Locale.ROOT)
                if (fmt.isEmpty()) continue
                when (method) {
                    "embed", "hls" -> dpSubs.add(fmt)
                    "external" -> extSubs.add(fmt)
                    "encode" -> burnSubs.add(fmt)
                }
            }
        }
        return ClientProfileHints(
            maxStreamingBitrate = maxBitrate,
            directPlayContainers = dpContainers,
            directPlayVideoCodecs = dpVideo,
            directPlayAudioCodecs = dpAudio,
            directPlaySubtitles = dpSubs,
            transcodingContainers = tcContainers,
            externalSubtitleFormats = extSubs,
            burnInSubtitleFormats = burnSubs
        )
    }

    private fun readStringList(arr: JSONArray?): List<String> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun splitCsvLower(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
    }

    @JvmStatic
    internal fun parseIso8601UtcMillis(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        return try {
            // Normalize fractional seconds / trailing Z / +00:00 for API 21 SimpleDateFormat
            var normalized = text
            val tIdx = normalized.indexOf('T')
            if (tIdx <= 0) return null
            normalized = normalized.replace("Z", "")
            val tzPlus = normalized.indexOf('+', tIdx)
            val tzMinus = normalized.indexOf('-', tIdx)
            val tzIdx = when {
                tzPlus > 0 && tzMinus > 0 -> minOf(tzPlus, tzMinus)
                tzPlus > 0 -> tzPlus
                tzMinus > 0 -> tzMinus
                else -> -1
            }
            if (tzIdx > 0) {
                normalized = normalized.substring(0, tzIdx)
            }
            val dotIdx = normalized.indexOf('.', tIdx)
            if (dotIdx > 0) {
                normalized = normalized.substring(0, dotIdx)
            }
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            sdf.parse(normalized)?.time
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun getEncodingConfiguration(context: Context?): ApiResult<JSONObject> {
        return executeAuthenticated(context, "GET", "/System/Configuration/encoding", null) { body ->
            if (body.isBlank()) throw IllegalStateException("Empty encoding configuration response")
            JSONObject(body)
        }
    }

    /**
     * Patches only Jellyfin hardware-acceleration fields in an existing EncodingOptions JSON
     * payload so every unrelated field (tonemapping, CRF, presets, fonts, queues, extensions,
     * seek strategy) is preserved verbatim.
     */
    @JvmStatic
    @JvmOverloads
    fun patchEncodingJsonForMode(
        currentJson: JSONObject,
        hwAccelType: String,
        enableHardwareEncoding: Boolean,
        allowHevcEncoding: Boolean,
        allowAv1Encoding: Boolean,
        disableHwDecodingOnly: Boolean = false,
        restoreDecodingCodecs: List<String>? = null
    ): JSONObject {
        val patched = JSONObject(currentJson.toString())
        patched.put("HardwareAccelerationType", hwAccelType)
        patched.put("EnableHardwareEncoding", enableHardwareEncoding)
        patched.put("AllowHevcEncoding", allowHevcEncoding)
        patched.put("AllowAv1Encoding", allowAv1Encoding)
        if (disableHwDecodingOnly) {
            patched.put("HardwareDecodingCodecs", JSONArray())
        } else if (!restoreDecodingCodecs.isNullOrEmpty()) {
            val arr = JSONArray()
            for (c in restoreDecodingCodecs) arr.put(c)
            patched.put("HardwareDecodingCodecs", arr)
        }
        return patched
    }

    @JvmStatic
    fun patchEncodingJsonForSoftwareFallback(currentJson: JSONObject): JSONObject {
        return patchEncodingJsonForMode(
            currentJson = currentJson,
            hwAccelType = "none",
            enableHardwareEncoding = false,
            allowHevcEncoding = false,
            allowAv1Encoding = false
        )
    }

    @JvmStatic
    fun areCodecSetsEqual(actualJson: JSONArray?, expected: List<String>): Boolean {
        val actualSet = mutableSetOf<String>()
        if (actualJson != null) {
            for (i in 0 until actualJson.length()) {
                val c = actualJson.optString(i, "").trim().lowercase(java.util.Locale.US)
                if (c.isNotEmpty()) actualSet.add(c)
            }
        }
        val expectedSet = expected.map { it.trim().lowercase(java.util.Locale.US) }.filter { it.isNotEmpty() }.toSet()
        return actualSet == expectedSet
    }

    /**
     * Applies updated encoding fields to the running Jellyfin instance via authenticated
     * GET -> patch -> POST /System/Configuration/encoding -> GET readback verification.
     * Avoids restarting the server and never interrupts healthy clients.
     */
    @JvmStatic
    @JvmOverloads
    fun applyLiveEncodingMode(
        context: Context?,
        hwAccelType: String,
        enableHardwareEncoding: Boolean,
        allowHevcEncoding: Boolean,
        allowAv1Encoding: Boolean,
        disableHwDecodingOnly: Boolean = false,
        restoreDecodingCodecs: List<String>? = null
    ): ApiResult<Boolean> {
        val current = getEncodingConfiguration(context)
        if (!current.success || current.data == null) {
            return ApiResult(
                success = false,
                statusCode = current.statusCode,
                authStatus = current.authStatus,
                data = false,
                errorMessage = current.errorMessage.ifEmpty { "Could not read live encoding config." }
            )
        }

        val curType = current.data.optString("HardwareAccelerationType", "")
        val curHwEnc = current.data.optBoolean("EnableHardwareEncoding", false)
        val curHevc = current.data.optBoolean("AllowHevcEncoding", false)
        val curAv1 = current.data.optBoolean("AllowAv1Encoding", false)
        val curDecCodecs = current.data.optJSONArray("HardwareDecodingCodecs")
        val decAlreadyEmpty = curDecCodecs == null || curDecCodecs.length() == 0
        val decAlreadyRestored = restoreDecodingCodecs.isNullOrEmpty() ||
            areCodecSetsEqual(curDecCodecs, restoreDecodingCodecs)
        if (curType.equals(hwAccelType, ignoreCase = true)
            && curHwEnc == enableHardwareEncoding
            && curHevc == allowHevcEncoding
            && curAv1 == allowAv1Encoding
            && (!disableHwDecodingOnly || decAlreadyEmpty)
            && decAlreadyRestored
        ) {
            return ApiResult(true, current.statusCode, AuthStatus.READY, true)
        }

        val patched = patchEncodingJsonForMode(
            current.data, hwAccelType, enableHardwareEncoding, allowHevcEncoding, allowAv1Encoding,
            disableHwDecodingOnly, restoreDecodingCodecs
        )
        val post = executeAuthenticated(
            context, "POST", "/System/Configuration/encoding", patched.toString()
        ) { true }
        if (!post.success) {
            return ApiResult(
                success = false,
                statusCode = post.statusCode,
                authStatus = post.authStatus,
                data = false,
                errorMessage = post.errorMessage.ifEmpty { "Failed to apply live encoding config." }
            )
        }

        val verify = getEncodingConfiguration(context)
        if (!verify.success || verify.data == null) {
            return ApiResult(
                success = false,
                statusCode = verify.statusCode,
                authStatus = verify.authStatus,
                data = false,
                errorMessage = verify.errorMessage.ifEmpty { "Live encoding config readback failed." }
            )
        }
        val appliedType = verify.data.optString("HardwareAccelerationType", "")
        val appliedHwEnc = verify.data.optBoolean("EnableHardwareEncoding", true)
        val appliedHevc = verify.data.optBoolean("AllowHevcEncoding", true)
        val appliedAv1 = verify.data.optBoolean("AllowAv1Encoding", true)
        val appliedDecCodecs = verify.data.optJSONArray("HardwareDecodingCodecs")
        val decCleared = appliedDecCodecs == null || appliedDecCodecs.length() == 0
        val decRestored = restoreDecodingCodecs.isNullOrEmpty() ||
            areCodecSetsEqual(appliedDecCodecs, restoreDecodingCodecs)
        val matched = appliedType.equals(hwAccelType, ignoreCase = true)
            && appliedHwEnc == enableHardwareEncoding
            && appliedHevc == allowHevcEncoding
            && appliedAv1 == allowAv1Encoding
            && (!disableHwDecodingOnly || decCleared)
            && decRestored
        return if (matched) {
            ApiResult(true, verify.statusCode, AuthStatus.READY, true)
        } else {
            ApiResult(
                success = false,
                statusCode = verify.statusCode,
                authStatus = AuthStatus.FAILED,
                data = false,
                errorMessage = "Readback mismatch: type=$appliedType hwEnc=$appliedHwEnc decRestored=$decRestored"
            )
        }
    }

    @JvmStatic
    fun applyLiveSoftwareEncodingFallback(context: Context?): ApiResult<Boolean> {
        return applyLiveEncodingMode(
            context = context,
            hwAccelType = "none",
            enableHardwareEncoding = false,
            allowHevcEncoding = false,
            allowAv1Encoding = false
        )
    }

    /**
     * Patches only Jellyfin's native transcoding throttle fields so all other encoding fields
     * (hardware mode, CRF, tone mapping, fonts, queues, extensions) stay untouched.
     */
    @JvmStatic
    fun patchEncodingJsonForThrottling(
        currentJson: JSONObject,
        enableThrottling: Boolean,
        throttleDelaySeconds: Int
    ): JSONObject {
        val patched = JSONObject(currentJson.toString())
        patched.put("EnableThrottling", enableThrottling)
        patched.put("ThrottleDelaySeconds", throttleDelaySeconds.coerceIn(30, 600))
        return patched
    }

    /** Applies Jellyfin's native throttling controls live via GET -> patch -> POST -> GET. */
    @JvmStatic
    fun applyLiveThrottlingMode(
        context: Context?,
        enableThrottling: Boolean,
        throttleDelaySeconds: Int
    ): ApiResult<Boolean> {
        val safeDelay = throttleDelaySeconds.coerceIn(30, 600)
        val current = getEncodingConfiguration(context)
        if (!current.success || current.data == null) {
            return ApiResult(false, current.statusCode, current.authStatus, false,
                current.errorMessage.ifEmpty { "Could not read live encoding config." })
        }
        val curEnabled = current.data.optBoolean("EnableThrottling", false)
        val curDelay = current.data.optInt("ThrottleDelaySeconds", 180)
        if (curEnabled == enableThrottling && curDelay == safeDelay) {
            return ApiResult(true, current.statusCode, AuthStatus.READY, true)
        }
        val patched = patchEncodingJsonForThrottling(current.data, enableThrottling, safeDelay)
        val post = executeAuthenticated(
            context, "POST", "/System/Configuration/encoding", patched.toString()
        ) { true }
        if (!post.success) {
            return ApiResult(false, post.statusCode, post.authStatus, false,
                post.errorMessage.ifEmpty { "Failed to apply live throttling config." })
        }
        val verify = getEncodingConfiguration(context)
        if (!verify.success || verify.data == null) {
            return ApiResult(false, verify.statusCode, verify.authStatus, false,
                verify.errorMessage.ifEmpty { "Live throttling config readback failed." })
        }
        val matched = verify.data.optBoolean("EnableThrottling", !enableThrottling) == enableThrottling
            && verify.data.optInt("ThrottleDelaySeconds", -1) == safeDelay
        return if (matched) {
            ApiResult(true, verify.statusCode, AuthStatus.READY, true)
        } else {
            ApiResult(false, verify.statusCode, AuthStatus.FAILED, false, "Throttling readback mismatch")
        }
    }

    private fun <T> executeAuthenticated(
        context: Context?,
        method: String,
        endpoint: String,
        jsonBody: String?,
        parser: (String) -> T
    ): ApiResult<T> {
        var auth = resolveAuthToken(context, forceRefresh = false)
        if (auth.status != AuthStatus.READY || auth.token.isNullOrBlank()) {
            return ApiResult(
                success = false,
                statusCode = if (auth.status == AuthStatus.AUTH_REQUIRED) 401 else 0,
                authStatus = auth.status,
                errorMessage = auth.message
            )
        }

        var resp = rawRequest(method, endpoint, auth.token, jsonBody)
        if (resp.code == 401) {
            // Re-resolve once in case cached token expired or rotated.
            auth = resolveAuthToken(context, forceRefresh = true)
            if (auth.status == AuthStatus.READY && !auth.token.isNullOrBlank()) {
                resp = rawRequest(method, endpoint, auth.token, jsonBody)
            }
        }

        if (resp.code in 200..299) {
            return try {
                val parsed = parser(resp.body)
                persistStatus(context, AuthStatus.READY)
                ApiResult(true, resp.code, AuthStatus.READY, parsed)
            } catch (t: Throwable) {
                ApiResult(false, resp.code, AuthStatus.FAILED, errorMessage = "Response parse error: ${t.message}")
            }
        }

        if (resp.code == 401 || resp.code == 403) {
            clearCachedToken(context)
            persistStatus(context, AuthStatus.AUTH_REQUIRED)
            return ApiResult(
                success = false,
                statusCode = resp.code,
                authStatus = AuthStatus.AUTH_REQUIRED,
                errorMessage = "Jellyfin rejected credentials (HTTP ${resp.code}). Sign in required."
            )
        }

        if (resp.code <= 0) {
            if (resp.timedOut) {
                return ApiResult(
                    success = false,
                    statusCode = 408,
                    authStatus = AuthStatus.FAILED,
                    errorMessage = resp.error.ifEmpty { "Request timed out." }
                )
            }
            persistStatus(context, AuthStatus.SERVER_OFFLINE)
            return ApiResult(
                success = false,
                statusCode = 0,
                authStatus = AuthStatus.SERVER_OFFLINE,
                errorMessage = resp.error.ifEmpty { "Jellyfin server unreachable." }
            )
        }

        return ApiResult(
            success = false,
            statusCode = resp.code,
            authStatus = AuthStatus.FAILED,
            errorMessage = "HTTP ${resp.code}: ${resp.error}"
        )
    }

    private fun tryAutoAuthenticateKnownUsers(context: Context): AuthResolution? {
        val candidates = ArrayList<Pair<String, String>>()
        try {
            val users = JellyfinAccountManager.getRegisteredUsers(context)
                .sortedByDescending { it.isAdmin }
            for (user in users) {
                if (user.username.isNullOrBlank()) continue
                val known = user.knownPlaintextPassword
                    ?: JellyfinAccountManager.getKnownPassword(context, user.username)
                if (known != null) {
                    candidates.add(user.username to known)
                }
                if (!user.hasPassword) {
                    candidates.add(user.username to "")
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "User enumeration skipped during auto-auth: ${t.message}")
        }

        for ((username, password) in candidates.distinct()) {
            val res = authenticateWithCredentials(context, username, password)
            if (res.status == AuthStatus.READY) {
                return res
            }
        }
        return null
    }

    private fun upgradeSessionToPersistentApiKey(sessionToken: String): String? {
        return try {
            val createResp = rawRequest(
                "POST",
                "/Auth/Keys?app=${URLEncoder.encode(FISHBOWL_API_KEY_NAME, "UTF-8")}",
                sessionToken,
                ""
            )
            if (createResp.code !in 200..299) {
                return null
            }
            val listResp = rawRequest("GET", "/Auth/Keys", sessionToken, null)
            if (listResp.code !in 200..299 || listResp.body.isBlank()) {
                return null
            }
            val json = JSONObject(listResp.body)
            val items = json.optJSONArray("Items") ?: return null
            for (i in items.length() - 1 downTo 0) {
                val obj = items.optJSONObject(i) ?: continue
                val app = obj.optString("AppName", "")
                val token = obj.optString("AccessToken", "").trim()
                if (FISHBOWL_API_KEY_NAME.equals(app, ignoreCase = true) && token.isNotEmpty()) {
                    return token
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun pingAuthenticated(token: String): Boolean {
        val resp = rawRequest("GET", "/System/Info", token, null, 1500, 2000)
        return resp.code in 200..299
    }

    private data class RawHttpResponse(
        val code: Int,
        val body: String,
        val error: String = "",
        val timedOut: Boolean = false
    )

    private fun rawRequest(
        method: String,
        endpoint: String,
        token: String?,
        jsonBody: String?,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): RawHttpResponse {
        var conn: HttpURLConnection? = null
        return try {
            val normalizedEndpoint = if (endpoint.startsWith("/")) endpoint else "/$endpoint"
            val url = URL(getBaseUrl() + normalizedEndpoint)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                this.connectTimeout = connectTimeoutMs
                this.readTimeout = readTimeoutMs
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", buildMediaBrowserAuthHeader(token))
                if (!token.isNullOrBlank()) {
                    setRequestProperty("X-Emby-Token", token.trim())
                }
                if (jsonBody != null && method != "GET" && method != "DELETE") {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
                    setFixedLengthStreamingMode(bytes.size)
                    outputStream.use { out -> out.write(bytes) }
                } else if (method == "POST") {
                    setFixedLengthStreamingMode(0)
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = readStreamSafe(stream)
            RawHttpResponse(code, body, if (code in 200..299) "" else body)
        } catch (t: SocketTimeoutException) {
            RawHttpResponse(0, "", t.message ?: "Request timed out", timedOut = true)
        } catch (t: Throwable) {
            RawHttpResponse(0, "", t.message ?: t.javaClass.simpleName)
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {}
        }
    }

    private fun readStreamSafe(stream: InputStream?): String {
        if (stream == null) return ""
        return try {
            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                val sb = StringBuilder()
                var line: String? = reader.readLine()
                while (line != null) {
                    sb.append(line).append('\n')
                    line = reader.readLine()
                }
                sb.toString().trim()
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun getPrefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun persistToken(
        context: Context?,
        token: String,
        userId: String?,
        username: String?,
        status: AuthStatus
    ) {
        if (context == null) return
        val encrypted = com.fishbowl.app.security.FishbowlKeystoreCrypto.encrypt(context, token)
        val editor = getPrefs(context).edit()
            .putString(KEY_API_KEY_NAME, FISHBOWL_API_KEY_NAME)
            .putString(KEY_LAST_AUTH_STATUS, status.name)
        if (!encrypted.isNullOrBlank()) {
            editor.putString(KEY_API_TOKEN, "$ENC_TOKEN_PREFIX$encrypted")
        } else {
            // Fail closed: do not persist plaintext API tokens if encryption fails.
            editor.remove(KEY_API_TOKEN)
        }
        if (!userId.isNullOrBlank()) editor.putString(KEY_LAST_USER_ID, userId)
        if (!username.isNullOrBlank()) editor.putString(KEY_LAST_USERNAME, username)
        editor.apply()
    }

    private fun persistStatus(context: Context?, status: AuthStatus) {
        if (context == null) return
        getPrefs(context).edit().putString(KEY_LAST_AUTH_STATUS, status.name).apply()
    }

    private fun generateAccessToken(): String {
        return UUID.randomUUID().toString().replace("-", "").lowercase(Locale.US)
    }

    internal fun formatJellyfinUtcTimestamp(epochMillis: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(epochMillis)) + ".0000000"
    }

    private fun tableExists(db: SQLiteDatabase, tableName: String): Boolean {
        return try {
            db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                arrayOf(tableName)
            ).use { c ->
                c.moveToFirst()
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun querySingleString(db: SQLiteDatabase, sql: String, args: Array<String>): String? {
        return try {
            db.rawQuery(sql, args).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) {
                    c.getString(0)?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun executePragmaIgnoreError(db: SQLiteDatabase?, sql: String) {
        if (db == null) return
        try {
            db.rawQuery(sql, null).use { c -> c.moveToFirst() }
        } catch (_: Throwable) {}
    }
}
