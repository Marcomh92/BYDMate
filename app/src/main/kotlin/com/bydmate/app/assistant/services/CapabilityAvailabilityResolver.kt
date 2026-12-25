package com.bydmate.app.assistant.services

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.ports.AssistantContract
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.phonelink.LinkCapabilitiesStore
import com.bydmate.app.phonelink.LinkPairingStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves the persisted capability snapshot a session starts with (Section 4.10 item 7,
 * AV-22): the last stored link capability report, the stored pairing record, the driver's
 * off-switch policy ([PhoneContentAccess]) and the bonded Bluetooth phones.
 *
 * This is the one composition point of the persisted capability and the D-1 permissions. Every
 * fact is persisted state, never the live link, so the snapshot does not change within a
 * session and the offered tool set and its schemas stay byte-stable for the whole conversation
 * (AV-08). The harness applies it once at session start through
 * `ToolRegistry.updateAvailability`.
 */
@Singleton
class CapabilityAvailabilityResolver @Inject constructor(
    private val capabilities: LinkCapabilitiesStore,
    private val pairing: LinkPairingStore,
    private val phoneContent: PhoneContentAccess,
) {

    /**
     * Returns the session's [CapabilityAvailability].
     *
     * The three phone capabilities need a stored pairing, the matching persisted capability in
     * state `ready` and the driver's permission for that phone content kind (calendar, messages,
     * calls) from [PhoneContentAccess]. `pbapCalls` needs no link or pairing: the PBAP fallback
     * reads call history over Bluetooth from a bonded device, so it is on only when a bonded
     * device reports the Bluetooth phone class (`hasBondedPhone()`) and the driver allows calls
     * (`permissions.calls`); a bonded headset or speaker does not count (plan OPN-1), and calls
     * switched off expose no call history at all (D-1, SET-03). `reminders` is always on because
     * car reminders need no phone.
     */
    fun snapshot(): CapabilityAvailability {
        val linked = pairing.isPaired()
        val reported = capabilities.load()
        val permissions = phoneContent.permissions.value
        return CapabilityAvailability(
            calendar = linked &&
                reported.isReady(AssistantContract.CAP_CALENDAR) &&
                permissions.calendar,
            messages = linked &&
                reported.isReady(AssistantContract.CAP_MESSAGES) &&
                permissions.messages,
            linkCalls = linked &&
                reported.isReady(AssistantContract.CAP_CALL_LOG) &&
                permissions.calls,
            pbapCalls = hasBondedPhone() && permissions.calls,
            reminders = true,
        )
    }

    @SuppressLint("MissingPermission") // BLUETOOTH is a normal permission; a refused read counts as no phone
    private fun hasBondedPhone(): Boolean {
        val adapter = runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull() ?: return false
        val bonded = runCatching { adapter.bondedDevices }.getOrNull() ?: return false
        return bonded.any { device ->
            val bluetoothClass = runCatching { device.bluetoothClass }.getOrNull() ?: return@any false
            val phoneMajor = BluetoothClass.Device.Major.PHONE
            bluetoothClass.majorDeviceClass == phoneMajor ||
                (bluetoothClass.deviceClass and MAJOR_DEVICE_CLASS_MASK) == phoneMajor
        }
    }

    private companion object {
        /** Major-device-class bits of `BluetoothClass.deviceClass` (0x1F00). */
        const val MAJOR_DEVICE_CLASS_MASK = 0x1F00
    }
}
