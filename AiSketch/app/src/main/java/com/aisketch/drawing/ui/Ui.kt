package com.aisketch.drawing.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** Light/dark colours. Picked from the context's current night mode, so overlays follow the system theme. */
class Palette(
    val dark: Boolean,
    val bg: Int,
    val card: Int,
    val cardAlt: Int,
    val text: Int,
    val textDim: Int,
    val primary: Int,
    val onPrimary: Int,
    val outline: Int,
    val danger: Int,
    val success: Int,
    val warning: Int,
)

enum class ButtonKind { PRIMARY, TONAL, TEXT, DANGER }

/** Small helpers that build the whole UI in code (no XML layouts), so overlay windows and activities share it. */
object Ui {

    fun palette(ctx: Context): Palette {
        val night = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return if (night) {
            Palette(
                dark = true,
                bg = 0xFF101114.toInt(),
                card = 0xFF1B1D22.toInt(),
                cardAlt = 0xFF262932.toInt(),
                text = 0xFFECEDF1.toInt(),
                textDim = 0xFF9EA3B0.toInt(),
                primary = 0xFF8E9BFF.toInt(),
                onPrimary = 0xFF10133A.toInt(),
                outline = 0xFF383C47.toInt(),
                danger = 0xFFFF8A80.toInt(),
                success = 0xFF7DDC9A.toInt(),
                warning = 0xFFFFC857.toInt(),
            )
        } else {
            Palette(
                dark = false,
                bg = 0xFFF5F6FA.toInt(),
                card = 0xFFFFFFFF.toInt(),
                cardAlt = 0xFFEDEFF6.toInt(),
                text = 0xFF15171C.toInt(),
                textDim = 0xFF5F6472.toInt(),
                primary = 0xFF3D4BC4.toInt(),
                onPrimary = 0xFFFFFFFF.toInt(),
                outline = 0xFFD8DBE6.toInt(),
                danger = 0xFFC62828.toInt(),
                success = 0xFF1B7F3B.toInt(),
                warning = 0xFFB26A00.toInt(),
            )
        }
    }

    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
    fun dp(ctx: Context, v: Int): Int = dp(ctx, v.toFloat())

    fun rounded(color: Int, radiusPx: Float, strokeColor: Int = 0, strokePx: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(color)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }

    private fun withRipple(base: Drawable, radiusPx: Float, rippleColor: Int): Drawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), base, mask)
    }

    fun text(ctx: Context, s: CharSequence, sizeSp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }

    /** A rounded, ripple-feedback button built from a TextView. */
    fun button(ctx: Context, p: Palette, label: String, kind: ButtonKind = ButtonKind.TONAL, onClick: () -> Unit): TextView {
        val radius = dp(ctx, 14).toFloat()
        val (bg, fg) = when (kind) {
            ButtonKind.PRIMARY -> p.primary to p.onPrimary
            ButtonKind.TONAL -> p.cardAlt to p.text
            ButtonKind.TEXT -> Color.TRANSPARENT to p.primary
            ButtonKind.DANGER -> (if (p.dark) 0x33FF8A80 else 0x1AC62828) to p.danger
        }
        return TextView(ctx).apply {
            text = label
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(ctx, 44)
            setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8))
            background = withRipple(rounded(bg, radius), radius, (fg and 0x00FFFFFF) or 0x33000000)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /** Greys a button out and blocks clicks. */
    fun setEnabledLook(v: View, enabled: Boolean) {
        v.isEnabled = enabled
        v.isClickable = enabled
        v.alpha = if (enabled) 1f else 0.38f
    }

    fun card(ctx: Context, p: Palette, padDp: Int = 16): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val r = dp(ctx, 20).toFloat()
        background = rounded(p.card, r, p.outline, dp(ctx, 1))
        setPadding(dp(ctx, padDp), dp(ctx, padDp), dp(ctx, padDp), dp(ctx, padDp))
    }

    fun lp(w: Int, h: Int, weight: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(l, t, r, b) }

    val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    /** Row with a label (+ optional sub-label) and a switch. */
    fun switchRow(ctx: Context, p: Palette, title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ctx, 48)
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(ctx, title, 15f, p.text, bold = true))
        if (subtitle != null) col.addView(text(ctx, subtitle, 12f, p.textDim).apply { setPadding(0, dp(ctx, 2), 0, 0) })
        row.addView(col, lp(0, WRAP, 1f))
        val sw = Switch(ctx).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, v -> onChange(v) }
        }
        row.addView(sw, lp(WRAP, WRAP, 0f, l = dp(ctx, 12)))
        return row
    }

    /** Segmented selector, e.g. Slow | Medium | Fast. */
    fun segmented(ctx: Context, p: Palette, labels: List<String>, selected: Int, onSelect: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(p.cardAlt, dp(ctx, 12).toFloat())
            setPadding(dp(ctx, 3), dp(ctx, 3), dp(ctx, 3), dp(ctx, 3))
        }
        val items = ArrayList<TextView>()
        fun paint(sel: Int) {
            for ((i, tv) in items.withIndex()) {
                val on = i == sel
                tv.background = if (on) rounded(p.primary, dp(ctx, 10).toFloat()) else null
                tv.setTextColor(if (on) p.onPrimary else p.text)
            }
        }
        for ((i, label) in labels.withIndex()) {
            val tv = TextView(ctx).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                minHeight = dp(ctx, 38)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    paint(i)
                    onSelect(i)
                }
            }
            items.add(tv)
            row.addView(tv, lp(0, WRAP, 1f))
        }
        paint(selected)
        return row
    }

    /** Pads [root] by the system bars (needed for edge-to-edge on Android 15+) and sets icon contrast. */
    fun applySystemBars(activity: Activity, root: View, p: Palette) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        activity.window.statusBarColor = Color.TRANSPARENT
        activity.window.navigationBarColor = Color.TRANSPARENT
        val controller = WindowCompat.getInsetsController(activity.window, root)
        controller.isAppearanceLightStatusBars = !p.dark
        controller.isAppearanceLightNavigationBars = !p.dark
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }
}
