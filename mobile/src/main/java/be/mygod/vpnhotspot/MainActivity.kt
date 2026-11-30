package be.mygod.vpnhotspot

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.lifecycle.coroutineScope
import be.mygod.vpnhotspot.client.ClientViewModel
import be.mygod.vpnhotspot.net.wifi.WifiDoubleLock
import be.mygod.vpnhotspot.ui.VpnHotspotApp
import be.mygod.vpnhotspot.ui.theme.VpnHotspotTheme
import be.mygod.vpnhotspot.util.launchUrl
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onResume() {
        super.onResume()
        // After the user allowed "Install unknown apps" in Android's settings: open the installer once, straight away.
        be.mygod.vpnhotspot.ui.UpdateController.resumeAfterPermission(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("clients_qa_fake", false)) be.mygod.vpnhotspot.ui.ClientCardsQa.enable()
        // New process: remove half-finished update downloads and old files (no download can be running yet).
        if (savedInstanceState == null) Thread { try { be.mygod.vpnhotspot.ui.AppUpdater.cleanup(applicationContext) } catch (_: Throwable) { } }.start()
        val model by viewModels<ClientViewModel>()
        lifecycle.addObserver(model)
        WifiDoubleLock.ActivityListener(this)
        lifecycle.coroutineScope.launch { BootReceiver.startIfEnabled() }
        be.mygod.vpnhotspot.xray.XrayBoot.appOpened()
        setContent {
            val context = LocalContext.current
            val uriHandler = remember(context) {
                object : UriHandler {
                    override fun openUri(uri: String) = context.launchUrl(uri)
                }
            }
            val dark = be.mygod.vpnhotspot.ui.theme.isDarkTheme()
            androidx.compose.runtime.LaunchedEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = if (dark) androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    else androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
                    navigationBarStyle = if (dark) androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    else androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT))
            }
            CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                VpnHotspotTheme { VpnHotspotApp(model) }
            }
        }
    }
}
