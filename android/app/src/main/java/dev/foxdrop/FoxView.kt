package dev.foxdrop

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * The Clay pixel fox (FoxSprite), alive: blinks, flicks its tail and twitches an ear now and then; tap it and it hops
 * with happy eyes. [asleep] (FoxDrop is off): eyes closed, slow breathing and floating z's.
 * Animates only while on screen; the idle poses are a few redraws a minute.
 */
class FoxView(ctx: Context) : View(ctx) {
    var asleep = false
        set(v) {
            if (field == v) return
            field = v
            eyes = if (v) FoxSprite.EYES_CLOSED else FoxSprite.EYES_OPEN
            if (isAttachedToWindow) { if (v) sleepAnim.start() else sleepAnim.cancel() }
            invalidate()
        }

    private val fill = Paint()
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26000000 }
    private val zPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFakeBoldText = true }
    private val ui = Handler(Looper.getMainLooper())
    private var eyes = FoxSprite.EYES_OPEN
    private var tail = 0
    private var ear = 0
    private var hop = 0f            // 0..1, how high the fox is right now
    private var phase = 0f          // sleeping: breathing / z's, 0..1 repeating

    private val sleepAnim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 3200
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    init {
        isClickable = true
        contentDescription = "FoxDrop fox"
        setOnClickListener { if (asleep) twitchEar() else celebrate() }
    }

    // ---- idle life (scheduled only while attached)
    private val blink = object : Runnable {
        override fun run() {
            if (!asleep && eyes === FoxSprite.EYES_OPEN) {
                eyes = FoxSprite.EYES_CLOSED; invalidate()
                ui.postDelayed({ if (!asleep && eyes === FoxSprite.EYES_CLOSED) { eyes = FoxSprite.EYES_OPEN; invalidate() } }, 140)
            }
            ui.postDelayed(this, Random.nextLong(2500, 6500))
        }
    }
    private val flick = object : Runnable {
        override fun run() {
            for ((i, f) in listOf(1, 2, 1, 0).withIndex()) ui.postDelayed({ tail = f; invalidate() }, i * 110L)
            ui.postDelayed(this, if (asleep) Random.nextLong(9000, 16000) else Random.nextLong(3500, 9000))
        }
    }
    private val twitch = object : Runnable {
        override fun run() {
            if (!asleep) twitchEar()
            ui.postDelayed(this, Random.nextLong(6000, 14000))
        }
    }

    private fun twitchEar() {
        ear = 1; invalidate()
        ui.postDelayed({ ear = 0; invalidate() }, 260)
    }

    /** Happy eyes and two little hops. */
    fun celebrate() {
        if (asleep) return
        eyes = FoxSprite.EYES_HAPPY
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 700
            interpolator = DecelerateInterpolator(0.6f)
            addUpdateListener { val t = it.animatedValue as Float; hop = abs(sin(t * Math.PI * 2)).toFloat() * (1 - t * 0.4f); invalidate() }
            start()
        }
        ui.postDelayed({ if (!asleep) { eyes = FoxSprite.EYES_OPEN; hop = 0f; invalidate() } }, 1100)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ui.postDelayed(blink, 1800); ui.postDelayed(flick, 2600); ui.postDelayed(twitch, 5200)
        if (asleep) sleepAnim.start()
    }

    override fun onDetachedFromWindow() {
        ui.removeCallbacksAndMessages(null)
        sleepAnim.cancel()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val d = resources.displayMetrics.density
        setMeasuredDimension(resolveSize((FoxSprite.W * 6 * d).toInt(), wSpec), resolveSize((FoxSprite.H * 6 * d + 34 * d).toInt(), hSpec))
    }

    override fun onDraw(c: Canvas) {
        // whole screen pixels per fox pixel, so the edges stay crisp; room above for hops and z's
        val px = max(1, min(width / (FoxSprite.W + 2), (height - (16 * resources.displayMetrics.density).toInt()) / (FoxSprite.H + 3))).toFloat()
        val ox = (width - FoxSprite.W * px) / 2f
        val base = height - px * 1.5f                            // the ground line
        val breathe = if (asleep) sin(phase * Math.PI * 2).toFloat() * 0.5f + 0.5f else 0f
        val oy = base - FoxSprite.H * px - hop * px * 4f

        val sw = (FoxSprite.W - 4) * px * (1f - hop * 0.25f)
        shadow.alpha = (0x26 * (1f - hop * 0.5f)).toInt()
        c.drawOval(RectF(ox + px * 9 - sw / 2, base - px * 0.6f, ox + px * 9 + sw / 2, base + px * 0.6f), shadow)

        c.save()
        if (asleep) c.scale(1f, 1f - breathe * 0.03f, ox, base)     // slow breathing while asleep
        draw(c, FoxSprite.BODY, ox, oy, px)
        draw(c, FoxSprite.TAIL[tail], ox, oy, px)
        draw(c, FoxSprite.EAR[ear], ox, oy, px)
        draw(c, eyes, ox, oy, px)
        c.restore()

        if (asleep) {                                               // z's drifting up and fading
            for (i in 0..1) {
                val t = (phase + i * 0.5f) % 1f
                zPaint.color = FoxSprite.PALETTE.getValue('l')
                zPaint.alpha = (255 * (1f - t)).toInt()
                zPaint.textSize = px * (2.6f + i * 0.8f)
                c.drawText("z", ox + px * (14 + t * 3 + i * 2), oy - t * px * 5 + px * 2, zPaint)
            }
        }
    }

    private fun draw(c: Canvas, runs: IntArray, ox: Float, oy: Float, px: Float) {
        var i = 0
        while (i < runs.size) {
            fill.color = FoxSprite.PALETTE.getValue(runs[i + 3].toChar())
            val x = ox + runs[i] * px
            val y = oy + runs[i + 1] * px
            c.drawRect(x, y, x + runs[i + 2] * px, y + px + 0.5f, fill)     // +0.5: no hairline gaps between rows
            i += 4
        }
    }
}
