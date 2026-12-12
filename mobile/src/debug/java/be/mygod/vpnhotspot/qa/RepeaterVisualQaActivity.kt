package be.mygod.vpnhotspot.qa

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.net.TetherStates
import be.mygod.vpnhotspot.ui.TetheringScreen
import be.mygod.vpnhotspot.ui.TetheringServiceState
import be.mygod.vpnhotspot.ui.theme.VpnHotspotTheme

/**
 * Debug-only screen that draws the Tethering tab with the Repeater row in a chosen state so that a
 * test device can take a picture of it: `adb shell am start -n app.routify/be.mygod.vpnhotspot.qa
 * .RepeaterVisualQaActivity --es state off|starting|retry`. It is not part of a release build.
 */
@OptIn(ExperimentalMaterial3Api::class)
class RepeaterVisualQaActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val state = intent.getStringExtra("state") ?: "off"
        setContent {
            VpnHotspotTheme {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    Scaffold(
                        topBar = {
                            TopAppBar(title = { Text(stringResource(R.string.title_tethering)) })
                        },
                        bottomBar = {
                            NavigationBar {
                                for ((title, icon) in listOf(
                                    R.string.title_tethering to R.drawable.ic_wifi_tethering,
                                    R.string.title_clients to R.drawable.ic_devices,
                                    R.string.title_vpn to R.drawable.ic_encrypted,
                                    R.string.title_settings to R.drawable.ic_settings,
                                )) NavigationBarItem(
                                    selected = title == R.string.title_tethering,
                                    onClick = {},
                                    icon = { Icon(painterResource(icon), contentDescription = null) },
                                    label = { Text(stringResource(title)) },
                                )
                            }
                        },
                    ) { contentPadding ->
                        Box(Modifier.padding(contentPadding)) {
                            TetheringScreen(
                                snackbarHostState = remember { SnackbarHostState() },
                                repeaterActive = state != "off",
                                repeaterGroup = null,
                                repeaterRetry = if (state == "retry") 3 else 0,
                                localOnlyIface = null,
                                tetherStates = TetherStates(),
                                tetheringServiceState = TetheringServiceState(),
                                onConfigureRepeater = {},
                                onConfigureTemporaryHotspot = null,
                                onConfigureAp = {},
                                onStopRepeater = {},
                                onStopTemporaryHotspot = {},
                            )
                        }
                    }
                }
            }
        }
    }
}
