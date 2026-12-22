package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.fail
import java.util.Collections

/** Shared fake online backend for the router suites: [bind] snapshots identity/capabilities once
 *  (so a settings flip after bind cannot leak into the in-flight speech), records every bind,
 *  synthesis text and stream request, and delegates synthesis to a configurable behavior
 *  (null behavior = one successful chunk/pcm at the bound rate). */
@Suppress("TooManyFunctions") // fake backend descriptor plus bound-speech factory and counters
class FakeOnlineTtsBackend(
    override val id: String = "gemini",
    var configuredValue: Boolean = true,
    var identity: String? = "fake|$id|voice|24000",
    var capabilities: StreamCapabilities? = StreamCapabilities(24_000),
) : OnlineTtsBackend {
    /** Captured at bind: a bound speech may carry a custom first-chunk deadline. */
    @Volatile var firstChunkDeadlineMsOverride: Long? = null
    @Volatile var bindFailure: Throwable? = null
    @Volatile var synthesizeBehavior: (suspend (String) -> TtsPcm)? = null
    @Volatile var streamBehavior: (suspend (SpeechRequest, SpeechChunkSink) -> Unit)? = null
    @Volatile var prewarmCalls = 0
    val bindGenders: MutableList<TtsGender> = Collections.synchronizedList(mutableListOf())
    val synthTexts: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val streamRequests: MutableList<SpeechRequest> = Collections.synchronizedList(mutableListOf())

    /** Every unary synthesis text, including retries and precache passes. */
    val synthesizeCalls: Int get() = synthTexts.size

    /** Every streamed whole-message request, including retries and prefetches. */
    val streamCalls: Int get() = streamRequests.size

    override suspend fun configured(): Boolean = configuredValue

    override suspend fun prewarm() {
        prewarmCalls++
    }

    override suspend fun bind(gender: TtsGender): BoundSpeech {
        bindGenders += gender
        bindFailure?.let { throw it }
        return FakeBoundSpeech(
            backend = this,
            gender = gender,
            identity = identity,
            capabilities = capabilities,
            deadlineMsOverride = firstChunkDeadlineMsOverride,
        )
    }
}

/** Bound view of a [FakeOnlineTtsBackend]: identity/capabilities are the snapshot taken by
 *  [FakeOnlineTtsBackend.bind]; synthesis routes back to the owning fake's behavior. */
class FakeBoundSpeech(
    private val backend: FakeOnlineTtsBackend,
    val gender: TtsGender,
    override val identity: String?,
    override val capabilities: StreamCapabilities?,
    deadlineMsOverride: Long? = null,
) : BoundSpeech {
    override val backendId: String get() = backend.id

    override val firstChunkDeadlineMs: Long = deadlineMsOverride ?: if (capabilities == null ||
        capabilities.wholeMessagePerChunk
    ) {
        TtsTimeouts.UNARY_MS
    } else {
        TtsTimeouts.FIRST_CHUNK_MS
    }

    override suspend fun synthesize(text: String): TtsPcm {
        backend.synthTexts += text
        backend.synthesizeBehavior?.let { return it(text) }
        return TtsPcm(floatArrayOf(0.1f, 0.2f), capabilities?.sampleRate ?: 24_000)
    }

    override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
        backend.streamRequests += request
        backend.streamBehavior?.let { it(request, sink); return }
        sink.onChunk(
            SpeechChunk(request.messageId, 0, floatArrayOf(0.1f, 0.2f), capabilities?.sampleRate ?: 24_000),
        )
    }
}

/** Router scope on a real IO dispatcher: router playback pumps block on the chunk queue, so
 *  virtual-time single-thread dispatchers cannot drive the streaming tests. */
internal fun ioTestScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Polls [condition] on a real clock until it holds; fails loudly at [deadlineMs] so a missed
 *  condition surfaces here instead of as a misleading later assertion. */
internal fun awaitTrue(deadlineMs: Long = 10_000, pollMs: Long = 10L, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + deadlineMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(pollMs)
    }
    fail("condition not met within ${deadlineMs}ms")
}

/** Joins every child of [scope] (bounded), so negative assertions after it cannot miss late work. */
internal fun awaitIdle(scope: CoroutineScope, timeoutMs: Long = 10_000) {
    runBlocking {
        withTimeout(timeoutMs) { scope.coroutineContext.job.children.toList().forEach { it.join() } }
    }
}
