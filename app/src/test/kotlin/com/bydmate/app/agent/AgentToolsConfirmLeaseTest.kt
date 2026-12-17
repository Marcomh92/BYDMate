package com.bydmate.app.agent

import android.content.Context
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.data.automation.ConfirmOverlayManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Wiring pin for the dangerous-action confirm gate (U4): the default
 * [AgentTools.confirmGate] must route through the leased confirmation show carrying the
 * Hilt-injected [SessionSurfaceLease], so an assistant confirmation pins the session
 * while it awaits the driver. Tier T3 glue (the overlay lifecycle itself is pinned in
 * ConfirmOverlayManagerLeaseTest).
 */
class AgentToolsConfirmLeaseTest {

    private var capturedLease: SessionSurfaceLease? = null
    private var captured = false

    @Before
    fun setUp() {
        capturedLease = null
        captured = false
        mockkObject(ConfirmOverlayManager)
        every {
            ConfirmOverlayManager.showLeased(any(), any(), any(), any(), any(), any(), any())
        } answers {
            captured = true
            capturedLease = arg<SessionSurfaceLease?>(5)
            true
        }
    }

    @After
    fun tearDown() {
        unmockkObject(ConfirmOverlayManager)
    }

    @Test
    fun `default confirm gate forwards the injected lease to the leased show`() {
        val lease = SessionSurfaceLease(ChoiceClock { 0L })
        val tools = agentTools().also { it.injectSurfaceLease(lease) }

        val shown = tools.confirmGate(mockk<Context>(), "правило", "действие", {}, {})

        assertTrue(shown)
        assertTrue(captured)
        assertSame("the exact injected coordinator must be forwarded", lease, capturedLease)
    }

    @Test
    fun `default confirm gate forwards a null lease when none was injected`() {
        val tools = agentTools()

        val shown = tools.confirmGate(mockk<Context>(), "правило", "действие", {}, {})

        assertTrue(shown)
        assertTrue(captured)
        assertNull(capturedLease)
    }
}

/*
 * Logic Verified: the default confirmGate delegates to ConfirmOverlayManager.showLeased
 * and forwards the injected SessionSurfaceLease (or null when uninjected, keeping manual
 * constructions lease-free).
 * Bugs Documented: none.
 * Fakes Updated: none (mockkObject on the overlay manager; shared agentTools fixture).
 * Review Status: not yet reviewed.
 */
