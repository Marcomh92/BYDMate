package com.bydmate.app.voice

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Cloud recognition runs beside the frame loop: a pending request must not stop segmentation,
 * reorder events or outlive its session.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GigaAmCloudSessionTest {

    /** Each phrase is two frames: speech, then silence in which the VAD closes segment number N
     *  (its single sample is N, starting at 0). */
    private class PhraseVad : VadHandle {
        private var frames = 0
        private var segment: FloatArray? = null
        var closed = false

        override fun acceptWaveform(samples: FloatArray) {
            if (frames % 2 == 1) segment = floatArrayOf((frames / 2).toFloat())
            frames++
        }

        override fun isSpeechDetected(): Boolean = frames % 2 == 1
        override fun empty(): Boolean = segment == null
        override fun front(): FloatArray = segment!!
        override fun pop() { segment = null }
        override fun close() { closed = true }
    }

    /** Requests that stay open until the test answers them. */
    private class ManualCloud {
        val started = mutableListOf<Int>()
        var cancelled = 0
        private val answers = List(8) { CompletableDeferred<String>() }

        suspend fun decode(samples: FloatArray): Result<String> {
            val phrase = samples[0].toInt()
            started += phrase
            return try {
                Result.success(answers[phrase].await())
            } catch (e: CancellationException) {
                cancelled++
                throw e
            }
        }

        fun answer(phrase: Int) {
            answers[phrase].complete("phrase $phrase")
        }
    }

    private val vad = PhraseVad()
    private val cloud = ManualCloud()

    private fun engine(): GigaAmAsrEngine = GigaAmAsrEngine(
        modelManager = mockk<GigaAmModelManager>(relaxed = true).also { every { it.isVadReady() } returns true },
        recognizerFactory = { throw AssertionError("no local recognizer in cloud mode") },
        vadFactory = { vad },
        cloudDecode = cloud::decode,
    )

    private fun frames(phrases: Int): List<ShortArray> = List(phrases * 2) { ShortArray(320) }

    /** A microphone that delivers [phrases] phrases and stays open. */
    private fun openMic(phrases: Int): Flow<ShortArray> = flow {
        frames(phrases).forEach { emit(it) }
        awaitCancellation()
    }

    private fun TestScope.collect(pcm: Flow<ShortArray>, into: MutableList<ContinuousAsrEvent>) =
        launch { engine().transcribe(pcm).collect { into += it } }

    private fun List<ContinuousAsrEvent>.texts() =
        filterIsInstance<ContinuousAsrEvent.Utterance>().map { it.text }

    @Test fun `a hanging first request does not hold back the second phrase, and order is kept`() = runTest {
        val events = mutableListOf<ContinuousAsrEvent>()
        val job = collect(frames(2).asFlow(), events)
        runCurrent()

        assertEquals("the second phrase was segmented and requested", listOf(0, 1), cloud.started)
        cloud.answer(1)
        runCurrent()
        // The finished second phrase and everything behind the first one wait for it.
        assertEquals(
            listOf(ContinuousAsrEvent.SpeechStart, ContinuousAsrEvent.SilenceTick(20)),
            events,
        )

        cloud.answer(0)
        job.join()

        assertEquals(
            listOf(
                ContinuousAsrEvent.SpeechStart,
                ContinuousAsrEvent.SilenceTick(20),
                ContinuousAsrEvent.Utterance("phrase 0"),
                ContinuousAsrEvent.SpeechStart,
                ContinuousAsrEvent.SilenceTick(20),
                ContinuousAsrEvent.Utterance("phrase 1"),
            ),
            events,
        )
    }

    @Test fun `at most three requests run at once`() = runTest {
        val events = mutableListOf<ContinuousAsrEvent>()
        val job = collect(frames(4).asFlow(), events)
        runCurrent()
        assertEquals(listOf(0, 1, 2), cloud.started)

        cloud.answer(0)
        runCurrent()
        assertEquals(listOf(0, 1, 2, 3), cloud.started)

        (1..3).forEach { cloud.answer(it) }
        job.join()
        assertEquals((0..3).map { "phrase $it" }, events.texts())
    }

    @Test fun `a failing pcm flow ends the session, cancels the pending request and closes the vad`() = runTest {
        val pcm = flow {
            frames(1).forEach { emit(it) }
            delay(10)
            throw IOException("mic lost")
        }

        val outcome = runCatching { engine().transcribe(pcm).toList() }

        assertTrue(outcome.exceptionOrNull() is IOException)
        assertEquals(1, cloud.cancelled)
        assertTrue(vad.closed)
    }

    @Test fun `a pcm flow that ends by cancellation ends the session and closes the vad`() = runTest {
        val pcm = flow<ShortArray> {
            delay(10)
            throw CancellationException("mic cancelled")
        }

        val finished = withTimeoutOrNull(5_000) { runCatching { engine().transcribe(pcm).toList() } }

        assertNotNull("the session must not hang once the mic flow is gone", finished)
        assertTrue(vad.closed)
    }

    @Test fun `cancelling the session cancels the pending request and closes the vad`() = runTest {
        val job = collect(openMic(1), mutableListOf())
        runCurrent()
        assertEquals(listOf(0), cloud.started)

        job.cancelAndJoin()

        assertEquals(1, cloud.cancelled)
        assertTrue(vad.closed)
    }

    @Test fun `speech activity is reported while an earlier phrase is still being recognised`() = runTest {
        val activity = mutableListOf<Boolean>()
        val events = mutableListOf<ContinuousAsrEvent>()
        val job = launch { engine().transcribe(openMic(2)) { activity += it }.collect { events += it } }
        runCurrent()

        assertEquals(listOf(true, false, true, false), activity)
        assertTrue("nothing was recognised yet", events.texts().isEmpty())
        job.cancelAndJoin()
    }

    @Test fun `local recognition never reports speech activity`() = runTest {
        val activity = mutableListOf<Boolean>()
        val engine = GigaAmAsrEngine(
            modelManager = mockk<GigaAmModelManager>(relaxed = true).also { every { it.isReady() } returns true },
            recognizerFactory = {
                object : RecognizerHandle {
                    override fun decode(samples: FloatArray) = "local"
                    override fun close() = Unit
                }
            },
            vadFactory = { vad },
        )

        val events = engine.transcribe(frames(2).asFlow()) { activity += it }.toList()

        assertEquals(listOf("local", "local"), events.texts())
        assertTrue(activity.isEmpty())
    }
}
