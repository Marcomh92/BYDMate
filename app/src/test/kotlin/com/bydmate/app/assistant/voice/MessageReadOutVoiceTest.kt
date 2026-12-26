package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.stage.MessageReadOut
import com.bydmate.app.assistant.stage.MessageReadOutStart
import com.bydmate.app.assistant.stage.ReadOutPart
import com.bydmate.app.assistant.stage.SpeechEventListener
import com.bydmate.app.assistant.stage.SpeechQueueHandle
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StageSpeech
import com.bydmate.app.assistant.stage.StripSurfaces
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripHost
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.ui.assistant.strip.StripTapListener
import com.bydmate.app.ui.assistant.strip.StripView
import com.bydmate.app.voice.VoiceLanguage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P11-T1 read-out voice routing at the Stage (plan Section 4.6.4, AV-18): the spoken text
 * goes to the speech queue while only the `sender · app` placeholder reaches the dialog and
 * transcript; the forced-local route is taken only with "Read messages with the offline
 * voice" on and a local voice for the assistant language (never for KK/UZ, which have none);
 * Play on the strip is disabled during a call and while TTS is off.
 */
class MessageReadOutVoiceTest {

    /** Local [StageSpeech] double recording the local flag of every read-out start. */
    private class RecordingSpeech : StageSpeech {
        val localFlags: MutableList<Boolean> = mutableListOf()
        val heard: MutableList<String> = mutableListOf()
        private var listener: SpeechEventListener? = null

        override fun start(listener: SpeechEventListener): SpeechQueueHandle? {
            this.listener = listener
            localFlags += false
            return handle()
        }

        override fun startReadOut(listener: SpeechEventListener, local: Boolean): SpeechQueueHandle? {
            this.listener = listener
            localFlags += local
            return handle()
        }

        override fun stop() = Unit

        fun fireStart() = listener?.onMessageAudioStart(0)

        fun fireEnd() = listener?.onMessageAudioEnd(0)

        fun fireDrained() = listener?.onDrained()

        private fun handle(): SpeechQueueHandle = object : SpeechQueueHandle {
            override fun enqueue(text: String): Boolean {
                heard += text
                return true
            }

            override fun endMessage() = Unit

            override fun finish() = Unit
        }
    }

    /** Local [StripHost] double recording every shown strip view. */
    private class FakeHost : StripHost {
        override var listener: StripTapListener? = null
        val shown = mutableListOf<StripView>()

        override fun dispatch(action: Runnable) = action.run()

        override fun show(view: StripView, onResult: (Boolean) -> Unit) {
            shown += view
            onResult(true)
        }

        override fun hide() = Unit
    }

    @After
    fun tearDown() {
        StripSurfaces.publish(null)
    }

    private class Fixture(
        language: VoiceLanguage = VoiceLanguage.EN,
        offlineVoice: Boolean = false,
        ttsEnabled: Boolean = true,
        var callActive: Boolean = false,
    ) {
        val settings: AssistantSettings = AssistantSettings(
            FakeSharedPreferences().seed(SettingsRepository.KEY_TTS_ENABLED, ttsEnabled),
        ).also {
            it.setVoiceLanguage(language)
            it.setMessagesOfflineVoice(offlineVoice)
        }
        val speech = RecordingSpeech()
        val transcript = RecordingTranscript()
        val mono = FakeClock(startMs = 0L)
        val scheduler = VirtualStageScheduler(mono)
        val stage: Stage = Stage(
            settings = settings,
            speech = speech,
            cardSurface = FakeCardSurface(),
            scheduler = scheduler,
            transcript = transcript,
            clock = mono::nowMs,
            wallClock = mono::nowMs,
            callActive = { callActive },
        )

        fun read(text: String): Boolean = stage.startMessageReadOut(
            MessageReadOut(listOf(ReadOutPart.Speech(text)), "Anna · WhatsApp"),
        ) {}.start == MessageReadOutStart.STARTED
    }

    @Test
    fun `dialog and transcript show only the sender placeholder never the message text`() {
        val fixture = Fixture()
        val queued = fixture.read("Anna on WhatsApp: SENTINEL-MESSAGE-TEXT")
        fixture.speech.fireStart()
        fixture.speech.fireEnd()
        fixture.speech.fireDrained()

        assertTrue(queued)
        assertEquals(listOf("Anna on WhatsApp: SENTINEL-MESSAGE-TEXT"), fixture.speech.heard.toList())
        assertTrue(
            "the dialog line must be the placeholder only: ${fixture.transcript.replyLines}",
            fixture.transcript.replyLines.contains("Anna · WhatsApp"),
        )
        assertTrue(
            "message text must never reach the transcript: ${fixture.transcript.replyLines}",
            fixture.transcript.replyLines.none { it.contains("SENTINEL") },
        )
    }

    @Test
    fun `forced local route is taken with the offline voice setting on`() {
        val fixture = Fixture(offlineVoice = true)

        assertTrue(fixture.read("Anna on WhatsApp: hi"))
        assertEquals(listOf(true), fixture.speech.localFlags.toList())
    }

    @Test
    fun `without the setting the assistant voice speaks the read-out`() {
        val fixture = Fixture(offlineVoice = false)

        assertTrue(fixture.read("Anna on WhatsApp: hi"))
        assertEquals(listOf(false), fixture.speech.localFlags.toList())
    }

    @Test
    fun `kk and uz never force the local route because they have no local voice`() {
        for (language in listOf(VoiceLanguage.KK, VoiceLanguage.UZ)) {
            val fixture = Fixture(language = language, offlineVoice = true)

            assertTrue(fixture.read("Anna on WhatsApp: hi"))
            assertEquals(
                "$language must stay on the assistant voice route",
                listOf(false),
                fixture.speech.localFlags.toList(),
            )
        }
    }

    @Test
    fun `play is disabled during a call and while tts is off`() {
        val fixture = Fixture()
        assertFalse(fixture.stage.stripGate.isPlayDisabled())
        assertFalse(fixture.stage.stripGate.isChimeHeld())

        fixture.callActive = true
        assertTrue("an active call disables Play", fixture.stage.stripGate.isPlayDisabled())
        assertTrue("an active call holds the chime", fixture.stage.stripGate.isChimeHeld())

        fixture.callActive = false
        assertFalse(fixture.stage.stripGate.isPlayDisabled())

        val silent = Fixture(ttsEnabled = false)
        assertTrue("TTS off disables Play", silent.stage.stripGate.isPlayDisabled())
    }

    @Test
    fun `a messages strip spec reaches the host with play disabled during a call`() {
        // The exact spec shape MessagesService builds for a new message, driven through
        // the real Notifier against the real Stage gate (NotifierTest pins the same
        // wiring with a fake gate; this pins it with the production gate).
        val fixture = Fixture()
        fixture.callActive = true
        val host = FakeHost()
        val notifier = Notifier(host, fixture.stage.stripGate, fixture.scheduler, {}, fixture.mono::nowMs)
        val spec = StripSpec.message(
            settings = fixture.settings,
            sender = "Anna",
            app = "WhatsApp",
            count = 1,
            ref = "t1",
            onPlay = {},
            onDismiss = {},
            onExpire = {},
        )

        notifier.show(spec)

        assertFalse("Play must be disabled on the shown strip during a call", host.shown.single().playEnabled)

        val idle = Fixture()
        val idleHost = FakeHost()
        val idleNotifier = Notifier(idleHost, idle.stage.stripGate, idle.scheduler, {}, idle.mono::nowMs)
        idleNotifier.show(spec)
        assertTrue("Play stays enabled on the strip with no call active", idleHost.shown.single().playEnabled)
    }
}
