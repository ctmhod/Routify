package be.mygod.vpnhotspot.ui.apconfiguration

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.net.wifi.SoftApConfigurationCompat
import be.mygod.vpnhotspot.ui.TooltipIconButton
import be.mygod.vpnhotspot.ui.showLongSnackbar
import be.mygod.vpnhotspot.util.readableMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

@Composable
fun ApConfigurationTopBarActions(
    state: ApConfigurationState,
    snackbarHostState: SnackbarHostState,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    if (state.possiblyInvalid(context)) Icon(
        painter = painterResource(R.drawable.ic_warning),
        contentDescription = stringResource(R.string.configuration_invalid),
        tint = MaterialTheme.colorScheme.error,
        modifier = Modifier.size(24.dp),
    )
    TooltipIconButton(
        tooltip = stringResource(android.R.string.copy),
        enabled = state.copyError(context) == null,
        onClick = {
            try {
                state.copyToClipboard()
            } catch (e: RuntimeException) {
                scope.launch { snackbarHostState.showLongSnackbar(e.readableMessage) }
            }
        },
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_content_copy),
            contentDescription = stringResource(android.R.string.copy),
        )
    }
    TooltipIconButton(
        tooltip = stringResource(android.R.string.paste),
        onClick = {
            try {
                state.pasteFromClipboard()
            } catch (e: RuntimeException) {
                scope.launch { snackbarHostState.showLongSnackbar(e.readableMessage) }
            }
        },
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_content_paste),
            contentDescription = stringResource(android.R.string.paste),
        )
    }
}

@Composable
fun ApConfigurationSaveFab(
    state: ApConfigurationState,
    onApply: suspend (SoftApConfigurationCompat) -> Boolean,
    snackbarHostState: SnackbarHostState,
    onApplied: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val save = stringResource(R.string.wifi_save)
    val canSave = state.canSave(context)
    // Solid colors only: a see-through button lets its shadow and the list behind it show through.
    val containerColor = if (canSave) {
        FloatingActionButtonDefaults.containerColor
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val contentColor = if (canSave) {
        contentColorFor(containerColor)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    // A plain solid button: no shadow, no see-through layers, so nothing can smear behind the label.
    Button(
        onClick = {
            if (!canSave) {
                // Never fail silently: say what is missing.
                val why = state.saveError(context)
                if (why != null) scope.launch { snackbarHostState.showLongSnackbar(why) }
            } else {
                val config = state.generateConfig()
                scope.launch {
                    try {
                        if (onApply(config)) onApplied()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e)
                        snackbarHostState.showLongSnackbar(noRootAwareMessage(e), allowNoRoot = true)
                    }
                }
            }
        },
        modifier = (if (canSave) {
            Modifier
        } else {
            Modifier
                .focusProperties { canFocus = false }
                .semantics { disabled() }
        }).navigationBarsPadding().height(56.dp),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(containerColor = containerColor, contentColor = contentColor),
        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
        contentPadding = PaddingValues(horizontal = 20.dp),
    ) {
        Icon(painter = painterResource(R.drawable.ic_save), contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(save, maxLines = 1, softWrap = false)
    }
}
