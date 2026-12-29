package dev.oryxisandroid

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.Snippet
import uniffi.oryxis_mobile.TerminalKey

private val background = Color(0xFF0E1211)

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
    val status by tab.status.collectAsStateWithLifecycle()
    val session by tab.session.collectAsStateWithLifecycle()
    val selecting by tab.selecting.collectAsStateWithLifecycle()
    var choosing by remember { mutableStateOf(false) }

    BackHandler { model.show(null as Tab?) }
    AskForNotifications(model.settings)
    LaunchedEffect(tab, session) {
        view.tab = tab
        val shell = session ?: return@LaunchedEffect
        view.fit()
        if (tab.status.value == Tab.Status.Open) view.showKeyboard()
        while (true) {
            view.show(withContext(Dispatchers.Default) { Screen(shell.frame()) })
            tab.changed.receive()
            // One read per drawn frame, however fast the output comes.
            withFrameNanos {}
        }
    }

    Column(Modifier.fillMaxSize().background(background).safeDrawingPadding()) {
        Tabs(tab, ui, model) { choosing = true }
        AndroidView(
            { view },
            // Clipped: the view fills its background, and would fill all of it.
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 2.dp).clipToBounds(),
        )
        QuietNotice(tab)
        when (val now = status) {
            Tab.Status.Connecting -> Row(
                Modifier.fillMaxWidth().padding(12.dp),
                Arrangement.spacedBy(12.dp),
                Alignment.CenterVertically,
            ) {
                CircularProgressIndicator()
                Text(stringResource(R.string.connecting, tab.host.hostname), Modifier.weight(1f))
                TextButton({ model.close(tab) }) { Text(stringResource(R.string.cancel)) }
            }
            is Tab.Status.Ended -> Column(Modifier.fillMaxWidth().padding(12.dp)) {
                if (now.error != null) {
                    Text(now.error, color = MaterialTheme.colorScheme.error)
                } else {
                    Text(stringResource(R.string.session_ended))
                }
                Row {
                    TextButton({ model.reconnect(tab) }) { Text(stringResource(R.string.reconnect)) }
                    TextButton({ model.close(tab) }) { Text(stringResource(R.string.close)) }
                }
            }
            Tab.Status.Open -> if (selecting) SelectionBar(tab, model) else KeyRow(tab, view, model)
        }
    }
    if (choosing) {
        SnippetSheet(ui.library.snippets, { choosing = false }) { snippet, run ->
            choosing = false
            tab.paste(snippet.command)
            if (run) tab.key(TerminalKey.Enter)
        }
    }
}

@Composable
private fun Tabs(tab: Tab, ui: UiState, model: AppModel, onSnippets: () -> Unit) =
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton({ model.show(null as Tab?) }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
        }
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            ui.tabs.forEach {
                FilterChip(it === tab, { model.show(it) }, { Text(it.host.label) })
            }
        }
        if (tab.host.protocol.overSsh) {
            IconButton({ model.browse(tab.host) }) {
                Icon(painterResource(R.drawable.ic_folder), stringResource(R.string.files))
            }
        }
        IconButton(onSnippets) { Icon(Icons.AutoMirrored.Filled.List, stringResource(R.string.snippets)) }
        IconButton({ model.close(tab) }) { Icon(Icons.Filled.Close, stringResource(R.string.close)) }
    }

/** The keys a phone's keyboard lacks. */
@Composable
private fun KeyRow(tab: Tab, view: TerminalView, model: AppModel) {
    val held by tab.held.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(4.dp),
        Arrangement.spacedBy(4.dp),
    ) {
        Cap(stringResource(R.string.key_esc)) { tab.key(TerminalKey.Escape) }
        Cap(stringResource(R.string.key_tab)) { tab.key(TerminalKey.Tab) }
        Cap(stringResource(R.string.key_ctrl), held.ctrl) { tab.held.value = held.copy(ctrl = !held.ctrl) }
        Cap(stringResource(R.string.key_alt), held.alt) { tab.held.value = held.copy(alt = !held.alt) }
        Cap("←", repeats = true) { tab.key(TerminalKey.Left) }
        Cap("↓", repeats = true) { tab.key(TerminalKey.Down) }
        Cap("↑", repeats = true) { tab.key(TerminalKey.Up) }
        Cap("→", repeats = true) { tab.key(TerminalKey.Right) }
        Cap(stringResource(R.string.paste)) { model.clipboard()?.let(tab::paste) }
        Cap(stringResource(R.string.keyboard)) { view.showKeyboard() }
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
private fun Cap(label: String, on: Boolean = false, repeats: Boolean = false, onPress: () -> Unit) {
    val press by rememberUpdatedState(onPress)
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (on) colors.primary else colors.surfaceVariant)
            .defaultMinSize(minWidth = 44.dp, minHeight = 44.dp)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                onClick {
                    press()
                    true
                }
            }
            .pointerInput(repeats) {
                awaitEachGesture {
                    awaitFirstDown()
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
                    repeating?.cancel()
                    if (up != null && !repeated) press()
                }
            },
        Alignment.Center,
    ) {
        Text(label, Modifier.padding(horizontal = 10.dp), color = if (on) colors.onPrimary else colors.onSurfaceVariant)
    }
}

@Composable
private fun SelectionBar(tab: Tab, model: AppModel) = Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
    TextButton({
        tab.session.value?.selectedText()?.let(model::copy)
        tab.clearSelection()
    }) { Text(stringResource(R.string.copy)) }
    TextButton({ tab.session.value?.selectAll() }) { Text(stringResource(R.string.select_all)) }
    TextButton({ model.clipboard()?.let(tab::paste) }) { Text(stringResource(R.string.paste)) }
    TextButton(tab::clearSelection) { Text(stringResource(R.string.done)) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SnippetSheet(snippets: List<Snippet>, onClose: () -> Unit, onChoose: (Snippet, Boolean) -> Unit) =
    ModalBottomSheet(onClose) {
        LazyColumn {
            if (snippets.isEmpty()) item { Text(stringResource(R.string.no_snippets), Modifier.padding(16.dp)) }
            items(snippets, key = { it.id }) { snippet ->
                ListItem(
                    headlineContent = { Text(snippet.label) },
                    supportingContent = {
                        if (snippet.simple) CommandLine(snippet) else Text(stringResource(R.string.several_steps))
                    },
                    trailingContent = {
                        if (snippet.simple) {
                            Row {
                                TextButton({ onChoose(snippet, false) }) { Text(stringResource(R.string.insert)) }
                                TextButton({ onChoose(snippet, true) }) { Text(stringResource(R.string.run)) }
                            }
                        }
                    },
                )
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
