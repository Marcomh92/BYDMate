package com.bydmate.app.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue

/**
 * A8: [ReplyTrackedTtsEngine] — the reply-level lifecycle behind the media coordinator's latch.
 *
 * Adversary angles: a stale queue draining after a newer reply must not clear the newer reply;
 * a drain with no installed message listener (or after detaching it) must clear nothing; every
 * superseding entry point must end the reply; and ordinary delegation (speaking, audible,
 * readiness, queue callbacks) must pass through unchanged with message-level events intact.
 */
class ReplyTrackedTtsEngineTest {

    private class RecordingListener : TtsEngine.SpeechQueue.MessageListener {
        val events = mutableListOf<String>()

        override fun onMessageAudioStart(id: Int) {
            events += "start$id"
        }

        override fun onMessageAudioEnd(id: Int) {
            events += "end$id"
        }

        override fun onDrained() {
            events += "drained"
        }
    }

    private class FakeQueue : TtsEngine.SpeechQueue {
        var listener: TtsEngine.SpeechQueue.MessageListener? = null
        var installedSpeechStartListener: (() -> Unit)? = null
        val enqueued = mutableListOf<String>()
        var finished = false
        var awaited = false
        var endMessages = 0
        var enqueueResult = true

        override fun enqueue(text: String): Boolean {
            enqueued += text
            return enqueueResult
        }

        override fun finish() {
            finished = true
        }

        override suspend fun awaitPlayed() {
            awaited = true
        }

        override fun endMessage() {
            endMessages++
        }

        override fun setSpeechStartListener(listener: (() -> Unit)?) {
            installedSpeechStartListener = listener
        }

        override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
            this.listener = listener
        }

        fun emitStart(id: Int) = listener?.onMessageAudioStart(id)

        fun emitEnd(id: Int) = listener?.onMessageAudioEnd(id)

        fun emitDrained() = listener?.onDrained()
    }

    @Suppress("TooManyFunctions") // one fake engine: every recorded entry point of the contract
    private class FakeEngine : TtsEngine {
        override val speaking: MutableStateFlow<Boolean> = MutableStateFlow(false)
        val calls = mutableListOf<String>()
        val queuePlan = mutableListOf<TtsEngine.SpeechQueue?>()
        var ready = true
        var audibleNow = false
        var speakResult = true
        var lastSpeakCallback: (() -> Unit)? = null
        var lastPlayCallback: (() -> Unit)? = null
        var lastStreamProgress: StreamProgress? = null
        var lastStreamChunks: BlockingQueue<FloatArray>? = null

        override fun isReady(): Boolean {
            calls += "isReady"
            return ready
        }

        override fun speak(text: String): Boolean {
            calls += "speak:$text"
            return speakResult
        }

        override fun speak(text: String, onAudioStarted: (() -> Unit)?): Boolean {
            calls += "speakCb:$text"
            lastSpeakCallback = onAudioStarted
            return speakResult
        }

        override fun speakOffline(text: String): Boolean {
            calls += "speakOffline:$text"
            return speakResult
        }

        override fun stop() {
            calls += "stop"
        }

        override fun reload() {
            calls += "reload"
        }

        override fun warmUp() {
            calls += "warmUp"
        }

        override fun prewarmNetwork() {
            calls += "prewarmNetwork"
        }

        override fun audible(): Boolean = audibleNow

        override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
            calls += "playPcm:${samples.size}@$sampleRate"
            return speakResult
        }

        override fun playPcm(samples: FloatArray, sampleRate: Int, onAudioStarted: (() -> Unit)?): Boolean {
            calls += "playPcmCb:${samples.size}@$sampleRate"
            lastPlayCallback = onAudioStarted
            return speakResult
        }

        override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean {
            calls += "playPcmStream:$sampleRate"
            lastStreamChunks = chunks
            return speakResult
        }

        override fun playPcmStream(
            chunks: BlockingQueue<FloatArray>,
            sampleRate: Int,
            progress: StreamProgress?,
        ): Boolean {
            calls += "playPcmStreamProgress:$sampleRate"
            lastStreamChunks = chunks
            lastStreamProgress = progress
            return speakResult
        }

        override fun awaitPlaybackDrained() {
            calls += "awaitPlaybackDrained"
        }

        override fun startQueue(): TtsEngine.SpeechQueue? {
            calls += "startQueue"
            return if (queuePlan.isEmpty()) FakeQueue() else queuePlan.removeAt(0)
        }
    }

    private fun startedTracked(engine: FakeEngine, queue: FakeQueue): Pair<ReplyTrackedTtsEngine, TtsEngine.SpeechQueue> {
        engine.queuePlan += queue
        val tracked = ReplyTrackedTtsEngine(engine)
        val wrapped = tracked.startQueue()!!
        assertTrue(tracked.replyActive.value)
        return tracked to wrapped
    }

    @Test fun `startQueue opens the reply and installed listener drained closes it after forwarding events`() {
        val engine = FakeEngine()
        val fakeQueue = FakeQueue()
        val (tracked, wrapped) = startedTracked(engine, fakeQueue)

        assertNotSame(fakeQueue, wrapped) // the returned queue is the tracking wrapper
        assertTrue(wrapped.enqueue("hello"))
        assertEquals(listOf("hello"), fakeQueue.enqueued)

        val listener = RecordingListener()
        wrapped.setMessageListener(listener)
        assertNotSame(listener, fakeQueue.listener) // events arrive through the watched listener

        fakeQueue.emitStart(0)
        fakeQueue.emitEnd(0)
        assertTrue(tracked.replyActive.value) // message boundaries never end the reply

        fakeQueue.emitDrained()
        assertFalse(tracked.replyActive.value)
        assertEquals(listOf("start0", "end0", "drained"), listener.events)

        wrapped.finish()
        wrapped.endMessage()
        runBlocking { wrapped.awaitPlayed() }
        assertTrue(fakeQueue.finished)
        assertEquals(1, fakeQueue.endMessages)
        assertTrue(fakeQueue.awaited)
    }

    @Test fun `startQueue returning null leaves the reply inactive`() {
        val engine = FakeEngine().apply { queuePlan += null }
        val tracked = ReplyTrackedTtsEngine(engine)

        assertNull(tracked.startQueue())
        assertFalse(tracked.replyActive.value)
    }

    @Test fun `startQueue returning null while a reply is active leaves that reply active`() {
        // A null-returning startQueue opens no newer reply, so it replaces nothing: the
        // already-active reply stays tracked and its own drain still closes it.
        val engine = FakeEngine()
        val fakeQueue = FakeQueue()
        val (tracked, wrapped) = startedTracked(engine, fakeQueue)
        val listener = RecordingListener()
        wrapped.setMessageListener(listener)

        engine.queuePlan += null
        assertNull(tracked.startQueue())
        assertTrue(tracked.replyActive.value)

        fakeQueue.emitDrained()
        assertEquals(listOf("drained"), listener.events)
        assertFalse(tracked.replyActive.value)
    }

    @Test fun `a stale queue draining after a newer reply cannot clear the newer reply`() {
        val engine = FakeEngine()
        val first = FakeQueue()
        val second = FakeQueue()
        engine.queuePlan += first
        engine.queuePlan += second
        val tracked = ReplyTrackedTtsEngine(engine)
        val firstListener = RecordingListener()
        val secondListener = RecordingListener()

        tracked.startQueue()!!.setMessageListener(firstListener)
        tracked.startQueue()!!.setMessageListener(secondListener)
        assertTrue(tracked.replyActive.value)

        first.emitDrained()
        assertEquals(listOf("drained"), firstListener.events) // stale listener still notified
        assertTrue(tracked.replyActive.value) // but the newer reply stays open

        second.emitDrained()
        assertEquals(listOf("drained"), secondListener.events)
        assertFalse(tracked.replyActive.value)
    }

    @Test fun `every superseding entry point ends the reply and delegates`() {
        val streamChunks = LinkedBlockingQueue<FloatArray>().apply { offer(floatArrayOf(0.1f)) }
        val cases: List<Triple<String, String, (ReplyTrackedTtsEngine) -> Unit>> = listOf(
            Triple("stop", "stop") { it.stop() },
            Triple("speak", "speak:x") { it.speak("x") },
            Triple("speak with callback", "speakCb:x") { it.speak("x") {} },
            Triple("speakOffline", "speakOffline:x") { it.speakOffline("x") },
            Triple("playPcm", "playPcm:2@16000") { it.playPcm(floatArrayOf(0f, 1f), 16_000) },
            Triple("playPcm with callback", "playPcmCb:2@16000") { it.playPcm(floatArrayOf(0f, 1f), 16_000) {} },
            Triple("playPcmStream", "playPcmStream:16000") { it.playPcmStream(streamChunks, 16_000) },
            Triple("playPcmStream with progress", "playPcmStreamProgress:16000") {
                it.playPcmStream(streamChunks, 16_000, null)
            },
            Triple("reload", "reload") { it.reload() },
        )

        for ((name, expectedCall, act) in cases) {
            val engine = FakeEngine()
            val (tracked, _) = startedTracked(engine, FakeQueue())

            act(tracked)

            assertFalse("case $name must end the reply", tracked.replyActive.value)
            assertTrue("case $name must delegate to the engine", engine.calls.contains(expectedCall))
        }
    }

    @Test fun `callbacks and stream arguments pass through to the delegate unchanged`() {
        val engine = FakeEngine()
        val tracked = ReplyTrackedTtsEngine(engine)
        val speakCallback: () -> Unit = {}
        val playCallback: () -> Unit = {}
        val progress = object : StreamProgress {
            override fun onFramesWritten(frames: Long) = Unit
            override fun onPlaybackSettled(frames: Long) = Unit
        }
        val chunks = LinkedBlockingQueue<FloatArray>()

        tracked.speak("hi", speakCallback)
        assertSame(speakCallback, engine.lastSpeakCallback)
        tracked.playPcm(floatArrayOf(1f), 8_000, playCallback)
        assertSame(playCallback, engine.lastPlayCallback)
        tracked.playPcmStream(chunks, 8_000, progress)
        assertSame(chunks, engine.lastStreamChunks)
        assertSame(progress, engine.lastStreamProgress)
    }

    @Test fun `drained without an installed listener and detaching the listener end nothing`() {
        val engine = FakeEngine()
        val fakeQueue = FakeQueue()
        val (tracked, wrapped) = startedTracked(engine, fakeQueue)

        fakeQueue.emitDrained() // no listener installed on the underlying queue: nothing arrives
        assertTrue(tracked.replyActive.value)

        val listener = RecordingListener()
        wrapped.setMessageListener(listener)
        wrapped.setMessageListener(null) // detaches without ending the reply
        assertNull(fakeQueue.listener)
        fakeQueue.emitDrained()
        assertTrue(tracked.replyActive.value)
        assertTrue(listener.events.isEmpty())

        tracked.stop()
        assertFalse(tracked.replyActive.value)
    }

    @Test fun `ordinary delegation stays unchanged while a reply is tracked`() {
        val engine = FakeEngine()
        val tracked = ReplyTrackedTtsEngine(engine)
        engine.queuePlan += FakeQueue()
        tracked.startQueue()
        assertTrue(tracked.replyActive.value)
        assertSame(engine.speaking, tracked.speaking)

        engine.speaking.value = true
        assertTrue(tracked.speaking.value)
        engine.audibleNow = true
        engine.speaking.value = false
        assertTrue(tracked.audible()) // the delegate's own audible, not the speaking flag

        engine.ready = false
        assertFalse(tracked.isReady())
        engine.speakResult = false
        assertFalse(tracked.speak("quiet"))
        engine.speakResult = true
        assertTrue(tracked.speak("loud"))

        tracked.warmUp()
        tracked.prewarmNetwork()
        tracked.awaitPlaybackDrained()
        assertEquals(
            listOf("warmUp", "prewarmNetwork", "awaitPlaybackDrained"),
            engine.calls.takeLast(3),
        )
    }
}
