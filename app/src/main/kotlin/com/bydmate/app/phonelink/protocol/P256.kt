package com.bydmate.app.phonelink.protocol

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import javax.crypto.KeyAgreement

/**
 * NIST P-256 key handling for pairing and the handshake (LP.4, LP.5).
 *
 * Generation and ECDH use the platform JCE providers (`KeyPairGenerator` EC, `KeyAgreement`
 * ECDH). The JDK returns public keys in X.509 form, not the 65-byte SEC1 uncompressed form the
 * contract carries, and accepts some invalid points, so this object builds the SEC1 form itself
 * and checks every LP.4 rule before a peer key is used: 65 bytes, prefix `0x04`, both
 * coordinates below the field prime, and the point on the curve.
 *
 * The JCE has no public-from-private derivation, so [publicKeyFromPrivateScalar] (used by
 * [P256KeyPair.fromPrivateScalar] for the LP.14 vectors and tests) multiplies the fixed generator
 * with a blinded scalar: `(d + r·n)·G = d·G` for a random 64-bit `r`. The generator is public
 * and not attacker-controlled, and the scalar is not the peer-supplied ECDH scalar.
 */
@Suppress("TooManyFunctions") // the curve constants, validation and platform crypto glue together
object P256 {
    private val P = BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16)
    private val A = P.subtract(BigInteger.valueOf(3))
    private val B = BigInteger("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16)
    private val N = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)
    private val GX = BigInteger("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296", 16)
    private val GY = BigInteger("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5", 16)
    private val THREE = BigInteger.valueOf(3)
    private val BLINDING = SecureRandom()

    private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger)

    private val INFINITY = Point(BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
    private val GENERATOR = Point(GX, GY, BigInteger.ONE)

    private val PARAMS: ECParameterSpec = try {
        AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
    } catch (e: GeneralSecurityException) {
        throw IllegalStateException("P-256 parameters are not available", e)
    }

    /** Whether [encoded] is a valid SEC1 uncompressed P-256 public key (LP.4). */
    fun isValidPublicKey(encoded: ByteArray): Boolean {
        if (encoded.size != Limits.PUBLIC_KEY_BYTES) return false
        if (encoded[0].toInt() and 0xFF != Limits.P256_UNCOMPRESSED_PREFIX) return false
        val x = BigInteger(1, encoded.copyOfRange(1, 33))
        val y = BigInteger(1, encoded.copyOfRange(33, 65))
        if (x >= P || y >= P) return false
        val left = y.multiply(y).mod(P)
        val right = x.modPow(THREE, P).add(A.multiply(x)).add(B).mod(P)
        return left == right
    }

    /** Whether [scalar] is a valid P-256 private scalar: 1 ≤ d < n. */
    fun isValidPrivateScalar(scalar: ByteArray): Boolean {
        if (scalar.size != Limits.P256_FIELD_BYTES) return false
        val d = BigInteger(1, scalar)
        return d.signum() > 0 && d < N
    }

    /**
     * The 65-byte SEC1 uncompressed public key `0x04 ‖ X ‖ Y` of private scalar [scalar],
     * using scalar blinding on the fixed generator (see the class KDoc).
     *
     * @throws IllegalArgumentException when [scalar] is not 32 bytes in `[1, n − 1]`.
     */
    fun publicKeyFromPrivateScalar(scalar: ByteArray): ByteArray {
        val d = requirePrivateScalar(scalar)
        val blind = BigInteger(64, BLINDING)
        val point = toAffine(multiplyPoint(GENERATOR, d.add(blind.multiply(N)))) ?: error("private scalar produced infinity")
        return encodePoint(point.first, point.second)
    }

    /**
     * ECDH of [privateScalar] with [peerPublicKey] through the platform `KeyAgreement` (ECDH):
     * the X coordinate of the shared point as exactly 32 big-endian bytes, padded with leading
     * zeros (LP.4 `Z`). The peer key is validated by [isValidPublicKey] before use.
     *
     * @throws IllegalArgumentException when the scalar or the peer key is invalid.
     */
    fun ecdhX(privateScalar: ByteArray, peerPublicKey: ByteArray): ByteArray {
        val d = requirePrivateScalar(privateScalar)
        require(isValidPublicKey(peerPublicKey)) { "invalid P-256 public key" }
        val x = BigInteger(1, peerPublicKey.copyOfRange(1, 33))
        val y = BigInteger(1, peerPublicKey.copyOfRange(33, 65))
        val shared = try {
            val factory = KeyFactory.getInstance("EC")
            val own = factory.generatePrivate(ECPrivateKeySpec(d, PARAMS))
            val peer = factory.generatePublic(ECPublicKeySpec(ECPoint(x, y), PARAMS))
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(own)
            agreement.doPhase(peer, true)
            agreement.generateSecret()
        } catch (e: GeneralSecurityException) {
            throw IllegalArgumentException("ECDH failed for the supplied key", e)
        }
        // SunEC returns the X coordinate big-endian; normalise to the contract's padded 32 bytes.
        val result = toFixed32(BigInteger(1, shared))
        LinkCrypto.wipe(shared)
        return result
    }

    private fun requirePrivateScalar(scalar: ByteArray): BigInteger {
        require(scalar.size == Limits.P256_FIELD_BYTES) { "private scalar must be 32 bytes" }
        val d = BigInteger(1, scalar)
        require(d.signum() > 0 && d < N) { "private scalar out of range" }
        return d
    }

    /** Jacobian point doubling for a = −3 (EFD dbl-2001-b). */
    private fun doublePoint(point: Point): Point {
        if (point.z.signum() == 0 || point.y.signum() == 0) return INFINITY
        val z2 = point.z.multiply(point.z).mod(P)
        val y2 = point.y.multiply(point.y).mod(P)
        // S = 4·X·Y²
        val s = point.x.multiply(y2).shiftLeft(2).mod(P)
        // M = 3·(X − Z²)·(X + Z²) = 3X² − 3Z⁴
        val m = point.x.subtract(z2).multiply(point.x.add(z2)).multiply(THREE).mod(P)
        val x3 = m.multiply(m).subtract(s.shiftLeft(1)).mod(P)
        val y4 = y2.multiply(y2).mod(P)
        val y3 = m.multiply(s.subtract(x3)).subtract(y4.shiftLeft(3)).mod(P)
        val z3 = point.y.multiply(point.z).shiftLeft(1).mod(P)
        return Point(x3, y3, z3)
    }

    /** Jacobian point addition (EFD add-2007-bl). */
    private fun addPoints(first: Point, second: Point): Point {
        if (first.z.signum() == 0) return second
        if (second.z.signum() == 0) return first
        val z1z1 = first.z.multiply(first.z).mod(P)
        val z2z2 = second.z.multiply(second.z).mod(P)
        val u1 = first.x.multiply(z2z2).mod(P)
        val u2 = second.x.multiply(z1z1).mod(P)
        val s1 = first.y.multiply(second.z).multiply(z2z2).mod(P)
        val s2 = second.y.multiply(first.z).multiply(z1z1).mod(P)
        if (u1 == u2) return if (s1 == s2) doublePoint(first) else INFINITY
        val h = u2.subtract(u1).mod(P)
        val r = s2.subtract(s1).mod(P)
        val h2 = h.multiply(h).mod(P)
        val h3 = h2.multiply(h).mod(P)
        val u1h2 = u1.multiply(h2).mod(P)
        val x3 = r.multiply(r).subtract(h3).subtract(u1h2.shiftLeft(1)).mod(P)
        val y3 = r.multiply(u1h2.subtract(x3)).subtract(s1.multiply(h3)).mod(P)
        val z3 = h.multiply(first.z).multiply(second.z).mod(P)
        return Point(x3, y3, z3)
    }

    /** Double-and-add scalar multiplication of [point] by [scalar] ≥ 0. */
    private fun multiplyPoint(point: Point, scalar: BigInteger): Point {
        var result = INFINITY
        var addend = point
        var bits = scalar
        while (bits.signum() > 0) {
            if (bits.testBit(0)) result = addPoints(result, addend)
            addend = doublePoint(addend)
            bits = bits.shiftRight(1)
        }
        return result
    }

    /** Converts a Jacobian point to affine (x, y), or null for infinity. */
    private fun toAffine(point: Point): Pair<BigInteger, BigInteger>? {
        if (point.z.signum() == 0) return null
        val zInv = point.z.modInverse(P)
        val zInv2 = zInv.multiply(zInv).mod(P)
        val zInv3 = zInv2.multiply(zInv).mod(P)
        return point.x.multiply(zInv2).mod(P) to point.y.multiply(zInv3).mod(P)
    }

    private fun encodePoint(x: BigInteger, y: BigInteger): ByteArray {
        val out = ByteArray(Limits.PUBLIC_KEY_BYTES)
        out[0] = Limits.P256_UNCOMPRESSED_PREFIX.toByte()
        System.arraycopy(toFixed32(x), 0, out, 1, Limits.P256_FIELD_BYTES)
        System.arraycopy(toFixed32(y), 0, out, 33, Limits.P256_FIELD_BYTES)
        return out
    }

    private fun toFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(Limits.P256_FIELD_BYTES)
        if (raw.size == Limits.P256_FIELD_BYTES) {
            System.arraycopy(raw, 0, out, 0, raw.size)
            return out
        }
        if (raw.size == Limits.P256_FIELD_BYTES + 1 && raw[0] == 0.toByte()) {
            System.arraycopy(raw, 1, out, 0, Limits.P256_FIELD_BYTES)
            return out
        }
        require(raw.size <= Limits.P256_FIELD_BYTES) { "value does not fit in 32 bytes" }
        System.arraycopy(raw, 0, out, Limits.P256_FIELD_BYTES - raw.size, raw.size)
        return out
    }

    /** Generates a fresh P-256 key pair through the platform `KeyPairGenerator`. */
    internal fun generateKeyPair(random: SecureRandom): P256KeyPair {
        val pair = try {
            KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"), random)
            }.generateKeyPair()
        } catch (e: GeneralSecurityException) {
            error("P-256 key generation is not available: ${e.message}")
        }
        val publicKey = pair.public as? ECPublicKey ?: error("P-256 provider returned an unexpected public key")
        val privateKey = pair.private as? ECPrivateKey ?: error("P-256 provider returned an unexpected private key")
        val encoded = encodePoint(publicKey.w.affineX, publicKey.w.affineY)
        return P256KeyPair(toFixed32(privateKey.s), encoded)
    }
}

/**
 * A P-256 key pair: the 32-byte private scalar and its 65-byte SEC1 uncompressed public key.
 *
 * The public key is exposed only as a copy so a caller cannot mutate the transcript/MAC input.
 * Equality and [toString] never expose the private scalar: [toString] is redacted, equality
 * compares public keys, and [clear] wipes the private scalar best-effort (the JVM may hold
 * copies).
 */
class P256KeyPair internal constructor(
    private val privateScalar: ByteArray,
    publicKey: ByteArray,
) {
    private val publicKey: ByteArray = publicKey.copyOf()

    /** A copy of the 32-byte private scalar. */
    fun privateScalar(): ByteArray = privateScalar.copyOf()

    /** A copy of the 65-byte SEC1 uncompressed public key `0x04 ‖ X ‖ Y`. */
    fun publicKeyCopy(): ByteArray = publicKey.copyOf()

    /**
     * Overwrites the private scalar with zeros. The key pair cannot compute ECDH afterwards.
     */
    fun clear() {
        LinkCrypto.wipe(privateScalar)
    }

    /**
     * ECDH with [peerPublicKey]: the 32-byte padded X coordinate of the shared point.
     *
     * @throws IllegalArgumentException when the peer key is not a valid P-256 point.
     */
    fun ecdh(peerPublicKey: ByteArray): ByteArray = P256.ecdhX(privateScalar, peerPublicKey)

    override fun equals(other: Any?): Boolean = other is P256KeyPair && publicKey.contentEquals(other.publicKey)

    override fun hashCode(): Int = publicKey.contentHashCode()

    override fun toString(): String = "P256KeyPair(redacted)"

    companion object {
        /** A fresh key pair from a cryptographically secure random generator. */
        fun generate(random: SecureRandom = SecureRandom()): P256KeyPair = P256.generateKeyPair(random)

        /**
         * The key pair of a given 32-byte private scalar, for the LP.14 vectors and tests.
         *
         * @throws IllegalArgumentException when [scalar] is not 32 bytes in `[1, n − 1]`.
         */
        fun fromPrivateScalar(scalar: ByteArray): P256KeyPair {
            require(P256.isValidPrivateScalar(scalar)) { "private scalar out of range" }
            return P256KeyPair(scalar.copyOf(), P256.publicKeyFromPrivateScalar(scalar))
        }
    }
}
