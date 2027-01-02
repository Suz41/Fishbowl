package com.fishbowl.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.fishbowl.app.JellyfinBootstrapper
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.diagnostics.BenchmarkRunner
import com.fishbowl.app.diagnostics.DiagnosticExport
import com.fishbowl.app.diagnostics.DiagnosticHistory
import com.fishbowl.app.diagnostics.FishbowlTerminalEngine
import com.fishbowl.app.diagnostics.PlaybackReportTracker
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Minimalist Tab 2 console log viewer with an integrated toggleable Terminal Mode.
 * - Logs Mode: session logs only, strips noisy timestamps/namespaces, uniform OLED controls.
 * - Terminal Mode: built-in Fishbowl troubleshooting commands (`url`, `status`, `health`,
 *   `sessions`, `port`, `heal-db`, `server`, `logs`, `storage`, `ps`, `ls`, `cat`, `env`)
 *   plus an app-sandboxed `sh -c` fallback with timeout, output cap, and secret redaction.
 */
class LogsScreen(
    private val activity: Activity,
    private val controller: JellyfinController?
) {
    private enum class TabMode { LOGS, TERM, BENCH }

    private var selectedLogLevel = "ALL"
    private var autoScrollEnabled = true
    private var tabMode = TabMode.LOGS
    private var showingDiskLog = false
    private var lastShownLineCount = 0

    // Header / Logs Mode views
    private var headerTitleView: TextView? = null
    private var modeLogsBtn: Button? = null
    private var modeTermBtn: Button? = null
    private var modeBenchBtn: Button? = null
    private var btnCopyHeader: Button? = null
    private var btnClearHeader: Button? = null
    private var logLevelChipsContainer: LinearLayout? = null
    private var logsControlsRow: LinearLayout? = null
    private var autoBtn: Button? = null
    private var logsScrollView: ScrollView? = null
    private var logsOutputText: TextView? = null
    private var logsStatusSubtitle: TextView? = null

    // Bench Mode views & auto-refresh
    private enum class BenchSubTab { SUMMARY, RESULTS }

    private var benchSubTab = BenchSubTab.SUMMARY
    private var benchContainer: LinearLayout? = null
    private var benchStatusView: TextView? = null
    private var benchReportScroll: ScrollView? = null
    private var benchContentLayout: LinearLayout? = null
    private var benchSubTabSummaryBtn: Button? = null
    private var benchSubTabResultsBtn: Button? = null
    private var benchRunBtn: Button? = null
    private var benchAutoBtn: Button? = null
    private var benchLastResultText: String = ""
    private var benchLastResultTone: Int = 0
    private var benchControlsHintView: TextView? = null
    private val benchDetailSections = ArrayList<UiStyle.CollapsibleSection>()
    private val expandedBenchSections = LinkedHashSet<String>()
    private val benchDetailSectionKeys = ArrayList<String>()
    private var lastInstallBenchRows: List<DiagnosticHistory.MetricRow> = emptyList()
    private var lastExitHistoryRows: List<DiagnosticHistory.MetricRow> = emptyList()
    private var lastBenchData: DiagnosticHistory.BenchViewData? = null
    private var lastBenchReportText = ""
    private val benchHandler = Handler(Looper.getMainLooper())
    private val benchRefreshRunnable = object : Runnable {
        override fun run() {
            if (tabMode != TabMode.BENCH || activity.isFinishing || activity.isDestroyed) return
            refreshBenchUi()
            benchHandler.postDelayed(this, 5_000L)
        }
    }

    // Terminal Mode views & state
    private var terminalContainer: LinearLayout? = null
    private var termScrollView: ScrollView? = null
    private var termOutputText: TextView? = null
    private var termInput: EditText? = null
    private var termRunBtn: Button? = null
    private val termBuffer = SpannableStringBuilder()
    private val commandHistory = ArrayList<String>()
    private var historyIndex = -1
    private var termInitialized = false

    private val termExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-terminal").apply { isDaemon = true }
    }
    private val runningCommand = AtomicBoolean(false)
    private val activeShellProcess = AtomicReference<Process?>(null)

    private val duplicatePrefixRegex = Regex("""^\d{2}:\d{2}:\d{2}\s+(?:\[[^\]]+]\s+)?(?:\[\d{2}:\d{2}:\d{2}(?:\.\d+)?]\s+)?""")
    private val isoPrefixRegex = Regex("""^\[?\d{4}-\d{2}-\d{2}\s+(\d{2}:\d{2}:\d{2})(?:\.\d+)?(?:\s+[+-]\d{2}:\d{2})?]?\s*""")
    private val bracketLevelThreadRegex = Regex("""^\[(?:INF|WRN|ERR|DBG|FTL|VRB)]\s*(?:\[\d+])?\s*""", RegexOption.IGNORE_CASE)
    private val namespacePrefixRegex = Regex("""^(?:[A-Za-z0-9_]+\.)+([A-Za-z0-9_]+):\s*""")

    fun buildView(): View {
        val basePadBottom = UiStyle.dp(activity, 8)
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
            setPadding(UiStyle.dp(activity, 18), UiStyle.dp(activity, 12), UiStyle.dp(activity, 18), basePadBottom)
            clipToPadding = false
        }

        // Lift terminal input cleanly above the soft keyboard when IME opens
        ViewCompat.setOnApplyWindowInsetsListener(layout) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val extra = if (tabMode == TabMode.TERM) (ime - nav).coerceAtLeast(0) else 0
            v.setPadding(
                UiStyle.dp(activity, 18),
                UiStyle.dp(activity, 12),
                UiStyle.dp(activity, 18),
                basePadBottom + extra
            )
            insets
        }

        // Minimal header row with LOGS | TERM | BENCH segmented toggle on left, COPY & CLR on right
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 12))

            val modeSeg = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiStyle.borderedRoundedDrawable(
                    UiStyle.COLOR_SURFACE_ELEVATED,
                    UiStyle.borderColor(),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 8)
                )
                setPadding(UiStyle.dp(activity, 2), UiStyle.dp(activity, 2), UiStyle.dp(activity, 2), UiStyle.dp(activity, 2))
            }
            modeLogsBtn = Button(activity).apply {
                text = "LOGS"
                setOnClickListener { switchMode(TabMode.LOGS) }
            }
            modeTermBtn = Button(activity).apply {
                text = "TERM"
                setOnClickListener { switchMode(TabMode.TERM) }
            }
            modeBenchBtn = Button(activity).apply {
                text = "BENCH"
                setOnClickListener { switchMode(TabMode.BENCH) }
            }
            modeSeg.addView(modeLogsBtn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 26)))
            modeSeg.addView(modeTermBtn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 26)))
            modeSeg.addView(modeBenchBtn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 26)))
            addView(modeSeg, LinearLayout.LayoutParams(-2, -2))

            addView(View(activity), LinearLayout.LayoutParams(0, 1, 1.0f))

            btnCopyHeader = Button(activity).apply {
                UiStyle.styleSecondaryButton(activity, this, "COPY")
                textSize = 9.5f
                setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
                setOnClickListener { copyActiveOutput() }
            }
            addView(btnCopyHeader, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)).apply {
                rightMargin = UiStyle.dp(activity, 6)
            })

            btnClearHeader = Button(activity).apply {
                UiStyle.styleDestructiveButton(activity, this, "CLR")
                textSize = 9.5f
                setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
                setOnClickListener { clearActiveOutput() }
            }
            addView(btnClearHeader, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)))
        }
        layout.addView(header)

        // Logs mode filter bar: ALL / ERR / WRN / INF on left, AUTO toggle on right
        logsControlsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 10))
        }

        logLevelChipsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for (lvl in arrayOf("ALL", "ERR", "WRN", "INF")) {
            val chip = Button(activity).apply {
                text = lvl
                setOnClickListener {
                    selectedLogLevel = when (lvl) {
                        "ERR" -> "ERROR"
                        "WRN" -> "WARNING"
                        "INF" -> "INFO"
                        else -> "ALL"
                    }
                    updateLogLevelChips()
                    refreshDisplay()
                }
            }
            logLevelChipsContainer?.addView(chip, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)).apply {
                rightMargin = UiStyle.dp(activity, 6)
            })
        }
        logsControlsRow?.addView(logLevelChipsContainer)
        logsControlsRow?.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1.0f))

        autoBtn = Button(activity).apply {
            setOnClickListener {
                autoScrollEnabled = !autoScrollEnabled
                updateAutoButton()
                refreshFooterOnly()
                if (autoScrollEnabled) {
                    logsScrollView?.post { logsScrollView?.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
        logsControlsRow?.addView(autoBtn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)))
        layout.addView(logsControlsRow)

        // Logs mode OLED card
        logsScrollView = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_CARD,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
        }

        logsOutputText = TextView(activity).apply {
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(UiStyle.dp(activity, 1).toFloat(), 1.08f)
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
            setTextIsSelectable(true)
        }
        logsScrollView?.addView(logsOutputText)
        layout.addView(logsScrollView, LinearLayout.LayoutParams(-1, 0, 1.0f))

        // Terminal mode container (hidden by default)
        terminalContainer = buildTerminalContainer().also {
            it.visibility = View.GONE
            layout.addView(it, LinearLayout.LayoutParams(-1, 0, 1.0f))
        }

        // All-in-one Auto Benchmark & Movie Report container (hidden by default)
        benchContainer = buildBenchContainer().also {
            it.visibility = View.GONE
            layout.addView(it, LinearLayout.LayoutParams(-1, 0, 1.0f))
        }

        logsStatusSubtitle = TextView(activity).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(UiStyle.dp(activity, 4), UiStyle.dp(activity, 6), UiStyle.dp(activity, 4), 0)
        }
        layout.addView(logsStatusSubtitle)

        updateModeToggleUi()
        updateLogLevelChips()
        updateAutoButton()
        refreshDisplay()
        return layout
    }

    private fun buildTerminalContainer(): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Quick-command horizontal strip for 1-tap troubleshooting
        val chipRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val quickCommands = listOf("url", "status", "health", "sessions", "port", "heal-db", "ps", "storage", "logs err", "help")
        quickCommands.forEachIndexed { idx, cmd ->
            val btn = Button(activity).apply {
                UiStyle.styleSecondaryButton(activity, this, cmd)
                isAllCaps = false
                text = cmd
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
                setOnClickListener { runCommand(cmd) }
            }
            chipRow.addView(btn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)).apply {
                if (idx < quickCommands.lastIndex) rightMargin = UiStyle.dp(activity, 6)
            })
        }
        val chipScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(chipRow)
        }
        box.addView(chipScroll, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = UiStyle.dp(activity, 8)
        })

        // Scrollable OLED terminal output
        termScrollView = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_CARD,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
        }
        termOutputText = TextView(activity).apply {
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(UiStyle.dp(activity, 1).toFloat(), 1.12f)
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
            setTextIsSelectable(true)
        }
        termScrollView?.addView(termOutputText)
        box.addView(termScrollView, LinearLayout.LayoutParams(-1, 0, 1.0f))

        // Bottom command input bar
        val inputRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 10)
            )
            setPadding(UiStyle.dp(activity, 10), UiStyle.dp(activity, 4), UiStyle.dp(activity, 6), UiStyle.dp(activity, 4))
        }

        inputRow.addView(TextView(activity).apply {
            text = "$"
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(UiStyle.toneColor(activity, 2))
            setPadding(0, 0, UiStyle.dp(activity, 6), 0)
        })

        termInput = EditText(activity).apply {
            hint = "Enter command (e.g. url, status, help)"
            setHintTextColor(UiStyle.COLOR_MUTED_TEXT)
            setTextColor(Color.WHITE)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            background = null
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, event ->
                val enterPressed = event != null && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER
                if (actionId == EditorInfo.IME_ACTION_SEND || enterPressed) {
                    val cmd = text?.toString().orEmpty()
                    if (cmd.isNotBlank()) runCommand(cmd)
                    true
                } else {
                    false
                }
            }
        }
        inputRow.addView(termInput, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 34), 1.0f))

        val histBtn = TextView(activity).apply {
            text = "▲"
            textSize = 10f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            gravity = Gravity.CENTER
            setPadding(UiStyle.dp(activity, 8), UiStyle.dp(activity, 6), UiStyle.dp(activity, 8), UiStyle.dp(activity, 6))
            setOnClickListener { stepHistoryUp() }
        }
        inputRow.addView(histBtn)

        termRunBtn = Button(activity).apply {
            UiStyle.stylePrimaryButton(activity, this, "RUN")
            textSize = 9.5f
            setPadding(UiStyle.dp(activity, 12), 0, UiStyle.dp(activity, 12), 0)
            setOnClickListener {
                if (runningCommand.get()) {
                    cancelRunningCommand()
                } else {
                    val cmd = termInput?.text?.toString().orEmpty()
                    if (cmd.isNotBlank()) runCommand(cmd)
                }
            }
        }
        inputRow.addView(termRunBtn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 30)))

        box.addView(inputRow, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiStyle.dp(activity, 8)
        })

        return box
    }

    private fun buildBenchContainer(): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        benchRunBtn = Button(activity).apply {
            UiStyle.stylePrimaryButton(activity, this, "RUN ALL")
            textSize = 9.5f
            contentDescription = "Run hardware and software codec benchmark suite"
            setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
            setOnClickListener { onBenchRunClicked() }
        }
        actionRow.addView(benchRunBtn, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 34), 1.0f).apply {
            rightMargin = UiStyle.dp(activity, 6)
        })

        benchAutoBtn = Button(activity).apply {
            textSize = 9.5f
            contentDescription = "Toggle automatic one-shot benchmark per build"
            setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
            setOnClickListener {
                val next = !DiagnosticHistory.isAutoBenchEnabled(activity)
                DiagnosticHistory.setAutoBenchEnabled(activity, next)
                updateBenchAutoButton()
                Toast.makeText(activity, if (next) "Auto benchmark enabled" else "Auto benchmark paused", Toast.LENGTH_SHORT).show()
                if (next) maybeTriggerAutoBenchmark()
            }
        }
        actionRow.addView(benchAutoBtn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 34)).apply {
            rightMargin = UiStyle.dp(activity, 6)
        })

        val exportBtn = Button(activity).apply {
            UiStyle.styleSecondaryButton(activity, this, "EXPORT")
            textSize = 9.5f
            contentDescription = "Export or copy benchmark diagnostic report"
            setPadding(UiStyle.dp(activity, 12), 0, UiStyle.dp(activity, 12), 0)
            setOnClickListener { exportBenchReport() }
        }
        actionRow.addView(exportBtn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 34)))

        val controlCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.card(activity),
                UiStyle.borderColor(activity),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
        }
        controlCard.addView(actionRow)
        benchControlsHintView = TextView(activity).apply {
            text = "Tests synthetic H.264/HEVC/VP9/AV1 decode & encode in private temp clips. Stop Jellyfin first for accurate HW vs SW results."
            textSize = 10f
            setTextColor(UiStyle.mutedText(activity))
            setPadding(0, UiStyle.dp(activity, 6), 0, 0)
        }
        controlCard.addView(benchControlsHintView)
        box.addView(controlCard, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = UiStyle.dp(activity, 8)
        })

        benchStatusView = TextView(activity).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 8)
            )
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 7), UiStyle.dp(activity, 12), UiStyle.dp(activity, 7))
            visibility = View.GONE
        }
        box.addView(benchStatusView, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = UiStyle.dp(activity, 10)
        })

        benchReportScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
        }
        benchContentLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 6))
        }
        benchReportScroll?.addView(benchContentLayout)
        box.addView(benchReportScroll, LinearLayout.LayoutParams(-1, 0, 1.0f))

        // Bottom SUMMARY | DETAILS switch inside BENCH only (minimal OLED monochrome)
        val bottomSeg = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 10)
            )
            setPadding(UiStyle.dp(activity, 3), UiStyle.dp(activity, 3), UiStyle.dp(activity, 3), UiStyle.dp(activity, 3))
        }
        benchSubTabSummaryBtn = Button(activity).apply {
            text = "SUMMARY"
            setOnClickListener { switchBenchSubTab(BenchSubTab.SUMMARY) }
        }
        benchSubTabResultsBtn = Button(activity).apply {
            text = "DETAILS"
            setOnClickListener { switchBenchSubTab(BenchSubTab.RESULTS) }
        }
        bottomSeg.addView(benchSubTabSummaryBtn, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 30), 1.0f))
        bottomSeg.addView(benchSubTabResultsBtn, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 30), 1.0f))
        box.addView(bottomSeg, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiStyle.dp(activity, 8)
        })

        updateBenchAutoButton()
        updateBenchSubTabUi()
        return box
    }

    private fun switchBenchSubTab(next: BenchSubTab) {
        if (benchSubTab == next) return
        benchSubTab = next
        updateBenchSubTabUi()
        lastBenchData?.let {
            renderBenchCards(it)
            logsStatusSubtitle?.text = if (benchSubTab == BenchSubTab.SUMMARY) {
                "${it.totalMovies} plays · ${it.totalStarts} starts"
            } else {
                it.countsLine
            }
        } ?: refreshBenchUi()
        benchReportScroll?.post { benchReportScroll?.scrollTo(0, 0) }
    }

    private fun updateBenchSubTabUi() {
        styleModePill(benchSubTabSummaryBtn, benchSubTab == BenchSubTab.SUMMARY)
        styleModePill(benchSubTabResultsBtn, benchSubTab == BenchSubTab.RESULTS)
        benchSubTabSummaryBtn?.textSize = 10f
        benchSubTabResultsBtn?.textSize = 10f
    }

    private fun updateBenchAutoButton() {
        val enabled = DiagnosticHistory.isAutoBenchEnabled(activity)
        benchAutoBtn?.apply {
            text = if (enabled) "AUTO:ON" else "AUTO:OFF"
            UiStyle.styleToggleButton(activity, this, enabled)
            textSize = 9.5f
            setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
        }
    }

    private fun updateBenchRunButton(running: Boolean) {
        benchRunBtn?.apply {
            if (running) {
                UiStyle.styleDestructiveButton(activity, this, "CANCEL")
            } else {
                UiStyle.stylePrimaryButton(activity, this, "RUN ALL")
            }
            textSize = 9.5f
            setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
        }
    }

    private fun friendlyBenchMessage(raw: String): Pair<String, Int> {
        val lower = raw.lowercase(Locale.ROOT)
        val codes = listOf(
            "server_active", "thermal_severe", "low_memory", "previous_child_still_running",
            "cancelled", "timeout", "cleanup_failed", "launch_failed", "incomplete_output"
        )
        for (code in codes) {
            if (lower.contains(code) || lower.contains(code.replace('_', ' '))) {
                return BenchmarkRunner.explainBlockReason(code) to if (code == "cancelled") 0 else 2
            }
        }
        return if (lower.contains("failed") || lower.contains("error")) raw to 3
        else raw to 1
    }

    private fun onBenchRunClicked() {
        if (BenchmarkRunner.isRunning()) {
            BenchmarkRunner.cancel()
            benchLastResultText = "Cancellation requested. Stopping active FFmpeg test..."
            benchLastResultTone = 2
            benchStatusView?.visibility = View.VISIBLE
            benchStatusView?.setTextColor(UiStyle.toneColor(activity, 2))
            benchStatusView?.text = benchLastResultText
            return
        }
        benchLastResultText = ""
        updateBenchRunButton(true)
        benchStatusView?.visibility = View.VISIBLE
        benchStatusView?.setTextColor(UiStyle.secondaryText(activity))
        benchStatusView?.text = "Starting HW vs SW benchmark suite..."
        val accepted = BenchmarkRunner.startAll(
            activity,
            BenchmarkRunner.ProgressListener { msg ->
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        benchStatusView?.visibility = View.VISIBLE
                        benchStatusView?.setTextColor(UiStyle.secondaryText(activity))
                        benchStatusView?.text = msg
                    }
                }
            },
            BenchmarkRunner.Listener { msg ->
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        val (friendly, tone) = friendlyBenchMessage(msg)
                        benchLastResultText = friendly
                        benchLastResultTone = tone
                        updateBenchRunButton(BenchmarkRunner.isRunning())
                        benchStatusView?.visibility = View.VISIBLE
                        benchStatusView?.setTextColor(UiStyle.toneColor(activity, tone))
                        benchStatusView?.text = friendly
                        refreshBenchUi()
                    }
                }
            }
        )
        if (!accepted) {
            updateBenchRunButton(BenchmarkRunner.isRunning())
            benchLastResultText = "Another benchmark is already running."
            benchLastResultTone = 2
            benchStatusView?.visibility = View.VISIBLE
            benchStatusView?.setTextColor(UiStyle.toneColor(activity, 2))
            benchStatusView?.text = benchLastResultText
        }
    }

    private fun maybeTriggerAutoBenchmark() {
        if (!DiagnosticHistory.shouldRunAutoSuite(activity) || BenchmarkRunner.isRunning()) return
        BenchmarkRunner.maybeStartAutoSuite(
            activity,
            BenchmarkRunner.ProgressListener { msg ->
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed && tabMode == TabMode.BENCH) {
                        benchStatusView?.text = "AUTO · $msg"
                        updateBenchRunButton(true)
                    }
                }
            },
            BenchmarkRunner.Listener { msg ->
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        updateBenchRunButton(BenchmarkRunner.isRunning())
                        if (tabMode == TabMode.BENCH) {
                            benchStatusView?.text = "AUTO · $msg"
                            refreshBenchUi()
                        }
                    }
                }
            }
        )
    }

    private fun exportBenchReport() {
        val options = listOf(
            DiagnosticHistory.SEC_MOVIES to "Movie & Playback Reports",
            DiagnosticHistory.SEC_ENV_POWER to "Screen / Charging / Battery / Idle",
            DiagnosticHistory.SEC_STARTUP_CRASH to "Startup, Shutdown & Crashes",
            DiagnosticHistory.SEC_TRANSCODING to "Transcoding & Hardware Codecs",
            DiagnosticHistory.SEC_COMPARISONS to "Comparisons & Speed Benchmarks"
        )
        val checks = ArrayList<android.widget.CheckBox>()
        val panel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val quickRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 6))
        }
        quickRow.addView(Button(activity).apply {
            UiStyle.styleSecondaryButton(activity, this, "ALL")
            textSize = 9.5f
            setOnClickListener { checks.forEach { it.isChecked = true } }
        }, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 28), 1f).apply { rightMargin = UiStyle.dp(activity, 6) })
        quickRow.addView(Button(activity).apply {
            UiStyle.styleSecondaryButton(activity, this, "NONE")
            textSize = 9.5f
            setOnClickListener { checks.forEach { it.isChecked = false } }
        }, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 28), 1f))
        panel.addView(quickRow)

        options.forEach { (_, label) ->
            val cb = android.widget.CheckBox(activity).apply {
                text = label
                isChecked = true
                setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                textSize = 12f
                buttonTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            }
            checks.add(cb)
            panel.addView(cb)
        }

        fun selectedSet(): Set<String> {
            val out = LinkedHashSet<String>()
            options.forEachIndexed { idx, (key, _) -> if (checks[idx].isChecked) out.add(key) }
            return out
        }

        UiStyle.showOledDialog(
            activity,
            "Export / Copy Report",
            "Pick all-in-one or only the sections you want.",
            panel,
            "EXPORT ZIP",
            Color.WHITE,
            Runnable {
                val chosen = selectedSet()
                if (chosen.isEmpty()) {
                    Toast.makeText(activity, "Select at least one section.", Toast.LENGTH_SHORT).show()
                    return@Runnable
                }
                val appCtx = activity.applicationContext
                val lines = PlaybackReportTracker.getActiveLiveLines()
                termExecutor.execute {
                    val result = runCatching { DiagnosticExport.createSelected(appCtx, chosen, lines) }
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        result.onSuccess { file ->
                            try {
                                val uri = androidx.core.content.FileProvider.getUriForFile(
                                    activity, activity.packageName + ".fileprovider", file
                                )
                                val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                    type = "application/zip"
                                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                    clipData = ClipData.newRawUri("Fishbowl Report", uri)
                                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                activity.startActivity(android.content.Intent.createChooser(share, "Export Fishbowl Report"))
                            } catch (_: Exception) {
                                Toast.makeText(activity, "Could not share report.", Toast.LENGTH_SHORT).show()
                            }
                        }.onFailure {
                            Toast.makeText(activity, "Could not export report.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            "COPY TEXT",
            Runnable {
                val chosen = selectedSet()
                if (chosen.isEmpty()) {
                    Toast.makeText(activity, "Select at least one section.", Toast.LENGTH_SHORT).show()
                    return@Runnable
                }
                val appCtx = activity.applicationContext
                val lines = PlaybackReportTracker.getActiveLiveLines()
                termExecutor.execute {
                    val text = runCatching { DiagnosticHistory.buildSelectedReport(appCtx, lines, chosen) }.getOrNull()
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        if (text.isNullOrBlank()) {
                            Toast.makeText(activity, "Could not build report.", Toast.LENGTH_SHORT).show()
                        } else {
                            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Fishbowl Bench Report", text))
                            Toast.makeText(activity, "Selected report copied (${chosen.size} sections)", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        )
    }

    private fun refreshBenchUi() {
        val appCtx = activity.applicationContext
        val running = BenchmarkRunner.isRunning()
        updateBenchRunButton(running)
        updateBenchAutoButton()
        updateBenchSubTabUi()
        val liveProgress = BenchmarkRunner.getCurrentProgress()
        val activeLines = PlaybackReportTracker.getActiveLiveLines()
        val statusText = when {
            running && liveProgress.isNotEmpty() -> liveProgress
            running -> "Running codec speed tests..."
            benchLastResultText.isNotEmpty() -> benchLastResultText
            activeLines.isNotEmpty() -> "Tracking ${activeLines.size} active stream(s)"
            else -> ""
        }
        benchStatusView?.apply {
            text = statusText
            setTextColor(
                if (!running && benchLastResultText.isNotEmpty()) UiStyle.toneColor(activity, benchLastResultTone)
                else UiStyle.secondaryText(activity)
            )
            visibility = if (statusText.isNotEmpty()) View.VISIBLE else View.GONE
        }
        termExecutor.execute {
            val data = runCatching {
                DiagnosticHistory.buildBenchViewData(appCtx, activeLines)
            }.getOrNull()
            val installHistory = runCatching {
                com.fishbowl.app.install.StagedInstall.readInstallBenchHistory(appCtx.filesDir)
                    .asReversed()
                    .map { obj ->
                        val mode = obj.optString("mode", "unknown")
                        val totalSec = obj.optLong("totalMs", 0L) / 1000.0
                        val extractSec = obj.optLong("extractMs", 0L) / 1000.0
                        val smokeMs = obj.optLong("smokeMs", 0L)
                        val swapMs = obj.optLong("swapMs", 0L)
                        val workers = obj.optInt("workers", 0)
                        val thermal = obj.optInt("thermalStatus", -1)
                        val reused = obj.optInt("reusedFiles", 0)
                        DiagnosticHistory.MetricRow(
                            "Runtime $mode install",
                            String.format(Locale.US, "%.2fs", totalSec),
                            String.format(Locale.US, "extract %.2fs · smoke %dms · swap %dms · workers %d · thermal %d · reused %d",
                                extractSec, smokeMs, swapMs, workers, thermal, reused),
                            if (obj.optBoolean("pendingVerify", false)) 0 else 1
                        )
                    }
            }.getOrDefault(emptyList())
            val exitHistoryRows = runCatching {
                val rows = ArrayList<DiagnosticHistory.MetricRow>()
                val df = java.text.SimpleDateFormat("MMM d HH:mm:ss", Locale.US)
                val snap = com.fishbowl.app.core.CrashLoopGuard.getSnapshot(appCtx, System.currentTimeMillis())
                val stackActive = appCtx.getSharedPreferences("fishbowl_service", android.content.Context.MODE_PRIVATE)
                    .getBoolean("stack_active", false)
                val guardVal = "${snap.activeInWindow}/${snap.maxRestarts} in 10m"
                val guardNote = buildString {
                    append("stack_active=").append(stackActive)
                    if (snap.windowExpiresInMs > 0L) append(" · expires in ").append(snap.windowExpiresInMs / 1000L).append('s')
                    else append(" · window clear")
                }
                rows.add(DiagnosticHistory.MetricRow(
                    "CrashLoopGuard Window",
                    guardVal,
                    guardNote,
                    when {
                        snap.activeInWindow >= snap.maxRestarts -> 3
                        snap.activeInWindow > 0 -> 2
                        else -> 1
                    }
                ))
                snap.entries.asReversed().take(6).forEach { e ->
                    val tone = if (e.category == "os_lmk_kill" || e.category == "os_app_crash" || e.category == "jellyfin_crash" || e.category == "jellyfin_signal") 3 else 2
                    rows.add(DiagnosticHistory.MetricRow(
                        "Guard · ${e.category}",
                        df.format(java.util.Date(e.timestampMs)),
                        e.detail,
                        tone
                    ))
                }
                rows.addAll(DiagnosticHistory.getRecentAndroidExitRows(appCtx, 12))
                JellyfinController.getKillHistory(appCtx).take(6).forEach { k ->
                    rows.add(DiagnosticHistory.MetricRow(
                        "Jellyfin · ${k.reason}",
                        df.format(java.util.Date(k.timestamp)),
                        "exit ${k.exitCode} · uptime ${k.uptimeSeconds}s · disk ${k.freeStorageMb}MB · ram ${k.freeRamMb}MB",
                        if (k.reason.contains("Manual", true)) 0 else 2
                    ))
                }
                rows
            }.getOrDefault(emptyList())
            val copyText = runCatching {
                DiagnosticHistory.buildAllInOneReport(appCtx, activeLines)
            }.getOrDefault("")
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed && tabMode == TabMode.BENCH) {
                    lastBenchReportText = copyText
                    lastInstallBenchRows = installHistory
                    lastExitHistoryRows = exitHistoryRows
                    if (data != null) {
                        lastBenchData = data
                        renderBenchCards(data)
                        logsStatusSubtitle?.text = if (benchSubTab == BenchSubTab.SUMMARY) {
                            "${data.totalMovies} plays · ${data.totalStarts} starts"
                        } else {
                            data.countsLine
                        }
                    } else {
                        benchContentLayout?.removeAllViews()
                        benchContentLayout?.addView(TextView(activity).apply {
                            text = "Could not load saved benchmark data."
                            textSize = 12f
                            setTextColor(UiStyle.COLOR_MUTED_TEXT)
                            setPadding(UiStyle.dp(activity, 8), UiStyle.dp(activity, 16), UiStyle.dp(activity, 8), 0)
                        })
                    }
                }
            }
        }
    }

    private fun toneColor(tone: Int): Int = UiStyle.toneColor(activity, tone)

    private fun createBenchCard(title: String, subtitle: String? = null): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_CARD,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
            setPadding(UiStyle.dp(activity, 14), UiStyle.dp(activity, 12), UiStyle.dp(activity, 14), UiStyle.dp(activity, 12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = UiStyle.dp(activity, 8)
            }
        }
        card.addView(TextView(activity).apply {
            text = title
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        if (!subtitle.isNullOrBlank()) {
            card.addView(TextView(activity).apply {
                text = subtitle
                textSize = 10.5f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, UiStyle.dp(activity, 2), 0, UiStyle.dp(activity, 4))
            })
        } else {
            card.addView(UiStyle.createSpacer(activity, 4))
        }
        return card
    }

    private fun addMetricRow(card: LinearLayout, row: DiagnosticHistory.MetricRow, addDivider: Boolean) {
        if (addDivider) card.addView(UiStyle.createDivider(activity, 6))
        val line = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val left = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(activity).apply {
                text = row.label
                textSize = 12f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            })
            if (!row.note.isNullOrBlank()) {
                addView(TextView(activity).apply {
                    text = row.note
                    textSize = 10.5f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    setPadding(0, UiStyle.dp(activity, 1), 0, 0)
                })
            }
        }
        line.addView(left, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 10) })
        line.addView(TextView(activity).apply {
            text = row.value
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(toneColor(row.tone))
            gravity = Gravity.END
            maxLines = 2
        })
        card.addView(line)
    }

    private fun addComparisonRow(card: LinearLayout, row: DiagnosticHistory.ComparisonRow, addDivider: Boolean) {
        if (addDivider) card.addView(UiStyle.createDivider(activity, 6))
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(activity).apply {
            text = row.label
            textSize = 12f
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 8) })
        top.addView(TextView(activity).apply {
            text = row.deltaLabel
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(toneColor(row.tone))
        })
        card.addView(top)
        card.addView(TextView(activity).apply {
            val leftPart = if (row.firstTag.isNullOrEmpty()) row.firstLabel else "${row.firstTag}: ${row.firstLabel}"
            val rightPart = if (row.latestTag.isNullOrEmpty()) row.latestLabel else "${row.latestTag}: ${row.latestLabel}"
            text = "$leftPart  ·  $rightPart"
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 2), 0, 0)
        })
    }

    private fun addMovieRow(card: LinearLayout, m: DiagnosticHistory.MovieCard, addDivider: Boolean) {
        if (addDivider) card.addView(UiStyle.createDivider(activity, 6))
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(activity).apply {
            text = m.title
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 8) })
        top.addView(TextView(activity).apply {
            text = m.modeBadge
            textSize = 10.5f
            setTextColor(toneColor(m.tone))
        })
        card.addView(top)
        if (!m.formatLine.isNullOrBlank()) {
            card.addView(TextView(activity).apply {
                text = m.formatLine
                textSize = 10.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                setPadding(0, UiStyle.dp(activity, 2), 0, 0)
            })
        }
        card.addView(TextView(activity).apply {
            text = m.statsLine
            textSize = 10.5f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, UiStyle.dp(activity, 1), 0, 0)
        })
        card.addView(TextView(activity).apply {
            text = m.deviceLine
            textSize = 10f
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, UiStyle.dp(activity, 1), 0, 0)
        })
    }

    private fun createStatTile(label: String, value: String, hint: String, tone: Int): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_CARD,
                UiStyle.borderColor(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 12)
            )
            setPadding(UiStyle.dp(activity, 14), UiStyle.dp(activity, 12), UiStyle.dp(activity, 14), UiStyle.dp(activity, 12))
            addView(TextView(activity).apply {
                text = label
                textSize = 9.5f
                letterSpacing = 0.08f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
            })
            addView(TextView(activity).apply {
                text = value
                textSize = 20f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(toneColor(tone))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, UiStyle.dp(activity, 4), 0, 0)
            })
            addView(TextView(activity).apply {
                text = hint
                textSize = 10.5f
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, UiStyle.dp(activity, 2), 0, 0)
            })
        }
    }

    private fun extractMatch(input: String?, regex: Regex): String? {
        if (input.isNullOrBlank()) return null
        return regex.find(input)?.groupValues?.getOrNull(1)?.trim()
    }

    private fun simpleModeLabel(rawBadge: String): String {
        val clean = rawBadge.substringBefore("·").trim()
        return when {
            clean.equals("Direct Play", true) -> "Direct Play"
            clean.equals("Remux", true) || clean.equals("Direct Stream", true) -> "Remux"
            clean.equals("Full HW", true) -> "Full HW"
            clean.equals("Full SW", true) -> "Full SW"
            clean.equals("Hybrid", true) -> "Hybrid"
            clean.equals("Audio-Only", true) || clean.contains("Audio", true) -> "Audio-Only"
            clean.contains("HW", true) || clean.contains("Hardware", true) -> "Full HW"
            clean.contains("SW", true) || clean.contains("Software", true) -> "Full SW"
            clean.isNotEmpty() -> clean
            else -> "Played"
        }
    }

    private fun buildHwSwCardBody(cardData: DiagnosticHistory.HwSwComparisonCard): LinearLayout {
        val wrap = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(TextView(activity).apply {
            text = "${cardData.title} · ${cardData.resolution}"
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.primaryText(activity))
            setPadding(0, 0, 0, UiStyle.dp(activity, 4))
        })

        fun addMethodBlock(m: DiagnosticHistory.MethodMetric) {
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = UiStyle.borderedRoundedDrawable(
                    UiStyle.surfaceElevated(activity),
                    UiStyle.borderColor(activity),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 8)
                )
                setPadding(UiStyle.dp(activity, 10), UiStyle.dp(activity, 8), UiStyle.dp(activity, 10), UiStyle.dp(activity, 8))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiStyle.dp(activity, 6) }
            }
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(TextView(activity).apply {
                text = "${m.methodLabel} (${m.processingPath})"
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(UiStyle.primaryText(activity))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            top.addView(TextView(activity).apply {
                text = m.whenLabel
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.mutedText(activity))
            })
            box.addView(top)
            box.addView(TextView(activity).apply {
                text = "Codec: ${m.codec} · Dec: ${m.decoder} · Enc: ${m.encoder}"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.secondaryText(activity))
                setPadding(0, UiStyle.dp(activity, 2), 0, 0)
            })
            box.addView(TextView(activity).apply {
                text = "Speed: ${m.speedText} · FPS: ${m.fpsText} · CPU: ${m.cpuText}"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.primaryText(activity))
                setPadding(0, UiStyle.dp(activity, 2), 0, 0)
            })
            box.addView(TextView(activity).apply {
                text = "RAM: ${m.ramText} · Swap: ${m.swapText} · Thermal: ${m.thermalText} · Battery: ${m.batteryText}"
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTextColor(UiStyle.mutedText(activity))
                setPadding(0, UiStyle.dp(activity, 2), 0, 0)
            })
            wrap.addView(box)
        }

        addMethodBlock(cardData.hw)
        addMethodBlock(cardData.sw)

        cardData.verdicts.forEachIndexed { idx, row ->
            addMetricRow(wrap, row, idx > 0)
        }
        return wrap
    }

    private fun renderBenchCards(data: DiagnosticHistory.BenchViewData) {
        val prevScrollY = if (benchSubTab == BenchSubTab.RESULTS) (benchReportScroll?.scrollY ?: 0) else 0
        val root = benchContentLayout ?: return
        root.removeAllViews()

        if (benchSubTab == BenchSubTab.SUMMARY) {
            if (data.activeNow.isNotEmpty()) {
                val nowCard = createBenchCard("Playing Now")
                data.activeNow.forEachIndexed { idx, line ->
                    if (idx > 0) nowCard.addView(UiStyle.createDivider(activity, 4))
                    nowCard.addView(TextView(activity).apply {
                        text = line
                        textSize = 11f
                        setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                    })
                }
                root.addView(nowCard)
            }

            val startRow = data.healthRows.firstOrNull { it.label.startsWith("Server Start", true) }
            val healthRow = data.healthRows.firstOrNull { it.label.startsWith("Health", true) }
            val stabilityRow = data.healthRows.firstOrNull { it.label.startsWith("Stability", true) }
            val memRow = data.memoryPowerRows.firstOrNull { it.label.startsWith("Memory", true) }
            val cpuRow = data.memoryPowerRows.firstOrNull { it.label.startsWith("CPU", true) }
            val batRow = data.memoryPowerRows.firstOrNull { it.label.startsWith("Battery", true) }
            val tcRow = data.libraryTranscodeRows.firstOrNull { it.label.startsWith("Video Transcoding", true) }

            val startVal = extractMatch(startRow?.value, Regex("""([0-9.]+s)""")) ?: "--"
            val startMed = extractMatch(startRow?.note, Regex("""Med\s+([0-9.]+s)"""))
            val startHint = if (startMed != null) "typical $startMed" else "${data.totalStarts} starts"

            val uptimeVal = extractMatch(healthRow?.value, Regex("""\(([0-9.]+%)\)""")) ?: "--"
            val respMs = extractMatch(healthRow?.note, Regex("""([0-9]+\s*ms)"""))
            val uptimeHint = if (respMs != null) "$respMs reply" else "waiting"

            val ramOnlyMb = extractMatch(memRow?.value, Regex("""([0-9]+)\s*MB\s*RAM"""))?.toIntOrNull()
            val swapMb = extractMatch(memRow?.value, Regex("""([0-9]+)\s*MB\s*swap"""))?.toIntOrNull() ?: 0
            val ramVal = when {
                ramOnlyMb != null && swapMb > 0 -> "${ramOnlyMb + swapMb} MB"
                ramOnlyMb != null -> "$ramOnlyMb MB"
                else -> extractMatch(memRow?.value, Regex("""([0-9]+\s*MB)""")) ?: "--"
            }
            val ramAvg = extractMatch(memRow?.note, Regex("""Average\s+([0-9]+\s*MB)"""))
            val ramHint = when {
                ramOnlyMb != null && swapMb > 0 -> "$ramOnlyMb RAM · $swapMb swap"
                ramAvg != null -> "avg $ramAvg"
                else -> "app + server"
            }

            val cpuIdle = extractMatch(cpuRow?.value, Regex("""Idle\s+([0-9.]+%)"""))
            val cpuPlay = extractMatch(cpuRow?.value, Regex("""Playing\s+([0-9.]+%)"""))
            val cpuVal = cpuIdle ?: cpuPlay ?: "--"
            val cpuHint = when {
                cpuIdle != null && cpuPlay != null -> "play $cpuPlay"
                cpuIdle != null -> "while idle"
                cpuPlay != null -> "while playing"
                else -> "no data yet"
            }

            val batVal = extractMatch(batRow?.value, Regex("""([0-9.]+%/hr)"""))
                ?: extractMatch(batRow?.value, Regex("""([0-9.]+\s*mAh/hr)"""))
                ?: "--"
            val peakTemp = extractMatch(batRow?.note, Regex("""Peak bat\s+([0-9.]+)\s*C"""))
            val batHint = if (peakTemp != null) "peak ${peakTemp.substringBefore(".")}°C" else "unplugged drain"

            val isHw = tcRow?.value?.contains("Hardware", true) == true
            val tcVal = when {
                tcRow == null -> "--"
                isHw -> "HW"
                else -> "SW"
            }
            val tcHint = when {
                tcRow == null -> "not checked"
                isHw -> "MediaCodec"
                else -> "Software"
            }

            val gridPairs = listOf(
                Triple(Triple("START TIME", startVal, startHint), startRow?.tone ?: 0,
                    Triple("UPTIME", uptimeVal, uptimeHint) to (healthRow?.tone ?: 0)),
                Triple(Triple("RAM USED", ramVal, ramHint), 0,
                    Triple("CPU IDLE", cpuVal, cpuHint) to 0),
                Triple(Triple("BATTERY", batVal, batHint), batRow?.tone ?: 0,
                    Triple("TRANSCODE", tcVal, tcHint) to (tcRow?.tone ?: 0))
            )
            gridPairs.forEach { (leftInfo, leftTone, rightPair) ->
                val (rightInfo, rightTone) = rightPair
                val pairRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                        bottomMargin = UiStyle.dp(activity, 8)
                    }
                }
                pairRow.addView(
                    createStatTile(leftInfo.first, leftInfo.second, leftInfo.third, leftTone),
                    LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 4) }
                )
                pairRow.addView(
                    createStatTile(rightInfo.first, rightInfo.second, rightInfo.third, rightTone),
                    LinearLayout.LayoutParams(0, -2, 1.0f).apply { leftMargin = UiStyle.dp(activity, 4) }
                )
                root.addView(pairRow)
            }

            if (stabilityRow != null) {
                val crashes = extractMatch(stabilityRow.value, Regex("""([0-9]+)\s+crash"""))?.toIntOrNull() ?: 0
                val lmkCount = extractMatch(stabilityRow.value, Regex("""([0-9]+)\s+server LMK"""))?.toIntOrNull() ?: 0
                val summaryLine = when {
                    stabilityRow.tone == 1 -> "All good · 0 crashes"
                    crashes > 0 -> "$crashes crash(es) · tap for details"
                    lmkCount > 0 -> "0 crashes · $lmkCount memory restart(s)"
                    else -> stabilityRow.value
                }
                val statusDotColor = toneColor(stabilityRow.tone)
                val healthLine = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = UiStyle.borderedRoundedDrawable(
                        UiStyle.COLOR_CARD,
                        UiStyle.borderColor(),
                        UiStyle.dp(activity, 1),
                        UiStyle.dp(activity, 10)
                    )
                    setPadding(UiStyle.dp(activity, 14), UiStyle.dp(activity, 10), UiStyle.dp(activity, 14), UiStyle.dp(activity, 10))
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                        bottomMargin = UiStyle.dp(activity, 10)
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { switchBenchSubTab(BenchSubTab.RESULTS) }
                    addView(View(activity).apply {
                        background = UiStyle.circleDrawable(statusDotColor)
                    }, LinearLayout.LayoutParams(UiStyle.dp(activity, 6), UiStyle.dp(activity, 6)).apply {
                        rightMargin = UiStyle.dp(activity, 8)
                    })
                    addView(TextView(activity).apply {
                        text = summaryLine
                        textSize = 11.5f
                        setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                    }, LinearLayout.LayoutParams(0, -2, 1.0f))
                    addView(TextView(activity).apply {
                        text = "DETAILS ›"
                        textSize = 9.5f
                        letterSpacing = 0.06f
                        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                        setTextColor(UiStyle.COLOR_MUTED_TEXT)
                    })
                }
                root.addView(healthLine)
            }

            val conclusionsCard = createBenchCard("Performance Conclusions", "Based strictly on measured comparable data")
            val conclusions = if (data.conclusions.isNotEmpty()) data.conclusions else listOf("Run benchmarks or play media to generate measured conclusions.")
            conclusions.forEachIndexed { idx, line ->
                if (idx > 0) conclusionsCard.addView(UiStyle.createSpacer(activity, 4))
                val bulletRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                }
                bulletRow.addView(View(activity).apply {
                    background = UiStyle.circleDrawable(UiStyle.mutedText(activity))
                }, LinearLayout.LayoutParams(UiStyle.dp(activity, 4), UiStyle.dp(activity, 4)).apply {
                    topMargin = UiStyle.dp(activity, 6)
                    rightMargin = UiStyle.dp(activity, 8)
                })
                bulletRow.addView(TextView(activity).apply {
                    text = line
                    textSize = 11f
                    setTextColor(UiStyle.secondaryText(activity))
                }, LinearLayout.LayoutParams(0, -2, 1f))
                conclusionsCard.addView(bulletRow)
            }
            root.addView(conclusionsCard)

            val movieCard = createBenchCard("Recent Plays")
            if (data.movies.isEmpty()) {
                movieCard.addView(TextView(activity).apply {
                    text = "Play any movie or show to see it here."
                    textSize = 11.5f
                    setTextColor(UiStyle.COLOR_MUTED_TEXT)
                })
            } else {
                data.movies
                    .distinctBy { it.title.trim().lowercase(java.util.Locale.ROOT) }
                    .take(3)
                    .forEachIndexed { idx, m ->
                    if (idx > 0) movieCard.addView(UiStyle.createDivider(activity, 7))
                    val dur = m.statsLine.substringBefore("·").trim()
                    val devParts = m.deviceLine.split("·").map { it.trim() }
                    val client = devParts.getOrNull(1)?.takeIf {
                        it.isNotBlank() && !it.startsWith("Battery ", true) && !it.startsWith("Peak ", true)
                    }
                    val verdict = m.modeBadge.substringAfter("·", "").trim()
                    val meta = listOfNotNull(
                        dur.takeIf { it.isNotBlank() },
                        client,
                        verdict.takeIf { it.isNotBlank() && !it.equals("Smooth", true) }
                    ).joinToString(" · ")
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val left = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(activity).apply {
                            text = m.title
                            textSize = 12f
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            setTextColor(Color.WHITE)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                        if (meta.isNotEmpty()) {
                            addView(TextView(activity).apply {
                                text = meta
                                textSize = 10.5f
                                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                                setPadding(0, UiStyle.dp(activity, 1), 0, 0)
                            })
                        }
                    }
                    row.addView(left, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 8) })
                    row.addView(TextView(activity).apply {
                        text = simpleModeLabel(m.modeBadge)
                        textSize = 10.5f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(toneColor(m.tone))
                    })
                    movieCard.addView(row)
                }
            }
            root.addView(movieCard)
        } else {
            // DETAILS sub-tab: all sections collapsible, collapsed by default, with Expand All / Collapse All
            benchDetailSections.clear()
            benchDetailSectionKeys.clear()
            val expandBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = UiStyle.dp(activity, 8)
                }
            }
            expandBar.addView(Button(activity).apply {
                UiStyle.styleSecondaryButton(activity, this, "EXPAND ALL")
                textSize = 9.5f
                contentDescription = "Expand all benchmark detail sections"
                setOnClickListener {
                    expandedBenchSections.addAll(benchDetailSectionKeys)
                    benchDetailSections.forEach { it.setExpanded(true, animate = false) }
                }
            }, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 30), 1f).apply { rightMargin = UiStyle.dp(activity, 6) })
            expandBar.addView(Button(activity).apply {
                UiStyle.styleSecondaryButton(activity, this, "COLLAPSE ALL")
                textSize = 9.5f
                contentDescription = "Collapse all benchmark detail sections"
                setOnClickListener {
                    expandedBenchSections.clear()
                    benchDetailSections.forEach { it.setExpanded(false, animate = false) }
                }
            }, LinearLayout.LayoutParams(0, UiStyle.dp(activity, 30), 1f))
            root.addView(expandBar)

            fun addDetailSection(title: String, subtitle: String, body: View) {
                val sectionKey = title.substringBefore(" (")
                benchDetailSectionKeys.add(sectionKey)
                val handle = UiStyle.createCollapsibleCardHandle(
                    activity, title, subtitle, body,
                    initiallyExpanded = expandedBenchSections.contains(sectionKey), compact = true
                )
                handle.onToggle = { expanded ->
                    if (expanded) expandedBenchSections.add(sectionKey)
                    else expandedBenchSections.remove(sectionKey)
                }
                benchDetailSections.add(handle)
                root.addView(handle.card)
            }

            val healthBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            data.healthRows.forEachIndexed { idx, row -> addMetricRow(healthBody, row, idx > 0) }
            addDetailSection("Server Health & Speed", data.deviceLabel, healthBody)

            val memBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            data.memoryPowerRows.forEachIndexed { idx, row -> addMetricRow(memBody, row, idx > 0) }
            addDetailSection("Memory, CPU & Battery", "Combined Fishbowl app + Jellyfin server", memBody)

            val libBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            data.libraryTranscodeRows.forEachIndexed { idx, row -> addMetricRow(libBody, row, idx > 0) }
            addDetailSection("Library & Transcoding", "Encoding config and runtime log notes", libBody)

            val hwSwBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            if (data.hwSwComparisons.isEmpty()) {
                hwSwBody.addView(TextView(activity).apply {
                    text = "No comparable HW vs SW measurements yet. Stop Jellyfin and tap RUN ALL."
                    textSize = 11f
                    setTextColor(UiStyle.mutedText(activity))
                })
            } else {
                data.hwSwComparisons.forEachIndexed { idx, cardData ->
                    if (idx > 0) hwSwBody.addView(UiStyle.createDivider(activity, 10))
                    hwSwBody.addView(buildHwSwCardBody(cardData))
                }
            }
            addDetailSection(
                "HW vs SW Comparisons (${data.hwSwComparisons.size})",
                "Actual decoder, encoder, path, FPS, speed, CPU, RAM, swap, thermal & battery",
                hwSwBody
            )

            val pathBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            if (data.modeDurationTotals.hasAny()) {
                val md = data.modeDurationTotals
                val dParts = ArrayList<String>()
                if (md.directPlayMs > 0L) dParts.add("DP ${DiagnosticHistory.formatDurationShort(md.directPlayMs)}")
                if (md.directStreamMs > 0L) dParts.add("Remux ${DiagnosticHistory.formatDurationShort(md.directStreamMs)}")
                if (md.audioOnlyMs > 0L) dParts.add("Audio ${DiagnosticHistory.formatDurationShort(md.audioOnlyMs)}")
                if (md.hwVideoMs > 0L) dParts.add("HW ${DiagnosticHistory.formatDurationShort(md.hwVideoMs)}")
                if (md.swVideoMs > 0L) dParts.add("SW ${DiagnosticHistory.formatDurationShort(md.swVideoMs)}")
                if (md.unbucketedMs > 0L) dParts.add("Legacy ${DiagnosticHistory.formatDurationShort(md.unbucketedMs)}")
                addMetricRow(
                    pathBody,
                    DiagnosticHistory.MetricRow(
                        "Actual Duration by Mode",
                        dParts.size.toString() + " buckets",
                        dParts.joinToString(" · "),
                        0
                    ),
                    false
                )
            }
            if (data.pathBreakdown.isEmpty()) {
                pathBody.addView(TextView(activity).apply {
                    text = "Play media to populate Full HW / Full SW / Hybrid / Audio-Only / Remux / Direct Play stats."
                    textSize = 11f
                    setTextColor(UiStyle.mutedText(activity))
                })
            } else {
                data.pathBreakdown.forEachIndexed { idx, ps ->
                    val parts = ArrayList<String>()
                    parts.add("${ps.sessions} session${if (ps.sessions == 1) "" else "s"}")
                    parts.add(String.format(Locale.US, "avg %.1f stalls", ps.avgStalls))
                    if (ps.avgPeakPssMb != null) parts.add(String.format(Locale.US, "PSS %.0f MB", ps.avgPeakPssMb))
                    if (ps.avgPeakTempC != null) parts.add(String.format(Locale.US, "%.1f C", ps.avgPeakTempC))
                    addMetricRow(
                        pathBody,
                        DiagnosticHistory.MetricRow(ps.path, String.format(Locale.US, "%.1f stalls", ps.avgStalls), parts.joinToString(" · "), ps.tone),
                        idx > 0 || data.modeDurationTotals.hasAny()
                    )
                }
            }
            addDetailSection("Playback Path Breakdown (${data.pathBreakdown.size})", "Full HW, Full SW, Hybrid, Audio-Only, Remux & Direct Play", pathBody)

            val baseBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            if (data.firstVsLatest.isEmpty()) {
                baseBody.addView(TextView(activity).apply {
                    text = "Start the server or run a scan to build your first comparison baseline."
                    textSize = 11f
                    setTextColor(UiStyle.mutedText(activity))
                })
            } else {
                data.firstVsLatest.forEachIndexed { idx, row -> addComparisonRow(baseBody, row, idx > 0) }
            }
            addDetailSection("First vs Latest Baseline", "Locked baseline vs latest measurements", baseBody)

            if (data.otherComparisons.isNotEmpty()) {
                val moreBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                data.otherComparisons.forEachIndexed { idx, row -> addComparisonRow(moreBody, row, idx > 0) }
                addDetailSection("More Comparisons (${data.otherComparisons.size})", "Recent changes and playback mode deltas", moreBody)
            }

            val startsBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            if (data.starts.isEmpty()) {
                startsBody.addView(TextView(activity).apply {
                    text = "No starts recorded yet."
                    textSize = 11f
                    setTextColor(UiStyle.mutedText(activity))
                })
            } else {
                data.starts.forEachIndexed { idx, se ->
                    if (idx > 0) startsBody.addView(UiStyle.createDivider(activity, 5))
                    val tag = when {
                        se.isFirst && se.isLatest -> " (1st & latest)"
                        se.isFirst -> " (first)"
                        se.isLatest -> " (latest)"
                        else -> ""
                    }
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val left = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(activity).apply {
                            text = "Start #${se.index}$tag · ${se.whenLabel}"
                            textSize = 11.5f
                            setTextColor(if (se.isFirst || se.isLatest) UiStyle.primaryText(activity) else UiStyle.secondaryText(activity))
                        })
                        addView(TextView(activity).apply {
                            text = se.detail
                            textSize = 10f
                            setTextColor(UiStyle.mutedText(activity))
                        })
                    }
                    row.addView(left, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = UiStyle.dp(activity, 8) })
                    row.addView(TextView(activity).apply {
                        text = se.duration
                        textSize = 12f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(UiStyle.primaryText(activity))
                    })
                    startsBody.addView(row)
                }
            }
            addDetailSection("All Saved Server Starts (${data.starts.size})", "Up to 500 events; first start saved separately", startsBody)

            val installBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            if (lastInstallBenchRows.isEmpty()) {
                installBody.addView(TextView(activity).apply {
                    text = "No persisted runtime install timings yet."
                    textSize = 11f
                    setTextColor(UiStyle.mutedText(activity))
                })
            } else {
                lastInstallBenchRows.forEachIndexed { idx, row -> addMetricRow(installBody, row, idx > 0) }
            }
            addDetailSection("Runtime Install History (${lastInstallBenchRows.size})", "Persisted outside logcat (install_bench_history.jsonl)", installBody)

            val exitsBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            if (lastExitHistoryRows.isEmpty()) {
                exitsBody.addView(TextView(activity).apply {
                    text = "No process exit or restart history recorded yet."
                    textSize = 11f
                    setTextColor(UiStyle.mutedText(activity))
                })
            } else {
                lastExitHistoryRows.forEachIndexed { idx, row -> addMetricRow(exitsBody, row, idx > 0) }
            }
            addDetailSection(
                "Process Exits & Restart History (${lastExitHistoryRows.size})",
                "CrashLoopGuard window, Android exit reasons (FGS LMK vs cached) & kill history",
                exitsBody
            )

            val allMoviesBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            if (data.movies.isEmpty()) {
                allMoviesBody.addView(TextView(activity).apply {
                    text = "No playback sessions recorded yet."
                    textSize = 11f
                    setTextColor(UiStyle.mutedText(activity))
                })
            } else {
                data.movies.forEachIndexed { idx, m -> addMovieRow(allMoviesBody, m, idx > 0) }
            }
            addDetailSection("All Saved Playback Sessions (${data.totalMovies})", "Stores up to 120 playback sessions", allMoviesBody)

            val testsBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            if (data.speedTests.isEmpty()) {
                testsBody.addView(TextView(activity).apply {
                    text = "No codec speed tests yet. Tap RUN ALL when the server is stopped."
                    textSize = 11f
                    setTextColor(UiStyle.mutedText(activity))
                })
            } else {
                data.speedTests.forEachIndexed { idx, row -> addMetricRow(testsBody, row, idx > 0) }
            }
            addDetailSection("Measured Speed Tests (${data.speedTests.size})", "Synthetic tests (not real Jellyfin playback). Up to 160 records", testsBody)

            val capBody = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            if (data.codecCapabilities.isEmpty()) {
                capBody.addView(TextView(activity).apply {
                    text = "No Android Codec2 capabilities reported (requires API 29+)."
                    textSize = 11f
                    setTextColor(UiStyle.mutedText(activity))
                })
            } else {
                data.codecCapabilities.forEachIndexed { idx, row -> addMetricRow(capBody, row, idx > 0) }
            }
            addDetailSection("Advertised Hardware Codecs (${data.codecCapabilities.size})", "Capabilities only (NOT measured speed or Jellyfin HW proof)", capBody)
            if (prevScrollY > 0) {
                benchReportScroll?.post { benchReportScroll?.scrollTo(0, prevScrollY) }
            }
        }
    }

    private fun switchMode(next: TabMode) {
        tabMode = next
        benchHandler.removeCallbacks(benchRefreshRunnable)
        updateModeToggleUi()
        when (tabMode) {
            TabMode.TERM -> {
                lastBenchReportText = ""
                if (!termInitialized) {
                    termInitialized = true
                    appendTerminalLine("Fishbowl Terminal · App sandbox (no root)", UiStyle.toneColor(activity, 2))
                    appendTerminalLine("Type 'help' for built-in fixes (url, status, health, heal-db, port, sessions).", UiStyle.COLOR_SECONDARY_TEXT)
                    appendTerminalLine("Secrets and tokens are automatically redacted from output.", UiStyle.COLOR_MUTED_TEXT)
                    renderTerminal()
                }
                logsStatusSubtitle?.text = "Terminal ready · App sandbox · Secrets redacted"
                termScrollView?.post { termScrollView?.fullScroll(View.FOCUS_DOWN) }
            }
            TabMode.BENCH -> {
                hideKeyboard()
                refreshBenchUi()
                maybeTriggerAutoBenchmark()
                benchHandler.postDelayed(benchRefreshRunnable, 5_000L)
            }
            TabMode.LOGS -> {
                lastBenchReportText = ""
                hideKeyboard()
                refreshDisplay()
            }
        }
    }

    private fun styleModePill(btn: Button?, selected: Boolean) {
        btn ?: return
        btn.isAllCaps = true
        btn.textSize = 9f
        btn.minHeight = 0
        btn.minimumHeight = 0
        btn.minWidth = 0
        btn.minimumWidth = 0
        btn.stateListAnimator = null
        btn.setPadding(UiStyle.dp(activity, 8), 0, UiStyle.dp(activity, 8), 0)
        if (selected) {
            btn.setTextColor(Color.BLACK)
            btn.background = UiStyle.roundedDrawable(Color.WHITE, UiStyle.dp(activity, 6))
        } else {
            btn.setTextColor(UiStyle.COLOR_MUTED_TEXT)
            btn.background = null
        }
    }

    private fun updateModeToggleUi() {
        headerTitleView?.text = when (tabMode) {
            TabMode.LOGS -> "LOGS"
            TabMode.TERM -> "TERM"
            TabMode.BENCH -> "BENCH"
        }
        styleModePill(modeLogsBtn, tabMode == TabMode.LOGS)
        styleModePill(modeTermBtn, tabMode == TabMode.TERM)
        styleModePill(modeBenchBtn, tabMode == TabMode.BENCH)
        btnClearHeader?.visibility = View.VISIBLE
        btnClearHeader?.text = if (tabMode == TabMode.BENCH) "RST" else "CLR"
        logsControlsRow?.visibility = if (tabMode == TabMode.LOGS) View.VISIBLE else View.GONE
        logsScrollView?.visibility = if (tabMode == TabMode.LOGS) View.VISIBLE else View.GONE
        terminalContainer?.visibility = if (tabMode == TabMode.TERM) View.VISIBLE else View.GONE
        benchContainer?.visibility = if (tabMode == TabMode.BENCH) View.VISIBLE else View.GONE
    }

    private fun copyActiveOutput() {
        val text = when (tabMode) {
            TabMode.TERM -> termBuffer.toString()
            TabMode.BENCH -> lastBenchReportText
            TabMode.LOGS -> logsOutputText?.text?.toString().orEmpty()
        }
        if (text.isNotBlank() && !text.startsWith("No ") && !text.startsWith("Start Jellyfin")) {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val label = when (tabMode) {
                TabMode.TERM -> "Fishbowl Terminal"
                TabMode.BENCH -> "Fishbowl Auto Benchmark Report"
                TabMode.LOGS -> "Fishbowl Logs"
            }
            cm?.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(activity, "$label copied", Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearActiveOutput() {
        if (tabMode == TabMode.TERM) {
            termBuffer.clear()
            renderTerminal()
            Toast.makeText(activity, "Terminal cleared", Toast.LENGTH_SHORT).show()
        } else if (tabMode == TabMode.LOGS) {
            controller?.clearDisplayedLogs()
            refreshDisplay()
            Toast.makeText(activity, "Logs cleared", Toast.LENGTH_SHORT).show()
        } else if (tabMode == TabMode.BENCH) {
            UiStyle.showOledDialog(
                activity,
                "Save & reset benchmark",
                "Auto-saves a full ZIP backup before clearing for a fresh run.",
                TextView(activity).apply {
                    text = "A timestamped backup (report.txt, report.json, and CSVs) is automatically saved to Android/data/com.fishbowl.app/files/bench-archives/ (up to 20 archives). Reset aborts safely if saving fails. Old historical Android kills will not replay."
                    textSize = 12f
                    setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                },
                "SAVE & RESET",
                UiStyle.COLOR_DANGER,
                Runnable {
                    val appCtx = activity.applicationContext
                    termExecutor.execute {
                        val savedResult = runCatching { DiagnosticHistory.resetAll(appCtx) }
                        activity.runOnUiThread {
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                savedResult.onSuccess { savedFile ->
                                    val msg = if (savedFile != null) {
                                        "Auto-saved ${savedFile.name} & reset"
                                    } else {
                                        "History cleared for fresh run"
                                    }
                                    Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                                    refreshBenchUi()
                                }.onFailure {
                                    Toast.makeText(activity, "Auto-save failed. History kept intact.", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                },
                "CANCEL",
                null
            )
        }
    }

    private fun stepHistoryUp() {
        if (commandHistory.isEmpty()) return
        if (historyIndex < 0) {
            historyIndex = commandHistory.lastIndex
        } else if (historyIndex > 0) {
            historyIndex--
        }
        val cmd = commandHistory[historyIndex]
        termInput?.setText(cmd)
        termInput?.setSelection(cmd.length)
    }

    private fun runCommand(rawCmd: String) {
        val cmd = rawCmd.trim()
        if (cmd.isEmpty()) return
        if (!runningCommand.compareAndSet(false, true)) {
            Toast.makeText(activity, "Wait for current command or tap STOP.", Toast.LENGTH_SHORT).show()
            return
        }

        if (commandHistory.isEmpty() || commandHistory.last() != cmd) {
            commandHistory.add(cmd)
            if (commandHistory.size > 40) commandHistory.removeAt(0)
        }
        historyIndex = -1
        termInput?.setText("")

        appendTerminalLine("$ $cmd", Color.WHITE)
        renderTerminal()
        updateRunButton(running = true)
        logsStatusSubtitle?.text = "Running: $cmd"

        val appCtx = activity.applicationContext
        termExecutor.execute {
            val res = FishbowlTerminalEngine.execute(appCtx, cmd, controller, activeShellProcess)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                runningCommand.set(false)
                updateRunButton(running = false)
                if (res.clearTerminal) {
                    termBuffer.clear()
                } else if (res.output.isNotEmpty()) {
                    appendTerminalLine(res.output, if (res.isError) UiStyle.toneColor(activity, 3) else UiStyle.primaryText(activity))
                }
                renderTerminal()
                logsStatusSubtitle?.text = if (res.isError) {
                    "Finished with error (exit ${res.exitCode})"
                } else {
                    "Terminal ready · App sandbox · Secrets redacted"
                }
            }
        }
    }

    private fun cancelRunningCommand() {
        runCatching { com.fishbowl.app.core.AndroidCompat.destroyForcibly(activeShellProcess.get()) }
        logsStatusSubtitle?.text = "Stopping command..."
    }

    private fun updateRunButton(running: Boolean) {
        termRunBtn?.apply {
            if (running) {
                UiStyle.styleDestructiveButton(activity, this, "STOP")
            } else {
                UiStyle.stylePrimaryButton(activity, this, "RUN")
            }
            textSize = 9.5f
            setPadding(UiStyle.dp(activity, 12), 0, UiStyle.dp(activity, 12), 0)
        }
    }

    private fun appendTerminalLine(text: String, color: Int) {
        if (termBuffer.length > 48_000) {
            termBuffer.delete(0, termBuffer.length - 36_000)
        }
        if (termBuffer.isNotEmpty()) termBuffer.append("\n")
        val start = termBuffer.length
        termBuffer.append(text)
        termBuffer.setSpan(ForegroundColorSpan(color), start, termBuffer.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun renderTerminal() {
        termOutputText?.text = if (termBuffer.isEmpty()) "Ready." else termBuffer
        termScrollView?.post { termScrollView?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun hideKeyboard() {
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        termInput?.windowToken?.let { token -> imm?.hideSoftInputFromWindow(token, 0) }
    }

    private fun updateAutoButton() {
        autoBtn?.apply {
            text = if (autoScrollEnabled) "AUTO" else "MANUAL"
            UiStyle.styleToggleButton(activity, this, autoScrollEnabled)
            textSize = 9.5f
            setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
        }
    }

    private fun updateLogLevelChips() {
        val container = logLevelChipsContainer ?: return
        for (i in 0 until container.childCount) {
            val chip = container.getChildAt(i) as? Button ?: continue
            val text = chip.text.toString()
            val isSel = ("ALL" == text && "ALL" == selectedLogLevel) ||
                ("ERR" == text && "ERROR" == selectedLogLevel) ||
                ("WRN" == text && "WARNING" == selectedLogLevel) ||
                ("INF" == text && "INFO" == selectedLogLevel)

            UiStyle.styleToggleButton(activity, chip, isSel)
            chip.textSize = 9.5f
            chip.setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
            if (isSel && text == "ERR") {
                chip.setTextColor(UiStyle.COLOR_DANGER)
                chip.background = UiStyle.borderedRoundedDrawable(
                    UiStyle.colorWithAlpha(UiStyle.COLOR_DANGER, 32),
                    UiStyle.colorWithAlpha(UiStyle.COLOR_DANGER, 150),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 8)
                )
            } else if (isSel && text == "WRN") {
                chip.setTextColor(UiStyle.COLOR_WARNING)
                chip.background = UiStyle.borderedRoundedDrawable(
                    UiStyle.colorWithAlpha(UiStyle.COLOR_WARNING, 30),
                    UiStyle.colorWithAlpha(UiStyle.COLOR_WARNING, 150),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 8)
                )
            }
        }
    }

    fun onTabSelected() {
        updateModeToggleUi()
        updateLogLevelChips()
        updateAutoButton()
        benchHandler.removeCallbacks(benchRefreshRunnable)
        when (tabMode) {
            TabMode.TERM -> {
                lastBenchReportText = ""
                termScrollView?.postDelayed({ termScrollView?.fullScroll(View.FOCUS_DOWN) }, 30)
            }
            TabMode.BENCH -> {
                refreshBenchUi()
                maybeTriggerAutoBenchmark()
                benchHandler.postDelayed(benchRefreshRunnable, 5_000L)
            }
            TabMode.LOGS -> {
                lastBenchReportText = ""
                refreshDisplay()
                if (autoScrollEnabled) {
                    logsScrollView?.postDelayed({ logsScrollView?.fullScroll(View.FOCUS_DOWN) }, 30)
                }
            }
        }
    }

    fun onTabDeselected() {
        benchHandler.removeCallbacks(benchRefreshRunnable)
        lastBenchReportText = ""
    }

    fun onActivityStopped() {
        benchHandler.removeCallbacks(benchRefreshRunnable)
    }

    fun onActivityResumed() {
        if (tabMode == TabMode.BENCH) {
            benchHandler.removeCallbacks(benchRefreshRunnable)
            refreshBenchUi()
            benchHandler.postDelayed(benchRefreshRunnable, 5_000L)
        }
    }

    fun trimMemory() {
        benchHandler.removeCallbacks(benchRefreshRunnable)
        lastBenchReportText = ""
        if (tabMode != TabMode.BENCH) {
            lastBenchData = null
            benchContentLayout?.removeAllViews()
        }
    }

    fun onLiveLogAppend() {
        if (tabMode != TabMode.LOGS || logsOutputText == null) return
        val atBottom = isScrollAtBottom()
        refreshDisplay()
        if (autoScrollEnabled && atBottom) {
            logsScrollView?.post { logsScrollView?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    fun destroy() {
        benchHandler.removeCallbacks(benchRefreshRunnable)
        runCatching { com.fishbowl.app.core.AndroidCompat.destroyForcibly(activeShellProcess.get()) }
        termExecutor.shutdownNow()
    }

    // Retained as safe no-ops for FishbowlActivity compatibility.
    fun refreshServiceChips() {}
    fun updateServiceChipStyles() {}

    fun refreshDisplay() {
        if (tabMode != TabMode.LOGS) return
        val output = logsOutputText ?: return
        if (!JellyfinBootstrapper.isInitialized(activity)) {
            output.text = "Jellyfin runtime is not installed."
            output.setTextColor(UiStyle.COLOR_MUTED_TEXT)
            lastShownLineCount = 0
            logsStatusSubtitle?.text = "Not installed"
            return
        }

        val ssb = SpannableStringBuilder()
        var lineCount = 0
        val ctrl = controller
        if (ctrl != null) {
            val raw = if (showingDiskLog) ctrl.diskLogs else ctrl.getRecentLogs(180)
            if (!raw.isNullOrEmpty()) {
                val lines = raw.trimEnd('\n').split("\n")
                val start = maxOf(0, lines.size - 180)
                for (i in start until lines.size) {
                    if (appendLine(ssb, lines[i])) lineCount++
                }
            }
        }

        lastShownLineCount = lineCount
        if (ssb.isEmpty()) {
            output.gravity = Gravity.CENTER
            output.text = when {
                selectedLogLevel == "ALL" -> "Start Jellyfin to view live logs."
                else -> "No $selectedLogLevel entries in this session."
            }
            output.setTextColor(UiStyle.COLOR_MUTED_TEXT)
        } else {
            output.gravity = Gravity.TOP or Gravity.START
            output.text = ssb
        }

        refreshFooterOnly()

        if (autoScrollEnabled && ssb.isNotEmpty()) {
            logsScrollView?.postDelayed({
                val sv = logsScrollView ?: return@postDelayed
                val child = sv.getChildAt(0)
                if (child == null || (child.bottom - (sv.height + sv.scrollY)) <= UiStyle.dp(activity, 140)) {
                    sv.fullScroll(View.FOCUS_DOWN)
                }
            }, 40)
        }
    }

    private fun refreshFooterOnly() {
        val autoLabel = if (autoScrollEnabled) "ON" else "OFF"
        logsStatusSubtitle?.text = "$lastShownLineCount lines · $selectedLogLevel · Auto-scroll $autoLabel"
    }

    private fun appendLine(ssb: SpannableStringBuilder, rawLine: String?): Boolean {
        if (rawLine.isNullOrBlank()) return false
        var line = rawLine.trim()
        if (line.startsWith("[JELLYFIN]")) {
            val end = line.indexOf(']')
            if (end > 0) line = line.substring(end + 1).trim()
        }
        if (line.isEmpty()) return false

        val lower = line.lowercase(Locale.ROOT)
        val level = when {
            lower.contains("[err]") || lower.contains("[error]") || lower.contains("error:") ||
                lower.contains("fail") || lower.contains("exception") || lower.contains("[ftl]") ||
                lower.contains("fatal") -> "ERROR"
            lower.contains("[wrn]") || lower.contains("[warn]") || lower.contains("warning:") -> "WARNING"
            else -> "INFO"
        }
        if (selectedLogLevel != "ALL" && level != selectedLogLevel) return false

        var shortTime: String? = null
        val isoMatch = isoPrefixRegex.find(line)
        if (isoMatch != null) {
            shortTime = isoMatch.groupValues[1]
            line = line.removeRange(isoMatch.range).trim()
        } else {
            val dupMatch = duplicatePrefixRegex.find(line)
            if (dupMatch != null) {
                shortTime = dupMatch.value.trim().take(8)
                line = line.removeRange(dupMatch.range).trim()
            }
        }

        if (line.matches(Regex("""^\d{2}:\d{2}:\d{2}$"""))) return false

        line = bracketLevelThreadRegex.replace(line, "").trim()
        if (line.isEmpty() || line.matches(Regex("""^\d{2}:\d{2}:\d{2}$"""))) return false

        line = namespacePrefixRegex.replace(line, "$1: ")

        if (ssb.isNotEmpty()) ssb.append("\n")
        if (shortTime != null) {
            val tStart = ssb.length
            ssb.append(shortTime).append("  ")
            ssb.setSpan(ForegroundColorSpan(UiStyle.COLOR_MUTED_TEXT), tStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        val mStart = ssb.length
        ssb.append(line)
        val color = when (level) {
            "ERROR" -> UiStyle.toneColor(activity, 3)
            "WARNING" -> UiStyle.toneColor(activity, 2)
            else -> UiStyle.primaryText(activity)
        }
        ssb.setSpan(ForegroundColorSpan(color), mStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return true
    }

    private fun isScrollAtBottom(): Boolean {
        val scroll = logsScrollView ?: return true
        val child = scroll.getChildAt(0) ?: return true
        return (child.bottom - (scroll.height + scroll.scrollY)) <= UiStyle.dp(activity, 60)
    }
}
