package com.fishbowl.app.core;

import android.content.Context;
import com.fishbowl.app.diagnostics.NativeDecodeProbe;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure policy and runtime capability gate for Android MediaCodec hardware acceleration.
 *
 * Distinguishes four separate facts that must never be conflated:
 * 1) Android Codec2 hardware availability (MediaCodecList)
 * 2) FFmpeg compiled *_mediacodec decoders/encoders
 * 3) Jellyfin server backend support (encoding.xml HardwareAccelerationType=mediacodec)
 * 4) Runtime verification on this device
 *
 * Always falls back to software (or Direct Play / remux) unless every layer passes.
 */
public final class HardwareAccelerationPolicy {
    private static final long MIB = 1024L * 1024L;
    private static final Pattern FFMPEG_MEDIACODEC = Pattern.compile("\\b([a-z0-9_]+_mediacodec)\\b");

    private HardwareAccelerationPolicy() {}

    public enum Pipeline {
        DIRECT_PLAY("direct_play"),
        CONTAINER_REMUX("container_remux"),
        AUDIO_ONLY_TRANSCODE("audio_only_transcode"),
        HW_DECODE_HW_ENCODE("hw_decode_hw_encode"),
        HW_DECODE_SW_ENCODE("hw_decode_sw_encode"),
        SW_DECODE_HW_ENCODE("sw_decode_hw_encode"),
        SW_ONLY("sw_only");

        public final String id;
        Pipeline(String id) { this.id = id; }
    }

    public static final class Capabilities {
        public final Set<String> androidHwDecoders;
        public final Set<String> androidHwEncoders;
        public final Set<String> ffmpegHwDecoders;
        public final Set<String> ffmpegHwEncoders;
        public final boolean jellyfinBackendSupported;
        public final boolean runtimeVerified;
        public final boolean hwTonemapVerified;

        public Capabilities(Set<String> androidHwDecoders, Set<String> androidHwEncoders,
                            Set<String> ffmpegHwDecoders, Set<String> ffmpegHwEncoders,
                            boolean jellyfinBackendSupported, boolean runtimeVerified,
                            boolean hwTonemapVerified) {
            this.androidHwDecoders = safeCopy(androidHwDecoders);
            this.androidHwEncoders = safeCopy(androidHwEncoders);
            this.ffmpegHwDecoders = safeCopy(ffmpegHwDecoders);
            this.ffmpegHwEncoders = safeCopy(ffmpegHwEncoders);
            this.jellyfinBackendSupported = jellyfinBackendSupported;
            this.runtimeVerified = runtimeVerified;
            this.hwTonemapVerified = hwTonemapVerified;
        }

        private static Set<String> safeCopy(Set<String> in) {
            if (in == null || in.isEmpty()) return Collections.emptySet();
            Set<String> out = new HashSet<>();
            for (String s : in) {
                if (s != null && !s.trim().isEmpty()) out.add(s.trim().toLowerCase(Locale.US));
            }
            return Collections.unmodifiableSet(out);
        }
    }

    public static final class Decision {
        public final Pipeline pipeline;
        public final String decoder;
        public final String encoder;
        public final boolean fallbackToSoftware;
        public final boolean preferDirectPlayOnly;
        public final boolean tonemapSafe;
        public final int advisorySwThreads;
        public final String reason;

        public Decision(Pipeline pipeline, String decoder, String encoder,
                        boolean fallbackToSoftware, boolean preferDirectPlayOnly,
                        boolean tonemapSafe, int advisorySwThreads, String reason) {
            this.pipeline = pipeline;
            this.decoder = decoder;
            this.encoder = encoder;
            this.fallbackToSoftware = fallbackToSoftware;
            this.preferDirectPlayOnly = preferDirectPlayOnly;
            this.tonemapSafe = tonemapSafe;
            this.advisorySwThreads = advisorySwThreads;
            this.reason = reason;
        }
    }

    /** True ONLY when Android, FFmpeg, Jellyfin backend, and runtime verification all agree. */
    public static boolean canEnableJellyfinMediaCodec(Capabilities caps) {
        return caps != null
                && caps.jellyfinBackendSupported
                && caps.runtimeVerified
                && !caps.androidHwDecoders.isEmpty()
                && !caps.ffmpegHwDecoders.isEmpty();
    }

    public static String gateSummary(Capabilities caps) {
        if (caps == null) return "SW only (capabilities unavailable)";
        if (caps.androidHwDecoders.isEmpty()) return "SW only (no Android Codec2 HW decoders)";
        if (caps.ffmpegHwDecoders.isEmpty()) return "SW only (FFmpeg lacks --enable-mediacodec)";
        if (!caps.jellyfinBackendSupported) return "SW only (Jellyfin 12.4.0 lacks mediacodec backend)";
        if (!caps.runtimeVerified) return "SW only (MediaCodec path not runtime-verified)";
        return "HW eligible (" + caps.ffmpegHwDecoders.size() + " dec / " + caps.ffmpegHwEncoders.size() + " enc)";
    }

    public static Set<String> parseFfmpegMediaCodecCodecs(String ffmpegOutput) {
        Set<String> found = new HashSet<>();
        if (ffmpegOutput == null || ffmpegOutput.isEmpty()) return found;
        Matcher m = FFMPEG_MEDIACODEC.matcher(ffmpegOutput.toLowerCase(Locale.US));
        while (m.find()) {
            found.add(m.group(1));
        }
        return found;
    }

    public static Decision selectPipeline(Capabilities caps,
                                          String sourceVideoCodec,
                                          int bitDepth,
                                          boolean hdrNeedsTonemap,
                                          boolean clientDirectPlayCompatible,
                                          boolean clientNeedsVideoEncode,
                                          String targetEncodeCodec,
                                          boolean audioNeedsTranscode,
                                          boolean containerNeedsRemux,
                                          int cpuCores,
                                          int thermalStatus,
                                          long totalRamBytes,
                                          long availRamBytes,
                                          boolean lowMemory) {
        int threads = HostResourcePolicy.recommendedSoftwareThreads(
                cpuCores, thermalStatus, totalRamBytes, availRamBytes, lowMemory);
        boolean constrained = lowMemory || thermalStatus >= 3
                || (totalRamBytes > 0L && availRamBytes >= 0L && availRamBytes < 384L * MIB);

        // 1. Always preserve Direct Play, container remux, and audio-only transcode first.
        if (clientDirectPlayCompatible && !clientNeedsVideoEncode && !hdrNeedsTonemap) {
            if (!audioNeedsTranscode && !containerNeedsRemux) {
                return new Decision(Pipeline.DIRECT_PLAY, "client", "none",
                        false, constrained, true, threads, "direct_play_compatible");
            }
            if (audioNeedsTranscode) {
                return new Decision(Pipeline.AUDIO_ONLY_TRANSCODE, "copy", "audio_sw",
                        false, constrained, true, threads, "video_copy_audio_transcode");
            }
            return new Decision(Pipeline.CONTAINER_REMUX, "copy", "copy",
                    false, constrained, true, threads, "container_remux_only");
        }

        // 2. Video transcoding is required: check explicit HW eligibility before picking MediaCodec.
        String src = normalizeCodec(sourceVideoCodec);
        String dst = normalizeCodec(targetEncodeCodec == null || targetEncodeCodec.isEmpty() ? "h264" : targetEncodeCodec);
        String swDec = "av1".equals(src) ? "libdav1d" : src;
        String swEnc = "hevc".equals(dst) ? "libx265" : "libx264";

        if (caps == null || caps.ffmpegHwDecoders.isEmpty()) {
            return new Decision(Pipeline.SW_ONLY, swDec, swEnc,
                    true, constrained, true, threads, "ffmpeg_missing_mediacodec");
        }
        if (!caps.jellyfinBackendSupported) {
            return new Decision(Pipeline.SW_ONLY, swDec, swEnc,
                    true, constrained, true, threads, "jellyfin_backend_missing");
        }
        if (!caps.runtimeVerified) {
            return new Decision(Pipeline.SW_ONLY, swDec, swEnc,
                    true, constrained, true, threads, "runtime_unverified");
        }

        String decKey = ("hevc".equals(src) && bitDepth >= 10 && caps.androidHwDecoders.contains("hevc_main10"))
                ? "hevc_main10" : src;
        String ffmpegDecName = src + "_mediacodec";
        String ffmpegEncName = dst + "_mediacodec";

        boolean hwDecOk = (caps.androidHwDecoders.contains(decKey) || caps.androidHwDecoders.contains(src))
                && caps.ffmpegHwDecoders.contains(ffmpegDecName);
        boolean hwEncOk = caps.androidHwEncoders.contains(dst)
                && caps.ffmpegHwEncoders.contains(ffmpegEncName);

        // Protect HDR10 / Dolby Vision tone mapping: do not silently corrupt colors on HW paths.
        if (hdrNeedsTonemap && !caps.hwTonemapVerified) {
            return new Decision(Pipeline.SW_ONLY, swDec, swEnc,
                    true, constrained, true, threads, "hdr_tonemap_sw_safety");
        }

        if (hwDecOk && hwEncOk) {
            return new Decision(Pipeline.HW_DECODE_HW_ENCODE, ffmpegDecName, ffmpegEncName,
                    false, constrained, true, threads, constrained ? "hw_preferred_thermal_guard" : "hw_full_pipeline");
        }
        if (hwDecOk) {
            return new Decision(Pipeline.HW_DECODE_SW_ENCODE, ffmpegDecName, swEnc,
                    false, constrained, true, threads, "hw_decode_sw_encode_fallback");
        }
        if (hwEncOk) {
            return new Decision(Pipeline.SW_DECODE_HW_ENCODE, swDec, ffmpegEncName,
                    false, constrained, true, threads, "sw_decode_hw_encode_fallback");
        }
        return new Decision(Pipeline.SW_ONLY, swDec, swEnc,
                true, constrained, true, threads, "codec_not_hw_capable");
    }

    private static String normalizeCodec(String raw) {
        if (raw == null) return "";
        String c = raw.trim().toLowerCase(Locale.US);
        if ("h265".equals(c) || "x265".equals(c)) return "hevc";
        if ("avc".equals(c) || "x264".equals(c)) return "h264";
        if ("av01".equals(c)) return "av1";
        return c;
    }

    /**
     * Lightweight cached runtime probe for diagnostics/policy display.
     * Backend presence is checked against the candidate assembly digest; device verification stays false.
     */
    private static volatile Capabilities cachedCaps;
    private static volatile long cachedAtMs;

    public static Capabilities probeRuntimeCapabilities(Context context) {
        long now = System.currentTimeMillis();
        Capabilities existing = cachedCaps;
        if (existing != null && now - cachedAtMs < 5 * 60_000L) return existing;

        Set<String> androidDec = new HashSet<>();
        Set<String> androidEnc = new HashSet<>();
        try {
            JSONArray inv = NativeDecodeProbe.probeCodecInventory(
                    new String[]{"video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01"});
            for (int i = 0; i < inv.length(); i++) {
                JSONObject c = inv.optJSONObject(i);
                if (c == null) continue;
                String mime = c.optString("mime", "");
                String shortName = mimeToShort(mime);
                if (shortName.isEmpty()) continue;
                if (c.optBoolean("encoder")) androidEnc.add(shortName);
                else androidDec.add(shortName);
            }
        } catch (Throwable ignored) {}

        Set<String> ffDec = Collections.emptySet();
        Set<String> ffEnc = Collections.emptySet();
        File ffmpeg = AppPaths.getFfmpegBinary();
        if (ffmpeg != null && ffmpeg.isFile() && ffmpeg.canExecute()) {
            ffDec = parseFfmpegMediaCodecCodecs(runFfmpegFlag(ffmpeg, "-decoders"));
            ffEnc = parseFfmpegMediaCodecCodecs(runFfmpegFlag(ffmpeg, "-encoders"));
        }

        // Only a matching patched assembly can report backend support. This does NOT enable it.
        Capabilities result = new Capabilities(
                androidDec, androidEnc, ffDec, ffEnc,
                NativeRuntimeCandidate.hasMediaCodecBackend(AppPaths.getPrefixDir()), false, false);
        cachedCaps = result;
        cachedAtMs = now;
        return result;
    }

    private static String mimeToShort(String mime) {
        if (mime == null) return "";
        if (mime.contains("avc")) return "h264";
        if (mime.contains("hevc")) return "hevc";
        if (mime.contains("vp9")) return "vp9";
        if (mime.contains("av01")) return "av1";
        return "";
    }

    private static String runFfmpegFlag(File ffmpeg, String flag) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(ffmpeg.getAbsolutePath(), "-hide_banner", flag)
                    .redirectErrorStream(true);
            NativeRuntimeEnvironment.apply(pb.environment(), AppPaths.getPrefixDir(), true);
            p = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.contains("mediacodec")) sb.append(line).append('\n');
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                p.waitFor(4, TimeUnit.SECONDS);
            } else {
                long deadline = android.os.SystemClock.elapsedRealtime() + 4_000L;
                while (android.os.SystemClock.elapsedRealtime() < deadline) {
                    try {
                        p.exitValue();
                        break;
                    } catch (IllegalThreadStateException running) {
                        Thread.sleep(50L);
                    }
                }
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }
}
