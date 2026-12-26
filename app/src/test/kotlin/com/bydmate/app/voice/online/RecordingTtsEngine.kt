package com.bydmate.app.voice.online

import com.bydmate.app.voice.RecordingPlayback
import com.bydmate.app.voice.StreamProgress
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceRecording
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Collections
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Recording offline delegate for the router suites. The stream pump drains the chunk queue
 *  like the real engine (empty array ends it), reports cumulative written frames through
 *  [StreamProgress] when [reportProgress] is set, and can park on [streamGate] after its
 *  first chunk so a test can act while playback is still unfinished. Like the real engine
 *  (SherpaTtsEngine STREAM_POLL_MS), the pump polls in short slices: [PcmChunkQueue] signals
 *  its end through a flag the queue view only checks between polls, so one long poll would
 *  park a zero-audio attempt for the whole idle timeout even though the producer already
 *  finished or failed. The idle timeout still ends a pump whose producer stays silent. */
@Suppress("TooManyFunctions") // one recording stub per TtsEngine member the router drives
class RecordingTtsEngine : TtsEngine {
    @Volatile var ready = true
    @Volatile var speakResult = true
    @Volatile var playPcmResult = true

    /** Null = played iff at least one frame was taken; set to force a refusal/stall verdict. */
    @Volatile var streamResult: Boolean? = null

    /** Verdict override for the two-argument stream entry point (the router's inter-message
     *  pause path); null defers to the normal pump result. */
    @Volatile var twoArgStreamResult: Boolean? = null

    /** When false, the pump takes chunks without reporting frames (a stalled pump). */
    @Volatile var reportProgress = true

    /** When true, the offline queue reports start/end/drained on finish, like the real engine. */
    @Volatile var queueFiresEventsOnFinish = false

    /** When true, [startQueue] returns null (no local voice available for a fallback). */
    @Volatile var queueUnavailable = false

    /** Parks the first chunk of the next stream call until released (bounded await). */
    @Volatile var streamGate: CountDownLatch? = null

    /** When true, the gated pump also wakes as soon as the chunk queue reports its end
     *  marker (watcher-cancelled remainder), so a test needs no sleep to synchronize the
     *  router's abort with the gate release. */
    @Volatile var gateWaitsForQueueEnd = false

    private val gateParked = AtomicBoolean(false)

    val streamChunkTaken = CountDownLatch(1)
    val speakTexts: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val playPcmCalls: MutableList<Pair<FloatArray, Int>> = Collections.synchronizedList(mutableListOf())
    val streamCalls: MutableList<Pair<List<Float>, Int>> = Collections.synchronizedList(mutableListOf())
    val createdQueues: MutableList<RecordingSpeechQueue> = Collections.synchronizedList(mutableListOf())
    val stopCalls = AtomicInteger(0)
    val warmUpCalls = AtomicInteger(0)
    val reloadCalls = AtomicInteger(0)
    val releaseWhenIdleCalls = AtomicInteger(0)
    val drainedCalls = AtomicInteger(0)

    override val speaking: StateFlow<Boolean> = MutableStateFlow(false)

    override fun isReady(): Boolean = ready

    override fun speak(text: String): Boolean {
        speakTexts += text
        return speakResult
    }

    override fun stop() {
        stopCalls.incrementAndGet()
    }

    override fun reload() {
        reloadCalls.incrementAndGet()
    }

    override fun warmUp() {
        warmUpCalls.incrementAndGet()
    }

    override fun releaseModelWhenIdle() {
        releaseWhenIdleCalls.incrementAndGet()
    }

    override fun awaitPlaybackDrained() {
        drainedCalls.incrementAndGet()
    }

    override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
        playPcmCalls += samples to sampleRate
        playLog += "speech"
        return playPcmResult
    }

    /** What reached the speaker, in order: `speech` per unary PCM, `recording` per recording. */
    val playLog: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val recordings: MutableList<VoiceRecording> = Collections.synchronizedList(mutableListOf())
    @Volatile var recordingResult = RecordingPlayback.PLAYED

    override fun playRecording(recording: VoiceRecording, onAudioStarted: (() -> Unit)?): RecordingPlayback {
        recordings += recording
        playLog += "recording"
        if (recordingResult == RecordingPlayback.PLAYED) onAudioStarted?.invoke()
        return recordingResult
    }

    override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean {
        val played = playPcmStream(chunks, sampleRate, null)
        return twoArgStreamResult ?: played
    }

    override fun playPcmStream(
        chunks: BlockingQueue<FloatArray>,
        sampleRate: Int,
        progress: StreamProgress?,
    ): Boolean {
        val got = mutableListOf<Float>()
        while (true) {
            val chunk = nextPlayChunk(chunks) ?: break
            got += chunk.toList()
            streamChunkTaken.countDown()
            if (reportProgress) progress?.onFramesWritten(got.size.toLong())
            val gate = streamGate
            if (gate != null && gateParked.compareAndSet(false, true)) awaitGate(gate, chunks)
        }
        if (got.isNotEmpty()) streamCalls += got.toList() to sampleRate
        progress?.onPlaybackSettled(got.size.toLong())
        return streamResult ?: got.isNotEmpty()
    }

    /** Next playable chunk, or null when the pump must end: the producer stayed silent for
     *  the idle timeout (see [pollNextChunk]) or the taken chunk is the empty end marker. */
    private fun nextPlayChunk(chunks: BlockingQueue<FloatArray>): FloatArray? {
        val chunk = pollNextChunk(chunks) ?: return null
        return chunk.takeIf { it.isNotEmpty() }
    }

    /** Next chunk, or null once the producer stayed silent for the idle timeout. Polls in
     *  [STREAM_POLL_SLICE_MS] slices so a flag-ended queue (see [PcmChunkQueue]) is noticed
     *  promptly instead of only when one long poll expires. */
    private fun pollNextChunk(chunks: BlockingQueue<FloatArray>): FloatArray? {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STREAM_IDLE_TIMEOUT_MS)
        while (true) {
            val chunk = chunks.poll(STREAM_POLL_SLICE_MS, TimeUnit.MILLISECONDS)
            if (chunk != null) return chunk
            if (System.nanoTime() >= deadlineNs) return null
        }
    }

    private fun awaitGate(gate: CountDownLatch, chunks: BlockingQueue<FloatArray>) {
        if (!gateWaitsForQueueEnd) {
            gate.await(10, TimeUnit.SECONDS)
            return
        }
        val deadline = System.currentTimeMillis() + 10_000L
        while (gate.count > 0 && System.currentTimeMillis() < deadline) {
            val peeked = chunks.peek()
            if (peeked != null && peeked.isEmpty()) return
            gate.await(5, TimeUnit.MILLISECONDS)
        }
    }

    override fun startQueue(): TtsEngine.SpeechQueue? {
        if (queueUnavailable) return null
        return RecordingSpeechQueue(owner = this).also { createdQueues += it }
    }

    private companion object {
        /** Mirrors SherpaTtsEngine STREAM_POLL_MS: the slice between queue-end checks. */
        const val STREAM_POLL_SLICE_MS = 40L

        /** Silence this long ends the pump, as the former single 5-second poll did. */
        const val STREAM_IDLE_TIMEOUT_MS = 5_000L
    }
}

/** Recording offline [TtsEngine.SpeechQueue]: keeps every enqueued text with its message
 *  boundaries, and (when the owner asks) reports start/end/drained per message on finish. */
@Suppress("TooManyFunctions") // one recording stub per SpeechQueue member
class RecordingSpeechQueue(private val owner: RecordingTtsEngine) : TtsEngine.SpeechQueue {
    companion object {
        /** Stands for a queued recording in [enqueued]. */
        const val RECORDING = "<recording>"
    }

    val enqueued: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val boundaries = AtomicInteger(0)
    @Volatile var finished = false
    @Volatile private var speechStartListener: (() -> Unit)? = null
    @Volatile private var messageListener: TtsEngine.SpeechQueue.MessageListener? = null
    private val segments: MutableList<MutableList<String>> = mutableListOf(mutableListOf())

    override fun enqueue(text: String): Boolean {
        enqueued += text
        synchronized(segments) { segments.last() += text }
        return true
    }

    override fun enqueueRecording(recording: VoiceRecording): Boolean {
        synchronized(segments) { segments.last() += RECORDING }
        enqueued += RECORDING
        owner.recordings += recording
        return true
    }

    override fun endMessage() {
        boundaries.incrementAndGet()
        synchronized(segments) { segments.add(mutableListOf()) }
    }

    override fun finish() {
        finished = true
        if (!owner.queueFiresEventsOnFinish) return
        val snapshot = synchronized(segments) { segments.map { it.toList() } }
        var speechStarted = false
        snapshot.forEachIndexed { id, segment ->
            if (segment.isNotEmpty()) {
                fireSegment(id, announceSpeechStart = !speechStarted)
                speechStarted = true
            }
        }
        messageListener?.onDrained()
    }

    private fun fireSegment(id: Int, announceSpeechStart: Boolean) {
        messageListener?.onMessageAudioStart(id)
        if (announceSpeechStart) speechStartListener?.invoke()
        messageListener?.onMessageAudioEnd(id)
    }

    override suspend fun awaitPlayed() = Unit

    override fun setSpeechStartListener(listener: (() -> Unit)?) {
        speechStartListener = listener
    }

    override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
        messageListener = listener
    }
}
