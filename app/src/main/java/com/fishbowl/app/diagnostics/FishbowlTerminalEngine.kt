package com.fishbowl.app.diagnostics

import android.content.Context
import android.os.Build
import com.fishbowl.app.BackupRestoreManager
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.NetworkUtils
import com.fishbowl.app.core.AppPaths
import com.fishbowl.app.core.RuntimeConfig
import com.fishbowl.app.devices.DeviceCapabilityAnalyzer
import com.fishbowl.app.devices.PlaybackSession
import com.fishbowl.app.jellyfin.JellyfinApiClient
import com.fishbowl.app.process.ProcessPortHelper
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Sandboxed diagnostic and repair terminal engine for Fishbowl's Logs tab.
 *
 * Provides fast, safe built-in commands for common user issues (network/URL changes,
 * stuck server/port, database healing, logs, sessions, file inspection) plus an
 * app-sandboxed `sh -c` fallback with timeout, output capping, and secret redaction.
 *
 * Never runs with root, never prints API tokens/passwords, and never logs command history.
 */
object FishbowlTerminalEngine {

    private const val SHELL_TIMEOUT_SECONDS = 15L
    private const val MAX_OUTPUT_BYTES = 24 * 1024
    private const val MAX_CAT_BYTES = 12 * 1024

    private val secretPatterns = listOf(
        Regex("""(?i)(x-emby-token|x-mediabrowser-token|api_?key|api_?token|access_?token|password|passwd|secret)(\s*[:=]\s*["']?)([^"'\s,;<>}]+)"""),
        Regex("""(?i)(Token\s*=\s*")([^"]+)(")"""),
        Regex("""(?i)(<(?:Password|AccessToken|Token|ApiKey)>)([^<]+)(</(?:Password|AccessToken|Token|ApiKey)>)""")
    )

    data class CommandResult(
        val output: String,
        val isError: Boolean = false,
        val clearTerminal: Boolean = false,
        val exitCode: Int = 0
    )

    @JvmStatic
    fun redactSecrets(input: String): String {
        if (input.isEmpty()) return input
        var out = input
        out = secretPatterns[0].replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}[REDACTED]" }
        out = secretPatterns[1].replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
        out = secretPatterns[2].replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
        return out
    }

    @JvmStatic
    fun execute(
        context: Context,
        rawCommand: String,
        controller: JellyfinController?,
        activeProcessRef: AtomicReference<Process?>? = null
    ): CommandResult {
        val cmd = rawCommand.trim()
        if (cmd.isEmpty()) return CommandResult("")

        val builtIn = tryBuiltIn(context, cmd, controller)
        if (builtIn != null) return builtIn

        return runShellCommand(context, cmd, activeProcessRef)
    }

    @JvmStatic
    fun tryBuiltIn(
        context: Context,
        rawCommand: String,
        controller: JellyfinController?
    ): CommandResult? {
        val trimmed = rawCommand.trim()
        val parts = trimmed.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val head = parts[0].lowercase(Locale.ROOT)
        val arg1 = parts.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()

        return when (head) {
            "clear", "cls" -> CommandResult("", clearTerminal = true)
            "help", "?" -> CommandResult(buildHelpText())
            "url", "ip", "network", "net" -> CommandResult(buildNetworkSummary())
            "status" -> CommandResult(buildStatusSummary(context, controller))
            "health" -> buildHealthProbe()
            "exits", "restarts", "kills" -> CommandResult(buildExitsSummary(context, parts.getOrNull(1)?.toIntOrNull()))
            "diagnostics" -> try {
                CommandResult(DiagnosticHistory.summary(context))
            } catch (_: Exception) {
                CommandResult("Could not read diagnostic history.", isError = true)
            }
            "port" -> when (arg1) {
                "reclaim", "kill", "free" -> {
                    val freed = ProcessPortHelper.reclaimJellyfinPort()
                    CommandResult(
                        if (freed) "Port 8096 is free." else "Could not free port 8096. Check running processes with 'ps'.",
                        isError = !freed
                    )
                }
                else -> {
                    val occupied = ProcessPortHelper.isPortOccupied(8096)
                    val pid = if (occupied) ProcessPortHelper.findPidListeningOnPort(8096) else 0
                    CommandResult(
                        if (occupied) {
                            "Port 8096: LISTENING" + (if (pid > 0) " (PID $pid)" else "")
                        } else {
                            "Port 8096: FREE"
                        }
                    )
                }
            }
            "server" -> handleServerCommand(context, controller, arg1)
            "heal-db", "healdb" -> {
                if (controller?.isRunning == true || ProcessPortHelper.isPortOccupied(8096)) {
                    CommandResult(
                        "Stop Jellyfin first ('server stop') before running database healing.",
                        isError = true
                    )
                } else {
                    val healed = BackupRestoreManager.verifyAndHealJellyfinDatabase(context)
                    CommandResult(
                        if (healed) "Database check completed: repaired/healed issues."
                        else "Database check completed: no repair needed."
                    )
                }
            }
            "sessions", "devices", "clients" -> buildSessionsSummary(context)
            "user", "account" -> buildUserSummary(context)
            "storage", "disk" -> CommandResult(buildStorageSummary(controller))
            "logs", "log" -> buildLogsSummary(controller, arg1, parts.getOrNull(2)?.toIntOrNull())
            "ps" -> CommandResult(buildProcessList())
            "env", "info" -> CommandResult(buildEnvSummary())
            "ls" -> handleSafeLs(parts.drop(1).joinToString(" "))
            "cat" -> {
                if (parts.size < 2) {
                    CommandResult("Usage: cat <relative-path-under-filesDir>", isError = true)
                } else {
                    handleSafeCat(trimmed.substringAfter(' ').trim())
                }
            }
            else -> null
        }
    }

    private fun buildHelpText(): String = buildString {
        appendLine("Built-in commands:")
        appendLine("  url | ip | network   Show all active server URLs & LAN interfaces")
        appendLine("  status               Server state, restart guard & latest OS exit")
        appendLine("  exits [N]            Show CrashLoopGuard, Android exit reasons & kill history")
        appendLine("  health               Probe local Jellyfin HTTP endpoints")
        appendLine("  diagnostics          Show persisted startup, restart and performance history")
        appendLine("  sessions             List connected clients & playback modes")
        appendLine("  server start|stop|restart|reset-crashloop")
        appendLine("  port [reclaim]       Check or free port 8096")
        appendLine("  heal-db              Verify & repair Jellyfin SQLite database")
        appendLine("  user                 Show cached account name (no secrets)")
        appendLine("  storage              Show disk space, DB & transcode cache sizes")
        appendLine("  logs [err|disk [N]]  Show recent live, error, or disk logs")
        appendLine("  ps                   List jellyfin / dotnet / ffmpeg processes")
        appendLine("  ls [path]            List files inside Fishbowl filesDir")
        appendLine("  cat <path>           Read file inside filesDir (secrets redacted)")
        appendLine("  env                  Show runtime paths, port, Android & ABI")
        appendLine("  clear                Clear terminal output")
        appendLine()
        append("Any other command runs inside Fishbowl's app sandbox (sh -c, no root, 15s timeout).")
    }

    private fun buildNetworkSummary(): String = buildString {
        val port = RuntimeConfig().defaultJellyfinPort
        val active = NetworkUtils.getActiveLanEndpoint()
        val all = NetworkUtils.getAllAvailableLanEndpoints()
        val tailscale = NetworkUtils.getRawTailscaleIp()
        val defaultIp = NetworkUtils.getDefaultIp()

        appendLine("Active endpoints (port $port):")
        appendLine("  Localhost: http://127.0.0.1:$port")
        if (active != null) {
            appendLine("  Primary:   ${active.getUrl(port, "/")}  [${active.label} / ${active.interfaceName}]")
        } else {
            appendLine("  Primary:   None (no active Wi-Fi/LAN/Hotspot detected)")
        }
        if (all.isNotEmpty()) {
            appendLine("Detected LAN interfaces:")
            for (ep in all) {
                appendLine("  ${ep.label} (${ep.interfaceName}): ${ep.getUrl(port, "/")}")
            }
        }
        if (!tailscale.isNullOrBlank()) {
            appendLine("  Tailscale: http://$tailscale:$port")
        }
        append("  Default:   http://$defaultIp:$port")
    }

    private fun buildStatusSummary(context: Context, controller: JellyfinController?): String = buildString {
        if (controller == null) {
            append("Controller unavailable.")
            return@buildString
        }
        val state = controller.state
        val portBusy = controller.isPortListening(8096)
        val inProc = controller.restartCount
        val maxRestarts = JellyfinController.getMaxAutoRestarts()
        val snap = controller.getCrashLoopSnapshot(context)
        val effective = maxOf(inProc, snap.activeInWindow)
        val guardState = when {
            snap.activeInWindow > 0 -> "ACTIVE (${snap.activeInWindow}/${snap.maxRestarts} in 10m, expires in ${snap.windowExpiresInMs / 1000L}s)"
            state == JellyfinController.State.CRASH_LOOP -> "EXPIRED (stale CRASH_LOOP; run 'server reset-crashloop')"
            else -> "CLEAR"
        }
        appendLine("State:       $state")
        appendLine("Stage:       ${controller.startupStage}")
        appendLine("Port 8096:   ${if (portBusy) "LISTENING" else "FREE"}")
        appendLine("Restarts:    $effective / $maxRestarts (in-proc: $inProc, 10m window: ${snap.activeInWindow})")
        appendLine("Guard:       $guardState")
        if (snap.entries.isNotEmpty()) {
            val last = snap.entries.last()
            val df = java.text.SimpleDateFormat("MMM d HH:mm:ss", Locale.US)
            appendLine("Last cause:  ${last.category} (${last.detail}) @ ${df.format(java.util.Date(last.timestampMs))}")
        }
        val lastExit = DiagnosticHistory.getRecentAndroidExitLines(context, 1).firstOrNull()
        if (!lastExit.isNullOrBlank()) {
            appendLine("Last OS exit: $lastExit")
        }
        controller.lastExitCode?.let { appendLine("Last exit:   $it") }
        controller.lastError?.takeIf { it.isNotBlank() }?.let { appendLine("Last error:  $it") }
        val startMs = controller.serverStartTimeMs
        if (startMs > 0L && state == JellyfinController.State.RUNNING) {
            val sec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(0L)
            append("Uptime:      ${sec}s")
        } else {
            append("Uptime:      0s")
        }
    }

    private fun buildExitsSummary(context: Context, limitArg: Int?): String = buildString {
        val limit = (limitArg ?: 10).coerceIn(1, 32)
        val df = java.text.SimpleDateFormat("MMM d HH:mm:ss", Locale.US)
        val snap = com.fishbowl.app.core.CrashLoopGuard.getSnapshot(context, System.currentTimeMillis())
        val stackActive = context.getSharedPreferences("fishbowl_service", Context.MODE_PRIVATE)
            .getBoolean("stack_active", false)
        appendLine("CRASH-LOOP GUARD")
        appendLine("  stack_active: $stackActive")
        appendLine("  window:       ${snap.activeInWindow}/${snap.maxRestarts} active in 10 min" +
                if (snap.windowExpiresInMs > 0L) " (expires in ${snap.windowExpiresInMs / 1000L}s)" else "")
        if (snap.entries.isEmpty()) {
            appendLine("  (no recorded guard restarts)")
        } else {
            for (e in snap.entries.asReversed().take(limit)) {
                appendLine("  ${df.format(java.util.Date(e.timestampMs))} | ${e.category} | ${e.detail}")
            }
        }
        appendLine()
        val exits = DiagnosticHistory.getRecentAndroidExitLines(context, limit)
        appendLine("ANDROID PROCESS EXITS (latest ${exits.size})")
        if (exits.isEmpty()) {
            appendLine("  (unavailable; requires Android 11+ / API 30+)")
        } else {
            exits.forEach { appendLine("  $it") }
        }
        appendLine()
        val kills = JellyfinController.getKillHistory(context)
        appendLine("JELLYFIN KILL HISTORY (latest ${kills.size})")
        if (kills.isEmpty()) {
            appendLine("  (none recorded)")
        } else {
            for (k in kills.take(limit)) {
                appendLine("  ${k.toFormattedString()}")
            }
        }
    }.trimEnd()

    private fun buildHealthProbe(): CommandResult {
        val sb = StringBuilder()
        var anyOk = false
        for (path in listOf("/health", "/system/info/public")) {
            val start = System.currentTimeMillis()
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("http://127.0.0.1:8096$path").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 1500
                    readTimeout = 2000
                    requestMethod = "GET"
                }
                val code = conn.responseCode
                val ms = System.currentTimeMillis() - start
                val body = runCatching {
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("").take(180).replace('\n', ' ')
                if (code in 200..299) anyOk = true
                sb.appendLine("$path -> HTTP $code (${ms}ms) ${redactSecrets(body)}")
            } catch (t: Throwable) {
                val ms = System.currentTimeMillis() - start
                sb.appendLine("$path -> ERROR (${ms}ms): ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                conn?.disconnect()
            }
        }
        return CommandResult(sb.toString().trimEnd(), isError = !anyOk)
    }

    private fun handleServerCommand(
        context: Context,
        controller: JellyfinController?,
        action: String
    ): CommandResult {
        if (controller == null) return CommandResult("Controller unavailable.", isError = true)
        return when (action) {
            "start" -> {
                controller.start(context)
                CommandResult("Start requested.")
            }
            "stop" -> {
                controller.stop()
                CommandResult("Stop requested.")
            }
            "restart" -> {
                controller.restart(context)
                CommandResult("Restart requested.")
            }
            "reset-crashloop", "reset" -> {
                controller.resetCrashLoop(context)
                CommandResult("Crash-loop reset and start requested.")
            }
            else -> CommandResult("Usage: server start|stop|restart|reset-crashloop", isError = true)
        }
    }

    private fun buildSessionsSummary(context: Context): CommandResult {
        val res = JellyfinApiClient.getSessions(context)
        if (!res.success || res.data == null) {
            return CommandResult(
                "Could not query /Sessions (HTTP ${res.statusCode}): ${res.errorMessage.ifBlank { "Server offline?" }}",
                isError = true
            )
        }
        val list = DeviceCapabilityAnalyzer.deduplicateSessions(res.data)
        if (list.isEmpty()) return CommandResult("No connected clients.")
        val sb = StringBuilder()
        sb.appendLine("Connected sessions (${list.size}):")
        for (s in list) {
            val pb = PlaybackSession.fromSession(s)
            val tail = if (pb.hasActivePlayback) {
                "${pb.overallMode.label} · ${pb.mediaTitle} (${pb.positionLabel}/${pb.durationLabel})"
            } else {
                pb.connectionState
            }
            sb.appendLine("  ${pb.deviceName} [${pb.clientName}] · ${pb.ipAddress} · $tail")
        }
        return CommandResult(sb.toString().trimEnd())
    }

    private fun buildUserSummary(context: Context): CommandResult {
        val name = JellyfinApiClient.getCachedUsername(context)?.takeIf { it.isNotBlank() } ?: "Not cached"
        val userIdPresent = !JellyfinApiClient.getCachedUserId(context).isNullOrBlank()
        val tokenPresent = !JellyfinApiClient.getCachedToken(context).isNullOrBlank()
        return CommandResult(
            buildString {
                appendLine("Cached account: $name")
                appendLine("User ID stored: ${if (userIdPresent) "yes" else "no"}")
                append("API token:      ${if (tokenPresent) "present (redacted)" else "missing"}")
            }
        )
    }

    private fun buildStorageSummary(controller: JellyfinController?): String = buildString {
        val freeMb = JellyfinController.getAvailableInternalStorageMb()
        val db = AppPaths.jellyfinDbFile
        val transcodeStatus = controller?.transcodeStatus
        appendLine("Free internal:  $freeMb MB")
        appendLine("filesDir:       ${AppPaths.filesDir.absolutePath}")
        appendLine("configDir:      ${AppPaths.jellyfinConfigDir.absolutePath}")
        appendLine("dataDir:        ${AppPaths.jellyfinDataDir.absolutePath}")
        appendLine("jellyfin.db:    ${if (db.exists()) "${db.length() / 1024} KB" else "missing"}")
        if (transcodeStatus != null) {
            append("transcodeCache: ${transcodeStatus.cacheBytes / 1024} KB (${transcodeStatus.activeSessionCount} active sessions)")
        } else {
            append("transcodeCache: unavailable")
        }
    }

    private fun buildLogsSummary(controller: JellyfinController?, sub: String, countArg: Int?): CommandResult {
        if (controller == null) return CommandResult("Controller unavailable.", isError = true)
        val count = (countArg ?: 40).coerceIn(5, 200)
        val raw = when (sub) {
            "err", "error", "errors" -> controller.preservedErrorLogs
            "disk", "file" -> controller.diskLogs
            else -> controller.getRecentLogs(count)
        }.orEmpty()
        if (raw.isBlank()) return CommandResult("No log entries available.")
        val lines = raw.lines().filter { it.isNotBlank() }
        val slice = lines.takeLast(count).joinToString("\n")
        return CommandResult(redactSecrets(slice))
    }

    private fun buildProcessList(): String {
        val out = ArrayList<String>()
        val proc = File("/proc")
        val files = proc.listFiles() ?: return "Cannot read /proc."
        for (dir in files) {
            if (!dir.isDirectory || !dir.name.all { it.isDigit() }) continue
            val cmdFile = File(dir, "cmdline")
            if (!cmdFile.canRead()) continue
            val raw = runCatching { cmdFile.readBytes() }.getOrNull() ?: continue
            if (raw.isEmpty()) continue
            val cmd = String(raw, StandardCharsets.UTF_8).replace('\u0000', ' ').trim()
            val lower = cmd.lowercase(Locale.ROOT)
            if (lower.contains("jellyfin") || lower.contains("dotnet") || lower.contains("ffmpeg") || lower.contains("ffprobe")) {
                out.add("PID ${dir.name}: ${cmd.take(180)}")
            }
        }
        return if (out.isEmpty()) "No running jellyfin / dotnet / ffmpeg processes found." else out.joinToString("\n")
    }

    private fun buildEnvSummary(): String = buildString {
        val cfg = RuntimeConfig()
        appendLine("Fishbowl:   v${cfg.appVersionName} (${cfg.appVersionCode})")
        appendLine("Port:       ${cfg.defaultJellyfinPort}")
        appendLine("Android:    ${Build.VERSION.RELEASE ?: "unknown"} (API ${Build.VERSION.SDK_INT})")
        appendLine("ABIs:       ${Build.SUPPORTED_ABIS?.joinToString(", ") ?: "unknown"}")
        appendLine("HOME:       ${AppPaths.homeDir.absolutePath}")
        append("PREFIX:     ${AppPaths.prefixDir.absolutePath}")
    }

    private fun resolveInsideFilesDir(rawPath: String): File? {
        val root = AppPaths.filesDir.canonicalFile
        val target = if (rawPath.isBlank() || rawPath == ".") {
            root
        } else {
            val candidate = File(rawPath)
            if (candidate.isAbsolute) candidate.canonicalFile else File(root, rawPath).canonicalFile
        }
        return if (target == root || target.path.startsWith(root.path + File.separator)) target else null
    }

    private fun handleSafeLs(rawPath: String): CommandResult {
        val target = resolveInsideFilesDir(rawPath)
            ?: return CommandResult("Path outside Fishbowl filesDir. Use shell directly if needed.", isError = true)
        if (!target.exists()) return CommandResult("Not found: ${target.name}", isError = true)
        if (!target.isDirectory) {
            return CommandResult("${target.name}  (${target.length()} bytes)")
        }
        val items = target.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
            .orEmpty()
        if (items.isEmpty()) return CommandResult("(empty directory)")
        val lines = items.take(120).map { f ->
            if (f.isDirectory) "[DIR]  ${f.name}/" else "[FILE] ${f.name} (${f.length()} B)"
        }
        val suffix = if (items.size > 120) "\n... (${items.size - 120} more)" else ""
        return CommandResult(lines.joinToString("\n") + suffix)
    }

    private fun handleSafeCat(rawPath: String): CommandResult {
        val target = resolveInsideFilesDir(rawPath)
            ?: return CommandResult("Path outside Fishbowl filesDir.", isError = true)
        if (!target.exists() || !target.isFile) return CommandResult("File not found: $rawPath", isError = true)
        val text = runCatching {
            val len = target.length().coerceAtMost(MAX_CAT_BYTES.toLong()).toInt()
            val buf = ByteArray(len)
            target.inputStream().use { input ->
                var off = 0
                while (off < len) {
                    val r = input.read(buf, off, len - off)
                    if (r <= 0) break
                    off += r
                }
                String(buf, 0, off, StandardCharsets.UTF_8)
            }
        }.getOrElse { t ->
            return CommandResult("Read failed: ${t.message}", isError = true)
        }
        val truncated = if (target.length() > MAX_CAT_BYTES) "\n... [truncated at $MAX_CAT_BYTES bytes]" else ""
        return CommandResult(redactSecrets(text) + truncated)
    }

    private fun runShellCommand(
        context: Context,
        cmd: String,
        activeProcessRef: AtomicReference<Process?>?
    ): CommandResult {
        val shBin = if (File("/system/bin/sh").exists()) "/system/bin/sh" else "sh"
        var proc: Process? = null
        return try {
            val pb = ProcessBuilder(shBin, "-c", cmd).apply {
                redirectErrorStream(true)
                val cwd = AppPaths.filesDir
                if (cwd.exists() && cwd.isDirectory) directory(cwd)
                val env = environment()
                val prefix = AppPaths.prefixDir.absolutePath
                env["HOME"] = AppPaths.homeDir.absolutePath
                env["PREFIX"] = prefix
                env["TMPDIR"] = context.cacheDir.absolutePath
                env["PATH"] = "$prefix/bin:$prefix/opt/jellyfin/bin:/system/bin:/system/xbin"
                com.fishbowl.app.core.NativeRuntimeEnvironment.apply(env, AppPaths.prefixDir, true)
            }
            proc = pb.start()
            activeProcessRef?.set(proc)

            val outputStream = ByteArrayOutputStream()
            var truncated = false
            val readerThread = Thread({
                runCatching {
                    proc.inputStream.use { ins ->
                        val buf = ByteArray(1024)
                        while (true) {
                            val r = ins.read(buf)
                            if (r <= 0) break
                            val remaining = MAX_OUTPUT_BYTES - outputStream.size()
                            if (remaining > 0) {
                                outputStream.write(buf, 0, minOf(r, remaining))
                            } else {
                                truncated = true
                            }
                        }
                    }
                }
            }, "fishbowl-term-read").apply {
                isDaemon = true
                start()
            }

            val finished = com.fishbowl.app.core.AndroidCompat.waitFor(proc, SHELL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                com.fishbowl.app.core.AndroidCompat.destroyForcibly(proc)
                readerThread.join(500L)
                val partial = redactSecrets(outputStream.toString("UTF-8").trimEnd())
                val prefix = if (partial.isNotEmpty()) "$partial\n" else ""
                return CommandResult("${prefix}Command timed out after ${SHELL_TIMEOUT_SECONDS}s.", isError = true, exitCode = 124)
            }
            readerThread.join(1000L)
            val exit = proc.exitValue()
            val body = redactSecrets(outputStream.toString("UTF-8").trimEnd())
            val note = if (truncated) "\n... [output capped at ${MAX_OUTPUT_BYTES / 1024} KB]" else ""
            val text = when {
                body.isNotEmpty() -> body + note
                exit == 0 -> "(exit 0)"
                else -> "(exit $exit)"
            }
            CommandResult(text, isError = exit != 0, exitCode = exit)
        } catch (t: Throwable) {
            CommandResult("Shell error: ${t.message ?: t.javaClass.simpleName}", isError = true, exitCode = -1)
        } finally {
            activeProcessRef?.compareAndSet(proc, null)
            runCatching { proc?.destroy() }
        }
    }
}
