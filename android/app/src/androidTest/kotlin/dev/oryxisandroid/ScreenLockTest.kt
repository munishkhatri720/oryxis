package dev.oryxisandroid

import android.app.Activity
import android.content.Intent
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.concurrent.thread

/** The system's own lock and key store: nothing else opens a vault. */
@RunWith(AndroidJUnit4::class)
class ScreenLockTest {
    private val device = InstrumentationRegistry.getInstrumentation()
    private var pin: String? = null

    private fun shell(command: String) =
        AutoCloseInputStream(device.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    private fun setPin(new: String?) {
        val old = pin?.let { " --old $it" }.orEmpty()
        val said = shell(if (new == null) "locksettings clear$old" else "locksettings set-pin$old $new")
        pin = new
        // The key store hears of it a moment later.
        Thread.sleep(2000)
        assertTrue(said, "ailed" !in said && "doesn't match" !in said)
    }

    /** What the person does when the system asks. */
    private fun <T> typing(use: suspend () -> T): T {
        var done = false
        val fingers = thread {
            while (!done) {
                Thread.sleep(3000)
                if (!done) shell("input text $pin")
                if (!done) shell("input keyevent 66")
            }
        }
        try {
            return runBlocking(Dispatchers.Main) { withTimeout(90_000) { use() } }
        } finally {
            done = true
            fingers.join()
        }
    }

    @After
    fun noPin() {
        if (pin != null) setPin(null)
    }

    @Test
    fun thePinOpensWhatItSealedUntilItIsRemoved() {
        shell("input keyevent KEYCODE_WAKEUP")
        val context = device.targetContext
        val lock = ScreenLock(context)
        lock.forget()
        assertFalse(lock.isAvailable())
        setPin("1234")
        assertTrue(lock.isAvailable())
        val activity: Activity = device.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            val secret = ScreenLock.newSecret()
            assertTrue(typing { lock.keep(activity, secret) })
            assertEquals(ScreenLock.Opened.Secret(secret), typing { ScreenLock(context).open(activity) })
            // Another PIN is still the lock of the same person.
            setPin("5678")
            assertEquals(ScreenLock.Opened.Secret(secret), typing { ScreenLock(context).open(activity) })
            setPin(null)
            val after = runBlocking(Dispatchers.Main) { withTimeout(30_000) { ScreenLock(context).open(activity) } }
            assertEquals(ScreenLock.Opened.Lost, after)
        } finally {
            lock.forget()
            device.runOnMainSync { activity.finish() }
        }
    }
}
