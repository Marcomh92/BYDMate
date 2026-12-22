package com.bydmate.app.voice.online

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A chunk of mono PCM float samples produced by a backend for one whole-message speech
 * ([messageId]).
 *
 * [chunkIndex] is zero-based and strictly increasing per [messageId] in arrival order.
 * [samples] has [sampleRate] Hz and is compared by content in [equals]/[hashCode]. Every chunk
 * of one stream carries the same [sampleRate]; the first chunk's rate is the playback rate for
 * the message.
 */
data class SpeechChunk(
    val messageId: Int,
    val chunkIndex: Int,
    val samples: FloatArray,
    val sampleRate: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SpeechChunk) return false
        return messageId == other.messageId &&
            chunkIndex == other.chunkIndex &&
            sampleRate == other.sampleRate &&
            samples.contentEquals(other.samples)
    }

    override fun hashCode(): Int {
        var result = messageId
        result = 31 * result + chunkIndex
        result = 31 * result + samples.contentHashCode()
        result = 31 * result + sampleRate
        return result
    }
}

/** Receives streamed chunks in arrival order; suspending so the producer can apply backpressure. */
fun interface SpeechChunkSink {
    suspend fun onChunk(chunk: SpeechChunk)
}

/**
 * One whole-message synthesis request: the full sanitized reply text is sent in ONE online TTS
 * request. There is no clause splitting, no cross-request prosody context and no word alignment.
 *
 * [messageId] is the zero-based id of the output message this speech belongs to (the router's
 * speech-queue message id, which grows after each `SpeechQueue.endMessage()` boundary). It is
 * echoed in every [SpeechChunk.messageId] the backend emits for this request.
 *
 * Transport, connection, voice, model, language and gender are captured by the bound speech
 * ([BoundSpeech]) that executes the request, so the request itself carries only the text and
 * the message id.
 */
data class SpeechRequest(
    val text: String,
    val messageId: Int,
)

/** What a bound speech's transport can deliver for the current settings. */
data class StreamCapabilities(
    val sampleRate: Int,
    /** True when each chunk is a whole message from one request/response call, not an audio
     *  stream: the router then allows [TtsTimeouts.UNARY_MS] for the first chunk instead of
     *  [TtsTimeouts.FIRST_CHUNK_MS]. */
    val wholeMessagePerChunk: Boolean = false,
)

/**
 * Bounded, cancellation-aware hand-off between one streaming synthesis job and the playback
 * pump ([com.bydmate.app.voice.TtsEngine.playPcmStream]).
 *
 * The producer (the synthesis session job) pushes chunks through [produce] or [offer]. [offer]
 * suspends, never blocks a thread, while the buffer holds [MAX_BUFFERED_CHUNKS] chunks, and
 * returns false once the queue ended. The playback pump reads [chunks]; an empty array is the
 * end-of-stream sentinel ([END_OF_STREAM]).
 *
 * Whichever way the session ends, the pump must observe the end marker:
 *  - [finish] on success or error: buffered chunks still play, then the stream ends.
 *  - [cancel] on cancellation: buffered chunks are dropped and the stream ends at once, so the
 *    pump exits without waiting for the producer.
 *  - [produce] wraps a synthesis call and ends the queue on every completion path (finish on
 *    return or error, cancel on cancellation).
 *
 * The queue has no view of the consumer: when the playback pump returns early (false, stall,
 * short write) while the producer is blocked in [offer] or in a backend read, only cancelling
 * the session job (and the queue) unblocks it. The router owns that cleanup -- see the session
 * flow in [OnlineTtsBackend].
 */
class PcmChunkQueue(capacity: Int = MAX_BUFFERED_CHUNKS) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val buffer = LinkedBlockingQueue<FloatArray>(capacity)
    @Volatile private var ended = false

    /**
     * Read side for [com.bydmate.app.voice.TtsEngine.playPcmStream]; read-only (every mutator
     * throws [UnsupportedOperationException]). Once the queue ended and the buffer drained it
     * reports [END_OF_STREAM] exactly once; afterwards it is an empty ended queue ([isEmpty]
     * true, `poll()` null).
     */
    val chunks: BlockingQueue<FloatArray> = EndOfStreamQueue(buffer) { ended }

    /** True once [finish] or [cancel] ended the stream; no further chunk is accepted. */
    val isEnded: Boolean get() = ended

    /**
     * Offers one chunk's [samples] to the pump: suspends (cancellation-aware, never a blocking
     * thread wait) while the buffer is full and returns false when the queue already ended.
     * An empty array is ignored and never enqueued: it is the end-of-stream sentinel, not audio.
     */
    suspend fun offer(samples: FloatArray): Boolean {
        if (samples.isEmpty()) return true
        while (!ended) {
            if (buffer.offer(samples)) {
                if (!ended) return true
                // A finish/cancel raced this offer: drop the chunk again so nothing plays behind
                // the end marker.
                buffer.remove(samples)
                return false
            }
            delay(RETRY_DELAY_MS)
        }
        return false
    }

    /**
     * Runs one streaming synthesis [block] whose sink feeds this queue, and always ends the
     * queue: [finish] when [block] returns or throws, [cancel] (dropping buffered chunks) when
     * the calling coroutine is cancelled. When the queue was already cancelled from outside,
     * the sink throws [CancellationException] so the backend stops producing promptly.
     *
     * [onChunk] sees every [SpeechChunk] before its samples enter the queue, so the router can
     * record the first chunk's arrival time, [SpeechChunk.sampleRate] and
     * [SpeechChunk.messageId] (the queue carries samples only). It runs on the producer
     * coroutine and must not block.
     *
     * A backend error [finish]es the queue, so chunks already buffered still play out. To abort
     * the remainder immediately (a failure after audio was heard), the router calls [cancel]
     * and cancels the session job. Do not call [finish] from outside while [block] runs;
     * [cancel] is always safe.
     */
    suspend fun produce(
        onChunk: suspend (SpeechChunk) -> Unit = {},
        block: suspend (SpeechChunkSink) -> Unit,
    ) {
        val sink = SpeechChunkSink { chunk ->
            onChunk(chunk)
            if (!offer(chunk.samples)) throw CancellationException("PCM queue ended")
        }
        runEndingQueue(sink, block)
    }

    /** Runs [block] against [sink] and always ends the queue: [finish] on return or throw,
     *  [cancel] when the calling coroutine is cancelled. */
    @Suppress("TooGenericExceptionCaught") // the queue must end on every outcome, whatever the backend throws
    private suspend fun runEndingQueue(
        sink: SpeechChunkSink,
        block: suspend (SpeechChunkSink) -> Unit,
    ) {
        try {
            block(sink)
            finish()
        } catch (e: CancellationException) {
            cancel()
            throw e
        } catch (e: Throwable) {
            finish()
            throw e
        }
    }

    /** Ends the stream after the chunks already buffered played out. Idempotent. */
    fun finish() {
        ended = true
    }

    /** Drops buffered chunks and ends the stream at once, so the pump exits on its next poll
     *  without waiting for the producer. Idempotent. */
    fun cancel() {
        ended = true
        buffer.clear()
    }

    companion object {
        /** Most chunks buffered between the synthesis job and the playback pump. */
        const val MAX_BUFFERED_CHUNKS = 64

        /** Engine end-of-stream sentinel: an empty chunk ends the playback pump. */
        val END_OF_STREAM: FloatArray = FloatArray(0)

        private const val RETRY_DELAY_MS = 5L
    }
}

/**
 * Read-only [BlockingQueue] view over [backing]: reads delegate, every mutator throws
 * [UnsupportedOperationException]. Producers push chunks through [PcmChunkQueue.offer] /
 * [PcmChunkQueue.produce], never through the view handed to the playback pump.
 */
@Suppress("TooManyFunctions") // one override per BlockingQueue mutator; the count is the interface's
private open class ReadOnlyBlockingQueue<T>(
    protected val backing: LinkedBlockingQueue<T>,
) : BlockingQueue<T> by backing {
    override fun add(element: T): Boolean = readOnly()

    override fun addAll(elements: Collection<T>): Boolean = readOnly()

    override fun offer(e: T): Boolean = readOnly()

    override fun offer(e: T, timeout: Long, unit: TimeUnit): Boolean = readOnly()

    override fun put(e: T): Unit = readOnly()

    override fun remove(): T = readOnly()

    override fun remove(element: T): Boolean = readOnly()

    override fun clear(): Unit = readOnly()

    override fun removeAll(elements: Collection<T>): Boolean = readOnly()

    override fun retainAll(elements: Collection<T>): Boolean = readOnly()

    override fun drainTo(c: MutableCollection<in T>): Int = readOnly()

    override fun drainTo(c: MutableCollection<in T>, maxElements: Int): Int = readOnly()

    private fun readOnly(): Nothing = throw UnsupportedOperationException(READ_ONLY)

    private companion object {
        const val READ_ONLY = "read side only; push chunks through PcmChunkQueue.offer"
    }
}

/**
 * End-aware read side of [PcmChunkQueue] handed to the engine's playback pump. Once the queue
 * ended and the buffer drained it reports [PcmChunkQueue.END_OF_STREAM] exactly once through
 * [poll]/[take]/[peek]; afterwards it is an empty ended queue ([isEmpty] true, [size] 0,
 * [poll]/[peek] null), and [take] keeps returning the end marker instead of blocking forever.
 */
private class EndOfStreamQueue(
    backing: LinkedBlockingQueue<FloatArray>,
    private val isEnded: () -> Boolean,
) : ReadOnlyBlockingQueue<FloatArray>(backing) {
    @Volatile private var endDelivered = false

    override fun poll(timeout: Long, unit: TimeUnit): FloatArray? {
        backing.poll()?.let { return it }
        if (isEnded()) return deliverEnd()
        return backing.poll(timeout, unit) ?: if (isEnded()) deliverEnd() else null
    }

    override fun poll(): FloatArray? = backing.poll() ?: if (isEnded()) deliverEnd() else null

    override fun take(): FloatArray {
        backing.poll()?.let { return it }
        if (isEnded()) return deliverEnd() ?: PcmChunkQueue.END_OF_STREAM
        while (true) {
            backing.poll(TAKE_SLICE_MS, TimeUnit.MILLISECONDS)?.let { return it }
            if (isEnded() && backing.isEmpty()) {
                return deliverEnd() ?: PcmChunkQueue.END_OF_STREAM
            }
        }
    }

    override fun peek(): FloatArray? =
        backing.peek() ?: if (isEnded() && !endDelivered) PcmChunkQueue.END_OF_STREAM else null

    override fun isEmpty(): Boolean = backing.isEmpty() && (!isEnded() || endDelivered)

    override val size: Int get() = backing.size + if (isEnded() && !endDelivered) 1 else 0

    override fun remainingCapacity(): Int = if (isEnded()) 0 else backing.remainingCapacity()

    /** Returns the end marker once; null once it was already delivered. */
    private fun deliverEnd(): FloatArray? {
        if (endDelivered) return null
        endDelivered = true
        return PcmChunkQueue.END_OF_STREAM
    }

    private companion object {
        const val TAKE_SLICE_MS = 50L
    }
}
