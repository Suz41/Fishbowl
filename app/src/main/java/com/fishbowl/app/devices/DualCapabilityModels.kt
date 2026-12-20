package com.fishbowl.app.devices

/**
 * Pure Jellyfin client & active playback information obtained from Jellyfin /Sessions
 * and media stream metadata. Contains zero device hardware probing or codec catalog guesses.
 */
data class JellyfinPlaybackInfo(
    val deviceId: String,
    val sessionId: String,
    val fetchedAtMs: Long,
    val clientDeviceName: String,
    val clientAppName: String,
    val clientAppVersion: String,
    val connectedUsername: String,
    val hasActivePlayback: Boolean,
    val playbackState: String,
    val mediaTitle: String,
    val sourceVideoResolution: String,
    val videoCodec: String,
    val mediaHdrFormat: String,
    val audioCodecAndChannels: String,
    val subtitleFormat: String,
    val selectedSubtitleTrack: String,
    val playMethod: String,
    val actualOutputResolution: String,
    val transcodingReason: String,
    val transcodingProgress: String?,
    val playbackPosition: String,
    val playbackDuration: String,
    val progressPermille: Int,
    val sourceContainer: String,
    val advertisedProfileSummary: String? = null,
    val staleFromCache: Boolean = false
)
