package com.shockfm.files

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// Форматы на основе zip. Первые открываются нажатием, остальные (apk, docx...) нажатием открываются
// приложением по умолчанию, а как архив — кнопкой BROWSE.
private val ARC_TAP = setOf("zip", "jar", "cbz", "aar", "xpi")
private val ARC_ALL = ARC_TAP + setOf("apk", "docx", "xlsx", "pptx", "odt", "ods", "odp", "epub", "war")

private fun extOf(name: String) = name.substringAfterLast('.', "").lowercase()

fun isArchive(name: String): Boolean = extOf(name) in ARC_ALL

fun opensAsArchive(name: String): Boolean = extOf(name) in ARC_TAP

/**
 * Архив zip как виртуальная файловая система (только чтение).
 * Имена в кодировке UTF-8; если архив так не читается, пробуем кириллическую DOS-кодировку (IBM866).
 * Записи с «..» в пути пропускаются (защита от zip-slip).
 */
class ZipFs(val file: File, override val title: String, private val deleteOnClose: Boolean) : Fs {
    override val key: String = "zip:" + file.path

    private class Node(val name: String, val path: String, val dir: Boolean) {
        var size = -1L
        var mtime = 0L
    }

    private val zf: ZipFile = openZip(file)
    private val children = HashMap<String, LinkedHashMap<String, Node>>()
    private val files = HashMap<String, ZipEntry>()

    init {
        val en = zf.entries()
        while (en.hasMoreElements()) {
            val e = en.nextElement()
            val parts = e.name.split('/').filter { it.isNotEmpty() }
            if (parts.isEmpty() || parts.any { it == ".." || it == "." }) continue
            for (i in parts.indices) {
                val parent = if (i == 0) "/" else "/" + parts.subList(0, i).joinToString("/")
                val path = "/" + parts.subList(0, i + 1).joinToString("/")
                val last = i == parts.size - 1
                val dir = !last || e.isDirectory
                val node = children.getOrPut(parent) { LinkedHashMap() }
                    .getOrPut(parts[i]) { Node(parts[i], path, dir) }
                if (last) {
                    node.mtime = e.time
                    if (!dir) {
                        node.size = e.size
                        files[path] = e
                    }
                }
            }
        }
    }

    private fun norm(p: String): String {
        val t = p.trimEnd('/')
        return if (t.isEmpty()) "/" else t
    }

    override fun start(): String = "/"

    override fun list(path: String): List<Entry> =
        children[norm(path)]?.values?.map { Entry(it.name, it.path, it.dir, if (it.dir) -1 else it.size, it.mtime) }
            ?: emptyList()

    override fun input(path: String): InputStream {
        val e = files[norm(path)] ?: throw FileNotFoundException(path)
        return zf.getInputStream(e)
    }

    private fun ro(): Nothing = throw IOException("ARCHIVE IS READ-ONLY")

    override fun mkdir(path: String): Unit = ro()
    override fun remove(path: String, dir: Boolean): Unit = ro()
    override fun rename(from: String, to: String): Unit = ro()
    override fun output(path: String, size: Long): OutputStream = ro()
    override fun space(path: String): Space? = null
    override fun dup(): Fs = this

    override fun close() {
        try { zf.close() } catch (e: Exception) { }
        if (deleteOnClose) {
            file.delete()
            file.parentFile?.delete()
        }
    }

    companion object {
        private fun openZip(f: File): ZipFile {
            var last: Exception? = null
            for (cs in listOf(Charsets.UTF_8, Charset.forName("IBM866"))) {
                try {
                    return ZipFile(f, cs)
                } catch (x: Exception) {
                    last = x
                }
            }
            throw IOException(last?.message ?: "NOT A ZIP ARCHIVE")
        }
    }
}

/** Создание zip из выбранных файлов и папок (рекурсивно, с сохранением структуры). */
object Pack {
    fun zip(src: Fs, items: List<Entry>, dst: Fs, destPath: String, pg: Progress) {
        try {
            ZipOutputStream(dst.output(destPath, -1)).use { z ->
                z.setLevel(Deflater.DEFAULT_COMPRESSION)
                for (e in items) add(src, e, e.name, z, pg)
            }
        } catch (x: Throwable) {
            // недописанный архив не оставляем
            try { dst.remove(destPath, false) } catch (y: Exception) { }
            throw x
        }
    }

    private fun add(src: Fs, e: Entry, rel: String, z: ZipOutputStream, pg: Progress) {
        if (pg.cancel) throw Cancelled()
        pg.line = e.name
        if (e.dir) {
            z.putNextEntry(ZipEntry("$rel/").apply { if (e.mtime > 0) time = e.mtime })
            z.closeEntry()
            for (c in src.list(e.path)) add(src, c, "$rel/${c.name}", z, pg)
        } else {
            z.putNextEntry(ZipEntry(rel).apply { if (e.mtime > 0) time = e.mtime })
            src.input(e.path).use { i -> Ops.pump(i, z, pg) }
            z.closeEntry()
            pg.files++
        }
    }
}
