package dev.oryxisandroid

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostMonitor
import uniffi.oryxis_mobile.MobileException
import uniffi.oryxis_mobile.Vitals

/** How a server is doing, asked again and again while its screen is open. */
class Monitor(val host: Host, private val isShownAway: () -> Boolean, private val connect: suspend () -> HostMonitor) {
    private val state = MutableStateFlow<Tab.Status>(Tab.Status.Connecting)
    val status: StateFlow<Tab.Status> = state.asStateFlow()

    private val told = MutableStateFlow<List<Vitals>>(emptyList())

    /** The newest last. */
    val samples: StateFlow<List<Vitals>> = told.asStateFlow()

    /** Whether its screen is there to be seen. Away from the app, the
     *  notification shows it ([isShownAway]); nothing is asked otherwise. */
    val visible = MutableStateFlow(false)

    private val again = Channel<Unit>(Channel.CONFLATED)

    fun reconnect() {
        again.trySend(Unit)
    }

    /** Until it is cancelled, which also ends the connection. */
    suspend fun run() {
        while (true) {
            state.value = Tab.Status.Connecting
            told.value = emptyList()
            var monitor: HostMonitor? = null
            try {
                withContext(Dispatchers.IO) { monitor = connect() }
                state.value = Tab.Status.Open
                monitor?.let { watch(it) }
            } catch (e: MobileException) {
                state.value = Tab.Status.Ended(e.message)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { monitor?.use { it.disconnect() } }
            }
            again.receive()
        }
    }

    private suspend fun watch(monitor: HostMonitor) {
        while (true) {
            while (!visible.value && !isShownAway()) withTimeoutOrNull(AWAY_MILLIS) { visible.first { it } }
            val sample = withContext(Dispatchers.IO) { monitor.sample() }
            told.value = (told.value + sample).takeLast(KEPT)
            // Rates need two samples: the second one comes early.
            val pause = if (told.value.size == 1) 1_000 else if (visible.value) 3_000 else AWAY_MILLIS
            // Whoever comes back does not wait for it.
            withTimeoutOrNull(pause) { if (visible.value) awaitCancellation() else visible.first { it } }
        }
    }

    companion object {
        /** CHOSEN: three minutes, all that a small graph can show. */
        const val KEPT = 60

        /** CHOSEN: often enough to follow in a notification. */
        private const val AWAY_MILLIS = 5_000L
    }
}
