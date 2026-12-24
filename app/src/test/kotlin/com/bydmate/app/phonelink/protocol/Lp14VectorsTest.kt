package com.bydmate.app.phonelink.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LP.14 normative test vectors (Appendix C): every vector value is recomputed from the
 * vector inputs through [LinkCrypto] / [P256] and compared byte for byte.
 *
 * Logic verified: commitment, ECDH (both directions), transcript, SAS incl. the >= 2^31 and
 * leading-zero edge vectors, PRK/K/MACs/proofs/session keys, all five secure frames, the
 * plain auth_hello frame, the three padding vectors, all five negative public keys, and the
 * two negative MACs as byte values (their wire outcomes are proven in Lp14CarRoleTest).
 * Bugs documented: none.
 */
class Lp14VectorsTest {

    private fun assertHex(expected: ByteArray, actual: ByteArray, what: String) {
        assertArrayEquals("$what (expected ${LinkHex.encode(expected)}, got ${LinkHex.encode(actual)})", expected, actual)
    }

    @Test
    fun `vector key seeds hash to the vector private scalars`() {
        // LP.14 names d_car/d_phone as the SHA-256 of the seed texts; recomputing them pins
        // the hex transcription of the scalars the rest of the suite relies on.
        assertHex(Lp14Vectors.dCar, Lp14Vectors.sha256OfText("BYDMateLink test vector car key"), "d_car")
        assertHex(Lp14Vectors.dPhone, Lp14Vectors.sha256OfText("BYDMateLink test vector phone key"), "d_phone")
    }

    @Test
    fun `public keys from the vector scalars match pk_car and pk_phone`() {
        assertHex(Lp14Vectors.pkCar, P256.publicKeyFromPrivateScalar(Lp14Vectors.dCar), "pk_car")
        assertHex(Lp14Vectors.pkPhone, P256.publicKeyFromPrivateScalar(Lp14Vectors.dPhone), "pk_phone")
        assertTrue(P256.isValidPublicKey(Lp14Vectors.pkCar))
        assertTrue(P256.isValidPublicKey(Lp14Vectors.pkPhone))
    }

    @Test
    fun `commitment C matches`() {
        assertHex(
            Lp14Vectors.commitmentC,
            LinkCrypto.pairingCommitment(Lp14Vectors.pkPhone, Lp14Vectors.nPhone),
            "C",
        )
    }

    @Test
    fun `ECDH Z matches in both directions`() {
        assertHex(Lp14Vectors.sharedZ, P256KeyPair.fromPrivateScalar(Lp14Vectors.dCar).ecdh(Lp14Vectors.pkPhone), "Z car")
        assertHex(Lp14Vectors.sharedZ, P256KeyPair.fromPrivateScalar(Lp14Vectors.dPhone).ecdh(Lp14Vectors.pkCar), "Z phone")
    }

    @Test
    fun `transcript T, SAS_u32 meets the 2^31 threshold, SAS and displayed form match`() {
        val t = LinkCrypto.pairingTranscript(
            Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.pkCar, Lp14Vectors.pkPhone,
            Lp14Vectors.nCar, Lp14Vectors.nPhone,
        )
        assertHex(Lp14Vectors.transcriptT, t, "T")
        assertEquals(Lp14Vectors.SAS_U32, LinkCrypto.sasU32(t))
        assertTrue("main vector SAS_u32 must be >= 2^31", LinkCrypto.sasU32(t) >= 1L shl 31)
        assertEquals(Lp14Vectors.SAS, LinkCrypto.sas(t))
        assertEquals(Lp14Vectors.SAS_DISPLAYED, LinkCrypto.formatSas(LinkCrypto.sas(t)))
    }

    @Test
    fun `PRK, K, M_car and M_phone match`() {
        val prk = LinkCrypto.pairingPrk(Lp14Vectors.nCar, Lp14Vectors.nPhone, Lp14Vectors.sharedZ)
        assertHex(Lp14Vectors.prk, prk, "PRK")
        val k = LinkCrypto.pairingKey(prk, Lp14Vectors.transcriptT)
        assertHex(Lp14Vectors.pairingKeyK, k, "K")
        assertHex(Lp14Vectors.mCar, LinkCrypto.confirmMac(k, ConfirmRole.CAR, Lp14Vectors.transcriptT), "M_car")
        assertHex(Lp14Vectors.mPhone, LinkCrypto.confirmMac(k, ConfirmRole.PHONE, Lp14Vectors.transcriptT), "M_phone")
    }

    @Test
    fun `handshake proofs P and Q and session keys k_cp and k_pc match`() {
        val k = Lp14Vectors.pairingKeyK
        assertHex(
            Lp14Vectors.proofP,
            LinkCrypto.authPhoneProof(k, Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a, Lp14Vectors.b),
            "P",
        )
        assertHex(
            Lp14Vectors.proofQ,
            LinkCrypto.authCarProof(k, Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a, Lp14Vectors.b),
            "Q",
        )
        assertHex(
            Lp14Vectors.kCp,
            LinkCrypto.sessionKeyCarToPhone(k, Lp14Vectors.a, Lp14Vectors.b),
            "k_cp",
        )
        assertHex(
            Lp14Vectors.kPc,
            LinkCrypto.sessionKeyPhoneToCar(k, Lp14Vectors.a, Lp14Vectors.b),
            "k_pc",
        )
    }

    @Test
    fun `every vector frame carries its u32be length prefix`() {
        val frames = listOf(
            Lp14Vectors.frame1, Lp14Vectors.frame2, Lp14Vectors.frame3,
            Lp14Vectors.frame4, Lp14Vectors.frame5, Lp14Vectors.authHelloPlainFrame,
        )
        frames.forEach { frame ->
            val declared = ((frame[0].toInt() and 0xFF) shl 24) or ((frame[1].toInt() and 0xFF) shl 16) or
                ((frame[2].toInt() and 0xFF) shl 8) or (frame[3].toInt() and 0xFF)
            assertEquals(frame.size - 4, declared)
        }
    }

    @Test
    fun `nonces nonce_1 to nonce_5 match`() {
        assertHex(Lp14Vectors.nonce1, LinkCrypto.secureNonce(1, 0), "nonce_1")
        assertHex(Lp14Vectors.nonce2, LinkCrypto.secureNonce(2, 0), "nonce_2")
        assertHex(Lp14Vectors.nonce3, LinkCrypto.secureNonce(1, 1), "nonce_3")
        assertHex(Lp14Vectors.nonce4, LinkCrypto.secureNonce(2, 1), "nonce_4")
        assertHex(Lp14Vectors.nonce5, LinkCrypto.secureNonce(2, 2), "nonce_5")
    }

    private fun framedSecure(key: ByteArray, nonce: ByteArray, json: String): ByteArray =
        Lp14Vectors.framed(LinkCrypto.encrypt(key, nonce, Lp14Vectors.messagePlaintext(json)))

    @Test
    fun `frame_1 hello request matches`() {
        assertHex(Lp14Vectors.frame1, framedSecure(Lp14Vectors.kCp, Lp14Vectors.nonce1, Lp14Vectors.PLAINTEXT_1), "frame_1")
    }

    @Test
    fun `frame_2 hello response matches`() {
        assertHex(Lp14Vectors.frame2, framedSecure(Lp14Vectors.kPc, Lp14Vectors.nonce2, Lp14Vectors.PLAINTEXT_2), "frame_2")
    }

    @Test
    fun `frame_3 ping request matches`() {
        assertHex(Lp14Vectors.frame3, framedSecure(Lp14Vectors.kCp, Lp14Vectors.nonce3, Lp14Vectors.PLAINTEXT_3), "frame_3")
    }

    @Test
    fun `frame_4 ping response matches`() {
        assertHex(Lp14Vectors.frame4, framedSecure(Lp14Vectors.kPc, Lp14Vectors.nonce4, Lp14Vectors.PLAINTEXT_4), "frame_4")
    }

    @Test
    fun `frame_5 messages_posted push matches including non-ASCII plaintext`() {
        val plain = Lp14Vectors.messagePlaintext(Lp14Vectors.plaintext5Json)
        assertHex(Lp14Vectors.plaintext5Hex, plain, "plaintext_5")
        // The emoji, en dash and accented letters are multi-byte in UTF-8; a writer that
        // escaped or mangled them would change both this hex and the frame below.
        assertHex(Lp14Vectors.frame5, Lp14Vectors.framed(LinkCrypto.encrypt(Lp14Vectors.kPc, Lp14Vectors.nonce5, plain)), "frame_5")
    }

    @Test
    fun `decrypting the vector frames yields the vector plaintexts`() {
        // Reverse direction: a peer's frames must be accepted by the car.
        val p1 = LinkCrypto.decrypt(Lp14Vectors.kCp, Lp14Vectors.nonce1, Lp14Vectors.secureBodyOf(Lp14Vectors.frame1))
        assertHex(Lp14Vectors.messagePlaintext(Lp14Vectors.PLAINTEXT_1), p1!!, "frame_1 plaintext")
        val p5 = LinkCrypto.decrypt(Lp14Vectors.kPc, Lp14Vectors.nonce5, Lp14Vectors.secureBodyOf(Lp14Vectors.frame5))
        assertHex(Lp14Vectors.plaintext5Hex, p5!!, "frame_5 plaintext")
    }

    @Test
    fun `auth_hello plain frame matches`() {
        // Derived from the vector inputs alone (car_id + nonce a), framed as a plain
        // frame (LP.3 writer, secure = false); production CarHandshake emitting the same
        // bytes is proven in Lp14CarRoleTest.
        val expectedBody = StrictJson.writeBytes(
            jsonObject {
                put(ContractNames.F_T, ContractNames.T_AUTH_HELLO)
                put(ContractNames.F_PROTO, ContractNames.PROTO_MAJOR)
                put(ContractNames.F_CAR_ID, Base64Url.encode(Lp14Vectors.carId))
                put(ContractNames.F_NONCE, Base64Url.encode(Lp14Vectors.a))
            },
        )
        assertHex(Lp14Vectors.authHelloPlainFrame, Lp14Vectors.framed(expectedBody, secure = false), "auth_hello_plain_frame")
        assertEquals(
            StrictJson.writeBytes(StrictJson.parseObject(expectedBody)).decodeToString(),
            Lp14Vectors.secureBodyOf(Lp14Vectors.authHelloPlainFrame).decodeToString(),
        )
    }

    @Test
    fun `SAS edge vector k=7 - nonce, C_k, T_k, SAS_u32_k and displayed SAS match`() {
        // k is the smallest index whose SAS is below 100000, so the displayed form starts
        // with a zero group; a formatter that dropped the leading zero would fail here.
        val nPhoneK = Lp14Vectors.sha256OfText("BYDMateLink test vector sas nonce 7")
        assertHex(Lp14Vectors.nPhoneK, nPhoneK, "n_phone_k")
        assertHex(
            Lp14Vectors.commitmentCK,
            LinkCrypto.pairingCommitment(Lp14Vectors.pkPhone, nPhoneK),
            "C_k",
        )
        val tK = LinkCrypto.pairingTranscript(
            Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.pkCar, Lp14Vectors.pkPhone,
            Lp14Vectors.nCar, nPhoneK,
        )
        assertHex(Lp14Vectors.transcriptTK, tK, "T_k")
        assertEquals(Lp14Vectors.SAS_U32_K, LinkCrypto.sasU32(tK))
        assertEquals(Lp14Vectors.SAS_K, LinkCrypto.sas(tK))
        assertEquals(Lp14Vectors.SAS_DISPLAYED_K, LinkCrypto.formatSas(LinkCrypto.sas(tK)))
    }

    @Test
    fun `padding vector a i=85 - pk_i leading coordinate and Z_i leading zero are padded to 32 bytes`() {
        val dI = Lp14Vectors.sha256OfText("BYDMateLink test vector padding key 85")
        assertHex(Lp14Vectors.paddingD85, dI, "d_85")
        val pkI = P256.publicKeyFromPrivateScalar(dI)
        assertHex(Lp14Vectors.paddingPk85, pkI, "pk_85")
        val z = P256.ecdhX(Lp14Vectors.dCar, pkI)
        assertEquals(0, z[0].toInt())
        assertHex(Lp14Vectors.paddingZ85, z, "Z_85")
    }

    @Test
    fun `padding vector b j=6 - Y coordinate starting with 0x00 keeps its leading zero`() {
        val dJ = Lp14Vectors.sha256OfText("BYDMateLink test vector padding key 6")
        assertHex(Lp14Vectors.paddingDj6, dJ, "d_6")
        val pkJ = P256.publicKeyFromPrivateScalar(dJ)
        assertEquals(0, pkJ[33].toInt())
        assertHex(Lp14Vectors.paddingPkj6, pkJ, "pk_6")
    }

    @Test
    fun `padding vector c j=287 - X coordinate starting with 0x00 keeps its leading zero`() {
        val dJ = Lp14Vectors.sha256OfText("BYDMateLink test vector padding key 287")
        assertHex(Lp14Vectors.paddingDj287, dJ, "d_287")
        val pkJ = P256.publicKeyFromPrivateScalar(dJ)
        assertEquals(0, pkJ[1].toInt())
        assertHex(Lp14Vectors.paddingPkj287, pkJ, "pk_287")
    }

    @Test
    fun `negative public keys a to e are all rejected`() {
        val names = listOf("compressed", "no-prefix", "x-equals-p", "last-byte-flipped", "all-zero")
        Lp14Vectors.negativeKeys.forEachIndexed { index, key ->
            assertFalse("negative key (${names[index]}) must be invalid", P256.isValidPublicKey(key))
            val thrown = runCatching { P256.ecdhX(Lp14Vectors.dCar, key) }.exceptionOrNull()
            assertTrue(
                "ECDH with negative key (${names[index]}) must throw IllegalArgumentException, got $thrown",
                thrown is IllegalArgumentException,
            )
        }
    }

    @Test
    fun `negative MACs differ from P and M_car only in the first byte`() {
        // Pins the transcription of P_bad / M_car_bad; the wire outcomes (bad_proof,
        // bad_confirm) are proven against the state machines in Lp14CarRoleTest.
        val p = Lp14Vectors.proofP.clone()
        p[0] = (p[0].toInt() xor 0x01).toByte()
        assertHex(Lp14Vectors.pBad, p, "P_bad")
        val m = Lp14Vectors.mCar.clone()
        m[0] = (m[0].toInt() xor 0x01).toByte()
        assertHex(Lp14Vectors.mCarBad, m, "M_car_bad")
    }

    @Test
    fun `vector status encodes to plaintext_2 body and round trips`() {
        val encoded = SessionCodecs.encodeStatusResponse(Lp14Vectors.vectorStatus())
        val expectedBody = Lp14Vectors.PLAINTEXT_2.removePrefix("{\"kind\":\"response\",\"id\":1,\"body\":").dropLast(1)
        assertEquals(expectedBody, StrictJson.write(encoded))
        assertEquals(Lp14Vectors.vectorStatus(), SessionCodecs.decodeStatusResponse(encoded))
    }
}
