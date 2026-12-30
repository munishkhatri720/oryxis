package dev.oryxisandroid

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostAuth
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.HostProtocol

@Composable
fun Hosts(ui: UiState, model: AppModel, closed: MutableSet<String>) {
    var query by rememberSaveable { mutableStateOf("") }
    // By its id: it may be edited or deleted elsewhere while its menu is open.
    var chosen by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<Host?>(null) }
    val hosts = ui.library.hosts
    val found = remember(hosts, query) {
        val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
        hosts.filter { host ->
            val parts = listOf(host.label, host.hostname, host.username, host.group, host.options.notes) + host.options.tags
            val text = parts.filterNotNull().joinToString(" ").lowercase()
            words.all { it in text }
        }.groupBy { it.group.orEmpty() }.toSortedMap(String.CASE_INSENSITIVE_ORDER.then(naturalOrder()))
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = Space.button)) {
        if (hosts.isNotEmpty()) item { SearchField(query) { query = it } }
        ui.copies?.let { item { BackupWarning(it, model) } }
        if (hosts.isEmpty()) {
            item {
                val add = stringResource(R.string.add_host)
                EmptyState(R.string.no_hosts, R.string.no_hosts_text, add, { model.show(Page.EditHost(null)) }) { ServerPicture() }
            }
        } else if (found.isEmpty()) {
            item { EmptyState(R.string.nothing_found, R.string.nothing_found_text) { Picture(R.drawable.ic_server) } }
        }
        if (query.isBlank() && hosts.size > 6) {
            val recent = hosts.filter { it.lastUsed != null && it.supported }.sortedByDescending { it.lastUsed }.take(3)
            if (recent.isNotEmpty()) {
                label { stringResource(R.string.recent) }
                rows(recent, { "recent ${it.id}" }) { host, shape -> HostRow(host, shape, ui, model) { chosen = host.id } }
                // The groups have their own headings.
                if ("" in found) label { stringResource(R.string.hosts) }
            }
        }
        found.forEach { (group, members) ->
            // Whoever searches wants to see what was found.
            val open = query.isNotBlank() || group !in closed
            if (group.isNotEmpty()) {
                item(key = "group $group") {
                    GroupHeader(group, members.size, open, Modifier.animateItem()) {
                        if (group in closed) closed -= group else closed += group
                    }
                }
            }
            if (open || group.isEmpty()) {
                rows(members, { it.id }) { host, shape -> HostRow(host, shape, ui, model) { chosen = host.id } }
            }
        }
    }
    hosts.find { it.id == chosen }?.let { host ->
        HostSheet(host, hostActions(host, ui, model) { deleting = host }) { chosen = null }
    }
    deleting?.let { host ->
        ConfirmDelete(host.label, { deleting = null }) {
            deleting = null
            model.delete(host)
        }
    }
}

/** What can be done with a host, from the top of its menu down. */
private fun hostActions(host: Host, ui: UiState, model: AppModel, onDelete: () -> Unit): List<MenuEntry> = buildList {
    if (host.desktop != null) return desktopActions(host, model, onDelete)
    // The editor knows nothing of the others.
    if (!host.supported) return@buildList
    ui.tabs.lastOrNull { it.host.id == host.id && it.status.value == Tab.Status.Open }?.let { tab ->
        add(MenuEntry(R.string.back_to_shell, R.drawable.ic_session) { model.show(tab) })
    }
    add(MenuEntry(R.string.connect, R.drawable.ic_terminal) { model.connect(host) })
    if (host.protocol.overSsh) {
        add(MenuEntry(R.string.files, R.drawable.ic_folder) { model.browse(host) })
        add(MenuEntry(R.string.monitor, R.drawable.ic_monitor) { model.monitor(host) })
        add(MenuEntry(R.string.containers, R.drawable.ic_container) { model.containers(host) })
        add(MenuEntry(R.string.share_service, R.drawable.ic_globe) { model.share(host) })
    }
    add(MenuEntry(R.string.edit, R.drawable.ic_edit) { model.show(Page.EditHost(host)) })
    add(MenuEntry(R.string.duplicate, R.drawable.ic_copy) { model.show(Page.EditHost(null, copyOf = host)) })
    add(MenuEntry(R.string.delete, R.drawable.ic_delete, isDanger = true, act = onDelete))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HostSheet(host: Host, actions: List<MenuEntry>, onClose: () -> Unit) = ModalBottomSheet(onClose) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = Space.gap)) {
        Row(
            Modifier.padding(horizontal = 24.dp).padding(bottom = Space.gap),
            Arrangement.spacedBy(Space.page),
            Alignment.CenterVertically,
        ) {
            HostIcon(host)
            Column {
                Text(host.label, style = MaterialTheme.typography.titleLarge)
                Quiet { Text(address(host)) }
            }
        }
        val about = listOfNotNull(host.options.tags.joinToString { "#$it" }.ifEmpty { null }, host.options.notes)
        if (about.isNotEmpty()) {
            Text(
                about.joinToString("\n"), Modifier.padding(horizontal = 24.dp).padding(bottom = Space.gap),
                maxLines = 8, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
            )
        }
        HorizontalDivider()
        actions.forEach { entry ->
            val color = MaterialTheme.colorScheme.run { if (entry.isDanger) error else onSurface }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) {
                        onClose()
                        entry.act()
                    }
                    .heightIn(min = 54.dp)
                    .padding(horizontal = 34.dp),
                Arrangement.spacedBy(26.dp),
                Alignment.CenterVertically,
            ) {
                Glyph(entry.icon, tint = if (entry.isDanger) color else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(entry.name), color = color, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
fun SearchField(query: String, hint: String = stringResource(R.string.search), onChange: (String) -> Unit) = TextField(
    query,
    onChange,
    Modifier.fillMaxWidth().padding(horizontal = Space.page).padding(top = 4.dp, bottom = Space.small),
    placeholder = { Text(hint) },
    leadingIcon = { Icon(Icons.Filled.Search, null) },
    trailingIcon = if (query.isEmpty()) null else {
        { IconButton({ onChange("") }) { Icon(Icons.Filled.Close, stringResource(R.string.clear_search)) } }
    },
    singleLine = true,
    shape = CircleShape,
    colors = MaterialTheme.colorScheme.run {
        TextFieldDefaults.colors(
            focusedContainerColor = surfaceContainerHigh, unfocusedContainerColor = surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
        )
    },
)

/** A group of hosts, folded up or open. */
@Composable
private fun GroupHeader(name: String, count: Int, open: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val turn by animateFloatAsState(if (open) 0f else -90f)
    val state = stringResource(if (open) R.string.is_open else R.string.is_closed)
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = Space.small)
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onClick)
            .semantics {
                heading()
                stateDescription = state
            }
            .heightIn(min = 48.dp)
            .padding(horizontal = Space.gap),
        Arrangement.spacedBy(Space.small),
        Alignment.CenterVertically,
    ) {
        Text(
            name, Modifier.weight(1f), MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleSmall,
        )
        Text(count.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        Icon(Icons.Filled.KeyboardArrowDown, null, Modifier.rotate(turn), MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** `user@address`, and the port when it is an unusual one. */
fun address(host: Host) = buildString {
    protocolLabel(host)?.let { append(it).append(" · ") }
    host.username?.let { append(it).append('@') }
    append(host.hostname)
    if (host.port.toInt() != usualPort(host.protocol, host.telnet)) append(':').append(host.port.toInt())
}

@Composable
private fun HostRow(host: Host, shape: Shape, ui: UiState, model: AppModel, onMore: () -> Unit) = ItemRow(
    host.label,
    shape,
    icon = { HostIconWithDot(host, ui.tabs) },
    enabled = usable(host),
    onLongClick = if (usable(host)) onMore else null,
    onClick = { if (host.desktop != null) model.openDesktop(host) else model.connect(host) },
    trailing = if (!usable(host)) null else {
        { IconButton(onMore) { Icon(Icons.Filled.MoreVert, stringResource(R.string.actions_for, host.label)) } }
    },
) {
    Text(
        host.desktop?.let { desktopAddress(host, it) } ?: if (host.supported) address(host) else stringResource(R.string.unsupported),
        maxLines = 2, overflow = TextOverflow.Ellipsis,
    )
}

/** The host's logo, with a dot while a shell is open on it. */
@Composable
private fun HostIconWithDot(host: Host, tabs: List<Tab>) = Box {
    HostIcon(host)
    var connected = false
    for (tab in tabs) if (tab.host.id == host.id) {
        key(tab) {
            val status by tab.status.collectAsStateWithLifecycle()
            if (status == Tab.Status.Open) connected = true
        }
    }
    if (connected) {
        val name = stringResource(R.string.connected)
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .offset(4.dp, 4.dp)
                .size(16.dp)
                // A ring of the row's own colour around it.
                .background(MaterialTheme.colorScheme.surfaceContainerLow, CircleShape)
                .padding(3.dp)
                .background(MaterialTheme.colorScheme.primary, CircleShape)
                .semantics { contentDescription = name },
        )
    }
}

/** Two servers and the window of a shell: there is nothing here yet. */
@Composable
private fun ServerPicture() {
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.size(208.dp, 148.dp)) {
        val u = size.width / 208
        fun box(x: Float, y: Float, w: Float, h: Float, round: Float, fill: Color, edge: Color) {
            val corner = CornerRadius(round * u)
            drawRoundRect(fill, Offset(x * u, y * u), Size(w * u, h * u), corner)
            drawRoundRect(edge, Offset(x * u, y * u), Size(w * u, h * u), corner, style = Stroke(1.5f * u))
        }
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, color: Color, width: Float) =
            drawLine(color, Offset(x1 * u, y1 * u), Offset(x2 * u, y2 * u), width * u, StrokeCap.Round)
        fun dot(x: Float, y: Float, color: Color, r: Float = 3f) = drawCircle(color, r * u, Offset(x * u, y * u))

        drawOval(colors.primaryContainer.copy(alpha = 0.35f), Offset(14 * u, 8 * u), Size(180 * u, 138 * u))
        for (y in listOf(94f, 119f)) {
            box(38f, y, 132f, 21f, 6f, colors.surfaceContainerHigh, colors.outlineVariant)
            dot(50f, y + 10.5f, colors.primary)
            dot(60f, y + 10.5f, if (y < 100f) colors.primary else colors.tertiary)
            line(122f, y + 10.5f, 158f, y + 10.5f, colors.outline, 2.5f)
        }
        box(56f, 16f, 112f, 72f, 10f, colors.surfaceContainerLow, colors.primary.copy(alpha = 0.6f))
        for (x in listOf(67f, 76f, 85f)) dot(x, 27f, colors.outlineVariant, 2.6f)
        line(57f, 37f, 167f, 37f, colors.outlineVariant, 1.2f)
        line(74f, 49f, 85f, 58f, colors.primary, 5f)
        line(85f, 58f, 74f, 67f, colors.primary, 5f)
        line(94f, 70f, 114f, 70f, colors.onSurfaceVariant, 5f)
        dot(186f, 40f, colors.primary, 3f)
        dot(26f, 66f, colors.tertiary, 4f)
        dot(180f, 74f, colors.outlineVariant, 3f)
    }
}

@Composable
fun EditHost(host: Host?, ui: UiState, model: AppModel, onBack: () -> Unit, copyOf: Host? = null) {
    val library = ui.library
    // What the form starts with.
    val from = host ?: copyOf
    val copied = copyOf?.let { stringResource(R.string.copy_of, it.label) }
    var label by remember { mutableStateOf(copied ?: host?.label.orEmpty()) }
    var address by remember { mutableStateOf(from?.hostname.orEmpty()) }
    var port by remember { mutableStateOf((from?.port ?: 22u).toString()) }
    var protocol by remember { mutableStateOf(ProtocolChoice(from)) }
    var username by remember { mutableStateOf(from?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var hasPassword by remember { mutableStateOf(host?.hasPassword == true) }
    var key by remember { mutableStateOf(from?.keyId) }
    var identity by remember { mutableStateOf(from?.identityId) }
    var group by remember { mutableStateOf(from?.group.orEmpty()) }
    var jumps by remember { mutableStateOf(from?.jumpHosts.orEmpty()) }
    val options = rememberOptions(host, copyOf)
    var addingKey by remember { mutableStateOf<Page?>(null) }
    if (addingKey != null) {
        AddKey(addingKey!!, ui, model, { addingKey = null }) { key = it }
        return
    }
    val portNumber = port.toUShortOrNull()?.takeIf { it > 0u }

    Form(
        if (host == null) R.string.new_host else R.string.edit_host,
        ui,
        onBack,
        stringResource(R.string.save),
        ready = address.isNotBlank() && portNumber != null && options.isReady,
        onDone = {
            // A host keeps the method it came with, until it is given a
            // login that method would ignore.
            val given = key != from?.keyId || password.isNotEmpty()
            model.save(
                HostDraft(
                    id = host?.id,
                    label = label,
                    hostname = address,
                    port = portNumber ?: 22u,
                    username = username,
                    auth = if (from == null || given) HostAuth.AUTO else from.auth,
                    password = password.ifEmpty { if (host?.hasPassword == true && !hasPassword) "" else null },
                    keyId = key,
                    identityId = identity,
                    group = group,
                    jumpHosts = jumps,
                    options = options.options(),
                    proxyPassword = options.password,
                    protocol = protocol.protocol,
                    mosh = protocol.mosh,
                    telnet = protocol.telnet,
                ),
            )
        },
    ) {
        if (host == null && copyOf == null) {
            SideButton(R.string.new_desktop_instead, R.drawable.ic_desktop) { model.show(Page.EditDesktop(null)) }
        }
        FormSection(R.string.server) {
            ProtocolOptions(protocol, port, { port = it }) { protocol = it }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
                Field(
                    stringResource(R.string.address), address, keyboard = KeyboardType.Uri, modifier = Modifier.weight(1f),
                ) { address = it }
                Field(
                    stringResource(R.string.port), port, keyboard = KeyboardType.Number, modifier = Modifier.width(96.dp),
                ) { port = it }
            }
            if (portNumber == null) Note(stringResource(R.string.bad_port), isError = true)
            Field(stringResource(R.string.name), label) { label = it }
            Field(stringResource(R.string.group), group) { group = it }
            val suggested = library.groups.filter { it.contains(group, ignoreCase = true) && it != group }.take(4)
            if (suggested.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
                    suggested.forEach { SuggestionChip({ group = it }, { Text(it) }) }
                }
            }
        }
        FormSection(R.string.login) {
            if (library.identities.isNotEmpty() || identity != null) {
                Choice(
                    stringResource(R.string.identity),
                    library.identities.find { it.id == identity },
                    library.identities,
                    { it.label },
                    stringResource(R.string.none),
                ) { identity = it?.id }
            }
            // An identity brings its own login.
            if (identity == null) {
                Field(stringResource(R.string.username), username) { username = it }
                Field(
                    stringResource(if (hasPassword) R.string.saved_password else R.string.password), password, secret = true,
                    help = when {
                        hasPassword -> null
                        protocol.protocol.overSsh -> stringResource(R.string.ask_password)
                        else -> stringResource(R.string.ask_password_telnet)
                    },
                ) { password = it }
                if (hasPassword) TextButton({ hasPassword = false }) { Text(stringResource(R.string.forget_password)) }
                if (copyOf?.hasPassword == true) Note(stringResource(R.string.password_not_copied))
                if (protocol.protocol.overSsh) KeyChoice(key, ui, model, { addingKey = it }) { key = it }
            }
        }
        Advanced(open = jumps.isNotEmpty() || protocol.hasMoshSettings) {
            if (protocol.protocol == HostProtocol.MOSH) MoshOptions(protocol.mosh) { protocol = protocol.copy(mosh = it) }
            MoreOptions(options, ui, protocol.protocol.overSsh)
            if (protocol.protocol.overSsh) {
                Text(stringResource(R.string.jump_hosts), Modifier.padding(top = Space.small), style = MaterialTheme.typography.titleSmall)
                Hint(stringResource(R.string.jump_hosts_text))
                jumps.forEach { id ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val name = library.hosts.find { it.id == id }?.label ?: stringResource(R.string.missing_host)
                        Text(name, Modifier.weight(1f))
                        IconButton({ jumps = jumps - id }) { Icon(Icons.Filled.Close, stringResource(R.string.delete)) }
                    }
                }
                val others = library.hosts.filter { it.protocol.overSsh && it.id != host?.id && it.id !in jumps }
                if (others.isNotEmpty()) {
                    Choice(stringResource(R.string.add_jump_host), null, others, { it.label }) { hop ->
                        if (hop != null) jumps = jumps + hop.id
                    }
                }
            }
        }
        if (host != null) DeleteButton(host.label, !ui.busy) { model.delete(host) }
    }
}
