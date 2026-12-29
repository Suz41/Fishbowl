package com.fishbowl.app;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.lang.ref.WeakReference;
import java.net.InetAddress;

/**
 * Hardened embedded Jellyfin Web UI Activity.
 */
public final class JellyfinWebActivity extends AppCompatActivity implements JellyfinController.Listener {
    private static final String TAG = "JellyfinWebActivity";

    public static final String EXTRA_URL = "extra_url";
    public static final String EXTRA_TITLE = "extra_title";
    public static final String EXTRA_SERVICE_ID = "extra_service_id";

    private WebView web;
    private FrameLayout rootLayout;
    private LinearLayout container;
    private View headerBar;
    private View loadingView;
    private int lastInsetLeft;
    private int lastInsetTop;
    private int lastInsetRight;
    private int lastInsetBottom;
    private TextView loadingText;
    private ProgressBar loadingBar;
    private LinearLayout loadingActionBox;
    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private JellyfinController controller;
    private boolean loaded = false;
    private String customUrl = null;
    private String customTitle = null;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile boolean isDestroyed = false;

    private static final int COLOR_BG = Color.BLACK;
    private static final int COLOR_SURFACE = Color.BLACK;
    private static final int COLOR_BORDER = Color.argb(20, 255, 255, 255);
    private static final int COLOR_TEXT_PRIMARY = Color.parseColor("#F8FAFC");
    private static final int COLOR_TEXT_MUTED = Color.parseColor("#8A9198");
    private static final int COLOR_ACCENT = Color.parseColor("#10B981");

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        customUrl = intent != null ? intent.getStringExtra(EXTRA_URL) : null;
        customTitle = intent != null ? intent.getStringExtra(EXTRA_TITLE) : null;
        if (customUrl != null && !customUrl.isEmpty()) {
            loaded = false;
            connectToCustomService();
        }
    }

    @SuppressLint("SetJavaScriptEnabled") 
    @Override 
    public void onCreate(Bundle state) {
        super.onCreate(state);
        if (getSupportActionBar() != null) {
            getSupportActionBar().hide();
        }
        controller = JellyfinController.getInstance();

        customUrl = getIntent() != null ? getIntent().getStringExtra(EXTRA_URL) : null;
        customTitle = getIntent() != null ? getIntent().getStringExtra(EXTRA_TITLE) : null;

        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                handleBackNavigation();
            }
        });
        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(COLOR_BG);

        // Create WebView (invisible initially until server is RUNNING)
        web = new WebView(this);
        web.setVisibility(View.GONE);

        // Configure CookieManager for session/cookie persistence
        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cookieManager.setAcceptThirdPartyCookies(web, true);
        }

        // Configure WebSettings for playback & UI performance
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        web.addJavascriptInterface(new FishbowlWebBridge(this), "FishbowlBridge");
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setLoadsImagesAutomatically(true);
        settings.setBlockNetworkImage(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            settings.setMediaPlaybackRequiresUserGesture(false);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            boolean allowPreRaster = true;
            try {
                android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
                if (am != null) {
                    android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    allowPreRaster = !am.isLowRamDevice() && mi.totalMem > (4608L * 1024L * 1024L);
                }
            } catch (Throwable ignored) {}
            settings.setOffscreenPreRaster(allowPreRaster);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }

        // Enable responsive mobile viewport: respects <meta name="viewport" content="width=device-width">
        // so Radarr and Sonarr automatically detect and render their sleek mobile UI on phones,
        // while continuing to render the desktop UI when accessed from a desktop PC browser.
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);

        String defaultUa = settings.getUserAgentString();
        if (defaultUa != null && !defaultUa.contains("Mobile")) {
            settings.setUserAgentString(defaultUa + " Mobile Safari/537.36");
        }

        // Set WebChromeClient for HTML5 full-screen video playback & console diagnostics
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                if (BuildConfig.DEBUG) {
                    Log.d("JellyfinWebJS", message.message() + " -- From line "
                            + message.lineNumber() + " of " + message.sourceId());
                }
                return true;
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    onHideCustomView();
                    return;
                }
                customView = view;
                customViewCallback = callback;
                customView.setBackgroundColor(Color.BLACK);
                rootLayout.addView(customView, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                if (headerBar != null) headerBar.setVisibility(View.GONE);
                if (container != null) container.setPadding(0, 0, 0, 0);
                web.setVisibility(View.GONE);
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            }

            @Override
            public void onHideCustomView() {
                if (customView == null) return;
                rootLayout.removeView(customView);
                customView = null;
                if (customViewCallback != null) {
                    customViewCallback.onCustomViewHidden();
                    customViewCallback = null;
                }
                if (headerBar != null) headerBar.setVisibility(View.VISIBLE);
                if (container != null) {
                    container.setPadding(lastInsetLeft, lastInsetTop, lastInsetRight, lastInsetBottom);
                }
                web.setVisibility(View.VISIBLE);
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            }
        });

        // Set WebViewClient with smart LAN/loopback host validation and playback diagnostic logging
        web.setWebViewClient(new WebViewClient() {
            private String currentAttemptId = "";
            private long lastAttemptTime = 0;

            @Override 
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { 
                if (request == null || request.getUrl() == null) return false;
                String scheme = request.getUrl().getScheme();
                if (scheme != null && !"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                    return true;
                }
                String host = request.getUrl().getHost();
                if (host == null || host.isEmpty() || !isLocalOrLanHost(host)) {
                    try {
                        Intent browserIntent = new Intent(Intent.ACTION_VIEW, request.getUrl());
                        startActivity(browserIntent);
                    } catch (Exception ignored) {}
                    return true;
                }
                return false;
            }

            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (BuildConfig.DEBUG && request != null && request.getUrl() != null) {
                    String urlPath = request.getUrl().getPath();
                    if (urlPath != null && (urlPath.contains("/Items/") || urlPath.contains("/Videos/") || urlPath.contains("/hls/") || urlPath.contains("/Trailers"))) {
                        long now = System.currentTimeMillis();
                        if (now - lastAttemptTime > 4000 || currentAttemptId.isEmpty()) {
                            currentAttemptId = java.util.UUID.randomUUID().toString().substring(0, 8);
                        }
                        lastAttemptTime = now;

                        // Sanitize URL to ensure passwords, tokens, and secrets are NEVER logged
                        android.net.Uri uri = request.getUrl();
                        android.net.Uri.Builder cleanBuilder = uri.buildUpon().clearQuery();
                        for (String paramName : uri.getQueryParameterNames()) {
                            if (!"api_key".equalsIgnoreCase(paramName) && !"token".equalsIgnoreCase(paramName) && !"X-Emby-Token".equalsIgnoreCase(paramName)) {
                                cleanBuilder.appendQueryParameter(paramName, uri.getQueryParameter(paramName));
                            } else {
                                cleanBuilder.appendQueryParameter(paramName, "[REDACTED]");
                            }
                        }
                        String sanitizedUrl = cleanBuilder.build().toString();

                        String actionType = "OTHER_MEDIA_REQ";
                        if (urlPath.contains("/PlaybackInfo")) actionType = "PLAYBACK_INFO";
                        else if (urlPath.contains("/Trailers")) actionType = "TRAILER_REQ";
                        else if (urlPath.contains("/stream") || urlPath.contains("/master.m3u8") || urlPath.contains("/main.m3u8")) actionType = "STREAM_REQ";
                        else if (urlPath.contains("/hls/")) actionType = "HLS_TRANSCODE_REQ";

                        Log.d("JellyfinPlaybackDiag", String.format(
                                "[PLAYBACK_DIAG] [AttemptID: %s] [Timestamp: %d] [Action: %s] [Path: %s] [Method: %s]",
                                currentAttemptId, now, actionType, sanitizedUrl, request.getMethod()));
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler, android.net.http.SslError error) {
                Log.e(TAG, "SSL certificate validation failed: " + (error != null ? error.toString() : "unknown") + ". Rejecting connection for security.");
                if (handler != null) {
                    handler.cancel();
                }
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                lastMainFrameUrl = url != null ? url : "";
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                lastMainFrameUrl = url != null ? url : "";
                // Guarantee responsive mobile viewport for any UI missing meta tag
                view.evaluateJavascript(
                    "(function() {" +
                    "  if (!document.querySelector('meta[name=\"viewport\"]')) {" +
                    "    var meta = document.createElement('meta');" +
                    "    meta.name = 'viewport';" +
                    "    meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=5.0, user-scalable=yes';" +
                    "    document.getElementsByTagName('head')[0].appendChild(meta);" +
                    "  }" +
                    "})();", null);

                // Only install authorized local authentication bridge callbacks on verified local service origins
                if (!isLocalServiceUrl(url)) {
                    return;
                }

                view.evaluateJavascript(
                    "(function() {" +
                    "  if (window._fbHooksInstalled) return;" +
                    "  window._fbHooksInstalled = true;" +
                    "  function parseJsonBody(b) {" +
                    "    if (!b) return null;" +
                    "    try { if (typeof b === 'string') return JSON.parse(b); } catch (e) {}" +
                    "    return null;" +
                    "  }" +
                    "  function handleAuthPayload(uUrl, data) {" +
                    "    if (!data || !window.FishbowlBridge) return;" +
                    "    try {" +
                    "      var pw = data.NewPw || data.newPw || data.Password || data.password || data.Pw || data.pw || '';" +
                    "      var u = data.Name || data.name || data.Username || data.username || data.UserName || '';" +
                    "      if (pw) { window.FishbowlBridge.notifyPasswordChanged(u, pw); }" +
                    "    } catch (e) {}" +
                    "  }" +
                    "  if (window.fetch) {" +
                    "    var origFetch = window.fetch;" +
                    "    window.fetch = function() {" +
                    "      var uArg = arguments[0];" +
                    "      var init = arguments[1];" +
                    "      if (init && init.body) {" +
                    "        var strU = typeof uArg === 'string' ? uArg : (uArg && uArg.url ? uArg.url : '');" +
                    "        var parsed = parseJsonBody(init.body);" +
                    "        if (parsed) handleAuthPayload(strU, parsed);" +
                    "      }" +
                    "      return origFetch.apply(this, arguments);" +
                    "    };" +
                    "  }" +
                    "  var origSend = XMLHttpRequest.prototype.send;" +
                    "  XMLHttpRequest.prototype.send = function(b) {" +
                    "    if (b) {" +
                    "      var parsed = parseJsonBody(b);" +
                    "      if (parsed) handleAuthPayload(this._fbUrl || '', parsed);" +
                    "    }" +
                    "    return origSend.apply(this, arguments);" +
                    "  };" +
                    "  var origOpen = XMLHttpRequest.prototype.open;" +
                    "  XMLHttpRequest.prototype.open = function(m, u) {" +
                    "    this._fbUrl = u;" +
                    "    return origOpen.apply(this, arguments);" +
                    "  };" +
                    "})();", null);
            }

            private int connectionRetryCount = 0;

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame() && connectionRetryCount < 4) {
                    connectionRetryCount++;
                    Log.w(TAG, "WebView main frame error (attempt " + connectionRetryCount + "): " + (error != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? error.getDescription() : "unknown") + ", retrying...");
                    handler.postDelayed(() -> {
                        if (!isDestroyed && view != null) {
                            view.loadUrl(customUrl != null ? customUrl : "http://127.0.0.1:8096");
                        }
                    }, 1500);
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                Log.w(TAG, "WebView render process killed (crashed=" + (detail != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail.didCrash()) + ")");
                if (view != null) {
                    if (view.getParent() instanceof ViewGroup) {
                        ((ViewGroup) view.getParent()).removeView(view);
                    }
                    try {
                        view.destroy();
                    } catch (Throwable ignored) {}
                }
                return true; // Keep app process alive
            }
        });

        // Create Native Loading View
        loadingView = createLoadingView();

        rootLayout.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootLayout.addView(loadingView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat insetsController =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (insetsController != null) {
            insetsController.setAppearanceLightStatusBars(false);
            insetsController.setAppearanceLightNavigationBars(false);
        }

        container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackgroundColor(COLOR_BG);

        headerBar = createHeaderBar(customUrl);
        container.addView(headerBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, -2));
        container.addView(rootLayout, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        ViewCompat.setOnApplyWindowInsetsListener(container, (v, insets) -> {
            androidx.core.graphics.Insets sys = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            lastInsetLeft = sys.left;
            lastInsetTop = sys.top;
            lastInsetRight = sys.right;
            lastInsetBottom = sys.bottom;
            if (customView == null) {
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
            } else {
                v.setPadding(0, 0, 0, 0);
            }
            return insets;
        });

        setContentView(container);

        if (customUrl != null && !customUrl.isEmpty()) {
            connectToCustomService();
        } else {
            controller.addListener(this);
            checkServerState(controller.getState());
        }
    }

    private boolean isLocalOrLanHost(String host) {
        if (host == null || host.isEmpty()) return false;
        if ("127.0.0.1".equals(host) || "localhost".equals(host)) return true;

        try {
            InetAddress addr = InetAddress.getByName(host);
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress();
        } catch (Exception ignored) {
            return false;
        }
    }

    private View createLoadingView() {
        FrameLayout layout = new FrameLayout(this);
        layout.setBackgroundColor(COLOR_BG);

        LinearLayout centerBox = new LinearLayout(this);
        centerBox.setOrientation(LinearLayout.VERTICAL);
        centerBox.setGravity(Gravity.CENTER);

        loadingBar = new ProgressBar(this);
        centerBox.addView(loadingBar);

        loadingText = new TextView(this);
        loadingText.setText(customTitle != null ? "Starting " + customTitle + "..." : "Starting Fishbowl...");
        loadingText.setTextColor(Color.WHITE);
        loadingText.setTextSize(15);
        loadingText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams txtParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        txtParams.topMargin = dp(16);
        centerBox.addView(loadingText, txtParams);

        loadingActionBox = new LinearLayout(this);
        loadingActionBox.setOrientation(LinearLayout.HORIZONTAL);
        loadingActionBox.setGravity(Gravity.CENTER);
        loadingActionBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionParams.topMargin = dp(16);
        centerBox.addView(loadingActionBox, actionParams);

        FrameLayout.LayoutParams boxParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        layout.addView(centerBox, boxParams);

        return layout;
    }

    private void connectToCustomService() {
        if (customUrl == null) return;
        loaded = true;
        loadingView.setVisibility(View.GONE);
        web.setVisibility(View.VISIBLE);
        web.loadUrl(customUrl);
    }

    private void checkServerState(JellyfinController.State state) {
        if (customUrl != null && !customUrl.isEmpty()) return;
        if (state == JellyfinController.State.RUNNING) {
            runOnUiThread(() -> {
                if (!loaded) {
                    loaded = true;
                    loadingView.setVisibility(View.GONE);
                    web.setVisibility(View.VISIBLE);
                    web.loadUrl("http://127.0.0.1:8096/web/");
                }
            });
        } else {
            runOnUiThread(() -> {
                if (loaded) {
                    loaded = false;
                    web.setVisibility(View.GONE);
                    loadingView.setVisibility(View.VISIBLE);
                }
            });
        }
    }

    private View createHeaderBar(String initialUrl) {
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.BLACK);
        bar.setPadding(dp(8), 0, dp(8), 0);

        // 1. Back button (Icon only, no text)
        ImageView btnBack = new ImageView(this);
        btnBack.setImageResource(R.drawable.ic_back);
        btnBack.setColorFilter(Color.WHITE);
        btnBack.setContentDescription("Back");
        btnBack.setPadding(dp(10), dp(10), dp(10), dp(10));
        btnBack.setClickable(true);
        btnBack.setFocusable(true);
        btnBack.setOnClickListener(v -> {
            if (web != null && web.canGoBack()) {
                web.goBack();
            } else {
                finish();
            }
        });
        bar.addView(btnBack, new LinearLayout.LayoutParams(dp(44), dp(44)));

        // Flexible spacer between Back button and right-hand action controls
        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1.0f));

        // 2. Reload / Refresh button (Icon only, no text)
        ImageView btnReload = new ImageView(this);
        btnReload.setImageResource(R.drawable.ic_restart);
        btnReload.setColorFilter(Color.WHITE);
        btnReload.setContentDescription("Refresh");
        btnReload.setPadding(dp(11), dp(11), dp(11), dp(11));
        btnReload.setClickable(true);
        btnReload.setFocusable(true);
        btnReload.setOnClickListener(v -> {
            if (web != null) web.reload();
        });
        bar.addView(btnReload, new LinearLayout.LayoutParams(dp(44), dp(44)));

        // 3. Open in external browser button (Icon only, no text)
        ImageView btnExternal = new ImageView(this);
        btnExternal.setImageResource(R.drawable.ic_open_in_browser);
        btnExternal.setColorFilter(Color.WHITE);
        btnExternal.setContentDescription("Open in Browser");
        btnExternal.setPadding(dp(10), dp(10), dp(10), dp(10));
        btnExternal.setClickable(true);
        btnExternal.setFocusable(true);
        btnExternal.setOnClickListener(v -> {
            try {
                String target = (web != null && web.getUrl() != null && !web.getUrl().isEmpty())
                        ? web.getUrl()
                        : (initialUrl != null ? initialUrl : "http://127.0.0.1:8096/web/");
                Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(target));
                startActivity(i);
            } catch (Exception ignored) {}
        });
        bar.addView(btnExternal, new LinearLayout.LayoutParams(dp(44), dp(44)));

        // 4. Dedicated Exit / Close button (Icon only, no text, instant finish())
        ImageView btnExit = new ImageView(this);
        btnExit.setImageResource(R.drawable.ic_close);
        btnExit.setColorFilter(Color.WHITE);
        btnExit.setContentDescription("Close");
        btnExit.setPadding(dp(10), dp(10), dp(10), dp(10));
        btnExit.setClickable(true);
        btnExit.setFocusable(true);
        btnExit.setOnClickListener(v -> finish());
        bar.addView(btnExit, new LinearLayout.LayoutParams(dp(44), dp(44)));

        wrapper.addView(bar, new LinearLayout.LayoutParams(-1, dp(44)));

        // Hairline bottom border
        View hairline = new View(this);
        hairline.setBackgroundColor(COLOR_BORDER);
        wrapper.addView(hairline, new LinearLayout.LayoutParams(-1, dp(1)));

        return wrapper;
    }

    private void handleBackNavigation() {
        if (customView != null) {
            if (customViewCallback != null) {
                customViewCallback.onCustomViewHidden();
                customViewCallback = null;
            }
            if (rootLayout != null) {
                rootLayout.removeView(customView);
            }
            customView = null;
            if (headerBar != null) headerBar.setVisibility(View.VISIBLE);
            if (container != null) {
                container.setPadding(lastInsetLeft, lastInsetTop, lastInsetRight, lastInsetBottom);
            }
            if (web != null) web.setVisibility(View.VISIBLE);
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        } else if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            finish();
        }
    }

    @Override 
    public void onServerChanged(JellyfinController.State state) {
        if (customUrl != null && !customUrl.isEmpty()) return;
        checkServerState(state);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.onResume();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) {
            web.onPause();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            CookieManager.getInstance().flush();
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (web != null && (level >= TRIM_MEMORY_UI_HIDDEN || level >= TRIM_MEMORY_RUNNING_LOW)) {
            try {
                web.clearCache(false);
                web.freeMemory();
            } catch (Throwable ignored) {}
        }
    }

    @Override
    protected void onDestroy() {
        isDestroyed = true;
        handler.removeCallbacksAndMessages(null);
        controller.removeListener(this);
        if (customView != null) {
            try {
                if (customViewCallback != null) {
                    customViewCallback.onCustomViewHidden();
                }
                if (rootLayout != null) {
                    rootLayout.removeView(customView);
                }
            } catch (Throwable ignored) {}
            customView = null;
            customViewCallback = null;
        }
        if (web != null) {
            WebView w = web;
            web = null;
            try {
                w.onPause();
                w.stopLoading();
                w.loadUrl("about:blank");
                w.clearHistory();
                w.clearCache(false);
                w.freeMemory();
                w.removeJavascriptInterface("FishbowlBridge");
                w.setWebChromeClient(null);
                w.setWebViewClient(null);
                android.view.ViewParent parent = w.getParent();
                if (parent instanceof ViewGroup) {
                    ((ViewGroup) parent).removeView(w);
                }
                w.removeAllViews();
                w.destroy();
            } catch (Throwable ignored) {}
        }
        headerBar = null;
        loadingView = null;
        loadingText = null;
        loadingBar = null;
        loadingActionBox = null;
        container = null;
        rootLayout = null;
        super.onDestroy();
    }

    private volatile String lastMainFrameUrl = "";

    private static final class FishbowlWebBridge {
        private final WeakReference<JellyfinWebActivity> activityRef;

        FishbowlWebBridge(JellyfinWebActivity activity) {
            this.activityRef = new WeakReference<>(activity);
        }

        @android.webkit.JavascriptInterface
        public void notifyPasswordChanged(String username, String password) {
            JellyfinWebActivity activity = activityRef.get();
            if (activity == null || activity.isDestroyed || activity.isFinishing()) return;
            String currentUrl = activity.lastMainFrameUrl;
            if (!activity.isLocalServiceUrl(currentUrl)) {
                Log.w(TAG, "Rejected unauthorized FishbowlWebBridge call from origin: " + currentUrl);
                return;
            }
            if (password != null && !password.trim().isEmpty()) {
                String u = (username != null && !username.trim().isEmpty()) ? username.trim() : "";
                if (u.isEmpty()) {
                    java.util.List<com.fishbowl.app.JellyfinAccountManager.JellyfinUser> users =
                            com.fishbowl.app.JellyfinAccountManager.getRegisteredUsers(activity);
                    if (!users.isEmpty()) {
                        u = users.get(0).username;
                    }
                }
                if (!u.isEmpty()) {
                    com.fishbowl.app.JellyfinAccountManager.storeKnownPassword(activity, u, password.trim());
                }
            }
        }
    }

    private boolean isLocalServiceUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            android.net.Uri uri = android.net.Uri.parse(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            int port = uri.getPort();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return false;
            }
            if (host == null) return false;
            // Restrict password-sync bridge strictly to loopback Jellyfin, never arbitrary LAN hosts.
            boolean isLoopback = "127.0.0.1".equals(host) || "localhost".equals(host);
            return isLoopback && port == 8096;
        } catch (Throwable t) {
            return false;
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }
}
