package com.shockfm.files

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** size = -1 для папок */
/** info — необязательная подпись для строки списка (например, «123 FILES  4.5 GB» у папки категории) */
data class Entry(
    val name: String,
    val path: String,
    val dir: Boolean,
    val size: Long,
    val mtime: Long,
    val info: String = ""
)

data class Space(val total: Long, val free: Long)

enum class Proto(val label: String, val port: Int) {
    SMB("SMB", 445),
    FTP("FTP", 21),
    SFTP("SFTP", 22),
    DAV("DAV", 80)
}

/** path: для SMB — имя шары, для остальных — стартовая папка */
data class Profile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val proto: Proto,
    val host: String,
    val port: Int,
    val user: String = "",
    val pass: String = "",
    val path: String = "",
    val tls: Boolean = false
)

object Store {
    private val sp get() = ShockApp.ctx.getSharedPreferences("shock", 0)

    fun load(): List<Profile> {
        val a = try { JSONArray(sp.getString("profiles", "[]")) } catch (e: Exception) { JSONArray() }
        val out = ArrayList<Profile>()
        for (i in 0 until a.length()) {
            try {
                val o = a.getJSONObject(i)
                out.add(
                    Profile(
                        o.getString("id"), o.getString("name"), Proto.valueOf(o.getString("proto")),
                        o.getString("host"), o.getInt("port"), o.optString("user"), o.optString("pass"),
                        o.optString("path"), o.optBoolean("tls")
                    )
                )
            } catch (e: Exception) { /* битая запись — пропуск */ }
        }
        return out
    }

    private fun save(list: List<Profile>) {
        val a = JSONArray()
        for (p in list) {
            a.put(
                JSONObject().put("id", p.id).put("name", p.name).put("proto", p.proto.name)
                    .put("host", p.host).put("port", p.port).put("user", p.user).put("pass", p.pass)
                    .put("path", p.path).put("tls", p.tls)
            )
        }
        sp.edit().putString("profiles", a.toString()).apply()
    }

    fun put(p: Profile) {
        val l = load().toMutableList()
        val i = l.indexOfFirst { it.id == p.id }
        if (i >= 0) l[i] = p else l.add(p)
        save(l)
    }

    fun remove(id: String) = save(load().filter { it.id != id })
}

/** Настройки приложения (экран CFG). */
object Prefs {
    private val sp get() = ShockApp.ctx.getSharedPreferences("shock", 0)

    /** миниатюры изображений в списке (только локальные накопители) */
    var thumbs: Boolean
        get() = sp.getBoolean("thumbs", true)
        set(v) { sp.edit().putBoolean("thumbs", v).apply() }

    /** false: файл открывается приложением по умолчанию; true: каждый раз выбор «Открыть с помощью» */
    var askOpen: Boolean
        get() = sp.getBoolean("askOpen", false)
        set(v) { sp.edit().putBoolean("askOpen", v).apply() }

    /** встроенный аудиоплеер; выключен — аудио открывается внешним приложением */
    var player: Boolean
        get() = sp.getBoolean("player", true)
        set(v) { sp.edit().putBoolean("player", v).apply() }

    /** встроенный видеоплеер; выключен — видео открывается внешним приложением */
    var video: Boolean
        get() = sp.getBoolean("video", true)
        set(v) { sp.edit().putBoolean("video", v).apply() }

    /** анимация GIF / WebP в просмотрщике */
    var anim: Boolean
        get() = sp.getBoolean("anim", true)
        set(v) { sp.edit().putBoolean("anim", v).apply() }
}

// ---------- утилиты ----------

fun fmtSize(b: Long): String {
    if (b < 0) return "--"
    val u = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = b.toDouble()
    var i = 0
    while (v >= 1024 && i < u.size - 1) { v /= 1024; i++ }
    return if (i == 0) "$b B" else String.format(Locale.US, "%.1f %s", v, u[i])
}

fun fmtDate(ms: Long): String =
    if (ms <= 0) "" else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))

fun join(a: String, b: String): String = if (a.endsWith("/")) a + b else "$a/$b"

fun parentOf(p: String): String {
    val t = p.trimEnd('/')
    val i = t.lastIndexOf('/')
    return if (i <= 0) "/" else t.substring(0, i)
}

fun nameOf(p: String): String = p.trimEnd('/').substringAfterLast('/')
