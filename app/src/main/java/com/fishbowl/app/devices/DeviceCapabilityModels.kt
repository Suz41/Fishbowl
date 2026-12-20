package com.fishbowl.app.devices

enum class CapabilityStatus(val label: String) {
    SUPPORTED("Supported"),
    UNSUPPORTED("Unsupported"),
    PARTIAL("Partial"),
    UNKNOWN("Unknown"),
    CURRENTLY_USED("Currently Used")
}

enum class DataProvenance(val label: String) {
    REPORTED("Reported"),
    DETECTED("Detected"),
    INFERRED("Inferred"),
    USER_CONFIRMED("User Confirmed"),
    UNKNOWN("Unknown")
}

data class DeviceIdentityInfo(
    val deviceName: String,
    val manufacturer: String,
    val model: String,
    val category: String,
    val osName: String,
    val osVersion: String,
    val clientName: String,
    val clientVersion: String,
    val deviceId: String,
    val userName: String,
    val connectionType: String,
    val ipAddress: String,
    val connectionStatus: String,
    val lastActivityLabel: String,
    val playbackState: String,
    val isLocalFishbowlHost: Boolean,
    val decodedRuntime: String? = null,
    val decodedDeviceInfo: String? = null
)

data class VideoCodecCapability(
    val codecKey: String,
    val displayName: String,
    val status: CapabilityStatus,
    val provenance: DataProvenance,
    val decodingMode: String = "Unknown",
    val maxProfile: String = "Unknown",
    val maxBitDepth: String = "Unknown",
    val maxChroma: String = "Unknown",
    val maxResolution: String = "Unknown",
    val maxFrameRate: String = "Unknown",
    val directPlay: String = "Unknown",
    val directStream: String = "Unknown",
    val transcodeRequired: String = "Unknown",
    val note: String? = null
)

data class AudioCodecCapability(
    val codecKey: String,
    val displayName: String,
    val status: CapabilityStatus,
    val provenance: DataProvenance,
    val decodingSupport: String = "Unknown",
    val passthroughSupport: String = "Unknown",
    val maxChannels: String = "Unknown",
    val sampleRates: String = "Unknown",
    val bitDepths: String = "Unknown",
    val transcodeRequired: String = "Unknown",
    val note: String? = null
)

data class AudioSummaryInfo(
    val stereo: CapabilityStatus,
    val surround51: CapabilityStatus,
    val surround71: CapabilityStatus,
    val maxChannels: String,
    val passthroughSummary: String,
    val sampleRates: String,
    val bitDepths: String,
    val provenance: DataProvenance,
    val note: String? = null
)

data class HdrFormatCapability(
    val formatKey: String,
    val displayName: String,
    val status: CapabilityStatus,
    val provenance: DataProvenance,
    val profiles: String? = null,
    val note: String? = null
)

data class DisplayCapabilitiesInfo(
    val nativeResolution: String,
    val maxOutputResolution: String,
    val supportedResolutions: String,
    val aspectRatios: String,
    val refreshRates: String,
    val maxFrameRate: String,
    val sdrStatus: CapabilityStatus,
    val hdrFormats: List<HdrFormatCapability>,
    val colourDepths: String,
    val colourGamuts: String,
    val chromaFormats: String,
    val toneMapping: String,
    val provenance: DataProvenance,
    val note: String? = null
)

data class SubtitleCapability(
    val formatKey: String,
    val displayName: String,
    val status: CapabilityStatus,
    val provenance: DataProvenance,
    val renderingMethod: String = "Unknown",
    val directPlay: String = "Unknown",
    val stylingSupport: String = "Unknown",
    val fontSupport: String = "Unknown",
    val forcedSupport: String = "Unknown",
    val selectionSupport: String = "Unknown",
    val transcodeRequirement: String = "Unknown",
    val note: String? = null
)

data class ContainerCapability(
    val containerKey: String,
    val displayName: String,
    val status: CapabilityStatus,
    val provenance: DataProvenance,
    val note: String? = null
)

data class PlaybackCompatibilityReport(
    val hasActivePlayback: Boolean,
    val mediaTitle: String? = null,
    val sourceContainer: String = "Unknown",
    val sourceVideoCodec: String = "Unknown",
    val sourceResolution: String = "Unknown",
    val sourceFrameRate: String = "Unknown",
    val sourceBitDepth: String = "Unknown",
    val sourceHdrFormat: String = "Unknown",
    val sourceAudioCodec: String = "Unknown",
    val sourceAudioChannels: String = "Unknown",
    val sourceSubtitleFormat: String = "Unknown",
    val verdictLabel: String = "No Active Playback",
    val verdictStatus: CapabilityStatus = CapabilityStatus.UNKNOWN,
    val playMethod: String = "Unknown",
    val videoAction: String = "Unknown",
    val audioAction: String = "Unknown",
    val subtitleAction: String = "Unknown",
    val hardwareAccel: String? = null,
    val transcodeReasons: List<String> = emptyList(),
    val explanation: String = "Start playback on this client to inspect live stream compatibility.",
    val authoritativeFromJellyfin: Boolean = false,
    val provenance: DataProvenance = DataProvenance.UNKNOWN
)

data class UserConfirmedDeviceSpecs(
    val deviceId: String,
    val videoCodecs: Map<String, CapabilityStatus> = emptyMap(),
    val audioCodecs: Map<String, CapabilityStatus> = emptyMap(),
    val hdrFormats: Map<String, CapabilityStatus> = emptyMap(),
    val subtitleFormats: Map<String, CapabilityStatus> = emptyMap(),
    val containers: Map<String, CapabilityStatus> = emptyMap(),
    val maxResolution: String? = null,
    val passthroughSummary: String? = null,
    val notes: String? = null,
    val updatedAtMs: Long = 0L
)

data class ObservedDeviceCapabilities(
    val deviceId: String,
    val clientVersion: String,
    val videoCodecs: Map<String, CapabilityStatus> = emptyMap(),
    val audioCodecs: Map<String, CapabilityStatus> = emptyMap(),
    val hdrFormats: Map<String, CapabilityStatus> = emptyMap(),
    val subtitleFormats: Map<String, CapabilityStatus> = emptyMap(),
    val containers: Map<String, CapabilityStatus> = emptyMap(),
    val lastMediaSummary: String? = null,
    val updatedAtMs: Long = 0L
)

data class DeviceCapabilityReport(
    val identityKey: String,
    val clientVersion: String,
    val sessionId: String,
    val generatedAtMs: Long,
    val identity: DeviceIdentityInfo,
    val sourcesUsed: List<String>,
    val playableMediaTypes: List<String>,
    val supportedCommandsCount: Int,
    val supportsRemoteControl: Boolean,
    val supportsMediaControl: Boolean,
    val maxStreamingBitrate: Long?,
    val videoCodecs: List<VideoCodecCapability>,
    val audioCodecs: List<AudioCodecCapability>,
    val audioSummary: AudioSummaryInfo,
    val display: DisplayCapabilitiesInfo,
    val subtitles: List<SubtitleCapability>,
    val containers: List<ContainerCapability>,
    val playbackCompatibility: PlaybackCompatibilityReport,
    val limitationsNote: String
)

data class LocalVideoCodecProbe(
    val canonicalKey: String,
    val mimeType: String,
    val isHardware: Boolean,
    val maxProfileLabel: String?,
    val maxBitDepth: Int?,
    val maxWidth: Int?,
    val maxHeight: Int?,
    val maxFrameRate: Double?
)

data class LocalAudioCodecProbe(
    val canonicalKey: String,
    val mimeType: String,
    val isHardware: Boolean,
    val maxChannels: Int?,
    val sampleRatesHz: List<Int>
)

data class LocalDeviceHardwareSnapshot(
    val manufacturer: String,
    val model: String,
    val osVersion: String,
    val videoDecoders: Map<String, LocalVideoCodecProbe>,
    val otherVideoCodecs: List<String>,
    val audioDecoders: Map<String, LocalAudioCodecProbe>,
    val passthroughEncodings: Set<String>,
    val maxOutputChannels: Int?,
    val outputSampleRatesHz: List<Int>,
    val supportedBitDepths: List<String>,
    val nativeWidth: Int?,
    val nativeHeight: Int?,
    val maxWidth: Int?,
    val maxHeight: Int?,
    val supportedResolutions: List<String>,
    val refreshRatesHz: List<Double>,
    val maxFrameRate: Double?,
    val hdr10Supported: Boolean?,
    val hdr10PlusSupported: Boolean?,
    val dolbyVisionSupported: Boolean?,
    val hlgSupported: Boolean?,
    val wideColorGamut: Boolean?
)
