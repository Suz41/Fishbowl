package com.fishbowl.app;

import com.fishbowl.app.core.AndroidCompat;
import com.fishbowl.app.core.ConnectionAddressManager;
import com.fishbowl.app.core.QrCodeEncoder;
import com.fishbowl.app.core.ServerReachabilityVerifier;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class Phase84AndCompatTest {

    @Test
    public void connectionAddress_validatesIpv4Ipv6HostnameHttpsAndRejectsUnsafeInputs() {
        ConnectionAddressManager.ValidationResult ipv4 =
                ConnectionAddressManager.validateAndNormalizeCustomUrl("http://192.168.1.40:8096/");
        assertTrue(ipv4.getValid());
        assertEquals("http://192.168.1.40:8096", ipv4.getNormalizedUrl());
        assertEquals(8096, ipv4.getPort());

        ConnectionAddressManager.ValidationResult https =
                ConnectionAddressManager.validateAndNormalizeCustomUrl("https://Media.Example.COM:443/");
        assertTrue(https.getValid());
        assertEquals("https://media.example.com", https.getNormalizedUrl());
        assertEquals("https", https.getScheme());

        ConnectionAddressManager.ValidationResult ipv6 =
                ConnectionAddressManager.validateAndNormalizeCustomUrl("http://[fe80::1]:8096");
        assertTrue(ipv6.getValid());
        assertEquals("http://[fe80::1]:8096", ipv6.getNormalizedUrl());

        assertFalse(ConnectionAddressManager.validateAndNormalizeCustomUrl("ftp://192.168.1.1").getValid());
        assertFalse(ConnectionAddressManager.validateAndNormalizeCustomUrl("http://user:pass@192.168.1.1").getValid());
        assertFalse(ConnectionAddressManager.validateAndNormalizeCustomUrl("http://192.168.1.1:70000").getValid());
        assertFalse(ConnectionAddressManager.validateAndNormalizeCustomUrl("http://bad host:8096").getValid());
        assertFalse(ConnectionAddressManager.validateAndNormalizeCustomUrl("http://192.168.1.1/?token=secret").getValid());
        assertFalse(ConnectionAddressManager.validateAndNormalizeCustomUrl("").getValid());
    }

    @Test
    public void connectionAddress_resolvesAllThreeModes() {
        ConnectionAddressManager.Config auto = new ConnectionAddressManager.Config(
                ConnectionAddressManager.Mode.AUTOMATIC, "https://jellyfin.example.com");
        List<ConnectionAddressManager.EndpointEntry> autoList = ConnectionAddressManager.resolveEndpoints(
                auto, "192.0.0.2", "192.168.1.10", "Wi-Fi", "100.64.0.5", 8096);
        assertEquals(3, autoList.size());
        assertFalse(autoList.get(0).isCustom());

        ConnectionAddressManager.Config custom = new ConnectionAddressManager.Config(
                ConnectionAddressManager.Mode.CUSTOM, "https://jellyfin.example.com");
        List<ConnectionAddressManager.EndpointEntry> customList = ConnectionAddressManager.resolveEndpoints(
                custom, "192.0.0.2", "192.168.1.10", "Wi-Fi", "100.64.0.5", 8096);
        assertEquals(1, customList.size());
        assertTrue(customList.get(0).isCustom());
        assertEquals("CUSTOM TLS", customList.get(0).getLabel());

        ConnectionAddressManager.Config both = new ConnectionAddressManager.Config(
                ConnectionAddressManager.Mode.AUTO_AND_CUSTOM, "https://jellyfin.example.com");
        List<ConnectionAddressManager.EndpointEntry> bothList = ConnectionAddressManager.resolveEndpoints(
                both, "192.0.0.2", "192.168.1.10", "Wi-Fi", null, 8096);
        assertEquals(3, bothList.size());
        assertTrue(bothList.get(0).isCustom());
        assertEquals("DEFAULT", bothList.get(1).getLabel());
        assertEquals("WI-FI", bothList.get(2).getLabel());
    }

    @Test
    public void reachabilityVerifier_distinguishesMatchingDifferentAndNonJellyfin() {
        String body = "{\"Id\":\"abc123\",\"ServerName\":\"Home\",\"Version\":\"12.4.0\",\"ProductName\":\"Jellyfin Server\"}";
        ServerReachabilityVerifier.VerificationResult match =
                ServerReachabilityVerifier.classifyPublicInfoResponse("https://jf.local", 200, body, "ABC123", 14L);
        assertEquals(ServerReachabilityVerifier.Status.VERIFIED_MATCH, match.getStatus());

        ServerReachabilityVerifier.VerificationResult diff =
                ServerReachabilityVerifier.classifyPublicInfoResponse("https://jf.local", 200, body, "other-id", 18L);
        assertEquals(ServerReachabilityVerifier.Status.DIFFERENT_SERVER, diff.getStatus());

        ServerReachabilityVerifier.VerificationResult nonJf =
                ServerReachabilityVerifier.classifyPublicInfoResponse("https://jf.local", 200, "{\"ok\":true}", "abc123", 5L);
        assertEquals(ServerReachabilityVerifier.Status.REACHABLE_NON_JELLYFIN, nonJf.getStatus());
    }

    @Test
    public void qrCodeEncoder_generatesValidStructureAcrossLengthsAndRejectsEmptyOrOversize() {
        assertNull(QrCodeEncoder.encode(""));
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 200; i++) big.append('a');
        assertNull(QrCodeEncoder.encode(big.toString()));

        String[] samples = {
                "http://10.0.0.2:8096",
                "http://192.168.100.200:8096/web/index.html",
                "https://jellyfin.my-very-long-home-server-domain.example.com:8920/jellyfin"
        };
        for (String s : samples) {
            QrCodeEncoder.Matrix m = QrCodeEncoder.encode(s);
            assertNotNull("Expected QR matrix for " + s, m);
            int n = m.getSize();
            assertEquals(0, (n - 17) % 4);
            // Finder outer corner + center module checks
            assertTrue(m.get(0, 0));
            assertTrue(m.get(3, 3));
            assertTrue(m.get(n - 1, 0));
            assertTrue(m.get(0, n - 1));
            // Dark module at (8, size - 8)
            assertTrue(m.get(8, n - 8));
        }
    }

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
            for (File f : dir.listFiles() != null ? dir.listFiles() : new File[0]) f.delete();
            dir.delete();
        }
    }
}
