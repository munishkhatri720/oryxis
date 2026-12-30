package dev.oryxisandroid

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume

/** The kinds of keys there are, each with a file of its own for what it sealed. */
enum class LockKind(val file: String, val key: String) {
    /** Works once after a scan or the PIN. */
    Once("screen-lock", "vault-password-screen-lock"),

    /** Works for some seconds after either: Android 10 has no better one that
     *  takes a PIN. */
    Seconds("screen-lock-seconds", "vault-secret-seconds"),

    /** From before the PIN was accepted. It takes nothing but a scan. */
    ScanOnly("biometric", "vault-password"),
}

/**
 * Keeps what opens the vault: a long random text that nobody ever sees, or
 * the password of a vault from before there was one. It is sealed by the
 * phone's lock, and lost when that lock is removed.
 */
class ScreenLock(private val context: Context) {
    private fun LockKind.stored() = context.noBackupFilesDir.resolve(file)

    /** Where it is, the best one first. */
    private fun found() = LockKind.entries.sortedByDescending { it == key.newest }.find { it.stored().exists() }

    /** Another one in the local tests, which have no lock screen. */
    internal var key: PhoneKey = KeystoreKey(context)

    private val kept = MutableStateFlow(found() != null)

    /** Whether the phone's lock opens the vault. */
    val isKept = kept.asStateFlow()

    fun isAvailable() = key.isAvailable()

    fun forget() {
        LockKind.entries.forEach {
            it.stored().delete()
            key.delete(it)
        }
        kept.value = false
    }

    /** Seal [secret], once the person unlocked, and tell whether that worked.
     *  The newest key is made anew, so what it sealed before is gone. */
    suspend fun keep(activity: Activity, secret: String): Boolean = try {
        val file = key.newest.stored()
        file.delete()
        val sealed = key.seal(activity, secret.toByteArray())
        if (sealed != null) {
            // Whole or not at all: half of it would be there at every start.
            val part = File(file.path + ".new")
            part.outputStream().use {
                it.write(sealed)
                it.fd.sync()
            }
            if (!part.renameTo(file)) throw IOException()
            (LockKind.entries - key.newest).forEach {
                it.stored().delete()
                key.delete(it)
            }
        }
        sealed != null
    } catch (e: Exception) {
        if (!isExpected(e)) throw e
        false
    } finally {
        kept.value = found() != null
    }

    sealed interface Opened {
        data class Secret(val secret: String) : Opened

        data object Cancelled : Opened

        /** The key is gone, and what it sealed with it. */
        data object Lost : Opened

        /** This time. Nothing is thrown away for it: there may be no other
         *  way into the vault. */
        data object Failed : Opened
    }

    suspend fun open(activity: Activity): Opened {
        try {
            val kind = found() ?: return Opened.Lost
            val opened = key.open(activity, kind, kind.stored().readBytes()) ?: return Opened.Cancelled
            val secret = opened.decodeToString().also { opened.fill(0) }
            // Once more, this one time, for a key that takes the PIN too. The
            // old one stays until that is done.
            if (kind != key.newest) keep(activity, secret)
            return Opened.Secret(secret)
        } catch (_: KeyPermanentlyInvalidatedException) {
            return Opened.Lost
        } catch (e: Exception) {
            if (!isExpected(e)) throw e
            // Not every version says it that plainly. The system deletes
            // these keys together with the lock.
            return if (key.isAvailable()) Opened.Failed else Opened.Lost
        }
    }

    /** What the storage and the key store throw. */
    private fun isExpected(e: Exception) =
        e is IOException || e is GeneralSecurityException || e is ProviderException || e is IllegalArgumentException

    companion object {
        /** What a new vault opens with. Nobody guesses 256 random bits. */
        fun newSecret(): String =
            Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
    }
}

/** Keys that only work for the person who can unlock the phone. */
interface PhoneKey {
    /** What [seal] makes. */
    val newest: LockKind

    fun isAvailable(): Boolean

    /** With a new key. `null` when the person did not unlock. */
    suspend fun seal(activity: Activity, secret: ByteArray): ByteArray?

    suspend fun open(activity: Activity, kind: LockKind, sealed: ByteArray): ByteArray?

    fun delete(kind: LockKind)
}

/** Keys that never leave the phone's secure hardware. */
private class KeystoreKey(private val context: Context) : PhoneKey {
    override val newest = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) LockKind.Once else LockKind.Seconds

    override fun isAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return context.getSystemService(KeyguardManager::class.java).isDeviceSecure
        val manager = context.getSystemService(BiometricManager::class.java) ?: return false
        return manager.canAuthenticate(SCAN_OR_PIN) == BiometricManager.BIOMETRIC_SUCCESS
    }

    override fun delete(kind: LockKind) {
        try {
            keyStore().deleteEntry(kind.key)
        } catch (_: GeneralSecurityException) {
            // Without the file it opens nothing.
        } catch (_: IOException) {
        }
    }

    override suspend fun seal(activity: Activity, secret: ByteArray): ByteArray? {
        val ready = unlocked(activity, newest, newKey(), Cipher.ENCRYPT_MODE, null) ?: return null
        return ready.iv + ready.doFinal(secret)
    }

    override suspend fun open(activity: Activity, kind: LockKind, sealed: ByteArray): ByteArray? {
        val key = keyStore().getKey(kind.key, null) as SecretKey? ?: throw KeyPermanentlyInvalidatedException()
        val ready = unlocked(activity, kind, key, Cipher.DECRYPT_MODE, GCMParameterSpec(128, sealed, 0, IV_BYTES))
        return ready?.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    /** A cipher that the person's scan or PIN made ready. */
    private suspend fun unlocked(activity: Activity, kind: LockKind, key: SecretKey, mode: Int, numbers: GCMParameterSpec?): Cipher? {
        val cipher = Cipher.getInstance(CIPHER)
        if (kind == LockKind.Seconds) {
            // First, as it tells whether the key still works. That it wants
            // somebody to unlock is no news.
            try {
                cipher.init(mode, key, numbers)
            } catch (_: UserNotAuthenticatedException) {
            }
            if (ask(activity, kind, null) == null) return null
            return cipher.apply { init(mode, key, numbers) }
        }
        cipher.init(mode, key, numbers)
        return ask(activity, kind, BiometricPrompt.CryptoObject(cipher))?.cryptoObject?.cipher
    }

    private fun keyStore() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun newKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(newest.key, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            spec.setUserAuthenticationParameters(
                0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
        } else {
            @Suppress("DEPRECATION")
            spec.setUserAuthenticationValidityDurationSeconds(SECONDS)
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            .apply { init(spec.build()) }
            .generateKey()
    }

    private suspend fun ask(
        activity: Activity, kind: LockKind, crypto: BiometricPrompt.CryptoObject?,
    ): BiometricPrompt.AuthenticationResult? = suspendCancellableCoroutine { waiting ->
        val cancel = CancellationSignal()
        waiting.invokeOnCancellation { cancel.cancel() }
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(activity.getString(R.string.app_name))
            .setConfirmationRequired(false)
        // Before Android 11 a key for one use takes nothing else.
        val onlyScan = kind == LockKind.ScanOnly || kind == LockKind.Once && Build.VERSION.SDK_INT < Build.VERSION_CODES.R
        if (onlyScan) {
            prompt.setNegativeButton(activity.getString(R.string.cancel), activity.mainExecutor) { _, _ ->
                if (waiting.isActive) waiting.resume(null)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // With the PIN, the system puts its own button for it there.
            prompt.setAllowedAuthenticators(
                if (onlyScan) BiometricManager.Authenticators.BIOMETRIC_STRONG else SCAN_OR_PIN,
            )
        } else if (kind == LockKind.Seconds) {
            @Suppress("DEPRECATION")
            prompt.setDeviceCredentialAllowed(true)
        }
        val answer = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (waiting.isActive) waiting.resume(result)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                if (waiting.isActive) waiting.resume(null)
            }
        }
        prompt.build().run {
            if (crypto == null) authenticate(cancel, activity.mainExecutor, answer)
            else authenticate(crypto, cancel, activity.mainExecutor, answer)
        }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val SCAN_OR_PIN =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val SECONDS = 10
    }
}
