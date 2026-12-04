package com.shockfm.files

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Корзина. На каждом локальном накопителе в корне лежит скрытая папка .ShockTrash.
 * Внутри — по папке на каждый удалённый объект: <id>/<имя> и <id>/.meta (исходный путь и время удаления).
 * Перемещение внутри одного накопителя — это переименование, поэтому оно мгновенное.
 */
object Trash {
    const val DIR = ".ShockTrash"
    private const val META = ".meta"

    /** Корень накопителя, на котором лежит путь, либо null (тогда корзины для него нет). */
    fun rootOf(path: String): File? {
        var best: Vol? = null
        for (v in Volumes.list(ShockApp.ctx)) {
            val p = v.path.trimEnd('/')
            if (path.startsWith("$p/") && (best == null || p.length > best.path.length)) best = v
        }
        val b = best ?: return null
        val root = File(b.path)
        // не трогаем сами корни и содержимое корзины
        if (path.contains("/$DIR/")) return null
        return root
    }

    fun roots(): List<File> = Volumes.list(ShockApp.ctx).map { File(it.path, DIR) }.filter { it.isDirectory }

    fun move(path: String) {
        val src = File(path)
        val root = rootOf(path) ?: throw IOException("NO TRASH FOR THIS PATH")
        val base = File(root, DIR)
        base.mkdirs()
        try { File(base, ".nomedia").createNewFile() } catch (x: Exception) { }
        val id = java.lang.Long.toString(System.currentTimeMillis(), 36) + "_" + (Math.random() * 1000).toInt()
        val d = File(base, id)
        if (!d.mkdirs()) throw IOException("CANNOT CREATE TRASH")
        File(d, META).writeText(path + "\n" + System.currentTimeMillis())
        if (!src.renameTo(File(d, src.name))) {
            d.deleteRecursively()
            throw IOException("CANNOT MOVE TO TRASH")
        }
    }

    /** Верхний уровень корзины: <накопитель>/.ShockTrash/<id>/<объект>. */
    fun isTop(path: String): Boolean = File(path).parentFile?.parentFile?.name == DIR

    fun canRestore(path: String): Boolean = isTop(path) && File(File(path).parentFile, META).exists()

    private fun meta(path: String): List<String> =
        try { File(File(path).parentFile, META).readLines() } catch (x: Exception) { emptyList() }

    fun origin(path: String): String = meta(path).firstOrNull() ?: ""
    fun when_(path: String): Long = meta(path).getOrNull(1)?.toLongOrNull() ?: File(path).lastModified()

    fun restore(path: String) {
        val orig = origin(path)
        if (orig.isEmpty()) throw IOException("NO ORIGINAL PATH")
        var dst = File(orig)
        dst.parentFile?.mkdirs()
        if (dst.exists()) {
            val stem = dst.name.substringBeforeLast('.', dst.name)
            val ext = if (dst.name.contains('.')) "." + dst.name.substringAfterLast('.') else ""
            var k = 1
            while (dst.exists()) {
                dst = File(dst.parentFile, "$stem (restored${if (k > 1) " $k" else ""})$ext")
                k++
            }
        }
        if (!File(path).renameTo(dst)) throw IOException("CANNOT RESTORE")
        File(path).parentFile?.deleteRecursively()
    }

    /** Окончательно удалить объект верхнего уровня вместе со служебной папкой. */
    fun purge(path: String) {
        File(path).parentFile?.deleteRecursively()
    }

    fun empty() {
        for (r in roots()) {
            r.listFiles()?.forEach { if (it.isDirectory) it.deleteRecursively() }
        }
    }
}

/** Виртуальная ФС корзины: корень «/» — удалённые объекты со всех накопителей, дальше обычные пути. */
class TrashFs : Fs {
    private val base = LocalFs("TRASH", "/")

    override val title: String get() = "TRASH"
    override val key: String get() = base.key
    override val local: Boolean get() = true

    override fun start(): String = "/"

    override fun list(path: String): List<Entry> {
        if (path != "/") return base.list(path)
        val out = ArrayList<Entry>()
        for (r in Trash.roots()) {
            val ids = r.listFiles() ?: continue
            for (d in ids) {
                if (!d.isDirectory) continue
                val item = d.listFiles()?.firstOrNull { it.name != ".meta" } ?: continue
                val from = parentOf(Trash.origin(item.path))
                out.add(
                    Entry(
                        item.name, item.path, item.isDirectory,
                        if (item.isDirectory) -1 else item.length(),
                        Trash.when_(item.path), "FROM $from"
                    )
                )
            }
        }
        return out
    }

    override fun mkdir(path: String) = base.mkdir(path)
    override fun remove(path: String, dir: Boolean) = base.remove(path, dir)
    override fun rename(from: String, to: String) = base.rename(from, to)
    override fun input(path: String): InputStream = base.input(path)
    override fun output(path: String, size: Long): OutputStream = base.output(path, size)

    override fun space(path: String): Space? =
        base.space(if (path == "/") Volumes.list(ShockApp.ctx).first().path else path)

    override fun dup(): Fs = this
    override fun close() {}
}
