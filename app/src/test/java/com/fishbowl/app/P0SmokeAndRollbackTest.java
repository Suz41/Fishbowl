package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.core.NativeExecutables;
import com.fishbowl.app.diagnostics.BugReportHelper;
import com.fishbowl.app.install.Archives;
import com.fishbowl.app.install.ElfCheck;
import com.fishbowl.app.install.InstallJournal;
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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Regression suite for P0 runtime reinstallation smoke checks, environment parity,
 * symlink handling, journal rollback, concurrent bootstrap protection, and diagnostics.
 */
public class P0SmokeAndRollbackTest {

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
    public void testSuccessfulStagedDotnetSmokeVerification() throws Exception {
        File stage = createValidStagedPrefix("stage_ok");
        File nativeDir = createValidNativeDir("native_ok");
        File homeDir = tempFolder.newFolder("home_ok");

        AtomicReference<Map<String, String>> dotnetEnvRef = new AtomicReference<>();
        AtomicReference<Map<String, String>> ffmpegEnvRef = new AtomicReference<>();
        AtomicReference<File> dotnetCwdRef = new AtomicReference<>();
        AtomicReference<List<String>> dotnetCmdRef = new AtomicReference<>();

        ElfCheck.SmokeResult result = ElfCheck.runSmokeChecks(stage, 10L, nativeDir, homeDir, (cmd, env, cwd, timeout) -> {
            String exe = new File(cmd.get(0)).getName();
            if ("libffmpeg.so".equals(exe)) {
                ffmpegEnvRef.set(new HashMap<>(env));
                return new ElfCheck.CommandResult(0, false, 45L, "ffmpeg version 8.1.3-Jellyfin-Fishbowl-8.1.3-2", null);
            }
            dotnetCmdRef.set(new ArrayList<>(cmd));
            dotnetEnvRef.set(new HashMap<>(env));
            dotnetCwdRef.set(cwd);
            // Matches verified SM6450 behavior: CommandLineParser prints version to stderr and exits 1.
            return new ElfCheck.CommandResult(1, false, 194L, "Jellyfin.Server 12.4.0.0\n", null);
        });

        assertTrue("Expected smoke pass: " + result.getDiagnostics(), result.getSuccess());
        assertTrue(result.getFfmpegOk());
        assertTrue(result.getDotnetOk());
        assertEquals(stage.getAbsolutePath(), dotnetCwdRef.get().getAbsolutePath());

        List<String> cmd = dotnetCmdRef.get();
        assertNotNull(cmd);
        assertEquals(new File(nativeDir, "libdotnethost.so").getAbsolutePath(), cmd.get(0));
        assertEquals(new File(stage, "lib/dotnet").getAbsolutePath(), cmd.get(1));
        assertEquals(new File(stage, "lib/dotnet/host/fxr/10.0.16/libhostfxr.so").getAbsolutePath(), cmd.get(2));
        assertEquals(new File(stage, "lib/jellyfin/jellyfin.dll").getAbsolutePath(), cmd.get(3));
        assertEquals("--version", cmd.get(4));

        Map<String, String> dEnv = dotnetEnvRef.get();
        assertEquals(new File(stage, "lib/dotnet").getAbsolutePath(), dEnv.get("DOTNET_ROOT"));
        assertEquals("0", dEnv.get("DOTNET_EnableWriteXorExecute"));
        assertEquals("0", dEnv.get("DOTNET_gcServer"));
        assertEquals("200000", dEnv.get("DOTNET_DefaultStackSize"));
        assertEquals("200000", dEnv.get("COMPlus_DefaultStackSize"));
        assertEquals(homeDir.getAbsolutePath(), dEnv.get("HOME"));
        assertEquals(new File(stage, "tmp").getAbsolutePath(), dEnv.get("TMPDIR"));
        assertTrue(dEnv.get("LD_LIBRARY_PATH").startsWith(new File(stage, "lib").getAbsolutePath()));
        assertTrue(ffmpegEnvRef.get().get("LD_LIBRARY_PATH").startsWith(new File(stage, "opt/jellyfin/lib").getAbsolutePath()));
    }

    @Test
    public void testExitCodeOneWithoutVersionBannerStillFails() throws Exception {
        File stage = createValidStagedPrefix("stage_bad_exit1");
        File nativeDir = createValidNativeDir("native_bad_exit1");

        ElfCheck.SmokeResult result = ElfCheck.runSmokeChecks(stage, 10L, nativeDir, null, (cmd, env, cwd, timeout) -> {
            if (cmd.get(0).endsWith("libffmpeg.so")) {
                return new ElfCheck.CommandResult(0, false, 10L, "ffmpeg version 8.1.3", null);
            }
            return new ElfCheck.CommandResult(1, false, 20L, "unknown failure occurred", null);
        });

        assertFalse("Exit 1 without Jellyfin.Server banner must fail", result.getSuccess());
        assertTrue(result.getFfmpegOk());
        assertFalse(result.getDotnetOk());
        assertTrue(result.getMessage().contains("exit=1"));
        assertTrue(result.getMessage().contains("non_zero_exit"));
    }

    @Test
    public void testIncorrectLauncherPathFailsWithDiagnostic() throws Exception {
        File stage = tempFolder.newFolder("stage_no_launcher");
        writeFile(new File(stage, "opt/jellyfin/bin/ffmpeg"), "ff");
        writeFile(new File(stage, "lib/jellyfin/jellyfin.dll"), "dll");

        ElfCheck.SmokeResult missingResult = ElfCheck.runSmokeChecks(stage, 10L, tempFolder.newFolder("empty_native"), null,
                (cmd, env, cwd, timeout) -> new ElfCheck.CommandResult(0, false, 1L, "ok", null));
        assertFalse(missingResult.getSuccess());
        assertFalse(missingResult.getDotnetOk());
        assertTrue(missingResult.getDiagnostics().contains("missing_launcher"));

        File stage2 = createValidStagedPrefix("stage_launch_err");
        File native2 = createValidNativeDir("native_launch_err");
        ElfCheck.SmokeResult launchErr = ElfCheck.runSmokeChecks(stage2, 10L, native2, null, (cmd, env, cwd, timeout) -> {
            if (cmd.get(0).endsWith("libffmpeg.so")) {
                return new ElfCheck.CommandResult(0, false, 10L, "ffmpeg", null);
            }
            return new ElfCheck.CommandResult(null, false, 3L, "", "No such file or directory");
        });
        assertFalse(launchErr.getDotnetOk());
        assertTrue(launchErr.getMessage().contains("exe=libdotnethost.so"));
        assertTrue(launchErr.getMessage().contains("launch_error"));
    }

    @Test
    public void testMissingNativeDependencyFailsWithDiagnostic() throws Exception {
        File stage = createValidStagedPrefix("stage_missing_dep");
        File nativeDir = createValidNativeDir("native_missing_dep");

        ElfCheck.SmokeResult result = ElfCheck.runSmokeChecks(stage, 10L, nativeDir, null, (cmd, env, cwd, timeout) -> {
            if (cmd.get(0).endsWith("libffmpeg.so")) {
                return new ElfCheck.CommandResult(1, false, 12L,
                        "CANNOT LINK EXECUTABLE \"/data/app/x/lib/arm64/libffmpeg.so\": library \"libavdevice.so\" not found", null);
            }
            return new ElfCheck.CommandResult(137, false, 15L,
                    "Failed to load /data/user/0/com.fishbowl.app/files/usr/lib/dotnet/shared/Microsoft.NETCore.App/10.0.16/libcoreclr.so, error: dlopen failed: library \"libandroid-posix-semaphore.so\" not found\nFailed to create CoreCLR, HRESULT: 0x80008088",
                    null);
        });

        assertFalse(result.getSuccess());
        assertFalse(result.getFfmpegOk());
        assertFalse(result.getDotnetOk());
        assertTrue(result.getDiagnostics().contains("dynamic_link_error"));
        assertTrue(result.getDiagnostics().contains("dlopen failed"));
        assertFalse("App package path should be sanitized", result.getDiagnostics().contains("/data/user/0/com.fishbowl.app"));
        assertFalse("APK path should be sanitized", result.getDiagnostics().contains("/data/app/x/lib/arm64"));
    }

    @Test
    public void testStaleDotnetRootIsOverriddenAndMissingFrameworkRejected() throws Exception {
        File stage = createValidStagedPrefix("stage_env");
        Map<String, String> inherited = new HashMap<>();
        inherited.put("DOTNET_ROOT", "/stale/dotnet/root");
        inherited.put("DOTNET_ROOT_X64", "/stale/x64");
        inherited.put("DOTNET_ROOT(x86)", "/stale/x86");
        inherited.put("DOTNET_BUNDLE_EXTRACT_BASE_DIR", "/stale/bundle");
        inherited.put("LD_LIBRARY_PATH", "/stale/lib");
        inherited.put("PATH", "/system/bin");

        Map<String, String> env = ElfCheck.buildSmokeEnvironment(stage, null, false, inherited);
        assertEquals(new File(stage, "lib/dotnet").getAbsolutePath(), env.get("DOTNET_ROOT"));
        assertNull(env.get("DOTNET_ROOT_X64"));
        assertNull(env.get("DOTNET_ROOT(x86)"));
        assertNull(env.get("DOTNET_BUNDLE_EXTRACT_BASE_DIR"));
        assertEquals("0", env.get("DOTNET_EnableWriteXorExecute"));
        assertTrue(env.get("LD_LIBRARY_PATH").startsWith(new File(stage, "lib").getAbsolutePath()));

        ElfCheck.SmokeCheckDetail badFramework = ElfCheck.validateDotnetResult(
                "libdotnethost.so",
                true,
                new ElfCheck.CommandResult(150, false, 30L,
                        "You must install or update .NET to run this application.\n.NET location: /nonexistent/dotnet", null)
        );
        assertFalse(badFramework.getOk());
        assertEquals(Integer.valueOf(150), badFramework.getExitCode());
        assertTrue(badFramework.getReason().contains("runtime_error"));
    }

    @Test
    public void testBrokenSymlinkIsDetectedAndNativeLinkRepaired() throws Exception {
        File stage = createValidStagedPrefix("stage_broken_link");
        File nativeDir = createValidNativeDir("native_broken_link");
        File fxr = new File(stage, "lib/dotnet/host/fxr/10.0.16/libhostfxr.so");
        assertTrue(fxr.delete());
        // Create a dangling symlink where supported; otherwise leave deleted so isFile==false.
        try {
            Files.createSymbolicLink(fxr.toPath(), new File(stage, "missing_target.so").toPath());
        } catch (UnsupportedOperationException | IOException ignored) {
        }

        ElfCheck.SmokeResult result = ElfCheck.runSmokeChecks(stage, 10L, nativeDir, null, (cmd, env, cwd, timeout) ->
                new ElfCheck.CommandResult(0, false, 5L, "ok", null));
        assertFalse(result.getDotnetOk());
        assertTrue(result.getDiagnostics().contains("missing_hostfxr"));

        // Verify syncNativeExecutableLinks updates a stale APK nativeLibraryDir symlink target.
        Map<String, String> links = new HashMap<>();
        File ffmpegLink = new File(stage, NativeExecutables.REL_FFMPEG_LINK);
        File ffprobeLink = new File(stage, NativeExecutables.REL_FFPROBE_LINK);
        links.put(ffmpegLink.getAbsolutePath(), "/data/app/OLD/lib/arm64/libffmpeg.so");
        links.put(ffprobeLink.getAbsolutePath(), "/data/app/OLD/lib/arm64/libffprobe.so");
        NativeExecutables.SymlinkOps ops = new NativeExecutables.SymlinkOps() {
            @Override public String readLink(String path) { return links.get(path); }
            @Override public void createSymlink(String target, String linkPath) { links.put(linkPath, target); }
            @Override public void rename(String fromPath, String toPath) {
                String t = links.remove(fromPath);
                if (t != null) links.put(toPath, t);
            }
            @Override public boolean delete(String path) { return links.remove(path) != null; }
        };
        NativeExecutables.LinkSyncResult sync = NativeExecutables.syncNativeExecutableLinks(nativeDir, stage, ops);
        assertTrue(sync.getOk());
        assertEquals(2, sync.getLinkedCount());
        assertEquals(new File(nativeDir, "libffmpeg.so").getAbsolutePath(), links.get(ffmpegLink.getAbsolutePath()));
        assertEquals(new File(nativeDir, "libffprobe.so").getAbsolutePath(), links.get(ffprobeLink.getAbsolutePath()));
    }

    @Test
    public void testSmokeCheckTimeoutFailsCleanly() throws Exception {
        File stage = createValidStagedPrefix("stage_timeout");
        File nativeDir = createValidNativeDir("native_timeout");

        ElfCheck.SmokeResult result = ElfCheck.runSmokeChecks(stage, 2L, nativeDir, null, (cmd, env, cwd, timeout) -> {
            if (cmd.get(0).endsWith("libffmpeg.so")) {
                return new ElfCheck.CommandResult(0, false, 10L, "ffmpeg", null);
            }
            return new ElfCheck.CommandResult(null, true, 2005L, "", null);
        });

        assertFalse(result.getSuccess());
        assertTrue(result.getFfmpegOk());
        assertFalse(result.getDotnetOk());
        assertTrue(result.getMessage().contains("timedOut=true"));
        assertTrue(result.getDiagnostics().contains("timedOut=true"));
    }

    @Test
    public void testFailedPreSwapVerificationPreservesExistingRuntimeAndPendingJournal() throws Exception {
        File filesRoot = tempFolder.newFolder("preserve_files");
        AppPaths.setFilesDirForTesting(filesRoot);
        File livePrefix = new File(filesRoot, "usr");
        seedPrefix(livePrefix, "v1-live");
        File backupPrefix = new File(filesRoot, "usr.old.111");
        seedPrefix(backupPrefix, "v0-backup");

        InstallJournal.Entry pending = new InstallJournal.Entry(
                InstallJournal.Phase.PENDING_VERIFICATION,
                new File(filesRoot, "usr.staging.111").getAbsolutePath(),
                livePrefix.getAbsolutePath(),
                backupPrefix.getAbsolutePath(),
                "12.4.0",
                111L,
                ""
        );
        assertTrue(InstallJournal.write(pending, filesRoot));

        // Missing core file triggers pre-swap failure without touching livePrefix or losing pending journal.
        Map<String, byte[]> incomplete = new LinkedHashMap<>();
        incomplete.put("lib/jellyfin/jellyfin.dll", "broken".getBytes(StandardCharsets.UTF_8));
        byte[] badArchive = createTarXz(incomplete);
        StagedInstall.InstallOutcome outcome = StagedInstall.installFromStream(
                null,
                () -> new ByteArrayInputStream(badArchive),
                "bundled-xz",
                "12.4.0",
                "tag-bad",
                sha256(badArchive),
                null,
                1024L,
                false,
                NOOP_POSIX,
                null,
                null
        );

        assertFalse(outcome.getSuccess());
        assertEquals("v1-live", new String(Files.readAllBytes(new File(livePrefix, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        assertTrue("Pending verification journal must survive pre-swap failure", InstallJournal.hasPendingVerification(filesRoot));
        assertTrue(backupPrefix.isDirectory());
    }

    @Test
    public void testSuccessfulRollbackRestoresPreviousRuntimeAndManifest() throws Exception {
        File filesRoot = tempFolder.newFolder("rollback_files");
        AppPaths.setFilesDirForTesting(filesRoot);
        File livePrefix = new File(filesRoot, "usr");
        seedPrefix(livePrefix, "v2-bad");
        File backupPrefix = new File(filesRoot, "usr.old.222");
        seedPrefix(backupPrefix, "v1-good");
        File prevManifest = new File(filesRoot, ".fishbowl_manifest.bak.222");
        RuntimeManifest v1Manifest = new RuntimeManifest(
                "12.4.0", "tag-v1", "xz", "bundled-xz-split", "aaa", 10L, 1L, 4
        );
        RuntimePackageStore.writeInstalledManifest(new RuntimeManifest(
                "12.4.0", "tag-v2", "xz", "bundled-xz-split", "bbb", 10L, 2L, 4
        ));
        assertTrue(InstallJournal.writeAtomically(prevManifest, v1Manifest.toJson().toString()));
        assertTrue(InstallJournal.write(new InstallJournal.Entry(
                InstallJournal.Phase.PENDING_VERIFICATION,
                new File(filesRoot, "usr.staging.222").getAbsolutePath(),
                livePrefix.getAbsolutePath(),
                backupPrefix.getAbsolutePath(),
                "12.4.0",
                222L,
                prevManifest.getAbsolutePath()
        ), filesRoot));

        assertTrue(JellyfinBootstrapper.rollbackPendingRuntimeIfAvailable(null));
        assertFalse(InstallJournal.hasPendingVerification(filesRoot));
        assertEquals("v1-good", new String(Files.readAllBytes(new File(livePrefix, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        assertEquals("tag-v1", RuntimePackageStore.readInstalledManifest().getRuntimeTag());
    }

    @Test
    public void testInterruptedInstallationRecovery() throws Exception {
        File filesRoot = tempFolder.newFolder("interrupt_files");
        AppPaths.setFilesDirForTesting(filesRoot);
        File livePrefix = new File(filesRoot, "usr");
        // Broken live prefix left mid-swap.
        assertTrue(livePrefix.mkdirs());
        File backupPrefix = new File(filesRoot, "usr.old.333");
        seedPrefix(backupPrefix, "v1-intact");
        File staleStage = new File(filesRoot, "usr.staging.333");
        assertTrue(staleStage.mkdirs());
        File prevManifest = new File(filesRoot, ".fishbowl_manifest.bak.333");
        RuntimeManifest v1 = new RuntimeManifest("12.4.0", "tag-recovered", "xz", "bundled-xz-split", "ccc", 10L, 1L, 4);
        assertTrue(InstallJournal.writeAtomically(prevManifest, v1.toJson().toString()));
        assertTrue(InstallJournal.write(new InstallJournal.Entry(
                InstallJournal.Phase.SWAPPING,
                staleStage.getAbsolutePath(),
                livePrefix.getAbsolutePath(),
                backupPrefix.getAbsolutePath(),
                "12.4.0",
                333L,
                prevManifest.getAbsolutePath()
        ), filesRoot));

        assertTrue(InstallJournal.recoverIfNeeded(filesRoot));
        assertEquals("v1-intact", new String(Files.readAllBytes(new File(livePrefix, "lib/jellyfin/jellyfin.dll").toPath()), StandardCharsets.UTF_8));
        assertEquals("tag-recovered", RuntimePackageStore.readInstalledManifest().getRuntimeTag());
        assertFalse(staleStage.exists());
        assertNull(InstallJournal.read(filesRoot));
    }

    @Test
    public void testDuplicateBootstrapPreventionAndCompletionOrdering() throws Exception {
        File filesRoot = tempFolder.newFolder("dup_files");
        AppPaths.setFilesDirForTesting(filesRoot);
        byte[] archive = createTarXz(minimalValidEntries("dup-v1"));
        String digest = sha256(archive);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Integer> percents = new ArrayList<>();
        AtomicReference<StagedInstall.InstallOutcome> secondRef = new AtomicReference<>();

        Thread first = new Thread(() -> StagedInstall.installFromStream(
                null,
                () -> {
                    entered.countDown();
                    try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    return new ByteArrayInputStream(archive);
                },
                "bundled-xz", "12.4.0", "dup-tag", digest,
                null, 1024L, false, NOOP_POSIX, null,
                (msg, pct) -> {
                    synchronized (percents) {
                        percents.add(pct);
                    }
                }
        ));
        first.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertTrue(StagedInstall.isTransactionActive());
        secondRef.set(StagedInstall.installFromStream(
                null, () -> new ByteArrayInputStream(archive),
                "bundled-xz", "12.4.0", "dup-tag-2", digest,
                null, 1024L, false, NOOP_POSIX, null, null
        ));
        release.countDown();
        first.join(5000);

        assertFalse(StagedInstall.isTransactionActive());
        assertFalse(secondRef.get().getSuccess());
        assertTrue(secondRef.get().getErrorMessage().contains("already in progress")
                || secondRef.get().getErrorMessage().contains("lock"));
        assertFalse("Callback must have received progress", percents.isEmpty());
        assertEquals(Integer.valueOf(100), percents.get(percents.size() - 1));
        for (int i = 0; i < percents.size() - 1; i++) {
            assertTrue("100% must only be emitted last", percents.get(i) < 100);
        }

        // Verify sanitization of secrets in exported bug report excerpts.
        String sanitized = BugReportHelper.sanitizeLogExcerpt(
                "GET /Items?api_key=SECRET123&token=TOK456\nAuthorization: Bearer JWT789\n/data/user/0/com.fishbowl.app/files/usr"
        );
        assertFalse(sanitized.contains("SECRET123"));
        assertFalse(sanitized.contains("TOK456"));
        assertFalse(sanitized.contains("JWT789"));
        assertFalse(sanitized.contains("/data/user/0/com.fishbowl.app"));
        assertTrue(sanitized.contains("<redacted>"));
    }

    private File createValidStagedPrefix(String name) throws IOException {
        File dir = tempFolder.newFolder(name);
        seedPrefix(dir, "ok");
        writeFile(new File(dir, "lib/dotnet/host/fxr/10.0.16/libhostfxr.so"), "fxr");
        return dir;
    }

    private File createValidNativeDir(String name) throws IOException {
        File dir = tempFolder.newFolder(name);
        writeFile(new File(dir, "libdotnethost.so"), "host");
        writeFile(new File(dir, "libffmpeg.so"), "ff");
        writeFile(new File(dir, "libffprobe.so"), "fp");
        return dir;
    }

    private static void seedPrefix(File prefix, String marker) throws IOException {
        for (String rel : Arrays.asList("lib/jellyfin/jellyfin.dll", "lib/dotnet/dotnet", "opt/jellyfin/bin/ffmpeg", "opt/jellyfin/bin/ffprobe")) {
            writeFile(new File(prefix, rel), marker);
        }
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

    private static void writeFile(File f, String content) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) {
            assertTrue(parent.mkdirs());
        }
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] createTarXz(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (XZOutputStream xz = new XZOutputStream(baos, new LZMA2Options(1));
             TarArchiveOutputStream tar = new TarArchiveOutputStream(xz)) {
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
}
