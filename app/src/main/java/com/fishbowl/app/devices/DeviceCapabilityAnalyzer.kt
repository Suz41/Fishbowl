package com.fishbowl.app.devices

import android.util.Base64
import com.fishbowl.app.jellyfin.JellyfinApiClient
import com.fishbowl.app.ui.HomeJellyfinFormatter
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Layered connected-client capability analyzer combining:
 * 1. Jellyfin active session metadata & authoritative TranscodingInfo
 * 2. Client-provided DeviceProfile hints (only when exposed by Jellyfin)
 * 3. Local Android hardware API snapshot (only when the session is this Android host device)
 * 4. Optional user-confirmed external device specs
 *
 * Strictly avoids fabricating unknown codecs, HDR formats, panel specs, or Atmos claims.
 */
object DeviceCapabilityAnalyzer {

    private val VIDEO_CODEC_CATALOG = listOf(
        "h264" to "H.264 / AVC",
        "hevc" to "H.265 / HEVC",
        "av1" to "AV1",
        "vp8" to "VP8",
        "vp9" to "VP9",
        "mpeg2" to "MPEG-2",
        "mpeg4" to "MPEG-4",
        "vc1" to "VC-1"
    )

    private val AUDIO_CODEC_CATALOG = listOf(
        "aac" to "AAC",
        "mp3" to "MP3",
        "flac" to "FLAC",
        "alac" to "ALAC",
        "opus" to "Opus",
        "vorbis" to "Vorbis",
        "pcm" to "PCM",
        "ac3" to "AC3 (Dolby Digital)",
        "eac3" to "E-AC3 (Dolby Digital Plus)",
        "truehd" to "Dolby TrueHD",
        "dts" to "DTS",
        "dts-hd" to "DTS-HD MA",
        "dts-x" to "DTS:X",
        "atmos" to "Dolby Atmos"
    )

    private val HDR_CATALOG = listOf(
        "hdr10" to "HDR10",
        "hdr10plus" to "HDR10+",
        "dolbyvision" to "Dolby Vision",
        "hlg" to "HLG",
        "sdr" to "SDR"
    )

    private val SUBTITLE_CATALOG = listOf(
        "srt" to "SRT / SubRip",
        "ass" to "ASS / SSA",
        "webvtt" to "WebVTT / VTT",
        "pgs" to "PGS (Blu-ray Image)",
        "vobsub" to "VobSub / DVDSub",
        "dvbsub" to "DVB Subtitles",
        "embedded_text" to "Embedded Text Subtitles",
        "external" to "External Subtitles",
        "image_based" to "Image-Based Subtitles"
    )

    private val CONTAINER_CATALOG = listOf(
        "mkv" to "MKV (Matroska)",
        "mp4" to "MP4",
        "mov" to "MOV",
        "webm" to "WebM",
        "avi" to "AVI",
        "mpegts" to "MPEG-TS"
    )

    @JvmStatic
    fun buildIdentityKey(session: JellyfinApiClient.SessionInfo): String {
        val raw = session.deviceId.trim().ifEmpty { "${session.client}_${session.deviceName}" }
        return raw.lowercase(Locale.ROOT)
    }

    @JvmStatic
    fun deduplicateSessions(sessions: List<JellyfinApiClient.SessionInfo>): List<JellyfinApiClient.SessionInfo> {
        val byKey = LinkedHashMap<String, JellyfinApiClient.SessionInfo>()
        for (s in sessions) {
            val key = s.id.trim().ifEmpty { "${buildIdentityKey(s)}_${s.userId.orEmpty()}" }
            val existing = byKey[key]
            if (existing == null || shouldPreferSession(existing, s)) {
                byKey[key] = s
            }
        }
        return ArrayList(byKey.values)
    }

    private fun shouldPreferSession(existing: JellyfinApiClient.SessionInfo, candidate: JellyfinApiClient.SessionInfo): Boolean {
        if (candidate.nowPlaying != null && existing.nowPlaying == null) return true
        if (existing.nowPlaying != null && candidate.nowPlaying == null) return false
        val cEpoch = candidate.lastActivityEpochMs ?: 0L
        val eEpoch = existing.lastActivityEpochMs ?: 0L
        return cEpoch >= eEpoch
    }

    private data class DecodedClientInfo(
        val osName: String? = null,
        val osVersion: String? = null,
        val runtime: String? = null,
        val category: String? = null,
        val engineKey: String? = null,
        val rawSummary: String? = null
    )

    private data class EngineBaseline(
        val label: String,
        val video: Map<String, Pair<CapabilityStatus, String>>,
        val audio: Map<String, Pair<CapabilityStatus, String>>,
        val subtitles: Map<String, Triple<CapabilityStatus, String, String>>,
        val containers: Map<String, Pair<CapabilityStatus, String>>,
        val stereoSupported: Boolean = false
    )

    @JvmStatic
    @JvmOverloads
    fun analyze(
        session: JellyfinApiClient.SessionInfo,
        isLocalFishbowlHost: Boolean,
        localSnapshot: LocalDeviceHardwareSnapshot? = null,
        userSpecs: UserConfirmedDeviceSpecs? = null,
        nowPlayingStreamsOverride: List<JellyfinApiClient.MediaStreamInfo>? = null,
        nowPlayingContainerOverride: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        observedCaps: ObservedDeviceCapabilities? = null,
        lanProbe: LanDeviceProbeResult? = null
    ): DeviceCapabilityReport {
        val effectiveLocal = if (isLocalFishbowlHost) localSnapshot else null
        val decoded = parseDecodedClientInfo(session)
        val baseline = if (effectiveLocal == null) resolveEngineBaseline(decoded.engineKey) else null

        val sourcesUsed = ArrayList<String>()
        sourcesUsed.add("Jellyfin Sessions API")
        if (decoded.rawSummary != null) {
            sourcesUsed.add("Decoded Client DeviceId")
        }
        val profile = session.clientProfileHints
        if (profile != null && profile.hasAnyProfileData) {
            sourcesUsed.add("Client DeviceProfile")
        }
        if (observedCaps != null) {
            sourcesUsed.add("Observed Playback History")
        }
        if (effectiveLocal != null) {
            sourcesUsed.add("Android System APIs (Local Host)")
        }
        val activeLanProbe = lanProbe?.takeIf { it.protocolSources.isNotEmpty() }
        if (activeLanProbe != null) {
            sourcesUsed.add("Native LAN/TV Auto Probe (${activeLanProbe.protocolSources.joinToString(", ")})")
        }
        if (baseline != null) {
            sourcesUsed.add("Client Engine Baseline (Inferred)")
        }
        if (userSpecs != null) {
            sourcesUsed.add("User Confirmed Specs")
        }

        val np = session.nowPlaying
        val streams = nowPlayingStreamsOverride?.takeIf { it.isNotEmpty() } ?: np?.mediaStreams.orEmpty()
        val srcContainer = normalizeContainer(nowPlayingContainerOverride ?: np?.container)
        val srcVideo = streams.firstOrNull { it.type.equals("Video", ignoreCase = true) }
        val srcAudio = streams.firstOrNull { it.type.equals("Audio", ignoreCase = true) && it.isDefault }
            ?: streams.firstOrNull { it.type.equals("Audio", ignoreCase = true) }
        val srcSub = streams.firstOrNull { it.type.equals("Subtitle", ignoreCase = true) && it.isDefault }
            ?: streams.firstOrNull { it.type.equals("Subtitle", ignoreCase = true) }

        val playMethodLower = session.playState?.playMethod?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val isDirectPlayingNow = np != null && playMethodLower == "directplay"
        val isDirectStreamingNow = np != null && playMethodLower == "directstream"
        val ti = session.transcodingInfo

        val identity = buildIdentity(session, isLocalFishbowlHost, effectiveLocal, decoded, activeLanProbe, nowMs)
        val videoCodecs = buildVideoCapabilities(profile, effectiveLocal, userSpecs, observedCaps, activeLanProbe, baseline, srcVideo, isDirectPlayingNow, isDirectStreamingNow, ti)
        val audioPair = buildAudioCapabilities(profile, effectiveLocal, userSpecs, observedCaps, activeLanProbe, baseline, srcAudio, isDirectPlayingNow, isDirectStreamingNow, ti)
        val display = buildDisplayCapabilities(effectiveLocal, userSpecs, observedCaps, activeLanProbe, srcVideo, isDirectPlayingNow)
        val subtitles = buildSubtitleCapabilities(profile, userSpecs, observedCaps, baseline, srcSub, isDirectPlayingNow, ti)
        val containers = buildContainerCapabilities(profile, userSpecs, observedCaps, activeLanProbe, baseline, srcContainer, isDirectPlayingNow)
        val playback = buildPlaybackCompatibility(session, srcContainer, srcVideo, srcAudio, srcSub)

        val limitations = when {
            effectiveLocal != null ->
                "Local Android codecs, display modes, HDR flags, and output audio capabilities are detected directly from this device. Remote playback quirks remain subject to player configuration."
            baseline != null ->
                "Jellyfin does not return DeviceProfile in GET /Sessions. Baseline codec and container entries are labeled Inferred (${baseline.label}); live playback updates them to Reported. Panel HDR, colour gamut, Atmos, and HDMI passthrough stay Unknown unless observed or confirmed manually."
            profile != null && profile.hasAnyProfileData ->
                "Capabilities reflect Jellyfin's reported client profile plus active playback telemetry. Panel HDR, colour gamut, and bitstream passthrough remain Unknown unless reported or confirmed manually."
            else ->
                "Jellyfin did not expose a full client DeviceProfile for this session. Only reported session metadata, observed playback history, and any user-confirmed specs are shown; unverified hardware fields remain Unknown."
        }

        return DeviceCapabilityReport(
            identityKey = buildIdentityKey(session),
            clientVersion = session.applicationVersion ?: "Unknown",
            sessionId = session.id,
            generatedAtMs = nowMs,
            identity = identity,
            sourcesUsed = sourcesUsed,
            playableMediaTypes = session.playableMediaTypes,
            supportedCommandsCount = session.supportedCommands.size,
            supportsRemoteControl = session.supportsRemoteControl,
            supportsMediaControl = session.supportsMediaControl,
            maxStreamingBitrate = profile?.maxStreamingBitrate,
            videoCodecs = videoCodecs,
            audioCodecs = audioPair.first,
            audioSummary = audioPair.second,
            display = display,
            subtitles = subtitles,
            containers = containers,
            playbackCompatibility = playback,
            limitationsNote = limitations
        )
    }

    private fun buildIdentity(
        session: JellyfinApiClient.SessionInfo,
        isLocal: Boolean,
        local: LocalDeviceHardwareSnapshot?,
        decoded: DecodedClientInfo,
        lanProbe: LanDeviceProbeResult?,
        nowMs: Long
    ): DeviceIdentityInfo {
        val category = decoded.category ?: HomeJellyfinFormatter.inferDeviceType(session.client, session.deviceName)
        val combined = "${session.client} ${session.deviceName}".lowercase(Locale.ROOT)
        val manufacturer = when {
            local != null -> local.manufacturer
            lanProbe != null && lanProbe.manufacturer != "Unknown" -> lanProbe.manufacturer
            combined.contains("samsung") || combined.contains("tizen") -> "Samsung"
            combined.contains("lg") || combined.contains("webos") -> "LG"
            combined.contains("sony") || combined.contains("bravia") -> "Sony"
            combined.contains("xiaomi") || combined.contains("mitv") -> "Xiaomi"
            combined.contains("skyworth") -> "Skyworth"
            combined.contains("apple") || combined.contains("iphone") || combined.contains("ipad") || combined.contains("tvos") -> "Apple"
            combined.contains("nvidia") || combined.contains("shield") -> "NVIDIA"
            else -> "Unknown"
        }
        val osName = when {
            local != null -> "Android"
            lanProbe != null && lanProbe.os != "Unknown" -> lanProbe.os
            decoded.osName != null -> decoded.osName
            combined.contains("tizen") -> "Tizen"
            combined.contains("webos") -> "webOS"
            combined.contains("tvos") -> "tvOS"
            combined.contains("ios") || combined.contains("iphone") || combined.contains("ipad") -> "iOS"
            combined.contains("android") -> "Android"
            combined.contains("windows") -> "Windows"
            combined.contains("linux") -> "Linux"
            combined.contains("mac") || combined.contains("safari") -> "macOS"
            else -> "Unknown"
        }
        val model = local?.model ?: lanProbe?.model?.takeIf { it != "Unknown" } ?: "Unknown"
        val osVersion = local?.osVersion ?: decoded.osVersion ?: "Unknown"
        val connType = HomeJellyfinFormatter.inferConnectionType(session.remoteEndPoint) ?: "Unknown"
        val ip = HomeJellyfinFormatter.formatCleanIp(session.remoteEndPoint) ?: "Unknown"
        val status = if (session.nowPlaying != null) {
            if (session.playState?.isPaused == true) "Paused" else "Playing"
        } else if (session.isActive) {
            "Active (Idle)"
        } else {
            "Inactive"
        }
        val lastActivity = HomeJellyfinFormatter.formatRelativeActivity(session.lastActivityEpochMs, nowMs) ?: "Unknown"
        val playbackState = if (session.nowPlaying != null) {
            val pm = HomeJellyfinFormatter.formatPlayMethodLabel(session.playState?.playMethod) ?: "Unknown method"
            "${if (session.playState?.isPaused == true) "Paused" else "Playing"} ($pm)"
        } else {
            "Idle"
        }
        return DeviceIdentityInfo(
            deviceName = session.deviceName,
            manufacturer = manufacturer,
            model = model,
            category = category,
            osName = osName,
            osVersion = osVersion,
            clientName = session.client,
            clientVersion = session.applicationVersion ?: "Unknown",
            deviceId = session.deviceId.ifBlank { "Unknown" },
            userName = session.userName ?: "Unknown",
            connectionType = connType,
            ipAddress = ip,
            connectionStatus = status,
            lastActivityLabel = lastActivity,
            playbackState = playbackState,
            isLocalFishbowlHost = isLocal,
            decodedRuntime = decoded.runtime,
            decodedDeviceInfo = decoded.rawSummary
        )
    }

    private fun buildVideoCapabilities(
        profile: JellyfinApiClient.ClientProfileHints?,
        local: LocalDeviceHardwareSnapshot?,
        userSpecs: UserConfirmedDeviceSpecs?,
        observed: ObservedDeviceCapabilities?,
        lanProbe: LanDeviceProbeResult?,
        baseline: EngineBaseline?,
        srcVideo: JellyfinApiClient.MediaStreamInfo?,
        isDirectPlaying: Boolean,
        isDirectStreaming: Boolean,
        ti: JellyfinApiClient.TranscodingInfoDetails?
    ): List<VideoCodecCapability> {
        val srcKey = normalizeVideoCodec(srcVideo?.codec)
        val out = ArrayList<VideoCodecCapability>()
        for ((key, label) in VIDEO_CODEC_CATALOG) {
            val manual = userSpecs?.videoCodecs?.get(key)
            val hwProbe = local?.videoDecoders?.get(key)
            val lProbe = lanProbe?.videoCodecs?.get(key)
            val inProfile = profile?.directPlayVideoCodecs?.any { normalizeVideoCodec(it) == key } == true
            val obsStatus = observed?.videoCodecs?.get(key)
            val baseEntry = baseline?.video?.get(key)
            val isCurrentlyDirect = srcKey == key && (isDirectPlaying || (isDirectStreaming && ti?.isVideoDirect == true))
            val isCurrentlyTranscoded = srcKey == key && ti?.isVideoDirect == false

            val cap = when {
                isCurrentlyDirect -> VideoCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = CapabilityStatus.CURRENTLY_USED,
                    provenance = DataProvenance.REPORTED,
                    decodingMode = hwProbe?.let { if (it.isHardware) "Hardware" else "Software" } ?: "Unknown",
                    maxProfile = hwProbe?.maxProfileLabel ?: srcVideo?.profile ?: "Unknown",
                    maxBitDepth = hwProbe?.maxBitDepth?.let { "${it}-bit" } ?: srcVideo?.bitDepth?.let { "${it}-bit" } ?: "Unknown",
                    maxChroma = "Unknown",
                    maxResolution = formatProbeRes(hwProbe) ?: formatStreamRes(srcVideo),
                    maxFrameRate = hwProbe?.maxFrameRate?.let { "${it.toInt()} fps" } ?: HomeJellyfinFormatter.formatFrameRate(srcVideo?.frameRate) ?: "Unknown",
                    directPlay = if (isDirectPlaying) "Yes" else "Partial (Direct Stream)",
                    directStream = "Yes",
                    transcodeRequired = "No",
                    note = "Actively playing without video transcoding."
                )
                manual != null -> VideoCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = manual,
                    provenance = DataProvenance.USER_CONFIRMED,
                    maxResolution = userSpecs.maxResolution ?: "Unknown",
                    directPlay = if (manual == CapabilityStatus.SUPPORTED) "Confirmed" else if (manual == CapabilityStatus.UNSUPPORTED) "No" else "Unknown",
                    transcodeRequired = if (manual == CapabilityStatus.UNSUPPORTED) "Yes" else if (manual == CapabilityStatus.SUPPORTED) "No" else "Unknown"
                )
                hwProbe != null -> VideoCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = CapabilityStatus.SUPPORTED,
                    provenance = DataProvenance.DETECTED,
                    decodingMode = if (hwProbe.isHardware) "Hardware" else "Software",
                    maxProfile = hwProbe.maxProfileLabel ?: "Unknown",
                    maxBitDepth = hwProbe.maxBitDepth?.let { "${it}-bit" } ?: "Unknown",
                    maxChroma = "Unknown",
                    maxResolution = formatProbeRes(hwProbe) ?: "Unknown",
                    maxFrameRate = hwProbe.maxFrameRate?.let { "${it.toInt()} fps" } ?: "Unknown",
                    directPlay = "Supported (container dependent)",
                    directStream = "Supported",
                    transcodeRequired = "No (within limits)"
                )
                isCurrentlyTranscoded -> VideoCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = CapabilityStatus.UNSUPPORTED,
                    provenance = DataProvenance.REPORTED,
                    directPlay = "No (current stream transcoded)",
                    directStream = "No",
                    transcodeRequired = "Yes",
                    note = "Current playback is transcoding video from $label to ${ti?.videoCodec?.uppercase(Locale.ROOT) ?: "compatible format"}."
                )
                inProfile -> VideoCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = CapabilityStatus.SUPPORTED,
                    provenance = DataProvenance.REPORTED,
                    directPlay = "Reported",
                    directStream = "Reported",
                    transcodeRequired = "No",
                    note = "Listed in client's Jellyfin DirectPlayProfile."
                )
                obsStatus != null -> VideoCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = obsStatus,
                    provenance = DataProvenance.REPORTED,
                    directPlay = if (obsStatus == CapabilityStatus.SUPPORTED) "Observed Direct/Remux" else "No (observed transcode)",
                    directStream = if (obsStatus == CapabilityStatus.SUPPORTED) "Observed" else "No",
                    transcodeRequired = if (obsStatus == CapabilityStatus.UNSUPPORTED) "Yes" else "No",
                    note = "Observed during prior playback on this device (${observed.lastMediaSummary ?: "history"})."
                )
                lProbe != null -> VideoCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = lProbe,
                    provenance = DataProvenance.REPORTED,
                    directPlay = if (lProbe == CapabilityStatus.SUPPORTED) "Reported (DLNA / TV API)" else "No",
                    transcodeRequired = if (lProbe == CapabilityStatus.UNSUPPORTED) "Yes" else "No",
                    note = "Reported natively over LAN (${lanProbe.protocolSources.joinToString(", ")})."
                )
                baseEntry != null -> VideoCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = baseEntry.first,
                    provenance = DataProvenance.INFERRED,
                    directPlay = when (baseEntry.first) {
                        CapabilityStatus.SUPPORTED -> "Expected (container dependent)"
                        CapabilityStatus.PARTIAL -> "OS / Hardware dependent"
                        CapabilityStatus.UNSUPPORTED -> "No"
                        else -> "Unknown"
                    },
                    directStream = when (baseEntry.first) {
                        CapabilityStatus.SUPPORTED -> "Expected"
                        CapabilityStatus.PARTIAL -> "Conditional"
                        else -> "No"
                    },
                    transcodeRequired = when (baseEntry.first) {
                        CapabilityStatus.SUPPORTED -> "No (typical)"
                        CapabilityStatus.PARTIAL -> "Sometimes"
                        CapabilityStatus.UNSUPPORTED -> "Yes (typical)"
                        else -> "Unknown"
                    },
                    note = baseEntry.second
                )
                else -> VideoCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = CapabilityStatus.UNKNOWN,
                    provenance = DataProvenance.UNKNOWN,
                    note = "Not advertised by Jellyfin session; not assumed from container support."
                )
            }
            out.add(cap)
        }

        local?.otherVideoCodecs?.take(4)?.forEach { extra ->
            out.add(
                VideoCodecCapability(
                    codecKey = extra.lowercase(Locale.ROOT),
                    displayName = extra,
                    status = CapabilityStatus.SUPPORTED,
                    provenance = DataProvenance.DETECTED,
                    note = "Additional decoder reported by Android MediaCodecList."
                )
            )
        }
        return out
    }

    private fun buildAudioCapabilities(
        profile: JellyfinApiClient.ClientProfileHints?,
        local: LocalDeviceHardwareSnapshot?,
        userSpecs: UserConfirmedDeviceSpecs?,
        observed: ObservedDeviceCapabilities?,
        lanProbe: LanDeviceProbeResult?,
        baseline: EngineBaseline?,
        srcAudio: JellyfinApiClient.MediaStreamInfo?,
        isDirectPlaying: Boolean,
        isDirectStreaming: Boolean,
        ti: JellyfinApiClient.TranscodingInfoDetails?
    ): Pair<List<AudioCodecCapability>, AudioSummaryInfo> {
        val srcKey = normalizeAudioCodec(srcAudio?.codec)
        val isAtmosSource = srcAudio?.let {
            it.title.orEmpty().contains("atmos", ignoreCase = true) ||
                it.profile.orEmpty().contains("atmos", ignoreCase = true) ||
                it.displayTitle.orEmpty().contains("atmos", ignoreCase = true)
        } == true

        val list = ArrayList<AudioCodecCapability>()
        for ((key, label) in AUDIO_CODEC_CATALOG) {
            val manual = userSpecs?.audioCodecs?.get(key)
            val probe = local?.audioDecoders?.get(key)
            val hasPassthrough = local?.passthroughEncodings?.contains(key) == true
            val inProfile = profile?.directPlayAudioCodecs?.any { normalizeAudioCodec(it) == key } == true
            val obsStatus = observed?.audioCodecs?.get(key)
            val lProbe = lanProbe?.audioCodecs?.get(key)
            val baseEntry = baseline?.audio?.get(key)
            val isCurrentlyDirect = ((srcKey == key) || (key == "atmos" && isAtmosSource)) &&
                (isDirectPlaying || (isDirectStreaming && ti?.isAudioDirect == true))
            val isCurrentlyTranscoded = srcKey == key && ti?.isAudioDirect == false

            val cap = when {
                isCurrentlyDirect -> AudioCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = CapabilityStatus.CURRENTLY_USED,
                    provenance = DataProvenance.REPORTED,
                    decodingSupport = if (probe != null) "Detected" else "Direct Playback Active",
                    passthroughSupport = if (hasPassthrough) "Supported (AudioDeviceInfo)" else "Unknown",
                    maxChannels = srcAudio?.channels?.let { formatChannelLabel(it) } ?: "Unknown",
                    sampleRates = srcAudio?.sampleRate?.let { formatSampleRate(it) } ?: "Unknown",
                    transcodeRequired = "No"
                )
                manual != null -> AudioCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = manual,
                    provenance = DataProvenance.USER_CONFIRMED,
                    decodingSupport = if (manual == CapabilityStatus.SUPPORTED) "Confirmed" else manual.label,
                    passthroughSupport = userSpecs.passthroughSummary ?: "Unknown",
                    transcodeRequired = if (manual == CapabilityStatus.UNSUPPORTED) "Yes" else "Unknown"
                )
                key == "atmos" -> {
                    // Strict rule: never infer Atmos solely from E-AC3, TrueHD, or client engine!
                    if (hasPassthrough || probe != null) {
                        AudioCodecCapability(
                            codecKey = key,
                            displayName = label,
                            status = CapabilityStatus.SUPPORTED,
                            provenance = DataProvenance.DETECTED,
                            decodingSupport = if (probe != null) "Detected (JOC)" else "Unknown",
                            passthroughSupport = if (hasPassthrough) "Supported (ENCODING_E_AC3_JOC)" else "Unknown",
                            note = "Explicit Atmos/JOC support reported by device audio output."
                        )
                    } else if (lProbe != null) {
                        AudioCodecCapability(
                            codecKey = key,
                            displayName = label,
                            status = lProbe,
                            provenance = DataProvenance.REPORTED,
                            decodingSupport = "Reported via TV API",
                            note = "Explicit Atmos capability reported by TV device-info endpoint."
                        )
                    } else {
                        AudioCodecCapability(
                            codecKey = key,
                            displayName = label,
                            status = CapabilityStatus.UNKNOWN,
                            provenance = DataProvenance.UNKNOWN,
                            note = "Not claimed from E-AC3 or TrueHD alone; requires verified Atmos/JOC output."
                        )
                    }
                }
                probe != null || hasPassthrough -> AudioCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = CapabilityStatus.SUPPORTED,
                    provenance = DataProvenance.DETECTED,
                    decodingSupport = if (probe != null) (if (probe.isHardware) "Hardware Decoder" else "Software Decoder") else "No local decoder",
                    passthroughSupport = if (hasPassthrough) "Supported (AudioDeviceInfo)" else "Not reported",
                    maxChannels = probe?.maxChannels?.let { formatChannelLabel(it) } ?: "Unknown",
                    sampleRates = probe?.sampleRatesHz?.takeIf { it.isNotEmpty() }?.joinToString(", ") { formatSampleRate(it) } ?: "Unknown",
                    bitDepths = local?.supportedBitDepths?.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "Unknown",
                    transcodeRequired = "No"
                )
                isCurrentlyTranscoded -> AudioCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = CapabilityStatus.UNSUPPORTED,
                    provenance = DataProvenance.REPORTED,
                    decodingSupport = "Transcoded on server",
                    transcodeRequired = "Yes",
                    note = "Current playback is transcoding audio to ${ti?.audioCodec?.uppercase(Locale.ROOT) ?: "compatible codec"}."
                )
                inProfile -> AudioCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = CapabilityStatus.SUPPORTED,
                    provenance = DataProvenance.REPORTED,
                    decodingSupport = "Reported in DeviceProfile",
                    passthroughSupport = "Unknown",
                    transcodeRequired = "No"
                )
                obsStatus != null -> AudioCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = obsStatus,
                    provenance = DataProvenance.REPORTED,
                    decodingSupport = if (obsStatus == CapabilityStatus.SUPPORTED) "Observed Direct Copy" else "Observed Server Transcode",
                    passthroughSupport = "Unknown",
                    transcodeRequired = if (obsStatus == CapabilityStatus.UNSUPPORTED) "Yes" else "No",
                    note = "Observed during prior playback on this device (${observed.lastMediaSummary ?: "history"})."
                )
                lProbe != null -> AudioCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = lProbe,
                    provenance = DataProvenance.REPORTED,
                    decodingSupport = if (lProbe == CapabilityStatus.SUPPORTED) "Reported (DLNA / TV API)" else "No",
                    passthroughSupport = "Unknown",
                    transcodeRequired = if (lProbe == CapabilityStatus.UNSUPPORTED) "Yes" else "No",
                    note = "Reported natively over LAN (${lanProbe.protocolSources.joinToString(", ")})."
                )
                baseEntry != null -> AudioCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = baseEntry.first,
                    provenance = DataProvenance.INFERRED,
                    decodingSupport = when (baseEntry.first) {
                        CapabilityStatus.SUPPORTED -> "Expected (${baseline.label})"
                        CapabilityStatus.PARTIAL -> "OS / Hardware dependent"
                        CapabilityStatus.UNSUPPORTED -> "Not decoded natively"
                        else -> "Unknown"
                    },
                    passthroughSupport = "Unknown",
                    transcodeRequired = when (baseEntry.first) {
                        CapabilityStatus.SUPPORTED -> "No (typical)"
                        CapabilityStatus.PARTIAL -> "Sometimes"
                        CapabilityStatus.UNSUPPORTED -> "Yes (typical)"
                        else -> "Unknown"
                    },
                    note = baseEntry.second
                )
                else -> AudioCodecCapability(
                    codecKey = key,
                    displayName = label,
                    status = CapabilityStatus.UNKNOWN,
                    provenance = DataProvenance.UNKNOWN
                )
            }
            list.add(cap)
        }

        val maxCh = local?.maxOutputChannels ?: list.mapNotNull {
            when (it.maxChannels) {
                "7.1" -> 8
                "5.1" -> 6
                "2.0" -> 2
                else -> null
            }
        }.maxOrNull()

        val stereoStatus = when {
            maxCh != null && maxCh >= 2 -> CapabilityStatus.SUPPORTED
            baseline?.stereoSupported == true -> CapabilityStatus.SUPPORTED
            else -> CapabilityStatus.UNKNOWN
        }

        val summary = AudioSummaryInfo(
            stereo = stereoStatus,
            surround51 = if (maxCh != null && maxCh >= 6) CapabilityStatus.SUPPORTED else CapabilityStatus.UNKNOWN,
            surround71 = if (maxCh != null && maxCh >= 8) CapabilityStatus.SUPPORTED else CapabilityStatus.UNKNOWN,
            maxChannels = maxCh?.let { formatChannelLabel(it) } ?: "Unknown",
            passthroughSummary = userSpecs?.passthroughSummary
                ?: local?.passthroughEncodings?.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.uppercase(Locale.ROOT) }
                ?: "Unknown",
            sampleRates = local?.outputSampleRatesHz?.takeIf { it.isNotEmpty() }?.joinToString(", ") { formatSampleRate(it) } ?: "Unknown",
            bitDepths = local?.supportedBitDepths?.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "Unknown",
            provenance = when {
                userSpecs?.passthroughSummary != null -> DataProvenance.USER_CONFIRMED
                local != null -> DataProvenance.DETECTED
                baseline?.stereoSupported == true -> DataProvenance.INFERRED
                else -> DataProvenance.UNKNOWN
            }
        )
        return list to summary
    }

    private fun buildDisplayCapabilities(
        local: LocalDeviceHardwareSnapshot?,
        userSpecs: UserConfirmedDeviceSpecs?,
        observed: ObservedDeviceCapabilities?,
        lanProbe: LanDeviceProbeResult?,
        srcVideo: JellyfinApiClient.MediaStreamInfo?,
        isDirectPlaying: Boolean
    ): DisplayCapabilitiesInfo {
        val srcRange = "${srcVideo?.videoRangeType.orEmpty()} ${srcVideo?.videoRange.orEmpty()}".lowercase(Locale.ROOT)
        val hdrList = HDR_CATALOG.map { (key, label) ->
            val manual = userSpecs?.hdrFormats?.get(key)
            val obsStatus = observed?.hdrFormats?.get(key)
            val lanStatus = lanProbe?.hdrFormats?.get(key)
            val currentlyUsed = isDirectPlaying && srcVideo != null && when (key) {
                "hdr10plus" -> srcRange.contains("hdr10+") || srcRange.contains("hdr10plus")
                "hdr10" -> srcRange.contains("hdr10") && !srcRange.contains("plus") && !srcRange.contains("+")
                "dolbyvision" -> srcRange.contains("dovi") || srcRange.contains("dolby")
                "hlg" -> srcRange.contains("hlg")
                "sdr" -> srcRange.isBlank() || srcRange.contains("sdr")
                else -> false
            }
            val localFlag = when (key) {
                "hdr10" -> local?.hdr10Supported
                "hdr10plus" -> local?.hdr10PlusSupported
                "dolbyvision" -> local?.dolbyVisionSupported
                "hlg" -> local?.hlgSupported
                "sdr" -> if (local != null) true else null
                else -> null
            }
            when {
                currentlyUsed -> HdrFormatCapability(
                    formatKey = key,
                    displayName = label,
                    status = CapabilityStatus.CURRENTLY_USED,
                    provenance = DataProvenance.REPORTED,
                    profiles = if (key == "dolbyvision") srcVideo?.videoRangeType else null,
                    note = "Actively playing in this dynamic range."
                )
                manual != null -> HdrFormatCapability(key, label, manual, DataProvenance.USER_CONFIRMED)
                localFlag == true -> HdrFormatCapability(key, label, CapabilityStatus.SUPPORTED, DataProvenance.DETECTED)
                localFlag == false -> HdrFormatCapability(key, label, CapabilityStatus.UNSUPPORTED, DataProvenance.DETECTED)
                lanStatus != null -> HdrFormatCapability(key, label, lanStatus, DataProvenance.REPORTED, note = "Reported natively by TV API.")
                obsStatus != null -> HdrFormatCapability(key, label, obsStatus, DataProvenance.REPORTED, note = "Observed during prior Direct Play.")
                else -> HdrFormatCapability(key, label, CapabilityStatus.UNKNOWN, DataProvenance.UNKNOWN)
            }
        }

        val nativeRes = when {
            local?.nativeWidth != null && local.nativeHeight != null -> "${local.nativeWidth}x${local.nativeHeight}"
            lanProbe?.reportedResolution != null -> lanProbe.reportedResolution
            else -> "Unknown"
        }
        val maxRes = userSpecs?.maxResolution
            ?: when {
                local?.maxWidth != null && local.maxHeight != null -> "${local.maxWidth}x${local.maxHeight}"
                lanProbe?.reportedResolution != null -> lanProbe.reportedResolution
                else -> "Unknown"
            }
        val aspects = if (local?.nativeWidth != null && local.nativeHeight != null && local.nativeHeight > 0) {
            String.format(Locale.US, "%.2f:1", local.nativeWidth.toDouble() / local.nativeHeight.toDouble())
        } else "Unknown"
        val refresh = local?.refreshRatesHz?.takeIf { it.isNotEmpty() }?.joinToString(", ") { "${it} Hz" } ?: "Unknown"
        val maxFps = local?.maxFrameRate?.let { "${it} fps" } ?: "Unknown"
        val gamuts = if (local?.wideColorGamut == true) "Rec.709, DCI-P3 (Wide Gamut)" else if (local != null) "Rec.709 (standard gamut)" else "Unknown"
        val depth = when {
            local?.hdr10Supported == true || local?.dolbyVisionSupported == true -> "8-bit, 10-bit"
            local != null -> "8-bit (10-bit panel output Unknown)"
            else -> "Unknown"
        }

        return DisplayCapabilitiesInfo(
            nativeResolution = nativeRes,
            maxOutputResolution = maxRes,
            supportedResolutions = local?.supportedResolutions?.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: nativeRes,
            aspectRatios = aspects,
            refreshRates = refresh,
            maxFrameRate = maxFps,
            sdrStatus = if (local != null) CapabilityStatus.SUPPORTED else (userSpecs?.hdrFormats?.get("sdr") ?: observed?.hdrFormats?.get("sdr") ?: CapabilityStatus.UNKNOWN),
            hdrFormats = hdrList,
            colourDepths = depth,
            colourGamuts = gamuts,
            chromaFormats = "Unknown",
            toneMapping = "Unknown",
            provenance = when {
                local != null -> DataProvenance.DETECTED
                userSpecs?.maxResolution != null || userSpecs?.hdrFormats?.isNotEmpty() == true -> DataProvenance.USER_CONFIRMED
                lanProbe?.reportedResolution != null || lanProbe?.hdrFormats?.isNotEmpty() == true || observed?.hdrFormats?.isNotEmpty() == true -> DataProvenance.REPORTED
                else -> DataProvenance.UNKNOWN
            },
            note = when {
                local != null -> null
                lanProbe?.reportedResolution != null -> "Resolution reported natively via ${lanProbe.protocolSources.joinToString(", ")}; panel gamut and tone mapping stay Unknown."
                else -> "Panel resolution, HDR, gamut, and tone mapping stay Unknown unless exposed by a local HDMI/Cast display, Smart TV LAN API, or active playback."
            }
        )
    }

    private fun buildSubtitleCapabilities(
        profile: JellyfinApiClient.ClientProfileHints?,
        userSpecs: UserConfirmedDeviceSpecs?,
        observed: ObservedDeviceCapabilities?,
        baseline: EngineBaseline?,
        srcSub: JellyfinApiClient.MediaStreamInfo?,
        isDirectPlaying: Boolean,
        ti: JellyfinApiClient.TranscodingInfoDetails?
    ): List<SubtitleCapability> {
        val srcKey = normalizeSubtitleFormat(srcSub?.codec)
        val burnInReason = ti?.transcodeReasons?.any { it.contains("Subtitle", ignoreCase = true) } == true
        return SUBTITLE_CATALOG.map { (key, label) ->
            val manual = userSpecs?.subtitleFormats?.get(key)
            val obsStatus = observed?.subtitleFormats?.get(key)
            val baseEntry = baseline?.subtitles?.get(key)
            val dp = profile?.directPlaySubtitles?.any { normalizeSubtitleFormat(it) == key } == true
            val ext = profile?.externalSubtitleFormats?.any { normalizeSubtitleFormat(it) == key } == true
            val burn = profile?.burnInSubtitleFormats?.any { normalizeSubtitleFormat(it) == key } == true
            val isImage = key in setOf("pgs", "vobsub", "dvbsub", "image_based")
            val isCurrent = srcKey == key

            when {
                isCurrent && burnInReason -> SubtitleCapability(
                    formatKey = key,
                    displayName = label,
                    status = CapabilityStatus.PARTIAL,
                    provenance = DataProvenance.REPORTED,
                    renderingMethod = "Server-side burn-in",
                    directPlay = "No",
                    transcodeRequirement = "Yes (video transcode for burn-in)",
                    note = "Active session reports subtitle-triggered transcoding."
                )
                isCurrent && isDirectPlaying -> SubtitleCapability(
                    formatKey = key,
                    displayName = label,
                    status = CapabilityStatus.CURRENTLY_USED,
                    provenance = DataProvenance.REPORTED,
                    renderingMethod = "Client-side rendering",
                    directPlay = "Yes",
                    forcedSupport = if (srcSub?.isForced == true) "Active (Forced)" else "Unknown",
                    transcodeRequirement = "No"
                )
                manual != null -> SubtitleCapability(
                    formatKey = key,
                    displayName = label,
                    status = manual,
                    provenance = DataProvenance.USER_CONFIRMED,
                    directPlay = if (manual == CapabilityStatus.SUPPORTED) "Confirmed" else manual.label
                )
                dp || ext -> SubtitleCapability(
                    formatKey = key,
                    displayName = label,
                    status = CapabilityStatus.SUPPORTED,
                    provenance = DataProvenance.REPORTED,
                    renderingMethod = "Client-side (${if (dp) "Embedded" else "External"})",
                    directPlay = "Yes",
                    stylingSupport = if (key == "ass") "Client-dependent" else "Basic",
                    transcodeRequirement = "No"
                )
                burn -> SubtitleCapability(
                    formatKey = key,
                    displayName = label,
                    status = CapabilityStatus.PARTIAL,
                    provenance = DataProvenance.REPORTED,
                    renderingMethod = "Server-side burn-in",
                    directPlay = "No",
                    transcodeRequirement = "Yes (burn-in required)"
                )
                obsStatus != null -> SubtitleCapability(
                    formatKey = key,
                    displayName = label,
                    status = obsStatus,
                    provenance = DataProvenance.REPORTED,
                    renderingMethod = if (obsStatus == CapabilityStatus.SUPPORTED) "Client-side (observed)" else "Server-side burn-in (observed)",
                    directPlay = if (obsStatus == CapabilityStatus.SUPPORTED) "Yes" else "No",
                    transcodeRequirement = if (obsStatus == CapabilityStatus.SUPPORTED) "No" else "Yes (burn-in)",
                    note = "Observed during prior playback on this device."
                )
                baseEntry != null -> SubtitleCapability(
                    formatKey = key,
                    displayName = label,
                    status = baseEntry.first,
                    provenance = DataProvenance.INFERRED,
                    renderingMethod = baseEntry.second,
                    directPlay = if (baseEntry.first == CapabilityStatus.SUPPORTED) "Expected" else if (baseEntry.first == CapabilityStatus.PARTIAL) "Conditional" else "No",
                    stylingSupport = if (key == "ass") "libass / JASSUB" else if (isImage) "Bitmap" else "Basic",
                    transcodeRequirement = if (baseEntry.first == CapabilityStatus.SUPPORTED) "No (typical)" else "Burn-in fallback",
                    note = baseEntry.third
                )
                else -> SubtitleCapability(
                    formatKey = key,
                    displayName = label,
                    status = CapabilityStatus.UNKNOWN,
                    provenance = DataProvenance.UNKNOWN,
                    renderingMethod = if (isImage) "Image-based (burn-in if client lacks parser)" else "Unknown"
                )
            }
        }
    }

    private fun buildContainerCapabilities(
        profile: JellyfinApiClient.ClientProfileHints?,
        userSpecs: UserConfirmedDeviceSpecs?,
        observed: ObservedDeviceCapabilities?,
        lanProbe: LanDeviceProbeResult?,
        baseline: EngineBaseline?,
        srcContainer: String?,
        isDirectPlaying: Boolean
    ): List<ContainerCapability> {
        return CONTAINER_CATALOG.map { (key, label) ->
            val manual = userSpecs?.containers?.get(key)
            val obsStatus = observed?.containers?.get(key)
            val lProbe = lanProbe?.containers?.get(key)
            val baseEntry = baseline?.containers?.get(key)
            val isCurr = srcContainer == key && isDirectPlaying
            val inDp = profile?.directPlayContainers?.any { normalizeContainer(it) == key } == true
            val inTc = profile?.transcodingContainers?.any { normalizeContainer(it) == key } == true
            when {
                isCurr -> ContainerCapability(key, label, CapabilityStatus.CURRENTLY_USED, DataProvenance.REPORTED, "Actively Direct Playing.")
                manual != null -> ContainerCapability(key, label, manual, DataProvenance.USER_CONFIRMED)
                inDp -> ContainerCapability(key, label, CapabilityStatus.SUPPORTED, DataProvenance.REPORTED, "Direct play container listed in DeviceProfile.")
                inTc -> ContainerCapability(key, label, CapabilityStatus.PARTIAL, DataProvenance.REPORTED, "Supported via transcoding/remux target.")
                obsStatus != null -> ContainerCapability(
                    key, label, obsStatus, DataProvenance.REPORTED,
                    if (obsStatus == CapabilityStatus.SUPPORTED) "Observed Direct Play." else "Observed remuxed/partial during prior playback."
                )
                lProbe != null -> ContainerCapability(
                    key, label, lProbe, DataProvenance.REPORTED,
                    "Reported natively over LAN (${lanProbe.protocolSources.joinToString(", ")})."
                )
                baseEntry != null -> ContainerCapability(key, label, baseEntry.first, DataProvenance.INFERRED, baseEntry.second)
                else -> ContainerCapability(key, label, CapabilityStatus.UNKNOWN, DataProvenance.UNKNOWN)
            }
        }
    }

    private fun buildPlaybackCompatibility(
        session: JellyfinApiClient.SessionInfo,
        srcContainer: String?,
        srcVideo: JellyfinApiClient.MediaStreamInfo?,
        srcAudio: JellyfinApiClient.MediaStreamInfo?,
        srcSub: JellyfinApiClient.MediaStreamInfo?
    ): PlaybackCompatibilityReport {
        val np = session.nowPlaying ?: return PlaybackCompatibilityReport(hasActivePlayback = false)
        val ti = session.transcodingInfo
        val pmRaw = session.playState?.playMethod?.trim().orEmpty()
        val pmLower = pmRaw.lowercase(Locale.ROOT)
        val pmLabel = HomeJellyfinFormatter.formatPlayMethodLabel(pmRaw) ?: "Unknown"

        val humanReasons = ti?.transcodeReasons.orEmpty().map { explainTranscodeReason(it) }
        val videoAction: String
        val audioAction: String
        val subtitleAction: String
        val verdictLabel: String
        val verdictStatus: CapabilityStatus
        val explanation: String

        if (ti != null) {
            val vDirect = ti.isVideoDirect == true
            val aDirect = ti.isAudioDirect == true
            val subBurn = ti.transcodeReasons.any { it.contains("Subtitle", ignoreCase = true) }
            videoAction = when {
                subBurn && !vDirect -> "Transcode (Subtitle Burn-in)"
                vDirect -> "Direct Copy"
                ti.isVideoDirect == false -> "Transcode -> ${ti.videoCodec?.uppercase(Locale.ROOT) ?: "Compatible Codec"}"
                else -> "Transcode"
            }
            audioAction = when {
                aDirect -> "Direct Copy"
                ti.isAudioDirect == false -> "Transcode -> ${ti.audioCodec?.uppercase(Locale.ROOT) ?: "Compatible Codec"}"
                else -> "Transcode"
            }
            subtitleAction = if (subBurn) "Server-side burn-in" else if (srcSub != null) "Client-side / Unknown" else "None active"
            verdictLabel = when {
                subBurn -> "Subtitle Burn-in"
                !vDirect && !aDirect -> "Video & Audio Transcoding"
                !vDirect -> "Video Transcoding"
                !aDirect -> "Audio Transcoding"
                else -> "Direct Stream / Remux"
            }
            verdictStatus = CapabilityStatus.PARTIAL
            explanation = if (humanReasons.isNotEmpty()) {
                "Authoritative Jellyfin TranscodingInfo: ${humanReasons.joinToString("; ")}."
            } else {
                "Jellyfin reports active server transcoding ($videoAction, $audioAction)."
            }
        } else {
            when (pmLower) {
                "directplay" -> {
                    videoAction = "Direct Play"
                    audioAction = "Direct Play"
                    subtitleAction = if (srcSub != null) "Client-side" else "None"
                    verdictLabel = "Direct Play"
                    verdictStatus = CapabilityStatus.SUPPORTED
                    explanation = "Client is playing the original file directly with zero server transcoding."
                }
                "directstream" -> {
                    videoAction = "Direct Copy (Remux)"
                    audioAction = "Direct Copy (Remux)"
                    subtitleAction = if (srcSub != null) "Client-side / Unknown" else "None"
                    verdictLabel = "Direct Stream"
                    verdictStatus = CapabilityStatus.SUPPORTED
                    explanation = "Media streams are copied without re-encoding inside a compatible streaming container."
                }
                "transcode" -> {
                    videoAction = "Transcoding"
                    audioAction = "Transcoding"
                    subtitleAction = "Unknown"
                    verdictLabel = "Transcoding"
                    verdictStatus = CapabilityStatus.PARTIAL
                    explanation = "Jellyfin reports Transcode play method, but detailed TranscodingInfo was not provided."
                }
                else -> {
                    videoAction = "Unknown"
                    audioAction = "Unknown"
                    subtitleAction = "Unknown"
                    verdictLabel = "Unknown / Insufficient Data"
                    verdictStatus = CapabilityStatus.UNKNOWN
                    explanation = "Insufficient playback method telemetry exposed by Jellyfin for this item."
                }
            }
        }

        val srcHdr = srcVideo?.let {
            it.videoRangeType?.takeIf { r -> r.isNotBlank() } ?: it.videoRange?.takeIf { r -> r.isNotBlank() }
        } ?: "Unknown"

        return PlaybackCompatibilityReport(
            hasActivePlayback = true,
            mediaTitle = HomeJellyfinFormatter.formatNowPlayingTitle(np),
            sourceContainer = srcContainer?.uppercase(Locale.ROOT) ?: np.container?.uppercase(Locale.ROOT) ?: "Unknown",
            sourceVideoCodec = srcVideo?.let { HomeJellyfinFormatter.formatVideoCodecSummary(it) } ?: "Unknown",
            sourceResolution = srcVideo?.let { HomeJellyfinFormatter.formatResolutionQuality(it.width, it.height) } ?: "Unknown",
            sourceFrameRate = srcVideo?.let { HomeJellyfinFormatter.formatFrameRate(it.frameRate) } ?: "Unknown",
            sourceBitDepth = srcVideo?.bitDepth?.let { "${it}-bit" } ?: "Unknown",
            sourceHdrFormat = srcHdr,
            sourceAudioCodec = srcAudio?.codec?.uppercase(Locale.ROOT) ?: "Unknown",
            sourceAudioChannels = srcAudio?.channels?.let { formatChannelLabel(it) } ?: srcAudio?.channelLayout ?: "Unknown",
            sourceSubtitleFormat = srcSub?.codec?.uppercase(Locale.ROOT) ?: "None",
            verdictLabel = verdictLabel,
            verdictStatus = verdictStatus,
            playMethod = pmLabel,
            videoAction = videoAction,
            audioAction = audioAction,
            subtitleAction = subtitleAction,
            hardwareAccel = ti?.hardwareAccelerationType,
            transcodeReasons = humanReasons,
            explanation = explanation,
            authoritativeFromJellyfin = ti != null || pmLower in setOf("directplay", "directstream", "transcode"),
            provenance = if (ti != null || pmLower.isNotEmpty()) DataProvenance.REPORTED else DataProvenance.UNKNOWN
        )
    }

    @JvmStatic
    fun explainTranscodeReason(reason: String): String {
        val clean = reason.trim()
        return when (clean) {
            "ContainerNotSupported" -> "Container format not supported by client"
            "VideoCodecNotSupported" -> "Video codec unsupported by client"
            "AudioCodecNotSupported" -> "Audio format unsupported by client"
            "SubtitleCodecNotSupported" -> "Subtitle format requires server-side burn-in"
            "ContainerBitrateExceedsLimit", "VideoBitrateNotSupported", "AudioBitrateNotSupported" ->
                "Bitrate exceeds client streaming limit"
            "VideoResolutionNotSupported" -> "Video resolution exceeds client limit"
            "VideoFramerateNotSupported" -> "Frame rate exceeds client limit"
            "VideoRangeTypeNotSupported", "VideoRangeNotSupported" -> "HDR or dynamic range conversion required"
            "VideoBitDepthNotSupported" -> "Video bit depth unsupported by client"
            "VideoProfileNotSupported", "VideoLevelNotSupported" -> "Video codec profile or level unsupported"
            "AudioChannelsNotSupported" -> "Audio channel count unsupported by client"
            "AudioSampleRateNotSupported" -> "Audio sample rate unsupported by client"
            "AudioBitDepthNotSupported" -> "Audio bit depth unsupported by client"
            "DirectPlayError" -> "Direct Play failed; server switched to transcoding"
            "AnamorphicVideoNotSupported" -> "Anamorphic video not supported"
            "InterlacedVideoNotSupported" -> "Interlaced video not supported"
            else -> clean.replace(Regex("([a-z])([A-Z])"), "$1 $2")
        }
    }

    @JvmStatic
    fun decodeBase64DeviceId(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.length < 16) return null
        if (text.matches(Regex("^[0-9a-fA-F\\-]+$"))) return null
        return try {
            val decodedBytes = Base64.decode(text, Base64.DEFAULT)
            val decoded = String(decodedBytes, StandardCharsets.UTF_8).trim()
            if (decoded.isEmpty()) return null
            val clean = decoded.substringBefore('|').trim()
            if (clean.length < 6) return null
            val printable = clean.count { it.code in 32..126 }
            if (printable < (clean.length * 0.90)) return null
            clean
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseDecodedClientInfo(session: JellyfinApiClient.SessionInfo): DecodedClientInfo {
        val decoded = decodeBase64DeviceId(session.deviceId)
        val combined = "${session.client} ${session.deviceName} ${decoded.orEmpty()}".lowercase(Locale.ROOT)
        var osName: String? = null
        var osVersion: String? = null
        var runtime: String? = null
        var category: String? = null

        if (decoded != null) {
            val ntMatch = Regex("Windows NT ([0-9.]+)").find(decoded)
            val winArch = if (decoded.contains("Win64") || decoded.contains("x86_64") || decoded.contains("x64")) "x64" else if (decoded.contains("WOW64")) "x86/x64" else null
            when {
                ntMatch != null -> {
                    osName = "Windows"
                    val ntVer = ntMatch.groupValues[1]
                    val friendly = if (ntVer == "10.0") "10/11 (NT 10.0)" else "NT $ntVer"
                    osVersion = if (winArch != null) "$friendly, $winArch" else friendly
                }
                decoded.contains("windows-x86_64", ignoreCase = true) -> {
                    osName = "Windows"
                    val winNum = Regex("windows-x86_64\\s+([0-9.]+)", RegexOption.IGNORE_CASE).find(decoded)?.groupValues?.getOrNull(1)
                    osVersion = if (winNum != null) "$winNum (x86_64)" else "x86_64"
                }
                decoded.contains("Android", ignoreCase = true) -> {
                    osName = "Android"
                    osVersion = Regex("Android\\s+([0-9.]+)").find(decoded)?.groupValues?.getOrNull(1)
                }
                decoded.contains("Mac OS X", ignoreCase = true) -> {
                    osName = "macOS"
                    osVersion = Regex("Mac OS X\\s+([0-9_]+)").find(decoded)?.groupValues?.getOrNull(1)?.replace('_', '.')
                }
                decoded.contains("CrOS", ignoreCase = true) -> osName = "ChromeOS"
                decoded.contains("Linux", ignoreCase = true) -> osName = "Linux"
            }

            val edgeMatch = Regex("Edg/([0-9.]+)").find(decoded)
            val chromeMatch = Regex("Chrome/([0-9.]+)").find(decoded)
            val firefoxMatch = Regex("Firefox/([0-9.]+)").find(decoded)
            val jmpMatch = Regex("JellyfinMediaPlayer\\s+([0-9.]+)").find(decoded)
            val safariVer = Regex("Version/([0-9.]+).*Safari/").find(decoded)
            runtime = when {
                jmpMatch != null -> "Jellyfin Media Player ${jmpMatch.groupValues[1]}"
                edgeMatch != null -> "Microsoft Edge ${edgeMatch.groupValues[1]}"
                chromeMatch != null -> "Chrome ${chromeMatch.groupValues[1]}"
                firefoxMatch != null -> "Firefox ${firefoxMatch.groupValues[1]}"
                safariVer != null -> "Safari ${safariVer.groupValues[1]}"
                else -> null
            }
            category = when {
                jmpMatch != null -> "Desktop Player"
                (edgeMatch != null || chromeMatch != null || firefoxMatch != null || safariVer != null) ->
                    if (osName == "Android") "Mobile Browser" else "Web Browser (Desktop)"
                else -> null
            }
        }

        // Strict engine-key matching: never assign speculative baselines to smart TVs or unknown apps.
        val engineKey = when {
            combined.contains("jellyfin media player") || combined.contains("jellyfinmediaplayer") ||
                combined.contains("mpv") || combined.contains("kodi") || combined.contains("infuse") -> "mpv_desktop"
            combined.contains("tizen") || combined.contains("webos") || combined.contains("smart tv") ||
                combined.contains("litefin") || combined.contains("moonfin") || combined.contains("android tv") -> null
            combined.contains("firefox") -> "firefox"
            combined.contains("safari") && !combined.contains("chrome") && !combined.contains("edg/") -> "safari"
            combined.contains("chrome") || combined.contains("edg/") || combined.contains("edge") ||
                combined.contains("chromium") || combined.contains("brave") || combined.contains("opera") -> "chromium"
            else -> null
        }

        return DecodedClientInfo(
            osName = osName,
            osVersion = osVersion,
            runtime = runtime,
            category = category,
            engineKey = engineKey,
            rawSummary = decoded
        )
    }

    private fun resolveEngineBaseline(engineKey: String?): EngineBaseline? = when (engineKey) {
        "chromium" -> EngineBaseline(
            label = "Chromium / Chrome Baseline",
            video = mapOf(
                "h264" to (CapabilityStatus.SUPPORTED to "Standard HTML5/MSE video decoding in Chrome/Edge."),
                "vp8" to (CapabilityStatus.SUPPORTED to "Built-in Chromium software/hardware decoder."),
                "vp9" to (CapabilityStatus.SUPPORTED to "Built-in Chromium VP9 decoder."),
                "av1" to (CapabilityStatus.SUPPORTED to "Built-in dav1d software/hardware AV1 decoder in modern Chromium."),
                "hevc" to (CapabilityStatus.PARTIAL to "OS and GPU hardware decoder dependent; Jellyfin may transcode if unsupported."),
                "mpeg2" to (CapabilityStatus.UNSUPPORTED to "Not natively decoded in Chromium HTML5 video."),
                "mpeg4" to (CapabilityStatus.UNSUPPORTED to "Not natively decoded in Chromium HTML5 video."),
                "vc1" to (CapabilityStatus.UNSUPPORTED to "Not natively decoded in Chromium HTML5 video.")
            ),
            audio = mapOf(
                "aac" to (CapabilityStatus.SUPPORTED to "Standard HTML5 AAC audio decoding."),
                "mp3" to (CapabilityStatus.SUPPORTED to "Standard HTML5 MP3 audio decoding."),
                "flac" to (CapabilityStatus.SUPPORTED to "Native Chromium FLAC decoding."),
                "opus" to (CapabilityStatus.SUPPORTED to "Native Chromium Opus decoding."),
                "vorbis" to (CapabilityStatus.SUPPORTED to "Native Chromium Vorbis decoding."),
                "pcm" to (CapabilityStatus.SUPPORTED to "Native WebAudio/PCM playback."),
                "alac" to (CapabilityStatus.UNSUPPORTED to "Not decoded natively in Chrome/Edge."),
                "ac3" to (CapabilityStatus.UNSUPPORTED to "Typically transcoded to AAC by Jellyfin Web in Chrome."),
                "eac3" to (CapabilityStatus.PARTIAL to "Browser/OS dependent; Chrome typically transcodes to AAC unless OS decoder active."),
                "truehd" to (CapabilityStatus.UNSUPPORTED to "Not decoded natively in web browsers."),
                "dts" to (CapabilityStatus.UNSUPPORTED to "Not decoded natively in web browsers."),
                "dts-hd" to (CapabilityStatus.UNSUPPORTED to "Not decoded natively in web browsers."),
                "dts-x" to (CapabilityStatus.UNSUPPORTED to "Not decoded natively in web browsers.")
            ),
            subtitles = mapOf(
                "srt" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "Rendered directly by Jellyfin Web without burn-in."),
                "webvtt" to Triple(CapabilityStatus.SUPPORTED, "Client-side native track", "Native HTML5 WebVTT rendering."),
                "ass" to Triple(CapabilityStatus.PARTIAL, "Client-side WASM (JASSUB) / burn-in fallback", "Client rendering depends on Jellyfin Web libass-wasm setting."),
                "pgs" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Image subtitle burn-in typically triggered in browser playback."),
                "vobsub" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Image subtitle burn-in typically triggered in browser playback."),
                "dvbsub" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Image subtitle burn-in typically triggered in browser playback."),
                "embedded_text" to Triple(CapabilityStatus.SUPPORTED, "Client-side extraction", "Text tracks extracted by Jellyfin and rendered client-side."),
                "external" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "External SRT/VTT loaded directly by browser."),
                "image_based" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Bitmap subtitles usually require transcode burn-in in browsers.")
            ),
            containers = mapOf(
                "mp4" to (CapabilityStatus.SUPPORTED to "Primary native browser container."),
                "webm" to (CapabilityStatus.SUPPORTED to "Primary native Chromium container."),
                "mov" to (CapabilityStatus.PARTIAL to "H.264/AAC subset only; other codecs remux."),
                "mkv" to (CapabilityStatus.PARTIAL to "Often remuxed to fMP4/HLS by Jellyfin Web when streams require HLS delivery."),
                "avi" to (CapabilityStatus.UNSUPPORTED to "Not natively supported in web browsers."),
                "mpegts" to (CapabilityStatus.PARTIAL to "Delivered via HLS.js transmuxing.")
            ),
            stereoSupported = true
        )
        "firefox" -> EngineBaseline(
            label = "Firefox Browser Baseline",
            video = mapOf(
                "h264" to (CapabilityStatus.SUPPORTED to "Standard HTML5/OS H.264 decoder."),
                "vp8" to (CapabilityStatus.SUPPORTED to "Built-in VP8 decoder."),
                "vp9" to (CapabilityStatus.SUPPORTED to "Built-in VP9 decoder."),
                "av1" to (CapabilityStatus.SUPPORTED to "Built-in dav1d AV1 decoder."),
                "hevc" to (CapabilityStatus.PARTIAL to "OS/hardware dependent in recent Firefox builds."),
                "mpeg2" to (CapabilityStatus.UNSUPPORTED to "Not supported in Firefox."),
                "mpeg4" to (CapabilityStatus.UNSUPPORTED to "Not supported in Firefox."),
                "vc1" to (CapabilityStatus.UNSUPPORTED to "Not supported in Firefox.")
            ),
            audio = mapOf(
                "aac" to (CapabilityStatus.SUPPORTED to "Standard HTML5 AAC audio."),
                "mp3" to (CapabilityStatus.SUPPORTED to "Standard HTML5 MP3 audio."),
                "flac" to (CapabilityStatus.SUPPORTED to "Native FLAC decoding."),
                "opus" to (CapabilityStatus.SUPPORTED to "Native Opus decoding."),
                "vorbis" to (CapabilityStatus.SUPPORTED to "Native Vorbis decoding."),
                "pcm" to (CapabilityStatus.SUPPORTED to "Native PCM/WebAudio."),
                "alac" to (CapabilityStatus.UNSUPPORTED to "Not supported natively in Firefox."),
                "ac3" to (CapabilityStatus.UNSUPPORTED to "Not supported natively in Firefox."),
                "eac3" to (CapabilityStatus.UNSUPPORTED to "Not supported natively in Firefox."),
                "truehd" to (CapabilityStatus.UNSUPPORTED to "Not supported natively in Firefox."),
                "dts" to (CapabilityStatus.UNSUPPORTED to "Not supported natively in Firefox."),
                "dts-hd" to (CapabilityStatus.UNSUPPORTED to "Not supported natively in Firefox."),
                "dts-x" to (CapabilityStatus.UNSUPPORTED to "Not supported natively in Firefox.")
            ),
            subtitles = mapOf(
                "srt" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "Rendered directly by Jellyfin Web."),
                "webvtt" to Triple(CapabilityStatus.SUPPORTED, "Client-side native track", "Native HTML5 WebVTT rendering."),
                "ass" to Triple(CapabilityStatus.PARTIAL, "Client-side WASM / burn-in fallback", "Depends on Jellyfin Web setting."),
                "pgs" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Image subtitles usually require burn-in."),
                "vobsub" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Image subtitles usually require burn-in."),
                "dvbsub" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Image subtitles usually require burn-in."),
                "embedded_text" to Triple(CapabilityStatus.SUPPORTED, "Client-side extraction", "Text subtitles extracted cleanly."),
                "external" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "External SRT/VTT supported."),
                "image_based" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Bitmap subtitles typically burned in.")
            ),
            containers = mapOf(
                "mp4" to (CapabilityStatus.SUPPORTED to "Primary native browser container."),
                "webm" to (CapabilityStatus.SUPPORTED to "Primary native browser container."),
                "mov" to (CapabilityStatus.PARTIAL to "Limited codec subset."),
                "mkv" to (CapabilityStatus.UNSUPPORTED to "Typically remuxed to fMP4/HLS by Jellyfin Web."),
                "avi" to (CapabilityStatus.UNSUPPORTED to "Not supported natively in Firefox."),
                "mpegts" to (CapabilityStatus.PARTIAL to "Delivered via HLS.js.")
            ),
            stereoSupported = true
        )
        "safari" -> EngineBaseline(
            label = "Safari Browser Baseline",
            video = mapOf(
                "h264" to (CapabilityStatus.SUPPORTED to "Native Apple H.264 decoding."),
                "hevc" to (CapabilityStatus.SUPPORTED to "Native Apple HEVC decoding."),
                "vp9" to (CapabilityStatus.SUPPORTED to "Supported in modern Safari."),
                "av1" to (CapabilityStatus.PARTIAL to "Hardware dependent on newer Apple silicon."),
                "vp8" to (CapabilityStatus.PARTIAL to "WebRTC/limited container support."),
                "mpeg2" to (CapabilityStatus.UNSUPPORTED to "Not natively supported in Safari HTML5."),
                "mpeg4" to (CapabilityStatus.UNSUPPORTED to "Not natively supported in Safari HTML5."),
                "vc1" to (CapabilityStatus.UNSUPPORTED to "Not natively supported in Safari HTML5.")
            ),
            audio = mapOf(
                "aac" to (CapabilityStatus.SUPPORTED to "Native Apple AAC decoding."),
                "mp3" to (CapabilityStatus.SUPPORTED to "Native Apple MP3 decoding."),
                "flac" to (CapabilityStatus.SUPPORTED to "Native FLAC decoding."),
                "alac" to (CapabilityStatus.SUPPORTED to "Native Apple Lossless decoding."),
                "opus" to (CapabilityStatus.SUPPORTED to "Supported in modern Safari."),
                "pcm" to (CapabilityStatus.SUPPORTED to "Native PCM playback."),
                "ac3" to (CapabilityStatus.SUPPORTED to "Native Apple AC3 decoding."),
                "eac3" to (CapabilityStatus.PARTIAL to "Hardware/OS version dependent."),
                "truehd" to (CapabilityStatus.UNSUPPORTED to "Not decoded natively in Safari."),
                "dts" to (CapabilityStatus.UNSUPPORTED to "Not decoded natively in Safari."),
                "dts-hd" to (CapabilityStatus.UNSUPPORTED to "Not decoded natively in Safari."),
                "dts-x" to (CapabilityStatus.UNSUPPORTED to "Not decoded natively in Safari.")
            ),
            subtitles = mapOf(
                "srt" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "Rendered directly by Jellyfin Web."),
                "webvtt" to Triple(CapabilityStatus.SUPPORTED, "Client-side native track", "Native HLS/WebVTT rendering."),
                "ass" to Triple(CapabilityStatus.PARTIAL, "Client-side WASM / burn-in fallback", "Depends on Jellyfin Web setting."),
                "pgs" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Image subtitles typically require burn-in."),
                "vobsub" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Image subtitles typically require burn-in."),
                "dvbsub" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Image subtitles typically require burn-in."),
                "embedded_text" to Triple(CapabilityStatus.SUPPORTED, "Client-side extraction", "Text tracks extracted cleanly."),
                "external" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "External SRT/VTT supported."),
                "image_based" to Triple(CapabilityStatus.PARTIAL, "Server-side burn-in (typical)", "Bitmap subtitles typically burned in.")
            ),
            containers = mapOf(
                "mp4" to (CapabilityStatus.SUPPORTED to "Native Safari container."),
                "mov" to (CapabilityStatus.SUPPORTED to "Native QuickTime container."),
                "mpegts" to (CapabilityStatus.SUPPORTED to "Native Apple HLS transport."),
                "webm" to (CapabilityStatus.PARTIAL to "Limited codec support in Safari."),
                "mkv" to (CapabilityStatus.UNSUPPORTED to "Typically remuxed to HLS/fMP4."),
                "avi" to (CapabilityStatus.UNSUPPORTED to "Not natively supported in Safari.")
            ),
            stereoSupported = true
        )
        "mpv_desktop" -> EngineBaseline(
            label = "libmpv / FFmpeg Desktop Player Baseline",
            video = mapOf(
                "h264" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv (HW/SW depends on local GPU)."),
                "hevc" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv (HW/SW depends on local GPU)."),
                "av1" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv (HW/SW depends on local GPU)."),
                "vp8" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv."),
                "vp9" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv."),
                "mpeg2" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv."),
                "mpeg4" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv."),
                "vc1" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv.")
            ),
            audio = mapOf(
                "aac" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv."),
                "mp3" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv."),
                "flac" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv."),
                "alac" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv."),
                "opus" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv."),
                "vorbis" to (CapabilityStatus.SUPPORTED to "Decoded by bundled FFmpeg/libmpv."),
                "pcm" to (CapabilityStatus.SUPPORTED to "Direct PCM output."),
                "ac3" to (CapabilityStatus.SUPPORTED to "Software decode built in (passthrough depends on OS/HDMI)."),
                "eac3" to (CapabilityStatus.SUPPORTED to "Software decode built in (passthrough depends on OS/HDMI)."),
                "truehd" to (CapabilityStatus.SUPPORTED to "Software decode built in (Atmos metadata & passthrough Unknown)."),
                "dts" to (CapabilityStatus.SUPPORTED to "Software decode built in (passthrough depends on OS/HDMI)."),
                "dts-hd" to (CapabilityStatus.SUPPORTED to "Software decode built in (passthrough depends on OS/HDMI).")
            ),
            subtitles = mapOf(
                "srt" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "Native libmpv subtitle rendering."),
                "ass" to Triple(CapabilityStatus.SUPPORTED, "Client-side libass", "Full styled ASS/SSA rendering via libass."),
                "webvtt" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "Native libmpv subtitle rendering."),
                "pgs" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "Direct PGS bitmap rendering (no burn-in)."),
                "vobsub" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "Direct VobSub bitmap rendering (no burn-in)."),
                "dvbsub" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "Direct DVBSub rendering."),
                "embedded_text" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "Direct embedded text playback."),
                "external" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "External subtitles loaded directly."),
                "image_based" to Triple(CapabilityStatus.SUPPORTED, "Client-side rendering", "Image subtitles rendered locally without burn-in.")
            ),
            containers = mapOf(
                "mkv" to (CapabilityStatus.SUPPORTED to "Native libmpv/FFmpeg demuxing."),
                "mp4" to (CapabilityStatus.SUPPORTED to "Native libmpv/FFmpeg demuxing."),
                "mov" to (CapabilityStatus.SUPPORTED to "Native libmpv/FFmpeg demuxing."),
                "webm" to (CapabilityStatus.SUPPORTED to "Native libmpv/FFmpeg demuxing."),
                "avi" to (CapabilityStatus.SUPPORTED to "Native libmpv/FFmpeg demuxing."),
                "mpegts" to (CapabilityStatus.SUPPORTED to "Native libmpv/FFmpeg demuxing.")
            ),
            stereoSupported = true
        )
        else -> null
    }

    @JvmStatic
    fun normalizeVideoCodecKey(raw: String?): String? = normalizeVideoCodec(raw)

    @JvmStatic
    fun normalizeAudioCodecKey(raw: String?): String? = normalizeAudioCodec(raw)

    @JvmStatic
    fun normalizeSubtitleFormatKey(raw: String?): String? = normalizeSubtitleFormat(raw)

    @JvmStatic
    fun normalizeContainerKey(raw: String?): String? = normalizeContainer(raw)

    private fun normalizeVideoCodec(raw: String?): String? {
        val l = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            l.isEmpty() -> null
            l.contains("hevc") || l == "h265" || l == "h.265" -> "hevc"
            l.contains("h264") || l.contains("avc") -> "h264"
            l.contains("av1") || l == "av01" -> "av1"
            l.contains("vp9") -> "vp9"
            l.contains("vp8") -> "vp8"
            l.contains("mpeg2") -> "mpeg2"
            l.contains("mpeg4") || l == "mp4v" -> "mpeg4"
            l.contains("vc1") || l == "vc-1" -> "vc1"
            else -> l
        }
    }

    private fun normalizeAudioCodec(raw: String?): String? {
        val l = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            l.isEmpty() -> null
            l == "aac" || l == "mp4a" -> "aac"
            l == "mp3" -> "mp3"
            l == "flac" -> "flac"
            l == "alac" -> "alac"
            l == "opus" -> "opus"
            l == "vorbis" -> "vorbis"
            l.startsWith("pcm") -> "pcm"
            l == "eac3" || l == "ec-3" -> "eac3"
            l == "ac3" || l == "ac-3" -> "ac3"
            l == "truehd" || l == "mlp" -> "truehd"
            l.contains("dts:x") || l == "dtsx" -> "dts-x"
            l.contains("dts-hd") || l == "dtshd" -> "dts-hd"
            l == "dts" || l == "dca" -> "dts"
            l.contains("atmos") -> "atmos"
            else -> l
        }
    }

    private fun normalizeSubtitleFormat(raw: String?): String? {
        val l = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            l.isEmpty() -> null
            l == "subrip" || l == "srt" -> "srt"
            l == "ass" || l == "ssa" -> "ass"
            l == "webvtt" || l == "vtt" -> "webvtt"
            l == "pgs" || l == "pgssub" || l == "hdmv_pgs_subtitle" -> "pgs"
            l == "dvdsub" || l == "vobsub" || l == "dvd_subtitle" -> "vobsub"
            l == "dvbsub" || l == "dvb_subtitle" -> "dvbsub"
            else -> l
        }
    }

    private fun normalizeContainer(raw: String?): String? {
        val l = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            l.isEmpty() -> null
            l.contains("matroska") || l == "mkv" -> "mkv"
            l == "mp4" || l == "m4v" -> "mp4"
            l == "mov" -> "mov"
            l == "webm" -> "webm"
            l == "avi" -> "avi"
            l.contains("mpegts") || l == "ts" || l == "m2ts" -> "mpegts"
            else -> l
        }
    }

    private fun formatChannelLabel(ch: Int): String = when (ch) {
        8 -> "7.1"
        6 -> "5.1"
        2 -> "2.0"
        1 -> "1.0"
        else -> "$ch ch"
    }

    private fun formatSampleRate(hz: Int): String {
        return if (hz % 1000 == 0) "${hz / 1000} kHz" else String.format(Locale.US, "%.1f kHz", hz / 1000.0)
    }

    private fun formatProbeRes(probe: LocalVideoCodecProbe?): String? {
        val w = probe?.maxWidth ?: return null
        val h = probe.maxHeight ?: return null
        return "${w}x${h}"
    }

    private fun formatStreamRes(stream: JellyfinApiClient.MediaStreamInfo?): String {
        val w = stream?.width ?: return "Unknown"
        val h = stream.height ?: return "Unknown"
        return "${w}x${h}"
    }
}
