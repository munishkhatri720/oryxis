package dev.oryxisandroid

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.flow.first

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

/** The one thing a gate is there for. */
@Composable
private fun GateButton(@StringRes name: Int, enabled: Boolean, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled) {
        Text(stringResource(name), style = MaterialTheme.typography.titleMedium)
    }

@Composable
fun CreateVault(ui: UiState, model: AppModel) = Gate(R.string.create_title, ui, ui.error) {
    val activity = LocalActivity.current ?: return@Gate
    AskForNotifications(model.settings)
    Text(
        stringResource(R.string.create_hint), color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
    val canLock = canLock(model)
    if (canLock) Note(stringResource(R.string.create_warning)) else NoLock()
    GateButton(R.string.create, !ui.busy && canLock) { model.create(activity) }
    TextButton({ model.show(Page.Restore) }, enabled = !ui.busy) { Text(stringResource(R.string.restore_title)) }
}

/** Whether the phone has a lock, asked again on the way back from where it
 *  is set up. */
@Composable
fun canLock(model: AppModel): Boolean {
    var can by remember { mutableStateOf(model.screenLock.isAvailable()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { can = model.screenLock.isAvailable() }
    }
    return can
}

/** Without a lock there is nothing to keep the vault with. */
@Composable
fun NoLock() {
    val context = LocalContext.current
    Note(stringResource(R.string.screen_lock_needed), isError = true)
    OutlinedButton(
        {
            try {
                context.startActivity(Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD))
            } catch (_: ActivityNotFoundException) {
                context.startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        },
        Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.set_up_screen_lock)) }
}

/** A password for a file, typed twice. */
@Composable
fun NewPassword(password: String, repeated: String, onPassword: (String) -> Unit, onRepeated: (String) -> Unit) {
    Field(stringResource(R.string.new_password), password, secret = true, onChange = onPassword)
    Field(
        stringResource(R.string.repeat_password), repeated, secret = true,
        error = if (repeated.isNotEmpty() && repeated != password) stringResource(R.string.passwords_differ) else null,
        onChange = onRepeated,
    )
}

/** What a locked app shows. The system asks for a scan or the PIN by itself. */
@Composable
fun UnlockVault(ui: UiState, model: AppModel) {
    val activity = LocalActivity.current ?: return
    val kept by model.screenLock.isKept.collectAsStateWithLifecycle()
    val typed by model.settings.typedPassword.collectAsStateWithLifecycle()
    val last by model.lastOpening.collectAsStateWithLifecycle()
    val lost = last == ScreenLock.Opened.Lost || !kept && !typed
    var stuck by rememberSaveable { mutableStateOf(false) }

    // Ask at once, and again on every return, but only in front: the vault
    // also locks behind another app, where the system refuses to scan.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            lifecycle.withResumed {}
            // Android 10 asks for the PIN on a screen of its own, and this is
            // the way back from it: once more would never end.
            if (model.isAsking) return@repeatOnLifecycle
            // The app may still be busy with its start.
            model.ui.first { !it.busy }
            if (model.screenLock.isKept.value && model.lastOpening.value != ScreenLock.Opened.Lost && model.scanAtOnce && !stuck) {
                model.unlock(activity)
            }
        }
    }

    val problem = when {
        ui.error != null -> ui.error
        lost && typed -> stringResource(R.string.lock_changed)
        lost -> stringResource(R.string.vault_lost)
        last == ScreenLock.Opened.Failed -> stringResource(R.string.unlock_failed)
        else -> null
    }
    Gate(R.string.locked_title, ui, problem) {
        when {
            lost -> {
                if (typed) TypedUnlock(ui, model, activity)
                StartOver(ui, model)
            }
            !kept -> {
                Hint(stringResource(R.string.last_password))
                if (!canLock(model)) NoLock()
                TypedUnlock(ui, model, activity)
            }
            else -> {
                Button(
                    { model.unlock(activity) }, Modifier.heightIn(min = 52.dp), !ui.busy,
                    contentPadding = PaddingValues(horizontal = 28.dp),
                ) {
                    Glyph(R.drawable.ic_fingerprint)
                    Text(
                        stringResource(R.string.unlock), Modifier.padding(start = Space.small),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                if (stuck) {
                    if (typed) TypedUnlock(ui, model, activity)
                    StartOver(ui, model)
                } else {
                    TextButton({ stuck = true }, enabled = !ui.busy) { Text(stringResource(R.string.cannot_unlock)) }
                }
            }
        }
    }
}

/** For a vault that somebody chose a password for. */
@Composable
private fun TypedUnlock(ui: UiState, model: AppModel, activity: Activity) {
    var password by remember { mutableStateOf("") }
    val ready = !ui.busy && password.isNotEmpty()
    // Not a local function: two references to one are equal, whatever they
    // captured, so the field would keep the first.
    val unlock: () -> Unit = { if (ready) model.unlock(activity, password) }
    Field(stringResource(R.string.vault_password), password, secret = true, onDone = unlock) { password = it }
    OutlinedButton(unlock, Modifier.fillMaxWidth().heightIn(min = 52.dp), ready) { Text(stringResource(R.string.unlock_with_password)) }
}

/** What is left when nothing opens the vault. */
@Composable
private fun StartOver(ui: UiState, model: AppModel) {
    // Whether for the backup, while it is asked.
    var asking by rememberSaveable { mutableStateOf<Boolean?>(null) }
    OutlinedButton({ asking = true }, Modifier.fillMaxWidth(), !ui.busy) { Text(stringResource(R.string.restore_title)) }
    TextButton({ asking = false }, enabled = !ui.busy) { Text(stringResource(R.string.start_empty)) }
    asking?.let { restoring ->
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(stringResource(R.string.delete_vault_question)) },
            text = { Text(stringResource(if (restoring) R.string.delete_for_backup else R.string.delete_for_empty)) },
            confirmButton = {
                TextButton({
                    asking = null
                    model.startOver(restoring)
                }) { Text(stringResource(R.string.delete_vault), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ asking = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
