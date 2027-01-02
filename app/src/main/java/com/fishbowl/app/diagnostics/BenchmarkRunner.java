package com.fishbowl.app.diagnostics;

import android.content.Context;
import android.os.SystemClock;
import com.fishbowl.app.JellyfinController;
import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.core.NativeRuntimeEnvironment;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Explicit synthetic codec benchmarks. Only generated, app-private temporary fixtures are used. */
public final class BenchmarkRunner {
    public interface Listener { void finished(String message); }
    public interface ProgressListener { void progress(String status); }

    private static volatile String currentProgress = "";
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean CANCELLED = new AtomicBoolean(false);
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FishbowlBenchmark");
        t.setDaemon(true);
        return t;
    });

    private static volatile Process unconfirmedChild;

    private BenchmarkRunner() {}
    public static boolean isRunning() { return RUNNING.get(); }
    public static String getCurrentProgress() { return currentProgress; }
    public static void cancel() { CANCELLED.set(true); }

    private static void emitProgress(ProgressListener listener, String text) {
        currentProgress = text;
        if (listener != null) listener.progress(text);
    }

    private static boolean serverStopped() {
        JellyfinController c = JellyfinController.getInstance();
        JellyfinController.State state = c.getState();
        return (state == JellyfinController.State.STOPPED || state == JellyfinController.State.UNINITIALIZED
                || state == JellyfinController.State.FAILED || state == JellyfinController.State.CRASHED
                || state == JellyfinController.State.CRASH_LOOP)
                && !c.isProcessActive() && !c.isPortListening(8096, 100);
    }

    private static boolean isProcessAlive(Process proc) {
        if (proc == null) return false;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            return proc.isAlive();
        }
        try {
            proc.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private static void forceDestroy(Process proc) {
        if (proc == null) return;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            proc.destroyForcibly();
        } else {
            proc.destroy();
        }
    }

    private static void waitForExit(Process proc, long timeoutMs) throws InterruptedException {
        if (proc == null) return;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            return;
        }
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (isProcessAlive(proc) && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(50);
        }
    }

    private static String unsafeReason(Context context) {
        if (CANCELLED.get()) return "cancelled";
        if (isProcessAlive(unconfirmedChild)) return "previous_child_still_running";
        if (!serverStopped()) return "server_active";
        JSONObject device = PerformanceSampler.deviceState(context);
        if (device.optInt("thermalStatus", -1) >= 3) return "thermal_severe";
        // Synthetic hardware and SW tests use less memory than real transcoding,
        // but should not run if Android reports low RAM or less than 384 MiB available.
        if (device.optBoolean("lowMemory") || device.optLong("ramAvailableBytes", Long.MAX_VALUE) < 384L * 1024 * 1024)
            return "low_memory";
        return null;
    }

    private static final class Output {
        private final StringBuilder tail = new StringBuilder();
        synchronized void add(String line) {
            tail.append(line).append('\n');
            if (tail.length() > 32_768) tail.delete(0, tail.length() - 32_768);
        }
        synchronized String snapshot() { return tail.toString(); }
    }

    private static final class Result {
        String status = "failed";
        Integer exitCode;
        String output = "";
        long elapsedMs;
        long procVmHwmKiB = -1L;
    }

    static int parseProcessPid(String processToString) {
        if (processToString == null || processToString.isEmpty()) return -1;
        Matcher m = Pattern.compile("\\bpid=(\\d+)\\b").matcher(processToString);
        if (!m.find()) return -1;
        try {
            int pid = Integer.parseInt(m.group(1));
            return pid > 0 ? pid : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /** Extracts child VmHWM (peak RSS in KiB), falling back to VmRSS if HWM is absent. */
    static long parseVmHwmKiB(String procStatusText) {
        if (procStatusText == null || procStatusText.isEmpty()) return -1L;
        Matcher hwm = Pattern.compile("(?m)^VmHWM:\\s+(\\d+)\\s+kB\\b").matcher(procStatusText);
        if (hwm.find()) {
            try { return Long.parseLong(hwm.group(1)); } catch (NumberFormatException ignored) {}
        }
        Matcher rss = Pattern.compile("(?m)^VmRSS:\\s+(\\d+)\\s+kB\\b").matcher(procStatusText);
        if (rss.find()) {
            try { return Long.parseLong(rss.group(1)); } catch (NumberFormatException ignored) {}
        }
        return -1L;
    }

    private static long readProcPeakRssKiB(int pid) {
        if (pid <= 0) return -1L;
        File statusFile = new File("/proc/" + pid + "/status");
        if (!statusFile.isFile()) return -1L;
        StringBuilder sb = new StringBuilder(1024);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(statusFile)))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("VmHWM:") || line.startsWith("VmRSS:")) {
                    sb.append(line).append('\n');
                }
            }
        } catch (Exception ignored) {
            return -1L;
        }
        return parseVmHwmKiB(sb.toString());
    }

    private static Result execute(Context context, List<String> args, long timeoutMs) {
        Result result = new Result();
        Process proc = null;
        Thread reader = null;
        Output output = new Output();
        long start = SystemClock.elapsedRealtime();
        try {
            String unsafe = unsafeReason(context);
            if (unsafe != null) { result.status = unsafe; return result; }
            List<String> command = new ArrayList<>();
            command.add(com.fishbowl.app.core.NativeExecutables.resolveFfmpegExecutable(context, AppPaths.getPrefixDir()).getAbsolutePath());
            command.addAll(args);
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            NativeRuntimeEnvironment.apply(builder.environment(), AppPaths.getPrefixDir(), true);
            builder.environment().put("HOME", AppPaths.getHomeDir().getAbsolutePath());
            builder.environment().put("TMPDIR", context.getCacheDir().getAbsolutePath());
            proc = builder.start();
            int childPid = parseProcessPid(proc.toString());
            long initialRss = readProcPeakRssKiB(childPid);
            if (initialRss > result.procVmHwmKiB) result.procVmHwmKiB = initialRss;
            final Process running = proc;
            reader = new Thread(() -> {
                try (BufferedReader stream = new BufferedReader(new InputStreamReader(running.getInputStream()))) {
                    String line;
                    while ((line = stream.readLine()) != null) output.add(line);
                } catch (Exception ignored) {}
            }, "FishbowlBenchmarkOutput");
            reader.setDaemon(true);
            reader.start();
            long nextSafetyCheck = SystemClock.elapsedRealtime();
            while (isProcessAlive(proc)) {
                long sampleRss = readProcPeakRssKiB(childPid);
                if (sampleRss > result.procVmHwmKiB) result.procVmHwmKiB = sampleRss;
                long now = SystemClock.elapsedRealtime();
                if (CANCELLED.get()) { result.status = "cancelled"; break; }
                if (now - start > timeoutMs) { result.status = "timeout"; break; }
                if (now >= nextSafetyCheck) {
                    unsafe = unsafeReason(context);
                    if (unsafe != null) { result.status = unsafe; break; }
                    nextSafetyCheck = now + 500;
                }
                Thread.sleep(100);
            }
            if (!isProcessAlive(proc)) {
                result.exitCode = proc.exitValue();
                result.status = result.exitCode == 0 ? "completed" : "failed";
            }
        } catch (InterruptedException e) {
            result.status = "cancelled";
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            result.status = "launch_failed";
        } finally {
            result.elapsedMs = SystemClock.elapsedRealtime() - start;
            if (isProcessAlive(proc)) {
                forceDestroy(proc);
                // No subsequent benchmark may begin until this child exits (or cleanup fails).
                try { waitForExit(proc, 2000L); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (isProcessAlive(proc)) {
                    unconfirmedChild = proc;
                    result.status = "cleanup_failed";
                }
            }
            if (reader != null) {
                try { reader.join(1000); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            result.output = output.snapshot();
        }
        return result;
    }

    static Double lastNumber(String output, String key) {
        Matcher m = Pattern.compile("(?m)(?:^|\\s)" + Pattern.quote(key)
                + "\\s*=\\s*([0-9]+(?:\\.[0-9]+)?)").matcher(output);
        Double value = null;
        while (m.find()) value = Double.parseDouble(m.group(1));
        return value;
    }

    /**
     * Prefers child `/proc/<pid>/status` VmHWM because forked children on Linux/Android can inherit
     * the parent app's `ru_maxrss` across execve(), producing identical misleading readings.
     */
    private static void applyPeakRssMetrics(JSONObject item, Result result) {
        Double ffmpegMaxRss = lastNumber(result.output, "maxrss");
        if (ffmpegMaxRss != null) {
            DiagnosticHistory.put(item, "ffmpegMaxRssKiB", ffmpegMaxRss);
        }
        if (result.procVmHwmKiB > 0L) {
            DiagnosticHistory.put(item, "peakRssKiB", result.procVmHwmKiB);
            DiagnosticHistory.put(item, "peakRssSource", "proc_vmhwm");
        } else if (ffmpegMaxRss != null) {
            DiagnosticHistory.put(item, "peakRssKiB", ffmpegMaxRss);
            DiagnosticHistory.put(item, "peakRssSource", "ffmpeg_maxrss");
        }
    }

    /** Parses FFmpeg `-benchmark` summary line (`bench: utime=Xs stime=Ys rtime=Zs`). */
    static void applyBenchCpuMetrics(JSONObject item, String output) {
        Double utime = lastNumber(output, "utime");
        Double stime = lastNumber(output, "stime");
        Double rtime = lastNumber(output, "rtime");
        if (utime != null) DiagnosticHistory.put(item, "cpuUserSec", utime);
        if (stime != null) DiagnosticHistory.put(item, "cpuSysSec", stime);
        if (utime != null || stime != null) {
            double totalCpu = (utime != null ? utime : 0.0) + (stime != null ? stime : 0.0);
            DiagnosticHistory.put(item, "cpuTotalSec", totalCpu);
            if (rtime != null && rtime > 0.0) {
                DiagnosticHistory.put(item, "cpuPercentSingleCore", (totalCpu / rtime) * 100.0);
            }
        }
    }

    /** Turns internal benchmark block/failure codes into understandable user-facing text. */
    public static String explainBlockReason(String rawStatus) {
        if (rawStatus == null || rawStatus.trim().isEmpty()) return "Unknown error.";
        String key = rawStatus.trim().toLowerCase(java.util.Locale.ROOT);
        switch (key) {
            case "server_active":
                return "Stop Jellyfin first so benchmarks have full CPU, RAM, and MediaCodec access.";
            case "thermal_severe":
                return "Phone is too warm (Thermal Status >= 3). Let it cool down before running benchmarks.";
            case "low_memory":
                return "Less than 384 MiB RAM is free. Close background apps and try again.";
            case "previous_child_still_running":
                return "A previous benchmark process is still exiting. Wait a moment and retry.";
            case "cancelled":
                return "Cancelled before finishing. Earlier completed records were kept.";
            case "timeout":
                return "Test exceeded the 30-second limit and was stopped safely.";
            case "cleanup_failed":
                return "Could not confirm the FFmpeg test process exited cleanly.";
            case "launch_failed":
                return "Could not start the bundled FFmpeg binary.";
            case "incomplete_output":
                return "Test finished without producing all expected frames.";
            case "encoder_not_built":
                return "This FFmpeg build does not include that encoder.";
            case "decoder_not_built":
                return "This FFmpeg build does not include that decoder.";
            case "encoder_initialization_failed":
                return "Hardware encoder could not be initialized on this device.";
            case "decoder_initialization_failed":
                return "Hardware decoder could not be initialized for this test clip.";
            case "no_compatible_hardware_decoder":
                return "No compatible hardware decoder was advertised for this codec.";
            case "no_compatible_hardware_encoder":
                return "No compatible hardware encoder was advertised for this codec.";
            case "permission_denied":
                return "Android denied permission to run the test binary.";
            case "linker_failure":
                return "Native library linking failed for the bundled binary.";
            default:
                return rawStatus.replace('_', ' ');
        }
    }

    static String failureCategory(String output) {
        String lower = output.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("permission denied")) return "permission_denied";
        if (lower.contains("unknown encoder")) return "encoder_not_built";
        if (lower.contains("unknown decoder")) return "decoder_not_built";
        if (lower.contains("can't configure decoder") || lower.contains("could not open decoder")
                || lower.contains("error while opening decoder")) return "decoder_initialization_failed";
        if (lower.contains("cannot link executable") || lower.contains("not found: needed")) return "linker_failure";
        if (lower.contains("can't configure encoder") || lower.contains("could not open encoder")) return "encoder_initialization_failed";
        return "ffmpeg_error";
    }

    static String classifyMediaCodecEncodePath(String encoderName, String ffmpegOutput, boolean hasAndroidHwEncoder) {
        if ("libx264".equals(encoderName)) return "full_sw";
        if (encoderName != null && encoderName.endsWith("_mediacodec")) {
            if (!hasAndroidHwEncoder
                    || com.fishbowl.app.core.HardwareAccelerationPolicy.mentionsSoftwareMediaCodecFallback(ffmpegOutput)) {
                return "sw_codec2_fallback";
            }
            return "hybrid_encode";
        }
        return "hybrid_encode";
    }

    static String classifyMediaCodecDecodeBackend(String decoderName, String swDecoder,
                                                    String ffmpegOutput, boolean hasAndroidHwCodec) {
        if (decoderName != null && decoderName.equals(swDecoder)) return "software";
        if (decoderName != null && decoderName.endsWith("_mediacodec")) {
            if (!hasAndroidHwCodec
                    || com.fishbowl.app.core.HardwareAccelerationPolicy.mentionsSoftwareMediaCodecFallback(ffmpegOutput)) {
                return "ffmpeg_mediacodec_sw_fallback";
            }
            return "ffmpeg_mediacodec";
        }
        return "ffmpeg_v4l2m2m";
    }

    private static java.util.Set<String> probeAndroidHwCodecs(boolean wantEncoder) {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            java.util.List<com.fishbowl.app.core.DeviceCapabilityModel.CodecEntry> entries =
                    NativeDecodeProbe.probeCodecEntries(
                            new String[]{"video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01"});
            for (com.fishbowl.app.core.DeviceCapabilityModel.CodecEntry c : entries) {
                if (c.encoder == wantEncoder && c.hardwareAccelerated && !c.softwareOnly && !c.shortCodec.isEmpty()) {
                    out.add(c.shortCodec);
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static String runEncodeSuiteInternal(Context app, String runId, String ffmpegVersion,
                                                 ProgressListener progressListener) {
        String message = null;
        java.util.Set<String> androidHwEncoders = probeAndroidHwCodecs(true);
        for (String encoder : new String[]{"libx264", "h264_v4l2m2m", "h264_mediacodec"}) {
            String block = unsafeReason(app);
            if (block != null) return "Benchmark stopped: " + block.replace('_', ' ');
            emitProgress(progressListener, "Testing FFmpeg encoder " + encoder + "…");
            JSONObject item = DiagnosticHistory.entry("synthetic_encode");
            DiagnosticHistory.put(item, "runId", runId);
            DiagnosticHistory.put(item, "chipset", DiagnosticHistory.chipsetLabel());
            DiagnosticHistory.put(item, "ffmpegVersion", ffmpegVersion);
            DiagnosticHistory.put(item, "encoder", encoder);
            DiagnosticHistory.put(item, "decoder", "lavfi_testsrc2");
            DiagnosticHistory.put(item, "codec", "h264");
            DiagnosticHistory.put(item, "processingPath", "libx264".equals(encoder) ? "full_sw" : "hybrid_encode");
            DiagnosticHistory.put(item, "input", "testsrc2");
            DiagnosticHistory.put(item, "width", 1280);
            DiagnosticHistory.put(item, "height", 720);
            DiagnosticHistory.put(item, "inputFps", 30);
            DiagnosticHistory.put(item, "durationSeconds", 3);
            DiagnosticHistory.put(item, "targetBitrate", 2_000_000);
            DiagnosticHistory.put(item, "deviceBefore", PerformanceSampler.deviceState(app));

            List<String> args = new ArrayList<>(Arrays.asList("-hide_banner", "-nostdin",
                    "-benchmark", "-progress", "pipe:1", "-nostats",
                    "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30",
                    "-t", "3", "-c:v", encoder));
            if ("libx264".equals(encoder)) {
                args.addAll(Arrays.asList("-preset", "veryfast", "-b:v", "2M", "-pix_fmt", "yuv420p"));
            } else if (encoder.endsWith("_mediacodec")) {
                args.addAll(Arrays.asList("-ndk_codec", "1", "-ndk_async", "1", "-b:v", "2M", "-pix_fmt", "nv12"));
            } else {
                args.addAll(Arrays.asList("-b:v", "2M", "-pix_fmt", "yuv420p"));
            }
            args.addAll(Arrays.asList("-an", "-f", "null", "-"));
            Result result = execute(app, args, 30_000L);
            Double frames = lastNumber(result.output, "frame");
            if ("completed".equals(result.status) && (frames == null || frames < 90)) {
                result.status = "incomplete_output";
            }
            DiagnosticHistory.put(item, "status", result.status);
            DiagnosticHistory.put(item, "exitCode", result.exitCode);
            DiagnosticHistory.put(item, "elapsedMs", result.elapsedMs);
            DiagnosticHistory.put(item, "frames", frames);
            Double wallSeconds = lastNumber(result.output, "rtime");
            DiagnosticHistory.put(item, "ffmpegWallSeconds", wallSeconds);
            DiagnosticHistory.put(item, "fps", frames != null && wallSeconds != null && wallSeconds > 0
                    ? frames / wallSeconds : null);
            DiagnosticHistory.put(item, "reportedFps", lastNumber(result.output, "fps"));
            DiagnosticHistory.put(item, "speedX", lastNumber(result.output, "speed"));
            DiagnosticHistory.put(item, "processingPath",
                    classifyMediaCodecEncodePath(encoder, result.output, androidHwEncoders.contains("h264")));
            if (encoder.endsWith("_mediacodec")) {
                String comp = com.fishbowl.app.core.HardwareAccelerationPolicy.extractMediaCodecComponentName(result.output);
                if (!comp.isEmpty()) DiagnosticHistory.put(item, "mediacodecComponent", comp);
            }
            applyPeakRssMetrics(item, result);
            applyBenchCpuMetrics(item, result.output);
            DiagnosticHistory.put(item, "deviceAfter", PerformanceSampler.deviceState(app));
            if ("failed".equals(result.status) || "launch_failed".equals(result.status))
                DiagnosticHistory.put(item, "failureCategory", failureCategory(result.output));
            DiagnosticHistory.benchmark(app, item);
            if (!"completed".equals(result.status) && !"failed".equals(result.status)) {
                return "Benchmark stopped: " + result.status.replace('_', ' ');
            }
        }
        if (unsafeReason(app) == null) {
            for (String codec : new String[]{"h264", "hevc"}) {
                String block = unsafeReason(app);
                if (block != null) return "Benchmark stopped: " + block.replace('_', ' ');
                emitProgress(progressListener, "Testing Android HW encoder " + codec.toUpperCase(java.util.Locale.US) + "…");
                String mime = "hevc".equals(codec) ? "video/hevc" : "video/avc";
                JSONObject item = DiagnosticHistory.entry("android_encode");
                DiagnosticHistory.put(item, "runId", runId);
                DiagnosticHistory.put(item, "chipset", DiagnosticHistory.chipsetLabel());
                DiagnosticHistory.put(item, "backend", "android_mediacodec_encoder");
                DiagnosticHistory.put(item, "codec", codec);
                DiagnosticHistory.put(item, "decoder", "synthetic_buffer");
                DiagnosticHistory.put(item, "processingPath", "full_hw");
                DiagnosticHistory.put(item, "width", 1280);
                DiagnosticHistory.put(item, "height", 720);
                DiagnosticHistory.put(item, "inputFps", DECODE_FPS);
                DiagnosticHistory.put(item, "targetBitrate", 2_000_000);
                DiagnosticHistory.put(item, "deviceBefore", PerformanceSampler.deviceState(app));
                NativeEncodeProbe.Result enc = NativeEncodeProbe.encode(
                        mime, 1280, 720, DECODE_FPS, 2_000_000,
                        DECODE_FRAMES, 30_000L, () -> unsafeReason(app));
                DiagnosticHistory.put(item, "encoder", enc.encoder);
                DiagnosticHistory.put(item, "status", enc.status);
                DiagnosticHistory.put(item, "outputFrames", enc.outputFrames);
                DiagnosticHistory.put(item, "outputBytes", enc.outputBytes);
                DiagnosticHistory.put(item, "endOfStream", enc.endOfStream);
                DiagnosticHistory.put(item, "elapsedMs", enc.elapsedMs);
                if (enc.elapsedMs > 0 && enc.outputFrames > 0) {
                    double fps = enc.outputFrames * 1000.0 / enc.elapsedMs;
                    DiagnosticHistory.put(item, "fps", fps);
                    DiagnosticHistory.put(item, "speedX", fps / DECODE_FPS);
                }
                if (enc.failureCategory != null) {
                    DiagnosticHistory.put(item, "failureCategory", enc.failureCategory);
                }
                DiagnosticHistory.put(item, "deviceAfter", PerformanceSampler.deviceState(app));
                DiagnosticHistory.benchmark(app, item);
                if (!shouldContinue(enc.status) && !"no_compatible_hardware_encoder".equals(enc.status)) {
                    return "Benchmark stopped: " + enc.status.replace('_', ' ');
                }
            }
        }
        return message;
    }

    public static boolean start(Context context, Listener listener) {
        if (!RUNNING.compareAndSet(false, true)) return false;
        CANCELLED.set(false);
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            String message = "Benchmark finished. View history for results.";
            try {
                String block = unsafeReason(app);
                if (block != null) {
                    message = "Benchmark not started: " + block.replace('_', ' ');
                    return;
                }
                Result version = execute(app, Arrays.asList("-version"), 5000);
                String ffmpegVersion = "unknown";
                Matcher matcher = Pattern.compile("(?m)^ffmpeg version ([^\\s]+)").matcher(version.output);
                if (matcher.find()) ffmpegVersion = matcher.group(1);
                if (!"completed".equals(version.status)) {
                    JSONObject item = DiagnosticHistory.entry("ffmpeg_probe");
                    DiagnosticHistory.put(item, "status", version.status);
                    DiagnosticHistory.put(item, "exitCode", version.exitCode);
                    DiagnosticHistory.put(item, "failureCategory", failureCategory(version.output));
                    DiagnosticHistory.benchmark(app, item);
                    message = "FFmpeg probe failed: " + version.status;
                    return;
                }
                String runId = java.util.UUID.randomUUID().toString();
                recordCodecInventory(app, runId, ffmpegVersion);
                String stopped = runEncodeSuiteInternal(app, runId, ffmpegVersion, null);
                if (stopped != null) message = stopped;
            } catch (RuntimeException e) {
                message = "Benchmark failed: " + e.getClass().getSimpleName();
            } finally {
                currentProgress = "";
                RUNNING.set(false);
                if (listener != null) listener.finished(message);
            }
        });
        return true;
    }

    public static boolean maybeStartAutoSuite(Context context, ProgressListener progress, Listener listener) {
        if (!DiagnosticHistory.shouldRunAutoSuite(context)) return false;
        if (unsafeReason(context) != null) return false;
        return startAll(context, progress, listener);
    }

    public static boolean startAll(Context context, ProgressListener progress, Listener listener) {
        if (!RUNNING.compareAndSet(false, true)) return false;
        CANCELLED.set(false);
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            String message = "All-in-one suite complete.";
            boolean completedCleanly = false;
            try {
                String block = unsafeReason(app);
                if (block != null) {
                    message = "Suite not started: " + block.replace('_', ' ');
                    return;
                }
                emitProgress(progress, "Checking FFmpeg and hardware codecs…");
                Result version = execute(app, Arrays.asList("-version"), 5000);
                Matcher matcher = Pattern.compile("(?m)^ffmpeg version ([^\\s]+)").matcher(version.output);
                String ffmpegVersion = matcher.find() ? matcher.group(1) : "unknown";
                String runId = java.util.UUID.randomUUID().toString();
                if (!"completed".equals(version.status)) {
                    JSONObject item = DiagnosticHistory.entry("ffmpeg_probe");
                    DiagnosticHistory.put(item, "runId", runId);
                    DiagnosticHistory.put(item, "status", version.status);
                    DiagnosticHistory.put(item, "exitCode", version.exitCode);
                    DiagnosticHistory.put(item, "failureCategory", failureCategory(version.output));
                    DiagnosticHistory.benchmark(app, item);
                    message = "FFmpeg probe failed: " + version.status;
                    return;
                }
                JSONObject idle = DiagnosticHistory.entry("idle_snapshot");
                DiagnosticHistory.put(idle, "runId", runId);
                DiagnosticHistory.put(idle, "chipset", DiagnosticHistory.chipsetLabel());
                DiagnosticHistory.put(idle, "device", PerformanceSampler.deviceState(app));
                DiagnosticHistory.put(idle, "status", "completed");
                DiagnosticHistory.benchmark(app, idle);

                recordCodecInventory(app, runId, ffmpegVersion);

                String encStop = runEncodeSuiteInternal(app, runId, ffmpegVersion, progress);
                if (encStop != null) {
                    message = encStop;
                    return;
                }
                String decStop = runDecodeSuiteInternal(app, runId, ffmpegVersion, progress);
                if (decStop != null) {
                    message = decStop;
                    return;
                }
                completedCleanly = true;
            } catch (Exception e) {
                message = "Suite failed: " + e.getClass().getSimpleName();
            } finally {
                if (completedCleanly) DiagnosticHistory.markAutoSuiteCompleted(app);
                currentProgress = "";
                RUNNING.set(false);
                if (listener != null) listener.finished(message);
            }
        });
        return true;
    }
    private static final int DECODE_FPS = 24;
    private static final int DECODE_FRAMES = 48;
    private static final int DECODE_WIDTH = 1280;
    private static final int DECODE_HEIGHT = 720;

    private static void recordCodecInventory(Context app, String runId, String ffmpegVersion) {
        JSONObject inv = DiagnosticHistory.entry("codec_inventory");
        DiagnosticHistory.put(inv, "runId", runId);
        DiagnosticHistory.put(inv, "chipset", DiagnosticHistory.chipsetLabel());
        DiagnosticHistory.put(inv, "ffmpegVersion", ffmpegVersion);
        DiagnosticHistory.put(inv, "androidHardwareCodecs", NativeDecodeProbe.probeCodecInventory(
                new String[]{"video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01"}));
        DiagnosticHistory.put(inv, "status", "completed");
        DiagnosticHistory.benchmark(app, inv);
    }

    static List<String> fixtureArguments(String codec, File file) {
        boolean hevc = "hevc".equals(codec);
        boolean vp9 = "vp9".equals(codec);
        boolean av1 = "av1".equals(codec);
        String encoder = hevc ? "libx265" : vp9 ? "libvpx-vp9" : av1 ? "libsvtav1" : "libx264";
        List<String> args = new ArrayList<>(Arrays.asList("-hide_banner", "-nostdin", "-y", "-xerror",
                "-filter_threads", "1", "-f", "lavfi", "-i",
                "testsrc2=size=" + DECODE_WIDTH + "x" + DECODE_HEIGHT + ":rate=" + DECODE_FPS,
                "-frames:v", Integer.toString(DECODE_FRAMES), "-an", "-c:v", encoder));
        if (vp9) {
            args.addAll(Arrays.asList("-deadline", "realtime", "-cpu-used", "8", "-row-mt", "1", "-threads", "2"));
        } else if (av1) {
            args.addAll(Arrays.asList("-preset", "12", "-threads", "2"));
        } else {
            args.addAll(Arrays.asList("-preset", "ultrafast", "-threads", "2"));
        }
        args.addAll(Arrays.asList("-pix_fmt", hevc ? "yuv420p10le" : "yuv420p"));
        if (hevc) args.addAll(Arrays.asList("-profile:v", "main10", "-x265-params", "pools=2:frame-threads=2"));
        args.addAll(Arrays.asList("-f", vp9 ? "webm" : "mp4", file.getAbsolutePath()));
        return args;
    }

    static String mimeForCodec(String codec) {
        if ("hevc".equals(codec)) return "video/hevc";
        if ("vp9".equals(codec)) return "video/x-vnd.on2.vp9";
        if ("av1".equals(codec)) return "video/av01";
        return "video/avc";
    }

    static String softwareDecoderForCodec(String codec) {
        return "av1".equals(codec) ? "libdav1d" : codec;
    }

    static List<String> decoderArguments(String decoder, File file) {
        // -c:v BEFORE -i selects the input decoder. Null output is not re-encoded to H.264.
        List<String> args = new ArrayList<>(Arrays.asList("-hide_banner", "-nostdin", "-xerror", "-benchmark",
                "-progress", "pipe:1", "-nostats", "-threads", "2", "-c:v", decoder));
        if (decoder != null && decoder.endsWith("_mediacodec")) {
            args.addAll(Arrays.asList("-ndk_codec", "1"));
        }
        args.addAll(Arrays.asList("-i", file.getAbsolutePath(), "-map", "0:v:0", "-an", "-sn", "-f", "null", "-"));
        return args;
    }

    private static JSONObject decodeEntry(String runId, String codec, String type, Context app) {
        JSONObject item = DiagnosticHistory.entry(type);
        DiagnosticHistory.put(item, "runId", runId);
        DiagnosticHistory.put(item, "sourceCodec", codec);
        DiagnosticHistory.put(item, "sourceBitDepth", "hevc".equals(codec) ? 10 : 8);
        DiagnosticHistory.put(item, "input", "testsrc2_mp4");
        DiagnosticHistory.put(item, "width", DECODE_WIDTH);
        DiagnosticHistory.put(item, "height", DECODE_HEIGHT);
        DiagnosticHistory.put(item, "inputFps", DECODE_FPS);
        DiagnosticHistory.put(item, "expectedFrames", DECODE_FRAMES);
        DiagnosticHistory.put(item, "durationSeconds", DECODE_FRAMES / DECODE_FPS);
        DiagnosticHistory.put(item, "deviceBefore", PerformanceSampler.deviceState(app));
        return item;
    }

    private static void recordDecode(Context app, JSONObject item, String status) {
        DiagnosticHistory.put(item, "status", status);
        DiagnosticHistory.put(item, "deviceAfter", PerformanceSampler.deviceState(app));
        DiagnosticHistory.benchmark(app, item);
    }

    private static boolean shouldContinue(String status) {
        return "completed".equals(status) || "failed".equals(status)
                || "incomplete_output".equals(status)
                || "no_compatible_hardware_decoder".equals(status)
                || "hardware_classification_unavailable".equals(status);
    }

    private static String runDecodeSuiteInternal(Context app, String runId, String ffmpegVersion,
                                                 ProgressListener progress) throws Exception {
        // Remove abandoned fixtures from a previous interrupted app process only.
        File[] stale = app.getCacheDir().listFiles((dir, name) ->
                name.startsWith("fishbowl-decode-fixture-") && (name.endsWith(".mp4") || name.endsWith(".webm")));
        if (stale != null) for (File old : stale) old.delete();

        java.util.Set<String> androidHwDecoders = probeAndroidHwCodecs(false);
        for (String codec : new String[]{"h264", "hevc", "vp9", "av1"}) {
            String block = unsafeReason(app);
            if (block != null) return "Decoder tests stopped: " + block.replace('_', ' ');
            emitProgress(progress, "Testing " + codec.toUpperCase(java.util.Locale.US) + " decoders…");
            File fixture = File.createTempFile("fishbowl-decode-fixture-", "vp9".equals(codec) ? ".webm" : ".mp4", app.getCacheDir());
            try {
                JSONObject generated = decodeEntry(runId, codec, "decode_fixture", app);
                DiagnosticHistory.put(generated, "ffmpegVersion", ffmpegVersion);
                Result source = execute(app, fixtureArguments(codec, fixture), 30_000);
                DiagnosticHistory.put(generated, "elapsedMs", source.elapsedMs);
                DiagnosticHistory.put(generated, "exitCode", source.exitCode);
                if ("completed".equals(source.status) && fixture.length() == 0)
                    source.status = "incomplete_output";
                if ("failed".equals(source.status))
                    DiagnosticHistory.put(generated, "failureCategory", failureCategory(source.output));
                recordDecode(app, generated, source.status);
                if (!"completed".equals(source.status)) {
                    if (shouldContinue(source.status)) continue;
                    return "Decoder tests stopped: " + source.status.replace('_', ' ');
                }

                String swDecoder = softwareDecoderForCodec(codec);
                for (String decoder : new String[]{swDecoder, codec + "_mediacodec", codec + "_v4l2m2m"}) {
                    JSONObject item = decodeEntry(runId, codec, "ffmpeg_decode", app);
                    DiagnosticHistory.put(item, "chipset", DiagnosticHistory.chipsetLabel());
                    DiagnosticHistory.put(item, "decoder", decoder);
                    DiagnosticHistory.put(item, "codec", codec);
                    Result decoded = execute(app, decoderArguments(decoder, fixture), 30_000);
                    boolean hasHwDec = androidHwDecoders.contains(codec);
                    String backend = classifyMediaCodecDecodeBackend(decoder, swDecoder, decoded.output, hasHwDec);
                    DiagnosticHistory.put(item, "backend", backend);
                    DiagnosticHistory.put(item, "processingPath",
                            "software".equals(backend) ? "full_sw"
                                    : ("ffmpeg_mediacodec_sw_fallback".equals(backend) ? "sw_codec2_fallback" : "full_hw"));
                    if (decoder.endsWith("_mediacodec")) {
                        String comp = com.fishbowl.app.core.HardwareAccelerationPolicy.extractMediaCodecComponentName(decoded.output);
                        if (!comp.isEmpty()) DiagnosticHistory.put(item, "mediacodecComponent", comp);
                    }
                    Double frames = lastNumber(decoded.output, "frame");
                    if ("completed".equals(decoded.status) && (frames == null || frames != DECODE_FRAMES))
                        decoded.status = "incomplete_output";
                    DiagnosticHistory.put(item, "exitCode", decoded.exitCode);
                    DiagnosticHistory.put(item, "ffmpegVersion", ffmpegVersion);
                    DiagnosticHistory.put(item, "elapsedMs", decoded.elapsedMs);
                    DiagnosticHistory.put(item, "frames", frames);
                    Double wall = lastNumber(decoded.output, "rtime");
                    DiagnosticHistory.put(item, "ffmpegWallSeconds", wall);
                    DiagnosticHistory.put(item, "fps", frames != null && wall != null && wall > 0 ? frames / wall : null);
                    DiagnosticHistory.put(item, "speedX", lastNumber(decoded.output, "speed"));
                    applyPeakRssMetrics(item, decoded);
                    applyBenchCpuMetrics(item, decoded.output);
                    if ("failed".equals(decoded.status) || "launch_failed".equals(decoded.status))
                        DiagnosticHistory.put(item, "failureCategory", failureCategory(decoded.output));
                    recordDecode(app, item, decoded.status);
                    if (!shouldContinue(decoded.status)) {
                        return "Decoder tests stopped: " + decoded.status.replace('_', ' ');
                    }
                }

                JSONObject item = decodeEntry(runId, codec, "android_decode", app);
                DiagnosticHistory.put(item, "backend", "android_mediacodec");
                DiagnosticHistory.put(item, "outputMode", "bytebuffer");
                JSONObject starting = DiagnosticHistory.entry("native_decoder_test_started");
                DiagnosticHistory.put(starting, "runId", runId);
                DiagnosticHistory.put(starting, "sourceCodec", codec);
                DiagnosticHistory.event(app, starting);
                NativeDecodeProbe.Result nativeResult = NativeDecodeProbe.decode(fixture,
                        mimeForCodec(codec),
                        DECODE_FRAMES, 30_000, () -> unsafeReason(app));
                DiagnosticHistory.put(item, "decoder", nativeResult.decoder);
                DiagnosticHistory.put(item, "hardwareClassified", nativeResult.decoder != null);
                DiagnosticHistory.put(item, "frames", nativeResult.frames);
                DiagnosticHistory.put(item, "endOfStream", nativeResult.endOfStream);
                DiagnosticHistory.put(item, "elapsedMs", nativeResult.elapsedMs);
                if (nativeResult.elapsedMs > 0 && nativeResult.frames > 0) {
                    double fps = nativeResult.frames * 1000.0 / nativeResult.elapsedMs;
                    DiagnosticHistory.put(item, "fps", fps);
                    DiagnosticHistory.put(item, "speedX", fps / DECODE_FPS);
                }
                if (nativeResult.failureCategory != null)
                    DiagnosticHistory.put(item, "failureCategory", nativeResult.failureCategory);
                recordDecode(app, item, nativeResult.status);
                JSONObject finished = DiagnosticHistory.entry("native_decoder_test_finished");
                DiagnosticHistory.put(finished, "runId", runId);
                DiagnosticHistory.put(finished, "sourceCodec", codec);
                DiagnosticHistory.put(finished, "status", nativeResult.status);
                DiagnosticHistory.event(app, finished);
                if (!shouldContinue(nativeResult.status)) {
                    return "Decoder tests stopped: " + nativeResult.status.replace('_', ' ');
                }
            } finally {
                fixture.delete();
            }
        }
        return null;
    }

    public static boolean startDecode(Context context, Listener listener) {
        if (!RUNNING.compareAndSet(false, true)) return false;
        CANCELLED.set(false);
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            String message = "Decoder tests finished. View history for results.";
            try {
                String block = unsafeReason(app);
                if (block != null) {
                    message = "Decoder tests not started: " + block.replace('_', ' ');
                    return;
                }
                Result version = execute(app, Arrays.asList("-version"), 5000);
                Matcher matcher = Pattern.compile("(?m)^ffmpeg version ([^\\s]+)").matcher(version.output);
                String ffmpegVersion = matcher.find() ? matcher.group(1) : "unknown";
                String runId = java.util.UUID.randomUUID().toString();
                if (!"completed".equals(version.status)) {
                    JSONObject item = DiagnosticHistory.entry("decoder_ffmpeg_probe");
                    DiagnosticHistory.put(item, "runId", runId);
                    DiagnosticHistory.put(item, "exitCode", version.exitCode);
                    DiagnosticHistory.put(item, "failureCategory", failureCategory(version.output));
                    recordDecode(app, item, version.status);
                    message = "Decoder tests not started: FFmpeg " + version.status;
                    return;
                }
                recordCodecInventory(app, runId, ffmpegVersion);
                String stopped = runDecodeSuiteInternal(app, runId, ffmpegVersion, null);
                if (stopped != null) message = stopped;
            } catch (Exception e) {
                message = "Decoder tests failed: " + e.getClass().getSimpleName();
            } finally {
                currentProgress = "";
                RUNNING.set(false);
                if (listener != null) listener.finished(message);
            }
        });
        return true;
    }

}
