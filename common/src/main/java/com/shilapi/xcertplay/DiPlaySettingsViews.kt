// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Settings view of the approved design: the category sidebar (glass, five equal rows) and the panel with
 * its heading and an inset-grouped list. The rows themselves are built by DiPlayActivity's existing
 * section/toggle/choice/button/label helpers, so every key, default, unit and callback stays where it was.
 */
internal class DiPlaySettingsView(context: Context) : ViewGroup(context) {
    class Category(val title: String, val glyph: DiPlayGlyph, val current: Boolean, val select: () -> Unit)

    private val density = resources.displayMetrics.density
    val sidebar = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        diPlayGlass(DiPlayGlassVariant.SIDEBAR, 32)
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }
    val panel = FrameLayout(context).apply { diPlayGlass(DiPlayGlassVariant.PANEL, 32) }
    private val pane = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(40), dp(30), dp(40), dp(30))
    }
    private val heading = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = false
        overScrollMode = View.OVER_SCROLL_NEVER
    }
    /** Rows go here (the existing builders add their sections to it). */
    val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    init {
        addView(sidebar)
        addView(panel)
        panel.addView(pane, FrameLayout.LayoutParams(-1, -1))
        pane.addView(heading, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(14); marginStart = dp(8) })
        scroll.addView(content, FrameLayout.LayoutParams(-1, -2))
        pane.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    fun setCategories(categories: List<Category>) {
        sidebar.removeAllViews()
        categories.forEachIndexed { index, category ->
            sidebar.addView(DiPlayCategoryRow(context, category.title, category.glyph, category.current).apply {
                setOnClickListener { category.select() }
                setOnKeyListener { _, keyCode, event ->
                    // ↑/↓ move focus between categories; Enter/Center opens one (selecting rebuilds the
                    // page, so it is not done on every arrow press). The ends fall through to focus search.
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    val next = when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> index - 1
                        KeyEvent.KEYCODE_DPAD_DOWN -> index + 1
                        else -> return@setOnKeyListener false
                    }
                    sidebar.getChildAt(next)?.requestFocus() ?: false
                }
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { if (index > 0) topMargin = dp(4) })
        }
    }

    /** `.set-pane h2` (34/700, 48 tall); with [back], the `.diag-head` form (64 back circle + title). */
    fun setHeading(title: String, back: (() -> Unit)? = null) {
        heading.removeAllViews()
        (heading.layoutParams as LinearLayout.LayoutParams).apply {
            height = dp(if (back != null) 64 else 48)
            marginStart = dp(if (back != null) 0 else 8)
        }
        if (back != null) {
            heading.addView(DiPlayRoundButton(context, DiPlayGlyph.CHEVRON_LEFT).apply {
                contentDescription = context.getString(com.shilapi.xcertplay.host.R.string.diplay_b_back)
                setOnClickListener { back() }
            }, LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(16) })
        }
        heading.addView(context.bText(title, 34f, 700, DiPlayB.Label, 0f, -.01f, true), LinearLayout.LayoutParams(0, -2, 1f))
    }

    private var wide = true

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        wide = w / density >= 1000 && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED
        if (wide) {
            val h = MeasureSpec.getSize(heightMeasureSpec)
            val exactH = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
            sidebar.measure(MeasureSpec.makeMeasureSpec(dp(400), MeasureSpec.EXACTLY), exactH)
            (scroll.layoutParams as LinearLayout.LayoutParams).apply { height = 0; weight = 1f }
            panel.measure(MeasureSpec.makeMeasureSpec(max(0, w - dp(424)), MeasureSpec.EXACTLY), exactH)
            setMeasuredDimension(w, h)
        } else {
            val exactW = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
            sidebar.measure(exactW, MeasureSpec.makeMeasureSpec(dp(12 * 2 + 5 * 64 + 4 * 4), MeasureSpec.EXACTLY))
            (scroll.layoutParams as LinearLayout.LayoutParams).apply { height = -2; weight = 0f }
            panel.measure(exactW, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            setMeasuredDimension(w, sidebar.measuredHeight + dp(16) + panel.measuredHeight)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        sidebar.layout(0, 0, sidebar.measuredWidth, sidebar.measuredHeight)
        if (wide) {
            panel.layout(dp(424), 0, dp(424) + panel.measuredWidth, panel.measuredHeight)
        } else {
            val y = sidebar.measuredHeight + dp(16)
            panel.layout(0, y, panel.measuredWidth, y + panel.measuredHeight)
        }
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/** `.cat`: glyph + label; current = fill-1 with highlight, semibold, glyph in blue text. */
internal class DiPlayCategoryRow(context: Context, title: String, private val glyph: DiPlayGlyph, current: Boolean) :
    Button(context) {
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val current = current

    init {
        text = title
        isAllCaps = false
        background = null
        diPlayText(25f, if (current) 600 else 500, DiPlayB.Label)
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        setPadding(dp(20 + 30 + 16), 0, dp(20), 0)
        isSelected = current
        if (Build.VERSION.SDK_INT >= 21) stateListAnimator = null
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        val r = 22 * density
        val color = when {
            current -> DiPlayB.Fill1
            isPressed -> DiPlayB.Fill3
            else -> Color.TRANSPARENT
        }
        if (Color.alpha(color) > 0) {
            fill.color = color
            canvas.drawRoundRect(rect, r, r, fill)
            if (current) DiPlayB.drawTopHighlight(canvas, rect, r, Color.argb(20, 255, 255, 255), density)
        }
        val s = 30 * density
        canvas.drawDiPlayGlyph(glyph, 20 * density, (height - s) / 2, s, 2f, if (current) DiPlayB.BlueText else DiPlayB.Label2)
        super.onDraw(canvas)
        if (isFocused && !isInTouchMode) DiPlayB.drawFocusRing(canvas, rect, r, density)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isSelected = current
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/** `.set-pane` section caption shown above a group when a category has more than one group. */
internal fun Context.diPlayGroupCaption(title: String): TextView =
    bText(title, 22f, 600, DiPlayB.Label2, 1.4f).apply {
        setPadding(dpB(8), 0, dpB(8), dpB(10))
    }

/**
 * `.rows`: one rounded fill-3 group (radius 24, padding-left 28) whose rows are separated by hairlines
 * inset from the leading edge. Spacer views from the old card layout are dropped.
 */
internal class DiPlayGroup(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DiPlayB.Fill3 }
    private val line = Paint().apply { color = DiPlayB.Separator }
    private val rect = RectF()

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        setPadding(dp(28), 0, 0, 0)
    }

    override fun addView(child: View, index: Int, params: ViewGroup.LayoutParams) {
        if (child.tag == SPACER) return
        val lp = (params as? LayoutParams) ?: LayoutParams(params)
        lp.topMargin = 0
        lp.bottomMargin = 0
        if (lp.width != 0) lp.width = -1
        super.addView(child, index, lp)
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        val r = 24 * density
        canvas.drawRoundRect(rect, r, r, bg)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        // .row + .row { border-top: 1px solid separator } — drawn over the rows, from the inset edge
        var previousVisible = false
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            if (previousVisible) canvas.drawRect(paddingLeft.toFloat(), child.top.toFloat(), width.toFloat(), child.top + density, line)
            previousVisible = true
        }
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()

    companion object {
        const val SPACER = "diplay-spacer"
    }
}

/** `.row`: min-height 96, padding 10 20 10 0, gap 28 — text column (label 25/500, desc 21) + trailing control. */
internal class DiPlayRow(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    val label = context.bText("", 25f, 500, DiPlayB.Label, 1.3f)
    val desc = context.bText("", 21f, 400, DiPlayB.Label2, 1.35f).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(96)
        setPadding(0, dp(10), dp(20), dp(10))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            addView(label)
            addView(desc, LayoutParams(-1, -2).apply { topMargin = dp(3) })
        }, LayoutParams(0, -2, 1f))
    }

    fun bind(title: String, description: String?) {
        label.text = title
        desc.text = description.orEmpty()
        desc.visibility = if (description.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    fun addTrailing(view: View, params: LayoutParams = LayoutParams(-2, -2)) {
        params.marginStart = dp(28)
        addView(view, params)
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/**
 * iOS 26/27 switch (`.switch` 92×64: track 80×40 at 6,12 r20; knob 46×32 at 10,16 r16, +26 when on;
 * green when on). A CompoundButton, so checked state, listeners and accessibility stay the platform's.
 */
internal class DiPlaySwitch(context: Context) : CompoundButton(context) {
    private val density = resources.displayMetrics.density
    private val reduced = DiPlayB.reducedMotion(context)
    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.argb(15, 0, 0, 0); strokeWidth = density
    }
    private val shadowPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()
    private var position = 0f
    private var animator: ValueAnimator? = null

    init {
        // API 18 can leave this custom CompoundButton non-clickable even with a checked listener.
        isClickable = true
        background = null
        text = ""
        buttonDrawableCompat()
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        setPadding(0, 0, 0, 0)
        position = if (isChecked) 1f else 0f
    }

    private fun buttonDrawableCompat() = setButtonDrawable(android.R.color.transparent)

    override fun setChecked(checked: Boolean) {
        val changed = checked != isChecked
        super.setChecked(checked)
        @Suppress("SENSELESS_COMPARISON")
        if (rect == null) return   // TextView's constructor runs before this class is initialised
        if (!changed) return
        val target = if (checked) 1f else 0f
        animator?.cancel()
        if (reduced || windowToken == null) { position = target; invalidate(); return }
        val start = position
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400
            interpolator = DiPlayB.Spring
            addUpdateListener { position = start + (target - start) * (it.animatedValue as Float); invalidate() }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(dp(92), dp(64))

    override fun onDraw(canvas: Canvas) {
        val u = density
        val on = position.coerceIn(0f, 1f)
        track.color = blend(Color.argb(107, 120, 120, 128), DiPlayB.Green, on)
        rect.set(6 * u, 12 * u, 86 * u, 52 * u)
        canvas.drawRoundRect(rect, 20 * u, 20 * u, track)
        val x = (10 + 26 * position) * u
        val (shadow, margin) = DiPlayB.softShadow((46 * u).roundToInt(), (32 * u).roundToInt(), 16 * u, 2 * u, 6 * u, 0f, .28f)
        canvas.drawBitmap(shadow, x - margin, 16 * u - margin, shadowPaint)
        rect.set(x, 16 * u, x + 46 * u, 48 * u)
        canvas.drawRoundRect(rect, 16 * u, 16 * u, knob)
        canvas.drawRoundRect(rect, 16 * u, 16 * u, edge)
        if (isFocused && !isInTouchMode) {
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            DiPlayB.drawFocusRing(canvas, rect, 32 * u, u)
        }
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        alpha = if (isEnabled) 1f else .42f
    }

    override fun onInitializeAccessibilityEvent(event: AccessibilityEvent) {
        super.onInitializeAccessibilityEvent(event)
        event.className = android.widget.Switch::class.java.name
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Switch::class.java.name
    }

    private fun blend(a: Int, b: Int, t: Float): Int = Color.argb(
        (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * t).roundToInt(),
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).roundToInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).roundToInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).roundToInt(),
    )

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/**
 * `.seg`: fill-2 track (padding 4, radius 30, 60 tall), options radius 26, padding 0 22, 23/500, min 112;
 * the selected option is rgba(124,124,130,.62), semibold, with a highlight and a small shadow.
 */
internal class DiPlaySegmented(
    context: Context,
    private val labels: List<String>,
    selected: Int,
    private val choose: (Int) -> Unit,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DiPlayB.Fill2 }
    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(158, 124, 124, 130) }
    private val shadowPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()
    var selected = selected
        private set
    val buttons: List<Button>

    init {
        orientation = HORIZONTAL
        setWillNotDraw(false)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        buttons = labels.mapIndexed { index, label ->
            Button(context).apply {
                text = label
                isAllCaps = false
                background = null
                setSingleLine(true)
                minHeight = 0; minimumHeight = 0
                minWidth = dp(112); minimumWidth = dp(112)
                setPadding(dp(22), 0, dp(22), 0)
                gravity = Gravity.CENTER
                if (Build.VERSION.SDK_INT >= 21) stateListAnimator = null
                setOnClickListener { if (index != this@DiPlaySegmented.selected) choose(index) }
                setOnKeyListener { _, keyCode, event ->
                    // ←/→ move focus between segments; Enter/Center chooses (choosing saves, or asks to
                    // reconnect a live session, so it never happens on an arrow press). Ends fall through.
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    val next = when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> index - 1
                        KeyEvent.KEYCODE_DPAD_RIGHT -> index + 1
                        else -> return@setOnKeyListener false
                    }
                    buttonsRef().getOrNull(next)?.requestFocus() ?: false
                }
            }.also { addView(it, LayoutParams(-2, -1)) }
        }
        paint()
    }

    private fun buttonsRef() = buttons

    fun select(index: Int) {
        selected = index
        paint()
        invalidate()
    }

    private fun paint() {
        buttons.forEachIndexed { i, b ->
            b.diPlayText(23f, if (i == selected) 600 else 500, DiPlayB.Label)
            b.isSelected = i == selected
            b.isFocusable = true
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(dp(60), MeasureSpec.EXACTLY))
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, 30 * density, 30 * density, trackPaint)
        val b = buttons.getOrNull(selected) ?: return
        rect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        val r = 26 * density
        // 0 3px 8px -3px rgba(0,0,0,.45)
        val (shadow, margin) = DiPlayB.softShadow(rect.width().roundToInt(), rect.height().roundToInt(), r,
            3 * density, 8 * density, -3 * density, .45f)
        canvas.drawBitmap(shadow, rect.left - margin, rect.top - margin, shadowPaint)
        canvas.drawRoundRect(rect, r, r, selPaint)
        DiPlayB.drawTopHighlight(canvas, rect, r, Color.argb(51, 255, 255, 255), density)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        for (b in buttons) if (b.isFocused && !isInTouchMode) {
            rect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            DiPlayB.drawFocusRing(canvas, rect, 26 * density, density)
        }
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/**
 * `button.row`: a full-width row Button (label 25/500; the old "title · value" text keeps its value in
 * label-2) with the chevron (22, stroke 2.4, label-3). [emphasis] is the previous primary button: the
 * label turns blue text instead of becoming a filled pill inside the list.
 */
internal class DiPlayNavRow(context: Context, emphasis: Boolean) : Button(context) {
    private val density = resources.displayMetrics.density
    private val press = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(13, 255, 255, 255) }
    private val labelColor = if (emphasis) DiPlayB.BlueText else DiPlayB.Label

    init {
        isAllCaps = false
        background = null
        diPlayText(25f, if (emphasis) 600 else 500, labelColor)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        minHeight = dp(96); minimumHeight = dp(96); minWidth = 0; minimumWidth = 0
        setPadding(0, dp(10), dp(20 + 22 + 16), dp(10))
        if (Build.VERSION.SDK_INT >= 21) stateListAnimator = null
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        val value = text?.toString()
        val split = value?.indexOf(" · ") ?: -1
        if (value != null && split > 0) {
            val spanned = SpannableString(value)
            spanned.setSpan(ForegroundColorSpan(DiPlayB.Label2), split, value.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            super.setText(spanned, type)
        } else super.setText(text, type)
    }

    override fun onDraw(canvas: Canvas) {
        if (isPressed) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), press)
        super.onDraw(canvas)
        val s = 22 * density
        canvas.drawDiPlayGlyph(DiPlayGlyph.CHEVRON_RIGHT, width - dp(20) - s, (height - s) / 2, s, 2.4f, DiPlayB.Label3)
        if (isFocused && !isInTouchMode) DiPlayB.drawFocusRing(canvas, RectF(0f, 0f, width.toFloat(), height.toFloat()), 0f, density)
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        alpha = if (isEnabled) 1f else .42f
        invalidate()
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/** Caption/notice row inside a group (`.row-desc` style), e.g. status text the old card showed as a label. */
internal fun Context.diPlayNote(text: String, color: Int): TextView =
    bText(text, 21f, 400, color, 1.4f).apply {
        setPadding(0, dpB(14), dpB(20), dpB(14))
        minHeight = 0
    }
