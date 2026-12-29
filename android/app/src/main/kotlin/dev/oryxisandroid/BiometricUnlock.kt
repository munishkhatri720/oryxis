package dev.oryxisandroid

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume

/**
 * Keeps the vault password sealed by a key that never leaves the phone's
 * secure hardware. The key works once per unlock with a strong biometric or,
 * from Android 11 on, the phone's PIN, pattern or password; it is gone when
 * the screen lock is removed. Before Android 11 only a scan opens it, and a
 * new fingerprint or face destroys it.
 */
class BiometricUnlock(private val context: Context) {
    private val file = context.noBackupFilesDir.resolve("screen-lock")

    /** From before the PIN was accepted: its key takes nothing but a scan. */
    private val oldFile = context.noBackupFilesDir.resolve("biometric")

    private val on = MutableStateFlow(file.exists() || oldFile.exists())
    val isOn = on.asStateFlow()

    fun isAvailable(): Boolean {
        val manager = context.getSystemService(BiometricManager::class.java) ?: return false
        val answer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            manager.canAuthenticate(SCAN_OR_PIN)
        } else {
            @Suppress("DEPRECATION")
            manager.canAuthenticate()
        }
        return answer == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun turnOff() {
        file.delete()
        oldFile.delete()
        try {
            keyStore().apply {
                deleteEntry(KEY)
                deleteEntry(OLD_KEY)
            }
        } catch (_: GeneralSecurityException) {
            // Without the file it opens nothing.
        }
        on.value = false
    }

    /** Seal [password], once the person unlocked. Cancelled, it stays as it was. */
    suspend fun turnOn(activity: Activity, password: String) {
        try {
            val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, newKey()) }
            val ready = scan(activity, cipher) ?: return
            val sealed = ready.doFinal(password.toByteArray())
            // Whole or not at all: half of it would be there at every start.
            val part = File(file.path + ".new")
            part.writeBytes(ready.iv + sealed)
            if (!part.renameTo(file)) throw IOException()
            oldFile.delete()
            keyStore().deleteEntry(OLD_KEY)
            on.value = true
        } catch (e: Exception) {
            if (!isExpected(e)) throw e
            turnOff()
        }
    }

    sealed interface Opened {
        data class Password(val password: String) : Opened

        /** The scan was cancelled. */
        data object Nothing : Opened

        /** The person chose the password, or no scan works for now. */
        data object UsePassword : Opened

        /** The key is gone, and the biometric unlock with it. */
        data object Invalidated : Opened
    }

    suspend fun open(activity: Activity): Opened {
        try {
            var typing = false
            val old = !file.exists()
            val stored = (if (old) oldFile else file).readBytes()
            val key = keyStore().getKey(if (old) OLD_KEY else KEY, null) as SecretKey? ?: throw KeyPermanentlyInvalidatedException()
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, stored, 0, IV_BYTES))
            val ready = scan(activity, cipher, onlyScan = old) { typing = true }
                ?: return if (typing) Opened.UsePassword else Opened.Nothing
            val password = ready.doFinal(stored, IV_BYTES, stored.size - IV_BYTES)
            val opened = Opened.Password(password.decodeToString()).also { password.fill(0) }
            // Once more, this one time, for a key that takes the PIN too.
            if (old && acceptsPin) turnOn(activity, opened.password)
            return opened
        } catch (e: Exception) {
            if (!isExpected(e)) throw e
            turnOff()
            return Opened.Invalidated
        }
    }

    /** What the storage and the key store throw. The typed password still
     *  opens the vault, so none of it may end the app. */
    private fun isExpected(e: Exception) =
        e is IOException || e is GeneralSecurityException || e is ProviderException || e is IllegalArgumentException

    private fun keyStore() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun newKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            // Before Android 11 a key without a time limit asks for a
            // strong biometric on every use, which is what this spells out.
            .setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            spec.setUserAuthenticationParameters(
                0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
        } else {
            spec.setInvalidatedByBiometricEnrollment(true)
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            .apply { init(spec.build()) }
            .generateKey()
    }

    private suspend fun scan(
        activity: Activity,
        cipher: Cipher,
        onlyScan: Boolean = !acceptsPin,
        onPassword: () -> Unit = {},
    ): Cipher? = suspendCancellableCoroutine { waiting ->
        val cancel = CancellationSignal()
        waiting.invokeOnCancellation { cancel.cancel() }
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(activity.getString(R.string.app_name))
            .setConfirmationRequired(false)
        if (onlyScan) {
            prompt.setNegativeButton(activity.getString(R.string.use_password), activity.mainExecutor) { _, _ ->
                onPassword()
                if (waiting.isActive) waiting.resume(null)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // With the PIN, the system puts its own button for it there.
            prompt.setAllowedAuthenticators(
                if (onlyScan) BiometricManager.Authenticators.BIOMETRIC_STRONG else SCAN_OR_PIN,
            )
        }
        prompt.build().authenticate(
            BiometricPrompt.CryptoObject(cipher),
            cancel,
            activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (waiting.isActive) waiting.resume(result.cryptoObject?.cipher)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    val stopped = errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT
                    // Too many tries, say: another scan would fail as well.
                    if (!stopped) onPassword()
                    if (waiting.isActive) waiting.resume(null)
                }
            },
        )
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val KEY = "vault-password-screen-lock"
        const val OLD_KEY = "vault-password"

        /** Before Android 11, a PIN cannot open a key for a single use. */
        val acceptsPin = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        const val SCAN_OR_PIN =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
