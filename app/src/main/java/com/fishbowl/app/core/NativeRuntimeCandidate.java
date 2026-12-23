package com.fishbowl.app.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * Identifies the isolated integration candidate without silently enabling hardware.
 * Marker files are generated at build time and checked against the installed artifacts.
 * Archive authenticity remains the responsibility of the existing runtime installer.
 */
public final class NativeRuntimeCandidate {
    private NativeRuntimeCandidate() {}

    public static boolean hasMediaCodecBackend(File prefix) {
        if (prefix == null) return false;
        File server = new File(prefix, "lib/jellyfin");
        return matches(new File(server, ".fishbowl-mediacodec-backend"),
                new File(server, "MediaBrowser.Controller.dll"));
    }

    public static void applySafeEnvironment(Map<String, String> env, File prefix) {
        // Prevent stale or inherited shell settings from enabling an unqualified backend.
        env.remove("FISHBOWL_MEDIACODEC_VERIFIED");
        env.remove("FISHBOWL_MEDIACODEC_DECODERS");
        env.remove("FISHBOWL_MEDIACODEC_ENCODERS");
        env.remove("FISHBOWL_SQLITE_EXPECTED_VERSION");
        if (prefix != null && hasMediaCodecBackend(prefix)) {
            File lib = new File(prefix, "lib");
            if (matches(new File(lib, ".fishbowl-sqlite-3.55.0"),
                    new File(lib, "libe_sqlite3.so"))) {
                // Jellyfin verifies the actual connected native provider during startup.
                env.put("FISHBOWL_SQLITE_EXPECTED_VERSION", "3.55.0");
            }
        }
    }

    private static boolean matches(File marker, File binary) {
        if (!marker.isFile() || marker.length() > 128 || !binary.isFile()) return false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(marker), StandardCharsets.US_ASCII));
             FileInputStream input = new FileInputStream(binary)) {
            String expected = reader.readLine();
            if (expected == null || !expected.matches("[0-9a-f]{64}")) return false;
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
            return expected.contentEquals(actual);
        } catch (Exception ignored) {
            return false;
        }
    }
}
