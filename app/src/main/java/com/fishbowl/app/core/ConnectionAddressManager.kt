package com.fishbowl.app.core

import android.content.Context
import java.net.URI
import java.util.Locale

/**
 * Manages Fishbowl's server connection address modes (Phase 8.4):
 * - AUTOMATIC: discovered LAN / hotspot / USB / Tailscale / default interface addresses.
 * - CUSTOM: user-configured HTTP/HTTPS IP, IPv6 literal, or hostname with optional port.
 * - AUTO_AND_CUSTOM: displays both automatic discovered endpoints and the custom endpoint.
 */
object ConnectionAddressManager {
    const val PREFS_NAME = "fishbowl_connection_addr"
    private const val KEY_MODE = "mode"
    private const val KEY_CUSTOM_URL = "custom_url"
    const val DEFAULT_PORT = 8096

    enum class Mode(val id: String, val label: String) {
        AUTOMATIC("automatic", "Automatic"),
        CUSTOM("custom", "Custom"),
        AUTO_AND_CUSTOM("auto_and_custom", "Automatic + Custom");

        companion object {
            @JvmStatic
            fun fromId(raw: String?): Mode {
                return values().firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: AUTOMATIC
            }
        }
    }

    data class Config(
        val mode: Mode = Mode.AUTOMATIC,
        val customUrl: String = ""
    )

    data class ValidationResult(
        val valid: Boolean,
        val normalizedUrl: String = "",
        val scheme: String = "",
        val host: String = "",
        val port: Int = -1,
        val error: String = ""
    )

    data class EndpointEntry(
        val label: String,
        val displayValue: String,
        val fullUrl: String,
        val isCustom: Boolean,
        val operable: Boolean
    )

    @JvmStatic
    fun load(context: Context?): Config {
        if (context == null) return Config()
        return try {
            val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            Config(
                mode = Mode.fromId(sp.getString(KEY_MODE, Mode.AUTOMATIC.id)),
                customUrl = sp.getString(KEY_CUSTOM_URL, "").orEmpty()
            )
        } catch (_: RuntimeException) {
            Config()
        }
    }

    @JvmStatic
    fun save(context: Context, mode: Mode, rawCustomUrl: String): ValidationResult {
        val trimmed = rawCustomUrl.trim()
        if (mode != Mode.AUTOMATIC) {
            val check = validateAndNormalizeCustomUrl(trimmed)
            if (!check.valid) return check
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MODE, mode.id)
                .putString(KEY_CUSTOM_URL, check.normalizedUrl)
                .apply()
            return check
        }
        val normalizedIfPresent = if (trimmed.isEmpty()) "" else {
            val check = validateAndNormalizeCustomUrl(trimmed)
            if (check.valid) check.normalizedUrl else ""
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.id)
            .putString(KEY_CUSTOM_URL, normalizedIfPresent)
            .apply()
        return ValidationResult(valid = true, normalizedUrl = normalizedIfPresent)
    }

    /**
     * Validates an HTTP/HTTPS custom server URL (IPv4, IPv6 literal, or DNS hostname,
     * optional explicit port 1..65535). Rejects credentials, whitespace, control characters,
     * non-http(s) schemes, queries, and fragments.
     */
    @JvmStatic
    fun validateAndNormalizeCustomUrl(raw: String?): ValidationResult {
        if (raw == null) return ValidationResult(false, error = "Enter a server address.")
        val input = raw.trim()
        if (input.isEmpty()) return ValidationResult(false, error = "Enter a server address.")
        if (input.length > 256) return ValidationResult(false, error = "Address is too long (max 256 chars).")
        if (input.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) {
            return ValidationResult(false, error = "Address cannot contain spaces or control characters.")
        }
        val candidate = if (input.contains("://")) input else "http://$input"
        val uri = try {
            URI(candidate)
        } catch (_: Exception) {
            return ValidationResult(false, error = "Invalid URL format.")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme != "http" && scheme != "https") {
            return ValidationResult(false, error = "Only http:// and https:// addresses are supported.")
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            return ValidationResult(false, error = "Do not embed usernames or passwords in the address.")
        }
        if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) {
            return ValidationResult(false, error = "Remove query parameters and fragments from the server address.")
        }
        val host = uri.host?.trim().orEmpty()
        if (host.isEmpty()) {
            return ValidationResult(false, error = "Missing hostname or IP address.")
        }
        val bareHost = host.removePrefix("[").removeSuffix("]")
        val isIpv6 = bareHost.contains(':')
        if (!isIpv6 && !bareHost.matches(Regex("^[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?$"))) {
            return ValidationResult(false, error = "Hostname or IP contains invalid characters.")
        }
        if (isIpv6 && !bareHost.matches(Regex("^[0-9a-fA-F:]+$"))) {
            return ValidationResult(false, error = "IPv6 literal contains invalid characters.")
        }
        val port = uri.port
        if (port != -1 && (port < 1 || port > 65535)) {
            return ValidationResult(false, error = "Port must be between 1 and 65535.")
        }
        val rawPath = uri.rawPath.orEmpty().trimEnd('/')
        val effectivePort = if (port > 0) port else if (scheme == "https") 443 else 80
        val defaultPortForScheme = (scheme == "http" && effectivePort == 80) || (scheme == "https" && effectivePort == 443)
        val formattedHost = if (isIpv6) "[$bareHost]" else bareHost.lowercase(Locale.ROOT)
        val portPart = if (port > 0 && !defaultPortForScheme) ":$port" else ""
        val normalized = "$scheme://$formattedHost$portPart$rawPath"
        return ValidationResult(
            valid = true,
            normalizedUrl = normalized,
            scheme = scheme,
            host = bareHost.lowercase(Locale.ROOT),
            port = effectivePort
        )
    }

    /**
     * Resolves ordered display endpoints honoring the selected mode.
     */
    @JvmStatic
    fun resolveEndpoints(
        config: Config,
        autoDefaultIp: String,
        autoLanIp: String?,
        autoLanLabel: String,
        autoTailscaleIp: String?,
        port: Int = DEFAULT_PORT
    ): List<EndpointEntry> {
        val out = ArrayList<EndpointEntry>()
        val includeAuto = config.mode == Mode.AUTOMATIC || config.mode == Mode.AUTO_AND_CUSTOM
        val includeCustom = config.mode == Mode.CUSTOM || config.mode == Mode.AUTO_AND_CUSTOM

        if (includeCustom && config.customUrl.isNotBlank()) {
            val check = validateAndNormalizeCustomUrl(config.customUrl)
            if (check.valid) {
                val display = check.normalizedUrl.removePrefix("http://").removePrefix("https://")
                val tag = if (check.scheme == "https") "CUSTOM TLS" else "CUSTOM"
                out.add(EndpointEntry(tag, if (check.scheme == "https") check.normalizedUrl else display, check.normalizedUrl, true, true))
            } else {
                out.add(EndpointEntry("CUSTOM", "Invalid custom URL", "", true, false))
            }
        } else if (includeCustom) {
            out.add(EndpointEntry("CUSTOM", "Not configured", "", true, false))
        }

        if (includeAuto) {
            out.add(EndpointEntry("DEFAULT", "$autoDefaultIp:$port", "http://$autoDefaultIp:$port", false, true))
            if (!autoLanIp.isNullOrBlank()) {
                out.add(EndpointEntry(autoLanLabel.uppercase(Locale.ROOT), "$autoLanIp:$port", "http://$autoLanIp:$port", false, true))
            } else {
                out.add(EndpointEntry("LAN", "Wi-Fi not connected", "", false, false))
            }
            if (!autoTailscaleIp.isNullOrBlank()) {
                out.add(EndpointEntry("TAILSCALE", "$autoTailscaleIp:$port", "http://$autoTailscaleIp:$port", false, true))
            }
        }
        return out
    }
}
