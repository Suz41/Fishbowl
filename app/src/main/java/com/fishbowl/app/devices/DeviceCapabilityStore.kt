package com.fishbowl.app.devices

import android.content.Context
import com.fishbowl.app.jellyfin.JellyfinApiClient
import org.json.JSONObject
import java.util.LinkedHashMap
import java.util.Locale

/**
 * Caches analyzed device capability reports keyed by device identity + client version,
 * persists observed playback telemetry per device, and stores optional user-confirmed
 * external device specs without ever storing tokens or Jellyfin credentials.
 */
object DeviceCapabilityStore {

    private const val PREFS_NAME = "fishbowl_device_caps"
    private const val KEY_PREFIX_USER_SPECS = "manual_specs_"
    private const val KEY_PREFIX_OBSERVED = "observed_caps_"
    private const val KEY_PREFIX_LAN_PROBE = "lan_probe_"
    private const val KEY_PREFIX_REMOTE_NATIVE = "remote_native_"
    private const val KEY_PREFIX_LAST_NATIVE_HW = "native_hw_"
    private const val KEY_PREFIX_LAST_JF_PB = "jf_pb_"
    private const val MAX_CACHED_REPORTS = 24
    private const val CACHE_TTL_MS = 5L * 60L * 1000L

    private val reportCache = object : LinkedHashMap<String, DeviceCapabilityReport>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DeviceCapabilityReport>?): Boolean {
            return size > MAX_CACHED_REPORTS
        }
    }

    private val deviceSnapshotCache = object : LinkedHashMap<String, DeviceCapabilitiesSnapshot>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DeviceCapabilitiesSnapshot>?): Boolean {
            return size > MAX_CACHED_REPORTS
        }
    }

    @JvmStatic
    @Synchronized
    fun getCachedDeviceSnapshot(
        identityKey: String,
        clientVersion: String,
        nowMs: Long = System.currentTimeMillis()
    ): DeviceCapabilitiesSnapshot? {
        val cached = deviceSnapshotCache[identityKey] ?: return null
        if (cached.clientVersion != clientVersion) return null
        if (nowMs - cached.generatedAtMs > CACHE_TTL_MS) return null
        return cached
    }

    @JvmStatic
    @Synchronized
    fun putCachedDeviceSnapshot(snapshot: DeviceCapabilitiesSnapshot) {
        deviceSnapshotCache[snapshot.identityKey] = snapshot
    }

    @JvmStatic
    @Synchronized
    fun getCachedReport(
        identityKey: String,
        clientVersion: String,
        sessionId: String,
        nowMs: Long = System.currentTimeMillis()
    ): DeviceCapabilityReport? {
        val cached = reportCache[identityKey] ?: return null
        if (cached.clientVersion != clientVersion) return null
        if (cached.sessionId != sessionId) return null
        if (nowMs - cached.generatedAtMs > CACHE_TTL_MS) return null
        return cached
    }

    @JvmStatic
    @Synchronized
    fun putCachedReport(report: DeviceCapabilityReport) {
        deviceSnapshotCache[report.identityKey] = report.deviceCapabilities
        reportCache[report.identityKey] = report
    }

    @JvmStatic
    @Synchronized
    fun invalidateDevice(identityKey: String) {
        deviceSnapshotCache.remove(identityKey)
        reportCache.remove(identityKey)
    }

    @JvmStatic
    @Synchronized
    fun clearMemoryCache() {
        deviceSnapshotCache.clear()
        reportCache.clear()
    }

    @JvmStatic
    fun loadUserConfirmedSpecs(context: Context?, deviceId: String): UserConfirmedDeviceSpecs? {
        if (context == null || deviceId.isBlank()) return null
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PREFIX_USER_SPECS + sanitizeKey(deviceId), null) ?: return null
            parseUserSpecsJson(deviceId, raw)
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun saveUserConfirmedSpecs(context: Context?, specs: UserConfirmedDeviceSpecs): Boolean {
        if (context == null || specs.deviceId.isBlank()) return false
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_PREFIX_USER_SPECS + sanitizeKey(specs.deviceId), serializeUserSpecs(specs)).apply()
            invalidateDevice(specs.deviceId.trim().lowercase())
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun clearUserConfirmedSpecs(context: Context?, deviceId: String) {
        if (context == null || deviceId.isBlank()) return
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().remove(KEY_PREFIX_USER_SPECS + sanitizeKey(deviceId)).apply()
            invalidateDevice(deviceId.trim().lowercase())
        } catch (_: Throwable) {}
    }

    @JvmStatic
    fun loadObservedCapabilities(
        context: Context?,
        deviceId: String,
        clientVersion: String?
    ): ObservedDeviceCapabilities? {
        if (context == null || deviceId.isBlank()) return null
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PREFIX_OBSERVED + sanitizeKey(deviceId), null) ?: return null
            val parsed = parseObservedJson(deviceId, raw) ?: return null
            val ver = clientVersion?.trim().orEmpty().ifEmpty { "Unknown" }
            if (parsed.clientVersion != ver) return null
            parsed
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun recordPlaybackObservation(context: Context?, session: JellyfinApiClient.SessionInfo) {
        if (context == null || session.deviceId.isBlank()) return
        val np = session.nowPlaying ?: return
        if (np.mediaStreams.isEmpty() && np.container.isNullOrBlank()) return
        try {
            val ver = session.applicationVersion?.trim().orEmpty().ifEmpty { "Unknown" }
            val existing = loadObservedCapabilities(context, session.deviceId, ver)
            val videoMap = LinkedHashMap<String, CapabilityStatus>(existing?.videoCodecs.orEmpty())
            val audioMap = LinkedHashMap<String, CapabilityStatus>(existing?.audioCodecs.orEmpty())
            val hdrMap = LinkedHashMap<String, CapabilityStatus>(existing?.hdrFormats.orEmpty())
            val subMap = LinkedHashMap<String, CapabilityStatus>(existing?.subtitleFormats.orEmpty())
            val contMap = LinkedHashMap<String, CapabilityStatus>(existing?.containers.orEmpty())

            val pm = session.playState?.playMethod?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val ti = session.transcodingInfo
            val isDirectPlay = pm == "directplay"
            val isDirectStream = pm == "directstream"
            val reasons = ti?.transcodeReasons.orEmpty()
            val srcVideo = np.mediaStreams.firstOrNull { it.type.equals("Video", ignoreCase = true) }
            val srcAudio = np.mediaStreams.firstOrNull { it.type.equals("Audio", ignoreCase = true) && it.isDefault }
                ?: np.mediaStreams.firstOrNull { it.type.equals("Audio", ignoreCase = true) }
            val srcSub = np.mediaStreams.firstOrNull { it.type.equals("Subtitle", ignoreCase = true) && it.isDefault }
                ?: np.mediaStreams.firstOrNull { it.type.equals("Subtitle", ignoreCase = true) }

            var changed = false
            val vKey = DeviceCapabilityAnalyzer.normalizeVideoCodecKey(srcVideo?.codec)
            if (vKey != null) {
                if (isDirectPlay || (isDirectStream && ti?.isVideoDirect != false)) {
                    if (videoMap[vKey] != CapabilityStatus.SUPPORTED) {
                        videoMap[vKey] = CapabilityStatus.SUPPORTED
                        changed = true
                    }
                } else if (ti?.isVideoDirect == false && reasons.any { it.equals("VideoCodecNotSupported", ignoreCase = true) }) {
                    if (videoMap[vKey] != CapabilityStatus.UNSUPPORTED) {
                        videoMap[vKey] = CapabilityStatus.UNSUPPORTED
                        changed = true
                    }
                }
            }

            if (isDirectPlay && srcVideo != null) {
                val range = "${srcVideo.videoRangeType.orEmpty()} ${srcVideo.videoRange.orEmpty()}".lowercase(Locale.ROOT)
                val hdrKey = when {
                    range.contains("hdr10+") || range.contains("hdr10plus") -> "hdr10plus"
                    range.contains("hdr10") -> "hdr10"
                    range.contains("dovi") || range.contains("dolby") -> "dolbyvision"
                    range.contains("hlg") -> "hlg"
                    range.isBlank() || range.contains("sdr") -> "sdr"
                    else -> null
                }
                if (hdrKey != null && hdrMap[hdrKey] != CapabilityStatus.SUPPORTED) {
                    hdrMap[hdrKey] = CapabilityStatus.SUPPORTED
                    changed = true
                }
            }

            val aKey = DeviceCapabilityAnalyzer.normalizeAudioCodecKey(srcAudio?.codec)
            if (aKey != null) {
                if (isDirectPlay || (isDirectStream && ti?.isAudioDirect != false) || ti?.isAudioDirect == true) {
                    if (audioMap[aKey] != CapabilityStatus.SUPPORTED) {
                        audioMap[aKey] = CapabilityStatus.SUPPORTED
                        changed = true
                    }
                } else if (ti?.isAudioDirect == false && reasons.any { it.equals("AudioCodecNotSupported", ignoreCase = true) }) {
                    if (audioMap[aKey] != CapabilityStatus.UNSUPPORTED) {
                        audioMap[aKey] = CapabilityStatus.UNSUPPORTED
                        changed = true
                    }
                }
            }

            val sKey = DeviceCapabilityAnalyzer.normalizeSubtitleFormatKey(srcSub?.codec)
            if (sKey != null) {
                if (reasons.any { it.contains("Subtitle", ignoreCase = true) }) {
                    if (subMap[sKey] != CapabilityStatus.PARTIAL) {
                        subMap[sKey] = CapabilityStatus.PARTIAL
                        changed = true
                    }
                } else if (isDirectPlay) {
                    if (subMap[sKey] != CapabilityStatus.SUPPORTED) {
                        subMap[sKey] = CapabilityStatus.SUPPORTED
                        changed = true
                    }
                }
            }

            val cKey = DeviceCapabilityAnalyzer.normalizeContainerKey(np.container)
            if (cKey != null && isDirectPlay && contMap[cKey] != CapabilityStatus.SUPPORTED) {
                contMap[cKey] = CapabilityStatus.SUPPORTED
                changed = true
            } else if (cKey != null && (isDirectStream || reasons.any { it.equals("ContainerNotSupported", ignoreCase = true) })) {
                if (contMap[cKey] == null) {
                    contMap[cKey] = CapabilityStatus.PARTIAL
                    changed = true
                }
            }

            val summary = "${np.name} (${session.playState?.playMethod ?: "Played"})"
            if (changed || existing?.lastMediaSummary != summary) {
                val updated = ObservedDeviceCapabilities(
                    deviceId = session.deviceId,
                    clientVersion = ver,
                    videoCodecs = videoMap,
                    audioCodecs = audioMap,
                    hdrFormats = hdrMap,
                    subtitleFormats = subMap,
                    containers = contMap,
                    lastMediaSummary = summary,
                    updatedAtMs = System.currentTimeMillis()
                )
                saveObservedCapabilities(context, updated)
            }
        } catch (_: Throwable) {}
    }

    @JvmStatic
    fun saveObservedCapabilities(context: Context?, observed: ObservedDeviceCapabilities): Boolean {
        if (context == null || observed.deviceId.isBlank()) return false
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_PREFIX_OBSERVED + sanitizeKey(observed.deviceId), serializeObserved(observed)).apply()
            // Observed playback history is stored separately and must never invalidate or overwrite
            // cached Device & Display capability snapshots.
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun saveLanProbeResult(context: Context?, deviceIdOrIp: String, result: LanDeviceProbeResult): Boolean {
        if (context == null || deviceIdOrIp.isBlank() || result.protocolSources.isEmpty()) return false
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_PREFIX_LAN_PROBE + sanitizeKey(deviceIdOrIp), serializeLanProbe(result)).apply()
            invalidateDevice(deviceIdOrIp.trim().lowercase())
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun loadLanProbeResult(context: Context?, deviceIdOrIp: String): LanDeviceProbeResult? {
        if (context == null || deviceIdOrIp.isBlank()) return null
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PREFIX_LAN_PROBE + sanitizeKey(deviceIdOrIp), null) ?: return null
            parseLanProbeJson(raw)
        } catch (_: Throwable) {
            null
        }
    }

    internal fun serializeLanProbe(r: LanDeviceProbeResult): String {
        val obj = JSONObject()
        obj.put("ip", r.ip)
        obj.put("friendlyName", r.friendlyName)
        obj.put("manufacturer", r.manufacturer)
        obj.put("model", r.model)
        obj.put("os", r.os)
        obj.put("protocolSources", org.json.JSONArray(r.protocolSources))
        r.reportedResolution?.let { obj.put("reportedResolution", it) }
        obj.put("videoCodecs", encodeStatusMap(r.videoCodecs))
        obj.put("audioCodecs", encodeStatusMap(r.audioCodecs))
        obj.put("hdrFormats", encodeStatusMap(r.hdrFormats))
        obj.put("containers", encodeStatusMap(r.containers))
        return obj.toString()
    }

    internal fun parseLanProbeJson(raw: String): LanDeviceProbeResult? {
        return try {
            val obj = JSONObject(raw)
            val protoArr = obj.optJSONArray("protocolSources")
            val protos = ArrayList<String>()
            if (protoArr != null) {
                for (i in 0 until protoArr.length()) {
                    val p = protoArr.optString(i, "").trim()
                    if (p.isNotEmpty()) protos.add(p)
                }
            }
            LanDeviceProbeResult(
                ip = obj.optString("ip", ""),
                friendlyName = obj.optString("friendlyName", ""),
                manufacturer = obj.optString("manufacturer", "Unknown"),
                model = obj.optString("model", "Unknown"),
                os = obj.optString("os", "Unknown"),
                protocolSources = protos,
                reportedResolution = obj.optString("reportedResolution", "").takeIf { it.isNotEmpty() },
                videoCodecs = decodeStatusMap(obj.optJSONObject("videoCodecs")),
                audioCodecs = decodeStatusMap(obj.optJSONObject("audioCodecs")),
                hdrFormats = decodeStatusMap(obj.optJSONObject("hdrFormats")),
                containers = decodeStatusMap(obj.optJSONObject("containers"))
            )
        } catch (_: Throwable) {
            null
        }
    }

    internal fun serializeObserved(obs: ObservedDeviceCapabilities): String {
        val obj = JSONObject()
        obj.put("deviceId", obs.deviceId)
        obj.put("clientVersion", obs.clientVersion)
        obj.put("updatedAtMs", obs.updatedAtMs)
        obs.lastMediaSummary?.takeIf { it.isNotBlank() }?.let { obj.put("lastMediaSummary", it) }
        obj.put("videoCodecs", encodeStatusMap(obs.videoCodecs))
        obj.put("audioCodecs", encodeStatusMap(obs.audioCodecs))
        obj.put("hdrFormats", encodeStatusMap(obs.hdrFormats))
        obj.put("subtitleFormats", encodeStatusMap(obs.subtitleFormats))
        obj.put("containers", encodeStatusMap(obs.containers))
        return obj.toString()
    }

    internal fun parseObservedJson(deviceId: String, raw: String): ObservedDeviceCapabilities? {
        return try {
            val obj = JSONObject(raw)
            ObservedDeviceCapabilities(
                deviceId = deviceId,
                clientVersion = obj.optString("clientVersion", "Unknown"),
                videoCodecs = decodeStatusMap(obj.optJSONObject("videoCodecs")),
                audioCodecs = decodeStatusMap(obj.optJSONObject("audioCodecs")),
                hdrFormats = decodeStatusMap(obj.optJSONObject("hdrFormats")),
                subtitleFormats = decodeStatusMap(obj.optJSONObject("subtitleFormats")),
                containers = decodeStatusMap(obj.optJSONObject("containers")),
                lastMediaSummary = obj.optString("lastMediaSummary", "").trim().takeIf { it.isNotEmpty() },
                updatedAtMs = obj.optLong("updatedAtMs", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }

    internal fun serializeUserSpecs(specs: UserConfirmedDeviceSpecs): String {
        val obj = JSONObject()
        obj.put("deviceId", specs.deviceId)
        obj.put("updatedAtMs", specs.updatedAtMs)
        specs.maxResolution?.takeIf { it.isNotBlank() }?.let { obj.put("maxResolution", it) }
        specs.passthroughSummary?.takeIf { it.isNotBlank() }?.let { obj.put("passthroughSummary", it) }
        specs.notes?.takeIf { it.isNotBlank() }?.let { obj.put("notes", it) }
        obj.put("videoCodecs", encodeStatusMap(specs.videoCodecs))
        obj.put("audioCodecs", encodeStatusMap(specs.audioCodecs))
        obj.put("hdrFormats", encodeStatusMap(specs.hdrFormats))
        obj.put("subtitleFormats", encodeStatusMap(specs.subtitleFormats))
        obj.put("containers", encodeStatusMap(specs.containers))
        return obj.toString()
    }

    internal fun parseUserSpecsJson(deviceId: String, raw: String): UserConfirmedDeviceSpecs? {
        return try {
            val obj = JSONObject(raw)
            UserConfirmedDeviceSpecs(
                deviceId = deviceId,
                videoCodecs = decodeStatusMap(obj.optJSONObject("videoCodecs")),
                audioCodecs = decodeStatusMap(obj.optJSONObject("audioCodecs")),
                hdrFormats = decodeStatusMap(obj.optJSONObject("hdrFormats")),
                subtitleFormats = decodeStatusMap(obj.optJSONObject("subtitleFormats")),
                containers = decodeStatusMap(obj.optJSONObject("containers")),
                maxResolution = obj.optString("maxResolution", "").trim().takeIf { it.isNotEmpty() },
                passthroughSummary = obj.optString("passthroughSummary", "").trim().takeIf { it.isNotEmpty() },
                notes = obj.optString("notes", "").trim().takeIf { it.isNotEmpty() },
                updatedAtMs = obj.optLong("updatedAtMs", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun encodeStatusMap(map: Map<String, CapabilityStatus>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v.name)
        return obj
    }

    private fun decodeStatusMap(obj: JSONObject?): Map<String, CapabilityStatus> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, CapabilityStatus>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val name = obj.optString(k, "")
            val st = CapabilityStatus.values().firstOrNull { it.name == name } ?: continue
            out[k] = st
        }
        return out
    }

    @JvmStatic
    fun saveRemoteNativeReport(context: Context?, report: RemoteNativeDeviceReport): Boolean {
        if (context == null || report.deviceId.isBlank()) return false
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val sid = report.sessionId?.takeIf { it.isNotBlank() }
            if (sid != null) {
                val existingBySession = loadRemoteNativeReport(context, sid)
                if (existingBySession != null &&
                    !existingBySession.deviceId.equals(report.deviceId, ignoreCase = true)
                ) {
                    // Prevent one device's report from overwriting another device's session record.
                    return false
                }
            }
            val json = RemoteCapabilityReceiver.serializeReportJson(report)
            val editor = prefs.edit().putString(KEY_PREFIX_REMOTE_NATIVE + sanitizeKey(report.deviceId), json)
            if (sid != null) {
                editor.putString(KEY_PREFIX_REMOTE_NATIVE + sanitizeKey(sid), json)
            }
            editor.apply()
            invalidateDevice(report.deviceId.trim().lowercase(Locale.ROOT))
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun loadRemoteNativeReport(context: Context?, deviceOrSessionId: String): RemoteNativeDeviceReport? {
        if (context == null || deviceOrSessionId.isBlank()) return null
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PREFIX_REMOTE_NATIVE + sanitizeKey(deviceOrSessionId), null) ?: return null
            val obj = JSONObject(raw)
            val parsed = RemoteCapabilityReceiver.parseAndValidateReportJson(raw, obj.optLong("reportedAtMs", 0L))
            parsed
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun saveLastNativeHardwareInfo(context: Context?, deviceId: String, info: NativeHardwareInfo): Boolean {
        if (context == null || deviceId.isBlank()) return false
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_PREFIX_LAST_NATIVE_HW + sanitizeKey(deviceId), serializeNativeHw(info)).apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun loadLastNativeHardwareInfo(context: Context?, deviceId: String): NativeHardwareInfo? {
        if (context == null || deviceId.isBlank()) return null
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PREFIX_LAST_NATIVE_HW + sanitizeKey(deviceId), null) ?: return null
            parseNativeHwJson(deviceId, raw)
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun saveLastJellyfinPlaybackInfo(context: Context?, deviceId: String, info: JellyfinPlaybackInfo): Boolean {
        if (context == null || deviceId.isBlank()) return false
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_PREFIX_LAST_JF_PB + sanitizeKey(deviceId), serializeJellyfinPlayback(info)).apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun loadLastJellyfinPlaybackInfo(context: Context?, deviceId: String): JellyfinPlaybackInfo? {
        if (context == null || deviceId.isBlank()) return null
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PREFIX_LAST_JF_PB + sanitizeKey(deviceId), null) ?: return null
            parseJellyfinPlaybackJson(deviceId, raw)
        } catch (_: Throwable) {
            null
        }
    }

    private fun serializeNativeHw(info: NativeHardwareInfo): String {
        val obj = JSONObject()
        obj.put("deviceId", info.deviceId)
        obj.put("detectedAtMs", info.detectedAtMs)
        obj.put("isLocalHost", info.isLocalHost)
        obj.put("source", info.source.name)
        obj.put("sourceDetail", info.sourceDetail)
        obj.put("manufacturer", info.manufacturer)
        obj.put("model", info.model)
        obj.put("osName", info.osName)
        obj.put("osVersion", info.osVersion)
        obj.put("physicalDisplayResolution", info.physicalDisplayResolution)
        obj.put("currentDisplayResolution", info.currentDisplayResolution)
        obj.put("supportedRefreshRates", info.supportedRefreshRates)
        obj.put("hdrSupported", info.hdrSupported.name)
        obj.put("hdr10", info.hdr10.name)
        obj.put("hdr10Plus", info.hdr10Plus.name)
        obj.put("dolbyVision", info.dolbyVision.name)
        obj.put("hlg", info.hlg.name)
        obj.put("displayColourModes", info.displayColourModes)
        obj.put("colourDepth", info.colourDepth)
        obj.put("wideColorGamut", info.wideColorGamut.name)
        obj.put("hardwareVideoDecoders", encodeDecoders(info.hardwareVideoDecoders))
        obj.put("hardwareAudioDecoders", encodeDecoders(info.hardwareAudioDecoders))
        obj.put("audioOutputCapabilities", info.audioOutputCapabilities)
        info.firmwareVersion?.let { obj.put("firmwareVersion", it) }
        info.panelTypeLabel?.let { obj.put("panelTypeLabel", it) }
        info.notes?.let { obj.put("notes", it) }
        info.oshiHardware?.let { obj.put("oshiHardware", encodeOshiSnapshot(it)) }
        return obj.toString()
    }

    private fun parseNativeHwJson(deviceId: String, raw: String): NativeHardwareInfo? {
        return try {
            val obj = JSONObject(raw)
            val src = CapabilitySource.values().firstOrNull { it.name == obj.optString("source") } ?: CapabilitySource.NOT_EXPOSED
            fun parseSup(k: String) = VerifiedSupport.values().firstOrNull { it.name == obj.optString(k) } ?: VerifiedSupport.NOT_EXPOSED
            NativeHardwareInfo(
                deviceId = obj.optString("deviceId", deviceId),
                detectedAtMs = obj.optLong("detectedAtMs", 0L),
                isLocalHost = obj.optBoolean("isLocalHost", false),
                source = src,
                sourceDetail = obj.optString("sourceDetail", NativeDeviceDetector.NOT_EXPOSED),
                manufacturer = obj.optString("manufacturer", NativeDeviceDetector.NOT_EXPOSED),
                model = obj.optString("model", NativeDeviceDetector.NOT_EXPOSED),
                osName = obj.optString("osName", NativeDeviceDetector.NOT_EXPOSED),
                osVersion = obj.optString("osVersion", NativeDeviceDetector.NOT_EXPOSED),
                physicalDisplayResolution = obj.optString("physicalDisplayResolution", NativeDeviceDetector.NOT_EXPOSED),
                currentDisplayResolution = obj.optString("currentDisplayResolution", NativeDeviceDetector.NOT_EXPOSED),
                supportedRefreshRates = obj.optString("supportedRefreshRates", NativeDeviceDetector.NOT_EXPOSED),
                hdrSupported = parseSup("hdrSupported"),
                hdr10 = parseSup("hdr10"),
                hdr10Plus = parseSup("hdr10Plus"),
                dolbyVision = parseSup("dolbyVision"),
                hlg = parseSup("hlg"),
                displayColourModes = obj.optString("displayColourModes", NativeDeviceDetector.NOT_EXPOSED),
                colourDepth = obj.optString("colourDepth", NativeDeviceDetector.NOT_EXPOSED),
                wideColorGamut = parseSup("wideColorGamut"),
                hardwareVideoDecoders = decodeDecoders(obj.optJSONArray("hardwareVideoDecoders")),
                hardwareAudioDecoders = decodeDecoders(obj.optJSONArray("hardwareAudioDecoders")),
                audioOutputCapabilities = obj.optString("audioOutputCapabilities", NativeDeviceDetector.NOT_EXPOSED),
                firmwareVersion = obj.optString("firmwareVersion", "").takeIf { it.isNotEmpty() },
                panelTypeLabel = obj.optString("panelTypeLabel", "").takeIf { it.isNotEmpty() },
                notes = obj.optString("notes", "").takeIf { it.isNotEmpty() },
                oshiHardware = obj.optJSONObject("oshiHardware")?.let { decodeOshiSnapshot(it) }
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun encodeOshiSnapshot(s: OshiHardwareSnapshot): JSONObject {
        val obj = JSONObject()
        obj.put("detectedAtMs", s.detectedAtMs)
        obj.put("available", s.available)
        obj.put("status", s.status.name)
        obj.put("providerLabel", s.providerLabel)
        obj.put("errors", org.json.JSONArray(s.errors))
        val entriesObj = JSONObject()
        for (e in s.allEntries()) {
            val eo = JSONObject()
            eo.put("key", e.key)
            eo.put("label", e.label)
            eo.put("value", e.value)
            eo.put("status", e.status.name)
            eo.put("provider", e.provider)
            entriesObj.put(e.key, eo)
        }
        obj.put("entries", entriesObj)
        return obj
    }

    private fun decodeOshiSnapshot(obj: JSONObject): OshiHardwareSnapshot? {
        return try {
            val status = HardwareFieldStatus.values().firstOrNull { it.name == obj.optString("status") }
                ?: HardwareFieldStatus.DETECTION_FAILED
            val provider = obj.optString("providerLabel", OshiHardwareInspector.PROVIDER_LABEL)
            val errArr = obj.optJSONArray("errors")
            val errs = ArrayList<String>()
            if (errArr != null) {
                for (i in 0 until errArr.length()) {
                    val s = errArr.optString(i, "").trim()
                    if (s.isNotEmpty()) errs.add(s)
                }
            }
            val entriesObj = obj.optJSONObject("entries")
            fun entry(key: String, label: String): HardwareFieldEntry {
                val eo = entriesObj?.optJSONObject(key) ?: return HardwareFieldEntry(
                    key, label, HardwareFieldStatus.NOT_EXPOSED.label, HardwareFieldStatus.NOT_EXPOSED, provider
                )
                val st = HardwareFieldStatus.values().firstOrNull { it.name == eo.optString("status") }
                    ?: HardwareFieldStatus.NOT_EXPOSED
                return HardwareFieldEntry(
                    key = key,
                    label = eo.optString("label", label),
                    value = eo.optString("value", st.label),
                    status = st,
                    provider = eo.optString("provider", provider)
                )
            }
            OshiHardwareSnapshot(
                detectedAtMs = obj.optLong("detectedAtMs", 0L),
                available = obj.optBoolean("available", false),
                status = status,
                providerLabel = provider,
                errors = errs,
                cpuManufacturer = entry("cpu_vendor", "CPU Manufacturer"),
                cpuModel = entry("cpu_model", "Processor Model"),
                cpuArchitecture = entry("cpu_arch", "CPU Architecture"),
                cpuCoreCounts = entry("cpu_cores", "CPU Cores"),
                cpuFrequency = entry("cpu_freq", "CPU Frequency"),
                cpuIdentifier = entry("cpu_id", "CPU Identifier"),
                memoryTotal = entry("mem_total", "Total Physical Memory"),
                memoryAvailable = entry("mem_avail", "Available Memory"),
                memoryUsage = entry("mem_usage", "Memory Usage"),
                kernelVersion = entry("os_kernel", "Linux Kernel Version"),
                osNameAndVersion = entry("os_name", "OS Name & Version"),
                osArchitecture = entry("os_arch", "OS Architecture"),
                systemUptime = entry("os_uptime", "System Uptime"),
                physicalDisks = entry("storage_disks", "Physical Disks"),
                filesystems = entry("storage_fs", "Filesystems"),
                totalAndAvailableStorage = entry("storage_totals", "Total / Available Storage"),
                networkInterfaces = entry("net_ifaces", "Network Interfaces"),
                macAddresses = entry("net_mac", "MAC Addresses"),
                linkSpeeds = entry("net_speed", "Link Speeds"),
                usbDevices = entry("hw_usb", "USB Devices"),
                graphicsAndDisplay = entry("hw_gpu", "Graphics / Display Devices")
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun encodeDecoders(list: List<HardwareDecoderInfo>): org.json.JSONArray {
        val arr = org.json.JSONArray()
        for (d in list) {
            val o = JSONObject()
            o.put("canonicalKey", d.canonicalKey)
            o.put("mimeType", d.mimeType)
            o.put("isHardware", d.isHardware)
            d.maxProfile?.let { o.put("maxProfile", it) }
            d.maxBitDepth?.let { o.put("maxBitDepth", it) }
            d.maxWidth?.let { o.put("maxWidth", it) }
            d.maxHeight?.let { o.put("maxHeight", it) }
            d.maxFrameRate?.let { o.put("maxFrameRate", it) }
            arr.put(o)
        }
        return arr
    }

    private fun decodeDecoders(arr: org.json.JSONArray?): List<HardwareDecoderInfo> {
        if (arr == null) return emptyList()
        val out = ArrayList<HardwareDecoderInfo>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                HardwareDecoderInfo(
                    canonicalKey = o.optString("canonicalKey", ""),
                    mimeType = o.optString("mimeType", ""),
                    isHardware = o.optBoolean("isHardware", true),
                    maxProfile = o.optString("maxProfile", "").takeIf { it.isNotEmpty() },
                    maxBitDepth = if (o.has("maxBitDepth") && !o.isNull("maxBitDepth")) o.optInt("maxBitDepth") else null,
                    maxWidth = if (o.has("maxWidth") && !o.isNull("maxWidth")) o.optInt("maxWidth") else null,
                    maxHeight = if (o.has("maxHeight") && !o.isNull("maxHeight")) o.optInt("maxHeight") else null,
                    maxFrameRate = if (o.has("maxFrameRate") && !o.isNull("maxFrameRate")) o.optDouble("maxFrameRate") else null
                )
            )
        }
        return out
    }

    private fun serializeJellyfinPlayback(info: JellyfinPlaybackInfo): String {
        val obj = JSONObject()
        obj.put("deviceId", info.deviceId)
        obj.put("sessionId", info.sessionId)
        obj.put("fetchedAtMs", info.fetchedAtMs)
        obj.put("clientDeviceName", info.clientDeviceName)
        obj.put("clientAppName", info.clientAppName)
        obj.put("clientAppVersion", info.clientAppVersion)
        obj.put("connectedUsername", info.connectedUsername)
        obj.put("hasActivePlayback", info.hasActivePlayback)
        obj.put("playbackState", info.playbackState)
        obj.put("mediaTitle", info.mediaTitle)
        obj.put("sourceVideoResolution", info.sourceVideoResolution)
        obj.put("videoCodec", info.videoCodec)
        obj.put("mediaHdrFormat", info.mediaHdrFormat)
        obj.put("audioCodecAndChannels", info.audioCodecAndChannels)
        obj.put("subtitleFormat", info.subtitleFormat)
        obj.put("selectedSubtitleTrack", info.selectedSubtitleTrack)
        obj.put("playMethod", info.playMethod)
        obj.put("actualOutputResolution", info.actualOutputResolution)
        obj.put("transcodingReason", info.transcodingReason)
        info.transcodingProgress?.let { obj.put("transcodingProgress", it) }
        obj.put("playbackPosition", info.playbackPosition)
        obj.put("playbackDuration", info.playbackDuration)
        obj.put("progressPermille", info.progressPermille)
        obj.put("sourceContainer", info.sourceContainer)
        info.advertisedProfileSummary?.let { obj.put("advertisedProfileSummary", it) }
        return obj.toString()
    }

    private fun parseJellyfinPlaybackJson(deviceId: String, raw: String): JellyfinPlaybackInfo? {
        return try {
            val obj = JSONObject(raw)
            JellyfinPlaybackInfo(
                deviceId = obj.optString("deviceId", deviceId),
                sessionId = obj.optString("sessionId", ""),
                fetchedAtMs = obj.optLong("fetchedAtMs", 0L),
                clientDeviceName = obj.optString("clientDeviceName", "Unknown"),
                clientAppName = obj.optString("clientAppName", "Unknown"),
                clientAppVersion = obj.optString("clientAppVersion", "Unknown"),
                connectedUsername = obj.optString("connectedUsername", "Unknown"),
                hasActivePlayback = obj.optBoolean("hasActivePlayback", false),
                playbackState = obj.optString("playbackState", "Unknown"),
                mediaTitle = obj.optString("mediaTitle", "Nothing Playing"),
                sourceVideoResolution = obj.optString("sourceVideoResolution", "Unknown"),
                videoCodec = obj.optString("videoCodec", "Unknown"),
                mediaHdrFormat = obj.optString("mediaHdrFormat", NativeDeviceDetector.NOT_EXPOSED),
                audioCodecAndChannels = obj.optString("audioCodecAndChannels", "Unknown"),
                subtitleFormat = obj.optString("subtitleFormat", "None"),
                selectedSubtitleTrack = obj.optString("selectedSubtitleTrack", "None"),
                playMethod = obj.optString("playMethod", "Unknown"),
                actualOutputResolution = obj.optString("actualOutputResolution", NativeDeviceDetector.NOT_EXPOSED),
                transcodingReason = obj.optString("transcodingReason", "None"),
                transcodingProgress = obj.optString("transcodingProgress", "").takeIf { it.isNotEmpty() },
                playbackPosition = obj.optString("playbackPosition", "00:00:00"),
                playbackDuration = obj.optString("playbackDuration", "Unknown"),
                progressPermille = obj.optInt("progressPermille", 0),
                sourceContainer = obj.optString("sourceContainer", "Unknown"),
                advertisedProfileSummary = obj.optString("advertisedProfileSummary", "").takeIf { it.isNotEmpty() },
                staleFromCache = true
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun sanitizeKey(raw: String): String {
        return raw.trim().lowercase().replace(Regex("[^a-z0-9_\\-]"), "_")
    }
}
