package dev.oryxisandroid

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostProtocol
import uniffi.oryxis_mobile.MoshSettings
import uniffi.oryxis_mobile.TelnetSettings

/** Whether it has files, port forwards and hosts behind it. */
val HostProtocol.overSsh get() = this == HostProtocol.SSH || this == HostProtocol.MOSH

/** The port that goes without saying. */
fun usualPort(protocol: HostProtocol, telnet: TelnetSettings) = when {
    protocol != HostProtocol.TELNET -> 22
    telnet.tls -> 992
    else -> 23
}

/** Named only when it is not SSH. */
fun protocolLabel(host: Host) = when (host.protocol) {
    HostProtocol.MOSH -> "Mosh"
    HostProtocol.TELNET -> if (host.telnet.tls) "Telnet, TLS" else "Telnet"
    HostProtocol.SSH, HostProtocol.OTHER -> null
}

/** What the host form holds about the protocol. */
data class ProtocolChoice(val protocol: HostProtocol, val mosh: MoshSettings, val telnet: TelnetSettings) {
    constructor(host: Host?) : this(
        host?.protocol ?: HostProtocol.SSH,
        host?.mosh ?: MoshSettings("", "", ""),
        host?.telnet ?: TelnetSettings(tls = false, anyCertificate = false),
    )

    val hasMoshSettings get() = protocol == HostProtocol.MOSH && mosh != MoshSettings("", "", "")
    val port get() = usualPort(protocol, telnet).toString()
}

/** [onPort] gets the port of the new choice, unless [port] is one that the person typed. */
@Composable
fun ProtocolOptions(choice: ProtocolChoice, port: String, onPort: (String) -> Unit, onChange: (ProtocolChoice) -> Unit) {
    val change = { new: ProtocolChoice ->
        if (port == choice.port) onPort(new.port)
        onChange(new)
    }
    val names = mapOf(
        HostProtocol.SSH to "SSH",
        HostProtocol.MOSH to stringResource(R.string.protocol_mosh),
        HostProtocol.TELNET to stringResource(R.string.protocol_telnet),
    )
    Choice(stringResource(R.string.protocol), choice.protocol, names.keys.toList(), { names[it].orEmpty() }) {
        if (it != null) change(choice.copy(protocol = it))
    }
    when (choice.protocol) {
        HostProtocol.MOSH -> Hint(stringResource(R.string.mosh_text))
        HostProtocol.TELNET -> TelnetOptions(choice.telnet) { change(choice.copy(telnet = it)) }
        HostProtocol.SSH, HostProtocol.OTHER -> {}
    }
}

/** What few hosts need, for the closed part of the form. */
@Composable
fun MoshOptions(mosh: MoshSettings, onChange: (MoshSettings) -> Unit) {
    Field(stringResource(R.string.mosh_path), mosh.serverPath) { onChange(mosh.copy(serverPath = it)) }
    Field(stringResource(R.string.mosh_ports), mosh.portRange) { onChange(mosh.copy(portRange = it)) }
    Field(stringResource(R.string.mosh_command), mosh.command) { onChange(mosh.copy(command = it)) }
}

@Composable
private fun TelnetOptions(telnet: TelnetSettings, onChange: (TelnetSettings) -> Unit) {
    if (!telnet.tls) Note(stringResource(R.string.telnet_open))
    Toggle(R.string.telnet_tls, telnet.tls) { onChange(TelnetSettings(tls = it, anyCertificate = false)) }
    if (telnet.tls) {
        Toggle(R.string.any_certificate, telnet.anyCertificate) { onChange(telnet.copy(anyCertificate = it)) }
        if (telnet.anyCertificate) Note(stringResource(R.string.any_certificate_text))
    }
}

/** Says that a Mosh shell waits for its network. */
@Composable
fun QuietNotice(tab: Tab) {
    if (tab.host.protocol != HostProtocol.MOSH) return
    val session by tab.session.collectAsStateWithLifecycle()
    val status by tab.status.collectAsStateWithLifecycle()
    val shell = session?.takeIf { status == Tab.Status.Open } ?: return
    val quiet by remember(shell) {
        flow {
            while (true) {
                emit(shell.quietSeconds()?.toInt())
                delay(1_000)
            }
        }.flowOn(Dispatchers.Default)
    }.collectAsStateWithLifecycle(null)
    quiet?.let {
        Text(
            pluralStringResource(R.plurals.mosh_quiet, it, it),
            Modifier.fillMaxWidth().padding(horizontal = Space.page, vertical = Space.small),
            color = MaterialTheme.colorScheme.tertiary,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
