package com.fishbowl.app.core;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class NativeRuntimeCandidateTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(bytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    @Test
    public void hasMediaCodecBackendRequiresMatchingSha256Marker() throws Exception {
        File prefix = temp.newFolder("prefix");
        File jfDir = new File(prefix, "lib/jellyfin");
        assertTrue(jfDir.mkdirs());
        File dll = new File(jfDir, "MediaBrowser.Controller.dll");
        File marker = new File(jfDir, ".fishbowl-mediacodec-backend");

        byte[] content = "patched-mediacodec-controller-dll".getBytes(StandardCharsets.UTF_8);
        Files.write(dll.toPath(), content);
        assertFalse(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));

        Files.write(marker.toPath(), ("0".repeat(64) + "\n").getBytes(StandardCharsets.US_ASCII));
        assertFalse(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));

        Files.write(marker.toPath(), (sha256Hex(content) + "\n").getBytes(StandardCharsets.US_ASCII));
        assertTrue(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));
    }

    @Test
    public void applySafeEnvironmentAlwaysStripsHardwareFlagsAndGatesSqliteVersion() throws Exception {
        File prefix = temp.newFolder("prefix_env");
        File jfDir = new File(prefix, "lib/jellyfin");
        File libDir = new File(prefix, "lib");
        assertTrue(jfDir.mkdirs());

        Map<String, String> env = new HashMap<>();
        env.put("FISHBOWL_MEDIACODEC_VERIFIED", "1");
        env.put("FISHBOWL_MEDIACODEC_DECODERS", "h264_mediacodec,hevc_mediacodec");
        env.put("FISHBOWL_MEDIACODEC_ENCODERS", "h264_mediacodec");
        env.put("FISHBOWL_SQLITE_EXPECTED_VERSION", "3.55.0");

        // No markers: everything stripped
        NativeRuntimeCandidate.applySafeEnvironment(env, prefix);
        assertNull(env.get("FISHBOWL_MEDIACODEC_VERIFIED"));
        assertNull(env.get("FISHBOWL_MEDIACODEC_DECODERS"));
        assertNull(env.get("FISHBOWL_MEDIACODEC_ENCODERS"));
        assertNull(env.get("FISHBOWL_SQLITE_EXPECTED_VERSION"));

        // Matching backend + SQLite markers: still strips MediaCodec flags, enables SQLite check
        byte[] dllBytes = "ctrl".getBytes(StandardCharsets.UTF_8);
        byte[] sqliteBytes = "sqlite3550".getBytes(StandardCharsets.UTF_8);
        Files.write(new File(jfDir, "MediaBrowser.Controller.dll").toPath(), dllBytes);
        Files.write(new File(jfDir, ".fishbowl-mediacodec-backend").toPath(),
                (sha256Hex(dllBytes) + "\n").getBytes(StandardCharsets.US_ASCII));
        Files.write(new File(libDir, "libe_sqlite3.so").toPath(), sqliteBytes);
        Files.write(new File(libDir, ".fishbowl-sqlite-3.55.0").toPath(),
                (sha256Hex(sqliteBytes) + "\n").getBytes(StandardCharsets.US_ASCII));

        env.put("FISHBOWL_MEDIACODEC_VERIFIED", "1");
        NativeRuntimeCandidate.applySafeEnvironment(env, prefix);
        assertNull(env.get("FISHBOWL_MEDIACODEC_VERIFIED"));
        assertEquals("3.55.0", env.get("FISHBOWL_SQLITE_EXPECTED_VERSION"));
    }

    @Test
    public void applyEnvironmentOptInAllowsOnlyQualifiedH264AndHevc() throws Exception {
        File prefix = temp.newFolder("prefix_optin");
        File jfDir = new File(prefix, "lib/jellyfin");
        assertTrue(jfDir.mkdirs());
        byte[] dllBytes = "ctrl-optin".getBytes(StandardCharsets.UTF_8);
        Files.write(new File(jfDir, "MediaBrowser.Controller.dll").toPath(), dllBytes);
        Files.write(new File(jfDir, ".fishbowl-mediacodec-backend").toPath(),
                (sha256Hex(dllBytes) + "\n").getBytes(StandardCharsets.US_ASCII));

        assertEquals("h264_mediacodec,hevc_mediacodec",
                NativeRuntimeCandidate.sanitizeOptInAllowlist(
                        "h264_mediacodec, vp9_mediacodec, hevc_mediacodec, av1_mediacodec, bogus"));

        Map<String, String> env = new HashMap<>();
        assertTrue(NativeRuntimeCandidate.applyEnvironment(
                env, prefix, true,
                "h264_mediacodec,vp9_mediacodec,hevc_mediacodec,av1_mediacodec",
                "h264_mediacodec,vp9_mediacodec"));
        assertEquals("1", env.get("FISHBOWL_MEDIACODEC_VERIFIED"));
        assertEquals("h264_mediacodec,hevc_mediacodec", env.get("FISHBOWL_MEDIACODEC_DECODERS"));
        assertEquals("h264_mediacodec", env.get("FISHBOWL_MEDIACODEC_ENCODERS"));

        // Opt-in with only disallowed codecs (vp9/av1) stays disabled (fail-closed)
        Map<String, String> blocked = new HashMap<>();
        assertFalse(NativeRuntimeCandidate.applyEnvironment(
                blocked, prefix, true, "vp9_mediacodec,av1_mediacodec", ""));
        assertNull(blocked.get("FISHBOWL_MEDIACODEC_VERIFIED"));
    }

    @Test
    public void matchCacheInvalidatesOnBinaryOrMarkerChangeAndRemoval() throws Exception {
        NativeRuntimeCandidate.clearCacheForTesting();
        File prefix = temp.newFolder("prefix_cache");
        File jfDir = new File(prefix, "lib/jellyfin");
        assertTrue(jfDir.mkdirs());
        File dll = new File(jfDir, "MediaBrowser.Controller.dll");
        File marker = new File(jfDir, ".fishbowl-mediacodec-backend");

        byte[] good = "controller-v1".getBytes(StandardCharsets.UTF_8);
        Files.write(dll.toPath(), good);
        Files.write(marker.toPath(), (sha256Hex(good) + "\n").getBytes(StandardCharsets.US_ASCII));
        assertTrue(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));
        // Second call hits stat cache on unchanged files.
        assertTrue(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));

        // Replacing binary with different length must invalidate immediately.
        byte[] tampered = "controller-v1-tampered".getBytes(StandardCharsets.UTF_8);
        Files.write(dll.toPath(), tampered);
        assertFalse(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));

        // Updating marker to match new binary restores true.
        Files.write(marker.toPath(), (sha256Hex(tampered) + "\n").getBytes(StandardCharsets.US_ASCII));
        assertTrue(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));

        // Replacing same-length binary with a newer timestamp must invalidate too.
        byte[] sameLen = "controller-v2-tampered".getBytes(StandardCharsets.UTF_8);
        assertEquals(tampered.length, sameLen.length);
        long oldMod = dll.lastModified();
        Files.write(dll.toPath(), sameLen);
        assertTrue(dll.setLastModified(oldMod + 2_000L));
        assertFalse(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));

        // Deleting marker invalidates immediately.
        assertTrue(marker.delete());
        assertFalse(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));

        // Same-tick, same-length marker overwrite must invalidate immediately too.
        byte[] wrongDigest = ("0".repeat(64) + "\n").getBytes(StandardCharsets.US_ASCII);
        byte[] rightDigest = (sha256Hex(sameLen) + "\n").getBytes(StandardCharsets.US_ASCII);
        assertEquals(wrongDigest.length, rightDigest.length);
        Files.write(marker.toPath(), wrongDigest);
        long sameTick = marker.lastModified();
        assertFalse(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));
        Files.write(marker.toPath(), rightDigest);
        marker.setLastModified(sameTick);
        assertTrue(NativeRuntimeCandidate.hasMediaCodecBackend(prefix));
    }
}
