package com.fishbowl.app.process

import android.os.Process
import android.system.Os
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Focused process and TCP port helper for managing the Jellyfin runtime process.
 */
object ProcessPortHelper {

    private const val TAG = "ProcessPortHelper"
    const val JELLYFIN_PORT = 8096
    private val JELLYFIN_PATTERNS = arrayOf("jellyfin.dll")
    private val NUMERIC_PID_REGEX = Regex("\\d+")

    @JvmStatic
    @JvmOverloads
    fun isPortOccupied(port: Int = JELLYFIN_PORT, timeoutMs: Int = 400): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun findPidListeningOnPort(targetPort: Int): Int {
        val hexPort = String.format(Locale.ROOT, "%04X", targetPort)
        val inodes = HashSet<String>()

        for (tcpPath in arrayOf("/proc/net/tcp", "/proc/net/tcp6")) {
            val tcpFile = File(tcpPath)
            if (!tcpFile.exists() || !tcpFile.canRead()) continue
            try {
                BufferedReader(InputStreamReader(FileInputStream(tcpFile), StandardCharsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        val tokens = line.trim().split(Regex("\\s+"))
                        if (tokens.size >= 10) {
                            val localAddr = tokens[1]
                            val state = tokens[3]
                            if ("0A".equals(state, ignoreCase = true) &&
                                localAddr.uppercase(Locale.ROOT).endsWith(":$hexPort")
                            ) {
                                val inode = tokens[9]
                                if (inode != "0") {
                                    inodes.add(inode)
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        if (inodes.isEmpty()) return 0

        val myPid = Process.myPid()
        val procFiles = File("/proc").listFiles() ?: return 0
        for (procEntry in procFiles) {
            if (!procEntry.isDirectory) continue
            val name = procEntry.name
            if (!NUMERIC_PID_REGEX.matches(name)) continue
            val pid = name.toIntOrNull() ?: continue
            if (pid == myPid) continue

            val fds = File(procEntry, "fd").listFiles() ?: continue
            for (fd in fds) {
                try {
                    val target = Os.readlink(fd.absolutePath)
                    if (target != null && inodes.any { inode -> target.contains("socket:[$inode]") }) {
                        return pid
                    }
                } catch (_: Throwable) {
                }
            }
        }
        return 0
    }

    @JvmStatic
    fun killProcessByPattern(pattern: String?) {
        if (pattern.isNullOrEmpty()) return
        val lowerPattern = pattern.lowercase(Locale.ROOT)
        try {
            val myPid = Process.myPid()
            val files = File("/proc").listFiles() ?: return
            val buf = ByteArray(2048)
            for (file in files) {
                if (!file.isDirectory) continue
                val name = file.name
                if (!NUMERIC_PID_REGEX.matches(name)) continue
                val pid = name.toIntOrNull() ?: continue
                if (pid == myPid) continue

                val cmdlineFile = File(file, "cmdline")
                if (!cmdlineFile.exists() || !cmdlineFile.canRead()) continue

                val read = try {
                    FileInputStream(cmdlineFile).use { fis -> fis.read(buf) }
                } catch (_: Throwable) {
                    0
                }
                if (read <= 0) continue

                val cmdline = String(buf, 0, read, StandardCharsets.UTF_8).replace('\u0000', ' ')
                if (cmdline.lowercase(Locale.ROOT).contains(lowerPattern)) {
                    Log.i(TAG, "Terminating matching PID $pid ($pattern): $cmdline")
                    terminatePid(pid)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error in killProcessByPattern for $pattern: ${t.message}")
        }
    }

    @JvmStatic
    fun reclaimJellyfinPort(): Boolean {
        return reclaimPort(JELLYFIN_PORT, JELLYFIN_PATTERNS)
    }

    @JvmStatic
    @JvmOverloads
    fun reclaimPort(port: Int, processPatterns: Array<String> = JELLYFIN_PATTERNS): Boolean {
        if (!isPortOccupied(port)) return true

        Log.w(TAG, "Port $port is occupied. Attempting reclaim...")
        for (pattern in processPatterns) {
            killProcessByPattern(pattern)
        }

        val listeningPid = findPidListeningOnPort(port)
        if (listeningPid > 0 && listeningPid != Process.myPid()) {
            Log.i(TAG, "Identified PID $listeningPid listening on port $port. Terminating...")
            terminatePid(listeningPid)
        }

        for (i in 0 until 10) {
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            if (!isPortOccupied(port)) {
                Log.i(TAG, "Port $port released after ${(i + 1) * 250}ms.")
                return true
            }
        }
        return !isPortOccupied(port)
    }

    @JvmStatic
    fun isJellyfinServerCmdline(cmdline: String?): Boolean {
        if (cmdline.isNullOrBlank()) return false
        return cmdline.lowercase(Locale.ROOT).contains("jellyfin.dll")
    }

    /**
     * Pure classifier ensuring orphan FFmpeg cleanup only targets Jellyfin transcoding jobs
     * writing under `.cache/jellyfin/transcodes`, never MKV repair or benchmark probes, and
     * never a child still parented to a live `jellyfin.dll` process.
     */
    @JvmStatic
    @JvmOverloads
    fun isOrphanJellyfinFfmpeg(
        cmdline: String?,
        ppid: Int,
        activeJellyfinPids: Set<Int>,
        customTranscodeDir: String? = null
    ): Boolean {
        if (cmdline.isNullOrBlank()) return false
        val lower = cmdline.lowercase(Locale.ROOT).replace('\\', '/')
        if (!lower.contains("ffmpeg")) return false
        val custom = customTranscodeDir?.trim()?.lowercase(Locale.ROOT)?.replace('\\', '/').orEmpty()
        val matchesDefault = lower.contains(".cache/jellyfin/transcodes")
        val matchesCustom = custom.isNotEmpty() && lower.contains(custom)
        if (!matchesDefault && !matchesCustom) return false
        if (ppid > 0 && activeJellyfinPids.contains(ppid)) return false
        return true
    }

    @JvmStatic
    fun findJellyfinServerPids(): Set<Int> {
        val result = HashSet<Int>()
        try {
            val myPid = Process.myPid()
            val files = File("/proc").listFiles() ?: return result
            val buf = ByteArray(2048)
            for (file in files) {
                if (!file.isDirectory) continue
                val name = file.name
                if (!NUMERIC_PID_REGEX.matches(name)) continue
                val pid = name.toIntOrNull() ?: continue
                if (pid == myPid) continue
                val cmdline = readProcCmdline(file, buf)
                if (isJellyfinServerCmdline(cmdline)) {
                    result.add(pid)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error scanning jellyfin.dll PIDs: ${t.message}")
        }
        return result
    }

    /**
     * Terminates any stray `jellyfin.dll` server processes (excluding `excludePid`) so crash
     * recovery can never leave duplicate server instances running even if port 8096 was not yet bound.
     */
    @JvmStatic
    @JvmOverloads
    fun terminateDuplicateJellyfinProcesses(excludePid: Int = -1): Int {
        var terminated = 0
        val pids = findJellyfinServerPids()
        for (pid in pids) {
            if (excludePid > 0 && pid == excludePid) continue
            Log.w(TAG, "Terminating duplicate/stale jellyfin.dll PID $pid")
            terminatePidGracefully(pid)
            terminated++
        }
        return terminated
    }

    /**
     * Safely cleans up orphaned Jellyfin FFmpeg transcode processes left behind if Jellyfin
     * received SIGKILL / crashed unexpectedly. Preserves MKV repair FFmpeg and live children.
     */
    @JvmStatic
    @JvmOverloads
    fun cleanupOrphanJellyfinFfmpeg(activeJellyfinPids: Set<Int> = findJellyfinServerPids()): Int {
        var cleaned = 0
        try {
            val myPid = Process.myPid()
            val files = File("/proc").listFiles() ?: return 0
            val buf = ByteArray(16384)
            for (file in files) {
                if (!file.isDirectory) continue
                val name = file.name
                if (!NUMERIC_PID_REGEX.matches(name)) continue
                val pid = name.toIntOrNull() ?: continue
                if (pid == myPid) continue
                val cmdline = readProcCmdline(file, buf)
                if (cmdline.isEmpty()) continue
                val ppid = readProcPpid(file)
                if (isOrphanJellyfinFfmpeg(cmdline, ppid, activeJellyfinPids)) {
                    Log.w(TAG, "Cleaning up orphan Jellyfin FFmpeg PID $pid (ppid=$ppid)")
                    terminatePidGracefully(pid)
                    cleaned++
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error cleaning orphan Jellyfin FFmpeg: ${t.message}")
        }
        return cleaned
    }

    private fun readProcCmdline(procDir: File, buf: ByteArray): String {
        val cmdlineFile = File(procDir, "cmdline")
        if (!cmdlineFile.exists() || !cmdlineFile.canRead()) return ""
        return try {
            val read = FileInputStream(cmdlineFile).use { fis -> fis.read(buf) }
            if (read <= 0) "" else String(buf, 0, read, StandardCharsets.UTF_8).replace('\u0000', ' ')
        } catch (_: Throwable) {
            ""
        }
    }

    internal fun parsePpidFromStatus(statusText: String?): Int {
        if (statusText.isNullOrBlank()) return -1
        for (line in statusText.lineSequence()) {
            if (line.startsWith("PPid:")) {
                return line.substringAfter("PPid:").trim().toIntOrNull() ?: -1
            }
        }
        return -1
    }

    private fun readProcPpid(procDir: File): Int {
        val statusFile = File(procDir, "status")
        if (!statusFile.exists() || !statusFile.canRead()) return -1
        return try {
            val text = statusFile.readText(StandardCharsets.UTF_8)
            parsePpidFromStatus(text)
        } catch (_: Throwable) {
            -1
        }
    }

    private fun terminatePidGracefully(pid: Int) {
        try { Process.sendSignal(pid, 15) } catch (_: Throwable) {}
        val deadline = android.os.SystemClock.elapsedRealtime() + 300L
        while (File("/proc/$pid").exists() && android.os.SystemClock.elapsedRealtime() < deadline) {
            try { Thread.sleep(50L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        if (File("/proc/$pid").exists()) {
            terminatePid(pid)
        }
    }

    private fun terminatePid(pid: Int) {
        try { Process.sendSignal(pid, 15) } catch (_: Throwable) {}
        try { Process.killProcess(pid) } catch (_: Throwable) {}
        try { Process.sendSignal(pid, 9) } catch (_: Throwable) {}
        try {
            val p = Runtime.getRuntime().exec(arrayOf("/system/bin/kill", "-9", pid.toString()))
            p.waitFor()
        } catch (_: Throwable) {}
    }
}
