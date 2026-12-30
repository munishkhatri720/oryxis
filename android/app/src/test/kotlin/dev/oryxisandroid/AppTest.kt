package dev.oryxisandroid

import android.Manifest
import androidx.compose.ui.test.assertIsNotEnabled
import org.junit.Assert.assertFalse
import android.app.admin.DevicePolicyManager
import java.io.FileOutputStream
import org.junit.Assert.assertNotEquals
import uniffi.oryxis_mobile.HostBrand
import android.app.Activity
import android.app.Instrumentation
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import android.view.HapticFeedbackConstants
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.core.os.BundleCompat
import androidx.core.view.WindowCompat
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.time.Duration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNetwork
import uniffi.oryxis_mobile.BackupAccount
import uniffi.oryxis_mobile.EnvironmentVariable
import uniffi.oryxis_mobile.FileKind
import uniffi.oryxis_mobile.ForwardDirection
import uniffi.oryxis_mobile.ForwardDraft
import uniffi.oryxis_mobile.HostAuth
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.HostOptions
import uniffi.oryxis_mobile.HostProtocol
import uniffi.oryxis_mobile.IdentityDraft
import uniffi.oryxis_mobile.KeyKind
import uniffi.oryxis_mobile.KeyModifiers
import uniffi.oryxis_mobile.MobileVault
import uniffi.oryxis_mobile.RemoteFile
import uniffi.oryxis_mobile.ScreenCursorShape
import uniffi.oryxis_mobile.ShellActivity
import uniffi.oryxis_mobile.SnippetDraft
import uniffi.oryxis_mobile.TerminalKey

/** The whole app, with the real engine, against a real SSH server. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-420dpi")
class AppTest {
    @get:Rule
    val app = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val files = TemporaryFolder()

    private val model get() = app.activity.model

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 30_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            // Nothing is drawn while the app is away, and it would wait for that.
            if (!app.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                if (condition()) return
                check(System.nanoTime() < deadline) { "$what, while away: never. ${model.ui.value.error}" }
                Thread.sleep(20)
                continue
            }
            app.waitForIdle()
            if (condition()) {
                // It may have come true just now: the screen follows.
                shadowOf(Looper.getMainLooper()).idle()
                app.waitForIdle()
                return
            }
            check(System.nanoTime() < deadline) { "$what: never. ${model.ui.value.error} ${screenText()}" }
            Thread.sleep(20)
        }
    }

    private fun type(field: String, text: String) =
        app.onNode(hasText(field) and hasSetTextAction()).performScrollTo().performTextInput(text)

    private fun tap(text: String) = app.onAllNodesWithText(text).onLast().performClick()

    /** A place or an action behind the three dots. */
    private fun more(name: String) {
        app.onNodeWithContentDescription("More").performClick()
        tap(name)
        app.waitForIdle()
    }

    private fun ofHost(name: String, action: String) {
        app.onNodeWithContentDescription("Actions for $name").performClick()
        tap(action)
    }

    private fun goBack() {
        app.waitForIdle()
        app.runOnUiThread { app.activity.onBackPressedDispatcher.onBackPressed() }
        app.waitForIdle()
    }

    private fun picture(name: String) {
        app.waitForIdle()
        val file = File(System.getProperty("screens")!!).apply { mkdirs() }.resolve("$name.png")
        // The last root is the dialog, when one is open.
        val root = app.onAllNodes(isRoot()).onLast().fetchSemanticsNode().root as ViewRootForTest
        val window = root.view.rootView
        val image = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
        app.runOnUiThread { window.draw(Canvas(image)) }
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun screenText(): String {
        val frame = model.ui.value.current?.session?.value?.frame() ?: return ""
        return Screen(frame).run {
            (0 until rows).joinToString("\n") { row ->
                (0 until cols).joinToString("") { String(Character.toChars(cells[(row * cols + it) * 3] and 0x1fffff)) }
                    .trimEnd()
            }
        }
    }

    private fun terminalView(view: View): TerminalView? = when (view) {
        is TerminalView -> view
        is ViewGroup -> view.children.firstNotNullOfOrNull(::terminalView)
        else -> null
    }

    private fun createVault() {
        waitFor("the first screen") { model.ui.value.phase == Phase.Create }
        withPhone()
        picture("1-create")
        tap("Create")
        waitFor("the open vault") { model.ui.value.phase == Phase.Open && !model.ui.value.busy }
        // Creating a vault goes on to its backup.
        assertEquals(Page.Backup, model.ui.value.page)
    }

    private lateinit var phone: OpenPhone

    /** The app on a phone with a lock, once it is there. */
    private fun withPhone(hasLock: Boolean = true) {
        phone = OpenPhone()
        phone.hasLock = hasLock
        model.screenLock.key = phone
        // Asked again on the way back from the system's settings.
        app.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        app.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        app.waitForIdle()
    }

    private fun createVaultWithoutBackup() {
        createVault()
        picture("1-backup")
        app.onNodeWithText("Later").performScrollTo().performClick()
        waitFor("the hosts") { model.ui.value.page == null }
        // Said once, and not again for a week.
        app.onNodeWithText("You can lose everything").assertExists()
        picture("1-reminder")
        tap("Risk it for now")
        app.waitForIdle()
        app.onNodeWithText("You can lose everything").assertDoesNotExist()
        app.onNodeWithText("There is no backup", substring = true).assertExists()
    }

    private fun signIn() {
        type("GitHub token", "github_pat_test")
        app.onNodeWithText("Next").performScrollTo().performClick()
        waitFor("the account") { model.ui.value.account != null }
    }

    private fun <T> withGitHub(use: () -> T): T = playing("play_github", "47853", use = use)

    private fun <T> playing(what: String, vararg how: String, use: () -> T): T {
        val played = ProcessBuilder(System.getProperty(what), *how).start()
        try {
            // It says its address once it listens.
            checkNotNull(played.inputStream.bufferedReader().readLine())
            return use()
        } finally {
            played.destroy()
            played.waitFor()
        }
    }

    @Test
    fun aBackupIsSetUpAndSyncTurnedOn() = withGitHub {
        createVault()
        signIn()
        val passphrase = app.onNode(hasText("Backup passphrase") and hasSetTextAction()).fetchSemanticsNode()
            .config[SemanticsProperties.EditableText].text
        assertEquals(23, passphrase.length)
        type("Type the passphrase again", passphrase)
        picture("9-backup")
        tap("Connect")
        waitFor("the backup") { model.ui.value.page == Page.Recovery && !model.ui.value.busy }
        app.onNodeWithText(passphrase).assertExists()
        picture("9-recovery")
        app.onNodeWithText("I have it on paper").performScrollTo().performClick()
        app.waitForIdle()
        app.onNodeWithText("Tap to fix this").assertDoesNotExist()

        more("Settings")
        picture("9-settings")
        tap("Sync with your devices")
        app.onNodeWithText("Sync this phone").performClick()
        waitFor("sync") { model.ui.value.copies?.settings?.enabled == true && !model.ui.value.busy }
        picture("9-sync")
        assertTrue(model.ui.value.copies!!.settings.secrets)
        app.onNodeWithText("Pair a device").performScrollTo().performClick()
        app.onNodeWithText("Show a code on this phone instead").performScrollTo().performClick()
        waitFor("the code") { model.ui.value.offer != null }
        picture("9-pair")

        // A link from outside waits for the person, and leads nowhere when
        // they say no.
        app.runOnUiThread { model.follow(model.ui.value.offer!!.link) }
        waitFor("the question") { model.ui.value.link != null }
        picture("9-link")
        tap("Cancel")
        waitFor("no question") { model.ui.value.link == null && !model.ui.value.busy }
        assertTrue(model.ui.value.copies!!.sync.peers.isEmpty())
    }

    @Test
    fun aNewPhoneGetsTheVaultBack() = withGitHub {
        // The phone that is lost.
        MobileVault.open(files.root.resolve("lost.db").path).use { lost ->
            lost.create("old password")
            lost.saveHost(
                HostDraft(
                    null, "Lost box", "example.org", 22u, "me", HostAuth.PASSWORD, "hunter2",
                    keyId = null, identityId = null, group = null, jumpHosts = emptyList(),
                ),
            )
            runBlocking {
                lost.connectBackup(BackupAccount.github("github_pat_test", ""), "vault", "paper-and-pencil-42")
            }
        }

        waitFor("the first screen") { model.ui.value.phase == Phase.Create }
        withPhone()
        tap("Restore from a backup")
        signIn()
        type("Backup passphrase", "not the right one")
        tap("Restore")
        waitFor("the refusal") { model.ui.value.error != null && !model.ui.value.busy }
        assertEquals(Phase.Create, model.ui.value.phase)
        picture("9-restore")
        app.onNode(hasText("Backup passphrase") and hasSetTextAction()).performTextReplacement("paper-and-pencil-42")
        tap("Restore")
        waitFor("the vault") { model.ui.value.phase == Phase.Open && !model.ui.value.busy }
        val host = model.ui.value.library.hosts.single()
        assertEquals("Lost box", host.label)
        assertTrue(host.hasPassword)
        assertEquals(null, model.ui.value.copies!!.backup!!.problem)
        // One question for both tries, and then the phone opens it.
        assertEquals(1, phone.asked)
        app.runOnUiThread { model.lock(byHand = true) }
        app.waitForIdle()
        tap("Unlock")
        waitFor("the vault again") { model.ui.value.phase == Phase.Open }
    }

    /** The person at the service's page, who agrees to everything. */
    private fun agreeInTheBrowser() {
        waitFor("the browser") { model.ui.value.signIn?.page != null }
        val asked = shadowOf(app.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, asked.action)
        val said = CompletableFuture.supplyAsync { URL(asked.dataString).readText() }
        waitFor("the way back") { said.isDone }
        assertTrue(said.get(), "Signed in" in said.get())
    }

    @Test
    fun aBackupGoesToDropbox() = playing("play_service", "dropbox", "47854") {
        createVault()
        app.onNodeWithText("GitHub").performClick()
        app.waitForIdle()
        tap("Dropbox")
        picture("15-dropbox")
        type("App key", "my-app-key")
        app.onNodeWithText("Sign in with the browser").performScrollTo().performClick()
        waitFor("the wait") { model.ui.value.signIn?.page != null }
        picture("15-waiting")
        tap("Cancel")
        app.waitForIdle()
        assertEquals(null, model.ui.value.signIn)
        shadowOf(app.activity).nextStartedActivity

        // The key is still there.
        app.onNodeWithText("Sign in with the browser").performScrollTo().performClick()
        agreeInTheBrowser()
        waitFor("the account") { model.ui.value.account != null }
        val passphrase = app.onNode(hasText("Backup passphrase") and hasSetTextAction()).fetchSemanticsNode()
            .config[SemanticsProperties.EditableText].text
        type("Type the passphrase again", passphrase)
        picture("15-folder")
        tap("Connect")
        waitFor("the backup") { model.ui.value.page == Page.Recovery && !model.ui.value.busy }
        app.onNodeWithText("my-app-key").assertExists()
        app.onNodeWithText("Repository").assertDoesNotExist()
        picture("15-recovery")

        app.runOnUiThread { model.show(Page.Reconnect) }
        app.onNodeWithText("Sign in with the browser").performScrollTo().performClick()
        agreeInTheBrowser()
        waitFor("the account again") { model.ui.value.account != null }
        tap("Connect")
        waitFor("the same backup") { model.ui.value.page == Page.Backup && !model.ui.value.busy }
        assertEquals(null, model.ui.value.error)
        picture("15-backup")
    }

    @Test
    fun theRecoverySheetFitsAPage() {
        val page = Bitmap.createBitmap(595, 842, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        drawSheet(
            Canvas(page), "Oryxis recovery sheet",
            listOf(
                "Account" to "Google Drive: somebody.with.a.long.name@example.org",
                "Client ID" to "a client id as long as the ones that Google hands out, over 2 lines",
                "Client secret" to "a client secret, as long as one",
                "Backup folder" to "vault",
                "Backup passphrase" to "abcde-fghij-kmnpq-rstuv",
            ),
            app.activity.getString(R.string.recovery_steps_client, "Google Drive"),
        )
        val file = File(System.getProperty("screens")!!).apply { mkdirs() }.resolve("9-sheet.png")
        file.outputStream().use { page.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue((0 until page.width).all { page.getPixel(it, page.height - 40) == Color.WHITE })
    }

    @Test
    fun aShellOpensOnAHostAddedWithAGeneratedKey() {
        createVaultWithoutBackup()

        more("Keys and identities")
        app.onNodeWithContentDescription("Add").performClick()
        tap("Generate a key")
        type("Name", "phone")
        tap("Generate")
        waitFor("the key") { model.ui.value.library.keys.isNotEmpty() && model.ui.value.page == null }
        picture("2-keys")

        val key = model.ui.value.library.keys.single()
        Sshd(files.root, key.publicKey).use { server ->
            app.onNodeWithContentDescription("Back").performClick()
            tap("Add a host")
            type("Address", "127.0.0.1")
            type("Name", "Test box")
            type("Username", server.user)
            app.onNodeWithText("SSH key").performScrollTo().performClick()
            app.waitForIdle()
            tap("phone")
            type("Group (Work / Web)", "Work / Web")
            picture("3-host")
            // The port, which only a test has to change.
            app.onNode(hasText("Port") and hasSetTextAction()).performScrollTo()
                .performTextReplacement(server.port.toString())
            tap("Save")
            waitFor("the host") { model.ui.value.library.hosts.size == 1 && model.ui.value.page == null }
            assertEquals("Work / Web", model.ui.value.library.hosts.single().group)
            picture("4-hosts")

            tap("Test box")
            waitFor("the host key question") { model.ui.value.question is Question.HostKey }
            picture("5-host-key")
            tap("Trust")
            val tab = model.ui.value.current!!
            waitFor("the shell") { tab.status.value == Tab.Status.Open }
            // The real size, not the one the dial starts with.
            waitFor("the size") { tab.session.value!!.frame().cols.toInt() != 80 }

            tab.text("export LANG=C.UTF-8; PS1='\\[\\e[1;32m\\]me@box\\[\\e[0m\\]:\\[\\e[1;34m\\]~\\[\\e[0m\\]\\$ '; clear\n")
            tab.text("echo sum-\$((40+2)); printf '\\e[41m red \\e[0m \\e[4munder\\e[0m \\e[7minverse\\e[0m 漢字 é ─┼─ \\ue0b0\\n'\n")
            waitFor("the answer") { "\nsum-42" in screenText() }
            picture("6-terminal")

            // A long press selects the word under it, and Copy takes it.
            tab.text("clear; echo touched-word\n")
            // With the prompt after it (# for root, $ for others), so nothing
            // moves under the finger.
            waitFor("one line") { screenText().trim().run { startsWith("touched-word") && dropLast(1).endsWith("me@box:~") } }
            val terminal = terminalView(app.activity.window.decorView)!!
            val at = IntArray(2).also(terminal::getLocationInWindow).let { Offset(it[0] + 40f, it[1] + 10f) }
            app.onNode(isRoot()).performTouchInput { down(at) }
            // Held until it is one: a touch has the time of Compose's clock,
            // which is not the one that a long press is measured with here.
            waitFor("the selection") { tab.selecting.value }
            app.onNode(isRoot()).performTouchInput { up() }
            picture("6-selection")
            tap("Copy")
            assertEquals("touched-word", model.clipboard())
            app.waitForIdle()

            // The two keyboards: an on-screen one commits text, a real one
            // sends keys.
            app.runOnUiThread {
                terminal.onCreateInputConnection(EditorInfo()).run {
                    setComposingText("echo ime-", 1)
                    commitText("echo ime-\$((1+1))", 1)
                    deleteSurroundingText(1, 0)
                    commitText(") \n", 1)
                }
                for (code in listOf(KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_W)) {
                    terminal.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                }
            }
            waitFor("the typed command") { "\nime-2" in screenText() }
            waitFor("the typed keys") { screenText().trimEnd().endsWith(" lsw") }
            tab.key(TerminalKey.Backspace, KeyModifiers(ctrl = false, alt = true, shift = false))
            tab.text("cat > /dev/null")
            app.onNodeWithText("Ctrl").performClick()
            assertTrue(tab.held.value.ctrl)
            tab.text("c")
            assertTrue(!tab.held.value.ctrl)
            waitFor("the interrupt") { "^C" in screenText() }

            // Locked, the shell keeps running, out of sight.
            app.runOnUiThread { model.lock(byHand = true) }
            waitFor("the lock screen") { model.ui.value.phase == Phase.Locked }
            picture("7-locked")
            assertTrue(model.ui.value.library.hosts.isEmpty())
            tap("Unlock")
            waitFor("the unlocked vault") { model.ui.value.phase == Phase.Open }
            tab.text("exit")
            tab.key(TerminalKey.Enter)
            waitFor("the end") { tab.status.value == Tab.Status.Ended(null) }
            picture("8-ended")

            // The key is trusted now: no question on the way back.
            tap("Reconnect")
            val again = model.ui.value.current!!
            waitFor("the second shell") { again.status.value == Tab.Status.Open }
            more("Close")
            waitFor("no tabs") { model.ui.value.tabs.isEmpty() }
        }
    }

    /** A vault with one host on [server], its key trusted. */
    private fun withHost(use: (Sshd) -> Unit) {
        createVaultWithoutBackup()
        app.runOnUiThread { model.generateKey("phone", KeyKind.ED25519) }
        waitFor("the key") { model.ui.value.library.keys.isNotEmpty() && !model.ui.value.busy }
        val key = model.ui.value.library.keys.single()
        Sshd(files.root, key.publicKey).use { server ->
            app.runOnUiThread {
                model.save(
                    HostDraft(
                        null, "Test box", "127.0.0.1", server.port.toUShort(), server.user, HostAuth.AUTO, null,
                        keyId = key.id, identityId = null, group = null, jumpHosts = emptyList(),
                    ),
                )
            }
            waitFor("the host") { model.ui.value.library.hosts.size == 1 && !model.ui.value.busy }
            use(server)
        }
    }

    private fun choose(field: String, option: String) {
        app.onNodeWithText(field).performScrollTo().performClick()
        app.waitForIdle()
        tap(option)
        app.waitForIdle()
    }

    @Test
    fun aMoshShellFollowsTheNetwork() = withHost {
        ofHost("Test box", "Edit")
        choose("Protocol", "Mosh: stays through network changes")
        picture("16-mosh")
        app.onNodeWithText("Advanced").performScrollTo().performClick()
        type("UDP ports, like 60000:60010 (optional)", "60020:60060")
        picture("16-advanced")
        tap("Save")
        waitFor("the change") { model.ui.value.page == null && !model.ui.value.busy }
        assertEquals(HostProtocol.MOSH, model.ui.value.library.hosts.single().protocol)
        app.onNodeWithText("Mosh · ", substring = true).assertExists()
        picture("16-hosts")

        tap("Test box")
        waitFor("the host key question") { model.ui.value.question is Question.HostKey }
        tap("Trust")
        val tab = model.ui.value.current!!
        waitFor("the shell") { tab.status.value == Tab.Status.Open }
        tab.text("PS1='$ '; clear; echo pid-\$PPID-\$((40+2))\n")
        waitFor("the server's number") { Regex("pid-\\d+-42").containsMatchIn(screenText()) }
        val server = Regex("pid-(\\d+)-42").find(screenText())!!.groupValues[1]
        fun signal(name: String) = assertEquals(0, ProcessBuilder("kill", name, server).start().waitFor())

        val network = app.activity.getSystemService(ConnectivityManager::class.java)
        val told = shadowOf(network).networkCallbacks
        assertTrue(told.isNotEmpty())
        told.forEach { it.onAvailable(ShadowNetwork.newInstance(7)) }
        tab.text("echo moved-\$((1+1))\n")
        waitFor("the shell on the new network") { "\nmoved-2" in screenText() }

        signal("-STOP")
        waitFor("the notice") { app.onAllNodesWithText("Nothing from the host", substring = true).fetchSemanticsNodes().isNotEmpty() }
        picture("16-quiet")
        assertEquals(Tab.Status.Open, tab.status.value)
        signal("-CONT")
        waitFor("the network") { app.onAllNodesWithText("Nothing from the host", substring = true).fetchSemanticsNodes().isEmpty() }
        tab.text("exit\n")
        waitFor("the end") { tab.status.value is Tab.Status.Ended }
    }

    @Test
    fun aTelnetHostIsLoggedInTo() {
        createVaultWithoutBackup()
        ServerSocket(0).use { listener ->
            val heard = CompletableFuture.supplyAsync {
                listener.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val output = socket.getOutputStream()
                    output.write("router login: ".toByteArray())
                    val name = input.readLine()
                    output.write("\r\nPassword: ".toByteArray())
                    val password = input.readLine()
                    output.write("\r\nwelcome\r\nrouter# ".toByteArray())
                    val command = input.readLine()
                    output.write("bye\r\n".toByteArray())
                    listOf(name, password, command)
                }
            }
            tap("Add a host")
            choose("Protocol", "Telnet: for old devices")
            app.onNodeWithText("Telnet is not encrypted", substring = true).assertExists()
            // The port of the protocol, until the person types another.
            app.onNode(hasText("Port") and hasText("23")).assertExists()
            app.onNodeWithText("SSH key").assertDoesNotExist()
            type("Address", "127.0.0.1")
            type("Name", "Old router")
            type("Username", "admin")
            type("Password", "hunter2")
            app.onNodeWithText("Protocol").performScrollTo()
            picture("17-telnet")
            app.onNodeWithText("Encrypt with TLS", substring = true).performScrollTo().performClick()
            app.onNodeWithText("Accept any certificate").performScrollTo().performClick()
            app.onNode(hasText("Port") and hasText("992")).assertExists()
            picture("17-tls")
            app.runOnUiThread { model.settings.setAppearance(Appearance.Light) }
            picture("17-light")
            app.onNodeWithText("Encrypt with TLS", substring = true).performScrollTo().performClick()
            app.onNode(hasText("Port") and hasSetTextAction()).performScrollTo()
                .performTextReplacement(listener.localPort.toString())
            tap("Save")
            waitFor("the host") { model.ui.value.library.hosts.size == 1 && model.ui.value.page == null }
            picture("17-hosts")
            app.onNodeWithContentDescription("Actions for Old router").performClick()
            app.onNodeWithText("Edit").assertExists()
            app.onNodeWithText("Files").assertDoesNotExist()
            tap("Connect")
            waitFor("the prompt") { "router#" in screenText() }
            val tab = model.ui.value.current!!
            picture("17-terminal")
            tab.text("exit\n")
            waitFor("the end") { tab.status.value is Tab.Status.Ended }
            val (name, password, command) = heard.get()
            // The options come before the name, on the same line.
            assertTrue(name, name.endsWith("admin"))
            assertEquals(listOf("hunter2", "exit"), listOf(password, command))
        }
    }

    @Test
    fun filesAreBrowsedAndCopied() = withHost {
        val far = files.newFolder("far")
        far.resolve("notes.txt").writeText("from the server")
        far.resolve(".hidden").writeText("")
        far.resolve("Pictures").mkdir()
        ofHost("Test box", "Files")
        waitFor("the host key question") { model.ui.value.question is Question.HostKey }
        tap("Trust")
        val browser = model.ui.value.browsers.single()
        waitFor("the files") { browser.directory.value.path.isNotEmpty() && !browser.directory.value.busy }
        // Not through the menu: Robolectric never settles on a dialog with a
        // text field, however plain.
        app.runOnUiThread { browser.open(far.path) }
        waitFor("the folder") { browser.directory.value.path == far.path && !browser.directory.value.busy }
        app.onNodeWithText(".hidden").assertDoesNotExist()
        picture("10-files")

        // Down, where a file arrives, and back up.
        val resolver = shadowOf(app.activity.contentResolver)
        val upload = Uri.parse("content://test/photo.jpg")
        tap("Pictures")
        waitFor("the empty folder") { browser.directory.value.path.endsWith("Pictures") && !browser.directory.value.busy }
        resolver.registerInputStreamSupplier(upload) { "a photo".byteInputStream() }
        app.runOnUiThread { browser.upload(listOf(upload)) }
        waitFor("the upload") { far.resolve("Pictures/photo.jpg").exists() && browser.directory.value.files.size == 1 }
        assertEquals("a photo", far.resolve("Pictures/photo.jpg").readText())
        resolver.registerInputStreamSupplier(upload) { "another".byteInputStream() }
        app.runOnUiThread { browser.upload(listOf(upload)) }
        waitFor("the question") { browser.transfers.value.last().status.value == Transfer.Status.Exists }
        picture("10-transfers")
        tap("Replace")
        waitFor("the new photo") { far.resolve("Pictures/photo.jpg").readText() == "another" }
        goBack()
        waitFor("the way back") { browser.directory.value.path == far.path && !browser.directory.value.busy }

        val saved = ByteArrayOutputStream()
        val place = Uri.parse("content://test/saved")
        resolver.registerOutputStreamSupplier(place) { saved }
        app.runOnUiThread { browser.download(far.path, browser.directory.value.files.first { it.name == "notes.txt" }, place) }
        waitFor("the download") { browser.transfers.value.last().status.value == Transfer.Status.Done }
        assertEquals("from the server", saved.toString())
        assertTrue(Browser.transferFolder(app.activity.application).list()!!.isEmpty())

        app.onNodeWithContentDescription("Actions for notes.txt").performClick()
        tap("Permissions")
        picture("10-permissions")
        tap("Cancel")
        app.onNodeWithContentDescription("Actions for Pictures").performClick()
        tap("Delete")
        picture("10-delete")
        tap("Delete")
        waitFor("the deletion") { !far.resolve("Pictures").exists() && !browser.directory.value.busy }
        assertEquals(null, browser.directory.value.error)

        more("Disconnect")
        waitFor("no browser") { model.ui.value.browsers.isEmpty() && model.ui.value.page == null }
    }

    /** A folder the person picks, on this computer. */
    class Documents : ContentProvider() {
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            check(method == "android:createDocument") { method }
            val above = DocumentsContract.getDocumentId(BundleCompat.getParcelable(extras!!, "uri", Uri::class.java))
            val file = File(above, extras.getString("_display_name")!!)
            if (extras.getString("mime_type") == DocumentsContract.Document.MIME_TYPE_DIR) check(file.mkdir())
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree(File(above)), file.path)
            shadowOf(context!!.contentResolver).registerOutputStreamSupplier(uri) { file.outputStream() }
            return Bundle().apply { putParcelable("uri", uri) }
        }

        override fun onCreate() = true
        override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
        override fun getType(uri: Uri) = null
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

        companion object {
            fun tree(folder: File): Uri = DocumentsContract.buildTreeDocumentUri("test.documents", folder.path)
        }
    }

    @Test
    fun severalFilesAndFoldersAreDownloaded() = withHost {
        Robolectric.setupContentProvider(Documents::class.java, "test.documents")
        val far = files.newFolder("far")
        far.resolve("notes.txt").writeText("from the server")
        far.resolve("left alone.txt").writeText("")
        far.resolve("site/images").mkdirs()
        far.resolve("site/empty").mkdir()
        far.resolve("site/index.html").writeText("<html>")
        far.resolve("site/images/a.png").writeText("a picture")
        // Round in circles, to nothing, and to a file.
        Files.createSymbolicLink(far.resolve("site/images/up").toPath(), far.resolve("site").toPath())
        Files.createSymbolicLink(far.resolve("site/broken").toPath(), far.resolve("nowhere").toPath())
        Files.createSymbolicLink(far.resolve("site/link.txt").toPath(), far.resolve("notes.txt").toPath())
        ofHost("Test box", "Files")
        waitFor("the host key question") { model.ui.value.question is Question.HostKey }
        tap("Trust")
        val browser = model.ui.value.browsers.single()
        waitFor("the files") { browser.directory.value.path.isNotEmpty() && !browser.directory.value.busy }
        app.runOnUiThread { browser.open(far.path) }
        waitFor("the folder") { browser.directory.value.path == far.path && !browser.directory.value.busy }

        app.onNodeWithText("site").performTouchInput { longClick() }
        tap("notes.txt")
        app.onNodeWithText("2 selected").assertExists()
        picture("14-selected")
        app.onNodeWithContentDescription("Download").performClick()
        app.onNodeWithText("2 selected").assertDoesNotExist()
        // The system's picker was asked for a folder; here is its answer.
        val near = files.newFolder("near")
        val asked = shadowOf(app.activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, asked.intent.action)
        app.runOnUiThread {
            shadowOf(app.activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Documents.tree(near)))
        }
        waitFor("the downloads") {
            val transfers = browser.transfers.value
            (transfers.map { it.status.value }.filterIsInstance<Transfer.Status.Failed>().firstOrNull())
                ?.let { error("failed: $it") }
            transfers.size == 2 && transfers.all { it.status.value == Transfer.Status.Done }
        }
        val arrived = near.walkTopDown().filter { it != near }.map { it.relativeTo(near).path }.toSortedSet()
        assertEquals(
            sortedSetOf("notes.txt", "site", "site/empty", "site/images", "site/images/a.png", "site/index.html", "site/link.txt"),
            arrived,
        )
        assertEquals("a picture", near.resolve("site/images/a.png").readText())
        assertEquals("from the server", near.resolve("site/link.txt").readText())
        assertTrue(Browser.transferFolder(app.activity.application).list()!!.isEmpty())

        // What cannot be read is told of, and does not keep the rest.
        val odd = files.newFolder("odd")
        check(ProcessBuilder("mkfifo", odd.resolve("a pipe").path).start().waitFor() == 0)
        odd.resolve("b.txt").writeText("b")
        val folder = RemoteFile("odd", FileKind.DIRECTORY, 0u, null, null)
        app.runOnUiThread { browser.download(files.root.path, listOf(folder), Documents.tree(near)) }
        waitFor("the end") { browser.transfers.value.last().status.value is Transfer.Status.Failed }
        assertTrue("$browser", (browser.transfers.value.last().status.value as Transfer.Status.Failed).error.contains("a pipe"))
        assertEquals("b", near.resolve("odd/b.txt").readText())
        picture("14-transfers")

        app.onNodeWithText("site").performTouchInput { longClick() }
        tap("notes.txt")
        app.onNodeWithContentDescription("Delete").performClick()
        app.onNodeWithText("Delete 2 items?").assertExists()
        tap("Delete")
        app.onNodeWithText("2 selected").assertDoesNotExist()
        waitFor("the deletion") { far.list()!!.toList() == listOf("left alone.txt") && !browser.directory.value.busy }
        assertEquals(null, browser.directory.value.error)
    }

    @Test
    fun filesAreCopiedFromOneHostToAnother() = withHost { one ->
        val key = model.ui.value.library.keys.single()
        Sshd(files.newFolder("two"), key.publicKey).use { two ->
            app.runOnUiThread {
                model.save(
                    HostDraft(
                        null, "Other box", "127.0.0.1", two.port.toUShort(), two.user, HostAuth.AUTO, null,
                        keyId = key.id, identityId = null, group = null, jumpHosts = emptyList(),
                    ),
                )
            }
            waitFor("both hosts") { model.ui.value.library.hosts.size == 2 && !model.ui.value.busy }
            val here = files.newFolder("here")
            here.resolve("tools/deep").mkdirs()
            here.resolve("tools/run.sh").apply { writeText("#!/bin/sh"); setExecutable(true) }
            here.resolve("tools/deep/a.txt").writeText("deep down")
            here.resolve("notes.txt").writeText("new")
            Files.setPosixFilePermissions(here.resolve("tools/deep").toPath(), PosixFilePermissions.fromString("rwx------"))
            Files.setPosixFilePermissions(here.resolve("tools/deep/a.txt").toPath(), PosixFilePermissions.fromString("rw-------"))
            val there = files.newFolder("there")
            there.resolve("notes.txt").writeText("old")

            fun browse(host: String, folder: File): Browser {
                app.runOnUiThread { model.browse(model.ui.value.library.hosts.first { it.label == host }) }
                waitFor("the host key question") { model.ui.value.question is Question.HostKey }
                tap("Trust")
                val browser = model.ui.value.browsers.last()
                waitFor("the files") { browser.directory.value.path.isNotEmpty() && !browser.directory.value.busy }
                app.runOnUiThread { browser.open(folder.path) }
                waitFor("the folder") { browser.directory.value.path == folder.path && !browser.directory.value.busy }
                return browser
            }

            val from = browse("Test box", here)
            app.onNodeWithText("notes.txt").performTouchInput { longClick() }
            tap("tools")
            app.onNodeWithContentDescription("Copy").performClick()
            // Next to itself, under another name.
            tap("Paste")
            waitFor("the copies beside") { from.transfers.value.run { size == 2 && all { it.status.value == Transfer.Status.Done } } }
            assertEquals("new", here.resolve("notes (1).txt").readText())
            assertEquals("deep down", here.resolve("tools (1)/deep/a.txt").readText())

            app.runOnUiThread { model.show(null as Page?) }
            val to = browse("Other box", there)
            picture("16-paste")
            tap("Paste")
            waitFor("the folder and the question") {
                to.transfers.value.map { it.status.value }.toSet() == setOf(Transfer.Status.Done, Transfer.Status.Exists)
            }
            picture("16-pasted")
            assertEquals("old", there.resolve("notes.txt").readText())
            tap("Replace")
            waitFor("the end") { to.transfers.value.all { it.status.value == Transfer.Status.Done } }
            assertEquals("new", there.resolve("notes.txt").readText())
            assertEquals("deep down", there.resolve("tools/deep/a.txt").readText())
            assertTrue(there.resolve("tools/run.sh").canExecute())
            val rights = { name: String -> PosixFilePermissions.toString(Files.getPosixFilePermissions(there.resolve(name).toPath())) }
            assertEquals("rwx------", rights("tools/deep"))
            assertEquals("rw-------", rights("tools/deep/a.txt"))
            assertTrue(here.resolve("tools/run.sh").exists())
            assertTrue(Browser.transferFolder(app.activity.application).list()!!.isEmpty())

            // The first host closed in the middle of it: this copy fails, and
            // nothing else.
            val large = here.resolve("large").apply { writeBytes(ByteArray(60_000_000)) }
            app.runOnUiThread {
                val file = RemoteFile(large.name, FileKind.FILE, large.length().toULong(), null, null)
                to.paste(there.path, Copied(from, here.path, listOf(file)))
            }
            waitFor("the start") { to.transfers.value.last().status.value is Transfer.Status.Running }
            app.runOnUiThread { model.close(from) }
            assertEquals(null, model.ui.value.copied)
            waitFor("the failure") { to.transfers.value.last().status.value is Transfer.Status.Failed }
            assertTrue(!there.resolve("large").exists())
            assertEquals(Tab.Status.Open, to.status.value)
        }
    }

    @Test
    fun aKeyIsMadeWhileAddingAHost() {
        createVaultWithoutBackup()
        tap("Add a host")
        type("Address", "example.org")
        type("Username", "ubuntu")
        app.onNodeWithText("Generate a key").performScrollTo().performClick()
        type("Name", "phone")
        tap("Generate")
        waitFor("the form with the key") { model.ui.value.library.keys.size == 1 && !model.ui.value.busy }
        app.onNodeWithText("example.org").assertExists()
        app.onNodeWithText("Copy public key").performScrollTo()
        picture("13-host-key")
        app.onNodeWithText("Save").performClick()
        waitFor("the host") { model.ui.value.library.hosts.size == 1 && model.ui.value.page == null }
        val host = model.ui.value.library.hosts.single()
        assertEquals(model.ui.value.library.keys.single().id, host.keyId)
        // By the user name, before it was ever reached.
        assertEquals("ubuntu", host.brand?.icon)
        picture("13-hosts")
    }

    @Test
    fun everyIconOfTheDesktopIsRead() {
        val names = app.activity.assets.list("brand")!!
        assertTrue(names.size > 50)
        for (name in names) assertNotNull(name, brandIcon(app.activity, name.removeSuffix(".svg")))
        assertEquals("a1 1 0 0 0 -.4 -.5 a1.4 1.4 0 0 1 2 3 z", spellOutArcs("a1 1 0 00-.4-.5 1.4 1.4 0 012 3z"))
        val tux = brandIcon(app.activity, "linux")!!.root.first() as VectorPath
        val end = PathParser().addPathNodes(tux.pathData).toPath().getBounds()
        // A browser says 2.11, 0, 21.89, 24. An arc is a curve near it here.
        val real = listOf(2.11f, 0f, 21.89f, 24f)
        listOf(end.left, end.top, end.right, end.bottom).zip(real).forEach { (a, b) -> assertEquals("$end", b, a, 0.2f) }
    }

    @Test
    fun aPortIsForwarded() = withHost { server ->
        val port = ServerSocket(0).use { it.localPort }
        more("Port forwarding")
        tap("New port forward")
        type("Name", "ssh, again")
        type("Port to open", port.toString())
        type("Destination port", server.port.toString())
        picture("11-forward")
        tap("Save")
        waitFor("the rule") { model.ui.value.library.forwards.size == 1 && model.ui.value.page == null }
        app.onNodeWithContentDescription("ssh, again").performClick()
        waitFor("the host key question") { model.ui.value.question is Question.HostKey }
        tap("Trust")
        val run = model.ui.value.forwards.values.single()
        waitFor("the forward") { run.status.value == Tab.Status.Open }
        picture("11-forwards")
        val greeting = Socket("127.0.0.1", port).use { it.getInputStream().bufferedReader().readLine() }
        assertTrue(greeting, greeting.startsWith("SSH-2.0-"))

        // Without its rule there would be no switch to turn it off with.
        app.runOnUiThread { model.delete(model.ui.value.library.forwards.single()) }
        waitFor("the end") { run.status.value == Tab.Status.Ended(null) }
        waitFor("the closed port") { runCatching { Socket("127.0.0.1", port).close() }.isFailure }
    }

    /** The rules by which Android 16 gives a notification its place around
     *  the camera are the system's own code, asked here. */
    @Test
    @Config(sdk = [36])
    fun openConnectionsAndCopiesShowAroundTheCamera() = inUse { server ->
        val service = Robolectric.buildService(SessionService::class.java, Intent(app.activity, SessionService::class.java))
            .create().startCommand(0, 1)
        val shown = shadowOf(app.activity.getSystemService(NotificationManager::class.java))
        fun now() = shown.getNotification(1)
        fun title() = now().extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        fun asks() = now().extras.getBoolean(SessionService.REQUEST_PROMOTED)

        waitFor("the host's name") { title() == "Test box" }
        assertTrue(asks() && now().hasPromotableCharacteristics())

        app.runOnUiThread { model.settings.setLiveMode(LiveMode.Counts) }
        waitFor("no name") { "Test box" !in now().extras.toString() && title().endsWith("open") }
        assertTrue(asks())
        app.runOnUiThread { model.settings.setLiveMode(LiveMode.Off) }
        waitFor("an ordinary one") { !asks() }
        app.runOnUiThread { model.settings.setLiveMode(LiveMode.Full) }
        waitFor("the name again") { title() == "Test box" }

        // A shell that ends while the app is away: a tap connects again.
        val ended = model.ui.value.tabs.single()
        app.runOnUiThread { model.leftForeground() }
        ended.text("exit\n")
        waitFor("the end") { title() == "Disconnected from Test box" }
        assertTrue(asks() && now().hasPromotableCharacteristics())
        assertEquals("Disconnected", now().shortCriticalText)
        val tapped = shadowOf(now().contentIntent).savedIntent
        app.runOnUiThread { model.enteredForeground() }
        waitFor("the connection that is left") { title() == "Test box" }
        app.runOnUiThread { Instrumentation().callActivityOnNewIntent(app.activity, tapped) }
        waitFor("the new shell") {
            model.ui.value.tabs.single().let { it !== ended && it.status.value == Tab.Status.Open }
        }
        // Away from the app, it tells how the server is and what runs there.
        fun text() = now().extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        fun actions() = now().actions.map { it.title.toString() }
        fun act(name: String) = shadowOf(now().actions.single { it.title == name }.actionIntent).savedIntent
        val shell = model.ui.value.tabs.single()
        waitFor("the prompt") { shell.session.value?.activity() is ShellActivity.Idle }
        app.runOnUiThread { model.leftForeground() }
        waitFor("the numbers") { now().shortCriticalText.orEmpty().startsWith("CPU") }
        assertNotNull(now().getLargeIcon())
        assertTrue(text(), Regex("CPU \\d+% · Memory \\d+% · Disk \\d+%").matches(text()))
        assertEquals("Test box", title())
        assertEquals(listOf("Files", "Disconnect"), actions())
        assertTrue(now().hasPromotableCharacteristics())

        shell.text("printf '\\n[ 45%%] Building'; sleep 60\n")
        waitFor("what runs") { title() == "Running on Test box" && now().shortCriticalText == "45%" }
        assertEquals(45, now().extras.getInt(Notification.EXTRA_PROGRESS, 45))
        assertTrue(now().extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) && now().hasPromotableCharacteristics())
        // The button that ends it is a Ctrl+C.
        service.withIntent(act("Stop (Ctrl+C)")).startCommand(0, 2)
        waitFor("its end") { title() == "Finished on Test box" }
        assertEquals("Done", now().shortCriticalText)

        shell.text("printf 'Continue? [Y/n] '; read x\n")
        waitFor("the question") { title() == "Test box needs your answer" }
        assertEquals("Input?", now().shortCriticalText)
        shell.text("y\n")
        waitFor("the answer's effect") { title() != "Test box needs your answer" }
        // No names, no numbers.
        app.runOnUiThread { model.settings.setLiveMode(LiveMode.Counts) }
        waitFor("no name while away") { "Test box" !in now().extras.toString() }
        app.runOnUiThread { model.settings.setLiveMode(LiveMode.Full) }

        // One that the person closes is not told of.
        app.runOnUiThread { shell.disconnect() }
        waitFor("its end") { model.ui.value.tabs.single().status.value is Tab.Status.Ended }
        // What is still open: the files, and where one is in them.
        val directory = model.ui.value.browsers.single().directory.value
        waitFor("the folder") { title() == directory.path }
        assertTrue(text(), text().startsWith("Test box · ") && ("folder" in text() || "file" in text() || "Empty" in text()))
        assertEquals(listOf("Shell", "Disconnect"), actions())
        assertTrue(directory.path.substringAfterLast('/').startsWith(now().shortCriticalText!!.trimEnd('…')))
        app.runOnUiThread { model.enteredForeground() }

        // A copy takes the place, with how far it is.
        val big = Transfer("film.mkv", "/film.mkv", true, Uri.EMPTY, files.root)
        val folder = Transfer("photos", "/photos", true, Uri.EMPTY, files.root, FileKind.DIRECTORY)
        assertNull(copying(listOf(big to Transfer.Status.Done)))
        big.size = 200
        val half = Transfer.Status.Running(100, 200)
        assertEquals(50, copying(listOf(big to half))!!.percent)
        assertNull(copying(listOf(big to half, folder to Transfer.Status.Waiting))!!.percent)

        val begun = mutableSetOf<Transfer>()
        assertNull(copyEnd(listOf(folder to Transfer.Status.Done, big to half), begun))
        assertEquals(CopyEnd(1, 0, "film.mkv"), copyEnd(listOf(folder to Transfer.Status.Done, big to Transfer.Status.Done), begun))
        assertNull(copyEnd(listOf(folder to Transfer.Status.Done), begun))
        val pace = Pace()
        pace.see(Copying(1, true, "film.mkv", 0, 200), 1000)
        pace.see(Copying(1, true, "film.mkv", 100, 200), 3000)
        assertEquals(50L, pace.speed)
        assertEquals(2L, pace.secondsLeft(Copying(1, true, "film.mkv", 100, 200)))

        // Every state in its colour, with and without the server's logo.
        val icons = LiveIcons(app.activity)
        val signs = listOf(
            R.drawable.ic_monitor to LiveColor.Calm, R.drawable.ic_terminal to LiveColor.Busy, R.drawable.ic_keyboard to LiveColor.Ask,
            R.drawable.ic_check to LiveColor.Done, R.drawable.ic_warning to LiveColor.Trouble,
            R.drawable.ic_upload to LiveColor.Upload, R.drawable.ic_download to LiveColor.Download,
        )
        val brands = listOf(null, HostBrand("ubuntu", 0xE95420u), HostBrand("debian", 0xA81D33u), HostBrand("linux", 0xFCC624u))
        val sheet = Bitmap.createBitmap(200 * signs.size, 200 * (brands.size + 1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        signs.forEachIndexed { x, (sign, color) ->
            (brands.map { icons.picture(sign, color, it) } + icons.tracker(sign, color)).forEachIndexed { y, picture ->
                assertNotEquals("nothing drawn", 0, picture.getPixel(96, 20))
                canvas.drawBitmap(picture, 200f * x, 200f * y, null)
            }
        }
        FileOutputStream("build/screens/40-island.png").use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }

        // Whoever picks up the locked phone reads no names.
        val keyguard = app.activity.getSystemService(KeyguardManager::class.java)
        shadowOf(keyguard).setKeyguardLocked(true)
        app.activity.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        waitFor("no name on the lock screen") { "Test box" !in now().extras.toString() }
        shadowOf(keyguard).setKeyguardLocked(false)
        app.activity.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        waitFor("the name") { title() == "Test box" }
        app.runOnUiThread { model.lock(byHand = true) }
        waitFor("no name with the vault locked") { "Test box" !in now().extras.toString() }
        service.destroy()
    }

    @Test
    fun streamerModeCoversAddresses() = inUse { _ ->
        val streamer = Streamer(listOf("vps.example.com", "203.0.113.7", "localhost"))
        val c = { n: Int -> "•".repeat(n) }
        for ((text, shown) in listOf(
            "me@203.0.113.7:22" to "me@${c(11)}:22",
            "inet 10.0.0.12/24 brd 10.0.0.255" to "inet ${c(9)}/24 brd ${c(10)}",
            "typing 203.0.113." to "typing ${c(10)}",
            "ssh VPS.example.com now" to "ssh ${c(15)} now",
            "root@ip-203-0-113-7:~#" to "root@ip-${c(11)}:~#",
            "inet6 2001:db8::1/64" to "inet6 ${c(11)}/64",
            "2001:db8:0:1:2:3:4:5" to c(20),
            "on box.tail1234.ts.net." to "on ${c(19)}.",
            // Seen as they are.
            "at 12:34:56 on 2026-12-30" to null, "ab:cd:ef:01:23:45" to null, "std::io and ::1" to null,
            "127.0.0.1 localhost" to null, "openssl 3.0.13" to null, "myvps.example.com.au" to null, "1.2.3.4.5" to null,
        )) assertEquals(shown ?: text, streamer.hide(text))

        val tab = model.ui.value.tabs.single()
        app.runOnUiThread { model.show(tab) }
        fun covered(row: String) = terminalView(app.activity.window.decorView)?.shown().orEmpty().any { row in it }
        val edge = tab.session.value!!.frame().cols.toInt() - 6
        tab.text("clear; printf '%s\\n' 203.0.113.7 fe80::1; printf '%*s' $edge ''; echo 198.51.100.23\n")
        waitFor("the addresses") { covered("203.0.113.7") && covered("fe80::1") }
        app.runOnUiThread { model.settings.setStreamer(true) }
        waitFor("nothing of them") { !covered("203") && !covered("fe80") && covered(c(11)) }
        // Neither where one goes on in the next line.
        assertTrue(!covered("198") && !covered("100.23"))
        picture("41-streamer-shell")
        app.runOnUiThread { model.show(null as Tab?) }
        waitFor("the host's row") { app.onAllNodesWithText(c(9), substring = true).fetchSemanticsNodes().isNotEmpty() }
        app.onNodeWithText("127.0.0.1", substring = true).assertDoesNotExist()
        picture("41-streamer-hosts")
        ofHost("Test box", "Edit")
        // What the field shows; what it holds is still the address.
        val address = app.onNodeWithText("127.0.0.1").fetchSemanticsNode().config
        assertEquals(c(9), address[SemanticsProperties.EditableText].text)
        picture("41-streamer-form")
        app.runOnUiThread { model.show(null as Page?); model.settings.setStreamer(false) }
        waitFor("the address again") { app.onAllNodesWithText("127.0.0.1", substring = true).fetchSemanticsNodes().isNotEmpty() }
        more("Start streamer mode")
        waitFor("it on") { model.settings.streamer.value }
    }

    @Test
    fun theAppIsFelt() = inUse { _ ->
        fun screens(view: View): List<View> =
            listOf(view) + if (view is ViewGroup) view.children.flatMap(::screens) else emptySequence()
        fun felt() = screens(app.activity.window.decorView).map { shadowOf(it).lastHapticFeedbackPerformed() }.max()
        // The shell opened, and so did the files.
        assertEquals(HapticFeedbackConstants.CONFIRM, felt())
        app.onNodeWithText("Snippets").performTouchInput { click() }
        waitFor("the tap") { felt() == HapticFeedbackConstants.CONTEXT_CLICK }
        // Not what only moves the list, nor a tap on nothing.
        app.runOnUiThread { screens(app.activity.window.decorView).forEach { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) } }
        app.onRoot().performTouchInput { swipeUp() }
        app.waitForIdle()
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, felt())
        app.runOnUiThread { model.settings.setHaptics(false) }
        app.onNodeWithText("Hosts").performTouchInput { click() }
        app.waitForIdle()
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, felt())
    }

    @Test
    fun anotherAppCannotSteerThisOne() = withHost { _ ->
        val host = model.ui.value.library.hosts.single().id
        fun start(ours: String?) = app.runOnUiThread {
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(
                app.activity,
                Intent(app.activity, MainActivity::class.java).setAction(MainActivity.MONITOR)
                    .putExtra(MainActivity.HOST, host).putExtra(MainActivity.OURS, ours),
            )
        }
        start(null)
        start("guessed")
        app.waitForIdle()
        assertNull(model.ui.value.page)
        start(model.settings.ours)
        waitFor("the monitor") { model.ui.value.page is Page.Monitor }
    }

    @Test
    fun aServerIsWatchedWhileItsScreenIsOpen() = withHost { server ->
        ofHost("Test box", "Monitor")
        waitFor("the host key question") { model.ui.value.question is Question.HostKey }
        tap("Trust")
        val monitor = (model.ui.value.page as Page.Monitor).monitor
        waitFor("the rates") { monitor.samples.value.lastOrNull()?.cpuPercent != null }
        app.onNodeWithText("Memory").assertExists()
        waitFor("a graph") { monitor.samples.value.size > 6 }
        picture("18-monitor")
        app.runOnUiThread { model.settings.setAppearance(Appearance.Light) }
        picture("18-monitor-light")

        // Away from the app, the notification shows it.
        val service = Robolectric.buildService(SessionService::class.java, Intent(app.activity, SessionService::class.java))
            .create().startCommand(0, 1)
        val shown = shadowOf(app.activity.getSystemService(NotificationManager::class.java))
        fun now() = shown.getNotification(1)
        fun title() = now().extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        val power = shadowOf(app.activity.getSystemService(PowerManager::class.java))
        app.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        val left = monitor.samples.value.last()
        waitFor("the server's numbers") { title() == "Monitoring Test box" && monitor.samples.value.last() !== left }
        val text = now().extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(text, listOf("CPU ", "Memory ", "Load ", "Up ", "↓ ").all { it in text })
        assertEquals(listOf("Shell", "Files", "Disconnect"), now().actions.map { it.title.toString() })
        // The vault's own lock ends no connection, but hides the name.
        app.runOnUiThread { model.lock() }
        waitFor("no name") { title() == "Monitoring" && "Test box" !in now().extras.toString() }
        assertEquals(1, server.connections())
        app.runOnUiThread { model.unlock(app.activity) }
        waitFor("the name again") { title() == "Monitoring Test box" }

        // With the screen off nobody sees it, and nothing is asked.
        power.turnScreenOn(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        Thread.sleep(500)
        shadowOf(Looper.getMainLooper()).idle()
        val seen = monitor.samples.value.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        assertEquals(seen, monitor.samples.value.size)
        power.turnScreenOn(true)
        waitFor("another look while away") { monitor.samples.value.size > seen }
        app.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertEquals(1, server.connections())

        // One that breaks off is told of, and a tap goes back to it.
        app.runOnUiThread { model.leftForeground() }
        server.cut()
        waitFor("the loss") { title() == "Disconnected from Test box" }
        val tapped = shadowOf(now().contentIntent).savedIntent
        app.runOnUiThread {
            model.enteredForeground()
            Instrumentation().callActivityOnNewIntent(app.activity, tapped)
        }
        waitFor("it again") { monitor.status.value == Tab.Status.Open }
        app.runOnUiThread { model.show(null as Page?) }
        waitFor("the end of the connection") { server.connections() == 0 }
        service.destroy()
    }

    @Test
    fun aHostKeepsItsOptionsThroughAnEdit() = withHost {
        val box = model.ui.value.library.hosts.single()
        val options = HostOptions(
            startupCommand = "echo started-\$((1+1))", startupSnippet = null,
            environment = listOf(EnvironmentVariable("LANG", "C.UTF-8")), agentForwarding = false, keepalive = 45u,
            savedProxy = null, proxy = null, tags = listOf("web, public", "prod"), notes = "In the basement", color = 0x123456u, terminalTheme = "Nord",
        )
        fun save(name: String, options: HostOptions, id: String? = null) {
            app.runOnUiThread {
                model.save(
                    HostDraft(
                        id, name, box.hostname, box.port, box.username, HostAuth.AUTO, null,
                        keyId = box.keyId, identityId = null, group = null, jumpHosts = emptyList(), options = options,
                    ),
                )
            }
            waitFor(name) { model.ui.value.library.hosts.any { it.label == name && it.options == options } && !model.ui.value.busy }
        }
        fun stored() = model.ui.value.library.hosts.first { it.id == box.id }
        save("Test box", options, box.id)

        ofHost("Test box", "Edit")
        app.onNode(hasText("Name") and hasSetTextAction()).performTextReplacement("Renamed")
        tap("Save")
        waitFor("the new name") { stored().label == "Renamed" && model.ui.value.page == null }
        assertEquals(options, stored().options)

        ofHost("Renamed", "Edit")
        app.onNodeWithText("Advanced").performScrollTo().performClick()
        app.onNodeWithText("Tags").performScrollTo()
        picture("24-options")
        app.onNodeWithText("Forward the SSH agent").performScrollTo().performClick()
        app.onNodeWithText("Turn it on only for servers you trust", substring = true).performScrollTo()
        picture("24-options-more")
        app.onNodeWithContentDescription("Blue").performScrollTo().performClick()
        app.runOnUiThread { model.settings.setAppearance(Appearance.Light) }
        picture("24-options-light")
        tap("Save")
        waitFor("the change") { stored().options.agentForwarding && model.ui.value.page == null }
        assertEquals(options.copy(agentForwarding = true, color = 0x2F6FDEu), stored().options)

        // Found by a tag and by a note, and first in a longer list once used.
        val nothing = options.copy(startupCommand = null, environment = emptyList(), tags = emptyList(), notes = null)
        for (n in 1..6) save("Box $n", nothing)
        app.onNodeWithText("Recent").assertDoesNotExist()
        for (word in listOf("public", "basement")) {
            app.onNode(hasSetTextAction()).performTextReplacement(word)
            app.waitForIdle()
            app.onNodeWithText("Renamed").assertExists()
            app.onNodeWithText("Box 1").assertDoesNotExist()
        }
        tap("Renamed")
        waitFor("the host key question") { model.ui.value.question is Question.HostKey }
        tap("Trust")
        waitFor("the startup command") { "\nstarted-2" in screenText() }
        waitFor("the use") { stored().lastUsed != null }
        goBack()
        app.onNodeWithContentDescription("Clear the search").performClick()
        app.onNodeWithText("Recent").assertExists()
        picture("24-recent")
    }

    private fun openShell(): Tab {
        tap("Test box")
        app.waitForIdle()
        waitFor("the shell or a question") {
            model.ui.value.question != null || model.ui.value.current?.status?.value == Tab.Status.Open
        }
        if (model.ui.value.question != null) tap("Trust")
        val tab = model.ui.value.current!!
        waitFor("the shell") { tab.status.value == Tab.Status.Open }
        return tab
    }

    @Test
    fun aShellWearsTheChosenColours() = withHost {
        val tab = openShell()
        tab.text("PS1='$ '; clear; printf '\\e[31mred \\e[32mgreen \\e[34mblue\\e[0m\\n'\n")
        waitFor("the text") { "\nred green blue" in "\n" + screenText() }
        val before = tab.session.value!!.frame()
        more("Terminal")
        picture("25-look")
        app.onNodeWithText("GitHub Light").performScrollTo().performClick()
        app.onNodeWithText("Bar").performScrollTo().performClick()
        repeat(4) { app.onNodeWithContentDescription("Larger text").performScrollTo().performClick() }
        app.waitForIdle()
        assertEquals(17f, model.settings.textSize.value)
        picture("25-look-chosen")
        goBack()
        // Larger letters are fewer.
        waitFor("the size") { tab.session.value!!.frame().cols < before.cols }
        waitFor("the light screen") { tab.ground.value == 0xFFFFFFFF.toInt() }
        assertTrue(WindowCompat.getInsetsController(app.activity.window, app.activity.window.decorView).isAppearanceLightStatusBars)
        assertEquals(ScreenCursorShape.BAR, tab.session.value!!.frame().cursor!!.shape)
        picture("25-shell")
    }

    @Test
    fun aSnippetIsFilledInAndRunOnSeveralShells() = withHost {
        app.runOnUiThread { model.save(SnippetDraft(null, "Greet", "echo {word:hello}-$((40+2)) {name}")) }
        waitFor("the snippet") { model.ui.value.library.snippets.size == 1 && !model.ui.value.busy }
        val one = openShell()
        goBack()
        val two = openShell()
        app.onNodeWithContentDescription("Snippets").performClick()
        app.waitForIdle()
        tap("Greet")
        waitFor("the form") { model.ui.value.page is Page.RunSnippet }
        type("name", "everyone")
        // The shell in front is chosen, and the other one is not.
        app.onNodeWithText("echo hello-$((40+2)) everyone").assertExists()
        app.onNodeWithText("Insert without running it").assertExists()
        app.onAllNodesWithText("Test box").onFirst().performScrollTo().performClick()
        app.onNodeWithText("Insert without running it").assertDoesNotExist()
        picture("26-run")
        tap("Run")
        app.onNodeWithText("Run on 2 shells?").assertExists()
        assertTrue("hello" !in screenText())
        picture("26-question")
        tap("Run")
        for (tab in listOf(one, two)) {
            app.runOnUiThread { model.show(tab) }
            waitFor("the greeting") { "\nhello-42 everyone" in screenText() }
        }
    }

    @Test
    fun hostsComeFromAnSshConfig() {
        createVaultWithoutBackup()
        more("Settings")
        app.onNodeWithText("Import from an SSH config").performScrollTo().performClick()
        val file = Uri.parse("content://test/config")
        val text = "Host *\n User nobody\nHost bastion\n HostName bastion.example.org\n User admin\n Port 2222\n" +
            " IdentityFile ~/.ssh/work\nHost inner\n HostName 10.0.0.5\n ProxyJump bastion\n" +
            "Host tunnel\n ProxyCommand cloudflared access ssh --hostname %h\n"
        shadowOf(app.activity.contentResolver).registerInputStreamSupplier(file) { text.byteInputStream() }
        app.onNodeWithText("Choose a file").performClick()
        val asked = shadowOf(app.activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, asked.intent.action)
        app.runOnUiThread { shadowOf(app.activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(file)) }
        waitFor("the list") { app.onAllNodesWithText("bastion").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(model.ui.value.library.hosts.isEmpty())
        picture("27-config")
        tap("Import 2 hosts")
        waitFor("the hosts") { model.ui.value.library.hosts.size == 2 && model.ui.value.page == null }
        val (bastion, inner) = model.ui.value.library.hosts
        assertEquals("admin@bastion.example.org:2222", address(bastion))
        assertEquals(listOf(bastion.id), inner.jumpHosts)
    }

    @Test
    fun screenshotsAreBlockedUntilAllowed() {
        fun blocked() = app.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        createVaultWithoutBackup()
        assertTrue(blocked())
        more("Settings")
        app.onNodeWithContentDescription("Allow screenshots").performScrollTo().performClick()
        waitFor("screenshots") { !blocked() }
        picture("12-settings")
        app.onNodeWithContentDescription("Allow screenshots").performClick()
        waitFor("none again") { blocked() }
    }

    private fun lock() {
        app.runOnUiThread { model.lock(byHand = true) }
        waitFor("the lock screen") { model.ui.value.phase == Phase.Locked }
    }

    @Test
    fun aPhoneWithoutALockGetsNoVault() {
        waitFor("the first screen") { model.ui.value.phase == Phase.Create }
        app.waitForIdle()
        assertEquals(
            listOf(Manifest.permission.POST_NOTIFICATIONS),
            shadowOf(app.activity).lastRequestedPermission?.requestedPermissions?.toList(),
        )
        withPhone(hasLock = false)
        app.onNodeWithText("Create").assertIsNotEnabled()
        app.onNodeWithText("This phone has no screen lock", substring = true).assertExists()
        picture("17-no-lock")
        tap("Set up a screen lock")
        assertEquals(DevicePolicyManager.ACTION_SET_NEW_PASSWORD, shadowOf(app.activity).nextStartedActivity.action)
        withPhone()
        // Without the unlocked phone there is no vault either.
        phone.cancels = true
        tap("Create")
        waitFor("the end of it") { phone.asked == 1 && !model.ui.value.busy }
        assertEquals(Phase.Create, model.ui.value.phase)
        phone.cancels = false
        tap("Create")
        waitFor("the vault") { model.ui.value.phase == Phase.Open }
        assertFalse(model.settings.typedPassword.value)
    }

    @Test
    fun theScreenLockIsTheOnlyWayIn() {
        createVaultWithoutBackup()
        lock()
        app.onNodeWithText("Oryxis is locked").assertExists()
        picture("17-locked")
        // What goes wrong for once deletes nothing.
        phone.fails = true
        tap("Unlock")
        waitFor("the failure") { model.lastOpening.value == ScreenLock.Opened.Failed && !model.ui.value.busy }
        app.onNodeWithText("Nothing was deleted", substring = true).assertExists()
        phone.fails = false
        tap("Cannot unlock?")
        app.onNode(hasSetTextAction()).assertDoesNotExist()
        picture("17-stuck")
        tap("Unlock")
        waitFor("the unlocked vault") { model.ui.value.phase == Phase.Open }

        // The screen lock was removed: only a new start is left, after a yes.
        lock()
        // As Android 10 tells it: only something fails, and there is no lock.
        phone.fails = true
        phone.hasLock = false
        tap("Unlock")
        waitFor("the loss") { model.lastOpening.value == ScreenLock.Opened.Lost && !model.ui.value.busy }
        picture("17-lost")
        phone.fails = false
        phone.hasLock = true
        tap("Start with an empty vault")
        tap("Cancel")
        assertEquals(Phase.Locked, model.ui.value.phase)
        tap("Restore from a backup")
        picture("17-delete")
        tap("Delete")
        waitFor("the restore") { model.ui.value.phase == Phase.Create && model.ui.value.page == Page.Restore }
        goBack()
        tap("Create")
        waitFor("a new vault") { model.ui.value.phase == Phase.Open && !model.ui.value.busy }
        assertTrue(model.ui.value.library.hosts.isEmpty())
        // The new one opens too.
        lock()
        tap("Unlock")
        waitFor("the new vault again") { model.ui.value.phase == Phase.Open }
    }

    /** From before the phone's lock was the only way: whoever chose a
     *  password types it once more, and can still when that lock is gone. */
    @Test
    fun aVaultWithAPasswordMovesToTheScreenLock() {
        createVaultWithoutBackup()
        lock()
        // As version 0.9 leaves it, without the biometric unlock.
        app.runOnUiThread {
            model.startOver(restoring = false)
        }
        waitFor("the empty phone") { model.ui.value.phase == Phase.Create && !model.ui.value.busy }
        val vault = AppModel::class.java.getDeclaredField("vault").apply { isAccessible = true }.get(model) as MobileVault
        vault.create("correct horse")
        vault.lock()
        model.settings.setTypedPassword(true)
        @Suppress("UNCHECKED_CAST")
        val state = AppModel::class.java.getDeclaredField("state").apply { isAccessible = true }.get(model) as MutableStateFlow<UiState>
        app.runOnUiThread { state.value = state.value.copy(phase = Phase.Locked) }
        app.waitForIdle()
        picture("17-last-password")
        type("Vault password", "wrong")
        tap("Unlock with the password")
        waitFor("the refusal") { model.ui.value.error != null && !model.ui.value.busy }
        assertFalse(model.screenLock.isKept.value)
        app.onNode(hasSetTextAction()).performTextReplacement("correct horse")
        // The keyboard's own button will do.
        app.onNode(hasSetTextAction()).performImeAction()
        waitFor("the unlocked vault") { model.ui.value.phase == Phase.Open && !model.ui.value.busy }
        assertTrue(model.screenLock.isKept.value)
        tapIfThere("Risk it for now")

        lock()
        app.onNode(hasSetTextAction()).assertDoesNotExist()
        tap("Unlock")
        waitFor("the vault") { model.ui.value.phase == Phase.Open && !model.ui.value.busy }

        lock()
        phone.isGone = true
        tap("Unlock")
        waitFor("the loss") { model.lastOpening.value == ScreenLock.Opened.Lost && !model.ui.value.busy }
        picture("17-lost-password")
        phone.isGone = false
        type("Vault password", "correct horse")
        tap("Unlock with the password")
        waitFor("the vault once more") { model.ui.value.phase == Phase.Open && !model.ui.value.busy }
        lock()
        tap("Unlock")
        waitFor("the way it is now") { model.ui.value.phase == Phase.Open }
    }

    /** The key of an older version is kept until a newer one has its place. */
    @Test
    fun anOldKeyIsReplacedOnlyWhenThatWorks() {
        createVaultWithoutBackup()
        phone.newest = LockKind.Seconds
        val files = app.activity.noBackupFilesDir
        phone.refusesNew = true
        lock()
        tap("Unlock")
        waitFor("the vault, by the old key") { model.ui.value.phase == Phase.Open }
        assertEquals(listOf("screen-lock"), files.list()!!.filter { "screen-lock" in it })
        phone.refusesNew = false
        lock()
        tap("Unlock")
        waitFor("the vault") { model.ui.value.phase == Phase.Open }
        assertEquals(listOf("screen-lock-seconds"), files.list()!!.filter { "screen-lock" in it })
        lock()
        tap("Unlock")
        waitFor("the vault again") { model.ui.value.phase == Phase.Open }
    }

    private fun tapIfThere(text: String) {
        if (app.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()) tap(text)
        app.waitForIdle()
    }

    @Test
    fun anAppLeftForTooLongLocks() {
        createVaultWithoutBackup()
        app.runOnUiThread {
            model.settings.setLockAfter(5)
            model.leftForeground()
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(4))
        assertEquals(Phase.Open, model.ui.value.phase)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        assertEquals(Phase.Locked, model.ui.value.phase)
    }

    /** A vault as somebody uses it, and a shell and files open on its first host. */
    private fun inUse(use: (Sshd) -> Unit) = withHost { server ->
        val vault = AppModel::class.java.getDeclaredField("vault").apply { isAccessible = true }.get(model) as MobileVault
        fun host(name: String, address: String, user: String, group: String?) = vault.saveHost(
            HostDraft(
                null, name, address, 22u, user, HostAuth.PASSWORD, "hunter2",
                keyId = null, identityId = null, group = group, jumpHosts = emptyList(),
            ),
        )
        host("Web server", "web.example.org", "ubuntu", "Work")
        host("Database", "10.0.4.17", "debian", "Work")
        host("Build machine", "ci.example.org", "fedora", "Work")
        host("Living room Pi", "192.168.1.20", "pi", "Home")
        val box = model.ui.value.library.hosts.single()
        vault.saveSnippet(SnippetDraft(null, "Disk space", "df -h --output=source,pcent,target | sort"))
        vault.saveSnippet(SnippetDraft(null, "Follow the log", "journalctl -fu nginx"))
        vault.saveForward(
            ForwardDraft(null, "Grafana", ForwardDirection.LOCAL, box.id, "127.0.0.1", 13000u, "127.0.0.1", 3000u),
        )
        vault.saveForward(ForwardDraft(null, "Proxy", ForwardDirection.DYNAMIC, box.id, "127.0.0.1", 1080u, "", 0u))
        app.runOnUiThread { model.save(IdentityDraft(null, "Admin", "root", null, box.keyId)) }
        waitFor("all of it") { model.ui.value.library.run { hosts.size == 5 && identities.size == 1 } && !model.ui.value.busy }

        val far = files.newFolder("home")
        listOf("Pictures", "projects").forEach { far.resolve(it).mkdir() }
        listOf("backup.tar.gz", "deploy.sh", "notes.txt", "photo.jpg", "server.pem").forEach { far.resolve(it).writeText("text") }
        tap("Test box")
        waitFor("the host key question") { model.ui.value.question is Question.HostKey }
        tap("Trust")
        waitFor("the shell") { model.ui.value.current!!.status.value == Tab.Status.Open }
        app.runOnUiThread { model.browse(box) }
        val browser = model.ui.value.browsers.single()
        waitFor("the files") { browser.directory.value.path.isNotEmpty() && !browser.directory.value.busy }
        app.runOnUiThread { browser.open(far.path) }
        waitFor("the folder") { browser.directory.value.path == far.path && !browser.directory.value.busy }
        app.runOnUiThread { model.show(null as Page?) }
        goBack()
        use(server)
    }

    /** Every place of the app, for a person to look at. */
    private fun pictures(of: String) {
        val box = model.ui.value.library.hosts.first { it.label == "Test box" }
        app.onNodeWithContentDescription("Connected").assertExists()
        picture("$of-hosts")
        app.onNodeWithContentDescription("More").performClick()
        picture("$of-more")
        goBack()
        app.runOnUiThread { model.show(Page.EditHost(box)) }
        picture("$of-host")
        app.runOnUiThread { model.show(Page.Files(model.ui.value.browsers.single())) }
        picture("$of-files")
        app.runOnUiThread { model.show(null as Page?) }
        tap("Sessions")
        picture("$of-sessions")
        tap("Snippets")
        picture("$of-snippets")
        // Back goes to the hosts before it leaves the app.
        goBack()
        app.onNodeWithContentDescription("Connected").assertExists()
        for ((name, place) in listOf("keys" to "Keys and identities", "forwards" to "Port forwarding", "settings" to "Settings")) {
            more(place)
            picture("$of-$name")
            goBack()
        }
        app.runOnUiThread { model.show(model.ui.value.tabs.first()) }
        waitFor("the prompt") { screenText().isNotBlank() }
        picture("$of-shell")
        goBack()
    }

    @Test
    fun theAppIsDarkOrLight() = inUse {
        fun darkIcons() = WindowCompat.getInsetsController(app.activity.window, app.activity.window.decorView)
            .isAppearanceLightStatusBars
        for (look in listOf("Dark", "Light")) {
            more("Settings")
            tap(look)
            app.waitForIdle()
            assertEquals(look, model.settings.appearance.value.name)
            assertEquals(look == "Light", darkIcons())
            goBack()
            pictures("20-${look.lowercase()}")
        }
        // A shell is dark all the same.
        app.runOnUiThread { model.connect(model.ui.value.library.hosts.first { it.label == "Test box" }) }
        waitFor("the second shell") { model.ui.value.current!!.status.value == Tab.Status.Open }
        assertTrue(!darkIcons())
        app.onNodeWithText("Ctrl").performClick()
        picture("20-light-shells")
        goBack()
        assertTrue(darkIcons())
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-420dpi")
    fun theAppFitsAPhoneHeldSideways() = inUse { pictures("21-sideways") }

    @Test
    @Config(fontScale = 1.5f)
    fun theAppFitsLargeText() = inUse { pictures("22-large") }

    @Test
    fun hostsAreFoldedUpFoundCopiedAndDeleted() {
        createVaultWithoutBackup()
        picture("23-no-hosts")
        tap("Sessions")
        app.onNodeWithText("Nothing is open").assertExists()
        picture("23-no-sessions")
        tap("Choose a host")
        app.runOnUiThread {
            model.save(
                HostDraft(
                    null, "Web server", "web.example.org", 2222u, "ubuntu", HostAuth.PASSWORD, "hunter2",
                    keyId = null, identityId = null, group = "Work", jumpHosts = emptyList(),
                ),
            )
        }
        waitFor("the host") { model.ui.value.library.hosts.size == 1 && !model.ui.value.busy }
        tap("Work")
        app.onNodeWithText("Web server").assertDoesNotExist()
        app.onNode(hasSetTextAction()).performTextInput("example")
        app.onNodeWithText("Web server").assertExists()
        app.onNodeWithContentDescription("Clear the search").performClick()
        app.onNodeWithText("Web server").assertDoesNotExist()
        tap("Work")

        app.onNodeWithText("Web server").performTouchInput { longClick() }
        picture("23-actions")
        tap("Duplicate")
        app.onNodeWithText("Web server (copy)").assertExists()
        // The app does not know it, and says so.
        app.onNodeWithText("The saved password is not copied", substring = true).assertExists()
        tap("Save")
        waitFor("the copy") { model.ui.value.library.hosts.size == 2 && model.ui.value.page == null }
        val copy = model.ui.value.library.hosts.first { it.label == "Web server (copy)" }
        assertEquals("ubuntu@web.example.org:2222", address(copy))
        assertEquals("Work", copy.group)
        assertTrue(!copy.hasPassword)

        ofHost("Web server (copy)", "Delete")
        tap("Cancel")
        assertEquals(2, model.ui.value.library.hosts.size)
        ofHost("Web server (copy)", "Delete")
        tap("Delete")
        waitFor("one host") { model.ui.value.library.hosts.size == 1 && !model.ui.value.busy }
        assertEquals("Web server", model.ui.value.library.hosts.single().label)
    }
}
