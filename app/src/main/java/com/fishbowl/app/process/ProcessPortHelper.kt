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
    private val JELLYFIN_PATTERNS = arrayOf("jellyfin.dll", "jellyfin")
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

    private fun terminatePid(pid: Int) {
        try { Process.sendSignal(pid, 15) } catch (_: Throwable) {}
        try { Process.killProcess(pid) } catch (_: Throwable) {}
        try { Process.sendSignal(pid, 9) } catch (_: Throwable) {}
        try { Runtime.getRuntime().exec(arrayOf("/system/bin/kill", "-9", pid.toString())) } catch (_: Throwable) {}
    }
}
