package com.shockfm.files

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Миниатюры изображений для списка файлов (только локальные накопители).
 * Кэш в памяти (1/16 кучи), декодирование в двух фоновых потоках;
 * запрос пропускается, если строка списка к этому моменту уже переиспользована.
 */
object Thumbs {
    private const val SIZE = 112

    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 16).toInt()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val bad: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val pool = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, LinkedBlockingQueue())
    private val ui = Handler(Looper.getMainLooper())

    private fun key(e: Entry) = "${e.path}|${e.mtime}|${e.size}"

    fun peek(e: Entry): Bitmap? = cache.get(key(e))

    fun load(e: Entry, needed: () -> Boolean, done: (Bitmap) -> Unit) {
        val k = key(e)
        if (k in bad) return
        pool.execute {
            if (!needed()) return@execute
            var b = cache.get(k)
            if (b == null) {
                b = try { decode(e.path) } catch (t: Throwable) { null }
                if (b == null) {
                    bad.add(k)
                } else {
                    cache.put(k, b)
                }
            }
            val r = b
            if (r != null) ui.post { done(r) }
        }
    }

    fun clear() {
        cache.evictAll()
        bad.clear()
    }

    private fun decode(path: String): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null

        var s = 1
        while (Math.min(o.outWidth, o.outHeight) / (s * 2) >= SIZE) s *= 2
        var b = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null

        val ext = path.substringAfterLast('.', "").lowercase()
        if (ext == "jpg" || ext == "jpeg") {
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
                val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rot) }, true)
                if (r !== b) b.recycle()
                b = r
            }
        }

        // квадрат по центру
        val side = Math.min(b.width, b.height)
        var sq = Bitmap.createBitmap(b, (b.width - side) / 2, (b.height - side) / 2, side, side)
        if (sq !== b) b.recycle()
        if (side > SIZE) {
            val sc = Bitmap.createScaledBitmap(sq, SIZE, SIZE, true)
            if (sc !== sq) sq.recycle()
            sq = sc
        }
        return sq
    }
}
