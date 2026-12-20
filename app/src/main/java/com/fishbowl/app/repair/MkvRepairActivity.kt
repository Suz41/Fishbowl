package com.fishbowl.app.repair

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Minimal OLED MKV Container Repair screen backed by Fishbowl's bundled FFmpeg/FFprobe.
 * Strictly preserves originals until explicit user confirmation after verified remuxing.
 */
class MkvRepairActivity : AppCompatActivity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val repairExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-mkv-repair").apply { isDaemon = true }
    }

    private var selectedUri: Uri? = null
    private var stagedSource: MkvRepairEngine.StagedSource? = null
    private var inspectionReport: MkvInspectionReport? = null
    private var repairResult: MkvRepairResult? = null
    private var isBusy = false
    private var hasWritePermission = false

    private lateinit var tvSelectedFile: TextView
    private lateinit var btnSelect: Button
    private lateinit var btnInspect: Button
    private lateinit var btnRepair: Button
    private lateinit var btnCancel: Button
    private lateinit var btnVerify: Button
    private lateinit var btnKeepCopy: Button
    private lateinit var btnReplaceOriginal: Button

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
        val tempFile = repairResult?.tempOutputFile
        if (targetUri == null || tempFile == null || !tempFile.exists()) return@registerForActivityResult
        saveRepairedToSafUri(targetUri, tempFile)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()
        setContentView(buildRootView())
        updateControlStates()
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
            background = UiStyle.cardDrawable(this@MkvRepairActivity, UiStyle.COLOR_CARD, 12)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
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
            progressTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF27272A.toInt())
        }
        progressContainer.addView(progressBar, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(10) })
        val progressFooter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }
        progressPctTv = TextView(this).apply {
            text = "0%"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        }
        progressFooter.addView(progressPctTv, LinearLayout.LayoutParams(0, -2, 1.0f))
        btnCancel = UiStyle.createActionButton(this, "CANCEL", 0xFF3F1D24.toInt(), 0xFFF43F5E.toInt()).apply {
            setOnClickListener {
                MkvRepairEngine.cancelActiveOperation()
                progressStatusTv.text = "Cancelling..."
                isEnabled = false
            }
        }
        progressFooter.addView(btnCancel, LinearLayout.LayoutParams(dp(96), dp(34)))
        progressContainer.addView(progressFooter)
        content.addView(progressContainer)

        inspectContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.cardDrawable(this@MkvRepairActivity, UiStyle.COLOR_CARD, 12)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        content.addView(inspectContainer)

        verifyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.cardDrawable(this@MkvRepairActivity, UiStyle.COLOR_CARD, 12)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        content.addView(verifyContainer)

        actionsAfterContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        btnVerify = UiStyle.createActionButton(this, "VERIFY RESULT", 0xFF18181B.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
            setOnClickListener { reVerifyResult() }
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
            text = "STREAM COPY"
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
            background = UiStyle.cardDrawable(this@MkvRepairActivity, UiStyle.COLOR_CARD, 12)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(TextView(this).apply {
            text = "MATROSKA CONTAINER REPAIR"
            textSize = 10.5f
            letterSpacing = 0.08f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        })
        card.addView(TextView(this).apply {
            text = "Rebuilds missing or nested SeekHead, Info, Tracks, and Cues indexes using bundled FFmpeg stream copy. Never re-encodes or overwrites originals automatically."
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
        btnInspect = UiStyle.createActionButton(this, "INSPECT", 0xFF27272A.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
            setOnClickListener { runInspection() }
        }
        btnRepair = UiStyle.createActionButton(this, "REPAIR", 0xFF18181B.toInt(), UiStyle.COLOR_PRIMARY_TEXT).apply {
            setOnClickListener { runRepair() }
        }
        btnRow.addView(btnInspect, LinearLayout.LayoutParams(0, dp(42), 1.0f).apply { rightMargin = dp(8) })
        btnRow.addView(btnRepair, LinearLayout.LayoutParams(0, dp(42), 1.0f))
        card.addView(btnRow)
        return card
    }

    private fun onMkvSelected(uri: Uri) {
        cleanupTempFiles()
        selectedUri = uri
        stagedSource = null
        inspectionReport = null
        repairResult = null
        inspectContainer.visibility = View.GONE
        verifyContainer.visibility = View.GONE
        actionsAfterContainer.visibility = View.GONE

        hasWritePermission = tryTakePersistablePermissions(uri)
        tvSelectedFile.text = uri.lastPathSegment ?: uri.toString()
        tvSelectedFile.setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
        updateControlStates()
        runInspection()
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

    private fun runInspection() {
        val uri = selectedUri ?: return
        if (isBusy) return
        setBusy(true, "Preparing file for inspection...", 0)
        verifyContainer.visibility = View.GONE
        actionsAfterContainer.visibility = View.GONE
        repairResult?.tempOutputFile?.let { MkvRepairEngine.safeDelete(it) }
        repairResult = null

        repairExecutor.execute {
            MkvRepairEngine.resetCancelFlag()
            val src = stagedSource ?: run {
                val stagedRes = MkvRepairEngine.resolveOrStageUri(this, uri, progressBridge())
                if (stagedRes.isFailure) {
                    val msg = stagedRes.exceptionOrNull()?.message ?: "Could not open selected MKV file."
                    mainHandler.post {
                        setBusy(false, "", 0)
                        showInspectionError(msg)
                        updateControlStates()
                    }
                    return@execute
                }
                stagedRes.getOrThrow().also { stagedSource = it }
            }

            mainHandler.post {
                progressStatusTv.text = "Inspecting container with FFprobe and SeekHead analyzer..."
                progressBar.progress = 50
                progressPctTv.text = "50%"
            }

            val report = MkvRepairEngine.inspectFile(src.file, src.displayName)
            mainHandler.post {
                inspectionReport = report
                tvSelectedFile.text = "${report.displayName} (${UiStyle.formatBytes(report.sizeBytes)})"
                setBusy(false, "", 100)
                renderInspectionReport(report)
                updateControlStates()
            }
        }
    }

    private fun runRepair() {
        val src = stagedSource ?: return
        val before = inspectionReport ?: return
        if (isBusy) return
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setBusy(true, "Starting stream-copy container remux...", 0)
        verifyContainer.visibility = View.GONE
        actionsAfterContainer.visibility = View.GONE
        repairResult?.tempOutputFile?.let { MkvRepairEngine.safeDelete(it) }
        repairResult = null

        repairExecutor.execute {
            val res = MkvRepairEngine.repairFile(this, src, before, progressBridge())
            mainHandler.post {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                repairResult = res
                setBusy(false, "", if (res.success) 100 else 0)
                renderRepairResult(res)
                updateControlStates()
            }
        }
    }

    private fun reVerifyResult() {
        val before = inspectionReport ?: return
        val current = repairResult ?: return
        val tempFile = current.tempOutputFile ?: return
        if (isBusy) return
        setBusy(true, "Re-verifying repaired MKV...", 50)
        repairExecutor.execute {
            val after = MkvRepairEngine.inspectFile(tempFile, before.displayName)
            val ver = MkvRepairEngine.verifyRepair(before, after, tempFile)
            val updated = current.copy(inspectionAfter = after, verification = ver, success = ver.passed, errorMessage = ver.failureReason)
            mainHandler.post {
                repairResult = updated
                setBusy(false, "", 100)
                renderRepairResult(updated)
                updateControlStates()
            }
        }
    }

    private fun onKeepRepairedCopy() {
        val src = stagedSource ?: return
        val tempFile = repairResult?.tempOutputFile ?: return
        if (isBusy) return
        if (src.isDirectPosix) {
            setBusy(true, "Saving repaired copy alongside original...", 50)
            repairExecutor.execute {
                val res = MkvRepairEngine.saveRepairedCopyAlongside(this, src, tempFile)
                mainHandler.post {
                    setBusy(false, "", 100)
                    if (res.isSuccess) {
                        val saved = res.getOrThrow()
                        Toast.makeText(this, "Saved: ${saved.name}", Toast.LENGTH_LONG).show()
                        addResultNote("Saved copy to: ${saved.absolutePath}")
                    } else {
                        saveAsLauncher.launch(buildSuggestedRepairedName(src.displayName))
                    }
                }
            }
        } else {
            saveAsLauncher.launch(buildSuggestedRepairedName(src.displayName))
        }
    }

    private fun saveRepairedToSafUri(targetUri: Uri, tempFile: File) {
        setBusy(true, "Writing repaired MKV to selected location...", 50)
        repairExecutor.execute {
            val res = MkvRepairEngine.saveRepairedCopyToUri(this, targetUri, tempFile)
            mainHandler.post {
                setBusy(false, "", 100)
                if (res.isSuccess) {
                    Toast.makeText(this, "Repaired MKV saved.", Toast.LENGTH_LONG).show()
                    addResultNote("Saved repaired copy via Storage Access Framework.")
                } else {
                    Toast.makeText(this, res.exceptionOrNull()?.message ?: "Save failed.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun confirmReplaceOriginal() {
        val src = stagedSource ?: return
        val tempFile = repairResult?.tempOutputFile ?: return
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
            Runnable {
                setBusy(true, "Replacing original safely...", 60)
                repairExecutor.execute {
                    val res = MkvRepairEngine.replaceOriginalConfirmed(this, src, tempFile)
                    mainHandler.post {
                        setBusy(false, "", 100)
                        if (res.isSuccess) {
                            Toast.makeText(this, "Original replaced with verified MKV.", Toast.LENGTH_LONG).show()
                            addResultNote("Original replaced with verified repaired MKV.")
                            cleanupRepairedTempOnly()
                            updateControlStates()
                        } else {
                            Toast.makeText(this, res.exceptionOrNull()?.message ?: "Replace failed.", Toast.LENGTH_LONG).show()
                            addResultNote(res.exceptionOrNull()?.message ?: "Replace failed; original unchanged.")
                        }
                    }
                }
            },
            "CANCEL",
            null
        )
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
        inspectContainer.addView(UiStyle.createSpecRow(this, "Size", UiStyle.formatBytes(report.sizeBytes)))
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

    private fun renderRepairResult(res: MkvRepairResult) {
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
        verifyContainer.addView(UiStyle.createSpecRow(this, "Size", "${UiStyle.formatBytes(v.originalSizeBytes)} -> ${UiStyle.formatBytes(v.repairedSizeBytes)}"))
        v.durationDeltaSeconds?.let { delta ->
            verifyContainer.addView(UiStyle.createSpecRow(this, "Duration Drift", String.format(Locale.US, "%.2fs", delta)))
        }
        verifyContainer.addView(UiStyle.createSpecRow(this, "Method", modeLabel(res.usedMode)))
        res.skippedStreamsNote?.let { verifyContainer.addView(detailLine(it, UiStyle.COLOR_WARNING)) }
        v.warnings.forEach { w -> verifyContainer.addView(detailLine(w, UiStyle.COLOR_WARNING)) }

        actionsAfterContainer.visibility = View.VISIBLE
        btnReplaceOriginal.isEnabled = (stagedSource?.isDirectPosix == true) || hasWritePermission
        btnReplaceOriginal.alpha = if (btnReplaceOriginal.isEnabled) 1.0f else 0.45f
    }

    private fun showInspectionError(msg: String) {
        inspectContainer.removeAllViews()
        inspectContainer.visibility = View.VISIBLE
        inspectContainer.addView(sectionHeader("INSPECTION RESULT"))
        inspectContainer.addView(detailLine(msg, UiStyle.COLOR_DANGER))
    }

    private fun addResultNote(text: String) {
        verifyContainer.visibility = View.VISIBLE
        verifyContainer.addView(UiStyle.createDivider(this, 8))
        verifyContainer.addView(detailLine(text, UiStyle.COLOR_SUCCESS))
    }

    private fun setBusy(busy: Boolean, message: String, percent: Int) {
        isBusy = busy
        progressContainer.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) {
            progressStatusTv.text = message
            progressBar.progress = percent.coerceIn(0, 100)
            progressPctTv.text = "${percent.coerceIn(0, 100)}%"
            btnCancel.isEnabled = true
        }
        updateControlStates()
    }

    private fun updateControlStates() {
        val hasUri = selectedUri != null
        val validReport = inspectionReport?.isValid == true
        val hasVerifiedTemp = repairResult?.success == true && repairResult?.tempOutputFile?.exists() == true
        btnSelect.isEnabled = !isBusy
        btnInspect.isEnabled = !isBusy && hasUri
        btnRepair.isEnabled = !isBusy && validReport
        btnVerify.isEnabled = !isBusy && hasVerifiedTemp
        btnKeepCopy.isEnabled = !isBusy && hasVerifiedTemp
        btnReplaceOriginal.isEnabled = !isBusy && hasVerifiedTemp && ((stagedSource?.isDirectPosix == true) || hasWritePermission)
        btnInspect.alpha = if (btnInspect.isEnabled) 1.0f else 0.45f
        btnRepair.alpha = if (btnRepair.isEnabled) 1.0f else 0.45f
        btnKeepCopy.alpha = if (btnKeepCopy.isEnabled) 1.0f else 0.45f
        btnReplaceOriginal.alpha = if (btnReplaceOriginal.isEnabled) 1.0f else 0.45f
    }

    private fun progressBridge() = object : MkvRepairEngine.ProgressCallback {
        override fun onStage(message: String) {
            mainHandler.post { progressStatusTv.text = message }
        }

        override fun onProgress(percent: Int, message: String) {
            mainHandler.post {
                val p = percent.coerceIn(0, 100)
                progressBar.progress = p
                progressPctTv.text = "$p%"
                progressStatusTv.text = message
            }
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

    private fun cleanupRepairedTempOnly() {
        repairResult?.tempOutputFile?.let { MkvRepairEngine.safeDelete(it) }
        repairResult = repairResult?.copy(tempOutputFile = null)
    }

    private fun cleanupTempFiles() {
        cleanupRepairedTempOnly()
        val src = stagedSource
        if (src != null && src.isTemporaryStaging) {
            MkvRepairEngine.safeDelete(src.file)
        }
        stagedSource = null
    }

    private fun dp(value: Int): Int = UiStyle.dp(this, value)

    override fun onDestroy() {
        super.onDestroy()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (isFinishing && !isChangingConfigurations) {
            if (isBusy) {
                MkvRepairEngine.cancelActiveOperation()
            }
            cleanupTempFiles()
        }
        repairExecutor.shutdownNow()
    }
}
