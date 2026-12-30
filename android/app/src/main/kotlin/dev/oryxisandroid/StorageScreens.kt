package dev.oryxisandroid

import android.content.Intent
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.BucketAccess
import uniffi.oryxis_mobile.BucketUsage
import uniffi.oryxis_mobile.BucketVersioning
import uniffi.oryxis_mobile.LifecycleRule
import uniffi.oryxis_mobile.ObjectLabel
import uniffi.oryxis_mobile.StorageObject
import uniffi.oryxis_mobile.Told
import uniffi.oryxis_mobile.safeFileName

/** What a dialog is open for. */
private sealed interface StorageAsking {
    data object NewBucket : StorageAsking
    data class NewFolder(val at: Storage.View.Folder) : StorageAsking
    data class Rename(val bucket: String, val key: String) : StorageAsking
    data class Type(val at: Storage.View.Details, val now: String) : StorageAsking
    data class Delete(val what: Storage.Chosen) : StorageAsking
}

@Composable
fun StorageScreen(storage: Storage, model: AppModel, onLeave: () -> Unit) {
    val state by storage.state.collectAsStateWithLifecycle()
    var asking by remember { mutableStateOf<StorageAsking?>(null) }
    val back = { if (!storage.back()) onLeave() }
    BackHandler(onBack = back)
    AskForNotifications(model.settings)
    when (val view = state.view) {
        Storage.View.Buckets -> Buckets(storage, state, onLeave) { asking = it }
        is Storage.View.Folder -> Objects(storage, view, state, model, back) { asking = it }
        is Storage.View.About -> About(storage, view.bucket, state, back)
        is Storage.View.Details -> Details(storage, view, state, model, back) { asking = it }
        is Storage.View.Share -> Share(storage, view, state, model, back)
        is Storage.View.DeleteBucket -> DeleteBucket(storage, view.bucket, state, back)
    }
    asking?.let { AskStorage(it, storage) { asking = null } }
}

/** A page of a storage: what is on its way shows at the bottom of each. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StoragePage(
    storage: Storage,
    state: Storage.State,
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    top: @Composable (() -> Unit)? = null,
    button: @Composable () -> Unit = {},
    bottom: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) = Scaffold(
    topBar = { if (top != null) top() else PageBar(title, onBack, actions = actions) },
    floatingActionButton = button,
    bottomBar = {
        Column(
            Modifier.background(MaterialTheme.colorScheme.surfaceContainer).windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            ),
        ) {
            bottom()
            Transfers(storage)
        }
    },
    contentWindowInsets = WindowInsets.safeDrawing,
) { insets ->
    Column(
        Modifier.padding(insets).consumeWindowInsets(insets).fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Status(UiState(busy = state.busy, error = state.error))
        content()
    }
}

@Composable
private fun AddButton(onClick: () -> Unit) = FloatingActionButton(
    onClick, containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
) { Icon(Icons.Filled.Add, stringResource(R.string.add)) }

/** Lines and cards one below the other, no wider than they are read well. */
@Composable
private fun Cards(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.verticalScroll(rememberScrollState()).widthIn(max = Space.widest).fillMaxWidth()
        .padding(start = Space.page, top = Space.small, end = Space.page, bottom = 24.dp),
    Arrangement.spacedBy(Space.gap),
    content = content,
)

@Composable
private fun bytes(count: Long) = Formatter.formatShortFileSize(LocalContext.current, count.coerceAtLeast(0))

@Composable
private fun objects(count: Long): String {
    val some = count.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    return pluralStringResource(R.plurals.objects, some, some)
}

@Composable
private fun moment(seconds: Long): String = DateUtils.formatDateTime(
    LocalContext.current, seconds * 1000,
    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL,
)

@Composable
private fun ago(seconds: Long): String {
    val now = System.currentTimeMillis()
    if (now - seconds * 1000 < DateUtils.MINUTE_IN_MILLIS) return stringResource(R.string.just_now)
    return DateUtils.getRelativeTimeSpanString(seconds * 1000, now, DateUtils.MINUTE_IN_MILLIS).toString()
}

// The buckets.

@Composable
private fun Buckets(storage: Storage, state: Storage.State, onLeave: () -> Unit, onAsk: (StorageAsking) -> Unit) {
    val measuring by storage.measuring.collectAsStateWithLifecycle()
    val buckets = state.buckets
    // A key for one bucket makes and deletes none.
    val isOne = storage.account.bucket != null
    StoragePage(
        storage, state, storage.account.name, onLeave,
        actions = { MoreMenu(listOf(MenuEntry(R.string.refresh, R.drawable.ic_refresh) { storage.refresh() })) },
        button = { if (!isOne && !buckets.isNullOrEmpty()) AddButton { onAsk(StorageAsking.NewBucket) } },
    ) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = Space.small, bottom = Space.button)) {
            if (buckets?.isEmpty() == true) {
                item {
                    EmptyState(
                        R.string.no_buckets, R.string.no_buckets_text, stringResource(R.string.new_bucket),
                        { onAsk(StorageAsking.NewBucket) },
                    ) { Picture(R.drawable.ic_bucket) }
                }
            }
            if (!buckets.isNullOrEmpty()) {
                item {
                    Column(Modifier.padding(horizontal = Space.page)) {
                        Total(buckets.mapNotNull { state.usage[it.name] }, buckets.size, measuring, storage::stopMeasuring) {
                            storage.measure(buckets.map { it.name })
                        }
                    }
                }
                label { pluralStringResource(R.plurals.buckets, buckets.size, buckets.size) }
            }
            rows(buckets.orEmpty(), { it.name }) { bucket, shape ->
                val usage = state.usage[bucket.name]
                ItemRow(
                    bucket.name, shape,
                    icon = { IconTile(R.drawable.ic_bucket) },
                    onClick = { storage.show(Storage.View.Folder(bucket.name, "")) },
                    trailing = {
                        MoreMenu(
                            listOfNotNull(
                                MenuEntry(R.string.about_bucket, R.drawable.ic_monitor) { storage.show(Storage.View.About(bucket.name)) },
                                MenuEntry(R.string.measure, R.drawable.ic_refresh) { storage.measure(listOf(bucket.name)) },
                                if (isOne) null else MenuEntry(R.string.delete, R.drawable.ic_delete, isDanger = true) {
                                    storage.show(Storage.View.DeleteBucket(bucket.name))
                                },
                            ),
                            stringResource(R.string.actions_for, bucket.name),
                        )
                    },
                ) {
                    val now = measuring
                    Text(
                        when {
                            now?.bucket == bucket.name -> stringResource(R.string.measuring)
                            usage != null -> listOf(bytes(usage.bytes.toLong()), objects(usage.objects.toLong())).joinToString(" · ")
                            else -> stringResource(R.string.not_measured)
                        },
                    )
                }
            }
        }
    }
}

/** What all of the account's buckets come to, as far as they were measured. */
@Composable
private fun Total(
    measured: List<BucketUsage>,
    of: Int,
    measuring: Storage.Measuring?,
    onStop: () -> Unit,
    onMeasure: () -> Unit,
) = Tile(stringResource(R.string.stored), if (measured.isEmpty()) null else bytes(measured.sumOf { it.bytes.toLong() })) {
    if (measured.isEmpty()) {
        Hint(stringResource(R.string.measure_text))
    } else {
        val objects = objects(measured.sumOf { it.objects.toLong() })
        // The oldest: no part of the sum is older.
        val since = stringResource(R.string.measured_when, ago(measured.minOf { it.measured }))
        val part = if (measured.size < of) stringResource(R.string.measured_of, measured.size, of) else null
        Hint(listOfNotNull(objects, part).joinToString(" · ") + "\n" + since)
    }
    Measure(measuring, if (of > 1) R.string.measure_all else R.string.measure, onStop, onMeasure)
}

/** Starts a measurement, or shows how far it is. */
@Composable
private fun Measure(measuring: Storage.Measuring?, name: Int, onStop: () -> Unit, onMeasure: () -> Unit) {
    if (measuring == null) {
        SideButton(name, R.drawable.ic_refresh, onClick = onMeasure)
        return
    }
    LinearProgressIndicator(Modifier.fillMaxWidth())
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Space.gap), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.measuring_bucket, measuring.bucket))
            val waiting = if (measuring.waiting > 0) pluralStringResource(R.plurals.buckets_left, measuring.waiting, measuring.waiting) else null
            Hint(listOfNotNull(objects(measuring.objects), bytes(measuring.bytes), waiting).joinToString(" · "))
        }
        TextButton(onStop) { Text(stringResource(R.string.cancel)) }
    }
}

/** What a bucket comes to, and what the storage says about it. */
@Composable
private fun About(storage: Storage, bucket: String, state: Storage.State, onBack: () -> Unit) {
    val measuring by storage.measuring.collectAsStateWithLifecycle()
    val usage = state.usage[bucket]
    StoragePage(
        storage, state, bucket, onBack,
        actions = { MoreMenu(listOf(MenuEntry(R.string.refresh, R.drawable.ic_refresh) { storage.refresh() })) },
    ) {
        Cards {
            Tile(stringResource(R.string.stored), usage?.let { bytes(it.bytes.toLong()) }) {
                if (usage == null) {
                    Hint(stringResource(R.string.measure_text))
                } else {
                    val change = usage.modified?.let { stringResource(R.string.last_change, moment(it)) }
                    val since = stringResource(R.string.measured_when, ago(usage.measured))
                    Hint(listOfNotNull(objects(usage.objects.toLong()), change, since).joinToString("\n"))
                }
                // Another bucket's turn says nothing about this one.
                if (measuring == null || measuring?.bucket == bucket) {
                    Measure(measuring, R.string.measure, storage::stopMeasuring) { storage.measure(listOf(bucket)) }
                } else {
                    Hint(stringResource(R.string.measuring_bucket, measuring!!.bucket))
                }
            }
            if (usage != null && usage.folders.isNotEmpty() && usage.bytes > 0u) {
                Tile(stringResource(R.string.largest_folders), null) {
                    usage.folders.forEach {
                        val name = it.name.ifEmpty { stringResource(R.string.in_no_folder) }
                        Meter(name, it.bytes.toFloat() / usage.bytes.toFloat(), "${bytes(it.bytes.toLong())} · ${objects(it.objects.toLong())}")
                    }
                }
            }
            if (usage != null && usage.classes.size > 1 && usage.bytes > 0u) {
                Tile(stringResource(R.string.storage_classes), null) {
                    usage.classes.forEach { Meter(it.name, it.bytes.toFloat() / usage.bytes.toFloat(), bytes(it.bytes.toLong())) }
                }
            }
            val facts = state.facts ?: return@Cards
            val refused = stringResource(R.string.key_may_not_ask)
            val silent = stringResource(R.string.storage_silent)
            Tile(stringResource(R.string.bucket_settings), null) {
                Fact(
                    R.string.access,
                    when (facts.access) {
                        BucketAccess.PUBLIC -> stringResource(R.string.access_public)
                        BucketAccess.PRIVATE -> stringResource(R.string.access_private)
                        BucketAccess.NOT_ALLOWED -> refused
                        BucketAccess.NOT_OFFERED -> silent
                    },
                    isWarning = facts.access == BucketAccess.PUBLIC,
                )
                Fact(
                    R.string.versioning,
                    when (facts.versioning) {
                        BucketVersioning.ON -> stringResource(R.string.versioning_on)
                        BucketVersioning.PAUSED -> stringResource(R.string.versioning_paused)
                        BucketVersioning.OFF -> stringResource(R.string.versioning_off)
                        BucketVersioning.NOT_ALLOWED -> refused
                        BucketVersioning.NOT_OFFERED -> silent
                    },
                )
                facts.region?.let { Fact(R.string.storage_region, it) }
                state.buckets?.find { it.name == bucket }?.created?.let { Fact(R.string.created, moment(it)) }
            }
            Tile(stringResource(R.string.lifecycle), null) {
                when (facts.lifecycleTold) {
                    Told.NOT_ALLOWED -> Hint(refused)
                    Told.NOT_OFFERED -> Hint(silent)
                    Told.YES -> {
                        if (facts.lifecycle.isEmpty()) Hint(stringResource(R.string.no_lifecycle))
                        facts.lifecycle.forEach { Rule(it) }
                    }
                }
            }
            facts.unfinished?.takeIf { it.count > 0u }?.let { left ->
                Tile(stringResource(R.string.unfinished_uploads), "${left.count}${if (left.hasMore) "+" else ""}") {
                    Hint(stringResource(R.string.unfinished_uploads_text))
                    left.oldest?.let { Hint(stringResource(R.string.unfinished_oldest, moment(it))) }
                    SideButton(R.string.clear_unfinished, R.drawable.ic_delete, !state.busy) { storage.clearUnfinished(bucket) }
                }
            }
            if (storage.account.bucket == null) {
                DangerButton(R.string.delete_bucket, !state.busy, R.drawable.ic_delete) { storage.show(Storage.View.DeleteBucket(bucket)) }
            }
        }
    }
}

@Composable
private fun Fact(name: Int, value: String, isWarning: Boolean = false) = Fact(stringResource(name), value, isWarning)

@Composable
private fun Fact(name: String, value: String, isWarning: Boolean = false) = Column(Modifier.fillMaxWidth()) {
    Text(name, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    SelectionContainer {
        Text(
            value, color = MaterialTheme.colorScheme.run { if (isWarning) error else onSurface },
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

/** What the storage does with old objects by itself. */
@Composable
private fun Rule(rule: LifecycleRule) = Column(Modifier.fillMaxWidth()) {
    val where = if (rule.prefix.isEmpty()) stringResource(R.string.rule_everywhere) else stringResource(R.string.rule_under, rule.prefix)
    val name = rule.name.ifEmpty { where }
    Text(if (rule.enabled) name else stringResource(R.string.rule_off, name))
    val days = @Composable { what: Int, count: UInt? -> count?.let { pluralStringResource(what, it.toInt(), it.toInt()) } }
    val lines = listOfNotNull(
        where.takeIf { it != name },
        if (rule.hasFilter) stringResource(R.string.rule_filtered) else null,
        rule.moveAfterDays?.let { pluralStringResource(R.plurals.rule_move, it.toInt(), it.toInt(), rule.moveTo.orEmpty()) },
        days(R.plurals.rule_delete, rule.deleteAfterDays),
        rule.deleteOn?.let { stringResource(R.string.rule_delete_on, moment(it)) },
        days(R.plurals.rule_old_versions, rule.deleteOldVersionsAfterDays),
        days(R.plurals.rule_uploads, rule.abortUploadsAfterDays),
    )
    lines.forEach { Hint(it) }
}

// The objects.

@Composable
private fun Objects(
    storage: Storage,
    view: Storage.View.Folder,
    state: Storage.State,
    model: AppModel,
    onBack: () -> Unit,
    onAsk: (StorageAsking) -> Unit,
) {
    val order by storage.order.collectAsStateWithLifecycle()
    val chosen by storage.chosen.collectAsStateWithLifecycle()
    val listing = state.listing
    var searching by remember(view) { mutableStateOf(state.search.isNotEmpty()) }
    // `null` while nothing is being selected.
    var selected by remember(view) { mutableStateOf<Set<String>?>(null) }
    val files = remember(listing, order) {
        when (order) {
            Storage.Order.Name -> listing?.objects
            Storage.Order.Newest -> listing?.objects?.sortedByDescending { it.modified }
            Storage.Order.Largest -> listing?.objects?.sortedByDescending { it.size }
        }.orEmpty()
    }
    val download = rememberStorageDownload(storage, model)
    val some = { keys: Collection<String> -> Storage.Chosen(view.bucket, keys.toList()) }
    val stopSearching = {
        searching = false
        storage.search("")
    }
    BackHandler(selected != null || searching) { if (selected != null) selected = null else stopSearching() }

    StoragePage(
        storage, state, view.bucket, onBack,
        actions = {
            IconButton({ if (searching) stopSearching() else searching = true }) { Icon(Icons.Filled.Search, stringResource(R.string.search)) }
            SortMenu(order) { storage.order.value = it }
            MoreMenu(
                listOf(
                    MenuEntry(R.string.select, R.drawable.ic_select) { selected = emptySet() },
                    MenuEntry(R.string.refresh, R.drawable.ic_refresh) { storage.refresh() },
                    MenuEntry(R.string.about_bucket, R.drawable.ic_monitor) { storage.show(Storage.View.About(view.bucket)) },
                ),
            )
        },
        top = selected?.let { keys ->
            {
                val take = { act: (Storage.Chosen) -> Unit ->
                    act(some(keys))
                    selected = null
                }
                SelectionTop(
                    keys.size,
                    onClose = { selected = null },
                    onAll = { selected = listing?.run { folders + objects.map { it.key } }.orEmpty().toSet() },
                    onDownload = { take(download) },
                    onCopy = { take(storage::choose) },
                    onDelete = { take { onAsk(StorageAsking.Delete(it)) } },
                )
            }
        },
        button = { if (selected == null) AddObjects(storage, view, model) { onAsk(StorageAsking.NewFolder(view)) } },
        bottom = {
            chosen?.let { what ->
                val count = what.keys.size
                PasteBar(
                    what.keys.singleOrNull()?.let { stringResource(R.string.copied_one, leaf(it), what.bucket) }
                        ?: pluralStringResource(R.plurals.copied_items, count, count, what.bucket),
                    stringResource(R.string.storage_paste_hint), { storage.choose(null) },
                ) {
                    TextButton({ storage.put(what, view, move = false) }) { Text(stringResource(R.string.copy)) }
                    TextButton({ storage.put(what, view, move = true) }) { Text(stringResource(R.string.move)) }
                }
            }
        },
    ) {
        val names = view.prefix.removeSuffix("/").split('/').takeIf { view.prefix.isNotEmpty() }.orEmpty()
        // At the top, the title says it all.
        if (names.isNotEmpty()) {
            Path(names, R.drawable.ic_bucket, stringResource(R.string.top_of_bucket)) { depth ->
                storage.show(Storage.View.Folder(view.bucket, names.take(depth).joinToString("") { "$it/" }))
            }
        }
        if (searching) {
            Field(
                stringResource(R.string.search), state.search, modifier = Modifier.padding(horizontal = Space.page),
                help = stringResource(R.string.storage_search_text),
            ) { storage.search(it) }
        }
        if (listing == null) return@StoragePage
        val pick = { key: String -> selected = selected.orEmpty().let { if (key in it) it - key else it + key } }
        val common = { key: String, isObject: Boolean ->
            listOfNotNull(
                MenuEntry(R.string.download, R.drawable.ic_download) { download(some(listOf(key))) },
                if (isObject) MenuEntry(R.string.share_link, R.drawable.ic_link) { storage.show(Storage.View.Share(view.bucket, key)) } else null,
                MenuEntry(R.string.copy_or_move, R.drawable.ic_copy) { storage.choose(some(listOf(key))) },
                MenuEntry(R.string.select, R.drawable.ic_select) { pick(key) },
                MenuEntry(R.string.rename, R.drawable.ic_edit) { onAsk(StorageAsking.Rename(view.bucket, key)) },
                MenuEntry(R.string.delete, R.drawable.ic_delete, isDanger = true) { onAsk(StorageAsking.Delete(some(listOf(key)))) },
            )
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = Space.button)) {
            items(listing.folders) { folder ->
                FileRow(
                    leaf(folder), R.drawable.ic_folder_full, true, stringResource(R.string.folder), selected?.contains(folder),
                    { pick(folder) }, { storage.show(Storage.View.Folder(view.bucket, folder)) }, common(folder, false),
                )
            }
            items(files) { file ->
                FileRow(
                    leaf(file.key), pictureOf(file.key), false, details(file), selected?.contains(file.key),
                    { pick(file.key) }, { storage.show(Storage.View.Details(view.bucket, file.key)) }, common(file.key, true),
                )
            }
            if (listing.size == 0 && listing.next == null) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(40.dp), Arrangement.spacedBy(Space.page), Alignment.CenterHorizontally,
                    ) {
                        Picture(R.drawable.ic_folder)
                        val text = if (state.search.isEmpty()) R.string.empty_folder else R.string.storage_nothing_found
                        Quiet { Text(stringResource(text), textAlign = TextAlign.Center) }
                    }
                }
            }
            if (listing.next != null) {
                item {
                    LaunchedEffect(listing, state.busy) { storage.more() }
                    Column(Modifier.padding(Space.page)) {
                        Hint(
                            stringResource(
                                when {
                                    listing.size >= Storage.MOST_SHOWN -> R.string.storage_most_shown
                                    order == Storage.Order.Name -> R.string.storage_loading_more
                                    else -> R.string.storage_sorted_so_far
                                },
                                listing.size,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun details(file: StorageObject): String = listOfNotNull(
    bytes(file.size.toLong()),
    file.modified?.let { moment(it) },
    file.storageClass.takeIf { it.isNotEmpty() && it != "STANDARD" },
).joinToString(" · ")

@Composable
private fun SortMenu(order: Storage.Order, onChoose: (Storage.Order) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val name = when (order) {
        Storage.Order.Name -> R.string.sort_name
        Storage.Order.Newest -> R.string.sort_newest
        Storage.Order.Largest -> R.string.sort_largest
    }
    Box {
        IconButton({ open = true }) { Glyph(R.drawable.ic_sort, stringResource(R.string.sort_by, stringResource(name))) }
        val entry = { title: Int, icon: Int, value: Storage.Order ->
            MenuEntry(title, if (value == order) R.drawable.ic_check else icon) { onChoose(value) }
        }
        EntryMenu(
            listOf(
                entry(R.string.sort_name, R.drawable.ic_text, Storage.Order.Name),
                entry(R.string.sort_newest, R.drawable.ic_timer, Storage.Order.Newest),
                entry(R.string.sort_largest, R.drawable.ic_monitor, Storage.Order.Largest),
            ),
            open,
        ) { open = false }
    }
}

@Composable
private fun AddObjects(storage: Storage, view: Storage.View.Folder, model: AppModel, onNewFolder: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    // Where they go: another folder may be shown by the answer.
    var into by remember { mutableStateOf(view) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) storage.upload(into, it)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) storage.uploadFolder(into, it)
    }
    val leave = {
        into = view
        model.leavingBriefly = true
    }
    Box {
        AddButton { open = true }
        EntryMenu(
            listOf(
                MenuEntry(R.string.upload_files, R.drawable.ic_upload) {
                    leave()
                    picker.launch(arrayOf("*/*"))
                },
                MenuEntry(R.string.upload_folder, R.drawable.ic_folder) {
                    leave()
                    folderPicker.launch(null)
                },
                MenuEntry(R.string.new_folder, R.drawable.ic_new_folder, act = onNewFolder),
            ),
            open,
        ) { open = false }
    }
}

/** Asks where to, and starts: one object goes anywhere the person names, the
 *  rest into a folder they pick. */
@Composable
private fun rememberStorageDownload(storage: Storage, model: AppModel): (Storage.Chosen) -> Unit {
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { place ->
        val what = storage.wanted ?: return@rememberLauncherForActivityResult
        if (place != null) storage.download(what.bucket, what.keys.first(), place)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val what = storage.wanted ?: return@rememberLauncherForActivityResult
        if (tree != null) storage.download(what, tree)
    }
    return { what ->
        storage.wanted = what
        model.leavingBriefly = true
        val one = what.keys.singleOrNull()?.takeIf { !it.endsWith('/') }
        if (one != null) picker.launch(safeFileName(leaf(one))) else folderPicker.launch(null)
    }
}

@Composable
private fun Details(
    storage: Storage,
    view: Storage.View.Details,
    state: Storage.State,
    model: AppModel,
    onBack: () -> Unit,
    onAsk: (StorageAsking) -> Unit,
) {
    val download = rememberStorageDownload(storage, model)
    val some = Storage.Chosen(view.bucket, listOf(view.key))
    StoragePage(
        storage, state, leaf(view.key), onBack,
        actions = {
            MoreMenu(
                listOf(
                    MenuEntry(R.string.copy_or_move, R.drawable.ic_copy) {
                        storage.choose(some)
                        onBack()
                    },
                    MenuEntry(R.string.rename, R.drawable.ic_edit) { onAsk(StorageAsking.Rename(view.bucket, view.key)) },
                    MenuEntry(R.string.change_type, R.drawable.ic_text) {
                        onAsk(StorageAsking.Type(view, state.details?.contentType.orEmpty()))
                    },
                    MenuEntry(R.string.refresh, R.drawable.ic_refresh) { storage.refresh() },
                    MenuEntry(R.string.delete, R.drawable.ic_delete, isDanger = true) { onAsk(StorageAsking.Delete(some)) },
                ),
            )
        },
    ) {
        val details = state.details ?: return@StoragePage
        Cards {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
                SideButton(R.string.download, R.drawable.ic_download) { download(some) }
                SideButton(R.string.share_link, R.drawable.ic_link) { storage.show(Storage.View.Share(view.bucket, view.key)) }
            }
            FormSection {
                Fact(R.string.object_size, bytes(details.size.toLong()))
                Fact(R.string.object_type, details.contentType.ifEmpty { stringResource(R.string.none) })
                details.modified?.let { Fact(R.string.modified, moment(it)) }
                Fact(R.string.object_key, view.key)
                Fact(R.string.storage_class, details.storageClass)
                details.encryption?.let { Fact(R.string.encrypted_with, it) }
                details.version?.let { Fact(R.string.version, it) }
                Fact(R.string.etag, details.etag)
            }
            Labels(R.string.tags, details.tags)
            Labels(R.string.metadata, details.metadata)
            Labels(R.string.headers, details.headers)
        }
    }
}

@Composable
private fun Labels(title: Int, labels: List<ObjectLabel>) {
    if (labels.isNotEmpty()) FormSection(title) { labels.forEach { Fact(it.name, it.value) } }
}

private val lifetimes = listOf(15 * 60, 60 * 60, 24 * 60 * 60, 7 * 24 * 60 * 60)

@Composable
private fun Share(storage: Storage, view: Storage.View.Share, state: Storage.State, model: AppModel, onBack: () -> Unit) {
    val context = LocalContext.current
    var seconds by remember { mutableIntStateOf(lifetimes[1]) }
    var until by remember { mutableStateOf<Long?>(null) }
    val names = lifetimes.zip(listOf(R.string.for_minutes, R.string.for_an_hour, R.string.for_a_day, R.string.for_a_week).map { stringResource(it) }).toMap()
    val link = {
        storage.link(view, seconds.toUInt())?.also { until = System.currentTimeMillis() / 1000 + seconds }
    }
    Form(R.string.share_link, UiState(error = state.error), onBack, stringResource(R.string.copy_link), onDone = { link()?.let(model::copy) }) {
        FormSection {
            Text(leaf(view.key), style = MaterialTheme.typography.titleMedium)
            Choice(stringResource(R.string.link_works), seconds, lifetimes, { names.getValue(it) }) {
                seconds = it ?: seconds
                until = null
            }
        }
        Note(stringResource(R.string.link_warning))
        if (storage.account.hasSessionToken) Hint(stringResource(R.string.link_token))
        until?.let { Hint(stringResource(R.string.link_copied, moment(it))) }
        SideButton(R.string.send_link, R.drawable.ic_link) {
            link()?.let {
                model.leavingBriefly = true
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, it)
                context.startActivity(Intent.createChooser(send, null))
            }
        }
    }
}

/** A page, not a dialog: a whole bucket is not deleted in a hurry. */
@Composable
private fun DeleteBucket(storage: Storage, bucket: String, state: Storage.State, onBack: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    Form(R.string.delete_bucket, UiState(error = state.error), onBack) {
        Note(stringResource(R.string.delete_bucket_text, bucket), isError = true)
        state.usage[bucket]?.let {
            Hint(stringResource(R.string.delete_bucket_holds, objects(it.objects.toLong()), bytes(it.bytes.toLong()), ago(it.measured)))
        }
        FormSection {
            Field(stringResource(R.string.type_bucket_name), typed, help = bucket) { typed = it }
            DangerButton(R.string.delete_bucket, typed == bucket, R.drawable.ic_delete) { storage.deleteBucket(bucket) }
        }
    }
}

@Composable
private fun AskStorage(asking: StorageAsking, storage: Storage, onClose: () -> Unit) {
    val name = { it: String -> it.isNotBlank() && '/' !in it && it != "." && it != ".." }
    when (asking) {
        StorageAsking.NewBucket ->
            TextDialog(R.string.new_bucket, R.string.name, "", { it.isNotBlank() }, onClose) { storage.createBucket(it) }
        is StorageAsking.NewFolder ->
            TextDialog(R.string.new_folder, R.string.name, "", name, onClose) { storage.makeFolder(asking.at, it) }
        is StorageAsking.Rename -> TextDialog(R.string.rename, R.string.name, leaf(asking.key), name, onClose) {
            storage.rename(asking.bucket, asking.key, it)
        }
        is StorageAsking.Type -> TextDialog(R.string.change_type, R.string.object_type, asking.now, { '/' in it }, onClose) {
            storage.setType(asking.at, it)
        }
        is StorageAsking.Delete -> AlertDialog(
            onDismissRequest = onClose,
            title = {
                val count = asking.what.keys.size
                Text(
                    asking.what.keys.singleOrNull()?.let { stringResource(R.string.delete_question, leaf(it)) }
                        ?: pluralStringResource(R.plurals.delete_items_question, count, count),
                )
            },
            text = {
                val hasFolder = asking.what.keys.any { it.endsWith('/') }
                Text(stringResource(if (hasFolder) R.string.delete_objects_text else R.string.delete_object_text))
            },
            confirmButton = {
                TextButton({
                    onClose()
                    storage.delete(asking.what)
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
