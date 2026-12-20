package com.fishbowl.app.devices

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.view.Display
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Native, Jellyfin-independent display and LAN TV/device capability probe engine.
 * 1. Inspects all physical/external/wireless Android displays (HDMI, USB-C DP, Miracast)
 *    plus AudioDeviceInfo sinks and local MediaCodec decoders.
 * 2. Discovers and probes LAN Smart TVs/devices directly using standard local protocols:
 *    SSDP/UPnP/DLNA ConnectionManager:GetProtocolInfo, Samsung Tizen :8001/api/v2/,
 *    Roku ECP :8060/query/device-info, and Google Cast / Android TV :8008/setup/eureka_info.
 * Never fabricates unsupported specs and strictly validates LAN IPv4 targets.
 */
object NativeDisplayProbeEngine {

    private const val SSDP_ADDRESS = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val HTTP_CONNECT_TIMEOUT_MS = 1800
    private const val HTTP_READ_TIMEOUT_MS = 2200

    @JvmStatic
    fun inspectAllAndroidDisplays(context: Context): LocalDisplaysSnapshot {
        val displays = ArrayList<ConnectedDisplayInfo>()
        try {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val rawDisplays = dm?.displays ?: emptyArray()
            for (d in rawDisplays) {
                displays.add(readDisplayInfo(d))
            }
        } catch (_: Throwable) {}

        val sinks = ArrayList<AudioSinkInfo>()
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                for (dev in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    if (dev.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE || dev.type == AudioDeviceInfo.TYPE_TELEPHONY) {
                        continue
                    }
                    val encodings = ArrayList<String>()
                    dev.encodings?.forEach { enc ->
                        when (enc) {
                            AudioFormat.ENCODING_AC3 -> encodings.add("AC3")
                            AudioFormat.ENCODING_E_AC3 -> encodings.add("E-AC3")
                            AudioFormat.ENCODING_E_AC3_JOC -> encodings.add("E-AC3 JOC (Atmos)")
                            AudioFormat.ENCODING_DOLBY_TRUEHD -> encodings.add("Dolby TrueHD")
                            AudioFormat.ENCODING_DTS -> encodings.add("DTS")
                            AudioFormat.ENCODING_DTS_HD -> encodings.add("DTS-HD")
                            AudioFormat.ENCODING_PCM_16BIT -> encodings.add("PCM 16-bit")
                            AudioFormat.ENCODING_PCM_FLOAT -> encodings.add("PCM Float")
                            else -> {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && enc == AudioFormat.ENCODING_PCM_24BIT_PACKED) {
                                    encodings.add("PCM 24-bit")
                                }
                            }
                        }
                    }
                    val maxCh = dev.channelCounts?.maxOrNull()?.takeIf { it > 0 }
                    val rates = dev.sampleRates?.filter { it > 0 }?.distinct()?.sorted().orEmpty()
                    sinks.add(
                        AudioSinkInfo(
                            productName = dev.productName?.toString()?.trim().takeIf { !it.isNullOrEmpty() } ?: mapAudioTypeLabel(dev.type),
                            typeLabel = mapAudioTypeLabel(dev.type),
                            maxChannels = maxCh,
                            sampleRatesHz = rates,
                            encodings = encodings.distinct()
                        )
                    )
                }
            }
        } catch (_: Throwable) {}

        val localHw = AndroidLocalDeviceInspector.getOrInspect(context)
        return LocalDisplaysSnapshot(displays, sinks, localHw)
    }

    private fun readDisplayInfo(d: Display): ConnectedDisplayInfo {
        var nativeRes = "Unknown"
        var maxRes = "Unknown"
        val resSet = LinkedHashSet<String>()
        val ratesSet = LinkedHashSet<Double>()
        var maxArea = 0L

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val active = d.mode
            if (active != null && active.physicalWidth > 0 && active.physicalHeight > 0) {
                nativeRes = "${active.physicalWidth}x${active.physicalHeight}"
            }
            for (m in d.supportedModes) {
                val w = m.physicalWidth
                val h = m.physicalHeight
                if (w > 0 && h > 0) {
                    resSet.add("${w}x${h}")
                    val area = w.toLong() * h
                    if (area > maxArea) {
                        maxArea = area
                        maxRes = "${w}x${h}"
                    }
                }
                if (m.refreshRate > 1f) {
                    ratesSet.add((m.refreshRate * 10.0).roundToInt() / 10.0)
                }
            }
        }
        if (maxRes == "Unknown") maxRes = nativeRes

        var hdr10: Boolean? = null
        var hdr10Plus: Boolean? = null
        var dv: Boolean? = null
        var hlg: Boolean? = null
        var maxNits: Float? = null
        var minNits: Float? = null
        var wideGamut: Boolean? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            @Suppress("DEPRECATION")
            val hdr = d.hdrCapabilities
            if (hdr != null) {
                @Suppress("DEPRECATION")
                val types = hdr.supportedHdrTypes?.toSet().orEmpty()
                hdr10 = types.contains(Display.HdrCapabilities.HDR_TYPE_HDR10)
                hlg = types.contains(Display.HdrCapabilities.HDR_TYPE_HLG)
                dv = types.contains(Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION)
                hdr10Plus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    types.contains(Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS)
                } else null
                maxNits = hdr.desiredMaxLuminance.takeIf { it > 0f }
                minNits = hdr.desiredMinLuminance.takeIf { it >= 0f && it < 100f }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            wideGamut = d.isWideColorGamut
        }

        val nameLower = d.name.orEmpty().lowercase(Locale.ROOT)
        val typeLabel = when {
            d.displayId == Display.DEFAULT_DISPLAY -> "Built-in Display"
            nameLower.contains("hdmi") || nameLower.contains("external") || nameLower.contains("dp") -> "HDMI / External"
            nameLower.contains("wifi") || nameLower.contains("miracast") || nameLower.contains("wireless") || nameLower.contains("cast") -> "Wireless Display"
            else -> "Secondary / Virtual"
        }

        return ConnectedDisplayInfo(
            displayId = d.displayId,
            name = d.name.orEmpty().ifBlank { "Display #${d.displayId}" },
            isDefault = d.displayId == Display.DEFAULT_DISPLAY,
            typeLabel = typeLabel,
            nativeResolution = nativeRes,
            maxResolution = maxRes,
            supportedResolutions = resSet.toList(),
            refreshRatesHz = ratesSet.sorted(),
            hdr10 = hdr10,
            hdr10Plus = hdr10Plus,
            dolbyVision = dv,
            hlg = hlg,
            wideColorGamut = wideGamut,
            maxLuminanceNits = maxNits,
            minLuminanceNits = minNits
        )
    }

    private fun mapAudioTypeLabel(type: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return "Audio Output"
        return when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Built-in Speaker"
            AudioDeviceInfo.TYPE_HDMI -> "HDMI"
            AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI ARC"
            AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI eARC"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Audio"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Audio"
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Optical / Digital"
            else -> "Audio Output"
        }
    }

    /** Validates that target IP is strictly a local/LAN/VPN/loopback IPv4 address. */
    @JvmStatic
    fun isAllowedLanTargetIp(rawIp: String?): Boolean {
        val ip = rawIp?.trim().orEmpty()
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        val b0 = octets[0]
        val b1 = octets[1]
        return b0 == 10 ||
            (b0 == 172 && b1 in 16..31) ||
            (b0 == 192 && b1 == 168) ||
            (b0 == 100 && b1 in 64..127) ||
            (b0 == 169 && b1 == 254) ||
            b0 == 127
    }

    /**
     * Discovers TVs / DLNA Renderers / Cast / Roku devices across Wi-Fi, Hotspot (SoftAP),
     * and USB Tethering interfaces. Combines:
     * 1. Per-interface SSDP M-SEARCH multicast (avoids Android dropping default multicast on hotspot).
     * 2. Reading ARP neighbor entries when readable.
     * 3. Fast bounded TCP probe of TV ports (8001, 8008, 8060) on active private /24 subnets.
     */
    @JvmStatic
    @JvmOverloads
    fun discoverLanDevices(timeoutMs: Int = 2500, localSubnetIps: List<String> = emptyList()): List<LanDeviceProbeResult> {
        val locationsByIp = ConcurrentHashMap<String, MutableSet<String>>()
        val candidateIps = LinkedHashSet<String>()

        // 1. Per-interface SSDP M-SEARCH multicast
        val searchMsg = buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 2\r\n")
            append("ST: ssdp:all\r\n\r\n")
        }.toByteArray(StandardCharsets.UTF_8)

        val group = try {
            InetAddress.getByName(SSDP_ADDRESS)
        } catch (_: Throwable) {
            null
        }
        val activeIfaces = listUsableMulticastInterfaces()
        if (group != null) {
            val ifacesToTry: List<NetworkInterface?> = if (activeIfaces.isNotEmpty()) activeIfaces else listOf(null)
            for (iface in ifacesToTry) {
                var sock: MulticastSocket? = null
                try {
                    sock = MulticastSocket().apply {
                        soTimeout = 450
                        if (iface != null) {
                            try {
                                networkInterface = iface
                            } catch (_: Throwable) {}
                        }
                    }
                    sock.send(DatagramPacket(searchMsg, searchMsg.size, group, SSDP_PORT))
                    val buf = ByteArray(4096)
                    val perIfaceDeadline = System.currentTimeMillis() + (timeoutMs.coerceIn(900, 4000) / maxOf(1, ifacesToTry.size)).coerceIn(550, 1800)
                    while (System.currentTimeMillis() < perIfaceDeadline && candidateIps.size < 24) {
                        try {
                            val recv = DatagramPacket(buf, buf.size)
                            sock.receive(recv)
                            val senderIp = (recv.address as? Inet4Address)?.hostAddress ?: continue
                            if (!isAllowedLanTargetIp(senderIp)) continue
                            candidateIps.add(senderIp)
                            val text = String(recv.data, 0, recv.length, StandardCharsets.UTF_8)
                            val loc = Regex("(?im)^LOCATION:\\s*(http://[^\\r\\n]+)").find(text)?.groupValues?.getOrNull(1)?.trim()
                            val set = locationsByIp.getOrPut(senderIp) { Collections.newSetFromMap(ConcurrentHashMap()) }
                            if (loc != null) set.add(loc)
                        } catch (_: java.net.SocketTimeoutException) {
                            // Continue until per-interface deadline
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try { sock?.close() } catch (_: Throwable) {}
                }
            }
        }

        // 2. Fallback ARP neighbor table (works on some Android builds / hotspot clients)
        readArpNeighborIps().forEach { ip ->
            if (isAllowedLanTargetIp(ip)) candidateIps.add(ip)
        }

        // 3. Hotspot / LAN /24 fast TV-port sweep (8001 Samsung Tizen, 8008 Cast/Android TV, 8060 Roku)
        val selfIps = collectLocalIpv4s(localSubnetIps)
        val prefixes = selfIps.mapNotNull { ipv4Prefix(it) }.distinct().take(2)
        if (prefixes.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(24)
            try {
                val found = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
                for (prefix in prefixes) {
                    for (host in 1..254) {
                        val ip = "$prefix.$host"
                        if (selfIps.contains(ip) || candidateIps.contains(ip)) continue
                        pool.execute {
                            if (hasAnyTvProbePortOpen(ip, 220)) {
                                found.add(ip)
                            }
                        }
                    }
                }
                pool.shutdown()
                pool.awaitTermination(5, TimeUnit.SECONDS)
                candidateIps.addAll(found)
            } catch (_: Throwable) {
                pool.shutdownNow()
            }
        }

        val results = ArrayList<LanDeviceProbeResult>()
        for (ip in candidateIps.take(24)) {
            val locs = locationsByIp[ip]?.toList().orEmpty()
            val probed = probeLanIp(ip, locs)
            if (probed.protocolSources.isNotEmpty() || probed.friendlyName != ip) {
                results.add(probed)
            }
        }
        return results
    }

    /** Automatically probes a single LAN IP using direct TV endpoints plus SSDP/DLNA discovery. */
    @JvmStatic
    fun probeDeviceByIpAuto(rawIp: String): LanDeviceProbeResult {
        val ip = rawIp.trim()
        if (!isAllowedLanTargetIp(ip)) {
            return LanDeviceProbeResult(ip = ip, friendlyName = ip, errorMessage = "Non-LAN IP")
        }
        val ssdpLocs = LinkedHashSet<String>()
        val searchMsg = buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 1\r\n")
            append("ST: ssdp:all\r\n\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        val group = try { InetAddress.getByName(SSDP_ADDRESS) } catch (_: Throwable) { null }
        val ifaces = listUsableMulticastInterfaces()
        if (group != null) {
            for (iface in (if (ifaces.isNotEmpty()) ifaces else listOf(null))) {
                var sock: MulticastSocket? = null
                try {
                    sock = MulticastSocket().apply {
                        soTimeout = 350
                        if (iface != null) try { networkInterface = iface } catch (_: Throwable) {}
                    }
                    sock.send(DatagramPacket(searchMsg, searchMsg.size, group, SSDP_PORT))
                    val buf = ByteArray(4096)
                    val deadline = System.currentTimeMillis() + 650L
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            val recv = DatagramPacket(buf, buf.size)
                            sock.receive(recv)
                            val senderIp = (recv.address as? Inet4Address)?.hostAddress ?: continue
                            if (senderIp != ip) continue
                            val text = String(recv.data, 0, recv.length, StandardCharsets.UTF_8)
                            Regex("(?im)^LOCATION:\\s*(http://[^\\r\\n]+)").find(text)?.groupValues?.getOrNull(1)?.trim()?.let {
                                ssdpLocs.add(it)
                            }
                        } catch (_: java.net.SocketTimeoutException) {}
                    }
                } catch (_: Throwable) {
                } finally {
                    try { sock?.close() } catch (_: Throwable) {}
                }
            }
        }
        return probeLanIp(ip, ssdpLocs.toList())
    }

    @JvmStatic
    fun ipv4Prefix(ip: String): String? {
        if (!isAllowedLanTargetIp(ip)) return null
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        // Skip loopback /8 and Tailscale CGNAT (no /24 sweep needed on VPN/loopback)
        val b0 = parts[0].toIntOrNull() ?: return null
        val b1 = parts[1].toIntOrNull() ?: return null
        if (b0 == 127 || (b0 == 100 && b1 in 64..127)) return null
        return "${parts[0]}.${parts[1]}.${parts[2]}"
    }

    private fun listUsableMulticastInterfaces(): List<NetworkInterface> {
        val out = ArrayList<NetworkInterface>()
        try {
            val en = NetworkInterface.getNetworkInterfaces() ?: return out
            while (en.hasMoreElements()) {
                val intf = en.nextElement()
                if (!intf.isUp || intf.isLoopback) continue
                val n = intf.name.orEmpty().lowercase(Locale.ROOT)
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("dummy") || n.startsWith("tun")) continue
                val hasIpv4 = intf.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress && isAllowedLanTargetIp(it.hostAddress) }
                if (hasIpv4) out.add(intf)
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun collectLocalIpv4s(hints: List<String>): Set<String> {
        val set = LinkedHashSet<String>()
        hints.forEach { if (isAllowedLanTargetIp(it)) set.add(it.trim()) }
        try {
            val en = NetworkInterface.getNetworkInterfaces() ?: return set
            while (en.hasMoreElements()) {
                val intf = en.nextElement()
                if (!intf.isUp || intf.isLoopback) continue
                val n = intf.name.orEmpty().lowercase(Locale.ROOT)
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("dummy") || n.startsWith("tun")) continue
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("192.0.0.") && isAllowedLanTargetIp(ip)) set.add(ip)
                    }
                }
            }
        } catch (_: Throwable) {}
        return set
    }

    private fun readArpNeighborIps(): List<String> {
        val out = ArrayList<String>()
        try {
            val f = java.io.File("/proc/net/arp")
            if (!f.exists() || !f.canRead()) return out
            f.useLines { lines ->
                lines.drop(1).forEach { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size >= 4 && cols[2] != "0x0" && cols[3] != "00:00:00:00:00:00") {
                        out.add(cols[0])
                    }
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun hasAnyTvProbePortOpen(ip: String, timeoutMs: Int): Boolean {
        for (port in intArrayOf(8001, 8008, 8060)) {
            var s: Socket? = null
            try {
                s = Socket()
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                return true
            } catch (_: Throwable) {
            } finally {
                try { s?.close() } catch (_: Throwable) {}
            }
        }
        return false
    }

    /** Probes a single LAN IP across Samsung Tizen, Roku, Cast/Android TV, and DLNA XML/SOAP. */
    @JvmStatic
    @JvmOverloads
    fun probeLanIp(rawIp: String, ssdpLocations: List<String> = emptyList()): LanDeviceProbeResult {
        val ip = rawIp.trim()
        if (!isAllowedLanTargetIp(ip)) {
            return LanDeviceProbeResult(
                ip = ip,
                friendlyName = ip,
                errorMessage = "Enter a valid local LAN or VPN IPv4 address (e.g. 192.168.1.50)."
            )
        }

        var friendlyName = ip
        var manufacturer = "Unknown"
        var model = "Unknown"
        var os = "Unknown"
        var res: String? = null
        val sources = LinkedHashSet<String>()
        val video = LinkedHashMap<String, CapabilityStatus>()
        val audio = LinkedHashMap<String, CapabilityStatus>()
        val hdr = LinkedHashMap<String, CapabilityStatus>()
        val containers = LinkedHashMap<String, CapabilityStatus>()
        val protocolInfos = LinkedHashSet<String>()
        val notes = ArrayList<String>()

        // 1. Samsung Tizen TV API (:8001/api/v2/)
        httpGet("http://$ip:8001/api/v2/")?.let { body ->
            parseSamsungTizenJson(body)?.let { parsed ->
                sources.add("Samsung Tizen API (:8001)")
                if (parsed.friendlyName.isNotBlank()) friendlyName = parsed.friendlyName
                if (parsed.manufacturer != "Unknown") manufacturer = parsed.manufacturer
                if (parsed.model != "Unknown") model = parsed.model
                if (parsed.os != "Unknown") os = parsed.os
                if (parsed.reportedResolution != null) res = parsed.reportedResolution
                notes.addAll(parsed.notes)
            }
        }

        // 2. Roku ECP (:8060/query/device-info)
        httpGet("http://$ip:8060/query/device-info")?.let { body ->
            parseRokuDeviceInfoXml(body)?.let { parsed ->
                sources.add("Roku ECP (:8060)")
                if (friendlyName == ip && parsed.friendlyName.isNotBlank()) friendlyName = parsed.friendlyName
                if (manufacturer == "Unknown") manufacturer = parsed.manufacturer
                if (model == "Unknown") model = parsed.model
                if (os == "Unknown") os = parsed.os
                if (res == null) res = parsed.reportedResolution
                hdr.putAll(parsed.hdrFormats)
                audio.putAll(parsed.audioCodecs)
                notes.addAll(parsed.notes)
            }
        }

        // 3. Google Cast / Android TV (:8008/setup/eureka_info)
        httpGet("http://$ip:8008/setup/eureka_info")?.let { body ->
            parseEurekaInfoJson(body)?.let { parsed ->
                sources.add("Cast / Android TV (:8008)")
                if (friendlyName == ip && parsed.friendlyName.isNotBlank()) friendlyName = parsed.friendlyName
                if (manufacturer == "Unknown") manufacturer = parsed.manufacturer
                if (model == "Unknown") model = parsed.model
                if (os == "Unknown") os = parsed.os
                notes.addAll(parsed.notes)
            }
        }

        // 4. UPnP / DLNA Description XML + ConnectionManager:GetProtocolInfo
        for (loc in ssdpLocations.take(4)) {
            if (!loc.startsWith("http://$ip:", ignoreCase = true) && !loc.startsWith("http://$ip/", ignoreCase = true)) {
                continue
            }
            val xml = httpGet(loc) ?: continue
            sources.add("UPnP / DLNA")
            extractXmlTag(xml, "friendlyName")?.let { if (friendlyName == ip) friendlyName = it }
            extractXmlTag(xml, "manufacturer")?.let { if (manufacturer == "Unknown") manufacturer = it }
            extractXmlTag(xml, "modelName")?.let { if (model == "Unknown") model = it }
            val cmControlUrl = findConnectionManagerControlUrl(loc, xml)
            if (cmControlUrl != null) {
                val soapResp = soapGetProtocolInfo(cmControlUrl)
                if (soapResp != null) {
                    sources.add("DLNA GetProtocolInfo")
                    val parsedDlna = parseDlnaProtocolInfoXml(soapResp)
                    protocolInfos.addAll(parsedDlna.dlnaProtocolInfos.take(20))
                    parsedDlna.videoCodecs.forEach { (k, v) -> video.putIfAbsent(k, v) }
                    parsedDlna.audioCodecs.forEach { (k, v) -> audio.putIfAbsent(k, v) }
                    parsedDlna.containers.forEach { (k, v) -> containers.putIfAbsent(k, v) }
                }
            }
        }

        val err = if (sources.isEmpty()) {
            "No direct TV/DLNA/Cast capability endpoint responded on $ip. Use the Browser Probe Link below directly on the TV or laptop browser for exact codec, HDR, gamut, and Hz detection."
        } else null

        return LanDeviceProbeResult(
            ip = ip,
            friendlyName = friendlyName,
            manufacturer = manufacturer,
            model = model,
            os = os,
            protocolSources = sources.toList(),
            reportedResolution = res,
            videoCodecs = video,
            audioCodecs = audio,
            hdrFormats = hdr,
            containers = containers,
            dlnaProtocolInfos = protocolInfos.toList(),
            notes = notes,
            errorMessage = err
        )
    }

    @JvmStatic
    fun parseSamsungTizenJson(raw: String): LanDeviceProbeResult? {
        return try {
            val root = JSONObject(raw)
            val dev = root.optJSONObject("device") ?: return null
            val name = dev.optString("name", "").trim()
            val modelName = dev.optString("modelName", "").trim().ifEmpty { "Unknown" }
            val resolution = dev.optString("resolution", "").trim().takeIf { it.isNotEmpty() }
            val os = dev.optString("OS", "Tizen").trim().ifEmpty { "Tizen" }
            val notes = ArrayList<String>()
            if (dev.optString("FrameTVSupport", "") == "true") notes.add("Samsung Frame TV")
            if (dev.optString("GamePadSupport", "") == "true") notes.add("Game Mode / GamePad supported")
            LanDeviceProbeResult(
                ip = "",
                friendlyName = name.ifEmpty { modelName },
                manufacturer = "Samsung",
                model = modelName,
                os = os,
                reportedResolution = resolution,
                notes = notes
            )
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun parseRokuDeviceInfoXml(xml: String): LanDeviceProbeResult? {
        if (!xml.contains("<device-info", ignoreCase = true)) return null
        val name = extractXmlTag(xml, "friendly-device-name") ?: extractXmlTag(xml, "user-device-name") ?: "Roku Device"
        val vendor = extractXmlTag(xml, "vendor-name") ?: "Roku"
        val model = extractXmlTag(xml, "model-name") ?: "Unknown"
        val uiRes = extractXmlTag(xml, "ui-resolution")
        val hdr = LinkedHashMap<String, CapabilityStatus>()
        val audio = LinkedHashMap<String, CapabilityStatus>()
        val notes = ArrayList<String>()
        if (extractXmlTag(xml, "supports-dolby-vision").equals("true", true)) hdr["dolbyvision"] = CapabilityStatus.SUPPORTED
        if (extractXmlTag(xml, "supports-hdr10-plus").equals("true", true)) hdr["hdr10plus"] = CapabilityStatus.SUPPORTED
        if (extractXmlTag(xml, "supports-hdr").equals("true", true)) hdr["hdr10"] = CapabilityStatus.SUPPORTED
        if (extractXmlTag(xml, "supports-atmos").equals("true", true)) audio["atmos"] = CapabilityStatus.SUPPORTED
        extractXmlTag(xml, "audio-format")?.let { notes.add("Roku audio-format: $it") }
        return LanDeviceProbeResult(
            ip = "",
            friendlyName = name,
            manufacturer = vendor,
            model = model,
            os = "Roku OS",
            reportedResolution = uiRes,
            hdrFormats = hdr,
            audioCodecs = audio,
            notes = notes
        )
    }

    @JvmStatic
    fun parseEurekaInfoJson(raw: String): LanDeviceProbeResult? {
        return try {
            val obj = JSONObject(raw)
            val name = obj.optString("name", "").trim()
            if (name.isEmpty()) return null
            val notes = ArrayList<String>()
            obj.optString("cast_build_revision", "").takeIf { it.isNotBlank() }?.let { notes.add("Cast build $it") }
            LanDeviceProbeResult(
                ip = "",
                friendlyName = name,
                manufacturer = obj.optString("manufacturer", "Unknown").trim().ifEmpty { "Unknown" },
                model = obj.optString("model_name", "Unknown").trim().ifEmpty { "Unknown" },
                os = "Android TV / Cast",
                notes = notes
            )
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun parseDlnaProtocolInfoXml(soapXml: String): LanDeviceProbeResult {
        val sinkRaw = extractXmlTag(soapXml, "Sink").orEmpty()
        val entries = sinkRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val video = LinkedHashMap<String, CapabilityStatus>()
        val audio = LinkedHashMap<String, CapabilityStatus>()
        val containers = LinkedHashMap<String, CapabilityStatus>()
        for (entry in entries) {
            val lower = entry.lowercase(Locale.ROOT)
            when {
                lower.contains("video/x-matroska") || lower.contains("video/mkv") -> containers["mkv"] = CapabilityStatus.SUPPORTED
                lower.contains("video/mp4") -> containers["mp4"] = CapabilityStatus.SUPPORTED
                lower.contains("video/webm") -> containers["webm"] = CapabilityStatus.SUPPORTED
                lower.contains("video/quicktime") -> containers["mov"] = CapabilityStatus.SUPPORTED
                lower.contains("video/x-msvideo") || lower.contains("video/avi") -> containers["avi"] = CapabilityStatus.SUPPORTED
                lower.contains("video/mpeg") || lower.contains("video/mp2t") || lower.contains("mpeg_ts") -> containers["mpegts"] = CapabilityStatus.SUPPORTED
            }
            when {
                lower.contains("avc") || lower.contains("h264") -> video["h264"] = CapabilityStatus.SUPPORTED
                lower.contains("hevc") || lower.contains("h265") -> video["hevc"] = CapabilityStatus.SUPPORTED
                lower.contains("av01") || lower.contains("av1") -> video["av1"] = CapabilityStatus.SUPPORTED
                lower.contains("vp9") -> video["vp9"] = CapabilityStatus.SUPPORTED
                lower.contains("vp8") -> video["vp8"] = CapabilityStatus.SUPPORTED
                lower.contains("mpeg2") || lower.contains("mpeg_ps") -> video["mpeg2"] = CapabilityStatus.SUPPORTED
                lower.contains("vc1") || lower.contains("wmv") -> video["vc1"] = CapabilityStatus.SUPPORTED
            }
            when {
                lower.contains("audio/mp4") || lower.contains("aac") -> audio["aac"] = CapabilityStatus.SUPPORTED
                lower.contains("audio/mpeg") || lower.contains("mp3") -> audio["mp3"] = CapabilityStatus.SUPPORTED
                lower.contains("audio/flac") -> audio["flac"] = CapabilityStatus.SUPPORTED
                lower.contains("audio/opus") -> audio["opus"] = CapabilityStatus.SUPPORTED
                lower.contains("audio/vorbis") -> audio["vorbis"] = CapabilityStatus.SUPPORTED
                lower.contains("audio/l16") || lower.contains("pcm") -> audio["pcm"] = CapabilityStatus.SUPPORTED
                lower.contains("audio/eac3") || lower.contains("eac3") -> audio["eac3"] = CapabilityStatus.SUPPORTED
                lower.contains("audio/ac3") || lower.contains("audio/vnd.dolby") -> audio["ac3"] = CapabilityStatus.SUPPORTED
                lower.contains("audio/vnd.dts.hd") -> audio["dts-hd"] = CapabilityStatus.SUPPORTED
                lower.contains("audio/vnd.dts") || lower.contains("dts") -> audio["dts"] = CapabilityStatus.SUPPORTED
                lower.contains("truehd") -> audio["truehd"] = CapabilityStatus.SUPPORTED
            }
        }
        return LanDeviceProbeResult(
            ip = "",
            friendlyName = "",
            videoCodecs = video,
            audioCodecs = audio,
            containers = containers,
            dlnaProtocolInfos = entries
        )
    }

    private fun findConnectionManagerControlUrl(descUrl: String, xml: String): String? {
        val svcMatch = Regex("(?is)<service>.*?ConnectionManager.*?<controlURL>([^<]+)</controlURL>.*?</service>").find(xml)
            ?: return null
        val rawPath = svcMatch.groupValues[1].trim()
        return try {
            val base = URL(descUrl)
            URL(base, rawPath).toString()
        } catch (_: Throwable) {
            null
        }
    }

    private fun soapGetProtocolInfo(controlUrl: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val body = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:GetProtocolInfo xmlns:u="urn:schemas-upnp-org:service:ConnectionManager:1"/></s:Body></s:Envelope>"""
            conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = HTTP_CONNECT_TIMEOUT_MS
                readTimeout = HTTP_READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPACTION", "\"urn:schemas-upnp-org:service:ConnectionManager:1#GetProtocolInfo\"")
            }
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
            if (conn.responseCode in 200..299) {
                readBounded(conn, 128 * 1024)
            } else null
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun httpGet(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = HTTP_CONNECT_TIMEOUT_MS
                readTimeout = HTTP_READ_TIMEOUT_MS
            }
            if (conn.responseCode in 200..299) readBounded(conn, 64 * 1024) else null
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun readBounded(conn: HttpURLConnection, maxChars: Int): String {
        val sb = StringBuilder()
        BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { br ->
            val buf = CharArray(2048)
            while (sb.length < maxChars) {
                val r = br.read(buf)
                if (r <= 0) break
                sb.append(buf, 0, minOf(r, maxChars - sb.length))
            }
        }
        return sb.toString()
    }

    private fun extractXmlTag(xml: String, tag: String): String? {
        val m = Regex("(?is)<$tag[^>]*>([^<]+)</$tag>").find(xml) ?: return null
        return m.groupValues[1].trim()
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .takeIf { it.isNotEmpty() }
    }
}
