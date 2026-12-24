package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CapabilityInfo
import com.bydmate.app.phonelink.protocol.CapabilityStatus
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.SessionStatus
import com.bydmate.app.phonelink.protocol.SetupFlags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Persisted capabilities (AV-22): the snapshot built from a session.hello/status response
 * and its JSON round trip through [LinkCapabilitiesJson].
 *
 * Logic verified: missing capability counts as unsupported, ready/version checks, missing
 * permission names, permission derivation from ready capabilities and the setup flag,
 * old-phone detection when no known capability is reported, encode/decode round trip,
 * malformed stored JSON decoding as empty, and empty input decoding as empty.
 * Bugs documented: none.
 */
class LinkCapabilitiesTest {

    private fun statusWith(
        capabilities: Map<String, CapabilityInfo>,
        setup: SetupFlags = SetupFlags(autoStart = true, notificationAccess = true),
    ): SessionStatus = Lp14Vectors.vectorStatus().copy(capabilities = capabilities, setup = setup)

    @Test
    fun `snapshot from the vector hello keeps states missing names and setup`() {
        val snapshot = LinkCapabilitiesJson.fromStatus(Lp14Vectors.vectorStatus(), phoneName = "Test Phone", nowMs = 123L)
        assertEquals("Test Phone", snapshot.phoneName)
        assertEquals("1.0.0", snapshot.phoneVersion)
        assertEquals(123L, snapshot.updatedAtMs)
        assertTrue(snapshot.hasState)
        assertFalse(snapshot.oldPhone)
        assertEquals(LinkCapabilityStatus.READY, snapshot.stateOf("messages"))
        assertEquals(LinkCapabilityStatus.NEEDS_PERMISSION, snapshot.stateOf("call_log"))
        assertEquals(listOf("call_log"), snapshot.missingPermissions("call_log"))
        assertEquals(LinkCapabilityStatus.UNSUPPORTED, snapshot.stateOf("no_such_capability"))
        assertTrue(snapshot.isReady("calendar"))
        assertFalse(snapshot.isReady("calendar", minVersion = 2))
        assertFalse(snapshot.isReady("call_control"))
        assertTrue(snapshot.setup!!.autoStart)
        assertTrue(snapshot.setup!!.notificationAccess)
    }

    @Test
    fun `permissions derive from ready capabilities and the setup flag`() {
        val snapshot = LinkCapabilitiesJson.fromStatus(Lp14Vectors.vectorStatus(), phoneName = null, nowMs = 1L)
        assertTrue(snapshot.permissionGranted("notification_access"))
        assertTrue(snapshot.permissionGranted("calendar"))
        assertTrue(snapshot.permissionGranted("sms"))
        assertFalse(snapshot.permissionGranted("call_log"))
        assertFalse(snapshot.permissionGranted("answer_calls"))
        assertFalse(snapshot.permissionGranted("unknown_permission"))
    }

    @Test
    fun `auto_start false on the phone is kept so Settings can prompt setup`() {
        val snapshot = LinkCapabilitiesJson.fromStatus(
            statusWith(emptyMap(), setup = SetupFlags(autoStart = false, notificationAccess = false)),
            phoneName = null,
            nowMs = 1L,
        )
        assertFalse(snapshot.autoStart)
        assertFalse(snapshot.permissionGranted("notification_access"))
        // Before any report, autoStart defaults to true.
        assertTrue(LinkCapabilities.empty().autoStart)
    }

    @Test
    fun `a hello reporting none of the known capabilities is an old phone`() {
        val snapshot = LinkCapabilitiesJson.fromStatus(
            statusWith(mapOf("future_cap" to CapabilityInfo(1, CapabilityStatus.READY))),
            phoneName = null,
            nowMs = 1L,
        )
        assertTrue(snapshot.oldPhone)
        assertEquals(LinkCapabilityStatus.READY, snapshot.stateOf("future_cap"))
    }

    @Test
    fun `unknown capability states persist as OTHER`() {
        val snapshot = LinkCapabilitiesJson.fromStatus(
            statusWith(
                mapOf(
                    "messages" to CapabilityInfo(3, CapabilityStatus.OTHER),
                    "sms" to CapabilityInfo(1, CapabilityStatus.READY),
                ),
            ),
            phoneName = null,
            nowMs = 1L,
        )
        assertEquals(LinkCapabilityStatus.OTHER, snapshot.stateOf("messages"))
        assertTrue(snapshot.isReady("sms"))
        assertFalse(snapshot.oldPhone)
    }

    @Test
    fun `encode and decode round trip preserves the snapshot`() {
        val snapshot = LinkCapabilitiesJson.fromStatus(Lp14Vectors.vectorStatus(), phoneName = "Test Phone", nowMs = 999L)
        val decoded = LinkCapabilitiesJson.decode(LinkCapabilitiesJson.encode(snapshot))
        assertEquals(snapshot.phoneName, decoded.phoneName)
        assertEquals(snapshot.phoneVersion, decoded.phoneVersion)
        assertEquals(snapshot.protoMinor, decoded.protoMinor)
        assertEquals(snapshot.updatedAtMs, decoded.updatedAtMs)
        assertEquals(snapshot.setup, decoded.setup)
        assertEquals(snapshot.oldPhone, decoded.oldPhone)
        assertEquals(snapshot.capabilities, decoded.capabilities)
    }

    @Test
    fun `permissions encode and decode round trip and malformed input decodes as empty`() {
        val permissions = mapOf("calendar" to true, "sms" to false)
        assertEquals(permissions, LinkCapabilitiesJson.decodePermissions(LinkCapabilitiesJson.encodePermissions(permissions)))
        assertEquals(LinkCapabilities.empty(), LinkCapabilitiesJson.decode(""))
        assertEquals(LinkCapabilities.empty(), LinkCapabilitiesJson.decode("{not json"))
        assertEquals(LinkCapabilities.empty(), LinkCapabilitiesJson.decode("""{"v":1}"""))
        assertTrue(LinkCapabilitiesJson.decodePermissions("{broken").isEmpty())
        assertTrue(LinkCapabilitiesJson.decodePermissions("").isEmpty())
    }
}
