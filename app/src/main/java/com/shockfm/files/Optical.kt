package com.shockfm.files

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Ошибка SCSI: ключ и дополнительный код (ASC/ASCQ) из ответа REQUEST SENSE. */
class ScsiError(val key: Int, val asc: Int, val ascq: Int) :
    IOException(String.format("DRIVE ERROR %X/%02X/%02X", key, asc, ascq))

/**
 * Прямое чтение диска из USB-привода без участия ядра: транспорт Bulk-Only (CBW/CSW) и команды SCSI/MMC.
 * Работает на уровне секторов по 2048 байт. Все вызовы блокирующие.
 */
class OpticalDrive(private val dev: UsbDevice) : Sectors {
    private var conn: UsbDeviceConnection? = null
    private var intf: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var tag = 1

    var vendor = ""
        private set
    var product = ""
        private set

    @Synchronized
    fun open() {
        val um = ShockApp.ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!um.hasPermission(dev)) throw IOException("NO USB PERMISSION")

        // интерфейс Mass Storage, лучше всего SCSI + Bulk-Only
        var pick: UsbInterface? = null
        for (i in 0 until dev.interfaceCount) {
            val f = dev.getInterface(i)
            if (f.interfaceClass != UsbConstants.USB_CLASS_MASS_STORAGE) continue
            if (pick == null || (f.interfaceSubclass == 6 && f.interfaceProtocol == 0x50)) pick = f
        }
        val f = pick ?: throw IOException("NOT A MASS-STORAGE DEVICE")
        var ein: UsbEndpoint? = null
        var eout: UsbEndpoint? = null
        for (k in 0 until f.endpointCount) {
            val e = f.getEndpoint(k)
            if (e.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (e.direction == UsbConstants.USB_DIR_IN) ein = e else eout = e
        }
        if (ein == null || eout == null) throw IOException("USB ENDPOINTS NOT FOUND")

        val c = um.openDevice(dev) ?: throw IOException("CANNOT OPEN USB DEVICE")
        if (!c.claimInterface(f, true)) {
            c.close()
            throw IOException("USB DEVICE IS BUSY")
        }
        conn = c
        intf = f
        epIn = ein
        epOut = eout
        try {
            reset()
            val inq = cmd(byteArrayOf(0x12, 0, 0, 0, 36, 0), 36)
            if (inq.size >= 32) {
                vendor = String(inq, 8, 8, Charsets.ISO_8859_1).trim()
                product = String(inq, 16, 16, Charsets.ISO_8859_1).trim()
            }
            waitReady()
            val cap = cmd(byteArrayOf(0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0), 8)
            if (cap.size < 8) throw IOException("CANNOT READ DISC SIZE")
            val block = be32(cap, 4)
            if (block != 2048L) throw IOException("NOT A DATA DISC (SECTOR SIZE $block)")
        } catch (x: Throwable) {
            close()
            throw x
        }
    }

    @Synchronized
    fun close() {
        try { conn?.releaseInterface(intf) } catch (e: Exception) { }
        try { conn?.close() } catch (e: Exception) { }
        conn = null
    }

    private fun be32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun clearHalt(ep: UsbEndpoint?) {
        val e = ep ?: return
        try { conn?.controlTransfer(0x02, 0x01, 0, e.address, null, 0, 2000) } catch (x: Exception) { }
    }

    /** Bulk-Only Mass Storage Reset и снятие остановки с обеих конечных точек. */
    private fun reset() {
        try { conn?.controlTransfer(0x21, 0xFF, 0, intf?.id ?: 0, null, 0, 2000) } catch (x: Exception) { }
        clearHalt(epIn)
        clearHalt(epOut)
    }

    private class Raw(val data: ByteArray, val status: Int)

    /** Одна команда: CBW, данные в сторону хоста (inLen байт), CSW. */
    private fun exec(cdb: ByteArray, inLen: Int, timeout: Int): Raw {
        val c = conn ?: throw IOException("DRIVE IS NOT OPEN")
        val cbw = ByteArray(31)
        cbw[0] = 0x55; cbw[1] = 0x53; cbw[2] = 0x42; cbw[3] = 0x43 // "USBC"
        val t = tag++
        for (i in 0..3) cbw[4 + i] = (t shr (8 * i)).toByte()
        for (i in 0..3) cbw[8 + i] = (inLen shr (8 * i)).toByte()
        cbw[12] = if (inLen > 0) 0x80.toByte() else 0
        cbw[13] = 0
        cbw[14] = cdb.size.toByte()
        System.arraycopy(cdb, 0, cbw, 15, cdb.size)
        if (c.bulkTransfer(epOut, cbw, 31, timeout) != 31) {
            reset()
            throw IOException("USB WRITE FAILED")
        }

        val data = ByteArray(inLen)
        var got = 0
        var stalled = false
        while (got < inLen) {
            val n = Math.min(16384, inLen - got)
            val r = c.bulkTransfer(epIn, data, got, n, timeout)
            if (r < 0) {
                stalled = true
                break
            }
            if (r == 0) break
            got += r
            if (r < n) break
        }
        if (stalled) clearHalt(epIn)

        val csw = ByteArray(13)
        var r = c.bulkTransfer(epIn, csw, 13, timeout)
        if (r != 13) {
            clearHalt(epIn)
            r = c.bulkTransfer(epIn, csw, 13, timeout)
        }
        if (r != 13 || csw[0] != 0x55.toByte() || csw[1] != 0x53.toByte() || csw[2] != 0x42.toByte() || csw[3] != 0x53.toByte()) {
            reset()
            throw IOException("USB TRANSFER FAILED (DISC UNREADABLE OR DRIVE UNPLUGGED)")
        }
        val status = csw[12].toInt() and 0xFF
        if (status == 2) {
            reset()
            throw IOException("USB PROTOCOL ERROR")
        }
        return Raw(if (got == inLen) data else data.copyOf(got), status)
    }

    private fun sense(): ScsiError {
        return try {
            val r = exec(byteArrayOf(0x03, 0, 0, 0, 18, 0), 18, 5000)
            if (r.data.size >= 14) {
                ScsiError(r.data[2].toInt() and 0x0F, r.data[12].toInt() and 0xFF, r.data[13].toInt() and 0xFF)
            } else {
                ScsiError(0, 0, 0)
            }
        } catch (x: IOException) {
            ScsiError(0, 0, 0)
        }
    }

    private fun cmd(cdb: ByteArray, inLen: Int, timeout: Int = 8000): ByteArray {
        val r = exec(cdb, inLen, timeout)
        if (r.status != 0) throw sense()
        return r.data
    }

    /** Ждёт, пока привод раскрутит диск (до примерно 25 секунд). */
    private fun waitReady() {
        var last: IOException? = null
        var noMedia = 0
        for (i in 0 until 50) {
            try {
                cmd(byteArrayOf(0, 0, 0, 0, 0, 0), 0)
                return
            } catch (e: ScsiError) {
                last = e
                if (e.key == 2 && e.asc == 0x3A) {
                    noMedia++
                    if (noMedia >= 4) throw IOException("NO DISC IN THE DRIVE")
                } else {
                    noMedia = 0
                }
                if (e.key == 2 && e.asc == 0x04 && e.ascq == 0x02) {
                    try { exec(byteArrayOf(0x1B, 0, 0, 0, 1, 0), 0, 30000) } catch (x: IOException) { }
                }
                if (e.key != 6) Thread.sleep(500)
            }
        }
        throw last ?: IOException("DRIVE IS NOT READY")
    }

    /** Читает count секторов, начиная с lba (порциями по 32 сектора). Повторяет при временных ошибках. */
    @Synchronized
    override fun read(lba: Long, count: Int): ByteArray {
        val out = ByteArray(count * 2048)
        var done = 0
        while (done < count) {
            val n = Math.min(32, count - done)
            val at = lba + done
            val cdb = byteArrayOf(
                0x28, 0,
                (at shr 24).toByte(), (at shr 16).toByte(), (at shr 8).toByte(), at.toByte(),
                0, (n shr 8).toByte(), n.toByte(), 0
            )
            var attempt = 0
            while (true) {
                try {
                    val d = cmd(cdb, n * 2048, 15000)
                    if (d.size < n * 2048) throw IOException("SHORT READ AT SECTOR $at")
                    System.arraycopy(d, 0, out, done * 2048, n * 2048)
                    break
                } catch (e: ScsiError) {
                    attempt++
                    val transient = e.key == 6 || (e.key == 2 && e.asc == 0x04)
                    if (attempt >= 3 || !(transient || e.key == 3 || e.key == 4)) throw e
                    Thread.sleep(300)
                }
            }
            done += n
        }
        return out
    }
}

/** Диск в USB-приводе как файловая система (только чтение). Файлы с диска копируются или открываются через кэш. */
class OpticalFs(private val dev: UsbDevice, override val title: String) : Fs {
    private var drive: OpticalDrive? = null
    private var vol: IsoVolume? = null

    override val key: String get() = "optical:${dev.deviceName}"

    private fun ro(): Nothing = throw IOException("DISC IS READ-ONLY")

    @Synchronized
    private fun v(): IsoVolume {
        vol?.let { return it }
        val d = OpticalDrive(dev)
        d.open()
        try {
            val iv = IsoVolume(d)
            drive = d
            vol = iv
            return iv
        } catch (x: Throwable) {
            d.close()
            throw x
        }
    }

    override fun start(): String {
        v()
        return "/"
    }

    private fun norm(path: String): String {
        val t = path.trim('/')
        return if (t.isEmpty()) "/" else "/$t"
    }

    override fun list(path: String): List<Entry> {
        val p = norm(path)
        return v().list(p).map { Entry(it.name, join(p, it.name), it.dir, if (it.dir) -1 else it.size, it.mtime) }
    }

    override fun input(path: String): InputStream = v().open(norm(path))

    override fun mkdir(path: String): Unit = ro()
    override fun remove(path: String, dir: Boolean): Unit = ro()
    override fun rename(from: String, to: String): Unit = ro()
    override fun output(path: String, size: Long): OutputStream = ro()

    override fun space(path: String): Space? = null

    override fun dup(): Fs = this

    @Synchronized
    override fun close() {
        drive?.close()
        drive = null
        vol = null
    }
}

/** Запрос разрешения на доступ к USB-устройству. */
object UsbAccess {
    const val ACTION = "com.shockfm.files.USB_PERMISSION"
    @Volatile var waiter: ((Boolean) -> Unit)? = null

    fun request(ctx: Context, dev: UsbDevice, done: (Boolean) -> Unit) {
        val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        if (um.hasPermission(dev)) {
            done(true)
            return
        }
        waiter = done
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, UsbPermReceiver::class.java).setAction(ACTION), flags
        )
        um.requestPermission(dev, pi)
    }
}

class UsbPermReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (i.action != UsbAccess.ACTION) return
        val ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
        val w = UsbAccess.waiter
        UsbAccess.waiter = null
        w?.invoke(ok)
    }
}
