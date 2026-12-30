package dev.oryxisandroid

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import uniffi.oryxis_mobile.EnvironmentVariable
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostOptions
import uniffi.oryxis_mobile.HostProxy
import uniffi.oryxis_mobile.ProxyKind
import uniffi.oryxis_mobile.SavedProxy

private val none = HostOptions(
    startupCommand = null, startupSnippet = null, environment = emptyList(), agentForwarding = false, keepalive = null,
    savedProxy = null, proxy = null, tags = emptyList(), notes = null, color = null, terminalTheme = null,
)

/** The least used half of a host, while it is edited. */
class OptionsForm(host: Host?, copyOf: Host?) {
    private val from = (host ?: copyOf)?.options ?: none

    var command by mutableStateOf(from.startupCommand.orEmpty())
    var snippet by mutableStateOf(from.startupSnippet)
    val environment = mutableStateListOf<EnvironmentVariable>().apply { addAll(from.environment) }
    var forwardsAgent by mutableStateOf(from.agentForwarding)
    var keepalive by mutableStateOf(from.keepalive?.toString().orEmpty())
    var savedProxy by mutableStateOf(from.savedProxy)

    /** A program can be kept, not made: a copy goes without it. */
    val lostProxy = host == null && from.proxy?.kind == ProxyKind.COMMAND
    var proxy by mutableStateOf(from.proxy?.kind.takeIf { !lostProxy })
    var proxyAddress by mutableStateOf(from.proxy?.address.orEmpty())
    var proxyPort by mutableStateOf(from.proxy?.port?.takeIf { it > 0u }?.toString().orEmpty())
    var proxyUser by mutableStateOf(from.proxy?.username.orEmpty())
    var typedPassword by mutableStateOf("")
    var hasPassword by mutableStateOf(host?.options?.proxy?.hasPassword == true)
    val lostPassword = copyOf?.options?.proxy?.hasPassword == true
    private val hadPassword = hasPassword

    private val tagText = from.tags.joinToString()
    var tags by mutableStateOf(tagText)
    var notes by mutableStateOf(from.notes.orEmpty())
    var color by mutableStateOf(from.color)
    var theme by mutableStateOf(from.terminalTheme)

    private val port get() = proxyPort.toUShortOrNull()?.takeIf { it > 0u }
    private val typesProxy get() = savedProxy == null && proxy != null && proxy != ProxyKind.COMMAND
    val badPort get() = typesProxy && proxyPort.isNotEmpty() && port == null
    val isReady get() = !typesProxy || proxyAddress.isNotBlank() && port != null

    /** As the engine's `HostDraft.proxy_password`. */
    val password get() = typedPassword.ifEmpty { if (hadPassword && !hasPassword) "" else null }

    fun options() = HostOptions(
        startupCommand = command,
        startupSnippet = snippet,
        environment = environment.toList(),
        agentForwarding = forwardsAgent,
        keepalive = keepalive.toUIntOrNull(),
        savedProxy = savedProxy,
        proxy = proxy?.let { HostProxy(it, proxyAddress, port ?: 0u, proxyUser, false) },
        // One from a desktop may have a comma in it.
        tags = if (tags == tagText) from.tags else tags.split(','),
        notes = notes,
        color = color,
        terminalTheme = theme,
    )
}

@Composable
fun rememberOptions(host: Host?, copyOf: Host?) = remember { OptionsForm(host, copyOf) }

/** The rest is about SSH, and left out without [overSsh]. */
@Composable
fun MoreOptions(form: OptionsForm, ui: UiState, overSsh: Boolean) {
    Part(R.string.labels)
    Field(stringResource(R.string.tags), form.tags, help = stringResource(R.string.tags_text)) { form.tags = it }
    OutlinedTextField(
        form.notes, { form.notes = it }, Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.notes)) }, shape = MaterialTheme.shapes.small, minLines = 2, maxLines = 6,
        visualTransformation = covered(false),
        keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
    )
    Colors(form.color) { form.color = it }

    Part(R.string.terminal_look)
    Choice(
        stringResource(R.string.colors), form.theme, ui.library.themes.map { it.name }, { it },
        stringResource(R.string.colors_as_others),
    ) { form.theme = it }

    if (!overSsh) return
    Part(R.string.start_of_shell)
    val snippets = ui.library.snippets
    if (snippets.isNotEmpty() || form.snippet != null) {
        val missing = stringResource(R.string.missing_snippet)
        Choice(
            stringResource(R.string.runs_first),
            form.snippet,
            snippets.filter { it.simple }.map { it.id },
            { id -> snippets.find { it.id == id }?.label ?: missing },
            stringResource(R.string.own_command),
        ) { form.snippet = it }
    }
    if (form.snippet == null) {
        CodeField(stringResource(R.string.startup_command), form.command) { form.command = it }
    }
    Hint(stringResource(R.string.startup_text))

    Part(R.string.environment)
    Hint(stringResource(R.string.environment_text))
    form.environment.forEachIndexed { at, (name, value) ->
        Row(Modifier, Arrangement.spacedBy(Space.small), Alignment.CenterVertically) {
            Field(stringResource(R.string.name), name, modifier = Modifier.weight(1f)) {
                form.environment[at] = EnvironmentVariable(it.replace("=", ""), value)
            }
            Field(stringResource(R.string.value), value, modifier = Modifier.weight(1f)) {
                form.environment[at] = EnvironmentVariable(name, it)
            }
            IconButton({ form.environment.removeAt(at) }) {
                Icon(Icons.Filled.Close, stringResource(R.string.remove_variable, name))
            }
        }
    }
    TextButton({ form.environment += EnvironmentVariable("", "") }) { Text(stringResource(R.string.add_variable)) }

    Part(R.string.connection)
    Field(
        stringResource(R.string.keepalive), form.keepalive, keyboard = KeyboardType.Number,
        help = stringResource(R.string.keepalive_text),
    ) { text -> if (text.length <= 5 && text.all { it in '0'..'9' }) form.keepalive = text }
    Toggle(R.string.agent_forwarding, form.forwardsAgent) { form.forwardsAgent = it }
    if (form.forwardsAgent) {
        Note(stringResource(R.string.agent_forwarding_warning))
    } else {
        Hint(stringResource(R.string.agent_forwarding_text))
    }
    ProxyFields(form, ui.library.proxies)
}

@Composable
private fun Part(@StringRes title: Int) =
    Text(stringResource(title), Modifier.padding(top = Space.small), style = MaterialTheme.typography.titleSmall)

@Composable
private fun ProxyFields(form: OptionsForm, saved: List<SavedProxy>) {
    val names = mapOf(
        ProxyKind.SOCKS5 to "SOCKS5",
        ProxyKind.SOCKS4 to "SOCKS4",
        ProxyKind.HTTP to "HTTP",
        ProxyKind.COMMAND to stringResource(R.string.proxy_program),
    )
    // A kind to fill in, or the id of one that hosts share.
    val made = remember { listOfNotNull(ProxyKind.SOCKS5, ProxyKind.HTTP, form.proxy).distinct() }
    val missing = stringResource(R.string.missing_proxy)
    Choice<Any>(
        stringResource(R.string.proxy),
        form.savedProxy ?: form.proxy,
        made + saved.map { it.id },
        { choice -> names[choice] ?: saved.find { it.id == choice }?.label ?: missing },
        stringResource(R.string.none),
        stringResource(R.string.proxy_text),
    ) { choice ->
        form.savedProxy = choice as? String
        form.proxy = choice as? ProxyKind
    }
    val kind = if (form.savedProxy == null) form.proxy else saved.find { it.id == form.savedProxy }?.kind
    if (form.lostProxy) Note(stringResource(R.string.proxy_not_copied))
    if (kind == ProxyKind.COMMAND) Note(stringResource(R.string.proxy_program_text))
    if (form.savedProxy != null || kind == null || kind == ProxyKind.COMMAND) return
    Row(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
        Field(
            stringResource(R.string.proxy_address), form.proxyAddress, keyboard = KeyboardType.Uri, modifier = Modifier.weight(1f),
        ) { form.proxyAddress = it }
        Field(
            stringResource(R.string.port), form.proxyPort, keyboard = KeyboardType.Number, modifier = Modifier.width(96.dp),
        ) { form.proxyPort = it }
    }
    if (form.badPort) Note(stringResource(R.string.bad_port), isError = true)
    Field(stringResource(R.string.proxy_username), form.proxyUser) { form.proxyUser = it }
    // SOCKS4 knows names only.
    if (form.proxyUser.isNotBlank() && kind != ProxyKind.SOCKS4) {
        Field(
            stringResource(if (form.hasPassword) R.string.saved_password else R.string.proxy_password), form.typedPassword,
            secret = true, help = stringResource(R.string.proxy_password_text),
        ) { form.typedPassword = it }
        if (form.hasPassword) TextButton({ form.hasPassword = false }) { Text(stringResource(R.string.forget_password)) }
        if (form.lostPassword) Note(stringResource(R.string.password_not_copied))
    }
}

private val swatches = listOf(
    0xC0392B to R.string.red, 0xD9730D to R.string.orange, 0xCB9A1B to R.string.yellow, 0x2E8B57 to R.string.green,
    0x16858A to R.string.teal, 0x2F6FDE to R.string.blue, 0x7E57C2 to R.string.purple, 0x5F6B73 to R.string.gray,
)

/** The colour behind the host's icon: `null` is the icon's own. */
@Composable
private fun Colors(chosen: UInt?, onChoose: (UInt?) -> Unit) {
    // What a desktop picked is one more to choose.
    val first = remember { chosen }
    val other = first?.toInt()?.takeIf { picked -> swatches.none { it.first == picked } }
    Text(stringResource(R.string.color), style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Swatch(null, stringResource(R.string.color_own), chosen == null) { onChoose(null) }
        if (other != null) Swatch(other, stringResource(R.string.color_other), chosen == first) { onChoose(first) }
        swatches.forEach { (rgb, name) ->
            Swatch(rgb, stringResource(name), chosen == rgb.toUInt()) { onChoose(rgb.toUInt()) }
        }
    }
}

@Composable
private fun Swatch(rgb: Int?, name: String, isChosen: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val color = rgb?.let { Color(0xFF000000 or it.toLong()) }
    Box(
        Modifier.size(48.dp).clip(CircleShape).selectable(isChosen, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = name }
            .padding(6.dp)
            .background(color ?: Color.Transparent, CircleShape)
            .border(1.5.dp, if (color == null || isChosen) colors.outline else Color.Transparent, CircleShape),
        Alignment.Center,
    ) {
        val onIt = if (color == null) colors.onSurface else if (color.luminance() > 0.3f) Color.Black else Color.White
        if (isChosen) Glyph(R.drawable.ic_check, size = 20.dp, tint = onIt)
    }
}
