package com.shockfm.files

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class Host(val ip: String) {
    @Volatile var name: String? = null
    val svc = ConcurrentSkipListMap<Proto, Int>()
}

/**
 * Автопоиск в локальной сети: mDNS/NSD (имена сервисов) + быстрый скан /24-подсети
 * по портам 445 (SMB), 21 (FTP), 22 (SFTP), 5005 (WebDAV на Synology).
 * onChange / onProgress вызываются в главном потоке.
 */
class Discovery(
    private val ctx: Context,
    private val onChange: () -> Unit,
    private val onProgress: (Int, Int) -> Unit
) {
    val hosts = ConcurrentHashMap<String, Host>()

    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(48)
    @Volatile private var stopped = false

    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val listeners = ArrayList<NsdManager.DiscoveryListener>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    private val types = mapOf(
        "_smb._tcp" to Proto.SMB,
        "_ftp._tcp" to Proto.FTP,
        "_sftp-ssh._tcp" to Proto.SFTP,
        "_webdav._tcp" to Proto.DAV
    )
    private val ports = listOf(Proto.SMB to 445, Proto.FTP to 21, Proto.SFTP to 22, Proto.DAV to 5005)

    fun start() {
        startNsd()
        main.postDelayed({ stopNsd() }, 20000)

        val ips = subnet()
        if (ips == null) {
            main.post { onProgress(0, 0) }
            return
        }
        val total = ips.size
        val done = AtomicInteger(0)
        for (ip in ips) {
            pool.execute {
                if (!stopped) {
                    for ((proto, port) in ports) {
                        if (stopped) break
                        if (isOpen(ip, port)) add(ip, proto, port, null)
                    }
                }
                val d = done.incrementAndGet()
                if (d % 8 == 0 || d == total) main.post { if (!stopped) onProgress(d, total) }
            }
        }
    }

    fun stop() {
        stopped = true
        pool.shutdownNow()
        stopNsd()
    }

    private fun add(ip: String, proto: Proto, port: Int, name: String?) {
        val h = hosts.getOrPut(ip) { Host(ip) }
        h.svc[proto] = port
        if (name != null && h.name == null) h.name = name
        main.post { if (!stopped) onChange() }
    }

    private fun isOpen(ip: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(ip, port), 350) }
        true
    } catch (e: Exception) {
        false
    }

    private fun subnet(): List<String>? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return null
        val lp = cm.getLinkProperties(net) ?: return null
        val la = lp.linkAddresses.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
            ?: return null
        val b = la.address.address
        val a0 = b[0].toInt() and 255
        val a1 = b[1].toInt() and 255
        val a2 = b[2].toInt() and 255
        val me = "$a0.$a1.$a2.${b[3].toInt() and 255}"
        val prefix = "$a0.$a1.$a2."
        return (1..254).map { prefix + it }.filter { it != me }
    }

    // ---------- NSD ----------

    private fun startNsd() {
        for ((t, _) in types) {
            val l = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    synchronized(queue) { queue.addLast(serviceInfo) }
                    pump()
                }
            }
            try {
                nsd.discoverServices(t, NsdManager.PROTOCOL_DNS_SD, l)
                listeners.add(l)
            } catch (e: Exception) { }
        }
    }

    private fun stopNsd() {
        for (l in listeners) {
            try { nsd.stopServiceDiscovery(l) } catch (e: Exception) { }
        }
        listeners.clear()
    }

    private fun pump() {
        var next: NsdServiceInfo? = null
        synchronized(queue) {
            if (!resolving && queue.isNotEmpty()) {
                resolving = true
                next = queue.removeFirst()
            }
        }
        val info = next ?: return
        try {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    resolved()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val ip = serviceInfo.host?.hostAddress
                    val proto = types.entries.firstOrNull { serviceInfo.serviceType.contains(it.key) }?.value
                    if (ip != null && !ip.contains(':') && proto != null && !stopped) {
                        add(ip, proto, serviceInfo.port, serviceInfo.serviceName)
                    }
                    resolved()
                }
            })
        } catch (e: Exception) {
            resolved()
        }
    }

    private fun resolved() {
        synchronized(queue) { resolving = false }
        pump()
    }
}
