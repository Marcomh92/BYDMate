package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.testkit.FakeCarSignals
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U1 initiative engine (plan Section 4.8): priorities, hold rules per source including the
 * 20 s navigation cap, P2 expiry, rate limits, dedupe, be-quiet scope, never-dropped P1,
 * `no_listen`, and pending-P1 delivery at the next start. Virtual clock throughout.
 */
class InitiativeEngineTest {

    private class RecordingDeliverer : InitiativeDeliverer {
        val delivered = mutableListOf<Pair<Initiative, InitiativeDeliveryOptions>>()
        val heldCards = mutableListOf<String>()
        var result: InitiativeDeliveryResult = InitiativeDeliveryResult(delivered = true)
        var onDeliver: (suspend (Initiative) -> Unit)? = null

        override suspend fun deliver(
            initiative: Initiative,
            trace: TurnTrace,
            options: InitiativeDeliveryOptions,
        ): InitiativeDeliveryResult {
            onDeliver?.invoke(initiative)
            delivered += initiative to options
            return result
        }

        override suspend fun showHeldCard(initiative: Initiative, trace: TurnTrace) {
            heldCards += initiative.id
        }
    }

    private class Harness(
        maxPerDrive: Int = 10,
        gapMs: Long = 0L,
        speakWhenQuiet: Boolean = true,
        featureEnabled: (InitiativeKind) -> Boolean = { true },
    ) {
        var now = 1_000_000L
        var holds = InitiativeHoldInputs()
        val signals = FakeCarSignals().apply { powered(now) }
        val deliverer = RecordingDeliverer()
        val trace = TurnTrace(ActionOrigin.SYSTEM) { now }
        val engine = InitiativeEngine(
            deliverer = deliverer,
            trace = trace,
            clock = { now },
            maxPerDrive = { maxPerDrive },
            gapMs = { gapMs },
            speakRemindersWhenQuiet = { speakWhenQuiet },
            featureEnabled = featureEnabled,
            holdInputs = { holds },
            signals = signals,
        )

        fun p1(id: String, kind: InitiativeKind = InitiativeKind.REMINDER, createdAtMs: Long = now) =
            Initiative(id = id, kind = kind, text = "text-$id", createdAtMs = createdAtMs)

        @Suppress("LongParameterList")
        fun p2(
            id: String,
            kind: InitiativeKind = InitiativeKind.BRIEFING,
            createdAtMs: Long = now,
            expiresAtMs: Long? = null,
            dedupeKey: String? = null,
            lateByMs: Long? = null,
            offer: InitiativeOffer? = null,
            card: InfoCard? = null,
            capNavigationHold: Boolean = false,
        ) = Initiative(
            id = id,
            kind = kind,
            text = "text-$id",
            priority = InitiativePriority.P2,
            createdAtMs = createdAtMs,
            expiresAtMs = expiresAtMs,
            dedupeKey = dedupeKey,
            lateByMs = lateByMs,
            offer = offer,
            card = card,
            capNavigationHold = capNavigationHold,
        )

        fun traceText(): String = trace.lines().joinToString("\n")
    }

    @Test
    fun `P1 delivers before P2 and oldest P1 first`() = runTest {
        val h = Harness()
        h.engine.submit(h.p2("p2a"))
        h.engine.submit(h.p1("p1-new", createdAtMs = h.now + 10))
        h.engine.submit(h.p1("p1-old", createdAtMs = h.now - 10))

        assertEquals("p1-old", h.engine.tick()?.id)
        assertEquals("p1-new", h.engine.tick()?.id)
        assertEquals("p2a", h.engine.tick()?.id)
    }

    @Test
    fun `P2 delivers earliest expiry first`() = runTest {
        // Regression test for BUG-045 (FIXED): a null dedupeKey must not collapse to "" so the
        // second distinct P2 is rejected as duplicate.
        // See: known_issues/fixed/BUG-045-initiative-null-dedupe-key-collapses-distinct-p2.md
        val h = Harness()
        h.engine.submit(h.p2("late", expiresAtMs = h.now + 60_000L))
        h.engine.submit(h.p2("soon", expiresAtMs = h.now + 5_000L))

        assertEquals("soon", h.engine.tick()?.id)
        assertEquals("late", h.engine.tick()?.id)
    }

    @Test
    fun `two distinct P2 items both deliver and neither is traced duplicate`() = runTest {
        val h = Harness()
        assertTrue(h.engine.submit(h.p2("a", dedupeKey = "k-a")))
        assertTrue(h.engine.submit(h.p2("b", dedupeKey = "k-b")))

        assertEquals("a", h.engine.tick()?.id)
        assertEquals("b", h.engine.tick()?.id)
        assertFalse(h.traceText().contains("duplicate"))
    }

    @Test
    fun `same dedupe key is dropped while pending and after delivery`() = runTest {
        val h = Harness()
        assertTrue(h.engine.submit(h.p2("a", dedupeKey = "same")))
        assertFalse("second same-key P2 must be rejected", h.engine.submit(h.p2("b", dedupeKey = "same")))

        assertEquals("a", h.engine.tick()?.id)
        assertFalse(h.engine.submit(h.p2("c", dedupeKey = "same")))
        assertTrue(h.engine.submit(h.p2("d", dedupeKey = "other")))
    }

    @Test
    fun `null dedupe key never dedupes even after delivery`() = runTest {
        val h = Harness()
        assertTrue(h.engine.submit(h.p2("a")))
        assertTrue(h.engine.submit(h.p2("b")))
        assertEquals("a", h.engine.tick()?.id)
        assertEquals("b", h.engine.tick()?.id)

        // Post-delivery: a fresh null-key item of the same kind is not a duplicate either.
        assertTrue(h.engine.submit(h.p2("c")))
        assertEquals("c", h.engine.tick()?.id)
        assertFalse(h.traceText().contains("duplicate"))
    }

    @Test
    fun `blank dedupe key is treated as no key`() = runTest {
        val h = Harness()
        assertTrue(h.engine.submit(h.p2("a", dedupeKey = "")))
        assertTrue(h.engine.submit(h.p2("b", dedupeKey = "   ")))
        assertTrue(h.engine.submit(h.p2("c")))

        assertEquals("a", h.engine.tick()?.id)
        assertEquals("b", h.engine.tick()?.id)
        assertEquals("c", h.engine.tick()?.id)
        assertFalse(h.traceText().contains("duplicate"))
    }

    @Test
    fun `running-late repeats only after ten minutes of growth`() = runTest {
        val h = Harness()
        val kind = InitiativeKind.RUNNING_LATE
        assertTrue(h.engine.submit(h.p2("r1", kind = kind, dedupeKey = "evt", lateByMs = 60_000L)))
        assertEquals("r1", h.engine.tick()?.id)

        assertFalse(
            h.engine.submit(h.p2("r2", kind = kind, dedupeKey = "evt", lateByMs = 120_000L)),
        )
        assertTrue(
            h.engine.submit(h.p2("r3", kind = kind, dedupeKey = "evt", lateByMs = 700_000L)),
        )
    }

    @Test
    fun `expired P2 is rejected at submit and dropped at tick`() = runTest {
        val h = Harness()
        assertFalse(h.engine.submit(h.p2("gone", expiresAtMs = h.now)))
        assertTrue(h.traceText().contains("expired"))

        assertTrue(h.engine.submit(h.p2("later", expiresAtMs = h.now + 5_000L)))
        h.now += 6_000L
        assertEquals(null, h.engine.tick())
        assertTrue(h.engine.pendingSnapshot().isEmpty())
        assertTrue(h.traceText().contains("expired"))
    }

    @Test
    fun `rate limit caps spoken P2 per drive and enforces the gap`() = runTest {
        val capped = Harness(maxPerDrive = 2)
        capped.engine.submit(capped.p2("a", dedupeKey = "a"))
        capped.engine.submit(capped.p2("b", dedupeKey = "b"))
        capped.engine.tick()
        capped.engine.tick()
        assertFalse(
            "third P2 in one drive is rate limited",
            capped.engine.submit(capped.p2("c", dedupeKey = "c")),
        )
        capped.engine.onSignalEvent(CarSignalEvent.Start(capped.now, firstDriveOfDay = false))
        assertTrue("a new drive resets the cap", capped.engine.submit(capped.p2("d", dedupeKey = "d")))

        val gapped = Harness(gapMs = 60_000L)
        gapped.engine.submit(gapped.p2("a", dedupeKey = "a"))
        assertEquals("a", gapped.engine.tick()?.id)
        assertFalse(
            "a P2 inside the gap is rate limited",
            gapped.engine.submit(gapped.p2("b", dedupeKey = "b")),
        )
        gapped.now += 61_000L
        assertTrue(gapped.engine.submit(gapped.p2("c", dedupeKey = "c")))
    }

    @Test
    fun `feature switch off rejects P2 at submit`() {
        val h = Harness(featureEnabled = { it != InitiativeKind.BRIEFING })
        assertFalse(h.engine.submit(h.p2("a")))
        assertTrue(h.traceText().contains("setting_off"))
        assertTrue(h.engine.submit(h.p1("keep")))
    }

    @Test
    fun `be quiet mutes P2 for the drive and silences P1 only when configured`() = runTest {
        val silent = Harness(speakWhenQuiet = false)
        silent.engine.setBeQuiet()
        assertFalse(silent.engine.submit(silent.p2("p2")))
        assertTrue(silent.engine.submit(silent.p1("p1")))
        assertEquals("p1", silent.engine.tick()?.id)
        assertFalse("P1 must be delivered silently while quiet", silent.deliverer.delivered.single().second.speak)

        val speaking = Harness(speakWhenQuiet = true)
        speaking.engine.setBeQuiet()
        speaking.engine.submit(speaking.p1("p1"))
        speaking.engine.tick()
        assertTrue(speaking.deliverer.delivered.single().second.speak)

        speaking.engine.onSignalEvent(CarSignalEvent.Start(speaking.now, firstDriveOfDay = false))
        assertFalse(speaking.engine.isBeQuiet())
        assertTrue(speaking.engine.submit(speaking.p2("p2")))
    }

    @Test
    fun `voice session holds then waits two seconds after it ends`() = runTest {
        val h = Harness()
        h.engine.submit(h.p1("p1"))
        h.holds = InitiativeHoldInputs(voiceSessionActive = true)
        assertEquals(null, h.engine.tick())

        h.holds = InitiativeHoldInputs()
        h.engine.tick()
        assertNull("still held immediately after voice session ends", h.engine.tick())
        h.now += 1_999L
        assertEquals(null, h.engine.tick())
        h.now += 1L
        assertEquals("p1", h.engine.tick()?.id)
    }

    @Test
    fun `call holds then waits three seconds after it ends`() = runTest {
        val h = Harness()
        h.engine.submit(h.p1("p1"))
        h.holds = InitiativeHoldInputs(callActive = true)
        assertEquals(null, h.engine.tick())

        h.holds = InitiativeHoldInputs()
        h.engine.tick()
        h.now += 2_999L
        assertEquals(null, h.engine.tick())
        h.now += 1L
        assertEquals("p1", h.engine.tick()?.id)
    }

    @Test
    fun `navigation guidance holds then waits one second`() = runTest {
        val h = Harness()
        h.engine.submit(h.p2("weather", kind = InitiativeKind.DESTINATION_WEATHER))
        h.holds = InitiativeHoldInputs(navigationGuidancePlaying = true)
        assertEquals(null, h.engine.tick())

        h.holds = InitiativeHoldInputs()
        h.engine.tick()
        h.now += 1_000L
        assertEquals("weather", h.engine.tick()?.id)
    }

    @Test
    fun `maneuver within two hundred meters holds P2 only`() = runTest {
        val h = Harness()
        h.engine.submit(h.p2("p2"))
        h.engine.submit(h.p1("p1"))
        h.holds = InitiativeHoldInputs(maneuverDistanceMeters = 150)

        assertEquals("P1 ignores the maneuver hold", "p1", h.engine.tick()?.id)
        assertEquals(null, h.engine.tick())
        h.holds = InitiativeHoldInputs(maneuverDistanceMeters = 500)
        assertEquals("p2", h.engine.tick()?.id)
    }

    @Test
    fun `reverse gear holds every initiative`() = runTest {
        val h = Harness()
        h.engine.submit(h.p1("p1"))
        h.holds = InitiativeHoldInputs(reverseGear = true)
        assertEquals(null, h.engine.tick())
        h.holds = InitiativeHoldInputs()
        assertEquals("p1", h.engine.tick()?.id)
    }

    @Test
    fun `list or confirmation hold releases at the thirty second cap`() = runTest {
        val h = Harness()
        h.engine.submit(h.p1("p1"))
        h.holds = InitiativeHoldInputs(listOrConfirmationVisible = true)
        assertEquals(null, h.engine.tick())
        h.now += 29_999L
        assertEquals(null, h.engine.tick())
        h.now += 1L
        assertEquals("p1", h.engine.tick()?.id)
    }

    @Test
    fun `arrive reminder navigation hold is capped at twenty seconds`() = runTest {
        val h = Harness()
        val item = h.p1("arrive").copy(capNavigationHold = true)
        h.engine.submit(item)
        h.holds = InitiativeHoldInputs(navigationGuidancePlaying = true)

        assertEquals(null, h.engine.tick())
        h.now += 20_000L
        assertEquals(
            "after the cap a finished prompt no longer holds",
            "arrive",
            h.engine.tick()?.id,
        )
    }

    @Test
    fun `after the nav cap only a live prompt plus its tail holds`() = runTest {
        val h = Harness()
        h.engine.submit(h.p1("arrive").copy(capNavigationHold = true))
        h.holds = InitiativeHoldInputs(
            navigationGuidancePlaying = true,
            navigationPromptPlaying = true,
        )
        assertEquals(null, h.engine.tick())
        h.now += 25_000L
        assertEquals(null, h.engine.tick())

        h.holds = InitiativeHoldInputs(navigationGuidancePlaying = true)
        h.engine.tick()
        h.now += 499L
        assertEquals(null, h.engine.tick())
        h.now += 1L
        assertEquals("arrive", h.engine.tick()?.id)
    }

    @Test
    fun `car off holds and a pending P1 reminder is delivered late at the next start`() = runTest {
        val h = Harness()
        h.signals.setSignals(
            com.bydmate.app.assistant.signals.CarSignals(atWallMs = h.now, powered = false),
        )
        h.engine.submit(h.p1("rem"))
        assertEquals(null, h.engine.tick())
        assertTrue(h.engine.pendingSnapshot().map { it.id }.contains("rem"))

        h.engine.onSignalEvent(CarSignalEvent.Off(h.now))
        h.signals.powered(h.now)
        h.engine.onSignalEvent(CarSignalEvent.Start(h.now, firstDriveOfDay = false))

        assertEquals("rem", h.engine.tick()?.id)
        assertTrue(h.deliverer.delivered.single().second.late)
        assertTrue(h.traceText().contains("delivered late"))
    }

    @Test
    fun `held P1 reminder card is shown once silently`() = runTest {
        val h = Harness()
        val card = InfoCard(id = "k1", title = "Reminder")
        h.engine.submit(h.p1("rem").copy(card = card))
        h.holds = InitiativeHoldInputs(voiceSessionActive = true)

        assertEquals(null, h.engine.tick())
        assertEquals(null, h.engine.tick())
        assertEquals(listOf("rem"), h.deliverer.heldCards)
    }

    @Test
    fun `held card is not shown behind a list card`() = runTest {
        val h = Harness()
        h.engine.submit(h.p1("rem").copy(card = InfoCard(id = "k1", title = "Reminder")))
        h.holds = InitiativeHoldInputs(listOrConfirmationVisible = true)

        assertEquals(null, h.engine.tick())
        assertTrue(h.deliverer.heldCards.isEmpty())
    }

    @Test
    fun `failed P1 pauses until the next start and is never dropped`() = runTest {
        val h = Harness()
        h.deliverer.result = InitiativeDeliveryResult(delivered = false)
        h.engine.submit(h.p1("rem"))

        assertEquals(null, h.engine.tick())
        h.now += 6_000L
        assertEquals(null, h.engine.tick())
        h.now += 6_000L
        assertEquals(null, h.engine.tick())
        h.now += 60_000L
        assertEquals(null, h.engine.tick())
        assertTrue("P1 stays pending while paused", h.engine.pendingSnapshot().isNotEmpty())

        h.deliverer.result = InitiativeDeliveryResult(delivered = true)
        h.engine.onSignalEvent(CarSignalEvent.Start(h.now, firstDriveOfDay = false))
        assertEquals("rem", h.engine.tick()?.id)
    }

    @Test
    fun `failed P2 is dropped after three attempts`() = runTest {
        val h = Harness()
        h.deliverer.result = InitiativeDeliveryResult(delivered = false)
        h.engine.submit(h.p2("p2"))

        repeat(3) {
            assertEquals(null, h.engine.tick())
            h.now += 6_000L
        }
        assertEquals(null, h.engine.tick())
        assertTrue(h.engine.pendingSnapshot().isEmpty())
        assertTrue(h.traceText().contains("failed"))
    }

    @Test
    fun `an open question blocks the next question until cleared`() = runTest {
        val h = Harness()
        val offer = InitiativeOffer(question = "Reply?")
        h.engine.submit(h.p2("q1", offer = offer))
        assertEquals("q1", h.engine.tick()?.id)

        assertFalse(h.engine.submit(h.p2("q2", dedupeKey = "q2", offer = offer)))
        h.engine.clearOpenQuestion()
        assertTrue(h.engine.submit(h.p2("q2", dedupeKey = "q2", offer = offer)))
    }

    @Test
    fun `no_listen during delivery releases the question lock`() = runTest {
        val h = Harness()
        h.deliverer.onDeliver = { h.engine.onQuestionListenUnavailable() }
        h.engine.submit(h.p2("q1", offer = InitiativeOffer(question = "Reply?")))

        assertEquals("q1", h.engine.tick()?.id)
        assertTrue(h.traceText().contains("no_listen"))
        assertTrue(
            "next question must not be dropped after no_listen",
            h.engine.submit(h.p2("q2", dedupeKey = "q2", offer = InitiativeOffer(question = "Again?"))),
        )
    }

    @Test
    fun `arrival drops a pending closing-time item`() = runTest {
        val h = Harness()
        h.engine.submit(h.p2("close", kind = InitiativeKind.CLOSING_TIME))
        h.engine.onSignalEvent(CarSignalEvent.Arrival(h.now, afterRoute = true))

        assertTrue(h.engine.pendingSnapshot().isEmpty())
        assertTrue(h.traceText().contains("arrived"))
    }
}
