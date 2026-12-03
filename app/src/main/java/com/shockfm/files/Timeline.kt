package com.shockfm.files

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

/**
 * Стилизованный тайм-лайн из символов: пройденное "-", маркер "|", оставшееся "_".
 * Нажатие и перетаскивание перематывают.
 */
class TimeLine(ctx: Context) : View(ctx) {
    var max = 1
        set(v) {
            field = Math.max(v, 1)
            invalidate()
        }
    var progress = 0
        set(v) {
            field = v.coerceIn(0, max)
            invalidate()
        }
    var onStart: () -> Unit = {}
    var onMove: (Int) -> Unit = {}
    var onStop: (Int) -> Unit = {}

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = ctx.dp(17).toFloat()
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), context.dp(40))
    }

    private fun cells(): Int = Math.max(((width - paddingLeft - paddingRight) / paint.measureText("-")).toInt(), 2)

    override fun onDraw(c: Canvas) {
        val cw = paint.measureText("-")
        val n = cells()
        val head = Math.round(progress.toFloat() / max * (n - 1)).coerceIn(0, n - 1)
        val y = height / 2f + paint.textSize / 3f
        var x = (width - cw * n) / 2f
        paint.color = C.CYAN
        c.drawText("-".repeat(head), x, y, paint)
        x += cw * head
        paint.color = C.AMBER
        c.drawText("|", x, y, paint)
        x += cw
        paint.color = C.DIM
        c.drawText("_".repeat(n - 1 - head), x, y, paint)
    }

    private fun at(x: Float): Int {
        val cw = paint.measureText("-")
        val n = cells()
        val left = (width - cw * n) / 2f
        val f = ((x - left) / (cw * n)).coerceIn(0f, 1f)
        return (f * max).toInt()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                onStart()
                progress = at(e.x)
                onMove(progress)
            }
            MotionEvent.ACTION_MOVE -> {
                progress = at(e.x)
                onMove(progress)
            }
            MotionEvent.ACTION_UP -> {
                progress = at(e.x)
                onStop(progress)
            }
            MotionEvent.ACTION_CANCEL -> onStop(progress)
        }
        return true
    }
}
