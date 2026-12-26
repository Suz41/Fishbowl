package com.fishbowl.app.core;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;

import com.fishbowl.app.diagnostics.NativeDecodeProbe;
import com.fishbowl.app.diagnostics.ResourceMonitor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Universal ARM64 chipset, memory-tier, and MediaCodec capability model.
 * Pure classification helpers allow unit testing without Android framework stubs.
 * Keeps one universal APK/runtime across Qualcomm, MediaTek, Exynos, Tensor, Unisoc, and others.
 */
public final class DeviceCapabilityModel {
    public static final int CAPABILITY_SCHEMA_VERSION = 1;
    private static final long GIB = 1024L * 1024L * 1024L;
    private static final long MIB = 1024L * 1024L;

    private DeviceCapabilityModel() {}

    public enum SocVendor {
        QUALCOMM("qualcomm"),
        MEDIATEK("mediatek"),
        EXYNOS("exynos"),
        TENSOR("tensor"),
        UNISOC("unisoc"),
        KIRIN("kirin"),
        OTHER("other");

        public final String id;
        SocVendor(String id) { this.id = id; }
    }

    public enum MemoryTier {
        TIER_2GB("2gb", 2),
        TIER_3_4GB("3_4gb", 4),
        TIER_6GB("6gb", 6),
        TIER_8GB_PLUS("8gb_plus", 8),
        UNKNOWN("unknown", 0);

        public final String id;
        public final int nominalGb;
        MemoryTier(String id, int nominalGb) {
            this.id = id;
            this.nominalGb = nominalGb;
        }
    }

    public static final class CodecEntry {
        public final String name;
        public final String canonicalName;
        public final String mime;
        public final String shortCodec;
        public final boolean encoder;
        public final boolean isAlias;
        public final boolean hardwareAccelerated;
        public final boolean softwareOnly;
        public final boolean vendor;
        public final int maxWidth;
        public final int maxHeight;
        public final double maxFrameRate;
        public final int maxInstances;
        public final boolean supports10Bit;
        public final boolean supportsHdr10;
        public final String colorFormatsCsv;

        public CodecEntry(String name, String canonicalName, String mime, String shortCodec,
                          boolean encoder, boolean isAlias, boolean hardwareAccelerated,
                          boolean softwareOnly, boolean vendor, int maxWidth, int maxHeight,
                          double maxFrameRate, int maxInstances, boolean supports10Bit,
                          boolean supportsHdr10, String colorFormatsCsv) {
            this.name = safeLower(name);
            String canon = safeLower(canonicalName);
            this.canonicalName = canon.isEmpty() ? this.name : canon;
            this.mime = safeLower(mime);
            this.shortCodec = safeLower(shortCodec);
            this.encoder = encoder;
            this.isAlias = isAlias;
            this.hardwareAccelerated = hardwareAccelerated;
            this.softwareOnly = softwareOnly;
            this.vendor = vendor;
            this.maxWidth = Math.max(0, maxWidth);
            this.maxHeight = Math.max(0, maxHeight);
            this.maxFrameRate = maxFrameRate > 0.0 && !Double.isNaN(maxFrameRate) ? maxFrameRate : 0.0;
            this.maxInstances = Math.max(0, maxInstances);
            this.supports10Bit = supports10Bit;
            this.supportsHdr10 = supportsHdr10;
            this.colorFormatsCsv = colorFormatsCsv == null ? "" : colorFormatsCsv;
        }

        public boolean isCodec2() {
            return canonicalName.startsWith("c2.") || name.startsWith("c2.");
        }

        public boolean isOmx() {
            return name.startsWith("omx.") || canonicalName.startsWith("omx.");
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("name", name);
                o.put("canonicalName", canonicalName);
                o.put("mime", mime);
                o.put("codec", shortCodec);
                o.put("encoder", encoder);
                o.put("isAlias", isAlias);
                o.put("vendor", vendor);
                o.put("hardwareAccelerated", hardwareAccelerated);
                o.put("softwareOnly", softwareOnly);
                if (maxWidth > 0) o.put("maxWidth", maxWidth);
                if (maxHeight > 0) o.put("maxHeight", maxHeight);
                if (maxFrameRate > 0.0) o.put("maxFrameRate", maxFrameRate);
                if (maxInstances > 0) o.put("maxInstances", maxInstances);
                o.put("supports10Bit", supports10Bit);
                o.put("supportsHdr10", supportsHdr10);
                if (!colorFormatsCsv.isEmpty()) o.put("colorFormats", colorFormatsCsv);
            } catch (Exception ignored) {}
            return o;
        }
    }

    public static final class Snapshot {
        public final int apiLevel;
        public final String abi;
        public final SocVendor socVendor;
        public final String socManufacturer;
        public final String socModel;
        public final String cpuFlags;
        public final boolean hasNeon;
        public final int availableCores;
        public final int possibleCores;
        public final MemoryTier memoryTier;
        public final long totalRamBytes;
        public final long availRamBytes;
        public final boolean lowRamDevice;
        public final boolean lowMemory;
        public final long swapTotalKiB;
        public final long swapFreeKiB;
        public final int thermalStatus;
        public final List<CodecEntry> hwCodecs;
        public final String capabilityFingerprint;
        public final String vendorNote;

        public Snapshot(int apiLevel, String abi, SocVendor socVendor, String socManufacturer,
                        String socModel, String cpuFlags, boolean hasNeon,
                        int availableCores, int possibleCores, MemoryTier memoryTier,
                        long totalRamBytes, long availRamBytes, boolean lowRamDevice,
                        boolean lowMemory, long swapTotalKiB, long swapFreeKiB,
                        int thermalStatus, List<CodecEntry> hwCodecs,
                        String capabilityFingerprint, String vendorNote) {
            this.apiLevel = apiLevel;
            this.abi = abi == null ? "" : abi;
            this.socVendor = socVendor == null ? SocVendor.OTHER : socVendor;
            this.socManufacturer = socManufacturer == null ? "" : socManufacturer;
            this.socModel = socModel == null ? "" : socModel;
            this.cpuFlags = cpuFlags == null ? "" : cpuFlags;
            this.hasNeon = hasNeon;
            this.availableCores = Math.max(1, availableCores);
            this.possibleCores = Math.max(this.availableCores, possibleCores);
            this.memoryTier = memoryTier == null ? MemoryTier.UNKNOWN : memoryTier;
            this.totalRamBytes = Math.max(0L, totalRamBytes);
            this.availRamBytes = Math.max(-1L, availRamBytes);
            this.lowRamDevice = lowRamDevice;
            this.lowMemory = lowMemory;
            this.swapTotalKiB = Math.max(0L, swapTotalKiB);
            this.swapFreeKiB = Math.max(-1L, swapFreeKiB);
            this.thermalStatus = thermalStatus;
            this.hwCodecs = hwCodecs == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(hwCodecs));
            this.capabilityFingerprint = capabilityFingerprint == null ? "" : capabilityFingerprint;
            this.vendorNote = vendorNote == null ? "" : vendorNote;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("schemaVersion", CAPABILITY_SCHEMA_VERSION);
                o.put("apiLevel", apiLevel);
                o.put("abi", abi);
                o.put("socVendor", socVendor.id);
                o.put("socManufacturer", socManufacturer);
                o.put("socModel", socModel);
                o.put("cpuFlags", cpuFlags);
                o.put("hasNeon", hasNeon);
                o.put("availableCores", availableCores);
                o.put("possibleCores", possibleCores);
                o.put("memoryTier", memoryTier.id);
                o.put("totalRamMiB", totalRamBytes / MIB);
                if (availRamBytes >= 0L) o.put("availRamMiB", availRamBytes / MIB);
                o.put("lowRamDevice", lowRamDevice);
                o.put("lowMemory", lowMemory);
                o.put("swapTotalKiB", swapTotalKiB);
                if (swapFreeKiB >= 0L) o.put("swapFreeKiB", swapFreeKiB);
                o.put("thermalStatus", thermalStatus);
                o.put("capabilityFingerprint", capabilityFingerprint);
                o.put("vendorNote", vendorNote);
                JSONArray arr = new JSONArray();
                for (CodecEntry c : hwCodecs) arr.put(c.toJson());
                o.put("hwCodecs", arr);
            } catch (Exception ignored) {}
            return o;
        }
    }

    public static SocVendor classifySocVendor(String socManufacturer, String socModel,
                                              String hardware, String board, String platform) {
        String combined = (safeLower(socManufacturer) + " " + safeLower(socModel) + " "
                + safeLower(hardware) + " " + safeLower(board) + " " + safeLower(platform)).trim();
        if (combined.isEmpty()) return SocVendor.OTHER;
        if (combined.contains("qualcomm") || combined.contains("qti") || combined.contains("qcom")
                || combined.contains("snapdragon") || combined.matches(".*\\b(sm|sdm|msm|apq)\\d{3,4}\\b.*")) {
            return SocVendor.QUALCOMM;
        }
        if (combined.contains("mediatek") || combined.contains("dimensity") || combined.contains("helio")
                || combined.matches(".*\\bmt\\d{4}[a-z0-9]*\\b.*")) {
            return SocVendor.MEDIATEK;
        }
        if (combined.contains("google") || combined.contains("tensor")
                || combined.matches(".*\\b(gs\\d{3}|zuma|zumapro|komodo|laguna)\\b.*")) {
            return SocVendor.TENSOR;
        }
        if (combined.contains("exynos") || combined.contains("samsung")
                || combined.matches(".*\\bs5e\\d{4}\\b.*")) {
            return SocVendor.EXYNOS;
        }
        if (combined.contains("unisoc") || combined.contains("spreadtrum")
                || combined.matches(".*\\b(ums\\d{3,4}|sc\\d{4}|t[678]\\d{2})\\b.*")) {
            return SocVendor.UNISOC;
        }
        if (combined.contains("kirin") || combined.contains("hisilicon")) {
            return SocVendor.KIRIN;
        }
        return SocVendor.OTHER;
    }

    /**
     * Classifies real usable Android MemTotal into practical hosting tiers.
     * Kernel MemTotal is typically 10-18% below advertised RAM (e.g. 4 GB -> ~3.4 GiB usable).
     */
    public static MemoryTier classifyMemoryTier(long totalRamBytes) {
        if (totalRamBytes <= 0L) return MemoryTier.UNKNOWN;
        if (totalRamBytes <= (long) (2.5 * GIB)) return MemoryTier.TIER_2GB;
        if (totalRamBytes <= (long) (4.5 * GIB)) return MemoryTier.TIER_3_4GB;
        if (totalRamBytes <= (long) (6.5 * GIB)) return MemoryTier.TIER_6GB;
        return MemoryTier.TIER_8GB_PLUS;
    }

    public static boolean isSoftwareCodecName(String codecName) {
        String n = safeLower(codecName);
        if (n.isEmpty()) return false;
        return n.startsWith("c2.android.")
                || n.startsWith("c2.google.")
                || n.startsWith("omx.google.")
                || n.startsWith("omx.ffmpeg.")
                || n.contains(".sw.")
                || n.endsWith(".sw");
    }

    /**
     * Removes software codecs, collapses Android Codec2 aliases onto their canonical component,
     * and suppresses OMX shadow entries when a Codec2 hardware engine exists for the same
     * (shortCodec, encoder) pair so physical engines are never double-counted.
     */
    public static List<CodecEntry> deduplicateCodecs(List<CodecEntry> raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        Map<String, CodecEntry> byCanonical = new LinkedHashMap<>();
        Set<String> c2Pairs = new LinkedHashSet<>();

        for (CodecEntry entry : raw) {
            if (entry == null) continue;
            if (!entry.hardwareAccelerated || entry.softwareOnly) continue;
            if (isSoftwareCodecName(entry.name) || isSoftwareCodecName(entry.canonicalName)) continue;
            String key = (entry.encoder ? "enc:" : "dec:") + entry.shortCodec + ":" + entry.canonicalName;
            CodecEntry prev = byCanonical.get(key);
            if (prev == null) {
                byCanonical.put(key, entry);
            } else {
                byCanonical.put(key, mergeCodecEntries(prev, entry));
            }
            if (entry.isCodec2()) {
                c2Pairs.add((entry.encoder ? "enc:" : "dec:") + entry.shortCodec);
            }
        }

        List<CodecEntry> deduped = new ArrayList<>();
        for (CodecEntry entry : byCanonical.values()) {
            String pairKey = (entry.encoder ? "enc:" : "dec:") + entry.shortCodec;
            if (entry.isOmx() && !entry.isCodec2() && c2Pairs.contains(pairKey)) {
                continue; // Suppress OMX alias shadow of physical Codec2 engine.
            }
            deduped.add(entry);
        }
        return deduped;
    }

    private static CodecEntry mergeCodecEntries(CodecEntry a, CodecEntry b) {
        // Prefer non-alias canonical Codec2 entry name while retaining richest capability bounds.
        CodecEntry base = (!a.isAlias && b.isAlias) ? a
                : (a.isAlias && !b.isAlias) ? b
                : (a.isCodec2() && !b.isCodec2()) ? a : b;
        String formats = a.colorFormatsCsv.length() >= b.colorFormatsCsv.length()
                ? a.colorFormatsCsv : b.colorFormatsCsv;
        return new CodecEntry(
                base.canonicalName,
                base.canonicalName,
                base.mime.isEmpty() ? b.mime : base.mime,
                base.shortCodec.isEmpty() ? b.shortCodec : base.shortCodec,
                base.encoder,
                false,
                true,
                false,
                a.vendor || b.vendor,
                Math.max(a.maxWidth, b.maxWidth),
                Math.max(a.maxHeight, b.maxHeight),
                Math.max(a.maxFrameRate, b.maxFrameRate),
                Math.max(a.maxInstances, b.maxInstances),
                a.supports10Bit || b.supports10Bit,
                a.supportsHdr10 || b.supportsHdr10,
                formats);
    }

    public static String shortCodecFromMime(String mime) {
        String m = safeLower(mime);
        if (m.contains("avc")) return "h264";
        if (m.contains("hevc")) return "hevc";
        if (m.contains("vp9")) return "vp9";
        if (m.contains("av01")) return "av1";
        return "";
    }

    public static String buildCpuFlagsSummary(String cpuInfoText) {
        if (cpuInfoText == null || cpuInfoText.isEmpty()) return "";
        Set<String> keep = new LinkedHashSet<>();
        String[] lines = cpuInfoText.split("\\r?\\n");
        for (String line : lines) {
            String lower = line.trim().toLowerCase(Locale.US);
            if (!lower.startsWith("features") && !lower.startsWith("flags")) continue;
            int colon = lower.indexOf(':');
            if (colon < 0) continue;
            String[] tokens = lower.substring(colon + 1).trim().split("\\s+");
            for (String t : tokens) {
                if ("asimd".equals(t) || "neon".equals(t) || "asimdhp".equals(t) || "fphp".equals(t)
                        || "asimddp".equals(t) || "aes".equals(t) || "crc32".equals(t)
                        || "sha1".equals(t) || "sha2".equals(t) || "i8mm".equals(t) || "sve".equals(t)) {
                    keep.add(t);
                }
            }
            if (!keep.isEmpty()) break;
        }
        return String.join(",", keep);
    }

    public static boolean hasNeonOrAsimd(String abi, String cpuFlags) {
        String flags = safeLower(cpuFlags);
        if (flags.contains("asimd") || flags.contains("neon")) return true;
        return safeLower(abi).contains("arm64-v8a");
    }

    public static int parsePossibleCpuCount(String rangeText) {
        if (rangeText == null || rangeText.trim().isEmpty()) return 0;
        int total = 0;
        for (String part : rangeText.trim().split(",")) {
            String clean = part.trim();
            if (clean.isEmpty()) continue;
            int dash = clean.indexOf('-');
            try {
                if (dash < 0) {
                    Integer.parseInt(clean);
                    total += 1;
                } else {
                    int lo = Integer.parseInt(clean.substring(0, dash).trim());
                    int hi = Integer.parseInt(clean.substring(dash + 1).trim());
                    if (hi >= lo && hi < 512) total += (hi - lo + 1);
                }
            } catch (NumberFormatException ignored) {}
        }
        return total;
    }

    public static String vendorQuirkAdvisory(SocVendor vendor, String socModel) {
        if (vendor == SocVendor.QUALCOMM && safeLower(socModel).contains("sm6450")) {
            return "Verified reference SoC (async MediaCodec HLS; HDR tone mapping stays SW; VP9/AV1 require per-device probe).";
        }
        switch (vendor) {
            case QUALCOMM:
                return "Qualcomm SoC: runtime self-check required before enabling MediaCodec; async mode preferred for HLS.";
            case MEDIATEK:
                return "MediaTek SoC: not physically verified yet; runtime self-check gates HW decode/encode and falls back cleanly.";
            case EXYNOS:
                return "Exynos SoC: not physically verified yet; runtime self-check gates HW decode/encode and falls back cleanly.";
            case TENSOR:
                return "Tensor SoC: not physically verified yet; runtime self-check gates HW decode/encode and falls back cleanly.";
            case UNISOC:
                return "Unisoc SoC: not physically verified yet; runtime self-check gates HW decode/encode and falls back cleanly.";
            case KIRIN:
                return "Kirin SoC: not physically verified yet; runtime self-check gates HW decode/encode and falls back cleanly.";
            default:
                return "Generic ARM64 SoC: runtime self-check gates HW decode/encode and falls back cleanly.";
        }
    }

    public static String buildCapabilityFingerprint(int schemaVersion,
                                                    String manufacturer,
                                                    String model,
                                                    String buildFingerprint,
                                                    int sdkInt,
                                                    String securityPatch,
                                                    String socManufacturer,
                                                    String socModel,
                                                    String ffmpegSig,
                                                    String ffprobeSig,
                                                    String libavcodecSig,
                                                    String codecConfigSig) {
        String raw = "schema=" + schemaVersion
                + "|mfg=" + safeLower(manufacturer)
                + "|model=" + safeLower(model)
                + "|build=" + (buildFingerprint == null ? "" : buildFingerprint.trim())
                + "|sdk=" + sdkInt
                + "|patch=" + (securityPatch == null ? "" : securityPatch.trim())
                + "|socMfg=" + safeLower(socManufacturer)
                + "|socModel=" + safeLower(socModel)
                + "|ffmpeg=" + (ffmpegSig == null ? "" : ffmpegSig.trim())
                + "|ffprobe=" + (ffprobeSig == null ? "" : ffprobeSig.trim())
                + "|libavcodec=" + (libavcodecSig == null ? "" : libavcodecSig.trim())
                + "|cfg=" + (codecConfigSig == null ? "" : codecConfigSig.trim());
        return "capv" + schemaVersion + ":" + sha256Hex(raw);
    }

    public static String currentDeviceFingerprint(Context context, String ffmpegSig,
                                                  String ffprobeSig, String libavcodecSig,
                                                  String codecConfigSig) {
        String socMfg = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MANUFACTURER : Build.HARDWARE;
        String socModel = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE;
        String patch = Build.VERSION.SDK_INT >= 23 ? Build.VERSION.SECURITY_PATCH : "";
        return buildCapabilityFingerprint(
                CAPABILITY_SCHEMA_VERSION,
                Build.MANUFACTURER,
                Build.MODEL,
                Build.FINGERPRINT,
                Build.VERSION.SDK_INT,
                patch,
                socMfg,
                socModel,
                ffmpegSig,
                ffprobeSig,
                libavcodecSig,
                codecConfigSig);
    }

    public static Snapshot captureSnapshot(Context context, String ffmpegSig,
                                           String ffprobeSig, String libavcodecSig,
                                           String codecConfigSig) {
        String socMfg = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MANUFACTURER : "";
        String socModel = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE;
        SocVendor vendor = classifySocVendor(socMfg, socModel, Build.HARDWARE, Build.BOARD, "");
        String abi = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
                ? Build.SUPPORTED_ABIS[0] : "";

        int availCores = Math.max(1, Runtime.getRuntime().availableProcessors());
        int possibleCores = Math.max(availCores, parsePossibleCpuCount(readFirstLine("/sys/devices/system/cpu/possible")));
        String cpuFlags = buildCpuFlagsSummary(readSmallFile("/proc/cpuinfo", 16384));
        boolean hasNeon = hasNeonOrAsimd(abi, cpuFlags);

        long totalRam = 0L;
        long availRam = -1L;
        boolean lowMem = false;
        boolean lowRamDevice = false;
        int thermal = -1;
        if (context != null) {
            try {
                ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    totalRam = mi.totalMem;
                    availRam = mi.availMem;
                    lowMem = mi.lowMemory;
                    lowRamDevice = am.isLowRamDevice();
                }
            } catch (RuntimeException ignored) {}
            try { thermal = ResourceMonitor.getThermalStatus(context); }
            catch (RuntimeException ignored) {}
        }

        long swapTotal = 0L;
        long swapFree = -1L;
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("SwapTotal:")) {
                    String[] p = line.split("\\s+");
                    if (p.length >= 2) swapTotal = Long.parseLong(p[1]);
                } else if (line.startsWith("SwapFree:")) {
                    String[] p = line.split("\\s+");
                    if (p.length >= 2) swapFree = Long.parseLong(p[1]);
                }
            }
        } catch (Exception ignored) {}

        List<CodecEntry> codecs = Collections.emptyList();
        try {
            codecs = NativeDecodeProbe.probeCodecEntries(new String[]{
                    "video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01"
            });
        } catch (Throwable ignored) {}

        String fp = currentDeviceFingerprint(context, ffmpegSig, ffprobeSig, libavcodecSig, codecConfigSig);
        return new Snapshot(
                Build.VERSION.SDK_INT, abi, vendor, socMfg, socModel,
                cpuFlags, hasNeon, availCores, possibleCores,
                classifyMemoryTier(totalRam), totalRam, availRam, lowRamDevice, lowMem,
                swapTotal, swapFree, thermal, codecs, fp, vendorQuirkAdvisory(vendor, socModel));
    }

    private static String readFirstLine(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(new File(path)))) {
            return r.readLine();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String readSmallFile(String path, int maxChars) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new FileReader(new File(path)))) {
            char[] buf = new char[1024];
            int n;
            while (sb.length() < maxChars && (n = r.read(buf, 0, Math.min(buf.length, maxChars - sb.length()))) > 0) {
                sb.append(buf, 0, n);
            }
        } catch (Exception ignored) {}
        return sb.toString();
    }

    private static String safeLower(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.US);
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            char[] digits = "0123456789abcdef".toCharArray();
            char[] out = new char[hash.length * 2];
            for (int i = 0; i < hash.length; i++) {
                int v = hash[i] & 0xFF;
                out[i * 2] = digits[v >>> 4];
                out[i * 2 + 1] = digits[v & 0x0F];
            }
            return new String(out);
        } catch (Exception ignored) {
            return "";
        }
    }
}
