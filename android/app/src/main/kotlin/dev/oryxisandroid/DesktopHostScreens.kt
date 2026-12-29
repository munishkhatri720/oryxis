package dev.oryxisandroid

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.DesktopKind
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostAuth
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.RemoteDesktop

private val DesktopKind.port: UShort get() = if (this == DesktopKind.VNC) 5900u else 3389u

fun LazyListScope.openDesktops(ui: UiState, model: AppModel) = items(ui.desktops) { desktop ->
    val status by desktop.status.collectAsStateWithLifecycle()
    SessionRow(desktop.host, status, R.drawable.ic_desktop, { model.show(Page.Desktop(desktop)) }) { model.close(desktop) }
}

/** A remote desktop among the hosts. */
@Composable
fun DesktopRow(host: Host, desktop: RemoteDesktop, model: AppModel) = ListItem(
    headlineContent = { Text(host.label) },
    supportingContent = {
        val port = if (host.port == desktop.kind.port) "" else ":${host.port}"
        Text("${desktop.kind.name} · ${host.hostname}$port")
    },
    leadingContent = { HostIcon(host) },
    trailingContent = {
        IconButton({ model.show(Page.EditDesktop(host)) }) { Icon(Icons.Filled.Edit, stringResource(R.string.edit)) }
    },
    modifier = Modifier.clickable { model.openDesktop(host) },
)

@Composable
fun EditDesktop(host: Host?, ui: UiState, model: AppModel, onBack: () -> Unit) {
    val library = ui.library
    val was = host?.desktop
    var kind by remember { mutableStateOf(was?.kind ?: DesktopKind.VNC) }
    var label by remember { mutableStateOf(host?.label.orEmpty()) }
    var address by remember { mutableStateOf(host?.hostname.orEmpty()) }
    var port by remember { mutableStateOf((host?.port ?: kind.port).toString()) }
    var gateway by remember { mutableStateOf(was?.gatewayId) }
    var username by remember { mutableStateOf(host?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var hasPassword by remember { mutableStateOf(host?.hasPassword == true) }
    var identity by remember { mutableStateOf(host?.identityId) }
    var group by remember { mutableStateOf(host?.group.orEmpty()) }
    var clipboard by remember { mutableStateOf(was?.clipboard ?: true) }
    var viewOnly by remember { mutableStateOf(was?.viewOnly ?: false) }
    val portNumber = port.toUShortOrNull()?.takeIf { it > 0u }

    Form(
        if (host == null) R.string.new_desktop else R.string.edit_desktop,
        ui,
        onBack,
        stringResource(R.string.save),
        ready = address.isNotBlank() && portNumber != null,
        onDone = {
            model.save(
                HostDraft(
                    id = host?.id,
                    label = label,
                    hostname = address,
                    port = portNumber ?: kind.port,
                    username = username,
                    // What an SSH host would log in with stays as it is.
                    auth = host?.auth ?: HostAuth.AUTO,
                    password = password.ifEmpty { if (host?.hasPassword == true && !hasPassword) "" else null },
                    keyId = host?.keyId,
                    identityId = identity,
                    group = group,
                    jumpHosts = host?.jumpHosts.orEmpty(),
                    desktop = RemoteDesktop(kind, gateway, clipboard, viewOnly),
                ),
            )
        },
    ) {
        Choice(stringResource(R.string.protocol), kind, DesktopKind.entries.reversed(), { it.name }) {
            val new = it ?: kind
            if (portNumber == kind.port) port = new.port.toString()
            kind = new
        }
        Field(stringResource(R.string.address), address, keyboard = KeyboardType.Uri) { address = it }
        Field(stringResource(R.string.name), label) { label = it }
        Field(stringResource(R.string.port), port, keyboard = KeyboardType.Number) { port = it }

        val hops = library.hosts.filter { it.supported }
        if (hops.isNotEmpty() || gateway != null) {
            val missing = stringResource(R.string.missing_host)
            Choice(
                stringResource(R.string.through_ssh_host),
                gateway,
                hops.map { it.id },
                { id -> hops.find { it.id == id }?.label ?: missing },
                stringResource(R.string.connect_directly),
            ) { gateway = it }
        }
        Text(
            stringResource(
                when {
                    gateway != null -> R.string.through_ssh_text
                    kind == DesktopKind.VNC -> R.string.vnc_unencrypted
                    else -> R.string.rdp_encrypted
                },
            ),
            color = if (gateway == null && kind == DesktopKind.VNC) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodySmall,
        )

        if (library.identities.isNotEmpty() || identity != null) {
            Choice(
                stringResource(R.string.identity),
                library.identities.find { it.id == identity },
                library.identities,
                { it.label },
                stringResource(R.string.none),
            ) { identity = it?.id }
        }
        if (identity == null) {
            val name = if (kind == DesktopKind.VNC) R.string.username_optional else R.string.username
            Field(stringResource(name), username) { username = it }
            val secret = if (hasPassword) R.string.saved_password else R.string.password
            Field(stringResource(secret), password, secret = true) { password = it }
            if (hasPassword) {
                TextButton({ hasPassword = false }) { Text(stringResource(R.string.forget_password)) }
            } else {
                Text(stringResource(R.string.desktop_ask_password), style = MaterialTheme.typography.bodySmall)
            }
        }
        Field(stringResource(R.string.group), group) { group = it }
        Setting(stringResource(R.string.share_clipboard), clipboard) { clipboard = it }
        if (kind == DesktopKind.VNC) Setting(stringResource(R.string.view_only), viewOnly) { viewOnly = it }
        if (host != null) DeleteButton(host.label, !ui.busy) { model.delete(host) }
    }
}

@Composable
private fun Setting(name: String, on: Boolean, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f))
        Switch(on, onChange, Modifier.semantics { contentDescription = name })
    }
