package com.shockfm.files

import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Подключённые через системный выбор папки (Storage Access Framework): имя и uri дерева. */
object Ext {
    class Item(val name: String, val uri: String)

    private val sp get() = ShockApp.ctx.getSharedPreferences("shock", 0)

    fun load(): List<Item> {
        val a = try { JSONArray(sp.getString("ext", "[]")) } catch (e: Exception) { JSONArray() }
        val out = ArrayList<Item>()
        for (i in 0 until a.length()) {
            try {
                val o = a.getJSONObject(i)
                out.add(Item(o.getString("name"), o.getString("uri")))
            } catch (e: Exception) { }
        }
        return out
    }

    private fun save(l: List<Item>) {
        val a = JSONArray()
        for (i in l) a.put(JSONObject().put("name", i.name).put("uri", i.uri))
        sp.edit().putString("ext", a.toString()).apply()
    }

    fun add(name: String, uri: String) {
        val l = load().filter { it.uri != uri }.toMutableList()
        l.add(Item(name, uri))
        save(l)
    }

    fun remove(uri: String) {
        save(load().filter { it.uri != uri })
        try {
            ShockApp.ctx.contentResolver.releasePersistableUriPermission(
                Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: Exception) { }
    }
}

/**
 * Накопитель, который предоставляет другое приложение (например, программа-монтировщик дисков)
 * через системный выбор папки. Пути вида '/a/b' сопоставляются с идентификаторами документов.
 */
class SafFs(override val title: String, private val tree: Uri) : Fs {
    private val cr get() = ShockApp.ctx.contentResolver
    private val rootId: String = DocumentsContract.getTreeDocumentId(tree)
    private val ids = HashMap<String, String>()

    override val key: String get() = "saf:$tree"

    override fun start(): String = "/"

    private fun docUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private fun norm(path: String): String {
        val t = path.trim('/')
        return if (t.isEmpty()) "/" else "/$t"
    }

    private fun children(id: String): List<Row> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val out = ArrayList<Row>()
        var c: Cursor? = null
        try {
            c = cr.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
                ),
                null, null, null
            ) ?: throw IOException("STORAGE NOT AVAILABLE")
            while (c.moveToNext()) {
                out.add(
                    Row(
                        c.getString(0), c.getString(1) ?: "?",
                        c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                        if (c.isNull(3)) 0L else c.getLong(3),
                        if (c.isNull(4)) 0L else c.getLong(4)
                    )
                )
            }
        } catch (e: SecurityException) {
            throw IOException("ACCESS TO THIS STORAGE WAS REVOKED, ADD IT AGAIN")
        } finally {
            c?.close()
        }
        return out
    }

    private class Row(val id: String, val name: String, val dir: Boolean, val size: Long, val mtime: Long)

    /** Идентификатор документа по пути; при необходимости спускается от корня. */
    private fun idOf(path: String): String {
        val p = norm(path)
        if (p == "/") return rootId
        ids[p]?.let { return it }
        var cur = rootId
        var acc = ""
        for (seg in p.trim('/').split('/')) {
            acc += "/$seg"
            val known = ids[acc]
            if (known != null) {
                cur = known
                continue
            }
            val r = children(cur).firstOrNull { it.name == seg } ?: throw FileNotFoundException(p)
            ids[acc] = r.id
            cur = r.id
        }
        return cur
    }

    override fun list(path: String): List<Entry> {
        val p = norm(path)
        val rows = children(idOf(p))
        val out = ArrayList<Entry>()
        for (r in rows) {
            val child = join(p, r.name)
            ids[child] = r.id
            out.add(Entry(r.name, child, r.dir, if (r.dir) -1 else r.size, r.mtime))
        }
        return out
    }

    override fun mkdir(path: String) {
        val p = norm(path)
        val parent = idOf(parentOf(p))
        DocumentsContract.createDocument(cr, docUri(parent), DocumentsContract.Document.MIME_TYPE_DIR, nameOf(p))
            ?: throw IOException("CANNOT CREATE FOLDER")
    }

    override fun remove(path: String, dir: Boolean) {
        val p = norm(path)
        if (!DocumentsContract.deleteDocument(cr, docUri(idOf(p)))) throw IOException("CANNOT DELETE")
        ids.keys.removeAll { it == p || it.startsWith("$p/") }
    }

    override fun rename(from: String, to: String) {
        val a = norm(from)
        val b = norm(to)
        val id = idOf(a)
        if (parentOf(a) == parentOf(b)) {
            val u = DocumentsContract.renameDocument(cr, docUri(id), nameOf(b))
                ?: throw IOException("CANNOT RENAME")
            ids.keys.removeAll { it == a || it.startsWith("$a/") }
            ids[b] = DocumentsContract.getDocumentId(u)
        } else {
            val ok = DocumentsContract.moveDocument(cr, docUri(id), docUri(idOf(parentOf(a))), docUri(idOf(parentOf(b))))
                ?: throw IOException("CANNOT MOVE ON THIS STORAGE")
            ids.keys.removeAll { it == a || it.startsWith("$a/") }
            if (nameOf(a) != nameOf(b)) {
                DocumentsContract.renameDocument(cr, ok, nameOf(b))
            }
        }
    }

    override fun input(path: String): InputStream =
        cr.openInputStream(docUri(idOf(path))) ?: throw IOException("CANNOT OPEN FILE")

    override fun output(path: String, size: Long): OutputStream {
        val p = norm(path)
        val existing = try { idOf(p) } catch (e: FileNotFoundException) { null }
        val uri = if (existing != null) {
            docUri(existing)
        } else {
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(nameOf(p).substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
            val parent = idOf(parentOf(p))
            val u = DocumentsContract.createDocument(cr, docUri(parent), mime, nameOf(p))
                ?: throw IOException("CANNOT CREATE FILE")
            ids[p] = DocumentsContract.getDocumentId(u)
            u
        }
        return cr.openOutputStream(uri, "wt") ?: throw IOException("CANNOT WRITE FILE")
    }

    override fun space(path: String): Space? = null

    override fun dup(): Fs = this
    override fun close() {}
}
