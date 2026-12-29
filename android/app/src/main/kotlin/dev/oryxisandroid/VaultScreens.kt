package dev.oryxisandroid

import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.launch

@Composable
private fun Gate(@StringRes title: Int, ui: UiState, content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.safeDrawingPadding().fillMaxSize()) {
        Status(ui)
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(title), style = MaterialTheme.typography.headlineSmall)
            content()
        }
    }

@Composable
private fun Remember(checked: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = onChange),
    verticalAlignment = Alignment.CenterVertically,
) {
    Checkbox(checked, null, Modifier.padding(12.dp))
    Text(stringResource(R.string.remember))
}

@Composable
fun CreateVault(ui: UiState, model: AppModel) = Gate(R.string.create_title, ui) {
    val activity = LocalActivity.current ?: return@Gate
    val scope = rememberCoroutineScope()
    val canRemember = remember { model.biometrics.isAvailable() }
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var save by remember { mutableStateOf(false) }
    Text(stringResource(R.string.create_hint))
    NewPassword(password, repeated, { password = it }) { repeated = it }
    if (canRemember) Remember(save) { save = it }
    Button(
        {
            scope.launch {
                if (save) model.biometrics.turnOn(activity, password)
                model.create(password)
            }
        },
        enabled = !ui.busy && password.isNotEmpty() && password == repeated,
    ) { Text(stringResource(R.string.create)) }
    OutlinedButton({ model.show(Page.Restore) }, enabled = !ui.busy) {
        Text(stringResource(R.string.restore_title))
    }
}

/** A password to be set, typed twice. */
@Composable
fun NewPassword(password: String, repeated: String, onPassword: (String) -> Unit, onRepeated: (String) -> Unit) {
    Field(stringResource(R.string.new_password), password, secret = true, onChange = onPassword)
    Field(stringResource(R.string.repeat_password), repeated, secret = true, onChange = onRepeated)
    if (repeated.isNotEmpty() && repeated != password) {
        Text(stringResource(R.string.passwords_differ), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
fun UnlockVault(ui: UiState, model: AppModel) = Gate(R.string.unlock_title, ui) {
    val activity = LocalActivity.current ?: return@Gate
    val scope = rememberCoroutineScope()
    val isOn by model.biometrics.isOn.collectAsStateWithLifecycle()
    val canRemember = remember { model.biometrics.isAvailable() }
    var password by remember { mutableStateOf("") }
    var save by remember { mutableStateOf(false) }
    var invalidated by remember { mutableStateOf(false) }

    suspend fun scan() {
        when (val opened = model.biometrics.open(activity)) {
            is BiometricUnlock.Opened.Password -> model.unlock(opened.password, saved = true)
            BiometricUnlock.Opened.Invalidated -> invalidated = true
            BiometricUnlock.Opened.Nothing -> Unit
        }
    }
    // Ask at once, but only in front: the vault also locks behind another
    // app, where the system refuses to scan.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) {
        if (isOn && model.scanAtOnce) {
            lifecycle.withResumed {}
            scan()
        }
    }

    if (invalidated) Text(stringResource(R.string.biometrics_changed), color = MaterialTheme.colorScheme.error)
    Field(stringResource(R.string.vault_password), password, secret = true) { password = it }
    if (canRemember && !isOn) Remember(save) { save = it }
    Button(
        {
            scope.launch {
                if (save && !isOn) model.biometrics.turnOn(activity, password)
                model.unlock(password, saved = save)
            }
        },
        enabled = !ui.busy && password.isNotEmpty(),
    ) { Text(stringResource(R.string.unlock)) }
    if (isOn) {
        OutlinedButton({ scope.launch { scan() } }, enabled = !ui.busy) {
            Text(stringResource(R.string.use_biometrics))
        }
    }
}
