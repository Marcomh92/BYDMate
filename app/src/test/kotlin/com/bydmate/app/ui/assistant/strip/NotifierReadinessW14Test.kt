package com.bydmate.app.ui.assistant.strip

import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.stage.StripCallSignals
import com.bydmate.app.assistant.stage.StripGate
import com.bydmate.app.assistant.stage.StripSurfaces
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Named readiness case MSG-16 from plan W-14 at the strip seam: a message strip disappears
 * when its thread was read on the phone ([Notifier.hideMessageRef]) and when all message
 * content is cleared ([Notifier.hideMessageStrips], shown or merely queued), and a busy
 * group's chime sounds at most once per minute.
 *
 * Logic verified: real [Notifier] over a recording host/gate and virtual time.
 */
class NotifierReadinessW14Test {

    private class FakeHost : StripHost {
        override var listener: StripTapListener? = null
        var attachResult = true
        val shown = mutableListOf<StripView>()
        var hideCount = 0

        override fun dispatch(action: Runnable) = action.run()

        override fun show(view: StripView, onResult: (Boolean) -> Unit) {
            shown += view
            onResult(attachResult)
        }

        override fun hide() {
            hideCount++
        }
    }

    private class FakeGate : StripGate {
        var waiting = false

        override fun isWaitingForDialogue(): Boolean = waiting
        override fun isChimeHeld(): Boolean = false
        override fun isPlayDisabled(): Boolean = false
    }

    private val clock = FakeClock(startMs = 0L)
    private val scheduler = VirtualStageScheduler(clock)
    private val host = FakeHost()
    private val gate = FakeGate()
    private var chimes = 0
    private val notifier = Notifier(host, gate, scheduler, { chimes++ }, clock::nowMs)

    @After
    fun tearDown() {
        StripSurfaces.publish(null)
        StripCallSignals.clearForTest()
    }

    private fun missedCall(
        ref: String?,
        sender: String = "Anna",
        onCallBack: () -> Unit = {},
        onDismiss: () -> Unit = {},
        onExpire: () -> Unit = {},
    ) = StripSpec(
        kind = VisibleStripKind.MISSED_CALL,
        ref = ref,
        sender = sender,
        countdownSeconds = 300,
        canPlay = false,
        canCallBack = true,
        chime = false,
        onCallBack = onCallBack,
        onDismiss = onDismiss,
        onExpire = onExpire,
    )

    private fun message(
        ref: String?,
        sender: String = "Anna",
        throttleChime: Boolean = false,
    ) = StripSpec(
        kind = VisibleStripKind.MESSAGE,
        ref = ref,
        sender = sender,
        countdownSeconds = 300,
        onPlay = {},
        onDismiss = {},
        onExpire = {},
        throttleChime = throttleChime,
    )

    // MSG-16: reading the thread on the phone takes its strip down (and only its own).
    @Test
    fun `MSG-16 phone-read hides only that thread strip`() {
        notifier.show(message("t1"))
        assertEquals("t1", StripSurfaces.visibleStrip()?.ref)
        val hidesBefore = host.hideCount

        notifier.hideMessageRef("t2")
        assertEquals("another thread's hide must not touch the shown strip", "t1", StripSurfaces.visibleStrip()?.ref)

        notifier.hideMessageRef("t1")
        assertNull(StripSurfaces.visibleStrip())
        assertTrue("the shown strip must be taken down", host.hideCount > hidesBefore)
    }

    // MSG-16: clearing link content hides shown message strips and drops queued ones so
    // nothing reappears when dialogue clears.
    @Test
    fun `MSG-16 content clear hides shown strips and drops queued message strips`() {
        notifier.show(message("t1"))
        assertEquals("t1", StripSurfaces.visibleStrip()?.ref)

        notifier.hideMessageStrips()
        assertNull(StripSurfaces.visibleStrip())

        gate.waiting = true
        notifier.show(message("t2", sender = "Jan"))
        assertTrue(host.shown.none { it.sender == "Jan" })

        notifier.hideMessageStrips()
        gate.waiting = false
        scheduler.advance(STRIP_WAIT_RETRY_MS)
        assertTrue(
            "a cleared queued strip must never appear",
            host.shown.none { it.sender == "Jan" },
        )
        assertNull(StripSurfaces.visibleStrip())
    }

    // D-1 (W-24 re-review): calls switch-off hides a shown missed-call strip without
    // invoking its handlers, and leaves a shown message strip untouched.
    @Test
    fun `D-1 hideCallStrips hides a shown missed-call strip silently and spares message strips`() {
        var handlerCalls = 0
        notifier.show(
            missedCall(
                ref = "c1",
                onCallBack = { handlerCalls++ },
                onDismiss = { handlerCalls++ },
                onExpire = { handlerCalls++ },
            ),
        )
        assertEquals("c1", StripSurfaces.visibleStrip()?.ref)
        val hidesBefore = host.hideCount

        notifier.hideCallStrips()

        assertNull("the shown missed-call strip must be taken down", StripSurfaces.visibleStrip())
        assertTrue("the window must be told to hide the strip", host.hideCount > hidesBefore)
        assertEquals("hiding must not invoke call-back, dismiss or expire handlers", 0, handlerCalls)

        notifier.show(message("t1"))
        assertEquals("t1", StripSurfaces.visibleStrip()?.ref)
        notifier.hideCallStrips()
        assertEquals(
            "a message strip is not call content and must stay up",
            "t1",
            StripSurfaces.visibleStrip()?.ref,
        )
    }

    // D-1 (W-24 re-review): calls switch-off also drops a missed-call strip that is only
    // queued behind a dialogue card, so it never appears once the card clears; a queued
    // message strip survives the same call.
    @Test
    fun `D-1 hideCallStrips drops a queued missed-call strip and spares queued message strips`() {
        gate.waiting = true
        notifier.show(missedCall(ref = "c2", sender = "Jan"))
        assertTrue(host.shown.none { it.sender == "Jan" })

        notifier.hideCallStrips()
        gate.waiting = false
        scheduler.advance(STRIP_WAIT_RETRY_MS)
        assertTrue(
            "a cleared queued missed-call strip must never appear",
            host.shown.none { it.sender == "Jan" },
        )
        assertNull(StripSurfaces.visibleStrip())

        gate.waiting = true
        notifier.show(message("t2", sender = "Sanne"))
        notifier.hideCallStrips()
        gate.waiting = false
        scheduler.advance(STRIP_WAIT_RETRY_MS)
        assertTrue(
            "a queued message strip must survive hideCallStrips",
            host.shown.any { it.sender == "Sanne" },
        )
    }

    // MSG-16: a busy group's chime sounds at most once a minute for the same strip key.
    @Test
    fun `MSG-16 busy group chime sounds at most once per minute`() {
        notifier.show(message("t1", sender = "Family", throttleChime = true))
        assertEquals(1, chimes)

        notifier.hideMessageRef("t1")
        scheduler.advance(30_000L)
        notifier.show(message("t1", sender = "Family", throttleChime = true))
        assertEquals("second chime inside a minute must be throttled", 1, chimes)

        notifier.hideMessageRef("t1")
        scheduler.advance(31_000L)
        notifier.show(message("t1", sender = "Family", throttleChime = true))
        assertEquals("after a minute the group may chime again", 2, chimes)
    }
}
