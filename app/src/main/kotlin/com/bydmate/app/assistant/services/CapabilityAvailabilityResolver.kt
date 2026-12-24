package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.AssistantContract
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.data.automation.pairedBluetoothDevices
import com.bydmate.app.phonelink.LinkCapabilitiesStore
import com.bydmate.app.phonelink.LinkPairingStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves the persisted capability snapshot a session starts with (Section 4.10 item 7,
 * AV-22): the last stored link capability report, the stored pairing record, the driver's
 * settings and the bonded Bluetooth phones.
 *
 * Every fact is persisted state, never the live link, so the snapshot does not change within a
 * session and the offered tool set and its schemas stay byte-stable for the whole conversation
 * (AV-08). The harness applies it once at session start through
 * `ToolRegistry.updateAvailability`.
 */
@Singleton
class CapabilityAvailabilityResolver @Inject constructor(
    private val settings: AssistantSettings,
    private val capabilities: LinkCapabilitiesStore,
    private val pairing: LinkPairingStore,
) {

    /**
     * Returns the session's [CapabilityAvailability].
     *
     * The three phone capabilities need a stored pairing, the matching persisted capability in
     * state `ready` and the driver's corresponding phone-use setting (messages additionally needs
     * messages enabled). `pbapCalls` needs no link or pairing: the PBAP fallback reads call
     * history over Bluetooth from a bonded device, so it is on when the adapter reports any
     * bonded Bluetooth device (`pairedBluetoothDevices()`, the only persisted bond hint
     * available; the list is not filtered to phones). `reminders` is always on because car
     * reminders need no phone.
     */
    fun snapshot(): CapabilityAvailability {
        val linked = pairing.isPaired()
        val reported = capabilities.load()
        return CapabilityAvailability(
            calendar = linked &&
                reported.isReady(AssistantContract.CAP_CALENDAR) &&
                settings.linkUseCalendar(),
            messages = linked &&
                reported.isReady(AssistantContract.CAP_MESSAGES) &&
                settings.linkUseMessages() &&
                settings.messagesEnabled(),
            linkCalls = linked &&
                reported.isReady(AssistantContract.CAP_CALL_LOG) &&
                settings.linkUseCalls(),
            pbapCalls = pairedBluetoothDevices().isNotEmpty(),
            reminders = true,
        )
    }
}
