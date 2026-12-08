// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.SystemClock
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Legacy palette, kept for the opt-in advanced diagnostics panel and dialogs; mapped onto the B tokens.
internal val DiPlayBackground = DiPlayB.Ground
internal val DiPlaySurface = DiPlayB.SolidPanel
internal val DiPlayBorder = Color.rgb(58, 58, 62)
internal val DiPlayAccent = DiPlayB.BlueText
internal val DiPlayText = DiPlayB.Label
internal val DiPlayMuted = DiPlayB.Label2

internal fun Context.diPlayDp(value: Int): Int = (value * resources.displayMetrics.density + .5f).toInt()

// Let larger text move to the compact layout before a label runs out of room.
internal fun Context.diPlayLayoutWidth(): Float =
    resources.configuration.screenWidthDp / resources.configuration.fontScale.coerceAtLeast(1f)

internal fun Context.diPlayColumn() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
}

internal fun Context.diPlayRow() = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
}

internal fun Context.diPlayCard(color: Int, border: Int) = GradientDrawable().apply {
    setColor(color)
    setStroke(diPlayDp(1), border)
    cornerRadius = diPlayDp(20).toFloat()
}

internal fun Context.diPlayLabel(value: CharSequence, size: Float, color: Int, bold: Boolean = false) =
    TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        typeface = DiPlayType.face(if (bold) 600 else 400)
    }

/** PLAIN is the design's text-only `.btn-plain`; the rest keep their previous call sites. */
internal enum class DiPlayButtonStyle { NORMAL, SELECTED, PRIMARY, DISCONNECT, PLAIN }

/** Legacy rectangular button for the advanced diagnostics panel, recoloured with the B tokens. */
internal fun Context.diPlayButton(
    title: CharSequence,
    style: DiPlayButtonStyle = DiPlayButtonStyle.NORMAL,
    click: () -> Unit,
) = Button(this).apply {
    val (fill, foreground) = when (style) {
        DiPlayButtonStyle.NORMAL, DiPlayButtonStyle.PLAIN -> DiPlayB.SolidControl to DiPlayB.Label
        DiPlayButtonStyle.SELECTED -> Color.rgb(28, 52, 82) to DiPlayB.BlueText
        DiPlayButtonStyle.PRIMARY -> DiPlayB.Blue to DiPlayB.OnBlue
        DiPlayButtonStyle.DISCONNECT -> DiPlayB.SolidControl to DiPlayB.RedText
    }
    background = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), diPlayCard(DiPlayB.SolidTileOn, DiPlayB.SolidLine))
        addState(intArrayOf(android.R.attr.state_focused), diPlayCard(fill, DiPlayB.Focus))
        addState(intArrayOf(), diPlayCard(fill, if (style == DiPlayButtonStyle.SELECTED) DiPlayB.Blue else DiPlayB.SolidLine))
    }
    setTextColor(ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(DiPlayB.Label3, foreground),
    ))
    text = title
    isAllCaps = false
    textSize = 17f
    typeface = DiPlayType.face(600)
    minHeight = diPlayDp(52)
    minimumHeight = diPlayDp(52)
    minWidth = 0
    minimumWidth = 0
    setPadding(diPlayDp(12), diPlayDp(6), diPlayDp(12), diPlayDp(6))
    if (Build.VERSION.SDK_INT >= 21) stateListAnimator = null
    isSelected = style == DiPlayButtonStyle.SELECTED
    setOnClickListener { click() }
}

internal fun Context.diPlayIconTile(resource: Int, inset: Int) = ImageView(this).apply {
    setImageResource(resource)
    setColorFilter(DiPlayB.Label2)
    val padding = diPlayDp(inset)
    setPadding(padding, padding, padding, padding)
    background = diPlayCard(DiPlayB.SolidControl, DiPlayB.SolidLine)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/** The B top bar (brand · 连接/设置 segmented tabs · 车机主页). Name kept for the existing callers. */
internal fun Context.diPlayPageHeader(
    connectionSelected: Boolean,
    @Suppress("UNUSED_PARAMETER") settingsSelected: Boolean,
    onConnection: () -> Unit,
    onSettings: () -> Unit,
    onCarHome: () -> Unit,
): DiPlayTopBar = DiPlayTopBar(this, connectionSelected, onConnection, onSettings, onCarHome)

// ===================================================================================== metrics

/**
 * Frame of the approved canvas. Design px == dp on the 160dpi target. Two approved heights: 590 (OEM bars
 * kept, styles.css `.app`) and 720 (`#stage.full`); between/below them the offsets are interpolated/clamped,
 * so the layout follows the real window instead of the system-bar policy.
 */
internal class DiPlayFrame(val width: Int, val height: Int) {
    private val t = ((height - 590) / 130f).coerceIn(0f, 1f)
    val compact = width < 1000
    val side = if (compact) 16 else 32
    val topbarTop = if (compact) 12 else (18 + 10 * t).roundToInt()
    val bodyTop = if (compact) 12 + 64 + 16 else (104 + 18 * t).roundToInt()
    val bodyBottom = if (compact) 12 else (24 + 10 * t).roundToInt()
}

// ===================================================================================== screen shell

/**
 * Root of a B screen (Host persistent home and DiPlayActivity): environment + shadows (DiPlayGlassShell),
 * the top bar (child 0), the body (child 1) and the toast layer (child 2). While a modal sheet is open the
 * top bar and the body content are inert: touches outside the sheet layer are swallowed and focus cannot
 * leave it (styles/app.js renderPicker sets `inert`).
 */
internal class DiPlayScreenShell(
    context: Context,
    val header: DiPlayTopBar,
) : DiPlayGlassShell(context) {
    private val density = resources.displayMetrics.density
    val body = FrameLayout(context)
    private val toastLayer = DiPlayOverlayLayer(context)
    private val toastView = DiPlayToast(context)
    var modalLayer: View? = null
        private set
    private var content: View? = null

    init {
        setBackgroundColor(Color.TRANSPARENT)
        addView(header)
        addView(body)
        addView(toastLayer)
        toastLayer.addView(toastView, FrameLayout.LayoutParams(-2, dp(56)))
        toastLayer.isClickable = false
        setWillNotDraw(false)
    }

    /** Replaces the body content; compact windows scroll it (wide B layouts fill the body exactly). */
    fun setContent(view: View) {
        content?.let { old -> (old.parent as? ViewGroup)?.removeView(old) }
        val wrapper = DiPlayBodyScroll(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(view, FrameLayout.LayoutParams(-1, -2))
        }
        body.removeAllViews()
        body.addView(wrapper, FrameLayout.LayoutParams(-1, -1))
        content = view
    }

    fun toast(message: CharSequence) = toastView.show(message)

    fun setModal(layer: View?) {
        if (modalLayer === layer) return
        modalLayer = layer
        val inert = layer != null
        header.descendantFocusability = if (inert) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 19) {
            header.importantForAccessibility = if (inert) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
    }

    private val hit = android.graphics.Rect()

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val layer = modalLayer ?: return super.onInterceptTouchEvent(ev)
        if (!layer.isShown) return super.onInterceptTouchEvent(ev)
        layer.getDrawingRect(hit)
        offsetDescendantRectToMyCoords(layer, hit)
        return !hit.contains(ev.x.toInt(), ev.y.toInt())
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = modalLayer?.isShown == true || super.onTouchEvent(event)

    val frame: DiPlayFrame get() = DiPlayFrame((width / density).roundToInt(), (height / density).roundToInt())

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val f = DiPlayFrame((w / density).roundToInt(), (h / density).roundToInt())
        val innerW = max(0, w - 2 * dp(f.side))
        header.measure(MeasureSpec.makeMeasureSpec(innerW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dp(64), MeasureSpec.EXACTLY))
        body.measure(MeasureSpec.makeMeasureSpec(innerW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(max(0, h - dp(f.bodyTop) - dp(f.bodyBottom)), MeasureSpec.EXACTLY))
        toastLayer.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val f = DiPlayFrame(((r - l) / density).roundToInt(), ((b - t) / density).roundToInt())
        val side = dp(f.side)
        header.layout(side, dp(f.topbarTop), side + header.measuredWidth, dp(f.topbarTop) + header.measuredHeight)
        body.layout(side, dp(f.bodyTop), side + body.measuredWidth, dp(f.bodyTop) + body.measuredHeight)
        toastLayer.layout(0, 0, r - l, b - t)
        // .toast { right: 72px; bottom: 14px } relative to the app frame
        val tw = toastView.measuredWidth
        val th = toastView.measuredHeight
        val right = (r - l) - dp(if (f.compact) 16 else 72)
        toastView.layout(right - tw, (b - t) - dp(14) - th, right, (b - t) - dp(14))
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/**
 * Body scroller of [DiPlayScreenShell]. Wide B layouts (≥ 1000 dp, the approved 1920 canvas) are given the
 * body's exact height — their columns fill it and the settings panel scrolls inside itself. A plain
 * ScrollView would measure them with an unbounded height first and push them into the compact stack.
 * Compact windows keep ordinary scrolling.
 */
internal class DiPlayBodyScroll(context: Context) : ScrollView(context) {
    private val density = resources.displayMetrics.density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val child = if (childCount > 0) getChildAt(0) else null
        if (child == null || w / density < 1000 || MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val h = MeasureSpec.getSize(heightMeasureSpec)
        child.measure(MeasureSpec.makeMeasureSpec(max(0, w - paddingLeft - paddingRight), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(max(0, h - paddingTop - paddingBottom), MeasureSpec.EXACTLY))
        setMeasuredDimension(w, h)
    }
}

/** `.toast`: glass control pill, bottom of the right column, auto-hides after 2.8 s. */
internal class DiPlayToast(context: Context) : DiPlayTextView(context) {
    private val reduced = DiPlayB.reducedMotion(context)
    private val hide = Runnable { animateOut() }

    init {
        diPlayText(22f, 500, DiPlayB.Label, 0f)
        gravity = Gravity.CENTER_VERTICAL
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        val pad = (28 * resources.displayMetrics.density).roundToInt()
        setPadding(pad, 0, pad, 0)
        maxWidth = (520 * resources.displayMetrics.density).roundToInt()
        diPlayGlass(DiPlayGlassVariant.CONTROL, 28)
        visibility = View.INVISIBLE
        if (Build.VERSION.SDK_INT >= 19) accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    fun show(message: CharSequence) {
        text = message
        removeCallbacks(hide)
        visibility = View.VISIBLE
        animate().cancel()
        if (reduced) {
            alpha = 1f; translationY = 0f; scaleX = 1f; scaleY = 1f
        } else {
            alpha = 0f
            translationY = 10 * resources.displayMetrics.density
            scaleX = .98f; scaleY = .98f
            animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(500)
                .setInterpolator(DiPlayB.Spring).start()
        }
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
        postDelayed(hide, 2800)
    }

    private fun animateOut() {
        if (reduced) { visibility = View.INVISIBLE; return }
        animate().alpha(0f).setDuration(300).setInterpolator(DiPlayB.EaseOut)
            .withEndAction { visibility = View.INVISIBLE }.start()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(hide)
        super.onDetachedFromWindow()
    }
}

// ===================================================================================== top bar

/** `.topbar`: grid 1fr auto 1fr — brand left, tabs centred, car-home right; 64 px tall. */
internal class DiPlayTopBar(
    context: Context,
    connectionSelected: Boolean,
    private val onConnection: () -> Unit,
    private val onSettings: () -> Unit,
    onCarHome: () -> Unit,
) : ViewGroup(context) {
    private val density = resources.displayMetrics.density
    val brand: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), 0, 0, 0)
        addView(DiPlayBrandMark(context), LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) })
        addView(context.bText(context.getString(R.string.diplay), 29f, 600, DiPlayB.Label, 0f, -.012f, true))
    }
    val tabs = DiPlayTabs(context, connectionSelected, { if (it) onConnection() else onSettings() })
    val home: Button = DiPlayGlassButton(context, DiPlayGlassVariant.CONTROL, 32).apply {
        text = context.getString(R.string.car_home)
        diPlayText(24f, 600, DiPlayB.Label)
        setSingleLine(true)
        val icon = DiPlayGlyphDrawable(DiPlayGlyph.HOME, dp(30), 2f, DiPlayB.Label).apply { setBounds(0, 0, dp(30), dp(30)) }
        setCompoundDrawables(icon, null, null, null)
        compoundDrawablePadding = dp(10)
        setPadding(dp(24), 0, dp(30), 0)
        gravity = Gravity.CENTER
        setOnClickListener { onCarHome() }
    }

    init {
        addView(brand)
        addView(tabs)
        addView(home)
    }

    fun select(connection: Boolean) = tabs.select(connection, animate = true)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = dp(64)
        val tabsW = min(dp(384), max(dp(220), w - dp(200)))
        tabs.measure(MeasureSpec.makeMeasureSpec(tabsW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        val side = max(0, (w - tabsW) / 2)
        home.measure(MeasureSpec.makeMeasureSpec(side, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        brand.measure(MeasureSpec.makeMeasureSpec(side, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST))
        brand.visibility = if (side >= dp(96)) View.VISIBLE else View.INVISIBLE
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        brand.layout(0, (h - brand.measuredHeight) / 2, brand.measuredWidth, (h + brand.measuredHeight) / 2)
        val tx = (w - tabs.measuredWidth) / 2
        tabs.layout(tx, 0, tx + tabs.measuredWidth, h)
        home.layout(w - home.measuredWidth, 0, w, h)
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/** 40×40 app mark (index.html .brand-mark): silver gradient tile, hairline, play glyph, drop shadow. */
internal class DiPlayBrandMark(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.argb(140, 255, 255, 255); strokeWidth = density
    }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x1c, 0x1c, 0x1e) }
    private val shadowPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val path = DiPlaySvgPath.parse("M15.5 12.6v14.8a1 1 0 0 0 1.5.86l12-7.4a1 1 0 0 0 0-1.72l-12-7.4a1 1 0 0 0-1.5.86z")
    private val scaled = Path()
    private var sized = 0

    init { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val u = width / 40f
        if (sized != width) {
            sized = width
            fill.shader = LinearGradient(u, u, u + 38 * u * .7f, 39 * u,
                Color.rgb(0xf2, 0xf2, 0xf5), Color.rgb(0xa9, 0xab, 0xb2), Shader.TileMode.CLAMP)
            path.transform(android.graphics.Matrix().apply { setScale(u, u) }, scaled)
        }
        // filter: drop-shadow(0 4px 8px rgba(0,0,0,.35)) of the tile
        val (shadow, margin) = DiPlayB.softShadow((38 * u).roundToInt(), (38 * u).roundToInt(), 11 * u, 4 * u, 8 * u, 0f, .35f)
        canvas.drawBitmap(shadow, u - margin, u - margin, shadowPaint)
        canvas.drawRoundRect(RectF(u, u, 39 * u, 39 * u), 11 * u, 11 * u, fill)
        canvas.drawRoundRect(RectF(1.5f * u, 1.5f * u, 38.5f * u, 38.5f * u), 10.5f * u, 10.5f * u, rim)
        canvas.drawPath(scaled, glyph)
    }
}

/** A Button on a glass surface: glass background, CSS `button.glass:active { scale(.985) }`. */
internal open class DiPlayGlassButton(context: Context, variant: DiPlayGlassVariant, radius: Int) : Button(context) {
    private val reduced = DiPlayB.reducedMotion(context)
    val glass = diPlayGlass(variant, radius)

    init {
        isAllCaps = false
        includeFontPadding = false
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        if (Build.VERSION.SDK_INT >= 21) stateListAnimator = null
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        val target = if (isPressed && isEnabled && !reduced) .985f else 1f
        if (scaleX != target) animate().scaleX(target).scaleY(target).setDuration(320).setInterpolator(DiPlayB.Spring).start()
    }
}

/** `.tabs`: glass control track 384×64, padding 0 6, sliding thumb (spring .5s) behind two tab buttons. */
internal class DiPlayTabs(
    context: Context,
    private var connection: Boolean,
    private val choose: (connection: Boolean) -> Unit,
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val reduced = DiPlayB.reducedMotion(context)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(38, 255, 255, 255) }
    private val shadowPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val thumb = RectF()
    private var thumbX = 0f   // 0 = connection, 1 = settings
    val connectionTab: Button = tab(R.string.diplay_connection_tab, true)
    val settingsTab: Button = tab(R.string.settings, false)

    init {
        diPlayGlass(DiPlayGlassVariant.CONTROL, 32)
        setWillNotDraw(false)
        setPadding(dp(6), 0, dp(6), 0)
        val row = LinearLayout(context)
        row.addView(connectionTab, LinearLayout.LayoutParams(0, -1, 1f))
        row.addView(settingsTab, LinearLayout.LayoutParams(0, -1, 1f))
        addView(row, FrameLayout.LayoutParams(-1, -1))
        thumbX = if (connection) 0f else 1f
        paintTabs()
    }

    private fun tab(title: Int, isConnection: Boolean) = Button(context).apply {
        text = context.getString(title)
        isAllCaps = false
        diPlayText(25f, 600, DiPlayB.Label2)
        background = null
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        setPadding(0, 0, 0, 0)
        gravity = Gravity.CENTER
        if (Build.VERSION.SDK_INT >= 21) stateListAnimator = null
        setOnClickListener {
            if (DiPlayGlassShell.find(this@DiPlayTabs).let { it is DiPlayScreenShell && it.modalLayer?.isShown == true }) return@setOnClickListener
            select(isConnection, animate = true)
            choose(isConnection)
        }
        setOnKeyListener { _, keyCode, event ->
            // ←/→ move focus between the two tabs; Enter/Center activates. Unlike app.js (manual roving
            // that also activates), moving never switches page here: on the Host 设置 opens another window.
            // At the outer edges the key is not consumed, so focus can reach 车机主页.
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            val next = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (isConnection) settingsTab else null
                KeyEvent.KEYCODE_DPAD_LEFT -> if (isConnection) null else connectionTab
                else -> null
            }
            next?.requestFocus() ?: false
        }
    }

    fun select(isConnection: Boolean, animate: Boolean) {
        connection = isConnection
        paintTabs()
        val target = if (isConnection) 0f else 1f
        if (!animate || reduced || !attached()) { thumbX = target; invalidate(); return }
        val start = thumbX
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 500
            interpolator = DiPlayB.Spring
            addUpdateListener { thumbX = start + (target - start) * (it.animatedValue as Float); invalidate() }
        }.start()
    }

    private fun attached() = windowToken != null

    private fun paintTabs() {
        connectionTab.setTextColor(if (connection) DiPlayB.Label else DiPlayB.Label2)
        settingsTab.setTextColor(if (connection) DiPlayB.Label2 else DiPlayB.Label)
        connectionTab.isSelected = connection
        settingsTab.isSelected = !connection
    }

    override fun dispatchDraw(canvas: Canvas) {
        // .tab-thumb { top/bottom/left 6; width calc(50% - 6px); radius 26 }
        val half = (width - dp(12)) / 2f
        val left = dp(6) + thumbX * half
        thumb.set(left, dp(6).toFloat(), left + half, (height - dp(6)).toFloat())
        val r = dp(26).toFloat()
        // 0 4px 10px -4px rgba(0,0,0,.4)
        val (shadow, margin) = DiPlayB.softShadow(thumb.width().roundToInt(), thumb.height().roundToInt(), r,
            4 * density, 10 * density, -4 * density, .4f)
        canvas.drawBitmap(shadow, thumb.left - margin, thumb.top - margin, shadowPaint)
        canvas.drawRoundRect(thumb, r, r, thumbPaint)
        DiPlayB.drawTopHighlight(canvas, thumb, r, Color.argb(77, 255, 255, 255), density)
        super.dispatchDraw(canvas)
        if (connectionTab.isFocused && !isInTouchMode) DiPlayB.drawFocusRing(canvas, RectF(dp(6).toFloat(), 0f, dp(6) + half, height.toFloat()), r, density)
        if (settingsTab.isFocused && !isInTouchMode) DiPlayB.drawFocusRing(canvas, RectF(dp(6) + half, 0f, dp(6) + 2 * half, height.toFloat()), r, density)
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

// ===================================================================================== home model

internal enum class DiPlayHomeState { IDLE, CONNECTING, UNLOCK, FAILED, CONNECTED, EMPTY }
internal enum class DiPlayStep { DONE, ACTIVE, TODO, WAIT, FAIL }

/** What the status pane shows; built by the owners (Host / DiPlayActivity) from their real state. */
internal class DiPlayHomeModel(
    val state: DiPlayHomeState,
    val wireless: Boolean?,
    val status: String,
    val title: String,
    val body: String?,
    /** null hides the phone row (USB, empty). */
    val phone: Phone?,
    val actions: List<DiPlayConnectionView.Action>,
    val steps: List<DiPlayStep>? = null,
    val stepLabels: List<String>? = null,
    val transportEnabled: Boolean = true,
    /** Extra entry shown in the 诊断说明 pane head (diagnostics builds: the advanced panel). */
    val diagnosticsExtra: DiPlayConnectionView.Action? = null,
    val showDiagnostics: Boolean = true,
    /** null: generic help; false: releasing; true: paused after unsuccessful cleanup. */
    val teardownBlocked: Boolean? = null,
    /** State-specific diagnostic text, shown even when the main card description fits. */
    val diagnosticsBody: String? = null,
) {
    /** [name] null = nothing selected yet (placeholder + 选择). */
    class Phone(val name: String?, val onClick: () -> Unit)
}

// ===================================================================================== connect view

/**
 * The approved connect view: two mode tiles (child 0, the rail) and the main glass panel (child 1) with the
 * status pane and the 诊断说明 pane, plus the picker sheet layer (child 2) placed over the panel column
 * (`.sheet-wrap { left: 424px }`). One instance lives for the window; [show] updates it in place.
 */
internal class DiPlayConnectionView(
    context: Context,
    private val selectTransport: (wireless: Boolean) -> Unit,
) : ViewGroup(context) {
    data class Action(
        val title: Int,
        val style: DiPlayButtonStyle = DiPlayButtonStyle.NORMAL,
        val glyph: DiPlayGlyph? = null,
        val click: () -> Unit,
    )

    private val density = resources.displayMetrics.density
    val rail = DiPlayTransportRail(context) { wireless ->
        if (!phonePickerVisible) selectTransport(wireless)
    }
    val panel = FrameLayout(context).apply { diPlayGlass(DiPlayGlassVariant.PANEL, 32) }
    val statusPane = DiPlayStatusPane(context, ::openDiagnostics)
    private val diagPane = DiPlayDiagPane(context, ::closeDiagnostics)
    private val sheet = DiPlaySheetLayer(context)
    var phonePickerVisible: Boolean = false
        private set
    var model: DiPlayHomeModel? = null
        private set
    val diagnosticsVisible: Boolean get() = diagPane.visibility == View.VISIBLE
    private var pickerOpener: View? = null

    init {
        addView(rail)
        addView(panel)
        addView(sheet)
        panel.addView(statusPane, FrameLayout.LayoutParams(-1, -1))
        panel.addView(diagPane, FrameLayout.LayoutParams(-1, -1))
        diagPane.visibility = View.GONE
        sheet.visibility = View.GONE
        sheet.onDismiss = { pickerCancel?.invoke() }
    }

    val phoneRow: DiPlayPhoneRow get() = statusPane.phoneRow

    fun show(model: DiPlayHomeModel) {
        this.model = model
        if (phonePickerVisible) closeSheet()
        rail.show(model.wireless, model.transportEnabled)
        statusPane.bind(model)
        diagPane.bindExtra(model.diagnosticsExtra)
        diagPane.bindTeardown(model.teardownBlocked)
        if (diagnosticsVisible && (diagPane.body.visibility == View.VISIBLE || model.diagnosticsBody != null))
            diagPane.bindBody(model.diagnosticsBody ?: model.body)
        // An open 诊断说明 pane belongs to the user: a new state (e.g. connected, which has no 诊断说明 entry)
        // is bound beneath it but never closes it. The owners hold projection while it is open ([overlayOpen])
        // and re-evaluate when the user closes it ([onDiagnosticsClosed]).
    }

    /** Legacy text-only entry (kept for callers that have no state mapping). */
    fun show(
        wireless: Boolean?,
        status: String,
        title: String?,
        guidance: String?,
        @Suppress("UNUSED_PARAMETER") tone: Int,
        actions: List<Action>,
        transportEnabled: Boolean = true,
    ) = show(DiPlayHomeModel(DiPlayHomeState.IDLE, wireless, status, title ?: "", guidance, null, actions,
        transportEnabled = transportEnabled))

    private var pickerCancel: (() -> Unit)? = null

    /**
     * Opens the modal picker sheet over the panel column with [phones] as its list. The top bar and the
     * connect view behind it become inert; Back/Cancel/scrim call [onCancel] and focus returns to the opener.
     */
    fun showPhonePicker(phones: View, onCancel: () -> Unit, onPair: (() -> Unit)?) {
        if (!phonePickerVisible) pickerOpener = findFocus()
        phonePickerVisible = true
        pickerCancel = onCancel
        sheet.bind(context.getString(R.string.choose_your_iphone), phones, onCancel, onPair)
        sheet.visibility = View.VISIBLE
        setInert(true)
        (DiPlayGlassShell.find(this) as? DiPlayScreenShell)?.setModal(sheet)
        sheet.focusFirst()
    }

    /** The picker's owner closed it (cancel, selection, failed lookup): close the sheet now, not on the next show(). */
    fun closePhonePicker() {
        if (phonePickerVisible) closeSheet()
    }

    private fun closeSheet() {
        phonePickerVisible = false
        pickerCancel = null
        sheet.visibility = View.GONE
        sheet.clear()
        setInert(false)
        (DiPlayGlassShell.find(this) as? DiPlayScreenShell)?.setModal(null)
        val back = pickerOpener?.takeIf { it.isShown } ?: phoneRow.takeIf { it.isShown } ?: statusPane.firstAction()
        pickerOpener = null
        if (back != null && !isInTouchMode) back.requestFocus()
    }

    private fun setInert(inert: Boolean) {
        for (v in listOf(rail, panel)) {
            (v as ViewGroup).descendantFocusability =
                if (inert) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
            if (Build.VERSION.SDK_INT >= 19) v.importantForAccessibility = if (inert)
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!phonePickerVisible) return false
        // only the sheet layer receives touches while the picker is open
        return ev.x < sheet.left || ev.x > sheet.right || ev.y < sheet.top || ev.y > sheet.bottom
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = phonePickerVisible || super.onTouchEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_UP) {
            if (phonePickerVisible) { pickerCancel?.invoke(); return true }
            if (diagnosticsVisible) { closeDiagnostics(); return true }
        }
        return super.dispatchKeyEvent(event)
    }

    fun openDiagnostics() {
        if (!diagnosticsVisible) diagOpener = findFocus()
        diagPane.bindBody(model?.diagnosticsBody ?: model?.body?.takeIf { statusPane.ledeTruncated })
        statusPane.visibility = View.GONE
        diagPane.visibility = View.VISIBLE
        if (!isInTouchMode) diagPane.back.requestFocus()
    }

    private var diagOpener: View? = null

    /** The full description in the 诊断说明 pane (visible only when the status pane cut it). */
    val diagnosticsBody: TextView get() = diagPane.body

    /** The full description the open pane shows, or null (pane closed, or the description fit). */
    val diagnosticsFullText: String?
        get() = diagPane.body.takeIf { diagnosticsVisible && it.visibility == View.VISIBLE }?.text?.toString()

    /**
     * The owner rebuilt its home (configuration change, return to the Activity) while the user had 诊断说明
     * open: show the same pane again, with the same full text, before the owner re-evaluates entry. After
     * this rebuild, closing returns focus to the 诊断说明 button (the new description is not measured yet).
     */
    fun restoreDiagnostics(fullText: String?) {
        diagOpener = null
        diagPane.bindBody(model?.diagnosticsBody ?: fullText)
        diagPane.bindTeardown(model?.teardownBlocked)
        statusPane.visibility = View.GONE
        diagPane.visibility = View.VISIBLE
        if (!isInTouchMode) diagPane.back.requestFocus()
    }

    fun closeDiagnostics() {
        if (!diagnosticsVisible) return
        diagPane.visibility = View.GONE
        statusPane.visibility = View.VISIBLE
        val back = diagOpener?.takeIf { it.isShown && it.isFocusable }
            ?: statusPane.diagnosticsButton() ?: statusPane.firstAction()
        diagOpener = null
        if (!isInTouchMode) back?.requestFocus()
        onDiagnosticsClosed?.invoke()
    }

    /** The user closed the 诊断说明 pane (its back control, Esc or Back): the owner re-evaluates entry once. */
    var onDiagnosticsClosed: (() -> Unit)? = null

    /** True while the user is looking at the 诊断说明 pane or the picker (owners keep the home for them). */
    val overlayOpen: Boolean get() = phonePickerVisible || diagnosticsVisible

    private val wideLayout: Boolean get() = (MeasureSpec.getSize(lastWidthSpec) / density) >= 1000
    private var lastWidthSpec = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        lastWidthSpec = widthMeasureSpec
        val w = MeasureSpec.getSize(widthMeasureSpec)
        if (wideLayout) {
            // .view { grid-template-columns: 400px minmax(0,1fr); gap: 24px }
            val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) dp(400)
                else MeasureSpec.getSize(heightMeasureSpec)
            val exactH = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
            rail.measure(MeasureSpec.makeMeasureSpec(dp(400), MeasureSpec.EXACTLY), exactH)
            val panelW = max(0, w - dp(424))
            panel.measure(MeasureSpec.makeMeasureSpec(panelW, MeasureSpec.EXACTLY), exactH)
            sheet.measure(MeasureSpec.makeMeasureSpec(panelW, MeasureSpec.EXACTLY), exactH)
            setMeasuredDimension(w, h)
        } else {
            val exactW = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
            rail.measure(exactW, MeasureSpec.makeMeasureSpec(dp(168), MeasureSpec.EXACTLY))
            panel.measure(exactW, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            var h = rail.measuredHeight + dp(16) + panel.measuredHeight
            if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
                val exact = MeasureSpec.getSize(heightMeasureSpec)
                if (exact > h) {
                    panel.measure(exactW, MeasureSpec.makeMeasureSpec(exact - rail.measuredHeight - dp(16), MeasureSpec.EXACTLY))
                    h = exact
                }
            }
            sheet.measure(exactW, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            setMeasuredDimension(w, h)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (wideLayout) {
            rail.layout(0, 0, rail.measuredWidth, rail.measuredHeight)
            val x = dp(424)
            panel.layout(x, 0, x + panel.measuredWidth, panel.measuredHeight)
            sheet.layout(x, 0, x + sheet.measuredWidth, sheet.measuredHeight)
        } else {
            rail.layout(0, 0, rail.measuredWidth, rail.measuredHeight)
            val y = rail.measuredHeight + dp(16)
            panel.layout(0, y, panel.measuredWidth, y + panel.measuredHeight)
            sheet.layout(0, 0, sheet.measuredWidth, sheet.measuredHeight)
        }
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

// ===================================================================================== mode tiles

/** `.modes`: two equal-height glass tiles (USB, Wi-Fi), gap 16; a row of two in compact windows. */
internal class DiPlayTransportRail(
    context: Context,
    private val selectTransport: (Boolean) -> Unit,
) : LinearLayout(context) {
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context, wide: Boolean, selectTransport: (Boolean) -> Unit) : this(context, selectTransport)

    private val density = resources.displayMetrics.density
    val usb = DiPlayModeTile(context, false) { click(false) }
    val wifi = DiPlayModeTile(context, true) { click(true) }
    private var enabledState = true
    private var current: Boolean? = null

    init {
        orientation = VERTICAL
        addView(usb, LayoutParams(-1, 0, 1f))
        addView(wifi, LayoutParams(-1, 0, 1f).apply { topMargin = dp(16) })
        // ↑/↓ move focus between the tiles; Enter/Center selects. Selecting a transport may start a
        // connection (DiPlayActivity) or end a session (Host), so an arrow key never selects — a deliberate
        // difference from app.js' radiogroup. Other directions leave the rail (to the panel).
        val roving = OnKeyListener { v, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            val next = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> if (v === usb) wifi else null
                KeyEvent.KEYCODE_DPAD_UP -> if (v === wifi) usb else null
                else -> null
            }
            next?.takeIf { it.isFocusable }?.requestFocus() ?: false
        }
        usb.setOnKeyListener(roving)
        wifi.setOnKeyListener(roving)
    }

    private fun click(wireless: Boolean) {
        // transportLocked(): connecting / unlock / connected never switch, even programmatically
        if (!enabledState) return
        selectTransport(wireless)
    }

    fun show(wireless: Boolean?, enabled: Boolean = true) {
        current = wireless
        enabledState = enabled
        usb.update(wireless == false, enabled)
        wifi.update(wireless == true, enabled)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // compact windows give the rail a short exact height: the two tiles then sit side by side
        val horizontal = MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY &&
            MeasureSpec.getSize(heightMeasureSpec) / density < 300
        if ((orientation == HORIZONTAL) != horizontal) {
            orientation = if (horizontal) HORIZONTAL else VERTICAL
            (usb.layoutParams as LayoutParams).apply { width = if (horizontal) 0 else -1; height = if (horizontal) -1 else 0 }
            (wifi.layoutParams as LayoutParams).apply {
                width = if (horizontal) 0 else -1; height = if (horizontal) -1 else 0
                topMargin = if (horizontal) 0 else dp(16); marginStart = if (horizontal) dp(16) else 0
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/** Typeface + optional tracking inside a span (`.mode-name` 600, -0.01em). */
internal class DiPlayFaceSpan(private val face: Typeface, private val trackingEm: Float = 0f) : MetricAffectingSpan() {
    override fun updateDrawState(tp: TextPaint) = apply(tp)
    override fun updateMeasureState(tp: TextPaint) = apply(tp)
    private fun apply(paint: TextPaint) {
        paint.typeface = face
        if (Build.VERSION.SDK_INT >= 21 && trackingEm != 0f) paint.letterSpacing = trackingEm
    }
}

/**
 * `.mode` tile: a Button whose text is "USB\n有线连接" (name 34/600/1.3, sub 22/1.4, gap 2) laid out at the
 * bottom; the 64 px symbol well (top-left) and the blue check (top-right) are drawn. Selected = tileOn glass,
 * blue well with white glyph, check scales in (spring .45s), sub turns to label colour.
 */
internal class DiPlayModeTile(context: Context, val wireless: Boolean, click: () -> Unit) :
    DiPlayGlassButton(context, DiPlayGlassVariant.TILE, 32) {
    private val density = resources.displayMetrics.density
    private val reduced = DiPlayB.reducedMotion(context)
    private val name = if (wireless) "Wi-Fi" else "USB"
    private val sub = context.getString(if (wireless) R.string.diplay_wireless_mode else R.string.diplay_usb_mode)
    private val well = Paint(Paint.ANTI_ALIAS_FLAG)
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DiPlayB.Blue }
    private var checked = false
    private var checkProgress = 0f
    private val tmp = RectF()

    init {
        gravity = Gravity.BOTTOM or Gravity.START
        diPlayText(22f, 400, DiPlayB.Label)
        setPadding(dp(26), dp(24 + 64), dp(24), dp(26))
        setOnClickListener { click() }
        renderText()
    }

    private fun renderText() {
        val text = SpannableString("$name\n$sub")
        val nameEnd = name.length + 1
        val px = { sp: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics) }
        text.setSpan(AbsoluteSizeSpan(px(34f).roundToInt()), 0, name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(DiPlayFaceSpan(DiPlayType.face(600), -.01f), 0, name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(DiPlayLineHeightSpan((px(34f) * 1.3f).roundToInt()), 0, nameEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(DiPlayLineHeightSpan((px(22f) * 1.4f).roundToInt(), dp(2)), nameEnd, text.length,
            Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
        val dim = !checked && !isEnabled
        val nameColor = if (dim) withAlpha(DiPlayB.Label, .42f) else DiPlayB.Label
        val subColor = when {
            dim -> withAlpha(DiPlayB.Label2, .42f)
            checked -> DiPlayB.Label
            else -> DiPlayB.Label2
        }
        text.setSpan(ForegroundColorSpan(nameColor), 0, name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(ForegroundColorSpan(subColor), nameEnd, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        this.text = text
    }

    private var rendered: Pair<Boolean, Boolean>? = null

    fun update(selected: Boolean, enabled: Boolean) {
        if (rendered == (selected to enabled)) return
        val wasChecked = checked
        rendered = selected to enabled
        checked = selected
        isEnabled = enabled
        isSelected = selected
        glass.variant = if (selected) DiPlayGlassVariant.TILE_ON else DiPlayGlassVariant.TILE
        isFocusable = enabled
        renderText()
        if (selected != wasChecked) animateCheck(selected)
        if (Build.VERSION.SDK_INT >= 19) contentDescription = null
        invalidate()
    }

    private fun animateCheck(on: Boolean) {
        val target = if (on) 1f else 0f
        if (reduced || windowToken == null) { checkProgress = target; invalidate(); return }
        val start = checkProgress
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (on) 450 else 250
            interpolator = if (on) DiPlayB.Spring else DiPlayB.EaseOut
            addUpdateListener { checkProgress = start + (target - start) * (it.animatedValue as Float); invalidate() }
        }.start()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val dim = !checked && !isEnabled
        // symbol well: 64 circle at the padding box origin
        val wx = dp(26).toFloat()
        val wy = dp(24).toFloat()
        val ws = dp(64).toFloat()
        well.color = if (checked) DiPlayB.Blue else Color.argb(31, 255, 255, 255)
        if (dim) well.alpha = (well.alpha * .42f).roundToInt()
        canvas.drawOval(RectF(wx, wy, wx + ws, wy + ws), well)
        if (!checked) {
            tmp.set(wx, wy, wx + ws, wy + ws)
            DiPlayB.drawTopHighlight(canvas, tmp, ws / 2, Color.argb(if (dim) 13 else 31, 255, 255, 255), density)
        }
        val glyphColor = when {
            checked -> DiPlayB.OnBlue
            dim -> withAlpha(DiPlayB.Label, .42f)
            else -> DiPlayB.Label
        }
        val gs = dp(34).toFloat()
        canvas.drawDiPlayGlyph(if (wireless) DiPlayGlyph.WIFI else DiPlayGlyph.USB,
            wx + (ws - gs) / 2, wy + (ws - gs) / 2, gs, 2.1f, glyphColor)
        // check: 36 circle, top-right, margin-top 2; opacity .25s ease-out, scale .6→1 spring
        if (checkProgress > 0.001f) {
            val cs = dp(36).toFloat()
            val cx = width - dp(24) - cs / 2
            val cy = dp(24 + 2) + cs / 2
            val scale = .6f + .4f * checkProgress
            canvas.save()
            canvas.scale(scale, scale, cx, cy)
            checkPaint.alpha = (255 * checkProgress.coerceIn(0f, 1f)).roundToInt()
            canvas.drawCircle(cx, cy, cs / 2, checkPaint)
            val ic = dp(22).toFloat()
            canvas.drawDiPlayGlyph(DiPlayGlyph.CHECK, cx - ic / 2, cy - ic / 2, ic, 3f,
                withAlpha(DiPlayB.OnBlue, checkProgress.coerceIn(0f, 1f)))
            canvas.restore()
        }
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

internal fun withAlpha(color: Int, alpha: Float) =
    Color.argb((Color.alpha(color) * alpha).roundToInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

// ===================================================================================== status pane

/** `#paneStatus`: text column (title, lede, phone row, actions at the bottom) | visual column 440. */
internal class DiPlayStatusPane(context: Context, private val openDiagnostics: () -> Unit) : ViewGroup(context) {
    private val density = resources.displayMetrics.density
    val title = context.bText("", 46f, 700, DiPlayB.Label, 1.32f, -.012f)
    val lede = context.bText("", 24f, 400, DiPlayB.Label2, 1.5f).apply {
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = dp(720)
        // Only when the description does not fit its room (large font, long real error) does it end in
        // "… 更多" and become a control: touch or D-pad opens the full text in the 诊断说明 pane.
        setOnClickListener { openDiagnostics() }
        isClickable = false
        isFocusable = false
        setOnFocusChangeListener { _, _ -> this@DiPlayStatusPane.invalidate() }
    }
    private var fullBody = ""
    private var fitKey: String? = null
    private val ring = RectF()

    /** The description is cut to its room: [lede] ends in "… 更多" and the full text is in 诊断说明. */
    var ledeTruncated = false
        private set
    val phoneRow = DiPlayPhoneRow(context)
    val actions = DiPlayActionRow(context)
    val diagram = DiPlayDiagramView(context)
    val pill = DiPlayStatusPill(context)
    val steps = DiPlayStepsView(context)
    private val visual = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }
    private var diagnosticsButton: DiPlayPillButton? = null

    init {
        addView(title)
        addView(lede)
        addView(phoneRow)
        addView(actions)
        addView(visual)
        visual.addView(diagram, LinearLayout.LayoutParams(dp(200), dp(184)))
        visual.addView(pill, LinearLayout.LayoutParams(-2, dp(42)).apply { topMargin = dp(18) })
        visual.addView(steps, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        if (Build.VERSION.SDK_INT >= 19) pill.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    fun firstAction(): View? = actions.getChildAt(0)
    fun diagnosticsButton(): View? = diagnosticsButton

    fun bind(model: DiPlayHomeModel) {
        if (title.text.toString() != model.title) title.text = model.title
        val body = model.body.orEmpty()
        if (fullBody != body) {
            fullBody = body
            fitKey = null
            showLede(body, truncated = false)
        }
        lede.visibility = if (body.isEmpty()) View.GONE else View.VISIBLE
        val phone = model.phone
        phoneRow.visibility = if (phone == null) View.GONE else View.VISIBLE
        if (phone != null) phoneRow.bind(phone)
        val specs = model.actions.map { DiPlayActionRow.Spec(it.title, it.style, it.glyph, it.click) }.toMutableList()
        if (model.showDiagnostics) {
            specs += DiPlayActionRow.Spec(R.string.diplay_b_diagnostics, DiPlayButtonStyle.PLAIN, DiPlayGlyph.INFO, openDiagnostics)
        }
        actions.bind(specs)
        diagnosticsButton = actions.buttonFor(R.string.diplay_b_diagnostics)
        diagram.bind(model.state, model.wireless)
        pill.bind(model.state, model.status)
        val showSteps = model.steps != null && model.state in setOf(
            DiPlayHomeState.CONNECTING, DiPlayHomeState.UNLOCK, DiPlayHomeState.FAILED, DiPlayHomeState.EMPTY)
        steps.visibility = if (showSteps) View.VISIBLE else View.GONE
        if (showSteps) steps.bind(model.state, model.steps!!, model.stepLabels ?: listOf(
            context.getString(R.string.diplay_b_step_discover),
            context.getString(if (model.wireless == false) R.string.diplay_b_step_usb else R.string.diplay_b_step_wireless),
            context.getString(R.string.diplay_b_step_carplay)))
        requestLayout()
    }

    private var stacked = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val unbounded = MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED
        // padding: 40 44 36 48; columns minmax(0,1fr) 440, gap 40
        val inner = w - dp(48) - dp(44)
        stacked = unbounded || inner < dp(440 + 40 + 360)
        val visualW = if (stacked) inner else dp(440)
        val textW = if (stacked) inner else inner - dp(40) - visualW
        val atMost = { size: Int -> MeasureSpec.makeMeasureSpec(max(0, size), MeasureSpec.AT_MOST) }
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        title.measure(atMost(textW), free)
        phoneRow.measure(atMost(textW), MeasureSpec.makeMeasureSpec(dp(64), MeasureSpec.EXACTLY))
        actions.measure(MeasureSpec.makeMeasureSpec(max(0, textW), MeasureSpec.EXACTLY), free)
        visual.measure(MeasureSpec.makeMeasureSpec(max(0, visualW), MeasureSpec.EXACTLY), free)
        val fixed = title.measuredHeight + (if (phoneRow.visibility == View.VISIBLE) dp(28) + dp(64) else 0) +
            dp(18) + actions.measuredHeight
        val h: Int
        if (unbounded) {
            lede.maxLines = Int.MAX_VALUE
            if (ledeTruncated) showLede(fullBody, truncated = false)
            fitKey = null
            lede.measure(atMost(textW), free)
            val ledeH = if (lede.visibility == View.VISIBLE) dp(14) + lede.measuredHeight else 0
            h = dp(40) + fixed + ledeH + dp(36) + (if (stacked) dp(32) + visual.measuredHeight else 0)
        } else {
            h = MeasureSpec.getSize(heightMeasureSpec)
            val innerH = h - dp(40) - dp(36)
            val room = innerH - fixed - dp(14)
            val line = (lede.textSize * 1.5f)
            lede.maxLines = max(1, (room / line).toInt())
            fitLede(atMost(textW), atMost(max(room, line.roundToInt())))
            // .col-visual centres its column and may overflow into the panel padding (failed at 590:
            // 394 in 386). Only when it would not fit the whole panel does the drawing go, before the
            // status and the steps (they carry real state).
            val visualRoom = h - dp(16)
            diagram.visibility = View.VISIBLE
            visual.measure(MeasureSpec.makeMeasureSpec(max(0, visualW), MeasureSpec.EXACTLY), free)
            if (visual.measuredHeight > visualRoom) {
                diagram.visibility = View.GONE
                visual.measure(MeasureSpec.makeMeasureSpec(max(0, visualW), MeasureSpec.EXACTLY), free)
            }
        }
        setMeasuredDimension(w, h)
    }

    private fun showLede(text: CharSequence, truncated: Boolean) {
        lede.text = text
        ledeTruncated = truncated
        lede.isClickable = truncated
        lede.isFocusable = truncated
        lede.contentDescription = if (truncated) fullBody else null
    }

    /**
     * Measures [lede] in its room. When the whole description does not fit, it shows the longest prefix
     * that still fits followed by "… 更多" (measured with the real TextView, so the cut matches its line
     * breaking on every API level). The result is cached for the same text, room and font size.
     */
    private fun fitLede(widthSpec: Int, heightSpec: Int) {
        val key = "${lede.maxLines}|$widthSpec|$heightSpec|${lede.textSize}|$fullBody"
        if (key == fitKey) { lede.measure(widthSpec, heightSpec); return }
        fitKey = key
        showLede(fullBody, truncated = false)
        lede.measure(widthSpec, heightSpec)
        if (!ledeOverflows()) return
        val more = context.getString(R.string.diplay_b_more)
        fun withMore(end: Int): CharSequence {
            var cut = end
            if (cut in 1 until fullBody.length && Character.isLowSurrogate(fullBody[cut])) cut--
            return SpannableStringBuilder(fullBody.substring(0, cut).trimEnd()).append("… ").also {
                val start = it.length
                it.append(more)
                it.setSpan(ForegroundColorSpan(DiPlayB.BlueText), start, it.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        var lo = 0
        var hi = fullBody.length - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            showLede(withMore(mid), truncated = true)
            lede.measure(widthSpec, heightSpec)
            if (ledeOverflows()) hi = mid - 1 else lo = mid
        }
        showLede(withMore(lo), truncated = true)
        lede.measure(widthSpec, heightSpec)
    }

    private fun ledeOverflows(): Boolean {
        val layout = lede.layout ?: return false
        return layout.lineCount > lede.maxLines || layout.getEllipsisCount(layout.lineCount - 1) > 0
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (lede.isFocused && !isInTouchMode && lede.visibility == View.VISIBLE) {
            ring.set((lede.left - dp(12)).toFloat(), (lede.top - dp(6)).toFloat(),
                (lede.right + dp(12)).toFloat(), (lede.bottom + dp(6)).toFloat())
            DiPlayB.drawFocusRing(canvas, ring, dp(14).toFloat(), density)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val h = b - t
        val x = dp(48)
        var y = dp(40)
        title.layout(x, y, x + title.measuredWidth, y + title.measuredHeight)
        y += title.measuredHeight
        if (lede.visibility == View.VISIBLE) {
            y += dp(14)
            lede.layout(x, y, x + lede.measuredWidth, y + lede.measuredHeight)
            y += lede.measuredHeight
        }
        if (phoneRow.visibility == View.VISIBLE) {
            y += dp(28)
            phoneRow.layout(x, y, x + phoneRow.measuredWidth, y + phoneRow.measuredHeight)
            y += phoneRow.measuredHeight
        }
        if (stacked) {
            y += dp(18)
            actions.layout(x, y, x + actions.measuredWidth, y + actions.measuredHeight)
            y += actions.measuredHeight + dp(32)
            visual.layout(x, y, x + visual.measuredWidth, y + visual.measuredHeight)
        } else {
            // .actions { margin-top: auto } — pinned to the bottom of the text column
            val ay = max(y + dp(18), h - dp(36) - actions.measuredHeight)
            actions.layout(x, ay, x + actions.measuredWidth, ay + actions.measuredHeight)
            val vx = (r - l) - dp(44) - visual.measuredWidth
            val innerTop = dp(40)
            val innerH = h - dp(40) - dp(36)
            val vy = max(dp(8), innerTop + (innerH - visual.measuredHeight) / 2)
            visual.layout(vx, vy, vx + visual.measuredWidth, vy + visual.measuredHeight)
        }
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/** `.actions`: pills in one row, gap 14; wraps to a second row only when the real copy cannot fit. */
internal class DiPlayActionRow(context: Context) : ViewGroup(context) {
    class Spec(val title: Int, val style: DiPlayButtonStyle, val glyph: DiPlayGlyph?, val click: () -> Unit)

    private val density = resources.displayMetrics.density
    private var keys: List<Triple<Int, DiPlayButtonStyle, DiPlayGlyph?>> = emptyList()
    private val clicks = mutableListOf<() -> Unit>()

    fun bind(specs: List<Spec>) {
        val newKeys = specs.map { Triple(it.title, it.style, it.glyph) }
        clicks.clear()
        clicks.addAll(specs.map { it.click })
        if (newKeys == keys) return
        val hadFocus = findFocus() != null
        keys = newKeys
        removeAllViews()
        specs.forEachIndexed { index, spec ->
            val kind = when (spec.style) {
                DiPlayButtonStyle.PRIMARY -> DiPlayPillKind.PRIMARY
                DiPlayButtonStyle.PLAIN -> DiPlayPillKind.PLAIN
                else -> DiPlayPillKind.SECONDARY
            }
            addView(DiPlayPillButton(context, kind, spec.glyph).apply {
                text = context.getString(spec.title)
                tag = spec.title
                setOnClickListener { clicks.getOrNull(index)?.invoke() }
            })
        }
        if (hadFocus && !isInTouchMode) getChildAt(0)?.requestFocus()
    }

    fun buttonFor(title: Int): DiPlayPillButton? =
        (0 until childCount).map { getChildAt(it) }.firstOrNull { it.tag == title } as? DiPlayPillButton

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val gap = dp(14)
        var x = 0
        var rows = if (childCount > 0) 1 else 0
        var rowH = 0
        var total = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val cw = child.measuredWidth
            if (x > 0 && x + gap + cw > w) {
                total += rowH + gap
                rows++
                x = 0
                rowH = 0
            }
            x += (if (x > 0) gap else 0) + cw
            rowH = max(rowH, child.measuredHeight)
        }
        total += rowH
        setMeasuredDimension(w, if (rows == 0) 0 else total)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val gap = dp(14)
        var x = 0
        var y = 0
        var rowH = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val cw = child.measuredWidth
            if (x > 0 && x + gap + cw > w) { y += rowH + gap; x = 0; rowH = 0 }
            if (x > 0) x += gap
            child.layout(x, y, x + cw, y + child.measuredHeight)
            x += cw
            rowH = max(rowH, child.measuredHeight)
        }
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/** `.phone-row`: fill-3 pill, phone glyph, name (ellipsis), separator, 更换 + chevron in blue text. */
internal class DiPlayPhoneRow(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint().apply { color = DiPlayB.Separator }
    private val rect = RectF()
    val name = context.bText("", 24f, 600, DiPlayB.Label, 0f, singleLine = true)
    private val change = context.bText(context.getString(R.string.diplay_b_change), 24f, 600, DiPlayB.BlueText, 0f, singleLine = true)
    private var onClick: (() -> Unit)? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setWillNotDraw(false)
        isClickable = true
        isFocusable = true
        setPadding(dp(22), 0, dp(22), 0)
        addView(glyphView(DiPlayGlyph.PHONE, 28, 2f, DiPlayB.Label2), LayoutParams(dp(28), dp(28)))
        addView(name, LayoutParams(-2, -2, 0f).apply { marginStart = dp(14) })
        val changeBox = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, 0, 0)
            addView(change)
            addView(glyphView(DiPlayGlyph.CHEVRON_RIGHT, 22, 2.4f, DiPlayB.BlueText),
                LayoutParams(dp(22), dp(22)).apply { marginStart = dp(2) })
        }
        addView(changeBox, LayoutParams(-2, -2).apply { marginStart = dp(14 + 4) })
        setOnClickListener { onClick?.invoke() }
    }

    fun bind(phone: DiPlayHomeModel.Phone) {
        onClick = phone.onClick
        val shown = phone.name ?: context.getString(R.string.diplay_b_phone_none)
        if (name.text.toString() != shown) name.text = shown
        name.setTextColor(if (phone.name == null) DiPlayB.Label2 else DiPlayB.Label)
        val action = context.getString(if (phone.name == null) R.string.diplay_b_choose else R.string.diplay_b_change)
        if (change.text.toString() != action) change.text = action
        contentDescription = context.getString(R.string.diplay_b_phone_row_a11y, shown)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // the name shrinks (min-width 0, ellipsis) so 更换 always stays whole
        val max = MeasureSpec.getSize(widthMeasureSpec)
        (name.layoutParams as LayoutParams).apply { width = -2; weight = 0f }
        super.onMeasure(MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST), heightMeasureSpec)
        if (measuredWidth >= max && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            (name.layoutParams as LayoutParams).apply { width = 0; weight = 1f }
            super.onMeasure(MeasureSpec.makeMeasureSpec(max, MeasureSpec.EXACTLY), heightMeasureSpec)
        }
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        bg.color = when {
            isPressed -> DiPlayB.Fill1
            else -> DiPlayB.Fill3
        }
        val r = height / 2f
        canvas.drawRoundRect(rect, r, r, bg)
        // .phone-change border-left 1px separator (full height of the 更换 box)
        val box = getChildAt(2)
        val x = box.left.toFloat()
        canvas.drawRect(x, box.top.toFloat(), x + density, box.bottom.toFloat(), line)
        if (isFocused && !isInTouchMode) DiPlayB.drawFocusRing(canvas, rect, r, density)
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

internal fun View.glyphView(glyph: DiPlayGlyph, size: Int, stroke: Float, color: Int): ImageView =
    ImageView(context).apply {
        val px = (size * resources.displayMetrics.density + .5f).toInt()
        setImageDrawable(DiPlayGlyphDrawable(glyph, px, stroke, color))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

internal fun Context.glyphImage(glyph: DiPlayGlyph, size: Int, stroke: Float, color: Int): ImageView =
    ImageView(this).apply {
        val px = (size * resources.displayMetrics.density + .5f).toInt()
        setImageDrawable(DiPlayGlyphDrawable(glyph, px, stroke, color))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

/** `.status` pill: fill-3, 42 tall, 21/600, state colour, 10 px mark (ring / dot / diamond / rounded square). */
internal class DiPlayStatusPill(context: Context) : DiPlayTextView(context) {
    private val density = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DiPlayB.Fill3 }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var state = DiPlayHomeState.IDLE

    init {
        diPlayText(21f, 600, DiPlayB.Label2, 0f)
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16 + 10 + 10), 0, dp(18), 0)
        setWillNotDraw(false)
    }

    fun bind(state: DiPlayHomeState, status: String) {
        this.state = state
        setTextColor(when (state) {
            DiPlayHomeState.CONNECTING -> DiPlayB.BlueText
            DiPlayHomeState.CONNECTED -> DiPlayB.GreenText
            DiPlayHomeState.UNLOCK -> DiPlayB.OrangeText
            DiPlayHomeState.FAILED -> DiPlayB.RedText
            else -> DiPlayB.Label2
        })
        if (text.toString() != status) text = status
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, height / 2f, height / 2f, bg)
        val s = 10 * density
        val cx = dp(16) + s / 2
        val cy = height / 2f
        mark.color = currentTextColor
        when (state) {
            DiPlayHomeState.IDLE, DiPlayHomeState.EMPTY -> {
                mark.style = Paint.Style.STROKE; mark.strokeWidth = 2 * density
                canvas.drawCircle(cx, cy, s / 2 - density, mark)
            }
            DiPlayHomeState.FAILED -> {
                mark.style = Paint.Style.FILL
                canvas.save(); canvas.rotate(45f, cx, cy); canvas.scale(.9f, .9f, cx, cy)
                canvas.drawRoundRect(RectF(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2), 2 * density, 2 * density, mark)
                canvas.restore()
            }
            DiPlayHomeState.UNLOCK -> {
                mark.style = Paint.Style.FILL
                canvas.drawRoundRect(RectF(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2), 3 * density, 3 * density, mark)
            }
            else -> { mark.style = Paint.Style.FILL; canvas.drawCircle(cx, cy, s / 2, mark) }
        }
        super.onDraw(canvas)
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/**
 * `.diagram` (viewBox 200×184): one iPhone whose screen carries the state; corner badge for the outcome;
 * two expanding rings while connecting (2.4 s, second offset 1.2 s), one static ring under reduced motion.
 * The rings animate only while connecting and shown.
 */
internal class DiPlayDiagramView(context: Context) : View(context) {
    private val reduced = DiPlayB.reducedMotion(context)
    private var state = DiPlayHomeState.IDLE
    private var wireless: Boolean? = true
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val island = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = DiPlayB.Blue }
    private val app = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 245, 245, 247) }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x1d, 0x1e, 0x22) }
    private val rect = RectF()
    private val start = SystemClock.uptimeMillis()

    init { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }

    fun bind(state: DiPlayHomeState, wireless: Boolean?) {
        if (this.state == state && this.wireless == wireless) return
        this.state = state
        this.wireless = wireless
        val via = if (wireless == false) "USB" else "Wi-Fi"
        contentDescription = when (state) {
            DiPlayHomeState.IDLE -> context.getString(R.string.diplay_b_dg_idle, via)
            DiPlayHomeState.CONNECTING -> context.getString(R.string.diplay_b_dg_connecting, via)
            DiPlayHomeState.UNLOCK -> context.getString(R.string.diplay_b_dg_unlock)
            DiPlayHomeState.FAILED -> context.getString(R.string.diplay_b_dg_failed, via)
            DiPlayHomeState.CONNECTED -> context.getString(R.string.diplay_b_dg_connected, via)
            DiPlayHomeState.EMPTY -> context.getString(R.string.diplay_b_dg_empty)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val u = width / 200f
        canvas.save()
        canvas.scale(u, u)
        val unitStroke = 1f
        if (state == DiPlayHomeState.CONNECTING) {
            ring.strokeWidth = 2f
            if (reduced) {
                drawRing(canvas, .9f, .4f)
            } else {
                val now = SystemClock.uptimeMillis() - start
                for (offset in longArrayOf(0L, 1200L)) {
                    val elapsed = now - offset
                    if (elapsed < 0) continue
                    val p = DiPlayB.EaseOut.getInterpolation((elapsed % 2400L) / 2400f)
                    drawRing(canvas, .72f + .40f * p, .55f * (1f - p))
                }
                postInvalidateOnAnimation()
            }
        }
        val empty = state == DiPlayHomeState.EMPTY
        rect.set(62f, 14f, 138f, 162f)
        if (!empty) {
            body.style = Paint.Style.FILL; body.pathEffect = null
            body.color = Color.argb(11, 255, 255, 255)
            canvas.drawRoundRect(rect, 19f, 19f, body)
        }
        body.style = Paint.Style.STROKE
        body.strokeWidth = 2.4f * unitStroke
        body.color = if (empty) Color.argb(140, 245, 245, 247) else Color.argb(204, 245, 245, 247)
        body.pathEffect = if (empty) DashPathEffect(floatArrayOf(7f, 8f), 0f) else null
        canvas.drawRoundRect(rect, 19f, 19f, body)
        island.color = if (empty) Color.argb(102, 245, 245, 247) else Color.argb(204, 245, 245, 247)
        canvas.drawRoundRect(RectF(88f, 23f, 112f, 30f), 3.5f, 3.5f, island)
        canvas.restore()
        // glyph at (78,66) size 44, stroke 1.8 — drawn in device px so paths stay crisp
        val modeGlyph = if (wireless == false) DiPlayGlyph.USB else DiPlayGlyph.WIFI
        when (state) {
            DiPlayHomeState.CONNECTED -> {
                canvas.save(); canvas.scale(u, u)
                for (c in 0..2) for (r in 0..2) {
                    canvas.drawRoundRect(RectF(75f + c * 19, 62f + r * 19, 87f + c * 19, 74f + r * 19), 3.5f, 3.5f, app)
                }
                canvas.restore()
            }
            else -> {
                val (glyph, color) = when (state) {
                    DiPlayHomeState.UNLOCK -> DiPlayGlyph.LOCK to DiPlayB.OrangeText
                    DiPlayHomeState.FAILED -> modeGlyph to DiPlayB.Label3
                    DiPlayHomeState.EMPTY -> DiPlayGlyph.PLUS to DiPlayB.Label
                    else -> modeGlyph to DiPlayB.Label
                }
                canvas.drawDiPlayGlyph(glyph, 78 * u, 66 * u, 44 * u, 1.8f, color)
            }
        }
        val outcome = when (state) {
            DiPlayHomeState.FAILED -> DiPlayB.Red to DiPlayGlyph.X
            DiPlayHomeState.CONNECTED -> DiPlayB.Green to DiPlayGlyph.CHECK
            else -> null
        }
        if (outcome != null) {
            // paint-order: stroke — the 4-unit #1d1e22 stroke shows 2 units outside the r19 disc
            canvas.drawCircle(136 * u, 152 * u, 21 * u, badgeEdge)
            badge.color = outcome.first
            canvas.drawCircle(136 * u, 152 * u, 19 * u, badge)
            canvas.drawDiPlayGlyph(outcome.second, 124 * u, 140 * u, 24 * u, 3f, Color.WHITE)
        }
    }

    private fun drawRing(canvas: Canvas, scale: Float, alpha: Float) {
        ring.alpha = (255 * alpha).roundToInt().coerceIn(0, 255)
        // transform-box: fill-box → scaled about the ring's own centre (100, 88)
        canvas.drawCircle(100f, 88f, 74f * scale, ring.apply { strokeWidth = 2f * scale })
    }
}

/** `.steps`: up to three 44-px rows — mark (28), label, state text; spinner on the active mark. */
internal class DiPlayStepsView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density

    init {
        orientation = VERTICAL
        contentDescription = context.getString(R.string.diplay_b_steps_label)
    }

    private val rows = mutableListOf<Row>()

    private inner class Row {
        val mark = StepMark(context)
        val label = context.bText("", 22f, 400, DiPlayB.Label, 0f, singleLine = true)
        val state = context.bText("", 20f, 400, DiPlayB.Label2, 0f, singleLine = true)
        val view = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(FrameLayout(context).apply {
                addView(mark, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER_VERTICAL or Gravity.START))
            }, LayoutParams(dp(30), dp(44)))
            addView(label, LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
            addView(state, LayoutParams(-2, -2).apply { marginStart = dp(14) })
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // max-width: 400px
        val w = min(MeasureSpec.getSize(widthMeasureSpec), dp(400))
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    fun bind(home: DiPlayHomeState, steps: List<DiPlayStep>, labels: List<String>) {
        while (rows.size < steps.size) Row().also { rows += it; addView(it.view, LayoutParams(-1, dp(44))) }
        rows.forEachIndexed { i, row ->
            row.view.visibility = if (i < steps.size) View.VISIBLE else View.GONE
            if (i >= steps.size) return@forEachIndexed
            val s = steps[i]
            val numbered = home == DiPlayHomeState.EMPTY
            row.mark.bind(s, if (numbered) i + 1 else 0)
            row.label.text = labels.getOrElse(i) { "" }
            row.label.setTextColor(if (s == DiPlayStep.TODO && !numbered) DiPlayB.Label2 else DiPlayB.Label)
            val stateText = if (home == DiPlayHomeState.EMPTY || home == DiPlayHomeState.IDLE) "" else context.getString(when (s) {
                DiPlayStep.DONE -> R.string.diplay_b_step_done
                DiPlayStep.ACTIVE -> R.string.diplay_b_step_active
                DiPlayStep.TODO -> R.string.diplay_b_step_todo
                DiPlayStep.WAIT -> R.string.diplay_b_step_wait
                DiPlayStep.FAIL -> R.string.diplay_b_step_fail
            })
            row.state.text = stateText
            row.state.visibility = if (stateText.isEmpty()) View.GONE else View.VISIBLE
            row.state.setTextColor(when (s) {
                DiPlayStep.ACTIVE -> DiPlayB.BlueText
                DiPlayStep.WAIT -> DiPlayB.OrangeText
                DiPlayStep.FAIL -> DiPlayB.RedText
                else -> DiPlayB.Label2
            })
        }
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/** `.step-mark` (28): ring / done check / wait lock / fail x / active spinner (1 s linear) / number. */
private class StepMark(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val reduced = DiPlayB.reducedMotion(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = DiPlayType.face(600)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 17f, resources.displayMetrics)
        color = DiPlayB.Label2
    }
    private val arc = RectF()
    private var step = DiPlayStep.TODO
    private var index = 0
    private val start = SystemClock.uptimeMillis()

    fun bind(step: DiPlayStep, index: Int) {
        if (this.step == step && this.index == index) return
        this.step = step
        this.index = index
        invalidate()
    }

    private fun ring(canvas: Canvas, color: Int) {
        // inset 0 0 0 2px box-shadow: a 2 px ring inside the 28 circle
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * density
        paint.color = color
        canvas.drawCircle(width / 2f, height / 2f, width / 2f - density, paint)
    }

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        val g = 18 * density
        when (step) {
            DiPlayStep.DONE -> {
                paint.style = Paint.Style.FILL; paint.color = Color.argb(224, 245, 245, 247)
                canvas.drawCircle(c, c, c, paint)
                canvas.drawDiPlayGlyph(DiPlayGlyph.CHECK, c - g / 2, c - g / 2, g, 3f, Color.rgb(0x1c, 0x1c, 0x1e))
            }
            DiPlayStep.ACTIVE -> {
                ring(canvas, Color.argb(77, 10, 132, 255))
                // border 2.5 transparent, top+right blue: a quarter-turn arc centred on the top-right
                paint.style = Paint.Style.STROKE; paint.strokeWidth = 2.5f * density; paint.color = DiPlayB.Blue
                paint.strokeCap = Paint.Cap.BUTT
                val inset = 1.25f * density
                arc.set(inset, inset, width - inset, height - inset)
                val angle = if (reduced) 0f else ((SystemClock.uptimeMillis() - start) % 1000L) / 1000f * 360f
                canvas.save(); canvas.rotate(angle, c, c)
                canvas.drawArc(arc, -135f, 180f, false, paint)
                canvas.restore()
                if (!reduced) postInvalidateOnAnimation()
            }
            DiPlayStep.WAIT -> {
                ring(canvas, DiPlayB.Orange)
                canvas.drawDiPlayGlyph(DiPlayGlyph.LOCK, c - g / 2, c - g / 2, g, 3f, DiPlayB.OrangeText)
            }
            DiPlayStep.FAIL -> {
                paint.style = Paint.Style.FILL; paint.color = Color.argb(46, 255, 69, 58)
                canvas.drawCircle(c, c, c, paint)
                ring(canvas, DiPlayB.Red)
                canvas.drawDiPlayGlyph(DiPlayGlyph.X, c - g / 2, c - g / 2, g, 3f, DiPlayB.RedText)
            }
            DiPlayStep.TODO -> {
                ring(canvas, Color.argb(87, 245, 245, 247))
                if (index > 0) {
                    val fm = number.fontMetrics
                    canvas.drawText(index.toString(), c, c - (fm.ascent + fm.descent) / 2, number)
                }
            }
        }
    }
}

// ===================================================================================== diagnostics pane

/** `.pane-diag`: back circle + 诊断说明, then the four approved help items in two columns. */
internal class DiPlayDiagPane(context: Context, onBack: () -> Unit) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    val back: DiPlayRoundButton = DiPlayRoundButton(context, DiPlayGlyph.CHEVRON_LEFT).apply {
        contentDescription = context.getString(R.string.diplay_b_back)
        setOnClickListener { onBack() }
    }
    private val head = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private var extra: DiPlayPillButton? = null
    private val itemTexts = mutableListOf<Pair<TextView, TextView>>()
    /** Full text of the current description (status pane `.lede`), shown when the pane had to cut it. */
    val body: TextView = context.bText("", 24f, 400, DiPlayB.Label, 1.5f)

    init {
        orientation = VERTICAL
        setPadding(dp(32), dp(28), dp(44), dp(34))
        head.addView(back, LayoutParams(dp(64), dp(64)))
        head.addView(context.bText(context.getString(R.string.diplay_b_diagnostics), 34f, 700, DiPlayB.Label, 0f, -.01f, true),
            LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
        addView(head, LayoutParams(-1, dp(64)))
        val items = listOf(
            Triple(DiPlayGlyph.CABLE, R.string.diplay_b_diag_usb_title, R.string.diplay_b_diag_usb_body),
            Triple(DiPlayGlyph.WIFI, R.string.diplay_b_diag_wifi_title, R.string.diplay_b_diag_wifi_body),
            Triple(DiPlayGlyph.PHONE, R.string.diplay_b_diag_phone_title, R.string.diplay_b_diag_phone_body),
            Triple(DiPlayGlyph.RETRY, R.string.diplay_b_diag_retry_title, R.string.diplay_b_diag_retry_body),
        )
        val grid = LinearLayout(context).apply { orientation = VERTICAL }
        // The current description in full, only when the status pane had to cut it (see bindBody).
        grid.addView(body, LayoutParams(-1, -2).apply { bottomMargin = dp(22) })
        body.visibility = View.GONE
        items.chunked(2).forEachIndexed { rowIndex, pair ->
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            pair.forEachIndexed { i, (glyph, h, p) ->
                row.addView(item(glyph, h, p), LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(52) })
            }
            grid.addView(row, LayoutParams(-1, -2).apply { if (rowIndex > 0) topMargin = dp(20) })
        }
        addView(ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(grid)
        }, LayoutParams(-1, 0, 1f).apply { topMargin = dp(22); marginStart = dp(16) })
        setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_UP) { onBack(); true } else false
        }
    }

    private fun item(glyph: DiPlayGlyph, title: Int, body: Int) = LinearLayout(context).apply {
        orientation = HORIZONTAL
        addView(FrameLayout(context).apply {
            addView(glyphView(glyph, 32, 2f, DiPlayB.Label2), FrameLayout.LayoutParams(dp(32), dp(32)).apply { topMargin = dp(2) })
        }, LayoutParams(dp(40), -2))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            val heading = context.bText(context.getString(title), 25f, 600, DiPlayB.Label, 1.35f)
            val description = context.bText(context.getString(body), 22f, 400, DiPlayB.Label2, 1.45f)
            itemTexts.add(heading to description)
            addView(heading)
            addView(description, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }, LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
    }

    /** Keep current-state instructions aligned with the visible actions, including during late cleanup. */
    fun bindTeardown(blocked: Boolean?) {
        val ids = if (blocked == null) listOf(
            R.string.diplay_b_diag_usb_title to R.string.diplay_b_diag_usb_body,
            R.string.diplay_b_diag_wifi_title to R.string.diplay_b_diag_wifi_body,
            R.string.diplay_b_diag_phone_title to R.string.diplay_b_diag_phone_body,
            R.string.diplay_b_diag_retry_title to R.string.diplay_b_diag_retry_body)
        else listOf(
            (if (blocked) R.string.diplay_close_check else R.string.diplay_close_wait_title) to
                (if (blocked) R.string.diplay_close_check_body else R.string.diplay_close_wait_body),
            (if (blocked) R.string.diplay_close_exit else R.string.diplay_close_later_title) to
                (if (blocked) R.string.diplay_close_exit_body else R.string.diplay_close_later_body),
            R.string.diplay_close_phone_title to R.string.diplay_close_phone_body,
            R.string.diplay_close_back_title to R.string.diplay_close_back_body)
        itemTexts.zip(ids).forEach { (views, text) ->
            views.first.setText(text.first)
            views.second.setText(text.second)
        }
    }

    fun bindBody(text: String?) {
        if (body.text.toString() != text.orEmpty()) body.text = text.orEmpty()
        body.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** Diagnostics builds: the existing advanced connection panel is reached from here. */
    fun bindExtra(action: DiPlayConnectionView.Action?) {
        // status refreshes re-bind every time: keep the same button (and its D-pad focus), only the
        // listener follows the latest action
        val current = extra
        if (action == null) {
            current?.let { head.removeView(it) }
            extra = null
            return
        }
        val button = current ?: DiPlayPillButton(context, DiPlayPillKind.SMALL).also {
            head.addView(it, LayoutParams(-2, -2))
            extra = it
        }
        val title = context.getString(action.title)
        if (button.text.toString() != title) button.text = title
        button.setOnClickListener { action.click() }
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/** `.back`: 64 circle, fill-1 with inset highlight, chevron 30 / stroke 2.4. */
internal class DiPlayRoundButton(context: Context, private val glyph: DiPlayGlyph) : Button(context) {
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    init {
        background = null
        text = ""
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        if (Build.VERSION.SDK_INT >= 21) stateListAnimator = null
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        fill.color = if (isPressed) DiPlayB.Fill1Hover else DiPlayB.Fill1
        val r = width / 2f
        canvas.drawRoundRect(rect, r, r, fill)
        DiPlayB.drawTopHighlight(canvas, rect, r, Color.argb(20, 255, 255, 255), density)
        val s = 30 * density
        canvas.drawDiPlayGlyph(glyph, (width - s) / 2, (height - s) / 2, s, 2.4f, DiPlayB.Label)
        if (isFocused && !isInTouchMode) DiPlayB.drawFocusRing(canvas, rect, r, density)
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
}

// ===================================================================================== picker sheet

/** `.sheet-wrap`: scrim (r32, rgba(6,6,8,.5)) over the panel column and the centred 760-px glass sheet. */
internal class DiPlaySheetLayer(context: Context) : DiPlayOverlayLayer(context) {
    private val density = resources.displayMetrics.density
    private val scrim = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    var onDismiss: (() -> Unit)? = null
    val sheet = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        diPlayGlass(DiPlayGlassVariant.SHEET, 34)
        setPadding(dp(24), dp(22), dp(24), dp(24))
        isClickable = true
    }
    private val title = context.bText("", 30f, 700, DiPlayB.Label, 0f, -.01f, true)
    val cancel = DiPlayPillButton(context, DiPlayPillKind.SMALL).apply { text = context.getString(R.string.cancel) }
    private val list = FrameLayout(context)

    init {
        isClickable = true
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(4), 0)
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            addView(cancel, LinearLayout.LayoutParams(-2, -2))
        }
        sheet.addView(head, LinearLayout.LayoutParams(-1, dp(60)))
        sheet.addView(list, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        addView(sheet, FrameLayout.LayoutParams(dp(760), -2, Gravity.CENTER))
        setOnClickListener { onDismiss?.invoke() }   // a tap on the scrim closes
    }

    fun bind(heading: String, content: View, onCancel: () -> Unit, onPair: (() -> Unit)?) {
        title.text = heading
        cancel.setOnClickListener { onCancel() }
        (content.parent as? ViewGroup)?.removeView(content)
        list.removeAllViews()
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(content, LinearLayout.LayoutParams(-1, -2))
        if (onPair != null) {
            column.addView(DiPlayPickRow(context, context.getString(R.string.pair_another), null, false, DiPlayGlyph.PLUS) { onPair() },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        list.addView(ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(column)
        }, FrameLayout.LayoutParams(-1, -2))
    }

    fun clear() = list.removeAllViews()

    fun focusFirst() {
        if (isInTouchMode) return
        val target = findSelected(list) ?: findFirstFocusable(list) ?: cancel
        target.requestFocus()
    }

    private fun findSelected(group: ViewGroup): View? {
        for (i in 0 until group.childCount) {
            val v = group.getChildAt(i)
            if (v is DiPlayPickRow && v.isSelected) return v
            if (v is ViewGroup) findSelected(v)?.let { return it }
        }
        return null
    }

    private fun findFirstFocusable(group: ViewGroup): View? {
        for (i in 0 until group.childCount) {
            val v = group.getChildAt(i)
            if (v.isFocusable && v.visibility == View.VISIBLE) return v
            if (v is ViewGroup) findFirstFocusable(v)?.let { return it }
        }
        return null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        (sheet.layoutParams as FrameLayout.LayoutParams).width = min(dp(760), max(0, w - dp(32)))
        setMeasuredDimension(w, h)
        sheet.measure(MeasureSpec.makeMeasureSpec((sheet.layoutParams as FrameLayout.LayoutParams).width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(max(0, h - dp(48)), MeasureSpec.AT_MOST))
    }

    override fun drawBeneath(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        val rt = (DiPlayGlassShell.find(this)?.reduceTransparency == true)
        scrim.color = Color.argb(if (rt) 204 else 128, 6, 6, 8)
        canvas.drawRoundRect(rect, 32 * density, 32 * density, scrim)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if ((event.keyCode == KeyEvent.KEYCODE_ESCAPE) && event.action == KeyEvent.ACTION_UP) {
            onDismiss?.invoke(); return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        // focus trap: Tab / D-pad never leaves the sheet
        val next = super.focusSearch(focused, direction)
        return if (next != null && isDescendant(next)) next else focused
    }

    private fun isDescendant(view: View): Boolean {
        var p = view.parent
        while (p != null) { if (p === this) return true; p = p.parent }
        return false
    }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/**
 * `.pick` row: phone glyph, name (25/600/1.3, at most two lines) over its sub line (21, label-2), and the
 * blue check when selected. The name is a Button whose text is exactly the phone's name (real, read-only
 * paired list); the whole row is the touch/focus target.
 */
internal class DiPlayPickRow(
    context: Context,
    nameText: String,
    subText: String?,
    selected: Boolean,
    glyph: DiPlayGlyph = DiPlayGlyph.PHONE,
    private val choose: () -> Unit,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    val nameButton: Button = Button(context).apply {
        text = nameText
        isAllCaps = false
        background = null
        diPlayText(25f, 600, DiPlayB.Label)
        setLineSpacingCompat(this, 1.3f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        setPadding(0, 0, 0, 0)
        if (Build.VERSION.SDK_INT >= 21) stateListAnimator = null
        setOnClickListener { choose() }
        isClickable = false          // touches go to the row; performClick still selects
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setWillNotDraw(false)
        isClickable = true
        isFocusable = true
        isSelected = selected
        minimumHeight = dp(86)
        setPadding(dp(18), dp(10), dp(18), dp(10))
        addView(glyphView(glyph, 30, 2f, DiPlayB.Label2), LayoutParams(dp(36), dp(30)))
        val text = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(nameButton, LayoutParams(-1, -2))
            if (subText != null) addView(context.bText(subText, 21f, 400, DiPlayB.Label2, 0f, singleLine = true),
                LayoutParams(-1, -2).apply { topMargin = dp(2) })
        }
        addView(text, LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
        val check = glyphView(DiPlayGlyph.CHECK, 32, 2.8f, DiPlayB.BlueText).apply {
            visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
        addView(check, LayoutParams(dp(40), dp(32)).apply { marginStart = dp(16) })
        contentDescription = listOfNotNull(nameText, subText).joinToString("，")
        setOnClickListener { choose() }
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        val color = when {
            isPressed -> DiPlayB.Fill3
            isSelected -> DiPlayB.Fill2
            else -> Color.TRANSPARENT
        }
        val r = 22 * density
        if (Color.alpha(color) > 0) { bg.color = color; canvas.drawRoundRect(rect, r, r, bg) }
        if (isFocused && !isInTouchMode) DiPlayB.drawFocusRing(canvas, rect, r, density)
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    private fun dp(value: Int) = (value * density + .5f).toInt()
}

/** CSS line-height for multi-line labels whose text is set once (lines × multiplier × size). */
internal fun setLineSpacingCompat(view: TextView, multiplier: Float) {
    val fm = view.paint.fontMetricsInt
    val natural = fm.descent - fm.ascent
    val target = view.textSize * multiplier
    view.setLineSpacing(target - natural, 1f)
}
