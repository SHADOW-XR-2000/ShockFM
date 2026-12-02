package com.shockfm.files

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.File
import java.io.InputStream
import java.io.OutputStream

class SftpFs(p: Profile) : Remote(p) {
    private var ses: Session? = null
    private var ch: ChannelSftp? = null
    private var home = "/"

    override fun connect() {
        val j = JSch()
        // trust-on-first-use: первый ключ сервера запоминается, смена ключа — ошибка
        j.setKnownHosts(File(ShockApp.ctx.filesDir, "known_hosts").path)
        val s = j.getSession(p.user.ifBlank { "root" }, p.host, p.port)
        s.setPassword(p.pass)
        s.setConfig("StrictHostKeyChecking", "ask")
        s.setConfig("PreferredAuthentications", "password,keyboard-interactive,publickey")
        s.setUserInfo(object : UserInfo {
            override fun getPassphrase(): String? = null
            override fun getPassword(): String = p.pass
            override fun promptPassword(message: String?): Boolean = true
            override fun promptPassphrase(message: String?): Boolean = false
            override fun promptYesNo(message: String?): Boolean = true
            override fun showMessage(message: String?) {}
        })
        s.connect(12000)
        val c = s.openChannel("sftp") as ChannelSftp
        c.connect(12000)
        ses = s
        ch = c
        home = try { c.pwd() } catch (e: Exception) { "/" }
    }

    override fun disconnect() {
        try { ch?.disconnect() } catch (e: Exception) { }
        try { ses?.disconnect() } catch (e: Exception) { }
        ch = null
        ses = null
    }

    override fun ping(): Boolean = ch?.isConnected == true && ses?.isConnected == true

    override fun start(): String = io { p.path.ifBlank { home } }

    override fun list(path: String): List<Entry> = io {
        val c = ch!!
        val out = ArrayList<Entry>()
        for (o in c.ls(path)) {
            val e = o as ChannelSftp.LsEntry
            if (e.filename == "." || e.filename == "..") continue
            val full = join(path, e.filename)
            var dir = e.attrs.isDir
            if (e.attrs.isLink) dir = try { c.stat(full).isDir } catch (x: Exception) { false }
            out.add(Entry(e.filename, full, dir, if (dir) -1 else e.attrs.size, e.attrs.mTime * 1000L))
        }
        out
    }

    override fun mkdir(path: String) = io { ch!!.mkdir(path) }

    override fun remove(path: String, dir: Boolean) = io {
        if (dir) ch!!.rmdir(path) else ch!!.rm(path)
    }

    override fun rename(from: String, to: String) = io { ch!!.rename(from, to) }

    override fun input(path: String): InputStream {
        ensure()
        return ch!!.get(path)
    }

    override fun output(path: String, size: Long): OutputStream {
        ensure()
        return ch!!.put(path)
    }

    override fun space(path: String): Space? = try {
        io {
            val v = ch!!.statVFS(path)
            val fr = if (v.fragmentSize > 0) v.fragmentSize else v.blockSize
            Space(fr * v.blocks, fr * v.availBlocks)
        }
    } catch (e: Exception) {
        null
    }
}
