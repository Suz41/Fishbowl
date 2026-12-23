package com.fishbowl.app.diagnostics;

import android.content.Context;
import android.os.SystemClock;
import com.fishbowl.app.JellyfinController;
import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.core.NativeRuntimeEnvironment;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Explicit, bounded synthetic encode benchmarks. No media files are opened or written. */
public final class BenchmarkRunner {
    public interface Listener { void finished(String message); }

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
    public static void cancel() { CANCELLED.set(true); }

    private static boolean serverStopped() {
        JellyfinController c = JellyfinController.getInstance();
        JellyfinController.State state = c.getState();
        return (state == JellyfinController.State.STOPPED || state == JellyfinController.State.UNINITIALIZED
                || state == JellyfinController.State.FAILED || state == JellyfinController.State.CRASHED
                || state == JellyfinController.State.CRASH_LOOP)
                && !c.isProcessActive() && !c.isPortListening(8096, 100);
    }

    private static String unsafeReason(Context context) {
        if (CANCELLED.get()) return "cancelled";
        if (unconfirmedChild != null && unconfirmedChild.isAlive()) return "previous_child_still_running";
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
            command.add(AppPaths.getFfmpegBinary().getAbsolutePath());
            command.addAll(args);
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            NativeRuntimeEnvironment.apply(builder.environment(), AppPaths.getPrefixDir(), true);
            builder.environment().put("HOME", AppPaths.getHomeDir().getAbsolutePath());
            builder.environment().put("TMPDIR", context.getCacheDir().getAbsolutePath());
            proc = builder.start();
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
            while (proc.isAlive()) {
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
            if (!proc.isAlive()) {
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
            if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
                // No subsequent benchmark may begin until this child exits (or cleanup fails).
                try { proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (proc.isAlive()) {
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

    static String failureCategory(String output) {
        String lower = output.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("permission denied")) return "permission_denied";
        if (lower.contains("unknown encoder")) return "encoder_not_built";
        if (lower.contains("cannot link executable") || lower.contains("not found: needed")) return "linker_failure";
        if (lower.contains("can't configure encoder") || lower.contains("could not open encoder")) return "encoder_initialization_failed";
        return "ffmpeg_error";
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
                for (String encoder : new String[]{"libx264", "h264_v4l2m2m", "h264_mediacodec"}) {
                    block = unsafeReason(app);
                    if (block != null) {
                        message = "Benchmark stopped: " + block.replace('_', ' ');
                        break;
                    }
                    JSONObject item = DiagnosticHistory.entry("synthetic_encode");
                    DiagnosticHistory.put(item, "runId", runId);
                    DiagnosticHistory.put(item, "ffmpegVersion", ffmpegVersion);
                    DiagnosticHistory.put(item, "encoder", encoder);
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
                    if ("libx264".equals(encoder)) args.addAll(Arrays.asList("-preset", "veryfast"));
                    args.addAll(Arrays.asList("-b:v", "2M", "-pix_fmt", "yuv420p", "-an", "-f", "null", "-"));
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
                    DiagnosticHistory.put(item, "peakRssKiB", lastNumber(result.output, "maxrss"));
                    DiagnosticHistory.put(item, "deviceAfter", PerformanceSampler.deviceState(app));
                    if ("failed".equals(result.status) || "launch_failed".equals(result.status))
                        DiagnosticHistory.put(item, "failureCategory", failureCategory(result.output));
                    DiagnosticHistory.benchmark(app, item);
                    if (!"completed".equals(result.status) && !"failed".equals(result.status)) {
                        message = "Benchmark stopped: " + result.status.replace('_', ' ');
                        break;
                    }
                }
            } catch (RuntimeException e) {
                message = "Benchmark failed: " + e.getClass().getSimpleName();
            } finally {
                RUNNING.set(false);
                if (listener != null) listener.finished(message);
            }
        });
        return true;
    }
}
