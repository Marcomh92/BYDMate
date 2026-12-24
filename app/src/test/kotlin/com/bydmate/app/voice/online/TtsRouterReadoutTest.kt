package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P11-T1 read-out routing in [TtsRouter] (plan Section 4.6.4, AV-16): `startReadOutQueue`
 * with `local = true` forces the delegate's local queue even while an online source is
 * selected, and a read-out on the online route speaks through the backend but never reads
 * or writes the phrase cache (`persistPhrases = false`), so message audio cannot outlive
 * the AV-16 clearing.
 */
class TtsRouterReadoutTest {

    private val scopes = mutableListOf<CoroutineScope>()
    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    private fun router(delegate: RecordingTtsEngine, backend: FakeOnlineTtsBackend?): TtsRouter {
        val scope = ioTestScope()
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOfNotNull(backend),
            selectedSource = { backend?.id ?: TtsRouter.OFFLINE },
            scope = scope,
            onOnlineFailure = { failures += it },
        )
    }

    private fun awaitPlayed(queue: TtsEngine.SpeechQueue) {
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
    }

    private fun speakReadOut(router: TtsRouter, local: Boolean, text: String): TtsEngine.SpeechQueue {
        val queue = router.startReadOutQueue(local)!!
        queue.enqueue(text)
        queue.endMessage()
        queue.finish()
        return queue
    }

    @Test
    fun `forced local read-out uses the local queue even with an online source selected`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)

        val queue = speakReadOut(router, local = true, text = "Anna on WhatsApp: hello there")

        awaitPlayed(queue)
        assertEquals(listOf("Anna on WhatsApp: hello there"), delegate.createdQueues.single().enqueued.toList())
        assertEquals("the online backend must not synthesize for a forced local read-out", 0, backend.synthesizeCalls)
        assertTrue("the online backend must never be bound for a forced local read-out", backend.bindGenders.isEmpty())
    }

    @Test
    fun `assistant voice read-out goes online and leaves the phrase cache untouched`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)
        // Under the 40 character cache cap: a reply queue would persist this phrase.
        val text = "Anna: hello there, via link."

        val queue = speakReadOut(router, local = false, text = text)
        awaitPlayed(queue)
        awaitTrue(deadlineMs = 5_000) { backend.synthesizeCalls == 1 }

        assertEquals(0, router.phraseCacheSizeForTest())

        // A normal reply queue with the same short text still synthesizes again (nothing
        // was cached by the read-out), proving no read-out audio entered the cache.
        val replyQueue = router.startQueue()!!
        replyQueue.enqueue(text)
        replyQueue.endMessage()
        replyQueue.finish()
        awaitPlayed(replyQueue)
        awaitTrue(deadlineMs = 5_000) { backend.synthesizeCalls == 2 }
        assertEquals(1, router.phraseCacheSizeForTest())
    }

    @Test
    fun `read-out never reads the phrase cache even for a cached short phrase`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)
        // Same short text as above: a normal queue caches it first, so a read-out that
        // (wrongly) read the cache would replay it without a new synthesis.
        val text = "Anna: hello there, via link."

        val replyQueue = router.startQueue()!!
        replyQueue.enqueue(text)
        replyQueue.endMessage()
        replyQueue.finish()
        awaitPlayed(replyQueue)
        awaitTrue(deadlineMs = 5_000) { backend.synthesizeCalls == 1 && router.phraseCacheSizeForTest() == 1 }

        val queue = speakReadOut(router, local = false, text = text)
        awaitPlayed(queue)
        awaitTrue(deadlineMs = 5_000) { backend.synthesizeCalls == 2 }
        assertEquals("a read-out must synthesize again instead of reading the cache", 2, backend.synthesizeCalls)
        assertEquals("a read-out must not write the cache on its way through either", 1, router.phraseCacheSizeForTest())
    }

    @Test
    fun `read-out on the offline source delegates without any backend call`() {
        val delegate = RecordingTtsEngine()
        val router = router(delegate, backend = null)

        val queue = speakReadOut(router, local = false, text = "Local read-out text.")

        awaitPlayed(queue)
        assertEquals(listOf("Local read-out text."), delegate.createdQueues.single().enqueued.toList())
        assertTrue(failures.isEmpty())
    }
}
