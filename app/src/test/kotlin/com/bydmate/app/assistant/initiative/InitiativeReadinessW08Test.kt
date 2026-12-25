package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.FakeIgnitionSource
import com.bydmate.app.assistant.testkit.fakeDiPars
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P2Harness
import dagger.Lazy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Named readiness cases for W-08 (plan `assistant-v3-production-readiness-plan.md`):
 * HAR-03 (a held card never replaces a visible list/confirmation, whatever the hold reason,
 * and a later spoken "ja" still confirms), HAR-04 (a driver utterance cancels a running SYSTEM
 * round and holds are re-checked right before speaking, the item returning to the queue),
 * HAR-08 (a paused item never blocks the items behind it; an unspeakable read-out is settled
 * with a reason) and HAR-13 (the bounded, content-free initiative decisions log).
 *
 * Engine-level cases run the real [InitiativeEngine] over a recording deliverer on a virtual
 * clock; the Stage/voice cases run the real bridge + Stage of [P2Harness] with a fake speech
 * sink whose handles the test drives.
 */
class InitiativeReadinessW08Test {

    // ---------------------------------------------------------------- engine-level harness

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

    private class EngineHarness(
        diagnostics: InitiativeDiagnostics = InitiativeDiagnostics(),
    ) {
        var now = 1_000_000L
        var holds = InitiativeHoldInputs()
        val signals = FakeCarSignals().apply { powered(now) }
        val deliverer = RecordingDeliverer()
        val engine = InitiativeEngine(
            deliverer = deliverer,
            trace = TurnTrace(ActionOrigin.SYSTEM) { now },
            clock = { now },
            maxPerDrive = { 10 },
            gapMs = { 0L },
            featureEnabled = { true },
            holdInputs = { holds },
            signals = signals,
            diagnostics = diagnostics,
        )

        init {
            engine.onSignalEvent(CarSignalEvent.Start(now, firstDriveOfDay = false))
        }

        fun p1(id: String, text: String = "text-$id") =
            Initiative(id = id, kind = InitiativeKind.REMINDER, text = text, createdAtMs = now)

        fun p2(id: String, text: String = "text-$id") = Initiative(
            id = id,
            kind = InitiativeKind.BRIEFING,
            text = text,
            priority = InitiativePriority.P2,
            createdAtMs = now,
        )
    }

    // ---------------------------------------------------------------- HAR-03 (engine half)

    @Test
    fun `HAR-03 held reminder card is not shown behind a visible confirmation whatever the hold`() =
        runTest {
            // Voice-session hold + confirmation visible: the reason found first must not matter.
            val voiceHeld = EngineHarness()
            voiceHeld.engine.submit(
                voiceHeld.p1("rem-voice").copy(card = InfoCard(id = "k-rem", title = "Reminder")),
            )
            voiceHeld.holds = InitiativeHoldInputs(
                voiceSessionActive = true,
                listOrConfirmationVisible = true,
            )
            assertNull(voiceHeld.engine.tick())
            assertTrue(
                "held card must not replace the visible confirmation",
                voiceHeld.deliverer.heldCards.isEmpty(),
            )
            assertEquals(
                listOf("rem-voice"),
                voiceHeld.engine.pendingSnapshot().map { it.id },
            )

            // Call hold + confirmation visible: same guarantee under a different hold reason.
            val callHeld = EngineHarness()
            callHeld.engine.submit(
                callHeld.p1("rem-call").copy(card = InfoCard(id = "k-rem", title = "Reminder")),
            )
            callHeld.holds = InitiativeHoldInputs(
                callActive = true,
                listOrConfirmationVisible = true,
            )
            assertNull(callHeld.engine.tick())
            assertTrue(callHeld.deliverer.heldCards.isEmpty())
        }

    // ---------------------------------------------------------------- HAR-03 (Stage + "ja")

    private lateinit var harness: P2Harness

    @Before
    fun setUp() {
        harness = P2Harness()
        harness.bridge.attachSession(harness.port)
    }

    @After
    fun tearDown() {
        harness.close()
    }

    /** Cards-on by-name call turn: confirmation card visible and question drained. */
    private fun cardsOnCallQuestion(): ConfirmationCard {
        harness.seedContact(
            "Anna de Vries",
            listOf(
                Entity.ContactNumber("mobile", "+31 6 1234 4821"),
                Entity.ContactNumber("work", "+31 20 555 1170"),
            ),
        )
        harness.llm.enqueue {
            toolCall("call", """{"name":"Anna de Vries"}""")
        }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("Call Anna de Vries.")
        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("Shall I call Anna de Vries?")
        }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        return card
    }

    @Test
    fun `HAR-03 confirmation stays visible behind a held reminder and ja still sends`() {
        val card = cardsOnCallQuestion()
        assertEquals(card.id, harness.stage.visibleCard()?.id)

        // A real initiative engine whose deliverer shows held cards through the real Stage.
        var holds = InitiativeHoldInputs(listOrConfirmationVisible = true)
        val signals = FakeCarSignals().apply { powered(harness.mono.nowMs()) }
        val deliverer = SystemTurnDeliverer(
            engine = harness.engine,
            stage = harness.stage,
            voiceBridge = harness.bridge,
        )
        val engine = InitiativeEngine(
            deliverer = deliverer,
            trace = TurnTrace(ActionOrigin.SYSTEM) { harness.mono.nowMs() },
            clock = { harness.mono.nowMs() },
            holdInputs = { holds },
            signals = signals,
        )
        engine.onSignalEvent(CarSignalEvent.Start(harness.mono.nowMs(), firstDriveOfDay = false))
        engine.submit(
            Initiative(
                id = "rem-1",
                kind = InitiativeKind.REMINDER,
                text = "Stretch your legs",
                createdAtMs = harness.mono.nowMs(),
                card = InfoCard(id = "k-reminder", title = "Reminder"),
            ),
        )
        val tick = harness.scope.async { engine.tick() }
        P2Harness.awaitTrue { tick.isCompleted }
        assertNull("the reminder is held behind the confirmation, nothing delivered", runBlocking { tick.await() })

        assertEquals(
            "the confirmation card was not replaced by the held reminder card",
            card.id,
            harness.stage.visibleCard()?.id,
        )
        assertFalse(
            "the reminder card never reached the surface",
            harness.surface.shownCards.any { it.id == "k-reminder" },
        )
        assertEquals("rem-1", engine.pendingSnapshot().single().id)

        // The driver's "yes" still confirms the visible confirmation.
        val questionRef = (harness.conversation().gate.proposals().single().target
            as com.bydmate.app.assistant.safety.ActionTarget.Entity).ref
        harness.llm.enqueue {
            toolCall("call", """{"ref":"${questionRef.value}","number":"mobile"}""")
        }
        harness.port.say("yes, mobile")
        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Anna de Vries") }
        }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }
        assertEquals("+31 6 1234 4821", harness.dialerRequests.single().number)
    }

    // ---------------------------------------------------------------- HAR-04

    @Test
    fun `HAR-04 driver utterance cancels the running SYSTEM round and the item returns to the queue`() {
        val h = EngineHarness()
        val gate = CompletableDeferred<Unit>()
        var deliverStarted = false
        h.deliverer.onDeliver = {
            deliverStarted = true
            gate.await()
        }
        val p2 = P2Harness()
        try {
            p2.bridge.attachSession(p2.port)
            lateinit var engineRef: InitiativeEngine
            val frontEngine = AssistantEngine(
                p2.turnRunner,
                initiativeEngine = Lazy { engineRef },
            )
            engineRef = InitiativeEngine(
                deliverer = h.deliverer,
                trace = TurnTrace(ActionOrigin.SYSTEM) { h.now },
                clock = { h.now },
                maxPerDrive = { 10 },
                gapMs = { 0L },
                holdInputs = { h.holds },
                signals = h.signals,
                diagnostics = h.engine.diagnostics,
            )
            engineRef.onSignalEvent(CarSignalEvent.Start(h.now, firstDriveOfDay = false))
            engineRef.submit(h.p2("briefing").copy(text = "Your morning briefing"))

            val tick = p2.scope.async { engineRef.tick() }
            P2Harness.awaitTrue { deliverStarted }

            // The driver speaks while the SYSTEM round is suspended mid-delivery.
            p2.llm.enqueueText("Driver answer.")
            val driver = p2.scope.async {
                frontEngine.startTurn(TurnInput.voice("What is the battery?"))
            }
            P2Harness.awaitTrue { driver.isCompleted }
            assertNull(driver.getCompletionExceptionOrNull())
            assertEquals("Driver answer.", runBlocking { driver.await() }.finalReply)

            P2Harness.awaitTrue { tick.isCompleted }
            assertNull("a cancelled delivery delivers nothing", runBlocking { tick.await() }?.id)
            assertTrue("the deliverer never completed a delivery", h.deliverer.delivered.isEmpty())
            assertEquals(
                "the briefing item went back into the queue, not dropped",
                listOf("briefing"),
                engineRef.pendingSnapshot().map { it.id },
            )
            assertTrue(
                "the cancellation is recorded as a held decision with the driver-input reason",
                engineRef.diagnostics.snapshot().filterIsInstance<InitiativeDecision.Held>()
                    .any { it.id == "briefing" && it.reason == "driver_input" },
            )
            gate.complete(Unit)
        } finally {
            p2.close()
        }
    }

    @Test
    fun `HAR-04 holds are rechecked right before speaking and the item requeues`() {
        val h = P2Harness()
        try {
            h.bridge.attachSession(h.port)
            val frontEngine = AssistantEngine(h.turnRunner)
            val deliverer = SystemTurnDeliverer(
                engine = frontEngine,
                stage = h.stage,
                voiceBridge = h.bridge,
            )
            val checks = mutableListOf<String>()
            deliverer.attachHoldCheck { item ->
                checks += item.id
                if (checks.size == 1) null else "call"
            }
            val item = Initiative(
                id = "briefing-recheck",
                kind = InitiativeKind.BRIEFING,
                text = "Your briefing template.",
                createdAtMs = 0L,
            )
            val result = h.scope.async {
                deliverer.deliver(
                    item,
                    TurnTrace(ActionOrigin.SYSTEM) { 0L },
                    InitiativeDeliveryOptions(speak = true),
                )
            }
            P2Harness.awaitTrue { result.isCompleted }
            val outcome = runBlocking { result.await() }
            assertEquals("rechecked again right before speaking", 2, checks.size)
            assertFalse(outcome.delivered)
            assertEquals("call", outcome.requeueReason)
            assertTrue(
                "nothing was spoken after the hold reappeared",
                h.speech.allTexts().none { it.contains("Your briefing template.") },
            )
        } finally {
            h.close()
        }
    }

    // ---------------------------------------------------------------- HAR-08

    @Test
    fun `HAR-08 a deferred paused item does not block the ready item behind it`() = runTest {
        val h = EngineHarness()
        val paused = h.p1("paused").copy(deferUntilElapsedMs = h.now + 60_000L)
        h.engine.submit(paused)
        h.engine.submit(h.p2("ready"))

        assertEquals("ready", h.engine.tick()?.id)
        assertEquals(
            "the paused item stays queued behind nothing",
            listOf("paused"),
            h.engine.pendingSnapshot().map { it.id },
        )
        assertTrue(
            h.engine.diagnostics.snapshot().filterIsInstance<InitiativeDecision.Held>()
                .any { it.id == "paused" && it.reason == "deferred" },
        )
    }

    @Test
    fun `HAR-08 an unspeakable read-out is settled with the not_speakable reason`() {
        val h = P2Harness()
        try {
            h.bridge.attachSession(h.port)
            lateinit var engineRef: InitiativeEngine
            val frontEngine = AssistantEngine(h.turnRunner, initiativeEngine = Lazy { engineRef })
            val deliverer = SystemTurnDeliverer(
                engine = frontEngine,
                stage = h.stage,
                voiceBridge = h.bridge,
            )
            engineRef = InitiativeEngine(
                deliverer = deliverer,
                trace = TurnTrace(ActionOrigin.SYSTEM) { h.mono.nowMs() },
                clock = { h.mono.nowMs() },
                holdInputs = { InitiativeHoldInputs() },
                signals = FakeCarSignals().apply { powered(h.mono.nowMs()) },
            )
            engineRef.onSignalEvent(CarSignalEvent.Start(h.mono.nowMs(), firstDriveOfDay = false))
            engineRef.submit(
                Initiative(
                    id = "readout-blank",
                    kind = InitiativeKind.MESSAGE_READING,
                    text = "",
                    createdAtMs = h.mono.nowMs(),
                    readOut = InitiativeReadOut(spoken = "", displayed = "Anna · WhatsApp"),
                ),
            )

            val tick = h.scope.async { engineRef.tick() }
            P2Harness.awaitTrue { tick.isCompleted }
            assertEquals("readout-blank", runBlocking { tick.await() }?.id)
            assertTrue(
                "the unspeakable read-out is settled, not left blocking the queue",
                engineRef.pendingSnapshot().isEmpty(),
            )
            assertTrue(
                engineRef.diagnostics.snapshot().filterIsInstance<InitiativeDecision.Dropped>()
                    .any { it.id == "readout-blank" && it.reason == "not_speakable" },
            )
        } finally {
            h.close()
        }
    }

    // ---------------------------------------------------------------- expiry and gap (C2, IR-D4)

    private fun P13EngineHarness.leave(id: String, alert: String = id, expiresAtMs: Long? = null) = Initiative(
        id = id,
        kind = InitiativeKind.LEAVE_TIME,
        text = "text-$id",
        priority = InitiativePriority.P2,
        createdAtMs = now,
        alertKey = alert,
        dedupeKey = id,
        expiresAtMs = expiresAtMs,
    )

    private fun InitiativeEngine.dropReasons(id: String): List<String> =
        diagnostics.snapshot().filterIsInstance<InitiativeDecision.Dropped>().filter { it.id == id }.map { it.reason }

    @Test
    fun `IR-D4 an item held by the gap expires at its own time and is not spoken late`() = runTest {
        val h = P13EngineHarness()
        h.startDrive()
        h.engine.submit(h.leave("first"))
        h.pump()
        h.engine.submit(h.leave("second"))
        assertNull(h.engine.tick())

        h.now += InitiativeEngine.LEAVE_TIME_TTL_MS
        assertNull(h.engine.tick())
        assertEquals(listOf("expired"), h.engine.dropReasons("second"))

        h.now += 5 * 60_000L
        h.pump()
        assertEquals(listOf("first"), h.deliverer.deliveredIds())
    }

    @Test
    fun `IR-D4 the due alert replaces the held lead of the same event`() = runTest {
        val h = P13EngineHarness()
        h.startDrive()
        h.engine.submit(h.leave("first"))
        h.pump()
        val expiry = h.now + 20 * 60_000L
        h.engine.submit(h.leave("lead", alert = "event-b", expiresAtMs = expiry))
        assertNull(h.engine.tick())

        h.engine.submit(h.leave("due", alert = "event-b", expiresAtMs = expiry))
        h.now += 10 * 60_000L
        h.pump()

        assertEquals(listOf("first", "due"), h.deliverer.deliveredIds())
        assertEquals(listOf("replaced"), h.engine.dropReasons("lead"))
    }

    @Test
    fun `break and destination weather queued before another alert outlive the gap`() = runTest {
        for (kind in listOf(InitiativeKind.BREAK, InitiativeKind.DESTINATION_WEATHER)) {
            val h = P13EngineHarness()
            h.startDrive()
            h.engine.submit(
                Initiative(
                    id = "later", kind = kind, text = "text-later",
                    priority = InitiativePriority.P2, createdAtMs = h.now,
                ),
            )
            h.engine.submit(h.leave("first"))
            assertEquals("first", h.engine.tick()?.id)
            assertNull(h.engine.tick())

            h.now += 10 * 60_000L
            assertEquals(kind.name, "later", h.engine.tick()?.id)
        }
    }

    @Test
    fun `IR-D9 arrival drops pending destination weather`() = runTest {
        val h = P13EngineHarness()
        h.startDrive()
        h.engine.submit(
            Initiative(
                id = "weather", kind = InitiativeKind.DESTINATION_WEATHER, text = "text-weather",
                priority = InitiativePriority.P2, createdAtMs = h.now,
            ),
        )
        h.engine.onSignalEvent(CarSignalEvent.Arrival(h.now, afterRoute = true))

        assertTrue(h.engine.pendingSnapshot().isEmpty())
        assertEquals(listOf("arrived"), h.engine.dropReasons("weather"))
    }

    // ---------------------------------------------------------------- clocks (IR-D5, IR-L15)

    /** An engine whose phone clock [wall] and monotonic clock [mono] move independently. */
    private class SplitClockHarness {
        var wall = 1_800_000_000_000L
        var mono = 5_000L
        var holds = InitiativeHoldInputs()
        val signals = FakeCarSignals().apply { powered(wall) }
        val deliverer = RecordingDeliverer()
        val engine = InitiativeEngine(
            deliverer = deliverer,
            trace = TurnTrace(ActionOrigin.SYSTEM) { wall },
            clock = { wall },
            gapMs = { 0L },
            holdInputs = { holds },
            signals = signals,
            elapsedClock = { mono },
        )

        fun p2(id: String, expiresAtMs: Long? = null) = Initiative(
            id = id,
            kind = InitiativeKind.BRIEFING,
            text = "text-$id",
            priority = InitiativePriority.P2,
            createdAtMs = wall,
            expiresAtMs = expiresAtMs,
        )
    }

    @Test
    fun `IR-D5 a phone clock stepping back does not stretch the voice hold`() = runTest {
        val h = SplitClockHarness()
        h.engine.submit(h.p2("item"))
        h.holds = InitiativeHoldInputs(voiceSessionActive = true)
        assertNull(h.engine.tick())
        h.holds = InitiativeHoldInputs()
        assertNull(h.engine.tick())

        h.wall -= 10 * 60_000L
        h.mono += 2_001L

        assertEquals("item", h.engine.tick()?.id)
    }

    @Test
    fun `IR-D5 expiry runs on elapsed time whichever way the phone clock jumps`() = runTest {
        val forward = SplitClockHarness()
        forward.engine.submit(forward.p2("kept", expiresAtMs = forward.wall + 5 * 60_000L))
        forward.wall += 10 * 60_000L
        forward.mono += 1_000L
        assertEquals("kept", forward.engine.tick()?.id)

        val back = SplitClockHarness()
        back.engine.submit(back.p2("old", expiresAtMs = back.wall + 5 * 60_000L))
        back.wall -= 10 * 60_000L
        back.mono += 5 * 60_000L
        assertNull(back.engine.tick())
        assertTrue(back.engine.pendingSnapshot().isEmpty())
    }

    @Test
    fun `IR-L15 deferUntil is compared with the elapsed clock`() = runTest {
        val h = SplitClockHarness()
        h.engine.submit(h.p2("paused").copy(deferUntilElapsedMs = h.mono + 60_000L))
        assertNull(h.engine.tick())

        h.mono += 60_000L

        assertEquals("paused", h.engine.tick()?.id)
    }

    // ---------------------------------------------------------------- IR-L6, IR-L8, IR-L10

    @Test
    fun `IR-L6 a cancel during the hand-off keeps the delivered result`() = runTest {
        val h = EngineHarness()
        h.deliverer.onDeliver = { h.engine.cancelRunningSystemTurn("driver_input") }
        h.engine.submit(h.p2("spoken"))

        assertEquals("spoken", h.engine.tick()?.id)

        assertTrue("spoken once, never queued again", h.engine.pendingSnapshot().isEmpty())
        assertTrue(
            h.engine.diagnostics.snapshot().filterIsInstance<InitiativeDecision.Delivered>()
                .any { it.id == "spoken" },
        )
    }

    @Test
    fun `IR-L8 nothing is spoken or shown while the car is powering off`() = runTest {
        val h = EngineHarness()
        h.holds = InitiativeHoldInputs(poweringOff = true)
        h.engine.submit(h.p1("rem").copy(card = InfoCard(id = "k-rem", title = "Reminder")))

        assertNull(h.engine.tick())

        assertTrue(h.deliverer.delivered.isEmpty())
        assertTrue(h.deliverer.heldCards.isEmpty())
        assertTrue(
            h.engine.diagnostics.snapshot().filterIsInstance<InitiativeDecision.Held>()
                .any { it.id == "rem" && it.reason == "car_off" },
        )
    }

    @Test
    fun `a parking item is spoken in the ten seconds after switching off and held after that`() = runTest {
        val ignition = FakeIgnitionSource().source
        // READY for 5 s, then the power goes straight from 2 to 0.
        ignition.onTick(fakeDiPars(powerState = 2, gear = 1), measuredAtElapsedMs = 1_000L, wallMs = 1_000L)
        ignition.onTick(fakeDiPars(powerState = 2, gear = 1), measuredAtElapsedMs = 6_000L, wallMs = 6_000L)
        ignition.onTick(fakeDiPars(powerState = 0, gear = 1), measuredAtElapsedMs = 7_000L, wallMs = 7_000L)
        assertTrue("the off hold is running", ignition.isPoweringOff())

        val h = EngineHarness()
        h.holds = InitiativeHoldInputs(poweringOff = ignition.isPoweringOff())
        h.engine.submit(h.p1("ordinary"))
        h.engine.submit(h.p1("park").copy(belongsToParking = true))

        assertEquals("park", h.engine.tick()?.id)
        assertNull("an ordinary item stays held", h.engine.tick())

        h.engine.submit(h.p1("park-late").copy(belongsToParking = true))
        h.now += 10_001L
        assertNull("the driver may be gone", h.engine.tick())
        assertEquals(listOf("ordinary", "park-late"), h.engine.pendingSnapshot().map { it.id }.sorted())
    }

    @Test
    fun `IR-L10 hold inputs are not sampled while the queue is empty`() = runTest {
        var samples = 0
        val engine = InitiativeEngine(
            deliverer = RecordingDeliverer(),
            clock = { 1_000_000L },
            holdInputs = {
                samples++
                InitiativeHoldInputs(callActive = true)
            },
        )

        assertNull(engine.tick())
        assertEquals(0, samples)

        engine.submit(Initiative(id = "rem", kind = InitiativeKind.REMINDER, text = "t", createdAtMs = 1L))
        assertNull(engine.tick())
        assertTrue(samples > 0)
    }

    // ---------------------------------------------------------------- MW-D3, MW-D4

    @Test
    fun `MW-D3 isStillValid runs without the engine lock in tick and revalidate`() = runTest {
        val h = EngineHarness()
        h.holds = InitiativeHoldInputs(callActive = true)
        val lockFree = mutableListOf<Boolean>()
        h.engine.submit(
            h.p1("guarded").copy(
                isStillValid = {
                    val other = Thread { h.engine.pendingSnapshot() }
                    other.start()
                    other.join(5_000L)
                    lockFree += !other.isAlive
                    true
                },
            ),
        )

        h.engine.tick()
        h.engine.revalidate()

        assertEquals(listOf(true, true), lockFree)
    }

    @Test
    fun `MW-D4 a held P1 item ends at the deadline its producer set`() = runTest {
        val h = EngineHarness()
        h.holds = InitiativeHoldInputs(callActive = true)
        h.engine.submit(h.p1("ringing").copy(expiresAtMs = h.now + 30_000L))
        assertNull(h.engine.tick())

        h.now += 30_000L
        h.holds = InitiativeHoldInputs()
        assertNull(h.engine.tick())

        assertTrue(h.engine.pendingSnapshot().isEmpty())
        assertEquals(listOf("expired"), h.engine.dropReasons("ringing"))
    }

    // ---------------------------------------------------------------- IR-L14

    /** Delivers a reminder with a card through the production deliverer and drains its speech. */
    private fun deliverReminderWithCard() {
        val deliverer = SystemTurnDeliverer(
            engine = harness.engine,
            stage = harness.stage,
            voiceBridge = harness.bridge,
        )
        val result = harness.scope.async {
            deliverer.deliver(
                Initiative(
                    id = "rem-l14",
                    kind = InitiativeKind.REMINDER,
                    text = "Stretch your legs",
                    createdAtMs = harness.mono.nowMs(),
                    card = InfoCard(id = "k-reminder", title = "Reminder"),
                ),
                TurnTrace(ActionOrigin.SYSTEM) { harness.mono.nowMs() },
                InitiativeDeliveryOptions(speak = true),
            )
        }
        P2Harness.awaitTrue { result.isCompleted }
        assertTrue(runBlocking { result.await() }.delivered)
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
    }

    @Test
    fun `IR-L14 a reminder speaks without its card while a confirmation is visible`() {
        cardsOnCallQuestion()

        deliverReminderWithCard()

        assertTrue(harness.speech.allTexts().any { it.contains("Stretch your legs") })
        assertFalse(harness.surface.shownCards.any { it.id == "k-reminder" })
    }

    @Test
    fun `IR-L14 the same delivery shows its card when no question is open`() {
        deliverReminderWithCard()

        assertTrue(harness.surface.shownCards.any { it.id == "k-reminder" })
    }

    // ---------------------------------------------------------------- HAR-13

    @Test
    fun `HAR-13 decisions log submitted held delivered and dropped with reasons and no content`() =
        runTest {
            val h = EngineHarness()
            val secret = "SECRET-MESSAGE-TEXT"

            h.engine.submit(h.p2("done", text = secret))
            assertEquals("done", h.engine.tick()?.id)

            h.holds = InitiativeHoldInputs(callActive = true)
            h.engine.submit(h.p1("held", text = secret))
            assertNull(h.engine.tick())
            h.holds = InitiativeHoldInputs()

            val expired = h.p2("expired", text = secret).copy(expiresAtMs = h.now - 1L)
            assertFalse("an already-expired P2 is rejected at submit", h.engine.submit(expired))

            val decisions = h.engine.diagnostics.snapshot()
            assertTrue(
                decisions.filterIsInstance<InitiativeDecision.Submitted>().map { it.id }
                    .containsAll(listOf("done", "held", "expired")),
            )
            assertTrue(
                decisions.filterIsInstance<InitiativeDecision.Delivered>().any { it.id == "done" },
            )
            assertTrue(
                decisions.filterIsInstance<InitiativeDecision.Held>()
                    .any { it.id == "held" && it.reason == "call" },
            )
            assertTrue(
                decisions.filterIsInstance<InitiativeDecision.Dropped>()
                    .any { it.id == "expired" && it.reason == "expired" },
            )
            assertTrue(
                "decisions are content-free: no spoken text anywhere in the log",
                decisions.none { it.toString().contains(secret) },
            )
        }

    @Test
    fun `HAR-13 decisions log is bounded and evicts the oldest entries`() {
        val diagnostics = InitiativeDiagnostics(maxEntries = 3)
        repeat(5) { index ->
            diagnostics.record(
                InitiativeDecision.Submitted(id = "id-$index", kind = "reminder", atMs = index.toLong()),
            )
        }
        assertEquals(
            listOf("id-2", "id-3", "id-4"),
            diagnostics.snapshot().map { it.id },
        )
    }
}
