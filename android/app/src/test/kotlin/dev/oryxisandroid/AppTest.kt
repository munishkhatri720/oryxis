package dev.oryxisandroid

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.core.view.children
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.oryxis_mobile.KeyModifiers
import uniffi.oryxis_mobile.TerminalKey
import java.io.File
import java.time.Duration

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
            app.waitForIdle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "$what: never. ${model.ui.value.error} ${screenText()}" }
            Thread.sleep(20)
        }
    }

    private fun type(field: String, text: String) =
        app.onNode(hasText(field) and hasSetTextAction()).performScrollTo().performTextInput(text)

    private fun tap(text: String) = app.onAllNodesWithText(text).onLast().performClick()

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
        type("Vault password", "correct horse")
        type("Repeat the password", "correct horse")
        picture("1-create")
        tap("Create")
        waitFor("the open vault") { model.ui.value.phase == Phase.Open }
    }

    @Test
    fun aShellOpensOnAHostAddedWithAGeneratedKey() {
        createVault()

        tap("Keys")
        app.onNodeWithContentDescription("Add").performClick()
        tap("Generate a key")
        type("Name", "phone")
        tap("Generate")
        waitFor("the key") { model.ui.value.library.keys.isNotEmpty() && model.ui.value.page == null }
        picture("2-keys")

        val key = model.ui.value.library.keys.single()
        Sshd(files.root, key.publicKey).use { server ->
            tap("Hosts")
            app.onNodeWithContentDescription("Add").performClick()
            type("Address", "127.0.0.1")
            type("Name", "Test box")
            type("Username", server.user)
            app.onNodeWithText("Key").performScrollTo().performClick()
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
            waitFor("one line") { screenText().trimStart().startsWith("touched-word") }
            val terminal = terminalView(app.activity.window.decorView)!!
            val at = IntArray(2).also(terminal::getLocationInWindow).let { Offset(it[0] + 40f, it[1] + 10f) }
            app.onNode(isRoot()).performTouchInput { down(at) }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            app.onNode(isRoot()).performTouchInput { up() }
            waitFor("the selection") { tab.selecting.value }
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
            app.runOnUiThread { model.lock() }
            waitFor("the lock screen") { model.ui.value.phase == Phase.Locked }
            picture("7-locked")
            assertTrue(model.ui.value.library.hosts.isEmpty())
            type("Vault password", "wrong")
            tap("Unlock")
            waitFor("the refusal") { model.ui.value.error != null }
            app.onNode(hasSetTextAction()).performTextReplacement("correct horse")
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
            app.onNodeWithContentDescription("Close").performClick()
            waitFor("no tabs") { model.ui.value.tabs.isEmpty() }
        }
    }

    @Test
    fun anAppLeftForTooLongLocks() {
        createVault()
        app.runOnUiThread {
            model.settings.setLockAfter(5)
            model.leftForeground()
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(4))
        assertEquals(Phase.Open, model.ui.value.phase)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        assertEquals(Phase.Locked, model.ui.value.phase)
    }
}
