package dev.oryxisandroid

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun Field(
    label: String,
    value: String,
    secret: Boolean = false,
    keyboard: KeyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    /** Under the field: what it is for, or in [error] why it cannot stay so. */
    help: String? = null,
    error: String? = null,
    onDone: (() -> Unit)? = null,
    onChange: (String) -> Unit,
) = OutlinedTextField(
    value = value,
    onValueChange = onChange,
    label = { Text(label) },
    supportingText = (error ?: help)?.let { { Text(it) } },
    isError = error != null,
    singleLine = true,
    shape = MaterialTheme.shapes.small,
    enabled = enabled,
    visualTransformation = if (secret) PasswordVisualTransformation() else covered(keyboard == KeyboardType.Uri),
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
    shape = MaterialTheme.shapes.small,
    minLines = 3,
    maxLines = 8,
    textStyle = TextStyle(fontFamily = FontFamily.Monospace),
    visualTransformation = covered(false),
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
    help: String? = null,
    onChoose: (T?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(open, { open = it }) {
        OutlinedTextField(
            value = selected?.let(name) ?: none.orEmpty(),
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            supportingText = help?.let { { Text(it) } },
            visualTransformation = covered(false),
            shape = MaterialTheme.shapes.small,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) },
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
        )
        ExposedDropdownMenu(open, { open = false }, Modifier.feelsTaps()) {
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
    /** Right below what went wrong, wherever the form is scrolled to. */
    wayOut: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(onBack = onBack)
    val low = isLow()
    val scrolling = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        Modifier.nestedScroll(scrolling.nestedScrollConnection),
        topBar = {
            PageBar(stringResource(title), onBack, scrolling) {
                if (action != null && low) {
                    Button(onDone, Modifier.padding(end = Space.small), ready && !ui.busy) { Text(action) }
                }
            }
        },
        bottomBar = {
            // Above the keyboard, too: a form is finished from anywhere in it.
            if (action != null && !low) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                        .padding(horizontal = Space.page, vertical = Space.small),
                    Alignment.Center,
                ) {
                    Button(
                        onDone, Modifier.widthIn(max = Space.widest).fillMaxWidth().heightIn(min = 52.dp), ready && !ui.busy,
                    ) { Text(action, style = MaterialTheme.typography.titleMedium) }
                }
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { insets ->
        Column(
            Modifier.padding(insets).consumeWindowInsets(insets).fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Status(ui)
            wayOut?.let { Box(Modifier.padding(horizontal = Space.page)) { it() } }
            Column(
                Modifier.verticalScroll(rememberScrollState()).widthIn(max = Space.widest).fillMaxWidth()
                    .padding(start = Space.page, top = Space.small, end = Space.page, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(Space.gap),
                content = content,
            )
        }
    }
}

/** The bar of a page that Back leaves. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageBar(
    title: String,
    onBack: () -> Unit,
    scrolling: TopAppBarScrollBehavior? = null,
    actions: @Composable RowScope.() -> Unit = {},
) = TopAppBar(
    title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    navigationIcon = {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
    },
    actions = actions,
    expandedHeight = if (isLow()) 48.dp else 64.dp,
    scrollBehavior = scrolling,
)

/** Fields that belong together, under a heading. */
@Composable
fun FormSection(@StringRes title: Int? = null, content: @Composable ColumnScope.() -> Unit) = Column {
    if (title != null) SectionLabel(stringResource(title))
    Surface(Modifier.fillMaxWidth(), MaterialTheme.shapes.large, MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(Space.page), Arrangement.spacedBy(Space.gap), content = content)
    }
}

/** What most people never need: closed, until it is asked for. */
@Composable
fun Advanced(open: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    var shown by remember { mutableStateOf(open) }
    val turn by animateFloatAsState(if (shown) 180f else 0f)
    val state = stringResource(if (shown) R.string.is_open else R.string.is_closed)
    Surface(Modifier.fillMaxWidth(), MaterialTheme.shapes.large, MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable { shown = !shown }.semantics { stateDescription = state }
                    .heightIn(min = 56.dp).padding(horizontal = Space.page),
                Arrangement.SpaceBetween,
                Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.advanced), style = MaterialTheme.typography.titleMedium)
                Icon(Icons.Filled.KeyboardArrowDown, null, Modifier.rotate(turn))
            }
            AnimatedVisibility(shown) {
                Column(
                    Modifier.padding(start = Space.page, end = Space.page, bottom = Space.page),
                    Arrangement.spacedBy(Space.gap),
                    content = content,
                )
            }
        }
    }
}

/** A few words that explain what is around them. */
@Composable
fun Hint(text: String) = Text(
    text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
)

/** What the last call is doing, or why it failed. */
@Composable
fun Status(ui: UiState) {
    Box(Modifier.fillMaxWidth()) { if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth()) }
    ui.error?.let {
        Note(it, isError = true, Modifier.widthIn(max = Space.widest).padding(horizontal = Space.page, vertical = Space.small))
    }
}

@Composable
fun ConfirmDelete(name: String, onCancel: () -> Unit, onDelete: () -> Unit) = AlertDialog(
    onDismissRequest = onCancel,
    title = { Text(stringResource(R.string.delete_question, name)) },
    text = { Text(stringResource(R.string.delete_text)) },
    confirmButton = {
        TextButton(onDelete) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
    },
    dismissButton = { TextButton(onCancel) { Text(stringResource(R.string.cancel)) } },
)

/** The delete button of a form, with its question. */
@Composable
fun DeleteButton(name: String, enabled: Boolean, onDelete: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    DangerButton(R.string.delete, enabled, R.drawable.ic_delete) { asking = true }
    if (asking) {
        ConfirmDelete(name, { asking = false }) {
            asking = false
            onDelete()
        }
    }
}

@Composable
fun DangerButton(@StringRes name: Int, enabled: Boolean, @DrawableRes icon: Int, onClick: () -> Unit) = TextButton(
    onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled,
    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
) {
    Glyph(icon, size = 20.dp)
    Text(stringResource(name), Modifier.padding(start = Space.small))
}

/** A button with an icon, of the second rank. */
@Composable
fun SideButton(@StringRes name: Int, @DrawableRes icon: Int, enabled: Boolean = true, onClick: () -> Unit) =
    FilledTonalButton(onClick, enabled = enabled, contentPadding = ButtonDefaults.ButtonWithIconContentPadding) {
        Glyph(icon, size = 18.dp)
        Text(stringResource(name), Modifier.padding(start = Space.small))
    }
