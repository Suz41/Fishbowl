package com.fishbowl.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.fishbowl.app.JellyfinBootstrapper
import com.fishbowl.app.JellyfinController
import java.util.Locale

/**
 * Clean, minimalist version of Fishbowl's classic Tab 2 console log viewer.
 * Shows current session logs only (never loads old disk logs on launch), strips noisy
 * duplicate timestamps and verbose .NET namespaces, and uses uniform OLED controls
 * with sky-blue / amber / rose semantic colors (no green highlights).
 */
class LogsScreen(
    private val activity: Activity,
    private val controller: JellyfinController?
) {
    private var selectedLogLevel = "ALL"
    private var autoScrollEnabled = true
    private var showingDiskLog = false
    private var lastShownLineCount = 0

    private var logLevelChipsContainer: LinearLayout? = null
    private var autoBtn: Button? = null
    private var logsScrollView: ScrollView? = null
    private var logsOutputText: TextView? = null
    private var logsStatusSubtitle: TextView? = null

    private val duplicatePrefixRegex = Regex("""^\d{2}:\d{2}:\d{2}\s+(?:\[[^\]]+]\s+)?(?:\[\d{2}:\d{2}:\d{2}(?:\.\d+)?]\s+)?""")
    private val isoPrefixRegex = Regex("""^\[?\d{4}-\d{2}-\d{2}\s+(\d{2}:\d{2}:\d{2})(?:\.\d+)?(?:\s+[+-]\d{2}:\d{2})?]?\s*""")
    private val bracketLevelThreadRegex = Regex("""^\[(?:INF|WRN|ERR|DBG|FTL|VRB)]\s*(?:\[\d+])?\s*""", RegexOption.IGNORE_CASE)
    private val namespacePrefixRegex = Regex("""^(?:[A-Za-z0-9_]+\.)+([A-Za-z0-9_]+):\s*""")

    fun buildView(): View {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
            setPadding(UiStyle.dp(activity, 18), UiStyle.dp(activity, 12), UiStyle.dp(activity, 18), UiStyle.dp(activity, 8))
            clipToPadding = false
        }

        // Minimal title row (no tagline) with Copy & Clear on the right
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiStyle.dp(activity, 2), 0, 0, UiStyle.dp(activity, 12))

            addView(TextView(activity).apply {
                text = "JELLYFIN LOGS"
                textSize = 13.5f
                letterSpacing = 0.12f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            val btnCopy = Button(activity).apply {
                UiStyle.styleSecondaryButton(activity, this, "COPY")
                textSize = 9.5f
                setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
                setOnClickListener {
                    val content = logsOutputText?.text?.toString().orEmpty()
                    if (content.isNotBlank() && !content.startsWith("No ") && !content.startsWith("Start Jellyfin")) {
                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Fishbowl Logs", content))
                        Toast.makeText(activity, "Logs copied", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            addView(btnCopy, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)).apply {
                rightMargin = UiStyle.dp(activity, 6)
            })

            val btnClear = Button(activity).apply {
                UiStyle.styleDestructiveButton(activity, this, "CLEAR")
                textSize = 9.5f
                setPadding(UiStyle.dp(activity, 10), 0, UiStyle.dp(activity, 10), 0)
                setOnClickListener {
                    controller?.clearDisplayedLogs()
                    refreshDisplay()
                    Toast.makeText(activity, "Logs cleared", Toast.LENGTH_SHORT).show()
                }
            }
            addView(btnClear, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)))
        }
        layout.addView(header)

        // Clean filter bar: ALL / ERR / WRN / INF on left, AUTO toggle on right
        val controlsRow = LinearLayout(activity).apply {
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
        controlsRow.addView(logLevelChipsContainer)
        controlsRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1.0f))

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
        controlsRow.addView(autoBtn, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)))
        layout.addView(controlsRow)

        // Minimal bordered OLED log card with clean breathing room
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

        logsStatusSubtitle = TextView(activity).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(UiStyle.dp(activity, 4), UiStyle.dp(activity, 6), UiStyle.dp(activity, 4), 0)
        }
        layout.addView(logsStatusSubtitle)

        updateLogLevelChips()
        updateAutoButton()
        refreshDisplay()
        return layout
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
        updateLogLevelChips()
        updateAutoButton()
        refreshDisplay()
        if (autoScrollEnabled) {
            logsScrollView?.postDelayed({ logsScrollView?.fullScroll(View.FOCUS_DOWN) }, 30)
        }
    }

    fun onLiveLogAppend() {
        if (logsOutputText == null) return
        val atBottom = isScrollAtBottom()
        refreshDisplay()
        if (autoScrollEnabled && atBottom) {
            logsScrollView?.post { logsScrollView?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    // Retained as safe no-ops for FishbowlActivity compatibility.
    fun refreshServiceChips() {}
    fun updateServiceChipStyles() {}

    fun refreshDisplay() {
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
            val raw = if (showingDiskLog) ctrl.diskLogs else ctrl.logs
            if (!raw.isNullOrEmpty()) {
                val lines = raw.split("\n")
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

        // Detect severity before stripping level tags
        val lower = line.lowercase(Locale.ROOT)
        val level = when {
            lower.contains("[err]") || lower.contains("[error]") || lower.contains("error:") ||
                lower.contains("fail") || lower.contains("exception") || lower.contains("[ftl]") ||
                lower.contains("fatal") -> "ERROR"
            lower.contains("[wrn]") || lower.contains("[warn]") || lower.contains("warning:") -> "WARNING"
            else -> "INFO"
        }
        if (selectedLogLevel != "ALL" && level != selectedLogLevel) return false

        // Extract one clean HH:mm:ss timestamp if present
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

        // Skip bare standalone timestamps with no message payload
        if (line.matches(Regex("""^\d{2}:\d{2}:\d{2}$"""))) return false

        // Remove redundant bracketed level/thread noise
        line = bracketLevelThreadRegex.replace(line, "").trim()
        if (line.isEmpty() || line.matches(Regex("""^\d{2}:\d{2}:\d{2}$"""))) return false

        // Shorten verbose dot-separated C# class prefixes to just the component name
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
