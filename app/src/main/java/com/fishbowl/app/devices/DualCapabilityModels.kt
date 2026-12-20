package com.fishbowl.app.devices

/**
 * Authoritative origin tag required for every reported field across the Dual Capability System.
 */
enum class CapabilitySource(val label: String) {
    NATIVE_OS("Native OS"),
    NATIVE_OS_REMOTE("Native OS"),
    NATIVE_OS_TIZEN_LAN("Native OS"),
    JELLYFIN_CLIENT("Jellyfin Client"),
    JELLYFIN_SESSION("Jellyfin Session"),
    MEDIA_FILE("Media File"),
    NOT_EXPOSED("Not exposed by this platform API")
}

/**
 * Tri-state hardware support representation.
 * Only directly verified API values map to [YES] or [NO]; everything else is [NOT_EXPOSED].
 */
enum class VerifiedSupport(val label: String) {
    YES("Yes"),
    NO("No"),
    NOT_EXPOSED("Not exposed by this platform API");

    companion object {
        @JvmStatic
        fun fromNullableBoolean(value: Boolean?): VerifiedSupport = when (value) {
            true -> YES
            false -> NO
            null -> NOT_EXPOSED
        }
    }
}

data class HardwareDecoderInfo(
    val canonicalKey: String,
    val mimeType: String,
    val isHardware: Boolean,
    val maxProfile: String? = null,
    val maxBitDepth: Int? = null,
    val maxWidth: Int? = null,
    val maxHeight: Int? = null,
    val maxFrameRate: Double? = null
)

/**
 * Per-field detection provenance state for OSHI and combined native hardware reporting.
 */
enum class HardwareFieldStatus(val label: String) {
    DETECTED("Detected"),
    UNSUPPORTED("Unsupported"),
    NOT_EXPOSED("Not exposed"),
    PERMISSION_DENIED("Permission denied"),
    DETECTION_FAILED("Detection failed")
}

data class HardwareFieldEntry(
    val key: String,
    val label: String,
    val value: String,
    val status: HardwareFieldStatus,
    val provider: String
)

/**
 * Structured Linux hardware & OS snapshot collected by [OshiHardwareInspector] using
 * `com.github.oshi:oshi-common:7.9.0` native-free `/proc` and `/sys` collectors.
 * Used strictly on the local Android Fishbowl host to complement Android native APIs.
 */
data class OshiHardwareSnapshot(
    val detectedAtMs: Long,
    val available: Boolean,
    val status: HardwareFieldStatus,
    val providerLabel: String = OshiHardwareInspector.PROVIDER_LABEL,
    val errors: List<String> = emptyList(),
    val cpuManufacturer: HardwareFieldEntry,
    val cpuModel: HardwareFieldEntry,
    val cpuArchitecture: HardwareFieldEntry,
    val cpuCoreCounts: HardwareFieldEntry,
    val cpuFrequency: HardwareFieldEntry,
    val cpuIdentifier: HardwareFieldEntry,
    val memoryTotal: HardwareFieldEntry,
    val memoryAvailable: HardwareFieldEntry,
    val memoryUsage: HardwareFieldEntry,
    val kernelVersion: HardwareFieldEntry,
    val osNameAndVersion: HardwareFieldEntry,
    val osArchitecture: HardwareFieldEntry,
    val systemUptime: HardwareFieldEntry,
    val physicalDisks: HardwareFieldEntry,
    val filesystems: HardwareFieldEntry,
    val totalAndAvailableStorage: HardwareFieldEntry,
    val networkInterfaces: HardwareFieldEntry,
    val macAddresses: HardwareFieldEntry,
    val linkSpeeds: HardwareFieldEntry,
    val usbDevices: HardwareFieldEntry,
    val graphicsAndDisplay: HardwareFieldEntry
) {
    fun allEntries(): List<HardwareFieldEntry> = listOf(
        cpuManufacturer,
        cpuModel,
        cpuArchitecture,
        cpuCoreCounts,
        cpuFrequency,
        cpuIdentifier,
        memoryTotal,
        memoryAvailable,
        memoryUsage,
        kernelVersion,
        osNameAndVersion,
        osArchitecture,
        systemUptime,
        physicalDisks,
        filesystems,
        totalAndAvailableStorage,
        networkInterfaces,
        macAddresses,
        linkSpeeds,
        usbDevices,
        graphicsAndDisplay
    )
}

/**
 * Pure physical hardware & display capabilities detected directly from the target device's OS
 * (local Android APIs, verified remote client native report, or verified fields from a direct LAN
 * device API). Never populated from Jellyfin playback streams or advertised client profiles.
 */
data class NativeHardwareInfo(
    val deviceId: String,
    val detectedAtMs: Long,
    val isLocalHost: Boolean,
    val source: CapabilitySource,
    val sourceDetail: String,
    val manufacturer: String,
    val model: String,
    val osName: String,
    val osVersion: String,
    val physicalDisplayResolution: String,
    val currentDisplayResolution: String,
    val supportedRefreshRates: String,
    val hdrSupported: VerifiedSupport,
    val hdr10: VerifiedSupport,
    val hdr10Plus: VerifiedSupport,
    val dolbyVision: VerifiedSupport,
    val hlg: VerifiedSupport,
    val displayColourModes: String,
    val colourDepth: String,
    val wideColorGamut: VerifiedSupport,
    val hardwareVideoDecoders: List<HardwareDecoderInfo>,
    val hardwareAudioDecoders: List<HardwareDecoderInfo>,
    val audioOutputCapabilities: String = "Not exposed by this platform API",
    val firmwareVersion: String? = null,
    val panelTypeLabel: String? = null,
    val notes: String? = null,
    val oshiHardware: OshiHardwareSnapshot? = null
)

/**
 * Pure client-side native capability payload sent securely by a remote Jellyfin client
 * (e.g., Samsung Tizen 5.5 TV running Fishbowl's Tizen reporter script) to Fishbowl's
 * authenticated receiver API. Nullable fields mean "Not exposed by device API".
 */
data class RemoteNativeDeviceReport(
    val schemaVersion: Int = 1,
    val deviceId: String,
    val sessionId: String? = null,
    val reportedAtMs: Long,
    val clientPlatform: String,
    val manufacturer: String? = null,
    val model: String? = null,
    val modelCode: String? = null,
    val osName: String? = null,
    val osVersion: String? = null,
    val firmwareVersion: String? = null,
    val physicalDisplayResolution: String? = null,
    val currentDisplayResolution: String? = null,
    val panelTypeLabel: String? = null,
    val supportedRefreshRatesHz: List<Double> = emptyList(),
    val hdrSupported: Boolean? = null,
    val hdr10: Boolean? = null,
    val hdr10Plus: Boolean? = null,
    val dolbyVision: Boolean? = null,
    val hlg: Boolean? = null,
    val displayColourModes: List<String> = emptyList(),
    val colourDepth: String? = null,
    val wideColorGamut: Boolean? = null,
    val hardwareVideoDecoders: List<String> = emptyList(),
    val hardwareAudioDecoders: List<String> = emptyList(),
    val audioOutputCapabilities: String? = null,
    val notes: String? = null
)

/**
 * Pure Jellyfin client & active playback information obtained strictly from Jellyfin /Sessions
 * and media stream metadata. Never treated as proof of physical display capabilities.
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
