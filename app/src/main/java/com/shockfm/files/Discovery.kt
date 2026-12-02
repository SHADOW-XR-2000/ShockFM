package com.shockfm.files

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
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
 *
 * Сканируются ТОЛЬКО локальные сети: Wi-Fi, Ethernet, точка доступа и USB/BT-тетеринг.
 * Мобильная сеть и VPN пропускаются, без локальной сети скан не запускается вовсе.
 * Весь подготовительный код работает в фоне; onChange / onProgress вызываются в главном потоке.
 */
class Discovery(
    private val ctx: Context,
    private val onChange: () -> Unit,
    private val onProgress: (Int, Int) -> Unit
) {
    val hosts = ConcurrentHashMap<String, Host>()

    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(64)
    @Volatile private var stopped = false

    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val listeners = ArrayList<NsdManager.DiscoveryListener>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private val stopNsdTask = Runnable { stopNsd() }

    private val types = mapOf(
        "_smb._tcp" to Proto.SMB,
        "_ftp._tcp" to Proto.FTP,
        "_sftp-ssh._tcp" to Proto.SFTP,
        "_webdav._tcp" to Proto.DAV
    )
    private val ports = listOf(Proto.SMB to 445, Proto.FTP to 21, Proto.SFTP to 22, Proto.DAV to 5005)

    fun start() {
        Thread {
            val ips = try { targets() } catch (e: Exception) { emptyList() }
            if (stopped) return@Thread
            if (ips.isEmpty()) {
                main.post { if (!stopped) onProgress(0, 0) }
                return@Thread
            }
            main.post {
                if (!stopped) {
                    startNsd()
                    main.postDelayed(stopNsdTask, 20000)
                }
            }
            val total = ips.size
            val done = AtomicInteger(0)
            for (ip in ips) {
                try {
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
                } catch (e: Exception) {
                    break // пул остановлен
                }
            }
        }.start()
    }

    fun stop() {
        stopped = true
        pool.shutdownNow()
        main.removeCallbacks(stopNsdTask)
        stopNsd()
    }

    private fun add(ip: String, proto: Proto, port: Int, name: String?) {
        val h = hosts.getOrPut(ip) { Host(ip) }
        h.svc[proto] = port
        if (name != null && h.name == null) h.name = name
        main.post { if (!stopped) onChange() }
    }

    private fun isOpen(ip: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(ip, port), 300) }
        true
    } catch (e: Exception) {
        false
    }

    /** Адреса для проверки: до двух локальных /24-подсетей (например, Wi-Fi и своя точка доступа). */
    private fun targets(): List<String> {
        val prefixes = LinkedHashSet<String>()
        val mine = HashSet<String>()

        fun take(a: Inet4Address) {
            if (!a.isSiteLocalAddress) return // только 10/8, 172.16/12, 192.168/16
            val b = a.address
            prefixes.add("${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}.")
            mine.add(a.hostAddress ?: "")
        }

        // 1) Wi-Fi и Ethernet, известные ConnectivityManager (мобильную сеть и VPN пропускаем)
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) continue
            val lp = cm.getLinkProperties(n) ?: continue
            for (la in lp.linkAddresses) (la.address as? Inet4Address)?.let { take(it) }
        }

        // 2) Раздача: точка доступа, USB-модем, Bluetooth-тетеринг (их нет среди «сетей» телефона)
        try {
            val ifs = NetworkInterface.getNetworkInterfaces()
            while (ifs != null && ifs.hasMoreElements()) {
                val ni = ifs.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val nm = ni.name.lowercase()
                val lan = nm.startsWith("wlan") || nm.startsWith("swlan") || nm.startsWith("ap") ||
                    nm.startsWith("eth") || nm.startsWith("rndis") || nm.startsWith("usb") ||
                    nm.startsWith("bt-pan")
                if (!lan) continue
                for (ia in ni.interfaceAddresses) (ia.address as? Inet4Address)?.let { take(it) }
            }
        } catch (e: Exception) { }

        val out = ArrayList<String>()
        for (p in prefixes.take(2)) {
            for (i in 1..254) {
                val ip = p + i
                if (ip !in mine) out.add(ip)
            }
        }
        return out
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
        if (!stopped) pump()
    }
}
