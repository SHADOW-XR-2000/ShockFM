package com.shockfm.files

import java.io.IOException
import java.io.InputStream
import java.util.GregorianCalendar
import java.util.TimeZone

/** Источник секторов по 2048 байт (диск в приводе или файл-образ). */
interface Sectors {
    /** count секторов, начиная с lba */
    fun read(lba: Long, count: Int): ByteArray
}

class IsoNode(val name: String, val dir: Boolean, val lba: Long, val size: Long, val mtime: Long)

/**
 * Читатель ISO 9660 с расширениями Joliet (длинные имена в Unicode) и Rock Ridge (имена NM).
 * Только чтение. Диски, где есть лишь UDF (например, Blu-ray), не поддерживаются.
 */
class IsoVolume(private val src: Sectors) {
    companion object {
        const val SECTOR = 2048
        private const val CHUNK = 32 // секторов за одно чтение файла
        private const val MAX_DIR = 16 * 1024 * 1024
    }

    var label: String = ""
        private set
    private var joliet = false
    private var rootLba = 0L
    private var rootSize = 0L
    private val cache = object : LinkedHashMap<String, List<IsoNode>>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, List<IsoNode>>?): Boolean = size > 64
    }

    init {
        var pLba = -1L
        var pSize = 0L
        var jLba = -1L
        var jSize = 0L
        var lab = ""
        var jlab = ""
        var lba = 16L
        while (lba < 16 + 40) {
            val s = src.read(lba, 1)
            if (s.size < SECTOR) throw IOException("DISC TOO SMALL")
            val ok = s[1] == 'C'.code.toByte() && s[2] == 'D'.code.toByte() && s[3] == '0'.code.toByte() &&
                s[4] == '0'.code.toByte() && s[5] == '1'.code.toByte()
            if (!ok) break
            val t = s[0].toInt() and 0xFF
            if (t == 255) break
            if (t == 1 && pLba < 0) {
                pLba = le32(s, 156 + 2)
                pSize = le32(s, 156 + 10)
                lab = ascii(s, 40, 32).trim()
            } else if (t == 2) {
                // Joliet: escape-последовательности %/@, %/C или %/E
                val e0 = s[88].toInt().toChar()
                val e1 = s[89].toInt().toChar()
                val e2 = s[90].toInt().toChar()
                if (e0 == '%' && e1 == '/' && (e2 == '@' || e2 == 'C' || e2 == 'E')) {
                    jLba = le32(s, 156 + 2)
                    jSize = le32(s, 156 + 10)
                    jlab = String(s, 40, 32, Charsets.UTF_16BE).trim()
                }
            }
            lba++
        }
        if (jLba >= 0) {
            joliet = true
            rootLba = jLba
            rootSize = jSize
            label = jlab.ifEmpty { lab }
        } else if (pLba >= 0) {
            rootLba = pLba
            rootSize = pSize
            label = lab
        } else {
            throw IOException("NO ISO9660 FILESYSTEM ON THIS DISC")
        }
    }

    private fun le32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun ascii(b: ByteArray, o: Int, n: Int): String = String(b, o, n, Charsets.ISO_8859_1)

    private fun time(b: ByteArray, o: Int): Long {
        val y = (b[o].toInt() and 0xFF) + 1900
        val mo = b[o + 1].toInt() and 0xFF
        val d = b[o + 2].toInt() and 0xFF
        if (mo < 1 || mo > 12 || d < 1) return 0L
        val c = GregorianCalendar(TimeZone.getTimeZone("UTC"))
        c.clear()
        c.set(y, mo - 1, d, b[o + 3].toInt() and 0xFF, b[o + 4].toInt() and 0xFF, b[o + 5].toInt() and 0xFF)
        val tz = b[o + 6].toInt() // в четвертях часа от UTC, со знаком
        return c.timeInMillis - tz * 15L * 60_000L
    }

    private fun readDir(lba: Long, size: Long): List<IsoNode> {
        val sz = Math.min(size, MAX_DIR.toLong()).toInt()
        val sectors = (sz + SECTOR - 1) / SECTOR
        val data = src.read(lba, Math.max(sectors, 1))
        val out = ArrayList<IsoNode>()
        var pos = 0
        val end = Math.min(data.size, Math.max(sz, 1))
        while (pos < end) {
            val len = data[pos].toInt() and 0xFF
            if (len == 0) {
                pos = (pos / SECTOR + 1) * SECTOR
                continue
            }
            if (pos + len > data.size || len < 34) break
            val nameLen = data[pos + 32].toInt() and 0xFF
            val flags = data[pos + 25].toInt() and 0xFF
            val skip = nameLen == 1 && (data[pos + 33].toInt() == 0 || data[pos + 33].toInt() == 1)
            if (!skip && 33 + nameLen <= len) {
                var name = if (joliet) {
                    String(data, pos + 33, nameLen and 0xFE, Charsets.UTF_16BE)
                } else {
                    ascii(data, pos + 33, nameLen)
                }
                name = name.substringBefore(';')
                if (!joliet) {
                    if (name.endsWith(".")) name = name.dropLast(1)
                    rockName(data, pos, len, nameLen)?.let { name = it }
                }
                if (name.isNotEmpty()) {
                    out.add(
                        IsoNode(
                            name, (flags and 2) != 0, le32(data, pos + 2),
                            le32(data, pos + 10), time(data, pos + 18)
                        )
                    )
                }
            }
            pos += len
        }
        return out
    }

    /** Имя из записи Rock Ridge (NM) в области системных данных, если есть. */
    private fun rockName(d: ByteArray, pos: Int, len: Int, nameLen: Int): String? {
        var su = pos + 33 + nameLen + (if (nameLen % 2 == 0) 1 else 0)
        val end = pos + len
        val sb = StringBuilder()
        var found = false
        while (su + 4 <= end) {
            val l = d[su + 2].toInt() and 0xFF
            if (l < 4 || su + l > end) break
            if (d[su] == 'N'.code.toByte() && d[su + 1] == 'M'.code.toByte() && l > 5) {
                val fl = d[su + 4].toInt()
                if ((fl and 0x02) == 0 && (fl and 0x04) == 0) { // не «.» и не «..»
                    sb.append(String(d, su + 5, l - 5, Charsets.UTF_8))
                    found = true
                }
            }
            su += l
        }
        return if (found && sb.isNotEmpty()) sb.toString() else null
    }

    @Synchronized
    private fun dirNodes(path: String, node: IsoNode?): List<IsoNode> {
        cache[path]?.let { return it }
        val l = if (node == null) readDir(rootLba, rootSize) else readDir(node.lba, node.size)
        cache[path] = l
        return l
    }

    private fun norm(path: String): String {
        val t = path.trim('/')
        return if (t.isEmpty()) "/" else "/$t"
    }

    /** Узел по пути; null для корня. */
    private fun find(path: String): IsoNode? {
        val p = norm(path)
        if (p == "/") return null
        var cur: IsoNode? = null
        var acc = ""
        for (seg in p.trim('/').split('/')) {
            val l = dirNodes(if (acc.isEmpty()) "/" else acc, cur)
            val n = l.firstOrNull { it.name == seg } ?: l.firstOrNull { it.name.equals(seg, true) }
                ?: throw IOException("NOT FOUND: $p")
            acc += "/$seg"
            cur = n
        }
        return cur
    }

    fun list(path: String): List<IsoNode> {
        val p = norm(path)
        val n = find(p)
        if (n != null && !n.dir) throw IOException("NOT A FOLDER")
        return dirNodes(p, n)
    }

    fun open(path: String): InputStream {
        val n = find(path) ?: throw IOException("NOT A FILE")
        if (n.dir) throw IOException("NOT A FILE")
        return FileStream(n.lba, n.size)
    }

    private inner class FileStream(private val lba: Long, private val size: Long) : InputStream() {
        private var pos = 0L
        private var buf = ByteArray(0)
        private var bufStart = 0L

        private fun fill() {
            val idx = pos / SECTOR
            val left = (size - idx * SECTOR + SECTOR - 1) / SECTOR
            val n = Math.min(CHUNK.toLong(), left).toInt()
            buf = src.read(lba + idx, n)
            bufStart = idx * SECTOR
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val r = read(one, 0, 1)
            return if (r <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= size) return -1
            if (pos < bufStart || pos >= bufStart + buf.size) fill()
            val inBuf = (pos - bufStart).toInt()
            val n = Math.min(Math.min(len.toLong(), (buf.size - inBuf).toLong()), size - pos).toInt()
            if (n <= 0) throw IOException("READ ERROR")
            System.arraycopy(buf, inBuf, b, off, n)
            pos += n
            return n
        }

        override fun skip(n: Long): Long {
            val k = Math.max(0L, Math.min(n, size - pos))
            pos += k
            return k
        }

        override fun available(): Int = Math.min(size - pos, Int.MAX_VALUE.toLong()).toInt()
    }
}
