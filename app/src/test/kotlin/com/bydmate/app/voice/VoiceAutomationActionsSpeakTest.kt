package com.bydmate.app.voice

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.util.AppStrings
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: the refusal reasons come from the app strings, the Russian texts below are the real ones.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VoiceAutomationActionsSpeakTest {

    private val strings = AppStrings(ApplicationProvider.getApplicationContext())

    private fun lang(tag: String) = LocalePreferences(ApplicationProvider.getApplicationContext()).setLanguage(tag)

    init {
        lang("ru")
    }

    @After fun restoreLanguage() = lang("ru")

    @Suppress("LongParameterList") // test factory: one knob per collaborator the cases tweak
    private fun makeActions(
        ttsEnabled: Boolean = true,
        voiceEnabled: Boolean = true,
        listening: Boolean = false,
        speakOk: Boolean = true,
        ttsEngine: TtsEngine = mockk(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
            every { speak(any()) } returns speakOk
        },
        audioCapture: AudioCapture = mockk(relaxed = true),
        engine: AssistantEngine = mockk(relaxed = true),
        speechStream: SpeechStreamRecord = SpeechStreamRecord(),
        autoVoiceDuck: AutoVoiceDuck = AutoVoiceDuck.OFF,
        sessionActiveNow: () -> Boolean = { listening },
    ): Pair<VoiceAutomationActions, TtsEngine> {
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns voiceEnabled
        every { gate.ttsEnabled() } returns ttsEnabled
        val controller = mockk<VoiceController>()
        every { controller.listening } returns MutableStateFlow(listening)
        every { controller.sessionActive() } answers { sessionActiveNow() }
        val actions = VoiceAutomationActions(
            ttsEngine = ttsEngine,
            audioCapture = audioCapture,
            gate = gate,
            assistantEngine = dagger.Lazy { engine },
            voiceController = dagger.Lazy { controller },
            settings = mockk<AssistantSettings>(relaxed = true),
            context = mockk<Context>(relaxed = true),
            strings = strings,
            autoVoiceDuck = autoVoiceDuck,
            speechStream = speechStream,
        )
        // Never touch the real static overlay in JVM tests.
        actions.isOrbShowing = { false }
        actions.canShowOrb = { false }
        return actions to ttsEngine
    }

    @Test fun `speaks the raw text and reports success`() = runTest {
        val (actions, tts) = makeActions()
        val r = actions.speak("Позвони жене")
        assertTrue(r.success)
        verify(exactly = 1) { tts.speak("Позвони жене") }  // raw, no persona wrapper
    }

    @Test fun `ducks music and restores it after speech`() = runTest {
        val capture = mockk<AudioCapture>(relaxed = true)
        io.mockk.every { capture.duckMusic() } returns 20
        val (actions, _) = makeActions(audioCapture = capture)
        actions.speak("тест")
        io.mockk.verifyOrder {
            capture.duckMusic()
            capture.restoreMusic(20)
        }
    }

    @Test fun `voice master off - refused with reason`() = runTest {
        val (actions, tts) = makeActions(voiceEnabled = false)
        val r = actions.speak("тест")
        assertFalse(r.success)
        assertEquals("голосовой помощник выключен в настройках", r.reason)
        verify(exactly = 0) { tts.speak(any()) }
    }

    @Test fun `tts toggle off - refused with reason`() = runTest {
        val (actions, tts) = makeActions(ttsEnabled = false)
        val r = actions.speak("тест")
        assertFalse(r.success)
        assertEquals("озвучка ответов выключена в настройках", r.reason)
        verify(exactly = 0) { tts.speak(any()) }
    }

    @Test fun `live voice session - dropped, not queued`() = runTest {
        val (actions, tts) = makeActions(listening = true)
        val r = actions.speak("тест")
        assertFalse(r.success)
        assertEquals("идёт голосовая сессия, действие пропущено", r.reason)
        verify(exactly = 0) { tts.speak(any()) }
    }

    // Fix 3: legacy one-shot startSession() sets only busy, not _listening. sessionActive()
    // must cover that path; the gate must drop the speak with the same reason.
    @Test fun `legacy session active (sessionActive=true, listening=false) - speak dropped`() = runTest {
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.ttsEnabled() } returns true
        val controller = mockk<VoiceController>()
        every { controller.listening } returns MutableStateFlow(false) // continuous session NOT active
        every { controller.sessionActive() } returns true              // legacy busy IS active
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
        }
        val actions = VoiceAutomationActions(
            ttsEngine = tts,
            audioCapture = mockk(relaxed = true),
            gate = gate,
            assistantEngine = dagger.Lazy { mockk<AssistantEngine>(relaxed = true) },
            voiceController = dagger.Lazy { controller },
            settings = mockk<AssistantSettings>(relaxed = true),
            context = mockk(relaxed = true),
            strings = strings,
        )
        actions.isOrbShowing = { false }
        actions.canShowOrb = { false }
        val r = actions.speak("тест")
        assertFalse(r.success)
        assertEquals("идёт голосовая сессия, действие пропущено", r.reason)
        verify(exactly = 0) { tts.speak(any()) }
    }

    @Test fun `blank text - refused`() = runTest {
        val (actions, _) = makeActions()
        val r = actions.speak("   ")
        assertFalse(r.success)
        assertEquals("не задан текст", r.reason)
    }

    @Test fun `tts refusing to start reports failure but still restores music`() = runTest {
        val capture = mockk<AudioCapture>(relaxed = true)
        io.mockk.every { capture.duckMusic() } returns 12
        val (actions, _) = makeActions(speakOk = false, audioCapture = capture)
        val r = actions.speak("тест")
        assertFalse(r.success)
        assertEquals("озвучка не запустилась", r.reason)
        verify(exactly = 1) { capture.restoreMusic(12) }
    }

    @Test fun `speak timeout stops tts and returns failure`() = runTest {
        // speaking stuck at true: start-wait (first { it }) resolves immediately;
        // drain (first { !it }) suspends forever. runTest's virtual clock advances
        // SPEAK_TIMEOUT_MS so withTimeoutOrNull fires, stop() must be called and
        // the result must be failure with the expected reason.
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(true)
            every { speak(any()) } returns true
        }
        val (actions, _) = makeActions(ttsEngine = tts)
        val r = actions.speak("тест")
        assertFalse(r.success)
        assertEquals("озвучка прервана по таймауту", r.reason)
        verify(exactly = 1) { tts.stop() }
    }

    @Test fun `music duck is restored on cancellation mid-drain`() = runTest {
        val capture = mockk<AudioCapture>(relaxed = true)
        io.mockk.every { capture.duckMusic() } returns 15
        // speaking = true: start-wait (first { it }) completes immediately;
        // drain (first { !it }) suspends forever -- coroutine hangs there until cancelled.
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(true)
            every { speak(any()) } returns true
        }
        val (actions, _) = makeActions(ttsEngine = tts, audioCapture = capture)
        val job = launch { actions.speak("тест") }
        testScheduler.runCurrent()    // start coroutine, run until suspended in drain
        job.cancelAndJoin()           // cancel while suspended; finally must fire
        io.mockk.verify(exactly = 1) { capture.restoreMusic(15) }
    }

    @Test fun `a second speak while the first still plays - refused as busy`() = runTest {
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(true)
            every { speak(any()) } returns true
        }
        val (actions, _) = makeActions(ttsEngine = tts)
        val first = launch { actions.speak("раз") }
        testScheduler.runCurrent()    // the first speak now hangs in the drain

        val r = actions.speak("два")
        first.cancelAndJoin()

        assertFalse(r.success)
        assertEquals("другое голосовое действие ещё выполняется", r.reason)
    }

    @Test fun `refusals follow the app language`() = runTest {
        lang("en")
        val stuck = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(true)
            every { speak(any()) } returns true
        }
        val (playing, _) = makeActions(ttsEngine = stuck)
        val first = launch { playing.speak("one") }
        testScheduler.runCurrent()
        val reasons = listOf(
            makeActions(voiceEnabled = false).first.speak("x").reason!!,
            makeActions(ttsEnabled = false).first.speak("x").reason!!,
            makeActions(listening = true).first.speak("x").reason!!,
            makeActions().first.speak(" ").reason!!,
            makeActions(speakOk = false).first.speak("x").reason!!,
            playing.speak("two").reason!!,
        )
        first.cancelAndJoin()
        val timedOut = makeActions(ttsEngine = stuck).first.speak("x").reason!!

        assertEquals("the voice assistant is off in settings", reasons[0])
        assertEquals("another voice action is still running", reasons[5])
        (reasons + timedOut).forEach { assertFalse(it, it.hasCyrillic()) }
    }

    private fun String.hasCyrillic() = any { it in 'Ѐ'..'ӿ' }

    // --- A5: shared-stream automation speech takes and abandons transient focus ---

    @Test fun `shared stream speech lifts the duck and takes then abandons focus`() = runTest {
        val capture = mockk<AudioCapture>(relaxed = true)
        every { capture.duckMusic() } returns 20
        every { capture.requestTransientMediaFocus() } returns true
        val record = SpeechStreamRecord(predict = { AudioManager.STREAM_MUSIC })
        val (actions, tts) = makeActions(audioCapture = capture, speechStream = record)

        val r = actions.speak("тест")

        assertTrue(r.success)
        io.mockk.verifyOrder {
            capture.duckMusic()
            capture.setDuckLevel(Int.MAX_VALUE)
            capture.requestTransientMediaFocus()
            tts.speak(any())
            capture.abandonTransientMediaFocus()
            capture.restoreMusic(20)
        }
    }

    @Test fun `speaking action PAUSE - no duck, no lift and no focus of its own`() = runTest {
        val capture = mockk<AudioCapture>(relaxed = true)
        val record = SpeechStreamRecord(predict = { AudioManager.STREAM_MUSIC })
        val (actions, tts) = makeActions(audioCapture = capture, speechStream = record)
        actions.speakAction = { MediaAction.PAUSE }

        val r = actions.speak("тест")

        assertTrue(r.success)
        verify(exactly = 1) { tts.speak(any()) }
        verify(exactly = 0) { capture.duckMusic() }
        verify(exactly = 0) { capture.setDuckLevel(any()) }
        verify(exactly = 0) { capture.requestTransientMediaFocus() }
    }

    @Test fun `session starting before the shared-stream preparation skips lift and focus but still speaks`() = runTest {
        var sessionNow = false
        val capture = mockk<AudioCapture>(relaxed = true)
        // The lease duck runs after the entry gates but before prepareSharedMediaSpeech:
        // flipping here reproduces a session that started in exactly that window.
        every { capture.duckMusic() } answers { sessionNow = true; 20 }
        val record = SpeechStreamRecord(predict = { AudioManager.STREAM_MUSIC })
        val (actions, tts) = makeActions(
            audioCapture = capture,
            speechStream = record,
            sessionActiveNow = { sessionNow },
        )

        val r = actions.speak("тест")

        // The coordinator owns media while a session is open: no lift, no focus substitute.
        assertTrue(r.success)
        verify(exactly = 1) { tts.speak(any()) }
        verify(exactly = 0) { capture.setDuckLevel(any()) }
        verify(exactly = 0) { capture.requestTransientMediaFocus() }
        verify(exactly = 0) { capture.abandonTransientMediaFocus() }
        verify(exactly = 1) { capture.restoreMusic(20) }
    }

    @Test fun `throwing stream lookup skips lift and focus but still speaks and restores`() = runTest {
        val capture = mockk<AudioCapture>(relaxed = true)
        every { capture.duckMusic() } returns 20
        val record = mockk<SpeechStreamRecord>()
        every { record.streamType() } throws RuntimeException("stream lookup boom")
        val (actions, tts) = makeActions(audioCapture = capture, speechStream = record)

        val r = actions.speak("тест")

        assertTrue(r.success)
        verify(exactly = 1) { tts.speak(any()) }
        verify(exactly = 0) { capture.setDuckLevel(any()) }
        verify(exactly = 0) { capture.requestTransientMediaFocus() }
        verify(exactly = 0) { capture.abandonTransientMediaFocus() }
        verify(exactly = 1) { capture.restoreMusic(20) }
    }
}
