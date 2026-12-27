package com.fishbowl.app.devices;

import com.fishbowl.app.jellyfin.JellyfinApiClient;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class PlaybackSessionAccelTest {

    private static JellyfinApiClient.SessionInfo makeSession(
            String playMethod,
            Boolean isVideoDirect,
            Boolean isAudioDirect,
            String hwAccelType,
            boolean paused
    ) {
        JellyfinApiClient.MediaStreamInfo video = new JellyfinApiClient.MediaStreamInfo(
                "Video", "hevc", null, null, null, null, 1920, 1080, 10,
                null, null, 24.0, null, null, null, null,
                true, false, false, 0, null
        );
        JellyfinApiClient.MediaStreamInfo audio = new JellyfinApiClient.MediaStreamInfo(
                "Audio", "eac3", null, "eng", null, "5.1", null, null, null,
                null, null, null, null, 6, "5.1", null,
                true, false, false, 1, null
        );
        JellyfinApiClient.NowPlayingInfo item = new JellyfinApiClient.NowPlayingInfo(
                "item1", "Test Movie", "Movie", null, null, null, null, null,
                null, null, Collections.emptyList(), null,
                36000_000_000L, "tag1", null, null, "mkv",
                Arrays.asList(video, audio)
        );
        JellyfinApiClient.PlayStateInfo ps = new JellyfinApiClient.PlayStateInfo(
                paused, 600_000_000L, playMethod, false, 1, null
        );
        JellyfinApiClient.TranscodingInfoDetails ti = (isVideoDirect == null && isAudioDirect == null && hwAccelType == null)
                ? null
                : new JellyfinApiClient.TranscodingInfoDetails(
                        "ac3",
                        "h264",
                        "ts",
                        isVideoDirect,
                        isAudioDirect,
                        4_000_000L,
                        24.0,
                        10.0,
                        1280,
                        720,
                        2,
                        hwAccelType,
                        Collections.emptyList()
                );
        return new JellyfinApiClient.SessionInfo(
                "s1", "d1", "Samsung TV", "Litefin", "2.12.0", "u1", "suz",
                "10.0.0.2", true, null, null, false, item, ps,
                null, null, Collections.emptyList(), Collections.emptyList(), false,
                ti, null
        );
    }

    @Test
    public void labelsHwSwAudioOnlyAndDirectPlayTruthfully() {
        PlaybackSession direct = PlaybackSession.fromSession(
                makeSession("DirectPlay", null, null, null, false));
        assertNull(direct.accelBadgeText());
        assertEquals("DIRECT PLAY", direct.modeWithAccelLabel(false));
        assertNull(direct.conversionSummaryColored(false));

        PlaybackSession hw = PlaybackSession.fromSession(
                makeSession("Transcode", false, true, "mediacodec", false));
        assertEquals("HW", hw.accelBadgeText());
        assertEquals("TRANSCODE · HW", hw.modeWithAccelLabel(false));
        assertEquals("PAUSED · HW", hw.modeWithAccelLabel(true));
        CharSequence hwConv = hw.conversionSummaryColored(false);
        assertNotNull(hwConv);
        assertTrue(hwConv.toString().contains("HW (MEDIACODEC)"));

        PlaybackSession sw = PlaybackSession.fromSession(
                makeSession("Transcode", false, false, "none", false));
        assertEquals("SW", sw.accelBadgeText());
        assertEquals("TRANSCODE · SW", sw.modeWithAccelLabel(false));
        CharSequence swConv = sw.conversionSummaryColored(false);
        assertNotNull(swConv);
        assertTrue(swConv.toString().contains("· SW"));

        PlaybackSession audioOnly = PlaybackSession.fromSession(
                makeSession("DirectStream", true, false, "none", false));
        assertEquals("A:SW", audioOnly.accelBadgeText());
        assertEquals("REMUX · A:SW", audioOnly.modeWithAccelLabel(false));

        PlaybackSession swNullHw = PlaybackSession.fromSession(
                makeSession("Transcode", false, true, null, false));
        assertEquals("SW", swNullHw.accelBadgeText());
        assertEquals("TRANSCODE · SW", swNullHw.modeWithAccelLabel(false));

        JellyfinApiClient.NowPlayingInfo np = new JellyfinApiClient.NowPlayingInfo(
                "item2", "Unreported Movie", "Movie", null, null, null, null, null,
                null, null, Collections.emptyList(), null,
                36000_000_000L, "tag2", null, null, "mkv", Collections.emptyList()
        );
        JellyfinApiClient.SessionInfo noTi = new JellyfinApiClient.SessionInfo(
                "s2", "d2", "Client", "App", "1.0", "u1", "suz",
                "10.0.0.3", true, null, null, false, np,
                new JellyfinApiClient.PlayStateInfo(false, 100L, "Transcode", false, null, null),
                null, null, Collections.emptyList(), Collections.emptyList(), false,
                null, null
        );
        PlaybackSession unreported = PlaybackSession.fromSession(noTi);
        assertNull(unreported.accelBadgeText());
        assertEquals("TRANSCODING", unreported.modeWithAccelLabel(false));

        assertEquals("AUTO → HW", com.fishbowl.app.JellyfinEncodingConfig.formatEngineBadge("auto", "mediacodec"));
        assertEquals("AUTO → SW", com.fishbowl.app.JellyfinEncodingConfig.formatEngineBadge("auto", "none"));
        assertEquals("HW", com.fishbowl.app.JellyfinEncodingConfig.formatEngineBadge("hw", "mediacodec"));
        assertEquals("SW", com.fishbowl.app.JellyfinEncodingConfig.formatEngineBadge("hw", "none"));
        assertEquals("SW", com.fishbowl.app.JellyfinEncodingConfig.formatEngineBadge("sw", "mediacodec"));

        // Explicit libx264 output codec must classify as SW even if Jellyfin reports mediacodec backend.
        JellyfinApiClient.TranscodingInfoDetails swTi = new JellyfinApiClient.TranscodingInfoDetails(
                "aac", "libx264", "ts", false, true, 3_000_000L, 24.0, 20.0,
                1280, 720, 2, "mediacodec", Collections.emptyList()
        );
        JellyfinApiClient.SessionInfo swX264Session = new JellyfinApiClient.SessionInfo(
                "s3", "d3", "Browser", "Web", "12.4", "u1", "suz",
                "10.0.0.4", true, null, null, false, np,
                new JellyfinApiClient.PlayStateInfo(false, 200L, "Transcode", false, null, null),
                null, null, Collections.emptyList(), Collections.emptyList(), false,
                swTi, null
        );
        PlaybackSession swX264 = PlaybackSession.fromSession(swX264Session);
        assertEquals("SW", swX264.accelBadgeText());
        assertEquals("TRANSCODE · SW", swX264.modeWithAccelLabel(false));
    }
}
