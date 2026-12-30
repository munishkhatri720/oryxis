package dev.oryxisandroid

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.HostKeyDecision

private enum class Place(@StringRes val title: Int, @DrawableRes val icon: Int) {
    // The bottom bar.
    Hosts(R.string.hosts, R.drawable.ic_server),
    Sessions(R.string.sessions, R.drawable.ic_session),
    Snippets(R.string.snippets, R.drawable.ic_snippet),

    // Behind the three dots.
    Keys(R.string.keys, R.drawable.ic_key),
    Forwards(R.string.forwards, R.drawable.ic_forward),
    Storage(R.string.object_storage, R.drawable.ic_bucket),
    Settings(R.string.settings, R.drawable.ic_settings);

    companion object {
        val tabs = listOf(Hosts, Sessions, Snippets)
        val others = listOf(Keys, Forwards, Storage, Settings)
    }
}

/** What is in front. */
private data class Shown(val ui: UiState, val tab: Place, val over: Place?) {
    /** The same for as long as it is the same screen. */
    val screen: Any get() = ui.page ?: if (ui.current != null) "shell" else over ?: "tabs"
    val depth get() = if (ui.page != null || ui.current != null) 2 else if (over != null) 1 else 0
}

@Composable
fun App(model: AppModel) {
    val ui by model.ui.collectAsStateWithLifecycle()
    val on by model.settings.streamer.collectAsStateWithLifecycle()
    val streamer = remember(on, ui.library.hosts) { model.streamer() }
    val haptics by model.settings.haptics.collectAsStateWithLifecycle()
    CompositionLocalProvider(
        LocalStreamer provides streamer,
        LocalHaptics provides haptics,
        LocalHapticFeedback provides if (haptics) LocalHapticFeedback.current else noHaptics,
    ) {
        FeelNews(ui, model)
        Screens(ui, model)
    }
}

@Composable
private fun Screens(ui: UiState, model: AppModel) {
    val inShell = ui.phase == Phase.Open && ui.page == null && ui.current != null
    // A shell has a background of its own, and a remote desktop is dark.
    val ground = ui.current?.ground?.collectAsStateWithLifecycle()?.value?.takeIf { inShell }
    val inDesktop = ui.phase == Phase.Open && ui.page is Page.Desktop
    SystemBars(inDesktop || (ground?.let { Color(it) } ?: MaterialTheme.colorScheme.background).luminance() < 0.5f)
    Surface(Modifier.fillMaxSize().feelsTaps()) {
        // Never faded: what a vault held is gone from the screen at once.
        when (ui.phase) {
            // Empty for a moment; for good only if the vault cannot be opened.
            Phase.Loading -> Column(Modifier.safeDrawingPadding()) { ui.error?.let { Note(it, isError = true, Modifier.padding(16.dp)) } }
            Phase.Create -> if (ui.page == Page.Restore) {
                Restore(ui, model) { model.show(null as Page?) }
            } else {
                CreateVault(ui, model)
            }
            Phase.Locked -> UnlockVault(ui, model)
            Phase.Open -> OpenVault(ui, model)
        }
    }
}

@Composable
private fun OpenVault(ui: UiState, model: AppModel) {
    // For who has the app from a version that did not ask at the first start.
    AskForNotifications(model.settings)
    // Kept here, so a form or a shell returns to the place it left.
    var tab by rememberSaveable { mutableStateOf(Place.Hosts) }
    var over by rememberSaveable { mutableStateOf<Place?>(null) }
    val closed = remember { mutableStateSetOf<String>() }
    val places = rememberSaveableStateHolder()
    // The system's setting to remove animations ends these at once.
    AnimatedContent(
        Shown(ui, tab, over),
        transitionSpec = {
            val way = if (targetState.depth >= initialState.depth) 1 else -1
            (fadeIn(tween(220)) + slideInHorizontally(tween(220)) { way * it / 12 }) togetherWith
                (fadeOut(tween(120)) + slideOutHorizontally(tween(220)) { -way * it / 12 }) using null
        },
        contentKey = { it.screen },
    ) { shown ->
        when (val page = shown.ui.page) {
            null -> if (shown.ui.current != null) {
                TerminalScreen(shown.ui.current, shown.ui, model)
            } else if (shown.over != null) {
                places.SaveableStateProvider(shown.over) { Other(shown.over, shown.ui, model) { over = null } }
            } else {
                Tabs(shown.tab, shown.ui, model, places, closed, { tab = it }) { over = it }
            }
            else -> PageScreen(page, shown.ui, model)
        }
    }
    when (val question = ui.question) {
        is Question.HostKey -> HostKeyDialog(question)
        is Question.Login -> LoginDialog(question)
        is Question.LoginPage -> LoginPageDialog(question, model)
        is Question.Unencrypted -> UnencryptedDialog(question)
        null -> if (ui.link != null) LinkDialog(model) else BackupReminder(ui, model)
    }
}

@Composable
private fun PageScreen(page: Page, ui: UiState, model: AppModel) {
    val back = { model.show(null as Page?) }
    when (page) {
        is Page.EditHost -> EditHost(page.host, ui, model, back, page.copyOf)
        is Page.EditIdentity -> EditIdentity(page.identity, ui, model, back)
        is Page.EditSnippet -> EditSnippet(page.snippet, ui, model, back)
        is Page.EditForward -> EditForward(page.rule, ui, model, back)
        is Page.EditDesktop -> EditDesktop(page.host, ui, model, back, page.copyOf)
        is Page.Desktop -> DesktopScreen(page.desktop, model)
        is Page.Files -> Files(page.browser, ui.copied, model, back)
        is Page.EditStorage -> EditStorage(page.account, ui, model, back)
        is Page.Storage -> StorageScreen(page.storage, model, back)
        is Page.Monitor -> MonitorScreen(page.monitor, ui, back)
        is Page.Containers -> ContainersScreen(page.containers, ui, model, back)
        is Page.Share -> ShareScreen(page.sharing, ui, model, back)
        is Page.Tailscale -> TailscaleScreen(page.tailnet, ui, model, back)
        is Page.RunSnippet -> RunSnippet(page.snippet, ui, model, back)
        Page.TerminalLook -> TerminalLook(ui, model, back)
        Page.SshConfig -> SshConfigImport(ui, model, back)
        Page.GenerateKey -> GenerateKey(ui, model, back)
        Page.ImportKey -> ImportKey(ui, model, back)
        Page.Servers -> Servers(ui, model, back)
        Page.Backup -> Backup(ui, model, back)
        Page.Recovery -> Recovery(ui, model, back)
        Page.Reconnect -> Reconnect(ui, model) { model.show(Page.Backup) }
        Page.ExportFile -> ExportFile(ui, model, back)
        Page.ImportFile -> ImportFile(ui, model, back)
        Page.Sync -> Sync(ui, model, back)
        Page.Pair -> PairDevice(ui, model)
        // Only for a phone without a vault.
        Page.Restore -> Unit
    }
}

/** What the bottom bar leads to. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Tabs(
    tab: Place,
    ui: UiState,
    model: AppModel,
    places: SaveableStateHolder,
    /** The groups of hosts that were folded up. */
    closed: MutableSet<String>,
    onTab: (Place) -> Unit,
    onOther: (Place) -> Unit,
) {
    BackHandler(tab != Place.Hosts) { onTab(Place.Hosts) }
    val low = isLow()
    val open = ui.tabs.size + ui.browsers.size + ui.desktops.size
    val icon = @Composable { place: Place ->
        BadgedBox({
            if (place == Place.Sessions && open > 0) {
                Badge(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
                    Text(open.toString())
                }
            }
        }) { Glyph(place.icon) }
    }
    Row {
        if (low) {
            NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                Place.tabs.forEach {
                    NavigationRailItem(it == tab, { onTab(it) }, { icon(it) }, label = { Text(stringResource(it.title)) })
                }
            }
        }
        Scaffold(
            if (low) Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)) else Modifier,
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(tab.title)) },
                    navigationIcon = {
                        Box(Modifier.padding(start = Space.gap, end = Space.small)) { Mark(32.dp) }
                    },
                    actions = {
                        MoreMenu(
                            Place.others.map { MenuEntry(it.title, it.icon) { onOther(it) } } +
                                streamerEntry(model) +
                                MenuEntry(R.string.tailscale, R.drawable.ic_devices, act = model::tailscale) +
                                MenuEntry(R.string.lock_the_app, R.drawable.ic_lock) { model.lock(byHand = true) },
                        )
                    },
                    expandedHeight = if (low) 48.dp else 64.dp,
                )
            },
            bottomBar = {
                if (!low) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                        Place.tabs.forEach {
                            NavigationBarItem(it == tab, { onTab(it) }, { icon(it) }, label = { Text(stringResource(it.title)) })
                        }
                    }
                }
            },
            floatingActionButton = {
                // An empty list has a button of its own.
                val library = ui.library
                if (tab == Place.Hosts && library.hosts.isNotEmpty()) AddButton { model.show(Page.EditHost(null)) }
                if (tab == Place.Snippets && library.snippets.isNotEmpty()) AddButton { model.show(Page.EditSnippet(null)) }
            },
            contentWindowInsets = WindowInsets.safeDrawing,
        ) { insets ->
            Column(Modifier.padding(insets).consumeWindowInsets(insets)) {
                Status(ui)
                Crossfade(tab) { place ->
                    places.SaveableStateProvider(place) {
                        when (place) {
                            Place.Sessions -> Sessions(ui, model) { onTab(Place.Hosts) }
                            Place.Snippets -> Snippets(ui, model)
                            else -> Hosts(ui, model, closed)
                        }
                    }
                }
            }
        }
    }
}

/** A place behind the three dots. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Other(place: Place, ui: UiState, model: AppModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = { PageBar(stringResource(place.title), onBack) },
        floatingActionButton = {
            when (place) {
                Place.Keys -> AddKeyMenu(model)
                Place.Forwards -> if (ui.library.forwards.isNotEmpty()) AddButton { model.show(Page.EditForward(null)) }
                Place.Storage -> if (ui.library.storages.isNotEmpty()) AddButton { model.show(Page.EditStorage(null)) }
                else -> Unit
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { insets ->
        Column(Modifier.padding(insets).consumeWindowInsets(insets)) {
            Status(ui)
            when (place) {
                Place.Keys -> Keys(ui, model)
                Place.Forwards -> Forwards(ui, model)
                Place.Storage -> Storages(ui, model)
                else -> SettingsList(ui, model)
            }
        }
    }
}

@Composable
private fun AddButton(onClick: () -> Unit) = FloatingActionButton(
    onClick, containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
) { Icon(Icons.Filled.Add, stringResource(R.string.add)) }

@Composable
private fun AddKeyMenu(model: AppModel) {
    var open by remember { mutableStateOf(false) }
    Box {
        AddButton { open = true }
        EntryMenu(
            listOf(
                MenuEntry(R.string.generate_key, R.drawable.ic_key) { model.show(Page.GenerateKey) },
                MenuEntry(R.string.import_key, R.drawable.ic_file) { model.show(Page.ImportKey) },
                MenuEntry(R.string.new_identity, R.drawable.ic_identity) { model.show(Page.EditIdentity(null)) },
            ),
            open,
        ) { open = false }
    }
}

@Composable
private fun HostKeyDialog(question: Question.HostKey) {
    val prompt = question.prompt
    val previous = prompt.previousFingerprint
    val answer = { decision: HostKeyDecision ->
        question.answer.complete(decision)
        Unit
    }
    AlertDialog(
        onDismissRequest = { answer(HostKeyDecision.REJECT) },
        icon = { Glyph(if (previous == null) R.drawable.ic_shield else R.drawable.ic_warning) },
        iconContentColor = MaterialTheme.colorScheme.run { if (previous == null) primary else error },
        title = { Text(stringResource(if (previous == null) R.string.new_host_title else R.string.changed_host_title)) },
        text = {
            OnlySeenTaps()
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (previous == null) R.string.new_host_text else R.string.changed_host_text))
                Text("${prompt.hostname}:${prompt.port} (${prompt.keyType})")
                Text(
                    prompt.fingerprint,
                    Modifier.background(MaterialTheme.colorScheme.surfaceContainerLowest, MaterialTheme.shapes.small)
                        .fillMaxWidth().padding(Space.gap),
                    fontFamily = FontFamily.Monospace,
                )
                previous?.let { Text(stringResource(R.string.previous_fingerprint, it)) }
            }
        },
        // A changed key is refused, until the old one is forgotten in the
        // settings: a decision, not a tap in a hurry.
        confirmButton = {
            if (previous == null) {
                TextButton({ answer(HostKeyDecision.TRUST) }) { Text(stringResource(R.string.trust)) }
            }
        },
        dismissButton = {
            if (previous == null) {
                TextButton({ answer(HostKeyDecision.ONCE) }) { Text(stringResource(R.string.just_once)) }
            }
            TextButton({ answer(HostKeyDecision.REJECT) }) { Text(stringResource(R.string.reject)) }
        },
    )
}

@Composable
private fun LoginDialog(question: Question.Login) {
    val prompt = question.prompt
    val answers = remember(question) { mutableStateListOf(*Array(prompt.fields.size) { "" }) }
    AlertDialog(
        onDismissRequest = { question.answer.complete(null) },
        title = { Text(prompt.title.ifBlank { stringResource(R.string.login) }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                // Only this is ours: the server words the rest as it likes.
                Text(stringResource(R.string.login_for, prompt.host), style = MaterialTheme.typography.bodySmall)
                if (prompt.instructions.isNotBlank()) Text(prompt.instructions)
                prompt.fields.forEachIndexed { i, field ->
                    Field(field.label, answers[i], secret = !field.echo) { answers[i] = it }
                }
            }
        },
        confirmButton = {
            TextButton({ question.answer.complete(answers.toList()) }) { Text(stringResource(R.string.submit)) }
        },
        dismissButton = {
            TextButton({ question.answer.complete(null) }) { Text(stringResource(R.string.cancel)) }
        },
    )
}
