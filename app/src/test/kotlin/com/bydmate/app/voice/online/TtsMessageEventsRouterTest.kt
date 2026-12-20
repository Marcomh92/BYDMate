package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit

/**
 * P2-U1: message-level events of the online router ([TtsRouter]) and of its local-fallback
 * path.
 *
 * Adversary angles: events out of order around the 300 ms inter-message pause (INV-409),
 * a start claimed before the first audible write (INV-410), a throwing listener breaking
 * playback, events after stop, and fallback events that must keep the online message ids
 * even though the offline queue runs its own id space.
 */
class TtsMessageEventsRouterTest {

    /** Shared ordered log: playback-path entries and listener entries interleave here. */
    private class RecordingListener(
        private val log: MutableList<String>,
        private val throwOnStart: Boolean = false,
        private val throwOnEnd: Boolean = false,
        private val throwOnDrained: Boolean = false,
    ) : TtsEngine.SpeechQueue.MessageListener {
        override fun onMessageAudioStart(id: Int) {
            log += "start$id"
            if (throwOnStart) error("listener boom")
        }

        override fun onMessageAudioEnd(id: Int) {
            log += "end$id"
            if (throwOnEnd) error("listener boom")
        }

        override fun onDrained() {
            log += "drained"
            if (throwOnDrained) error("listener boom")
        }
    }

    private open class FakeTtsEngine : TtsEngine {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var stopCalls = 0

        override fun isReady() = true
        override fun speak(text: String): Boolean = true
        override fun stop() { stopCalls++ }
        override val speaking: StateFlow<Boolean> = MutableStateFlow(false)

        override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
            events += "pcm"
            return true
        }

        override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean {
            events += "stream"
            var wrote = false
            var chunk = chunks.poll(5, TimeUnit.SECONDS)
            while (chunk != null && chunk.isNotEmpty()) {
                wrote = true
                chunk = chunks.poll(5, TimeUnit.SECONDS)
            }
            return wrote
        }

        override fun startQueue(): TtsEngine.SpeechQueue = object : TtsEngine.SpeechQueue {
            override fun enqueue(text: String) = true
            override fun finish() = Unit
        }
    }

    /**
     * Offline delegate queue for the fallback path: enqueues are recorded, `awaitPlayed`
     * suspends until the test fires the queue's drained event (or releases it), so the test
     * drives the local message timeline exactly like the real local watcher would.
     */
    private class FakeOfflineQueue : TtsEngine.SpeechQueue {
        val enqueued: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var finished = false
        @Volatile var listener: TtsEngine.SpeechQueue.MessageListener? = null
        private val played = kotlinx.coroutines.CompletableDeferred<Unit>()

        override fun enqueue(text: String): Boolean {
            enqueued += text
            return true
        }

        override fun finish() {
            finished = true
        }

        override suspend fun awaitPlayed() {
            played.await()
        }

        override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
            this.listener = listener
        }

        /** Fires the local start of [id] through the router's bridge listener. */
        fun fireStart(id: Int) {
            listener?.onMessageAudioStart(id)
        }

        /** Fires the local end of [id] through the router's bridge listener. */
        fun fireEnd(id: Int) {
            listener?.onMessageAudioEnd(id)
        }

        /** Fires the local drained and releases [awaitPlayed], whenever the router awaits it. */
        fun fireDrained() {
            listener?.onDrained()
            played.complete(Unit)
        }
    }

    private class FakeBackend : OnlineTtsBackend {
        override val id = "gemini"

        override suspend fun synthesize(text: String, gender: TtsGender) =
            TtsPcm(floatArrayOf(text.first().code.toFloat(), text.length.toFloat()), 16_000)

        override suspend fun configured() = true
    }

    private class SlowThrowingBackend : OnlineTtsBackend {
        override val id = "gemini"

        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
            delay(800)
            throw IOException("online voice refused")
        }

        override suspend fun configured() = true
    }

    /** Succeeds except for clauses containing [failMarker]: message 0 online, message 1 falls back. */
    private class SelectiveBackend(private val failMarker: String) : OnlineTtsBackend {
        override val id = "gemini"

        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm {
            if (text.contains(failMarker)) throw IOException("online voice refused")
            return TtsPcm(floatArrayOf(text.first().code.toFloat(), text.length.toFloat()), 16_000)
        }

        override suspend fun configured() = true
    }

    private class ThrowingBackend : OnlineTtsBackend {
        override val id = "gemini"

        override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm =
            throw IOException("online voice refused")

        override suspend fun configured() = true
    }

    private fun awaitTrue(deadlineMs: Long = 10_000, pollMs: Long = 20L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(pollMs)
        }
        assertTrue("condition not met", condition())
    }

    private fun ioScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun router(delegate: TtsEngine, backend: OnlineTtsBackend, scope: CoroutineScope) =
        TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { backend.id },
            scope = scope,
        )

    @Test
    fun `online two messages emit start and end per message with the pause between them`() {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val delegate = object : FakeTtsEngine() {
            override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
                log += "pcm"
                return true
            }

            override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean {
                log += "stream"
                var wrote = false
                var chunk = chunks.poll(5, TimeUnit.SECONDS)
                while (chunk != null && chunk.isNotEmpty()) {
                    wrote = true
                    if (chunk.all { it == 0f }) pauseChunks += chunk.size to sampleRate
                    chunk = chunks.poll(5, TimeUnit.SECONDS)
                }
                return wrote
            }

            val pauseChunks: MutableList<Pair<Int, Int>> = Collections.synchronizedList(mutableListOf())
        }
        val r = router(delegate, FakeBackend(), ioScope())
        val queue = r.startQueue()!!
        queue.setMessageListener(RecordingListener(log))

        assertTrue(queue.enqueue("First message plays now. "))
        queue.endMessage()
        assertTrue(queue.enqueue("Second message plays next. "))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        awaitTrue { log.contains("drained") }

        // INV-409 pinned numerically: the pause between messages is a silence chunk of
        // exactly INTER_MESSAGE_PAUSE_MS at the stream sample rate, never an empty buffer.
        assertTrue("pause chunks recorded, was: ${delegate.pauseChunks}", delegate.pauseChunks.isNotEmpty())
        val (pauseFrames, pauseRate) = delegate.pauseChunks.first()
        assertEquals(
            pauseRate * TtsEngine.INTER_MESSAGE_PAUSE_MS / 1000L,
            pauseFrames.toLong(),
        )

        val snapshot = log.toList()
        // Message events in order, exactly one start/end pair per message, then drained.
        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            snapshot.filter { it.startsWith("start") || it.startsWith("end") || it == "drained" },
        )
        // INV-409: the 300 ms pause is rendered between the messages, after end0 and before
        // the second message's audio (and therefore before its start event).
        assertTrue("pause between messages, was: $snapshot", snapshot.indexOf("end0") < snapshot.indexOf("stream"))
        assertTrue("pause before start1, was: $snapshot", snapshot.indexOf("stream") < snapshot.indexOf("start1"))
        // INV-410: a start never precedes the first audible write of its message.
        assertTrue("start0 after first pcm, was: $snapshot", snapshot.indexOf("pcm") < snapshot.indexOf("start0"))
    }

    @Test
    fun `throwing end and drained listeners do not break playback`() {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val delegate = object : FakeTtsEngine() {
            val pcmCount = java.util.concurrent.atomic.AtomicInteger(0)

            override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
                pcmCount.incrementAndGet()
                return true
            }
        }
        val r = router(delegate, FakeBackend(), ioScope())
        val queue = r.startQueue()!!
        queue.setMessageListener(RecordingListener(log, throwOnEnd = true, throwOnDrained = true))

        assertTrue(queue.enqueue("First message plays now. "))
        queue.endMessage()
        assertTrue(queue.enqueue("Second message plays next. "))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        awaitTrue { log.contains("drained") }

        assertEquals(2, delegate.pcmCount.get())
        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            log.filter { it.startsWith("start") || it.startsWith("end") || it == "drained" },
        )
    }

    @Test
    fun `online single message emits start end drained and no pause`() {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val delegate = object : FakeTtsEngine() {
            override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
                log += "pcm"
                return true
            }
        }
        val r = router(delegate, FakeBackend(), ioScope())
        val queue = r.startQueue()!!
        queue.setMessageListener(RecordingListener(log))

        assertTrue(queue.enqueue("Only message plays now. "))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        awaitTrue { log.contains("drained") }

        assertEquals(
            listOf("start0", "end0", "drained"),
            log.filter { it.startsWith("start") || it.startsWith("end") || it == "drained" },
        )
        assertTrue("no inter-message pause for one message, was: $log", !log.contains("stream"))
    }

    @Test
    fun `a throwing online listener does not break playback`() {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val delegate = object : FakeTtsEngine() {
            val pcmCount = java.util.concurrent.atomic.AtomicInteger(0)

            override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
                pcmCount.incrementAndGet()
                return true
            }
        }
        val r = router(delegate, FakeBackend(), ioScope())
        val queue = r.startQueue()!!
        queue.setMessageListener(RecordingListener(log, throwOnStart = true))

        assertTrue(queue.enqueue("First message plays now. "))
        queue.endMessage()
        assertTrue(queue.enqueue("Second message plays next. "))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        awaitTrue { log.contains("drained") }

        assertEquals(2, delegate.pcmCount.get())
        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            log.filter { it.startsWith("start") || it.startsWith("end") || it == "drained" },
        )
    }

    @Test
    fun `online stop emits no further message events`() {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val delegate = FakeTtsEngine()
        val r = router(delegate, SlowThrowingBackend(), ioScope())
        val queue = r.startQueue()!!
        queue.setMessageListener(RecordingListener(log))

        assertTrue(queue.enqueue("First message plays now. "))
        queue.finish()
        r.stop()
        val afterStop = log.toList()
        // The slowed synthesis fails at ~800 ms; a wrongly delivered event could only
        // land around then. Poll until that moment is long past, failing fast on the
        // first stray event instead of trusting one fixed sleep.
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            assertEquals("event after stop, was: $log", afterStop, log.toList())
            Thread.sleep(25)
        }
        assertTrue("nothing may start after stop, was: $log", log.none { it.startsWith("start") })
    }

    @Test
    fun `local fallback keeps the online message ids in order`() {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val offline = FakeOfflineQueue()
        val delegate = object : FakeTtsEngine() {
            override fun startQueue(): TtsEngine.SpeechQueue = offline
        }
        val r = router(delegate, ThrowingBackend(), ioScope())
        val queue = r.startQueue()!!
        queue.setMessageListener(RecordingListener(log))

        assertTrue(queue.enqueue("First fallback message plays. "))
        queue.endMessage()
        assertTrue(queue.enqueue("Second fallback message plays. "))
        queue.finish()

        // Wait until the router handed the clauses to the local queue and bridged its listener.
        awaitTrue { offline.enqueued.isNotEmpty() && offline.listener != null }

        offline.fireStart(0)
        offline.fireEnd(0)
        offline.fireStart(1)
        offline.fireEnd(1)
        offline.fireDrained()

        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        awaitTrue { log.contains("drained") }

        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            log.filter { it.startsWith("start") || it.startsWith("end") || it == "drained" },
        )
    }

    @Test
    fun `fallback remaps offline id 0 to online message 1 when message 0 played online`() {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val offline = FakeOfflineQueue()
        val delegate = object : FakeTtsEngine() {
            override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
                log += "pcm"
                return true
            }

            override fun startQueue(): TtsEngine.SpeechQueue = offline
        }
        val r = router(delegate, SelectiveBackend("Second"), ioScope())
        val queue = r.startQueue()!!
        queue.setMessageListener(RecordingListener(log))

        assertTrue(queue.enqueue("First message plays now. "))
        queue.endMessage()
        assertTrue(queue.enqueue("Second message falls back. "))
        queue.finish()

        // Message 0 completes online; only message 1 is handed to the local queue,
        // where it becomes the local queue's message 0.
        awaitTrue { log.contains("end0") }
        awaitTrue { offline.enqueued.any { it.contains("Second") } && offline.listener != null }
        assertTrue(
            "only the failed message is handed off, was: ${offline.enqueued}",
            offline.enqueued.none { it.contains("First") },
        )

        offline.fireStart(0)
        offline.fireEnd(0)
        offline.fireDrained()

        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        awaitTrue { log.contains("drained") }

        // Non-identity remap: local id 0 must surface as online id 1 (a pass-through
        // bridge would re-fire start0, which the tracker suppresses, losing start1).
        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            log.filter { it.startsWith("start") || it.startsWith("end") || it == "drained" },
        )
    }

    @Test
    fun `offline fallback start closes an online message that never reported its end`() {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val offline = FakeOfflineQueue()
        val releasePcm = java.util.concurrent.CountDownLatch(1)
        val pcmEntered = java.util.concurrent.CountDownLatch(1)
        val delegate = object : FakeTtsEngine() {
            override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean =
                playPcm(samples, sampleRate, null)

            // Mirror SherpaTtsEngine's 3-arg override: report audio-start after
            // the first write while playPcm is still in flight (before returning).
            // The interface default fires the callback only after the 2-arg body
            // returns, which would never happen while blocked below.
            override fun playPcm(samples: FloatArray, sampleRate: Int, onAudioStarted: (() -> Unit)?): Boolean {
                pcmEntered.countDown()
                runCatching { onAudioStarted?.invoke() }
                // Hold message 0's playback open: its online end cannot be reported
                // while the first write is still blocked here.
                val released = releasePcm.await(10, TimeUnit.SECONDS)
                log += "pcm"
                // A latch timeout is a failed write, not a silent success: if the
                // test thread was starved past 10 s, surface it instead of passing.
                return released
            }

            override fun startQueue(): TtsEngine.SpeechQueue = offline
        }
        val r = router(delegate, SelectiveBackend("fails"), ioScope())
        val queue = r.startQueue()!!
        queue.setMessageListener(RecordingListener(log))

        // Message 0 spans two clauses: the first plays online, the second (still
        // message 0, so no online boundary end is emitted) fails synthesis and,
        // after the retry budget, switches the remainder to the local queue.
        // Message 1 sits behind it in the clause channel and is handed off too.
        assertTrue(queue.enqueue("First message plays now. Second clause fails here. "))
        queue.endMessage()
        assertTrue(queue.enqueue("Third message falls back. "))
        queue.finish()

        awaitTrue { pcmEntered.count == 0L && log.contains("start0") }
        assertEquals("online message 0 still open", 1L, releasePcm.count)
        assertTrue("no end0 while the first clause is still blocked, was: $log", !log.contains("end0"))

        // Unary playback is strictly sequential: the failing second clause of
        // message 0 (and with it the switch to the local queue) can only run
        // after this blocked write returns. Release it now — holding it would
        // make the awaitTrue below for the local hand-off time out at 10 s.
        releasePcm.countDown()

        awaitTrue { offline.enqueued.any { it.contains("Third") } && offline.listener != null }
        assertTrue(
            "the failed message-0 remainder was handed off first, was: ${offline.enqueued}",
            offline.enqueued.firstOrNull()?.contains("Second clause fails") == true,
        )
        assertTrue("end0 still not reported after the local switch, was: $log", !log.contains("end0"))

        // The local queue produced no audio for its first handed-off group
        // (online message 0's remainder): it reports no start/end for local
        // id 0 and starts local id 1 — online message 1 — directly. The bridge
        // must first close the still-open online message 0
        // (closeOnlineMessageBefore), then emit start1.
        offline.fireStart(1)
        assertEquals(
            "end0 immediately precedes start1, was: $log",
            log.indexOf("start1") - 1,
            log.indexOf("end0"),
        )
        assertTrue(
            "guard fired after online playback was released, was: $log",
            log.indexOf("pcm") in 0 until log.indexOf("end0"),
        )

        offline.fireEnd(1)
        offline.fireDrained()

        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        awaitTrue { log.contains("drained") }

        assertEquals(
            listOf("start0", "end0", "start1", "end1", "drained"),
            log.filter { it.startsWith("start") || it.startsWith("end") || it == "drained" },
        )
    }
}
