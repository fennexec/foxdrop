package dev.foxdrop

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The pairing code as a little autumn tree (the computer version is desktop/treeqr.py). Leaves grow only above the dark
 * squares of the QR code, so when the camera swings overhead they line up into the code. It turns into the code by
 * itself and stays that way, plain and crisp; a tap goes back and forth. With animations off: just the code.
 *
 * The tree is a stack of flat, horizontal pictures ("slices"). Seen at an angle each one is shifted up a little more
 * than the one below, seen from above they all lie on top of each other.
 */
@SuppressLint("ViewConstructor")
class TreeQrView(ctx: Context, text: String) : View(ctx) {
    private val code: BitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0,
        mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    private val n = code.width
    private val dots = n * PX                          // width of a slice
    private val treeHeight = 1.22f * n                      // in squares
    private val slices: List<Bitmap>
    private val wood: List<Bitmap>
    private val ground: Bitmap
    private val flat: Bitmap                                // the finished code, one point per square
    private val finished = IntArray(n * n)                  // its colours, 0 = light

    private val animate = ValueAnimator.areAnimatorsEnabled()
    private var toCode = true
    private var born = 0L                                   // when the tree started to grow
    private var turned = 0L                                 // when the camera started to move

    private val plain = Paint()                             // no smoothing: crisp squares
    private val smoothPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val m = Matrix()
    private val path = Path()

    init {
        val rnd = Random(text.hashCode())
        val mid = (n - 1) / 2f
        val leaf = Array(SLICES) { IntArray(dots * dots) }
        val bark = Array(SLICES / 2) { IntArray(dots * dots) }
        val paving = IntArray(dots * dots) { STONE }

        fun IntArray.rect(x: Int, y: Int, w: Int, h: Int, c: Int) {
            for (j in max(0, y) until min(dots, y + h)) for (i in max(0, x) until min(dots, x + w)) this[j * dots + i] = c
        }

        // the crown: overlapping balls of leaves (x, y from the centre, height 0..1, radius)
        fun about(v: Float, d: Float) = v + (rnd.nextFloat() * 2 - 1) * d
        val balls = mutableListOf(floatArrayOf(0f, 0f, .60f, .26f), floatArrayOf(0f, 0f, .80f, .17f), floatArrayOf(0f, 0f, .91f, .09f))
        for (i in 0 until 7) {
            val a = about(i * TAU / 7, .25f)
            val d = about(.265f, .025f)
            balls += floatArrayOf(d * cos(a), d * sin(a), about(.465f, .065f), about(.155f, .02f))
        }
        for (i in 0 until 5) {
            val a = about(i * TAU / 5, .3f)
            balls += floatArrayOf(.16f * cos(a), .16f * sin(a), about(.695f, .055f), about(.14f, .02f))
        }

        val deep = FloatArray(SLICES)
        for (y in 0 until n) for (x in 0 until n) {
            if (!code[x, y]) continue
            paving.rect(x * PX, y * PX, PX, PX, STONE_DARK)
            deep.fill(-1f)
            var leafy = false
            for ((a, b, c, r) in balls) {
                val d2 = ((x - mid) / n - a).let { it * it } + ((y - mid) / n - b).let { it * it }
                if (d2 >= r * r) continue
                val half = sqrt(r * r - d2)
                for (k in max(0, ceil((c - half) * SLICES - .5f).toInt()) until min(SLICES, ((c + half) * SLICES + .5f).toInt())) {
                    val h = (k + .5f) / SLICES - c
                    deep[k] = max(deep[k], 1 - sqrt(d2 + h * h) / r)
                    leafy = true
                }
            }
            if (leafy) {
                for (k in 0 until SLICES) {
                    if (deep[k] < 0 || rnd.nextFloat() > (if (deep[k] < .4f) .85f else .4f)) continue    // the inside is hidden anyway
                    val (w, h) = SHAPES[rnd.nextInt(SHAPES.size)]
                    val light = 1 / (1.26f - .26f * k / SLICES - .12f * rnd.nextFloat() + .14f * deep[k])
                    leaf[k].rect(x * PX + rnd.nextInt(PX - w + 1), y * PX + rnd.nextInt(PX - h + 1), w, h, shade(LEAVES[rnd.nextInt(LEAVES.size)], light))
                }
            } else {
                leaf[0].rect(x * PX, y * PX, PX, PX, shade(GRASS[rnd.nextInt(GRASS.size)], .82f))
                repeat(4) {                                 // blades of grass
                    val gx = x * PX + rnd.nextInt(PX)
                    val gy = y * PX + rnd.nextInt(PX)
                    val c = GRASS[rnd.nextInt(GRASS.size)]
                    for (k in 0 until rnd.nextInt(1, 4)) leaf[k].rect(gx, gy, 1, 1, shade(c, .89f + .05f * k))
                }
            }
            finished[y * n + x] = if (leafy) CODE_LEAF[rnd.nextInt(CODE_LEAF.size)] else CODE_GRASS[rnd.nextInt(CODE_GRASS.size)]
        }
        repeat(26) {                                        // fallen leaves
            val a = rnd.nextFloat() * TAU
            val d = about(.225f, .175f) * dots
            paving.rect((dots / 2 + d * cos(a)).toInt(), (dots / 2 + d * sin(a)).toInt(), 3, 2, LEAVES[rnd.nextInt(LEAVES.size)])
        }

        // trunk and branches: they stand above light squares too, so they fade out on the way to the code
        fun disc(to: IntArray, cx: Float, cy: Float, r: Float, c: Int) {
            for (j in max(0, floor(cy - r).toInt())..min(dots - 1, ceil(cy + r).toInt()))
                for (i in max(0, floor(cx - r).toInt())..min(dots - 1, ceil(cx + r).toInt()))
                    if ((i + .5f - cx).let { it * it } + (j + .5f - cy).let { it * it } <= r * r) to[j * dots + i] = c
        }
        for ((k, im) in bark.withIndex()) {
            val h = (k + .5f) / SLICES
            fun spot(a: Float, b: Float, radius: Float) {
                val r = max(1f, radius * dots)
                val cx = dots / 2f + a * dots
                val cy = dots / 2f + b * dots
                disc(im, cx, cy, r, BARK)
                disc(im, cx + r * .35f, cy - r * .35f, r * .6f, BARK_LIGHT)
            }
            spot(0f, 0f, .034f - .024f * h + .25f * max(0f, .08f - h))
            for ((a, b, c, _) in balls.drop(3)) {
                val t = (h - (c - .24f)) / .24f
                if (t > 0 && t < 1) spot(a * t, b * t, .013f - .007f * t)
            }
        }

        fun picture(px: IntArray, side: Int) = Bitmap.createBitmap(px, side, side, Bitmap.Config.ARGB_8888)
        slices = leaf.map { picture(it, dots) }
        wood = bark.map { picture(it, dots) }
        ground = picture(paving, dots)
        flat = picture(IntArray((n + 2) * (n + 2)) { i ->
            val x = i % (n + 2) - 1
            val y = i / (n + 2) - 1
            if (x in 0 until n && y in 0 until n && finished[y * n + x] != 0) finished[y * n + x] else CARD
        }, n + 2)

        contentDescription = "QR code for pairing"
        setOnClickListener { flip() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (born == 0L) {
            born = SystemClock.uptimeMillis() + 150         // after the dialog has opened
            turned = born + GROW + HOLD
        }
    }

    /** As big as fits into a dialog, and small enough to be seen whole when the phone is turned sideways, too. */
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val screen = resources.configuration
        val dp = min(290, min(screen.screenWidthDp - 110, screen.screenHeightDp - 200)).coerceAtLeast(110)
        val side = resolveSize((dp * resources.displayMetrics.density).toInt(), wSpec)
        setMeasuredDimension(side, side)
    }

    private fun view(now: Long): Float {                    // 0 = tree, 1 = code
        if (!animate) return if (toCode) 1f else 0f
        val t = smooth((now - turned) / SWING.toFloat())
        return if (toCode) t else 1 - t
    }

    private fun flip() {
        val now = SystemClock.uptimeMillis()
        val t = ((now - turned) / SWING.toFloat()).coerceIn(0f, 1f)
        toCode = !toCode
        turned = now - ((1 - t) * SWING).toLong()           // turning back halfway starts from there
        born = min(born, now - GROW)
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val v = view(now)
        val grown = if (animate) smooth((now - born) / GROW.toFloat()) else 1f
        val round = 12 * resources.displayMetrics.density
        smoothPaint.color = CARD
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), round, round, smoothPaint)
        if (v >= 1f) return finished(c)                     // the code stands still: no more redraws
        c.save()
        c.clipRect(0, 0, width, height)
        scene(c, v, grown)
        if (v == 0f && grown == 1f) falling(c, now)
        c.restore()
        if (animate) { if (v == 0f && !toCode) postInvalidateDelayed(33) else postInvalidateOnAnimation() }
    }

    /** The plain code on whole screen points, as sharp as it gets. */
    private fun finished(c: Canvas) {
        val q = width / (n + 2 * QUIET)
        val o = (width - n * q) / 2
        for (y in 0 until n) for (x in 0 until n) {
            plain.color = finished[y * n + x]
            if (plain.color != 0) c.drawRect((o + x * q).toFloat(), (o + y * q).toFloat(), (o + (x + 1) * q).toFloat(), (o + (y + 1) * q).toFloat(), plain)
        }
    }

    private fun tall() = width * .94f / max(n * ROOT, n * ROOT * sin(PITCH) + treeHeight * cos(PITCH) * .78f)
    private fun groundY() = width * .985f - n / ROOT * sin(PITCH) * tall() - tall()

    private fun scene(c: Canvas, v: Float, grown: Float) {
        val yaw = YAW * (1 - v)
        val pitch = PITCH + (PI.toFloat() / 2 - PITCH) * v
        val code = (width / (n + 2 * QUIET)).toFloat()
        // a step back in between: the corners stay inside
        val s = (tall() + (code - tall()) * v) * (1 - .1f * sin(PI.toFloat() * v))
        val cx = width / 2f
        val gy = groundY() + (width / 2f - groundY()) * v
        val co = cos(yaw)
        val si = sin(yaw)
        val squash = sin(pitch)
        val lift = cos(pitch)
        fun px(x: Float, y: Float) = cx + (x * co - y * si) * s
        fun py(x: Float, y: Float, z: Float) = gy + (x * si + y * co) * squash * s - z * lift * s

        // the slab's two visible sides
        val a = n / 2f
        val z = -n * .035f
        fun side(x1: Float, y1: Float, x2: Float, y2: Float, colour: Int) {
            path.rewind()
            path.moveTo(px(x1, y1), py(x1, y1, 0f)); path.lineTo(px(x2, y2), py(x2, y2, 0f))
            path.lineTo(px(x2, y2), py(x2, y2, z)); path.lineTo(px(x1, y1), py(x1, y1, z)); path.close()
            smoothPaint.color = colour
            c.drawPath(path, smoothPaint)
        }
        side(-a, a, a, a, SIDE_LEFT)
        side(a, a, a, -a, SIDE_RIGHT)

        fun put(im: Bitmap, z: Float, a: Float, k: Float) {
            m.setValues(floatArrayOf(co * k, -si * k, px(-a, -a), si * squash * k, co * squash * k, py(-a, -a, z), 0f, 0f, 1f))
            c.drawBitmap(im, m, plain)
        }
        plain.alpha = 255
        put(ground, 0f, a, s / PX)
        val step = treeHeight / SLICES * grown * (1 - smooth((v - .4f) / .5f))      // it sinks while nobody can see it: from above
        val barkAlpha = ((1 - smooth(v / .7f)) * 255).toInt()
        for (i in slices.indices) {
            if (i < wood.size && barkAlpha > 0) {
                plain.alpha = barkAlpha
                put(wood[i], i * step, a, s / PX)
                plain.alpha = 255
            }
            put(slices[i], i * step, a, s / PX)
        }
        val over = smooth((v - .55f) / .4f)
        if (over > 0) {
            plain.alpha = (over * 255).toInt()
            put(flat, 0f, a + 1, s)
            plain.alpha = 255
        }
    }

    private fun falling(c: Canvas, now: Long) {
        val s = tall()
        val dp = resources.displayMetrics.density
        for (i in 0 until 7) {
            val at = now / 1000.0 / (4.5 + i * .37) + i * .391
            val t = (at % 1.0).toFloat()
            val turn = (at.toLong() % 1000).toInt() * 7 + i
            val x = width / 2f + ((turn * 47 % 100) / 100f - .5f) * n * .7f * s + sin(t * 9 + i) * 5 * dp
            val y = groundY() - (1 - t) * treeHeight * .5f * cos(PITCH) * s + (turn * 31 % 20 - 10) / 100f * n * s
            smoothPaint.color = LEAVES[i % LEAVES.size]
            smoothPaint.alpha = (min(1f, min(t * 6, (1 - t) * 6)) * 255).toInt()
            c.save()
            c.translate(x, y)
            c.rotate(sin(t * 11 + i) * 60)
            c.drawRect(-2.4f * dp, -1.5f * dp, 2.4f * dp, 1.5f * dp, smoothPaint)
            c.restore()
        }
        smoothPaint.alpha = 255
    }

    private companion object {
        const val PX = 4                                    // picture points per QR square in a slice
        const val SLICES = 44
        const val QUIET = 4                                 // empty border around the code, in squares
        const val GROW = 700L
        const val HOLD = 800L
        const val SWING = 950L
        const val TAU = (2 * PI).toFloat()
        const val YAW = (PI / 4).toFloat()
        const val PITCH = (33 * PI / 180).toFloat()
        val ROOT = sqrt(2f)
        val SHAPES = arrayOf(4 to 3, 3 to 4, 3 to 3, 4 to 2, 2 to 4)

        fun rgb(vararg c: Int) = IntArray(c.size) { c[it] or (0xFF shl 24) }
        val CARD = rgb(0xFDF8F0)[0]                         // light on purpose, also in the dark theme: scanners need it
        val LEAVES = rgb(0xF08A3C, 0xF59D4A, 0xF7AE52, 0xE8743B, 0xF9C25C)
        val GRASS = rgb(0xC9A02E, 0xB8942A, 0xD6B044, 0xA39A35)
        val CODE_LEAF = rgb(0xA83C10, 0xB54A12, 0x96330F, 0xA85A10)      // dark enough for every scanner
        val CODE_GRASS = rgb(0x7A6414, 0x6B6A1C, 0x86600F, 0x5F6B22)
        val STONE = rgb(0xDDD8CE)[0]
        val STONE_DARK = rgb(0xC6C0B6)[0]
        val SIDE_LEFT = rgb(0xACA59B)[0]
        val SIDE_RIGHT = rgb(0x958E85)[0]
        val BARK = rgb(0x5B3A29)[0]
        val BARK_LIGHT = rgb(0x6D4733)[0]

        fun smooth(t: Float) = t.coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
        fun shade(c: Int, f: Float) = Color.rgb(min(255, (Color.red(c) * f).toInt()), min(255, (Color.green(c) * f).toInt()), min(255, (Color.blue(c) * f).toInt()))
    }
}
