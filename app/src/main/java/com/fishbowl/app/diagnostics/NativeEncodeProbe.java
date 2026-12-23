package com.fishbowl.app.diagnostics;

import android.annotation.TargetApi;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;

import java.nio.ByteBuffer;

/**
 * Tests an explicitly named Android hardware video encoder via MediaCodec Image input,
 * independently of bundled FFmpeg or Jellyfin transcoding.
 */
final class NativeEncodeProbe {
    static final class Result {
        String status = "failed";
        String encoder;
        String failureCategory;
        int outputFrames;
        long outputBytes;
        boolean endOfStream;
        long elapsedMs;
    }

    private NativeEncodeProbe() {}

    static boolean complete(int outputFrames, long outputBytes, boolean endOfStream) {
        return endOfStream && outputFrames > 0 && outputBytes > 0L;
    }

    static Result encode(String mime, int width, int height, int fps, int bitrate,
                         int frameCount, long timeoutMs, NativeDecodeProbe.SafetyCheck safety) {
        Result result = new Result();
        if (Build.VERSION.SDK_INT < 29) {
            result.status = "hardware_classification_unavailable";
            return result;
        }
        long started = SystemClock.elapsedRealtime();
        MediaCodec codec = null;
        try {
            String reason = safety.stopReason();
            if (reason != null) { result.status = reason; return result; }
            MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            result.encoder = findHardwareEncoder(mime, format);
            if (result.encoder == null) {
                result.status = "no_compatible_hardware_encoder";
                return result;
            }
            reason = safety.stopReason();
            if (reason != null) { result.status = reason; return result; }

            codec = MediaCodec.createByCodecName(result.encoder);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int submitted = 0;
            boolean inputEnded = false;
            long frameDurationUs = 1_000_000L / Math.max(1, fps);
            long nextSafety = 0L;

            while (!result.endOfStream) {
                long now = SystemClock.elapsedRealtime();
                if (now - started >= timeoutMs) {
                    result.status = "timeout";
                    return result;
                }
                if (now >= nextSafety) {
                    reason = safety.stopReason();
                    if (reason != null) { result.status = reason; return result; }
                    nextSafety = now + 500L;
                }
                if (!inputEnded) {
                    int inputIndex = codec.dequeueInputBuffer(10_000);
                    if (inputIndex >= 0) {
                        if (submitted >= frameCount) {
                            codec.queueInputBuffer(inputIndex, 0, 0,
                                    submitted * frameDurationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnded = true;
                        } else {
                            Image image = codec.getInputImage(inputIndex);
                            if (image == null) throw new IllegalStateException("No input image");
                            int queueSize = fillSyntheticYuv(image, width, height, submitted);
                            codec.queueInputBuffer(inputIndex, 0, queueSize,
                                    submitted * frameDurationUs, 0);
                            submitted++;
                        }
                    }
                }
                int outputIndex = codec.dequeueOutputBuffer(info, 10_000);
                if (outputIndex >= 0) {
                    if (info.size > 0) {
                        result.outputBytes += info.size;
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            result.outputFrames++;
                        }
                    }
                    result.endOfStream = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(outputIndex, false);
                }
            }

            reason = safety.stopReason();
            result.status = reason != null ? reason
                    : SystemClock.elapsedRealtime() - started >= timeoutMs ? "timeout"
                    : complete(result.outputFrames, result.outputBytes, result.endOfStream)
                    ? "completed" : "incomplete_output";
        } catch (Exception e) {
            result.failureCategory = e.getClass().getSimpleName();
            result.status = "failed";
        } finally {
            result.elapsedMs = SystemClock.elapsedRealtime() - started;
            if (codec != null) {
                try { codec.release(); }
                catch (RuntimeException e) { result.status = "cleanup_failed"; }
            }
        }
        return result;
    }

    private static int fillSyntheticYuv(Image image, int width, int height, int frameIndex) {
        Image.Plane[] planes = image.getPlanes();
        for (int p = 0; p < planes.length; p++) {
            ByteBuffer buf = planes[p].getBuffer();
            int rowStride = planes[p].getRowStride();
            int pixelStride = planes[p].getPixelStride();
            int planeWidth = p == 0 ? width : width / 2;
            int planeHeight = p == 0 ? height : height / 2;
            int limit = buf.capacity();
            byte shift = (byte) ((frameIndex * 7) & 0xFF);
            for (int row = 0; row < planeHeight; row++) {
                int rowStart = row * rowStride;
                if (rowStart >= limit) break;
                if (p == 0 && pixelStride == 1) {
                    int value = (row * 255 / Math.max(1, planeHeight) + (shift & 0xFF)) & 0xFF;
                    for (int col = 0; col < planeWidth; col++) {
                        int idx = rowStart + col;
                        if (idx >= limit) break;
                        buf.put(idx, (byte) ((value + col / 8) & 0xFF));
                    }
                } else {
                    byte fill = p == 1 ? (byte) (128 + (frameIndex % 32)) : (byte) (128 - (frameIndex % 32));
                    for (int col = 0; col < planeWidth; col++) {
                        int idx = rowStart + col * pixelStride;
                        if (idx >= limit) break;
                        buf.put(idx, fill);
                    }
                }
            }
        }
        // Standard 12-bpp YUV420 logical frame size (safe for semiplanar NV12/NV21 aliasing).
        return width * height * 3 / 2;
    }

    @TargetApi(29)
    private static String findHardwareEncoder(String mime, MediaFormat format) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder() || !info.isHardwareAccelerated() || info.isSoftwareOnly()) continue;
            for (String type : info.getSupportedTypes()) {
                if (!mime.equalsIgnoreCase(type)) continue;
                try {
                    if (info.getCapabilitiesForType(type).isFormatSupported(format)) {
                        return info.getName();
                    }
                } catch (IllegalArgumentException ignored) {}
            }
        }
        return null;
    }
}
