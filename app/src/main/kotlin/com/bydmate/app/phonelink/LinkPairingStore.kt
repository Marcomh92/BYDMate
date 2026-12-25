package com.bydmate.app.phonelink

import android.content.SharedPreferences
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.phonelink.protocol.Base64Url
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.LinkCrypto
import java.util.concurrent.CopyOnWriteArrayList

/** The stored pairing record; it never holds the plain pairing key `K`. */
data class LinkPairingRecord(
    val phoneId: ByteArray,
    val phoneName: String,
    val deviceAddress: String?,
) {
    override fun equals(other: Any?): Boolean = other is LinkPairingRecord && phoneId.contentEquals(other.phoneId)

    override fun hashCode(): Int = phoneId.contentHashCode()

    override fun toString(): String = "LinkPairingRecord(deviceAddress=$deviceAddress)"
}

/**
 * Owns the private `phonelink_secure` preferences (never backed up): the Keystore-wrapped pairing
 * key `K`, the phone's id, name and Bluetooth address, the car's id, the last sent capture
 * settings and the "update the phone app" block (plan sections 4.3.2, 4.3.3).
 *
 * [loadPairingKey] returns the plain key for one handshake only; the caller wipes the bytes as
 * soon as the handshake has copied them (plan section 4.3.3).
 *
 * Listeners added with [addPairingChangedListener] run after every successful [storePairing] or
 * [deletePairing]; they clear state kept outside this store that belongs to the old pairing
 * (plan LNK-5, IOP-01).
 */
@Suppress("TooManyFunctions")
class LinkPairingStore(
    private val prefs: SharedPreferences,
    private val keyStore: LinkKeyStore,
) {
    private val pairingListeners = CopyOnWriteArrayList<() -> Unit>()

    /**
     * Adds [listener], run after every successful [storePairing] or [deletePairing]; adding the
     * same listener twice keeps one.
     */
    fun addPairingChangedListener(listener: () -> Unit) {
        pairingListeners.addIfAbsent(listener)
    }

    /**
     * This installation's random 16-byte `car_id` (LP.4); created on first use and kept across
     * unpairing. A stored value that is not exactly 16 valid bytes is replaced by a fresh id.
     */
    @Synchronized
    fun carId(): ByteArray {
        prefs.getString(KEY_CAR_ID, null)?.let { stored ->
            Base64Url.decodeExact(stored, Limits.ID_BYTES)?.let { return it }
        }
        val generated = LinkCrypto.randomBytes(Limits.ID_BYTES)
        prefs.edit().putString(KEY_CAR_ID, Base64Url.encode(generated)).apply()
        return generated
    }

    /** Whether a pairing record is stored. */
    fun isPaired(): Boolean = prefs.getString(KEY_PAIRING_KEY, null) != null && prefs.getString(KEY_PHONE_ID, null) != null

    /** The stored pairing record, or null when no phone is paired. */
    fun record(): LinkPairingRecord? {
        val key = prefs.getString(KEY_PAIRING_KEY, null) ?: return null
        if (key.isEmpty()) return null
        val phoneId = prefs.getString(KEY_PHONE_ID, null)?.let { decodeOrNull(it) } ?: return null
        return LinkPairingRecord(
            phoneId = phoneId,
            phoneName = prefs.getString(AssistantSettings.KEY_LINK_DEVICE_NAME, null).orEmpty(),
            deviceAddress = prefs.getString(AssistantSettings.KEY_LINK_DEVICE_ADDRESS, null),
        )
    }

    /** The paired phone's Bluetooth address, or null when no phone is paired. */
    fun deviceAddress(): String? = record()?.deviceAddress

    /**
     * The id of the phone of the most recent pairing, or null when no phone was ever paired. It
     * survives [deletePairing], so data linked to a phone can tell whether a later pairing is with
     * the same phone. [storePairing] has already replaced it when the pairing listeners run.
     */
    fun lastPhoneId(): ByteArray? {
        val stored = prefs.getString(KEY_LAST_PHONE_ID, null) ?: prefs.getString(KEY_PHONE_ID, null)
        return stored?.let { decodeOrNull(it) }
    }

    /**
     * The decrypted pairing key, or null when no phone is paired or the stored wrapped key is
     * malformed (invalid base64 or not [LinkKeyStore.WRAPPED_KEY_BYTES] bytes). A malformed
     * record means the pairing is broken: callers treat null like an unpaired phone.
     *
     * The caller must wipe the returned bytes with [wipeBytes] as soon as the handshake has
     * copied them; `K` is decrypted only for a handshake (plan section 4.3.3).
     *
     * @throws LinkKeyStoreException when the Keystore cannot unwrap a well-formed stored key
     * (provider failure or failed authentication tag).
     */
    fun loadPairingKey(): ByteArray? {
        val wrapped = prefs.getString(KEY_PAIRING_KEY, null) ?: return null
        val wrappedBytes = Base64Url.decode(wrapped) ?: return null
        if (wrappedBytes.size != LinkKeyStore.WRAPPED_KEY_BYTES) return null
        return keyStore.unwrap(wrappedBytes)
    }

    /**
     * Encrypts [pairingKey] and stores it with the phone's identity, replacing any earlier pairing.
     * The stored capture-settings snapshot of the earlier pairing is dropped, so the phone gets
     * the car's settings again (plan LNK-5, IOP-01), and the pairing listeners run.
     *
     * Returns false when the Keystore cannot wrap the key; nothing is stored then (no fallback).
     */
    @Synchronized
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // a wrap failure is reported as false; nothing is stored
    fun storePairing(
        pairingKey: ByteArray,
        phoneId: ByteArray,
        phoneName: String,
        deviceAddress: String?,
    ): Boolean {
        val wrapped = try {
            keyStore.wrap(pairingKey)
        } catch (e: LinkKeyStoreException) {
            return false
        }
        prefs.edit()
            .putString(KEY_PAIRING_KEY, Base64Url.encode(wrapped))
            .putString(KEY_PHONE_ID, Base64Url.encode(phoneId))
            .putString(KEY_LAST_PHONE_ID, Base64Url.encode(phoneId))
            .putString(AssistantSettings.KEY_LINK_DEVICE_NAME, phoneName)
            .putString(AssistantSettings.KEY_LINK_DEVICE_ADDRESS, deviceAddress)
            .remove(KEY_CAPTURE_SETTINGS)
            .apply()
        pairingListeners.forEach { it() }
        return true
    }

    /**
     * Deletes the pairing key, record and capture-settings snapshot; the car id and
     * [lastPhoneId] stay. The pairing listeners run so capabilities, cached content and calendar
     * choices go with it (plan LNK-5, IOP-01).
     */
    @Synchronized
    fun deletePairing() {
        // A pairing stored by a version without KEY_LAST_PHONE_ID must still be remembered.
        val lastPhoneId = lastPhoneId()?.let { Base64Url.encode(it) }
        prefs.edit()
            .putString(KEY_LAST_PHONE_ID, lastPhoneId)
            .remove(KEY_PAIRING_KEY)
            .remove(KEY_PHONE_ID)
            .remove(AssistantSettings.KEY_LINK_DEVICE_ADDRESS)
            .remove(AssistantSettings.KEY_LINK_DEVICE_NAME)
            .remove(KEY_CAPTURE_SETTINGS)
            .apply()
        pairingListeners.forEach { it() }
    }

    /** The capture-settings snapshot last sent with `session.settings`, or null. */
    fun captureSettings(): String? = prefs.getString(KEY_CAPTURE_SETTINGS, null)

    /** Records the capture-settings snapshot last applied by the phone. */
    fun setCaptureSettings(json: String) {
        prefs.edit().putString(KEY_CAPTURE_SETTINGS, json).apply()
    }

    /** The app version blocked by a `version` handshake failure, or null. */
    fun versionBlock(): String? = prefs.getString(KEY_VERSION_BLOCK, null)

    /** Blocks automatic reconnecting until the app version differs from [version]. */
    fun setVersionBlock(version: String) {
        prefs.edit().putString(KEY_VERSION_BLOCK, version).apply()
    }

    /** Clears the version block (an app was updated, or the driver asked to retry). */
    fun clearVersionBlock() {
        prefs.edit().remove(KEY_VERSION_BLOCK).apply()
    }

    private fun decodeOrNull(value: String): ByteArray? = runCatching { Base64Url.decode(value) }.getOrNull()

    companion object {
        /** Private preferences file; never in the backup preference list. */
        const val PREFS_NAME = "phonelink_secure"

        const val KEY_PAIRING_KEY = "assistant_link_pairing_key"
        const val KEY_PHONE_ID = "assistant_link_phone_id"
        const val KEY_LAST_PHONE_ID = "assistant_link_last_phone_id"
        const val KEY_CAR_ID = "assistant_link_car_id"
        const val KEY_CAPTURE_SETTINGS = "assistant_link_capture_settings"
        const val KEY_VERSION_BLOCK = "assistant_link_version_block"
    }
}
