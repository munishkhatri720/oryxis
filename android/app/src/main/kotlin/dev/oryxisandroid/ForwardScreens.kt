package dev.oryxisandroid

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.Forward
import uniffi.oryxis_mobile.ForwardDirection
import uniffi.oryxis_mobile.ForwardDraft
import uniffi.oryxis_mobile.staysOnDevice

@Composable
fun Forwards(ui: UiState, model: AppModel) = LazyColumn {
    if (ui.library.forwards.isEmpty()) {
        item { Text(stringResource(R.string.no_forwards), Modifier.padding(16.dp)) }
    }
    items(ui.library.forwards, key = { it.id }) { ForwardRow(it, ui, model) }
}

@Composable
private fun ForwardRow(rule: Forward, ui: UiState, model: AppModel) {
    val run = ui.forwards[rule.id]
    val status = run?.status?.collectAsStateWithLifecycle()?.value
    val on = status != null && status !is Tab.Status.Ended
    val host = ui.library.hosts.find { it.id == rule.hostId }
    val target = "${rule.targetHost}:${rule.targetPort}"
    ListItem(
        headlineContent = { Text(rule.label) },
        supportingContent = {
            Column {
                val name = host?.label ?: stringResource(R.string.missing_host)
                Text(
                    when (rule.direction) {
                        ForwardDirection.LOCAL ->
                            stringResource(R.string.forward_local, rule.listenPort.toInt(), target, name)
                        ForwardDirection.REMOTE ->
                            stringResource(R.string.forward_remote, name, rule.listenPort.toInt(), target)
                        ForwardDirection.DYNAMIC ->
                            stringResource(R.string.forward_dynamic, rule.listenPort.toInt(), name)
                    },
                )
                if (status == Tab.Status.Connecting) Text(stringResource(R.string.connecting, name))
                (status as? Tab.Status.Ended)?.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        trailingContent = {
            Switch(
                on,
                { if (it) model.start(rule) else model.stop(rule) },
                Modifier.semantics { contentDescription = rule.label },
                enabled = on || host?.protocol?.overSsh == true,
            )
        },
        modifier = Modifier.clickable { model.show(Page.EditForward(rule)) },
    )
}

@Composable
fun EditForward(rule: Forward?, ui: UiState, model: AppModel, onBack: () -> Unit) {
    val hosts = ui.library.hosts.filter { it.protocol.overSsh }
    var label by remember { mutableStateOf(rule?.label.orEmpty()) }
    var direction by remember { mutableStateOf(rule?.direction ?: ForwardDirection.LOCAL) }
    var host by remember { mutableStateOf(rule?.hostId ?: hosts.singleOrNull()?.id) }
    var listenHost by remember { mutableStateOf(rule?.listenHost ?: "127.0.0.1") }
    var listenPort by remember { mutableStateOf(rule?.listenPort?.toString().orEmpty()) }
    var targetHost by remember { mutableStateOf(rule?.targetHost?.ifEmpty { null } ?: "127.0.0.1") }
    var targetPort by remember { mutableStateOf(rule?.targetPort?.takeIf { it > 0u }?.toString().orEmpty()) }
    val from = listenPort.toUShortOrNull()?.takeIf { it > 0u }
    val to = targetPort.toUShortOrNull()?.takeIf { it > 0u }
    val hasTarget = direction != ForwardDirection.DYNAMIC
    val names = mapOf(
        ForwardDirection.LOCAL to stringResource(R.string.direction_local),
        ForwardDirection.REMOTE to stringResource(R.string.direction_remote),
        ForwardDirection.DYNAMIC to stringResource(R.string.direction_dynamic),
    )
    Form(
        if (rule == null) R.string.new_forward else R.string.edit_forward,
        ui, onBack, stringResource(R.string.save),
        ready = label.isNotBlank() && host != null && from != null &&
            (!hasTarget || (to != null && targetHost.isNotBlank())),
        onDone = {
            model.save(
                ForwardDraft(
                    rule?.id, label, direction, host!!, listenHost, from!!,
                    if (hasTarget) targetHost else "", if (hasTarget) to!! else 0u,
                ),
            )
        },
    ) {
        Field(stringResource(R.string.name), label) { label = it }
        Choice(stringResource(R.string.direction), direction, names.keys.toList(), names::getValue) {
            if (it != null) direction = it
        }
        Text(
            stringResource(
                when (direction) {
                    ForwardDirection.LOCAL -> R.string.direction_local_text
                    ForwardDirection.REMOTE -> R.string.direction_remote_text
                    ForwardDirection.DYNAMIC -> R.string.direction_dynamic_text
                },
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        if (hosts.isEmpty()) Text(stringResource(R.string.forward_needs_host))
        Choice(stringResource(R.string.through_host), hosts.find { it.id == host }, hosts, { it.label }) {
            host = it?.id
        }
        Field(stringResource(R.string.listen_port), listenPort, keyboard = KeyboardType.Number) { listenPort = it }
        if (direction != ForwardDirection.REMOTE && from != null && from < 1024u) {
            Text(stringResource(R.string.low_port), color = MaterialTheme.colorScheme.error)
        }
        if (hasTarget) {
            Field(stringResource(R.string.target_host), targetHost, keyboard = KeyboardType.Uri) { targetHost = it }
            Field(stringResource(R.string.target_port), targetPort, keyboard = KeyboardType.Number) { targetPort = it }
        }
        Field(stringResource(R.string.listen_host), listenHost, keyboard = KeyboardType.Uri) { listenHost = it }
        if (!staysOnDevice(listenHost)) {
            Text(
                stringResource(
                    if (direction == ForwardDirection.REMOTE) R.string.open_on_server else R.string.open_on_network,
                ),
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (rule != null) DeleteButton(rule.label, !ui.busy) { model.delete(rule) }
    }
}
