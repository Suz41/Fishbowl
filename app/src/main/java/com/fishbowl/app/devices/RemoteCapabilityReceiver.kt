package com.fishbowl.app.devices

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, opt-in LAN HTTP/1.1 receiver allowing remote Jellyfin clients
 * (such as Samsung Tizen 5.5 TVs running Fishbowl's Tizen reporter module) to
 * submit verified OS-side native capability reports securely to Fishbowl.
 *
 * Security invariants:
 * - Separate port from Jellyfin (default 8097).
 * - Accepts only loopback or RFC1918/CGNAT/link-local LAN peer addresses.
 * - Requires constant-time Bearer pairing token verification for POST submissions.
 * - Strict 32 KB body cap and allowlisted JSON field parsing.
 */
object RemoteCapabilityReceiver {

    const val DEFAULT_PORT = 8097
    const val ENDPOINT_REPORT = "/api/v1/device-capabilities"
    const val ENDPOINT_STATUS = "/api/v1/device-capabilities/status"
    private const val PREFS_NAME = "fishbowl_device_caps"
    private const val KEY_PAIR_TOKEN = "remote_cap_pair_token"
    private const val MAX_BODY_BYTES = 32 * 1024
    private const val MAX_FIELD_LEN = 128
    private const val MAX_LIST_ITEMS = 24
    private const val SOCKET_TIMEOUT_MS = 4000

    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var activePort: Int = DEFAULT_PORT
    @Volatile private var acceptThread: Thread? = null
    private val workerPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "fishbowl-cap-rx").apply { isDaemon = true }
    }

    @JvmStatic
    fun isRunning(): Boolean = running.get()

    @JvmStatic
    fun getActivePort(): Int = activePort

    @JvmStatic
    fun getOrCreatePairingToken(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_PAIR_TOKEN, null)?.trim().orEmpty()
        if (existing.length >= 32) return existing
        val generated = generateToken()
        prefs.edit().putString(KEY_PAIR_TOKEN, generated).apply()
        return generated
    }

    @JvmStatic
    fun rotatePairingToken(context: Context): String {
        val fresh = generateToken()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PAIR_TOKEN, fresh)
            .apply()
        return fresh
    }

    private fun generateToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b))
        }
        return sb.toString()
    }

    @JvmStatic
    @Synchronized
    @JvmOverloads
    fun start(
        context: Context,
        port: Int = DEFAULT_PORT,
        bindAddress: InetAddress? = null
    ): Boolean {
        if (running.get()) return true
        val appCtx = context.applicationContext
        val tokenProvider = { getOrCreatePairingToken(appCtx) }
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            val bindTarget = bindAddress ?: InetAddress.getByName("0.0.0.0")
            ss.bind(InetSocketAddress(bindTarget, port))
            serverSocket = ss
            activePort = ss.localPort
            running.set(true)
            acceptThread = Thread({
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Throwable) {
                        if (!running.get()) break else continue
                    }
                    workerPool.execute {
                        handleClient(client, tokenProvider) { report ->
                            DeviceCapabilityStore.saveRemoteNativeReport(appCtx, report)
                        }
                    }
                }
            }, "fishbowl-cap-accept").apply {
                isDaemon = true
                start()
            }
            true
        } catch (_: Throwable) {
            stop()
            false
        }
    }

    @JvmStatic
    @Synchronized
    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Throwable) {}
        serverSocket = null
        acceptThread = null
    }

    @JvmStatic
    fun handleClient(
        socket: Socket,
        tokenProvider: () -> String,
        onAccepted: (RemoteNativeDeviceReport) -> Boolean
    ) {
        try {
            socket.use { s ->
                s.soTimeout = SOCKET_TIMEOUT_MS
                val peerIp = s.inetAddress?.hostAddress.orEmpty()
                val out = s.getOutputStream()
                if (!isAllowedPeerIp(peerIp)) {
                    writeJsonResponse(out, 403, "Forbidden", """{"error":"LAN clients only"}""")
                    return
                }
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLineAscii(input, 2048) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeJsonResponse(out, 400, "Bad Request", """{"error":"Malformed request line"}""")
                    return
                }
                val method = parts[0].uppercase(Locale.ROOT)
                val path = parts[1].substringBefore('?')

                val headers = LinkedHashMap<String, String>()
                var headerCount = 0
                while (headerCount < 64) {
                    val line = readLineAscii(input, 4096) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] =
                            line.substring(colon + 1).trim()
                    }
                    headerCount++
                }

                if (method == "OPTIONS") {
                    writeJsonResponse(out, 204, "No Content", "")
                    return
                }

                if (method == "GET" && path == ENDPOINT_STATUS) {
                    writeJsonResponse(
                        out, 200, "OK",
                        """{"service":"fishbowl-capability-receiver","version":1,"requiresAuth":true}"""
                    )
                    return
                }

                if (method != "POST" || path != ENDPOINT_REPORT) {
                    writeJsonResponse(out, 404, "Not Found", """{"error":"Unknown endpoint"}""")
                    return
                }

                val authHeader = headers["authorization"].orEmpty()
                val suppliedToken = if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
                    authHeader.substring(7).trim()
                } else ""
                val expectedToken = tokenProvider().trim()
                if (expectedToken.isEmpty() || !constantTimeEquals(suppliedToken, expectedToken)) {
                    writeJsonResponse(out, 401, "Unauthorized", """{"error":"Invalid pairing token"}""")
                    return
                }

                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                if (contentLength <= 0) {
                    writeJsonResponse(out, 400, "Bad Request", """{"error":"Missing request body"}""")
                    return
                }
                if (contentLength > MAX_BODY_BYTES) {
                    writeJsonResponse(out, 413, "Payload Too Large", """{"error":"Payload exceeds 32 KB limit"}""")
                    return
                }

                val bodyBytes = ByteArray(contentLength)
                var offset = 0
                while (offset < contentLength) {
                    val read = input.read(bodyBytes, offset, contentLength - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset < contentLength) {
                    writeJsonResponse(out, 400, "Bad Request", """{"error":"Incomplete body"}""")
                    return
                }

                val jsonText = String(bodyBytes, StandardCharsets.UTF_8)
                val parsed = parseAndValidateReportJson(jsonText)
                if (parsed == null) {
                    writeJsonResponse(out, 400, "Bad Request", """{"error":"Invalid capability payload"}""")
                    return
                }

                val saved = onAccepted(parsed)
                if (saved) {
                    val safeId = JSONObject.quote(parsed.deviceId)
                    writeJsonResponse(out, 200, "OK", """{"ok":true,"deviceId":$safeId}""")
                } else {
                    writeJsonResponse(out, 409, "Conflict", """{"error":"Session already bound to a different device or save failed"}""")
                }
            }
        } catch (_: Throwable) {}
    }

    @JvmStatic
    @JvmOverloads
    fun parseAndValidateReportJson(
        rawJson: String,
        nowMs: Long = System.currentTimeMillis()
    ): RemoteNativeDeviceReport? {
        return try {
            val obj = JSONObject(rawJson)
            val deviceId = optBoundedString(obj, "deviceId") ?: return null
            val platform = optBoundedString(obj, "clientPlatform") ?: return null
            val schemaVer = obj.optInt("schemaVersion", 1)
            if (schemaVer != 1) return null

            val ratesArr = obj.optJSONArray("supportedRefreshRatesHz")
            val rates = ArrayList<Double>()
            if (ratesArr != null) {
                for (i in 0 until minOf(ratesArr.length(), MAX_LIST_ITEMS)) {
                    val v = ratesArr.optDouble(i, Double.NaN)
                    if (v > 1.0 && v <= 480.0) rates.add(v)
                }
            }

            RemoteNativeDeviceReport(
                schemaVersion = 1,
                deviceId = deviceId,
                sessionId = optBoundedString(obj, "sessionId"),
                reportedAtMs = nowMs,
                clientPlatform = platform,
                manufacturer = optBoundedString(obj, "manufacturer"),
                model = optBoundedString(obj, "model"),
                modelCode = optBoundedString(obj, "modelCode"),
                osName = optBoundedString(obj, "osName"),
                osVersion = optBoundedString(obj, "osVersion"),
                firmwareVersion = optBoundedString(obj, "firmwareVersion"),
                physicalDisplayResolution = optBoundedString(obj, "physicalDisplayResolution"),
                currentDisplayResolution = optBoundedString(obj, "currentDisplayResolution"),
                panelTypeLabel = optBoundedString(obj, "panelTypeLabel"),
                supportedRefreshRatesHz = rates,
                hdrSupported = optNullableBoolean(obj, "hdrSupported"),
                hdr10 = optNullableBoolean(obj, "hdr10"),
                hdr10Plus = optNullableBoolean(obj, "hdr10Plus"),
                dolbyVision = optNullableBoolean(obj, "dolbyVision"),
                hlg = optNullableBoolean(obj, "hlg"),
                displayColourModes = optStringList(obj.optJSONArray("displayColourModes")),
                colourDepth = optBoundedString(obj, "colourDepth"),
                wideColorGamut = optNullableBoolean(obj, "wideColorGamut"),
                hardwareVideoDecoders = optStringList(obj.optJSONArray("hardwareVideoDecoders")),
                hardwareAudioDecoders = optStringList(obj.optJSONArray("hardwareAudioDecoders")),
                audioOutputCapabilities = optBoundedString(obj, "audioOutputCapabilities", 240),
                notes = optBoundedString(obj, "notes", 300)
            )
        } catch (_: Throwable) {
            null
        }
    }

    internal fun serializeReportJson(r: RemoteNativeDeviceReport): String {
        val obj = JSONObject()
        obj.put("schemaVersion", r.schemaVersion)
        obj.put("deviceId", r.deviceId)
        r.sessionId?.let { obj.put("sessionId", it) }
        obj.put("reportedAtMs", r.reportedAtMs)
        obj.put("clientPlatform", r.clientPlatform)
        r.manufacturer?.let { obj.put("manufacturer", it) }
        r.model?.let { obj.put("model", it) }
        r.modelCode?.let { obj.put("modelCode", it) }
        r.osName?.let { obj.put("osName", it) }
        r.osVersion?.let { obj.put("osVersion", it) }
        r.firmwareVersion?.let { obj.put("firmwareVersion", it) }
        r.physicalDisplayResolution?.let { obj.put("physicalDisplayResolution", it) }
        r.currentDisplayResolution?.let { obj.put("currentDisplayResolution", it) }
        r.panelTypeLabel?.let { obj.put("panelTypeLabel", it) }
        if (r.supportedRefreshRatesHz.isNotEmpty()) {
            obj.put("supportedRefreshRatesHz", JSONArray(r.supportedRefreshRatesHz))
        }
        r.hdrSupported?.let { obj.put("hdrSupported", it) }
        r.hdr10?.let { obj.put("hdr10", it) }
        r.hdr10Plus?.let { obj.put("hdr10Plus", it) }
        r.dolbyVision?.let { obj.put("dolbyVision", it) }
        r.hlg?.let { obj.put("hlg", it) }
        if (r.displayColourModes.isNotEmpty()) {
            obj.put("displayColourModes", JSONArray(r.displayColourModes))
        }
        r.colourDepth?.let { obj.put("colourDepth", it) }
        r.wideColorGamut?.let { obj.put("wideColorGamut", it) }
        if (r.hardwareVideoDecoders.isNotEmpty()) {
            obj.put("hardwareVideoDecoders", JSONArray(r.hardwareVideoDecoders))
        }
        if (r.hardwareAudioDecoders.isNotEmpty()) {
            obj.put("hardwareAudioDecoders", JSONArray(r.hardwareAudioDecoders))
        }
        r.audioOutputCapabilities?.let { obj.put("audioOutputCapabilities", it) }
        r.notes?.let { obj.put("notes", it) }
        return obj.toString()
    }

    @JvmStatic
    fun isAllowedPeerIp(rawIp: String): Boolean {
        val ip = rawIp.trim()
        if (ip == "127.0.0.1" || ip == "::1" || ip == "0:0:0:0:0:0:0:1") return true
        return NativeDisplayProbeEngine.isAllowedLanTargetIp(ip)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun optBoundedString(obj: JSONObject, key: String, maxLen: Int = MAX_FIELD_LEN): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.optString(key, "").trim()
        return v.takeIf { it.isNotEmpty() }?.take(maxLen)
    }

    private fun optNullableBoolean(obj: JSONObject, key: String): Boolean? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key)
        return raw as? Boolean
    }

    private fun optStringList(arr: JSONArray?): List<String> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until minOf(arr.length(), MAX_LIST_ITEMS)) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s.take(MAX_FIELD_LEN))
        }
        return out
    }

    private fun readLineAscii(input: BufferedInputStream, maxBytes: Int): String? {
        val buf = ByteArrayOutputStream()
        var sawAny = false
        while (buf.size() < maxBytes) {
            val b = input.read()
            if (b == -1) return if (sawAny) buf.toString("US-ASCII").trimEnd('\r') else null
            sawAny = true
            if (b == '\n'.code) break
            buf.write(b)
        }
        return buf.toString("US-ASCII").trimEnd('\r')
    }

    private fun writeJsonResponse(out: OutputStream, code: Int, reason: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n")
            append("X-Content-Type-Options: nosniff\r\n\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)
        out.write(headers)
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }
}
