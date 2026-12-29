package dev.oryxisandroid

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.FileKind
import uniffi.oryxis_mobile.RemoteFile

/** What a dialog is open for. */
private sealed interface Asking {
    data class Rename(val file: RemoteFile) : Asking
    data class Mode(val file: RemoteFile) : Asking
    data class Delete(val file: RemoteFile) : Asking
    data object NewDirectory : Asking
    data object GoTo : Asking
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Files(browser: Browser, model: AppModel, onLeave: () -> Unit) {
    val status by browser.status.collectAsStateWithLifecycle()
    val directory by browser.directory.collectAsStateWithLifecycle()
    var hidden by rememberSaveable { mutableStateOf(false) }
    var asking by remember { mutableStateOf<Asking?>(null) }
    val open = status == Tab.Status.Open && directory.path.isNotEmpty()

    BackHandler { if (!open || !browser.back()) onLeave() }
    AskForNotifications(model.settings)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(browser.host.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onLeave) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
                actions = {
                    if (open) Menu(hidden, { hidden = it }, browser) { asking = Asking.GoTo }
                    IconButton({
                        onLeave()
                        model.close(browser)
                    }) { Icon(Icons.Filled.Close, stringResource(R.string.disconnect)) }
                },
            )
        },
        floatingActionButton = { if (open) AddMenu(browser, model) { asking = Asking.NewDirectory } },
        bottomBar = { Transfers(browser) },
    ) { insets ->
        Column(Modifier.padding(insets).fillMaxSize()) {
            Box(Modifier.fillMaxWidth()) {
                if (directory.busy || status == Tab.Status.Connecting) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            when (val now = status) {
                Tab.Status.Connecting ->
                    Text(stringResource(R.string.connecting, browser.host.hostname), Modifier.padding(16.dp))
                is Tab.Status.Ended -> Column(Modifier.padding(16.dp)) {
                    Text(now.error ?: stringResource(R.string.session_ended), color = MaterialTheme.colorScheme.error)
                    TextButton({ model.reconnect(browser) }) { Text(stringResource(R.string.reconnect)) }
                }
                Tab.Status.Open -> {
                    directory.error?.let {
                        Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
                    }
                    if (open) DirectoryList(browser, directory, hidden, model) { asking = it }
                }
            }
        }
    }
    asking?.let { Ask(it, browser, directory.path) { asking = null } }
}

@Composable
private fun Menu(hidden: Boolean, onHidden: (Boolean) -> Unit, browser: Browser, onGoTo: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    IconButton({ open = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.more)) }
    DropdownMenu(open, { open = false }) {
        val item = @Composable { name: Int, act: () -> Unit ->
            DropdownMenuItem({ Text(stringResource(name)) }, {
                open = false
                act()
            })
        }
        item(R.string.refresh) { browser.refresh() }
        item(R.string.go_to_folder, onGoTo)
        item(if (hidden) R.string.hide_hidden else R.string.show_hidden) { onHidden(!hidden) }
    }
}

@Composable
private fun AddMenu(browser: Browser, model: AppModel, onNewDirectory: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) browser.upload(it)
    }
    Box {
        FloatingActionButton({ open = true }) { Icon(Icons.Filled.Add, stringResource(R.string.add)) }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text(stringResource(R.string.upload_files)) }, {
                open = false
                model.leavingBriefly = true
                picker.launch(arrayOf("*/*"))
            })
            DropdownMenuItem({ Text(stringResource(R.string.new_folder)) }, {
                open = false
                onNewDirectory()
            })
        }
    }
}

@Composable
private fun DirectoryList(
    browser: Browser,
    directory: Browser.Directory,
    hidden: Boolean,
    model: AppModel,
    onAsk: (Asking) -> Unit,
) {
    var wanted by remember { mutableStateOf<RemoteFile?>(null) }
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { place ->
        val file = wanted
        if (place != null && file != null) browser.download(file, place)
    }
    val files = remember(directory.files, hidden) { directory.files.filter { hidden || !it.name.startsWith('.') } }
    val place = rememberLazyListState()
    LaunchedEffect(directory.path) { place.scrollToItem(0) }

    Text(
        directory.path,
        Modifier.fillMaxWidth().clickable { onAsk(Asking.GoTo) }.padding(horizontal = 16.dp, vertical = 8.dp),
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.bodyMedium,
    )
    // Room for the add button below the last row.
    LazyColumn(Modifier.fillMaxSize(), place, PaddingValues(bottom = 88.dp)) {
        if (directory.path != "/") {
            item(key = "..") {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.parent_folder)) },
                    leadingContent = { Icon(painterResource(R.drawable.ic_folder), null) },
                    modifier = Modifier.clickable { browser.open(parent(directory.path)) },
                )
            }
        }
        // A server may list a name twice, so the name is no key.
        items(files) { file ->
            FileRow(file, { browser.open(join(directory.path, file.name)) }, onAsk) {
                wanted = file
                model.leavingBriefly = true
                picker.launch(file.name)
            }
        }
        if (files.isEmpty()) {
            val text = if (directory.files.isEmpty()) R.string.empty_folder else R.string.only_hidden
            item { Text(stringResource(text), Modifier.padding(16.dp)) }
        }
    }
}

@Composable
private fun FileRow(file: RemoteFile, onOpen: () -> Unit, onAsk: (Asking) -> Unit, onDownload: () -> Unit) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val folder = file.kind == FileKind.DIRECTORY
    val details = listOfNotNull(
        if (file.kind == FileKind.LINK) stringResource(R.string.link) else null,
        if (file.kind == FileKind.FILE) Formatter.formatShortFileSize(context, file.size.toLong()) else null,
        file.modified?.let {
            DateUtils.formatDateTime(
                context, it.toLong() * 1000,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL,
            )
        },
        file.mode?.let(::modeText),
    )
    ListItem(
        headlineContent = { Text(file.name) },
        supportingContent = { Text(details.joinToString(" · ")) },
        leadingContent = { Icon(painterResource(if (folder) R.drawable.ic_folder else R.drawable.ic_file), null) },
        trailingContent = {
            Box {
                IconButton({ open = true }) {
                    Icon(Icons.Filled.MoreVert, stringResource(R.string.actions_for, file.name))
                }
                DropdownMenu(open, { open = false }) {
                    val item = @Composable { name: Int, act: () -> Unit ->
                        DropdownMenuItem({ Text(stringResource(name)) }, {
                            open = false
                            act()
                        })
                    }
                    if (file.kind == FileKind.FILE || file.kind == FileKind.LINK) item(R.string.download, onDownload)
                    item(R.string.rename) { onAsk(Asking.Rename(file)) }
                    // A link has no mode of its own: this would change the file behind it.
                    if (file.mode != null && file.kind != FileKind.LINK) {
                        item(R.string.permissions) { onAsk(Asking.Mode(file)) }
                    }
                    item(R.string.delete) { onAsk(Asking.Delete(file)) }
                }
            }
        },
        modifier = Modifier.clickable { if (folder || file.kind == FileKind.LINK) onOpen() else open = true },
    )
}

/** `rwxr-xr-x` */
fun modeText(mode: UInt) = buildString {
    for (bit in 8 downTo 0) append(if (mode.toInt() shr bit and 1 == 1) "xwr"[bit % 3] else '-')
}

@Composable
private fun Ask(asking: Asking, browser: Browser, path: String, onClose: () -> Unit) {
    val name = { it: String -> it.isNotBlank() && '/' !in it && it != "." && it != ".." }
    when (asking) {
        is Asking.Rename -> TextDialog(R.string.rename, R.string.name, asking.file.name, name, onClose) {
            browser.rename(asking.file, it)
        }
        Asking.NewDirectory ->
            TextDialog(R.string.new_folder, R.string.name, "", name, onClose) { browser.makeDirectory(it) }
        Asking.GoTo ->
            TextDialog(R.string.go_to_folder, R.string.folder, path, { it.startsWith('/') }, onClose) {
                browser.open(it.trimEnd('/').ifEmpty { "/" })
            }
        is Asking.Mode -> ModeDialog(asking.file, onClose) { browser.setMode(asking.file, it) }
        is Asking.Delete -> AlertDialog(
            onDismissRequest = onClose,
            title = { Text(stringResource(R.string.delete_question, asking.file.name)) },
            text = {
                val folder = asking.file.kind == FileKind.DIRECTORY
                Text(stringResource(if (folder) R.string.delete_folder_text else R.string.delete_file_text))
            },
            confirmButton = {
                TextButton({
                    onClose()
                    browser.delete(asking.file)
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun TextDialog(
    title: Int,
    label: Int,
    initial: String,
    valid: (String) -> Boolean,
    onClose: () -> Unit,
    onDone: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(title)) },
        text = { Field(stringResource(label), text) { text = it } },
        confirmButton = {
            TextButton({
                onClose()
                onDone(text)
            }, enabled = valid(text) && text != initial) { Text(stringResource(R.string.done)) }
        },
        dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun ModeDialog(file: RemoteFile, onClose: () -> Unit, onDone: (UInt) -> Unit) {
    var mode by remember { mutableStateOf((file.mode ?: 0u).toInt()) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(file.name) },
        text = {
            Column {
                Row {
                    Text("", Modifier.weight(1f))
                    listOf(R.string.read, R.string.write, R.string.execute).forEach {
                        Text(stringResource(it), Modifier.weight(1f))
                    }
                }
                listOf(R.string.owner to 6, R.string.members to 3, R.string.others to 0).forEach { (who, shift) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(who), Modifier.weight(1f))
                        for (bit in 2 downTo 0) {
                            val mask = 1 shl (shift + bit)
                            Box(Modifier.weight(1f)) { Checkbox(mode and mask != 0, { mode = mode xor mask }) }
                        }
                    }
                }
                Text("${mode.toString(8).padStart(3, '0')}  ${modeText(mode.toUInt())}", fontFamily = FontFamily.Monospace)
            }
        },
        confirmButton = {
            TextButton({
                onClose()
                onDone(mode.toUInt())
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun Transfers(browser: Browser) {
    val transfers by browser.transfers.collectAsStateWithLifecycle()
    if (transfers.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(stringResource(R.string.transfers), style = MaterialTheme.typography.labelLarge)
            TextButton({ browser.clearDone() }) { Text(stringResource(R.string.clear_done)) }
        }
        LazyColumn(Modifier.heightIn(max = 220.dp)) { items(transfers) { TransferRow(it, browser) } }
    }
}

@Composable
private fun TransferRow(transfer: Transfer, browser: Browser) {
    val context = LocalContext.current
    val status by transfer.status.collectAsStateWithLifecycle()
    val name = stringResource(if (transfer.upload) R.string.uploading else R.string.downloading, transfer.name)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val small = MaterialTheme.typography.bodySmall
            when (val now = status) {
                Transfer.Status.Waiting -> Text(stringResource(R.string.waiting), style = small)
                is Transfer.Status.Running -> {
                    val share = if (now.total > 0) now.bytes.toFloat() / now.total else 0f
                    LinearProgressIndicator({ share.coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(vertical = 4.dp))
                    val size = { it: Long -> Formatter.formatShortFileSize(context, it) }
                    Text(stringResource(R.string.bytes_of, size(now.bytes), size(now.total)), style = small)
                }
                Transfer.Status.Done -> Text(stringResource(R.string.transfer_done), style = small)
                is Transfer.Status.Failed -> Text(now.error, color = MaterialTheme.colorScheme.error, style = small)
                Transfer.Status.Exists -> Text(stringResource(R.string.exists_there), style = small)
            }
        }
        if (status is Transfer.Status.Failed) {
            TextButton({ browser.start(transfer, replace = false) }) { Text(stringResource(R.string.retry)) }
        }
        if (status == Transfer.Status.Exists) {
            TextButton({ browser.start(transfer, replace = true) }) { Text(stringResource(R.string.replace)) }
        }
        IconButton({ browser.drop(transfer) }) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) }
    }
}
