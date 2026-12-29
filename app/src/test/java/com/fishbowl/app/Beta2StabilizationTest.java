package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.devices.PlaybackSession;
import com.fishbowl.app.jellyfin.JellyfinApiClient;

import org.json.JSONArray;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

/**
 * Targeted regression suite for v1.5.0-beta.2 stabilization fixes:
 * - Live decoding-codec readback matching
 * - encoding.xml HardwareDecodingCodecs persistence during SW_DECODE_HW_ENCODE & restore
 * - Atomic LinkProperties resolv.conf refresh
 * - Subtitle burn-in accuracy (no false burn-in on direct video; catches burn-in without srcSub)
 * - FFmpeg HDR tonemap / subtitle burn-in telemetry & fatal filter/resource failure detection
 * - BenchmarkRunner MediaCodec decoder flags
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class Beta2StabilizationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @After
    public void tearDown() {
        AppPaths.resetForTesting();
    }

    @Test
    public void codecSetComparisonValidatesNormalizedReadback() {
        JSONArray actual = new JSONArray().put("HEVC").put(" h264 ");
        assertTrue(JellyfinApiClient.areCodecSetsEqual(actual, Arrays.asList("h264", "hevc")));
        assertFalse(JellyfinApiClient.areCodecSetsEqual(actual, Arrays.asList("h264")));
        assertFalse(JellyfinApiClient.areCodecSetsEqual(new JSONArray(), Arrays.asList("h264")));
        assertTrue(JellyfinApiClient.areCodecSetsEqual(null, Collections.emptyList()));
    }

    @Test
    public void mergeEncodingXmlPersistsEmptyAndRestoredHardwareDecodingCodecs() {
        String existing = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<EncodingOptions>\n"
                + "  <HardwareAccelerationType>mediacodec</HardwareAccelerationType>\n"
                + "  <EnableHardwareEncoding>true</EnableHardwareEncoding>\n"
                + "  <EnableTonemapping>true</EnableTonemapping>\n"
                + "  <H264Crf>21</H264Crf>\n"
                + "  <HardwareDecodingCodecs>\n"
                + "    <string>h264</string>\n"
                + "    <string>hevc</string>\n"
                + "  </HardwareDecodingCodecs>\n"
                + "</EncodingOptions>\n";

        assertEquals(Arrays.asList("h264", "hevc"),
                JellyfinEncodingConfig.parseStringListTag(existing, "HardwareDecodingCodecs"));

        JellyfinEncodingConfig.EncodingOptions clearOpts = new JellyfinEncodingConfig.EncodingOptions();
        clearOpts.hardwareAccelerationType = JellyfinEncodingConfig.HW_ACCEL_MEDIACODEC;
        clearOpts.enableHardwareEncoding = true;
        clearOpts.hardwareDecodingCodecs = new ArrayList<>();
        clearOpts.hardwareDecodingCodecsExplicit = true;

        String cleared = JellyfinEncodingConfig.mergeEncodingXml(existing, clearOpts, "/opt/ffmpeg");
        assertTrue(cleared.contains("<HardwareDecodingCodecs />"));
        assertTrue(cleared.contains("<EnableTonemapping>true</EnableTonemapping>"));
        assertTrue(cleared.contains("<H264Crf>21</H264Crf>"));
        assertTrue(JellyfinEncodingConfig.parseStringListTag(cleared, "HardwareDecodingCodecs").isEmpty());

        JellyfinEncodingConfig.EncodingOptions restoreOpts = new JellyfinEncodingConfig.EncodingOptions();
        restoreOpts.hardwareAccelerationType = JellyfinEncodingConfig.HW_ACCEL_MEDIACODEC;
        restoreOpts.enableHardwareEncoding = true;
        restoreOpts.hardwareDecodingCodecs = Arrays.asList("h264", "hevc");
        restoreOpts.hardwareDecodingCodecsExplicit = true;

        String restored = JellyfinEncodingConfig.mergeEncodingXml(cleared, restoreOpts, "/opt/ffmpeg");
        assertEquals(Arrays.asList("h264", "hevc"),
                JellyfinEncodingConfig.parseStringListTag(restored, "HardwareDecodingCodecs"));

        // Non-explicit edits must preserve existing HardwareDecodingCodecs verbatim.
        JellyfinEncodingConfig.EncodingOptions unrelated = new JellyfinEncodingConfig.EncodingOptions();
        unrelated.hardwareAccelerationType = JellyfinEncodingConfig.HW_ACCEL_MEDIACODEC;
        unrelated.hardwareDecodingCodecsExplicit = false;
        String kept = JellyfinEncodingConfig.mergeEncodingXml(existing, unrelated, "/opt/ffmpeg");
        assertEquals(Arrays.asList("h264", "hevc"),
                JellyfinEncodingConfig.parseStringListTag(kept, "HardwareDecodingCodecs"));
    }

    @Test
    public void refreshResolvConfIsAtomicIdempotentAndNoHardcodedDns() throws Exception {
        File filesDir = tempFolder.newFolder("resolv_files");
        AppPaths.setFilesDirForTesting(filesDir);
        assertTrue(JellyfinBootstrapper.refreshResolvConf(null));
        assertFalse("Unchanged DNS must skip redundant write", JellyfinBootstrapper.refreshResolvConf(null));
        File resolv = new File(AppPaths.getPrefixDir(), "etc/resolv.conf");
        assertTrue(resolv.isFile());
        String content = new String(Files.readAllBytes(resolv.toPath()), StandardCharsets.UTF_8);
        assertTrue(content.contains("LinkProperties"));
        assertFalse(content.contains("8.8.8.8"));
        assertFalse(content.contains("1.1.1.1"));
    }

    @Test
    public void subtitleBurnInClassificationMatchesVideoDirectState() {
        JellyfinApiClient.MediaStreamInfo video = new JellyfinApiClient.MediaStreamInfo(
                "Video", "hevc", null, null, null, null, 1920, 1080, 10,
                null, null, 24.0, null, null, null, null,
                true, false, false, 0, null
        );
        JellyfinApiClient.MediaStreamInfo pgsSub = new JellyfinApiClient.MediaStreamInfo(
                "Subtitle", "pgssub", null, "eng", "English PGS", null, null, null, null,
                null, null, null, null, null, null, null,
                false, false, false, 2, null
        );
        JellyfinApiClient.NowPlayingInfo npWithSub = new JellyfinApiClient.NowPlayingInfo(
                "i1", "Sub Movie", "Movie", null, null, null, null, null,
                null, null, Collections.emptyList(), null,
                36_000_000_000L, "t1", null, null, "mkv",
                Arrays.asList(video, pgsSub)
        );
        JellyfinApiClient.NowPlayingInfo npNoSubMeta = new JellyfinApiClient.NowPlayingInfo(
                "i2", "Sub Movie Missing Stream", "Movie", null, null, null, null, null,
                null, null, Collections.emptyList(), null,
                36_000_000_000L, "t2", null, null, "mkv",
                Collections.singletonList(video)
        );

        // Video direct-copied + Subtitle reason must NOT be labeled BURNED_IN.
        JellyfinApiClient.TranscodingInfoDetails directVideoTi = new JellyfinApiClient.TranscodingInfoDetails(
                "aac", "h264", "ts", true, true, 4_000_000L, 24.0, 10.0, 1920, 1080, 2, "none",
                Collections.singletonList("SubtitleCodecNotSupported")
        );
        PlaybackSession directVideoSession = PlaybackSession.fromSession(
                new JellyfinApiClient.SessionInfo(
                        "s1", "d1", "Client", "TV", "1.0", "u1", "suz", "10.0.0.2",
                        true, null, null, false, npWithSub,
                        new JellyfinApiClient.PlayStateInfo(false, 100L, "Transcode", false, null, 2),
                        null, null, Collections.emptyList(), Collections.emptyList(), false,
                        directVideoTi, null
                )
        );
        assertEquals(PlaybackSession.SubtitleMode.TRANSCODING, directVideoSession.getSubtitleMode());

        // Video transcoded + SubtitleCodecNotSupported with missing stream metadata MUST be BURNED_IN.
        JellyfinApiClient.TranscodingInfoDetails burnTi = new JellyfinApiClient.TranscodingInfoDetails(
                "aac", "h264", "ts", false, true, 4_000_000L, 24.0, 10.0, 1920, 1080, 2, "none",
                Collections.singletonList("SubtitleCodecNotSupported")
        );
        PlaybackSession burnMissingMeta = PlaybackSession.fromSession(
                new JellyfinApiClient.SessionInfo(
                        "s2", "d2", "Client", "TV", "1.0", "u1", "suz", "10.0.0.3",
                        true, null, null, false, npNoSubMeta,
                        new JellyfinApiClient.PlayStateInfo(false, 100L, "Transcode", false, null, null),
                        null, null, Collections.emptyList(), Collections.emptyList(), false,
                        burnTi, null
                )
        );
        assertEquals(PlaybackSession.SubtitleMode.BURNED_IN, burnMissingMeta.getSubtitleMode());
    }

    @Test
    public void decodingAllowlistBackfillRespectsCooldownAndVerifiedList() {
        assertEquals(Arrays.asList("h264", "hevc"),
                JellyfinEncodingConfig.decodingCodecListFromVerified("h264_mediacodec,hevc_mediacodec"));
        assertTrue(JellyfinEncodingConfig.shouldBackfillDecodingCodecs(
                Collections.emptyList(), 0L, Arrays.asList("h264", "hevc")));
        assertFalse("Must not backfill while HW cooldown is active",
                JellyfinEncodingConfig.shouldBackfillDecodingCodecs(
                        Collections.emptyList(), System.currentTimeMillis() + 60_000L,
                        Arrays.asList("h264", "hevc")));
        assertFalse("Must not overwrite explicit non-empty allowlist",
                JellyfinEncodingConfig.shouldBackfillDecodingCodecs(
                        Collections.singletonList("h264"), 0L, Arrays.asList("h264", "hevc")));
        assertFalse("Must not backfill when no decoders verified",
                JellyfinEncodingConfig.shouldBackfillDecodingCodecs(
                        Collections.emptyList(), 0L, Collections.emptyList()));
    }

    @Test
    public void hdrTonemapEncodeEnvIsStrictlyOptInAndFailClosed() throws Exception {
        File prefix = tempFolder.newFolder("hdr_prefix");
        File jfDir = new File(prefix, "lib/jellyfin");
        assertTrue(jfDir.mkdirs());
        File controller = new File(jfDir, "MediaBrowser.Controller.dll");
        byte[] content = "stub-controller".getBytes(StandardCharsets.UTF_8);
        Files.write(controller.toPath(), content);
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        byte[] dig = md.digest(content);
        StringBuilder hex = new StringBuilder();
        for (byte b : dig) hex.append(String.format(java.util.Locale.US, "%02x", b & 0xff));
        Files.write(new File(jfDir, ".fishbowl-mediacodec-backend").toPath(),
                (hex.toString() + "\n").getBytes(StandardCharsets.US_ASCII));

        // Stale inherited env var must always be stripped when opt-in is false.
        java.util.Map<String, String> env = new java.util.HashMap<>();
        env.put("FISHBOWL_MEDIACODEC_HDR_TONEMAP_ENC", "1");
        assertTrue(com.fishbowl.app.core.NativeRuntimeCandidate.applyEnvironment(
                env, prefix, true, "h264_mediacodec", "h264_mediacodec", false));
        assertFalse(env.containsKey("FISHBOWL_MEDIACODEC_HDR_TONEMAP_ENC"));

        // Opt-in enabled without h264_mediacodec encoder stays off.
        assertTrue(com.fishbowl.app.core.NativeRuntimeCandidate.applyEnvironment(
                env, prefix, true, "hevc_mediacodec", "hevc_mediacodec", true));
        assertFalse(env.containsKey("FISHBOWL_MEDIACODEC_HDR_TONEMAP_ENC"));

        // Opt-in enabled with verified h264_mediacodec enables flag.
        assertTrue(com.fishbowl.app.core.NativeRuntimeCandidate.applyEnvironment(
                env, prefix, true, "h264_mediacodec", "h264_mediacodec", true));
        assertEquals("1", env.get("FISHBOWL_MEDIACODEC_HDR_TONEMAP_ENC"));

        // Fallback (allowOptIn=false) strips flag immediately.
        assertFalse(com.fishbowl.app.core.NativeRuntimeCandidate.applyEnvironment(
                env, prefix, false, "", "", true));
        assertFalse(env.containsKey("FISHBOWL_MEDIACODEC_HDR_TONEMAP_ENC"));
    }

    @Test
    public void incrementalComponentUpdateReusesUnchangedAndPersistsInstallBench() throws Exception {
        File filesDir = tempFolder.newFolder("inc_files");
        AppPaths.setFilesDirForTesting(filesDir);
        File livePrefix = AppPaths.getPrefixDir();
        // Seed healthy live prefix with all 4 disjoint component anchors.
        writeNonEmpty(new File(livePrefix, "lib/libe_sqlite3.so"), "sqlite");
        writeNonEmpty(new File(livePrefix, "lib/libssl.so.3"), "ssl");
        writeNonEmpty(new File(livePrefix, "opt/jellyfin/bin/ffmpeg"), "ffmpeg");
        writeNonEmpty(new File(livePrefix, "opt/jellyfin/bin/ffprobe"), "ffprobe");
        writeNonEmpty(new File(livePrefix, "lib/dotnet/dotnet"), "dotnet");
        writeNonEmpty(new File(livePrefix, "lib/jellyfin/jellyfin.dll"), "jf-old");
        writeNonEmpty(new File(livePrefix, "lib/jellyfin/MediaBrowser.Controller.dll"), "ctrl-old");
        writeNonEmpty(new File(livePrefix, "lib/jellyfin/jellyfin-web/index.html"), "web");

        // Build a valid tar.gz for ONLY the changed jellyfin component.
        byte[] jfTarGz = buildSingleComponentTarGz(
                new String[]{"lib/jellyfin/jellyfin.dll", "lib/jellyfin/MediaBrowser.Controller.dll"},
                new String[]{"jf-new", "ctrl-new"});
        String shaNative = sha256Hex("nat".getBytes(StandardCharsets.UTF_8));
        String shaDotnet = sha256Hex("dot".getBytes(StandardCharsets.UTF_8));
        String shaWeb = sha256Hex("web".getBytes(StandardCharsets.UTF_8));
        String shaJfNew = sha256Hex(jfTarGz);

        java.util.Map<String, String> prevDigests = new java.util.HashMap<>();
        prevDigests.put("native", shaNative);
        prevDigests.put("dotnet", shaDotnet);
        prevDigests.put("web", shaWeb);
        prevDigests.put("jellyfin", sha256Hex("jf-old-archive".getBytes(StandardCharsets.UTF_8)));

        com.fishbowl.app.install.RuntimePackageStore.writeInstalledManifest(
                new com.fishbowl.app.install.RuntimeManifest(
                        "12.4.0", "tag", "gz", "bundled-xz-split", "prev-combined", 100L,
                        1L, 8, null, "arm64-v8a", 24, 35,
                        "10.0.16-2", "8.1.3-2", "10.0.16-2", "3.55.0", "3.5.10", "12.4.0",
                        "split-components", 0, prevDigests, null));

        // Unchanged components MUST NOT open their streams during incremental update.
        java.util.List<com.fishbowl.app.install.StagedInstall.ComponentSource> comps = Arrays.asList(
                new com.fishbowl.app.install.StagedInstall.ComponentSource("native", shaNative, 10L, () -> {
                    throw new AssertionError("native stream must be skipped");
                }),
                new com.fishbowl.app.install.StagedInstall.ComponentSource("dotnet", shaDotnet, 10L, () -> {
                    throw new AssertionError("dotnet stream must be skipped");
                }),
                new com.fishbowl.app.install.StagedInstall.ComponentSource("web", shaWeb, 10L, () -> {
                    throw new AssertionError("web stream must be skipped");
                }),
                new com.fishbowl.app.install.StagedInstall.ComponentSource("jellyfin", shaJfNew, jfTarGz.length,
                        () -> new java.io.ByteArrayInputStream(jfTarGz))
        );

        com.fishbowl.app.install.StagedInstall.InstallOutcome out =
                com.fishbowl.app.install.StagedInstall.installFromComponents(
                        null, comps, "bundled-xz-split", "12.4.0", "tag", "new-combined",
                        jfTarGz.length + 30L, 1, 0L, false, false,
                        com.fishbowl.app.install.Archives.DefaultPosixOps.INSTANCE,
                        null, null, null, false, true, 3, 500L * 1024L * 1024L);
        assertTrue("Incremental update failed: " + out.getErrorMessage(), out.getSuccess());
        assertEquals("jf-new", new String(Files.readAllBytes(
                new File(livePrefix, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        assertEquals("web", new String(Files.readAllBytes(
                new File(livePrefix, "lib/jellyfin/jellyfin-web/index.html").toPath()), StandardCharsets.UTF_8));
        assertEquals("dotnet", new String(Files.readAllBytes(
                new File(livePrefix, "lib/dotnet/dotnet").toPath()), StandardCharsets.UTF_8));
        assertEquals(shaJfNew, out.getManifest().getComponentDigests().get("jellyfin"));

        java.util.List<org.json.JSONObject> hist = com.fishbowl.app.install.StagedInstall.readInstallBenchHistory(filesDir);
        assertEquals(1, hist.size());
        assertEquals("incremental", hist.get(0).getString("mode"));
        assertEquals(3, hist.get(0).getInt("thermalStatus"));
        assertEquals(3, hist.get(0).getJSONArray("reusedComponents").length());
        assertEquals(1, hist.get(0).getJSONArray("extractedComponents").length());
        assertEquals("jellyfin", hist.get(0).getJSONArray("extractedComponents").getString(0));
    }

    private static void writeNonEmpty(File f, String content) throws Exception {
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] dig = java.security.MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : dig) sb.append(String.format(java.util.Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    private static byte[] buildSingleComponentTarGz(String[] names, String[] contents) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gzos = new java.util.zip.GZIPOutputStream(bos);
             org.apache.commons.compress.archivers.tar.TarArchiveOutputStream tos =
                     new org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(gzos)) {
            tos.setLongFileMode(org.apache.commons.compress.archivers.tar.TarArchiveOutputStream.LONGFILE_POSIX);
            for (int i = 0; i < names.length; i++) {
                byte[] bytes = contents[i].getBytes(StandardCharsets.UTF_8);
                org.apache.commons.compress.archivers.tar.TarArchiveEntry e =
                        new org.apache.commons.compress.archivers.tar.TarArchiveEntry(names[i]);
                e.setSize(bytes.length);
                e.setMode(0644);
                tos.putArchiveEntry(e);
                tos.write(bytes);
                tos.closeArchiveEntry();
            }
            tos.finish();
        }
        return bos.toByteArray();
    }
}
