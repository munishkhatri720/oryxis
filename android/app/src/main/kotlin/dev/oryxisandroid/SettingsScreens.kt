package dev.oryxisandroid

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private const val SOURCE = "https://github.com/munishkhatri720/oryxis"

@Composable
fun SettingsList(ui: UiState, model: AppModel) = Column(
    Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
) {
    val isOn by model.biometrics.isOn.collectAsStateWithLifecycle()
    val available = remember { model.biometrics.isAvailable() }
    ListItem(
        headlineContent = { Text(stringResource(R.string.biometric_unlock)) },
        supportingContent = {
            Text(
                stringResource(
                    when {
                        isOn -> R.string.biometric_on
                        available -> R.string.biometric_off
                        else -> R.string.biometric_missing
                    },
                ),
            )
        },
        // Turning it on needs the password, which only unlocking asks for.
        trailingContent = { Switch(isOn, { if (!it) model.biometrics.turnOff() }, enabled = isOn) },
    )
    val minutes by model.settings.lockAfterMinutes.collectAsStateWithLifecycle()
    val now = stringResource(R.string.lock_now)
    val resources = LocalResources.current
    Column(Modifier.padding(16.dp)) {
        Choice(
            stringResource(R.string.auto_lock),
            minutes,
            listOf(0, 1, 5, 15, 60),
            { if (it == 0) now else resources.getQuantityString(R.plurals.minutes, it, it) },
        ) { if (it != null) model.settings.setLockAfter(it) }
    }
    ListItem(
        headlineContent = { Text(stringResource(R.string.known_servers)) },
        supportingContent = { Text(ui.library.servers.size.toString()) },
        modifier = Modifier.clickable { model.show(Page.Servers) },
    )
    val context = LocalContext.current
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    ListItem(
        headlineContent = { Text(stringResource(R.string.about)) },
        supportingContent = { Text(stringResource(R.string.about_text, version, SOURCE)) },
    )
}

@Composable
fun Servers(ui: UiState, model: AppModel, onBack: () -> Unit) = Form(R.string.known_servers, ui, onBack) {
    Text(stringResource(R.string.known_servers_hint))
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ui.library.servers.forEach { server ->
            ListItem(
                headlineContent = { Text("${server.hostname}:${server.port}") },
                supportingContent = { Text("${server.keyType}\n${server.fingerprint}", fontFamily = FontFamily.Monospace) },
                trailingContent = {
                    TextButton({ model.forget(server) }, enabled = !ui.busy) { Text(stringResource(R.string.forget)) }
                },
            )
        }
    }
}
