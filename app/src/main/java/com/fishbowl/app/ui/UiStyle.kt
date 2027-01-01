package com.fishbowl.app.ui

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.fishbowl.app.MediaStorageManager
import com.fishbowl.app.R
import java.util.Locale

/**
 * Shared OLED UI tokens, drawables, buttons, dialogs, and layout builders for Fishbowl 2.0.
 */
object UiStyle {

    const val COLOR_BG = 0xFF000000.toInt()
    const val COLOR_SURFACE = 0xFF000000.toInt()
    const val COLOR_SURFACE_ELEVATED = 0xFF0C0C0E.toInt()
    const val COLOR_CARD = 0xFF0C0D10.toInt()
    const val COLOR_PRIMARY_TEXT = 0xFFF4F4F5.toInt()
    const val COLOR_SECONDARY_TEXT = 0xFFA1A1AA.toInt()
    const val COLOR_MUTED_TEXT = 0xFF71717A.toInt()
    const val COLOR_ACCENT = 0xFF38BDF8.toInt()
    const val COLOR_SUCCESS = 0xFF34D399.toInt()
    const val COLOR_WARNING = 0xFFFFD51E.toInt()
    const val COLOR_DANGER = 0xFFFF1744.toInt()
    const val COLOR_TEAL = 0xFF55A9A0.toInt()

    // Canonical surface / control / destructive / status-tone tokens matching Home & Import
    const val COLOR_CONTROL = 0xFF18181B.toInt()
    const val COLOR_CONTROL_STRONG = 0xFF27272A.toInt()
    const val COLOR_CONTROL_BORDER = 0xFF3F3F46.toInt()
    const val COLOR_DESTRUCTIVE_BG = 0xFF231317.toInt()
    const val COLOR_DESTRUCTIVE_BORDER = 0xFF4C1D24.toInt()
    const val COLOR_DESTRUCTIVE_TEXT = 0xFFF43F5E.toInt()
    const val COLOR_TONE_GOOD = 0xFF86EFAC.toInt()
    const val COLOR_TONE_WARN = 0xFFFDE68A.toInt()
    const val COLOR_TONE_BAD = 0xFFFCA5A5.toInt()

    // Light-mode equivalents for DayNight accessibility
    private const val COLOR_LIGHT_BG = 0xFFFFFFFF.toInt()
    private const val COLOR_LIGHT_SURFACE_ELEVATED = 0xFFF4F4F5.toInt()
    private const val COLOR_LIGHT_CARD = 0xFFFAFAFA.toInt()
    private const val COLOR_LIGHT_CONTROL = 0xFFE4E4E7.toInt()
    private const val COLOR_LIGHT_CONTROL_STRONG = 0xFFD4D4D8.toInt()
    private const val COLOR_LIGHT_PRIMARY_TEXT = 0xFF09090B.toInt()
    private const val COLOR_LIGHT_SECONDARY_TEXT = 0xFF3F3F46.toInt()
    private const val COLOR_LIGHT_MUTED_TEXT = 0xFF52525B.toInt()
    private const val COLOR_LIGHT_DESTRUCTIVE_BG = 0xFFFEE2E2.toInt()
    private const val COLOR_LIGHT_DESTRUCTIVE_BORDER = 0xFFFECACA.toInt()
    private const val COLOR_LIGHT_DESTRUCTIVE_TEXT = 0xFFB91C1C.toInt()

    @JvmStatic
    fun isDark(context: Context?): Boolean {
        val mode = context?.resources?.configuration?.uiMode
            ?.and(android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            ?: android.content.res.Configuration.UI_MODE_NIGHT_YES
        return mode != android.content.res.Configuration.UI_MODE_NIGHT_NO
    }

    @JvmStatic fun bg(context: Context?): Int = if (isDark(context)) COLOR_BG else COLOR_LIGHT_BG
    @JvmStatic fun card(context: Context?): Int = if (isDark(context)) COLOR_CARD else COLOR_LIGHT_CARD
    @JvmStatic fun surfaceElevated(context: Context?): Int = if (isDark(context)) COLOR_SURFACE_ELEVATED else COLOR_LIGHT_SURFACE_ELEVATED
    @JvmStatic fun controlBg(context: Context?): Int = if (isDark(context)) COLOR_CONTROL else COLOR_LIGHT_CONTROL
    @JvmStatic fun controlStrongBg(context: Context?): Int = if (isDark(context)) COLOR_CONTROL_STRONG else COLOR_LIGHT_CONTROL_STRONG
    @JvmStatic fun primaryText(context: Context?): Int = if (isDark(context)) COLOR_PRIMARY_TEXT else COLOR_LIGHT_PRIMARY_TEXT
    @JvmStatic fun secondaryText(context: Context?): Int = if (isDark(context)) COLOR_SECONDARY_TEXT else COLOR_LIGHT_SECONDARY_TEXT
    @JvmStatic fun mutedText(context: Context?): Int = if (isDark(context)) COLOR_MUTED_TEXT else COLOR_LIGHT_MUTED_TEXT
    @JvmStatic fun primaryBtnBg(context: Context?): Int = if (isDark(context)) Color.WHITE else COLOR_LIGHT_PRIMARY_TEXT
    @JvmStatic fun primaryBtnFg(context: Context?): Int = if (isDark(context)) Color.BLACK else Color.WHITE
    @JvmStatic fun destructiveBg(context: Context?): Int = if (isDark(context)) COLOR_DESTRUCTIVE_BG else COLOR_LIGHT_DESTRUCTIVE_BG
    @JvmStatic fun destructiveBorder(context: Context?): Int = if (isDark(context)) COLOR_DESTRUCTIVE_BORDER else COLOR_LIGHT_DESTRUCTIVE_BORDER
    @JvmStatic fun destructiveFg(context: Context?): Int = if (isDark(context)) COLOR_DESTRUCTIVE_TEXT else COLOR_LIGHT_DESTRUCTIVE_TEXT

    @JvmStatic
    fun borderColor(context: Context?): Int =
        if (isDark(context)) borderColor() else colorWithAlpha(0x000000, 24)

    @JvmStatic
    fun dividerColor(context: Context?): Int =
        if (isDark(context)) dividerColor() else colorWithAlpha(0x000000, 18)

    @JvmStatic
    fun hairlineColor(context: Context?): Int =
        if (isDark(context)) hairlineColor() else colorWithAlpha(0x000000, 14)

    @JvmStatic
    fun toneColor(context: Context?, tone: Int): Int = if (isDark(context)) {
        when (tone) {
            1 -> COLOR_TONE_GOOD
            2 -> COLOR_TONE_WARN
            3 -> COLOR_TONE_BAD
            else -> COLOR_PRIMARY_TEXT
        }
    } else {
        when (tone) {
            1 -> 0xFF15803D.toInt()
            2 -> 0xFFB45309.toInt()
            3 -> 0xFFB91C1C.toInt()
            else -> COLOR_LIGHT_PRIMARY_TEXT
        }
    }

    @JvmStatic
    fun borderColor(): Int = colorWithAlpha(0xFFFFFF, 20)

    @JvmStatic
    fun dividerColor(): Int = colorWithAlpha(0xFFFFFF, 12)

    @JvmStatic
    fun hairlineColor(): Int = colorWithAlpha(0xFFFFFF, 10)

    @JvmStatic
    fun dp(context: Context, value: Int): Int {
        return Math.round(value * context.resources.displayMetrics.density)
    }

    @JvmStatic
    fun colorWithAlpha(color: Int, alpha: Int): Int {
        return ((alpha and 0xFF) shl 24) or (color and 0x00FFFFFF)
    }

    @JvmStatic
    fun roundedDrawable(color: Int, radiusPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx.toFloat()
        }
    }

    @JvmStatic
    fun borderedRoundedDrawable(
        bgColor: Int,
        strokeColor: Int,
        strokeWidthPx: Int,
        radiusPx: Int
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(bgColor)
            setStroke(strokeWidthPx, strokeColor)
            cornerRadius = radiusPx.toFloat()
        }
    }

    @JvmStatic
    fun cardDrawable(context: Context, bgColor: Int, radiusDp: Int): GradientDrawable {
        val r = if (radiusDp > 0) dp(context, radiusDp) else dp(context, 14)
        return borderedRoundedDrawable(bgColor, borderColor(), dp(context, 1), r)
    }

    @JvmStatic
    fun circleDrawable(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    @JvmStatic
    fun rowRippleDrawable(context: Context): Drawable? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            RippleDrawable(
                ColorStateList.valueOf(Color.argb(20, 255, 255, 255)),
                null,
                borderedRoundedDrawable(Color.TRANSPARENT, Color.TRANSPARENT, 0, dp(context, 6))
            )
        } else {
            null
        }
    }

    @JvmStatic
    fun createSpacer(context: Context, heightDp: Int): View {
        return View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(context, heightDp)
            )
        }
    }

    @JvmStatic
    fun createHairlineDivider(context: Context): View {
        return View(context).apply {
            setBackgroundColor(hairlineColor())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1))
        }
    }

    @JvmStatic
    @JvmOverloads
    fun createDivider(context: Context, marginDp: Int = 10): View {
        return View(context).apply {
            setBackgroundColor(dividerColor())
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1))
            val m = dp(context, marginDp)
            lp.topMargin = m
            lp.bottomMargin = m
            layoutParams = lp
        }
    }

    @JvmStatic
    fun createSettingsSectionHeader(context: Context, title: String): TextView {
        return TextView(context).apply {
            text = title
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(COLOR_MUTED_TEXT)
            letterSpacing = 0.08f
            setPadding(dp(context, 4), dp(context, 6), 0, dp(context, 6))
        }
    }

    @JvmStatic
    fun createSettingsSectionCard(context: Context): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(COLOR_CARD, dp(context, 12))
            setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(context, 14)
            }
        }
    }

    @JvmStatic
    fun createSpecRow(context: Context, label: String, value: String): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 4), 0, dp(context, 4))

            addView(
                TextView(context).apply {
                    text = label
                    textSize = 13f
                    setTextColor(COLOR_SECONDARY_TEXT)
                },
                LinearLayout.LayoutParams(0, -2, 1.0f)
            )
            addView(
                TextView(context).apply {
                    text = value
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(COLOR_PRIMARY_TEXT)
                }
            )
        }
    }

    @JvmStatic
    fun createNavRow(
        context: Context,
        title: String,
        subtitle: String?,
        onClick: View.OnClickListener?
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 4), 0, dp(context, 4))
            isClickable = true
            isFocusable = true
            if (onClick != null) setOnClickListener(onClick)

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = title
                    textSize = 13.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(COLOR_PRIMARY_TEXT)
                })
                if (!subtitle.isNullOrEmpty()) {
                    addView(TextView(context).apply {
                        text = subtitle
                        textSize = 11f
                        setTextColor(COLOR_MUTED_TEXT)
                        setPadding(0, dp(context, 2), 0, 0)
                    })
                }
            }
            addView(textCol, LinearLayout.LayoutParams(0, -2, 1.0f))

            addView(TextView(context).apply {
                text = "›"
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(COLOR_MUTED_TEXT)
                setPadding(dp(context, 8), 0, dp(context, 4), 0)
            })
        }
    }

    @JvmStatic
    fun createPillCopyButton(context: Context): Button {
        val btn = Button(context)
        btn.text = "COPY"
        btn.textSize = 10f
        btn.letterSpacing = 0.04f
        btn.isAllCaps = true
        btn.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        btn.setTextColor(COLOR_PRIMARY_TEXT)
        btn.minHeight = 0
        btn.minimumHeight = 0
        btn.stateListAnimator = null

        val shape = borderedRoundedDrawable(COLOR_SURFACE_ELEVATED, borderColor(), dp(context, 1), dp(context, 6))
        btn.background = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            RippleDrawable(ColorStateList.valueOf(colorWithAlpha(Color.WHITE, 45)), shape, null)
        } else {
            shape
        }
        btn.setPadding(dp(context, 10), 0, dp(context, 10), 0)
        btn.minWidth = dp(context, 56)
        btn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 30))
        return btn
    }

    @JvmStatic
    fun createActionButton(context: Context, text: String, bgColor: Int, textColor: Int): Button {
        val b = Button(context)
        b.text = text
        b.textSize = 11f
        b.letterSpacing = 0.03f
        b.isAllCaps = false
        b.setTextColor(textColor)
        b.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        b.minHeight = 0
        b.minimumHeight = 0
        b.minWidth = 0
        b.minimumWidth = 0
        b.stateListAnimator = null

        val strokeColor = when (bgColor) {
            COLOR_SURFACE_ELEVATED, COLOR_SURFACE, Color.TRANSPARENT -> borderColor()
            Color.WHITE -> Color.argb(40, 255, 255, 255)
            else -> colorWithAlpha(textColor, 45)
        }
        val defaultShape = borderedRoundedDrawable(bgColor, strokeColor, dp(context, 1), dp(context, 10))
        b.background = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val rippleColor = if (textColor == Color.WHITE || textColor == 0xFF090D12.toInt()) {
                Color.argb(80, 255, 255, 255)
            } else {
                colorWithAlpha(Color.WHITE, 45)
            }
            RippleDrawable(ColorStateList.valueOf(rippleColor), defaultShape, null)
        } else {
            defaultShape
        }

        b.layoutParams = LinearLayout.LayoutParams(-1, dp(context, 36)).apply {
            topMargin = dp(context, 6)
        }
        attachPressScaleAnimation(b)
        return b
    }

    @JvmStatic
    fun createOutlineButton(context: Context, text: String, outlineColor: Int, textColor: Int): Button {
        val b = Button(context)
        b.text = text
        b.textSize = 10.5f
        b.letterSpacing = 0.04f
        b.isAllCaps = false
        b.setTextColor(textColor)
        b.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        b.minHeight = 0
        b.minimumHeight = 0
        b.minWidth = 0
        b.minimumWidth = 0
        b.stateListAnimator = null
        applyOutlineButtonStyle(context, b, outlineColor, textColor)
        b.layoutParams = LinearLayout.LayoutParams(-1, dp(context, 34))
        attachPressScaleAnimation(b)
        return b
    }

    @JvmStatic
    fun applyOutlineButtonStyle(context: Context, b: Button?, outlineColor: Int, textColor: Int) {
        if (b == null) return
        b.setTextColor(textColor)
        val defaultShape = borderedRoundedDrawable(Color.BLACK, outlineColor, dp(context, 1), dp(context, 8))
        b.background = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            RippleDrawable(ColorStateList.valueOf(colorWithAlpha(outlineColor, 60)), defaultShape, null)
        } else {
            defaultShape
        }
    }

    @JvmStatic
    fun applySolidButtonStyle(
        context: Context,
        btn: Button?,
        text: String,
        bgColor: Int,
        textColor: Int,
        enabled: Boolean
    ) {
        if (btn == null) return
        btn.text = text
        btn.setTextColor(textColor)
        btn.isEnabled = enabled
        btn.alpha = 1.0f
        btn.textSize = 12f
        btn.letterSpacing = 0.06f
        btn.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        btn.isAllCaps = true
        btn.minHeight = 0
        btn.minimumHeight = 0
        btn.minWidth = 0
        btn.minimumWidth = 0
        btn.setPadding(0, 0, 0, 0)
        btn.gravity = Gravity.CENTER
        btn.includeFontPadding = false
        btn.stateListAnimator = null

        val strokeColor = if (bgColor == Color.WHITE) Color.WHITE else Color.TRANSPARENT
        val defaultShape = borderedRoundedDrawable(bgColor, strokeColor, 0, dp(context, 10))
        btn.background = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val rippleColor = if (bgColor == Color.WHITE) Color.argb(40, 0, 0, 0) else Color.argb(40, 255, 255, 255)
            RippleDrawable(ColorStateList.valueOf(rippleColor), defaultShape, null)
        } else {
            defaultShape
        }
    }

    @JvmStatic
    fun applyDockButtonStyle(
        context: Context,
        btn: Button?,
        text: String,
        bgColor: Int,
        textColor: Int,
        enabled: Boolean
    ) {
        if (btn == null) return
        btn.setTextColor(textColor)
        btn.isEnabled = enabled
        btn.alpha = if (enabled) 1.0f else 0.65f
        btn.textSize = 12f
        btn.letterSpacing = 0.06f
        btn.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        btn.minHeight = 0
        btn.minimumHeight = 0
        btn.minWidth = 0
        btn.minimumWidth = 0
        btn.setPadding(0, 0, 0, 0)
        btn.gravity = Gravity.CENTER
        btn.includeFontPadding = false
        btn.isAllCaps = false
        btn.stateListAnimator = null
        btn.text = text.uppercase(Locale.US)
        btn.setCompoundDrawables(null, null, null, null)

        val strokeColor = if (bgColor == Color.WHITE) Color.WHITE else Color.TRANSPARENT
        val bgShape = borderedRoundedDrawable(bgColor, strokeColor, 0, dp(context, 10))
        btn.background = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val rippleColor = if (bgColor == Color.WHITE) Color.argb(40, 0, 0, 0) else Color.argb(40, 255, 255, 255)
            RippleDrawable(ColorStateList.valueOf(rippleColor), bgShape, null)
        } else {
            bgShape
        }
    }

    @JvmStatic
    fun stylePrimaryButton(context: Context, btn: Button, text: String? = null) {
        applySolidButtonStyle(context, btn, text ?: btn.text.toString(), Color.WHITE, Color.BLACK, btn.isEnabled)
    }

    @JvmStatic
    fun styleSecondaryButton(context: Context, btn: Button, text: String? = null) {
        if (text != null) btn.text = text.uppercase(Locale.US)
        btn.textSize = 11f
        btn.letterSpacing = 0.05f
        btn.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        btn.isAllCaps = true
        btn.setTextColor(primaryText(context))
        btn.minHeight = 0
        btn.minimumHeight = 0
        btn.minWidth = 0
        btn.minimumWidth = 0
        btn.setPadding(dp(context, 10), 0, dp(context, 10), 0)
        btn.gravity = Gravity.CENTER
        btn.includeFontPadding = false
        btn.stateListAnimator = null
        val shape = borderedRoundedDrawable(controlBg(context), borderColor(context), dp(context, 1), dp(context, 10))
        btn.background = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val rip = if (isDark(context)) Color.argb(32, 255, 255, 255) else Color.argb(24, 0, 0, 0)
            RippleDrawable(ColorStateList.valueOf(rip), shape, null)
        } else {
            shape
        }
    }

    @JvmStatic
    fun styleDestructiveButton(context: Context, btn: Button, text: String? = null) {
        if (text != null) btn.text = text.uppercase(Locale.US)
        btn.textSize = 11f
        btn.letterSpacing = 0.05f
        btn.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        btn.isAllCaps = true
        btn.setTextColor(destructiveFg(context))
        btn.minHeight = 0
        btn.minimumHeight = 0
        btn.minWidth = 0
        btn.minimumWidth = 0
        btn.setPadding(dp(context, 10), 0, dp(context, 10), 0)
        btn.gravity = Gravity.CENTER
        btn.includeFontPadding = false
        btn.stateListAnimator = null
        val shape = borderedRoundedDrawable(destructiveBg(context), destructiveBorder(context), dp(context, 1), dp(context, 10))
        btn.background = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            RippleDrawable(ColorStateList.valueOf(Color.argb(32, 244, 63, 94)), shape, null)
        } else {
            shape
        }
    }

    @JvmStatic
    fun styleToggleButton(context: Context, btn: Button, active: Boolean) {
        btn.textSize = 10f
        btn.letterSpacing = 0.05f
        btn.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        btn.isAllCaps = true
        btn.minHeight = 0
        btn.minimumHeight = 0
        btn.minWidth = 0
        btn.minimumWidth = 0
        btn.setPadding(dp(context, 10), 0, dp(context, 10), 0)
        btn.gravity = Gravity.CENTER
        btn.includeFontPadding = false
        btn.stateListAnimator = null
        if (active) {
            btn.setTextColor(primaryBtnFg(context))
            btn.background = borderedRoundedDrawable(primaryBtnBg(context), primaryBtnBg(context), dp(context, 1), dp(context, 8))
        } else {
            btn.setTextColor(mutedText(context))
            btn.background = borderedRoundedDrawable(controlBg(context), borderColor(context), dp(context, 1), dp(context, 8))
        }
    }

    @JvmStatic
    fun styleOledSwitch(sw: android.widget.Switch) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            sw.thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.WHITE, COLOR_SECONDARY_TEXT)
            )
            sw.trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.argb(128, 255, 255, 255), Color.argb(48, 255, 255, 255))
            )
        }
    }

    @JvmStatic
    fun stylePillSelectorButton(context: Context, btn: Button, selected: Boolean) {
        styleToggleButton(context, btn, selected)
    }

    @JvmStatic
    @JvmOverloads
    fun buildCollapsibleCard(
        context: Context,
        titleText: String,
        subtitleText: String,
        contentContainer: View,
        initiallyExpanded: Boolean,
        onExpand: Runnable? = null
    ): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(COLOR_CARD, dp(context, 12))
            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(context, 14)
            }
        }

        val arrow = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_down)
            setColorFilter(COLOR_SECONDARY_TEXT)
            rotation = if (initiallyExpanded) 180f else 0f
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true

            val titleCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = titleText
                    textSize = 13.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(COLOR_PRIMARY_TEXT)
                })
                if (subtitleText.isNotEmpty()) {
                    addView(TextView(context).apply {
                        text = subtitleText
                        textSize = 10.5f
                        setTextColor(COLOR_SECONDARY_TEXT)
                        setPadding(0, dp(context, 2), 0, 0)
                    })
                }
            }
            addView(titleCol, LinearLayout.LayoutParams(0, -2, 1.0f))

            val arrowSlot = FrameLayout(context).apply {
                background = roundedDrawable(0xFF15161A.toInt(), dp(context, 6))
                addView(arrow, FrameLayout.LayoutParams(dp(context, 18), dp(context, 18)).apply {
                    gravity = Gravity.CENTER
                })
            }
            addView(arrowSlot, LinearLayout.LayoutParams(dp(context, 28), dp(context, 28)))
        }
        card.addView(header)

        val divider = createDivider(context, 12).apply {
            visibility = if (initiallyExpanded) View.VISIBLE else View.GONE
        }
        card.addView(divider)

        contentContainer.visibility = if (initiallyExpanded) View.VISIBLE else View.GONE
        card.addView(contentContainer)

        header.setOnClickListener {
            val isExpanded = contentContainer.visibility == View.VISIBLE
            if (isExpanded) {
                contentContainer.visibility = View.GONE
                divider.visibility = View.GONE
                arrow.animate().rotation(0f).setDuration(220).start()
            } else {
                contentContainer.visibility = View.VISIBLE
                divider.visibility = View.VISIBLE
                arrow.animate().rotation(180f).setDuration(220).start()
                onExpand?.run()
            }
        }
        return card
    }

    @JvmStatic
    fun showOledDialog(
        context: Context,
        title: String,
        subtitle: String?,
        contentView: View,
        posText: String?,
        posColor: Int,
        onPos: Runnable?,
        negText: String?,
        onNeg: Runnable?
    ): Dialog {
        val d = Dialog(context)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 18), dp(context, 18), dp(context, 18), dp(context, 18))
            background = borderedRoundedDrawable(bg(context), if (isDark(context)) COLOR_CONTROL_STRONG else borderColor(context), dp(context, 1), dp(context, 14))
        }

        root.addView(TextView(context).apply {
            text = title
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(primaryText(context))
        })

        if (!subtitle.isNullOrEmpty()) {
            root.addView(TextView(context).apply {
                text = subtitle
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTextColor(secondaryText(context))
                setPadding(0, dp(context, 2), 0, 0)
            })
        }

        root.addView(createDivider(context, 10).apply {
            setBackgroundColor(if (isDark(context)) COLOR_CONTROL_STRONG else dividerColor(context))
        })

        if (contentView.parent is ViewGroup) {
            (contentView.parent as ViewGroup).removeView(contentView)
        }
        root.addView(contentView, LinearLayout.LayoutParams(-1, -2).apply { weight = 1.0f })

        if (!posText.isNullOrEmpty() || !negText.isNullOrEmpty()) {
            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(context, 16)
                }
            }

            if (!negText.isNullOrEmpty()) {
                val negBtn = createActionButton(context, negText, controlBg(context), secondaryText(context))
                negBtn.setOnClickListener {
                    d.dismiss()
                    onNeg?.run()
                }
                val np = LinearLayout.LayoutParams(0, dp(context, 38), 1.0f)
                if (!posText.isNullOrEmpty()) np.rightMargin = dp(context, 8)
                btnRow.addView(negBtn, np)
            }

            if (!posText.isNullOrEmpty()) {
                val finalPosBg = if (posColor != 0) posColor else COLOR_ACCENT
                val finalPosFg = if (finalPosBg == Color.WHITE) Color.BLACK else Color.WHITE
                val posBtn = createActionButton(context, posText, finalPosBg, finalPosFg)
                posBtn.setOnClickListener {
                    d.dismiss()
                    onPos?.run()
                }
                btnRow.addView(posBtn, LinearLayout.LayoutParams(0, dp(context, 38), 1.0f))
            }

            root.addView(btnRow)
        }

        d.setContentView(root)
        d.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.setDimAmount(0.85f)
            val wlp = WindowManager.LayoutParams().apply {
                copyFrom(win.attributes)
                width = (context.resources.displayMetrics.widthPixels * 0.90).toInt()
                height = WindowManager.LayoutParams.WRAP_CONTENT
            }
            win.attributes = wlp
        }
        d.show()
        return d
    }

    class OledProgressDialog(
        private val dialog: Dialog?,
        private val msgTv: TextView?,
        private val pb: ProgressBar?,
        private val pctTv: TextView?,
        private val context: Context
    ) {
        fun updateProgress(message: String, percent: Int) {
            msgTv?.text = message
            if (percent >= 0) {
                val p = percent.coerceIn(0, 100)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    pb?.setProgress(p, true)
                } else {
                    pb?.progress = p
                }
                pctTv?.text = "$p%"
            }
        }

        fun dismiss() {
            if (dialog?.isShowing == true) {
                try {
                    dialog.dismiss()
                } catch (_: Exception) {}
            }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun showOledProgressDialog(
        context: Context,
        title: String,
        initialMessage: String,
        cancellable: Boolean = true
    ): OledProgressDialog {
        val d = Dialog(context)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setCancelable(false)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 18), dp(context, 18), dp(context, 18), dp(context, 18))
            background = borderedRoundedDrawable(Color.BLACK, 0xFF27272A.toInt(), dp(context, 1), dp(context, 14))
        }

        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = title
                textSize = 13.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, -2, 1.0f))

            if (cancellable) {
                addView(TextView(context).apply {
                    text = "✕"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                    setTextColor(COLOR_SECONDARY_TEXT)
                    gravity = Gravity.CENTER
                    background = borderedRoundedDrawable(0xFF18181B.toInt(), 0xFF3F3F46.toInt(), dp(context, 1), dp(context, 6))
                    setOnClickListener { d.dismiss() }
                }, LinearLayout.LayoutParams(dp(context, 28), dp(context, 28)))
            }
        }
        root.addView(titleRow)

        val msgTv = TextView(context).apply {
            text = initialMessage
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_SECONDARY_TEXT)
            setPadding(0, dp(context, 4), 0, dp(context, 12))
        }
        root.addView(msgTv)

        val pb = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(0xFF1C1C20.toInt())
        }
        root.addView(pb, LinearLayout.LayoutParams(-1, dp(context, 6)))

        val pctTv = TextView(context).apply {
            text = "0%"
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_SECONDARY_TEXT)
            gravity = Gravity.END
            setPadding(0, dp(context, 8), 0, 0)
        }
        root.addView(pctTv)

        d.setContentView(root)
        d.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.setDimAmount(0.85f)
            val wlp = WindowManager.LayoutParams().apply {
                copyFrom(win.attributes)
                width = (context.resources.displayMetrics.widthPixels * 0.90).toInt()
                height = WindowManager.LayoutParams.WRAP_CONTENT
            }
            win.attributes = wlp
        }
        d.show()
        return OledProgressDialog(d, msgTv, pb, pctTv, context)
    }

    @JvmStatic
    fun copyToClipboard(context: Context, label: String, text: String, toastMessage: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Handle returned by [createCollapsibleCardHandle] so screens can wire Expand All / Collapse All.
     */
    class CollapsibleSection(
        val card: LinearLayout,
        private val contentContainer: View,
        private val divider: View,
        private val arrow: ImageView,
        private val onExpand: Runnable?
    ) {
        var onToggle: ((Boolean) -> Unit)? = null

        fun isExpanded(): Boolean = contentContainer.visibility == View.VISIBLE

        fun setExpanded(expanded: Boolean, animate: Boolean = true) {
            val currently = isExpanded()
            if (expanded == currently) return
            contentContainer.visibility = if (expanded) View.VISIBLE else View.GONE
            divider.visibility = if (expanded) View.VISIBLE else View.GONE
            val targetRot = if (expanded) 180f else 0f
            if (animate) arrow.animate().rotation(targetRot).setDuration(180).start()
            else arrow.rotation = targetRot
            onToggle?.invoke(expanded)
            if (expanded) onExpand?.run()
        }

        fun toggle() = setExpanded(!isExpanded(), animate = true)
    }

    @JvmStatic
    @JvmOverloads
    fun createCollapsibleCardHandle(
        context: Context,
        titleText: String,
        subtitleText: String,
        contentContainer: View,
        initiallyExpanded: Boolean,
        compact: Boolean = false,
        onExpand: Runnable? = null
    ): CollapsibleSection {
        val vPad = dp(context, if (compact) 11 else 14)
        val hPad = dp(context, if (compact) 14 else 16)
        val cardView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = borderedRoundedDrawable(card(context), borderColor(context), dp(context, 1), dp(context, 12))
            setPadding(hPad, vPad, hPad, vPad)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(context, if (compact) 8 else 14)
            }
        }

        val arrow = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_down)
            setColorFilter(secondaryText(context))
            rotation = if (initiallyExpanded) 180f else 0f
            contentDescription = if (initiallyExpanded) "Collapse section" else "Expand section"
        }

        lateinit var section: CollapsibleSection
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(context, 36)
            contentDescription = titleText

            val titleCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = titleText
                    textSize = if (compact) 12.5f else 13.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(primaryText(context))
                })
                if (subtitleText.isNotEmpty()) {
                    addView(TextView(context).apply {
                        text = subtitleText
                        textSize = 10.5f
                        setTextColor(mutedText(context))
                        setPadding(0, dp(context, 2), 0, 0)
                    })
                }
            }
            addView(titleCol, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(context, 8) })

            val arrowSlot = FrameLayout(context).apply {
                background = roundedDrawable(controlBg(context), dp(context, 6))
                addView(arrow, FrameLayout.LayoutParams(dp(context, 16), dp(context, 16)).apply {
                    gravity = Gravity.CENTER
                })
            }
            addView(arrowSlot, LinearLayout.LayoutParams(dp(context, 26), dp(context, 26)))
        }
        cardView.addView(header)

        val divider = createDivider(context, if (compact) 8 else 12).apply {
            setBackgroundColor(dividerColor(context))
            visibility = if (initiallyExpanded) View.VISIBLE else View.GONE
        }
        cardView.addView(divider)

        contentContainer.visibility = if (initiallyExpanded) View.VISIBLE else View.GONE
        cardView.addView(contentContainer)

        section = CollapsibleSection(cardView, contentContainer, divider, arrow, onExpand)
        header.setOnClickListener {
            section.toggle()
            arrow.contentDescription = if (section.isExpanded()) "Collapse section" else "Expand section"
        }
        return section
    }

    /**
     * Canonical screen header bar matching Home & Media Importer (back button, logo, title, monospace tag).
     */
    @JvmStatic
    fun buildScreenHeader(
        context: Context,
        titleText: String,
        tagText: String,
        onBack: Runnable
    ): LinearLayout {
        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg(context))
            setPadding(dp(context, 20), dp(context, 10), dp(context, 20), dp(context, 10))
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnBack = ImageView(context).apply {
            setImageResource(R.drawable.ic_back)
            setColorFilter(primaryText(context))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(context, 7), dp(context, 7), dp(context, 7), dp(context, 7))
            isClickable = true
            isFocusable = true
            contentDescription = "Navigate back"
            background = borderedRoundedDrawable(surfaceElevated(context), borderColor(context), dp(context, 1), dp(context, 10))
            setOnClickListener { onBack.run() }
        }
        row.addView(btnBack, LinearLayout.LayoutParams(dp(context, 36), dp(context, 36)).apply { rightMargin = dp(context, 10) })

        val logo = ImageView(context).apply {
            setImageResource(R.drawable.ic_fishbowl_logo)
            setColorFilter(primaryText(context))
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Fishbowl"
        }
        row.addView(logo, LinearLayout.LayoutParams(dp(context, 24), dp(context, 24)).apply { rightMargin = dp(context, 10) })

        row.addView(TextView(context).apply {
            text = titleText
            textSize = 13.5f
            letterSpacing = 0.12f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(primaryText(context))
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        if (tagText.isNotEmpty()) {
            row.addView(TextView(context).apply {
                text = tagText
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(mutedText(context))
            })
        }
        wrap.addView(row)
        wrap.addView(View(context).apply {
            setBackgroundColor(hairlineColor(context))
            layoutParams = LinearLayout.LayoutParams(-1, dp(context, 1)).apply { topMargin = dp(context, 10) }
        })
        return wrap
    }

    @JvmStatic
    fun createStatusPill(context: Context, text: String, tone: Int): TextView {
        val fg = toneColor(context, tone)
        val bgCol = if (tone == 0) controlBg(context) else colorWithAlpha(fg, if (isDark(context)) 26 else 22)
        val strokeCol = if (tone == 0) borderColor(context) else colorWithAlpha(fg, 120)
        return TextView(context).apply {
            this.text = text
            textSize = 9.5f
            letterSpacing = 0.05f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(fg)
            background = borderedRoundedDrawable(bgCol, strokeCol, dp(context, 1), dp(context, 6))
            setPadding(dp(context, 7), dp(context, 3), dp(context, 7), dp(context, 3))
        }
    }

    @JvmStatic
    fun formatBytes(bytes: Long): String = MediaStorageManager.formatBytes(bytes)

    private fun attachPressScaleAnimation(view: View) {
        view.setOnTouchListener { v, event ->
            if (!v.isEnabled) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(60).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(80).start()
            }
            false
        }
    }
}
