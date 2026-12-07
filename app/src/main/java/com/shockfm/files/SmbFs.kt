package com.shockfm.files

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * p.path — имя шары. Если пусто, корень «/» показывает список шар сервера, а пути имеют вид '/шара/папка'.
 * Пути внутри шары: '/a/b' -> 'a\b'.
 */
class SmbFs(p: Profile) : Remote(p) {
    private var client: SMBClient? = null
    private var conn: Connection? = null
    private var session: Session? = null
    private val shares = HashMap<String, DiskShare>()

    private val server: Boolean get() = p.path.isBlank()

    private fun sp(path: String): String = path.trim('/').replace('/', '\\')

    private fun shareOf(name: String): DiskShare = shares.getOrPut(name) {
        session!!.connectShare(name) as? DiskShare ?: throw IOException("NOT A FILE SHARE: $name")
    }

    /** путь -> (шара, путь внутри шары) */
    private fun at(path: String): Pair<DiskShare, String> {
        if (!server) return Pair(shareOf(p.path.trim('/')), sp(path))
        val t = path.trim('/')
        if (t.isEmpty()) throw IOException("OPEN A SHARE FIRST")
        val parts = t.split('/', limit = 2)
        return Pair(shareOf(parts[0]), if (parts.size > 1) sp(parts[1]) else "")
    }

    private fun isRoot(path: String) = server && path.trim('/').isEmpty()

    override fun connect() {
        val cfg = SmbConfig.builder()
            .withTimeout(15, TimeUnit.SECONDS)
            .withSoTimeout(30, TimeUnit.SECONDS)
            .build()
        val cl = SMBClient(cfg)
        try {
            val cn = cl.connect(p.host, p.port)
            val auth = if (p.user.isBlank()) {
                AuthenticationContext.guest()
            } else {
                val u = p.user
                val dom = if (u.contains('\\')) u.substringBefore('\\') else ""
                val name = if (u.contains('\\')) u.substringAfter('\\') else u
                AuthenticationContext(name, p.pass.toCharArray(), dom)
            }
            val ss = try {
                cn.authenticate(auth)
            } catch (x: Exception) {
                val m = x.message ?: ""
                if (m.contains("LOGON_FAILURE") || m.contains("Authentication failed")) {
                    throw IOException(
                        if (p.user.isBlank()) {
                            "LOGIN FAILED: SERVER REFUSES GUEST, ENTER USER AND PASSWORD"
                        } else {
                            "LOGIN FAILED: CHECK USER AND PASSWORD"
                        }
                    )
                }
                throw x
            }
            client = cl
            conn = cn
            session = ss
            if (!server) shareOf(p.path.trim('/'))
        } catch (x: Throwable) {
            disconnect()
            try { cl.close() } catch (e: Exception) { }
            throw x
        }
    }

    override fun disconnect() {
        for (s in shares.values) try { s.close() } catch (e: Exception) { }
        shares.clear()
        try { session?.close() } catch (e: Exception) { }
        try { conn?.close() } catch (e: Exception) { }
        try { client?.close() } catch (e: Exception) { }
        session = null
        conn = null
        client = null
    }

    override fun ping(): Boolean = conn?.isConnected == true

    override fun start(): String = "/"

    /** Список дисковых шар сервера (без скрытых административных вроде C$ и IPC$). */
    private fun listShares(): List<String> {
        try {
            val tr = SMBTransportFactories.SRVSVC.getTransport(session!!)
            val out = ArrayList<String>()
            for (s in ServerService(tr).shares1) {
                if ((s.type and 0x0FFFFFFF) == 0 && !s.netName.endsWith("$")) out.add(s.netName)
            }
            return out.sortedBy { it.lowercase() }
        } catch (x: Throwable) {
            throw IOException("CANNOT LIST SHARES, ENTER THE SHARE NAME MANUALLY (${x.message ?: x.javaClass.simpleName})")
        }
    }

    override fun list(path: String): List<Entry> = io {
        val out = ArrayList<Entry>()
        if (isRoot(path)) {
            for (n in listShares()) out.add(Entry(n, "/$n", true, -1, 0))
            return@io out
        }
        val (sh, rel) = at(path)
        for (i in sh.list(rel)) {
            val n = i.fileName
            if (n == "." || n == "..") continue
            val dir = (i.fileAttributes and 0x10L) != 0L
            out.add(Entry(n, join(path, n), dir, if (dir) -1 else i.endOfFile, i.lastWriteTime.toEpochMillis()))
        }
        out
    }

    override fun mkdir(path: String) = io { val (sh, rel) = at(path); sh.mkdir(rel) }

    override fun remove(path: String, dir: Boolean) = io {
        val (sh, rel) = at(path)
        if (dir) sh.rmdir(rel, false) else sh.rm(rel)
    }

    override fun rename(from: String, to: String) = io {
        val (sh, a) = at(from)
        val (sh2, b) = at(to)
        if (sh !== sh2) throw IOException("CANNOT MOVE BETWEEN SHARES")
        sh.open(
            a, EnumSet.of(AccessMask.DELETE), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, null
        ).use { it.rename(b) }
    }

    override fun input(path: String): InputStream {
        ensure()
        val (sh, rel) = at(path)
        val f = sh.openFile(
            rel, EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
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
        val (sh, rel) = at(path)
        val f = sh.openFile(
            rel, EnumSet.of(AccessMask.GENERIC_WRITE),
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
            if (isRoot(path)) return@io null
            val si = at(path).first.shareInformation
            Space(si.totalSpace, si.freeSpace)
        }
    } catch (e: Exception) {
        null
    }
}
