package com.fishbowl.app.devices

import com.fishbowl.app.jellyfin.JellyfinApiClient
import com.fishbowl.app.ui.HomeJellyfinFormatter
import java.util.Locale

/**
 * Independent Module 2: JellyfinPlaybackDetector.
 *
 * Extracts Jellyfin client metadata, active media details, playback method, actual output
 * resolution, transcoding reasons, and progress strictly from Jellyfin /Sessions and item
 * stream telemetry. Never inspects physical hardware or device codec catalogs.
 */
object JellyfinPlaybackDetector {

    @JvmStatic
    @JvmOverloads
    fun detectFromSession(
        session: JellyfinApiClient.SessionInfo,
        streamsOverride: List<JellyfinApiClient.MediaStreamInfo>? = null,
        containerOverride: String? = null,
        fetchedAtMs: Long = System.currentTimeMillis(),
        disconnected: Boolean = false
    ): JellyfinPlaybackInfo {
        val deviceId = session.deviceId.ifBlank { DeviceCapabilityAnalyzer.buildIdentityKey(session) }
        val appName = session.client.ifBlank { "Unknown" }
        val appVersion = session.applicationVersion?.takeIf { it.isNotBlank() } ?: "Unknown"
        val user = session.userName?.takeIf { it.isNotBlank() } ?: "Unknown"
        val profileSummary = buildAdvertisedProfileSummary(session.clientProfileHints)

        if (disconnected) {
            return JellyfinPlaybackInfo(
                deviceId = deviceId,
                sessionId = session.id,
                fetchedAtMs = fetchedAtMs,
                clientDeviceName = session.deviceName,
                clientAppName = appName,
                clientAppVersion = appVersion,
                connectedUsername = user,
                hasActivePlayback = false,
                playbackState = "Disconnected",
                mediaTitle = "Nothing Playing",
                sourceVideoResolution = "Not exposed by device API",
                videoCodec = "Not exposed by device API",
                mediaHdrFormat = "Not exposed by device API",
                audioCodecAndChannels = "Not exposed by device API",
                subtitleFormat = "None",
                selectedSubtitleTrack = "None",
                playMethod = "Unknown",
                actualOutputResolution = "Not exposed by device API",
                transcodingReason = "None",
                transcodingProgress = null,
                playbackPosition = "00:00:00",
                playbackDuration = "Unknown",
                progressPermille = 0,
                sourceContainer = "Unknown",
                advertisedProfileSummary = profileSummary
            )
        }

        val np = session.nowPlaying
        if (np == null) {
            return JellyfinPlaybackInfo(
                deviceId = deviceId,
                sessionId = session.id,
                fetchedAtMs = fetchedAtMs,
                clientDeviceName = session.deviceName,
                clientAppName = appName,
                clientAppVersion = appVersion,
                connectedUsername = user,
                hasActivePlayback = false,
                playbackState = if (session.isActive) "Idle" else "Inactive",
                mediaTitle = "Nothing Playing",
                sourceVideoResolution = "None",
                videoCodec = "None",
                mediaHdrFormat = "None",
                audioCodecAndChannels = "None",
                subtitleFormat = "None",
                selectedSubtitleTrack = "None",
                playMethod = "None",
                actualOutputResolution = "None",
                transcodingReason = "None",
                transcodingProgress = null,
                playbackPosition = "00:00:00",
                playbackDuration = "None",
                progressPermille = 0,
                sourceContainer = "None",
                advertisedProfileSummary = profileSummary
            )
        }

        val pb = DeviceCapabilityAnalyzer.analyzeCurrentPlayback(
            session = session,
            nowPlayingStreamsOverride = streamsOverride,
            nowPlayingContainerOverride = containerOverride
        )
        val streams = streamsOverride?.takeIf { it.isNotEmpty() } ?: np.mediaStreams
        val srcVideo = streams.firstOrNull { it.type.equals("Video", ignoreCase = true) }
        val ti = session.transcodingInfo
        val pmLower = session.playState?.playMethod?.trim()?.lowercase(Locale.ROOT).orEmpty()

        val sourceRes = if (srcVideo?.width != null && srcVideo.height != null) {
            "${srcVideo.width}x${srcVideo.height}"
        } else {
            pb.sourceResolution
        }

        val actualOutputRes = when {
            ti?.isVideoDirect == true && srcVideo?.width != null && srcVideo.height != null ->
                "${srcVideo.width}x${srcVideo.height} (Direct)"
            ti?.isVideoDirect == true && ti.width != null && ti.height != null ->
                "${ti.width}x${ti.height} (Direct)"
            ti?.width != null && ti.height != null && ti.isVideoDirect == false ->
                "${ti.width}x${ti.height} (Transcoded)"
            ti?.width != null && ti.height != null && pmLower == "transcode" ->
                "${ti.width}x${ti.height} (Transcoded)"
            (pmLower == "directplay" || pmLower == "directstream") &&
                srcVideo?.width != null && srcVideo.height != null ->
                "${srcVideo.width}x${srcVideo.height} (Direct)"
            else -> "Not exposed by device API"
        }

        val mediaHdr = srcVideo?.let {
            it.videoRangeType?.takeIf { r -> r.isNotBlank() }
                ?: it.videoRange?.takeIf { r -> r.isNotBlank() }
        } ?: "Not exposed by device API"

        val audioCombined = listOfNotNull(
            pb.sourceAudioCodec.takeIf { it != "Unknown" },
            pb.sourceAudioChannels.takeIf { it != "Unknown" }
        ).joinToString(" · ").ifBlank { "Not exposed by device API" }

        val reasonText = when {
            pb.transcodeReasons.isNotEmpty() -> pb.transcodeReasons.joinToString("; ")
            pmLower == "transcode" -> "Transcoding active (reason not reported by Jellyfin)"
            else -> "None"
        }

        return JellyfinPlaybackInfo(
            deviceId = deviceId,
            sessionId = session.id,
            fetchedAtMs = fetchedAtMs,
            clientDeviceName = session.deviceName,
            clientAppName = appName,
            clientAppVersion = appVersion,
            connectedUsername = user,
            hasActivePlayback = true,
            playbackState = pb.playbackStatus,
            mediaTitle = pb.mediaTitle ?: np.name,
            sourceVideoResolution = sourceRes,
            videoCodec = pb.sourceVideoCodec,
            mediaHdrFormat = mediaHdr,
            audioCodecAndChannels = audioCombined,
            subtitleFormat = pb.sourceSubtitleFormat,
            selectedSubtitleTrack = pb.selectedSubtitleTrack,
            playMethod = pb.playMethod,
            actualOutputResolution = actualOutputRes,
            transcodingReason = reasonText,
            transcodingProgress = pb.transcodingProgress,
            playbackPosition = pb.playbackPosition,
            playbackDuration = pb.playbackDuration,
            progressPermille = pb.playbackProgressPermille,
            sourceContainer = pb.sourceContainer,
            advertisedProfileSummary = profileSummary
        )
    }

    private fun buildAdvertisedProfileSummary(profile: JellyfinApiClient.ClientProfileHints?): String? {
        if (profile == null || !profile.hasAnyProfileData) return null
        val parts = ArrayList<String>(4)
        if (profile.directPlayVideoCodecs.isNotEmpty()) {
            parts.add("Video: ${profile.directPlayVideoCodecs.sorted().joinToString(", ") { it.uppercase(Locale.ROOT) }}")
        }
        if (profile.directPlayAudioCodecs.isNotEmpty()) {
            parts.add("Audio: ${profile.directPlayAudioCodecs.sorted().joinToString(", ") { it.uppercase(Locale.ROOT) }}")
        }
        if (profile.directPlayContainers.isNotEmpty()) {
            parts.add("Containers: ${profile.directPlayContainers.sorted().joinToString(", ") { it.uppercase(Locale.ROOT) }}")
        }
        profile.maxStreamingBitrate?.let {
            parts.add("Max bitrate: ${HomeJellyfinFormatter.formatBitrate(it)}")
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}
