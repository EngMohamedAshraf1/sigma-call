package com.sigmabridge.call.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val TAG = "SigmaCall"
private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val KEY_ALIAS = "sigma_call_api_key"
private const val PREFS_NAME = "sigma_call_secure_prefs"
private const val PREF_BLOB = "api_key_blob"
private const val GCM_TAG_LENGTH_BITS = 128
private const val TRANSFORMATION = "AES/GCM/NoPadding"

/**
 * Result of attempting to read the stored API key. Deliberately distinct
 * from a plain nullable/blank String so "never saved" (NotConfigured) can
 * never be silently confused with "a value exists but is unreadable"
 * (Error) — e.g. if the Android Keystore key was invalidated by the OS.
 * Conflating those two would mean a real data-loss condition gets reported
 * to the user as if they just never entered a key.
 */
sealed class ApiKeyReadResult {
    data class Success(val apiKey: String) : ApiKeyReadResult()
    data object NotConfigured : ApiKeyReadResult()
    data class Error(val message: String) : ApiKeyReadResult()
}

/**
 * Stores the single Gemini API key locally.
 *
 * The key is encrypted with an AES-256-GCM key that lives inside the
 * Android Keystore (hardware-backed on most devices) and never leaves it —
 * only the resulting ciphertext + IV are written to SharedPreferences.
 * The plaintext API key is never written to disk, never logged, and never
 * displayed back in the UI.
 *
 * This intentionally avoids androidx.security:security-crypto
 * (EncryptedSharedPreferences), which Google deprecated — using the
 * platform Keystore APIs directly is simpler for this scope and adds no
 * extra dependency.
 */
class ApiKeyStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Encrypts and persists [apiKey], then immediately reads it back through
     * the real decrypt path (not an in-memory shortcut) to verify the round
     * trip actually works before reporting success.
     *
     * Uses commit() rather than apply(): apply() queues the disk write
     * asynchronously, which would make an "immediate" verification
     * meaningless (it could pass by reading the in-memory copy even if the
     * disk write later failed) and would risk losing the key if the process
     * dies right after Save. commit() blocks until the write is flushed.
     *
     * Returns true only if save + verification both succeeded.
     */
    fun save(apiKey: String): Boolean {
        Log.i(TAG, "API_KEY_SAVE_START")
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(apiKey.toByteArray(Charsets.UTF_8))
            val blob = Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(ciphertext, Base64.NO_WRAP)

            val written = prefs.edit().putString(PREF_BLOB, blob).commit()
            if (!written) {
                Log.e(TAG, "API_KEY_SAVE_ERROR: SharedPreferences.commit() returned false")
                return false
            }

            when (val verify = readResult()) {
                is ApiKeyReadResult.Success -> {
                    val matches = verify.apiKey == apiKey
                    if (matches) {
                        Log.i(TAG, "API_KEY_SAVE_SUCCESS length=${apiKey.length}")
                    } else {
                        Log.e(TAG, "API_KEY_SAVE_ERROR: read-back did not match what was saved")
                    }
                    matches
                }
                is ApiKeyReadResult.NotConfigured -> {
                    Log.e(TAG, "API_KEY_SAVE_ERROR: read-back found nothing immediately after write")
                    false
                }
                is ApiKeyReadResult.Error -> {
                    Log.e(TAG, "API_KEY_SAVE_ERROR: read-back failed: ${verify.message}")
                    false
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "API_KEY_SAVE_ERROR: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * Reads and decrypts the stored key via SharedPreferences + the Android
     * Keystore only — never an in-memory/cached value, so this always
     * reflects the real persisted source of truth. Never throws.
     */
    fun readResult(): ApiKeyReadResult {
        val blob = prefs.getString(PREF_BLOB, null)
        if (blob == null) {
            Log.i(TAG, "API_KEY_READ_EMPTY")
            return ApiKeyReadResult.NotConfigured
        }

        val parts = blob.split(":")
        if (parts.size != 2) {
            Log.e(TAG, "API_KEY_READ_ERROR: MalformedBlob: unexpected part count=${parts.size}")
            return ApiKeyReadResult.Error("Secure storage unavailable")
        }

        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            val apiKey = String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            Log.i(TAG, "API_KEY_READ_SUCCESS length=${apiKey.length}")
            ApiKeyReadResult.Success(apiKey)
        } catch (t: Throwable) {
            // A blob exists but can't be decrypted — e.g. the Keystore key
            // was invalidated by the OS (device unlock method changed,
            // Keystore wiped, etc.). This is a real problem and must NOT be
            // reported as "not configured", or a previously-saved key would
            // silently look like it was never entered.
            Log.e(TAG, "API_KEY_READ_ERROR: ${t.javaClass.simpleName}: ${t.message}")
            ApiKeyReadResult.Error("Secure storage unavailable")
        }
    }

    /** Convenience wrapper for callers that only need the key string. */
    fun get(): String = (readResult() as? ApiKeyReadResult.Success)?.apiKey ?: ""

    fun isConfigured(): Boolean = readResult() is ApiKeyReadResult.Success

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return keyGenerator.generateKey()
    }
}
