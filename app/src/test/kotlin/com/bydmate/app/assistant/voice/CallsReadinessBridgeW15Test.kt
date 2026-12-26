package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.fakes.FakeDialerPort
import com.bydmate.app.assistant.services.BeQuietSink
import com.bydmate.app.assistant.services.CallControlService
import com.bydmate.app.assistant.services.CallEventSink
import com.bydmate.app.assistant.services.IncomingCallAnnouncer
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.signals.CallState
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.PhoneMissedCall
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.voice.SelfEchoFilter
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * W-15 real-bridge halves: CLL-01 (real Stage + bridge + announcer: the announcement
 * plays to its drained end, only then does the answer window open a session, and the
 * window stays in question mode), CLL-04 starting-session half (close while the session
 * is still opening still ends closed) and CLL-07 (self-echo: an accepted answer said
 * after the prompt ended reaches the matcher in Dutch and English; the prompt's own
 * echo, captured during playback, does not answer).
 *
 * Logic verified: real [IncomingCallAnnouncer] over [P2Harness]'s real Stage and
 * bridge (FakeStageSpeech/FakeVoiceSessionPort test doubles), real
 * [AssistantVoiceBridge.openAnswerSession] epoch guard, real [SelfEchoFilter] with a
 * fake clock and real [AnswerMatcher] vocabulary.
 * Bugs documented: none.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CallsReadinessBridgeW15Test {

    private var harness: P2Harness? = null

    @After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    @Suppress("LongMethod") // CLL-01: announcement, end/drain, window open and question-mode checks in one scenario
    @Test
    fun `CLL-01 announcement plays to the end then the answer window opens and stays in question mode`() {
        val h = P2Harness().also { harness = it }
        h.bridge.attachSession(h.port)
        h.settings.setVoiceLanguage(VoiceLanguage.EN)
        h.settings.setCallsVoiceAnswer(true)

        val callControl = mockk<CallControlService>()
        every { callControl.canControl() } returns true
        every { callControl.isCallActive() } returns false
        every { callControl.applyRingingPush() } just runs
        val phoneState = MutableStateFlow(
            PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 0L),
        )
        val announcer = IncomingCallAnnouncer(
            settings = h.settings,
            stage = h.stage,
            bridge = h.bridge,
            callControl = callControl,
            notifier = mockk<Notifier>(relaxed = true),
            dialer = FakeDialerPort(),
            phoneCallState = phoneState,
            missedCalls = MutableSharedFlow<PhoneMissedCall>(extraBufferCapacity = 4),
            entities = { null },
            powered = { true },
            events = CallEventSink { },
            beQuiet = BeQuietSink { },
            scope = h.scope,
            context = RuntimeEnvironment.getApplication(),
        )
        h.bridge.setCallAnswerHandler(announcer)

        val stopCallsBefore = h.speech.stopCalls
        phoneState.value = PhoneCallStateEvent(
            state = PhoneCallState.RINGING,
            tsMs = 1_000L,
            name = "Anna de Vries",
            number = "+31 6 1234 4821",
        )

        P2Harness.awaitTrue {
            h.speech.allTexts().contains("Anna de Vries is calling. Answer?")
        }
        assertTrue(
            "no session may open while the announcement is still playing",
            h.port.openSessionCalls.isEmpty(),
        )
        assertEquals(1, h.speech.handles.size)
        assertFalse(h.speech.handles.single().superseded)

        // The announcement ends: audio end, then drained.
        val handle = h.speech.lastHandle()
        handle.fireStart(0)
        handle.fireEnd(0)
        handle.fireDrained()

        P2Harness.awaitTrue {
            h.port.openSessionCalls == listOf(ListeningMode.QUESTION to AssistantBudgets.answerWindowMs(AssistantBudgets.RING_ANSWER_LISTEN_MS, longWait = true))
        }
        assertEquals(
            "opening the window must not stop speech again to cut the announcement",
            stopCallsBefore,
            h.speech.stopCalls,
        )
        assertEquals(1, h.speech.handles.size)

        // The window stays in question mode: no Close output appears later.
        h.advance(5_000)
        assertTrue(
            "the answer window stays open in question mode",
            h.port.listeningOutputs.none { it is ListeningOutput.Close },
        )
    }

    @Test
    fun `CLL-04 a session closed while still starting ends closed and never listens`() {
        val h = P2Harness().also { harness = it }
        h.bridge.attachSession(h.port)
        h.port.sessionOpen = false
        h.port.openSessionHook = { _, _ ->
            // The call is answered while openSession is still in flight.
            h.bridge.closeVoiceSession()
            true
        }

        h.bridge.applyListening(
            ListeningOutput.Listen(
                mode = ListeningMode.QUESTION,
                windowMs = 20_000L,
                canOpenSession = true,
            ),
        )

        assertEquals(1, h.port.openSessionCalls.size)
        assertEquals(
            "the epoch guard re-closes the session that finished opening after the close",
            ListeningOutput.Close,
            h.port.listeningOutputs.last(),
        )
    }

    // ---------- take-over: M1 and M2 over the real bridge and Stage ----------

    @Test
    fun `M1 a call closes a session the bridge believes is already closed`() {
        val h = P2Harness().also { harness = it }
        h.bridge.attachSession(h.port)
        h.bridge.closeVoiceSession()
        // The driver's button opened a session; the bridge never saw a Listen for it.
        h.port.sessionOpen = true
        h.port.listeningOutputs.clear()

        h.bridge.stopForCall()

        assertTrue(h.port.listeningOutputs.contains(ListeningOutput.Close))
    }

    @Test
    fun `M2 an answered call stops speech and the write result is spoken after the call`() {
        val h = P2Harness().also { harness = it }
        h.bridge.attachSession(h.port)
        val callStates = MutableStateFlow(CallState())
        val previousProbe = CallActivityProbe.active
        CallActivityProbe.active = { callStates.value.busy }
        try {
            val announcer = IncomingCallAnnouncer(
                settings = h.settings,
                stage = h.stage,
                bridge = h.bridge,
                callControl = mockk<CallControlService>(relaxed = true),
                notifier = mockk<Notifier>(relaxed = true),
                dialer = FakeDialerPort(),
                phoneCallState = MutableStateFlow(PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 0L)),
                missedCalls = MutableSharedFlow<PhoneMissedCall>(),
                entities = { null },
                powered = { true },
                events = CallEventSink { },
                beQuiet = BeQuietSink { },
                scope = h.scope,
                context = RuntimeEnvironment.getApplication(),
                callStates = callStates,
            )
            h.bridge.setCallAnswerHandler(announcer)
            val phrase = "Het bericht is niet verzonden."
            h.stage.announceAppPhrase(phrase)
            assertEquals("precondition: the phrase is playing", 1, h.speech.allTexts().count { it == phrase })
            val stopsBefore = h.speech.stopCalls

            callStates.value = CallState(active = true)

            P2Harness.awaitTrue { h.speech.stopCalls > stopsBefore }
            assertEquals("nothing is spoken into the call", 1, h.speech.allTexts().count { it == phrase })

            callStates.value = CallState()

            P2Harness.awaitTrue { h.speech.allTexts().count { it == phrase } == 2 }
        } finally {
            CallActivityProbe.active = previousProbe
        }
    }

    // ---------- CLL-07: self-echo, both directions, Dutch and English ----------

    @Test
    fun `CLL-07 NL accepted answer after the prompt ended reaches the matcher prompt echo does not`() {
        var now = 1_000L
        val filter = SelfEchoFilter { now }
        filter.noteSpoken("Anna belt je. Neem je op?")
        now = 3_000L
        filter.onPlaybackEnd()

        // The prompt's own echo, captured during playback, is still an echo.
        now = 4_000L
        assertTrue(filter.isEcho("neem je op", captureAgeMs = 2_000L, acceptedAnswer = true))

        // The driver's accepted answer, said after the prompt ended, is not swallowed
        // even though both of its words occurred in the prompt.
        assertFalse(filter.isEcho("neem op", captureAgeMs = 0L, acceptedAnswer = true))
        assertEquals(
            AnswerIntent.ANSWER,
            AnswerMatcher().match(VoiceLanguage.NL, "neem op"),
        )
    }

    @Test
    fun `CLL-07 EN accepted answer after the prompt ended reaches the matcher prompt echo does not`() {
        var now = 1_000L
        val filter = SelfEchoFilter { now }
        filter.noteSpoken("Anna is calling. Pick up?")
        now = 3_000L
        filter.onPlaybackEnd()

        now = 4_000L
        assertTrue(
            filter.isEcho("anna is calling pick up", captureAgeMs = 2_000L, acceptedAnswer = true),
        )

        assertFalse(filter.isEcho("pick up", captureAgeMs = 0L, acceptedAnswer = true))
        assertEquals(
            AnswerIntent.ANSWER,
            AnswerMatcher().match(VoiceLanguage.EN, "pick up"),
        )
    }

    // CLL-07, every language (plan F4): for each of the 12 voice languages the prompt's
    // own echo — whole or in part, captured while/just as it played — is echo, while an
    // accepted ringing answer captured strictly after the prompt ended is not, and the
    // real matcher accepts that answer in that language.
    @Test
    fun `CLL-07 in every language prompt echo does not answer but an accepted answer after the prompt does`() {
        assertEquals(12, VoiceLanguage.entries.size)
        val catalog = PhraseCatalog()
        val matcher = AnswerMatcher(catalog)
        for (language in VoiceLanguage.entries) {
            var now = 1_000L
            val filter = SelfEchoFilter { now }
            val prompt = catalog.incomingCallAnnouncement(language, "Anna") + " " +
                catalog.answerPrompt(language)
            filter.noteSpoken(prompt)
            now = 3_000L
            filter.onPlaybackEnd()

            // Whole-prompt echo captured at the playback-end instant is still echo.
            assertTrue(
                "$language whole prompt echo at prompt end must be echo",
                filter.isEcho(prompt, captureAgeMs = 0L, acceptedAnswer = true),
            )
            // A part of the prompt captured during playback is still echo.
            val part = prompt.split(" ").filter { it.isNotBlank() }.take(2).joinToString(" ")
            assertTrue(
                "$language prompt part '$part' captured during playback must be echo",
                filter.isEcho(part, captureAgeMs = 2_000L, acceptedAnswer = true),
            )

            // The driver's accepted answer, captured after the prompt ended, is not
            // swallowed in any language, and the matcher takes it as ANSWER.
            now = 4_000L
            val answer = catalog.ringingVocabulary(language).answer.first()
            assertFalse(
                "$language accepted answer '$answer' after the prompt must not be echo",
                filter.isEcho(answer, captureAgeMs = 0L, acceptedAnswer = true),
            )
            assertEquals(
                "$language accepted answer '$answer' reaches the ringing matcher",
                AnswerIntent.ANSWER,
                matcher.matchRinging(language, answer),
            )
        }
    }
}
