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

    private inner class Fixture {
        val mono = FakeClock(startMs = 0L)
        val wall = FakeClock(startMs = WALL_EPOCH_MS)
        val scheduler = VirtualScheduler(mono)
        val speech = FakeStageSpeech()
        val surface = FakeCardSurface()
        val transcript = RecordingTranscript()
        val listening = RecordingListening()
        val dialer = RecordingDialer()
        val surfaceEvents: MutableList<SurfaceEvent> = ArrayList()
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
            onSurfaceEvent = { event -> surfaceEvents += event },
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
            ListeningPlan.Listen(ListeningMode.FOLLOW_UP, 30_000L),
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
    fun `question hint opens a 15s listening window that closes on timeout`() {
        val f = Fixture()
        f.runToDrain(f.output(listening = ListeningHint.QUESTION))
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.QUESTION, 15_000L)), f.listening.outputs)
        assertTrue(f.stage.isListeningWindowOpen())

        f.advance(14_999)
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
        assertEquals(listOf(ListeningOutput.Listen(ListeningMode.CARD, 30_000L)), f.listening.outputs)

        f.advance(25_000)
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

    companion object {
        const val WALL_EPOCH_MS: Long = 1_700_000_000_000L
    }
}
