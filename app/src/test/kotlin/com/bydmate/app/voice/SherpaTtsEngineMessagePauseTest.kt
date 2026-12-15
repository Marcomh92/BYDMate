package com.bydmate.app.voice

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * U4: offline [SherpaTtsEngine.QueuedSpeech] message boundaries.
 * Adversary angles: lazy pause only when text was enqueued, no trailing/leading pause,
 * stop leaves a pending pause unconsumed, completion and the shared pause constant.
 *
 * JVM limitation: without the native sherpa-onnx lib createTts() fails, so synthesis and the
 * real 300 ms zero-frame write never run here. The flag mechanics below are asserted through
 * the queue's own [AtomicBoolean] fields ([pausePending], [hasEnqueuedText]) via reflection;
 * the rendered-silence timing itself is verified on-device.
 */
class SherpaTtsEngineMessagePauseTest {

    private fun readyEngine(): SherpaTtsEngine {
        val mm = mockk<TtsModelManager>(relaxed = true) { every { isReady(any()) } returns true }
        return SherpaTtsEngine(mm)
    }

    @Test fun `pause constant is 300ms and endMessage exists as default no-op`() {
        assertEquals(300L, TtsEngine.INTER_MESSAGE_PAUSE_MS)
        val noop = object : TtsEngine.SpeechQueue {
            override fun enqueue(text: String) = true
            override fun finish() = Unit
        }
        noop.endMessage() // default must not throw
    }

    private fun pauseArmed(queue: TtsEngine.SpeechQueue): Boolean =
        (queue.javaClass.getDeclaredField("pausePending").apply { isAccessible = true }.get(queue) as AtomicBoolean).get()

    private fun textEnqueued(queue: TtsEngine.SpeechQueue): Boolean =
        (queue.javaClass.getDeclaredField("hasEnqueuedText").apply { isAccessible = true }.get(queue) as AtomicBoolean).get()

    @Test fun `flags start disarmed and endMessage without text arms nothing`() {
        val queue = readyEngine().startQueue()!!
        assertFalse(textEnqueued(queue))
        assertFalse(pauseArmed(queue))
        queue.endMessage() // no text since the boundary: must not schedule a leading pause
        assertFalse(textEnqueued(queue))
        assertFalse(pauseArmed(queue))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
    }

    @Test fun `enqueue sets the text flag, endMessage arms the pause, next enqueue consumes it`() {
        val queue = readyEngine().startQueue()!!
        assertTrue(queue.enqueue("Первое предложение."))
        assertTrue(textEnqueued(queue))
        assertFalse(pauseArmed(queue))
        queue.endMessage()
        assertTrue(pauseArmed(queue))
        assertTrue(queue.enqueue("Второе предложение."))
        assertFalse(pauseArmed(queue)) // consumed exactly once: no second pause follows
        assertTrue(textEnqueued(queue))
        queue.finish()
        // finish() appends no trailing pause: it completes once the queue drained.
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        assertFalse(pauseArmed(queue))
    }

    @Test fun `blank enqueue is rejected and arms nothing`() {
        val queue = readyEngine().startQueue()!!
        assertFalse(queue.enqueue("   "))
        assertFalse(textEnqueued(queue))
        queue.endMessage() // nothing enqueued: must stay a no-op
        assertFalse(pauseArmed(queue))
        queue.finish()
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
    }

    @Test fun `stop leaves an armed pause unconsumed and rejects further enqueue`() {
        val engine = readyEngine()
        val queue = engine.startQueue()!!
        assertTrue(queue.enqueue("Первое предложение."))
        queue.endMessage()
        assertTrue(pauseArmed(queue))
        queue.finish()
        engine.stop()
        assertFalse(queue.enqueue("Второе."))
        assertTrue(pauseArmed(queue)) // cancelled, never consumed by another enqueue
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
        assertFalse(engine.speaking.value)
        assertFalse(engine.audible())
    }

    @Test fun `stop before finish rejects enqueue while a pause is still armed`() {
        val engine = readyEngine()
        val queue = engine.startQueue()!!
        assertTrue(queue.enqueue("Первое предложение."))
        queue.endMessage()
        assertTrue(pauseArmed(queue))
        engine.stop()
        assertFalse(queue.enqueue("Второе."))
        assertTrue(pauseArmed(queue))
    }
}
