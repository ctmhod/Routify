package be.mygod.vpnhotspot.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.widget.SmartSnackbar
import be.mygod.vpnhotspot.xray.PhoneVpn
import be.mygod.vpnhotspot.xray.XrayController
import be.mygod.vpnhotspot.xray.XrayServer

/** VPN tab: paste a vless:// or vmess:// link, pick a server, connect. [hotspotIfaces] are the active hotspot interfaces. */
@Composable
fun VpnScreen(hotspotIfaces: Collection<String>) {
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var links by remember { mutableStateOf(XrayController.savedLinks()) }
    var selected by remember { mutableIntStateOf(XrayController.selected) }
    val running by XrayController.running.collectAsState()
    val status by XrayController.message.collectAsState()
    val phoneStatus by PhoneVpn.status.collectAsState()
    var pendingPort by remember { mutableIntStateOf(XrayController.SOCKS_PORT) }
    var allow by remember { mutableStateOf(false) }
    var afterConsent by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    var awaitingServer by rememberSaveable { mutableIntStateOf(-1) }   // survives the screen being recreated while Android's prompt is up
    val busy by XrayController.busy.collectAsState()
    var resume by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }
    val vpnConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val next = afterConsent; afterConsent = null
        val waiting = awaitingServer; awaitingServer = -1
        if (next != null) next.invoke(r.resultCode == Activity.RESULT_OK)
        else if (waiting >= 0) {
            XrayController.appendLog("VPN permission: answer arrived after the screen was rebuilt, continuing")
            resume = Pair(waiting, r.resultCode == Activity.RESULT_OK)
        }
    }
    var logText by remember { mutableStateOf(XrayController.crashLog() + XrayController.readLog()) }
    LaunchedEffect(Unit) { XrayController.installCrashLog(); kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { XrayController.refresh() }; XrayController.detectRoot() }
    val root by XrayController.rootAvailable.collectAsState()
    val mode = XrayController.mode
    val proxyMode = XrayController.deviceOnly || mode == "proxy" || (mode == "auto" && root != true)
    var addresses by remember { mutableStateOf(XrayController.hotspotAddresses()) }
    val servers = links.map { XrayServer.parse(it) }
    suspend fun runConnect(orig: XrayServer, vpnOk: Boolean) {
        try {
            val it = XrayController.autoFix(orig)
            if (it != orig) {
                val old = orig.toLink()
                links = links.map { l -> if (l == old) it.toLink() else l }
                XrayController.saveLinks(links)
            }
                                    PhoneVpn.setStatus("")
            if (proxyMode) XrayController.startProxy(it) else XrayController.start(it, (hotspotIfaces + XrayController.detectSharingIfaces()).distinct())
            if (XrayController.running.value) XrayController.wantConnected = true
                                    if (XrayController.deviceOnly && XrayController.running.value && !vpnOk) {
                                        XrayController.wantConnected = false
                                        XrayController.stop()
                                        PhoneVpn.setStatus("Not connected: \"This device only\" needs Android's VPN permission. Tap Connect again and allow it.")
                                    } else if (XrayController.phoneVpn && !vpnOk) PhoneVpn.setStatus("This device is not on the VPN (permission not given). Sharing still works.")
                                    else if (XrayController.phoneVpn && XrayController.running.value) {
                                        val port = XrayController.startPhoneEngine(it)
                                        if (port == null) {
                                            PhoneVpn.setStatus("This device is not on the VPN (the engine did not start)." + if (XrayController.deviceOnly) "" else " Sharing still works.")
                                            if (XrayController.deviceOnly) { XrayController.wantConnected = false; XrayController.stop() }
                                        }
                                        else {
                                            val bad = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PhoneVpn.serverCheck(port) }
                                            if (bad.isNotEmpty()) {
                                                XrayController.stopPhoneEngine()
                                                XrayController.appendLog("Phone VPN not started: $bad. ${XrayController.logExcerpt("phone.log").ifEmpty { XrayController.logExcerpt("xray.log") }} ${kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { XrayController.probeWs() }}")
                                                PhoneVpn.setStatus("This device was NOT put on the VPN, so its internet keeps working: $bad. Check the server and the link.")
                                                if (XrayController.deviceOnly) { XrayController.wantConnected = false; XrayController.stop() }
                                                return
                                            }
                                            pendingPort = port
                                            allow = !XrayController.useProxy()
                                            PhoneVpn.begin(port, !XrayController.useProxy())
                                        }
                                    }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            XrayController.appendLog("UI: " + e.stackTraceToString())
        }
    }
    LaunchedEffect(resume) {
        val r = resume ?: return@LaunchedEffect
        resume = null
        XrayController.launchOp { XrayController.parsedServer(r.first)?.let { runConnect(it, r.second) } }
    }
    // Connect to [server], asking for Android's VPN permission first when this device should join the VPN.
    // The caller runs this inside XrayController.launchOp, so the button stays disabled while it works and changing
    // tabs does not cancel it.
    suspend fun connectWithConsent(server: XrayServer) {
        try {
            // The Android VPN permission comes first, before anything is applied or connected.
            val ask = try { if (XrayController.phoneVpn) PhoneVpn.consentIntent(context) else null } catch (e: Throwable) {
                XrayController.appendLog("VPN permission check failed: ${e.javaClass.simpleName}"); null }
            if (ask != null) {
                val mine: (Boolean) -> Unit = { granted -> XrayController.launchOp {
                    runConnect(server, granted)
                    addresses = XrayController.hotspotAddresses()
                    logText = XrayController.crashLog() + XrayController.readLog()
                } }
                afterConsent = mine
                awaitingServer = selected
                XrayController.showMessage("Waiting for Android's VPN permission...")
                var promptShown = true
                try { vpnConsent.launch(ask) } catch (e: Throwable) {
                    promptShown = false
                    XrayController.appendLog("VPN permission prompt could not open: ${e.javaClass.simpleName}")
                    afterConsent = null; awaitingServer = -1
                    PhoneVpn.setStatus("Android could not show the VPN permission prompt. Sharing works; this device is not on the VPN.")
                    runConnect(server, false)
                }
                // If no answer comes (prompt never shown or lost), carry on without the phone VPN instead of hanging.
                if (promptShown) {
                    kotlinx.coroutines.delay(20_000)
                    if (afterConsent === mine) {
                        afterConsent = null; awaitingServer = -1
                        XrayController.appendLog("VPN permission: no answer in 20 s, connecting without the phone VPN")
                        PhoneVpn.setStatus("Android did not answer the VPN permission prompt. Sharing works; tap Connect again to retry the VPN for this device.")
                        mine(false)
                    }
                }
            } else runConnect(server, true)
            addresses = XrayController.hotspotAddresses()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            XrayController.appendLog("UI: " + e.stackTraceToString())
        }
        logText = XrayController.crashLog() + XrayController.readLog()
    }
    var editing by remember { mutableStateOf<Int?>(null) }
    var pendingDelete by remember { mutableStateOf<Int?>(null) }
    var scanning by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf<Int?>(null) }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanning = true
        else SmartSnackbar.make("Camera permission is needed to scan a code.").show()
    }
    pendingDelete?.let { index ->
        val target = servers.getOrNull(index)
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete server?") },
            text = { Text(target?.name ?: "Invalid link") },
            confirmButton = {
                TextButton(onClick = {
                    links = links.filterIndexed { j, _ -> j != index }
                    XrayController.saveLinks(links)
                    if (index < selected) selected -= 1
                    if (selected >= links.size) selected = 0
                    XrayController.selected = selected
                    if (editing == index) editing = null
                    pendingDelete = null
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            },
        )
    }
    editing?.let { ei -> servers.getOrNull(ei)?.let { cur ->
        ServerEditor(cur, running && ei == selected, onClose = { editing = null }, onSave = { updated ->
            links = links.mapIndexed { j, l -> if (j == ei) updated.toLink() else l }
            XrayController.saveLinks(links)
            editing = null
            // Saving the server in use reconnects the VPN with the new settings.
            if (running && ei == selected) XrayController.launchOp {
                try {
                    XrayController.wantConnected = false
                    XrayController.stop()
                } catch (e: Throwable) { XrayController.appendLog("UI: " + e.stackTraceToString()) }
                connectWithConsent(updated)
            }
        })
    } }

    if (scanning) ScanServerScreen(
        onBack = { scanning = false },
        onCode = { code ->
            scanning = false
            val found = code.lines().map { it.trim() }.filter { it.isNotEmpty() }
                .filter { XrayServer.parse(it) != null }
            if (found.isEmpty()) {
                text = code
                error = "No valid vless:// or vmess:// link found"
            } else {
                links = (links + found).distinct()
                XrayController.saveLinks(links)
            }
        },
    )
    sharing?.let { index ->
        servers.getOrNull(index)?.let { server -> ShareServerScreen(server, onBack = { sharing = null }) }
    }
    var showLog by remember { mutableStateOf(false) }
    if (showLog) AlertDialog(
        onDismissRequest = { showLog = false },
        title = { Text("VPN log") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(logText.ifBlank { "No errors" }, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { showLog = false }) { Text("Close") } },
    )
    // No visible scrollbar; only engages when content genuinely cannot fit (small screens, many servers).
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (running) "Connected" else "Disconnected", style = MaterialTheme.typography.titleMedium)
                        if (running) Text("TCP, DNS and UDP", style = MaterialTheme.typography.bodySmall)
                        Text(when {
                            XrayController.deviceOnly -> "This device only"
                            XrayController.phoneVpn -> "This device and other devices"
                            else -> "Other devices only"
                        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (phoneStatus.isNotEmpty()) Text(phoneStatus, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (busy) CircularProgressIndicator(
                        modifier = Modifier.padding(end = 12.dp).size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Button(enabled = !busy && (running || servers.getOrNull(selected) != null), onClick = {
                        XrayController.launchOp {
                            try {
                                if (running) {
                                    XrayController.wantConnected = false; XrayController.stop()
                                    addresses = XrayController.hotspotAddresses()
                                } else servers.getOrNull(selected)?.let { server -> connectWithConsent(server); return@launchOp }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                XrayController.appendLog("UI: " + e.stackTraceToString())
                            }
                            logText = XrayController.crashLog() + XrayController.readLog()
                        }
                    }) { Text(if (running) "Disconnect" else "Connect") }
                }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Servers", style = MaterialTheme.typography.titleSmall)
                if (links.isEmpty()) Text("No servers yet. Paste a link below.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                links.forEachIndexed { i, link ->
                    val s = servers[i]
                    Row(
                        Modifier.fillMaxWidth().clickable { selected = i; XrayController.selected = i },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = i == selected, onClick = { selected = i; XrayController.selected = i })
                        Column(Modifier.weight(1f)) {
                            Text(s?.name ?: "Invalid link", style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (s != null) Text("${s.protocol} ${s.network}/${s.security} ${s.host}:${s.port}",
                                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        // Icons instead of the words Edit and Remove: the words took half the row and left the
                        // name and the address cut down to "My very long serv...".
                        IconButton(onClick = { editing = i }, enabled = s != null) {
                            Icon(
                                painter = painterResource(R.drawable.ic_edit),
                                contentDescription = "Edit this server",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        IconButton(onClick = { pendingDelete = i }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete),
                                contentDescription = "Delete this server",
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED) scanning = true
                        else cameraPermission.launch(Manifest.permission.CAMERA)
                    }) {
                        Icon(painterResource(R.drawable.ic_qr_code_2), contentDescription = null,
                            modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Scan QR code")
                    }
                    // Only with a server: there is nothing to share before that.
                    if (servers.getOrNull(selected) != null) TextButton(onClick = { sharing = selected }) {
                        Icon(painterResource(R.drawable.ic_share), contentDescription = null,
                            modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Share this server")
                    }
                }
                Text("Add server", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = text, onValueChange = { text = it; error = null },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Paste vless:// or vmess:// link", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    isError = error != null, supportingText = error?.let { { Text(it) } },
                    trailingIcon = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() ?: ""
                                },
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 1.dp, minHeight = 1.dp)
                                    .height(32.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp),
                            ) { Text("Paste") }
                            Button(
                                onClick = {
                                    val found = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                                    val valid = found.filter { XrayServer.parse(it) != null }
                                    if (valid.isEmpty()) error = "No valid vless:// or vmess:// link found" else {
                                        links = (links + valid).distinct()
                                        XrayController.saveLinks(links)
                                        text = ""
                                    }
                                },
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 1.dp, minHeight = 1.dp)
                                    .height(32.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp),
                            ) { Text("Add") }
                            Spacer(Modifier.width(4.dp))
                        }
                    },
                )
            }
        }
        if (proxyMode) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Proxy address for other devices", style = MaterialTheme.typography.titleSmall)
                    if (addresses.isEmpty()) Text("No hotspot address found. Turn on the hotspot in Android settings, then tap Refresh.",
                        style = MaterialTheme.typography.bodySmall)
                    addresses.forEach { ip ->
                        listOf("HTTP (Wi-Fi proxy)" to XrayController.HTTP_PORT, "SOCKS5" to XrayController.SOCKS_PORT).forEach { (name, port) ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("$name  $ip:$port", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                TextButton(onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Routify proxy", "$ip:$port"))
                                }) { Text("Copy") }
                            }
                        }
                    }
                    Text("On the other device: Wi-Fi > this hotspot > Proxy > Manual > enter the HTTP address and port.",
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { addresses = XrayController.hotspotAddresses() }) { Text("Refresh") }
                }
            }
        }
        val logLines = logText.lines().filter { it.isNotBlank() }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("VPN log", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    if (logLines.isNotEmpty()) TextButton(onClick = { showLog = true }) {
                        Text("Show all ${logLines.size}")
                    }
                }
                if (logLines.isEmpty()) Text("No errors", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                else logLines.takeLast(7).forEach {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (logLines.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Routify log", logText))
                    }) { Text("Copy") }
                    TextButton(onClick = { XrayController.clearLog(); logText = "" }) { Text("Clear") }
                }
            }
        }
    }
}

