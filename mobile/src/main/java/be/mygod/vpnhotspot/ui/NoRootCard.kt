package be.mygod.vpnhotspot.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import be.mygod.vpnhotspot.R
import be.mygod.vpnhotspot.util.NoRootNotice

/** The in-app explanation shown once instead of a toast when the phone has no root. */
@Composable
fun NoRootCard() {
    if (!NoRootNotice.visible) return
    AlertDialog(
        onDismissRequest = NoRootNotice::dismiss,
        title = { Text(stringResource(R.string.no_root_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.no_root_p1), style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {
            TextButton(onClick = NoRootNotice::dismiss) { Text(stringResource(R.string.no_root_ok)) }
        },
    )
}
