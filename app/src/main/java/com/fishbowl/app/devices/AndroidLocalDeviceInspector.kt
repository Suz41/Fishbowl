package com.fishbowl.app.devices

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import com.fishbowl.app.jellyfin.JellyfinApiClient
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Inspects the local Android host device's real media/display/audio hardware capabilities.
 * Strictly used ONLY when the connected Jellyfin session represents this Android host device;
 * never applied to external TVs, browsers, or remote clients.
 */
object AndroidLocalDeviceInspector {

    @Volatile
    private var cachedSnapshot: LocalDeviceHardwareSnapshot? = null

    @JvmStatic
    fun isSessionLocalFishbowlAndroid(session: JellyfinApiClient.SessionInfo): Boolean {
        val devId = session.deviceId.trim()
        if (devId.equals(JellyfinApiClient.FISHBOWL_DEVICE_ID, ignoreCase = true)) return true
        val clientLower = session.client.lowercase(Locale.ROOT)
        val devLower = session.deviceName.lowercase(Locale.ROOT)
        val modelLower = Build.MODEL.orEmpty().lowercase(Locale.ROOT)
        val ip = session.remoteEndPoint.orEmpty()
        val isLoopback = ip.startsWith("127.0.0.1") || ip.startsWith("[::1]") || ip == "::1" || ip.startsWith("localhost")
        if (!isLoopback) return false
        if (clientLower.contains("fishbowl")) return true
        if (modelLower.isNotBlank() && devLower.contains(modelLower)) return true
        val decoded = DeviceCapabilityAnalyzer.decodeBase64DeviceId(devId)?.lowercase(Locale.ROOT).orEmpty()
        return decoded.contains("android") && (modelLower.isNotBlank() && decoded.contains(modelLower))
    }

    @JvmStatic
    fun getOrInspect(context: Context): LocalDeviceHardwareSnapshot {
        cachedSnapshot?.let { return it }
        synchronized(this) {
            cachedSnapshot?.let { return it }
            val built = inspectHardware(context.applicationContext)
            cachedSnapshot = built
            return built
        }
    }

    private fun inspectHardware(context: Context): LocalDeviceHardwareSnapshot {
        val videoDecoders = LinkedHashMap<String, LocalVideoCodecProbe>()
        val otherVideos = LinkedHashSet<String>()
        val audioDecoders = LinkedHashMap<String, LocalAudioCodecProbe>()

        try {
            val codecInfos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            for (info in codecInfos) {
                if (info.isEncoder) continue
                val isHw = isHardwareAcceleratedCompat(info)
                for (mime in info.supportedTypes) {
                    val lowerMime = mime.lowercase(Locale.ROOT)
                    if (lowerMime.startsWith("video/")) {
                        val key = mapVideoMimeToKey(lowerMime)
                        val probe = buildVideoProbe(info, lowerMime, key ?: lowerMime, isHw)
                        if (key != null) {
                            val existing = videoDecoders[key]
                            if (existing == null || shouldReplaceVideo(existing, probe)) {
                                videoDecoders[key] = probe
                            }
                        } else {
                            otherVideos.add(lowerMime.removePrefix("video/").uppercase(Locale.ROOT))
                        }
                    } else if (lowerMime.startsWith("audio/")) {
                        val key = mapAudioMimeToKey(lowerMime) ?: continue
                        val probe = buildAudioProbe(info, lowerMime, key, isHw)
                        val existing = audioDecoders[key]
                        if (existing == null || shouldReplaceAudio(existing, probe)) {
                            audioDecoders[key] = probe
                        }
                    }
                }
            }
        } catch (_: Throwable) {}

        val passthrough = LinkedHashSet<String>()
        val outRates = LinkedHashSet<Int>()
        val bitDepths = LinkedHashSet<String>()
        var maxOutChannels: Int? = null
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                for (dev in devices) {
                    if (dev.type == AudioDeviceInfo.TYPE_TELEPHONY || dev.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                        continue
                    }
                    dev.channelCounts?.maxOrNull()?.let { c ->
                        if (c > 0 && (maxOutChannels == null || c > maxOutChannels!!)) maxOutChannels = c
                    }
                    dev.sampleRates?.forEach { r -> if (r > 0) outRates.add(r) }
                    dev.encodings?.forEach { enc ->
                        when (enc) {
                            AudioFormat.ENCODING_AC3 -> passthrough.add("ac3")
                            AudioFormat.ENCODING_E_AC3 -> passthrough.add("eac3")
                            AudioFormat.ENCODING_E_AC3_JOC -> {
                                passthrough.add("eac3")
                                passthrough.add("atmos")
                            }
                            AudioFormat.ENCODING_DOLBY_TRUEHD -> passthrough.add("truehd")
                            AudioFormat.ENCODING_DTS -> passthrough.add("dts")
                            AudioFormat.ENCODING_DTS_HD -> passthrough.add("dts-hd")
                            AudioFormat.ENCODING_PCM_16BIT -> bitDepths.add("16-bit")
                            AudioFormat.ENCODING_PCM_FLOAT -> bitDepths.add("32-bit float")
                            else -> {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && enc == AudioFormat.ENCODING_PCM_24BIT_PACKED) {
                                    bitDepths.add("24-bit")
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {}

        var nativeW: Int? = null
        var nativeH: Int? = null
        var maxW: Int? = null
        var maxH: Int? = null
        val resolutions = LinkedHashSet<String>()
        val refreshRates = LinkedHashSet<Double>()
        var hdr10: Boolean? = null
        var hdr10Plus: Boolean? = null
        var dv: Boolean? = null
        var hlg: Boolean? = null
        var wideGamut: Boolean? = null

        try {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val active = display.mode
                    if (active != null) {
                        nativeW = active.physicalWidth
                        nativeH = active.physicalHeight
                    }
                    for (mode in display.supportedModes) {
                        val w = mode.physicalWidth
                        val h = mode.physicalHeight
                        if (w > 0 && h > 0) {
                            resolutions.add("${w}x${h}")
                            if (maxW == null || (w.toLong() * h) > (maxW!!.toLong() * (maxH ?: 0))) {
                                maxW = w
                                maxH = h
                            }
                        }
                        if (mode.refreshRate > 1f) {
                            refreshRates.add(((mode.refreshRate * 10.0).roundToInt() / 10.0))
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    val hdr = display.hdrCapabilities
                    val types = hdr?.supportedHdrTypes?.toSet() ?: emptySet()
                    hdr10 = types.contains(Display.HdrCapabilities.HDR_TYPE_HDR10)
                    hlg = types.contains(Display.HdrCapabilities.HDR_TYPE_HLG)
                    dv = types.contains(Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION)
                    hdr10Plus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        types.contains(Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS)
                    } else {
                        null
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    wideGamut = display.isWideColorGamut
                }
            }
        } catch (_: Throwable) {}

        val sortedRates = refreshRates.sorted()
        val maxFps = sortedRates.maxOrNull()

        return LocalDeviceHardwareSnapshot(
            manufacturer = Build.MANUFACTURER.orEmpty().ifBlank { "Unknown" },
            model = Build.MODEL.orEmpty().ifBlank { "Unknown" },
            osVersion = Build.VERSION.RELEASE.orEmpty().ifBlank { "API ${Build.VERSION.SDK_INT}" },
            videoDecoders = videoDecoders,
            otherVideoCodecs = otherVideos.sorted(),
            audioDecoders = audioDecoders,
            passthroughEncodings = passthrough,
            maxOutputChannels = maxOutChannels,
            outputSampleRatesHz = outRates.sorted(),
            supportedBitDepths = bitDepths.toList(),
            nativeWidth = nativeW,
            nativeHeight = nativeH,
            maxWidth = maxW ?: nativeW,
            maxHeight = maxH ?: nativeH,
            supportedResolutions = resolutions.toList(),
            refreshRatesHz = sortedRates,
            maxFrameRate = maxFps,
            hdr10Supported = hdr10,
            hdr10PlusSupported = hdr10Plus,
            dolbyVisionSupported = dv,
            hlgSupported = hlg,
            wideColorGamut = wideGamut
        )
    }

    private fun isHardwareAcceleratedCompat(info: MediaCodecInfo): Boolean {
        val n = info.name.lowercase(Locale.ROOT)
        if (com.fishbowl.app.core.DeviceCapabilityModel.isSoftwareCodecName(n)) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val canon = info.canonicalName.orEmpty().lowercase(Locale.ROOT)
            info.isHardwareAccelerated && !info.isSoftwareOnly
                && !com.fishbowl.app.core.DeviceCapabilityModel.isSoftwareCodecName(canon)
        } else {
            !n.startsWith("omx.google.") && !n.startsWith("c2.android.")
        }
    }

    private fun buildVideoProbe(
        info: MediaCodecInfo,
        mime: String,
        canonicalKey: String,
        isHw: Boolean
    ): LocalVideoCodecProbe {
        var maxWidth: Int? = null
        var maxHeight: Int? = null
        var maxFps: Double? = null
        var maxProfile: String? = null
        var maxBitDepth: Int? = null
        try {
            val caps = info.getCapabilitiesForType(mime)
            val vc = caps?.videoCapabilities
            if (vc != null) {
                maxWidth = vc.supportedWidths.upper
                maxHeight = vc.supportedHeights.upper
                maxFps = vc.supportedFrameRates.upper.toDouble().takeIf { it > 0.0 }
            }
            val profiles = caps?.profileLevels
            if (profiles != null && profiles.isNotEmpty()) {
                var bestBits = 8
                for (pl in profiles) {
                    val label = mapProfileLabel(canonicalKey, pl.profile)
                    if (label != null) {
                        maxProfile = label
                        if (label.contains("10") || label.contains("Main10") || label.contains("HDR", ignoreCase = true)) {
                            bestBits = maxOf(bestBits, 10)
                        }
                        if (label.contains("12")) bestBits = maxOf(bestBits, 12)
                    }
                }
                maxBitDepth = bestBits
            }
        } catch (_: Throwable) {}
        return LocalVideoCodecProbe(
            canonicalKey = canonicalKey,
            mimeType = mime,
            isHardware = isHw,
            maxProfileLabel = maxProfile,
            maxBitDepth = maxBitDepth,
            maxWidth = maxWidth,
            maxHeight = maxHeight,
            maxFrameRate = maxFps
        )
    }

    private fun buildAudioProbe(
        info: MediaCodecInfo,
        mime: String,
        canonicalKey: String,
        isHw: Boolean
    ): LocalAudioCodecProbe {
        var maxCh: Int? = null
        val rates = ArrayList<Int>()
        try {
            val caps = info.getCapabilitiesForType(mime)
            val ac = caps?.audioCapabilities
            if (ac != null) {
                maxCh = ac.maxInputChannelCount.takeIf { it > 0 }
                ac.supportedSampleRates?.forEach { if (it > 0) rates.add(it) }
            }
        } catch (_: Throwable) {}
        return LocalAudioCodecProbe(
            canonicalKey = canonicalKey,
            mimeType = mime,
            isHardware = isHw,
            maxChannels = maxCh,
            sampleRatesHz = rates.distinct().sorted()
        )
    }

    private fun shouldReplaceVideo(existing: LocalVideoCodecProbe, candidate: LocalVideoCodecProbe): Boolean {
        if (candidate.isHardware && !existing.isHardware) return true
        if (candidate.isHardware == existing.isHardware) {
            val candArea = (candidate.maxWidth ?: 0).toLong() * (candidate.maxHeight ?: 0)
            val exArea = (existing.maxWidth ?: 0).toLong() * (existing.maxHeight ?: 0)
            return candArea > exArea
        }
        return false
    }

    private fun shouldReplaceAudio(existing: LocalAudioCodecProbe, candidate: LocalAudioCodecProbe): Boolean {
        if (candidate.isHardware && !existing.isHardware) return true
        return (candidate.maxChannels ?: 0) > (existing.maxChannels ?: 0)
    }

    private fun mapVideoMimeToKey(mime: String): String? = when {
        mime.contains("avc") -> "h264"
        mime.contains("hevc") -> "hevc"
        mime.contains("av01") -> "av1"
        mime.contains("vp9") -> "vp9"
        mime.contains("vp8") -> "vp8"
        mime.contains("mpeg2") -> "mpeg2"
        mime.contains("mp4v") -> "mpeg4"
        mime.contains("vc1") || mime.contains("wvc1") -> "vc1"
        else -> null
    }

    private fun mapAudioMimeToKey(mime: String): String? = when {
        mime.contains("mp4a-latm") || mime.contains("aac") -> "aac"
        mime.contains("mpeg") || mime.contains("mp3") -> "mp3"
        mime.contains("flac") -> "flac"
        mime.contains("alac") -> "alac"
        mime.contains("opus") -> "opus"
        mime.contains("vorbis") -> "vorbis"
        mime.contains("raw") -> "pcm"
        mime.contains("eac3-joc") -> "atmos"
        mime.contains("eac3") -> "eac3"
        mime.contains("ac3") -> "ac3"
        mime.contains("true-hd") || mime.contains("mlp") -> "truehd"
        mime.contains("dts.hd") -> "dts-hd"
        mime.contains("dts") -> "dts"
        else -> null
    }

    private fun mapProfileLabel(codecKey: String, profile: Int): String? {
        return when (codecKey) {
            "h264" -> when (profile) {
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline -> "Baseline"
                MediaCodecInfo.CodecProfileLevel.AVCProfileMain -> "Main"
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh -> "High"
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10 -> "High 10"
                else -> null
            }
            "hevc" -> when (profile) {
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain -> "Main (8-bit)"
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 -> "Main 10 (10-bit)"
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 -> "Main 10 HDR10"
                else -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus) {
                        "Main 10 HDR10+"
                    } else null
                }
            }
            "vp9" -> when (profile) {
                MediaCodecInfo.CodecProfileLevel.VP9Profile0 -> "Profile 0 (8-bit)"
                MediaCodecInfo.CodecProfileLevel.VP9Profile2 -> "Profile 2 (10-bit)"
                MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR -> "Profile 2 HDR (10-bit)"
                else -> null
            }
            "av1" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    when (profile) {
                        MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8 -> "Main 8-bit"
                        MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10 -> "Main 10-bit"
                        MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10 -> "Main 10 HDR10"
                        MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus -> "Main 10 HDR10+"
                        else -> null
                    }
                } else null
            }
            else -> null
        }
    }
}
