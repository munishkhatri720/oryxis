package dev.oryxisandroid

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.MobileException
import uniffi.oryxis_mobile.ServiceSharing
import uniffi.oryxis_mobile.ShareDraft
import uniffi.oryxis_mobile.ShareOverview
import uniffi.oryxis_mobile.ToolRelease

/** What [host] has to share, and shares, while its screen is open. The
 *  shares themselves live on the server and need none of this. */
class Sharing(
    val host: Host,
    /** A share to stop first: the notification was asked to. */
    private val stopFirst: String?,
    private val notices: ShareNotices,
    private val connect: suspend () -> ServiceSharing,
) {
    data class State(
        val status: Tab.Status = Tab.Status.Connecting,
        val seen: ShareOverview? = null,
        /** When, by the clock that does not stand still while the phone sleeps. */
        val seenAt: Long = 0,
        /** The tunnel is being opened. */
        val opening: Boolean = false,
        /** Something else is being done. */
        val busy: Boolean = false,
        /** What could be downloaded to the server, waiting for a yes. */
        val offer: ToolRelease? = null,
        val error: String? = null,
    ) {
        fun secondsLeft(seconds: UInt) = seconds.toLong() - (SystemClock.elapsedRealtime() - seenAt) / 1000
    }

    private val mine = MutableStateFlow(State())
    val state: StateFlow<State> = mine.asStateFlow()

    /** Whether somebody can see it: nothing is asked otherwise. */
    val visible = MutableStateFlow(false)

    private val again = Channel<Unit>(Channel.CONFLATED)
    private val look = Channel<Unit>(Channel.CONFLATED)
    private val wishes = Channel<suspend (ServiceSharing) -> Unit>(Channel.UNLIMITED)

    fun reconnect() {
        again.trySend(Unit)
    }

    fun start(draft: ShareDraft) = wish({ copy(opening = it) }) { sharing ->
        stopped = false
        try {
            sharing.start(draft)
        } catch (e: MobileException) {
            // Stopped by the same hand that started it: no news.
            if (!stopped) throw e
        }
    }

    @Volatile
    private var stopped = false

    fun stop(id: String) = wish {
        stopped = mine.value.opening
        it.stop(id)
    }

    fun extend(id: String, seconds: Int) = wish { it.extend(id, seconds.toUInt()) }

    fun findTool() = wish { sharing ->
        val release = sharing.findTool()
        mine.update { it.copy(offer = release) }
    }

    /** The answer to [State.offer]. */
    fun answer(yes: Boolean) {
        val release = mine.value.offer ?: return
        mine.update { it.copy(offer = null) }
        if (yes) wish { it.fetchTool(release) }
    }

    fun removeTool() = wish { it.removeTool() }

    private fun wish(busy: State.(Boolean) -> State = { copy(busy = it) }, what: suspend (ServiceSharing) -> Unit) {
        mine.update { it.busy(true).copy(error = null) }
        wishes.trySend { sharing ->
            try {
                withContext(Dispatchers.IO) { what(sharing) }
            } catch (e: MobileException) {
                mine.update { it.copy(error = e.message) }
            } finally {
                mine.update { it.busy(false) }
                look.trySend(Unit)
            }
        }
    }

    /** Until it is cancelled, which also ends the connection. */
    suspend fun run() {
        stopFirst?.let(::stop)
        while (true) {
            mine.update { it.copy(status = Tab.Status.Connecting) }
            var sharing: ServiceSharing? = null
            try {
                withContext(Dispatchers.IO) { sharing = connect() }
                sharing?.let { serve(it) }
            } catch (e: MobileException) {
                mine.update { it.copy(status = Tab.Status.Ended(e.message), opening = false, busy = false) }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { sharing?.use { it.disconnect() } }
            }
            again.receive()
        }
    }

    private suspend fun serve(sharing: ServiceSharing) = coroutineScope {
        launch { for (wish in wishes) launch { wish(sharing) } }
        while (true) {
            visible.first { it }
            val seen = withContext(Dispatchers.IO) { sharing.look() }
            mine.update { it.copy(status = Tab.Status.Open, seen = seen, seenAt = SystemClock.elapsedRealtime()) }
            notices.show(host.id, seen.shares)
            withTimeoutOrNull(if (mine.value.opening) 2_000L else 15_000L) { look.receive() }
        }
    }
}
