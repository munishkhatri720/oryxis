package dev.oryxisandroid

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.oryxis_mobile.ShellActivity
import uniffi.oryxis_mobile.Usage
import uniffi.oryxis_mobile.Vitals

/** In percent; what a server does not tell is `null`. */
data class Numbers(val cpu: Int?, val memory: Int?, val disk: Int?)

/** What the shells are doing while nobody looks at them, by the one that
 *  matters most. */
sealed interface Doing {
    val hostId: String
    val name: String

    /** Whether the host has files to show beside the shell. */
    val files: Boolean

    data class Asking(override val hostId: String, override val name: String, override val files: Boolean) : Doing

    /** [since]: by the wall clock. */
    data class Running(
        override val hostId: String, override val name: String, override val files: Boolean, val since: Long, val percent: Int?,
    ) : Doing
    data class Finished(
        override val hostId: String, override val name: String, override val files: Boolean, val seconds: Long,
    ) : Doing
    data class Waiting(
        override val hostId: String, override val name: String, override val files: Boolean, val numbers: Numbers?,
    ) : Doing

    /** The server that is monitored; [latest] is `null` before the first
     *  answer. */
    data class Watching(
        override val hostId: String, override val name: String, override val files: Boolean, val latest: Vitals?,
    ) : Doing {
        val numbers get() = latest?.numbers()
    }

    data class Browsing(override val hostId: String, override val name: String, val directory: Browser.Directory) : Doing {
        /** They are what it is about. */
        override val files get() = false
    }

    /** Without what is in the vault, or on the server. */
    fun nameless(): Doing = when (val it = called("")) {
        is Waiting -> it.copy(numbers = null)
        // Who watches a server wants to see it; how busy one of them is
        // tells nobody which.
        is Watching -> it
        is Browsing -> it.copy(directory = Browser.Directory())
        else -> it
    }

    fun called(name: String): Doing = when (this) {
        is Asking -> copy(name = name)
        is Running -> copy(name = name)
        is Finished -> copy(name = name)
        is Waiting -> copy(name = name)
        is Watching -> copy(name = name)
        is Browsing -> copy(name = name)
    }
}

/** Looks at the open shells for as long as [watch] runs. [screen]: what else
 *  was on the screen when the person left. [canAsk]: whether
 *  somebody could see the numbers that a server is asked for. */
class Away(private val shells: () -> List<Tab>, private val screen: () -> Doing?, private val canAsk: () -> Boolean) {
    private val seen = HashMap<Tab, ShellActivity>()
    private val began = HashMap<Tab, Long>()
    private var finished: Pair<Tab, Doing.Finished>? = null
    private var numbers: Pair<Tab, Numbers>? = null
    private val silent = HashSet<Tab>()

    suspend fun watch(tell: (Doing?) -> Unit) = coroutineScope {
        var asking: Job? = null
        var askedAt = 0L
        while (true) {
            // The one that was on the screen comes first.
            val open = shells().filter { it.status.value == Tab.Status.Open && it.session.value != null }
            val left = screen()
            val shells = withContext(Dispatchers.Default) { look(open) }
            tell(
                when {
                    left == null || shells is Doing.Asking -> shells ?: left
                    left is Doing.Watching || shells == null || shells is Doing.Waiting -> left
                    // What runs or has finished is news, and a folder is not.
                    else -> shells
                },
            )
            // Not beside something that has numbers of its own, or needs none.
            val shown = if (left == null) open.firstOrNull() else null
            val now = SystemClock.elapsedRealtime()
            // The load is a difference: the first answer has none.
            val pause = if (numbers?.first !== shown || numbers?.second?.cpu == null) LOOK_MILLIS else ASK_MILLIS
            if (shown != null && shown !in silent && asking?.isActive != true && now - askedAt >= pause && canAsk()) {
                askedAt = now
                asking = launch { ask(shown) }
            }
            delay(LOOK_MILLIS)
        }
    }

    private suspend fun ask(tab: Tab) {
        val session = tab.session.value ?: return
        val vitals = withTimeoutOrNull(ANSWER_MILLIS) { session.vitals() }
        val told = vitals?.numbers()
        if (told == null) silent += tab else numbers = tab to told
    }

    private fun look(open: List<Tab>): Doing? {
        val now = SystemClock.elapsedRealtime()
        seen.keys.retainAll(open.toSet())
        began.keys.retainAll(open.toSet())
        // Nor what a shell did that is gone.
        if (finished?.first !in open) finished = null
        var asks: Doing? = null
        val running = ArrayList<Pair<Long, Doing.Running>>()
        for (tab in open) {
            val activity = tab.session.value?.activity() ?: continue
            val before = seen.put(tab, activity)
            // Half a line may look like a prompt: only what stays counts.
            val stays = before != null && before::class == activity::class
            when (activity) {
                is ShellActivity.Asks -> if (stays) asks = asks ?: Doing.Asking(tab.host.id, tab.host.label, tab.files)
                is ShellActivity.Running -> {
                    val since = began.getOrPut(tab) { tab.sentAt.takeIf { it > 0 } ?: now }
                    if (stays && now - since >= SOON_MILLIS) {
                        val clock = System.currentTimeMillis() - (now - since)
                        // Rounded, so that it is the same each time.
                        val run = Doing.Running(tab.host.id, tab.host.label, tab.files, clock / 1000 * 1000, activity.percent?.toInt())
                        running += since to run
                        if (finished?.first === tab) finished = null
                    }
                }
                is ShellActivity.Idle -> if (stays) {
                    val ran = now - (began.remove(tab) ?: now)
                    if (ran >= SOON_MILLIS) finished = tab to Doing.Finished(tab.host.id, tab.host.label, tab.files, ran / 1000)
                }
            }
        }
        // The one that began first is the one that was left to run.
        return asks ?: running.minByOrNull { it.first }?.second ?: finished?.second
            ?: open.firstOrNull()?.let { tab ->
                Doing.Waiting(tab.host.id, tab.host.label, tab.files, numbers?.takeIf { it.first === tab }?.second)
            }
    }

    private companion object {
        const val LOOK_MILLIS = 2_000L

        /** CHOSEN: often enough to follow, seldom enough for the battery. */
        const val ASK_MILLIS = 15_000L
        const val ANSWER_MILLIS = 20_000L

        /** What is over sooner is not worth telling. */
        const val SOON_MILLIS = 5_000L
    }
}

private val Tab.files get() = host.protocol.overSsh

private fun Vitals.numbers(): Numbers? {
    val part = { usage: Usage -> if (usage.total > 0u) (usage.used.toDouble() * 100 / usage.total.toDouble()).toInt().coerceIn(0, 100) else null }
    val told = Numbers(cpuPercent?.toInt(), memory?.let(part), disks.find { it.mount == "/" }?.let { part(it.space) })
    return told.takeIf { it.cpu != null || it.memory != null || it.disk != null }
}
