package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.AssistantBudgets
import android.content.Context
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakeDialerPort
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.voice.AnswerIntent
import com.bydmate.app.assistant.voice.AnswerMatcher
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.PhoneMissedCall
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.util.appLocalizedContext
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * P12-T1 (plan Sections 4.7.2-4.7.4): ringing interrupts speech, announces only per the
 * incoming/unknown settings (separate from the outgoing `assistant_announce_calls`), opens
 * a bounded answer window whose final-utterance intents drive `call_control`, and a missed
 * call shows the strip with Call back only when the caller has a dialable number.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class IncomingCallAnnouncerTest {

    private class Fixture(scope: CoroutineScope, callsAllowed: Boolean? = null) {
        val context: Context = RuntimeEnvironment.getApplication()
        val settings = AssistantSettings(FakeSharedPreferences())
        val stage: Stage = mockk(relaxed = true)
        val bridge: AssistantVoiceBridge = mockk(relaxed = true)
        val callControl: CallControlService = mockk(relaxed = true)
        val notifier: Notifier = mockk(relaxed = true)
        val dialer = FakeDialerPort()
        val phoneState = MutableStateFlow(
            PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 0L),
        )
        val missed = MutableSharedFlow<PhoneMissedCall>(extraBufferCapacity = 4)
        val entities = EntityStore()
        var hasEntityStore = true
        var poweredFlag = true
        var canControlFlag = false
        var callActiveFlag = false
        val events = mutableListOf<String>()
        val beQuietCalls = mutableListOf<Unit>()
        val phrases = mutableListOf<String>()
        val windows = mutableListOf<ListeningOutput.Listen>()
        val stripSlot = slot<StripSpec>()
        val dialSlot = slot<DialRequest>()

        // Production calls answer(onResult)/decline(onResult) with its own lambda
        // (IncomingCallAnnouncer.takeRingingCall); capture it instead of verifying by
        // lambda identity — MockK's eq on two distinct lambda instances never matches.
        val answerSlot = slot<(Boolean) -> Unit>()
        val declineSlot = slot<(Boolean) -> Unit>()

        val announcer = IncomingCallAnnouncer(
            settings = settings,
            stage = stage,
            bridge = bridge,
            callControl = callControl,
            notifier = notifier,
            dialer = dialer,
            phoneCallState = phoneState,
            missedCalls = missed,
            entities = { if (hasEntityStore) entities else null },
            powered = { poweredFlag },
            events = CallEventSink { events += it },
            beQuiet = BeQuietSink { beQuietCalls += Unit },
            scope = scope,
            context = context,
            // Null keeps the production default (allowed) used by every pre-existing case;
            // false drives the SET-03 calls-off gate.
            phoneContent = callsAllowed?.let { allowed ->
                mockk<com.bydmate.app.assistant.core.PhoneContentAccess> {
                    every { allows(any()) } returns allowed
                }
            },
        )

        init {
            every { stage.announceAppPhrase(capture(phrases), any()) } returns false
            // CLL-01 path (announcement + drained callback): capture the phrase the same way
            // and return false (speech unavailable) so the production fallback opens the
            // answer window at once, as these tests drive handle()/timeout, not drain order
            // (drain ordering is pinned in CallsReadinessW15Test).
            every { stage.announceAppPhrase(capture(phrases), any(), any()) } returns false
            // CLL-09: the answer offer now also requires a microphone that can really open;
            // a relaxed bridge mock returns false for it, which would suppress every window.
            every { bridge.canOpenMicrophone() } returns true
            every { bridge.openDirectWindow(any(), capture(windows), any()) } just Runs
            every { bridge.closeDirectWindow(any()) } returns true
            every { notifier.show(capture(stripSlot)) } just Runs
            every { stage.announceCall(any(), capture(dialSlot)) } just Runs
            every { callControl.canControl() } answers { canControlFlag }
            every { callControl.isCallActive() } answers { callActiveFlag }
            every { callControl.answer(capture(answerSlot)) } just Runs
            every { callControl.decline(capture(declineSlot)) } just Runs
            every { callControl.hangup() } just Runs
            settings.setVoiceLanguage(VoiceLanguage.EN)
            // The window tests below rely on the voice-answer offer being on; tests that
            // expect no window switch it off explicitly before ringing. (The production
            // default is now off, so it cannot be left to the fixture default.)
            settings.setCallsVoiceAnswer(true)
        }

        fun ringing(name: String? = null, number: String? = null, tsMs: Long = 0L) {
            phoneState.value = PhoneCallStateEvent(
                state = PhoneCallState.RINGING,
                tsMs = tsMs,
                name = name,
                number = number,
            )
        }

        fun idle() {
            phoneState.value = PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 0L)
        }
    }

    @Test
    fun `ringing known caller interrupts speech once and announces`() = runTest {
        val f = Fixture(backgroundScope)
        f.settings.setCallsVoiceAnswer(false)
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()
        // Differing tsMs so the StateFlow emits again: the announcer's own dedupe guard
        // (same ringing caller) is what must suppress the second interrupt/announcement.
        f.ringing(name = "Anna de Vries", tsMs = 1L)
        runCurrent()

        assertEquals(listOf("Anna de Vries is calling."), f.phrases)
        verify(exactly = 1) { f.bridge.interruptForCall() }
        verify(exactly = 0) { f.bridge.openDirectWindow(any(), any(), any()) }
    }

    @Test
    fun `incoming announcement setting is separate from the outgoing announce setting`() = runTest {
        val f = Fixture(backgroundScope)
        f.settings.setCallsVoiceAnswer(false)
        f.settings.setAnnounceCalls(false)
        f.settings.setCallsAnnounceIncoming(true)
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()
        assertEquals(listOf("Anna de Vries is calling."), f.phrases)

        f.idle()
        runCurrent()
        f.settings.setCallsAnnounceIncoming(false)
        f.settings.setAnnounceCalls(true)
        f.ringing(name = "Anna de Vries")
        runCurrent()
        assertEquals(listOf("Anna de Vries is calling."), f.phrases)
        verify(exactly = 2) { f.bridge.interruptForCall() }
    }

    @Test
    fun `unknown number caller needs the unknown setting and a hidden caller is never announced`() = runTest {
        val f = Fixture(backgroundScope)
        f.settings.setCallsVoiceAnswer(false)
        f.settings.setCallsAnnounceUnknown(false)
        runCurrent()

        f.ringing(number = "+31 6 1111 4821")
        runCurrent()
        assertTrue(f.phrases.isEmpty())

        f.idle()
        runCurrent()
        f.settings.setCallsAnnounceUnknown(true)
        f.ringing(number = "+31 6 1111 4821")
        runCurrent()
        // The spoken caller is the raw full number; only the model-facing name is masked
        // ("number ending 4821"). Root if this sees the masked form: callerOf routes the
        // number through ContextSanitizer.name, which masks phone numbers - spoken must
        // use the cleaned-but-unmasked form while modelName stays masked.
        assertEquals(listOf("+31 6 1111 4821 is calling."), f.phrases)

        f.idle()
        runCurrent()
        f.ringing()
        runCurrent()
        assertEquals(1, f.phrases.size)
        verify(exactly = 3) { f.bridge.interruptForCall() }
    }

    @Test
    fun `voice answer window answers and declines through call control then closes`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()
        assertEquals(listOf("Anna de Vries is calling. Answer?"), f.phrases)
        val window = f.windows.single()
        assertEquals(ListeningMode.QUESTION, window.mode)
        assertEquals("the owner's ringing window with the longer wait", 40_000L, window.windowMs)

        assertTrue(f.announcer.handle(AnswerIntent.ANSWER))
        // Any callback counts here; the captured one is exercised below (lambda identity
        // is never compared — distinct lambda instances are never eq).
        verify(exactly = 1) { f.callControl.answer(any()) }
        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }
        // Success callback: production's onResult(true) is a no-op (no retry phrase,
        // no new window) — an empty/stub lambda accidentally passed would also pass this,
        // so the failure branch below is what pins the wiring.
        f.answerSlot.captured(true)
        runCurrent()
        assertEquals(listOf("Anna de Vries is calling. Answer?"), f.phrases)
        assertEquals(1, f.windows.size)
        // D-16/CLL-10: the window was consumed, but the same call still rings and the
        // announcement has finished, so an explicit answer is taken again (the CLL-10
        // retry rule) and `answer` is invoked a second time; no window remains to close.
        assertTrue(f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 2) { f.callControl.answer(any()) }
        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }

        f.ringing(name = "Jan Bakker")
        runCurrent()
        assertTrue(f.announcer.handle(AnswerIntent.DECLINE))
        verify(exactly = 1) { f.callControl.decline(any()) }
        verify(exactly = 2) { f.bridge.closeDirectWindow(any()) }

        // Failure callback (CLL-10): production's onResult(false), while the same call
        // still rings, speaks the brief failure + answer prompt and reopens the window.
        // Last step of the test so the reopened window disturbs no earlier counts.
        f.declineSlot.captured(false)
        runCurrent()
        val catalog = PhraseCatalog()
        assertEquals(
            catalog.writeFailed(VoiceLanguage.EN) + " " + catalog.answerPrompt(VoiceLanguage.EN),
            f.phrases.last(),
        )
        assertEquals(3, f.windows.size)
    }

    @Test
    fun `closed ringing window lets the utterance fall through to a normal turn`() = runTest {
        val f = Fixture(backgroundScope)
        f.settings.setCallsVoiceAnswer(false)
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()

        assertFalse(f.announcer.handle(AnswerIntent.YES))
        verify(exactly = 0) { f.callControl.answer(any()) }
    }

    @Test
    fun `with the longer wait off the ringing window is 20 s`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        f.settings.setQuestionLongWait(false)
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()
        assertEquals(20_000L, f.windows.single().windowMs)
        advanceTimeBy(19_999L)
        runCurrent()
        verify(exactly = 0) { f.bridge.closeDirectWindow(any()) }
        advanceTimeBy(2L)
        runCurrent()
        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }
    }

    @Test
    fun `answer window times out and closes listening but an explicit ringing answer is still taken`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()
        advanceTimeBy(AssistantBudgets.answerWindowMs(AssistantBudgets.RING_ANSWER_LISTEN_MS, longWait = true) - 1)
        runCurrent()
        verify(exactly = 0) { f.bridge.closeDirectWindow(any()) }

        advanceTimeBy(2L)
        runCurrent()
        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }
        // D-16/L-5: the timeout ends the listening window (microphone above), but an
        // explicit "answer" while the phone still rings is accepted until ringing ends.
        assertTrue(f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 1) { f.callControl.answer(any()) }
        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }
    }

    @Test
    fun `Dutch and English final utterances drive answer and decline-hangup intent`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        // NOTE: callActiveFlag must stay false until the ringing window is open - while a
        // call is active a ringing push is call-waiting and ignored (CLL-03), so setting it
        // here suppressed the announcement/window entirely (on top of the canOpenMicrophone
        // gate). It is raised below, where the HANG_UP intent needs an active call.
        runCurrent()
        val matcher = AnswerMatcher()

        assertEquals(AnswerIntent.ANSWER, matcher.match(VoiceLanguage.NL, "neem op"))
        assertEquals(AnswerIntent.DECLINE, matcher.match(VoiceLanguage.NL, "niet opnemen"))
        assertEquals(AnswerIntent.ANSWER, matcher.match(VoiceLanguage.EN, "pick up"))
        assertEquals(AnswerIntent.DECLINE, matcher.match(VoiceLanguage.EN, "decline"))
        assertEquals(null, matcher.match(VoiceLanguage.NL, "misschien"))

        f.ringing(name = "Anna de Vries")
        runCurrent()
        val intent = matcher.match(VoiceLanguage.NL, "neem op")!!
        assertTrue(f.announcer.handle(intent))
        verify(exactly = 1) { f.callControl.answer(any()) }

        // The captured production callback is really the announcer's onResult: its
        // failure branch (CLL-10) while the same call still rings speaks the brief
        // failure + answer prompt and reopens the window. Delivered BEFORE any call
        // becomes active, while the phone still rings (after activation the same
        // failure must stay silent — pinned by the next test).
        f.answerSlot.captured(false)
        runCurrent()
        val catalog = PhraseCatalog()
        assertEquals(
            catalog.writeFailed(VoiceLanguage.EN) + " " + catalog.answerPrompt(VoiceLanguage.EN),
            f.phrases.last(),
        )
        assertEquals(2, f.windows.size)

        f.callActiveFlag = true
        assertTrue(f.announcer.handle(AnswerIntent.HANG_UP))
        verify(exactly = 1) { f.callControl.hangup() }
    }

    @Test
    fun `CLL-10 a failure reported after the call became active is silent`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()
        assertTrue(f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 1) { f.callControl.answer(any()) }

        val phrasesBefore = f.phrases.toList()
        val windowsBefore = f.windows.size

        // The call is already off-hook when the failure lands: no retry phrase may be
        // spoken into the active call and no window may reopen (PG5/D-16).
        f.callActiveFlag = true
        f.answerSlot.captured(false)
        runCurrent()

        assertEquals(phrasesBefore, f.phrases)
        assertEquals(windowsBefore, f.windows.size)
        assertFalse(f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 1) { f.callControl.answer(any()) }
    }

    @Test
    fun `missed call shows strip with call back and the tap announces then dials`() = runTest {
        val f = Fixture(backgroundScope)
        runCurrent()

        f.missed.tryEmit(
            PhoneMissedCall(
                tsMs = 3_600_000L,
                number = "+31 6 1234 4821",
                name = "Anna de Vries",
            ),
        )
        runCurrent()

        val spec = f.stripSlot.captured
        assertEquals(VisibleStripKind.MISSED_CALL, spec.kind)
        assertEquals("Anna de Vries", spec.sender)
        assertNull("the strip outlives the conversation, so it names no ref", spec.ref)
        assertTrue(spec.canCallBack)
        assertFalse(spec.canPlay)
        assertNotNull(spec.onCallBack)
        assertEquals(listOf("missed call from Anna de Vries (c1)"), f.events)

        spec.onCallBack!!.invoke()
        runCurrent()

        assertEquals(listOf("+31 6 1234 4821"), f.dialer.preflightedNumbers)
        assertEquals("+31 6 1234 4821", f.dialSlot.captured.number)
        assertEquals("Anna de Vries", f.dialSlot.captured.name)
    }

    @Test
    fun `hidden missed caller has no call back on the strip`() = runTest {
        val f = Fixture(backgroundScope)
        runCurrent()

        f.missed.tryEmit(PhoneMissedCall(tsMs = 3_600_000L))
        runCurrent()

        val spec = f.stripSlot.captured
        assertEquals(VisibleStripKind.MISSED_CALL, spec.kind)
        // SET-13: production labels via appLocalizedContext() (app language, default
        // Russian), not the unlocalized application context.
        assertEquals(
            f.context.appLocalizedContext().getString(R.string.assistant_calls_unknown_caller),
            spec.sender,
        )
        assertFalse(spec.time.isNullOrBlank())
        assertFalse(spec.canCallBack)
        assertEquals(null, spec.onCallBack)
        assertEquals(listOf("missed call from unknown caller (c1)"), f.events)
        assertTrue(f.dialer.preflightedNumbers.isEmpty())
    }

    @Test
    fun `missed call strip stays hidden when switched off or the car is off`() = runTest {
        val off = Fixture(backgroundScope)
        off.settings.setCallsMissedStrip(false)
        runCurrent()
        off.missed.tryEmit(PhoneMissedCall(tsMs = 1L, number = "+31 6 1234 4821", name = "Anna"))
        runCurrent()
        verify(exactly = 0) { off.notifier.show(any()) }

        val dark = Fixture(backgroundScope)
        dark.poweredFlag = false
        runCurrent()
        dark.missed.tryEmit(PhoneMissedCall(tsMs = 1L, number = "+31 6 1234 4821", name = "Anna"))
        runCurrent()
        verify(exactly = 0) { dark.notifier.show(any()) }
    }

    @Test
    fun `be quiet mutes proactive speech and acknowledges without touching call control`() = runTest {
        val f = Fixture(backgroundScope)
        runCurrent()

        assertTrue(f.announcer.handle(AnswerIntent.BE_QUIET))

        assertEquals(1, f.beQuietCalls.size)
        assertEquals(listOf("OK, I'll stay quiet this drive."), f.phrases)
        verify(exactly = 0) { f.callControl.hangup() }
    }

    @Test
    fun `hang up intent without an active call falls through to a normal turn`() = runTest {
        val f = Fixture(backgroundScope)
        f.callActiveFlag = false
        f.canControlFlag = true
        runCurrent()

        assertFalse(f.announcer.handle(AnswerIntent.HANG_UP))
        verify(exactly = 0) { f.callControl.hangup() }
    }

    @Test
    fun `missed call before the first turn is recorded and the strip shows no ref`() = runTest {
        val f = Fixture(backgroundScope)
        f.hasEntityStore = false
        runCurrent()

        f.missed.tryEmit(
            PhoneMissedCall(tsMs = 3_600_000L, number = "+31 6 1234 4821", name = "Anna de Vries"),
        )
        runCurrent()

        val spec = f.stripSlot.captured
        assertEquals(VisibleStripKind.MISSED_CALL, spec.kind)
        assertTrue(spec.canCallBack)
        assertNotNull(spec.onCallBack)
        assertEquals(null, spec.ref)
        // CLL-13: the event is handed to the sink, which gives the caller a ref later.
        assertTrue(f.events.single().startsWith("missed call from Anna de Vries"))

        spec.onCallBack!!.invoke()
        runCurrent()
        assertEquals(listOf("+31 6 1234 4821"), f.dialer.preflightedNumbers)
    }

    @Test
    fun `L4 the ring swallows utterances only with voice answering on`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        f.settings.setCallsVoiceAnswer(false)
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()
        assertFalse("a button press while ringing must still work", f.announcer.isRinging())

        f.settings.setCallsVoiceAnswer(true)
        assertTrue(f.announcer.isRinging())
    }

    @Test
    fun `SET-03 calls switched off means no announcement window strip or swallowed answer`() = runTest {
        val f = Fixture(backgroundScope, callsAllowed = false)
        f.canControlFlag = true
        runCurrent()

        f.ringing(name = "Anna de Vries", number = "+31 6 1234 4821")
        runCurrent()

        assertTrue("calls off: nothing may be announced", f.phrases.isEmpty())
        assertTrue("calls off: the ringing state is not even entered", !f.announcer.isRinging())
        verify(exactly = 0) { f.bridge.interruptForCall() }
        verify(exactly = 0) { f.bridge.openDirectWindow(any(), any(), any()) }
        // Bare ringing words fall through to a normal turn instead of being swallowed.
        assertFalse(f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 0) { f.callControl.answer(any()) }

        f.missed.tryEmit(
            PhoneMissedCall(tsMs = 3_600_000L, number = "+31 6 1234 4821", name = "Anna de Vries"),
        )
        runCurrent()
        verify(exactly = 0) { f.notifier.show(any()) }
        assertTrue("calls off: no missed-call event either", f.events.isEmpty())
    }
}
