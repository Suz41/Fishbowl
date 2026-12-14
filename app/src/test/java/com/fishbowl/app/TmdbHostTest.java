package com.fishbowl.app;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

public class TmdbHostTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static byte[] dllWith(String host) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{1, 2, 3});
        out.write(TmdbHost.literal(host));
        out.write(new byte[]{9, 8, 7});
        return out.toByteArray();
    }

    @Test
    public void switchesBetweenHostsWithoutChangingTheFileSize() throws IOException {
        File dll = tmp.newFile("MediaBrowser.Providers.dll");
        Files.write(dll.toPath(), dllWith(TmdbHost.ORIGINAL));

        for (String host : new String[]{TmdbHost.ALTERNATE, TmdbHost.FAIL_FAST,
                TmdbHost.ALTERNATE, TmdbHost.ORIGINAL}) {
            Assert.assertTrue(TmdbHost.setHost(dll, host));
            Assert.assertArrayEquals(dllWith(host), Files.readAllBytes(dll.toPath()));
            Assert.assertFalse(TmdbHost.setHost(dll, host));
        }
    }

    @Test
    public void leavesAnUnknownAssemblyAlone() throws IOException {
        File dll = tmp.newFile("Other.dll");
        Files.write(dll.toPath(), new byte[]{1, 2, 3, 4});

        Assert.assertFalse(TmdbHost.setHost(dll, TmdbHost.ALTERNATE));
        Assert.assertArrayEquals(new byte[]{1, 2, 3, 4}, Files.readAllBytes(dll.toPath()));
    }
}