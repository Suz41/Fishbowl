package com.fishbowl.app.repair

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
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

    private lateinit var tvSelectedFile: TextView
    private lateinit var btnSelect: Button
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

    private lateinit var inspectContainer: LinearLayout
    private lateinit var verifyContainer: LinearLayout
    private lateinit var actionsAfterContainer: LinearLayout

    private val openMkvLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            onMkvSelected(uri)
        }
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
        window.statusBarColor = UiStyle.COLOR_BG
        window.navigationBarColor = UiStyle.COLOR_BG
        WindowCompat.getInsetsController(window, window.decorView)?.apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun buildRootView(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
        }
        ViewCompat.setOnApplyWindowInsetsListener(outer) { v, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(0, sb.top, 0, nb.bottom)
            insets
        }

        outer.addView(buildHeaderBar())

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setFillViewport(true)
            setBackgroundColor(UiStyle.COLOR_BG)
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
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(0xFF27272A.toInt())
            indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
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

        btnCancel = UiStyle.createActionButton(this, "CANCEL", 0xFF3F1D24.toInt(), 0xFFF43F5E.toInt()).apply {
            setOnClickListener {
                MkvRepairService.cancel(this@MkvRepairActivity)
            }
        }
        progressFooter.addView(btnCancel, LinearLayout.LayoutParams(dp(96), dp(36)))
        progressContainer.addView(progressFooter)
        content.addView(progressContainer)

        content.addView(buildLibraryHealthCard())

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
        btnVerify = createSecondaryButton("VERIFY RESULT", 0xFF18181B.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
            setOnClickListener { MkvRepairService.startReverify(this@MkvRepairActivity) }
        }
        actionsAfterContainer.addView(btnVerify, LinearLayout.LayoutParams(-1, dp(42)))

        btnKeepCopy = UiStyle.createActionButton(this, "KEEP REPAIRED FILE", Color.WHITE, Color.BLACK).apply {
            setOnClickListener { onKeepRepairedCopy() }
        }
        actionsAfterContainer.addView(btnKeepCopy, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) })

        btnReplaceOriginal = UiStyle.createActionButton(this, "REPLACE ORIGINAL", 0xFF3F1D24.toInt(), 0xFFF43F5E.toInt()).apply {
            setOnClickListener { confirmReplaceOriginal() }
        }
        actionsAfterContainer.addView(btnReplaceOriginal, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(8) })
        content.addView(actionsAfterContainer)

        scroll.addView(content)
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1.0f))
        return outer
    }

    private fun buildHeaderBar(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnBack = ImageView(this).apply {
            setImageResource(R.drawable.ic_back)
            setColorFilter(UiStyle.COLOR_PRIMARY_TEXT)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(7), dp(7), dp(7), dp(7))
            isClickable = true
            isFocusable = true
            background = UiStyle.borderedRoundedDrawable(UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.borderColor(), dp(1), dp(10))
            setOnClickListener { finish() }
        }
        row.addView(btnBack, LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(10) })

        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_fishbowl_logo)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        row.addView(logo, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(10) })

        row.addView(TextView(this).apply {
            text = "MKV REPAIR"
            textSize = 13.5f
            letterSpacing = 0.12f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        row.addView(TextView(this).apply {
            text = "REPAIR • HEALTH"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        })
        wrap.addView(row)
        wrap.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10) }
        })
        return wrap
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

        btnSelect = UiStyle.createActionButton(this, "SELECT MKV", Color.WHITE, Color.BLACK).apply {
            setOnClickListener {
                openMkvLauncher.launch(arrayOf("video/x-matroska", "video/*", "application/octet-stream"))
            }
        }
        card.addView(btnSelect, LinearLayout.LayoutParams(-1, dp(44)))

        tvSelectedFile = TextView(this).apply {
            text = "No file selected."
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, dp(8), 0, dp(10))
        }
        card.addView(tvSelectedFile)

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnInspect = createSecondaryButton("INSPECT", 0xFF27272A.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
            setOnClickListener { onInspectPressed() }
        }
        btnRepair = createSecondaryButton("REPAIR", 0xFF18181B.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
            setOnClickListener { MkvRepairService.startRepair(this@MkvRepairActivity) }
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

        btnScanHealth = createSecondaryButton("SCAN LIBRARY FILES", 0xFF27272A.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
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
                renderInspectionReport(insp)
            } else {
                inspectContainer.visibility = View.GONE
            }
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
            healthListContainer.addView(detailLine("No media files found in Movies, TV Series, or saved folders.", UiStyle.COLOR_MUTED_TEXT))
            return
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
            background = UiStyle.borderedRoundedDrawable(0xFF18181B.toInt(), UiStyle.borderColor(), dp(1), dp(8))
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
            val btnInspectItem = createSecondaryButton("INSPECT", 0xFF18181B.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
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
                val line = listOfNotNull(s.codec.uppercase(Locale.ROOT), s.profile, res, bits).joinToString(" · ")
                inspectContainer.addView(detailLine(line, UiStyle.COLOR_PRIMARY_TEXT))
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
        btnScanHealth.isEnabled = !state.isBusy
        btnInspect.isEnabled = !state.isBusy && hasSource
        btnRepair.isEnabled = !state.isBusy && validReport
        btnVerify.isEnabled = !state.isBusy && hasVerifiedTemp
        btnKeepCopy.isEnabled = !state.isBusy && hasVerifiedTemp
        btnReplaceOriginal.isEnabled = !state.isBusy && hasVerifiedTemp && ((state.stagedSource?.isDirectPosix == true) || state.hasWritePermission)
        btnSelect.alpha = if (btnSelect.isEnabled) 1.0f else 0.45f
        btnScanHealth.alpha = if (btnScanHealth.isEnabled) 1.0f else 0.45f
        btnInspect.alpha = if (btnInspect.isEnabled) 1.0f else 0.45f
        btnRepair.alpha = if (btnRepair.isEnabled) 1.0f else 0.45f
        btnKeepCopy.alpha = if (btnKeepCopy.isEnabled) 1.0f else 0.45f
        btnReplaceOriginal.alpha = if (btnReplaceOriginal.isEnabled) 1.0f else 0.45f
    }

    private fun createCardBg() = UiStyle.borderedRoundedDrawable(
        UiStyle.COLOR_SURFACE_ELEVATED,
        UiStyle.borderColor(),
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
