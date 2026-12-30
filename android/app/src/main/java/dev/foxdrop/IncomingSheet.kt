package dev.foxdrop

import android.app.KeyguardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * AirDrop-style panel that drops down from the top when files are offered (needs "Display over other apps"; without
 * it, or while the phone is locked, the notification is the only prompt). Buttons ignore taps while another app's
 * window covers them (tapjacking), and Accept re-checks that the phone is unlocked.
 */
class IncomingSheet private constructor(private val ctx: Context, private val view: View) {
    companion object {
        fun allowed(c: Context) = Settings.canDrawOverlays(c)

        /** Shows the panel (from any thread); [answer] gets true/false once. Null if it can't be shown. */
        fun show(c: Context, title: String, detail: String, from: String, answer: (Boolean) -> Unit): IncomingSheet? {
            val km = c.getSystemService(KeyguardManager::class.java)
            if (!allowed(c) || km.isKeyguardLocked) return null
            val dp = c.resources.displayMetrics.density
            val dark = (c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            // the phone's own Material You palette (wallpaper / theme colours)
            // (Android 12+; older versions get neutral greys and FoxDrop orange)
            fun sys(id: Int, old: Long) = if (Build.VERSION.SDK_INT >= 31) c.getColor(id) else old.toInt()
            val fg = if (dark) sys(android.R.color.system_neutral1_50, 0xFFF2F2F7) else sys(android.R.color.system_neutral1_900, 0xFF1C1C1E)
            val sub = if (dark) sys(android.R.color.system_neutral2_300, 0xFFAEAEB2) else sys(android.R.color.system_neutral2_600, 0xFF6C6C70)
            val accent = if (dark) sys(android.R.color.system_accent1_200, 0xFFE8743B) else sys(android.R.color.system_accent1_600, 0xFFE8743B)
            val onAccent = if (dark) sys(android.R.color.system_accent1_800, 0xFFFFFFFF) else sys(android.R.color.system_accent1_0, 0xFFFFFFFF)
            val surface = if (dark) sys(android.R.color.system_neutral1_800, 0xFF2C2C2E) else sys(android.R.color.system_neutral1_10, 0xFFFFFFFF)
            val tonal = if (dark) sys(android.R.color.system_neutral2_700, 0xFF3A3A3C) else sys(android.R.color.system_neutral2_100, 0xFFE5E5EA)
            var answered = false
            lateinit var sheet: IncomingSheet
            fun reply(ok: Boolean) {
                if (answered) return
                answered = true
                answer(ok && !km.isDeviceLocked)
                sheet.dismiss()
            }
            fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(c).apply {
                text = t; textSize = size; setTextColor(color)
                if (bold) typeface = Typeface.DEFAULT_BOLD
            }
            fun button(label: String, filled: Boolean, ok: Boolean) = Button(c).apply {
                text = label
                isAllCaps = false
                textSize = 16f
                filterTouchesWhenObscured = true
                setTextColor(if (filled) onAccent else fg)
                background = GradientDrawable().apply {
                    cornerRadius = 22 * dp
                    setColor(if (filled) accent else tonal)
                }
                layoutParams = LinearLayout.LayoutParams(0, (48 * dp).toInt(), 1f).apply {
                    marginStart = (6 * dp).toInt(); marginEnd = (6 * dp).toInt()
                }
                setOnClickListener { reply(ok) }
            }
            val pad = (18 * dp).toInt()
            val root = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                elevation = 12 * dp
                background = GradientDrawable().apply {
                    cornerRadius = 28 * dp
                    setColor(surface)                                   // opaque: readable over anything
                }
                val head = LinearLayout(c).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(ImageView(c).apply {
                        setImageResource(R.drawable.ic_paw)
                        setColorFilter(accent)
                        layoutParams = LinearLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt()).apply {
                            marginEnd = (12 * dp).toInt()
                        }
                    })
                    addView(LinearLayout(c).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(text(title, 17f, fg, bold = true))
                        addView(text(from, 12f, sub))
                    })
                }
                addView(head)
                addView(text(detail, 14f, fg).apply { setPadding(0, (12 * dp).toInt(), 0, (14 * dp).toInt()) })
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(button("Decline", filled = false, ok = false))
                    addView(button("Accept", filled = true, ok = true))
                })
            }
            sheet = IncomingSheet(c, root)
            Handler(Looper.getMainLooper()).post { sheet.attach() }
            return sheet
        }
    }

    private val wm = ctx.getSystemService(WindowManager::class.java)
    @Volatile private var attached = false
    @Volatile private var gone = false

    private fun attach() {
        if (gone) return
        val dp = ctx.resources.displayMetrics.density
        val lp = WindowManager.LayoutParams(
            ctx.resources.displayMetrics.widthPixels - (24 * dp).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP
            y = (40 * dp).toInt()
        }
        try { wm.addView(view, lp) } catch (e: Exception) {      // permission taken back a moment ago: the notification is there
            android.util.Log.w("FoxDrop", "drop-down panel: ${e.message}")
            return
        }
        attached = true
        view.translationY = -400 * dp
        view.alpha = 0f
        view.animate().translationY(0f).alpha(1f).setDuration(420).setInterpolator(OvershootInterpolator(1.1f)).start()
    }

    /** Removes the panel (from any thread). */
    fun dismiss() {
        gone = true
        Handler(Looper.getMainLooper()).post {
            if (!attached) return@post
            attached = false
            view.animate().translationY(-view.height.toFloat() - 60f).alpha(0f).setDuration(220)
                .withEndAction { try { wm.removeView(view) } catch (_: Exception) {} }.start()
        }
    }
}
