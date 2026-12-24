package com.bydmate.app.phonelink

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Raised when the Android Keystore cannot generate or use the pairing-key key; there is no fallback. */
class LinkKeyStoreException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Wraps and unwraps the 32-byte pairing key `K` with a non-exportable AES-256-GCM key generated
 * inside the Android Keystore (plan section 4.3.3).
 *
 * The wrapped form is the 12-byte IV, the ciphertext and the 16-byte tag
 * ([WRAPPED_KEY_BYTES] bytes for a 32-byte key). There is no fallback storage: any Keystore
 * failure raises [LinkKeyStoreException], and [isAvailable] lets the pairing flow refuse to
 * start instead.
 */
class LinkKeyStore private constructor(private val fixedKeyStore: KeyStore?) {

    /** Default store: the device's Android Keystore. */
    constructor() : this(null)

    private fun openKeyStore(): KeyStore =
        fixedKeyStore ?: KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    /** Whether the Keystore can generate or load the wrapping key right now. */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // any provider failure means "not usable"; no fallback exists
    fun isAvailable(): Boolean = synchronized(LOCK) {
        try {
            wrappingKey(openKeyStore())
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Encrypts [plaintext] with the Keystore key.
     *
     * @throws LinkKeyStoreException when the Keystore cannot generate or use its key.
     */
    @Suppress("TooGenericExceptionCaught") // all provider failures map to the one documented exception
    fun wrap(plaintext: ByteArray): ByteArray = synchronized(LOCK) {
        val iv: ByteArray
        val ciphertext: ByteArray
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey(openKeyStore()))
            iv = cipher.iv
            ciphertext = cipher.doFinal(plaintext)
        } catch (e: Exception) {
            throw LinkKeyStoreException("Keystore encryption unavailable", e)
        }
        // [unwrap] reads a fixed 12-byte IV; a different provider must not produce an unreadable blob.
        if (iv.size != IV_BYTES) throw LinkKeyStoreException("Keystore returned an unexpected IV length")
        iv + ciphertext
    }

    /**
     * Decrypts a wrapped key produced by [wrap].
     *
     * @throws LinkKeyStoreException when [wrapped] is malformed or the Keystore key is unavailable.
     */
    @Suppress("TooGenericExceptionCaught") // all provider failures map to the one documented exception
    fun unwrap(wrapped: ByteArray): ByteArray = synchronized(LOCK) {
        if (wrapped.size < IV_BYTES + TAG_BYTES) throw LinkKeyStoreException("Wrapped key too short")
        val plain = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                wrappingKey(openKeyStore()),
                GCMParameterSpec(TAG_BITS, wrapped, 0, IV_BYTES),
            )
            cipher.doFinal(wrapped, IV_BYTES, wrapped.size - IV_BYTES)
        } catch (e: Exception) {
            throw LinkKeyStoreException("Keystore decryption failed", e)
        }
        if (plain.size != KEY_SIZE_BYTES) {
            plain.fill(0)
            throw LinkKeyStoreException("Wrapped key has the wrong length")
        }
        plain
    }

    private fun wrappingKey(store: KeyStore): SecretKey {
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val specification = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(specification)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_ALIAS = "bydmate_phonelink_k"
        private const val KEY_SIZE_BITS = 256
        private const val KEY_SIZE_BYTES = KEY_SIZE_BITS / 8
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val TAG_BYTES = TAG_BITS / 8

        /** Length of a wrapped 32-byte key: IV bytes, ciphertext bytes and tag bytes. */
        const val WRAPPED_KEY_BYTES = IV_BYTES + KEY_SIZE_BYTES + TAG_BYTES
        private val LOCK = Any()
    }
}
