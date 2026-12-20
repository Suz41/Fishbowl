package com.fishbowl.app.devices

data class AudioSinkInfo(
    val productName: String,
    val typeLabel: String,
    val maxChannels: Int?,
    val sampleRatesHz: List<Int>,
    val encodings: List<String>
)

data class ConnectedDisplayInfo(
    val displayId: Int,
    val name: String,
    val isDefault: Boolean,
    val typeLabel: String,
    val nativeResolution: String,
    val maxResolution: String,
    val supportedResolutions: List<String>,
    val refreshRatesHz: List<Double>,
    val hdr10: Boolean?,
    val hdr10Plus: Boolean?,
    val dolbyVision: Boolean?,
    val hlg: Boolean?,
    val wideColorGamut: Boolean?,
    val maxLuminanceNits: Float?,
    val minLuminanceNits: Float?
)

data class LocalDisplaysSnapshot(
    val displays: List<ConnectedDisplayInfo>,
    val audioSinks: List<AudioSinkInfo>,
    val localHardware: LocalDeviceHardwareSnapshot
)

data class LanDeviceProbeResult(
    val ip: String,
    val friendlyName: String,
    val manufacturer: String = "Unknown",
    val model: String = "Unknown",
    val os: String = "Unknown",
    val protocolSources: List<String> = emptyList(),
    val reportedResolution: String? = null,
    val videoCodecs: Map<String, CapabilityStatus> = emptyMap(),
    val audioCodecs: Map<String, CapabilityStatus> = emptyMap(),
    val hdrFormats: Map<String, CapabilityStatus> = emptyMap(),
    val containers: Map<String, CapabilityStatus> = emptyMap(),
    val dlnaProtocolInfos: List<String> = emptyList(),
    val notes: List<String> = emptyList(),
    val errorMessage: String? = null
)
