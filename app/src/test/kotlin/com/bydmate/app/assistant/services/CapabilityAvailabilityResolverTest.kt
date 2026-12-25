package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentPermissions
import com.bydmate.app.assistant.ports.AssistantContract
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCapabilitiesStore
import com.bydmate.app.phonelink.LinkCapability
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkPairingStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W-03 / TST-5: [CapabilityAvailabilityResolver] is the one composition point of the persisted
 * capability snapshot, the pairing record and the D-1 off-switch permissions. The stores and the
 * permission policy are platform/persistence edges (mocked); the resolver logic itself is the
 * real production code.
 *
 * Adversary angles: each phone capability blocked for a different reason (unpaired, not ready,
 * permission off) so a single crossed wire cannot hide behind another gate, the all-on happy
 * path, and reminders staying on with no phone at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CapabilityAvailabilityResolverTest {

    private fun resolver(
        paired: Boolean,
        permissions: PhoneContentPermissions = PhoneContentPermissions(),
        ready: Set<String> = setOf(
            AssistantContract.CAP_CALENDAR,
            AssistantContract.CAP_MESSAGES,
            AssistantContract.CAP_CALL_LOG,
        ),
    ): CapabilityAvailabilityResolver {
        val capabilities = LinkCapabilities(
            capabilities = ready.associateWith { LinkCapability(version = 1, state = LinkCapabilityStatus.READY) },
        )
        val capsStore = mockk<LinkCapabilitiesStore> { every { load() } returns capabilities }
        val pairingStore = mockk<LinkPairingStore> { every { isPaired() } returns paired }
        val access = mockk<PhoneContentAccess>()
        every { access.permissions } returns MutableStateFlow(permissions)
        return CapabilityAvailabilityResolver(capsStore, pairingStore, access)
    }

    @Test fun `paired ready and permitted enables calendar messages and link calls`() {
        val snapshot = resolver(paired = true).snapshot()

        assertTrue(snapshot.calendar)
        assertTrue(snapshot.messages)
        assertTrue(snapshot.linkCalls)
        assertTrue("reminders are car-local and always on", snapshot.reminders)
    }

    @Test fun `unpaired disables every phone capability but keeps reminders`() {
        val snapshot = resolver(paired = false).snapshot()

        assertFalse(snapshot.calendar)
        assertFalse(snapshot.messages)
        assertFalse(snapshot.linkCalls)
        assertTrue(snapshot.reminders)
    }

    @Test fun `messages permission off blocks only messages`() {
        val snapshot = resolver(
            paired = true,
            permissions = PhoneContentPermissions(calendar = true, messages = false, calls = true),
        ).snapshot()

        assertTrue(snapshot.calendar)
        assertFalse(snapshot.messages)
        assertTrue(snapshot.linkCalls)
    }

    @Test fun `calendar permission off blocks only calendar`() {
        val snapshot = resolver(
            paired = true,
            permissions = PhoneContentPermissions(calendar = false, messages = true, calls = true),
        ).snapshot()

        assertFalse(snapshot.calendar)
        assertTrue(snapshot.messages)
        assertTrue(snapshot.linkCalls)
    }

    @Test fun `calls permission off blocks only link calls`() {
        val snapshot = resolver(
            paired = true,
            permissions = PhoneContentPermissions(calendar = true, messages = true, calls = false),
        ).snapshot()

        assertTrue(snapshot.calendar)
        assertTrue(snapshot.messages)
        assertFalse(snapshot.linkCalls)
    }

    @Test fun `a capability the phone did not report ready stays off despite pairing and permission`() {
        val snapshot = resolver(
            paired = true,
            ready = setOf(AssistantContract.CAP_CALENDAR),
        ).snapshot()

        assertTrue(snapshot.calendar)
        assertFalse("messages not reported ready", snapshot.messages)
        assertFalse("call log not reported ready", snapshot.linkCalls)
    }

    @Test fun `pbap calls follow the bonded-device hint - none bonded in this sandbox`() {
        // Robolectric's BluetoothAdapter reports no bonded devices, so the PBAP fallback is off;
        // the assertion that matters is that the resolver reads the hint without the link.
        assertFalse(resolver(paired = false).snapshot().pbapCalls)
    }
}
