package dev.oryxisandroid

import android.content.res.Resources
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.oryxis_mobile.DesktopButton
import uniffi.oryxis_mobile.DesktopKind
import uniffi.oryxis_mobile.DesktopListener
import uniffi.oryxis_mobile.DesktopModifiers
import uniffi.oryxis_mobile.DesktopSession
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.TerminalKey

val noDesktopModifiers = DesktopModifiers(ctrl = false, alt = false, shift = false, win = false)

/** One remote desktop: from the tap on its host until it is closed. */
class Desktop(
    val host: Host,
    private val onUnencrypted: suspend () -> Boolean,
    private val onCopied: (String) -> Unit,
) : DesktopListener {
    private val state = MutableStateFlow<Tab.Status>(Tab.Status.Connecting)
    val status: StateFlow<Tab.Status> = state.asStateFlow()

    private val opened = MutableStateFlow<DesktopSession?>(null)

    /** Its picture can still be read once it ended. */
    val session: StateFlow<DesktopSession?> = opened.asStateFlow()

    /** Receives when there is something new in the picture. */
    val changed = Channel<Unit>(Channel.CONFLATED)

    /** The connection was lost and is being made again. */
    val lost = MutableStateFlow(false)

    /** Tapped on the key row: they apply to the next key or click. */
    val held = MutableStateFlow(noDesktopModifiers)

    /** Fingers move the pointer as on a touchpad; else they touch the
     *  desktop where they are. */
    val touchpad = MutableStateFlow(true)

    /** The desktop follows movements and hides where its pointer is. */
    @Volatile
    var relative = false
        private set

    val viewOnly = host.desktop?.viewOnly == true

    lateinit var dial: Job

    fun opened(session: DesktopSession) {
        opened.value = session
        // Not when it ended before the dial returned.
        if (!state.compareAndSet(Tab.Status.Connecting, Tab.Status.Open)) session.disconnect()
    }

    fun failed(message: String?) {
        state.value = Tab.Status.Ended(message)
    }

    fun disconnect() {
        dial.cancel()
        opened.value?.disconnect()
        state.compareAndSet(Tab.Status.Connecting, Tab.Status.Ended(null))
    }

    // From the engine, on threads of its own.

    override suspend fun unencrypted(): Boolean = onUnencrypted()

    override fun updated() {
        changed.trySend(Unit)
    }

    override fun copied(text: String) = onCopied(text)

    override fun reconnecting(lost: Boolean) {
        this.lost.value = lost
    }

    override fun relativePointer(relative: Boolean) {
        this.relative = relative
    }

    override fun closed(reason: String?) {
        state.value = Tab.Status.Ended(reason)
    }

    fun key(key: TerminalKey, modifiers: DesktopModifiers = noDesktopModifiers) = send { key(key, it + modifiers) }

    fun text(text: String, modifiers: DesktopModifiers = noDesktopModifiers) = send { text(text, it + modifiers) }

    /** Tapped once it goes with the next key, twice it is pressed alone. */
    fun win() {
        val now = held.value
        if (now.win) press(now) else held.value = now.copy(win = true)
    }

    private fun press(modifiers: DesktopModifiers) = send {
        hold(modifiers, true)
        hold(modifiers, false)
    }

    fun click(button: DesktopButton) = send {
        hold(it, true)
        button(button, true)
        button(button, false)
        hold(it, false)
    }

    private inline fun send(act: DesktopSession.(DesktopModifiers) -> Unit) {
        val modifiers = held.value
        held.value = noDesktopModifiers
        opened.value?.act(modifiers)
    }

    private operator fun DesktopModifiers.plus(other: DesktopModifiers) =
        DesktopModifiers(ctrl || other.ctrl, alt || other.alt, shift || other.shift, win || other.win)
}

/** The size of a desktop made for this screen, and its scale in percent. */
class DesktopSize(val width: UShort, val height: UShort, val scale: UInt) {
    companion object {
        /** One that fills [width] x [height] pixels of the screen. VNC knows
         *  no scale, so a smaller desktop makes up for it. */
        fun of(kind: DesktopKind, width: Int, height: Int): DesktopSize {
            // A phone's own density would leave room for one window.
            val scale = if (Resources.getSystem().displayMetrics.density > 1.5f) 150 else 100
            val divisor = if (kind == DesktopKind.VNC) scale else 100
            return DesktopSize(
                (width * 100 / divisor).coerceIn(0, 8192).toUShort(),
                (height * 100 / divisor).coerceIn(0, 8192).toUShort(),
                scale.toUInt(),
            )
        }

        /** For the whole screen, held sideways. */
        fun ofScreen(kind: DesktopKind): DesktopSize {
            val screen = Resources.getSystem().displayMetrics
            return of(kind, maxOf(screen.widthPixels, screen.heightPixels), minOf(screen.widthPixels, screen.heightPixels))
        }
    }
}
