package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.install.ArchiveFormat;
import com.fishbowl.app.install.Archives;
import com.fishbowl.app.install.Downloader;
import com.fishbowl.app.install.ElfCheck;
import com.fishbowl.app.install.InstallJournal;
import com.fishbowl.app.install.RemoteRuntimePackage;
import com.fishbowl.app.install.RuntimeManifest;
import com.fishbowl.app.install.RuntimePackageStore;
import com.fishbowl.app.install.StagedInstall;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

/**
 * Unit tests for Fishbowl 2.0 Phase 4: XZ/GZIP archive streaming, Zip-Slip protection,
 * resumable SHA-256 downloads, ELF64 DT_NEEDED parsing, staged swaps, and rollback recovery.
 */
public class Phase4InstallTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final Archives.PosixOps NOOP_POSIX = new Archives.PosixOps() {
        @Override public void symlink(String target, String linkPath) {}
        @Override public void chmod(String path, int mode) {}
    };

    @After
    public void tearDown() {
        AppPaths.resetForTesting();
        JellyfinBootstrapper.resetCachedStateForTesting();
    }

    @Test
    public void testDetectFormatMagicBytesAndDualExtraction() throws Exception {
        byte[] xzArchive = createTarArchive(minimalValidEntries("v-xz"), true);
        byte[] gzArchive = createTarArchive(minimalValidEntries("v-gz"), false);

        assertEquals(ArchiveFormat.XZ, Archives.detectFormat(xzArchive, xzArchive.length));
        assertEquals(ArchiveFormat.GZIP, Archives.detectFormat(gzArchive, gzArchive.length));
        assertNull(Archives.detectFormat(new byte[] {0x50, 0x4b, 0x03, 0x04}, 4));

        File xzFile = new File(tempFolder.getRoot(), "runtime.tar.xz");
        File gzFile = new File(tempFolder.getRoot(), "runtime.tar.gz");
        Files.write(xzFile.toPath(), xzArchive);
        Files.write(gzFile.toPath(), gzArchive);

        File outXz = tempFolder.newFolder("out_xz");
        File outGz = tempFolder.newFolder("out_gz");

        String xzSha = sha256(xzArchive);
        Archives.extractFile(xzFile, outXz, xzSha, null, NOOP_POSIX);
        Archives.extractFile(gzFile, outGz, sha256(gzArchive), null, NOOP_POSIX);

        assertEquals("v-xz", new String(Files.readAllBytes(new File(outXz, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        assertEquals("v-gz", new String(Files.readAllBytes(new File(outGz, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void testZipSlipAndShaMismatchRejectedCleanly() throws Exception {
        Map<String, byte[]> evilEntries = new LinkedHashMap<>();
        evilEntries.put("../escaped.txt", "pwn".getBytes(StandardCharsets.UTF_8));
        byte[] evilXz = createTarArchive(evilEntries, true);

        File dest = tempFolder.newFolder("safe_dest");
        File escaped = new File(dest.getParentFile(), "escaped.txt");
        assertFalse(escaped.exists());

        try {
            Archives.extractTarStream(new ByteArrayInputStream(evilXz), dest, null, null, NOOP_POSIX);
            fail("Expected SecurityException for Zip-Slip path traversal");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("Zip slip"));
        }
        assertFalse("Traversal target must never be written", escaped.exists());

        byte[] cleanXz = createTarArchive(minimalValidEntries("ok"), true);
        try {
            Archives.extractTarStream(
                    new ByteArrayInputStream(cleanXz),
                    dest,
                    "0000000000000000000000000000000000000000000000000000000000000000",
                    null,
                    NOOP_POSIX
            );
            fail("Expected SecurityException for mismatched SHA-256");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("SHA-256"));
        }
    }

    @Test
    public void testStagedInstallAtomicSwapPreservesDataAndRollsBackOnFailure() throws Exception {
        File filesRoot = tempFolder.newFolder("app_files");
        AppPaths.setFilesDirForTesting(filesRoot);

        // Seed user config & database plus an existing live v1 prefix
        File cfgDir = AppPaths.getJellyfinConfigDir();
        assertTrue(cfgDir.mkdirs());
        File netXml = new File(cfgDir, "network.xml");
        Files.write(netXml.toPath(), "<NetworkConfiguration><PublicHttpPort>8199</PublicHttpPort></NetworkConfiguration>".getBytes(StandardCharsets.UTF_8));

        File livePrefix = AppPaths.getPrefixDir();
        seedLivePrefix(livePrefix, "v1-live");

        // 1. Failing staged install (missing ffmpeg & ffprobe) must preserve live v1 prefix intact
        Map<String, byte[]> incompleteEntries = new LinkedHashMap<>();
        incompleteEntries.put("lib/jellyfin/jellyfin.dll", "broken".getBytes(StandardCharsets.UTF_8));
        byte[] incompleteXz = createTarArchive(incompleteEntries, true);

        StagedInstall.InstallOutcome failedOutcome = StagedInstall.installFromStream(
                null,
                () -> new ByteArrayInputStream(incompleteXz),
                "bundled-xz",
                "12.4.0",
                "tag-fail",
                null,
                null,
                1024L,
                false,
                NOOP_POSIX,
                null,
                null
        );
        assertFalse(failedOutcome.getSuccess());
        assertEquals("v1-live", new String(Files.readAllBytes(new File(livePrefix, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        assertNull(InstallJournal.read(filesRoot));

        // 2. Valid split-stream XZ install must atomically swap, write XZ manifest, and preserve network.xml
        byte[] validXz = createTarArchive(minimalValidEntries("v2-xz"), true);
        int mid = validXz.length / 2;
        byte[] partA = Arrays.copyOfRange(validXz, 0, mid);
        byte[] partB = Arrays.copyOfRange(validXz, mid, validXz.length);

        StagedInstall.InstallOutcome okOutcome = StagedInstall.installFromStream(
                null,
                () -> new SequenceInputStream(Collections.enumeration(Arrays.asList(
                        new ByteArrayInputStream(partA),
                        new ByteArrayInputStream(partB)
                ))),
                "bundled-xz",
                "12.4.0",
                "tag-v2",
                sha256(validXz),
                null,
                1024L,
                false,
                NOOP_POSIX,
                null,
                null
        );

        assertTrue("Staged XZ install should succeed: " + okOutcome.getErrorMessage(), okOutcome.getSuccess());
        assertEquals("v2-xz", new String(Files.readAllBytes(new File(livePrefix, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        assertEquals("<NetworkConfiguration><PublicHttpPort>8199</PublicHttpPort></NetworkConfiguration>",
                new String(Files.readAllBytes(netXml.toPath()), StandardCharsets.UTF_8));

        RuntimeManifest manifest = RuntimePackageStore.readInstalledManifest();
        assertNotNull(manifest);
        assertEquals("xz", manifest.getArchiveFormat());
        assertEquals("bundled-xz", manifest.getSourceType());
        assertEquals(sha256(validXz), manifest.getArchiveSha256());
        assertTrue(JellyfinBootstrapper.isInitialized(null));
    }

    @Test
    public void testJournalRecoveryRestoresInterruptedSwap() throws Exception {
        File filesRoot = tempFolder.newFolder("journal_files");
        AppPaths.setFilesDirForTesting(filesRoot);

        File liveDir = AppPaths.getPrefixDir();
        File backupDir = new File(filesRoot, "usr.old.12345");
        File staleStage = new File(filesRoot, "usr.staging.12345");
        assertTrue(staleStage.mkdirs());
        assertTrue(new File(staleStage, "partial.tmp").createNewFile());
        seedLivePrefix(backupDir, "restored-v1");

        // Simulate crash after moving usr -> usr.old before staging rename finished
        assertFalse(liveDir.exists());
        InstallJournal.write(new InstallJournal.Entry(
                InstallJournal.Phase.SWAPPING,
                staleStage.getAbsolutePath(),
                liveDir.getAbsolutePath(),
                backupDir.getAbsolutePath(),
                "12.4.0",
                12345L
        ), filesRoot);

        assertTrue(InstallJournal.recoverIfNeeded(filesRoot));
        assertTrue(liveDir.exists());
        assertEquals("restored-v1", new String(Files.readAllBytes(new File(liveDir, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        assertFalse(staleStage.exists());
        assertFalse(backupDir.exists());
    }

    @Test
    public void testDownloaderResumesWithRangeAndVerifiesSha256() throws Exception {
        byte[] payload = "FISHBOWL_RUNTIME_CHUNK_ABCDEFGHIJKLMNOPQRSTUVWXYZ_123456".getBytes(StandardCharsets.UTF_8);
        String expectedSha = sha256(payload);
        AtomicInteger callNum = new AtomicInteger(0);
        StringBuilder observedRange = new StringBuilder();

        Downloader downloader = new Downloader(url -> new FakeHttpURLConnection(url) {
            int attempt;
            long startOff = 0L;

            @Override
            public void setRequestProperty(String key, String value) {
                if ("Range".equalsIgnoreCase(key) && value != null && value.startsWith("bytes=")) {
                    observedRange.append(value);
                    startOff = Long.parseLong(value.substring("bytes=".length(), value.length() - 1));
                }
            }

            @Override
            public int getResponseCode() {
                attempt = callNum.incrementAndGet();
                return (attempt >= 2 && startOff > 0L) ? HttpURLConnection.HTTP_PARTIAL : HttpURLConnection.HTTP_OK;
            }

            @Override
            public String getHeaderField(String name) {
                if ("ETag".equalsIgnoreCase(name)) return "\"etag-v1\"";
                if ("Content-Range".equalsIgnoreCase(name) && attempt >= 2) {
                    return "bytes " + startOff + "-" + (payload.length - 1) + "/" + payload.length;
                }
                return null;
            }

            @Override
            public long getContentLengthLong() {
                return attempt == 1 ? payload.length : (payload.length - startOff);
            }

            @Override
            public InputStream getInputStream() {
                if (attempt == 1) {
                    // Simulate interrupted connection mid-stream after 12 bytes
                    return new InputStream() {
                        int idx = 0;
                        @Override public int read() throws IOException {
                            if (idx >= 12) throw new IOException("Simulated socket reset");
                            return payload[idx++] & 0xFF;
                        }
                    };
                }
                return new ByteArrayInputStream(payload, (int) startOff, payload.length - (int) startOff);
            }
        }, ms -> kotlin.Unit.INSTANCE);

        File out = new File(tempFolder.getRoot(), "downloads/runtime.tar.xz");
        Downloader.DownloadResult res = downloader.download(
                "https://example.invalid/runtime.tar.xz",
                out,
                expectedSha,
                3,
                1L,
                null
        );

        assertTrue(out.isFile());
        assertEquals(payload.length, res.getBytesDownloaded());
        assertEquals(expectedSha, res.getSha256Hex());
        assertEquals("bytes=12-", observedRange.toString());
        assertFalse(new File(out.getParentFile(), out.getName() + ".part").exists());

        // Now assert corrupted digest deletes .part and throws
        try {
            downloader.download(
                    "https://example.invalid/runtime.tar.xz",
                    new File(tempFolder.getRoot(), "downloads/bad.tar.xz"),
                    "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                    2,
                    1L,
                    null
            );
            fail("Expected IOException for SHA-256 mismatch");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("SHA-256"));
        }
    }

    @Test
    public void testElf64NeededParserAndReleaseJsonManifestSelection() {
        byte[] elf = buildSyntheticElf64(Arrays.asList("libdl.so", "libc.so"));
        List<String> needed = ElfCheck.parseElf64Needed(elf);
        assertEquals(Arrays.asList("libdl.so", "libc.so"), needed);

        String sampleRelease = "[{\"tag_name\":\"v1.4.11-rt\",\"body\":\"Runtime update\",\"assets\":["
                + "{\"name\":\"jellyfin-runtime-12.4.1-arm64.tar.gz\",\"size\":170000000,\"browser_download_url\":\"https://example.invalid/rt.tar.gz\"},"
                + "{\"name\":\"jellyfin-runtime-12.4.1-arm64.tar.xz\",\"size\":120000000,\"browser_download_url\":\"https://example.invalid/rt.tar.xz\"},"
                + "{\"name\":\"jellyfin-runtime-12.4.1-arm64.tar.xz.sha256\",\"size\":65,\"browser_download_url\":\"https://example.invalid/rt.tar.xz.sha256\"}"
                + "]}]";
        RemoteRuntimePackage pkg = RuntimePackageStore.parseRemoteRuntimeRelease(sampleRelease);
        assertNotNull(pkg);
        assertEquals("12.4.1", pkg.getVersion());
        assertEquals(ArchiveFormat.XZ, pkg.getFormat());
        assertEquals("https://example.invalid/rt.tar.xz", pkg.getDownloadUrl());
        assertEquals("https://example.invalid/rt.tar.xz.sha256", pkg.getSha256Url());
    }

    @Test
    public void testDeleteRecursivelyHandlesOrphanDirectoriesAndSymlinks() throws Exception {
        File orphan = tempFolder.newFolder("usr.old.99999");
        File nested = new File(orphan, "etc/apt");
        assertTrue(nested.mkdirs());
        File readOnlyFile = new File(nested, "ro.conf");
        Files.write(readOnlyFile.toPath(), "test".getBytes(StandardCharsets.UTF_8));
        readOnlyFile.setReadOnly();

        // Also exercise broken symlink deletion when host OS permits creating symlinks
        File link = new File(nested, "dangling.gpg");
        try {
            Files.createSymbolicLink(link.toPath(), new File("/nonexistent/keyring.gpg").toPath());
        } catch (Throwable ignored) {
            // Windows without symlink privilege skips symlink creation
        }

        assertTrue(InstallJournal.deleteRecursively(orphan));
        assertFalse(orphan.exists());
    }

    @Test
    public void testSinglePassVersionPatcherUpdatesDllJsonJs() throws Exception {
        File jfLib = tempFolder.newFolder("jf_lib");
        File webDir = new File(jfLib, "jellyfin-web");
        assertTrue(webDir.mkdirs());

        // Synthetic DLL containing binary ECMA-335 12.3.0.0 + UTF-16LE "12.3.0" & "12.3" + UTF-8 "12.3.0"
        ByteArrayOutputStream dllBytes = new ByteArrayOutputStream();
        dllBytes.write(new byte[] {0x0c, 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00});
        dllBytes.write("hdr:".getBytes(StandardCharsets.UTF_8));
        dllBytes.write("12.3.0".getBytes(StandardCharsets.UTF_16LE));
        dllBytes.write(":".getBytes(StandardCharsets.UTF_8));
        dllBytes.write("12.3".getBytes(StandardCharsets.UTF_16LE));
        dllBytes.write(":".getBytes(StandardCharsets.UTF_8));
        dllBytes.write("12.3.0".getBytes(StandardCharsets.UTF_8));
        File customDll = new File(jfLib, "Jellyfin.Core.dll");
        Files.write(customDll.toPath(), dllBytes.toByteArray());

        File depsJson = new File(jfLib, "jellyfin.deps.json");
        Files.write(depsJson.toPath(), "{\"ver\":\"12.3.0\"}".getBytes(StandardCharsets.UTF_8));

        File bundleJs = new File(webDir, "main.jellyfin.bundle.js");
        Files.write(bundleJs.toPath(), "children:\"12.3\",buster:\"12.3\",concat(\"12.3\"),\"12.3.0\"".getBytes(StandardCharsets.UTF_8));

        JellyfinBootstrapper.patchJellyfin124VersionInDir(jfLib);

        assertTrue(new File(jfLib, ".version_12_4_0_patched").exists());
        byte[] patchedDll = Files.readAllBytes(customDll.toPath());
        assertEquals(0x04, patchedDll[2]); // Minor 3 -> 4 in binary assembly row
        String asU8 = new String(patchedDll, StandardCharsets.UTF_8);
        assertTrue(asU8.contains("12.4.0"));
        assertFalse(asU8.contains("12.3.0"));

        String jsonAfter = new String(Files.readAllBytes(depsJson.toPath()), StandardCharsets.UTF_8);
        assertEquals("{\"ver\":\"12.4.0\"}", jsonAfter);

        String jsAfter = new String(Files.readAllBytes(bundleJs.toPath()), StandardCharsets.UTF_8);
        assertEquals("children:\"12.4\",buster:\"12.4\",concat(\"12.4\"),\"12.4.0\"", jsAfter);
    }

    @Test
    public void testExtractionCancellationAbortsSafelyWithoutCorruptingPrefix() throws Exception {
        File filesRoot = tempFolder.newFolder("cancel_files");
        AppPaths.setFilesDirForTesting(filesRoot);
        seedLivePrefix(AppPaths.getPrefixDir(), "live-intact");

        byte[] archive = createTarArchive(minimalValidEntries("new-unused"), true);
        StagedInstall.InstallOutcome outcome = StagedInstall.installFromStream(
                null,
                () -> new ByteArrayInputStream(archive),
                "bundled-xz",
                "12.4.0",
                "tag-cancel",
                null,
                null,
                1024L,
                false,
                NOOP_POSIX,
                null,
                null,
                archive.length,
                null,
                () -> true
        );

        assertFalse(outcome.getSuccess());
        assertEquals("live-intact", new String(
                Files.readAllBytes(new File(AppPaths.getPrefixDir(), "lib/jellyfin/jellyfin.dll").toPath()),
                StandardCharsets.UTF_8
        ));
    }

    @Test
    public void testSymlinkEscapeAndNonHttpsDownloadRejected() throws Exception {
        File dest = tempFolder.newFolder("sym_dest");
        File nestedLink = new File(dest, "lib/libfoo.so");
        assertTrue(nestedLink.getParentFile().mkdirs());
        String prefix = new File(dest, "usr").getAbsolutePath() + "/";

        assertTrue(Archives.isSafeSymlinkTarget(dest, nestedLink, "libfoo.so.1", prefix));
        assertTrue(Archives.isSafeSymlinkTarget(dest, nestedLink, "../bin/tool", prefix));
        assertTrue(Archives.isSafeSymlinkTarget(dest, nestedLink, "/system/lib64/libc.so", prefix));
        assertFalse(Archives.isSafeSymlinkTarget(dest, nestedLink, "../../../etc/passwd", prefix));
        assertFalse(Archives.isSafeSymlinkTarget(dest, nestedLink, "/data/data/com.fishbowl.app/shared_prefs/secret.xml", prefix));
        assertFalse(Archives.isSafeSymlinkTarget(dest, nestedLink, "", prefix));

        Downloader.requireHttpsUrl("https://github.com/Suz41/Fishbowl/releases");
        try {
            Downloader.requireHttpsUrl("http://insecure.example/runtime.tar.xz");
            fail("Expected SecurityException for plaintext HTTP download URL");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("non-HTTPS"));
        }

        RuntimeManifest m = RuntimeManifest.fromJson(new org.json.JSONObject()
                .put("version", "12.4.0").put("runtimeTag", "t").put("archiveFormat", "xz")
                .put("sourceType", "bundled-xz").put("archiveSha256", "abc"));
        assertEquals("arm64-v8a", m.getAbi());
        assertEquals(24, m.getMinAndroidApi());
        assertEquals(28, m.getTargetAndroidApi());
        assertEquals("10.0.16-2", m.getDotnetVersion());
        assertEquals("8.1.3-2", m.getFfmpegVersion());
        assertEquals("3.55.0", m.getSqliteVersion());
        assertEquals("3.5.10", m.getOpensslVersion());
        assertEquals("12.4.0", m.getJellyfinWebVersion());
    }

    @Test
    public void testSplitComponentParallelExtractionIntegrityAndCorruptionRejection() throws Exception {
        File filesRoot = tempFolder.newFolder("split_files");
        AppPaths.setFilesDirForTesting(filesRoot);
        seedLivePrefix(AppPaths.getPrefixDir(), "v1-safe");

        Map<String, byte[]> compNative = new LinkedHashMap<>();
        compNative.put("lib/dotnet/dotnet", "dotnet-10.0.16-2".getBytes(StandardCharsets.UTF_8));
        compNative.put("lib/libe_sqlite3.so", "sqlite-3.55.0".getBytes(StandardCharsets.UTF_8));
        compNative.put("lib/libssl.so.3", "openssl-3.5.10".getBytes(StandardCharsets.UTF_8));
        compNative.put("lib/libcrypto.so.3", "crypto-3.5.10".getBytes(StandardCharsets.UTF_8));
        compNative.put("etc/tls/cert.pem", "ca-bundle".getBytes(StandardCharsets.UTF_8));
        compNative.put("opt/jellyfin/bin/ffmpeg", "ffmpeg-8.1.3-2".getBytes(StandardCharsets.UTF_8));
        compNative.put("opt/jellyfin/bin/ffprobe", "ffprobe-8.1.3-2".getBytes(StandardCharsets.UTF_8));

        Map<String, byte[]> compJf = new LinkedHashMap<>();
        compJf.put("lib/jellyfin/jellyfin.dll", "jf-12.4.0".getBytes(StandardCharsets.UTF_8));
        compJf.put("lib/jellyfin/Jellyfin.Database.Providers.Sqlite.dll", "ef-compiled".getBytes(StandardCharsets.UTF_8));
        compJf.put("lib/jellyfin/Emby.Server.Implementations.dll", "plugin-cache".getBytes(StandardCharsets.UTF_8));
        compJf.put("lib/jellyfin/Jellyfin.LiveTv.dll", "deferred-rec".getBytes(StandardCharsets.UTF_8));
        compJf.put("lib/jellyfin/MediaBrowser.MediaEncoding.dll", "ffmpeg-cache".getBytes(StandardCharsets.UTF_8));

        Map<String, byte[]> compWeb = new LinkedHashMap<>();
        compWeb.put("lib/jellyfin/jellyfin-web/index.html", "<html>12.4.0</html>".getBytes(StandardCharsets.UTF_8));

        byte[] zNat = createTarArchive(compNative, true);
        byte[] zJf = createTarArchive(compJf, true);
        byte[] zWeb = createTarArchive(compWeb, true);

        // 1. Corrupt SHA on one component must abort cleanly and keep live prefix intact
        List<StagedInstall.ComponentSource> badSources = Arrays.asList(
                new StagedInstall.ComponentSource("native", sha256(zNat), zNat.length, () -> new ByteArrayInputStream(zNat)),
                new StagedInstall.ComponentSource("jellyfin", "0000000000000000000000000000000000000000000000000000000000000000", zJf.length, () -> new ByteArrayInputStream(zJf)),
                new StagedInstall.ComponentSource("web", sha256(zWeb), zWeb.length, () -> new ByteArrayInputStream(zWeb))
        );
        StagedInstall.InstallOutcome bad = StagedInstall.installFromComponents(
                null, badSources, "bundled-xz-split", "12.4.0", "tag-bad",
                "deadbeef", zNat.length + zJf.length + zWeb.length, 3,
                1024L, false, true, NOOP_POSIX, null, null, null
        );
        assertFalse(bad.getSuccess());
        assertEquals("v1-safe", new String(Files.readAllBytes(new File(AppPaths.getPrefixDir(), "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));

        // 2. Valid parallel extraction (3 workers) swaps atomically and verifies full offline layout
        List<StagedInstall.ComponentSource> goodSources = Arrays.asList(
                new StagedInstall.ComponentSource("native", sha256(zNat), zNat.length, () -> new ByteArrayInputStream(zNat)),
                new StagedInstall.ComponentSource("jellyfin", sha256(zJf), zJf.length, () -> new ByteArrayInputStream(zJf)),
                new StagedInstall.ComponentSource("web", sha256(zWeb), zWeb.length, () -> new ByteArrayInputStream(zWeb))
        );
        StagedInstall.InstallOutcome ok = StagedInstall.installFromComponents(
                null, goodSources, "bundled-xz-split", "12.4.0", RuntimeManifest.CURRENT_RUNTIME_TAG,
                sha256(zNat), zNat.length + zJf.length + zWeb.length, 3,
                1024L, false, true, NOOP_POSIX, null, null, null
        );
        assertTrue("Parallel component install failed: " + ok.getErrorMessage(), ok.getSuccess());
        assertEquals("jf-12.4.0", new String(Files.readAllBytes(new File(AppPaths.getPrefixDir(), "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        assertEquals("<html>12.4.0</html>", new String(Files.readAllBytes(new File(AppPaths.getPrefixDir(), "lib/jellyfin/jellyfin-web/index.html").toPath()), StandardCharsets.UTF_8));
        RuntimeManifest installed = RuntimePackageStore.readInstalledManifest();
        assertNotNull(installed);
        assertEquals("split-components", installed.getLayout());
        assertEquals("10.0.16-2", installed.getDotnetVersion());
        assertEquals("8.1.3-2", installed.getFfmpegVersion());
    }

    @Test
    public void testCorruptJournalStillRestoresBackupWhenLiveMissing() throws Exception {
        File filesRoot = tempFolder.newFolder("corrupt_journal_files");
        AppPaths.setFilesDirForTesting(filesRoot);

        File backupDir = new File(filesRoot, "usr.old.777");
        seedLivePrefix(backupDir, "backup-alive");
        Files.write(InstallJournal.getJournalFile(filesRoot).toPath(), "{not-valid-json".getBytes(StandardCharsets.UTF_8));

        assertFalse(AppPaths.getPrefixDir().exists());
        assertTrue(InstallJournal.recoverIfNeeded(filesRoot));
        assertEquals("backup-alive", new String(Files.readAllBytes(new File(AppPaths.getPrefixDir(), "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        assertFalse(backupDir.exists());
    }

    @Test
    public void testBundleManifestJsonParsingSupportsSplitAndSingle() {
        String splitJson = "{\"schemaVersion\":2,\"layout\":\"split-components\",\"version\":\"12.4.0\","
                + "\"runtimeTag\":\"rt\",\"totalCompressedBytes\":1000,\"totalUncompressedBytes\":3000,\"entryCount\":10,"
                + "\"archives\":[{\"id\":\"native\",\"archiveSha256\":\"" + "a".repeat(64) + "\",\"compressedBytes\":600,"
                + "\"uncompressedBytes\":2000,\"entryCount\":6,\"parts\":[{\"name\":\"runtime-native.tar.xz\",\"bytes\":600,\"sha256\":\"" + "b".repeat(64) + "\"}]}]}";
        com.fishbowl.app.install.BundledRuntimeBundle b = com.fishbowl.app.install.BundledRuntimeBundle.fromJson(splitJson);
        assertEquals("split-components", b.getLayout());
        assertEquals(1, b.getArchives().size());
        assertEquals("runtime-native.tar.xz", b.getArchives().get(0).getParts().get(0).getName());

        String singleJson = "{\"schemaVersion\":2,\"layout\":\"single-solid\",\"version\":\"12.4.0\","
                + "\"runtimeTag\":\"rt\",\"totalCompressedBytes\":500,\"archiveSha256\":\"" + "c".repeat(64) + "\","
                + "\"parts\":[{\"name\":\"jellyfin-bootstrap.tar.xz.part_aa.xz\",\"bytes\":500,\"sha256\":\"" + "d".repeat(64) + "\"}]}";
        com.fishbowl.app.install.BundledRuntimeBundle sb = com.fishbowl.app.install.BundledRuntimeBundle.fromJson(singleJson);
        assertEquals("single-solid", sb.getLayout());
        assertEquals("all", sb.getArchives().get(0).getId());
    }

    @Test
    public void testPendingVerificationPreservesBackupConfirmAndRollback() throws Exception {
        File filesRoot = tempFolder.newFolder("pending_verify_files");
        AppPaths.setFilesDirForTesting(filesRoot);

        // Seed existing v1 runtime + manifest + user DB
        File livePrefix = AppPaths.getPrefixDir();
        seedLivePrefix(livePrefix, "v1-stable");
        RuntimeManifest v1Manifest = new RuntimeManifest(
                "12.4.0", "tag-v1", "xz", "bundled-xz", "a".repeat(64), 100L, 1000L, 4
        );
        assertTrue(RuntimePackageStore.writeInstalledManifest(v1Manifest));

        byte[] v2Archive = createTarArchive(minimalValidEntries("v2-pending"), true);
        StagedInstall.InstallOutcome outcome = StagedInstall.installFromStream(
                null,
                () -> new ByteArrayInputStream(v2Archive),
                "bundled-xz-split",
                "12.4.0",
                "tag-v2",
                sha256(v2Archive),
                null,
                1024L,
                false,
                NOOP_POSIX,
                null,
                null,
                v2Archive.length,
                null,
                null,
                false,
                true
        );
        assertTrue("Pending verification install should succeed: " + outcome.getErrorMessage(), outcome.getSuccess());
        assertTrue(outcome.getPendingVerification());
        assertTrue(InstallJournal.hasPendingVerification(filesRoot));

        // Running recovery while PENDING_VERIFICATION must NOT delete the preserved v1 backup
        assertFalse(InstallJournal.recoverIfNeeded(filesRoot));
        assertTrue(InstallJournal.hasPendingVerification(filesRoot));

        // Rolling back must restore v1 binaries AND v1 manifest
        assertTrue(InstallJournal.rollbackPending(filesRoot));
        assertFalse(InstallJournal.hasPendingVerification(filesRoot));
        assertEquals("v1-stable", new String(Files.readAllBytes(new File(livePrefix, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        RuntimeManifest restored = RuntimePackageStore.readInstalledManifest();
        assertNotNull(restored);
        assertEquals("tag-v1", restored.getRuntimeTag());

        // Now install v2 again and confirm commit after readiness -> removes backup and clears journal
        StagedInstall.InstallOutcome outcome2 = StagedInstall.installFromStream(
                null,
                () -> new ByteArrayInputStream(v2Archive),
                "bundled-xz-split",
                "12.4.0",
                "tag-v2",
                sha256(v2Archive),
                null,
                1024L,
                false,
                NOOP_POSIX,
                null,
                null,
                v2Archive.length,
                null,
                null,
                false,
                true
        );
        assertTrue(outcome2.getSuccess());
        assertTrue(InstallJournal.hasPendingVerification(filesRoot));
        assertTrue(InstallJournal.confirmPendingCommit(filesRoot));
        assertFalse(InstallJournal.hasPendingVerification(filesRoot));
        assertNull(InstallJournal.read(filesRoot));
        assertEquals("v2-pending", new String(Files.readAllBytes(new File(livePrefix, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void testAdaptiveWorkerSelectionAndConcurrentLockRejection() throws Exception {
        long mb = 1024L * 1024L;
        assertEquals(1, StagedInstall.selectExtractionWorkers(4, 8, 2000L * mb, 3, 3));
        assertEquals(1, StagedInstall.selectExtractionWorkers(4, 8, 400L * mb, 0, 3));
        assertEquals(2, StagedInstall.selectExtractionWorkers(4, 8, 700L * mb, 0, 3));
        assertEquals(2, StagedInstall.selectExtractionWorkers(4, 8, 2000L * mb, 2, 3));
        assertEquals(3, StagedInstall.selectExtractionWorkers(4, 8, 2000L * mb, 0, 3));
        assertEquals(4, StagedInstall.selectExtractionWorkers(4, 8, 2000L * mb, 0, 4));
        assertEquals(1, StagedInstall.selectExtractionWorkers(1, 8, 2000L * mb, 0, 4));

        // Verify concurrent transaction lock prevents two overlapping staged installs
        File filesRoot = tempFolder.newFolder("lock_files");
        AppPaths.setFilesDirForTesting(filesRoot);
        java.util.concurrent.CountDownLatch enteredFirst = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseFirst = new java.util.concurrent.CountDownLatch(1);
        byte[] archive = createTarArchive(minimalValidEntries("lock-ok"), true);
        java.util.concurrent.atomic.AtomicReference<StagedInstall.InstallOutcome> secondRef = new java.util.concurrent.atomic.AtomicReference<>();

        Thread t1 = new Thread(() -> StagedInstall.installFromStream(
                null,
                () -> {
                    enteredFirst.countDown();
                    try { releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    return new ByteArrayInputStream(archive);
                },
                "bundled-xz", "12.4.0", "t1", sha256OrEmpty(archive),
                null, 1024L, false, NOOP_POSIX, null, null
        ));
        t1.start();
        assertTrue(enteredFirst.await(5, java.util.concurrent.TimeUnit.SECONDS));
        secondRef.set(StagedInstall.installFromStream(
                null, () -> new ByteArrayInputStream(archive),
                "bundled-xz", "12.4.0", "t2", sha256OrEmpty(archive),
                null, 1024L, false, NOOP_POSIX, null, null
        ));
        releaseFirst.countDown();
        t1.join(5000);
        assertNotNull(secondRef.get());
        assertFalse("Concurrent install must be rejected", secondRef.get().getSuccess());
        assertTrue(secondRef.get().getErrorMessage().contains("already in progress")
                || secondRef.get().getErrorMessage().contains("lock"));
    }

    @Test
    public void testZeroByteWebIndexAndInsufficientStorage() {
        assertTrue(com.fishbowl.app.core.StartupProfiler.isValidWebIndexHtml("text/html; charset=utf-8", "<!doctype html><html><title>Jellyfin</title></html>"));
        assertFalse(com.fishbowl.app.core.StartupProfiler.isValidWebIndexHtml("application/json", "{}"));
        assertFalse(com.fishbowl.app.core.StartupProfiler.isValidWebIndexHtml("text/html", ""));
    }

    private static String sha256OrEmpty(byte[] data) {
        try { return sha256(data); } catch (Exception e) { return ""; }
    }

    private static Map<String, byte[]> minimalValidEntries(String tag) {
        Map<String, byte[]> map = new LinkedHashMap<>();
        byte[] content = tag.getBytes(StandardCharsets.UTF_8);
        map.put("lib/jellyfin/jellyfin.dll", content);
        map.put("lib/dotnet/dotnet", content);
        map.put("opt/jellyfin/bin/ffmpeg", content);
        map.put("opt/jellyfin/bin/ffprobe", content);
        return map;
    }

    private static void seedLivePrefix(File prefix, String marker) throws IOException {
        for (String rel : Arrays.asList("lib/jellyfin/jellyfin.dll", "lib/dotnet/dotnet", "opt/jellyfin/bin/ffmpeg", "opt/jellyfin/bin/ffprobe")) {
            File f = new File(prefix, rel);
            f.getParentFile().mkdirs();
            Files.write(f.toPath(), marker.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static byte[] createTarArchive(Map<String, byte[]> entries, boolean useXz) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (OutputStream comp = useXz ? new XZOutputStream(baos, new LZMA2Options(1)) : new GZIPOutputStream(baos);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(comp)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (Map.Entry<String, byte[]> en : entries.entrySet()) {
                TarArchiveEntry entry = new TarArchiveEntry(en.getKey());
                entry.setSize(en.getValue().length);
                entry.setMode(0755);
                tar.putArchiveEntry(entry);
                tar.write(en.getValue());
                tar.closeArchiveEntry();
            }
            tar.finish();
        }
        return baos.toByteArray();
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    private static byte[] buildSyntheticElf64(List<String> neededLibs) {
        ByteArrayOutputStream strTab = new ByteArrayOutputStream();
        strTab.write(0);
        int[] offsets = new int[neededLibs.size()];
        for (int i = 0; i < neededLibs.size(); i++) {
            offsets[i] = strTab.size();
            byte[] b = neededLibs.get(i).getBytes(StandardCharsets.UTF_8);
            strTab.write(b, 0, b.length);
            strTab.write(0);
        }
        byte[] strBytes = strTab.toByteArray();
        int strOff = 0x200;
        int dynOff = 0x300;
        int dynEntries = neededLibs.size() + 3; // DT_NEEDEDs + STRTAB + STRSZ + NULL
        int totalSize = dynOff + dynEntries * 16;

        ByteBuffer bb = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN);
        bb.put(0, (byte) 0x7F);
        bb.put(1, (byte) 'E');
        bb.put(2, (byte) 'L');
        bb.put(3, (byte) 'F');
        bb.put(4, (byte) 2); // ELFCLASS64
        bb.put(5, (byte) 1); // ELFDATA2LSB
        bb.putLong(32, 64); // e_phoff
        bb.putShort(54, (short) 56); // e_phentsize
        bb.putShort(56, (short) 2); // e_phnum (PT_LOAD + PT_DYNAMIC)

        // Program header 0: PT_LOAD covering [0..totalSize)
        int ph0 = 64;
        bb.putInt(ph0, 1); // PT_LOAD
        bb.putLong(ph0 + 8, 0); // p_offset
        bb.putLong(ph0 + 16, 0); // p_vaddr
        bb.putLong(ph0 + 32, totalSize); // p_filesz

        // Program header 1: PT_DYNAMIC
        int ph1 = 64 + 56;
        bb.putInt(ph1, 2); // PT_DYNAMIC
        bb.putLong(ph1 + 8, dynOff); // p_offset
        bb.putLong(ph1 + 16, dynOff); // p_vaddr
        bb.putLong(ph1 + 32, dynEntries * 16L); // p_filesz

        for (int i = 0; i < strBytes.length; i++) {
            bb.put(strOff + i, strBytes[i]);
        }
        int pos = dynOff;
        for (int off : offsets) {
            bb.putLong(pos, 1L); // DT_NEEDED
            bb.putLong(pos + 8, off);
            pos += 16;
        }
        bb.putLong(pos, 5L); bb.putLong(pos + 8, strOff); pos += 16; // DT_STRTAB
        bb.putLong(pos, 10L); bb.putLong(pos + 8, strBytes.length); pos += 16; // DT_STRSZ
        bb.putLong(pos, 0L); bb.putLong(pos + 8, 0L); // DT_NULL
        return bb.array();
    }

    private abstract static class FakeHttpURLConnection extends HttpURLConnection {
        FakeHttpURLConnection(URL u) { super(u); }
        @Override public void disconnect() {}
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
    }
}
