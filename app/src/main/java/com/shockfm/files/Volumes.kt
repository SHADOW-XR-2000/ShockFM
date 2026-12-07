package com.shockfm.files

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File

/** kind: INT / SD / USB / EXT */
data class Vol(val label: String, val path: String, val kind: String)

data class UsbDev(val name: String, val id: String, val optical: Boolean, val device: android.hardware.usb.UsbDevice)

object Volumes {

    fun list(ctx: Context): List<Vol> {
        val out = ArrayList<Vol>()
        out.add(Vol("INTERNAL", Environment.getExternalStorageDirectory().path, "INT"))

        val sm = ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        for (v in sm.storageVolumes) {
            if (v.isPrimary) continue
            val st = v.state
            if (st != Environment.MEDIA_MOUNTED && st != Environment.MEDIA_MOUNTED_READ_ONLY) continue
            val dir = volPath(v) ?: continue
            if (out.any { it.path == dir }) continue
            val desc = v.getDescription(ctx) ?: ""
            val kind = when {
                desc.contains("usb", true) -> "USB"
                desc.contains("sd", true) -> "SD"
                else -> "EXT"
            }
            out.add(Vol(if (desc.isBlank()) File(dir).name.uppercase() else desc.uppercase(), dir, kind))
        }

        // запасной путь: корни томов из app-specific каталогов
        for (d in ctx.getExternalFilesDirs(null)) {
            val s = d?.path ?: continue
            val i = s.indexOf("/Android/data")
            if (i <= 0) continue
            val r = s.substring(0, i)
            if (out.none { it.path == r }) out.add(Vol(File(r).name.uppercase(), r, "EXT"))
        }
        return out
    }

    private fun volPath(v: StorageVolume): String? {
        if (Build.VERSION.SDK_INT >= 30) return v.directory?.path
        return try {
            StorageVolume::class.java.getMethod("getPath").invoke(v) as? String
        } catch (e: Exception) {
            null
        }
    }

    private val opticalName = Regex(
        "dvd|cd[-_ ]?rom|cd[-_ ]?rw|\\bcd\\b|blu|bd[-_ ]?(rom|re|rw)|sdrw|drw|optical",
        RegexOption.IGNORE_CASE
    )

    /** USB-накопители, подключённые по OTG (независимо от того, смонтировала ли их система). */
    fun usb(ctx: Context): List<UsbDev> {
        val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val out = ArrayList<UsbDev>()
        for (d in um.deviceList.values) {
            var storage = false
            var optical = false
            for (i in 0 until d.interfaceCount) {
                val f = d.getInterface(i)
                if (f.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE) {
                    storage = true
                    if (f.interfaceSubclass == 2 || f.interfaceSubclass == 5) optical = true
                }
            }
            if (!storage) continue
            val name = d.productName ?: d.deviceName
            if (opticalName.containsMatchIn(name)) optical = true
            out.add(UsbDev(name, String.format("%04X:%04X", d.vendorId, d.productId), optical, d))
        }
        return out
    }
}
