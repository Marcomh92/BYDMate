package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.cards.CardAction
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.LiveContext
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.ReplyStyle
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.core.toActionOrigin
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeStageHandle
import com.bydmate.app.assistant.testkit.FakeStageSpeech
import com.bydmate.app.assistant.testkit.RecordingDialer
import com.bydmate.app.assistant.testkit.RecordingListening
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
/** Shared-testkit scheduler under the name these scenarios use. */
private typealias VirtualScheduler = VirtualStageScheduler

/** Shared-testkit speech handle under the name these scenarios use. */
private typealias FakeHandle = FakeStageHandle

/**
 * P2-U2: [Stage] timelines under virtual time (Section 4.10) plus the speech, listening and
 * progress policies it composes.
 *
 * Adversary angles: a card shown before its anchor's audio, a countdown that starts at show
 * instead of audio end, a stall fallback that never fires (or fires for TURN_END), a wait cue
 * twice or for a typed turn, a stale turn token overwriting the live timeline, superseded
 * staged cards leaking onto the surface, interruptions that queue the wrong event line, and
 * the cards-off paths speaking what must stay silent (and vice versa).
 */
@Suppress("TooManyFunctions", "LargeClass") // one timeline scenario per test; fakes live here
class StageTest {

    // --- Fakes ---

    // Fakes are the shared testkit ones (P2Harness), aliased to the names these
    // scenarios were written against; RecordingListening/RecordingDialer moved to
    // the testkit as-is. See the typealiases at the top of this file.
    // --- Fixture ---

    private inner class Fixture(
        phrases: PhraseCatalog = PhraseCatalog(),
    ) {
        val mono = FakeClock(startMs = 0L)
        val wall = FakeClock(startMs = WALL_EPOCH_MS)
        val scheduler = VirtualScheduler(mono)
        val speech = FakeStageSpeech()
        val surface = FakeCardSurface()
        val transcript = RecordingTranscript()
        val listening = RecordingListening()
        val dialer = RecordingDialer()
        val surfaceEvents: MutableList<SurfaceEvent> = ArrayList()
        val replyPresentations: MutableList<ReplyPresentation> = ArrayList()
        var movingKmh: Int = 0
        val settings: AssistantSettings = AssistantSettings(FakeSharedPreferences()).also {
            it.setVoiceLanguage(VoiceLanguage.EN)
        }
        val stage: Stage = Stage(
            settings = settings,
            speech = speech,
            cardSurface = surface,
            scheduler = scheduler,
            transcript = transcript,
            listeningOutput = listening,
            callDialer = dialer,
            phrases = phrases,
            onSurfaceEvent = { event -> surfaceEvents += event },
            onReplyPresented = { event -> replyPresentations += event },
            liveContext = LiveContextProvider { LiveContext(movingKmh = movingKmh.takeIf { it > 0 }) },
            clock = mono::nowMs,
            wallClock = wall::nowMs,
        )

        /** A completed output; only the fields a scenario varies are parameters. */
        @Suppress("LongParameterList") // test builder: each parameter maps 1:1 to a TurnOutput field
        fun output(
            origin: TurnOrigin = TurnOrigin.VOICE,
            turnId: Long = 1L,
            finalReply: String? = "Done.",
            surfaces: List<SurfaceRequest> = emptyList(),
            listening: ListeningHint = ListeningHint.STATEMENT,
            startedCall: Boolean = false,
            callAnnouncement: CallAnnouncement? = null,
            pendingDial: DialRequest? = null,
            endConversation: Boolean = false,
        ): TurnOutput {
            val trace = TurnTrace(origin.toActionOrigin(), turnId).apply { turnStarted() }
            return TurnOutput(
                origin = origin,
                turnId = turnId,
                outcome = TurnOutcome.COMPLETED,
                finalReply = finalReply,
                failure = null,
                surfaces = surfaces,
                cardStager = null,
                confirmationProposals = emptyList(),
                toolOutcomes = emptyList(),
                events = emptyList(),
                suggestedEvents = emptyList(),
                endsTurn = startedCall,
                startedCall = startedCall,
                callAnnouncement = callAnnouncement,
                pendingDial = pendingDial,
                endConversation = endConversation,
                listening = listening,
                capabilityScope = null,
                trace = trace,
            )
        }

        /** Runs one VOICE turn carrying [out] to its speech drain. */
        fun runToDrain(out: TurnOutput) {
            val token = stage.onTurnStarted(out.origin)
            stage.onTurnOutput(out, turnToken = token)
            val handle = speech.handles.last()
            handle.fireStart(0)
            handle.fireEnd(0)
            handle.fireDrained()
        }

        /** Advances the virtual clock and the wall base together. */
        fun advance(deltaMs: Long) {
            wall.advance(deltaMs)
            scheduler.advance(deltaMs)
        }
    }

    private fun entityCard(id: String = "k1"): EntityCard = EntityCard(
        id = id,
        subject = EntityCardSubject.PLACE,
        ref = EntityRef.of(EntityKind.PLACE, 1),
        title = "Albert Heijn Damrak",
        buttons = listOf(
            EntityCardButton("Navigate", CardAction.Navigate(EntityRef.of(EntityKind.PLACE, 1))),
        ),
    )

    private fun listCard(id: String = "k1", rows: Int = 3): ListCard = ListCard(
        id = id,
        title = "Which one?",
        rows = (1..rows).map { ordinal ->
            ListCardRow.Ref(ordinal, EntityRef.of(EntityKind.PLACE, ordinal), "Place $ordinal")
        },
    )

    private fun confirmationCard(id: String = "k1"): ConfirmationCard = ConfirmationCard(
        id = id,
        title = "Call Anna de Vries?",
        targetLine = "Anna de Vries",
        buttons = listOf(
            ConfirmationCardButton("Call", ConfirmationAction.Confirm()),
            ConfirmationCardButton("Cancel", ConfirmationAction.Cancel),
        ),
        action = SensitiveActionKind.CALL,
        target = ActionTarget.Entity(EntityRef.of(EntityKind.CONTACT, 1)),
    )

    private fun shownIds(f: Fixture): List<String> = f.surface.shown.map { it.first }

    private fun hiddenIds(f: Fixture): List<String> = f.surface.hidden.map { it.first }

    // --- Speech policy ---

    @Test
    fun `speech policy speaks the final reply and stays silent without one`() {
        val f = Fixture()
        val policy = SpeechPolicy(PhraseCatalog())
        val withReply = policy.plan(f.output(finalReply = "All done."), VoiceLanguage.EN, ReplyStyle.NORMAL, announceCalls = true, moving = false)
        assertTrue(withReply is TurnSpeechPlan.Reply)
        assertEquals("All done.", (withReply as TurnSpeechPlan.Reply).reply.spoken)
        // A response that called a non-final tool carries no final reply: nothing is spoken.
        val silent = policy.plan(f.output(finalReply = null), VoiceLanguage.EN, ReplyStyle.NORMAL, announceCalls = true, moving = false)
        assertEquals(TurnSpeechPlan.Silent, silent)
    }

    @Test
    fun `length backstop keeps 3 sentences while moving in Brief and logs the trim`() {
        val f = Fixture()
        val policy = SpeechPolicy(PhraseCatalog())
        val reply = "One sentence here. Two sentence here. Three sentence here. Four sentence here."
        val output = f.output(finalReply = reply)
        val plan = policy.plan(output, VoiceLanguage.EN, ReplyStyle.BRIEF, announceCalls = true, moving = true) as TurnSpeechPlan.Reply

        assertEquals("One sentence here. Two sentence here. Three sentence here.", plan.reply.spoken)
        assertEquals(reply, plan.reply.displayed)
        assertEquals(1, output.trace.lengthTrims.size)
        assertEquals("brief reply while moving: kept 3 sentences", output.trace.lengthTrims.single().reason)
    }

    @Test
    fun `length backstop keeps 60 words of one long sentence`() {
        val f = Fixture()
        val policy = SpeechPolicy(PhraseCatalog())
        val reply = (1..70).joinToString(" ") { "word$it" } + "."
        val plan = policy.plan(f.output(finalReply = reply), VoiceLanguage.EN, ReplyStyle.BRIEF, announceCalls = true, moving = true) as TurnSpeechPlan.Reply

        assertEquals(60, plan.reply.spoken.split(" ").size)
        assertEquals("brief reply while moving: kept 60 words", plan.reply.trim?.reason)
        assertEquals(reply, plan.reply.displayed)
    }

    @Test
    fun `length backstop needs Brief and a moving car`() {
        val f = Fixture()
        val policy = SpeechPolicy(PhraseCatalog())
        val reply = "One sentence here. Two sentence here. Three sentence here. Four sentence here."
        val parked = policy.replyForSpeech(reply, ReplyStyle.BRIEF, moving = false)
        val normal = policy.replyForSpeech(reply, ReplyStyle.NORMAL, moving = true)

        assertEquals(reply, parked.spoken)
        assertEquals(null, parked.trim)
        assertEquals(reply, normal.spoken)
        assertEquals(null, normal.trim)
    }

    @Test
    fun `a typed turn is displayed in full with no trim recorded`() {
        val f = Fixture()
        val policy = SpeechPolicy(PhraseCatalog())
        val reply = "One sentence here. Two sentence here. Three sentence here. Four sentence here."
        val output = f.output(origin = TurnOrigin.TYPED, finalReply = reply)
        val plan = policy.plan(output, VoiceLanguage.EN, ReplyStyle.BRIEF, announceCalls = true, moving = true) as TurnSpeechPlan.Reply

        assertEquals(reply, plan.reply.spoken)
        assertTrue(output.trace.lengthTrims.isEmpty())
    }

    // --- Listening and progress policies ---

    @Test
    fun `listening plan matrix follows hint card and follow-up setting`() {
        val policy = ListeningPolicy()
        assertEquals(ListeningPlan.Close, policy.plan(ListeningHint.CLOSE_AFTER_SPEECH, null, 8))
        assertEquals(
            ListeningPlan.Listen(ListeningMode.CARD, 30_000L),
            policy.plan(ListeningHint.STATEMENT, com.bydmate.app.assistant.core.VisibleCardKind.LIST, 8),
        )
        assertEquals(
            ListeningPlan.Listen(ListeningMode.CARD, 30_000L),
            policy.plan(ListeningHint.QUESTION, com.bydmate.app.assistant.core.VisibleCardKind.CONFIRMATION, 0),
        )
        assertEquals(
            ListeningPlan.Listen(ListeningMode.QUESTION, 15_000L),
            policy.plan(ListeningHint.QUESTION, null, 8),
        )
        assertEquals(ListeningPlan.Close, policy.plan(ListeningHint.STATEMENT, null, 0))
        assertEquals(
            ListeningPlan.Listen(ListeningMode.FOLLOW_UP, 8_000L),
            policy.plan(ListeningHint.STATEMENT, null, 8),
        )
        assertEquals(
            ListeningPlan.Listen(ListeningMode.FOLLOW_UP, AssistantBudgets.MAX_LISTEN_MS),
            policy.plan(ListeningHint.STATEMENT, null, 99),
        )
    }

    @Test
    fun `wait cue delay is 2_5s for voice and never for typed or disabled`() {
        val policy = ProgressPolicy()
        assertEquals(2_500L, policy.waitCueDelay(TurnOrigin.VOICE, enabled = true))
        assertEquals(null, policy.waitCueDelay(TurnOrigin.TYPED, enabled = true))
        assertEquals(null, policy.waitCueDelay(TurnOrigin.AUTOMATION, enabled = true))
        assertEquals(null, policy.waitCueDelay(TurnOrigin.VOICE, enabled = false))
        assertEquals(4_000L, policy.stallFallbackDelay())
    }

    // --- Anchors and show timing ---

    @Test
    fun `final-reply card shows at audio start and its countdown starts at audio end`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        val accepted = f.stage.onTurnOutput(
            f.output(
                finalReply = "Here it is.",
                surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY)),
            ),
            turnToken = token,
        )
        assertTrue(accepted)
        assertTrue("no card before the anchor audio, shown=${shownIds(f)}", f.surface.shown.isEmpty())
        assertTrue(f.transcript.replyLines.isEmpty())

        f.speech.lastHandle().fireStart(0)
        assertEquals(listOf("k1"), shownIds(f))
        assertEquals(listOf("Here it is."), f.transcript.replyLines)
        assertFalse("countdown must wait for the audio end", f.surface.shown.single().second.counting)

        f.advance(20_000)
        assertEquals(listOf("k1"), shownIds(f))
        assertTrue(f.surface.hidden.isEmpty())

        f.speech.lastHandle().fireEnd(0)
        assertTrue(f.surface.countdowns.last().second.counting)
        f.advance(14_999)
        assertTrue(f.surface.hidden.isEmpty())
        f.advance(1)
        assertEquals(listOf(CardHideReason.EXPIRED to "k1"), f.surface.hidden.map { it.second to it.first })
        assertNull(f.stage.visibleCard())
        // An entity card expires silently: no model-facing event line.
        assertTrue(f.stage.drainEvents().isEmpty())
    }

    @Test
    fun `next-message anchor shows at reply start and turn-end anchor only at drain`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                finalReply = "Pick one.",
                surfaces = listOf(
                    SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.NEXT_MESSAGE),
                    SurfaceRequest.Show(listCard("k2"), SurfaceAnchor.TURN_END),
                ),
            ),
            turnToken = token,
        )
        val handle = f.speech.lastHandle()
        handle.fireStart(0)
        assertEquals(listOf("k1"), shownIds(f))

        handle.fireEnd(0)
        handle.fireDrained()
        assertEquals(listOf("k1", "k2"), shownIds(f))
        assertEquals(listOf("k1" to CardHideReason.REPLACED), f.surface.hidden)
        val shownEvent = f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().last()
        assertEquals("k1", shownEvent.replaces)
    }

    @Test
    fun `stall fallback shows the anchored card after 4s when audio never starts`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )
        f.advance(3_999)
        assertTrue(f.surface.shown.isEmpty())
        f.advance(1)
        assertEquals(listOf("k1"), shownIds(f))
        assertTrue("stall-shown cards count down from show time", f.surface.shown.single().second.counting)

        f.advance(15_000)
        assertEquals(listOf("k1"), hiddenIds(f))
    }

    @Test
    fun `tts off displays the reply and shows the card counting at once`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        val accepted = f.stage.onTurnOutput(
            f.output(
                finalReply = "Displayed reply.",
                surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY)),
            ),
            turnToken = token,
        )
        assertTrue(accepted)
        assertEquals(listOf("Displayed reply."), f.transcript.replyLines)
        assertEquals(listOf("k1"), shownIds(f))
        assertTrue(f.surface.shown.single().second.counting)
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L)), f.listening.outputs)
    }

    @Test
    fun `typed turns speak nothing show cards displayed and get no wait cue`() {
        val f = Fixture()
        f.movingKmh = 50
        f.settings.setReplyStyle(ReplyStyle.BRIEF)
        val token = f.stage.onTurnStarted(TurnOrigin.TYPED)
        f.advance(10_000)
        assertTrue("typed turns get no wait cue batch", f.speech.handles.isEmpty())

        val reply = "One sentence here. Two sentence here. Three sentence here. Four sentence here."
        val output = f.output(
            origin = TurnOrigin.TYPED,
            finalReply = reply,
            surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY)),
        )
        assertTrue(f.stage.onTurnOutput(output, turnToken = token))
        assertTrue(f.speech.handles.isEmpty())
        assertEquals(listOf(reply), f.transcript.replyLines)
        assertEquals(listOf("k1"), shownIds(f))
        assertTrue(output.trace.lengthTrims.isEmpty())
    }

    @Test
    fun `a stale turn token output is ignored entirely`() {
        val f = Fixture()
        val stale = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnStarted(TurnOrigin.VOICE)

        val accepted = f.stage.onTurnOutput(
            f.output(finalReply = "Stale reply.", surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY))),
            turnToken = stale,
        )
        assertFalse(accepted)
        assertTrue(f.speech.handles.isEmpty())
        assertTrue(f.transcript.replyLines.isEmpty())
        assertTrue(f.surface.shown.isEmpty())
    }

    // --- Wait cue ---

    @Test
    fun `wait cue plays once after 2_5s of silence in a voice turn`() {
        val f = Fixture()
        f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.advance(2_499)
        assertTrue(f.speech.handles.isEmpty())
        f.advance(1)
        assertEquals(1, f.speech.handles.size)
        val cueText = f.speech.lastHandle().spokenTexts().single()
        assertEquals(com.bydmate.app.voice.VoiceOverlayText.stageWaitCue(VoiceLanguage.EN), cueText)

        f.advance(20_000)
        assertEquals("at most one wait cue per turn", 1, f.speech.handles.size)
    }

    @Test
    fun `wait cue setting off keeps the turn silent`() {
        val f = Fixture()
        f.settings.setWaitCueEnabled(false)
        f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.advance(20_000)
        assertTrue(f.speech.handles.isEmpty())
    }

    @Test
    fun `an output arriving before 2_5s cancels the wait cue`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.advance(2_000)
        assertTrue(f.stage.onTurnOutput(f.output(finalReply = "Quick answer."), turnToken = token))
        f.advance(10_000)
        val allTexts = f.speech.handles.flatMap { it.spokenTexts() }
        assertEquals(listOf("Quick answer."), allTexts)
    }

    // --- Card time and ring pause ---

    @Test
    fun `card time comes from settings with lists getting 10s more`() {
        val f = Fixture()
        f.settings.setCardSeconds(10)
        f.speech.enabled = false
        val first = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(f.output(surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY))), turnToken = first)
        assertEquals(10_000L, f.surface.shown.single().second.totalMs)

        val second = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(turnId = 2L, surfaces = listOf(SurfaceRequest.Show(listCard("k2"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = second,
        )
        assertEquals(20_000L, f.surface.shown.last().second.totalMs)
    }

    @Test
    fun `the countdown ring pauses while the driver speaks`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(f.output(surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY))), turnToken = token)
        f.advance(5_000)

        f.stage.onDriverSpeaking(true)
        assertTrue(f.surface.countdowns.last().second.paused)
        assertEquals(10_000L, f.surface.countdowns.last().second.remainingMs)
        f.advance(60_000)
        assertTrue("paused ring must not expire the card", f.surface.hidden.isEmpty())

        f.stage.onDriverSpeaking(false)
        assertFalse(f.surface.countdowns.last().second.paused)
        f.advance(9_999)
        assertTrue(f.surface.hidden.isEmpty())
        f.advance(1)
        assertEquals(listOf("k1"), hiddenIds(f))
    }

    // --- Driver pause, image viewer, action close ---

    /** Shows [card] with speech off (counting at once) and returns the fixture. */
    private fun countingCard(card: com.bydmate.app.assistant.cards.CardSpec = entityCard()): Fixture {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(f.output(surfaces = listOf(SurfaceRequest.Show(card, SurfaceAnchor.FINAL_REPLY))), turnToken = token)
        return f
    }

    private fun ring(f: Fixture): CardCountdown = f.surface.countdowns.last().second

    @Test
    fun `driver pause outlives interrupt, another turn and driver speech and resumes the remaining time`() {
        val f = countingCard()
        f.advance(5_000)

        f.stage.setDriverPause("k1", true)
        assertTrue(ring(f).paused)
        assertTrue(ring(f).pausedByDriver)
        f.advance(60_000)

        f.stage.interrupt()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(f.output(turnId = 2L), turnToken = token)
        f.stage.onDriverSpeaking(true)
        f.stage.onDriverSpeaking(false)
        f.advance(60_000)
        assertTrue("a paused card never expires", f.surface.hidden.isEmpty())
        assertTrue(ring(f).pausedByDriver)

        f.stage.setDriverPause("k1", false)
        assertFalse(ring(f).paused)
        assertFalse(ring(f).pausedByDriver)
        assertEquals(10_000L, ring(f).remainingMs)
        f.advance(9_999)
        assertTrue(f.surface.hidden.isEmpty())
        f.advance(1)
        assertEquals(listOf("k1" to CardHideReason.EXPIRED), f.surface.hidden.toList())
    }

    @Test
    fun `image viewer and driver toggle hold independently and only the toggle marks pausedByDriver`() {
        val f = countingCard()

        f.stage.onDriverSpeaking(true)
        assertFalse("speech is not the driver's toggle", ring(f).pausedByDriver)
        f.stage.onDriverSpeaking(false)

        f.stage.setImageViewerOpen("k1", true)
        assertTrue(ring(f).paused)
        assertFalse(ring(f).pausedByDriver)

        f.stage.setDriverPause("k1", true)
        f.stage.setImageViewerOpen("k1", false)
        assertTrue("closing the viewer keeps the driver's pause", ring(f).paused)

        f.stage.setImageViewerOpen("k1", true)
        f.stage.setDriverPause("k1", false)
        assertTrue("releasing the toggle keeps the viewer's hold", ring(f).paused)
        assertFalse(ring(f).pausedByDriver)
        f.advance(60_000)
        assertTrue(f.surface.hidden.isEmpty())

        f.stage.setImageViewerOpen("k1", false)
        assertFalse(ring(f).paused)
        f.advance(15_000)
        assertEquals(listOf("k1"), hiddenIds(f))
    }

    @Test
    fun `a pause set before the audio ends survives the countdown start`() {
        val f = Fixture()
        showFinalReply(f, entityCard())

        f.stage.setDriverPause("k1", true)
        f.speech.lastHandle().fireEnd(0)
        f.advance(60_000)

        assertTrue(f.surface.hidden.isEmpty())
        assertTrue(ring(f).counting)
        assertTrue(ring(f).pausedByDriver)
        f.stage.setDriverPause("k1", false)
        f.advance(14_999)
        assertTrue(f.surface.hidden.isEmpty())
        f.advance(1)
        assertEquals(listOf("k1"), hiddenIds(f))
    }

    @Test
    fun `a pause on a still pending card holds after it attaches`() {
        val f = Fixture()
        f.surface.deferAttach = true
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(f.output(surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY))), turnToken = token)

        f.stage.setDriverPause("k1", true)
        f.surface.fireAttached("k1")
        f.advance(60_000)

        assertEquals("k1", f.stage.visibleCard()?.id)
        assertTrue(ring(f).pausedByDriver)
    }

    @Test
    fun `the pause ends with its card and a stale toggle does not hold the replacement`() {
        val f = countingCard()
        f.stage.setDriverPause("k1", true)

        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(turnId = 2L, surfaces = listOf(SurfaceRequest.Show(entityCard("k2"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )
        f.stage.setDriverPause("k1", true)

        assertFalse(ring(f).paused)
        assertFalse(ring(f).pausedByDriver)
        f.advance(15_000)
        assertEquals(listOf("k1" to CardHideReason.REPLACED, "k2" to CardHideReason.EXPIRED), f.surface.hidden.toList())
    }

    @Test
    fun `a confirmation card ignores the pause toggle`() {
        val f = countingCard(directConfirmationCard("k9"))

        f.stage.setDriverPause("k9", true)

        assertFalse(f.surface.countdowns.any { it.second.paused || it.second.pausedByDriver })
        f.advance(CARD_WAIT_MS)
        assertEquals(listOf("k9" to CardHideReason.EXPIRED), f.surface.hidden.toList())
    }

    @Test
    fun `a card held once suspends idle expiry even after it resumed, until it is gone`() {
        val holds: Map<String, (Stage, Boolean) -> Unit> = mapOf(
            "driver pause" to { stage, on -> stage.setDriverPause("k1", on) },
            "image viewer" to { stage, on -> stage.setImageViewerOpen("k1", on) },
        )
        for ((name, hold) in holds) {
            val f = countingCard()
            assertFalse("$name: an entity card never held", f.stage.isIdleExpirySuspended())

            hold(f.stage, true)
            assertTrue("$name: held", f.stage.isIdleExpirySuspended())
            hold(f.stage, false)
            assertTrue("$name: resumed", f.stage.isIdleExpirySuspended())

            f.advance(15_000)
            assertNull(name, f.stage.visibleCard())
            assertFalse("$name: the card is gone", f.stage.isIdleExpirySuspended())
        }
    }

    @Test
    fun `an info card never held does not suspend idle expiry`() {
        val f = countingCard(com.bydmate.app.assistant.cards.InfoCard("k1", "Battery"))

        assertEquals("k1", f.stage.visibleCard()?.id)
        assertFalse(f.stage.isIdleExpirySuspended())
    }

    @Test
    fun `session end keeps a list the driver paused`() {
        val f = countingCard(listCard())
        f.stage.setDriverPause("k1", true)

        f.stage.onSessionEnded()
        f.advance(60_000)

        assertEquals("k1", f.stage.visibleCard()?.id)
        assertTrue(f.surface.hidden.isEmpty())
        assertTrue(f.stage.drainEvents().isEmpty())
    }

    @Test
    fun `session end closes a resumed list and a confirmation with a pause toggle`() {
        val resumed = countingCard(listCard())
        resumed.stage.setDriverPause("k1", true)
        resumed.stage.setDriverPause("k1", false)
        val confirmation = countingCard(directConfirmationCard("k9"))
        confirmation.stage.setDriverPause("k9", true)

        resumed.stage.onSessionEnded()
        confirmation.stage.onSessionEnded()

        assertEquals(listOf("k1" to CardHideReason.SESSION_ENDED), resumed.surface.hidden.toList())
        assertEquals(listOf("k9" to CardHideReason.SESSION_ENDED), confirmation.surface.hidden.toList())
    }

    @Test
    fun `closeForTappedAction hides as ACTION with no Close and no event line`() {
        val f = Fixture()
        f.runToDrain(
            f.output(
                listening = ListeningHint.QUESTION,
                surfaces = listOf(SurfaceRequest.Show(listCard("k1"), SurfaceAnchor.FINAL_REPLY)),
            ),
        )
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS)), f.listening.outputs.toList())

        assertTrue(f.stage.closeForTappedAction("k1"))
        assertFalse(f.stage.closeForTappedAction("k1"))
        f.advance(60_000)

        assertEquals(listOf("k1" to CardHideReason.ACTION), f.surface.hidden.toList())
        assertFalse(f.listening.outputs.any { it is ListeningOutput.Close })
        assertTrue(f.stage.drainEvents().isEmpty())
    }

    @Test
    fun `closeForAction drops the pending candidate with the visible card and queues one event`() {
        val f = countingCard()
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(turnId = 2L, surfaces = listOf(SurfaceRequest.Show(listCard("k2"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )

        f.stage.closeForAction()
        f.surface.redeliverAttached("k2")

        assertNull(f.stage.visibleCard())
        assertEquals(listOf("k2" to CardHideReason.ACTION, "k1" to CardHideReason.ACTION), f.surface.hidden.toList())
        assertEquals(listOf("card k1 (entity) closed for the action"), f.stage.drainEvents().map { it.text })
    }

    // --- Replacement, supersede, interruptions ---

    @Test
    fun `a newer card replaces the visible one with a replaced hide`() {
        val f = Fixture()
        f.speech.enabled = false
        val first = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))), turnToken = first)
        val second = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(turnId = 2L, surfaces = listOf(SurfaceRequest.Show(listCard("k2"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = second,
        )

        assertEquals(listOf("k1" to CardHideReason.REPLACED), f.surface.hidden)
        assertEquals(listOf("k1", "k2"), shownIds(f))
        val shown = f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().last()
        assertEquals("k1", shown.replaces)
        assertEquals("k2", f.stage.visibleCard()?.id)
    }

    @Test
    fun `of two cards at one anchor only the last shows and the first drops superseded`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                surfaces = listOf(
                    SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY),
                    SurfaceRequest.Show(listCard("k2"), SurfaceAnchor.FINAL_REPLY),
                ),
            ),
            turnToken = token,
        )

        assertEquals(listOf("k2"), shownIds(f))
        val dropped = f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>()
        assertEquals(1, dropped.size)
        assertEquals("k1", dropped.single().cardId)
        assertEquals(SurfaceDropReason.SUPERSEDED, dropped.single().reason)
    }

    @Test
    fun `interrupt during speech stops tts drops staged and queues the heard reply`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                finalReply = "Half of the answer",
                surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.TURN_END)),
            ),
            turnToken = token,
        )
        val handle = f.speech.lastHandle()
        handle.fireStart(0)

        val result = f.stage.interrupt()
        assertTrue(result.interrupted)
        assertEquals("Half of the answer", result.heardText)
        assertTrue(f.speech.stopCalls >= 1)
        val dropped = f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>()
        assertEquals(listOf(SurfaceDropReason.INTERRUPTED), dropped.map { it.reason })
        assertEquals(
            listOf("your reply was interrupted after: \"Half of the answer\""),
            f.stage.drainEvents().map { it.text },
        )
    }

    @Test
    fun `interrupt during thinking queues an interrupted line with empty heard text`() {
        val f = Fixture()
        f.stage.onTurnStarted(TurnOrigin.VOICE)
        val result = f.stage.interrupt()
        assertTrue(result.interrupted)
        assertEquals("", result.heardText)
        assertEquals(
            listOf("your reply was interrupted after: \"\""),
            f.stage.drainEvents().map { it.text },
        )
    }

    @Test
    fun `interrupt keeps the visible card and drops only the staged one`() {
        val f = Fixture()
        val first = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                finalReply = "First answer",
                surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY)),
            ),
            turnToken = first,
        )
        f.speech.lastHandle().fireStart(0)
        assertEquals("k1", f.stage.visibleCard()?.id)

        val second = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                turnId = 2L,
                finalReply = "Second answer",
                surfaces = listOf(SurfaceRequest.Show(listCard("k2"), SurfaceAnchor.TURN_END)),
            ),
            turnToken = second,
        )
        val result = f.stage.interrupt()

        assertTrue(result.interrupted)
        assertEquals("the visible card survives an interrupt", "k1", f.stage.visibleCard()?.id)
        assertTrue("nothing visible was hidden", f.surface.hidden.isEmpty())
        val dropped = f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>()
        assertTrue(
            "only the staged card is dropped, was: $dropped",
            dropped.any { it.card.id == "k2" && it.reason == SurfaceDropReason.INTERRUPTED },
        )
    }

    @Test
    fun `TURN_END anchored countdown starts full at show time, not during speech`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                finalReply = "Answer",
                surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.TURN_END)),
            ),
            turnToken = token,
        )
        val handle = f.speech.lastHandle()
        handle.fireStart(0)
        f.advance(4_000)
        assertNull("TURN_END card waits for the drain", f.stage.visibleCard())

        handle.fireEnd(0)
        handle.fireDrained()

        assertEquals("k1", f.stage.visibleCard()?.id)
        val shown = f.surface.shown.single()
        assertEquals(15_000L, shown.second.totalMs)
        assertEquals("countdown starts at show time for TURN_END anchors", 15_000L, shown.second.remainingMs)
    }

    @Test
    fun `session end closes a visible list with its event line`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(f.output(surfaces = listOf(SurfaceRequest.Show(listCard(), SurfaceAnchor.FINAL_REPLY))), turnToken = token)
        assertEquals("k1", f.stage.visibleCard()?.id)

        f.stage.onSessionEnded()
        assertNull(f.stage.visibleCard())
        assertEquals(listOf("k1" to CardHideReason.SESSION_ENDED), f.surface.hidden)
        assertEquals(
            listOf("card k1 (list) closed: voice session ended"),
            f.stage.drainEvents().map { it.text },
        )
    }

    @Test
    fun `session end keeps an entity card visible and counting`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(f.output(surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY))), turnToken = token)
        f.speech.lastHandle().fireStart(0)

        f.stage.onSessionEnded()
        assertEquals("k1", f.stage.visibleCard()?.id)
        assertTrue(f.surface.hidden.isEmpty())
        f.advance(15_000)
        assertEquals(listOf("k1"), hiddenIds(f))
    }

    // --- Direct close/announce APIs ---

    private fun directConfirmationCard(id: String = "k9"): ConfirmationCard = ConfirmationCard(
        id = id,
        title = "Call Anna de Vries?",
        buttons = listOf(
            ConfirmationCardButton("Call", ConfirmationAction.Confirm()),
            ConfirmationCardButton("Cancel", ConfirmationAction.Cancel),
        ),
        action = SensitiveActionKind.CALL,
        target = ActionTarget.Entity(EntityRef.of(EntityKind.CONTACT, 7)),
    )

    private fun showFinalReply(f: Fixture, card: com.bydmate.app.assistant.cards.CardSpec) {
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(card, SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )
        f.speech.lastHandle().fireStart(0)
    }

    @Test
    fun `closeByDriver hides the visible card with the driver-closed event`() {
        val f = Fixture()
        showFinalReply(f, entityCard())
        assertEquals("k1", f.stage.visibleCard()?.id)

        val closed = f.stage.closeByDriver()

        assertEquals("k1", closed?.id)
        assertNull(f.stage.visibleCard())
        assertEquals(listOf("k1" to CardHideReason.CLOSED_BY_DRIVER), f.surface.hidden)
        assertTrue(f.stage.drainEvents().map { it.text }.single().contains("closed by the driver"))
    }

    @Test
    fun `closeForPick hides the list as picked with no event line`() {
        val f = Fixture()
        showFinalReply(f, listCard())
        assertEquals("k1", f.stage.visibleCard()?.id)

        assertTrue(f.stage.closeForPick("k1"))
        assertFalse(f.stage.closeForPick("k1"))

        assertNull(f.stage.visibleCard())
        assertEquals(listOf("k1" to CardHideReason.PICKED), f.surface.hidden)
        assertTrue("a pick is the turn itself, no event line", f.stage.drainEvents().isEmpty())
    }

    @Test
    fun `closeConfirmed hides the confirmation with reason CLOSED and no event line`() {
        val f = Fixture()
        showFinalReply(f, directConfirmationCard())

        assertTrue(f.stage.closeConfirmed("k9"))
        assertFalse(f.stage.closeConfirmed("k9"))

        assertNull(f.stage.visibleCard())
        assertEquals(listOf("k9" to CardHideReason.CLOSED), f.surface.hidden)
        assertTrue("a confirmed close queues no event line", f.stage.drainEvents().isEmpty())
    }

    @Test
    fun `announceButtonConfirmation speaks the catalog phrase for the button result`() {
        val f = Fixture()

        f.stage.announceButtonConfirmation(ButtonConfirmation.StopAdded)

        assertEquals(
            listOf(VoiceOverlayText.stageStopAdded(VoiceLanguage.EN)),
            f.speech.lastHandle().spokenTexts(),
        )
    }

    @Test
    fun `onDialOutcome Failed queues the dial failed line for the next turn`() {
        val f = Fixture()

        f.stage.onDialOutcome(
            DialRequest(number = "+31612344821", name = "Anna de Vries", label = "mobile", mode = DialMode.CALL),
            DialOutcome.Failed,
        )

        assertEquals(
            listOf("call to Anna de Vries failed: dial failed"),
            f.stage.drainEvents().map { it.text },
        )
    }

    // --- Listening windows ---

    @Test
    fun `question hint opens the longer question window that closes on timeout`() {
        val f = Fixture()
        f.runToDrain(f.output(listening = ListeningHint.QUESTION))
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.QUESTION, QUESTION_WAIT_MS)), f.listening.outputs)
        assertTrue(f.stage.isListeningWindowOpen())

        f.advance(QUESTION_WAIT_MS - 1)
        assertTrue(f.stage.isListeningWindowOpen())
        f.advance(1)
        assertFalse(f.stage.isListeningWindowOpen())
        assertEquals(ListeningOutput.Close, f.listening.outputs.last())
    }

    @Test
    fun `statement with follow-up 0 closes the mic at drain`() {
        val f = Fixture()
        f.settings.setFollowUpSeconds(0)
        f.runToDrain(f.output(listening = ListeningHint.STATEMENT))
        assertEquals(listOf(ListeningOutput.Close), f.listening.outputs)
        assertFalse(f.stage.isListeningWindowOpen())
    }

    @Test
    fun `statement with the default follow-up opens an 8s window`() {
        val f = Fixture()
        f.runToDrain(f.output(listening = ListeningHint.STATEMENT))
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L)), f.listening.outputs)
    }

    @Test
    fun `statement with follow-up 5s and 15s opens a window of the configured length`() {
        // B5: the configured seconds must reach the Stage window as-is on the agent-reply
        // path too (Stage passes settings.followUpSeconds() into ListeningPolicy), not
        // collapse to the 8 s default.
        for (seconds in listOf(5, 15)) {
            val f = Fixture()
            f.settings.setFollowUpSeconds(seconds)
            f.runToDrain(f.output(listening = ListeningHint.STATEMENT))
            assertEquals(
                listOf(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, seconds * 1_000L)),
                f.listening.outputs,
            )
        }
    }

    @Test
    fun `a started call closes listening after speech even with a question hint`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(finalReply = null, listening = ListeningHint.QUESTION, startedCall = true),
            turnToken = token,
        )
        assertEquals(listOf(ListeningOutput.Close), f.listening.outputs)
        assertFalse(f.stage.isListeningWindowOpen())
    }

    @Test
    fun `card-mode listening closes when the holding list card expires`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                listening = ListeningHint.QUESTION,
                surfaces = listOf(SurfaceRequest.Show(listCard(), SurfaceAnchor.FINAL_REPLY)),
            ),
            turnToken = token,
        )
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS)), f.listening.outputs)

        f.advance(CARD_WAIT_MS - 1)
        assertTrue(f.surface.hidden.isEmpty())
        assertTrue(f.stage.isListeningWindowOpen())
        f.advance(1)
        assertEquals(listOf("k1"), hiddenIds(f))
        assertEquals(ListeningOutput.Close, f.listening.outputs.last())
        assertFalse(f.stage.isListeningWindowOpen())
        assertEquals(
            listOf("card k1 (list) expired unanswered"),
            f.stage.drainEvents().map { it.text },
        )
        // No duplicate event lines on a second drain.
        assertTrue(f.stage.drainEvents().isEmpty())
    }

    // --- Longer wait after a question ---

    @Test
    fun `the longer wait doubles the question and card windows and leaves the follow-up alone`() {
        val policy = ListeningPolicy()
        val cases = listOf(
            // hint, visible kind, long wait, expected mode and window (owner values)
            Triple(ListeningHint.QUESTION, null, false) to (ListeningMode.QUESTION to 15_000L),
            Triple(ListeningHint.QUESTION, null, true) to (ListeningMode.QUESTION to 30_000L),
            Triple(ListeningHint.STATEMENT, VisibleCardKind.LIST, false) to (ListeningMode.CARD to 30_000L),
            Triple(ListeningHint.STATEMENT, VisibleCardKind.LIST, true) to (ListeningMode.CARD to 60_000L),
            Triple(ListeningHint.QUESTION, VisibleCardKind.CONFIRMATION, true) to (ListeningMode.CARD to 60_000L),
            Triple(ListeningHint.STATEMENT, null, true) to (ListeningMode.FOLLOW_UP to 8_000L),
        )
        for ((input, expected) in cases) {
            val (hint, kind, longWait) = input
            assertEquals(
                "$input",
                ListeningPlan.Listen(expected.first, expected.second),
                policy.plan(hint, kind, 8, longAnswerWait = longWait),
            )
        }
    }

    @Test
    fun `with the longer wait off the windows are 15s and 30s and the list card keeps its own time`() {
        val question = Fixture()
        question.settings.setQuestionLongWait(false)
        question.runToDrain(question.output(listening = ListeningHint.QUESTION))
        assertEquals(
            listOf(ListeningOutput.Listen(ListeningMode.QUESTION, AssistantBudgets.QUESTION_LISTEN_MS)),
            question.listening.outputs,
        )

        val card = Fixture()
        card.settings.setQuestionLongWait(false)
        card.speech.enabled = false
        val token = card.stage.onTurnStarted(TurnOrigin.VOICE)
        card.stage.onTurnOutput(
            card.output(surfaces = listOf(SurfaceRequest.Show(listCard(), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )
        assertEquals(
            listOf(ListeningOutput.Listen(ListeningMode.CARD, AssistantBudgets.CARD_LISTEN_MS)),
            card.listening.outputs,
        )
        card.advance(25_000)
        assertEquals("card time 15 s plus 10 s for a list, not stretched", listOf("k1"), hiddenIds(card))
    }

    @Test
    fun `a changed wait setting applies to the next window`() {
        val f = Fixture()
        f.runToDrain(f.output(listening = ListeningHint.QUESTION))
        f.settings.setQuestionLongWait(false)
        f.runToDrain(f.output(turnId = 2L, listening = ListeningHint.QUESTION))

        assertEquals(
            listOf(QUESTION_WAIT_MS, AssistantBudgets.QUESTION_LISTEN_MS),
            f.listening.outputs.filterIsInstance<ListeningOutput.Listen>().map { it.windowMs },
        )
    }

    @Test
    fun `a confirmation card stays up as long as its answer window and reports the longer ring`() {
        val f = Fixture()
        f.runToDrain(
            f.output(
                listening = ListeningHint.QUESTION,
                surfaces = listOf(SurfaceRequest.Show(directConfirmationCard("k9"), SurfaceAnchor.FINAL_REPLY)),
            ),
        )

        assertEquals(CARD_WAIT_MS, ring(f).totalMs)
        assertEquals(CARD_WAIT_MS, ring(f).remainingMs)
        f.advance(CARD_WAIT_MS - 1)
        assertTrue("the card may not expire before the window ends", f.surface.hidden.isEmpty())
        f.advance(1)
        assertEquals(listOf("k9" to CardHideReason.EXPIRED), f.surface.hidden.toList())
    }

    @Test
    fun `a list card still attaching is kept for the whole answer window`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(listCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )

        f.advance(30_000)
        assertTrue("the pending card must not expire at its own 25 s", f.surface.hidden.isEmpty())
        f.surface.fireAttached("k1")
        f.advance(CARD_WAIT_MS - 30_000 - 1)
        assertEquals("k1", f.stage.visibleCard()?.id)
        f.advance(1)
        assertEquals(listOf("k1"), hiddenIds(f))
    }

    @Test
    fun `an entity card after a question keeps its card time`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                listening = ListeningHint.QUESTION,
                surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY)),
            ),
            turnToken = token,
        )

        f.advance(15_000)
        assertEquals(listOf("k1"), hiddenIds(f))
    }

    @Test
    fun `a window restarted after the driver spoke keeps its card up just as long`() {
        val f = Fixture()
        f.runToDrain(
            f.output(
                listening = ListeningHint.QUESTION,
                surfaces = listOf(SurfaceRequest.Show(listCard(), SurfaceAnchor.FINAL_REPLY)),
            ),
        )
        f.advance(40_000)
        f.stage.onDriverSpeaking(true)
        f.advance(30_000)
        f.stage.onDriverSpeaking(false)

        // 70 s in: the cap of twice the window leaves 50 s of the restarted one.
        f.advance(50_000 - 1)
        assertTrue("20 s were left on the card, the window has 50 s again", f.surface.hidden.isEmpty())
        assertTrue(f.stage.isListeningWindowOpen())
        f.advance(1)
        assertEquals(listOf("k1"), hiddenIds(f))
        assertFalse(f.stage.isListeningWindowOpen())
    }

    @Test
    fun `speech still going at the cap ends the window and its card together`() {
        val f = Fixture()
        f.runToDrain(
            f.output(
                listening = ListeningHint.QUESTION,
                surfaces = listOf(SurfaceRequest.Show(listCard(), SurfaceAnchor.FINAL_REPLY)),
            ),
        )
        f.advance(40_000)
        f.stage.onDriverSpeaking(true)

        f.advance(2 * CARD_WAIT_MS - 40_000 - 1)
        assertTrue(f.stage.isListeningWindowOpen())
        f.advance(1)

        assertFalse(f.stage.isListeningWindowOpen())
        assertEquals(listOf("k1"), hiddenIds(f))
        f.stage.onDriverSpeaking(false)
        assertFalse("nothing restarts past the cap", f.stage.isListeningWindowOpen())
    }
    // --- Cards off ---

    @Test
    fun `cards off speaks a list card with at most 3 options and shows nothing`() {
        val f = Fixture()
        f.settings.setCardsEnabled(false)
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                finalReply = "Which place?",
                surfaces = listOf(SurfaceRequest.Show(listCard(rows = 4), SurfaceAnchor.FINAL_REPLY)),
            ),
            turnToken = token,
        )
        assertTrue(f.surface.shown.isEmpty())
        val dropped = f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>()
        assertEquals(listOf(SurfaceDropReason.CARDS_OFF), dropped.map { it.reason })

        val handle = f.speech.lastHandle()
        assertEquals(2, handle.spokenTexts().size)
        val spokenList = handle.spokenTexts()[1]
        assertTrue(spokenList.contains("Which one?"))
        assertTrue(spokenList.contains("Place 1"))
        assertTrue(spokenList.contains("Place 3"))
        assertFalse("a 4th option must not be spoken, was: $spokenList", spokenList.contains("Place 4"))

        handle.fireStart(1)
        assertTrue(f.transcript.replyLines.last().contains("Place 1"))
    }

    @Test
    fun `cards off drops entity and confirmation cards without extra speech`() {
        val f = Fixture()
        f.settings.setCardsEnabled(false)
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                finalReply = "Done.",
                surfaces = listOf(
                    SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY),
                    SurfaceRequest.Show(confirmationCard("k2"), SurfaceAnchor.NEXT_MESSAGE),
                ),
            ),
            turnToken = token,
        )
        assertTrue(f.surface.shown.isEmpty())
        val dropped = f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>()
        assertEquals(listOf("k1", "k2"), dropped.map { it.cardId })
        assertTrue(dropped.all { it.reason == SurfaceDropReason.CARDS_OFF })
        assertEquals(listOf("Done."), f.speech.lastHandle().spokenTexts())
    }

    // --- Surface events ---

    @Test
    fun `shown events carry the default flag and turns stay traceable`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                turnId = 7L,
                surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY, isDefault = true)),
            ),
            turnToken = token,
        )
        val shown = f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().single()
        assertTrue(shown.isDefault)
        assertEquals(7L, shown.turnId)
        assertEquals(null, shown.replaces)
        assertEquals(WALL_EPOCH_MS, shown.atMs)
    }

    // --- Call announcement dial flow ---

    private fun dialRequest() = DialRequest(
        number = "+31612344821",
        name = "Anna de Vries",
        label = "mobile",
        mode = DialMode.CALL,
    )

    @Test
    fun `a started call dials when the announcement audio ends`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                finalReply = null,
                startedCall = true,
                callAnnouncement = CallAnnouncement("Anna de Vries", "mobile"),
                pendingDial = dialRequest(),
            ),
            turnToken = token,
        )
        val handle = f.speech.lastHandle()
        assertTrue(handle.spokenTexts().single().contains("Calling Anna de Vries"))
        handle.fireStart(0)
        assertTrue(f.dialer.requests.isEmpty())
        handle.fireEnd(0)
        assertEquals(listOf(dialRequest()), f.dialer.requests.toList())
    }

    @Test
    fun `a stalled announcement dials at the 3s deadline and logs the failure`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                finalReply = null,
                startedCall = true,
                callAnnouncement = CallAnnouncement("Anna de Vries", "mobile"),
                pendingDial = dialRequest(),
            ),
            turnToken = token,
        )
        f.advance(2_999)
        assertTrue(f.dialer.requests.isEmpty())
        f.advance(1)
        assertEquals(listOf(dialRequest()), f.dialer.requests.toList())
        assertEquals(
            listOf("call announcement for Anna de Vries failed: audio did not start"),
            f.stage.drainEvents().map { it.text },
        )
        // The deadline dial happens once: later time moves do not redial.
        f.advance(10_000)
        assertEquals(1, f.dialer.requests.size)
    }

    @Test
    fun `announceCall outside a turn dials at the audio deadline when speech stalls`() {
        val f = Fixture()
        f.stage.announceCall(CallAnnouncement("Anna de Vries", "mobile"), dialRequest())
        val handle = f.speech.lastHandle()
        handle.fireStart(0)
        f.advance(2_999)
        assertTrue(f.dialer.requests.isEmpty())
        f.advance(1)
        assertEquals(listOf(dialRequest()), f.dialer.requests.toList())
    }

    @Test
    fun `failed turn speaks the failure phrase and ignores its surfaces`() {
        val f = Fixture()
        val trace = TurnTrace(TurnOrigin.VOICE.toActionOrigin(), 1L).apply { turnStarted() }
        val failed = TurnOutput(
            origin = TurnOrigin.VOICE,
            turnId = 1L,
            outcome = TurnOutcome.FAILED,
            finalReply = null,
            failure = AssistantFailure.INTERNAL_ERROR,
            surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY)),
            cardStager = null,
            confirmationProposals = emptyList(),
            toolOutcomes = emptyList(),
            events = emptyList(),
            suggestedEvents = emptyList(),
            endsTurn = false,
            startedCall = false,
            callAnnouncement = null,
            pendingDial = null,
            endConversation = false,
            listening = ListeningHint.STATEMENT,
            capabilityScope = null,
            trace = trace,
        )
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(f.stage.onTurnOutput(failed, turnToken = token))
        assertEquals(1, f.speech.handles.size)
        assertTrue(f.speech.lastHandle().spokenTexts().single().isNotBlank())
        assertTrue(f.surface.shown.isEmpty())
    }

    // --- A4: TTS off is displayed text, never a false announcement failure ---

    @Test
    fun `tts off started call dials at once with the phrase displayed and no announcement-failed event`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(
            f.stage.onTurnOutput(
                f.output(
                    finalReply = null,
                    startedCall = true,
                    callAnnouncement = CallAnnouncement("Anna de Vries", "mobile"),
                    pendingDial = dialRequest(),
                ),
                turnToken = token,
            ),
        )

        assertEquals(listOf(dialRequest()), f.dialer.requests.toList())
        assertTrue("TTS off starts no speech queue at all", f.speech.handles.isEmpty())
        assertTrue(
            "the announcement phrase is displayed, was: ${f.transcript.replyLines}",
            f.transcript.replyLines.single().contains("Calling Anna de Vries"),
        )
        val events = f.stage.drainEvents().map { it.text }
        assertTrue(
            "speech unavailable must not queue a failure event, was: $events",
            events.none { it.contains("call announcement") },
        )
    }

    @Test
    fun `announceCall with speech off displays the phrase and dials at once with no failure event`() {
        val f = Fixture()
        f.speech.enabled = false

        f.stage.announceCall(CallAnnouncement("Anna de Vries", "mobile"), dialRequest())

        assertEquals(listOf(dialRequest()), f.dialer.requests.toList())
        assertTrue("TTS off starts no speech queue at all", f.speech.handles.isEmpty())
        assertTrue(f.transcript.replyLines.single().contains("Calling Anna de Vries"))
        assertTrue(f.stage.drainEvents().map { it.text }.none { it.contains("call announcement") })
    }

    @Test
    fun `announceCall whose audio never starts dials at the deadline and reports the real stall`() {
        val f = Fixture()
        f.stage.announceCall(CallAnnouncement("Anna de Vries", "mobile"), dialRequest())

        f.advance(2_999)
        assertTrue(f.dialer.requests.isEmpty())
        f.advance(1)

        assertEquals(listOf(dialRequest()), f.dialer.requests.toList())
        assertEquals(
            listOf("call announcement for Anna de Vries failed: audio did not start"),
            f.stage.drainEvents().map { it.text },
        )
    }

    // --- A5: listening window lifecycle (Cancel reaches the sink, never a silent drop) ---

    @Test
    fun `turn start cancels the open listening window and its timer never closes the session`() {
        val f = Fixture()
        f.runToDrain(f.output(listening = ListeningHint.STATEMENT))
        assertTrue(f.stage.isListeningWindowOpen())

        f.stage.onTurnStarted(TurnOrigin.VOICE)

        assertEquals(
            listOf(
                ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L),
                ListeningOutput.Cancel,
            ),
            f.listening.outputs,
        )
        assertFalse(f.stage.isListeningWindowOpen())
        f.advance(60_000)
        assertEquals("the cancelled window timer must not close later", 2, f.listening.outputs.size)
        assertFalse(f.listening.outputs.any { it is ListeningOutput.Close })
    }

    @Test
    fun `interrupt by default cancels the open window with Cancel and no Close`() {
        val f = Fixture()
        f.runToDrain(f.output(listening = ListeningHint.QUESTION))

        f.stage.interrupt()

        assertEquals(ListeningOutput.Cancel, f.listening.outputs.last())
        assertFalse(f.listening.outputs.any { it is ListeningOutput.Close })
        assertFalse(f.stage.isListeningWindowOpen())
    }

    @Test
    fun `interrupt retaining listening keeps the window so the driver close emits Close through the card-hide rule`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(
                listening = ListeningHint.QUESTION,
                surfaces = listOf(SurfaceRequest.Show(listCard(), SurfaceAnchor.FINAL_REPLY)),
            ),
            turnToken = token,
        )
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS)), f.listening.outputs)

        // The card-tap interrupt (retainListening = true): no output, window still open.
        f.stage.interrupt(retainListening = true)
        assertEquals("a tap interrupt must not cancel a card-linked window", 1, f.listening.outputs.size)
        assertTrue(f.stage.isListeningWindowOpen())

        f.stage.closeByDriver()
        assertEquals(ListeningOutput.Close, f.listening.outputs.last())
        assertEquals(1, f.listening.outputs.count { it is ListeningOutput.Close })
        assertFalse(f.listening.outputs.any { it is ListeningOutput.Cancel })
    }

    @Test
    fun `speech start cancels the previous listening window`() {
        val f = Fixture()
        f.runToDrain(f.output(listening = ListeningHint.STATEMENT))

        f.stage.announceButtonConfirmation(ButtonConfirmation.StopAdded)

        assertEquals(
            listOf(
                ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L),
                ListeningOutput.Cancel,
            ),
            f.listening.outputs,
        )
        assertFalse(f.stage.isListeningWindowOpen())
    }

    @Test
    fun `session end cancels the open window with Cancel and keeps the entity card counting`() {
        val f = Fixture()
        f.runToDrain(
            f.output(
                surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY)),
            ),
        )
        assertEquals("k1", f.stage.visibleCard()?.id)

        f.stage.onSessionEnded()

        assertEquals(ListeningOutput.Cancel, f.listening.outputs.last())
        assertFalse(f.listening.outputs.any { it is ListeningOutput.Close })
        assertEquals("entity card outlives the session", "k1", f.stage.visibleCard()?.id)
        f.advance(15_000)
        assertEquals(listOf("k1"), hiddenIds(f))
    }

    @Test
    fun `driver speaking pauses the window without a card and restarts it in full when he stops`() {
        val f = Fixture()
        f.runToDrain(f.output(listening = ListeningHint.STATEMENT))
        f.advance(5_000)

        f.stage.onDriverSpeaking(true)
        f.advance(60_000)
        assertTrue("the window must not run out while the driver speaks", f.stage.isListeningWindowOpen())
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L)), f.listening.outputs)

        f.stage.onDriverSpeaking(false)
        f.advance(7_999)
        assertTrue(f.stage.isListeningWindowOpen())
        f.advance(1)
        assertFalse(f.stage.isListeningWindowOpen())
        assertEquals(ListeningOutput.Close, f.listening.outputs.last())
    }

    @Test
    fun `closeConfirmed cancels the CARD window and hides without a tap-time Close`() {
        val f = Fixture()
        f.runToDrain(
            f.output(
                listening = ListeningHint.QUESTION,
                surfaces = listOf(SurfaceRequest.Show(directConfirmationCard("k9"), SurfaceAnchor.FINAL_REPLY)),
            ),
        )
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS)), f.listening.outputs)

        assertTrue(f.stage.closeConfirmed("k9"))

        assertEquals(
            listOf(
                ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS),
                ListeningOutput.Cancel,
            ),
            f.listening.outputs,
        )
        assertEquals(listOf("k9" to CardHideReason.CLOSED), f.surface.hidden)
        f.advance(60_000)
        assertFalse("no tap-time or timer Close may follow a confirmed hide", f.listening.outputs.any { it is ListeningOutput.Close })
    }

    @Test
    fun `closeForPick cancels the CARD window before hiding so the session stays open`() {
        val f = Fixture()
        f.runToDrain(
            f.output(
                listening = ListeningHint.QUESTION,
                surfaces = listOf(SurfaceRequest.Show(listCard(), SurfaceAnchor.FINAL_REPLY)),
            ),
        )

        assertTrue(f.stage.closeForPick("k1"))

        assertEquals(
            listOf(
                ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS),
                ListeningOutput.Cancel,
            ),
            f.listening.outputs,
        )
        assertEquals(listOf("k1" to CardHideReason.PICKED), f.surface.hidden)
        f.advance(60_000)
        assertFalse(f.listening.outputs.any { it is ListeningOutput.Close })
    }

    @Test
    fun `closeByDriver on a CARD-window card emits Close exactly once and never Cancel`() {
        val f = Fixture()
        f.runToDrain(
            f.output(
                listening = ListeningHint.QUESTION,
                surfaces = listOf(SurfaceRequest.Show(directConfirmationCard("k9"), SurfaceAnchor.FINAL_REPLY)),
            ),
        )

        val closed = f.stage.closeByDriver(emitEvent = false)

        assertEquals("k9", closed?.id)
        assertEquals(
            listOf(
                ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS),
                ListeningOutput.Close,
            ),
            f.listening.outputs,
        )
    }

    // --- A6: a refused card is dropped, never shown ---

    @Test
    fun `a card the surface refuses is dropped not_shown traced and never visible`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.showResult = false
        val out = f.output(surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY)))
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)

        assertTrue(f.stage.onTurnOutput(out, turnToken = token))

        assertEquals(listOf("k1"), f.surface.showAttempts.map { it.id })
        assertTrue("a refused card must not be recorded as shown", f.surface.shown.isEmpty())
        assertTrue(f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().isEmpty())
        val dropped = f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>()
        assertEquals(listOf(SurfaceDropReason.NOT_SHOWN), dropped.map { it.reason })
        assertNull(f.stage.visibleCard())
        assertTrue(
            "the drop is traced as hidden not_shown, was: ${out.trace.dump()}",
            out.trace.dump().contains("stage card k1 hidden: not_shown"),
        )
        assertTrue(out.trace.dump().lines().none { it.startsWith("stage card k1 ") && it.contains(" shown") })
    }

    @Test
    fun `a refused card leaves the previously visible card in place and counting`() {
        val f = Fixture()
        f.speech.enabled = false
        val first = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = first,
        )
        assertEquals("k1", f.stage.visibleCard()?.id)

        f.surface.showResult = false
        val second = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(turnId = 2L, surfaces = listOf(SurfaceRequest.Show(entityCard("k2"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = second,
        )

        assertEquals("the previous card survives a refused replacement", "k1", f.stage.visibleCard()?.id)
        assertTrue("a refused card hides nothing, not even as replaced", f.surface.hidden.isEmpty())
        assertEquals(
            listOf(SurfaceDropReason.NOT_SHOWN),
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().map { it.reason },
        )
        f.advance(15_000)
        assertEquals(listOf("k1"), hiddenIds(f))
    }

    // --- Attach-confirmed shows: a pending candidate is invisible until Attached ---

    @Test
    fun `deferred attach keeps the card neither shown nor visible until Attached fires`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)

        assertTrue(
            f.stage.onTurnOutput(
                f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
                turnToken = token,
            ),
        )

        assertEquals(listOf("k1"), f.surface.showAttempts.map { it.id })
        assertTrue("nothing is recorded shown before Attached", f.surface.shownCards.isEmpty())
        assertTrue(f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().isEmpty())
        assertNull(f.stage.visibleCard())

        f.surface.fireAttached("k1")

        assertEquals(listOf("k1"), f.surface.shownCards.map { it.id })
        assertEquals(listOf("k1"), f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().map { it.cardId })
        assertEquals("k1", f.stage.visibleCard()?.id)
        assertTrue(
            "the attach commit pushes the countdown snapshot",
            f.surface.countdowns.any { it.first == "k1" },
        )
    }

    @Test
    fun `attach failure drops the candidate not_shown and the previous card keeps counting`() {
        val f = Fixture()
        f.speech.enabled = false
        val first = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = first,
        )
        assertEquals("k1", f.stage.visibleCard()?.id)

        f.surface.deferAttach = true
        val second = f.stage.onTurnStarted(TurnOrigin.VOICE)
        val out2 = f.output(
            turnId = 2L,
            surfaces = listOf(SurfaceRequest.Show(entityCard("k2"), SurfaceAnchor.FINAL_REPLY)),
        )
        f.stage.onTurnOutput(out2, turnToken = second)
        assertEquals("the previous card stays while the candidate attaches", "k1", f.stage.visibleCard()?.id)

        f.surface.fireAttachFailed("k2")

        assertEquals(
            listOf(SurfaceDropReason.NOT_SHOWN),
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().map { it.reason },
        )
        assertTrue(f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().none { it.cardId == "k2" })
        assertTrue(
            "the failure is traced as hidden not_shown, was: ${out2.trace.dump()}",
            out2.trace.dump().contains("stage card k2 hidden: not_shown"),
        )
        assertEquals("k1", f.stage.visibleCard()?.id)
        assertTrue("a failed candidate hides nothing", f.surface.hidden.isEmpty())

        f.advance(15_000)
        assertEquals("the previous card's own TTL still expires it", listOf("k1"), hiddenIds(f))
    }

    @Test
    fun `pending card expires unshown and a late attach stays inert`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )

        f.advance(15_000)

        assertEquals(
            listOf(SurfaceDropReason.NOT_SHOWN),
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().map { it.reason },
        )
        assertEquals(listOf("k1" to CardHideReason.EXPIRED), f.surface.hidden.toList())
        assertNull(f.stage.visibleCard())

        // A posted production attach can still arrive now: redeliver it past the fake's
        // bookkeeping so only the Stage's stale-token guard can keep it inert.
        f.surface.redeliverAttached("k1")

        assertTrue("the late Attached really was delivered to the Stage",
            f.surface.firedEvents.contains(CardSurfaceEvent.Attached("k1")))
        assertTrue("a dropped candidate can never become shown afterwards",
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().isEmpty())
        assertTrue(f.surface.shownCards.isEmpty())
        assertNull(f.stage.visibleCard())
    }

    @Test
    fun `a newer show supersedes the pending candidate which is dropped replaced`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val first = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = first,
        )
        val second = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(turnId = 2L, surfaces = listOf(SurfaceRequest.Show(entityCard("k2"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = second,
        )

        assertEquals(listOf("k1" to CardHideReason.REPLACED), f.surface.hidden.toList())
        assertEquals(
            listOf("k1"),
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().map { it.cardId },
        )

        f.surface.redeliverAttached("k1")
        assertTrue("the superseded candidate's late attach reached the Stage",
            f.surface.firedEvents.contains(CardSurfaceEvent.Attached("k1")))
        assertTrue("the superseded candidate's late attach is inert",
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().isEmpty())

        f.surface.fireAttached("k2")
        assertEquals(listOf("k2"), f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().map { it.cardId })
        assertEquals("k2", f.stage.visibleCard()?.id)
    }

    @Test
    fun `previous card expiring while a replacement is pending leaves the new Shown without replaces`() {
        val f = Fixture()
        f.speech.enabled = false
        val first = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = first,
        )
        f.advance(10_000)

        f.surface.deferAttach = true
        val second = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(turnId = 2L, surfaces = listOf(SurfaceRequest.Show(entityCard("k2"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = second,
        )
        f.advance(5_000)

        assertEquals(listOf("k1"), hiddenIds(f))
        assertEquals(CardHideReason.EXPIRED, f.surface.hidden.single().second)
        assertNull("neither card is visible between the expiry and the attach", f.stage.visibleCard())
        assertTrue(f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().none { it.cardId == "k2" })

        f.surface.fireAttached("k2")

        val shown = f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().single { it.cardId == "k2" }
        assertEquals("the previous card was already gone, so nothing is replaced", null, shown.replaces)
        assertEquals("k2", f.stage.visibleCard()?.id)
    }

    @Test
    fun `driver close drops a pending candidate and hides the visible card`() {
        val f = Fixture()
        f.speech.enabled = false
        val first = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = first,
        )
        f.surface.deferAttach = true
        val second = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(turnId = 2L, surfaces = listOf(SurfaceRequest.Show(entityCard("k2"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = second,
        )

        val closed = f.stage.closeByDriver(emitEvent = false)

        assertEquals("k1", closed?.id)
        assertEquals(
            listOf("k2" to CardHideReason.CLOSED_BY_DRIVER, "k1" to CardHideReason.CLOSED_BY_DRIVER),
            f.surface.hidden.toList(),
        )
        assertEquals(
            listOf(SurfaceDropReason.NOT_SHOWN),
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().map { it.reason },
        )
        assertTrue(f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().none { it.cardId == "k2" })
        assertNull(f.stage.visibleCard())
    }

    @Test
    fun `picking a pending candidate drops it unshown as picked`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )

        assertTrue(f.stage.closeForPick("k1"))

        assertEquals(listOf("k1" to CardHideReason.PICKED), f.surface.hidden.toList())
        assertEquals(
            listOf(SurfaceDropReason.NOT_SHOWN),
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().map { it.reason },
        )
        assertTrue(f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().isEmpty())
    }

    @Test
    fun `confirming a pending candidate drops it unshown as closed`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )

        assertTrue(f.stage.closeConfirmed("k1"))

        assertEquals(listOf("k1" to CardHideReason.CLOSED), f.surface.hidden.toList())
        assertEquals(
            listOf(SurfaceDropReason.NOT_SHOWN),
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().map { it.reason },
        )
        assertTrue(f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().isEmpty())
        assertEquals(
            "confirming the pending candidate cancels the window its turn opened",
            listOf(
                ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L),
                ListeningOutput.Cancel,
            ),
            f.listening.outputs.toList(),
        )

        f.advance(8_000)
        assertEquals(
            "the cancelled window never closes the session afterwards",
            listOf(
                ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L),
                ListeningOutput.Cancel,
            ),
            f.listening.outputs.toList(),
        )
    }

    @Test
    fun `session end drops a pending list candidate unshown`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(listCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )

        f.stage.onSessionEnded()

        assertEquals(listOf("k1" to CardHideReason.SESSION_ENDED), f.surface.hidden.toList())
        assertEquals(
            listOf(SurfaceDropReason.NOT_SHOWN),
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().map { it.reason },
        )

        f.surface.redeliverAttached("k1")
        assertTrue("the late attach after session end really was delivered",
            f.surface.firedEvents.contains(CardSurfaceEvent.Attached("k1")))
        assertTrue(f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().isEmpty())
        assertNull(f.stage.visibleCard())
    }

    @Test
    fun `session end keeps a pending entity candidate which can still attach and show`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )

        f.stage.onSessionEnded()

        assertTrue("an entity candidate survives the session end unshown",
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().isEmpty())
        assertTrue(f.surface.hidden.isEmpty())

        f.surface.fireAttached("k1")

        assertEquals(listOf("k1"), f.surfaceEvents.filterIsInstance<SurfaceEvent.Shown>().map { it.cardId })
        assertEquals("k1", f.stage.visibleCard()?.id)
    }

    @Test
    fun `surface dismissal hides the visible card as surface dismissed with no failure event`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        val out = f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY)))
        f.stage.onTurnOutput(out, turnToken = token)
        assertEquals("k1", f.stage.visibleCard()?.id)

        f.surface.fireDismissed("k1")

        val hidden = f.surfaceEvents.filterIsInstance<SurfaceEvent.Hidden>()
        assertEquals(listOf(CardHideReason.SURFACE_DISMISSED), hidden.map { it.reason })
        assertEquals(listOf("k1" to CardHideReason.SURFACE_DISMISSED), f.surface.hidden.toList())
        assertNull(f.stage.visibleCard())
        assertTrue(
            "the dismissal is traced, was: ${out.trace.dump()}",
            out.trace.dump().contains("stage card k1 hidden: surface_dismissed"),
        )
        assertTrue(
            "no user-facing failure line for a surface dismissal: ${f.stage.drainEvents().map { it.text }}",
            f.stage.drainEvents().map { it.text }.none { it.contains("failed") },
        )

        f.surface.redeliverDismissed("k1")
        assertEquals("the repeated dismissal really was delivered to the Stage",
            2, f.surface.firedEvents.count { it is CardSurfaceEvent.Dismissed })
        assertEquals("a second dismissal is inert", 1, f.surfaceEvents.filterIsInstance<SurfaceEvent.Hidden>().size)
        assertNull(f.stage.visibleCard())
    }

    @Test
    fun `pending countdown pauses while the driver speaks and expires after the remaining time`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(entityCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = token,
        )

        // Run 5 s of the countdown first, so the paused remainder (10 s) is meaningfully
        // less than the full 15 s total — resume must keep the partial remainder.
        f.advance(5_000)
        f.stage.onDriverSpeaking(true)
        f.advance(20_000)
        assertTrue("the paused pending countdown cannot expire",
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().isEmpty())

        f.stage.onDriverSpeaking(false)
        f.advance(9_999)
        assertTrue(f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().isEmpty())
        f.advance(1)
        assertEquals(
            listOf(SurfaceDropReason.NOT_SHOWN),
            f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>().map { it.reason },
        )
        assertEquals(listOf("k1" to CardHideReason.EXPIRED), f.surface.hidden.toList())
    }

    // --- Deferred attach: the listening window plans from the pending card (review round 2) ---

    @Test
    fun `tts off turn with a deferred list card plans the CARD window from the pending kind`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)

        assertTrue(
            f.stage.onTurnOutput(
                f.output(surfaces = listOf(SurfaceRequest.Show(listCard("k1"), SurfaceAnchor.FINAL_REPLY))),
                turnToken = token,
            ),
        )

        assertEquals(
            listOf(ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS)),
            f.listening.outputs.toList(),
        )
        assertNull("visibleCard stays confirmed-only until Attached", f.stage.visibleCard())

        f.surface.fireAttached("k1")

        assertEquals("k1", f.stage.visibleCard()?.id)
        assertEquals(
            "attaching the list card does not demote or re-plan the CARD window",
            listOf(ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS)),
            f.listening.outputs.toList(),
        )
    }

    @Test
    fun `tts off turn with a deferred confirmation card plans the CARD window from the pending kind`() {
        val f = Fixture()
        f.speech.enabled = false
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)

        assertTrue(
            f.stage.onTurnOutput(
                f.output(surfaces = listOf(SurfaceRequest.Show(confirmationCard("k1"), SurfaceAnchor.FINAL_REPLY))),
                turnToken = token,
            ),
        )

        assertEquals(
            listOf(ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS)),
            f.listening.outputs.toList(),
        )
        assertNull(f.stage.visibleCard())
    }

    @Test
    fun `silent reply-less turn with a deferred TURN_END list card plans the CARD window`() {
        val f = Fixture()
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)

        assertTrue(
            f.stage.onTurnOutput(
                f.output(
                    finalReply = null,
                    surfaces = listOf(SurfaceRequest.Show(listCard("k1"), SurfaceAnchor.TURN_END)),
                ),
                turnToken = token,
            ),
        )

        assertEquals(
            listOf(ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS)),
            f.listening.outputs.toList(),
        )
        assertNull(f.stage.visibleCard())
    }

    @Test
    fun `drained TURN_END with a deferred list card plans the CARD window at drain`() {
        val f = Fixture()
        f.surface.deferAttach = true
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(listCard("k1"), SurfaceAnchor.TURN_END))),
            turnToken = token,
        )
        val handle = f.speech.handles.last()
        handle.fireStart(0)
        handle.fireEnd(0)
        assertTrue("no listening window opens before the drain presents the card",
            f.listening.outputs.isEmpty())

        handle.fireDrained()

        assertEquals(
            listOf(ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS)),
            f.listening.outputs.toList(),
        )
        assertNull(f.stage.visibleCard())
    }

    @Test
    fun `pending entity after a visible list plans from the pending kind not the stale list`() {
        val f = Fixture()
        f.speech.enabled = false
        val first = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(surfaces = listOf(SurfaceRequest.Show(listCard("k1"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = first,
        )
        assertEquals("k1", f.stage.visibleCard()?.id)

        f.surface.deferAttach = true
        val second = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnOutput(
            f.output(turnId = 2L, surfaces = listOf(SurfaceRequest.Show(entityCard("k2"), SurfaceAnchor.FINAL_REPLY))),
            turnToken = second,
        )

        assertEquals("the previous list stays the confirmed visible card until Attached",
            "k1", f.stage.visibleCard()?.id)
        assertEquals(
            listOf(
                ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS),
                ListeningOutput.Cancel,
                ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L),
            ),
            f.listening.outputs.toList(),
        )

        f.surface.fireAttached("k2")

        assertEquals("k2", f.stage.visibleCard()?.id)
        assertEquals(
            "attaching the entity must not close the follow-up window the pending kind planned",
            listOf(
                ListeningOutput.Listen(ListeningMode.CARD, CARD_WAIT_MS),
                ListeningOutput.Cancel,
                ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L),
            ),
            f.listening.outputs.toList(),
        )
    }

    // --- B4: reply-presentation observer (Sections 4.8/4.10, AV-04) ---
    // Only the turn's REPLY message at audio start (or at display for typed/TTS-off turns)
    // may publish; unplayed, cancelled, stale and non-REPLY speech never does.

    @Test
    fun `reply presentation publishes once at audio start with token turn id and full text`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(f.stage.onTurnOutput(f.output(turnId = 7L, finalReply = "Albert Heijn Damrak is open."), turnToken = token))
        assertTrue("enqueued speech is not yet heard", f.replyPresentations.isEmpty())

        f.speech.lastHandle().fireStart(0)
        f.speech.lastHandle().fireStart(0)

        assertEquals(
            listOf(ReplyPresentation(token, 7L, "Albert Heijn Damrak is open.")),
            f.replyPresentations.toList(),
        )
    }

    @Test
    fun `wait cue audio start never publishes a reply presentation`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.advance(2_500)
        f.speech.lastHandle().fireStart(0)
        assertTrue(f.replyPresentations.isEmpty())

        assertTrue(f.stage.onTurnOutput(f.output(finalReply = "Done now."), turnToken = token))
        f.speech.lastHandle().fireStart(0)
        assertEquals(listOf("Done now."), f.replyPresentations.map { it.text })
    }

    @Test
    fun `typed turn publishes the reply presentation at display with no speech queue`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.TYPED)
        assertTrue(
            f.stage.onTurnOutput(
                f.output(origin = TurnOrigin.TYPED, turnId = 3L, finalReply = "Shown, not spoken."),
                turnToken = token,
            ),
        )

        assertTrue(f.speech.handles.isEmpty())
        assertEquals(listOf(ReplyPresentation(token, 3L, "Shown, not spoken.")), f.replyPresentations.toList())
    }

    @Test
    fun `tts off voice turn publishes the reply presentation at display`() {
        val f = Fixture()
        f.speech.enabled = false
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(f.stage.onTurnOutput(f.output(turnId = 4L, finalReply = "Displayed only."), turnToken = token))

        assertEquals(listOf(ReplyPresentation(token, 4L, "Displayed only.")), f.replyPresentations.toList())
    }

    @Test
    fun `interrupt before audio start and a late start publish no reply presentation`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(f.stage.onTurnOutput(f.output(finalReply = "Never heard."), turnToken = token))
        val handle = f.speech.lastHandle()

        f.stage.interrupt()
        handle.fireStart(0)

        assertTrue("a cancelled reply was never presented", f.replyPresentations.isEmpty())
    }

    @Test
    fun `session end before audio start and a late start publish no reply presentation`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(f.stage.onTurnOutput(f.output(finalReply = "Never heard."), turnToken = token))
        val handle = f.speech.lastHandle()

        f.stage.onSessionEnded()
        handle.fireStart(0)

        assertTrue("a session-ended reply was never presented", f.replyPresentations.isEmpty())
    }

    @Test
    fun `stale token output publishes no reply presentation`() {
        val f = Fixture()
        val stale = f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.stage.onTurnStarted(TurnOrigin.VOICE)

        assertFalse(f.stage.onTurnOutput(f.output(finalReply = "Stale reply."), turnToken = stale))
        assertTrue(f.replyPresentations.isEmpty())
    }

    @Test
    fun `stall fallback shows the anchored card without publishing a reply presentation`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        // The reply is queued but its audio never starts: at 4 s the stall fallback fires the
        // FINAL_REPLY anchored card. That fallback presents the card only — the reply itself
        // was never heard, so it must publish no reply presentation.
        assertTrue(
            f.stage.onTurnOutput(
                f.output(
                    finalReply = "Never heard.",
                    surfaces = listOf(SurfaceRequest.Show(entityCard(), SurfaceAnchor.FINAL_REPLY)),
                ),
                turnToken = token,
            ),
        )

        f.advance(3_999)
        assertTrue(f.surface.shown.isEmpty())
        f.advance(1)

        assertEquals(listOf("k1"), shownIds(f))
        assertTrue("the stall fallback never presents the unheard reply", f.replyPresentations.isEmpty())
    }

    @Test
    fun `cards-off spoken list message does not publish a second reply presentation`() {
        val f = Fixture()
        f.settings.setCardsEnabled(false)
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(
            f.stage.onTurnOutput(
                f.output(
                    finalReply = "Which place?",
                    surfaces = listOf(SurfaceRequest.Show(listCard(rows = 2), SurfaceAnchor.FINAL_REPLY)),
                ),
                turnToken = token,
            ),
        )
        val handle = f.speech.lastHandle()
        assertEquals(2, handle.spokenTexts().size)

        handle.fireStart(0)
        handle.fireStart(1)

        assertEquals(
            listOf(ReplyPresentation(token, 1L, "Which place?")),
            f.replyPresentations.toList(),
        )
    }

    @Test
    fun `call announcement audio start publishes no reply presentation`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(
            f.stage.onTurnOutput(
                f.output(
                    finalReply = null,
                    startedCall = true,
                    callAnnouncement = CallAnnouncement("Anna de Vries", "mobile"),
                    pendingDial = dialRequest(),
                ),
                turnToken = token,
            ),
        )

        f.speech.lastHandle().fireStart(0)

        assertTrue("an announcement is not the model reply", f.replyPresentations.isEmpty())
    }

    // --- Round 3: reading dwell (CloseAfter), terminal taps, trimmed spoken text ---

    @Test
    fun `reading dwell clamps at 4s in the middle and at 12s`() {
        val policy = ListeningPolicy()
        // 1 char: 2 s + 50 ms is below the floor, so the 4 s clamp wins.
        assertEquals(
            ListeningPlan.CloseAfter(4_000L),
            policy.plan(ListeningHint.STATEMENT, null, 0, displayedChars = 1),
        )
        // 40 chars: exactly at the floor (2 s + 40 * 50 ms).
        assertEquals(
            ListeningPlan.CloseAfter(4_000L),
            policy.plan(ListeningHint.CLOSE_AFTER_SPEECH, null, 8, displayedChars = 40),
        )
        // 100 chars: the mid-range formula, 2 s + 5 s.
        assertEquals(
            ListeningPlan.CloseAfter(7_000L),
            policy.plan(ListeningHint.STATEMENT, null, 0, displayedChars = 100),
        )
        // 1000 chars: far past the ceiling, so the 12 s clamp wins.
        assertEquals(
            ListeningPlan.CloseAfter(12_000L),
            policy.plan(ListeningHint.STATEMENT, null, 0, displayedChars = 1_000),
        )
        // No displayed text: no dwell, the old immediate-close plans.
        assertEquals(ListeningPlan.Close, policy.plan(ListeningHint.STATEMENT, null, 0, displayedChars = 0))
        assertEquals(ListeningPlan.Close, policy.plan(ListeningHint.CLOSE_AFTER_SPEECH, null, 8, displayedChars = 0))
    }

    @Test
    fun `follow-up wins over the dwell when longer and the dwell wins when the follow-up is shorter`() {
        val policy = ListeningPolicy()
        // Dwell for 10 chars is the 4 s clamp; the 8 s follow-up is longer and opens a window.
        assertEquals(
            ListeningPlan.Listen(ListeningMode.FOLLOW_UP, 8_000L),
            policy.plan(ListeningHint.STATEMENT, null, 8, displayedChars = 10),
        )
        // Dwell for 100 chars is 7 s; the 5 s follow-up is shorter, so the window is the dwell.
        assertEquals(
            ListeningPlan.Listen(ListeningMode.FOLLOW_UP, 7_000L),
            policy.plan(ListeningHint.STATEMENT, null, 5, displayedChars = 100),
        )
        // A question keeps its 15 s window: the 12 s dwell ceiling never beats it.
        assertEquals(
            ListeningPlan.Listen(ListeningMode.QUESTION, 15_000L),
            policy.plan(ListeningHint.QUESTION, null, 8, displayedChars = 1_000),
        )
        // The close-after-speech hint ignores the follow-up setting entirely.
        assertEquals(
            ListeningPlan.CloseAfter(7_000L),
            policy.plan(ListeningHint.CLOSE_AFTER_SPEECH, null, 8, displayedChars = 100),
        )
    }

    /** A TTS-off voice turn whose displayed reply arms a reading dwell (follow-up 0). */
    private fun dwellFixture(reply: String = "x".repeat(100)): Fixture {
        val f = Fixture()
        f.speech.enabled = false
        f.settings.setFollowUpSeconds(0)
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(f.stage.onTurnOutput(f.output(finalReply = reply), turnToken = token))
        assertTrue("the dwell hold reports nothing yet, was: ${f.listening.outputs}", f.listening.outputs.isEmpty())
        assertFalse("a close-only dwell hold is not an open listening window", f.stage.isListeningWindowOpen())
        return f
    }

    @Test
    fun `tts off displayed reply with follow-up 0 closes after the dwell instead of at once`() {
        for ((chars, dwellMs) in listOf(1 to 4_000L, 100 to 7_000L, 1_000 to 12_000L)) {
            val f = dwellFixture("x".repeat(chars))
            f.advance(dwellMs - 1)
            assertTrue("no close before the ${dwellMs}ms dwell for $chars chars", f.listening.outputs.isEmpty())
            f.advance(1)
            assertEquals(
                "the dwell for $chars chars ends in exactly one Close",
                listOf(ListeningOutput.Close),
                f.listening.outputs.toList(),
            )
        }
    }

    @Test
    fun `tts off displayed reply with a longer follow-up opens the follow-up window at once`() {
        val f = Fixture()
        f.speech.enabled = false
        f.settings.setFollowUpSeconds(8)
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(f.stage.onTurnOutput(f.output(finalReply = "x".repeat(100)), turnToken = token))

        assertEquals(
            listOf(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L)),
            f.listening.outputs.toList(),
        )
        assertTrue(f.stage.isListeningWindowOpen())
    }

    @Test
    fun `a new turn cancels the reading dwell silently with no Cancel and no later Close`() {
        val f = dwellFixture()

        f.stage.onTurnStarted(TurnOrigin.VOICE)
        f.advance(20_000)

        assertTrue("a close-only hold is dropped silently, was: ${f.listening.outputs}", f.listening.outputs.isEmpty())
    }

    @Test
    fun `new speech cancels the reading dwell silently with no Cancel and no later Close`() {
        val f = dwellFixture()
        f.speech.enabled = true

        // Non-terminal app speech (multiple matches): starting the batch cancels the dwell
        // hold silently, and its drain plans no listening output of its own. (StopAdded would
        // be wrong here: it is terminal and legitimately closes at the drain.)
        f.stage.announceButtonConfirmation(ButtonConfirmation.MultipleMatches)
        val handle = f.speech.lastHandle()
        handle.fireStart(0)
        handle.fireEnd(0)
        handle.fireDrained()
        f.advance(20_000)

        assertTrue("speech replaces the hold silently, was: ${f.listening.outputs}", f.listening.outputs.isEmpty())
    }

    @Test
    fun `a local utterance cancels the reading dwell silently with no Cancel and no later Close`() {
        val f = dwellFixture()

        f.stage.dropListeningWindow()
        f.advance(20_000)

        assertTrue("a local utterance drops the hold silently, was: ${f.listening.outputs}", f.listening.outputs.isEmpty())
    }

    @Test
    fun `session end cancels the reading dwell silently with no Cancel and no later Close`() {
        val f = dwellFixture()

        f.stage.onSessionEnded()
        f.advance(20_000)

        assertTrue("session end drops the hold silently, was: ${f.listening.outputs}", f.listening.outputs.isEmpty())
    }

    @Test
    fun `a spoken terminal tap closes the session at drain after cancelling the retained window`() {
        val f = Fixture()
        f.runToDrain(f.output(listening = ListeningHint.STATEMENT))
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L)), f.listening.outputs.toList())

        f.stage.announceButtonConfirmation(ButtonConfirmation.RouteStarted(6))
        val handle = f.speech.lastHandle()
        handle.fireStart(0)
        assertEquals(
            "the tap phrase cancels the retained window but does not close before it drains",
            listOf(
                ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L),
                ListeningOutput.Cancel,
            ),
            f.listening.outputs.toList(),
        )
        handle.fireEnd(0)
        handle.fireDrained()

        assertEquals(
            listOf(
                ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L),
                ListeningOutput.Cancel,
                ListeningOutput.Close,
            ),
            f.listening.outputs.toList(),
        )
        assertFalse(f.stage.isListeningWindowOpen())
    }

    @Test
    fun `a terminal tap with speech off plans CloseAfter for the reading dwell`() {
        val f = Fixture()
        f.speech.enabled = false

        f.stage.announceButtonConfirmation(ButtonConfirmation.StopAdded)

        assertTrue("nothing closes while the phrase is still readable", f.listening.outputs.isEmpty())
        assertFalse(f.stage.isListeningWindowOpen())
        f.advance(3_999)
        assertTrue(f.listening.outputs.isEmpty())
        f.advance(1)
        assertEquals(listOf(ListeningOutput.Close), f.listening.outputs.toList())
    }

    @Test
    fun `a terminal tap with a blank phrase still plans the close at once`() {
        val phrases = mockk<PhraseCatalog> {
            every { routeStarted(any(), any()) } returns ""
        }
        val f = Fixture(phrases)

        f.stage.announceButtonConfirmation(ButtonConfirmation.RouteStarted(6))

        assertEquals("a blank terminal phrase must not keep the retained window", listOf(ListeningOutput.Close), f.listening.outputs.toList())
        assertTrue("no speech batch for a blank phrase", f.speech.handles.isEmpty())
        assertFalse(f.stage.isListeningWindowOpen())
    }

    @Test
    fun `reply presentation carries the trimmed spoken text`() {
        val f = Fixture()
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(
            f.stage.onTurnOutput(
                f.output(finalReply = "  Albert Heijn Damrak is open.  "),
                turnToken = token,
            ),
        )

        f.speech.lastHandle().fireStart(0)

        assertEquals(listOf("Albert Heijn Damrak is open."), f.replyPresentations.map { it.text })
        assertEquals(listOf("Albert Heijn Damrak is open."), f.transcript.replyLines.toList())
    }

    @Test
    fun `reply presentation uses the backstop-trimmed spoken text not the displayed text`() {
        val f = Fixture()
        f.movingKmh = 50
        f.settings.setReplyStyle(ReplyStyle.BRIEF)
        val reply = "One sentence here. Two sentence here. Three sentence here. Albert Heijn Damrak is open."
        val token = f.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(f.stage.onTurnOutput(f.output(finalReply = reply), turnToken = token))

        f.speech.lastHandle().fireStart(0)

        val kept = "One sentence here. Two sentence here. Three sentence here."
        assertEquals(listOf(kept), f.replyPresentations.map { it.text })
        assertFalse(
            "a name only in the trimmed-away sentence is not in the spoken text",
            f.replyPresentations.single().text.contains("Albert Heijn Damrak"),
        )
        assertEquals("the transcript still shows the full reply", listOf(reply), f.transcript.replyLines.toList())
    }

    companion object {
        private val QUESTION_WAIT_MS =
            AssistantBudgets.answerWindowMs(AssistantBudgets.QUESTION_LISTEN_MS, longWait = true)
        private val CARD_WAIT_MS =
            AssistantBudgets.answerWindowMs(AssistantBudgets.CARD_LISTEN_MS, longWait = true)
        const val WALL_EPOCH_MS: Long = 1_700_000_000_000L
    }
}
