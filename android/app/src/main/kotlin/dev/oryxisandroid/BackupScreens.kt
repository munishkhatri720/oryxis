package dev.oryxisandroid

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalDate
import uniffi.oryxis_mobile.BackupAccount
import uniffi.oryxis_mobile.BackupProblem
import uniffi.oryxis_mobile.BackupService
import uniffi.oryxis_mobile.BackupStatus
import uniffi.oryxis_mobile.backupFolderTyped
import uniffi.oryxis_mobile.backupServices
import uniffi.oryxis_mobile.newRepositoryPage
import uniffi.oryxis_mobile.newTokenPage
import uniffi.oryxis_mobile.redirectAddress
import uniffi.oryxis_mobile.suggestPassphrase

/** "5 minutes ago", or that it never happened. */
@Composable
fun ago(time: Long?): String =
    if (time == null) {
        stringResource(R.string.never)
    } else {
        DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
    }

@Composable
fun problemOf(backup: BackupStatus?): String? = when {
    backup == null -> stringResource(R.string.backup_none)
    backup.problem == BackupProblem.FAILING -> stringResource(R.string.backup_failing, backup.lastError.orEmpty())
    backup.problem == BackupProblem.OLD -> stringResource(R.string.backup_old, ago(backup.lastSuccess))
    backup.problem == BackupProblem.WITHOUT_SECRETS -> stringResource(R.string.backup_without_secrets)
    else -> null
}

/** Nobody can open the vault but this phone, so its loss is said plainly:
 *  once a week for as long as there is no backup. */
@Composable
fun BackupReminder(ui: UiState, model: AppModel) {
    val told by model.settings.toldOfBackup.collectAsStateWithLifecycle()
    val now = remember(ui.copies, told) { System.currentTimeMillis() }
    if (ui.page != null || ui.current != null || ui.copies == null || ui.copies.backup != null) return
    if (now - told in 0..WEEK) return
    val later = { model.settings.toldOfBackup() }
    AlertDialog(
        onDismissRequest = later,
        icon = { Glyph(R.drawable.ic_warning) },
        iconContentColor = MaterialTheme.colorScheme.error,
        title = { Text(stringResource(R.string.backup_reminder)) },
        text = { Text(stringResource(R.string.backup_reminder_text)) },
        confirmButton = {
            TextButton({
                later()
                model.show(Page.Backup)
            }) { Text(stringResource(R.string.set_up_backup)) }
        },
        dismissButton = { TextButton(later) { Text(stringResource(R.string.risk_it)) } },
    )
}

private const val WEEK = 7 * DateUtils.DAY_IN_MILLIS

/** On the first screen for as long as losing the phone loses the vault. */
@Composable
fun BackupWarning(copies: Copies, model: AppModel) {
    val problem = problemOf(copies.backup) ?: return
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.page, vertical = Space.small)
            .clip(MaterialTheme.shapes.large)
            .background(colors.tertiaryContainer)
            .clickable { model.show(Page.Backup) }
            .padding(Space.page),
        Arrangement.spacedBy(14.dp),
    ) {
        Glyph(R.drawable.ic_cloud, tint = colors.tertiary)
        Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
            Text(problem, color = colors.onTertiaryContainer, style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.backup_fix), color = colors.tertiary, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
fun Backup(ui: UiState, model: AppModel, onBack: () -> Unit) {
    val backup = ui.copies?.backup
    if (backup != null) BackupInfo(backup, ui, model, onBack) else BackupSetup(ui, model, onBack)
}

@Composable
private fun BackupInfo(backup: BackupStatus, ui: UiState, model: AppModel, onBack: () -> Unit) =
    Form(R.string.cloud_backup, ui, onBack) {
        val folder = when (backup.service) {
            BackupService.GIT_HUB -> "${backup.repository}/${backup.folder}"
            // The other services give each app a folder of its own.
            BackupService.GOOGLE_DRIVE -> "Oryxis/${backup.folder}"
            else -> backup.folder
        }
        problemOf(backup)?.let { Note(it, isError = true) }
        FormSection {
            Labelled(R.string.backup_place, "${nameOf(backup.service)}, ${backup.account}: $folder")
            Labelled(R.string.last_backup, ago(backup.lastSuccess))
        }
        if (backup.problem == BackupProblem.WITHOUT_SECRETS) {
            WideButton(R.string.include_secrets, !ui.busy) {
                ui.copies?.let { model.save(it.settings.copy(secrets = true)) }
            }
        }
        WideButton(R.string.back_up_now, ui.copies?.sync?.working == false) { model.syncNow() }
        RowGroup {
            if (backup.problem == BackupProblem.FAILING) {
                ItemRow(
                    stringResource(R.string.sign_in_again), icon = { IconTile(R.drawable.ic_refresh) },
                    onClick = { model.show(Page.Reconnect) },
                )
            }
            ItemRow(
                stringResource(R.string.recovery_sheet), icon = { IconTile(R.drawable.ic_text) },
                onClick = { model.show(Page.Recovery) },
            )
        }
        var asking by remember { mutableStateOf(false) }
        DangerButton(R.string.disconnect, !ui.busy, R.drawable.ic_close) { asking = true }
        if (asking) {
            AlertDialog(
                onDismissRequest = { asking = false },
                title = { Text(stringResource(R.string.disconnect_backup_question)) },
                text = { Text(stringResource(R.string.disconnect_backup_text, nameOf(backup.service))) },
                confirmButton = {
                    TextButton({
                        asking = false
                        model.disconnectBackup()
                    }) { Text(stringResource(R.string.disconnect)) }
                },
                dismissButton = { TextButton({ asking = false }) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }

@Composable
private fun BackupSetup(ui: UiState, model: AppModel, onBack: () -> Unit) {
    val account = ui.account
    if (account == null) {
        Form(R.string.cloud_backup, ui, onBack) {
            Hint(stringResource(R.string.backup_why))
            ChooseService(ui, model, restoring = false)
            TextButton({ model.show(null as Page?) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.later)) }
        }
        return
    }
    val folders = remember(account) { account.folders() }
    // `null`: a new folder.
    var existing by remember(account) { mutableStateOf(folders.firstOrNull()) }
    var name by remember(account) { mutableStateOf("vault") }
    var passphrase by remember(account, existing) { mutableStateOf(if (existing == null) suggestPassphrase() else "") }
    var repeated by remember(account, existing) { mutableStateOf("") }
    val folder = existing ?: name
    Form(
        R.string.cloud_backup, ui, onBack, stringResource(R.string.connect),
        folder.isNotEmpty() && passphrase.isNotBlank() && (existing != null || passphrase.trim() == repeated.trim()),
        { model.connectBackup(account, folder, passphrase) },
    ) {
        SignedIn(account)
        FormSection {
            if (folders.isNotEmpty()) {
                Choice(
                    stringResource(R.string.backup_folder), existing, folders, { it }, stringResource(R.string.new_folder),
                ) { existing = it }
            }
            if (existing != null) {
                Hint(stringResource(R.string.join_backup))
                Field(stringResource(R.string.backup_passphrase), passphrase, secret = true) { passphrase = it }
            } else {
                Field(stringResource(R.string.folder_name), name) { name = backupFolderTyped(it) }
                Note(stringResource(R.string.passphrase_hint))
                // Shown, but of the type that a keyboard does not learn from.
                Field(stringResource(R.string.backup_passphrase), passphrase, keyboard = KeyboardType.Password) {
                    passphrase = it
                }
                Field(
                    stringResource(R.string.repeat_passphrase), repeated, keyboard = KeyboardType.Password,
                    error = if (repeated.isNotEmpty() && repeated.trim() != passphrase.trim()) {
                        stringResource(R.string.passphrases_differ)
                    } else {
                        null
                    },
                ) { repeated = it }
            }
        }
        Hint(stringResource(R.string.secrets_explained))
        // One setting for both: a device that got none so far gets them too.
        ui.copies?.takeIf { it.sync.peers.isNotEmpty() && !it.settings.secrets }?.sync?.let {
            Note(stringResource(R.string.secrets_shared, it.peers.joinToString { peer -> peer.name }))
        }
    }
}

/** The service's own name, the same in every language. */
fun nameOf(service: BackupService): String = when (service) {
    BackupService.GIT_HUB -> "GitHub"
    BackupService.GOOGLE_DRIVE -> "Google Drive"
    BackupService.ONE_DRIVE -> "OneDrive"
    BackupService.DROPBOX -> "Dropbox"
}

@Composable
private fun SignedIn(account: BackupAccount) = Row(
    horizontalArrangement = Arrangement.spacedBy(Space.gap), verticalAlignment = Alignment.CenterVertically,
) {
    Glyph(R.drawable.ic_check, tint = MaterialTheme.colorScheme.primary)
    Text(account.repository().ifEmpty { null }?.let { stringResource(R.string.signed_in, account.name(), it) }
        ?: stringResource(R.string.signed_in_to, nameOf(account.service()), account.name()))
}

@Composable
private fun ChooseService(ui: UiState, model: AppModel, restoring: Boolean) {
    var service by remember { mutableStateOf(ui.signIn?.service ?: BackupService.GIT_HUB) }
    if (ui.signIn == null) {
        Choice(stringResource(R.string.backup_service), service, backupServices(), ::nameOf) { service = it!! }
    }
    ServiceSignIn(service, ui, model, restoring)
}

/** All the ways in. [restoring]: what the service needs is there already. */
@Composable
private fun ServiceSignIn(
    service: BackupService,
    ui: UiState,
    model: AppModel,
    restoring: Boolean,
    clientId: String = "",
    clientSecret: String = "",
) {
    // Kept here, for when the browser comes back without a sign-in.
    var id by remember(service) { mutableStateOf(clientId) }
    var secret by remember(service) { mutableStateOf(clientSecret) }
    if (ui.signIn != null) {
        FormSection {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.page), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                Text(
                    stringResource(R.string.waiting_for_browser, nameOf(ui.signIn.service)),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Hint(stringResource(R.string.waiting_text))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
                ui.signIn.page?.let { OpenPage(R.string.open_browser_again, it, model) }
                TextButton({ model.cancelSignIn() }) { Text(stringResource(R.string.cancel)) }
            }
        }
        return
    }
    if (service == BackupService.GIT_HUB) {
        FormSection {
            if (restoring) {
                Text(stringResource(R.string.restore_token))
            } else {
                Text(stringResource(R.string.backup_step_repository))
                OpenPage(R.string.create_repository, newRepositoryPage(), model)
                Text(stringResource(R.string.backup_step_token))
            }
            OpenPage(R.string.create_token, newTokenPage(), model)
        }
        TokenSignIn(ui, model)
        return
    }
    FormSection {
        if (restoring) {
            Text(stringResource(R.string.restore_client, nameOf(service)))
        } else {
            Text(stringResource(R.string.own_registration, nameOf(service)))
            Text(
                stringResource(
                    when (service) {
                        BackupService.GOOGLE_DRIVE -> R.string.steps_google
                        BackupService.ONE_DRIVE -> R.string.steps_onedrive
                        else -> R.string.steps_dropbox
                    },
                ),
            )
            OpenPage(R.string.open_console, console(service), model)
            redirectAddress(service)?.let { address ->
                Labelled(R.string.redirect_address, address)
                SideButton(R.string.copy_address, R.drawable.ic_copy) { model.copy(address) }
            }
        }
    }
    val context = LocalContext.current
    val google = service == BackupService.GOOGLE_DRIVE
    FormSection {
        Field(stringResource(if (service == BackupService.DROPBOX) R.string.app_key else R.string.client_id), id) { id = it }
        if (google) Field(stringResource(R.string.client_secret), secret, secret = true) { secret = it }
        WideButton(R.string.sign_in, !ui.busy && id.isNotBlank() && (!google || secret.isNotBlank())) {
            model.signIn(service, id, secret.takeIf { google }) { page -> openPage(context, page, model) }
        }
    }
}

/** Where a person registers an app of their own. */
private fun console(service: BackupService) = when (service) {
    BackupService.GOOGLE_DRIVE -> "https://console.cloud.google.com/auth/clients"
    BackupService.ONE_DRIVE -> "https://entra.microsoft.com/#view/Microsoft_AAD_RegisteredApps/ApplicationsListBlade"
    else -> "https://www.dropbox.com/developers/apps"
}

/** The connected backup, after the service stopped accepting the phone. */
@Composable
fun Reconnect(ui: UiState, model: AppModel, onBack: () -> Unit) {
    val backup = ui.copies?.backup ?: return
    val sheet = remember { model.recoverySheet() }
    val account = ui.account
    if (account != null) {
        Form(
            R.string.sign_in_again, ui, onBack, stringResource(R.string.connect),
            onDone = { model.reconnectBackup(account) },
        ) { SignedIn(account) }
        return
    }
    Form(R.string.sign_in_again, ui, onBack) {
        Hint(stringResource(R.string.reconnect_text, nameOf(backup.service), backup.account))
        ServiceSignIn(
            backup.service, ui, model, restoring = true, sheet?.clientId.orEmpty(), sheet?.clientSecret.orEmpty(),
        )
    }
}

/** The token and the repository it reaches. */
@Composable
private fun TokenSignIn(ui: UiState, model: AppModel) {
    var token by remember { mutableStateOf("") }
    var repository by remember { mutableStateOf("") }
    FormSection {
        Field(stringResource(R.string.github_token), token, secret = true) { token = it }
        Field(stringResource(R.string.repository_optional), repository) { repository = it }
        WideButton(R.string.next, !ui.busy && token.isNotBlank()) { model.signIn(token, repository) }
    }
}

/** Start again on a new phone. */
@Composable
fun Restore(ui: UiState, model: AppModel, onBack: () -> Unit) {
    val account = ui.account
    if (account == null) {
        Form(R.string.restore_title, ui, onBack) {
            // As on the screens it is reached from.
            Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(Space.page), Alignment.CenterHorizontally) {
                if (!isLow()) Mark(72.dp)
                Text(stringResource(R.string.restore_text), textAlign = TextAlign.Center)
            }
            ChooseService(ui, model, restoring = true)
        }
    } else {
        RestoreFrom(account, ui, model, onBack)
    }
}

@Composable
private fun RestoreFrom(account: BackupAccount, ui: UiState, model: AppModel, onBack: () -> Unit) {
    val folders = remember(account) { account.folders() }
    var folder by remember(account) { mutableStateOf(folders.firstOrNull()) }
    var passphrase by remember { mutableStateOf("") }
    val activity = LocalActivity.current ?: return
    val canLock = canLock(model)
    Form(
        R.string.restore_title, ui, onBack, stringResource(R.string.restore),
        folder != null && passphrase.isNotBlank() && canLock,
        { folder?.let { model.restore(activity, account, it, passphrase) } },
    ) {
        SignedIn(account)
        if (folders.isEmpty()) {
            Note(stringResource(R.string.nothing_to_restore), isError = true)
            return@Form
        }
        FormSection(R.string.the_backup) {
            Choice(stringResource(R.string.backup_folder), folder, folders, { it }) { folder = it }
            Field(stringResource(R.string.backup_passphrase), passphrase, secret = true) { passphrase = it }
        }
        FormSection(R.string.this_phone) {
            Hint(stringResource(R.string.opens_with_lock))
            if (!canLock) NoLock()
        }
    }
}

/** What to keep on paper. */
@Composable
fun Recovery(ui: UiState, model: AppModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val sheet = remember { model.recoverySheet() }
    Form(R.string.recovery_sheet, ui, onBack) {
        if (sheet == null) return@Form
        val service = nameOf(sheet.service)
        Hint(stringResource(R.string.recovery_text, service))
        val lines = listOfNotNull(
            stringResource(R.string.recovery_account) to "$service: ${sheet.account}",
            sheet.repository.ifEmpty { null }?.let { stringResource(R.string.recovery_repository) to it },
            sheet.clientId?.let { stringResource(R.string.client_id) to it },
            sheet.clientSecret?.let { stringResource(R.string.client_secret) to it },
            stringResource(R.string.backup_folder) to sheet.folder,
            stringResource(R.string.backup_passphrase) to sheet.passphrase,
        )
        FormSection {
            lines.forEach { (name, value) ->
                Column {
                    Text(
                        name, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(value, fontFamily = FontFamily.Monospace)
                }
            }
        }
        Note(stringResource(R.string.recovery_codes, service))
        val title = stringResource(R.string.recovery_print_title)
        val steps = stringResource(
            if (sheet.clientId == null) R.string.recovery_steps else R.string.recovery_steps_client, service,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
            Button(onBack) { Text(stringResource(R.string.recovery_kept)) }
            SideButton(R.string.print, R.drawable.ic_text) {
                model.leavingBriefly = true
                printSheet(context, title, lines, steps)
            }
        }
    }
}

@Composable
fun ExportFile(ui: UiState, model: AppModel, onBack: () -> Unit) {
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        if (it != null) model.exportFile(it, password)
    }
    Form(
        R.string.export_file, ui, onBack, stringResource(R.string.export_action),
        password.isNotEmpty() && password == repeated,
        {
            model.leavingBriefly = true
            picker.launch("oryxis-${LocalDate.now()}.oryxis")
        },
    ) {
        Hint(stringResource(R.string.export_text))
        FormSection { NewPassword(password, repeated, { password = it }) { repeated = it } }
    }
}

@Composable
fun ImportFile(ui: UiState, model: AppModel, onBack: () -> Unit) {
    var file by remember { mutableStateOf<Uri?>(null) }
    var password by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) file = it }
    Form(
        R.string.import_file, ui, onBack, stringResource(R.string.import_action),
        file != null && password.isNotEmpty(),
        { file?.let { model.importFile(it, password) } },
    ) {
        Hint(stringResource(R.string.import_text))
        FormSection {
            SideButton(R.string.choose_file, R.drawable.ic_file) {
                model.leavingBriefly = true
                picker.launch(arrayOf("*/*"))
            }
            file?.let { Text(it.lastPathSegment.orEmpty()) }
            Field(stringResource(R.string.file_password), password, secret = true) { password = it }
        }
    }
}

/** A button that opens [address] in the browser. */
@Composable
private fun OpenPage(name: Int, address: String, model: AppModel) {
    val context = LocalContext.current
    SideButton(name, R.drawable.ic_link) { openPage(context, address, model) }
}

/** The step that a part of a form ends with. */
@Composable
private fun WideButton(name: Int, enabled: Boolean, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled) { Text(stringResource(name)) }

fun openPage(context: Context, address: String, model: AppModel) = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)))
    model.leavingBriefly = true
} catch (_: android.content.ActivityNotFoundException) {
    // No browser on this phone.
}

@Composable
private fun Labelled(name: Int, value: String) = Column {
    Text(
        stringResource(name), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium,
    )
    Text(value)
}
