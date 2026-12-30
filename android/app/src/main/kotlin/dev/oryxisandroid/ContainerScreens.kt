package dev.oryxisandroid

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.Container
import uniffi.oryxis_mobile.ContainerAccess
import uniffi.oryxis_mobile.ContainerAction
import uniffi.oryxis_mobile.ContainerDetails
import uniffi.oryxis_mobile.ContainerHealth
import uniffi.oryxis_mobile.ContainerImage
import uniffi.oryxis_mobile.ContainerLoad
import uniffi.oryxis_mobile.ContainerState
import uniffi.oryxis_mobile.ContainerTool
import uniffi.oryxis_mobile.ContainerVolume

private enum class Shown { All, Running, Stopped }

private val Container.isUp
    get() = state == ContainerState.RUNNING || state == ContainerState.PAUSED || state == ContainerState.RESTARTING

@Composable
fun ContainersScreen(containers: Containers, ui: UiState, model: AppModel, onLeave: () -> Unit) {
    val place by containers.place.collectAsStateWithLifecycle()
    val all by containers.all.collectAsStateWithLifecycle()
    val places = rememberSaveableStateHolder()
    val back = { if (!containers.back()) onLeave() }
    LifecycleStartEffect(containers) {
        containers.visible.value = true
        onStopOrDispose { containers.visible.value = false }
    }
    BackHandler(onBack = back)
    when (val now = place) {
        Containers.Place.All -> places.SaveableStateProvider("all") { ContainerList(containers, model, back) }
        is Containers.Place.One -> {
            val container = all.orEmpty().find { it.id == now.id }
            // Removed by somebody else, and so gone from the list.
            if (container == null) ContainerList(containers, model, back) else ContainerPage(container, containers, model, back)
        }
        is Containers.Place.Logs -> LogScreen(now.log, containers, ui, model, back)
        Containers.Place.Storage -> StoragePage(containers, back)
    }
}

private fun openShell(container: Container, containers: Containers, model: AppModel) =
    containers.shell(container) { model.connect(containers.host, ContainerShell(container.name, it)) }

private fun Containers.showLogs(title: String, of: List<Container>) =
    show(Containers.Place.Logs(ContainerLog(title, of.sortedBy { !it.isUp }.take(MAX_LOGS), isPart = of.size > MAX_LOGS), place.value))

/** As many as the engine takes at once. */
private const val MAX_LOGS = 8

/** A page under the bar, with what the connection has to say on top. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContainerScaffold(
    title: String,
    containers: Containers,
    onBack: () -> Unit,
    actions: List<MenuEntry> = emptyList(),
    content: LazyListScope.() -> Unit,
) {
    val status by containers.status.collectAsStateWithLifecycle()
    val problem by containers.problem.collectAsStateWithLifecycle()
    val busy by containers.busy.collectAsStateWithLifecycle()
    val scrolling = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        Modifier.nestedScroll(scrolling.nestedScrollConnection),
        topBar = { PageBar(title, onBack, scrolling) { if (actions.isNotEmpty()) MoreMenu(actions) } },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { insets ->
        Column(Modifier.padding(insets).consumeWindowInsets(insets).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().heightIn(min = 4.dp)) { if (busy.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth()) }
            LazyColumn(Modifier.widthIn(max = Space.widest).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                (status as? Tab.Status.Ended)?.let { ended ->
                    item {
                        Column(Modifier.padding(horizontal = Space.page, vertical = Space.small), Arrangement.spacedBy(Space.small)) {
                            Note(ended.error?.ifBlank { null } ?: stringResource(R.string.connection_lost), isError = true)
                            SideButton(R.string.reconnect, R.drawable.ic_refresh, onClick = containers::reconnect)
                        }
                    }
                }
                problem?.let {
                    item { Note(it, isError = true, Modifier.padding(horizontal = Space.page, vertical = Space.small)) }
                }
                content()
            }
        }
    }
}

@Composable
private fun ContainerList(containers: Containers, model: AppModel, onBack: () -> Unit) {
    val status by containers.status.collectAsStateWithLifecycle()
    val access by containers.access.collectAsStateWithLifecycle()
    val listed by containers.all.collectAsStateWithLifecycle()
    val loads by containers.loads.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var shown by rememberSaveable { mutableStateOf(Shown.All) }
    var removing by remember { mutableStateOf<Container?>(null) }
    val open = status == Tab.Status.Open
    val ready = access as? ContainerAccess.Ready
    val all = listed.orEmpty()
    val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
    val found = all.filter { container ->
        val text = "${container.name} ${container.image} ${container.project.orEmpty()} ${container.ports.joinToString(" ")}".lowercase()
        (shown == Shown.All || container.isUp == (shown == Shown.Running)) && words.all { it in text }
    }
    val groups = found.groupBy { it.project }.toSortedMap(compareBy({ it == null }, { it?.lowercase() }, { it }))
    val menu = if (!open || ready == null) emptyList() else buildList {
        add(MenuEntry(R.string.storage, R.drawable.ic_archive) { containers.show(Containers.Place.Storage) })
        // Every user has containers of their own there, and root has others.
        if (containers.sudo) add(MenuEntry(R.string.without_sudo, R.drawable.ic_shield) { containers.look(asRoot = false) })
        else if (ready.tool == ContainerTool.PODMAN) add(MenuEntry(R.string.use_sudo, R.drawable.ic_shield) { containers.look(asRoot = true) })
    }
    ContainerScaffold(stringResource(R.string.containers), containers, onBack, menu) {
        item { HostHeader(containers, ready) }
        val refused = access.takeIf { open && ready == null }
        if (refused != null) {
            item { Refusal(refused, containers) }
        } else if (listed == null) {
            if (status !is Tab.Status.Ended) {
                item {
                    Waiting(if (open) stringResource(R.string.looking_for_docker) else stringResource(R.string.connecting, containers.host.hostname))
                }
            }
        } else if (all.isEmpty()) {
            item { EmptyState(R.string.no_containers, R.string.no_containers_text) { Picture(R.drawable.ic_container) } }
        } else {
            item { SearchField(query) { query = it } }
            item {
                val up = all.count { it.isUp }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Space.page),
                    Arrangement.spacedBy(Space.small),
                ) {
                    val chip = @Composable { which: Shown, name: String -> FilterChip(shown == which, { shown = which }, { Text(name) }) }
                    chip(Shown.All, stringResource(R.string.all_containers, all.size))
                    chip(Shown.Running, stringResource(R.string.running_containers, up))
                    chip(Shown.Stopped, stringResource(R.string.stopped_containers, all.size - up))
                }
            }
            if (found.isEmpty()) {
                item { EmptyState(R.string.nothing_found, R.string.no_such_container_text) { Picture(R.drawable.ic_container) } }
            }
            groups.forEach { (project, members) ->
                if (project != null || groups.size > 1) {
                    item("project $project") {
                        ProjectHeader(project, open) { containers.showLogs(project.orEmpty(), all.filter { it.project == project }) }
                    }
                }
                rows(members, { it.id }) { container, shape ->
                    ContainerRow(
                        container, shape, containers.loadOf(container, loads),
                        actions = if (open) containerActions(container, containers, model) { removing = container } else emptyList(),
                    ) { containers.show(Containers.Place.One(container.id)) }
                }
            }
        }
    }
    removing?.let { RemoveDialog(it, containers) { removing = null } }
}

@Composable
private fun HostHeader(containers: Containers, ready: ContainerAccess.Ready?) = Row(
    Modifier.padding(horizontal = Space.page, vertical = Space.small), Arrangement.spacedBy(Space.gap), Alignment.CenterVertically,
) {
    HostIcon(containers.host)
    Column {
        Text(containers.host.label, style = MaterialTheme.typography.titleLarge)
        val tool = ready?.let { (if (it.tool == ContainerTool.DOCKER) "Docker" else "Podman") + if (containers.sudo) " · sudo" else "" }
        Hint(listOfNotNull(tool, address(containers.host)).joinToString(" · "))
    }
}

@Composable
private fun Waiting(text: String) =
    Row(Modifier.padding(Space.page), Arrangement.spacedBy(Space.gap), Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        Text(text)
    }

/** Why there is no list, and what can be done about it. */
@Composable
private fun Refusal(access: ContainerAccess, containers: Containers) {
    val (title, text, reason) = when (access) {
        is ContainerAccess.NotRunning -> Triple(R.string.docker_stopped, R.string.docker_stopped_text, access.reason)
        is ContainerAccess.NotAllowed -> Triple(R.string.docker_forbidden, R.string.docker_forbidden_text, access.reason)
        is ContainerAccess.SudoRefused -> Triple(R.string.sudo_refused, R.string.sudo_refused_text, access.reason)
        else -> Triple(R.string.no_docker, R.string.no_docker_text, null)
    }
    Column(Modifier.fillMaxWidth().padding(bottom = Space.page), horizontalAlignment = Alignment.CenterHorizontally) {
        EmptyState(title, text) { Picture(R.drawable.ic_container) }
        Row(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
            if (access is ContainerAccess.NotAllowed) {
                SideButton(R.string.use_sudo, R.drawable.ic_shield) { containers.look(asRoot = true) }
            }
            // The first look is always without it.
            SideButton(R.string.look_again, R.drawable.ic_refresh) { containers.look(asRoot = false) }
        }
        reason?.ifBlank { null }?.let {
            SelectionContainer(Modifier.padding(Space.page).padding(top = Space.gap)) {
                Text(
                    it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ProjectHeader(project: String?, enabled: Boolean, onLogs: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(start = Space.page, end = Space.small, top = Space.small).heightIn(min = 48.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    SectionLabel(project ?: stringResource(R.string.other_containers), Modifier.weight(1f))
    if (project != null) {
        IconButton(onLogs, enabled = enabled) { Glyph(R.drawable.ic_logs, stringResource(R.string.logs_of, project), 22.dp) }
    }
}

@Composable
private fun StateTile(container: Container) {
    val colors = MaterialTheme.colorScheme
    when {
        container.health == ContainerHealth.UNHEALTHY || container.state == ContainerState.RESTARTING ->
            IconTile(R.drawable.ic_container, colors.errorContainer, colors.onErrorContainer)
        container.state == ContainerState.PAUSED || container.health == ContainerHealth.STARTING ->
            IconTile(R.drawable.ic_container, colors.tertiaryContainer, colors.onTertiaryContainer)
        container.state == ContainerState.RUNNING ->
            IconTile(R.drawable.ic_container, colors.primaryContainer, colors.onPrimaryContainer)
        else -> IconTile(R.drawable.ic_container, colors.surfaceContainerHighest, colors.onSurfaceVariant)
    }
}

@Composable
private fun healthName(health: ContainerHealth) = stringResource(
    when (health) {
        ContainerHealth.HEALTHY -> R.string.healthy
        ContainerHealth.UNHEALTHY -> R.string.unhealthy
        ContainerHealth.STARTING -> R.string.health_starting
    },
)

@Composable
private fun loadText(load: ContainerLoad): String {
    val context = LocalContext.current
    val memory = load.memory?.let { Formatter.formatShortFileSize(context, it.toLong().coerceAtLeast(0)) }
    return stringResource(R.string.container_load, load.cpuPercent?.let { "%.1f %%".format(it) } ?: "–", memory ?: "–")
}

@Composable
private fun ContainerRow(
    container: Container,
    shape: androidx.compose.ui.graphics.Shape,
    load: ContainerLoad?,
    actions: List<MenuEntry>,
    onOpen: () -> Unit,
) = ItemRow(
    container.name,
    shape,
    icon = { StateTile(container) },
    onClick = onOpen,
    trailing = if (actions.isEmpty()) null else {
        { MoreMenu(actions, stringResource(R.string.actions_for, container.name)) }
    },
) {
    val colors = MaterialTheme.colorScheme
    Text(container.image, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    Text(
        container.status,
        color = if (container.health == ContainerHealth.UNHEALTHY) colors.error else colors.onSurfaceVariant,
        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
    )
    val facts = listOfNotNull(load?.let { loadText(it) }, container.ports.joinToString().ifEmpty { null })
    if (facts.isNotEmpty()) {
        Text(facts.joinToString("  ·  "), color = colors.primary, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
}

private fun containerActions(container: Container, containers: Containers, model: AppModel, onRemove: () -> Unit) = buildList {
    fun act(@StringRes name: Int, @DrawableRes icon: Int, action: ContainerAction) =
        add(MenuEntry(name, icon) { containers.act(container, action) })
    add(MenuEntry(R.string.logs, R.drawable.ic_logs) { containers.showLogs(container.name, listOf(container)) })
    if (container.state == ContainerState.RUNNING) {
        add(MenuEntry(R.string.open_shell, R.drawable.ic_terminal) { openShell(container, containers, model) })
    }
    if (container.isUp) {
        act(R.string.stop, R.drawable.ic_stop, ContainerAction.Stop)
        act(R.string.restart, R.drawable.ic_refresh, ContainerAction.Restart)
        if (container.state == ContainerState.PAUSED) act(R.string.unpause, R.drawable.ic_play, ContainerAction.Unpause)
        else act(R.string.pause, R.drawable.ic_pause, ContainerAction.Pause)
    } else {
        act(R.string.start, R.drawable.ic_play, ContainerAction.Start)
    }
    add(MenuEntry(R.string.remove, R.drawable.ic_delete, isDanger = true, act = onRemove))
}

/** A box to tick, with its words. */
@Composable
private fun Tick(text: String, on: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Checkbox, onValueChange = onChange),
    Arrangement.spacedBy(Space.gap),
    Alignment.CenterVertically,
) {
    Checkbox(on, null)
    Text(text)
}

@Composable
private fun Question(title: String, action: String, onClose: () -> Unit, ready: Boolean = true, onYes: () -> Unit, text: @Composable ColumnScope.() -> Unit) =
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(Space.small), content = text) },
        confirmButton = {
            TextButton(
                {
                    onClose()
                    onYes()
                },
                enabled = ready,
            ) { Text(action, color = if (ready) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline) }
        },
        dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
    )

@Composable
private fun RemoveDialog(container: Container, containers: Containers, onClose: () -> Unit) {
    var force by remember { mutableStateOf(false) }
    var volumes by remember { mutableStateOf(false) }
    Question(
        stringResource(R.string.remove_container, container.name), stringResource(R.string.remove), onClose,
        // Docker would refuse it otherwise.
        ready = force || !container.isUp,
        onYes = { containers.act(container, ContainerAction.Remove(force, volumes)) },
    ) {
        Text(stringResource(R.string.remove_container_text))
        if (container.isUp) Tick(stringResource(R.string.remove_running), force) { force = it }
        Tick(stringResource(R.string.remove_volumes_too), volumes) { volumes = it }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContainerPage(container: Container, containers: Containers, model: AppModel, onBack: () -> Unit) {
    val status by containers.status.collectAsStateWithLifecycle()
    val loads by containers.loads.collectAsStateWithLifecycle()
    val told by containers.details.collectAsStateWithLifecycle()
    val busy by containers.busy.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf(false) }
    val seen = remember(container.id) { mutableStateSetOf<String>() }
    val details = told?.takeIf { it.first == container.id }?.second
    val open = status == Tab.Status.Open
    val free = open && container.id !in busy
    ContainerScaffold(container.name, containers, onBack) {
        item {
            Row(
                Modifier.padding(horizontal = Space.page, vertical = Space.small), Arrangement.spacedBy(Space.gap), Alignment.CenterVertically,
            ) {
                StateTile(container)
                Column {
                    Text(container.status, style = MaterialTheme.typography.titleMedium)
                    Hint(listOfNotNull(container.project, container.health?.let { healthName(it) }, containers.host.label).joinToString(" · "))
                }
            }
        }
        item {
            FlowRow(
                Modifier.padding(horizontal = Space.page), Arrangement.spacedBy(Space.small),
            ) {
                SideButton(R.string.logs, R.drawable.ic_logs, open) { containers.showLogs(container.name, listOf(container)) }
                // The rest of its menu, but for the last one, which is below.
                containerActions(container, containers, model) {}.drop(1).dropLast(1).forEach { SideButton(it.name, it.icon, free, it.act) }
            }
        }
        containers.loadOf(container, loads)?.let { load ->
            section(R.string.right_now) { Text(loadText(load), style = MaterialTheme.typography.titleMedium) }
        }
        if (details == null) {
            if (open) item { Waiting(stringResource(R.string.connecting, containers.host.hostname)) }
        } else {
            details(details, seen, model)
        }
        item { Box(Modifier.padding(Space.page)) { DangerButton(R.string.remove, free, R.drawable.ic_delete) { removing = true } } }
    }
    if (removing) RemoveDialog(container, containers) { removing = false }
}

private fun LazyListScope.section(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) =
    item { Box(Modifier.padding(horizontal = Space.page).padding(top = Space.gap)) { FormSection(title, content) } }

@Composable
private fun Fact(@StringRes name: Int, value: String, isCode: Boolean = false) = Fact(stringResource(name), value, isCode)

@Composable
private fun Fact(name: String, value: String, isCode: Boolean = false) = Column {
    Text(name, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    SelectionContainer {
        Text(
            value, fontFamily = if (isCode) FontFamily.Monospace else null, maxLines = 12, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

private fun LazyListScope.details(it: ContainerDetails, seen: MutableSet<String>, model: AppModel) {
    section(R.string.about_container) {
        val context = LocalContext.current
        val time = { at: Long -> DateUtils.formatDateTime(context, at, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR) }
        Fact(R.string.image, it.image)
        if (it.command.isNotEmpty()) Fact(R.string.command, it.command, isCode = true)
        it.created?.let { at -> Fact(R.string.created, time(at)) }
        it.started?.let { at -> Fact(R.string.started, time(at)) }
        it.exitCode?.let { code -> Fact(R.string.exit_code, code.toString()) }
        val policy = when (it.restartPolicy) {
            "no" -> stringResource(R.string.restart_no)
            "always" -> stringResource(R.string.restart_always)
            "unless-stopped" -> stringResource(R.string.restart_unless_stopped)
            "on-failure" -> stringResource(R.string.restart_on_failure)
            else -> it.restartPolicy
        }
        Fact(R.string.restart_policy, if (it.restarts > 0u) "$policy (${it.restarts}×)" else policy)
    }
    if (it.ports.isNotEmpty()) section(R.string.ports) { it.ports.forEach { port -> Text(port, style = MaterialTheme.typography.bodyMedium) } }
    if (it.networks.isNotEmpty()) section(R.string.networks) { it.networks.forEach { net -> Fact(net.name, net.address ?: "–") } }
    if (it.mounts.isNotEmpty()) {
        section(R.string.mounts) {
            it.mounts.forEach { mount ->
                Fact(mount.target, if (mount.writable) mount.source else stringResource(R.string.read_only, mount.source))
            }
        }
    }
    if (it.environment.isNotEmpty()) {
        section(R.string.environment) {
            Hint(stringResource(R.string.environment_hidden))
            it.environment.forEach { (name, value) ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { if (name in seen) seen -= name else seen += name },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(name, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                        if (name in seen) {
                            Text(
                                value, color = MaterialTheme.colorScheme.primary, fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    if (name in seen) {
                        IconButton({ model.copy(value) }) { Glyph(R.drawable.ic_copy, stringResource(R.string.copy), 20.dp) }
                    } else {
                        Glyph(R.drawable.ic_eye, stringResource(R.string.value_hidden), 20.dp, MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private sealed interface Removing {
    data class Image(val image: ContainerImage) : Removing
    data class Volumes(val names: List<String>) : Removing
    data object Images : Removing
}

@Composable
private fun StoragePage(containers: Containers, onBack: () -> Unit) {
    val storage by containers.storage.collectAsStateWithLifecycle()
    val busy by containers.busy.collectAsStateWithLifecycle()
    val status by containers.status.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf<Removing?>(null) }
    val free = status == Tab.Status.Open && Containers.STORAGE !in busy
    val again = listOf(MenuEntry(R.string.look_again, R.drawable.ic_refresh) { containers.loadStorage() })
    ContainerScaffold(stringResource(R.string.storage), containers, onBack, if (free) again else emptyList()) {
        val now = storage
        if (now == null) {
            if (!free) item { Waiting(stringResource(R.string.measuring)) }
            return@ContainerScaffold
        }
        label { stringResource(R.string.images) }
        if (now.images.isEmpty()) item { Box(Modifier.padding(horizontal = Space.page)) { Hint(stringResource(R.string.no_images)) } }
        rows(now.images, { "image ${it.reference}" }) { image, shape ->
            ItemRow(
                image.name ?: stringResource(R.string.untagged_image),
                shape,
                trailing = removeButton(image.used == false, free, image.name ?: image.reference) { removing = Removing.Image(image) },
            ) { Text(listOfNotNull(image.size, image.age.ifEmpty { null }, image.used?.let { usedName(it) }).joinToString(" · ")) }
        }
        if (now.images.any { it.used == false }) {
            item { StorageButton(R.string.remove_unused_images, free) { removing = Removing.Images } }
        }
        label { stringResource(R.string.volumes) }
        if (now.volumes.isEmpty()) item { Box(Modifier.padding(horizontal = Space.page)) { Hint(stringResource(R.string.no_volumes)) } }
        rows(now.volumes, { "volume ${it.name}" }) { volume, shape ->
            ItemRow(
                volume.name,
                shape,
                trailing = removeButton(!volume.used, free, volume.name) { removing = Removing.Volumes(listOf(volume.name)) },
            ) { Text(listOfNotNull(volume.size, usedName(volume.used)).joinToString(" · ")) }
        }
        val unused = now.volumes.filter { !it.used }.map(ContainerVolume::name)
        if (unused.isNotEmpty()) {
            item { StorageButton(R.string.remove_unused_volumes, free) { removing = Removing.Volumes(unused) } }
        }
    }
    val close = { removing = null }
    when (val what = removing) {
        null -> Unit
        is Removing.Image -> Question(
            stringResource(R.string.remove_image), stringResource(R.string.remove), close,
            onYes = { containers.removeImage(what.image.reference) },
        ) {
            Text(what.image.name ?: what.image.reference)
            Text(stringResource(R.string.remove_unused_images_text))
        }
        is Removing.Volumes -> Question(
            stringResource(R.string.remove_unused_volumes), stringResource(R.string.remove), close,
            onYes = { containers.removeVolumes(what.names) },
        ) {
            Text(stringResource(R.string.remove_volumes_text))
            Text(what.names.joinToString("\n"), fontFamily = FontFamily.Monospace)
        }
        Removing.Images -> {
            var untagged by remember { mutableStateOf(false) }
            Question(
                stringResource(R.string.remove_unused_images), stringResource(R.string.remove), close,
                onYes = { containers.pruneImages(all = !untagged) },
            ) {
                Text(stringResource(R.string.remove_unused_images_text))
                Tick(stringResource(R.string.only_untagged), untagged) { untagged = it }
            }
        }
    }
}

@Composable
private fun usedName(used: Boolean) = stringResource(if (used) R.string.in_use else R.string.unused)

private fun removeButton(shown: Boolean, enabled: Boolean, name: String, onClick: () -> Unit): @Composable (() -> Unit)? =
    if (!shown) null else {
        {
            IconButton(onClick, enabled = enabled) {
                Glyph(R.drawable.ic_delete, stringResource(R.string.remove_container, name), 22.dp)
            }
        }
    }

@Composable
private fun StorageButton(@StringRes name: Int, enabled: Boolean, onClick: () -> Unit) =
    Box(Modifier.padding(horizontal = Space.page, vertical = Space.small)) { SideButton(name, R.drawable.ic_delete, enabled, onClick) }
