package dev.oryxisandroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.unit.dp
import uniffi.oryxis_mobile.DesktopKind
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostAuth
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.RemoteDesktop

private val DesktopKind.port: UShort get() = if (this == DesktopKind.VNC) 5900u else 3389u

/** Whether a tap opens it: a shell or a remote desktop. */
fun usable(host: Host) = host.supported || host.desktop != null

fun desktopAddress(host: Host, desktop: RemoteDesktop) =
    "${desktop.kind.name} · ${host.hostname}" + if (host.port == desktop.kind.port) "" else ":${host.port}"

/** What can be done with a remote desktop, from the top of its menu down. */
fun desktopActions(host: Host, model: AppModel, onDelete: () -> Unit) = listOf(
    MenuEntry(R.string.connect, R.drawable.ic_desktop) { model.openDesktop(host) },
    MenuEntry(R.string.edit, R.drawable.ic_edit) { model.show(Page.EditDesktop(host)) },
    MenuEntry(R.string.duplicate, R.drawable.ic_copy) { model.show(Page.EditDesktop(null, copyOf = host)) },
    MenuEntry(R.string.delete, R.drawable.ic_delete, isDanger = true, act = onDelete),
)

@Composable
fun EditDesktop(host: Host?, ui: UiState, model: AppModel, onBack: () -> Unit, copyOf: Host? = null) {
    val library = ui.library
    // What the form starts with.
    val from = host ?: copyOf
    val was = from?.desktop
    val copied = copyOf?.let { stringResource(R.string.copy_of, it.label) }
    var kind by remember { mutableStateOf(was?.kind ?: DesktopKind.VNC) }
    var label by remember { mutableStateOf(copied ?: host?.label.orEmpty()) }
    var address by remember { mutableStateOf(from?.hostname.orEmpty()) }
    var port by remember { mutableStateOf((from?.port ?: kind.port).toString()) }
    var gateway by remember { mutableStateOf(was?.gatewayId) }
    var username by remember { mutableStateOf(from?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var hasPassword by remember { mutableStateOf(host?.hasPassword == true) }
    var identity by remember { mutableStateOf(from?.identityId) }
    var group by remember { mutableStateOf(from?.group.orEmpty()) }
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
                    auth = from?.auth ?: HostAuth.AUTO,
                    password = password.ifEmpty { if (host?.hasPassword == true && !hasPassword) "" else null },
                    keyId = from?.keyId,
                    identityId = identity,
                    group = group,
                    jumpHosts = from?.jumpHosts.orEmpty(),
                    desktop = RemoteDesktop(kind, gateway, clipboard, viewOnly),
                ),
            )
        },
    ) {
        FormSection(R.string.server) {
            Choice(stringResource(R.string.protocol), kind, DesktopKind.entries.reversed(), { it.name }) {
                val new = it ?: kind
                if (portNumber == kind.port) port = new.port.toString()
                kind = new
            }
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
        }
        FormSection(R.string.the_way_there) {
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
            when {
                gateway != null -> Hint(stringResource(R.string.through_ssh_text))
                kind == DesktopKind.VNC -> Note(stringResource(R.string.vnc_unencrypted))
                else -> Hint(stringResource(R.string.rdp_encrypted))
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
            if (identity == null) {
                Field(
                    stringResource(R.string.username), username,
                    help = if (kind == DesktopKind.VNC) stringResource(R.string.vnc_username) else null,
                ) { username = it }
                Field(
                    stringResource(if (hasPassword) R.string.saved_password else R.string.password), password, secret = true,
                    help = if (hasPassword) null else stringResource(R.string.desktop_ask_password),
                ) { password = it }
                if (hasPassword) TextButton({ hasPassword = false }) { Text(stringResource(R.string.forget_password)) }
                if (copyOf?.hasPassword == true) Note(stringResource(R.string.password_not_copied))
            }
        }
        FormSection {
            Setting(stringResource(R.string.share_clipboard), clipboard) { clipboard = it }
            if (kind == DesktopKind.VNC) Setting(stringResource(R.string.view_only), viewOnly) { viewOnly = it }
        }
        if (host != null) DeleteButton(host.label, !ui.busy) { model.delete(host) }
    }
}

@Composable
internal fun Setting(name: String, on: Boolean, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Space.gap), Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f))
        Switch(on, onChange, Modifier.semantics { contentDescription = name })
    }
