package dev.oryxisandroid

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.TouchInjectionScope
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
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.time.Duration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import uniffi.oryxis_mobile.DesktopKind
import uniffi.oryxis_mobile.HostAuth
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.RemoteDesktop

/** A real VNC server of 800x600, without encryption; its password is "password". */
private class VncServer(private val dir: File) : AutoCloseable {
    val port = ServerSocket(0).use { it.localPort }
    private val display = ":${20_000 + port % 10_000}"
    private val running = mutableListOf<Process>()

    init {
        val password = dir.resolve("password")
        password.writeBytes(intArrayOf(0xdb, 0xd8, 0x3c, 0xfd, 0x72, 0x7a, 0x14, 0x58).map { it.toByte() }.toByteArray())
        start(
            "Xtigervnc", display, "-rfbport", "$port", "-SecurityTypes", "VncAuth", "-PasswordFile", password.path,
            "-geometry", "800x600", "-depth", "24", "-localhost", "-nolisten", "tcp",
        )
        val deadline = System.nanoTime() + 10_000_000_000
        while (runCatching { Socket("127.0.0.1", port).close() }.isFailure) {
            check(System.nanoTime() < deadline) { "Xtigervnc did not start" }
            Thread.sleep(50)
        }
    }

    /** Run a program on the desktop; what it says goes to the file returned. */
    fun start(vararg command: String): File {
        val said = dir.resolve("said-${running.size}")
        running += ProcessBuilder(*command).redirectErrorStream(true).redirectOutput(said)
            .apply { environment()["DISPLAY"] = display }.start()
        return said
    }

    fun pointer(): Pair<Int, Int> {
        val asked = ProcessBuilder("xdotool", "getmouselocation").apply { environment()["DISPLAY"] = display }.start()
        val (x, y) = Regex("""x:(\d+) y:(\d+)""").find(asked.inputStream.reader().readText())!!.destructured
        return x.toInt() to y.toInt()
    }

    override fun close() = running.reversed().forEach {
        it.destroyForcibly()
        it.waitFor()
    }
}

/** A remote desktop on the phone, against a real VNC server. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-420dpi")
class DesktopTest {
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
            if (condition()) {
                // It may have come true just now: the screen follows.
                shadowOf(Looper.getMainLooper()).idle()
                app.waitForIdle()
                return
            }
            if (System.nanoTime() > deadline) picture("39-never")
            check(System.nanoTime() < deadline) {
                "$what: never. ${model.ui.value.error} ${model.ui.value.desktops.map { it.status.value }}"
            }
            Thread.sleep(20)
        }
    }

    private fun type(field: String, text: String) =
        app.onNode(hasText(field) and hasSetTextAction()).performScrollTo().performTextInput(text)

    private fun tap(text: String) = app.onAllNodesWithText(text).onLast().performClick()

    private fun more(name: String) {
        app.onNodeWithContentDescription("More").performClick()
        tap(name)
        app.waitForIdle()
    }

    private fun picture(name: String) {
        app.waitForIdle()
        val file = File(System.getProperty("screens")!!).apply { mkdirs() }.resolve("$name.png")
        val root = app.onAllNodes(isRoot()).onLast().fetchSemanticsNode().root as ViewRootForTest
        val image = drawn(root.view.rootView)
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun drawn(view: View): Bitmap {
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        app.runOnUiThread { view.draw(Canvas(image)) }
        return image
    }

    private fun desktopView(view: View = app.activity.window.decorView): DesktopView? = when (view) {
        is DesktopView -> view
        is ViewGroup -> view.children.firstNotNullOfOrNull(::desktopView)
        else -> null
    }

    /** The colour in the middle of the shown desktop, away from its pointer. */
    private fun shows(red: Int, green: Int, blue: Int): Boolean {
        // This computer keeps blue first in a bitmap, a phone red. The app
        // copies the pixels as a phone has them.
        val color = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).run {
            copyPixelsFromBuffer(ByteBuffer.wrap(byteArrayOf(red.toByte(), green.toByte(), blue.toByte(), -1)))
            getPixel(0, 0)
        }
        val view = desktopView()?.takeIf { it.width > 0 } ?: return false
        val shown = drawn(view)
        val row = shown.height / 2 + 60
        return (0 until shown.width).count { shown.getPixel(it, row) == color } > shown.width / 2
    }

    /** Fingers on the desktop, from its middle or another place on it. */
    private fun touch(x: Float = 0.5f, act: TouchInjectionScope.(from: Offset) -> Unit) {
        val view = desktopView()!!
        val corner = IntArray(2).also(view::getLocationInWindow)
        val from = Offset(corner[0] + view.width * x, corner[1] + view.height / 2f)
        app.onNode(isRoot()).performTouchInput { act(from) }
        app.waitForIdle()
    }

    private fun terminal(server: VncServer, line: File) = server.start(
        "xterm", "-geometry", "200x60+0+0", "-bg", "#0a5078", "-fg", "white", "-b", "0", "-fs", "14", "-fa", "Monospace",
        "-e", "sh", "-c", "echo 'Welcome to the office computer'; read line; echo \"\$line\" > '$line'; sleep 600",
    )

    private fun aVault() {
        waitFor("the first screen") { model.ui.value.phase == Phase.Create }
        app.runOnUiThread { model.create("correct horse") }
        waitFor("the open vault") { model.ui.value.phase == Phase.Open && !model.ui.value.busy }
        app.runOnUiThread { model.show(null as Page?) }
        app.waitForIdle()
    }

    @Test
    fun aDesktopIsAddedShownAndUsed() = VncServer(files.root).use { server ->
        val line = files.root.resolve("line")
        terminal(server, line)
        aVault()
        app.onNodeWithText("Add a host").performScrollTo().performClick()
        app.onNodeWithText("Remote desktop instead (VNC, RDP)").performClick()
        app.waitForIdle()
        picture("30-desktop-form")
        type("Address", "127.0.0.1")
        app.onNode(hasText("5900") and hasSetTextAction()).performTextReplacement(server.port.toString())
        type("Name", "Office")
        type("Password", "password")
        picture("30-desktop-form-filled")
        tap("Save")
        waitFor("the host") { model.ui.value.library.hosts.size == 1 && model.ui.value.page == null }
        picture("31-desktop-host")

        // Nothing goes to the server before the person agrees.
        app.onNodeWithText("Office").performClick()
        waitFor("the question") { model.ui.value.question is Question.Unencrypted }
        picture("32-unencrypted")
        tap("Cancel")
        waitFor("the end") { model.ui.value.desktops.single().status.value is Tab.Status.Ended }
        picture("32-refused")
        tap("Reconnect")
        waitFor("the question again") { model.ui.value.question is Question.Unencrypted }
        tap("Connect anyway")
        waitFor("the picture") { shows(10, 80, 120) }
        picture("33-desktop")
        assertEquals(1, runBlocking { model.live.first().connections })

        // The finger moves the pointer, wherever it is put down.
        touch { center ->
            down(center)
            moveBy(Offset(-60f, 90f))
            moveBy(Offset(-60f, 90f))
            up()
        }
        waitFor("the pointer") { server.pointer().let { (x, y) -> x < 380 && y > 320 } }
        val keyboard = desktopView()!!.onCreateInputConnection(EditorInfo())
        app.runOnUiThread { keyboard.commitText("wrong", 1) }
        tap("Ctrl")
        app.runOnUiThread { keyboard.commitText("u", 1) }
        assertEquals(noDesktopModifiers, model.ui.value.desktops.single().held.value)
        app.runOnUiThread {
            keyboard.commitText("Hello (from the phone)", 1)
            keyboard.performEditorAction(EditorInfo.IME_ACTION_NONE)
        }
        waitFor("the line") { line.exists() && line.readText() == "Hello (from the phone)\n" }

        // A locked vault shows nothing of it, and it is there again after.
        app.runOnUiThread { model.lock() }
        app.waitForIdle()
        assertEquals(null, desktopView())
        assertEquals(1, runBlocking { model.live.first().connections })
        app.runOnUiThread { model.unlock("correct horse", saved = false) }
        waitFor("the picture again") { shows(10, 80, 120) }

        app.runOnUiThread { model.show(null as Page?) }
        app.waitForIdle()
        app.onNodeWithText("Sessions").performClick()
        picture("34-desktop-session")
        app.onNodeWithText("Office").performClick()
        waitFor("the picture once more") { shows(10, 80, 120) }
        app.onNodeWithContentDescription("More").performClick()
        picture("35-desktop-menu")
        tap("Fit the desktop to this screen")
        // As much of the screen as there is, in both directions.
        waitFor("the new size") {
            // Where the view draws nothing it stays transparent.
            drawn(desktopView()!!).run { listOf(4, height - 4).all { Color.alpha(getPixel(width / 2, it)) == 255 } }
        }
        picture("36-desktop-fitted")
        more("Gestures")
        picture("37-gestures")
        tap("Done")
        more("Disconnect")
        waitFor("no connection") { model.ui.value.desktops.isEmpty() && model.ui.value.page == null }
    }

    private fun openSaved(server: VncServer) {
        aVault()
        app.runOnUiThread {
            model.save(
                HostDraft(
                    null, "Office", "127.0.0.1", server.port.toUShort(), null, HostAuth.AUTO, "password",
                    keyId = null, identityId = null, group = null, jumpHosts = emptyList(),
                    desktop = RemoteDesktop(DesktopKind.VNC, null, clipboard = true, viewOnly = false),
                ),
            )
        }
        waitFor("the host") { model.ui.value.library.hosts.size == 1 }
        app.runOnUiThread { model.openDesktop(model.ui.value.library.hosts.single()) }
        waitFor("the question") { model.ui.value.question != null }
        tap("Connect anyway")
        waitFor("the connection") { model.ui.value.desktops.single().status.value == Tab.Status.Open }
    }

    @Test
    fun fingersClickDragAndScroll() = VncServer(files.root).use { server ->
        // It prints every button that goes down or up.
        val said = server.start("stdbuf", "-oL", "xev", "-geometry", "800x600+0+0", "-bw", "0", "-event", "button")
        fun buttons() = Regex("""Button(Press|Release) event.*?button (\d)""", RegexOption.DOT_MATCHES_ALL)
            .findAll(said.readText()).map { (if (it.groupValues[1] == "Press") "+" else "-") + it.groupValues[2] }.toList()
        var before = 0
        fun expect(what: String, wanted: (List<String>) -> Boolean) {
            waitFor(what) { wanted(buttons().drop(before)) }
            // The wheel turns more than once: until it is quiet.
            var quiet = 0
            var seen = 0
            waitFor("the end of $what") {
                val now = buttons().size
                quiet = if (now == seen) quiet + 1 else 0
                seen = now
                quiet == 20
            }
            before = buttons().size
        }
        openSaved(server)
        waitFor("the window") { shows(255, 255, 255) }

        touch { center ->
            down(center)
            up()
        }
        expect("a click") { it == listOf("+1", "-1") }
        val aside = Offset(150f, 0f)
        touch { center ->
            down(0, center)
            down(1, center + aside)
            up(0)
            up(1)
        }
        expect("a right click") { it == listOf("+3", "-3") }
        touch { center ->
            down(0, center)
            down(1, center + aside)
            repeat(20) {
                updatePointerBy(0, Offset(0f, 20f))
                updatePointerBy(1, Offset(0f, 20f))
                move()
            }
            up(0)
            up(1)
        }
        expect("the wheel, up") { it.size >= 4 && it.all { button -> button.endsWith("4") } }

        // Held first, a finger drags.
        val (from, _) = server.pointer()
        val view = desktopView()!!
        fun event(action: Int, x: Float, at: Long) = app.runOnUiThread {
            view.dispatchTouchEvent(android.view.MotionEvent.obtain(0, at, action, x, 300f, 0))
        }
        event(android.view.MotionEvent.ACTION_DOWN, 300f, 0)
        waitFor("the button") { buttons().drop(before) == listOf("+1") }
        event(android.view.MotionEvent.ACTION_MOVE, 400f, 900)
        event(android.view.MotionEvent.ACTION_UP, 400f, 1000)
        expect("the end of the drag") { it == listOf("+1", "-1") }
        assertTrue(server.pointer().first > from + 50)

        // Directly, a tap is where the finger is: near the right edge.
        more("Touch the desktop directly")
        touch(0.9f) { center ->
            down(center)
            up()
        }
        expect("a tap there") { it == listOf("+1", "-1") }
        assertTrue("${server.pointer()}", server.pointer().first in 700..740)
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-420dpi")
    fun heldSidewaysItHasTheWholeScreen() = VncServer(files.root).use { server ->
        terminal(server, files.root.resolve("line"))
        app.runOnUiThread { model.settings.setAppearance(Appearance.Light) }
        openSaved(server)
        waitFor("the picture") { shows(10, 80, 120) }
        assertEquals(app.activity.window.decorView.height, desktopView()!!.height)
        picture("38-sideways")
        app.onNodeWithContentDescription("Show the controls").performClick()
        app.waitForIdle()
        picture("38-sideways-controls")
        app.onNodeWithText("Esc").assertExists()
        tap("Full screen")
        app.waitForIdle()
        app.onNodeWithText("Esc").assertDoesNotExist()
    }

    @Test
    fun theFormInTheLight() {
        aVault()
        app.runOnUiThread { model.settings.setAppearance(Appearance.Light) }
        app.runOnUiThread {
            model.save(
                HostDraft(
                    null, "Gateway", "ssh.example.org", 22u, "me", HostAuth.AUTO, null,
                    keyId = null, identityId = null, group = null, jumpHosts = emptyList(),
                ),
            )
        }
        waitFor("the SSH host") { model.ui.value.library.hosts.size == 1 }
        app.runOnUiThread { model.show(Page.EditDesktop(null)) }
        app.waitForIdle()
        tap("No, connect directly")
        app.waitForIdle()
        tap("Gateway")
        type("Address", "127.0.0.1")
        picture("39-form-light")
        tap("Save")
        waitFor("the desktop") { model.ui.value.library.hosts.size == 2 && model.ui.value.page == null }
        val made = model.ui.value.library.hosts.single { it.desktop != null }
        assertEquals(model.ui.value.library.hosts.single { it.supported }.id, made.desktop!!.gatewayId)
        picture("39-hosts-light")
        app.runOnUiThread { model.show(Page.EditDesktop(null, copyOf = made)) }
        app.waitForIdle()
        app.onNode(hasText("(copy)", substring = true) and hasSetTextAction()).assertExists()
        app.onNodeWithText("The connection goes through SSH", substring = true).performScrollTo().assertExists()
    }
}
