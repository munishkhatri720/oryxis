package dev.oryxisandroid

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
}
