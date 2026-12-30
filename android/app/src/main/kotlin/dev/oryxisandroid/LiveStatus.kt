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

/** A shell that ended while the person was elsewhere. */
data class Lost(val hostId: String, val name: String)

/** What goes on in the background: the names of the hosts are left out while
 *  the vault is locked. */
data class LiveStatus(
    val connections: Int = 0,
    val hosts: List<String> = emptyList(),
    val copying: Copying? = null,
    val lost: Lost? = null,
)

/** What [transfers] come to, or `null` when none of them has anything left
 *  to do by itself. */
fun copying(transfers: List<Pair<Transfer, Transfer.Status>>): Copying? {
    val left = transfers.filter { (_, status) ->
        status is Transfer.Status.Running || status == Transfer.Status.Waiting || status == Transfer.Status.Counting
    }
    // The one that has its turn: the others wait behind it.
    val (current, _) = left.find { it.second != Transfer.Status.Waiting } ?: left.firstOrNull() ?: return null
    // The size of a folder is not known before it was looked through.
    val known = left.none { (transfer, status) ->
        status == Transfer.Status.Counting || status == Transfer.Status.Waiting && transfer.size == 0L
    }
    return Copying(
        left.size, current.upload, current.name,
        left.sumOf { (_, status) -> (status as? Transfer.Status.Running)?.bytes ?: 0 },
        if (known) left.sumOf { (transfer, status) -> (status as? Transfer.Status.Running)?.total ?: transfer.size } else 0,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
fun copying(browsers: Flow<List<Browser>>): Flow<Copying?> = browsers.distinctUntilChanged()
    .flatMapLatest { all -> together(all.map { it.transfers }) { it.flatten() } }
    .flatMapLatest { all -> together(all.map { transfer -> transfer.status.map { transfer to it } }, ::copying) }
    .distinctUntilChanged()

/** [combine] says nothing at all about an empty list. */
private inline fun <reified T, R> together(flows: List<Flow<T>>, crossinline what: (List<T>) -> R): Flow<R> =
    if (flows.isEmpty()) flowOf(what(emptyList())) else combine(flows) { what(it.toList()) }
