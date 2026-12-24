package com.bydmate.app.phonelink.protocol

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Which side's confirmation MAC is derived (LP.4 `M_car` = 0x01, `M_phone` = 0x02). */
enum class ConfirmRole(val roleByte: Byte) {
    CAR(0x01),
    PHONE(0x02),
}

/**
 * The cryptographic derivations and primitives of LP.4, LP.5 and LP.3, on platform crypto only.
 *
 * Every derivation follows the contract's exact byte inputs: text labels are their UTF-8 bytes
 * with no length prefix and no terminator; `‖` is concatenation; HKDF-Expand appears only in its
 * single-block form `HMAC(PRK, info ‖ 0x01)` for 32-byte outputs. Comparisons of commitments and
 * MACs go through [constantTimeEquals].
 */
@Suppress("TooManyFunctions") // the complete LP.4/LP.5 derivation list, one function per contract value
object LinkCrypto {
    private val secureRandom = SecureRandom()

    /** [count] bytes from the platform cryptographically secure random generator. */
    fun randomBytes(count: Int): ByteArray {
        val bytes = ByteArray(count)
        secureRandom.nextBytes(bytes)
        return bytes
    }

    /** SHA-256 over the concatenation of [parts]. */
    fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) digest.update(part)
        return digest.digest()
    }

    /** HMAC-SHA256 with [key] over the concatenation of [parts]. */
    fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        for (part in parts) mac.update(part)
        return mac.doFinal()
    }

    /** Byte equality whose running time does not depend on where the first difference is. */
    fun constantTimeEquals(first: ByteArray, second: ByteArray): Boolean {
        var difference = first.size xor second.size
        val length = maxOf(first.size, second.size)
        for (index in 0 until length) {
            val a = if (index < first.size) first[index].toInt() else 0
            val b = if (index < second.size) second[index].toInt() else 0
            difference = difference or (a xor b)
        }
        return difference == 0
    }

    /**
     * Overwrites [arrays] with zero bytes (best effort: the JVM may hold copies elsewhere). Use
     * for scratch secrets such as `Z`, `PRK` and nonces after they have been consumed.
     */
    fun wipe(vararg arrays: ByteArray) {
        for (array in arrays) Arrays.fill(array, 0.toByte())
    }

    /** Concatenates [parts] into one array. */
    fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var offset = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, offset, part.size)
            offset += part.size
        }
        return out
    }

    /** LP.4 commitment `C = SHA256("BYDMateLink v1 commit" ‖ pk_phone ‖ n_phone)`. */
    fun pairingCommitment(phonePublicKey: ByteArray, phoneNonce: ByteArray): ByteArray =
        sha256(utf8(ContractNames.LABEL_COMMIT), phonePublicKey, phoneNonce)

    /**
     * LP.4 transcript `T = SHA256("BYDMateLink v1 transcript" ‖ car_id ‖ phone_id ‖ pk_car ‖
     * pk_phone ‖ n_car ‖ n_phone)`.
     */
    @Suppress("LongParameterList") // the six raw transcript inputs of the LP.4 formula
    fun pairingTranscript(
        carId: ByteArray,
        phoneId: ByteArray,
        carPublicKey: ByteArray,
        phonePublicKey: ByteArray,
        carNonce: ByteArray,
        phoneNonce: ByteArray,
    ): ByteArray = sha256(
        utf8(ContractNames.LABEL_TRANSCRIPT),
        carId,
        phoneId,
        carPublicKey,
        phonePublicKey,
        carNonce,
        phoneNonce,
    )

    /**
     * The unsigned big-endian 32-bit value the SAS is taken from: the first four bytes of
     * `SHA256("BYDMateLink v1 sas" ‖ T)`, returned as 0–4,294,967,295.
     */
    fun sasU32(transcript: ByteArray): Long {
        val digest = sha256(utf8(ContractNames.LABEL_SAS), transcript)
        return ((digest[0].toLong() and 0xFF) shl 24) or
            ((digest[1].toLong() and 0xFF) shl 16) or
            ((digest[2].toLong() and 0xFF) shl 8) or
            (digest[3].toLong() and 0xFF)
    }

    /** LP.4 SAS: `SAS_u32 mod 1,000,000`, in 0..999999. */
    fun sas(transcript: ByteArray): Int = (sasU32(transcript) % Limits.SAS_MODULUS).toInt()

    /** Six digits with leading zeros in two groups of three, for example `793 548`. */
    fun formatSas(sas: Int): String {
        require(sas in 0 until Limits.SAS_MODULUS) { "SAS out of range" }
        val high = sas / Limits.SAS_GROUP_SIZE
        val low = sas % Limits.SAS_GROUP_SIZE
        return String.format(Locale.ROOT, "%03d %03d", high, low)
    }

    /** LP.4 `PRK = HMAC(n_car ‖ n_phone, Z)` (HKDF-Extract with the nonces as salt). */
    fun pairingPrk(carNonce: ByteArray, phoneNonce: ByteArray, sharedSecret: ByteArray): ByteArray {
        val salt = concat(carNonce, phoneNonce)
        val prk = hmacSha256(salt, sharedSecret)
        wipe(salt)
        return prk
    }

    /** Single-block HKDF-Expand: `HMAC(prk, info ‖ 0x01)`. */
    fun hkdfExpand32(prk: ByteArray, info: ByteArray): ByteArray = hmacSha256(prk, info, byteArrayOf(0x01))

    /** LP.4 `K = HMAC(PRK, "BYDMateLink v1 pairing key" ‖ T ‖ 0x01)`. */
    fun pairingKey(prk: ByteArray, transcript: ByteArray): ByteArray {
        val info = concat(utf8(ContractNames.LABEL_PAIRING_KEY), transcript)
        val key = hkdfExpand32(prk, info)
        wipe(info)
        return key
    }

    /** LP.4 `M_car` or `M_phone`: `HMAC(K, "BYDMateLink v1 confirm" ‖ role ‖ T)`. */
    fun confirmMac(pairingKey: ByteArray, role: ConfirmRole, transcript: ByteArray): ByteArray =
        hmacSha256(pairingKey, utf8(ContractNames.LABEL_CONFIRM), byteArrayOf(role.roleByte), transcript)

    /** LP.5 phone proof `P = HMAC(K, "BYDMateLink v1 auth phone" ‖ car_id ‖ phone_id ‖ a ‖ b)`. */
    fun authPhoneProof(
        pairingKey: ByteArray,
        carId: ByteArray,
        phoneId: ByteArray,
        carNonce: ByteArray,
        phoneNonce: ByteArray,
    ): ByteArray = hmacSha256(
        pairingKey,
        utf8(ContractNames.LABEL_AUTH_PHONE),
        carId,
        phoneId,
        carNonce,
        phoneNonce,
    )

    /** LP.5 car proof `Q = HMAC(K, "BYDMateLink v1 auth car" ‖ car_id ‖ phone_id ‖ a ‖ b)`. */
    fun authCarProof(
        pairingKey: ByteArray,
        carId: ByteArray,
        phoneId: ByteArray,
        carNonce: ByteArray,
        phoneNonce: ByteArray,
    ): ByteArray = hmacSha256(
        pairingKey,
        utf8(ContractNames.LABEL_AUTH_CAR),
        carId,
        phoneId,
        carNonce,
        phoneNonce,
    )

    /** LP.5 `k_cp = HMAC(K, "BYDMateLink v1 key c2p" ‖ a ‖ b ‖ 0x01)` (car → phone). */
    fun sessionKeyCarToPhone(pairingKey: ByteArray, carNonce: ByteArray, phoneNonce: ByteArray): ByteArray {
        val info = concat(utf8(ContractNames.LABEL_KEY_C2P), carNonce, phoneNonce)
        val key = hkdfExpand32(pairingKey, info)
        wipe(info)
        return key
    }

    /** LP.5 `k_pc = HMAC(K, "BYDMateLink v1 key p2c" ‖ a ‖ b ‖ 0x01)` (phone → car). */
    fun sessionKeyPhoneToCar(pairingKey: ByteArray, carNonce: ByteArray, phoneNonce: ByteArray): ByteArray {
        val info = concat(utf8(ContractNames.LABEL_KEY_P2C), carNonce, phoneNonce)
        val key = hkdfExpand32(pairingKey, info)
        wipe(info)
        return key
    }

    /**
     * The 12-byte GCM nonce `u32be dir ‖ u64be seq` (LP.3).
     *
     * @throws IllegalArgumentException when [direction] is not 1 or 2 or [seq] is negative.
     */
    fun secureNonce(direction: Int, seq: Long): ByteArray {
        require(direction == Limits.DIRECTION_CAR_TO_PHONE || direction == Limits.DIRECTION_PHONE_TO_CAR) {
            "direction must be 1 or 2"
        }
        require(seq >= 0) { "sequence number must not be negative" }
        val nonce = ByteArray(Limits.NONCE_BYTES)
        nonce[0] = (direction ushr 24).toByte()
        nonce[1] = (direction ushr 16).toByte()
        nonce[2] = (direction ushr 8).toByte()
        nonce[3] = direction.toByte()
        for (index in 0 until 8) {
            nonce[4 + index] = (seq ushr (56 - 8 * index)).toByte()
        }
        return nonce
    }

    /** AES-256-GCM with no additional authenticated data; returns `ciphertext ‖ tag`. */
    fun encrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == Limits.PAIRING_KEY_BYTES) { "AES-256-GCM needs a 32-byte key" }
        require(nonce.size == Limits.NONCE_BYTES) { "GCM nonce must be 12 bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        return cipher.doFinal(plaintext)
    }

    /**
     * Decrypts `ciphertext ‖ tag` with AES-256-GCM and no additional authenticated data; returns
     * null when the tag does not verify.
     */
    fun decrypt(key: ByteArray, nonce: ByteArray, ciphertextAndTag: ByteArray): ByteArray? {
        require(key.size == Limits.PAIRING_KEY_BYTES) { "AES-256-GCM needs a 32-byte key" }
        require(nonce.size == Limits.NONCE_BYTES) { "GCM nonce must be 12 bytes" }
        if (ciphertextAndTag.size < Limits.GCM_TAG_BYTES) return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.doFinal(ciphertextAndTag)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun utf8(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)
}
