package com.bydmate.app.voice

import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.voice.online.TtsPcm
import com.bydmate.app.voice.online.awaitTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The voice or engine is changed ([TtsEngine.reload]) while the assistant speaks outside a
 * message read-out, over [ReloadRig].
 *
 * Adversary angles: a microphone or media left held by a queue that never drains, a turn lost to
 * its wait cue, a confirmation card taken away, a waiting phrase lost or doubled, a session left
 * open or closed under an answer window, and a call that is never dialled.
 */
class SpeechReloadTest {

    private val rig = ReloadRig()
    private val stage = rig.stage

    @After
    fun tearDown() = rig.close()

    private fun output(reply: String, surfaces: List<SurfaceRequest> = emptyList()) =
        TurnOutput.cancelled(TurnOrigin.VOICE).copy(
            turnId = 1L,
            outcome = TurnOutcome.COMPLETED,
            finalReply = reply,
            surfaces = surfaces,
        )

    private fun answer(reply: String, surfaces: List<SurfaceRequest> = emptyList()) {
        val token = stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(stage.onTurnOutput(output(reply, surfaces), turnToken = token))
    }

    private fun assertAnswerDropped() {
        assertFalse("speaking", rig.tracked.speaking.value)
        assertFalse("reply active", rig.tracked.replyActive.value)
        assertFalse("the Stage still speaks", stage.isSpeaking())
        assertEquals(listOf("pause", "resume"), rig.media.toList())
        assertEquals(1, rig.listening.count { it == ListeningOutput.Close })
        assertEquals(1, rig.interruptions.get())
    }

    private fun reloadDuringAnswer() {
        rig.tracked.reload()

        assertAnswerDropped()
        assertEquals(1, rig.interruptedLines().size)
        rig.releaseSynthesis()
        rig.engine.awaitPlaybackDrained()
        assertAnswerDropped()
        assertEquals("no second line", 0, rig.interruptedLines().size)
    }

    @Test
    fun `a reload during a local answer frees media and ends the answer`() {
        rig.isSynthesisHeld = true
        answer("It is twenty degrees outside.")
        rig.soundLocally()

        reloadDuringAnswer()
    }

    @Test
    fun `a reload during an online answer frees media and ends the answer`() {
        rig.isOnline = true
        rig.isAudioSounding = true
        answer("It is twenty degrees outside.")
        rig.awaitSound()

        reloadDuringAnswer()
    }

    @Test
    fun `a reload during an answer that fell back to the local voice frees media and ends it`() {
        rig.isOnline = true
        rig.backend.synthesizeBehavior = { error("provider down") }
        rig.isSynthesisHeld = true
        answer("It is twenty degrees outside.")
        rig.soundLocally()

        reloadDuringAnswer()
    }

    @Test
    fun `a reload during the wait cue keeps the turn, whose reply is spoken with the new voice`() {
        rig.isSynthesisHeld = true
        val token = stage.onTurnStarted(TurnOrigin.VOICE)
        rig.advance(WAIT_CUE_ADVANCE_MS)
        rig.soundLocally()

        rig.isOnline = true
        rig.tracked.reload()

        assertFalse(rig.tracked.speaking.value)
        assertEquals("the turn still runs: no close", emptyList<ListeningOutput>(), rig.listening.toList())
        rig.releaseSynthesis()
        rig.engine.awaitPlaybackDrained()
        rig.primeTrack()
        assertTrue("the turn survived", stage.onTurnOutput(output("The route is ready."), turnToken = token))
        rig.awaitListening()

        assertEquals(listOf("The route is ready."), rig.backend.synthTexts.toList())
        assertFalse(stage.isSpeaking())
        assertEquals(emptyList<String>(), rig.interruptedLines())
    }

    @Test
    fun `a reload with a confirmation card on screen keeps the card`() {
        val card = ConfirmationCard(
            id = "k9",
            title = "Call Anna?",
            buttons = listOf(ConfirmationCardButton("Cancel", ConfirmationAction.Cancel)),
            action = SensitiveActionKind.CALL,
            target = ActionTarget.Entity(EntityRef.of(EntityKind.CONTACT, 1)),
        )
        rig.isOnline = true
        rig.isAudioSounding = true
        answer("Shall I call Anna?", listOf(SurfaceRequest.Show(card, SurfaceAnchor.FINAL_REPLY)))
        assertTrue("card never shown", rig.cardShown.await(ReloadRig.AWAIT_S, TimeUnit.SECONDS))

        rig.tracked.reload()

        assertEquals(card.id, stage.visibleCard()?.id)
        assertTrue("hidden: ${rig.cards.hidden}", rig.cards.hidden.isEmpty())
        assertTrue("the card or its proposal ended: ${rig.surfaceEvents}", rig.surfaceEvents.none { it.ends(card.id) })
    }

    private fun Any.ends(cardId: String): Boolean =
        toString().let { cardId in it && ("Dropped" in it || "Closed" in it || "Expired" in it) }

    @Test
    fun `a waiting phrase is spoken once with the new voice and the session closes after it`() {
        rig.isSynthesisHeld = true
        answer("It is twenty degrees outside.")
        rig.soundLocally()
        assertTrue(stage.announceAppPhrase("It was not sent."))
        val phraseGate = CountDownLatch(1)
        rig.backend.synthesizeBehavior = {
            phraseGate.await(ReloadRig.AWAIT_S, TimeUnit.SECONDS)
            TtsPcm(FloatArray(ReloadRig.RECORDING_FRAMES), ReloadRig.RATE)
        }

        rig.isOnline = true
        rig.tracked.reload()
        rig.releaseSynthesis()
        rig.engine.awaitPlaybackDrained()
        rig.primeTrack()
        assertEquals("not before the phrase was heard", emptyList<ListeningOutput>(), rig.listening.toList())
        phraseGate.countDown()

        assertEquals(ListeningOutput.Close, rig.awaitListening())
        awaitTrue { !rig.tracked.replyActive.value }
        assertEquals(listOf("It was not sent."), rig.backend.synthTexts.toList())
        assertEquals(listOf<ListeningOutput>(ListeningOutput.Close), rig.listening.toList())
        assertFalse(stage.isSpeaking())
        assertEquals(1, rig.interruptedLines().size)
    }

    @Test
    fun `a reload during a ringing call announcement still opens the answer window`() {
        rig.isOnline = true
        rig.isAudioSounding = true
        val opened = AtomicInteger()
        assertTrue(stage.announceAppPhrase("Anna is calling.", null) { opened.incrementAndGet() })
        rig.awaitSound()

        rig.tracked.reload()

        assertEquals(1, opened.get())
        assertEquals("no close under the answer window", emptyList<ListeningOutput>(), rig.listening.toList())
        assertFalse(stage.isSpeaking())
        assertFalse(rig.tracked.speaking.value)
    }

    @Test
    fun `a reload during an outgoing call announcement still dials by the deadline`() {
        rig.isOnline = true
        rig.isAudioSounding = true
        val request = DialRequest("+31612345678", "Anna", mode = DialMode.entries.first())
        stage.announceCall(CallAnnouncement("Anna"), request)
        rig.awaitSound()

        rig.tracked.reload()
        rig.advance(AssistantBudgets.CALL_DIAL_DEADLINE_MS + 1)

        assertEquals(listOf(request), rig.dialled.toList())
    }

    private companion object {
        /** Past the 2.5 s wait-cue delay. */
        const val WAIT_CUE_ADVANCE_MS = 3_000L
    }
}
