package com.uplift.app.core.security

import android.content.Context
import android.util.Base64
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.shaded.protobuf.InvalidProtocolBufferException
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.KeyStoreException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Decryption result distinguishing readable plaintext from corruption in either
 * ciphertext or the Keystore-backed Tink keyset.
 */
sealed interface DecryptResult {
    data class Success(val plaintext: ByteArray) : DecryptResult
    data class Corrupted(val cause: Throwable) : DecryptResult
}

/**
 * Google Tink AEAD manager backed by an Android Keystore master key (`AES256_GCM`).
 *
 * Explicitly handles corruption recovery for BOTH:
 * 1. Corrupted encrypted DataStore values (returns [DecryptResult.Corrupted] so the caller
 *    wipes only the unreadable ciphertext entry).
 * 2. Corrupted or invalidated Android Keystore master key / Tink keyset (synchronously clears
 *    the keyset preferences via `commit()`, deletes the Keystore alias, invokes the registered
 *    ciphertext wipe callback, and rebuilds a fresh clean keyset).
 */
@Singleton
class AeadCryptoManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val lock = Any()

    @Volatile
    private var aeadInstance: Aead? = null

    @Volatile
    private var onKeysetReset: (() -> Unit)? = null

    /**
     * Registers a callback invoked whenever the Keystore master key or Tink keyset is reset,
     * ensuring unreadable ciphertext in encrypted DataStore is cleared immediately.
     */
    fun registerKeysetResetListener(listener: () -> Unit) {
        onKeysetReset = listener
    }

    fun encrypt(plaintext: ByteArray, associatedData: ByteArray): String = synchronized(lock) {
        val aead = getOrCreateAead()
        val ciphertext = aead.encrypt(plaintext, associatedData)
        Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }

    fun decrypt(ciphertextBase64: String, associatedData: ByteArray): DecryptResult =
        synchronized(lock) {
            val rawBytes = try {
                Base64.decode(ciphertextBase64, Base64.NO_WRAP)
            } catch (e: IllegalArgumentException) {
                return DecryptResult.Corrupted(e)
            }

            val aead = try {
                getOrCreateAead()
            } catch (e: Exception) {
                return DecryptResult.Corrupted(e)
            }

            return try {
                DecryptResult.Success(aead.decrypt(rawBytes, associatedData))
            } catch (e: GeneralSecurityException) {
                DecryptResult.Corrupted(e)
            } catch (e: IllegalArgumentException) {
                DecryptResult.Corrupted(e)
            }
        }

    /**
     * Explicitly wipes the Tink keyset preferences, deletes the Android Keystore master key
     * alias, invokes [onKeysetReset], and rebuilds a fresh AEAD instance.
     */
    fun resetKeysetAndMasterKey() = synchronized(lock) {
        clearKeysetAndAlias()
        aeadInstance = null
        onKeysetReset?.invoke()
        aeadInstance = buildAndSelfTestAead()
    }

    private fun getOrCreateAead(): Aead {
        aeadInstance?.let { return it }
        AeadConfig.register()
        return try {
            buildAndSelfTestAead().also { aeadInstance = it }
        } catch (e: Exception) {
            if (isRecoverableKeysetError(e)) {
                clearKeysetAndAlias()
                onKeysetReset?.invoke()
                buildAndSelfTestAead().also { aeadInstance = it }
            } else {
                throw e
            }
        }
    }

    private fun buildAndSelfTestAead(): Aead {
        val keysetHandle = AndroidKeysetManager.Builder()
            .withSharedPref(context, KEYSET_NAME, KEYSET_PREFS_NAME)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri(MASTER_KEY_URI)
            .build()
            .keysetHandle

        val aead = keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        // Self-test catches invalidated Keystore keys lazily failing only on first use.
        val probe = aead.encrypt(SELF_TEST_BYTES, SELF_TEST_AAD)
        val roundTripped = aead.decrypt(probe, SELF_TEST_AAD)
        if (!roundTripped.contentEquals(SELF_TEST_BYTES)) {
            throw GeneralSecurityException("Tink AEAD self-test mismatch")
        }
        return aead
    }

    private fun clearKeysetAndAlias() {
        // Synchronous commit ensures corrupted keyset is gone before re-initializing.
        context.getSharedPreferences(KEYSET_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            if (keyStore.containsAlias(KEYSTORE_ALIAS)) {
                keyStore.deleteEntry(KEYSTORE_ALIAS)
            }
        }
    }

    private fun isRecoverableKeysetError(error: Throwable): Boolean =
        error is GeneralSecurityException ||
            error is InvalidProtocolBufferException ||
            error is KeyStoreException ||
            error is IOException ||
            error is IllegalArgumentException

    companion object {
        const val KEYSET_PREFS_NAME = "uplift_tink_keyset_prefs"
        const val KEYSET_NAME = "uplift_auth_aead_keyset"
        const val KEYSTORE_ALIAS = "uplift_auth_master_key"
        const val MASTER_KEY_URI = "android-keystore://$KEYSTORE_ALIAS"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private val SELF_TEST_BYTES = byteArrayOf(0x55, 0x50, 0x4C, 0x46)
        private val SELF_TEST_AAD = "uplift.aead.selftest.v1".toByteArray(Charsets.UTF_8)
    }
}
