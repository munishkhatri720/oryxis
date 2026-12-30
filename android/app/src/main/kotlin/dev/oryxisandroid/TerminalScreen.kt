package dev.oryxisandroid

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.Snippet
import uniffi.oryxis_mobile.TerminalKey

@Composable
fun TerminalScreen(tab: Tab, ui: UiState, model: AppModel) {
    val context = LocalContext.current
    val view = remember {
        TerminalView(
            context,
            model.settings,
            object : TerminalView.Clipboard {
                override fun copy(text: String) = model.copy(text)

                override fun paste() {
                    model.clipboard()?.let { model.ui.value.current?.paste(it) }
                }
            },
        )
    }
    view.isHapticFeedbackEnabled = LocalHaptics.current
    val status by tab.status.collectAsStateWithLifecycle()
    val session by tab.session.collectAsStateWithLifecycle()
    val selecting by tab.selecting.collectAsStateWithLifecycle()
    var choosing by remember { mutableStateOf(false) }

    BackHandler { model.show(null as Tab?) }
    AskForNotifications(model.settings)
    val streamer = LocalStreamer.current
    LaunchedEffect(tab, session, streamer) {
        view.tab = tab
        view.streamer = streamer
        val shell = session ?: return@LaunchedEffect
        view.fit()
        if (tab.status.value == Tab.Status.Open) view.showKeyboard()
        while (true) {
            val screen = withContext(Dispatchers.Default) { Screen(shell.frame(), streamer) }
            view.show(screen)
            tab.ground.value = screen.frame.background.toInt()
            tab.changed.receive()
            // One read per drawn frame, however fast the output comes.
            withFrameNanos {}
        }
    }

    // The terminal has its own colours, and what is around it goes with them.
    val background = Color(tab.ground.collectAsStateWithLifecycle().value)
    AppTheme(isDark = background.luminance() < 0.5f) {
        Surface(Modifier.fillMaxSize(), color = background, contentColor = MaterialTheme.colorScheme.onSurface) {
            Column(Modifier.safeDrawingPadding()) {
                Bar(tab, ui, model) { choosing = true }
                AndroidView(
                    { view },
                    // Clipped: the view fills its background, and would fill all of it.
                    Modifier.weight(1f).fillMaxWidth().padding(horizontal = 2.dp).clipToBounds().feelsItself(),
                )
                QuietNotice(tab)
                when (val now = status) {
                    Tab.Status.Connecting -> Panel {
                        Row(
                            Modifier.heightIn(min = 48.dp), Arrangement.spacedBy(Space.page), Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                            Text(stringResource(R.string.connecting, tab.host.hostname), Modifier.weight(1f))
                            TextButton({ model.close(tab) }) { Text(stringResource(R.string.cancel)) }
                        }
                    }
                    is Tab.Status.Ended -> Panel {
                        if (now.error != null) {
                            Text(now.error, color = MaterialTheme.colorScheme.error)
                        } else {
                            Text(stringResource(R.string.session_ended), style = MaterialTheme.typography.titleMedium)
                        }
                        VpnHint(tab.host, ui, now.error)
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
                            Button({ model.reconnect(tab) }) { Text(stringResource(R.string.reconnect)) }
                            TextButton({ model.close(tab) }) { Text(stringResource(R.string.close)) }
                        }
                    }
                    Tab.Status.Open -> if (selecting) SelectionBar(tab, model) else KeyRow(tab, view, model)
                }
            }
        }
        if (choosing) {
            SnippetSheet(ui.library.snippets, openShells(ui.tabs).size > 1, { choosing = false }) { snippet, run ->
                choosing = false
                if (run == null) model.show(Page.RunSnippet(snippet)) else model.send(snippet.command, listOf(tab), run)
            }
        }
    }
}

/** What the connection has to say, in the place of the keys. */
@Composable
fun Panel(content: @Composable ColumnScope.() -> Unit) = Surface(
    Modifier.fillMaxWidth().padding(Space.small), MaterialTheme.shapes.large, MaterialTheme.colorScheme.surfaceContainer,
) { Column(Modifier.padding(horizontal = Space.page, vertical = Space.gap), Arrangement.spacedBy(Space.small), content = content) }

/** One shell: its name. Several: a strip to change between them. */
@Composable
private fun Bar(tab: Tab, ui: UiState, model: AppModel, onSnippets: () -> Unit) =
    Row(Modifier.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ model.show(null as Tab?) }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
        }
        if (ui.tabs.size > 1) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
                ui.tabs.forEach { TabChip(it, ui.latest(it.host), it.name(ui), it === tab) { model.show(it) } }
            }
        } else {
            val host = ui.latest(tab.host)
            Row(
                Modifier.weight(1f).padding(start = 4.dp), Arrangement.spacedBy(Space.gap), Alignment.CenterVertically,
            ) {
                HostIcon(host, 32.dp)
                Column {
                    Text(
                        tab.name(ui), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        address(host), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
        IconButton(onSnippets) { Glyph(R.drawable.ic_snippet, stringResource(R.string.snippets)) }
        MoreMenu(
            listOfNotNull(
                MenuEntry(R.string.files, R.drawable.ic_folder) { model.browse(tab.host) }
                    .takeIf { tab.host.protocol.overSsh },
                MenuEntry(R.string.terminal_look, R.drawable.ic_appearance) { model.show(Page.TerminalLook) },
                MenuEntry(R.string.new_shell, R.drawable.ic_add) { model.connect(tab.host) },
                streamerEntry(model),
                MenuEntry(R.string.close, R.drawable.ic_close) { model.close(tab) },
            ),
        )
    }

@Composable
private fun TabChip(tab: Tab, host: Host, name: String, isFront: Boolean, onClick: () -> Unit) {
    val status by tab.status.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    val place = remember { BringIntoViewRequester() }
    LaunchedEffect(isFront) { if (isFront) place.bringIntoView() }
    Row(
        Modifier
            .bringIntoViewRequester(place)
            .heightIn(min = 48.dp)
            .selectable(isFront, role = Role.Tab, onClick = onClick)
            .padding(vertical = 5.dp)
            .background(if (isFront) colors.secondaryContainer else colors.surfaceContainer, MaterialTheme.shapes.small)
            .padding(start = 7.dp, top = 7.dp, end = 12.dp, bottom = 7.dp),
        Arrangement.spacedBy(Space.small),
        Alignment.CenterVertically,
    ) {
        HostIcon(host, 22.dp)
        Text(
            name,
            Modifier.widthIn(max = 140.dp),
            when {
                status is Tab.Status.Ended -> colors.onSurfaceVariant.copy(alpha = 0.7f)
                isFront -> colors.onSecondaryContainer
                else -> colors.onSurfaceVariant
            },
            textDecoration = if (status is Tab.Status.Ended) TextDecoration.LineThrough else null,
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
        )
    }
}

/** The keys a phone's keyboard lacks. */
@Composable
private fun KeyRow(tab: Tab, view: TerminalView, model: AppModel) {
    val held by tab.held.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)
            .horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 4.dp),
        Arrangement.spacedBy(5.dp),
        Alignment.CenterVertically,
    ) {
        Cap(stringResource(R.string.key_esc)) { tab.key(TerminalKey.Escape) }
        Cap(stringResource(R.string.key_tab)) { tab.key(TerminalKey.Tab) }
        Cap(stringResource(R.string.key_ctrl), held.ctrl) { tab.held.value = held.copy(ctrl = !held.ctrl) }
        Cap(stringResource(R.string.key_alt), held.alt) { tab.held.value = held.copy(alt = !held.alt) }
        Cap("←", repeats = true) { tab.key(TerminalKey.Left) }
        Cap("↓", repeats = true) { tab.key(TerminalKey.Down) }
        Cap("↑", repeats = true) { tab.key(TerminalKey.Up) }
        Cap("→", repeats = true) { tab.key(TerminalKey.Right) }
        Cap(stringResource(R.string.paste), icon = R.drawable.ic_paste) { model.clipboard()?.let(tab::paste) }
        Cap(stringResource(R.string.keyboard), icon = R.drawable.ic_keyboard) { view.showKeyboard() }
        for (char in listOf("/", "-", "|", "~", "_", ":")) Cap(char) { tab.text(char) }
        Cap(stringResource(R.string.key_home)) { tab.key(TerminalKey.Home) }
        Cap(stringResource(R.string.key_end)) { tab.key(TerminalKey.End) }
        Cap(stringResource(R.string.key_pgup), repeats = true) { tab.key(TerminalKey.PageUp) }
        Cap(stringResource(R.string.key_pgdn), repeats = true) { tab.key(TerminalKey.PageDown) }
        Cap(stringResource(R.string.key_del), repeats = true) { tab.key(TerminalKey.Delete) }
        for (n in 1..12) Cap("F$n") { tab.key(TerminalKey.Function(n.toUByte())) }
    }
}

/** One key. It acts when released, or again and again while held. */
@Composable
fun Cap(
    label: String,
    /** For a key that stays down until the next one; `null` for the others. */
    on: Boolean? = null,
    repeats: Boolean = false,
    @DrawableRes icon: Int? = null,
    onPress: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val press by rememberUpdatedState {
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        onPress()
    }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var pressed by remember { mutableStateOf(false) }
    val content = if (on == true) colors.onPrimary else colors.onSurface
    Box(
        Modifier
            .clip(MaterialTheme.shapes.small)
            .background(
                when {
                    on == true -> colors.primary
                    pressed -> colors.surfaceBright
                    else -> colors.surfaceContainerHigh
                },
            )
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (on != null) selected = on
                if (icon != null) contentDescription = label
                onClick {
                    press()
                    true
                }
            }
            .feelsItself()
            .pointerInput(repeats) {
                awaitEachGesture {
                    awaitFirstDown()
                    pressed = true
                    var repeated = false
                    val repeating = if (!repeats) null else scope.launch {
                        delay(400)
                        repeated = true
                        while (true) {
                            press()
                            delay(60)
                        }
                    }
                    // Null when the row was scrolled instead.
                    val up = waitForUpOrCancellation()
                    pressed = false
                    repeating?.cancel()
                    if (up != null && !repeated) press()
                }
            },
        Alignment.Center,
    ) {
        if (icon != null) {
            Glyph(icon, size = 22.dp, tint = content)
        } else {
            Text(label, Modifier.padding(horizontal = 10.dp), content, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun SelectionBar(tab: Tab, model: AppModel) = Row(
    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(vertical = 4.dp),
    Arrangement.SpaceEvenly,
) {
    val button = @Composable { name: Int, icon: Int, act: () -> Unit ->
        TextButton(act, Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Glyph(icon, size = 20.dp)
                Text(stringResource(name), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    button(R.string.copy, R.drawable.ic_copy) {
        tab.session.value?.selectedText()?.let(model::copy)
        tab.clearSelection()
    }
    button(R.string.select_all, R.drawable.ic_select) { tab.session.value?.selectAll() }
    button(R.string.paste, R.drawable.ic_paste) { model.clipboard()?.let(tab::paste) }
    button(R.string.done, R.drawable.ic_check, tab::clearSelection)
}

/** [onChoose] gets whether to press Enter, or `null` to ask for more first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SnippetSheet(
    snippets: List<Snippet>,
    /** There are other shells it could go to. */
    several: Boolean,
    onClose: () -> Unit,
    onChoose: (Snippet, Boolean?) -> Unit,
) =
    ModalBottomSheet(onClose) {
        LazyColumn(contentPadding = PaddingValues(bottom = Space.page)) {
            if (snippets.isEmpty()) {
                item { EmptyState(R.string.no_snippets, R.string.no_snippets_text) { Picture(R.drawable.ic_snippet) } }
            } else {
                label { stringResource(R.string.snippets) }
            }
            if (several) item { Box(Modifier.padding(horizontal = Space.page)) { Hint(stringResource(R.string.tap_for_several)) } }
            rows(snippets, { it.id }) { snippet, shape ->
                val asks = snippet.variables.isNotEmpty()
                ItemRow(
                    snippet.label,
                    shape,
                    onClick = if (snippet.simple && (asks || several)) ({ onChoose(snippet, null) }) else null,
                    trailing = if (!snippet.simple || asks) null else {
                        {
                            Row {
                                TextButton({ onChoose(snippet, false) }) { Text(stringResource(R.string.insert)) }
                                TextButton({ onChoose(snippet, true) }) { Text(stringResource(R.string.run)) }
                            }
                        }
                    },
                ) { if (snippet.simple) CommandLine(snippet) else Text(stringResource(R.string.several_steps)) }
            }
        }
    }

/** Once: connections run without it, only unannounced. */
@Composable
fun AskForNotifications(settings: Settings) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    val asker = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
        if (granted != PackageManager.PERMISSION_GRANTED && !settings.askedForNotifications) {
            settings.askedForNotifications = true
            asker.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
