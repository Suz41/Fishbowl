package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import com.fishbowl.app.JellyfinApiAndLibrarySyncTest.MiniHttpServer;
import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.importer.MovieFilenameParser;
import com.fishbowl.app.importer.MovieMetadata;
import com.fishbowl.app.jellyfin.JellyfinApiClient;
import com.fishbowl.app.jellyfin.PlaybackProgressSync;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Unit tests for Phase 4:
 * - Zero duplicate database (strictly native Jellyfin jellyfin.db + REST APIs + .nfo)
 * - Deleted & re-added movie playback progress (45m) survival across renamed/offline re-adds
 * - Multi-user UserData isolation
 * - Ambiguity protection across same-title / different-year releases
 * - Episode isolation (S01E02 vs S01E03) and .nfo / [tmdbid-...] sidecar generation & parsing
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class PlaybackProgressSyncTest {

    private static final long TICKS_45_MIN = 27_000_000_000L;
    private static final long TICKS_12_MIN = 7_200_000_000L;
    private static final String USER_A_ID = "68CCE0AA-1E93-4CB8-919B-A250F4A47FDF";
    private static final String USER_B_ID = "99AA11BB-22CC-33DD-44EE-556677889900";

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private Application context;
    private File testFilesDir;
    private File dbFile;
    private File mediaDir;
    private MiniHttpServer mockServer;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        testFilesDir = tempFolder.newFolder("files");
        mediaDir = tempFolder.newFolder("media");

        AppPaths.setFilesDirForTesting(testFilesDir);
        JellyfinApiClient.resetForTesting();
        PlaybackProgressSync.resetForTesting();
        JellyfinApiClient.setBypassProcessGuardForTesting(true);
        context.getSharedPreferences(JellyfinApiClient.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit();

        dbFile = new File(testFilesDir, "home/.local/share/jellyfin/data/jellyfin.db");
        JellyfinApiClient.setDbFileForTesting(dbFile);
        createFullJellyfinSchemaDb(dbFile);
    }

    @After
    public void tearDown() throws Exception {
        if (mockServer != null) {
            mockServer.close();
            mockServer = null;
        }
        JellyfinApiClient.resetForTesting();
        PlaybackProgressSync.resetForTesting();
        AppPaths.resetForTesting();
    }

    private void createFullJellyfinSchemaDb(File targetDb) {
        targetDb.getParentFile().mkdirs();
        SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(targetDb, null);
        try {
            db.execSQL("PRAGMA foreign_keys = ON;");
            db.execSQL("CREATE TABLE ApiKeys (" +
                    "Id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "DateCreated TEXT NOT NULL, " +
                    "DateLastActivity TEXT NOT NULL, " +
                    "Name TEXT NOT NULL, " +
                    "AccessToken TEXT NOT NULL)");
            db.execSQL("CREATE TABLE Users (" +
                    "Id TEXT NOT NULL PRIMARY KEY, " +
                    "Username TEXT NOT NULL)");
            db.execSQL("CREATE TABLE BaseItems (" +
                    "Id TEXT NOT NULL PRIMARY KEY, " +
                    "Name TEXT NULL, " +
                    "Path TEXT NULL, " +
                    "ProductionYear INTEGER NULL, " +
                    "SeriesName TEXT NULL, " +
                    "ParentIndexNumber INTEGER NULL, " +
                    "IndexNumber INTEGER NULL, " +
                    "IsFolder INTEGER NOT NULL DEFAULT 0, " +
                    "IsMovie INTEGER NOT NULL DEFAULT 0, " +
                    "Type TEXT NOT NULL)");
            db.execSQL("CREATE TABLE BaseItemProviders (" +
                    "ItemId TEXT NOT NULL, " +
                    "ProviderId TEXT NOT NULL, " +
                    "ProviderValue TEXT NOT NULL, " +
                    "PRIMARY KEY (ItemId, ProviderId), " +
                    "FOREIGN KEY (ItemId) REFERENCES BaseItems (Id) ON DELETE CASCADE)");
            db.execSQL("CREATE TABLE UserData (" +
                    "ItemId TEXT NOT NULL, " +
                    "UserId TEXT NOT NULL, " +
                    "CustomDataKey TEXT NOT NULL, " +
                    "AudioStreamIndex INTEGER NULL, " +
                    "IsFavorite INTEGER NOT NULL, " +
                    "LastPlayedDate TEXT NULL, " +
                    "Likes INTEGER NULL, " +
                    "PlayCount INTEGER NOT NULL, " +
                    "PlaybackPositionTicks INTEGER NOT NULL, " +
                    "Played INTEGER NOT NULL, " +
                    "Rating REAL NULL, " +
                    "SubtitleStreamIndex INTEGER NULL, " +
                    "RetentionDate TEXT NULL, " +
                    "PRIMARY KEY (ItemId, UserId, CustomDataKey), " +
                    "FOREIGN KEY (ItemId) REFERENCES BaseItems (Id) ON DELETE CASCADE, " +
                    "FOREIGN KEY (UserId) REFERENCES Users (Id) ON DELETE CASCADE)");

            // Seed real Jellyfin PLACEHOLDER row and users.
            db.execSQL("INSERT INTO BaseItems (Id, Name, Type) VALUES (?, 'Placeholder', 'PLACEHOLDER')",
                    new Object[]{PlaybackProgressSync.PLACEHOLDER_ITEM_ID});
            db.execSQL("INSERT INTO Users (Id, Username) VALUES (?, 'UserA')", new Object[]{USER_A_ID});
            db.execSQL("INSERT INTO Users (Id, Username) VALUES (?, 'UserB')", new Object[]{USER_B_ID});
        } finally {
            db.close();
        }
    }

    @Test
    public void testDeleteAndReaddMoviePreserves45MinProgressWithoutDuplicateDb() throws Exception {
        String token = JellyfinApiClient.ensureLocalApiKeyInDb(dbFile, context);
        assertNotNull(token);

        // 1. Seed original movie watched to 45 minutes by User A.
        SQLiteDatabase rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("PRAGMA foreign_keys = ON;");
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) VALUES (?, ?, ?, ?, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')",
                    new Object[]{"AAAA-1111", "Inception", "/storage/emulated/0/FishbowlMedia/Movies/Inception (2010)/Inception (2010).mkv", 2010});
            rw.execSQL("INSERT INTO BaseItemProviders (ItemId, ProviderId, ProviderValue) VALUES ('AAAA-1111', 'Tmdb', '27205')");
            rw.execSQL("INSERT INTO BaseItemProviders (ItemId, ProviderId, ProviderValue) VALUES ('AAAA-1111', 'Imdb', 'tt1375666')");
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES ('AAAA-1111', ?, '27205', 1, '2026-12-15 10:00:00', 0, ?, 0, NULL)",
                    new Object[]{USER_A_ID, TICKS_45_MIN});
        } finally {
            rw.close();
        }

        // Preserve canonical keys onto PLACEHOLDER inside jellyfin.db (no extra DB created!).
        PlaybackProgressSync.DbSyncSummary preSummary = PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(context, dbFile);
        assertTrue(preSummary.getPreservedKeysWritten() >= 3);

        // Confirm zero duplicate .db files exist under filesDir except jellyfin.db.
        assertEquals(1, countDbFiles(testFilesDir));

        // 2. Simulate user deleting original movie (FK CASCADE drops AAAA-1111 + BaseItemProviders).
        rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("PRAGMA foreign_keys = ON;");
            rw.execSQL("DELETE FROM BaseItems WHERE Id = 'AAAA-1111'");
        } finally {
            rw.close();
        }

        // 3. Re-add under a modified filename cleanly offline (NO BaseItemProviders yet!).
        File readdedFile = new File(mediaDir, "Inception.2010.4K.Remux/Inception.2010.4K.Remux.mkv");
        readdedFile.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(readdedFile)) {
            fos.write("REMUX".getBytes(StandardCharsets.UTF_8));
        }
        rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) VALUES (?, ?, ?, ?, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')",
                    new Object[]{"BBBB-2222", "Inception", readdedFile.getAbsolutePath(), 2010});
        } finally {
            rw.close();
        }

        // A) Pre-launch DB restore re-attaches UserData onto BBBB-2222 for User A only.
        PlaybackProgressSync.DbSyncSummary restoreSummary = PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(context, dbFile);
        assertEquals(1, restoreSummary.getItemsRestoredInDb());

        SQLiteDatabase ro = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try (Cursor c = ro.rawQuery("SELECT UserId, PlaybackPositionTicks, IsFavorite FROM UserData WHERE ItemId = 'BBBB-2222'", null)) {
            assertEquals(1, c.getCount());
            assertTrue(c.moveToFirst());
            assertEquals(USER_A_ID, c.getString(0));
            assertEquals(TICKS_45_MIN, c.getLong(1));
            assertEquals(1, c.getInt(2));
        } finally {
            ro.close();
        }

        // B) Also verify live HTTP REST sync when Jellyfin reports a newly scanned CCCC-3333 at 0 ticks.
        final List<String> userDataUpdates = new CopyOnWriteArrayList<>();
        final String apiUserA = USER_A_ID.replace("-", "").toLowerCase();
        final String apiUserB = USER_B_ID.replace("-", "").toLowerCase();

        mockServer = new MiniHttpServer((method, path, headers, body) -> {
            if ("/Users".equals(path)) {
                return MiniHttpServer.Response.json(200,
                        "[{\"Id\":\"" + apiUserA + "\",\"Name\":\"UserA\",\"Policy\":{\"IsAdministrator\":true}}," +
                                "{\"Id\":\"" + apiUserB + "\",\"Name\":\"UserB\",\"Policy\":{\"IsAdministrator\":false}}]");
            }
            if (("/Users/" + apiUserA + "/Items").equals(path)) {
                String json = "{\"Items\":[{\"Id\":\"cccc3333\",\"Name\":\"Inception\",\"Type\":\"Movie\",\"ProductionYear\":2010," +
                        "\"Path\":\"" + readdedFile.getAbsolutePath().replace("\\", "\\\\") + "\"," +
                        "\"ProviderIds\":{\"Tmdb\":\"27205\"},\"UserData\":{\"Played\":false,\"PlaybackPositionTicks\":0,\"PlayCount\":0,\"IsFavorite\":false}}]}";
                return MiniHttpServer.Response.json(200, json);
            }
            if (("/Users/" + apiUserB + "/Items").equals(path)) {
                return MiniHttpServer.Response.json(200,
                        "{\"Items\":[{\"Id\":\"cccc3333\",\"Name\":\"Inception\",\"Type\":\"Movie\",\"ProductionYear\":2010,\"ProviderIds\":{\"Tmdb\":\"27205\"},\"UserData\":{\"Played\":false,\"PlaybackPositionTicks\":0}}]}");
            }
            if (path.endsWith("/UserData") && "POST".equals(method)) {
                userDataUpdates.add(path + "|" + body);
                return MiniHttpServer.Response.json(200, "{\"PlaybackPositionTicks\":" + TICKS_45_MIN + "}");
            }
            return MiniHttpServer.Response.empty(404);
        });
        JellyfinApiClient.setBaseUrlForTesting("http://127.0.0.1:" + mockServer.getPort());

        PlaybackProgressSync.HttpSyncSummary httpSummary = PlaybackProgressSync.syncProgressAfterLibraryScan(context);
        assertEquals(2, httpSummary.getUsersChecked());
        assertEquals(1, httpSummary.getProgressRestoredCount());
        assertEquals(0, httpSummary.getFailures());
        assertEquals(1, userDataUpdates.size());
        assertTrue(userDataUpdates.get(0).contains(apiUserA));
        assertFalse(userDataUpdates.get(0).contains(apiUserB));
        JSONObject sentProgress = new JSONObject(userDataUpdates.get(0).split("\\|", 2)[1]);
        assertEquals(TICKS_45_MIN, sentProgress.getLong("PlaybackPositionTicks"));
        assertFalse(sentProgress.getBoolean("Played"));
    }

    @Test
    public void testNfoGenerationAndWatchedRestorationByTmdbSidecar() throws Exception {
        String token = JellyfinApiClient.ensureLocalApiKeyInDb(dbFile, context);
        assertNotNull(token);

        // Write sidecar NFO via import helper and verify round-trip XML + path ID parsing.
        File movieFolder = new File(mediaDir, "The Dark Knight (2008) [tmdbid-155]");
        movieFolder.mkdirs();
        File movieFile = new File(movieFolder, "The Dark Knight (2008).mkv");
        try (FileOutputStream fos = new FileOutputStream(movieFile)) {
            fos.write("TDK".getBytes(StandardCharsets.UTF_8));
        }
        MovieMetadata meta = new MovieMetadata(
                MovieFilenameParser.MediaType.MOVIE, "The Dark Knight & Co", 2008, -1, -1, -1, "", "", "", 155, 1.0, "TMDB"
        );
        PlaybackProgressSync.writeImportNfoSidecar(movieFolder, movieFile, meta, "The Dark Knight & Co", 2008, false);

        File nfoFile = new File(movieFolder, "movie.nfo");
        assertTrue(nfoFile.exists());
        PlaybackProgressSync.SidecarIds parsedNfo = PlaybackProgressSync.parseNfoFile(nfoFile);
        assertEquals("155", parsedNfo.getTmdbId());

        // Seed detached watched status in UserData ONLY keyed by TMDB 155 (expired RetentionDate previously).
        SQLiteDatabase rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES (?, ?, '155', 0, '2026-10-01 00:00:00', 2, 0, 1, '2026-10-15 00:00:00')",
                    new Object[]{PlaybackProgressSync.PLACEHOLDER_ITEM_ID, USER_A_ID});
        } finally {
            rw.close();
        }

        // Verify bracket & brace tags strip cleanly with ICU-safe regex.
        assertEquals("inception", PlaybackProgressSync.normalizeTitle("Inception (2010) [tmdbid-27205] {edition-IMAX}"));

        // Verify RetentionDate extension runs even for previously detached rows.
        PlaybackProgressSync.DbSyncSummary dbRes = PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(context, dbFile);
        assertEquals(1, dbRes.getRetentionExtendedRows());

        final List<String> playedCalls = new CopyOnWriteArrayList<>();
        final String apiUserA = USER_A_ID.replace("-", "").toLowerCase();
        mockServer = new MiniHttpServer((method, path, headers, body) -> {
            if ("/Users".equals(path)) {
                return MiniHttpServer.Response.json(200, "[{\"Id\":\"" + apiUserA + "\",\"Name\":\"UserA\"}]");
            }
            if (("/Users/" + apiUserA + "/Items").equals(path)) {
                // Deliberately omit ProviderIds from API so PlaybackProgressSync resolves via [tmdbid-155] / movie.nfo!
                String json = "{\"Items\":[{\"Id\":\"tdk999\",\"Name\":\"Dark Knight Renamed\",\"Type\":\"Movie\"," +
                        "\"Path\":\"" + movieFile.getAbsolutePath().replace("\\", "\\\\") + "\"," +
                        "\"ProviderIds\":{},\"UserData\":{\"Played\":false,\"PlaybackPositionTicks\":0}}]}";
                return MiniHttpServer.Response.json(200, json);
            }
            if (path.contains("/PlayedItems/tdk999") && "POST".equals(method)) {
                playedCalls.add(path);
                return MiniHttpServer.Response.empty(204);
            }
            return MiniHttpServer.Response.empty(404);
        });
        JellyfinApiClient.setBaseUrlForTesting("http://127.0.0.1:" + mockServer.getPort());

        PlaybackProgressSync.HttpSyncSummary httpRes = PlaybackProgressSync.syncProgressAfterLibraryScan(context);
        assertEquals(1, httpRes.getPlayedMarkedCount());
        assertEquals(1, playedCalls.size());
    }

    @Test
    public void testAmbiguityGuardRejectsDifferentYearsAndMultiYearYearlessMatches() {
        SQLiteDatabase rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            // Watched: Dune (1984) + The Lion King (1994) + The Lion King (2019)
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES (?, ?, 'fb_title:dune|1984', 0, NULL, 0, ?, 0, '2035-01-01 00:00:00')",
                    new Object[]{PlaybackProgressSync.PLACEHOLDER_ITEM_ID, USER_A_ID, TICKS_45_MIN});
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES (?, ?, 'fb_title:the lion king|1994', 0, NULL, 1, 0, 1, '2035-01-01 00:00:00')",
                    new Object[]{PlaybackProgressSync.PLACEHOLDER_ITEM_ID, USER_A_ID});
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES (?, ?, 'fb_title:the lion king|2019', 0, NULL, 0, ?, 0, '2035-01-01 00:00:00')",
                    new Object[]{PlaybackProgressSync.PLACEHOLDER_ITEM_ID, USER_A_ID, TICKS_12_MIN});

            // Re-added Dune (2021) [different year] & yearless The Lion King [ambiguous across 1994 and 2019]
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) VALUES ('DUNE2021', 'Dune', '/m/Dune (2021).mkv', 2021, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')");
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) VALUES ('LK_AMBIG', 'The Lion King', '/m/The Lion King.mkv', NULL, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')");
        } finally {
            rw.close();
        }

        PlaybackProgressSync.DbSyncSummary summary = PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(context, dbFile);
        assertEquals(0, summary.getItemsRestoredInDb());
    }

    @Test
    public void testEpisodeProgressIsolatesBetweenSeasonAndEpisodeNumbers() {
        SQLiteDatabase rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, SeriesName, ParentIndexNumber, IndexNumber, IsFolder, IsMovie, Type) " +
                            "VALUES ('EP_OLD_2', 'Cat''s in the Bag', '/tv/Breaking Bad (2008)/Season 01/S01E02.mkv', 2008, 'Breaking Bad', 1, 2, 0, 0, 'MediaBrowser.Controller.Entities.TV.Episode')");
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES ('EP_OLD_2', ?, 'old-ep-key', 0, NULL, 0, ?, 0, NULL)",
                    new Object[]{USER_A_ID, TICKS_12_MIN});
        } finally {
            rw.close();
        }

        PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(context, dbFile);

        rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("DELETE FROM BaseItems WHERE Id = 'EP_OLD_2'");
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, SeriesName, ParentIndexNumber, IndexNumber, IsFolder, IsMovie, Type) " +
                    "VALUES ('EP_NEW_2', 'Cat''s in the Bag', '/tv/Breaking Bad (2008)/Season 01/Breaking Bad S01E02 1080p.mkv', 2008, 'Breaking Bad', 1, 2, 0, 0, 'MediaBrowser.Controller.Entities.TV.Episode')");
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, SeriesName, ParentIndexNumber, IndexNumber, IsFolder, IsMovie, Type) " +
                    "VALUES ('EP_NEW_3', '...And the Bag''s in the River', '/tv/Breaking Bad (2008)/Season 01/Breaking Bad S01E03.mkv', 2008, 'Breaking Bad', 1, 3, 0, 0, 'MediaBrowser.Controller.Entities.TV.Episode')");
        } finally {
            rw.close();
        }

        PlaybackProgressSync.DbSyncSummary summary = PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(context, dbFile);
        assertEquals(1, summary.getItemsRestoredInDb());

        SQLiteDatabase ro = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try {
            try (Cursor c2 = ro.rawQuery("SELECT PlaybackPositionTicks FROM UserData WHERE ItemId = 'EP_NEW_2'", null)) {
                assertTrue(c2.moveToFirst());
                assertEquals(TICKS_12_MIN, c2.getLong(0));
            }
            try (Cursor c3 = ro.rawQuery("SELECT PlaybackPositionTicks FROM UserData WHERE ItemId = 'EP_NEW_3'", null)) {
                assertEquals(0, c3.getCount());
            }
        } finally {
            ro.close();
        }
    }

    @Test
    public void testDifferentEditionsAndCutsDoNotCrossMatchAndPlainTitlesAvoidFalseEditionTags() {
        assertEquals("directors cut", PlaybackProgressSync.extractEditionTag("Blade Runner (1982) [Director's Cut]", null));
        assertEquals("theatrical", PlaybackProgressSync.extractEditionTag("Blade Runner (1982) [Theatrical Cut]", null));
        assertEquals("final cut", PlaybackProgressSync.extractEditionTag(null, "/movies/Blade Runner (1982) {edition-Final Cut}.mkv"));
        org.junit.Assert.assertNull(
                "Movie title containing word 'Uncut' must not be misclassified as edition tag",
                PlaybackProgressSync.extractEditionTag("Uncut Gems (2019)", "/movies/Uncut Gems (2019).mkv")
        );

        SQLiteDatabase rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) " +
                    "VALUES ('BR_DC', 'Blade Runner', '/movies/Blade Runner (1982) [Director''s Cut].mkv', 1982, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')");
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) " +
                    "VALUES ('BR_TC', 'Blade Runner', '/movies/Blade Runner (1982) [Theatrical Cut].mkv', 1982, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')");
            rw.execSQL("INSERT INTO BaseItemProviders (ItemId, ProviderId, ProviderValue) VALUES ('BR_DC', 'Tmdb', '78')");
            rw.execSQL("INSERT INTO BaseItemProviders (ItemId, ProviderId, ProviderValue) VALUES ('BR_TC', 'Tmdb', '78')");
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES ('BR_DC', ?, '78', 0, '2026-12-01T10:00:00Z', 0, ?, 0, NULL)",
                    new Object[]{USER_A_ID, TICKS_45_MIN});
        } finally {
            rw.close();
        }

        PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(context, dbFile);

        // Simulate rescan losing attached rows and re-adding Theatrical Cut + Director's Cut cleanly
        rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("DELETE FROM BaseItems WHERE Id IN ('BR_DC', 'BR_TC')");
            rw.execSQL("DELETE FROM UserData WHERE ItemId IN ('BR_DC', 'BR_TC')");
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) " +
                    "VALUES ('BR_DC_2', 'Blade Runner', '/movies/Blade Runner (1982) (Director''s Cut) 2160p.mkv', 1982, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')");
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) " +
                    "VALUES ('BR_TC_2', 'Blade Runner', '/movies/Blade Runner (1982) [Theatrical Cut].mkv', 1982, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')");
            rw.execSQL("INSERT INTO BaseItemProviders (ItemId, ProviderId, ProviderValue) VALUES ('BR_DC_2', 'Tmdb', '78')");
            rw.execSQL("INSERT INTO BaseItemProviders (ItemId, ProviderId, ProviderValue) VALUES ('BR_TC_2', 'Tmdb', '78')");
        } finally {
            rw.close();
        }

        PlaybackProgressSync.DbSyncSummary restored = PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(context, dbFile);
        assertEquals(1, restored.getItemsRestoredInDb());

        SQLiteDatabase ro = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try {
            try (Cursor cDc = ro.rawQuery("SELECT PlaybackPositionTicks FROM UserData WHERE ItemId = 'BR_DC_2'", null)) {
                assertTrue(cDc.moveToFirst());
                assertEquals(TICKS_45_MIN, cDc.getLong(0));
            }
            try (Cursor cTc = ro.rawQuery("SELECT PlaybackPositionTicks FROM UserData WHERE ItemId = 'BR_TC_2'", null)) {
                assertEquals("Theatrical Cut must not inherit Director's Cut progress", 0, cTc.getCount());
            }
        } finally {
            ro.close();
        }
    }

    @Test
    public void testStaleOlderDetachedDataNeverOverwritesNewerValidLastPlayedProgress() {
        SQLiteDatabase rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) " +
                    "VALUES ('MV_NEW', 'Inception', '/movies/Inception (2010).mkv', 2010, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')");
            rw.execSQL("INSERT INTO BaseItemProviders (ItemId, ProviderId, ProviderValue) VALUES ('MV_NEW', 'Tmdb', '27205')");
            // Newer detached key exists with lower position (e.g., started a rewatch) at 2026-12-10
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES (?, ?, '27205', 1, '2026-12-10T12:00:00Z', 1, ?, 0, NULL)",
                    new Object[]{PlaybackProgressSync.PLACEHOLDER_ITEM_ID, USER_A_ID, TICKS_12_MIN});
            // Older live row with stale higher ticks from 2025-01-01 must NOT overwrite newer timestamp or reset LastPlayedDate
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES ('MV_NEW', ?, '27205', 0, '2025-01-01T08:00:00Z', 0, ?, 0, NULL)",
                    new Object[]{USER_A_ID, TICKS_45_MIN});
        } finally {
            rw.close();
        }

        PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(context, dbFile);

        SQLiteDatabase ro = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try {
            try (Cursor c = ro.rawQuery(
                    "SELECT PlaybackPositionTicks, LastPlayedDate FROM UserData WHERE ItemId = ? AND CustomDataKey = '27205'",
                    new String[]{PlaybackProgressSync.PLACEHOLDER_ITEM_ID})) {
                assertTrue(c.moveToFirst());
                assertEquals(TICKS_12_MIN, c.getLong(0));
                assertEquals("2026-12-10T12:00:00Z", c.getString(1));
            }
        } finally {
            ro.close();
        }
    }

    @Test
    public void testUnwatchedNewerLiveItemIsNeverAutoMarkedWatchedByStalePlaceholder() {
        SQLiteDatabase rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) " +
                    "VALUES ('F2-LIVE', 'Fall 2: Deadpoint', '/movies/Fall 2 (2026).mkv', 2026, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')");
            rw.execSQL("INSERT INTO BaseItemProviders (ItemId, ProviderId, ProviderValue) VALUES ('F2-LIVE', 'Tmdb', '1101412')");
            // Old PLACEHOLDER mistakenly marked Played=1 on 2026-12-21
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES (?, ?, '1101412', 0, '2026-12-21T18:31:27Z', 7, ?, 1, '2036-01-01 00:00:00')",
                    new Object[]{PlaybackProgressSync.PLACEHOLDER_ITEM_ID, USER_A_ID, TICKS_12_MIN});
            // User explicitly unmarked / restarted unwatched on 2026-12-22
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES ('F2-LIVE', ?, '1101412', 0, '2026-12-22T10:06:19Z', 5, 0, 0, NULL)",
                    new Object[]{USER_A_ID});
        } finally {
            rw.close();
        }

        PlaybackProgressSync.DbSyncSummary summary = PlaybackProgressSync.preserveAndRestorePlaybackInDbLocked(context, dbFile);
        assertEquals(0, summary.getItemsRestoredInDb());

        SQLiteDatabase ro = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try {
            try (Cursor live = ro.rawQuery("SELECT Played, PlaybackPositionTicks FROM UserData WHERE ItemId = 'F2-LIVE'", null)) {
                assertTrue(live.moveToFirst());
                assertEquals(0, live.getInt(0));
                assertEquals(0L, live.getLong(1));
            }
            try (Cursor ph = ro.rawQuery(
                    "SELECT Played, PlaybackPositionTicks FROM UserData WHERE ItemId = ? AND CustomDataKey = '1101412'",
                    new String[]{PlaybackProgressSync.PLACEHOLDER_ITEM_ID})) {
                assertTrue(ph.moveToFirst());
                assertEquals("Newer unwatched live state must clear stale sticky Played=1", 0, ph.getInt(0));
                assertEquals(0L, ph.getLong(1));
            }
        } finally {
            ro.close();
        }
    }

    @Test
    public void testCrashSnapshotRestoresInterruptedPositionAcrossKillWithoutMarkingWatched() {
        long duration = 100_000_000_000L; // ~166 min
        SQLiteDatabase rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("INSERT INTO BaseItems (Id, Name, Path, ProductionYear, IsFolder, IsMovie, Type) " +
                    "VALUES ('43B27604-E31A-1C5F-23C1-346144A33874', 'O M Operation Mole', '/movies/Mole.mkv', 2026, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')");
            rw.execSQL("INSERT INTO UserData (ItemId, UserId, CustomDataKey, IsFavorite, LastPlayedDate, PlayCount, PlaybackPositionTicks, Played, RetentionDate) " +
                            "VALUES ('43B27604-E31A-1C5F-23C1-346144A33874', ?, '43b27604-e31a-1c5f-23c1-346144a33874', 0, '2026-12-22T11:00:00Z', 1, 0, 0, NULL)",
                    new Object[]{USER_A_ID});
        } finally {
            rw.close();
        }

        // REST API sends lowercase dashless UUIDs while jellyfin.db stores uppercase dashed UUIDs.
        PlaybackProgressSync.recordActivePlaybackSnapshots(
                context,
                java.util.Arrays.asList(
                        new PlaybackProgressSync.CrashPlaybackSnapshot(
                                "43b27604e31a1c5f23c1346144a33874",
                                USER_A_ID.replace("-", "").toLowerCase(),
                                TICKS_45_MIN,
                                duration,
                                System.currentTimeMillis()
                        ),
                        // Near-end (>=90%) snapshot must be ignored so nothing gets falsely saved/watched.
                        new PlaybackProgressSync.CrashPlaybackSnapshot(
                                "NEAREND111",
                                USER_A_ID.replace("-", "").toLowerCase(),
                                (long) (duration * 0.95),
                                duration,
                                System.currentTimeMillis()
                        )
                )
        );
        assertTrue(PlaybackProgressSync.hasCrashPlaybackSnapshot(context));

        // Simulate a failed transaction, then an idle poll before the next launch.
        rw = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            rw.execSQL("CREATE TRIGGER fail_resume BEFORE UPDATE ON UserData " +
                    "BEGIN SELECT RAISE(ABORT, 'write failed'); END");
            assertEquals(0, PlaybackProgressSync.restoreCrashSnapshotsIntoDbLocked(context, dbFile));
            PlaybackProgressSync.recordActivePlaybackSnapshots(context, java.util.Collections.emptyList());
            assertTrue(PlaybackProgressSync.hasCrashPlaybackSnapshot(context));
            rw.execSQL("DROP TRIGGER fail_resume");
        } finally {
            rw.close();
        }

        int restored = PlaybackProgressSync.restoreCrashSnapshotsIntoDbLocked(context, dbFile);
        assertEquals(1, restored);
        assertFalse(PlaybackProgressSync.hasCrashPlaybackSnapshot(context));

        SQLiteDatabase ro = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try (Cursor c = ro.rawQuery("SELECT PlaybackPositionTicks, Played FROM UserData WHERE ItemId = '43B27604-E31A-1C5F-23C1-346144A33874'", null)) {
            assertTrue(c.moveToFirst());
            assertEquals(TICKS_45_MIN, c.getLong(0));
            assertEquals(0, c.getInt(1));
        } finally {
            ro.close();
        }
    }

    private int countDbFiles(File dir) {
        int count = 0;
        File[] list = dir.listFiles();
        if (list == null) return 0;
        for (File f : list) {
            if (f.isDirectory()) {
                count += countDbFiles(f);
            } else if (f.getName().endsWith(".db") || f.getName().endsWith(".sqlite")) {
                count++;
            }
        }
        return count;
    }
}
