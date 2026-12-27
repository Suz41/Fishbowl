package com.fishbowl.app.core

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.SSLException

/**
 * Probes a candidate Jellyfin endpoint via /System/Info/Public using standard platform TLS
 * validation (never disables certificate checks) and verifies server identity against the
 * local Jellyfin server ID.
 */
object ServerReachabilityVerifier {
    enum class Status(val label: String) {
        VERIFIED_MATCH("Verified (this server)"),
        DIFFERENT_SERVER("Reachable (different Jellyfin server)"),
        REACHABLE_NON_JELLYFIN("Reachable (not Jellyfin)"),
        TLS_ERROR("TLS certificate error"),
        UNREACHABLE("Unreachable"),
        INVALID_URL("Invalid URL")
    }

    data class VerificationResult(
        val status: Status,
        val url: String,
        val httpCode: Int = -1,
        val serverName: String = "",
        val serverVersion: String = "",
        val serverId: String = "",
        val latencyMs: Long = -1L,
        val detail: String = ""
    )

    @JvmStatic
    fun fetchLocalServerId(timeoutMs: Int = 2500): String {
        val probe = verify("http://127.0.0.1:8096", expectedServerId = "", timeoutMs = timeoutMs)
        return probe.serverId
    }

    @JvmStatic
    fun verify(rawUrl: String, expectedServerId: String, timeoutMs: Int = 5000): VerificationResult {
        val check = ConnectionAddressManager.validateAndNormalizeCustomUrl(rawUrl)
        if (!check.valid) {
            return VerificationResult(Status.INVALID_URL, rawUrl.trim(), detail = check.error)
        }
        val target = check.normalizedUrl.trimEnd('/') + "/System/Info/Public"
        val startNs = System.nanoTime()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(target).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val latencyMs = (System.nanoTime() - startNs) / 1_000_000L
            if (code != 200) {
                return VerificationResult(
                    status = Status.REACHABLE_NON_JELLYFIN,
                    url = check.normalizedUrl,
                    httpCode = code,
                    latencyMs = latencyMs,
                    detail = "HTTP $code"
                )
            }
            val body = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(2048)
                var total = 0
                while (total < 16384) {
                    val n = input.read(buf, 0, minOf(buf.size, 16384 - total))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                out.toString("UTF-8")
            }
            classifyPublicInfoResponse(check.normalizedUrl, code, body, expectedServerId, latencyMs)
        } catch (ssl: SSLException) {
            val latencyMs = (System.nanoTime() - startNs) / 1_000_000L
            VerificationResult(
                Status.TLS_ERROR, check.normalizedUrl, latencyMs = latencyMs,
                detail = ssl.javaClass.simpleName
            )
        } catch (t: Throwable) {
            val latencyMs = (System.nanoTime() - startNs) / 1_000_000L
            VerificationResult(
                Status.UNREACHABLE, check.normalizedUrl, latencyMs = latencyMs,
                detail = t.javaClass.simpleName
            )
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    @JvmStatic
    fun classifyPublicInfoResponse(
        normalizedUrl: String,
        httpCode: Int,
        body: String,
        expectedServerId: String,
        latencyMs: Long
    ): VerificationResult {
        if (httpCode != 200) {
            return VerificationResult(Status.REACHABLE_NON_JELLYFIN, normalizedUrl, httpCode, latencyMs = latencyMs, detail = "HTTP $httpCode")
        }
        return try {
            val json = JSONObject(body)
            val id = json.optString("Id", "").trim()
            val name = json.optString("ServerName", "").trim()
            val version = json.optString("Version", "").trim()
            val product = json.optString("ProductName", "").trim()
            if (id.isEmpty() || !product.contains("Jellyfin", ignoreCase = true)) {
                return VerificationResult(Status.REACHABLE_NON_JELLYFIN, normalizedUrl, httpCode, name, version, id, latencyMs, "Unexpected JSON")
            }
            val matched = expectedServerId.isNotBlank() && id.equals(expectedServerId.trim(), ignoreCase = true)
            val status = when {
                expectedServerId.isBlank() -> Status.VERIFIED_MATCH
                matched -> Status.VERIFIED_MATCH
                else -> Status.DIFFERENT_SERVER
            }
            VerificationResult(status, normalizedUrl, httpCode, name, version, id, latencyMs,
                if (matched) "Server ID matched" else if (expectedServerId.isBlank()) "Jellyfin reachable" else "Server ID mismatch")
        } catch (_: Throwable) {
            VerificationResult(Status.REACHABLE_NON_JELLYFIN, normalizedUrl, httpCode, latencyMs = latencyMs, detail = "Invalid JSON")
        }
    }
}
