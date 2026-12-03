package com.shockfm.files

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView

private fun fmtTime(ms: Int): String {
    val s = Math.max(ms, 0) / 1000
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

/** Тонкая полоса прогресса. */
class ProgressLine(ctx: Context) : View(ctx) {
    var frac = 0f
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }
    private val p = Paint()

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), context.dp(3))
    }

    override fun onDraw(c: Canvas) {
        p.color = C.LINE
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
        p.color = C.CYAN
        c.drawRect(0f, 0f, width * frac, height.toFloat(), p)
    }
}

/** Мини-плеер внизу проводника: виден, пока что-то играет. Нажатие на название открывает полный экран. */
class MiniPlayer(ctx: Context, private val onOpen: () -> Unit) : LinearLayout(ctx), Player.Listener {
    private val ui = Handler(Looper.getMainLooper())
    private val line = ProgressLine(ctx)
    private val titleTv = TextView(ctx)
    private val playB = shockButton(ctx, ">") { Player.toggle() }

    private val tick = object : Runnable {
        override fun run() {
            progress()
            if (Player.state == 2) ui.postDelayed(this, 500)
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(C.PANEL)
        visibility = GONE

        val top = View(ctx)
        top.setBackgroundColor(C.LINE)
        addView(top, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(1)))
        addView(line, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(3)))

        val row = LinearLayout(ctx)
        row.orientation = HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(ctx.dp(8), ctx.dp(2), ctx.dp(4), ctx.dp(2))

        titleTv.mono(12f, C.CYAN, true)
        titleTv.setSingleLine(true)
        titleTv.ellipsize = TextUtils.TruncateAt.MARQUEE
        titleTv.setPadding(0, ctx.dp(10), ctx.dp(6), ctx.dp(10))
        titleTv.setOnClickListener { onOpen() }
        row.addView(titleTv, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        fun btn(b: TextView) {
            row.addView(b, LayoutParams(ctx.dp(46), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(ctx.dp(2), 0, ctx.dp(2), 0)
            })
        }
        btn(shockButton(ctx, "|<") { Player.prev() })
        btn(playB)
        btn(shockButton(ctx, ">|") { Player.next() })
        btn(shockButton(ctx, "X", C.AMBER) { Player.stop() })
        addView(row)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Player.listeners.add(this)
        onPlayerChange()
    }

    override fun onDetachedFromWindow() {
        Player.listeners.remove(this)
        ui.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    private fun progress() {
        val d = Player.duration
        line.frac = if (d > 0) Player.position.toFloat() / d else 0f
    }

    override fun onPlayerChange() {
        if (Player.state == 0) {
            visibility = GONE
            ui.removeCallbacks(tick)
            return
        }
        visibility = VISIBLE
        val a = if (Player.artist.isNotEmpty()) "  -  ${Player.artist}" else ""
        titleTv.text = (if (Player.state == 1) "... " else "") + Player.title + a
        titleTv.isSelected = true
        playB.text = if (Player.state == 2) "||" else ">"
        progress()
        ui.removeCallbacks(tick)
        if (Player.state == 2) ui.post(tick)
    }
}

/** Полноэкранный плеер: обложка, название, перемотка, управление, очередь. */
class PlayerScreen(private val ctx: Context, private val onClose: () -> Unit) : FrameLayout(ctx), Player.Listener {
    private val ui = Handler(Looper.getMainLooper())
    private val artIv = ImageView(ctx)
    private val noCover = TextView(ctx)
    private val titleTv = TextView(ctx)
    private val artistTv = TextView(ctx)
    private val seek = SeekBar(ctx)
    private val posTv = TextView(ctx)
    private val durTv = TextView(ctx)
    private val playB = shockButton(ctx, ">") { Player.toggle() }
    private val shufB = shockButton(ctx, "SHUF") {
        Player.shuffle = !Player.shuffle
        onPlayerChange()
    }
    private val repB = shockButton(ctx, "REP:OFF") {
        Player.repeat = (Player.repeat + 1) % 3
        onPlayerChange()
    }
    private val listView = ListView(ctx)
    private var dragging = false
    private var lastIndex = -2
    private var closed = false

    private val tick = object : Runnable {
        override fun run() {
            progress()
            if (!closed) ui.postDelayed(this, 500)
        }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = Player.queue.size
        override fun getItem(position: Int): Any = position
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, v: View?, parent: ViewGroup?): View {
            val t = (v as? TextView) ?: TextView(ctx).apply {
                mono(12f, C.TEXT)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
            }
            val cur = position == Player.index
            val tr = Player.queue.getOrNull(position)
            t.text = (if (cur) "> " else "  ") + (tr?.e?.name ?: "")
            t.setTextColor(if (cur) C.CYAN else C.TEXT)
            t.setBackgroundColor(if (cur) C.SEL else Color.TRANSPARENT)
            return t
        }
    }

    init {
        setBackgroundColor(C.BG)
        isClickable = true

        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL

        // шапка
        val bar = LinearLayout(ctx)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(8), ctx.dp(8))
        val head = TextView(ctx)
        head.mono(13f, C.CYAN, true)
        head.text = "NOW PLAYING"
        bar.addView(head, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(
            shockButton(ctx, "X", C.AMBER) { close() },
            LinearLayout.LayoutParams(ctx.dp(56), ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        col.addView(bar)

        // обложка
        val artFrame = FrameLayout(ctx)
        artFrame.setPadding(ctx.dp(28), ctx.dp(8), ctx.dp(28), ctx.dp(8))
        artIv.scaleType = ImageView.ScaleType.FIT_CENTER
        artFrame.addView(artIv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        noCover.mono(12f, C.DIM)
        noCover.text = "[ NO COVER ]"
        noCover.gravity = Gravity.CENTER
        noCover.background = box(ctx, C.PANEL, C.LINE)
        artFrame.addView(noCover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        col.addView(artFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3f))

        // название
        titleTv.mono(15f, C.CYAN, true)
        titleTv.gravity = Gravity.CENTER
        titleTv.maxLines = 2
        titleTv.ellipsize = TextUtils.TruncateAt.END
        titleTv.setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(16), 0)
        col.addView(titleTv)
        artistTv.mono(11f, C.DIM)
        artistTv.gravity = Gravity.CENTER
        artistTv.maxLines = 1
        artistTv.setPadding(ctx.dp(16), ctx.dp(2), ctx.dp(16), ctx.dp(6))
        col.addView(artistTv)

        // перемотка
        seek.progressTintList = ColorStateList.valueOf(C.CYAN)
        seek.thumbTintList = ColorStateList.valueOf(C.CYAN)
        seek.progressBackgroundTintList = ColorStateList.valueOf(C.LINE)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) posTv.text = fmtTime(p)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                dragging = true
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                dragging = false
                Player.seek(sb.progress)
            }
        })
        col.addView(seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(ctx.dp(10), 0, ctx.dp(10), 0)
        })
        val times = LinearLayout(ctx)
        times.orientation = LinearLayout.HORIZONTAL
        times.setPadding(ctx.dp(18), 0, ctx.dp(18), ctx.dp(4))
        posTv.mono(10.5f, C.DIM)
        durTv.mono(10.5f, C.DIM)
        durTv.gravity = Gravity.END
        times.addView(posTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        times.addView(durTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(times)

        // кнопки
        val ctl = LinearLayout(ctx)
        ctl.orientation = LinearLayout.HORIZONTAL
        ctl.gravity = Gravity.CENTER_VERTICAL
        ctl.setPadding(ctx.dp(8), ctx.dp(4), ctx.dp(8), ctx.dp(8))
        fun cb(b: TextView, w: Float) {
            ctl.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply {
                setMargins(ctx.dp(3), 0, ctx.dp(3), 0)
            })
        }
        cb(shufB, 1.2f)
        cb(shockButton(ctx, "|<") { Player.prev() }, 1f)
        cb(playB, 1.4f)
        cb(shockButton(ctx, ">|") { Player.next() }, 1f)
        cb(repB, 1.4f)
        col.addView(ctl)

        // очередь
        listView.divider = null
        listView.dividerHeight = 0
        listView.setBackgroundColor(C.PANEL)
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, p, _ -> Player.jump(p) }
        col.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 2f))

        addView(col, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Player.listeners.add(this)
        onPlayerChange()
        ui.post(tick)
    }

    override fun onDetachedFromWindow() {
        Player.listeners.remove(this)
        ui.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    fun close() {
        if (closed) return
        closed = true
        ui.removeCallbacks(tick)
        onClose()
    }

    private fun progress() {
        val d = Player.duration
        val p = Player.position
        if (!dragging) {
            seek.max = Math.max(d, 1)
            seek.progress = p
            posTv.text = fmtTime(p)
        }
        durTv.text = fmtTime(d)
    }

    override fun onPlayerChange() {
        if (Player.state == 0) {
            close()
            return
        }
        titleTv.text = Player.title
        artistTv.text = Player.artist
        val a = Player.art
        if (a != null) {
            artIv.setImageBitmap(a)
            artIv.visibility = View.VISIBLE
            noCover.visibility = View.GONE
        } else {
            artIv.setImageDrawable(null)
            artIv.visibility = View.GONE
            noCover.visibility = View.VISIBLE
        }
        playB.text = if (Player.state == 2) "||" else ">"
        shufB.isSelected = Player.shuffle
        repB.text = arrayOf("REP:OFF", "REP:ALL", "REP:ONE")[Player.repeat]
        repB.isSelected = Player.repeat != 0
        adapter.notifyDataSetChanged()
        if (lastIndex != Player.index) {
            lastIndex = Player.index
            listView.setSelection(Math.max(Player.index - 1, 0))
        }
        progress()
    }
}
