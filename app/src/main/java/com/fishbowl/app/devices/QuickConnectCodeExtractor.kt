package com.fishbowl.app.devices

import kotlin.math.abs

/**
 * Pure Kotlin OCR extraction and multi-frame consensus filter for Jellyfin 6-digit
 * Quick Connect codes displayed on TVs and monitors.
 *
 * Designed for high accuracy without false triggers from clocks, ports, IPs, URLs,
 * or stray UI text outside the centered scanning frame.
 */
object QuickConnectCodeExtractor {

    private const val ROI_LEFT = 0.06f
    private const val ROI_RIGHT = 0.94f
    private const val ROI_TOP = 0.22f
    private const val ROI_BOTTOM = 0.78f
    private const val AUTO_ZOOM_HARD_CAP = 5.0f

    private val anchorTextRegex = Regex(
        """\b(quick\s*connect|jellyfin|authorize|sign\s*in|enter\s*(the\s*)?code)\b""",
        RegexOption.IGNORE_CASE
    )

    data class VisibleBounds(
        val leftFrac: Float,
        val rightFrac: Float,
        val topFrac: Float,
        val bottomFrac: Float,
        val visibleWidthPx: Float,
        val visibleHeightPx: Float
    ) {
        val roiTopFrac: Float get() = topFrac + (bottomFrac - topFrac) * 0.12f
        val roiBottomFrac: Float get() = bottomFrac - (bottomFrac - topFrac) * 0.12f
        val roiLeftFrac: Float get() = leftFrac + (rightFrac - leftFrac) * 0.06f
        val roiRightFrac: Float get() = rightFrac - (rightFrac - leftFrac) * 0.06f
    }

    enum class ZoomHintKind {
        QR,
        CODE,
        DIGIT_HINT,
        ANCHOR_TEXT
    }

    data class ZoomHint(
        val kind: ZoomHintKind,
        val heightRatioInView: Float
    )

    /**
     * Computes the exact portion of the CameraX `ImageProxy` visible inside a `FILL_CENTER`
     * `PreviewView` so ROI filtering and auto-zoom scale match what the user actually sees.
     */
    @JvmStatic
    fun computeVisibleBounds(
        viewWidth: Int,
        viewHeight: Int,
        frameWidth: Int,
        frameHeight: Int
    ): VisibleBounds {
        if (frameWidth <= 0 || frameHeight <= 0) {
            return VisibleBounds(0f, 1f, ROI_TOP, ROI_BOTTOM, 1f, 1f)
        }
        if (viewWidth <= 0 || viewHeight <= 0) {
            return VisibleBounds(
                ROI_LEFT,
                ROI_RIGHT,
                ROI_TOP,
                ROI_BOTTOM,
                frameWidth * (ROI_RIGHT - ROI_LEFT),
                frameHeight * (ROI_BOTTOM - ROI_TOP)
            )
        }
        val scale = maxOf(viewWidth.toFloat() / frameWidth.toFloat(), viewHeight.toFloat() / frameHeight.toFloat())
        val shownW = (viewWidth.toFloat() / scale).coerceIn(1f, frameWidth.toFloat())
        val shownH = (viewHeight.toFloat() / scale).coerceIn(1f, frameHeight.toFloat())
        val wFrac = (shownW / frameWidth.toFloat()).coerceIn(0.15f, 1f)
        val hFrac = (shownH / frameHeight.toFloat()).coerceIn(0.15f, 1f)
        val left = ((1f - wFrac) * 0.5f).coerceIn(0f, 0.425f)
        val top = ((1f - hFrac) * 0.5f).coerceIn(0f, 0.425f)
        return VisibleBounds(left, left + wFrac, top, top + hFrac, shownW, shownH)
    }

    /**
     * Computes a crisp proportional auto-zoom target from a box height ratio measured relative
     * to the **visible viewfinder height** (`0..1`), not the uncropped portrait sensor height.
     */
    @JvmStatic
    fun computeProportionalZoomTarget(
        currentZoom: Float,
        heightRatioInView: Float,
        minZoom: Float,
        maxZoom: Float,
        isQr: Boolean
    ): Float? {
        val safeMin = minZoom.coerceAtLeast(1.0f)
        val safeMax = maxZoom.coerceAtLeast(safeMin).coerceAtMost(AUTO_ZOOM_HARD_CAP)
        val clampedCur = currentZoom.coerceIn(safeMin, safeMax)
        if (heightRatioInView <= 0.005f) return null

        val minSweet = if (isQr) 0.32f else 0.16f
        val maxSweet = if (isQr) 0.72f else 0.42f
        val desired = if (isQr) 0.52f else 0.25f

        if (heightRatioInView in minSweet..maxSweet) return null

        val rawTarget = if (heightRatioInView < minSweet) {
            if (clampedCur >= safeMax - 0.05f) return null
            val ratio = (desired / heightRatioInView).coerceIn(1.2f, 2.8f)
            val proposed = clampedCur * ratio
            minOf(proposed, clampedCur + 1.8f, safeMax)
        } else {
            if (clampedCur <= safeMin + 0.05f) return null
            val ratio = (desired / heightRatioInView).coerceIn(0.45f, 0.85f)
            val proposed = clampedCur * ratio
            maxOf(proposed, clampedCur - 1.2f, safeMin)
        }
        return if (abs(rawTarget - clampedCur) >= 0.15f) rawTarget else null
    }

    /**
     * Finds the best visual hint for auto-zoom inside the visible viewfinder band:
     * digit fragments (`>= 2` digits, ignoring clocks/IPs/URLs) first, then Quick Connect
     * anchor text ("Quick Connect", "Enter code", "Sign in", "Jellyfin", "Authorize").
     */
    @JvmStatic
    fun findAutoZoomHint(
        lines: List<OcrLine>,
        frameWidth: Int,
        frameHeight: Int,
        bounds: VisibleBounds
    ): ZoomHint? {
        if (lines.isEmpty() || frameWidth <= 0 || frameHeight <= 0 || bounds.visibleHeightPx <= 0f) return null
        val visibleLines = lines.filter { line ->
            val nx = line.box.centerX / frameWidth.toFloat()
            val ny = line.box.centerY / frameHeight.toFloat()
            nx in bounds.roiLeftFrac..bounds.roiRightFrac && ny in bounds.roiTopFrac..bounds.roiBottomFrac
        }
        if (visibleLines.isEmpty()) return null

        val digitLine = visibleLines.filter { line ->
            val text = line.text.trim()
            val digits = text.count { it.isDigit() }
            digits >= 2 && !text.contains("://") && !clockRegex.containsMatchIn(text) &&
                !ipv4Regex.containsMatchIn(text)
        }.maxByOrNull { it.box.height }
        if (digitLine != null) {
            return ZoomHint(
                ZoomHintKind.DIGIT_HINT,
                (digitLine.box.height / bounds.visibleHeightPx).coerceIn(0.01f, 1.0f)
            )
        }

        val anchorLine = visibleLines.firstOrNull { line ->
            anchorTextRegex.containsMatchIn(line.text)
        }
        if (anchorLine != null) {
            return ZoomHint(
                ZoomHintKind.ANCHOR_TEXT,
                (anchorLine.box.height / bounds.visibleHeightPx).coerceIn(0.01f, 1.0f)
            )
        }
        return null
    }

    /**
     * Returns the next zoom level for idle hunting when a distant TV screen is too small for
     * initial OCR/QR detection at 1.0X. Cycles cleanly across `1.0X -> 2.0X -> 3.0X -> 4.0X`.
     */
    @JvmStatic
    fun nextHuntZoomRatio(currentZoom: Float, minZoom: Float, maxZoom: Float): Float {
        val safeMin = minZoom.coerceAtLeast(1.0f)
        val safeMax = maxZoom.coerceAtLeast(safeMin).coerceAtMost(AUTO_ZOOM_HARD_CAP)
        val stops = listOf(safeMin, 2.0f, 3.0f, 4.0f)
            .map { it.coerceIn(safeMin, safeMax) }
            .distinct()
            .sorted()
        if (stops.size <= 1) return safeMin
        val next = stops.firstOrNull { it > currentZoom + 0.2f }
        return next ?: safeMin
    }

    data class Box(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
        val height: Float get() = (bottom - top).coerceAtLeast(1f)
    }

    data class OcrLine(
        val text: String,
        val box: Box
    )

    data class Candidate @JvmOverloads constructor(
        val code: String,
        val exactDigits: Boolean,
        val score: Float,
        val heightRatio: Float = 0.15f
    )

    private val exactSixDigitRegex = Regex("""(?<!\d)(\d{6})(?!\d)""")
    private val spacedSixDigitRegex = Regex("""(?<!\d)(\d[\s\-]*\d[\s\-]*\d[\s\-]*\d[\s\-]*\d[\s\-]*\d)(?!\d)""")
    private val sixCharTokenRegex = Regex("""(?<![A-Za-z0-9])([A-Za-z0-9|]{6})(?![A-Za-z0-9])""")
    private val clockRegex = Regex("""\b\d{1,2}:\d{2}\b""")
    private val ipv4Regex = Regex("""\b\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b""")
    private val qrCodeParamRegex = Regex("""(?:[?&]code=)([^&#\s]+)""", RegexOption.IGNORE_CASE)
    private val qrJsonCodeRegex = Regex(""""code"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
    private val qrSchemeRegex = Regex("""^(?:quickconnect|jellyfin):(?:/*)([A-Za-z0-9\s\-]+)$""", RegexOption.IGNORE_CASE)

    /**
     * Extracts and validates a Jellyfin Quick Connect code from a scanned QR payload.
     * Supports raw codes (e.g. "754588", "754 588"), query-parameter URLs containing `?code=`,
     * JSON payloads containing `"code"`, and `quickconnect:`/`jellyfin:` URIs.
     * Returns null for unsupported/unrelated QR payloads (never opens URLs).
     */
    @JvmStatic
    fun extractCodeFromQr(rawValue: String?): String? {
        val trimmed = rawValue?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        // 1. JSON payload containing "code"
        qrJsonCodeRegex.find(trimmed)?.groupValues?.getOrNull(1)?.let { valStr ->
            val v = com.fishbowl.app.jellyfin.QuickConnectHelper.validateCode(valStr)
            if (v.valid) return v.normalizedCode
        }

        // 2. URL or URI containing ?code=... or &code=...
        qrCodeParamRegex.find(trimmed)?.groupValues?.getOrNull(1)?.let { encoded ->
            val decoded = runCatching {
                java.net.URLDecoder.decode(encoded, "UTF-8")
            }.getOrDefault(encoded)
            val v = com.fishbowl.app.jellyfin.QuickConnectHelper.validateCode(decoded)
            if (v.valid) return v.normalizedCode
        }

        // 3. quickconnect:<code> or jellyfin:<code>
        qrSchemeRegex.find(trimmed)?.groupValues?.getOrNull(1)?.let { rawCode ->
            val v = com.fishbowl.app.jellyfin.QuickConnectHelper.validateCode(rawCode)
            if (v.valid) return v.normalizedCode
        }

        // 4. Plain numeric/alphanumeric Quick Connect code (reject arbitrary URLs/paths/text)
        if (trimmed.contains("://") || trimmed.contains('/') || trimmed.contains('?')) {
            return null
        }
        val compact = com.fishbowl.app.jellyfin.QuickConnectHelper.normalizeCode(trimmed)
        return if (compact.length in 4..12 && compact.all { it.isLetterOrDigit() } && compact.any { it.isDigit() }) {
            compact
        } else {
            null
        }
    }

    /**
     * Picks the best target text box height ratio for auto-zoom when a candidate code
     * or centered digit-heavy line is visible in the ROI. Returns null if no change is needed.
     */
    @JvmStatic
    fun computeAutoZoomTarget(
        currentZoom: Float,
        boxHeightRatio: Float,
        minZoom: Float,
        maxZoom: Float
    ): Float? {
        val safeMin = minZoom.coerceAtLeast(1.0f)
        val safeMax = maxZoom.coerceAtLeast(safeMin).coerceAtMost(3.5f)
        val clampedCur = currentZoom.coerceIn(safeMin, safeMax)

        // Too small / far away on TV -> step zoom in gently toward sweet spot (0.09 - 0.34 height).
        if (boxHeightRatio in 0.005f..0.085f && clampedCur < safeMax - 0.05f) {
            val step = if (boxHeightRatio < 0.045f) 0.55f else 0.35f
            return (clampedCur + step).coerceAtMost(safeMax)
        }
        // Too large / close to clipping the edges -> step zoom out gently.
        if (boxHeightRatio > 0.38f && clampedCur > safeMin + 0.05f) {
            return (clampedCur - 0.35f).coerceAtLeast(safeMin)
        }
        return null
    }

    /**
     * Finds the tallest digit-containing line inside the center scan ROI so auto-zoom can
     * zoom in toward a small distant TV code even before all 6 digits are crisply readable.
     */
    @JvmStatic
    fun findBestDigitHintHeightRatio(
        lines: List<OcrLine>,
        frameWidth: Int,
        frameHeight: Int
    ): Float? {
        if (lines.isEmpty() || frameWidth <= 0 || frameHeight <= 0) return null
        return lines.filter { line ->
            val nx = line.box.centerX / frameWidth.toFloat()
            val ny = line.box.centerY / frameHeight.toFloat()
            val text = line.text.trim()
            val digits = text.count { it.isDigit() }
            nx in ROI_LEFT..ROI_RIGHT && ny in ROI_TOP..ROI_BOTTOM &&
                digits >= 3 && !text.contains("://") && !clockRegex.containsMatchIn(text) &&
                !ipv4Regex.containsMatchIn(text)
        }.maxOfOrNull { it.box.height / frameHeight.toFloat() }
    }

    /**
     * Picks the strongest 6-digit Quick Connect candidate inside the centered ROI box.
     * Joins horizontally aligned short digit fragments (e.g. "754" + "588") when ML Kit
     * splits a spaced TV code across two sibling lines.
     */
    @JvmStatic
    @JvmOverloads
    fun extractBestCandidate(
        lines: List<OcrLine>,
        frameWidth: Int,
        frameHeight: Int,
        roiLeft: Float = ROI_LEFT,
        roiRight: Float = ROI_RIGHT,
        roiTop: Float = ROI_TOP,
        roiBottom: Float = ROI_BOTTOM,
        heightDenominatorPx: Float = frameHeight.toFloat()
    ): Candidate? {
        if (lines.isEmpty() || frameWidth <= 0 || frameHeight <= 0) return null

        val denom = if (heightDenominatorPx > 0f) heightDenominatorPx else frameHeight.toFloat()
        val roiLines = lines.filter { line ->
            val nx = line.box.centerX / frameWidth.toFloat()
            val ny = line.box.centerY / frameHeight.toFloat()
            nx in roiLeft..roiRight && ny in roiTop..roiBottom
        }
        if (roiLines.isEmpty()) return null

        val bestCandidates = ArrayList<Candidate>()

        for (line in roiLines) {
            extractFromText(line.text, line.box, frameWidth, frameHeight, denom)?.let {
                bestCandidates.add(it)
            }
        }

        // Also check pairs of horizontally adjacent 2-4 digit chunks on the same row.
        val shortDigitLines = roiLines.filter { line ->
            val cleaned = line.text.trim().filter { !it.isWhitespace() && it != '-' }
            cleaned.length in 2..4 && cleaned.all { it.isDigit() }
        }.sortedBy { it.box.left }

        for (i in shortDigitLines.indices) {
            val a = shortDigitLines[i]
            val aDigits = a.text.filter { it.isDigit() }
            for (j in i + 1 until shortDigitLines.size) {
                val b = shortDigitLines[j]
                val bDigits = b.text.filter { it.isDigit() }
                if (aDigits.length + bDigits.length != 6) continue
                val sameRow = abs(a.box.centerY - b.box.centerY) <= maxOf(a.box.height, b.box.height) * 0.7f
                val gapOk = (b.box.left - a.box.right) <= maxOf(a.box.height, b.box.height) * 3.5f
                if (sameRow && gapOk) {
                    val combinedBox = Box(
                        left = minOf(a.box.left, b.box.left),
                        top = minOf(a.box.top, b.box.top),
                        right = maxOf(a.box.right, b.box.right),
                        bottom = maxOf(a.box.bottom, b.box.bottom)
                    )
                    bestCandidates.add(
                        Candidate(
                            code = aDigits + bDigits,
                            exactDigits = true,
                            score = computeScore(100f, combinedBox, frameWidth, frameHeight),
                            heightRatio = combinedBox.height / denom
                        )
                    )
                }
            }
        }

        return bestCandidates.maxByOrNull { it.score }
    }

    private fun extractFromText(
        rawText: String,
        box: Box,
        frameWidth: Int,
        frameHeight: Int,
        heightDenominatorPx: Float
    ): Candidate? {
        val text = rawText.trim()
        if (text.isEmpty()) return null
        if (text.contains("://") || clockRegex.containsMatchIn(text) || ipv4Regex.containsMatchIn(text)) {
            return null
        }

        val heightRatio = box.height / heightDenominatorPx

        // Priority 1: contiguous 6 digits.
        exactSixDigitRegex.findAll(text).firstOrNull()?.let { m ->
            val code = m.groupValues[1]
            return Candidate(code, true, computeScore(100f, box, frameWidth, frameHeight), heightRatio)
        }

        // Priority 2: spaced/hyphenated 6 digits (e.g. "754 588" or "754-588").
        spacedSixDigitRegex.findAll(text).forEach { m ->
            val digits = m.groupValues[1].filter { it.isDigit() }
            if (digits.length == 6) {
                return Candidate(digits, true, computeScore(96f, box, frameWidth, frameHeight), heightRatio)
            }
        }

        // Priority 3: OCR lookalike rescue ONLY when at least 4 of 6 characters are real digits
        // (handles glare turning 0->O, 1->I/l, 5->S, 8->B on TV panels).
        val compactCandidates = ArrayList<String>()
        sixCharTokenRegex.findAll(text).forEach { compactCandidates.add(it.groupValues[1]) }
        val parts = text.split(Regex("""[\s\-]+""")).filter { it.isNotEmpty() }
        if (parts.size == 2 && parts[0].length + parts[1].length == 6) {
            compactCandidates.add(parts[0] + parts[1])
        }

        for (token in compactCandidates) {
            val digitCount = token.count { it.isDigit() }
            if (digitCount < 4) continue
            val mapped = mapLookalikesToDigits(token) ?: continue
            return Candidate(mapped, false, computeScore(80f, box, frameWidth, frameHeight), heightRatio)
        }

        return null
    }

    private fun mapLookalikesToDigits(token: String): String? {
        val sb = StringBuilder(token.length)
        for (ch in token) {
            val mapped = when (ch) {
                in '0'..'9' -> ch
                'O', 'o', 'Q', 'D' -> '0'
                'I', 'i', 'l', '|', '!' -> '1'
                'Z', 'z' -> '2'
                'S', 's' -> '5'
                'G' -> '6'
                'B' -> '8'
                else -> return null
            }
            sb.append(mapped)
        }
        return sb.toString().takeIf { it.length == 6 }
    }

    private fun computeScore(
        baseScore: Float,
        box: Box,
        frameWidth: Int,
        frameHeight: Int
    ): Float {
        val nx = box.centerX / frameWidth.toFloat()
        val ny = box.centerY / frameHeight.toFloat()
        val distFromCenter = abs(nx - 0.5f) + abs(ny - 0.5f)
        val centerBonus = (1f - distFromCenter.coerceIn(0f, 1f)) * 15f
        val heightRatio = (box.height / frameHeight.toFloat()).coerceIn(0f, 0.35f)
        val heightBonus = heightRatio * 80f
        return baseScore + centerBonus + heightBonus
    }

    /**
     * Multi-frame consensus tracker preventing single-frame OCR misreads.
     * Locks only after [requiredVotes] agreeing frames within [windowMs].
     */
    class CodeConsensusTracker(
        private val requiredVotes: Int = 3,
        private val windowMs: Long = 2500L
    ) {
        data class Progress(
            val code: String,
            val votes: Int,
            val requiredVotes: Int,
            val locked: Boolean
        )

        private data class Vote(val code: String, val timestampMs: Long)

        private val votes = ArrayList<Vote>()

        fun reset() {
            votes.clear()
        }

        fun submit(candidate: Candidate?, nowMs: Long): Progress? {
            votes.removeAll { nowMs - it.timestampMs > windowMs }
            if (candidate == null) return null

            votes.add(Vote(candidate.code, nowMs))
            // Exact digit hits get a second half-check only indirectly via repeated agreement;
            // counting one vote per frame ensures real multi-frame verification.
            val counts = HashMap<String, Int>()
            for (v in votes) {
                counts[v.code] = (counts[v.code] ?: 0) + 1
            }
            val top = counts.entries.maxByOrNull { it.value } ?: return null
            val locked = top.value >= requiredVotes
            return Progress(top.key, top.value, requiredVotes, locked)
        }
    }
}
