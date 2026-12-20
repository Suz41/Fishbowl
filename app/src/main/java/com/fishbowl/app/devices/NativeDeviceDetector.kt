package com.fishbowl.app.devices

import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import com.fishbowl.app.jellyfin.JellyfinApiClient
import com.fishbowl.app.ui.HomeJellyfinFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Independent Module 1: NativeDeviceDetector.
 *
 * Collects actual physical hardware & display capabilities strictly from verified native OS APIs:
 * 1. Local Fishbowl Android host -> Android DisplayManager, Configuration, Display.HdrCapabilities,
 *    and hardware-accelerated MediaCodecList decoders.
 * 2. Remote devices with a verified client-side native report (e.g. Samsung Tizen 5.5 TV reporter)
 *    -> uses only the fields that client's OS API actually returned.
 * 3. Remote devices responding to direct LAN APIs (e.g. Samsung Tizen :8001/api/v2/, Roku :8060,
 *    Cast :8008) -> uses only fields explicitly present in the protocol response.
 *
 * Never reads Jellyfin playback streams, never treats ClientProfileHints as physical hardware,
 * and never guesses specs from model databases or codec names.
 */
/**
 * Common capability-reporting adapter interface shared across platform detectors.
 */
interface NativeCapabilityAdapter {
    val platformName: String
    fun detect(deviceId: String, nowMs: Long): NativeHardwareInfo
}

object NativeDeviceDetector {

    const val NOT_EXPOSED = "Not exposed by this platform API"

    class LocalAndroidCapabilityAdapter(
        private val context: Context,
        private val forceRefreshOshi: Boolean = false
    ) : NativeCapabilityAdapter {
        override val platformName: String = "Android"
        override fun detect(deviceId: String, nowMs: Long): NativeHardwareInfo {
            val androidInfo = detectLocalAndroid(context, deviceId, nowMs)
            val oshiSnapshot = try {
                OshiHardwareInspector.inspectLocal(forceRefresh = forceRefreshOshi, nowMs = nowMs)
            } catch (t: Throwable) {
                OshiHardwareInspector.unsupportedSnapshot(nowMs, "OSHI initialization error: ${t.javaClass.simpleName}")
            }
            return mergeLocalWithOshi(androidInfo, oshiSnapshot)
        }
    }

    class RemoteReportCapabilityAdapter(private val report: RemoteNativeDeviceReport) : NativeCapabilityAdapter {
        override val platformName: String = report.clientPlatform
        override fun detect(deviceId: String, nowMs: Long): NativeHardwareInfo =
            fromRemoteClientReport(report, deviceId)
    }

    class LanProbeCapabilityAdapter(private val lanProbe: LanDeviceProbeResult) : NativeCapabilityAdapter {
        override val platformName: String = lanProbe.os.ifBlank { "LAN Device" }
        override fun detect(deviceId: String, nowMs: Long): NativeHardwareInfo =
            fromVerifiedLanProbe(deviceId, lanProbe, nowMs)
    }

    class UnavailablePlatformAdapter(private val reason: String) : NativeCapabilityAdapter {
        override val platformName: String = "Unavailable"
        override fun detect(deviceId: String, nowMs: Long): NativeHardwareInfo =
            unavailable(deviceId, reason, nowMs)
    }

    @JvmStatic
    @JvmOverloads
    fun detectForSession(
        context: Context,
        session: JellyfinApiClient.SessionInfo,
        forceProbeLan: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): NativeHardwareInfo {
        val deviceId = session.deviceId.ifBlank { DeviceCapabilityAnalyzer.buildIdentityKey(session) }
        val isLocal = AndroidLocalDeviceInspector.isSessionLocalFishbowlAndroid(session)
        if (isLocal) {
            return try {
                val detected = LocalAndroidCapabilityAdapter(context, forceRefreshOshi = forceProbeLan)
                    .detect(deviceId, nowMs)
                DeviceCapabilityStore.saveLastNativeHardwareInfo(context, deviceId, detected)
                detected
            } catch (_: Throwable) {
                DeviceCapabilityStore.loadLastNativeHardwareInfo(context, deviceId)
                    ?: unavailable(
                        deviceId = deviceId,
                        reason = "Local Android hardware API query failed.",
                        detectedAtMs = nowMs
                    )
            }
        }

        // Priority 1 for remote devices: verified client-side native OS report (e.g. Tizen 5.5 reporter).
        val remoteReport = DeviceCapabilityStore.loadRemoteNativeReport(context, deviceId)
            ?: DeviceCapabilityStore.loadRemoteNativeReport(context, session.id)
        if (remoteReport != null) {
            val mapped = RemoteReportCapabilityAdapter(remoteReport).detect(deviceId, nowMs)
            DeviceCapabilityStore.saveLastNativeHardwareInfo(context, deviceId, mapped)
            return mapped
        }

        // Priority 2 for remote devices: direct LAN device API probe (returns only exposed protocol fields).
        val cleanIp = HomeJellyfinFormatter.formatCleanIp(session.remoteEndPoint)
        var lanProbe = DeviceCapabilityStore.loadLanProbeResult(context, deviceId)
            ?: cleanIp?.let { DeviceCapabilityStore.loadLanProbeResult(context, it) }

        if ((forceProbeLan || lanProbe == null) && cleanIp != null && NativeDisplayProbeEngine.isAllowedLanTargetIp(cleanIp)) {
            val fresh = try {
                NativeDisplayProbeEngine.probeDeviceByIpAuto(cleanIp)
            } catch (_: Throwable) {
                null
            }
            if (fresh != null && fresh.protocolSources.isNotEmpty()) {
                lanProbe = fresh
                DeviceCapabilityStore.saveLanProbeResult(context, deviceId, fresh)
                DeviceCapabilityStore.saveLanProbeResult(context, cleanIp, fresh)
            }
        }

        if (lanProbe != null && lanProbe.protocolSources.isNotEmpty()) {
            val mapped = LanProbeCapabilityAdapter(lanProbe).detect(deviceId, nowMs)
            DeviceCapabilityStore.saveLastNativeHardwareInfo(context, deviceId, mapped)
            return mapped
        }

        // Preserve last successful detection if refresh failed temporarily.
        DeviceCapabilityStore.loadLastNativeHardwareInfo(context, deviceId)?.let { return it }

        return UnavailablePlatformAdapter(
            "Fishbowl on Android cannot directly inspect a remote device's hardware. Connect via a compatible native client reporter (Schema v1) or ensure the device exposes a local LAN info endpoint."
        ).detect(deviceId, nowMs)
    }

    @JvmStatic
    @JvmOverloads
    fun detectLocalAndroid(
        context: Context,
        deviceId: String,
        nowMs: Long = System.currentTimeMillis()
    ): NativeHardwareInfo {
        val hw = AndroidLocalDeviceInspector.getOrInspect(context)
        var currentRes = NOT_EXPOSED
        var physicalRes = NOT_EXPOSED
        var hdrSupported: Boolean? = null
        var hdr10: Boolean? = hw.hdr10Supported
        var hdr10Plus: Boolean? = hw.hdr10PlusSupported
        var dolbyVision: Boolean? = hw.dolbyVisionSupported
        var hlg: Boolean? = hw.hlgSupported
        var wideGamut: Boolean? = hw.wideColorGamut
        val colourModes = LinkedHashSet<String>()
        val refreshRates = LinkedHashSet<Double>(hw.refreshRatesHz)
        var maxModeW = 0
        var maxModeH = 0
        var maxModeArea = 0L

        try {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val active = display.mode
                    if (active != null && active.physicalWidth > 0 && active.physicalHeight > 0) {
                        currentRes = "${active.physicalWidth}x${active.physicalHeight}"
                    }
                    for (mode in display.supportedModes) {
                        val w = mode.physicalWidth
                        val h = mode.physicalHeight
                        val area = w.toLong() * h
                        if (w > 0 && h > 0 && area > maxModeArea) {
                            maxModeArea = area
                            maxModeW = w
                            maxModeH = h
                        }
                        if (mode.refreshRate > 1f) {
                            refreshRates.add(((mode.refreshRate * 10.0).roundToInt() / 10.0))
                        }
                    }
                    if (maxModeW > 0 && maxModeH > 0) {
                        physicalRes = "${maxModeW}x${maxModeH}"
                    } else if (currentRes != NOT_EXPOSED) {
                        physicalRes = currentRes
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    @Suppress("DEPRECATION")
                    val caps = display.hdrCapabilities
                    @Suppress("DEPRECATION")
                    val types = caps?.supportedHdrTypes?.toSet().orEmpty()
                    hdr10 = types.contains(Display.HdrCapabilities.HDR_TYPE_HDR10)
                    hlg = types.contains(Display.HdrCapabilities.HDR_TYPE_HLG)
                    dolbyVision = types.contains(Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION)
                    hdr10Plus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        types.contains(Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS)
                    } else null
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    hdrSupported = display.isHdr
                    wideGamut = display.isWideColorGamut
                } else if (hdr10 != null || hlg != null || dolbyVision != null) {
                    hdrSupported = (hdr10 == true || hlg == true || dolbyVision == true)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    display.preferredWideGamutColorSpace?.name?.takeIf { it.isNotBlank() }?.let {
                        colourModes.add("Wide gamut space: $it")
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val cfg: Configuration? = context.resources?.configuration
                if (cfg != null) {
                    colourModes.add(if (cfg.isScreenWideColorGamut) "Wide colour gamut active" else "Standard gamut (sRGB)")
                    if (cfg.isScreenHdr) colourModes.add("HDR active")
                }
            }
        } catch (_: Throwable) {}

        if (physicalRes == NOT_EXPOSED && hw.maxWidth != null && hw.maxHeight != null) {
            physicalRes = "${hw.maxWidth}x${hw.maxHeight}"
        }
        if (currentRes == NOT_EXPOSED && hw.nativeWidth != null && hw.nativeHeight != null) {
            currentRes = "${hw.nativeWidth}x${hw.nativeHeight}"
        }

        val hwVideo = hw.videoDecoders.values
            .filter { it.isHardware }
            .sortedBy { it.canonicalKey }
            .map {
                HardwareDecoderInfo(
                    canonicalKey = it.canonicalKey.uppercase(Locale.ROOT),
                    mimeType = it.mimeType,
                    isHardware = true,
                    maxProfile = it.maxProfileLabel,
                    maxBitDepth = it.maxBitDepth,
                    maxWidth = it.maxWidth,
                    maxHeight = it.maxHeight,
                    maxFrameRate = it.maxFrameRate
                )
            }
        val hwAudio = hw.audioDecoders.values
            .filter { it.isHardware }
            .sortedBy { it.canonicalKey }
            .map {
                HardwareDecoderInfo(
                    canonicalKey = it.canonicalKey.uppercase(Locale.ROOT),
                    mimeType = it.mimeType,
                    isHardware = true
                )
            }

        val refreshStr = refreshRates.sorted().takeIf { it.isNotEmpty() }
            ?.joinToString(", ") { "${it} Hz" }
            ?: NOT_EXPOSED
        val audioOutParts = ArrayList<String>(3)
        hw.maxOutputChannels?.let { ch -> audioOutParts.add("Max $ch ch") }
        hw.outputSampleRatesHz.takeIf { it.isNotEmpty() }?.let { rates ->
            audioOutParts.add(rates.joinToString("/") { if (it % 1000 == 0) "${it / 1000}kHz" else "${it}Hz" })
        }
        hw.passthroughEncodings.takeIf { it.isNotEmpty() }?.let { encs ->
            audioOutParts.add("Passthrough: ${encs.joinToString(", ") { it.uppercase(Locale.ROOT) }}")
        }
        val audioOutSummary = audioOutParts.takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: NOT_EXPOSED

        return NativeHardwareInfo(
            deviceId = deviceId,
            detectedAtMs = nowMs,
            isLocalHost = true,
            source = CapabilitySource.NATIVE_OS,
            sourceDetail = "Android API ${Build.VERSION.SDK_INT} (DisplayManager, AudioManager, MediaCodecList)",
            manufacturer = hw.manufacturer.ifBlank { NOT_EXPOSED },
            model = hw.model.ifBlank { NOT_EXPOSED },
            osName = "Android",
            osVersion = hw.osVersion.ifBlank { NOT_EXPOSED },
            physicalDisplayResolution = physicalRes,
            currentDisplayResolution = currentRes,
            supportedRefreshRates = refreshStr,
            hdrSupported = VerifiedSupport.fromNullableBoolean(hdrSupported),
            hdr10 = VerifiedSupport.fromNullableBoolean(hdr10),
            hdr10Plus = VerifiedSupport.fromNullableBoolean(hdr10Plus),
            dolbyVision = VerifiedSupport.fromNullableBoolean(dolbyVision),
            hlg = VerifiedSupport.fromNullableBoolean(hlg),
            displayColourModes = colourModes.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: NOT_EXPOSED,
            // Android's public Display API does not directly expose physical panel bit depth.
            colourDepth = NOT_EXPOSED,
            wideColorGamut = VerifiedSupport.fromNullableBoolean(wideGamut),
            hardwareVideoDecoders = hwVideo,
            hardwareAudioDecoders = hwAudio,
            audioOutputCapabilities = audioOutSummary,
            notes = "Display panel bit depth is not exposed by public Android Display APIs and is never inferred from HDR10 support."
        )
    }

    /**
     * Combines authoritative Android native API results with complementary OSHI Linux
     * `/proc` and `/sys` hardware data without duplicating or overwriting Android display,
     * HDR, refresh-rate, MediaCodecList, or AudioManager capabilities.
     */
    @JvmStatic
    fun mergeLocalWithOshi(
        androidInfo: NativeHardwareInfo,
        oshi: OshiHardwareSnapshot
    ): NativeHardwareInfo {
        val mergedSource = if (oshi.available) {
            "${androidInfo.sourceDetail} + ${oshi.providerLabel}"
        } else {
            androidInfo.sourceDetail
        }
        return androidInfo.copy(
            sourceDetail = mergedSource,
            oshiHardware = oshi
        )
    }

    @JvmStatic
    @JvmOverloads
    fun fromRemoteClientReport(
        report: RemoteNativeDeviceReport,
        deviceId: String = report.deviceId
    ): NativeHardwareInfo {
        val modelDisplay = listOfNotNull(
            report.model?.takeIf { it.isNotBlank() },
            report.modelCode?.takeIf { it.isNotBlank() && it != report.model }?.let { "($it)" }
        ).joinToString(" ").ifBlank { NOT_EXPOSED }

        val refreshStr = report.supportedRefreshRatesHz
            .filter { it > 0.0 }
            .distinct()
            .sorted()
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ") { "${it} Hz" }
            ?: NOT_EXPOSED

        val colourModesStr = report.displayColourModes
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ")
            ?: NOT_EXPOSED

        val videoDecoders = report.hardwareVideoDecoders
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { HardwareDecoderInfo(canonicalKey = it.uppercase(Locale.ROOT), mimeType = it, isHardware = true) }

        val audioDecoders = report.hardwareAudioDecoders
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { HardwareDecoderInfo(canonicalKey = it.uppercase(Locale.ROOT), mimeType = it, isHardware = true) }

        return NativeHardwareInfo(
            deviceId = deviceId,
            detectedAtMs = report.reportedAtMs,
            isLocalHost = false,
            source = CapabilitySource.NATIVE_OS_REMOTE,
            sourceDetail = "Remote client report (${report.clientPlatform})",
            manufacturer = report.manufacturer?.takeIf { it.isNotBlank() } ?: NOT_EXPOSED,
            model = modelDisplay,
            osName = report.osName?.takeIf { it.isNotBlank() } ?: NOT_EXPOSED,
            osVersion = report.osVersion?.takeIf { it.isNotBlank() } ?: NOT_EXPOSED,
            physicalDisplayResolution = report.physicalDisplayResolution?.takeIf { it.isNotBlank() } ?: NOT_EXPOSED,
            currentDisplayResolution = report.currentDisplayResolution?.takeIf { it.isNotBlank() } ?: NOT_EXPOSED,
            supportedRefreshRates = refreshStr,
            hdrSupported = VerifiedSupport.fromNullableBoolean(report.hdrSupported),
            hdr10 = VerifiedSupport.fromNullableBoolean(report.hdr10),
            hdr10Plus = VerifiedSupport.fromNullableBoolean(report.hdr10Plus),
            dolbyVision = VerifiedSupport.fromNullableBoolean(report.dolbyVision),
            hlg = VerifiedSupport.fromNullableBoolean(report.hlg),
            displayColourModes = colourModesStr,
            colourDepth = report.colourDepth?.takeIf { it.isNotBlank() } ?: NOT_EXPOSED,
            wideColorGamut = VerifiedSupport.fromNullableBoolean(report.wideColorGamut),
            hardwareVideoDecoders = videoDecoders,
            hardwareAudioDecoders = audioDecoders,
            audioOutputCapabilities = report.audioOutputCapabilities?.takeIf { it.isNotBlank() } ?: NOT_EXPOSED,
            firmwareVersion = report.firmwareVersion?.takeIf { it.isNotBlank() },
            panelTypeLabel = report.panelTypeLabel?.takeIf { it.isNotBlank() },
            notes = report.notes?.takeIf { it.isNotBlank() }
        )
    }

    @JvmStatic
    @JvmOverloads
    fun fromVerifiedLanProbe(
        deviceId: String,
        lanProbe: LanDeviceProbeResult,
        detectedAtMs: Long = System.currentTimeMillis()
    ): NativeHardwareInfo {
        val isTizen = lanProbe.os.contains("Tizen", ignoreCase = true) ||
            lanProbe.protocolSources.any { it.contains("Tizen", ignoreCase = true) }
        val hdr10 = lanProbe.hdrFormats["hdr10"]?.let {
            when (it) {
                CapabilityStatus.SUPPORTED -> VerifiedSupport.YES
                CapabilityStatus.UNSUPPORTED -> VerifiedSupport.NO
                else -> VerifiedSupport.NOT_EXPOSED
            }
        } ?: VerifiedSupport.NOT_EXPOSED
        val hdr10Plus = lanProbe.hdrFormats["hdr10plus"]?.let {
            when (it) {
                CapabilityStatus.SUPPORTED -> VerifiedSupport.YES
                CapabilityStatus.UNSUPPORTED -> VerifiedSupport.NO
                else -> VerifiedSupport.NOT_EXPOSED
            }
        } ?: VerifiedSupport.NOT_EXPOSED
        val dv = lanProbe.hdrFormats["dolbyvision"]?.let {
            when (it) {
                CapabilityStatus.SUPPORTED -> VerifiedSupport.YES
                CapabilityStatus.UNSUPPORTED -> VerifiedSupport.NO
                else -> VerifiedSupport.NOT_EXPOSED
            }
        } ?: VerifiedSupport.NOT_EXPOSED
        val hlg = lanProbe.hdrFormats["hlg"]?.let {
            when (it) {
                CapabilityStatus.SUPPORTED -> VerifiedSupport.YES
                CapabilityStatus.UNSUPPORTED -> VerifiedSupport.NO
                else -> VerifiedSupport.NOT_EXPOSED
            }
        } ?: VerifiedSupport.NOT_EXPOSED
        val anyHdr = when {
            hdr10 == VerifiedSupport.YES || hdr10Plus == VerifiedSupport.YES ||
                dv == VerifiedSupport.YES || hlg == VerifiedSupport.YES -> VerifiedSupport.YES
            else -> VerifiedSupport.NOT_EXPOSED
        }
        val res = lanProbe.reportedResolution?.takeIf { it.isNotBlank() } ?: NOT_EXPOSED
        return NativeHardwareInfo(
            deviceId = deviceId,
            detectedAtMs = detectedAtMs,
            isLocalHost = false,
            source = if (isTizen) CapabilitySource.NATIVE_OS_TIZEN_LAN else CapabilitySource.NATIVE_OS_REMOTE,
            sourceDetail = lanProbe.protocolSources.joinToString(", ").ifBlank { "LAN Device API" },
            manufacturer = lanProbe.manufacturer.takeIf { it != "Unknown" && it.isNotBlank() } ?: NOT_EXPOSED,
            model = lanProbe.model.takeIf { it != "Unknown" && it.isNotBlank() } ?: NOT_EXPOSED,
            osName = lanProbe.os.takeIf { it != "Unknown" && it.isNotBlank() } ?: NOT_EXPOSED,
            osVersion = NOT_EXPOSED,
            physicalDisplayResolution = res,
            currentDisplayResolution = NOT_EXPOSED,
            supportedRefreshRates = NOT_EXPOSED,
            hdrSupported = anyHdr,
            hdr10 = hdr10,
            hdr10Plus = hdr10Plus,
            dolbyVision = dv,
            hlg = hlg,
            displayColourModes = NOT_EXPOSED,
            colourDepth = NOT_EXPOSED,
            wideColorGamut = VerifiedSupport.NOT_EXPOSED,
            hardwareVideoDecoders = emptyList(),
            hardwareAudioDecoders = emptyList(),
            notes = if (isTizen) {
                "Samsung Tizen :8001/api/v2/ does not expose HDR format flags, refresh rate, colour depth, or hardware decoders. Pair the Tizen 5.5 client reporter for deeper OS-side values."
            } else {
                "Only fields directly returned by the device's LAN protocol are shown."
            }
        )
    }

    @JvmStatic
    @JvmOverloads
    fun unavailable(
        deviceId: String,
        reason: String,
        detectedAtMs: Long = System.currentTimeMillis()
    ): NativeHardwareInfo {
        return NativeHardwareInfo(
            deviceId = deviceId,
            detectedAtMs = detectedAtMs,
            isLocalHost = false,
            source = CapabilitySource.NOT_EXPOSED,
            sourceDetail = "No native OS source available",
            manufacturer = NOT_EXPOSED,
            model = NOT_EXPOSED,
            osName = NOT_EXPOSED,
            osVersion = NOT_EXPOSED,
            physicalDisplayResolution = NOT_EXPOSED,
            currentDisplayResolution = NOT_EXPOSED,
            supportedRefreshRates = NOT_EXPOSED,
            hdrSupported = VerifiedSupport.NOT_EXPOSED,
            hdr10 = VerifiedSupport.NOT_EXPOSED,
            hdr10Plus = VerifiedSupport.NOT_EXPOSED,
            dolbyVision = VerifiedSupport.NOT_EXPOSED,
            hlg = VerifiedSupport.NOT_EXPOSED,
            displayColourModes = NOT_EXPOSED,
            colourDepth = NOT_EXPOSED,
            wideColorGamut = VerifiedSupport.NOT_EXPOSED,
            hardwareVideoDecoders = emptyList(),
            hardwareAudioDecoders = emptyList(),
            notes = reason
        )
    }
}
