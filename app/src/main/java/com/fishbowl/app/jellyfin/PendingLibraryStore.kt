package com.fishbowl.app.jellyfin

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.fishbowl.app.core.AppPaths
import com.fishbowl.app.core.HostMaintenance
import com.fishbowl.app.core.HostResourcePolicy
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.diagnostics.DiagnosticsOptimizer
import com.fishbowl.app.diagnostics.ResourceMonitor
import com.fishbowl.app.diagnostics.DiagnosticHistory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.LinkedHashSet
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages Jellyfin library creation, multi-path editing, and removal directly inside Fishbowl
 * whether the server is online or offline. Offline changes are queued in SharedPreferences and
 * synced automatically once Jellyfin starts, followed by a library scan.
 *
 * When the server is offline, existing libraries are read directly from Jellyfin's on-disk
 * `root/default/` virtual-folder layout (`*.mblink`, `*.collection`, `options.xml`) so current
 * libraries always appear accurately before starting the server.
 */
object PendingLibraryStore {

    private const val TAG = "PendingLibraryStore"
    private const val PREFS_NAME = "fishbowl_pending_libraries"
    private const val KEY_PENDING_OPS = "pending_ops_json"
    private const val KEY_CACHED_LIBRARIES = "cached_libraries_json"
    private const val KEY_LAST_FULL_SCAN_WALL_MS = "last_full_scan_wall_ms"
    private const val AUTO_SCAN_COOLDOWN_MS = 60_000L
    private const val SERVER_START_SKIP_WINDOW_MS = 30L * 60L * 1000L

    const val OP_ADD = "ADD"
    const val OP_REMOVE = "REMOVE"
    const val OP_REMOVE_PATH = "REMOVE_PATH"

    private val PATH_TAG_REGEX = Regex("<Path>([^<]+)</Path>", RegexOption.IGNORE_CASE)

    private val syncInFlight = AtomicBoolean(false)
    private val autoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-library-sync").apply { isDaemon = true }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val statusListeners = CopyOnWriteArraySet<LiveStatusListener>()

    @Volatile
    private var lastAutoScanElapsedMs = 0L

    @Volatile
    private var lastConfirmedFullScanElapsedMs = -1L

    @Volatile
    private var currentLiveStatus = LiveScanStatus()

    data class LiveScanStatus(
        val active: Boolean = false,
        val percent: Int = 0, // -1 indeterminate
        val message: String = "",
        val isSyncingLibs: Boolean = false
    )

    interface LiveStatusListener {
        fun onLiveStatusChanged(status: LiveScanStatus)
    }

    @JvmStatic
    fun getLiveStatus(): LiveScanStatus = currentLiveStatus

    @JvmStatic
    fun addLiveStatusListener(listener: LiveStatusListener) {
        statusListeners.add(listener)
        val snap = currentLiveStatus
        mainHandler.post { listener.onLiveStatusChanged(snap) }
    }

    @JvmStatic
    fun removeLiveStatusListener(listener: LiveStatusListener) {
        statusListeners.remove(listener)
    }

    @JvmStatic
    fun publishExternalScanProgress(active: Boolean, percent: Int, message: String) {
        publishLiveStatus(LiveScanStatus(active = active, percent = percent, message = message, isSyncingLibs = false))
    }

    private fun publishLiveStatus(status: LiveScanStatus) {
        currentLiveStatus = status
        mainHandler.post {
            for (l in statusListeners) {
                l.onLiveStatusChanged(status)
            }
        }
    }

    @JvmStatic
    fun isScanActiveState(state: JellyfinLibrarySync.ScanState?): Boolean =
        state == JellyfinLibrarySync.ScanState.PREFLIGHT ||
            state == JellyfinLibrarySync.ScanState.RUNNING ||
            state == JellyfinLibrarySync.ScanState.RECONCILING

    private fun scanProgressBridge() = object : JellyfinLibrarySync.ProgressListener {
        override fun onProgress(progress: JellyfinLibrarySync.ScanProgress) {
            if (!isScanActiveState(progress.state)) {
                publishLiveStatus(LiveScanStatus())
                return
            }
            val pct = progress.progressPercent.coerceIn(0, 100)
            val msg = progress.stageMessage.ifBlank { "Scanning Jellyfin libraries..." }
            publishLiveStatus(
                LiveScanStatus(
                    active = true,
                    percent = if (pct > 0) pct else -1,
                    message = msg,
                    isSyncingLibs = false
                )
            )
        }
    }

    data class PendingLibraryOp(
        val id: String,
        val op: String,
        val name: String,
        val collectionType: String,
        val path: String,
        val createdAtMs: Long
    )

    data class LibraryActionResult(
        val appliedLive: Boolean,
        val queuedOffline: Boolean,
        val success: Boolean,
        val message: String
    )

    data class SyncSummary(
        val syncedAdds: Int = 0,
        val syncedRemoves: Int = 0,
        val remainingPending: Int = 0,
        val scanStarted: Boolean = false,
        val serverOnline: Boolean = false,
        val errorMessage: String? = null
    )

    data class LibrariesSnapshot(
        val liveLibraries: List<JellyfinApiClient.VirtualFolderInfo>,
        val pendingOps: List<PendingLibraryOp>,
        val serverOnline: Boolean,
        val loadedFromDisk: Boolean = false,
        val message: String = ""
    )

    @JvmStatic
    fun getPendingOps(context: Context): List<PendingLibraryOp> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PENDING_OPS, "[]") ?: "[]"
        return parsePendingOps(raw)
    }

    @JvmStatic
    fun getCachedLibraries(context: Context): List<JellyfinApiClient.VirtualFolderInfo> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CACHED_LIBRARIES, "[]") ?: "[]"
        return parseCachedLibraries(raw)
    }

    @JvmStatic
    fun removePendingOp(context: Context, opId: String) {
        val appCtx = context.applicationContext
        synchronized(this) {
            val filtered = getPendingOps(appCtx).filterNot { it.id == opId }
            savePendingOps(appCtx, filtered)
        }
    }

    @JvmStatic
    fun clearAllForTesting(context: Context) {
        deferred.set(null)
        lastAutoScanElapsedMs = 0L
        lastConfirmedFullScanElapsedMs = -1L
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    /**
     * Reads Jellyfin's on-disk virtual folder definitions directly from `root/default/`.
     */
    @JvmStatic
    @JvmOverloads
    fun readLocalDiskLibraries(rootDefaultDirOverride: File? = null): List<JellyfinApiClient.VirtualFolderInfo> {
        val rootDir = rootDefaultDirOverride
            ?: File(AppPaths.homeDir, ".local/share/jellyfin/root/default")
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        val folders = rootDir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
            ?: return emptyList()

        val result = ArrayList<JellyfinApiClient.VirtualFolderInfo>(folders.size)
        for (dir in folders) {
            val children = dir.listFiles() ?: continue
            var detectedType = "mixed"
            val paths = LinkedHashSet<String>()

            for (f in children) {
                val lower = f.name.lowercase(Locale.ROOT)
                when {
                    lower.endsWith(".collection") -> {
                        val marker = lower.removeSuffix(".collection")
                        detectedType = when (marker) {
                            "movies" -> "movies"
                            "tvshows" -> "tvshows"
                            "music" -> "music"
                            "homevideos" -> "homevideos"
                            "musicvideos" -> "musicvideos"
                            "books" -> "books"
                            else -> "mixed"
                        }
                    }
                    lower.endsWith(".mblink") && f.isFile -> {
                        try {
                            val target = f.readText(Charsets.UTF_8).trim()
                            if (target.startsWith("/")) paths.add(target)
                        } catch (_: Throwable) {}
                    }
                    lower == "options.xml" && f.isFile -> {
                        try {
                            val xml = f.readText(Charsets.UTF_8)
                            PATH_TAG_REGEX.findAll(xml).forEach { m ->
                                val p = unescapeXml(m.groupValues[1].trim())
                                if (p.startsWith("/")) paths.add(p)
                            }
                        } catch (_: Throwable) {}
                    }
                }
            }
            result.add(
                JellyfinApiClient.VirtualFolderInfo(
                    name = dir.name,
                    collectionType = detectedType,
                    itemId = "",
                    locations = paths.toList()
                )
            )
        }
        return result
    }

    @JvmStatic
    fun fetchLibrariesSnapshot(context: Context): LibrariesSnapshot {
        val appCtx = context.applicationContext
        val pending = getPendingOps(appCtx)
        val res = JellyfinApiClient.getVirtualFolders(appCtx)
        return if (res.success && res.data != null) {
            saveCachedLibraries(appCtx, res.data)
            LibrariesSnapshot(
                liveLibraries = res.data,
                pendingOps = pending,
                serverOnline = true
            )
        } else {
            val diskLibs = readLocalDiskLibraries()
            val offlineLibs = if (diskLibs.isNotEmpty()) diskLibs else getCachedLibraries(appCtx)
            val fromDisk = diskLibs.isNotEmpty()
            val msg = when (res.authStatus) {
                JellyfinApiClient.AuthStatus.SERVER_OFFLINE ->
                    if (fromDisk) "Server offline · Showing current libraries on disk"
                    else "Server offline · Showing saved & pending libraries"
                JellyfinApiClient.AuthStatus.AUTH_REQUIRED ->
                    if (fromDisk) "Sign in needed · Showing current libraries on disk"
                    else "Sign in required · Showing saved & pending libraries"
                else -> res.errorMessage.ifBlank { "Could not refresh libraries" }
            }
            LibrariesSnapshot(
                liveLibraries = offlineLibs,
                pendingOps = pending,
                serverOnline = false,
                loadedFromDisk = fromDisk,
                message = msg
            )
        }
    }

    @JvmStatic
    fun addOrQueueLibrary(
        context: Context,
        rawName: String,
        rawCollectionType: String,
        rawPath: String
    ): LibraryActionResult = addOrQueueLibraryPaths(context, rawName, rawCollectionType, listOf(rawPath))

    @JvmStatic
    fun addOrQueueLibraryPaths(
        context: Context,
        rawName: String,
        rawCollectionType: String,
        rawPaths: List<String>
    ): LibraryActionResult {
        val appCtx = context.applicationContext
        val name = rawName.trim()
        val collectionType = normalizeCollectionType(rawCollectionType)
        if (name.isEmpty()) {
            return LibraryActionResult(false, false, false, "Enter a library name.")
        }
        val cleanPaths = LinkedHashSet<String>()
        for (raw in rawPaths) {
            val p = raw.trim()
            if (p.isEmpty()) continue
            if (!p.startsWith("/") || p.contains("..") || p.contains("\u0000")) {
                return LibraryActionResult(false, false, false, "Invalid folder path: $p")
            }
            cleanPaths.add(p)
        }
        if (cleanPaths.isEmpty()) {
            return LibraryActionResult(false, false, false, "Add at least one folder path.")
        }
        for (p in cleanPaths) {
            try {
                val dir = File(p)
                if (!dir.exists()) dir.mkdirs()
            } catch (_: Throwable) {}
        }

        // Try live server first.
        val existingRes = JellyfinApiClient.getVirtualFolders(appCtx)
        if (existingRes.success && existingRes.data != null) {
            val existing = existingRes.data.firstOrNull { it.name.equals(name, ignoreCase = true) }
            val pathsList = cleanPaths.toList()
            val ok: Boolean
            val errMsg: String
            if (existing != null) {
                var allOk = true
                var lastErr = ""
                for (p in pathsList) {
                    if (existing.locations.any { it.equals(p, ignoreCase = true) }) continue
                    val addRes = JellyfinApiClient.addPathToVirtualFolder(appCtx, existing.name, p, refreshLibrary = false)
                    if (!addRes.success) {
                        allOk = false
                        lastErr = addRes.errorMessage
                    }
                }
                ok = allOk
                errMsg = lastErr
            } else {
                val addRes = JellyfinApiClient.addVirtualFolder(
                    appCtx, name, collectionType, pathsList, refreshLibrary = true
                )
                ok = addRes.success
                errMsg = addRes.errorMessage
            }

            return if (ok) {
                synchronized(this) {
                    val remaining = getPendingOps(appCtx).filterNot { op ->
                        op.op == OP_ADD && op.name.equals(name, ignoreCase = true) &&
                            pathsList.any { it.equals(op.path, ignoreCase = true) }
                    }
                    savePendingOps(appCtx, remaining)
                }
                fetchLibrariesSnapshot(appCtx)
                triggerScanInBackground(appCtx)
                LibraryActionResult(
                    appliedLive = true,
                    queuedOffline = false,
                    success = true,
                    message = if (existing != null) {
                        "Updated \"$name\" (${pathsList.size} folder(s)) and started scan."
                    } else {
                        "Library \"$name\" added (${pathsList.size} folder(s)) and scan started."
                    }
                )
            } else {
                LibraryActionResult(
                    appliedLive = false,
                    queuedOffline = false,
                    success = false,
                    message = errMsg.ifBlank { "Jellyfin rejected library creation." }
                )
            }
        }

        if (existingRes.authStatus == JellyfinApiClient.AuthStatus.AUTH_REQUIRED) {
            return LibraryActionResult(
                appliedLive = false,
                queuedOffline = false,
                success = false,
                message = "Jellyfin authentication required before adding libraries."
            )
        }

        for (p in cleanPaths) {
            queuePendingOp(
                appCtx,
                PendingLibraryOp(
                    id = UUID.randomUUID().toString(),
                    op = OP_ADD,
                    name = name,
                    collectionType = collectionType,
                    path = p,
                    createdAtMs = System.currentTimeMillis()
                )
            )
        }
        return LibraryActionResult(
            appliedLive = false,
            queuedOffline = true,
            success = true,
            message = "Saved \"$name\" (${cleanPaths.size} folder(s)). Will sync & scan when server starts."
        )
    }

    @JvmStatic
    fun removeOrQueuePathFromLibrary(context: Context, rawName: String, rawPath: String): LibraryActionResult {
        val appCtx = context.applicationContext
        val name = rawName.trim()
        val path = rawPath.trim()
        if (name.isEmpty() || path.isEmpty()) {
            return LibraryActionResult(false, false, false, "Invalid library or folder path.")
        }
        val res = JellyfinApiClient.removePathFromVirtualFolder(appCtx, name, path, refreshLibrary = true)
        if (res.success) {
            synchronized(this) {
                val remaining = getPendingOps(appCtx).filterNot {
                    it.name.equals(name, ignoreCase = true) && it.path.equals(path, ignoreCase = true)
                }
                savePendingOps(appCtx, remaining)
            }
            fetchLibrariesSnapshot(appCtx)
            return LibraryActionResult(true, false, true, "Removed folder from \"$name\".")
        }
        if (res.authStatus == JellyfinApiClient.AuthStatus.SERVER_OFFLINE) {
            queuePendingOp(
                appCtx,
                PendingLibraryOp(
                    id = UUID.randomUUID().toString(),
                    op = OP_REMOVE_PATH,
                    name = name,
                    collectionType = "",
                    path = path,
                    createdAtMs = System.currentTimeMillis()
                )
            )
            return LibraryActionResult(false, true, true, "Queued folder removal from \"$name\" for next server start.")
        }
        return LibraryActionResult(false, false, false, res.errorMessage.ifBlank { "Could not remove folder." })
    }

    @JvmStatic
    fun removeOrQueueLibrary(context: Context, rawName: String): LibraryActionResult {
        val appCtx = context.applicationContext
        val name = rawName.trim()
        if (name.isEmpty()) {
            return LibraryActionResult(false, false, false, "Invalid library name.")
        }
        val res = JellyfinApiClient.removeVirtualFolder(appCtx, name, refreshLibrary = true)
        if (res.success) {
            synchronized(this) {
                val remaining = getPendingOps(appCtx).filterNot { it.name.equals(name, ignoreCase = true) }
                savePendingOps(appCtx, remaining)
            }
            fetchLibrariesSnapshot(appCtx)
            return LibraryActionResult(true, false, true, "Removed library \"$name\".")
        }
        if (res.authStatus == JellyfinApiClient.AuthStatus.SERVER_OFFLINE) {
            queuePendingOp(
                appCtx,
                PendingLibraryOp(
                    id = UUID.randomUUID().toString(),
                    op = OP_REMOVE,
                    name = name,
                    collectionType = "",
                    path = "",
                    createdAtMs = System.currentTimeMillis()
                )
            )
            return LibraryActionResult(
                appliedLive = false,
                queuedOffline = true,
                success = true,
                message = "Queued removal of \"$name\" for when the server starts."
            )
        }
        return LibraryActionResult(false, false, false, res.errorMessage.ifBlank { "Could not remove library." })
    }

    // Coalesce startup, app-open and remount work until a successful idle session poll.
    private val deferred = java.util.concurrent.atomic.AtomicReference<String?>()
    private val deferredWorkerQueued = AtomicBoolean(false)

    @JvmStatic
    fun shouldSkipRedundantServerStartScan(
        reason: String,
        hasPendingOrChanged: Boolean,
        lastConfirmedFullScanWallMs: Long,
        nowWallMs: Long
    ): Boolean {
        if (reason != "server_start" || hasPendingOrChanged) return false
        if (lastConfirmedFullScanWallMs <= 0L || nowWallMs < lastConfirmedFullScanWallMs) return false
        return (nowWallMs - lastConfirmedFullScanWallMs) < SERVER_START_SKIP_WINDOW_MS
    }

    @JvmStatic
    fun requestAutoScan(reason: String) {
        if (reason == "drive_returned" || reason == "drive_recheck") {
            lastConfirmedFullScanElapsedMs = -1L
        }
        while (true) {
            val old = deferred.get()
            val merged = HostResourcePolicy.mergeScanReason(old, reason)
            if (deferred.compareAndSet(old, merged)) return
        }
    }

    @JvmStatic
    fun runDeferredScan(context: Context) {
        if (syncInFlight.get() || JellyfinLibrarySync.isScanInProgress()) return
        if (!deferredWorkerQueued.compareAndSet(false, true)) return
        val reason = deferred.getAndSet(null)
        if (reason == null) {
            deferredWorkerQueued.set(false)
            return
        }
        val appCtx = context.applicationContext
        autoExecutor.execute {
            try {
                // The executor may have queued behind other work. Recheck pressure and the
                // last observed playback grace period immediately before optional work starts.
                val ram = DiagnosticsOptimizer.getRamHealth(appCtx)
                val thermal = ResourceMonitor(appCtx).getThermalStatus()
                val now = SystemClock.elapsedRealtime()
                HostMaintenance.observeResources(thermal, ram.totalBytes, ram.availBytes, ram.isLowMemory, now)
                if (!JellyfinController.getInstance().isRunning ||
                    JellyfinLibrarySync.isScanInProgress() ||
                    !HostMaintenance.canRun(false, thermal >= 2, ram.isLowMemory,
                        JellyfinController.getAvailableInternalStorageMb(), now)) {
                    requestAutoScan(reason)
                    return@execute
                }
                val result = syncPendingAndAutoScan(appCtx, true, reason)
                if (!result.serverOnline) requestAutoScan(reason)
            } catch (e: Exception) {
                Log.w(TAG, "Auto library sync/scan failed ($reason)", e)
                requestAutoScan(reason)
            } finally {
                deferredWorkerQueued.set(false)
            }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun syncPendingAndAutoScan(
        context: Context,
        triggerScanWhenEmpty: Boolean = true,
        reason: String = "manual"
    ): SyncSummary {
        val appCtx = context.applicationContext
        if (!syncInFlight.compareAndSet(false, true)) {
            return SyncSummary(remainingPending = getPendingOps(appCtx).size)
        }
        try {
            val pending = getPendingOps(appCtx)
            if (pending.isNotEmpty()) {
                publishLiveStatus(LiveScanStatus(active = true, percent = -1, message = "Syncing ${pending.size} pending library change(s)...", isSyncingLibs = true))
            }
            val liveRes = JellyfinApiClient.getVirtualFolders(appCtx)
            if (!liveRes.success || liveRes.data == null) {
                publishLiveStatus(LiveScanStatus())
                return SyncSummary(
                    remainingPending = pending.size,
                    serverOnline = false,
                    errorMessage = liveRes.errorMessage
                )
            }

            val currentFolders = ArrayList(liveRes.data)
            if (HostMaintenance.offline(currentFolders.flatMap { it.locations } + pending.map { it.path })) {
                return SyncSummary(remainingPending = pending.size, serverOnline = true,
                    errorMessage = "Library storage disconnected. Waiting for remount.")
            }
            val remaining = ArrayList<PendingLibraryOp>()
            var adds = 0
            var removes = 0

            for (op in pending) {
                when (op.op) {
                    OP_ADD -> {
                        val existingIdx = currentFolders.indexOfFirst { it.name.equals(op.name, ignoreCase = true) }
                        val ok = if (existingIdx >= 0) {
                            val existing = currentFolders[existingIdx]
                            if (existing.locations.any { it.equals(op.path, ignoreCase = true) }) {
                                true
                            } else {
                                val res = JellyfinApiClient.addPathToVirtualFolder(
                                    appCtx, existing.name, op.path, refreshLibrary = false
                                )
                                if (res.success) {
                                    currentFolders[existingIdx] = existing.copy(
                                        locations = existing.locations + op.path
                                    )
                                }
                                res.success
                            }
                        } else {
                            val res = JellyfinApiClient.addVirtualFolder(
                                appCtx, op.name, op.collectionType, listOf(op.path), refreshLibrary = false
                            )
                            if (res.success) {
                                currentFolders.add(
                                    JellyfinApiClient.VirtualFolderInfo(
                                        op.name, op.collectionType, "", listOf(op.path)
                                    )
                                )
                            }
                            res.success
                        }
                        if (ok) adds++ else remaining.add(op)
                    }
                    OP_REMOVE_PATH -> {
                        val existingIdx = currentFolders.indexOfFirst { it.name.equals(op.name, ignoreCase = true) }
                        val ok = if (existingIdx < 0) {
                            true
                        } else {
                            val existing = currentFolders[existingIdx]
                            if (existing.locations.none { it.equals(op.path, ignoreCase = true) }) {
                                true
                            } else {
                                val res = JellyfinApiClient.removePathFromVirtualFolder(
                                    appCtx, existing.name, op.path, refreshLibrary = false
                                )
                                if (res.success) {
                                    currentFolders[existingIdx] = existing.copy(
                                        locations = existing.locations.filterNot { it.equals(op.path, ignoreCase = true) }
                                    )
                                }
                                res.success
                            }
                        }
                        if (ok) removes++ else remaining.add(op)
                    }
                    OP_REMOVE -> {
                        val existing = currentFolders.firstOrNull { it.name.equals(op.name, ignoreCase = true) }
                        val ok = if (existing == null) {
                            true
                        } else {
                            JellyfinApiClient.removeVirtualFolder(appCtx, op.name, refreshLibrary = false).success
                        }
                        if (ok) {
                            removes++
                            currentFolders.removeAll { it.name.equals(op.name, ignoreCase = true) }
                        } else {
                            remaining.add(op)
                        }
                    }
                }
            }

            synchronized(this) {
                savePendingOps(appCtx, remaining)
            }
            JellyfinApiClient.getVirtualFolders(appCtx).takeIf { it.success && it.data != null }?.let { refreshed ->
                saveCachedLibraries(appCtx, refreshed.data!!)
            }

            val changed = (adds + removes) > 0
            val nowMs = SystemClock.elapsedRealtime()
            val nowWallMs = System.currentTimeMillis()
            val lastFullWallMs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_FULL_SCAN_WALL_MS, 0L)
            val skipRedundantStart = shouldSkipRedundantServerStartScan(
                reason, pending.isNotEmpty() || changed, lastFullWallMs, nowWallMs
            )
            if (skipRedundantStart) {
                Log.i(TAG, "Skipping redundant server_start full scan (last confirmed full scan ${(nowWallMs - lastFullWallMs) / 1000L}s ago, no pending changes)")
            }
            val shouldScan = !skipRedundantStart && (reason == "drive_returned" || changed ||
                (triggerScanWhenEmpty && (reason == "server_start" || reason == "drive_recheck" ||
                    lastAutoScanElapsedMs == 0L || nowMs - lastAutoScanElapsedMs >= AUTO_SCAN_COOLDOWN_MS)))
            var scanStarted = false
            if (shouldScan && !JellyfinLibrarySync.isScanInProgress()) {
                lastAutoScanElapsedMs = nowMs
                scanStarted = true
                publishLiveStatus(LiveScanStatus(active = true, percent = -1, message = "Scanning Jellyfin libraries...", isSyncingLibs = false))
                val quick = HostResourcePolicy.useQuickAppOpenScan(reason, pending.isNotEmpty() || changed,
                    lastConfirmedFullScanElapsedMs, nowMs)
                Log.i(TAG, "Auto-scanning Jellyfin libraries (mode=${if (quick) "quick" else "full"}, reason=$reason, syncedAdds=$adds, syncedRemoves=$removes)")
                if (!quick) lastConfirmedFullScanElapsedMs = -1L
                val report = if (quick) JellyfinLibrarySync.runQuickScan(appCtx, scanProgressBridge())
                    else JellyfinLibrarySync.runFullScan(appCtx, scanProgressBridge(), false)
                if (!quick && report.success && report.errors.isEmpty()) {
                    lastConfirmedFullScanElapsedMs = SystemClock.elapsedRealtime()
                    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putLong(KEY_LAST_FULL_SCAN_WALL_MS, System.currentTimeMillis()).apply()
                }
                // A failed quick scan must not establish a new reuse window.
                if (quick && (!report.success || report.errors.isNotEmpty())) lastConfirmedFullScanElapsedMs = -1L
                val entry = DiagnosticHistory.entry("automatic_scan")
                DiagnosticHistory.put(entry, "reason", if (reason in setOf("app_open", "server_start", "drive_returned", "drive_recheck", "manual")) reason else "other")
                DiagnosticHistory.put(entry, "mode", if (quick) "quick" else "full")
                DiagnosticHistory.put(entry, "success", report.success)
                DiagnosticHistory.put(entry, "durationMs", report.durationMs)
                DiagnosticHistory.put(entry, "newItems", report.newItems)
                DiagnosticHistory.put(entry, "updatedItems", report.updatedItems)
                DiagnosticHistory.put(entry, "removedPaths", report.removedPaths)
                DiagnosticHistory.eventAsync(appCtx, entry)
            }
            publishLiveStatus(LiveScanStatus())

            return SyncSummary(
                syncedAdds = adds,
                syncedRemoves = removes,
                remainingPending = remaining.size,
                scanStarted = scanStarted,
                serverOnline = true
            )
        } finally {
            if (!JellyfinLibrarySync.isScanInProgress()) {
                publishLiveStatus(LiveScanStatus())
            }
            syncInFlight.set(false)
        }
    }

    @JvmStatic
    fun normalizeCollectionType(raw: String?): String {
        val clean = raw?.trim()?.lowercase(Locale.ROOT) ?: "movies"
        return when (clean) {
            "movies", "movie" -> "movies"
            "tvshows", "tv", "shows", "series", "tv series" -> "tvshows"
            "music", "audio" -> "music"
            "homevideos", "home videos" -> "homevideos"
            "musicvideos", "music videos" -> "musicvideos"
            "books", "book" -> "books"
            "mixed" -> "mixed"
            else -> "movies"
        }
    }

    @JvmStatic
    fun collectionTypeLabel(raw: String?): String = when (normalizeCollectionType(raw)) {
        "movies" -> "MOVIES"
        "tvshows" -> "TV SHOWS"
        "music" -> "MUSIC"
        "homevideos" -> "HOME VIDEOS"
        "musicvideos" -> "MUSIC VIDEOS"
        "books" -> "BOOKS"
        "mixed" -> "MIXED"
        else -> "MOVIES"
    }

    private fun unescapeXml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")

    private fun triggerScanInBackground(appCtx: Context) {
        lastConfirmedFullScanElapsedMs = -1L
        autoExecutor.execute {
            try {
                if (!JellyfinLibrarySync.isScanInProgress()) {
                    lastAutoScanElapsedMs = SystemClock.elapsedRealtime()
                    publishLiveStatus(LiveScanStatus(active = true, percent = -1, message = "Scanning Jellyfin libraries...", isSyncingLibs = false))
                    val report = JellyfinLibrarySync.runFullScan(appCtx, scanProgressBridge(), false)
                    if (report.success && report.errors.isEmpty()) lastConfirmedFullScanElapsedMs = SystemClock.elapsedRealtime()
                }
            } catch (_: Throwable) {
            } finally {
                if (!JellyfinLibrarySync.isScanInProgress()) {
                    publishLiveStatus(LiveScanStatus())
                }
            }
        }
    }

    private fun queuePendingOp(appCtx: Context, op: PendingLibraryOp) {
        synchronized(this) {
            val list = ArrayList(getPendingOps(appCtx))
            when (op.op) {
                OP_REMOVE -> list.removeAll { it.name.equals(op.name, ignoreCase = true) }
                OP_REMOVE_PATH -> {
                    list.removeAll {
                        it.op == OP_ADD && it.name.equals(op.name, ignoreCase = true) && it.path.equals(op.path, ignoreCase = true)
                    }
                    list.removeAll {
                        it.op == OP_REMOVE_PATH && it.name.equals(op.name, ignoreCase = true) && it.path.equals(op.path, ignoreCase = true)
                    }
                }
                else -> {
                    list.removeAll {
                        it.op == OP_REMOVE_PATH && it.name.equals(op.name, ignoreCase = true) && it.path.equals(op.path, ignoreCase = true)
                    }
                    list.removeAll {
                        it.op == OP_ADD && it.name.equals(op.name, ignoreCase = true) && it.path.equals(op.path, ignoreCase = true)
                    }
                }
            }
            list.add(op)
            savePendingOps(appCtx, list)
        }
    }

    private fun savePendingOps(appCtx: Context, list: List<PendingLibraryOp>) {
        val arr = JSONArray()
        for (op in list) {
            arr.put(
                JSONObject()
                    .put("id", op.id)
                    .put("op", op.op)
                    .put("name", op.name)
                    .put("collectionType", op.collectionType)
                    .put("path", op.path)
                    .put("createdAtMs", op.createdAtMs)
            )
        }
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_PENDING_OPS, arr.toString()).apply()
    }

    private fun saveCachedLibraries(appCtx: Context, list: List<JellyfinApiClient.VirtualFolderInfo>) {
        val arr = JSONArray()
        for (lib in list) {
            val locs = JSONArray()
            lib.locations.forEach { locs.put(it) }
            arr.put(
                JSONObject()
                    .put("name", lib.name)
                    .put("collectionType", lib.collectionType)
                    .put("itemId", lib.itemId)
                    .put("locations", locs)
            )
        }
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_CACHED_LIBRARIES, arr.toString()).apply()
    }

    private fun parsePendingOps(raw: String): List<PendingLibraryOp> {
        val out = ArrayList<PendingLibraryOp>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val op = obj.optString("op", OP_ADD)
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                out.add(
                    PendingLibraryOp(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        op = op,
                        name = name,
                        collectionType = obj.optString("collectionType", "movies"),
                        path = obj.optString("path", ""),
                        createdAtMs = obj.optLong("createdAtMs", 0L)
                    )
                )
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun parseCachedLibraries(raw: String): List<JellyfinApiClient.VirtualFolderInfo> {
        val out = ArrayList<JellyfinApiClient.VirtualFolderInfo>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                val locsArr = obj.optJSONArray("locations")
                val locs = ArrayList<String>()
                if (locsArr != null) {
                    for (j in 0 until locsArr.length()) {
                        val l = locsArr.optString(j, "").trim()
                        if (l.isNotEmpty()) locs.add(l)
                    }
                }
                out.add(
                    JellyfinApiClient.VirtualFolderInfo(
                        name = name,
                        collectionType = obj.optString("collectionType", "mixed"),
                        itemId = obj.optString("itemId", ""),
                        locations = locs
                    )
                )
            }
        } catch (_: Throwable) {}
        return out
    }
}
