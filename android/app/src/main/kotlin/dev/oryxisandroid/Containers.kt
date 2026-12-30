package dev.oryxisandroid

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.oryxis_mobile.Container
import uniffi.oryxis_mobile.ContainerAccess
import uniffi.oryxis_mobile.ContainerAction
import uniffi.oryxis_mobile.ContainerDetails
import uniffi.oryxis_mobile.ContainerHost
import uniffi.oryxis_mobile.ContainerLoad
import uniffi.oryxis_mobile.ContainerState
import uniffi.oryxis_mobile.ContainerStorage
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.InternalException
import uniffi.oryxis_mobile.MobileException

/** The containers of a host, over a connection that lives as long as their page. */
class Containers(val host: Host, private val connect: suspend () -> ContainerHost) {
    /** What the page shows. */
    sealed interface Place {
        data object All : Place
        data class One(val id: String) : Place
        data class Logs(val log: ContainerLog, val from: Place) : Place
        data object Storage : Place
    }

    val place = MutableStateFlow<Place>(Place.All)

    private val state = MutableStateFlow<Tab.Status>(Tab.Status.Connecting)
    val status: StateFlow<Tab.Status> = state.asStateFlow()

    /** `null` until it was looked for. */
    private val found = MutableStateFlow<ContainerAccess?>(null)
    val access: StateFlow<ContainerAccess?> = found.asStateFlow()

    private val listed = MutableStateFlow<List<Container>?>(null)
    val all: StateFlow<List<Container>?> = listed.asStateFlow()

    private val measured = MutableStateFlow<Map<String, ContainerLoad>>(emptyMap())
    val loads: StateFlow<Map<String, ContainerLoad>> = measured.asStateFlow()

    private val told = MutableStateFlow<Pair<String, ContainerDetails>?>(null)

    /** Of the container with this id. */
    val details: StateFlow<Pair<String, ContainerDetails>?> = told.asStateFlow()

    private val stored = MutableStateFlow<ContainerStorage?>(null)
    val storage: StateFlow<ContainerStorage?> = stored.asStateFlow()

    /** The containers something is being done with; [STORAGE] for the images and volumes. */
    val busy = MutableStateFlow<Set<String>>(emptySet())

    /** Why the last thing that was asked for did not work. */
    val problem = MutableStateFlow<String?>(null)

    /** Whether somebody can see it: nothing is asked otherwise. */
    val visible = MutableStateFlow(false)

    /** Only ever set by the person, for as long as the page is open. */
    var sudo = false
        private set

    private val again = Channel<Unit>(Channel.CONFLATED)
    private val jobs = Channel<suspend (ContainerHost) -> Unit>(Channel.UNLIMITED)

    fun reconnect() {
        again.trySend(Unit)
    }

    fun show(next: Place) {
        problem.value = null
        place.value = next
        if (next is Place.One) load(next.id)
        if (next == Place.Storage) loadStorage()
    }

    /** `false` when there is nothing to go back to. */
    fun back(): Boolean {
        show(
            when (val now = place.value) {
                Place.All -> return false
                is Place.Logs -> now.from
                else -> Place.All
            },
        )
        return true
    }

    /** Look again, now as root where [asRoot]. */
    fun look(asRoot: Boolean) {
        sudo = asRoot
        jobs.trySend { find(it) }
    }

    fun act(container: Container, action: ContainerAction) = change(container.id) {
        it.act(container.id, action)
        listed.value = it.list()
        if (action is ContainerAction.Remove) {
            if (place.value == Place.One(container.id)) place.value = Place.All
        } else if (told.value?.first == container.id) {
            told.value = container.id to it.details(container.id)
        }
    }

    private fun load(id: String) {
        if (told.value?.first != id) told.value = null
        change(id, isWork = false) { told.value = id to it.details(id) }
    }

    fun loadStorage() = change(STORAGE) { stored.value = it.storage() }

    fun removeImage(reference: String) = changeStorage { it.removeImage(reference) }

    fun pruneImages(all: Boolean) = changeStorage { it.pruneImages(all) }

    fun removeVolumes(names: List<String>) = changeStorage { it.removeVolumes(names) }

    private fun changeStorage(how: suspend (ContainerHost) -> Unit) = change(STORAGE) {
        try {
            how(it)
        } finally {
            // Also when only some of it worked.
            stored.value = it.storage()
        }
    }

    /** Ask the server for what opens a shell in a container. */
    fun shell(container: Container, onReady: (String) -> Unit) = change(container.id, isWork = false) {
        val command = it.shellCommand(container.id)
        withContext(Dispatchers.Main) { onReady(command) }
    }

    private fun change(what: String, isWork: Boolean = true, how: suspend (ContainerHost) -> Unit) {
        if (isWork && what in busy.value) return
        problem.value = null
        jobs.trySend {
            if (isWork) busy.update { all -> all + what }
            try {
                how(it)
            } catch (e: MobileException) {
                problem.value = e.message
            } finally {
                if (isWork) busy.update { all -> all - what }
            }
        }
    }

    /** Until it is cancelled, which also ends the connection. */
    suspend fun run() {
        while (true) {
            state.value = Tab.Status.Connecting
            var host: ContainerHost? = null
            try {
                withContext(Dispatchers.IO) { host = connect() }
                state.value = Tab.Status.Open
                host?.let { use(it) }
            } catch (e: MobileException) {
                state.value = Tab.Status.Ended(e.message)
            } catch (e: InternalException) {
                // A fault of the engine ends the page's connection, not the app.
                state.value = Tab.Status.Ended(e.message)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { host?.use { it.disconnect() } }
            }
            again.receive()
        }
    }

    private suspend fun use(host: ContainerHost) = coroutineScope {
        // What was asked of a connection that is gone was meant for then.
        while (jobs.tryReceive().isSuccess) Unit
        busy.value = emptySet()
        found.value = null
        launch(Dispatchers.IO) { find(host) }
        launch { for (job in jobs) launch(Dispatchers.IO) { job(host) } }
        launch {
            found.first { it is ContainerAccess.Ready }
            place.collectLatest { (it as? Place.Logs)?.log?.run(host, visible) }
        }
        // Neither the logs nor the images show the list.
        val wanted = combine(visible, place, found) { visible, place, access ->
            visible && (place == Place.All || place is Place.One) && access is ContainerAccess.Ready
        }
        while (true) {
            wanted.first { it }
            withContext(Dispatchers.IO) {
                val all = host.list()
                listed.value = all
                measured.value =
                    if (all.any { it.state == ContainerState.RUNNING }) host.loads().associateBy { it.id.take(SHORT) } else emptyMap()
            }
            // Measuring took two seconds already.
            withTimeoutOrNull(3_000) { wanted.map { !it }.first { it } }
        }
    }

    private suspend fun find(host: ContainerHost) {
        found.value = null
        found.value = host.find(sudo)
    }

    fun loadOf(container: Container, all: Map<String, ContainerLoad>) =
        all[container.id.take(SHORT)].takeIf { container.state == ContainerState.RUNNING }

    companion object {
        const val STORAGE = "storage"

        /** An id as docker shortens it. */
        private const val SHORT = 12
    }
}

/** A shell in a container: what is typed into the host's to get there. */
data class ContainerShell(val name: String, val command: String)
