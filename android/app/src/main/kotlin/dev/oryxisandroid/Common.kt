package dev.oryxisandroid

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun Field(
    label: String,
    value: String,
    secret: Boolean = false,
    keyboard: KeyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onDone: (() -> Unit)? = null,
    onChange: (String) -> Unit,
) = OutlinedTextField(
    value = value,
    onValueChange = onChange,
    label = { Text(label) },
    singleLine = true,
    enabled = enabled,
    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
    keyboardOptions = KeyboardOptions(
        autoCorrectEnabled = false,
        keyboardType = keyboard,
        imeAction = if (onDone == null) ImeAction.Default else ImeAction.Done,
    ),
    keyboardActions = KeyboardActions(onDone?.let { { it() } }),
    modifier = modifier.fillMaxWidth(),
)

/** A field of several lines of code. */
@Composable
fun CodeField(label: String, value: String, onChange: (String) -> Unit) = OutlinedTextField(
    value = value,
    onValueChange = onChange,
    label = { Text(label) },
    minLines = 3,
    maxLines = 8,
    textStyle = TextStyle(fontFamily = FontFamily.Monospace),
    // The keyboard type that neither corrects nor learns.
    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
    modifier = Modifier.fillMaxWidth(),
)

/** Choose one of [options], or none when [none] names that choice. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> Choice(
    label: String,
    selected: T?,
    options: List<T>,
    name: (T) -> String,
    none: String? = null,
    onChoose: (T?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(open, { open = it }) {
        OutlinedTextField(
            value = selected?.let(name) ?: none.orEmpty(),
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) },
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
        )
        ExposedDropdownMenu(open, { open = false }) {
            val choose = { value: T? ->
                open = false
                onChoose(value)
            }
            none?.let { DropdownMenuItem({ Text(it) }, { choose(null) }) }
            options.forEach { DropdownMenuItem({ Text(name(it)) }, { choose(it) }) }
        }
    }
}

/** A form over the main sections: back leaves it, [action] finishes it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Form(
    @StringRes title: Int,
    ui: UiState,
    onBack: () -> Unit,
    action: String? = null,
    ready: Boolean = true,
    onDone: () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(title)) },
                navigationIcon = {
                    IconButton(onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
                actions = {
                    if (action != null) TextButton(onDone, enabled = ready && !ui.busy) { Text(action) }
                },
            )
        },
    ) { insets ->
        Column(Modifier.padding(insets).imePadding().fillMaxSize()) {
            Status(ui)
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

/** What the last call is doing, or why it failed. */
@Composable
fun Status(ui: UiState) {
    Box(Modifier.fillMaxWidth()) { if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth()) }
    ui.error?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
}

@Composable
fun ConfirmDelete(name: String, onCancel: () -> Unit, onDelete: () -> Unit) = AlertDialog(
    onDismissRequest = onCancel,
    title = { Text(stringResource(R.string.delete_question, name)) },
    text = { Text(stringResource(R.string.delete_text)) },
    confirmButton = { TextButton(onDelete) { Text(stringResource(R.string.delete)) } },
    dismissButton = { TextButton(onCancel) { Text(stringResource(R.string.cancel)) } },
)

/** The delete button of a form, with its question. */
@Composable
fun DeleteButton(name: String, enabled: Boolean, onDelete: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    TextButton({ asking = true }, enabled = enabled) {
        Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
    }
    if (asking) {
        ConfirmDelete(name, { asking = false }) {
            asking = false
            onDelete()
        }
    }
}
