package dev.oryxisandroid

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostAuth
import uniffi.oryxis_mobile.HostDraft

fun LazyListScope.header(text: @Composable () -> String) = item {
    Text(
        text(),
        Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLarge,
    )
}

@Composable
fun Hosts(ui: UiState, model: AppModel) {
    var query by rememberSaveable { mutableStateOf("") }
    val hosts = ui.library.hosts
    val found = remember(hosts, query) {
        val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
        hosts.filter { host ->
            val text = listOfNotNull(host.label, host.hostname, host.username, host.group).joinToString(" ").lowercase()
            words.all { it in text }
        }.groupBy { it.group.orEmpty() }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
    }
    LazyColumn {
        ui.copies?.let { item { BackupWarning(it, model) } }
        if (ui.tabs.isNotEmpty() || ui.browsers.isNotEmpty()) {
            header { stringResource(R.string.open_sessions) }
            items(ui.tabs) { tab ->
                val status by tab.status.collectAsStateWithLifecycle()
                SessionRow(tab.host, status, R.drawable.ic_terminal, { model.show(tab) }) { model.close(tab) }
            }
            items(ui.browsers) { browser ->
                val status by browser.status.collectAsStateWithLifecycle()
                SessionRow(browser.host, status, R.drawable.ic_folder, { model.show(Page.Files(browser)) }) {
                    model.close(browser)
                }
            }
        }
        if (hosts.isEmpty()) {
            item { Text(stringResource(R.string.no_hosts), Modifier.padding(16.dp)) }
        } else {
            item {
                OutlinedTextField(
                    query,
                    { query = it },
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    placeholder = { Text(stringResource(R.string.search)) },
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    singleLine = true,
                )
            }
        }
        found.forEach { (group, members) ->
            if (group.isNotEmpty()) header { group }
            items(members, key = { it.id }) { HostRow(it, model) }
        }
    }
}

@Composable
private fun SessionRow(host: Host, status: Tab.Status, icon: Int, onOpen: () -> Unit, onClose: () -> Unit) = ListItem(
    headlineContent = { Text(host.label) },
    supportingContent = {
        when (status) {
            Tab.Status.Connecting -> Text(stringResource(R.string.connecting, host.hostname))
            Tab.Status.Open -> Text(address(host))
            is Tab.Status.Ended -> Text(status.error ?: stringResource(R.string.session_ended))
        }
    },
    leadingContent = { Icon(painterResource(icon), null) },
    trailingContent = { IconButton(onClose) { Icon(Icons.Filled.Close, stringResource(R.string.close)) } },
    modifier = Modifier.clickable(onClick = onOpen),
)

private fun address(host: Host) = buildString {
    protocolLabel(host)?.let { append(it).append(" · ") }
    host.username?.let { append(it).append('@') }
    append(host.hostname)
    if (host.port.toInt() != usualPort(host.protocol, host.telnet)) append(':').append(host.port.toInt())
}

@Composable
private fun HostRow(host: Host, model: AppModel) = ListItem(
    headlineContent = { Text(host.label) },
    supportingContent = {
        Text(if (host.supported) address(host) else stringResource(R.string.unsupported))
    },
    leadingContent = { HostIcon(host) },
    trailingContent = {
        // The editor knows nothing of the others.
        if (host.supported) {
            Row {
                if (host.protocol.overSsh) {
                    IconButton({ model.browse(host) }) {
                        Icon(painterResource(R.drawable.ic_folder), stringResource(R.string.files))
                    }
                }
                IconButton({ model.show(Page.EditHost(host)) }) {
                    Icon(Icons.Filled.Edit, stringResource(R.string.edit))
                }
            }
        }
    },
    modifier = Modifier.clickable(enabled = host.supported) { model.connect(host) },
)

@Composable
fun EditHost(host: Host?, ui: UiState, model: AppModel, onBack: () -> Unit) {
    val library = ui.library
    var label by remember { mutableStateOf(host?.label.orEmpty()) }
    var address by remember { mutableStateOf(host?.hostname.orEmpty()) }
    var port by remember { mutableStateOf((host?.port ?: 22u).toString()) }
    var protocol by remember { mutableStateOf(ProtocolChoice(host)) }
    var username by remember { mutableStateOf(host?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var hasPassword by remember { mutableStateOf(host?.hasPassword == true) }
    var key by remember { mutableStateOf(host?.keyId) }
    var identity by remember { mutableStateOf(host?.identityId) }
    var group by remember { mutableStateOf(host?.group.orEmpty()) }
    var jumps by remember { mutableStateOf(host?.jumpHosts.orEmpty()) }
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
        ready = address.isNotBlank() && portNumber != null,
        onDone = {
            // A host keeps the method it came with, until it is given a
            // login that method would ignore.
            val given = key != host?.keyId || password.isNotEmpty()
            model.save(
                HostDraft(
                    id = host?.id,
                    label = label,
                    hostname = address,
                    port = portNumber ?: 22u,
                    username = username,
                    auth = if (host == null || given) HostAuth.AUTO else host.auth,
                    password = password.ifEmpty { if (host?.hasPassword == true && !hasPassword) "" else null },
                    keyId = key,
                    identityId = identity,
                    group = group,
                    jumpHosts = jumps,
                    protocol = protocol.protocol,
                    mosh = protocol.mosh,
                    telnet = protocol.telnet,
                ),
            )
        },
    ) {
        ProtocolOptions(protocol, port, { port = it }) { protocol = it }
        Field(stringResource(R.string.address), address, keyboard = KeyboardType.Uri) { address = it }
        Field(stringResource(R.string.name), label) { label = it }
        Field(stringResource(R.string.port), port, keyboard = KeyboardType.Number) { port = it }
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
            val label = if (hasPassword) R.string.saved_password else R.string.password
            Field(stringResource(label), password, secret = true) { password = it }
            if (hasPassword) {
                TextButton({ hasPassword = false }) { Text(stringResource(R.string.forget_password)) }
            } else {
                val ask = if (protocol.protocol.overSsh) R.string.ask_password else R.string.ask_password_telnet
                Text(stringResource(ask), style = MaterialTheme.typography.bodySmall)
            }
            if (protocol.protocol.overSsh) KeyChoice(key, ui, model, { addingKey = it }) { key = it }
        }
        Field(stringResource(R.string.group), group) { group = it }
        val suggested = library.groups.filter { it.contains(group, ignoreCase = true) && it != group }.take(4)
        suggested.forEach { TextButton({ group = it }) { Text(it) } }

        if (protocol.protocol.overSsh) {
            Text(stringResource(R.string.jump_hosts), style = MaterialTheme.typography.labelLarge)
            Text(stringResource(R.string.jump_hosts_text), style = MaterialTheme.typography.bodySmall)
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
        if (host != null) DeleteButton(host.label, !ui.busy) { model.delete(host) }
    }
}
