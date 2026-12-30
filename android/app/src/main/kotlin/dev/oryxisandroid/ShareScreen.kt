package dev.oryxisandroid

import android.content.ActivityNotFoundException
import android.content.Intent
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import uniffi.oryxis_mobile.ListeningService
import uniffi.oryxis_mobile.Share
import uniffi.oryxis_mobile.ShareDraft
import uniffi.oryxis_mobile.ShareOverview
import uniffi.oryxis_mobile.ShareRisk
import uniffi.oryxis_mobile.ToolRelease
import uniffi.oryxis_mobile.shareRisk

/** More than this many are shown only when asked for. */
private const val FEW = 6

/** The longest there is, in minutes. */
private const val LONGEST = 7 * 24 * 60

private val durations = listOf(R.string.minutes_15 to 15, R.string.hour_1 to 60, R.string.hours_4 to 240, R.string.hours_24 to 1440)

/** What is about to be shared. */
private class Choosing {
    /** `null` for an address of the person's own. */
    var service by mutableStateOf<ListeningService?>(null)
    var typed by mutableStateOf(false)
    var address by mutableStateOf("127.0.0.1")
    var port by mutableStateOf("")
    var https by mutableStateOf(false)
    var anyCertificate by mutableStateOf(false)
    var header by mutableStateOf("")
    /** `null` for a time of the person's own. */
    var minutes by mutableStateOf<Int?>(60)
    var typedMinutes by mutableStateOf("")

    val portNumber get() = if (typed) port.toUShortOrNull()?.takeIf { it > 0u } else service?.port
    val risk get() = if (typed) portNumber?.let(::shareRisk) else service?.risk
    val duration get() = minutes ?: typedMinutes.toIntOrNull()?.takeIf { it in 1..LONGEST }
    val ready get() = portNumber != null && duration != null && (!typed || address.isNotBlank())

    fun draft() = ShareDraft(
        if (typed) address else service!!.address, portNumber!!, https, https && anyCertificate,
        header.trim().ifEmpty { null }, (duration!! * 60).toUInt(),
    )
}

/** A service of a server, on the internet for a while. */
@Composable
fun ShareScreen(sharing: Sharing, ui: UiState, model: AppModel, onBack: () -> Unit) {
    val state by sharing.state.collectAsStateWithLifecycle()
    val choosing = remember(sharing) { Choosing() }
    var asking by remember { mutableStateOf(false) }
    LifecycleStartEffect(sharing) {
        sharing.visible.value = true
        onStopOrDispose { sharing.visible.value = false }
    }
    // The end of a share is told there, too.
    AskForNotifications(model.settings)
    val seen = state.seen
    val open = state.status == Tab.Status.Open
    val idle = open && !state.busy && !state.opening
    Form(
        R.string.share_service, ui, onBack,
        if (seen?.tool != null) stringResource(R.string.share_start) else null, choosing.ready && idle, { asking = true },
    ) {
        Row(Modifier, Arrangement.spacedBy(Space.gap), Alignment.CenterVertically) {
            HostIcon(sharing.host)
            Column {
                Text(sharing.host.label, style = MaterialTheme.typography.titleLarge)
                Hint(address(sharing.host))
            }
        }
        (state.status as? Tab.Status.Ended)?.let {
            Note(it.error ?: stringResource(R.string.connection_lost), isError = true)
            VpnHint(sharing.host, ui, it.error)
            SideButton(R.string.reconnect, R.drawable.ic_refresh, onClick = sharing::reconnect)
        }
        state.error?.let { Note(it, isError = true) }
        when {
            state.status == Tab.Status.Connecting -> Waiting(stringResource(R.string.connecting, sharing.host.hostname))
            state.opening -> Waiting(stringResource(R.string.share_opens))
            state.busy -> Waiting(stringResource(R.string.share_working))
        }
        if (seen == null) return@Form
        if (seen.shares.isNotEmpty()) {
            SectionLabel(stringResource(R.string.shared_now))
            seen.shares.forEach { Active(it, state, sharing, open && !state.busy, model) }
        }
        if (seen.tool == null) {
            Missing(seen, sharing, idle, model)
        } else {
            Choose(seen.services, choosing)
            if (seen.tool?.fetched == true && seen.shares.isEmpty()) {
                DangerButton(R.string.tool_remove, idle, R.drawable.ic_delete, sharing::removeTool)
            }
        }
    }
    if (asking) {
        StartQuestion(choosing, sharing.host.label) { yes ->
            asking = false
            if (yes) sharing.start(choosing.draft())
        }
    }
    state.offer?.let { FetchQuestion(it, sharing::answer) }
}

@Composable
private fun Waiting(text: String) = Row(Modifier, Arrangement.spacedBy(Space.gap), Alignment.CenterVertically) {
    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
    Text(text)
}

/** A share that runs: its link, how long, and what can be done about it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Active(share: Share, state: Sharing.State, sharing: Sharing, enabled: Boolean, model: AppModel) = FormSection {
    val context = LocalContext.current
    var left by remember { mutableLongStateOf(0) }
    LaunchedEffect(state.seenAt, share) {
        while (true) {
            left = state.secondsLeft(share.secondsLeft).coerceAtLeast(0)
            delay(1_000)
        }
    }
    Row(Modifier, Arrangement.spacedBy(Space.gap), Alignment.CenterVertically) {
        IconTile(R.drawable.ic_globe)
        Column(Modifier.weight(1f)) {
            Text(share.target, style = MaterialTheme.typography.titleMedium)
            Hint(stringResource(R.string.share_left, DateUtils.formatElapsedTime(left)))
        }
        var longer by remember { mutableStateOf(false) }
        Box {
            SideButton(R.string.share_longer, R.drawable.ic_timer, enabled) { longer = true }
            EntryMenu(
                listOf(15 to R.string.more_15_minutes, 60 to R.string.more_hour, 240 to R.string.more_4_hours).map { (minutes, name) ->
                    MenuEntry(name, R.drawable.ic_timer) { sharing.extend(share.id, minutes * 60) }
                },
                longer,
            ) { longer = false }
        }
    }
    val link = share.link
    if (link == null) {
        Hint(stringResource(R.string.share_not_yet))
    } else {
        SelectionContainer { Text(link, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium) }
        var code by remember { mutableStateOf(false) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
            SideButton(R.string.share_copy, R.drawable.ic_copy) { model.copy(link) }
            SideButton(R.string.share_link, R.drawable.ic_link) {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
                try {
                    context.startActivity(Intent.createChooser(send, null))
                    model.leavingBriefly = true
                } catch (_: ActivityNotFoundException) {
                    // Nothing on this phone takes a link.
                }
            }
            SideButton(R.string.live_open, R.drawable.ic_globe) { openPage(context, link, model) }
            SideButton(if (code) R.string.hide_code else R.string.qr_code, R.drawable.ic_scan) { code = !code }
        }
        if (code) Box(Modifier.fillMaxWidth(), Alignment.Center) { QrCode(link) }
    }
    DangerButton(R.string.share_stop, enabled, R.drawable.ic_close) { sharing.stop(share.id) }
}

/** The server has no `cloudflared`: get it there, or say how. */
@Composable
private fun Missing(seen: ShareOverview, sharing: Sharing, enabled: Boolean, model: AppModel) = FormSection(R.string.tool_missing) {
    Hint(stringResource(R.string.tool_missing_text))
    if (seen.fetchable) SideButton(R.string.tool_fetch, R.drawable.ic_download, enabled, sharing::findTool)
    Hint(stringResource(R.string.tool_by_hand))
    Text(seen.install, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
    SideButton(R.string.copy, R.drawable.ic_copy) { model.copy(seen.install) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choose(services: List<ListeningService>, choosing: Choosing) {
    var all by remember { mutableStateOf(false) }
    SectionLabel(stringResource(R.string.share_what))
    RowGroup {
        (if (all) services else services.take(FEW)).forEach { service ->
            // Another look at the server brings new ones that say the same.
            val chosen = !choosing.typed && choosing.service?.run { port == service.port && address == service.address } == true
            val choose = {
                choosing.typed = false
                choosing.service = service
                choosing.https = service.port.toInt() in listOf(443, 8443, 9443)
            }
            val name = service.process ?: stringResource(R.string.share_port, service.port.toInt())
            ItemRow(name, selected = chosen, onClick = choose, icon = { RadioButton(chosen, choose) }) {
                Text("${service.address}:${service.port}")
                service.risk?.let { Text(stringResource(riskName(it)), color = MaterialTheme.colorScheme.error) }
            }
        }
        if (!all && services.size > FEW) {
            ItemRow(stringResource(R.string.show_all, services.size), onClick = { all = true })
        }
        ItemRow(
            stringResource(R.string.share_typed), selected = choosing.typed, onClick = { choosing.typed = true },
            icon = { RadioButton(choosing.typed, { choosing.typed = true }) },
        ) { Text(stringResource(R.string.share_typed_text)) }
    }
    FormSection {
        if (choosing.typed) {
            Field(stringResource(R.string.address), choosing.address) { choosing.address = it }
            Field(stringResource(R.string.port), choosing.port, keyboard = KeyboardType.Number) { choosing.port = it }
        }
        Toggle(R.string.share_https, choosing.https) { choosing.https = it }
        if (choosing.https) {
            Toggle(R.string.share_any_certificate, choosing.anyCertificate) { choosing.anyCertificate = it }
        }
        Field(stringResource(R.string.share_header), choosing.header, help = stringResource(R.string.share_header_text)) {
            choosing.header = it
        }
    }
    FormSection(R.string.share_how_long) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
            durations.forEach { (name, minutes) ->
                FilterChip(choosing.minutes == minutes, { choosing.minutes = minutes }, { Text(stringResource(name)) })
            }
            FilterChip(choosing.minutes == null, { choosing.minutes = null }, { Text(stringResource(R.string.other_time)) })
        }
        if (choosing.minutes == null) {
            Field(
                stringResource(R.string.share_minutes), choosing.typedMinutes, keyboard = KeyboardType.Number,
                help = stringResource(R.string.up_to_a_week),
            ) { choosing.typedMinutes = it }
        }
        Hint(stringResource(R.string.share_end_text))
    }
    Note(stringResource(R.string.share_warning))
}

private fun riskName(risk: ShareRisk) = when (risk) {
    ShareRisk.LOGIN -> R.string.risk_login
    ShareRisk.DATA -> R.string.risk_data
    ShareRisk.CONTROL -> R.string.risk_control
}

/** Once more, with what it is: after this, strangers can come in. */
@Composable
private fun StartQuestion(choosing: Choosing, host: String, onAnswer: (Boolean) -> Unit) {
    val risk = choosing.risk
    AlertDialog(
        onDismissRequest = { onAnswer(false) },
        icon = { Glyph(if (risk == null) R.drawable.ic_globe else R.drawable.ic_warning) },
        iconContentColor = MaterialTheme.colorScheme.run { if (risk == null) primary else error },
        title = { Text(stringResource(R.string.share_question, choosing.portNumber?.toInt() ?: 0, host)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(Space.small)) {
                risk?.let {
                    Text(stringResource(riskName(it)), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.risk_text), color = MaterialTheme.colorScheme.error)
                }
                Text(stringResource(R.string.share_warning))
            }
        },
        confirmButton = {
            TextButton({ onAnswer(true) }) {
                if (risk == null) Text(stringResource(R.string.share_start))
                else Text(stringResource(R.string.share_anyway), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton({ onAnswer(false) }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun FetchQuestion(release: ToolRelease, onAnswer: (Boolean) -> Unit) = AlertDialog(
    onDismissRequest = { onAnswer(false) },
    icon = { Glyph(R.drawable.ic_download) },
    title = { Text(stringResource(R.string.tool_question, release.version)) },
    text = {
        val size = Formatter.formatShortFileSize(LocalContext.current, release.bytes.toLong())
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(Space.small)) {
            Text(stringResource(R.string.tool_question_text, size, release.destination))
            val small = MaterialTheme.typography.bodySmall
            Text(release.url, fontFamily = FontFamily.Monospace, style = small)
            Text(stringResource(R.string.tool_checksum), Modifier.padding(top = Space.small))
            Text("SHA-256 ${release.checksum}", fontFamily = FontFamily.Monospace, style = small)
        }
    },
    confirmButton = { TextButton({ onAnswer(true) }) { Text(stringResource(R.string.tool_download)) } },
    dismissButton = { TextButton({ onAnswer(false) }) { Text(stringResource(R.string.cancel)) } },
)
