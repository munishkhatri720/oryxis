package dev.oryxisandroid

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import uniffi.oryxis_mobile.ConfigHost

/** Hosts from a computer's `~/.ssh/config`: look first, then choose. */
@Composable
fun SshConfigImport(ui: UiState, model: AppModel, onBack: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var hosts by remember { mutableStateOf<List<ConfigHost>?>(null) }
    val chosen = remember { mutableStateSetOf<Int>() }
    var key by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { file ->
        if (file != null) {
            model.readSshConfig(file) { read, found ->
                text = read
                hosts = found
                chosen.clear()
                found.forEachIndexed { at, host -> if (!host.known && !host.needsProgram) chosen += at }
            }
        }
    }
    val found = hosts
    Form(
        R.string.ssh_config, ui, onBack,
        if (found.isNullOrEmpty()) null else pluralStringResource(R.plurals.import_hosts, chosen.size, chosen.size),
        chosen.isNotEmpty(),
        { model.importSshConfig(text, chosen.sorted(), key) },
    ) {
        Hint(stringResource(R.string.ssh_config_text))
        SideButton(R.string.choose_file, R.drawable.ic_file, !ui.busy) {
            model.leavingBriefly = true
            picker.launch(arrayOf("*/*"))
        }
        if (found == null) return@Form
        if (found.isEmpty()) {
            Note(stringResource(R.string.ssh_config_empty))
            return@Form
        }
        RowGroup {
            found.forEachIndexed { at, host ->
                val toggle = { if (at in chosen) chosen -= at else chosen += at }
                ItemRow(host.label, onClick = toggle, trailing = { Checkbox(at in chosen, { toggle() }) }) {
                    val user = host.username?.let { "$it@" }.orEmpty()
                    val port = if (host.port.toInt() == 22) "" else ":${host.port}"
                    Text("$user${host.hostname}$port")
                    host.jumpHost?.let { Text(stringResource(R.string.through, it)) }
                    if (host.known) Text(stringResource(R.string.already_here))
                    if (host.needsProgram) Text(stringResource(R.string.needs_program))
                }
            }
        }
        FormSection(R.string.login) {
            if (found.any { it.namesKey }) Hint(stringResource(R.string.keys_stay_behind))
            Choice(
                stringResource(R.string.key), ui.library.keys.find { it.id == key }, ui.library.keys, { it.label },
                stringResource(R.string.ask_for_password),
            ) { key = it?.id }
        }
    }
}
