package com.shockfm.files

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class Progress {
    @Volatile var cancel = false
    @Volatile var line = ""
    @Volatile var bytes = 0L
    @Volatile var files = 0
}

class Cancelled : Exception("ABORTED")

/** Буфер обмена: что скопировано / вырезано и откуда. */
object Clip {
    var fs: Fs? = null
    var items: List<Entry> = emptyList()
    var cut = false

    fun set(f: Fs, l: List<Entry>, c: Boolean) {
        fs = f
        items = l
        cut = c
    }

    fun clear() {
        fs = null
        items = emptyList()
        cut = false
    }
}

object Ops {
    /** Один поток на всё: сетевые клиенты не потокобезопасны, UI на время операции блокируется диалогом. */
    val exec: ExecutorService = Executors.newSingleThreadExecutor()

    private const val BUF = 128 * 1024

    fun pump(i: InputStream, o: OutputStream, pg: Progress) {
        val b = ByteArray(BUF)
        while (true) {
            if (pg.cancel) throw Cancelled()
            val n = i.read(b)
            if (n < 0) break
            o.write(b, 0, n)
            pg.bytes += n
        }
    }

    private fun uniq(taken: Set<String>, name: String): String {
        if (name !in taken) return name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        var c: String
        do {
            c = "$stem ($i)$ext"
            i++
        } while (c in taken)
        return c
    }

    private fun copyEntry(src: Fs, e: Entry, dst: Fs, target: String, pg: Progress) {
        if (pg.cancel) throw Cancelled()
        pg.line = e.name
        if (e.dir) {
            try { dst.mkdir(target) } catch (x: Exception) { /* уже существует */ }
            for (c in src.list(e.path)) copyEntry(src, c, dst, join(target, c.name), pg)
        } else {
            try {
                src.input(e.path).use { i ->
                    dst.output(target, e.size).use { o -> pump(i, o, pg) }
                }
            } catch (x: Cancelled) {
                try { dst.remove(target, false) } catch (y: Exception) { }
                throw x
            }
            pg.files++
        }
    }

    fun deleteTree(fs: Fs, e: Entry, pg: Progress) {
        if (pg.cancel) throw Cancelled()
        pg.line = e.name
        if (e.dir) {
            for (c in fs.list(e.path)) deleteTree(fs, c, pg)
        }
        fs.remove(e.path, e.dir)
        pg.files++
    }

    /**
     * Копирование / перенос items в dstDir на dst0.
     * Имя при конфликте получает суффикс " (1)", существующие файлы не перезаписываются.
     */
    fun copy(src: Fs, items: List<Entry>, dst0: Fs, dstDir: String, move: Boolean, pg: Progress) {
        val dst = if (src === dst0 && !src.local) src.dup() else dst0
        try {
            val taken = dst.list(dstDir).map { it.name }.toMutableSet()
            for (e in items) {
                if (pg.cancel) throw Cancelled()
                val sameKey = src.key == dst0.key
                if (e.dir && sameKey) {
                    val d = dstDir.trimEnd('/')
                    val s = e.path.trimEnd('/')
                    if (d == s || d.startsWith("$s/")) throw IOException("CANNOT PASTE A FOLDER INTO ITSELF")
                }
                if (move && sameKey && parentOf(e.path).trimEnd('/') == dstDir.trimEnd('/')) continue
                val name = uniq(taken, e.name)
                taken.add(name)
                val target = join(dstDir, name)
                if (move) {
                    var done = false
                    if (sameKey) {
                        try {
                            src.rename(e.path, target)
                            pg.files++
                            done = true
                        } catch (x: Exception) {
                            if (!src.local) throw x
                        }
                    }
                    if (!done) {
                        copyEntry(src, e, dst, target, pg)
                        deleteTree(src, e, pg)
                    }
                } else {
                    copyEntry(src, e, dst, target, pg)
                }
            }
        } finally {
            if (dst !== dst0) dst.close()
        }
    }
}
