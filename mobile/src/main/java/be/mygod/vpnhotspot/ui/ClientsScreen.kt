package be.mygod.vpnhotspot.ui

import android.content.Context
import android.content.res.Configuration
import android.net.MacAddress
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.client.ClientViewModel
import be.mygod.vpnhotspot.limits.LimitsEnforcer
import be.mygod.vpnhotspot.limits.LimitsStore
import be.mygod.vpnhotspot.limits.OverAction
import be.mygod.vpnhotspot.limits.ResetRule
import be.mygod.vpnhotspot.room.ClientStats
import be.mygod.vpnhotspot.room.TrafficStatsSource
import be.mygod.vpnhotspot.root.daemon.NeighbourState
import be.mygod.vpnhotspot.ui.theme.VpnHotspotPreviewSurface
import be.mygod.vpnhotspot.util.formatTimestampNoSeconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.net.InetAddress
import java.text.NumberFormat

@Composable
fun ClientsScreen(model: ClientViewModel, snackbarHostState: SnackbarHostState) {
    val inspectionMode = LocalInspectionMode.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val modelRows by model.clientRows.collectAsStateWithLifecycle()
    val rows = if (ClientCardsQa.enabled) {
        // Throwaway QA hook (never merged): fake cards, but the per-card record stays live from Room,
        // so Block/nickname toggles flow through the real database path.
        val fake = remember { ClientCardsQa.fakeRows() }
        fake.map { row ->
            val rec by remember(row.client.mac) {
                be.mygod.vpnhotspot.room.AppDatabase.instance.clientRecordDao.lookupOrDefaultFlow(row.client.mac)
            }.collectAsStateWithLifecycle(initialValue = row.record)
            row.copy(record = rec)
        }
    } else modelRows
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

    SettingsList(modifier = Modifier.semantics { contentDescription = clientsContentDescription }, showScrollbar = false) {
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
                        onQueryStats = { statsProvider?.invoke(client.mac) ?: model.queryStats(client.mac) },
                    )
                }
            }
        }
    }
}

/** Thin up/down line arrow for the rate readout, tinted with the theme's primary color. */
@Composable
private fun RateArrow(up: Boolean) {
    val color = MaterialTheme.colorScheme.primary
    androidx.compose.foundation.Canvas(
        modifier = Modifier.padding(end = 2.dp).size(width = 9.dp, height = 13.dp),
    ) {
        val w = size.width
        val h = size.height
        val stroke = 1.5.dp.toPx()
        val cx = w / 2f
        val tipY = if (up) stroke / 2f else h - stroke / 2f
        val tailY = if (up) h - stroke / 2f else stroke / 2f
        val headBase = if (up) h * 0.45f else h * 0.55f
        drawLine(color, androidx.compose.ui.geometry.Offset(cx, tailY),
            androidx.compose.ui.geometry.Offset(cx, tipY), strokeWidth = stroke,
            cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(color, androidx.compose.ui.geometry.Offset(cx, tipY),
            androidx.compose.ui.geometry.Offset(stroke / 2f, headBase), strokeWidth = stroke,
            cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(color, androidx.compose.ui.geometry.Offset(cx, tipY),
            androidx.compose.ui.geometry.Offset(w - stroke / 2f, headBase), strokeWidth = stroke,
            cap = androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

@Composable
private fun ClientRow(
    row: ClientViewModel.ClientRowState,
    snackbarHostState: SnackbarHostState,
    onPendingMacLookup: () -> Unit,
    onNickname: (AnnotatedString) -> Unit,
    onToggleBlocked: () -> Unit,
    onQueryStats: suspend () -> ClientStats,
) {
    val client = row.client
    val record = row.record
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
    val statusDot = when {
        knownStates.isEmpty() || knownStates.any { it == NeighbourState.NEIGHBOUR_STATE_VALID } ->
            MaterialTheme.colorScheme.tertiary
        knownStates.any { it == NeighbourState.NEIGHBOUR_STATE_INCOMPLETE } ->
            MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    val labeledRows = buildList {
        add(LabeledRow("MAC", client.macString))
        if (ipv4.isNotEmpty()) add(LabeledRow("IPv4", ipv4.joinToString("\n") { formatClientAddress(it) }))
        if (ipv6.isNotEmpty()) add(LabeledRow("IPv6", ipv6.joinToString("\n") { formatClientAddress(it) }))
    }
    var editingNickname by rememberSaveable(client.mac.toString()) { mutableStateOf(false) }
    var statsSheet by remember { mutableStateOf<ClientStats?>(null) }
    var editingLimits by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val chips = listOf(
        ClientChipAction(R.drawable.ic_edit, "Name") { editingNickname = true },
        ClientChipAction(
            if (record.blocked) R.drawable.ic_person_check else R.drawable.ic_person_cancel,
            if (record.blocked) "Unblock" else "Block",
        ) { onToggleBlocked() },
        ClientChipAction(R.drawable.ic_auto_timer, "Limit") { editingLimits = true },
        ClientChipAction(R.drawable.ic_query_stats, "Status") {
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

    ClientRowLayout(
        icon = client.icon,
        title = title,
        statusDot = statusDot,
        rows = labeledRows,
        chips = chips,
        rate = row.rate,
        blocked = record.blocked,
    )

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
        ClientStatsSheet(
            mac = client.macString.lowercase(),
            deviceName = title,
            initialStats = stats,
            onRefresh = onQueryStats,
            onDismiss = { statsSheet = null },
        )
    }
}

private data class LabeledRow(val label: String, val value: String)

private data class ClientChipAction(@DrawableRes val icon: Int, val label: String, val onClick: () -> Unit)

private val previewChips
    get() = listOf(
        ClientChipAction(R.drawable.ic_edit, "Name") {},
        ClientChipAction(R.drawable.ic_person_cancel, "Block") {},
        ClientChipAction(R.drawable.ic_auto_timer, "Limit") {},
        ClientChipAction(R.drawable.ic_query_stats, "Status") {},
    )

private fun formatClientAddress(ip: InetAddress) = ip.hostAddress?.substringBefore('%') ?: ip.toString()

// One full-width row of four equal compact chips; nothing wraps onto a second line.
@Composable
private fun CompactChip(action: ClientChipAction, modifier: Modifier = Modifier) {
    Surface(
        onClick = action.onClick,
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(action.icon),
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = action.label,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ClientRowLayout(
    @DrawableRes icon: Int,
    title: String,
    statusDot: Color,
    rows: List<LabeledRow>,
    chips: List<ClientChipAction>,
    rate: ClientViewModel.TrafficRate?,
    blocked: Boolean,
) {
    val rateContext = LocalContext.current
    PreferenceRow(
        titleContent = {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    // aligned with the address labels, after the device icon column
                    modifier = Modifier.fillMaxWidth().padding(start = 40.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RowSelectionContainer {
                            Text(
                                text = title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textDecoration = if (blocked) TextDecoration.LineThrough else null,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(statusDot),
                        )
                    }
                    rate?.let { r ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RateArrow(up = true)
                            Text(
                                text = "${Formatter.formatFileSize(rateContext, r.send)}/s",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(8.dp))
                            RateArrow(up = false)
                            Text(
                                text = "${Formatter.formatFileSize(rateContext, r.receive)}/s",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = painterResource(icon),
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        rows.forEach { row ->
                            Row {
                                Text(
                                    text = row.label,
                                    modifier = Modifier.width(88.dp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                RowSelectionContainer {
                                    Text(text = row.value, color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    chips.forEach { chip -> CompactChip(chip, Modifier.weight(1f)) }
                }
            }
        },
    )
}

private suspend fun SnackbarHostState.showClientError(e: Exception) {
    Timber.w(e)
    showLongSnackbar(e.localizedMessage ?: e.javaClass.name)
}

internal data class StatsQuota(val quotaBytes: Long, val usedBytes: Long?, val rule: ResetRule,
                               val action: OverAction, val throttle: Long)

/** Quota state for the Stats sheet; the QA build injects a fake provider. */
internal var statsQuotaProvider: (suspend (String) -> StatsQuota?)? = null
/** Stats for the Stats sheet; the QA build injects a fake provider. */
internal var statsProvider: (suspend (MacAddress) -> ClientStats)? = null

internal suspend fun realStatsQuota(mac: String): StatsQuota? {
    val eff = LimitsStore.effective(mac)
    if (eff.quota <= 0) return null
    val used = try {
        LimitsEnforcer.usedBytes(mac)
    } catch (e: Exception) {
        null
    }
    return StatsQuota(eff.quota * 1024 * 1024, used, eff.rule, eff.action, eff.throttle)
}

@Composable
private fun ClientStatsSheet(mac: String, deviceName: String, initialStats: ClientStats,
                             onRefresh: suspend () -> ClientStats, onDismiss: () -> Unit) {
    val context = LocalContext.current
    // The first read is the snapshot taken when the chip was tapped; while the sheet stays open,
    // re-query every couple of seconds so Sent/Received and the quota bar follow live traffic.
    var stats by remember { mutableStateOf(initialStats) }
    val v4 = stats.entries.filter {
        it.source == TrafficStatsSource.IPV4 || it.source == TrafficStatsSource.DNS
    }
    val v6 = stats.entries - v4.toSet()
    var quota by remember { mutableStateOf<StatsQuota?>(null) }
    LaunchedEffect(mac) {
        while (true) {
            quota = (statsQuotaProvider ?: ::realStatsQuota)(mac)
            try {
                stats = onRefresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e)
            }
            delay(2_000)
        }
    }
    VpnHotspotModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Stats", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (stats.timestamp > 0) Text(
                    "Since " + context.formatTimestampNoSeconds(stats.timestamp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                deviceName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            quota?.let { q ->
                Spacer(Modifier.height(16.dp))
                val used = q.usedBytes ?: 0
                val pct = if (q.quotaBytes > 0) (used * 100 / q.quotaBytes).toInt() else 0
                val nearly = pct >= 90
                val accent = if (nearly) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Data quota", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Text(
                        "$pct% used",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (nearly) accent else Color.Unspecified,
                    )
                }
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { (used.toFloat() / q.quotaBytes.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = accent,
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth()) {
                    Text(
                        "${Formatter.formatFileSize(context, used)} of " +
                                Formatter.formatFileSize(context, q.quotaBytes),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        if (nearly) when (q.action) {
                            OverAction.THROTTLE -> "Slows to ${q.throttle} kB/s when used up"
                            OverAction.BLOCK -> "Blocked when used up"
                        } else "Resets " + q.rule.label.lowercase(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatsCard(
                    "\u25B2 Sent",
                    v4.sumOf { it.sentBytes } + v6.sumOf { it.sentBytes },
                    v4.sumOf { it.sentBytes },
                    v6.sumOf { it.sentBytes },
                    stats.entries.sumOf { it.sentPackets },
                    Modifier.weight(1f),
                )
                StatsCard(
                    "\u25BC Received",
                    v4.sumOf { it.receivedBytes } + v6.sumOf { it.receivedBytes },
                    v4.sumOf { it.receivedBytes },
                    v6.sumOf { it.receivedBytes },
                    stats.entries.sumOf { it.receivedPackets },
                    Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun StatsCard(title: String, total: Long, v4: Long, v6: Long, packets: Long,
                      modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val format = NumberFormat.getIntegerInstance(context.resources.configuration.locales[0])
    Card(modifier) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            val totalText = Formatter.formatFileSize(context, total)
            val split = totalText.lastIndexOf(' ')
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    if (split > 0) totalText.substring(0, split) else totalText,
                    style = MaterialTheme.typography.headlineLarge,
                )
                if (split > 0) Text(
                    " " + totalText.substring(split + 1),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            StatsLine("IPv4", Formatter.formatFileSize(context, v4))
            StatsLine("IPv6", Formatter.formatFileSize(context, v6))
            StatsLine("Packets", format.format(packets))
        }
    }
}

@Composable
private fun StatsLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            label,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodySmall)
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
        SettingsList(modifier = Modifier.semantics { contentDescription = clientsContentDescription }, showScrollbar = false) {
            preferenceGroup(key = "clients_preview") {
                row("pixel") {
                    ClientRowLayout(
                        icon = R.drawable.ic_network_wifi,
                        title = "Pixel 9",
                        statusDot = MaterialTheme.colorScheme.tertiary,
                        rows = listOf(
                            LabeledRow("MAC", "02:00:00:12:34:56"),
                            LabeledRow("IPv4", "192.168.43.23 \u00B7 wlan0"),
                            LabeledRow("IPv6", "fd00::23"),
                        ),
                        chips = previewChips,
                        rate = ClientViewModel.TrafficRate(128 * 1024, 2_100 * 1024),
                        blocked = false,
                    )
                }
                row("usb") {
                    ClientRowLayout(
                        icon = R.drawable.ic_usb,
                        title = "7a:3f:11:90:2c:0d",
                        statusDot = MaterialTheme.colorScheme.tertiary,
                        rows = listOf(LabeledRow("IPv4", "172.20.10.4 \u00B7 rndis0")),
                        chips = previewChips,
                        rate = ClientViewModel.TrafficRate(8 * 1024, 64 * 1024),
                        blocked = true,
                    )
                }
                row("laptop") {
                    ClientRowLayout(
                        icon = R.drawable.ic_lan,
                        title = "Work laptop",
                        statusDot = MaterialTheme.colorScheme.error,
                        rows = listOf(
                            LabeledRow("MAC", "3c:22:fb:01:aa:90"),
                            LabeledRow("IPv4", "192.168.50.12 \u00B7 eth0"),
                        ),
                        chips = previewChips,
                        rate = null,
                        blocked = false,
                    )
                }
            }
        }
    }
}
