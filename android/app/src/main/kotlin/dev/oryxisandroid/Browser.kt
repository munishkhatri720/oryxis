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
class Transfer(val name: String, val remote: String, val upload: Boolean, val document: Uri, val near: File) {
    sealed interface Status {
        data object Waiting : Status
        data class Running(val bytes: Long, val total: Long) : Status
        data object Done : Status
        data class Failed(val error: String) : Status

        /** There is a file of that name: the person decides. */
        data object Exists : Status
    }

    val status = MutableStateFlow<Status>(Status.Waiting)
    var size = 0L
    lateinit var job: Job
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

    private fun change(what: suspend (FileBrowser, String) -> Unit) = act { engine ->
        val path = shown.value.path
        try {
            what(engine, path)
        } finally {
            // Also after a failure: a deletion may have got half way.
            val files = engine.list(path)
            shown.update { if (it.path == path) it.copy(files = files) else it }
        }
    }

    fun makeDirectory(name: String) = change { engine, path -> engine.makeDirectory(join(path, name)) }

    fun rename(file: RemoteFile, name: String) =
        change { engine, path -> engine.rename(join(path, file.name), join(path, name)) }

    fun delete(file: RemoteFile) = change { engine, path -> engine.delete(join(path, file.name), file.kind) }

    fun setMode(file: RemoteFile, mode: UInt) = change { engine, path -> engine.setMode(join(path, file.name), mode) }

    // Copying.

    fun download(file: RemoteFile, to: Uri) =
        add(Transfer(file.name, join(shown.value.path, file.name), false, to, scratch()).apply { size = file.size.toLong() })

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
                    awake { withContext(Dispatchers.IO) { copy(transfer, replace) } }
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
        Progress().use { progress ->
            val watching = launch {
                while (true) {
                    transfer.status.value = Transfer.Status.Running(progress.bytes().toLong(), transfer.size)
                    delay(PROGRESS_MILLIS)
                }
            }
            try {
                if (transfer.upload) {
                    engine.upload(near.path, transfer.remote, replace, progress)
                } else {
                    engine.download(transfer.remote, near.path, progress)
                }
            } finally {
                withContext(NonCancellable) { watching.cancelAndJoin() }
            }
        }
        if (!transfer.upload) {
            app.contentResolver.openOutputStream(transfer.document, "w")?.use { to ->
                near.inputStream().use { it.copyTo(to) }
            } ?: throw IOException(app.getString(R.string.file_not_written))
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
                } else {
                    // The picker made the file; without its bytes it is junk.
                    try {
                        DocumentsContract.deleteDocument(app.contentResolver, transfer.document)
                    } catch (_: Exception) {
                        // Not every place can delete, and it is empty.
                    }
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
