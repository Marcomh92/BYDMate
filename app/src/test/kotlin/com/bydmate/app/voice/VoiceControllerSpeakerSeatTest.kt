package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.util.appStringsOver
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * Two people and one session: the real controller, recognizer frame loop, seat locator and claim
 * over synthetic cabin sound; only the VAD, the decoder and the microphone are fake.
 */
class VoiceControllerSpeakerSeatTest {

    /** Speech is any loud frame; the first quiet one closes the segment. */
    private class FakeVad : VadHandle {
        private var speech = false
        private val current = mutableListOf<Float>()
        private val segments = ArrayDeque<FloatArray>()
        override fun acceptWaveform(samples: FloatArray) {
            speech = samples.sumOf { it.toDouble() * it } / samples.size > SPEECH_POWER
            if (speech) current += samples.asList()
            else if (current.isNotEmpty()) { segments.addLast(current.toFloatArray()); current.clear() }
        }
        override fun isSpeechDetected(): Boolean = speech
        override fun empty(): Boolean = segments.isEmpty()
        override fun front(): FloatArray = segments.first()
        override fun pop() { segments.removeFirst() }
        override fun close() = Unit
    }

    private val phrases = mutableListOf<String>()
    private val decoded = Collections.synchronizedList(mutableListOf<String>())
    private val commands = Collections.synchronizedList(mutableListOf<String?>())
    private val pill = Collections.synchronizedList(mutableListOf<String>())
    /** What reached the assistant, with the seat the port reported for it. */
    private val handedOff = Collections.synchronizedList(mutableListOf<Pair<String, SpeakerSeat?>>())
    private val journal = VoiceJournal()
    private val sound = CabinSound()
    private val collector = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var mic = Channel<MicFrame<Any?>>(Channel.UNLIMITED)
    @Volatile private var mark: ((ShortArray) -> Any?)? = null
    @Volatile private var hasSpokenFlag = false
    @Volatile private var isCollecting = false

    private val controller: VoiceController by lazy { controller() }

    @After fun tearDown() {
        if (controller.listening.value) controller.onPttPressed()
        collector.cancel()
    }

    private fun await(what: String, condition: () -> Boolean) = runBlocking {
        runCatching { withTimeout(10_000) { while (!condition()) delay(5) } }
            .onFailure { throw AssertionError("not reached: $what; journal=${journal.entries.value}", it) }
        Unit
    }

    private fun controller(): VoiceController {
        val recognizer = object : RecognizerHandle {
            override fun decode(samples: FloatArray): String =
                phrases.withIndex().maxBy { (id, _) -> CabinSound.strength(samples, tone(id)) }.value.also { decoded += it }
            override fun close() = Unit
        }
        val asr = GigaAmAsrEngine(
            mockk<GigaAmModelManager>(relaxed = true).also { every { it.isReady() } returns true },
            recognizerFactory = { recognizer },
            vadFactory = { FakeVad() },
        )
        val capture = mockk<AudioCapture>(relaxed = true)
        every { capture.captureSession(any(), any<(ShortArray) -> Any?>()) } answers {
            mic = Channel(Channel.UNLIMITED)
            mark = secondArg()
            mic.consumeAsFlow()
        }
        val tts = mockk<TtsEngine>(relaxed = true)
        every { tts.speaking } returns MutableStateFlow(false)
        every { tts.audible() } returns false
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns mockk<DiParsData>(relaxed = true)
        every { gate.ttsEnabled() } returns false
        every { gate.followUpSeconds() } returns 15
        every { gate.silenceThresholdMs() } returns 800
        val dispatcher = mockk<ActionDispatcher>()
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } answers {
            commands += firstArg<ActionDef>().command
            DispatchResult(true)
        }
        val resolver = mockk<VoiceAutomationResolver>()
        coEvery { resolver.match(any()) } returns null
        val context = mockk<Context>(relaxed = true)
        every { context.getString(R.string.voice_listening) } returns "all"
        every { context.getString(R.string.voice_listening_driver) } returns "driver"
        every { context.getString(R.string.voice_listening_passenger) } returns "passenger"
        val c = VoiceController(
            capture, dispatcher, mockk(relaxed = true), gate, mockk<AutomationEngine>(relaxed = true), resolver,
            context, tts, journal, asr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(context),
        )
        c.showListeningOverlay = {}
        c.updateListeningOverlay = { pill += it }
        c.hideListeningOverlay = {}
        c.showHeardHook = {}
        c.showAnswerHook = {}
        c.clearDialogHook = {}
        c.showPartialHook = {}
        collector.launch { c.utterances.onSubscription { isCollecting = true }.collect { handedOff += it to c.utteranceSpeaker() } }
        collector.launch { c.driverSpeaking.collect { if (it) hasSpokenFlag = true } }
        return c
    }

    private fun press() {
        mark = null
        controller.onPttPressed()
        await("capture") { mark != null }
        await("collector") { isCollecting }
    }

    private fun capture(frame: CabinFrame, hasBothMicrophones: Boolean = true) {
        mic.trySend(MicFrame(frame.pcm, mark!!(frame.pcm), frame.takeIf { hasBothMicrophones }))
    }

    /** Every phrase has its own tone, by which the fake decoder recognises it. */
    private fun tone(id: Int) = 600.0 + 200 * id

    /** [seat] null is a car with one microphone. */
    private fun say(text: String, seat: SpeakerSeat?) {
        phrases += text
        val voice = tone(phrases.lastIndex)
        repeat(8) { capture(sound.quiet(), seat != null) }
        repeat(8) { capture(sound.speech(seat ?: SpeakerSeat.DRIVER, voice), seat != null) }
        repeat(2) { capture(sound.quiet(), seat != null) }
    }

    /** Both at once. */
    private fun sayTogether(driver: String, passenger: String) {
        phrases += driver
        phrases += passenger
        repeat(8) { capture(sound.quiet()) }
        repeat(10) { capture(sound.both(tone(phrases.lastIndex - 1), tone(phrases.lastIndex))) }
        repeat(2) { capture(sound.quiet()) }
    }

    private fun refusals() = journal.entries.value.mapNotNull { it.refusal }

    @Test fun `an unnamed window and seat are those of whoever asks`() {
        press()
        say("закрой окно", SpeakerSeat.PASSENGER)
        await("window") { commands.size == 1 }
        say("включи подогрев сиденья", SpeakerSeat.PASSENGER)
        await("seat") { commands.size == 2 }
        say("закрой окно водителя", SpeakerSeat.PASSENGER)
        await("driver window") { commands.size == 3 }

        assertEquals(listOf("副驾打开0", "副驾座椅加热1档", "主驾打开0"), commands.toList())
        await("pill names the passenger") { pill.lastOrNull() == "passenger" }
    }

    @Test fun `with one microphone an unnamed window stays the driver's`() {
        press()
        say("закрой окно", seat = null)
        await("window") { commands.size == 1 }
        say("расскажи анекдот", seat = null)
        await("hand-off") { handedOff.size == 1 }

        assertEquals(listOf<String?>("主驾打开0"), commands.toList())
        assertEquals("расскажи анекдот" to null, handedOff.single())
    }

    @Test fun `the first speaker claims the session until it ends`() {
        press()
        say("расскажи анекдот", SpeakerSeat.DRIVER)
        await("driver's question") { handedOff.size == 1 }
        await("routing over") { controller.routingJobForTest() == null }

        hasSpokenFlag = false
        say("закрой окно", SpeakerSeat.PASSENGER)
        await("refused") { VoiceRefusal.OTHER_SPEAKER in refusals() }
        assertFalse("the other seat does not count as the driver speaking", hasSpokenFlag)
        say("открой люк", SpeakerSeat.PASSENGER)
        say("а ещё один", SpeakerSeat.DRIVER)
        await("driver's second question") { handedOff.size == 2 }

        assertEquals(listOf("расскажи анекдот", "а ещё один"), decoded.toList())
        assertEquals(listOf(SpeakerSeat.DRIVER, SpeakerSeat.DRIVER), handedOff.map { it.second })
        assertTrue(commands.isEmpty())
        assertEquals("one line per session", 1, refusals().count { it == VoiceRefusal.OTHER_SPEAKER })

        controller.onPttPressed()
        await("closed") { !controller.sessionActive() }
        press()
        assertNull(controller.utteranceSpeaker())
        say("закрой окно", SpeakerSeat.PASSENGER)
        await("the passenger claims the next session") { commands.toList() == listOf<String?>("副驾打开0") }
    }

    @Test fun `when both talk at once the claimant is the one who is recognised`() {
        press()
        say("закрой окно", SpeakerSeat.PASSENGER)
        await("claim") { commands.size == 1 }
        sayTogether(driver = "открой люк", passenger = "включи подогрев сиденья")
        await("claimant's command") { commands.size == 2 }

        assertEquals(listOf("закрой окно", "включи подогрев сиденья"), decoded.toList())
        assertEquals(listOf<String?>("副驾打开0", "副驾座椅加热1档"), commands.toList())
    }

    @Test fun `noise from one seat does not lock the other one out`() {
        press()
        say("", SpeakerSeat.PASSENGER)
        await("noise decoded") { decoded.size == 1 }
        say("закрой окно", SpeakerSeat.DRIVER)

        await("driver heard") { commands.toList() == listOf<String?>("主驾打开0") }
    }

    private companion object {
        // Between the quiet cabin and a voice in it.
        const val SPEECH_POWER = 1e-6
    }
}
