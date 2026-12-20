package com.bydmate.app.voice.online

import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.voice.SpeechMessageEvents
import com.bydmate.app.voice.StreamProgress
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Wraps an offline [TtsEngine] (the Sherpa/Piper voice) and, when an online source is selected,
 *  speaks through a cloud [OnlineTtsBackend]. Online playback streams clauses live; a failed
 *  clause is retried/reconnected on the same provider (bounded per clause and per reply) and only
 *  then is the exact remainder spoken by the offline engine (silent only when it is unavailable,
 *  e.g. its model is not downloaded; the text stays visible in the orb dialog). [onOnlineFailure]
 *  hears about the failure once per reply. The offline engine is always the delegate for
 *  stop/speaking/audible/reload, so barge-in and the mic-mute machinery stay exactly as they are
 *  today regardless of which source spoke. */
class TtsRouter @Suppress("LongParameterList") constructor( // DI-provided lambdas plus test seams
    private val delegate: TtsEngine,
    private val backends: List<OnlineTtsBackend> = emptyList(),
    private val selectedSource: () -> String = { OFFLINE },
    private val selectedGender: () -> TtsGender = { TtsGender.MALE },
    /** Short phrases worth synthesizing ahead of use (the persona's confirmation pools). */
    private val precachePhrases: () -> List<String> = { emptyList() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val synthTimeoutMs: Long = TtsTimeouts.UNARY_MS,
    /** App-private directory for the persisted phrase cache; null keeps phrases in memory only. */
    phraseDir: File? = null,
    /** Called once per reply the online voice failed (never for the background precache). */
    private val onOnlineFailure: (OnlineTtsFailure) -> Unit = {},
    /** Per-reply TTFA ring; null keeps measurement in the log only (direct test constructors). */
    private val latencyStats: TtsLatencyStats? = null,
) : TtsEngine {

    override val speaking: StateFlow<Boolean> = delegate.speaking

    // Every online job still in flight (single speak() calls and agent reply queues), so stop()
    // -- called on barge-in -- can never let a sentence still awaiting synthesis play out after
    // the caller already considers speech stopped. Several speak() calls can overlap (an
    // automation's consecutive "speak" actions), so one slot is not enough. Guarded by [inFlightLock];
    // cancel handles run outside the lock (a job's completion handler removes itself under it).
    private class InFlight(val isQueue: Boolean, val cancel: () -> Unit)
    // Cancel handle of a preview's clause queue, set once the preview job created the queue.
    private class PreviewQueueHolder { @Volatile var queue: OnlineSpeechQueue? = null }
    private val inFlightLock = Any()
    private val inFlight = mutableListOf<InFlight>()

    /** Removes the matching in-flight entries and registers [add] in ONE critical section (so two
     *  racing calls behave as if sequential: the later one always cancels the earlier), then runs
     *  the removed entries' cancel handles outside the lock. */
    private fun replaceInFlight(add: InFlight?, which: (InFlight) -> Boolean) {
        val dropped = synchronized(inFlightLock) {
            inFlight.filter(which).also { inFlight.removeAll(it); if (add != null) inFlight += add }
        }
        dropped.forEach { it.cancel() }
    }

    // Short phrases (persona confirmations) replay from memory instead of paying a network
    // round-trip every time. The key carries source + gender + voice identity + text, so a switch
    // of voice or source never replays the old voice; LRU-bounded so stray short replies cannot
    // grow it. Disk is the second level: a phrase survives restarts and is synthesized once per voice.
    private val phraseDisk = phraseDir?.let(::PhraseDiskCache)
    private val phraseCache = object : LinkedHashMap<String, TtsPcm>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TtsPcm>) =
            size > PHRASE_CACHE_ENTRIES
    }

    /** Online source is ready when its backend is configured. The local model only backs up a
     *  failed online reply, so its presence does not decide readiness; source "offline" still
     *  follows the delegate. */
    override fun isReady(): Boolean {
        val backend = onlineBackend() ?: return delegate.isReady()
        return runCatching { runBlocking { backend.configured() } }.getOrDefault(false)
    }

    override fun speak(text: String): Boolean = speak(text, null)

    override fun speak(text: String, onAudioStarted: (() -> Unit)?): Boolean {
        if (text.isBlank()) return false
        val backend = onlineBackend()
        Log.i(TAG, "route: source=${backend?.id ?: OFFLINE}")
        if (backend == null) return delegate.speak(text, onAudioStarted)
        launchSingleSpeech { speakOnline(backend, text, onAudioStarted) }
        return true
    }

    /** Previews go through the clause-streamed pipeline (prefetch, first-chunk retry, local
     *  fallback) when the online backend can stream, so the first clause plays while the rest
     *  renders; other backends keep the unary [speak] path. A preview supersedes every earlier
     *  preview, single [speak] and reply queue synchronously, and [stop] cancels it the same way. */
    override fun speakPreview(text: String): Boolean {
        if (text.isBlank()) return false
        val backend = onlineBackend()
        Log.i(TAG, "route: preview source=${backend?.id ?: OFFLINE}")
        if (backend == null) return delegate.speak(text)
        val holder = PreviewQueueHolder()
        launchSingleSpeech(supersedes = { true }, onCancel = { holder.queue?.cancel() }) {
            if (runCatching { backend.streamCapabilities() }.getOrNull() != null) {
                speakStreamed(backend, text, holder)
            } else {
                speakOnline(backend, text, null)
            }
        }
        return true
    }

    private suspend fun speakStreamed(backend: OnlineTtsBackend, text: String, holder: PreviewQueueHolder) {
        val queue = OnlineSpeechQueue(backend, isPreview = true)
        holder.queue = queue
        try {
            // A cancel that ran before the queue was published could not reach it.
            currentCoroutineContext().ensureActive()
            queue.enqueue(text)
            queue.finish()
            queue.awaitPlayed()
        } catch (e: CancellationException) {
            queue.cancel()
            throw e
        }
    }

    // A new reply supersedes an agent reply queue still awaiting synthesis: its sentences must
    // not play after (or between) the new audio. [supersedes] also decides which other entries
    // go: by default a previous single speak() is left alone, so an automation's consecutive
    // "speak" actions all still play. [onCancel] runs before the job is cancelled.
    // Lazy: registered before it can run, so a stop() racing this call cancels it too.
    private fun launchSingleSpeech(
        supersedes: (InFlight) -> Boolean = { it.isQueue },
        onCancel: () -> Unit = {},
        block: suspend () -> Unit,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        val entry = InFlight(isQueue = false) {
            onCancel()
            job.cancel()
        }
        replaceInFlight(entry, supersedes)
        job.invokeOnCompletion { synchronized(inFlightLock) { inFlight.remove(entry) } }
        job.start()
    }

    /** Preview of a LOCAL voice row must bypass the online source and always speak through
     *  the offline delegate, regardless of which source is currently selected. */
    override fun speakOffline(text: String): Boolean = delegate.speak(text)

    private suspend fun speakOnline(
        backend: OnlineTtsBackend,
        text: String,
        onAudioStarted: (() -> Unit)?,
    ) {
        val result = synthesizeOnline(backend, text)
        // A cache hit never suspends, so a stop() that already cancelled this job must be
        // observed here or the interrupted phrase would still play.
        currentCoroutineContext().ensureActive()
        val pcm = result.getOrElse { cause ->
            reportOnlineFailure(
                backend,
                cause,
                spokenOffline = delegate.isReady() && delegate.speak(text, onAudioStarted),
            )
            return
        }
        val played = delegate.playPcm(pcm.samples, pcm.sampleRate, onAudioStarted)
        Log.i(TAG, "online pcm: samples=${pcm.samples.size} rate=${pcm.sampleRate} played=$played")
        if (!played) Log.w(TAG, "online playback failed; reply stays silent")
    }

    // One line per failed reply, at WARN so a user's log recording keeps the reason. The callback
    // runs on a speech coroutine whose scope has no exception handler: it must never escape.
    private fun reportOnlineFailure(backend: OnlineTtsBackend, cause: Throwable?, spokenOffline: Boolean) {
        Log.w(TAG, "online voice failed: backend=${backend.id} spoken_offline=$spokenOffline cause=$cause")
        runCatching { onOnlineFailure(OnlineTtsFailure(backend.id, cause, spokenOffline)) }
            .onFailure { Log.w(TAG, "online failure callback failed", it) }
    }

    override fun stop() {
        replaceInFlight(add = null) { true }
        delegate.stop()
    }

    override fun reload() = delegate.reload()

    /** Loads the offline model ahead of time always: the online voice may drop mid-reply and the
     *  local engine must be warm then, not start loading while the driver waits. When an online
     *  source is selected its short phrases are also precached in the background. */
    override fun warmUp() {
        delegate.warmUp()
        val backend = onlineBackend() ?: return
        scope.launch { precache(backend) }
    }

    // One request at a time, in the background: a burst would compete with the driver's first
    // turn and risk the provider's rate limit. The first failure (no network yet at ignition,
    // 429, auth, a "success" without audio) stops the pass; the remaining phrases get cached on
    // first use.
    // Phrases already on disk (the usual case after the first start with this voice) cost no
    // network call; only the missing ones are synthesized.
    private suspend fun precache(backend: OnlineTtsBackend) {
        if (!runCatching { backend.configured() }.getOrDefault(false)) return
        val phrases = runCatching { precachePhrases() }.getOrDefault(emptyList())
        val hits = mutableMapOf<String, Int>()
        val done = phrases.indexOfFirst { text ->
            val hit = cachedPcm(phraseKey(backend, selectedGender(), text))
            if (hit != null) hits.merge(hit.tier, 1, Int::plus)
            hit == null && synthesizeOnline(backend, text).getOrNull()?.samples?.isNotEmpty() != true
        }.let { if (it < 0) phrases.size else it }
        val memory = hits[TIER_MEMORY] ?: 0
        val disk = hits[TIER_DISK] ?: 0
        Log.i(
            TAG,
            "phrase precache: backend=${backend.id} phrases=${phrases.size} done=$done memory=$memory disk=$disk " +
                "synthesized=${done - memory - disk} stopped=${done < phrases.size} " +
                "cached=${synchronized(phraseCache) { phraseCache.size }}",
        )
    }

    override fun prewarmNetwork() {
        val backend = onlineBackend() ?: return
        scope.launch { runCatching { backend.prewarm() } }
    }

    override fun prewarmNetwork(sourceId: String) {
        val backend = backends.find { it.id == sourceId } ?: return
        scope.launch { runCatching { backend.prewarm() } }
    }

    override fun audible(): Boolean = delegate.audible()

    override fun awaitPlaybackDrained() = delegate.awaitPlaybackDrained()

    override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean = delegate.playPcm(samples, sampleRate)

    override fun playPcm(samples: FloatArray, sampleRate: Int, onAudioStarted: (() -> Unit)?): Boolean =
        delegate.playPcm(samples, sampleRate, onAudioStarted)

    override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean =
        delegate.playPcmStream(chunks, sampleRate)

    override fun playPcmStream(
        chunks: BlockingQueue<FloatArray>,
        sampleRate: Int,
        progress: StreamProgress?,
    ): Boolean = delegate.playPcmStream(chunks, sampleRate, progress)

    /** For an online source, synthesis runs one sentence AHEAD of playback (prefetch), so the
     *  network round-trip of sentence N+1 overlaps the playback of sentence N -- this removes
     *  audible inter-sentence pauses. Playback order stays strict. A failed sentence and the rest
     *  of the reply go to the offline voice. */
    override fun startQueue(): TtsEngine.SpeechQueue? {
        val backend = onlineBackend()
        Log.i(TAG, "route: source=${backend?.id ?: OFFLINE}")
        if (backend == null) return delegate.startQueue()
        val queue = OnlineSpeechQueue(backend)
        // A new agent reply drops whatever online speech is still pending.
        replaceInFlight(InFlight(isQueue = true) { queue.cancel() }) { true }
        return queue
    }

    private fun onlineBackend(): OnlineTtsBackend? {
        val source = selectedSource()
        if (source == OFFLINE) return null
        return backends.find { it.id == source }
    }

    // One line per sentence: the network+synthesis leg of the reply latency, per backend.
    private suspend fun synthesizeOnline(
        backend: OnlineTtsBackend,
        text: String,
        onCacheHit: (() -> Unit)? = null,
    ): Result<TtsPcm> {
        val gender = selectedGender()
        val key = phraseKey(backend, gender, text)
        cachedPcm(key)?.let {
            onCacheHit?.invoke()
            Log.i(TAG, "online synth: backend=${backend.id} chars=${text.length} cached=${it.tier}")
            return Result.success(it.pcm)
        }
        val startNs = System.nanoTime()
        val result = synthesizeCatching(backend, text, gender)
        val tookMs = elapsedMs(startNs)
        Log.i(TAG, "online synth: backend=${backend.id} chars=${text.length} ms=$tookMs ok=${result.isSuccess}")
        traceTts(backend, "synth", result.isSuccess, tookMs, tookMs)
        result.onSuccess { cacheIfKeyStable(backend, gender, text, key, it) }
        return result
    }

    /** [persist] is false when the backend cannot describe its voice: such a phrase could replay
     *  a stale voice after a settings change, so it stays in memory only. */
    private class PhraseKey(val value: String, val text: String, val persist: Boolean)

    private class CacheHit(val pcm: TtsPcm, val tier: String)

    private suspend fun phraseKey(backend: OnlineTtsBackend, gender: TtsGender, text: String): PhraseKey {
        val identity = runCatching { backend.voiceIdentity(gender) }.getOrNull()
        return PhraseKey("v$PHRASE_FORMAT|${backend.id}|$gender|${identity ?: "-"}|$text", text, identity != null)
    }

    // The voice identity a key carries can drift while synthesis is in flight (the user switches
    // provider or voice mid-request): caching under the pre-synthesis key would then persist audio
    // of the OLD voice under a key that, from now on, names the NEW voice -- permanently, since the
    // disk file survives restarts. Recomputing the key right after synthesis and requiring both to
    // match closes that window; a mismatch only skips caching, the audio just synthesized still plays.
    private suspend fun cacheIfKeyStable(backend: OnlineTtsBackend, gender: TtsGender, text: String, before: PhraseKey, pcm: TtsPcm) {
        val after = phraseKey(backend, gender, text)
        if (after.value != before.value) {
            Log.w(TAG, "voice identity changed mid-synthesis; not caching '${backend.id}' chars=${text.length}")
            return
        }
        cachePhrase(before, pcm)
    }

    // Memory first; a disk hit (one small file read, on the router's IO scope) is promoted to memory.
    private fun cachedPcm(key: PhraseKey): CacheHit? {
        synchronized(phraseCache) { phraseCache[key.value] }?.let { return CacheHit(it, TIER_MEMORY) }
        if (!key.persist || key.text.length > PHRASE_CACHE_MAX_CHARS) return null
        // runCatching: PhraseDiskCache handles IOException itself; anything else (SecurityException
        // etc.) must not escape into the speech coroutines, whose scope has no exception handler.
        val pcm = phraseDisk?.let { d ->
            runCatching { d.read(key.value) }.onFailure { Log.w(TAG, "phrase disk read failed", it) }.getOrNull()
        } ?: return null
        Log.i(TAG, "phrase cache: disk hit chars=${key.text.length} samples=${pcm.samples.size}")
        synchronized(phraseCache) { phraseCache[key.value] = pcm }
        return CacheHit(pcm, TIER_DISK)
    }

    // Empty audio (a provider "success" without samples) is never cached: it would pin silence.
    // The disk write runs detached, so it never delays the playback of the phrase just synthesized.
    private fun cachePhrase(key: PhraseKey, pcm: TtsPcm) {
        if (key.text.length > PHRASE_CACHE_MAX_CHARS || pcm.samples.isEmpty()) return
        synchronized(phraseCache) { phraseCache[key.value] = pcm }
        val disk = phraseDisk ?: return
        // Detached on a scope without an exception handler: an escaping throwable would crash the app.
        if (key.persist) scope.launch {
            runCatching { disk.write(key.value, pcm) }.onFailure { Log.w(TAG, "phrase disk write failed", it) }
        }
    }

    /** Test seam: entry count of the phrase cache. */
    internal fun phraseCacheSizeForTest(): Int = synchronized(phraseCache) { phraseCache.size }

    /** One clause-time view of the engine: reports the frames actually rendered once the engine
     *  settled this clause's stream. The value is relative to the stream call and drives the
     *  resume offset, so a reconnect repeats at most the clause (or, with word timings, the word)
     *  that was cut. */
    private class SettledProgress(private val onFrameProgress: (Long) -> Unit) : StreamProgress {
        @Volatile
        var settledFrames: Long = 0L
            private set

        // Synthesis progress is tracked by SessionStream.delivered in onStreamChunk; playback
        // frame progress only signals the first audible write of this clause.
        override fun onFramesWritten(frames: Long) = onFrameProgress(frames)

        override fun onPlaybackSettled(frames: Long) {
            settledFrames = frames
        }
    }

    /** A clause request in flight: its chunk queue, terminal outcome, stream progress and the
     *  job that feeds [chunks] (tracked in the queue's job set so cancel/fallback can stop it). */
    private class ClauseSession(
        val clause: SpeechClause,
        val chunks: LinkedBlockingQueue<FloatArray>,
        val sampleRate: Int,
        val outcome: CompletableDeferred<ClauseFailure?>,
        val job: Job,
    ) {
        val framesWritten = AtomicLong()
        @Volatile var wordTimings: List<WordTiming>? = null
        @Volatile var firstChunkAtNs: Long = 0L
        @Volatile var firstChunkFromCache: Boolean = false

        /** Records this clause's first chunk once; later chunks are ignored. */
        fun recordFirstChunk(atNs: Long, fromCache: Boolean) {
            if (firstChunkAtNs != 0L) return
            firstChunkFromCache = fromCache
            firstChunkAtNs = atNs
        }
    }

    /** Mutable state of one streamed clause job, kept out of the coroutine body for readability. */
    private class SessionStream(
        val clause: SpeechClause,
        val chunks: LinkedBlockingQueue<FloatArray>,
        val outcome: CompletableDeferred<ClauseFailure?>,
        val startedNs: Long,
    ) {
        val delivered = AtomicInteger(0)
        val frames = AtomicLong(0)
        val chunkLock = Any()
        var firstChunkSeen = false
        var keyBefore: PhraseKey? = null
        var kept: MutableList<FloatArray>? = null
        var session: ClauseSession? = null
        var firstChunkMs = -1L
    }

    /** Why one clause did not come out online; [heard] = audio of it already committed. */
    private class ClauseFailure(val cause: Throwable?, val heard: Boolean)

    private class ClauseOutcome(val failure: ClauseFailure?, val settledFrames: Long, val sampleRate: Int)

    /** Ordered queue input: text of one output message, or the boundary that ends it. */
    private sealed interface QueueInput {
        data class Text(val value: String) : QueueInput
        data object MessageEnd : QueueInput
    }

    private class PrefetchedClause(val clause: SpeechClause, val session: ClauseSession?)

    /** Trace: a synthesis/stream that failed, or kept the driver waiting for its first audio
     *  longer than [Trace.SLOW_CALL_MS]. A long clause streams for long by design, so a stream is
     *  judged by its first chunk. */
    private fun traceTts(backend: OnlineTtsBackend, mode: String, ok: Boolean, firstAudioMs: Long, totalMs: Long) {
        if (ok && firstAudioMs <= Trace.SLOW_CALL_MS) return
        Trace.event(TraceArea.NET, "tts", "src" to backend.id, "mode" to mode, "ok" to ok,
            "first_audio_ms" to firstAudioMs, "ms" to totalMs)
    }

    /** Renders the pause between two output messages as silence in the shared track and returns
     *  the playback result (false = dead route, caller silences the reply). Using the streaming
     *  playback path makes this call block until the silence drained and the track parked, so the
     *  next clause's settled-frame accounting stays relative to its own audio (the silence is
     *  never counted as part of that clause). The delegate applies the current playback speech
     *  rate to the silence, matching how speech audio is paced. */
    private fun insertInterMessagePause(rate: Int): Boolean {
        val frames = (rate.toLong() * TtsEngine.INTER_MESSAGE_PAUSE_MS / 1000L).toInt()
        if (frames <= 0) return true
        val silence = LinkedBlockingQueue<FloatArray>()
        silence.put(FloatArray(frames))
        silence.put(END_OF_STREAM)
        val played = delegate.playPcmStream(silence, rate)
        Log.i(TAG, "inter-message pause: ms=${TtsEngine.INTER_MESSAGE_PAUSE_MS} played=$played")
        return played
    }

    private suspend fun synthesizeCatching(backend: OnlineTtsBackend, text: String, gender: TtsGender): Result<TtsPcm> =
        catchingWithTimeout { backend.synthesize(text, gender) }
            .onFailure { Log.w(TAG, "online tts synth failed for '${backend.id}'", it) }

    // Timeouts and ordinary failures come back as a failed Result (the caller switches to the
    // offline voice); a structural cancellation (stop() tearing down this job on barge-in) must
    // propagate instead, or the coroutine would carry on past the cancellation point and speak
    // the interrupted reply anyway. The backend's exception is caught inside withTimeout: rethrown
    // through it, it would arrive as a stack-trace-recovered copy instead of the original.
    private suspend fun <T> catchingWithTimeout(block: suspend () -> T): Result<T> =
        try {
            withTimeout(synthTimeoutMs) {
                try {
                    Result.success(block())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }
        } catch (e: TimeoutCancellationException) {
            Result.failure(e)
        }

    /** Online playback is clause-by-clause, live, with one clause prefetched while the current
     *  one plays. A clause that fails before any audio is retried on the same provider; a clause
     *  that drops after audio is re-issued from the ledger's resume point (at most that clause,
     *  or the word when the provider supplies timings). Only when the provider is unusable or the
     *  retry bounds are exhausted does the exact remainder go to the warm local queue. */
    @Suppress("TooManyFunctions") // one clause state machine: segment/retry/stream/play/hand-off + message boundary
    private inner class OnlineSpeechQueue(
        private val backend: OnlineTtsBackend,
        private val isPreview: Boolean = false,
    ) : TtsEngine.SpeechQueue {
        private val queueJob = SupervisorJob(scope.coroutineContext[Job])
        private val queueScope = CoroutineScope(scope.coroutineContext + queueJob)
        private val lock = Any()
        private var superseded = false
        private var silenced = false
        private var offline: TtsEngine.SpeechQueue? = null
        private var previousClauseText: String? = null
        private val recoveredClauses = mutableListOf<SpeechClause>()

        private val pending = Channel<QueueInput>(Channel.UNLIMITED)
        private val clauses = Channel<SpeechClause>(Channel.UNLIMITED) { lost ->
            synchronized(lock) { if (!superseded) recoveredClauses += lost }
        }
        private var prefetchJob: Job? = null
        private var prefetchClaimedClause: SpeechClause? = null
        private var prefetchedSession: ClauseSession? = null
        private val prefetchReady = Channel<Unit>(Channel.CONFLATED)
        private val sessionJobs = mutableSetOf<Job>()
        @Volatile private var speechStartListener: (() -> Unit)? = null
        // Reply TTFA: T0 first clause enqueued, T3 first chunk of the clause currently playing,
        // T4 first audio written (the first notifySpeechStart). Recorded once per reply.
        private val replyStartNs = AtomicLong(0L)
        private val firstChunkNs = AtomicLong(0L)
        private val firstChunkFromCache = AtomicBoolean(false)
        @Volatile private var activeClauseId = -1
        private val ttfaRecorded = AtomicBoolean(false)
        @Volatile private var replyIdentity: String? = null
        // Whole-clause backends (one REST call per clause) get the longer first-chunk budget.
        @Volatile private var firstChunkDeadlineMs = TtsTimeouts.FIRST_CHUNK_MS
        private val retry = RetryPolicy()
        private val streams = ClauseStreams()
        private val messageEvents = SpeechMessageEvents()
        // Message boundary (segmenter messageIndex) whose audio is current; -1 before any clause
        // arrived. Written by the play job, read by the offline hand-off's drained bridge.
        @Volatile private var playingMessageIndex = -1
        // Offline fallback message ids (0, 1, ... handed-off groups) -> this queue's message ids.
        private val handoffLock = Any()
        private val handoffMessageIds = mutableListOf<Int>()
        private val offlineMessageListener = object : TtsEngine.SpeechQueue.MessageListener {
            override fun onMessageAudioStart(id: Int) {
                val mapped = handoffMessageIndex(id) ?: return
                closeOnlineMessageBefore(mapped)
                notifyMessageStart(mapped)
            }

            override fun onMessageAudioEnd(id: Int) {
                val mapped = handoffMessageIndex(id) ?: return
                closeOnlineMessageBefore(mapped)
                notifyMessageEnd(mapped)
            }

            override fun onDrained() = finishMessageAudio()
        }

        @Suppress("TooGenericExceptionCaught") // a failed segmenter must only silence this reply
        private val segmentJob: Job = queueScope.launch {
            val segmenter = SpeechSegmenter()
            try {
                for (input in pending) {
                    when (input) {
                        is QueueInput.Text -> for (clause in segmenter.feed(input.value)) clauses.send(clause)
                        QueueInput.MessageEnd -> for (clause in segmenter.endMessage()) clauses.send(clause)
                    }
                }
                for (clause in segmenter.flush()) clauses.send(clause)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "clause segmentation failed", e)
            } finally {
                clauses.close()
            }
        }

        @Suppress("TooGenericExceptionCaught") // playback failures are logged, never crash the app
        private val playJob: Job = queueScope.launch {
            try {
                playReply()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "online reply playback failed", e)
            } finally {
                offline?.finish()
                if (offline == null && queueJob.isActive) {
                    // playPcm returns when the buffer write completed; the online message end and
                    // drained must wait for the audio itself to play out (streaming and pause
                    // paths already block until drained; the default engine hook is a no-op).
                    delegate.awaitPlaybackDrained()
                    finishMessageAudio()
                }
            }
        }

        @Suppress("CyclomaticComplexMethod") // linear clause/retry state machine; helpers below split its stages
        private suspend fun playReply() {
            replyIdentity = runCatching { backend.voiceIdentity(selectedGender()) }.getOrNull()
            val capabilities = runCatching { backend.streamCapabilities() }.getOrNull()
            val rate = capabilities?.sampleRate ?: DEFAULT_STREAM_RATE
            if (capabilities?.wholeClausePerChunk == true) firstChunkDeadlineMs = TtsTimeouts.WHOLE_CLAUSE_FIRST_CHUNK_MS
            var current = clauses.receiveCatching().getOrNull() ?: return
            var currentMessageIndex = current.messageIndex
            playingMessageIndex = currentMessageIndex
            var lastPlayedRate = rate
            var session: ClauseSession? =
                if (capabilities != null) streams.startSession(current, rate, previousClauseText) else null
            while (true) {
                if (silenced) return
                activeClauseId = current.id
                if (capabilities != null && session == null) {
                    session = streams.startSession(current, rate, previousClauseText)
                }
                session?.let(::adoptFirstChunk)
                if (capabilities != null) streams.startPrefetch(rate, current)
                val activeSession = session
                val outcome = activeSession?.let { playStreamed(it) } ?: streams.playWholeClause(current)
                session = null
                if (outcome.failure == null) {
                    synchronized(retry) { retry.onSuccess(current.id) }
                    previousClauseText = current.text
                    lastPlayedRate = outcome.sampleRate
                } else {
                    current = recoverClause(current, outcome, activeSession) ?: return
                    continue
                }
                if (silenced) return
                val next = receiveNext(capabilities) ?: return
                current = next.clause
                session = next.session
                if (current.messageIndex != currentMessageIndex) {
                    // Unary playPcm reports after its buffer write, seconds before the audio
                    // drained; end the message only once the previous message's audio played out.
                    delegate.awaitPlaybackDrained()
                    if (synchronized(lock) { superseded } || silenced) return
                    notifyMessageEnd(currentMessageIndex)
                    if (!insertInterMessagePause(lastPlayedRate)) {
                        silenced = true
                        return
                    }
                    previousClauseText = null
                    currentMessageIndex = current.messageIndex
                    playingMessageIndex = currentMessageIndex
                }
            }
        }

        private suspend fun receiveNext(capabilities: StreamCapabilities?): PrefetchedClause? =
            if (capabilities == null) {
                clauses.receiveCatching().getOrNull()?.let { PrefetchedClause(it, null) }
            } else {
                streams.awaitPrefetch()
            }

        private suspend fun recoverClause(
            clause: SpeechClause,
            outcome: ClauseOutcome,
            session: ClauseSession?,
        ): SpeechClause? {
            if (silenced) return null
            val failure = outcome.failure ?: return clause
            // A Google project/key setup problem cannot succeed on retry: report it right away.
            val decision = if (hasGoogleSetupCause(failure.cause)) {
                RetryDecision.LOCAL
            } else {
                synchronized(retry) { retry.onFailure(clause.id) }
            }
            val reconnects = synchronized(retry) { retry.totalReconnects() }
            Log.w(
                TAG,
                "online clause failed: backend=${backend.id} chars=${clause.text.length} " +
                    "heard=${failure.heard} decision=$decision reconnects=$reconnects",
            )
            if (decision == RetryDecision.LOCAL) {
                switchToLocal(clause, failure.cause)
                return null
            }
            val backoff = synchronized(retry) { retry.backoffMs(clause.id) }
            if (backoff > 0) delay(backoff)
            if (silenced) return null
            return streams.resumeClause(clause, outcome, session)
        }

        private suspend fun playStreamed(session: ClauseSession): ClauseOutcome {
            currentCoroutineContext().ensureActive() // see speakOnline
            val started = AtomicBoolean(false)
            val progress = SettledProgress { frames ->
                if (frames > 0 && started.compareAndSet(false, true)) {
                    notifySpeechStart()
                    notifyMessageStart(session.clause.messageIndex)
                }
            }
            val played = delegate.playPcmStream(session.chunks, session.sampleRate, progress)
            if (!played && !session.outcome.isCompleted) {
                // The device refused playback while the stream was still running: stop it now,
                // don't wait for the clause to finish synthesizing into a dead track.
                silenced = true
                session.job.cancel(CancellationException("playback ended"))
            }
            val failure = session.outcome.await()
            // A refusal by the audio device (no failure, or audio was already committed) ends the
            // reply. A clause that failed before delivering any chunk is a synthesis failure: the
            // engine reports the empty stream as "not played" too, but the router must retry it
            // and eventually hand the remainder to the local voice instead of silencing the rest.
            if (!played && (failure == null || failure.heard)) {
                silenced = true
                if (!session.job.isCompleted) session.job.cancel(CancellationException("playback ended"))
            }
            val settled = progress.settledFrames
            Log.i(
                TAG,
                "online clause stream: chars=${session.clause.text.length} played=$played settled=$settled ok=${failure == null}",
            )
            if (failure != null) return ClauseOutcome(failure, settled, session.sampleRate)
            if (!played) {
                val cause = IOException("${backend.id} TTS: playback ended before the clause finished")
                return ClauseOutcome(
                    ClauseFailure(cause, heard = session.framesWritten.get() > 0 && settled > 0),
                    settled,
                    session.sampleRate,
                )
            }
            return ClauseOutcome(null, settled, session.sampleRate)
        }

        /** Abandons the online voice for the exact unplayed remainder. The current clause may be
         *  repeated (at most one), everything after it plays once. */
        private suspend fun switchToLocal(clause: SpeechClause, cause: Throwable?) {
            val queue = synchronized(lock) {
                if (superseded || !delegate.isReady()) {
                    null
                } else {
                    delegate.startQueue().also { offline = it }
                }
            }
            queue?.setSpeechStartListener { notifySpeechStart(recordTtfa = false) }
            queue?.setMessageListener(offlineMessageListener)
            reportOnlineFailure(backend, cause, spokenOffline = queue != null)
            val (claimed, claimedSession, lost) = streams.takePrefetchHandoff()
            claimedSession?.job?.cancel(CancellationException("switching to local"))
            val onlineJobs = synchronized(lock) { sessionJobs.toList().also { sessionJobs.clear() } }
            onlineJobs.forEach { it.cancel() }
            if (queue == null) return
            // Hand the unplayed remainder to the local queue in clause order, preserving message
            // boundaries: a messageIndex change marks the end of a message with endMessage().
            var lastMessageIndex = clause.messageIndex
            var lastOfflineGroup = -1
            val queuedIds = mutableSetOf<Int>()
            fun handOff(next: SpeechClause) {
                if (!queuedIds.add(next.id)) return
                if (next.messageIndex != lastMessageIndex) {
                    queue.endMessage()
                    lastMessageIndex = next.messageIndex
                }
                if (next.messageIndex != lastOfflineGroup) {
                    lastOfflineGroup = next.messageIndex
                    synchronized(handoffLock) { handoffMessageIds += next.messageIndex }
                }
                queue.enqueue(next.text)
            }
            handOff(clause)
            if (claimed != null) handOff(claimed)
            lost.forEach(::handOff)
            for (remaining in clauses) {
                if (synchronized(lock) { superseded }) return
                handOff(remaining)
            }
        }

        private fun registerSession(job: Job): Boolean {
            val registered = synchronized(lock) {
                if (superseded) false else {
                    sessionJobs += job
                    true
                }
            }
            if (registered) job.invokeOnCompletion { synchronized(lock) { sessionJobs.remove(job) } }
            return registered
        }

        override fun enqueue(text: String): Boolean {
            if (text.isBlank() || synchronized(lock) { superseded }) return false
            val startNs = System.nanoTime()
            val accepted = pending.trySend(QueueInput.Text(text)).isSuccess
            if (accepted) replyStartNs.compareAndSet(0L, startNs)
            return accepted
        }

        override fun endMessage() {
            if (synchronized(lock) { superseded }) return
            pending.trySend(QueueInput.MessageEnd)
        }

        override fun setSpeechStartListener(listener: (() -> Unit)?) {
            speechStartListener = listener
        }

        override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
            messageEvents.setListener(listener)
        }

        private fun notifySpeechStart(recordTtfa: Boolean = true) {
            if (synchronized(lock) { superseded }) return
            if (recordTtfa) recordReplyTtfa()
            val listener = speechStartListener ?: return
            runCatching { listener() }
                .onFailure { Log.w(TAG, "speech start listener failed: ${it.javaClass.simpleName}") }
        }

        /**
         * T3: the first chunk of the clause currently playing arrived, from the backend or the
         * phrase cache. Chunks of a prefetched next clause are ignored until that clause is
         * active, so a cached or live next-clause chunk cannot stamp the reply's T3 early.
         */
        private fun markFirstChunk(atNs: Long, fromCache: Boolean) {
            if (firstChunkNs.compareAndSet(0L, atNs)) firstChunkFromCache.set(fromCache)
        }

        /** Adopts a prefetched session's first chunk when it becomes the active clause. */
        private fun adoptFirstChunk(session: ClauseSession) {
            if (firstChunkNs.get() != 0L) return
            val atNs = session.firstChunkAtNs
            if (atNs != 0L) markFirstChunk(atNs, session.firstChunkFromCache)
        }

        /**
         * Records the reply's TTFA once, when its first online audio was written (T4, called
         * from the first [notifySpeechStart]). A reply that never received a chunk or whose
         * first audio came from the local fallback after an unheard online chunk records
         * nothing. A phrase-cache-hit first chunk is logged but kept out of [latencyStats],
         * whose percentiles compare live provider latency across sources and models.
         */
        private fun recordReplyTtfa() {
            val start = replyStartNs.get()
            val chunk = firstChunkNs.get()
            if (start <= 0L || chunk <= 0L) return
            if (!ttfaRecorded.compareAndSet(false, true)) return
            val audioNs = System.nanoTime()
            val firstChunkMs = (chunk - start) / 1_000_000
            val replyTtfaMs = (audioNs - start) / 1_000_000
            // Backends with no identity still keep a source-scoped key so their samples never merge.
            val identity = replyIdentity?.takeIf { it.isNotBlank() } ?: "${backend.id}|-"
            if (isPreview) {
                Log.i(TAG, "preview_ttfa source=${backend.id} first_chunk_ms=$firstChunkMs ttfa_ms=$replyTtfaMs")
                return
            }
            Log.i(
                TAG,
                "ttfa source=${backend.id} identity=$identity first_chunk_ms=$firstChunkMs reply_ttfa_ms=$replyTtfaMs",
            )
            if (!firstChunkFromCache.get()) latencyStats?.record(identity, firstChunkMs, replyTtfaMs)
        }

        private fun notifyMessageStart(messageIndex: Int) {
            if (synchronized(lock) { superseded }) return
            messageEvents.messageStarted(messageIndex) { synchronized(lock) { !superseded } }
        }

        private fun notifyMessageEnd(messageIndex: Int) {
            if (synchronized(lock) { superseded }) return
            messageEvents.messageEnded(messageIndex) { synchronized(lock) { !superseded } }
        }

        private fun handoffMessageIndex(offlineId: Int): Int? =
            synchronized(handoffLock) { handoffMessageIds.getOrNull(offlineId) }

        /** Offline fallback emitted audio for a later message while the online path's last
         *  message never reported its end (its hand-off group produced no audio): end it first
         *  so events stay ordered start(k), end(k) before start(k+1). */
        private fun closeOnlineMessageBefore(nextMessageIndex: Int) {
            val stale = synchronized(lock) {
                val current = playingMessageIndex
                if (!superseded && current >= 0 && current < nextMessageIndex) {
                    playingMessageIndex = -1
                    current
                } else {
                    -1
                }
            }
            if (stale >= 0) notifyMessageEnd(stale)
        }

        private fun finishMessageAudio() {
            if (synchronized(lock) { superseded }) return
            val current = playingMessageIndex
            if (current >= 0) notifyMessageEnd(current)
            messageEvents.drained { synchronized(lock) { !superseded } }
        }

        override fun finish() { pending.close() }

        // The player ends once every clause was played or handed to the local queue.
        override suspend fun awaitPlayed() {
            try {
                playJob.join()
                offline?.awaitPlayed()
            } finally {
                queueJob.cancel()
            }
        }

        /** stop() or a newer reply cancels the whole queue immediately (even mid-synthesis);
         *  nothing more reaches the local queue and further enqueue() calls are rejected. */
        fun cancel() {
            val (handedOff, jobs) = synchronized(lock) {
                superseded = true
                val list = sessionJobs.toList()
                sessionJobs.clear()
                (offline != null) to list
            }
            messageEvents.cancel()
            segmentJob.cancel()
            playJob.cancel()
            synchronized(lock) { prefetchJob }?.cancel()
            jobs.forEach { it.cancel() }
            queueJob.cancel()
            pending.close()
            clauses.close()
            if (handedOff) delegate.stop()
        }

        /** Clause synthesis/playback helpers for this queue: reads a clause from cache or the
         *  backend, feeds a [ClauseSession], and builds a resume clause from the ledger. */
        private inner class ClauseStreams {
            fun startSession(clause: SpeechClause, sampleRate: Int, previousText: String?): ClauseSession {
                val state = SessionStream(clause, LinkedBlockingQueue(), CompletableDeferred(), System.nanoTime())
                val job = queueScope.launch(start = CoroutineStart.LAZY) {
                    runStreamJob(state, sampleRate, previousText)
                }
                val session = ClauseSession(clause, state.chunks, sampleRate, state.outcome, job)
                state.session = session
                val endSent = AtomicBoolean(false)
                job.invokeOnCompletion { cause ->
                    state.outcome.complete(
                        ClauseFailure(cause ?: IOException("${backend.id} TTS: stream ended without outcome"), state.delivered.get() > 0),
                    )
                    if (endSent.compareAndSet(false, true)) state.chunks.put(END_OF_STREAM)
                }
                if (!registerSession(job)) {
                    job.cancel(CancellationException("superseded"))
                    return session
                }
                // First audio is what the driver waits for: a request that never produces a chunk
                // is abandoned after the deadline and retried, instead of holding the reply hostage.
                // The deadline applies per attempt, so retries multiply the worst-case wait.
                val deadline = queueScope.launch {
                    delay(firstChunkDeadlineMs)
                    synchronized(state.chunkLock) {
                        if (!state.firstChunkSeen) job.cancel(CancellationException("first chunk deadline"))
                    }
                }
                job.invokeOnCompletion { deadline.cancel() }
                job.start()
                return session
            }

            @Suppress("TooGenericExceptionCaught") // backend exceptions become a clause failure
            private suspend fun runStreamJob(state: SessionStream, sampleRate: Int, previousText: String?) {
                state.keyBefore = runCatching { phraseKey(backend, selectedGender(), state.clause.text) }.getOrNull()
                state.kept = if (state.clause.text.length <= PHRASE_CACHE_MAX_CHARS) mutableListOf() else null
                var ok = false
                try {
                    val cached = streamClause(state.clause, state.keyBefore, previousText) { samples, timings, fromCache ->
                        onStreamChunk(state, samples, timings, fromCache)
                    }
                    finishStream(state, cached, sampleRate)
                    ok = true
                } catch (e: CancellationException) {
                    state.outcome.complete(ClauseFailure(e, state.delivered.get() > 0))
                    throw e
                } catch (e: Exception) {
                    state.outcome.complete(ClauseFailure(e, state.delivered.get() > 0))
                } finally {
                    val totalMs = elapsedMs(state.startedNs)
                    val firstAudioMs = if (state.firstChunkMs >= 0) state.firstChunkMs else totalMs
                    traceTts(backend, "stream", ok, firstAudioMs, totalMs)
                    Log.i(
                        TAG,
                        "online clause: chars=${state.clause.text.length} first_chunk_ms=${state.firstChunkMs} " +
                            "chunks=${state.delivered.get()} ok=$ok",
                    )
                }
            }

            private fun onStreamChunk(
                state: SessionStream,
                samples: FloatArray,
                timings: List<WordTiming>?,
                fromCache: Boolean,
            ) {
                if (samples.isEmpty()) return
                if (timings != null) state.session?.wordTimings = timings
                val frames = samples.size.toLong()
                state.frames.addAndGet(frames)
                state.session?.framesWritten?.addAndGet(frames)
                val first = synchronized(state.chunkLock) {
                    val wasFirst = !state.firstChunkSeen
                    state.firstChunkSeen = true
                    wasFirst
                }
                state.delivered.incrementAndGet()
                if (first) {
                    val atNs = System.nanoTime()
                    state.firstChunkMs = (atNs - state.startedNs) / 1_000_000
                    state.session?.recordFirstChunk(atNs, fromCache)
                    if (state.clause.id == activeClauseId) markFirstChunk(atNs, fromCache)
                    synchronized(retry) { retry.onFirstChunk(state.clause.id) }
                } else {
                    synchronized(retry) { retry.onChunk(state.clause.id) }
                }
                state.kept?.add(samples)
                state.chunks.put(samples)
            }

            @Suppress("TooGenericExceptionCaught") // a cache write failure must never fail a played clause
            private suspend fun finishStream(state: SessionStream, cached: Boolean, sampleRate: Int) {
                if (state.delivered.get() == 0) {
                    throw IOException("${backend.id} TTS: stream ended without audio")
                }
                val kept = state.kept
                val key = state.keyBefore
                if (!cached && kept != null && key != null) {
                    try {
                        cacheIfKeyStable(
                            backend, selectedGender(), state.clause.text, key,
                            TtsPcm(mergeChunks(kept), sampleRate),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "online clause cache write failed", e)
                    }
                }
                state.outcome.complete(null)
            }

            fun startPrefetch(rate: Int, current: SpeechClause) {
                synchronized(lock) { if (superseded || prefetchJob != null) return }
                val job = queueScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val clause = clauses.receiveCatching().getOrNull() ?: return@launch
                        val claimed = synchronized(lock) {
                            if (superseded) false else {
                                prefetchClaimedClause = clause
                                true
                            }
                        }
                        if (!claimed) return@launch
                        // Prosody continuity only inside one message: a new message starts fresh.
                        val previousText = if (clause.messageIndex == current.messageIndex) current.text else null
                        val session = startSession(clause, rate, previousText)
                        synchronized(lock) { if (!superseded) prefetchedSession = session }
                    } finally {
                        prefetchReady.trySend(Unit)
                    }
                }
                synchronized(lock) {
                    if (superseded) {
                        job.cancel()
                        return
                    }
                    prefetchJob = job
                }
                job.start()
            }

            /** Stops the prefetch job and returns everything it claimed before the local hand-off. */
            suspend fun takePrefetchHandoff(): Triple<SpeechClause?, ClauseSession?, List<SpeechClause>> {
                val runningPrefetch = synchronized(lock) { prefetchJob }
                runningPrefetch?.cancelAndJoin()
                return synchronized(lock) {
                    val c = prefetchClaimedClause
                    val s = prefetchedSession
                    prefetchClaimedClause = null
                    prefetchedSession = null
                    prefetchJob = null
                    Triple(c, s, recoveredClauses.toList().also { recoveredClauses.clear() })
                }
            }

            suspend fun awaitPrefetch(): PrefetchedClause? {
                val job = synchronized(lock) { prefetchJob } ?: return null
                prefetchReady.receive()
                job.join()
                return synchronized(lock) {
                    val clause = prefetchClaimedClause
                    val session = prefetchedSession
                    prefetchJob = null
                    prefetchClaimedClause = null
                    prefetchedSession = null
                    if (clause != null && session != null) PrefetchedClause(clause, session) else null
                }
            }

            /** Emits the clause audio; returns true when the audio came from the phrase cache. */
            suspend fun streamClause(
                clause: SpeechClause,
                key: PhraseKey?,
                previousText: String?,
                emit: (FloatArray, List<WordTiming>?, Boolean) -> Unit,
            ): Boolean {
                if (key != null) {
                    cachedPcm(key)?.let {
                        Log.i(TAG, "online clause cached: tier=${it.tier} chars=${clause.text.length}")
                        emit(it.pcm.samples, null, true)
                        return true
                    }
                }
                val gender = selectedGender()
                backend.synthesizeStream(
                    SpeechRequest(
                        text = clause.text,
                        clauseId = clause.id,
                        gender = gender,
                        locale = null,
                        model = "",
                        voice = "",
                        previousText = previousText,
                    ),
                    SpeechChunkSink { chunk -> if (chunk.samples.isNotEmpty()) emit(chunk.samples, chunk.wordTimings, false) },
                )
                return false
            }

            fun resumeClause(clause: SpeechClause, outcome: ClauseOutcome, session: ClauseSession?): SpeechClause {
                val failure = outcome.failure ?: return clause
                if (!failure.heard || session == null) return clause
                val ledger = RecoveryLedger(listOf(clause), session.sampleRate)
                // A cut stream wrote fewer frames than the clause spans; word timings carry the
                // clause's full duration, so the ledger sees the clause as partial and narrows
                // to the first unheard word instead of treating the written prefix as complete.
                val timingEndMs = session.wordTimings?.maxOfOrNull { it.endMs } ?: 0L
                val timingFrames = timingEndMs * session.sampleRate / 1_000L
                val endFrame = maxOf(session.framesWritten.get(), timingFrames, 1L)
                ledger.onClauseComplete(clause.id, endFrame, session.wordTimings)
                val point = ledger.resumePoint(outcome.settledFrames.coerceAtLeast(0L))
                if (point.clauseIndex >= 1) return clause
                val offset = point.charOffset.coerceIn(0, clause.text.length)
                Log.i(TAG, "online clause resume: id=${clause.id} offset=$offset settled=${outcome.settledFrames}")
                return if (offset > 0) {
                    clause.copy(text = clause.text.substring(offset), charStart = clause.charStart + offset)
                } else {
                    clause
                }
            }

            suspend fun playWholeClause(clause: SpeechClause): ClauseOutcome {
                var fromCache = false
                val result = synthesizeOnline(backend, clause.text) { fromCache = true }
                result.onSuccess { markFirstChunk(System.nanoTime(), fromCache) }
                val pcm = result.getOrElse { return ClauseOutcome(ClauseFailure(it, heard = false), 0, 0) }
                currentCoroutineContext().ensureActive() // see speakOnline
                val played = delegate.playPcm(pcm.samples, pcm.sampleRate, {
                    notifySpeechStart()
                    notifyMessageStart(clause.messageIndex)
                })
                Log.i(TAG, "online clause pcm: samples=${pcm.samples.size} rate=${pcm.sampleRate} played=$played")
                if (!played) silenced = true
                return ClauseOutcome(null, pcm.samples.size.toLong(), pcm.sampleRate)
            }
        }
    }

    companion object {
        private const val TAG = "TtsRouter"
        const val OFFLINE = "offline"

        // TtsEngine.playPcmStream's end-of-stream marker.
        private val END_OF_STREAM = FloatArray(0)

        // Fallback rate for backends that report no streaming capabilities (unary path only).
        private const val DEFAULT_STREAM_RATE = 24_000

        private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000

        private fun mergeChunks(chunks: List<FloatArray>): FloatArray {
            val merged = FloatArray(chunks.sumOf { it.size })
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(merged, offset)
                offset += chunk.size
            }
            return merged
        }

        // The longest persona phrase is 37 chars; agent replies are longer (median 59).
        internal const val PHRASE_CACHE_MAX_CHARS = 40
        // Three persona pools of ~13 phrases fit with room for both genders of one pool.
        internal const val PHRASE_CACHE_ENTRIES = 48
        // Part of every phrase key: bump when the stored format or the synthesis request changes
        // so phrases persisted by an older build are never replayed.
        // v2: file header gained a CRC32 check, see PhraseDiskCache.
        // v3: a take is frozen once cached; re-roll every phrase after the filler text change.
        // v4: clause streaming and provider model selection change the request; stale audio off.
        private const val PHRASE_FORMAT = 4
        private const val TIER_MEMORY = "memory"
        private const val TIER_DISK = "disk"
    }
}
