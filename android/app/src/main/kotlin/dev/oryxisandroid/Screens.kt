package dev.oryxisandroid

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostAuth
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.HostKeyDecision

@Composable
fun App(model: AppModel) {
    val ui by model.ui.collectAsStateWithLifecycle()
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            when (ui.phase) {
                Phase.Loading -> Unit
                Phase.Create -> CreateVault(ui.busy, model::create)
                Phase.Locked -> UnlockVault(ui.busy, model::unlock)
                Phase.Open -> OpenVault(ui, model)
            }
        }
    }
    when (val question = ui.question) {
        is Question.HostKey -> HostKeyDialog(question)
        is Question.Login -> LoginDialog(question)
        null -> Unit
    }
}

@Composable
private fun Title(@StringRes text: Int) = Text(stringResource(text), style = MaterialTheme.typography.headlineSmall)

@Composable
private fun Field(
    label: String,
    value: String,
    secret: Boolean = false,
    keyboard: KeyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
    onChange: (String) -> Unit,
) = OutlinedTextField(
    value = value,
    onValueChange = onChange,
    label = { Text(label) },
    singleLine = true,
    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = keyboard),
    modifier = Modifier.fillMaxWidth(),
)

@Composable
private fun CreateVault(busy: Boolean, onCreate: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    Title(R.string.create_title)
    Text(stringResource(R.string.create_hint))
    Field(stringResource(R.string.vault_password), password, secret = true) { password = it }
    Field(stringResource(R.string.repeat_password), repeated, secret = true) { repeated = it }
    if (repeated.isNotEmpty() && repeated != password) {
        Text(stringResource(R.string.passwords_differ), color = MaterialTheme.colorScheme.error)
    }
    Button({ onCreate(password) }, enabled = !busy && password.isNotEmpty() && password == repeated) {
        Text(stringResource(R.string.create))
    }
}

@Composable
private fun UnlockVault(busy: Boolean, onUnlock: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    Title(R.string.unlock_title)
    Field(stringResource(R.string.vault_password), password, secret = true) { password = it }
    Button({ onUnlock(password) }, enabled = !busy && password.isNotEmpty()) {
        Text(stringResource(R.string.unlock))
    }
}

@Composable
private fun OpenVault(ui: UiState, model: AppModel) {
    var opened by remember { mutableStateOf<Host?>(null) }
    var adding by remember { mutableStateOf(false) }
    val back = {
        opened = null
        adding = false
        model.clear()
    }
    BackHandler(enabled = adding || opened != null, onBack = back)
    val host = opened
    when {
        adding -> AddHost(ui.busy, back) {
            model.save(it)
            adding = false
        }
        host != null -> RunCommand(host, ui, back, { model.run(host, it) }) {
            model.delete(host)
            opened = null
        }
        else -> {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Title(R.string.hosts)
                TextButton(model::lock, enabled = !ui.busy) { Text(stringResource(R.string.lock)) }
            }
            if (ui.hosts.isEmpty()) Text(stringResource(R.string.no_hosts))
            ui.hosts.forEach {
                ListItem(
                    headlineContent = { Text(it.label) },
                    supportingContent = { Text("${it.hostname}:${it.port}") },
                    modifier = Modifier.clickable(enabled = it.supported) { opened = it },
                )
            }
            Button({ adding = true }) { Text(stringResource(R.string.add_host)) }
        }
    }
}

@Composable
private fun AddHost(busy: Boolean, onBack: () -> Unit, onSave: (HostDraft) -> Unit) {
    var address by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("22") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val portNumber = port.toUShortOrNull()?.takeIf { it > 0u }
    Title(R.string.add_host)
    Field(stringResource(R.string.address), address) { address = it }
    Field(stringResource(R.string.port), port, keyboard = KeyboardType.Number) { port = it }
    Field(stringResource(R.string.username), username) { username = it }
    Field(stringResource(R.string.password), password, secret = true) { password = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            {
                onSave(
                    HostDraft(
                        id = null,
                        label = "",
                        hostname = address,
                        port = portNumber ?: 22u,
                        username = username,
                        // With no password stored, ask for it on connect.
                        auth = if (password.isEmpty()) HostAuth.ASK_PASSWORD else HostAuth.AUTO,
                        password = password,
                    ),
                )
            },
            enabled = !busy && address.isNotBlank() && portNumber != null,
        ) { Text(stringResource(R.string.save)) }
        TextButton(onBack) { Text(stringResource(R.string.back)) }
    }
}

@Composable
private fun RunCommand(host: Host, ui: UiState, onBack: () -> Unit, onRun: (String) -> Unit, onDelete: () -> Unit) {
    var command by remember { mutableStateOf("uname -a") }
    Text(host.label, style = MaterialTheme.typography.headlineSmall)
    Field(stringResource(R.string.command), command) { command = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ onRun(command) }, enabled = !ui.busy && command.isNotBlank()) { Text(stringResource(R.string.run)) }
        TextButton(onBack) { Text(stringResource(R.string.back)) }
        TextButton(onDelete, enabled = !ui.busy) { Text(stringResource(R.string.delete)) }
    }
    ui.result?.let {
        SelectionContainer { Text(it.stdout + it.stderr, fontFamily = FontFamily.Monospace) }
        Text(stringResource(R.string.exit_code, it.exitCode.toInt()))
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (previous == null) R.string.new_host_text else R.string.changed_host_text))
                Text("${prompt.hostname}:${prompt.port} (${prompt.keyType})")
                Text(prompt.fingerprint, fontFamily = FontFamily.Monospace)
                previous?.let { Text(stringResource(R.string.previous_fingerprint, it)) }
            }
        },
        // A changed key is never one tap away from being trusted for good.
        confirmButton = {
            if (previous == null) {
                TextButton({ answer(HostKeyDecision.TRUST) }) { Text(stringResource(R.string.trust)) }
            }
        },
        dismissButton = {
            TextButton({ answer(HostKeyDecision.ONCE) }) { Text(stringResource(R.string.just_once)) }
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
