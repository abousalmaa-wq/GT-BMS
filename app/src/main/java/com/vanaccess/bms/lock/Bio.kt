// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.lock

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The app's lock opened by a fingerprint (Settings, protection). Android asks and answers; GT-BMS never sees the fingerprint.
 * The answer counts only if it frees a key kept in the phone's secure hardware, made when the person turned this on:
 * a finger added to the phone later destroys that key, so it does not open GT-BMS until the password is given again.
 */
object Bio {
    private const val KEY = "gtbms-lock"
    private const val MODE = "AES/GCM/NoPadding"
    private var open: CancellationSignal? = null

    /** "ok", "none" (no fingerprint set up on the phone), "weak" (a sensor that cannot guard a key) or "no" (no such sensor, or Android is too old). */
    fun state(c: Context): String {
        if (Build.VERSION.SDK_INT < 28) return "no"
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION") val f = c.getSystemService(android.hardware.fingerprint.FingerprintManager::class.java)
            @Suppress("DEPRECATION") return when { f == null || !f.isHardwareDetected -> "no"; !f.hasEnrolledFingerprints() -> "none"; else -> "ok" }
        }
        val m = c.getSystemService(BiometricManager::class.java) ?: return "no"
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 30) m.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) else m.canAuthenticate()
        return when (r) { BiometricManager.BIOMETRIC_SUCCESS -> "ok"; BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> "none"
            else -> if (Build.VERSION.SDK_INT >= 30 && m.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK).let { it == BiometricManager.BIOMETRIC_SUCCESS || it == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED }) "weak" else "no" }
    }

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    fun forget() { runCatching { store().deleteEntry(KEY) } }

    private fun make() {
        val b = KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256)
            .setUserAuthenticationRequired(true).setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= 30) b.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(b.build()) }.generateKey()
    }

    /** The key that a real fingerprint frees: null with the reason given to done ("changed" or "no"). */
    private fun cipher(fresh: Boolean, done: (String) -> Unit): Cipher? = try {
        if (fresh) { forget(); make() }
        val k = store().getKey(KEY, null) as? SecretKey
        if (k == null) { done("changed"); null } else Cipher.getInstance(MODE).apply { init(Cipher.ENCRYPT_MODE, k) }
    } catch (e: KeyPermanentlyInvalidatedException) { forget(); done("changed"); null } catch (e: Exception) { done("no"); null }

    fun stop() { open?.cancel(); open = null }

    /**
     * Waits for a finger on the sensor without any window of Android's, so GT-BMS shows its own fingerprint and the
     * pattern or the password can be given meanwhile. miss: a finger that is not one of the phone's. done once: "ok",
     * "cancel" (interrupted, the app left the screen), "changed", "lockout" (too many tries, for a while), "prompt"
     * where this phone lets only its own window read the finger (often a sensor under the screen), or "no".
     */
    @Suppress("DEPRECATION")
    fun listen(act: Activity, fresh: Boolean, miss: () -> Unit, done: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < 28) return done("no")
        when (state(act)) { "ok" -> {}; "none" -> { forget(); return done(if (fresh) "no" else "changed") }; else -> return done("no") }
        val f = act.getSystemService(android.hardware.fingerprint.FingerprintManager::class.java)
        if (f == null || !runCatching { f.isHardwareDetected && f.hasEnrolledFingerprints() }.getOrDefault(false)) return done("prompt")
        val sig = CancellationSignal()
        var said = false
        val say = { r: String -> if (!said) { said = true; if (open === sig) open = null; if (r != "ok" && fresh) forget(); done(r) } }
        val c = cipher(fresh, say) ?: return
        open?.cancel(); open = sig
        try {
            f.authenticate(android.hardware.fingerprint.FingerprintManager.CryptoObject(c), sig, 0, object : android.hardware.fingerprint.FingerprintManager.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: android.hardware.fingerprint.FingerprintManager.AuthenticationResult?) {
                    // the key works only now, after a real fingerprint
                    say(if (runCatching { r?.cryptoObject?.cipher?.doFinal(ByteArray(16)) != null }.getOrDefault(false)) "ok" else "no")
                }
                override fun onAuthenticationFailed() { if (!said) miss() }
                override fun onAuthenticationError(code: Int, msg: CharSequence?) {
                    say(when (code) {
                        android.hardware.fingerprint.FingerprintManager.FINGERPRINT_ERROR_LOCKOUT,
                        android.hardware.fingerprint.FingerprintManager.FINGERPRINT_ERROR_LOCKOUT_PERMANENT -> "lockout"
                        android.hardware.fingerprint.FingerprintManager.FINGERPRINT_ERROR_CANCELED -> "cancel"
                        else -> "prompt"
                    })
                }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (e: Exception) { say("prompt") }
    }

    /** Android's own window, where [listen] cannot. fresh: being turned on, with a new key. done once, with "ok", "cancel", "changed" or "no". On the main thread. */
    fun ask(act: Activity, fresh: Boolean, title: String, text: String, cancel: String, done: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < 28) return done("no")
        when (state(act)) { "ok" -> {}; "none" -> { forget(); return done(if (fresh) "no" else "changed") }; else -> return done("no") }
        val sig = CancellationSignal()
        var said = false
        val say = { r: String -> if (!said) { said = true; if (open === sig) open = null; done(r) } }
        val cipher = cipher(fresh, say) ?: return
        open?.cancel(); open = sig
        val b = BiometricPrompt.Builder(act).setTitle(title).apply { if (text.isNotEmpty()) setSubtitle(text) }.setNegativeButton(cancel, act.mainExecutor) { _, _ -> say("cancel") }
        if (Build.VERSION.SDK_INT >= 29) b.setConfirmationRequired(false)
        if (Build.VERSION.SDK_INT >= 30) b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        try {
            b.build().authenticate(BiometricPrompt.CryptoObject(cipher), sig, act.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult?) {
                    // the key works only now, after a real fingerprint
                    val ok = runCatching { r?.cryptoObject?.cipher?.doFinal(ByteArray(16)) != null }.getOrDefault(false)
                    if (!ok && fresh) forget()
                    say(if (ok) "ok" else "no")
                }
                override fun onAuthenticationError(code: Int, msg: CharSequence?) { if (fresh) forget(); say("cancel") }
            })
        } catch (e: Exception) { say("no") }
    }
}
