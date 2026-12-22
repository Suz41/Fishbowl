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

    data class RawCropRect(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    /**
     * Computes visible fractions from CameraX `ImageProxy.cropRect` (when bound via `UseCaseGroup`
     * + `PreviewView.viewPort`) so ROI filtering and auto-zoom align 1:1 with the preview.
     */
    @JvmStatic
    fun computeVisibleBoundsFromCropRect(
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int
    ): VisibleBounds {
        if (rawWidth <= 0 || rawHeight <= 0 || cropRight <= cropLeft || cropBottom <= cropTop) {
            return VisibleBounds(ROI_LEFT, ROI_RIGHT, ROI_TOP, ROI_BOTTOM, 1f, 1f)
        }
        val cl = cropLeft.coerceIn(0, rawWidth)
        val cr = cropRight.coerceIn(cl + 1, rawWidth)
        val ct = cropTop.coerceIn(0, rawHeight)
        val cb = cropBottom.coerceIn(ct + 1, rawHeight)

        val rotW: Float
        val rotH: Float
        val rl: Int
        val rr: Int
        val rt: Int
        val rb: Int
        when (((rotationDegrees % 360) + 360) % 360) {
            90 -> {
                rotW = rawHeight.toFloat()
                rotH = rawWidth.toFloat()
                rl = rawHeight - cb
                rr = rawHeight - ct
                rt = cl
                rb = cr
            }
            180 -> {
                rotW = rawWidth.toFloat()
                rotH = rawHeight.toFloat()
                rl = rawWidth - cr
                rr = rawWidth - cl
                rt = rawHeight - cb
                rb = rawHeight - ct
            }
            270 -> {
                rotW = rawHeight.toFloat()
                rotH = rawWidth.toFloat()
                rl = ct
                rr = cb
                rt = rawWidth - cr
                rb = rawWidth - cl
            }
            else -> {
                rotW = rawWidth.toFloat()
                rotH = rawHeight.toFloat()
                rl = cl
                rr = cr
                rt = ct
                rb = cb
            }
        }
        val leftFrac = (rl / rotW).coerceIn(0f, 1f)
        val rightFrac = (rr / rotW).coerceIn(leftFrac + 0.05f, 1f)
        val topFrac = (rt / rotH).coerceIn(0f, 1f)
        val bottomFrac = (rb / rotH).coerceIn(topFrac + 0.05f, 1f)
        return VisibleBounds(
            leftFrac = leftFrac,
            rightFrac = rightFrac,
            topFrac = topFrac,
            bottomFrac = bottomFrac,
            visibleWidthPx = (rr - rl).toFloat().coerceAtLeast(1f),
            visibleHeightPx = (rb - rt).toFloat().coerceAtLeast(1f)
        )
    }

    /**
     * Maps normalized fractions inside the rotated image back to pixel bounds in the raw
     * unrotated YUV luminance plane (used for the fast contrast-enhanced ROI OCR pass).
     */
    @JvmStatic
    fun mapRotatedFractionsToRawRect(
        rotLeftFrac: Float,
        rotTopFrac: Float,
        rotRightFrac: Float,
        rotBottomFrac: Float,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int
    ): RawCropRect {
        if (rawWidth <= 0 || rawHeight <= 0) return RawCropRect(0, 0, 0, 0)
        val l = rotLeftFrac.coerceIn(0f, 1f)
        val r = rotRightFrac.coerceIn(l, 1f)
        val t = rotTopFrac.coerceIn(0f, 1f)
        val b = rotBottomFrac.coerceIn(t, 1f)

        val normRot = ((rotationDegrees % 360) + 360) % 360
        val rotW = if (normRot == 90 || normRot == 270) rawHeight.toFloat() else rawWidth.toFloat()
        val rotH = if (normRot == 90 || normRot == 270) rawWidth.toFloat() else rawHeight.toFloat()

        val rx0 = (l * rotW).toInt()
        val rx1 = (r * rotW).toInt()
        val ry0 = (t * rotH).toInt()
        val ry1 = (b * rotH).toInt()

        val rawL: Int
        val rawT: Int
        val rawR: Int
        val rawB: Int
        when (normRot) {
            90 -> {
                rawL = ry0
                rawR = ry1
                rawT = rawHeight - rx1
                rawB = rawHeight - rx0
            }
            180 -> {
                rawL = rawWidth - rx1
                rawR = rawWidth - rx0
                rawT = rawHeight - ry1
                rawB = rawHeight - ry0
            }
            270 -> {
                rawL = rawWidth - ry1
                rawR = rawWidth - ry0
                rawT = rx0
                rawB = rx1
            }
            else -> {
                rawL = rx0
                rawR = rx1
                rawT = ry0
                rawB = ry1
            }
        }
        val clampedL = rawL.coerceIn(0, rawWidth - 1)
        val clampedT = rawT.coerceIn(0, rawHeight - 1)
        val clampedR = rawR.coerceIn(clampedL + 1, rawWidth)
        val clampedB = rawB.coerceIn(clampedT + 1, rawHeight)
        return RawCropRect(clampedL, clampedT, clampedR, clampedB)
    }

    /**
     * Gentle zoom target when only Quick Connect anchor text ("Quick Connect", "Enter code")
     * is visible. Avoids slamming zoom straight to 2.4X when the TV is already close.
     */
    @JvmStatic
    fun computeAnchorZoomTarget(
        currentZoom: Float,
        anchorHeightRatioInView: Float,
        minZoom: Float,
        maxZoom: Float
    ): Float? {
        val safeMin = minZoom.coerceAtLeast(1.0f)
        val safeMax = maxZoom.coerceAtLeast(safeMin).coerceAtMost(3.0f)
        val clampedCur = currentZoom.coerceIn(safeMin, safeMax)
        if (anchorHeightRatioInView <= 0.005f || anchorHeightRatioInView >= 0.075f) return null
        if (clampedCur >= safeMax - 0.05f) return null
        val desiredAnchorRatio = 0.095f
        val scale = (desiredAnchorRatio / anchorHeightRatioInView).coerceIn(1.18f, 1.85f)
        val target = minOf(clampedCur * scale, clampedCur + 0.8f, safeMax)
        return if (abs(target - clampedCur) >= 0.15f) target else null
    }

    /**
     * Gentle idle hunt zoom stops (`1.0X -> 1.8X -> 2.6X -> 1.0X`) so scanning never jumps
     * blindly to extreme 4X magnification and crops the TV code out of frame.
     */
    @JvmStatic
    fun nextGentleHuntZoomRatio(currentZoom: Float, minZoom: Float, maxZoom: Float): Float {
        val safeMin = minZoom.coerceAtLeast(1.0f)
        val safeMax = maxZoom.coerceAtLeast(safeMin).coerceAtMost(3.0f)
        val stops = listOf(safeMin, 1.8f, 2.6f)
            .map { it.coerceIn(safeMin, safeMax) }
            .distinct()
            .sorted()
        if (stops.size <= 1) return safeMin
        val next = stops.firstOrNull { it > currentZoom + 0.2f }
        return next ?: safeMin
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
    private val sepClass = """[\s\-\u2013\u2014_\u00B7\u2022\u00A0]"""
    private val spacedSixDigitRegex = Regex("""(?<!\d)(\d$sepClass*\d$sepClass*\d$sepClass*\d$sepClass*\d$sepClass*\d)(?!\d)""")
    private val sepSplitRegex = Regex("""[\s\-\u2013\u2014_\u00B7\u2022\u00A0:;,()\[\]]+""")
    private val tokenAlphabetRegex = Regex("""^[A-Za-z0-9|!$]+$""")
    private val urlStripRegex = Regex("""\S+://\S+""")
    private val clockRegex = Regex("""\b\d{1,2}:\d{2}(?::\d{2})?\b""")
    private val ipv4Regex = Regex("""\b\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b""")
    private val qrCodeParamRegex = Regex("""(?:[?&]code=)([^&#\s]+)""", RegexOption.IGNORE_CASE)
    private val qrJsonCodeRegex = Regex(""""code"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
    private val qrSchemeRegex = Regex("""^(?:quickconnect|jellyfin):(?:/*)([A-Za-z0-9\s\-]+)$""", RegexOption.IGNORE_CASE)
    private val qrLabeledCodeRegex = Regex("""\b(?:code|quick\s*connect)\s*[:=]\s*([A-Za-z0-9\s\-]{4,16})$""", RegexOption.IGNORE_CASE)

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

        // 4. Labeled text QR (e.g. "Quick Connect: 754 588" or "code=754588")
        if (!trimmed.contains("://") && !trimmed.contains('/')) {
            qrLabeledCodeRegex.find(trimmed)?.groupValues?.getOrNull(1)?.let { labeled ->
                val v = com.fishbowl.app.jellyfin.QuickConnectHelper.validateCode(labeled)
                if (v.valid && v.normalizedCode.any { it.isDigit() }) return v.normalizedCode
            }
        }

        // 5. Plain numeric/alphanumeric Quick Connect code (reject arbitrary URLs/paths/text)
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

        // Also check horizontally aligned chains of 1-4 character digit-heavy chunks on the same row
        // (handles "754"+"588", "75"+"45"+"88", "7"+"5"+"4"+"5"+"8"+"8", and glare chunks like "754"+"5B8").
        val shortChunks = roiLines.mapNotNull { line ->
            val cleaned = line.text.trim().filter {
                !it.isWhitespace() && it != '-' && it != '\u2013' && it != '\u2014' &&
                    it != '_' && it != '\u00B7' && it != '\u2022' && it != '\u00A0'
            }
            if (cleaned.length in 1..4 && tokenAlphabetRegex.matches(cleaned) && cleaned.any { it.isDigit() }) {
                Pair(line, cleaned)
            } else {
                null
            }
        }.sortedBy { it.first.box.left }

        for (i in shortChunks.indices) {
            var concat = shortChunks[i].second
            var lastBox = shortChunks[i].first.box
            var minLeft = lastBox.left
            var minTop = lastBox.top
            var maxRight = lastBox.right
            var maxBottom = lastBox.bottom
            var maxH = lastBox.height
            var minH = lastBox.height
            if (concat.length >= 6) continue

            for (j in i + 1 until minOf(shortChunks.size, i + 6)) {
                val (nextLine, nextText) = shortChunks[j]
                val nb = nextLine.box
                val refH = maxOf(lastBox.height, nb.height)
                val sameRow = abs(lastBox.centerY - nb.centerY) <= refH * 0.75f
                val gapOk = (nb.left - lastBox.right) in (-refH * 0.35f)..(refH * 3.8f)
                val ratioMin = minOf(minH, nb.height) / maxOf(maxH, nb.height)
                if (!sameRow || !gapOk || ratioMin < 0.45f) continue

                concat += nextText
                lastBox = nb
                minLeft = minOf(minLeft, nb.left)
                minTop = minOf(minTop, nb.top)
                maxRight = maxOf(maxRight, nb.right)
                maxBottom = maxOf(maxBottom, nb.bottom)
                maxH = maxOf(maxH, nb.height)
                minH = minOf(minH, nb.height)

                if (concat.length > 6) break
                if (concat.length == 6) {
                    val realDigits = concat.count { it.isDigit() }
                    if (realDigits < 4) break
                    val hasAdjacentDigitBefore = i > 0 && isTightSameRowDigitChunk(shortChunks[i - 1], shortChunks[i])
                    val hasAdjacentDigitAfter = j + 1 < shortChunks.size && isTightSameRowDigitChunk(shortChunks[j], shortChunks[j + 1])
                    if (hasAdjacentDigitBefore || hasAdjacentDigitAfter) break

                    val mapped = if (realDigits == 6) concat else mapLookalikesToDigits(concat)
                    if (mapped != null) {
                        val exact = realDigits == 6
                        val combinedBox = Box(minLeft, minTop, maxRight, maxBottom)
                        bestCandidates.add(
                            Candidate(
                                code = mapped,
                                exactDigits = exact,
                                score = computeScore(if (exact) 98f else 79f, combinedBox, frameWidth, frameHeight),
                                heightRatio = combinedBox.height / denom
                            )
                        )
                    }
                    break
                }
            }
        }

        return bestCandidates.maxByOrNull { it.score }
    }

    private fun isTightSameRowDigitChunk(
        leftPair: Pair<OcrLine, String>,
        rightPair: Pair<OcrLine, String>
    ): Boolean {
        val a = leftPair.first.box
        val b = rightPair.first.box
        val refH = maxOf(a.height, b.height)
        val sameRow = abs(a.centerY - b.centerY) <= refH * 0.75f
        val gap = b.left - a.right
        val gapTight = gap in (-refH * 0.35f)..(refH * 2.0f)
        return sameRow && gapTight && leftPair.second.all { it.isDigit() } && rightPair.second.all { it.isDigit() }
    }

    private fun stripNoiseTokens(rawText: String): String {
        return rawText
            .replace(urlStripRegex, " ")
            .replace(ipv4Regex, " ")
            .replace(clockRegex, " ")
            .trim()
    }

    private fun isSeparatorChar(ch: Char): Boolean {
        return ch.isWhitespace() || ch == '-' || ch == '\u2013' || ch == '\u2014' ||
            ch == '_' || ch == '\u00B7' || ch == '\u2022' || ch == '\u00A0'
    }

    private fun hasAdjacentSeparatedDigit(text: String, startIndex: Int, endExclusive: Int): Boolean {
        var idx = startIndex - 1
        while (idx >= 0 && isSeparatorChar(text[idx])) idx--
        if (idx >= 0 && text[idx].isDigit()) return true

        idx = endExclusive
        while (idx < text.length && isSeparatorChar(text[idx])) idx++
        return idx < text.length && text[idx].isDigit()
    }

    private fun extractFromText(
        rawText: String,
        box: Box,
        frameWidth: Int,
        frameHeight: Int,
        heightDenominatorPx: Float
    ): Candidate? {
        val text = stripNoiseTokens(rawText)
        if (text.isEmpty()) return null

        val heightRatio = box.height / heightDenominatorPx

        // Priority 1: contiguous 6 digits.
        exactSixDigitRegex.findAll(text).firstOrNull()?.let { m ->
            val code = m.groupValues[1]
            return Candidate(code, true, computeScore(100f, box, frameWidth, frameHeight), heightRatio)
        }

        // Priority 2: spaced/hyphenated/dotted 6 digits (e.g. "754 588", "754-588", "7 5 4 5 8 8").
        spacedSixDigitRegex.findAll(text).forEach { m ->
            if (!hasAdjacentSeparatedDigit(text, m.range.first, m.range.last + 1)) {
                val digits = m.groupValues[1].filter { it.isDigit() }
                if (digits.length == 6) {
                    return Candidate(digits, true, computeScore(97f, box, frameWidth, frameHeight), heightRatio)
                }
            }
        }

        // Priority 3: sliding token window for labeled or spaced lookalike codes
        // (e.g. "Code: 754 5B8", "75 O 588", "754 !88", "754 $88").
        val tokens = text.split(sepSplitRegex).filter { it.isNotEmpty() }
        for (i in tokens.indices) {
            if (!tokenAlphabetRegex.matches(tokens[i])) continue
            val sb = StringBuilder()
            for (j in i until minOf(tokens.size, i + 6)) {
                val tok = tokens[j]
                if (!tokenAlphabetRegex.matches(tok)) break
                sb.append(tok)
                if (sb.length > 6) break
                if (sb.length == 6) {
                    val prevAllDigits = i > 0 && tokens[i - 1].all { it.isDigit() } && tokens[i - 1].length in 1..4
                    val nextAllDigits = j + 1 < tokens.size && tokens[j + 1].all { it.isDigit() } && tokens[j + 1].length in 1..4
                    if (prevAllDigits || nextAllDigits) break

                    val candidateStr = sb.toString()
                    val digitCount = candidateStr.count { it.isDigit() }
                    if (digitCount < 4) break
                    val mapped = if (digitCount == 6) candidateStr else mapLookalikesToDigits(candidateStr)
                    if (mapped != null) {
                        val exact = digitCount == 6
                        return Candidate(
                            mapped,
                            exact,
                            computeScore(if (exact) 96f else 80f, box, frameWidth, frameHeight),
                            heightRatio
                        )
                    }
                    break
                }
            }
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
                'S', 's', '$' -> '5'
                'G', 'b' -> '6'
                'B' -> '8'
                'g', 'q' -> '9'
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
     * Defaults to requiring [requiredVotes] agreeing frames within [windowMs].
     * Callers may pass a lower [exactRequiredVotes] (e.g. 2) to lock cleanly on
     * fast consecutive exact-digit reads while still requiring [requiredVotes]
     * whenever any vote relied on lookalike rescue or a conflicting code was seen recently.
     */
    class CodeConsensusTracker @JvmOverloads constructor(
        private val requiredVotes: Int = 3,
        private val windowMs: Long = 3500L,
        private val exactRequiredVotes: Int = requiredVotes,
        private val conflictGuardMs: Long = 1200L
    ) {
        data class Progress(
            val code: String,
            val votes: Int,
            val requiredVotes: Int,
            val locked: Boolean
        )

        private data class Vote(val code: String, val exactDigits: Boolean, val timestampMs: Long)

        private val votes = ArrayList<Vote>()

        fun reset() {
            votes.clear()
        }

        fun submit(candidate: Candidate?, nowMs: Long): Progress? {
            votes.removeAll { nowMs - it.timestampMs > windowMs }
            if (candidate == null) return null

            votes.add(Vote(candidate.code, candidate.exactDigits, nowMs))
            val counts = HashMap<String, Int>()
            val exactCounts = HashMap<String, Int>()
            for (v in votes) {
                counts[v.code] = (counts[v.code] ?: 0) + 1
                if (v.exactDigits) {
                    exactCounts[v.code] = (exactCounts[v.code] ?: 0) + 1
                }
            }
            val top = counts.entries.maxByOrNull { it.value } ?: return null
            val topCode = top.key
            val topVotes = top.value
            val allExact = (exactCounts[topCode] ?: 0) == topVotes
            val hasRecentConflict = votes.any { it.code != topCode && (nowMs - it.timestampMs) <= conflictGuardMs }
            val needed = if (allExact && !hasRecentConflict) exactRequiredVotes else requiredVotes
            val locked = topVotes >= needed
            return Progress(topCode, topVotes, needed, locked)
        }
    }
}
