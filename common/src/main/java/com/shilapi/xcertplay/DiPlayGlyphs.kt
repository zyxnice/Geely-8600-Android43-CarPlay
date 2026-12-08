// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * The approved design's original icon set (index.html <symbol>s, 24×24 grid, round caps/joins),
 * drawn natively. Each glyph is a list of stroked path data plus optional filled dots, so the stroke
 * weight is chosen per use exactly as the design's CSS does (2, 2.1, 2.2, 2.4, 2.8, 3).
 */
internal enum class DiPlayGlyph(
    val strokes: List<String>,
    /** Filled dots (SVG circles with fill=currentColor stroke=none): cx, cy, r. */
    val dots: List<FloatArray> = emptyList(),
    /** Stroked circles (plain SVG <circle> under fill:none): cx, cy, r. */
    val circles: List<FloatArray> = emptyList(),
) {
    USB(listOf("M12 20V4.2", "M9.6 6.4 12 3.6l2.4 2.8", "M12 15.2 7.4 12.4V9.6", "M12 12.6l4.6-2.4V8.4",
        "M15.3 6.1h2.6v2.6h-2.6z"), circles = listOf(floatArrayOf(7.4f, 8.3f, 1.3f), floatArrayOf(12f, 20f, 1.6f))),
    WIFI(listOf("M3.2 9.3a12.4 12.4 0 0 1 17.6 0", "M6.3 12.6a8 8 0 0 1 11.4 0", "M9.4 15.9a3.7 3.7 0 0 1 5.2 0"),
        dots = listOf(floatArrayOf(12f, 19.2f, 1.25f))),
    CHECK(listOf("M5.2 12.6 9.8 17 18.8 7.4")),
    CHEVRON_RIGHT(listOf("M9.2 5.4 15.8 12l-6.6 6.6")),
    CHEVRON_LEFT(listOf("M14.8 5.4 8.2 12l6.6 6.6")),
    HOME(listOf("M3.8 10.6 12 4l8.2 6.6", "M6 9.2v10.3h4.3v-5.4h3.4v5.4H18V9.2")),
    INFO(listOf("M12 11v5.6"), dots = listOf(floatArrayOf(12f, 7.7f, 1.15f)), circles = listOf(floatArrayOf(12f, 12f, 8.8f))),
    // <rect> elements are written as the equivalent rounded-rect paths (same x/y/width/height/rx).
    PHONE(listOf("M9.6 2.8h4.8a2.8 2.8 0 0 1 2.8 2.8v12.8a2.8 2.8 0 0 1-2.8 2.8H9.6a2.8 2.8 0 0 1-2.8-2.8V5.6a2.8 2.8 0 0 1 2.8-2.8z",
        "M10.4 5.6h3.2")),
    LINK(listOf("M10.2 13.8a4 4 0 0 0 5.7 0l2.9-2.9a4 4 0 0 0-5.7-5.7l-1.1 1.1",
        "M13.8 10.2a4 4 0 0 0-5.7 0l-2.9 2.9a4 4 0 0 0 5.7 5.7l1.1-1.1")),
    DISPLAY(listOf("M5.4 4.6h13.2a2.4 2.4 0 0 1 2.4 2.4v7.6a2.4 2.4 0 0 1-2.4 2.4H5.4A2.4 2.4 0 0 1 3 14.6V7a2.4 2.4 0 0 1 2.4-2.4z",
        "M8.8 20.2h6.4")),
    SOUND(listOf("M4 9.4h3.4L12 5.4v13.2l-4.6-4H4z", "M15.6 9a4.2 4.2 0 0 1 0 6", "M18.2 6.4a8 8 0 0 1 0 11.2")),
    HUD(listOf("M7.4 20v-6.4a4 4 0 0 1 4-4h7.2", "M15.4 6.2l3.4 3.4-3.4 3.4")),
    SLIDERS(listOf("M4 7.4h8.6", "M17.4 7.4H20", "M4 16.6h2.6", "M11.4 16.6H20"),
        circles = listOf(floatArrayOf(15f, 7.4f, 2.3f), floatArrayOf(9f, 16.6f, 2.3f))),
    LOCK(listOf("M8 10.4h8a2.2 2.2 0 0 1 2.2 2.2v5.2a2.2 2.2 0 0 1-2.2 2.2H8a2.2 2.2 0 0 1-2.2-2.2v-5.2A2.2 2.2 0 0 1 8 10.4z",
        "M8.7 10.4V8a3.3 3.3 0 0 1 6.6 0v2.4")),
    X(listOf("M7 7l10 10M17 7 7 17")),
    PLUS(listOf("M12 5.6v12.8M5.6 12h12.8")),
    RETRY(listOf("M19 12.2A7 7 0 1 1 16.9 7", "M19.2 4.4v4.2H15")),
    ALERT(listOf("M12 7v6.2"), dots = listOf(floatArrayOf(12f, 16.9f, 1.2f))),
    CABLE(listOf("M8 3.5v4", "M12 3.5v4",
        "M7.4 7.5h5.2a1.4 1.4 0 0 1 1.4 1.4v2.8a1.4 1.4 0 0 1-1.4 1.4H7.4A1.4 1.4 0 0 1 6 11.7V8.9a1.4 1.4 0 0 1 1.4-1.4z",
        "M10 13.1v2.4a4 4 0 0 0 4 4h6"));

    /** Unit path (24 grid) built once. */
    val path: Path by lazy {
        Path().apply {
            for (d in strokes) addPath(DiPlaySvgPath.parse(d))
            for (c in circles) addCircle(c[0], c[1], c[2], Path.Direction.CW)
        }
    }
}

/** Minimal SVG path-data parser (M L H V C S Q T A Z, absolute and relative) used by [DiPlayGlyph]. */
internal object DiPlaySvgPath {
    fun parse(d: String): Path {
        val path = Path()
        // Arc flags in this icon set are always space-separated, so plain number tokens suffice.
        val tokens = Regex("[MmLlHhVvCcSsQqTtAaZz]|-?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?")
            .findAll(d).map { it.value }.toList()
        var i = 0
        var cmd = ' '
        var x = 0f
        var y = 0f
        var sx = 0f
        var sy = 0f
        var lcx = 0f
        var lcy = 0f
        fun num(): Float = tokens[i++].toFloat()
        while (i < tokens.size) {
            val t = tokens[i]
            if (t[0].isLetter()) {
                cmd = t[0]
                i++
                if (cmd == 'Z' || cmd == 'z') { path.close(); x = sx; y = sy; lcx = x; lcy = y; continue }
            }
            val rel = cmd.isLowerCase()
            val ox = if (rel) x else 0f
            val oy = if (rel) y else 0f
            when (cmd.uppercaseChar()) {
                'M' -> {
                    x = num() + ox; y = num() + oy
                    path.moveTo(x, y); sx = x; sy = y; lcx = x; lcy = y
                    cmd = if (rel) 'l' else 'L'          // subsequent pairs are implicit line-tos
                }
                'L' -> { x = num() + ox; y = num() + oy; path.lineTo(x, y); lcx = x; lcy = y }
                'H' -> { x = num() + ox; path.lineTo(x, y); lcx = x; lcy = y }
                'V' -> { y = num() + oy; path.lineTo(x, y); lcx = x; lcy = y }
                'C' -> {
                    val x1 = num() + ox; val y1 = num() + oy
                    val x2 = num() + ox; val y2 = num() + oy
                    x = num() + ox; y = num() + oy
                    path.cubicTo(x1, y1, x2, y2, x, y); lcx = x2; lcy = y2
                }
                'S' -> {
                    val x1 = 2 * x - lcx; val y1 = 2 * y - lcy
                    val x2 = num() + ox; val y2 = num() + oy
                    x = num() + ox; y = num() + oy
                    path.cubicTo(x1, y1, x2, y2, x, y); lcx = x2; lcy = y2
                }
                'Q' -> {
                    val x1 = num() + ox; val y1 = num() + oy
                    x = num() + ox; y = num() + oy
                    path.quadTo(x1, y1, x, y); lcx = x1; lcy = y1
                }
                'T' -> {
                    val x1 = 2 * x - lcx; val y1 = 2 * y - lcy
                    x = num() + ox; y = num() + oy
                    path.quadTo(x1, y1, x, y); lcx = x1; lcy = y1
                }
                'A' -> {
                    val rx = num(); val ry = num(); val rot = num()
                    val large = num() != 0f; val sweep = num() != 0f
                    val nx = num() + ox; val ny = num() + oy
                    arcTo(path, x, y, rx, ry, rot, large, sweep, nx, ny)
                    x = nx; y = ny; lcx = x; lcy = y
                }
                else -> error("unsupported path command $cmd in $d")
            }
        }
        return path
    }

    /** SVG endpoint arc → cubic Béziers (W3C SVG 1.1 implementation notes F.6). */
    fun arcTo(path: Path, x1: Float, y1: Float, rxIn: Float, ryIn: Float, angle: Float,
              large: Boolean, sweep: Boolean, x2: Float, y2: Float) {
        if (x1 == x2 && y1 == y2) return
        var rx = abs(rxIn).toDouble()
        var ry = abs(ryIn).toDouble()
        if (rx == 0.0 || ry == 0.0) { path.lineTo(x2, y2); return }
        val phi = Math.toRadians(angle.toDouble())
        val cosP = cos(phi)
        val sinP = sin(phi)
        val dx = (x1 - x2) / 2.0
        val dy = (y1 - y2) / 2.0
        val x1p = cosP * dx + sinP * dy
        val y1p = -sinP * dx + cosP * dy
        val lambda = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
        if (lambda > 1) { rx *= sqrt(lambda); ry *= sqrt(lambda) }
        val num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
        val den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
        var coef = sqrt(maxOf(0.0, num / den))
        if (large == sweep) coef = -coef
        val cxp = coef * rx * y1p / ry
        val cyp = -coef * ry * x1p / rx
        val cx = cosP * cxp - sinP * cyp + (x1 + x2) / 2.0
        val cy = sinP * cxp + cosP * cyp + (y1 + y2) / 2.0
        fun ang(ux: Double, uy: Double, vx: Double, vy: Double): Double {
            val a = atan2(ux * vy - uy * vx, ux * vx + uy * vy)
            return a
        }
        val theta1 = ang(1.0, 0.0, (x1p - cxp) / rx, (y1p - cyp) / ry)
        var delta = ang((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
        if (!sweep && delta > 0) delta -= 2 * PI
        if (sweep && delta < 0) delta += 2 * PI
        val segments = ceil(abs(delta) / (PI / 2)).toInt().coerceAtLeast(1)
        val step = delta / segments
        var t = theta1
        for (s in 0 until segments) {
            val t2 = t + step
            val k = 4.0 / 3.0 * tan((t2 - t) / 4)
            val e1x = cos(t) - k * sin(t); val e1y = sin(t) + k * cos(t)
            val e2x = cos(t2) + k * sin(t2); val e2y = sin(t2) - k * cos(t2)
            val ex = cos(t2); val ey = sin(t2)
            fun mapX(px: Double, py: Double) = (cx + rx * px * cosP - ry * py * sinP).toFloat()
            fun mapY(px: Double, py: Double) = (cy + rx * px * sinP + ry * py * cosP).toFloat()
            path.cubicTo(mapX(e1x, e1y), mapY(e1x, e1y), mapX(e2x, e2y), mapY(e2x, e2y), mapX(ex, ey), mapY(ex, ey))
            t = t2
        }
    }
}

/**
 * Stroked glyph drawable: [sizePx] is the CSS box (e.g. 30 for .ic), [strokeUnits] the CSS
 * stroke-width in 24-grid user units, as in `stroke-width: 2` on a 24-viewBox symbol.
 */
internal class DiPlayGlyphDrawable(
    private val glyph: DiPlayGlyph,
    private val sizePx: Int,
    private val strokeUnits: Float,
    color: Int,
) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    var color: Int
        get() = stroke.color
        set(value) { if (stroke.color != value) { stroke.color = value; dot.color = value; invalidateSelf() } }

    override fun getIntrinsicWidth() = sizePx
    override fun getIntrinsicHeight() = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val size = minOf(b.width(), b.height()).toFloat()
        canvas.drawDiPlayGlyphWith(glyph, b.left + (b.width() - size) / 2, b.top + (b.height() - size) / 2,
            size, strokeUnits, stroke, dot)
    }

    override fun setAlpha(alpha: Int) { stroke.alpha = alpha; dot.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { stroke.colorFilter = colorFilter; dot.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

// Shared paints for onDraw callers (UI thread only), so drawing a glyph allocates nothing per frame.
private val glyphStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
}
private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG)

/**
 * Paths pre-transformed to device pixels: API18's hardware renderer rasterises a path at its local
 * scale and then stretches the texture, so drawing the 24-unit path under canvas.scale() would blur.
 */
private val scaledGlyphs = LinkedHashMap<Long, Path>(32, .75f, true)

private fun scaledPath(glyph: DiPlayGlyph, size: Float): Path {
    val key = (glyph.ordinal.toLong() shl 32) or java.lang.Float.floatToIntBits(size).toLong().and(0xffffffffL)
    return scaledGlyphs.getOrPut(key) {
        Path().also { glyph.path.transform(android.graphics.Matrix().apply { setScale(size / 24f, size / 24f) }, it) }
    }.also { scaledGlyphs.trimLru(96) }
}

private fun Canvas.drawDiPlayGlyphWith(glyph: DiPlayGlyph, left: Float, top: Float, size: Float, strokeUnits: Float,
                                       stroke: Paint, fill: Paint) {
    val unit = size / 24f
    stroke.strokeWidth = strokeUnits * unit
    save()
    translate(left, top)
    drawPath(scaledPath(glyph, size), stroke)
    for (d in glyph.dots) drawCircle(d[0] * unit, d[1] * unit, d[2] * unit, fill)
    restore()
}

/** Draws [glyph] in a [size]-px box at ([left],[top]); [strokeUnits] is the CSS stroke-width (24 grid). */
internal fun Canvas.drawDiPlayGlyph(glyph: DiPlayGlyph, left: Float, top: Float, size: Float, strokeUnits: Float, color: Int) {
    glyphStroke.color = color
    glyphFill.color = color
    drawDiPlayGlyphWith(glyph, left, top, size, strokeUnits, glyphStroke, glyphFill)
}
