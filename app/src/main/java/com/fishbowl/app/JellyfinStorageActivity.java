package com.fishbowl.app;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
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

import com.fishbowl.app.devices.DisplayProbeActivity;
import com.fishbowl.app.jellyfin.JellyfinApiClient;
import com.fishbowl.app.jellyfin.JellyfinLibrarySync;
import com.fishbowl.app.storage.StorageHealthChecker;
import com.fishbowl.app.ui.UiStyle;

import java.io.File;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Media Storage screen harmonized with Fishbowl's pure-black OLED Home aesthetic.
 * Organized into clear sections: Storage Access, Selected Library Path, Library Sync,
 * Drives, Saved Paths, and Tools (Connected Displays + Clean Orphan Folders).
 */
public final class JellyfinStorageActivity extends AppCompatActivity {

    private static final int COLOR_DIALOG_POSITIVE = 0xFF27272A;

    private SharedPreferences prefs;
    private String activeSelectedPath = MediaStorageManager.DEFAULT_MEDIA_ROOT + "/Movies";

    private TextView syncStatusBadge;
    private TextView syncStatusText;
    private TextView syncDetailsText;
    private ProgressBar syncProgressBar;
    private Button btnQuickScan;
    private Button btnFullScan;
    private Button btnCancelScan;

    private LinearLayout drivesContainer;
    private LinearLayout savedListContainer;
    private TextView activePathText;
    private TextView activePathStatus;
    private Button btnCopyActivePath;
    private View permissionBanner;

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
        refreshUI();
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
        root.setPadding(dp(20), dp(14), dp(20), dp(36));

        // 1. Storage Permission Status (flat row, zero card/pills)
        permissionBanner = buildPermissionBanner();
        root.addView(permissionBanner);
        root.addView(createSectionDivider(16));

        // 2. Selected Library Path
        root.addView(buildSectionLabel("SELECTED LIBRARY PATH", 16));
        root.addView(buildActivePathSection());
        root.addView(createSectionDivider(18));

        // 3. Library Sync
        root.addView(buildSectionLabel("LIBRARY SYNC", 16));
        root.addView(buildLibrarySyncSection());
        root.addView(createSectionDivider(18));

        // 4. Connected Drives
        root.addView(buildSectionLabel("DRIVES", 16));
        drivesContainer = new LinearLayout(this);
        drivesContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(drivesContainer);
        root.addView(createSectionDivider(18));

        // 5. Saved Media Paths
        root.addView(buildSectionLabel("SAVED PATHS", 16));
        savedListContainer = new LinearLayout(this);
        savedListContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(savedListContainer);
        root.addView(createSectionDivider(18));

        // 6. Tools (Connected Displays + Orphan Folder Cleanup)
        root.addView(buildSectionLabel("TOOLS", 16));
        root.addView(buildToolsSection());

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
        btnBack.setBackground(UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                dp(1),
                dp(10)
        ));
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
        title.setTextSize(13f);
        title.setLetterSpacing(0.1f);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setTextColor(Color.WHITE);
        row.addView(title, new LinearLayout.LayoutParams(0, -2, 1.0f));

        wrap.addView(row);

        View div = UiStyle.createHairlineDivider(this);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(-1, dp(1));
        divLp.topMargin = dp(10);
        wrap.addView(div, divLp);

        return wrap;
    }

    private TextView buildSectionLabel(String text, int topMarginDp) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(10.5f);
        tv.setLetterSpacing(0.1f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setTextColor(UiStyle.COLOR_MUTED_TEXT);
        tv.setPadding(dp(2), dp(topMarginDp), 0, dp(8));
        return tv;
    }

    private View createSectionDivider(int topMarginDp) {
        View div = UiStyle.createHairlineDivider(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(1));
        lp.topMargin = dp(topMarginDp);
        div.setLayoutParams(lp);
        return div;
    }

    private LinearLayout createFlatSection() {
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        return section;
    }

    private View buildPermissionBanner() {
        LinearLayout banner = createFlatSection();

        StorageHealthChecker.StorageAuditSummary audit = StorageHealthChecker.auditStorage(
                this,
                prefs != null ? prefs.getStringSet("saved_folders", new HashSet<>()) : Collections.emptySet()
        );
        boolean hasPermission = audit.getHasAllFilesPermission();

        if (hasPermission) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(2), 0, dp(2));

            TextView name = new TextView(this);
            name.setText("All-Files Access");
            name.setTextSize(13.5f);
            name.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            name.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1.0f));

            row.addView(createStatusText("READY", Color.WHITE));
            banner.addView(row);
        } else {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            TextView warnTitle = new TextView(this);
            warnTitle.setText("Storage Access Required");
            warnTitle.setTextSize(13.5f);
            warnTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            warnTitle.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
            row.addView(warnTitle, new LinearLayout.LayoutParams(0, -2, 1.0f));

            row.addView(createStatusText("MISSING", UiStyle.COLOR_WARNING));
            banner.addView(row);

            TextView warnDesc = new TextView(this);
            warnDesc.setText("Grant All-Files Access so Jellyfin can read media on device storage.");
            warnDesc.setTextSize(11.5f);
            warnDesc.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
            warnDesc.setPadding(0, dp(4), 0, dp(10));
            banner.addView(warnDesc);

            Button grantBtn = createPrimaryWhiteButton("GRANT ALL-FILES ACCESS");
            grantBtn.setOnClickListener(v -> requestStoragePermission());
            banner.addView(grantBtn, new LinearLayout.LayoutParams(-1, dp(40)));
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
            folderAlert.setTextSize(11f);
            folderAlert.setTextColor(UiStyle.COLOR_WARNING);
            folderAlert.setPadding(0, dp(6), 0, 0);
            banner.addView(folderAlert);
        }

        return banner;
    }

    private View buildActivePathSection() {
        LinearLayout section = createFlatSection();

        activePathText = new TextView(this);
        activePathText.setText(activeSelectedPath);
        activePathText.setTextSize(13f);
        activePathText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        activePathText.setTextColor(UiStyle.COLOR_PRIMARY_TEXT);
        activePathText.setTextIsSelectable(true);
        section.addView(activePathText);

        activePathStatus = new TextView(this);
        activePathStatus.setTextSize(11.5f);
        activePathStatus.setPadding(0, dp(4), 0, dp(12));
        section.addView(activePathStatus);

        btnCopyActivePath = createPrimaryWhiteButton("COPY PATH");
        btnCopyActivePath.setOnClickListener(v -> copyPathToClipboard(activeSelectedPath));
        section.addView(btnCopyActivePath, new LinearLayout.LayoutParams(-1, dp(42)));

        LinearLayout secondaryRow = new LinearLayout(this);
        secondaryRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(-1, -2);
        secLp.topMargin = dp(8);
        secondaryRow.setLayoutParams(secLp);

        Button btnChangePath = createSecondaryButton("CHANGE PATH", UiStyle.COLOR_PRIMARY_TEXT);
        btnChangePath.setOnClickListener(v -> showCustomPathDialog(activeSelectedPath));
        secondaryRow.addView(btnChangePath, new LinearLayout.LayoutParams(0, dp(38), 1.0f));

        View sp = new View(this);
        secondaryRow.addView(sp, new LinearLayout.LayoutParams(dp(8), 1));

        Button btnOpenJellyfin = createSecondaryButton("OPEN JELLYFIN", UiStyle.COLOR_PRIMARY_TEXT);
        btnOpenJellyfin.setOnClickListener(v -> startActivity(new Intent(this, JellyfinWebActivity.class)));
        secondaryRow.addView(btnOpenJellyfin, new LinearLayout.LayoutParams(0, dp(38), 1.0f));

        section.addView(secondaryRow);
        return section;
    }

    private View buildLibrarySyncSection() {
        LinearLayout section = createFlatSection();

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        syncStatusText = new TextView(this);
        syncStatusText.setText("Quick Scan checks changed files. Full Scan verifies drives first.");
        syncStatusText.setTextSize(11.5f);
        syncStatusText.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(0, -2, 1.0f);
        stLp.rightMargin = dp(10);
        headerRow.addView(syncStatusText, stLp);

        syncStatusBadge = createStatusText("READY", UiStyle.COLOR_MUTED_TEXT);
        headerRow.addView(syncStatusBadge);
        section.addView(headerRow);

        syncDetailsText = new TextView(this);
        syncDetailsText.setTextSize(10.5f);
        syncDetailsText.setTypeface(Typeface.MONOSPACE);
        syncDetailsText.setTextColor(UiStyle.COLOR_MUTED_TEXT);
        syncDetailsText.setVisibility(View.GONE);
        syncDetailsText.setPadding(0, dp(8), 0, 0);
        section.addView(syncDetailsText);

        syncProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        syncProgressBar.setMax(100);
        syncProgressBar.setProgress(0);
        syncProgressBar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        syncProgressBar.setProgressBackgroundTintList(ColorStateList.valueOf(UiStyle.borderColor()));
        syncProgressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams progParams = new LinearLayout.LayoutParams(-1, dp(4));
        progParams.topMargin = dp(8);
        section.addView(syncProgressBar, progParams);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2);
        rowParams.topMargin = dp(12);
        btnRow.setLayoutParams(rowParams);

        btnQuickScan = createSecondaryButton("QUICK SCAN", UiStyle.COLOR_PRIMARY_TEXT);
        btnQuickScan.setOnClickListener(v -> startLibraryScan(false, false));
        btnRow.addView(btnQuickScan, new LinearLayout.LayoutParams(0, dp(38), 1.0f));

        View gap = new View(this);
        btnRow.addView(gap, new LinearLayout.LayoutParams(dp(8), 1));

        btnFullScan = createSecondaryButton("FULL SCAN", UiStyle.COLOR_PRIMARY_TEXT);
        btnFullScan.setOnClickListener(v -> startLibraryScan(true, false));
        btnRow.addView(btnFullScan, new LinearLayout.LayoutParams(0, dp(38), 1.0f));

        btnCancelScan = createSecondaryButton("CANCEL", UiStyle.COLOR_WARNING);
        btnCancelScan.setVisibility(View.GONE);
        btnCancelScan.setOnClickListener(v -> {
            JellyfinLibrarySync.cancelCurrentScan();
            syncStatusText.setText("Cancelling scan...");
        });
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(dp(82), dp(38));
        cancelLp.leftMargin = dp(8);
        btnRow.addView(btnCancelScan, cancelLp);

        section.addView(btnRow);
        return section;
    }

    private View buildToolsSection() {
        LinearLayout section = createFlatSection();

        section.addView(UiStyle.createNavRow(
                this,
                "Connected Displays",
                "Check local Android and LAN display capabilities",
                v -> startActivity(DisplayProbeActivity.createIntent(this))
        ));

        section.addView(UiStyle.createHairlineDivider(this));

        section.addView(UiStyle.createNavRow(
                this,
                "Clean Orphan Folders",
                "Remove empty movie folders and leftover metadata",
                v -> confirmCleanupOrphans()
        ));

        return section;
    }

    private void confirmCleanupOrphans() {
        TextView msg = new TextView(this);
        msg.setText("Scan Movies storage and quarantine empty orphan folders and leftover metadata files?");
        msg.setTextSize(12f);
        msg.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        UiStyle.showOledDialog(
                this,
                "Clean Orphan Folders",
                "Safe Cleanup",
                msg,
                "CLEAN NOW",
                COLOR_DIALOG_POSITIVE,
                () -> {
                    Toast.makeText(this, "Scanning orphan folders...", Toast.LENGTH_SHORT).show();
                    new Thread(() -> {
                        MediaStorageManager.OrphanFolderReport rep =
                                MediaStorageManager.getInstance(this).cleanupOrphanMediaFolders();
                        runOnUiThread(() -> {
                            String out = "Cleaned " + rep.foldersDeleted + " empty folder(s) (" +
                                    rep.filesDeleted + " metadata file(s))";
                            Toast.makeText(this, out, Toast.LENGTH_LONG).show();
                            refreshUI();
                        });
                    }).start();
                },
                "CANCEL",
                null
        );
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
        updateActivePathVerification();
        renderDrives();
        renderSavedFolders();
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
            if (i > 0) {
                View div = UiStyle.createHairlineDivider(this);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, dp(1));
                dlp.topMargin = dp(12);
                dlp.bottomMargin = dp(12);
                drivesContainer.addView(div, dlp);
            }
            LinearLayout block = createFlatSection();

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
                TextView capView = new TextView(this);
                capView.setText(StorageDriveHelper.formatCapacity(drive.freeBytes, drive.totalBytes));
                capView.setTextSize(10.5f);
                capView.setTypeface(Typeface.MONOSPACE);
                capView.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
                block.addView(capView);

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
                    tab.setOnClickListener(v -> setActivePath(fullFolder, true));
                    tabRow.addView(tab);
                }

                tabScroll.addView(tabRow);
                block.addView(tabScroll);
            }

            LinearLayout actionsRow = new LinearLayout(this);
            actionsRow.setOrientation(LinearLayout.HORIZONTAL);
            actionsRow.setPadding(0, dp(10), 0, 0);

            Button btnBrowse = createSecondaryButton("BROWSE (SAF)", UiStyle.COLOR_PRIMARY_TEXT);
            btnBrowse.setOnClickListener(v -> openFolderPicker());
            actionsRow.addView(btnBrowse, new LinearLayout.LayoutParams(0, dp(36), 1.0f));

            View btnSpacer = new View(this);
            actionsRow.addView(btnSpacer, new LinearLayout.LayoutParams(dp(8), 1));

            Button btnRoot = createSecondaryButton("USE ROOT", UiStyle.COLOR_SECONDARY_TEXT);
            btnRoot.setOnClickListener(v -> setActivePath(drive.rootPath, true));
            actionsRow.addView(btnRoot, new LinearLayout.LayoutParams(0, dp(36), 1.0f));

            block.addView(actionsRow);
            drivesContainer.addView(block);
        }
    }

    private void renderSavedFolders() {
        if (savedListContainer == null) return;
        savedListContainer.removeAllViews();

        Set<String> rawSavedSet = prefs.getStringSet("saved_folders", new HashSet<>());
        if (rawSavedSet.isEmpty()) {
            TextView emptyText = new TextView(this);
            emptyText.setText("No saved paths yet. Pick a folder above or browse.");
            emptyText.setTextSize(11.5f);
            emptyText.setTextColor(UiStyle.COLOR_MUTED_TEXT);
            savedListContainer.addView(emptyText);
            return;
        }

        List<String> list = StorageHealthChecker.deduplicateAndNormalizePaths(rawSavedSet);
        if (list.size() != rawSavedSet.size()) {
            prefs.edit().putStringSet("saved_folders", new LinkedHashSet<>(list)).apply();
        }
        List<StorageDriveHelper.DriveInfo> mountedDrives = StorageDriveHelper.getMountedDrives(this);

        for (int i = 0; i < list.size(); i++) {
            String path = list.get(i);
            if (i > 0) {
                savedListContainer.addView(UiStyle.createHairlineDivider(this));
            }
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));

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

            boolean isSelected = path.equalsIgnoreCase(activeSelectedPath);
            if (isSelected) {
                TextView activeLbl = createStatusText("ACTIVE", Color.WHITE);
                activeLbl.setPadding(dp(8), 0, dp(8), 0);
                row.addView(activeLbl);
            } else {
                Button btnUse = createSecondaryButton("USE", UiStyle.COLOR_PRIMARY_TEXT);
                btnUse.setOnClickListener(v -> setActivePath(path, true));
                row.addView(btnUse, new LinearLayout.LayoutParams(dp(56), dp(30)));
            }

            View s1 = new View(this);
            row.addView(s1, new LinearLayout.LayoutParams(dp(6), 1));

            Button btnDel = createSecondaryButton("×", UiStyle.COLOR_SECONDARY_TEXT);
            btnDel.setOnClickListener(v -> removeSavedFolder(path));
            row.addView(btnDel, new LinearLayout.LayoutParams(dp(34), dp(30)));

            savedListContainer.addView(row);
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

    private void startLibraryScan(boolean fullScan, boolean allowOfflineStorage) {
        if (JellyfinLibrarySync.isScanInProgress()) {
            Toast.makeText(this, "A library scan is already in progress.", Toast.LENGTH_SHORT).show();
            return;
        }
        setScanUiRunning(true, fullScan ? "FULL" : "QUICK");
        new Thread(() -> {
            JellyfinLibrarySync.ProgressListener listener = progress -> runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                syncProgressBar.setVisibility(View.VISIBLE);
                syncProgressBar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
                syncProgressBar.setProgress(progress.getProgressPercent());
                syncStatusText.setText(progress.getStageMessage());
                setBadgeTextAndColor(syncStatusBadge, progress.getProgressPercent() + "%", UiStyle.COLOR_PRIMARY_TEXT);
                if (progress.getMediaFileCount() > 0 || progress.getFolderCount() > 0) {
                    syncDetailsText.setVisibility(View.VISIBLE);
                    syncDetailsText.setText("Folders: " + progress.getFolderCount()
                            + " · Media: " + progress.getMediaFileCount()
                            + " · New: " + progress.getNewItems()
                            + " · Updated: " + progress.getUpdatedItems());
                }
            });

            JellyfinLibrarySync.ScanReport report = fullScan
                    ? JellyfinLibrarySync.runFullScan(getApplicationContext(), listener, allowOfflineStorage)
                    : JellyfinLibrarySync.runQuickScan(getApplicationContext(), listener, null);

            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                setScanUiRunning(false, report.getState().name());
                applyScanReportToUi(report, fullScan);
            });
        }, "fishbowl-ui-scan").start();
    }

    private void setScanUiRunning(boolean running, String modeLabel) {
        if (btnQuickScan != null) {
            btnQuickScan.setEnabled(!running);
            btnQuickScan.setAlpha(running ? 0.5f : 1.0f);
        }
        if (btnFullScan != null) {
            btnFullScan.setEnabled(!running);
            btnFullScan.setAlpha(running ? 0.5f : 1.0f);
        }
        if (btnCancelScan != null) {
            btnCancelScan.setVisibility(running ? View.VISIBLE : View.GONE);
        }
        if (syncProgressBar != null) {
            syncProgressBar.setVisibility(running ? View.VISIBLE : View.GONE);
            if (running) {
                syncProgressBar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
                syncProgressBar.setProgress(5);
            }
        }
        if (syncStatusBadge != null && running) {
            setBadgeTextAndColor(syncStatusBadge, modeLabel + "...", UiStyle.COLOR_PRIMARY_TEXT);
        }
    }

    private void applyScanReportToUi(JellyfinLibrarySync.ScanReport report, boolean wasFullScan) {
        StringBuilder details = new StringBuilder();
        details.append("Folders: ").append(report.getFolderCount())
                .append(" · Files: ").append(report.getMediaFileCount())
                .append(" · +").append(report.getNewItems())
                .append(" / ~").append(report.getUpdatedItems())
                .append(" / -").append(report.getRemovedPaths())
                .append(" · ").append(report.getDurationMs()).append(" ms");
        if (report.getMissingFilesInDb() > 0) {
            details.append("\nStale DB rows: ").append(report.getMissingFilesInDb());
        }
        if (!report.getOfflineDrives().isEmpty()) {
            details.append("\nOffline drives: ").append(TextUtils.join(", ", report.getOfflineDrives()));
        }
        syncDetailsText.setVisibility(View.VISIBLE);
        syncDetailsText.setText(details.toString());

        JellyfinLibrarySync.ScanState state = report.getState();
        if (state == JellyfinLibrarySync.ScanState.COMPLETED) {
            setBadgeTextAndColor(syncStatusBadge, "SYNCED", UiStyle.COLOR_PRIMARY_TEXT);
            syncProgressBar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
            syncStatusText.setText((wasFullScan ? "Full scan" : "Quick scan") + " completed.");
        } else if (state == JellyfinLibrarySync.ScanState.BLOCKED_OFFLINE_STORAGE) {
            setBadgeTextAndColor(syncStatusBadge, "PAUSED", UiStyle.COLOR_WARNING);
            String msg = report.getErrors().isEmpty()
                    ? "Offline or restricted folder detected."
                    : report.getErrors().get(0);
            syncStatusText.setText(msg);
            promptOfflineStorageOverrideDialog(msg);
        } else if (state == JellyfinLibrarySync.ScanState.AUTH_REQUIRED) {
            setBadgeTextAndColor(syncStatusBadge, "SIGN IN", UiStyle.COLOR_WARNING);
            syncStatusText.setText("Jellyfin sign-in required for library scans.");
            promptJellyfinCredentialsDialog(wasFullScan);
        } else if (state == JellyfinLibrarySync.ScanState.SERVER_OFFLINE) {
            setBadgeTextAndColor(syncStatusBadge, "OFFLINE", UiStyle.COLOR_WARNING);
            syncStatusText.setText("Jellyfin is offline. Start server first.");
        } else if (state == JellyfinLibrarySync.ScanState.CANCELLED) {
            setBadgeTextAndColor(syncStatusBadge, "CANCELLED", UiStyle.COLOR_MUTED_TEXT);
            syncStatusText.setText("Library scan cancelled.");
        } else {
            setBadgeTextAndColor(syncStatusBadge, "ERROR", UiStyle.COLOR_DANGER);
            String err = report.getErrors().isEmpty() ? "Library scan failed." : report.getErrors().get(0);
            syncStatusText.setText(err);
        }
    }

    private void promptOfflineStorageOverrideDialog(String warningMessage) {
        TextView msg = new TextView(this);
        msg.setText(warningMessage + "\n\nScanning while a drive is disconnected can cause Jellyfin to remove library entries.");
        msg.setTextSize(12f);
        msg.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        UiStyle.showOledDialog(
                this,
                "Storage Warning",
                "Offline Drive Detected",
                msg,
                "SCAN ANYWAY",
                UiStyle.COLOR_DANGER,
                () -> startLibraryScan(true, true),
                "CANCEL",
                null
        );
    }

    private void promptJellyfinCredentialsDialog(boolean retryFullScan) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);

        TextView note = new TextView(this);
        note.setText("Sign in with a local Jellyfin account to create a Fishbowl API key for scans.");
        note.setTextSize(11.5f);
        note.setTextColor(UiStyle.COLOR_SECONDARY_TEXT);
        note.setPadding(0, 0, 0, dp(10));
        form.addView(note);

        final EditText userInput = createOledEditText("");
        userInput.setHint("Username");
        userInput.setSingleLine(true);
        LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(-1, -2);
        uLp.bottomMargin = dp(8);
        form.addView(userInput, uLp);

        final EditText passInput = createOledEditText("");
        passInput.setHint("Password (optional)");
        passInput.setSingleLine(true);
        passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        form.addView(passInput);

        UiStyle.showOledDialog(
                this,
                "Authenticate Scan",
                "Jellyfin Account",
                form,
                "SIGN IN",
                COLOR_DIALOG_POSITIVE,
                () -> {
                    String username = userInput.getText() != null ? userInput.getText().toString().trim() : "";
                    String password = passInput.getText() != null ? passInput.getText().toString() : "";
                    setScanUiRunning(true, "AUTH");
                    new Thread(() -> {
                        JellyfinApiClient.AuthResolution res =
                                JellyfinApiClient.authenticateWithCredentials(getApplicationContext(), username, password);
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            setScanUiRunning(false, "AUTH");
                            if (res.getStatus() == JellyfinApiClient.AuthStatus.READY) {
                                Toast.makeText(this, "Authenticated as " + username, Toast.LENGTH_SHORT).show();
                                startLibraryScan(retryFullScan, false);
                            } else {
                                Toast.makeText(this, res.getMessage(), Toast.LENGTH_LONG).show();
                            }
                        });
                    }, "fishbowl-jf-auth").start();
                },
                "CANCEL",
                null
        );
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

    private void setBadgeTextAndColor(TextView tv, String text, int color) {
        if (tv == null) return;
        tv.setText(text);
        tv.setTextColor(color);
        tv.setBackground(null);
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

    private View createStorageProgressBar(long freeBytes, long totalBytes) {
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(UiStyle.roundedDrawable(UiStyle.borderColor(), dp(3)));
        LinearLayout.LayoutParams pTrack = new LinearLayout.LayoutParams(-1, dp(5));
        pTrack.topMargin = dp(6);
        pTrack.bottomMargin = dp(2);
        track.setLayoutParams(pTrack);

        long usedBytes = Math.max(0, totalBytes - freeBytes);
        float usedRatio = totalBytes > 0 ? (float) usedBytes / totalBytes : 0f;
        usedRatio = Math.max(0.02f, Math.min(1.0f, usedRatio));

        View fill = new View(this);
        fill.setBackground(UiStyle.roundedDrawable(UiStyle.COLOR_PRIMARY_TEXT, dp(3)));
        track.addView(fill, new LinearLayout.LayoutParams(0, -1, usedRatio));

        View empty = new View(this);
        track.addView(empty, new LinearLayout.LayoutParams(0, -1, 1.0f - usedRatio));
        return track;
    }

    private Button createPrimaryWhiteButton(String label) {
        Button b = UiStyle.createActionButton(this, label, Color.WHITE, Color.BLACK);
        UiStyle.applySolidButtonStyle(this, b, label, Color.WHITE, Color.BLACK, true);
        return b;
    }

    private Button createSecondaryButton(String label, int textColor) {
        Button b = new Button(this);
        UiStyle.styleSecondaryButton(this, b, label);
        b.setPadding(dp(6), 0, dp(6), 0);
        b.setTextColor(textColor);
        return b;
    }

    private int dp(int value) {
        return UiStyle.dp(this, value);
    }
}
