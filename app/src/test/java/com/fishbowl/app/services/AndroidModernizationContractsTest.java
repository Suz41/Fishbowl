package com.fishbowl.app.services;

import android.content.pm.ServiceInfo;

import com.fishbowl.app.JellyfinServerService;
import com.fishbowl.app.install.RuntimeManifest;

import org.junit.Assert;
import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Verifies Phase 6B modern Android SDK targeting and foreground service contracts.
 */
public class AndroidModernizationContractsTest {

    private static File resolveProjectRoot() {
        File cwd = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        if (new File(cwd, "gradle.properties").isFile()) return cwd;
        File parent = cwd.getParentFile();
        if (parent != null && new File(parent, "gradle.properties").isFile()) return parent;
        return cwd;
    }

    @Test
    public void testResolveForegroundServiceTypeByApiLevel() {
        Assert.assertEquals(0, JellyfinServerService.resolveForegroundServiceType(21));
        Assert.assertEquals(0, JellyfinServerService.resolveForegroundServiceType(28));
        Assert.assertEquals(0, JellyfinServerService.resolveForegroundServiceType(29));
        Assert.assertEquals(0, JellyfinServerService.resolveForegroundServiceType(33));
        Assert.assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                JellyfinServerService.resolveForegroundServiceType(34)
        );
        Assert.assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                JellyfinServerService.resolveForegroundServiceType(35)
        );
        Assert.assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                JellyfinServerService.resolveForegroundServiceType(36)
        );
    }

    @Test
    public void testGradleAndRuntimeSdkTargets() throws Exception {
        File root = resolveProjectRoot();
        String props = new String(
                Files.readAllBytes(new File(root, "gradle.properties").toPath()),
                StandardCharsets.UTF_8
        );
        Assert.assertTrue("minSdkVersion must remain 21", props.contains("minSdkVersion=21"));
        Assert.assertTrue("targetSdkVersion must be 35", props.contains("targetSdkVersion=35"));
        Assert.assertEquals(24, RuntimeManifest.MIN_ANDROID_API);
        Assert.assertEquals(35, RuntimeManifest.TARGET_ANDROID_API);
    }

    @Test
    public void testManifestSpecialUseAndDataSyncDeclarations() throws Exception {
        File manifestFile = new File(resolveProjectRoot(), "app/src/main/AndroidManifest.xml");
        Assert.assertTrue("AndroidManifest.xml must exist", manifestFile.isFile());

        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        Document doc = dbf.newDocumentBuilder().parse(manifestFile);

        boolean hasSpecialUsePerm = false;
        boolean hasDataSyncPerm = false;
        boolean hasMediaPlaybackPerm = false;
        NodeList perms = doc.getElementsByTagName("uses-permission");
        for (int i = 0; i < perms.getLength(); i++) {
            Element e = (Element) perms.item(i);
            String name = e.getAttributeNS("http://schemas.android.com/apk/res/android", "name");
            if ("android.permission.FOREGROUND_SERVICE_SPECIAL_USE".equals(name)) hasSpecialUsePerm = true;
            if ("android.permission.FOREGROUND_SERVICE_DATA_SYNC".equals(name)) hasDataSyncPerm = true;
            if ("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK".equals(name)) hasMediaPlaybackPerm = true;
        }
        Assert.assertTrue("FOREGROUND_SERVICE_SPECIAL_USE permission required", hasSpecialUsePerm);
        Assert.assertTrue("FOREGROUND_SERVICE_DATA_SYNC permission required", hasDataSyncPerm);
        Assert.assertFalse("Unused FOREGROUND_SERVICE_MEDIA_PLAYBACK should be removed", hasMediaPlaybackPerm);

        boolean checkedServerService = false;
        boolean checkedRepairService = false;
        NodeList services = doc.getElementsByTagName("service");
        for (int i = 0; i < services.getLength(); i++) {
            Element svc = (Element) services.item(i);
            String name = svc.getAttributeNS("http://schemas.android.com/apk/res/android", "name");
            String fgsType = svc.getAttributeNS("http://schemas.android.com/apk/res/android", "foregroundServiceType");
            if ("com.fishbowl.app.JellyfinServerService".equals(name)) {
                checkedServerService = true;
                Assert.assertEquals("specialUse", fgsType);
                boolean hasSubtype = false;
                NodeList props = svc.getElementsByTagName("property");
                for (int j = 0; j < props.getLength(); j++) {
                    Element p = (Element) props.item(j);
                    String pName = p.getAttributeNS("http://schemas.android.com/apk/res/android", "name");
                    String pVal = p.getAttributeNS("http://schemas.android.com/apk/res/android", "value");
                    if ("android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE".equals(pName) && !pVal.trim().isEmpty()) {
                        hasSubtype = true;
                    }
                }
                Assert.assertTrue("PROPERTY_SPECIAL_USE_FGS_SUBTYPE property required", hasSubtype);
            } else if ("com.fishbowl.app.repair.MkvRepairService".equals(name)) {
                checkedRepairService = true;
                Assert.assertEquals("dataSync", fgsType);
            }
        }
        Assert.assertTrue("JellyfinServerService must be declared", checkedServerService);
        Assert.assertTrue("MkvRepairService must be declared", checkedRepairService);
    }
}
