package be.mygod.vpnhotspot.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Modifier
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.platform.LocalContext
import be.mygod.vpnhotspot.util.AppLog
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.xray.XrayController
import be.mygod.vpnhotspot.xray.XrayServer
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.launch

/** Routify: VPN options shown on the Settings page. Both apply the next time you press Connect. */
@Composable
fun VpnDnsRow() {
    var dns by remember { mutableStateOf(XrayController.dnsServer) }
    var editDns by remember { mutableStateOf(false) }
    PreferenceRow(
        icon = R.drawable.ic_route,
        title = "DNS server",
        summary = "$dns (used by the devices on the hotspot, with the VPN on or off). Applies next time you connect.",
        onClick = { editDns = true },
    )
    if (editDns) {
        var draft by remember { mutableStateOf(dns) }
        val ok = XrayController.isIpv4(draft.trim())
        AlertDialog(
            onDismissRequest = { editDns = false },
            title = { Text("DNS server") },
            text = {
                Column {
                    Text("An IPv4 address, for example 1.1.1.1 or 8.8.8.8. The devices connected to the hotspot ask this server, whether the VPN is on or off.")
                    OutlinedTextField(
                        value = draft, onValueChange = { draft = it }, singleLine = true,
                        isError = !ok, label = { Text("DNS server") },
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = ok, onClick = {
                    XrayController.dnsServer = draft.trim(); dns = XrayController.dnsServer; editDns = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editDns = false }) { Text("Cancel") } },
        )
    }
}

@Composable
fun VpnModeRow() {
    var mode by remember { mutableStateOf(XrayController.mode) }
    var sel by remember { mutableStateOf(false) }
    val keys = listOf("auto", "transparent", "proxy")
    val names = listOf("Auto", "Root (transparent)", "Proxy")
    PreferenceRow(
        icon = R.drawable.ic_route,
        title = "Mode",
        summary = names[keys.indexOf(mode)] + ". Applies next time you connect.",
        onClick = { sel = true },
    )
    if (sel) PreferenceSelectionSheet(
        title = "Mode",
        entryCount = 3,
        selectedIndex = keys.indexOf(mode),
        entryLabel = names::get,
        entrySummary = { when (it) {
            0 -> AnnotatedString("Uses the best way this phone allows: root when the phone is rooted, proxy otherwise.")
            1 -> AnnotatedString("Hotspot TCP, DNS and UDP go through the server with no settings on the other device. Needs root.")
            else -> AnnotatedString("Devices on your hotspot set the proxy in their Wi-Fi settings. Only apps that follow the Wi-Fi proxy are covered.")
        } },
        onDismissRequest = { sel = false },
        onSelect = { XrayController.mode = keys[it]; mode = keys[it] },
    )
}

@Composable
fun VpnCoverageRow() {
    var phone by remember { mutableStateOf(XrayController.phoneVpn) }
    var sel by remember { mutableStateOf(false) }
    val names = listOf("This device only", "Other devices only", "This device and other devices")
    var devOnly by remember { mutableStateOf(XrayController.deviceOnly) }
    val cur = if (devOnly) 0 else if (phone) 2 else 1
    PreferenceRow(
        icon = R.drawable.ic_route,
        title = "What Connect covers",
        summary = names[cur] + ". Applies next time you connect.",
        onClick = { sel = true },
    )
    if (sel) PreferenceSelectionSheet(
        title = "What Connect covers",
        entryCount = 3,
        selectedIndex = cur,
        entryLabel = names::get,
        entrySummary = { when (it) {
            0 -> AnnotatedString("Only this phone or tablet uses the VPN, like a normal VPN app. Nothing is shared. Android asks for permission the first time.")
            2 -> AnnotatedString("Also puts this phone or tablet on the VPN, like a normal VPN app. Android asks for permission the first time.")
            else -> AnnotatedString("Only devices on your hotspot use the VPN. This phone or tablet does not use it.")
        } },
        onDismissRequest = { sel = false },
        onSelect = {
            XrayController.deviceOnly = it == 0; devOnly = it == 0
            XrayController.phoneVpn = it != 1; phone = it != 1
        },
    )
}

@Composable
fun VpnFailRow() {
    var block by remember { mutableStateOf(XrayController.blockOnFail) }
    var sel by remember { mutableStateOf(false) }
    val names = listOf("Use the normal connection", "Block until it works")
    PreferenceRow(
        icon = R.drawable.ic_route,
        title = "If the server stops working",
        summary = names[if (block) 1 else 0] + ". Applies next time you connect.",
        onClick = { sel = true },
    )
    if (sel) PreferenceSelectionSheet(
        title = "If the server stops working",
        entryCount = 2,
        selectedIndex = if (block) 1 else 0,
        entryLabel = names::get,
        entrySummary = { AnnotatedString(if (it == 0) "Other devices keep working, but without the VPN, while the server does not answer." else "Other devices have no internet until the server answers.") },
        onDismissRequest = { sel = false },
        onSelect = { XrayController.blockOnFail = it == 1; block = it == 1 },
    )
}

@Composable
fun VpnLogRow() {
    var level by remember { mutableStateOf(XrayController.logLevel) }
    var sel by remember { mutableStateOf(false) }
    val levels = XrayController.LOG_LEVELS.toList()
    PreferenceRow(
        icon = R.drawable.ic_bug_report,
        title = "VPN log detail",
        summary = "${level.replaceFirstChar { it.uppercase() }}. Use debug only when asked, then share the log.",
        onClick = { sel = true },
    )
    if (sel) PreferenceSelectionSheet(
        title = "VPN log detail",
        entryCount = levels.size,
        selectedIndex = levels.indexOf(level).coerceAtLeast(0),
        entryLabel = levels::get,
        onDismissRequest = { sel = false },
        onSelect = { XrayController.logLevel = levels[it]; level = levels[it] },
    )
}

/** Settings row that opens the app-wide error log (Copy and Clear). */
/** True when Android Developer options are switched on. The Error log is shown only then. */
fun developerOptionsOn(context: Context): Boolean =
    android.provider.Settings.Global.getInt(context.contentResolver,
        android.provider.Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

@Composable
fun ErrorLogRow() {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var test by remember { mutableStateOf(false) }
    VpnTestDialog(test) { test = false }
    PreferenceRow(
        icon = R.drawable.ic_bug_report,
        title = "Error log",
        summary = "View, copy or clear recent app errors",
        onClick = { text = AppLog.read(); open = true },
    )
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Error log") },
        text = {
            Column {
                Column(androidx.compose.ui.Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Text(if (text.isBlank()) "Nothing logged." else text.takeLast(6000), style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { open = false; test = true }) { Text("Connection test (advanced)") }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { AppLog.clear(); text = "" }) { Text("Clear") }
                TextButton(enabled = text.isNotBlank(), onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Routify log", text))
                }) { Text("Copy") }
            }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text("Close") } },
    )
}


@Composable
fun VpnHealthRow() {
    var on by remember { mutableStateOf(XrayController.keepHealthy) }
    PreferenceSwitchRow(
        icon = R.drawable.ic_route,
        title = "Keep the connection healthy",
        summary = "Watches the connection all the time and reconnects right away if it stalls. Keeps Wi-Fi awake while connected and pauses checks when there is no network.",
        checked = on,
        onCheckedChange = { XrayController.keepHealthy = it; on = it },
    )
}

@Composable
fun VpnBootRow() {
    var on by remember { mutableStateOf(XrayController.reconnectAfterRestart) }
    PreferenceSwitchRow(
        icon = R.drawable.ic_route,
        title = "Reconnect after restart",
        summary = "If the VPN was on when the device restarted or Routify was updated, it connects again by itself. If Android needs your OK for this device's VPN, open Routify once and tap Connect.",
        checked = on,
        onCheckedChange = { XrayController.reconnectAfterRestart = it; on = it },
    )
}

@Composable
fun VpnTestDialog(show: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<XrayController.TestResult>>(emptyList()) }
    val lines = remember { mutableStateListOf<String>() }
    if (show) AlertDialog(
        onDismissRequest = { if (!running) onClose() },
        title = { Text("Connection test") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val server = XrayController.savedServers().getOrNull(XrayController.selected)
                if (lines.isEmpty()) Text(if (server == null) "Add a server in the VPN tab first." else "Tap Run. It takes up to two minutes. Keep Routify open.")
                lines.forEach { Text(it, style = androidx.compose.material3.MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Column {
                val server = XrayController.savedServers().getOrNull(XrayController.selected)
                val top = results.filter { it.ok }.maxByOrNull { it.kbps }
                val first = results.firstOrNull()
                val best = if (top != null && first != null && top !== first && (!first.ok || top.kbps > first.kbps * 3 / 2)) top else null
                if (best != null) TextButton(onClick = {
                    val links = XrayController.savedLinks().toMutableList()
                    val i = XrayController.selected
                    if (i in links.indices) {
                        val keep = XrayServer.parse(links[i])
                        links[i] = best.server.copy(name = keep?.name ?: best.server.name).toLink()
                        XrayController.saveLinks(links)
                        lines.add("Saved: ${best.label}. Disconnect and Connect again to use it.")
                        results = emptyList()
                    }
                }) { Text("Use this setting") }
                TextButton(enabled = !running && server != null, onClick = {
                    running = true; lines.clear(); results = emptyList()
                    scope.launch {
                        try { results = XrayController.connectionTest(server!!) { l -> lines.add(l) } }
                        catch (e: Throwable) { lines.add("Test stopped: ${e.javaClass.simpleName}") }
                        running = false
                    }
                }) { Text(if (running) "Running..." else "Run") }
            }
        },
        dismissButton = {
            Row {
                TextButton(enabled = lines.isNotEmpty(), onClick = {
                    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("Routify test", lines.joinToString("\n")))
                }) { Text("Copy") }
                TextButton(enabled = !running, onClick = { onClose() }) { Text("Close") }
            }
        },
    )
}
