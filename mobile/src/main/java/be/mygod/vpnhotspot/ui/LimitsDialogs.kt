package be.mygod.vpnhotspot.ui

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.limits.Defaults
import be.mygod.vpnhotspot.limits.LimitsEnforcer
import be.mygod.vpnhotspot.limits.LimitsStore
import be.mygod.vpnhotspot.limits.DEFAULT_THROTTLE_KB
import be.mygod.vpnhotspot.limits.OverAction
import be.mygod.vpnhotspot.limits.LimitOverride
import be.mygod.vpnhotspot.limits.ResetRule
import kotlinx.coroutines.launch

@Composable
private fun <T : Any> ChoiceRow(
    title: String,
    options: List<Pair<T?, String>>,
    selected: T?,
    onSelect: (T?) -> Unit,
) {
    Text(title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
    options.forEach { (value, label) ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onSelect(value) }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected == value, onClick = { onSelect(value) })
            Text(label)
        }
    }
}

@Composable
private fun NumberField(label: String, value: String, onChange: (String) -> Unit, hint: String,
                        modifier: Modifier = Modifier, centered: Boolean = false) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onChange(text.filter { it.isDigit() }.take(9)) },
        modifier = modifier,
        label = { Text(label, maxLines = 1) },
        placeholder = {
            Text(
                hint,
                modifier = if (centered) Modifier.fillMaxWidth() else Modifier,
                textAlign = if (centered) TextAlign.Center else TextAlign.Unspecified,
                maxLines = 1,
            )
        },
        textStyle = if (centered) {
            androidx.compose.material3.LocalTextStyle.current.copy(textAlign = TextAlign.Center)
        } else androidx.compose.material3.LocalTextStyle.current,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T : Any> SegmentedChoices(
    options: List<Pair<T, String>>,
    selected: T,
    smallLabels: Boolean = false,
    onSelect: (T) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, (value, label) ->
            SegmentedButton(
                selected = selected == value,
                onClick = { onSelect(value) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                // No checkmark: the fill already marks the selection and the icon truncated long labels.
                icon = {},
            ) {
                // 4-option rows need a smaller label so "Manual" fits without ellipsis.
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontSize = if (smallLabels) 12.sp else LocalTextStyle.current.fontSize)
            }
        }
    }
}

/** Speed and data limits for one device, opened from the Clients page. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClientLimitsDialog(mac: String, deviceName: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val defaults = remember { LimitsStore.defaults() }
    val current = remember { LimitsStore.clientOverride(mac) }
    var down by remember { mutableStateOf(current.down?.toString() ?: "") }
    var up by remember { mutableStateOf(current.up?.toString() ?: "") }
    var quota by remember { mutableStateOf(current.quota?.toString() ?: "") }
    var rule by remember { mutableStateOf(current.rule ?: defaults.rule) }
    var action by remember { mutableStateOf(current.action ?: defaults.action) }
    var throttle by remember { mutableStateOf((current.throttle ?: DEFAULT_THROTTLE_KB).toString()) }
    var used by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(mac) {
        used = try {
            LimitsEnforcer.usedBytes(mac)
        } catch (e: Exception) {
            null
        }
    }
    fun shortAction(a: OverAction) = when (a) {
        OverAction.BLOCK -> "Block"
        OverAction.THROTTLE -> "Slow to"
    }
    // BasicAlertDialog with an even outer padding, so the space above the title matches the space below the buttons.
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            Column(Modifier.padding(24.dp)) {
            Column(
                // Only a tiny screen makes this scroll; the buttons stay pinned below.
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    "Limits",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    "Speeds in kB/s, quota in MB. Leave a field empty to use the default from Settings. 0 means no limit.",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("Down", down, { down = it }, "default", Modifier.weight(1f), centered = true)
                    NumberField("Up", up, { up = it }, "default", Modifier.weight(1f), centered = true)
                    NumberField("Quota", quota, { quota = it }, "default", Modifier.weight(1f), centered = true)
                }
                Text(
                    "Reset",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.Bold,
                )
                SegmentedChoices(
                    listOf(
                        ResetRule.MANUAL to "Manual",
                        ResetRule.DAILY to "Day",
                        ResetRule.WEEKLY to "Week",
                        ResetRule.MONTHLY to "Month",
                    ),
                    rule,
                    smallLabels = true,
                ) { rule = it }
                Text(
                    "When used up",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.Bold,
                )
                SegmentedChoices(
                    OverAction.entries.map { it to shortAction(it) },
                    action,
                ) { action = it }
                if (action == OverAction.THROTTLE) {
                    NumberField("Slow down to (kB/s)", throttle, { throttle = it }, "32", Modifier.fillMaxWidth(),
                        centered = true)
                }
                Text(
                    used?.let { "Used in this period: ${Formatter.formatFileSize(context, it)}" }
                        ?: "Usage counting starts once a quota is set.",
                )
                androidx.compose.material3.OutlinedButton(
                    onClick = {
                        scope.launch {
                            LimitsEnforcer.resetUsage(mac)
                            used = 0
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Reset usage") }
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                DialogDismissButton(onClick = onDismiss) { Text("Cancel") }
                DialogConfirmButton(onClick = {
                    LimitsStore.setOverride(mac, LimitOverride(
                        down = down.toLongOrNull(),
                        up = up.toLongOrNull(),
                        quota = quota.toLongOrNull(),
                        rule = if (rule == defaults.rule) null else rule,
                        action = if (action == defaults.action) null else action,
                        throttle = if (action == OverAction.THROTTLE) {
                            throttle.toLongOrNull()?.takeIf { it > 0 } ?: DEFAULT_THROTTLE_KB
                        } else null,
                    ))
                    LimitsEnforcer.ensureRunning()
                    LimitsEnforcer.requestUpdate()
                    onDismiss()
                }) { Text(stringResourceOk()) }
            }
            }
        }
    }
}

@Composable
private fun stringResourceOk() = androidx.compose.ui.res.stringResource(android.R.string.ok)

/** Default limits for every device, shown on the Settings page. */
@Composable
fun DefaultLimitsRow() {
    var editing by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(LimitsStore.defaults()) }
    fun speed(v: Long) = if (v > 0) "$v kB/s" else "no limit"
    fun summary(d: Defaults) = "Download ${speed(d.down)}, upload ${speed(d.up)}, quota " +
        (if (d.quota > 0) "${d.quota} MB, ${d.rule.label.lowercase()}" else "no limit")
    PreferenceRow(
        icon = R.drawable.ic_auto_timer,
        title = "Speed and data limits",
        summary = summary(saved),
        onClick = { editing = true },
    )
    if (editing) {
        var down by remember { mutableStateOf(if (saved.down > 0) saved.down.toString() else "") }
        var up by remember { mutableStateOf(if (saved.up > 0) saved.up.toString() else "") }
        var quota by remember { mutableStateOf(if (saved.quota > 0) saved.quota.toString() else "") }
        var rule by remember { mutableStateOf<ResetRule?>(saved.rule) }
        var action by remember { mutableStateOf<OverAction?>(saved.action) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("Default limits for every device") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Empty or 0 means no limit. You can change these for one device from the Clients page.")
                    NumberField("Download speed (kB/s)", down, { down = it }, "no limit")
                    NumberField("Upload speed (kB/s)", up, { up = it }, "no limit")
                    NumberField("Data quota (MB)", quota, { quota = it }, "no limit")
                    ChoiceRow("Reset the quota", ResetRule.entries.map { it to it.label }, rule) {
                        rule = it ?: rule
                    }
                    ChoiceRow("When the quota is used up", OverAction.entries.map { it to it.label }, action) {
                        action = it ?: action
                    }
                }
            },
            confirmButton = {
                DialogConfirmButton(onClick = {
                    val d = Defaults(
                        down = down.toLongOrNull() ?: 0,
                        up = up.toLongOrNull() ?: 0,
                        quota = quota.toLongOrNull() ?: 0,
                        rule = rule ?: ResetRule.MONTHLY,
                        action = action ?: OverAction.BLOCK,
                    )
                    LimitsStore.setDefaults(d)
                    saved = d
                    LimitsEnforcer.ensureRunning()
                    LimitsEnforcer.requestUpdate()
                    editing = false
                }) { Text(stringResourceOk()) }
            },
            dismissButton = {
                DialogDismissButton(onClick = { editing = false }) { Text("Cancel") }
            },
        )
    }
}

