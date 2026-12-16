package com.fishbowl.app;

import com.fishbowl.app.process.ProcessPortHelper;
import com.fishbowl.app.security.FishbowlSecurityManager;

import org.junit.Assert;
import org.junit.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;

/**
 * Unit tests verifying Jellyfin port probing, security profile isolation,
 * and safe process helper edge cases.
 */
public class ProcessPortHelperTest {

    @Test
    public void testSecurityProfilesOnlyExposeJellyfin() {
        List<FishbowlSecurityManager.ServiceSecurityProfile> profiles =
                FishbowlSecurityManager.getServiceProfiles();
        Assert.assertEquals(1, profiles.size());
        Assert.assertEquals("jellyfin", profiles.get(0).getServiceId());
        Assert.assertEquals(8096, profiles.get(0).getDefaultPort());
    }

    @Test
    public void testJellyfinSecurityMappingOnlyIncludesJellyfin() {
        List<JellyfinAccountManager.ServiceSecurityMapping> mappings =
                JellyfinAccountManager.getServiceSecurityMappings();
        Assert.assertEquals(1, mappings.size());
        Assert.assertEquals("jellyfin", mappings.get(0).id);
        Assert.assertEquals(8096, mappings.get(0).port);
    }

    @Test
    public void testIsPortOccupiedDetectsBoundSocketAndUnboundPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int boundPort = socket.getLocalPort();
            Assert.assertTrue("Bound local port should report occupied",
                    ProcessPortHelper.isPortOccupied(boundPort, 300));
        }
        Assert.assertFalse("Unused high port should not report occupied",
                ProcessPortHelper.isPortOccupied(59997, 150));
    }

    @Test
    public void testFindPidListeningOnUnoccupiedPortReturnsZero() {
        int pid = ProcessPortHelper.findPidListeningOnPort(59999);
        Assert.assertEquals("Unoccupied port must resolve to PID 0", 0, pid);
    }

    @Test
    public void testKillProcessByPatternHandlesNullAndEmptySafely() {
        ProcessPortHelper.killProcessByPattern(null);
        ProcessPortHelper.killProcessByPattern("");
    }
}
