package com.shockfm.files

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.TextView

/** Палитра в духе System Shock Remake: тёмная сталь, циан, янтарь, красный для опасных действий. */
object C {
    val BG = 0xFF070B0C.toInt()
    val PANEL = 0xFF0E1517.toInt()
    val LINE = 0xFF1B3A3E.toInt()
    val SEL = 0xFF0F2B30.toInt()
    val CYAN = 0xFF38E0D4.toInt()
    val AMBER = 0xFFFFA726.toInt()
    val RED = 0xFFE5533D.toInt()
    val GREEN = 0xFF7BE07B.toInt()
    val TEXT = 0xFFC5DAD7.toInt()
    val DIM = 0xFF6F8C8A.toInt()
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

fun alpha(c: Int, a: Int): Int = (c and 0x00FFFFFF) or (a shl 24)

/** Прямоугольник с острыми углами и тонкой рамкой. */
fun box(ctx: Context, fill: Int, stroke: Int, w: Int = 1): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        setStroke(ctx.dp(w), stroke)
    }

fun states(pressed: Drawable, normal: Drawable): StateListDrawable = StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_pressed), pressed)
    addState(intArrayOf(android.R.attr.state_selected), pressed)
    addState(intArrayOf(), normal)
}

fun TextView.mono(sp: Float, color: Int, bold: Boolean = false) {
    typeface = if (bold) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
    textSize = sp
    setTextColor(color)
}

fun shockButton(ctx: Context, text: String, color: Int = C.CYAN, onClick: () -> Unit): TextView =
    TextView(ctx).apply {
        this.text = text
        mono(12f, color, true)
        gravity = Gravity.CENTER
        setPadding(ctx.dp(6), ctx.dp(11), ctx.dp(6), ctx.dp(11))
        maxLines = 1
        background = states(
            box(ctx, alpha(color, 70), color),
            box(ctx, Color.TRANSPARENT, alpha(color, 140))
        )
        isClickable = true
        setOnClickListener { onClick() }
    }

/** Сегментный индикатор занятого места: циан -> янтарь -> красный. */
class SpaceBar(ctx: Context) : View(ctx) {
    var frac = 0f
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }
    private val paint = Paint()

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), context.dp(9))
    }

    override fun onDraw(c: Canvas) {
        val n = 32
        val gap = context.dp(2).toFloat()
        val sw = (width - gap * (n - 1)) / n
        val lit = Math.round(frac * n)
        val col = when {
            frac > 0.92f -> C.RED
            frac > 0.75f -> C.AMBER
            else -> C.CYAN
        }
        for (i in 0 until n) {
            paint.color = if (i < lit) col else C.LINE
            val l = i * (sw + gap)
            c.drawRect(l, 0f, l + sw, height.toFloat(), paint)
        }
    }
}
