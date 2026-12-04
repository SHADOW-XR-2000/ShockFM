package com.shockfm.files

import android.os.StatFs
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

/**
 * Единый интерфейс файловой системы. Пути — через '/'.
 * Все вызовы блокирующие: выполнять только вне UI-потока.
 */
interface Fs {
    val title: String
    val key: String
    val local: Boolean get() = false

    fun start(): String
    fun list(path: String): List<Entry>
    fun mkdir(path: String)
    /** удалить один файл или ПУСТУЮ папку */
    fun remove(path: String, dir: Boolean)
    fun rename(from: String, to: String)
    fun input(path: String): InputStream
    /** size = -1, если размер заранее неизвестен */
    fun output(path: String, size: Long): OutputStream
    fun space(path: String): Space?
    /** независимое соединение (для копирования внутри одного сервера) */
    fun dup(): Fs
    fun close()
}

fun openFs(p: Profile): Fs = when (p.proto) {
    Proto.SFTP -> SftpFs(p)
    Proto.FTP -> FtpFs(p)
    Proto.SMB -> SmbFs(p)
    Proto.DAV -> DavFs(p)
}

class LocalFs(override val title: String, private val root: String) : Fs {
    override val key = "local"
    override val local = true

    override fun start() = root

    override fun list(path: String): List<Entry> {
        val arr = File(path).listFiles() ?: throw IOException("ACCESS DENIED")
        return arr.filter { it.name != Trash.DIR }.map {
            // симлинки показываем как файлы, чтобы рекурсивное удаление не ушло по ссылке
            val link = try { Files.isSymbolicLink(it.toPath()) } catch (e: Exception) { false }
            val dir = !link && it.isDirectory
            Entry(it.name, it.path, dir, if (dir) -1 else it.length(), it.lastModified())
        }
    }

    override fun mkdir(path: String) {
        val f = File(path)
        if (!f.isDirectory && !f.mkdirs()) throw IOException("MKDIR FAILED")
    }

    override fun remove(path: String, dir: Boolean) {
        if (!File(path).delete()) throw IOException("DELETE FAILED: ${nameOf(path)}")
    }

    override fun rename(from: String, to: String) {
        if (!File(from).renameTo(File(to))) throw IOException("RENAME FAILED")
    }

    override fun input(path: String): InputStream = FileInputStream(path)

    override fun output(path: String, size: Long): OutputStream {
        File(path).parentFile?.mkdirs()
        return FileOutputStream(path)
    }

    override fun space(path: String): Space? = try {
        val s = StatFs(path)
        Space(s.blockCountLong * s.blockSizeLong, s.availableBytes)
    } catch (e: Exception) {
        null
    }

    override fun dup(): Fs = this
    override fun close() {}
}

/**
 * Основа сетевых реализаций: ленивое подключение и один повтор,
 * если соединение умерло (ping() == false).
 */
abstract class Remote(val p: Profile) : Fs {
    override val title: String get() = p.name
    override val key: String get() = p.id

    private var up = false

    protected abstract fun connect()
    protected abstract fun disconnect()
    protected abstract fun ping(): Boolean

    @Synchronized
    protected fun ensure() {
        if (!up) {
            connect()
            up = true
        }
    }

    @Synchronized
    protected fun <T> io(block: () -> T): T {
        ensure()
        try {
            return block()
        } catch (e: Exception) {
            val alive = try { ping() } catch (x: Exception) { false }
            if (alive) throw e
            try { disconnect() } catch (x: Exception) { }
            up = false
            ensure()
            return block()
        }
    }

    override fun dup(): Fs = openFs(p)

    override fun close() {
        try { disconnect() } catch (e: Exception) { }
        up = false
    }
}
