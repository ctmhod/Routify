package be.mygod.vpnhotspot.ui

import android.content.Context
import android.content.res.Configuration
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.client.ClientViewModel
import be.mygod.vpnhotspot.room.ClientStats
import be.mygod.vpnhotspot.room.TrafficStatsSource
import be.mygod.vpnhotspot.root.daemon.NeighbourState
import be.mygod.vpnhotspot.ui.theme.VpnHotspotPreviewSurface
import be.mygod.vpnhotspot.util.formatTimestamp
import be.mygod.vpnhotspot.util.toPluralInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber
import java.net.InetAddress
import java.text.NumberFormat

@Composable
fun ClientsScreen(model: ClientViewModel, snackbarHostState: SnackbarHostState) {
    val inspectionMode = LocalInspectionMode.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val rows by model.clientRows.collectAsStateWithLifecycle()
    val noRoot by model.noRoot.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val blockServiceInactive = stringResource(R.string.clients_popup_block_service_inactive)
    val clientsContentDescription = stringResource(R.string.title_clients)

    if (!inspectionMode) {
        DisposableEffect(lifecycleOwner, model) {
            lifecycleOwner.lifecycle.addObserver(model.clientsScreenObserver)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(model.clientsScreenObserver)
                model.stopClientsScreen()
            }
        }
    }

    SettingsList(modifier = Modifier.semantics { contentDescription = clientsContentDescription }) {
        if (rows.isEmpty()) item {
            Column(
                modifier = Modifier
                    .fillParentMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_devices),
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = MaterialTheme.colorScheme.secondary,
                )
                Text(
                    text = stringResource(R.string.clients_empty),
                    modifier = Modifier.padding(top = 16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (noRoot) Text(
                    text = "Connected devices need root. Not available on this phone.",
                    modifier = Modifier.padding(top = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else preferenceGroup(key = "clients") {
            for (row in rows) {
                val client = row.client
                row(key = client.iface to client.mac) {
                    ClientRow(
                        row = row,
                        snackbarHostState = snackbarHostState,
                        onPendingMacLookup = { model.performMacLookup(client.mac) },
                        onNickname = { nickname ->
                            scope.launch {
                                try {
                                    model.updateNickname(client.mac, nickname)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    snackbarHostState.showClientError(e)
                                }
                            }
                        },
                        onSetNicknameToVendor = { model.performMacLookup(client.mac, true) },
                        onToggleBlocked = {
                            scope.launch {
                                try {
                                    if (model.toggleBlocked(row)) snackbarHostState.showLongSnackbar(blockServiceInactive)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    snackbarHostState.showClientError(e)
                                }
                            }
                        },
                        onQueryStats = { model.queryStats(client.mac) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ClientRow(
    row: ClientViewModel.ClientRowState,
    snackbarHostState: SnackbarHostState,
    onPendingMacLookup: () -> Unit,
    onNickname: (AnnotatedString) -> Unit,
    onSetNicknameToVendor: () -> Unit,
    onToggleBlocked: () -> Unit,
    onQueryStats: suspend () -> ClientStats,
) {
    val client = row.client
    val record = row.record
    val context = LocalContext.current
    val nickname = record.nickname
    LaunchedEffect(client.mac, record) {
        if (record.nickname.isEmpty() && record.macLookupPending) onPendingMacLookup()
    }
    val title = if (nickname.isNotEmpty()) nickname.text else client.macString
    val ipv4 = client.ip.keys.filter { it.address.size == 4 }
    val ipv6 = client.ip.keys.filter { it.address.size == 16 }
    val knownStates = client.ip.values.map { it.state }.filter {
        it == NeighbourState.NEIGHBOUR_STATE_VALID ||
                it == NeighbourState.NEIGHBOUR_STATE_INCOMPLETE ||
                it == NeighbourState.NEIGHBOUR_STATE_FAILED
    }
    val statusText: String
    val statusColor: Color
    when {
        knownStates.isEmpty() || knownStates.any { it == NeighbourState.NEIGHBOUR_STATE_VALID } -> {
            statusText = "Online"
            statusColor = MaterialTheme.colorScheme.tertiary
        }
        knownStates.any { it == NeighbourState.NEIGHBOUR_STATE_INCOMPLETE } -> {
            statusText = "Incomplete"
            statusColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        else -> {
            statusText = "Failed"
            statusColor = MaterialTheme.colorScheme.error
        }
    }
    val labeledRows = buildList {
        if (nickname.isNotEmpty()) add(LabeledRow("MAC", client.macString))
        if (ipv4.isNotEmpty()) add(LabeledRow("IPv4", ipv4.joinToString("\n") { formatClientAddress(it) }))
        if (ipv6.isNotEmpty()) add(LabeledRow("IPv6", ipv6.joinToString("\n") { formatClientAddress(it) }))
        if (client.ifaces.isNotEmpty()) add(LabeledRow("Interface", client.ifaces.joinToString(", ")))
        add(LabeledRow("Status", statusText, statusColor))
    }
    val rateText = row.rate?.let { rate ->
        "${'\u25B2'} ${Formatter.formatFileSize(context, rate.send)}/s " +
                "${'\u25BC'} ${Formatter.formatFileSize(context, rate.receive)}/s"
    }
    var expanded by remember { mutableStateOf(false) }
    val menuScrollState = rememberScrollState()
    var editingNickname by rememberSaveable(client.mac.toString()) { mutableStateOf(false) }
    var statsSheet by remember { mutableStateOf<ClientStats?>(null) }
    var editingLimits by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val icon = client.icon

    Box {
        ClientRowLayout(
            icon = icon,
            title = title,
            rows = labeledRows,
            rateText = rateText,
            blocked = record.blocked,
            onClick = { expanded = true },
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.nonInteractiveVerticalScrollbar(menuScrollState.scrollIndicatorState),
            scrollState = menuScrollState,
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.clients_popup_nickname)) },
                leadingIcon = { MenuItemIcon(R.drawable.ic_edit) },
                onClick = {
                    expanded = false
                    editingNickname = true
                },
            )
            DropdownMenuItem(
                text = {
                    Text(stringResource(if (record.blocked) R.string.clients_popup_unblock else R.string.clients_popup_block))
                },
                leadingIcon = {
                    MenuItemIcon(if (record.blocked) R.drawable.ic_person_check else R.drawable.ic_person_cancel)
                },
                onClick = {
                    expanded = false
                    onToggleBlocked()
                },
            )
            DropdownMenuItem(
                text = { Text("Speed and data limits") },
                leadingIcon = { MenuItemIcon(R.drawable.ic_auto_timer) },
                onClick = {
                    expanded = false
                    editingLimits = true
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.clients_popup_stats)) },
                leadingIcon = { MenuItemIcon(R.drawable.ic_query_stats) },
                onClick = {
                    expanded = false
                    scope.launch {
                        try {
                            statsSheet = onQueryStats()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            snackbarHostState.showClientError(e)
                        }
                    }
                },
            )
        }
    }

    if (editingNickname) {
        val focusRequester = rememberDialogFocusRequester()
        val initialNickname = remember(client.mac.toString(), editingNickname) {
            record.nickname
        }
        var nicknameDraft by rememberSaveable(
            client.mac.toString(),
            editingNickname,
            stateSaver = TextFieldValue.Saver,
        ) {
            mutableStateOf(TextFieldValue(initialNickname, TextRange(initialNickname.length)))
        }
        val nicknameHint = stringResource(R.string.clients_nickname_hint)
        AlertDialog(
            onDismissRequest = { editingNickname = false },
            title = { Text(stringResource(R.string.clients_nickname_title, client.mac)) },
            text = {
                OutlinedTextField(
                    value = nicknameDraft,
                    onValueChange = { nicknameDraft = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .semantics { contentDescription = nicknameHint },
                    placeholder = { Text(nicknameHint) },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Done,
                    ),
                    singleLine = true,
                    shape = OutlinedTextFieldDefaults.roundedShape,
                    colors = OutlinedTextFieldDefaults.tonalColors(),
                )
            },
            confirmButton = {
                DialogConfirmButton(onClick = {
                    onNickname(nicknameDraft.annotatedString)
                    editingNickname = false
                }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                DialogNeutralButton(onClick = {
                    onSetNicknameToVendor()
                    editingNickname = false
                }) {
                    Text(stringResource(R.string.clients_nickname_set_to_vendor))
                }
                DialogDismissButton(onClick = { editingNickname = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    if (editingLimits) {
        ClientLimitsDialog(
            mac = client.macString.lowercase(),
            deviceName = if (nickname.isNotEmpty()) nickname.text else client.macString,
            onDismiss = { editingLimits = false },
        )
    }
    statsSheet?.let { stats ->
        VpnHotspotModalBottomSheet(onDismissRequest = { statsSheet = null }) {
            val state = rememberLazyListState()
            val titlePlaceholder = "\uFFFC"
            val titleText = stringResource(R.string.clients_stats_title, titlePlaceholder)
            val titlePlaceholderIndex = titleText.indexOf(titlePlaceholder)
            Text(
                text = if (titlePlaceholderIndex < 0) {
                    AnnotatedString(titleText)
                } else buildAnnotatedString {
                    append(titleText.substring(0, titlePlaceholderIndex))
                    append(title)
                    append(titleText.substring(titlePlaceholderIndex + titlePlaceholder.length))
                },
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleLarge,
            )
            LazyColumn(
                state = state,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .nonInteractiveVerticalScrollbar(state.scrollIndicatorState),
                contentPadding = modalBottomSheetListContentPadding(),
            ) {
                item("stats") {
                    Text(formatClientStats(context, stats))
                }
            }
        }
    }
}

private data class LabeledRow(val label: String, val value: String, val dotColor: Color? = null)

private fun formatClientAddress(ip: InetAddress) = ip.hostAddress?.substringBefore('%') ?: ip.toString()

@Composable
private fun ClientRowLayout(
    @DrawableRes icon: Int,
    title: String,
    rows: List<LabeledRow>,
    rateText: String?,
    blocked: Boolean,
    onClick: () -> Unit,
) {
    PreferenceRow(
        titleContent = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    RowSelectionContainer {
                        Text(
                            text = title,
                            textDecoration = if (blocked) TextDecoration.LineThrough else null,
                        )
                    }
                }
                rateText?.let {
                    Text(
                        text = it,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        summaryContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                rows.forEach { row ->
                    Row {
                        Text(
                            text = row.label,
                            modifier = Modifier.width(88.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (row.dotColor != null) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterVertically)
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(row.dotColor),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        RowSelectionContainer {
                            Text(text = row.value, color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        },
        iconContent = {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
        },
        onClick = onClick,
    )
}

private suspend fun SnackbarHostState.showClientError(e: Exception) {
    Timber.w(e)
    showLongSnackbar(e.localizedMessage ?: e.javaClass.name)
}

private fun formatClientStats(context: Context, stats: ClientStats): AnnotatedString {
    val resources = context.resources
    val format = NumberFormat.getIntegerInstance(resources.configuration.locales[0])
    val sectionTitleStyle = SpanStyle(fontWeight = FontWeight.Bold)
    return buildAnnotatedString {
        if (stats.timestamp > 0) append(context.getString(
            R.string.clients_stats_since,
            context.formatTimestamp(stats.timestamp),
        ))
        for (entry in stats.entries) if (!entry.isEmpty) {
            if (length > 0) append("\n\n")
            val sectionStart = length
            append(context.getString(when (entry.source) {
                TrafficStatsSource.IPV4 -> R.string.clients_stats_ipv4
                TrafficStatsSource.DNS -> R.string.clients_stats_dns
                TrafficStatsSource.NAT66_TCP -> R.string.clients_stats_nat66_tcp
                TrafficStatsSource.NAT66_UDP -> R.string.clients_stats_nat66_udp
                TrafficStatsSource.NAT66_ICMPV6 -> R.string.clients_stats_nat66_icmpv6
            }))
            addStyle(sectionTitleStyle, sectionStart, length)
            when (entry.source) {
                TrafficStatsSource.NAT66_TCP -> {
                    append(resources.getQuantityString(
                        R.plurals.clients_stats_connections,
                        entry.sentPackets.toPluralInt(),
                        format.format(entry.sentPackets),
                    ))
                    append(context.getString(
                        R.string.clients_stats_sent_bytes,
                        Formatter.formatFileSize(context, entry.sentBytes),
                    ))
                    append(context.getString(
                        R.string.clients_stats_received_bytes,
                        Formatter.formatFileSize(context, entry.receivedBytes),
                    ))
                }
                TrafficStatsSource.DNS -> {
                    append(resources.getQuantityString(
                        R.plurals.clients_stats_dns_queries,
                        entry.sentPackets.toPluralInt(),
                        format.format(entry.sentPackets),
                        Formatter.formatFileSize(context, entry.sentBytes),
                    ))
                    append(resources.getQuantityString(
                        R.plurals.clients_stats_dns_responses,
                        entry.receivedPackets.toPluralInt(),
                        format.format(entry.receivedPackets),
                        Formatter.formatFileSize(context, entry.receivedBytes),
                    ))
                }
                else -> {
                    append(resources.getQuantityString(
                        R.plurals.clients_stats_message_2,
                        entry.sentPackets.toPluralInt(),
                        format.format(entry.sentPackets),
                        Formatter.formatFileSize(context, entry.sentBytes),
                    ))
                    append(resources.getQuantityString(
                        R.plurals.clients_stats_message_3,
                        entry.receivedPackets.toPluralInt(),
                        format.format(entry.receivedPackets),
                        Formatter.formatFileSize(context, entry.receivedBytes),
                    ))
                }
            }
        }
        if (length == 0) append(context.getString(R.string.clients_stats_empty))
    }
}

@Preview(name = "Clients", showBackground = true, widthDp = 420, heightDp = 720)
@Preview(
    name = "Clients - dark",
    showBackground = true,
    widthDp = 420,
    heightDp = 720,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ClientsPreview() {
    VpnHotspotPreviewSurface {
        ClientsScreen(
            model = remember { ClientViewModel() },
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(name = "Clients - connected", showBackground = true, widthDp = 420, heightDp = 720)
@Preview(
    name = "Clients - connected dark",
    showBackground = true,
    widthDp = 420,
    heightDp = 720,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ClientsConnectedPreview() {
    VpnHotspotPreviewSurface {
        val clientsContentDescription = stringResource(R.string.title_clients)
        SettingsList(modifier = Modifier.semantics { contentDescription = clientsContentDescription }) {
            preferenceGroup(key = "clients_preview") {
                row("pixel") {
                    ClientRowLayout(
                        icon = R.drawable.ic_network_wifi,
                        title = "Pixel 9",
                        rows = listOf(
                            LabeledRow("MAC", "02:00:00:12:34:56"),
                            LabeledRow("IPv4", "192.168.43.23"),
                            LabeledRow("IPv6", "fd00::23"),
                            LabeledRow("Interface", "wlan0"),
                            LabeledRow("Status", "Online", MaterialTheme.colorScheme.tertiary),
                        ),
                        rateText = "${'\u25B2'} 128 KB/s ${'\u25BC'} 2.1 MB/s",
                        blocked = false,
                        onClick = {},
                    )
                }
                row("usb") {
                    ClientRowLayout(
                        icon = R.drawable.ic_usb,
                        title = "7a:3f:11:90:2c:0d",
                        rows = listOf(
                            LabeledRow("IPv4", "172.20.10.4"),
                            LabeledRow("Interface", "rndis0"),
                            LabeledRow("Status", "Online", MaterialTheme.colorScheme.tertiary),
                        ),
                        rateText = "${'\u25B2'} 8 KB/s ${'\u25BC'} 64 KB/s",
                        blocked = true,
                        onClick = {},
                    )
                }
                row("laptop") {
                    ClientRowLayout(
                        icon = R.drawable.ic_lan,
                        title = "Work laptop",
                        rows = listOf(
                            LabeledRow("MAC", "3c:22:fb:01:aa:90"),
                            LabeledRow("IPv4", "192.168.50.12"),
                            LabeledRow("Interface", "eth0"),
                            LabeledRow("Status", "Online", MaterialTheme.colorScheme.tertiary),
                        ),
                        rateText = null,
                        blocked = false,
                        onClick = {},
                    )
                }
            }
        }
    }
}
