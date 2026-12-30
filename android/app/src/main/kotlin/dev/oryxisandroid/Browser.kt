package dev.oryxisandroid

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.FileBrowser
import uniffi.oryxis_mobile.FileKind
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.MobileException
import uniffi.oryxis_mobile.Progress
import uniffi.oryxis_mobile.RemoteFile
import java.io.File
import java.io.IOException

fun join(directory: String, name: String) = directory.trimEnd('/') + "/" + name

fun parent(path: String) = path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }

/** Files chosen on one host, to paste on any. */
class Copied(val browser: Browser, val path: String, val files: List<RemoteFile>)

/** The files of one host, from the tap until they are closed. */
class Browser(
    val host: Host,
    app: Application,
    scope: CoroutineScope,
    private val connect: suspend () -> FileBrowser,
) : TransferQueue(app, scope) {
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
        scope.launch { release(old) }
    }

    /** Not `close()`: a call that is still under way would then fail with an
     *  exception of its own kind. Collecting the object frees it. */
    private suspend fun release(old: FileBrowser) = withContext(Dispatchers.IO) { old.disconnect() }

    fun close() {
        dial?.cancel()
        state.value = Tab.Status.Ended(null)
        val dropping = dropAll()
        // Taken now: by the time they are done, there may be a new one.
        val old = files
        files = null
        scope.launch {
            // They tidy up on the server first.
            dropping.joinAll()
            old?.let { release(it) }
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

    fun makeDirectory(path: String, name: String) = change(path) { engine -> engine.makeDirectory(join(path, name), null) }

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

    /** Copy what was chosen on this or another host into [path]. The two
     *  servers need not reach each other: it goes through this phone. */
    fun paste(path: String, copied: Copied) {
        val taken = shown.value.takeIf { it.path == path }?.files.orEmpty().map { it.name }.toSet()
        for (file in copied.files) {
            // Next to itself, it needs another name.
            val name = if (copied.browser === this && copied.path == path) freeName(file.name, taken) else file.name
            val from = Copied(copied.browser, copied.path, listOf(file))
            val transfer = Transfer(name, join(path, name), true, Uri.EMPTY, scratch(), file.kind, from)
            add(transfer.apply { size = file.size.toLong() })
        }
    }

    override suspend fun run(transfer: Transfer, replace: Boolean) = when {
        transfer.source != null -> copyAcross(transfer, transfer.source, replace)
        transfer.into != null -> copyInto(transfer)
        else -> copy(transfer, replace)
    }

    override suspend fun arrived(transfer: Transfer) {
        if (!transfer.upload) return
        // Someone on the way to another folder is not called back.
        looking?.join()
        if (parent(transfer.remote) == parent(join(shown.value.path, "x"))) refresh()
    }

    override suspend fun discard(transfer: Transfer) {
        val engine = files ?: return
        if (engine.isAlive()) engine.discardUpload(transfer.writing ?: transfer.remote)
    }

    /** Run [copy], and tell how far it is while it runs. */
    private suspend fun watched(
        transfer: Transfer,
        status: (Long) -> Transfer.Status,
        copy: suspend (Progress) -> Unit,
    ) = Progress().use { progress -> telling(transfer, { status(progress.bytes().toLong()) }) { copy(progress) } }

    private suspend fun copy(transfer: Transfer, replace: Boolean) {
        val engine = files ?: throw MobileException.Connection(app.getString(R.string.connection_lost))
        val near = transfer.near
        if (transfer.upload) fetch(transfer.document, near)
        if (transfer.upload) transfer.size = near.length()
        watched(transfer, { Transfer.Status.Running(it, transfer.size) }) { progress ->
            if (transfer.upload) {
                engine.upload(near.path, transfer.remote, replace, null, progress)
            } else {
                engine.download(transfer.remote, near.path, progress)
            }
        }
        if (!transfer.upload) {
            transfer.begun = true
            write(near, transfer.document)
        }
    }

    private class Found(val path: String, val directory: Boolean, val size: Long, val mode: UInt? = null)

    /** Everything under [path], a directory before what is in it. */
    private suspend fun walk(
        engine: FileBrowser,
        path: String,
        kind: FileKind,
        size: Long,
        found: MutableList<Found>,
        skipped: MutableList<String>,
        mode: UInt? = null,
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
        if (found.size >= MOST_FILES) throw MobileException.Invalid(app.getString(R.string.too_many_files, MOST_FILES))
        if (path.length > LONGEST_PATH) {
            skipped += path.takeLast(LONGEST_PATH)
            return
        }
        when (real) {
            // A link's own mode says nothing about the file.
            FileKind.FILE -> found += Found(path, false, size, mode.takeIf { kind == FileKind.FILE })
            FileKind.DIRECTORY -> {
                found += Found(path, true, 0, mode.takeIf { kind == FileKind.DIRECTORY })
                val files = try {
                    engine.list(path)
                } catch (e: MobileException) {
                    if (!engine.isAlive()) throw e
                    skipped += path
                    return
                }
                for (file in files) {
                    walk(engine, join(path, file.name), file.kind, file.size.toLong(), found, skipped, file.mode)
                }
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
            val near = nearFor(transfer, file.path)
            try {
                watched(transfer, { Transfer.Status.Running(bytes + it, total, done, count) }) { progress ->
                    engine.download(file.path, near.path, progress)
                }
            } catch (e: MobileException) {
                if (!engine.isAlive()) throw e
                forget(near)
                transfer.skipped += file.path
                continue
            }
            // Only now, so nothing half written is left there.
            val document = make(above, "application/octet-stream", name)
            try {
                write(near, document)
            } catch (e: IOException) {
                remove(document)
                throw e
            }
            near.delete()
            transfer.finished += file.path
            bytes += file.size
        }
        tellSkipped(transfer)
    }

    private fun tellSkipped(transfer: Transfer) {
        val left = transfer.skipped.size
        if (left > 0) {
            throw IOException(app.resources.getQuantityString(R.plurals.not_read, left, left, transfer.skipped.first()))
        }
    }

    /** Copy a file or a folder of [source] to this host. A folder that is to
     *  be replaced keeps what the other one does not have. */
    private suspend fun copyAcross(transfer: Transfer, source: Copied, replace: Boolean) {
        val host = source.browser.host.label
        val from = source.browser.files ?: throw MobileException.Connection(app.getString(R.string.source_closed, host))
        val to = files ?: throw MobileException.Connection(app.getString(R.string.connection_lost))
        transfer.status.value = Transfer.Status.Counting
        val top = source.files.single()
        val start = join(source.path, top.name)
        val found = ArrayList<Found>()
        val kind = if (top.kind == FileKind.LINK) from.kind(start) else top.kind
        transfer.skipped.clear()
        walk(from, start, kind, transfer.size, found, transfer.skipped, top.mode)
        if (source.browser === this) {
            // Copied into itself, a folder does not hold its own copy.
            found.removeAll { it.path == transfer.remote || it.path.startsWith(transfer.remote + "/") }
        }
        if (replace) transfer.begun = true
        if (!transfer.begun && to.exists(transfer.remote)) throw MobileException.FileExists(transfer.remote)
        val total = found.sumOf { it.size }
        val count = found.count { !it.directory }
        var bytes = found.filter { it.path in transfer.finished }.sumOf { it.size }
        for (file in found) {
            if (file.path in transfer.finished) continue
            // On a Windows server it would lead to another folder.
            if ('\\' in file.path.removePrefix(source.path)) {
                transfer.skipped += file.path
                continue
            }
            val target = transfer.remote + file.path.removePrefix(start)
            if (file.directory) {
                try {
                    to.makeDirectory(target, file.mode)
                } catch (e: MobileException) {
                    if (!to.isAlive() || to.kind(target) != FileKind.DIRECTORY) throw e
                    if (!transfer.begun) throw MobileException.FileExists(target)
                }
                transfer.begun = true
                transfer.finished += file.path
                continue
            }
            // Each byte travels twice.
            val done = found.count { !it.directory && it.path in transfer.finished }
            val said = { half: Long -> Transfer.Status.Running(bytes + half / 2, total, done, count) }
            val near = nearFor(transfer, file.path)
            try {
                watched(transfer, said) { from.download(file.path, near.path, it) }
            } catch (e: MobileException) {
                if (!from.isAlive()) throw e
                forget(near)
                transfer.skipped += file.path
                continue
            }
            transfer.writing = target
            // A script stays executable, a private key private.
            watched(transfer, { said(file.size + it) }) {
                to.upload(near.path, target, transfer.begun, file.mode, it)
            }
            transfer.writing = null
            transfer.begun = true
            near.delete()
            transfer.finished += file.path
            bytes += file.size
        }
        tellSkipped(transfer)
    }

    companion object {
        private const val LOOK_MILLIS = 5_000L
        /** In one folder's copy. A server can make up folders without end. */
        private const val MOST_FILES = 100_000

        /** As Linux has it: a server that goes on and on would fill the memory. */
        private const val LONGEST_PATH = 4096

        fun transferFolder(app: Application) = TransferQueue.folder(app)
    }
}

/** "notes (1).txt", or the next number that is free. */
internal fun freeName(name: String, taken: Set<String>): String {
    // A dot at the start hides a file, and ends no name.
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    return generateSequence(1) { it + 1 }.map { "${name.take(dot)} ($it)${name.drop(dot)}" }.first { it !in taken }
}
