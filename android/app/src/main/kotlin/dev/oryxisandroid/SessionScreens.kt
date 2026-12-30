package dev.oryxisandroid

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.Host

/** The host as it is now: its system was recognized, or it was edited, since
 *  it was connected to. */
fun UiState.latest(host: Host) = library.hosts.find { it.id == host.id } ?: host

/** The host's name, or that of the container the shell is in. */
fun Tab.name(ui: UiState) = container?.name ?: ui.latest(host).label

/** What was opened and not closed yet: shells, remote desktops and file browsers. */
@Composable
fun Sessions(ui: UiState, model: AppModel, onHosts: () -> Unit) =
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = Space.page)) {
        if (ui.tabs.isEmpty() && ui.browsers.isEmpty() && ui.desktops.isEmpty()) {
            item {
                EmptyState(R.string.no_sessions, R.string.no_sessions_text, stringResource(R.string.choose_host), onHosts) {
                    Picture(R.drawable.ic_session)
                }
            }
        }
        if (ui.tabs.isNotEmpty()) {
            label { stringResource(R.string.shells) }
            rows(ui.tabs) { tab, shape ->
                val status by tab.status.collectAsStateWithLifecycle()
                SessionRow(ui.latest(tab.host), status, shape, { model.show(tab) }, tab.name(ui)) { model.close(tab) }
            }
        }
        if (ui.desktops.isNotEmpty()) {
            label { stringResource(R.string.remote_desktops) }
            rows(ui.desktops) { desktop, shape ->
                val status by desktop.status.collectAsStateWithLifecycle()
                SessionRow(ui.latest(desktop.host), status, shape, { model.show(Page.Desktop(desktop)) }) { model.close(desktop) }
            }
        }
        if (ui.browsers.isNotEmpty()) {
            label { stringResource(R.string.files) }
            rows(ui.browsers) { browser, shape ->
                val status by browser.status.collectAsStateWithLifecycle()
                SessionRow(ui.latest(browser.host), status, shape, { model.show(Page.Files(browser)) }) { model.close(browser) }
            }
        }
    }

@Composable
private fun SessionRow(
    host: Host,
    status: Tab.Status,
    shape: Shape,
    onOpen: () -> Unit,
    name: String = host.label,
    onClose: () -> Unit,
) = ItemRow(
    name,
    shape,
    icon = { HostIcon(host) },
    onClick = onOpen,
    trailing = { IconButton(onClose) { Glyph(R.drawable.ic_close, stringResource(R.string.close), 22.dp) } },
) {
    val colors = MaterialTheme.colorScheme
    when (status) {
        Tab.Status.Connecting -> Text(stringResource(R.string.connecting, host.hostname), color = colors.tertiary)
        Tab.Status.Open -> Text(address(host), maxLines = 1, overflow = TextOverflow.Ellipsis)
        is Tab.Status.Ended -> if (status.error != null) {
            Text(status.error, color = colors.error)
        } else {
            Text(stringResource(R.string.session_ended))
        }
    }
}
