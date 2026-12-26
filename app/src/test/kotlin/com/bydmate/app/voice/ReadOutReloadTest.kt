package com.bydmate.app.voice

import com.bydmate.app.assistant.stage.MessageReadOut
import com.bydmate.app.assistant.stage.MessageReadOutResult
import com.bydmate.app.assistant.stage.ReadOutPart
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C-5: the voice or engine is changed ([TtsEngine.reload]) while a message is read out, over
 * [ReloadRig], with the local and with an online voice.
 *
 * Adversary angles: the dropped read-out never reported (media stays paused), reported twice, a
 * wrong result, and a report for a queue that had already drained, was stopped or was replaced.
 * Speech is a recording, the one output that reaches the track without a voice model.
 */
class ReadOutReloadTest {

    private val rig = ReloadRig()
    private val recording = VoiceRecording(byteArrayOf(1, 2, 3), "audio/ogg")
    private val results: MutableList<MessageReadOutResult> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() {
        rigs.asReversed().forEach { it.close() }
        rig.close()
    }

    private fun assertInterruptedOnce() {
        assertEquals(1, rig.interruptions.get())
        assertEquals(listOf(MessageReadOutResult.INTERRUPTED_BY_SPEECH), results.toList())
        assertEquals(listOf("pause", "resume"), rig.media.toList())
        assertFalse(rig.tracked.speaking.value)
        assertFalse(rig.tracked.replyActive.value)
    }

    private fun reloadMidPlayback(vararg parts: ReadOutPart) {
        rig.isWriteHeld = true
        rig.stage.startMessageReadOut(MessageReadOut(parts.toList(), "Anna", null, null)) { results += it }
        assertTrue("playback never started", rig.writing.await(ReloadRig.AWAIT_S, TimeUnit.SECONDS))
        assertEquals("media is paused while it plays", listOf("pause"), rig.media.toList())

        rig.tracked.reload()

        assertInterruptedOnce()
        rig.tracked.reload()
        rig.releaseWrite()
        rig.engine.awaitPlaybackDrained()
        assertInterruptedOnce()
    }

    @Test
    fun `a reload during a local read-out reports one interruption and media resumes`() {
        reloadMidPlayback(ReadOutPart.Recording(recording))
    }

    @Test
    fun `a reload during an online read-out reports one interruption and media resumes`() {
        rig.isOnline = true

        reloadMidPlayback(ReadOutPart.Recording(recording))
    }

    @Test
    fun `a reload after the online voice fell back to the local one still reports once`() {
        rig.isOnline = true
        rig.backend.synthesizeBehavior = { error("provider down") }

        reloadMidPlayback(ReadOutPart.Speech("Anna says"), ReadOutPart.Recording(recording))
    }

    // --- nothing left to report ---

    private val rigs = mutableListOf<ReloadRig>()

    private fun newRig(online: Boolean) = ReloadRig().also {
        it.isOnline = online
        rigs += it
    }

    private class Events : TtsEngine.SpeechQueue.MessageListener {
        val drained = CountDownLatch(1)
        val interruptions = AtomicInteger()

        override fun onDrained() {
            drained.countDown()
        }

        override fun onInterrupted() {
            interruptions.incrementAndGet()
        }
    }

    private fun ReloadRig.openReadOut(events: Events, local: Boolean = false): TtsEngine.SpeechQueue {
        val queue = requireNotNull(tracked.startReadOutQueue(local))
        queue.setMessageListener(events)
        return queue
    }

    @Test
    fun `a reload after the read-out drained reports nothing`() {
        listOf(false, true).forEach { isOnline ->
            val voice = newRig(isOnline)
            val events = Events()
            val queue = voice.openReadOut(events)
            queue.enqueueRecording(recording)
            queue.finish()
            runBlocking { withTimeout(AWAIT_S * 1_000) { queue.awaitPlayed() } }
            assertTrue("online=$isOnline", events.drained.await(AWAIT_S, TimeUnit.SECONDS))

            voice.tracked.reload()

            assertEquals("online=$isOnline", 0, events.interruptions.get())
        }
    }

    @Test
    fun `a reload after a stop reports nothing`() {
        listOf(false, true).forEach { isOnline ->
            val voice = newRig(isOnline)
            val events = Events()
            voice.openReadOut(events)

            voice.tracked.stop()
            voice.tracked.reload()

            assertEquals("online=$isOnline", 0, events.interruptions.get())
        }
    }

    @Test
    fun `a reload reports only the newer queue, not the one it replaced`() {
        val cases = listOf(
            Triple("local after local", false, false),
            Triple("online after online", true, false),
            Triple("local after online", true, true),
        )
        cases.forEach { (name, isOnline, isNewerLocal) ->
            val voice = newRig(isOnline)
            val older = Events()
            val newer = Events()
            voice.openReadOut(older)
            voice.openReadOut(newer, local = isNewerLocal)

            voice.tracked.reload()

            assertEquals(name, 0, older.interruptions.get())
            assertEquals(name, 1, newer.interruptions.get())
        }
    }

    private companion object {
        const val AWAIT_S = ReloadRig.AWAIT_S
    }
}
