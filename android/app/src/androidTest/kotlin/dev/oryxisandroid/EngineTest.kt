package dev.oryxisandroid

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.oryxis_mobile.BackupAccount
import uniffi.oryxis_mobile.HostAuth
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.MobileException
import uniffi.oryxis_mobile.MobileVault
import uniffi.oryxis_mobile.SyncListener
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The engine loads on a device and keeps a vault there. */
@RunWith(AndroidJUnit4::class)
class EngineTest {
    @Test
    fun aVaultSurvivesBeingClosed() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = dir.resolve("test-${System.nanoTime()}.db")
        try {
            MobileVault.open(file.path).use { vault ->
                vault.create("correct horse")
                vault.saveHost(
                    HostDraft(
                        null, "box", "example.org", 22u, "me", HostAuth.PASSWORD, "hunter2",
                        keyId = null, identityId = null, group = "Work", jumpHosts = emptyList(),
                    ),
                )
            }
            MobileVault.open(file.path).use { vault ->
                assertTrue(vault.isInitialized() && vault.isLocked())
                assertThrows(MobileException.WrongPassword::class.java) { vault.unlock("wrong") }
                vault.unlock("correct horse")
                val host = vault.hosts().single()
                assertEquals("box", host.label)
                assertTrue(host.hasPassword)
            }
        } finally {
            dir.listFiles { f -> f.name.startsWith(file.name) }?.forEach { it.delete() }
        }
    }

    /** JNA finds both ends of a callback by name, which a minified build
     *  must have kept. */
    @Test
    fun theEngineCallsTheApp() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = dir.resolve("test-${System.nanoTime()}.db")
        val called = CountDownLatch(1)
        try {
            MobileVault.open(file.path).use { vault ->
                vault.create("correct horse")
                runBlocking {
                    vault.startSync(object : SyncListener {
                        override fun changed(vault: Boolean) = called.countDown()
                    })
                }
                assertTrue(called.await(30, TimeUnit.SECONDS))
                vault.lock()
            }
        } finally {
            dir.listFiles { f -> f.name.startsWith(file.name) }?.forEach { it.delete() }
        }
    }

    /** GitHub refusing a made-up token means that its certificate was
     *  accepted, by Android's own check. */
    @Test
    fun theEngineReachesGitHub() {
        // An emulator that has just started is not online yet.
        val deadline = System.nanoTime() + 90_000_000_000
        while (true) {
            val refusal = assertThrows(MobileException::class.java) {
                runBlocking { BackupAccount.github("github_pat_made_up", "") }
            }
            if (refusal is MobileException.Backup) return
            if (System.nanoTime() > deadline) throw AssertionError(refusal.message, refusal)
            Thread.sleep(3000)
        }
    }

    /** The order in which a remote desktop's pixels are copied to a bitmap. */
    @Test
    fun aBitmapKeepsRedFirst() {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(byteArrayOf(10, 80, 120, -1)))
        assertEquals(Color.rgb(10, 80, 120), bitmap.getPixel(0, 0))
    }
}
