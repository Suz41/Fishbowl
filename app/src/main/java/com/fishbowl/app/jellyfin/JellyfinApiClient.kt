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
    fun isDatabaseWriteBlocked(): Boolean {
        if (bypassProcessGuardForTesting) return false
        try {
            val jc = JellyfinController.getInstance()
            if (jc != null && jc.isProcessActive) return true
        } catch (_: Throwable) {}
        try {
            if (BackupRestoreManager.isJellyfinProcessRunning()) return true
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
    fun ensureLocalApiKeyIfStopped(context: Context?, dbFileOverride: File? = null): String? {
        val dbFile = dbFileOverride ?: resolveJellyfinDatabaseFile(context)
        return ensureLocalApiKeyInDb(dbFile, context)
    }

    /**
     * Inserts or returns Fishbowl's dedicated `"FishBowl"` token from Jellyfin's `ApiKeys` table.
     * Refuses writes if Jellyfin is currently running to protect SQLite consistency.
     */
    @JvmStatic
    @JvmOverloads
    fun ensureLocalApiKeyInDb(dbFile: File, context: Context? = null): String? {
        if (!dbFile.exists() || !dbFile.isFile || dbFile.length() == 0L) {
            return null
        }
        if (isDatabaseWriteBlocked()) {
            Log.w(TAG, "Refusing direct ApiKeys write while Jellyfin process is active.")
            return null
        }

        synchronized(DB_WRITE_LOCK) {
            if (isDatabaseWriteBlocked()) return null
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
        return prefs.getString(KEY_API_TOKEN, null)?.trim()?.takeIf { it.isNotEmpty() }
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
        val path = "/Users/$userId/Items?Recursive=true&IncludeItemTypes=$encTypes&Fields=Path,ProviderIds,UserData"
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
        val error: String = ""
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
        val editor = getPrefs(context).edit()
            .putString(KEY_API_TOKEN, token)
            .putString(KEY_API_KEY_NAME, FISHBOWL_API_KEY_NAME)
            .putString(KEY_LAST_AUTH_STATUS, status.name)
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
