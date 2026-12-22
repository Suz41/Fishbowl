package com.fishbowl.app;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.fishbowl.app.jellyfin.JellyfinApiClient;
import com.fishbowl.app.jellyfin.PendingLibraryStore;
import com.fishbowl.app.storage.StorageHealthChecker;
import com.fishbowl.app.ui.UiStyle;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Media Storage screen harmonized with Fishbowl's pure-black OLED Home aesthetic.
 * Organized into clear sections: conditional Storage Access alert, Selected Library Path,
 * Jellyfin Libraries (online or offline queue with auto-sync), Drives, and Saved Paths.
 */
public final class JellyfinStorageActivity extends AppCompatActivity {

    private static final int COLOR_DIALOG_POSITIVE = 0xFF27272A;
    private static final int COLOR_SURFACE = UiStyle.COLOR_SURFACE_ELEVATED;
    private static final int COLOR_ELEVATED = 0xFF18181B;
    private static final int COLOR_CONTROL_DARK = 0xFF27272A;
    private static final int COLOR_BORDER = UiStyle.borderColor();

    private SharedPreferences prefs;
    private String activeSelectedPath = MediaStorageManager.DEFAULT_MEDIA_ROOT + "/Movies";

    private LinearLayout drivesContainer;
    private TextView savedPathsHeader;
    private LinearLayout savedListContainer;
    private LinearLayout librariesCard;
    private LinearLayout librariesListContainer;
    private TextView librariesStatusBadge;
    private TextView librariesHintTv;
    private Button btnSyncPendingLibraries;
    private LinearLayout librariesProgressContainer;
    private ProgressBar librariesProgressBar;
    private TextView librariesProgressTv;
    private TextView librariesProgressPctTv;
    private boolean wasLiveScanActive = false;
    private final PendingLibraryStore.LiveStatusListener liveStatusListener = this::renderLiveLibraryProgress;
    private TextView activePathText;
    private TextView activePathStatus;
    private Button btnCopyActivePath;
    private View permissionBanner;
    private View activePathCard;
    private java.util.function.Consumer<String> pendingPickedFolderCallback;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final ActivityResultLauncher<Intent> folderPickerLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    Uri treeUri = result.getData().getData();
                    if (treeUri != null) {
                        try {
                            getContentResolver().takePersistableUriPermission(
                                    treeUri,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            );
                        } catch (Throwable ignored) {}

                        String resolved = StorageDriveHelper.resolveTreeUriToPath(this, treeUri);
                        if (resolved != null && !resolved.trim().isEmpty()) {
                            resolved = StorageDriveHelper.normalizeStoragePath(resolved);
                            if (pendingPickedFolderCallback != null) {
                                java.util.function.Consumer<String> cb = pendingPickedFolderCallback;
                                pendingPickedFolderCallback = null;
                                cb.accept(resolved);
                                return;
                            }
                            setActivePath(resolved, true);
                            refreshUI();
                            StorageDriveHelper.PathVerification ver = StorageDriveHelper.verifyPath(this, resolved);
                            if (ver.isUsbStorage && !ver.posixAccessible) {
                                showWarningWithInternalSwitch(
                                        "USB Storage Notice",
                                        "SAF permission granted",
                                        "Android Scoped Storage blocks native Jellyfin and FFmpeg from reading this USB path directly:\n\n" +
                                                resolved + "\n\nUse Internal Storage for reliable playback.",
                                        "KEEP USB PATH",
                                        null
                                );
                            } else {
                                Toast.makeText(this, "Folder selected: " + resolved, Toast.LENGTH_SHORT).show();
                            }
                        } else {
                            showInfoDialog(
                                    "Cloud Storage Unsupported",
                                    "Virtual DocumentProvider",
                                    "The selected location (" + treeUri.getLastPathSegment() +
                                            ") is provided by a virtual cloud provider. Jellyfin requires direct local filesystem paths."
                            );
                        }
                    }
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES);
        super.onCreate(savedInstanceState);
        setupSystemBars();

        prefs = getSharedPreferences("fishbowl_storage", MODE_PRIVATE);
        String savedLast = prefs.getString("last_selected_path", null);
        if (savedLast != null && !savedLast.trim().isEmpty()) {
            activeSelectedPath = StorageDriveHelper.normalizeStoragePath(savedLast);
            if (!activeSelectedPath.equals(savedLast)) {
                prefs.edit().putString("last_selected_path", activeSelectedPath).apply();
            }
        } else {
            activeSelectedPath = getInternalMoviesPath();
        }

        setContentView(buildView());
    }

    @Override
    protected void onResume() {
        super.onResume();
        PendingLibraryStore.addLiveStatusListener(liveStatusListener);
        refreshUI();
    }

    @Override
    protected void onPause() {
        PendingLibraryStore.removeLiveStatusListener(liveStatusListener);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacksAndMessages(null);
    }

    @SuppressWarnings("deprecation")
    private void setupSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat controllerCompat =
                new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView());
        controllerCompat.setAppearanceLightStatusBars(false);
        controllerCompat.setAppearanceLightNavigationBars(false);
        getWindow().setStatusBarColor(UiStyle.COLOR_BG);
        getWindow().setNavigationBarColor(UiStyle.COLOR_BG);
    }

    private View buildView() {
        LinearLayout outerRoot = new LinearLayout(this);
        outerRoot.setOrientation(LinearLayout.VERTICAL);
        outerRoot.setBackgroundColor(UiStyle.COLOR_BG);

        ViewCompat.setOnApplyWindowInsetsListener(outerRoot, (v, insets) -> {
            androidx.core.graphics.Insets sb = insets.getInsets(WindowInsetsCompat.Type.statusBars());
            androidx.core.graphics.Insets nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
            v.setPadding(0, sb.top, 0, nb.bottom);
            return insets;
        });

        outerRoot.addView(buildHeaderBar());

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(UiStyle.COLOR_BG);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setSmoothScrollingEnabled(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(16), dp(20), dp(36));

        // 1. Storage Permission Card (shown ONLY when a permission or saved folder needs attention)
        permissionBanner = buildPermissionBanner();
        root.addView(permissionBanner);

        // 2. Jellyfin Libraries Card (shows live + on-disk libraries, multi-path edit, offline queue)
        librariesCard = (LinearLayout) buildLibrariesCard();
        syncLibrariesTopMargin();
        root.addView(librariesCard);

        // 3. Storage Drives Section (single place to browse drives, pick folders, copy paths, or add to library)
        root.addView(buildSectionLabel("STORAGE DRIVES", 18));
        drivesContainer = new LinearLayout(this);
        drivesContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(drivesContainer);

        // 4. Saved Media Paths Section (hidden cleanly when empty)
        savedPathsHeader = buildSectionLabel("SAVED PATHS", 18);
        savedPathsHeader.setVisibility(View.GONE);
        root.addView(savedPathsHeader);
        savedListContainer = new LinearLayout(this);
        savedListContainer.setOrientation(LinearLayout.VERTICAL);
        savedListContainer.setVisibility(View.GONE);
        root.addView(savedListContainer);

        scroll.addView(root);
        outerRoot.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        return outerRoot;
    }

    private View buildHeaderBar() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(UiStyle.COLOR_BG);
        wrap.setPadding(dp(20), dp(10), dp(20), dp(10));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        ImageView btnBack = new ImageView(this);
        btnBack.setImageResource(R.drawable.ic_back);
        btnBack.setColorFilter(UiStyle.COLOR_PRIMARY_TEXT);
        btnBack.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        btnBack.setPadding(dp(7), dp(7), dp(7), dp(7));
        btnBack.setClickable(true);
        btnBack.setFocusable(true);
        btnBack.setBackground(createButtonRippleDrawable(COLOR_SURFACE, dp(10), Color.argb(40, 255, 255, 255)));
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        backLp.rightMargin = dp(10);
        btnBack.setOnClickListener(v -> finish());
        row.addView(btnBack, backLp);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_fishbowl_logo);
        logo.setColorFilter(Color.WHITE);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(24), dp(24));
        logoLp.rightMargin = dp(10);
        row.addView(logo, logoLp);

        TextView title = new TextView(this);
        title.setText("MEDIA STORAGE");
        title.setTextSize(13.5f);
        title.setLetterSpacing(0.12f);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setTextColor(Color.WHITE);
        row.addView(title, new LinearLayout.LayoutParams(0, -2, 1.0f));

        TextView tag = new TextView(this);
        tag.setText("STORAGE");
        tag.setTextSize(10f);
        tag.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tag.setTextColor(UiStyle.COLOR_MUTED_TEXT);
        row.addView(tag);

        wrap.addView(row);

        View div = new View(this);
        div.setBackgroundColor(Color.argb(12, 255, 255, 255));
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(-1, dp(1));
        divLp.topMargin = dp(10);
        wrap.addView(div, divLp);

        return wrap;
    }

    private TextView buildSectionLabel(String text, int topMarginDp) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(10.5f);
        tv.setLetterSpacing(0.08f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setTextColor(UiStyle.COLOR_MUTED_TEXT);
        tv.setPadding(0, dp(topMarginDp), 0, dp(8));
        return tv;
    }

    private LinearLayout createImportCard(int paddingPx) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(paddingPx, paddingPx, paddingPx, paddingPx);
        card.setBackground(createRoundedBackground(COLOR_SURFACE, COLOR_BORDER, dp(12)));
        return card;
    }

    private TextView createCardHeading(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(10.5f);
        tv.setLetterSpacing(0.08f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setTextColor(UiStyle.COLOR_MUTED_TEXT);
        return tv;
    }

    private GradientDrawable createRoundedBackground(int bgColor, int borderColor, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(radiusPx);
        if (borderColor != 0) {
            gd.setStroke(dp(1), borderColor);
        }
        return gd;
    }

    private RippleDrawable createButtonRippleDrawable(int normalColor, int radiusDp, int rippleColor) {
        GradientDrawable content = new GradientDrawable();
        content.setColor(normalColor);
        content.setCornerRadius(dp(radiusDp));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(dp(radiusDp));
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    private View buildPermissionBanner() {
        LinearLayout card = createImportCard(dp(16));

        StorageHealthChecker.StorageAuditSummary audit = StorageHealthChecker.auditStorage(
                this,
                prefs != null ? prefs.getStringSet("saved_folders", new HashSet<>()) : Collections.emptySet()
        );
        boolean hasPermission = audit.getHasAllFilesPermission();

        boolean hasIssues = !hasPermission
                || audit.getRevokedOrBlockedCount() > 0
                || audit.getUnavailableDriveCount() > 0;
        if (!hasIssues) {
            card.setVisibility(View.GONE);
            return card;
        }

        LinearLayout headingRow = new LinearLayout(this);
        headingRow.setOrientation(LinearLayout.HORIZONTAL);
        headingRow.setGravity(Gravity.CENTER_VERTICAL);
        headingRow.addView(createCardHeading("STORAGE ACCESS"), new LinearLayout.LayoutParams(0, -2, 1.0f));
        headingRow.addView(createStatusText(hasPermission ? "ACTION NEEDED" : "MISSING", UiStyle.COLOR_WARNING));
        card.addView(headingRow);

        if (!hasPermission) {
            TextView warnTitle = new TextView(this);
            warnTitle.setText("Storage Access Required");
            warnTitle.setTextSize(13f);
            warnTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            warnTitle.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
            warnTitle.setPadding(0, dp(8), 0, 0);
            card.addView(warnTitle);

            TextView warnDesc = new TextView(this);
            warnDesc.setText("Grant All-Files Access so Jellyfin can read media on device storage.");
            warnDesc.setTextSize(11f);
            warnDesc.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
            warnDesc.setPadding(0, dp(3), 0, dp(12));
            card.addView(warnDesc);

            Button grantBtn = createPrimaryWhiteButton("GRANT ALL-FILES ACCESS");
            grantBtn.setOnClickListener(v -> requestStoragePermission());
            card.addView(grantBtn, new LinearLayout.LayoutParams(-1, dp(44)));
        }

        if (audit.getRevokedOrBlockedCount() > 0 || audit.getUnavailableDriveCount() > 0) {
            StringBuilder alertMsg = new StringBuilder();
            if (audit.getUnavailableDriveCount() > 0) {
                alertMsg.append(audit.getUnavailableDriveCount())
                        .append(" saved folder(s) on unavailable drive. ");
            }
            if (audit.getRevokedOrBlockedCount() > 0) {
                alertMsg.append(audit.getRevokedOrBlockedCount())
                        .append(" saved folder(s) blocked or missing permission.");
            }
            TextView folderAlert = new TextView(this);
            folderAlert.setText(alertMsg.toString().trim());
            folderAlert.setTextSize(10.5f);
            folderAlert.setTextColor(UiStyle.COLOR_WARNING);
            folderAlert.setPadding(0, dp(8), 0, 0);
            card.addView(folderAlert);
        }

        return card;
    }

    private void syncLibrariesTopMargin() {
        if (librariesCard == null || !(librariesCard.getLayoutParams() instanceof LinearLayout.LayoutParams)) {
            return;
        }
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) librariesCard.getLayoutParams();
        lp.topMargin = (permissionBanner != null && permissionBanner.getVisibility() == View.VISIBLE) ? dp(14) : 0;
        librariesCard.setLayoutParams(lp);
    }

    private View buildLibrariesCard() {
        LinearLayout card = createImportCard(dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(14);
        card.setLayoutParams(lp);

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.addView(createCardHeading("JELLYFIN LIBRARIES"), new LinearLayout.LayoutParams(0, -2, 1.0f));
        librariesStatusBadge = createStatusText("CHECKING", UiStyle.COLOR_MUTED_TEXT);
        headerRow.addView(librariesStatusBadge);
        card.addView(headerRow);

        librariesHintTv = new TextView(this);
        librariesHintTv.setTextSize(10.5f);
        librariesHintTv.setTypeface(Typeface.MONOSPACE);
        librariesHintTv.setTextColor(UiStyle.COLOR_MUTED_TEXT);
        librariesHintTv.setPadding(0, dp(4), 0, 0);
        librariesHintTv.setVisibility(View.GONE);
        card.addView(librariesHintTv);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(-1, -2);
        actLp.topMargin = dp(12);
        actionRow.setLayoutParams(actLp);

        Button btnAddLib = createPrimaryWhiteButton("+ ADD LIBRARY");
        btnAddLib.setLetterSpacing(0.05f);
        btnAddLib.setOnClickListener(v -> showAddLibraryDialog());
        actionRow.addView(btnAddLib, new LinearLayout.LayoutParams(0, dp(44), 1.0f));

        btnSyncPendingLibraries = createSecondaryButtonFilled("SYNC NOW", COLOR_CONTROL_DARK, 0xFFFACC15);
        btnSyncPendingLibraries.setVisibility(View.GONE);
        btnSyncPendingLibraries.setOnClickListener(v -> syncPendingLibrariesNow());
        LinearLayout.LayoutParams syncLp = new LinearLayout.LayoutParams(dp(106), dp(44));
        syncLp.leftMargin = dp(8);
        actionRow.addView(btnSyncPendingLibraries, syncLp);

        card.addView(actionRow);

        librariesProgressContainer = new LinearLayout(this);
        librariesProgressContainer.setOrientation(LinearLayout.VERTICAL);
        librariesProgressContainer.setVisibility(View.GONE);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(-1, -2);
        prLp.topMargin = dp(10);
        librariesProgressContainer.setLayoutParams(prLp);

        LinearLayout prHead = new LinearLayout(this);
        prHead.setOrientation(LinearLayout.HORIZONTAL);
        prHead.setGravity(Gravity.CENTER_VERTICAL);
        librariesProgressTv = new TextView(this);
        librariesProgressTv.setTextSize(10.5f);
        librariesProgressTv.setTypeface(Typeface.MONOSPACE);
        librariesProgressTv.setTextColor(0xFFFACC15);
        librariesProgressTv.setMaxLines(1);
        librariesProgressTv.setEllipsize(TextUtils.TruncateAt.END);
        prHead.addView(librariesProgressTv, new LinearLayout.LayoutParams(0, -2, 1.0f));
        librariesProgressPctTv = new TextView(this);
        librariesProgressPctTv.setTextSize(10f);
        librariesProgressPctTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        librariesProgressPctTv.setTextColor(0xFFFACC15);
        prHead.addView(librariesProgressPctTv);
        librariesProgressContainer.addView(prHead);

        librariesProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        librariesProgressBar.setMax(100);
        librariesProgressBar.setProgressTintList(ColorStateList.valueOf(0xFFFACC15));
        librariesProgressBar.setIndeterminateTintList(ColorStateList.valueOf(0xFFFACC15));
        librariesProgressBar.setProgressBackgroundTintList(ColorStateList.valueOf(COLOR_CONTROL_DARK));
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(-1, dp(4));
        pbLp.topMargin = dp(5);
        librariesProgressContainer.addView(librariesProgressBar, pbLp);
        card.addView(librariesProgressContainer);

        librariesListContainer = new LinearLayout(this);
        librariesListContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(-1, -2);
        listLp.topMargin = dp(12);
        librariesListContainer.setLayoutParams(listLp);
        card.addView(librariesListContainer);
        return card;
    }

    private void renderLiveLibraryProgress(PendingLibraryStore.LiveScanStatus status) {
        if (librariesProgressContainer == null || isFinishing() || isDestroyed()) return;
        if (status.getActive()) {
            wasLiveScanActive = true;
            librariesProgressContainer.setVisibility(View.VISIBLE);
            librariesProgressTv.setText(status.getMessage().isEmpty() ? "Scanning libraries..." : status.getMessage());
            boolean ind = status.getPercent() <= 0;
            librariesProgressBar.setIndeterminate(ind);
            if (ind) {
                librariesProgressPctTv.setText("...");
            } else {
                int p = Math.max(0, Math.min(100, status.getPercent()));
                librariesProgressBar.setProgress(p);
                librariesProgressPctTv.setText(p + "%");
            }
            if (librariesStatusBadge != null) {
                librariesStatusBadge.setText(status.isSyncingLibs() ? "SYNCING" : "SCANNING");
                librariesStatusBadge.setTextColor(0xFFFACC15);
            }
        } else {
            librariesProgressContainer.setVisibility(View.GONE);
            if (wasLiveScanActive) {
                wasLiveScanActive = false;
                refreshLibrariesAsync();
            }
        }
    }

    private void refreshLibrariesAsync() {
        if (librariesListContainer == null) return;
        new Thread(() -> {
            PendingLibraryStore.LibrariesSnapshot snap = PendingLibraryStore.fetchLibrariesSnapshot(this);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                renderLibrariesSnapshot(snap);
            });
        }, "fishbowl-libs-refresh").start();
    }

    private void syncPendingLibrariesNow() {
        if (librariesStatusBadge != null) {
            librariesStatusBadge.setText("SYNCING");
            librariesStatusBadge.setTextColor(0xFF38BDF8);
        }
        if (btnSyncPendingLibraries != null) {
            btnSyncPendingLibraries.setEnabled(false);
        }
        new Thread(() -> {
            PendingLibraryStore.SyncSummary summary =
                    PendingLibraryStore.syncPendingAndAutoScan(this, true, "manual_sync");
            PendingLibraryStore.LibrariesSnapshot snap = PendingLibraryStore.fetchLibrariesSnapshot(this);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (btnSyncPendingLibraries != null) btnSyncPendingLibraries.setEnabled(true);
                renderLibrariesSnapshot(snap);
                if (!summary.getServerOnline()) {
                    Toast.makeText(this, "Start the Jellyfin server to sync pending libraries.", Toast.LENGTH_LONG).show();
                } else {
                    String msg = "Synced " + (summary.getSyncedAdds() + summary.getSyncedRemoves())
                            + " change(s)" + (summary.getScanStarted() ? " · Library scan started" : "");
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                }
            });
        }, "fishbowl-libs-sync").start();
    }

    private void renderLibrariesSnapshot(PendingLibraryStore.LibrariesSnapshot snap) {
        if (librariesListContainer == null) return;
        librariesListContainer.removeAllViews();

        if (librariesStatusBadge != null) {
            if (snap.getServerOnline()) {
                librariesStatusBadge.setText(snap.getPendingOps().isEmpty() ? "ONLINE" : snap.getPendingOps().size() + " PENDING");
                librariesStatusBadge.setTextColor(snap.getPendingOps().isEmpty() ? 0xFF22C55E : 0xFFFACC15);
            } else {
                librariesStatusBadge.setText(snap.getPendingOps().isEmpty() ? "OFFLINE" : snap.getPendingOps().size() + " QUEUED");
                librariesStatusBadge.setTextColor(snap.getPendingOps().isEmpty() ? UiStyle.COLOR_MUTED_TEXT : 0xFFFACC15);
            }
        }
        if (librariesHintTv != null) {
            if (!snap.getServerOnline() && !snap.getMessage().isEmpty()) {
                librariesHintTv.setText(snap.getMessage());
                librariesHintTv.setTextColor(snap.getPendingOps().isEmpty() ? UiStyle.COLOR_MUTED_TEXT : 0xFFFACC15);
                librariesHintTv.setVisibility(View.VISIBLE);
            } else {
                librariesHintTv.setVisibility(View.GONE);
            }
        }
        if (btnSyncPendingLibraries != null) {
            btnSyncPendingLibraries.setVisibility(
                    (snap.getServerOnline() && !snap.getPendingOps().isEmpty()) ? View.VISIBLE : View.GONE
            );
        }

        int renderedCount = 0;
        Set<String> pendingRemovedNames = new HashSet<>();
        for (PendingLibraryStore.PendingLibraryOp op : snap.getPendingOps()) {
            if (PendingLibraryStore.OP_REMOVE.equals(op.getOp())) {
                pendingRemovedNames.add(op.getName().toLowerCase());
            }
        }

        // Group pending ADD ops by library name so multi-path additions display cleanly together.
        java.util.LinkedHashMap<String, List<PendingLibraryStore.PendingLibraryOp>> pendingAddsByName =
                new java.util.LinkedHashMap<>();
        List<PendingLibraryStore.PendingLibraryOp> standaloneOps = new ArrayList<>();
        for (PendingLibraryStore.PendingLibraryOp op : snap.getPendingOps()) {
            if (PendingLibraryStore.OP_ADD.equals(op.getOp())) {
                String k = op.getName().toLowerCase();
                List<PendingLibraryStore.PendingLibraryOp> group = pendingAddsByName.get(k);
                if (group == null) {
                    group = new ArrayList<>();
                    pendingAddsByName.put(k, group);
                }
                group.add(op);
            } else {
                standaloneOps.add(op);
            }
        }

        for (JellyfinApiClient.VirtualFolderInfo lib : snap.getLiveLibraries()) {
            renderedCount++;
            String key = lib.getName().toLowerCase();
            boolean pendingRemove = pendingRemovedNames.contains(key);
            List<PendingLibraryStore.PendingLibraryOp> extraAdds = pendingAddsByName.remove(key);
            librariesListContainer.addView(buildLiveLibraryRow(lib, snap, pendingRemove, extraAdds));
        }

        for (List<PendingLibraryStore.PendingLibraryOp> group : pendingAddsByName.values()) {
            renderedCount++;
            librariesListContainer.addView(buildPendingLibraryGroupRow(group));
        }

        for (PendingLibraryStore.PendingLibraryOp op : standaloneOps) {
            if (PendingLibraryStore.OP_REMOVE_PATH.equals(op.getOp())) {
                renderedCount++;
                librariesListContainer.addView(buildPendingLibraryRow(op));
            }
        }

        if (renderedCount == 0) {
            TextView empty = new TextView(this);
            empty.setText("No libraries added yet.");
            empty.setTextSize(11f);
            empty.setTextColor(UiStyle.COLOR_MUTED_TEXT);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(12), dp(14), dp(12), dp(14));
            empty.setBackground(createRoundedBackground(0xFF131316, Color.argb(14, 255, 255, 255), dp(10)));
            librariesListContainer.addView(empty);
        }
    }

    private LinearLayout createLibraryInsetCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(12), dp(12), dp(12));
        card.setBackground(createRoundedBackground(0xFF131316, Color.argb(16, 255, 255, 255), dp(10)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(10);
        card.setLayoutParams(lp);
        return card;
    }

    private View buildPathChipRow(String pathText, int dotColor, boolean removable, Runnable onRemove) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setBackground(createRoundedBackground(0xFF0A0A0C, Color.argb(12, 255, 255, 255), dp(8)));
        chip.setPadding(dp(10), dp(7), removable ? dp(6) : dp(10), dp(7));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(6);
        chip.setLayoutParams(lp);

        View dot = new View(this);
        dot.setBackground(UiStyle.roundedDrawable(dotColor, dp(3)));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(5), dp(5));
        dotLp.rightMargin = dp(8);
        chip.addView(dot, dotLp);

        TextView pTv = new TextView(this);
        pTv.setText(pathText);
        pTv.setTextSize(10.5f);
        pTv.setTypeface(Typeface.MONOSPACE);
        pTv.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        pTv.setMaxLines(2);
        pTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        chip.addView(pTv, new LinearLayout.LayoutParams(0, -2, 1.0f));

        if (removable && onRemove != null) {
            Button btnRmPath = createSecondaryButtonFilled("×", COLOR_ELEVATED, UiStyle.COLOR_SECONDARY_TEXT);
            btnRmPath.setTextSize(12f);
            btnRmPath.setOnClickListener(v -> onRemove.run());
            LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(dp(30), dp(28));
            rmLp.leftMargin = dp(6);
            chip.addView(btnRmPath, rmLp);
        }
        return chip;
    }

    private View buildLiveLibraryRow(
            JellyfinApiClient.VirtualFolderInfo lib,
            PendingLibraryStore.LibrariesSnapshot snap,
            boolean pendingRemove,
            List<PendingLibraryStore.PendingLibraryOp> extraPendingAdds
    ) {
        boolean online = snap.getServerOnline();
        LinearLayout row = createLibraryInsetCard();
        int typeColor = collectionTypeColor(lib.getCollectionType());

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        View typeDot = new View(this);
        typeDot.setBackground(UiStyle.roundedDrawable(typeColor, dp(4)));
        LinearLayout.LayoutParams tdLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        tdLp.rightMargin = dp(8);
        top.addView(typeDot, tdLp);

        TextView nameTv = new TextView(this);
        nameTv.setText(lib.getName());
        nameTv.setTextSize(14f);
        nameTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        nameTv.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
        top.addView(nameTv, new LinearLayout.LayoutParams(0, -2, 1.0f));

        String typeLabel = PendingLibraryStore.collectionTypeLabel(lib.getCollectionType());
        TextView typeTv = createStatusText(typeLabel, typeColor);
        typeTv.setTextSize(9.5f);
        top.addView(typeTv);
        row.addView(top);

        List<String> locs = lib.getLocations();
        int extraCount = extraPendingAdds != null ? extraPendingAdds.size() : 0;
        int totalPaths = locs.size() + extraCount;
        TextView countTv = new TextView(this);
        countTv.setText(totalPaths == 1 ? "1 folder linked" : totalPaths + " folders linked");
        countTv.setTextSize(10f);
        countTv.setTextColor(UiStyle.COLOR_MUTED_TEXT);
        countTv.setPadding(dp(16), dp(2), 0, dp(2));
        row.addView(countTv);

        if (locs.isEmpty() && extraCount == 0) {
            TextView noneTv = new TextView(this);
            noneTv.setText("No folder linked");
            noneTv.setTextSize(10.5f);
            noneTv.setTextColor(UiStyle.COLOR_MUTED_TEXT);
            noneTv.setPadding(0, dp(6), 0, dp(2));
            row.addView(noneTv);
        } else {
            for (String loc : locs) {
                File f = new File(loc);
                int dotColor = !f.exists() ? 0xFFF43F5E : (f.canRead() ? 0xFF22C55E : 0xFFFACC15);
                row.addView(buildPathChipRow(
                        loc,
                        dotColor,
                        locs.size() > 1 && !pendingRemove,
                        () -> confirmRemovePathFromLibrary(lib.getName(), loc)
                ));
            }
            if (extraPendingAdds != null) {
                for (PendingLibraryStore.PendingLibraryOp op : extraPendingAdds) {
                    row.addView(buildPathChipRow(
                            op.getPath() + " (Pending)",
                            0xFFFACC15,
                            true,
                            () -> {
                                PendingLibraryStore.removePendingOp(this, op.getId());
                                refreshLibrariesAsync();
                            }
                    ));
                }
            }
        }

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(0, dp(10), 0, 0);

        String statusLabel = pendingRemove
                ? "PENDING REMOVE"
                : (online ? "SYNCED" : (snap.getLoadedFromDisk() ? "ON DISK" : "CACHED"));
        int statusColor = pendingRemove
                ? 0xFFF43F5E
                : (online ? 0xFF22C55E : UiStyle.COLOR_MUTED_TEXT);
        TextView stateTv = createStatusText(statusLabel, statusColor);
        stateTv.setTextSize(9.5f);
        bottom.addView(stateTv, new LinearLayout.LayoutParams(0, -2, 1.0f));

        if (!pendingRemove) {
            Button btnAddPath = createSecondaryButtonFilled("+ FOLDER", COLOR_CONTROL_DARK, UiStyle.COLOR_PRIMARY_TEXT);
            btnAddPath.setTextSize(10f);
            btnAddPath.setOnClickListener(v -> showAddFoldersToLibraryDialog(lib));
            bottom.addView(btnAddPath, new LinearLayout.LayoutParams(dp(92), dp(34)));

            View gap = new View(this);
            bottom.addView(gap, new LinearLayout.LayoutParams(dp(6), 1));

            Button btnRemove = createSecondaryButtonFilled("REMOVE", 0xFF2D151B, 0xFFF43F5E);
            btnRemove.setTextSize(10f);
            btnRemove.setOnClickListener(v -> confirmRemoveLibrary(lib.getName()));
            bottom.addView(btnRemove, new LinearLayout.LayoutParams(dp(82), dp(34)));
        }
        row.addView(bottom);
        return row;
    }

    private View buildPendingLibraryGroupRow(List<PendingLibraryStore.PendingLibraryOp> group) {
        PendingLibraryStore.PendingLibraryOp first = group.get(0);
        LinearLayout row = createLibraryInsetCard();
        int typeColor = collectionTypeColor(first.getCollectionType());

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        View typeDot = new View(this);
        typeDot.setBackground(UiStyle.roundedDrawable(typeColor, dp(4)));
        LinearLayout.LayoutParams tdLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        tdLp.rightMargin = dp(8);
        top.addView(typeDot, tdLp);

        TextView nameTv = new TextView(this);
        nameTv.setText(first.getName());
        nameTv.setTextSize(14f);
        nameTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        nameTv.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
        top.addView(nameTv, new LinearLayout.LayoutParams(0, -2, 1.0f));

        TextView typeTv = createStatusText(PendingLibraryStore.collectionTypeLabel(first.getCollectionType()), typeColor);
        typeTv.setTextSize(9.5f);
        top.addView(typeTv);
        row.addView(top);

        for (PendingLibraryStore.PendingLibraryOp op : group) {
            row.addView(buildPathChipRow(
                    op.getPath(),
                    0xFFFACC15,
                    true,
                    () -> {
                        PendingLibraryStore.removePendingOp(this, op.getId());
                        refreshLibrariesAsync();
                    }
            ));
        }

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(0, dp(10), 0, 0);

        TextView statusTv = createStatusText("PENDING SYNC", 0xFFFACC15);
        statusTv.setTextSize(9.5f);
        bottom.addView(statusTv, new LinearLayout.LayoutParams(0, -2, 1.0f));

        Button btnAddMore = createSecondaryButtonFilled("+ FOLDER", COLOR_CONTROL_DARK, UiStyle.COLOR_PRIMARY_TEXT);
        btnAddMore.setTextSize(10f);
        btnAddMore.setOnClickListener(v -> showAddLibraryDialogPrefilled(first.getName(), first.getCollectionType()));
        bottom.addView(btnAddMore, new LinearLayout.LayoutParams(dp(92), dp(34)));
        row.addView(bottom);
        return row;
    }

    private View buildPendingLibraryRow(PendingLibraryStore.PendingLibraryOp op) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(9), 0, dp(9));

        boolean isAdd = PendingLibraryStore.OP_ADD.equals(op.getOp());
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView nameTv = new TextView(this);
        nameTv.setText(op.getName());
        nameTv.setTextSize(13f);
        nameTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        nameTv.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
        top.addView(nameTv, new LinearLayout.LayoutParams(0, -2, 1.0f));

        TextView statusTv = createStatusText(isAdd ? "PENDING SYNC" : "PENDING REMOVE", isAdd ? 0xFFFACC15 : 0xFFF43F5E);
        statusTv.setTextSize(9.5f);
        top.addView(statusTv);
        row.addView(top);

        if (isAdd) {
            TextView detailTv = new TextView(this);
            detailTv.setText(PendingLibraryStore.collectionTypeLabel(op.getCollectionType()) + " · " + op.getPath());
            detailTv.setTextSize(10.5f);
            detailTv.setTypeface(Typeface.MONOSPACE);
            detailTv.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
            detailTv.setPadding(0, dp(3), 0, dp(6));
            row.addView(detailTv);
        }

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);

        TextView noteTv = new TextView(this);
        noteTv.setText("Will sync & scan automatically when server starts");
        noteTv.setTextSize(10f);
        noteTv.setTextColor(UiStyle.COLOR_MUTED_TEXT);
        bottom.addView(noteTv, new LinearLayout.LayoutParams(0, -2, 1.0f));

        Button btnCancel = createSecondaryButtonFilled("CANCEL", COLOR_ELEVATED, UiStyle.COLOR_SECONDARY_TEXT);
        btnCancel.setTextSize(9.5f);
        btnCancel.setOnClickListener(v -> {
            PendingLibraryStore.removePendingOp(this, op.getId());
            refreshLibrariesAsync();
        });
        bottom.addView(btnCancel, new LinearLayout.LayoutParams(dp(74), dp(30)));
        row.addView(bottom);
        return row;
    }

    private int collectionTypeColor(String rawType) {
        String norm = PendingLibraryStore.normalizeCollectionType(rawType);
        switch (norm) {
            case "movies": return 0xFFC084FC;
            case "tvshows": return 0xFF60A5FA;
            case "music": return 0xFF2DD4BF;
            case "homevideos": return 0xFFFB923C;
            case "books": return 0xFFF472B6;
            case "musicvideos": return 0xFFFACC15;
            default: return 0xFF818CF8;
        }
    }

    private void showAddLibraryDialog() {
        String smartPath = resolveInitialDialogFolder(activeSelectedPath, guessCollectionTypeFromPath(activeSelectedPath));
        showAddLibraryDialogInternal(null, guessCollectionTypeFromPath(smartPath), smartPath);
    }

    private void showAddLibraryDialogPrefilled(String name, String collectionType) {
        String suggested = suggestedFolderForType(collectionType);
        showAddLibraryDialogInternal(name, collectionType, suggested);
    }

    private void showAddFoldersToLibraryDialog(JellyfinApiClient.VirtualFolderInfo lib) {
        String suggested = suggestedFolderForType(lib.getCollectionType());
        showAddLibraryDialogInternal(lib.getName(), lib.getCollectionType(), suggested);
    }

    private String resolveInitialDialogFolder(String candidate, String type) {
        String norm = candidate != null ? StorageDriveHelper.normalizeStoragePath(candidate.trim()) : "";
        if (norm.isEmpty() || "/storage/emulated/0".equals(norm) || "/sdcard".equals(norm)) {
            return suggestedFolderForType(type);
        }
        return norm;
    }

    private void showAddLibraryDialogInternal(String fixedName, String initialType, String initialPath) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);

        final String[] types = {"movies", "tvshows", "music", "homevideos", "books", "mixed"};
        final String[] labels = {"Movies", "TV Shows", "Music", "Home Videos", "Books", "Mixed"};
        final String[] selectedType = {PendingLibraryStore.normalizeCollectionType(initialType)};
        final boolean[] nameManuallyEdited = {fixedName != null};
        final Button[] typeButtons = new Button[types.length];
        final List<String> addedPaths = new ArrayList<>();
        if (fixedName == null && initialPath != null && !initialPath.trim().isEmpty()) {
            addedPaths.add(StorageDriveHelper.normalizeStoragePath(initialPath.trim()));
        }

        final EditText nameInput = createOledEditText(fixedName != null ? fixedName : defaultLibraryNameForType(selectedType[0]));
        nameInput.setHint("Library name (e.g. Movies)");
        nameInput.setSingleLine(true);
        if (fixedName != null) {
            nameInput.setEnabled(false);
            nameInput.setAlpha(0.75f);
        }

        final EditText pathInput = createOledEditText(fixedName != null ? (initialPath != null ? initialPath : "") : "");
        pathInput.setHint("/storage/emulated/0/FishbowlMedia/Movies");
        pathInput.setSingleLine(true);
        pathInput.setTypeface(Typeface.MONOSPACE);

        final TextView lblFolders = createCardHeading("LINKED FOLDERS (" + addedPaths.size() + ")");
        final LinearLayout foldersList = new LinearLayout(this);
        foldersList.setOrientation(LinearLayout.VERTICAL);

        final Runnable[] renderFoldersRef = new Runnable[1];
        renderFoldersRef[0] = () -> {
            lblFolders.setText("LINKED FOLDERS (" + addedPaths.size() + ")");
            foldersList.removeAllViews();
            if (addedPaths.isEmpty()) {
                TextView emptyTv = new TextView(this);
                emptyTv.setText(fixedName != null ? "Add one or more folders to link to this library." : "No folders added yet.");
                emptyTv.setTextSize(10.5f);
                emptyTv.setTextColor(UiStyle.COLOR_MUTED_TEXT);
                emptyTv.setPadding(0, dp(2), 0, dp(4));
                foldersList.addView(emptyTv);
                return;
            }
            for (int i = 0; i < addedPaths.size(); i++) {
                final String p = addedPaths.get(i);
                LinearLayout pRow = new LinearLayout(this);
                pRow.setOrientation(LinearLayout.HORIZONTAL);
                pRow.setGravity(Gravity.CENTER_VERTICAL);
                pRow.setBackground(createRoundedBackground(COLOR_ELEVATED, COLOR_BORDER, dp(8)));
                pRow.setPadding(dp(10), dp(6), dp(6), dp(6));
                LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(-1, -2);
                prLp.bottomMargin = dp(6);
                pRow.setLayoutParams(prLp);

                TextView tv = new TextView(this);
                tv.setText(p);
                tv.setTextSize(10.5f);
                tv.setTypeface(Typeface.MONOSPACE);
                tv.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
                tv.setMaxLines(2);
                tv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                pRow.addView(tv, new LinearLayout.LayoutParams(0, -2, 1.0f));

                Button rm = createSecondaryButtonFilled("×", COLOR_CONTROL_DARK, UiStyle.COLOR_PRIMARY_TEXT);
                rm.setOnClickListener(v -> {
                    addedPaths.remove(p);
                    renderFoldersRef[0].run();
                });
                pRow.addView(rm, new LinearLayout.LayoutParams(dp(28), dp(28)));
                foldersList.addView(pRow);
            }
        };

        if (fixedName == null) {
            TextView lblType = createCardHeading("TYPE");
            lblType.setPadding(0, 0, 0, dp(6));
            form.addView(lblType);

            HorizontalScrollView typeScroll = new HorizontalScrollView(this);
            typeScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout typeRow = new LinearLayout(this);
            typeRow.setOrientation(LinearLayout.HORIZONTAL);

            Runnable refreshTypeButtons = () -> {
                for (int i = 0; i < types.length; i++) {
                    boolean active = types[i].equals(selectedType[0]);
                    typeButtons[i].setTextColor(active ? Color.BLACK : UiStyle.COLOR_PRIMARY_TEXT);
                    typeButtons[i].setBackground(createRoundedBackground(
                            active ? Color.WHITE : COLOR_ELEVATED,
                            active ? 0 : COLOR_BORDER,
                            dp(8)
                    ));
                }
            };

            for (int i = 0; i < types.length; i++) {
                final int idx = i;
                Button tb = createSecondaryButtonFilled(labels[i], COLOR_ELEVATED, UiStyle.COLOR_PRIMARY_TEXT);
                tb.setTextSize(10f);
                tb.setPadding(dp(12), 0, dp(12), 0);
                tb.setOnClickListener(v -> {
                    String prevDefault = suggestedFolderForType(selectedType[0]);
                    selectedType[0] = types[idx];
                    if (!nameManuallyEdited[0]) {
                        nameInput.setText(labels[idx]);
                    }
                    String suggested = suggestedFolderForType(types[idx]);
                    if (addedPaths.size() == 1 && addedPaths.get(0).equalsIgnoreCase(prevDefault) && suggested != null) {
                        addedPaths.set(0, suggested);
                        renderFoldersRef[0].run();
                    } else if (suggested != null) {
                        pathInput.setText(suggested);
                    }
                    refreshTypeButtons.run();
                });
                typeButtons[i] = tb;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(34));
                lp.rightMargin = dp(6);
                typeRow.addView(tb, lp);
            }
            refreshTypeButtons.run();
            typeScroll.addView(typeRow);
            form.addView(typeScroll);

            TextView lblName = createCardHeading("LIBRARY NAME");
            lblName.setPadding(0, dp(12), 0, dp(6));
            form.addView(lblName);
            form.addView(nameInput);
        }

        lblFolders.setPadding(0, dp(12), 0, dp(6));
        form.addView(lblFolders);
        form.addView(foldersList);
        renderFoldersRef[0].run();

        TextView lblAddPath = createCardHeading("ADD FOLDER PATH");
        lblAddPath.setPadding(0, dp(6), 0, dp(6));
        form.addView(lblAddPath);

        LinearLayout addRow = new LinearLayout(this);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        addRow.setGravity(Gravity.CENTER_VERTICAL);
        addRow.addView(pathInput, new LinearLayout.LayoutParams(0, -2, 1.0f));

        Button btnAddPath = createSecondaryButtonFilled("+ ADD", COLOR_CONTROL_DARK, UiStyle.COLOR_PRIMARY_TEXT);
        btnAddPath.setTextSize(10f);
        btnAddPath.setOnClickListener(v -> {
            String raw = pathInput.getText() != null ? pathInput.getText().toString().trim() : "";
            if (raw.isEmpty()) return;
            String norm = StorageDriveHelper.normalizeStoragePath(raw);
            if (!addedPaths.contains(norm)) {
                addedPaths.add(norm);
                renderFoldersRef[0].run();
            }
            pathInput.setText("");
        });
        LinearLayout.LayoutParams addBtnLp = new LinearLayout.LayoutParams(dp(70), dp(40));
        addBtnLp.leftMargin = dp(6);
        addRow.addView(btnAddPath, addBtnLp);
        form.addView(addRow);

        // Quick browse button to pick additional folders via SAF directly into the list
        Button btnBrowseFolder = createSecondaryButtonFilled("BROWSE FOLDER (SAF)", COLOR_ELEVATED, UiStyle.COLOR_SECONDARY_TEXT);
        btnBrowseFolder.setTextSize(10f);
        btnBrowseFolder.setOnClickListener(v -> {
            pendingPickedFolderCallback = picked -> {
                if (!addedPaths.contains(picked)) {
                    addedPaths.add(picked);
                    renderFoldersRef[0].run();
                }
            };
            openFolderPicker();
        });
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(-1, dp(36));
        brLp.topMargin = dp(8);
        form.addView(btnBrowseFolder, brLp);

        boolean isRunning = JellyfinController.getInstance().getState() == JellyfinController.State.RUNNING;
        TextView note = new TextView(this);
        note.setText(isRunning
                ? "Server online. Changes apply and scan immediately."
                : "Server offline. Changes save now and sync automatically on start.");
        note.setTextSize(10.5f);
        note.setTextColor(isRunning ? 0xFF22C55E : 0xFFFACC15);
        note.setPadding(0, dp(10), 0, 0);
        form.addView(note);

        ScrollView dlgScroll = new ScrollView(this);
        dlgScroll.setVerticalScrollBarEnabled(false);
        dlgScroll.addView(form);

        UiStyle.showOledDialog(
                this,
                fixedName != null ? "Add Folders to " + fixedName : "Add Jellyfin Library",
                "Multi-Path Library Setup",
                dlgScroll,
                fixedName != null ? "SAVE FOLDERS" : "ADD LIBRARY",
                Color.WHITE,
                () -> {
                    String typed = pathInput.getText() != null ? pathInput.getText().toString().trim() : "";
                    if (!typed.isEmpty()) {
                        String norm = StorageDriveHelper.normalizeStoragePath(typed);
                        if (!addedPaths.contains(norm)) addedPaths.add(norm);
                    }
                    String libName = fixedName != null ? fixedName : (nameInput.getText() != null ? nameInput.getText().toString().trim() : "");
                    String libType = selectedType[0];
                    List<String> finalPaths = new ArrayList<>(addedPaths);
                    new Thread(() -> {
                        PendingLibraryStore.LibraryActionResult res =
                                PendingLibraryStore.addOrQueueLibraryPaths(this, libName, libType, finalPaths);
                        PendingLibraryStore.LibrariesSnapshot snap = PendingLibraryStore.fetchLibrariesSnapshot(this);
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            Toast.makeText(this, res.getMessage(), Toast.LENGTH_LONG).show();
                            renderLibrariesSnapshot(snap);
                        });
                    }, "fishbowl-add-lib").start();
                },
                "CANCEL",
                () -> pendingPickedFolderCallback = null
        );
    }

    private void confirmRemovePathFromLibrary(String libName, String path) {
        TextView msg = new TextView(this);
        msg.setText("Unlink this folder from \"" + libName + "\"?\n\n" + path + "\n\nFiles on disk will NOT be deleted.");
        msg.setTextSize(11.5f);
        msg.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        UiStyle.showOledDialog(
                this,
                "Remove Folder Path",
                libName,
                msg,
                "REMOVE",
                UiStyle.COLOR_DANGER,
                () -> new Thread(() -> {
                    PendingLibraryStore.LibraryActionResult res =
                            PendingLibraryStore.removeOrQueuePathFromLibrary(this, libName, path);
                    PendingLibraryStore.LibrariesSnapshot snap = PendingLibraryStore.fetchLibrariesSnapshot(this);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        Toast.makeText(this, res.getMessage(), Toast.LENGTH_LONG).show();
                        renderLibrariesSnapshot(snap);
                    });
                }, "fishbowl-rm-path").start(),
                "CANCEL",
                null
        );
    }

    private void confirmRemoveLibrary(String name) {
        TextView msg = new TextView(this);
        msg.setText("Remove library \"" + name + "\" from Jellyfin?\n\nYour media files on disk will NOT be deleted.");
        msg.setTextSize(12f);
        msg.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        UiStyle.showOledDialog(
                this,
                "Remove Library",
                name,
                msg,
                "REMOVE",
                UiStyle.COLOR_DANGER,
                () -> new Thread(() -> {
                    PendingLibraryStore.LibraryActionResult res =
                            PendingLibraryStore.removeOrQueueLibrary(this, name);
                    PendingLibraryStore.LibrariesSnapshot snap = PendingLibraryStore.fetchLibrariesSnapshot(this);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        Toast.makeText(this, res.getMessage(), Toast.LENGTH_LONG).show();
                        renderLibrariesSnapshot(snap);
                    });
                }, "fishbowl-del-lib").start(),
                "CANCEL",
                null
        );
    }

    private String guessCollectionTypeFromPath(String path) {
        if (path == null) return "movies";
        String lower = path.toLowerCase();
        if (lower.contains("/tv") || lower.contains("series") || lower.contains("shows")) return "tvshows";
        if (lower.contains("music")) return "music";
        if (lower.contains("book")) return "books";
        return "movies";
    }

    private String defaultLibraryNameForType(String type) {
        switch (PendingLibraryStore.normalizeCollectionType(type)) {
            case "tvshows": return "TV Shows";
            case "music": return "Music";
            case "homevideos": return "Home Videos";
            case "books": return "Books";
            case "mixed": return "Mixed";
            default: return "Movies";
        }
    }

    private String suggestedFolderForType(String type) {
        try {
            MediaStorageManager mgr = MediaStorageManager.getInstance(this);
            switch (PendingLibraryStore.normalizeCollectionType(type)) {
                case "movies": return mgr.getMoviesDir().getAbsolutePath();
                case "tvshows": return mgr.getTvDir().getAbsolutePath();
                case "music": return mgr.getMusicDir().getAbsolutePath();
                default: return activeSelectedPath;
            }
        } catch (Throwable ignored) {
            return activeSelectedPath;
        }
    }

    private void refreshUI() {
        if (permissionBanner != null && permissionBanner.getParent() instanceof LinearLayout) {
            LinearLayout parent = (LinearLayout) permissionBanner.getParent();
            int idx = parent.indexOfChild(permissionBanner);
            if (idx >= 0) {
                parent.removeViewAt(idx);
                permissionBanner = buildPermissionBanner();
                parent.addView(permissionBanner, idx);
            }
        }
        syncLibrariesTopMargin();
        updateActivePathVerification();
        renderDrives();
        renderSavedFolders();
        refreshLibrariesAsync();
    }

    private void updateActivePathVerification() {
        if (activePathText != null) {
            activePathText.setText(activeSelectedPath);
        }
        if (activePathStatus == null) return;

        StorageDriveHelper.PathVerification ver = StorageDriveHelper.verifyPath(this, activeSelectedPath);
        if (ver.isSafVerified && !ver.posixAccessible) {
            activePathStatus.setText("USB blocked for native Jellyfin (" + ver.mediaFileCount + " files visible via SAF only)");
            activePathStatus.setTextColor(UiStyle.COLOR_DANGER);
        } else if (ver.isAppSpecific && ver.posixAccessible) {
            activePathStatus.setText("Ready (App Data) · " + ver.mediaFileCount + " media file(s)");
            activePathStatus.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        } else if (!ver.exists) {
            activePathStatus.setText("Folder not found on disk");
            activePathStatus.setTextColor(UiStyle.COLOR_WARNING);
        } else if (ver.hasPermissionError || !ver.canRead || !ver.posixAccessible) {
            activePathStatus.setText("Blocked by Android permissions / Scoped Storage");
            activePathStatus.setTextColor(UiStyle.COLOR_DANGER);
        } else if (ver.mediaFileCount == 0) {
            activePathStatus.setText("Empty folder (0 media files found)");
            activePathStatus.setTextColor(UiStyle.COLOR_WARNING);
        } else {
            activePathStatus.setText("Ready · " + ver.mediaFileCount + " media file(s)");
            activePathStatus.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        }
    }

    private void renderDrives() {
        if (drivesContainer == null) return;
        drivesContainer.removeAllViews();

        List<StorageDriveHelper.DriveInfo> drives = StorageDriveHelper.getMountedDrives(this);
        for (int i = 0; i < drives.size(); i++) {
            StorageDriveHelper.DriveInfo drive = drives.get(i);
            LinearLayout block = createImportCard(dp(16));
            LinearLayout.LayoutParams blockLp = new LinearLayout.LayoutParams(-1, -2);
            if (i > 0) blockLp.topMargin = dp(10);
            block.setLayoutParams(blockLp);

            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView driveName = new TextView(this);
            driveName.setText(drive.name);
            driveName.setTextSize(13.5f);
            driveName.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            driveName.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
            topRow.addView(driveName, new LinearLayout.LayoutParams(0, -2, 1.0f));

            String typeStr = drive.isPrimary ? "INTERNAL" : (drive.isRemovable ? "USB" : "DRIVE");
            boolean isInUse = activeSelectedPath != null && activeSelectedPath.startsWith(drive.rootPath);
            topRow.addView(createStatusText(
                    typeStr + " · " + (isInUse ? "ACTIVE" : "MOUNTED"),
                    isInUse ? Color.WHITE : UiStyle.COLOR_MUTED_TEXT
            ));
            block.addView(topRow);

            TextView pathView = new TextView(this);
            pathView.setText(drive.rootPath);
            pathView.setTextSize(11f);
            pathView.setTypeface(Typeface.MONOSPACE);
            pathView.setTextColor(UiStyle.COLOR_MUTED_TEXT);
            pathView.setPadding(0, dp(3), 0, dp(3));
            block.addView(pathView);

            if (drive.totalBytes > 0) {
                long usedBytes = Math.max(0, drive.totalBytes - drive.freeBytes);
                int pctUsed = (int) Math.min(100, Math.round((usedBytes * 100.0) / drive.totalBytes));
                LinearLayout capRow = new LinearLayout(this);
                capRow.setOrientation(LinearLayout.HORIZONTAL);
                capRow.setGravity(Gravity.CENTER_VERTICAL);
                capRow.setPadding(0, dp(4), 0, 0);

                TextView capView = new TextView(this);
                capView.setText(StorageDriveHelper.formatCapacity(drive.freeBytes, drive.totalBytes));
                capView.setTextSize(10.5f);
                capView.setTypeface(Typeface.MONOSPACE);
                capView.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
                capRow.addView(capView, new LinearLayout.LayoutParams(0, -2, 1.0f));

                int pctColor = pctUsed >= 90 ? 0xFFF43F5E : (pctUsed >= 75 ? 0xFFFACC15 : 0xFF22C55E);
                TextView pctTv = createStatusText(pctUsed + "% USED", pctColor);
                pctTv.setTextSize(9.5f);
                capRow.addView(pctTv);
                block.addView(capRow);

                block.addView(createStorageProgressBar(drive.freeBytes, drive.totalBytes));
            }

            if (!drive.mediaFolders.isEmpty()) {
                HorizontalScrollView tabScroll = new HorizontalScrollView(this);
                tabScroll.setHorizontalScrollBarEnabled(false);
                LinearLayout tabRow = new LinearLayout(this);
                tabRow.setOrientation(LinearLayout.HORIZONTAL);
                tabRow.setPadding(0, dp(10), 0, dp(2));

                for (String folder : drive.mediaFolders) {
                    String fullFolder = drive.rootPath + "/" + folder;
                    String displayLabel;
                    if ("FishbowlMedia".equalsIgnoreCase(folder)) {
                        displayLabel = "All Media";
                    } else if (folder.startsWith("FishbowlMedia/")) {
                        displayLabel = folder.substring("FishbowlMedia/".length());
                    } else if (folder.contains("com.fishbowl.app/files")) {
                        displayLabel = "App Data";
                    } else {
                        displayLabel = folder;
                    }
                    View tab = createFolderTab(displayLabel, fullFolder.equalsIgnoreCase(activeSelectedPath));
                    tab.setOnClickListener(v -> setActivePathQuiet(fullFolder, true));
                    tabRow.addView(tab);
                }

                tabScroll.addView(tabRow);
                block.addView(tabScroll);
            }

            // Recessed selected-folder preview inside the drive card so users see exactly what the buttons act on.
            String targetFolder = (activeSelectedPath != null && activeSelectedPath.startsWith(drive.rootPath))
                    ? activeSelectedPath
                    : drive.rootPath;
            StorageDriveHelper.PathVerification ver = StorageDriveHelper.verifyPath(this, targetFolder);
            int pDot = (!ver.exists || ver.hasPermissionError || !ver.canRead)
                    ? 0xFFF43F5E
                    : (ver.mediaFileCount > 0 ? 0xFF22C55E : 0xFFFACC15);
            String pSummary = (!ver.exists)
                    ? targetFolder + " · Missing"
                    : (ver.hasPermissionError || !ver.canRead
                    ? targetFolder + " · Blocked"
                    : targetFolder + " · " + ver.mediaFileCount + " file(s)");
            block.addView(buildPathChipRow(pSummary, pDot, false, null));

            LinearLayout actionsRow = new LinearLayout(this);
            actionsRow.setOrientation(LinearLayout.HORIZONTAL);
            actionsRow.setPadding(0, dp(10), 0, 0);

            Button btnAddLibFromDrive = createSecondaryButtonFilled("+ LIBRARY", COLOR_CONTROL_DARK, UiStyle.COLOR_PRIMARY_TEXT);
            btnAddLibFromDrive.setTextSize(10f);
            btnAddLibFromDrive.setOnClickListener(v -> {
                String guessType = guessCollectionTypeFromPath(targetFolder);
                showAddLibraryDialogInternal(null, guessType, resolveInitialDialogFolder(targetFolder, guessType));
            });
            actionsRow.addView(btnAddLibFromDrive, new LinearLayout.LayoutParams(0, dp(38), 1.0f));

            View btnSpacer = new View(this);
            actionsRow.addView(btnSpacer, new LinearLayout.LayoutParams(dp(6), 1));

            Button btnBrowse = createSecondaryButtonFilled("BROWSE", COLOR_ELEVATED, UiStyle.COLOR_PRIMARY_TEXT);
            btnBrowse.setTextSize(10f);
            btnBrowse.setOnClickListener(v -> openFolderPicker());
            actionsRow.addView(btnBrowse, new LinearLayout.LayoutParams(0, dp(38), 1.0f));

            View btnSpacer2 = new View(this);
            actionsRow.addView(btnSpacer2, new LinearLayout.LayoutParams(dp(6), 1));

            Button btnCopySel = createSecondaryButtonFilled("COPY", COLOR_ELEVATED, UiStyle.COLOR_SECONDARY_TEXT);
            btnCopySel.setTextSize(10f);
            btnCopySel.setOnClickListener(v -> copyPathToClipboard(targetFolder));
            actionsRow.addView(btnCopySel, new LinearLayout.LayoutParams(0, dp(38), 0.85f));

            block.addView(actionsRow);
            drivesContainer.addView(block);
        }
    }

    private void renderSavedFolders() {
        if (savedListContainer == null) return;
        savedListContainer.removeAllViews();

        Set<String> rawSavedSet = prefs.getStringSet("saved_folders", new HashSet<>());
        if (rawSavedSet.isEmpty()) {
            if (savedPathsHeader != null) savedPathsHeader.setVisibility(View.GONE);
            savedListContainer.setVisibility(View.GONE);
            return;
        }
        if (savedPathsHeader != null) savedPathsHeader.setVisibility(View.VISIBLE);
        savedListContainer.setVisibility(View.VISIBLE);

        List<String> list = StorageHealthChecker.deduplicateAndNormalizePaths(rawSavedSet);
        if (list.size() != rawSavedSet.size()) {
            prefs.edit().putStringSet("saved_folders", new LinkedHashSet<>(list)).apply();
        }
        List<StorageDriveHelper.DriveInfo> mountedDrives = StorageDriveHelper.getMountedDrives(this);

        for (int i = 0; i < list.size(); i++) {
            String path = list.get(i);
            LinearLayout cardRow = createImportCard(dp(12));
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
            cardLp.bottomMargin = dp(8);
            cardRow.setLayoutParams(cardLp);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout infoCol = new LinearLayout(this);
            infoCol.setOrientation(LinearLayout.VERTICAL);

            TextView pathTv = new TextView(this);
            pathTv.setText(path);
            pathTv.setTextSize(11.5f);
            pathTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            pathTv.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
            pathTv.setMaxLines(2);
            pathTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            infoCol.addView(pathTv);

            StorageHealthChecker.FolderHealth health = StorageHealthChecker.inspectFolder(this, path, mountedDrives);
            StorageDriveHelper.PathVerification vCheck = StorageDriveHelper.verifyPath(this, path);
            TextView statusTv = new TextView(this);
            statusTv.setTextSize(10.5f);
            if (health.getStatus() == StorageHealthChecker.FolderStatus.DRIVE_UNAVAILABLE) {
                statusTv.setText("Drive unavailable");
                statusTv.setTextColor(UiStyle.COLOR_WARNING);
            } else if (vCheck.isSafVerified && !vCheck.posixAccessible) {
                statusTv.setText(vCheck.mediaFileCount + " files · SAF only (blocked for Jellyfin)");
                statusTv.setTextColor(UiStyle.COLOR_DANGER);
            } else if (vCheck.isAppSpecific && vCheck.posixAccessible) {
                statusTv.setText(vCheck.mediaFileCount + " files · App Data");
                statusTv.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
            } else if (!vCheck.exists) {
                statusTv.setText("Not found on disk");
                statusTv.setTextColor(UiStyle.COLOR_WARNING);
            } else if (health.getStatus() == StorageHealthChecker.FolderStatus.PERMISSION_REVOKED
                    || vCheck.hasPermissionError || !vCheck.canRead || !vCheck.posixAccessible) {
                statusTv.setText("Permission blocked");
                statusTv.setTextColor(UiStyle.COLOR_DANGER);
            } else if (vCheck.mediaFileCount == 0) {
                statusTv.setText("Empty (0 media files)");
                statusTv.setTextColor(UiStyle.COLOR_WARNING);
            } else {
                statusTv.setText(vCheck.mediaFileCount + " media file(s)");
                statusTv.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
            }
            infoCol.addView(statusTv);

            LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0, -2, 1.0f);
            infoLp.rightMargin = dp(8);
            row.addView(infoCol, infoLp);

            Button btnAddLib = createSecondaryButtonFilled("+ LIB", COLOR_CONTROL_DARK, UiStyle.COLOR_PRIMARY_TEXT);
            btnAddLib.setTextSize(9.5f);
            btnAddLib.setOnClickListener(v -> {
                String guessType = guessCollectionTypeFromPath(path);
                showAddLibraryDialogInternal(null, guessType, resolveInitialDialogFolder(path, guessType));
            });
            row.addView(btnAddLib, new LinearLayout.LayoutParams(dp(58), dp(32)));

            View s0 = new View(this);
            row.addView(s0, new LinearLayout.LayoutParams(dp(6), 1));

            Button btnCopy = createSecondaryButtonFilled("COPY", COLOR_ELEVATED, UiStyle.COLOR_SECONDARY_TEXT);
            btnCopy.setTextSize(9.5f);
            btnCopy.setOnClickListener(v -> copyPathToClipboard(path));
            row.addView(btnCopy, new LinearLayout.LayoutParams(dp(56), dp(32)));

            View s1 = new View(this);
            row.addView(s1, new LinearLayout.LayoutParams(dp(6), 1));

            Button btnDel = createSecondaryButton("×", UiStyle.COLOR_SECONDARY_TEXT);
            btnDel.setOnClickListener(v -> removeSavedFolder(path));
            row.addView(btnDel, new LinearLayout.LayoutParams(dp(34), dp(32)));

            savedListContainer.addView(cardRow);
            cardRow.addView(row);
        }
    }

    private void setActivePath(String path, boolean saveHistory) {
        if (path == null || path.trim().isEmpty()) return;
        activeSelectedPath = StorageDriveHelper.normalizeStoragePath(path.trim());
        prefs.edit().putString("last_selected_path", activeSelectedPath).apply();

        if (saveHistory) {
            Set<String> rawSet = prefs.getStringSet("saved_folders", new HashSet<>());
            Set<String> set = new LinkedHashSet<>();
            for (String s : rawSet) {
                set.add(StorageDriveHelper.normalizeStoragePath(s));
            }
            set.add(activeSelectedPath);
            prefs.edit().putStringSet("saved_folders", set).apply();
        }

        updateActivePathVerification();
        renderDrives();
        renderSavedFolders();
        Toast.makeText(this, "Selected path updated", Toast.LENGTH_SHORT).show();
    }

    private void removeSavedFolder(String path) {
        final String normPath = StorageDriveHelper.normalizeStoragePath(path);
        TextView msg = new TextView(this);
        msg.setText("Remove from saved list:\n" + normPath + "\n\nMedia files on disk will not be deleted.");
        msg.setTextSize(12f);
        msg.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        UiStyle.showOledDialog(
                this,
                "Remove Saved Path",
                "Reference Only",
                msg,
                "REMOVE",
                UiStyle.COLOR_DANGER,
                () -> {
                    Set<String> rawSet = prefs.getStringSet("saved_folders", new HashSet<>());
                    Set<String> set = new LinkedHashSet<>();
                    for (String s : rawSet) {
                        String norm = StorageDriveHelper.normalizeStoragePath(s);
                        if (!norm.equalsIgnoreCase(normPath)) {
                            set.add(norm);
                        }
                    }
                    prefs.edit().putStringSet("saved_folders", set).apply();
                    refreshUI();
                    Toast.makeText(this, "Saved path removed.", Toast.LENGTH_SHORT).show();
                },
                "CANCEL",
                null
        );
    }

    private void copyPathToClipboard(String path) {
        final String normalizedPath = StorageDriveHelper.normalizeStoragePath(path);
        StorageDriveHelper.PathVerification ver = StorageDriveHelper.verifyPath(this, normalizedPath);

        if (!ver.exists) {
            showConfirmCopyDialog(
                    "Folder Not Found",
                    "The directory does not exist on disk:\n" + normalizedPath + "\n\nCopy anyway?",
                    () -> doCopy(normalizedPath)
            );
            return;
        }

        if (ver.isSafVerified && !ver.posixAccessible) {
            showWarningWithInternalSwitch(
                    "USB Path Blocked",
                    "SAF Only",
                    "Android Scoped Storage blocks native Jellyfin from reading:\n\n" + normalizedPath +
                            "\n\nUse Internal Storage for native playback.",
                    "COPY ANYWAY",
                    () -> doCopy(normalizedPath)
            );
            return;
        }

        if (ver.hasPermissionError || !ver.canRead || !ver.posixAccessible) {
            showWarningWithInternalSwitch(
                    "Permission Blocked",
                    "Scoped Storage",
                    "Android blocks native Jellyfin from reading:\n\n" + normalizedPath +
                            "\n\nUse Internal Storage (" + getInternalMoviesPath() + ").",
                    "COPY ANYWAY",
                    () -> doCopy(normalizedPath)
            );
            return;
        }

        if (ver.mediaFileCount == 0) {
            showConfirmCopyDialog(
                    "Empty Folder",
                    "No media files were detected in:\n" + normalizedPath + "\n\nCopy path anyway?",
                    () -> doCopy(normalizedPath)
            );
            return;
        }

        doCopy(normalizedPath);
    }

    private void doCopy(String path) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Media Path", path));
        }

        if (btnCopyActivePath != null) {
            UiStyle.applySolidButtonStyle(this, btnCopyActivePath, "COPIED", Color.WHITE, Color.BLACK, true);
            mainHandler.removeCallbacksAndMessages(null);
            mainHandler.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed() && btnCopyActivePath != null) {
                    UiStyle.applySolidButtonStyle(this, btnCopyActivePath, "COPY PATH", Color.WHITE, Color.BLACK, true);
                }
            }, 1800);
        }

        Toast.makeText(this, "Copied: " + path, Toast.LENGTH_SHORT).show();
    }

    private void showCustomPathDialog(String initialPath) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);

        TextView hint = new TextView(this);
        hint.setText("Enter an absolute internal or external path:");
        hint.setTextSize(11.5f);
        hint.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        hint.setPadding(0, 0, 0, dp(8));
        layout.addView(hint);

        final EditText input = createOledEditText(
                initialPath != null ? StorageDriveHelper.normalizeStoragePath(initialPath) : "/storage/emulated/0/"
        );
        input.setSingleLine(true);
        input.setTypeface(Typeface.MONOSPACE);
        input.setSelection(input.getText().length());
        layout.addView(input);

        Button btnBrowseInline = createSecondaryButton("BROWSE WITH SAF INSTEAD", UiStyle.COLOR_PRIMARY_TEXT);
        LinearLayout.LayoutParams browseLp = new LinearLayout.LayoutParams(-1, dp(36));
        browseLp.topMargin = dp(10);
        layout.addView(btnBrowseInline, browseLp);

        TextView tip = new TextView(this);
        tip.setText("Example: /storage/emulated/0/FishbowlMedia/Movies");
        tip.setTextSize(10.5f);
        tip.setTypeface(Typeface.MONOSPACE);
        tip.setTextColor(UiStyle.COLOR_MUTED_TEXT);
        tip.setPadding(0, dp(8), 0, 0);
        layout.addView(tip);

        final android.app.Dialog dialog = UiStyle.showOledDialog(
                this,
                "Change Media Path",
                "Manual Path or SAF Picker",
                layout,
                "USE PATH",
                COLOR_DIALOG_POSITIVE,
                () -> applyManualPath(input.getText().toString().trim()),
                "CANCEL",
                null
        );
        btnBrowseInline.setOnClickListener(v -> {
            dialog.dismiss();
            openFolderPicker();
        });
    }

    private void applyManualPath(String entered) {
        if (entered.isEmpty()) return;
        String path = StorageDriveHelper.normalizeStoragePath(entered);
        if (path.contains("..") || path.contains("\0") || !path.startsWith("/")) {
            Toast.makeText(this, "Invalid storage path. Must be absolute without '..'.", Toast.LENGTH_SHORT).show();
            return;
        }
        File rawDir = new File(path);
        File dir;
        String canonicalPath;
        try {
            dir = rawDir.getCanonicalFile();
            canonicalPath = dir.getCanonicalPath();
        } catch (Throwable t) {
            Toast.makeText(this, "Invalid storage path resolution.", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean isAllowedCanonical = canonicalPath.startsWith("/storage/") ||
                canonicalPath.startsWith("/sdcard") ||
                canonicalPath.startsWith("/data/data/com.fishbowl.app") ||
                canonicalPath.startsWith("/data/user/0/com.fishbowl.app");
        if (!isAllowedCanonical || canonicalPath.contains("\0") || path.contains("..")) {
            Toast.makeText(this, "Invalid storage path. Must be under /storage/ without '..'.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!dir.exists()) {
            try {
                dir.mkdirs();
            } catch (Throwable ignored) {}
        }
        setActivePath(canonicalPath, true);
        refreshUI();
        StorageDriveHelper.PathVerification ver = StorageDriveHelper.verifyPath(this, canonicalPath);
        if (!ver.exists) {
            Toast.makeText(this, "Notice: Directory does not exist on disk.", Toast.LENGTH_SHORT).show();
        } else if (ver.isSafVerified && !ver.posixAccessible) {
            Toast.makeText(this, "Notice: SAF granted, but USB path is blocked for native Jellyfin.", Toast.LENGTH_LONG).show();
        } else if (ver.hasPermissionError || !ver.canRead || !ver.posixAccessible) {
            Toast.makeText(this, "Notice: Android blocks native Jellyfin from reading this path.", Toast.LENGTH_LONG).show();
        } else if (ver.mediaFileCount == 0) {
            Toast.makeText(this, "Selected path has 0 media files.", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "Path selected (" + ver.mediaFileCount + " media files).", Toast.LENGTH_SHORT).show();
        }
    }

    private String getInternalMoviesPath() {
        try {
            File moviesDir = MediaStorageManager.getInstance(this).getMoviesDir();
            if (moviesDir != null) {
                return moviesDir.getAbsolutePath();
            }
        } catch (Throwable ignored) {}
        return MediaStorageManager.DEFAULT_MEDIA_ROOT + "/" + MediaStorageManager.SUB_MOVIES;
    }

    private void showInfoDialog(String title, String subtitle, String message) {
        TextView msg = new TextView(this);
        msg.setText(message);
        msg.setTextSize(12f);
        msg.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        UiStyle.showOledDialog(this, title, subtitle, msg, "OK", COLOR_DIALOG_POSITIVE, null, null, null);
    }

    private void showConfirmCopyDialog(String title, String message, Runnable onCopy) {
        TextView msg = new TextView(this);
        msg.setText(message);
        msg.setTextSize(12f);
        msg.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        UiStyle.showOledDialog(this, title, "Path Check", msg, "COPY ANYWAY", COLOR_DIALOG_POSITIVE, onCopy, "CANCEL", null);
    }

    private void showWarningWithInternalSwitch(
            String title,
            String subtitle,
            String message,
            String posLabel,
            Runnable onPos
    ) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        TextView msg = new TextView(this);
        msg.setText(message);
        msg.setTextSize(12f);
        msg.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        content.addView(msg);

        Button btnSwitch = createPrimaryWhiteButton("USE INTERNAL MOVIES");
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(-1, dp(38));
        swLp.topMargin = dp(12);
        content.addView(btnSwitch, swLp);

        final android.app.Dialog dialog = UiStyle.showOledDialog(
                this,
                title,
                subtitle,
                content,
                posLabel,
                COLOR_DIALOG_POSITIVE,
                onPos,
                "CANCEL",
                null
        );
        btnSwitch.setOnClickListener(v -> {
            dialog.dismiss();
            String internalPath = getInternalMoviesPath();
            setActivePath(internalPath, true);
            doCopy(internalPath);
            refreshUI();
        });
    }

    private void openFolderPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        folderPickerLauncher.launch(intent);
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Throwable e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Throwable ignored) {}
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, 101);
        }
    }

    private EditText createOledEditText(String initialText) {
        EditText et = new EditText(this);
        et.setText(initialText);
        et.setTextSize(12.5f);
        et.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
        et.setHintTextColor(UiStyle.COLOR_MUTED_TEXT);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        et.setBackground(UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                dp(1),
                dp(8)
        ));
        return et;
    }

    private TextView createStatusText(String text, int textColor) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(textColor);
        tv.setTextSize(10.5f);
        tv.setLetterSpacing(0.08f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        return tv;
    }

    private View createFolderTab(String label, boolean isSelected) {
        LinearLayout tab = new LinearLayout(this);
        tab.setOrientation(LinearLayout.VERTICAL);
        tab.setGravity(Gravity.CENTER_HORIZONTAL);
        tab.setPadding(0, dp(4), 0, dp(2));
        tab.setClickable(true);
        tab.setFocusable(true);
        tab.setBackground(UiStyle.rowRippleDrawable(this));

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(12.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", isSelected ? Typeface.BOLD : Typeface.NORMAL));
        tv.setTextColor(isSelected ? Color.WHITE : UiStyle.COLOR_MUTED_TEXT);
        tv.setPadding(dp(2), 0, dp(2), dp(5));
        tab.addView(tv);

        View underline = new View(this);
        underline.setBackgroundColor(isSelected ? Color.WHITE : Color.TRANSPARENT);
        tab.addView(underline, new LinearLayout.LayoutParams(-1, dp(2)));

        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
        p.rightMargin = dp(18);
        tab.setLayoutParams(p);
        return tab;
    }

    private void setActivePathQuiet(String path, boolean saveHistory) {
        if (path == null || path.trim().isEmpty()) return;
        activeSelectedPath = StorageDriveHelper.normalizeStoragePath(path.trim());
        prefs.edit().putString("last_selected_path", activeSelectedPath).apply();
        if (saveHistory) {
            Set<String> rawSet = prefs.getStringSet("saved_folders", new HashSet<>());
            Set<String> set = new LinkedHashSet<>();
            for (String s : rawSet) {
                set.add(StorageDriveHelper.normalizeStoragePath(s));
            }
            set.add(activeSelectedPath);
            prefs.edit().putStringSet("saved_folders", set).apply();
        }
        renderDrives();
        renderSavedFolders();
    }

    private View createStorageProgressBar(long freeBytes, long totalBytes) {
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(UiStyle.roundedDrawable(0xFF1F1F23, dp(3)));
        LinearLayout.LayoutParams pTrack = new LinearLayout.LayoutParams(-1, dp(5));
        pTrack.topMargin = dp(6);
        pTrack.bottomMargin = dp(2);
        track.setLayoutParams(pTrack);

        long usedBytes = Math.max(0, totalBytes - freeBytes);
        float usedRatio = totalBytes > 0 ? (float) usedBytes / totalBytes : 0f;
        usedRatio = Math.max(0.02f, Math.min(1.0f, usedRatio));
        int fillColor = usedRatio >= 0.90f ? 0xFFF43F5E : (usedRatio >= 0.75f ? 0xFFFACC15 : 0xFF22C55E);

        View fill = new View(this);
        fill.setBackground(UiStyle.roundedDrawable(fillColor, dp(3)));
        track.addView(fill, new LinearLayout.LayoutParams(0, -1, usedRatio));

        View empty = new View(this);
        track.addView(empty, new LinearLayout.LayoutParams(0, -1, 1.0f - usedRatio));
        return track;
    }

    private Button createPrimaryWhiteButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(11.5f);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setTextColor(Color.BLACK);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        b.setBackground(createRoundedBackground(Color.WHITE, 0, dp(10)));
        return b;
    }

    private Button createSecondaryButton(String label, int textColor) {
        return createSecondaryButtonFilled(label, COLOR_ELEVATED, textColor);
    }

    private Button createSecondaryButtonFilled(String label, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(11f);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setTextColor(textColor);
        b.setPadding(dp(6), 0, dp(6), 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        b.setBackground(createRoundedBackground(bgColor, COLOR_BORDER, dp(10)));
        return b;
    }

    private int dp(int value) {
        return UiStyle.dp(this, value);
    }
}
