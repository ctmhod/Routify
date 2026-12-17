package be.mygod.vpnhotspot.xray

import android.content.Context
import android.os.Build
import android.os.Process
import be.mygod.vpnhotspot.App.Companion.app
import be.mygod.vpnhotspot.limits.RunShell
import be.mygod.vpnhotspot.root.RootManager
import dalvik.system.BaseDexClassLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Starts and stops the bundled Xray-core binary as root and redirects hotspot TCP and DNS through it.
 * UDP uses mangle TPROXY when the kernel supports it. Design: nat REDIRECT on hotspot interfaces to a dokodemo-door inbound; Xray's own outbound is marked with bit 24
 * and skipped by the redirect chain, so there is no loop. Without TPROXY support, other UDP stays direct.
 */
object XrayController {
    private const val TCP_PORT = 12345
    private const val DNS_PORT = 12346
    private const val UDP_PORT = 12347
    const val HTTP_PORT = 8080
    const val SOCKS_PORT = 1080
    /** Local SOCKS port of the separate engine this phone uses when root mode is on. */
    const val PHONE_PORT = 1081
    /** Loopback SOCKS port on the root engine, used only to test that the server passes traffic. */
    const val CHECK_PORT = 1082
    /** Bit 25: marks UDP that TPROXY hands to Xray (routed to loopback by a policy rule). */
    private const val TMARK = 0x2000000
    private const val UCHAIN = "ROUTIFY_UDP"
    /** Bit 24: outside the netId/permission bits Android netd uses in fwmark, so routing is not affected. */
    private const val MARK = 0x1000000
    private const val CHAIN = "ROUTIFY_XRAY"
    private const val PREFS = "routify_xray"

    val running: StateFlow<Boolean> get() = _running
    private val _running = MutableStateFlow(false)
    val message: StateFlow<String> get() = _message
    private val _message = MutableStateFlow("Stopped")

    /**
     * True while a Connect or Disconnect is being carried out. Owned here, not by the VPN page, so changing tabs does
     * not cancel the work halfway (that used to leave the button grey with nothing happening) and the button shows the
     * real state when the page comes back.
     */
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> get() = _busy
    private val busyCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val opScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun launchOp(block: suspend () -> Unit): Job = opScope.launch {
        busyCount.incrementAndGet()
        _busy.value = true
        try {
            block()
        } finally {
            if (busyCount.decrementAndGet() <= 0) {
                busyCount.set(0)
                _busy.value = false
            }
        }
    }

    /** A short line on the VPN page, so a long step never looks like nothing happened. */
    fun showMessage(text: String) { _message.value = text }

    private val dir get() = app.getDir("xray", Context.MODE_PRIVATE)
    private val prefs get() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also {
        // Per-device VPN bypass was removed: drop any stored list so routing follows only the global Settings choice.
        if (it.contains("direct_macs")) it.edit().remove("direct_macs").apply()
    }

    fun savedServers(): List<XrayServer> {
        val arr = JSONArray(prefs.getString("links", "[]"))
        return (0 until arr.length()).mapNotNull { XrayServer.parse(arr.getString(it)) }
    }
    fun parsedServer(i: Int): XrayServer? = savedLinks().getOrNull(i)?.let { XrayServer.parse(it) }
    fun savedLinks(): List<String> {
        val arr = JSONArray(prefs.getString("links", "[]"))
        return (0 until arr.length()).map { arr.getString(it) }
    }
    fun saveLinks(links: List<String>) = prefs.edit().putString("links", JSONArray(links).toString()).apply()
    var selected: Int
        get() = prefs.getInt("selected", 0)
        set(v) = prefs.edit().putInt("selected", v).apply()


    /** DNS server that hotspot clients use while the VPN is on (asked through the tunnel). */
    var dnsServer: String
        get() = prefs.getString("dns_server", null)?.takeIf { isIpv4(it) } ?: "8.8.8.8"
        set(v) = prefs.edit().putString("dns_server", v).apply()
    fun isIpv4(s: String) = Regex("^((25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])\\.){3}(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])$").matches(s)
    /** On: Connect puts only this device on the VPN and shares nothing (the engine listens on this device only). Implies phoneVpn. */
    var deviceOnly: Boolean
        get() = prefs.getBoolean("device_only", false)
        set(v) = prefs.edit().putBoolean("device_only", v).apply()
    /** Off: Connect shares to other devices only. On (default): this phone or tablet is on the VPN too. */
    var phoneVpn: Boolean
        get() = prefs.getBoolean("phone_vpn", true)
        set(v) = prefs.edit().putBoolean("phone_vpn", v).apply()

    /** On (default): when the server passes nothing, hotspot clients are blocked until it works. Off: they keep the normal connection. */
    var blockOnFail: Boolean
        get() = prefs.getBoolean("block_on_fail", true)
        set(v) = prefs.edit().putBoolean("block_on_fail", v).apply()

    /** On (default): the connection is watched continuously (every 2.5 s) and restarted when it stalls; Wi-Fi and CPU stay awake while connected. */
    var keepHealthy: Boolean
        get() = prefs.getBoolean("keep_healthy", true)
        set(v) = prefs.edit().putBoolean("keep_healthy", v).apply()

    /** On (default): if the VPN was on when the device restarted or Routify was updated, it connects again by itself. */
    var reconnectAfterRestart: Boolean
        get() = prefs.getBoolean("reconnect_boot", true)
        set(v) = prefs.edit().putBoolean("reconnect_boot", v).apply()

    /** True after Connect worked, false after the user taps Disconnect. Decides whether to reconnect after a restart. */
    var wantConnected: Boolean
        get() = prefs.getBoolean("want_connected", false)
        set(v) = prefs.edit().putBoolean("want_connected", v).apply()

    fun networkIsUp() = networkUp()

    @Volatile private var lastServer: XrayServer? = null

    /**
     * Whether this session multiplexes. It starts as the server's own choice (on unless the link says mux=0) and is
     * turned off for the session only when the server fails a test with multiplexing on, so a server that does not
     * support it still connects. It is never written back to the saved server.
     */
    @Volatile private var muxForSession = true
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var cpuLock: android.os.PowerManager.WakeLock? = null

    @Suppress("DEPRECATION")
    private fun holdLocks() {
        try {
            if (wifiLock == null) wifiLock = app.getSystemService(android.net.wifi.WifiManager::class.java)
                .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "routify:conn").apply { setReferenceCounted(false) }
            if (cpuLock == null) cpuLock = app.getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "routify:conn").apply { setReferenceCounted(false) }
            wifiLock?.acquire(); cpuLock?.acquire()
            appendLog("Health: Wi-Fi and CPU locks held while connected")
        } catch (e: Throwable) { appendLog("Health: locks unavailable (${e.javaClass.simpleName})") }
    }

    private fun dropLocks() {
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Throwable) { }
        try { if (cpuLock?.isHeld == true) cpuLock?.release() } catch (_: Throwable) { }
    }

    /** True when Android reports any network with internet (Wi-Fi or mobile data). */
    private fun networkUp(): Boolean = try {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val c = cm.getNetworkCapabilities(cm.activeNetwork)
        c?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: Throwable) { true }

    @Volatile private var waitReason: String = ""
    @Volatile private var lastResolved: XrayServer? = null

    /**
     * Sends one plain WebSocket upgrade request (no id, no secrets) to the server and reports the HTTP status line, because Xray
     * only logs a wrong path or host at info level. Empty when the link is not WebSocket.
     */
    fun probeWs(): String = lastResolved?.let { probeWsFor(it) } ?: ""
    fun probeWsFor(s: XrayServer): String {
        if (s.network != "ws") return ""
        val path = s.path.ifEmpty { "/" }
        return try {
            val name = s.sni.ifEmpty { s.wsHost.ifEmpty { s.host } }
            val sock: java.net.Socket = java.net.Socket().apply { connect(java.net.InetSocketAddress(s.host, s.port), 6000); soTimeout = 6000 }
            val io: java.net.Socket = if (s.security == "tls") {
                val trustAll = object : javax.net.ssl.X509TrustManager {
                    override fun checkClientTrusted(c: Array<java.security.cert.X509Certificate>?, a: String?) {}
                    override fun checkServerTrusted(c: Array<java.security.cert.X509Certificate>?, a: String?) {}
                    override fun getAcceptedIssuers() = arrayOf<java.security.cert.X509Certificate>()
                }
                val ctx = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), null) }
                val ssl = ctx.socketFactory.createSocket(sock, name, s.port, true) as javax.net.ssl.SSLSocket
                ssl.sslParameters = ssl.sslParameters.apply {
                    if (!Regex("^[0-9.]+$").matches(name) && ':' !in name) serverNames = listOf(javax.net.ssl.SNIHostName(name))
                    applicationProtocols = arrayOf("http/1.1")
                }
                ssl.startHandshake(); ssl
            } else sock
            io.getOutputStream().write(("GET $path HTTP/1.1\r\nHost: ${s.wsHost.ifEmpty { name }}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray())
            io.getOutputStream().flush()
            val line = io.getInputStream().bufferedReader().readLine() ?: "no answer"
            io.close()
            "WebSocket check on path \"$path\": server answered \"${line.take(60)}\" (101 means the path is right)."
        } catch (e: Throwable) { "WebSocket check failed: ${e.javaClass.simpleName}" }
    }

    private var phoneProc: java.lang.Process? = null

    class TestResult(val label: String, val server: XrayServer, val ok: Boolean, val note: String, val kbps: Long = -1)
    private const val TEST_PORT = 1090
    @Volatile private var lastInfo = ""
    @Volatile private var lastKbps = -1L

    /** One trial: starts a temporary engine (as Routify, loopback only) with [v], sends a real web request through it, stops it. */
    private fun trial(v: XrayServer, lib: String, quick: Boolean = false): Pair<String, String> {
        val resolved = pinIfNeeded(resolve(v))
        val cfg = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("inbounds", JSONArray().put(JSONObject().put("tag", "t-in").put("port", TEST_PORT).put("listen", "127.0.0.1")
                .put("protocol", "socks").put("settings", JSONObject().put("udp", false).put("auth", "noauth"))))
            .put("outbounds", JSONArray().put(resolved.outbound(mark = false))).toString()
        File(dir, "test.json").writeText(cfg)
        File(dir, "test.log").delete()
        val pb = ProcessBuilder("/system/bin/sh", "-c", "exec ${quote(lib)} run -c ${quote(File(dir, "test.json").absolutePath)}")
            .directory(dir).redirectErrorStream(true).redirectOutput(File(dir, "test.log"))
        pb.environment()["XRAY_LOCATION_ASSET"] = dir.absolutePath
        val proc = pb.start()
        try {
            Thread.sleep(1500)
            val bad = if (!proc.isAlive) "the engine did not start" else {
                var b = PhoneVpn.serverCheck(TEST_PORT)
                if (b.startsWith("test connection failed")) { Thread.sleep(1500); b = PhoneVpn.serverCheck(TEST_PORT) }
                b
            }
            if (bad.isNotEmpty()) return bad to logExcerpt("test.log")
            val inf1 = StringBuilder(); val inf2 = StringBuilder()
            // Quick trials are the ones Connect runs in the background: keep each one short so a dead server cannot
            // hold the page for half a minute.
            val dom = PhoneVpn.socksFetch(TEST_PORT, "connectivitycheck.gstatic.com", "/generate_204", 1, inf1,
                if (quick) 10_000 else 30_000)
            if (quick) { lastInfo = "by name ${if (dom.isEmpty()) "OK" else "FAILED ($dom)"}"; return (if (dom.isNotEmpty()) "web request by name failed: $dom" else "") to logExcerpt("test.log") }
            val big = PhoneVpn.socksFetch(TEST_PORT, "speed.cloudflare.com", "/__down?bytes=100000", 30000, inf2, 45000)
            lastInfo = "by name ${if (dom.isEmpty()) "OK" else "FAILED ($dom)"}; download of 30 KB ${if (big.isEmpty()) "OK" else "FAILED ($big)"} ($inf2)"
            lastKbps = Regex("= (\\d+) kbps").find(inf2)?.groupValues?.get(1)?.toLongOrNull() ?: -1
            return (if (dom.isNotEmpty()) "web request by name failed: $dom" else if (big.isNotEmpty()) "the download stalled: $big" else "") to logExcerpt("test.log")
        } finally {
            try { proc.destroyForcibly() } catch (_: Throwable) { }
            File(dir, "test.json").delete()
        }
    }

    /** Reads the ALPN list out of a captured TLS ClientHello ("none" when absent or unreadable). */
    private fun helloAlpn(b: ByteArray, n: Int): String {
        try {
            fun u8(i: Int) = b[i].toInt() and 255
            fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
            if (n < 50 || u8(0) != 0x16 || u8(5) != 1) return "unknown"
            var i = 9 + 2 + 32
            i += 1 + u8(i)
            i += 2 + u16(i)
            i += 1 + u8(i)
            val end = minOf(n, i + 2 + u16(i)); i += 2
            while (i + 4 <= end) {
                val t = u16(i); val l = u16(i + 2)
                if (t == 0x10) {
                    var j = i + 6; val e = i + 4 + l; val out = mutableListOf<String>()
                    while (j < e && j < n) { val k = u8(j); out += String(b, j + 1, k, Charsets.ISO_8859_1); j += 1 + k }
                    return out.joinToString(",").ifEmpty { "none" }
                }
                i += 4 + l
            }
            return "none"
        } catch (_: Throwable) { return "unknown" }
    }

    /**
     * Sends nothing to the real server: points the engine at a local listener and measures the first TLS message (ClientHello) the
     * engine would send with these settings. Carriers that zero-rate by server name read it from the first network packet, and a hello
     * bigger than about 1300 bytes is split over two packets, so they may never see the name.
     */
    private fun helloInfo(v: XrayServer, lib: String): String {
        val ss = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val local = XrayServer(protocol = v.protocol, name = "", host = "127.0.0.1", port = ss.localPort, id = v.id, network = "ws", security = "tls",
            sni = v.sni.ifEmpty { v.wsHost }, wsHost = v.wsHost, path = v.path, fingerprint = v.fingerprint, alpn = v.alpn)
        val cfg = JSONObject()
            .put("log", JSONObject().put("loglevel", "none"))
            .put("inbounds", JSONArray().put(JSONObject().put("tag", "h-in").put("port", TEST_PORT).put("listen", "127.0.0.1")
                .put("protocol", "socks").put("settings", JSONObject().put("udp", false).put("auth", "noauth"))))
            .put("outbounds", JSONArray().put(local.outbound(mark = false))).toString()
        File(dir, "hello.json").writeText(cfg)
        val pb = ProcessBuilder("/system/bin/sh", "-c", "exec ${quote(lib)} run -c ${quote(File(dir, "hello.json").absolutePath)}")
            .directory(dir).redirectErrorStream(true).redirectOutput(File(dir, "hello.log"))
        pb.environment()["XRAY_LOCATION_ASSET"] = dir.absolutePath
        val proc = pb.start()
        try {
            Thread.sleep(1200)
            val t = Thread { try { PhoneVpn.socksFetch(TEST_PORT, "connectivitycheck.gstatic.com", "/generate_204", 1, StringBuilder(), 2500) } catch (_: Throwable) { } }
            t.start()
            ss.soTimeout = 4000
            ss.accept().use { c ->
                c.soTimeout = 1500
                val buf = ByteArray(16384); var n = 0
                try { while (n < buf.size) { val k = c.getInputStream().read(buf, n, buf.size - n); if (k < 0) break; n += k } } catch (_: java.net.SocketTimeoutException) { }
                val total = if (n >= 5 && buf[0].toInt() == 0x16) ((buf[3].toInt() and 255) shl 8 or (buf[4].toInt() and 255)) + 5 else n
                val name = local.sni
                val seen = name.isNotEmpty() && String(buf, 0, n, Charsets.ISO_8859_1).contains(name)
                return "first TLS message $total bytes, " + (if (total <= 1300) "fits in one packet" else "does NOT fit in one packet (split in two or more)") + (if (seen) ", name $name visible" else "") + ", ALPN offered: " + helloAlpn(buf, n)
            }
        } catch (e: Throwable) { return "could not measure (${e.javaClass.simpleName})" }
        finally { try { proc.destroyForcibly() } catch (_: Throwable) { }; try { ss.close() } catch (_: Throwable) { }; File(dir, "hello.json").delete() }
    }

    /**
     * Tries the saved server as it is, then with multiplexing, ALPN and fingerprint changed one by one, and reports which pass a real
     * request. Nothing is saved. Lines go to [onLine] as they are known.
     */
    suspend fun connectionTest(base: XrayServer, onLine: (String) -> Unit): List<TestResult> = withContext(Dispatchers.IO) {
        val out = mutableListOf<TestResult>()
        val lib = prepareBinary()
        if (lib == null) { onLine("Xray engine missing from this build"); return@withContext out }
        fun say(t: String) { val r = be.mygod.vpnhotspot.util.AppLog.redact(t); appendLog("Test: $r"); onLine(r) }
        say("Server: ${base.describe()}")
        val r0 = try { resolve(base) } catch (_: Throwable) { base }
        say("Server name resolves to ${r0.host}${if (r0.hostName.isNotEmpty()) " (from ${r0.hostName})" else ""}")
        val t0 = System.currentTimeMillis()
        try {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(r0.host, r0.port), 8000) }
            say("TCP connection to the server port: OK (${System.currentTimeMillis() - t0} ms)")
        } catch (e: Throwable) { say("TCP connection to the server port: FAILED (${e.javaClass.simpleName}). Check the address, the port and the network.") }
        val ws = probeWsFor(r0)
        if (ws.isNotEmpty()) say(ws)
        for ((nm, u) in listOf("ea.com" to "https://www.ea.com/", "a normal site (example.com)" to "https://example.com/", "a large file (speed.cloudflare.com)" to "https://speed.cloudflare.com/__down?bytes=400000")) {
            val k = PhoneVpn.directKbps(u)
            say("Direct, without the server: $nm " + (if (k >= 0) "$k kbps" else "could not be loaded") + " (the page size limits the speed of small pages)")
        }
        if (base.security == "tls") {
            for (fp in listOf("go", "chrome", "firefox", "android", "ios")) {
                if (base.network != "ws") continue
                say("Hello size, fingerprint $fp${if (fp == base.fingerprint.ifEmpty { "android" }) " (used now)" else ""}: ${try { helloInfo(base.copy(fingerprint = fp), lib) } catch (e: Throwable) { "error" }}")
            }
        }
        val variants = mutableListOf<Pair<String, XrayServer>>()
        variants += "as saved" to base
        if (base.mux) variants += "multiplexing off" to base.copy(mux = false)
        if (base.network == "ws" && base.security == "tls") {
            if (base.alpn != "http/1.1") variants += "ALPN http/1.1" to base.copy(alpn = "http/1.1")
            if (base.fingerprint != "chrome") variants += "fingerprint chrome" to base.copy(fingerprint = "chrome")
            if (base.fingerprint != "go") variants += "fingerprint go (Xray plain hello)" to base.copy(fingerprint = "go")
            if (base.mux) variants += "multiplexing off + fingerprint chrome" to base.copy(mux = false, fingerprint = "chrome")
            if (base.mux) variants += "multiplexing off + ALPN http/1.1" to base.copy(mux = false, alpn = "http/1.1")
            variants += "ALPN http/1.1 + fingerprint chrome" to base.copy(alpn = "http/1.1", fingerprint = "chrome")
            for (fp in listOf("android", "ios", "firefox", "safari", "randomized")) if (base.fingerprint.ifEmpty { "android" } != fp) variants += "fingerprint $fp" to base.copy(fingerprint = fp)
            val srvName = base.hostName.ifEmpty { base.host }
            if (base.sni.isNotEmpty() && base.wsHost.isNotEmpty() && !base.sni.equals(base.wsHost, true)) variants += "Host header = SNI (${base.sni})" to base.copy(wsHost = base.sni)
            if (base.sni.isNotEmpty() && !base.sni.equals(srvName, true)) variants += "SNI = server name, Host header as saved" to base.copy(sni = srvName)
        }
        for ((label, v) in variants) {
            say("Trying: $label ...")
            lastInfo = ""
            val (bad, excerpt) = try { trial(v, lib) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { "error ${e.javaClass.simpleName}" to "" }
            out += TestResult(label, v, bad.isEmpty(), bad, lastKbps)
            say(if (bad.isEmpty()) "  WORKS: $lastInfo" + (if (lastKbps in 0..60) ". Data flows, but slowly (${lastKbps} kbps): a throttled line or a slow server, not a wrong setting." else "") else "  FAILS: $bad. $lastInfo $excerpt")
        }
        val pass = out.filter { it.ok }
        val top = pass.maxByOrNull { it.kbps }
        say(when {
            pass.isEmpty() -> "Result: no setting got 30 KB through. Compare with this phone's own line speed above: if the phone's own line is also very slow, the line is throttled and this test cannot judge the settings. Otherwise the server or the network is blocking it (wrong ID, blocked address, or data package)."
            out.first().ok && (top == null || top === out.first() || top.kbps <= out.first().kbps * 3 / 2) -> "Result: the saved settings work in this test. The problem is elsewhere (see the other log lines)."
            out.first().ok -> "Result: the saved settings work (${out.first().kbps} kbps), but \"${top!!.label}\" is faster (${top.kbps} kbps). Tap Use this setting."
            else -> "Result: the saved settings fail, but \"${top!!.label}\" works and is the fastest (${top.kbps} kbps). Tap Use this setting."
        })
        out
    }

    /**
     * Before connecting: sends a real request through the saved settings. If that gets no data back, tries multiplexing off, ALPN and
     * fingerprint changes and returns the first variant that works (the caller saves it). Returns [server] unchanged when it already works
     * or when nothing works.
     *
     * The whole check is capped: a dead server used to make Connect sit there for minutes with nothing on screen. A
     * link that passed the check in the last few hours skips it entirely, so reconnecting is instant.
     */
    suspend fun autoFix(server: XrayServer): XrayServer = withContext(Dispatchers.IO) {
        try {
            if (recentlyVerified(server)) return@withContext server
            val lib = prepareBinary() ?: return@withContext server
            _message.value = "Checking the server..."
            val began = android.os.SystemClock.elapsedRealtime()
            val list = mutableListOf<Pair<String, XrayServer>>("as saved" to server)
            if (server.network == "ws" && server.security == "tls" && server.alpn != "http/1.1") list += "ALPN http/1.1" to server.copy(alpn = "http/1.1")
            if (server.mux) list += "multiplexing off" to server.copy(mux = false)
            if (server.network == "ws" && server.security == "tls") {
                if (server.alpn != "http/1.1") list += "ALPN http/1.1, multiplexing off" to server.copy(alpn = "http/1.1", mux = false)
                if (server.fingerprint != "chrome") list += "fingerprint chrome" to server.copy(fingerprint = "chrome", mux = false)
                list += "fingerprint go" to server.copy(fingerprint = "go", mux = false)
            }
            for ((label, v) in list) {
                if (android.os.SystemClock.elapsedRealtime() - began > AUTOFIX_BUDGET_MS) {
                    appendLog("Auto-check: no time left, connecting with the saved settings")
                    break
                }
                lastInfo = ""
                val (bad, _) = try { trial(v, lib, quick = true) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { "error ${e.javaClass.simpleName}" to "" }
                if (bad.isEmpty()) {
                    markVerified(v)
                    if (label != "as saved") appendLog("Auto-check: the saved settings got no data back, but \"$label\" works. Using and saving it.")
                    else appendLog("Auto-check: the saved settings work.")
                    return@withContext v
                }
                appendLog("Auto-check: $label failed: ${be.mygod.vpnhotspot.util.AppLog.redact(bad)}")
            }
            appendLog("Auto-check: no setting got data back. Connecting with the saved settings anyway.")
            server
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { server }
    }

    /** How long the pre-connect server check may take in total before Connect stops waiting for it. */
    private const val AUTOFIX_BUDGET_MS = 35_000L
    /** A link that passed the check this recently is trusted, so Connect does not check it again. */
    private const val AUTOFIX_TRUST_MS = 6 * 60 * 60 * 1000L

    private fun verifiedKey(server: XrayServer) = "verified:" + Integer.toHexString(server.toLink().hashCode())

    private fun recentlyVerified(server: XrayServer) = try {
        System.currentTimeMillis() - prefs.getLong(verifiedKey(server), 0L) < AUTOFIX_TRUST_MS
    } catch (_: Throwable) { false }

    private fun markVerified(server: XrayServer) = try {
        prefs.edit().putLong(verifiedKey(server), System.currentTimeMillis()).apply()
    } catch (_: Throwable) { }

    /** Last error lines of an Xray log, with ids and links hidden, for the error log. */
    fun logExcerpt(name: String): String = try {
        File(dir, name).takeIf { it.exists() }?.readText()?.takeLast(6000)?.lines()
            ?.filter { "[Error]" in it || "failed" in it.lowercase() }?.takeLast(3)
            ?.joinToString(" | ") { redact(it.substringAfter("] ", it)).takeLast(260) } ?: ""
    } catch (_: Throwable) { "" }

    /**
     * Engine for this device's own traffic. Proxy mode already has one on SOCKS 1080; in root mode the sharing engine runs
     * as root, so this device gets its own engine that runs as Routify (which the VPN skips, so there is no loop).
     * Returns the local SOCKS port, or null when the engine did not start.
     */
    suspend fun startPhoneEngine(server: XrayServer): Int? {
        try {
            if (proxyProc?.isAlive == true) return SOCKS_PORT
            val lib = withContext(Dispatchers.IO) { prepareBinary() } ?: return null
            stopPhoneEngine()
            val resolved = withContext(Dispatchers.IO) { pinIfNeeded(resolve(server)) }
            lastResolved = resolved
            return withContext(Dispatchers.IO) {
                File(dir, "phone.json").writeText(config(resolved, proxy = true, phone = true))
                val pb = ProcessBuilder("/system/bin/sh", "-c",
                    "echo \$\$ > ${quote(File(dir, "phone.pid").absolutePath)}; exec ${quote(lib)} run -c ${quote(File(dir, "phone.json").absolutePath)}")
                    .directory(dir).redirectErrorStream(true).redirectOutput(File(dir, "phone.log"))
                pb.environment()["XRAY_LOCATION_ASSET"] = dir.absolutePath
                phoneProc = pb.start()
                Thread.sleep(1200)
                if (phoneProc?.isAlive == true) PHONE_PORT else null
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            appendLog("Phone engine: ${e.javaClass.simpleName}")
            return null
        }
    }

    fun stopPhoneEngine() {
        try { phoneProc?.destroy() } catch (_: Throwable) { }
        phoneProc = null
        try {
            File(dir, "phone.pid").takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()?.let {
                if (try { File("/proc/$it/cmdline").readText().contains("libxray") } catch (_: Throwable) { false }) android.os.Process.killProcess(it)
            }
            File(dir, "phone.pid").delete()
        } catch (_: Throwable) { }
    }

    /** Xray log level: warning, info or debug. */
    var logLevel: String
        get() = prefs.getString("log_level", null)?.takeIf { it in LOG_LEVELS } ?: "warning"
        set(v) = prefs.edit().putString("log_level", v).apply()
    val LOG_LEVELS = listOf("warning", "info", "debug")

    private fun config(server: XrayServer, proxy: Boolean = false, phone: Boolean = false): String {
        val inbounds = JSONArray()
        if (phone) {
            inbounds.put(JSONObject().put("tag", "socks-in").put("port", PHONE_PORT).put("listen", "127.0.0.1")
                .put("protocol", "socks").put("settings", JSONObject().put("udp", true).put("auth", "noauth")))
        } else if (proxy) {
            inbounds.put(JSONObject().put("tag", "http-in").put("port", HTTP_PORT).put("listen", if (deviceOnly) "127.0.0.1" else "0.0.0.0")
                .put("protocol", "http").put("settings", JSONObject()))
            inbounds.put(JSONObject().put("tag", "socks-in").put("port", SOCKS_PORT).put("listen", if (deviceOnly) "127.0.0.1" else "0.0.0.0")
                .put("protocol", "socks").put("settings", JSONObject().put("udp", true).put("auth", "noauth")))
        } else {
            inbounds
            .put(JSONObject().put("tag", "check-in").put("port", CHECK_PORT).put("listen", "127.0.0.1")
                .put("protocol", "socks").put("settings", JSONObject().put("udp", false).put("auth", "noauth")))
            .put(JSONObject().put("tag", "tcp-in").put("port", TCP_PORT).put("listen", "0.0.0.0")
                .put("protocol", "dokodemo-door")
                .put("settings", JSONObject().put("network", "tcp").put("followRedirect", true))
                .put("streamSettings", JSONObject().put("sockopt", JSONObject().put("tproxy", "redirect"))))
            .put(JSONObject().put("tag", "dns-in").put("port", DNS_PORT).put("listen", "0.0.0.0")
                .put("protocol", "dokodemo-door")
                .put("settings", JSONObject().put("address", dnsServer).put("port", 53).put("network", "tcp,udp")))
            .put(JSONObject().put("tag", "udp-in").put("port", UDP_PORT).put("listen", "0.0.0.0")
                .put("protocol", "dokodemo-door")
                .put("settings", JSONObject().put("network", "udp").put("followRedirect", true))
                .put("streamSettings", JSONObject().put("sockopt", JSONObject().put("tproxy", "tproxy"))))
        }
        return JSONObject()
            .put("log", JSONObject().put("loglevel", logLevel))
            .put("inbounds", inbounds)
            .put("outbounds", JSONArray().put(server.outbound(mark = !proxy && !phone, muxEnabled = muxForSession && server.mux)))
            .toString()
    }


    /** Xray ships as a real native library (libxray.so) that Android extracts into the app's native-lib folder. */
    private fun prepareBinary(): String? {
        val f = File(app.applicationInfo.nativeLibraryDir, "libxray.so")
        return f.takeIf { it.exists() }?.absolutePath
    }

    /** Go's resolver has no resolv.conf on Android, so resolve the server name here and keep the name for SNI and Host. */
    private fun resolve(s: XrayServer): XrayServer {
        if (Regex("^[0-9.]+$").matches(s.host) || ':' in s.host) return s
        val ip = try {
            java.net.InetAddress.getAllByName(s.host).firstOrNull { it is java.net.Inet4Address }?.hostAddress
        } catch (_: Exception) { null } ?: return s
        val name = s.sni.ifEmpty { s.wsHost.ifEmpty { s.host } }
        return s.copy(
            host = ip,
            hostName = s.host,
            sni = if (s.security != "none") name else s.sni,
            wsHost = if (s.network == "ws" && s.wsHost.isEmpty()) s.host else s.wsHost,
        )
    }


    /**
     * Xray 26 removed "allowInsecure". When the user allows untrusted certificates, read the certificate the server shows
     * right now and pin it by its SHA-256 hash. That accepts an expired or self-made certificate, but only that exact one.
     */
    private fun pinIfNeeded(s: XrayServer): XrayServer {
        val tlsName = s.sni.ifEmpty { s.wsHost.ifEmpty { s.host } }
        // Links often set sni= (and a Host header) to a different name than the server's own, while the server shows
        // its own certificate. When the certificate is valid for the server's real name, pin it automatically.
        val auto = !(s.insecure || allowInsecure) && s.hostName.isNotEmpty() && !tlsName.equals(s.hostName, true)
        if (s.security != "tls" || s.pin.isNotEmpty() || !(s.insecure || allowInsecure || auto)) return s
        return try {
            val trustAll = object : javax.net.ssl.X509TrustManager {
                override fun checkClientTrusted(c: Array<java.security.cert.X509Certificate>?, a: String?) {}
                override fun checkServerTrusted(c: Array<java.security.cert.X509Certificate>?, a: String?) {}
                override fun getAcceptedIssuers() = arrayOf<java.security.cert.X509Certificate>()
            }
            val ctx = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), null) }
            val name = s.sni.ifEmpty { s.wsHost.ifEmpty { s.host } }
            val raw = java.net.Socket()
            raw.connect(java.net.InetSocketAddress(s.host, s.port), 20000)
            raw.soTimeout = 20000
            val ssl = ctx.socketFactory.createSocket(raw, name, s.port, true) as javax.net.ssl.SSLSocket
            ssl.sslParameters = ssl.sslParameters.apply {
                if (!Regex("^[0-9.]+$").matches(name) && ':' !in name) serverNames = listOf(javax.net.ssl.SNIHostName(name))
            }
            ssl.startHandshake()
            val chain = ssl.session.peerCertificates
            val leaf = chain[0].encoded
            ssl.close()
            if (auto) {
                val x = chain[0] as java.security.cert.X509Certificate
                if (!certMatches(x, s.hostName)) {
                    appendLog("The server's certificate is not valid for ${s.hostName} either, so strict checking stays on. If you trust this server, turn on Settings > Allow untrusted server certificate.")
                    return s
                }
                val trusted = try {
                    val f = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
                    f.init(null as java.security.KeyStore?)
                    f.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
                        .checkServerTrusted(chain.map { it as java.security.cert.X509Certificate }.toTypedArray(), "RSA")
                    true
                } catch (_: Throwable) { false }
                appendLog("The link's name (sni=$tlsName) differs from the server name ${s.hostName}. The certificate is valid for ${s.hostName}" +
                    (if (trusted) " and trusted by Android" else " but its issuer is not in Android's trust list") + ", so Routify accepts exactly this certificate.")
            }
            val hex = java.security.MessageDigest.getInstance("SHA-256").digest(leaf).joinToString("") { "%02x".format(it) }
            appendLog("Untrusted certificates allowed: pinned the server certificate (${hex.take(12)}...)")
            prefs.edit().putString("pin:${s.host}:${s.port}:$tlsName", hex).apply()
            s.copy(pin = hex)
        } catch (e: Throwable) {
            val cached = prefs.getString("pin:${s.host}:${s.port}:$tlsName", null)
            if (cached != null) {
                appendLog("Could not read the server certificate now (${e.javaClass.simpleName}, slow line?). Using the certificate pinned earlier for this server.")
                s.copy(pin = cached)
            } else {
                appendLog("Could not read the server certificate to pin it: ${e.javaClass.simpleName}")
                s
            }
        }
    }

    /** True when the certificate lists [host] (exact or one-level wildcard) as a DNS name, or has it as CN when it lists no names. */
    private fun certMatches(c: java.security.cert.X509Certificate, host: String): Boolean {
        val names = try { c.subjectAlternativeNames?.filter { it[0] == 2 }?.map { it[1].toString() } } catch (_: Throwable) { null } ?: emptyList()
        val list = names.ifEmpty { listOfNotNull(Regex("CN=([^,]+)").find(c.subjectX500Principal.name)?.groupValues?.get(1)) }
        return list.any { n -> n.equals(host, true) || (n.startsWith("*.") && host.substringAfter('.', "").equals(n.drop(2), true)) }
    }

    private fun linker() = if (Process.is64Bit()) "/system/bin/linker64" else "/system/bin/linker"

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** "auto" picks transparent mode when root works and proxy mode otherwise. */
    var mode: String
        get() = prefs.getString("mode", null)?.takeIf { it in listOf("auto", "transparent", "proxy") } ?: "auto"
        set(v) = prefs.edit().putString("mode", v).apply()

    val rootAvailable: StateFlow<Boolean?> get() = _root
    private val _root = MutableStateFlow<Boolean?>(null)

    suspend fun detectRoot() {
        if (_root.value != null) return
        _root.value = try {
            RootManager.use { it.execute(RunShell("id")) }
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            false
        }
    }

    /** True when the local proxy mode is used (manual choice, or auto without root). */
    fun useProxy(): Boolean = deviceOnly || mode == "proxy" || (mode == "auto" && _root.value != true)

    private var proxyProc: java.lang.Process? = null

    /** IPv4 addresses of hotspot-like interfaces, where connected devices can reach the proxy. */
    fun hotspotAddresses(): List<String> = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && Regex("^(ap|wlan|swlan|softap|rndis|bt-pan|eth)\\d*.*").matches(it.name) }
            .flatMap { n -> n.inetAddresses.toList().filterIsInstance<java.net.Inet4Address>().filter { it.isSiteLocalAddress }
                .map { it.hostAddress ?: "" } }
            .filter { it.isNotEmpty() }
    } catch (_: Throwable) { emptyList() }

    /**
     * Interfaces that share the internet with other devices, found from the system. The tethering list can miss
     * the Wi-Fi repeater (Wi-Fi Direct group) on some tablets, so root mode also looks for them here.
     */
    fun detectSharingIfaces(): List<String> = try {
        val upstream = try {
            File("/proc/net/route").readLines().drop(1).map { it.split('\t') }
                .filter { it.size > 8 && it[1] == "00000000" && it[7] == "00000000" }.map { it[0] }.toSet()
        } catch (_: Throwable) { emptySet() }
        val name = Regex("^(ap[0-9]*|swlan[0-9]*|softap[0-9]*|p2p[-0-9a-z]*|wlan[1-9][0-9]*|rndis[0-9]*|usb[0-9]*|bt-pan|eth[0-9]*)$")
        java.net.NetworkInterface.getNetworkInterfaces().toList().filter { i ->
            i.isUp && !i.isLoopback && name.matches(i.name) && i.name !in upstream &&
                i.interfaceAddresses.any { a ->
                    val ad = a.address
                    ad is java.net.Inet4Address && (ad.isSiteLocalAddress)
                }
        }.map { it.name }
    } catch (_: Throwable) { emptyList() }

    /** Proxy mode: no root needed. Connected devices set an HTTP proxy in their Wi-Fi settings. */
    suspend fun startProxy(server: XrayServer) {
        try {
            val lib = withContext(Dispatchers.IO) { prepareBinary() }
            if (lib == null) { _message.value = "Xray engine missing from this build"; return }
            _message.value = "Starting..."
            stopProxyProcess()
            val resolved = withContext(Dispatchers.IO) { pinIfNeeded(resolve(server)) }
            lastResolved = resolved
            appendLog("Link: ${server.describe()} | used: TLS name=${resolved.sni.ifEmpty { resolved.wsHost.ifEmpty { resolved.host } }} hostHeader=${resolved.wsHost} address=${resolved.host}")
            withContext(Dispatchers.IO) {
                File(dir, "config.json").writeText(config(resolved, proxy = true))
                val pb = ProcessBuilder("/system/bin/sh", "-c",
                    "echo \$\$ > ${quote(File(dir, "proxy.pid").absolutePath)}; exec ${quote(lib)} run -c ${quote(File(dir, "config.json").absolutePath)}")
                    .directory(dir).redirectErrorStream(true).redirectOutput(File(dir, "xray.log"))
                pb.environment()["XRAY_LOCATION_ASSET"] = dir.absolutePath
                proxyProc = pb.start()
                Thread.sleep(1200)
            }
            lastServer = server
            val p = proxyProc
            if (p == null || !p.isAlive) {
                val log = File(dir, "xray.log").takeIf { it.exists() }?.readText()?.takeLast(300) ?: ""
                _running.value = false
                _message.value = "Failed to start. " + redact(log)
                appendLog("Proxy start failed: $log")
            } else {
                File(dir, "state").writeText("proxy")
                _running.value = true
                try { be.mygod.vpnhotspot.limits.LimitsEnforcer.ensureRunning() } catch (_: Throwable) { }
                _message.value = if (deviceOnly) "Starting (this device only)" else "Proxy on (HTTP $HTTP_PORT, SOCKS $SOCKS_PORT)"
                try { XrayService.start() } catch (e: Throwable) { appendLog("Background notification: ${e.javaClass.simpleName}") }
                startWatcher()
                if (muxForSession) {
                    // A server that does not multiplex looks connected and passes nothing, so one small request through
                    // the tunnel settles it. If it fails, this session uses one connection per app instead; nothing is
                    // saved, so the server's own setting stays exactly as it is.
                    val bad = withContext(Dispatchers.IO) { PhoneVpn.serverCheck(SOCKS_PORT) }
                    if (bad.isNotEmpty()) {
                        appendLog("Multiplexing: the server did not pass a test with it on ($bad). Using one connection per app for this session.")
                        muxForSession = false
                        restartProxyEngine(resolved)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            fail("Connect failed", e)
        }
    }


    /** Starts the proxy engine again with the current session settings; used when a server rejects multiplexing. */
    private suspend fun restartProxyEngine(server: XrayServer) {
        try {
            withContext(Dispatchers.IO) {
                val lib = prepareBinary() ?: return@withContext
                stopProxyProcess()
                File(dir, "config.json").writeText(config(server, proxy = true))
                val pb = ProcessBuilder("/system/bin/sh", "-c",
                    "echo \$\$ > ${quote(File(dir, "proxy.pid").absolutePath)}; exec ${quote(lib)} run -c ${quote(File(dir, "config.json").absolutePath)}")
                    .directory(dir).redirectErrorStream(true).redirectOutput(File(dir, "xray.log"))
                pb.environment()["XRAY_LOCATION_ASSET"] = dir.absolutePath
                proxyProc = pb.start()
                Thread.sleep(1200)
            }
            try { XrayService.start() } catch (_: Throwable) { }
            val again = withContext(Dispatchers.IO) { PhoneVpn.serverCheck(SOCKS_PORT) }
            appendLog(if (again.isEmpty()) "Multiplexing off: the server passes traffic again"
                else "Still failing without multiplexing: $again")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) { appendLog("Restart without multiplexing failed (${e.javaClass.simpleName})") }
    }

    /** Turns the last Xray errors into one short, plain sentence, or null when the log looks fine. */
    fun diagnose(log: String): String? {
        val errs = log.lines().filter { "[Error]" in it }.takeLast(8).joinToString("\n").lowercase()
        if (errs.isEmpty()) return null
        return when {
            "certificate has expired" in errs -> "the server's security certificate has expired. Renew it, use a new link, or (own server only) turn on Settings > Allow untrusted server certificate."
            "certificate is valid for" in errs -> {
                val m = Regex("certificate is valid for (.+?),? not ([^\\s\\]]+)").find(errs)
                if (m != null) "the server's certificate is for \"${m.groupValues[1]}\" but Routify asked for \"${m.groupValues[2]}\". If that name is wrong, check sni= and host= in the link."
                else "the server's security certificate is not valid for this name."
            }
            "unknown authority" in errs -> "the server's certificate is not trusted (self-made or incomplete chain). Use a new link, or (own server only) turn on Settings > Allow untrusted server certificate."
            "x509" in errs -> "the server's security certificate is not valid for this name."
            "no such host" in errs || "lookup" in errs && "fail" in errs -> "the server name could not be found. Check your internet connection and the link."
            "connection refused" in errs -> "the server refused the connection (wrong port, or the server is down)."
            "timeout" in errs || "timed out" in errs -> "the server did not answer in time."
            "bad handshake" in errs -> "the server rejected the web request. Check the path and host in the link."
            "invalid user" in errs || "invalid request user" in errs || "unauthorized" in errs -> "the server does not accept this ID. Check the link."
            else -> "the server connection is failing. See the Error log."
        }
    }

    /** On by default (his choice). When on, Xray accepts expired or untrusted server certificates (less safe). */
    var allowInsecure: Boolean
        get() = prefs.getBoolean("allow_insecure", true)
        set(v) = prefs.edit().putBoolean("allow_insecure", v).apply()

    @Volatile private var watching = false
    @Volatile private var lastProblem: String? = null

    /** Bytes this phone has moved in total, or -1 when Android does not report it. Only used to tell a busy link from a dead one. */
    private fun totalMoved(): Long = try {
        val rx = android.net.TrafficStats.getTotalRxBytes()
        val tx = android.net.TrafficStats.getTotalTxBytes()
        if (rx < 0 || tx < 0) -1L else rx + tx
    } catch (_: Throwable) { -1L }

    /** While connected, watches Xray's log so a broken server shows a clear message instead of a silent "on". */
    fun startWatcher() {
        if (watching) return
        watching = true
        lastProblem = null
        Thread {
            if (keepHealthy) holdLocks()
            try {
                var tick = 0
                var fails = 0
                var paused = false
                val health = HealthGate()
                // The last five samples of this phone's total traffic, one per tick, so "did anything move in the last
                // ten seconds" can be answered without trusting one small test request.
                val traffic = ArrayDeque<Long>()
                var busyLogged = false
                fun movedLast10s(): Long {
                    if (traffic.size < 5) return -1L
                    val first = traffic.first(); val last = traffic.last()
                    return if (first < 0 || last < 0) -1L else last - first
                }
                val restartTimes = ArrayDeque<Long>()
                var lastNetUp = true
                var conntrackFull = false
                fun restarts() = try { File(dir, "restarts").takeIf { it.exists() }?.readLines()?.size ?: 0 } catch (_: Throwable) { 0 }
                var seenRestarts = restarts()
                while (_running.value) {
                    Thread.sleep(2500)
                    tick++
                    traffic.addLast(totalMoved())
                    while (traffic.size > 5) traffic.removeFirst()
                    val moved = movedLast10s()
                    val busy = moved >= HealthGate.DEFAULT_BUSY_BYTES
                    if (busy && !busyLogged) {
                        busyLogged = true
                        appendLog("Health: the tunnel is carrying data (${moved / 1024} KB in the last 10 s), so a slow check is not a failure and nothing is restarted")
                    } else if (!busy && busyLogged) {
                        busyLogged = false
                        appendLog("Health: traffic stopped, checking the tunnel again")
                    }
                    val rs = restarts()
                    // Nothing else in root mode notices the upstream link going away, and every device losing the internet
                    // for a few seconds is either that or the tablet's connection table filling up, so both are logged.
                    val netUp = networkUp()
                    if (netUp != lastNetUp) {
                        lastNetUp = netUp
                        appendLog(if (netUp) "Link: the internet connection is back" else "Link: the internet connection went away")
                    }
                    if (tick % 4 == 0) try {
                        val count = File("/proc/sys/net/netfilter/nf_conntrack_count").readText().trim().toIntOrNull()
                        val max = File("/proc/sys/net/netfilter/nf_conntrack_max").readText().trim().toIntOrNull()
                        if (count != null && max != null) {
                            if (count * 10 >= max * 8 && !conntrackFull) {
                                conntrackFull = true
                                appendLog("Link: the connection table is nearly full ($count of $max), new connections are dropped")
                            } else if (count * 10 < max * 6) conntrackFull = false
                        }
                    } catch (_: Throwable) { }
                    if (rs > seenRestarts) {
                        appendLog("Xray stopped by itself and was restarted automatically (restart $rs). ${logExcerpt("xray.log")}")
                        seenRestarts = rs
                    }
                    if (tick % 12 == 0 && !blockOnFail) {
                        // A busy link is not a dead server: this device stays on the VPN while data is moving.
                        try { PhoneVpn.failover(busy) } catch (_: Throwable) { }
                    }
                    if (tick % 12 == 0 && !blockOnFail) {
                        val st = try { File(dir, "state").readText().trim() } catch (_: Throwable) { "" }
                        // Same rule as the health check below: while the tunnel carries a download, one slow test is
                        // not an outage, so other devices are not taken off the VPN in the middle of a download.
                        if (st == "waiting" || (st == "running" && !busy)) {
                            val bad = PhoneVpn.serverCheck(CHECK_PORT)
                            if (st == "waiting" && bad.isEmpty()) {
                                kotlinx.coroutines.runBlocking { applyRules(true) }
                                waitReason = ""; fails = 0
                                appendLog("Server answers again: other devices are now on the VPN")
                                refresh()
                            } else if (st == "running") {
                                fails = if (bad.isEmpty()) 0 else fails + 1
                                if (fails >= 2) {
                                    kotlinx.coroutines.runBlocking { applyRules(false) }
                                    waitReason = bad; fails = 0
                                    appendLog("Server stopped answering: $bad. Other devices use the normal connection again. ${logExcerpt("xray.log")}")
                                    refresh()
                                }
                            } else if (bad != waitReason) { waitReason = bad; refresh() }
                        } else if (st == "running") fails = 0
                    }
                    // Every 10 s, and only while the tunnel is quiet: during a download the link is full and a small
                    // test request can take longer than its own timeout, which says nothing about the tunnel. Restarting
                    // on that is what cut a working connection for a few seconds.
                    if (keepHealthy && tick % 4 == 0 && !busy &&
                            try { File(dir, "state").readText().trim() } catch (_: Throwable) { "" } == "proxy") {
                        if (!networkUp()) {
                            if (!paused) { paused = true; appendLog("Health: no network, checks paused until it is back") }
                            health.reset()
                        } else {
                            if (paused) { paused = false; appendLog("Health: network is back, checking again") }
                            val dead = proxyProc?.isAlive == false
                            // A tiny request, confirmed with the full two-target check before it counts as a failure.
                            val bad = if (dead) "the engine stopped" else PhoneVpn.quickCheck(SOCKS_PORT).let { if (it.isEmpty()) "" else PhoneVpn.serverCheck(SOCKS_PORT) }
                            val act = if (dead) bad.isNotEmpty() else health.onSample(moved, bad.isNotEmpty())
                            if (bad.isNotEmpty() && !dead && health.count == 1) {
                                appendLog("Health: the tunnel did not answer a small test ($bad) while no data was moving; watching (1/3)")
                            }
                            // A live engine needs three quiet failures in a row, about half a minute of nothing moving
                            // and no answer, before it is restarted.
                            if (act) {
                                health.reset()
                                val now = android.os.SystemClock.elapsedRealtime()
                                while (restartTimes.isNotEmpty() && now - restartTimes.first() > 600_000) restartTimes.removeFirst()
                                val sv = lastServer
                                if (sv == null || restartTimes.size >= 5) {
                                    appendLog("Health: still stalled ($bad); stopped retrying after 5 restarts in 10 minutes")
                                    _message.value = "Connected, but the server does not answer: $bad"
                                } else {
                                    restartTimes.addLast(now)
                                    appendLog("Health: tunnel stalled ($bad), reconnecting (restart ${restartTimes.size}); no data moved in the last 10 s")
                                    _message.value = "Reconnecting..."
                                    kotlinx.coroutines.runBlocking { startProxy(sv) }
                                }
                            }
                        }
                    }
                    val log = try { File(dir, "xray.log").takeIf { it.exists() }?.readText()?.takeLast(6000) ?: "" } catch (_: Throwable) { "" }
                    val problem = diagnose(log)
                    if (problem != null && problem != lastProblem) {
                        lastProblem = problem
                        appendLog("Server problem: $problem Xray said: ${logExcerpt("xray.log")}")
                        _message.value = "Connected, but " + problem
                    }
                }
            } catch (_: Throwable) { } finally { watching = false; dropLocks() }
        }.apply { isDaemon = true; name = "routify-xray-watch" }.start()
    }

    private fun proxyPid(): Int? = try {
        File(dir, "proxy.pid").takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()
    } catch (_: Throwable) { null }

    /** True when [pid] is still our Xray (guards against a reused pid). */
    private fun isOurXray(pid: Int) = try {
        File("/proc/$pid/cmdline").readText().contains("libxray")
    } catch (_: Throwable) { false }

    private fun stopProxyProcess() {
        try { proxyProc?.destroy() } catch (_: Throwable) { }
        proxyProc = null
        // An Xray left over from before the app restarted would keep ports 8080 and 1080 busy.
        try {
            proxyPid()?.let { if (isOurXray(it)) android.os.Process.killProcess(it) }
            File(dir, "proxy.pid").delete()
        } catch (_: Throwable) { }
        try { XrayService.stop() } catch (_: Throwable) { }
    }

    /** [ifaces] are the active hotspot interfaces whose clients get proxied. */
    suspend fun start(server: XrayServer, ifaces: Collection<String>) {
        muxForSession = server.mux
        try {
            // A wedged root shell (or an iptables lock that never frees) must not leave the page on "Starting..."
            // forever with the button disabled, so the whole start is bounded and a timeout cleans up.
            kotlinx.coroutines.withTimeout(120_000L) { startInner(server, ifaces) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            appendLog("Connect took too long; cleaning up so the next try starts fresh")
            cleanupAfterTimeout()
            _running.value = false
            _message.value = "Connecting took too long and was stopped. Tap Connect to try again."
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            fail("Connect failed", e)
        }
    }

    /** Best-effort cleanup after a timed-out start: run the stop script and mark the VPN stopped. */
    private suspend fun cleanupAfterTimeout() {
        try {
            kotlinx.coroutines.withTimeout(30_000L) {
                RootManager.use { it.execute(RunShell(stopScript(dir.absolutePath) +
                    "\necho stopped > ${dir.absolutePath}/state; chmod a+r ${dir.absolutePath}/state")) }
            }
        } catch (_: Throwable) { }
        try { File(dir, "state").writeText("stopped") } catch (_: Throwable) { }
    }

    /** Never let a failure reach the UI thread: show a short message and keep a redacted log. */
    private fun fail(what: String, e: Throwable) {
        val text = redact(e.stackTraceToString())
        appendLog("$what: $text")
        _running.value = false
        _message.value = "$what: ${e.javaClass.simpleName} ${redact(e.message ?: "")}".trim().take(300)
    }

    private fun redact(s: String) = s
        .replace(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"), "<id>")
        .replace(Regex("(?i)(vless|vmess)://\\S+"), "<link>")

    fun appendLog(line: String) = be.mygod.vpnhotspot.util.AppLog.add("vpn", line)
    fun readLog(): String = be.mygod.vpnhotspot.util.AppLog.read()
    fun clearLog() = be.mygod.vpnhotspot.util.AppLog.clear()
    fun crashLog(): String = ""

    /** The app-wide crash log is installed in App; kept so older callers still compile. */
    fun installCrashLog() { }

    private suspend fun startInner(server: XrayServer, ifaces: Collection<String>) {
        val lib = withContext(Dispatchers.IO) { prepareBinary() }
        if (lib == null) { _message.value = "Xray engine missing from this build"; return }
        if (ifaces.isEmpty()) { _message.value = "Start the hotspot first"; return }
        val resolved = withContext(Dispatchers.IO) { pinIfNeeded(resolve(server)) }
        lastResolved = resolved
        appendLog("Link: ${server.describe()} | used: TLS name=${resolved.sni.ifEmpty { resolved.wsHost.ifEmpty { resolved.host } }} hostHeader=${resolved.wsHost} address=${resolved.host}")
        val cfg = android.util.Base64.encodeToString(config(resolved).toByteArray(), android.util.Base64.NO_WRAP)
        val d = dir.absolutePath
        // APPEND (-A), never insert at position 1: LimitsEnforcer's accounting/limit/block chains
        // insert at position 1 and must always see client packets first, so that a blocked or
        // over-quota client is dropped BEFORE Xray's REDIRECT/TPROXY grabs its traffic (a client
        // intercepted by Xray never reaches the per-client forwarding rules again).
        val rules = ifaces.joinToString("\n") { i ->
            "iptables -w 30 -t nat -A PREROUTING -i ${quote(i)} -j $CHAIN"
        }
        val udpJumps = ifaces.joinToString("\n") { i ->
            "iptables -w 30 -t mangle -A PREROUTING -i ${quote(i)} -p udp -j $UCHAIN"
        }
        val unapply = """
            iptables -w 30 -t nat -S PREROUTING 2>/dev/null | grep -E -- "-j $CHAIN" | sed 's/^-A/iptables -w 30 -t nat -D/' | while read -r l; do sh -c "${'$'}l"; done
            iptables -w 30 -t mangle -S PREROUTING 2>/dev/null | grep -E -- "-j $UCHAIN" | sed 's/^-A/iptables -w 30 -t mangle -D/' | while read -r l; do sh -c "${'$'}l"; done
        """.trimIndent()
        val applyText = unapply + "\n" + rules + "\nif [ \"\$(cat $d/udp 2>/dev/null)\" = yes ]; then\n" + udpJumps + "\nfi\necho running > $d/state\n"
        val unapplyText = unapply + "\necho waiting > $d/state\n"
        fun b64(t: String) = android.util.Base64.encodeToString(t.toByteArray(), android.util.Base64.NO_WRAP)
        val script = """
            umask 022
            ${stopScript(d)}
            echo ${quote(b64(applyText))} | base64 -d > $d/apply.sh
            echo ${quote(b64(unapplyText))} | base64 -d > $d/unapply.sh
            echo ${quote(cfg)} | base64 -d > $d/config.json
            cd $d
            S=${'$'}(command -v setsid || true)
            XRAY_LOCATION_ASSET=$d ${'$'}S nohup ${quote(lib)} run -c $d/config.json > $d/xray.log 2>&1 &
            echo ${'$'}! > $d/xray.pid
            sleep 1
            if ! kill -0 ${'$'}(cat $d/xray.pid) 2>/dev/null && ! grep -qE 'infra/conf|Failed to start' $d/xray.log 2>/dev/null; then
              XRAY_LOCATION_ASSET=$d ${'$'}S nohup ${linker()} ${quote(lib)} run -c $d/config.json >> $d/xray.log 2>&1 &
              echo ${'$'}! > $d/xray.pid
              sleep 1
            fi
            if ! kill -0 ${'$'}(cat $d/xray.pid) 2>/dev/null; then echo failed > $d/state; exit 1; fi
            echo ${quote(b64(superviseText(d, lib)))} | base64 -d > $d/supervise.sh
            rm -f $d/nosup $d/restarts
            ${'$'}S nohup sh $d/supervise.sh > $d/super.log 2>&1 &
            echo ${'$'}! > $d/sup.pid
            iptables -w 30 -t nat -N $CHAIN
            iptables -w 30 -t nat -A $CHAIN -p udp --dport 53 -j REDIRECT --to-ports $DNS_PORT
            iptables -w 30 -t nat -A $CHAIN -m mark --mark 0x1000000/0x1000000 -j RETURN
            for n in 10.0.0.0/8 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4; do
              iptables -w 30 -t nat -A $CHAIN -d ${'$'}n -j RETURN
            done
            iptables -w 30 -t nat -A $CHAIN -p tcp -j REDIRECT --to-ports $TCP_PORT
            # The redirect rules are added by apply.sh only after the server has passed a test (see below).
            # UDP (games, calls, QUIC) through TPROXY. Needs kernel support; if missing, UDP stays direct as before.
            echo no > $d/udp
            if iptables -w 30 -t mangle -N $UCHAIN 2>/dev/null; then
              iptables -w 30 -t mangle -A $UCHAIN -m mark --mark 0x1000000/0x1000000 -j RETURN
              iptables -w 30 -t mangle -A $UCHAIN -p udp --dport 53 -j RETURN
              for n in 10.0.0.0/8 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/4 255.255.255.255/32; do
                iptables -w 30 -t mangle -A $UCHAIN -d ${'$'}n -j RETURN
              done
              if iptables -w 30 -t mangle -A $UCHAIN -p udp -j TPROXY --on-port $UDP_PORT --tproxy-mark $TMARK/$TMARK 2>/dev/null; then
                ip rule add fwmark $TMARK/$TMARK lookup 200 pref 90 2>/dev/null
                ip route add local 0.0.0.0/0 dev lo table 200 2>/dev/null
                echo yes > $d/udp
              else
                iptables -w 30 -t mangle -F $UCHAIN; iptables -w 30 -t mangle -X $UCHAIN
              fi
            fi
            echo waiting > $d/state
            chmod -R a+rX $d
        """.trimIndent()
        _message.value = "Starting..."
        RootManager.use { it.execute(RunShell(script)) }
        waitReason = ""
        if (File(dir, "state").readText().trim() == "waiting") {
            val bad = if (blockOnFail && !muxForSession) "" else withContext(Dispatchers.IO) { checkServer() }
            if (bad.isNotEmpty() && muxForSession) {
                appendLog("Multiplexing: the server did not pass a test with it on ($bad). Using one connection per app for this session.")
                muxForSession = false
                startInner(server, ifaces)
                return
            }
            if (bad.isEmpty()) applyRules(true)
            else {
                waitReason = bad
                appendLog("Server test failed: $bad. Not redirecting other devices. ${logExcerpt("xray.log")} ${withContext(Dispatchers.IO) { probeWs() }}")
            }
        }
        refresh()
        try { be.mygod.vpnhotspot.limits.LimitsEnforcer.ensureRunning() } catch (_: Throwable) { }
    }

    /** Test through the root engine; retries once when the engine was not listening yet. */
    private fun checkServer(): String {
        var bad = PhoneVpn.serverCheck(CHECK_PORT)
        if (bad.startsWith("test connection failed")) { Thread.sleep(1500); bad = PhoneVpn.serverCheck(CHECK_PORT) }
        return bad
    }

    private suspend fun applyRules(on: Boolean) {
        val f = if (on) "apply.sh" else "unapply.sh"
        RootManager.use { it.execute(RunShell("sh ${dir.absolutePath}/$f")) }
    }

    suspend fun stop() {
        _message.value = "Disconnecting..."
        PhoneVpn.stop()
        stopPhoneEngine()
        val st = File(dir, "state").takeIf { it.exists() }?.readText()?.trim()
        // A leftover root session (state "running") must always be cleaned up with the root script, whatever the mode says now.
        if (proxyProc != null || st == "proxy" || (useProxy() && st != "running" && st != "waiting")) {
            stopProxyProcess()
            _running.value = false
            _message.value = "Stopped"
            try { File(dir, "state").writeText("stopped") } catch (_: Throwable) { }
            return
        }
        try { XrayService.stop() } catch (_: Throwable) { }
        try {
            kotlinx.coroutines.withTimeout(45_000L) {
                RootManager.use { it.execute(RunShell(stopScript(dir.absolutePath) + "\necho stopped > ${dir.absolutePath}/state; chmod a+r ${dir.absolutePath}/state")) }
                refresh()
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            // The root cleanup is wedged; do not leave the page stuck on a dead Disconnect.
            appendLog("Disconnect took too long; the leftover state cleans itself up on the next connect")
            _running.value = false
            _message.value = "Stopped"
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            fail("Disconnect failed", e)
        }
    }

    private fun stopScript(d: String) = """
        iptables -w 30 -t mangle -S PREROUTING 2>/dev/null | grep -E "$UCHAIN" | sed 's/^-A/iptables -w 30 -t mangle -D/' | while read -r l; do sh -c "${'$'}l"; done
        iptables -w 30 -t mangle -F $UCHAIN 2>/dev/null
        iptables -w 30 -t mangle -X $UCHAIN 2>/dev/null
        while ip rule del fwmark $TMARK/$TMARK lookup 200 2>/dev/null; do :; done
        ip route flush table 200 2>/dev/null
        while iptables -w 30 -t nat -D PREROUTING -p tcp -j $CHAIN 2>/dev/null; do :; done
        iptables -w 30 -t nat -S PREROUTING | grep -E "$CHAIN|--to-ports $DNS_PORT" | sed 's/^-A/iptables -w 30 -t nat -D/' | while read -r l; do sh -c "${'$'}l"; done
        iptables -w 30 -t nat -F $CHAIN 2>/dev/null
        iptables -w 30 -t nat -X $CHAIN 2>/dev/null
        touch $d/nosup
        [ -f $d/sup.pid ] && kill ${'$'}(cat $d/sup.pid) 2>/dev/null
        rm -f $d/sup.pid
        [ -f $d/xray.pid ] && kill ${'$'}(cat $d/xray.pid) 2>/dev/null
        rm -f $d/xray.pid
    """.trimIndent() + "\n"

    /**
     * Runs as root next to Xray and starts it again whenever it is gone (crash, kill, out of memory), so the
     * redirect rules never point at a dead port. Ends when the stop script creates the nosup file.
     * The dollar sign is written as the section mark so Kotlin does not read the script as templates.
     */
    private fun superviseText(d: String, lib: String): String = """
        cd @D@
        while [ ! -f @D@/nosup ]; do
          P=§(cat @D@/xray.pid 2>/dev/null)
          if [ -z "§P" ] || ! kill -0 §P 2>/dev/null; then
            [ -f @D@/nosup ] && break
            echo restart >> @D@/restarts
            echo "--- Xray stopped, restarting it" >> @D@/xray.log
            XRAY_LOCATION_ASSET=@D@ @LIB@ run -c @D@/config.json >> @D@/xray.log 2>&1 &
            echo §! > @D@/xray.pid
            sleep 1
            if ! kill -0 §(cat @D@/xray.pid) 2>/dev/null; then
              XRAY_LOCATION_ASSET=@D@ @LINKER@ @LIB@ run -c @D@/config.json >> @D@/xray.log 2>&1 &
              echo §! > @D@/xray.pid
            fi
          fi
          sleep 3
        done
    """.trimIndent().replace("@D@", d).replace("@LIB@", quote(lib)).replace("@LINKER@", linker()).replace('§', '$')

    fun refresh() = try { refreshInner() } catch (e: Throwable) { _message.value = "Status unavailable" }

    private fun refreshInner() {
        proxyProc?.let { p ->
            if (p.isAlive) { _running.value = true; startWatcher(); return }
            proxyProc = null
        }
        var state = File(dir, "state").takeIf { it.exists() }?.readText()?.trim()
        if (state == "proxy") {
            val pid = proxyPid()
            if (pid != null && isOurXray(pid)) {
                _running.value = true
                _message.value = "Proxy on (HTTP $HTTP_PORT, SOCKS $SOCKS_PORT)"
                startWatcher()
                return
            }
            state = "stopped"
        }
        if (state == "running" || state == "waiting") {
            // After a reboot the state file stays behind (Xray and the iptables rules are gone). /proc is hidden from apps.
            val bootTime = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
            if (File(dir, "state").lastModified() < bootTime) state = "stopped"
        }
        _running.value = state == "running" || state == "waiting"
        if (_running.value) startWatcher()
        val prob = lastProblem
        _message.value = when (state) {
            "waiting" -> "Server not answering" + (if (waitReason.isNotEmpty()) " ($waitReason)" else "") + ". Sharing is NOT going through the VPN: other devices use the normal connection. Checking again every 30 seconds."
            "running" -> if (prob != null) "Connected, but " + prob else if (File(dir, "udp").takeIf { it.exists() }?.readText()?.trim() == "yes") "Connected (TCP, DNS and UDP)"
                else "Connected (TCP and DNS; this phone's kernel has no UDP proxy support)"
            "failed" -> "Failed to start. " + redact(File(dir, "xray.log").takeIf { it.exists() }?.readText()?.takeLast(300) ?: "")
            else -> "Stopped"
        }
    }
}

