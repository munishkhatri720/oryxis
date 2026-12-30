package dev.oryxisandroid

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** How much the notification of open connections says, and whether it asks
 *  for the place around the camera that newer phones have. */
enum class LiveMode { Full, Counts, Off }

/** The copies that are running or waiting for their turn, as one. */
data class Copying(val count: Int, val upload: Boolean, val name: String, val bytes: Long, val total: Long) {
    /** `null` while the files are still being counted. */
    val percent: Int? get() = if (total > 0) (bytes * 100 / total).toInt().coerceIn(0, 100) else null
}

/** A connection that ended while the person was elsewhere. [what]: the
 *  action of [MainActivity] that brings it back. */
data class Lost(val hostId: String, val name: String, val what: String)

/** What goes on in the background: the names of the hosts are left out while
 *  the vault is locked. */
data class LiveStatus(
    val connections: Int = 0,
    val hosts: List<String> = emptyList(),
    val copying: Copying? = null,
    val lost: Lost? = null,
    val copied: CopyEnd? = null,
    val doing: Doing? = null,
)

/** What came of the copies, once none is left. [name]: of a single one. */
data class CopyEnd(val count: Int, val failed: Int, val name: String)

/** How fast a copy goes, evened out, and how long it still takes. */
class Pace {
    private var last: Copying? = null
    private var at = 0L

    /** Bytes per second; 0 until there is something to measure. */
    var speed = 0L
        private set

    fun secondsLeft(copying: Copying): Long? =
        if (speed > 0 && copying.total > 0) (copying.total - copying.bytes).coerceAtLeast(0) / speed else null

    fun see(copying: Copying?, now: Long) {
        val before = last
        if (copying == null || before == null || copying.total != before.total || copying.bytes < before.bytes) {
            last = copying
            at = now
            speed = 0
            return
        }
        if (now - at < 900) return
        val latest = (copying.bytes - before.bytes) * 1000 / (now - at)
        speed = if (speed == 0L) latest else (speed * 2 + latest) / 3
        last = copying
        at = now
    }
}

/** What [transfers] come to, or `null` when none of them has anything left
 *  to do by itself. */
fun copying(transfers: List<Pair<Transfer, Transfer.Status>>): Copying? {
    val left = transfers.filter { (_, status) ->
        status is Transfer.Status.Running || status is Transfer.Status.Working || status == Transfer.Status.Waiting ||
            status == Transfer.Status.Counting
    }
    // The one that has its turn: the others wait behind it.
    val (current, _) = left.find { it.second != Transfer.Status.Waiting } ?: left.firstOrNull() ?: return null
    // The size of a folder is not known before it was looked through.
    val known = left.none { (transfer, status) ->
        status == Transfer.Status.Counting || status is Transfer.Status.Working ||
            status == Transfer.Status.Waiting && transfer.size == 0L
    }
    return Copying(
        left.size, current.upload, current.name,
        left.sumOf { (_, status) -> (status as? Transfer.Status.Running)?.bytes ?: 0 },
        if (known) left.sumOf { (transfer, status) -> (status as? Transfer.Status.Running)?.total ?: transfer.size } else 0,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
fun copying(places: Flow<List<TransferQueue>>): Flow<Copying?> = places.distinctUntilChanged()
    .flatMapLatest { all -> together(all.map { it.transfers }) { it.flatten() } }
    .flatMapLatest { all -> together(all.map { transfer -> transfer.status.map { transfer to it } }, ::copying) }
    .distinctUntilChanged()

/** Tells what came of the copies each time the last of them ends. */
@OptIn(ExperimentalCoroutinesApi::class)
suspend fun watchCopies(places: Flow<List<TransferQueue>>, tell: (CopyEnd) -> Unit) {
    val began = LinkedHashSet<Transfer>()
    places.distinctUntilChanged()
        .flatMapLatest { all -> together(all.map { it.transfers }) { it.flatten() } }
        .flatMapLatest { all -> together(all.map { transfer -> transfer.status.map { transfer to it } }) { it } }
        .collect { all -> copyEnd(all, began)?.let(tell) }
}

/** [began] keeps those that had something to do, from one call to the next. */
fun copyEnd(transfers: List<Pair<Transfer, Transfer.Status>>, began: MutableSet<Transfer>): CopyEnd? {
    val (ended, left) = transfers.partition { (_, status) -> status == Transfer.Status.Done || status is Transfer.Status.Failed }
    began += left.map { it.first }
    if (left.isNotEmpty()) return null
    // The ones that the person took back are not there any more.
    val mine = ended.filter { it.first in began }
    began.clear()
    if (mine.isEmpty()) return null
    return CopyEnd(
        mine.count { it.second == Transfer.Status.Done }, mine.count { it.second is Transfer.Status.Failed },
        mine.singleOrNull()?.first?.name.orEmpty(),
    )
}

/** [combine] says nothing at all about an empty list. */
private inline fun <reified T, R> together(flows: List<Flow<T>>, crossinline what: (List<T>) -> R): Flow<R> =
    if (flows.isEmpty()) flowOf(what(emptyList())) else combine(flows) { what(it.toList()) }
