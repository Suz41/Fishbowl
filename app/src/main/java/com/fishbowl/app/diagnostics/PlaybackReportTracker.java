package com.fishbowl.app.diagnostics;

import android.content.Context;
import android.os.SystemClock;
import com.fishbowl.app.JellyfinController;
import com.fishbowl.app.devices.PlaybackSession;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Automatically tracks every active Jellyfin playback session (no manual start/stop)
 * using the existing 5-second `/Sessions` poll inside `JellyfinServerService`.
 * Records format, conversions, screen ON/OFF time, battery/thermal/RAM/Swap peaks,
 * stalls, and verdict into the private bounded `playback_reports.json` ring.
 */
public final class PlaybackReportTracker {
    private static final long PERSIST_INTERVAL_MS = 30_000L;
    private static final long MEM_SAMPLE_INTERVAL_MS = 15_000L;
    private static final long STALL_WALL_THRESHOLD_MS = 9_000L;
    private static final long STALL_PROGRESS_TICKS_MIN = 10_000_000L; // 1 second
    private static final long SEEK_JUMP_THRESHOLD_TICKS = 150_000_000L; // 15 seconds

    static int detectSeekJumpSeconds(long prevTicks, long curTicks, boolean paused, boolean wasPaused) {
        if (paused || wasPaused) return 0;
        long delta = curTicks - prevTicks;
        if (Math.abs(delta) < SEEK_JUMP_THRESHOLD_TICKS) return 0;
        return (int) (delta / 10_000_000L);
    }

    private static final List<String> ACTIVE_SUMMARY_SNAPSHOT = new ArrayList<>();
    private static final Object SNAP_LOCK = new Object();
    private static final int MAX_MODE_TRANSITIONS = 12;

    private final Map<String, ActiveRecord> active = new HashMap<>();
    private boolean lastScreenInteractive = true;
    private long lastMemSampleElapsedMs = 0L;
    private long lastAppPssKiB = -1L;
    private long lastAppSwapKiB = -1L;
    private long lastJfPssKiB = -1L;
    private long lastJfSwapKiB = -1L;

    static String classifyPlaybackBucket(PlaybackSession pb) {
        if (pb == null) return "other";
        if (pb.getVideoMode() == PlaybackSession.StreamMode.TRANSCODING) {
            return Boolean.TRUE.equals(pb.getHardwareAccel().getEnabled())
                    ? "hw_video_transcode" : "sw_video_transcode";
        }
        if (pb.getOverallMode() == PlaybackSession.PlaybackMode.TRANSCODING
                && pb.getAudioMode() == PlaybackSession.StreamMode.TRANSCODING) {
            return "audio_only_transcode";
        }
        if (pb.getOverallMode() == PlaybackSession.PlaybackMode.DIRECT_STREAM) {
            return "direct_stream";
        }
        if (pb.getOverallMode() == PlaybackSession.PlaybackMode.DIRECT_PLAY) {
            return "direct_play";
        }
        return "other";
    }

    static void applyBucketDelta(ActiveRecord rec, long dt) {
        if (rec == null || dt <= 0L) return;
        String bucket = rec.currentBucket;
        if ("hw_video_transcode".equals(bucket)) {
            rec.hwVideoTranscodeMs += dt;
            rec.hadHwVideoTranscode = true;
        } else if ("sw_video_transcode".equals(bucket)) {
            rec.swVideoTranscodeMs += dt;
            rec.hadSwVideoTranscode = true;
        } else if ("audio_only_transcode".equals(bucket)) {
            rec.audioOnlyTranscodeMs += dt;
            rec.hadAudioOnlyTranscode = true;
        } else if ("direct_stream".equals(bucket)) {
            rec.directStreamMs += dt;
        } else if ("direct_play".equals(bucket)) {
            rec.directPlayMs += dt;
        }
    }

    static void recordBucketTransition(ActiveRecord rec, String newBucket, String newModeLabel) {
        if (rec == null || newBucket == null || newBucket.isEmpty()) return;
        boolean bucketChanged = rec.currentBucket != null
                && !"other".equals(rec.currentBucket)
                && !rec.currentBucket.equals(newBucket);
        if (bucketChanged) {
            long offsetSec = (rec.screenOnMs + rec.screenOffMs + rec.pausedMs) / 1000L;
            if (rec.modeTransitions.size() < MAX_MODE_TRANSITIONS) {
                rec.modeTransitions.add(offsetSec + "s:" + rec.currentBucket + "->" + newBucket);
            }
            rec.modeChanges++;
        }
        rec.currentBucket = newBucket;
        if ("hw_video_transcode".equals(newBucket)) rec.hadHwVideoTranscode = true;
        else if ("sw_video_transcode".equals(newBucket)) rec.hadSwVideoTranscode = true;
        else if ("audio_only_transcode".equals(newBucket)) rec.hadAudioOnlyTranscode = true;
        if (newModeLabel != null && !newModeLabel.isEmpty()) {
            if (!bucketChanged && rec.overallMode != null && !newModeLabel.equals(rec.overallMode)) {
                rec.modeChanges++;
            }
            rec.overallMode = newModeLabel;
        }
    }

    static final class ActiveRecord {
        final String reportId = UUID.randomUUID().toString();
        final long startedAtMs = System.currentTimeMillis();
        long lastPollElapsedMs;
        long lastPersistElapsedMs;
        long lastProgressElapsedMs;
        long lastPositionTicks;
        String mediaTitle;
        String mediaType;
        String clientName;
        String deviceName;
        String overallMode;
        String currentBucket = "other";
        String formatSummary;
        String conversionSummary;
        String peakConversionSummary = "";
        String transcodeReasons;
        String subtitleSummary;
        String subtitleMode;
        int modeChanges;
        boolean hadHwVideoTranscode;
        boolean hadSwVideoTranscode;
        boolean hadAudioOnlyTranscode;
        final List<String> modeTransitions = new ArrayList<>();
        long directPlayMs;
        long directStreamMs;
        long audioOnlyTranscodeMs;
        long hwVideoTranscodeMs;
        long swVideoTranscodeMs;
        long screenOnMs;
        long screenOffMs;
        long pluggedMs;
        long onBatteryMs;
        long appFgMs;
        long appBgMs;
        long scanOverlapMs;
        long pausedMs;
        long totalStallMs;
        long stallStartedElapsedMs;
        int stallEvents;
        int stallsDuringScan;
        int pauseEvents;
        int resumeEvents;
        int seekEvents;
        Integer lastSeekJumpSec;
        long seekPendingElapsedMs;
        long seekPendingTargetTicks;
        int seekRecoveryCount;
        long seekRecoveryTotalMs;
        long seekRecoveryMaxMs;
        boolean paused;
        boolean wasPlugged;
        boolean hasPluggedState;
        String networkType = "unknown";
        Double batteryStartPct;
        Double batteryEndPct;
        Double batteryTempPeakC;
        boolean plugged;
        int thermalPeak = -1;
        long ramAvailMinBytes = Long.MAX_VALUE;
        long swapFreeMinKiB = Long.MAX_VALUE;
        long combinedPssPeakKiB = -1L;
        long combinedSwapPssPeakKiB = -1L;
    }

    public static List<String> getActiveLiveLines() {
        synchronized (SNAP_LOCK) {
            return new ArrayList<>(ACTIVE_SUMMARY_SNAPSHOT);
        }
    }

    private static String keyFor(PlaybackSession pb) {
        return pb.getSessionId() + "|" + pb.getMediaItemId();
    }

    static String computeVerdict(int thermalPeak, int stallEvents, boolean interrupted, boolean lowMemory) {
        if (interrupted) return "Interrupted";
        if (lowMemory || thermalPeak >= 3) return "Throttled";
        if (stallEvents >= 2) return "Stalled";
        if (thermalPeak == 2 || stallEvents == 1) return "Warm";
        return "Smooth";
    }

    public synchronized void onScreenChanged(boolean screenInteractive) {
        long now = SystemClock.elapsedRealtime();
        boolean wasScreenOn = lastScreenInteractive;
        lastScreenInteractive = screenInteractive;
        for (ActiveRecord rec : active.values()) {
            accumulateElapsed(rec, now, wasScreenOn, rec.hasPluggedState ? rec.wasPlugged : rec.plugged);
        }
    }

    public synchronized void onPowerChanged(boolean charging) {
        long now = SystemClock.elapsedRealtime();
        for (ActiveRecord rec : active.values()) {
            accumulateElapsed(rec, now, lastScreenInteractive, rec.hasPluggedState ? rec.wasPlugged : !charging);
            rec.wasPlugged = charging;
            rec.plugged = charging;
            rec.hasPluggedState = true;
        }
    }

    private static void accumulateElapsed(ActiveRecord rec, long nowElapsed, boolean wasScreenOn, boolean wasCharging) {
        if (rec.lastPollElapsedMs <= 0L || nowElapsed <= rec.lastPollElapsedMs) {
            rec.lastPollElapsedMs = nowElapsed;
            return;
        }
        long dt = Math.min(60_000L, nowElapsed - rec.lastPollElapsedMs);
        boolean inFg = PerformanceSampler.isAppForeground();
        boolean scanActive = com.fishbowl.app.jellyfin.JellyfinLibrarySync.isScanInProgress();
        if (rec.paused) {
            rec.pausedMs += dt;
        } else {
            if (wasScreenOn) rec.screenOnMs += dt;
            else rec.screenOffMs += dt;
            if (wasCharging) rec.pluggedMs += dt;
            else rec.onBatteryMs += dt;
            if (inFg) rec.appFgMs += dt;
            else rec.appBgMs += dt;
            if (scanActive) rec.scanOverlapMs += dt;
            applyBucketDelta(rec, dt);
        }
        rec.lastPollElapsedMs = nowElapsed;
    }

    public synchronized void update(Context context, JellyfinController controller,
                                    List<PlaybackSession> sessions, boolean screenInteractive) {
        lastScreenInteractive = screenInteractive;
        long nowElapsed = SystemClock.elapsedRealtime();
        Set<String> seen = new HashSet<>();

        JSONObject dev = null;
        if (sessions != null && !sessions.isEmpty()) {
            dev = PerformanceSampler.deviceState(context);
            if (lastMemSampleElapsedMs == 0L || nowElapsed - lastMemSampleElapsedMs >= MEM_SAMPLE_INTERVAL_MS) {
                lastMemSampleElapsedMs = nowElapsed;
                JSONObject appMem = PerformanceSampler.readProcessMemory(android.os.Process.myPid());
                JSONObject jfMem = controller != null
                        ? PerformanceSampler.readProcessMemory(controller.getDiagnosticProcessId())
                        : new JSONObject();
                lastAppPssKiB = appMem.has("pssKiB") ? appMem.optLong("pssKiB") : -1L;
                lastAppSwapKiB = appMem.has("swapPssKiB") ? appMem.optLong("swapPssKiB") : -1L;
                lastJfPssKiB = jfMem.has("pssKiB") ? jfMem.optLong("pssKiB") : -1L;
                lastJfSwapKiB = jfMem.has("swapPssKiB") ? jfMem.optLong("swapPssKiB") : -1L;
            }
        }

        if (sessions != null) {
            for (PlaybackSession pb : sessions) {
                String key = keyFor(pb);
                seen.add(key);
                ActiveRecord rec = active.get(key);
                boolean isNew = (rec == null);
                String newMode = pb.getOverallMode().getLabel();
                String newBucket = classifyPlaybackBucket(pb);
                if (isNew) {
                    rec = new ActiveRecord();
                    rec.lastPollElapsedMs = nowElapsed;
                    rec.lastProgressElapsedMs = nowElapsed;
                    rec.lastPositionTicks = pb.getPositionTicks();
                    rec.overallMode = newMode;
                    rec.currentBucket = newBucket;
                    if ("hw_video_transcode".equals(newBucket)) rec.hadHwVideoTranscode = true;
                    else if ("sw_video_transcode".equals(newBucket)) rec.hadSwVideoTranscode = true;
                    else if ("audio_only_transcode".equals(newBucket)) rec.hadAudioOnlyTranscode = true;
                    active.put(key, rec);
                } else {
                    boolean prevChg = dev != null ? dev.optBoolean("plugged", rec.plugged) : rec.plugged;
                    accumulateElapsed(rec, nowElapsed, screenInteractive, prevChg);
                    recordBucketTransition(rec, newBucket, newMode);
                }

                rec.mediaTitle = pb.getMediaTitle();
                rec.mediaType = pb.getMediaType();
                rec.clientName = pb.getClientName();
                rec.deviceName = pb.getDeviceName();
                rec.formatSummary = buildFormatSummary(pb);
                CharSequence conv = pb.conversionSummaryColored(false);
                rec.conversionSummary = conv != null ? conv.toString() : "";
                if (!rec.conversionSummary.isEmpty()
                        && (rec.peakConversionSummary.isEmpty()
                            || "hw_video_transcode".equals(newBucket)
                            || "sw_video_transcode".equals(newBucket))) {
                    rec.peakConversionSummary = rec.conversionSummary;
                }
                rec.transcodeReasons = pb.getTranscodeReasons().isEmpty()
                        ? "" : android.text.TextUtils.join("; ", pb.getTranscodeReasons());
                PlaybackSession.SubtitleDetails sub = pb.getSubtitle();
                if (sub.getSelected() && !"None".equals(sub.getFormat()) && !"Unknown".equals(sub.getFormat())) {
                    rec.subtitleMode = sub.getMode().getLabel();
                    rec.subtitleSummary = sub.getFormat()
                            + (!sub.getLanguage().isEmpty() && !"Unknown".equals(sub.getLanguage()) ? " " + sub.getLanguage() : "")
                            + " (" + rec.subtitleMode + ")";
                } else {
                    rec.subtitleMode = "None";
                    rec.subtitleSummary = "";
                }

                boolean nowPaused = pb.isPaused();
                long pos = pb.getPositionTicks();
                boolean scanNow = com.fishbowl.app.jellyfin.JellyfinLibrarySync.isScanInProgress();
                if (!isNew) {
                    if (!rec.paused && nowPaused) rec.pauseEvents++;
                    else if (rec.paused && !nowPaused) rec.resumeEvents++;

                    int jumpSec = detectSeekJumpSeconds(rec.lastPositionTicks, pos, nowPaused, rec.paused);
                    boolean restartFromEnd = rec.lastPositionTicks > 600_000_000L && pos < 100_000_000L;
                    if (restartFromEnd) {
                        rec.seekPendingElapsedMs = 0L;
                    } else if (jumpSec != 0) {
                        rec.seekEvents++;
                        rec.lastSeekJumpSec = jumpSec;
                        rec.seekPendingElapsedMs = nowElapsed;
                        rec.seekPendingTargetTicks = pos;
                    } else if (rec.seekPendingElapsedMs > 0L && !nowPaused
                            && pos >= rec.seekPendingTargetTicks + STALL_PROGRESS_TICKS_MIN) {
                        long recoverMs = Math.max(0L, nowElapsed - rec.seekPendingElapsedMs);
                        rec.seekRecoveryCount++;
                        rec.seekRecoveryTotalMs += recoverMs;
                        rec.seekRecoveryMaxMs = Math.max(rec.seekRecoveryMaxMs, recoverMs);
                        rec.seekPendingElapsedMs = 0L;
                    }
                }
                if (!isNew && !nowPaused && !rec.paused) {
                    long deltaTicks = pos - rec.lastPositionTicks;
                    if (deltaTicks >= STALL_PROGRESS_TICKS_MIN || deltaTicks < 0L) {
                        if (rec.stallStartedElapsedMs > 0L) {
                            rec.totalStallMs += Math.max(0L, nowElapsed - rec.stallStartedElapsedMs);
                            rec.stallStartedElapsedMs = 0L;
                        }
                        rec.lastProgressElapsedMs = nowElapsed;
                    } else if (nowElapsed - rec.lastProgressElapsedMs >= STALL_WALL_THRESHOLD_MS) {
                        rec.stallEvents++;
                        if (scanNow) rec.stallsDuringScan++;
                        if (rec.stallStartedElapsedMs == 0L) {
                            rec.stallStartedElapsedMs = rec.lastProgressElapsedMs;
                        }
                        rec.lastProgressElapsedMs = nowElapsed;
                    }
                } else {
                    if (rec.stallStartedElapsedMs > 0L) {
                        rec.totalStallMs += Math.max(0L, nowElapsed - rec.stallStartedElapsedMs);
                        rec.stallStartedElapsedMs = 0L;
                    }
                    rec.lastProgressElapsedMs = nowElapsed;
                }
                rec.paused = nowPaused;
                rec.lastPositionTicks = pos;

                if (dev != null) {
                    if (dev.has("batteryPercent") && !dev.isNull("batteryPercent")) {
                        double pct = dev.optDouble("batteryPercent");
                        if (rec.batteryStartPct == null) rec.batteryStartPct = pct;
                        rec.batteryEndPct = pct;
                    }
                    if (dev.has("batteryTempC") && !dev.isNull("batteryTempC")) {
                        double temp = dev.optDouble("batteryTempC");
                        if (rec.batteryTempPeakC == null || temp > rec.batteryTempPeakC) {
                            rec.batteryTempPeakC = temp;
                        }
                    }
                    rec.plugged = dev.optBoolean("plugged", rec.plugged);
                    rec.wasPlugged = rec.plugged;
                    rec.hasPluggedState = true;
                    rec.networkType = dev.optString("networkType", rec.networkType);
                    int therm = dev.optInt("thermalStatus", -1);
                    if (therm > rec.thermalPeak) rec.thermalPeak = therm;
                    if (dev.has("ramAvailableBytes") && !dev.isNull("ramAvailableBytes")) {
                        rec.ramAvailMinBytes = Math.min(rec.ramAvailMinBytes, dev.optLong("ramAvailableBytes"));
                    }
                    if (dev.has("swapFreeKiB") && !dev.isNull("swapFreeKiB")) {
                        rec.swapFreeMinKiB = Math.min(rec.swapFreeMinKiB, dev.optLong("swapFreeKiB"));
                    }
                }
                if (lastAppPssKiB >= 0L && lastJfPssKiB >= 0L) {
                    rec.combinedPssPeakKiB = Math.max(rec.combinedPssPeakKiB, lastAppPssKiB + lastJfPssKiB);
                }
                if (lastAppSwapKiB >= 0L && lastJfSwapKiB >= 0L) {
                    rec.combinedSwapPssPeakKiB = Math.max(rec.combinedSwapPssPeakKiB, lastAppSwapKiB + lastJfSwapKiB);
                }

                if (isNew || nowElapsed - rec.lastPersistElapsedMs >= PERSIST_INTERVAL_MS) {
                    rec.lastPersistElapsedMs = nowElapsed;
                    DiagnosticHistory.playbackReport(context, toJson(rec, false, "Tracking",
                            dev != null && dev.optBoolean("lowMemory", false)));
                }
            }
        }

        Iterator<Map.Entry<String, ActiveRecord>> it = active.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ActiveRecord> entry = it.next();
            if (!seen.contains(entry.getKey())) {
                ActiveRecord rec = entry.getValue();
                accumulateElapsed(rec, nowElapsed, screenInteractive, rec.hasPluggedState ? rec.wasPlugged : rec.plugged);
                DiagnosticHistory.playbackReport(context, toJson(rec, true,
                        computeVerdict(rec.thermalPeak, rec.stallEvents, false, false), false));
                it.remove();
            }
        }

        List<String> live = new ArrayList<>();
        for (ActiveRecord rec : active.values()) {
            StringBuilder sb = new StringBuilder();
            sb.append(rec.mediaTitle).append(" · ").append(rec.overallMode)
                    .append(" · ").append(rec.formatSummary);
            if (!rec.conversionSummary.isEmpty()) sb.append(" (").append(rec.conversionSummary).append(')');
            sb.append(String.format(Locale.US, " · On %ds / Off %ds · stalls %d · seeks %d",
                    rec.screenOnMs / 1000L, rec.screenOffMs / 1000L, rec.stallEvents, rec.seekEvents));
            live.add(sb.toString());
        }
        synchronized (SNAP_LOCK) {
            ACTIVE_SUMMARY_SNAPSHOT.clear();
            ACTIVE_SUMMARY_SNAPSHOT.addAll(live);
        }
    }

    public synchronized void flushAll(Context context, String stopReason) {
        long nowElapsed = SystemClock.elapsedRealtime();
        boolean interrupted = !"normal".equals(stopReason);
        for (ActiveRecord rec : active.values()) {
            accumulateElapsed(rec, nowElapsed, lastScreenInteractive, rec.hasPluggedState ? rec.wasPlugged : rec.plugged);
            JSONObject obj = toJson(rec, true,
                    computeVerdict(rec.thermalPeak, rec.stallEvents, interrupted, false), false);
            DiagnosticHistory.put(obj, "stopReason", stopReason);
            DiagnosticHistory.playbackReport(context, obj);
        }
        active.clear();
        synchronized (SNAP_LOCK) {
            ACTIVE_SUMMARY_SNAPSHOT.clear();
        }
    }

    private static String buildFormatSummary(PlaybackSession pb) {
        List<String> parts = new ArrayList<>();
        PlaybackSession.VideoDetails v = pb.getSourceVideo();
        if (!"Unknown".equals(v.getCodec())) parts.add(v.getCodec());
        if (!"Unknown".equals(v.getResolution())) parts.add(v.getResolution());
        if (!"Unknown".equals(v.getHdrFormat()) && !"SDR".equals(v.getHdrFormat())) parts.add(v.getHdrFormat());
        PlaybackSession.AudioDetails a = pb.getSourceAudio();
        if (!"Unknown".equals(a.getCodec())) {
            parts.add(a.getCodec() + (!"Unknown".equals(a.getChannelsLabel()) ? " " + a.getChannelsLabel() : ""));
        }
        PlaybackSession.SubtitleDetails sub = pb.getSubtitle();
        if (sub.getSelected() && !"None".equals(sub.getFormat()) && !"Unknown".equals(sub.getFormat())) {
            parts.add("Sub " + sub.getFormat() + " (" + sub.getMode().getLabel() + ")");
        }
        return android.text.TextUtils.join(" ", parts);
    }

    private static JSONObject toJson(ActiveRecord rec, boolean finished, String verdict, boolean lowMem) {
        JSONObject obj = DiagnosticHistory.entry("playback_report");
        DiagnosticHistory.put(obj, "reportId", rec.reportId);
        DiagnosticHistory.put(obj, "startedAtMs", rec.startedAtMs);
        DiagnosticHistory.put(obj, "endedAtMs", finished ? System.currentTimeMillis() : null);
        DiagnosticHistory.put(obj, "inProgress", !finished);
        DiagnosticHistory.put(obj, "durationMs", rec.screenOnMs + rec.screenOffMs + rec.pausedMs);
        DiagnosticHistory.put(obj, "screenOnMs", rec.screenOnMs);
        DiagnosticHistory.put(obj, "screenOffMs", rec.screenOffMs);
        DiagnosticHistory.put(obj, "pluggedMs", rec.pluggedMs);
        DiagnosticHistory.put(obj, "onBatteryMs", rec.onBatteryMs);
        DiagnosticHistory.put(obj, "appFgMs", rec.appFgMs);
        DiagnosticHistory.put(obj, "appBgMs", rec.appBgMs);
        DiagnosticHistory.put(obj, "scanOverlapMs", rec.scanOverlapMs);
        DiagnosticHistory.put(obj, "stallsDuringScan", rec.stallsDuringScan);
        DiagnosticHistory.put(obj, "networkType", rec.networkType);
        DiagnosticHistory.put(obj, "pausedMs", rec.pausedMs);
        DiagnosticHistory.put(obj, "pauseEvents", rec.pauseEvents);
        DiagnosticHistory.put(obj, "resumeEvents", rec.resumeEvents);
        DiagnosticHistory.put(obj, "seekEvents", rec.seekEvents);
        DiagnosticHistory.put(obj, "lastSeekJumpSec", rec.lastSeekJumpSec);
        if (rec.seekRecoveryCount > 0) {
            DiagnosticHistory.put(obj, "seekAvgMs", rec.seekRecoveryTotalMs / (double) rec.seekRecoveryCount);
            DiagnosticHistory.put(obj, "seekMaxMs", rec.seekRecoveryMaxMs);
            DiagnosticHistory.put(obj, "seekBasis", "client_poll_5s");
        }
        DiagnosticHistory.put(obj, "totalStallMs", rec.totalStallMs);
        DiagnosticHistory.put(obj, "mediaTitle", rec.mediaTitle);
        DiagnosticHistory.put(obj, "mediaType", rec.mediaType);
        DiagnosticHistory.put(obj, "clientName", rec.clientName);
        DiagnosticHistory.put(obj, "deviceName", rec.deviceName);
        DiagnosticHistory.put(obj, "overallMode", rec.overallMode);
        DiagnosticHistory.put(obj, "directPlayMs", rec.directPlayMs);
        DiagnosticHistory.put(obj, "directStreamMs", rec.directStreamMs);
        DiagnosticHistory.put(obj, "audioOnlyTranscodeMs", rec.audioOnlyTranscodeMs);
        DiagnosticHistory.put(obj, "hwVideoTranscodeMs", rec.hwVideoTranscodeMs);
        DiagnosticHistory.put(obj, "swVideoTranscodeMs", rec.swVideoTranscodeMs);
        DiagnosticHistory.put(obj, "hadHwVideoTranscode", rec.hadHwVideoTranscode);
        DiagnosticHistory.put(obj, "hadSwVideoTranscode", rec.hadSwVideoTranscode);
        DiagnosticHistory.put(obj, "hadAudioOnlyTranscode", rec.hadAudioOnlyTranscode);
        if (!rec.modeTransitions.isEmpty()) {
            org.json.JSONArray tr = new org.json.JSONArray();
            for (String s : rec.modeTransitions) tr.put(s);
            DiagnosticHistory.put(obj, "modeTransitions", tr);
        }
        DiagnosticHistory.put(obj, "formatSummary", rec.formatSummary);
        DiagnosticHistory.put(obj, "conversionSummary", rec.conversionSummary);
        if (!rec.peakConversionSummary.isEmpty()) {
            DiagnosticHistory.put(obj, "peakConversionSummary", rec.peakConversionSummary);
        }
        DiagnosticHistory.put(obj, "transcodeReasons", rec.transcodeReasons);
        DiagnosticHistory.put(obj, "subtitleSummary", rec.subtitleSummary);
        DiagnosticHistory.put(obj, "subtitleMode", rec.subtitleMode);
        DiagnosticHistory.put(obj, "modeChanges", rec.modeChanges);
        DiagnosticHistory.put(obj, "stallEvents", rec.stallEvents);
        DiagnosticHistory.put(obj, "batteryStartPct", rec.batteryStartPct);
        DiagnosticHistory.put(obj, "batteryEndPct", rec.batteryEndPct);
        if (rec.batteryStartPct != null && rec.batteryEndPct != null) {
            DiagnosticHistory.put(obj, "batteryDrainPct", Math.max(0.0, rec.batteryStartPct - rec.batteryEndPct));
        }
        DiagnosticHistory.put(obj, "batteryTempPeakC", rec.batteryTempPeakC);
        DiagnosticHistory.put(obj, "plugged", rec.plugged);
        DiagnosticHistory.put(obj, "thermalPeak", rec.thermalPeak >= 0 ? rec.thermalPeak : null);
        DiagnosticHistory.put(obj, "ramAvailMinBytes", rec.ramAvailMinBytes < Long.MAX_VALUE ? rec.ramAvailMinBytes : null);
        DiagnosticHistory.put(obj, "swapFreeMinKiB", rec.swapFreeMinKiB < Long.MAX_VALUE ? rec.swapFreeMinKiB : null);
        DiagnosticHistory.put(obj, "combinedPssPeakKiB", rec.combinedPssPeakKiB >= 0L ? rec.combinedPssPeakKiB : null);
        DiagnosticHistory.put(obj, "combinedSwapPssPeakKiB", rec.combinedSwapPssPeakKiB >= 0L ? rec.combinedSwapPssPeakKiB : null);
        DiagnosticHistory.put(obj, "verdict", lowMem ? "Throttled" : verdict);
        return obj;
    }
}
