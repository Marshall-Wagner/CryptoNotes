package com.cryptonotes.android

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import org.bouncycastle.util.encoders.Base64
import java.security.GeneralSecurityException
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Whether [Fingerprint] can be used. */
fun Context.supportsFingerprint(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)

/**
 * Unlocking with a fingerprint. The key of the vault is saved, encrypted with a second key
 * that never leaves the phone's keystore. Android only lets that one be used right after a
 * fingerprint was recognized, and destroys it when another fingerprint is added.
 */
@RequiresApi(Build.VERSION_CODES.P)
class Fingerprint(private val activity: Activity) {

    companion object {
        private const val ALIAS = "fingerprint"
        private const val IV_LEN = 12
    }

    private val prefs = activity.getSharedPreferences("fingerprint", Context.MODE_PRIVATE)
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    val isOn get() = prefs.contains("key")

    fun turnOff() {
        prefs.edit { remove("key") }
        keyStore.deleteEntry(ALIAS)
    }

    /** Save the key of the vault. [onDone] gets a message to show if that failed, or null. */
    fun turnOn(key: SecretKey, onDone: (String?) -> Unit) {
        turnOff()
        val cipher = try {
            cipher().apply { init(Cipher.ENCRYPT_MODE, newKey()) }
        } catch (e: InvalidAlgorithmParameterException) {
            return onDone(activity.getString(R.string.err_no_fingerprint))
        } catch (e: Exception) {
            return onDone(activity.getString(R.string.err_generic))
        }
        ask(R.string.fingerprint_turn_on, R.string.cancel, cipher, key.encoded) { encrypted, message ->
            if (encrypted != null) prefs.edit { putString("key", Base64.toBase64String(cipher.iv + encrypted)) }
            else turnOff()
            onDone(message)
        }
    }

    /** Ask for a fingerprint. [onDone] gets the key of the vault, or null and maybe a message to show. */
    fun unlock(onDone: (SecretKey?, String?) -> Unit) {
        val saved = Base64.decode(prefs.getString("key", ""))
        val cipher = try {
            val key = keyStore.getKey(ALIAS, null) ?: throw GeneralSecurityException("No key")
            cipher().apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, saved, 0, IV_LEN)) }
        } catch (e: Exception) {
            turnOff()
            return onDone(null, activity.getString(R.string.err_fingerprint_changed))
        }
        val encrypted = saved.copyOfRange(IV_LEN, saved.size)
        ask(R.string.lock_subtitle_unlock, R.string.use_password, cipher, encrypted) { key, message ->
            onDone(key?.let { SecretKeySpec(it, "AES") }, message)
        }
    }

    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")

    /** Throws [InvalidAlgorithmParameterException] if the phone has no fingerprint set up. */
    private fun newKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .build()
        )
        generateKey()
    }

    /**
     * Ask for a fingerprint and use [cipher] on [data]. [onDone] gets the result, or null and
     * a message, unless the user cancelled.
     */
    private fun ask(title: Int, cancel: Int, cipher: Cipher, data: ByteArray, onDone: (ByteArray?, String?) -> Unit) {
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val out = try { cipher.doFinal(data) } catch (e: Exception) { null }
                onDone(out, if (out == null) activity.getString(R.string.err_generic) else null)
            }

            override fun onAuthenticationError(code: Int, message: CharSequence) {
                val cancelled = code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                    code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                onDone(null, if (cancelled) null else message.toString())
            }
        }
        BiometricPrompt.Builder(activity)
            .setTitle(activity.getString(title))
            .setNegativeButton(activity.getString(cancel), activity.mainExecutor) { _, _ -> onDone(null, null) }
            .build()
            .authenticate(BiometricPrompt.CryptoObject(cipher), CancellationSignal(), activity.mainExecutor, callback)
    }
}
