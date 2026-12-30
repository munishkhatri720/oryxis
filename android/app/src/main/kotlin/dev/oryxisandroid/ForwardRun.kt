package dev.oryxisandroid

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.ForwardListener
import uniffi.oryxis_mobile.MobileException
import uniffi.oryxis_mobile.RunningForward

/** A port forward that was turned on, until it stops for whatever reason. */
class ForwardRun(
    val name: String,
    private val scope: CoroutineScope,
    private val lost: String,
    connect: suspend (ForwardListener) -> RunningForward,
) : ForwardListener {
    private val state = MutableStateFlow<Tab.Status>(Tab.Status.Connecting)
    val status: StateFlow<Tab.Status> = state.asStateFlow()

    @Volatile
    private var forward: RunningForward? = null

    private val dial: Job = scope.launch {
        try {
            withContext(Dispatchers.IO) { forward = connect(this@ForwardRun) }
            // Not when it ended before the dial returned.
            if (!state.compareAndSet(Tab.Status.Connecting, Tab.Status.Open)) release()
        } catch (e: MobileException) {
            state.compareAndSet(Tab.Status.Connecting, Tab.Status.Ended(e.message))
        }
    }

    fun stop() {
        dial.cancel()
        end(null)
    }

    /** From the engine, on a thread of its own. */
    override fun stopped() = end(lost)

    private fun end(error: String?) {
        while (true) {
            val now = state.value
            if (now is Tab.Status.Ended) break
            if (state.compareAndSet(now, Tab.Status.Ended(error))) break
        }
        release()
    }

    private fun release() {
        val old = forward ?: return
        forward = null
        scope.launch {
            withContext(Dispatchers.IO) { old.stop() }
            old.close()
        }
    }
}
