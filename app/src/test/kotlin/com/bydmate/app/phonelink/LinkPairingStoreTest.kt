package com.bydmate.app.phonelink

import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.phonelink.protocol.Base64Url
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real [LinkPairingStore] `carId()` persistence (LP.4, plan 4.3.2): a corrupt stored
 * `KEY_CAR_ID` (bad base64url, empty, or a valid encoding of the wrong length) must be
 * replaced by a fresh valid 16-byte id that is persisted and then stable across calls
 * and across unpairing ([LinkPairingStore.deletePairing] keeps the car id).
 *
 * Logic verified: corrupt/wrong-length/empty regeneration (one angle per stored shape),
 * valid stored id kept verbatim, stability across calls, survival across deletePairing,
 * and malformed wrapped-key load returning null. Bugs documented: none.
 */
class LinkPairingStoreTest {

    private fun keyStore(): LinkKeyStore {
        val store = mockk<LinkKeyStore>(relaxed = true)
        every { store.wrap(any()) } answers { ByteArray(LinkKeyStore.WRAPPED_KEY_BYTES) { 0x2A } }
        every { store.unwrap(any()) } answers { Lp14Vectors.pairingKeyK }
        return store
    }

    private fun storeWithCarIdSeed(seed: String?): Pair<LinkPairingStore, FakeSharedPreferences> {
        val prefs = FakeSharedPreferences()
        if (seed != null) prefs.seed(LinkPairingStore.KEY_CAR_ID, seed)
        return LinkPairingStore(prefs, keyStore()) to prefs
    }

    @Test
    fun `corrupt base64 car id is regenerated as a persisted valid 16 byte id`() {
        val (store, prefs) = storeWithCarIdSeed("!!!not-base64!!!")
        val generated = store.carId()
        assertEquals(Limits.ID_BYTES, generated.size)
        val persisted = prefs.getString(LinkPairingStore.KEY_CAR_ID, null)
        assertNotNull(persisted)
        assertArrayEquals(generated, Base64Url.decodeExact(persisted!!, Limits.ID_BYTES))
        // Stable across calls: the regenerated id is reused, not regenerated again.
        assertArrayEquals(generated, store.carId())
    }

    @Test
    fun `wrong length and empty car ids are regenerated`() {
        for (seed in listOf("", Base64Url.encode(ByteArray(3)), Base64Url.encode(ByteArray(32)))) {
            val (store, prefs) = storeWithCarIdSeed(seed)
            val generated = store.carId()
            assertEquals("seed '$seed' must regenerate a 16 byte id", Limits.ID_BYTES, generated.size)
            assertArrayEquals(generated, store.carId())
            assertNotNull(Base64Url.decodeExact(prefs.getString(LinkPairingStore.KEY_CAR_ID, null)!!, Limits.ID_BYTES))
        }
    }

    @Test
    fun `a valid stored car id is kept verbatim`() {
        val (store, _) = storeWithCarIdSeed(Base64Url.encode(Lp14Vectors.carId))
        assertArrayEquals(Lp14Vectors.carId, store.carId())
        assertArrayEquals(Lp14Vectors.carId, store.carId())
    }

    @Test
    fun `car id survives deletePairing while the pairing record is gone`() {
        val (store, prefs) = storeWithCarIdSeed("corrupt!!")
        val carId = store.carId()
        assertTrue(
            store.storePairing(
                pairingKey = Lp14Vectors.pairingKeyK,
                phoneId = Lp14Vectors.phoneId,
                phoneName = "Test Phone",
                deviceAddress = "AA:BB",
            ),
        )
        assertTrue(store.isPaired())
        store.deletePairing()
        assertFalse(store.isPaired())
        assertNull(prefs.getString(LinkPairingStore.KEY_PAIRING_KEY, null))
        assertArrayEquals(carId, store.carId())
    }

    @Test
    fun `D3 lastPhoneId survives unpairing and already names the new phone when listeners run`() {
        val store = LinkPairingStore(FakeSharedPreferences(), keyStore())
        val firstPhone = Lp14Vectors.phoneId
        val secondPhone = firstPhone.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        assertNull("never paired", store.lastPhoneId())

        store.storePairing(Lp14Vectors.pairingKeyK, firstPhone, "Phone One", "AA:BB")
        store.deletePairing()
        assertArrayEquals(firstPhone, store.lastPhoneId())

        var seenByListener: ByteArray? = null
        store.addPairingChangedListener { seenByListener = store.lastPhoneId() }
        store.storePairing(Lp14Vectors.pairingKeyK, secondPhone, "Phone Two", "CC:DD")
        assertArrayEquals(secondPhone, seenByListener)
    }

    @Test
    fun `D3 a pairing stored by an older version is still remembered after unpairing`() {
        val prefs = FakeSharedPreferences()
        prefs.seed(LinkPairingStore.KEY_PAIRING_KEY, Base64Url.encode(ByteArray(LinkKeyStore.WRAPPED_KEY_BYTES)))
        prefs.seed(LinkPairingStore.KEY_PHONE_ID, Base64Url.encode(Lp14Vectors.phoneId))
        val store = LinkPairingStore(prefs, keyStore())
        assertArrayEquals(Lp14Vectors.phoneId, store.lastPhoneId())

        store.deletePairing()

        assertArrayEquals(Lp14Vectors.phoneId, store.lastPhoneId())
    }

    @Test
    fun `a malformed wrapped key loads as null instead of a key`() {
        val prefs = FakeSharedPreferences()
        prefs.seed(LinkPairingStore.KEY_PAIRING_KEY, Base64Url.encode(ByteArray(4)))
        val store = LinkPairingStore(prefs, keyStore())
        assertNull(store.loadPairingKey())
    }
}
