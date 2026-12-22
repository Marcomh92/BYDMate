package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Phrase-cache identity is pinned at bind time: the bound speech fixes backend, gender and
 *  voice identity for the whole reply, so a settings flip mid-synthesis caches under the
 *  snapshot identity (never the old/new mix), and partial or empty audio is never cached. */
@Suppress("TooManyFunctions") // one test per snapshot dimension (identity, gender, stream)
class TtsRouterPhraseIdentityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()
    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    private fun router(
        delegate: RecordingTtsEngine,
        backend: FakeOnlineTtsBackend,
        gender: () -> TtsGender = { TtsGender.MALE },
        latencyStats: TtsLatencyStats? = null,
        phraseDir: File? = null,
    ): TtsRouter {
        val scope = ioTestScope()
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { backend.id },
            selectedGender = gender,
            scope = scope,
            phraseDir = phraseDir,
            onOnlineFailure = { failures += it },
            latencyStats = latencyStats,
        )
    }

    private fun awaitPlayed(queue: TtsEngine.SpeechQueue) {
        runBlocking { withTimeout(10_000) { queue.awaitPlayed() } }
    }

    private fun queueOf(router: TtsRouter, text: String): TtsEngine.SpeechQueue {
        val queue = router.startQueue()!!
        queue.enqueue(text)
        queue.endMessage()
        queue.finish()
        return queue
    }

    @Test
    fun `identity flipped mid-synthesis still caches under the bound snapshot`() {
        val delegate = RecordingTtsEngine()
        val stats = TtsLatencyStats()
        val backend = FakeOnlineTtsBackend(capabilities = null, identity = "voice-old")
        backend.synthesizeBehavior = { text ->
            backend.identity = "voice-new"
            TtsPcm(floatArrayOf(0.1f), 24_000)
        }
        val router = router(delegate, backend, latencyStats = stats)
        awaitPlayed(queueOf(router, "Pinned phrase."))
        assertEquals(1, router.phraseCacheSizeForTest())
        assertEquals("ttfa keyed by the snapshot identity", 1, stats.count("voice-old"))
        backend.identity = "voice-old"
        awaitPlayed(queueOf(router, "Pinned phrase."))
        assertEquals("snapshot identity replays from cache", 1, backend.synthesizeCalls)
        backend.identity = "voice-new"
        awaitPlayed(queueOf(router, "Pinned phrase."))
        assertEquals("the new identity is a different cache key", 2, backend.synthesizeCalls)
    }

    @Test
    fun `identity flipped mid-stream still caches the streamed phrase under the snapshot`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(identity = "stream-old")
        backend.streamBehavior = { request, sink ->
            backend.identity = "stream-new"
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(0.2f), 24_000))
        }
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "Streamed pinned."))
        assertEquals(1, router.phraseCacheSizeForTest())
        backend.identity = "stream-old"
        awaitPlayed(queueOf(router, "Streamed pinned."))
        assertEquals(1, backend.streamCalls)
    }

    @Test
    fun `gender captured at bind decides the cache key`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        var gender = TtsGender.MALE
        val router = router(delegate, backend, gender = { gender })
        awaitPlayed(queueOf(router, "Gendered phrase."))
        gender = TtsGender.FEMALE
        awaitPlayed(queueOf(router, "Gendered phrase."))
        assertEquals(2, backend.synthesizeCalls)
        assertEquals(listOf(TtsGender.MALE, TtsGender.FEMALE), backend.bindGenders.toList())
    }

    @Test
    fun `a bound speech without identity records ttfa under the backend fallback key`() {
        val delegate = RecordingTtsEngine()
        val stats = TtsLatencyStats()
        val backend = FakeOnlineTtsBackend(identity = null)
        val router = router(delegate, backend, latencyStats = stats)
        awaitPlayed(queueOf(router, "Anonymous voice reply here."))
        assertEquals(1, stats.count("gemini|-"))
        assertEquals(0, stats.count(""))
    }

    @Test
    fun `a heard partial stream is never cached`() {
        val delegate = RecordingTtsEngine()
        delegate.streamGate = CountDownLatch(1)
        delegate.gateWaitsForQueueEnd = true
        val backend = FakeOnlineTtsBackend()
        val producerGate = CountDownLatch(1)
        var succeed = false
        backend.streamBehavior = { request, sink ->
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(1f), 24_000))
            if (!succeed) {
                producerGate.await(10, TimeUnit.SECONDS)
                throw IOException("cut mid phrase")
            }
        }
        val router = router(delegate, backend)
        awaitPlayedAsync(router, delegate, producerGate)
        assertEquals(OnlineTtsFailureOutcome.PARTIAL, failures.single().outcome)
        assertEquals("partial audio must not be cached", 0, router.phraseCacheSizeForTest())
        succeed = true
        awaitPlayed(queueOf(router, "Short phrase."))
        assertEquals("the phrase is synthesized again, not replayed", 2, backend.streamCalls)
        assertEquals(1, router.phraseCacheSizeForTest())
    }

    private fun awaitPlayedAsync(
        router: TtsRouter,
        delegate: RecordingTtsEngine,
        producerGate: CountDownLatch,
    ) {
        val queue = queueOf(router, "Short phrase.")
        awaitTrue { delegate.streamChunkTaken.count == 0L }
        producerGate.countDown()
        awaitPlayed(queue)
    }

    @Test
    fun `a stream ending without audio is never cached`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { _, _ -> Unit }
        val router = router(delegate, backend)
        awaitPlayed(queueOf(router, "Silent phrase."))
        assertEquals(2, backend.streamCalls)
        assertEquals(0, router.phraseCacheSizeForTest())
        assertEquals(1, delegate.createdQueues.size)
    }

    @Test
    fun `a phrase persisted under one identity is missed under another identity on disk`() {
        val dir = tempFolder.newFolder()
        val firstDelegate = RecordingTtsEngine()
        val firstBackend = FakeOnlineTtsBackend(capabilities = null, identity = "disk-a")
        val firstRouter = router(firstDelegate, firstBackend, phraseDir = dir)
        awaitPlayed(queueOf(firstRouter, "Disks."))
        awaitTrue { dir.listFiles()?.any { it.name.endsWith(".pcm") } == true }
        val secondDelegate = RecordingTtsEngine()
        val secondBackend = FakeOnlineTtsBackend(capabilities = null, identity = "disk-b")
        val secondRouter = router(secondDelegate, secondBackend, phraseDir = dir)
        awaitPlayed(queueOf(secondRouter, "Disks."))
        assertEquals("identity B must not replay identity A audio", 1, secondBackend.synthesizeCalls)
        secondBackend.identity = "disk-a"
        awaitPlayed(queueOf(secondRouter, "Disks."))
        assertEquals("identity A hits its persisted phrase again", 1, secondBackend.synthesizeCalls)
    }

    @Test
    fun `a phrase file written under the old v4 key is unreachable`() {
        val dir = tempFolder.newFolder()
        val oldKey = "v4|gemini|MALE|disk-a|Disks."
        val digest = MessageDigest.getInstance("SHA-256").digest(oldKey.toByteArray(Charsets.UTF_8))
        val oldFile = File(dir, digest.joinToString("") { "%02x".format(it) } + ".pcm")
        oldFile.writeBytes(PhraseDiskCache.encode(TtsPcm(floatArrayOf(0.9f), 24_000)))
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null, identity = "disk-a")
        val router = router(delegate, backend, phraseDir = dir)
        awaitPlayed(queueOf(router, "Disks."))
        assertEquals("v5 keys never resolve a v4 file", 1, backend.synthesizeCalls)
        assertEquals(1, delegate.playPcmCalls.size)
    }
}
