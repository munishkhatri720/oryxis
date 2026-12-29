package dev.oryxisandroid

import android.app.Activity
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.launch

/** A screen in front of the vault: the mark, a title, and what is to be done. */
@Composable
private fun Gate(@StringRes title: Int, ui: UiState, error: String?, content: @Composable ColumnScope.() -> Unit) =
    Box(Modifier.safeDrawingPadding().fillMaxSize()) {
        if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(
            // Scrolls when the keyboard or a large font leaves little room.
            Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()).widthIn(max = 420.dp).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.page),
        ) {
            if (!isLow()) Mark(96.dp)
            Text(
                stringResource(title),
                Modifier.padding(vertical = Space.small).semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            error?.let { Note(it, isError = true) }
            content()
        }
    }

@Composable
private fun Remember(checked: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
        .toggleable(checked, role = Role.Checkbox, onValueChange = onChange),
    verticalAlignment = Alignment.CenterVertically,
) {
    Checkbox(checked, null, Modifier.padding(Space.gap))
    Text(stringResource(R.string.remember), Modifier.padding(end = Space.small), style = MaterialTheme.typography.bodyMedium)
}

/** The one thing a gate is there for. */
@Composable
private fun GateButton(@StringRes name: Int, enabled: Boolean, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled) {
        Text(stringResource(name), style = MaterialTheme.typography.titleMedium)
    }

@Composable
fun CreateVault(ui: UiState, model: AppModel) = Gate(R.string.create_title, ui, ui.error) {
    val activity = LocalActivity.current ?: return@Gate
    val scope = rememberCoroutineScope()
    val canRemember = remember { model.biometrics.isAvailable() }
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var save by remember { mutableStateOf(false) }
    Text(
        stringResource(R.string.create_hint), color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
    NewPassword(password, repeated, { password = it }) { repeated = it }
    if (canRemember) Remember(save) { save = it }
    GateButton(R.string.create, !ui.busy && password.isNotEmpty() && password == repeated) {
        scope.launch {
            if (save) model.biometrics.turnOn(activity, password)
            model.create(password)
        }
    }
    TextButton({ model.show(Page.Restore) }, enabled = !ui.busy) { Text(stringResource(R.string.restore_title)) }
}

/** A password to be set, typed twice. */
@Composable
fun NewPassword(password: String, repeated: String, onPassword: (String) -> Unit, onRepeated: (String) -> Unit) {
    Field(stringResource(R.string.new_password), password, secret = true, onChange = onPassword)
    Field(
        stringResource(R.string.repeat_password), repeated, secret = true,
        error = if (repeated.isNotEmpty() && repeated != password) stringResource(R.string.passwords_differ) else null,
        onChange = onRepeated,
    )
}

/** What a locked app shows. With the biometric unlock on, the system asks
 *  for a scan by itself, and the password only on request. */
@Composable
fun UnlockVault(ui: UiState, model: AppModel) {
    val activity = LocalActivity.current ?: return
    val scope = rememberCoroutineScope()
    val isOn by model.biometrics.isOn.collectAsStateWithLifecycle()
    var typing by rememberSaveable { mutableStateOf(false) }
    var invalidated by rememberSaveable { mutableStateOf(false) }

    suspend fun scan() {
        when (val opened = model.biometrics.open(activity)) {
            is BiometricUnlock.Opened.Password -> model.unlock(opened.password, saved = true)
            BiometricUnlock.Opened.Invalidated -> invalidated = true
            BiometricUnlock.Opened.UsePassword -> typing = true
            BiometricUnlock.Opened.Nothing -> Unit
        }
    }
    // Ask at once, and again on every return, but only in front: the vault
    // also locks behind another app, where the system refuses to scan.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            lifecycle.withResumed {}
            if (isOn && model.scanAtOnce && !typing) scan()
        }
    }

    val problem = ui.error ?: if (invalidated) stringResource(R.string.biometrics_changed) else null
    Gate(R.string.locked_title, ui, problem) {
        if (isOn && !typing) {
            Button(
                { scope.launch { scan() } }, Modifier.heightIn(min = 52.dp), !ui.busy,
                contentPadding = PaddingValues(horizontal = 28.dp),
            ) {
                Glyph(R.drawable.ic_fingerprint)
                Text(
                    stringResource(R.string.unlock), Modifier.padding(start = Space.small),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            TextButton({ typing = true }, enabled = !ui.busy) { Text(stringResource(R.string.use_password)) }
        } else {
            TypedUnlock(ui, model, activity, isOn, focused = typing)
            if (isOn) {
                TextButton(
                    {
                        typing = false
                        scope.launch { scan() }
                    },
                    enabled = !ui.busy,
                ) { Text(stringResource(R.string.use_biometrics)) }
            }
        }
    }
}

@Composable
private fun TypedUnlock(ui: UiState, model: AppModel, activity: Activity, isOn: Boolean, focused: Boolean) {
    val scope = rememberCoroutineScope()
    val canRemember = remember { model.biometrics.isAvailable() }
    var password by remember { mutableStateOf("") }
    var save by remember { mutableStateOf(false) }
    val ready = !ui.busy && password.isNotEmpty()
    // Not a local function: two references to one are equal, whatever they
    // captured, so the field would keep the first.
    val unlock: () -> Unit = {
        if (ready) {
            scope.launch {
                if (save && !isOn) model.biometrics.turnOn(activity, password)
                model.unlock(password, saved = save)
            }
        }
    }
    val focus = remember { FocusRequester() }
    // Who asked for the field wants to type.
    LaunchedEffect(Unit) { if (focused) focus.requestFocus() }
    Field(
        stringResource(R.string.vault_password), password, secret = true,
        modifier = Modifier.focusRequester(focus), onDone = unlock,
    ) { password = it }
    if (canRemember && !isOn) Remember(save) { save = it }
    GateButton(R.string.unlock, ready, unlock)
}
