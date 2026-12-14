package com.fishbowl.app;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Regression tests for deploying libMono.Unix.so next to Radarr
 * (saving media management settings failed with DllNotFoundException).
 */
public class MonoUnixDeployTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static void write(File file, String content) throws IOException {
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void copiesLibraryIntoServiceDirectory() throws IOException {
        File nativeDir = tmp.newFolder("native");
        File serviceDir = tmp.newFolder("radarr");
        write(new File(nativeDir, "libMono.Unix.so"), "android build");

        JellyfinBootstrapper.deployMonoUnix(nativeDir, serviceDir);

        Assert.assertEquals("android build", read(new File(serviceDir, "libMono.Unix.so")));
    }

    @Test
    public void replacesAnOlderCopy() throws IOException {
        File nativeDir = tmp.newFolder("native");
        File serviceDir = tmp.newFolder("radarr");
        write(new File(nativeDir, "libMono.Unix.so"), "android build");
        write(new File(serviceDir, "libMono.Unix.so"), "glibc");

        JellyfinBootstrapper.deployMonoUnix(nativeDir, serviceDir);

        Assert.assertEquals("android build", read(new File(serviceDir, "libMono.Unix.so")));
    }

    @Test
    public void doesNothingWhenTheApkHasNoLibraryForThisAbi() throws IOException {
        File nativeDir = tmp.newFolder("native");
        File serviceDir = tmp.newFolder("radarr");

        JellyfinBootstrapper.deployMonoUnix(nativeDir, serviceDir);

        Assert.assertFalse(new File(serviceDir, "libMono.Unix.so").exists());
    }
}
