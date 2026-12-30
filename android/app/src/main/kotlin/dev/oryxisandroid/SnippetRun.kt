package dev.oryxisandroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.Snippet
import uniffi.oryxis_mobile.fillSnippet

/** The shells of [tabs] that are open right now. */
@Composable
fun openShells(tabs: List<Tab>): List<Tab> = tabs.filter {
    val status by it.status.collectAsStateWithLifecycle()
    status == Tab.Status.Open
}

/** What a snippet asks for, and the shells it goes to. */
@Composable
fun RunSnippet(snippet: Snippet, ui: UiState, model: AppModel, onBack: () -> Unit) {
    val shells = openShells(ui.tabs)
    val values = remember { mutableStateListOf(*snippet.variables.toTypedArray()) }
    // The one in front, or the only one.
    val chosen = remember { mutableStateSetOf<Tab>().apply { (ui.current ?: ui.tabs.singleOrNull())?.let(::add) } }
    val goingTo = shells.filter { it in chosen }
    val command = fillSnippet(snippet.command, values)
    var asking by remember { mutableStateOf(false) }
    val send = { run: Boolean -> model.send(command, goingTo, run) }
    Form(
        R.string.run_snippet, ui, onBack, stringResource(R.string.run), goingTo.isNotEmpty(),
        { if (goingTo.size > 1) asking = true else send(true) },
    ) {
        Text(snippet.label, style = MaterialTheme.typography.titleLarge)
        if (values.isNotEmpty()) {
            FormSection(R.string.fill_in) {
                values.forEachIndexed { at, variable ->
                    Field(variable.name, variable.value) { values[at] = variable.copy(value = it) }
                }
            }
        }
        FormSection(R.string.command) {
            SelectionContainer { Text(command, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium) }
        }
        FormSection(R.string.shells) {
            if (shells.isEmpty()) Hint(stringResource(R.string.no_open_shell))
            shells.forEach { tab ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleable(tab in chosen, role = Role.Checkbox) {
                        if (it) chosen += tab else chosen -= tab
                    },
                    Arrangement.spacedBy(Space.gap),
                    Alignment.CenterVertically,
                ) {
                    HostIcon(ui.latest(tab.host), 32.dp)
                    Column(Modifier.weight(1f)) {
                        Text(ui.latest(tab.host).label, style = MaterialTheme.typography.titleMedium)
                        Hint(address(ui.latest(tab.host)))
                    }
                    Checkbox(tab in chosen, null)
                }
            }
        }
        if (goingTo.size == 1) TextButton({ send(false) }) { Text(stringResource(R.string.only_insert)) }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(pluralStringResource(R.plurals.run_on_shells, goingTo.size, goingTo.size)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(Space.small)) {
                    Text(command, fontFamily = FontFamily.Monospace)
                    Text(goingTo.joinToString("\n") { ui.latest(it.host).label })
                }
            },
            confirmButton = {
                TextButton({
                    asking = false
                    send(true)
                }) { Text(stringResource(R.string.run)) }
            },
            dismissButton = { TextButton({ asking = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
