package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.importer.MovieImportJournal;
import com.fishbowl.app.jellyfin.JellyfinApiClient;
import com.fishbowl.app.ui.HomeImageCache;
import com.fishbowl.app.ui.HomeJellyfinFormatter;
import com.fishbowl.app.ui.HomeJellyfinSections;
import com.fishbowl.app.ui.HomeLibrarySnapshotCache;
import com.fishbowl.app.ui.HomeScreen;

import kotlin.Unit;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Unit tests for Homepage UI Enhancement & Jellyfin Integration:
 * - Library retrieval (Movies & TV Series) + poster refresh / remote image selection
 * - Active session filtering, device/network classification, playback formatting (Video & Music)
 * - Admin-only session termination guard & Jellyfin API calls
 * - Image cache key construction, memory/disk invalidation, and external auth isolation
 * - Dynamic HomeScreen dock/shortcut transitions & transient error preservation
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class HomeJellyfinIntegrationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private Application context;
    private File testFilesDir;
    private MiniServer mockServer;
    private MiniServer externalImageServer;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        testFilesDir = tempFolder.newFolder("app_files");
        AppPaths.setFilesDirForTesting(testFilesDir);
        JellyfinApiClient.resetForTesting();
        JellyfinApiClient.setBypassProcessGuardForTesting(true);
        JellyfinApiClient.clearCachedToken(context);
        HomeImageCache.clearMemory();
        context.getSharedPreferences(JellyfinApiClient.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit();
    }

    @After
    public void tearDown() throws Exception {
        if (mockServer != null) {
            mockServer.close();
            mockServer = null;
        }
        if (externalImageServer != null) {
            externalImageServer.close();
            externalImageServer = null;
        }
        HomeImageCache.clearMemory();
        JellyfinApiClient.resetForTesting();
        AppPaths.resetForTesting();
    }

    @Test
    public void testFormatterDeviceNetworkTimeAndMusicHelpers() {
        assertEquals("Smart TV", HomeJellyfinFormatter.inferDeviceType("Jellyfin Tizen", "Samsung Q80 TV"));
        assertEquals("TV", HomeJellyfinFormatter.inferDeviceType("Android TV", "Shield"));
        assertEquals("Android", HomeJellyfinFormatter.inferDeviceType("Findroid", "Pixel 8"));
        assertEquals("Web Browser", HomeJellyfinFormatter.inferDeviceType("Jellyfin Web", "Chrome"));

        assertEquals("Local", HomeJellyfinFormatter.inferConnectionType("127.0.0.1:45122"));
        assertEquals("LAN", HomeJellyfinFormatter.inferConnectionType("192.168.1.44:50000"));
        assertEquals("LAN", HomeJellyfinFormatter.inferConnectionType("10.117.71.24"));
        assertEquals("VPN", HomeJellyfinFormatter.inferConnectionType("100.88.12.9"));
        assertEquals("Remote", HomeJellyfinFormatter.inferConnectionType("8.8.8.8:443"));
        assertNull(HomeJellyfinFormatter.inferConnectionType("  "));

        long posTicks = 4356L * HomeJellyfinFormatter.TICKS_PER_SECOND; // 01:12:36
        long totalTicks = 10144L * HomeJellyfinFormatter.TICKS_PER_SECOND; // 02:49:04 -> rem 01:36:28
        assertEquals("01:12:36", HomeJellyfinFormatter.formatTicksHms(posTicks));
        assertEquals("-01:36:28", HomeJellyfinFormatter.formatRemainingTicksHms(posTicks, totalTicks));
        assertEquals(429, HomeJellyfinFormatter.formatProgressPermille(posTicks, totalTicks));

        JellyfinApiClient.NowPlayingInfo movie = new JellyfinApiClient.NowPlayingInfo(
                "m1", "Interstellar", "Movie", 2014,
                null, null, null, null, null, null,
                Collections.emptyList(), null, totalTicks, "tag1", null, null
        );
        assertEquals("Interstellar (2014)", HomeJellyfinFormatter.formatNowPlayingTitle(movie));
        assertNull(HomeJellyfinFormatter.formatNowPlayingMusicMeta(movie));
        assertEquals("m1", movie.artworkTarget().getFirst());

        JellyfinApiClient.NowPlayingInfo music = new JellyfinApiClient.NowPlayingInfo(
                "tr1", "Time", "Audio", null,
                null, null, null, null,
                "alb1", "Inception OST",
                Arrays.asList("Hans Zimmer"), "Hans Zimmer",
                275L * HomeJellyfinFormatter.TICKS_PER_SECOND, "tTag", null, "albTag"
        );
        assertEquals("Time", HomeJellyfinFormatter.formatNowPlayingTitle(music));
        assertEquals("Hans Zimmer · Inception OST", HomeJellyfinFormatter.formatNowPlayingMusicMeta(music));
        assertEquals("alb1", music.artworkTarget().getFirst());
        assertEquals("albTag", music.artworkTarget().getSecond());

        assertEquals(4, HomeJellyfinFormatter.computeVisiblePosterCount(320));
        assertEquals(5, HomeJellyfinFormatter.computeVisiblePosterCount(480));
        assertEquals(6, HomeJellyfinFormatter.computeVisiblePosterCount(680));

        assertEquals("4K UHD (3840x2160)", HomeJellyfinFormatter.formatResolutionQuality(3840, 2160));
        assertEquals("1080p FHD (1920x1080)", HomeJellyfinFormatter.formatResolutionQuality(1920, 1080));
        JellyfinApiClient.MediaStreamInfo vidStream = new JellyfinApiClient.MediaStreamInfo(
                "Video", "hevc", "Main 10", null, null, null,
                3840, 2160, 10, "HDR", "HDR10", 23.976, 18500000L,
                null, null, null, true, false, false
        );
        assertEquals("HEVC (H.265) · Main 10 · 10-bit · HDR10", HomeJellyfinFormatter.formatVideoCodecSummary(vidStream));

        JellyfinApiClient.MediaStreamInfo audStream = new JellyfinApiClient.MediaStreamInfo(
                "Audio", "eac3", null, "eng", null, null,
                null, null, null, null, null, null, 640000L,
                6, "5.1", 48000, true, false, false
        );
        assertEquals("1. EAC3 (DD+) · 5.1 · ENG · 640 kbps · 48 kHz [Default]", HomeJellyfinFormatter.formatAudioTrackSummary(audStream, 0));

        JellyfinApiClient.MediaStreamInfo subStream = new JellyfinApiClient.MediaStreamInfo(
                "Subtitle", "subrip", null, "eng", null, null,
                null, null, null, null, null, null, null,
                null, null, null, false, false, true
        );
        assertEquals("1. SRT (SubRip) · ENG · External", HomeJellyfinFormatter.formatSubtitleTrackSummary(subStream, 0));
    }

    @Test
    public void testFilterActiveSessionsExcludesDisconnectedStaleAndInternalClient() {
        long now = 1_700_000_000_000L;

        JellyfinApiClient.SessionInfo internalPoll = new JellyfinApiClient.SessionInfo(
                "s0", JellyfinApiClient.FISHBOWL_DEVICE_ID, JellyfinApiClient.FISHBOWL_DEVICE_NAME,
                JellyfinApiClient.FISHBOWL_APP_NAME, "1.4.11", null, null, "127.0.0.1",
                true, null, now - 1000L, false, null, null, null, null
        );
        JellyfinApiClient.SessionInfo disconnected = new JellyfinApiClient.SessionInfo(
                "s1", "tv-1", "Living Room TV", "Tizen", "1.0", "u1", "suz", "192.168.1.50",
                false, null, now - 5000L, false, null, null, null, null
        );
        JellyfinApiClient.SessionInfo staleIdle = new JellyfinApiClient.SessionInfo(
                "s2", "ph-1", "Old Phone", "Android", "2.6", "u1", "suz", "192.168.1.51",
                true, null, now - (15L * 60_000L), false, null, null, null, null
        );
        JellyfinApiClient.SessionInfo activeTv = new JellyfinApiClient.SessionInfo(
                "s3", "tv-2", "Samsung Smart TV", "Jellyfin Tizen", "1.8", "u1", "suz", "192.168.1.80",
                true, null, now - 4000L, true,
                new JellyfinApiClient.NowPlayingInfo(
                        "m1", "Interstellar", "Movie", 2014,
                        null, null, null, null, null, null,
                        Collections.emptyList(), null, 100_000_000L, "p1", null, null
                ),
                new JellyfinApiClient.PlayStateInfo(false, 25_000_000L, "DirectPlay", false),
                null, null
        );

        List<JellyfinApiClient.SessionInfo> filtered = HomeJellyfinFormatter.filterActiveSessions(
                Arrays.asList(internalPoll, disconnected, staleIdle, activeTv),
                now
        );
        assertEquals(1, filtered.size());
        assertEquals("s3", filtered.get(0).getId());
    }

    @Test
    public void testJellyfinApiLibraryPosterRefreshSessionsAndTerminate() throws Exception {
        List<String> calls = new CopyOnWriteArrayList<>();
        List<String> externalHeaders = new CopyOnWriteArrayList<>();

        externalImageServer = new MiniServer((method, path, query, headers, body) -> {
            if (headers.containsKey("x-emby-token") || headers.containsKey("authorization")) {
                externalHeaders.add("LEAKED");
            }
            return new MiniServer.Response(200, "image/png", createTinyPngBytes());
        });

        mockServer = new MiniServer((method, path, query, headers, body) -> {
            calls.add(method + " " + path + (query.isEmpty() ? "" : "?" + query));
            if ("GET".equals(method) && "/Users".equals(path)) {
                JSONArray arr = new JSONArray();
                arr.put(new JSONObject().put("Id", "u_admin").put("Name", "suz")
                        .put("Policy", new JSONObject().put("IsAdministrator", true)));
                arr.put(new JSONObject().put("Id", "u_guest").put("Name", "guest")
                        .put("Policy", new JSONObject().put("IsAdministrator", false)));
                return new MiniServer.Response(200, "application/json", arr.toString().getBytes(StandardCharsets.UTF_8));
            }
            if ("GET".equals(method) && path.endsWith("/Items")) {
                String type = query.contains("IncludeItemTypes=Series") ? "Series" : "Movie";
                JSONArray itemsArr = new JSONArray();
                if ("Movie".equals(type)) {
                    itemsArr.put(new JSONObject()
                            .put("Id", "mov_watched")
                            .put("Name", "Watched Classic")
                            .put("Type", "Movie")
                            .put("ProductionYear", 2001)
                            .put("UserData", new JSONObject().put("Played", true)));
                    itemsArr.put(new JSONObject()
                            .put("Id", "mov_1")
                            .put("Name", "Interstellar")
                            .put("Type", "Movie")
                            .put("ProductionYear", 2014)
                            .put("PrimaryImageAspectRatio", 0.6667)
                            .put("ImageTags", new JSONObject().put("Primary", "tag_orig"))
                            .put("UserData", new JSONObject().put("Played", false)));
                } else {
                    itemsArr.put(new JSONObject()
                            .put("Id", "ser_1")
                            .put("Name", "Dark")
                            .put("Type", "Series")
                            .put("ProductionYear", 2017)
                            .put("PrimaryImageAspectRatio", 0.6667)
                            .put("ImageTags", new JSONObject().put("Primary", "tag_orig")));
                }
                JSONObject root = new JSONObject().put("Items", itemsArr);
                return new MiniServer.Response(200, "application/json", root.toString().getBytes(StandardCharsets.UTF_8));
            }
            if ("DELETE".equals(method) && "/Items/mov_1".equals(path)) {
                return new MiniServer.Response(204, "application/json", new byte[0]);
            }
            if ("GET".equals(method) && path.endsWith("/Items/mov_1")) {
                JSONArray streams = new JSONArray()
                        .put(new JSONObject().put("Type", "Video").put("Codec", "hevc").put("Profile", "Main 10")
                                .put("Width", 1920).put("Height", 1080).put("BitDepth", 10)
                                .put("VideoRangeType", "HDR10").put("AverageFrameRate", 24.0).put("BitRate", 8400000L))
                        .put(new JSONObject().put("Type", "Audio").put("Codec", "aac").put("Channels", 6)
                                .put("Language", "eng").put("BitRate", 384000L).put("SampleRate", 48000).put("IsDefault", true))
                        .put(new JSONObject().put("Type", "Subtitle").put("Codec", "subrip").put("Language", "eng")
                                .put("IsDefault", true).put("IsExternal", false));
                JSONObject src = new JSONObject()
                        .put("Container", "mkv")
                        .put("Path", "/sdcard/FishbowlMedia/Movies/Interstellar (2014)/Interstellar.mkv")
                        .put("Size", 3221225472L)
                        .put("MediaStreams", streams);
                JSONObject detail = new JSONObject()
                        .put("Id", "mov_1")
                        .put("Name", "Interstellar")
                        .put("Type", "Movie")
                        .put("ProductionYear", 2014)
                        .put("Container", "mkv")
                        .put("MediaSources", new JSONArray().put(src));
                return new MiniServer.Response(200, "application/json", detail.toString().getBytes(StandardCharsets.UTF_8));
            }
            if ("POST".equals(method) && "/Items/mov_1/Refresh".equals(path)) {
                assertTrue(query.contains("ReplaceAllImages=false"));
                return new MiniServer.Response(204, "application/json", new byte[0]);
            }
            if ("GET".equals(method) && "/Items/mov_1/RemoteImages".equals(path)) {
                JSONArray imgs = new JSONArray()
                        .put(new JSONObject().put("Url", "http://127.0.0.1:" + externalImageServer.getPort() + "/posterA.jpg")
                                .put("ProviderName", "TMDb").put("Width", 1000).put("Height", 1500))
                        .put(new JSONObject().put("Url", "http://127.0.0.1:" + externalImageServer.getPort() + "/posterA.jpg")
                                .put("ProviderName", "Duplicate"));
                return new MiniServer.Response(200, "application/json",
                        new JSONObject().put("Images", imgs).toString().getBytes(StandardCharsets.UTF_8));
            }
            if ("POST".equals(method) && "/Items/mov_1/RemoteImages/Download".equals(path)) {
                return new MiniServer.Response(204, "application/json", new byte[0]);
            }
            if ("GET".equals(method) && "/Sessions".equals(path)) {
                JSONObject np = new JSONObject()
                        .put("Id", "track_9").put("Name", "Cornfield Chase").put("Type", "Audio")
                        .put("AlbumId", "alb_9").put("Album", "Interstellar OST")
                        .put("AlbumArtist", "Hans Zimmer")
                        .put("Artists", new JSONArray().put("Hans Zimmer"))
                        .put("RunTimeTicks", 1260000000L)
                        .put("AlbumPrimaryImageTag", "alb_tag");
                JSONObject ps = new JSONObject()
                        .put("IsPaused", false).put("PositionTicks", 420000000L).put("PlayMethod", "DirectPlay");
                JSONObject s = new JSONObject()
                        .put("Id", "sess_tv").put("DeviceId", "dev_tv").put("DeviceName", "Samsung Smart TV")
                        .put("Client", "Jellyfin Tizen").put("UserName", "suz")
                        .put("RemoteEndPoint", "192.168.1.99").put("IsActive", true)
                        .put("LastActivityDate", "2026-12-17T10:30:00Z")
                        .put("NowPlayingItem", np).put("PlayState", ps);
                return new MiniServer.Response(200, "application/json",
                        new JSONArray().put(s).toString().getBytes(StandardCharsets.UTF_8));
            }
            if ("POST".equals(method) && "/Sessions/sess_tv/Playing/Stop".equals(path)) {
                return new MiniServer.Response(204, "application/json", new byte[0]);
            }
            if ("DELETE".equals(method) && "/Devices".equals(path)) {
                return new MiniServer.Response(204, "application/json", new byte[0]);
            }
            return new MiniServer.Response(404, "text/plain", new byte[0]);
        });

        JellyfinApiClient.setBaseUrlForTesting("http://127.0.0.1:" + mockServer.getPort());
        context.getSharedPreferences(JellyfinApiClient.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("api_token", "test-admin-token")
                .putString("last_user_id", "u_admin")
                .putString("last_username", "suz")
                .commit();

        JellyfinApiClient.ApiResult<List<JellyfinApiClient.HomeMediaItem>> movies =
                JellyfinApiClient.getHomeLibraryItems(context, "Movie", 24);
        assertTrue(movies.getSuccess());
        assertEquals(2, movies.getData().size());
        assertTrue(movies.getData().get(0).getPlayed());
        assertFalse(movies.getData().get(1).getPlayed());
        List<JellyfinApiClient.HomeMediaItem> ordered = HomeJellyfinFormatter.sortUnwatchedFirst(movies.getData());
        assertEquals("Interstellar", ordered.get(0).getName());
        assertEquals("Watched Classic", ordered.get(1).getName());

        JellyfinApiClient.ApiResult<List<JellyfinApiClient.HomeMediaItem>> series =
                JellyfinApiClient.getHomeLibraryItems(context, "Series", 24);
        assertTrue(series.getSuccess());
        assertEquals("Dark", series.getData().get(0).getName());

        JellyfinApiClient.ApiResult<JellyfinApiClient.HomeMediaItem> details =
                JellyfinApiClient.getItemDetails(context, "mov_1");
        assertTrue(details.getSuccess());
        assertEquals("mkv", details.getData().getContainer());
        assertEquals(1, details.getData().getMediaSources().size());
        assertEquals(3, details.getData().getMediaSources().get(0).getStreams().size());
        assertEquals("hevc", details.getData().getMediaSources().get(0).getStreams().get(0).getCodec());

        JellyfinApiClient.ApiResult<Boolean> refresh = JellyfinApiClient.refreshItemMetadata(context, "mov_1");
        assertTrue(refresh.getSuccess());

        JellyfinApiClient.ApiResult<List<JellyfinApiClient.RemoteImageInfo>> remotes =
                JellyfinApiClient.getRemoteImages(context, "mov_1");
        assertTrue(remotes.getSuccess());
        assertEquals(1, remotes.getData().size());

        // Ensure external CDN image downloads never leak Jellyfin auth tokens
        JellyfinApiClient.ApiResult<byte[]> extBytes =
                JellyfinApiClient.downloadImageBytes(context, remotes.getData().get(0).getUrl());
        assertTrue(extBytes.getSuccess());
        assertTrue("External download must not receive Jellyfin tokens", externalHeaders.isEmpty());

        assertTrue(JellyfinApiClient.applyRemoteImage(context, "mov_1", remotes.getData().get(0).getUrl()).getSuccess());

        JellyfinApiClient.ApiResult<List<JellyfinApiClient.SessionInfo>> sessions = JellyfinApiClient.getSessions(context);
        assertTrue(sessions.getSuccess());
        assertEquals(1, sessions.getData().size());
        assertEquals("Audio", sessions.getData().get(0).getNowPlaying().getType());

        assertTrue(JellyfinApiClient.terminateSession(context, "sess_tv", "dev_tv", true).getSuccess());
        assertTrue(calls.stream().anyMatch(c -> c.startsWith("DELETE /Devices?id=dev_tv")));

        assertTrue(JellyfinApiClient.deleteLibraryItem(context, "mov_1").getSuccess());
        assertTrue(calls.stream().anyMatch(c -> c.equals("DELETE /Items/mov_1")));

        // Non-admin user must be refused session termination & delete cleanly
        context.getSharedPreferences(JellyfinApiClient.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("last_user_id", "u_guest")
                .putString("last_username", "guest")
                .commit();
        JellyfinApiClient.ApiResult<Boolean> denied = JellyfinApiClient.terminateSession(context, "sess_tv", "dev_tv", false);
        assertFalse(denied.getSuccess());
        assertEquals(403, denied.getStatusCode());

        JellyfinApiClient.ApiResult<Boolean> delDenied = JellyfinApiClient.deleteLibraryItem(context, "mov_1");
        assertFalse(delDenied.getSuccess());
        assertEquals(403, delDenied.getStatusCode());
    }

    @Test
    public void testImageCacheInvalidationClearsDiskEntriesForItem() throws Exception {
        File cacheDir = new File(context.getCacheDir(), "home_posters");
        cacheDir.mkdirs();
        File itemFile = new File(cacheDir, "mov123_abc.img");
        File otherFile = new File(cacheDir, "mov999_xyz.img");
        try (FileOutputStream fos = new FileOutputStream(itemFile)) {
            fos.write(new byte[]{1, 2, 3});
        }
        try (FileOutputStream fos = new FileOutputStream(otherFile)) {
            fos.write(new byte[]{4, 5, 6});
        }

        HomeImageCache.invalidateItem(context, "mov123");
        assertFalse(itemFile.exists());
        assertTrue(otherFile.exists());
        otherFile.delete();
    }

    @Test
    public void testHomeScreenDockButtonsAndDynamicLibraryVisibility() {
        Activity activity = Robolectric.buildActivity(Activity.class).create().get();
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            JellyfinController ctrl = JellyfinController.getInstance();
            HomeScreen screen = new HomeScreen(
                    activity,
                    ctrl,
                    exec,
                    action -> {},
                    () -> {},
                    () -> {},
                    () -> {}
            );
            View root = screen.buildView();
            screen.renderState();

            List<Button> buttons = collectViews(root, Button.class);
            Button primary = findButtonByText(buttons, "START SERVER");
            if (primary == null) {
                primary = findButtonByText(buttons, "SETUP / RETRY INSTALL");
            }
            Button scanBtn = findButtonByText(buttons, "SCAN LIBRARY");
            Button stopBtn = findButtonByText(buttons, "STOP");
            Button openJf = findButtonByText(buttons, "OPEN JELLYFIN");

            assertNotNull("Primary server button should exist", primary);
            assertNotNull("SCAN LIBRARY secondary button must exist", scanBtn);
            assertNotNull("STOP secondary button must exist", stopBtn);
            assertNotNull("OPEN JELLYFIN shortcut button must exist", openJf);
            assertFalse("SCAN LIBRARY must be disabled when server is stopped", scanBtn.isEnabled());
            assertFalse("OPEN JELLYFIN must be disabled when server is stopped", openJf.isEnabled());
            assertNull("RESTART SERVER must NOT be displayed simultaneously with START SERVER",
                    findButtonByText(buttons, "RESTART SERVER"));

            // Endpoint rows must have no dot_* indicators and no copy ImageView icons, with right-aligned values
            assertNull("Endpoint dot_default must be removed", root.findViewWithTag("dot_default"));
            assertNull("Endpoint dot_lan must be removed", root.findViewWithTag("dot_lan"));
            assertNull("Endpoint dot_account must be removed", root.findViewWithTag("dot_account"));
            assertTrue("HomeScreen endpoint rows must not keep copy ImageView icons",
                    collectViews(root, android.widget.ImageView.class).isEmpty());
            boolean hasRightAlignedDefault = collectViews(root, TextView.class).stream()
                    .anyMatch(tv -> tv.getText() != null && tv.getText().toString().endsWith(":8096")
                            && (tv.getGravity() & android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK) == android.view.Gravity.END);
            assertTrue("Endpoint values must be right-aligned", hasRightAlignedDefault);

            // Verify section dynamic visibility & transient error preservation
            HomeJellyfinSections sections = new HomeJellyfinSections(activity, exec, () -> Unit.INSTANCE, () -> Unit.INSTANCE);
            android.widget.LinearLayout parent = new android.widget.LinearLayout(activity);
            sections.attachSections(parent);
            View moviesSection = parent.getChildAt(0);
            View seriesSection = parent.getChildAt(1);
            View devicesSection = parent.getChildAt(2);
            View nowPlayingSection = parent.getChildAt(3);
            assertEquals(View.GONE, moviesSection.getVisibility());
            assertEquals(View.GONE, seriesSection.getVisibility());
            assertEquals("CONNECTED DEVICES must be hidden until connected", View.GONE, devicesSection.getVisibility());
            assertEquals("NOW PLAYING must be hidden until playing", View.GONE, nowPlayingSection.getVisibility());

            // Idle session keeps both Home CONNECTED DEVICES (moved to Connect Device) and NOW PLAYING hidden
            JellyfinApiClient.SessionInfo idleSession = new JellyfinApiClient.SessionInfo(
                    "s_idle", "d1", "Chrome", "Jellyfin Web", "12.4", "u1", "suz", "192.168.1.5",
                    true, null, System.currentTimeMillis(), false, null, null, null, null
            );
            sections.updateSessions(Collections.singletonList(idleSession));
            assertEquals("CONNECTED DEVICES moved off Home", View.GONE, devicesSection.getVisibility());
            assertEquals(View.GONE, nowPlayingSection.getVisibility());

            // Playing session reveals NOW PLAYING on Home while keeping CONNECTED DEVICES off Home
            JellyfinApiClient.SessionInfo playingSession = new JellyfinApiClient.SessionInfo(
                    "s_play", "d2", "Samsung TV", "Jellyfin Tizen", "1.8", "u1", "suz", "192.168.1.8",
                    true, null, System.currentTimeMillis(), true,
                    new JellyfinApiClient.NowPlayingInfo(
                            "m1", "Dune", "Movie", 2021, null, null, null, null, null, null,
                            Collections.emptyList(), null, 9_000_000_000L, "t1", null, null
                    ),
                    new JellyfinApiClient.PlayStateInfo(false, 1_000_000_000L, "DirectPlay", false),
                    null, null
            );
            sections.updateSessions(Collections.singletonList(playingSession));
            assertEquals("CONNECTED DEVICES moved off Home", View.GONE, devicesSection.getVisibility());
            assertEquals(View.VISIBLE, nowPlayingSection.getVisibility());

            // Clearing live runtime sessions hides both sections again
            sections.clearLiveRuntimeSessions();
            assertEquals(View.GONE, devicesSection.getVisibility());
            assertEquals(View.GONE, nowPlayingSection.getVisibility());

            sections.updateMovies(Arrays.asList(
                    new JellyfinApiClient.HomeMediaItem(
                            "m_watched", "Old Watched", "Movie", 2019,
                            null, null, null, null,
                            Collections.emptyList(), null, null, null, null, null, null,
                            null, Collections.emptyList(), null, true
                    ),
                    new JellyfinApiClient.HomeMediaItem(
                            "m1", "Dune", "Movie", 2021,
                            null, null, null, null,
                            Collections.emptyList(), null, null, null, null, null, null,
                            null, Collections.emptyList(), null, false
                    )
            ));
            assertEquals(View.VISIBLE, moviesSection.getVisibility());
            boolean foundTick = collectViews(moviesSection, android.widget.ImageView.class).stream()
                    .anyMatch(iv -> "Watched".equals(String.valueOf(iv.getContentDescription())));
            assertTrue("Watched movie poster must render monochrome watched checkmark badge", foundTick);

            // Transient API failure must NOT hide populated movies section
            sections.onMediaRefreshError();
            assertEquals(View.VISIBLE, moviesSection.getVisibility());

            // Empty library from successful sync MUST hide movies section
            sections.updateMovies(Collections.emptyList());
            assertEquals(View.GONE, moviesSection.getVisibility());

            sections.cancelTimers();
            screen.cancelTimers();
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    public void testImporterSessionHistoryAutoClearPreservesDuplicateGuard() {
        MovieImportJournal journal = MovieImportJournal.getInstance(context);
        journal.clearHistory();

        MovieImportJournal.ImportRecord r = new MovieImportJournal.ImportRecord();
        r.id = "sess-item-1";
        r.sourceFilename = "Show.S01E01.1080p.mkv";
        r.sourceUriString = "content://downloads/1";
        r.sourcePath = "/storage/emulated/0/Download/Show.S01E01.1080p.mkv";
        r.destinationPath = "/storage/emulated/0/FishbowlMedia/TV/Show/Season 01/Show - S01E01.mkv";
        r.mediaType = "TV_SHOW";
        r.movieTitle = "Show";
        r.seasonNumber = 1;
        r.episodeNumber = 1;
        r.status = "COMPLETED";

        journal.addRecord(r);
        assertEquals(1, journal.getSessionHistory(20).size());
        assertTrue(journal.isAlreadyImported(r.sourceFilename, r.sourceUriString, r.sourcePath));

        journal.clearSessionHistory();
        assertEquals(0, journal.getSessionHistory(20).size());
        assertTrue("Clearing current session display must not lose persistent duplicate-import tracking",
                journal.isAlreadyImported(r.sourceFilename, r.sourceUriString, r.sourcePath));

        journal.clearHistory();
    }

    @Test
    public void testOfflineLibrarySnapshotCacheRoundTripAndPartialPreserve() {
        HomeLibrarySnapshotCache.clear(context);
        HomeLibrarySnapshotCache.Snapshot empty = HomeLibrarySnapshotCache.load(context);
        assertFalse(empty.getHasMovies());
        assertFalse(empty.getHasSeries());

        JellyfinApiClient.MediaStreamInfo vid = new JellyfinApiClient.MediaStreamInfo(
                "Video", "h264", "High", null, null, null,
                1920, 804, 8, "SDR", "SDR", 24.0, 6_000_000L,
                null, null, null, true, false, false
        );
        JellyfinApiClient.MediaSourceInfo src = new JellyfinApiClient.MediaSourceInfo(
                "mkv", "/storage/emulated/0/FishbowlMedia/Movies/Baththa (2026)/Baththa (2026).mkv",
                2_147_483_648L, 6_200_000L, 90_000_000_000L, Collections.singletonList(vid)
        );
        JellyfinApiClient.HomeMediaItem movie = new JellyfinApiClient.HomeMediaItem(
                "mov_b", "Baththa", "Movie", 2026, 90_000_000_000L,
                null, null, null, Collections.emptyList(), src.getPath(),
                "tag_b", 0.6667, null, null, null, "mkv",
                Collections.singletonList(src), null, true
        );
        JellyfinApiClient.HomeMediaItem show = new JellyfinApiClient.HomeMediaItem(
                "ser_d", "Dark", "Series", 2017, null,
                null, null, null, Collections.emptyList(), null,
                "tag_d", 0.6667, null, 3, 26, null,
                Collections.emptyList(), null, false
        );

        HomeLibrarySnapshotCache.savePartial(context, Collections.singletonList(movie), Collections.singletonList(show));
        HomeLibrarySnapshotCache.Snapshot loaded = HomeLibrarySnapshotCache.load(context);
        assertTrue(loaded.getHasMovies());
        assertTrue(loaded.getHasSeries());
        assertEquals(1, loaded.getMovies().size());
        assertEquals("Baththa", loaded.getMovies().get(0).getName());
        assertTrue(loaded.getMovies().get(0).getPlayed());
        assertEquals("mkv", loaded.getMovies().get(0).getContainer());
        assertEquals("h264", loaded.getMovies().get(0).getMediaSources().get(0).getStreams().get(0).getCodec());
        assertEquals(1, loaded.getSeries().size());
        assertEquals("Dark", loaded.getSeries().get(0).getName());

        // Partial movie refresh must preserve previously cached series
        HomeLibrarySnapshotCache.savePartial(context, Collections.emptyList(), null);
        HomeLibrarySnapshotCache.Snapshot afterPartial = HomeLibrarySnapshotCache.load(context);
        assertTrue(afterPartial.getHasMovies());
        assertEquals(0, afterPartial.getMovies().size());
        assertTrue(afterPartial.getHasSeries());
        assertEquals(1, afterPartial.getSeries().size());

        HomeLibrarySnapshotCache.clear(context);
    }

    @Test
    public void testEpisodeFormattingSpecialsMultiEpisodeAndMissingMetadata() {
        assertEquals("S01 E01", HomeJellyfinFormatter.formatEpisodeCode(1, 1, null));
        assertEquals("S01 E01-E02", HomeJellyfinFormatter.formatEpisodeCode(1, 1, 2));
        assertEquals("S00 E01", HomeJellyfinFormatter.formatEpisodeCode(0, 1, null));
        assertEquals("S00 E02-E03", HomeJellyfinFormatter.formatEpisodeCode(0, 2, 3));
        assertEquals("Special", HomeJellyfinFormatter.formatEpisodeCode(0, null, null));
        assertEquals("E05", HomeJellyfinFormatter.formatEpisodeCode(null, 5, null));
        assertEquals("E05-E06", HomeJellyfinFormatter.formatEpisodeCode(null, 5, 6));
        assertEquals("S02", HomeJellyfinFormatter.formatEpisodeCode(2, null, null));
        assertNull(HomeJellyfinFormatter.formatEpisodeCode(null, null, null));

        long oneHour = 3600L * HomeJellyfinFormatter.TICKS_PER_SECOND;
        long pos20m = 1200L * HomeJellyfinFormatter.TICKS_PER_SECOND;

        JellyfinApiClient.HomeMediaItem epResume = new JellyfinApiClient.HomeMediaItem(
                "ep_1", "The Boy Who Lived", "Episode", 2026, oneHour,
                "Harry learns the truth.", null, null, Collections.emptyList(),
                null, "ep_tag_1", 1.77, null, null, null, "mkv",
                Collections.emptyList(), null, false,
                "ser_hp", "Harry Potter", "sea_1", "Season 1",
                1, 1, null, "ser_tag_hp", pos20m, null, 1, false, "2026-12-25T10:00:00Z"
        );
        assertEquals("Harry Potter", HomeJellyfinFormatter.formatEpisodeSeriesLine(epResume));
        assertEquals("S01 E01 · The Boy Who Lived", HomeJellyfinFormatter.formatEpisodeTitleLine(epResume));
        assertEquals(333, HomeJellyfinFormatter.computeItemProgressPermille(epResume));
        assertEquals(Long.valueOf(2400L * HomeJellyfinFormatter.TICKS_PER_SECOND),
                HomeJellyfinFormatter.computeRemainingTicks(pos20m, oneHour));
        assertEquals("In progress", HomeJellyfinFormatter.formatWatchedStatus(epResume));
        assertEquals("40m left · 33%", HomeJellyfinFormatter.formatItemMetaLine(epResume));
        assertEquals("TV Episode", HomeJellyfinFormatter.formatItemTypeLabel(epResume, ""));
        assertEquals("ep_1", epResume.episodeArtworkTarget().getFirst());
        assertEquals("ep_tag_1", epResume.episodeArtworkTarget().getSecond());
        assertEquals("ser_hp", epResume.seriesFallbackArtworkTarget().getFirst());

        JellyfinApiClient.HomeMediaItem epNoThumb = epResume.copy(
                epResume.getId(), epResume.getName(), epResume.getType(),
                epResume.getProductionYear(), epResume.getRunTimeTicks(), epResume.getOverview(),
                epResume.getOfficialRating(), epResume.getCommunityRating(), epResume.getGenres(),
                epResume.getPath(), null, epResume.getPrimaryImageAspectRatio(),
                epResume.getDateCreated(), epResume.getChildCount(), epResume.getRecursiveItemCount(),
                epResume.getContainer(), epResume.getMediaSources(), epResume.getSampleEpisodeLabel(),
                true, epResume.getSeriesId(), epResume.getSeriesName(), epResume.getSeasonId(),
                epResume.getSeasonName(), 0, 2, null, "ser_tag_hp",
                0L, null, 1, false, null
        );
        assertEquals("ser_hp", epNoThumb.episodeArtworkTarget().getFirst());
        assertEquals("ser_tag_hp", epNoThumb.episodeArtworkTarget().getSecond());
        assertEquals("Harry Potter · Special", HomeJellyfinFormatter.formatEpisodeSeriesLine(epNoThumb));
        assertEquals("S00 E02 · The Boy Who Lived", HomeJellyfinFormatter.formatEpisodeTitleLine(epNoThumb));
        assertEquals("Special Episode", HomeJellyfinFormatter.formatItemTypeLabel(epNoThumb, ""));
        assertEquals("Watched", HomeJellyfinFormatter.formatWatchedStatus(epNoThumb));

        // Guard against stale/mismatched series metadata overwriting episode details
        JellyfinApiClient.HomeMediaItem wrongSeries = new JellyfinApiClient.HomeMediaItem(
                "ser_hp", "Harry Potter", "Series", 2026, 0L,
                "Series overview", null, null, Collections.emptyList(),
                null, "ser_tag_hp", 0.6667, null, 1, 2, null,
                Collections.emptyList(), null, false
        );
        assertSameOrEqualId(epResume, HomeJellyfinFormatter.mergeEpisodeDetailsPreservingIdentity(epResume, wrongSeries));

        JellyfinApiClient.HomeMediaItem sameIdSeriesType = wrongSeries.copy(
                "ep_1", wrongSeries.getName(), wrongSeries.getType(),
                wrongSeries.getProductionYear(), wrongSeries.getRunTimeTicks(), wrongSeries.getOverview(),
                wrongSeries.getOfficialRating(), wrongSeries.getCommunityRating(), wrongSeries.getGenres(),
                wrongSeries.getPath(), wrongSeries.getPrimaryImageTag(), wrongSeries.getPrimaryImageAspectRatio(),
                wrongSeries.getDateCreated(), wrongSeries.getChildCount(), wrongSeries.getRecursiveItemCount(),
                wrongSeries.getContainer(), wrongSeries.getMediaSources(), wrongSeries.getSampleEpisodeLabel(),
                wrongSeries.getPlayed(), null, null, null, null, null, null, null, null,
                0L, null, 0, false, null
        );
        JellyfinApiClient.HomeMediaItem guarded =
                HomeJellyfinFormatter.mergeEpisodeDetailsPreservingIdentity(epResume, sameIdSeriesType);
        assertEquals("Episode", guarded.getType());
        assertEquals("The Boy Who Lived", guarded.getName());
        assertEquals("Harry Potter", guarded.getSeriesName());
    }

    private static void assertSameOrEqualId(
            JellyfinApiClient.HomeMediaItem expected,
            JellyfinApiClient.HomeMediaItem actual
    ) {
        assertEquals(expected.getId(), actual.getId());
        assertEquals(expected.getName(), actual.getName());
        assertEquals(expected.getType(), actual.getType());
    }

    @Test
    public void testSeriesEpisodesApiParsingAndSeasonGrouping() throws Exception {
        mockServer = new MiniServer((method, path, query, headers, body) -> {
            if ("GET".equals(method) && "/Users/u_admin/Items".equals(path) && query.contains("ParentId=ser_hp")) {
                assertTrue(query.contains("IncludeItemTypes=Episode"));
                assertTrue(query.contains("StartIndex=0"));
                assertTrue(query.contains("Limit=100"));
                JSONArray items = new JSONArray()
                        .put(new JSONObject()
                                .put("Id", "ep_sp1")
                                .put("Name", "Behind the Magic")
                                .put("Type", "Episode")
                                .put("SeriesId", "ser_hp")
                                .put("SeriesName", "Harry Potter")
                                .put("ParentIndexNumber", 0)
                                .put("IndexNumber", 1)
                                .put("RunTimeTicks", 18_000_000_000L)
                                .put("SeriesPrimaryImageTag", "ser_img")
                                .put("UserData", new JSONObject().put("Played", false)))
                        .put(new JSONObject()
                                .put("Id", "ep_s2e1")
                                .put("Name", "The Chamber")
                                .put("Type", "Episode")
                                .put("SeriesId", "ser_hp")
                                .put("SeriesName", "Harry Potter")
                                .put("SeasonId", "sea_2")
                                .put("SeasonName", "Season 2")
                                .put("ParentIndexNumber", 2)
                                .put("IndexNumber", 1)
                                .put("RunTimeTicks", 35_000_000_000L)
                                .put("ImageTags", new JSONObject().put("Primary", "ep2_img"))
                                .put("UserData", new JSONObject().put("Played", true)))
                        .put(new JSONObject()
                                .put("Id", "ep_s1e1")
                                .put("Name", "The Boy Who Lived")
                                .put("Type", "Episode")
                                .put("SeriesId", "ser_hp")
                                .put("SeriesName", "Harry Potter")
                                .put("SeasonId", "sea_1")
                                .put("SeasonName", "Season 1")
                                .put("ParentIndexNumber", 1)
                                .put("IndexNumber", 1)
                                .put("IndexNumberEnd", 2)
                                .put("Overview", "Ep overview")
                                .put("RunTimeTicks", 36_000_000_000L)
                                .put("MediaSources", new JSONArray()
                                        .put(new JSONObject().put("Container", "mkv").put("Size", 4_426_885_339L)))
                                .put("ImageTags", new JSONObject().put("Primary", "ep1_img"))
                                .put("SeriesPrimaryImageTag", "ser_img")
                                .put("UserData", new JSONObject()
                                        .put("PlaybackPositionTicks", 12_000_000_000L)
                                        .put("PlayedPercentage", 33.3)
                                        .put("PlayCount", 1)
                                        .put("IsFavorite", true)
                                        .put("Played", false)
                                        .put("LastPlayedDate", "2026-12-25T12:00:00Z")));
                return new MiniServer.Response(200, "application/json",
                        new JSONObject().put("Items", items).toString().getBytes(StandardCharsets.UTF_8));
            }
            return new MiniServer.Response(404, "text/plain", new byte[0]);
        });

        JellyfinApiClient.setBaseUrlForTesting("http://127.0.0.1:" + mockServer.getPort());
        context.getSharedPreferences(JellyfinApiClient.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("api_token", "test-admin-token")
                .putString("last_user_id", "u_admin")
                .putString("last_username", "suz")
                .commit();

        JellyfinApiClient.ApiResult<List<JellyfinApiClient.HomeMediaItem>> res =
                JellyfinApiClient.getSeriesEpisodes(context, "ser_hp", 100, 0);
        assertTrue(res.getSuccess());
        assertEquals(3, res.getData().size());

        List<HomeJellyfinFormatter.SeasonGroup> groups =
                HomeJellyfinFormatter.groupEpisodesBySeason(res.getData());
        assertEquals(3, groups.size());
        assertEquals("Season 1", groups.get(0).getTitle());
        assertEquals("Season 2", groups.get(1).getTitle());
        assertEquals("Specials", groups.get(2).getTitle());

        JellyfinApiClient.HomeMediaItem ep1 = groups.get(0).getEpisodes().get(0);
        assertEquals("S01 E01-E02 · The Boy Who Lived", HomeJellyfinFormatter.formatEpisodeTitleLine(ep1));
        assertEquals("Ep overview", ep1.getOverview());
        assertEquals("ep_s1e1", ep1.episodeArtworkTarget().getFirst());
        assertEquals(Long.valueOf(4_426_885_339L), ep1.sizeBytes());
        assertEquals(12_000_000_000L, ep1.getPlaybackPositionTicks());
        assertTrue(ep1.isFavorite());

        JellyfinApiClient.HomeMediaItem ep2 = groups.get(1).getEpisodes().get(0);
        assertTrue(ep2.getPlayed());
        assertEquals("Watched", HomeJellyfinFormatter.formatWatchedStatus(ep2));

        JellyfinApiClient.HomeMediaItem sp = groups.get(2).getEpisodes().get(0);
        assertEquals("ser_hp", sp.episodeArtworkTarget().getFirst());
        assertEquals("ser_img", sp.episodeArtworkTarget().getSecond());
        assertEquals("S00 E01 · Behind the Magic", HomeJellyfinFormatter.formatEpisodeTitleLine(sp));
    }

    @Test
    public void homeLibrarySnapshotCache_persistsSeriesEpisodesAndPrunesDeletedSeries() throws Exception {
        HomeLibrarySnapshotCache.clear(context);

        JellyfinApiClient.HomeMediaItem hpSeries = new JellyfinApiClient.HomeMediaItem(
                "ser_hp", "Harry Potter", "Series", 2001, null, null, null, null,
                java.util.Collections.emptyList(), null, "ser_img", 0.67, null, 1, 2
        );
        JellyfinApiClient.HomeMediaItem oldSeries = new JellyfinApiClient.HomeMediaItem(
                "ser_old", "Old Show", "Series", 2020, null, null, null, null,
                java.util.Collections.emptyList(), null, null, null, null, 1, 1
        );
        JellyfinApiClient.MediaStreamInfo video = new JellyfinApiClient.MediaStreamInfo(
                "Video", "h264", "High", null, null, null, 1920, 872, 8, null, null, 24.0,
                8_000_000L, null, null, null, true, false, false, 0, "2.20:1"
        );
        JellyfinApiClient.MediaSourceInfo src = new JellyfinApiClient.MediaSourceInfo(
                "mkv", "/storage/Harry Potter/S01E01.mkv", 4_426_885_339L, 8_600_000L,
                36_600_000_000L, java.util.Collections.singletonList(video)
        );
        JellyfinApiClient.HomeMediaItem ep1 = new JellyfinApiClient.HomeMediaItem(
                "ep_1", "The Boy Who Lived", "Episode", 2001, 36_600_000_000L, null, null, null,
                java.util.Collections.emptyList(), src.getPath(), "ep1_img", 1.77, null, null, null,
                "mkv", java.util.Collections.singletonList(src), null, false,
                "ser_hp", "Harry Potter", "sea_1", "Season 1", 1, 1, null, "ser_img",
                12_000_000_000L, 33.3, 1, true, "2026-12-25T12:00:00Z"
        );

        HomeLibrarySnapshotCache.savePartial(context, java.util.Collections.emptyList(),
                java.util.Arrays.asList(hpSeries, oldSeries));
        HomeLibrarySnapshotCache.saveSeriesEpisodes(context, "ser_hp", java.util.Collections.singletonList(ep1));
        HomeLibrarySnapshotCache.saveSeriesEpisodes(context, "ser_old", java.util.Collections.singletonList(
                new JellyfinApiClient.HomeMediaItem("ep_old", "Pilot", "Episode")
        ));

        List<JellyfinApiClient.HomeMediaItem> loadedHp = HomeLibrarySnapshotCache.loadSeriesEpisodes(context, "ser_hp");
        assertEquals(1, loadedHp.size());
        assertEquals("ep_1", loadedHp.get(0).getId());
        assertEquals("ser_hp", loadedHp.get(0).getSeriesId());
        assertEquals("Season 1", loadedHp.get(0).getSeasonName());
        assertEquals(Integer.valueOf(1), loadedHp.get(0).getParentIndexNumber());
        assertEquals(Integer.valueOf(1), loadedHp.get(0).getIndexNumber());
        assertEquals(Long.valueOf(4_426_885_339L), loadedHp.get(0).sizeBytes());
        assertEquals("2.20:1", loadedHp.get(0).getMediaSources().get(0).getStreams().get(0).getAspectRatio());
        assertEquals(12_000_000_000L, loadedHp.get(0).getPlaybackPositionTicks());
        assertTrue(loadedHp.get(0).isFavorite());

        JellyfinApiClient.HomeMediaItem ep1Watched = new JellyfinApiClient.HomeMediaItem(
                "ep_1", "The Boy Who Lived", "Episode", 2001, 36_600_000_000L, null, null, null,
                java.util.Collections.emptyList(), src.getPath(), "ep1_img", 1.77, null, null, null,
                "mkv", java.util.Collections.singletonList(src), null, true,
                "ser_hp", "Harry Potter", "sea_1", "Season 1", 1, 1, null, "ser_img",
                0L, 100.0, 2, true, "2026-12-25T13:00:00Z"
        );
        HomeLibrarySnapshotCache.updateCachedEpisode(context, ep1Watched);
        assertTrue(HomeLibrarySnapshotCache.loadSeriesEpisodes(context, "ser_hp").get(0).getPlayed());

        // Pruning removes deleted series episodes while keeping surviving series intact.
        HomeLibrarySnapshotCache.savePartial(context, null, java.util.Collections.singletonList(hpSeries));
        assertEquals(1, HomeLibrarySnapshotCache.loadSeriesEpisodes(context, "ser_hp").size());
        assertTrue(HomeLibrarySnapshotCache.loadSeriesEpisodes(context, "ser_old").isEmpty());

        // Legacy snapshot without seriesEpisodes still loads cleanly.
        java.io.File snapFile = new java.io.File(context.getFilesDir(), "home_library_snapshot.json");
        java.nio.file.Files.write(snapFile.toPath(),
                "{\"updatedAtMs\":123,\"movies\":[],\"series\":[]}".getBytes(StandardCharsets.UTF_8));
        HomeLibrarySnapshotCache.Snapshot legacy = HomeLibrarySnapshotCache.load(context);
        assertTrue(legacy.getHasMovies());
        assertTrue(legacy.getSeriesEpisodes().isEmpty());
    }

    @Test
    public void testNowPlayingMultiClientShowsSingleSelectedCard() {
        Activity activity = Robolectric.buildActivity(Activity.class).create().get();
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            HomeJellyfinSections sections = new HomeJellyfinSections(activity, exec, () -> Unit.INSTANCE, () -> Unit.INSTANCE);
            android.widget.LinearLayout parent = new android.widget.LinearLayout(activity);
            sections.attachSections(parent);
            android.widget.LinearLayout nowPlayingSection = (android.widget.LinearLayout) parent.getChildAt(3);
            android.view.View clientScroll = nowPlayingSection.getChildAt(1);
            android.widget.LinearLayout cardsContainer = (android.widget.LinearLayout) nowPlayingSection.getChildAt(2);

            JellyfinApiClient.SessionInfo s1 = new JellyfinApiClient.SessionInfo(
                    "s1", "d1", "Living Room TV", "Litefin", "2.12", "u1", "suz", "192.168.1.10",
                    true, null, System.currentTimeMillis(), true,
                    new JellyfinApiClient.NowPlayingInfo(
                            "m1", "Dune", "Movie", 2021, null, null, null, null, null, null,
                            Collections.emptyList(), null, 9_000_000_000L, "t1", null, null
                    ),
                    new JellyfinApiClient.PlayStateInfo(false, 1_000_000_000L, "DirectPlay", false),
                    null, null
            );
            JellyfinApiClient.SessionInfo s2 = new JellyfinApiClient.SessionInfo(
                    "s2", "d2", "Pixel 9", "Jellyfin Android", "2.6", "u1", "suz", "192.168.1.11",
                    true, null, System.currentTimeMillis(), true,
                    new JellyfinApiClient.NowPlayingInfo(
                            "m2", "Interstellar", "Movie", 2014, null, null, null, null, null, null,
                            Collections.emptyList(), null, 10_000_000_000L, "t2", null, null
                    ),
                    new JellyfinApiClient.PlayStateInfo(false, 2_000_000_000L, "DirectPlay", false),
                    null, null
            );
            JellyfinApiClient.SessionInfo s3 = new JellyfinApiClient.SessionInfo(
                    "s3", "d3", "MacBook", "Jellyfin Web", "12.4", "u1", "suz", "192.168.1.12",
                    true, null, System.currentTimeMillis(), true,
                    new JellyfinApiClient.NowPlayingInfo(
                            "m3", "Arrival", "Movie", 2016, null, null, null, null, null, null,
                            Collections.emptyList(), null, 7_000_000_000L, "t3", null, null
                    ),
                    new JellyfinApiClient.PlayStateInfo(false, 500_000_000L, "DirectPlay", false),
                    null, null
            );

            // 3 playing clients -> selector visible, only 1 card rendered (Dune).
            sections.updateSessions(Arrays.asList(s1, s2, s3));
            assertEquals(View.VISIBLE, nowPlayingSection.getVisibility());
            assertEquals(View.VISIBLE, clientScroll.getVisibility());
            assertEquals("Only one play card may be visible at a time", 1, cardsContainer.getChildCount());
            String cardText1 = collectTextJoined(cardsContainer);
            assertTrue(cardText1.contains("Dune"));
            assertFalse(cardText1.contains("Interstellar"));
            assertFalse(cardText1.contains("Arrival"));

            // Tap chip for Pixel 9 -> switches strictly to Interstellar.
            View chip2 = clientScroll.findViewWithTag("np_client_chip_s2");
            assertNotNull("Client selector chip s2 must exist", chip2);
            chip2.performClick();
            assertEquals(1, cardsContainer.getChildCount());
            String cardText2 = collectTextJoined(cardsContainer);
            assertTrue(cardText2.contains("Interstellar"));
            assertFalse(cardText2.contains("Dune"));
            assertFalse(cardText2.contains("Arrival"));

            // Reordered poll keeps chosen client (Pixel 9 / Interstellar) selected.
            sections.updateSessions(Arrays.asList(s3, s1, s2));
            assertEquals(1, cardsContainer.getChildCount());
            assertTrue(collectTextJoined(cardsContainer).contains("Interstellar"));

            // When chosen client stops, falls back to first remaining active session (Arrival).
            sections.updateSessions(Arrays.asList(s3, s1));
            assertEquals(1, cardsContainer.getChildCount());
            assertTrue(collectTextJoined(cardsContainer).contains("Arrival"));

            // Single playing session hides client selector strip.
            sections.updateSessions(Collections.singletonList(s1));
            assertEquals(View.GONE, clientScroll.getVisibility());
            assertEquals(1, cardsContainer.getChildCount());
            assertTrue(collectTextJoined(cardsContainer).contains("Dune"));
        } finally {
            exec.shutdownNow();
        }
    }

    private static String collectTextJoined(View root) {
        StringBuilder sb = new StringBuilder();
        for (TextView tv : collectViews(root, TextView.class)) {
            if (tv.getText() != null) sb.append(tv.getText()).append('\n');
        }
        return sb.toString();
    }

    private static <T extends View> List<T> collectViews(View root, Class<T> clazz) {
        List<T> result = new ArrayList<>();
        if (clazz.isInstance(root)) {
            result.add(clazz.cast(root));
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                result.addAll(collectViews(vg.getChildAt(i), clazz));
            }
        }
        return result;
    }

    private static Button findButtonByText(List<Button> buttons, String expected) {
        for (Button b : buttons) {
            if (b.getText() != null && b.getText().toString().equalsIgnoreCase(expected)) {
                return b;
            }
        }
        return null;
    }

    private static byte[] createTinyPngBytes() {
        Bitmap bmp = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
        bmp.recycle();
        return bos.toByteArray();
    }

    private static final class MiniServer implements Closeable {
        interface Handler {
            Response handle(String method, String path, String query, Map<String, String> headers, String body) throws Exception;
        }

        static final class Response {
            final int statusCode;
            final String contentType;
            final byte[] body;

            Response(int statusCode, String contentType, byte[] body) {
                this.statusCode = statusCode;
                this.contentType = contentType;
                this.body = body;
            }
        }

        private final ServerSocket serverSocket;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private volatile boolean closed = false;

        MiniServer(Handler handler) throws IOException {
            this.serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            Thread acceptThread = new Thread(() -> {
                while (!closed && !serverSocket.isClosed()) {
                    try {
                        Socket client = serverSocket.accept();
                        executor.execute(() -> handleClient(client, handler));
                    } catch (IOException ignored) {
                        if (closed) break;
                    }
                }
            }, "mini-home-test-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        int getPort() {
            return serverSocket.getLocalPort();
        }

        private void handleClient(Socket client, Handler handler) {
            try (Socket s = client) {
                BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                String requestLine = readLine(in);
                if (requestLine == null || requestLine.isEmpty()) return;
                String[] parts = requestLine.split(" ");
                String method = parts.length > 0 ? parts[0] : "GET";
                String fullTarget = parts.length > 1 ? parts[1] : "/";
                int qIdx = fullTarget.indexOf('?');
                String path = qIdx >= 0 ? fullTarget.substring(0, qIdx) : fullTarget;
                String query = qIdx >= 0 ? fullTarget.substring(qIdx + 1) : "";

                Map<String, String> headers = new LinkedHashMap<>();
                int contentLength = 0;
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                        String v = line.substring(colon + 1).trim();
                        headers.put(k, v);
                        if ("content-length".equals(k)) {
                            try {
                                contentLength = Integer.parseInt(v);
                            } catch (NumberFormatException ignored) {}
                        }
                    }
                }

                String body = "";
                if (contentLength > 0) {
                    byte[] rawBody = new byte[contentLength];
                    int offset = 0;
                    while (offset < contentLength) {
                        int read = in.read(rawBody, offset, contentLength - offset);
                        if (read == -1) break;
                        offset += read;
                    }
                    body = new String(rawBody, 0, offset, StandardCharsets.UTF_8);
                }

                Response resp = handler.handle(method, path, query, headers, body);
                OutputStream out = s.getOutputStream();
                StringBuilder hdr = new StringBuilder();
                hdr.append("HTTP/1.1 ").append(resp.statusCode).append(" OK\r\n");
                hdr.append("Content-Type: ").append(resp.contentType).append("\r\n");
                hdr.append("Content-Length: ").append(resp.body.length).append("\r\n");
                hdr.append("Connection: close\r\n\r\n");
                out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
                if (resp.body.length > 0) {
                    out.write(resp.body);
                }
                out.flush();
            } catch (Throwable ignored) {}
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') break;
                if (b != '\r') bos.write(b);
            }
            if (b == -1 && bos.size() == 0) return null;
            return bos.toString("UTF-8");
        }

        @Override
        public void close() throws IOException {
            closed = true;
            serverSocket.close();
            executor.shutdownNow();
        }
    }
}
