package com.fishbowl.app.core;

import com.fishbowl.app.install.RuntimeManifest;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class NativeExecutablesTest {

    @Test
    public void newestHostFxrDirSelectsHighestValidSemverWithLibrary() throws Exception {
        File root = Files.createTempDirectory("fb-fxr-").toFile();
        try {
            File v9 = new File(root, "9.0.19");
            File v10a = new File(root, "10.0.12");
            File v10b = new File(root, "10.0.16");
            File v10Empty = new File(root, "10.0.99");
            assertTrue(v9.mkdirs() && v10a.mkdirs() && v10b.mkdirs() && v10Empty.mkdirs());
            Files.write(new File(v9, "libhostfxr.so").toPath(), new byte[]{1});
            Files.write(new File(v10a, "libhostfxr.so").toPath(), new byte[]{1});
            Files.write(new File(v10b, "libhostfxr.so").toPath(), new byte[]{1});
            // v10Empty intentionally lacks libhostfxr.so and must be ignored.
            File chosen = NativeExecutables.newestHostFxrDir(root);
            assertNotNull(chosen);
            assertEquals("10.0.16", chosen.getName());
        } finally {
            deleteRec(root);
        }
    }

    @Test
    public void buildDotnetCommandPrefersNativeHostAndFallsBackCleanly() throws Exception {
        File tmp = Files.createTempDirectory("fb-cmd-").toFile();
        try {
            File nativeDir = new File(tmp, "native");
            File prefix = new File(tmp, "usr");
            File fxr = new File(prefix, "lib/dotnet/host/fxr/10.0.16");
            File dll = new File(prefix, "lib/jellyfin/jellyfin.dll");
            assertTrue(nativeDir.mkdirs() && fxr.mkdirs() && dll.getParentFile().mkdirs());
            File host = new File(nativeDir, NativeExecutables.LIB_DOTNET_HOST);
            File fxrSo = new File(fxr, "libhostfxr.so");
            Files.write(host.toPath(), new byte[]{1, 2});
            Files.write(fxrSo.toPath(), new byte[]{3, 4});
            Files.write(dll.toPath(), new byte[]{5, 6});

            List<String> modern = NativeExecutables.buildDotnetCommand(
                    nativeDir, prefix, dll, Arrays.asList("--nonetchange", "--datadir", "/d"));
            assertEquals(host.getAbsolutePath(), modern.get(0));
            assertEquals(new File(prefix, "lib/dotnet").getAbsolutePath(), modern.get(1));
            assertEquals(fxrSo.getAbsolutePath(), modern.get(2));
            assertEquals(dll.getAbsolutePath(), modern.get(3));
            assertEquals("--nonetchange", modern.get(4));
            assertTrue(NativeExecutables.isUsingNativeDotnetHost(nativeDir, prefix));

            // Remove libdotnethost.so -> clean legacy fallback to prefix/lib/dotnet/dotnet
            assertTrue(host.delete());
            List<String> legacy = NativeExecutables.buildDotnetCommand(
                    nativeDir, prefix, dll, Arrays.asList("--nonetchange"));
            assertEquals(new File(prefix, "lib/dotnet/dotnet").getAbsolutePath(), legacy.get(0));
            assertEquals(dll.getAbsolutePath(), legacy.get(1));
            assertEquals("--nonetchange", legacy.get(2));
            assertFalse(NativeExecutables.isUsingNativeDotnetHost(nativeDir, prefix));
        } finally {
            deleteRec(tmp);
        }
    }

    @Test
    public void syncNativeExecutableLinksIsIdempotentAndUpdatesAfterUpgrade() throws Exception {
        File tmp = Files.createTempDirectory("fb-links-").toFile();
        try {
            File nativeV1 = new File(tmp, "app_v1/lib/arm64");
            File nativeV2 = new File(tmp, "app_v2/lib/arm64");
            File prefix = new File(tmp, "usr");
            assertTrue(nativeV1.mkdirs() && nativeV2.mkdirs());
            Files.write(new File(nativeV1, NativeExecutables.LIB_FFMPEG).toPath(), new byte[]{1});
            Files.write(new File(nativeV1, NativeExecutables.LIB_FFPROBE).toPath(), new byte[]{1});
            Files.write(new File(nativeV2, NativeExecutables.LIB_FFMPEG).toPath(), new byte[]{2});
            Files.write(new File(nativeV2, NativeExecutables.LIB_FFPROBE).toPath(), new byte[]{2});

            Map<String, String> links = new HashMap<>();
            NativeExecutables.SymlinkOps ops = new NativeExecutables.SymlinkOps() {
                @Override public String readLink(String path) { return links.get(path); }
                @Override public void createSymlink(String target, String linkPath) { links.put(linkPath, target); }
                @Override public void rename(String fromPath, String toPath) {
                    String val = links.remove(fromPath);
                    if (val != null) links.put(toPath, val);
                }
                @Override public boolean delete(String path) { return links.remove(path) != null; }
            };

            NativeExecutables.LinkSyncResult first = NativeExecutables.syncNativeExecutableLinks(nativeV1, prefix, ops);
            assertTrue(first.getOk());
            assertEquals(2, first.getLinkedCount());
            assertEquals(0, first.getUnchangedCount());
            String ffLink = new File(prefix, NativeExecutables.REL_FFMPEG_LINK).getAbsolutePath();
            assertEquals(new File(nativeV1, NativeExecutables.LIB_FFMPEG).getAbsolutePath(), links.get(ffLink));

            // Second sync with same nativeDir is a zero-write no-op.
            NativeExecutables.LinkSyncResult repeat = NativeExecutables.syncNativeExecutableLinks(nativeV1, prefix, ops);
            assertTrue(repeat.getOk());
            assertEquals(0, repeat.getLinkedCount());
            assertEquals(2, repeat.getUnchangedCount());

            // Upgrade moves nativeLibraryDir -> links atomically update to app_v2.
            NativeExecutables.LinkSyncResult upgraded = NativeExecutables.syncNativeExecutableLinks(nativeV2, prefix, ops);
            assertTrue(upgraded.getOk());
            assertEquals(2, upgraded.getLinkedCount());
            assertEquals(new File(nativeV2, NativeExecutables.LIB_FFMPEG).getAbsolutePath(), links.get(ffLink));
        } finally {
            deleteRec(tmp);
        }
    }

    @Test
    public void checkCompatibilityRejectsMajorMismatchAndMissingNativeDirExecutables() throws Exception {
        File tmp = Files.createTempDirectory("fb-compat-").toFile();
        try {
            File nativeDir = new File(tmp, "native");
            File prefix = new File(tmp, "usr");
            File fxr = new File(prefix, "lib/dotnet/host/fxr/10.0.16");
            assertTrue(nativeDir.mkdirs() && fxr.mkdirs());
            Files.write(new File(nativeDir, NativeExecutables.LIB_DOTNET_HOST).toPath(), new byte[]{1});
            Files.write(new File(nativeDir, NativeExecutables.LIB_FFMPEG).toPath(), new byte[]{1});
            Files.write(new File(nativeDir, NativeExecutables.LIB_FFPROBE).toPath(), new byte[]{1});
            Files.write(new File(fxr, "libhostfxr.so").toPath(), new byte[]{1});

            RuntimeManifest okManifest = new RuntimeManifest(
                    "12.4.0", "tag", "xz", "bundled-xz", "abc", 10L, 1L, 10,
                    null, "arm64-v8a", 24, 28, "10.0.16-2", "8.1.3-2",
                    "10.0.16-2", "3.55.0", "3.5.10", "12.4.0", "split-components");
            NativeExecutables.CompatibilityResult ok = NativeExecutables.checkCompatibility(
                    nativeDir, prefix, okManifest, true);
            assertTrue(ok.getCompatible());
            assertEquals("native_dir", ok.getExecutionMode());
            assertEquals("10.0.16", ok.getHostfxrVersion());

            RuntimeManifest mismatch = okManifest.copy(
                    okManifest.getVersion(), okManifest.getRuntimeTag(), okManifest.getArchiveFormat(),
                    okManifest.getSourceType(), okManifest.getArchiveSha256(), okManifest.getArchiveBytes(),
                    okManifest.getInstalledAtEpochMs(), okManifest.getEntryCount(), okManifest.getDownloadUrl(),
                    okManifest.getAbi(), okManifest.getMinAndroidApi(), okManifest.getTargetAndroidApi(),
                    "9.0.19", okManifest.getFfmpegVersion(), okManifest.getAspnetcoreVersion(),
                    okManifest.getSqliteVersion(), okManifest.getOpensslVersion(),
                    okManifest.getJellyfinWebVersion(), okManifest.getLayout(),
                    okManifest.getPackageRevision(), okManifest.getComponentDigests(),
                    okManifest.getSourceArchiveSha256());
            NativeExecutables.CompatibilityResult bad = NativeExecutables.checkCompatibility(
                    nativeDir, prefix, mismatch, true);
            assertFalse(bad.getCompatible());
            assertTrue(bad.getReason().contains("dotnet_major_mismatch"));

            assertTrue(new File(nativeDir, NativeExecutables.LIB_DOTNET_HOST).delete());
            NativeExecutables.CompatibilityResult missingHost = NativeExecutables.checkCompatibility(
                    nativeDir, prefix, okManifest, true);
            assertFalse(missingHost.getCompatible());
            assertEquals("missing_libdotnethost", missingHost.getReason());
        } finally {
            deleteRec(tmp);
        }
    }

    @Test
    public void resolveFfmpegAndFfprobeFallBackToNativeDirWhenPrefixLinkIsMissingOrNonExecutable() throws Exception {
        File tmp = Files.createTempDirectory("fb-resolve-").toFile();
        try {
            File nativeDir = new File(tmp, "native");
            File prefix = new File(tmp, "usr");
            assertTrue(nativeDir.mkdirs() && prefix.mkdirs());
            File libFfmpeg = new File(nativeDir, NativeExecutables.LIB_FFMPEG);
            File libFfprobe = new File(nativeDir, NativeExecutables.LIB_FFPROBE);
            Files.write(libFfmpeg.toPath(), new byte[]{1, 2});
            Files.write(libFfprobe.toPath(), new byte[]{3, 4});

            // Missing or dangling prefix symlink -> falls back to nativeDir/libffmpeg.so and libffprobe.so.
            assertEquals(libFfmpeg.getAbsolutePath(),
                    NativeExecutables.resolveFfmpegExecutable(nativeDir, prefix).getAbsolutePath());
            assertEquals(libFfprobe.getAbsolutePath(),
                    NativeExecutables.resolveFfprobeExecutable(nativeDir, prefix).getAbsolutePath());

            // Non-executable file at prefix link (Windows skips chmod check, so test missing symlink above + presence here).
            File optLink = new File(prefix, NativeExecutables.REL_FFMPEG_LINK);
            assertTrue(optLink.getParentFile().mkdirs());
            Files.write(optLink.toPath(), new byte[]{9});
            optLink.setExecutable(false);
            File resolved = NativeExecutables.resolveFfmpegExecutable(nativeDir, prefix);
            if (!optLink.canExecute()) {
                assertEquals(libFfmpeg.getAbsolutePath(), resolved.getAbsolutePath());
            } else {
                assertEquals(optLink.getAbsolutePath(), resolved.getAbsolutePath());
            }
        } finally {
            deleteRec(tmp);
        }
    }

    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        f.delete();
    }
}
