package com.bydmate.app.ui.debug

import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import java.security.Key
import java.security.KeyFactory
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * Check 6: generates a non-exportable AES-256-GCM key inside the Android Keystore, encrypts and
 * decrypts a probe payload with it, and reports what the platform says about the key.
 *
 * This is the standalone probe behind the plan's `LinkKeyStore` decision (Section 4.3.3): the
 * pairing code generates `K`'s wrapping key the same way, and if the Keystore cannot generate or
 * use it here, pairing must be refused with no fallback storage.
 */
internal object HeadUnitSpikeKeystoreProbe {

    private const val ALIAS = "bydmate_spike_aes_probe"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val PAYLOAD_BYTES = 32

    /** Runs the round trip; never throws, a failure is reported in the outcome text. */
    fun run(): SpikeKeystoreOutcome {
        val started = SystemClock.elapsedRealtime()
        return runCatching { probe() }.fold(
            onSuccess = { outcome ->
                outcome.copy(summary = outcome.summary + " elapsedMs=${SystemClock.elapsedRealtime() - started}")
            },
            onFailure = { error ->
                SpikeKeystoreOutcome(
                    ok = false,
                    summary = "failed: ${error.javaClass.simpleName}: ${error.message} " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - started}",
                )
            },
        )
    }

    private fun probe(): SpikeKeystoreOutcome {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        runCatching { if (keyStore.containsAlias(ALIAS)) keyStore.deleteEntry(ALIAS) }
        val outcome = try {
            runRoundTrip(keyStore)
        } finally {
            // Also covers a mid-probe failure (for example a StrongBox doFinal error), so no probe
            // alias is left behind in the debug Keystore.
            runCatching { keyStore.deleteEntry(ALIAS) }
        }
        val deleted = runCatching { !keyStore.containsAlias(ALIAS) }.getOrDefault(false)
        return outcome.copy(summary = outcome.summary + " deleted=$deleted")
    }

    private fun runRoundTrip(keyStore: KeyStore): SpikeKeystoreOutcome {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        val key = generator.generateKey()
        val payload = ByteArray(PAYLOAD_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(payload)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val decrypted = cipher.doFinal(ciphertext)
        val roundTrip = decrypted.contentEquals(payload)
        val exportable = key.encoded != null
        val keyInfo = describeKey(key)
        val summary = "roundTrip=$roundTrip exportable=$exportable algorithm=${key.algorithm} " +
            "$keyInfo provider=${keyStore.provider.name}"
        return SpikeKeystoreOutcome(ok = roundTrip && !exportable, summary = summary)
    }

    private fun describeKey(key: Key): String {
        val info = runCatching {
            KeyFactory.getInstance(key.algorithm, KEYSTORE).getKeySpec(key, KeyInfo::class.java)
        }.getOrNull() ?: return "keyInfo=unavailable"
        // getSecurityLevel() is API 31+; on API 29 the probe reports it as unavailable and still
        // reports isInsideSecureHardware() where the platform exposes it.
        val securityLevel = runCatching {
            securityLevelName(info.javaClass.getMethod("getSecurityLevel").invoke(info) as? Int)
        }.getOrNull() ?: "unavailable"
        val insideSecureHardware = runCatching {
            info.javaClass.getMethod("isInsideSecureHardware").invoke(info) as? Boolean
        }.getOrNull()
        val blockModes = runCatching { info.blockModes.joinToString(",") }.getOrDefault("?")
        val paddings = runCatching { info.encryptionPaddings.joinToString(",") }.getOrDefault("?")
        val purposes = runCatching { info.purposes }.getOrDefault(-1)
        val keySize = runCatching { info.keySize }.getOrDefault(-1)
        return "keySize=$keySize securityLevel=$securityLevel insideSecureHardware=$insideSecureHardware " +
            "blockModes=$blockModes paddings=$paddings purposes=$purposes"
    }

    private fun securityLevelName(level: Int?): String = when (level) {
        0 -> "software(0)"
        1 -> "trusted_environment(1)"
        2 -> "strongbox(2)"
        else -> "unknown($level)"
    }
}
