package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.diagnostics.FishbowlTerminalEngine;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class FishbowlTerminalEngineTest {

    private Context ctx;
    private File tempRoot;

    @Before
    public void setUp() throws Exception {
        ctx = RuntimeEnvironment.getApplication();
        tempRoot = Files.createTempDirectory("fb-term-test").toFile();
        AppPaths.setFilesDirForTesting(tempRoot);
    }

    @After
    public void tearDown() {
        AppPaths.resetForTesting();
        if (tempRoot != null) {
            BackupRestoreManager.deleteRecursively(tempRoot);
        }
    }

    @Test
    public void redactSecrets_masksTokensAndPasswords() {
        String raw = "X-Emby-Token: abc123secret api_token=xyz789 Token=\"tok999\" <Password>hunter2</Password>";
        String clean = FishbowlTerminalEngine.redactSecrets(raw);
        assertFalse(clean.contains("abc123secret"));
        assertFalse(clean.contains("xyz789"));
        assertFalse(clean.contains("tok999"));
        assertFalse(clean.contains("hunter2"));
        assertTrue(clean.contains("[REDACTED]"));
    }

    @Test
    public void builtInCommands_urlHelpClearAndEnv_workSafely() {
        FishbowlTerminalEngine.CommandResult help = FishbowlTerminalEngine.tryBuiltIn(ctx, "help", null);
        assertNotNull(help);
        assertFalse(help.isError());
        assertTrue(help.getOutput().contains("url | ip | network"));

        FishbowlTerminalEngine.CommandResult url = FishbowlTerminalEngine.tryBuiltIn(ctx, "url", null);
        assertNotNull(url);
        assertTrue(url.getOutput().contains("127.0.0.1:8096"));

        FishbowlTerminalEngine.CommandResult clear = FishbowlTerminalEngine.tryBuiltIn(ctx, "clear", null);
        assertNotNull(clear);
        assertTrue(clear.getClearTerminal());

        FishbowlTerminalEngine.CommandResult env = FishbowlTerminalEngine.tryBuiltIn(ctx, "env", null);
        assertNotNull(env);
        assertTrue(env.getOutput().contains("8096"));
        assertTrue(env.getOutput().contains(tempRoot.getAbsolutePath()));
    }

    @Test
    public void safeLsAndCat_blockTraversalAndRedactFileContents() throws Exception {
        File cfg = new File(tempRoot, "system.xml");
        Files.write(cfg.toPath(), "<Config><Password>topsecret</Password></Config>".getBytes(StandardCharsets.UTF_8));

        FishbowlTerminalEngine.CommandResult ls = FishbowlTerminalEngine.tryBuiltIn(ctx, "ls", null);
        assertNotNull(ls);
        assertFalse(ls.isError());
        assertTrue(ls.getOutput().contains("system.xml"));

        FishbowlTerminalEngine.CommandResult cat = FishbowlTerminalEngine.tryBuiltIn(ctx, "cat system.xml", null);
        assertNotNull(cat);
        assertFalse(cat.isError());
        assertFalse(cat.getOutput().contains("topsecret"));
        assertTrue(cat.getOutput().contains("[REDACTED]"));

        FishbowlTerminalEngine.CommandResult escape = FishbowlTerminalEngine.tryBuiltIn(ctx, "cat ../outside.txt", null);
        assertNotNull(escape);
        assertTrue(escape.isError());
        assertTrue(escape.getOutput().contains("outside"));
    }

    @Test
    public void unknownCommand_returnsNullFromTryBuiltInForShellFallback() {
        assertEquals(null, FishbowlTerminalEngine.tryBuiltIn(ctx, "uname -a", null));
    }
}
