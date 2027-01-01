package com.fishbowl.app.repair

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.fishbowl.app.R
import com.fishbowl.app.ui.UiStyle
import java.io.File
import java.util.Locale

/**
 * Minimal OLED MKV Container Repair & Library Health Check screen backed by
 * MkvRepairService so inspections, remuxing, and full-library scans survive
 * leaving the app or locking the screen.
 */
class MkvRepairActivity : AppCompatActivity(), MkvRepairService.Listener {

    private var lastToastSeq = 0L
    private var lastRenderedInspection: MkvInspectionReport? = null
    private var lastRenderedResult: MkvRepairResult? = null
    private var lastRenderedNotesCount = -1
    private var lastRenderedHealth: LibraryHealthReport? = null
    private var lastRenderedBatch: BatchRepairSummary? = null

    private lateinit var tvSelectedFile: TextView
    private lateinit var btnSelect: Button
    private lateinit var btnBatchSelect: Button
    private lateinit var btnInspect: Button
    private lateinit var btnRepair: Button
    private lateinit var btnCancel: Button
    private lateinit var btnVerify: Button
    private lateinit var btnKeepCopy: Button
    private lateinit var btnReplaceOriginal: Button
    private lateinit var btnScanHealth: Button
    private lateinit var tvHealthBadge: TextView
    private lateinit var healthSummaryContainer: LinearLayout
    private lateinit var healthListContainer: LinearLayout

    private lateinit var progressContainer: LinearLayout
    private lateinit var progressStatusTv: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressPctTv: TextView

    private lateinit var optionsContainer: LinearLayout
    private lateinit var batchResultContainer: LinearLayout
    private lateinit var inspectContainer: LinearLayout
    private lateinit var verifyContainer: LinearLayout
    private lateinit var actionsAfterContainer: LinearLayout

    // Editable repair options (lossless defaults preserve everything untouched)
    private var optRebuildIndex = true
    private var optRepairTimestamps = false
    private var optCuesToFront = false
    private var optAudioDelayMs = 0
    private var optContainerTitle: String? = null
    private val optSelectedStreams = LinkedHashSet<Int>()
    private var optTrackSelectionActive = false
    private var optDefaultAudioIndex: Int? = null
    private var optDefaultSubIndex: Int? = null
    private val optStreamTitles = LinkedHashMap<Int, String>()
    private val optStreamLangs = LinkedHashMap<Int, String>()
    private var pendingBatchUrisForFolder: List<Uri> = emptyList()

    private val openMkvLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            onMkvSelected(uri)
        }
    }

    private val openBatchMkvLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        uris.forEach { tryTakePersistablePermissions(it) }
        pendingBatchUrisForFolder = uris
        Toast.makeText(this, "Pick a destination folder for repaired copies (originals stay untouched).", Toast.LENGTH_LONG).show()
        pickBatchOutputTreeLauncher.launch(null)
    }

    private val pickBatchOutputTreeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        val uris = pendingBatchUrisForFolder
        pendingBatchUrisForFolder = emptyList()
        if (treeUri == null || uris.isEmpty()) return@registerForActivityResult
        tryTakePersistablePermissions(treeUri)
        MkvRepairService.startBatchRepairUris(this, uris, treeUri, MkvRepairOptions())
    }

    private val saveAsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("video/x-matroska")
    ) { targetUri ->
        val tempFile = MkvRepairService.getState().repairResult?.tempOutputFile
        if (targetUri == null || tempFile == null || !tempFile.exists()) return@registerForActivityResult
        MkvRepairService.startSaveCopyToUri(this, targetUri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lastToastSeq = MkvRepairService.getState().toastSeq
        configureSystemBars()
        setContentView(buildRootView())
        applyState(MkvRepairService.getState(), forceFullRender = true)
    }

    override fun onStart() {
        super.onStart()
        MkvRepairService.setUiVisible(this, true)
        MkvRepairService.addListener(this)
    }

    override fun onStop() {
        super.onStop()
        MkvRepairService.removeListener(this)
        MkvRepairService.setUiVisible(this, false)
    }

    override fun onStateChanged(state: MkvRepairService.State) {
        if (isFinishing || isDestroyed) return
        applyState(state, forceFullRender = false)
    }

    private fun configureSystemBars() {
        val bg = UiStyle.bg(this)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        val light = !UiStyle.isDark(this)
        WindowCompat.getInsetsController(window, window.decorView)?.apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    private fun buildRootView(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.bg(this@MkvRepairActivity))
        }
        ViewCompat.setOnApplyWindowInsetsListener(outer) { v, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(0, sb.top, 0, nb.bottom)
            insets
        }

        outer.addView(UiStyle.buildScreenHeader(this, "MKV REPAIR", "REPAIR • HEALTH", Runnable { finish() }))

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setFillViewport(true)
            setBackgroundColor(UiStyle.bg(this@MkvRepairActivity))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(36))
        }

        content.addView(buildControlsCard())

        progressContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createCardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        }
        progressStatusTv = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        }
        progressContainer.addView(progressStatusTv)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(UiStyle.primaryBtnBg(this@MkvRepairActivity))
            progressBackgroundTintList = ColorStateList.valueOf(UiStyle.controlStrongBg(this@MkvRepairActivity))
            indeterminateTintList = ColorStateList.valueOf(UiStyle.primaryBtnBg(this@MkvRepairActivity))
        }
        progressContainer.addView(progressBar, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(10) })

        val progressFooter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }
        val pctCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        progressPctTv = TextView(this).apply {
            text = "0%"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }
        pctCol.addView(progressPctTv)
        pctCol.addView(TextView(this).apply {
            text = "Runs in background. Safe to leave this screen."
            textSize = 10f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, dp(2), 0, 0)
        })
        progressFooter.addView(pctCol, LinearLayout.LayoutParams(0, -2, 1.0f))

        btnCancel = UiStyle.createActionButton(this, "CANCEL", UiStyle.destructiveBg(this), UiStyle.destructiveFg(this)).apply {
            contentDescription = "Cancel active MKV repair operation"
            setOnClickListener {
                MkvRepairService.cancel(this@MkvRepairActivity)
            }
        }
        progressFooter.addView(btnCancel, LinearLayout.LayoutParams(dp(96), dp(36)))
        progressContainer.addView(progressFooter)
        content.addView(progressContainer)

        batchResultContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createCardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        }
        content.addView(batchResultContainer)

        content.addView(buildLibraryHealthCard())

        optionsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        }
        content.addView(optionsContainer)

        inspectContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createCardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        }
        content.addView(inspectContainer)

        verifyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createCardBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        }
        content.addView(verifyContainer)

        actionsAfterContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        btnVerify = createSecondaryButton("VERIFY RESULT", UiStyle.controlBg(this), UiStyle.primaryText(this)).apply {
            setOnClickListener { MkvRepairService.startReverify(this@MkvRepairActivity) }
        }
        actionsAfterContainer.addView(btnVerify, LinearLayout.LayoutParams(-1, dp(42)))

        btnKeepCopy = UiStyle.createActionButton(this, "KEEP REPAIRED FILE", UiStyle.primaryBtnBg(this), UiStyle.primaryBtnFg(this)).apply {
            setOnClickListener { onKeepRepairedCopy() }
        }
        actionsAfterContainer.addView(btnKeepCopy, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) })

        btnReplaceOriginal = UiStyle.createActionButton(this, "REPLACE ORIGINAL", UiStyle.destructiveBg(this), UiStyle.destructiveFg(this)).apply {
            setOnClickListener { confirmReplaceOriginal() }
        }
        actionsAfterContainer.addView(btnReplaceOriginal, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(8) })
        content.addView(actionsAfterContainer)

        scroll.addView(content)
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1.0f))
        return outer
    }

    private fun buildControlsCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createCardBg()
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        card.addView(TextView(this).apply {
            text = "MATROSKA CONTAINER REPAIR"
            textSize = 10.5f
            letterSpacing = 0.08f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        })
        card.addView(TextView(this).apply {
            text = "Rebuilds missing or nested SeekHead, Info, Tracks, and Cues indexes using bundled FFmpeg stream copy. Continues safely in the background and never overwrites originals automatically."
            textSize = 11f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, dp(5), 0, dp(12))
        })

        btnSelect = UiStyle.createActionButton(this, "SELECT MKV", UiStyle.primaryBtnBg(this), UiStyle.primaryBtnFg(this)).apply {
            setOnClickListener {
                openMkvLauncher.launch(arrayOf("video/x-matroska", "video/*", "application/octet-stream"))
            }
        }
        card.addView(btnSelect, LinearLayout.LayoutParams(-1, dp(44)))

        btnBatchSelect = createSecondaryButton("BATCH REPAIR (MULTI-SELECT)", UiStyle.controlStrongBg(this), UiStyle.primaryText(this)).apply {
            setOnClickListener {
                openBatchMkvLauncher.launch(arrayOf("video/x-matroska", "video/*", "application/octet-stream"))
            }
        }
        card.addView(btnBatchSelect, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(8) })

        tvSelectedFile = TextView(this).apply {
            text = "No file selected."
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.mutedText(this@MkvRepairActivity))
            setPadding(0, dp(8), 0, dp(10))
        }
        card.addView(tvSelectedFile)

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnInspect = createSecondaryButton("INSPECT", UiStyle.controlStrongBg(this), UiStyle.primaryText(this)).apply {
            setOnClickListener { onInspectPressed() }
        }
        btnRepair = createSecondaryButton("REPAIR", UiStyle.controlBg(this), UiStyle.primaryText(this)).apply {
            setOnClickListener {
                MkvRepairService.startRepair(this@MkvRepairActivity, currentRepairOptions(MkvRepairService.getState().inspectionReport))
            }
        }
        btnRow.addView(btnInspect, LinearLayout.LayoutParams(0, dp(42), 1.0f).apply { rightMargin = dp(8) })
        btnRow.addView(btnRepair, LinearLayout.LayoutParams(0, dp(42), 1.0f))
        card.addView(btnRow)
        return card
    }

    private fun buildLibraryHealthCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createCardBg()
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(this).apply {
            text = "LIBRARY HEALTH CHECK"
            textSize = 10.5f
            letterSpacing = 0.08f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        tvHealthBadge = TextView(this).apply {
            text = "READY"
            textSize = 10f
            letterSpacing = 0.08f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        }
        headerRow.addView(tvHealthBadge)
        card.addView(headerRow)

        card.addView(TextView(this).apply {
            text = "Checks Movies, TV Series, and saved folders for missing SeekHead/Cues indexes, corrupt headers, 0-byte files, and FFprobe errors."
            textSize = 11f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, dp(5), 0, dp(12))
        })

        btnScanHealth = createSecondaryButton("SCAN LIBRARY FILES", UiStyle.controlStrongBg(this), UiStyle.primaryText(this)).apply {
            setOnClickListener { MkvRepairService.startLibraryHealthScan(this@MkvRepairActivity) }
        }
        card.addView(btnScanHealth, LinearLayout.LayoutParams(-1, dp(42)))

        healthSummaryContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        card.addView(healthSummaryContainer)

        healthListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }
        card.addView(healthListContainer)
        return card
    }

    private fun onMkvSelected(uri: Uri) {
        val hasWrite = tryTakePersistablePermissions(uri)
        MkvRepairService.startInspectUri(this, uri, hasWrite)
    }

    private fun onInspectPressed() {
        val state = MkvRepairService.getState()
        val src = state.stagedSource
        if (src != null && src.isDirectPosix) {
            MkvRepairService.startInspectLibraryFile(this, src.file, autoRepair = false, preloadedReport = null)
        } else {
            val uri = state.selectedUri ?: return
            MkvRepairService.startInspectUri(this, uri, state.hasWritePermission)
        }
    }

    private fun tryTakePersistablePermissions(uri: Uri): Boolean {
        return try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            true
        } catch (_: Throwable) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {}
            false
        }
    }

    private fun onKeepRepairedCopy() {
        val state = MkvRepairService.getState()
        val src = state.stagedSource ?: return
        val tempFile = state.repairResult?.tempOutputFile ?: return
        if (state.isBusy || !tempFile.exists()) return
        if (src.isDirectPosix) {
            MkvRepairService.startSaveCopyAlongside(this)
        } else {
            saveAsLauncher.launch(buildSuggestedRepairedName(src.displayName))
        }
    }

    private fun confirmReplaceOriginal() {
        val state = MkvRepairService.getState()
        val src = state.stagedSource ?: return
        if (state.repairResult?.tempOutputFile == null) return
        val message = TextView(this).apply {
            text = if (src.isDirectPosix) {
                "Replace \"${src.displayName}\" with the verified repaired file? Fishbowl backs up the original until replacement succeeds and removes the backup afterward."
            } else {
                "Overwrite the selected Storage Access Framework document \"${src.displayName}\" with the verified repaired file? Some document providers do not support rollback if interrupted."
            }
            textSize = 12f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setLineSpacing(dp(2).toFloat(), 1.15f)
        }
        UiStyle.showOledDialog(
            this,
            "Replace Original MKV",
            src.displayName,
            message,
            "REPLACE",
            UiStyle.COLOR_DANGER,
            Runnable { MkvRepairService.startReplaceOriginal(this) },
            "CANCEL",
            null
        )
    }

    private fun applyState(state: MkvRepairService.State, forceFullRender: Boolean) {
        if (state.toastSeq > lastToastSeq && !state.toastMessage.isNullOrBlank()) {
            lastToastSeq = state.toastSeq
            Toast.makeText(this, state.toastMessage, Toast.LENGTH_LONG).show()
        }

        val insp = state.inspectionReport
        val src = state.stagedSource
        when {
            insp != null && insp.errorMessage.isNullOrBlank() -> {
                tvSelectedFile.text = "${insp.displayName} (${MkvRepairEngine.formatCompactBytes(insp.sizeBytes)})"
                tvSelectedFile.setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            }
            src != null -> {
                tvSelectedFile.text = "${src.displayName} (${MkvRepairEngine.formatCompactBytes(src.sizeBytes)})"
                tvSelectedFile.setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            }
            state.selectedUri != null -> {
                tvSelectedFile.text = state.selectedUri.lastPathSegment ?: state.selectedUri.toString()
                tvSelectedFile.setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            }
            else -> {
                tvSelectedFile.text = "No file selected."
                tvSelectedFile.setTextColor(UiStyle.COLOR_MUTED_TEXT)
            }
        }

        progressContainer.visibility = if (state.isBusy) View.VISIBLE else View.GONE
        if (state.isBusy) {
            progressStatusTv.text = state.progressMessage.ifBlank { state.progressTitle }
            val indeterminate = state.progressPercent < 0
            progressBar.isIndeterminate = indeterminate
            if (indeterminate) {
                progressPctTv.text = "Working..."
            } else {
                val p = state.progressPercent.coerceIn(0, 100)
                progressBar.progress = p
                progressPctTv.text = "$p%"
            }
            btnCancel.isEnabled = !state.cancelRequested
            btnCancel.alpha = if (btnCancel.isEnabled) 1.0f else 0.5f
        }

        if (forceFullRender || state.healthReport !== lastRenderedHealth) {
            lastRenderedHealth = state.healthReport
            renderHealthReport(state.healthReport, state.isBusy)
        } else {
            updateHealthActionButtonsEnabled(!state.isBusy)
        }

        if (forceFullRender || insp !== lastRenderedInspection) {
            lastRenderedInspection = insp
            if (insp != null) {
                resetOptionsForReport(insp)
                renderRepairOptionsCard(insp)
                renderInspectionReport(insp)
            } else {
                optionsContainer.visibility = View.GONE
                inspectContainer.visibility = View.GONE
            }
        }

        if (forceFullRender || state.batchSummary !== lastRenderedBatch) {
            lastRenderedBatch = state.batchSummary
            renderBatchSummary(state.batchSummary)
        }

        if (forceFullRender || state.repairResult !== lastRenderedResult || state.resultNotes.size != lastRenderedNotesCount) {
            lastRenderedResult = state.repairResult
            lastRenderedNotesCount = state.resultNotes.size
            val res = state.repairResult
            if (res != null) {
                renderRepairResult(res, state.resultNotes, state)
            } else {
                verifyContainer.visibility = View.GONE
                actionsAfterContainer.visibility = View.GONE
            }
        }

        updateControlStates(state)
    }

    private fun renderHealthReport(report: LibraryHealthReport?, isBusy: Boolean) {
        healthSummaryContainer.removeAllViews()
        healthListContainer.removeAllViews()

        if (report == null) {
            tvHealthBadge.text = "READY"
            tvHealthBadge.setTextColor(UiStyle.COLOR_MUTED_TEXT)
            healthSummaryContainer.visibility = View.GONE
            healthListContainer.visibility = View.GONE
            return
        }

        val badgeText: String
        val badgeColor: Int
        when {
            report.cancelled -> {
                badgeText = "CANCELLED"
                badgeColor = UiStyle.COLOR_MUTED_TEXT
            }
            report.brokenCount > 0 -> {
                badgeText = "${report.brokenCount} BROKEN"
                badgeColor = UiStyle.COLOR_DANGER
            }
            report.warningCount > 0 -> {
                badgeText = "${report.warningCount} NEEDS REPAIR"
                badgeColor = UiStyle.COLOR_WARNING
            }
            report.totalFiles == 0 -> {
                badgeText = "EMPTY"
                badgeColor = UiStyle.COLOR_MUTED_TEXT
            }
            else -> {
                badgeText = "ALL HEALTHY"
                badgeColor = UiStyle.COLOR_SUCCESS
            }
        }
        tvHealthBadge.text = badgeText
        tvHealthBadge.setTextColor(badgeColor)

        healthSummaryContainer.visibility = View.VISIBLE
        healthSummaryContainer.addView(createCountTile("HEALTHY", report.healthyCount.toString(), UiStyle.COLOR_SUCCESS),
            LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(6) })
        healthSummaryContainer.addView(createCountTile("NEEDS REPAIR", report.warningCount.toString(), UiStyle.COLOR_WARNING),
            LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(6) })
        healthSummaryContainer.addView(createCountTile("BROKEN", report.brokenCount.toString(), UiStyle.COLOR_DANGER),
            LinearLayout.LayoutParams(0, -2, 1.0f))

        healthListContainer.visibility = View.VISIBLE
        if (report.items.isEmpty()) {
            healthListContainer.addView(detailLine("No media files found in Movies, TV Series, or saved folders.", UiStyle.mutedText(this)))
            return
        }

        val repairableMkv = report.items.filter { it.canRepairContainer && it.extension == "mkv" }
        if (repairableMkv.size >= 2) {
            val btnRepairAll = UiStyle.createActionButton(
                this,
                "REPAIR ALL FLAGGED (${repairableMkv.size})",
                UiStyle.primaryBtnBg(this),
                UiStyle.primaryBtnFg(this)
            ).apply {
                tag = "health_action_btn"
                textSize = 10.5f
                isEnabled = !isBusy
                alpha = if (!isBusy) 1.0f else 0.45f
                setOnClickListener {
                    MkvRepairService.startBatchRepairFiles(this@MkvRepairActivity, repairableMkv.map { it.file })
                }
            }
            healthListContainer.addView(btnRepairAll, LinearLayout.LayoutParams(-1, dp(38)).apply { bottomMargin = dp(8) })
        }

        for ((idx, item) in report.items.withIndex()) {
            if (idx > 0) {
                healthListContainer.addView(UiStyle.createHairlineDivider(this))
            }
            healthListContainer.addView(buildHealthItemRow(item, !isBusy))
        }
    }

    private fun createCountTile(label: String, value: String, valueColor: Int): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiStyle.borderedRoundedDrawable(UiStyle.controlBg(this@MkvRepairActivity), UiStyle.borderColor(this@MkvRepairActivity), dp(1), dp(8))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(TextView(this@MkvRepairActivity).apply {
                text = value
                textSize = 15f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(valueColor)
            })
            addView(TextView(this@MkvRepairActivity).apply {
                text = label
                textSize = 8.5f
                letterSpacing = 0.06f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, dp(2), 0, 0)
            })
        }
    }

    private fun buildHealthItemRow(item: LibraryFileHealthItem, enabled: Boolean): View {
        val statusColor = when (item.status) {
            LibraryHealthStatus.HEALTHY -> UiStyle.COLOR_SUCCESS
            LibraryHealthStatus.WARNING -> UiStyle.COLOR_WARNING
            LibraryHealthStatus.BROKEN -> UiStyle.COLOR_DANGER
        }
        val statusLabel = when (item.status) {
            LibraryHealthStatus.HEALTHY -> "HEALTHY"
            LibraryHealthStatus.WARNING -> "NEEDS REPAIR"
            LibraryHealthStatus.BROKEN -> "BROKEN"
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(10))

            val topRow = LinearLayout(this@MkvRepairActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this@MkvRepairActivity).apply {
                text = item.displayName
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(8) })
            topRow.addView(TextView(this@MkvRepairActivity).apply {
                text = statusLabel
                textSize = 9.5f
                letterSpacing = 0.06f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(statusColor)
            })
            addView(topRow)

            addView(TextView(this@MkvRepairActivity).apply {
                text = "${item.category} · ${MkvRepairEngine.formatCompactBytes(item.sizeBytes)} · ${item.extension.uppercase(Locale.ROOT)}"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, dp(2), 0, 0)
            })

            addView(TextView(this@MkvRepairActivity).apply {
                text = item.issueSummary
                textSize = 10.5f
                setTextColor(if (item.status == LibraryHealthStatus.HEALTHY) UiStyle.COLOR_SECONDARY_TEXT else statusColor)
                setPadding(0, dp(3), 0, 0)
            })

            val actionRow = LinearLayout(this@MkvRepairActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
            }
            val btnInspectItem = createSecondaryButton("INSPECT", UiStyle.controlBg(this@MkvRepairActivity), UiStyle.primaryText(this@MkvRepairActivity)).apply {
                tag = "health_action_btn"
                textSize = 10f
                isEnabled = enabled
                alpha = if (enabled) 1.0f else 0.45f
                setOnClickListener {
                    MkvRepairService.startInspectLibraryFile(
                        this@MkvRepairActivity,
                        item.file,
                        autoRepair = false,
                        preloadedReport = item.inspectionReport
                    )
                }
            }
            actionRow.addView(btnInspectItem, LinearLayout.LayoutParams(0, dp(34), 1.0f))

            if (item.canRepairContainer && item.extension == "mkv") {
                actionRow.addView(View(this@MkvRepairActivity), LinearLayout.LayoutParams(dp(8), 1))
                val btnRepairItem = UiStyle.createActionButton(this@MkvRepairActivity, "REPAIR", Color.WHITE, Color.BLACK).apply {
                    tag = "health_action_btn"
                    textSize = 10f
                    isEnabled = enabled
                    alpha = if (enabled) 1.0f else 0.45f
                    setOnClickListener {
                        MkvRepairService.startInspectLibraryFile(
                            this@MkvRepairActivity,
                            item.file,
                            autoRepair = true,
                            preloadedReport = item.inspectionReport
                        )
                    }
                }
                actionRow.addView(btnRepairItem, LinearLayout.LayoutParams(0, dp(34), 1.0f))
            }
            addView(actionRow)
        }
    }

    private fun updateHealthActionButtonsEnabled(enabled: Boolean) {
        for (i in 0 until healthListContainer.childCount) {
            val child = healthListContainer.getChildAt(i)
            val stack = ArrayDeque<View>()
            stack.add(child)
            while (stack.isNotEmpty()) {
                val v = stack.removeFirst()
                if (v is Button && v.tag == "health_action_btn") {
                    v.isEnabled = enabled
                    v.alpha = if (enabled) 1.0f else 0.45f
                } else if (v is android.view.ViewGroup) {
                    for (j in 0 until v.childCount) {
                        stack.add(v.getChildAt(j))
                    }
                }
            }
        }
    }

    private fun renderInspectionReport(report: MkvInspectionReport) {
        inspectContainer.removeAllViews()
        inspectContainer.visibility = View.VISIBLE

        inspectContainer.addView(sectionHeader("INSPECTION RESULT"))
        if (!report.errorMessage.isNullOrBlank()) {
            inspectContainer.addView(detailLine(report.errorMessage, UiStyle.COLOR_DANGER))
            return
        }

        inspectContainer.addView(UiStyle.createSpecRow(this, "File", report.displayName))
        inspectContainer.addView(UiStyle.createSpecRow(this, "Size", MkvRepairEngine.formatCompactBytes(report.sizeBytes)))
        report.durationSeconds?.let {
            inspectContainer.addView(UiStyle.createSpecRow(this, "Duration", formatDuration(it)))
        }
        val seekStatus = if (report.seekHeadReport.isHealthy) "Healthy" else "Needs Repair"
        val seekColor = if (report.seekHeadReport.isHealthy) UiStyle.COLOR_SUCCESS else UiStyle.COLOR_WARNING
        inspectContainer.addView(statusRow("SeekHead", seekStatus, seekColor))

        inspectContainer.addView(UiStyle.createDivider(this, 8))
        inspectContainer.addView(sectionHeader("VIDEO (${report.videoStreams.size})"))
        if (report.videoStreams.isEmpty()) {
            inspectContainer.addView(detailLine("None detected", UiStyle.COLOR_MUTED_TEXT))
        } else {
            report.videoStreams.forEach { s ->
                val res = if (s.width != null && s.height != null) "${s.width}x${s.height}" else null
                val bits = s.bitDepth?.let { "${it}-bit" }
                val line = listOfNotNull(s.codec.uppercase(Locale.ROOT), s.profile, res, bits, s.hdrFormat).joinToString(" · ")
                inspectContainer.addView(detailLine(line, UiStyle.primaryText(this)))
            }
        }

        inspectContainer.addView(UiStyle.createDivider(this, 8))
        inspectContainer.addView(sectionHeader("AUDIO (${report.audioStreams.size})"))
        if (report.audioStreams.isEmpty()) {
            inspectContainer.addView(detailLine("None detected", UiStyle.COLOR_MUTED_TEXT))
        } else {
            report.audioStreams.forEachIndexed { idx, s ->
                val ch = s.channelLayout ?: s.channels?.let { "${it}ch" }
                val sr = s.sampleRate?.let { "${it / 1000} kHz" }
                val line = listOfNotNull(s.codec.uppercase(Locale.ROOT), ch, s.language?.uppercase(Locale.ROOT), sr).joinToString(" · ")
                inspectContainer.addView(detailLine("${idx + 1}. $line", UiStyle.COLOR_PRIMARY_TEXT))
            }
        }

        inspectContainer.addView(UiStyle.createDivider(this, 8))
        inspectContainer.addView(sectionHeader("SUBTITLES (${report.subtitleStreams.size})"))
        if (report.subtitleStreams.isEmpty()) {
            inspectContainer.addView(detailLine("None", UiStyle.COLOR_MUTED_TEXT))
        } else {
            report.subtitleStreams.forEachIndexed { idx, s ->
                val flags = listOfNotNull(
                    if (s.isDefault) "Default" else null,
                    if (s.isForced) "Forced" else null
                ).joinToString(", ").takeIf { it.isNotEmpty() }
                val line = listOfNotNull(s.codec.uppercase(Locale.ROOT), s.language?.uppercase(Locale.ROOT), flags).joinToString(" · ")
                inspectContainer.addView(detailLine("${idx + 1}. $line", UiStyle.COLOR_PRIMARY_TEXT))
            }
        }

        if (report.attachmentStreams.isNotEmpty() || report.chapterCount > 0) {
            inspectContainer.addView(UiStyle.createDivider(this, 8))
            inspectContainer.addView(sectionHeader("ATTACHMENTS & CHAPTERS"))
            inspectContainer.addView(
                detailLine("Attachments: ${report.attachmentStreams.size} · Chapters: ${report.chapterCount}", UiStyle.COLOR_SECONDARY_TEXT)
            )
        }

        if (report.metadata.isNotEmpty()) {
            inspectContainer.addView(UiStyle.createDivider(this, 8))
            inspectContainer.addView(sectionHeader("CONTAINER METADATA"))
            report.metadata.entries.take(6).forEach { (k, v) ->
                inspectContainer.addView(detailLine("$k: $v", UiStyle.COLOR_SECONDARY_TEXT))
            }
        }

        if (report.warnings.isNotEmpty()) {
            inspectContainer.addView(UiStyle.createDivider(this, 8))
            inspectContainer.addView(sectionHeader("WARNINGS (${report.warnings.size})"))
            report.warnings.take(8).forEach { w ->
                inspectContainer.addView(detailLine(w, UiStyle.COLOR_WARNING))
            }
        }
    }

    private fun renderRepairResult(res: MkvRepairResult, notes: List<String>, state: MkvRepairService.State) {
        verifyContainer.removeAllViews()
        verifyContainer.visibility = View.VISIBLE
        verifyContainer.addView(sectionHeader("REPAIR & VERIFICATION"))

        if (!res.success || res.verification == null) {
            verifyContainer.addView(statusRow("Result", "Failed", UiStyle.COLOR_DANGER))
            verifyContainer.addView(detailLine(res.errorMessage ?: "Container remux failed.", UiStyle.COLOR_SECONDARY_TEXT))
            actionsAfterContainer.visibility = View.GONE
            return
        }

        val v = res.verification
        verifyContainer.addView(statusRow("Result", "Verified", UiStyle.COLOR_SUCCESS))
        verifyContainer.addView(statusRow("SeekHead", if (v.seekHeadHealthy) "Healthy" else "Invalid", if (v.seekHeadHealthy) UiStyle.COLOR_SUCCESS else UiStyle.COLOR_DANGER))
        verifyContainer.addView(UiStyle.createSpecRow(this, "Video Streams", "${v.originalVideoCount} -> ${v.repairedVideoCount}"))
        verifyContainer.addView(UiStyle.createSpecRow(this, "Audio Streams", "${v.originalAudioCount} -> ${v.repairedAudioCount}"))
        verifyContainer.addView(UiStyle.createSpecRow(this, "Subtitles", "${v.originalSubtitleCount} -> ${v.repairedSubtitleCount}"))
        verifyContainer.addView(UiStyle.createSpecRow(this, "Attachments", "${v.originalAttachmentCount} -> ${v.repairedAttachmentCount}"))
        verifyContainer.addView(UiStyle.createSpecRow(this, "Size", "${MkvRepairEngine.formatCompactBytes(v.originalSizeBytes)} -> ${MkvRepairEngine.formatCompactBytes(v.repairedSizeBytes)}"))
        v.durationDeltaSeconds?.let { delta ->
            verifyContainer.addView(UiStyle.createSpecRow(this, "Duration Drift", String.format(Locale.US, "%.2fs", delta)))
        }
        verifyContainer.addView(UiStyle.createSpecRow(this, "Method", modeLabel(res.usedMode)))
        res.skippedStreamsNote?.let { verifyContainer.addView(detailLine(it, UiStyle.COLOR_WARNING)) }
        v.warnings.forEach { w -> verifyContainer.addView(detailLine(w, UiStyle.COLOR_WARNING)) }

        notes.forEach { note ->
            verifyContainer.addView(UiStyle.createDivider(this, 8))
            verifyContainer.addView(detailLine(note, UiStyle.COLOR_SUCCESS))
        }

        val hasTemp = res.tempOutputFile?.exists() == true
        actionsAfterContainer.visibility = if (hasTemp) View.VISIBLE else View.GONE
        btnReplaceOriginal.isEnabled = !state.isBusy && hasTemp && ((state.stagedSource?.isDirectPosix == true) || state.hasWritePermission)
        btnReplaceOriginal.alpha = if (btnReplaceOriginal.isEnabled) 1.0f else 0.45f
    }

    private fun updateControlStates(state: MkvRepairService.State) {
        val hasSource = state.selectedUri != null || state.stagedSource != null
        val validReport = state.inspectionReport?.isValid == true
        val hasVerifiedTemp = state.repairResult?.success == true && state.repairResult.tempOutputFile?.exists() == true
        btnSelect.isEnabled = !state.isBusy
        btnBatchSelect.isEnabled = !state.isBusy
        btnScanHealth.isEnabled = !state.isBusy
        btnInspect.isEnabled = !state.isBusy && hasSource
        btnRepair.isEnabled = !state.isBusy && validReport
        btnVerify.isEnabled = !state.isBusy && hasVerifiedTemp
        btnKeepCopy.isEnabled = !state.isBusy && hasVerifiedTemp
        btnReplaceOriginal.isEnabled = !state.isBusy && hasVerifiedTemp && ((state.stagedSource?.isDirectPosix == true) || state.hasWritePermission)
        btnSelect.alpha = if (btnSelect.isEnabled) 1.0f else 0.45f
        btnBatchSelect.alpha = if (btnBatchSelect.isEnabled) 1.0f else 0.45f
        btnScanHealth.alpha = if (btnScanHealth.isEnabled) 1.0f else 0.45f
        btnInspect.alpha = if (btnInspect.isEnabled) 1.0f else 0.45f
        btnRepair.alpha = if (btnRepair.isEnabled) 1.0f else 0.45f
        btnKeepCopy.alpha = if (btnKeepCopy.isEnabled) 1.0f else 0.45f
        btnReplaceOriginal.alpha = if (btnReplaceOriginal.isEnabled) 1.0f else 0.45f
    }

    private fun resetOptionsForReport(report: MkvInspectionReport) {
        optRebuildIndex = true
        optRepairTimestamps = report.hasTimestampWarning
        optCuesToFront = false
        optAudioDelayMs = 0
        optContainerTitle = null
        optTrackSelectionActive = false
        optSelectedStreams.clear()
        report.videoStreams.forEach { optSelectedStreams.add(it.index) }
        report.audioStreams.forEach { optSelectedStreams.add(it.index) }
        report.subtitleStreams.forEach { optSelectedStreams.add(it.index) }
        optDefaultAudioIndex = null
        optDefaultSubIndex = null
        optStreamTitles.clear()
        optStreamLangs.clear()
    }

    private fun currentRepairOptions(report: MkvInspectionReport?): MkvRepairOptions {
        val selected = if (optTrackSelectionActive && report != null) HashSet(optSelectedStreams) else null
        return MkvRepairOptions(
            rebuildIndex = optRebuildIndex,
            repairTimestamps = optRepairTimestamps,
            cuesToFront = optCuesToFront,
            audioDelayMs = optAudioDelayMs,
            selectedStreamIndices = selected,
            defaultAudioStreamIndex = optDefaultAudioIndex,
            defaultSubtitleStreamIndex = optDefaultSubIndex,
            containerTitle = optContainerTitle,
            streamTitles = HashMap(optStreamTitles),
            streamLanguages = HashMap(optStreamLangs)
        )
    }

    private fun renderRepairOptionsCard(report: MkvInspectionReport) {
        optionsContainer.removeAllViews()
        if (!report.isValid) {
            optionsContainer.visibility = View.GONE
            return
        }
        optionsContainer.visibility = View.VISIBLE
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        body.addView(CheckBox(this).apply {
            text = "Rebuild SeekHead & Cues index (lossless)"
            textSize = 11.5f
            isChecked = optRebuildIndex
            setTextColor(UiStyle.primaryText(this@MkvRepairActivity))
            buttonTintList = ColorStateList.valueOf(UiStyle.primaryBtnBg(this@MkvRepairActivity))
            setOnCheckedChangeListener { _, checked -> optRebuildIndex = checked }
        })
        body.addView(CheckBox(this).apply {
            text = "Repair timestamps & seeking (+genpts / make_zero)"
            textSize = 11.5f
            isChecked = optRepairTimestamps
            setTextColor(UiStyle.primaryText(this@MkvRepairActivity))
            buttonTintList = ColorStateList.valueOf(UiStyle.primaryBtnBg(this@MkvRepairActivity))
            setOnCheckedChangeListener { _, checked -> optRepairTimestamps = checked }
        })
        body.addView(CheckBox(this).apply {
            text = "Move Cues index to front for faster seeking"
            textSize = 11.5f
            isChecked = optCuesToFront
            setTextColor(UiStyle.primaryText(this@MkvRepairActivity))
            buttonTintList = ColorStateList.valueOf(UiStyle.primaryBtnBg(this@MkvRepairActivity))
            setOnCheckedChangeListener { _, checked -> optCuesToFront = checked }
        })

        body.addView(UiStyle.createDivider(this, 8))
        body.addView(sectionHeader("AUDIO SYNC & CONTAINER METADATA"))
        val syncRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        syncRow.addView(TextView(this).apply {
            text = "Audio Delay (ms)"
            textSize = 11.5f
            setTextColor(UiStyle.secondaryText(this@MkvRepairActivity))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val delayEt = EditText(this).apply {
            hint = "0"
            setText(if (optAudioDelayMs == 0) "" else optAudioDelayMs.toString())
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.primaryText(this@MkvRepairActivity))
            setHintTextColor(UiStyle.mutedText(this@MkvRepairActivity))
            background = UiStyle.borderedRoundedDrawable(UiStyle.controlBg(this@MkvRepairActivity), UiStyle.borderColor(this@MkvRepairActivity), dp(1), dp(8))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) optAudioDelayMs = text?.toString()?.trim()?.toIntOrNull()?.coerceIn(-60_000, 60_000) ?: 0
            }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    optAudioDelayMs = s?.toString()?.trim()?.toIntOrNull()?.coerceIn(-60_000, 60_000) ?: 0
                }
            })
        }
        syncRow.addView(delayEt, LinearLayout.LayoutParams(dp(100), -2))
        body.addView(syncRow)

        val titleEt = EditText(this).apply {
            hint = report.metadata["title"] ?: "Keep existing container title"
            setText(optContainerTitle.orEmpty())
            isSingleLine = true
            textSize = 11.5f
            setTextColor(UiStyle.primaryText(this@MkvRepairActivity))
            setHintTextColor(UiStyle.mutedText(this@MkvRepairActivity))
            background = UiStyle.borderedRoundedDrawable(UiStyle.controlBg(this@MkvRepairActivity), UiStyle.borderColor(this@MkvRepairActivity), dp(1), dp(8))
            setPadding(dp(10), dp(7), dp(10), dp(7))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    val v = s?.toString()
                    optContainerTitle = if (v.isNullOrBlank()) null else v
                }
            })
        }
        body.addView(TextView(this).apply {
            text = "Container Title (optional)"
            textSize = 11f
            setTextColor(UiStyle.secondaryText(this@MkvRepairActivity))
            setPadding(0, dp(8), 0, dp(4))
        })
        body.addView(titleEt, LinearLayout.LayoutParams(-1, -2))

        val editableTracks = report.audioStreams + report.subtitleStreams
        if (editableTracks.isNotEmpty()) {
            body.addView(UiStyle.createDivider(this, 8))
            body.addView(sectionHeader("TRACK SELECTION, DEFAULT & TAGS"))
            editableTracks.forEach { s ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), 0, dp(2))
                }
                val cb = CheckBox(this).apply {
                    text = formatTrackOptionLabel(s)
                    textSize = 11f
                    isChecked = s.index in optSelectedStreams
                    setTextColor(UiStyle.primaryText(this@MkvRepairActivity))
                    buttonTintList = ColorStateList.valueOf(UiStyle.primaryBtnBg(this@MkvRepairActivity))
                    setOnCheckedChangeListener { _, checked ->
                        optTrackSelectionActive = true
                        if (checked) optSelectedStreams.add(s.index) else optSelectedStreams.remove(s.index)
                    }
                }
                row.addView(cb, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(createSecondaryButton("EDIT", UiStyle.controlBg(this), UiStyle.secondaryText(this)).apply {
                    textSize = 9.5f
                    setPadding(dp(10), 0, dp(10), 0)
                    setOnClickListener { showTrackEditDialog(s, cb) }
                }, LinearLayout.LayoutParams(-2, dp(30)))
                body.addView(row)
            }
        }

        val handle = UiStyle.createCollapsibleCardHandle(
            this,
            "REPAIR OPTIONS (OPTIONAL)",
            "Tracks, defaults, A/V sync, timestamps & metadata (lossless copy)",
            body,
            initiallyExpanded = false,
            compact = true
        )
        optionsContainer.addView(handle.card)
    }

    private fun formatTrackOptionLabel(s: MkvStreamSummary): String {
        val lang = optStreamLangs[s.index] ?: s.language
        val isDef = when (s.type) {
            "audio" -> optDefaultAudioIndex == s.index || (optDefaultAudioIndex == null && s.isDefault)
            "subtitle" -> optDefaultSubIndex == s.index || (optDefaultSubIndex == null && s.isDefault)
            else -> s.isDefault
        }
        return listOfNotNull(
            s.type.uppercase(Locale.ROOT).take(3),
            s.codec.uppercase(Locale.ROOT),
            lang?.uppercase(Locale.ROOT)?.takeIf { it.isNotBlank() },
            if (isDef) "DEF" else null
        ).joinToString(" · ")
    }

    private fun showTrackEditDialog(s: MkvStreamSummary, targetCheckBox: CheckBox? = null) {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val langEt = EditText(this).apply {
            hint = "Language (e.g. eng, hin, jpn)"
            setText(optStreamLangs[s.index] ?: s.language.orEmpty())
            isSingleLine = true
            textSize = 12f
            setTextColor(UiStyle.primaryText(this@MkvRepairActivity))
            setHintTextColor(UiStyle.mutedText(this@MkvRepairActivity))
            background = UiStyle.borderedRoundedDrawable(UiStyle.controlBg(this@MkvRepairActivity), UiStyle.borderColor(this@MkvRepairActivity), dp(1), dp(8))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val titleEt = EditText(this).apply {
            hint = "Track title (optional)"
            setText(optStreamTitles[s.index] ?: s.title.orEmpty())
            isSingleLine = true
            textSize = 12f
            setTextColor(UiStyle.primaryText(this@MkvRepairActivity))
            setHintTextColor(UiStyle.mutedText(this@MkvRepairActivity))
            background = UiStyle.borderedRoundedDrawable(UiStyle.controlBg(this@MkvRepairActivity), UiStyle.borderColor(this@MkvRepairActivity), dp(1), dp(8))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val defaultCb = CheckBox(this).apply {
            text = "Set as default ${s.type} track"
            textSize = 11.5f
            isChecked = when (s.type) {
                "audio" -> optDefaultAudioIndex == s.index || (optDefaultAudioIndex == null && s.isDefault)
                "subtitle" -> optDefaultSubIndex == s.index || (optDefaultSubIndex == null && s.isDefault)
                else -> s.isDefault
            }
            setTextColor(UiStyle.primaryText(this@MkvRepairActivity))
            buttonTintList = ColorStateList.valueOf(UiStyle.primaryBtnBg(this@MkvRepairActivity))
        }
        panel.addView(langEt, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        panel.addView(titleEt, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        panel.addView(defaultCb)

        UiStyle.showOledDialog(
            this,
            "Edit Track #${s.index}",
            "${s.type.uppercase(Locale.ROOT)} · ${s.codec.uppercase(Locale.ROOT)}",
            panel,
            "APPLY",
            UiStyle.primaryBtnBg(this),
            Runnable {
                val l = langEt.text?.toString()?.trim().orEmpty()
                val t = titleEt.text?.toString()?.trim().orEmpty()
                if (l.isNotEmpty()) optStreamLangs[s.index] = l else optStreamLangs.remove(s.index)
                if (t.isNotEmpty()) optStreamTitles[s.index] = t else optStreamTitles.remove(s.index)
                if (s.type == "audio" && defaultCb.isChecked) optDefaultAudioIndex = s.index
                if (s.type == "subtitle") {
                    optDefaultSubIndex = if (defaultCb.isChecked) s.index
                    else if (optDefaultSubIndex == s.index || (optDefaultSubIndex == null && s.isDefault)) -1
                    else optDefaultSubIndex
                }
                targetCheckBox?.text = formatTrackOptionLabel(s)
            },
            "CANCEL",
            null
        )
    }

    private fun renderBatchSummary(summary: BatchRepairSummary?) {
        batchResultContainer.removeAllViews()
        if (summary == null) {
            batchResultContainer.visibility = View.GONE
            return
        }
        batchResultContainer.visibility = View.VISIBLE
        batchResultContainer.addView(sectionHeader("BATCH REPAIR RESULT"))
        val badgeTone = when {
            summary.cancelled -> 0
            summary.failed > 0 -> 2
            else -> 1
        }
        batchResultContainer.addView(
            statusRow(
                "Summary",
                "${summary.succeeded} / ${summary.total} saved" + if (summary.cancelled) " (cancelled)" else "",
                UiStyle.toneColor(this, badgeTone)
            )
        )
        summary.items.forEachIndexed { idx, item ->
            if (idx > 0) batchResultContainer.addView(UiStyle.createHairlineDivider(this))
            batchResultContainer.addView(detailLine(item.displayName, UiStyle.primaryText(this)))
            batchResultContainer.addView(detailLine(item.message, UiStyle.toneColor(this, if (item.success) 1 else 3)))
        }
    }

    private fun createCardBg() = UiStyle.borderedRoundedDrawable(
        UiStyle.card(this),
        UiStyle.borderColor(this),
        dp(1),
        dp(12)
    )

    private fun createSecondaryButton(label: String, bgColor: Int, textColor: Int): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(textColor)
            minHeight = 0
            minimumHeight = 0
            stateListAnimator = null
            background = UiStyle.borderedRoundedDrawable(bgColor, UiStyle.borderColor(), dp(1), dp(10))
        }
    }

    private fun sectionHeader(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 10f
        typeface = Typeface.MONOSPACE
        setTypeface(typeface, Typeface.BOLD)
        letterSpacing = 0.06f
        setTextColor(UiStyle.COLOR_MUTED_TEXT)
        setPadding(0, 0, 0, dp(4))
    }

    private fun detailLine(value: String, color: Int): TextView = TextView(this).apply {
        text = value
        textSize = 11f
        typeface = Typeface.MONOSPACE
        setTextColor(color)
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun statusRow(label: String, value: String, valueColor: Int): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(4), 0, dp(4))
        addView(TextView(this@MkvRepairActivity).apply {
            text = label
            textSize = 13f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))
        addView(TextView(this@MkvRepairActivity).apply {
            text = value
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(valueColor)
        })
    }

    private fun modeLabel(mode: RemuxMode): String = when (mode) {
        RemuxMode.BASELINE -> "Stream Copy (Index Reserved)"
        RemuxMode.CUES_TO_FRONT -> "Stream Copy (Cues To Front)"
        RemuxMode.SAFE_GENPTS_SKIP_DATA -> "Stream Copy (GenPTS, Data Skipped)"
    }

    private fun buildSuggestedRepairedName(original: String): String {
        val dot = original.lastIndexOf('.')
        return if (dot > 0) "${original.substring(0, dot)}_repaired.mkv" else "${original}_repaired.mkv"
    }

    private fun formatDuration(seconds: Double): String {
        val total = seconds.toLong().coerceAtLeast(0L)
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return String.format(Locale.ROOT, "%02d:%02d:%02d", h, m, s)
    }

    private fun dp(value: Int): Int = UiStyle.dp(this, value)
}
