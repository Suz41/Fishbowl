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

    @Test
    public void testOrphanJellyfinFfmpegClassifierProtectsMkvRepairAndLiveChildren() {
        String jfTranscode = "/data/user/0/com.fishbowl.app/files/usr/opt/jellyfin/bin/ffmpeg -i movie.mkv -hls_segment_filename /data/data/com.fishbowl.app/files/home/.cache/jellyfin/transcodes/abc%d.mp4";
        String mkvRepair = "/data/user/0/com.fishbowl.app/files/usr/opt/jellyfin/bin/ffmpeg -i /storage/Movies/a.mkv -c copy /data/data/com.fishbowl.app/files/mkv_repair_tmp/.repair_1.tmp.mkv";
        String benchProbe = "/data/user/0/com.fishbowl.app/files/usr/opt/jellyfin/bin/ffmpeg -f lavfi -i testsrc2 -f null -";

        java.util.Set<Integer> liveServer = java.util.Collections.singleton(7286);
        java.util.Set<Integer> noServer = java.util.Collections.emptySet();

        // Reparented (ppid=1) Jellyfin transcode -> orphan -> clean up.
        Assert.assertTrue(ProcessPortHelper.isOrphanJellyfinFfmpeg(jfTranscode, 1, liveServer));
        // Dead server (empty active set) -> orphan -> clean up.
        Assert.assertTrue(ProcessPortHelper.isOrphanJellyfinFfmpeg(jfTranscode, 7286, noServer));
        // Active child of live jellyfin.dll -> MUST NOT kill.
        Assert.assertFalse(ProcessPortHelper.isOrphanJellyfinFfmpeg(jfTranscode, 7286, liveServer));
        // MKV repair and benchmark probes -> MUST NOT kill.
        Assert.assertFalse(ProcessPortHelper.isOrphanJellyfinFfmpeg(mkvRepair, 1, noServer));
        Assert.assertFalse(ProcessPortHelper.isOrphanJellyfinFfmpeg(benchProbe, 1, noServer));

        // Strict server cmdline check never matches opt/jellyfin/bin/ffmpeg.
        Assert.assertTrue(ProcessPortHelper.isJellyfinServerCmdline("/data/usr/lib/dotnet/dotnet /data/usr/lib/jellyfin/jellyfin.dll --datadir /data"));
        Assert.assertFalse(ProcessPortHelper.isJellyfinServerCmdline(mkvRepair));
        Assert.assertFalse(ProcessPortHelper.isJellyfinServerCmdline(jfTranscode));
    }
}
