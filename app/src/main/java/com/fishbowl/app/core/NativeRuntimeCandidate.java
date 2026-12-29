package com.fishbowl.app.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Identifies the isolated integration candidate without silently enabling hardware.
 * Marker files are generated at build time and checked against the installed artifacts.
 * Archive authenticity remains the responsibility of the existing runtime installer.
 */
public final class NativeRuntimeCandidate {
    // Only codecs qualified for real 720p/1080p hardware execution can pass opt-in gating.
    // VP9 (failed 1080p WebM on SM6450) and AV1 (silent SW fallback on 360p) stay excluded.
    public static final Set<String> QUALIFIABLE_MEDIACODEC_CODECS = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList("h264_mediacodec", "hevc_mediacodec")));

    private NativeRuntimeCandidate() {}

    public static boolean hasMediaCodecBackend(File prefix) {
        if (prefix == null) return false;
        File server = new File(prefix, "lib/jellyfin");
        return matches(new File(server, ".fishbowl-mediacodec-backend"),
                new File(server, "MediaBrowser.Controller.dll"));
    }

    public static String sanitizeOptInAllowlist(String rawCsv) {
        if (rawCsv == null || rawCsv.trim().isEmpty()) return "";
        Set<String> kept = new LinkedHashSet<>();
        for (String part : rawCsv.split(",")) {
            String clean = part.trim().toLowerCase(Locale.US);
            if (QUALIFIABLE_MEDIACODEC_CODECS.contains(clean)) {
                kept.add(clean);
            }
        }
        return String.join(",", kept);
    }

    public static void applySafeEnvironment(Map<String, String> env, File prefix) {
        applyEnvironment(env, prefix, false, "", "");
    }

    public static boolean applyEnvironment(Map<String, String> env, File prefix,
                                           boolean allowOptIn,
                                           String verifiedDecodersCsv,
                                           String verifiedEncodersCsv) {
        return applyEnvironment(env, prefix, allowOptIn, verifiedDecodersCsv, verifiedEncodersCsv, false);
    }

    public static boolean applyEnvironment(Map<String, String> env, File prefix,
                                           boolean allowOptIn,
                                           String verifiedDecodersCsv,
                                           String verifiedEncodersCsv,
                                           boolean allowHdrTonemapEncode) {
        // Always strip stale or inherited shell settings first (fail-closed).
        env.remove("FISHBOWL_MEDIACODEC_VERIFIED");
        env.remove("FISHBOWL_MEDIACODEC_DECODERS");
        env.remove("FISHBOWL_MEDIACODEC_ENCODERS");
        env.remove("FISHBOWL_MEDIACODEC_HDR_TONEMAP_ENC");
        env.remove("FISHBOWL_SQLITE_EXPECTED_VERSION");
        boolean backendPresent = prefix != null && hasMediaCodecBackend(prefix);
        if (backendPresent) {
            File lib = new File(prefix, "lib");
            if (matches(new File(lib, ".fishbowl-sqlite-3.55.0"),
                    new File(lib, "libe_sqlite3.so"))) {
                // Jellyfin verifies the actual connected native provider during startup.
                env.put("FISHBOWL_SQLITE_EXPECTED_VERSION", "3.55.0");
            }
        }
        if (allowOptIn && backendPresent) {
            String safeDec = sanitizeOptInAllowlist(verifiedDecodersCsv);
            String safeEnc = sanitizeOptInAllowlist(verifiedEncodersCsv);
            if (!safeDec.isEmpty() || !safeEnc.isEmpty()) {
                env.put("FISHBOWL_MEDIACODEC_VERIFIED", "1");
                if (!safeDec.isEmpty()) env.put("FISHBOWL_MEDIACODEC_DECODERS", safeDec);
                if (!safeEnc.isEmpty()) env.put("FISHBOWL_MEDIACODEC_ENCODERS", safeEnc);
                if (allowHdrTonemapEncode && safeEnc.contains("h264_mediacodec")) {
                    env.put("FISHBOWL_MEDIACODEC_HDR_TONEMAP_ENC", "1");
                }
                return true;
            }
        }
        return false;
    }

    private static final class CachedBinaryDigest {
        final long binaryModified;
        final long binaryLength;
        final String sha256Hex;

        CachedBinaryDigest(long binaryModified, long binaryLength, String sha256Hex) {
            this.binaryModified = binaryModified;
            this.binaryLength = binaryLength;
            this.sha256Hex = sha256Hex;
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, CachedBinaryDigest> BINARY_DIGEST_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    static void clearCacheForTesting() {
        BINARY_DIGEST_CACHE.clear();
    }

    private static boolean matches(File marker, File binary) {
        if (!marker.isFile() || marker.length() > 128 || !binary.isFile()) {
            if (binary != null) {
                BINARY_DIGEST_CACHE.remove(binary.getAbsolutePath());
            }
            return false;
        }
        // Always read the tiny marker digest directly so same-tick, same-length marker overwrites
        // on 1-second ext4/tmpfs mtime ticks can never return a stale cached result.
        String expected;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(marker), StandardCharsets.US_ASCII))) {
            expected = reader.readLine();
        } catch (Exception ignored) {
            return false;
        }
        if (expected == null || !expected.matches("[0-9a-f]{64}")) {
            return false;
        }

        String cacheKey = binary.getAbsolutePath();
        long bMod = binary.lastModified();
        long bLen = binary.length();
        CachedBinaryDigest cached = BINARY_DIGEST_CACHE.get(cacheKey);
        if (cached != null && cached.binaryModified == bMod && cached.binaryLength == bLen) {
            return expected.equals(cached.sha256Hex);
        }

        try (FileInputStream input = new FileInputStream(binary)) {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            byte[] bytes = new byte[32768];
            int n;
            while ((n = input.read(bytes)) != -1) {
                hash.update(bytes, 0, n);
            }
            StringBuilder actual = new StringBuilder(64);
            final char[] hex = "0123456789abcdef".toCharArray();
            for (byte b : hash.digest()) {
                int value = b & 0xff;
                actual.append(hex[value >>> 4]).append(hex[value & 15]);
            }
            String actualHex = actual.toString();
            BINARY_DIGEST_CACHE.put(cacheKey, new CachedBinaryDigest(bMod, bLen, actualHex));
            return expected.equals(actualHex);
        } catch (Exception ignored) {
            return false;
        }
    }
}
