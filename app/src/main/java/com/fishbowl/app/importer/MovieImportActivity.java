package com.fishbowl.app.importer;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.fishbowl.app.MediaStorageManager;
import com.fishbowl.app.R;
import com.fishbowl.app.StorageDriveHelper;
import com.fishbowl.app.ui.UiStyle;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Dedicated Media Importer Activity (Movies & TV Shows).
 * Strictly aligned with Fishbowl Home monochrome OLED UI tokens, supports single
 * and multi-episode TV Series batch import, safe MOVE/COPY integrity checks,
 * and auto-clearing per-session import history.
 */
public final class MovieImportActivity extends AppCompatActivity {

    private static final String TAG = "MovieImportActivity";

    // Strictly harmonized with UiStyle / HomeScreen OLED monochrome palette
    private static final int COLOR_BG = UiStyle.COLOR_BG;
    private static final int COLOR_SURFACE = UiStyle.COLOR_SURFACE_ELEVATED;
    private static final int COLOR_CARD = UiStyle.COLOR_CARD;
    private static final int COLOR_ELEVATED = 0xFF18181B;
    private static final int COLOR_CONTROL_DARK = 0xFF27272A;
    private static final int COLOR_BORDER = UiStyle.borderColor();
    private static final int COLOR_TEXT_PRIMARY = UiStyle.COLOR_PRIMARY_TEXT;
    private static final int COLOR_TEXT_SECONDARY = UiStyle.COLOR_SECONDARY_TEXT;
    private static final int COLOR_TEXT_MUTED = UiStyle.COLOR_MUTED_TEXT;
    private static final int COLOR_SUCCESS = UiStyle.COLOR_SUCCESS;
    private static final int COLOR_WARNING = UiStyle.COLOR_WARNING;
    private static final int COLOR_DANGER = UiStyle.COLOR_DANGER;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService backgroundExecutor = Executors.newCachedThreadPool();

    private MovieImportJournal journal;
    private MovieImportManager importManager;
    private DownloadDetectionManager detectionManager;

    private LinearLayout scannedFilesContainer;
    private LinearLayout batchControlsBar;
    private Button btnSelectAllScanned;
    private Button btnBatchImportSelected;
    private LinearLayout historyContainer;
    private Switch detectionSwitch;

    private final List<ScannedVideoItem> currentScannedItems = new ArrayList<>();
    private final Set<String> selectedScannedKeys = new LinkedHashSet<>();
    private final Map<String, View> scannedCardsByKey = new LinkedHashMap<>();
    private final Map<String, CheckBox> scannedCheckboxesByKey = new LinkedHashMap<>();

    // Pickers: supports single file OR multi-selecting an entire TV season
    private final ActivityResultLauncher<String[]> videoMultiPickerLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                if (uris == null || uris.isEmpty()) return;
                if (uris.size() == 1) {
                    handlePickedVideoUri(uris.get(0));
                } else {
                    handlePickedMultipleVideoUris(uris);
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        journal = MovieImportJournal.getInstance(this);
        importManager = MovieImportManager.getInstance(this);
        detectionManager = DownloadDetectionManager.getInstance(this);

        // Recent import session auto-clears whenever starting a fresh importer session
        if (savedInstanceState == null && !importManager.isBusy()) {
            journal.clearSessionHistory();
        }

        configureSystemBars();
        setContentView(buildRootLayout());

        // Handle incoming review intent if opened from download notification
        handleIncomingIntent(getIntent());

        // Auto scan downloads on opening
        scanDownloadsDirectory();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        Uri uri = intent.getData();
        if (uri != null) {
            handlePickedVideoUri(uri);
        }
    }

    private void configureSystemBars() {
        Window window = getWindow();
        WindowCompat.setDecorFitsSystemWindows(window, false);
        window.setStatusBarColor(COLOR_BG);
        window.setNavigationBarColor(COLOR_BG);
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(window, window.getDecorView());
        if (controller != null) {
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
        }
    }

    private View buildRootLayout() {
        LinearLayout outerRoot = new LinearLayout(this);
        outerRoot.setOrientation(LinearLayout.VERTICAL);
        outerRoot.setBackgroundColor(COLOR_BG);

        ViewCompat.setOnApplyWindowInsetsListener(outerRoot, (v, insets) -> {
            androidx.core.graphics.Insets sb = insets.getInsets(WindowInsetsCompat.Type.statusBars());
            androidx.core.graphics.Insets nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
            v.setPadding(0, sb.top, 0, nb.bottom);
            return insets;
        });

        outerRoot.addView(buildHeaderBar());

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setSmoothScrollingEnabled(true);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(COLOR_BG);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(16), dp(20), dp(36));

        content.addView(buildPrimaryActionsCard());
        content.addView(buildDetectionSettingsCard());
        content.addView(buildScannedDownloadsSection());
        content.addView(buildHistorySection());

        scroll.addView(content);
        outerRoot.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1.0f));

        return outerRoot;
    }

    private View buildHeaderBar() {
        LinearLayout rootHeader = new LinearLayout(this);
        rootHeader.setOrientation(LinearLayout.VERTICAL);
        rootHeader.setBackgroundColor(COLOR_BG);
        rootHeader.setPadding(dp(20), dp(10), dp(20), dp(10));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        ImageView btnBack = new ImageView(this);
        btnBack.setImageResource(R.drawable.ic_back);
        btnBack.setColorFilter(COLOR_TEXT_PRIMARY);
        btnBack.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        btnBack.setPadding(dp(7), dp(7), dp(7), dp(7));
        btnBack.setClickable(true);
        btnBack.setFocusable(true);
        btnBack.setBackground(createButtonRippleDrawable(COLOR_SURFACE, dp(10), Color.argb(40, 255, 255, 255)));
        LinearLayout.LayoutParams pBack = new LinearLayout.LayoutParams(dp(34), dp(34));
        pBack.rightMargin = dp(10);
        btnBack.setLayoutParams(pBack);
        btnBack.setOnClickListener(v -> finish());
        header.addView(btnBack);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_fishbowl_logo);
        logo.setColorFilter(Color.WHITE);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams logoParams = new LinearLayout.LayoutParams(dp(24), dp(24));
        logoParams.rightMargin = dp(10);
        header.addView(logo, logoParams);

        TextView title = new TextView(this);
        title.setText("MEDIA IMPORTER");
        title.setTextSize(13.5f);
        title.setLetterSpacing(0.12f);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setTextColor(Color.WHITE);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1.0f));

        TextView tag = new TextView(this);
        tag.setText("MOVIES • TV");
        tag.setTextSize(10f);
        tag.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tag.setTextColor(COLOR_TEXT_MUTED);
        header.addView(tag);

        rootHeader.addView(header);

        View border = new View(this);
        border.setBackgroundColor(Color.argb(12, 255, 255, 255));
        LinearLayout.LayoutParams pDiv = new LinearLayout.LayoutParams(-1, dp(1));
        pDiv.topMargin = dp(10);
        rootHeader.addView(border, pDiv);

        return rootHeader;
    }

    private View buildPrimaryActionsCard() {
        LinearLayout card = createCard(dp(16));

        TextView heading = new TextView(this);
        heading.setText("IMPORT MODES");
        heading.setTextSize(10.5f);
        heading.setLetterSpacing(0.08f);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        heading.setTextColor(COLOR_TEXT_MUTED);
        heading.setPadding(0, 0, 0, dp(10));
        card.addView(heading);

        // Mode A: Manual Video Picker (Single Movie or Multi-Select TV Season)
        Button btnChoose = createButton("CHOOSE VIDEOS (SINGLE OR MULTI)", Color.WHITE, Color.BLACK);
        btnChoose.setOnClickListener(v -> {
            String[] mimeTypes = {"video/*", "application/x-matroska", "application/octet-stream"};
            videoMultiPickerLauncher.launch(mimeTypes);
        });
        card.addView(btnChoose, new LinearLayout.LayoutParams(-1, dp(44)));

        TextView pickerHint = new TextView(this);
        pickerHint.setText("Pick one movie or long-press to select multiple TV episodes at once.");
        pickerHint.setTextSize(10.5f);
        pickerHint.setTextColor(COLOR_TEXT_MUTED);
        pickerHint.setPadding(0, dp(6), 0, dp(10));
        card.addView(pickerHint);

        // Mode B: Scan Downloads Folder
        Button btnScan = createSecondaryButton("SCAN DOWNLOADS FOR MEDIA", COLOR_CONTROL_DARK, COLOR_TEXT_PRIMARY);
        btnScan.setOnClickListener(v -> scanDownloadsDirectory());
        card.addView(btnScan, new LinearLayout.LayoutParams(-1, dp(42)));

        // Mode C: Native MKV Container Repair & Library Health Check (FFmpeg stream copy)
        Button btnRepairMkv = createSecondaryButton("MKV REPAIR & HEALTH CHECK", COLOR_ELEVATED, COLOR_TEXT_PRIMARY);
        btnRepairMkv.setOnClickListener(v -> startActivity(new Intent(this, com.fishbowl.app.repair.MkvRepairActivity.class)));
        LinearLayout.LayoutParams repairLp = new LinearLayout.LayoutParams(-1, dp(42));
        repairLp.topMargin = dp(8);
        card.addView(btnRepairMkv, repairLp);

        LinearLayout rootsCol = new LinearLayout(this);
        rootsCol.setOrientation(LinearLayout.VERTICAL);
        rootsCol.setPadding(0, dp(14), 0, 0);

        rootsCol.addView(UiStyle.createHairlineDivider(this));

        TextView lblRoots = new TextView(this);
        lblRoots.setText("LIBRARY DESTINATIONS");
        lblRoots.setTextSize(10f);
        lblRoots.setLetterSpacing(0.06f);
        lblRoots.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        lblRoots.setTextColor(COLOR_TEXT_MUTED);
        lblRoots.setPadding(0, dp(10), 0, dp(4));
        rootsCol.addView(lblRoots);

        TextView lblMovies = new TextView(this);
        lblMovies.setText("Movies: " + MediaStorageManager.getInstance(this).getMoviesDir().getAbsolutePath());
        lblMovies.setTextSize(10.5f);
        lblMovies.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        lblMovies.setTextColor(COLOR_TEXT_SECONDARY);
        rootsCol.addView(lblMovies);

        TextView lblTv = new TextView(this);
        lblTv.setText("TV Series: " + MediaStorageManager.getInstance(this).getTvDir().getAbsolutePath());
        lblTv.setTextSize(10.5f);
        lblTv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        lblTv.setTextColor(COLOR_TEXT_SECONDARY);
        lblTv.setPadding(0, dp(3), 0, 0);
        rootsCol.addView(lblTv);

        card.addView(rootsCol);
        return card;
    }

    private View buildDetectionSettingsCard() {
        LinearLayout card = createCard(dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(14);
        card.setLayoutParams(lp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView label = new TextView(this);
        label.setText("AUTO-DETECT NEW DOWNLOADS");
        label.setTextSize(11.5f);
        label.setLetterSpacing(0.06f);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        label.setTextColor(COLOR_TEXT_PRIMARY);
        textCol.addView(label);

        TextView desc = new TextView(this);
        desc.setText("Notifies when a browser download completes. Never auto-moves files.");
        desc.setTextSize(10.5f);
        desc.setTextColor(COLOR_TEXT_MUTED);
        desc.setPadding(0, dp(2), 0, 0);
        textCol.addView(desc);

        row.addView(textCol, new LinearLayout.LayoutParams(0, -2, 1.0f));

        detectionSwitch = createMonochromeSwitch(detectionManager.isDetectionEnabled());
        detectionSwitch.setOnCheckedChangeListener((btn, isChecked) -> detectionManager.setDetectionEnabled(isChecked));
        row.addView(detectionSwitch, new LinearLayout.LayoutParams(-2, -2));

        card.addView(row);

        View div = UiStyle.createHairlineDivider(this);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(-1, dp(1));
        divLp.topMargin = dp(10);
        divLp.bottomMargin = dp(10);
        card.addView(div, divLp);

        LinearLayout screenRow = new LinearLayout(this);
        screenRow.setOrientation(LinearLayout.HORIZONTAL);
        screenRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout screenTextCol = new LinearLayout(this);
        screenTextCol.setOrientation(LinearLayout.VERTICAL);

        TextView screenLabel = new TextView(this);
        screenLabel.setText("KEEP SCREEN ON WHILE IMPORTING");
        screenLabel.setTextSize(11.5f);
        screenLabel.setLetterSpacing(0.06f);
        screenLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        screenLabel.setTextColor(COLOR_TEXT_PRIMARY);
        screenTextCol.addView(screenLabel);

        TextView screenDesc = new TextView(this);
        screenDesc.setText("Prevents device from sleeping or pausing long media transfers.");
        screenDesc.setTextSize(10.5f);
        screenDesc.setTextColor(COLOR_TEXT_MUTED);
        screenDesc.setPadding(0, dp(2), 0, 0);
        screenTextCol.addView(screenDesc);

        screenRow.addView(screenTextCol, new LinearLayout.LayoutParams(0, -2, 1.0f));

        Switch screenSwitch = createMonochromeSwitch(detectionManager.isKeepScreenOnEnabled());
        screenSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
            detectionManager.setKeepScreenOnEnabled(isChecked);
            Toast.makeText(this, isChecked ? "Screen will stay awake during imports" : "Screen wake lock disabled", Toast.LENGTH_SHORT).show();
        });
        screenRow.addView(screenSwitch, new LinearLayout.LayoutParams(-2, -2));

        card.addView(screenRow);
        return card;
    }

    private View buildScannedDownloadsSection() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(18);
        container.setLayoutParams(lp);

        TextView header = new TextView(this);
        header.setText("SCANNED DOWNLOADS");
        header.setTextSize(10.5f);
        header.setLetterSpacing(0.08f);
        header.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        header.setTextColor(COLOR_TEXT_MUTED);
        header.setPadding(0, 0, 0, dp(8));
        container.addView(header);

        batchControlsBar = new LinearLayout(this);
        batchControlsBar.setOrientation(LinearLayout.HORIZONTAL);
        batchControlsBar.setGravity(Gravity.CENTER_VERTICAL);
        batchControlsBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-1, -2);
        bLp.bottomMargin = dp(10);
        batchControlsBar.setLayoutParams(bLp);

        btnSelectAllScanned = createSecondaryButton("SELECT ALL", COLOR_SURFACE, COLOR_TEXT_PRIMARY);
        btnSelectAllScanned.setTextSize(10.5f);
        btnSelectAllScanned.setOnClickListener(v -> toggleSelectAllScanned());
        LinearLayout.LayoutParams pSel = new LinearLayout.LayoutParams(0, dp(36), 1.0f);
        pSel.rightMargin = dp(6);
        batchControlsBar.addView(btnSelectAllScanned, pSel);

        btnBatchImportSelected = createButton("BATCH IMPORT (0)", COLOR_ELEVATED, COLOR_TEXT_MUTED);
        btnBatchImportSelected.setTextSize(10.5f);
        btnBatchImportSelected.setEnabled(false);
        btnBatchImportSelected.setOnClickListener(v -> openSelectedScannedBatchDialog());
        LinearLayout.LayoutParams pBatch = new LinearLayout.LayoutParams(0, dp(36), 1.3f);
        pBatch.leftMargin = dp(2);
        batchControlsBar.addView(btnBatchImportSelected, pBatch);

        container.addView(batchControlsBar);

        scannedFilesContainer = new LinearLayout(this);
        scannedFilesContainer.setOrientation(LinearLayout.VERTICAL);

        TextView empty = new TextView(this);
        empty.setText("Tap 'Scan Downloads For Media' above to search for downloaded videos.");
        empty.setTextSize(11f);
        empty.setTextColor(COLOR_TEXT_MUTED);
        empty.setPadding(dp(14), dp(16), dp(14), dp(16));
        empty.setBackground(createRoundedBackground(COLOR_SURFACE, COLOR_BORDER, dp(12)));
        scannedFilesContainer.addView(empty);

        container.addView(scannedFilesContainer);
        return container;
    }

    private View buildHistorySection() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(20);
        container.setLayoutParams(lp);

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(0, 0, 0, dp(8));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView header = new TextView(this);
        header.setText("RECENT IMPORT SESSION");
        header.setTextSize(10.5f);
        header.setLetterSpacing(0.08f);
        header.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        header.setTextColor(COLOR_TEXT_MUTED);
        titleCol.addView(header);

        TextView sub = new TextView(this);
        sub.setText("Auto-clears when leaving Importer");
        sub.setTextSize(10f);
        sub.setTextColor(COLOR_TEXT_MUTED);
        titleCol.addView(sub);

        headerRow.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1.0f));

        Button btnClear = new Button(this);
        btnClear.setText("CLEAR");
        btnClear.setTextSize(10f);
        btnClear.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        btnClear.setTextColor(COLOR_TEXT_SECONDARY);
        btnClear.setBackground(null);
        btnClear.setMinHeight(0);
        btnClear.setMinimumHeight(0);
        btnClear.setOnClickListener(v -> {
            journal.clearSessionHistory();
            refreshHistoryUI();
        });
        headerRow.addView(btnClear, new LinearLayout.LayoutParams(-2, -2));
        container.addView(headerRow);

        historyContainer = new LinearLayout(this);
        historyContainer.setOrientation(LinearLayout.VERTICAL);
        container.addView(historyContainer);

        refreshHistoryUI();
        return container;
    }

    private void refreshHistoryUI() {
        if (historyContainer == null) return;
        historyContainer.removeAllViews();

        List<MovieImportJournal.ImportRecord> history = journal.getSessionHistory(30);
        if (history.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No imports in current session.");
            empty.setTextSize(11f);
            empty.setTextColor(COLOR_TEXT_MUTED);
            empty.setPadding(dp(14), dp(14), dp(14), dp(14));
            empty.setBackground(createRoundedBackground(COLOR_SURFACE, COLOR_BORDER, dp(12)));
            historyContainer.addView(empty);
            return;
        }

        for (MovieImportJournal.ImportRecord r : history) {
            historyContainer.addView(buildHistoryRow(r));
        }
    }

    private View buildHistoryRow(MovieImportJournal.ImportRecord r) {
        LinearLayout row = createCard(dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        String label = r.movieTitle + (r.movieYear > 0 ? " (" + r.movieYear + ")" : "");
        if ("TV_SHOW".equalsIgnoreCase(r.mediaType) && r.seasonNumber > 0 && r.episodeNumber > 0) {
            label = r.movieTitle + String.format(Locale.ROOT, " - S%02dE%02d", r.seasonNumber, r.episodeNumber);
        }
        title.setText(label);
        title.setTextSize(12.5f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setTextColor(COLOR_TEXT_PRIMARY);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1.0f));

        TextView opBadge = new TextView(this);
        opBadge.setText(r.operation != null ? r.operation : "MOVE");
        opBadge.setTextSize(9.5f);
        opBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        opBadge.setTextColor(COLOR_TEXT_SECONDARY);
        opBadge.setPadding(0, 0, dp(8), 0);
        top.addView(opBadge);

        TextView statusBadge = new TextView(this);
        statusBadge.setText(r.status);
        statusBadge.setTextSize(9.5f);
        statusBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        int badgeColor = "COMPLETED".equals(r.status) ? COLOR_SUCCESS
                : "SKIPPED".equals(r.status) ? COLOR_WARNING : COLOR_DANGER;
        statusBadge.setTextColor(badgeColor);
        top.addView(statusBadge);
        row.addView(top);

        if (r.sourcePath != null && !r.sourcePath.isEmpty()) {
            TextView fromView = new TextView(this);
            fromView.setText("From: " + r.sourcePath);
            fromView.setTextSize(9.5f);
            fromView.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
            fromView.setTextColor(COLOR_TEXT_MUTED);
            fromView.setPadding(0, dp(4), 0, 0);
            row.addView(fromView);
        }

        TextView toView = new TextView(this);
        toView.setText("To:   " + r.destinationPath);
        toView.setTextSize(9.5f);
        toView.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        toView.setTextColor(0xFFE4E4E7);
        toView.setPadding(0, dp(2), 0, 0);
        row.addView(toView);

        if (r.errorMessage != null && !r.errorMessage.isEmpty()) {
            TextView err = new TextView(this);
            err.setText("Error: " + r.errorMessage);
            err.setTextSize(9.5f);
            err.setTextColor(COLOR_DANGER);
            err.setPadding(0, dp(4), 0, 0);
            row.addView(err);
        }

        return row;
    }

    // -- Mode A: File Picking (Single or Multi) --------------------------------

    private void handlePickedVideoUri(Uri uri) {
        String filename = resolveFilename(uri);
        MovieFilenameParser.ParsedMovie parsed = MovieFilenameParser.parse(filename);
        MovieMetadata metadata = MovieMetadata.fromParsed(parsed);
        showConfirmationDialog(uri, filename, metadata, null);
    }

    private void handlePickedMultipleVideoUris(List<Uri> uris) {
        List<BatchPickItem> items = new ArrayList<>();
        int autoIndex = 1;
        for (Uri uri : uris) {
            if (uri == null) continue;
            String filename = resolveFilename(uri);
            MovieFilenameParser.ParsedMovie parsed = MovieFilenameParser.parse(filename);
            items.add(new BatchPickItem(
                    uri,
                    filename,
                    parsed,
                    null,
                    parsed.seasonNumber > 0 ? parsed.seasonNumber : 1,
                    parsed.episodeNumber > 0 ? parsed.episodeNumber : autoIndex
            ));
            autoIndex++;
        }
        if (items.isEmpty()) return;
        if (items.size() == 1) {
            BatchPickItem single = items.get(0);
            showConfirmationDialog(single.uri, single.filename, MovieMetadata.fromParsed(single.parsed), null);
        } else {
            showBatchConfirmationDialog(items);
        }
    }

    private String resolveFilename(Uri uri) {
        String name = null;
        if ("content".equalsIgnoreCase(uri.getScheme())) {
            try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                    if (nameIndex != -1) {
                        name = cursor.getString(nameIndex);
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (name == null) {
            String path = uri.getPath();
            if (path != null) {
                int cut = path.lastIndexOf('/');
                if (cut != -1) name = path.substring(cut + 1);
            }
        }
        return name != null && !name.isEmpty() ? name : "media.mkv";
    }

    // -- Mode B: Scan Downloads Folder -----------------------------------------

    private void scanDownloadsDirectory() {
        if (scannedFilesContainer == null) return;
        scannedFilesContainer.removeAllViews();
        currentScannedItems.clear();
        selectedScannedKeys.clear();
        scannedCardsByKey.clear();
        scannedCheckboxesByKey.clear();
        updateBatchToolbarState();

        TextView scanning = new TextView(this);
        scanning.setText("Scanning Downloads folder for video files...");
        scanning.setTextSize(11f);
        scanning.setTextColor(COLOR_TEXT_MUTED);
        scanning.setPadding(dp(14), dp(16), dp(14), dp(16));
        scannedFilesContainer.addView(scanning);

        backgroundExecutor.execute(() -> {
            List<ScannedVideoItem> rawItems = new ArrayList<>();

            String moviesLibPath = MediaStorageManager.getInstance(this).getMoviesDir().getAbsolutePath();
            String tvLibPath = MediaStorageManager.getInstance(this).getTvDir().getAbsolutePath();
            String fishbowlRoot = MediaStorageManager.getInstance(this).getMediaRoot().getAbsolutePath();

            File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            List<File> scanFolders = new ArrayList<>();
            if (downloadDir != null && downloadDir.exists() && downloadDir.canRead()) {
                scanFolders.add(downloadDir);
                File[] subdirs = downloadDir.listFiles(File::isDirectory);
                if (subdirs != null) {
                    for (File sub : subdirs) {
                        if (!sub.getName().startsWith(".")) {
                            scanFolders.add(sub);
                        }
                    }
                }
            }
            File subtitlesDir = new File(Environment.getExternalStorageDirectory(), "Subtitles");
            if (subtitlesDir.exists() && subtitlesDir.canRead()) {
                scanFolders.add(subtitlesDir);
                File[] subSubs = subtitlesDir.listFiles(File::isDirectory);
                if (subSubs != null) {
                    for (File s : subSubs) {
                        if (!s.getName().startsWith(".")) {
                            scanFolders.add(s);
                        }
                    }
                }
            }

            for (File folder : scanFolders) {
                File[] files = folder.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    if (f.isFile() && StorageDriveHelper.isVideoFile(f.getName())) {
                        if (f.length() > 20 * 1024 * 1024L) {
                            String absPath = f.getAbsolutePath();
                            if (absPath.startsWith(fishbowlRoot) || absPath.startsWith(moviesLibPath) || absPath.startsWith(tvLibPath) || absPath.contains("/FishbowlMedia/")) {
                                continue;
                            }
                            Uri uri = Uri.fromFile(f);
                            if (!journal.isAlreadyImported(f.getName(), uri.toString(), absPath)) {
                                rawItems.add(new ScannedVideoItem(uri, f.getName(), absPath, f.length(), f.lastModified()));
                            }
                        }
                    }
                }
            }

            try {
                String[] proj = {
                        MediaStore.Video.Media._ID,
                        MediaStore.Video.Media.DISPLAY_NAME,
                        MediaStore.Video.Media.DATA,
                        MediaStore.Video.Media.SIZE,
                        MediaStore.Video.Media.DATE_MODIFIED
                };
                try (Cursor cursor = getContentResolver().query(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        proj, null, null,
                        MediaStore.Video.Media.DATE_MODIFIED + " DESC")) {

                    if (cursor != null && cursor.moveToFirst()) {
                        do {
                            long id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID));
                            String name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME));
                            String dataPath = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATA));
                            long size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE));
                            long date = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)) * 1000L;

                            if (name != null && size > 20 * 1024 * 1024L && StorageDriveHelper.isVideoFile(name)) {
                                if (dataPath != null && !dataPath.isEmpty()) {
                                    if (dataPath.startsWith(fishbowlRoot) || dataPath.startsWith(moviesLibPath) || dataPath.startsWith(tvLibPath) || dataPath.contains("/FishbowlMedia/")) {
                                        continue;
                                    }
                                    File checkFile = new File(dataPath);
                                    if (!checkFile.exists() || checkFile.length() < 20 * 1024 * 1024L) {
                                        continue;
                                    }
                                }

                                boolean exists = false;
                                for (ScannedVideoItem existing : rawItems) {
                                    if (name.equalsIgnoreCase(existing.filename) || (dataPath != null && dataPath.equalsIgnoreCase(existing.directPath))) {
                                        exists = true;
                                        break;
                                    }
                                }
                                if (!exists) {
                                    Uri uri = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, String.valueOf(id));
                                    if (!journal.isAlreadyImported(name, uri.toString(), dataPath)) {
                                        rawItems.add(new ScannedVideoItem(uri, name, dataPath != null ? dataPath : "", size, date));
                                    }
                                }
                            }
                        } while (cursor.moveToNext() && rawItems.size() < 60);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "MediaStore scan error: " + t.getMessage());
            }

            List<ScannedVideoItem> filtered = new ArrayList<>();
            for (ScannedVideoItem item : rawItems) {
                if (item.directPath != null && !item.directPath.isEmpty()) {
                    String normPath = item.directPath.toLowerCase(Locale.ROOT);
                    if (normPath.startsWith(fishbowlRoot.toLowerCase(Locale.ROOT)) ||
                            normPath.startsWith(moviesLibPath.toLowerCase(Locale.ROOT)) ||
                            normPath.startsWith(tvLibPath.toLowerCase(Locale.ROOT)) ||
                            normPath.contains("/fishbowlmedia")) {
                        continue;
                    }
                }
                MovieFilenameParser.ParsedMovie p = MovieFilenameParser.parse(item.filename);
                String rootDest = p.mediaType == MovieFilenameParser.MediaType.TV_SHOW ? tvLibPath : moviesLibPath;
                String destPath = rootDest + "/" + p.proposedRelativePath;
                if (destPath.equalsIgnoreCase(item.directPath)) {
                    continue;
                }
                if (journal.isAlreadyImported(item.filename, item.uri.toString(), item.directPath)) {
                    continue;
                }
                File rootDir = new File(rootDest);
                File destFile = new File(destPath);
                boolean isDestContained = false;
                try {
                    String canonicalBase = rootDir.getCanonicalPath();
                    if (!canonicalBase.endsWith(File.separator)) canonicalBase += File.separator;
                    isDestContained = destFile.getCanonicalPath().startsWith(canonicalBase);
                } catch (IOException ignored) {}
                if (!isDestContained) {
                    continue;
                }
                if (destFile.exists() && destFile.length() > 0) {
                    continue;
                }
                if (p.mediaType == MovieFilenameParser.MediaType.MOVIE && p.title != null && !p.title.isEmpty()) {
                    File moviesRoot = new File(moviesLibPath);
                    File movieFolder = new File(moviesLibPath, p.proposedFolderName);
                    boolean isFolderContained = false;
                    try {
                        String canonicalBase = moviesRoot.getCanonicalPath();
                        if (!canonicalBase.endsWith(File.separator)) canonicalBase += File.separator;
                        isFolderContained = movieFolder.getCanonicalPath().startsWith(canonicalBase);
                    } catch (IOException ignored) {}
                    if (isFolderContained && movieFolder.exists() && movieFolder.isDirectory()) {
                        File[] existingVideos = movieFolder.listFiles((dir, name) -> StorageDriveHelper.isVideoFile(name));
                        if (existingVideos != null && existingVideos.length > 0) {
                            continue;
                        }
                    }
                }
                filtered.add(item);
            }

            mainHandler.post(() -> renderScannedItems(filtered));
        });
    }

    private static final class ScannedVideoItem {
        final String key;
        final Uri uri;
        final String filename;
        final String directPath;
        final long lengthBytes;
        final long lastModifiedMs;

        ScannedVideoItem(Uri uri, String filename, String directPath, long lengthBytes, long lastModifiedMs) {
            this.key = uri.toString() + "::" + filename;
            this.uri = uri;
            this.filename = filename;
            this.directPath = directPath;
            this.lengthBytes = lengthBytes;
            this.lastModifiedMs = lastModifiedMs;
        }
    }

    private static final class BatchPickItem {
        final Uri uri;
        final String filename;
        final MovieFilenameParser.ParsedMovie parsed;
        final String scannedKey;
        int seasonNumber;
        int episodeNumber;

        BatchPickItem(Uri uri, String filename, MovieFilenameParser.ParsedMovie parsed, String scannedKey, int seasonNumber, int episodeNumber) {
            this.uri = uri;
            this.filename = filename;
            this.parsed = parsed;
            this.scannedKey = scannedKey;
            this.seasonNumber = Math.max(1, seasonNumber);
            this.episodeNumber = Math.max(1, episodeNumber);
        }
    }

    private void renderScannedItems(List<ScannedVideoItem> items) {
        if (scannedFilesContainer == null) return;
        scannedFilesContainer.removeAllViews();
        currentScannedItems.clear();
        currentScannedItems.addAll(items);
        selectedScannedKeys.clear();
        scannedCardsByKey.clear();
        scannedCheckboxesByKey.clear();

        if (items.isEmpty()) {
            updateBatchToolbarState();
            TextView empty = new TextView(this);
            empty.setText("All downloaded video files have already been imported!");
            empty.setTextSize(11f);
            empty.setTextColor(COLOR_TEXT_MUTED);
            empty.setPadding(dp(14), dp(16), dp(14), dp(16));
            empty.setBackground(createRoundedBackground(COLOR_SURFACE, COLOR_BORDER, dp(12)));
            scannedFilesContainer.addView(empty);
            return;
        }

        for (ScannedVideoItem item : items) {
            View card = buildScannedItemCard(item);
            scannedCardsByKey.put(item.key, card);
            scannedFilesContainer.addView(card);
        }
        updateBatchToolbarState();
    }

    private void toggleSelectAllScanned() {
        if (currentScannedItems.isEmpty()) return;
        if (selectedScannedKeys.size() == currentScannedItems.size()) {
            selectedScannedKeys.clear();
        } else {
            for (ScannedVideoItem item : currentScannedItems) {
                selectedScannedKeys.add(item.key);
            }
        }
        for (Map.Entry<String, CheckBox> entry : scannedCheckboxesByKey.entrySet()) {
            entry.getValue().setChecked(selectedScannedKeys.contains(entry.getKey()));
        }
        updateBatchToolbarState();
    }

    private void updateBatchToolbarState() {
        if (batchControlsBar == null) return;
        if (currentScannedItems.isEmpty()) {
            batchControlsBar.setVisibility(View.GONE);
            return;
        }
        batchControlsBar.setVisibility(View.VISIBLE);
        int selectedCount = selectedScannedKeys.size();
        boolean allSelected = selectedCount == currentScannedItems.size() && selectedCount > 0;
        if (btnSelectAllScanned != null) {
            btnSelectAllScanned.setText(allSelected ? "CLEAR SELECTION" : "SELECT ALL (" + currentScannedItems.size() + ")");
        }
        if (btnBatchImportSelected != null) {
            btnBatchImportSelected.setEnabled(selectedCount > 0);
            btnBatchImportSelected.setText("BATCH IMPORT (" + selectedCount + ")");
            if (selectedCount > 0) {
                btnBatchImportSelected.setBackground(createRoundedBackground(Color.WHITE, 0, dp(10)));
                btnBatchImportSelected.setTextColor(Color.BLACK);
            } else {
                btnBatchImportSelected.setBackground(createRoundedBackground(COLOR_ELEVATED, COLOR_BORDER, dp(10)));
                btnBatchImportSelected.setTextColor(COLOR_TEXT_MUTED);
            }
        }
    }

    private void openSelectedScannedBatchDialog() {
        if (selectedScannedKeys.isEmpty()) return;
        List<BatchPickItem> batch = new ArrayList<>();
        int fallbackEp = 1;
        for (ScannedVideoItem item : currentScannedItems) {
            if (!selectedScannedKeys.contains(item.key)) continue;
            MovieFilenameParser.ParsedMovie parsed = MovieFilenameParser.parse(item.filename);
            batch.add(new BatchPickItem(
                    item.uri,
                    item.filename,
                    parsed,
                    item.key,
                    parsed.seasonNumber > 0 ? parsed.seasonNumber : 1,
                    parsed.episodeNumber > 0 ? parsed.episodeNumber : fallbackEp
            ));
            fallbackEp++;
        }
        if (batch.isEmpty()) return;
        if (batch.size() == 1) {
            BatchPickItem single = batch.get(0);
            showConfirmationDialog(
                    single.uri,
                    single.filename,
                    MovieMetadata.fromParsed(single.parsed),
                    scannedCardsByKey.get(single.scannedKey)
            );
        } else {
            showBatchConfirmationDialog(batch);
        }
    }

    private View buildScannedItemCard(ScannedVideoItem item) {
        LinearLayout row = createCard(dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(10);
        row.setLayoutParams(lp);

        MovieFilenameParser.ParsedMovie parsed = MovieFilenameParser.parse(item.filename);

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        CheckBox cb = new CheckBox(this);
        cb.setChecked(selectedScannedKeys.contains(item.key));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cb.setButtonTintList(new ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                    new int[]{Color.WHITE, COLOR_TEXT_MUTED}
            ));
        }
        cb.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked) {
                selectedScannedKeys.add(item.key);
            } else {
                selectedScannedKeys.remove(item.key);
            }
            updateBatchToolbarState();
        });
        scannedCheckboxesByKey.put(item.key, cb);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(-2, -2);
        cbLp.rightMargin = dp(6);
        headerRow.addView(cb, cbLp);

        TextView name = new TextView(this);
        name.setText(item.filename);
        name.setTextSize(12f);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        name.setTextColor(COLOR_TEXT_PRIMARY);
        headerRow.addView(name, new LinearLayout.LayoutParams(0, -2, 1.0f));

        TextView typeBadge = new TextView(this);
        boolean isTv = parsed.mediaType == MovieFilenameParser.MediaType.TV_SHOW;
        typeBadge.setText(isTv ? "TV SERIES" : "MOVIE");
        typeBadge.setTextSize(9.5f);
        typeBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        typeBadge.setTextColor(isTv ? COLOR_TEXT_PRIMARY : COLOR_SUCCESS);
        typeBadge.setBackground(createRoundedBackground(COLOR_ELEVATED, COLOR_BORDER, dp(4)));
        typeBadge.setPadding(dp(6), dp(2), dp(6), dp(2));
        headerRow.addView(typeBadge);
        row.addView(headerRow);

        TextView details = new TextView(this);
        String sizeStr = MediaStorageManager.formatBytes(item.lengthBytes);
        String dateStr = item.lastModifiedMs > 0
                ? new SimpleDateFormat("MMM dd, yyyy", Locale.ROOT).format(new Date(item.lastModifiedMs))
                : "";
        String titleInfo = isTv
                ? parsed.title + String.format(Locale.ROOT, " (S%02dE%02d)", parsed.seasonNumber > 0 ? parsed.seasonNumber : 1, parsed.episodeNumber > 0 ? parsed.episodeNumber : 1)
                : parsed.title + (parsed.year > 0 ? " (" + parsed.year + ")" : "");

        details.setText(sizeStr + (dateStr.isEmpty() ? "" : " | " + dateStr) + " | " + titleInfo);
        details.setTextSize(10f);
        details.setTextColor(COLOR_TEXT_MUTED);
        details.setPadding(0, dp(4), 0, dp(6));
        row.addView(details);

        String sourceDisplay = item.directPath != null && !item.directPath.isEmpty()
                ? item.directPath
                : "/storage/emulated/0/Download/" + item.filename;

        String rootDest = isTv
                ? MediaStorageManager.getInstance(this).getTvDir().getAbsolutePath()
                : MediaStorageManager.getInstance(this).getMoviesDir().getAbsolutePath();

        String destDisplay = rootDest + "/" + parsed.proposedRelativePath;

        TextView fromView = new TextView(this);
        fromView.setText("From: " + sourceDisplay);
        fromView.setTextSize(9.5f);
        fromView.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        fromView.setTextColor(COLOR_TEXT_MUTED);
        row.addView(fromView);

        TextView toView = new TextView(this);
        toView.setText("To:   " + destDisplay);
        toView.setTextSize(9.5f);
        toView.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        toView.setTextColor(0xFFE4E4E7);
        toView.setPadding(0, dp(2), 0, dp(10));
        row.addView(toView);

        Button btnReview = createSecondaryButton("REVIEW & IMPORT", COLOR_CONTROL_DARK, Color.WHITE);
        btnReview.setOnClickListener(v -> {
            MovieMetadata metadata = MovieMetadata.fromParsed(parsed);
            showConfirmationDialog(item.uri, item.filename, metadata, row);
        });
        row.addView(btnReview, new LinearLayout.LayoutParams(-1, dp(38)));

        return row;
    }

    // -- Single Item Confirmation Dialog ---------------------------------------

    private void showConfirmationDialog(Uri sourceUri,
                                        String sourceFilename,
                                        MovieMetadata initialMetadata,
                                        View scannedCardViewToRemoveOnSuccess) {

        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(Color.TRANSPARENT);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(18), dp(18), dp(18));
        content.setBackground(UiStyle.borderedRoundedDrawable(Color.BLACK, 0xFF27272A, dp(1), dp(14)));

        TextView title = new TextView(this);
        title.setText("CONFIRM MEDIA IMPORT");
        title.setTextSize(13.5f);
        title.setLetterSpacing(0.08f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setTextColor(Color.WHITE);
        content.addView(title);

        TextView rawFile = new TextView(this);
        rawFile.setText("Source: " + sourceFilename);
        rawFile.setTextSize(10.5f);
        rawFile.setTextColor(COLOR_TEXT_SECONDARY);
        rawFile.setPadding(0, dp(4), 0, dp(12));
        content.addView(rawFile);

        final boolean[] isTvShow = {initialMetadata.mediaType == MovieFilenameParser.MediaType.TV_SHOW};
        LinearLayout typeSwitchRow = new LinearLayout(this);
        typeSwitchRow.setOrientation(LinearLayout.HORIZONTAL);
        typeSwitchRow.setPadding(0, 0, 0, dp(12));

        Button btnMovieTab = createButton("MOVIE", isTvShow[0] ? COLOR_ELEVATED : Color.WHITE, isTvShow[0] ? COLOR_TEXT_MUTED : Color.BLACK);
        Button btnTvTab = createButton("TV SERIES", isTvShow[0] ? Color.WHITE : COLOR_ELEVATED, isTvShow[0] ? Color.BLACK : COLOR_TEXT_MUTED);

        LinearLayout.LayoutParams pTab1 = new LinearLayout.LayoutParams(0, dp(36), 1.0f);
        pTab1.rightMargin = dp(6);
        typeSwitchRow.addView(btnMovieTab, pTab1);

        LinearLayout.LayoutParams pTab2 = new LinearLayout.LayoutParams(0, dp(36), 1.0f);
        pTab2.leftMargin = dp(6);
        typeSwitchRow.addView(btnTvTab, pTab2);
        content.addView(typeSwitchRow);

        TextView lblName = new TextView(this);
        lblName.setText("Title / Series Name");
        lblName.setTextSize(11f);
        lblName.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        lblName.setTextColor(COLOR_TEXT_MUTED);
        content.addView(lblName);

        EditText editTitle = createStyledInput(initialMetadata.title, android.text.InputType.TYPE_CLASS_TEXT);
        content.addView(editTitle);

        TextView lblYear = new TextView(this);
        lblYear.setText("Release Year (Optional)");
        lblYear.setTextSize(11f);
        lblYear.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        lblYear.setTextColor(COLOR_TEXT_MUTED);
        lblYear.setPadding(0, dp(10), 0, dp(2));
        content.addView(lblYear);

        EditText editYear = createStyledInput(initialMetadata.year > 0 ? String.valueOf(initialMetadata.year) : "", android.text.InputType.TYPE_CLASS_NUMBER);
        content.addView(editYear);

        LinearLayout tvFieldsContainer = new LinearLayout(this);
        tvFieldsContainer.setOrientation(LinearLayout.HORIZONTAL);
        tvFieldsContainer.setPadding(0, dp(10), 0, 0);
        tvFieldsContainer.setVisibility(isTvShow[0] ? View.VISIBLE : View.GONE);

        LinearLayout colSeason = new LinearLayout(this);
        colSeason.setOrientation(LinearLayout.VERTICAL);
        TextView lblSeason = new TextView(this);
        lblSeason.setText("Season #");
        lblSeason.setTextSize(11f);
        lblSeason.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        lblSeason.setTextColor(COLOR_TEXT_MUTED);
        colSeason.addView(lblSeason);

        EditText editSeason = createStyledInput(String.valueOf(initialMetadata.seasonNumber > 0 ? initialMetadata.seasonNumber : 1), android.text.InputType.TYPE_CLASS_NUMBER);
        colSeason.addView(editSeason);

        LinearLayout.LayoutParams pCol1 = new LinearLayout.LayoutParams(0, -2, 1.0f);
        pCol1.rightMargin = dp(8);
        tvFieldsContainer.addView(colSeason, pCol1);

        LinearLayout colEpisode = new LinearLayout(this);
        colEpisode.setOrientation(LinearLayout.VERTICAL);
        TextView lblEpisode = new TextView(this);
        lblEpisode.setText("Episode #");
        lblEpisode.setTextSize(11f);
        lblEpisode.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        lblEpisode.setTextColor(COLOR_TEXT_MUTED);
        colEpisode.addView(lblEpisode);

        EditText editEpisode = createStyledInput(String.valueOf(initialMetadata.episodeNumber > 0 ? initialMetadata.episodeNumber : 1), android.text.InputType.TYPE_CLASS_NUMBER);
        colEpisode.addView(editEpisode);

        LinearLayout.LayoutParams pCol2 = new LinearLayout.LayoutParams(0, -2, 1.0f);
        pCol2.leftMargin = dp(8);
        tvFieldsContainer.addView(colEpisode, pCol2);
        content.addView(tvFieldsContainer);

        LinearLayout pathBox = createCard(dp(12));
        LinearLayout.LayoutParams pBox = new LinearLayout.LayoutParams(-1, -2);
        pBox.topMargin = dp(12);
        pathBox.setLayoutParams(pBox);

        TextView lblFrom = new TextView(this);
        String resolvedSrc = sourceUri.getPath() != null && sourceUri.getPath().startsWith("/")
                ? sourceUri.getPath()
                : "/storage/emulated/0/Download/" + sourceFilename;
        lblFrom.setText("FROM\n" + resolvedSrc);
        lblFrom.setTextSize(10f);
        lblFrom.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        lblFrom.setTextColor(COLOR_TEXT_MUTED);
        pathBox.addView(lblFrom);

        View sep = UiStyle.createHairlineDivider(this);
        LinearLayout.LayoutParams pSep = new LinearLayout.LayoutParams(-1, dp(1));
        pSep.topMargin = dp(6);
        pSep.bottomMargin = dp(6);
        pathBox.addView(sep, pSep);

        TextView lblTo = new TextView(this);
        lblTo.setTextSize(10.5f);
        lblTo.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        lblTo.setTextColor(0xFFE4E4E7);
        pathBox.addView(lblTo);

        TextView lblExistsWarning = new TextView(this);
        lblExistsWarning.setTextSize(10.5f);
        lblExistsWarning.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        lblExistsWarning.setTextColor(COLOR_WARNING);
        lblExistsWarning.setPadding(0, dp(6), 0, 0);
        lblExistsWarning.setVisibility(View.GONE);
        pathBox.addView(lblExistsWarning);
        content.addView(pathBox);

        Runnable updateDestLabel = () -> {
            String t = sanitizeTitleInput(editTitle.getText().toString());
            int y = parsePositiveInt(editYear.getText().toString(), 0);

            String ext = getFileExtension(sourceFilename);
            if (!MovieFilenameParser.isSupportedMediaExtension(ext)) {
                lblExistsWarning.setVisibility(View.GONE);
                lblTo.setTextColor(0xFFE4E4E7);
                return;
            }

            File baseDir = isTvShow[0] ? MediaStorageManager.getInstance(this).getTvDir() : MediaStorageManager.getInstance(this).getMoviesDir();
            String folder;
            String file;
            if (isTvShow[0]) {
                int s = parsePositiveInt(editSeason.getText().toString(), 1);
                int e = parsePositiveInt(editEpisode.getText().toString(), 1);
                folder = MovieFilenameParser.buildSanitizedTvFolder(t, y, s);
                file = MovieFilenameParser.buildSanitizedTvFile(t, s, e, -1, ext);
                lblTo.setText("TO (TV SHOWS)\n" + baseDir.getAbsolutePath() + "/" + folder + "/" + file);
            } else {
                folder = MovieFilenameParser.buildSanitizedName(t, y, "");
                file = MovieFilenameParser.buildSanitizedName(t, y, ext);
                lblTo.setText("TO (MOVIES)\n" + baseDir.getAbsolutePath() + "/" + folder + "/" + file);
            }

            File destFolder = new File(baseDir, folder);
            File destFileCheck = new File(destFolder, file);

            boolean isContained = false;
            try {
                String canonicalBase = baseDir.getCanonicalPath();
                if (!canonicalBase.endsWith(File.separator)) canonicalBase += File.separator;
                String canonicalDest = destFileCheck.getCanonicalPath();
                if (canonicalDest.startsWith(canonicalBase) && MovieImportManager.isPathContained(baseDir, destFileCheck)) {
                    isContained = true;
                }
            } catch (IOException ignored) {}

            if (isContained && destFileCheck.exists()) {
                lblExistsWarning.setVisibility(View.VISIBLE);
                lblExistsWarning.setText("File already exists (" + MediaStorageManager.formatBytes(destFileCheck.length()) + ") — handled per conflict setting.");
                lblTo.setTextColor(COLOR_WARNING);
            } else {
                lblExistsWarning.setVisibility(View.GONE);
                lblTo.setTextColor(0xFFE4E4E7);
            }
        };

        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int count, int after) { updateDestLabel.run(); }
            @Override public void afterTextChanged(Editable s) {}
        };
        editTitle.addTextChangedListener(watcher);
        editYear.addTextChangedListener(watcher);
        editSeason.addTextChangedListener(watcher);
        editEpisode.addTextChangedListener(watcher);

        btnMovieTab.setOnClickListener(v -> {
            isTvShow[0] = false;
            btnMovieTab.setBackground(createRoundedBackground(Color.WHITE, 0, dp(8)));
            btnMovieTab.setTextColor(Color.BLACK);
            btnTvTab.setBackground(createRoundedBackground(COLOR_ELEVATED, 0, dp(8)));
            btnTvTab.setTextColor(COLOR_TEXT_MUTED);
            tvFieldsContainer.setVisibility(View.GONE);
            updateDestLabel.run();
        });

        btnTvTab.setOnClickListener(v -> {
            isTvShow[0] = true;
            btnTvTab.setBackground(createRoundedBackground(Color.WHITE, 0, dp(8)));
            btnTvTab.setTextColor(Color.BLACK);
            btnMovieTab.setBackground(createRoundedBackground(COLOR_ELEVATED, 0, dp(8)));
            btnMovieTab.setTextColor(COLOR_TEXT_MUTED);
            tvFieldsContainer.setVisibility(View.VISIBLE);
            updateDestLabel.run();
        });

        updateDestLabel.run();

        final boolean[] isMoveSelected = {true};
        LinearLayout opRow = new LinearLayout(this);
        opRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams pOp = new LinearLayout.LayoutParams(-1, -2);
        pOp.topMargin = dp(12);
        opRow.setLayoutParams(pOp);

        Button btnMove = createButton("MOVE (DELETE SOURCE)", Color.WHITE, Color.BLACK);
        Button btnCopy = createButton("COPY (KEEP SOURCE)", COLOR_ELEVATED, COLOR_TEXT_MUTED);

        LinearLayout.LayoutParams pOp1 = new LinearLayout.LayoutParams(0, dp(36), 1.0f);
        pOp1.rightMargin = dp(6);
        opRow.addView(btnMove, pOp1);

        LinearLayout.LayoutParams pOp2 = new LinearLayout.LayoutParams(0, dp(36), 1.0f);
        pOp2.leftMargin = dp(6);
        opRow.addView(btnCopy, pOp2);
        content.addView(opRow);

        btnMove.setOnClickListener(v -> {
            isMoveSelected[0] = true;
            btnMove.setBackground(createRoundedBackground(Color.WHITE, 0, dp(8)));
            btnMove.setTextColor(Color.BLACK);
            btnCopy.setBackground(createRoundedBackground(COLOR_ELEVATED, 0, dp(8)));
            btnCopy.setTextColor(COLOR_TEXT_MUTED);
        });

        btnCopy.setOnClickListener(v -> {
            isMoveSelected[0] = false;
            btnCopy.setBackground(createRoundedBackground(Color.WHITE, 0, dp(8)));
            btnCopy.setTextColor(Color.BLACK);
            btnMove.setBackground(createRoundedBackground(COLOR_ELEVATED, 0, dp(8)));
            btnMove.setTextColor(COLOR_TEXT_MUTED);
        });

        TextView lblConflict = new TextView(this);
        lblConflict.setText("If destination file already exists:");
        lblConflict.setTextSize(10.5f);
        lblConflict.setTextColor(COLOR_TEXT_MUTED);
        lblConflict.setPadding(0, dp(12), 0, dp(4));
        content.addView(lblConflict);

        String[] conflictOptions = {"Keep Both (append number)", "Skip if exists", "Replace destination"};
        final int[] selectedConflict = {0};
        Button btnConflict = createSecondaryButton(conflictOptions[0], COLOR_SURFACE, COLOR_TEXT_PRIMARY);
        btnConflict.setOnClickListener(v -> {
            selectedConflict[0] = (selectedConflict[0] + 1) % conflictOptions.length;
            btnConflict.setText(conflictOptions[selectedConflict[0]]);
        });
        content.addView(btnConflict, new LinearLayout.LayoutParams(-1, dp(38)));

        LinearLayout dlgScreenRow = new LinearLayout(this);
        dlgScreenRow.setOrientation(LinearLayout.HORIZONTAL);
        dlgScreenRow.setGravity(Gravity.CENTER_VERTICAL);
        dlgScreenRow.setPadding(0, dp(12), 0, dp(4));

        LinearLayout dlgScreenTextCol = new LinearLayout(this);
        dlgScreenTextCol.setOrientation(LinearLayout.VERTICAL);

        TextView dlgScreenTitle = new TextView(this);
        dlgScreenTitle.setText("Keep Screen Awake");
        dlgScreenTitle.setTextSize(12f);
        dlgScreenTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        dlgScreenTitle.setTextColor(COLOR_TEXT_PRIMARY);
        dlgScreenTextCol.addView(dlgScreenTitle);

        TextView dlgScreenSub = new TextView(this);
        dlgScreenSub.setText("Prevent screen sleep during transfer");
        dlgScreenSub.setTextSize(10.5f);
        dlgScreenSub.setTextColor(COLOR_TEXT_MUTED);
        dlgScreenTextCol.addView(dlgScreenSub);
        dlgScreenRow.addView(dlgScreenTextCol, new LinearLayout.LayoutParams(0, -2, 1.0f));

        Switch dlgScreenSwitch = createMonochromeSwitch(detectionManager.isKeepScreenOnEnabled());
        dlgScreenSwitch.setOnCheckedChangeListener((b, isChecked) -> detectionManager.setKeepScreenOnEnabled(isChecked));
        dlgScreenRow.addView(dlgScreenSwitch);
        content.addView(dlgScreenRow);

        LinearLayout dlgActionRow = new LinearLayout(this);
        dlgActionRow.setOrientation(LinearLayout.HORIZONTAL);
        dlgActionRow.setPadding(0, dp(14), 0, 0);

        Button btnCancelDialog = createButton("CANCEL", COLOR_ELEVATED, COLOR_TEXT_SECONDARY);
        btnCancelDialog.setOnClickListener(v -> dialog.dismiss());
        dlgActionRow.addView(btnCancelDialog, new LinearLayout.LayoutParams(0, dp(40), 1.0f));

        View dlgBtnGap = new View(this);
        dlgActionRow.addView(dlgBtnGap, new LinearLayout.LayoutParams(dp(8), 1));

        Button btnExecute = createButton("CONFIRM & IMPORT", Color.WHITE, Color.BLACK);
        dlgActionRow.addView(btnExecute, new LinearLayout.LayoutParams(0, dp(40), 1.6f));

        content.addView(dlgActionRow);
        btnExecute.setOnClickListener(v -> {
            dialog.dismiss();

            String finalTitle = sanitizeTitleInput(editTitle.getText().toString());
            int finalYear = parsePositiveInt(editYear.getText().toString(), 0);
            int finalSeason = -1;
            int finalEpisode = -1;
            if (isTvShow[0]) {
                finalSeason = parsePositiveInt(editSeason.getText().toString(), 1);
                finalEpisode = parsePositiveInt(editEpisode.getText().toString(), 1);
            }

            MovieMetadata finalMeta = new MovieMetadata(
                    isTvShow[0] ? MovieFilenameParser.MediaType.TV_SHOW : MovieFilenameParser.MediaType.MOVIE,
                    finalTitle,
                    finalYear,
                    finalSeason,
                    finalEpisode,
                    -1,
                    finalTitle,
                    "",
                    "",
                    0,
                    1.0,
                    "User Confirmed"
            );

            MovieImportManager.ConflictStrategy strategy = resolveStrategy(selectedConflict[0]);
            executeImportTransfer(sourceUri, sourceFilename, finalMeta, isMoveSelected[0], strategy, scannedCardViewToRemoveOnSuccess);
        });

        scroll.addView(content);
        dialog.setContentView(scroll);
        showOledStyledDialog(dialog, 0.94);
    }

    // -- TV Series / Multi-File Batch Confirmation Dialog ----------------------

    private void showBatchConfirmationDialog(List<BatchPickItem> items) {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(18), dp(18), dp(18));
        content.setBackground(UiStyle.borderedRoundedDrawable(Color.BLACK, 0xFF27272A, dp(1), dp(14)));

        TextView title = new TextView(this);
        title.setText("MULTI-IMPORT (" + items.size() + " FILES)");
        title.setTextSize(13.5f);
        title.setLetterSpacing(0.08f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setTextColor(Color.WHITE);
        content.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Review series metadata, season/episode numbers, and transfer mode");
        sub.setTextSize(10.5f);
        sub.setTextColor(COLOR_TEXT_MUTED);
        sub.setPadding(0, dp(3), 0, dp(12));
        content.addView(sub);

        boolean anyTv = false;
        for (BatchPickItem b : items) {
            if (b.parsed.mediaType == MovieFilenameParser.MediaType.TV_SHOW) {
                anyTv = true;
                break;
            }
        }
        // Default to TV Series whenever multi-importing >= 2 files unless clearly all separate movies?
        // Actually default to TV Series when any item is TV Series OR user picked multiple episodes!
        final boolean[] isTvMode = {anyTv || items.size() > 1};

        LinearLayout typeRow = new LinearLayout(this);
        typeRow.setOrientation(LinearLayout.HORIZONTAL);
        typeRow.setPadding(0, 0, 0, dp(10));
        Button btnBatchTv = createButton("TV SERIES (MULTI EPISODE)", isTvMode[0] ? Color.WHITE : COLOR_ELEVATED, isTvMode[0] ? Color.BLACK : COLOR_TEXT_MUTED);
        Button btnBatchMovies = createButton("MOVIES (PER FILE)", isTvMode[0] ? COLOR_ELEVATED : Color.WHITE, isTvMode[0] ? COLOR_TEXT_MUTED : Color.BLACK);
        LinearLayout.LayoutParams tp1 = new LinearLayout.LayoutParams(0, dp(36), 1.0f);
        tp1.rightMargin = dp(6);
        typeRow.addView(btnBatchTv, tp1);
        LinearLayout.LayoutParams tp2 = new LinearLayout.LayoutParams(0, dp(36), 1.0f);
        tp2.leftMargin = dp(6);
        typeRow.addView(btnBatchMovies, tp2);
        content.addView(typeRow);

        BatchPickItem first = items.get(0);
        LinearLayout sharedTvFields = new LinearLayout(this);
        sharedTvFields.setOrientation(LinearLayout.VERTICAL);
        sharedTvFields.setVisibility(isTvMode[0] ? View.VISIBLE : View.GONE);

        TextView lblSeries = new TextView(this);
        lblSeries.setText("Series Name (Shared)");
        lblSeries.setTextSize(11f);
        lblSeries.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        lblSeries.setTextColor(COLOR_TEXT_MUTED);
        sharedTvFields.addView(lblSeries);

        EditText editSeriesTitle = createStyledInput(first.parsed.title, android.text.InputType.TYPE_CLASS_TEXT);
        sharedTvFields.addView(editSeriesTitle);

        LinearLayout yearSeasonRow = new LinearLayout(this);
        yearSeasonRow.setOrientation(LinearLayout.HORIZONTAL);
        yearSeasonRow.setPadding(0, dp(8), 0, 0);

        LinearLayout colYear = new LinearLayout(this);
        colYear.setOrientation(LinearLayout.VERTICAL);
        TextView lblBatchYear = new TextView(this);
        lblBatchYear.setText("Year (Optional)");
        lblBatchYear.setTextSize(10.5f);
        lblBatchYear.setTextColor(COLOR_TEXT_MUTED);
        colYear.addView(lblBatchYear);
        EditText editBatchYear = createStyledInput(first.parsed.year > 0 ? String.valueOf(first.parsed.year) : "", android.text.InputType.TYPE_CLASS_NUMBER);
        colYear.addView(editBatchYear);
        LinearLayout.LayoutParams yLp = new LinearLayout.LayoutParams(0, -2, 1.0f);
        yLp.rightMargin = dp(6);
        yearSeasonRow.addView(colYear, yLp);

        LinearLayout colDefaultSeason = new LinearLayout(this);
        colDefaultSeason.setOrientation(LinearLayout.VERTICAL);
        TextView lblSeasonAll = new TextView(this);
        lblSeasonAll.setText("Set All Season #");
        lblSeasonAll.setTextSize(10.5f);
        lblSeasonAll.setTextColor(COLOR_TEXT_MUTED);
        colDefaultSeason.addView(lblSeasonAll);
        EditText editAllSeason = createStyledInput(String.valueOf(first.seasonNumber), android.text.InputType.TYPE_CLASS_NUMBER);
        colDefaultSeason.addView(editAllSeason);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, -2, 1.0f);
        sLp.leftMargin = dp(6);
        yearSeasonRow.addView(colDefaultSeason, sLp);

        sharedTvFields.addView(yearSeasonRow);
        content.addView(sharedTvFields);

        // Scrollable episode queue list with live editable S/E & destination preview
        int maxQueueH = (int) (getResources().getDisplayMetrics().heightPixels * 0.30);
        ScrollView queueScroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxQueueH, View.MeasureSpec.AT_MOST));
            }
        };
        queueScroll.setVerticalScrollBarEnabled(false);
        queueScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout queueList = new LinearLayout(this);
        queueList.setOrientation(LinearLayout.VERTICAL);
        queueScroll.addView(queueList);

        LinearLayout.LayoutParams qsLp = new LinearLayout.LayoutParams(-1, -2);
        qsLp.topMargin = dp(10);
        content.addView(queueScroll, qsLp);

        final List<TextView> previewViews = new ArrayList<>();
        final List<LinearLayout> seInputRows = new ArrayList<>();
        final List<EditText> seasonInputs = new ArrayList<>();
        final List<EditText> episodeInputs = new ArrayList<>();

        Runnable refreshQueuePreviews = () -> {
            String seriesTitle = sanitizeTitleInput(editSeriesTitle.getText().toString());
            int seriesYear = parsePositiveInt(editBatchYear.getText().toString(), 0);
            for (int i = 0; i < items.size(); i++) {
                BatchPickItem item = items.get(i);
                String ext = getFileExtension(item.filename);
                TextView pv = previewViews.get(i);
                LinearLayout seRow = seInputRows.get(i);
                if (isTvMode[0]) {
                    seRow.setVisibility(View.VISIBLE);
                    int sNum = parsePositiveInt(seasonInputs.get(i).getText().toString(), item.seasonNumber);
                    int eNum = parsePositiveInt(episodeInputs.get(i).getText().toString(), item.episodeNumber);
                    item.seasonNumber = sNum;
                    item.episodeNumber = eNum;
                    String folder = MovieFilenameParser.buildSanitizedTvFolder(seriesTitle, seriesYear, sNum);
                    String file = MovieFilenameParser.buildSanitizedTvFile(seriesTitle, sNum, eNum, -1, ext);
                    pv.setText("TV/" + folder + "/" + file);
                } else {
                    seRow.setVisibility(View.GONE);
                    String folder = MovieFilenameParser.buildSanitizedName(item.parsed.title, item.parsed.year, "");
                    String file = MovieFilenameParser.buildSanitizedName(item.parsed.title, item.parsed.year, ext);
                    pv.setText("Movies/" + folder + "/" + file);
                }
            }
        };

        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            BatchPickItem item = items.get(i);
            LinearLayout itemBox = createCard(dp(10));
            LinearLayout.LayoutParams ibLp = new LinearLayout.LayoutParams(-1, -2);
            if (i > 0) ibLp.topMargin = dp(8);
            itemBox.setLayoutParams(ibLp);

            TextView fnTv = new TextView(this);
            fnTv.setText((i + 1) + ". " + item.filename);
            fnTv.setTextSize(11f);
            fnTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            fnTv.setTextColor(COLOR_TEXT_PRIMARY);
            fnTv.setSingleLine(true);
            fnTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            itemBox.addView(fnTv);

            TextView destPreview = new TextView(this);
            destPreview.setTextSize(9.5f);
            destPreview.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
            destPreview.setTextColor(COLOR_TEXT_SECONDARY);
            destPreview.setPadding(0, dp(2), 0, 0);
            itemBox.addView(destPreview);
            previewViews.add(destPreview);

            LinearLayout seRow = new LinearLayout(this);
            seRow.setOrientation(LinearLayout.HORIZONTAL);
            seRow.setGravity(Gravity.CENTER_VERTICAL);
            seRow.setPadding(0, dp(6), 0, 0);

            TextView lblS = new TextView(this);
            lblS.setText("S");
            lblS.setTextSize(10.5f);
            lblS.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            lblS.setTextColor(COLOR_TEXT_MUTED);
            lblS.setPadding(0, 0, dp(4), 0);
            seRow.addView(lblS);

            EditText edS = createStyledInput(String.valueOf(item.seasonNumber), android.text.InputType.TYPE_CLASS_NUMBER);
            edS.setPadding(dp(8), dp(6), dp(8), dp(6));
            LinearLayout.LayoutParams edSLp = new LinearLayout.LayoutParams(dp(54), -2);
            edSLp.rightMargin = dp(12);
            seRow.addView(edS, edSLp);
            seasonInputs.add(edS);

            TextView lblE = new TextView(this);
            lblE.setText("E");
            lblE.setTextSize(10.5f);
            lblE.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            lblE.setTextColor(COLOR_TEXT_MUTED);
            lblE.setPadding(0, 0, dp(4), 0);
            seRow.addView(lblE);

            EditText edE = createStyledInput(String.valueOf(item.episodeNumber), android.text.InputType.TYPE_CLASS_NUMBER);
            edE.setPadding(dp(8), dp(6), dp(8), dp(6));
            seRow.addView(edE, new LinearLayout.LayoutParams(dp(54), -2));
            episodeInputs.add(edE);

            seInputRows.add(seRow);
            itemBox.addView(seRow);
            queueList.addView(itemBox);

            TextWatcher rowWatcher = new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int count, int after) {
                    if (idx < items.size()) {
                        refreshQueuePreviews.run();
                    }
                }
                @Override public void afterTextChanged(Editable s) {}
            };
            edS.addTextChangedListener(rowWatcher);
            edE.addTextChangedListener(rowWatcher);
        }

        editAllSeason.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int count, int after) {
                int newSeason = parsePositiveInt(s.toString(), 1);
                for (EditText ed : seasonInputs) {
                    ed.setText(String.valueOf(newSeason));
                }
                refreshQueuePreviews.run();
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        TextWatcher topWatcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int count, int after) { refreshQueuePreviews.run(); }
            @Override public void afterTextChanged(Editable s) {}
        };
        editSeriesTitle.addTextChangedListener(topWatcher);
        editBatchYear.addTextChangedListener(topWatcher);

        btnBatchTv.setOnClickListener(v -> {
            isTvMode[0] = true;
            btnBatchTv.setBackground(createRoundedBackground(Color.WHITE, 0, dp(8)));
            btnBatchTv.setTextColor(Color.BLACK);
            btnBatchMovies.setBackground(createRoundedBackground(COLOR_ELEVATED, 0, dp(8)));
            btnBatchMovies.setTextColor(COLOR_TEXT_MUTED);
            sharedTvFields.setVisibility(View.VISIBLE);
            refreshQueuePreviews.run();
        });

        btnBatchMovies.setOnClickListener(v -> {
            isTvMode[0] = false;
            btnBatchMovies.setBackground(createRoundedBackground(Color.WHITE, 0, dp(8)));
            btnBatchMovies.setTextColor(Color.BLACK);
            btnBatchTv.setBackground(createRoundedBackground(COLOR_ELEVATED, 0, dp(8)));
            btnBatchTv.setTextColor(COLOR_TEXT_MUTED);
            sharedTvFields.setVisibility(View.GONE);
            refreshQueuePreviews.run();
        });

        refreshQueuePreviews.run();

        final boolean[] isMoveSelected = {true};
        LinearLayout opRow = new LinearLayout(this);
        opRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams pOp = new LinearLayout.LayoutParams(-1, -2);
        pOp.topMargin = dp(12);
        opRow.setLayoutParams(pOp);

        Button btnMove = createButton("MOVE ALL", Color.WHITE, Color.BLACK);
        Button btnCopy = createButton("COPY ALL", COLOR_ELEVATED, COLOR_TEXT_MUTED);
        LinearLayout.LayoutParams op1 = new LinearLayout.LayoutParams(0, dp(36), 1.0f);
        op1.rightMargin = dp(6);
        opRow.addView(btnMove, op1);
        LinearLayout.LayoutParams op2 = new LinearLayout.LayoutParams(0, dp(36), 1.0f);
        op2.leftMargin = dp(6);
        opRow.addView(btnCopy, op2);
        content.addView(opRow);

        btnMove.setOnClickListener(v -> {
            isMoveSelected[0] = true;
            btnMove.setBackground(createRoundedBackground(Color.WHITE, 0, dp(8)));
            btnMove.setTextColor(Color.BLACK);
            btnCopy.setBackground(createRoundedBackground(COLOR_ELEVATED, 0, dp(8)));
            btnCopy.setTextColor(COLOR_TEXT_MUTED);
        });
        btnCopy.setOnClickListener(v -> {
            isMoveSelected[0] = false;
            btnCopy.setBackground(createRoundedBackground(Color.WHITE, 0, dp(8)));
            btnCopy.setTextColor(Color.BLACK);
            btnMove.setBackground(createRoundedBackground(COLOR_ELEVATED, 0, dp(8)));
            btnMove.setTextColor(COLOR_TEXT_MUTED);
        });

        String[] conflictOptions = {"Conflict: Keep Both", "Conflict: Skip Existing", "Conflict: Replace Existing"};
        final int[] selectedConflict = {0};
        Button btnConflict = createSecondaryButton(conflictOptions[0], COLOR_SURFACE, COLOR_TEXT_PRIMARY);
        btnConflict.setOnClickListener(v -> {
            selectedConflict[0] = (selectedConflict[0] + 1) % conflictOptions.length;
            btnConflict.setText(conflictOptions[selectedConflict[0]]);
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-1, dp(36));
        cLp.topMargin = dp(8);
        content.addView(btnConflict, cLp);

        LinearLayout dlgActionRow = new LinearLayout(this);
        dlgActionRow.setOrientation(LinearLayout.HORIZONTAL);
        dlgActionRow.setPadding(0, dp(14), 0, 0);

        Button btnCancel = createButton("CANCEL", COLOR_ELEVATED, COLOR_TEXT_SECONDARY);
        btnCancel.setOnClickListener(v -> dialog.dismiss());
        dlgActionRow.addView(btnCancel, new LinearLayout.LayoutParams(0, dp(40), 1.0f));

        View gap = new View(this);
        dlgActionRow.addView(gap, new LinearLayout.LayoutParams(dp(8), 1));

        Button btnStartBatch = createButton("START IMPORT (" + items.size() + ")", Color.WHITE, Color.BLACK);
        dlgActionRow.addView(btnStartBatch, new LinearLayout.LayoutParams(0, dp(40), 1.5f));
        content.addView(dlgActionRow);

        btnStartBatch.setOnClickListener(v -> {
            dialog.dismiss();
            String finalSeriesTitle = sanitizeTitleInput(editSeriesTitle.getText().toString());
            int finalSeriesYear = parsePositiveInt(editBatchYear.getText().toString(), 0);
            for (int i = 0; i < items.size(); i++) {
                items.get(i).seasonNumber = parsePositiveInt(seasonInputs.get(i).getText().toString(), items.get(i).seasonNumber);
                items.get(i).episodeNumber = parsePositiveInt(episodeInputs.get(i).getText().toString(), items.get(i).episodeNumber);
            }
            executeBatchImport(
                    items,
                    isTvMode[0],
                    finalSeriesTitle,
                    finalSeriesYear,
                    isMoveSelected[0],
                    resolveStrategy(selectedConflict[0])
            );
        });

        dialog.setContentView(content);
        showOledStyledDialog(dialog, 0.94);
    }

    // -- Live Transfer & Progress Dialog (Single & Multi-Import) ---------------

    private void executeImportTransfer(Uri sourceUri,
                                       String sourceFilename,
                                       MovieMetadata metadata,
                                       boolean isMove,
                                       MovieImportManager.ConflictStrategy strategy,
                                       View cardToRemoveOnSuccess) {

        String ext = MovieImportManager.getFileExtension(sourceFilename);
        if (!MovieFilenameParser.isSupportedMediaExtension(ext)) {
            Toast.makeText(this, "Rejected: Unsupported media format '" + ext + "'", Toast.LENGTH_LONG).show();
            return;
        }

        Dialog progressDialog = new Dialog(this);
        progressDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        progressDialog.setCancelable(false);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackground(UiStyle.borderedRoundedDrawable(Color.BLACK, 0xFF27272A, dp(1), dp(14)));
        layout.setPadding(dp(20), dp(20), dp(20), dp(20));

        TextView title = new TextView(this);
        title.setText(isMove ? "MOVING MEDIA TO FISHBOWL" : "COPYING MEDIA TO FISHBOWL");
        title.setTextSize(13f);
        title.setLetterSpacing(0.08f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setTextColor(Color.WHITE);
        layout.addView(title);

        TextView filenameText = new TextView(this);
        filenameText.setText(sourceFilename);
        filenameText.setTextSize(11f);
        filenameText.setTextColor(COLOR_TEXT_SECONDARY);
        filenameText.setPadding(0, dp(4), 0, dp(14));
        layout.addView(filenameText);

        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        applyMonochromeProgressTint(bar);
        layout.addView(bar, new LinearLayout.LayoutParams(-1, dp(6)));

        TextView statsText = new TextView(this);
        statsText.setText("Preparing transfer...");
        statsText.setTextSize(11f);
        statsText.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        statsText.setTextColor(COLOR_TEXT_MUTED);
        statsText.setPadding(0, dp(10), 0, dp(14));
        layout.addView(statsText);

        Button btnCancel = createButton("CANCEL", 0xFF3F1D24, 0xFFF43F5E);
        btnCancel.setOnClickListener(v -> {
            importManager.cancelCurrentImport();
            statsText.setText("Cancelling transfer...");
            btnCancel.setEnabled(false);
        });
        layout.addView(btnCancel, new LinearLayout.LayoutParams(-1, dp(38)));

        progressDialog.setContentView(layout);
        progressDialog.setOnDismissListener(d -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
        if (detectionManager != null && detectionManager.isKeepScreenOnEnabled()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (progressDialog.getWindow() != null) {
                progressDialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        }
        showOledStyledDialog(progressDialog, 0.90);

        String rootDest = metadata.mediaType == MovieFilenameParser.MediaType.TV_SHOW
                ? MediaStorageManager.getInstance(this).getTvDir().getAbsolutePath()
                : MediaStorageManager.getInstance(this).getMoviesDir().getAbsolutePath();

        importManager.startImport(sourceUri, sourceFilename, rootDest, metadata, isMove, strategy, new MovieImportManager.ImportListener() {
            @Override
            public void onProgress(MovieImportJournal.ImportRecord record, long bytesWritten, long totalBytes, int percent) {
                bar.setProgress(percent);
                String stat = String.format(Locale.ROOT, "%s / %s (%d%%)",
                        MediaStorageManager.formatBytes(bytesWritten),
                        MediaStorageManager.formatBytes(totalBytes),
                        percent);
                statsText.setText(stat);
            }

            @Override
            public void onSuccess(MovieImportJournal.ImportRecord record, boolean jellyfinRefreshed) {
                progressDialog.dismiss();
                removeScannedCardByViewOrKey(cardToRemoveOnSuccess, null);
                refreshHistoryUI();

                String msg = (isMove ? "Moved to Fishbowl:\n" : "Copied to Fishbowl:\n") + record.destinationPath;
                if (jellyfinRefreshed) msg += "\n(Fishbowl library scan dispatched)";
                Toast.makeText(MovieImportActivity.this, msg, Toast.LENGTH_LONG).show();
            }

            @Override
            public void onError(MovieImportJournal.ImportRecord record, String errorMessage) {
                progressDialog.dismiss();
                refreshHistoryUI();
                showOledErrorDialog("Import Failed", errorMessage);
            }

            @Override
            public void onCancelled(MovieImportJournal.ImportRecord record) {
                progressDialog.dismiss();
                refreshHistoryUI();
                Toast.makeText(MovieImportActivity.this, "Import cancelled.", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void executeBatchImport(List<BatchPickItem> queue,
                                    boolean isTvMode,
                                    String sharedSeriesTitle,
                                    int sharedSeriesYear,
                                    boolean isMove,
                                    MovieImportManager.ConflictStrategy strategy) {
        if (queue.isEmpty()) return;

        Dialog progressDialog = new Dialog(this);
        progressDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        progressDialog.setCancelable(false);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackground(UiStyle.borderedRoundedDrawable(Color.BLACK, 0xFF27272A, dp(1), dp(14)));
        layout.setPadding(dp(20), dp(20), dp(20), dp(20));

        TextView title = new TextView(this);
        title.setText("BATCH IMPORT (1 OF " + queue.size() + ")");
        title.setTextSize(13f);
        title.setLetterSpacing(0.08f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setTextColor(Color.WHITE);
        layout.addView(title);

        TextView filenameText = new TextView(this);
        filenameText.setText(queue.get(0).filename);
        filenameText.setTextSize(11f);
        filenameText.setTextColor(COLOR_TEXT_SECONDARY);
        filenameText.setPadding(0, dp(4), 0, dp(12));
        layout.addView(filenameText);

        ProgressBar fileBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        fileBar.setMax(100);
        fileBar.setProgress(0);
        applyMonochromeProgressTint(fileBar);
        layout.addView(fileBar, new LinearLayout.LayoutParams(-1, dp(6)));

        TextView statsText = new TextView(this);
        statsText.setText("Starting batch import...");
        statsText.setTextSize(10.5f);
        statsText.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        statsText.setTextColor(COLOR_TEXT_MUTED);
        statsText.setPadding(0, dp(8), 0, dp(14));
        layout.addView(statsText);

        final boolean[] batchCancelled = {false};
        Button btnCancel = createButton("CANCEL BATCH", 0xFF3F1D24, 0xFFF43F5E);
        btnCancel.setOnClickListener(v -> {
            batchCancelled[0] = true;
            importManager.cancelCurrentImport();
            statsText.setText("Stopping batch import...");
            btnCancel.setEnabled(false);
        });
        layout.addView(btnCancel, new LinearLayout.LayoutParams(-1, dp(38)));

        progressDialog.setContentView(layout);
        progressDialog.setOnDismissListener(d -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
        if (detectionManager != null && detectionManager.isKeepScreenOnEnabled()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (progressDialog.getWindow() != null) {
                progressDialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        }
        showOledStyledDialog(progressDialog, 0.90);

        final int totalCount = queue.size();
        final int[] successCount = {0};
        final List<String> failures = new ArrayList<>();

        final Runnable[] stepRunner = new Runnable[1];
        final int[] currentIndex = {0};

        stepRunner[0] = () -> {
            int idx = currentIndex[0];
            if (batchCancelled[0] || idx >= totalCount) {
                progressDialog.dismiss();
                refreshHistoryUI();
                if (batchCancelled[0]) {
                    Toast.makeText(MovieImportActivity.this,
                            "Batch cancelled (" + successCount[0] + "/" + totalCount + " imported)",
                            Toast.LENGTH_LONG).show();
                } else if (!failures.isEmpty()) {
                    showOledErrorDialog(
                            "Batch Import Completed With Errors",
                            "Imported " + successCount[0] + " of " + totalCount + " files.\n\n" + TextUtils.join("\n", failures)
                    );
                } else {
                    Toast.makeText(MovieImportActivity.this,
                            "Imported " + successCount[0] + " of " + totalCount + " items",
                            Toast.LENGTH_LONG).show();
                }
                return;
            }

            BatchPickItem item = queue.get(idx);
            String ext = MovieImportManager.getFileExtension(item.filename);
            if (!MovieFilenameParser.isSupportedMediaExtension(ext)) {
                failures.add(item.filename + ": Unsupported format (" + ext + ")");
                currentIndex[0]++;
                mainHandler.post(stepRunner[0]);
                return;
            }

            title.setText("BATCH IMPORT (" + (idx + 1) + " OF " + totalCount + ")");
            filenameText.setText(item.filename);
            fileBar.setProgress(0);
            statsText.setText("Preparing file " + (idx + 1) + "/" + totalCount + "...");

            MovieMetadata meta;
            String rootDest;
            if (isTvMode) {
                meta = new MovieMetadata(
                        MovieFilenameParser.MediaType.TV_SHOW,
                        sharedSeriesTitle,
                        sharedSeriesYear,
                        item.seasonNumber,
                        item.episodeNumber,
                        -1,
                        sharedSeriesTitle,
                        "", "", 0, 1.0, "Batch Confirmed"
                );
                rootDest = MediaStorageManager.getInstance(this).getTvDir().getAbsolutePath();
            } else {
                meta = MovieMetadata.fromParsed(item.parsed);
                rootDest = MediaStorageManager.getInstance(this).getMoviesDir().getAbsolutePath();
            }

            importManager.startImport(item.uri, item.filename, rootDest, meta, isMove, strategy, new MovieImportManager.ImportListener() {
                @Override
                public void onProgress(MovieImportJournal.ImportRecord record, long bytesWritten, long totalBytes, int percent) {
                    fileBar.setProgress(percent);
                    statsText.setText(String.format(Locale.ROOT, "File %d/%d · %s / %s (%d%%)",
                            idx + 1, totalCount,
                            MediaStorageManager.formatBytes(bytesWritten),
                            MediaStorageManager.formatBytes(totalBytes),
                            percent));
                }

                @Override
                public void onSuccess(MovieImportJournal.ImportRecord record, boolean jellyfinRefreshed) {
                    successCount[0]++;
                    removeScannedCardByViewOrKey(null, item.scannedKey);
                    refreshHistoryUI();
                    currentIndex[0]++;
                    mainHandler.post(stepRunner[0]);
                }

                @Override
                public void onError(MovieImportJournal.ImportRecord record, String errorMessage) {
                    failures.add(item.filename + ": " + errorMessage);
                    refreshHistoryUI();
                    currentIndex[0]++;
                    mainHandler.post(stepRunner[0]);
                }

                @Override
                public void onCancelled(MovieImportJournal.ImportRecord record) {
                    batchCancelled[0] = true;
                    refreshHistoryUI();
                    currentIndex[0]++;
                    mainHandler.post(stepRunner[0]);
                }
            });
        };

        mainHandler.post(stepRunner[0]);
    }

    private void removeScannedCardByViewOrKey(View explicitCard, String scannedKey) {
        if (scannedFilesContainer == null) return;
        View target = explicitCard;
        if (target == null && scannedKey != null) {
            target = scannedCardsByKey.get(scannedKey);
        }
        if (target != null) {
            scannedFilesContainer.removeView(target);
        }
        if (scannedKey != null) {
            selectedScannedKeys.remove(scannedKey);
            scannedCardsByKey.remove(scannedKey);
            scannedCheckboxesByKey.remove(scannedKey);
            for (int i = currentScannedItems.size() - 1; i >= 0; i--) {
                if (scannedKey.equals(currentScannedItems.get(i).key)) {
                    currentScannedItems.remove(i);
                }
            }
        } else if (explicitCard != null) {
            String foundKey = null;
            for (Map.Entry<String, View> e : scannedCardsByKey.entrySet()) {
                if (e.getValue() == explicitCard) {
                    foundKey = e.getKey();
                    break;
                }
            }
            if (foundKey != null) {
                selectedScannedKeys.remove(foundKey);
                scannedCardsByKey.remove(foundKey);
                scannedCheckboxesByKey.remove(foundKey);
                for (int i = currentScannedItems.size() - 1; i >= 0; i--) {
                    if (foundKey.equals(currentScannedItems.get(i).key)) {
                        currentScannedItems.remove(i);
                    }
                }
            }
        }

        updateBatchToolbarState();
        if (scannedFilesContainer.getChildCount() == 0) {
            TextView empty = new TextView(MovieImportActivity.this);
            empty.setText("All downloaded video files have already been imported!");
            empty.setTextSize(11f);
            empty.setTextColor(COLOR_TEXT_MUTED);
            empty.setPadding(dp(14), dp(16), dp(14), dp(16));
            empty.setBackground(createRoundedBackground(COLOR_SURFACE, COLOR_BORDER, dp(12)));
            scannedFilesContainer.addView(empty);
        }
    }

    private MovieImportManager.ConflictStrategy resolveStrategy(int index) {
        if (index == 1) return MovieImportManager.ConflictStrategy.SKIP;
        if (index == 2) return MovieImportManager.ConflictStrategy.REPLACE;
        return MovieImportManager.ConflictStrategy.KEEP_BOTH;
    }

    private String sanitizeTitleInput(String raw) {
        String t = raw != null ? raw.trim() : "";
        if (t.contains("..") || t.contains("/") || t.contains("\\")) {
            t = t.replace("..", "").replace("/", " ").replace("\\", " ").trim();
        }
        return t.isEmpty() ? "Untitled" : t;
    }

    private int parsePositiveInt(String raw, int fallback) {
        try {
            int val = Integer.parseInt(raw != null ? raw.trim() : "");
            return val > 0 ? val : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private String getFileExtension(String filename) {
        if (filename == null) return "mkv";
        int dot = filename.lastIndexOf('.');
        if (dot > 0 && dot < filename.length() - 1) {
            return filename.substring(dot + 1).toLowerCase(Locale.ROOT);
        }
        return "mkv";
    }

    // -- UI Factory Helpers (Harmonized with UiStyle / HomeScreen) -------------

    private LinearLayout createCard(int paddingPx) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(paddingPx, paddingPx, paddingPx, paddingPx);
        card.setBackground(createRoundedBackground(COLOR_SURFACE, COLOR_BORDER, dp(12)));
        return card;
    }

    private EditText createStyledInput(String initialText, int inputType) {
        EditText ed = new EditText(this);
        ed.setText(initialText);
        ed.setTextSize(12.5f);
        ed.setInputType(inputType);
        ed.setTextColor(COLOR_TEXT_PRIMARY);
        ed.setHintTextColor(COLOR_TEXT_MUTED);
        ed.setBackground(createRoundedBackground(COLOR_ELEVATED, COLOR_BORDER, dp(8)));
        ed.setPadding(dp(12), dp(9), dp(12), dp(9));
        return ed;
    }

    private Switch createMonochromeSwitch(boolean initialChecked) {
        Switch sw = new Switch(this);
        sw.setChecked(initialChecked);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            sw.setThumbTintList(new ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                    new int[]{Color.WHITE, COLOR_TEXT_MUTED}
            ));
            sw.setTrackTintList(new ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                    new int[]{COLOR_SUCCESS, COLOR_CONTROL_DARK}
            ));
        }
        return sw;
    }

    private void applyMonochromeProgressTint(ProgressBar bar) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            bar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
            bar.setProgressBackgroundTintList(ColorStateList.valueOf(COLOR_CONTROL_DARK));
        }
    }

    private void showOledErrorDialog(String title, String message) {
        TextView tv = new TextView(this);
        tv.setText(message != null ? message : "Unknown error");
        tv.setTextSize(12f);
        tv.setTextColor(COLOR_TEXT_SECONDARY);
        tv.setLineSpacing(dp(2), 1.15f);
        UiStyle.showOledDialog(this, title, null, tv, null, 0, null, "OK", null);
    }

    private void showOledStyledDialog(Dialog dialog, double widthFraction) {
        dialog.show();
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setDimAmount(0.85f);
            win.setLayout((int) (getResources().getDisplayMetrics().widthPixels * widthFraction), -2);
        }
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

    private Button createButton(String text, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(11.5f);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setTextColor(textColor);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        b.setBackground(createRoundedBackground(bgColor, 0, dp(10)));
        return b;
    }

    private Button createSecondaryButton(String text, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(11f);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setTextColor(textColor);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        b.setBackground(createRoundedBackground(bgColor, COLOR_BORDER, dp(10)));
        return b;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (isFinishing() && !isChangingConfigurations() && journal != null && importManager != null && !importManager.isBusy()) {
            journal.clearSessionHistory();
        }
    }
}
