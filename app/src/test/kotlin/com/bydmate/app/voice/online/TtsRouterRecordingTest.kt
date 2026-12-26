package com.bydmate.app.voice.online

import android.media.AudioTrack
import com.bydmate.app.voice.RecordingDecoder
import com.bydmate.app.voice.RecordingPlayback
import com.bydmate.app.voice.SherpaTtsEngine
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceRecording
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C-5 (plan section 3.3): a recording in a [TtsRouter] queue with an online voice.
 *
 * Adversary angles: the recording (or an empty text for it) sent to a speech provider, played out
 * of order, a failed one swallowing the rest of the read-out, and a fallback to the local voice
 * dropping it.
 */
class TtsRouterRecordingTest {

    private val scopes = mutableListOf<CoroutineScope>()
    private val delegate = RecordingTtsEngine()
    private val recording = VoiceRecording(byteArrayOf(1, 2, 3), "audio/ogg")
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    private fun router(backend: FakeOnlineTtsBackend): TtsRouter {
        val scope = ioTestScope()
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { backend.id },
            scope = scope,
            onOnlineFailure = {},
        )
    }

    private val listener = object : TtsEngine.SpeechQueue.MessageListener {
        override fun onMessageAudioStart(id: Int) {
            events += "start $id"
        }
        override fun onMessageAudioEnd(id: Int) {
            events += "end $id"
        }
        override fun onMessageAudioFailed(id: Int) {
            events += "failed $id"
        }
        override fun onDrained() {
            events += "drained"
        }
    }

    /** `before`, the recording and `after`, queued the way the Stage queues a read-out. */
    private fun readOut(backend: FakeOnlineTtsBackend): TtsEngine.SpeechQueue {
        val queue = requireNotNull(router(backend).startReadOutQueue(false))
        queue.setMessageListener(listener)
        queue.enqueue("before")
        queue.endMessage()
        assertTrue(queue.enqueueRecording(recording))
        queue.endMessage()
        queue.enqueue("after")
        queue.finish()
        runBlocking { withTimeout(AWAIT_MS) { queue.awaitPlayed() } }
        awaitTrue { "drained" in events }
        return queue
    }

    private val allHeard = listOf("start 0", "end 0", "start 1", "end 1", "start 2", "end 2", "drained")

    @Test
    fun `a recording plays between the spoken parts and is never sent to the provider`() {
        val backend = FakeOnlineTtsBackend(capabilities = null)

        val queue = readOut(backend)

        assertEquals(listOf("before", "after"), backend.synthTexts.toList())
        assertEquals(listOf("speech", "recording", "speech"), delegate.playLog.toList())
        assertSame(recording, delegate.recordings.single())
        assertEquals(allHeard, events.toList())
        assertFalse("a finished queue takes nothing more", queue.enqueueRecording(recording))
    }

    @Test
    fun `a streaming provider gets requests for the spoken parts only`() {
        val backend = FakeOnlineTtsBackend()

        readOut(backend)

        assertEquals(listOf("before", "after"), backend.streamRequests.map { it.text })
        assertEquals(1, delegate.recordings.size)
        assertEquals(allHeard, events.toList())
    }

    @Test
    fun `a recording that cannot be played is reported and the rest is still spoken`() {
        delegate.recordingResult = RecordingPlayback.FAILED
        val backend = FakeOnlineTtsBackend(capabilities = null)

        readOut(backend)

        assertEquals(listOf("before", "after"), backend.synthTexts.toList())
        assertEquals(listOf("start 0", "end 0", "failed 1", "start 2", "end 2", "drained"), events.toList())
    }

    @Test
    fun `falling back to the local voice keeps the recording in its place`() {
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { error("provider down") }
        delegate.queueFiresEventsOnFinish = true

        readOut(backend)

        assertEquals(
            listOf("before", RecordingSpeechQueue.RECORDING, "after"),
            delegate.createdQueues.single().enqueued.toList(),
        )
        assertSame(recording, delegate.recordings.single())
    }

    @Test
    fun `a stop between the router starting playback and the recording call plays nothing`() {
        listOf(false, true).forEach { isAfterWantedCheck ->
            val name = "stop after the engine asked isWanted=$isAfterWantedCheck"
            val written = AtomicInteger()
            val opened = AtomicInteger()
            val track = mockk<AudioTrack>(relaxed = true) {
                every { write(any<FloatArray>(), any(), any(), any()) } answers {
                    written.incrementAndGet()
                    thirdArg()
                }
            }
            val engine = SherpaTtsEngine(mockk(), recordingDecoder = RecordingDecoder { opened.incrementAndGet(); null })
            engine.primeAudibleStateForTest(track = track, speaking = false, pendingTargetFrames = -1L)
            lateinit var router: TtsRouter
            val returned = CountDownLatch(1)
            var result: RecordingPlayback? = null
            var starts = 0
            val stopping = object : TtsEngine by engine {
                override fun playRecordingIfWanted(
                    recording: VoiceRecording,
                    isWanted: () -> Boolean,
                    onAudioStarted: (() -> Unit)?,
                ): RecordingPlayback {
                    if (!isAfterWantedCheck) router.stop()
                    val wanted = if (isAfterWantedCheck) {
                        { isWanted().also { router.stop() } }
                    } else {
                        isWanted
                    }
                    return engine.playRecordingIfWanted(recording, wanted) { starts++ }.also {
                        result = it
                        returned.countDown()
                    }
                }
            }
            val scope = ioTestScope().also { scopes += it }
            val backend = FakeOnlineTtsBackend(capabilities = null)
            router = TtsRouter(stopping, listOf(backend), selectedSource = { backend.id }, scope = scope)
            val queue = requireNotNull(router.startReadOutQueue(false))

            queue.enqueueRecording(recording)
            queue.finish()

            assertTrue(name, returned.await(AWAIT_MS, TimeUnit.MILLISECONDS))
            engine.awaitPlaybackDrained()
            assertEquals(name, RecordingPlayback.SUPERSEDED, result)
            assertEquals(name, 0, opened.get())
            assertEquals(name, 0, written.get())
            assertEquals(name, 0, starts)
            assertFalse(name, engine.speaking.value)
        }
    }

    private companion object {
        const val AWAIT_MS = 30_000L
    }
}
