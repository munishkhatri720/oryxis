package dev.oryxisandroid

import android.app.Activity
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.core.os.BundleCompat
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.oryxis_mobile.MobileVault
import uniffi.oryxis_mobile.ObjectStorage
import uniffi.oryxis_mobile.StorageDraft
import uniffi.oryxis_mobile.StorageProgress
import uniffi.oryxis_mobile.StorageProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.time.Duration
import java.util.Random

/** The object storage screens, with the real engine, against a real MinIO. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-420dpi")
class StorageTest {
    @get:Rule
    val app = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val files = TemporaryFolder()

    private val model get() = app.activity.model
    private val vault
        get() = AppModel::class.java.getDeclaredField("vault").apply { isAccessible = true }.get(model) as MobileVault

    private lateinit var minio: Process
    private lateinit var address: String

    @Before
    fun startMinio() {
        val port = ServerSocket(0).use { it.localPort }
        address = "http://127.0.0.1:$port"
        minio = ProcessBuilder("minio", "server", "--quiet", "--address", "127.0.0.1:$port", files.newFolder("minio").path)
            .redirectErrorStream(true).redirectOutput(files.newFile("minio.log"))
            .apply {
                environment()["MINIO_BROWSER"] = "off"
                environment()["MINIO_ROOT_USER"] = "test-access-key"
                environment()["MINIO_ROOT_PASSWORD"] = "test-secret-key"
            }.start()
        val deadline = System.nanoTime() + 30_000_000_000
        while (true) {
            try {
                if ((URL("$address/minio/health/live").openConnection() as HttpURLConnection).responseCode == 200) break
            } catch (_: java.io.IOException) {
                // Not yet.
            }
            check(minio.isAlive && System.nanoTime() < deadline) { files.root.resolve("minio.log").readText() }
            Thread.sleep(50)
        }
    }

    @After
    fun stopMinio() {
        minio.destroyForcibly().waitFor()
    }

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
            check(System.nanoTime() < deadline) {
                val storage = model.ui.value.storages.firstOrNull()
                "$what: never. ${model.ui.value.error} ${storage?.state?.value} ${storage?.transfers?.value?.map { it.name to it.status.value }}"
            }
            Thread.sleep(20)
        }
    }

    private fun type(field: String, text: String) =
        app.onNode(hasText(field) and hasSetTextAction()).performScrollTo().performTextReplacement(text)

    private fun tap(text: String) = app.onAllNodesWithText(text).onLast().performClick()

    private fun press(name: String) = app.onNodeWithContentDescription(name).performClick()

    private fun goBack() {
        app.waitForIdle()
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

    private fun createVault() {
        waitFor("the first screen") { model.ui.value.phase == Phase.Create }
        type("New password", "correct horse")
        type("Repeat the password", "correct horse")
        tap("Create")
        waitFor("the open vault") { model.ui.value.phase == Phase.Open && !model.ui.value.busy }
        app.onNodeWithText("Later").performScrollTo().performClick()
        waitFor("the hosts") { model.ui.value.page == null }
    }

    private fun draft(name: String = "Test storage", bucket: String? = null) = StorageDraft(
        null, name, StorageProvider.OTHER, "", address, true, true, bucket, "test-access-key", "test-secret-key", null,
    )

    private fun ObjectStorage.put(bucket: String, key: String, content: ByteArray, type: String = "text/plain") = runBlocking {
        val file = files.newFile().apply { writeBytes(content) }
        StorageProgress().use { upload(bucket, key, file.path, type).run(true, it) }
    }

    private fun ObjectStorage.keys(bucket: String) = runBlocking { list(bucket, "", false, null).objects.map { it.key } }

    private fun ObjectStorage.read(bucket: String, key: String): String = runBlocking {
        val file = files.newFile()
        StorageProgress().use { download(bucket, key, file.path, it) }
        file.readText()
    }

    /** An account whose storage holds something, and is open. */
    private fun withStorage(use: (Storage, ObjectStorage) -> Unit) {
        createVault()
        val id = vault.saveStorageAccount(draft())
        vault.openStorage(id).use { far ->
            runBlocking {
                far.createBucket("website")
                far.createBucket("backups")
                far.createBucket("empty")
            }
            far.put("website", "index.html", "<html>".toByteArray(), "text/html")
            far.put("website", "robots.txt", "User-agent: *".toByteArray())
            far.put("website", "images/logo.png", ByteArray(90_000), "image/png")
            far.put("website", "images/2024/team photo.jpg", ByteArray(420_000), "image/jpeg")
            far.put("website", "downloads/manual.pdf", ByteArray(1_300_000), "application/pdf")
            far.put("backups", "db/monday.tar.gz", ByteArray(2_600_000), "application/gzip")
            app.runOnUiThread { model.openStorageOf(id) }
            waitFor("the buckets") { model.ui.value.storages.singleOrNull()?.state?.value?.run { buckets?.size == 3 && !busy } == true }
            use(model.ui.value.storages.single(), far)
        }
    }

    /** As a tap on the account does, for one that this test wrote itself. */
    private fun AppModel.openStorageOf(id: String) = open(vault.storageAccounts().single { it.id == id })

    private fun Storage.idle() = !state.value.busy

    private fun folder(storage: Storage, bucket: String, prefix: String = "") {
        app.runOnUiThread { storage.show(Storage.View.Folder(bucket, prefix)) }
        waitFor("the folder $bucket/$prefix") { storage.idle() && storage.state.value.listing != null }
    }

    private fun Storage.done() = transfers.value.let { all ->
        all.firstNotNullOfOrNull { it.status.value as? Transfer.Status.Failed }?.let { error("failed: ${it.error}") }
        all.isNotEmpty() && all.all { it.status.value == Transfer.Status.Done } && idle()
    }

    @Test
    fun aStorageAccountIsAdded() {
        createVault()
        press("More")
        tap("Object storage")
        app.waitForIdle()
        picture("30-storage-none")
        app.onAllNodesWithText("Add a storage account").onLast().performClick()
        app.waitForIdle()
        picture("30-storage-form")
        app.onNodeWithText("Provider").performClick()
        tap("MinIO or another server")
        type("Name", "Home server")
        type("Address", address)
        type("Access key ID", "test-access-key")
        type("Secret access key", "not the key")
        // Not before the person agreed to it.
        app.onNodeWithText("Test and save").assertIsNotEnabled()
        app.onNodeWithContentDescription("Use it without encryption").performScrollTo().performClick()
        app.onNodeWithText("Test and save").assertIsEnabled()
        picture("30-storage-open")
        app.onNodeWithText("Test and save").performClick()
        waitFor("the refusal") { model.ui.value.error != null && !model.ui.value.busy }
        assertTrue(model.ui.value.library.storages.isEmpty())
        waitFor("the way around it") { runCatching { app.onNodeWithText("Save without the test").assertIsDisplayed() }.isSuccess }
        picture("30-storage-refused")
        type("Secret access key", "test-secret-key")
        app.onNodeWithText("Test and save").performClick()
        waitFor("the account") { model.ui.value.library.storages.size == 1 && model.ui.value.page == null }
        app.onNodeWithText("Home server").assertExists()
        picture("30-storage-accounts")

        // Its keys stay when it is edited without them.
        press("Edit Home server")
        app.waitForIdle()
        type("Name", "Attic server")
        app.onNodeWithText("Test and save").performClick()
        waitFor("the new name") { model.ui.value.library.storages.single().name == "Attic server" && model.ui.value.page == null }

        tap("Attic server")
        waitFor("no buckets") { model.ui.value.storages.single().run { idle() && state.value.buckets?.isEmpty() == true } }
        picture("30-storage-no-buckets")
        app.runOnUiThread { model.ui.value.storages.single().createBucket("photos") }
        waitFor("the bucket") { model.ui.value.storages.single().run { idle() && state.value.buckets?.size == 1 } }

        app.runOnUiThread { model.delete(model.ui.value.library.storages.single()) }
        waitFor("no account") { model.ui.value.library.storages.isEmpty() && model.ui.value.storages.isEmpty() }
    }

    @Test
    fun bucketsAreMeasuredAndLookedAt() = withStorage { storage, far ->
        for (look in listOf(Appearance.Dark, Appearance.Light)) {
            val name = look.name.lowercase()
            app.runOnUiThread { model.settings.setAppearance(look) }
            if (look == Appearance.Dark) {
                picture("31-$name-buckets-new")
                tap("Measure all")
                waitFor("the measurement") { storage.measuring.value == null && storage.state.value.usage.size == 3 }
            }
            picture("31-$name-buckets")
            app.runOnUiThread { storage.show(Storage.View.About("website")) }
            waitFor("the facts") { storage.idle() && storage.state.value.facts != null }
            picture("31-$name-about")
            app.onNodeWithText("Lifecycle rules").performScrollTo()
            app.onNodeWithText("Delete bucket").performScrollTo()
            picture("31-$name-about-more")
            goBack()
            folder(storage, "website")
            picture("31-$name-objects")
            app.runOnUiThread { storage.show(Storage.View.Details("website", "index.html")) }
            waitFor("the details") { storage.idle() && storage.state.value.details != null }
            picture("31-$name-details")
            app.runOnUiThread { storage.show(Storage.View.Share("website", "index.html")) }
            picture("31-$name-share")
            goBack()
            goBack()
            goBack()
            waitFor("the buckets again") { storage.idle() && storage.state.value.view == Storage.View.Buckets }
        }
        val usage = storage.state.value.usage.getValue("website")
        assertEquals(5uL, usage.objects)
        assertEquals(1_810_019uL, usage.bytes)
        assertEquals("downloads", usage.folders.first().name.trimEnd('/'))
        // It is still known the next time.
        assertEquals(3, vault.storageUsage(storage.account.id).size)

        // A bucket with something in it goes only with its name typed.
        app.runOnUiThread { storage.show(Storage.View.DeleteBucket("backups")) }
        app.waitForIdle()
        app.onNode(hasText("Delete bucket") and hasClickAction()).assertIsNotEnabled()
        type("Type the bucket's name to delete it", "backups")
        picture("31-delete-bucket")
        app.onNode(hasText("Delete bucket") and hasClickAction()).performClick()
        waitFor("the bucket gone") { storage.done() && storage.state.value.buckets?.map { it.name } == listOf("empty", "website") }
        assertEquals(listOf("empty", "website"), runBlocking { far.buckets().map { it.name } })
        assertEquals(2, vault.storageUsage(storage.account.id).size)
    }

    @Test
    fun objectsAreUploadedFoundMovedAndDeleted() = withStorage { storage, far ->
        val resolver = shadowOf(app.activity.contentResolver)
        folder(storage, "website")
        val upload = Uri.parse("content://test/notes.txt")
        resolver.registerInputStreamSupplier(upload) { "first".byteInputStream() }
        val here = storage.state.value.view as Storage.View.Folder
        app.runOnUiThread { storage.upload(here, listOf(upload)) }
        waitFor("the upload") { storage.done() && storage.state.value.listing!!.objects.any { it.key == "notes.txt" } }
        assertEquals("text/plain", runBlocking { far.details("website", "notes.txt").contentType })

        // What is there is replaced only when the person says so.
        resolver.registerInputStreamSupplier(upload) { "second".byteInputStream() }
        app.runOnUiThread { storage.upload(here, listOf(upload)) }
        waitFor("the question") { storage.transfers.value.last().status.value == Transfer.Status.Exists }
        assertEquals("first", far.read("website", "notes.txt"))
        picture("32-exists")
        tap("Replace")
        waitFor("the second") { storage.done() }
        assertEquals("second", far.read("website", "notes.txt"))

        // One that goes up in parts.
        val large = ByteArray(17_000_000).also { Random(1).nextBytes(it) }
        val video = Uri.parse("content://test/video.mp4")
        resolver.registerInputStreamSupplier(video) { large.inputStream() }
        app.runOnUiThread { storage.upload(here, listOf(video)) }
        waitFor("the parts") { storage.done() && "video.mp4" in far.keys("website") }
        val saved = ByteArrayOutputStream()
        val place = Uri.parse("content://test/saved")
        resolver.registerOutputStreamSupplier(place) { saved }
        app.runOnUiThread { storage.download("website", "video.mp4", place) }
        waitFor("the download") { storage.done() && storage.transfers.value.size >= 1 && saved.size() == large.size }
        assertTrue(saved.toByteArray().contentEquals(large))

        // Found by how it begins, and sorted.
        press("Search")
        app.onNode(hasSetTextAction()).performTextInput("not")
        waitFor("the find") { storage.idle() && storage.state.value.listing?.objects?.map { it.key } == listOf("notes.txt") }
        app.onNodeWithText("robots.txt").assertDoesNotExist()
        picture("32-search")
        goBack()
        waitFor("everything") { storage.idle() && storage.state.value.listing!!.objects.size == 4 }
        app.onNodeWithContentDescription("Sorted by: Name").performClick()
        picture("32-sort")
        tap("Largest first")
        app.waitForIdle()

        // Into another bucket, by the storage itself.
        app.onNodeWithText("images").performTouchInput { longClick() }
        tap("robots.txt")
        app.onNodeWithText("2 selected").assertExists()
        picture("32-selected")
        press("Copy")
        folder(storage, "empty")
        picture("32-paste")
        tap("Move")
        waitFor("the move") { storage.done() && far.keys("empty").size == 3 }
        assertEquals(listOf("images/2024/team photo.jpg", "images/logo.png", "robots.txt"), far.keys("empty"))
        assertEquals(listOf("downloads/manual.pdf", "index.html", "notes.txt", "video.mp4"), far.keys("website"))
        waitFor("the list") { storage.idle() && storage.state.value.listing?.size == 2 }

        // Beside itself, a copy gets a name of its own.
        app.runOnUiThread {
            storage.put(Storage.Chosen("empty", listOf("robots.txt")), storage.state.value.view as Storage.View.Folder, move = false)
        }
        waitFor("the copy") { storage.done() && far.keys("empty").size == 4 }
        assertEquals("User-agent: *", far.read("empty", far.keys("empty").first { it.startsWith("robots") && it != "robots.txt" }))
        // A new name does not take the place of another object.
        app.runOnUiThread { storage.rename("empty", "robots.txt", "images") }
        waitFor("the new name") { storage.done() && "images" in far.keys("empty") && "robots.txt" !in far.keys("empty") }
        app.runOnUiThread { storage.rename("empty", "images", far.keys("empty").first { it.startsWith("robots") }) }
        waitFor("the other's name") { storage.transfers.value.last().status.value == Transfer.Status.Exists }
        app.runOnUiThread { storage.drop(storage.transfers.value.last()) }

        app.runOnUiThread { storage.delete(Storage.Chosen("empty", listOf("images/"))) }
        waitFor("the deletion") { storage.done() && far.keys("empty").none { it.startsWith("images/") } }
        assertTrue("images" in far.keys("empty"))
        assertTrue(Browser.transferFolder(app.activity.application).list()!!.isEmpty())
    }

    /** A folder the person picks, on this computer. */
    /** Changes names as Android's own does. */
    class Documents : ContentProvider() {
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            check(method == "android:createDocument") { method }
            val above = DocumentsContract.getDocumentId(BundleCompat.getParcelable(extras!!, "uri", Uri::class.java))
            val file = File(above, extras.getString("_display_name")!!.replace(Regex("[:?*\"<>|]"), "_"))
            if (extras.getString("mime_type") == Document.MIME_TYPE_DIR) check(file.mkdir())
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree(File(above)), file.path)
            shadowOf(context!!.contentResolver).registerOutputStreamSupplier(uri) { file.outputStream() }
            return Bundle().apply { putParcelable("uri", uri) }
        }

        override fun query(uri: Uri, columns: Array<String>?, s: String?, a: Array<String>?, o: String?): MatrixCursor {
            val file = File(DocumentsContract.getDocumentId(uri))
            val found = if (uri.lastPathSegment == "children") file.listFiles()!!.sorted() else listOf(file)
            return MatrixCursor(columns!!).apply {
                for (one in found) {
                    val document = DocumentsContract.buildDocumentUriUsingTree(uri, one.path)
                    if (one.isFile) shadowOf(context!!.contentResolver).registerInputStreamSupplier(document) { one.inputStream() }
                    addRow(
                        columns.map {
                            when (it) {
                                Document.COLUMN_DOCUMENT_ID -> one.path
                                Document.COLUMN_DISPLAY_NAME -> one.name
                                Document.COLUMN_MIME_TYPE -> if (one.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                                else -> one.length()
                            }
                        },
                    )
                }
            }
        }

        override fun onCreate() = true
        override fun getType(uri: Uri) = null
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

        companion object {
            fun tree(folder: File): Uri = DocumentsContract.buildTreeDocumentUri("test.storage", folder.path)
        }
    }

    @Test
    fun foldersGoUpAndComeDown() = withStorage { storage, far ->
        Robolectric.setupContentProvider(Documents::class.java, "test.storage")
        val site = files.newFolder("site")
        site.resolve("css/themes").mkdirs()
        site.resolve("page one.html").writeText("<p>")
        site.resolve("css/a+b.css").writeText("a")
        site.resolve("css/themes/a&b.css").writeText("b")
        folder(storage, "empty")
        press("Add")
        picture("33-add")
        tap("Upload a folder")
        val asked = shadowOf(app.activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, asked.intent.action)
        app.runOnUiThread {
            shadowOf(app.activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(Documents.tree(site)))
        }
        waitFor("the folder") { storage.done() && storage.state.value.listing?.folders == listOf("site/") }
        assertEquals(listOf("site/css/a+b.css", "site/css/themes/a&b.css", "site/page one.html"), far.keys("empty"))
        assertEquals("text/css", runBlocking { far.details("empty", "site/css/a+b.css").contentType })

        // With a name that no phone's storage takes.
        val outside = files.newFolder("near")
        val near = outside.resolve("picked").apply { mkdir() }
        far.put("empty", "site/what: now?.txt", "x".toByteArray())
        press("Actions for site")
        tap("Download")
        val where = shadowOf(app.activity).nextStartedActivityForResult
        app.runOnUiThread {
            shadowOf(app.activity).receiveResult(where.intent, Activity.RESULT_OK, Intent().setData(Documents.tree(near)))
        }
        waitFor("the download") { storage.transfers.value.last().upload.not() && storage.done() }
        assertEquals(listOf("picked"), outside.list()!!.toList())
        assertEquals("b", near.resolve("site/css/themes/a&b.css").readText())
        assertEquals("<p>", near.resolve("site/page one.html").readText())
        val got = near.resolve("site").list()!!.toList()
        assertEquals("$got ${storage.transfers.value.map { it.name to it.status.value }}", 1, got.count { it.startsWith("what") && '?' !in it && ':' !in it })
        picture("33-transfers")
    }

    @Test
    fun aLinkIsSharedAndALockForgets() = withStorage { storage, _ ->
        folder(storage, "website")
        app.runOnUiThread { storage.show(Storage.View.Share("website", "index.html")) }
        tap("Copy the link")
        app.waitForIdle()
        val clip = app.activity.getSystemService(ClipboardManager::class.java).primaryClip!!
        assertTrue(clip.description.extras.getBoolean("android.content.extra.IS_SENSITIVE"))
        val link = clip.getItemAt(0).text.toString()
        assertFalse("test-secret-key" in link)
        assertEquals("<html>", URL(link).readText())
        picture("34-link")

        app.runOnUiThread { storage.show(Storage.View.Details("website", "index.html")) }
        waitFor("the details") { storage.idle() && storage.state.value.details != null }
        app.runOnUiThread { storage.setType(storage.state.value.view as Storage.View.Details, "text/plain") }
        waitFor("the type") { storage.idle() && storage.state.value.details?.contentType == "text/plain" }

        app.runOnUiThread { model.lock() }
        waitFor("the lock") { model.ui.value.phase == Phase.Locked }
        assertTrue(model.ui.value.storages.isEmpty())
        assertTrue(model.ui.value.library.storages.isEmpty())
        assertEquals(Storage.State(), storage.state.value)
    }

    @Test
    fun aKeyForOneBucketSeesOnlyThat() {
        createVault()
        val all = vault.saveStorageAccount(draft())
        vault.openStorage(all).use { far -> runBlocking { far.createBucket("only-this"); far.createBucket("not-this") } }
        val id = vault.saveStorageAccount(draft("One bucket", "only-this"))
        app.runOnUiThread { model.openStorageOf(id) }
        waitFor("the bucket") { model.ui.value.storages.single().run { idle() && state.value.buckets?.map { it.name } == listOf("only-this") } }
        app.onNodeWithContentDescription("Add").assertDoesNotExist()
        press("Actions for only-this")
        app.onNodeWithText("Delete").assertDoesNotExist()
        goBack()
    }
}
