package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.core.AssistantBudgets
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
        /** Fired on every engine clock read; tests arm it to land in a specific tick window. */
        var onClock: (() -> Unit)? = null
        /** Fired inside the tick's post-selection speak check, before the delivery job exists. */
        var onSpeakWhenQuietCheck: (() -> Unit)? = null
        val signals = FakeCarSignals().apply { powered(now) }
        val deliverer = RecordingDeliverer()
        val trace = TurnTrace(ActionOrigin.SYSTEM) { now }
        val engine = InitiativeEngine(
            deliverer = deliverer,
            trace = trace,
            clock = { onClock?.invoke(); now },
            maxPerDrive = { maxPerDrive },
            gapMs = { gapMs },
            speakRemindersWhenQuiet = { onSpeakWhenQuietCheck?.invoke(); speakWhenQuiet },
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
        // HAR-13: decisions live in diagnostics, not the trace timeline.
        assertTrue(
            "neither distinct P2 is dropped as duplicate: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().none {
                it is InitiativeDecision.Dropped && it.reason == DropReason.DUPLICATE
            },
        )
    }

    @Test
    fun `same dedupe key replaces the pending item and is dropped after delivery`() = runTest {
        val h = Harness()
        assertTrue(h.engine.submit(h.p2("a", dedupeKey = "same")))
        // D-3: a pending same-key item is replaced by the new one, not rejected.
        assertTrue(
            "second same-key P2 replaces the pending one",
            h.engine.submit(h.p2("b", dedupeKey = "same")),
        )
        assertEquals(listOf("b"), h.engine.pendingSnapshot().map { it.id })
        assertTrue(
            "the replaced pending item is dropped as replaced: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Dropped && it.id == "a" && it.reason == DropReason.REPLACED
            },
        )

        assertEquals("b", h.engine.tick()?.id)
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
        assertTrue(
            "no diagnostics drop as duplicate for null keys: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().none {
                it is InitiativeDecision.Dropped && it.reason == DropReason.DUPLICATE
            },
        )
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
        assertTrue(
            "no diagnostics drop as duplicate for blank keys: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().none {
                it is InitiativeDecision.Dropped && it.reason == DropReason.DUPLICATE
            },
        )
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
        assertTrue(
            "submit-time expiry is Dropped(expired) in diagnostics: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Dropped && it.id == "gone" && it.reason == DropReason.EXPIRED
            },
        )

        assertTrue(h.engine.submit(h.p2("later", expiresAtMs = h.now + 5_000L)))
        h.now += 6_000L
        assertEquals(null, h.engine.tick())
        assertTrue(h.engine.pendingSnapshot().isEmpty())
        assertTrue(
            "tick-time expiry is Dropped(expired) in diagnostics: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Dropped && it.id == "later" && it.reason == DropReason.EXPIRED
            },
        )
        // HAR-13: initiative decisions no longer travel through the trace timeline.
        assertFalse(h.traceText().contains("expired"))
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
        // D-3: a P2 inside the gap is deferred (HoldReason.Gap), not dropped at submit.
        assertTrue(
            "a P2 inside the gap is queued and deferred",
            gapped.engine.submit(gapped.p2("b", dedupeKey = "b")),
        )
        assertEquals(null, gapped.engine.tick())
        assertTrue(
            "the deferred item stays pending: ${gapped.engine.pendingSnapshot().map { it.id }}",
            gapped.engine.pendingSnapshot().map { it.id } == listOf("b"),
        )
        assertTrue(
            "the gap hold is recorded as Held(Gap): ${gapped.engine.diagnostics.snapshot()}",
            gapped.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Held && it.id == "b" && it.reason == HoldReason.Gap.wire
            },
        )
        assertTrue(
            "the deferred item is not dropped: ${gapped.engine.diagnostics.snapshot()}",
            gapped.engine.diagnostics.snapshot().none {
                it is InitiativeDecision.Dropped && it.id == "b"
            },
        )
        gapped.now += 61_000L
        assertEquals("b", gapped.engine.tick()?.id)
    }

    @Test
    fun `feature switch off rejects P2 at submit`() {
        val h = Harness(featureEnabled = { it != InitiativeKind.BRIEFING })
        assertFalse(h.engine.submit(h.p2("a")))
        assertTrue(
            "feature-off P2 is Dropped(setting_off) in diagnostics: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Dropped && it.id == "a" && it.reason == DropReason.SETTING_OFF
            },
        )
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
    fun `cancel after the delivery job finished is refused and the completed outcome stands`() = runTest {
        // The post-job gap: the job is done (deliveryJobFinished) but tick has not yet
        // recorded the outcome (delivering still true). A cancel there must return false —
        // acknowledging it and then discarding it was the lost-cancel bug.
        val h = Harness()
        assertFalse(
            "an idle engine refuses a cancel",
            h.engine.cancelRunningSystemTurn("driver_input"),
        )
        h.engine.submit(h.p1("p1"))
        var cancelResult: Boolean? = null
        h.onClock = {
            if (cancelResult == null && h.deliverer.delivered.isNotEmpty()) {
                cancelResult = h.engine.cancelRunningSystemTurn("driver_input")
            }
        }

        val ticked = h.engine.tick()

        assertEquals("the completed delivery is recorded normally", "p1", ticked?.id)
        assertFalse("a cancel in the post-job gap is not acknowledged", cancelResult ?: true)
        assertEquals(1, h.deliverer.delivered.size)
        assertTrue("nothing is re-queued by the refused cancel", h.engine.pendingSnapshot().isEmpty())
        assertFalse(
            "the refused cancel does not poison the next delivery",
            h.engine.cancelRunningSystemTurn("driver_input"),
        )
        h.engine.submit(h.p1("p2"))
        assertEquals("p2", h.engine.tick()?.id)
    }

    @Test
    fun `cancel between selection and job start is honoured and the item stays pending`() = runTest {
        // The pre-start gap: the item is selected (delivering) but no delivery job is
        // published yet. The speak-when-quiet check runs in exactly that window for a P1
        // while be-quiet is on; a cancel there must be acknowledged AND honoured.
        val h = Harness(speakWhenQuiet = false)
        h.engine.setBeQuiet()
        h.engine.submit(h.p1("p1"))
        var cancelResult: Boolean? = null
        h.onSpeakWhenQuietCheck = {
            if (cancelResult == null) {
                cancelResult = h.engine.cancelRunningSystemTurn("driver_input")
            }
        }

        val ticked = h.engine.tick()

        assertTrue("a pre-start cancel is acknowledged", cancelResult ?: false)
        assertNull("the cancelled delivery is not recorded as delivered", ticked)
        assertTrue("the deliverer never ran", h.deliverer.delivered.isEmpty())
        assertEquals(
            "the item stays queued for redelivery once the reason clears",
            listOf("p1"),
            h.engine.pendingSnapshot().map { it.id },
        )

        h.onSpeakWhenQuietCheck = null
        h.engine.clearBeQuiet()
        assertEquals("p1", h.engine.tick()?.id)
        assertEquals(1, h.deliverer.delivered.size)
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
    fun `navigation prompt holds then waits one second`() = runTest {
        val h = Harness()
        h.engine.submit(h.p2("weather", kind = InitiativeKind.DESTINATION_WEATHER))
        h.holds = InitiativeHoldInputs(navigationPromptPlaying = true)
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
    fun `list or confirmation hold releases at the sixty second cap`() = runTest {
        val h = Harness()
        h.engine.submit(h.p1("p1"))
        h.holds = InitiativeHoldInputs(listOrConfirmationVisible = true)
        assertEquals(null, h.engine.tick())
        assertEquals(60_000L, AssistantBudgets.INITIATIVE_CARD_HOLD_CAP_MS)
        h.now += AssistantBudgets.INITIATIVE_CARD_HOLD_CAP_MS - 1
        assertEquals(null, h.engine.tick())
        h.now += 1L
        assertEquals("p1", h.engine.tick()?.id)
    }

    @Test
    fun `arrive reminder navigation hold is capped at twenty seconds`() = runTest {
        val h = Harness()
        val item = h.p1("arrive").copy(capNavigationHold = true)
        h.engine.submit(item)
        h.holds = InitiativeHoldInputs(navigationPromptPlaying = true)

        assertEquals(null, h.engine.tick())
        h.now += 20_000L
        assertEquals(
            "after the cap a finished prompt no longer holds",
            "arrive",
            h.engine.tick()?.id,
        )
    }

    @Test
    fun `navigation hold cap is universal at twenty seconds even while the prompt plays`() = runTest {
        // D-2: the 20 s cap applies to every item (no per-item exceptions), so past the cap a
        // still-playing prompt plus its tail no longer holds delivery back.
        val h = Harness()
        h.engine.submit(h.p1("arrive").copy(capNavigationHold = true))
        h.holds = InitiativeHoldInputs(navigationPromptPlaying = true)
        assertEquals(null, h.engine.tick())
        h.now += 25_000L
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
        assertTrue(
            "late delivery is Delivered(rem, late=true) in diagnostics: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Delivered && it.id == "rem" && it.late
            },
        )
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
        assertTrue(
            "exhausted P2 is Dropped(failed) in diagnostics: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Dropped && it.id == "p2" && it.reason == DropReason.FAILED
            },
        )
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
        // HAR-13: no_listen during delivery records a plain Delivered in diagnostics (no tag).
        assertTrue(
            "no_listen delivery is a plain Delivered in diagnostics: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Delivered && it.id == "q1" && !it.late
            },
        )
        assertTrue(
            "the question item is not dropped after no_listen: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().none {
                it is InitiativeDecision.Dropped && it.id == "q1"
            },
        )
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
        assertTrue(
            "arrival drop is Dropped(arrived) in diagnostics: ${h.engine.diagnostics.snapshot()}",
            h.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Dropped && it.id == "close" && it.reason == DropReason.ARRIVED
            },
        )
    }
}
