package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.jellyfin.JellyfinApiClient;
import com.fishbowl.app.security.FishbowlKeystoreCrypto;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Targeted security and concurrency regression tests for Phase 8B:
 * - External backup scoping (no API token prefs leaked externally; app-private auto_backups dir).
 * - Keystore AES-GCM round-trip & tamper rejection.
 * - Transparent encryption/migration of cached Jellyfin API tokens.
 * - Concurrent atomic writes to network.xml.
 * - network_security_config HTTPS enforcement on remote update/metadata domains.
 */
public class Phase8BSecurityAndConcurrencyTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @After
    public void tearDown() {
        AppPaths.resetForTesting();
    }

    @Test
    public void testExternalBackupExcludesApiTokenPrefsAndPrivateDirScoped() throws Exception {
        assertFalse(BackupRestoreManager.shouldIncludePrefInExport("fishbowl_jellyfin_api.xml", false));
        assertTrue(BackupRestoreManager.shouldIncludePrefInExport("fishbowl_settings.xml", false));
        assertTrue(BackupRestoreManager.shouldIncludePrefInExport("fishbowl_jellyfin_api.xml", true));
        assertFalse(BackupRestoreManager.shouldIncludePrefInExport("notes.txt", true));

        File filesDir = tempFolder.newFolder("app_files");
        AppPaths.setFilesDirForTesting(filesDir);
        File priv = BackupRestoreManager.getPrivateAutoBackupDirectory(null);
        assertTrue(priv.isDirectory());
        assertEquals(new File(filesDir, "auto_backups").getAbsolutePath(), priv.getAbsolutePath());
    }

    @Test
    public void testKeystoreCryptoRoundTripAndTamperRejection() {
        String secret = "jf_token_value_123456";
        String enc1 = FishbowlKeystoreCrypto.encrypt(null, secret);
        String enc2 = FishbowlKeystoreCrypto.encrypt(null, secret);
        assertNotNull(enc1);
        assertNotEquals("Ciphertext must differ across random IVs", enc1, enc2);
        assertEquals(secret, FishbowlKeystoreCrypto.decrypt(null, enc1));
        assertEquals(secret, FishbowlKeystoreCrypto.decrypt(null, enc2));
        assertNull("Short ciphertext must be rejected", FishbowlKeystoreCrypto.decrypt(null, "AAAA"));
        String tampered = enc1.substring(0, enc1.length() - 2) + (enc1.endsWith("A") ? "B" : "A");
        assertNull("Tampered GCM ciphertext must fail authentication", FishbowlKeystoreCrypto.decrypt(null, tampered));
    }

    @Test
    public void testCachedApiTokenMigratesToEncryptedStorage() throws Exception {
        InMemoryPrefsContext ctx = new InMemoryPrefsContext(tempFolder.newFolder("prefs_files"));
        SharedPreferences prefs = ctx.getSharedPreferences(JellyfinApiClient.PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().putString("api_token", "legacy_plain_token_abc").apply();

        String firstRead = JellyfinApiClient.getCachedToken(ctx);
        assertEquals("legacy_plain_token_abc", firstRead);
        String storedAfter = prefs.getString("api_token", "");
        assertTrue("Legacy plaintext token must be migrated to enc1:", storedAfter.startsWith("enc1:"));
        assertFalse(storedAfter.contains("legacy_plain_token_abc"));
        assertEquals("legacy_plain_token_abc", JellyfinApiClient.getCachedToken(ctx));
    }

    @Test
    public void testConcurrentNetworkXmlUpdatesStayValid() throws Exception {
        File filesDir = tempFolder.newFolder("netxml_files");
        AppPaths.setFilesDirForTesting(filesDir);
        JellyfinBootstrapper.ensureJellyfinNetworkXml();
        File networkXml = new File(AppPaths.getJellyfinConfigDir(), "network.xml");
        assertTrue(networkXml.isFile());

        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                final boolean enable = (i % 2 == 0);
                tasks.add(() -> JellyfinBootstrapper.setRemoteAccessEnabled(enable));
            }
            for (Future<Boolean> f : pool.invokeAll(tasks)) {
                assertTrue(f.get());
            }
        } finally {
            pool.shutdownNow();
        }
        String xml = new String(Files.readAllBytes(networkXml.toPath()), StandardCharsets.UTF_8);
        assertTrue(xml.contains("<NetworkConfiguration"));
        assertTrue(xml.contains("</NetworkConfiguration>"));
        int opens = xml.split("<EnableRemoteAccess>", -1).length - 1;
        assertEquals("Must not duplicate EnableRemoteAccess tag under concurrency", 1, opens);
    }

    @Test
    public void testNetworkSecurityConfigEnforcesHttpsForRemoteDomains() throws Exception {
        File xmlFile = new File("src/main/res/xml/network_security_config.xml");
        if (!xmlFile.isFile()) {
            xmlFile = new File("app/src/main/res/xml/network_security_config.xml");
        }
        assertTrue(xmlFile.isFile());
        String content = new String(Files.readAllBytes(xmlFile.toPath()), StandardCharsets.UTF_8);
        assertTrue(content.contains("cleartextTrafficPermitted=\"false\""));
        assertTrue(content.contains(">github.com<"));
        assertTrue(content.contains(">githubusercontent.com<"));
        assertTrue(content.contains(">themoviedb.org<"));
        assertTrue(content.contains(">omdbapi.com<"));
    }

    private static final class InMemoryPrefsContext extends ContextWrapper {
        private final File filesDir;
        private final Map<String, InMemorySharedPreferences> stores = new HashMap<>();

        InMemoryPrefsContext(File filesDir) {
            super(null);
            this.filesDir = filesDir;
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public File getFilesDir() {
            return filesDir;
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            return stores.computeIfAbsent(name, k -> new InMemorySharedPreferences());
        }
    }

    private static final class InMemorySharedPreferences implements SharedPreferences {
        private final Map<String, Object> data = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String key, String defValue) { Object v = data.get(key); return v instanceof String ? (String) v : defValue; }
        @Override @SuppressWarnings("unchecked") public Set<String> getStringSet(String key, Set<String> defValues) { return defValues; }
        @Override public int getInt(String key, int defValue) { return defValue; }
        @Override public long getLong(String key, long defValue) { return defValue; }
        @Override public float getFloat(String key, float defValue) { return defValue; }
        @Override public boolean getBoolean(String key, boolean defValue) { return defValue; }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public Editor edit() { return new InMemoryEditor(data); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
    }

    private static final class InMemoryEditor implements SharedPreferences.Editor {
        private final Map<String, Object> target;
        private final Map<String, Object> staged = new HashMap<>();
        private boolean clear = false;

        InMemoryEditor(Map<String, Object> target) { this.target = target; }

        @Override public SharedPreferences.Editor putString(String key, String value) { staged.put(key, value); return this; }
        @Override public SharedPreferences.Editor putStringSet(String key, Set<String> values) { staged.put(key, values); return this; }
        @Override public SharedPreferences.Editor putInt(String key, int value) { staged.put(key, value); return this; }
        @Override public SharedPreferences.Editor putLong(String key, long value) { staged.put(key, value); return this; }
        @Override public SharedPreferences.Editor putFloat(String key, float value) { staged.put(key, value); return this; }
        @Override public SharedPreferences.Editor putBoolean(String key, boolean value) { staged.put(key, value); return this; }
        @Override public SharedPreferences.Editor remove(String key) { staged.put(key, this); return this; }
        @Override public SharedPreferences.Editor clear() { clear = true; return this; }
        @Override public boolean commit() { apply(); return true; }
        @Override public void apply() {
            if (clear) target.clear();
            for (Map.Entry<String, Object> e : staged.entrySet()) {
                if (e.getValue() == this) target.remove(e.getKey());
                else target.put(e.getKey(), e.getValue());
            }
        }
    }
}
