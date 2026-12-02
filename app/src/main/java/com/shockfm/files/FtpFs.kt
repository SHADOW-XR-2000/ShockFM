package com.shockfm.files

import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class FtpFs(p: Profile) : Remote(p) {
    private var f: FTPClient? = null

    override fun connect() {
        val c = FTPClient()
        c.connectTimeout = 10000
        c.controlEncoding = "UTF-8"
        c.connect(p.host, p.port)
        if (!c.login(p.user.ifBlank { "anonymous" }, p.pass.ifBlank { "shock@files" })) {
            try { c.disconnect() } catch (e: Exception) { }
            throw IOException("LOGIN REFUSED")
        }
        c.enterLocalPassiveMode()
        c.setFileType(FTP.BINARY_FILE_TYPE)
        c.setDataTimeout(30000)
        f = c
    }

    override fun disconnect() {
        try { f?.logout() } catch (e: Exception) { }
        try { f?.disconnect() } catch (e: Exception) { }
        f = null
    }

    override fun ping(): Boolean = try { f?.sendNoOp() == true } catch (e: Exception) { false }

    private fun ok(b: Boolean, c: FTPClient) {
        if (!b) throw IOException("FTP " + c.replyString.trim())
    }

    override fun start(): String = io { p.path.ifBlank { f!!.printWorkingDirectory() ?: "/" } }

    override fun list(path: String): List<Entry> = io {
        val c = f!!
        val out = ArrayList<Entry>()
        for (x in c.listFiles(path) ?: emptyArray()) {
            val n = nameOf(x.name)
            if (n == "." || n == ".." || n.isEmpty()) continue
            val full = join(path, n)
            var dir = x.isDirectory
            if (x.isSymbolicLink) {
                dir = c.changeWorkingDirectory(full)
                c.changeWorkingDirectory("/")
            }
            out.add(Entry(n, full, dir, if (dir) -1 else x.size, x.timestamp?.timeInMillis ?: 0L))
        }
        out
    }

    override fun mkdir(path: String) = io { ok(f!!.makeDirectory(path), f!!) }

    override fun remove(path: String, dir: Boolean) = io {
        val c = f!!
        ok(if (dir) c.removeDirectory(path) else c.deleteFile(path), c)
    }

    override fun rename(from: String, to: String) = io { ok(f!!.rename(from, to), f!!) }

    override fun input(path: String): InputStream {
        ensure()
        val c = f!!
        val s = c.retrieveFileStream(path) ?: throw IOException("FTP " + c.replyString.trim())
        return object : FilterInputStream(s) {
            private var closed = false
            override fun close() {
                if (closed) return
                closed = true
                super.close()
                c.completePendingCommand()
            }
        }
    }

    override fun output(path: String, size: Long): OutputStream {
        ensure()
        val c = f!!
        val s = c.storeFileStream(path) ?: throw IOException("FTP " + c.replyString.trim())
        return object : FilterOutputStream(s) {
            private var closed = false
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
            }

            override fun close() {
                if (closed) return
                closed = true
                super.close()
                c.completePendingCommand()
            }
        }
    }

    // В FTP нет стандартной команды свободного места
    override fun space(path: String): Space? = null
}
