package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import com.fishbowl.app.jellyfin.JellyfinApiClient;
import com.fishbowl.app.jellyfin.QuickConnectHelper;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class QuickConnectTest {

    private Context context;
    private LocalHttpServer server;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences(JellyfinApiClient.PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .clear()
                .putString("api_token", "test-token-123")
                .putString("last_user_id", "user-admin-1")
                .putString("last_username", "suz")
                .commit();
        JellyfinApiClient.setBypassProcessGuardForTesting(true);
    }

    @After
    public void tearDown() throws IOException {
        if (server != null) {
            server.close();
            server = null;
        }
        JellyfinApiClient.resetForTesting();
    }

    private void startServer(LocalHttpServer.Handler handler) throws IOException {
        server = new LocalHttpServer(handler);
        JellyfinApiClient.setBaseUrlForTesting("http://127.0.0.1:" + server.getPort());
    }

    @Test
    public void normalizeAndValidate_acceptsNumericAndAlphanumeric_rejectsUrlsAndSymbols() {
        assertEquals("754588", QuickConnectHelper.normalizeCode(" 754 588 "));
        assertEquals("AB12CD", QuickConnectHelper.normalizeCode("ab-12 cd"));
        assertTrue(QuickConnectHelper.validateCode("754 588").getValid());
        assertTrue(QuickConnectHelper.validateCode("12345678").getValid());
        assertTrue(QuickConnectHelper.validateCode("a1b2").getValid());
        assertFalse(QuickConnectHelper.validateCode("").getValid());
        assertFalse(QuickConnectHelper.validateCode("   ").getValid());
        assertFalse(QuickConnectHelper.validateCode("https://example.com/?code=123456").getValid());
        assertFalse(QuickConnectHelper.validateCode("123#456").getValid());
    }

    @Test
    public void authorizeQuickConnect_sendsExpectedQueryAndAuthHeaders_returnsTrue() throws IOException {
        AtomicReference<String> methodRef = new AtomicReference<>();
        AtomicReference<String> targetRef = new AtomicReference<>();
        AtomicReference<String> tokenHeaderRef = new AtomicReference<>();
        AtomicReference<String> authHeaderRef = new AtomicReference<>();

        startServer((method, target, headers) -> {
            methodRef.set(method);
            targetRef.set(target);
            tokenHeaderRef.set(headers.get("x-emby-token"));
            authHeaderRef.set(headers.get("authorization"));
            return LocalHttpServer.Response.json(200, "true");
        });

        JellyfinApiClient.ApiResult<Boolean> res =
                JellyfinApiClient.authorizeQuickConnect(context, " 754 588 ", "user-admin-1");

        assertTrue(res.getSuccess());
        assertEquals(Boolean.TRUE, res.getData());
        assertEquals("POST", methodRef.get());
        assertEquals("/QuickConnect/Authorize?code=754588&userId=user-admin-1", targetRef.get());
        assertEquals("test-token-123", tokenHeaderRef.get());
        assertNotNull(authHeaderRef.get());
        assertTrue(authHeaderRef.get().contains("Token=\"test-token-123\""));
    }

    @Test
    public void authorizeQuickConnect_handlesFalseBodyAndEnabledFlag() throws IOException {
        startServer((method, target, headers) -> {
            if (target.startsWith("/QuickConnect/Enabled")) {
                return LocalHttpServer.Response.json(200, "false");
            }
            return LocalHttpServer.Response.json(200, "false");
        });

        JellyfinApiClient.ApiResult<Boolean> enabledRes = JellyfinApiClient.isQuickConnectEnabled(context);
        assertTrue(enabledRes.getSuccess());
        assertEquals(Boolean.FALSE, enabledRes.getData());

        JellyfinApiClient.ApiResult<Boolean> authRes = JellyfinApiClient.authorizeQuickConnect(context, "000000", "user-admin-1");
        assertTrue(authRes.getSuccess());
        assertEquals(Boolean.FALSE, authRes.getData());

        QuickConnectHelper.Outcome outcome = QuickConnectHelper.classifyFailure(200, "", authRes.getAuthStatus());
        assertEquals(QuickConnectHelper.State.INVALID_CODE, outcome.getState());
    }

    @Test
    public void authorizeQuickConnect_handlesUnauthorizedWithoutCrashing() throws IOException {
        AtomicInteger calls = new AtomicInteger();
        startServer((method, target, headers) -> {
            calls.incrementAndGet();
            return LocalHttpServer.Response.json(401, "{\"title\":\"Unauthorized\"}");
        });

        JellyfinApiClient.ApiResult<Boolean> res = JellyfinApiClient.authorizeQuickConnect(context, "123456", "user-admin-1");
        assertFalse(res.getSuccess());
        assertEquals(401, res.getStatusCode());
        assertEquals(JellyfinApiClient.AuthStatus.AUTH_REQUIRED, res.getAuthStatus());
        QuickConnectHelper.Outcome outcome =
                QuickConnectHelper.classifyFailure(res.getStatusCode(), res.getErrorMessage(), res.getAuthStatus());
        assertEquals(QuickConnectHelper.State.UNAUTHORIZED, outcome.getState());
        assertTrue(calls.get() >= 1);
    }

    @Test
    public void classifyFailure_distinguishesErrorsAccurately() {
        assertEquals(
                QuickConnectHelper.State.EXPIRED_CODE,
                QuickConnectHelper.classifyFailure(400, "Quick connect code expired", JellyfinApiClient.AuthStatus.FAILED).getState()
        );
        assertEquals(
                QuickConnectHelper.State.ALREADY_AUTHORIZED,
                QuickConnectHelper.classifyFailure(400, "Code already authorized", JellyfinApiClient.AuthStatus.FAILED).getState()
        );
        assertEquals(
                QuickConnectHelper.State.INVALID_CODE,
                QuickConnectHelper.classifyFailure(404, "Unknown quick connect code", JellyfinApiClient.AuthStatus.FAILED).getState()
        );
        assertEquals(
                QuickConnectHelper.State.DISABLED,
                QuickConnectHelper.classifyFailure(400, "Quick connect is disabled", JellyfinApiClient.AuthStatus.FAILED).getState()
        );
        assertEquals(
                QuickConnectHelper.State.UNAUTHORIZED,
                QuickConnectHelper.classifyFailure(403, "Unknown user id.", JellyfinApiClient.AuthStatus.FAILED).getState()
        );
        assertEquals(
                QuickConnectHelper.State.NETWORK_ERROR,
                QuickConnectHelper.classifyFailure(503, "Server starting", JellyfinApiClient.AuthStatus.FAILED).getState()
        );
        assertEquals(
                QuickConnectHelper.State.TIMEOUT,
                QuickConnectHelper.classifyFailure(408, "Read timed out", JellyfinApiClient.AuthStatus.FAILED).getState()
        );
    }

    @Test
    public void authorizeQuickConnect_whenServerStopped_returnsNetworkError() throws IOException {
        startServer((method, target, headers) -> LocalHttpServer.Response.json(200, "true"));
        server.close();
        server = null;

        JellyfinApiClient.ApiResult<Boolean> res =
                JellyfinApiClient.authorizeQuickConnect(context, "123456", "user-admin-1");
        assertFalse(res.getSuccess());
        assertEquals(
                QuickConnectHelper.State.NETWORK_ERROR,
                QuickConnectHelper.classifyFailure(res.getStatusCode(), res.getErrorMessage(), res.getAuthStatus()).getState()
        );
    }

    @Test
    public void findNewlyConnectedSession_ignoresHostAndOldSessions_detectsNewClient() {
        JellyfinApiClient.SessionInfo host = new JellyfinApiClient.SessionInfo(
                "s-host",
                JellyfinApiClient.FISHBOWL_DEVICE_ID,
                "Android",
                "Fishbowl"
        );
        JellyfinApiClient.SessionInfo existingTv = new JellyfinApiClient.SessionInfo(
                "s-old-tv",
                "old-tv-device",
                "Old TV",
                "Jellyfin for Tizen",
                "1.0",
                "user-admin-1",
                "suz",
                "192.168.1.5",
                true,
                "2026-12-21T06:00:00Z",
                1000L
        );
        JellyfinApiClient.SessionInfo newTv = new JellyfinApiClient.SessionInfo(
                "s-new-tv",
                "new-tv-device",
                "Living Room TV",
                "Jellyfin for Android TV",
                "0.18",
                "user-admin-1",
                "suz",
                "192.168.1.12",
                true,
                "2026-12-21T06:50:00Z",
                5000L
        );

        List<JellyfinApiClient.SessionInfo> before = Arrays.asList(host, existingTv);
        assertNull(QuickConnectHelper.findNewlyConnectedSession(before, before, 4000L));
        assertNull(QuickConnectHelper.findNewlyConnectedSession(Collections.emptyList(), Collections.singletonList(host), 4000L));

        JellyfinApiClient.SessionInfo found =
                QuickConnectHelper.findNewlyConnectedSession(before, Arrays.asList(host, existingTv, newTv), 4000L);
        assertNotNull(found);
        assertEquals("s-new-tv", found.getId());
        assertEquals("Living Room TV", found.getDeviceName());
    }

    private static final class LocalHttpServer implements Closeable {
        interface Handler {
            Response handle(String method, String target, Map<String, String> headers);
        }

        static final class Response {
            final int statusCode;
            final byte[] body;

            Response(int statusCode, byte[] body) {
                this.statusCode = statusCode;
                this.body = body;
            }

            static Response json(int code, String body) {
                return new Response(code, body.getBytes(StandardCharsets.UTF_8));
            }
        }

        private final ServerSocket socket;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private volatile boolean closed = false;

        LocalHttpServer(Handler handler) throws IOException {
            socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(() -> {
                while (!closed && !socket.isClosed()) {
                    try {
                        Socket client = socket.accept();
                        pool.execute(() -> serve(client, handler));
                    } catch (IOException ignored) {
                        if (closed) break;
                    }
                }
            }, "qc-test-http");
            t.setDaemon(true);
            t.start();
        }

        int getPort() {
            return socket.getLocalPort();
        }

        private void serve(Socket client, Handler handler) {
            try (Socket s = client) {
                BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                String requestLine = readLine(in);
                if (requestLine == null || requestLine.isEmpty()) return;
                String[] parts = requestLine.split(" ");
                String method = parts.length > 0 ? parts[0] : "GET";
                String target = parts.length > 1 ? parts[1] : "/";

                Map<String, String> headers = new LinkedHashMap<>();
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        headers.put(
                                line.substring(0, colon).trim().toLowerCase(Locale.US),
                                line.substring(colon + 1).trim()
                        );
                    }
                }

                Response resp = handler.handle(method, target, headers);
                OutputStream out = s.getOutputStream();
                String hdr = "HTTP/1.1 " + resp.statusCode + " OK\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: " + resp.body.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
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
            socket.close();
            pool.shutdownNow();
        }
    }
}
