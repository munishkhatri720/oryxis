package dev.oryxisandroid

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private const val SOURCE = "https://github.com/munishkhatri720/oryxis"

@Composable
fun SettingsList(ui: UiState, model: AppModel) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Column(Modifier.widthIn(max = Space.widest).padding(horizontal = Space.page).padding(bottom = Space.page)) {
        Part(R.string.part_security) { Security(ui, model) }
        Part(R.string.part_backup) { BackupAndSync(ui, model) }
        Part(R.string.part_appearance) {
            Look(model.settings)
            Live(model.settings)
            val haptics by model.settings.haptics.collectAsStateWithLifecycle()
            SwitchEntry(R.string.haptics, R.string.haptics_text, R.drawable.ic_vibration, haptics, onChange = model.settings::setHaptics)
            val theme by model.settings.terminalTheme.collectAsStateWithLifecycle()
            Entry(R.string.terminal_look, theme.ifEmpty { stringResource(R.string.standard_colors) }, R.drawable.ic_terminal) {
                model.show(Page.TerminalLook)
            }
        }
        Part(R.string.part_data) {
            Entry(R.string.export_file, stringResource(R.string.export_summary), R.drawable.ic_upload) {
                model.show(Page.ExportFile)
            }
            Entry(R.string.import_file, stringResource(R.string.import_summary), R.drawable.ic_download) {
                model.show(Page.ImportFile)
            }
            Entry(R.string.ssh_config, stringResource(R.string.ssh_config_summary), R.drawable.ic_server) {
                model.show(Page.SshConfig)
            }
        }
        Part(R.string.about) {
            val context = LocalContext.current
            val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
            ItemRow(stringResource(R.string.app_name), icon = { IconTile(R.drawable.ic_terminal) }) {
                Text(stringResource(R.string.about_text, version))
            }
            Entry(R.string.source_code, SOURCE.removePrefix("https://"), R.drawable.ic_snippet) {
                openPage(context, SOURCE, model)
            }
        }
    }
}

@Composable
private fun Part(@StringRes title: Int, rows: @Composable () -> Unit) {
    SectionLabel(stringResource(title), Modifier.padding(top = Space.small))
    RowGroup { rows() }
}

@Composable
private fun Security(ui: UiState, model: AppModel) {
    val isOn by model.biometrics.isOn.collectAsStateWithLifecycle()
    val available = remember { model.biometrics.isAvailable() }
    // Turning it on needs the password, which only unlocking asks for.
    SwitchEntry(
        R.string.biometric_unlock,
        when {
            isOn -> R.string.biometric_on
            available -> R.string.biometric_off
            else -> R.string.biometric_missing
        },
        R.drawable.ic_fingerprint, isOn, enabled = isOn,
    ) { if (!it) model.biometrics.turnOff() }

    val minutes by model.settings.lockAfterMinutes.collectAsStateWithLifecycle()
    val now = stringResource(R.string.lock_now)
    val resources = LocalResources.current
    val name = { it: Int -> if (it == 0) now else resources.getQuantityString(R.plurals.minutes, it, it) }
    var choosing by remember { mutableStateOf(false) }
    Box {
        Entry(R.string.auto_lock, name(minutes), R.drawable.ic_timer) { choosing = true }
        DropdownMenu(choosing, { choosing = false }, shape = MaterialTheme.shapes.medium) {
            listOf(0, 1, 5, 15, 60).forEach {
                DropdownMenuItem(
                    { Text(name(it)) },
                    {
                        choosing = false
                        model.settings.setLockAfter(it)
                    },
                    trailingIcon = if (it != minutes) null else {
                        { Glyph(R.drawable.ic_check, stringResource(R.string.chosen)) }
                    },
                )
            }
        }
    }

    val screenshots by model.settings.screenshotsAllowed.collectAsStateWithLifecycle()
    SwitchEntry(
        R.string.screenshots, if (screenshots) R.string.screenshots_on else R.string.screenshots_off,
        R.drawable.ic_screenshot, screenshots, onChange = model.settings::allowScreenshots,
    )
    val streamer by model.settings.streamer.collectAsStateWithLifecycle()
    SwitchEntry(
        R.string.streamer, if (streamer) R.string.streamer_on else R.string.streamer_off,
        R.drawable.ic_eye, streamer, onChange = model.settings::setStreamer,
    )
    Entry(R.string.known_servers, ui.library.servers.size.toString(), R.drawable.ic_shield) { model.show(Page.Servers) }
}

@Composable
private fun BackupAndSync(ui: UiState, model: AppModel) {
    Entry(
        R.string.cloud_backup,
        ui.copies?.let { copies ->
            problemOf(copies.backup) ?: stringResource(R.string.backed_up, ago(copies.backup?.lastSuccess))
        },
        R.drawable.ic_cloud,
    ) { model.show(Page.Backup) }
    Entry(
        R.string.device_sync,
        ui.copies?.let { copies ->
            val peers = copies.sync.peers.map { it.name }
            when {
                !copies.settings.enabled -> stringResource(R.string.off)
                peers.isEmpty() -> stringResource(R.string.no_devices)
                else -> peers.joinToString()
            }
        },
        R.drawable.ic_devices,
    ) { model.show(Page.Sync) }
}

/** Whether the open connections show around the camera, and how much. */
@Composable
private fun Live(settings: Settings) {
    val chosen by settings.liveMode.collectAsStateWithLifecycle()
    val context = LocalContext.current
    ItemRow(stringResource(R.string.live_status), icon = { IconTile(R.drawable.ic_timer) }) {
        Text(
            stringResource(
                when (chosen) {
                    LiveMode.Full -> R.string.live_full_help
                    LiveMode.Counts -> R.string.live_counts_help
                    LiveMode.Off -> R.string.live_off_help
                },
            ),
        )
        val all = LiveMode.entries
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = Space.small)) {
            all.forEachIndexed { at, mode ->
                SegmentedButton(
                    mode == chosen, { settings.setLiveMode(mode) }, SegmentedButtonDefaults.itemShape(at, all.size),
                    icon = {},
                ) {
                    Text(
                        stringResource(
                            when (mode) {
                                LiveMode.Full -> R.string.live_full
                                LiveMode.Counts -> R.string.live_counts
                                LiveMode.Off -> R.string.live_off
                            },
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
        val manager = remember { context.getSystemService(NotificationManager::class.java) }
        if (chosen != LiveMode.Off && Build.VERSION.SDK_INT >= 36 && !manager.canPostPromotedNotifications()) {
            TextButton(
                {
                    try {
                        context.startActivity(
                            Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName),
                        )
                    } catch (_: ActivityNotFoundException) {
                        // Some makers leave that screen out: the app's own then.
                        context.startActivity(
                            Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName),
                        )
                    }
                },
            ) { Text(stringResource(R.string.live_allow)) }
        }
    }
}

@Composable
private fun Look(settings: Settings) {
    val chosen by settings.appearance.collectAsStateWithLifecycle()
    ItemRow(stringResource(R.string.theme), icon = { IconTile(R.drawable.ic_appearance) }) {
        val all = Appearance.entries
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = Space.small)) {
            all.forEachIndexed { at, look ->
                SegmentedButton(
                    look == chosen, { settings.setAppearance(look) }, SegmentedButtonDefaults.itemShape(at, all.size),
                    icon = {},
                ) {
                    Text(
                        stringResource(
                            when (look) {
                                Appearance.System -> R.string.theme_system
                                Appearance.Dark -> R.string.theme_dark
                                Appearance.Light -> R.string.theme_light
                            },
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun Entry(@StringRes name: Int, summary: String?, icon: Int, onClick: () -> Unit) =
    ItemRow(stringResource(name), icon = { IconTile(icon) }, onClick = onClick) { Text(summary.orEmpty()) }

@Composable
private fun SwitchEntry(
    @StringRes title: Int,
    @StringRes summary: Int,
    icon: Int,
    on: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    val name = stringResource(title)
    ItemRow(
        name,
        icon = { IconTile(icon) },
        trailing = {
            Switch(
                on, onChange, Modifier.padding(horizontal = Space.small).semantics { contentDescription = name },
                enabled = enabled,
            )
        },
    ) { Text(stringResource(summary)) }
}

@Composable
fun Servers(ui: UiState, model: AppModel, onBack: () -> Unit) = Form(R.string.known_servers, ui, onBack) {
    if (ui.library.servers.isEmpty()) {
        EmptyState(R.string.no_servers, R.string.no_servers_text) { Picture(R.drawable.ic_shield) }
        return@Form
    }
    Hint(stringResource(R.string.known_servers_hint))
    RowGroup {
        ui.library.servers.forEach { server ->
            ItemRow(
                "${server.hostname}:${server.port}",
                trailing = {
                    TextButton({ model.forget(server) }, enabled = !ui.busy) { Text(stringResource(R.string.forget)) }
                },
            ) {
                Text(
                    "${server.keyType}\n${server.fingerprint}", fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
