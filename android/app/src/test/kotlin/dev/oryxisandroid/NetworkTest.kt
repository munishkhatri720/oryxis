package dev.oryxisandroid

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import kotlin.concurrent.thread
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.oryxis_mobile.HostAuth
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.KeyKind
import uniffi.oryxis_mobile.LoginPage

/** A web service of one kind of answer, on this computer. */
private class Played(port: Int, private val answer: (request: String) -> Pair<Int, String>) : AutoCloseable {
    private val socket = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))

    init {
        thread(isDaemon = true) {
            while (true) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                client.use {
                    val reader = it.getInputStream().bufferedReader()
                    val head = generateSequence { reader.readLine()?.ifEmpty { null } }.joinToString("\n")
                    val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                    val body = CharArray(length).also { all -> if (length > 0) reader.read(all) }.concatToString()
                    val (code, text) = answer("$head\n\n$body")
                    val bytes = text.toByteArray()
                    it.getOutputStream().run {
                        write("HTTP/1.1 $code Played\r\ncontent-type: application/json\r\ncontent-length: ${bytes.size}\r\nconnection: close\r\n\r\n".toByteArray())
                        write(bytes)
                        flush()
                    }
                }
            }
        }
    }

    override fun close() = socket.close()
}

/** Sharing a service, and Tailscale: the app with the real engine and a real SSH server. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-420dpi")
class NetworkTest {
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
            if (System.nanoTime() > deadline) picture("5x-never")
            check(System.nanoTime() < deadline) { "$what: never. ${model.ui.value.error} ${model.ui.value.question}" }
            Thread.sleep(20)
        }
    }

    private fun type(field: String, text: String) =
        app.onNode(hasText(field) and hasSetTextAction()).performScrollTo().performTextReplacement(text)

    private fun tap(text: String) = app.onAllNodesWithText(text).onLast().performClick()

    private fun scrollTo(text: String) = app.onNodeWithText(text).performScrollTo()

    private fun ofHost(name: String, action: String) {
        app.onNodeWithContentDescription("Actions for $name").performClick()
        tap(action)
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

    private fun light(yes: Boolean) = app.runOnUiThread {
        model.settings.setAppearance(if (yes) Appearance.Light else Appearance.Dark)
    }

    private fun createVault() {
        waitFor("the first screen") { model.ui.value.phase == Phase.Create }
        app.runOnUiThread { model.create("correct horse") }
        waitFor("the open vault") { model.ui.value.phase == Phase.Open && !model.ui.value.busy }
        app.runOnUiThread { model.show(null as Page?) }
        app.waitForIdle()
    }

    private fun host(name: String, address: String, port: Int, user: String, key: String?) {
        val before = model.ui.value.library.hosts.size
        app.runOnUiThread {
            model.save(
                HostDraft(
                    null, name, address, port.toUShort(), user, HostAuth.AUTO, null,
                    keyId = key, identityId = null, group = null, jumpHosts = emptyList(),
                ),
            )
        }
        waitFor("the host") { model.ui.value.library.hosts.size > before && !model.ui.value.busy }
    }

    private val played = File("../../crates/oryxis-mobile/tests/played").absoluteFile

    /** A server with a home directory and programs of its own. */
    private fun withServer(vararg programs: String, use: (home: File, bin: File) -> Unit) {
        createVault()
        app.runOnUiThread { model.generateKey("phone", KeyKind.ED25519) }
        waitFor("the key") { model.ui.value.library.keys.isNotEmpty() && !model.ui.value.busy }
        val key = model.ui.value.library.keys.single()
        val home = files.newFolder("home")
        val bin = files.newFolder("bin")
        programs.forEach { Files.createSymbolicLink(bin.resolve(it).toPath(), played.resolve(it).toPath()) }
        Sshd(files.newFolder("sshd"), key.publicKey, "SetEnv HOME=$home PATH=$bin:/usr/bin:/bin").use { server ->
            host("Test box", "127.0.0.1", server.port, server.user, key.id)
            use(home, bin)
        }
    }

    private fun openShares(): Sharing {
        ofHost("Test box", "Share a service")
        waitFor("the host key question or the page") {
            model.ui.value.question is Question.HostKey ||
                (model.ui.value.page as? Page.Share)?.sharing?.state?.value?.seen != null
        }
        if (model.ui.value.question != null) tap("Trust")
        val sharing = (model.ui.value.page as Page.Share).sharing
        waitFor("a look at the server") { sharing.state.value.seen != null }
        return sharing
    }

    private fun notices() = shadowOf(app.activity.getSystemService(NotificationManager::class.java)).allNotifications
        .filter { it.channelId == "shares" }

    @Test
    fun aServiceIsShared() = withServer("cloudflared", "ss") { home, _ ->
        val sharing = openShares()
        picture("50-share")
        app.onNodeWithText("node").performScrollTo().performClick()
        scrollTo("4 hours").performClick()
        picture("50-share-chosen")
        light(true)
        picture("50-share-chosen-light")
        light(false)
        scrollTo("Other")
        picture("50-share-below")
        tap("Share")
        app.waitForIdle()
        app.onNodeWithText("Put port 3000 of Test box on the internet?").assertExists()
        picture("51-question")
        // Nothing runs before the yes.
        assertFalse(home.resolve("asked").exists())
        tap("Share")
        waitFor("the link") { sharing.state.value.seen!!.shares.singleOrNull()?.link != null && !sharing.state.value.opening }
        assertTrue("--url http://127.0.0.1:3000" in home.resolve("asked").readText())
        scrollTo("https://played-by-a-test.trycloudflare.com").assertExists()
        picture("52-shared")
        light(true)
        picture("52-shared-light")
        light(false)
        scrollTo("QR code").performClick()
        app.waitForIdle()
        picture("52-shared-code")
        scrollTo("Copy link").performClick()
        assertEquals("https://played-by-a-test.trycloudflare.com", model.clipboard())

        val notice = notices().single()
        assertEquals("Port 3000 is on the internet", notice.extras.getString(Notification.EXTRA_TITLE))
        assertFalse("Test box" in notice.extras.toString())
        assertTrue(notice.timeoutAfter in 14_300_000L..14_400_000L)
        assertEquals(listOf("Copy link", "Stop sharing"), notice.actions.map { it.title.toString() })

        app.onNodeWithText("Extend").performScrollTo().performClick()
        tap("1 hour longer")
        waitFor("the later end") { sharing.state.value.seen!!.shares.single().secondsLeft > 17_000u }

        // From the notification, with the page closed and the vault locked.
        val stop = shadowOf(notices().single().actions[1].actionIntent).savedIntent
        app.runOnUiThread { model.lock(byHand = true) }
        app.runOnUiThread { app.activity.startActivity(stop) }
        app.runOnUiThread { model.goToShares(stop.getStringExtra(MainActivity.HOST)!!, stop.getStringExtra(ShareNotices.STOP)) }
        app.waitForIdle()
        assertNull(model.ui.value.page)
        assertEquals(1, home.resolve(".oryxis-shares").list()!!.size)
        app.runOnUiThread { model.unlock("correct horse", saved = false) }
        waitFor("its end") { home.resolve(".oryxis-shares").list()!!.isEmpty() }
        waitFor("no notice") { notices().isEmpty() }
        assertTrue(model.ui.value.page is Page.Share)
    }

    @Test
    fun aDangerousServiceIsNotSharedLightly() = withServer("cloudflared", "ss") { home, _ ->
        openShares()
        app.onNodeWithText("postgres").performScrollTo().performClick()
        tap("Share")
        app.waitForIdle()
        app.onNodeWithText("Share anyway").assertExists()
        picture("51-danger")
        tap("Cancel")
        app.waitForIdle()

        // The same for a port that was typed.
        scrollTo("Another address").performClick()
        type("Port", "2375")
        tap("Share")
        app.waitForIdle()
        app.onAllNodesWithText("This controls the server's containers or cluster").onLast().assertExists()
        light(true)
        picture("51-danger-light")
        tap("Cancel")
        app.waitForIdle()
        assertFalse(home.resolve("asked").exists())
    }

    @Test
    fun cloudflaredIsDownloadedAfterAYes() = withServer("ss") { home, bin ->
        val program = played.resolve("cloudflared")
        val sum = MessageDigest.getInstance("SHA-256").digest(program.readBytes()).joinToString("") { "%02x".format(it) }
        bin.resolve("curl").run {
            writeText("#!/bin/sh\nwhile [ \$# -gt 1 ]; do [ \"\$1\" = -o ] && out=\$2; shift; done\nexec cat $program > \"\$out\"\n")
            setExecutable(true)
        }
        val assets = listOf("amd64", "arm64", "arm", "386")
            .joinToString { """{"name": "cloudflared-linux-$it", "size": 40733367, "digest": "sha256:$sum"}""" }
        Played(47855) { 200 to """{"tag_name": "2026.12.2", "body": "", "assets": [$assets]}""" }.use {
            val sharing = openShares()
            picture("53-missing")
            scrollTo("Download it to the server").performClick()
            waitFor("the offer") { sharing.state.value.offer != null }
            picture("53-download")
            tap("Cancel")
            app.waitForIdle()
            assertFalse(home.resolve(".oryxis-shares").exists())
            scrollTo("Download it to the server").performClick()
            waitFor("the offer") { sharing.state.value.offer != null }
            tap("Download")
            waitFor("the program") { sharing.state.value.seen!!.tool?.fetched == true }
            scrollTo("Remove cloudflared from the server").performClick()
            waitFor("no program") { sharing.state.value.seen!!.tool == null }
            assertFalse(home.resolve(".oryxis-shares").exists())
        }
    }

    /** A tailnet as the API describes it; [web] is the address of one device. */
    private fun tailnet(web: String) = """{"devices": [
        {"addresses": ["$web", "fd7a:115c:a1e0::1"], "id": "1", "nodeId": "nWeb", "name": "web.tail1234.ts.net",
         "hostname": "web", "os": "linux", "distro": {"Name": "debian"}, "user": "ana@example.com",
         "tags": ["tag:server"], "connectedToControl": true},
        {"addresses": ["100.101.102.104"], "id": "2", "nodeId": "nNas", "name": "nas.tail1234.ts.net",
         "hostname": "nas", "os": "linux", "user": "ana@example.com", "connectedToControl": false,
         "lastSeen": "${java.time.Instant.now().minusSeconds(3 * 3600)}"},
        {"addresses": ["100.101.102.105"], "id": "3", "nodeId": "nMac", "name": "studio.tail1234.ts.net",
         "hostname": "Studio", "os": "macOS", "user": "ana@example.com", "connectedToControl": true},
        {"addresses": ["100.101.102.106"], "id": "4", "nodeId": "nPc", "name": "office.tail1234.ts.net",
         "hostname": "OFFICE", "os": "windows", "user": "ben@example.com", "connectedToControl": true}
    ]}"""

    private val tailnet get() = (model.ui.value.page as Page.Tailscale).tailnet

    private fun openTailscale() {
        app.onNodeWithContentDescription("More").performClick()
        tap("Tailscale")
        waitFor("the page") { tailnet.connected != null && !tailnet.busy }
    }

    @Test
    fun aTailnetBecomesHosts() {
        createVault()
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        var web = "100.101.102.103"
        val server = Played(47856) { request ->
            asked += request
            when {
                "POST /api/v2/oauth/token" in request ->
                    if ("client_secret=tskey-client-good" in request) 200 to """{"access_token": "short-lived"}"""
                    else 401 to """{"message": "API token invalid"}"""
                "Bearer short-lived" in request -> 200 to tailnet(web)
                else -> 401 to """{"message": "API token invalid"}"""
            }
        }
        server.use {
            openTailscale()
            picture("54-tailscale-connect")
            assertTrue(asked.isEmpty())
            type("Client ID", "k123")
            type("Client secret", "tskey-client-bad")
            tap("Connect")
            waitFor("the refusal") { tailnet.error != null && !tailnet.busy }
            assertFalse("tskey" in tailnet.error!!)
            light(true)
            picture("54-tailscale-refused-light")
            light(false)
            type("Client secret", "tskey-client-good")
            tap("Connect")
            waitFor("the devices") { tailnet.devices?.size == 4 }

            type("Search", "tag:server")
            app.waitForIdle()
            app.onAllNodesWithText("nas").assertCountEquals(0)
            app.onNodeWithText("web").performClick()
            app.onNodeWithContentDescription("Clear the search").performClick()
            app.waitForIdle()
            app.onNodeWithText("nas").performClick()
            picture("55-tailnet")
            light(true)
            picture("55-tailnet-light")
            light(false)
            tap("Add 2 hosts")
            app.waitForIdle()
            type("Log in as", "root")
            scrollTo("Use the MagicDNS name").performClick()
            picture("56-tailnet-add")
            tap("Add 2 hosts")
            waitFor("the hosts") { model.ui.value.library.hosts.size == 2 && model.ui.value.page == null }
            val hosts = model.ui.value.library.hosts.associateBy { it.label }
            assertEquals("100.101.102.103", hosts["web"]!!.hostname)
            assertEquals("root", hosts["web"]!!.username)
            assertEquals("debian", hosts["web"]!!.brand!!.icon)

            // Later the device has another address: told, and only changed after a yes.
            web = "100.99.1.1"
            openTailscale()
            waitFor("the devices") { tailnet.devices?.size == 4 }
            app.onNodeWithText("1 host has an address that its device no longer uses.").assertExists()
            picture("57-tailnet-moved")
            tap("Update")
            app.waitForIdle()
            app.onNodeWithText("100.101.102.103 → 100.99.1.1").assertExists()
            picture("57-tailnet-question")
            assertEquals("100.101.102.103", model.ui.value.library.hosts.single { it.label == "web" }.hostname)
            tap("Update")
            waitFor("the address") { model.ui.value.library.hosts.single { it.label == "web" }.hostname == "100.99.1.1" }

            openTailscale()
            waitFor("the devices") { tailnet.devices?.size == 4 }
            app.onAllNodesWithContentDescription("More").onLast().performClick()
            tap("Forget the access")
            app.waitForIdle()
            tap("Forget")
            waitFor("the form") { tailnet.connected == false && !tailnet.busy }
            assertEquals(2, model.ui.value.library.hosts.size)
        }
    }

    @Test
    fun aLoginPageIsOpenedOnlyByATap() {
        createVault()
        val url = "https://login.tailscale.com/a/1234abcd"
        val text = "Tailscale SSH requires an additional check.\nTo authenticate, visit: $url"
        val waiting = kotlinx.coroutines.MainScope().launch {
            model.loginPage(LoginPage("Web server", "web.tail1234.ts.net", url, "login.tailscale.com", text))
        }
        waitFor("the question") { model.ui.value.question is Question.LoginPage }
        picture("58-login-page")
        light(true)
        picture("58-login-page-light")
        val opened = shadowOf(app.activity.application)
        assertNull(opened.nextStartedActivity)
        tap("Open the page")
        assertEquals(url, opened.nextStartedActivity.dataString)
        // It stays until the server has decided, which cancels the question.
        assertTrue(model.ui.value.question is Question.LoginPage)
        app.runOnUiThread { waiting.cancel() }
        waitFor("no question") { model.ui.value.question == null }
    }

    @Test
    fun aHostInATailnetAsksForTheVpn() {
        createVault()
        // No such name: the dial fails at once.
        host("Web server", "localhost.ts.net", 9, "root", null)
        tap("Web server")
        waitFor("the end") { model.ui.value.current?.status?.value is Tab.Status.Ended }
        app.onNodeWithText("This address belongs to a tailnet, and no VPN is on. Is Tailscale connected?").assertExists()
        // Tailscale is not installed here.
        app.onAllNodesWithText("Open Tailscale").assertCountEquals(0)
        picture("59-vpn-hint")
    }
}
