// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.shilapi.xcertplay.host.R
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Cancellation of background glass work. The long loops (environment pixels, blurs, downsample, glass rows,
 * shadow) poll it between rows/passes and stop there by throwing [CancellationException], so released or
 * resized work ends within one row instead of finishing a whole stale build on the single worker. A single
 * BitmapFactory decode / Skia draw cannot be interrupted: the check right after it is the boundary.
 */
internal class DiPlayGlassToken {
    @Volatile var cancelled = false
        private set

    fun cancel() { if (this !== NONE) cancelled = true }

    fun check(stage: String) {
        probe?.invoke(this, stage)
        if (cancelled) throw CancellationException("glass work cancelled at $stage")
    }

    companion object {
        /** Never cancelled: direct calls (golden tests). */
        val NONE = DiPlayGlassToken()
        /** Test seam only: observes every checkpoint (it may block or throw to model a slow or failing step). */
        @Volatile var probe: ((DiPlayGlassToken, String) -> Unit)? = null
    }
}

/**
 * Pixel port of the approved mac-b-refined glass.js `renderGlass` (scripts/appleui-material/glass.js,
 * SHA-256 34396f0b…). The environment (content layer) is NOT drawn here: it ships as the lossless
 * PNG the approved drawEnvironment produced (generate_material.py). Everything below works in design px
 * (= dp on the 160dpi target), on plain arrays, so the unit test can compare it with Chrome's output.
 *
 * Sources are stored as interleaved unsigned RGB bytes (sharp/light at full size, medium/heavy at half
 * size) instead of glass.js' Float32Array: the blurred levels lose < 0.5 of a level, which keeps the
 * retained memory at ~3 bytes/px for the full-size levels on the API18 head unit.
 */
internal object DiPlayGlassKit {
    class Source(val data: ByteArray, val w: Int, val h: Int, val scale: Int)

    class Environment(val w: Int, val h: Int, val sharp: Source, val light: Source, val medium: Source, val heavy: Source) {
        val retainedBytes: Long get() = listOf(sharp, light, medium, heavy).sumOf { it.data.size.toLong() }
    }

    /** One glass.js VARIANTS entry; values copied verbatim. */
    class Variant(
        val bevel: Float, val refract: Float, val spread: Float, val zoom: Float,
        val interior: Int, val rim: Int, val sat: Float, val gain: Float,
        val tint: FloatArray, val tintA: Float, val tintRim: Float, val haze: Float, val spec: Float,
    )

    // Source levels (index into Environment): 0 sharp, 1 light, 2 medium, 3 heavy
    private const val SHARP = 0
    private const val LIGHT = 1
    private const val MEDIUM = 2
    private const val HEAVY = 3

    val VARIANTS: Map<String, Variant> = mapOf(
        "panel" to Variant(26f, 14f, .012f, 0f, HEAVY, LIGHT, 1.10f, .86f, floatArrayOf(20f, 21f, 25f), .52f, .18f, .022f, .80f),
        "sidebar" to Variant(26f, 14f, .012f, 0f, HEAVY, LIGHT, 1.10f, .86f, floatArrayOf(20f, 21f, 25f), .50f, .18f, .022f, .80f),
        "sheet" to Variant(26f, 14f, .012f, 0f, HEAVY, LIGHT, 1.05f, .74f, floatArrayOf(24f, 25f, 29f), .64f, .26f, .024f, .85f),
        "control" to Variant(20f, 12f, .018f, .030f, MEDIUM, SHARP, 1.15f, .92f, floatArrayOf(26f, 27f, 31f), .34f, .10f, .055f, 1.0f),
        "tile" to Variant(26f, 16f, .018f, .035f, MEDIUM, SHARP, 1.12f, .88f, floatArrayOf(24f, 25f, 29f), .40f, .12f, .045f, 1.0f),
        // selected tile: the same neutral glass, lifted (more luminous, milkier), no coloured tint
        "tileOn" to Variant(26f, 16f, .018f, .035f, MEDIUM, SHARP, 1.06f, .94f, floatArrayOf(58f, 60f, 66f), .40f, .14f, .080f, 1.15f),
    )

    private const val LX = -0.34f
    private const val LY = -0.94f

    /** Builds the four source levels from opaque RGB bytes, mirroring glass.js buildEnvironment. */
    fun buildEnvironment(rgb: ByteArray, w: Int, h: Int, token: DiPlayGlassToken = DiPlayGlassToken.NONE): Environment {
        require(rgb.size == w * h * 3)
        val sharp = Source(rgb, w, h, 1)
        val light = Source(blur(rgb, w, h, 2, 2, token), w, h, 1)
        val half = downsample(rgb, w, h, 2, token)
        val (w2, h2) = (w + 1) / 2 to (h + 1) / 2
        val medium = Source(blurFixed(half.copyOf(), w2, h2, 3, 3, token), w2, h2, 2)   // sigma ≈ 7 px
        val heavy = Source(blurFixed(half, w2, h2, 6, 3, token), w2, h2, 2)             // sigma ≈ 13 px
        return Environment(w, h, sharp, light, medium, heavy)
    }

    private fun level(env: Environment, which: Int) = when (which) {
        SHARP -> env.sharp
        LIGHT -> env.light
        MEDIUM -> env.medium
        else -> env.heavy
    }

    // Fixed-point (8 fractional bits) separable box blur, one channel at a time to bound memory. The bytes
    // are widened straight into the per-channel plane, so no full-size fixed-point copy of the image exists.
    private fun blur(rgb: ByteArray, w: Int, h: Int, r: Int, passes: Int, token: DiPlayGlassToken): ByteArray =
        blurChannels(w, h, r, passes, token) { plane, c ->
            for (y in 0 until h) {
                token.check("blur")
                var o = y * w * 3 + c
                for (i in y * w until (y + 1) * w) {
                    plane[i] = (rgb[o].toInt() and 0xff) shl 8
                    o += 3
                }
            }
        }

    private fun blurFixed(fixed: IntArray, w: Int, h: Int, r: Int, passes: Int, token: DiPlayGlassToken): ByteArray =
        blurChannels(w, h, r, passes, token) { plane, c ->
            for (i in 0 until w * h) plane[i] = fixed[i * 3 + c]
        }

    // Polls [token] once per row / column, outside the per-pixel loops. [load] fills the plane of channel c.
    private inline fun blurChannels(
        w: Int, h: Int, r: Int, passes: Int, token: DiPlayGlassToken, load: (IntArray, Int) -> Unit,
    ): ByteArray {
        val out = ByteArray(w * h * 3)
        val a = IntArray(w * h)
        val b = IntArray(w * h)
        val n = 2 * r + 1
        for (c in 0 until 3) {
            token.check("blur")
            load(a, c)
            repeat(passes) {
                for (y in 0 until h) {                                  // horizontal a -> b
                    token.check("blur")
                    val row = y * w
                    var acc = 0L
                    for (k in -r..r) acc += a[row + k.coerceIn(0, w - 1)]
                    for (x in 0 until w) {
                        b[row + x] = ((acc + n / 2) / n).toInt()
                        acc += a[row + min(w - 1, x + r + 1)] - a[row + max(0, x - r)]
                    }
                }
                for (x in 0 until w) {                                  // vertical b -> a
                    token.check("blur")
                    var acc = 0L
                    for (k in -r..r) acc += b[k.coerceIn(0, h - 1) * w + x]
                    for (y in 0 until h) {
                        a[y * w + x] = ((acc + n / 2) / n).toInt()
                        acc += b[min(h - 1, y + r + 1) * w + x] - b[max(0, y - r) * w + x]
                    }
                }
            }
            for (i in 0 until w * h) out[i * 3 + c] = ((a[i] + 128) shr 8).coerceIn(0, 255).toByte()
        }
        return out
    }

    private fun downsample(rgb: ByteArray, w: Int, h: Int, f: Int, token: DiPlayGlassToken): IntArray {
        val w2 = (w + f - 1) / f
        val h2 = (h + f - 1) / f
        val out = IntArray(w2 * h2 * 3)
        for (y in 0 until h2) for (x in 0 until w2) {
            if (x == 0) token.check("downsample")
            var r = 0
            var g = 0
            var b = 0
            for (j in 0 until f) for (i in 0 until f) {
                val o = (min(h - 1, y * f + j) * w + min(w - 1, x * f + i)) * 3
                r += rgb[o].toInt() and 0xff; g += rgb[o + 1].toInt() and 0xff; b += rgb[o + 2].toInt() and 0xff
            }
            val o = (y * w2 + x) * 3
            val n = f * f
            out[o] = (r shl 8) / n; out[o + 1] = (g shl 8) / n; out[o + 2] = (b shl 8) / n
        }
        return out
    }

    // bilinear sample of one channel, same clamping as glass.js sample()
    private fun sample(src: Source, x: Float, y: Float, c: Int): Float {
        var fx = x / src.scale - .5f
        var fy = y / src.scale - .5f
        if (fx < 0f) fx = 0f
        if (fy < 0f) fy = 0f
        if (fx > src.w - 1.001f) fx = src.w - 1.001f
        if (fy > src.h - 1.001f) fy = src.h - 1.001f
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val tx = fx - x0
        val ty = fy - y0
        val d = src.data
        val o00 = (y0 * src.w + x0) * 3 + c
        val o10 = o00 + 3
        val o01 = o00 + src.w * 3
        val o11 = o01 + 3
        val p00 = (d[o00].toInt() and 0xff).toFloat()
        val p10 = (d[o10].toInt() and 0xff).toFloat()
        val p01 = (d[o01].toInt() and 0xff).toFloat()
        val p11 = (d[o11].toInt() and 0xff).toFloat()
        val a = p00 + (p10 - p00) * tx
        val b = p01 + (p11 - p01) * tx
        return a + (b - a) * ty
    }

    private fun clamp255(v: Float): Int = Math.rint(v.toDouble()).toInt().coerceIn(0, 255)

    /**
     * Port of renderGlass(cv, env, rect, radius, variant). Returns unpremultiplied ARGB, w*h,
     * for the surface at [x],[y] (top-left in environment coordinates) of size [w]×[h].
     */
    fun render(
        env: Environment, x: Float, y: Float, w: Int, h: Int, radius: Float, variantName: String,
        token: DiPlayGlassToken = DiPlayGlassToken.NONE,
    ): IntArray {
        val v = VARIANTS[variantName] ?: VARIANTS.getValue("panel")
        val out = IntArray(w * h)
        val r = min(radius, min(w / 2f, h / 2f))
        val cx = w / 2f
        val cy = h / 2f
        val hx = w / 2f - r
        val hy = h / 2f - r
        val gcx = x + cx
        val gcy = y + cy
        val bevel = min(v.bevel, min(r * .95f + 4f, h / 2f))
        val srcI = level(env, v.interior)
        val srcR = level(env, v.rim)
        val tr = v.tint[0]
        val tg = v.tint[1]
        val tb = v.tint[2]
        for (j in 0 until h) {
            token.check("render")
            val py = j + .5f
            val dy = py - cy
            val ady = abs(dy) - hy
            val sy = if (dy < 0f) -1f else 1f
            for (i in 0 until w) {
                val px = i + .5f
                val dx = px - cx
                val adx = abs(dx) - hx
                val sx = if (dx < 0f) -1f else 1f
                val dist: Float
                val nx: Float
                val ny: Float
                if (adx > 0f && ady > 0f) {
                    val l = sqrt(adx * adx + ady * ady).let { if (it == 0f) 1e-6f else it }
                    dist = r - l; nx = adx / l * sx; ny = ady / l * sy
                } else if (adx > ady) {
                    dist = r - adx; nx = sx; ny = 0f
                } else {
                    dist = r - ady; nx = 0f; ny = sy
                }
                val alpha = dist + .5f
                if (alpha <= 0f) { out[j * w + i] = 0; continue }

                var s = dist / bevel
                if (s > 1f) s = 1f
                if (s < 0f) s = 0f
                val k = 1f - s
                val ease = s * s * (3f - 2f * s)

                var gx = x + px
                var gy = y + py
                if (v.zoom != 0f) { gx = gcx + (gx - gcx) * (1f - v.zoom); gy = gcy + (gy - gcy) * (1f - v.zoom) }

                var red: Float
                var green: Float
                var blue: Float
                val disp = v.refract * k * (.55f + .45f * k)
                if (disp > .04f) {
                    val dr = disp * (1f - v.spread)
                    val db = disp * (1f + v.spread)
                    red = sample(srcR, gx - nx * dr, gy - ny * dr, 0)
                    green = sample(srcR, gx - nx * disp, gy - ny * disp, 1)
                    blue = sample(srcR, gx - nx * db, gy - ny * db, 2)
                    if (ease > .001f && srcI !== srcR) {
                        val ix = gx - nx * disp
                        val iy = gy - ny * disp
                        red += (sample(srcI, ix, iy, 0) - red) * ease
                        green += (sample(srcI, ix, iy, 1) - green) * ease
                        blue += (sample(srcI, ix, iy, 2) - blue) * ease
                    }
                } else {
                    red = sample(srcI, gx, gy, 0); green = sample(srcI, gx, gy, 1); blue = sample(srcI, gx, gy, 2)
                }

                val lum = .2126f * red + .7152f * green + .0722f * blue
                red = (lum + (red - lum) * v.sat) * v.gain
                green = (lum + (green - lum) * v.sat) * v.gain
                blue = (lum + (blue - lum) * v.sat) * v.gain

                val ta = v.tintRim + (v.tintA - v.tintRim) * ease
                red = red * (1f - ta) + tr * ta; green = green * (1f - ta) + tg * ta; blue = blue * (1f - ta) + tb * ta

                red += (255f - red) * v.haze; green += (255f - green) * v.haze; blue += (255f - blue) * v.haze

                val facing = nx * LX + ny * LY
                val f1 = if (facing > 0f) facing else 0f
                val f2 = if (facing < 0f) -facing else 0f
                var line = 1.7f - dist
                if (line < 0f) line = 0f
                if (line > 1f) line = 1f
                val spec = v.spec * (line * (.16f + .70f * f1 * f1 + .34f * f2 * f2) + k * k * k * (.10f * f1 + .07f * f2))
                red += (255f - red) * spec; green += (255f - green) * spec; blue += (255f - blue) * spec

                val a = if (alpha >= 1f) 255 else clamp255(alpha * 255f)
                out[j * w + i] = (a shl 24) or (clamp255(red) shl 16) or (clamp255(green) shl 8) or clamp255(blue)
            }
        }
        return out
    }
}

/** Box-shadow spec in design px: offset-y, blur radius, spread, alpha of black. */
internal class DiPlayShadowSpec(val offsetY: Float, val blur: Float, val spread: Float, val alpha: Float) {
    companion object {
        val GLASS = DiPlayShadowSpec(20f, 40f, -18f, .6f)   // .glass  0 20px 40px -18px rgba(0,0,0,.6)
        val SHEET = DiPlayShadowSpec(30f, 60f, -20f, .7f)   // .sheet  0 30px 60px -20px rgba(0,0,0,.7)
    }
}

/**
 * Owns the decoded environment and the bounded glass/shadow bitmap cache. There is one store per process
 * ([shared], application context only), used by every attached shell, so a screen that rebuilds its view
 * tree (DiPlayActivity.render) reuses the environment and the glass instead of decoding and blurring again.
 * Rendering runs on one background thread; results are posted to the main thread.
 *
 * Lifetime: the environment and its glass belong to one [Epoch] (one window size). A size change by the
 * owning shell (the most recently attached shell that the user can see) cancels that epoch only; shadows do
 * not depend on the environment and stay until [release]. [release] (projection revealed with no other
 * visible shell, memory trim, last shell detached) cancels everything. Cancelled work stops at its next
 * [DiPlayGlassToken] checkpoint, posts nothing and is never latched as a failure; a queued stale task does
 * not even keep the old environment alive. A real failure is latched until the next release/size change,
 * so it is never retried from every draw.
 */
internal class DiPlayGlassStore private constructor(private val context: Context) {
    private class Epoch {
        val token = DiPlayGlassToken()
        /** The blurred source levels; null until built (cold path: by the environment task; warm path: lazily). */
        @Volatile var env: DiPlayGlassKit.Environment? = null
        /** The published environment raster (the shell's background; the warm path derives the levels from it). */
        @Volatile var bitmap: Bitmap? = null
        @Volatile var published = false
        // Per-epoch timing, logged once when the first batch of requested glass is complete (main thread).
        var startedAt = 0L
        @Volatile var decodeMs = -1L
        @Volatile var levelsMs = -1L
        var hits = 0
        var packaged = 0
        var misses = 0
        var batchLogged = false
        var panelDrawn = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var epoch = Epoch()
    private var lifetime = DiPlayGlassToken()   // shadows
    var envBitmap: Bitmap? = null
        private set
    private var envW = 0
    private var envH = 0
    private var envLoading = false
    private val cache = LinkedHashMap<String, Bitmap>(16, .75f, true)
    private var cacheBytes = 0L
    private val pending = HashMap<String, MutableList<WeakReference<View>>>()
    private val inFlight = HashSet<String>()
    private val failed = HashSet<String>()
    private var envFailed = false
    private var refusalLogged = false
    private val users = ArrayList<View>()

    /**
     * Ensures the environment for [w]×[h] design px; returns true when ready. Only the owning shell (or
     * any caller while no user is visible) may switch the size: another visible shell of a different size
     * keeps its opaque fallback instead of cancelling the owner's legitimate work.
     */
    fun ensure(w: Int, h: Int, requester: View?): Boolean {
        if (w <= 0 || h <= 0) return false
        if (w == envW && h == envH && epoch.published) return true
        if (w != envW || h != envH) {
            val owner = owner()
            if (owner != null && requester !== owner) {
                if (!refusalLogged) Log.i(TAG, "environment ${w}x$h refused: another visible shell owns ${envW}x$envH")
                refusalLogged = true
                return false
            }
            dropEpoch()
            envW = w
            envH = h
        }
        if (envFailed) return false          // latched: the opaque fallback stays until the next release
        if (requester != null) waitFor(ENV, requester)
        if (envLoading) return false
        envLoading = true
        val e = epoch
        val app = context.applicationContext
        val started = android.os.SystemClock.uptimeMillis()
        e.startedAt = started
        Log.i(TAG, "environment ${w}x$h loading")
        executor.execute {
            if (e.token.cancelled) return@execute   // released/resized while queued
            val result = runCatching { loadForEpoch(app, w, h, e) }
            if (result.exceptionOrNull() is CancellationException) return@execute
            main.post {
                if (e !== epoch) { result.getOrNull()?.first?.recycle(); return@post }   // never published
                envLoading = false
                result.onSuccess { (bitmap, built) ->
                    envBitmap = bitmap
                    e.bitmap = bitmap
                    e.env = built
                    e.published = true
                    Log.i(TAG, "environment ${w}x$h ready in ${android.os.SystemClock.uptimeMillis() - started} ms")
                }.onFailure {
                    envFailed = true
                    Log.w(TAG, "Environment unavailable; keeping the opaque fallback", it)
                }
                wake(ENV)
            }
        }
        return false
    }

    /** True when the environment (ready or loading) is the one for a shell of [w]×[h] design px. */
    fun serves(w: Int, h: Int): Boolean = w == envW && h == envH

    /**
     * Returns the cached glass bitmap or schedules it (the view is invalidated when it is ready). The task
     * prefers exact precomputed assets, then the versioned disk cache. Only a miss needs blur levels.
     */
    fun glass(variant: String, x: Int, y: Int, w: Int, h: Int, radius: Int, requester: View): Bitmap? {
        if (!ensure(envW, envH, requester)) return null
        val key = "$GLASS$variant|$x|$y|$w|$h|$radius"
        cache[key]?.let { return it }
        if (key in failed) return null
        waitFor(key, requester)
        if (!inFlight.add(key)) return null
        val e = epoch
        val ew = envW
        val eh = envH
        val diskKey = "${ew}x$eh|$key"
        val piece = DiPlayGlassAssets.pieces[diskKey]
        val task = Runnable {
            // stale (released/resized while queued): no work, and a dropped epoch no longer holds its environment
            if (e.token.cancelled || !e.published) return@Runnable
            var computed: IntArray? = null
            var packaged = false
            val result = runCatching {
                val asset = piece?.let { readAsset(it, e.token) }
                packaged = asset != null
                e.token.check("lookup")
                val cached = asset ?: if (w > 0 && h > 0) disk?.read(ew, eh, diskKey, w, h) else null
                e.token.check("lookup")
                val px = cached ?: run {
                    val built = e.env ?: buildLevels(e, ew, eh)
                    DiPlayGlassKit.render(built, x.toFloat(), y.toFloat(), w, h, radius.toFloat(), variant, e.token)
                        .also { computed = it }
                }
                e.token.check("bitmap")
                Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            }
            if (result.exceptionOrNull() is CancellationException) return@Runnable
            result.exceptionOrNull()?.let { Log.w(TAG, "Glass render failed for $variant", it) }
            val px = computed
            main.post {
                val published = finish(e.token, key, result.getOrNull(), e, hit = px == null, packaged = packaged)
                // Persist only what the main thread has just published to the current epoch, through the bounded
                // write owner (held pixel bytes capped, dropped on overflow, cancelled with the epoch's token): a
                // write never runs ahead of the visible generation and never outlives a release or resize.
                if (published && px != null) writer?.offer(e.token, ew, eh, diskKey, w, h, px)
            }
        }
        // The label-sized Home button can vary by font/locale. Queue its expensive fallback only
        // after this draw has submitted all fixed surfaces, including the much larger main panel.
        if (piece == null && variant == "control" && DiPlayGlassAssets.supports(ew, eh)) {
            main.post { if (!e.token.cancelled) executor.execute(task) }
        } else {
            executor.execute(task)
        }
        return null
    }

    private fun readAsset(piece: DiPlayGlassAssets.Piece, token: DiPlayGlassToken): IntArray? {
        return try {
            context.assets.open(piece.path).use { DiPlayGlassAssets.read(piece, it, token) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Precomputed glass rejected for ${piece.key}, using fallback", error)
            null
        }
    }

    /** First panel draw for this epoch, not the display compositor's presentation time. */
    fun panelDrawn() {
        if (epoch.panelDrawn) return
        epoch.panelDrawn = true
        Log.i(TAG, "glass ${envW}x$envH panel drawn in ${android.os.SystemClock.uptimeMillis() - epoch.startedAt} ms")
    }

    /** Warm path: the levels of [e] from its published raster, built once on the worker (cancellable). */
    private fun buildLevels(e: Epoch, w: Int, h: Int): DiPlayGlassKit.Environment {
        e.env?.let { return it }
        val bitmap = e.bitmap ?: throw CancellationException("environment dropped")
        val started = android.os.SystemClock.uptimeMillis()
        val built = DiPlayGlassKit.buildEnvironment(pixelsOf(bitmap, w, h, e.token), w, h, e.token)
        e.env = built
        e.levelsMs = android.os.SystemClock.uptimeMillis() - started
        return built
    }

    /** The disk cache (ADR-0019), created on first use on a background thread; null if it cannot be set up. */
    private val disk: DiPlayGlassDiskCache? by lazy {
        runCatching {
            val app = context.applicationContext
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            @Suppress("DEPRECATION") val code = info.versionCode.toLong()
            val name = DiPlayGlassDiskCache.versionName(DiPlayGlassDiskCache.FORMAT, DiPlayGlassDiskCache.KIT,
                code, info.lastUpdateTime)
            DiPlayGlassDiskCache(File(app.cacheDir, DISK_DIR), { name })
        }.onFailure { Log.w(TAG, "glass disk cache unavailable (${it.message})") }.getOrNull()
            ?.also { cache ->
                writer = DiPlayGlassDiskWriter(cache, { diskExecutor })
                diskExecutor.execute { cache.sweep() }
            }
    }

    /** The bounded owner of pending cache writes; set with [disk] (worker thread), read on the main thread. */
    @Volatile private var writer: DiPlayGlassDiskWriter? = null

    /** Pixel bytes held by queued/running cache writes (diagnostics / tests). */
    internal val pendingDiskBytes: Long get() = writer?.heldBytes ?: 0L

    /** Standard windows never warm the disk cache or compute levels before the first glass request. */
    private fun loadForEpoch(app: Context, w: Int, h: Int, e: Epoch): Pair<Bitmap, DiPlayGlassKit.Environment?> {
        val started = android.os.SystemClock.uptimeMillis()
        val bitmap = decodeRaster(app, w, h, e.token)
        e.decodeMs = android.os.SystemClock.uptimeMillis() - started
        try {
            if (DiPlayGlassAssets.supports(w, h) || disk?.hasAny(w, h) == true) return bitmap to null
            val levelsStarted = android.os.SystemClock.uptimeMillis()
            val built = DiPlayGlassKit.buildEnvironment(pixelsOf(bitmap, w, h, e.token), w, h, e.token)
            e.levelsMs = android.os.SystemClock.uptimeMillis() - levelsStarted
            return bitmap to built
        } catch (cancelled: CancellationException) {
            if (!bitmap.isRecycled) bitmap.recycle()   // never published
            throw cancelled
        }
    }

    /** Alpha-only soft shadow (rounded rect, offset/blur/spread) rendered once per size. */
    fun shadow(spec: DiPlayShadowSpec, w: Int, h: Int, radius: Int, requester: View): Bitmap? {
        val key = "s|${spec.offsetY}|${spec.blur}|${spec.spread}|$w|$h|$radius"
        cache[key]?.let { return it }
        if (key in failed) return null
        waitFor(key, requester)
        if (!inFlight.add(key)) return null
        val token = lifetime
        executor.execute {
            if (token.cancelled) return@execute
            val result = runCatching { renderShadow(spec, w, h, radius, token) }
            if (result.exceptionOrNull() is CancellationException) return@execute
            main.post { finish(token, key, result.getOrNull()) }
        }
        return null
    }

    /** Publishes a finished task on the main thread; true when [bitmap] became the current epoch's material. */
    private fun finish(
        token: DiPlayGlassToken, key: String, bitmap: Bitmap?, e: Epoch? = null,
        hit: Boolean = false, packaged: Boolean = false,
    ): Boolean {
        if (token.cancelled) { bitmap?.recycle(); return false }   // stale: never published
        inFlight.remove(key)
        if (bitmap != null) {
            cache[key] = bitmap
            cacheBytes += bitmap.rowBytes.toLong() * bitmap.height
            trim()
        } else {
            failed += key   // latched: that surface keeps its fallback fill, no resubmission from onDraw
        }
        if (e != null && e === epoch) {
            if (bitmap != null && packaged) e.packaged++
            if (bitmap != null) { if (hit) e.hits++ else e.misses++ }
            if (!e.batchLogged && inFlight.none { it.startsWith(GLASS) }) {
                e.batchLogged = true
                val levels = if (e.levelsMs >= 0) "${e.levelsMs} ms" else "skipped (cache)"
                Log.i(TAG, "glass ${envW}x$envH first batch ready in ${android.os.SystemClock.uptimeMillis() - e.startedAt} ms: " +
                    "decode ${e.decodeMs} ms, levels $levels, glass hit=${e.hits} miss=${e.misses} packaged=${e.packaged}")
            }
        }
        wake(key)
        return bitmap != null
    }

    private fun trim() {
        val iterator = cache.entries.iterator()
        while (cacheBytes > MAX_CACHE_BYTES && iterator.hasNext()) {
            val entry = iterator.next()
            cacheBytes -= entry.value.rowBytes.toLong() * entry.value.height
            iterator.remove()
        }
    }

    private fun waitFor(key: String, view: View) {
        val list = pending.getOrPut(key) { mutableListOf() }
        if (list.none { it.get() === view }) list.add(WeakReference(view))
    }

    private fun wake(key: String) {
        pending.remove(key)?.forEach { it.get()?.invalidate() }
        if (key == ENV) pending.values.flatten().forEach { it.get()?.invalidate() }
    }

    /**
     * Drops every bitmap and the environment and cancels all work; the next draw rebuilds lazily.
     *
     * The waiting lists go with the epoch, so every user is invalidated afterwards: the API 18 hardware
     * renderer re-records a view only when it is invalidated, and a view that recorded the not-ready state
     * (or still shows this epoch's freed bitmaps) would otherwise keep that recording for good. A visible
     * shell redraws now and requests the material again; a hidden one carries the invalidation to its next
     * showing, so it never reuses a recording of a released epoch.
     */
    fun release(cause: String = "released") {
        dropEpoch()
        lifetime.cancel()
        lifetime = DiPlayGlassToken()
        failed.clear()
        cache.clear()
        cacheBytes = 0
        pending.clear()
        inFlight.clear()
        envW = 0
        envH = 0
        Log.i(TAG, "material released ($cause); shells=${users.size} visible=${users.count { it.visibleToUser() }}")
        wakeUsers()
    }

    /** [user] stopped being visible (projection revealed): free the store unless another shell still shows it. */
    fun releaseHidden(user: View) {
        if (users.any { it !== user && it.visibleToUser() }) wakeUsers() else release("home hidden")
    }

    /** A shell attached to a window uses the store; the most recent visible one owns the window size. */
    fun acquire(user: View) {
        users.remove(user)
        users.add(user)
    }

    /** A shell detached; once no shell uses the store (checked after the current view swap), free it. */
    fun releaseUser(user: View) {
        users.remove(user)
        main.post { if (users.isEmpty()) release("last shell detached") else wakeUsers() }
    }

    private fun owner(): View? = users.lastOrNull { it.visibleToUser() }

    // Ownership may have moved: let the remaining shells draw (and claim their size) again.
    private fun wakeUsers() = users.forEach { (it as? DiPlayGlassShell)?.invalidateAll() ?: it.invalidate() }

    /** Cancels the environment epoch (environment + glass) and drops its results; shadows are kept. */
    private fun dropEpoch() {
        epoch.token.cancel()
        writer?.cancel(epoch.token)   // queued writes of this epoch release their pixels now
        epoch.env = null
        epoch.bitmap = null
        epoch.published = false
        epoch = Epoch()
        envLoading = false
        envFailed = false
        refusalLogged = false
        envBitmap = null
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.key.startsWith(GLASS)) continue
            cacheBytes -= entry.value.rowBytes.toLong() * entry.value.height
            iterator.remove()
        }
        failed.removeAll { it.startsWith(GLASS) }
        inFlight.removeAll { it.startsWith(GLASS) }
        pending.keys.removeAll { it == ENV || it.startsWith(GLASS) }
    }

    /** The environment of the current epoch is published (the shell draws it; glass may be requested). */
    val ready: Boolean get() = epoch.published

    companion object {
        private const val TAG = "DiPlayGlass"
        private const val MAX_CACHE_BYTES = 24L * 1024 * 1024
        private const val ENV = "env"
        private const val GLASS = "g|"
        private const val DISK_DIR = "diplay-glass"
        private var instance: DiPlayGlassStore? = null

        private fun View.visibleToUser() = isShown && windowVisibility == View.VISIBLE

        /** The process-wide store (main thread only). Holds the application context, never an Activity. */
        fun shared(context: Context): DiPlayGlassStore {
            val app = context.applicationContext
            instance?.takeIf { it.context === app }?.let { return it }
            return DiPlayGlassStore(app).also { instance = it }   // one Application per process in production
        }

        /** Tests replace this with a direct executor; production uses one low-priority worker. */
        @Volatile var executor: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "DiPlayGlass").apply { isDaemon = true }
        }

        /** Cache writes and the stale-version sweep (ADR-0019): one low-priority thread, never the glass worker. */
        @Volatile var diskExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "DiPlayGlassDisk").apply { isDaemon = true }
        }

        fun loadEnvironment(
            context: Context, w: Int, h: Int, token: DiPlayGlassToken = DiPlayGlassToken.NONE,
        ): Pair<Bitmap, DiPlayGlassKit.Environment> {
            val bitmap = decodeRaster(context, w, h, token)
            try {
                return bitmap to DiPlayGlassKit.buildEnvironment(pixelsOf(bitmap, w, h, token), w, h, token)
            } catch (cancelled: CancellationException) {
                if (!bitmap.isRecycled) bitmap.recycle()   // never published
                throw cancelled
            }
        }

        /** Opaque RGB bytes of [bitmap] (w×h), row by row with a checkpoint per row. */
        fun pixelsOf(bitmap: Bitmap, w: Int, h: Int, token: DiPlayGlassToken): ByteArray {
            val rgb = ByteArray(w * h * 3)
            val row = IntArray(w)
            for (y in 0 until h) {
                token.check("pixels")
                bitmap.getPixels(row, 0, w, 0, y, w, 1)
                var o = y * w * 3
                for (x in 0 until w) {
                    val c = row[x]
                    rgb[o++] = (c shr 16).toByte(); rgb[o++] = (c shr 8).toByte(); rgb[o++] = c.toByte()
                }
            }
            return rgb
        }

        /** The environment raster for [w]×[h] (decode, scale; no pixels, no levels). */
        fun decodeRaster(context: Context, w: Int, h: Int, token: DiPlayGlassToken = DiPlayGlassToken.NONE): Bitmap {
            // Two approved rasters exist (1920×590 with the OEM bars, 1920×720 full screen); any other
            // window size scales the nearer one, which keeps the folds' composition.
            val resource = if (h < 655) R.drawable.diplay_env_1920x590 else R.drawable.diplay_env_1920x720
            val options = BitmapFactory.Options().apply {
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            token.check("decode")
            // The decode is one uninterruptible call; the checks right after it are its boundary.
            val decoded = BitmapFactory.decodeResource(context.resources, resource, options)
                ?: error("environment resource could not be decoded")
            var bitmap = decoded
            try {
                token.check("decode")
                if (decoded.width != w || decoded.height != h) {
                    bitmap = Bitmap.createScaledBitmap(decoded, w, h, true)
                    if (bitmap !== decoded) decoded.recycle()
                    token.check("scale")
                }
                return bitmap
            } catch (cancelled: CancellationException) {
                if (!decoded.isRecycled) decoded.recycle()
                if (!bitmap.isRecycled) bitmap.recycle()   // never published
                throw cancelled
            }
        }

        /** Shadow bitmap covering the surface plus its blur margin; drawn at (-margin, -margin + 0). */
        fun renderShadow(
            spec: DiPlayShadowSpec, w: Int, h: Int, radius: Int, token: DiPlayGlassToken = DiPlayGlassToken.NONE,
        ): Bitmap {
            token.check("shadow")
            val margin = shadowMargin(spec)
            val bitmap = Bitmap.createBitmap(w + 2 * margin, h + 2 * margin, Bitmap.Config.ALPHA_8)
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb((spec.alpha * 255).roundToInt(), 0, 0, 0)
                // CSS blur radius B is a Gaussian of sigma B/2; Skia's radius→sigma is .57735·r + .5.
                val sigma = spec.blur / 2f
                maskFilter = BlurMaskFilter(max(.1f, (sigma - .5f) / .57735f), BlurMaskFilter.Blur.NORMAL)
            }
            val inset = -spec.spread
            val rr = max(0f, radius + spec.spread)
            canvas.drawRoundRect(RectF(margin + inset, margin + inset + spec.offsetY,
                margin + w - inset, margin + h - inset + spec.offsetY), rr, rr, paint)
            // One Skia blur draw is the uninterruptible unit; stop before handing the result back.
            try {
                token.check("shadow")
            } catch (cancelled: CancellationException) {
                bitmap.recycle()   // never published
                throw cancelled
            }
            return bitmap
        }

        fun shadowMargin(spec: DiPlayShadowSpec): Int = (spec.blur * 1.5f + abs(spec.offsetY)).roundToInt()
    }
}

/** Material tier of a glass surface (glass.js data-glass). */
internal enum class DiPlayGlassVariant(val key: String, val shadow: DiPlayShadowSpec?) {
    PANEL("panel", DiPlayShadowSpec.GLASS),
    SIDEBAR("sidebar", DiPlayShadowSpec.GLASS),
    SHEET("sheet", DiPlayShadowSpec.SHEET),
    CONTROL("control", DiPlayShadowSpec.GLASS),
    TILE("tile", DiPlayShadowSpec.GLASS),
    TILE_ON("tileOn", DiPlayShadowSpec.GLASS),
}

/**
 * Root of a B-styled screen: draws the environment and the soft shadow of every registered glass
 * surface underneath its children. Children find it through [find] to resolve their own glass pixels,
 * so the material always matches the window size actually laid out (590 with the OEM bars, 720 full
 * screen, or any other window), without consulting the system bar policy.
 */
internal open class DiPlayGlassShell(context: Context) : FrameLayout(context) {
    val store = DiPlayGlassStore.shared(context)
    private val surfaces = mutableListOf<WeakReference<View>>()
    private val density = resources.displayMetrics.density
    private val envPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shadowPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val tmp = Rect()
    /** Opaque graphite surfaces instead of glass (glass.js reduced transparency; also the not-ready state). */
    var reduceTransparency: Boolean = false
        set(value) { field = value; invalidateAll() }

    /**
     * 简洁模式 (设置 → 显示, on by default): the graphite surfaces without any material — the environment's
     * static base gradient and the solid panel fill, never dimmed — and no request to [store] at all (no
     * environment decode, glass or shadow work). Follows the saved choice while attached, so a change in
     * settings applies at once to every B screen; turning it on frees the material.
     */
    var simple: Boolean = DiPlayPreferences.simpleMode(context)
        set(value) {
            if (field == value) return
            field = value
            if (value) store.release("simple mode") else invalidateAll()
        }

    /** Glass material in use (not 简洁模式, not reduced transparency). */
    val material: Boolean get() = !simple && !reduceTransparency

    private val simpleModeListener = DiPlayPreferences.SimpleModeListener { simple = it }
    private val fallbackPaint = Paint()
    private var fallbackHeight = -1

    private val trimCallbacks = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) store.release("trim $level")
        }
        override fun onConfigurationChanged(newConfig: Configuration) = Unit
        @Deprecated("Deprecated in Java") override fun onLowMemory() = store.release("low memory")
    }

    init {
        setWillNotDraw(false)
        clipChildren = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.applicationContext.registerComponentCallbacks(trimCallbacks)
        DiPlayPreferences.listen(context, simpleModeListener)
        simple = DiPlayPreferences.simpleMode(context)
        store.acquire(this)
    }

    override fun onDetachedFromWindow() {
        context.applicationContext.unregisterComponentCallbacks(trimCallbacks)
        DiPlayPreferences.unlisten(context, simpleModeListener)
        store.releaseUser(this)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        // Projection revealed (panel GONE): free the environment and glass so they never compete with video,
        // unless another visible shell still uses them.
        if (visibility != View.VISIBLE && !isShown) store.releaseHidden(this)
    }

    fun register(view: View) {
        surfaces.removeAll { it.get() == null || it.get() === view }
        surfaces.add(WeakReference(view))
    }

    fun unregister(view: View) { surfaces.removeAll { it.get() == null || it.get() === view } }

    /** Design-px size of this shell (environment coordinates). */
    val designWidth: Int get() = (width / density).roundToInt()
    val designHeight: Int get() = (height / density).roundToInt()

    /**
     * The surface's rect in design px relative to this shell, or null when it is not laid out. This is where
     * its background is drawn: scrolled ancestors move it, the view's OWN scroll does not (View.drawBackground
     * translates by it). offsetDescendantRectToMyCoords subtracts the descendant's own scroll as well, which
     * for a single-line centred Button (车机主页) is the text layout's centring offset, so it is added back.
     */
    fun designRectOf(view: View, out: Rect): Boolean {
        if (view.width == 0 || view.height == 0 || !isAncestorOf(view)) return false
        tmp.set(view.scrollX, view.scrollY, view.scrollX + view.width, view.scrollY + view.height)
        offsetDescendantRectToMyCoords(view, tmp)
        out.set((tmp.left / density).roundToInt(), (tmp.top / density).roundToInt(),
            (tmp.right / density).roundToInt(), (tmp.bottom / density).roundToInt())
        return true
    }

    private fun isAncestorOf(view: View): Boolean {
        var parent = view.parent
        while (parent != null) {
            if (parent === this) return true
            parent = parent.parent
        }
        return false
    }

    override fun onDraw(canvas: Canvas) {
        val ready = material && store.ensure(designWidth, designHeight, this)
        val bitmap = store.envBitmap
        if (ready && bitmap != null) {
            canvas.save()
            canvas.scale(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
            canvas.drawBitmap(bitmap, 0f, 0f, envPaint)
            canvas.restore()
        } else {
            drawFallbackEnvironment(canvas)
        }
    }

    // The base of the approved environment (glass.js drawEnvironment linear field) for the frames before
    // the raster is decoded, and dimmed for reduced transparency (filter: brightness(.6) saturate(.6)).
    private fun drawFallbackEnvironment(canvas: Canvas) {
        if (fallbackHeight != height) {
            fallbackHeight = height
            fallbackPaint.shader = LinearGradient(0f, 0f, width * .25f, height.toFloat(),
                intArrayOf(Color.rgb(34, 36, 41), Color.rgb(23, 24, 28), Color.rgb(14, 15, 18)),
                floatArrayOf(0f, .6f, 1f), Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fallbackPaint)
        if (reduceTransparency) canvas.drawColor(Color.argb(102, 0, 0, 0))
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (material) drawShadows(canvas)
        super.dispatchDraw(canvas)
    }

    private fun drawShadows(canvas: Canvas) {
        val rect = Rect()
        for (ref in surfaces.toList()) {
            val view = ref.get() ?: continue
            if (!view.isShown || view.parent is DiPlayOverlayLayer) continue
            val spec = (view.background as? DiPlayGlassBackground)?.variant?.shadow ?: continue
            drawShadowFor(canvas, view, spec, rect)
        }
    }

    fun drawShadowFor(canvas: Canvas, view: View, spec: DiPlayShadowSpec, rect: Rect, origin: View = this) {
        if (!designRectOf(view, rect)) return
        val radius = (view.background as? DiPlayGlassBackground)?.radiusDesign ?: return
        val bitmap = store.shadow(spec, rect.width(), rect.height(), radius, origin) ?: return
        val margin = DiPlayGlassStore.shadowMargin(spec)
        canvas.save()
        if (origin !== this) {
            tmp.set(0, 0, 0, 0)
            offsetDescendantRectToMyCoords(origin, tmp)
            canvas.translate(-tmp.left.toFloat(), -tmp.top.toFloat())
        }
        canvas.scale(density, density)
        shadowPaint.alpha = (view.alpha * 255).roundToInt()
        canvas.drawBitmap(bitmap, (rect.left - margin).toFloat(), (rect.top - margin).toFloat(), shadowPaint)
        canvas.restore()
    }

    fun invalidateAll() {
        invalidate()
        surfaces.forEach { it.get()?.invalidate() }
    }

    companion object {
        fun find(view: View): DiPlayGlassShell? {
            var parent = view.parent
            while (parent != null) {
                if (parent is DiPlayGlassShell) return parent
                parent = parent.parent
            }
            return null
        }
    }
}

/**
 * Overlay container (picker sheet / toast): it paints [drawBeneath] (e.g. the sheet scrim) first, then
 * the soft shadow of each direct glass child, then the children — the CSS stacking of a modal sheet.
 */
internal open class DiPlayOverlayLayer(context: Context) : FrameLayout(context) {
    private val shadowRect = Rect()

    init { setWillNotDraw(false) }

    protected open fun drawBeneath(canvas: Canvas) = Unit

    override fun dispatchDraw(canvas: Canvas) {
        drawBeneath(canvas)
        val shell = DiPlayGlassShell.find(this)
        if (shell != null && shell.material) {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                val spec = (child.background as? DiPlayGlassBackground)?.variant?.shadow ?: continue
                shell.drawShadowFor(canvas, child, spec, shadowRect, this)
            }
        }
        super.dispatchDraw(canvas)
    }
}

/**
 * Background of one glass surface. Draws the cached glass pixels for its laid-out rect, or the approved
 * pre-render fallback (rgba(30,31,35,.74)) until they are ready; pressed/hover lift and the focus ring
 * are drawn on top (glass.js: it brightens and gives slightly, it never darkens).
 */
internal class DiPlayGlassBackground(
    private val host: View,
    variant: DiPlayGlassVariant,
    val radiusDesign: Int,
) : Drawable() {
    var variant: DiPlayGlassVariant = variant
        set(value) { if (field != value) { field = value; invalidateSelf() } }
    private val density = host.resources.displayMetrics.density
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    private val rect = Rect()
    private val bounds = RectF()

    init {
        host.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { DiPlayGlassShell.find(v)?.register(v) }
            override fun onViewDetachedFromWindow(v: View) { DiPlayGlassShell.find(v)?.unregister(v) }
        })
    }

    override fun draw(canvas: Canvas) {
        val b = getBounds()
        bounds.set(b)
        val radius = radiusDesign * density
        val shell = DiPlayGlassShell.find(host)
        val glass = shell?.takeIf {
            it.material && it.store.serves(it.designWidth, it.designHeight) && it.designRectOf(host, rect)
        }?.let {
            it.store.glass(variant.key, rect.left, rect.top, rect.width(), rect.height(), radiusDesign, host)
        }
        if (glass != null) {
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(b.width().toFloat() / glass.width, b.height().toFloat() / glass.height)
            canvas.drawBitmap(glass, 0f, 0f, bitmapPaint)
            canvas.restore()
            if (variant == DiPlayGlassVariant.PANEL) shell?.store?.panelDrawn()
        } else {
            val solid = shell?.reduceTransparency == true
            fill.color = when {
                solid && variant == DiPlayGlassVariant.TILE_ON -> DiPlayB.SolidTileOn
                solid && variant in setOf(DiPlayGlassVariant.PANEL, DiPlayGlassVariant.SIDEBAR, DiPlayGlassVariant.SHEET) -> DiPlayB.SolidPanel
                solid -> DiPlayB.SolidControl
                else -> Color.argb(189, 30, 31, 35)
            }
            canvas.drawRoundRect(bounds, radius, radius, fill)
            rim.color = DiPlayB.SolidLine
            canvas.drawRoundRect(inset(bounds, density / 2), radius, radius, rim)
            if (solid && variant == DiPlayGlassVariant.TILE_ON) {
                rim.strokeWidth = 2 * density
                rim.color = DiPlayB.Blue
                canvas.drawRoundRect(inset(bounds, density), radius, radius, rim)
                rim.strokeWidth = density
            }
        }
        val state = state
        if (host.isClickable && host.isEnabled) {
            val overlay = when {
                state.contains(android.R.attr.state_pressed) -> 31   // rgba(255,255,255,.12)
                state.contains(android.R.attr.state_hovered) -> 13   // .05
                else -> 0
            }
            if (overlay > 0) {
                fill.color = Color.argb(overlay, 255, 255, 255)
                canvas.drawRoundRect(bounds, radius, radius, fill)
            }
        }
        if (state.contains(android.R.attr.state_focused) && !host.isInTouchMode) DiPlayB.drawFocusRing(canvas, bounds, radius, density)
    }

    private fun inset(r: RectF, by: Float) = RectF(r.left + by, r.top + by, r.right - by, r.bottom - by)

    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean { invalidateSelf(); return true }
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

private fun IntArray.contains(value: Int) = any { it == value }

/** Gives [view] a glass background of [variant] with corner [radius] design px. */
internal fun View.diPlayGlass(variant: DiPlayGlassVariant, radius: Int): DiPlayGlassBackground =
    DiPlayGlassBackground(this, variant, radius).also { background = it }

internal fun ViewGroup.forEachDescendant(action: (View) -> Unit) {
    for (i in 0 until childCount) {
        val child = getChildAt(i)
        action(child)
        if (child is ViewGroup) child.forEachDescendant(action)
    }
}
