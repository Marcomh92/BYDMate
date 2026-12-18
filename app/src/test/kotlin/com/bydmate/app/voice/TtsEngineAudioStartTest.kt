package com.bydmate.app.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U4 TTS start hooks on the [TtsEngine] contract itself: engines that only implement the
 * 2-arg forms inherit defaults that report a successful enqueue/playback immediately and
 * never fire the callback on refusal or let a throwing callback surface.
 */
class TtsEngineAudioStartTest {

    private class MinimalEngine(
        var speakResult: Boolean = true,
        var playResult: Boolean = true,
    ) : TtsEngine {
        var speakCalls = 0
        override fun isReady(): Boolean = true
        override fun speak(text: String): Boolean {
            speakCalls++
            return speakResult
        }
        override fun stop() = Unit
        override val speaking: StateFlow<Boolean> = MutableStateFlow(false)
        override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean = playResult
    }

    @Test
    fun `three-arg speak reports a successful enqueue once`() {
        val engine = MinimalEngine()
        var calls = 0

        assertTrue(engine.speak("привет") { calls++ })
        assertEquals(1, calls)
        assertEquals(1, engine.speakCalls)
    }

    @Test
    fun `three-arg speak never fires the callback when the engine refuses`() {
        val engine = MinimalEngine(speakResult = false)
        var calls = 0

        assertFalse(engine.speak("привет") { calls++ })
        assertEquals(0, calls)
    }

    @Test
    fun `three-arg speak contains a throwing callback`() {
        val engine = MinimalEngine()

        assertTrue(engine.speak("привет") { error("listener boom") })
    }

    @Test
    fun `three-arg speak accepts a null callback`() {
        val engine = MinimalEngine()

        assertTrue(engine.speak("привет", null))
    }

    @Test
    fun `three-arg playPcm reports a successful playback once`() {
        val engine = MinimalEngine()
        var calls = 0

        assertTrue(engine.playPcm(floatArrayOf(0.1f), 16_000) { calls++ })
        assertEquals(1, calls)
    }

    @Test
    fun `three-arg playPcm never fires the callback when playback is refused`() {
        val engine = MinimalEngine(playResult = false)
        var calls = 0

        assertFalse(engine.playPcm(floatArrayOf(0.1f), 16_000) { calls++ })
        assertEquals(0, calls)
    }

    @Test
    fun `three-arg playPcm contains a throwing callback`() {
        val engine = MinimalEngine()

        assertTrue(engine.playPcm(floatArrayOf(0.1f), 16_000) { error("listener boom") })
    }

    @Test
    fun `default speech queue accepts and clears a speech-start listener as a no-op`() {
        var calls = 0
        val queue = object : TtsEngine.SpeechQueue {
            override fun enqueue(text: String): Boolean = true
            override fun finish() = Unit
        }

        queue.setSpeechStartListener { calls++ }
        assertTrue(queue.enqueue("привет"))
        // The default queue never invokes the listener itself: engines with a real
        // track override the notification; the no-op default stays silent.
        assertEquals(0, calls)

        queue.setSpeechStartListener(null)
        assertTrue(queue.enqueue("привет"))
        assertEquals(0, calls)
    }
}
