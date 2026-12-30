package dev.oryxisandroid

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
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
            PageBar(browser.host.label, onLeave) {
                val disconnect = MenuEntry(R.string.disconnect, R.drawable.ic_close) {
                    onLeave()
                    model.close(browser)
                }
                val rest = if (!open) emptyList() else listOf(
                    MenuEntry(R.string.select, R.drawable.ic_select) { select(emptySet()) },
                    MenuEntry(R.string.refresh, R.drawable.ic_refresh) { browser.refresh() },
                    MenuEntry(R.string.go_to_folder, R.drawable.ic_arrow) { asking = Asking.GoTo },
                    MenuEntry(if (hidden) R.string.hide_hidden else R.string.show_hidden, R.drawable.ic_eye) {
                        hidden = !hidden
                    },
                )
                MoreMenu(rest + disconnect)
            }
        },
        floatingActionButton = { if (open && !selecting) AddMenu(browser, model) { asking = Asking.NewDirectory(directory.path) } },
        bottomBar = {
            Column(
                Modifier.background(MaterialTheme.colorScheme.surfaceContainer).windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
                ),
            ) {
                if (copied != null) PasteBar(copied, open, { browser.paste(directory.path, copied) }) { model.copyFiles(null) }
                Transfers(browser)
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { insets ->
        Column(Modifier.padding(insets).consumeWindowInsets(insets).fillMaxSize()) {
            Box(Modifier.fillMaxWidth()) {
                if (directory.busy || status == Tab.Status.Connecting) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            when (val now = status) {
                Tab.Status.Connecting ->
                    Quiet { Text(stringResource(R.string.connecting, browser.host.hostname), Modifier.padding(Space.page)) }
                is Tab.Status.Ended -> Column(Modifier.padding(Space.page), Arrangement.spacedBy(Space.gap)) {
                    Note(now.error ?: stringResource(R.string.session_ended), isError = true)
                    VpnHint(browser.host, model.ui.collectAsStateWithLifecycle().value, now.error)
                    SideButton(R.string.reconnect, R.drawable.ic_refresh) { model.reconnect(browser) }
                }
                Tab.Status.Open -> {
                    directory.error?.let {
                        Note(it, isError = true, Modifier.padding(horizontal = Space.page, vertical = 4.dp))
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
private fun AddMenu(browser: Browser, model: AppModel, onNewDirectory: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) browser.upload(it)
    }
    Box {
        FloatingActionButton(
            { open = true }, containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ) { Icon(Icons.Filled.Add, stringResource(R.string.add)) }
        EntryMenu(
            listOf(
                MenuEntry(R.string.upload_files, R.drawable.ic_upload) {
                    model.leavingBriefly = true
                    picker.launch(arrayOf("*/*"))
                },
                MenuEntry(R.string.new_folder, R.drawable.ic_new_folder, act = onNewDirectory),
            ),
            open,
        ) { open = false }
    }
}

/** What is selected, and what to do with it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SelectionTop(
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
        IconButton(onAll) { Glyph(R.drawable.ic_select, stringResource(R.string.select_all)) }
        IconButton(onCopy, enabled = count > 0) {
            Glyph(R.drawable.ic_copy, stringResource(R.string.copy))
        }
        IconButton(onDownload, enabled = count > 0) {
            Glyph(R.drawable.ic_download, stringResource(R.string.download))
        }
        IconButton(onDelete, enabled = count > 0) { Glyph(R.drawable.ic_delete, stringResource(R.string.delete)) }
    },
    expandedHeight = if (isLow()) 48.dp else 64.dp,
    // Another colour: taps select now, and open nothing.
    colors = MaterialTheme.colorScheme.run {
        TopAppBarDefaults.topAppBarColors(
            containerColor = secondaryContainer, titleContentColor = onSecondaryContainer,
            navigationIconContentColor = onSecondaryContainer, actionIconContentColor = onSecondaryContainer,
        )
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

    val names = directory.path.split('/').filter { it.isNotEmpty() }
    Path(names, R.drawable.ic_server, stringResource(R.string.top_folder)) {
        browser.open("/" + names.take(it).joinToString("/"))
    }
    LazyColumn(Modifier.fillMaxSize(), place, PaddingValues(bottom = Space.button)) {
        // A server may list a name twice, so the name is no key.
        items(files) { file ->
            FileRow(
                directory.path, file, selected?.contains(file.name), { browser.open(join(directory.path, file.name)) },
                { onSelect(if (selected != null && file.name in selected) selected - file.name else selected.orEmpty() + file.name) },
                onAsk, { onCopy(file) },
            ) { onDownload(file) }
        }
        if (files.isEmpty()) {
            val title = if (directory.files.isEmpty()) R.string.empty_folder else R.string.only_hidden
            item {
                Column(
                    Modifier.fillMaxWidth().padding(40.dp), Arrangement.spacedBy(Space.page),
                    Alignment.CenterHorizontally,
                ) {
                    Picture(R.drawable.ic_folder)
                    Quiet { Text(stringResource(title), textAlign = TextAlign.Center) }
                }
            }
        }
    }
}

/** Where this is: every folder on the way here leads back to itself.
 *  [onOpen] is told how many of [names] lead to it. */
@Composable
internal fun Path(names: List<String>, @DrawableRes top: Int, topName: String, onOpen: (Int) -> Unit) {
    val scroll = rememberScrollState()
    // The end of a long one is what tells folders apart.
    LaunchedEffect(names, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = Space.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val step = Modifier.heightIn(min = 48.dp).widthIn(min = 40.dp)
        Box(step.clip(MaterialTheme.shapes.small).clickable { onOpen(0) }, Alignment.Center) {
            Glyph(
                top, topName, 20.dp,
                if (names.isEmpty()) colors.primary else colors.onSurfaceVariant,
            )
        }
        names.forEachIndexed { at, name ->
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), colors.outline)
            val here = at == names.lastIndex
            Box(
                step.clip(MaterialTheme.shapes.small)
                    .clickable(enabled = !here) { onOpen(at + 1) }
                    .padding(horizontal = 6.dp),
                Alignment.Center,
            ) {
                Text(
                    name, color = if (here) colors.primary else colors.onSurfaceVariant, maxLines = 1,
                    style = MaterialTheme.typography.run { if (here) titleSmall else bodyMedium },
                )
            }
        }
    }
}

/** Names that end like this, and the picture for them. */
private val pictures = listOf(
    R.drawable.ic_image to "png jpg jpeg gif webp svg bmp ico heic avif tif tiff",
    R.drawable.ic_archive to "zip tar gz tgz bz2 xz zst 7z rar jar apk deb rpm iso img",
    R.drawable.ic_media to "mp3 ogg opus flac wav m4a mp4 mkv webm avi mov",
    R.drawable.ic_key to "pem key pub crt cer p12 pfx kdbx",
    R.drawable.ic_snippet to
        "sh bash zsh fish py rb pl js ts tsx jsx c h cc cpp hpp rs go java kt cs php lua sql html css json xml yml yaml toml",
    R.drawable.ic_text to "txt md rst log csv conf cfg ini env pdf doc docx odt service",
).flatMap { (icon, ends) -> ends.split(' ').map { it to icon } }.toMap()

private fun pictureOf(file: RemoteFile) = when (file.kind) {
    FileKind.DIRECTORY -> R.drawable.ic_folder_full
    FileKind.LINK -> R.drawable.ic_link
    else -> pictureOf(file.name)
}

@DrawableRes
internal fun pictureOf(name: String) = pictures[name.substringAfterLast('.', "").lowercase()] ?: R.drawable.ic_file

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
    val entries = buildList {
        if (file.kind != FileKind.OTHER) {
            add(MenuEntry(R.string.download, R.drawable.ic_download, act = onDownload))
            add(MenuEntry(R.string.copy, R.drawable.ic_copy, act = onCopy))
        }
        add(MenuEntry(R.string.select, R.drawable.ic_select, act = onSelect))
        add(MenuEntry(R.string.rename, R.drawable.ic_edit) { onAsk(Asking.Rename(path, file)) })
        // A link has no mode of its own: this would change the file behind it.
        if (file.mode != null && file.kind != FileKind.LINK) {
            add(MenuEntry(R.string.permissions, R.drawable.ic_lock) { onAsk(Asking.Mode(path, file)) })
        }
        add(MenuEntry(R.string.delete, R.drawable.ic_delete, isDanger = true) { onAsk(Asking.Delete(path, listOf(file))) })
    }
    FileRow(
        file.name, pictureOf(file), folder, details.joinToString(" · "), selected, onSelect,
        onOpen.takeIf { folder || file.kind == FileKind.LINK }, entries,
    )
}

/** A file or a folder, on a host or in a storage. */
@Composable
internal fun FileRow(
    name: String,
    @DrawableRes icon: Int,
    folder: Boolean,
    details: String,
    /** `null` while nothing is being selected. */
    selected: Boolean?,
    onSelect: () -> Unit,
    /** What a tap does; without it, it opens the menu. */
    onOpen: (() -> Unit)?,
    entries: List<MenuEntry>,
) {
    var open by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected == true) colors.secondaryContainer else Color.Transparent)
            .combinedClickable(
                onLongClick = onSelect,
                onClick = {
                    when {
                        selected != null -> onSelect()
                        onOpen != null -> onOpen()
                        else -> open = true
                    }
                },
            )
            .heightIn(min = 64.dp)
            .padding(start = Space.page, top = 6.dp, end = 6.dp, bottom = 6.dp),
        Arrangement.spacedBy(14.dp),
        Alignment.CenterVertically,
    ) {
        IconTile(
            icon,
            if (folder) colors.primaryContainer else colors.surfaceContainerHigh,
            if (folder) colors.primary else colors.onSurfaceVariant,
        )
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            Text(details, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (selected != null) {
            Checkbox(selected, { onSelect() })
        } else {
            Box {
                IconButton({ open = true }) {
                    Icon(
                        Icons.Filled.MoreVert, stringResource(R.string.actions_for, name),
                        tint = colors.onSurfaceVariant,
                    )
                }
                EntryMenu(entries, open) { open = false }
            }
        }
    }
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
internal fun TextDialog(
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
private fun PasteBar(copied: Copied, open: Boolean, onPaste: () -> Unit, onForget: () -> Unit) {
    val count = copied.files.size
    val host = copied.browser.host.label
    PasteBar(
        copied.files.singleOrNull()?.let { stringResource(R.string.copied_one, it.name, host) }
            ?: pluralStringResource(R.plurals.copied_items, count, count, host),
        stringResource(R.string.paste_hint), onForget,
    ) { TextButton(onPaste, enabled = open) { Text(stringResource(R.string.paste)) } }
}

@Composable
internal fun PasteBar(title: String, hint: String, onForget: () -> Unit, actions: @Composable () -> Unit) = Row(
    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(start = Space.page),
    Arrangement.spacedBy(Space.gap),
    verticalAlignment = Alignment.CenterVertically,
) {
    Glyph(R.drawable.ic_paste)
    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(hint, style = MaterialTheme.typography.bodySmall)
    }
    actions()
    IconButton(onForget) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) }
}

@Composable
internal fun Transfers(queue: TransferQueue) {
    val transfers by queue.transfers.collectAsStateWithLifecycle()
    if (transfers.isEmpty()) return
    var open by rememberSaveable { mutableStateOf(true) }
    val turn by animateFloatAsState(if (open) 0f else 180f)
    val state = stringResource(if (open) R.string.is_open else R.string.is_closed)
    var going = 0
    for (transfer in transfers) key(transfer) {
        val status by transfer.status.collectAsStateWithLifecycle()
        if (status !is Transfer.Status.Done && status !is Transfer.Status.Failed && status != Transfer.Status.Exists) going++
    }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable { open = !open }.semantics { stateDescription = state }
                .padding(start = Space.page, end = Space.small),
            Arrangement.spacedBy(Space.small),
            Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.transfers), style = MaterialTheme.typography.titleSmall)
            Text(
                if (going > 0) pluralStringResource(R.plurals.transfers_going, going, going) else "",
                Modifier.weight(1f), MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
            )
            TextButton({ queue.clearDone() }) { Text(stringResource(R.string.clear_done)) }
            Icon(Icons.Filled.KeyboardArrowDown, null, Modifier.rotate(turn))
        }
        // Little room is left to the files when a phone is held sideways.
        AnimatedVisibility(open) {
            LazyColumn(Modifier.heightIn(max = if (isLow()) 96.dp else 220.dp)) {
                items(transfers) { TransferRow(it, queue) }
            }
        }
    }
}

@Composable
private fun TransferRow(transfer: Transfer, queue: TransferQueue) {
    val context = LocalContext.current
    val status by transfer.status.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.padding(start = Space.page, end = 4.dp), Arrangement.spacedBy(Space.gap), Alignment.CenterVertically,
    ) {
        val (sign, tint) = when (status) {
            Transfer.Status.Done -> R.drawable.ic_check to colors.primary
            is Transfer.Status.Failed -> R.drawable.ic_warning to colors.error
            Transfer.Status.Exists -> R.drawable.ic_warning to colors.tertiary
            else -> transfer.icon to colors.onSurfaceVariant
        }
        Glyph(sign, size = 20.dp, tint = tint)
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(transfer.title(context), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            val line = @Composable { text: String, color: Color ->
                Text(text, color = color, style = MaterialTheme.typography.bodySmall)
            }
            when (val now = status) {
                Transfer.Status.Counting -> line(stringResource(R.string.counting), colors.onSurfaceVariant)
                Transfer.Status.Waiting -> line(stringResource(R.string.waiting), colors.onSurfaceVariant)
                is Transfer.Status.Running -> {
                    val share = if (now.total > 0) now.bytes.toFloat() / now.total else 0f
                    LinearProgressIndicator({ share.coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(vertical = 4.dp))
                    val size = { it: Long -> Formatter.formatShortFileSize(context, it) }
                    val far = stringResource(R.string.bytes_of, size(now.bytes), size(now.total))
                    val files = if (now.count > 0) pluralStringResource(R.plurals.files_of, now.count, now.files, now.count) else null
                    line(listOfNotNull(far, files).joinToString(" · "), colors.onSurfaceVariant)
                }
                is Transfer.Status.Working -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
                    val count = now.objects.toInt()
                    line(
                        if (count == 0) stringResource(R.string.storage_working) else pluralStringResource(R.plurals.objects, count, count),
                        colors.onSurfaceVariant,
                    )
                }
                Transfer.Status.Done -> line(stringResource(R.string.transfer_done), colors.onSurfaceVariant)
                is Transfer.Status.Failed -> line(now.error, colors.error)
                Transfer.Status.Exists -> line(stringResource(R.string.exists_there), colors.tertiary)
            }
        }
        if (status is Transfer.Status.Failed) {
            TextButton({ queue.start(transfer, replace = false) }) { Text(stringResource(R.string.retry)) }
        }
        if (status == Transfer.Status.Exists) {
            TextButton({ queue.start(transfer, replace = true) }) { Text(stringResource(R.string.replace)) }
        }
        IconButton({ queue.drop(transfer) }) { Glyph(R.drawable.ic_close, stringResource(R.string.cancel), 20.dp) }
    }
}
