package com.fishbowl.app;

import com.fishbowl.app.core.AndroidCompat;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AndroidCompatTest {

    @Test
    public void androidCompat_readAndMoveReplaceWorkCleanly() throws Exception {
        File dir = Files.createTempDirectory("fb_compat_test").toFile();
        try {
            File src = new File(dir, "src.txt");
            File dst = new File(dir, "dst.txt");
            try (FileOutputStream fos = new FileOutputStream(src)) {
                fos.write("hello-compat".getBytes(StandardCharsets.UTF_8));
            }
            AndroidCompat.moveReplace(src, dst);
            assertFalse(src.exists());
            assertTrue(dst.exists());
            assertEquals("hello-compat", new String(AndroidCompat.readAllBytes(dst), StandardCharsets.UTF_8));
            assertFalse(AndroidCompat.isAlive(null));
            assertTrue(AndroidCompat.waitFor(null, 1, TimeUnit.SECONDS));
        } finally {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) f.delete();
            }
            dir.delete();
        }
    }
}
