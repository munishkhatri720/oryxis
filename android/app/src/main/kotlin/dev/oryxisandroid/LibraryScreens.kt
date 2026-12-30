package dev.oryxisandroid

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.Identity
import uniffi.oryxis_mobile.IdentityDraft
import uniffi.oryxis_mobile.Key
import uniffi.oryxis_mobile.KeyKind
import uniffi.oryxis_mobile.Snippet
import uniffi.oryxis_mobile.SnippetDraft
import java.io.ByteArrayOutputStream
import java.io.IOException

@Composable
fun Keys(ui: UiState, model: AppModel) {
    var shown by remember { mutableStateOf<Key?>(null) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = Space.button)) {
        if (ui.library.keys.isEmpty()) {
            item {
                val generate = stringResource(R.string.generate_key)
                EmptyState(R.string.no_keys, R.string.no_keys_text, generate, { model.show(Page.GenerateKey) }) {
                    Picture(R.drawable.ic_key)
                }
            }
        } else {
            label { stringResource(R.string.ssh_keys) }
        }
        rows(ui.library.keys, { it.id }) { key, shape ->
            ItemRow(key.label, shape, { IconTile(R.drawable.ic_key) }, onClick = { shown = key }) {
                Text(if (key.hasPrivate) key.algorithm else stringResource(R.string.public_only))
                Text(
                    key.fingerprint, maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        label { stringResource(R.string.identities) }
        if (ui.library.identities.isEmpty()) {
            item {
                Quiet {
                    Text(stringResource(R.string.identities_hint), Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
                }
            }
        }
        rows(ui.library.identities, { it.id }) { identity, shape ->
            ItemRow(
                identity.label, shape, { IconTile(R.drawable.ic_identity) },
                onClick = { model.show(Page.EditIdentity(identity)) },
                detail = identity.username?.let { { Text(it) } },
            )
        }
    }
    shown?.let { key ->
        KeyDialog(key, { shown = null }, model::copy) {
            shown = null
            model.delete(key)
        }
    }
}

@Composable
private fun KeyDialog(key: Key, onClose: () -> Unit, onCopy: (String) -> Unit, onDelete: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    icon = { Glyph(R.drawable.ic_key) },
    title = { Text(key.label) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            Text(key.fingerprint, fontFamily = FontFamily.Monospace)
            Text(stringResource(R.string.public_key_hint))
            SelectionContainer { Text(key.publicKey, fontFamily = FontFamily.Monospace) }
            DeleteButton(key.label, enabled = true, onDelete)
        }
    },
    confirmButton = {
        TextButton({
            onCopy(key.publicKey)
            onClose()
        }) { Text(stringResource(R.string.copy_public_key)) }
    },
    dismissButton = { TextButton(onClose) { Text(stringResource(R.string.close)) } },
)

/** The key a login uses, with the ways to get one. */
@Composable
fun KeyChoice(key: String?, ui: UiState, model: AppModel, onAdd: (Page) -> Unit, onChoose: (String?) -> Unit) {
    val chosen = ui.library.keys.find { it.id == key }
    Choice(
        stringResource(R.string.ssh_key),
        chosen,
        ui.library.keys.filter { it.hasPrivate },
        { it.label },
        stringResource(R.string.none),
    ) { onChoose(it?.id) }
    if (chosen == null) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SideButton(R.string.generate_key, R.drawable.ic_add) { onAdd(Page.GenerateKey) }
            SideButton(R.string.import_key, R.drawable.ic_file) { onAdd(Page.ImportKey) }
        }
    } else {
        Hint(stringResource(R.string.key_on_server))
        SideButton(R.string.copy_public_key, R.drawable.ic_copy) { model.copy(chosen.publicKey) }
    }
}

/** Over a form, which keeps what was typed into it. */
@Composable
fun AddKey(how: Page, ui: UiState, model: AppModel, onClose: () -> Unit, onAdded: (String) -> Unit) {
    val added = { id: String ->
        onAdded(id)
        onClose()
    }
    if (how == Page.ImportKey) ImportKey(ui, model, onClose, added) else GenerateKey(ui, model, onClose, added)
}

/** [onMade] gets the key's id; without it, the page closes. */
@Composable
fun GenerateKey(ui: UiState, model: AppModel, onBack: () -> Unit, onMade: ((String) -> Unit)? = null) {
    var name by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(KeyKind.ED25519) }
    val names = mapOf(
        KeyKind.ED25519 to stringResource(R.string.key_kind_ed25519),
        KeyKind.RSA4096 to stringResource(R.string.key_kind_rsa),
        KeyKind.ECDSA_P256 to stringResource(R.string.key_kind_ecdsa),
    )
    Form(
        R.string.generate_key, ui, onBack, stringResource(R.string.generate), name.isNotBlank(),
        { model.generateKey(name, kind, onMade) },
    ) {
        FormSection {
            Field(stringResource(R.string.name), name) { name = it }
            Choice(stringResource(R.string.key), kind, names.keys.toList(), names::getValue) { if (it != null) kind = it }
        }
    }
}

@Composable
fun ImportKey(ui: UiState, model: AppModel, onBack: () -> Unit, onMade: ((String) -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var unreadable by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { file ->
        if (file != null) {
            scope.launch {
                val read = readKey(context, file)
                unreadable = read == null
                text = read.orEmpty()
            }
        }
    }
    Form(
        R.string.import_key, ui, onBack, stringResource(R.string.import_action), name.isNotBlank() && text.isNotBlank(),
        { model.importKey(name, text, passphrase.ifEmpty { null }, onMade) },
    ) {
        FormSection {
            Field(stringResource(R.string.name), name) { name = it }
            SideButton(R.string.choose_file, R.drawable.ic_file) {
                model.leavingBriefly = true
                picker.launch(arrayOf("*/*"))
            }
            if (unreadable) Note(stringResource(R.string.file_unreadable), isError = true)
            CodeField(stringResource(R.string.key_text), text) { text = it }
            Field(stringResource(R.string.passphrase), passphrase, secret = true) { passphrase = it }
        }
    }
}

/** A key file is a few kilobytes of text: anything else is not one. */
private suspend fun readKey(context: Context, file: Uri): String? = withContext(Dispatchers.IO) {
    try {
        readFile(context, file, limit = 64 * 1024)?.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        null
    }
}

/** `null` when it cannot be read or is longer than [limit]. */
fun readFile(context: Context, file: Uri, limit: Int): ByteArray? = try {
    context.contentResolver.openInputStream(file)?.use { input ->
        val read = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (read.size() <= limit) {
            val size = input.read(buffer)
            if (size < 0) break
            read.write(buffer, 0, size)
        }
        read.toByteArray().takeIf { it.size <= limit }
    }
} catch (_: IOException) {
    null
} catch (_: RuntimeException) {
    // Another app's exception, of any kind.
    null
}

@Composable
fun EditIdentity(identity: Identity?, ui: UiState, model: AppModel, onBack: () -> Unit) {
    var label by remember { mutableStateOf(identity?.label.orEmpty()) }
    var username by remember { mutableStateOf(identity?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var hasPassword by remember { mutableStateOf(identity?.hasPassword == true) }
    var key by remember { mutableStateOf(identity?.keyId) }
    var addingKey by remember { mutableStateOf<Page?>(null) }
    if (addingKey != null) {
        AddKey(addingKey!!, ui, model, { addingKey = null }) { key = it }
        return
    }
    Form(
        if (identity == null) R.string.new_identity else R.string.edit_identity,
        ui, onBack, stringResource(R.string.save), label.isNotBlank(),
        {
            val changed = password.ifEmpty { if (identity?.hasPassword == true && !hasPassword) "" else null }
            model.save(IdentityDraft(identity?.id, label, username, changed, key))
        },
    ) {
        FormSection {
            Field(stringResource(R.string.name), label, help = stringResource(R.string.identities_hint)) { label = it }
        }
        FormSection(R.string.login) {
            Field(stringResource(R.string.username), username) { username = it }
            Field(
                stringResource(if (hasPassword) R.string.saved_password else R.string.password), password, secret = true,
            ) { password = it }
            if (hasPassword) TextButton({ hasPassword = false }) { Text(stringResource(R.string.forget_password)) }
            KeyChoice(key, ui, model, { addingKey = it }) { key = it }
        }
        if (identity != null) DeleteButton(identity.label, !ui.busy) { model.delete(identity) }
    }
}

@Composable
fun Snippets(ui: UiState, model: AppModel) {
    val anyOpen = openShells(ui.tabs).isNotEmpty()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = Space.small, bottom = Space.button)) {
        if (ui.library.snippets.isEmpty()) {
            item {
                val add = stringResource(R.string.new_snippet)
                EmptyState(R.string.no_snippets, R.string.no_snippets_text, add, { model.show(Page.EditSnippet(null)) }) {
                    Picture(R.drawable.ic_snippet)
                }
            }
        }
        rows(ui.library.snippets, { it.id }) { snippet, shape ->
            ItemRow(
                snippet.label, shape, { IconTile(R.drawable.ic_snippet) }, enabled = snippet.simple,
                onClick = { model.show(Page.EditSnippet(snippet)) },
                trailing = if (!snippet.simple || !anyOpen) null else {
                    { TextButton({ model.show(Page.RunSnippet(snippet)) }) { Text(stringResource(R.string.run)) } }
                },
            ) { if (snippet.simple) CommandLine(snippet) else Text(stringResource(R.string.several_steps)) }
        }
    }
}

@Composable
fun CommandLine(snippet: Snippet) = Text(
    snippet.command,
    fontFamily = FontFamily.Monospace,
    maxLines = 2,
    overflow = TextOverflow.Ellipsis,
)

@Composable
fun EditSnippet(snippet: Snippet?, ui: UiState, model: AppModel, onBack: () -> Unit) {
    var label by remember { mutableStateOf(snippet?.label.orEmpty()) }
    var command by remember { mutableStateOf(snippet?.command.orEmpty()) }
    Form(
        if (snippet == null) R.string.new_snippet else R.string.edit_snippet,
        ui, onBack, stringResource(R.string.save), label.isNotBlank() && command.isNotBlank(),
        { model.save(SnippetDraft(snippet?.id, label, command)) },
    ) {
        FormSection {
            Field(stringResource(R.string.name), label) { label = it }
            CodeField(stringResource(R.string.command), command) { command = it }
            Hint(stringResource(R.string.variables_text))
        }
        if (snippet != null) DeleteButton(snippet.label, !ui.busy) { model.delete(snippet) }
    }
}
