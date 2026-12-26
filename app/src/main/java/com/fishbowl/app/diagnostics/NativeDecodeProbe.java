package com.fishbowl.app.diagnostics;

import android.annotation.TargetApi;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;

import java.io.File;
import java.nio.ByteBuffer;

/** Tests an explicitly named Android hardware decoder, independently of Jellyfin or FFmpeg. */
public final class NativeDecodeProbe {
    interface SafetyCheck { String stopReason(); }

    static final class Result {
        String status = "failed";
        String decoder;
        String failureCategory;
        int frames;
        boolean endOfStream;
        long elapsedMs;
    }

    private NativeDecodeProbe() {}

    static Result decode(File fixture, String mime, int expectedFrames, long timeoutMs, SafetyCheck safety) {
        Result result = new Result();
        // Pre-29 codec names are not a reliable hardware/software classification.
        if (Build.VERSION.SDK_INT < 29) {
            result.status = "hardware_classification_unavailable";
            return result;
        }
        long started = SystemClock.elapsedRealtime();
        MediaExtractor extractor = null;
        MediaCodec codec = null;
        try {
            String reason = safety.stopReason();
            if (reason != null) { result.status = reason; return result; }
            extractor = new MediaExtractor();
            extractor.setDataSource(fixture.getAbsolutePath());
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                if (mime.equals(candidate.getString(MediaFormat.KEY_MIME))) {
                    extractor.selectTrack(i);
                    format = candidate;
                    break;
                }
            }
            if (format == null) {
                result.status = "fixture_invalid";
                return result;
            }
            result.decoder = findHardwareDecoder(mime, format);
            if (result.decoder == null) {
                result.status = "no_compatible_hardware_decoder";
                return result;
            }
            reason = safety.stopReason();
            if (reason != null) { result.status = reason; return result; }
            codec = MediaCodec.createByCodecName(result.decoder);
            // ByteBuffer output (no Surface) is required to count decoded frames, not rendered frames.
            codec.configure(format, null, null, 0);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputEnded = false;
            long nextSafety = 0;
            while (!result.endOfStream) {
                long now = SystemClock.elapsedRealtime();
                if (now - started >= timeoutMs) {
                    result.status = "timeout";
                    return result;
                }
                if (now >= nextSafety) {
                    reason = safety.stopReason();
                    if (reason != null) { result.status = reason; return result; }
                    nextSafety = now + 500;
                }
                if (!inputEnded) {
                    int inputIndex = codec.dequeueInputBuffer(10_000);
                    if (inputIndex >= 0) {
                        ByteBuffer input = codec.getInputBuffer(inputIndex);
                        if (input == null) throw new IllegalStateException("No input buffer");
                        input.clear();
                        int size = extractor.readSampleData(input, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnded = true;
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int outputIndex = codec.dequeueOutputBuffer(info, 10_000);
                if (outputIndex >= 0) {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0)
                        result.frames++;
                    result.endOfStream = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(outputIndex, false);
                }
            }
            reason = safety.stopReason();
            result.status = reason != null ? reason
                    : SystemClock.elapsedRealtime() - started >= timeoutMs ? "timeout"
                    : complete(result.frames, expectedFrames, result.endOfStream) ? "completed" : "incomplete_output";
        } catch (Exception e) {
            // Do not store vendor exception messages, paths or other uncontrolled text.
            result.failureCategory = e.getClass().getSimpleName();
            result.status = "failed";
        } finally {
            // Include extraction, codec discovery, initialization and draining, not release.
            result.elapsedMs = SystemClock.elapsedRealtime() - started;
            if (codec != null) {
                try { codec.release(); }
                catch (RuntimeException e) { result.status = "cleanup_failed"; }
            }
            if (extractor != null) {
                try { extractor.release(); }
                catch (RuntimeException e) { result.status = "cleanup_failed"; }
            }
        }
        return result;
    }

    static boolean complete(int frames, int expectedFrames, boolean endOfStream) {
        return endOfStream && expectedFrames > 0 && frames == expectedFrames;
    }

    @TargetApi(29)
    public static java.util.List<com.fishbowl.app.core.DeviceCapabilityModel.CodecEntry> probeCodecEntries(String[] mimes) {
        java.util.List<com.fishbowl.app.core.DeviceCapabilityModel.CodecEntry> raw = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT < 29 || mimes == null) return raw;
        try {
            MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            for (MediaCodecInfo info : infos) {
                boolean hw = info.isHardwareAccelerated();
                boolean swOnly = info.isSoftwareOnly();
                boolean isAlias = info.isAlias();
                boolean isVendor = info.isVendor();
                String name = info.getName();
                String canonical = info.getCanonicalName();
                if (!hw || swOnly || com.fishbowl.app.core.DeviceCapabilityModel.isSoftwareCodecName(name)
                        || com.fishbowl.app.core.DeviceCapabilityModel.isSoftwareCodecName(canonical)) {
                    continue;
                }
                for (String type : info.getSupportedTypes()) {
                    boolean wanted = false;
                    for (String mime : mimes) {
                        if (mime.equalsIgnoreCase(type)) { wanted = true; break; }
                    }
                    if (!wanted) continue;
                    String shortCodec = com.fishbowl.app.core.DeviceCapabilityModel.shortCodecFromMime(type);
                    int maxW = 0;
                    int maxH = 0;
                    double maxFps = 0.0;
                    int maxInst = 0;
                    boolean supports10Bit = false;
                    boolean supportsHdr10 = false;
                    String colorCsv = "";
                    try {
                        MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                        MediaCodecInfo.VideoCapabilities vc = caps.getVideoCapabilities();
                        if (vc != null) {
                            maxW = vc.getSupportedWidths().getUpper();
                            maxH = vc.getSupportedHeights().getUpper();
                            maxFps = vc.getSupportedFrameRates().getUpper();
                        }
                        maxInst = caps.getMaxSupportedInstances();
                        if (caps.profileLevels != null) {
                            for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                                if ("hevc".equals(shortCodec)) {
                                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10) {
                                        supports10Bit = true;
                                    } else if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                                            || pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus) {
                                        supports10Bit = true;
                                        supportsHdr10 = true;
                                    }
                                } else if ("vp9".equals(shortCodec)) {
                                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2
                                            || pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR) {
                                        supports10Bit = true;
                                    }
                                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR
                                            || pl.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus) {
                                        supportsHdr10 = true;
                                    }
                                } else if ("av1".equals(shortCodec)) {
                                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10) {
                                        supports10Bit = true;
                                    } else if (pl.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10
                                            || pl.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus) {
                                        supports10Bit = true;
                                        supportsHdr10 = true;
                                    }
                                }
                            }
                        }
                        if (caps.colorFormats != null && caps.colorFormats.length > 0) {
                            java.util.Set<String> fmts = new java.util.LinkedHashSet<>();
                            for (int f : caps.colorFormats) {
                                if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) fmts.add("yuv420_flex");
                                else if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) fmts.add("nv12");
                                else if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) fmts.add("yuv420p");
                                else if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) fmts.add("surface");
                                else if (Build.VERSION.SDK_INT >= 33
                                        && f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010) {
                                    fmts.add("p010");
                                    supports10Bit = true;
                                }
                            }
                            colorCsv = String.join(",", fmts);
                        }
                    } catch (IllegalArgumentException ignored) {}
                    raw.add(new com.fishbowl.app.core.DeviceCapabilityModel.CodecEntry(
                            name, canonical, type, shortCodec, info.isEncoder(),
                            isAlias, hw, swOnly, isVendor, maxW, maxH, maxFps,
                            maxInst, supports10Bit, supportsHdr10, colorCsv));
                }
            }
        } catch (RuntimeException ignored) {}
        return com.fishbowl.app.core.DeviceCapabilityModel.deduplicateCodecs(raw);
    }

    @TargetApi(29)
    public static org.json.JSONArray probeCodecInventory(String[] mimes) {
        org.json.JSONArray result = new org.json.JSONArray();
        for (com.fishbowl.app.core.DeviceCapabilityModel.CodecEntry entry : probeCodecEntries(mimes)) {
            result.put(entry.toJson());
        }
        return result;
    }

    @TargetApi(29)
    private static String findHardwareDecoder(String mime, MediaFormat format) {
        // REGULAR_CODECS avoids secure/tunneled-only components; no implicit software fallback.
        String fallbackOmx = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || !info.isHardwareAccelerated() || info.isSoftwareOnly()) continue;
            if (info.isAlias()) continue;
            String name = info.getName();
            if (com.fishbowl.app.core.DeviceCapabilityModel.isSoftwareCodecName(name)) continue;
            for (String type : info.getSupportedTypes()) {
                if (!mime.equalsIgnoreCase(type)) continue;
                try {
                    if (info.getCapabilitiesForType(type).isFormatSupported(format)) {
                        if (name.toLowerCase(java.util.Locale.US).startsWith("c2.")) return name;
                        if (fallbackOmx == null) fallbackOmx = name;
                    }
                } catch (IllegalArgumentException ignored) {
                    // Continue with the next hardware candidate.
                }
            }
        }
        return fallbackOmx;
    }
}
