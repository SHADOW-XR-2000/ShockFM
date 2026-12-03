package com.shockfm.files

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/** Категории файлов на главном экране; расширения — популярные форматы. */
enum class Cat(val label: String, val tab: String, val ext: Set<String>) {
    PHOTOS(
        "PHOTOS", "PHOTO",
        setOf("jpg", "jpeg", "jpe", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
    ),
    AUDIO(
        "AUDIO", "AUDIO",
        setOf(
            "mp3", "flac", "ogg", "oga", "opus", "wav", "m4a", "m4b", "aac", "wma", "amr",
            "mid", "midi", "ape", "wv", "aif", "aiff"
        )
    ),
    VIDEO(
        "VIDEO", "VIDEO",
        setOf(
            "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "3gp", "3g2", "m4v",
            "mpg", "mpeg", "ts", "m2ts", "vob", "divx", "ogv"
        )
    ),
    DOCS(
        "DOCUMENTS", "DOCS",
        setOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp",
            "rtf", "txt", "csv", "epub", "fb2", "djvu", "mobi", "md"
        )
    );

    fun has(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in ext
}

/** Папка, в которой лежат файлы категории: сколько их, общий размер, дата самого нового. */
class Group(val dir: String, val label: String) {
    var count = 0
    var bytes = 0L
    var mtime = 0L
}

/** Поиск файлов категории по всем накопителям; результат кэшируется на пару минут. */
object Scan {
    private class Hit(val at: Long, val groups: List<Group>)

    private val cache = ConcurrentHashMap<Cat, Hit>()
    private const val TTL = 120_000L

    fun invalidate() = cache.clear()

    fun get(cat: Cat, vols: List<Vol>): List<Group> {
        val h = cache[cat]
        if (h != null && System.currentTimeMillis() - h.at < TTL) return h.groups
        val g = scan(cat, vols)
        cache[cat] = Hit(System.currentTimeMillis(), g)
        return g
    }

    private fun isLink(f: File): Boolean = try {
        Files.isSymbolicLink(f.toPath())
    } catch (e: Exception) {
        false
    }

    private fun scan(cat: Cat, vols: List<Vol>): List<Group> {
        val out = ArrayList<Group>()
        val seen = HashSet<String>()
        for (v in vols) {
            val root = File(v.path)
            if (!seen.add(root.path)) continue
            val tag = if (v.kind == "INT") "" else "[${v.kind}] "
            val skip = setOf("${root.path}/Android/data", "${root.path}/Android/obb")
            val stack = ArrayDeque<File>()
            stack.addLast(root)
            while (stack.isNotEmpty()) {
                val d = stack.removeLast()
                val arr = d.listFiles() ?: continue
                var g: Group? = null
                for (f in arr) {
                    val n = f.name
                    if (f.isDirectory) {
                        if (n.startsWith(".") || f.path in skip || isLink(f)) continue
                        stack.addLast(f)
                    } else if (cat.has(n)) {
                        if (g == null) {
                            val rel = d.path.removePrefix(root.path).trim('/')
                            g = Group(d.path, tag + (if (rel.isEmpty()) "(ROOT)" else rel))
                        }
                        g.count++
                        g.bytes += f.length()
                        g.mtime = Math.max(g.mtime, f.lastModified())
                    }
                }
                if (g != null) out.add(g)
            }
        }
        return out
    }
}

/**
 * Виртуальная файловая система категории. Корень «/» — список папок с файлами категории,
 * внутри папки — только файлы этой категории. Все операции с файлами выполняются как на
 * обычном локальном накопителе (key = "local"), поэтому копирование, удаление, SHARE и просмотр работают.
 */
class CategoryFs(val cat: Cat, private val vols: List<Vol>) : Fs {
    private val base = LocalFs(cat.label, "/")

    override val title: String get() = cat.label
    override val key: String get() = base.key
    override val local: Boolean get() = true

    override fun start(): String = "/"

    override fun list(path: String): List<Entry> {
        if (path == "/") {
            return Scan.get(cat, vols).map {
                Entry(it.label, it.dir, true, it.bytes, it.mtime, "${it.count} FILES  ${fmtSize(it.bytes)}")
            }
        }
        val arr = File(path).listFiles() ?: throw IOException("ACCESS DENIED")
        return arr.filter { !it.isDirectory && cat.has(it.name) }
            .map { Entry(it.name, it.path, false, it.length(), it.lastModified()) }
    }

    override fun mkdir(path: String) = base.mkdir(path)
    override fun remove(path: String, dir: Boolean) = base.remove(path, dir)
    override fun rename(from: String, to: String) = base.rename(from, to)
    override fun input(path: String): InputStream = base.input(path)
    override fun output(path: String, size: Long): OutputStream = base.output(path, size)

    override fun space(path: String): Space? =
        base.space(if (path == "/") (vols.firstOrNull()?.path ?: "/") else path)

    override fun dup(): Fs = this
    override fun close() {}
}
