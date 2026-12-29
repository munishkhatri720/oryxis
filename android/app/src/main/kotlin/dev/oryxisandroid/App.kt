package dev.oryxisandroid

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.HostKeyDecision

private enum class Section(@StringRes val title: Int, val icon: ImageVector?) {
    Hosts(R.string.hosts, Icons.Filled.Home),
    Keys(R.string.keys, Icons.Filled.Person),
    Snippets(R.string.snippets, Icons.AutoMirrored.Filled.List),
    Forwards(R.string.forwards, null),
    Settings(R.string.settings, Icons.Filled.Settings),
}

@Composable
fun App(model: AppModel) {
    val ui by model.ui.collectAsStateWithLifecycle()
    Surface(Modifier.fillMaxSize()) {
        when (ui.phase) {
            // Empty for a moment; for good only if the vault cannot be opened.
            Phase.Loading -> Column(Modifier.safeDrawingPadding()) { ui.error?.let { Text(it, Modifier.padding(16.dp)) } }
            Phase.Create -> if (ui.page == Page.Restore) {
                Restore(ui, model) { model.show(null as Page?) }
            } else {
                CreateVault(ui, model)
            }
            Phase.Locked -> UnlockVault(ui, model)
            Phase.Open -> OpenVault(ui, model)
        }
    }
}

@Composable
private fun OpenVault(ui: UiState, model: AppModel) {
    // Kept here, so a form or a shell returns to the section it left.
    var section by rememberSaveable { mutableStateOf(Section.Hosts) }
    val back = { model.show(null as Page?) }
    val tab = ui.current
    when (val page = ui.page) {
        is Page.EditHost -> EditHost(page.host, ui, model, back)
        is Page.EditIdentity -> EditIdentity(page.identity, ui, model, back)
        is Page.EditSnippet -> EditSnippet(page.snippet, ui, model, back)
        is Page.EditForward -> EditForward(page.rule, ui, model, back)
        is Page.EditDesktop -> EditDesktop(page.host, ui, model, back)
        is Page.Desktop -> DesktopScreen(page.desktop, model)
        is Page.Files -> Files(page.browser, ui.copied, model, back)
        Page.GenerateKey -> GenerateKey(ui, model, back)
        Page.ImportKey -> ImportKey(ui, model, back)
        Page.Servers -> Servers(ui, model, back)
        Page.Backup -> Backup(ui, model, back)
        Page.Recovery -> Recovery(ui, model, back)
        Page.Reconnect -> Reconnect(ui, model) { model.show(Page.Backup) }
        Page.ExportFile -> ExportFile(ui, model, back)
        Page.ImportFile -> ImportFile(ui, model, back)
        Page.Sync -> Sync(ui, model, back)
        Page.Pair -> PairDevice(ui, model)
        // Only for a phone without a vault.
        Page.Restore -> Unit
        null -> if (tab != null) TerminalScreen(tab, ui, model) else Sections(section, { section = it }, ui, model)
    }
    when (val question = ui.question) {
        is Question.HostKey -> HostKeyDialog(question)
        is Question.Login -> LoginDialog(question)
        is Question.Unencrypted -> UnencryptedDialog(question)
        null -> if (ui.link != null) LinkDialog(model)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Sections(section: Section, onSection: (Section) -> Unit, ui: UiState, model: AppModel) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(section.title)) },
                actions = {
                    IconButton({ model.lock(byHand = true) }) { Icon(Icons.Filled.Lock, stringResource(R.string.lock)) }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                Section.entries.forEach {
                    NavigationBarItem(
                        selected = it == section,
                        onClick = { onSection(it) },
                        icon = {
                            if (it.icon != null) Icon(it.icon, null) else Icon(painterResource(R.drawable.ic_forward), null)
                        },
                        label = { Text(stringResource(it.title)) },
                    )
                }
            }
        },
        floatingActionButton = {
            when (section) {
                Section.Hosts -> AddButton { model.show(Page.EditHost(null)) }
                Section.Keys -> AddKeyMenu(model)
                Section.Snippets -> AddButton { model.show(Page.EditSnippet(null)) }
                Section.Forwards -> AddButton { model.show(Page.EditForward(null)) }
                Section.Settings -> Unit
            }
        },
    ) { insets ->
        Column(Modifier.padding(insets)) {
            Status(ui)
            when (section) {
                Section.Hosts -> Hosts(ui, model)
                Section.Keys -> Keys(ui, model)
                Section.Snippets -> Snippets(ui, model)
                Section.Forwards -> Forwards(ui, model)
                Section.Settings -> SettingsList(ui, model)
            }
        }
    }
}

@Composable
private fun AddButton(onClick: () -> Unit) =
    FloatingActionButton(onClick) { Icon(Icons.Filled.Add, stringResource(R.string.add)) }

@Composable
private fun AddKeyMenu(model: AppModel) {
    var open by remember { mutableStateOf(false) }
    AddButton { open = true }
    DropdownMenu(open, { open = false }) {
        listOf(
            R.string.generate_key to Page.GenerateKey,
            R.string.import_key to Page.ImportKey,
            R.string.new_identity to Page.EditIdentity(null),
        ).forEach { (name, page) ->
            DropdownMenuItem({ Text(stringResource(name)) }, {
                open = false
                model.show(page)
            })
        }
    }
}

@Composable
private fun HostKeyDialog(question: Question.HostKey) {
    val prompt = question.prompt
    val previous = prompt.previousFingerprint
    val answer = { decision: HostKeyDecision ->
        question.answer.complete(decision)
        Unit
    }
    AlertDialog(
        onDismissRequest = { answer(HostKeyDecision.REJECT) },
        title = { Text(stringResource(if (previous == null) R.string.new_host_title else R.string.changed_host_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (previous == null) R.string.new_host_text else R.string.changed_host_text))
                Text("${prompt.hostname}:${prompt.port} (${prompt.keyType})")
                Text(prompt.fingerprint, fontFamily = FontFamily.Monospace)
                previous?.let { Text(stringResource(R.string.previous_fingerprint, it)) }
            }
        },
        // A changed key is refused, until the old one is forgotten in the
        // settings: a decision, not a tap in a hurry.
        confirmButton = {
            if (previous == null) {
                TextButton({ answer(HostKeyDecision.TRUST) }) { Text(stringResource(R.string.trust)) }
            }
        },
        dismissButton = {
            if (previous == null) {
                TextButton({ answer(HostKeyDecision.ONCE) }) { Text(stringResource(R.string.just_once)) }
            }
            TextButton({ answer(HostKeyDecision.REJECT) }) { Text(stringResource(R.string.reject)) }
        },
    )
}

@Composable
private fun LoginDialog(question: Question.Login) {
    val prompt = question.prompt
    val answers = remember(question) { mutableStateListOf(*Array(prompt.fields.size) { "" }) }
    AlertDialog(
        onDismissRequest = { question.answer.complete(null) },
        title = { Text(prompt.title.ifBlank { stringResource(R.string.login) }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                // Only this is ours: the server words the rest as it likes.
                Text(stringResource(R.string.login_for, prompt.host), style = MaterialTheme.typography.bodySmall)
                if (prompt.instructions.isNotBlank()) Text(prompt.instructions)
                prompt.fields.forEachIndexed { i, field ->
                    Field(field.label, answers[i], secret = !field.echo) { answers[i] = it }
                }
            }
        },
        confirmButton = {
            TextButton({ question.answer.complete(answers.toList()) }) { Text(stringResource(R.string.submit)) }
        },
        dismissButton = {
            TextButton({ question.answer.complete(null) }) { Text(stringResource(R.string.cancel)) }
        },
    )
}
