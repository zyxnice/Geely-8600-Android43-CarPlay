// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.animation.TimeInterpolator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.LineHeightSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.TextView
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Tokens of the approved mac-b-refined design (styles.css :root). Design px map 1:1 to dp on the 160dpi
 * head unit and font px to sp, so every number below is copied from the CSS without conversion.
 */
internal object DiPlayB {
    val Label = Color.rgb(0xf5, 0xf5, 0xf7)
    val Label2 = Color.rgb(0xc2, 0xc3, 0xca)
    val Label3 = Color.rgb(0x8f, 0x91, 0x99)
    val Fill1 = Color.argb(102, 120, 120, 128)     // .40
    val Fill1Hover = Color.argb(122, 130, 130, 138) // .48
    val Fill2 = Color.argb(66, 118, 118, 128)      // .26
    val Fill3 = Color.argb(43, 118, 118, 128)      // .17
    val Separator = Color.argb(28, 255, 255, 255)  // .11
    val Blue = Color.rgb(0x00, 0x71, 0xe3)
    val BlueHover = Color.rgb(0x0a, 0x7f, 0xf0)
    val OnBlue = Color.WHITE
    val BlueText = Color.rgb(0x5e, 0xb1, 0xff)
    val Green = Color.rgb(0x30, 0xd1, 0x58)
    val GreenText = Color.rgb(0x5f, 0xe0, 0x7f)
    val Orange = Color.rgb(0xff, 0x9f, 0x0a)
    val OrangeText = Color.rgb(0xff, 0xb6, 0x48)
    val Red = Color.rgb(0xff, 0x45, 0x3a)
    val RedText = Color.rgb(0xff, 0x8c, 0x84)
    val Focus = Color.rgb(0x6c, 0xb8, 0xff)
    val SolidPanel = Color.rgb(0x1c, 0x1c, 0x1f)
    val SolidControl = Color.rgb(0x2a, 0x2a, 0x2e)
    val SolidTileOn = Color.rgb(0x36, 0x36, 0x3b)
    val SolidLine = Color.argb(41, 255, 255, 255)  // .16
    /** Behind the environment while it decodes (body #0b0b0d / env base). */
    val Ground = Color.rgb(0x0e, 0x0f, 0x12)

    /** --ease-out cubic-bezier(.22,1,.36,1) and --spring cubic-bezier(.34,1.3,.64,1). */
    val EaseOut: TimeInterpolator = CubicBezier(.22f, 1f, .36f, 1f)
    val Spring: TimeInterpolator = CubicBezier(.34f, 1.3f, .64f, 1f)

    /** prefers-reduced-motion: the system "animator duration scale" set to off. */
    fun reducedMotion(context: Context): Boolean = runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    /**
     * Focus ring (`outline: 4px solid var(--focus)`). Drawn inside the control's own bounds
     * (CSS outline-offset -4) because Android clips a child's drawing to its parent; documented deviation
     * for the controls whose web offset is +4.
     */
    fun drawFocusRing(canvas: Canvas, bounds: RectF, radius: Float, density: Float) {
        focusPaint.strokeWidth = 4 * density
        val inset = 2 * density
        focusRect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
        val r = max(0f, radius - inset)
        canvas.drawRoundRect(focusRect, r, r, focusPaint)
    }

    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Focus }
    private val focusRect = RectF()
    private val highlightPath = Path().apply { fillType = Path.FillType.EVEN_ODD }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val highlightRect = RectF()

    /** `box-shadow: inset 0 1px 0 <color>`: the 1px band between a rounded rect and itself moved down 1px. */
    fun drawTopHighlight(canvas: Canvas, rect: RectF, radius: Float, color: Int, density: Float) {
        if (Color.alpha(color) == 0) return
        highlightPath.reset()
        highlightPath.addRoundRect(rect, radius, radius, Path.Direction.CW)
        highlightRect.set(rect.left, rect.top + density, rect.right, rect.bottom + density)
        highlightPath.addRoundRect(highlightRect, radius, radius, Path.Direction.CW)
        highlightPaint.color = color
        canvas.save()
        canvas.clipRect(rect.left, rect.top, rect.right, rect.centerY())
        canvas.drawPath(highlightPath, highlightPaint)
        canvas.restore()
    }

    // ---------------------------------------------------------------- small soft shadows

    private val shadowCache = LinkedHashMap<String, Bitmap>(8, .75f, true)

    /**
     * Small CSS drop shadows (tab thumb, segmented selection, switch knob) as cached ALPHA_8 bitmaps:
     * BlurMaskFilter is software-only before API 28, so it is rasterised once instead of per frame.
     * Returns the bitmap and its margin; draw it at (left - margin, top - margin).
     */
    fun softShadow(w: Int, h: Int, radius: Float, dy: Float, blur: Float, spread: Float, alpha: Float): Pair<Bitmap, Int> {
        val margin = (blur * 1.5f + kotlin.math.abs(dy) + 1).roundToInt()
        val key = "$w|$h|$radius|$dy|$blur|$spread|$alpha"
        val bitmap = shadowCache.getOrPut(key) {
            Bitmap.createBitmap(w + 2 * margin, h + 2 * margin, Bitmap.Config.ALPHA_8).also { bmp ->
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb((alpha * 255).roundToInt(), 0, 0, 0)
                    val sigma = blur / 2f
                    if (sigma > .5f) maskFilter = BlurMaskFilter((sigma - .5f) / .57735f, BlurMaskFilter.Blur.NORMAL)
                }
                val r = max(0f, radius + spread)
                Canvas(bmp).drawRoundRect(RectF(margin - spread, margin - spread + dy, margin + w + spread,
                    margin + h + spread + dy), r, r, paint)
            }
        }
        shadowCache.trimLru(12)
        return bitmap to margin
    }
}

/** CSS cubic-bezier timing function (Newton + bisection on x, as browsers evaluate it). */
internal class CubicBezier(private val x1: Float, private val y1: Float, private val x2: Float, private val y2: Float) :
    TimeInterpolator {
    private fun bx(t: Float) = ((1 - 3 * x2 + 3 * x1) * t + (3 * x2 - 6 * x1)) * t * t + 3 * x1 * t
    private fun by(t: Float) = ((1 - 3 * y2 + 3 * y1) * t + (3 * y2 - 6 * y1)) * t * t + 3 * y1 * t
    private fun dx(t: Float) = 3 * (1 - 3 * x2 + 3 * x1) * t * t + 2 * (3 * x2 - 6 * x1) * t + 3 * x1

    override fun getInterpolation(input: Float): Float {
        if (input <= 0f) return 0f
        if (input >= 1f) return 1f
        var t = input
        repeat(8) {
            val err = bx(t) - input
            if (kotlin.math.abs(err) < 1e-5f) return by(t)
            val d = dx(t)
            if (kotlin.math.abs(d) < 1e-6f) return@repeat
            t -= err / d
        }
        var lo = 0f
        var hi = 1f
        t = input
        repeat(30) {
            val x = bx(t)
            if (kotlin.math.abs(x - input) < 1e-5f) return by(t)
            if (x < input) lo = t else hi = t
            t = (lo + hi) / 2
        }
        return by(t)
    }
}

/**
 * Font weights. Typeface.create(family, weight, italic) is API 28; on the API 18 head unit the platform
 * has Roboto regular/bold (+ the CJK fallback), and API 21–27 add sans-serif-medium. 500/600 therefore
 * render as medium on 21–27 and as regular (500) / bold (600, 700) on 18–20 — a documented glyph
 * difference from the approved Chrome rendering, not a layout difference (sizes and line boxes are fixed).
 */
internal object DiPlayType {
    private val cache = HashMap<Int, Typeface>()

    fun face(weight: Int): Typeface = cache.getOrPut(weight) {
        when {
            Build.VERSION.SDK_INT >= 28 -> Typeface.create(Typeface.DEFAULT, weight, false)
            Build.VERSION.SDK_INT >= 21 -> when {
                weight >= 700 -> Typeface.create("sans-serif", Typeface.BOLD)
                weight >= 500 -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
                else -> Typeface.create("sans-serif", Typeface.NORMAL)
            }
            else -> if (weight >= 600) Typeface.create("sans-serif", Typeface.BOLD)
                else Typeface.create("sans-serif", Typeface.NORMAL)
        }
    }
}

/**
 * CSS line-height: every line box is exactly [heightPx], with the glyphs' ascent+descent centred in it
 * (half-leading), plus [extraTopPx] above the first line of the span (a flex `gap`).
 */
internal class DiPlayLineHeightSpan(private val heightPx: Int, private val extraTopPx: Int = 0) : LineHeightSpan {
    override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int,
                              fm: Paint.FontMetricsInt) {
        val content = fm.descent - fm.ascent
        val extra = heightPx - content
        val above = extra / 2
        fm.ascent -= above
        fm.descent += extra - above
        if (extraTopPx > 0 && text is Spanned && start == text.getSpanStart(this)) fm.ascent -= extraTopPx
        fm.top = fm.ascent
        fm.bottom = fm.descent
    }
}

/** Applies size/weight/colour/line-height/tracking of one CSS text rule to [view]. */
internal fun TextView.diPlayText(
    sizeSp: Float,
    weight: Int = 400,
    color: Int = DiPlayB.Label,
    lineHeight: Float = 0f,
    trackingEm: Float = 0f,
) {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    typeface = DiPlayType.face(weight)
    setTextColor(color)
    includeFontPadding = false
    if (Build.VERSION.SDK_INT >= 21) letterSpacing = trackingEm
    (this as? DiPlayTextView)?.lineHeightMultiplier = lineHeight
}

/** TextView whose text always carries the CSS line box ([lineHeightMultiplier] × font size). */
internal open class DiPlayTextView(context: Context) : TextView(context) {
    var lineHeightMultiplier: Float = 0f
        set(value) { field = value; text = text?.toString() }

    init {
        includeFontPadding = false
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        val multiplier = lineHeightMultiplier  // 0 while TextView's own constructor runs
        if (multiplier <= 0f || text == null || text.isEmpty()) return super.setText(text, type)
        val height = (textSize * multiplier).roundToInt()
        val spanned = SpannableString(text)
        spanned.setSpan(DiPlayLineHeightSpan(height), 0, spanned.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        super.setText(spanned, type)
    }

    override fun setTextSize(unit: Int, size: Float) {
        super.setTextSize(unit, size)
        if (lineHeightMultiplier > 0f) text = text?.toString()
    }
}

internal fun Context.bText(
    value: CharSequence,
    sizeSp: Float,
    weight: Int = 400,
    color: Int = DiPlayB.Label,
    lineHeight: Float = 1.4f,
    trackingEm: Float = 0f,
    singleLine: Boolean = false,
): DiPlayTextView = DiPlayTextView(this).apply {
    diPlayText(sizeSp, weight, color, lineHeight, trackingEm)
    if (singleLine) {
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
    }
    text = value
}

internal enum class DiPlayPillKind { PRIMARY, SECONDARY, PLAIN, SMALL }

/**
 * `.btn` pill (primary blue / secondary fill-1 / plain / `.btn-s`): a real Button, so its text stays the
 * string resource tests and accessibility read; the glyph is a compound drawable with the CSS 10px gap.
 */
internal class DiPlayPillButton(context: Context, kind: DiPlayPillKind, glyph: DiPlayGlyph? = null) : Button(context) {
    private val density = resources.displayMetrics.density
    private val reduced = DiPlayB.reducedMotion(context)
    var kind: DiPlayPillKind = kind
        set(value) { field = value; style() }
    var glyph: DiPlayGlyph? = glyph
        set(value) { field = value; style() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    // declared before init: style() (called from init) sets it, a later initializer would reset it to 0
    private var basePad = 0

    init {
        isAllCaps = false
        gravity = Gravity.CENTER
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        if (Build.VERSION.SDK_INT >= 21) stateListAnimator = null
        background = object : Drawable() {
            override fun draw(canvas: Canvas) = drawPill(canvas)
            override fun isStateful() = true
            override fun onStateChange(state: IntArray) = true.also { invalidateSelf() }
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: ColorFilter?) = Unit
            @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
        style()
    }

    private val small get() = kind == DiPlayPillKind.SMALL
    val heightDp: Int get() = if (small) 60 else 72

    private fun style() {
        val (size, padH, minW) = when (kind) {
            DiPlayPillKind.SMALL -> Triple(24f, 28, 120)
            DiPlayPillKind.PLAIN -> Triple(26f, 24, 0)
            else -> Triple(26f, 36, 184)
        }
        diPlayText(size, 600, if (kind == DiPlayPillKind.PRIMARY) DiPlayB.OnBlue
            else if (kind == DiPlayPillKind.PLAIN) DiPlayB.Label2 else DiPlayB.Label)
        basePad = dp(padH)
        setPadding(basePad, 0, basePad, 0)
        minWidth = dp(minW)
        minimumWidth = dp(minW)
        minHeight = dp(heightDp)
        minimumHeight = dp(heightDp)
        val icon = glyph?.let { DiPlayGlyphDrawable(it, dp(28), 2.2f, currentTextColor) }
        icon?.setBounds(0, 0, dp(28), dp(28))
        setCompoundDrawables(icon, null, null, null)
        compoundDrawablePadding = dp(10)
        invalidate()
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        val target = if (isPressed && isEnabled && !reduced) .96f else 1f
        if (scaleX != target) animate().scaleX(target).scaleY(target).setDuration(300)
            .setInterpolator(DiPlayB.Spring).start()
        val color = when {
            kind == DiPlayPillKind.PLAIN && isPressed -> DiPlayB.Label
            kind == DiPlayPillKind.PLAIN -> DiPlayB.Label2
            kind == DiPlayPillKind.PRIMARY -> DiPlayB.OnBlue
            else -> DiPlayB.Label
        }
        if (currentTextColor != color) {
            setTextColor(color)
            (compoundDrawables[0] as? DiPlayGlyphDrawable)?.color = color
        }
        alpha = if (isEnabled) 1f else .42f
    }

    private fun drawPill(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        val r = height / 2f
        val hot = isPressed
        val color = when (kind) {
            DiPlayPillKind.PRIMARY -> if (hot) DiPlayB.BlueHover else DiPlayB.Blue
            DiPlayPillKind.PLAIN -> if (hot) DiPlayB.Fill3 else Color.TRANSPARENT
            else -> if (hot) DiPlayB.Fill1Hover else DiPlayB.Fill1
        }
        if (Color.alpha(color) > 0) {
            fill.color = color
            canvas.drawRoundRect(rect, r, r, fill)
        }
        when (kind) {
            DiPlayPillKind.PRIMARY -> DiPlayB.drawTopHighlight(canvas, rect, r, Color.argb(56, 255, 255, 255), density)
            DiPlayPillKind.SECONDARY, DiPlayPillKind.SMALL ->
                DiPlayB.drawTopHighlight(canvas, rect, r, Color.argb(20, 255, 255, 255), density)
            DiPlayPillKind.PLAIN -> Unit
        }
        if (isFocused && !isInTouchMode) DiPlayB.drawFocusRing(canvas, rect, r, density)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (glyph != null) {
            // .btn is inline-flex + justify-content:center: the glyph and the label are centred together
            // inside min-width. A Button pins the drawable to the padding edge, so the padding is made
            // symmetric around the content instead (set only when it changes, so no relayout loop).
            val content = dp(28) + compoundDrawablePadding + kotlin.math.ceil(paint.measureText(text.toString())).toInt()
            val natural = max(minWidth, 2 * basePad + content)
            val width = View.resolveSize(natural, widthMeasureSpec)
            val side = if (width >= 2 * basePad + content) (width - content) / 2 else basePad
            if (paddingLeft != side || paddingRight != side) setPadding(side, 0, side, 0)
        }
        super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(dp(heightDp), View.MeasureSpec.EXACTLY))
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

internal fun Context.dpB(value: Float): Int = (value * resources.displayMetrics.density + .5f).toInt()
internal fun Context.dpB(value: Int): Int = dpB(value.toFloat())

/**
 * Evicts the eldest entries of an access-ordered map. The caches use a plain LinkedHashMap instead of an
 * anonymous subclass overriding removeEldestEntry: Kotlin gives such a subclass bridge methods to the
 * API 24 Map defaults (getOrDefault, remove(key, value)), references API 18 cannot resolve.
 */
internal fun <K, V> LinkedHashMap<K, V>.trimLru(max: Int) {
    val iterator = entries.iterator()
    while (size > max && iterator.hasNext()) {
        iterator.next()
        iterator.remove()
    }
}
