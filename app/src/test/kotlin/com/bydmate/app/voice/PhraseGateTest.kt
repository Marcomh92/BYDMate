package com.bydmate.app.voice

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the recognizer's frame loop does with a phrase its [PhraseGate] does not listen to. */
class PhraseGateTest {

    /** Frames holding 1 are speech; the first other frame after them closes the segment. */
    private class FakeVad : VadHandle {
        private var speech = false
        private var ended = false
        override fun acceptWaveform(samples: FloatArray) {
            val now = samples[0] != 0f
            ended = speech && !now
            speech = now
        }
        override fun isSpeechDetected(): Boolean = speech
        override fun empty(): Boolean = !ended
        override fun front(): FloatArray = floatArrayOf(1f)
        override fun pop() { ended = false }
        override fun close() = Unit
    }

    private class Gate(val heardAt: (Int) -> Boolean, val accept: Boolean) : PhraseGate {
        val results = mutableListOf<Pair<Int, Boolean>>()
        override fun isHeard(firstFrame: Int, lastFrame: Int) = heardAt(lastFrame - firstFrame)
        override fun accepts(phrase: PhraseTiming) = accept
        override fun onRecognised(phrase: PhraseTiming, hasText: Boolean) { results += phrase.firstFrame to hasText }
    }

    private var requests = 0
    private val activity = mutableListOf<Boolean>()

    /** 2 quiet frames, 5 speech frames, 1 quiet frame of 100 ms through the online recognizer. */
    private suspend fun events(
        gate: PhraseGate,
        result: Result<String> = Result.success("hello"),
    ): List<ContinuousAsrEvent> {
        val engine = GigaAmAsrEngine(
            mockk<GigaAmModelManager>(relaxed = true).also { every { it.isVadReady() } returns true },
            vadFactory = { FakeVad() },
            cloudDecode = { requests++; result },
        )
        val frames = listOf(0, 0, 1, 1, 1, 1, 1, 0).map { v -> ShortArray(1600) { v.toShort() } }
        return engine.transcribe(frames.asFlow(), gate) { activity += it }.toList()
    }

    private fun silence(events: List<ContinuousAsrEvent>) =
        events.filterIsInstance<ContinuousAsrEvent.SilenceTick>().map { it.silentMs }

    @Test fun `a phrase from the other seat costs no request and passes as silence`() = runTest {
        val gate = Gate({ false }, accept = false)
        val events = events(gate)

        assertEquals(0, requests)
        assertEquals(listOf(100L, 200L, 300L, 400L, 500L, 600L, 700L, 800L), silence(events))
        assertFalse(events.any { it is ContinuousAsrEvent.SpeechStart || it is ContinuousAsrEvent.Utterance })
        assertEquals(1, events.count { it is ContinuousAsrEvent.PhraseIgnored })
        assertTrue(activity.isEmpty())
        assertTrue(gate.results.isEmpty())
    }

    @Test fun `a phrase heard late is recognised whole and keeps its real start`() = runTest {
        val gate = Gate({ frames -> frames >= 2 }, accept = true)
        val events = events(gate)

        assertEquals(1, events.count { it is ContinuousAsrEvent.SpeechStart })
        val phrase = events.filterIsInstance<ContinuousAsrEvent.Utterance>().single()
        assertEquals(2, phrase.timing!!.firstFrame)
        assertEquals(listOf(2 to true), gate.results)
        assertEquals(listOf(true, false), activity)
    }

    @Test fun `a phrase that turns out to be the other seat's goes back to silence`() = runTest {
        val events = events(Gate({ frames -> frames < 2 }, accept = false))

        assertEquals(1, events.count { it is ContinuousAsrEvent.SpeechStart })
        assertEquals(listOf(100L, 200L, 100L, 200L, 300L, 400L), silence(events))
        assertEquals(listOf(true, false), activity)
        assertEquals(0, requests)
    }

    @Test fun `the gate learns when an accepted phrase held no words`() = runTest {
        val gate = Gate({ true }, accept = true)
        events(gate, Result.success(" "))

        assertEquals(listOf(2 to false), gate.results)
    }

    @Test fun `a failed request does not count as a phrase without words`() = runTest {
        val gate = Gate({ true }, accept = true)
        events(gate, Result.failure(java.io.IOException("offline")))

        assertTrue(gate.results.isEmpty())
    }
}
