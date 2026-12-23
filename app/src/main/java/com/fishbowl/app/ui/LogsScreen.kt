package com.fishbowl.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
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
import com.fishbowl.app.diagnostics.FishbowlTerminalEngine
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
    private var selectedLogLevel = "ALL"
    private var autoScrollEnabled = true
    private var terminalModeEnabled = false
    private var showingDiskLog = false
    private var lastShownLineCount = 0

    // Header / Logs Mode views
    private var headerTitleView: TextView? = null
    private var modeToggleBtn: Button? = null
    private var logLevelChipsContainer: LinearLayout? = null
    private var logsControlsRow: LinearLayout? = null
    private var autoBtn: Button? = null
    private var logsScrollView: ScrollView? = null
    private var logsOutputText: TextView? = null
    private var logsStatusSubtitle: TextView? = null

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
            val extra = if (terminalModeEnabled) (ime - nav).coerceAtLeast(0) else 0
            v.setPadding(
                UiStyle.dp(activity, 18),
                UiStyle.dp(activity, 12),
                UiStyle.dp(activity, 18),
                basePadBottom + extra
            )
            insets
        }

        // Minimal title row with TERM toggle, COPY & CLEAR on the right
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiStyle.dp(activity, 2), 0, 0, UiStyle.dp(activity, 12))

            headerTitleView = TextView(activity).apply {
                text = "JELLYFIN LOGS"
                textSize = 13.5f
                letterSpacing = 0.12f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(Color.WHITE)
            }
            addView(headerTitleView, LinearLayout.LayoutParams(0, -2, 1.0f))

            modeToggleBtn = Button(activity).apply {
                setOnClickListener { toggleTerminalMode() }
            }
            addView(modeToggleBtn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)).apply {
                rightMargin = UiStyle.dp(activity, 6)
            })

            val btnCopy = Button(activity).apply {
                UiStyle.styleSecondaryButton(activity, this, "COPY")
                textSize = 9.5f
                setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
                setOnClickListener { copyActiveOutput() }
            }
            addView(btnCopy, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)).apply {
                rightMargin = UiStyle.dp(activity, 6)
            })

            val btnClear = Button(activity).apply {
                UiStyle.styleDestructiveButton(activity, this, "CLEAR")
                textSize = 9.5f
                setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
                setOnClickListener { clearActiveOutput() }
            }
            addView(btnClear, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)))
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
            setTextColor(0xFFFDE68A.toInt())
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

    private fun toggleTerminalMode() {
        terminalModeEnabled = !terminalModeEnabled
        updateModeToggleUi()
        if (terminalModeEnabled) {
            if (!termInitialized) {
                termInitialized = true
                appendTerminalLine("Fishbowl Terminal · App sandbox (no root)", 0xFFFDE68A.toInt())
                appendTerminalLine("Type 'help' for built-in fixes (url, status, health, heal-db, port, sessions).", UiStyle.COLOR_SECONDARY_TEXT)
                appendTerminalLine("Secrets and tokens are automatically redacted from output.", UiStyle.COLOR_MUTED_TEXT)
                renderTerminal()
            }
            logsStatusSubtitle?.text = "Terminal ready · App sandbox · Secrets redacted"
            termScrollView?.post { termScrollView?.fullScroll(View.FOCUS_DOWN) }
        } else {
            hideKeyboard()
            refreshDisplay()
        }
    }

    private fun updateModeToggleUi() {
        headerTitleView?.text = if (terminalModeEnabled) "TERMINAL MODE" else "JELLYFIN LOGS"
        modeToggleBtn?.apply {
            text = if (terminalModeEnabled) "LOGS" else "TERM"
            UiStyle.styleToggleButton(activity, this, terminalModeEnabled)
            textSize = 9.5f
            setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
        }
        logsControlsRow?.visibility = if (terminalModeEnabled) View.GONE else View.VISIBLE
        logsScrollView?.visibility = if (terminalModeEnabled) View.GONE else View.VISIBLE
        terminalContainer?.visibility = if (terminalModeEnabled) View.VISIBLE else View.GONE
    }

    private fun copyActiveOutput() {
        val text = if (terminalModeEnabled) termBuffer.toString() else logsOutputText?.text?.toString().orEmpty()
        if (text.isNotBlank() && !text.startsWith("No ") && !text.startsWith("Start Jellyfin")) {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(if (terminalModeEnabled) "Fishbowl Terminal" else "Fishbowl Logs", text))
            Toast.makeText(activity, if (terminalModeEnabled) "Terminal output copied" else "Logs copied", Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearActiveOutput() {
        if (terminalModeEnabled) {
            termBuffer.clear()
            renderTerminal()
            Toast.makeText(activity, "Terminal cleared", Toast.LENGTH_SHORT).show()
        } else {
            controller?.clearDisplayedLogs()
            refreshDisplay()
            Toast.makeText(activity, "Logs cleared", Toast.LENGTH_SHORT).show()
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
                    appendTerminalLine(res.output, if (res.isError) 0xFFFCA5A5.toInt() else 0xFFE4E4E7.toInt())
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
        runCatching { activeShellProcess.get()?.destroyForcibly() }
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
        if (terminalModeEnabled) {
            termScrollView?.postDelayed({ termScrollView?.fullScroll(View.FOCUS_DOWN) }, 30)
        } else {
            refreshDisplay()
            if (autoScrollEnabled) {
                logsScrollView?.postDelayed({ logsScrollView?.fullScroll(View.FOCUS_DOWN) }, 30)
            }
        }
    }

    fun onLiveLogAppend() {
        if (terminalModeEnabled || logsOutputText == null) return
        val atBottom = isScrollAtBottom()
        refreshDisplay()
        if (autoScrollEnabled && atBottom) {
            logsScrollView?.post { logsScrollView?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    fun destroy() {
        runCatching { activeShellProcess.get()?.destroyForcibly() }
        termExecutor.shutdownNow()
    }

    // Retained as safe no-ops for FishbowlActivity compatibility.
    fun refreshServiceChips() {}
    fun updateServiceChipStyles() {}

    fun refreshDisplay() {
        if (terminalModeEnabled) return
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
            "ERROR" -> 0xFFFCA5A5.toInt()
            "WARNING" -> 0xFFFDE68A.toInt()
            else -> 0xFFE4E4E7.toInt()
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
