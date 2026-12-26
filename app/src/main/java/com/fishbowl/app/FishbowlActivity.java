package com.fishbowl.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.documentfile.provider.DocumentFile;

import com.fishbowl.app.backup.BackupDiscovery;
import com.fishbowl.app.backup.BackupInspection;
import com.fishbowl.app.backup.BackupPart;
import com.fishbowl.app.backup.BackupPreferences;
import com.fishbowl.app.backup.BackupScheduler;
import com.fishbowl.app.core.AppPaths;
import com.fishbowl.app.permissions.AppPermissionManager;
import com.fishbowl.app.ui.AboutScreen;
import com.fishbowl.app.ui.BackupScreen;
import com.fishbowl.app.ui.HomeScreen;
import com.fishbowl.app.ui.LogsScreen;
import com.fishbowl.app.ui.SettingsScreen;
import com.fishbowl.app.ui.SetupScreen;
import com.fishbowl.app.ui.StorageScreen;
import com.fishbowl.app.ui.UiStyle;

import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Slim Android lifecycle coordinator for Fishbowl 2.0.
 * Delegates UI construction and presentation to modular Kotlin screens under [com.fishbowl.app.ui]
 * while keeping lifecycle handlers, permissions, and pollers cleanly paused in [onStop].
 */
public final class FishbowlActivity extends AppCompatActivity
        implements JellyfinController.Listener, JellyfinController.LogListener {

    private static final String TAG = "FishbowlActivity";
    private static final long HEALTH_POLL_INTERVAL_MS = 4000L;
    private static final long LOG_THROTTLE_MS = 150L;

    private JellyfinController controller;

    // Navigation & Shell
    private int activeTab = 0;
    private LinearLayout rootLayout;
    private View headerBar;
    private ProgressBar headerProgressBar;
    private TextView headerStatusBanner;
    private FrameLayout contentContainer;
    private LinearLayout bottomNavLayout;
    private View navDivider;
    private int statusBarInsetTop = 0;
    private int statusBarInsetBottom = 0;

    // Lazy Cached Tab Views
    private View cachedHomeView;
    private View cachedLogsView;
    private View cachedSettingsView;
    private View cachedSetupOverlayView;

    // Modular Kotlin UI Screens
    private StorageScreen storageScreen;
    private BackupScreen backupScreen;
    private AboutScreen aboutScreen;
    private LogsScreen logsScreen;
    private SetupScreen setupScreen;
    private HomeScreen homeScreen;
    private SettingsScreen settingsScreen;

    // Lifecycle & Background Execution
    private boolean hasStartedInitialStorageInit = false;
    private boolean skipFirstResumeOrphanSweep = true;
    private boolean hasReconciledOnStart = false;
    private boolean hasTriggeredAppOpenScan = false;
    private volatile boolean userDeclinedStartupRecovery = false;
    private volatile boolean startupRecoveryPromptOpen = false;
    private final ExecutorService bgExecutor = Executors.newFixedThreadPool(3, new ThreadFactory() {
        private final AtomicInteger count = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "fishbowl-opt-" + count.getAndIncrement());
            t.setPriority(Thread.NORM_PRIORITY - 1);
            t.setDaemon(true);
            return t;
        }
    });

    // ActivityResult Launchers
    private ActivityResultLauncher<Intent> restoreFilePickerLauncher;
    private ActivityResultLauncher<Intent> backupDestPickerLauncher;

    // Handlers & Pollers (cancelled cleanly in onStop)
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Handler healthHandler = new Handler(Looper.getMainLooper());
    private final Handler logUpdateHandler = new Handler(Looper.getMainLooper());
    private boolean logUpdatePending = false;
    private boolean isActivityVisible = false;

    private final Runnable healthPollRunnable = new Runnable() {
        @Override
        public void run() {
            refreshServerHealthOnce();
            if (shouldPollServerHealth()) {
                healthHandler.postDelayed(this, HEALTH_POLL_INTERVAL_MS);
            }
        }
    };

    // Listeners & Monitors
    private PasswordResetManager.ResetStateListener passwordResetListener;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver connectivityReceiver;
    private BroadcastReceiver usbReceiver;

    private volatile String cachedRawLanIp = null;
    private volatile String cachedRawTailscaleIp = null;
    private volatile boolean isScanningNetwork = false;
    private final Runnable debouncedLanRefreshRunnable = this::refreshLanAddress;

    private final UpdateManager.UpdateListener updateListener = new UpdateManager.UpdateListener() {
        @Override
        public void onUpdateStateChanged(UpdateManager.State state) {
            if (settingsScreen != null) settingsScreen.refreshUpdateUI();
        }

        @Override
        public void onDownloadProgress(long bytesDownloaded, long totalBytes) {
            if (settingsScreen != null) settingsScreen.refreshUpdateProgress(bytesDownloaded, totalBytes);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES);
        super.onCreate(savedInstanceState);

        AppPaths.init(getApplicationContext());
        controller = JellyfinController.getInstance();
        controller.setContext(getApplicationContext());

        registerResultLaunchers();
        initModularScreens();
        registerBackHandler();

        MediaStorageManager sm = MediaStorageManager.getInstance(this);
        if (!sm.hasStoragePermission()) {
            sm.requestStoragePermission(this);
        }

        PasswordResetManager.getInstance(getApplicationContext()).startMonitoring();
        passwordResetListener = info -> runOnUiThread(() -> {
            if (homeScreen != null) homeScreen.updatePasswordResetBanner(info);
        });
        PasswordResetManager.registerListener(passwordResetListener);

        setContentView(buildMainShell());
        setupSystemBarsAndInsets();
        setupNetworkMonitor();
        registerUsbReceiver();

        if (savedInstanceState != null) {
            activeTab = savedInstanceState.getInt("activeTab", 0);
            updateBottomNavSelection();
            renderActiveTab();
        }

        if (!JellyfinBootstrapper.isInitialized(this)) {
            Log.i(TAG, "Fishbowl runtime uninitialized on app launch. Preparing setup overlay.");
            showSetupOverlay(false);
        }

        if (!hasStartedInitialStorageInit) {
            hasStartedInitialStorageInit = true;
            bgExecutor.execute(() -> {
                Context appCtx = getApplicationContext();
                BackupRestoreManager.recoverInterruptedRestoreIfNeeded(appCtx);
                BackupRestoreManager.cleanStaleStagingDirs(appCtx);
                BackupScheduler.rearmIfNeeded(appCtx);
                MediaStorageManager.getInstance(appCtx).initializeOnLaunch(appCtx);
                runOnUiThread(this::coordinateStartupRecoveryAndLaunch);
            });
        } else {
            coordinateStartupRecoveryAndLaunch();
        }
        handleControlIntent(getIntent());
    }

    private void registerResultLaunchers() {
        restoreFilePickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() == RESULT_OK && result.getData() != null && result.getData().getData() != null) {
                        if (backupScreen != null) {
                            backupScreen.confirmAndRestoreFromUri(result.getData().getData());
                        }
                    }
                }
        );

        backupDestPickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() == RESULT_OK && result.getData() != null && result.getData().getData() != null) {
                        Uri treeUri = result.getData().getData();
                        int flags = result.getData().getFlags();
                        boolean hasWrite = (flags & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0;
                        DocumentFile doc = DocumentFile.fromTreeUri(this, treeUri);
                        if (!hasWrite || doc == null || !doc.canWrite()) {
                            Toast.makeText(this, "Selected folder does not grant write access. Please pick a writable folder.", Toast.LENGTH_LONG).show();
                            return;
                        }
                        try {
                            getContentResolver().takePersistableUriPermission(
                                    treeUri,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            );
                        } catch (Throwable ignored) {}
                        String label = doc.getName() != null ? doc.getName() : treeUri.getLastPathSegment();
                        BackupPreferences.setDestinationTreeUri(this, treeUri, label);
                        if (backupScreen != null) backupScreen.refreshStatusUI();
                        Toast.makeText(this, "Backup folder set: " + label, Toast.LENGTH_SHORT).show();
                    }
                }
        );
    }

    private void initModularScreens() {
        storageScreen = new StorageScreen(this);
        backupScreen = new BackupScreen(this, this::launchSafBackupFolderPicker, this::launchFilePickerForRestore, bgExecutor);
        aboutScreen = new AboutScreen(this, controller, bgExecutor, () -> showSetupOverlay(true));
        logsScreen = new LogsScreen(this, controller);
        setupScreen = new SetupScreen(
                this,
                controller,
                () -> {
                    JellyfinServerService.ensureForeground(this);
                    if (controller != null) controller.reinstallRuntime(this);
                },
                () -> {
                    if (aboutScreen != null) aboutScreen.showReinstallConfirmation();
                },
                this::setChromeVisibilityForSetup,
                this::renderActiveTab
        );
        homeScreen = new HomeScreen(
                this,
                controller,
                bgExecutor,
                this::triggerServerAction,
                () -> {
                    if (aboutScreen != null) aboutScreen.showReinstallConfirmation();
                },
                () -> {
                    if (storageScreen != null) storageScreen.showClearCacheConfirmation();
                },
                () -> {
                    activeTab = 2;
                    updateBottomNavSelection();
                    renderActiveTab();
                }
        );
        settingsScreen = new SettingsScreen(
                this,
                controller,
                bgExecutor,
                storageScreen,
                backupScreen,
                aboutScreen,
                this::triggerAutoStartOnAppLaunchIfEnabled,
                () -> {
                    if (homeScreen != null) homeScreen.refreshAccountsAsync();
                }
        );
    }

    private void registerBackHandler() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (activeTab != 0) {
                    activeTab = 0;
                    updateBottomNavSelection();
                    renderActiveTab();
                    return;
                }
                if (setupScreen != null && setupScreen.isVisible()) {
                    if (setupScreen.isManuallyOpened() || JellyfinBootstrapper.isInitialized(FishbowlActivity.this)) {
                        setupScreen.hide(true);
                        return;
                    }
                    Toast.makeText(FishbowlActivity.this, "Setup in progress. Please keep Fishbowl open.", Toast.LENGTH_SHORT).show();
                    moveTaskToBack(true);
                    return;
                }
                moveTaskToBack(true);
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleControlIntent(intent);
        if (intent != null && Intent.ACTION_MAIN.equals(intent.getAction()) && intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            triggerAutoStartOnAppLaunchIfEnabled();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        isActivityVisible = true;
        controller.addListener(this);
        controller.reconcileStateAsync();
        hasReconciledOnStart = true;
        UpdateManager.getInstance(this).addListener(updateListener);
        UpdateManager.getInstance(this).checkForUpdates(this, false);
        refreshLanAddress();
        renderCurrentState();
        if (settingsScreen != null) settingsScreen.refreshUpdateUI();
    }

    @Override
    protected void onResume() {
        super.onResume();
        isActivityVisible = true;
        PasswordResetManager.getInstance(getApplicationContext()).checkOnce();
        if (controller != null) {
            if (!hasReconciledOnStart) {
                controller.reconcileStateAsync();
            }
            hasReconciledOnStart = false;
        }
        refreshPermissionsUI();
        if (homeScreen != null) {
            homeScreen.updatePasswordResetBanner(PasswordResetManager.getActiveResetInfo());
            homeScreen.refreshAccountsAsync();
            homeScreen.refreshJellyfinDashboardOnPoll();
        }
        if (settingsScreen != null) settingsScreen.refreshUpdateUI();

        scheduleHealthPollIfNeeded();
        if (activeTab == 2 && logsScreen != null) {
            logsScreen.onActivityResumed();
        }

        if (skipFirstResumeOrphanSweep) {
            skipFirstResumeOrphanSweep = false;
        } else {
            bgExecutor.execute(() -> {
                try {
                    MediaStorageManager.getInstance(FishbowlActivity.this).cleanupOrphanMediaFolders();
                } catch (Throwable ignored) {}
            });
        }

        if (!JellyfinBootstrapper.isInitialized(this)) {
            showSetupOverlay(false);
        }
        coordinateStartupRecoveryAndLaunch();

        if (!hasTriggeredAppOpenScan
                && controller != null
                && controller.getState() == JellyfinController.State.RUNNING) {
            hasTriggeredAppOpenScan = true;
            com.fishbowl.app.jellyfin.PendingLibraryStore.requestAutoScan("app_open");
        }
    }

    @Override
    protected void onStop() {
        isActivityVisible = false;
        controller.removeListener(this);
        controller.removeLogListener(this);
        UpdateManager.getInstance(this).removeListener(updateListener);
        logUpdateHandler.removeCallbacksAndMessages(null);
        logUpdatePending = false;
        healthHandler.removeCallbacksAndMessages(null);
        mainHandler.removeCallbacksAndMessages(null);
        if (homeScreen != null) homeScreen.cancelTimers();
        if (logsScreen != null) logsScreen.onActivityStopped();
        super.onStop();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            com.fishbowl.app.ui.HomeImageCache.clearMemory();
            if (logsScreen != null) logsScreen.trimMemory();
        }
    }

    @Override
    protected void onDestroy() {
        unregisterUsbReceiver();
        teardownNetworkMonitor();
        if (passwordResetListener != null) {
            PasswordResetManager.unregisterListener(passwordResetListener);
        }
        if (controller != null) {
            controller.removeLogListener(this);
        }
        logUpdateHandler.removeCallbacksAndMessages(null);
        healthHandler.removeCallbacksAndMessages(null);
        mainHandler.removeCallbacksAndMessages(null);
        if (homeScreen != null) homeScreen.cancelTimers();
        if (logsScreen != null) logsScreen.destroy();
        bgExecutor.shutdown();
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("activeTab", activeTab);
    }

    @Override
    protected void onRestoreInstanceState(@NonNull Bundle savedInstanceState) {
        super.onRestoreInstanceState(savedInstanceState);
        activeTab = savedInstanceState.getInt("activeTab", 0);
        updateBottomNavSelection();
        renderActiveTab();
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        refreshPermissionsUI();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshPermissionsUI();
    }

    @Override
    public void onServerChanged(JellyfinController.State state) {
        runOnUiThread(() -> {
            renderCurrentState();
            scheduleHealthPollIfNeeded();
        });
    }

    @Override
    public void onBootstrapProgress(String message, int percent) {
        runOnUiThread(() -> {
            ensureSetupOverlayCreated();
            if (setupScreen != null) {
                setupScreen.updateProgress(message, percent, this::renderCurrentState);
            }
        });
    }

    @Override
    public void onLogAppended() {
        if (logUpdatePending) return;
        logUpdatePending = true;
        logUpdateHandler.postDelayed(() -> {
            logUpdatePending = false;
            if (isFinishing() || isDestroyed()) return;
            if (setupScreen != null && setupScreen.isVisible()) {
                setupScreen.updateLogSummary();
            }
            if (activeTab == 2 && logsScreen != null) {
                logsScreen.onLiveLogAppend();
            }
        }, LOG_THROTTLE_MS);
    }

    // -- Shell & Tab Routing ----------------------------------------------------

    private View buildMainShell() {
        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(UiStyle.COLOR_BG);

        headerBar = buildHeaderBar();
        rootLayout.addView(headerBar);

        headerProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        headerProgressBar.setIndeterminate(false);
        headerProgressBar.setMax(100);
        headerProgressBar.setProgress(0);
        headerProgressBar.setVisibility(View.GONE);
        rootLayout.addView(headerProgressBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, UiStyle.dp(this, 3)));

        headerStatusBanner = new TextView(this);
        headerStatusBanner.setTextSize(12f);
        headerStatusBanner.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        headerStatusBanner.setPadding(UiStyle.dp(this, 16), UiStyle.dp(this, 6), UiStyle.dp(this, 16), UiStyle.dp(this, 6));
        headerStatusBanner.setBackgroundColor(UiStyle.COLOR_SURFACE_ELEVATED);
        headerStatusBanner.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        headerStatusBanner.setVisibility(View.GONE);
        rootLayout.addView(headerStatusBanner);

        contentContainer = new FrameLayout(this);
        rootLayout.addView(contentContainer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        // Lazy inflation: build only Home on first launch
        cachedHomeView = homeScreen.buildView();
        contentContainer.addView(cachedHomeView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        navDivider = new View(this);
        navDivider.setBackgroundColor(Color.argb(10, 255, 255, 255));
        rootLayout.addView(navDivider, new LinearLayout.LayoutParams(-1, UiStyle.dp(this, 1)));

        bottomNavLayout = buildBottomNavBar();
        rootLayout.addView(bottomNavLayout);

        renderActiveTab();
        return rootLayout;
    }

    private View buildHeaderBar() {
        LinearLayout rootHeader = new LinearLayout(this);
        rootHeader.setOrientation(LinearLayout.VERTICAL);
        rootHeader.setBackgroundColor(UiStyle.COLOR_BG);
        rootHeader.setPadding(UiStyle.dp(this, 20), UiStyle.dp(this, 10), UiStyle.dp(this, 20), UiStyle.dp(this, 10));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, UiStyle.dp(this, 2), 0, UiStyle.dp(this, 2));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_fishbowl_logo);
        logo.setColorFilter(Color.WHITE);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams logoParams = new LinearLayout.LayoutParams(UiStyle.dp(this, 28), UiStyle.dp(this, 28));
        logoParams.rightMargin = UiStyle.dp(this, 10);
        header.addView(logo, logoParams);

        TextView title = new TextView(this);
        title.setText("FISHBOWL");
        title.setTextSize(14f);
        title.setLetterSpacing(0.14f);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setTextColor(Color.WHITE);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        TextView verBadge = new TextView(this);
        verBadge.setText("v" + BuildConfig.VERSION_NAME);
        verBadge.setTextSize(10f);
        verBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        verBadge.setTextColor(UiStyle.COLOR_MUTED_TEXT);
        LinearLayout.LayoutParams verParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        verParams.rightMargin = UiStyle.dp(this, 10);
        header.addView(verBadge, verParams);

        ImageView btnQuickConnect = new ImageView(this);
        btnQuickConnect.setImageResource(R.drawable.ic_quick_connect);
        btnQuickConnect.setColorFilter(Color.WHITE);
        btnQuickConnect.setScaleType(ImageView.ScaleType.FIT_CENTER);
        btnQuickConnect.setPadding(UiStyle.dp(this, 6), UiStyle.dp(this, 6), UiStyle.dp(this, 6), UiStyle.dp(this, 6));
        btnQuickConnect.setContentDescription("Connect Device");
        btnQuickConnect.setClickable(true);
        btnQuickConnect.setFocusable(true);
        btnQuickConnect.setBackground(UiStyle.rowRippleDrawable(this));
        btnQuickConnect.setOnClickListener(v ->
                startActivity(com.fishbowl.app.devices.QuickConnectActivity.createIntent(this)));
        header.addView(btnQuickConnect, new LinearLayout.LayoutParams(UiStyle.dp(this, 34), UiStyle.dp(this, 34)));

        rootHeader.addView(header);

        View border = new View(this);
        border.setBackgroundColor(Color.argb(12, 255, 255, 255));
        rootHeader.addView(border, new LinearLayout.LayoutParams(-1, UiStyle.dp(this, 1)));
        return rootHeader;
    }

    private LinearLayout buildBottomNavBar() {
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(UiStyle.COLOR_BG);
        nav.setPadding(UiStyle.dp(this, 16), UiStyle.dp(this, 4), UiStyle.dp(this, 16), UiStyle.dp(this, 4));
        addNavTab(nav, 0, R.drawable.ic_home);
        addNavTab(nav, 2, R.drawable.ic_activity);
        addNavTab(nav, 3, R.drawable.ic_settings);
        return nav;
    }

    private void addNavTab(LinearLayout parent, int tabIndex, int iconRes) {
        FrameLayout tab = new FrameLayout(this);
        tab.setTag(tabIndex);
        tab.setPadding(0, UiStyle.dp(this, 4), 0, UiStyle.dp(this, 4));
        tab.setOnClickListener(v -> {
            if (activeTab != tabIndex) {
                activeTab = tabIndex;
                updateBottomNavSelection();
                renderActiveTab();
            }
        });

        ImageView icon = new ImageView(this);
        icon.setTag("icon");
        icon.setImageResource(iconRes);
        FrameLayout.LayoutParams iconParams = new FrameLayout.LayoutParams(UiStyle.dp(this, 22), UiStyle.dp(this, 22));
        iconParams.gravity = Gravity.CENTER;
        tab.addView(icon, iconParams);

        parent.addView(tab, new LinearLayout.LayoutParams(0, UiStyle.dp(this, 48), 1.0f));
    }

    private void updateBottomNavSelection() {
        if (bottomNavLayout == null) return;
        for (int i = 0; i < bottomNavLayout.getChildCount(); i++) {
            View child = bottomNavLayout.getChildAt(i);
            if (!(child instanceof FrameLayout)) continue;
            FrameLayout tab = (FrameLayout) child;
            ImageView icon = tab.findViewWithTag("icon");
            Object tagVal = tab.getTag();
            int tabIndex = (tagVal instanceof Integer) ? (Integer) tagVal : i;
            boolean selected = (tabIndex == activeTab);
            if (icon != null) {
                icon.setColorFilter(selected ? Color.WHITE : UiStyle.COLOR_MUTED_TEXT);
                icon.setScaleX(selected ? 1.05f : 1.0f);
                icon.setScaleY(selected ? 1.05f : 1.0f);
            }
        }
    }

    private void ensureTabViewBuilt(int tab) {
        if (contentContainer == null) return;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        if (tab == 0 && cachedHomeView == null) {
            cachedHomeView = homeScreen.buildView();
            contentContainer.addView(cachedHomeView, 0, lp);
        } else if (tab == 2 && cachedLogsView == null) {
            cachedLogsView = logsScreen.buildView();
            cachedLogsView.setVisibility(View.GONE);
            contentContainer.addView(cachedLogsView, lp);
        } else if (tab == 3 && cachedSettingsView == null) {
            cachedSettingsView = settingsScreen.buildView();
            cachedSettingsView.setVisibility(View.GONE);
            contentContainer.addView(cachedSettingsView, lp);
        }
        if (cachedSetupOverlayView != null && cachedSetupOverlayView.getVisibility() == View.VISIBLE) {
            cachedSetupOverlayView.bringToFront();
        }
    }

    private void renderActiveTab() {
        if (activeTab != 0 && activeTab != 2 && activeTab != 3) activeTab = 0;
        ensureTabViewBuilt(activeTab);
        updateBottomNavSelection();

        if (setupScreen != null && setupScreen.isVisible()) {
            setChromeVisibilityForSetup(true);
        } else {
            if (headerBar != null) headerBar.setVisibility(activeTab == 0 ? View.VISIBLE : View.GONE);
            if (bottomNavLayout != null) bottomNavLayout.setVisibility(View.VISIBLE);
            if (navDivider != null) navDivider.setVisibility(View.VISIBLE);
        }
        updateContentInsetsForTab();

        if (cachedHomeView != null) cachedHomeView.setVisibility(activeTab == 0 ? View.VISIBLE : View.GONE);
        if (cachedLogsView != null) cachedLogsView.setVisibility(activeTab == 2 ? View.VISIBLE : View.GONE);
        if (cachedSettingsView != null) cachedSettingsView.setVisibility(activeTab == 3 ? View.VISIBLE : View.GONE);

        if (activeTab == 0) {
            if (logsScreen != null) logsScreen.onTabDeselected();
            refreshLanAddress();
            homeScreen.refreshAccountsAsync();
        } else if (activeTab == 2) {
            logsScreen.onTabSelected();
        } else if (activeTab == 3) {
            if (logsScreen != null) logsScreen.onTabDeselected();
            settingsScreen.onTabSelected();
        }

        if (activeTab == 2 || (setupScreen != null && setupScreen.isVisible())) {
            controller.addLogListener(this);
        } else {
            controller.removeLogListener(this);
            logUpdateHandler.removeCallbacksAndMessages(null);
            logUpdatePending = false;
        }

        scheduleHealthPollIfNeeded();
        renderCurrentState();
    }

    // -- Setup Overlay & Control Helpers ---------------------------------------

    private void ensureSetupOverlayCreated() {
        if (cachedSetupOverlayView != null || contentContainer == null || setupScreen == null) return;
        cachedSetupOverlayView = setupScreen.buildOverlay(statusBarInsetTop, statusBarInsetBottom);
        contentContainer.addView(cachedSetupOverlayView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    public void showSetupOverlay(boolean allowDismiss) {
        ensureSetupOverlayCreated();
        if (setupScreen == null) return;
        setupScreen.show(allowDismiss);
        refreshPermissionsUI();
    }

    private void ensureBootstrapStartedIfNeeded() {
        if (controller == null || JellyfinBootstrapper.isInstallInProgress() || JellyfinBootstrapper.isInitialized(this)) return;
        JellyfinController.State state = controller.getState();
        String lastErr = JellyfinBootstrapper.getLastError();
        boolean hasFailed = (state == JellyfinController.State.FAILED || state == JellyfinController.State.CRASHED)
                || (lastErr != null && !lastErr.isEmpty() && state != JellyfinController.State.INITIALIZING && state != JellyfinController.State.STARTING);
        if (!hasFailed && state != JellyfinController.State.INITIALIZING && state != JellyfinController.State.STARTING) {
            Log.i(TAG, "ensureBootstrapStartedIfNeeded: starting Jellyfin runtime extraction");
            // Single start path via foreground service avoids double controller.start() retry loops.
            triggerServerAction(JellyfinServerService.ACTION_START);
        }
    }

    private void coordinateStartupRecoveryAndLaunch() {
        if (isFinishing() || isDestroyed()) return;
        if (startupRecoveryPromptOpen) return;

        bgExecutor.execute(() -> {
            Context appCtx = getApplicationContext();
            boolean hasLocalData = BackupRestoreManager.hasConfiguredLocalDatabase();
            if (hasLocalData || userDeclinedStartupRecovery) {
                runOnUiThread(this::proceedWithNormalStartupOrBootstrap);
                return;
            }

            boolean hasStoragePerm = MediaStorageManager.getInstance(appCtx).hasStoragePermission();
            BackupDiscovery.DiscoveryResult discovery = BackupDiscovery.discoverRecoverableBackups(appCtx);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || startupRecoveryPromptOpen) return;
                if (discovery.getNewestValidArchive() != null) {
                    startupRecoveryPromptOpen = true;
                    if (setupScreen != null && setupScreen.isVisible()) {
                        setupScreen.showBackupDiscovery(
                                discovery,
                                this::restoreFromStartupRecovery,
                                this::launchFilePickerForRestore,
                                this::declineStartupRecoveryAndContinue
                        );
                    } else if (backupScreen != null) {
                        backupScreen.showRecoveryPromptDialog(
                                discovery,
                                this::finishStartupRecoveryAndStart,
                                this::declineStartupRecoveryAndContinue
                        );
                    } else {
                        proceedWithNormalStartupOrBootstrap();
                    }
                    return;
                }

                if (!hasStoragePerm && !JellyfinBootstrapper.isInitialized(FishbowlActivity.this)) {
                    if (setupScreen != null) {
                        setupScreen.showStorageRecoveryWaiting(
                                () -> AppPermissionManager.requestStorage(FishbowlActivity.this),
                                this::launchFilePickerForRestore,
                                this::declineStartupRecoveryAndContinue
                        );
                    }
                    return;
                }

                userDeclinedStartupRecovery = true;
                if (setupScreen != null) setupScreen.hideRecoveryCard();
                proceedWithNormalStartupOrBootstrap();
            });
        });
    }

    private void restoreFromStartupRecovery(BackupInspection inspection) {
        if (setupScreen != null) setupScreen.hideRecoveryCard();
        Toast.makeText(this, "Restoring backup: " + inspection.getName(), Toast.LENGTH_SHORT).show();
        BackupRestoreManager.restoreInspection(
                this,
                inspection,
                BackupPart.all(),
                false,
                new BackupRestoreManager.RestoreCallback() {
                    @Override
                    public void onProgress(String message) {
                        if (setupScreen != null && setupScreen.isVisible()) {
                            setupScreen.updateProgress(message, 5, () -> {});
                        }
                    }

                    @Override
                    public void onSuccess(int restoredPrefsCount, int restoredConfigsCount) {
                        Toast.makeText(FishbowlActivity.this, "Backup restored cleanly (" + restoredConfigsCount + " files).", Toast.LENGTH_LONG).show();
                        finishStartupRecoveryAndStart();
                    }

                    @Override
                    public void onError(String error) {
                        startupRecoveryPromptOpen = false;
                        Toast.makeText(FishbowlActivity.this, error, Toast.LENGTH_LONG).show();
                        coordinateStartupRecoveryAndLaunch();
                    }
                }
        );
    }

    private void finishStartupRecoveryAndStart() {
        startupRecoveryPromptOpen = false;
        userDeclinedStartupRecovery = true;
        if (homeScreen != null) homeScreen.refreshAccountsAsync();
        if (backupScreen != null) backupScreen.refreshStatusUI();
        proceedWithNormalStartupOrBootstrap();
    }

    private void declineStartupRecoveryAndContinue() {
        startupRecoveryPromptOpen = false;
        userDeclinedStartupRecovery = true;
        if (setupScreen != null) setupScreen.hideRecoveryCard();
        proceedWithNormalStartupOrBootstrap();
    }

    private void proceedWithNormalStartupOrBootstrap() {
        if (isFinishing() || isDestroyed()) return;
        if (!JellyfinBootstrapper.isInitialized(this)) {
            showSetupOverlay(false);
            ensureBootstrapStartedIfNeeded();
        } else {
            triggerAutoStartOnAppLaunchIfEnabled();
        }
    }

    private void setChromeVisibilityForSetup(boolean setupActive) {
        if (setupActive) {
            if (headerBar != null) headerBar.setVisibility(View.GONE);
            if (headerProgressBar != null) headerProgressBar.setVisibility(View.GONE);
            if (headerStatusBanner != null) headerStatusBanner.setVisibility(View.GONE);
            if (bottomNavLayout != null) bottomNavLayout.setVisibility(View.GONE);
            if (navDivider != null) navDivider.setVisibility(View.GONE);
            updateContentInsetsForTab();
        } else {
            if (bottomNavLayout != null) bottomNavLayout.setVisibility(View.VISIBLE);
            if (navDivider != null) navDivider.setVisibility(View.VISIBLE);
            if (headerBar != null) headerBar.setVisibility(activeTab == 0 ? View.VISIBLE : View.GONE);
            updateContentInsetsForTab();
        }
    }

    private void renderCurrentState() {
        if (controller == null) return;
        if (setupScreen != null) setupScreen.renderState();

        JellyfinController.State state = controller.getState();
        JellyfinController.StartupStage stage = controller.getStartupStage();

        if (headerProgressBar != null) {
            boolean isSetupActive = setupScreen != null && setupScreen.isVisible();
            if (isSetupActive) setChromeVisibilityForSetup(true);

            boolean showLoading = !isSetupActive && (state == JellyfinController.State.INITIALIZING || state == JellyfinController.State.STARTING);
            if (showLoading) {
                headerProgressBar.setVisibility(View.VISIBLE);
                if (headerStatusBanner != null) headerStatusBanner.setVisibility(View.VISIBLE);

                String bMsg = controller.getBootstrapProgressMessage();
                int bPct = controller.getBootstrapProgressPercent();
                int progressVal;
                String stageText;

                if (state == JellyfinController.State.INITIALIZING && bMsg != null && !bMsg.isEmpty()) {
                    progressVal = Math.max(5, bPct);
                    stageText = "1/4 " + bMsg + " (" + progressVal + "%)";
                } else {
                    switch (stage) {
                        case STARTING_RUNTIME:
                            progressVal = (bPct > 0) ? bPct : 25;
                            stageText = (bMsg != null && !bMsg.isEmpty()) ? "1/4 " + bMsg : "1/4 Starting runtime environment...";
                            break;
                        case LAUNCHING_SERVER:
                            progressVal = 50;
                            stageText = "2/4 Launching Jellyfin server process...";
                            break;
                        case WAITING_FOR_SERVER:
                            progressVal = 70;
                            stageText = "3/4 Binding HTTP ports...";
                            break;
                        case CHECKING_READINESS:
                            progressVal = 90;
                            stageText = "4/4 Polling readiness & migrating database...";
                            break;
                        case READY:
                            progressVal = 100;
                            stageText = "Server Ready";
                            break;
                        default:
                            progressVal = 15;
                            stageText = "Initializing Jellyfin server...";
                            break;
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    headerProgressBar.setProgress(progressVal, true);
                } else {
                    headerProgressBar.setProgress(progressVal);
                }
                if (headerStatusBanner != null) headerStatusBanner.setText(stageText);
            } else {
                headerProgressBar.setVisibility(View.GONE);
                if (headerStatusBanner != null) headerStatusBanner.setVisibility(View.GONE);
            }
        }

        if (homeScreen != null) homeScreen.renderState();
        if (aboutScreen != null) aboutScreen.refreshRuntimeStatusUI();
        refreshServerHealthOnce();
    }

    // -- Conditional Pollers (paused in onStop or when stopped/off-tab) --------

    private boolean shouldPollServerHealth() {
        return isActivityVisible
                && activeTab == 0
                && controller != null
                && controller.getState() == JellyfinController.State.RUNNING;
    }

    private void scheduleHealthPollIfNeeded() {
        healthHandler.removeCallbacks(healthPollRunnable);
        if (shouldPollServerHealth()) {
            healthHandler.postDelayed(healthPollRunnable, HEALTH_POLL_INTERVAL_MS);
        }
    }

    private void refreshServerHealthOnce() {
        if (homeScreen == null || controller == null || !isActivityVisible) return;
        if (activeTab == 0) {
            homeScreen.refreshJellyfinDashboardOnPoll();
        }
        bgExecutor.execute(() -> {
            JellyfinController.ServerHealth health = controller.getServerHealth();
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed() && homeScreen != null) {
                    homeScreen.updateUptime(health.uptimeSeconds);
                }
            });
        });
    }

    // -- Actions, Intents, Permissions, Network & Insets -----------------------

    private void triggerServerAction(String action) {
        if (homeScreen != null) homeScreen.onServerActionTriggered(action);
        Intent svc = new Intent(this, JellyfinServerService.class);
        svc.setAction(action);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && (JellyfinServerService.ACTION_START.equals(action)
                || JellyfinServerService.ACTION_START_JELLYFIN.equals(action)
                || JellyfinServerService.ACTION_START_ALL.equals(action)
                || JellyfinServerService.ACTION_RESTART_ALL.equals(action)
                || JellyfinServerService.ACTION_KEEP_ALIVE.equals(action))) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
    }

    private void triggerAutoStartOnAppLaunchIfEnabled() {
        if (!JellyfinBootstrapper.isInitialized(this)) return;
        SharedPreferences prefs = getSharedPreferences("fishbowl", MODE_PRIVATE);
        boolean enabled = prefs.getBoolean("auto_start_app", prefs.getBoolean("auto_start", false));
        if (!enabled || controller == null) return;
        JellyfinController.State state = controller.getState();
        if (state != JellyfinController.State.RUNNING
                && state != JellyfinController.State.STARTING
                && state != JellyfinController.State.INITIALIZING) {
            Log.i(TAG, "Auto-start on app launch triggered (state=" + state + ")");
            controller.start(getApplicationContext());
            triggerServerAction(JellyfinServerService.ACTION_START_JELLYFIN);
            renderCurrentState();
        }
    }

    private void handleControlIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if ("com.fishbowl.app.ACTION_START_ALL_SERVICES".equals(action)
                || JellyfinServerService.ACTION_START_JELLYFIN.equals(action)
                || JellyfinServerService.ACTION_START.equals(action)) {
            triggerServerAction(JellyfinServerService.ACTION_START_JELLYFIN);
        } else if ("com.fishbowl.app.ACTION_STOP_ALL_SERVICES".equals(action)
                || JellyfinServerService.ACTION_STOP_JELLYFIN.equals(action)
                || JellyfinServerService.ACTION_STOP.equals(action)) {
            if (controller != null) controller.stop();
            triggerServerAction(JellyfinServerService.ACTION_STOP);
        }
    }

    private void launchFilePickerForRestore() {
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.setType("*/*");
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            restoreFilePickerLauncher.launch(Intent.createChooser(intent, "Select FishBowl Backup (.zip)"));
        } catch (Throwable t) {
            Toast.makeText(this, "Cannot open file picker: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void launchSafBackupFolderPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            backupDestPickerLauncher.launch(intent);
        } catch (Throwable t) {
            Toast.makeText(this, "Cannot open folder picker: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshPermissionsUI() {
        AppPermissionManager.PermissionStatus status = AppPermissionManager.getStatus(this);
        if (settingsScreen != null) settingsScreen.refreshPermissions(status);
        if (setupScreen != null) {
            setupScreen.refreshPermissions(
                    status.getAllEssentialGranted(),
                    status.getStorageGranted(),
                    status.getBatteryExempted(),
                    status.getNotificationGranted()
            );
        }
    }

    private void refreshLanAddress() {
        if (isScanningNetwork) return;
        isScanningNetwork = true;
        bgExecutor.execute(() -> {
            try {
                String rawLan = NetworkUtils.getRawLanIp();
                String rawTailscale = NetworkUtils.getRawTailscaleIp();
                boolean changed = !Objects.equals(rawLan, cachedRawLanIp)
                        || !Objects.equals(rawTailscale, cachedRawTailscaleIp);
                cachedRawLanIp = rawLan;
                cachedRawTailscaleIp = rawTailscale;
                if (changed || activeTab == 0) {
                    runOnUiThread(() -> {
                        if (homeScreen != null) homeScreen.updateEndpoints(rawLan, rawTailscale);
                    });
                }
            } finally {
                isScanningNetwork = false;
            }
        });
    }

    private void setupNetworkMonitor() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                networkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(@NonNull Network n) { scheduleDebouncedLanRefresh(); }
                    @Override public void onLost(@NonNull Network n) { scheduleDebouncedLanRefresh(); }
                    @Override public void onLinkPropertiesChanged(@NonNull Network n, @NonNull android.net.LinkProperties lp) { scheduleDebouncedLanRefresh(); }
                };
                try {
                    NetworkRequest req = new NetworkRequest.Builder()
                            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                            .build();
                    cm.registerNetworkCallback(req, networkCallback);
                } catch (Exception ignored) {}
            }
        } else {
            connectivityReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent intent) { refreshLanAddress(); }
            };
            registerReceiver(connectivityReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        }
    }

    private void scheduleDebouncedLanRefresh() {
        mainHandler.removeCallbacks(debouncedLanRefreshRunnable);
        mainHandler.postDelayed(debouncedLanRefreshRunnable, 250L);
    }

    private void teardownNetworkMonitor() {
        mainHandler.removeCallbacks(debouncedLanRefreshRunnable);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && networkCallback != null) {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                try { cm.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) {}
            }
            networkCallback = null;
        }
        if (connectivityReceiver != null) {
            try { unregisterReceiver(connectivityReceiver); } catch (Exception ignored) {}
            connectivityReceiver = null;
        }
    }

    private void registerUsbReceiver() {
        if (usbReceiver != null) return;
        usbReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                mainHandler.postDelayed(() -> refreshServerHealthOnce(), 1000L);
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_MEDIA_MOUNTED);
        filter.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        filter.addAction(Intent.ACTION_MEDIA_EJECT);
        filter.addAction(Intent.ACTION_MEDIA_REMOVED);
        filter.addDataScheme("file");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(usbReceiver, filter);
            }
        } catch (Throwable t) {
            try { registerReceiver(usbReceiver, filter); } catch (Throwable ignored) {}
        }
    }

    private void unregisterUsbReceiver() {
        if (usbReceiver != null) {
            try { unregisterReceiver(usbReceiver); } catch (Throwable ignored) {}
            usbReceiver = null;
        }
    }

    private void setupSystemBarsAndInsets() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat controllerCompat = new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView());
        controllerCompat.setAppearanceLightStatusBars(false);
        controllerCompat.setAppearanceLightNavigationBars(false);
        getWindow().setStatusBarColor(UiStyle.COLOR_SURFACE);
        getWindow().setNavigationBarColor(UiStyle.COLOR_SURFACE);

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout, (v, insets) -> {
            androidx.core.graphics.Insets statusBarInset = insets.getInsets(WindowInsetsCompat.Type.statusBars());
            androidx.core.graphics.Insets navBarInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
            statusBarInsetTop = statusBarInset.top;
            statusBarInsetBottom = navBarInset.bottom;

            if (headerBar != null) {
                headerBar.setPadding(UiStyle.dp(this, 20), statusBarInset.top + UiStyle.dp(this, 10), UiStyle.dp(this, 20), UiStyle.dp(this, 10));
            }
            if (bottomNavLayout != null) {
                bottomNavLayout.setPadding(0, UiStyle.dp(this, 6), 0, navBarInset.bottom + UiStyle.dp(this, 6));
            }
            if (setupScreen != null) {
                setupScreen.updateInsets(statusBarInset.top, navBarInset.bottom);
            }
            updateContentInsetsForTab();
            return insets;
        });
    }

    private void updateContentInsetsForTab() {
        if (contentContainer == null) return;
        if (activeTab == 0 || (setupScreen != null && setupScreen.isVisible())) {
            contentContainer.setPadding(0, 0, 0, 0);
        } else {
            contentContainer.setPadding(0, statusBarInsetTop > 0 ? statusBarInsetTop : UiStyle.dp(this, 24), 0, 0);
        }
    }
}
