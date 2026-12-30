package dev.oryxisandroid

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.BucketFacts
import uniffi.oryxis_mobile.BucketUsage
import uniffi.oryxis_mobile.FileKind
import uniffi.oryxis_mobile.InternalException
import uniffi.oryxis_mobile.MobileException
import uniffi.oryxis_mobile.ObjectDetails
import uniffi.oryxis_mobile.ObjectPlace
import uniffi.oryxis_mobile.ObjectStorage
import uniffi.oryxis_mobile.StorageAccount
import uniffi.oryxis_mobile.StorageBucket
import uniffi.oryxis_mobile.StorageObject
import uniffi.oryxis_mobile.StorageProgress
import uniffi.oryxis_mobile.StorageUpload
import uniffi.oryxis_mobile.safeFileName
import java.io.File
import java.io.IOException

/** What the vault keeps and gives for a storage account. */
class StorageKeeper(
    val open: () -> ObjectStorage,
    val usage: () -> List<BucketUsage>,
    val keep: (BucketUsage) -> Unit,
    val forget: (bucket: String) -> Unit,
)

/** A name as it is read: the last part of a key, or of a folder's prefix. */
fun leaf(key: String) = key.removeSuffix("/").substringAfterLast('/').ifEmpty { key }

/** The prefix [key] is in: empty at the top of the bucket. */
fun above(key: String) = key.dropLast(1).let { it.take(it.lastIndexOf('/') + 1) }

/** What a storage does by itself with an object or a folder. */
enum class Work { Copy, Move, Delete, DeleteBucket }

/** A transfer to or from a bucket, or with [work] one inside the storage. */
class StorageTransfer(
    val bucket: String,
    key: String,
    upload: Boolean,
    near: File,
    document: Uri = Uri.EMPTY,
    into: FileKind? = null,
    name: String = leaf(key),
    val work: Work? = null,
    /** With [work], what it is done to; the target is [bucket] and `remote`. */
    val originals: List<ObjectPlace> = emptyList(),
) : Transfer(name, key, upload, document, near, into) {
    /** Kept from one try to the next: it knows which parts arrived. */
    var sending: StorageUpload? = null

    override val icon
        get() = when (work) {
            null -> super.icon
            Work.Copy, Work.Move -> R.drawable.ic_copy
            else -> R.drawable.ic_delete
        }

    override fun title(context: Context): String = when (work) {
        null -> super.title(context)
        Work.Copy -> context.getString(R.string.storage_copying, name)
        Work.Move -> context.getString(R.string.storage_moving, name)
        else -> context.getString(R.string.storage_deleting, name)
    }
}

/** The object storage of one account, from the tap until the vault locks. */
class Storage(
    account: StorageAccount,
    app: Application,
    scope: CoroutineScope,
    private val keeper: StorageKeeper,
    /** Something is on its way: the app has to stay awake for it. */
    private val onBusy: () -> Unit,
) : TransferQueue(app, scope) {
    sealed interface View {
        data object Buckets : View
        data class Folder(val bucket: String, val prefix: String) : View
        data class About(val bucket: String) : View
        data class Details(val bucket: String, val key: String) : View
        data class Share(val bucket: String, val key: String) : View
        data class DeleteBucket(val bucket: String) : View
    }

    enum class Order { Name, Newest, Largest }

    /** What is loaded of a folder: the storage hands it out in pages. */
    data class Listing(
        val folders: List<String> = emptyList(),
        val objects: List<StorageObject> = emptyList(),
        val next: String? = null,
    ) {
        val size get() = folders.size + objects.size
    }

    data class State(
        val view: View = View.Buckets,
        val busy: Boolean = false,
        val error: String? = null,
        /** `null` until they were read. */
        val buckets: List<StorageBucket>? = null,
        /** What each bucket came to when it was last measured. */
        val usage: Map<String, BucketUsage> = emptyMap(),
        val listing: Listing? = null,
        val search: String = "",
        val facts: BucketFacts? = null,
        val details: ObjectDetails? = null,
    )

    /** What is chosen to be put elsewhere in this storage. */
    data class Chosen(val bucket: String, val keys: List<String>)

    /** A bucket that is being added up, and how many are to follow. */
    data class Measuring(val bucket: String, val objects: Long = 0, val bytes: Long = 0, val waiting: Int = 0)

    var account = account
        private set

    private val shown = MutableStateFlow(State())
    val state: StateFlow<State> = shown.asStateFlow()
    private val adding = MutableStateFlow<Measuring?>(null)
    val measuring: StateFlow<Measuring?> = adding.asStateFlow()
    private val picked = MutableStateFlow<Chosen?>(null)
    val chosen: StateFlow<Chosen?> = picked.asStateFlow()
    val order = MutableStateFlow(Order.Name)

    /** Where Back leads. */
    private val visited = ArrayDeque<View>()
    private var looking: Job? = null
    private var measurement: Job? = null

    @Volatile
    private var opened: ObjectStorage? = null

    private fun engine(): ObjectStorage = opened ?: keeper.open().also { opened = it }

    /** The account was edited. What is under way ends with the old keys. */
    fun changed(account: StorageAccount) {
        if (account == this.account) return
        this.account = account
        opened = null
        visited.clear()
        shown.value = State()
    }

    // Looking around.

    fun show(view: View) {
        if (view == shown.value.view) return refresh()
        visited.addLast(shown.value.view)
        look(view)
    }

    /** `false` when there is nowhere to go back to. */
    fun back(): Boolean {
        val to = visited.removeLastOrNull() ?: return false
        look(to)
        return true
    }

    /** The page is opened: at the buckets, or at the only one. */
    fun enter() {
        val state = shown.value
        if (state.buckets == null && !state.busy) look(state.view)
    }

    fun refresh() = look(shown.value.view, shown.value.search)

    /** Only what begins like [text], in the folder that is open. */
    fun search(text: String) {
        shown.update { it.copy(search = text) }
        look(shown.value.view, text, TYPING_MILLIS)
    }

    private fun look(view: View, search: String = "", after: Long = 0) {
        looking?.cancel()
        // Of another place, nothing stays; of the same one, it stays until
        // there is something newer.
        shown.update {
            if (it.view == view) it.copy(search = search)
            else it.copy(view = view, search = search, listing = null, facts = null, details = null)
        }
        looking = act {
            delay(after)
            read(view, search)
        }
    }

    private suspend fun read(view: View, search: String) {
        val engine = engine()
        when (view) {
            View.Buckets -> {
                val usage = keeper.usage().associateBy { it.bucket }
                shown.update { it.copy(usage = usage) }
                val buckets = engine.buckets()
                shown.update { it.copy(buckets = buckets) }
            }
            is View.Folder -> {
                val page = page(engine, view, search, null)
                shown.update { it.copy(listing = page) }
            }
            is View.About -> {
                val facts = engine.facts(view.bucket)
                shown.update { it.copy(facts = facts) }
            }
            is View.Details -> {
                val details = engine.details(view.bucket, view.key)
                shown.update { it.copy(details = details) }
            }
            is View.Share, is View.DeleteBucket -> Unit
        }
    }

    private suspend fun page(engine: ObjectStorage, view: View.Folder, search: String, page: String?): Listing {
        val found = engine.list(view.bucket, view.prefix + search, true, page)
        // The folder itself, when it was made by hand, is no file in it.
        return Listing(found.folders, found.objects.filter { it.key != view.prefix }, found.next)
    }

    /** The next page of the folder, when the end of the list comes in sight. */
    fun more() {
        val now = shown.value
        val view = now.view as? View.Folder ?: return
        val listing = now.listing ?: return
        val next = listing.next ?: return
        if (now.busy || now.error != null || listing.size >= MOST_SHOWN) return
        looking = act {
            val page = page(engine(), view, now.search, next)
            shown.update {
                if (it.listing !== listing) it
                else it.copy(listing = Listing(listing.folders + page.folders, listing.objects + page.objects, page.next))
            }
        }
    }

    /** Ask the storage for something, and say what went wrong. */
    private fun act(what: suspend () -> Unit): Job {
        shown.update { it.copy(busy = true, error = null) }
        return scope.launch {
            val error = told(what)
            shown.update { it.copy(busy = false, error = error) }
        }
    }

    /** Why [what] failed, or `null`. */
    private suspend fun told(what: suspend () -> Unit): String? = try {
        withContext(Dispatchers.IO) { what() }
        null
    } catch (_: MobileException.Locked) {
        null
    } catch (e: MobileException) {
        e.message.orEmpty()
    } catch (e: InternalException) {
        e.message.orEmpty()
    }

    // Changing something. The list is read again after it, also after a
    // failure: it may have got half way.

    private fun change(what: suspend (ObjectStorage) -> Unit) {
        looking?.cancel()
        val (view, search) = shown.value.run { view to search }
        looking = act {
            val failed = told { what(engine()) }
            val unread = told { read(view, search) }
            (failed ?: unread)?.let { throw MobileException.Connection(it) }
        }
    }

    fun createBucket(name: String) = change { it.createBucket(name.trim()) }

    fun makeFolder(at: View.Folder, name: String) = change { it.makeFolder(at.bucket, at.prefix + name + "/") }

    fun setType(at: View.Details, type: String) = change { it.setType(at.bucket, at.key, type) }

    fun clearUnfinished(bucket: String) = change { it.clearUnfinished(bucket) }

    /** `null` when none can be made; the error is on the screen then. */
    fun link(at: View.Share, seconds: UInt): String? = try {
        engine().link(at.bucket, at.key, seconds)
    } catch (e: MobileException) {
        shown.update { it.copy(error = e.message) }
        null
    }

    // Measuring.

    /** Add up these buckets, one after the other. One that fails does not
     *  keep the others. */
    fun measure(buckets: List<String>) {
        if (measurement?.isActive == true || buckets.isEmpty()) return
        shown.update { it.copy(error = null) }
        measurement = scope.launch {
            var error: String? = null
            try {
                buckets.forEachIndexed { at, bucket ->
                    val waiting = buckets.size - at - 1
                    adding.value = Measuring(bucket, waiting = waiting)
                    error = told {
                        StorageProgress().use { progress ->
                            val watching = scope.launch {
                                while (true) {
                                    delay(PROGRESS_MILLIS)
                                    adding.value = Measuring(bucket, progress.objects().toLong(), progress.bytes().toLong(), waiting)
                                }
                            }
                            try {
                                val usage = engine().measure(bucket, progress)
                                keeper.keep(usage)
                                shown.update { it.copy(usage = it.usage + (bucket to usage)) }
                            } finally {
                                // Before the counter it reads is gone.
                                withContext(NonCancellable) { watching.cancelAndJoin() }
                            }
                        }
                    }?.let { app.getString(R.string.storage_not_measured, bucket, it) } ?: error
                }
            } finally {
                adding.value = null
            }
            if (error != null) shown.update { it.copy(error = error) }
        }
    }

    fun stopMeasuring() {
        measurement?.cancel()
    }

    // What takes longer goes on without its screen, as a transfer.

    /** What the person chose, while the system asks them where to. Here, as
     *  the screen may not outlive that. */
    var wanted: Chosen? = null

    fun choose(what: Chosen?) {
        picked.value = what
    }

    private fun begin(transfer: StorageTransfer) {
        add(transfer)
        onBusy()
    }

    fun upload(at: View.Folder, documents: List<Uri>) {
        scope.launch {
            for (document in documents) {
                val name = withContext(Dispatchers.IO) { nameOf(document) }
                begin(StorageTransfer(at.bucket, at.prefix + name, true, scratch(), document))
            }
        }
    }

    /** Copy the folder [tree], which the person picked, with all that is in it. */
    fun uploadFolder(at: View.Folder, tree: Uri) {
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        scope.launch {
            val name = withContext(Dispatchers.IO) { nameOf(folder) }
            begin(StorageTransfer(at.bucket, "${at.prefix}$name/", true, scratch(), folder, FileKind.DIRECTORY))
        }
    }

    /** One object, to the place the person named. */
    fun download(bucket: String, key: String, to: Uri) = begin(StorageTransfer(bucket, key, false, scratch(), to))

    /** Objects and folders, into the folder [tree]. */
    fun download(what: Chosen, tree: Uri) {
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        for (key in what.keys) {
            val kind = if (key.endsWith('/')) FileKind.DIRECTORY else FileKind.FILE
            begin(StorageTransfer(what.bucket, key, false, scratch(), folder, kind))
        }
    }

    /** Put [what] into the folder [to]: the storage copies by itself. */
    fun put(what: Chosen, to: View.Folder, move: Boolean) {
        picked.value = null
        val taken = shown.value.takeIf { it.view == to }?.listing?.run { folders.map(::leaf) + objects.map { leaf(it.key) } }.orEmpty().toSet()
        for (key in what.keys) {
            val slash = if (key.endsWith('/')) "/" else ""
            val here = what.bucket == to.bucket && above(key) == to.prefix
            // It is there already.
            if (here && move) continue
            // Next to itself, it needs another name.
            val name = if (here) freeName(leaf(key), taken) else leaf(key)
            within(if (move) Work.Move else Work.Copy, ObjectPlace(what.bucket, key), ObjectPlace(to.bucket, to.prefix + name + slash))
        }
    }

    fun rename(bucket: String, key: String, name: String) {
        if (name == leaf(key)) return
        val slash = if (key.endsWith('/')) "/" else ""
        within(Work.Move, ObjectPlace(bucket, key), ObjectPlace(bucket, above(key) + name + slash))
    }

    private fun within(work: Work, from: ObjectPlace, to: ObjectPlace) = begin(
        StorageTransfer(to.bucket, to.key, true, scratch(), name = leaf(from.key), work = work, originals = listOf(from)),
    )

    fun delete(what: Chosen) {
        val name = what.keys.singleOrNull()?.let(::leaf)
            ?: app.resources.getQuantityString(R.plurals.objects, what.keys.size, what.keys.size)
        begin(
            StorageTransfer(
                what.bucket, what.keys.first(), true, scratch(), name = name, work = Work.Delete,
                originals = what.keys.map { ObjectPlace(what.bucket, it) },
            ),
        )
    }

    /** With everything in it. */
    fun deleteBucket(bucket: String) {
        begin(StorageTransfer(bucket, "", true, scratch(), name = bucket, work = Work.DeleteBucket))
        visited.clear()
        look(View.Buckets)
    }

    override suspend fun run(transfer: Transfer, replace: Boolean) {
        transfer as StorageTransfer
        val engine = engine()
        when {
            transfer.work != null -> work(engine, transfer, transfer.work, replace)
            transfer.upload && transfer.into != null -> uploadFolder(engine, transfer, replace)
            transfer.upload -> {
                fetch(transfer.document, transfer.near)
                transfer.size = transfer.near.length()
                val type = typeOf(transfer.document, transfer.name)
                watched(transfer, { Transfer.Status.Running(it, transfer.size) }) {
                    send(engine, transfer, transfer.remote, transfer.near, type, replace, it)
                }
            }
            transfer.into != null -> downloadInto(engine, transfer)
            else -> {
                transfer.size = engine.details(transfer.bucket, transfer.remote).size.toLong()
                watched(transfer, { Transfer.Status.Running(it, transfer.size) }) {
                    engine.download(transfer.bucket, transfer.remote, transfer.near.path, it)
                }
                transfer.begun = true
                write(transfer.near, transfer.document)
            }
        }
    }

    private suspend fun watched(
        transfer: Transfer, status: (Long) -> Transfer.Status, copy: suspend (StorageProgress) -> Unit,
    ) = StorageProgress().use { progress -> telling(transfer, { status(progress.bytes().toLong()) }) { copy(progress) } }

    /** Upload [file] as [key]. After a failure the same call goes on with
     *  the parts that are missing. */
    private suspend fun send(
        engine: ObjectStorage, transfer: StorageTransfer, key: String, file: File, type: String, replace: Boolean,
        progress: StorageProgress,
    ) {
        val sending = transfer.sending ?: engine.upload(transfer.bucket, key, file.path, type).also { transfer.sending = it }
        sending.run(replace, progress)
        transfer.sending = null
    }

    private suspend fun work(engine: ObjectStorage, transfer: StorageTransfer, work: Work, replace: Boolean) =
        StorageProgress().use { progress ->
            if (replace) transfer.begun = true
            telling(transfer, { Transfer.Status.Working(progress.objects().toLong()) }) {
                when (work) {
                    Work.Copy, Work.Move -> {
                        val from = transfer.originals.single()
                        val to = ObjectPlace(transfer.bucket, transfer.remote)
                        // Broken off, it has begun to fill its target.
                        if (!transfer.begun && engine.exists(to.bucket, to.key)) throw MobileException.FileExists(transfer.name)
                        transfer.begun = true
                        engine.copy(from, to, work == Work.Move, true, progress)
                    }
                    Work.Delete -> engine.delete(transfer.bucket, transfer.originals.map { it.key }, progress)
                    Work.DeleteBucket -> {
                        engine.deleteBucket(transfer.bucket, true, progress)
                        told { keeper.forget(transfer.bucket) }
                    }
                }
            }
        }

    private class Found(val document: Uri, val key: String, val size: Long, val type: String)

    /** Every file under the picked folder [document]. A folder is only a part
     *  of the names in it: one with nothing in it has none. */
    private fun walk(document: Uri, key: String, found: MutableList<Found>, depth: Int = 0) {
        if (depth > MOST_FOLDERS_DEEP) throw IOException(app.getString(R.string.storage_too_deep))
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(document, DocumentsContract.getDocumentId(document))
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
        )
        val inside = ArrayList<Pair<Uri, String>>()
        asked(R.string.file_not_read) { app.contentResolver.query(children, columns, null, null, null) }.use {
            while (asked { it.moveToNext() }) {
                val name = it.getString(1).orEmpty().substringAfterLast('/')
                if (name.isEmpty() || name == "." || name == "..") continue
                val one = DocumentsContract.buildDocumentUriUsingTree(document, it.getString(0))
                val type = it.getString(2).orEmpty()
                if (type == DocumentsContract.Document.MIME_TYPE_DIR) {
                    inside += one to "$key$name/"
                } else {
                    found += Found(one, key + name, if (it.isNull(3)) 0 else it.getLong(3), typeOf(type, name))
                }
                if (found.size + inside.size > MOST_FILES) throw IOException(app.getString(R.string.too_many_files, MOST_FILES))
            }
        }
        for ((folder, name) in inside) walk(folder, name, found, depth + 1)
    }

    private suspend fun uploadFolder(engine: ObjectStorage, transfer: StorageTransfer, replace: Boolean) {
        transfer.status.value = Transfer.Status.Counting
        val found = ArrayList<Found>()
        walk(transfer.document, transfer.remote, found)
        if (found.isEmpty()) throw IOException(app.getString(R.string.storage_nothing_in_folder))
        if (replace) transfer.begun = true
        if (!transfer.begun && engine.exists(transfer.bucket, transfer.remote)) throw MobileException.FileExists(transfer.name)
        transfer.begun = true
        val total = found.sumOf { it.size }
        var bytes = found.filter { it.key in transfer.finished }.sumOf { it.size }
        for (file in found) {
            if (file.key in transfer.finished) continue
            val near = nearFor(transfer, file.key)
            fetch(file.document, near)
            val done = transfer.finished.size
            watched(transfer, { Transfer.Status.Running(bytes + it, total, done, found.size) }) {
                send(engine, transfer, file.key, near, file.type, true, it)
            }
            forget(near)
            transfer.finished += file.key
            bytes += file.size
        }
    }

    /** Copy an object, or everything under a prefix, into the picked folder.
     *  A name that is there already gets a number, by the system. */
    private suspend fun downloadInto(engine: ObjectStorage, transfer: StorageTransfer) {
        transfer.status.value = Transfer.Status.Counting
        val all = ArrayList<StorageObject>()
        if (transfer.into == FileKind.DIRECTORY) {
            var page: String? = null
            do {
                val found = engine.list(transfer.bucket, transfer.remote, false, page)
                all += found.objects
                page = found.next
                if (all.size > MOST_FILES) throw IOException(app.getString(R.string.too_many_files, MOST_FILES))
            } while (page != null)
        } else {
            val size = engine.details(transfer.bucket, transfer.remote).size
            all += StorageObject(transfer.remote, size, null, "")
        }
        val total = all.sumOf { it.size.toLong() }
        // One with a slash at the end stands for a folder.
        val count = all.count { !it.key.endsWith('/') }
        var bytes = all.filter { it.key in transfer.finished }.sumOf { it.size.toLong() }
        for (one in all) {
            if (one.key in transfer.finished) continue
            val folder = folderFor(transfer, one.key)
            if (!one.key.endsWith('/')) {
                val done = transfer.finished.count { !it.endsWith('/') }
                val near = nearFor(transfer, one.key)
                watched(transfer, { Transfer.Status.Running(bytes + it, total, done, count) }) {
                    engine.download(transfer.bucket, one.key, near.path, it)
                }
                // Only now, so nothing half written is left there.
                val document = make(folder, "application/octet-stream", safeFileName(leaf(one.key)))
                try {
                    write(near, document)
                } catch (e: IOException) {
                    remove(document)
                    throw e
                }
                forget(near)
            }
            transfer.finished += one.key
            bytes += one.size.toLong()
        }
    }

    /** The folder on this phone for what [key] is in, made when it is the
     *  first there. No name in a key leads out of the picked one. */
    private fun folderFor(transfer: StorageTransfer, key: String): Uri {
        if (transfer.into != FileKind.DIRECTORY) return transfer.document
        val top = transfer.remote.removeSuffix("/")
        // The top one keeps its name; what it was in is left out.
        var folder = transfer.folders.getOrPut("") {
            make(transfer.document, DocumentsContract.Document.MIME_TYPE_DIR, safeFileName(leaf(top)))
        }
        var way = ""
        for (part in key.removePrefix(transfer.remote).split('/').dropLast(1)) {
            way += "$part/"
            val above = folder
            folder = transfer.folders.getOrPut(way) { make(above, DocumentsContract.Document.MIME_TYPE_DIR, safeFileName(part)) }
        }
        return folder
    }

    private fun typeOf(document: Uri, name: String) = typeOf(
        try {
            app.contentResolver.getType(document)
        } catch (_: RuntimeException) {
            null
        }.orEmpty(),
        name,
    )

    /** What a browser is told an upload is. */
    private fun typeOf(said: String, name: String): String {
        // It goes into a header, and another app says it.
        val fits = said.length in 3..200 && '/' in said && '*' !in said && said.all { it in ' '..'~' }
        if (fits && said != "application/octet-stream") return said
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
    }

    override suspend fun arrived(transfer: Transfer) {
        transfer as StorageTransfer
        if (!transfer.upload) return
        val changed = transfer.originals + ObjectPlace(transfer.bucket, transfer.remote)
        val now = shown.value.view
        // Someone on the way to another place is not called back.
        looking?.join()
        val view = shown.value.view
        if (view != now) return
        if (view == View.Buckets && transfer.work == Work.DeleteBucket) refresh()
        if (view is View.Folder && changed.any { it.bucket == view.bucket && above(it.key) == view.prefix }) refresh()
        if (view is View.Details && transfer.work != Work.Copy && transfer.originals.any { it.bucket == view.bucket && it.key == view.key }) {
            // The object is not there any more.
            back()
        }
    }

    /** No part of an upload that was given up stays in the storage. */
    override suspend fun discard(transfer: Transfer) {
        val sending = (transfer as StorageTransfer).sending ?: return
        told { sending.abort() }
    }

    /** The vault is locked: nothing of it stays here but what is still on its
     *  way. `true` when that is something. */
    fun locked(): Boolean {
        looking?.cancel()
        stopMeasuring()
        visited.clear()
        shown.value = State()
        picked.value = null
        wanted = null
        // They would wait for keys that nobody has any more.
        unfinished().forEach(::drop)
        clearDone()
        if (transfers.value.isNotEmpty()) return true
        // It holds the keys. What still runs with it keeps it until its end.
        opened?.close()
        opened = null
        return false
    }

    /** The account is gone, or everything is to end. */
    fun close() {
        looking?.cancel()
        stopMeasuring()
        dropAll()
    }

    companion object {
        /** Of one folder. More than anyone scrolls through; a search finds the rest. */
        const val MOST_SHOWN = 20_000
        private const val MOST_FILES = 100_000
        private const val MOST_FOLDERS_DEEP = 100
        private const val TYPING_MILLIS = 350L
        private const val PROGRESS_MILLIS = 300L
    }
}
