package dev.oryxisandroid

import android.app.Application
import android.net.Uri
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.FileBrowser
import uniffi.oryxis_mobile.FileKind
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.MobileException
import uniffi.oryxis_mobile.Progress
import uniffi.oryxis_mobile.RemoteFile
import java.io.File
import java.io.IOException
import java.util.UUID

fun join(directory: String, name: String) = directory.trimEnd('/') + "/" + name

fun parent(path: String) = path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }

/** One file on its way. The bytes stop over in the app's private storage:
 *  a picked document is a stream, and the engine needs a file to resume. */
class Transfer(
    val name: String,
    val remote: String,
    val upload: Boolean,
    /** The document itself; for a folder's transfer, the folder it goes into. */
    val document: Uri,
    val near: File,
    /** Set when [document] is a folder: what to put there, a file or a folder. */
    val into: FileKind? = null,
) {
    sealed interface Status {
        data object Waiting : Status
        data object Counting : Status
        /** [files] of [count] are done, when it is a folder. */
        data class Running(val bytes: Long, val total: Long, val files: Int = 0, val count: Int = 0) : Status
        data object Done : Status
        data class Failed(val error: String) : Status

        /** There is a file of that name: the person decides. */
        data object Exists : Status
    }

    val status = MutableStateFlow<Status>(Status.Waiting)
    var size = 0L
    lateinit var job: Job

    /** What could not be read, and was left out. */
    val skipped = ArrayList<String>()

    /** What a folder's transfer finished, so a retry goes on from there. */
    val finished = HashSet<String>()
    val folders = HashMap<String, Uri>()
}

/** The files of one host, from the tap until they are closed. */
class Browser(
    val host: Host,
    private val app: Application,
    private val scope: CoroutineScope,
    private val connect: suspend () -> FileBrowser,
) {
    data class Directory(
        val path: String = "",
        val files: List<RemoteFile> = emptyList(),
        val busy: Boolean = false,
        val error: String? = null,
    )

    private val state = MutableStateFlow<Tab.Status>(Tab.Status.Connecting)
    val status: StateFlow<Tab.Status> = state.asStateFlow()
    private val shown = MutableStateFlow(Directory())
    val directory: StateFlow<Directory> = shown.asStateFlow()
    private val copies = MutableStateFlow(emptyList<Transfer>())
    val transfers: StateFlow<List<Transfer>> = copies.asStateFlow()

    @Volatile
    private var files: FileBrowser? = null

    /** Where Back leads. */
    private val visited = ArrayDeque<String>()
    private var dial: Job? = null
    private var looking: Job? = null

    init {
        reconnect()
    }

    /** Also goes back to the directory that was open. */
    fun reconnect() {
        state.value = Tab.Status.Connecting
        dial = scope.launch {
            try {
                val opened = withContext(Dispatchers.IO) { connect().also { files = it } }
                state.value = Tab.Status.Open
                look { shown.value.path.ifEmpty { opened.home() } }
                while (opened.isAlive()) delay(LOOK_MILLIS)
                ended(app.getString(R.string.connection_lost))
            } catch (e: MobileException) {
                ended(e.message)
            }
        }
    }

    private fun ended(error: String?) {
        if (state.value is Tab.Status.Ended) return
        state.value = Tab.Status.Ended(error)
        release()
    }

    private fun release() {
        val old = files ?: return
        files = null
        scope.launch {
            withContext(Dispatchers.IO) { old.disconnect() }
            old.close()
        }
    }

    fun close() {
        dial?.cancel()
        state.value = Tab.Status.Ended(null)
        val dropping = copies.value.map(::drop)
        scope.launch {
            // They tidy up on the server first.
            dropping.joinAll()
            release()
        }
    }

    // Looking around.

    fun open(path: String) {
        val from = shown.value.path
        look {
            if (it.kind(path) != FileKind.DIRECTORY) throw MobileException.Invalid(app.getString(R.string.not_a_folder))
            path
        }.invokeOnCompletion { if (shown.value.path != from) visited.addLast(from) }
    }

    /** `false` when there is nowhere to go back to. */
    fun back(): Boolean {
        val to = visited.removeLastOrNull() ?: return false
        look { to }
        return true
    }

    fun refresh() = look { shown.value.path }

    /** Show the directory [where] says. */
    private fun look(where: suspend (FileBrowser) -> String): Job {
        looking?.cancel()
        return act { engine ->
            val path = where(engine)
            val files = engine.list(path)
            shown.update { it.copy(path = path, files = files) }
        }.also { looking = it }
    }

    private fun act(what: suspend (FileBrowser) -> Unit): Job {
        shown.update { it.copy(busy = true, error = null) }
        return scope.launch {
            val error = try {
                withContext(Dispatchers.IO) { what(files ?: return@withContext) }
                null
            } catch (e: MobileException) {
                e.message
            }
            shown.update { it.copy(busy = false, error = error) }
        }
    }

    /** Change something in [path]: the directory that was shown when the
     *  person decided it, which need not be the one shown by now. */
    private fun change(path: String, what: suspend (FileBrowser) -> Unit) = act { engine ->
        try {
            what(engine)
        } finally {
            // Also after a failure: a deletion may have got half way.
            val files = engine.list(path)
            shown.update { if (it.path == path) it.copy(files = files) else it }
        }
    }

    fun makeDirectory(path: String, name: String) = change(path) { engine -> engine.makeDirectory(join(path, name)) }

    fun rename(path: String, file: RemoteFile, name: String) =
        change(path) { engine -> engine.rename(join(path, file.name), join(path, name)) }

    /** One that cannot be deleted does not keep the others. */
    fun delete(path: String, files: List<RemoteFile>) = change(path) { engine ->
        var refused = 0
        var first: MobileException? = null
        for (file in files) {
            try {
                engine.delete(join(path, file.name), file.kind)
            } catch (e: MobileException) {
                if (files.size == 1 || !engine.isAlive()) throw e
                refused++
                first = first ?: e
            }
        }
        first?.let {
            val text = app.resources.getQuantityString(R.plurals.not_deleted, refused, refused, it.message)
            throw MobileException.Invalid(text)
        }
    }

    fun setMode(path: String, file: RemoteFile, mode: UInt) =
        change(path) { engine -> engine.setMode(join(path, file.name), mode) }

    // Copying.

    /** What the person chose, and in which directory, while the system asks
     *  them where to. Here, as the screen may not outlive that. */
    var wanted: Pair<String, List<RemoteFile>>? = null

    fun download(path: String, file: RemoteFile, to: Uri) =
        add(Transfer(file.name, join(path, file.name), false, to, scratch()).apply { size = file.size.toLong() })

    /** Copy files and folders into the folder [tree], which the person picked. */
    fun download(path: String, files: List<RemoteFile>, tree: Uri) {
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        for (file in files) {
            val transfer = Transfer(file.name, join(path, file.name), false, folder, scratch(), file.kind)
            add(transfer.apply { size = file.size.toLong() })
        }
    }

    fun upload(documents: List<Uri>) {
        val directory = shown.value.path
        scope.launch {
            for (document in documents) {
                val name = withContext(Dispatchers.IO) { nameOf(document) }
                add(Transfer(name, join(directory, name), true, document, scratch()))
            }
        }
    }

    private fun scratch() = transferFolder(app).apply { mkdirs() }.resolve(UUID.randomUUID().toString())

    private fun nameOf(document: Uri): String {
        val name = try {
            app.contentResolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: SecurityException) {
            null
        }
        // Another app chose it: it names a file here, not a way elsewhere.
        return (name ?: document.lastPathSegment.orEmpty()).substringAfterLast('/')
            .takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "file"
    }

    private fun add(transfer: Transfer) {
        copies.update { it + transfer }
        start(transfer, replace = false)
    }

    /** One at a time, in the order they were asked for. */
    private val turn = Mutex()

    fun start(transfer: Transfer, replace: Boolean) {
        transfer.status.value = Transfer.Status.Waiting
        transfer.job = scope.launch {
            turn.withLock {
                transfer.status.value = try {
                    awake {
                        withContext(Dispatchers.IO) {
                            if (transfer.into == null) copy(transfer, replace) else copyInto(transfer)
                        }
                    }
                    transfer.near.delete()
                    Transfer.Status.Done
                } catch (_: MobileException.FileExists) {
                    Transfer.Status.Exists
                } catch (e: MobileException) {
                    Transfer.Status.Failed(e.message.orEmpty())
                } catch (e: IOException) {
                    Transfer.Status.Failed(e.message ?: app.getString(R.string.file_not_read))
                } catch (e: SecurityException) {
                    Transfer.Status.Failed(e.message ?: app.getString(R.string.file_not_read))
                }
            }
            if (transfer.upload && transfer.status.value == Transfer.Status.Done &&
                parent(transfer.remote) == parent(join(shown.value.path, "x"))
            ) {
                refresh()
            }
        }
    }

    private suspend fun copy(transfer: Transfer, replace: Boolean) = coroutineScope {
        val engine = files ?: throw MobileException.Connection(app.getString(R.string.connection_lost))
        val near = transfer.near
        if (transfer.upload && !near.exists()) {
            val part = File(near.path + ".in")
            app.contentResolver.openInputStream(transfer.document)?.use { from ->
                part.outputStream().use { from.copyTo(it) }
            } ?: throw IOException(app.getString(R.string.file_not_read))
            if (!part.renameTo(near)) throw IOException(app.getString(R.string.file_not_read))
        }
        if (transfer.upload) transfer.size = near.length()
        watched(transfer, { Transfer.Status.Running(it, transfer.size) }) { progress ->
            if (transfer.upload) {
                engine.upload(near.path, transfer.remote, replace, progress)
            } else {
                engine.download(transfer.remote, near.path, progress)
            }
        }
        if (!transfer.upload) write(near, transfer.document)
    }

    private fun write(from: File, to: Uri) {
        val out = asked { app.contentResolver.openOutputStream(to, "w") }
        out.use { from.inputStream().use { it.copyTo(out) } }
    }

    /** Run [copy], and tell how far it is while it runs. */
    private suspend fun watched(
        transfer: Transfer,
        status: (Long) -> Transfer.Status,
        copy: suspend (Progress) -> Unit,
    ) = coroutineScope {
        Progress().use { progress ->
            val watching = launch {
                while (true) {
                    transfer.status.value = status(progress.bytes().toLong())
                    delay(PROGRESS_MILLIS)
                }
            }
            try {
                copy(progress)
            } finally {
                withContext(NonCancellable) { watching.cancelAndJoin() }
            }
        }
    }

    private class Found(val path: String, val directory: Boolean, val size: Long)

    /** Everything under [path], a directory before what is in it. */
    private suspend fun walk(
        engine: FileBrowser,
        path: String,
        kind: FileKind,
        size: Long,
        found: MutableList<Found>,
        skipped: MutableList<String>,
    ) {
        // A link leads to a file, or is left out: one to a folder may go
        // round in circles, and one to nothing has nothing to copy.
        val real = if (kind == FileKind.LINK) {
            try {
                engine.kind(path).takeIf { it != FileKind.DIRECTORY }
            } catch (e: MobileException) {
                if (engine.isAlive()) null else throw e
            }
        } else {
            kind
        }
        when (real) {
            FileKind.FILE -> found += Found(path, false, size)
            FileKind.DIRECTORY -> {
                found += Found(path, true, 0)
                val files = try {
                    engine.list(path)
                } catch (e: MobileException) {
                    if (!engine.isAlive()) throw e
                    skipped += path
                    return
                }
                for (file in files) walk(engine, join(path, file.name), file.kind, file.size.toLong(), found, skipped)
            }
            FileKind.OTHER -> skipped += path
            else -> Unit
        }
    }

    /** Copy a file or a folder into the picked folder. A name that is there
     *  already gets a number, by the system. What cannot be read is left out,
     *  and told of at the end. */
    private suspend fun copyInto(transfer: Transfer) {
        val engine = files ?: throw MobileException.Connection(app.getString(R.string.connection_lost))
        transfer.status.value = Transfer.Status.Counting
        val found = ArrayList<Found>()
        // What the person picked is followed, also as a link to a folder.
        val kind = if (transfer.into == FileKind.LINK) engine.kind(transfer.remote) else transfer.into!!
        transfer.skipped.clear()
        walk(engine, transfer.remote, kind, transfer.size, found, transfer.skipped)
        val total = found.sumOf { it.size }
        val count = found.count { !it.directory }
        var bytes = found.filter { it.path in transfer.finished }.sumOf { it.size }
        for (file in found) {
            val above = transfer.folders[parent(file.path)] ?: transfer.document
            val name = file.path.substringAfterLast('/')
            if (file.directory) {
                if (file.path !in transfer.folders) {
                    transfer.folders[file.path] = make(above, DocumentsContract.Document.MIME_TYPE_DIR, name)
                }
                continue
            }
            if (file.path in transfer.finished) continue
            val done = transfer.finished.size
            try {
                watched(transfer, { Transfer.Status.Running(bytes + it, total, done, count) }) { progress ->
                    engine.download(file.path, transfer.near.path, progress)
                }
            } catch (e: MobileException) {
                if (!engine.isAlive()) throw e
                transfer.skipped += file.path
                continue
            }
            // Only now, so nothing half written is left there.
            val document = make(above, "application/octet-stream", name)
            try {
                write(transfer.near, document)
            } catch (e: IOException) {
                remove(document)
                throw e
            }
            transfer.near.delete()
            transfer.finished += file.path
            bytes += file.size
        }
        val left = transfer.skipped.size
        if (left > 0) {
            throw IOException(app.resources.getQuantityString(R.plurals.not_read, left, left, transfer.skipped.first()))
        }
    }

    private fun make(folder: Uri, type: String, name: String): Uri =
        asked { DocumentsContract.createDocument(app.contentResolver, folder, type, name) }

    /** Ask another app for something. It may be full, gone or unable, and
     *  answers with whatever exception it likes. */
    private fun <T> asked(what: () -> T?): T = try {
        what()
    } catch (e: RuntimeException) {
        throw IOException(e.message, e)
    } ?: throw IOException(app.getString(R.string.file_not_written))

    private fun remove(document: Uri) {
        try {
            DocumentsContract.deleteDocument(app.contentResolver, document)
        } catch (_: Exception) {
            // Not every place can delete.
        }
    }

    /** Take a transfer off the list, stopping it when it is not done. */
    fun drop(transfer: Transfer): Job {
        copies.update { it - transfer }
        val engine = files
        return scope.launch {
            if (transfer.status.value == Transfer.Status.Done) return@launch
            transfer.job.cancelAndJoin()
            withContext(Dispatchers.IO) {
                transfer.near.parentFile?.listFiles { file -> file.name.startsWith(transfer.near.name) }
                    ?.forEach { it.delete() }
                if (transfer.upload) {
                    engine?.let { if (it.isAlive()) it.discardUpload(transfer.remote) }
                } else if (transfer.into == null) {
                    // The picker made the file; without its bytes it is junk.
                    remove(transfer.document)
                }
            }
        }
    }

    fun clearDone() = copies.update { all -> all.filter { it.status.value != Transfer.Status.Done } }

    /** The processor stays on, with the screen off too, until [block] ends. */
    private suspend fun awake(block: suspend () -> Unit) {
        val lock = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "oryxis:transfer")
        lock.acquire(LONGEST_MILLIS)
        try {
            block()
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    companion object {
        private const val LOOK_MILLIS = 5_000L
        private const val PROGRESS_MILLIS = 300L
        private const val LONGEST_MILLIS = 6 * 60 * 60 * 1000L

        fun transferFolder(app: Application) = File(app.cacheDir, "transfers")
    }
}
