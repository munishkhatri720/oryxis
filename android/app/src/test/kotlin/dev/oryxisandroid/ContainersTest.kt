package dev.oryxisandroid

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.swipeDown
import java.io.File
import java.time.Duration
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
import uniffi.oryxis_mobile.ContainerAccess
import uniffi.oryxis_mobile.ContainerState
import uniffi.oryxis_mobile.HostAuth
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.KeyKind
import uniffi.oryxis_mobile.LogEnd
import uniffi.oryxis_mobile.LogLevel

/** A Docker daemon of its own, with the containers of the engine's tests. */
private class Docker : AutoCloseable {
    private val process = ProcessBuilder(System.getProperty("docker")!!).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val address: String = checkNotNull(process.inputStream.bufferedReader().readLine()) { "it needs root and dockerd" }

    fun run(vararg command: String): String {
        val ran = ProcessBuilder("docker", *command).redirectErrorStream(true).apply { environment()["DOCKER_HOST"] = address }.start()
        return ran.inputStream.reader().readText().also { check(ran.waitFor() == 0) { it } }.trim()
    }

    override fun close() {
        process.outputStream.close()
        process.waitFor()
    }
}

/** The containers of a host on the phone, against a real Docker behind a real sshd. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-420dpi")
class ContainersTest {
    @get:Rule
    val app = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val files = TemporaryFolder()

    private val model get() = app.activity.model
    private val containers get() = (model.ui.value.page as Page.Containers).containers
    private val log get() = (containers.place.value as Containers.Place.Logs).log

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 30_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            app.waitForIdle()
            if (condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                app.waitForIdle()
                return
            }
            if (System.nanoTime() > deadline) picture("49-never")
            check(System.nanoTime() < deadline) { "$what: never. ${model.ui.value.error} ${model.ui.value.page}" }
            Thread.sleep(20)
        }
    }

    private fun tap(text: String) {
        app.onAllNodesWithText(text).onLast().performClick()
        app.waitForIdle()
    }

    private fun press(description: String) {
        app.onNodeWithContentDescription(description).performClick()
        app.waitForIdle()
    }

    private fun goBack() {
        app.runOnUiThread { app.activity.onBackPressedDispatcher.onBackPressed() }
        app.waitForIdle()
    }

    private fun picture(name: String) {
        app.waitForIdle()
        val file = File(System.getProperty("screens")!!).apply { mkdirs() }.resolve("$name.png")
        val root = app.onAllNodes(isRoot()).onLast().fetchSemanticsNode().root as ViewRootForTest
        val window = root.view.rootView
        val image = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
        app.runOnUiThread { window.draw(Canvas(image)) }
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The same, dark and light. */
    private fun pictures(name: String) {
        picture(name)
        app.runOnUiThread { model.settings.setAppearance(Appearance.Light) }
        picture("$name-light")
        app.runOnUiThread { model.settings.setAppearance(Appearance.Dark) }
        app.waitForIdle()
    }

    /** A vault with one host, and the page of its containers open. */
    private fun withContainers(options: String, use: (Sshd) -> Unit) {
        waitFor("the first screen") { model.ui.value.phase == Phase.Create }
        app.runOnUiThread {
            model.settings.setAppearance(Appearance.Dark)
            model.createForTest(app.activity)
        }
        waitFor("the open vault") { model.ui.value.phase == Phase.Open && !model.ui.value.busy }
        app.runOnUiThread {
            model.show(null as Page?)
            model.generateKey("phone", KeyKind.ED25519)
        }
        waitFor("the key") { model.ui.value.library.keys.isNotEmpty() && !model.ui.value.busy }
        val key = model.ui.value.library.keys.single()
        Sshd(files.root, key.publicKey, options).use { server ->
            app.runOnUiThread {
                model.save(
                    HostDraft(
                        null, "Web shop", "127.0.0.1", server.port.toUShort(), server.user, HostAuth.AUTO, null,
                        keyId = key.id, identityId = null, group = null, jumpHosts = emptyList(),
                    ),
                )
            }
            waitFor("the host") { model.ui.value.library.hosts.size == 1 && !model.ui.value.busy }
            press("Actions for Web shop")
            picture("40-menu")
            tap("Containers")
            waitFor("the host key question") { model.ui.value.question is Question.HostKey }
            tap("Trust")
            use(server)
        }
    }

    private fun scrollTo(text: String) = app.onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(hasText(text))

    private fun state(name: String) = containers.all.value?.find { it.name == name }?.state

    @Test
    fun containersAreSeenAndManaged() = Docker().use { docker ->
        withContainers("SetEnv DOCKER_HOST=${docker.address}") { server ->
            waitFor("the load") { containers.loads.value.size >= 3 && containers.all.value.orEmpty().any { "(healthy)" in it.status } }
            assertEquals(5, containers.all.value!!.size)
            app.onNodeWithText("shop").assertExists()
            pictures("41-containers")
            tap("Stopped 1")
            app.onNodeWithText("backup").assertExists()
            app.onNodeWithText("cache").assertDoesNotExist()
            tap("All 5")
            app.onNode(hasText("Search") and hasSetTextAction()).performTextInput("shop web")
            app.waitForIdle()
            app.onNodeWithText("shop-api-1").assertDoesNotExist()
            press("Clear the search")

            press("Actions for shop-web-1")
            picture("41-actions")
            tap("Stop")
            waitFor("the end") { state("shop-web-1") == ContainerState.EXITED && containers.busy.value.isEmpty() }

            // One of them, with what it knows. Its secrets take a tap.
            tap("shop-db-1")
            waitFor("the details") { containers.details.value != null }
            pictures("42-details")
            scrollTo("POSTGRES_PASSWORD")
            app.onNodeWithText("hunter2").assertDoesNotExist()
            tap("POSTGRES_PASSWORD")
            app.onNodeWithText("hunter2").assertExists()
            scrollTo("Remove")
            pictures("42-environment")
            tap("Remove")
            pictures("43-remove")
            // Docker would refuse it while it runs, so that is said first.
            tap("Remove")
            assertEquals(ContainerState.RUNNING, state("shop-db-1"))
            tap("End it first: it is running")
            tap("Remove")
            waitFor("the removal") { state("shop-db-1") == null && containers.place.value == Containers.Place.All }

            app.onNodeWithContentDescription("More").performClick()
            tap("Images and volumes")
            waitFor("the images") { containers.storage.value != null && containers.busy.value.isEmpty() }
            pictures("44-storage")
            tap("Remove unused volumes")
            picture("44-volumes")
            app.onNodeWithText("shop_db\nshop_forgotten").assertExists()
            tap("Remove")
            waitFor("no volumes") { containers.storage.value!!.volumes.isEmpty() && containers.busy.value.isEmpty() }
            goBack()

            // Somebody else ends one, and the list follows.
            docker.run("rm", "-f", "cache")
            waitFor("the change") { state("cache") == null }
            // Its image may say any project, also what no project is called.
            val image = docker.run("inspect", "-f", "{{.Config.Image}}", "backup").trim()
            docker.run("create", "--name", "odd", "--label", "com.docker.compose.project=null", image, "true")
            waitFor("both groups") { state("odd") != null }
            app.onNodeWithText("null").assertExists()

            // Out of sight and locked, it is over.
            assertEquals(1, server.connections())
            app.runOnUiThread { model.lock() }
            waitFor("the end of the connection") { server.connections() == 0 }
        }
    }

    @Test
    fun aShellIsOpenedInAContainer() = Docker().use { docker ->
        withContainers("SetEnv DOCKER_HOST=${docker.address}") {
            waitFor("the list") { containers.all.value != null }
            press("Actions for shop-api-1")
            tap("Open shell")
            waitFor("the shell") { model.ui.value.current?.status?.value == Tab.Status.Open }
            val tab = model.ui.value.current!!
            app.runOnUiThread { tab.text("echo in-\$HOSTNAME-\$((1+1))\n") }
            val id = docker.run("ps", "-q", "--filter", "name=shop-api-1")
            waitFor("the container's answer") { "in-$id-2" in screenText(tab) }
            app.onNodeWithText("shop-api-1").assertExists()
            picture("45-shell")
        }
    }

    private fun screenText(tab: Tab) = Screen(tab.session.value!!.frame()).run {
        (0 until rows).joinToString("\n") { row ->
            (0 until cols).joinToString("") { String(Character.toChars(cells[(row * cols + it) * 3] and 0x1fffff)) }.trimEnd()
        }
    }

    @Test
    fun logsAreFollowedFilteredAndSaved() = Docker().use { docker ->
        withContainers("SetEnv DOCKER_HOST=${docker.address}") { server ->
            waitFor("the list") { containers.all.value != null }
            press("Logs of shop")
            val log = log
            fun has(text: String) = log.lines.value.any { text in it.text }
            waitFor("the logs") { has("checkout failed") && has("STATEMENT") && has("upstream timed out") }
            pictures("46-project")

            // By level: what a stack trace says belongs to its error.
            for (level in listOf("Info", "Debug", "Trace", "No level")) {
                app.onNodeWithText(level).performScrollTo().performClick()
            }
            waitFor("only what is wrong") { log.lines.value.all { it.level == LogLevel.ERROR || it.level == LogLevel.WARN } && has("Payments.java") }
            app.onNodeWithText("Fatal").performScrollTo()
            pictures("46-errors")
            app.runOnUiThread { log.choose(ContainerLog.everything) }

            val search = app.onNode(hasText("Search these lines") and hasSetTextAction())
            search.performTextInput("products/[0-9]+")
            waitFor("nothing") { log.lines.value.isEmpty() }
            app.onNodeWithText("No line matches the filter.").assertExists()
            press("Filter and view")
            tap("Regular expression")
            waitFor("the requests") { log.lines.value.isNotEmpty() && log.lines.value.all { it.matches.size == 2 } }
            pictures("47-options")
            app.onNode(hasText("products/[0-9]+") and hasSetTextAction()).performTextReplacement("products/(")
            waitFor("the complaint") { log.wrong.value != null }
            app.onNodeWithText("Not a regular expression", substring = true).assertExists()
            app.onNode(hasText("products/(") and hasSetTextAction()).performTextReplacement("products|upstream")
            app.onNodeWithText("Leave out lines with").performScrollTo().performTextInput("UPSTREAM")
            waitFor("only requests") { has("products") && !has("upstream") && log.wrong.value == null }
            press("Filter and view")

            // Paused, what is new is counted, and one tap goes there.
            press("Pause")
            val before = log.lines.value
            waitFor("new lines") { log.waiting.value >= 2 }
            assertEquals(before, log.lines.value)
            pictures("48-paused")
            app.onNodeWithText("new lines", substring = true).performClick()
            waitFor("the end") { !log.paused.value && log.lines.value.size > before.size && log.waiting.value == 0 }

            app.runOnUiThread { log.choose(ContainerLog.everything) }
            waitFor("all of them") { has("STATEMENT") }
            // A finger that scrolls back stops it as well.
            app.onAllNodes(hasScrollToNodeAction()).onLast().performTouchInput { swipeDown() }
            waitFor("the pause") { log.paused.value }

            app.onAllNodesWithText("GET /products", substring = true).onFirst().performTouchInput { longClick() }
            app.waitForIdle()
            app.onNodeWithText("1 selected").assertExists()
            picture("48-selected")
            press("Copy")
            val copied = app.activity.getSystemService(ClipboardManager::class.java).primaryClip!!
            assertTrue(copied.getItemAt(0).text.toString(), "shop-web-1 | 172.18.0.1" in copied.getItemAt(0).text)
            assertTrue(copied.description.extras.getBoolean("android.content.extra.IS_SENSITIVE"))

            // Saved where the person says, as it is shown.
            app.runOnUiThread {
                log.choose(ContainerLog.everything.copy(levels = listOf(LogLevel.ERROR)))
                log.timestamps.value = false
            }
            waitFor("the errors") { log.lines.value.isNotEmpty() && log.lines.value.all { it.level == LogLevel.ERROR } }
            val file = files.root.resolve("saved.log")
            app.onNodeWithContentDescription("More").performClick()
            tap("Save the shown lines")
            val asked = shadowOf(app.activity).nextStartedActivityForResult
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, asked.intent.action)
            val expected = log.text(log.lines.value)
            app.runOnUiThread {
                shadowOf(app.activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(file)))
            }
            waitFor("the file") { !model.ui.value.busy && file.exists() }
            assertEquals(expected, file.readText())
            assertTrue(expected, "shop-db-1 | " in expected && "STATEMENT" in expected && "GET /health" !in expected)

            // Its end on the phone is one on the server.
            fun follows() = File("/proc").listFiles().orEmpty().any {
                runCatching { "logs\u0000--follow" in it.resolve("cmdline").readText() }.getOrDefault(false)
            }
            assertTrue(follows())
            goBack()
            waitFor("the end of the commands") { !follows() }
            assertEquals(1, server.connections())

            // One that ended, and one whose connection is lost.
            press("Actions for backup")
            tap("Logs")
            waitFor("its end") { this.log.ended.value == LogEnd.Stopped }
            app.onNodeWithText("Follow again").assertExists()
            picture("48-ended")
            goBack()
            press("Actions for shop-web-1")
            tap("Logs")
            waitFor("its lines") { this.log.lines.value.size > 3 }
            val pid = files.root.resolve("pid").readText().trim()
            assertEquals(0, ProcessBuilder("pkill", "-P", pid).start().waitFor())
            waitFor("the loss") { containers.status.value is Tab.Status.Ended }
            assertTrue("what was read stays", this.log.lines.value.isNotEmpty())
            picture("48-lost")
            tap("Reconnect")
            waitFor("the same log") { containers.status.value == Tab.Status.Open && this.log.ended.value == null && this.log.lines.value.size > 3 }
        }
    }

    @Test
    fun itIsSaidWhyThereAreNoContainers() = withContainers("SetEnv DOCKER_HOST=unix:///run/no-such.sock") {
        waitFor("the reason") { containers.access.value is ContainerAccess.NotRunning }
        app.onNodeWithText("Docker does not run").assertExists()
        pictures("40-stopped")
    }

    @Test
    fun sudoIsOnlyUsedWhenItIsChosen() = Docker().use { docker ->
        // Every command runs as a user who may use neither.
        File(docker.address.removePrefix("unix://")).parentFile!!.setExecutable(true, false)
        val run = files.root.resolve("as-nobody").apply {
            writeText("#!/bin/sh\necho \"\$SSH_ORIGINAL_COMMAND\" >> '${files.root}/asked'\n" +
                "exec setpriv --reuid=65534 --regid=65534 --clear-groups sh -c \"\$SSH_ORIGINAL_COMMAND\"\n")
            setExecutable(true)
        }
        withContainers("SetEnv DOCKER_HOST=${docker.address}\nForceCommand $run") {
            fun asked() = files.root.resolve("asked").readText()
            waitFor("the refusal") { containers.access.value is ContainerAccess.NotAllowed }
            pictures("40-forbidden")
            assertTrue("sudo" !in asked())
            tap("Use sudo")
            waitFor("the other refusal") { containers.access.value is ContainerAccess.SudoRefused }
            assertTrue("sudo -n" in asked())
            picture("40-sudo")
            tap("Look again")
            waitFor("the first one") { containers.access.value is ContainerAccess.NotAllowed }
        }
    }
}
