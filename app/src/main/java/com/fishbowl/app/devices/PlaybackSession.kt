package com.fishbowl.app.devices

import com.fishbowl.app.jellyfin.JellyfinApiClient
import com.fishbowl.app.ui.HomeJellyfinFormatter
import java.util.Locale

/**
 * Shared, authoritative playback session model derived strictly from Jellyfin `/Sessions`
 * and media-stream metadata. Used identically by:
 * - Home Connected Devices / Now Playing expandable cards
 * - `DeviceDetailActivity`
 * - Ongoing Android playback monitoring notification inside `JellyfinServerService`
 *
 * Never fabricates codec, HDR, Dolby Atmos, channel layout, or hardware-acceleration values.
 */
data class PlaybackSession(
    val sessionId: String,
    val deviceId: String,
    val clientName: String,
    val deviceName: String,
    val applicationVersion: String,
    val deviceType: String,
    val userName: String,
    val connectionType: String,
    val ipAddress: String,
    val connectionState: String,
    val isPaused: Boolean,
    val hasActivePlayback: Boolean,
    val mediaItemId: String,
    val mediaTitle: String,
    val mediaType: String,
    val seriesName: String?,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    val posterItemId: String?,
    val posterImageTag: String?,
    val positionTicks: Long,
    val durationTicks: Long?,
    val remainingTicks: Long?,
    val positionLabel: String,
    val durationLabel: String,
    val remainingLabel: String,
    val progressPercent: Int,
    val progressPermille: Int,
    val overallMode: PlaybackMode,
    val videoMode: StreamMode,
    val audioMode: StreamMode,
    val subtitleMode: SubtitleMode,
    val sourceVideo: VideoDetails,
    val outputVideo: OutputVideoDetails?,
    val sourceAudio: AudioDetails,
    val outputAudio: OutputAudioDetails?,
    val subtitle: SubtitleDetails,
    val hardwareAccel: HwAccelDetails,
    val transcodingProgressLabel: String?,
    val transcodeReasons: List<String>,
    val sourceSession: JellyfinApiClient.SessionInfo
) {
    enum class PlaybackMode(val label: String, val colorHex: Int) {
        DIRECT_PLAY("Direct Play", 0xFFF4F4F5.toInt()),
        DIRECT_STREAM("Direct Stream", 0xFFD4D4D8.toInt()),
        TRANSCODING("Transcoding", 0xFFF59E0B.toInt()),
        NONE("Idle", 0xFF71717A.toInt()),
        UNKNOWN("Unknown", 0xFF71717A.toInt())
    }

    enum class StreamMode(val label: String) {
        DIRECT_PLAY("Direct Play"),
        DIRECT_STREAM("Direct Stream"),
        TRANSCODING("Transcoding"),
        NOT_APPLICABLE("Not applicable"),
        UNKNOWN("Unknown")
    }

    enum class SubtitleMode(val label: String) {
        DIRECT("Direct"),
        TRANSCODING("Transcoding"),
        BURNED_IN("Burned in"),
        NOT_APPLICABLE("Not applicable"),
        UNKNOWN("Unknown")
    }

    data class VideoDetails(
        val container: String,
        val codec: String,
        val resolution: String,
        val bitrate: String,
        val frameRate: String,
        val bitDepth: String,
        val hdrFormat: String
    )

    data class OutputVideoDetails(
        val codec: String,
        val resolution: String,
        val bitrate: String,
        val encodingMode: String,
        val transcodeProgress: String?,
        val reasons: List<String>
    )

    data class AudioDetails(
        val codec: String,
        val channelCount: Int?,
        val channelsLabel: String,
        val bitrate: String,
        val trackLabel: String,
        val language: String,
        val dolbyAtmosExplicit: Boolean
    )

    data class OutputAudioDetails(
        val codec: String,
        val channelsLabel: String,
        val bitrate: String,
        val reasons: List<String>
    )

    data class SubtitleDetails(
        val selected: Boolean,
        val format: String,
        val language: String,
        val trackLabel: String,
        val sourceKind: String,
        val mode: SubtitleMode
    )

    data class HwAccelDetails(
        val enabled: Boolean?,
        val backend: String,
        val decoder: String,
        val encoder: String
    )

    fun compactTechnicalSummary(): String {
        val parts = ArrayList<String>(5)
        if (sourceVideo.codec != "Unknown") parts.add(sourceVideo.codec)
        if (sourceVideo.resolution != "Unknown") parts.add(sourceVideo.resolution)
        if (sourceVideo.hdrFormat != "Unknown" && sourceVideo.hdrFormat != "SDR") parts.add(sourceVideo.hdrFormat)
        val audioBit = listOfNotNull(
            sourceAudio.codec.takeIf { it != "Unknown" },
            sourceAudio.channelsLabel.takeIf { it != "Unknown" }
        ).joinToString(" ")
        if (audioBit.isNotEmpty()) parts.add(audioBit)
        if (subtitle.selected && subtitle.format != "None" && subtitle.format != "Unknown") {
            parts.add(if (subtitle.mode == SubtitleMode.BURNED_IN) "${subtitle.format} (Burn)" else subtitle.format)
        }
        return parts.joinToString(" · ").ifEmpty { "Metadata unavailable" }
    }

    companion object {
        @JvmStatic
        @JvmOverloads
        fun fromSession(
            session: JellyfinApiClient.SessionInfo,
            streamsOverride: List<JellyfinApiClient.MediaStreamInfo>? = null,
            containerOverride: String? = null,
            disconnected: Boolean = false
        ): PlaybackSession {
            val deviceId = session.deviceId.ifBlank { DeviceCapabilityAnalyzer.buildIdentityKey(session) }
            val appName = session.client.ifBlank { "Unknown Client" }
            val appVersion = session.applicationVersion?.takeIf { it.isNotBlank() } ?: "Unknown"
            val deviceType = HomeJellyfinFormatter.inferDeviceType(session.client, session.deviceName)
            val connType = HomeJellyfinFormatter.inferConnectionType(session.remoteEndPoint) ?: "Unknown"
            val ipAddr = HomeJellyfinFormatter.formatCleanIp(session.remoteEndPoint) ?: "Unknown"
            val user = session.userName?.takeIf { it.isNotBlank() } ?: "Unknown"

            val np = session.nowPlaying
            if (disconnected || np == null) {
                val stateLabel = when {
                    disconnected -> "Disconnected"
                    session.isActive -> "Idle"
                    else -> "Inactive"
                }
                return PlaybackSession(
                    sessionId = session.id,
                    deviceId = deviceId,
                    clientName = appName,
                    deviceName = session.deviceName.ifBlank { "Unknown Device" },
                    applicationVersion = appVersion,
                    deviceType = deviceType,
                    userName = user,
                    connectionType = connType,
                    ipAddress = ipAddr,
                    connectionState = stateLabel,
                    isPaused = false,
                    hasActivePlayback = false,
                    mediaItemId = "",
                    mediaTitle = "Nothing Playing",
                    mediaType = "None",
                    seriesName = null,
                    seasonNumber = null,
                    episodeNumber = null,
                    posterItemId = null,
                    posterImageTag = null,
                    positionTicks = 0L,
                    durationTicks = null,
                    remainingTicks = null,
                    positionLabel = "00:00:00",
                    durationLabel = "Unknown",
                    remainingLabel = "Unknown",
                    progressPercent = 0,
                    progressPermille = 0,
                    overallMode = PlaybackMode.NONE,
                    videoMode = StreamMode.NOT_APPLICABLE,
                    audioMode = StreamMode.NOT_APPLICABLE,
                    subtitleMode = SubtitleMode.NOT_APPLICABLE,
                    sourceVideo = VideoDetails("Unknown", "Unknown", "Unknown", "Unknown", "Unknown", "Unknown", "Unknown"),
                    outputVideo = null,
                    sourceAudio = AudioDetails("Unknown", null, "Unknown", "Unknown", "None", "Unknown", false),
                    outputAudio = null,
                    subtitle = SubtitleDetails(false, "None", "Unknown", "None", "None", SubtitleMode.NOT_APPLICABLE),
                    hardwareAccel = HwAccelDetails(null, "Not applicable", "Not applicable", "Not applicable"),
                    transcodingProgressLabel = null,
                    transcodeReasons = emptyList(),
                    sourceSession = session
                )
            }

            val streams = streamsOverride?.takeIf { it.isNotEmpty() } ?: np.mediaStreams
            val srcVideo = streams.firstOrNull { it.type.equals("Video", ignoreCase = true) }
            val audioStreams = streams.filter { it.type.equals("Audio", ignoreCase = true) }
            val ps = session.playState
            val srcAudio = ps?.audioStreamIndex?.let { idx -> audioStreams.firstOrNull { it.index == idx } }
                ?: audioStreams.firstOrNull { it.isDefault }
                ?: audioStreams.firstOrNull()
            val subStreams = streams.filter { it.type.equals("Subtitle", ignoreCase = true) }
            val srcSub = when (val subIdx = ps?.subtitleStreamIndex) {
                -1 -> null
                null -> subStreams.firstOrNull { it.isDefault }
                else -> subStreams.firstOrNull { it.index == subIdx } ?: subStreams.firstOrNull { it.isDefault }
            }

            val ti = session.transcodingInfo
            val pmLower = ps?.playMethod?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val isAudioOnlyMedia = np.type.equals("Audio", ignoreCase = true) && srcVideo == null
            val rawReasons = ti?.transcodeReasons.orEmpty()
            val humanReasons = rawReasons.map { DeviceCapabilityAnalyzer.explainTranscodeReason(it) }

            val subReasonBurnIn = rawReasons.any { r ->
                r.equals("SubtitleCodecNotSupported", ignoreCase = true) ||
                    (r.contains("Subtitle", ignoreCase = true) && (ti?.isVideoDirect == false))
            }
            val subReasonConvert = !subReasonBurnIn && rawReasons.any { r ->
                r.contains("Subtitle", ignoreCase = true)
            }

            val subtitleMode = when {
                srcSub == null -> SubtitleMode.NOT_APPLICABLE
                subReasonBurnIn -> SubtitleMode.BURNED_IN
                subReasonConvert -> SubtitleMode.TRANSCODING
                pmLower in setOf("directplay", "directstream", "transcode") -> SubtitleMode.DIRECT
                else -> SubtitleMode.UNKNOWN
            }

            val videoMode = when {
                isAudioOnlyMedia -> StreamMode.NOT_APPLICABLE
                srcVideo == null && pmLower.isEmpty() && ti == null -> StreamMode.UNKNOWN
                ti != null -> when {
                    subReasonBurnIn && ti.isVideoDirect != true -> StreamMode.TRANSCODING
                    ti.isVideoDirect == false -> StreamMode.TRANSCODING
                    ti.isVideoDirect == true -> if (pmLower == "directplay") StreamMode.DIRECT_PLAY else StreamMode.DIRECT_STREAM
                    pmLower == "transcode" -> StreamMode.UNKNOWN
                    else -> StreamMode.DIRECT_STREAM
                }
                pmLower == "directplay" -> StreamMode.DIRECT_PLAY
                pmLower == "directstream" -> StreamMode.DIRECT_STREAM
                pmLower == "transcode" -> StreamMode.UNKNOWN
                else -> StreamMode.UNKNOWN
            }

            val audioMode = when {
                srcAudio == null && pmLower.isEmpty() && ti == null -> StreamMode.UNKNOWN
                ti != null -> when {
                    ti.isAudioDirect == false -> StreamMode.TRANSCODING
                    ti.isAudioDirect == true -> if (pmLower == "directplay") StreamMode.DIRECT_PLAY else StreamMode.DIRECT_STREAM
                    pmLower == "transcode" -> StreamMode.UNKNOWN
                    else -> StreamMode.DIRECT_STREAM
                }
                pmLower == "directplay" -> StreamMode.DIRECT_PLAY
                pmLower == "directstream" -> StreamMode.DIRECT_STREAM
                pmLower == "transcode" -> StreamMode.UNKNOWN
                else -> StreamMode.UNKNOWN
            }

            // Derive overall mode truthfully from individual stream states first.
            val overallMode = when {
                videoMode == StreamMode.TRANSCODING ||
                    audioMode == StreamMode.TRANSCODING ||
                    subtitleMode == SubtitleMode.BURNED_IN ||
                    subtitleMode == SubtitleMode.TRANSCODING -> PlaybackMode.TRANSCODING
                ti != null && (ti.isVideoDirect == true || isAudioOnlyMedia) && ti.isAudioDirect == true ->
                    PlaybackMode.DIRECT_STREAM
                pmLower == "directplay" -> PlaybackMode.DIRECT_PLAY
                pmLower == "directstream" -> PlaybackMode.DIRECT_STREAM
                pmLower == "transcode" -> PlaybackMode.TRANSCODING
                else -> PlaybackMode.UNKNOWN
            }

            val posTicks = (ps?.positionTicks ?: 0L).coerceAtLeast(0L)
            val durTicks = np.runTimeTicks?.takeIf { it > 0L }
            val remTicks = durTicks?.let { (it - posTicks).coerceAtLeast(0L) }
            val permille = HomeJellyfinFormatter.formatProgressPermille(posTicks, durTicks)
            val percent = (permille / 10).coerceIn(0, 100)

            val containerRaw = (containerOverride ?: np.container)?.trim()?.takeIf { it.isNotEmpty() }
                ?.uppercase(Locale.ROOT) ?: "Unknown"
            val srcVideoDetails = VideoDetails(
                container = containerRaw,
                codec = formatVideoCodecClean(srcVideo),
                resolution = if (srcVideo?.width != null && srcVideo.height != null) {
                    "${srcVideo.width} × ${srcVideo.height}"
                } else {
                    "Unknown"
                },
                bitrate = srcVideo?.bitRate?.let { HomeJellyfinFormatter.formatBitrate(it) } ?: "Unknown",
                frameRate = srcVideo?.frameRate?.let { HomeJellyfinFormatter.formatFrameRate(it) } ?: "Unknown",
                bitDepth = srcVideo?.bitDepth?.takeIf { it > 0 }?.let { "${it}-bit" } ?: "Unknown",
                hdrFormat = resolveStrictHdrFormat(srcVideo)
            )

            val transcodePctLabel = ti?.completionPercentage?.takeIf { it >= 0.0 }?.let {
                String.format(Locale.US, "%.1f%%", it.coerceAtMost(100.0))
            }

            val hwAccel = resolveHwAccel(
                ti,
                overallMode == PlaybackMode.TRANSCODING ||
                    videoMode == StreamMode.TRANSCODING ||
                    audioMode == StreamMode.TRANSCODING
            )

            val outputVideo = if (videoMode == StreamMode.TRANSCODING && ti != null) {
                OutputVideoDetails(
                    codec = ti.videoCodec?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT) ?: "Unknown",
                    resolution = if (ti.width != null && ti.height != null) "${ti.width} × ${ti.height}" else "Unknown",
                    bitrate = ti.bitrate?.let { HomeJellyfinFormatter.formatBitrate(it) } ?: "Unknown",
                    encodingMode = hwAccel.encoder,
                    transcodeProgress = transcodePctLabel,
                    reasons = humanReasons.filter {
                        it.contains("Video", true) || it.contains("Container", true) ||
                            it.contains("HDR", true) || it.contains("Bitrate", true) ||
                            it.contains("Subtitle", true) || it.contains("Direct Play", true)
                    }.ifEmpty { humanReasons }
                )
            } else {
                null
            }

            val audioChCount = srcAudio?.channels?.takeIf { it > 0 }
            val audioChLabel = formatChannelLayoutStrict(audioChCount, srcAudio?.channelLayout)
            val atmosExplicit = isDolbyAtmosExplicit(srcAudio)
            val srcAudioDetails = AudioDetails(
                codec = srcAudio?.codec?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT) ?: "Unknown",
                channelCount = audioChCount,
                channelsLabel = audioChLabel,
                bitrate = srcAudio?.bitRate?.let { HomeJellyfinFormatter.formatBitrate(it) } ?: "Unknown",
                trackLabel = formatAudioTrackLabel(srcAudio, atmosExplicit),
                language = srcAudio?.language?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT) ?: "Unknown",
                dolbyAtmosExplicit = atmosExplicit
            )

            val outputAudio = if (audioMode == StreamMode.TRANSCODING && ti != null) {
                OutputAudioDetails(
                    codec = ti.audioCodec?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT) ?: "Unknown",
                    channelsLabel = formatChannelLayoutStrict(ti.audioChannels?.takeIf { it > 0 }, null),
                    bitrate = ti.bitrate?.takeIf { videoMode != StreamMode.TRANSCODING }
                        ?.let { HomeJellyfinFormatter.formatBitrate(it) } ?: "Not reported",
                    reasons = humanReasons.filter { it.contains("Audio", true) }
                        .ifEmpty { humanReasons }
                )
            } else {
                null
            }

            val subFormat = srcSub?.codec?.let { normalizeSubtitleDisplay(it) } ?: "None"
            val subLang = srcSub?.language?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT) ?: "Unknown"
            val subSource = when {
                srcSub == null -> "None"
                srcSub.isExternal -> "External"
                else -> "Internal"
            }
            val subTrack = if (srcSub == null) {
                "None"
            } else {
                val custom = srcSub.displayTitle?.takeIf { it.isNotBlank() }
                    ?: srcSub.title?.takeIf { it.isNotBlank() }
                custom ?: listOfNotNull(
                    subLang.takeIf { it != "Unknown" },
                    subFormat.takeIf { it != "None" && it != "Unknown" },
                    subSource,
                    if (srcSub.isForced) "Forced" else null
                ).joinToString(" · ").ifEmpty { "Selected" }
            }

            val artworkTarget = np.artworkTarget()
            return PlaybackSession(
                sessionId = session.id,
                deviceId = deviceId,
                clientName = appName,
                deviceName = session.deviceName.ifBlank { "Unknown Device" },
                applicationVersion = appVersion,
                deviceType = deviceType,
                userName = user,
                connectionType = connType,
                ipAddress = ipAddr,
                connectionState = if (ps?.isPaused == true) "Paused" else "Playing",
                isPaused = ps?.isPaused == true,
                hasActivePlayback = true,
                mediaItemId = np.itemId,
                mediaTitle = HomeJellyfinFormatter.formatNowPlayingTitle(np),
                mediaType = np.type.ifBlank { "Media" },
                seriesName = np.seriesName,
                seasonNumber = np.seasonNumber,
                episodeNumber = np.episodeNumber,
                posterItemId = artworkTarget?.first,
                posterImageTag = artworkTarget?.second,
                positionTicks = posTicks,
                durationTicks = durTicks,
                remainingTicks = remTicks,
                positionLabel = HomeJellyfinFormatter.formatTicksHms(posTicks),
                durationLabel = durTicks?.let { HomeJellyfinFormatter.formatTicksHms(it) } ?: "Unknown",
                remainingLabel = remTicks?.let { HomeJellyfinFormatter.formatTicksHms(it) } ?: "Unknown",
                progressPercent = percent,
                progressPermille = permille,
                overallMode = overallMode,
                videoMode = videoMode,
                audioMode = audioMode,
                subtitleMode = subtitleMode,
                sourceVideo = srcVideoDetails,
                outputVideo = outputVideo,
                sourceAudio = srcAudioDetails,
                outputAudio = outputAudio,
                subtitle = SubtitleDetails(
                    selected = srcSub != null,
                    format = subFormat,
                    language = subLang,
                    trackLabel = subTrack,
                    sourceKind = subSource,
                    mode = subtitleMode
                ),
                hardwareAccel = hwAccel,
                transcodingProgressLabel = transcodePctLabel,
                transcodeReasons = humanReasons,
                sourceSession = session
            )
        }

        private fun formatVideoCodecClean(video: JellyfinApiClient.MediaStreamInfo?): String {
            val raw = video?.codec?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when {
                raw.isEmpty() -> "Unknown"
                raw.contains("hevc") || raw == "h265" -> "HEVC"
                raw.contains("h264") || raw.contains("avc") -> "H.264"
                raw.contains("av1") || raw == "av01" -> "AV1"
                raw.contains("vp9") -> "VP9"
                raw.contains("vp8") -> "VP8"
                raw.contains("mpeg2") -> "MPEG-2"
                raw.contains("mpeg4") -> "MPEG-4"
                raw.contains("vc1") -> "VC-1"
                else -> raw.uppercase(Locale.ROOT)
            }
        }

        /**
         * Strictly maps explicit Jellyfin HDR metadata. Never guesses Dolby Vision or HDR10+
         * from a generic HEVC codec or bit depth.
         */
        @JvmStatic
        fun resolveStrictHdrFormat(video: JellyfinApiClient.MediaStreamInfo?): String {
            if (video == null) return "Unknown"
            val rangeType = video.videoRangeType?.trim().orEmpty()
            val range = video.videoRange?.trim().orEmpty()
            val combined = "$rangeType $range".trim().uppercase(Locale.ROOT)
            if (combined.isEmpty()) return "Unknown"
            return when {
                combined.contains("DOVI") || combined.contains("DOLBY") -> {
                    when {
                        combined.contains("HDR10PLUS") || combined.contains("HDR10+") -> "Dolby Vision / HDR10+"
                        combined.contains("HDR10") -> "Dolby Vision / HDR10"
                        combined.contains("HLG") -> "Dolby Vision / HLG"
                        else -> "Dolby Vision"
                    }
                }
                combined.contains("HDR10PLUS") || combined.contains("HDR10+") -> "HDR10+"
                combined.contains("HDR10") -> "HDR10"
                combined.contains("HLG") -> "HLG"
                combined == "SDR" || range.equals("SDR", ignoreCase = true) -> "SDR"
                combined == "HDR" -> "HDR"
                else -> "Unknown"
            }
        }

        /**
         * Strictly requires explicit Atmos/JOC metadata. Never assumes Atmos from E-AC3,
         * TrueHD, or channel count alone.
         */
        @JvmStatic
        fun isDolbyAtmosExplicit(audio: JellyfinApiClient.MediaStreamInfo?): Boolean {
            if (audio == null) return false
            val hay = listOfNotNull(audio.title, audio.displayTitle, audio.profile, audio.codec)
                .joinToString(" ")
                .lowercase(Locale.ROOT)
            return hay.contains("atmos") || hay.contains("eac3_joc") || hay.contains("truehd atmos")
        }

        private fun formatChannelLayoutStrict(count: Int?, layout: String?): String {
            return when (count) {
                1 -> "1.0"
                2 -> "2.0"
                6 -> "5.1"
                8 -> "7.1"
                null -> layout?.takeIf { it.isNotBlank() } ?: "Unknown"
                else -> if (count > 0) "${count} ch" else "Unknown"
            }
        }

        private fun formatAudioTrackLabel(audio: JellyfinApiClient.MediaStreamInfo?, atmos: Boolean): String {
            if (audio == null) return "None"
            val custom = audio.displayTitle?.takeIf { it.isNotBlank() }
                ?: audio.title?.takeIf { it.isNotBlank() }
            if (custom != null) {
                return if (atmos && !custom.contains("atmos", true)) "$custom (Dolby Atmos)" else custom
            }
            val parts = listOfNotNull(
                audio.language?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT),
                audio.codec?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT),
                formatChannelLayoutStrict(audio.channels?.takeIf { it > 0 }, audio.channelLayout).takeIf { it != "Unknown" },
                if (atmos) "Dolby Atmos" else null
            )
            return parts.joinToString(" · ").ifEmpty { "Unknown" }
        }

        private fun normalizeSubtitleDisplay(raw: String): String {
            val l = raw.trim().lowercase(Locale.ROOT)
            return when (l) {
                "" -> "Unknown"
                "subrip", "srt" -> "SRT"
                "webvtt", "vtt" -> "VTT"
                "ass" -> "ASS"
                "ssa" -> "SSA"
                "pgs", "pgssub", "hdmv_pgs_subtitle" -> "PGS"
                "dvdsub", "vobsub", "dvd_subtitle" -> "VobSub"
                "dvbsub", "dvb_subtitle" -> "DVBSub"
                else -> raw.trim().uppercase(Locale.ROOT)
            }
        }

        private fun resolveHwAccel(
            ti: JellyfinApiClient.TranscodingInfoDetails?,
            isTranscoding: Boolean
        ): HwAccelDetails {
            if (ti == null) {
                return if (isTranscoding) {
                    HwAccelDetails(null, "Not reported", "Not reported", "Not reported")
                } else {
                    HwAccelDetails(null, "Not applicable", "Not applicable", "Not applicable")
                }
            }
            val rawHw = ti.hardwareAccelerationType?.trim().orEmpty()
            return if (rawHw.isEmpty() || rawHw.equals("none", ignoreCase = true)) {
                HwAccelDetails(
                    enabled = false,
                    backend = "Software",
                    decoder = "Software",
                    encoder = "Software"
                )
            } else {
                HwAccelDetails(
                    enabled = true,
                    backend = rawHw.uppercase(Locale.ROOT),
                    decoder = "Not reported",
                    encoder = "Hardware (${rawHw.uppercase(Locale.ROOT)})"
                )
            }
        }
    }
}
