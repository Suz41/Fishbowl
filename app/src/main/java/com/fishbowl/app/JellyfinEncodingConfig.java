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
import java.util.List;
import java.util.Locale;

public final class JellyfinEncodingConfig {
    private static final String TAG = "JellyfinEncodingConfig";
    private static final String PREF_NAME = "fishbowl_transcoding";
    private static final String KEY_LEGACY_MOBILE_MIGRATED = "mobile_playback_defaults_v1";
    private static final String KEY_EXP_MC_ENABLED = "exp_mc_enabled";
    private static final String KEY_EXP_MC_DECODERS = "exp_mc_decoders";
    private static final String KEY_EXP_MC_ENCODERS = "exp_mc_encoders";
    private static final String KEY_EXP_MC_FFMPEG_SIG = "exp_mc_ffmpeg_sig";
    private static final String KEY_EXP_MC_VERIFIED_AT = "exp_mc_verified_at_ms";
    private static final String KEY_LAST_HW_FALLBACK = "last_hw_fallback_reason";
    private static final String KEY_SHIFT_MODE = "transcode_shift_mode";
    private static final String KEY_LAST_SHIFT_MS = "transcode_last_shift_ms";
    private static final String KEY_LAST_SHIFT_NOTE = "transcode_last_shift_note";
    private static final String KEY_NEEDS_HW_REVERIFY = "needs_hw_reverify";
    private static final long AUTO_SHIFT_COOLDOWN_MS = 180_000L;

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
        String currentSig = com.fishbowl.app.core.HardwareAccelerationPolicy.ffmpegSignature(AppPaths.getFfmpegBinary());
        if (storedSig.isEmpty() || !storedSig.equals(currentSig)) return false;
        String dec = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_DECODERS, ""));
        String enc = com.fishbowl.app.core.NativeRuntimeCandidate.sanitizeOptInAllowlist(
                prefs.getString(KEY_EXP_MC_ENCODERS, ""));
        return !dec.isEmpty() || !enc.isEmpty();
    }

    public static synchronized boolean setManualSoftwareMode(Context context) {
        if (context == null) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putString(KEY_SHIFT_MODE, SHIFT_SW)
                .putBoolean(KEY_EXP_MC_ENABLED, false)
                .putString("hw_accel_mode", HW_ACCEL_NONE)
                .putString(KEY_LAST_SHIFT_NOTE, "Manual software mode")
                .apply();
        EncodingOptions opts = loadEncodingConfig(context);
        opts.hardwareAccelerationType = HW_ACCEL_NONE;
        opts.enableHardwareEncoding = false;
        boolean ok = saveEncodingXml(opts);
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();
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
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putString(KEY_SHIFT_MODE, target)
                .putBoolean(KEY_EXP_MC_ENABLED, true)
                .putString("hw_accel_mode", HW_ACCEL_MEDIACODEC)
                .putString(KEY_LAST_SHIFT_NOTE, SHIFT_AUTO.equals(target) ? "Auto mode active (HW when healthy)" : "Manual hardware mode")
                .apply();
        EncodingOptions opts = loadEncodingConfig(context);
        String enc = prefs.getString(KEY_EXP_MC_ENCODERS, "");
        opts.hardwareAccelerationType = HW_ACCEL_MEDIACODEC;
        opts.enableHardwareEncoding = !enc.isEmpty();
        opts.allowHevcEncoding = enc.contains("hevc_mediacodec");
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
        opts.hardwareAccelerationType = SHIFT_HW.equals(desired) ? HW_ACCEL_MEDIACODEC : HW_ACCEL_NONE;
        opts.enableHardwareEncoding = SHIFT_HW.equals(desired) && !enc.isEmpty();
        opts.allowHevcEncoding = SHIFT_HW.equals(desired) && enc.contains("hevc_mediacodec");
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
        String currentSig = com.fishbowl.app.core.HardwareAccelerationPolicy.ffmpegSignature(AppPaths.getFfmpegBinary());
        if (storedSig.isEmpty() || !storedSig.equals(currentSig)) return false;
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

    public static boolean applyOptInEnv(Context context, java.util.Map<String, String> env, File prefix) {
        if (context == null) {
            com.fishbowl.app.core.NativeRuntimeCandidate.applySafeEnvironment(env, prefix);
            return false;
        }
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        boolean active = isOptInMediaCodecActive(context);
        String dec = active ? prefs.getString(KEY_EXP_MC_DECODERS, "") : "";
        String enc = active ? prefs.getString(KEY_EXP_MC_ENCODERS, "") : "";
        boolean enabled = com.fishbowl.app.core.NativeRuntimeCandidate.applyEnvironment(env, prefix, active, dec, enc);
        if (!enabled && prefs.getBoolean(KEY_EXP_MC_ENABLED, false)) {
            Log.w(TAG, "Opt-in MediaCodec invalidated (runtime/ffmpeg changed); falling back to software and scheduling background re-verify.");
            String shift = getShiftMode(context);
            if (SHIFT_HW.equals(shift) || SHIFT_AUTO.equals(shift)) {
                prefs.edit().putBoolean(KEY_NEEDS_HW_REVERIFY, true).apply();
            }
            fallbackToSoftware(context, "mediacodec", "runtime_or_ffmpeg_changed");
        }
        return enabled;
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
        prefs.edit()
                .putBoolean(KEY_EXP_MC_ENABLED, true)
                .putString(KEY_EXP_MC_DECODERS, dec)
                .putString(KEY_EXP_MC_ENCODERS, enc)
                .putString(KEY_EXP_MC_FFMPEG_SIG, check.ffmpegSignature)
                .putLong(KEY_EXP_MC_VERIFIED_AT, System.currentTimeMillis())
                .remove(KEY_LAST_HW_FALLBACK)
                .remove(KEY_NEEDS_HW_REVERIFY)
                .putString("hw_accel_mode", HW_ACCEL_MEDIACODEC)
                .apply();
        EncodingOptions opts = loadEncodingConfig(context);
        opts.hardwareAccelerationType = HW_ACCEL_MEDIACODEC;
        opts.enableHardwareEncoding = !enc.isEmpty();
        opts.allowHevcEncoding = enc.contains("hevc_mediacodec");
        saveEncodingXml(opts);
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();
        Log.i(TAG, "Enabled opt-in MediaCodec (dec=" + dec + ", enc=" + enc + "). Restart server to apply env.");
        return true;
    }

    public static synchronized void disableMediaCodec(Context context) {
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putBoolean(KEY_EXP_MC_ENABLED, false)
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
     * Switches encoding.xml back to software and disables opt-in until re-verified.
     */
    public static synchronized void fallbackToSoftware(Context context, String failingCodec, String reason) {
        if (context == null) return;
        String safeCodec = (failingCodec == null || failingCodec.isEmpty()) ? "mediacodec" : failingCodec;
        String safeReason = (reason == null || reason.isEmpty()) ? "runtime_error" : reason;
        String stamp = new java.text.SimpleDateFormat("MMM d HH:mm", Locale.US).format(new java.util.Date());
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        boolean wasActive = prefs.getBoolean(KEY_EXP_MC_ENABLED, false);
        EncodingOptions opts = loadEncodingConfig(context);
        boolean xmlWasHw = HW_ACCEL_MEDIACODEC.equalsIgnoreCase(opts.hardwareAccelerationType);
        prefs.edit()
                .putBoolean(KEY_EXP_MC_ENABLED, false)
                .putString(KEY_EXP_MC_DECODERS, "")
                .putString(KEY_EXP_MC_ENCODERS, "")
                .putString(KEY_LAST_HW_FALLBACK, stamp + " · " + safeCodec + " (" + safeReason + ")")
                .putString("hw_accel_mode", HW_ACCEL_NONE)
                .apply();
        if (xmlWasHw) {
            opts.hardwareAccelerationType = HW_ACCEL_NONE;
            opts.enableHardwareEncoding = false;
            saveEncodingXml(opts);
        }
        com.fishbowl.app.core.HardwareAccelerationPolicy.invalidateCapabilitiesCache();
        if (wasActive || xmlWasHw) {
            org.json.JSONObject evt = com.fishbowl.app.diagnostics.DiagnosticHistory.entry("hw_fallback_to_sw");
            com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "codec", safeCodec);
            com.fishbowl.app.diagnostics.DiagnosticHistory.put(evt, "reason", safeReason);
            com.fishbowl.app.diagnostics.DiagnosticHistory.eventAsync(context, evt);
            Log.w(TAG, "Auto-fell back from " + safeCodec + " to software: " + safeReason);
        }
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
        public List<String> hardwareDecodingCodecs = new ArrayList<>(Arrays.asList("h264", "hevc", "vp9", "av1"));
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
        return out;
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
