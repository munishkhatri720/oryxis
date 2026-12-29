package dev.oryxisandroid

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import uniffi.oryxis_mobile.Peer
import uniffi.oryxis_mobile.SyncSettings

/** What the engine calls a phone nobody named. */
private const val UNNAMED = "Android"

@Composable
fun Sync(ui: UiState, model: AppModel, onBack: () -> Unit) {
    val copies = ui.copies ?: return Form(R.string.device_sync, ui, onBack) {}
    val saved = copies.settings
    var draft by remember(saved) {
        mutableStateOf(if (saved.deviceName == UNNAMED) saved.copy(deviceName = Build.MODEL ?: UNNAMED) else saved)
    }
    Form(
        R.string.device_sync, ui, onBack, stringResource(R.string.save), draft != saved,
        { model.save(draft) },
    ) {
        Hint(stringResource(R.string.sync_text))
        // The switch acts at once; the fields wait for Save.
        FormSection {
            Toggle(R.string.sync_on, draft.enabled) {
                draft = draft.copy(enabled = it, secrets = draft.secrets || it)
                model.save(draft)
            }
        }
        if (saved.enabled) {
            copies.sync.serverError?.takeIf { saved.server.isNotEmpty() }?.let {
                Note(stringResource(R.string.relay_error, it), isError = true)
            }
            if (copies.sync.peers.isNotEmpty()) {
                SectionLabel(stringResource(R.string.paired_devices))
                RowGroup { copies.sync.peers.forEach { PeerRow(it, ui, model) } }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
                SideButton(R.string.pair_device, R.drawable.ic_add) { model.show(Page.Pair) }
                if (copies.sync.peers.isNotEmpty()) {
                    SideButton(R.string.sync_now, R.drawable.ic_refresh, !copies.sync.working) { model.syncNow() }
                }
            }
        }
        if (draft.enabled) SyncFields(draft) { draft = it }
    }
}

@Composable
private fun SyncFields(draft: SyncSettings, onChange: (SyncSettings) -> Unit) {
    FormSection(R.string.this_phone) {
        Field(stringResource(R.string.device_name), draft.deviceName) { onChange(draft.copy(deviceName = it)) }
        Toggle(R.string.sync_secrets, draft.secrets) { onChange(draft.copy(secrets = it)) }
        Hint(stringResource(R.string.sync_secrets_text))
    }
    FormSection(R.string.relay) {
        Hint(stringResource(R.string.relay_text))
        Field(stringResource(R.string.relay_address), draft.server, keyboard = KeyboardType.Uri) {
            onChange(draft.copy(server = it))
        }
        Field(stringResource(R.string.relay_token), draft.token, secret = true) { onChange(draft.copy(token = it)) }
    }
}

@Composable
private fun Toggle(name: Int, on: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Switch, onValueChange = onChange),
    Arrangement.SpaceBetween,
    Alignment.CenterVertically,
) {
    Text(stringResource(name), Modifier.weight(1f).padding(end = Space.gap), style = MaterialTheme.typography.titleMedium)
    Switch(on, null)
}

@Composable
private fun PeerRow(peer: Peer, ui: UiState, model: AppModel) {
    var asking by remember { mutableStateOf(false) }
    ItemRow(
        peer.name,
        icon = { IconTile(R.drawable.ic_devices) },
        trailing = {
            TextButton({ asking = true }, enabled = !ui.busy) { Text(stringResource(R.string.remove)) }
        },
    ) { Text(peer.error ?: stringResource(R.string.last_synced, ago(peer.lastSynced))) }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(R.string.remove_device_question, peer.name)) },
            text = { Text(stringResource(R.string.remove_device_text)) },
            confirmButton = {
                TextButton({
                    asking = false
                    model.remove(peer)
                }) { Text(stringResource(R.string.remove)) }
            },
            dismissButton = { TextButton({ asking = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
fun PairDevice(ui: UiState, model: AppModel) = Form(R.string.pair_device, ui, { model.show(Page.Sync) }) {
    val offer = ui.offer
    if (offer != null) {
        Hint(stringResource(R.string.offer_text))
        Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(Space.page), Alignment.CenterHorizontally) {
            QrCode(offer.link)
            Text(offer.code, style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Monospace)
            SideButton(R.string.copy_link, R.drawable.ic_copy) { model.copy(offer.link) }
        }
        return@Form
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { it.contents?.let(model::follow) }
    val prompt = stringResource(R.string.scan_prompt)
    FormSection {
        Text(stringResource(R.string.pair_text))
        SideButton(R.string.scan_code, R.drawable.ic_scan, !ui.busy) {
            model.leavingBriefly = true
            scanner.launch(
                ScanOptions()
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt(prompt)
                    .setBeepEnabled(false)
                    .setOrientationLocked(false),
            )
        }
        var link by remember { mutableStateOf("") }
        Field(stringResource(R.string.pairing_link), link) { link = it }
        OutlinedButton({ model.pairWith(link) }, enabled = !ui.busy && link.isNotBlank()) {
            Text(stringResource(R.string.pair))
        }
    }

    val nearby = ui.copies?.sync?.nearby.orEmpty()
    if (nearby.isNotEmpty()) {
        FormSection(R.string.nearby_devices) {
            Hint(stringResource(R.string.nearby_text))
            var address by remember(nearby) { mutableStateOf(nearby.singleOrNull()) }
            var code by remember { mutableStateOf("") }
            Choice(stringResource(R.string.nearby), address, nearby, { it }) { address = it }
            Field(stringResource(R.string.pairing_code), code, keyboard = KeyboardType.Number) { code = it }
            OutlinedButton(
                { address?.let { model.pairNearby(it, code) } },
                enabled = !ui.busy && address != null && code.isNotBlank(),
            ) { Text(stringResource(R.string.pair)) }
        }
    }
    SideButton(R.string.show_code, R.drawable.ic_scan, !ui.busy) { model.offerPairing() }
}

@Composable
private fun QrCode(text: String) {
    val code = remember(text) { QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0) }
    // Dark on light with a margin, or many scanners do not see it.
    Canvas(Modifier.background(Color.White, MaterialTheme.shapes.medium).padding(12.dp).size(220.dp)) {
        val cell = size.width / code.width
        for (y in 0 until code.height) {
            for (x in 0 until code.width) {
                // A little larger, so that no gap shows between two.
                if (code.get(x, y)) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
            }
        }
    }
}

/** A link says who to trust with every password: never used unasked. */
@Composable
fun LinkDialog(model: AppModel) = AlertDialog(
    onDismissRequest = { model.answerLink(false) },
    title = { Text(stringResource(R.string.link_question)) },
    text = { Text(stringResource(R.string.link_text)) },
    confirmButton = { TextButton({ model.answerLink(true) }) { Text(stringResource(R.string.pair)) } },
    dismissButton = { TextButton({ model.answerLink(false) }) { Text(stringResource(R.string.cancel)) } },
)
