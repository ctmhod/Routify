package be.mygod.vpnhotspot.xray

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import be.mygod.vpnhotspot.App.Companion.app
import hev.htproxy.TProxyService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** Puts this phone's own traffic on the VPN too, next to sharing it with other devices. */
object PhoneVpn {
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> get() = _status
    fun setStatus(s: String) { _status.value = s }

    /** Starts the VPN interface. [port] is the local SOCKS port of the Xray engine this phone uses. */
    fun begin(port: Int, allowList: Boolean = false) {
        lastPort = port; lastAllow = allowList
        app.startService(Intent(app, PhoneVpnService::class.java).putExtra("port", port).putExtra("allow", allowList))
    }

    @Volatile private var lastPort = -1
    @Volatile private var lastAllow = false
    @Volatile private var offForFailure = false
    private var failCount = 0

    /**
     * "If the server stops working" for this device. With "Use the normal connection", this device leaves the VPN
     * when the server stops answering and joins it again when it answers. With "Block until it works" the tunnel stays up
     * and traffic waits (the caller does not call this). Runs on the watcher thread.
     */
    fun failover(busy: Boolean = false) {
        val port = lastPort
        if (port < 0) return
        val up = PhoneVpnService.instance?.isUp() == true
        if (!up && !offForFailure) return
        // While the link is carrying a download, a slow test is not an outage: this device stays on the VPN.
        if (busy && !offForFailure) { failCount = 0; return }
        val bad = serverCheck(port)
        if (offForFailure) {
            if (bad.isEmpty()) {
                offForFailure = false; failCount = 0
                XrayController.appendLog("Server answers again: this device is back on the VPN")
                begin(port, lastAllow)
            }
        } else {
            failCount = if (bad.isEmpty()) 0 else failCount + 1
            if (failCount >= 2) {
                offForFailure = true; failCount = 0
                XrayController.appendLog("Server stopped answering: $bad. This device uses the normal connection again.")
                try { PhoneVpnService.instance?.shutdown() } catch (_: Throwable) { }
                _status.value = "Server not answering. This device uses the normal connection until it answers."
            }
        }
    }

    fun stop() {
        lastPort = -1; offForFailure = false; failCount = 0
        try { PhoneVpnService.instance?.shutdown() } catch (_: Throwable) { }
        try { app.stopService(Intent(app, PhoneVpnService::class.java)) } catch (_: Throwable) { }
        _status.value = ""
    }

    /**
     * Sends one small web request through the local SOCKS port and waits for any answer, so a dead or misconfigured
     * server is found before this device is put on the VPN. Returns an empty string when it works, else the reason.
     */
    fun serverCheck(port: Int): String {
        val a = serverCheckOne(port, byteArrayOf(5, 1, 0, 1, 1, 1, 1, 1, 0, 80), "1.1.1.1")
        if (a.isEmpty()) return ""
        // Some servers block one address; a second, different target avoids a false alarm.
        val host = "connectivitycheck.gstatic.com".toByteArray()
        val req = byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host + byteArrayOf(0, 80)
        val b = serverCheckOne(port, req, "connectivitycheck.gstatic.com")
        return if (b.isEmpty()) "" else a
    }

    /**
     * One tiny request through the tunnel, used every ten seconds. Give an answer quickly, but not so quickly that a
     * busy link looks dead: a fresh connection to the server on a full uplink needs more than four seconds.
     * Callers confirm a failure with [serverCheck].
     */
    fun quickCheck(port: Int): String =
        serverCheckOne(port, byteArrayOf(5, 1, 0, 1, 1, 1, 1, 1, 0, 80), "1.1.1.1", 2500, 8000)

    private fun serverCheckOne(port: Int, connectReq: ByteArray, hostHeader: String, connectMs: Int = 3000, readMs: Int = 12000): String {
        try {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress("127.0.0.1", port), connectMs)
                s.soTimeout = readMs
                val o = s.getOutputStream(); val i = s.getInputStream()
                o.write(byteArrayOf(5, 1, 0)); o.flush()
                val r = ByteArray(2)
                if (i.read(r) != 2 || r[1].toInt() != 0) return "the local proxy did not answer"
                o.write(connectReq); o.flush()
                val rep = ByteArray(10)
                var n = 0
                while (n < 10) { val k = i.read(rep, n, 10 - n); if (k < 0) return "the server closed the connection"; n += k }
                if (rep[1].toInt() != 0) return "the server could not reach the internet (code ${rep[1]})"
                o.write("GET / HTTP/1.0\r\nHost: $hostHeader\r\n\r\n".toByteArray()); o.flush()
                val b = ByteArray(16)
                val k = i.read(b)
                return if (k > 0) "" else "the server did not send any data back"
            }
        } catch (e: java.net.SocketTimeoutException) {
            return "the server did not answer in time"
        } catch (e: Throwable) {
            return "test connection failed (${e.javaClass.simpleName})"
        }
    }

    /**
     * Fetches [path] from [host] through the local SOCKS [port], naming the host (so the server resolves it, like a browser would).
     * Returns "" when at least [minBytes] arrived, else the reason, and puts the byte count and time in [info].
     */
    /** Speed of a direct HTTPS download from [url] over this phone's normal connection, in kbps, or -1 when it could not be measured. */
    fun directKbps(url: String, secs: Int = 8): Long = try {
        val t0 = System.currentTimeMillis()
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        var total = 0L
        c.inputStream.use { i ->
            val b = ByteArray(16 * 1024)
            while (System.currentTimeMillis() - t0 < secs * 1000L) { val k = i.read(b); if (k < 0) break; total += k }
        }
        total * 8 / (System.currentTimeMillis() - t0).coerceAtLeast(1)
    } catch (_: Throwable) { -1 }

    fun socksFetch(port: Int, host: String, path: String, minBytes: Int, info: StringBuilder, deadlineMs: Long = 20000): String {
        val t0 = System.currentTimeMillis()
        try {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress("127.0.0.1", port), 3000)
                s.soTimeout = 15000
                val o = s.getOutputStream(); val i = s.getInputStream()
                o.write(byteArrayOf(5, 1, 0)); o.flush()
                val r = ByteArray(2)
                if (i.read(r) != 2 || r[1].toInt() != 0) return "the local proxy did not answer"
                val h = host.toByteArray()
                o.write(byteArrayOf(5, 1, 0, 3, h.size.toByte()) + h + byteArrayOf(0, 80)); o.flush()
                val rep = ByteArray(10)
                var n = 0
                while (n < 10) { val k = i.read(rep, n, 10 - n); if (k < 0) return "the server closed the connection"; n += k }
                if (rep[1].toInt() != 0) return "the server could not connect to $host (code ${rep[1]})"
                o.write("GET $path HTTP/1.0\r\nHost: $host\r\n\r\n".toByteArray()); o.flush()
                val buf = ByteArray(32 * 1024)
                var total = 0
                val deadline = t0 + deadlineMs
                while (total < minBytes && System.currentTimeMillis() < deadline) {
                    val k = i.read(buf)
                    if (k < 0) break
                    total += k
                }
                val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1)
                info.append("$total bytes in ${ms / 100 / 10.0} s = ${total * 8 / ms} kbps")
                return if (total >= minBytes) "" else "only $total of $minBytes bytes arrived"
            }
        } catch (e: java.net.SocketTimeoutException) {
            info.append("timed out")
            return "the data stopped coming (timed out after ${(System.currentTimeMillis() - t0) / 1000} s)"
        } catch (e: Throwable) {
            return "failed (${e.javaClass.simpleName})"
        }
    }

    /** True when Android still needs to show its one-time "connection request" box. */
    fun consentIntent(context: Context): Intent? = VpnService.prepare(context)

    /** 0.0.0.0/0 minus private and local ranges, as CIDR blocks, so devices on the local network stay reachable. */
    fun routes(): List<Pair<String, Int>> {
        fun ip(s: String): Long = s.split('.').fold(0L) { a, p -> a * 256 + p.toLong() }
        val excluded = listOf("10.0.0.0" to 8, "127.0.0.0" to 8, "169.254.0.0" to 16, "172.16.0.0" to 12,
            "192.168.0.0" to 16, "224.0.0.0" to 4)
        var ranges = listOf(0L to 0xFFFFFFFFL)
        for ((base, len) in excluded) {
            val s = ip(base)
            val e = s + (1L shl (32 - len)) - 1
            ranges = ranges.flatMap { (a, b) ->
                if (e < a || s > b) listOf(a to b) else buildList {
                    if (s > a) add(a to s - 1)
                    if (e < b) add(e + 1 to b)
                }
            }
        }
        val out = ArrayList<Pair<String, Int>>()
        for ((a0, b) in ranges) {
            var a = a0
            while (a <= b) {
                var size = if (a == 0L) 1L shl 32 else a and -a
                while (a + size - 1 > b) size = size shr 1
                val len = 32 - java.lang.Long.numberOfTrailingZeros(size)
                out.add("${(a shr 24) and 255}.${(a shr 16) and 255}.${(a shr 8) and 255}.${a and 255}" to len)
                a += size
            }
        }
        return out
    }
}

class PhoneVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null

    companion object {
        @Volatile var instance: PhoneVpnService? = null
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    fun isUp() = tun != null

    /** Stops the tunnel and removes the VPN interface for sure, even if the helper library is slow to stop. */
    fun shutdown() {
        stopTunnel()
        PhoneVpn.setStatus("")
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val port = intent?.getIntExtra("port", XrayController.SOCKS_PORT) ?: XrayController.SOCKS_PORT
        try {
            startTunnel(port, intent?.getBooleanExtra("allow", false) == true ||
                app.getSharedPreferences("routify_xray", MODE_PRIVATE).getBoolean("force_allowlist", false))
        } catch (e: Throwable) {
            XrayController.appendLog("Phone VPN failed: ${e.javaClass.simpleName} ${e.message}")
            PhoneVpn.setStatus("This device is not on the VPN (${e.javaClass.simpleName}). Sharing still works.")
            stopTunnel()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(port: Int, allowList: Boolean) {
        stopTunnel()
        // IPv4 only: the tunnel carries no IPv6 address and no ::/0 route, so nothing is sent over IPv6 through it.
        val b = Builder().setSession("Routify").setMtu(1500)
            .addAddress("198.18.0.1", 32)
            .addDnsServer("198.18.0.2")
        if (allowList) {
            // Root mode: the sharing Xray runs as root, and root is not an app, so a list of apps keeps it out of the VPN
            // (otherwise hotspot traffic would be wrapped twice). Every installed app except Routify goes through the VPN.
            var n = 0
            for (a in packageManager.getInstalledApplications(0)) {
                if (a.packageName == packageName) continue
                try { b.addAllowedApplication(a.packageName); n++ } catch (_: Throwable) { }
            }
            XrayController.appendLog("Phone VPN: root mode, $n apps on the VPN")
            check(n > 0) { "no apps to route" }
        } else b.addDisallowedApplication(packageName)
        for ((ip, len) in PhoneVpn.routes()) b.addRoute(ip, len)
        val fd = b.establish() ?: error("Android refused the VPN interface")
        tun = fd
        val cfg = File(getDir("xray", MODE_PRIVATE), "tun.yml")
        cfg.writeText("""
            tunnel:
              mtu: 1500
              ipv4: 198.18.0.1
            socks5:
              port: $port
              address: 127.0.0.1
              udp: 'udp'
              udp-address: 127.0.0.1
            mapdns:
              address: 198.18.0.2
              port: 53
              network: 100.64.0.0
              netmask: 255.192.0.0
              cache-size: 10000
            misc:
              log-level: warn
        """.trimIndent() + "\n")
        check(TProxyService.TProxyStartService(cfg.absolutePath, fd.fd)) { "tunnel did not start" }
        PhoneVpn.setStatus("This device is on the VPN too")
        XrayController.appendLog("Phone VPN on (SOCKS port $port)")
        // Say in the log whether this device's apps really send and receive through the tunnel (no addresses or ids are written).
        Thread {
            var last = 0L
            for (delaySec in intArrayOf(8, 12, 25, 45)) {
                try { Thread.sleep(delaySec * 1000L) } catch (_: Throwable) { return@Thread }
                if (tun == null) return@Thread
                try {
                    val st = TProxyService.TProxyGetStats()
                    XrayController.appendLog("Tunnel check: apps sent ${st[1] / 1024} KB (${st[0]} packets), received ${st[3] / 1024} KB (${st[2]} packets). " +
                        (if (st[0] > 0 && st[2] == 0L) "Apps send but nothing comes back: the server is not answering through the tunnel. " else "") +
                        "Engine: ${XrayController.logExcerpt("phone.log").ifEmpty { "no errors" }}")
                } catch (e: Throwable) { XrayController.appendLog("Tunnel check unavailable (${e.javaClass.simpleName})"); return@Thread }
            }
        }.apply { isDaemon = true; name = "routify-tun-check" }.start()
        try { XrayService.start() } catch (e: Throwable) { XrayController.appendLog("Background notification: ${e.javaClass.simpleName}") }
    }

    @Synchronized
    private fun stopTunnel() {
        // Stop the helper on its own thread so a slow stop can never keep the VPN interface alive.
        val t = Thread { try { TProxyService.TProxyStopService() } catch (_: Throwable) { } }
        t.start()
        try { t.join(3000) } catch (_: Throwable) { }
        try { tun?.close() } catch (_: Throwable) { }
        tun = null
        android.util.Log.i("RoutifyVpn", "tunnel stopped, helper thread alive=" + t.isAlive)
    }

    override fun onRevoke() {
        PhoneVpn.setStatus("This device left the VPN (another VPN app took over). Sharing still works.")
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        if (instance === this) instance = null
        super.onDestroy()
    }
}
