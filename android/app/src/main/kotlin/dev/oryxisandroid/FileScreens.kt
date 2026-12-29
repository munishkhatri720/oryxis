package dev.oryxisandroid

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material.icons.filled.Delete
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.FileKind
import uniffi.oryxis_mobile.RemoteFile

/** What a dialog is open for. */
private sealed interface Asking {
    // With the directory it is about: another may be shown by the answer.
    data class Rename(val path: String, val file: RemoteFile) : Asking
    data class Mode(val path: String, val file: RemoteFile) : Asking
    data class Delete(val path: String, val files: List<RemoteFile>) : Asking
    data class NewDirectory(val path: String) : Asking
    data object GoTo : Asking
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Files(browser: Browser, copied: Copied?, model: AppModel, onLeave: () -> Unit) {
    val status by browser.status.collectAsStateWithLifecycle()
    val directory by browser.directory.collectAsStateWithLifecycle()
    var hidden by rememberSaveable { mutableStateOf(false) }
    var asking by remember { mutableStateOf<Asking?>(null) }
    val open = status == Tab.Status.Open && directory.path.isNotEmpty()
    var selecting by remember(directory.path) { mutableStateOf(false) }
    var names by remember(directory.path) { mutableStateOf(emptySet<String>()) }
    val visible = remember(directory.files, hidden) { directory.files.filter { hidden || !it.name.startsWith('.') } }
    val selected = visible.filter { it.name in names }
    val select = { files: Set<String> ->
        names = files
        selecting = true
    }
    val download = rememberDownload(directory.path, browser, model)
    val copy = { files: List<RemoteFile> -> model.copyFiles(Copied(browser, directory.path, files)) }

    BackHandler {
        when {
            open && selecting -> {
                selecting = false
                names = emptySet()
            }
            !open || !browser.back() -> onLeave()
        }
    }
    AskForNotifications(model.settings)
    Scaffold(
        topBar = {
            if (open && selecting) {
                SelectionTop(
                    selected.size,
                    onClose = {
                        selecting = false
                        names = emptySet()
                    },
                    onAll = { names = visible.map { it.name }.toSet() },
                    onDownload = {
                        download(selected)
                        selecting = false
                        names = emptySet()
                    },
                    onCopy = {
                        copy(selected)
                        selecting = false
                        names = emptySet()
                    },
                    onDelete = { asking = Asking.Delete(directory.path, selected) },
                )
                return@Scaffold
            }
            TopAppBar(
                title = { Text(browser.host.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onLeave) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
                actions = {
                    if (open) Menu(hidden, { hidden = it }, browser, { select(emptySet()) }) { asking = Asking.GoTo }
                    IconButton({
                        onLeave()
                        model.close(browser)
                    }) { Icon(Icons.Filled.Close, stringResource(R.string.disconnect)) }
                },
            )
        },
        floatingActionButton = { if (open && !selecting) AddMenu(browser, model) { asking = Asking.NewDirectory(directory.path) } },
        bottomBar = {
            Column {
                if (copied != null) PasteBar(copied, open, { browser.paste(directory.path, copied) }) { model.copyFiles(null) }
                Transfers(browser)
            }
        },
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
                    if (open) {
                        DirectoryList(
                            browser, directory, visible, if (selecting) names else null, select,
                            { download(listOf(it)) }, { copy(listOf(it)) },
                        ) { asking = it }
                    }
                }
            }
        }
    }
    asking?.let {
        Ask(it, browser, directory.path, onDeleted = {
            selecting = false
            names = emptySet()
        }) { asking = null }
    }
}

@Composable
private fun Menu(
    hidden: Boolean,
    onHidden: (Boolean) -> Unit,
    browser: Browser,
    onSelect: () -> Unit,
    onGoTo: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    IconButton({ open = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.more)) }
    DropdownMenu(open, { open = false }) {
        val item = @Composable { name: Int, act: () -> Unit ->
            DropdownMenuItem({ Text(stringResource(name)) }, {
                open = false
                act()
            })
        }
        item(R.string.select, onSelect)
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

/** What is selected, and what to do with it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionTop(
    count: Int,
    onClose: () -> Unit,
    onAll: () -> Unit,
    onDownload: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
) = TopAppBar(
    title = {
        Text(pluralStringResource(R.plurals.selected, count, count), maxLines = 1, overflow = TextOverflow.Ellipsis)
    },
    navigationIcon = { IconButton(onClose) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } },
    actions = {
        TextButton(onAll) { Text(stringResource(R.string.select_all)) }
        IconButton(onCopy, enabled = count > 0) {
            Icon(painterResource(R.drawable.ic_copy), stringResource(R.string.copy))
        }
        IconButton(onDownload, enabled = count > 0) {
            Icon(painterResource(R.drawable.ic_download), stringResource(R.string.download))
        }
        IconButton(onDelete, enabled = count > 0) { Icon(Icons.Filled.Delete, stringResource(R.string.delete)) }
    },
)

/** Asks where to, and starts: one file goes anywhere the person names, the
 *  rest into a folder they pick. */
@Composable
private fun rememberDownload(path: String, browser: Browser, model: AppModel): (List<RemoteFile>) -> Unit {
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { place ->
        val (path, files) = browser.wanted ?: return@rememberLauncherForActivityResult
        if (place != null) browser.download(path, files.first(), place)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val (path, files) = browser.wanted ?: return@rememberLauncherForActivityResult
        if (tree != null) browser.download(path, files, tree)
    }
    return { files ->
        browser.wanted = path to files
        model.leavingBriefly = true
        val one = files.singleOrNull()?.takeIf { it.kind == FileKind.FILE }
        if (one != null) picker.launch(one.name) else folderPicker.launch(null)
    }
}

@Composable
private fun DirectoryList(
    browser: Browser,
    directory: Browser.Directory,
    files: List<RemoteFile>,
    /** The names selected, or `null` while nothing is being selected. */
    selected: Set<String>?,
    onSelect: (Set<String>) -> Unit,
    onDownload: (RemoteFile) -> Unit,
    onCopy: (RemoteFile) -> Unit,
    onAsk: (Asking) -> Unit,
) {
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
        if (directory.path != "/" && selected == null) {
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
            FileRow(
                directory.path, file, selected?.contains(file.name), { browser.open(join(directory.path, file.name)) },
                { onSelect(if (selected != null && file.name in selected) selected - file.name else selected.orEmpty() + file.name) },
                onAsk, { onCopy(file) },
            ) { onDownload(file) }
        }
        if (files.isEmpty()) {
            val text = if (directory.files.isEmpty()) R.string.empty_folder else R.string.only_hidden
            item { Text(stringResource(text), Modifier.padding(16.dp)) }
        }
    }
}

@Composable
private fun FileRow(
    path: String,
    file: RemoteFile,
    /** `null` while nothing is being selected. */
    selected: Boolean?,
    onOpen: () -> Unit,
    onSelect: () -> Unit,
    onAsk: (Asking) -> Unit,
    onCopy: () -> Unit,
    onDownload: () -> Unit,
) {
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
            if (selected != null) {
                Checkbox(selected, { onSelect() })
                return@ListItem
            }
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
                    if (file.kind != FileKind.OTHER) item(R.string.download, onDownload)
                    if (file.kind != FileKind.OTHER) item(R.string.copy, onCopy)
                    item(R.string.select, onSelect)
                    item(R.string.rename) { onAsk(Asking.Rename(path, file)) }
                    // A link has no mode of its own: this would change the file behind it.
                    if (file.mode != null && file.kind != FileKind.LINK) {
                        item(R.string.permissions) { onAsk(Asking.Mode(path, file)) }
                    }
                    item(R.string.delete) { onAsk(Asking.Delete(path, listOf(file))) }
                }
            }
        },
        modifier = Modifier.combinedClickable(
            onLongClick = onSelect,
            onClick = {
                when {
                    selected != null -> onSelect()
                    folder || file.kind == FileKind.LINK -> onOpen()
                    else -> open = true
                }
            },
        ),
    )
}

/** `rwxr-xr-x` */
fun modeText(mode: UInt) = buildString {
    for (bit in 8 downTo 0) append(if (mode.toInt() shr bit and 1 == 1) "xwr"[bit % 3] else '-')
}

@Composable
private fun Ask(asking: Asking, browser: Browser, path: String, onDeleted: () -> Unit, onClose: () -> Unit) {
    val name = { it: String -> it.isNotBlank() && '/' !in it && it != "." && it != ".." }
    when (asking) {
        is Asking.Rename -> TextDialog(R.string.rename, R.string.name, asking.file.name, name, onClose) {
            browser.rename(asking.path, asking.file, it)
        }
        is Asking.NewDirectory ->
            TextDialog(R.string.new_folder, R.string.name, "", name, onClose) { browser.makeDirectory(asking.path, it) }
        Asking.GoTo ->
            TextDialog(R.string.go_to_folder, R.string.folder, path, { it.startsWith('/') }, onClose) {
                browser.open(it.trimEnd('/').ifEmpty { "/" })
            }
        is Asking.Mode -> ModeDialog(asking.file, onClose) { browser.setMode(asking.path, asking.file, it) }
        is Asking.Delete -> AlertDialog(
            onDismissRequest = onClose,
            title = {
                val one = asking.files.singleOrNull()
                val count = asking.files.size
                Text(
                    if (one != null) stringResource(R.string.delete_question, one.name)
                    else pluralStringResource(R.plurals.delete_items_question, count, count),
                )
            },
            text = {
                val one = asking.files.singleOrNull()
                Text(
                    stringResource(
                        when {
                            one == null -> R.string.delete_items_text
                            one.kind == FileKind.DIRECTORY -> R.string.delete_folder_text
                            else -> R.string.delete_file_text
                        },
                    ),
                )
            },
            confirmButton = {
                TextButton({
                    onClose()
                    browser.delete(asking.path, asking.files)
                    onDeleted()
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

/** What was copied, for as long as it can be pasted. */
@Composable
private fun PasteBar(copied: Copied, open: Boolean, onPaste: () -> Unit, onForget: () -> Unit) = Row(
    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(start = 16.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    val count = copied.files.size
    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
        val host = copied.browser.host.label
        Text(
            copied.files.singleOrNull()?.let { stringResource(R.string.copied_one, it.name, host) }
                ?: pluralStringResource(R.plurals.copied_items, count, count, host),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(stringResource(R.string.paste_hint), style = MaterialTheme.typography.bodySmall)
    }
    TextButton(onPaste, enabled = open) { Text(stringResource(R.string.paste)) }
    IconButton(onForget) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) }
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
    val name = when {
        transfer.source != null -> stringResource(R.string.copying, transfer.name, transfer.source.browser.host.label)
        transfer.upload -> stringResource(R.string.uploading, transfer.name)
        else -> stringResource(R.string.downloading, transfer.name)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val small = MaterialTheme.typography.bodySmall
            when (val now = status) {
                Transfer.Status.Counting -> Text(stringResource(R.string.counting), style = small)
                Transfer.Status.Waiting -> Text(stringResource(R.string.waiting), style = small)
                is Transfer.Status.Running -> {
                    val share = if (now.total > 0) now.bytes.toFloat() / now.total else 0f
                    LinearProgressIndicator({ share.coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(vertical = 4.dp))
                    val size = { it: Long -> Formatter.formatShortFileSize(context, it) }
                    val far = stringResource(R.string.bytes_of, size(now.bytes), size(now.total))
                    val files = if (now.count > 0) pluralStringResource(R.plurals.files_of, now.count, now.files, now.count) else null
                    Text(listOfNotNull(far, files).joinToString(" · "), style = small)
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
