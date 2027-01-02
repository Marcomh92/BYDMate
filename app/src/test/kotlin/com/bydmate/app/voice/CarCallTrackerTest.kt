package com.bydmate.app.voice

import com.bydmate.app.assistant.signals.CallActivityProbe
import org.junit.Assert.assertEquals
import org.junit.Test

/** How [CarCallTracker] turns the call probe into phases and call numbers. */
class CarCallTrackerTest {

    private var isRinging = false
    private var isInCall = false
    private var nowMs = 10_000L
    private val tracker = CarCallTracker({ isRinging || isInCall }, { isInCall }, { nowMs })

    @Test fun `ringing and answering are one call, followed by 2 s of just ended`() {
        isRinging = true
        assertEquals(CarCallPhase.RINGING, tracker.phase())
        isInCall = true
        assertEquals(CarCallPhase.IN_CALL, tracker.phase())
        assertEquals(1, tracker.callNumber)

        isRinging = false
        isInCall = false
        nowMs += 60_000 // the after-call time starts at the reading that finds no call
        assertEquals(CarCallPhase.JUST_ENDED, tracker.phase())
        nowMs += 1_999
        assertEquals(CarCallPhase.JUST_ENDED, tracker.phase())
        nowMs += 1
        assertEquals(CarCallPhase.IDLE, tracker.phase())

        isRinging = true
        tracker.phase()
        assertEquals(2, tracker.callNumber)
    }

    @Test fun `ringing longer than two minutes is left behind until it really rings again`() {
        isRinging = true
        tracker.phase()
        nowMs += 120_000
        assertEquals(CarCallPhase.RINGING, tracker.phase())
        nowMs += 1
        assertEquals(CarCallPhase.JUST_ENDED, tracker.phase())
        nowMs += 2_000
        assertEquals(CarCallPhase.IDLE, tracker.phase())

        isRinging = false
        tracker.phase()
        isRinging = true
        assertEquals(CarCallPhase.RINGING, tracker.phase())
        assertEquals(2, tracker.callNumber)
    }

    @Test fun `a failing probe reads as no call`() {
        val failing = CarCallTracker({ error("boom") }, { error("boom") }, { nowMs })

        assertEquals(CarCallPhase.IDLE, failing.phase())
    }

    @Test fun `by default ringing and a running call come from the call activity probe`() {
        val previousActive = CallActivityProbe.active
        val previousInCall = CallActivityProbe.inCall
        try {
            val byDefault = CarCallTracker(elapsedClock = { nowMs })
            CallActivityProbe.active = { true }
            CallActivityProbe.inCall = { false }
            assertEquals(CarCallPhase.RINGING, byDefault.phase())
            CallActivityProbe.inCall = { true }
            assertEquals(CarCallPhase.IN_CALL, byDefault.phase())
        } finally {
            CallActivityProbe.active = previousActive
            CallActivityProbe.inCall = previousInCall
        }
    }
}
