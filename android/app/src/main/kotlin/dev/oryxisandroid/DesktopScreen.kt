package dev.oryxisandroid

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.DesktopKind
import uniffi.oryxis_mobile.DesktopSession
import uniffi.oryxis_mobile.TerminalKey

@Composable
fun DesktopScreen(desktop: Desktop, model: AppModel) {
    val context = LocalContext.current
    val view = remember { DesktopView(context) }
    val status by desktop.status.collectAsStateWithLifecycle()
    val session by desktop.session.collectAsStateWithLifecycle()
    val lost by desktop.lost.collectAsStateWithLifecycle()
    // Held sideways the desktop has the whole screen, until asked for more.
    val sideways = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var controls by remember { mutableStateOf(false) }
    val full = sideways && !controls && status == Tab.Status.Open

    BackHandler { model.show(null as Page?) }
    AskForNotifications(model.settings)
    HideSystemBars(full)
    LaunchedEffect(desktop, session) {
        view.desktop = desktop
        val open = session ?: return@LaunchedEffect
        // On the view's thread, whichever one runs the effects: a test's do not.
        withContext(Dispatchers.Main.immediate) { read(desktop, open, view) }
    }
    // Nothing stays pressed on a desktop nobody is looking at.
    DisposableEffect(session) { onDispose { session?.releaseAll() } }

    // As around a shell: dark in every theme.
    AppTheme(isDark = true) {
        Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = MaterialTheme.colorScheme.onSurface) {
            Column(if (full) Modifier.imePadding() else Modifier.safeDrawingPadding()) {
                if (!full) Bar(desktop, view, model, if (sideways) ({ controls = false }) else null)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView({ view }, Modifier.fillMaxSize().clipToBounds())
                    if (full) {
                        IconButton(
                            { controls = true },
                            Modifier.align(Alignment.TopEnd).padding(Space.gap).background(Color.Black.copy(alpha = 0.5f), CircleShape),
                        ) { Icon(Icons.Filled.MoreVert, stringResource(R.string.desktop_controls)) }
                    }
                }
                when (val now = status) {
                    Tab.Status.Connecting -> Wait(stringResource(R.string.connecting, desktop.host.hostname)) {
                        TextButton({ model.close(desktop) }) { Text(stringResource(R.string.cancel)) }
                    }
                    is Tab.Status.Ended -> Panel {
                        if (now.error != null) {
                            Text(now.error, color = MaterialTheme.colorScheme.error)
                        } else {
                            Text(stringResource(R.string.session_ended), style = MaterialTheme.typography.titleMedium)
                        }
                        VpnHint(desktop.host, model.ui.collectAsStateWithLifecycle().value, now.error)
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
                            Button({ model.openDesktop(desktop.host) }) { Text(stringResource(R.string.reconnect)) }
                            TextButton({ model.close(desktop) }) { Text(stringResource(R.string.close)) }
                        }
                    }
                    Tab.Status.Open -> when {
                        lost -> Wait(stringResource(R.string.desktop_reconnecting)) {}
                        !full && !desktop.viewOnly -> DesktopKeys(desktop, view)
                    }
                }
            }
        }
    }
}

/** Keep the view's picture up to date. */
private suspend fun read(desktop: Desktop, session: DesktopSession, view: DesktopView): Nothing {
    var whole = true
    while (true) {
        val changes = withContext(Dispatchers.Default) { session.changes(whole) }
        whole = false
        view.show(changes)
        // A few at a time, so a large picture is never in memory twice.
        for (some in changes.tiles.chunked(16)) {
            withContext(Dispatchers.Default) { some.map { it to session.tile(it) } }
                .forEach { (tile, pixels) -> view.show(tile, pixels) }
        }
        desktop.changed.receive()
        // One read per drawn frame, however fast the changes come.
        withFrameNanos {}
    }
}

@Composable
private fun Wait(text: String, action: @Composable () -> Unit) = Panel {
    Row(Modifier.heightIn(min = 48.dp), Arrangement.spacedBy(Space.page), Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
        Text(text, Modifier.weight(1f))
        action()
    }
}

@Composable
private fun HideSystemBars(hide: Boolean) {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(hide) {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (hide) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { if (hide) bars.show(WindowInsetsCompat.Type.systemBars()) }
    }
}

/** [onFull] goes back to the whole screen, where there is that. */
@Composable
private fun Bar(desktop: Desktop, view: DesktopView, model: AppModel, onFull: (() -> Unit)?) =
    Row(Modifier.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        var gestures by remember { mutableStateOf(false) }
        val status by desktop.status.collectAsStateWithLifecycle()
        IconButton({ model.show(null as Page?) }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
        }
        HostIcon(desktop.host, 32.dp)
        Text(
            desktop.host.label, Modifier.weight(1f).padding(start = Space.gap), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium,
        )
        if (onFull != null) TextButton(onFull) { Text(stringResource(R.string.desktop_full_screen)) }
        val touchpad by desktop.touchpad.collectAsStateWithLifecycle()
        val session by desktop.session.collectAsStateWithLifecycle()
        MoreMenu(
            buildList {
                session.takeIf { status == Tab.Status.Open }?.let { open ->
                    if (!desktop.viewOnly) addAll(inputEntries(desktop, open, touchpad, view, model) { gestures = true })
                    add(MenuEntry(R.string.desktop_show_all, R.drawable.ic_scan, act = view::showAll))
                }
                add(MenuEntry(R.string.disconnect, R.drawable.ic_close) { model.close(desktop) })
            },
        )
        if (gestures) GesturesDialog(desktop) { gestures = false }
    }

private fun inputEntries(
    desktop: Desktop,
    session: DesktopSession,
    touchpad: Boolean,
    view: DesktopView,
    model: AppModel,
    onGestures: () -> Unit,
) = buildList {
    val mode = if (touchpad) R.string.desktop_use_touch else R.string.desktop_use_touchpad
    add(MenuEntry(mode, R.drawable.ic_pointer) { desktop.touchpad.value = !touchpad })
    add(MenuEntry(R.string.desktop_gestures, R.drawable.ic_select, act = onGestures))
    add(
        MenuEntry(R.string.key_ctrl_alt_del, R.drawable.ic_keyboard) {
            desktop.key(TerminalKey.Delete, noDesktopModifiers.copy(ctrl = true, alt = true))
        },
    )
    add(MenuEntry(R.string.desktop_type_clipboard, R.drawable.ic_text) { model.clipboard()?.let { desktop.text(it) } })
    if (desktop.host.desktop?.clipboard == true) {
        add(MenuEntry(R.string.desktop_send_clipboard, R.drawable.ic_paste) { model.clipboard()?.let(session::offerText) })
    }
    if (view.isResizable) {
        add(
            MenuEntry(R.string.desktop_fit, R.drawable.ic_desktop) {
                val size = DesktopSize.of(desktop.host.desktop?.kind ?: DesktopKind.VNC, view.width, view.height)
                session.resize(size.width, size.height, size.scale)
            },
        )
    }
}

@Composable
private fun GesturesDialog(desktop: Desktop, onClose: () -> Unit) {
    val touchpad by desktop.touchpad.collectAsStateWithLifecycle()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.desktop_gestures)) },
        text = { Text(stringResource(if (touchpad) R.string.desktop_touchpad_text else R.string.desktop_touch_text)) },
        confirmButton = { TextButton(onClose) { Text(stringResource(R.string.done)) } },
    )
}

/** The keys a phone's keyboard lacks. */
@Composable
private fun DesktopKeys(desktop: Desktop, view: DesktopView) {
    val held by desktop.held.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)
            .horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 4.dp),
        Arrangement.spacedBy(5.dp),
        Alignment.CenterVertically,
    ) {
        Cap(stringResource(R.string.keyboard), icon = R.drawable.ic_keyboard) { view.showKeyboard() }
        Cap(stringResource(R.string.key_esc)) { desktop.key(TerminalKey.Escape) }
        Cap(stringResource(R.string.key_tab)) { desktop.key(TerminalKey.Tab) }
        Cap(stringResource(R.string.key_ctrl), held.ctrl) { desktop.held.value = held.copy(ctrl = !held.ctrl) }
        Cap(stringResource(R.string.key_alt), held.alt) { desktop.held.value = held.copy(alt = !held.alt) }
        Cap(stringResource(R.string.key_shift), held.shift) { desktop.held.value = held.copy(shift = !held.shift) }
        Cap(stringResource(R.string.key_win), held.win, onPress = desktop::win)
        Cap("←", repeats = true) { desktop.key(TerminalKey.Left) }
        Cap("↓", repeats = true) { desktop.key(TerminalKey.Down) }
        Cap("↑", repeats = true) { desktop.key(TerminalKey.Up) }
        Cap("→", repeats = true) { desktop.key(TerminalKey.Right) }
        Cap(stringResource(R.string.key_del), repeats = true) { desktop.key(TerminalKey.Delete) }
        Cap(stringResource(R.string.key_home)) { desktop.key(TerminalKey.Home) }
        Cap(stringResource(R.string.key_end)) { desktop.key(TerminalKey.End) }
        Cap(stringResource(R.string.key_pgup), repeats = true) { desktop.key(TerminalKey.PageUp) }
        Cap(stringResource(R.string.key_pgdn), repeats = true) { desktop.key(TerminalKey.PageDown) }
        for (n in 1..12) Cap("F$n") { desktop.key(TerminalKey.Function(n.toUByte())) }
    }
}

/** Before anything is sent to a server that offers no encryption. */
@Composable
fun UnencryptedDialog(question: Question.Unencrypted) = AlertDialog(
    onDismissRequest = { question.answer.complete(false) },
    icon = { Glyph(R.drawable.ic_warning) },
    iconContentColor = MaterialTheme.colorScheme.tertiary,
    title = { Text(stringResource(R.string.unencrypted_title)) },
    text = { Text(stringResource(R.string.unencrypted_text, question.host.label)) },
    confirmButton = {
        TextButton({ question.answer.complete(true) }) { Text(stringResource(R.string.unencrypted_connect)) }
    },
    dismissButton = { TextButton({ question.answer.complete(false) }) { Text(stringResource(R.string.cancel)) } },
)
