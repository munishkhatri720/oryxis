package dev.oryxisandroid

import android.app.Activity
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.io.IOException

/** A phone whose owner unlocks it at once, or does what a test says. The
 *  system's own key store and its question are not on this computer. */
class OpenPhone : PhoneKey {
    var hasLock = true
    var cancels = false
    var refusesNew = false
    var isGone = false
    var fails = false
    var asked = 0

    override var newest = LockKind.Once
    private val keys = mutableSetOf<LockKind>()

    override fun isAvailable() = hasLock

    override suspend fun seal(activity: Activity, secret: ByteArray): ByteArray? {
        asked++
        keys += newest
        return if (cancels || refusesNew) null else turned(secret)
    }

    override suspend fun open(activity: Activity, kind: LockKind, sealed: ByteArray): ByteArray? {
        asked++
        if (isGone || kind !in keys) throw KeyPermanentlyInvalidatedException()
        if (fails) throw IOException()
        return if (cancels) null else turned(sealed)
    }

    override fun delete(kind: LockKind) {
        keys -= kind
    }

    private fun turned(bytes: ByteArray) = ByteArray(bytes.size) { (bytes[it].toInt() xor 0x55).toByte() }
}

/** Create the vault on a phone that opens it, without the word about a backup. */
fun AppModel.createForTest(activity: Activity) {
    screenLock.key = OpenPhone()
    settings.toldOfBackup()
    create(activity)
}
