package dev.oryxisandroid

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.BackupAccount
import uniffi.oryxis_mobile.BackupService
import uniffi.oryxis_mobile.BackupStatus
import uniffi.oryxis_mobile.BrowserSignIn
import uniffi.oryxis_mobile.ConfigHost
import uniffi.oryxis_mobile.ConnectPrompts
import uniffi.oryxis_mobile.DesktopKind
import uniffi.oryxis_mobile.Forward
import uniffi.oryxis_mobile.ForwardDraft
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.HostKeyDecision
import uniffi.oryxis_mobile.HostKeyPrompt
import uniffi.oryxis_mobile.Identity
import uniffi.oryxis_mobile.IdentityDraft
import uniffi.oryxis_mobile.Key
import uniffi.oryxis_mobile.KeyKind
import uniffi.oryxis_mobile.KnownServer
import uniffi.oryxis_mobile.LoginPage
import uniffi.oryxis_mobile.LoginPrompt
import uniffi.oryxis_mobile.MobileException
import uniffi.oryxis_mobile.MobileVault
import uniffi.oryxis_mobile.PairingOffer
import uniffi.oryxis_mobile.Peer
import uniffi.oryxis_mobile.RecoverySheet
import uniffi.oryxis_mobile.SavedProxy
import uniffi.oryxis_mobile.ShellActivity
import uniffi.oryxis_mobile.Snippet
import uniffi.oryxis_mobile.SnippetDraft
import uniffi.oryxis_mobile.StorageAccount
import uniffi.oryxis_mobile.StorageDraft
import uniffi.oryxis_mobile.SyncListener
import uniffi.oryxis_mobile.SyncSettings
import uniffi.oryxis_mobile.SyncStatus
import uniffi.oryxis_mobile.TailnetDevice
import uniffi.oryxis_mobile.TailnetHosts
import uniffi.oryxis_mobile.TerminalColors
import uniffi.oryxis_mobile.TerminalKey
import uniffi.oryxis_mobile.isPairingLink
import uniffi.oryxis_mobile.standardTerminalColors

/** How long a shell that ended is told of. */
private const val TELL_LOST = 10 * 60_000L

enum class Phase { Loading, Create, Locked, Open }

/** A form or list opened over the main sections. */
sealed interface Page {
    /** A connection, and those stay: it is there again after the unlock. */
    val outlivesLock get() = this is Desktop || this is Monitor

    /** [copyOf]: a new host that starts as another one is. */
    data class EditHost(val host: Host?, val copyOf: Host? = null) : Page
    data class EditIdentity(val identity: Identity?) : Page
    data class EditSnippet(val snippet: Snippet?) : Page
    data class EditForward(val rule: Forward?) : Page
    data class Files(val browser: Browser) : Page
    data class EditStorage(val account: StorageAccount?) : Page
    data class Storage(val storage: dev.oryxisandroid.Storage) : Page
    data class Monitor(val monitor: dev.oryxisandroid.Monitor) : Page
    data class Containers(val containers: dev.oryxisandroid.Containers) : Page
    data class Share(val sharing: Sharing) : Page
    data class Tailscale(val tailnet: Tailnet) : Page
    data class RunSnippet(val snippet: Snippet) : Page
    data object TerminalLook : Page
    data object SshConfig : Page
    data class EditDesktop(val host: Host?, val copyOf: Host? = null) : Page
    data class Desktop(val desktop: dev.oryxisandroid.Desktop) : Page
    data object GenerateKey : Page
    data object ImportKey : Page
    data object Servers : Page

    /** Get the vault back on a new phone: over the first screen. */
    data object Restore : Page
    data object Backup : Page
    data object Recovery : Page

    /** Sign in again for the backup that is connected. */
    data object Reconnect : Page
    data object ExportFile : Page
    data object ImportFile : Page
    data object Sync : Page
    data object Pair : Page
}

/** A question the engine is waiting on. */
sealed interface Question {
    data class HostKey(val prompt: HostKeyPrompt, val answer: CompletableDeferred<HostKeyDecision>) : Question
    data class Login(val prompt: LoginPrompt, val answer: CompletableDeferred<List<String>?>) : Question
    data class LoginPage(val page: uniffi.oryxis_mobile.LoginPage, val answer: CompletableDeferred<Unit>) : Question
    data class Unencrypted(val host: Host, val answer: CompletableDeferred<Boolean>) : Question
}

/** What the open vault holds. */
data class Library(
    val hosts: List<Host> = emptyList(),
    val groups: List<String> = emptyList(),
    val keys: List<Key> = emptyList(),
    val identities: List<Identity> = emptyList(),
    val snippets: List<Snippet> = emptyList(),
    val servers: List<KnownServer> = emptyList(),
    val forwards: List<Forward> = emptyList(),
    val proxies: List<SavedProxy> = emptyList(),
    val themes: List<TerminalColors> = emptyList(),
    val storages: List<StorageAccount> = emptyList(),
)

/** Where the vault is kept besides this phone. */
data class Copies(
    /** `null` while no backup is connected. */
    val backup: BackupStatus?,
    val sync: SyncStatus,
    val settings: SyncSettings,
)

/** A sign-in under way; [page] is what the browser has to open. */
data class SignIn(val service: BackupService, val page: String?)

data class UiState(
    val phase: Phase = Phase.Loading,
    val busy: Boolean = false,
    val error: String? = null,
    val library: Library = Library(),
    /** `null` until it was read. */
    val copies: Copies? = null,
    val page: Page? = null,
    /** The account a backup is being set up with. */
    val account: BackupAccount? = null,
    /** Signing in to that account in the browser. */
    val signIn: SignIn? = null,
    /** The code this phone shows for another device to pair with. */
    val offer: PairingOffer? = null,
    /** A pairing link that was opened or scanned, not yet agreed to. */
    val link: String? = null,
    val question: Question? = null,
    val tabs: List<Tab> = emptyList(),
    /** The tab in front, or `null` for the main sections. */
    val current: Tab? = null,
    val browsers: List<Browser> = emptyList(),
    /** Files to paste, chosen in one of [browsers]. */
    val copied: Copied? = null,
    /** The port forwards that were turned on, by their rule. */
    val forwards: Map<String, ForwardRun> = emptyMap(),
    val desktops: List<Desktop> = emptyList(),
    /** The object storages that were opened. */
    val storages: List<Storage> = emptyList(),
) {
    val monitor get() = (page as? Page.Monitor)?.monitor
}

/** Lives as long as the process. Called on the main thread. */
class AppModel(private val app: Application) : ConnectPrompts, SyncListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val state = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = state.asStateFlow()

    val settings = Settings(app)
    val screenLock = ScreenLock(app)

    /** `null` while the addresses of servers may be seen. */
    fun streamer(): Streamer? =
        if (settings.streamer.value) Streamer(state.value.library.hosts.map { it.hostname }) else null

    /** The connections that are open or opening, by the names of their hosts. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val open: Flow<List<String>> = state.map { ui ->
        ui.tabs.map { it.host.label to it.status } + ui.browsers.map { it.host.label to it.status } +
            ui.forwards.values.map { it.name to it.status } + ui.desktops.map { it.host.label to it.status } + listOfNotNull(ui.monitor?.let { it.host.label to it.status })
    }.distinctUntilChanged().flatMapLatest { all ->
        if (all.isEmpty()) {
            flowOf(emptyList())
        } else {
            combine(all.map { it.second }) { now -> all.map { it.first }.filterIndexed { at, _ -> now[at] !is Tab.Status.Ended } }
        }
    }.distinctUntilChanged()

    /** The last shell that ended while the app was not in sight. */
    private val lost = MutableStateFlow<Lost?>(null)

    /** What came of the copies that ended while the app was not in sight. */
    private val copied = MutableStateFlow<CopyEnd?>(null)

    /** Each time the last of some copies ends. */
    val copiesEnded = MutableSharedFlow<CopyEnd>(extraBufferCapacity = 1)

    private val doing = MutableStateFlow<Doing?>(null)
    private var away: Job? = null

    private fun canSeeMonitor() =
        settings.liveMode.value == LiveMode.Full && app.getSystemService(PowerManager::class.java).isInteractive

    private fun canSeeNumbers() = canSeeMonitor() && state.value.phase == Phase.Open

    /** What the person looks at, besides a shell. */
    private fun onScreen(): Doing? {
        val ui = state.value
        ui.monitor?.takeIf { it.status.value !is Tab.Status.Ended }?.let {
            return Doing.Watching(it.host.id, it.host.label, it.host.protocol.overSsh, it.samples.value.lastOrNull())
        }
        // The files that are open behind other things, when there is nothing else.
        val browser = (ui.page as? Page.Files)?.browser ?: ui.browsers.lastOrNull()
            .takeIf { ui.tabs.all { it.status.value is Tab.Status.Ended } }
        return browser?.takeIf { it.status.value == Tab.Status.Open }
            ?.let { Doing.Browsing(it.host.id, it.host.label, it.directory.value) }
    }

    /** Ctrl+C for what runs on [hostId]. */
    fun interrupt(hostId: String) {
        state.value.tabs.filter { it.host.id == hostId && it.session.value?.activity() is ShellActivity.Running }
            .forEach(Tab::interrupt)
    }

    /** The shells and the files of [hostId]. */
    fun disconnectHost(hostId: String) {
        state.value.tabs.filter { it.host.id == hostId }.forEach { it.disconnect() }
        state.value.browsers.filter { it.host.id == hostId }.forEach { it.close() }
        if (state.value.monitor?.host?.id == hostId) state.update { it.copy(page = null) }
    }

    /** What the notification of the open connections tells. */
    val live: Flow<LiveStatus> =
        combine(
            open, copying(state.map { it.browsers + it.storages }), lost, state.map { it.phase }.distinctUntilChanged(),
            combine(copied, doing, ::Pair),
        ) { hosts, copying, lost, phase, (copied, doing) ->
            // Locked, the app shows nothing of the vault, there neither.
            val told = phase == Phase.Open
            LiveStatus(
                hosts.size, if (told) hosts.distinct().filter { it.isNotEmpty() } else emptyList(),
                if (told) copying else copying?.copy(name = ""), if (told) lost else lost?.copy(name = ""),
                if (told) copied else copied?.copy(name = ""), if (told) doing else doing?.nameless(),
            )
        }.distinctUntilChanged()

    /** The service being signed in to. */
    val signingIn: Flow<BackupService?> = state.map { it.signIn?.service }.distinctUntilChanged()

    private lateinit var vault: MobileVault

    init {
        scope.launch {
            watchCopies(state.map { it.browsers + it.storages }) { end ->
                copiesEnded.tryEmit(end)
                if (leftAt == null) return@watchCopies
                copied.value = end
                scope.launch {
                    delay(TELL_LOST)
                    copied.compareAndSet(end, null)
                }
            }
        }
        work {
            // Left by a process that was ended in the middle of a transfer.
            Browser.transferFolder(app).deleteRecursively()
            vault = MobileVault.open(app.filesDir.resolve("vault.db").path)
            state.update { it.copy(phase = if (vault.isInitialized()) Phase.Locked else Phase.Create) }
        }
    }

    // The vault.

    /** Sealed for a vault that is not there yet: a restore that failed is
     *  tried again without another scan. */
    private var prepared: String? = null

    /** Make what a new vault opens with, and have the phone's lock keep it.
     *  Before the vault is there: one that nothing opens would be lost. */
    private suspend fun prepare(activity: Activity): String? = withContext(Dispatchers.Main) {
        prepared?.let { return@withContext it }
        val secret = ScreenLock.newSecret()
        if (!screenLock.keep(activity, secret)) return@withContext null
        settings.setTypedPassword(false)
        secret.also { prepared = it }
    }

    fun create(activity: Activity) = work {
        val secret = prepare(activity) ?: return@work
        vault.create(secret)
        prepared = null
        // The phone is the only copy until there is a backup.
        opened(Page.Backup)
    }

    /** What came of the last try to open it with the phone's lock. */
    private val opening = MutableStateFlow<ScreenLock.Opened?>(null)
    val lastOpening = opening.asStateFlow()

    /** The system's question is on the screen, or behind another app. */
    var isAsking = false
        private set

    fun unlock(activity: Activity) = work {
        val opened = withContext(Dispatchers.Main) {
            isAsking = true
            try {
                screenLock.open(activity)
            } finally {
                isAsking = false
            }
        }
        opening.value = opened
        if (opened !is ScreenLock.Opened.Secret) return@work
        opening.value = null
        try {
            vault.unlock(opened.secret)
        } catch (e: MobileException.WrongPassword) {
            // Mistyped when it was sealed: the person knows the right one.
            if (settings.typedPassword.value) withContext(Dispatchers.Main) { screenLock.forget() }
            throw e
        }
        opened()
    }

    /** The way into a vault from before the phone's lock was all there is.
     *  From then on that lock opens it. */
    fun unlock(activity: Activity, password: String) = work {
        vault.unlock(password)
        val keep = !screenLock.isKept.value || opening.value == ScreenLock.Opened.Lost
        if (keep && screenLock.isAvailable()) withContext(Dispatchers.Main) { screenLock.keep(activity, password) }
        opening.value = null
        opened()
    }

    /** Delete a vault that cannot be opened any more, for a new one or the
     *  one from the backup. */
    fun startOver(restoring: Boolean) = work {
        withContext(Dispatchers.Main) { disconnectAll() }
        vault.lock()
        vault.close()
        val file = app.filesDir.resolve("vault.db")
        // The journal first: left alone, it would be taken for the new one's.
        listOf("-wal", "-shm", "-journal", "").forEach { File(file.path + it).delete() }
        withContext(Dispatchers.Main) { screenLock.forget() }
        prepared = null
        opening.value = null
        settings.toldOfBackup(at = 0)
        vault = MobileVault.open(file.path)
        state.update {
            it.copy(
                phase = Phase.Create, page = if (restoring) Page.Restore else null, tabs = emptyList(), current = null,
                browsers = emptyList(), forwards = emptyMap(), desktops = emptyList(), storages = emptyList(),
            )
        }
    }

    /** Whether the lock screen asks for a scan by itself: not right after
     *  the person locked the vault by hand. */
    var scanAtOnce = true
        private set

    /** Forget the key and everything read with it. Connections stay open. */
    fun lock(byHand: Boolean = false) {
        if (state.value.phase != Phase.Open) return
        scanAtOnce = !byHand
        cancelSignIn()
        vault.lock()
        hearNetwork(false)
        state.value.browsers.forEach(Browser::forgetUnfinished)
        val busy = state.value.storages.filter(Storage::locked)
        state.update {
            it.copy(
                phase = Phase.Locked, storages = busy, library = Library(), copies = null, account = null, offer = null,
                page = it.page?.takeIf(Page::outlivesLock), error = null,
            )
        }
    }

    private var leftAt: Long? = null
    private var pendingLock: Job? = null

    /** The app opened a system screen (a file picker) and will be back. */
    var leavingBriefly = false

    /** How long the vault stays open after leaving, as of then: a sign-in
     *  that ended meanwhile was still a reason to wait. */
    private var leftFor = 0L

    fun leftForeground() {
        leftFor = lockDelay()
        leftAt = SystemClock.elapsedRealtime().also(::lockAfterLeaving)
        away?.cancel()
        away = scope.launch {
            // The one that was on the screen before the others.
            val shells = { state.value.run { listOfNotNull(current) + (tabs.reversed() - setOfNotNull(current)) } }
            Away(shells, ::onScreen, ::canSeeNumbers).watch { doing.value = it }
        }
    }

    private fun lockAfterLeaving(at: Long) {
        pendingLock?.cancel()
        pendingLock = scope.launch {
            delay(at + leftFor - SystemClock.elapsedRealtime())
            lock()
        }
    }

    fun enteredForeground() {
        scanAtOnce = true
        pendingLock?.cancel()
        // The timer stands still while the phone sleeps; the clock does not.
        leftAt?.let { if (SystemClock.elapsedRealtime() - it >= leftFor) lock() }
        leftAt = null
        leavingBriefly = false
        away?.cancel()
        doing.value = null
        // What is open and what is not can be seen now.
        forgetLost()
        goWhereWanted()
    }

    fun forgetLost() {
        lost.value = null
        copied.value = null
    }

    /** The host to go to, once the app is there and unlocked, and what of
     *  it: an action of [MainActivity]. Connected again if it ended. */
    private var wanted: Pair<String, String>? = null

    fun goTo(hostId: String, what: String) {
        wanted = hostId to what
        goWhereWanted()
    }

    private fun goWhereWanted() {
        wantedShares?.takeIf { leftAt == null && state.value.phase == Phase.Open }?.let { (id, stop) ->
            wantedShares = null
            state.value.library.hosts.find { it.id == id }?.let { share(it, stop) }
        }
        val (id, what) = wanted ?: return
        if (leftAt != null || state.value.phase != Phase.Open) return
        wanted = null
        val host = state.value.library.hosts.find { it.id == id }
        if (what == MainActivity.FILES) {
            host?.let(::browse)
            return
        }
        if (what == MainActivity.MONITOR) {
            val monitor = state.value.monitor
            if (monitor?.host?.id != id) host?.let(::monitor)
            else if (monitor.status.value is Tab.Status.Ended) monitor.reconnect()
            return
        }
        val tabs = state.value.tabs.filter { it.host.id == id }
        val open = tabs.find { it.status.value !is Tab.Status.Ended }
        when {
            open != null -> show(open)
            tabs.isNotEmpty() -> reconnect(tabs.last())
            // Android ended the app meanwhile, and its shells with it.
            host != null -> connect(host)
            else -> return
        }
        state.update { it.copy(page = null) }
    }

    /** Tell of the end of [tab], unless the person sees it or wanted it. */
    private suspend fun watch(tab: Tab) {
        tab.status.first { it is Tab.Status.Ended }
        if (!tab.ended && leftAt != null) tellLost(Lost(tab.host.id, tab.host.label, MainActivity.SHELL))
    }

    private suspend fun tellLost(told: Lost) {
        lost.value = told
        delay(TELL_LOST)
        // Another one may have ended since.
        lost.compareAndSet(told, null)
    }

    private fun lockDelay(): Long {
        val minutes = settings.lockAfterMinutes.value
        val least = when {
            // A password and a second factor take a while.
            state.value.signIn != null -> 5
            leavingBriefly -> 2
            else -> 0
        }
        return maxOf(minutes, least) * 60_000L
    }

    // What it holds.

    fun show(page: Page?) {
        if (state.value.offer != null) vault.cancelPairing()
        cancelSignIn()
        state.update { it.copy(page = page, account = null, offer = null, error = null) }
    }

    fun save(draft: HostDraft) = edit { vault.saveHost(draft) }

    fun delete(host: Host) = edit { vault.deleteHost(host.id) }

    fun generateKey(name: String, kind: KeyKind, onMade: ((String) -> Unit)? = null) =
        addKey(onMade) { vault.generateKey(name, kind) }

    fun importKey(name: String, text: String, passphrase: String?, onMade: ((String) -> Unit)? = null) =
        addKey(onMade) { vault.importKey(name, text, passphrase) }

    private fun addKey(onMade: ((String) -> Unit)?, make: () -> String) = if (onMade == null) edit { make() } else work {
        val id = make()
        refresh()
        vault.syncSoon()
        withContext(Dispatchers.Main) { onMade(id) }
    }

    fun delete(key: Key) = edit { vault.deleteKey(key.id) }

    fun save(draft: IdentityDraft) = edit { vault.saveIdentity(draft) }

    fun delete(identity: Identity) = edit { vault.deleteIdentity(identity.id) }

    fun save(draft: SnippetDraft) = edit { vault.saveSnippet(draft) }

    fun delete(snippet: Snippet) = edit { vault.deleteSnippet(snippet.id) }

    fun save(draft: ForwardDraft) = edit {
        val id = vault.saveForward(draft)
        // It runs as it was when it was turned on.
        state.value.forwards[id]?.stop()
    }

    fun delete(rule: Forward) = edit { vault.deleteForward(rule.id) }

    fun forget(server: KnownServer) = work {
        vault.forgetServer(server.id)
        refresh()
        vault.syncSoon()
    }

    /** Change the vault, then leave the form that asked for it. */
    private fun edit(change: () -> Unit) = work {
        change()
        refresh()
        vault.syncSoon()
        state.update { it.copy(page = null) }
    }

    private suspend fun opened(page: Page? = state.value.page?.takeIf(Page::outlivesLock)) {
        refresh()
        state.update { it.copy(phase = Phase.Open, page = page, account = null) }
        goWhereWanted()
        try {
            vault.startSync(this)
            refreshCopies()
        } finally {
            // Left while the password was being checked: that lock came too
            // early to find anything open.
            withContext(NonCancellable + Dispatchers.Main) { leftAt?.let(::lockAfterLeaving) }
        }
    }

    private fun refresh() {
        val library = Library(
            vault.hosts(), vault.groups(), vault.keys(), vault.identities(), vault.snippets(), vault.knownServers(),
            vault.forwards(), vault.proxies(), vault.terminalThemes(), vault.storageAccounts(),
        )
        state.update { it.copy(library = library) }
        dress()
        // Deleted here or on another device: nothing would be left to turn it off with.
        val rules = library.forwards.map { it.id }
        state.value.forwards.forEach { (id, run) -> if (id !in rules) run.stop() }
    }

    /** Kept while the vault is locked: shells go on, and colours are no secret. */
    @Volatile
    private var colors = standardTerminalColors()

    /** Give every shell the look that is chosen in the settings. */
    fun dress() {
        val library = state.value.library
        // Only a vault that was read can say that a theme is gone.
        if (library.themes.isNotEmpty()) {
            colors = library.themes.find { it.name == settings.terminalTheme.value } ?: standardTerminalColors()
        }
        state.value.tabs.forEach { it.session.value?.setLook(colors, settings.cursor.value) }
    }

    /** Type a command into [shells], and with [run] press Enter. */
    fun send(command: String, shells: List<Tab>, run: Boolean) {
        shells.forEach { tab ->
            tab.paste(command)
            if (run) tab.key(TerminalKey.Enter)
        }
        state.update { it.copy(page = null, current = shells.singleOrNull() ?: it.current) }
    }

    fun readSshConfig(file: Uri, onRead: (String, List<ConfigHost>) -> Unit) = work {
        val text = readFile(app, file, limit = 1024 * 1024)?.decodeToString()
            ?: throw MobileException.Vault(app.getString(R.string.file_not_read))
        val hosts = vault.readSshConfig(text)
        withContext(Dispatchers.Main) { onRead(text, hosts) }
    }

    fun importSshConfig(text: String, chosen: List<Int>, key: String?) =
        edit { vault.importSshConfig(text, chosen.map { it.toUInt() }, key) }

    // Backup and sync.

    private val vaultChanged = AtomicBoolean()
    private val told = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (news in told) {
                if (state.value.phase != Phase.Open) continue
                try {
                    withContext(Dispatchers.IO) {
                        if (vaultChanged.getAndSet(false)) refresh()
                        val before = state.value.copies?.sync?.peers.orEmpty().size
                        refreshCopies()
                        // The device the code was shown for is here.
                        if (state.value.offer != null && state.value.copies?.sync?.peers.orEmpty().size > before) {
                            state.update { it.copy(page = Page.Sync, offer = null) }
                        }
                    }
                } catch (_: MobileException.Locked) {
                    state.update { it.copy(library = Library(), copies = null) }
                } catch (e: MobileException) {
                    state.update { it.copy(error = e.message) }
                }
            }
        }
    }

    /** From the engine, on a thread of its own. */
    override fun changed(vault: Boolean) {
        if (vault) vaultChanged.set(true)
        told.trySend(Unit)
    }

    private fun refreshCopies() {
        val copies = Copies(vault.backupStatus(), vault.syncStatus(), vault.syncSettings())
        state.update { it.copy(copies = copies) }
        hearNetwork(copies.settings.enabled && state.value.phase == Phase.Open)
    }

    /** Try a GitHub token; the form goes on once it worked. */
    fun signIn(token: String, repository: String) = work {
        val account = BackupAccount.github(token, repository)
        state.update { it.copy(account = account) }
    }

    private var signing: Job? = null

    /** Sign in to a service in the browser. [onPage] opens its page there. */
    fun signIn(service: BackupService, clientId: String, clientSecret: String?, onPage: (String) -> Unit) {
        cancelSignIn()
        // The service this starts keeps the system from pausing the app
        // while the browser is in front: the answer comes to the app.
        state.update { it.copy(signIn = SignIn(service, null), error = null) }
        SessionService.start(app)
        signing = scope.launch {
            var error: String? = null
            var account: BackupAccount? = null
            try {
                val done = app.getString(R.string.sign_in_done)
                val failed = app.getString(R.string.sign_in_failed)
                BrowserSignIn.start(service, clientId, clientSecret, done, failed).use { signIn ->
                    state.update { it.copy(signIn = SignIn(service, signIn.page())) }
                    onPage(signIn.page())
                    account = withContext(Dispatchers.IO) { signIn.finish() }
                }
            } catch (e: MobileException) {
                error = e.message
            }
            state.update { it.copy(signIn = null, account = account, error = error) }
        }
    }

    fun cancelSignIn() {
        signing?.cancel()
        signing = null
        state.update { it.copy(signIn = null) }
    }

    fun reconnectBackup(account: BackupAccount) = work {
        vault.reconnectBackup(account)
        refreshCopies()
        state.update { it.copy(page = Page.Backup, account = null) }
    }

    fun connectBackup(account: BackupAccount, folder: String, passphrase: String) = work {
        vault.connectBackup(account, folder, passphrase)
        refresh()
        refreshCopies()
        state.update { it.copy(page = Page.Recovery, account = null) }
    }

    fun restore(activity: Activity, account: BackupAccount, folder: String, passphrase: String) = work {
        val secret = prepare(activity) ?: return@work
        try {
            vault.restore(account, folder, passphrase, secret)
            prepared = null
        } catch (e: MobileException) {
            // It stopped between creating the vault and filling it: the
            // rest of the way is connecting the backup.
            if (vault.isInitialized() && !vault.isLocked()) {
                prepared = null
                opened(Page.Backup)
            }
            throw e
        }
        opened()
    }

    fun disconnectBackup() = work {
        vault.disconnectBackup()
        refreshCopies()
    }

    fun syncNow() = vault.syncSoon()

    /** `null` when it cannot be read any more. */
    fun recoverySheet(): RecoverySheet? = try {
        vault.recoverySheet()
    } catch (_: MobileException) {
        null
    }

    fun save(settings: SyncSettings) = work {
        vault.saveSyncSettings(settings)
        refreshCopies()
    }

    fun offerPairing() = work {
        val offer = vault.offerPairing()
        state.update { it.copy(offer = offer) }
    }

    /** A link from outside the app: the person is asked before it is used. */
    fun follow(link: String) {
        state.update {
            if (isPairingLink(link)) it.copy(link = link) else it.copy(error = app.getString(R.string.not_a_link))
        }
    }

    fun answerLink(agreed: Boolean) {
        val link = state.value.link ?: return
        state.update { it.copy(link = null) }
        if (!agreed) return
        show(Page.Sync)
        pairWith(link)
    }

    fun pairWith(link: String) = pair { vault.pairWithLink(link) }

    fun pairNearby(address: String, code: String) = pair { vault.pairNearby(address, code) }

    private fun pair(how: suspend () -> Unit) = work {
        how()
        refreshCopies()
        state.update { it.copy(page = Page.Sync) }
    }

    fun remove(peer: Peer) = work {
        vault.removePeer(peer.id)
        refreshCopies()
    }

    fun exportFile(to: Uri, password: String) = work {
        write(to, vault.exportFile(password))
        state.update { it.copy(page = null) }
    }

    /** The lines of a log, in a file that the person chose. */
    fun saveText(to: Uri, text: String) = work { write(to, text.toByteArray()) }

    private fun write(to: Uri, bytes: ByteArray) {
        try {
            app.contentResolver.openOutputStream(to, "wt")?.use { it.write(bytes) } ?: throw IOException()
        } catch (e: Exception) {
            // Also whatever the other app throws.
            if (e !is IOException && e !is RuntimeException) throw e
            throw MobileException.Vault(e.message ?: app.getString(R.string.file_not_written))
        }
    }

    fun importFile(from: Uri, password: String) = edit {
        val sealed = readFile(app, from, limit = 64 * 1024 * 1024)
            ?: throw MobileException.Vault(app.getString(R.string.file_not_read))
        vault.importFile(sealed, password)
    }

    private val multicast by lazy {
        app.getSystemService(WifiManager::class.java).createMulticastLock("oryxis").apply { setReferenceCounted(false) }
    }

    /** Wi-Fi drops the announcements of nearby devices unless asked not to. */
    private fun hearNetwork(yes: Boolean) = if (yes) multicast.acquire() else multicast.release()

    /** One call to the engine at a time, off the main thread. */
    private fun work(block: suspend () -> Unit) {
        if (state.value.busy) return
        state.update { it.copy(busy = true, error = null) }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (_: MobileException.Locked) {
                // The vault locked meanwhile, and the lock screen says so.
                state.update { it.copy(library = Library()) }
            } catch (e: MobileException) {
                state.update { it.copy(error = e.message) }
            } finally {
                state.update { it.copy(busy = false) }
            }
        }
    }

    // Shells.

    init {
        watchNetwork(app) { state.value.tabs.forEach { it.session.value?.networkChanged() } }
    }

    fun connect(host: Host, container: ContainerShell? = null) {
        val tab = dial(host, container)
        state.update { it.copy(tabs = it.tabs + tab, current = tab, page = null) }
        SessionService.start(app)
    }

    fun reconnect(old: Tab) {
        // The host as it is now: it may have been edited since.
        val host = state.value.library.hosts.find { it.id == old.host.id } ?: old.host
        val tab = dial(host, old.container)
        state.update { s -> s.copy(tabs = s.tabs.map { if (it === old) tab else it }, current = tab) }
        SessionService.start(app)
    }

    fun show(tab: Tab?) = state.update { it.copy(current = tab) }

    fun close(tab: Tab) {
        tab.disconnect()
        state.update { s ->
            val tabs = s.tabs - tab
            s.copy(tabs = tabs, current = if (s.current === tab) tabs.lastOrNull() else s.current)
        }
    }

    /** Stop the copies that are not done; the connections stay. */
    fun cancelTransfers() = state.value.run { browsers + storages }.forEach { place ->
        place.transfers.value.filter { copying(listOf(it to it.status.value)) != null }.forEach(place::drop)
    }

    fun disconnectAll() {
        state.value.tabs.forEach { it.disconnect() }
        state.value.browsers.forEach { it.close() }
        state.value.forwards.values.forEach { it.stop() }
        state.value.desktops.forEach { it.disconnect() }
        if (state.value.monitor != null) state.update { it.copy(page = null) }
        state.value.storages.forEach { it.close() }
        cancelSignIn()
    }

    // Files and port forwards.

    fun browse(host: Host) {
        val open = state.value.browsers.find { it.host.id == host.id }
        val browser = open ?: Browser(host, app, scope) { vault.browse(host.id, this) }
        if (open?.status?.value is Tab.Status.Ended) open.reconnect()
        state.update { it.copy(browsers = if (open == null) it.browsers + browser else it.browsers) }
        show(Page.Files(browser))
        SessionService.start(app)
    }

    /** Runs until its page is left, also while the app is not in sight. */
    fun monitor(host: Host) {
        show(Page.Monitor(Monitor(host, ::canSeeMonitor) { vault.monitor(host.id, this) }))
        SessionService.start(app)
    }

    init {
        scope.launch {
            state.map { it.monitor }.distinctUntilChanged().collectLatest { monitor ->
                if (monitor == null) return@collectLatest
                coroutineScope {
                    launch {
                        monitor.status.collectLatest {
                            if (it is Tab.Status.Ended && leftAt != null) tellLost(Lost(monitor.host.id, monitor.host.label, MainActivity.MONITOR))
                        }
                    }
                    monitor.run()
                }
            }
        }
    }

    /** Like the monitor's, its connection is there for its page. */
    fun containers(host: Host) = show(Page.Containers(Containers(host) { vault.containers(host.id, this) }))

    init {
        scope.launch {
            state.map { (it.page as? Page.Containers)?.containers }.distinctUntilChanged().collectLatest { it?.run() }
        }
    }

    // Shares of a service.

    private val shareNotices = ShareNotices(app, settings)

    /** [stop]: a share to end at once. */
    fun share(host: Host, stop: String? = null) =
        show(Page.Share(Sharing(host, stop, shareNotices) { vault.sharing(host.id, this) }))

    /** From a notification: the host, and a share of it to end. */
    private var wantedShares: Pair<String, String?>? = null

    fun goToShares(hostId: String, stop: String?) {
        wantedShares = hostId to stop
        goWhereWanted()
    }

    init {
        scope.launch {
            state.map { (it.page as? Page.Share)?.sharing }.distinctUntilChanged().collectLatest { it?.run() }
        }
    }

    // The devices of a tailnet.

    fun tailscale() = show(Page.Tailscale(Tailnet(vault)))

    fun addHosts(devices: List<TailnetDevice>, how: TailnetHosts) = edit { vault.addTailnetDevices(devices, how) }

    fun updateHosts(devices: List<TailnetDevice>) = edit { vault.updateTailnetHosts(devices) }

    /** Keep files to paste, or with `null` forget them. */
    fun copyFiles(copied: Copied?) = state.update { it.copy(copied = copied) }

    fun reconnect(browser: Browser) {
        browser.reconnect()
        SessionService.start(app)
    }

    fun close(browser: Browser) {
        browser.close()
        state.update {
            it.copy(browsers = it.browsers - browser, copied = it.copied?.takeIf { copied -> copied.browser !== browser })
        }
    }

    fun start(rule: Forward) {
        state.value.forwards[rule.id]?.stop()
        val run = ForwardRun(rule.label, scope, app.getString(R.string.connection_lost)) { vault.startForward(rule.id, this, it) }
        state.update { it.copy(forwards = it.forwards + (rule.id to run)) }
        SessionService.start(app)
    }

    fun stop(rule: Forward) {
        state.value.forwards[rule.id]?.stop()
    }

    // Object storage.

    /** Keep the account, once it [test]ed well. */
    fun save(draft: StorageDraft, test: Boolean) = work {
        if (test) vault.testStorage(draft)
        val id = vault.saveStorageAccount(draft)
        refresh()
        vault.syncSoon()
        val account = state.value.library.storages.find { it.id == id }
        withContext(Dispatchers.Main) { state.value.storages.find { it.account.id == id }?.let { open -> account?.let(open::changed) } }
        state.update { it.copy(page = null) }
    }

    fun delete(account: StorageAccount) = edit {
        vault.deleteStorageAccount(account.id)
        state.value.storages.filter { it.account.id == account.id }.forEach(Storage::close)
        state.update { it.copy(storages = it.storages.filter { open -> open.account.id != account.id }) }
    }

    fun open(account: StorageAccount) {
        val id = account.id
        val open = state.value.storages.find { it.account.id == id }
        // It may have been edited on another device.
        open?.changed(account)
        val storage = open ?: Storage(
            account, app, scope,
            StorageKeeper(
                { vault.openStorage(id) }, { vault.storageUsage(id) }, { vault.keepStorageUsage(id, it) },
                { vault.forgetStorageUsage(id, it) },
            ),
        ) {
            try {
                SessionService.start(app)
            } catch (_: IllegalStateException) {
                // Not from the background: it goes on for as long as it may.
            }
        }
        if (open == null) state.update { it.copy(storages = it.storages + storage) }
        show(Page.Storage(storage))
        storage.enter()
    }

    // Remote desktops.

    /** The addresses the person agreed to use without encryption, as long
     *  as the app runs. */
    private val unencrypted = mutableSetOf<Pair<String, UShort>>()

    fun openDesktop(asked: Host) {
        // As it is now: it may have been edited since.
        val host = state.value.library.hosts.find { it.id == asked.id } ?: asked
        val old = state.value.desktops.find { it.host.id == host.id }
        val desktop = old?.takeIf { it.status.value !is Tab.Status.Ended } ?: dialDesktop(host)
        state.update { it.copy(desktops = it.desktops.filter { open -> open !== old } + desktop) }
        show(Page.Desktop(desktop))
        SessionService.start(app)
    }

    fun close(desktop: Desktop) {
        desktop.disconnect()
        state.update {
            it.copy(desktops = it.desktops - desktop, page = it.page.takeIf { page -> page != Page.Desktop(desktop) })
        }
    }

    private fun dialDesktop(host: Host): Desktop {
        lateinit var desktop: Desktop
        val agree = suspend {
            withContext(Dispatchers.Main) {
                val address = host.hostname to host.port
                val yes = address in unencrypted || ask { Question.Unencrypted(host, it) }
                if (yes) unencrypted += address
                yes
            }
        }
        desktop = Desktop(host, agree) { text ->
            scope.launch {
                // Only the desktop the person is looking at may do that.
                if (state.value.run { phase == Phase.Open && page == Page.Desktop(desktop) } && leftAt == null) copy(text)
            }
        }
        desktop.dial = scope.launch {
            try {
                val size = DesktopSize.ofScreen(host.desktop?.kind ?: DesktopKind.VNC)
                desktop.opened(
                    withContext(Dispatchers.Default) {
                        vault.openDesktop(host.id, size.width, size.height, size.scale, this@AppModel, desktop)
                    },
                )
            } catch (e: MobileException) {
                desktop.failed(e.message)
            }
        }
        return desktop
    }

    private fun dial(host: Host, container: ContainerShell?): Tab {
        lateinit var tab: Tab
        tab = Tab(host, { changed(true) }, container) { text ->
            scope.launch {
                // Only the shell the person is looking at may do that.
                if (state.value.run { phase == Phase.Open && current === tab } && leftAt == null) copy(text)
            }
        }
        tab.dial = scope.launch {
            try {
                // The view asks for its real size once it is drawn.
                val session = withContext(Dispatchers.Default) {
                    if (container == null) vault.connect(host.id, 80u, 24u, this@AppModel, tab)
                    else vault.connectContainer(host.id, container.command, 80u, 24u, this@AppModel, tab)
                }
                session.setLook(colors, settings.cursor.value)
                tab.opened(session)
                // The host is the last one used now.
                changed(true)
            } catch (e: MobileException) {
                tab.failed(e.message)
            }
        }
        scope.launch { watch(tab) }
        return tab
    }

    /** Marked sensitive, so the system shows no preview of it. */
    fun copy(text: String) {
        val clip = ClipData.newPlainText(null, text)
        // `ClipDescription.EXTRA_IS_SENSITIVE`, which older systems ignore.
        clip.description.extras =
            PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        try {
            app.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        } catch (e: RuntimeException) {
            // More text than the system passes on.
            state.update { it.copy(error = e.message) }
        }
    }

    fun clipboard(): String? {
        val clip = app.getSystemService(ClipboardManager::class.java).primaryClip ?: return null
        // `text`, not a coercion: that would open a copied file or link.
        return clip.getItemAt(0).text?.toString()?.takeIf { it.isNotEmpty() }
    }

    // The engine's questions: one at a time, whichever dial asks.

    private val asking = Mutex()

    override suspend fun hostKey(prompt: HostKeyPrompt): HostKeyDecision = ask { Question.HostKey(prompt, it) }

    override suspend fun login(prompt: LoginPrompt): List<String>? = ask { Question.Login(prompt, it) }

    override suspend fun loginPage(page: LoginPage) = ask { Question.LoginPage(page, it) }

    private suspend fun <T> ask(question: (CompletableDeferred<T>) -> Question): T = asking.withLock {
        val answer = CompletableDeferred<T>()
        state.update { it.copy(question = question(answer)) }
        try {
            answer.await()
        } finally {
            state.update { it.copy(question = null) }
        }
    }
}
