package com.fishbowl.app.ui

import com.fishbowl.app.jellyfin.JellyfinApiClient
import java.net.InetAddress
import java.util.Locale

/**
 * Pure formatting, classification, and filtering helpers for the Fishbowl homepage's
 * Jellyfin library, connected sessions, and playback monitoring sections.
 */
object HomeJellyfinFormatter {

    const val TICKS_PER_SECOND = 10_000_000L
    const val IDLE_SESSION_EXPIRY_MS = 10L * 60L * 1000L

    @JvmStatic
    @JvmOverloads
    fun filterActiveSessions(
        rawSessions: List<JellyfinApiClient.SessionInfo>,
        nowMs: Long = System.currentTimeMillis()
    ): List<JellyfinApiClient.SessionInfo> {
        val out = ArrayList<JellyfinApiClient.SessionInfo>()
        for (s in rawSessions) {
            if (isSessionDisplayable(s, nowMs)) {
                out.add(s)
            }
        }
        return out
    }

    @JvmStatic
    @JvmOverloads
    fun isSessionDisplayable(
        session: JellyfinApiClient.SessionInfo,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val isInternalFishbowlApi = session.deviceId == JellyfinApiClient.FISHBOWL_DEVICE_ID &&
            session.client.equals(JellyfinApiClient.FISHBOWL_APP_NAME, ignoreCase = true) &&
            session.nowPlaying == null
        if (isInternalFishbowlApi) return false

        if (session.nowPlaying != null) {
            val epoch = session.lastActivityEpochMs
            if (epoch != null && nowMs - epoch > 30L * 60L * 1000L && !session.isActive) {
                return false
            }
            return true
        }

        if (!session.isActive) return false
        val epoch = session.lastActivityEpochMs
        if (epoch != null && nowMs - epoch > IDLE_SESSION_EXPIRY_MS) {
            return false
        }
        return true
    }

    @JvmStatic
    fun inferDeviceType(client: String?, deviceName: String?): String {
        val combined = "${client.orEmpty()} ${deviceName.orEmpty()}".lowercase(Locale.ROOT)
        return when {
            combined.contains("tizen") || combined.contains("samsung") || combined.contains("webos") ||
                combined.contains("smart tv") || combined.contains("bravia") || combined.contains("roku") -> "Smart TV"
            combined.contains("android tv") || combined.contains("shield") || combined.contains("chromecast") ||
                combined.contains("fire tv") || combined.contains("mi box") || combined.contains("tv") -> "TV"
            combined.contains("apple tv") || combined.contains("tvos") -> "Apple TV"
            combined.contains("iphone") || combined.contains("ipad") || combined.contains("ios") ||
                combined.contains("swiftfin") -> "iOS / Apple"
            combined.contains("android") || combined.contains("findroid") || combined.contains("symfonium") -> "Android"
            combined.contains("chrome") || combined.contains("firefox") || combined.contains("safari") ||
                combined.contains("edge") || combined.contains("browser") || combined.contains("jellyfin web") -> "Web Browser"
            combined.contains("media player") || combined.contains("mpv") || combined.contains("kodi") ||
                combined.contains("windows") || combined.contains("mac") || combined.contains("linux") -> "Desktop"
            else -> "Jellyfin Client"
        }
    }

    @JvmStatic
    fun inferConnectionType(remoteEndPoint: String?): String? {
        val raw = remoteEndPoint?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val host = stripPortAndBrackets(raw) ?: return null
        if (host.equals("localhost", ignoreCase = true) || host == "127.0.0.1" || host == "::1") {
            return "Local"
        }
        return try {
            val addr = InetAddress.getByName(host)
            val bytes = addr.address
            if (addr.isLoopbackAddress) {
                "Local"
            } else if (bytes.size == 4) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                when {
                    b0 == 100 && b1 in 64..127 -> "VPN"
                    b0 == 10 -> "LAN"
                    b0 == 172 && b1 in 16..31 -> "LAN"
                    b0 == 192 && b1 == 168 -> "LAN"
                    b0 == 169 && b1 == 254 -> "LAN"
                    else -> "Remote"
                }
            } else if (addr.isSiteLocalAddress || addr.isLinkLocalAddress) {
                "LAN"
            } else {
                "Remote"
            }
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun formatCleanIp(remoteEndPoint: String?): String? {
        val raw = remoteEndPoint?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return stripPortAndBrackets(raw) ?: raw
    }

    private fun stripPortAndBrackets(raw: String): String? {
        var host = raw.trim()
        if (host.isEmpty()) return null
        if (host.startsWith("[")) {
            val closeIdx = host.indexOf(']')
            if (closeIdx > 1) {
                host = host.substring(1, closeIdx)
            }
        } else {
            val colonCount = host.count { it == ':' }
            if (colonCount == 1) {
                val idx = host.indexOf(':')
                host = host.substring(0, idx)
            }
        }
        return host.takeIf { it.isNotEmpty() }
    }

    @JvmStatic
    fun formatSessionStatus(session: JellyfinApiClient.SessionInfo): String {
        val np = session.nowPlaying
        if (np == null) return "Idle"
        return if (session.playState?.isPaused == true) "Paused" else "Playing"
    }

    @JvmStatic
    @JvmOverloads
    fun formatRelativeActivity(lastActivityEpochMs: Long?, nowMs: Long = System.currentTimeMillis()): String? {
        if (lastActivityEpochMs == null || lastActivityEpochMs <= 0L) return null
        val diffSec = ((nowMs - lastActivityEpochMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "Active now"
            diffSec < 3600L -> "${diffSec / 60L}m ago"
            diffSec < 86400L -> "${diffSec / 3600L}h ago"
            else -> "${diffSec / 86400L}d ago"
        }
    }

    @JvmStatic
    fun formatTicksHms(ticks: Long): String {
        val safeSec = (ticks.coerceAtLeast(0L)) / TICKS_PER_SECOND
        val h = safeSec / 3600L
        val m = (safeSec % 3600L) / 60L
        val s = safeSec % 60L
        return String.format(Locale.ROOT, "%02d:%02d:%02d", h, m, s)
    }

    @JvmStatic
    fun formatRemainingTicksHms(positionTicks: Long, runTimeTicks: Long?): String {
        val total = runTimeTicks?.coerceAtLeast(0L) ?: 0L
        if (total <= 0L) return "--:--:--"
        val remaining = (total - positionTicks.coerceAtLeast(0L)).coerceAtLeast(0L)
        return "-${formatTicksHms(remaining)}"
    }

    @JvmStatic
    fun formatProgressPermille(positionTicks: Long, runTimeTicks: Long?): Int {
        val total = runTimeTicks ?: return 0
        if (total <= 0L) return 0
        val clamped = positionTicks.coerceIn(0L, total)
        return ((clamped * 1000L) / total).toInt().coerceIn(0, 1000)
    }

    @JvmStatic
    fun formatRuntimeShort(runTimeTicks: Long?): String? {
        if (runTimeTicks == null || runTimeTicks <= 0L) return null
        val totalMinutes = (runTimeTicks / TICKS_PER_SECOND / 60L).coerceAtLeast(1L)
        val h = totalMinutes / 60L
        val m = totalMinutes % 60L
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }

    @JvmStatic
    fun formatPlayMethodLabel(playMethod: String?): String? {
        val raw = playMethod?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return when (raw.lowercase(Locale.ROOT)) {
            "directplay" -> "Direct Play"
            "directstream" -> "Direct Stream"
            "transcode" -> "Transcode"
            else -> raw
        }
    }

    @JvmStatic
    fun formatNowPlayingTitle(info: JellyfinApiClient.NowPlayingInfo): String {
        if (info.type.equals("Episode", ignoreCase = true)) {
            val s = info.seasonNumber
            val e = info.episodeNumber
            val code = if (s != null && e != null) String.format(Locale.ROOT, "S%02dE%02d", s, e) else null
            return buildString {
                if (!info.seriesName.isNullOrBlank()) {
                    append(info.seriesName)
                    append(" · ")
                }
                if (code != null) {
                    append(code).append(" ")
                }
                append(info.name)
            }
        }
        return if (!info.type.equals("Audio", ignoreCase = true) && info.productionYear != null && info.productionYear > 0) {
            "${info.name} (${info.productionYear})"
        } else {
            info.name
        }
    }

    @JvmStatic
    fun formatNowPlayingMusicMeta(info: JellyfinApiClient.NowPlayingInfo): String? {
        if (!info.type.equals("Audio", ignoreCase = true)) return null
        val artistStr = when {
            info.artists.isNotEmpty() -> info.artists.joinToString(", ")
            !info.albumArtist.isNullOrBlank() -> info.albumArtist
            else -> null
        }
        val albumStr = info.album?.takeIf { it.isNotBlank() }
        return listOfNotNull(artistStr, albumStr).joinToString(" · ").takeIf { it.isNotEmpty() }
    }

    @JvmStatic
    fun formatNowPlayingDeviceLine(session: JellyfinApiClient.SessionInfo): String {
        val parts = ArrayList<String>(4)
        parts.add(session.deviceName)
        formatPlayMethodLabel(session.playState?.playMethod)?.let { parts.add(it) }
        session.userName?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        return parts.joinToString(" · ")
    }

    @JvmStatic
    fun sortUnwatchedFirst(items: List<JellyfinApiClient.HomeMediaItem>): List<JellyfinApiClient.HomeMediaItem> {
        // Stable sort places watched items at the end while keeping newest-first order in each group
        return items.sortedBy { it.played }
    }

    @JvmStatic
    fun computeVisiblePosterCount(usableWidthDp: Int): Int {
        return when {
            usableWidthDp >= 600 -> 6
            usableWidthDp >= 430 -> 5
            else -> 4
        }
    }

    private val VIDEO_CODEC_LABELS = mapOf(
        "hevc" to "HEVC (H.265)",
        "h265" to "HEVC (H.265)",
        "h264" to "H.264 (AVC)",
        "avc" to "H.264 (AVC)",
        "av1" to "AV1",
        "vp9" to "VP9",
        "vp8" to "VP8",
        "mpeg4" to "MPEG-4",
        "mpeg2video" to "MPEG-2",
        "vc1" to "VC-1"
    )

    private val AUDIO_CODEC_LABELS = mapOf(
        "eac3" to "EAC3 (DD+)",
        "ac3" to "AC3 (DD)",
        "aac" to "AAC",
        "dts" to "DTS",
        "dca" to "DTS",
        "truehd" to "Dolby TrueHD",
        "mlp" to "MLP",
        "flac" to "FLAC",
        "opus" to "Opus",
        "vorbis" to "Vorbis",
        "mp3" to "MP3",
        "pcm_s16le" to "PCM 16-bit",
        "pcm_s24le" to "PCM 24-bit"
    )

    private val SUBTITLE_CODEC_LABELS = mapOf(
        "subrip" to "SRT (SubRip)",
        "srt" to "SRT (SubRip)",
        "ass" to "ASS",
        "ssa" to "SSA",
        "pgssub" to "PGS (Blu-ray)",
        "pgs" to "PGS (Blu-ray)",
        "dvdsub" to "DVDSub (VobSub)",
        "vobsub" to "VobSub",
        "webvtt" to "WebVTT",
        "vtt" to "WebVTT",
        "mov_text" to "MOV Text",
        "tx3g" to "TX3G",
        "dvbsub" to "DVBSub"
    )

    @JvmStatic
    fun formatResolutionQuality(width: Int?, height: Int?): String? {
        val w = width?.takeIf { it > 0 } ?: return null
        val h = height?.takeIf { it > 0 } ?: return null
        val tier = when {
            w >= 3800 || h >= 2100 -> "4K UHD"
            w >= 2500 || h >= 1400 -> "1440p QHD"
            w >= 1900 || h >= 1060 -> "1080p FHD"
            w >= 1260 || h >= 700 -> "720p HD"
            else -> "${h}p SD"
        }
        return "$tier (${w}x${h})"
    }

    @JvmStatic
    fun formatVideoCodecSummary(stream: JellyfinApiClient.MediaStreamInfo): String {
        val rawCodec = stream.codec?.trim().orEmpty()
        val codecLabel = VIDEO_CODEC_LABELS[rawCodec.lowercase(Locale.ROOT)] ?: rawCodec.uppercase(Locale.ROOT).ifEmpty { "Unknown" }
        val parts = ArrayList<String>(4)
        parts.add(codecLabel)
        stream.profile?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        stream.bitDepth?.takeIf { it > 0 }?.let { parts.add("${it}-bit") }
        val range = stream.videoRangeType?.takeIf { it.isNotBlank() && !it.equals("SDR", ignoreCase = true) }
            ?: stream.videoRange?.takeIf { it.isNotBlank() && !it.equals("SDR", ignoreCase = true) }
        range?.let { parts.add(it.uppercase(Locale.ROOT)) }
        return parts.joinToString(" · ")
    }

    @JvmStatic
    fun formatAudioTrackSummary(stream: JellyfinApiClient.MediaStreamInfo, index: Int): String {
        val rawCodec = stream.codec?.trim().orEmpty()
        val codecLabel = AUDIO_CODEC_LABELS[rawCodec.lowercase(Locale.ROOT)] ?: rawCodec.uppercase(Locale.ROOT).ifEmpty { "Audio" }
        val chLabel = when (stream.channels) {
            8 -> "7.1"
            6 -> "5.1"
            2 -> "2.0"
            1 -> "1.0"
            else -> stream.channelLayout?.takeIf { it.isNotBlank() }
        }
        val lang = stream.language?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT)
        val br = formatBitrate(stream.bitRate)
        val sr = stream.sampleRate?.takeIf { it > 0 }?.let {
            if (it % 1000 == 0) "${it / 1000} kHz" else String.format(Locale.US, "%.1f kHz", it / 1000.0)
        }
        val core = listOfNotNull(codecLabel, chLabel, lang, br, sr).joinToString(" · ")
        val suffix = if (stream.isDefault) " [Default]" else ""
        return "${index + 1}. $core$suffix"
    }

    @JvmStatic
    fun formatSubtitleTrackSummary(stream: JellyfinApiClient.MediaStreamInfo, index: Int): String {
        val rawCodec = stream.codec?.trim().orEmpty()
        val codecLabel = SUBTITLE_CODEC_LABELS[rawCodec.lowercase(Locale.ROOT)] ?: rawCodec.uppercase(Locale.ROOT).ifEmpty { "Subtitle" }
        val lang = stream.language?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT)
        val src = if (stream.isExternal) "External" else "Embedded"
        val flags = listOfNotNull(
            if (stream.isDefault) "Default" else null,
            if (stream.isForced) "Forced" else null
        ).joinToString(", ")
        val core = listOfNotNull(codecLabel, lang, src).joinToString(" · ")
        return if (flags.isNotEmpty()) "${index + 1}. $core [$flags]" else "${index + 1}. $core"
    }

    @JvmStatic
    fun formatBitrate(bps: Long?): String? {
        val b = bps?.takeIf { it > 0L } ?: return null
        return if (b >= 1_000_000L) {
            String.format(Locale.US, "%.1f Mbps", b / 1_000_000.0)
        } else {
            "${(b / 1000L).coerceAtLeast(1L)} kbps"
        }
    }

    @JvmStatic
    fun formatFrameRate(fps: Double?): String? {
        val v = fps?.takeIf { it > 0.1 && it < 240.0 } ?: return null
        val rounded = Math.round(v * 100.0) / 100.0
        return if (Math.abs(rounded - Math.round(rounded)) < 0.01) {
            "${Math.round(rounded)} fps"
        } else {
            String.format(Locale.US, "%.2f fps", rounded)
        }
    }
}
