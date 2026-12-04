package com.shockfm.files

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.VideoView
import java.io.File

/**
 * Встроенный видеоплеер на весь экран. Файл уже локальный (сетевые и архивные копируются в кэш заранее).
 * Сначала показывается первый кадр, воспроизведение начинается после нажатия PLAY.
 * Касание прячет и показывает панель, свайп влево и вправо листает медиафайлы папки.
 */
class VideoScreen(
    private val act: Activity,
    file: File,
    name: String,
    private val hasPrev: Boolean,
    private val hasNext: Boolean,
    startLandscape: Boolean,
    private val onNav: (Int) -> Unit,
    private val onDelete: () -> Unit,
    private val onFail: () -> Unit,
    private val onClose: () -> Unit
) : FrameLayout(act) {
    private val ui = Handler(Looper.getMainLooper())
    private val video = VideoView(act)
    private val poster = ImageView(act)
    private val top = LinearLayout(act)
    private val bottom = LinearLayout(act)
    private val line = TimeLine(act)
    private val posTv = TextView(act)
    private val durTv = TextView(act)
    private val playB = shockButton(act, ">") { toggle() }
    private val bigPlay = shockButton(act, "> PLAY") { toggle() }
    private var dragging = false
    private var closed = false
    private var shown = true
    private var ready = false
    private var started = false

    /** текущая ориентация выбрана вручную (ROT); переносится на следующее видео */
    var landscape = startLandscape
        private set

    private val tick = object : Runnable {
        override fun run() {
            progress()
            if (!closed) ui.postDelayed(this, 400)
        }
    }
    private val hide = Runnable { show(false) }

    private val gesture = GestureDetector(act, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (!inPanel(e.x, e.y)) show(!shown)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (e1 == null || inPanel(e1.x, e1.y)) return false
            val dx = e2.x - e1.x
            if (Math.abs(dx) > act.dp(80) && Math.abs(vx) > Math.abs(vy) && Math.abs(vx) > 400) {
                if (dx < 0 && hasNext) onNav(1)
                if (dx > 0 && hasPrev) onNav(-1)
                return true
            }
            return false
        }
    })

    private fun hits(v: View, x: Float, y: Float): Boolean =
        v.visibility == View.VISIBLE && x >= v.left && x <= v.right && y >= v.top && y <= v.bottom

    private fun inPanel(x: Float, y: Float): Boolean = hits(top, x, y) || hits(bottom, x, y) || hits(bigPlay, x, y)

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        gesture.onTouchEvent(e)
        return super.dispatchTouchEvent(e)
    }

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        keepScreenOn = true

        if (landscape) act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        // звук музыки не должен идти поверх видео
        if (Player.state == 2) Player.pause()

        video.setOnPreparedListener {
            ready = true
            line.max = video.duration
            durTv.text = fmtTime(video.duration)
            try { video.seekTo(1) } catch (x: Exception) { }
            sync()
        }
        video.setOnCompletionListener {
            sync()
            show(true)
        }
        video.setOnErrorListener { _, _, _ ->
            if (!closed) {
                close(false)
                onFail()
            }
            true
        }
        addView(video, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

        // первый кадр поверх плеера, пока не нажат PLAY
        poster.scaleType = ImageView.ScaleType.FIT_CENTER
        poster.setBackgroundColor(Color.BLACK)
        addView(poster, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        Thread {
            var bmp: Bitmap? = null
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(file.path)
                bmp = r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (x: Throwable) {
            } finally {
                try { r.release() } catch (x: Throwable) { }
            }
            val b = bmp
            ui.post { if (!closed && !started && b != null) poster.setImageBitmap(b) }
        }.start()

        bigPlay.textSize = 16f
        addView(bigPlay, LayoutParams(act.dp(150), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // верхняя панель
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        top.setBackgroundColor(com.shockfm.files.alpha(C.BG, 200))
        top.setPadding(act.dp(14), act.dp(8), act.dp(8), act.dp(8))
        val title = TextView(act)
        title.mono(13f, C.CYAN, true)
        title.text = name
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.MIDDLE
        top.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(
            shockButton(act, "DEL", C.RED) { onDelete() },
            LinearLayout.LayoutParams(act.dp(60), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = act.dp(6) }
        )
        top.addView(
            shockButton(act, "ROT") { rotate() },
            LinearLayout.LayoutParams(act.dp(60), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = act.dp(6) }
        )
        top.addView(
            shockButton(act, "X", C.AMBER) { close(false) },
            LinearLayout.LayoutParams(act.dp(56), ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        addView(top, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // нижняя панель: тайм-лайн, время, кнопки
        bottom.orientation = LinearLayout.VERTICAL
        bottom.setBackgroundColor(com.shockfm.files.alpha(C.BG, 200))
        bottom.setPadding(act.dp(8), act.dp(4), act.dp(8), act.dp(8))
        line.onStart = {
            dragging = true
            ui.removeCallbacks(hide)
        }
        line.onMove = { p -> posTv.text = fmtTime(p) }
        line.onStop = { p ->
            dragging = false
            if (ready) video.seekTo(p)
            schedule()
        }
        bottom.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val times = LinearLayout(act)
        times.orientation = LinearLayout.HORIZONTAL
        times.setPadding(act.dp(10), 0, act.dp(10), act.dp(4))
        posTv.mono(10.5f, C.DIM)
        posTv.text = "0:00"
        durTv.mono(10.5f, C.DIM)
        durTv.gravity = Gravity.END
        durTv.text = "0:00"
        times.addView(posTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        times.addView(durTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottom.addView(times)

        val ctl = LinearLayout(act)
        ctl.orientation = LinearLayout.HORIZONTAL
        fun cb(b: TextView, w: Float = 1f) {
            ctl.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply {
                setMargins(act.dp(2), 0, act.dp(2), 0)
            })
        }
        cb(shockButton(act, "|<", if (hasPrev) C.CYAN else C.DIM) { if (hasPrev) onNav(-1) })
        cb(shockButton(act, "-10") { jump(-10000) })
        cb(playB, 1.3f)
        cb(shockButton(act, "+10") { jump(10000) })
        cb(shockButton(act, ">|", if (hasNext) C.CYAN else C.DIM) { if (hasNext) onNav(1) })
        bottom.addView(ctl)
        addView(bottom, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        immersive(true)
        video.setVideoURI(Uri.fromFile(file))
        ui.post(tick)
    }

    private fun toggle() {
        if (!ready) return
        if (!started) {
            started = true
            poster.visibility = View.GONE
            bigPlay.visibility = View.GONE
            video.start()
        } else if (video.isPlaying) {
            video.pause()
        } else {
            video.start()
        }
        sync()
        schedule()
    }

    private fun jump(ms: Int) {
        if (!ready) return
        video.seekTo((video.currentPosition + ms).coerceIn(0, video.duration))
        progress()
        schedule()
    }

    private fun rotate() {
        landscape = !landscape
        act.requestedOrientation =
            if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun sync() {
        playB.text = if (ready && video.isPlaying) "||" else ">"
    }

    private fun show(v: Boolean) {
        shown = v
        val vis = if (v) View.VISIBLE else View.GONE
        top.visibility = vis
        bottom.visibility = vis
        ui.removeCallbacks(hide)
        if (v) schedule()
    }

    /** Панель прячется сама через 3 секунды, пока идёт воспроизведение. */
    private fun schedule() {
        ui.removeCallbacks(hide)
        if (shown && ready && video.isPlaying && !dragging) ui.postDelayed(hide, 3000)
    }

    private fun progress() {
        if (!ready || dragging) return
        val p = video.currentPosition
        line.progress = p
        posTv.text = fmtTime(p)
        sync()
    }

    private fun immersive(on: Boolean) {
        val w = act.window
        if (Build.VERSION.SDK_INT >= 30) {
            val c = w.insetsController ?: return
            if (on) c.hide(WindowInsets.Type.systemBars()) else c.show(WindowInsets.Type.systemBars())
        } else {
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = if (on) {
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            } else {
                0
            }
        }
    }

    /** keepOrientation: переход к следующему видео, ориентация экрана сохраняется. */
    fun close(keepOrientation: Boolean) {
        if (closed) return
        closed = true
        ui.removeCallbacksAndMessages(null)
        try { video.stopPlayback() } catch (e: Exception) { }
        immersive(false)
        if (!keepOrientation) act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        onClose()
    }
}
