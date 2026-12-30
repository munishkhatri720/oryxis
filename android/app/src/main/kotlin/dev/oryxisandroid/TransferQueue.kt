package dev.oryxisandroid

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.annotation.DrawableRes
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.FileKind
import uniffi.oryxis_mobile.InternalException
import uniffi.oryxis_mobile.MobileException
import java.io.File
import java.io.IOException
import java.util.UUID

/** One file on its way. The bytes stop over in the app's private storage:
 *  a picked document is a stream, and the engine needs a file to resume. */
open class Transfer(
    val name: String,
    val remote: String,
    val upload: Boolean,
    /** The document itself; for a folder's transfer, the folder it goes into. */
    val document: Uri,
    val near: File,
    /** Set when [document] is a folder: what to put there, a file or a folder. */
    val into: FileKind? = null,
    /** Set when it comes from a host too, on its way through this phone. */
    val source: Copied? = null,
) {
    /** What its line says, in the list and with its picture. */
    @get:DrawableRes
    open val icon: Int
        get() = when {
            source != null -> R.drawable.ic_copy
            upload -> R.drawable.ic_upload
            else -> R.drawable.ic_download
        }

    open fun title(context: Context): String = when {
        source != null -> context.getString(R.string.copying, name, source.browser.host.label)
        else -> context.getString(if (upload) R.string.uploading else R.string.downloading, name)
    }

    sealed interface Status {
        data object Waiting : Status
        data object Counting : Status
        /** [files] of [count] are done, when it is a folder. */
        data class Running(val bytes: Long, val total: Long, val files: Int = 0, val count: Int = 0) : Status

        /** Work that the storage does by itself: how many objects are done.
         *  How many there are shows only at the end. */
        data class Working(val objects: Long) : Status
        data object Done : Status
        data class Failed(val error: String) : Status

        /** There is a file of that name: the person decides. */
        data object Exists : Status
    }

    val status = MutableStateFlow<Status>(Status.Waiting)
    var size = 0L
    lateinit var job: Job

    /** Whether what is at the target is ours to write over, and to delete. */
    var begun = false

    /** The remote file being written, when it is not [remote] itself. */
    var writing: String? = null

    /** What could not be read, and was left out. */
    val skipped = ArrayList<String>()

    /** What a folder's transfer finished, so a retry goes on from there. */
    val finished = HashSet<String>()
    val folders = HashMap<String, Uri>()
}

/** The files on their way to or from one place, one at a time, and what they
 *  need of the phone. */
abstract class TransferQueue(protected val app: Application, protected val scope: CoroutineScope) {
    private val copies = MutableStateFlow(emptyList<Transfer>())
    val transfers: StateFlow<List<Transfer>> = copies.asStateFlow()

    /** Do it, on a thread that may wait. */
    protected abstract suspend fun run(transfer: Transfer, replace: Boolean)

    /** It is done: the screen may have to show more now. */
    protected abstract suspend fun arrived(transfer: Transfer)

    /** The person gave it up: take back what is at its target. */
    protected abstract suspend fun discard(transfer: Transfer)

    /** Those that wait for the person: to try again, or to say what goes. */
    protected fun unfinished() = copies.value.filter { it.status.value is Transfer.Status.Failed || it.status.value == Transfer.Status.Exists }

    protected fun dropAll() = copies.value.map(::drop)

    protected fun scratch() = folder(app).apply { mkdirs() }.resolve(UUID.randomUUID().toString())

    protected fun nameOf(document: Uri): String {
        val name = try {
            app.contentResolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: RuntimeException) {
            // Another app's exception, of any kind.
            null
        }
        // Another app chose it: it names a file here, not a way elsewhere.
        return (name ?: document.lastPathSegment.orEmpty()).substringAfterLast('/')
            .takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "file"
    }

    protected fun add(transfer: Transfer) {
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
                        withContext(Dispatchers.IO) { run(transfer, replace) }
                    }
                    transfer.near.delete()
                    Transfer.Status.Done
                } catch (_: MobileException.FileExists) {
                    Transfer.Status.Exists
                } catch (e: MobileException) {
                    Transfer.Status.Failed(e.message.orEmpty())
                } catch (e: InternalException) {
                    Transfer.Status.Failed(e.message.orEmpty())
                } catch (e: IOException) {
                    Transfer.Status.Failed(e.message ?: app.getString(R.string.file_not_read))
                } catch (e: SecurityException) {
                    Transfer.Status.Failed(e.message ?: app.getString(R.string.file_not_read))
                }
            }
            if (transfer.status.value == Transfer.Status.Done) arrived(transfer)
        }
    }

    protected fun write(from: File, to: Uri) {
        val out = asked {
            try {
                // "w" alone may keep the end of a longer file.
                app.contentResolver.openOutputStream(to, "wt")
            } catch (_: Exception) {
                app.contentResolver.openOutputStream(to, "w")
            }
        }
        out.use { from.inputStream().use { it.copyTo(out) } }
    }

    /** Bring what the person picked to [near], for the engine to read. */
    protected fun fetch(document: Uri, near: File) {
        if (near.exists()) return
        val part = File(near.path + ".in")
        asked(R.string.file_not_read) { app.contentResolver.openInputStream(document) }.use { from ->
            part.outputStream().use { from.copyTo(it) }
        }
        if (!part.renameTo(near)) throw IOException(app.getString(R.string.file_not_read))
    }

    /** Run [work], and tell how far it is while it runs. */
    protected suspend fun telling(transfer: Transfer, status: () -> Transfer.Status, work: suspend () -> Unit) = coroutineScope {
        val watching = launch {
            while (true) {
                transfer.status.value = status()
                delay(PROGRESS_MILLIS)
            }
        }
        try {
            work()
        } finally {
            withContext(NonCancellable) { watching.cancelAndJoin() }
        }
    }

    /** Where one file of a folder stops over: a place of its own, or it
     *  could go on from what another one left there. */
    protected fun nearFor(transfer: Transfer, path: String) =
        File(transfer.near.path + "-" + UUID.nameUUIDFromBytes(path.toByteArray()))

    /** Delete [near] and what was begun of it. */
    protected fun forget(near: File) {
        near.parentFile?.listFiles { file -> file.name.startsWith(near.name) }?.forEach { it.delete() }
    }

    /** With the vault locked, no copy waits here for a retry: that one
     *  starts over. */
    open fun forgetUnfinished() {
        val waiting = unfinished()
        scope.launch(Dispatchers.IO) { waiting.forEach { forget(it.near) } }
    }

    protected fun make(folder: Uri, type: String, name: String): Uri =
        asked { DocumentsContract.createDocument(app.contentResolver, folder, type, name) }

    /** Ask another app for something. It may be full, gone or unable, and
     *  answers with whatever exception it likes. */
    protected fun <T> asked(problem: Int = R.string.file_not_written, what: () -> T?): T = try {
        what()
    } catch (e: RuntimeException) {
        throw IOException(e.message, e)
    } ?: throw IOException(app.getString(problem))

    /** Whether [document] holds nothing, as one that the picker just made. */
    private fun isEmpty(document: Uri): Boolean = try {
        app.contentResolver.query(document, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            it.moveToFirst() && !it.isNull(0) && it.getLong(0) == 0L
        } ?: false
    } catch (_: RuntimeException) {
        false
    }

    protected fun remove(document: Uri) {
        try {
            DocumentsContract.deleteDocument(app.contentResolver, document)
        } catch (_: Exception) {
            // Not every place can delete.
        }
    }

    /** Take a transfer off the list, stopping it when it is not done. */
    fun drop(transfer: Transfer): Job {
        copies.update { it - transfer }
        return scope.launch {
            if (transfer.status.value == Transfer.Status.Done) return@launch
            transfer.job.cancelAndJoin()
            withContext(Dispatchers.IO) {
                forget(transfer.near)
                if (transfer.upload) {
                    discard(transfer)
                } else if (transfer.into == null && (transfer.begun || isEmpty(transfer.document))) {
                    // Without its bytes, the file that the picker made is junk.
                    // One that was there before is left as it is.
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
        private const val PROGRESS_MILLIS = 300L
        private const val LONGEST_MILLIS = 6 * 60 * 60 * 1000L

        fun folder(app: Application) = File(app.cacheDir, "transfers")
    }
}
