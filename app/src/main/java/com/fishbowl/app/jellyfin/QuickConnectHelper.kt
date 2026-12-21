package com.fishbowl.app.jellyfin

import java.util.Locale

/**
 * Pure Quick Connect helpers for Jellyfin numeric/text code entry (no QR scanning).
 * Never stores codes permanently and contains zero secrets or token handling.
 */
object QuickConnectHelper {

    enum class State {
        IDLE,
        VALIDATING,
        AUTHORIZING,
        AUTHORIZED_WAITING,
        CONNECTED,
        INVALID_CODE,
        EXPIRED_CODE,
        ALREADY_AUTHORIZED,
        DISABLED,
        NETWORK_ERROR,
        UNAUTHORIZED,
        TIMEOUT,
        FAILED
    }

    data class ValidationResult(
        val valid: Boolean,
        val normalizedCode: String,
        val message: String = ""
    )

    data class Outcome(
        val state: State,
        val title: String,
        val message: String,
        val connectedSession: JellyfinApiClient.SessionInfo? = null
    )

    /**
     * Trims outer whitespace, strips internal spacing or hyphens (e.g. "754 588" -> "754588"),
     * and uppercases any letters. Does not enforce an arbitrary code length so future
     * Jellyfin code formats continue to work.
     */
    @JvmStatic
    fun normalizeCode(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim()) {
            if (ch.isWhitespace() || ch == '-') continue
            sb.append(ch.uppercaseChar())
        }
        return sb.toString()
    }

    /**
     * Validates a normalized Quick Connect code against Jellyfin's text/numeric code contract.
     * Rejects empty values, URLs, and unexpected symbols without imposing an arbitrary length.
     */
    @JvmStatic
    fun validateCode(raw: String?): ValidationResult {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return ValidationResult(false, "", "Enter the Quick Connect code shown on your device.")
        }
        if (trimmed.contains("://")) {
            return ValidationResult(false, "", "Enter only the Quick Connect code, not a URL.")
        }
        val normalized = normalizeCode(trimmed)
        if (normalized.isEmpty()) {
            return ValidationResult(false, "", "Enter the Quick Connect code shown on your device.")
        }
        for (ch in normalized) {
            if (!ch.isLetterOrDigit()) {
                return ValidationResult(
                    false,
                    "",
                    "Code can contain only letters and numbers."
                )
            }
        }
        return ValidationResult(true, normalized)
    }

    /**
     * Classifies Jellyfin's actual Quick Connect HTTP response into a truthful UI state.
     * Avoids labeling unrelated errors as expired codes.
     */
    @JvmStatic
    fun classifyFailure(
        statusCode: Int,
        errorBody: String?,
        authStatus: JellyfinApiClient.AuthStatus = JellyfinApiClient.AuthStatus.FAILED
    ): Outcome {
        val raw = errorBody?.trim().orEmpty()
        val lower = raw.lowercase(Locale.ROOT)

        if (isTimeoutError(statusCode, lower)) {
            return Outcome(
                State.TIMEOUT,
                "Request timed out",
                "Jellyfin did not respond in time. Try authorizing again."
            )
        }
        if (statusCode == 401 || authStatus == JellyfinApiClient.AuthStatus.AUTH_REQUIRED) {
            return Outcome(
                State.UNAUTHORIZED,
                "Authentication required",
                "Fishbowl's Jellyfin server credentials need attention. Sign in and retry."
            )
        }
        if (statusCode == 403) {
            return Outcome(
                State.UNAUTHORIZED,
                "Authorization refused",
                "Jellyfin rejected this user or token for Quick Connect. Check server authentication."
            )
        }
        if (statusCode <= 0 || authStatus == JellyfinApiClient.AuthStatus.SERVER_OFFLINE) {
            return Outcome(
                State.NETWORK_ERROR,
                "Server unreachable",
                "Could not reach the local Jellyfin server. Make sure it is running."
            )
        }
        if (statusCode == 503) {
            return Outcome(
                State.NETWORK_ERROR,
                "Server starting",
                "Jellyfin is still starting up or temporarily unavailable. Retry in a moment."
            )
        }
        if (lower.contains("disabled") || lower.contains("not enabled")) {
            return Outcome(
                State.DISABLED,
                "Quick Connect disabled",
                "Enable Quick Connect in Jellyfin Dashboard -> General settings."
            )
        }
        if (lower.contains("already") && (lower.contains("auth") || lower.contains("used"))) {
            return Outcome(
                State.ALREADY_AUTHORIZED,
                "Code already used",
                "This code was already authorized. Generate a new code on the device."
            )
        }
        if (lower.contains("expir")) {
            return Outcome(
                State.EXPIRED_CODE,
                "Code expired",
                "This code has expired. Generate a new code on the device."
            )
        }
        if (statusCode == 404 || statusCode == 400 || lower.contains("invalid") || lower.contains("not found") || lower.contains("unknown")) {
            return Outcome(
                State.INVALID_CODE,
                "Invalid code",
                "Jellyfin did not recognize this code. Check it on the device or generate a new one."
            )
        }
        if (statusCode in 200..299) {
            // Jellyfin returned HTTP 200 with boolean false.
            return Outcome(
                State.INVALID_CODE,
                "Code not authorized",
                "Jellyfin did not accept this code. Verify it is active and unused on the device."
            )
        }
        return Outcome(
            State.FAILED,
            "Authorization failed",
            "Jellyfin returned HTTP $statusCode while authorizing the code."
        )
    }

    /**
     * Checks whether a session snapshot taken after Quick Connect authorization contains a
     * newly connected (or newly active) non-Fishbowl client session.
     */
    @JvmStatic
    fun findNewlyConnectedSession(
        before: List<JellyfinApiClient.SessionInfo>,
        after: List<JellyfinApiClient.SessionInfo>,
        authorizedAtMs: Long
    ): JellyfinApiClient.SessionInfo? {
        val beforeById = HashMap<String, JellyfinApiClient.SessionInfo>(before.size)
        for (s in before) {
            if (s.id.isNotBlank()) beforeById[s.id] = s
        }

        val candidates = after.filter { s ->
            !s.deviceId.equals(JellyfinApiClient.FISHBOWL_DEVICE_ID, ignoreCase = true)
        }

        // First prefer brand-new session IDs that appeared after authorization.
        candidates.firstOrNull { s -> s.id.isNotBlank() && !beforeById.containsKey(s.id) }?.let {
            return it
        }

        // Otherwise check an existing session whose last activity jumped to after authorization
        // (e.g. a client re-authenticating with the same DeviceId/session slot).
        val thresholdMs = authorizedAtMs - 2000L
        return candidates.firstOrNull { s ->
            val prev = beforeById[s.id] ?: return@firstOrNull false
            val newEpoch = s.lastActivityEpochMs ?: return@firstOrNull false
            val prevEpoch = prev.lastActivityEpochMs ?: 0L
            newEpoch >= thresholdMs && newEpoch > prevEpoch &&
                (prev.userId.isNullOrBlank() || s.userId != prev.userId || !prev.isActive && s.isActive)
        }
    }

    private fun isTimeoutError(statusCode: Int, lowerMsg: String): Boolean {
        return statusCode == 408 || statusCode == 504 ||
            lowerMsg.contains("timed out") || lowerMsg.contains("timeout")
    }
}
