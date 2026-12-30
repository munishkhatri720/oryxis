package dev.oryxisandroid

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.Container
import uniffi.oryxis_mobile.ContainerHost
import uniffi.oryxis_mobile.ContainerLogs
import uniffi.oryxis_mobile.LogEnd
import uniffi.oryxis_mobile.LogFilter
import uniffi.oryxis_mobile.LogLevel
import uniffi.oryxis_mobile.LogLine
import uniffi.oryxis_mobile.LogListener
import uniffi.oryxis_mobile.MobileException

/** What is asked of the server, for each container. */
data class LogRange(
    val lines: Int = 500,
    /** `null`: however old they are. */
    val minutes: Int? = null,
    /** Counts up to ask the same again. */
    val turn: Int = 0,
)

/** The log of one container, or of several as one. */
class ContainerLog(
    val title: String,
    val containers: List<Container>,
    /** There are more that belong to it. */
    val isPart: Boolean = false,
) : LogListener {
    val range = MutableStateFlow(LogRange())

    val filter = MutableStateFlow(everything)

    private val shown = MutableStateFlow<List<LogLine>>(emptyList())

    /** The newest last. */
    val lines: StateFlow<List<LogLine>> = shown.asStateFlow()

    /** While it is paused: how many more there are by now. */
    val waiting = MutableStateFlow(0)
    val paused = MutableStateFlow(false)

    /** Why the filter is not one, such as half a regular expression. */
    val wrong = MutableStateFlow<String?>(null)

    /** `null` while more may come. */
    val ended = MutableStateFlow<LogEnd?>(null)

    val timestamps = MutableStateFlow(true)
    val wrap = MutableStateFlow(true)

    private val news = Channel<Unit>(Channel.CONFLATED)

    override fun updated() {
        news.trySend(Unit)
    }

    fun choose(next: LogFilter) {
        filter.value = next
        news.trySend(Unit)
    }

    fun pause(on: Boolean) {
        paused.value = on
        news.trySend(Unit)
    }

    /** Until it is cancelled, which ends it on the server as well. */
    suspend fun run(host: ContainerHost, visible: StateFlow<Boolean>): Nothing = range.collectLatest { range ->
        shown.value = emptyList()
        waiting.value = 0
        ended.value = null
        try {
            withContext(Dispatchers.IO) {
                host.logs(containers.map { it.id }, range.lines.toUInt(), range.minutes?.toUInt(), this@ContainerLog)
            }.use { logs ->
                try {
                    follow(logs, visible)
                } finally {
                    logs.stop()
                }
            }
        } catch (e: MobileException) {
            // Then it is the page that has to connect again.
            if (ended.value == LogEnd.ConnectionLost) throw e
            ended.value = LogEnd.Failed(e.message.orEmpty())
        }
    }

    private suspend fun follow(logs: ContainerLogs, visible: StateFlow<Boolean>) = coroutineScope {
        // Out of sight nothing is sent, and nothing is lost: the server waits.
        launch { visible.collect { logs.setReading(it) } }
        var applied: LogFilter? = null
        news.trySend(Unit)
        withContext(Dispatchers.Default) {
            for (new in news) {
                val wanted = filter.value
                val changed = wanted != applied
                if (changed) {
                    applied = wanted
                    wrong.value = try {
                        logs.setFilter(wanted)
                        null
                    } catch (e: MobileException) {
                        e.message
                    }
                }
                if (changed || !paused.value) shown.value = read(logs, shown.value)
                waiting.value = logs.waiting().toInt()
                ended.value = logs.ended()
                if (ended.value == LogEnd.ConnectionLost) throw MobileException.Connection("")
                // CHOSEN: as often as somebody can follow.
                delay(150)
            }
        }
    }

    private fun read(logs: ContainerLogs, before: List<LogLine>): List<LogLine> {
        var lines = before
        while (true) {
            val changes = logs.changes()
            val from = changes.dropped.toInt().coerceAtMost(lines.size)
            lines = lines.subList(from, (from + changes.kept.toInt()).coerceAtMost(lines.size)) + changes.added
            if (!changes.more) return lines
        }
    }

    /** [lines] as they are copied and saved. */
    fun text(lines: List<LogLine>) = buildString {
        for (line in lines) {
            if (timestamps.value) line.time?.let { append(fullTime.format(Instant.ofEpochMilli(it))).append(' ') }
            if (containers.size > 1) append(nameOf(line)).append(" | ")
            append(line.text).append('\n')
        }
    }

    fun nameOf(line: LogLine) = containers[line.source.toInt()].name

    companion object {
        val everything =
            LogFilter(LogLevel.entries, text = "", regex = false, caseSensitive = false, exclude = "", stdout = true, stderr = true)
    }
}

/** With the zone, for what leaves the phone. */
private val fullTime = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneId.systemDefault())
