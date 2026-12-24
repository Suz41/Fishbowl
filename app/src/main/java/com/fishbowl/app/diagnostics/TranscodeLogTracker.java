package com.fishbowl.app.diagnostics;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import com.fishbowl.app.core.AppPaths;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bounded, privacy-safe observer for Jellyfin FFmpeg job logs and server log issue counts.
 * Captures short-lived transcoding/remux attempts (such as EAC3 -> AC3 HLS) even when no
 * active /Sessions entry was observed, and surfaces third-party Trakt HTTP 422 and font
 * directory warning counts without modifying logs or suppressing errors.
 *
 * Never stores media paths, filenames, titles, client addresses, or tokens.
 */
public final class TranscodeLogTracker {
    private static final int MAX_FFMPEG_FILES = 12;
    private static final int MAX_HEAD_BYTES = 64 * 1024;
    private static final int MAX_TAIL_BYTES = 4 * 1024;
    private static final int MAX_SERVER_LOG_TAIL_BYTES = 256 * 1024;
    private static final long SCAN_COOLDOWN_MS = 15_000L;
    private static final long IDLE_SCREEN_OFF_COOLDOWN_MS = 60_000L;

    private static final String PREF_NAME = "fishbowl_diagnostics";
    private static final String KEY_LOG_NAME = "log_issue_file";
    private static final String KEY_TRAKT_422 = "log_trakt_422_count";
    private static final String KEY_FONT_WARN = "log_font_warn_count";
    private static final String KEY_LOG_TIME_MS = "log_issue_scan_ms";

    private static final Object SCAN_LOCK = new Object();
    private static final Set<String> SEEN_FILES = new HashSet<>();
    private static long lastScanElapsedMs = 0L;
    private static long lastLogDirModifiedMs = -1L;
    private static String lastServerLogSignature = "";

    private static final Pattern FILENAME_STAMP = Pattern.compile(
            "^FFmpeg\\.([A-Za-z]+)-(\\d{4}-\\d{2}-\\d{2})_(\\d{2}-\\d{2}-\\d{2})_");
    private static final Pattern MAP_AUDIO_INDEX = Pattern.compile("-map\\s+0:(\\d+)");

    private TranscodeLogTracker() {}

    public static final class LogIssueCounts {
        public final String fileName;
        public final int trakt422Count;
        public final int fontDirWarnCount;
        public final long scannedAtMs;

        public LogIssueCounts(String fileName, int trakt422Count, int fontDirWarnCount, long scannedAtMs) {
            this.fileName = fileName;
            this.trakt422Count = trakt422Count;
            this.fontDirWarnCount = fontDirWarnCount;
            this.scannedAtMs = scannedAtMs;
        }
    }

    public static void scanIfDue(Context context) {
        scan(context, false, false);
    }

    public static void scanIfDue(Context context, boolean idleScreenOff) {
        scan(context, false, idleScreenOff);
    }

    public static void scan(Context context, boolean force) {
        scan(context, force, false);
    }

    public static void scan(Context context, boolean force, boolean idleScreenOff) {
        if (context == null) return;
        synchronized (SCAN_LOCK) {
            long now = SystemClock.elapsedRealtime();
            long cooldown = idleScreenOff ? IDLE_SCREEN_OFF_COOLDOWN_MS : SCAN_COOLDOWN_MS;
            if (!force && lastScanElapsedMs > 0L && now - lastScanElapsedMs < cooldown) {
                return;
            }
            lastScanElapsedMs = now;
            File logDir = new File(AppPaths.getJellyfinDataDir(), "log");
            if (!logDir.isDirectory() || !logDir.canRead()) return;

            long dirMod = logDir.lastModified();
            boolean dirChanged = force || lastLogDirModifiedMs != dirMod;
            if (dirChanged) {
                scanFfmpegLogs(context, logDir);
                lastLogDirModifiedMs = dirMod;
            }
            scanLatestServerLog(context, logDir, force);
        }
    }

    static boolean shouldRescanFile(String previousSignature, String fileName, long fileLength, long fileModifiedMs) {
        if (fileName == null || fileName.isEmpty()) return false;
        String current = fileName + ":" + fileLength + ":" + fileModifiedMs;
        return !current.equals(previousSignature);
    }

    public static LogIssueCounts getCachedLogIssueCounts(Context context) {
        if (context == null) return new LogIssueCounts("", 0, 0, 0L);
        SharedPreferences sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        return new LogIssueCounts(
                sp.getString(KEY_LOG_NAME, ""),
                sp.getInt(KEY_TRAKT_422, 0),
                sp.getInt(KEY_FONT_WARN, 0),
                sp.getLong(KEY_LOG_TIME_MS, 0L)
        );
    }

    private static void scanFfmpegLogs(Context context, File logDir) {
        File[] raw = logDir.listFiles((dir, name) ->
                name.startsWith("FFmpeg.") && name.endsWith(".log"));
        if (raw == null || raw.length == 0) return;

        List<File> nonEmpty = new ArrayList<>();
        for (File f : raw) {
            if (f != null && f.isFile() && f.length() > 0L) {
                nonEmpty.add(f);
            }
        }
        if (nonEmpty.isEmpty()) return;

        Collections.sort(nonEmpty, Comparator.comparingLong(File::lastModified).reversed());
        int count = Math.min(MAX_FFMPEG_FILES, nonEmpty.size());
        // Persist oldest-to-newest among the bounded slice so newest appears last in the ring.
        for (int i = count - 1; i >= 0; i--) {
            File f = nonEmpty.get(i);
            String dedupKey = "ffmpeg:" + f.getName() + ":" + f.length() + ":" + f.lastModified();
            if (SEEN_FILES.contains(dedupKey)) continue;
            String head = readSlice(f, 0L, MAX_HEAD_BYTES);
            long tailOffset = Math.max(0L, f.length() - MAX_TAIL_BYTES);
            String tail = readSlice(f, tailOffset, MAX_TAIL_BYTES);
            JSONObject parsed = parseFfmpegLog(f.getName(), f.lastModified(), f.length(), head, tail);
            if (parsed != null) {
                DiagnosticHistory.put(parsed, "dedupKey", dedupKey);
                DiagnosticHistory.event(context, parsed);
                String failedHwCodec = detectFailedMediaCodec(parsed);
                long verifiedAtMs = com.fishbowl.app.JellyfinEncodingConfig.getVerifiedAtMs(context);
                if (!failedHwCodec.isEmpty() && shouldTriggerFallbackForLog(f.lastModified(), verifiedAtMs)) {
                    com.fishbowl.app.JellyfinEncodingConfig.fallbackToSoftware(
                            context, failedHwCodec, parsed.optString("failureCategory", "mediacodec_error"));
                }
            }
            if (SEEN_FILES.size() > 256) SEEN_FILES.clear();
            SEEN_FILES.add(dedupKey);
        }
    }

    private static void scanLatestServerLog(Context context, File logDir, boolean force) {
        File[] raw = logDir.listFiles((dir, name) ->
                name.startsWith("log_") && name.endsWith(".log"));
        if (raw == null || raw.length == 0) return;

        Arrays.sort(raw, Comparator.comparingLong(File::lastModified).reversed());
        File latest = raw[0];
        if (latest == null || !latest.isFile() || latest.length() == 0L) return;

        String sig = latest.getName() + ":" + latest.length() + ":" + latest.lastModified();
        if (!force && !shouldRescanFile(lastServerLogSignature, latest.getName(), latest.length(), latest.lastModified())) {
            return;
        }
        lastServerLogSignature = sig;

        long offset = Math.max(0L, latest.length() - MAX_SERVER_LOG_TAIL_BYTES);
        String tail = readSlice(latest, offset, MAX_SERVER_LOG_TAIL_BYTES);
        int trakt422 = countTrakt422Errors(tail);
        int fontWarn = countFontDirWarnings(tail);

        SharedPreferences sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        int prevTrakt = sp.getInt(KEY_TRAKT_422, -1);
        int prevFont = sp.getInt(KEY_FONT_WARN, -1);
        String prevName = sp.getString(KEY_LOG_NAME, "");
        long nowMs = System.currentTimeMillis();

        sp.edit()
                .putString(KEY_LOG_NAME, latest.getName())
                .putInt(KEY_TRAKT_422, trakt422)
                .putInt(KEY_FONT_WARN, fontWarn)
                .putLong(KEY_LOG_TIME_MS, nowMs)
                .apply();

        if ((!latest.getName().equals(prevName) || trakt422 != prevTrakt || fontWarn != prevFont)
                && (trakt422 > 0 || fontWarn > 0)) {
            JSONObject evt = DiagnosticHistory.entry("server_log_issues");
            DiagnosticHistory.put(evt, "dedupKey",
                    "logissues:" + latest.getName() + ":" + trakt422 + ":" + fontWarn);
            DiagnosticHistory.put(evt, "trakt422Count", trakt422);
            DiagnosticHistory.put(evt, "fontDirWarnCount", fontWarn);
            DiagnosticHistory.put(evt, "tailBytesScanned", Math.min(latest.length(), MAX_SERVER_LOG_TAIL_BYTES));
            DiagnosticHistory.event(context, evt);
        }
    }

    static JSONObject parseFfmpegLog(String fileName, long lastModifiedMs, long fileBytes,
                                     String head, String tail) {
        if (fileName == null || head == null || head.isEmpty()) return null;

        String category = "Unknown";
        String stamp = "";
        Matcher fn = FILENAME_STAMP.matcher(fileName);
        if (fn.find()) {
            category = fn.group(1);
            stamp = fn.group(2) + " " + fn.group(3).replace('-', ':');
        }

        String mediaJsonLine = null;
        String cmdLine = null;
        String[] lines = head.split("\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            if (mediaJsonLine == null && line.startsWith("{") && line.contains("\"MediaStreams\"")) {
                mediaJsonLine = line;
            } else if (cmdLine == null && line.contains("ffmpeg") && line.contains(" -i ")) {
                cmdLine = line;
                break;
            }
        }
        if (cmdLine == null) return null;

        int inputSplit = cmdLine.indexOf(" -i ");
        String beforeInput = inputSplit > 0 ? cmdLine.substring(0, inputSplit) : "";
        String afterInput = inputSplit > 0 ? cmdLine.substring(inputSplit) : cmdLine;
        String inputVcodec = extractFlag(beforeInput, "-codec:v:0", "-codec:v", "-c:v:0", "-c:v", "-vcodec");
        String vcodec = extractFlag(afterInput, "-codec:v:0", "-codec:v", "-c:v:0", "-c:v", "-vcodec");
        String acodec = extractFlag(afterInput, "-codec:a:0", "-codec:a", "-c:a:0", "-c:a", "-acodec");
        String hwaccel = extractFlag(beforeInput, "-hwaccel");
        String outputFormat = extractFlag(afterInput, "-f");
        String audioChannels = extractFlag(afterInput, "-ac");
        String audioBitrate = formatBitrate(extractFlag(afterInput, "-ab", "-b:a"));
        String hlsTime = extractFlag(afterInput, "-hls_time");
        List<Integer> mappedIndices = extractMappedIndices(afterInput);

        String sourceVideoCodec = "";
        String sourceAudioCodec = "";
        if (mediaJsonLine != null) {
            try {
                JSONObject media = new JSONObject(mediaJsonLine);
                JSONArray streams = media.optJSONArray("MediaStreams");
                if (streams != null) {
                    for (int i = 0; i < streams.length(); i++) {
                        JSONObject s = streams.optJSONObject(i);
                        if (s == null) continue;
                        int type = s.optInt("Type", -1);
                        int idx = s.optInt("Index", -1);
                        String codec = s.optString("Codec", "").trim().toLowerCase(Locale.US);
                        if (type == 1 && sourceVideoCodec.isEmpty() && !codec.isEmpty()) {
                            sourceVideoCodec = codec;
                        } else if (type == 0 && !codec.isEmpty()) {
                            if (mappedIndices.contains(idx) || sourceAudioCodec.isEmpty()) {
                                sourceAudioCodec = codec;
                                if (mappedIndices.contains(idx)) break;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // Header JSON can exceed 64 KiB for very large MKVs; command line still parses safely.
            }
        }

        String safeTail = tail == null ? "" : tail;
        boolean gracefulQuit = safeTail.contains("[q] command received");
        boolean hasError = containsFatalFfmpegError(safeTail);
        Double speedX = BenchmarkRunner.lastNumber(safeTail, "speed");
        Double fps = BenchmarkRunner.lastNumber(safeTail, "fps");
        Double frames = BenchmarkRunner.lastNumber(safeTail, "frame");
        int openedSegments = countOpenedSegments(safeTail);
        int openedBeforeQuit = countOpenedSegmentsBeforeQuit(safeTail);
        boolean hlsNoSegments = isMediaCodecHlsStall(vcodec, hlsTime, frames, openedSegments, openedBeforeQuit, gracefulQuit, hasError);

        String jobClass = classifyJob(vcodec, acodec, hasError);
        String exitStatus;
        if (hasError || hlsNoSegments) exitStatus = "error";
        else if (gracefulQuit) exitStatus = "graceful_stop_unconfirmed";
        else if (speedX != null) exitStatus = "completed_unconfirmed";
        else exitStatus = "incomplete_or_abandoned";

        JSONObject obj = DiagnosticHistory.entry("ffmpeg_job_observed");
        DiagnosticHistory.put(obj, "timeMs", lastModifiedMs > 0L ? lastModifiedMs : System.currentTimeMillis());
        DiagnosticHistory.put(obj, "logStamp", stamp);
        DiagnosticHistory.put(obj, "category", category);
        DiagnosticHistory.put(obj, "jobClass", jobClass);
        DiagnosticHistory.put(obj, "exitStatus", exitStatus);
        DiagnosticHistory.put(obj, "playbackConfirmed", false);
        DiagnosticHistory.put(obj, "logBytes", fileBytes);
        DiagnosticHistory.put(obj, "sourceVideoCodec", emptyToNull(sourceVideoCodec));
        DiagnosticHistory.put(obj, "sourceAudioCodec", emptyToNull(sourceAudioCodec));
        DiagnosticHistory.put(obj, "inputVcodec", emptyToNull(inputVcodec));
        DiagnosticHistory.put(obj, "vcodec", emptyToNull(vcodec));
        DiagnosticHistory.put(obj, "acodec", emptyToNull(acodec));
        DiagnosticHistory.put(obj, "hwaccel", hwaccel.isEmpty() ? "none" : hwaccel);
        DiagnosticHistory.put(obj, "audioChannels", emptyToNull(audioChannels));
        DiagnosticHistory.put(obj, "audioBitrate", emptyToNull(audioBitrate));
        DiagnosticHistory.put(obj, "outputFormat", emptyToNull(outputFormat));
        DiagnosticHistory.put(obj, "hlsTimeSec", emptyToNull(hlsTime));
        DiagnosticHistory.put(obj, "speedX", speedX);
        DiagnosticHistory.put(obj, "fps", fps);
        DiagnosticHistory.put(obj, "frames", frames);
        DiagnosticHistory.put(obj, "gracefulQuit", gracefulQuit);
        if (hlsNoSegments) {
            DiagnosticHistory.put(obj, "failureCategory", "mediacodec_hls_no_segments");
        } else if (hasError) {
            DiagnosticHistory.put(obj, "failureCategory", BenchmarkRunner.failureCategory(safeTail));
        }
        DiagnosticHistory.put(obj, "openedSegmentsTail", openedSegments);
        return obj;
    }

    static String classifyJob(String vcodec, String acodec, boolean hasError) {
        if (hasError) return "failed_or_abandoned";
        String vc = vcodec == null ? "" : vcodec.trim().toLowerCase(Locale.US);
        String ac = acodec == null ? "" : acodec.trim().toLowerCase(Locale.US);
        if (!vc.isEmpty() && !"copy".equals(vc)) return "video_transcode";
        if ("copy".equals(vc) && !ac.isEmpty() && !"copy".equals(ac)) return "audio_only_transcode";
        if ("copy".equals(vc)) return "container_remux";
        return "failed_or_abandoned";
    }

    static int countTrakt422Errors(String logText) {
        if (logText == null || logText.isEmpty()) return 0;
        String[] lines = logText.split("\n");
        int count = 0;
        int traktWindow = 0;
        for (String line : lines) {
            if (line.contains("Trakt.Api.TraktApi") || line.contains("Trakt.ServerMediator")) {
                traktWindow = 3;
            }
            if (traktWindow > 0 && line.contains("422 (Unprocessable Entity)")) {
                count++;
                traktWindow = 0;
            } else if (traktWindow > 0) {
                traktWindow--;
            }
        }
        return count;
    }

    static int countFontDirWarnings(String logText) {
        if (logText == null || logText.isEmpty()) return 0;
        int count = 0;
        int idx = 0;
        String needle = "Directory does not exist: \"/system/fonts/";
        while ((idx = logText.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    static int countOpenedSegments(String tailText) {
        if (tailText == null || tailText.isEmpty()) return 0;
        int count = 0;
        int idx = 0;
        while ((idx = tailText.indexOf("Opening '", idx)) != -1) {
            int end = tailText.indexOf("' for writing", idx);
            if (end != -1) {
                String path = tailText.substring(idx + 9, end).toLowerCase(Locale.US);
                if (path.endsWith(".ts") || path.endsWith(".m4s")) {
                    count++;
                }
            }
            idx += 9;
        }
        return count;
    }

    static int countOpenedSegmentsBeforeQuit(String tailText) {
        if (tailText == null || tailText.isEmpty()) return 0;
        int quitIdx = tailText.indexOf("[q] command received");
        String beforeQuit = quitIdx >= 0 ? tailText.substring(0, quitIdx) : tailText;
        return countOpenedSegments(beforeQuit);
    }

    static boolean isMediaCodecHlsStall(String vcodec, String hlsTimeSec, Double frames,
                                        int openedSegments, int openedBeforeQuit,
                                        boolean gracefulQuit, boolean hasError) {
        if (hasError || !gracefulQuit) return false;
        String vc = vcodec == null ? "" : vcodec.trim().toLowerCase(Locale.US);
        if (!vc.endsWith("_mediacodec")) return false;
        if (hlsTimeSec == null || hlsTimeSec.trim().isEmpty()) return false;
        return frames != null && frames >= 240.0 && openedBeforeQuit == 0 && openedSegments <= 1;
    }

    static boolean shouldTriggerFallbackForLog(long logModifiedMs, long verifiedAtMs) {
        if (verifiedAtMs <= 0L) return true;
        return logModifiedMs >= verifiedAtMs;
    }

    static String detectFailedMediaCodec(JSONObject parsedJob) {
        if (parsedJob == null || !"error".equals(parsedJob.optString("exitStatus"))) return "";
        String inVc = parsedJob.optString("inputVcodec", "").toLowerCase(Locale.US);
        String outVc = parsedJob.optString("vcodec", "").toLowerCase(Locale.US);
        if (outVc.endsWith("_mediacodec")) return outVc;
        if (inVc.endsWith("_mediacodec")) return inVc;
        return "";
    }

    private static boolean containsFatalFfmpegError(String tail) {
        String lower = tail.toLowerCase(Locale.ROOT);
        return lower.contains("conversion failed")
                || lower.contains("error opening input")
                || lower.contains("error opening output")
                || lower.contains("permission denied")
                || lower.contains("unknown decoder")
                || lower.contains("unknown encoder")
                || lower.contains("invalid data found")
                || lower.contains("no output frames")
                || lower.contains("configure failed")
                || lower.contains("error while opening")
                || lower.contains("-542398533")
                || (lower.contains("mediacodec") && lower.contains("invalid argument"));
    }

    private static String extractFlag(String cmdLine, String... flags) {
        String[] tokens = cmdLine.split("\\s+");
        for (String flag : flags) {
            for (int i = 0; i < tokens.length - 1; i++) {
                if (flag.equals(tokens[i])) {
                    String val = tokens[i + 1].trim();
                    if (!val.startsWith("-")) return val;
                }
            }
        }
        return "";
    }

    private static List<Integer> extractMappedIndices(String cmdLine) {
        List<Integer> out = new ArrayList<>();
        Matcher m = MAP_AUDIO_INDEX.matcher(cmdLine);
        while (m.find()) {
            try {
                out.add(Integer.parseInt(m.group(1)));
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    private static String formatBitrate(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            long bps = Long.parseLong(raw);
            if (bps >= 1000L && bps % 1000L == 0L) return (bps / 1000L) + "k";
            return raw;
        } catch (NumberFormatException e) {
            return raw;
        }
    }

    private static Object emptyToNull(String value) {
        return (value == null || value.isEmpty()) ? null : value;
    }

    private static String readSlice(File file, long offset, int maxBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            if (offset > 0L) raf.seek(offset);
            byte[] buf = new byte[4096];
            int remaining = maxBytes;
            while (remaining > 0) {
                int read = raf.read(buf, 0, Math.min(buf.length, remaining));
                if (read <= 0) break;
                out.write(buf, 0, read);
                remaining -= read;
            }
        } catch (Exception ignored) {
            return "";
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
