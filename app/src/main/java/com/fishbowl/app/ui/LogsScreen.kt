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
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.fishbowl.app.JellyfinBootstrapper
import com.fishbowl.app.JellyfinController
import java.util.Locale

/**
 * Modular Kotlin UI screen for Tab 2 (Jellyfin Server Logs Console).
 */
class LogsScreen(
    private val activity: Activity,
    private val controller: JellyfinController?
) {
    private var selectedLogService = "ALL"
    private var selectedLogLevel = "ALL"
    private var autoScrollEnabled = true
    private var showingDiskLog = true

    private var logServiceChipsContainer: LinearLayout? = null
    private var logLevelChipsContainer: LinearLayout? = null
    private var logsScrollView: ScrollView? = null
    private var logsOutputText: TextView? = null
    private var logsStatusSubtitle: TextView? = null

    fun buildView(): View {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
            setPadding(UiStyle.dp(activity, 16), UiStyle.dp(activity, 10), UiStyle.dp(activity, 16), UiStyle.dp(activity, 8))
            clipToPadding = false
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 10))
            addView(TextView(activity).apply {
                text = "JELLYFIN LOGS"
                textSize = 13f
                letterSpacing = 0.12f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(Color.WHITE)
            })
            addView(TextView(activity).apply {
                text = "Live server log stream"
                textSize = 10.5f
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                setPadding(0, UiStyle.dp(activity, 2), 0, 0)
            })
        }
        layout.addView(headerRow)

        val hScrollServices = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = UiStyle.dp(activity, 8)
            }
        }
        logServiceChipsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        refreshServiceChips()
        hScrollServices.addView(logServiceChipsContainer)
        layout.addView(hScrollServices)

        val controlsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiStyle.dp(activity, 8))
        }

        logLevelChipsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for (lvl in arrayOf("ALL", "ERR", "WRN", "INF")) {
            val chip = Button(activity).apply {
                text = lvl
                textSize = 9.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                isAllCaps = true
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                setPadding(UiStyle.dp(activity, 7), UiStyle.dp(activity, 4), UiStyle.dp(activity, 7), UiStyle.dp(activity, 4))
                stateListAnimator = null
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
            logLevelChipsContainer?.addView(chip, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 26)).apply {
                rightMargin = UiStyle.dp(activity, 4)
            })
        }
        controlsRow.addView(logLevelChipsContainer)
        controlsRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1.0f))

        val btnToggleAutoScroll = UiStyle.createActionButton(
            activity,
            if (autoScrollEnabled) "AUTO: ON" else "AUTO: OFF",
            if (autoScrollEnabled) Color.argb(35, 16, 185, 129) else UiStyle.COLOR_SURFACE_ELEVATED,
            if (autoScrollEnabled) UiStyle.COLOR_SUCCESS else UiStyle.COLOR_SECONDARY_TEXT
        ).apply {
            textSize = 9f
            setPadding(UiStyle.dp(activity, 6), UiStyle.dp(activity, 2), UiStyle.dp(activity, 6), UiStyle.dp(activity, 2))
            setOnClickListener {
                autoScrollEnabled = !autoScrollEnabled
                text = if (autoScrollEnabled) "AUTO: ON" else "AUTO: OFF"
                setTextColor(if (autoScrollEnabled) UiStyle.COLOR_SUCCESS else UiStyle.COLOR_SECONDARY_TEXT)
                background = UiStyle.borderedRoundedDrawable(
                    if (autoScrollEnabled) Color.argb(35, 16, 185, 129) else UiStyle.COLOR_SURFACE_ELEVATED,
                    if (autoScrollEnabled) UiStyle.COLOR_SUCCESS else UiStyle.borderColor(),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 8)
                )
                if (autoScrollEnabled) {
                    logsScrollView?.post { logsScrollView?.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
        controlsRow.addView(btnToggleAutoScroll, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 26)).apply {
            rightMargin = UiStyle.dp(activity, 4)
        })

        val btnCopy = UiStyle.createActionButton(activity, "COPY", UiStyle.COLOR_SURFACE_ELEVATED, UiStyle.COLOR_PRIMARY_TEXT).apply {
            textSize = 9f
            setPadding(UiStyle.dp(activity, 6), UiStyle.dp(activity, 2), UiStyle.dp(activity, 6), UiStyle.dp(activity, 2))
            setOnClickListener {
                val content = logsOutputText?.text?.toString().orEmpty()
                if (content.isNotEmpty()) {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Fishbowl Console Logs", content))
                    Toast.makeText(activity, "Logs copied ($selectedLogService)", Toast.LENGTH_SHORT).show()
                }
            }
        }
        controlsRow.addView(btnCopy, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 26)).apply {
            rightMargin = UiStyle.dp(activity, 4)
        })

        val btnClear = UiStyle.createActionButton(activity, "CLEAR", UiStyle.COLOR_SURFACE_ELEVATED, 0xFFEF4444.toInt()).apply {
            textSize = 9f
            setPadding(UiStyle.dp(activity, 6), UiStyle.dp(activity, 2), UiStyle.dp(activity, 6), UiStyle.dp(activity, 2))
            setOnClickListener {
                controller?.clearDisplayedLogs()
                logsOutputText?.text = "--- No logs recorded for [$selectedLogService] ---"
                refreshDisplay()
                Toast.makeText(activity, "Cleared $selectedLogService logs", Toast.LENGTH_SHORT).show()
            }
        }
        controlsRow.addView(btnClear, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 26)))
        layout.addView(controlsRow)

        logsScrollView = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            background = UiStyle.borderedRoundedDrawable(
                0xFF090C10.toInt(),
                0xFF1B222C.toInt(),
                UiStyle.dp(activity, 1),
                UiStyle.dp(activity, 10)
            )
        }

        logsOutputText = TextView(activity).apply {
            setTextColor(0xFFD4D4D8.toInt())
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(UiStyle.dp(activity, 2).toFloat(), 1.15f)
            setPadding(UiStyle.dp(activity, 12), UiStyle.dp(activity, 10), UiStyle.dp(activity, 12), UiStyle.dp(activity, 10))
            setTextIsSelectable(true)
        }
        logsScrollView?.addView(logsOutputText)
        layout.addView(logsScrollView, LinearLayout.LayoutParams(-1, 0, 1.0f))

        logsStatusSubtitle = TextView(activity).apply {
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(UiStyle.dp(activity, 4), UiStyle.dp(activity, 6), UiStyle.dp(activity, 4), 0)
        }
        layout.addView(logsStatusSubtitle)

        refreshServiceChips()
        updateLogLevelChips()
        refreshDisplay()
        return layout
    }

    fun onTabSelected() {
        refreshServiceChips()
        updateLogLevelChips()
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

    fun refreshServiceChips() {
        val container = logServiceChipsContainer ?: return
        container.removeAllViews()

        val services = mutableListOf("ALL")
        if (JellyfinBootstrapper.isInitialized(activity)) {
            services.add("JELLYFIN")
        }
        if (services.none { it.equals(selectedLogService, ignoreCase = true) }) {
            selectedLogService = "ALL"
        }

        for (svcName in services) {
            val chip = Button(activity).apply {
                text = svcName
                textSize = 10f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                isAllCaps = true
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                setPadding(UiStyle.dp(activity, 10), UiStyle.dp(activity, 5), UiStyle.dp(activity, 10), UiStyle.dp(activity, 5))
                stateListAnimator = null
                setOnClickListener {
                    selectedLogService = svcName
                    updateServiceChipStyles()
                    refreshDisplay()
                }
            }
            container.addView(chip, LinearLayout.LayoutParams(-2, UiStyle.dp(activity, 28)).apply {
                rightMargin = UiStyle.dp(activity, 6)
            })
        }
        updateServiceChipStyles()
    }

    fun updateServiceChipStyles() {
        val container = logServiceChipsContainer ?: return
        val isRunning = controller?.state == JellyfinController.State.RUNNING
        for (i in 0 until container.childCount) {
            val chip = container.getChildAt(i) as? Button ?: continue
            val text = chip.text.toString()
            val isSel = text.equals(selectedLogService, ignoreCase = true)
            val svcRunning = "ALL".equals(text, ignoreCase = true) || isRunning
            val brandColor = if ("ALL".equals(text, ignoreCase = true)) Color.WHITE else 0xFF8B5CF6.toInt()

            if (isSel) {
                val fill = if (svcRunning && !"ALL".equals(text, ignoreCase = true)) brandColor else Color.WHITE
                chip.background = UiStyle.borderedRoundedDrawable(fill, fill, UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
                chip.setTextColor(Color.BLACK)
            } else {
                val stroke = if (svcRunning && !"ALL".equals(text, ignoreCase = true)) brandColor else Color.argb(20, 255, 255, 255)
                chip.background = UiStyle.borderedRoundedDrawable(Color.BLACK, stroke, UiStyle.dp(activity, 1), UiStyle.dp(activity, 8))
                chip.setTextColor(if (svcRunning && !"ALL".equals(text, ignoreCase = true)) brandColor else UiStyle.COLOR_MUTED_TEXT)
            }
        }
    }

    fun refreshDisplay() {
        val output = logsOutputText ?: return
        val ssb = SpannableStringBuilder()
        var lineCount = 0

        if ("ALL".equals(selectedLogService, ignoreCase = true)) {
            if (controller != null && JellyfinBootstrapper.isInitialized(activity)) {
                var jfLogs = if (showingDiskLog) controller.diskLogs else controller.logs
                if (showingDiskLog && jfLogs.isNullOrEmpty()) jfLogs = controller.logs
                if (!jfLogs.isNullOrEmpty()) {
                    val lines = jfLogs.split("\n")
                    val start = maxOf(0, lines.size - 120)
                    for (i in start until lines.size) {
                        appendColorizedLine(ssb, lines[i], "JELLYFIN")
                        lineCount++
                    }
                }
            }
        } else if ("JELLYFIN".equals(selectedLogService, ignoreCase = true)) {
            if (!JellyfinBootstrapper.isInitialized(activity)) {
                output.text = "--- Jellyfin server runtime is not installed ---"
                output.setTextColor(UiStyle.COLOR_MUTED_TEXT)
                logsStatusSubtitle?.text = "[JELLYFIN] - Not installed"
                return
            }
            if (controller != null) {
                var raw = if (showingDiskLog) controller.diskLogs else controller.logs
                if (showingDiskLog && raw.isNullOrEmpty()) raw = controller.logs
                if (!raw.isNullOrEmpty()) {
                    val lines = raw.split("\n")
                    val start = maxOf(0, lines.size - 250)
                    for (i in start until lines.size) {
                        appendColorizedLine(ssb, lines[i], "JELLYFIN")
                        lineCount++
                    }
                }
                if (lineCount == 0 && controller.preservedErrorCount > 0) {
                    val errs = controller.preservedErrorLogs
                    if (!errs.isNullOrEmpty()) {
                        for (l in errs.split("\n")) {
                            appendColorizedLine(ssb, l, "JELLYFIN")
                            lineCount++
                        }
                    }
                }
            }
        } else {
            output.text = "--- Logs unavailable for [$selectedLogService] ---"
            output.setTextColor(UiStyle.COLOR_MUTED_TEXT)
            logsStatusSubtitle?.text = "[$selectedLogService] - Unavailable"
            return
        }

        if (ssb.isEmpty()) {
            output.text = "--- No logs recorded for [$selectedLogService] with filter [$selectedLogLevel] ---"
            output.setTextColor(UiStyle.COLOR_MUTED_TEXT)
        } else {
            output.text = ssb
        }

        logsStatusSubtitle?.text = "[$selectedLogService] - $lineCount lines ($selectedLogLevel) - Auto-scroll: ${if (autoScrollEnabled) "ON" else "OFF"}"

        if (autoScrollEnabled) {
            logsScrollView?.postDelayed({
                val sv = logsScrollView ?: return@postDelayed
                val child = sv.getChildAt(0)
                if (child == null || (child.bottom - (sv.height + sv.scrollY)) <= UiStyle.dp(activity, 140)) {
                    sv.fullScroll(View.FOCUS_DOWN)
                }
            }, 40)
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

            val chipColor = when (text) {
                "ERR" -> UiStyle.COLOR_DANGER
                "WRN" -> UiStyle.COLOR_WARNING
                "INF" -> UiStyle.COLOR_SUCCESS
                else -> Color.WHITE
            }
            if (isSel) {
                chip.background = UiStyle.borderedRoundedDrawable(
                    Color.argb(35, Color.red(chipColor), Color.green(chipColor), Color.blue(chipColor)),
                    chipColor,
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 6)
                )
                chip.setTextColor(chipColor)
            } else {
                chip.background = UiStyle.borderedRoundedDrawable(
                    Color.BLACK,
                    Color.argb(20, 255, 255, 255),
                    UiStyle.dp(activity, 1),
                    UiStyle.dp(activity, 6)
                )
                chip.setTextColor(UiStyle.COLOR_MUTED_TEXT)
            }
        }
    }

    private fun appendColorizedLine(ssb: SpannableStringBuilder, rawLine: String?, defaultTag: String) {
        if (rawLine.isNullOrBlank()) return
        var line = rawLine.trim()
        var serviceTag = defaultTag
        if (line.startsWith("[JELLYFIN]")) {
            val endTag = line.indexOf(']')
            if (endTag > 0) {
                serviceTag = line.substring(1, endTag).uppercase(Locale.ROOT)
                line = line.substring(endTag + 1).trim()
            }
        }

        val lower = line.lowercase(Locale.ROOT)
        val levelBadge = when {
            lower.contains("[err]") || lower.contains("[error]") || lower.contains("error:") ||
                lower.contains("fail") || lower.contains("exception") || lower.contains("[ftl]") ||
                lower.contains("fatal") -> "ERR"
            lower.contains("[wrn]") || lower.contains("[warn]") || lower.contains("warning:") -> "WRN"
            lower.contains("[dbg]") || lower.contains("[debug]") -> "DBG"
            else -> "INF"
        }

        if ("ERROR" == selectedLogLevel && levelBadge != "ERR") return
        if ("WARNING" == selectedLogLevel && levelBadge != "WRN" && levelBadge != "ERR") return
        if ("INFO" == selectedLogLevel && levelBadge != "INF") return

        val serviceColor = if ("ALL".equals(serviceTag, ignoreCase = true)) Color.WHITE else 0xFF8B5CF6.toInt()
        val tagStart = ssb.length
        ssb.append("[").append(serviceTag).append("] ")
        val tagEnd = ssb.length
        ssb.setSpan(ForegroundColorSpan(serviceColor), tagStart, tagEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ssb.setSpan(StyleSpan(Typeface.BOLD), tagStart, tagEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        val cleanLine = line
            .replace("Microsoft.Hosting.Lifetime: ", "")
            .replace("Jellyfin.Server.Implementations.ApplicationHost: ", "App: ")
            .replace("Emby.Server.Implementations.HttpServer.HttpListenerHost: ", "Http: ")
            .replace("Emby.Server.Implementations.IO.LibraryMonitor: ", "Library: ")
            .replace("Emby.Server.Implementations.ScheduledTasks.TaskManager: ", "Task: ")

        val lineStart = ssb.length
        ssb.append(cleanLine).append("\n")
        val lineEnd = ssb.length

        val msgColor = when (levelBadge) {
            "ERR" -> 0xFFFCA5A5.toInt()
            "WRN" -> 0xFFFDE68A.toInt()
            else -> 0xFFD4D4D8.toInt()
        }
        ssb.setSpan(ForegroundColorSpan(msgColor), lineStart, lineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun isScrollAtBottom(): Boolean {
        val scroll = logsScrollView ?: return true
        val child = scroll.getChildAt(0) ?: return true
        return (child.bottom - (scroll.height + scroll.scrollY)) <= UiStyle.dp(activity, 60)
    }
}
