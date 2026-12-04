package app.pwhs.blockads.ui.home.component

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pwhs.blockads.R
import app.pwhs.blockads.ui.tailscale.TailscaleUiEffect
import app.pwhs.blockads.ui.tailscale.TailscaleUiIntent
import app.pwhs.blockads.ui.tailscale.TailscaleViewModel
import app.pwhs.blockads.ui.home.HomeViewModel
import org.koin.androidx.compose.koinViewModel

@Composable
fun HomeFeatureSwitches(
    onEnableAdBlocking: () -> Unit,
    onDisableAdBlocking: () -> Unit,
    homeViewModel: HomeViewModel = koinViewModel(),
    tailscaleViewModel: TailscaleViewModel = koinViewModel(),
) {
    val filteringRunning by homeViewModel.vpnEnabled.collectAsStateWithLifecycle()
    val tailscale by tailscaleViewModel.uiState.collectAsStateWithLifecycle()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        tailscaleViewModel.processIntent(TailscaleUiIntent.VpnPermissionResult(it.resultCode == Activity.RESULT_OK))
    }
    val context = LocalContext.current
    var message by remember { mutableStateOf("") }
    LaunchedEffect(tailscaleViewModel) {
        tailscaleViewModel.uiEffect.collect { effect ->
            when (effect) {
                is TailscaleUiEffect.RequestVpnPermission -> permission.launch(effect.intent)
                is TailscaleUiEffect.ShowSnackbar -> message = effect.message
                is TailscaleUiEffect.OpenBrowser -> {
                    message = app.pwhs.blockads.ui.tailscale.openTailscaleBrowser(context, effect.url).orEmpty()
                }
            }
        }
    }
    Card(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Column(Modifier.padding(16.dp)) {
            FeatureSwitchRow(stringResource(R.string.feature_ad_blocking),
                stringResource(if (filteringRunning) R.string.feature_on else R.string.feature_off),
                filteringRunning) {
                if (it) onEnableAdBlocking() else onDisableAdBlocking()
            }
            val status = when (tailscale.connectionState) {
                "CONNECTED" -> R.string.feature_ts_connected
                "NEEDS_AUTH", "AUTHENTICATING" -> R.string.feature_ts_sign_in
                "ERROR" -> R.string.feature_ts_error
                else -> if (tailscale.isEnabled) R.string.status_connecting else R.string.feature_off
            }
            FeatureSwitchRow(stringResource(R.string.feature_tailscale), stringResource(status), tailscale.isEnabled) {
                message = ""
                tailscaleViewModel.processIntent(TailscaleUiIntent.ToggleEnabled(it))
            }
            if (tailscale.isEnabled && tailscale.connectionState == "NEEDS_AUTH") {
                TextButton(onClick = { tailscaleViewModel.processIntent(TailscaleUiIntent.SignInWithBrowser) }) {
                    Text(stringResource(R.string.feature_ts_sign_in))
                }
            }
            if (message.isNotEmpty() || tailscale.errorMessage.isNotEmpty()) {
                Text(message.ifEmpty { tailscale.errorMessage }, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun FeatureSwitchRow(title: String, status: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(status, style = MaterialTheme.typography.bodySmall)
        }
        Switch(modifier = Modifier.semantics { contentDescription = title }, checked = checked, onCheckedChange = onCheckedChange)
    }
}

@androidx.compose.ui.tooling.preview.Preview(name = "Light", showBackground = true)
@androidx.compose.ui.tooling.preview.Preview(name = "Dark", showBackground = true, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun FeatureSwitchRowPreview() {
    MaterialTheme {
        FeatureSwitchRow(stringResource(R.string.feature_ad_blocking), stringResource(R.string.feature_on), true) {}
    }
}
