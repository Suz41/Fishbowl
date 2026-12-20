package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;

import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.jellyfin.JellyfinApiClient;
import com.fishbowl.app.jellyfin.JellyfinLibrarySync;

import org.json.JSONArray;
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
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unit tests for Phase 3:
 * - Offline ApiKeys provisioning & idempotency in jellyfin.db
 * - Authenticated HTTP headers, 401 token refresh, and AUTH_REQUIRED surface
 * - Quick Scan diffing + targeted /Library/Media/Updated notifications + stale DB checks
 * - Full Scan offline-drive abort guard and /ScheduledTasks progress polling
 * - .strm recognition in MediaStorageManager and symlink safety
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class JellyfinApiAndLibrarySyncTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private Application context;
    private File testFilesDir;
    private File testMediaRoot;
    private MiniHttpServer mockServer;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        testFilesDir = tempFolder.newFolder("app_files");
        testMediaRoot = tempFolder.newFolder("fishbowl_media");

        AppPaths.setFilesDirForTesting(testFilesDir);
        MediaStorageManager.resetForTesting();
        JellyfinApiClient.resetForTesting();
        JellyfinLibrarySync.resetForTesting();
        File testDbFile = new File(testFilesDir, "home/.local/share/jellyfin/data/jellyfin.db");
        JellyfinApiClient.setDbFileForTesting(testDbFile);
        JellyfinApiClient.setBypassProcessGuardForTesting(true);
        JellyfinApiClient.clearCachedToken(context);
        JellyfinLibrarySync.setJellyfinDataDirForTesting(new File(testFilesDir, "home/.local/share/jellyfin"));
        JellyfinLibrarySync.setAllowLocalNonStorageRootsForTesting(true);

        context.getSharedPreferences(JellyfinApiClient.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit();
        context.getSharedPreferences("fishbowl_library_sync_cache", Context.MODE_PRIVATE).edit().clear().commit();
        context.getSharedPreferences("fishbowl_storage", Context.MODE_PRIVATE)
                .edit()
                .putString("media_root", testMediaRoot.getAbsolutePath())
                .commit();

        new File(testMediaRoot, MediaStorageManager.SUB_MOVIES).mkdirs();
        new File(testMediaRoot, MediaStorageManager.SUB_TV).mkdirs();

        JellyfinLibrarySync.setPollIntervalMs(25L);
        JellyfinLibrarySync.setMaxPollDurationMs(5000L);
        JellyfinLibrarySync.setIdleConfirmationPolls(2);
    }

    @After
    public void tearDown() throws Exception {
        if (mockServer != null) {
            mockServer.close();
            mockServer = null;
        }
        JellyfinApiClient.resetForTesting();
        JellyfinLibrarySync.resetForTesting();
        MediaStorageManager.resetForTesting();
        AppPaths.resetForTesting();
    }

    private File createJellyfinDbWithApiKeys(boolean includeBaseItems) {
        File dbFile = AppPaths.INSTANCE.getJellyfinDbFile();
        dbFile.getParentFile().mkdirs();
        SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(dbFile, null);
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS ApiKeys (" +
                    "Id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "DateCreated TEXT NOT NULL, " +
                    "DateLastActivity TEXT NOT NULL, " +
                    "Name TEXT NOT NULL, " +
                    "AccessToken TEXT NOT NULL)");
            if (includeBaseItems) {
                db.execSQL("CREATE TABLE IF NOT EXISTS BaseItems (" +
                        "Id TEXT PRIMARY KEY, " +
                        "Name TEXT, " +
                        "Path TEXT, " +
                        "IsFolder INTEGER NOT NULL DEFAULT 0, " +
                        "IsMovie INTEGER NOT NULL DEFAULT 0, " +
                        "Type TEXT)");
            }
        } finally {
            db.close();
        }
        return dbFile;
    }

    @Test
    public void testLocalApiKeyProvisioningAndIdempotency() {
        File dbFile = createJellyfinDbWithApiKeys(false);

        String token1 = JellyfinApiClient.ensureLocalApiKeyInDb(dbFile, context);
        assertNotNull(token1);
        assertEquals(32, token1.length());
        assertEquals(token1, JellyfinApiClient.getCachedToken(context));

        String token2 = JellyfinApiClient.ensureLocalApiKeyInDb(dbFile, context);
        assertEquals(token1, token2);

        SQLiteDatabase ro = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try (android.database.Cursor c = ro.rawQuery("SELECT Name, DateCreated, AccessToken FROM ApiKeys", null)) {
            assertEquals(1, c.getCount());
            assertTrue(c.moveToFirst());
            assertEquals(JellyfinApiClient.FISHBOWL_API_KEY_NAME, c.getString(0));
            assertTrue(c.getString(1).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{7}"));
            assertEquals(token1, c.getString(2));
        } finally {
            ro.close();
        }
    }

    @Test
    public void testQuickScanDiffingStaleDbAndAuthenticatedHeader() throws Exception {
        File dbFile = createJellyfinDbWithApiKeys(true);
        String validToken = JellyfinApiClient.ensureLocalApiKeyInDb(dbFile, context);
        assertNotNull(validToken);

        File moviesDir = new File(testMediaRoot, MediaStorageManager.SUB_MOVIES);
        File movieA = new File(moviesDir, "Inception (2010)/Inception (2010).mkv");
        File streamB = new File(moviesDir, "Streamed/Trailer.strm");
        movieA.getParentFile().mkdirs();
        streamB.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(movieA)) {
            fos.write("VIDEO_BYTES".getBytes(StandardCharsets.UTF_8));
        }
        try (FileOutputStream fos = new FileOutputStream(streamB)) {
            fos.write("http://127.0.0.1:9000/stream".getBytes(StandardCharsets.UTF_8));
        }

        File staleMoviePath = new File(moviesDir, "Deleted Movie (2001)/Deleted Movie (2001).mkv");
        SQLiteDatabase db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            db.execSQL("INSERT INTO BaseItems (Id, Name, Path, IsFolder, IsMovie, Type) VALUES (?, ?, ?, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')",
                    new Object[]{"1111", "Inception", movieA.getAbsolutePath()});
            db.execSQL("INSERT INTO BaseItems (Id, Name, Path, IsFolder, IsMovie, Type) VALUES (?, ?, ?, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')",
                    new Object[]{"2222", "Deleted Movie", staleMoviePath.getAbsolutePath()});
        } finally {
            db.close();
        }

        final List<JSONArray> receivedBatches = new CopyOnWriteArrayList<>();
        final AtomicInteger unauthorizedCount = new AtomicInteger(0);

        mockServer = new MiniHttpServer((method, path, headers, body) -> {
            if ("/System/Info/Public".equals(path)) {
                return MiniHttpServer.Response.json(200, "{\"ServerName\":\"TestJF\"}");
            }
            if ("/Library/Media/Updated".equals(path)) {
                String tokenHeader = headers.get("x-emby-token");
                String authHeader = headers.get("authorization");
                if (!validToken.equals(tokenHeader) || authHeader == null || !authHeader.contains("MediaBrowser Client=\"Fishbowl\"")) {
                    unauthorizedCount.incrementAndGet();
                    return MiniHttpServer.Response.empty(401);
                }
                try {
                    JSONObject json = new JSONObject(body);
                    receivedBatches.add(json.optJSONArray("Updates"));
                } catch (Exception ignored) {}
                return MiniHttpServer.Response.empty(204);
            }
            return MiniHttpServer.Response.empty(404);
        });
        JellyfinApiClient.setBaseUrlForTesting("http://127.0.0.1:" + mockServer.getPort());

        // Plant a stale cached token first to verify 401 -> DB key recovery!
        context.getSharedPreferences(JellyfinApiClient.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString("api_token", "stale-expired-token").commit();

        JellyfinLibrarySync.ScanReport scan1 = JellyfinLibrarySync.runQuickScan(context);
        assertTrue("Expected quick scan to recover after 401: " + scan1.getErrors(), scan1.getSuccess());
        assertEquals(1, unauthorizedCount.get());
        assertEquals(JellyfinLibrarySync.ScanState.COMPLETED, scan1.getState());
        assertEquals(2, scan1.getMediaFileCount());
        assertEquals(2, scan1.getNewItems());
        assertEquals(1, scan1.getMissingFilesInDb());
        assertEquals(staleMoviePath.getAbsolutePath(), scan1.getStaleDbSamplePaths().get(0));
        assertFalse(receivedBatches.isEmpty());

        // Second quick scan with no disk changes dispatches zero updates.
        receivedBatches.clear();
        JellyfinLibrarySync.ScanReport scan2 = JellyfinLibrarySync.runQuickScan(context);
        assertTrue(scan2.getSuccess());
        assertEquals(0, scan2.getNewItems());
        assertEquals(0, scan2.getUpdatedItems());
        assertEquals(0, scan2.getRemovedPaths());
        assertTrue(receivedBatches.isEmpty());

        // Add Movie B and delete Movie A -> expects Created + Deleted notifications.
        File movieB = new File(moviesDir, "Dune (2021)/Dune (2021).mp4");
        movieB.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(movieB)) {
            fos.write("DUNE".getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(movieA.delete());

        JellyfinLibrarySync.ScanReport scan3 = JellyfinLibrarySync.runQuickScan(context);
        assertTrue(scan3.getSuccess());
        assertEquals(1, scan3.getNewItems());
        assertEquals(1, scan3.getRemovedPaths());
        assertEquals(1, receivedBatches.size());
        JSONArray batch = receivedBatches.get(0);
        assertEquals(2, batch.length());
    }

    @Test
    public void testFullScanAbortsOnOfflineMblinkAndPollsScheduledTasksWhenAllowed() throws Exception {
        File dbFile = createJellyfinDbWithApiKeys(false);
        String token = JellyfinApiClient.ensureLocalApiKeyInDb(dbFile, context);
        assertNotNull(token);

        File mblinkFile = new File(AppPaths.INSTANCE.getJellyfinDataDir(), "root/default/USB Movies/usb.mblink");
        mblinkFile.getParentFile().mkdirs();
        String offlineUsbPath = "/storage/DEAD-BEEF/Movies";
        try (FileOutputStream fos = new FileOutputStream(mblinkFile)) {
            fos.write(offlineUsbPath.getBytes(StandardCharsets.UTF_8));
        }

        final AtomicInteger refreshCallCount = new AtomicInteger(0);
        final AtomicInteger taskPollCount = new AtomicInteger(0);

        mockServer = new MiniHttpServer((method, path, headers, body) -> {
            if ("/System/Info/Public".equals(path)) {
                return MiniHttpServer.Response.json(200, "{\"ServerName\":\"TestJF\"}");
            }
            if ("/Library/VirtualFolders".equals(path)) {
                return MiniHttpServer.Response.json(200, "[]");
            }
            if ("/Library/Refresh".equals(path)) {
                if (!token.equals(headers.get("x-emby-token"))) {
                    return MiniHttpServer.Response.empty(401);
                }
                refreshCallCount.incrementAndGet();
                return MiniHttpServer.Response.empty(204);
            }
            if ("/ScheduledTasks".equals(path)) {
                int n = taskPollCount.incrementAndGet();
                String json;
                if (n == 1) {
                    json = "[{\"Id\":\"t1\",\"Key\":\"RefreshLibrary\",\"Name\":\"Scan Media Library\",\"State\":\"Running\",\"CurrentProgressPercentage\":32.5}]";
                } else if (n == 2) {
                    json = "[{\"Id\":\"t1\",\"Key\":\"RefreshLibrary\",\"Name\":\"Scan Media Library\",\"State\":\"Running\",\"CurrentProgressPercentage\":78.0}]";
                } else {
                    json = "[{\"Id\":\"t1\",\"Key\":\"RefreshLibrary\",\"Name\":\"Scan Media Library\",\"State\":\"Idle\",\"CurrentProgressPercentage\":null,\"LastExecutionResult\":{\"Status\":\"Completed\"}}]";
                }
                return MiniHttpServer.Response.json(200, json);
            }
            return MiniHttpServer.Response.empty(404);
        });
        JellyfinApiClient.setBaseUrlForTesting("http://127.0.0.1:" + mockServer.getPort());

        // Safe Full Scan must refuse to hit /Library/Refresh while offline drive exists!
        JellyfinLibrarySync.ScanReport blocked = JellyfinLibrarySync.runFullScan(context, null, false);
        assertFalse(blocked.getSuccess());
        assertEquals(JellyfinLibrarySync.ScanState.BLOCKED_OFFLINE_STORAGE, blocked.getState());
        assertEquals(0, refreshCallCount.get());
        assertTrue(blocked.getOfflineDrives().contains(offlineUsbPath));

        // Explicit user override proceeds and streams progress updates to completion.
        List<Integer> reportedPercents = Collections.synchronizedList(new ArrayList<>());
        JellyfinLibrarySync.ScanReport allowed = JellyfinLibrarySync.runFullScan(
                context,
                progress -> reportedPercents.add(progress.getProgressPercent()),
                true
        );
        assertTrue(allowed.getSuccess());
        assertEquals(JellyfinLibrarySync.ScanState.COMPLETED, allowed.getState());
        assertEquals(1, refreshCallCount.get());
        assertTrue(reportedPercents.contains(33));
        assertTrue(reportedPercents.contains(78));
        assertTrue(reportedPercents.contains(100));
    }

    @Test
    public void testStrmProtectionAndSymlinkSafeMediaDetection() throws Exception {
        assertTrue(MediaStorageManager.MEDIA_VIDEO_EXTENSIONS.contains(".strm"));

        File strmFolder = tempFolder.newFolder("strm_movie");
        File strmFile = new File(strmFolder, "Cloud Movie (2024).strm");
        try (FileOutputStream fos = new FileOutputStream(strmFile)) {
            fos.write("http://example.com/movie.mkv".getBytes(StandardCharsets.UTF_8));
        }

        assertTrue(MediaStorageManager.containsMediaFile(strmFolder, false));
        assertTrue(MediaStorageManager.dirContainsMediaFiles(strmFolder));

        File outsideTarget = tempFolder.newFolder("outside_secret");
        File outsideVideo = new File(outsideTarget, "secret.mkv");
        try (FileOutputStream fos = new FileOutputStream(outsideVideo)) {
            fos.write("DATA".getBytes(StandardCharsets.UTF_8));
        }

        File cleanDirWithLinkOnly = tempFolder.newFolder("link_only_dir");
        File symLink = new File(cleanDirWithLinkOnly, "link_out");
        boolean createdLink = false;
        try {
            Files.createSymbolicLink(symLink.toPath(), outsideTarget.toPath());
            createdLink = true;
        } catch (Throwable ignored) {}

        if (createdLink) {
            assertFalse("dirContainsMediaFiles must skip symlink targets",
                    MediaStorageManager.dirContainsMediaFiles(cleanDirWithLinkOnly));
        }
    }

    @Test
    public void testFullScanReturnsAuthRequiredWhenNoCredentialsWork() throws Exception {
        mockServer = new MiniHttpServer((method, path, headers, body) -> {
            if ("/System/Info/Public".equals(path)) {
                return MiniHttpServer.Response.json(200, "{\"ServerName\":\"TestJF\"}");
            }
            return MiniHttpServer.Response.empty(401);
        });
        JellyfinApiClient.setBaseUrlForTesting("http://127.0.0.1:" + mockServer.getPort());

        JellyfinLibrarySync.ScanReport report = JellyfinLibrarySync.runFullScan(context, null, true);
        assertFalse(report.getSuccess());
        assertEquals(JellyfinLibrarySync.ScanState.AUTH_REQUIRED, report.getState());
        assertEquals(JellyfinApiClient.AuthStatus.AUTH_REQUIRED, report.getAuthStatus());
    }

    @Test
    public void testNestedSafRelativeSubpathResolution() {
        assertEquals("", StorageDriveHelper.computeNestedSafRelativePath("Movies", "Movies"));
        assertEquals("", StorageDriveHelper.computeNestedSafRelativePath("Movies", "movies"));
        assertEquals("Inception (2010)", StorageDriveHelper.computeNestedSafRelativePath("Movies", "Movies/Inception (2010)"));
        assertEquals("Action/Inception (2010)", StorageDriveHelper.computeNestedSafRelativePath("/Movies/", "/Movies/Action/Inception (2010)/"));
        assertEquals("Movies/Inception", StorageDriveHelper.computeNestedSafRelativePath("", "Movies/Inception"));
        org.junit.Assert.assertNull(StorageDriveHelper.computeNestedSafRelativePath("Mov", "Movies/Inception"));
        org.junit.Assert.assertNull(StorageDriveHelper.computeNestedSafRelativePath("TV", "Movies/Inception"));
    }

    @Test
    public void testQuickScanIgnoresQuarantineAndReconcilesMissingDbPaths() throws Exception {
        File dbFile = createJellyfinDbWithApiKeys(true);
        String validToken = JellyfinApiClient.ensureLocalApiKeyInDb(dbFile, context);
        assertNotNull(validToken);

        File moviesDir = new File(testMediaRoot, MediaStorageManager.SUB_MOVIES);
        File activeFolder = new File(moviesDir, "Valid Movie (2024)");
        assertTrue(activeFolder.mkdirs());
        assertTrue(new File(activeFolder, "Valid Movie (2024).mkv").createNewFile());

        // Orphaned files moved inside .quarantine must never be counted or synced.
        File quarantineFolder = new File(testMediaRoot, MediaStorageManager.QUARANTINE_DIR_NAME + "/17000_Trash");
        assertTrue(quarantineFolder.mkdirs());
        assertTrue(new File(quarantineFolder, "Quarantined (2020).mkv").createNewFile());

        // DB still holds a deleted movie path that predated Fishbowl's snapshot.
        File staleDeletedMovie = new File(moviesDir, "Deleted Movie (2021)/Deleted Movie (2021).mkv");
        SQLiteDatabase db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            db.execSQL("INSERT INTO BaseItems (Id, Name, Path, IsFolder, IsMovie, Type) VALUES ('deleted-item-1', 'Deleted Movie', ?, 0, 1, 'MediaBrowser.Controller.Entities.Movies.Movie')",
                    new Object[]{staleDeletedMovie.getAbsolutePath()});
        } finally {
            db.close();
        }

        List<String> updatePayloads = Collections.synchronizedList(new ArrayList<>());
        mockServer = new MiniHttpServer((method, path, headers, body) -> {
            if ("/System/Info/Public".equals(path)) {
                return MiniHttpServer.Response.json(200, "{\"ServerName\":\"TestJF\"}");
            }
            if ("/Library/Media/Updated".equals(path)) {
                if (!validToken.equals(headers.get("x-emby-token"))) {
                    return MiniHttpServer.Response.empty(401);
                }
                updatePayloads.add(body);
                return MiniHttpServer.Response.empty(204);
            }
            return MiniHttpServer.Response.json(200, "[]");
        });
        JellyfinApiClient.setBaseUrlForTesting("http://127.0.0.1:" + mockServer.getPort());

        JellyfinLibrarySync.ScanReport report = JellyfinLibrarySync.runQuickScan(context, null, null);
        assertTrue("Expected quick scan success: " + report.getErrors(), report.getSuccess());
        assertEquals(1, report.getMediaFileCount());
        assertEquals(1, report.getNewItems());
        assertEquals("Deleted DB path missing on disk must trigger Deleted update", 1, report.getRemovedPaths());
        assertEquals(1, report.getMissingFilesInDb());

        String joined = String.join("\n", updatePayloads);
        assertTrue(joined.contains("Valid Movie (2024).mkv"));
        assertTrue(joined.contains("Deleted Movie (2021).mkv"));
        assertTrue(joined.contains("\"UpdateType\":\"Deleted\""));
        assertFalse(joined.contains(".quarantine"));
    }

    /**
     * Lightweight HTTP/1.1 stub built purely on java.net.ServerSocket so Android unit test
     * bootclasspath restrictions never hide com.sun.net.httpserver.
     */
    static final class MiniHttpServer implements Closeable {
        interface Handler {
            Response handle(String method, String path, Map<String, String> headers, String body);
        }

        static final class Response {
            final int statusCode;
            final byte[] body;
            final String contentType;

            private Response(int statusCode, byte[] body, String contentType) {
                this.statusCode = statusCode;
                this.body = body;
                this.contentType = contentType;
            }

            static Response json(int statusCode, String json) {
                return new Response(statusCode, json.getBytes(StandardCharsets.UTF_8), "application/json");
            }

            static Response empty(int statusCode) {
                return new Response(statusCode, new byte[0], "text/plain");
            }
        }

        private final ServerSocket serverSocket;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private volatile boolean closed = false;

        MiniHttpServer(Handler handler) throws IOException {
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
            }, "mini-http-accept");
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

                Response resp = handler.handle(method, path, headers, body);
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
