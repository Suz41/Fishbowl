package com.fishbowl.app;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The bundled WebP files are 4 KB aligned; 16 KB aligned builds replace them.
 */
public class AlignedWebpTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    public void replacesOnlyFilesTheBundleInstalled() throws IOException {
        File prefix = tmp.newFolder("usr");
        new File(prefix, "lib").mkdirs();
        File installed = new File(prefix, "lib/libwebp.so");
        Files.write(installed.toPath(), bytes("old"));

        JellyfinBootstrapper.deployAlignedWebp(path -> new ByteArrayInputStream(bytes("new " + path)), prefix);

        Assert.assertArrayEquals(bytes("new webp16k/lib/libwebp.so"), Files.readAllBytes(installed.toPath()));
        Assert.assertFalse(new File(prefix, "lib/libwebpmux.so").exists());
        Assert.assertFalse(new File(prefix, "lib/.libwebp.so.tmp").exists());
    }

    @Test
    public void keepsTheBundledFileIfTheReplacementCannotBeRead() throws IOException {
        File prefix = tmp.newFolder("usr");
        new File(prefix, "lib").mkdirs();
        File installed = new File(prefix, "lib/libwebp.so");
        Files.write(installed.toPath(), bytes("old"));

        JellyfinBootstrapper.deployAlignedWebp(path -> {
            throw new IOException("missing");
        }, prefix);

        Assert.assertArrayEquals(bytes("old"), Files.readAllBytes(installed.toPath()));
    }

    @Test
    public void everyShippedReplacementIsAlignedFor16KbPages() throws IOException {
        for (String path : JellyfinBootstrapper.ALIGNED_WEBP_FILES) {
            File file = new File("src/main/assets/webp16k/" + path);
            Assert.assertTrue(path + " is missing", file.isFile());
            ByteBuffer elf = ByteBuffer.wrap(Files.readAllBytes(file.toPath())).order(ByteOrder.LITTLE_ENDIAN);
            int table = (int) elf.getLong(32);
            int entrySize = elf.getShort(54);
            int loads = 0;
            for (int i = 0; i < elf.getShort(56); i++) {
                int entry = table + i * entrySize;
                if (elf.getInt(entry) != 1) continue; // PT_LOAD
                loads++;
                Assert.assertTrue(path + " has a LOAD segment below 16 KB", elf.getLong(entry + 48) >= 16384);
            }
            Assert.assertTrue(path + " has no LOAD segment", loads > 0);
        }
    }
}