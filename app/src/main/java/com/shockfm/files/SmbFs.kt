package com.shockfm.files

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.share.DiskShare
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/** p.path — имя шары (обязательно). Пути внутри шары: '/a/b' -> 'a\b'. */
class SmbFs(p: Profile) : Remote(p) {
    private var client: SMBClient? = null
    private var conn: Connection? = null
    private var share: DiskShare? = null

    private fun sp(path: String): String = path.trim('/').replace('/', '\\')

    override fun connect() {
        if (p.path.isBlank()) throw IOException("SHARE NAME REQUIRED")
        val cfg = SmbConfig.builder()
            .withTimeout(15, TimeUnit.SECONDS)
            .withSoTimeout(30, TimeUnit.SECONDS)
            .build()
        val cl = SMBClient(cfg)
        val cn = cl.connect(p.host, p.port)
        val auth = if (p.user.isBlank()) {
            AuthenticationContext.guest()
        } else {
            val u = p.user
            val dom = if (u.contains('\\')) u.substringBefore('\\') else ""
            val name = if (u.contains('\\')) u.substringAfter('\\') else u
            AuthenticationContext(name, p.pass.toCharArray(), dom)
        }
        val ss = cn.authenticate(auth)
        share = ss.connectShare(p.path.trim('/')) as DiskShare
        client = cl
        conn = cn
    }

    override fun disconnect() {
        try { share?.close() } catch (e: Exception) { }
        try { conn?.close() } catch (e: Exception) { }
        try { client?.close() } catch (e: Exception) { }
        share = null
        conn = null
        client = null
    }

    override fun ping(): Boolean = share?.isConnected == true

    override fun start(): String = "/"

    override fun list(path: String): List<Entry> = io {
        val out = ArrayList<Entry>()
        for (i in share!!.list(sp(path))) {
            val n = i.fileName
            if (n == "." || n == "..") continue
            val dir = (i.fileAttributes and 0x10L) != 0L
            out.add(Entry(n, join(path, n), dir, if (dir) -1 else i.endOfFile, i.lastWriteTime.toEpochMillis()))
        }
        out
    }

    override fun mkdir(path: String) = io { share!!.mkdir(sp(path)) }

    override fun remove(path: String, dir: Boolean) = io {
        if (dir) share!!.rmdir(sp(path), false) else share!!.rm(sp(path))
    }

    override fun rename(from: String, to: String) = io {
        share!!.open(
            sp(from), EnumSet.of(AccessMask.DELETE), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, null
        ).use { it.rename(sp(to)) }
    }

    override fun input(path: String): InputStream {
        ensure()
        val f = share!!.openFile(
            sp(path), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, null
        )
        return object : FilterInputStream(f.inputStream) {
            override fun close() {
                try { super.close() } finally { f.close() }
            }
        }
    }

    override fun output(path: String, size: Long): OutputStream {
        ensure()
        val f = share!!.openFile(
            sp(path), EnumSet.of(AccessMask.GENERIC_WRITE),
            EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF, null
        )
        return object : FilterOutputStream(f.outputStream) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
            }

            override fun close() {
                try { super.close() } finally { f.close() }
            }
        }
    }

    override fun space(path: String): Space? = try {
        io {
            val si = share!!.shareInformation
            Space(si.totalSpace, si.freeSpace)
        }
    } catch (e: Exception) {
        null
    }
}
