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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private const val SOURCE = "https://github.com/munishkhatri720/oryxis"

@Composable
fun SettingsList(ui: UiState, model: AppModel) = Column(
    Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
) {
    Entry(R.string.cloud_backup, ui.copies?.let { copies ->
        problemOf(copies.backup) ?: stringResource(R.string.backed_up, ago(copies.backup?.lastSuccess))
    }) { model.show(Page.Backup) }
    Entry(R.string.device_sync, ui.copies?.let { copies ->
        val peers = copies.sync.peers.map { it.name }
        when {
            !copies.settings.enabled -> stringResource(R.string.off)
            peers.isEmpty() -> stringResource(R.string.no_devices)
            else -> peers.joinToString()
        }
    }) { model.show(Page.Sync) }
    Entry(R.string.export_file, stringResource(R.string.export_summary)) { model.show(Page.ExportFile) }
    Entry(R.string.import_file, stringResource(R.string.import_summary)) { model.show(Page.ImportFile) }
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
    val screenshots by model.settings.screenshotsAllowed.collectAsStateWithLifecycle()
    val name = stringResource(R.string.screenshots)
    ListItem(
        headlineContent = { Text(name) },
        supportingContent = {
            Text(stringResource(if (screenshots) R.string.screenshots_on else R.string.screenshots_off))
        },
        trailingContent = {
            Switch(screenshots, model.settings::allowScreenshots, Modifier.semantics { contentDescription = name })
        },
    )
    Entry(R.string.known_servers, ui.library.servers.size.toString()) { model.show(Page.Servers) }
    val context = LocalContext.current
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    ListItem(
        headlineContent = { Text(stringResource(R.string.about)) },
        supportingContent = { Text(stringResource(R.string.about_text, version, SOURCE)) },
    )
}

@Composable
private fun Entry(name: Int, summary: String?, onClick: () -> Unit) = ListItem(
    headlineContent = { Text(stringResource(name)) },
    supportingContent = { Text(summary.orEmpty()) },
    modifier = Modifier.clickable(onClick = onClick),
)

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
