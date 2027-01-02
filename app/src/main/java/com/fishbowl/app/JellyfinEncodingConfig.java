package com.fishbowl.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.fishbowl.app.core.AppPaths;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class JellyfinEncodingConfig {
    private static final String TAG = "JellyfinEncodingConfig";
    private static final String PREF_NAME = "fishbowl_transcoding";
    private static final String KEY_LEGACY_MOBILE_MIGRATED = "mobile_playback_defaults_v1";
    private static final String KEY_EXP_MC_ENABLED = "exp_mc_enabled";
    private static final String KEY_EXP_HDR_TONEMAP_ENC = "exp_hdr_tonemap_enc_enabled";
    private static final String KEY_EXP_MC_DECODERS = "exp_mc_decoders";
    private static final String KEY_EXP_MC_ENCODERS = "exp_mc_encoders";
    private static final String KEY_EXP_MC_FFMPEG_SIG = "exp_mc_ffmpeg_sig";
    private static final String KEY_EXP_MC_CAP_FP = "exp_mc_cap_fingerprint";
    private static final String KEY_EXP_MC_VERIFIED_AT = "exp_mc_verified_at_ms";
    private static final String KEY_LAST_HW_FALLBACK = "last_hw_fallback_reason";
    private static final String KEY_SHIFT_MODE = "transcode_shift_mode";
    private static final String KEY_LAST_SHIFT_MS = "transcode_last_shift_ms";
    private static final String KEY_LAST_SHIFT_NOTE = "transcode_last_shift_note";
    private static final String KEY_NEEDS_HW_REVERIFY = "needs_hw_reverify";
    private static final String KEY_RUNTIME_APPLY_STATE = "hw_fallback_apply_state";
    private static final String KEY_PENDING_SW_RESTART = "pending_sw_restart";
    private static final String KEY_LAST_FALLBACK_RESTART_MS = "last_fallback_restart_ms";
    private static final String KEY_FALLBACK_RESTART_COUNT = "fallback_restart_count";
    private static final String KEY_FALLBACK_RESTART_WINDOW_MS = "fallback_restart_window_ms";
    private static final String KEY_LAST_PENDING_RETRY_MS = "last_pending_sw_retry_ms";
    private static final String KEY_HW_COOLDOWN_UNTIL_MS = "hw_temp_cooldown_until_ms";
    private static final long AUTO_SHIFT_COOLDOWN_MS = 180_000L;
    static final long FALLBACK_RESTART_COOLDOWN_MS = 10L * 60_000L;
    static final long FALLBACK_RESTART_WINDOW_MS = 60L * 60_000L;
    static final int MAX_FALLBACK_RESTARTS_PER_HOUR = 2;
    private static final long PENDING_RETRY_INTERVAL_MS = 60_000L;

    public static final String APPLY_OFFLINE = "applied_offline";
    public static final String APPLY_LIVE = "applied_live";
    public static final String APPLY_RESTARTING = "restarting";
    public static final String APPLY_DEFERRED = "restart_deferred_active_clients";
    public static final String APPLY_SKIPPED_LOOP = "restart_skipped_loop_guard";
    public static final String APPLY_PENDING_RESTART = "pending_restart";

    enum FallbackApplyAction {
        APPLIED_OFFLINE,
        APPLIED_LIVE,
        RESTART_NOW,
        DEFERRED_ACTIVE_CLIENTS,
        SKIPPED_LOOP_GUARD
    }

    public static final String SHIFT_AUTO = "auto";
    public static final String SHIFT_HW = "hw";
    public static final String SHIFT_SW = "sw";

    public static final String MODE_AUTO = "auto";
    public static final String HW_ACCEL_NONE = "none";
    public static final String HW_ACCEL_MEDIACODEC = "mediacodec";
    public static final String HW_ACCEL_V4L2M2M = "v4l2m2m";

    public static String getShiftMode(Context context) {
        if (context == null) return SHIFT_SW;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String saved = prefs.getString(KEY_SHIFT_MODE, "");
        if (SHIFT_AUTO.equals(saved) || SHIFT_HW.equals(saved) || SHIFT_SW.equals(saved)) {
            return saved;
        }
        return prefs.getBoolean(KEY_EXP_MC_ENABLED, false) ? SHIFT_HW : SHIFT_SW;
    }

    /**
     * Pure formatter returning a compact engine badge showing HW or SW even when AUTO is active.
     */
    public static String formatEngineBadge(String shiftMode, String hwAccelMode) {
        boolean hwActive = HW_ACCEL_MEDIACODEC.equalsIgnoreCase(hwAccelMode);
        if (SHIFT_AUTO.equals(shiftMode)) {
            return hwActive ? "AUTO → HW" : "AUTO → SW";
        }
        if (SHIFT_HW.equals(shiftMode)) {
            return hwActive ? "HW" : "SW";
        }
        return "SW";
    }

    public static String getActiveEngineBadgeText(Context context) {
        if (context == null) return "SW";
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        return formatEngineBadge(getShiftMode(context), prefs.getString("hw_accel_mode", HW_ACCEL_NONE));
    }

    public static boolean isActiveEngineHw(Context context) {
        if (context == null) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        return HW_ACCEL_MEDIACODEC.equalsIgnoreCase(prefs.getString("hw_accel_mode", HW_ACCEL_NONE))
                && !SHIFT_SW.equals(getShiftMode(context));
    }

    public static String getLastShiftNote(Context context) {
        if (context == null) return "";
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_SHIFT_NOTE, "");
    }

    public static long getVerifiedAtMs(Context context) {
        if (context == null) return 0L;
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_EXP_MC_VERIFIED_AT, 0L);
    }

    public static boolean isVerifiedForCurrentFfmpeg(Context context) {
        if (context == null) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        if (!com.fishbowl.app.core.NativeRuntimeCandidate.hasMediaCodecBackend(AppPaths.getPrefixDir())) {
            return false;
        }
        String storedSig = prefs.getString(KEY_EXP_MC_FFMPEG_SIG, "");
        File ffmpeg = com.fishbowl.app.core.NativeExecutables.resolveFfmpegExecutable(context, AppPaths.getPrefixDir());
        String currentSig = com.fishbowl.app.core.HardwareAccelerationPolicy.ffmpegSignature(ffmpeg);
        if (storedSig.isEmpty() || !storedSig.equals(currentSig)) return false;
        String storedFp = prefs.getString(KEY_EXP_MC_CAP_FP, "");
        if (!storedFp.isEmpty()) {
            String currentFp = com.fishbowl.app.core.HardwareAccelerationPolicy.currentCapabilityFingerprint(
                    context, AppPaths.getPrefixDir());
            if (!currentFp.isEmpty() && !storedFp.equals(currentFp)) return false;
        }
        String dec = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_DECODERS, ""));
        String enc = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_ENCODERS, ""));
        return !dec.isEmpty() || !enc.isEmpty();
    }

    public static synchronized boolean setManualSoftwareMode(Context context) {
        if (context == null) return false;
        JellyfinController jc = JellyfinController.getInstance();
        boolean serverRunning = jc != null && jc.isRunning();
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putString(KEY_SHIFT_MODE, SHIFT_SW)
                .putBoolean(KEY_EXP_MC_ENABLED, false)
                .putString("hw_accel_mode", HW_ACCEL_NONE)
                .putString(KEY_LAST_SHIFT_NOTE, "Manual software mode")
                .putBoolean(KEY_PENDING_SW_RESTART, false)
                .putString(KEY_RUNTIME_APPLY_STATE, serverRunning ? APPLY_PENDING_RESTART : APPLY_OFFLINE)
                .apply();
        EncodingOptions opts = loadEncodingConfig(context);
        opts.hardwareAccelerationType = HW_ACCEL_NONE;
        opts.enableHardwareEncoding = false;
        opts.allowHevcEncoding = false;
        opts.allowAv1Encoding = false;
        boolean ok = saveEncodingXml(opts);
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();
        return ok;
    }

    /**
     * Pushes the requested encoding mode to a running Jellyfin server via its authenticated
     * live HTTP API (must be called off the main thread).
     */
    public static boolean syncLiveModeIfRunning(Context context, String hwAccelType,
                                                boolean enableHardwareEncoding,
                                                boolean allowHevcEncoding,
                                                boolean allowAv1Encoding) {
        return syncLiveModeIfRunning(context, hwAccelType, enableHardwareEncoding,
                allowHevcEncoding, allowAv1Encoding, false);
    }

    public static boolean syncLiveModeIfRunning(Context context, String hwAccelType,
                                                boolean enableHardwareEncoding,
                                                boolean allowHevcEncoding,
                                                boolean allowAv1Encoding,
                                                boolean disableHwDecodingOnly) {
        return syncLiveModeIfRunning(context, hwAccelType, enableHardwareEncoding,
                allowHevcEncoding, allowAv1Encoding, disableHwDecodingOnly, null);
    }

    public static boolean syncLiveModeIfRunning(Context context, String hwAccelType,
                                                boolean enableHardwareEncoding,
                                                boolean allowHevcEncoding,
                                                boolean allowAv1Encoding,
                                                boolean disableHwDecodingOnly,
                                                List<String> restoreDecodingCodecs) {
        if (context == null) return false;
        JellyfinController jc = JellyfinController.getInstance();
        if (jc == null || !jc.isRunning()) return false;
        com.fishbowl.app.jellyfin.JellyfinApiClient.ApiResult<Boolean> res =
                com.fishbowl.app.jellyfin.JellyfinApiClient.applyLiveEncodingMode(
                        context, hwAccelType, enableHardwareEncoding, allowHevcEncoding,
                        allowAv1Encoding, disableHwDecodingOnly, restoreDecodingCodecs);
        boolean ok = res.getSuccess() && Boolean.TRUE.equals(res.getData());
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        if (ok) {
            prefs.edit()
                    .putBoolean(KEY_PENDING_SW_RESTART, false)
                    .putString(KEY_RUNTIME_APPLY_STATE, APPLY_LIVE)
                    .apply();
        } else if (HW_ACCEL_NONE.equalsIgnoreCase(hwAccelType)) {
            prefs.edit()
                    .putBoolean(KEY_PENDING_SW_RESTART, true)
                    .putString(KEY_RUNTIME_APPLY_STATE, APPLY_PENDING_RESTART)
                    .apply();
        }
        return ok;
    }

    public static synchronized boolean setShiftModeWithVerified(
            Context context, String shiftMode,
            com.fishbowl.app.core.HardwareAccelerationPolicy.SelfCheckResult check) {
        if (context == null) return false;
        String target = SHIFT_AUTO.equals(shiftMode) ? SHIFT_AUTO : SHIFT_HW;
        if (check != null && check.hasAnyVerified()) {
            if (!enableVerifiedMediaCodec(context, check)) return false;
        } else if (!isVerifiedForCurrentFfmpeg(context)) {
            return false;
        }
        JellyfinController jc = JellyfinController.getInstance();
        boolean serverRunning = jc != null && jc.isRunning();
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = prefs.edit()
                .putString(KEY_SHIFT_MODE, target)
                .putBoolean(KEY_EXP_MC_ENABLED, true)
                .putString("hw_accel_mode", HW_ACCEL_MEDIACODEC)
                .putString(KEY_LAST_SHIFT_NOTE, SHIFT_AUTO.equals(target) ? "Auto mode active (HW when healthy)" : "Manual hardware mode")
                .putString(KEY_RUNTIME_APPLY_STATE, serverRunning ? APPLY_PENDING_RESTART : APPLY_OFFLINE);
        clearStaleFallbackStateLocked(ed);
        ed.apply();
        EncodingOptions opts = loadEncodingConfig(context);
        String enc = prefs.getString(KEY_EXP_MC_ENCODERS, "");
        String dec = prefs.getString(KEY_EXP_MC_DECODERS, "");
        List<String> verifiedDec = decodingCodecListFromVerified(dec);
        opts.hardwareAccelerationType = HW_ACCEL_MEDIACODEC;
        opts.enableHardwareEncoding = !enc.isEmpty();
        opts.allowHevcEncoding = enc.contains("hevc_mediacodec");
        if (shouldBackfillDecodingCodecs(opts.hardwareDecodingCodecs, 0L, verifiedDec)) {
            opts.hardwareDecodingCodecs = verifiedDec;
            opts.hardwareDecodingCodecsExplicit = true;
        }
        boolean ok = saveEncodingXml(opts);
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();
        return ok;
    }

    public static boolean needsHwReverify(Context context) {
        if (context == null) return false;
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_NEEDS_HW_REVERIFY, false);
    }

    public static void clearNeedsHwReverify(Context context) {
        if (context == null) return;
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_NEEDS_HW_REVERIFY)
                .apply();
    }

    /**
     * Pure decision for AUTO shifting between HW (mediacodec) and SW (none).
     * Empirical SM6450 measurements show NDK MediaCodec async uses ~87-95% CPU and ~87-91 MiB RAM
     * versus libx264 SW using ~616-664% CPU (68-74 C) and ~243 MiB RAM. Shifting HW -> SW on heat
     * or low memory makes both thermals and RAM pressure strictly worse, so verified AUTO always
     * prefers HW (unsupported/HDR codecs and runtime failures still fall back to SW safely).
     */
    static String decideAutoShiftTarget(int thermalStatus, long totalRamBytes, long availRamBytes, boolean lowMemory) {
        return SHIFT_HW;
    }

    public static synchronized String evaluateAutoShift(Context context, int activeTranscodeCount,
                                                        int thermalStatus, long totalRamBytes,
                                                        long availRamBytes, boolean lowMemory, long nowMs) {
        if (context == null || activeTranscodeCount > 0) return "";
        if (!SHIFT_AUTO.equals(getShiftMode(context))) return "";
        if (!isVerifiedForCurrentFfmpeg(context)) return "";

        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        long lastShiftMs = prefs.getLong(KEY_LAST_SHIFT_MS, 0L);
        if (lastShiftMs > 0L && nowMs - lastShiftMs < AUTO_SHIFT_COOLDOWN_MS) return "";

        String desired = decideAutoShiftTarget(thermalStatus, totalRamBytes, availRamBytes, lowMemory);
        if (desired.isEmpty()) return "";

        EncodingOptions opts = loadEncodingConfig(context);
        boolean currentlyHw = HW_ACCEL_MEDIACODEC.equalsIgnoreCase(opts.hardwareAccelerationType);
        if (SHIFT_SW.equals(desired) && !currentlyHw) return "";
        if (SHIFT_HW.equals(desired) && currentlyHw) return "";

        String stamp = new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new java.util.Date(nowMs));
        boolean constrained = lowMemory || thermalStatus >= 2
                || (totalRamBytes > 0L && availRamBytes >= 0L && availRamBytes < 384L * 1024L * 1024L);
        String reason = SHIFT_HW.equals(desired)
                ? (constrained ? "lower CPU/RAM via HW" : "healthy HW available")
                : "fallback";
        String note = stamp + " · Auto shifted to " + desired.toUpperCase(Locale.US) + " (" + reason + ")";
        String enc = prefs.getString(KEY_EXP_MC_ENCODERS, "");
        String dec = prefs.getString(KEY_EXP_MC_DECODERS, "");
        List<String> verifiedDec = decodingCodecListFromVerified(dec);
        long cooldownUntil = prefs.getLong(KEY_HW_COOLDOWN_UNTIL_MS, 0L);
        opts.hardwareAccelerationType = SHIFT_HW.equals(desired) ? HW_ACCEL_MEDIACODEC : HW_ACCEL_NONE;
        opts.enableHardwareEncoding = SHIFT_HW.equals(desired) && !enc.isEmpty();
        opts.allowHevcEncoding = SHIFT_HW.equals(desired) && enc.contains("hevc_mediacodec");
        if (SHIFT_HW.equals(desired)
                && shouldBackfillDecodingCodecs(opts.hardwareDecodingCodecs, cooldownUntil, verifiedDec)) {
            opts.hardwareDecodingCodecs = verifiedDec;
            opts.hardwareDecodingCodecsExplicit = true;
        }
        if (!saveEncodingXml(opts)) return "";

        prefs.edit()
                .putLong(KEY_LAST_SHIFT_MS, nowMs)
                .putString(KEY_LAST_SHIFT_NOTE, note)
                .putString("hw_accel_mode", opts.hardwareAccelerationType)
                .apply();
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();
        org.json.JSONObject evt = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("transcode_mode_shifted");
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "target", desired);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "reason", reason);
        com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(context, evt);
        Log.i(TAG, note);
        return desired;
    }

    public static boolean isOptInMediaCodecActive(Context context) {
        if (context == null) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_EXP_MC_ENABLED, false)) return false;
        File prefix = AppPaths.getPrefixDir();
        if (!com.fishbowl.app.core.NativeRuntimeCandidate.hasMediaCodecBackend(prefix)) return false;
        String storedSig = prefs.getString(KEY_EXP_MC_FFMPEG_SIG, "");
        File ffmpeg = com.fishbowl.app.core.NativeExecutables.resolveFfmpegExecutable(context, AppPaths.getPrefixDir());
        String currentSig = com.fishbowl.app.core.HardwareAccelerationPolicy.ffmpegSignature(ffmpeg);
        if (storedSig.isEmpty() || !storedSig.equals(currentSig)) return false;
        String storedFp = prefs.getString(KEY_EXP_MC_CAP_FP, "");
        if (!storedFp.isEmpty()) {
            String currentFp = com.fishbowl.app.core.HardwareAccelerationPolicy.currentCapabilityFingerprint(
                    context, AppPaths.getPrefixDir());
            if (!currentFp.isEmpty() && !storedFp.equals(currentFp)) return false;
        }
        String dec = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_DECODERS, ""));
        String enc = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_ENCODERS, ""));
        return !dec.isEmpty() || !enc.isEmpty();
    }

    public static String getVerifiedMediaCodecSummary(Context context) {
        if (context == null) return "";
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String dec = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_DECODERS, ""));
        String enc = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_ENCODERS, ""));
        if (dec.isEmpty() && enc.isEmpty()) return "none";
        return "dec=" + (dec.isEmpty() ? "none" : dec) + " · enc=" + (enc.isEmpty() ? "none" : enc);
    }

    public static String getLastHwFallbackReason(Context context) {
        if (context == null) return "";
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_HW_FALLBACK, "");
    }

    public static String getRuntimeApplyState(Context context) {
        if (context == null) return "";
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_RUNTIME_APPLY_STATE, "");
    }

    public static boolean isPendingSoftwareRestart(Context context) {
        if (context == null) return false;
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_PENDING_SW_RESTART, false);
    }

    public static String formatFallbackApplyLabel(String applyState) {
        if (APPLY_LIVE.equals(applyState)) return "applied live";
        if (APPLY_OFFLINE.equals(applyState)) return "offline (next start SW)";
        if (APPLY_RESTARTING.equals(applyState)) return "restarting to apply SW";
        if (APPLY_DEFERRED.equals(applyState)) return "pending restart (active playback)";
        if (APPLY_SKIPPED_LOOP.equals(applyState)) return "pending restart (loop guard)";
        if (APPLY_PENDING_RESTART.equals(applyState)) return "pending restart";
        return "";
    }

    static String resolveFallbackShiftMode(String currentShiftMode) {
        return SHIFT_AUTO.equals(currentShiftMode) ? SHIFT_AUTO : SHIFT_SW;
    }

    static FallbackApplyAction decideFallbackApplyAction(
            boolean serverRunning, boolean liveApiUpdated, int activePlaybackCount,
            long nowMs, long lastFallbackRestartMs, int restartsInWindow, long windowStartMs) {
        if (!serverRunning) return FallbackApplyAction.APPLIED_OFFLINE;
        if (liveApiUpdated) return FallbackApplyAction.APPLIED_LIVE;
        int effectiveCount = (windowStartMs <= 0L || nowMs - windowStartMs >= FALLBACK_RESTART_WINDOW_MS)
                ? 0 : restartsInWindow;
        if (effectiveCount >= MAX_FALLBACK_RESTARTS_PER_HOUR) {
            return FallbackApplyAction.SKIPPED_LOOP_GUARD;
        }
        if (lastFallbackRestartMs > 0L && nowMs - lastFallbackRestartMs < FALLBACK_RESTART_COOLDOWN_MS) {
            return FallbackApplyAction.SKIPPED_LOOP_GUARD;
        }
        if (activePlaybackCount > 0) {
            return FallbackApplyAction.DEFERRED_ACTIVE_CLIENTS;
        }
        return FallbackApplyAction.RESTART_NOW;
    }

    public static boolean applyOptInEnv(Context context, java.util.Map<String, String> env, File prefix) {
        if (context == null) {
            com.fishbowl.app.core.NativeRuntimeCandidate.applySafeEnvironment(env, prefix);
            return false;
        }
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        boolean active = isOptInMediaCodecActive(context);
        boolean allowHdrTonemapEnc = active
                && prefs.getBoolean(KEY_EXP_HDR_TONEMAP_ENC, false)
                && prefs.getLong(KEY_HW_COOLDOWN_UNTIL_MS, 0L) <= 0L;
        String dec = active ? prefs.getString(KEY_EXP_MC_DECODERS, "") : "";
        String enc = active ? prefs.getString(KEY_EXP_MC_ENCODERS, "") : "";
        boolean enabled = com.fishbowl.app.core.NativeRuntimeCandidate.applyEnvironment(
                env, prefix, active, dec, enc, allowHdrTonemapEnc);
        if (enabled) {
            SharedPreferences.Editor ed = prefs.edit()
                    .putString(KEY_RUNTIME_APPLY_STATE, APPLY_LIVE);
            clearStaleFallbackStateLocked(ed);
            ed.apply();
            List<String> verifiedDec = decodingCodecListFromVerified(dec);
            if (!verifiedDec.isEmpty()) {
                EncodingOptions opts = loadEncodingConfig(context);
                if (HW_ACCEL_MEDIACODEC.equalsIgnoreCase(opts.hardwareAccelerationType)
                        && shouldBackfillDecodingCodecs(opts.hardwareDecodingCodecs, 0L, verifiedDec)) {
                    opts.hardwareDecodingCodecs = verifiedDec;
                    opts.hardwareDecodingCodecsExplicit = true;
                    saveEncodingXml(opts);
                    Log.i(TAG, "Backfilled empty HardwareDecodingCodecs allowlist: " + verifiedDec);
                }
            }
        } else if (prefs.getBoolean(KEY_EXP_MC_ENABLED, false)) {
            Log.w(TAG, "Opt-in MediaCodec invalidated (runtime/ffmpeg changed); falling back to software and scheduling background re-verify.");
            String shift = getShiftMode(context);
            if (SHIFT_HW.equals(shift) || SHIFT_AUTO.equals(shift)) {
                prefs.edit().putBoolean(KEY_NEEDS_HW_REVERIFY, true).apply();
            }
            fallbackToSoftware(context, "mediacodec", "runtime_or_ffmpeg_changed");
        }
        return enabled;
    }

    private static void clearStaleFallbackStateLocked(SharedPreferences.Editor ed) {
        COMBO_FAILURE_CACHE.clear();
        ed.putBoolean(KEY_PENDING_SW_RESTART, false)
                .remove(KEY_LAST_HW_FALLBACK)
                .remove(KEY_NEEDS_HW_REVERIFY)
                .remove(KEY_LAST_FALLBACK_RESTART_MS)
                .remove(KEY_FALLBACK_RESTART_COUNT)
                .remove(KEY_FALLBACK_RESTART_WINDOW_MS)
                .remove(KEY_LAST_PENDING_RETRY_MS)
                .remove(KEY_HW_COOLDOWN_UNTIL_MS);
    }

    private static final com.fishbowl.app.core.HybridTranscodePolicy.ComboFailureCache COMBO_FAILURE_CACHE =
            new com.fishbowl.app.core.HybridTranscodePolicy.ComboFailureCache(
                    com.fishbowl.app.core.HybridTranscodePolicy.DEFAULT_FAILURE_COOLDOWN_MS);

    public static void recordMediaCodecSuccess(String inputVcodec, String outputVcodec) {
        if (inputVcodec != null && inputVcodec.toLowerCase(Locale.US).endsWith("_mediacodec")) {
            COMBO_FAILURE_CACHE.recordSuccess(inputVcodec + ":decoder");
        }
        if (outputVcodec != null && outputVcodec.toLowerCase(Locale.US).endsWith("_mediacodec")) {
            COMBO_FAILURE_CACHE.recordSuccess(outputVcodec + ":encoder");
        }
    }

    /**
     * Single-stage hybrid fallback entry point: prefers disabling only the failing stage
     * (HEVC encode -> H.264 HW encode -> HW decode + SW encode -> full SW) live via API,
     * preserving verified allowlists on transient resource exhaustion and capping retries.
     */
    public static synchronized void fallbackFromMediaCodecFailure(
            Context context, String failingCodec, String failedStage,
            String reason, String failurePhase) {
        if (context == null) return;
        String safeCodec = (failingCodec == null || failingCodec.isEmpty()) ? "mediacodec" : failingCodec.toLowerCase(Locale.US);
        String safeStage = (failedStage == null || failedStage.isEmpty()) ? "unknown" : failedStage.toLowerCase(Locale.US);
        String safeReason = (reason == null || reason.isEmpty()) ? "runtime_error" : reason;
        com.fishbowl.app.core.HybridTranscodePolicy.FailurePhase phase =
                com.fishbowl.app.core.HybridTranscodePolicy.FailurePhase.UNKNOWN;
        if (failurePhase != null) {
            for (com.fishbowl.app.core.HybridTranscodePolicy.FailurePhase p
                    : com.fishbowl.app.core.HybridTranscodePolicy.FailurePhase.values()) {
                if (p.id.equalsIgnoreCase(failurePhase)) { phase = p; break; }
            }
        }
        long nowMs = System.currentTimeMillis();
        int count = COMBO_FAILURE_CACHE.recordFailure(safeCodec + ":" + safeStage, phase, nowMs);

        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String verifiedDec = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_DECODERS, ""));
        String verifiedEnc = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_ENCODERS, ""));
        EncodingOptions opts = loadEncodingConfig(context);

        com.fishbowl.app.core.HybridTranscodePolicy.FallbackPlan plan =
                com.fishbowl.app.core.HybridTranscodePolicy.planFallback(
                        safeCodec, safeStage, phase, count,
                        verifiedEnc.contains("h264_mediacodec"),
                        opts.allowHevcEncoding,
                        !verifiedDec.isEmpty(),
                        opts.enableHardwareEncoding);

        if (plan.action == com.fishbowl.app.core.HybridTranscodePolicy.FallbackStageAction.NO_FALLBACK_CORRUPT_MEDIA) {
            Log.w(TAG, "Skipping HW fallback for corrupt/unreadable media (" + safeCodec + ", " + phase.id + ")");
            return;
        }

        if (plan.action == com.fishbowl.app.core.HybridTranscodePolicy.FallbackStageAction.FULL_SW_FALLBACK) {
            fallbackToSoftware(context, safeCodec, safeReason + ":" + phase.id);
            return;
        }

        String stamp = new java.text.SimpleDateFormat("MMM d HH:mm", Locale.US).format(new java.util.Date(nowMs));
        String noteStamp = new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new java.util.Date(nowMs));
        opts.hardwareAccelerationType = plan.targetHwAccelType;
        opts.enableHardwareEncoding = plan.enableHardwareEncoding;
        opts.allowHevcEncoding = plan.allowHevcEncoding;
        opts.allowAv1Encoding = plan.allowAv1Encoding;
        if (plan.disableHardwareDecodingOnly) {
            opts.hardwareDecodingCodecs = new java.util.ArrayList<>();
            opts.hardwareDecodingCodecsExplicit = true;
        }
        saveEncodingXml(opts);
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();

        JellyfinController jc = JellyfinController.getInstance();
        boolean serverRunning = jc != null && jc.isRunning();
        String applyState = APPLY_OFFLINE;
        String applyLabel = "offline";
        if (serverRunning) {
            boolean ok = syncLiveModeIfRunning(context, plan.targetHwAccelType,
                    plan.enableHardwareEncoding, plan.allowHevcEncoding, plan.allowAv1Encoding,
                    plan.disableHardwareDecodingOnly);
            applyState = ok ? APPLY_LIVE : APPLY_PENDING_RESTART;
            applyLabel = ok ? "applied live" : "pending restart";
        }
        SharedPreferences.Editor red = prefs.edit()
                .putString("hw_accel_mode", plan.targetHwAccelType)
                .putString(KEY_RUNTIME_APPLY_STATE, applyState)
                .putString(KEY_LAST_HW_FALLBACK, stamp + " · " + safeCodec + " (" + plan.reason + ", " + phase.id + ")")
                .putString(KEY_LAST_SHIFT_NOTE, noteStamp + " · Hybrid fallback: " + plan.action.id + " (" + applyLabel + ")")
                .putLong(KEY_LAST_SHIFT_MS, nowMs);
        if (plan.action == com.fishbowl.app.core.HybridTranscodePolicy.FallbackStageAction.COOLDOWN_TEMP_SW
                || plan.action == com.fishbowl.app.core.HybridTranscodePolicy.FallbackStageAction.SW_DECODE_HW_ENCODE) {
            red.putLong(KEY_HW_COOLDOWN_UNTIL_MS,
                    nowMs + com.fishbowl.app.core.HybridTranscodePolicy.DEFAULT_FAILURE_COOLDOWN_MS);
        }
        red.apply();
        org.json.JSONObject evt = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("hw_fallback_stage");
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "codec", safeCodec);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "stage", safeStage);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "phase", phase.id);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "action", plan.action.id);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "applyState", applyLabel);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "retryCount", count);
        com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(context, evt);
        Log.w(TAG, "Hybrid fallback applied: " + plan.action.id + " (" + plan.reason + ", " + applyLabel + ")");
    }

    static boolean shouldRestoreHardwareAfterCooldown(
            String shiftMode, boolean verified, long cooldownUntilMs, int activeTranscodeCount, long nowMs) {
        return activeTranscodeCount <= 0
                && cooldownUntilMs > 0L
                && nowMs >= cooldownUntilMs
                && !SHIFT_SW.equals(shiftMode)
                && verified;
    }

    static boolean shouldBackfillDecodingCodecs(
            List<String> currentDec, long cooldownUntilMs, List<String> verifiedDec) {
        return (currentDec == null || currentDec.isEmpty())
                && cooldownUntilMs <= 0L
                && verifiedDec != null && !verifiedDec.isEmpty();
    }

    public static List<String> getVerifiedDecodingCodecs(Context context) {
        if (context == null) return Collections.emptyList();
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        if (prefs.getLong(KEY_HW_COOLDOWN_UNTIL_MS, 0L) > 0L) {
            return Collections.emptyList();
        }
        String dec = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_DECODERS, ""));
        return decodingCodecListFromVerified(dec);
    }

    /** Maps verified `*_mediacodec` decoder names to Jellyfin `HardwareDecodingCodecs` ids. */
    public static List<String> decodingCodecListFromVerified(String verifiedDecCsv) {
        List<String> out = new ArrayList<>();
        String sanitized = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(verifiedDecCsv);
        if (sanitized.isEmpty()) return out;
        String lower = sanitized.toLowerCase(Locale.US);
        if (lower.contains("h264")) out.add("h264");
        if (lower.contains("hevc")) out.add("hevc");
        return out;
    }

    /**
     * Restores verified hardware acceleration after a transient resource-exhaustion cooldown expires,
     * in both AUTO and manual HW modes, without interrupting active transcodes.
     */
    public static synchronized boolean restoreHardwareAfterCooldownIfDue(
            Context context, int activeTranscodeCount, long nowMs) {
        if (context == null || activeTranscodeCount > 0) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        long untilMs = prefs.getLong(KEY_HW_COOLDOWN_UNTIL_MS, 0L);
        if (untilMs <= 0L || nowMs < untilMs) return false;
        String shift = getShiftMode(context);
        boolean verified = isVerifiedForCurrentFfmpeg(context);
        if (!shouldRestoreHardwareAfterCooldown(shift, verified, untilMs, activeTranscodeCount, nowMs)) {
            prefs.edit().remove(KEY_HW_COOLDOWN_UNTIL_MS).apply();
            return false;
        }
        String enc = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_ENCODERS, ""));
        String dec = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_DECODERS, ""));
        List<String> restoredDec = decodingCodecListFromVerified(dec);
        EncodingOptions opts = loadEncodingConfig(context);
        opts.hardwareAccelerationType = HW_ACCEL_MEDIACODEC;
        opts.enableHardwareEncoding = !enc.isEmpty();
        opts.allowHevcEncoding = enc.contains("hevc_mediacodec");
        if (!restoredDec.isEmpty()) {
            opts.hardwareDecodingCodecs = restoredDec;
            opts.hardwareDecodingCodecsExplicit = true;
        }
        if (!saveEncodingXml(opts)) return false;
        JellyfinController jc = JellyfinController.getInstance();
        boolean serverRunning = jc != null && jc.isRunning();
        boolean liveOk = !serverRunning || syncLiveModeIfRunning(context, HW_ACCEL_MEDIACODEC,
                opts.enableHardwareEncoding, opts.allowHevcEncoding, false, false,
                restoredDec.isEmpty() ? null : restoredDec);
        String stamp = new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new java.util.Date(nowMs));
        if (serverRunning && !liveOk) {
            prefs.edit()
                    .putString(KEY_RUNTIME_APPLY_STATE, APPLY_PENDING_RESTART)
                    .putString(KEY_LAST_SHIFT_NOTE, stamp + " · HW restore retry pending (live API unavailable)")
                    .apply();
            Log.w(TAG, "Deferred HW cooldown restore because live API update failed.");
            return false;
        }
        prefs.edit()
                .remove(KEY_HW_COOLDOWN_UNTIL_MS)
                .putString("hw_accel_mode", HW_ACCEL_MEDIACODEC)
                .putString(KEY_RUNTIME_APPLY_STATE, serverRunning ? APPLY_LIVE : APPLY_OFFLINE)
                .putString(KEY_LAST_SHIFT_NOTE, stamp + " · Restored HW after transient cooldown ("
                        + (serverRunning ? "applied live" : "next start HW") + ")")
                .apply();
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();
        Log.i(TAG, "Restored HW after transient resource-exhaustion cooldown (running=" + serverRunning + ", live=" + liveOk + ").");
        return true;
    }

    public static synchronized boolean enableVerifiedMediaCodec(
            Context context, com.fishbowl.app.core.HardwareAccelerationPolicy.SelfCheckResult check) {
        if (context == null || check == null || !check.hasAnyVerified()) return false;
        String dec = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                String.join(",", check.verifiedDecoders));
        String enc = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                String.join(",", check.verifiedEncoders));
        if (dec.isEmpty() && enc.isEmpty()) return false;
        if (!com.fishbowl.app.core.NativeRuntimeCandidate.hasMediaCodecBackend(AppPaths.getPrefixDir())) {
            return false;
        }
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = prefs.edit()
                .putBoolean(KEY_EXP_MC_ENABLED, true)
                .putString(KEY_EXP_MC_DECODERS, dec)
                .putString(KEY_EXP_MC_ENCODERS, enc)
                .putString(KEY_EXP_MC_FFMPEG_SIG, check.ffmpegSignature)
                .putString(KEY_EXP_MC_CAP_FP, check.capabilityFingerprint)
                .putLong(KEY_EXP_MC_VERIFIED_AT, System.currentTimeMillis())
                .putString("hw_accel_mode", HW_ACCEL_MEDIACODEC);
        clearStaleFallbackStateLocked(ed);
        ed.apply();
        EncodingOptions opts = loadEncodingConfig(context);
        opts.hardwareAccelerationType = HW_ACCEL_MEDIACODEC;
        opts.enableHardwareEncoding = !enc.isEmpty();
        opts.allowHevcEncoding = enc.contains("hevc_mediacodec");
        List<String> restoredDec = decodingCodecListFromVerified(dec);
        if (!restoredDec.isEmpty()) {
            opts.hardwareDecodingCodecs = restoredDec;
            opts.hardwareDecodingCodecsExplicit = true;
        }
        saveEncodingXml(opts);
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();
        Log.i(TAG, "Enabled opt-in MediaCodec (dec=" + dec + ", enc=" + enc + "). Restart server to apply env.");
        return true;
    }

    public static boolean isHdrTonemapEncodeOptIn(Context context) {
        if (context == null) return false;
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_EXP_HDR_TONEMAP_ENC, false);
    }

    public static void setHdrTonemapEncodeOptIn(Context context, boolean enabled) {
        if (context == null) return;
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_EXP_HDR_TONEMAP_ENC, enabled)
                .apply();
    }

    public static synchronized void disableMediaCodec(Context context) {
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putBoolean(KEY_EXP_MC_ENABLED, false)
                .putBoolean(KEY_EXP_HDR_TONEMAP_ENC, false)
                .putString("hw_accel_mode", HW_ACCEL_NONE)
                .apply();
        EncodingOptions opts = loadEncodingConfig(context);
        opts.hardwareAccelerationType = HW_ACCEL_NONE;
        opts.enableHardwareEncoding = false;
        saveEncodingXml(opts);
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();
    }

    /**
     * Fail-closed automatic fallback when a real MediaCodec transcode/decode fails at runtime.
     * Updates prefs and encoding.xml, then applies SW mode live via authenticated Jellyfin API
     * (restarting only as a loop-guarded last resort when live update fails and no clients are active).
     */
    public static synchronized void fallbackToSoftware(Context context, String failingCodec, String reason) {
        if (context == null) return;
        String safeCodec = (failingCodec == null || failingCodec.isEmpty()) ? "mediacodec" : failingCodec;
        String safeReason = (reason == null || reason.isEmpty()) ? "runtime_error" : reason;
        long nowMs = System.currentTimeMillis();
        String stamp = new java.text.SimpleDateFormat("MMM d HH:mm", Locale.US).format(new java.util.Date(nowMs));
        String noteStamp = new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new java.util.Date(nowMs));

        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        boolean wasActive = prefs.getBoolean(KEY_EXP_MC_ENABLED, false);
        String prevShiftMode = getShiftMode(context);
        String newShiftMode = resolveFallbackShiftMode(prevShiftMode);
        String prevApplyState = prefs.getString(KEY_RUNTIME_APPLY_STATE, "");
        boolean prevPending = prefs.getBoolean(KEY_PENDING_SW_RESTART, false);

        EncodingOptions opts = loadEncodingConfig(context);
        boolean xmlWasHw = HW_ACCEL_MEDIACODEC.equalsIgnoreCase(opts.hardwareAccelerationType);
        boolean changedState = wasActive || xmlWasHw || !newShiftMode.equals(prevShiftMode);
        if (!changedState && APPLY_LIVE.equals(prevApplyState) && !prevPending) {
            return;
        }

        JellyfinController jc = JellyfinController.getInstance();
        boolean serverRunning = jc != null && jc.isRunning();

        SharedPreferences.Editor ed = prefs.edit()
                .putBoolean(KEY_EXP_MC_ENABLED, false)
                .putBoolean(KEY_EXP_HDR_TONEMAP_ENC, false)
                .putString(KEY_EXP_MC_DECODERS, "")
                .putString(KEY_EXP_MC_ENCODERS, "")
                .remove(KEY_NEEDS_HW_REVERIFY)
                .putString(KEY_SHIFT_MODE, newShiftMode)
                .putLong(KEY_LAST_SHIFT_MS, nowMs)
                .putString(KEY_LAST_HW_FALLBACK, stamp + " · " + safeCodec + " (" + safeReason + ")")
                .putString("hw_accel_mode", HW_ACCEL_NONE);
        if (!serverRunning) {
            ed.putBoolean(KEY_PENDING_SW_RESTART, false)
                    .putString(KEY_RUNTIME_APPLY_STATE, APPLY_OFFLINE)
                    .putString(KEY_LAST_SHIFT_NOTE, noteStamp + " · Auto-fell back to SW (" + safeCodec + ": " + safeReason + " · offline)");
        } else {
            ed.putString(KEY_RUNTIME_APPLY_STATE, APPLY_PENDING_RESTART)
                    .putString(KEY_LAST_SHIFT_NOTE, noteStamp + " · Auto-fell back to SW (" + safeCodec + ": " + safeReason + ")");
        }
        ed.apply();

        if (xmlWasHw || opts.enableHardwareEncoding || opts.allowHevcEncoding || opts.allowAv1Encoding) {
            opts.hardwareAccelerationType = HW_ACCEL_NONE;
            opts.enableHardwareEncoding = false;
            opts.allowHevcEncoding = false;
            opts.allowAv1Encoding = false;
            saveEncodingXml(opts);
        }
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();

        final Context appCtx = context.getApplicationContext();
        final boolean shouldLogEvent = changedState;
        if (!serverRunning) {
            if (shouldLogEvent) {
                emitFallbackEvent(appCtx, safeCodec, safeReason, APPLY_OFFLINE, false);
            }
            return;
        }

        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            new Thread(() -> applySoftwareFallbackToRunningServer(
                    appCtx, safeCodec, safeReason, noteStamp, nowMs, shouldLogEvent),
                    "fb-sw-fallback").start();
            return;
        }
        applySoftwareFallbackToRunningServer(appCtx, safeCodec, safeReason, noteStamp, nowMs, shouldLogEvent);
    }

    private static void applySoftwareFallbackToRunningServer(
            Context context, String safeCodec, String safeReason,
            String noteStamp, long nowMs, boolean emitEvent) {
        JellyfinController jc = JellyfinController.getInstance();
        boolean serverRunning = jc != null && jc.isRunning();
        boolean liveOk = false;
        String liveErr = "";
        if (serverRunning) {
            com.fishbowl.app.jellyfin.JellyfinApiClient.ApiResult<Boolean> liveRes =
                    com.fishbowl.app.jellyfin.JellyfinApiClient.applyLiveSoftwareEncodingFallback(context);
            liveOk = liveRes.getSuccess() && Boolean.TRUE.equals(liveRes.getData());
            if (!liveOk) {
                liveErr = liveRes.getErrorMessage();
            }
        }

        int activePlayback = 0;
        if (serverRunning && !liveOk) {
            activePlayback = countActivePlaybackSessions(context);
        }

        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        long lastRestartMs = prefs.getLong(KEY_LAST_FALLBACK_RESTART_MS, 0L);
        int restartsInWindow = prefs.getInt(KEY_FALLBACK_RESTART_COUNT, 0);
        long windowStartMs = prefs.getLong(KEY_FALLBACK_RESTART_WINDOW_MS, 0L);

        FallbackApplyAction action = decideFallbackApplyAction(
                serverRunning, liveOk, activePlayback, nowMs, lastRestartMs, restartsInWindow, windowStartMs);
        String applyState;
        boolean pendingRestart;
        switch (action) {
            case APPLIED_OFFLINE:
                applyState = APPLY_OFFLINE;
                pendingRestart = false;
                break;
            case APPLIED_LIVE:
                applyState = APPLY_LIVE;
                pendingRestart = false;
                break;
            case RESTART_NOW:
                applyState = APPLY_RESTARTING;
                pendingRestart = false;
                break;
            case DEFERRED_ACTIVE_CLIENTS:
                applyState = APPLY_DEFERRED;
                pendingRestart = true;
                break;
            case SKIPPED_LOOP_GUARD:
            default:
                applyState = APPLY_SKIPPED_LOOP;
                pendingRestart = true;
                break;
        }

        String label = formatFallbackApplyLabel(applyState);
        SharedPreferences.Editor ed = prefs.edit()
                .putString(KEY_RUNTIME_APPLY_STATE, applyState)
                .putBoolean(KEY_PENDING_SW_RESTART, pendingRestart)
                .putString(KEY_LAST_SHIFT_NOTE, noteStamp + " · Auto-fell back to SW ("
                        + safeCodec + ": " + safeReason + (label.isEmpty() ? "" : " · " + label) + ")");
        if (action == FallbackApplyAction.RESTART_NOW) {
            int nextCount = (windowStartMs <= 0L || nowMs - windowStartMs >= FALLBACK_RESTART_WINDOW_MS)
                    ? 1 : (restartsInWindow + 1);
            long nextWindowStart = (windowStartMs <= 0L || nowMs - windowStartMs >= FALLBACK_RESTART_WINDOW_MS)
                    ? nowMs : windowStartMs;
            ed.putLong(KEY_LAST_FALLBACK_RESTART_MS, nowMs)
                    .putInt(KEY_FALLBACK_RESTART_COUNT, nextCount)
                    .putLong(KEY_FALLBACK_RESTART_WINDOW_MS, nextWindowStart);
        }
        ed.apply();

        if (action == FallbackApplyAction.RESTART_NOW && jc != null) {
            Log.w(TAG, "Live SW encoding API update failed (" + liveErr + "); restarting idle server once.");
            jc.restart(context);
        } else if (action == FallbackApplyAction.DEFERRED_ACTIVE_CLIENTS) {
            Log.w(TAG, "Live SW encoding API update failed (" + liveErr + "); deferring restart while "
                    + activePlayback + " client(s) active.");
        } else if (action == FallbackApplyAction.SKIPPED_LOOP_GUARD) {
            Log.w(TAG, "Live SW encoding API update failed (" + liveErr + "); restart skipped by loop guard.");
        }

        if (emitEvent || liveOk) {
            emitFallbackEvent(context, safeCodec, safeReason, applyState, liveOk);
        }
    }

    public static void retryPendingSoftwareFallbackIfNeeded(
            Context context, int activePlaybackCount, int activeTranscodes, long nowMs) {
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_PENDING_SW_RESTART, false)) return;
        long lastTry = prefs.getLong(KEY_LAST_PENDING_RETRY_MS, 0L);
        if (lastTry > 0L && nowMs - lastTry < PENDING_RETRY_INTERVAL_MS) return;
        prefs.edit().putLong(KEY_LAST_PENDING_RETRY_MS, nowMs).apply();

        JellyfinController jc = JellyfinController.getInstance();
        boolean serverRunning = jc != null && jc.isRunning();
        if (!serverRunning) {
            prefs.edit()
                    .putBoolean(KEY_PENDING_SW_RESTART, false)
                    .putString(KEY_RUNTIME_APPLY_STATE, APPLY_OFFLINE)
                    .apply();
            return;
        }
        com.fishbowl.app.jellyfin.JellyfinApiClient.ApiResult<Boolean> liveRes =
                com.fishbowl.app.jellyfin.JellyfinApiClient.applyLiveSoftwareEncodingFallback(context);
        if (liveRes.getSuccess() && Boolean.TRUE.equals(liveRes.getData())) {
            String noteStamp = new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new java.util.Date(nowMs));
            prefs.edit()
                    .putBoolean(KEY_PENDING_SW_RESTART, false)
                    .putString(KEY_RUNTIME_APPLY_STATE, APPLY_LIVE)
                    .putString(KEY_LAST_SHIFT_NOTE, noteStamp + " · SW fallback applied live")
                    .apply();
            Log.i(TAG, "Deferred SW fallback applied live via Jellyfin API.");
            return;
        }
        long lastRestartMs = prefs.getLong(KEY_LAST_FALLBACK_RESTART_MS, 0L);
        int restartsInWindow = prefs.getInt(KEY_FALLBACK_RESTART_COUNT, 0);
        long windowStartMs = prefs.getLong(KEY_FALLBACK_RESTART_WINDOW_MS, 0L);
        int effectiveActive = Math.max(activePlaybackCount, activeTranscodes);
        FallbackApplyAction action = decideFallbackApplyAction(
                true, false, effectiveActive, nowMs, lastRestartMs, restartsInWindow, windowStartMs);
        if (action == FallbackApplyAction.RESTART_NOW && jc != null) {
            int nextCount = (windowStartMs <= 0L || nowMs - windowStartMs >= FALLBACK_RESTART_WINDOW_MS)
                    ? 1 : (restartsInWindow + 1);
            long nextWindowStart = (windowStartMs <= 0L || nowMs - windowStartMs >= FALLBACK_RESTART_WINDOW_MS)
                    ? nowMs : windowStartMs;
            prefs.edit()
                    .putBoolean(KEY_PENDING_SW_RESTART, false)
                    .putString(KEY_RUNTIME_APPLY_STATE, APPLY_RESTARTING)
                    .putLong(KEY_LAST_FALLBACK_RESTART_MS, nowMs)
                    .putInt(KEY_FALLBACK_RESTART_COUNT, nextCount)
                    .putLong(KEY_FALLBACK_RESTART_WINDOW_MS, nextWindowStart)
                    .apply();
            Log.w(TAG, "Retrying deferred SW fallback via controlled idle restart.");
            jc.restart(context);
        } else if (action == FallbackApplyAction.DEFERRED_ACTIVE_CLIENTS) {
            prefs.edit().putString(KEY_RUNTIME_APPLY_STATE, APPLY_DEFERRED).apply();
        } else {
            prefs.edit().putString(KEY_RUNTIME_APPLY_STATE, APPLY_SKIPPED_LOOP).apply();
        }
    }

    private static int countActivePlaybackSessions(Context context) {
        try {
            com.fishbowl.app.jellyfin.JellyfinApiClient.ApiResult<java.util.List<com.fishbowl.app.jellyfin.JellyfinApiClient.SessionInfo>> res =
                    com.fishbowl.app.jellyfin.JellyfinApiClient.getSessions(context);
            if (res.getSuccess() && res.getData() != null) {
                int count = 0;
                for (com.fishbowl.app.jellyfin.JellyfinApiClient.SessionInfo s : res.getData()) {
                    if (s != null && s.getNowPlaying() != null) count++;
                }
                return count;
            }
        } catch (Throwable ignored) {}
        return JellyfinServerService.getActivePlaybackSessionCount();
    }

    private static void emitFallbackEvent(Context context, String codec, String reason,
                                          String applyState, boolean liveVerified) {
        org.json.JSONObject evt = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("hw_fallback_to_sw");
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "codec", codec);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "reason", reason);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "applyState", applyState);
        com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "liveVerified", liveVerified);
        com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(context, evt);
        Log.w(TAG, "Auto-fell back from " + codec + " to software: " + reason + " (" + applyState + ")");
    }

    public static final class EncodingOptions {
        public String hardwareAccelerationType = HW_ACCEL_NONE;
        public int threadCount = -1; // -1 = Auto
        public String transcodingTempPath = "";
        public String encoderAppPath = "";
        public boolean enableHardwareEncoding = true;
        public boolean enableDecodingColorDepth10Hevc = true;
        public boolean enableDecodingColorDepth10Vp9 = true;
        public boolean enableDecodingColorDepth10HevcRemux = true;
        // Default only to codecs qualified for hardware MediaCodec on mobile SoCs (VP9/AV1 stay SW).
        public List<String> hardwareDecodingCodecs = new ArrayList<>(Arrays.asList("h264", "hevc"));
        public boolean hardwareDecodingCodecsExplicit = false;
        public boolean allowHevcEncoding = false;
        public boolean allowAv1Encoding = false;
        public boolean enableThrottling = false;
        public int throttleDelaySeconds = 180;
        public int downMixAudioBoost = 1;
        public int maxMuxingQueueSize = 2048;
        public boolean enableSegmentDeletion = true;
        public int segmentKeepSeconds = 720;
        public String fallbackFontPath = detectSystemFallbackFont();
        public boolean enableFallbackFont = !fallbackFontPath.isEmpty();
        public boolean enableSubtitleExtraction = true;
    }

    private JellyfinEncodingConfig() {}

    public static File getEncodingXmlFile() {
        File homeDir = AppPaths.getHomeDir();
        File configDir = new File(homeDir, ".config/jellyfin");
        if (!configDir.exists()) configDir.mkdirs();
        return new File(configDir, "encoding.xml");
    }

    public static String getDefaultFFmpegPath() {
        File prefix = AppPaths.getPrefixDir();
        File optBin = new File(prefix, "opt/jellyfin/bin/ffmpeg");
        if (optBin.exists()) return optBin.getAbsolutePath();
        File usrBin = new File(prefix, "bin/ffmpeg");
        if (usrBin.exists()) return usrBin.getAbsolutePath();
        return optBin.getAbsolutePath();
    }

    public static String getDefaultTranscodePath() {
        File homeDir = AppPaths.getHomeDir();
        File cacheDir = new File(homeDir, ".cache/jellyfin/transcodes");
        if (!cacheDir.exists()) cacheDir.mkdirs();
        return cacheDir.getAbsolutePath();
    }

    private static final String[] SYSTEM_FONT_DIRS = {
            "/system/fonts",
            "/product/fonts",
            "/system_ext/fonts",
            "/vendor/fonts"
    };

    public static synchronized void ensureDefaultEncodingXml(Context context) {
        File xmlFile = getEncodingXmlFile();
        if (!xmlFile.exists() || xmlFile.length() == 0) {
            EncodingOptions opts = new EncodingOptions();
            opts.encoderAppPath = getDefaultFFmpegPath();
            opts.transcodingTempPath = getDefaultTranscodePath();
            saveEncodingXml(opts);
            Log.i(TAG, "Initialized default encoding.xml with software NEON SIMD transcoding.");
        } else {
            repairFallbackFontIfNeeded();
        }
    }

    /**
     * Surgically repairs FallbackFontPath in an existing encoding.xml when it is missing or
     * points to a font file (e.g. /system/fonts/Roboto-Regular.ttf) instead of a directory.
     * Preserves all other Jellyfin 12.4.0 XML tags intact.
     */
    private static volatile String cachedVerifiedFontXmlSig = "";
    private static volatile String cachedSystemFontDir = null;

    public static synchronized boolean repairFallbackFontIfNeeded() {
        File xmlFile = getEncodingXmlFile();
        if (!xmlFile.exists() || xmlFile.length() == 0) return false;
        String sig = xmlFile.getAbsolutePath() + ":" + xmlFile.length() + ":" + xmlFile.lastModified();
        if (sig.equals(cachedVerifiedFontXmlSig)) return false;
        try {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(xmlFile), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append("\n");
                }
            }
            String original = sb.toString();
            String updated = repairFallbackFontXml(original, detectSystemFallbackFont());
            if (updated.equals(original)) {
                cachedVerifiedFontXmlSig = sig;
                return false;
            }

            File tempFile = new File(xmlFile.getParentFile(), "encoding.xml.tmp");
            try (FileOutputStream out = new FileOutputStream(tempFile)) {
                out.write(updated.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            if (xmlFile.exists()) xmlFile.delete();
            boolean ok = tempFile.renameTo(xmlFile);
            if (ok) {
                cachedVerifiedFontXmlSig = xmlFile.getAbsolutePath() + ":" + xmlFile.length() + ":" + xmlFile.lastModified();
                Log.i(TAG, "Repaired FallbackFontPath directory in encoding.xml.");
            } else if (tempFile.exists()) {
                tempFile.delete();
            }
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "Could not repair FallbackFontPath in encoding.xml: " + t.getMessage());
            return false;
        }
    }

    static String repairFallbackFontXml(String xml, String detectedDir) {
        if (xml == null || xml.isEmpty()) return xml;
        String current = extractTagValue(xml, "FallbackFontPath", "");
        String normalized = normalizeFallbackFontDirectory(current, detectedDir);
        if (normalized.isEmpty() || normalized.equals(current)) return xml;

        String out = xml;
        String open = "<FallbackFontPath>";
        String close = "</FallbackFontPath>";
        String escaped = escapeXml(normalized);
        if (out.contains(open) && out.contains(close)) {
            out = replaceTagValue(out, "FallbackFontPath", escaped);
        } else if (out.contains("<FallbackFontPath />")) {
            out = out.replace("<FallbackFontPath />", open + escaped + close);
        } else if (out.contains("<FallbackFontPath/>")) {
            out = out.replace("<FallbackFontPath/>", open + escaped + close);
        } else if (out.contains("</EncodingOptions>")) {
            out = out.replace("</EncodingOptions>",
                    "  " + open + escaped + close + "\n</EncodingOptions>");
        }
        // Only turn EnableFallbackFont on when filling a previously empty path; respect explicit false.
        if (current.isEmpty() && "false".equalsIgnoreCase(extractTagValue(out, "EnableFallbackFont", ""))) {
            out = replaceTagValue(out, "EnableFallbackFont", "true");
        }
        return out;
    }

    static String normalizeFallbackFontDirectory(String configuredPath, String detectedDir) {
        String trimmed = configuredPath == null ? "" : configuredPath.trim();
        if (trimmed.isEmpty()) {
            return detectedDir == null ? "" : detectedDir.trim();
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        boolean looksLikeFontFile = lower.endsWith(".ttf")
                || lower.endsWith(".otf")
                || lower.endsWith(".ttc")
                || lower.endsWith(".woff")
                || lower.endsWith(".woff2");
        File f = new File(trimmed);
        if (looksLikeFontFile || f.isFile()) {
            File parent = f.getParentFile();
            if (parent != null) {
                String parentPath = parent.getPath();
                if (!parentPath.isEmpty()) return parentPath.replace('\\', '/');
            }
            return detectedDir == null ? "" : detectedDir.trim();
        }
        return trimmed;
    }

    public static synchronized EncodingOptions loadEncodingConfig(Context context) {
        EncodingOptions opts = new EncodingOptions();
        opts.encoderAppPath = getDefaultFFmpegPath();
        opts.transcodingTempPath = getDefaultTranscodePath();

        File xmlFile = getEncodingXmlFile();
        if (!xmlFile.exists() || xmlFile.length() == 0) {
            return opts;
        }

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(xmlFile), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append("\n");
            }
            String xml = sb.toString();

            opts.hardwareAccelerationType = extractTagValue(xml, "HardwareAccelerationType", HW_ACCEL_NONE);
            try {
                opts.threadCount = Integer.parseInt(extractTagValue(xml, "EncodingThreadCount", "-1"));
            } catch (Throwable ignored) {}
            opts.transcodingTempPath = extractTagValue(xml, "TranscodingTempPath", opts.transcodingTempPath);
            opts.encoderAppPath = extractTagValue(xml, "EncoderAppPath", opts.encoderAppPath);
            opts.enableHardwareEncoding = Boolean.parseBoolean(extractTagValue(xml, "EnableHardwareEncoding", "true"));
            opts.enableDecodingColorDepth10Hevc = Boolean.parseBoolean(extractTagValue(xml, "EnableDecodingColorDepth10Hevc", "true"));
            opts.allowHevcEncoding = Boolean.parseBoolean(extractTagValue(xml, "AllowHevcEncoding", "false"));
            opts.allowAv1Encoding = Boolean.parseBoolean(extractTagValue(xml, "AllowAv1Encoding", "false"));
            opts.enableThrottling = Boolean.parseBoolean(extractTagValue(xml, "EnableThrottling", "false"));
            try {
                opts.throttleDelaySeconds = Integer.parseInt(extractTagValue(xml, "ThrottleDelaySeconds", "180"));
            } catch (Throwable ignored) {}
            try {
                opts.maxMuxingQueueSize = Integer.parseInt(extractTagValue(xml, "MaxMuxingQueueSize", "2048"));
            } catch (Throwable ignored) {}
            try {
                opts.segmentKeepSeconds = Integer.parseInt(extractTagValue(xml, "SegmentKeepSeconds", "720"));
            } catch (Throwable ignored) {}
            opts.fallbackFontPath = extractTagValue(xml, "FallbackFontPath", opts.fallbackFontPath);
            opts.enableFallbackFont = Boolean.parseBoolean(extractTagValue(xml, "EnableFallbackFont", String.valueOf(opts.enableFallbackFont)));
            opts.enableSubtitleExtraction = Boolean.parseBoolean(extractTagValue(xml, "EnableSubtitleExtraction", "true"));
            List<String> parsedDec = parseStringListTag(xml, "HardwareDecodingCodecs");
            if (parsedDec != null) {
                opts.hardwareDecodingCodecs = parsedDec;
                opts.hardwareDecodingCodecsExplicit = true;
            }
            try {
                opts.downMixAudioBoost = Integer.parseInt(extractTagValue(xml, "DownMixAudioBoost", "1"));
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Log.e(TAG, "Failed to parse encoding.xml: " + t.getMessage(), t);
        }

        return opts;
    }

    public static synchronized boolean saveEncodingXml(EncodingOptions opts) {
        if (opts == null) return false;
        File xmlFile = getEncodingXmlFile();
        String existing = "";
        if (xmlFile.isFile() && xmlFile.length() > 0L) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(xmlFile), StandardCharsets.UTF_8))) {
                StringBuilder cur = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    cur.append(line).append("\n");
                }
                existing = cur.toString();
            } catch (Throwable ignored) {}
        }
        String content = mergeEncodingXml(existing, opts, getDefaultFFmpegPath());

        File tempFile = new File(xmlFile.getParentFile(), "encoding.xml.tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tempFile)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.flush();
                try {
                    out.getFD().sync();
                } catch (Throwable ignored) {}
            }
            if (xmlFile.exists()) xmlFile.delete();
            return tempFile.renameTo(xmlFile);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to write encoding.xml: " + t.getMessage(), t);
            if (tempFile.exists()) tempFile.delete();
            return false;
        }
    }

    /**
     * Updates Fishbowl-managed encoding.xml fields in-place when an existing Jellyfin 12.4.0 XML
     * file is present so user-configured tags (tonemapping, CRF, preset, keyframe extensions, etc.)
     * are never wiped during HW/SW mode switches or automatic fallbacks.
     */
    static String mergeEncodingXml(String existingXml, EncodingOptions opts, String defaultFfmpegPath) {
        String encoderPath = (opts.encoderAppPath == null || opts.encoderAppPath.isEmpty())
                ? defaultFfmpegPath : opts.encoderAppPath;
        if (existingXml == null || !existingXml.contains("</EncodingOptions>")) {
            StringBuilder sb = new StringBuilder();
            sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
            sb.append("<EncodingOptions xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\">\n");
            sb.append("  <EncodingThreadCount>").append(opts.threadCount).append("</EncodingThreadCount>\n");
            sb.append("  <TranscodingTempPath>").append(escapeXml(opts.transcodingTempPath)).append("</TranscodingTempPath>\n");
            if (opts.fallbackFontPath != null && !opts.fallbackFontPath.isEmpty()) {
                sb.append("  <FallbackFontPath>").append(escapeXml(opts.fallbackFontPath)).append("</FallbackFontPath>\n");
                sb.append("  <EnableFallbackFont>").append(opts.enableFallbackFont).append("</EnableFallbackFont>\n");
            } else {
                sb.append("  <FallbackFontPath />\n");
                sb.append("  <EnableFallbackFont>false</EnableFallbackFont>\n");
            }
            sb.append("  <DownMixAudioBoost>").append(opts.downMixAudioBoost).append("</DownMixAudioBoost>\n");
            sb.append("  <MaxMuxingQueueSize>").append(opts.maxMuxingQueueSize).append("</MaxMuxingQueueSize>\n");
            sb.append("  <EnableThrottling>").append(opts.enableThrottling).append("</EnableThrottling>\n");
            sb.append("  <ThrottleDelaySeconds>").append(opts.throttleDelaySeconds).append("</ThrottleDelaySeconds>\n");
            sb.append("  <EnableSegmentDeletion>").append(opts.enableSegmentDeletion).append("</EnableSegmentDeletion>\n");
            sb.append("  <SegmentKeepSeconds>").append(opts.segmentKeepSeconds).append("</SegmentKeepSeconds>\n");
            sb.append("  <HardwareAccelerationType>").append(escapeXml(opts.hardwareAccelerationType)).append("</HardwareAccelerationType>\n");
            sb.append("  <EncoderAppPath>").append(escapeXml(encoderPath)).append("</EncoderAppPath>\n");
            sb.append("  <EnableHardwareEncoding>").append(opts.enableHardwareEncoding).append("</EnableHardwareEncoding>\n");
            sb.append("  <EnableDecodingColorDepth10Hevc>").append(opts.enableDecodingColorDepth10Hevc).append("</EnableDecodingColorDepth10Hevc>\n");
            sb.append("  <EnableDecodingColorDepth10Vp9>").append(opts.enableDecodingColorDepth10Vp9).append("</EnableDecodingColorDepth10Vp9>\n");
            sb.append("  <EnableDecodingColorDepth10HevcRemux>").append(opts.enableDecodingColorDepth10HevcRemux).append("</EnableDecodingColorDepth10HevcRemux>\n");
            sb.append("  <HardwareDecodingCodecs>\n");
            for (String codec : opts.hardwareDecodingCodecs) {
                sb.append("    <string>").append(escapeXml(codec)).append("</string>\n");
            }
            sb.append("  </HardwareDecodingCodecs>\n");
            sb.append("  <AllowHevcEncoding>").append(opts.allowHevcEncoding).append("</AllowHevcEncoding>\n");
            sb.append("  <AllowAv1Encoding>").append(opts.allowAv1Encoding).append("</AllowAv1Encoding>\n");
            sb.append("  <EnableSubtitleExtraction>").append(opts.enableSubtitleExtraction).append("</EnableSubtitleExtraction>\n");
            sb.append("</EncodingOptions>\n");
            return sb.toString();
        }
        String out = existingXml;
        out = upsertTagValue(out, "EncodingThreadCount", String.valueOf(opts.threadCount));
        out = upsertTagValue(out, "TranscodingTempPath", escapeXml(opts.transcodingTempPath));
        if (opts.fallbackFontPath != null && !opts.fallbackFontPath.isEmpty()) {
            out = upsertTagValue(out, "FallbackFontPath", escapeXml(opts.fallbackFontPath));
            out = upsertTagValue(out, "EnableFallbackFont", String.valueOf(opts.enableFallbackFont));
        }
        out = upsertTagValue(out, "DownMixAudioBoost", String.valueOf(opts.downMixAudioBoost));
        out = upsertTagValue(out, "MaxMuxingQueueSize", String.valueOf(opts.maxMuxingQueueSize));
        out = upsertTagValue(out, "EnableThrottling", String.valueOf(opts.enableThrottling));
        out = upsertTagValue(out, "ThrottleDelaySeconds", String.valueOf(opts.throttleDelaySeconds));
        out = upsertTagValue(out, "EnableSegmentDeletion", String.valueOf(opts.enableSegmentDeletion));
        out = upsertTagValue(out, "SegmentKeepSeconds", String.valueOf(opts.segmentKeepSeconds));
        out = upsertTagValue(out, "HardwareAccelerationType", escapeXml(opts.hardwareAccelerationType));
        out = upsertTagValue(out, "EncoderAppPath", escapeXml(encoderPath));
        out = upsertTagValue(out, "EnableHardwareEncoding", String.valueOf(opts.enableHardwareEncoding));
        out = upsertTagValue(out, "EnableDecodingColorDepth10Hevc", String.valueOf(opts.enableDecodingColorDepth10Hevc));
        out = upsertTagValue(out, "EnableDecodingColorDepth10Vp9", String.valueOf(opts.enableDecodingColorDepth10Vp9));
        out = upsertTagValue(out, "EnableDecodingColorDepth10HevcRemux", String.valueOf(opts.enableDecodingColorDepth10HevcRemux));
        out = upsertTagValue(out, "AllowHevcEncoding", String.valueOf(opts.allowHevcEncoding));
        out = upsertTagValue(out, "AllowAv1Encoding", String.valueOf(opts.allowAv1Encoding));
        out = upsertTagValue(out, "EnableSubtitleExtraction", String.valueOf(opts.enableSubtitleExtraction));
        if (opts.hardwareDecodingCodecsExplicit) {
            out = upsertStringListTag(out, "HardwareDecodingCodecs", opts.hardwareDecodingCodecs);
        }
        return out;
    }

    static List<String> parseStringListTag(String xml, String tag) {
        if (xml == null || xml.isEmpty() || tag == null || tag.isEmpty()) return null;
        if (xml.contains("<" + tag + " />") || xml.contains("<" + tag + "/>")) {
            return new ArrayList<>();
        }
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int start = xml.indexOf(open);
        if (start == -1) return null;
        int end = xml.indexOf(close, start + open.length());
        if (end == -1) return null;
        String inner = xml.substring(start + open.length(), end);
        List<String> out = new ArrayList<>();
        int pos = 0;
        while (true) {
            int s = inner.indexOf("<string>", pos);
            if (s == -1) break;
            int e = inner.indexOf("</string>", s + 8);
            if (e == -1) break;
            String val = inner.substring(s + 8, e).trim();
            if (!val.isEmpty()) out.add(val);
            pos = e + 9;
        }
        return out;
    }

    private static String upsertStringListTag(String xml, String tag, List<String> values) {
        String block;
        if (values == null || values.isEmpty()) {
            block = "<" + tag + " />";
        } else {
            StringBuilder sb = new StringBuilder();
            sb.append("<").append(tag).append(">\n");
            for (String v : values) {
                if (v == null || v.trim().isEmpty()) continue;
                sb.append("    <string>").append(escapeXml(v.trim())).append("</string>\n");
            }
            sb.append("  </").append(tag).append(">");
            block = sb.toString();
        }
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int start = xml.indexOf(open);
        if (start != -1) {
            int end = xml.indexOf(close, start + open.length());
            if (end != -1) {
                return xml.substring(0, start) + block + xml.substring(end + close.length());
            }
        }
        String selfSpaced = "<" + tag + " />";
        if (xml.contains(selfSpaced)) {
            return xml.replace(selfSpaced, block);
        }
        String selfTight = "<" + tag + "/>";
        if (xml.contains(selfTight)) {
            return xml.replace(selfTight, block);
        }
        return xml.replace("</EncodingOptions>", "  " + block + "\n</EncodingOptions>");
    }

    private static String upsertTagValue(String xml, String tag, String escapedValue) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        if (xml.contains(open) && xml.contains(close)) {
            return replaceTagValue(xml, tag, escapedValue);
        }
        String selfSpaced = "<" + tag + " />";
        if (xml.contains(selfSpaced)) {
            return xml.replace(selfSpaced, open + escapedValue + close);
        }
        String selfTight = "<" + tag + "/>";
        if (xml.contains(selfTight)) {
            return xml.replace(selfTight, open + escapedValue + close);
        }
        return xml.replace("</EncodingOptions>", "  " + open + escapedValue + close + "\n</EncodingOptions>");
    }

    public static synchronized void updateTranscodingMode(Context context, String mode, int threadCount) {
        String effectiveMode = mode;
        if (HW_ACCEL_MEDIACODEC.equalsIgnoreCase(mode) && context != null) {
            com.fishbowl.app.core.HardwareAccelerationPolicy.Capabilities caps =
                    com.fishbowl.app.core.HardwareAccelerationPolicy.probeRuntimeCapabilities(context);
            if (!com.fishbowl.app.core.HardwareAccelerationPolicy.canEnableJellyfinMediaCodec(caps)) {
                Log.w(TAG, "Refusing to enable mediacodec in encoding.xml: "
                        + com.fishbowl.app.core.HardwareAccelerationPolicy.gateSummary(caps));
                effectiveMode = HW_ACCEL_NONE;
            }
        }
        EncodingOptions opts = loadEncodingConfig(context);
        if (MODE_AUTO.equalsIgnoreCase(effectiveMode)) {
            opts.hardwareAccelerationType = HW_ACCEL_NONE;
            opts.threadCount = threadCount > 0 ? threadCount : -1;
            opts.enableHardwareEncoding = false;
        } else {
            opts.hardwareAccelerationType = effectiveMode;
            opts.threadCount = threadCount;
            opts.enableHardwareEncoding = !HW_ACCEL_NONE.equalsIgnoreCase(effectiveMode);
        }
        saveEncodingXml(opts);

        if (context != null) {
            SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            prefs.edit()
                    .putString("hw_accel_mode", effectiveMode)
                    .putInt("thread_count", threadCount)
                    .apply();
        }
    }

    public static String getSavedMode(Context context) {
        if (context == null) return MODE_AUTO;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        return prefs.getString("hw_accel_mode", MODE_AUTO);
    }

    public static int getSavedThreads(Context context) {
        if (context == null) return -1;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        return prefs.getInt("thread_count", -1);
    }

    private static String extractTagValue(String xml, String tag, String fallback) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int start = xml.indexOf(open);
        if (start == -1) return fallback;
        int end = xml.indexOf(close, start + open.length());
        if (end == -1) return fallback;
        return xml.substring(start + open.length(), end).trim();
    }

    /**
     * Returns a readable Android font directory (not a single .ttf file path), matching what
     * Jellyfin 12.4.0 expects for FallbackFontPath.
     */
    public static String detectSystemFallbackFont() {
        String cached = cachedSystemFontDir;
        if (cached != null) return cached;
        String found = detectSystemFallbackFontDir(SYSTEM_FONT_DIRS);
        cachedSystemFontDir = found;
        return found;
    }

    static String detectSystemFallbackFontDir(String[] candidateDirs) {
        if (candidateDirs == null) return "";
        for (String dirPath : candidateDirs) {
            if (dirPath == null || dirPath.isEmpty()) continue;
            File dir = new File(dirPath);
            if (!dir.isDirectory() || !dir.canRead()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f != null && f.isFile() && f.canRead()) {
                    String name = f.getName().toLowerCase(Locale.ROOT);
                    if (name.endsWith(".ttf") || name.endsWith(".otf") || name.endsWith(".ttc")) {
                        return dir.getAbsolutePath();
                    }
                }
            }
        }
        return "";
    }

    public static synchronized void updateAudioSubtitleOptions(Context context, int downMixBoost, boolean extractSubtitles) {
        EncodingOptions opts = loadEncodingConfig(context);
        opts.downMixAudioBoost = downMixBoost;
        opts.enableSubtitleExtraction = extractSubtitles;
        if (opts.fallbackFontPath == null || opts.fallbackFontPath.isEmpty()) {
            opts.fallbackFontPath = detectSystemFallbackFont();
            opts.enableFallbackFont = !opts.fallbackFontPath.isEmpty();
        }
        saveEncodingXml(opts);
    }

    /**
     * Rolls back the temporary mobile_playback_defaults_v1 migration for devices that ran
     * test/opt (threads=2, mux=512, throttling=true, segmentKeep=180, preset=ultrafast,
     * hwEncode=false, subtitleExtract=false), restoring the original reliable defaults.
     * Only executes once when mobile_playback_defaults_v1 is present; leaves custom hwaccel
     * setups and all other XML elements untouched.
     */
    public static synchronized boolean restoreLegacyEncodingIfMigrated(Context context) {
        if (context == null) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_LEGACY_MOBILE_MIGRATED, false)) {
            return false;
        }
        File xmlFile = getEncodingXmlFile();
        boolean restored = false;
        if (xmlFile.exists() && xmlFile.length() > 0) {
            try {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(xmlFile), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line).append("\n");
                    }
                }
                String original = sb.toString();
                String updated = restoreReliableEncodingPatch(original);
                if (!updated.equals(original)) {
                    File tempFile = new File(xmlFile.getParentFile(), "encoding.xml.tmp");
                    try (FileOutputStream out = new FileOutputStream(tempFile)) {
                        out.write(updated.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                    if (xmlFile.exists()) xmlFile.delete();
                    restored = tempFile.renameTo(xmlFile);
                    if (restored) {
                        Log.i(TAG, "Restored original reliable encoding.xml defaults (threads=-1, mux=2048, throttling=false, segmentKeep=720, preset=auto, subExtract=true).");
                    } else if (tempFile.exists()) {
                        tempFile.delete();
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Could not restore encoding.xml: " + t.getMessage());
            }
        }
        prefs.edit().remove(KEY_LEGACY_MOBILE_MIGRATED).apply();
        return restored;
    }

    static String restoreReliableEncodingPatch(String xml) {
        if (xml == null || xml.isEmpty()) return xml;
        String hwAccel = extractTagValue(xml, "HardwareAccelerationType", HW_ACCEL_NONE);
        if (!HW_ACCEL_NONE.equalsIgnoreCase(hwAccel)) {
            return xml;
        }
        String out = xml;
        if ("2".equals(extractTagValue(out, "EncodingThreadCount", ""))) {
            out = replaceTagValue(out, "EncodingThreadCount", "-1");
        }
        if ("true".equalsIgnoreCase(extractTagValue(out, "EnableThrottling", ""))) {
            out = replaceTagValue(out, "EnableThrottling", "false");
        }
        if ("60".equals(extractTagValue(out, "ThrottleDelaySeconds", ""))) {
            out = replaceTagValue(out, "ThrottleDelaySeconds", "180");
        }
        if ("512".equals(extractTagValue(out, "MaxMuxingQueueSize", ""))) {
            out = replaceTagValue(out, "MaxMuxingQueueSize", "2048");
        }
        if ("180".equals(extractTagValue(out, "SegmentKeepSeconds", ""))) {
            out = replaceTagValue(out, "SegmentKeepSeconds", "720");
        }
        if ("false".equalsIgnoreCase(extractTagValue(out, "EnableHardwareEncoding", ""))) {
            out = replaceTagValue(out, "EnableHardwareEncoding", "true");
        }
        if ("ultrafast".equalsIgnoreCase(extractTagValue(out, "EncoderPreset", ""))) {
            out = replaceTagValue(out, "EncoderPreset", "auto");
        }
        if ("false".equalsIgnoreCase(extractTagValue(out, "EnableSubtitleExtraction", ""))) {
            out = replaceTagValue(out, "EnableSubtitleExtraction", "true");
        }
        return out;
    }

    private static String replaceTagValue(String xml, String tag, String newValue) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int start = xml.indexOf(open);
        if (start == -1) return xml;
        int end = xml.indexOf(close, start + open.length());
        if (end == -1) return xml;
        return xml.substring(0, start + open.length()) + newValue + xml.substring(end);
    }

    private static String escapeXml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
