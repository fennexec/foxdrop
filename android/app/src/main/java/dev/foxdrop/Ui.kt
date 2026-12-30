package dev.foxdrop

import android.app.Activity
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * targetSdk 35+ is always edge-to-edge: content starts under the status bar and the framework action bar.
 * Drop the action bar (each screen has its own heading) and pad the root by the system bars / cutout / keyboard.
 */
fun Activity.setContentEdgeToEdge(root: View) {
    actionBar?.hide()
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
        val i = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
        )
        v.setPadding(i.left, i.top, i.right, i.bottom)
        insets
    }
    setContentView(root)
}

/**
 * FoxDrop's look: the phone's own light/dark surfaces (Material You neutrals on Android 12+) with the fox's orange
 * as the accent, rounded cards and pill buttons. Plain views, no extra libraries.
 */
class Look(private val c: android.content.Context) {
    val dark = (c.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    private fun sys(id: Int, old: Long) = if (android.os.Build.VERSION.SDK_INT >= 31) c.getColor(id) else old.toInt()
    val bg = if (dark) sys(android.R.color.system_neutral1_900, 0xFF141210) else sys(android.R.color.system_neutral1_10, 0xFFFBF8F4)
    val card = if (dark) sys(android.R.color.system_neutral1_800, 0xFF221E1B) else sys(android.R.color.system_neutral1_50, 0xFFF2EDE7)
    val field = if (dark) sys(android.R.color.system_neutral1_700, 0xFF2E2925) else sys(android.R.color.system_neutral1_100, 0xFFE8E2DB)
    val text = if (dark) sys(android.R.color.system_neutral1_50, 0xFFEDE8DF) else sys(android.R.color.system_neutral1_900, 0xFF1A1513)
    val sub = if (dark) sys(android.R.color.system_neutral2_300, 0xFFA8A097) else sys(android.R.color.system_neutral2_600, 0xFF6E6A63)
    val accent = if (dark) 0xFFF0A07A.toInt() else 0xFFD97757.toInt()          // the fox's fur
    val onAccent = if (dark) 0xFF2A140B.toInt() else 0xFFFFFFFF.toInt()
    val tonal = if (dark) 0xFF4A2E22.toInt() else 0xFFFADFD3.toInt()           // accent wash
    val onTonal = if (dark) 0xFFFFD9C9.toInt() else 0xFF7A2E12.toInt()
    val danger = if (dark) 0xFFFFB4AB.toInt() else 0xFFB3261E.toInt()

    private val d = c.resources.displayMetrics.density
    fun dp(v: Float) = (v * d).toInt()
    fun dp(v: Int) = dp(v.toFloat())

    fun round(color: Int, radiusDp: Float) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color); cornerRadius = radiusDp * d
    }

    /** Rounded background that ripples on touch. */
    fun pressable(color: Int, radiusDp: Float): android.graphics.drawable.Drawable =
        android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x22000000),
            round(color, radiusDp), round(0xFF000000.toInt(), radiusDp))

    fun text(s: CharSequence, sizeSp: Float = 15f, color: Int = text, bold: Boolean = false) =
        android.widget.TextView(c).apply {
            this.text = s; textSize = sizeSp; setTextColor(color)
            typeface = android.graphics.Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
            setLineSpacing(0f, 1.15f)
        }

    /** filled = accent pill, else a tonal one; [danger] = red text, no fill. */
    fun pill(label: String, filled: Boolean = false, danger: Boolean = false, onClick: () -> Unit) =
        android.widget.TextView(c).apply {
            text = label; textSize = 15f; gravity = android.view.Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setTextColor(when { danger -> this@Look.danger; filled -> onAccent; else -> onTonal })
            background = pressable(when { danger -> 0x00000000; filled -> accent; else -> tonal }, 100f)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            minHeight = dp(48)
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }

    fun card(): android.widget.LinearLayout = android.widget.LinearLayout(c).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        background = round(card, 28f)
        setPadding(dp(20), dp(20), dp(20), dp(20))
    }

    fun input(value: String = "", hint: String = "") = android.widget.EditText(c).apply {
        setText(value); this.hint = hint; setSingleLine(); textSize = 15f
        setTextColor(this@Look.text); setHintTextColor(sub)
        background = round(field, 16f)
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }

    fun lp(w: Int = android.view.ViewGroup.LayoutParams.MATCH_PARENT, h: Int = android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
           top: Int = 0, weight: Float = 0f) = android.widget.LinearLayout.LayoutParams(w, h, weight).apply { topMargin = dp(top) }
}
