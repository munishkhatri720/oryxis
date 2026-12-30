package dev.oryxisandroid

import android.content.ActivityNotFoundException
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.TailnetDevice
import uniffi.oryxis_mobile.TailnetHosts
import uniffi.oryxis_mobile.TailscaleAccess

private const val ABOUT_CLIENTS = "https://tailscale.com/kb/1215/oauth-clients"
private const val KEYS = "https://login.tailscale.com/admin/settings/keys"

@Composable
fun TailscaleScreen(tailnet: Tailnet, ui: UiState, model: AppModel, onBack: () -> Unit) {
    var adding by remember { mutableStateOf(false) }
    LaunchedEffect(tailnet) { tailnet.read() }
    when {
        tailnet.connected == false -> ConnectTailnet(tailnet, ui, model, onBack)
        adding -> AddDevices(tailnet, ui, model) { adding = false }
        else -> Devices(tailnet, ui, model, onBack) { adding = true }
    }
}

/** The way in: a credential made in Tailscale's admin console. */
@Composable
private fun ConnectTailnet(tailnet: Tailnet, ui: UiState, model: AppModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var client by remember { mutableStateOf(true) }
    var id by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    val filled = if (client) id.isNotBlank() && secret.isNotBlank() else token.isNotBlank()
    Form(
        R.string.tailscale, ui, onBack, stringResource(R.string.tailscale_connect), filled && !tailnet.busy,
        { scope.launch { tailnet.connect(if (client) TailscaleAccess.Client(id, secret) else TailscaleAccess.Token(token)) } },
    ) {
        if (tailnet.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        tailnet.error?.let { Note(it, isError = true) }
        Hint(stringResource(R.string.tailscale_text))
        FormSection(R.string.tailscale_access) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
                FilterChip(client, { client = true }, { Text(stringResource(R.string.oauth_client)) })
                FilterChip(!client, { client = false }, { Text(stringResource(R.string.access_token)) })
            }
            Hint(stringResource(if (client) R.string.oauth_client_text else R.string.access_token_text))
            if (client) {
                SideButton(R.string.oauth_how, R.drawable.ic_globe) { openPage(context, ABOUT_CLIENTS, model) }
                Field(stringResource(R.string.client_id), id) { id = it }
                Field(stringResource(R.string.client_secret), secret, secret = true) { secret = it }
            } else {
                SideButton(R.string.open_keys, R.drawable.ic_globe) { openPage(context, KEYS, model) }
                Field(stringResource(R.string.access_token), token, secret = true) { token = it }
            }
        }
        Hint(stringResource(R.string.tailscale_kept))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Devices(tailnet: Tailnet, ui: UiState, model: AppModel, onBack: () -> Unit, onAdd: () -> Unit) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var forgetting by remember { mutableStateOf(false) }
    var updating by remember { mutableStateOf(false) }
    val devices = tailnet.devices.orEmpty()
    val moved = devices.filter { it.staleAddress != null }
    val found = remember(devices, query) {
        val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
        devices.filter { device ->
            val text = (listOf(device.label, device.name, device.os, device.user) + device.addresses + device.tags)
                .joinToString(" ").lowercase()
            words.all { it in text }
        }
    }
    Scaffold(
        topBar = {
            PageBar(stringResource(R.string.tailscale), onBack) {
                IconButton({ scope.launch { tailnet.read() } }, enabled = !tailnet.busy) {
                    Glyph(R.drawable.ic_refresh, stringResource(R.string.refresh))
                }
                MoreMenu(listOf(MenuEntry(R.string.tailscale_forget, R.drawable.ic_delete, isDanger = true) { forgetting = true }))
            }
        },
        bottomBar = {
            if (tailnet.chosen.isNotEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                        .padding(horizontal = Space.page, vertical = Space.small),
                    Alignment.Center,
                ) {
                    Button(onAdd, Modifier.widthIn(max = Space.widest).fillMaxWidth().heightIn(min = 52.dp)) {
                        val count = tailnet.chosen.size
                        Text(pluralStringResource(R.plurals.add_devices, count, count), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { insets ->
        Column(Modifier.padding(insets).consumeWindowInsets(insets).fillMaxSize()) {
            Status(ui)
            if (tailnet.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                tailnet.error?.let {
                    item { Note(it, isError = true, Modifier.padding(horizontal = Space.page, vertical = Space.small)) }
                }
                if (tailnet.devices == null) {
                    if (tailnet.busy) item { Quiet { Text(stringResource(R.string.tailnet_reading), Modifier.padding(Space.page)) } }
                    return@LazyColumn
                }
                if (devices.isEmpty()) {
                    item { EmptyState(R.string.tailnet_empty, R.string.tailnet_empty_text) { Picture(R.drawable.ic_devices) } }
                    return@LazyColumn
                }
                item { SearchField(query) { query = it } }
                if (moved.isNotEmpty()) item { Moved(moved.size) { updating = true } }
                if (found.isEmpty()) {
                    item { EmptyState(R.string.nothing_found, R.string.nothing_found_text) { Picture(R.drawable.ic_devices) } }
                }
                rows(found, { it.id }) { device, shape -> DeviceRow(device, shape, tailnet) }
            }
        }
    }
    if (forgetting) {
        AlertDialog(
            onDismissRequest = { forgetting = false },
            title = { Text(stringResource(R.string.tailscale_forget_question)) },
            text = { Text(stringResource(R.string.tailscale_forget_text)) },
            confirmButton = {
                TextButton({
                    forgetting = false
                    scope.launch { tailnet.forget() }
                }) { Text(stringResource(R.string.forget_it), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ forgetting = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (updating) UpdateQuestion(moved, { updating = false }) { model.updateHosts(moved) }
}

@Composable
private fun Moved(count: Int, onUpdate: () -> Unit) = Column(
    Modifier.padding(horizontal = Space.page).padding(bottom = Space.gap), Arrangement.spacedBy(Space.small),
) {
    Note(pluralStringResource(R.plurals.devices_moved, count, count))
    SideButton(R.string.update_addresses, R.drawable.ic_refresh, onClick = onUpdate)
}

@Composable
private fun DeviceRow(device: TailnetDevice, shape: Shape, tailnet: Tailnet) {
    val isHost = device.hostId != null
    val isChosen = device.id in tailnet.chosen
    val toggle = { if (isChosen) tailnet.chosen -= device.id else tailnet.chosen += device.id }
    ItemRow(
        device.label,
        shape,
        icon = { BrandTile(device.brand) },
        selected = isChosen,
        onClick = if (isHost) null else toggle,
        trailing = if (isHost) null else {
            { Checkbox(isChosen, { toggle() }) }
        },
    ) {
        Text(listOf(device.name, device.addresses.firstOrNull().orEmpty()).filter { it.isNotEmpty() }.joinToString("\n"))
        val seen = device.lastSeen
        val state = when {
            device.online -> stringResource(R.string.device_online)
            seen != null -> stringResource(
                R.string.device_seen,
                DateUtils.getRelativeTimeSpanString(seen * 1000, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS),
            )
            else -> stringResource(R.string.device_offline)
        }
        val about = listOf(device.os, device.tags.joinToString(" ").ifEmpty { device.user }).filter { it.isNotEmpty() }
        Text((listOf(state) + about).joinToString(" · "), color = if (device.online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        val stale = device.staleAddress
        if (stale != null) {
            Text(stringResource(R.string.device_moved, stale), color = MaterialTheme.colorScheme.tertiary)
        } else if (isHost) {
            Text(stringResource(R.string.device_is_host))
        }
    }
}

@Composable
private fun UpdateQuestion(moved: List<TailnetDevice>, onClose: () -> Unit, onUpdate: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text(stringResource(R.string.update_question)) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(Space.gap)) {
            moved.forEach { device ->
                Column {
                    Text(device.label, style = MaterialTheme.typography.titleSmall)
                    Text("${device.staleAddress} → ${device.newAddress}")
                }
            }
        }
    },
    confirmButton = {
        TextButton({
            onClose()
            onUpdate()
        }) { Text(stringResource(R.string.update_addresses)) }
    },
    dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
)

/** How the chosen devices become hosts. */
@Composable
private fun AddDevices(tailnet: Tailnet, ui: UiState, model: AppModel, onBack: () -> Unit) {
    var user by remember { mutableStateOf("") }
    var key by remember { mutableStateOf<String?>(null) }
    var byName by remember { mutableStateOf(true) }
    val chosen = tailnet.devices.orEmpty().filter { it.id in tailnet.chosen }
    Form(
        R.string.tailscale, ui, onBack, pluralStringResource(R.plurals.add_devices, chosen.size, chosen.size), chosen.isNotEmpty(),
        { model.addHosts(chosen, TailnetHosts(user, key, byName)) },
    ) {
        RowGroup {
            chosen.forEach { device ->
                ItemRow(device.label, icon = { BrandTile(device.brand) }) {
                    val address = if (byName) device.name.ifEmpty { null } else device.addresses.firstOrNull()
                    Text(address ?: device.addresses.firstOrNull() ?: device.name)
                }
            }
        }
        FormSection(R.string.address) {
            Toggle(R.string.by_name, byName) { byName = it }
            Hint(stringResource(R.string.by_name_text))
        }
        FormSection(R.string.login) {
            Field(stringResource(R.string.log_in_as), user) { user = it }
            Choice(
                stringResource(R.string.key), ui.library.keys.find { it.id == key }, ui.library.keys, { it.label },
                stringResource(R.string.no_key),
            ) { key = it?.id }
            Hint(stringResource(R.string.tailscale_ssh_text))
        }
    }
}

/** The page on which the server wants the person to log in. Only a tap opens
 *  it, and the dialog ends when the server has decided. */
@Composable
fun LoginPageDialog(question: Question.LoginPage, model: AppModel) {
    val context = LocalContext.current
    val page = question.page
    AlertDialog(
        onDismissRequest = { question.answer.complete(Unit) },
        icon = { Glyph(R.drawable.ic_globe) },
        title = { Text(stringResource(R.string.login_page_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(Space.gap)) {
                Text(stringResource(R.string.login_page_text, page.host, page.site))
                Text(
                    page.text,
                    Modifier.background(MaterialTheme.colorScheme.surfaceContainerLowest, MaterialTheme.shapes.small)
                        .fillMaxWidth().padding(Space.gap),
                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                )
                Hint(stringResource(R.string.login_page_waits))
            }
        },
        confirmButton = {
            TextButton({ openPage(context, page.url, model) }) { Text(stringResource(R.string.login_page_open)) }
        },
        dismissButton = {
            TextButton({ question.answer.complete(Unit) }) { Text(stringResource(R.string.cancel)) }
        },
        // A stray tap after coming back from the browser would end the login.
        properties = DialogProperties(dismissOnClickOutside = false),
    )
}

/** After [error]: whether it is only that Tailscale is off. */
@Composable
fun VpnHint(host: Host, ui: UiState, error: String?) {
    if (error == null) return
    val context = LocalContext.current
    val off = remember(error, host) { needsTailscale(host, ui.library.hosts) && !isVpnOn(context) }
    if (!off) return
    Note(stringResource(R.string.vpn_hint))
    val open = remember { context.packageManager.getLaunchIntentForPackage(TAILSCALE_APP) } ?: return
    SideButton(R.string.open_tailscale, R.drawable.ic_link) {
        try {
            context.startActivity(open)
        } catch (_: ActivityNotFoundException) {
            // Removed just now.
        }
    }
}
