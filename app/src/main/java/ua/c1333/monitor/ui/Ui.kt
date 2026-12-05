package ua.c1333.monitor.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

object Geometry {
    /** Прямоугольник картинки внутри вью с учётом десквиза (letterbox/pillarbox). */
    fun fit(vw: Int, vh: Int, iw: Int, ih: Int, squeeze: Float): Rect {
        if (iw <= 0 || ih <= 0 || vw <= 0 || vh <= 0) return Rect(0, 0, vw, vh)
        val aspect = iw * squeeze / ih
        var w = vw
        var h = (vw / aspect).toInt()
        if (h > vh) {
            h = vh
            w = (vh * aspect).toInt()
        }
        val l = (vw - w) / 2
        val t = (vh - h) / 2
        return Rect(l, t, l + w, t + h)
    }
}

object Ui {
    const val ACCENT = 0xFFE53935.toInt()
    const val GREEN = 0xFF7CB342.toInt()
    const val BG = 0xFF0B0B0C.toInt()
    const val CARD = 0xFF16161A.toInt()
    const val TEXT_DIM = 0xFF9A9AA0.toInt()

    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun rounded(ctx: Context, fill: Int, stroke: Int, radiusDp: Float, strokeDp: Float = 1f) =
        GradientDrawable().apply {
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(fill)
            if (stroke != 0) setStroke(dp(ctx, strokeDp), stroke)
        }

    fun ripple(ctx: Context, fill: Int, stroke: Int, radiusDp: Float, strokeDp: Float = 1f) =
        RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), rounded(ctx, fill, stroke, radiusDp, strokeDp), null)

    fun text(ctx: Context, s: String, sizeSp: Float, color: Int = Color.WHITE, bold: Boolean = false) =
        TextView(ctx).apply {
            text = s
            textSize = sizeSp
            setTextColor(color)
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

    /** Крупная кнопка-плашка для стартового экрана. */
    fun bigButton(ctx: Context, s: String, color: Int, onClick: () -> Unit) =
        TextView(ctx).apply {
            text = s
            textSize = 15f
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            setTextColor(color)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            val p = dp(ctx, 16f)
            setPadding(p, p, p, p)
            background = ripple(ctx, (color and 0x00FFFFFF) or 0x14000000, color, 18f, 1.5f)
            isClickable = true
            setOnClickListener { onClick() }
        }

    fun card(ctx: Context) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = dp(ctx, 18f)
        setPadding(p, p, p, p)
        background = rounded(ctx, CARD, 0x22FFFFFF, 20f)
    }

    fun lp(ctx: Context, topDp: Float = 12f) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(ctx, topDp) }
}
