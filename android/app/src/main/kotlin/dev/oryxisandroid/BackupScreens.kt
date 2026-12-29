package dev.oryxisandroid

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import uniffi.oryxis_mobile.BackupAccount
import uniffi.oryxis_mobile.BackupProblem
import uniffi.oryxis_mobile.BackupStatus
import uniffi.oryxis_mobile.backupFolderTyped
import uniffi.oryxis_mobile.newRepositoryPage
import uniffi.oryxis_mobile.newTokenPage
import uniffi.oryxis_mobile.suggestPassphrase
import java.time.LocalDate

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

/** On the first screen for as long as losing the phone loses the vault. */
@Composable
fun BackupWarning(copies: Copies, model: AppModel) {
    val problem = problemOf(copies.backup) ?: return
    Card(
        Modifier.fillMaxWidth().padding(16.dp).clickable { model.show(Page.Backup) },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(4.dp)) {
            Text(problem)
            Text(stringResource(R.string.backup_fix), style = MaterialTheme.typography.labelLarge)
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
        Labelled(R.string.backup_place, "${backup.repository}/${backup.folder}")
        Labelled(R.string.last_backup, ago(backup.lastSuccess))
        problemOf(backup)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (backup.problem == BackupProblem.WITHOUT_SECRETS) {
            Button(
                { ui.copies?.let { model.save(it.settings.copy(secrets = true)) } },
                enabled = !ui.busy,
            ) { Text(stringResource(R.string.include_secrets)) }
        }
        Button({ model.syncNow() }, enabled = ui.copies?.sync?.working == false) {
            Text(stringResource(R.string.back_up_now))
        }
        OutlinedButton({ model.show(Page.Recovery) }) { Text(stringResource(R.string.recovery_sheet)) }
        var asking by remember { mutableStateOf(false) }
        TextButton({ asking = true }, enabled = !ui.busy) {
            Text(stringResource(R.string.disconnect), color = MaterialTheme.colorScheme.error)
        }
        if (asking) {
            AlertDialog(
                onDismissRequest = { asking = false },
                title = { Text(stringResource(R.string.disconnect_backup_question)) },
                text = { Text(stringResource(R.string.disconnect_backup_text)) },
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
            Text(stringResource(R.string.backup_why))
            Text(stringResource(R.string.backup_step_repository))
            OpenPage(R.string.create_repository, newRepositoryPage(), model)
            Text(stringResource(R.string.backup_step_token))
            OpenPage(R.string.create_token, newTokenPage(), model)
            SignIn(ui, model)
            TextButton({ model.show(null as Page?) }) { Text(stringResource(R.string.later)) }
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
        Text(stringResource(R.string.signed_in, account.name(), account.repository()))
        if (folders.isNotEmpty()) {
            Choice(
                stringResource(R.string.backup_folder), existing, folders, { it }, stringResource(R.string.new_folder),
            ) { existing = it }
        }
        if (existing != null) {
            Text(stringResource(R.string.join_backup))
            Field(stringResource(R.string.backup_passphrase), passphrase, secret = true) { passphrase = it }
        } else {
            Field(stringResource(R.string.folder_name), name) { name = backupFolderTyped(it) }
            Text(stringResource(R.string.passphrase_hint))
            Field(stringResource(R.string.backup_passphrase), passphrase) { passphrase = it }
            Field(stringResource(R.string.repeat_passphrase), repeated) { repeated = it }
            if (repeated.isNotEmpty() && repeated.trim() != passphrase.trim()) {
                Text(stringResource(R.string.passphrases_differ), color = MaterialTheme.colorScheme.error)
            }
        }
        Text(stringResource(R.string.secrets_explained))
    }
}

/** The token and the repository it reaches. */
@Composable
private fun SignIn(ui: UiState, model: AppModel) {
    var token by remember { mutableStateOf("") }
    var repository by remember { mutableStateOf("") }
    Field(stringResource(R.string.github_token), token, secret = true) { token = it }
    Field(stringResource(R.string.repository_optional), repository) { repository = it }
    Button({ model.signIn(token, repository) }, enabled = !ui.busy && token.isNotBlank()) {
        Text(stringResource(R.string.next))
    }
}

/** Start again on a new phone. */
@Composable
fun Restore(ui: UiState, model: AppModel, onBack: () -> Unit) {
    val account = ui.account
    if (account == null) {
        Form(R.string.restore_title, ui, onBack) {
            Text(stringResource(R.string.restore_text))
            OpenPage(R.string.create_token, newTokenPage(), model)
            SignIn(ui, model)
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
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    Form(
        R.string.restore_title, ui, onBack, stringResource(R.string.restore),
        folder != null && passphrase.isNotBlank() && password.isNotEmpty() && password == repeated,
        { folder?.let { model.restore(account, it, passphrase, password) } },
    ) {
        Text(stringResource(R.string.signed_in, account.name(), account.repository()))
        if (folders.isEmpty()) {
            Text(stringResource(R.string.nothing_to_restore), color = MaterialTheme.colorScheme.error)
            return@Form
        }
        Choice(stringResource(R.string.backup_folder), folder, folders, { it }) { folder = it }
        Field(stringResource(R.string.backup_passphrase), passphrase, secret = true) { passphrase = it }
        Text(stringResource(R.string.restore_password))
        NewPassword(password, repeated, { password = it }) { repeated = it }
    }
}

/** What to keep on paper. */
@Composable
fun Recovery(ui: UiState, model: AppModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val sheet = remember { model.recoverySheet() }
    Form(R.string.recovery_sheet, ui, onBack) {
        if (sheet == null) return@Form
        Text(stringResource(R.string.recovery_text))
        val lines = listOf(
            stringResource(R.string.recovery_account) to "GitHub: ${sheet.account}",
            stringResource(R.string.recovery_repository) to sheet.repository,
            stringResource(R.string.backup_folder) to sheet.folder,
            stringResource(R.string.backup_passphrase) to sheet.passphrase,
        )
        lines.forEach { (name, value) ->
            Column {
                Text(name, style = MaterialTheme.typography.labelMedium)
                Text(value, fontFamily = FontFamily.Monospace)
            }
        }
        Text(stringResource(R.string.recovery_codes))
        val title = stringResource(R.string.recovery_print_title)
        val steps = stringResource(R.string.recovery_steps)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onBack) { Text(stringResource(R.string.recovery_kept)) }
            OutlinedButton({
                model.leavingBriefly = true
                printSheet(context, title, lines, steps)
            }) { Text(stringResource(R.string.print)) }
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
        Text(stringResource(R.string.export_text))
        NewPassword(password, repeated, { password = it }) { repeated = it }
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
        Text(stringResource(R.string.import_text))
        OutlinedButton({
            model.leavingBriefly = true
            picker.launch(arrayOf("*/*"))
        }) { Text(stringResource(R.string.choose_file)) }
        file?.let { Text(it.lastPathSegment.orEmpty()) }
        Field(stringResource(R.string.file_password), password, secret = true) { password = it }
    }
}

/** A button that opens [address] in the browser. */
@Composable
private fun OpenPage(name: Int, address: String, model: AppModel) {
    val context = LocalContext.current
    OutlinedButton({
        model.leavingBriefly = true
        openPage(context, address)
    }) { Text(stringResource(name)) }
}

private fun openPage(context: Context, address: String) = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)))
} catch (_: android.content.ActivityNotFoundException) {
    // No browser on this phone.
}

@Composable
private fun Labelled(name: Int, value: String) = Column {
    Text(stringResource(name), style = MaterialTheme.typography.labelMedium)
    Text(value)
}
