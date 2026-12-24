package com.bydmate.app.assistant.services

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
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.voice.AnswerIntent
import com.bydmate.app.assistant.voice.AnswerMatcher
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.PhoneMissedCall
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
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

    private class Fixture(scope: CoroutineScope) {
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
        )

        init {
            every { stage.announceAppPhrase(capture(phrases), any()) } returns false
            every { bridge.openDirectWindow(any(), capture(windows), any()) } just Runs
            every { bridge.closeDirectWindow(any()) } returns true
            every { notifier.show(capture(stripSlot)) } just Runs
            every { stage.announceCall(any(), capture(dialSlot)) } just Runs
            every { callControl.canControl() } answers { canControlFlag }
            every { callControl.isCallActive() } answers { callActiveFlag }
            every { callControl.answer() } just Runs
            every { callControl.decline() } just Runs
            every { callControl.hangup() } just Runs
            settings.setVoiceLanguage(VoiceLanguage.EN)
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
        assertEquals(20_000L, window.windowMs)

        assertTrue(f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 1) { f.callControl.answer() }
        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }
        assertFalse(f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }

        f.ringing(name = "Jan Bakker")
        runCurrent()
        assertTrue(f.announcer.handle(AnswerIntent.DECLINE))
        verify(exactly = 1) { f.callControl.decline() }
        verify(exactly = 2) { f.bridge.closeDirectWindow(any()) }
    }

    @Test
    fun `closed ringing window lets the utterance fall through to a normal turn`() = runTest {
        val f = Fixture(backgroundScope)
        f.settings.setCallsVoiceAnswer(false)
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()

        assertFalse(f.announcer.handle(AnswerIntent.YES))
        verify(exactly = 0) { f.callControl.answer() }
    }

    @Test
    fun `answer window times out and stops accepting answers`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()
        advanceTimeBy(19_999L)
        runCurrent()
        verify(exactly = 0) { f.bridge.closeDirectWindow(any()) }

        advanceTimeBy(2L)
        runCurrent()
        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }
        assertFalse(f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 0) { f.callControl.answer() }
    }

    @Test
    fun `Dutch and English final utterances drive answer and decline-hangup intent`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        f.callActiveFlag = true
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
        verify(exactly = 1) { f.callControl.answer() }

        assertTrue(f.announcer.handle(AnswerIntent.HANG_UP))
        verify(exactly = 1) { f.callControl.hangup() }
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
        assertEquals("c1", spec.ref)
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
        assertEquals(
            f.context.getString(R.string.assistant_calls_unknown_caller),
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
    fun `missed call before the first turn still shows the strip and call back without an event`() = runTest {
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
        assertTrue(f.events.isEmpty())

        spec.onCallBack!!.invoke()
        runCurrent()
        assertEquals(listOf("+31 6 1234 4821"), f.dialer.preflightedNumbers)
    }
}
