package be.mygod.vpnhotspot.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import be.mygod.vpnhotspot.xray.XrayServer

@Composable
private fun Pick(label: String, value: String, options: List<String>, emptyLabel: String = "none",
                 mod: Modifier = Modifier, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(mod) {
        OutlinedTextField(
            value = value.ifEmpty { emptyLabel },
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { Text("\u25BE") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium,
        )
        Box(
            Modifier
                .matchParentSize()
                .semantics { contentDescription = "$label: ${value.ifEmpty { emptyLabel }}" }
                .clickable { open = true },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { o -> DropdownMenuItem(text = { Text(o.ifEmpty { emptyLabel }) }, onClick = { onPick(o); open = false }) }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        modifier = Modifier.padding(top = 6.dp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Edit screen for one saved server. Saving the server in use reconnects the VPN with the new settings. */
@Composable
fun ServerEditor(start: XrayServer, inUse: Boolean, onClose: () -> Unit, onSave: (XrayServer) -> Unit, isNew: Boolean = false) {
    var s by remember { mutableStateOf(start) }
    var port by remember { mutableStateOf(start.port.toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    @Composable fun field(label: String, v: String, set: (String) -> Unit, mod: Modifier = Modifier.fillMaxWidth()) =
        OutlinedTextField(value = v, onValueChange = set, label = { Text(label) }, modifier = mod, singleLine = true)
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onClose) { Text("Close") }
                    Text(
                        if (isNew) "Add server by hand" else "Edit server (${s.protocol})",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                    Button(onClick = {
                        val p = port.trim().toIntOrNull()
                        val msg = when {
                            s.host.isBlank() -> "Address is empty"
                            p == null || p !in 1..65535 -> "Port must be 1 to 65535"
                            s.id.isBlank() -> "User ID is empty"
                            else -> null
                        }
                        if (msg != null) { error = msg; return@Button }
                        val out = s.copy(port = p!!, host = s.host.trim(), hostName = "", id = s.id.trim(), name = s.name.ifBlank { s.host })
                        if (XrayServer.parse(out.toLink()) == null) error = "These values do not make a valid link" else onSave(out)
                    }) { Text("Save") }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (inUse) Text("This server is connected. Saving applies the changes and reconnects the VPN.", style = MaterialTheme.typography.bodySmall)
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (isNew) Pick("Protocol", s.protocol, listOf("vless", "vmess")) { s = s.copy(protocol = it) }
                    SectionHeader("SERVER")
                    field("Remarks", s.name, { s = s.copy(name = it) })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        field("Address", s.host, { s = s.copy(host = it) }, Modifier.weight(2f))
                        field("Port", port, { port = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f))
                    }
                    field("User ID", s.id, { s = s.copy(id = it) })
                    if (s.protocol == "vmess") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pick("Encrypt method", s.vmessCipher, listOf("auto", "aes-128-gcm", "chacha20-poly1305", "none", "zero"), mod = Modifier.weight(1f)) { s = s.copy(vmessCipher = it) }
                        field("Alter ID", s.alterId.toString(), { s = s.copy(alterId = it.filter(Char::isDigit).take(4).toIntOrNull() ?: 0) }, Modifier.weight(1f))
                    }
                    SectionHeader("TRANSPORT")
                    if (s.protocol != "vmess") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pick("Flow", s.flow, listOf("", "xtls-rprx-vision"), mod = Modifier.weight(1f)) { s = s.copy(flow = it) }
                        Pick("Transfer protocol", s.network, listOf("tcp", "ws", "grpc", "httpupgrade", "xhttp"), mod = Modifier.weight(1f)) { s = s.copy(network = it) }
                    } else Pick("Transfer protocol", s.network, listOf("tcp", "ws", "grpc", "httpupgrade", "xhttp")) { s = s.copy(network = it) }
                    val hasHost = s.network in listOf("ws", "httpupgrade", "xhttp")
                    if (hasHost || s.network != "tcp") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (hasHost) field("Host", s.wsHost, { s = s.copy(wsHost = it) }, Modifier.weight(1f))
                        field(if (s.network == "grpc") "Service name" else "Path", s.path, { s = s.copy(path = it) }, Modifier.weight(1f))
                    }
                    SectionHeader("SECURITY")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pick("TLS type", s.security, listOf("none", "tls", "reality"), mod = Modifier.weight(1f)) { s = s.copy(security = it) }
                        if (s.security != "none") Pick("Fingerprint", s.fingerprint,
                            listOf("", "go", "chrome", "firefox", "safari", "ios", "android", "edge", "random", "randomized"),
                            emptyLabel = "default", mod = Modifier.weight(1f)) { s = s.copy(fingerprint = it) }
                    }
                    if (s.security != "none") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        field("SNI", s.sni, { s = s.copy(sni = it) }, Modifier.weight(1f))
                        Pick("Alpn", s.alpn, listOf("", "h2", "http/1.1", "h2,http/1.1"),
                            emptyLabel = "default", mod = Modifier.weight(1f)) { s = s.copy(alpn = it) }
                    }
                    if (s.security == "reality") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        field("Public key", s.publicKey, { s = s.copy(publicKey = it) }, Modifier.weight(1f))
                        field("Short ID", s.shortId, { s = s.copy(shortId = it) }, Modifier.weight(1f))
                    }
                    Row(Modifier.clickable { s = s.copy(mux = !s.mux) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = s.mux, onCheckedChange = null)
                        Text("Multiplexing (Mux)")
                    }
                    Text("Leave SNI and Host empty to use the server address. Values you type here are used exactly as written.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
