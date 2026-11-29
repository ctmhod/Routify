package be.mygod.vpnhotspot.xray

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import be.mygod.vpnhotspot.App.Companion.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Brings the VPN back by itself after the device restarts (or after Routify is updated), when it was on before.
 * Waits for the network, then connects the same way the Connect button does. If Android still needs the one-time
 * VPN permission for this device, it cannot ask without the screen, so this device is left off the VPN and it says so.
 */
object XrayBoot {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var running = false

    /** Run on the main thread from the receiver. */
    fun begin(reason: String) {
        if (!XrayController.reconnectAfterRestart || !XrayController.wantConnected) return
        if (XrayController.running.value || running) return
        running = true
        // A foreground service keeps the process alive while the network comes up and Xray starts.
        try { XrayService.start() } catch (e: Throwable) { XrayController.appendLog("Boot: background notification: ${e.javaClass.simpleName}") }
        XrayController.appendLog("Boot: VPN was on before ($reason), reconnecting")
        scope.launch {
            try { reconnect() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) {
                XrayController.appendLog("Boot: reconnect failed: ${e.javaClass.simpleName}")
            } finally {
                running = false
                if (!XrayController.running.value) try { XrayService.stop() } catch (_: Throwable) { }
            }
        }
    }

    @Volatile private var openHandled = false

    /**
     * Routify was opened in a new process (after it was closed, killed or crashed). With "Auto start services" on and
     * the VPN wanted, stop whatever is left of the old VPN and connect again from zero. Once per process.
     */
    fun appOpened() {
        if (openHandled) return
        openHandled = true
        if (!app.pref.getBoolean(be.mygod.vpnhotspot.BootReceiver.KEY, false) || !XrayController.wantConnected || running) return
        running = true
        XrayController.appendLog("Auto start: Routify was opened again and the VPN was on, restarting it from zero")
        scope.launch {
            try {
                withContext(Dispatchers.IO) { XrayController.refresh() }
                if (XrayController.running.value) XrayController.stop()
                try { XrayService.start() } catch (e: Throwable) { XrayController.appendLog("Auto start: background notification: ${e.javaClass.simpleName}") }
                reconnect()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) {
                XrayController.appendLog("Auto start: reconnect failed: ${e.javaClass.simpleName}")
            } finally {
                running = false
                if (!XrayController.running.value) try { XrayService.stop() } catch (_: Throwable) { }
            }
        }
    }

    private suspend fun waitFor(seconds: Int, what: String, ok: () -> Boolean): Boolean {
        for (i in 0 until seconds / 3) { if (ok()) return true; delay(3000) }
        XrayController.appendLog("Boot: gave up waiting for $what")
        return ok()
    }

    private suspend fun reconnect() {
        val server = XrayController.savedServers().getOrNull(XrayController.selected)
        if (server == null) { XrayController.appendLog("Boot: no saved server to connect to"); return }
        XrayController.detectRoot()
        val proxy = XrayController.useProxy()
        waitFor(120, "the network") { XrayController.networkIsUp() }
        if (!proxy) waitFor(90, "the hotspot") { XrayController.detectSharingIfaces().isNotEmpty() }
        for (attempt in 1..3) {
            if (XrayController.wantConnected.not()) return
            if (proxy) XrayController.startProxy(server) else XrayController.start(server, XrayController.detectSharingIfaces())
            if (XrayController.running.value) break
            XrayController.appendLog("Boot: attempt $attempt did not start, retrying")
            delay(20_000)
        }
        if (!XrayController.running.value) return
        if (XrayController.phoneVpn) {
            if (PhoneVpn.consentIntent(app) != null) {
                PhoneVpn.setStatus("This device is not on the VPN: Android needs your OK once. Open Routify and tap Connect. Sharing works.")
                XrayController.appendLog("Boot: phone VPN permission missing, skipped")
                return
            }
            val port = XrayController.startPhoneEngine(server)
            if (port == null) { PhoneVpn.setStatus("This device is not on the VPN (the engine did not start). Sharing still works."); return }
            val bad = withContext(Dispatchers.IO) { PhoneVpn.serverCheck(port) }
            if (bad.isNotEmpty()) {
                XrayController.stopPhoneEngine()
                XrayController.appendLog("Boot: phone VPN not started: $bad")
                PhoneVpn.setStatus("This device was NOT put on the VPN, so its internet keeps working: $bad.")
                return
            }
            PhoneVpn.begin(port, !XrayController.useProxy())
        }
        XrayController.appendLog("Boot: VPN is back on")
    }
}

class XrayBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> XrayBoot.begin("restart")
            Intent.ACTION_MY_PACKAGE_REPLACED -> XrayBoot.begin("app updated")
        }
    }
}
