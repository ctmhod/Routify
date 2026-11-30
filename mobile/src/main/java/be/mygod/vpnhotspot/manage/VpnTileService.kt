package be.mygod.vpnhotspot.manage

import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import be.mygod.vpnhotspot.MainActivity
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.util.KillableTileService
import be.mygod.vpnhotspot.xray.PhoneVpn
import be.mygod.vpnhotspot.xray.XrayController
import be.mygod.vpnhotspot.xray.XrayServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Quick Settings tile for the VPN tab: shows whether Xray is running and toggles it with the selected server.
 * Mirrors the Connect/Disconnect button in [be.mygod.vpnhotspot.ui.VpnScreen]; when there is no server yet, or when
 * Android's VPN permission still has to be granted (its result needs the app UI), the tile opens the app instead.
 */
class VpnTileService : KillableTileService() {
    private val tile by lazy { Icon.createWithResource(application, R.drawable.ic_encrypted) }

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var stateJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        stateJob = scope.launch {
            XrayController.running.collect { updateTile() }
        }
    }

    override fun onStopListening() {
        stateJob?.cancel()
        stateJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun updateTile() {
        qsTile?.run {
            icon = tile
            subtitle = null
            state = if (XrayController.running.value) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = getText(R.string.title_vpn)
            updateTile()
        }
    }

    override fun onClick() {
        if (XrayController.running.value) {
            XrayController.wantConnected = false
            scope.launch {
                try {
                    XrayController.stop()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Timber.w(e)
                    XrayController.appendLog("tile stop: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            return
        }
        val server = XrayController.parsedServer(XrayController.selected)
        if (server == null) {
            // Nothing to connect to: open the app so a server can be added.
            runActivity(Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val consentNeeded = if (XrayController.phoneVpn) try {
            PhoneVpn.consentIntent(this) != null
        } catch (e: Throwable) {
            XrayController.appendLog("tile VPN permission check failed: ${e.javaClass.simpleName}")
            false
        } else false
        if (consentNeeded) {
            // The consent answer is delivered to an activity; open the app where Connect handles it.
            runActivity(Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        scope.launch {
            try {
                connect(server)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                XrayController.appendLog("tile connect: " + e.stackTraceToString())
            }
        }
    }

    /** Same steps as VpnScreen.runConnect with the VPN permission already granted (or not needed). */
    private suspend fun connect(orig: XrayServer) {
        XrayController.detectRoot()
        val it = XrayController.autoFix(orig)
        if (it != orig) {
            val old = orig.toLink()
            XrayController.saveLinks(XrayController.savedLinks().map { l -> if (l == old) it.toLink() else l })
        }
        PhoneVpn.setStatus("")
        if (XrayController.useProxy()) XrayController.startProxy(it) else XrayController.start(it,
            XrayController.detectSharingIfaces())
        if (XrayController.running.value) XrayController.wantConnected = true
        if (XrayController.phoneVpn && XrayController.running.value) {
            val port = XrayController.startPhoneEngine(it)
            if (port == null) {
                PhoneVpn.setStatus("This device is not on the VPN (the engine did not start)." +
                        if (XrayController.deviceOnly) "" else " Sharing still works.")
                if (XrayController.deviceOnly) {
                    XrayController.wantConnected = false
                    XrayController.stop()
                }
            } else {
                val bad = withContext(Dispatchers.IO) { PhoneVpn.serverCheck(port) }
                if (bad.isNotEmpty()) {
                    XrayController.stopPhoneEngine()
                    XrayController.appendLog("Phone VPN not started: $bad. " +
                            XrayController.logExcerpt("phone.log").ifEmpty { XrayController.logExcerpt("xray.log") })
                    PhoneVpn.setStatus("This device was NOT put on the VPN, so its internet keeps working: $bad. Check the server and the link.")
                    if (XrayController.deviceOnly) {
                        XrayController.wantConnected = false
                        XrayController.stop()
                    }
                    return
                }
                PhoneVpn.begin(port, !XrayController.useProxy())
            }
        }
    }
}
