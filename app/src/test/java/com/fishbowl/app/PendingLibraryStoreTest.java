package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.fishbowl.app.jellyfin.JellyfinApiClient;
import com.fishbowl.app.jellyfin.PendingLibraryStore;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class PendingLibraryStoreTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        PendingLibraryStore.clearAllForTesting(context);
        // Point API client to an unreachable local port so tests run in offline queue mode safely.
        JellyfinApiClient.setBaseUrlForTesting("http://127.0.0.1:1");
    }

    @After
    public void tearDown() {
        JellyfinApiClient.setBaseUrlForTesting(null);
    }

    @Test
    public void normalizeAndLabelCollectionTypes() {
        assertEquals("movies", PendingLibraryStore.normalizeCollectionType("Movies"));
        assertEquals("tvshows", PendingLibraryStore.normalizeCollectionType("TV Series"));
        assertEquals("music", PendingLibraryStore.normalizeCollectionType("audio"));
        assertEquals("mixed", PendingLibraryStore.normalizeCollectionType("mixed"));
        assertEquals("MOVIES", PendingLibraryStore.collectionTypeLabel("movies"));
        assertEquals("TV SHOWS", PendingLibraryStore.collectionTypeLabel("tvshows"));
        assertEquals("MUSIC", PendingLibraryStore.collectionTypeLabel("music"));
    }

    @Test
    public void addOrQueueLibrary_rejectsInvalidPathsAndEmptyNames() {
        PendingLibraryStore.LibraryActionResult emptyName =
                PendingLibraryStore.addOrQueueLibrary(context, "  ", "movies", "/storage/emulated/0/Movies");
        assertFalse(emptyName.getSuccess());

        PendingLibraryStore.LibraryActionResult badPath =
                PendingLibraryStore.addOrQueueLibrary(context, "Movies", "movies", "../escape");
        assertFalse(badPath.getSuccess());

        PendingLibraryStore.LibraryActionResult relPath =
                PendingLibraryStore.addOrQueueLibrary(context, "Movies", "movies", "relative/path");
        assertFalse(relPath.getSuccess());
        assertTrue(PendingLibraryStore.getPendingOps(context).isEmpty());
    }

    @Test
    public void addOrQueueLibrary_queuesOfflineAndDeduplicates() {
        PendingLibraryStore.LibraryActionResult r1 =
                PendingLibraryStore.addOrQueueLibrary(context, "Anime", "tvshows", "/storage/emulated/0/FishbowlMedia/TV");
        assertTrue(r1.getSuccess());
        assertTrue(r1.getQueuedOffline());
        assertFalse(r1.getAppliedLive());

        // Adding exact same name + path replaces duplicate instead of doubling up.
        PendingLibraryStore.LibraryActionResult r2 =
                PendingLibraryStore.addOrQueueLibrary(context, "Anime", "tvshows", "/storage/emulated/0/FishbowlMedia/TV");
        assertTrue(r2.getSuccess());
        assertTrue(r2.getQueuedOffline());

        List<PendingLibraryStore.PendingLibraryOp> ops = PendingLibraryStore.getPendingOps(context);
        assertEquals(1, ops.size());
        assertEquals("Anime", ops.get(0).getName());
        assertEquals("tvshows", ops.get(0).getCollectionType());
        assertEquals(PendingLibraryStore.OP_ADD, ops.get(0).getOp());

        PendingLibraryStore.removePendingOp(context, ops.get(0).getId());
        assertTrue(PendingLibraryStore.getPendingOps(context).isEmpty());
    }

    @Test
    public void addOrQueueLibraryPaths_queuesMultiplePathsAndDeduplicates() {
        PendingLibraryStore.LibraryActionResult res = PendingLibraryStore.addOrQueueLibraryPaths(
                context,
                "Movies",
                "movies",
                Arrays.asList(
                        "/storage/emulated/0/FishbowlMedia/Movies",
                        "/storage/emulated/0/Download/Films",
                        "/storage/emulated/0/FishbowlMedia/Movies"
                )
        );
        assertTrue(res.getSuccess());
        assertTrue(res.getQueuedOffline());

        List<PendingLibraryStore.PendingLibraryOp> ops = PendingLibraryStore.getPendingOps(context);
        assertEquals(2, ops.size());
        assertEquals("/storage/emulated/0/FishbowlMedia/Movies", ops.get(0).getPath());
        assertEquals("/storage/emulated/0/Download/Films", ops.get(1).getPath());
    }

    @Test
    public void isScanActiveState_onlyTrueWhileInProgress() {
        assertTrue(PendingLibraryStore.isScanActiveState(com.fishbowl.app.jellyfin.JellyfinLibrarySync.ScanState.PREFLIGHT));
        assertTrue(PendingLibraryStore.isScanActiveState(com.fishbowl.app.jellyfin.JellyfinLibrarySync.ScanState.RUNNING));
        assertTrue(PendingLibraryStore.isScanActiveState(com.fishbowl.app.jellyfin.JellyfinLibrarySync.ScanState.RECONCILING));
        assertFalse(PendingLibraryStore.isScanActiveState(com.fishbowl.app.jellyfin.JellyfinLibrarySync.ScanState.IDLE));
        assertFalse(PendingLibraryStore.isScanActiveState(com.fishbowl.app.jellyfin.JellyfinLibrarySync.ScanState.COMPLETED));
        assertFalse(PendingLibraryStore.isScanActiveState(com.fishbowl.app.jellyfin.JellyfinLibrarySync.ScanState.FAILED));
        assertFalse(PendingLibraryStore.isScanActiveState(com.fishbowl.app.jellyfin.JellyfinLibrarySync.ScanState.CANCELLED));
        assertFalse(PendingLibraryStore.isScanActiveState(com.fishbowl.app.jellyfin.JellyfinLibrarySync.ScanState.AUTH_REQUIRED));
        assertFalse(PendingLibraryStore.isScanActiveState(com.fishbowl.app.jellyfin.JellyfinLibrarySync.ScanState.SERVER_OFFLINE));
        assertFalse(PendingLibraryStore.isScanActiveState(com.fishbowl.app.jellyfin.JellyfinLibrarySync.ScanState.BLOCKED_OFFLINE_STORAGE));
        assertFalse(PendingLibraryStore.isScanActiveState(null));
    }

    @Test
    public void readLocalDiskLibraries_parsesMultiPathOptionsAndMblink() throws Exception {
        File rootDefault = tempFolder.newFolder("default");
        File moviesDir = new File(rootDefault, "Movies");
        assertTrue(moviesDir.mkdirs());
        assertTrue(new File(moviesDir, "movies.collection").createNewFile());
        try (FileOutputStream fos = new FileOutputStream(new File(moviesDir, "Movies.mblink"))) {
            fos.write("/storage/emulated/0/FishbowlMedia/Movies".getBytes(StandardCharsets.UTF_8));
        }
        try (FileOutputStream fos = new FileOutputStream(new File(moviesDir, "options.xml"))) {
            String xml = "<LibraryOptions><PathInfos>"
                    + "<MediaPathInfo><Path>/storage/emulated/0/FishbowlMedia/Movies</Path></MediaPathInfo>"
                    + "<MediaPathInfo><Path>/storage/emulated/0/ExtraMovies</Path></MediaPathInfo>"
                    + "</PathInfos></LibraryOptions>";
            fos.write(xml.getBytes(StandardCharsets.UTF_8));
        }

        List<JellyfinApiClient.VirtualFolderInfo> libs = PendingLibraryStore.readLocalDiskLibraries(rootDefault);
        assertEquals(1, libs.size());
        assertEquals("Movies", libs.get(0).getName());
        assertEquals("movies", libs.get(0).getCollectionType());
        assertEquals(2, libs.get(0).getLocations().size());
        assertTrue(libs.get(0).getLocations().contains("/storage/emulated/0/FishbowlMedia/Movies"));
        assertTrue(libs.get(0).getLocations().contains("/storage/emulated/0/ExtraMovies"));
    }

    @Test
    public void shouldSkipRedundantServerStartScan_respectsWindowAndChanges() {
        long now = 2_000_000L;
        assertTrue(PendingLibraryStore.shouldSkipRedundantServerStartScan("server_start", false, now - 60_000L, now));
        assertFalse(PendingLibraryStore.shouldSkipRedundantServerStartScan("server_start", true, now - 60_000L, now));
        assertFalse(PendingLibraryStore.shouldSkipRedundantServerStartScan("server_start", false, 0L, now));
        assertFalse(PendingLibraryStore.shouldSkipRedundantServerStartScan("server_start", false, now - 31L * 60_000L, now));
        assertFalse(PendingLibraryStore.shouldSkipRedundantServerStartScan("drive_returned", false, now - 60_000L, now));
        assertFalse(PendingLibraryStore.shouldSkipRedundantServerStartScan("manual", false, now - 60_000L, now));
    }
}
