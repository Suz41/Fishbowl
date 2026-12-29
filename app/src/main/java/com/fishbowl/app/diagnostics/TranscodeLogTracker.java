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
    private static final int MAX_TAIL_BYTES = 16 * 1024;
    private static final int MAX_STALL_VERIFY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_SERVER_LOG_TAIL_BYTES = 256 * 1024;
    private static final long SCAN_COOLDOWN_MS = 15_000L;
    private static final long ACTIVE_HW_SCAN_COOLDOWN_MS = 3_000L;
    private static final long IDLE_SCREEN_OFF_COOLDOWN_MS = 60_000L;
    private static final long IN_PROGRESS_WINDOW_MS = 15_000L;
    private static final long PREF_HEARTBEAT_MS = 5L * 60_000L;
    private static final int MAX_CORRELATED_STOPS = 32;
    private static final int MAX_STOPS_PER_PLAYLIST = 4;

    private static final String PREF_NAME = "fishbowl_diagnostics";
    private static final String KEY_LOG_NAME = "log_issue_file";
    private static final String KEY_TRAKT_422 = "log_trakt_422_count";
    private static final String KEY_FONT_WARN = "log_font_warn_count";
    private static final String KEY_LOG_TIME_MS = "log_issue_scan_ms";

    private static final Object SCAN_LOCK = new Object();
    private static final Set<String> SEEN_FILES = new HashSet<>();
    private static final java.util.LinkedHashMap<String, List<CorrelatedStop>> CORRELATED_STOPS =
            new java.util.LinkedHashMap<String, List<CorrelatedStop>>(MAX_CORRELATED_STOPS + 4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, List<CorrelatedStop>> eldest) {
                    return size() > MAX_CORRELATED_STOPS;
                }
            };
    private static long lastScanElapsedMs = 0L;
    private static long lastFfmpegScanElapsedMs = 0L;
    private static long lastLogDirModifiedMs = -1L;
    private static boolean hasInProgressFfmpegJobs = false;
    private static String lastServerLogSignature = "";
    private static long lastPrefWriteWallMs = 0L;

    private static final Pattern FILENAME_STAMP = Pattern.compile(
            "^FFmpeg\\.([A-Za-z]+)-(\\d{4}-\\d{2}-\\d{2})_(\\d{2}-\\d{2}-\\d{2})_");
    private static final Pattern MAP_AUDIO_INDEX = Pattern.compile("-map\\s+0:(\\d+)");
    private static final Pattern LOG_TIMESTAMP = Pattern.compile(
            "\\[(\\d{4}-\\d{2}-\\d{2}) (\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{1,3}))?");
    private static final Pattern LOG_THREAD_ID = Pattern.compile(
            "\\[(?:INF|WRN|ERR|DBG|FTL|VRB)\\]\\s*\\[(\\d+)\\]");
    private static final Pattern STOP_Q_PATTERN = Pattern.compile(
            "Stopping ffmpeg process with q command for \".*?([A-Za-z0-9]{12,48})\\.m3u8\"");
    private static final Pattern EXIT_CODE_PATTERN = Pattern.compile(
            "FFmpeg exited with code (\\d+)");
    private static final Pattern PLAYLIST_ID_PATTERN = Pattern.compile(
            "([A-Za-z0-9]{12,48})\\.m3u8", Pattern.CASE_INSENSITIVE);

    static final class CorrelatedStop {
        final boolean gracefulQuitRequested;
        final Integer exitCode;
        final long stopAtMs;

        CorrelatedStop(boolean gracefulQuitRequested, Integer exitCode, long stopAtMs) {
            this.gracefulQuitRequested = gracefulQuitRequested;
            this.exitCode = exitCode;
            this.stopAtMs = stopAtMs;
        }
    }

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

    /**
     * Fast event-driven scan invoked when a new/updated FFmpeg.*.log appears during active HW
     * mode. Skips the 256 KiB server log tail read and uses a 3s cooldown so real codec failures
     * trigger live software fallback in seconds rather than waiting for the 60s idle timer.
     */
    private static final class PendingFallback {
        final String codec;
        final String stage;
        final String category;
        final String phase;
        PendingFallback(String codec, String stage, String category, String phase) {
            this.codec = codec;
            this.stage = stage;
            this.category = category;
            this.phase = phase;
        }
    }

    public static void scanFfmpegLogsIfDue(Context context) {
        if (context == null) return;
        List<PendingFallback> fallbacks = null;
        synchronized (SCAN_LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (lastFfmpegScanElapsedMs > 0L && now - lastFfmpegScanElapsedMs < ACTIVE_HW_SCAN_COOLDOWN_MS) {
                return;
            }
            lastFfmpegScanElapsedMs = now;
            File logDir = new File(AppPaths.getJellyfinDataDir(), "log");
            if (!logDir.isDirectory() || !logDir.canRead()) return;
            long dirMod = logDir.lastModified();
            fallbacks = scanFfmpegLogs(context, logDir);
            lastLogDirModifiedMs = dirMod;
        }
        dispatchPendingFallbacks(context, fallbacks);
    }

    public static void scan(Context context, boolean force) {
        scan(context, force, false);
    }

    public static void scan(Context context, boolean force, boolean idleScreenOff) {
        if (context == null) return;
        List<PendingFallback> fallbacks = null;
        synchronized (SCAN_LOCK) {
            long now = SystemClock.elapsedRealtime();
            long cooldown = idleScreenOff ? IDLE_SCREEN_OFF_COOLDOWN_MS : SCAN_COOLDOWN_MS;
            if (!force && lastScanElapsedMs > 0L && now - lastScanElapsedMs < cooldown) {
                return;
            }
            lastScanElapsedMs = now;
            File logDir = new File(AppPaths.getJellyfinDataDir(), "log");
            if (!logDir.isDirectory() || !logDir.canRead()) return;

            // Scan server log first so correlated graceful [q] / exit codes are ready for FFmpeg jobs.
            scanLatestServerLog(context, logDir, force);
            long dirMod = logDir.lastModified();
            boolean dirChanged = force || hasInProgressFfmpegJobs || lastLogDirModifiedMs != dirMod;
            if (dirChanged) {
                fallbacks = scanFfmpegLogs(context, logDir);
                lastLogDirModifiedMs = dirMod;
            }
        }
        dispatchPendingFallbacks(context, fallbacks);
    }

    private static void dispatchPendingFallbacks(Context context, List<PendingFallback> fallbacks) {
        if (fallbacks == null || fallbacks.isEmpty()) return;
        for (PendingFallback fb : fallbacks) {
            com.fishbowl.app.JellyfinEncodingConfig.fallbackFromMediaCodecFailure(
                    context, fb.codec, fb.stage, fb.category, fb.phase);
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

    private static List<PendingFallback> scanFfmpegLogs(Context context, File logDir) {
        List<PendingFallback> fallbacks = new ArrayList<>();
        File[] raw = logDir.listFiles((dir, name) ->
                name.startsWith("FFmpeg.") && name.endsWith(".log"));
        if (raw == null || raw.length == 0) return fallbacks;

        List<File> nonEmpty = new ArrayList<>();
        for (File f : raw) {
            if (f != null && f.isFile() && f.length() > 0L) {
                nonEmpty.add(f);
            }
        }
        if (nonEmpty.isEmpty()) return fallbacks;

        Collections.sort(nonEmpty, Comparator.comparingLong(File::lastModified).reversed());
        int count = Math.min(MAX_FFMPEG_FILES, nonEmpty.size());
        long nowMs = System.currentTimeMillis();
        boolean sawInProgress = false;
        // Persist oldest-to-newest among the bounded slice so newest appears last in the ring.
        for (int i = count - 1; i >= 0; i--) {
            File f = nonEmpty.get(i);
            String sigKey = f.getName() + ":" + f.length() + ":" + f.lastModified();
            String jobKey = "ffmpeg:" + f.getName();
            if (SEEN_FILES.contains(sigKey)) continue;
            String head = readSlice(f, 0L, MAX_HEAD_BYTES);
            long tailOffset = Math.max(0L, f.length() - MAX_TAIL_BYTES);
            String tail = readSlice(f, tailOffset, MAX_TAIL_BYTES);
            JSONObject parsed = parseFfmpegLog(f.getName(), f.lastModified(), f.length(), head, tail, nowMs);
            if (parsed != null) {
                if ("mediacodec_hls_no_segments".equals(parsed.optString("failureCategory"))) {
                    HlsJobScope scope = extractHlsJobScope(extractCommandLine(head));
                    if (hasJobMediaSegmentBeforeQuitInFile(f, scope.segmentPrefix, scope.initFilename)) {
                        DiagnosticHistory.put(parsed, "exitStatus", "graceful_stop_unconfirmed");
                        parsed.remove("failureCategory");
                        DiagnosticHistory.put(parsed, "openedSegmentsTail",
                                Math.max(1, parsed.optInt("openedSegmentsTail", 0)));
                    }
                }
                String playlistId = parsed.optString("hlsPlaylistId", "");
                if (!playlistId.isEmpty()) {
                    CorrelatedStop stop = findClosestStop(CORRELATED_STOPS.get(playlistId), f.lastModified());
                    if (stop != null) {
                        if (stop.exitCode != null) {
                            DiagnosticHistory.put(parsed, "exitCode", stop.exitCode);
                        }
                        if (stop.gracefulQuitRequested && stop.exitCode != null && stop.exitCode == 0) {
                            DiagnosticHistory.put(parsed, "stopCorrelation", "graceful_quit_exit_0");
                            if ("graceful_stop_unconfirmed".equals(parsed.optString("exitStatus"))) {
                                DiagnosticHistory.put(parsed, "exitStatus", "completed_exit_0");
                            }
                        } else if (stop.exitCode != null && stop.exitCode != 0) {
                            DiagnosticHistory.put(parsed, "stopCorrelation", "exit_nonzero");
                        } else if (stop.gracefulQuitRequested) {
                            DiagnosticHistory.put(parsed, "stopCorrelation", "graceful_quit_requested");
                        }
                    }
                }
                DiagnosticHistory.put(parsed, "jobKey", jobKey);
                DiagnosticHistory.eventUpsert(context, "jobKey", parsed);
                String failedHwCodec = detectFailedMediaCodec(parsed);
                String failedPhase = parsed.optString("failurePhase", "unknown");
                long verifiedAtMs = com.fishbowl.app.JellyfinEncodingConfig.getVerifiedAtMs(context);
                if (!failedHwCodec.isEmpty()
                        && !"corrupt_media".equals(failedPhase)
                        && shouldTriggerFallbackForLog(f.lastModified(), verifiedAtMs)) {
                    fallbacks.add(new PendingFallback(
                            failedHwCodec,
                            parsed.optString("failedStage", "unknown"),
                            parsed.optString("failureCategory", "mediacodec_error"),
                            parsed.optString("failurePhase", "unknown")));
                } else if (!"error".equals(parsed.optString("exitStatus"))
                        && !"in_progress".equals(parsed.optString("exitStatus"))
                        && parsed.optInt("openedSegmentsTail", 0) > 0) {
                    com.fishbowl.app.JellyfinEncodingConfig.recordMediaCodecSuccess(
                            parsed.optString("inputVcodec", ""),
                            parsed.optString("vcodec", ""));
                }
            }
            if ("in_progress".equals(parsed != null ? parsed.optString("exitStatus") : "")) {
                sawInProgress = true;
            } else {
                if (SEEN_FILES.size() > 256) SEEN_FILES.clear();
                SEEN_FILES.add(sigKey);
            }
        }
        hasInProgressFfmpegJobs = sawInProgress;
        return fallbacks;
    }

    private static void mergeCorrelatedStops(java.util.Map<String, List<CorrelatedStop>> incoming) {
        mergeStopHistoryInto(CORRELATED_STOPS, incoming);
    }

    static void mergeStopHistoryInto(java.util.Map<String, List<CorrelatedStop>> target,
                                     java.util.Map<String, List<CorrelatedStop>> incoming) {
        if (target == null || incoming == null || incoming.isEmpty()) return;
        for (java.util.Map.Entry<String, List<CorrelatedStop>> e : incoming.entrySet()) {
            List<CorrelatedStop> merged = target.get(e.getKey());
            if (merged == null) {
                merged = new ArrayList<>();
                target.put(e.getKey(), merged);
            }
            for (CorrelatedStop stop : e.getValue()) {
                boolean replaced = false;
                for (int i = 0; i < merged.size(); i++) {
                    if (merged.get(i).stopAtMs == stop.stopAtMs) {
                        if (stop.exitCode != null || merged.get(i).exitCode == null) {
                            merged.set(i, stop);
                        }
                        replaced = true;
                        break;
                    }
                }
                if (!replaced) merged.add(stop);
            }
            Collections.sort(merged, Comparator.comparingLong(s -> s.stopAtMs));
            while (merged.size() > MAX_STOPS_PER_PLAYLIST) merged.remove(0);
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

        // Also include previous day's log when modified within 24h so 23:58 jobs correlate across midnight.
        if (raw.length > 1 && raw[1] != null && raw[1].isFile() && raw[1].length() > 0L
                && Math.abs(latest.lastModified() - raw[1].lastModified()) <= 86_400_000L) {
            long prevOff = Math.max(0L, raw[1].length() - MAX_SERVER_LOG_TAIL_BYTES);
            String prevTail = readSlice(raw[1], prevOff, MAX_SERVER_LOG_TAIL_BYTES);
            mergeCorrelatedStops(parseCorrelatedFfmpegStopHistory(prevTail));
        }

        long offset = Math.max(0L, latest.length() - MAX_SERVER_LOG_TAIL_BYTES);
        String tail = readSlice(latest, offset, MAX_SERVER_LOG_TAIL_BYTES);
        int trakt422 = countTrakt422Errors(tail);
        int fontWarn = countFontDirWarnings(tail);
        mergeCorrelatedStops(parseCorrelatedFfmpegStopHistory(tail));

        SharedPreferences sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        int prevTrakt = sp.getInt(KEY_TRAKT_422, -1);
        int prevFont = sp.getInt(KEY_FONT_WARN, -1);
        String prevName = sp.getString(KEY_LOG_NAME, "");
        long nowMs = System.currentTimeMillis();
        boolean changed = !latest.getName().equals(prevName) || trakt422 != prevTrakt || fontWarn != prevFont;

        if (changed || lastPrefWriteWallMs == 0L || nowMs - lastPrefWriteWallMs >= PREF_HEARTBEAT_MS) {
            lastPrefWriteWallMs = nowMs;
            sp.edit()
                    .putString(KEY_LOG_NAME, latest.getName())
                    .putInt(KEY_TRAKT_422, trakt422)
                    .putInt(KEY_FONT_WARN, fontWarn)
                    .putLong(KEY_LOG_TIME_MS, nowMs)
                    .apply();
        }

        if (changed && (trakt422 > 0 || fontWarn > 0)) {
            JSONObject evt = DiagnosticHistory.entry("server_log_issues");
            DiagnosticHistory.put(evt, "dedupKey",
                    "logissues:" + latest.getName() + ":" + trakt422 + ":" + fontWarn);
            DiagnosticHistory.put(evt, "trakt422Count", trakt422);
            DiagnosticHistory.put(evt, "traktSource", "third_party_plugin_trakt_dll");
            DiagnosticHistory.put(evt, "fontDirWarnCount", fontWarn);
            DiagnosticHistory.put(evt, "tailBytesScanned", Math.min(latest.length(), MAX_SERVER_LOG_TAIL_BYTES));
            DiagnosticHistory.event(context, evt);
        }
    }

    static JSONObject parseFfmpegLog(String fileName, long lastModifiedMs, long fileBytes,
                                     String head, String tail) {
        return parseFfmpegLog(fileName, lastModifiedMs, fileBytes, head, tail, 0L);
    }

    static JSONObject parseFfmpegLog(String fileName, long lastModifiedMs, long fileBytes,
                                     String head, String tail, long nowMs) {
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
        String videoBitrate = formatBitrate(extractFlag(afterInput, "-b:v", "-b:v:0"));
        String hlsTime = extractFlag(afterInput, "-hls_time");
        String segmentType = extractFlag(afterInput, "-hls_segment_type");
        String startNumber = extractFlag(afterInput, "-start_number");
        String inputSeek = extractFlag(beforeInput, "-ss");
        boolean ndkCodec = beforeInput.contains("-ndk_codec") || afterInput.contains("-ndk_codec");
        boolean ndkAsync = afterInput.contains("-ndk_async");
        String playlistId = extractPlaylistId(afterInput);
        HlsJobScope hlsScope = extractHlsJobScope(cmdLine);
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
        int openedSegments = countOpenedSegments(safeTail, hlsScope.segmentPrefix, hlsScope.initFilename);
        int openedBeforeQuit = countOpenedSegmentsBeforeQuit(safeTail, hlsScope.segmentPrefix, hlsScope.initFilename);
        boolean hlsNoSegments = isMediaCodecHlsStall(vcodec, hlsTime, frames, openedSegments, openedBeforeQuit, gracefulQuit, hasError);

        String jobClass = classifyJob(vcodec, acodec, hasError);
        boolean likelyActive = nowMs > 0L && lastModifiedMs > 0L
                && nowMs >= lastModifiedMs && (nowMs - lastModifiedMs) <= IN_PROGRESS_WINDOW_MS;
        String exitStatus;
        if (hasError || hlsNoSegments) exitStatus = "error";
        else if (gracefulQuit) exitStatus = "graceful_stop_unconfirmed";
        else if (speedX != null) exitStatus = "completed_unconfirmed";
        else if (likelyActive) exitStatus = "in_progress";
        else exitStatus = "incomplete_or_abandoned";

        JSONObject obj = DiagnosticHistory.entry("ffmpeg_job_observed");
        DiagnosticHistory.put(obj, "timeMs", lastModifiedMs > 0L ? lastModifiedMs : System.currentTimeMillis());
        DiagnosticHistory.put(obj, "jobKey", "ffmpeg:" + fileName);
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
        String audioWarn = detectLowMultichannelAudioBitrateWarning(acodec, audioChannels, audioBitrate);
        if (!audioWarn.isEmpty()) {
            DiagnosticHistory.put(obj, "audioQualityWarning", audioWarn);
        }
        DiagnosticHistory.put(obj, "videoBitrate", emptyToNull(videoBitrate));
        DiagnosticHistory.put(obj, "outputFormat", emptyToNull(outputFormat));
        DiagnosticHistory.put(obj, "segmentType", emptyToNull(segmentType));
        DiagnosticHistory.put(obj, "hlsTimeSec", emptyToNull(hlsTime));
        DiagnosticHistory.put(obj, "hlsPlaylistId", emptyToNull(playlistId));
        DiagnosticHistory.put(obj, "isSeekOrResume", !inputSeek.isEmpty());
        String tonemapFilter = detectTonemapFilter(afterInput);
        if (!tonemapFilter.isEmpty()) {
            DiagnosticHistory.put(obj, "usesTonemap", true);
            DiagnosticHistory.put(obj, "tonemapFilter", tonemapFilter);
        }
        if (detectSubtitleBurnIn(afterInput)) {
            DiagnosticHistory.put(obj, "usesSubtitleBurnIn", true);
        }
        if (!startNumber.isEmpty()) {
            try { DiagnosticHistory.put(obj, "startNumber", Integer.parseInt(startNumber)); }
            catch (NumberFormatException ignored) {}
        }
        if (ndkCodec) DiagnosticHistory.put(obj, "ndkCodec", true);
        if (ndkAsync) DiagnosticHistory.put(obj, "ndkAsync", true);
        DiagnosticHistory.put(obj, "speedX", speedX);
        DiagnosticHistory.put(obj, "fps", fps);
        DiagnosticHistory.put(obj, "frames", frames);
        DiagnosticHistory.put(obj, "gracefulQuit", gracefulQuit);
        if (hlsNoSegments) {
            DiagnosticHistory.put(obj, "failureCategory", "mediacodec_hls_no_segments");
            DiagnosticHistory.put(obj, "failurePhase",
                    com.fishbowl.app.core.HybridTranscodePolicy.FailurePhase.HLS_NO_SEGMENTS_STALL.id);
            DiagnosticHistory.put(obj, "failedStage", "encoder");
        } else if (hasError) {
            String cat = BenchmarkRunner.failureCategory(safeTail);
            DiagnosticHistory.put(obj, "failureCategory", cat);
            DiagnosticHistory.put(obj, "failurePhase",
                    com.fishbowl.app.core.HybridTranscodePolicy.classifyFailurePhase(safeTail, frames, cat).id);
            DiagnosticHistory.put(obj, "failedStage",
                    com.fishbowl.app.core.HybridTranscodePolicy.inferFailedStage(inputVcodec, vcodec, safeTail));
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

    static java.util.Map<String, CorrelatedStop> parseCorrelatedFfmpegStops(String logText) {
        java.util.Map<String, List<CorrelatedStop>> history = parseCorrelatedFfmpegStopHistory(logText);
        java.util.Map<String, CorrelatedStop> latest = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, List<CorrelatedStop>> e : history.entrySet()) {
            List<CorrelatedStop> list = e.getValue();
            if (list != null && !list.isEmpty()) {
                latest.put(e.getKey(), list.get(list.size() - 1));
            }
        }
        return latest;
    }

    static java.util.Map<String, List<CorrelatedStop>> parseCorrelatedFfmpegStopHistory(String logText) {
        java.util.Map<String, List<CorrelatedStop>> map = new java.util.LinkedHashMap<>();
        if (logText == null || logText.isEmpty()) return map;
        java.util.Map<String, CorrelatedPending> pendingByThread = new java.util.LinkedHashMap<>();
        String[] lines = logText.split("\n");
        for (String line : lines) {
            Matcher thM = LOG_THREAD_ID.matcher(line);
            String threadKey = thM.find() ? thM.group(1) : "";
            Matcher stopM = STOP_Q_PATTERN.matcher(line);
            if (stopM.find()) {
                String playlist = stopM.group(1).toLowerCase(Locale.US);
                long ts = parseLogTimestampMs(line);
                long stopMs = ts > 0L ? ts : System.currentTimeMillis();
                List<CorrelatedStop> list = map.get(playlist);
                if (list == null) {
                    list = new ArrayList<>();
                    map.put(playlist, list);
                }
                CorrelatedStop entry = new CorrelatedStop(true, null, stopMs);
                list.add(entry);
                if (list.size() > MAX_STOPS_PER_PLAYLIST) list.remove(0);
                String pk = threadKey.isEmpty() ? "untagged" : threadKey;
                pendingByThread.put(pk, new CorrelatedPending(playlist, list.size() - 1, stopMs));
                continue;
            }
            Matcher exitM = EXIT_CODE_PATTERN.matcher(line);
            if (exitM.find()) {
                CorrelatedPending pending = null;
                String matchedKey = null;
                if (!threadKey.isEmpty() && pendingByThread.containsKey(threadKey)) {
                    matchedKey = threadKey;
                    pending = pendingByThread.get(threadKey);
                } else if (pendingByThread.size() == 1) {
                    java.util.Map.Entry<String, CorrelatedPending> only = pendingByThread.entrySet().iterator().next();
                    matchedKey = only.getKey();
                    pending = only.getValue();
                }
                if (pending != null) {
                    try {
                        int code = Integer.parseInt(exitM.group(1));
                        List<CorrelatedStop> list = map.get(pending.playlist);
                        if (list != null) {
                            for (int i = list.size() - 1; i >= 0; i--) {
                                CorrelatedStop cur = list.get(i);
                                if (cur.stopAtMs == pending.stopMs && cur.exitCode == null) {
                                    list.set(i, new CorrelatedStop(true, code, pending.stopMs));
                                    break;
                                }
                            }
                        }
                    } catch (NumberFormatException ignored) {}
                    pendingByThread.remove(matchedKey);
                }
            }
        }
        return map;
    }

    static CorrelatedStop findClosestStop(List<CorrelatedStop> stops, long fileLastModifiedMs) {
        if (stops == null || stops.isEmpty()) return null;
        CorrelatedStop best = null;
        long bestDiff = Long.MAX_VALUE;
        for (CorrelatedStop s : stops) {
            if (s == null) continue;
            long diff = Math.abs(s.stopAtMs - fileLastModifiedMs);
            if (diff > 60_000L) continue;
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    private static final class CorrelatedPending {
        final String playlist;
        final int indexHint;
        final long stopMs;

        CorrelatedPending(String playlist, int indexHint, long stopMs) {
            this.playlist = playlist;
            this.indexHint = indexHint;
            this.stopMs = stopMs;
        }
    }

    static String extractPlaylistId(String afterInput) {
        if (afterInput == null || afterInput.isEmpty()) return "";
        Matcher m = PLAYLIST_ID_PATTERN.matcher(afterInput);
        String last = "";
        while (m.find()) {
            last = m.group(1).toLowerCase(Locale.US);
        }
        return last;
    }

    static long parseLogTimestampMs(String line) {
        if (line == null || line.isEmpty()) return -1L;
        Matcher m = LOG_TIMESTAMP.matcher(line);
        if (!m.find()) return -1L;
        try {
            String date = m.group(1);
            int y = Integer.parseInt(date.substring(0, 4));
            int mo = Integer.parseInt(date.substring(5, 7));
            int d = Integer.parseInt(date.substring(8, 10));
            int h = Integer.parseInt(m.group(2));
            int mi = Integer.parseInt(m.group(3));
            int s = Integer.parseInt(m.group(4));
            String msStr = m.group(5);
            int ms = 0;
            if (msStr != null && !msStr.isEmpty()) {
                while (msStr.length() < 3) msStr += "0";
                ms = Integer.parseInt(msStr);
            }
            java.util.Calendar cal = java.util.Calendar.getInstance();
            cal.set(y, mo - 1, d, h, mi, s);
            cal.set(java.util.Calendar.MILLISECOND, ms);
            return cal.getTimeInMillis();
        } catch (Exception ignored) {
            return -1L;
        }
    }

    static int countTrakt422Errors(String logText) {
        if (logText == null || logText.isEmpty()) return 0;
        String[] lines = logText.split("\n");
        int count = 0;
        int traktWindow = 0;
        String traktKind = "";
        long traktLineTsMs = -1L;
        long lastApi422TsMs = -1L;
        for (String line : lines) {
            if (line.contains("Trakt.Api.TraktApi")) {
                traktWindow = 3;
                traktKind = "api";
                traktLineTsMs = parseLogTimestampMs(line);
            } else if (line.contains("Trakt.ServerMediator")) {
                traktWindow = 3;
                traktKind = "mediator";
                traktLineTsMs = parseLogTimestampMs(line);
            }
            if (traktWindow > 0 && line.contains("422 (Unprocessable Entity)")) {
                // Trakt.dll emits both TraktApi.PostToTrakt and ServerMediator for the same HTTP 422
                // rejection ~50ms apart. Deduplicate timestamped pairs within 2s to prevent 2x inflation.
                boolean pairedDuplicate = "mediator".equals(traktKind)
                        && lastApi422TsMs > 0L
                        && traktLineTsMs > 0L
                        && Math.abs(traktLineTsMs - lastApi422TsMs) <= 2_000L;
                if (!pairedDuplicate) {
                    count++;
                }
                if ("api".equals(traktKind)) {
                    lastApi422TsMs = traktLineTsMs;
                }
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

    static final class HlsJobScope {
        final String segmentPrefix;
        final String initFilename;

        HlsJobScope(String segmentPrefix, String initFilename) {
            this.segmentPrefix = segmentPrefix == null ? "" : segmentPrefix;
            this.initFilename = initFilename == null ? "" : initFilename;
        }
    }

    private static String extractCommandLine(String head) {
        if (head == null || head.isEmpty()) return "";
        String[] lines = head.split("\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.contains("ffmpeg") && line.contains(" -i ")) {
                return line;
            }
        }
        return "";
    }

    static HlsJobScope extractHlsJobScope(String cmdLine) {
        if (cmdLine == null || cmdLine.isEmpty()) return new HlsJobScope("", "");
        int inputSplit = cmdLine.indexOf(" -i ");
        String afterInput = inputSplit > 0 ? cmdLine.substring(inputSplit) : cmdLine;
        String segPattern = extractQuotedFlag(afterInput, "-hls_segment_filename");
        String prefix = "";
        if (!segPattern.isEmpty()) {
            String normalized = normalizePath(segPattern);
            int pct = normalized.indexOf('%');
            if (pct > 0) {
                prefix = normalized.substring(0, pct);
            } else {
                int dot = normalized.lastIndexOf('.');
                prefix = dot > normalized.lastIndexOf('/') ? normalized.substring(0, dot) : normalized;
            }
        } else {
            String playlist = extractQuotedFlag(afterInput, "-y");
            if (playlist.isEmpty()) {
                Matcher m = Pattern.compile("\"([^\"]+\\.m3u8)\"|(\\S+\\.m3u8)", Pattern.CASE_INSENSITIVE)
                        .matcher(afterInput);
                if (m.find()) {
                    playlist = m.group(1) != null ? m.group(1) : m.group(2);
                }
            }
            if (!playlist.isEmpty()) {
                String normalized = normalizePath(playlist);
                if (normalized.endsWith(".m3u8") && normalized.indexOf('/') >= 0) {
                    prefix = normalized.substring(0, normalized.length() - 5);
                }
            }
        }
        String initFlag = extractQuotedFlag(afterInput, "-hls_fmp4_init_filename");
        String initBase = initFlag.isEmpty() ? "" : baseName(normalizePath(initFlag));
        return new HlsJobScope(prefix, initBase);
    }

    static boolean isMediaSegmentPath(String rawPath, String segmentPrefix, String initFilename) {
        if (rawPath == null || rawPath.isEmpty()) return false;
        String path = normalizePath(rawPath);
        String prefix = segmentPrefix == null ? "" : normalizePath(segmentPrefix);
        String initBase = initFilename == null ? "" : baseName(normalizePath(initFilename));
        String fileName = baseName(path);

        String ext;
        if (path.endsWith(".ts")) {
            ext = ".ts";
        } else if (path.endsWith(".m4s")) {
            ext = ".m4s";
        } else if (path.endsWith(".mp4")) {
            ext = ".mp4";
        } else {
            return false;
        }

        if (!initBase.isEmpty() && fileName.equals(initBase)) {
            return false;
        }
        if (".mp4".equals(ext) && (fileName.endsWith("-1.mp4")
                || "init.mp4".equals(fileName)
                || fileName.endsWith("_init.mp4")
                || fileName.endsWith("-init.mp4"))) {
            return false;
        }

        if (!prefix.isEmpty()) {
            if (!path.startsWith(prefix)) {
                return false;
            }
            String remainder = path.substring(prefix.length());
            if (!remainder.endsWith(ext)) {
                return false;
            }
            String indexPart = remainder.substring(0, remainder.length() - ext.length());
            if (indexPart.isEmpty()) {
                return false;
            }
            for (int i = 0; i < indexPart.length(); i++) {
                char c = indexPart.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
            }
        }
        return true;
    }

    static int countOpenedSegments(String tailText) {
        return countOpenedSegments(tailText, "", "");
    }

    static int countOpenedSegments(String tailText, String segmentPrefix, String initFilename) {
        if (tailText == null || tailText.isEmpty()) return 0;
        int count = 0;
        int idx = 0;
        while ((idx = tailText.indexOf("Opening '", idx)) != -1) {
            int end = tailText.indexOf("' for writing", idx);
            if (end != -1) {
                String path = tailText.substring(idx + 9, end);
                if (isMediaSegmentPath(path, segmentPrefix, initFilename)) {
                    count++;
                }
            }
            idx += 9;
        }
        return count;
    }

    static int countOpenedSegmentsBeforeQuit(String tailText) {
        return countOpenedSegmentsBeforeQuit(tailText, "", "");
    }

    static int countOpenedSegmentsBeforeQuit(String tailText, String segmentPrefix, String initFilename) {
        if (tailText == null || tailText.isEmpty()) return 0;
        int quitIdx = tailText.indexOf("[q] command received");
        String beforeQuit = quitIdx >= 0 ? tailText.substring(0, quitIdx) : tailText;
        return countOpenedSegments(beforeQuit, segmentPrefix, initFilename);
    }

    static boolean hasJobMediaSegmentBeforeQuitInFile(File file, String segmentPrefix, String initFilename) {
        if (file == null || !file.isFile() || file.length() <= 0L) return false;
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            long readBytes = 0L;
            while ((line = reader.readLine()) != null) {
                readBytes += line.length() + 1L;
                if (readBytes > MAX_STALL_VERIFY_BYTES) break;
                int quitIdx = line.indexOf("[q] command received");
                String slice = quitIdx >= 0 ? line.substring(0, quitIdx) : line;
                if (countOpenedSegments(slice, segmentPrefix, initFilename) > 0) {
                    return true;
                }
                if (quitIdx >= 0) {
                    return false;
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private static String normalizePath(String raw) {
        String s = raw == null ? "" : raw.trim();
        if ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'"))) {
            if (s.length() >= 2) s = s.substring(1, s.length() - 1);
        }
        return s.replace('\\', '/').toLowerCase(Locale.US);
    }

    private static String baseName(String normalizedPath) {
        int slash = normalizedPath.lastIndexOf('/');
        return slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
    }

    private static String extractQuotedFlag(String cmdLine, String flag) {
        if (cmdLine == null || cmdLine.isEmpty() || flag == null || flag.isEmpty()) return "";
        int pos = 0;
        int len = cmdLine.length();
        while (pos < len) {
            while (pos < len && Character.isWhitespace(cmdLine.charAt(pos))) pos++;
            if (pos >= len) break;
            String token = readNextToken(cmdLine, pos);
            int nextPos = skipNextToken(cmdLine, pos);
            if (flag.equals(token) && nextPos < len) {
                int valStart = nextPos;
                while (valStart < len && Character.isWhitespace(cmdLine.charAt(valStart))) valStart++;
                if (valStart < len) {
                    String val = readNextToken(cmdLine, valStart);
                    if (!val.startsWith("-")) return val;
                }
            }
            pos = nextPos;
        }
        return "";
    }

    private static String readNextToken(String s, int start) {
        int i = start;
        int len = s.length();
        StringBuilder sb = new StringBuilder();
        boolean inDouble = false;
        boolean inSingle = false;
        while (i < len) {
            char c = s.charAt(i);
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (Character.isWhitespace(c) && !inDouble && !inSingle) {
                break;
            } else {
                sb.append(c);
            }
            i++;
        }
        return sb.toString();
    }

    private static int skipNextToken(String s, int start) {
        int i = start;
        int len = s.length();
        boolean inDouble = false;
        boolean inSingle = false;
        while (i < len) {
            char c = s.charAt(i);
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (Character.isWhitespace(c) && !inDouble && !inSingle) {
                break;
            }
            i++;
        }
        return i;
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

    private static final Pattern FILTER_TONEMAP_EQ = Pattern.compile("(?<![a-z0-9_])tonemap=");
    private static final Pattern FILTER_SUB_BURN = Pattern.compile("(?<![a-z0-9_])(subtitles|ass)=");

    static String detectTonemapFilter(String afterInput) {
        if (afterInput == null || afterInput.isEmpty()) return "";
        String filterArg = extractFirstQuotedFlag(afterInput, "-vf", "-filter:v", "-filter_complex");
        if (filterArg.isEmpty()) return "";
        String scope = filterArg.toLowerCase(Locale.US);
        if (scope.contains("tonemap_opencl")) return "tonemap_opencl";
        if (scope.contains("tonemapx")) return "tonemapx";
        if (scope.contains("tonemap_vaapi")) return "tonemap_vaapi";
        if (FILTER_TONEMAP_EQ.matcher(scope).find()) return "tonemap";
        return "";
    }

    static boolean detectSubtitleBurnIn(String afterInput) {
        if (afterInput == null || afterInput.isEmpty()) return false;
        String filterArg = extractFirstQuotedFlag(afterInput, "-vf", "-filter:v", "-filter_complex");
        if (filterArg.isEmpty()) return false;
        String scope = filterArg.toLowerCase(Locale.US);
        return FILTER_SUB_BURN.matcher(scope).find()
                || (scope.contains("overlay") && scope.contains("[0:s:"));
    }

    private static String extractFirstQuotedFlag(String cmdLine, String... flags) {
        for (String flag : flags) {
            String val = extractQuotedFlag(cmdLine, flag);
            if (!val.isEmpty()) return val;
        }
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
                || lower.contains("error reinitializing filters")
                || lower.contains("failed to inject frame into filter network")
                || lower.contains("no such filter")
                || lower.contains("impossible to convert between the formats")
                || lower.contains("invalid pixel format")
                || lower.contains("insufficient resources")
                || lower.contains("omx_errorinsufficientresources")
                || lower.contains("no free buffer")
                || lower.contains("resource exhausted")
                || lower.contains("max supported instances")
                || lower.contains("codec2: no memory")
                || ((lower.contains("tonemapx") || lower.contains("tonemap_opencl") || lower.contains("tonemap"))
                    && (lower.contains("error") || lower.contains("failed") || lower.contains("invalid")))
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

    /**
     * Flags starved multichannel audio encodes (for example ac3 5.1 at 128 kbps caused by
     * very low client bitrate caps) without overriding client profiles or forcing downmixing.
     */
    static String detectLowMultichannelAudioBitrateWarning(String acodec, String audioChannels, String audioBitrate) {
        if (acodec == null || audioChannels == null || audioBitrate == null) return "";
        String ac = acodec.trim().toLowerCase(Locale.US);
        if (!"ac3".equals(ac) && !"eac3".equals(ac) && !"aac".equals(ac)) return "";
        int ch;
        try { ch = Integer.parseInt(audioChannels.trim()); }
        catch (NumberFormatException e) { return ""; }
        if (ch < 6) return "";
        int kbps = parseBitrateKbps(audioBitrate);
        if (kbps <= 0) return "";
        if ("ac3".equals(ac) && kbps < 192) return "ac3_multichannel_below_192kbps";
        if (("eac3".equals(ac) || "aac".equals(ac)) && kbps < 160) return ac + "_multichannel_below_160kbps";
        return "";
    }

    private static int parseBitrateKbps(String raw) {
        String s = raw.trim().toLowerCase(Locale.US);
        try {
            if (s.endsWith("k")) return Integer.parseInt(s.substring(0, s.length() - 1));
            long bps = Long.parseLong(s);
            return bps >= 1000L ? (int) (bps / 1000L) : (int) bps;
        } catch (NumberFormatException e) {
            return 0;
        }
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
