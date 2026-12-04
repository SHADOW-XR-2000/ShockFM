package com.shockfm.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Collections

private val IMG_EXT = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")

fun isImage(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in IMG_EXT

/** Изображение или анимация с масштабированием щипком, двойным тапом и перетаскиванием. */
class ZoomView(ctx: Context) : View(ctx) {
    private var bmp: Bitmap? = null
    private var anim: Drawable? = null
    private var iw = 0
    private var ih = 0
    private val m = Matrix()
    private val v = FloatArray(9)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var fitScale = 1f

    /** +1 — следующее изображение, -1 — предыдущее (свайп на неувеличенной картинке) */
    var onSwipe: ((Int) -> Unit)? = null
    var onTap: (() -> Unit)? = null

    private fun has() = iw > 0 && ih > 0

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            if (!has()) return false
            val cur = scale()
            val nf = (cur * d.scaleFactor).coerceIn(fitScale, fitScale * 8f)
            val f = nf / cur
            m.postScale(f, f, d.focusX, d.focusY)
            clamp()
            invalidate()
            return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!has() || scaler.isInProgress) return false
            m.postTranslate(-dx, -dy)
            clamp()
            invalidate()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!has()) return false
            if (scale() > fitScale * 1.05f) {
                fit()
            } else {
                val f = fitScale * 3f / scale()
                m.postScale(f, f, e.x, e.y)
                clamp()
                invalidate()
            }
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap?.invoke()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scale() <= fitScale * 1.02f && Math.abs(vx) > 900f && Math.abs(vx) > Math.abs(vy) * 1.5f) {
                onSwipe?.invoke(if (vx < 0) 1 else -1)
                return true
            }
            return false
        }
    })

    /** Освобождает текущее содержимое: останавливает анимацию, освобождает bitmap. */
    private fun clear() {
        anim?.let {
            (it as? Animatable)?.stop()
            it.callback = null
        }
        anim = null
        val o = bmp
        bmp = null
        o?.recycle()
        iw = 0
        ih = 0
    }

    fun setBitmap(b: Bitmap?) {
        clear()
        bmp = b
        iw = b?.width ?: 0
        ih = b?.height ?: 0
        fit()
    }

    fun setAnimated(d: Drawable, w: Int, h: Int) {
        clear()
        anim = d
        iw = w
        ih = h
        d.callback = this
        d.setBounds(0, 0, w, h)
        fit()
        (d as? Animatable)?.start()
    }

    override fun verifyDrawable(who: Drawable): Boolean = who === anim || super.verifyDrawable(who)

    private fun scale(): Float {
        m.getValues(v)
        return v[Matrix.MSCALE_X]
    }

    private fun fit() {
        if (!has() || width == 0 || height == 0) {
            invalidate()
            return
        }
        val s = Math.min(width.toFloat() / iw, height.toFloat() / ih)
        fitScale = s
        m.reset()
        m.postScale(s, s)
        m.postTranslate((width - iw * s) / 2f, (height - ih * s) / 2f)
        invalidate()
    }

    private fun clamp() {
        if (!has()) return
        val r = RectF(0f, 0f, iw.toFloat(), ih.toFloat())
        m.mapRect(r)
        val w = width.toFloat()
        val h = height.toFloat()
        val dx = if (r.width() <= w) (w - r.width()) / 2f - r.left
        else if (r.left > 0f) -r.left
        else if (r.right < w) w - r.right
        else 0f
        val dy = if (r.height() <= h) (h - r.height()) / 2f - r.top
        else if (r.top > 0f) -r.top
        else if (r.bottom < h) h - r.bottom
        else 0f
        m.postTranslate(dx, dy)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        fit()
    }

    override fun onDraw(c: Canvas) {
        val b = bmp
        if (b != null) {
            c.drawBitmap(b, m, paint)
            return
        }
        val d = anim ?: return
        c.save()
        c.concat(m)
        d.draw(c)
        c.restore()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        gestures.onTouchEvent(e)
        return true
    }
}

/**
 * Полноэкранный просмотрщик поверх проводника. Листает все изображения текущей папки
 * (свайп или кнопки < >). GIF и анимированный WebP играют на Android 9+ (если включено в настройках).
 * Для сетевых файлов картинка сначала скачивается во временный кэш.
 */
class ImageViewer(
    private val ctx: Context,
    private val fs: Fs,
    items0: List<Entry>,
    start: Int,
    private val onVideo: (Entry) -> Unit,
    private val onDelete: (Entry, () -> Unit) -> Unit,
    private val onClose: () -> Unit
) : FrameLayout(ctx) {
    private val items = ArrayList(items0)

    private class Loaded(val bmp: Bitmap?, val anim: Drawable?, val w: Int, val h: Int, val dim: String)

    private val ui = Handler(Looper.getMainLooper())
    private val zoom = ZoomView(ctx)
    private val titleTv = TextView(ctx)
    private val infoTv = TextView(ctx)
    private val statusTv = TextView(ctx)
    private val topBar = LinearLayout(ctx)
    private val bottomBar = LinearLayout(ctx)
    private val temp: MutableList<File> = Collections.synchronizedList(ArrayList<File>())

    private var idx = start
    private var gen = 0
    private var closed = false
    @Volatile private var curPg: Progress? = null

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true

        addView(zoom, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        statusTv.mono(12f, C.AMBER, true)
        statusTv.gravity = Gravity.CENTER
        addView(
            statusTv,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        topBar.orientation = LinearLayout.HORIZONTAL
        topBar.gravity = Gravity.CENTER_VERTICAL
        topBar.setBackgroundColor(com.shockfm.files.alpha(C.BG, 215))
        topBar.setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(8), ctx.dp(8))
        titleTv.mono(12f, C.CYAN, true)
        titleTv.maxLines = 1
        titleTv.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        topBar.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(
            shockButton(ctx, "DEL", C.RED) { if (idx in items.indices) onDelete(items[idx]) { removeCurrent() } },
            LinearLayout.LayoutParams(ctx.dp(60), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = ctx.dp(6) }
        )
        topBar.addView(
            shockButton(ctx, "X", C.AMBER) { close() },
            LinearLayout.LayoutParams(ctx.dp(56), ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        addView(
            topBar,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )

        bottomBar.orientation = LinearLayout.HORIZONTAL
        bottomBar.gravity = Gravity.CENTER_VERTICAL
        bottomBar.setBackgroundColor(com.shockfm.files.alpha(C.BG, 215))
        bottomBar.setPadding(ctx.dp(8), ctx.dp(6), ctx.dp(8), ctx.dp(6))
        bottomBar.addView(
            shockButton(ctx, "<") { prev() },
            LinearLayout.LayoutParams(ctx.dp(64), ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        infoTv.mono(10.5f, C.DIM)
        infoTv.gravity = Gravity.CENTER
        bottomBar.addView(infoTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottomBar.addView(
            shockButton(ctx, ">") { next() },
            LinearLayout.LayoutParams(ctx.dp(64), ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        addView(
            bottomBar,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        zoom.onTap = {
            val vis = if (topBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            topBar.visibility = vis
            bottomBar.visibility = vis
        }
        zoom.onSwipe = { d -> if (d > 0) next() else prev() }

        show(idx)
    }

    private fun next() {
        if (idx < items.size - 1) show(idx + 1)
    }

    private fun prev() {
        if (idx > 0) show(idx - 1)
    }

    /** Файл удалён: убрать его из списка и показать соседний. */
    private fun removeCurrent() {
        if (closed || idx !in items.indices) return
        items.removeAt(idx)
        if (items.isEmpty()) close() else show(Math.min(idx, items.size - 1))
    }

    private fun show(i: Int) {
        // в ленте встречается видео: просмотрщик уступает место видеоплееру
        if (!isImage(items[i].name)) {
            onVideo(items[i])
            return
        }
        idx = i
        gen++
        val g = gen
        curPg?.cancel = true
        val e = items[i]
        titleTv.text = "${i + 1}/${items.size}  ${e.name}"
        infoTv.text = "${fmtSize(e.size)}   ${fmtDate(e.mtime)}"
        statusTv.setTextColor(C.AMBER)
        statusTv.text = "LOADING..."
        statusTv.visibility = View.VISIBLE
        zoom.setBitmap(null)

        val pg = Progress()
        curPg = pg
        Ops.exec.execute {
            var res: Loaded? = null
            var err: String? = null
            try {
                if (g == gen) {
                    val file = if (fs.local) File(e.path) else fetch(e, pg)
                    res = decode(file)
                }
            } catch (x: Cancelled) {
                // переключились на другую картинку
            } catch (x: Throwable) {
                err = if (x is OutOfMemoryError) "IMAGE TOO LARGE" else (x.message ?: x.javaClass.simpleName)
            }
            val r = res
            val er = err
            ui.post {
                if (!closed && g == gen) {
                    if (r != null) {
                        statusTv.visibility = View.GONE
                        infoTv.text = "${fmtSize(e.size)}   ${r.dim}   ${fmtDate(e.mtime)}"
                        if (r.anim != null) zoom.setAnimated(r.anim, r.w, r.h) else zoom.setBitmap(r.bmp)
                    } else if (er != null) {
                        statusTv.setTextColor(C.RED)
                        statusTv.text = "! $er"
                    }
                } else {
                    r?.bmp?.recycle()
                    (r?.anim as? Animatable)?.stop()
                }
            }
        }
    }

    private fun fetch(e: Entry, pg: Progress): File {
        val dir = File(ctx.cacheDir, "open").apply { mkdirs() }
        val f = File(dir, Integer.toHexString(e.path.hashCode()) + "_" + e.name)
        if (f.exists() && f.length() > 0) return f
        temp.add(f)
        try {
            fs.input(e.path).use { i -> FileOutputStream(f).use { o -> Ops.pump(i, o, pg) } }
        } catch (x: Throwable) {
            f.delete()
            throw x
        }
        return f
    }

    private fun target(): Int {
        val dm = ctx.resources.displayMetrics
        return Math.min(3072, Math.max(dm.widthPixels, dm.heightPixels) * 2)
    }

    private fun decode(file: File): Loaded {
        val ext = file.name.substringAfterLast('.', "").lowercase()
        if (Prefs.anim && Build.VERSION.SDK_INT >= 28 && (ext == "gif" || ext == "webp")) {
            val a = try { decodeAnim(file) } catch (x: Throwable) { null }
            if (a != null) return a
        }
        return decodeStill(file)
    }

    /** Анимированный GIF / WebP; null, если файл не анимирован (тогда грузится как обычная картинка). */
    @RequiresApi(28)
    private fun decodeAnim(file: File): Loaded? {
        var w = 0
        var h = 0
        val limit = target()
        val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { dec, info, _ ->
            w = info.size.width
            h = info.size.height
            var s = 1
            while (Math.max(w, h) / s > limit) s *= 2
            if (s > 1) dec.setTargetSampleSize(s)
        }
        if (d is AnimatedImageDrawable) {
            d.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
            return Loaded(null, d, d.intrinsicWidth, d.intrinsicHeight, "${w}x${h}")
        }
        return null
    }

    private fun decodeStill(file: File): Loaded {
        val path = file.path
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) throw IOException("UNSUPPORTED IMAGE")

        val limit = target()
        var s = 1
        while (Math.max(o.outWidth, o.outHeight) / s > limit) s *= 2

        val o2 = BitmapFactory.Options().apply { inSampleSize = s }
        var b = BitmapFactory.decodeFile(path, o2) ?: throw IOException("DECODE FAILED")

        val rot = try {
            when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                6 -> 90f
                3 -> 180f
                8 -> 270f
                else -> 0f
            }
        } catch (x: Exception) {
            0f
        }
        if (rot != 0f) {
            val mx = Matrix().apply { postRotate(rot) }
            val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, mx, true)
            if (r !== b) b.recycle()
            b = r
        }
        return Loaded(b, null, b.width, b.height, "${o.outWidth}x${o.outHeight}")
    }

    fun close() {
        if (closed) return
        closed = true
        gen++
        curPg?.cancel = true
        zoom.setBitmap(null)
        val files = ArrayList(temp)
        Ops.exec.execute { files.forEach { try { it.delete() } catch (x: Exception) { } } }
        onClose()
    }
}
