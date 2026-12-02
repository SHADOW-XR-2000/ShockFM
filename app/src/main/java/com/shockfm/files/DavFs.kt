package com.shockfm.files

import android.net.Uri
import android.util.Xml
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * WebDAV. Пути — абсолютные пути на сервере (например /remote.php/dav/files/user/).
 * Авторизация Basic (preemptive). Digest не поддерживается.
 */
class DavFs(p: Profile) : Remote(p) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
    private val auth: String? = if (p.user.isNotBlank()) Credentials.basic(p.user, p.pass) else null
    private val base = (if (p.tls) "https" else "http") + "://" + p.host + ":" + p.port

    override fun connect() {}
    override fun disconnect() {}
    override fun ping(): Boolean = true

    private fun abs(path: String) = if (path.startsWith("/")) path else "/$path"
    private fun url(path: String) = base + abs(path).split('/').joinToString("/") { Uri.encode(it) }

    override fun start(): String = abs(p.path.ifBlank { "/" })

    private fun call(method: String, path: String, body: String? = null, headers: Map<String, String> = emptyMap()): Response {
        val b = Request.Builder().url(url(path))
        auth?.let { b.header("Authorization", it) }
        for ((k, v) in headers) b.header(k, v)
        val rb = body?.toRequestBody("application/xml; charset=utf-8".toMediaType())
        b.method(method, rb)
        val r = http.newCall(b.build()).execute()
        if (r.code == 401) {
            r.close()
            throw IOException("AUTH FAILED (401)")
        }
        return r
    }

    private fun check(r: Response) {
        r.use { if (it.code !in 200..299) throw IOException("HTTP ${it.code}") }
    }

    override fun list(path: String): List<Entry> {
        val r = call("PROPFIND", path, PROP_LIST, mapOf("Depth" to "1"))
        try {
            if (r.code != 207) throw IOException("HTTP ${r.code}")
            return parseList(r.body!!.byteStream(), path)
        } finally {
            r.close()
        }
    }

    private fun parseList(ins: InputStream, path: String): List<Entry> {
        val x = Xml.newPullParser()
        x.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        x.setInput(ins, null)
        val self = path.trimEnd('/')
        val out = ArrayList<Entry>()
        var href = ""
        var dir = false
        var size = -1L
        var mt = 0L
        var ev = x.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (x.name) {
                    "response" -> { href = ""; dir = false; size = -1L; mt = 0L }
                    "href" -> href = x.nextText()
                    "collection" -> dir = true
                    "getcontentlength" -> size = x.nextText().trim().toLongOrNull() ?: -1L
                    "getlastmodified" -> mt = httpDate(x.nextText())
                }
            } else if (ev == XmlPullParser.END_TAG && x.name == "response") {
                val raw = try {
                    if (href.startsWith("http")) URI(href).rawPath else href
                } catch (e: Exception) { href }
                val dec = Uri.decode(raw).trimEnd('/')
                if (dec.isNotEmpty() && dec != self) {
                    out.add(Entry(nameOf(dec), dec, dir, if (dir) -1 else size, mt))
                }
            }
            ev = x.next()
        }
        return out
    }

    private fun httpDate(s: String): Long = try {
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(s.trim())?.time ?: 0L
    } catch (e: Exception) {
        0L
    }

    override fun mkdir(path: String) = check(call("MKCOL", path))

    override fun remove(path: String, dir: Boolean) = check(call("DELETE", path))

    override fun rename(from: String, to: String) =
        check(call("MOVE", from, null, mapOf("Destination" to url(to), "Overwrite" to "F")))

    override fun input(path: String): InputStream {
        val c = URL(url(path)).openConnection() as HttpURLConnection
        auth?.let { c.setRequestProperty("Authorization", it) }
        c.connectTimeout = 10000
        c.readTimeout = 60000
        val code = c.responseCode
        if (code !in 200..299) {
            c.disconnect()
            throw IOException("HTTP $code")
        }
        return c.inputStream
    }

    override fun output(path: String, size: Long): OutputStream {
        val c = URL(url(path)).openConnection() as HttpURLConnection
        c.requestMethod = "PUT"
        c.doOutput = true
        auth?.let { c.setRequestProperty("Authorization", it) }
        c.connectTimeout = 10000
        c.readTimeout = 60000
        if (size >= 0) c.setFixedLengthStreamingMode(size) else c.setChunkedStreamingMode(64 * 1024)
        return object : FilterOutputStream(c.outputStream) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
            }

            override fun close() {
                super.close()
                val code = c.responseCode
                c.disconnect()
                if (code !in 200..299) throw IOException("HTTP $code")
            }
        }
    }

    /** Квота по RFC 4331; многие серверы (Nextcloud, Synology) её отдают. */
    override fun space(path: String): Space? {
        return try {
            call("PROPFIND", path, PROP_QUOTA, mapOf("Depth" to "0")).use { r ->
                if (r.code != 207) return@use null
                val x = Xml.newPullParser()
                x.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                x.setInput(r.body!!.byteStream(), null)
                var avail = -1L
                var used = 0L
                var ev = x.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG) {
                        when (x.name) {
                            "quota-available-bytes" -> avail = x.nextText().trim().toLongOrNull() ?: -1L
                            "quota-used-bytes" -> used = x.nextText().trim().toLongOrNull() ?: 0L
                        }
                    }
                    ev = x.next()
                }
                if (avail < 0) null else Space(used + avail, avail)
            }
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        private const val PROP_LIST =
            "<?xml version=\"1.0\"?><d:propfind xmlns:d=\"DAV:\"><d:prop>" +
                "<d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"
        private const val PROP_QUOTA =
            "<?xml version=\"1.0\"?><d:propfind xmlns:d=\"DAV:\"><d:prop>" +
                "<d:quota-available-bytes/><d:quota-used-bytes/></d:prop></d:propfind>"
    }
}
