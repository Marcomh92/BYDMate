package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections

/** Settings previews: one whole-message request (streamed or unary by the bound backend),
 *  supersession of everything earlier, local fallback through delegate speak, the Google
 *  setup no-retry rule, and first-chunk deadlines on the preview route. */
@Suppress("TooManyFunctions") // one test per preview route (streamed, unary, offline, cut)
class TtsRouterPreviewTest {

    private val scopes = mutableListOf<CoroutineScope>()
    private val failures: MutableList<OnlineTtsFailure> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    private fun router(
        delegate: RecordingTtsEngine,
        backend: FakeOnlineTtsBackend,
        synthTimeoutMs: Long = TtsTimeouts.UNARY_MS,
    ): TtsRouter {
        val scope = ioTestScope()
        scopes += scope
        return TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { backend.id },
            scope = scope,
            synthTimeoutMs = synthTimeoutMs,
            onOnlineFailure = { failures += it },
        )
    }

    @Test
    fun `preview on a streaming backend uses one streamed full-text request not unary`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(0.5f), 24_000))
        }
        val router = router(delegate, backend)
        assertTrue(router.speakPreview("Streaming preview of the selected voice."))
        awaitTrue { delegate.streamCalls.isNotEmpty() }
        assertEquals(1, backend.streamCalls)
        assertEquals(0, backend.synthesizeCalls)
        assertEquals("Streaming preview of the selected voice.", backend.streamRequests.single().text)
        assertEquals(0, backend.streamRequests.single().messageId)
        assertEquals(listOf(0.5f), delegate.streamCalls.single().first)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `preview on a unary backend keeps the unary path`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        val router = router(delegate, backend)
        assertTrue(router.speakPreview("Unary preview of the selected voice."))
        awaitTrue { delegate.playPcmCalls.isNotEmpty() }
        assertEquals(listOf("Unary preview of the selected voice."), backend.synthTexts.toList())
        assertEquals(0, backend.streamCalls)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `preview with no online source is spoken by the delegate`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        val scope = ioTestScope()
        scopes += scope
        val router = TtsRouter(
            delegate = delegate,
            backends = listOf(backend),
            selectedSource = { TtsRouter.OFFLINE },
            selectedGender = { TtsGender.FEMALE },
            scope = scope,
        )
        assertTrue(router.speakPreview("Offline preview sentence."))
        assertEquals(listOf("Offline preview sentence."), delegate.speakTexts.toList())
        assertTrue(backend.bindGenders.isEmpty())
    }

    @Test
    fun `a blank preview is refused without touching any backend`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        val router = router(delegate, backend)
        assertFalse(router.speakPreview("   "))
        assertTrue(backend.bindGenders.isEmpty())
        assertTrue(delegate.speakTexts.isEmpty())
    }

    @Test
    fun `stop cancels a streamed preview still synthesizing`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { _, _ -> awaitCancellation() }
        val router = router(delegate, backend)
        assertTrue(router.speakPreview("A preview that never produces audio."))
        awaitTrue { backend.streamRequests.isNotEmpty() }
        router.stop()
        awaitIdle(scopes.last())
        assertTrue(delegate.streamCalls.isEmpty())
        assertTrue(delegate.speakTexts.isEmpty())
        assertTrue("stop never reports", failures.isEmpty())
    }

    @Test
    fun `a second preview cancels the first`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            if (request.text.startsWith("First")) awaitCancellation()
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(8f), 24_000))
        }
        val router = router(delegate, backend)
        assertTrue(router.speakPreview("First preview hangs forever."))
        awaitTrue { backend.streamRequests.isNotEmpty() }
        assertTrue(router.speakPreview("Second preview plays instead."))
        awaitTrue { delegate.streamCalls.isNotEmpty() }
        assertEquals(listOf(8f), delegate.streamCalls.single().first)
        awaitIdle(scopes.last())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `a google setup failure is not retried reaches local and reports once`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { _, _ ->
            throw GoogleSetupException(GoogleSetupReason.BILLING_DISABLED, 403)
        }
        val router = router(delegate, backend)
        val text = "Preview blocked by the project setup problem."
        assertTrue(router.speakPreview(text))
        awaitTrue { delegate.speakTexts.isNotEmpty() }
        awaitTrue { failures.isNotEmpty() }
        assertEquals(1, backend.streamCalls)
        assertEquals(listOf(text), delegate.speakTexts.toList())
        assertEquals(1, failures.size)
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
        assertEquals(OnlineTtsFailureKind.GOOGLE_BILLING_DISABLED, failures.single().kind())
    }

    @Test
    fun `an unheard preview failure falls back to delegate speak after one retry`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend(capabilities = null)
        backend.synthesizeBehavior = { throw IOException("preview provider down") }
        val router = router(delegate, backend)
        val text = "Preview that only the local voice can say."
        assertTrue(router.speakPreview(text))
        awaitTrue { failures.isNotEmpty() }
        assertEquals(2, backend.synthesizeCalls)
        assertEquals(listOf(text), delegate.speakTexts.toList())
        assertEquals(OnlineTtsFailureOutcome.LOCAL, failures.single().outcome)
    }

    @Test
    fun `the preview first chunk deadline retries once with a fresh deadline`() {
        val delegate = RecordingTtsEngine()
        val backend = FakeOnlineTtsBackend()
        backend.streamBehavior = { request, sink ->
            if (backend.streamRequests.size == 1) awaitCancellation()
            sink.onChunk(SpeechChunk(request.messageId, 0, floatArrayOf(7f), 24_000))
        }
        val router = router(delegate, backend, synthTimeoutMs = 600)
        assertTrue(router.speakPreview("Preview arriving on the second attempt."))
        awaitTrue { delegate.streamCalls.isNotEmpty() }
        assertEquals(2, backend.streamCalls)
        assertEquals(listOf(7f), delegate.streamCalls.single().first)
        assertTrue(failures.isEmpty())
        assertTrue(delegate.speakTexts.isEmpty())
    }
}
