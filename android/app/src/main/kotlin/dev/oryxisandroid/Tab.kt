package dev.oryxisandroid

import android.os.SystemClock
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.KeyModifiers
import uniffi.oryxis_mobile.SessionListener
import uniffi.oryxis_mobile.TerminalKey
import uniffi.oryxis_mobile.TerminalSession

private val noModifiers = KeyModifiers(ctrl = false, alt = false, shift = false)

/** One connection: from the tap on a host until its tab is closed. */
class Tab(
    val host: Host,
    private val onRecognized: () -> Unit,
    /** Where it leads on that host, when it is not the host itself. */
    val container: ContainerShell? = null,
    private val onCopied: (String) -> Unit,
) : SessionListener {
    sealed interface Status {
        data object Connecting : Status
        data object Open : Status
        data class Ended(val error: String?) : Status
    }

    private val state = MutableStateFlow<Status>(Status.Connecting)
    val status: StateFlow<Status> = state.asStateFlow()

    private val shell = MutableStateFlow<TerminalSession?>(null)

    /** The shell and its screen; the screen can still be read once it ended. */
    val session: StateFlow<TerminalSession?> = shell.asStateFlow()

    /** The background of its screen, for what is around it. */
    val ground = MutableStateFlow(0xFF0E1211.toInt())

    /** Receives when there is a new screen to read. */
    val changed = Channel<Unit>(Channel.CONFLATED)

    /** Ctrl and Alt tapped on the key row: they apply to the next key. */
    val held = MutableStateFlow(noModifiers)
    val selecting = MutableStateFlow(false)

    /** When the last line was sent, by the clock that runs on in sleep:
     *  that is when what runs now began. */
    @Volatile
    var sentAt = 0L
        private set

    lateinit var dial: Job

    fun opened(session: TerminalSession) {
        shell.value = session
        // Not when the shell ended before the dial returned.
        state.compareAndSet(Status.Connecting, Status.Open)
    }

    fun failed(message: String?) {
        state.value = Status.Ended(message)
    }

    /** The person ended it, so nobody needs to be told. */
    var ended = false
        private set

    fun disconnect() {
        ended = true
        dial.cancel()
        shell.value?.disconnect()
        state.compareAndSet(Status.Connecting, Status.Ended(null))
    }

    override fun updated() {
        changed.trySend(Unit)
    }

    override fun copied(text: String) = onCopied(text)

    override fun recognized() = onRecognized()

    override fun closed() {
        state.value = Status.Ended(null)
    }

    fun key(key: TerminalKey, modifiers: KeyModifiers = noModifiers) {
        if (key == TerminalKey.Enter) sentLine()
        send { key(key, it + modifiers) }
    }

    fun text(text: String, modifiers: KeyModifiers = noModifiers) {
        if ('\n' in text || '\r' in text) sentLine()
        send { text(text, it + modifiers) }
    }

    fun paste(text: String) {
        if ('\n' in text) sentLine()
        send { paste(text) }
    }

    /** Ctrl+C. */
    fun interrupt() = text("c", KeyModifiers(ctrl = true, alt = false, shift = false))

    private fun sentLine() {
        sentAt = SystemClock.elapsedRealtime()
    }

    private inline fun send(act: TerminalSession.(KeyModifiers) -> Unit) {
        val modifiers = held.value
        held.value = noModifiers
        selecting.value = false
        shell.value?.act(modifiers)
    }

    fun clearSelection() {
        selecting.value = false
        shell.value?.clearSelection()
    }

    private operator fun KeyModifiers.plus(other: KeyModifiers) =
        KeyModifiers(ctrl || other.ctrl, alt || other.alt, shift || other.shift)
}
