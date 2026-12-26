package com.bydmate.app.voice.online

import android.util.Log
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.voice.RecordingPlayback
import com.bydmate.app.voice.SpeechMessageEvents
import com.bydmate.app.voice.SpokenTextSanitizer
import com.bydmate.app.voice.StreamProgress
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceRecording
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Wraps an offline [TtsEngine] (the Sherpa/Piper voice) and, when an online source is selected,
 * speaks each output message through a cloud [OnlineTtsBackend] in ONE request from the full
 * sanitized message text (see [OnlineTtsBackend] for the whole-message contract).
 *
 * Every reply (or single `speak` / preview) calls [OnlineTtsBackend.bind] once; the bound speech
 * fixes the phrase-cache identity, the TTFA identity and the synthesis transport. A message that
 * fails before any audio of it was heard is retried once on the same provider (unless the failure
 * is a Google project-setup error) and then handed, whole, to the local voice, whose model is
 * loaded on demand while an online source is selected. A failure
 * after audio was heard aborts the remainder silently, drops buffered chunks, reports
 * [OnlineTtsFailureOutcome.PARTIAL] once and continues with the next message independently. A
 * playback refusal (the engine wrote audio but ended the pump/refused the write) silences the
 * rest without a report or fallback. [onOnlineFailure] hears about the failure once per reply.
 *
 * The offline engine is always the delegate for stop/speaking/audible/reload, so barge-in and the
 * mic-mute machinery stay exactly as they are today regardless of which source spoke.
 */
@Suppress("TooManyFunctions", "LargeClass") // TtsEngine contract: one override per member plus routing helpers
class TtsRouter @Suppress("LongParameterList") constructor( // DI-provided lambdas and test seams
    private val delegate: TtsEngine,
    private val backends: List<OnlineTtsBackend> = emptyList(),
    private val selectedSource: () -> String = { OFFLINE },
    private val selectedGender: () -> TtsGender = { TtsGender.MALE },
    /** Language the text sanitizer expands units for before online synthesis. */
    private val selectedLanguage: () -> VoiceLanguage = { VoiceLanguage.RU },
    /** Short phrases worth synthesizing ahead of use (the persona's confirmation pools). */
    private val precachePhrases: () -> List<String> = { emptyList() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Test seam: upper bound per attempt's first-chunk/synthesis wait; production default
     *  leaves [BoundSpeech.firstChunkDeadlineMs] authoritative (minOf with it). */
    private val synthTimeoutMs: Long = TtsTimeouts.UNARY_MS,
    /** App-private directory for the persisted phrase cache; null keeps phrases in memory only. */
    phraseDir: File? = null,
    /** Called once per reply the online voice failed (never for the background precache). */
    private val onOnlineFailure: (OnlineTtsFailure) -> Unit = {},
    /** Per-reply TTFA ring; null keeps measurement in the log only (direct test constructors). */
    private val latencyStats: TtsLatencyStats? = null,
) : TtsEngine {

    override val speaking: StateFlow<Boolean> = delegate.speaking

    // Every online job still in flight (single speak()/preview calls and agent reply queues), so
    // stop() -- called on barge-in -- can never let speech still awaiting synthesis play out after
    // the caller already considers speech stopped. Guarded by [inFlightLock]; cancel handles run
    // outside the lock (a job's completion handler removes itself under it).
    private class InFlight(val isQueue: Boolean, val cancel: () -> Unit)
    // Cancel handle of a single speech/preview queue, set once the job created the queue.
    private class SpeechQueueHolder { @Volatile var queue: OnlineSpeechQueue? = null }
    private val inFlightLock = Any()
    private val inFlight = mutableListOf<InFlight>()

    /** The online reply or read-out queue started last, kept for [reload] to report it dropped. */
    @Volatile private var openOnlineQueue: OnlineSpeechQueue? = null

    // Consecutive single speak() calls (an automation's "speak" actions) run FIFO and never
    // overlap; a preview, a reply queue or stop() cancels all of them.
    private val singleLock = Any()
    private var singleTail: Job? = null

    /** Removes the matching in-flight entries and registers [add] in ONE critical section, returning
     *  the removed entries so their cancel handles can run outside every lock. */
    private fun mutateInFlight(add: InFlight?, which: (InFlight) -> Boolean): List<InFlight> =
        synchronized(inFlightLock) {
            inFlight.filter(which).also { inFlight.removeAll(it); if (add != null) inFlight += add }
        }

    /** Removes the matching in-flight entries and registers [add] in ONE critical section (so two
     *  racing calls behave as if sequential: the later one always cancels the earlier), then runs
     *  the removed entries' cancel handles outside the lock. */
    private fun replaceInFlight(add: InFlight?, which: (InFlight) -> Boolean) {
        mutateInFlight(add, which).forEach { it.cancel() }
    }

    // Lazy: registered before it can run, so a stop() racing this call cancels it too. Reading the
    // previous tail, replacing it and registering the in-flight entry are ONE critical section on
    // [singleLock], so two concurrent callers chain in call order instead of both joining null.
    // [supersedes] decides which other entries go; [onCancel] runs before the job cancel.
    @Suppress("TooGenericExceptionCaught") // a failed single speech is logged, never escapes the scope
    private fun launchSingleSpeech(
        supersedes: (InFlight) -> Boolean = { it.isQueue },
        onCancel: () -> Unit = {},
        block: suspend () -> Unit,
    ) {
        val (job, dropped) = synchronized(singleLock) {
            val prev = singleTail
            val launched = scope.launch(start = CoroutineStart.LAZY) {
                prev?.join()
                currentCoroutineContext().ensureActive()
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.w(TAG, "online single speech failed", e)
                }
            }
            singleTail = launched
            val entry = InFlight(isQueue = false) {
                onCancel()
                launched.cancel()
            }
            launched.invokeOnCompletion {
                synchronized(inFlightLock) { inFlight.remove(entry) }
                synchronized(singleLock) { if (singleTail === launched) singleTail = null }
            }
            launched to mutateInFlight(entry, supersedes)
        }
        dropped.forEach { it.cancel() }
        job.start()
    }

    // Short phrases (persona confirmations) replay from memory instead of paying a network
    // round-trip every time. The key carries source + gender + bound voice identity + text, so a
    // switch of voice or source never replays the old voice; LRU-bounded so stray short replies
    // cannot grow it. Disk is the second level: a phrase survives restarts and is synthesized once
    // per voice.
    private val phraseDisk = phraseDir?.let { PhraseDiskCache(it) }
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
        val spoken = sanitizeForSpeech(text)
        val backend = onlineBackend()
        Log.i(TAG, "route: source=${backend?.id ?: OFFLINE}")
        if (backend == null) {
            replaceInFlight(add = null) { true }
            return delegate.speak(spoken, onAudioStarted)
        }
        val holder = SpeechQueueHolder()
        launchSingleSpeech(onCancel = { holder.queue?.cancel() }) {
            speakOnlineSingle(backend, spoken, QueueMode.SINGLE, holder, onAudioStarted)
        }
        return true
    }

    /** Speaks a settings preview of the online voice as one whole-message request (streaming when
     *  the bound backend streams). A preview supersedes every earlier preview, single [speak] and
     *  reply queue synchronously, and [stop] cancels it the same way. */
    override fun speakPreview(text: String): Boolean {
        if (text.isBlank()) return false
        val spoken = sanitizeForSpeech(text)
        val backend = onlineBackend()
        Log.i(TAG, "route: preview source=${backend?.id ?: OFFLINE}")
        if (backend == null) {
            replaceInFlight(add = null) { true }
            return delegate.speak(spoken)
        }
        val holder = SpeechQueueHolder()
        launchSingleSpeech(supersedes = { true }, onCancel = { holder.queue?.cancel() }) {
            speakOnlineSingle(backend, spoken, QueueMode.PREVIEW, holder, onAudioStarted = null)
        }
        return true
    }

    /** Preview of a LOCAL voice row must bypass the online source and always speak through the
     *  offline delegate, regardless of which source is currently selected. Text passes through
     *  unchanged, as before: the online sanitizer runs for [speak], [speakPreview] and queued
     *  replies only. */
    override fun speakOffline(text: String): Boolean {
        replaceInFlight(add = null) { true }
        return delegate.speak(text)
    }

    /** Single online `speak`/preview path: one message through the same whole-message pipeline as a
     *  reply queue (no SpeechSink events, preview TTFA logging or none for single speak). */
    private suspend fun speakOnlineSingle(
        backend: OnlineTtsBackend,
        text: String,
        mode: QueueMode,
        holder: SpeechQueueHolder,
        onAudioStarted: (() -> Unit)?,
    ) {
        val queue = OnlineSpeechQueue(backend, mode, onAudioStarted)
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

    override fun stop() {
        replaceInFlight(add = null) { true }
        delegate.stop()
    }

    override fun reload() {
        // Claimed before the cancel, which silences a queue's events, and delivered once everything is
        // torn down. A local queue is told by the delegate.
        val report = openOnlineQueue?.claimInterruption()
        openOnlineQueue = null
        replaceInFlight(add = null) { true }
        delegate.reload()
        report?.invoke()
    }

    /** Loads the offline model ahead of time only when the offline voice is selected. With an
     *  online source the model is left to the first fallback that needs it, and the source's
     *  short phrases are precached in the background. */
    override fun warmUp() {
        val backend = onlineBackend()
        if (backend == null) {
            delegate.warmUp()
            return
        }
        delegate.releaseModelWhenIdle()
        scope.launch { precache(backend) }
    }

    // One request at a time, in the background: a burst would compete with the driver's first
    // turn and risk the provider's rate limit. The first failure (no network yet at ignition,
    // 429, auth, a "success" without audio) stops the pass; the remaining phrases get cached on
    // first use. Phrases already on disk (the usual case after the first start with this voice)
    // cost no network call; only the missing ones are synthesized.
    private suspend fun precache(backend: OnlineTtsBackend) {
        val gender = selectedGender()
        val bound = catchingCancellationAware { backend.bind(gender) }.getOrNull() ?: return
        val phrases = catchingCancellationAware { precachePhrases() }.getOrDefault(emptyList())
        val hits = mutableMapOf<String, Int>()
        var done = 0
        var stopped = false
        for (text in phrases) {
            if (stopped) break
            val key = phraseKey(bound, gender, text)
            val hit = cachedPcm(key)
            if (hit != null) {
                hits.merge(hit.tier, 1, Int::plus)
                done++
            } else {
                val pcm = synthesizeResult(bound, text).getOrNull()
                if (pcm == null || pcm.samples.isEmpty()) {
                    stopped = true
                } else {
                    cachePhrase(key, pcm)
                    done++
                }
            }
        }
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
        prewarm(backend)
    }

    override fun prewarmNetwork(sourceId: String) {
        val backend = backends.find { it.id == sourceId } ?: return
        prewarm(backend)
    }

    // Also the hook for a switch from the offline voice to an online one (Settings prewarms the
    // new source): the local model loaded for the old choice is then due for release.
    private fun prewarm(backend: OnlineTtsBackend) {
        delegate.releaseModelWhenIdle()
        scope.launch { catchingCancellationAware { backend.prewarm() } }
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

    /** For an online source each output message is one request; the next message is prefetched
     *  while the current one plays, and playback order stays strict. A failed message and the rest
     *  of the reply go to the offline voice as whole messages. */
    override fun startQueue(): TtsEngine.SpeechQueue? {
        val backend = onlineBackend()
        Log.i(TAG, "route: source=${backend?.id ?: OFFLINE}")
        if (backend == null) {
            replaceInFlight(add = null) { true }
            return delegate.startQueue()
        }
        val queue = OnlineSpeechQueue(backend, QueueMode.REPLY)
        // A new agent reply drops whatever online speech is still pending.
        replaceInFlight(InFlight(isQueue = true) { queue.cancel() }) { true }
        openOnlineQueue = queue
        return queue
    }

    /**
     * For a message read-out (Section 4.6.4): [local] forces the local engine; otherwise the
     * selected online source speaks it like a reply queue. Read-out audio never reads from or
     * writes to the phrase cache ([OnlineSpeechQueue.persistPhrases] false, AV-16).
     */
    override fun startReadOutQueue(local: Boolean): TtsEngine.SpeechQueue? {
        val backend = if (local) null else onlineBackend()
        Log.i(TAG, "route: source=${backend?.id ?: OFFLINE} readOut=true")
        if (backend == null) {
            replaceInFlight(add = null) { true }
            return delegate.startQueue()
        }
        val queue = OnlineSpeechQueue(backend, QueueMode.REPLY, persistPhrases = false)
        replaceInFlight(InFlight(isQueue = true) { queue.cancel() }) { true }
        openOnlineQueue = queue
        return queue
    }

    private fun onlineBackend(): OnlineTtsBackend? {
        val source = selectedSource()
        if (source == OFFLINE) return null
        return backends.find { it.id == source }
    }

    // One line per failure, at WARN so a user's log recording keeps the reason. The callback runs
    // on a speech coroutine whose scope has no exception handler: it must never escape. Single
    // report site per reply: guarded by the queue's AtomicBoolean.
    private fun reportOnlineFailure(backendId: String, cause: Throwable?, outcome: OnlineTtsFailureOutcome) {
        Log.w(TAG, "online voice failed: backend=$backendId outcome=${outcome.name.lowercase()} cause=$cause")
        runCatching { onOnlineFailure(OnlineTtsFailure(backendId, cause, outcome)) }
            .onFailure { Log.w(TAG, "online failure callback failed", it) }
    }

    /** [persist] is false when the bound speech cannot describe its voice: such a phrase could
     *  replay a stale voice after a settings change, so it stays in memory only. */
    private class PhraseKey(val value: String, val text: String, val persist: Boolean)

    private class CacheHit(val pcm: TtsPcm, val tier: String)

    // The bound speech fixes the audio identity for the whole reply, so the key never has to be
    // re-checked mid-request: a settings switch later starts a new bind and a new key.
    private fun phraseKey(bound: BoundSpeech, gender: TtsGender, text: String): PhraseKey {
        val identity = bound.identity
        val value = "v$PHRASE_FORMAT|${bound.backendId}|$gender|${identity ?: "-"}|$text"
        // D-9: a phrase carrying phone content (names, message text, caller, appointment) is
        // never cached, in memory or on disk.
        return PhraseKey(value, text, persist = identity != null && !PhoneContentPolicy.isSensitivePhrase(text))
    }

    // Memory first; a disk hit (one small file read, on the router's IO scope) is promoted to memory.
    private fun cachedPcm(key: PhraseKey): CacheHit? {
        if (PhoneContentPolicy.isSensitivePhrase(key.text)) return null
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
        if (PhoneContentPolicy.isSensitivePhrase(key.text) ||
            key.text.length > PHRASE_CACHE_MAX_CHARS ||
            pcm.samples.isEmpty()
        ) {
            return
        }
        synchronized(phraseCache) { phraseCache[key.value] = pcm }
        val disk = phraseDisk ?: return
        // Detached on a scope without an exception handler: an escaping throwable would crash the app.
        if (key.persist) scope.launch {
            runCatching { disk.write(key.value, pcm) }.onFailure { Log.w(TAG, "phrase disk write failed", it) }
        }
    }

    /** Test seam: entry count of the phrase cache. */
    internal fun phraseCacheSizeForTest(): Int = synchronized(phraseCache) { phraseCache.size }

    private fun deadlineMs(bound: BoundSpeech): Long = minOf(synthTimeoutMs, bound.firstChunkDeadlineMs)

    private fun firstChunkDeadline(bound: BoundSpeech, cause: Throwable? = null): IOException =
        IOException("${bound.backendId} TTS: first chunk deadline", cause)

    // One attempt's bounded unary synthesis wait. The per-attempt timeout becomes an IOException
    // so it classifies as an unheard failure (retry then local); cancellation of the router job
    // itself (stop/supersede) propagates as CancellationException.
    private suspend fun <T> attemptWithTimeout(bound: BoundSpeech, block: suspend () -> T): T =
        try {
            withTimeout(deadlineMs(bound)) { block() }
        } catch (e: TimeoutCancellationException) {
            throw firstChunkDeadline(bound, e)
        }

    @Suppress("TooGenericExceptionCaught") // a failed phrase stops the pass; cancellation propagates
    private suspend fun synthesizeResult(bound: BoundSpeech, text: String): Result<TtsPcm> =
        try {
            Result.success(attemptWithTimeout(bound) { bound.synthesize(text) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

    /** [runCatching] for a suspending background call: a normal failure becomes a failed [Result],
     *  while coroutine cancellation is rethrown so scope teardown is never swallowed. */
    @Suppress("TooGenericExceptionCaught") // background failure is returned; cancellation propagates
    private suspend fun <T> catchingCancellationAware(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

    /**
     * The text sent to synthesis for [raw]. A phrase flagged as phone content stays flagged after
     * sanitizing changed its wording, so it is never cached.
     */
    private fun sanitizeForSpeech(raw: String): String {
        val spoken = SpokenTextSanitizer.sanitize(raw, selectedLanguage()).ifBlank { raw.trim() }
        if (spoken != raw && PhoneContentPolicy.isSensitivePhrase(raw)) PhoneContentPolicy.markSensitivePhrase(spoken)
        return spoken
    }

    /** Trace: a synthesis/stream that failed, or kept the driver waiting for its first audio
     *  longer than [Trace.SLOW_CALL_MS]. A long reply streams for long by design, so a stream is
     *  judged by its first chunk. */
    private fun traceTts(bound: BoundSpeech, mode: String, ok: Boolean, firstAudioMs: Long, totalMs: Long) {
        if (ok && firstAudioMs <= Trace.SLOW_CALL_MS) return
        Trace.event(
            TraceArea.NET, "tts", "src" to bound.backendId, "mode" to mode, "ok" to ok,
            "first_audio_ms" to firstAudioMs, "ms" to totalMs,
        )
    }

    private class BoundReply(val bound: BoundSpeech, val gender: TtsGender)

    private class CancelState(
        val first: Boolean,
        val prefetchJob: Job?,
        val prefetchedSession: MessageSession?,
        val activeSession: MessageSession?,
        val stopDelegate: Boolean,
    )

    @Suppress("TooManyFunctions", "LargeClass") // one reply's pipeline: SpeechQueue API, attempts, prefetch, fallback
    private inner class OnlineSpeechQueue(
        private val backend: OnlineTtsBackend,
        private val mode: QueueMode,
        onAudioStarted: (() -> Unit)? = null,
        private val persistPhrases: Boolean = true,
    ) : TtsEngine.SpeechQueue {
        private val queueJob = SupervisorJob(scope.coroutineContext[Job])
        private val queueScope = CoroutineScope(scope.coroutineContext + queueJob)
        private val lock = Any()
        private val handoffLock = Any()
        // Serializes endMessage/finish sealing (so sanitized messages keep their id order) without
        // holding [lock] during the sanitizer regexes; lock order is sealLock then lock.
        private val sealLock = Any()
        private val messages = Channel<QueuedMessage>(Channel.UNLIMITED)
        private val messageEvents = SpeechMessageEvents()
        private val current = StringBuilder()
        private var nextMessageId = 0
        private var finished = false
        private var superseded = false
        private var silenced = false
        private var playbackStarted = false
        private var offline: TtsEngine.SpeechQueue? = null
        private var offlineFinished = false
        private var fallingBack = false
        private var prefetchJob: Job? = null
        private var prefetchClaimed: QueuedMessage? = null
        private var prefetched: Prefetched? = null
        private var activeSession: MessageSession? = null
        private val handoffMessageIds = mutableListOf<Int>()

        private val ttfaMode = when (mode) {
            QueueMode.REPLY -> TtfaMode.REPLY
            QueueMode.PREVIEW -> TtfaMode.PREVIEW
            QueueMode.SINGLE -> TtfaMode.NONE
        }
        private val singleAudioStarted: (() -> Unit)? = onAudioStarted
        @Volatile private var speechStartListener: (() -> Unit)? = onAudioStarted
        @Volatile private var playingMessageId = -1
        @Volatile private var activeBound: BoundSpeech? = null
        private val replyStartNs = AtomicLong(0L)
        private val firstChunkNs = AtomicLong(0L)
        private val firstChunkFromCache = AtomicBoolean(false)
        private val ttfaRecorded = AtomicBoolean(false)
        private val reported = AtomicBoolean(false)

        private val offlineMessageListener = object : TtsEngine.SpeechQueue.MessageListener {
            override fun onMessageAudioStart(id: Int) {
                val mapped = handoffMessageId(id) ?: return
                notifyMessageStart(mapped)
            }

            override fun onMessageAudioEnd(id: Int) {
                val mapped = handoffMessageId(id) ?: return
                notifyMessageEnd(mapped)
            }

            override fun onMessageAudioFailed(id: Int) {
                val mapped = handoffMessageId(id) ?: return
                notifyMessageFailed(mapped)
            }

            override fun onDrained() = finishMessageAudio()
        }

        @Suppress("TooGenericExceptionCaught") // playback failures are logged, never crash the app
        private val playJob: Job = queueScope.launch {
            try {
                playReply()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "online reply playback failed", e)
            } finally {
                finishOfflineOnce()
                val local = synchronized(lock) { offline }
                if (local == null && queueJob.isActive) {
                    // playPcm returns when the buffer write completed; the message end and drained
                    // must wait for the audio itself to play out (streaming already blocks).
                    delegate.awaitPlaybackDrained()
                    finishMessageAudio()
                }
            }
        }

        override fun enqueue(text: String): Boolean {
            if (text.isBlank()) return false
            val startNs = System.nanoTime()
            return synchronized(lock) {
                if (superseded || finished) return false
                current.append(text)
                replyStartNs.compareAndSet(0L, startNs)
                true
            }
        }

        /** A recording is queued as it is: it never reaches the sanitizer or the provider. */
        override fun enqueueRecording(recording: VoiceRecording): Boolean = synchronized(sealLock) {
            val messageId = synchronized(lock) {
                if (superseded || finished) return false
                nextMessageId
            }
            messages.trySend(QueuedMessage(messageId, "", recording)).isSuccess
        }

        override fun endMessage() {
            synchronized(sealLock) {
                val captured = synchronized(lock) {
                    if (superseded || finished) return
                    nextMessageId++ to takeCurrentLocked()
                }
                sealMessage(captured.first, captured.second)?.let { messages.trySend(it) }
            }
        }

        override fun finish() {
            synchronized(sealLock) {
                val captured = synchronized(lock) {
                    if (finished) return
                    finished = true
                    if (superseded) null else nextMessageId to takeCurrentLocked()
                }
                captured?.let { sealMessage(it.first, it.second) }?.let { messages.trySend(it) }
                messages.close()
            }
        }

        // Caller holds [lock]. A blank message still consumed its id (advanced by endMessage).
        private fun takeCurrentLocked(): String {
            val raw = current.toString()
            current.setLength(0)
            return raw
        }

        private fun sealMessage(messageId: Int, raw: String): QueuedMessage? {
            if (raw.isBlank()) return null
            val spoken = sanitizeForSpeech(raw)
            return if (spoken.isBlank()) null else QueuedMessage(messageId, spoken)
        }

        override fun setSpeechStartListener(listener: (() -> Unit)?) {
            speechStartListener = listener
        }

        override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
            messageEvents.setListener(listener)
        }

        override suspend fun awaitPlayed() {
            try {
                playJob.join()
                synchronized(lock) { offline }?.awaitPlayed()
            } finally {
                queueJob.cancel()
            }
        }

        /** Null once the queue drained or was cancelled. */
        fun claimInterruption(): (() -> Unit)? = messageEvents.claimInterruption()

        /** stop() or a newer reply cancels the whole queue immediately (even mid-synthesis);
         *  nothing more reaches the local queue and further enqueue() calls are rejected. */
        fun cancel() {
            val state = synchronized(lock) {
                val first = !superseded
                superseded = true
                CancelState(
                    first = first,
                    prefetchJob = prefetchJob,
                    prefetchedSession = prefetched?.session,
                    activeSession = activeSession,
                    stopDelegate = playbackStarted || offline != null,
                ).also {
                    prefetchJob = null
                    prefetchClaimed = null
                    prefetched = null
                    activeSession = null
                }
            }
            if (!state.first) return
            messageEvents.cancel()
            state.prefetchJob?.cancel()
            state.prefetchedSession?.let(::cancelSession)
            state.activeSession?.let(::cancelSession)
            messages.close()
            playJob.cancel()
            queueJob.cancel()
            if (state.stopDelegate) delegate.stop()
        }

        private fun finishOfflineOnce() {
            val local = synchronized(lock) {
                if (offlineFinished) return
                offlineFinished = true
                offline
            }
            local?.finish()
        }

        private fun isStopped(): Boolean = synchronized(lock) { superseded || silenced }

        private fun setSilenced() {
            synchronized(lock) { silenced = true }
        }

        // Sets the playback marker atomically with the supersede check, so cancel() either sees
        // playback started (and calls delegate.stop()) or we skip the playback call entirely.
        private fun beginPlayback(): Boolean = synchronized(lock) {
            if (superseded || silenced) {
                false
            } else {
                playbackStarted = true
                true
            }
        }

        private fun setActiveSession(session: MessageSession): Boolean = synchronized(lock) {
            if (superseded) {
                false
            } else {
                activeSession = session
                true
            }
        }

        private fun clearActiveSession(session: MessageSession) {
            synchronized(lock) { if (activeSession === session) activeSession = null }
        }

        private fun cancelSession(session: MessageSession) {
            session.queue.cancel()
            session.job?.cancel()
        }

        private fun notifySpeechStart(recordTtfa: Boolean = true) {
            if (synchronized(lock) { superseded }) return
            if (recordTtfa) recordReplyTtfa()
            val listener = speechStartListener ?: return
            runCatching { listener() }
                .onFailure { Log.w(TAG, "speech start listener failed: ${it.javaClass.simpleName}") }
        }

        /**
         * Records the reply's TTFA once, when its first online audio was written (T4, called from
         * the first [notifySpeechStart]). A reply that never received a chunk or whose first
         * audio came from the local fallback records nothing. A phrase-cache-hit first chunk is
         * logged but kept out of [latencyStats], whose percentiles compare live provider latency.
         * Single `speak()` logs nothing; previews log `preview_ttfa` and never touch stats.
         */
        private fun recordReplyTtfa() {
            if (ttfaMode == TtfaMode.NONE) return
            val start = replyStartNs.get()
            val chunk = firstChunkNs.get()
            if (start <= 0L || chunk <= 0L) return
            if (!ttfaRecorded.compareAndSet(false, true)) return
            val bound = activeBound ?: return
            val nowNs = System.nanoTime()
            val firstChunkMs = (chunk - start) / 1_000_000
            val ttfaMs = (nowNs - start) / 1_000_000
            if (ttfaMode == TtfaMode.PREVIEW) {
                Log.i(TAG, "preview_ttfa source=${bound.backendId} first_chunk_ms=$firstChunkMs ttfa_ms=$ttfaMs")
                return
            }
            // Backends with no identity still keep a source-scoped key so their samples never merge.
            val identity = bound.identity?.takeIf { it.isNotBlank() } ?: "${bound.backendId}|-"
            Log.i(TAG, "ttfa source=${bound.backendId} identity=$identity first_chunk_ms=$firstChunkMs reply_ttfa_ms=$ttfaMs")
            if (!firstChunkFromCache.get()) latencyStats?.record(identity, firstChunkMs, ttfaMs)
        }

        private fun markFirstChunk(atNs: Long, fromCache: Boolean) {
            if (firstChunkNs.compareAndSet(0L, atNs)) firstChunkFromCache.set(fromCache)
        }

        /** Adopts a prefetched session's first chunk only when it becomes the active message. */
        private fun adoptFirstChunk(session: MessageSession) {
            if (firstChunkNs.get() != 0L) return
            val atNs = session.firstChunkAtNs.get()
            if (atNs != 0L) markFirstChunk(atNs, fromCache = false)
        }

        private fun notifyMessageStart(id: Int) {
            if (mode != QueueMode.REPLY) return
            if (synchronized(lock) { superseded }) return
            playingMessageId = id
            messageEvents.messageStarted(id) { synchronized(lock) { !superseded } }
        }

        private fun notifyMessageEnd(id: Int) {
            if (mode != QueueMode.REPLY) return
            if (synchronized(lock) { superseded }) return
            if (playingMessageId == id) playingMessageId = -1
            messageEvents.messageEnded(id) { synchronized(lock) { !superseded } }
        }

        private fun notifyMessageFailed(id: Int) {
            if (mode != QueueMode.REPLY) return
            messageEvents.messageFailed(id) { synchronized(lock) { !superseded } }
        }

        private fun finishMessageAudio() {
            if (mode != QueueMode.REPLY) return
            if (synchronized(lock) { superseded }) return
            val currentId = playingMessageId
            if (currentId >= 0) notifyMessageEnd(currentId)
            messageEvents.drained { synchronized(lock) { !superseded } }
        }

        private fun handoffMessageId(offlineId: Int): Int? =
            synchronized(handoffLock) { handoffMessageIds.getOrNull(offlineId) }

        private fun reportOnlineFailure(backendId: String, cause: Throwable?, outcome: OnlineTtsFailureOutcome) {
            if (synchronized(lock) { superseded }) return
            if (!reported.compareAndSet(false, true)) return
            this@TtsRouter.reportOnlineFailure(backendId, cause, outcome)
        }

        /** Renders the pause between two output messages as silence in the shared track and returns
         *  the playback result (false = dead route, caller silences the reply). Using the streaming
         *  playback path makes the call block until the silence drained. */
        private fun insertInterMessagePause(rate: Int): Boolean {
            val frames = (rate.toLong() * TtsEngine.INTER_MESSAGE_PAUSE_MS / 1000L).toInt()
            if (frames <= 0) return true
            val silence = LinkedBlockingQueue<FloatArray>()
            silence.put(FloatArray(frames))
            silence.put(END_OF_STREAM)
            if (!beginPlayback()) return false
            val played = delegate.playPcmStream(silence, rate)
            Log.i(TAG, "inter-message pause: ms=${TtsEngine.INTER_MESSAGE_PAUSE_MS} played=$played")
            return played
        }

        @Suppress("CyclomaticComplexMethod") // message loop: bind, pause, play, next
        private suspend fun playReply() {
            val first = messages.receiveCatching().getOrNull() ?: return
            val gender = selectedGender()
            val bound = bindOrFallback(gender, first) ?: return
            activeBound = bound
            val reply = BoundReply(bound, gender)
            var pending: Prefetched? = resolveMessage(bound, gender, first)
            var isFirst = true
            var lastRate = 0
            while (pending != null) {
                val item = pending
                if (!isFirst && mode == QueueMode.REPLY && !pauseBeforeMessage(item, lastRate)) return
                isFirst = false
                val outcome = playMessage(reply, item)
                if (outcome !is MessageOutcome.Played) return
                lastRate = outcome.rate
                pending = if (isStopped()) null else nextMessage(bound, gender)
            }
        }

        /** Renders the reply-mode pause before [item] and returns false when the pause failed or
         *  speech stopped; the route is then silenced (unless already stopped) and any prefetched
         *  session cancelled. */
        private suspend fun pauseBeforeMessage(item: Prefetched, lastRate: Int): Boolean {
            if (insertInterMessagePause(lastRate) && !isStopped()) return true
            if (!isStopped()) setSilenced()
            item.session?.let(::cancelSession)
            return false
        }

        @Suppress("TooGenericExceptionCaught") // a bind failure is the first unheard failure
        private suspend fun bindOrFallback(gender: TtsGender, first: QueuedMessage): BoundSpeech? =
            try {
                backend.bind(gender)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                fallbackToLocal(e, bound = null, startMessage = first)
                null
            }

        private suspend fun playMessage(reply: BoundReply, item: Prefetched): MessageOutcome {
            val recording = item.message.recording
            if (recording != null) return playRecording(item.message.messageId, recording)
            if (item.cached != null) return playCached(reply, item)
            return if (reply.bound.capabilities == null) playUnary(reply, item.message) else playStreaming(reply, item)
        }

        /** A recording that fails is reported and the reply goes on with its next message. */
        private suspend fun playRecording(messageId: Int, recording: VoiceRecording): MessageOutcome {
            currentCoroutineContext().ensureActive()
            if (!beginPlayback()) return MessageOutcome.Terminal
            // cancel() marks the queue before it stops the delegate, so a stop from here on is not lost.
            val result = delegate.playRecordingIfWanted(recording, isWanted = { !isStopped() }) {
                notifySpeechStart(recordTtfa = false)
                notifyMessageStart(messageId)
            }
            if (isStopped()) return MessageOutcome.Terminal
            if (result == RecordingPlayback.PLAYED) notifyMessageEnd(messageId) else notifyMessageFailed(messageId)
            // Rate 0: the recording's track has another rate, so no pause is rendered after it.
            return MessageOutcome.Played(rate = 0)
        }

        private suspend fun playCached(reply: BoundReply, item: Prefetched): MessageOutcome {
            val pcm = item.cached ?: return MessageOutcome.Terminal
            val bound = reply.bound
            val message = item.message
            currentCoroutineContext().ensureActive()
            if (isStopped()) return MessageOutcome.Terminal
            if (bound.capabilities != null) startPrefetch(bound, reply.gender)
            if (!beginPlayback()) return MessageOutcome.Terminal
            markFirstChunk(System.nanoTime(), fromCache = true)
            val played = delegate.playPcm(pcm.samples, pcm.sampleRate) {
                notifySpeechStart()
                notifyMessageStart(message.messageId)
            }
            if (!played) {
                setSilenced()
                notifyMessageEnd(message.messageId)
                dropPrefetch()
                return MessageOutcome.Terminal
            }
            if (isStopped()) return MessageOutcome.Terminal
            delegate.awaitPlaybackDrained()
            if (isStopped()) return MessageOutcome.Terminal
            notifyMessageEnd(message.messageId)
            return MessageOutcome.Played(pcm.sampleRate)
        }

        private suspend fun playUnary(reply: BoundReply, message: QueuedMessage): MessageOutcome {
            val first = unaryAttempt(reply.bound, reply.gender, message)
            return retryThenOutcome(reply, message, first) { unaryAttempt(reply.bound, reply.gender, message) }
        }

        @Suppress("TooGenericExceptionCaught") // backend synthesis failures become attempt failures
        private suspend fun unaryAttempt(bound: BoundSpeech, gender: TtsGender, message: QueuedMessage): AttemptOutcome {
            currentCoroutineContext().ensureActive()
            if (isStopped()) return AttemptOutcome.Stopped
            val startedNs = System.nanoTime()
            val pcm = try {
                attemptWithTimeout(bound) { bound.synthesize(message.text) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val failedMs = elapsedMs(startedNs)
                traceTts(bound, "synth", false, failedMs, failedMs)
                return AttemptOutcome.Unheard(e)
            }
            val tookMs = elapsedMs(startedNs)
            traceTts(bound, "synth", true, tookMs, tookMs)
            if (pcm.samples.isEmpty()) {
                return AttemptOutcome.Unheard(IOException("${bound.backendId} TTS: synthesis ended without audio"))
            }
            currentCoroutineContext().ensureActive()
            if (isStopped()) return AttemptOutcome.Stopped
            if (!beginPlayback()) return AttemptOutcome.Stopped
            markFirstChunk(System.nanoTime(), fromCache = false)
            val played = delegate.playPcm(pcm.samples, pcm.sampleRate) {
                notifySpeechStart()
                notifyMessageStart(message.messageId)
            }
            if (!played) {
                setSilenced()
                notifyMessageEnd(message.messageId)
                return AttemptOutcome.Stopped
            }
            if (isStopped()) return AttemptOutcome.Stopped
            delegate.awaitPlaybackDrained()
            if (isStopped()) return AttemptOutcome.Stopped
            cachePhraseIfEligible(bound, gender, message.text, pcm)
            notifyMessageEnd(message.messageId)
            return AttemptOutcome.Continue(pcm.sampleRate)
        }

        private suspend fun playStreaming(reply: BoundReply, item: Prefetched): MessageOutcome {
            val first = streamingFirstAttempt(reply, item)
            return retryThenOutcome(reply, item.message, first) { streamingFreshAttempt(reply, item.message) }
        }

        private suspend fun streamingFirstAttempt(reply: BoundReply, item: Prefetched): AttemptOutcome {
            item.failure?.let { return AttemptOutcome.Unheard(it) }
            val session = item.session ?: return streamingFreshAttempt(reply, item.message)
            if (!sessionFailedBeforeActivation(session)) return streamingAttempt(reply, item.message, session)
            val cause = sessionFailureCause(session, reply.bound)
            cancelSession(session)
            return AttemptOutcome.Unheard(cause)
        }

        private suspend fun streamingFreshAttempt(reply: BoundReply, message: QueuedMessage): AttemptOutcome {
            val bound = reply.bound
            val capabilities = bound.capabilities
            val rate = capabilities?.sampleRate ?: 0
            if (rate <= 0) return AttemptOutcome.Unheard(IOException("${bound.backendId} TTS: invalid sample rate $rate"))
            return streamingAttempt(reply, message, startStreamSession(message, bound, rate))
        }

        private suspend fun retryThenOutcome(
            reply: BoundReply,
            message: QueuedMessage,
            first: AttemptOutcome,
            retry: suspend () -> AttemptOutcome,
        ): MessageOutcome {
            var outcome = first
            if (outcome is AttemptOutcome.Unheard) {
                if (hasGoogleSetupCause(outcome.cause)) {
                    fallbackToLocal(outcome.cause, reply.bound, message)
                    return MessageOutcome.Terminal
                }
                delay(RETRY_BACKOFF_MS)
                currentCoroutineContext().ensureActive()
                if (isStopped()) return MessageOutcome.Terminal
                outcome = retry()
                if (outcome is AttemptOutcome.Unheard) {
                    fallbackToLocal(outcome.cause, reply.bound, message)
                    return MessageOutcome.Terminal
                }
            }
            return when (outcome) {
                is AttemptOutcome.Continue -> MessageOutcome.Played(outcome.rate)
                else -> MessageOutcome.Terminal
            }
        }

        // Any failure path records session.failure (backend errors, bad chunk header, first-chunk
        // timeout), so a set failure or timeout flag means the prefetched attempt ended unheard.
        private fun sessionFailedBeforeActivation(session: MessageSession): Boolean =
            session.timedOut.get() || session.failure.get() != null

        private fun sessionFailureCause(session: MessageSession, bound: BoundSpeech): Throwable {
            session.failure.get()?.let { return it }
            if (session.timedOut.get()) return firstChunkDeadline(bound)
            return IOException("${bound.backendId} TTS: stream failed before playback")
        }

        private fun startStreamSession(message: QueuedMessage, bound: BoundSpeech, rate: Int): MessageSession {
            val session = MessageSession(message, PcmChunkQueue(), rate)
            val cachable = message.text.length <= PHRASE_CACHE_MAX_CHARS &&
                !PhoneContentPolicy.isSensitivePhrase(message.text)
            session.keep = if (cachable) mutableListOf() else null
            val producer = queueScope.launch(start = CoroutineStart.LAZY) { runSession(session, bound) }
            session.job = producer
            // First audio is what the driver waits for: an attempt that never produces a chunk is
            // abandoned after the deadline and retried. A fresh watchdog is started per attempt.
            val watchdog = queueScope.launch(start = CoroutineStart.LAZY) {
                delay(deadlineMs(bound))
                armFirstChunkDeadline(session, bound, producer)
            }
            producer.invokeOnCompletion { watchdog.cancel() }
            producer.start()
            watchdog.start()
            return session
        }

        private fun armFirstChunkDeadline(session: MessageSession, bound: BoundSpeech, producer: Job) {
            // The deadline decision and first-chunk acceptance share [MessageSession.chunkLock], so
            // exactly one of them wins: an accepted first chunk can never be timed out afterwards.
            val expired = synchronized(session.chunkLock) {
                if (session.firstChunkAtNs.get() != 0L) {
                    false
                } else {
                    session.timedOut.set(true)
                    session.failure.compareAndSet(null, firstChunkDeadline(bound))
                    true
                }
            }
            if (expired) producer.cancel(CancellationException("first chunk deadline"))
        }

        @Suppress("TooGenericExceptionCaught") // backend exceptions become a session failure
        private suspend fun runSession(session: MessageSession, bound: BoundSpeech) {
            var completed: Boolean? = null
            try {
                session.queue.produce(
                    onChunk = { chunk ->
                        recordingFailure(session) { guardChunk(session, bound, chunk) }
                    },
                ) { sink ->
                    recordingFailure(session) {
                        bound.synthesizeStream(SpeechRequest(session.message.text, session.message.messageId), sink)
                    }
                }
                session.outcome.complete(null)
                completed = true
            } catch (e: CancellationException) {
                onSessionCancelled(session, bound)
                throw e
            } catch (e: Throwable) {
                val failure = session.failure.get() ?: e.also { session.failure.compareAndSet(null, it) }
                session.outcome.complete(failure)
                completed = false
            } finally {
                // Router-initiated cancellation (supersede, stop, fallback, pause failure) is not a
                // provider failure: trace only completed streams and real failures/timeouts.
                val failed = session.failure.get() != null || session.timedOut.get()
                if (completed != null || failed) {
                    traceSession(bound, session, ok = completed == true && !failed)
                }
            }
        }

        /** Runs [block] for [session], recording the first thrown failure as the session cause
         *  before rethrowing it; cancellation propagates without touching [MessageSession.failure]. */
        @Suppress("TooGenericExceptionCaught") // the recorded cause is the session failure
        private suspend fun recordingFailure(session: MessageSession, block: suspend () -> Unit) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                session.failure.compareAndSet(null, e)
                throw e
            }
        }

        private fun guardChunk(session: MessageSession, bound: BoundSpeech, chunk: SpeechChunk) {
            if (chunk.messageId != session.message.messageId || chunk.sampleRate != session.rate) {
                throw IOException(
                    "${bound.backendId} TTS: bad chunk header " +
                        "(message=${chunk.messageId} rate=${chunk.sampleRate}, " +
                        "expected message=${session.message.messageId} rate=${session.rate})",
                )
            }
            // Once the first-chunk deadline expired no chunk is admitted, so a late chunk can never
            // turn a timed-out session into a heard (PARTIAL) one.
            val accepted = synchronized(session.chunkLock) {
                if (session.timedOut.get()) {
                    false
                } else {
                    session.firstChunkAtNs.compareAndSet(0L, System.nanoTime())
                    true
                }
            }
            if (!accepted) throw CancellationException("first chunk deadline")
            session.keep?.add(chunk.samples)
        }

        private fun onSessionCancelled(session: MessageSession, bound: BoundSpeech) {
            if (session.timedOut.get()) {
                val failure = session.failure.get() ?: firstChunkDeadline(bound)
                session.failure.compareAndSet(null, failure)
                session.outcome.complete(failure)
                return
            }
            // Router cleanup (supersede, stop, fallback, abort): no reportable failure, and the
            // deferred is finished without a CancellationException so no waiter misreads cleanup.
            session.outcome.complete(null)
        }

        private fun traceSession(bound: BoundSpeech, session: MessageSession, ok: Boolean) {
            val totalMs = elapsedMs(session.startedNs)
            val firstAt = session.firstChunkAtNs.get()
            val firstAudioMs = if (firstAt > 0L) minOf((firstAt - session.startedNs) / 1_000_000, totalMs) else totalMs
            traceTts(bound, "stream", ok, firstAudioMs, totalMs)
        }

        private suspend fun streamingAttempt(reply: BoundReply, message: QueuedMessage, session: MessageSession): AttemptOutcome {
            currentCoroutineContext().ensureActive()
            if (isStopped()) return AttemptOutcome.Stopped
            val bound = reply.bound
            if (session.rate <= 0) {
                cancelSession(session)
                return AttemptOutcome.Unheard(IOException("${bound.backendId} TTS: invalid sample rate ${session.rate}"))
            }
            if (!setActiveSession(session)) {
                cancelSession(session)
                return AttemptOutcome.Stopped
            }
            adoptFirstChunk(session)
            val watcher = queueScope.launch { watchSession(session, bound, reply.gender) }
            val progress = streamProgress(session, message)
            var played = false
            var heard = false
            var failure: Throwable? = null
            var timedOut = false
            try {
                if (beginPlayback()) played = delegate.playPcmStream(session.queue.chunks, session.rate, progress)
            } finally {
                heard = session.heard.get()
                failure = session.failure.get()
                timedOut = session.timedOut.get()
                watcher.cancel()
                clearActiveSession(session)
                // The pump has no view of the producer: cancelling both drops buffered chunks and
                // unblocks a producer parked in HTTP read (per OnlineTtsBackend's session flow).
                cancelSession(session)
            }
            if (isStopped()) return AttemptOutcome.Stopped
            val cause = failure ?: if (timedOut) firstChunkDeadline(bound) else null
            return classifyStream(bound, reply.gender, message, session, PlaybackProbe(played, heard, cause))
        }

        private fun streamProgress(session: MessageSession, message: QueuedMessage): StreamProgress =
            object : StreamProgress {
                override fun onFramesWritten(frames: Long) {
                    if (frames <= 0) return
                    if (session.heard.compareAndSet(false, true)) {
                        adoptFirstChunk(session)
                        notifySpeechStart()
                        notifyMessageStart(message.messageId)
                    }
                }

                override fun onPlaybackSettled(frames: Long) = Unit
            }

        // Watches the active session: a failure cancels the queue and the producer at once so
        // buffered chunks do not keep playing; success starts the next message's prefetch.
        private suspend fun watchSession(session: MessageSession, bound: BoundSpeech, gender: TtsGender) {
            val result = session.outcome.await()
            if (result != null) {
                session.queue.cancel()
                session.job?.cancel()
            } else {
                startPrefetch(bound, gender)
            }
        }

        private fun classifyStream(
            bound: BoundSpeech,
            gender: TtsGender,
            message: QueuedMessage,
            session: MessageSession,
            probe: PlaybackProbe,
        ): AttemptOutcome {
            val rate = session.rate
            val played = probe.played
            val heard = probe.heard
            val failure = probe.failure
            if (!played && !heard) {
                // Zero-delivery: the pump stalled/ended before any frame (also the UNARY_MS ==
                // STREAM_STALL_MS race) -- a retryable attempt failure, never a playback refusal.
                val cause = failure ?: IOException("${bound.backendId} TTS: playback pump ended before first audio")
                return AttemptOutcome.Unheard(cause)
            }
            if (failure != null) return classifyFailureAfterStart(bound, message, rate, heard, failure)
            if (!heard) {
                return AttemptOutcome.Unheard(IOException("${bound.backendId} TTS: playback ended without audio"))
            }
            if (!played) {
                // Playback refusal after heard audio: silence the rest, no report, no fallback.
                setSilenced()
                notifyMessageEnd(message.messageId)
                dropPrefetch()
                return AttemptOutcome.Stopped
            }
            notifyMessageEnd(message.messageId)
            cacheStreamed(session, bound, gender, message)
            startPrefetch(bound, gender)
            return AttemptOutcome.Continue(rate)
        }

        private fun classifyFailureAfterStart(
            bound: BoundSpeech,
            message: QueuedMessage,
            rate: Int,
            heard: Boolean,
            failure: Throwable,
        ): AttemptOutcome {
            if (!heard) return AttemptOutcome.Unheard(failure)
            // Heard mid-stream failure: the buffered remainder was dropped by the watcher and
            // already-written audio drained; report PARTIAL once and continue with the next
            // message independently (never retry, resume, repeat or hand this message to local).
            reportOnlineFailure(bound.backendId, failure, OnlineTtsFailureOutcome.PARTIAL)
            notifyMessageEnd(message.messageId)
            return AttemptOutcome.Continue(rate)
        }

        private fun cacheStreamed(session: MessageSession, bound: BoundSpeech, gender: TtsGender, message: QueuedMessage) {
            if (!persistPhrases || session.failure.get() != null || message.text.length > PHRASE_CACHE_MAX_CHARS) return
            if (PhoneContentPolicy.isSensitivePhrase(message.text)) return
            val kept = session.keep?.toList()?.takeIf { it.isNotEmpty() } ?: return
            val merged = mergeChunks(kept)
            if (merged.isEmpty()) return
            cachePhrase(phraseKey(bound, gender, message.text), TtsPcm(merged, session.rate))
        }

        private fun cachePhraseIfEligible(bound: BoundSpeech, gender: TtsGender, text: String, pcm: TtsPcm) {
            if (!persistPhrases || text.length > PHRASE_CACHE_MAX_CHARS || pcm.samples.isEmpty()) return
            if (PhoneContentPolicy.isSensitivePhrase(text)) return
            cachePhrase(phraseKey(bound, gender, text), pcm)
        }

        private fun resolveMessage(bound: BoundSpeech, gender: TtsGender, message: QueuedMessage): Prefetched {
            if (message.recording != null) return Prefetched(message, null, null)
            val cached = if (persistPhrases) cachedPcm(phraseKey(bound, gender, message.text)) else null
            if (cached != null) {
                Log.i(TAG, "online message cached: backend=${bound.backendId} chars=${message.text.length} tier=${cached.tier}")
                return Prefetched(message, null, cached.pcm)
            }
            val capabilities = bound.capabilities ?: return Prefetched(message, null, null)
            val rate = capabilities.sampleRate
            if (rate <= 0) {
                return Prefetched(message, null, null, IOException("${bound.backendId} TTS: invalid sample rate $rate"))
            }
            return Prefetched(message, startStreamSession(message, bound, rate), null)
        }

        // Prefetch: after the current producer completed successfully (or the current message was
        // a cache hit) the next message's request runs ahead while playback continues; its chunks
        // fill at most PcmChunkQueue.MAX_BUFFERED_CHUNKS, then the producer suspends.
        private fun startPrefetch(bound: BoundSpeech, gender: TtsGender) {
            if (mode != QueueMode.REPLY || bound.capabilities == null) return
            val job = queueScope.launch(start = CoroutineStart.LAZY) { runPrefetch(bound, gender) }
            val started = synchronized(lock) {
                val blocked = superseded || silenced || fallingBack ||
                    prefetchJob != null || prefetched != null || prefetchClaimed != null
                if (blocked) {
                    false
                } else {
                    prefetchJob = job
                    true
                }
            }
            if (started) job.start() else job.cancel()
        }

        private suspend fun runPrefetch(bound: BoundSpeech, gender: TtsGender) {
            val message = messages.receiveCatching().getOrNull() ?: return
            // Always expose a received message through [prefetchClaimed] so a fallback that races
            // this job collects it and hands it to the local voice instead of losing it.
            synchronized(lock) {
                if (superseded) return
                prefetchClaimed = message
            }
            val result = resolveMessage(bound, gender, message)
            val stored = synchronized(lock) {
                if (superseded || silenced || fallingBack) {
                    false
                } else {
                    prefetched = result
                    true
                }
            }
            if (!stored) result.session?.let(::cancelSession)
        }

        private suspend fun nextMessage(bound: BoundSpeech, gender: TtsGender): Prefetched? {
            val job = synchronized(lock) { prefetchJob.also { prefetchJob = null } }
            if (job != null) job.join()
            val ready = synchronized(lock) {
                val result = prefetched
                val claimed = prefetchClaimed
                prefetched = null
                prefetchClaimed = null
                result ?: claimed?.let { Prefetched(it, null, null) }
            }
            if (ready != null) return ready
            val message = messages.receiveCatching().getOrNull() ?: return null
            return resolveMessage(bound, gender, message)
        }

        private fun dropPrefetch() {
            val state = synchronized(lock) {
                val job = prefetchJob
                val result = prefetched
                prefetchJob = null
                prefetchClaimed = null
                prefetched = null
                job to result
            }
            state.first?.cancel()
            state.second?.session?.let(::cancelSession)
        }

        /** Cancels the prefetch job and drops its session, returning the queued message it claimed
         *  (if any) so the local fallback can speak it whole. */
        private suspend fun cancelPrefetchCollectMessage(): QueuedMessage? {
            val job = synchronized(lock) { prefetchJob.also { prefetchJob = null } }
            job?.cancelAndJoin()
            val state = synchronized(lock) {
                val result = prefetched
                val claimed = prefetchClaimed
                prefetched = null
                prefetchClaimed = null
                result to claimed
            }
            val (result, claimed) = state
            result?.session?.let(::cancelSession)
            return result?.message ?: claimed
        }

        /** Hands the rest of the reply to the local voice whole: the failed message, any prefetched
         *  message and every later message, preserving message boundaries with `endMessage()`. */
        @Suppress("CyclomaticComplexMethod") // mode split + local availability + hand-off loop
        private suspend fun fallbackToLocal(cause: Throwable, bound: BoundSpeech?, startMessage: QueuedMessage) {
            // Close the prefetch door before draining it: a late watcher success must not start a
            // prefetch that would steal a channel message from the local hand-off below.
            synchronized(lock) { fallingBack = true }
            val prefetchedMessage = cancelPrefetchCollectMessage()
            synchronized(lock) { activeSession }?.let { session ->
                clearActiveSession(session)
                cancelSession(session)
            }
            if (mode != QueueMode.REPLY) {
                fallbackSingle(startMessage, cause, bound)
                return
            }
            val backendId = bound?.backendId ?: backend.id
            if (synchronized(lock) { superseded }) return
            val candidate = if (delegate.isReady()) delegate.startQueue() else null
            if (candidate == null) {
                if (synchronized(lock) { !superseded }) {
                    reportOnlineFailure(backendId, cause, OnlineTtsFailureOutcome.SILENT)
                }
                return
            }
            val registered = synchronized(lock) {
                if (superseded) {
                    false
                } else {
                    offline = candidate
                    true
                }
            }
            if (!registered) {
                // Superseded while the local queue was being created: release it, no report.
                candidate.finish()
                return
            }
            val local = candidate
            local.setSpeechStartListener { notifySpeechStart(recordTtfa = false) }
            local.setMessageListener(offlineMessageListener)
            val handed = mutableSetOf<Int>()
            var handOffCount = 0
            fun handOff(message: QueuedMessage) {
                if (!handed.add(message.messageId)) return
                synchronized(handoffLock) { handoffMessageIds += message.messageId }
                if (handOffCount > 0) local.endMessage()
                val recording = message.recording
                if (recording != null) local.enqueueRecording(recording) else local.enqueue(message.text)
                handOffCount++
            }
            handOff(startMessage)
            if (prefetchedMessage != null) handOff(prefetchedMessage)
            if (synchronized(lock) { !superseded }) {
                reportOnlineFailure(backendId, cause, OnlineTtsFailureOutcome.LOCAL)
            }
            for (message in messages) {
                if (synchronized(lock) { superseded }) return
                handOff(message)
            }
            finishOfflineOnce()
        }

        // Single speak/preview fallback speaks the whole message through the delegate directly. The
        // drain keeps the FIFO single chain from starting the next utterance over this one.
        private suspend fun fallbackSingle(message: QueuedMessage, cause: Throwable, bound: BoundSpeech?) {
            val backendId = bound?.backendId ?: backend.id
            if (!beginPlayback()) return
            val spoken = if (mode == QueueMode.PREVIEW) {
                delegate.speak(message.text)
            } else {
                delegate.speak(message.text, singleAudioStarted)
            }
            if (synchronized(lock) { superseded }) return
            reportOnlineFailure(
                backendId, cause,
                if (spoken) OnlineTtsFailureOutcome.LOCAL else OnlineTtsFailureOutcome.SILENT,
            )
            if (spoken) delegate.awaitPlaybackDrained()
        }
    }

    companion object {
        private const val TAG = "TtsRouter"
        const val OFFLINE = "offline"

        // TtsEngine.playPcmStream's end-of-stream marker.
        private val END_OF_STREAM = FloatArray(0)

        // One same-provider retry after an unheard failure waits this long (cancellable).
        private const val RETRY_BACKOFF_MS = 150L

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

        // Bump when a privacy change makes previously persisted phrases unsafe: older builds
        // cached names and message text on disk (D-9, HAR-15).
        internal const val PHRASE_CACHE_VERSION = 2
        // The longest persona phrase is 37 chars; agent replies are longer (median 59).
        internal const val PHRASE_CACHE_MAX_CHARS = 40
        // Three persona pools of ~13 phrases fit with room for both genders of one pool.
        internal const val PHRASE_CACHE_ENTRIES = 48
        // Part of every phrase key: bump when the stored format or the synthesis request changes
        // so phrases persisted by an older build are never replayed.
        // v2: file header gained a CRC32 check, see PhraseDiskCache.
        // v3: a take is frozen once cached; re-roll every phrase after the filler text change.
        // v4: clause streaming and provider model selection change the request; stale audio off.
        // v5: one full-message request per output message, keyed by the bound speech identity.
        private const val PHRASE_FORMAT = 5
        private const val TIER_MEMORY = "memory"
        private const val TIER_DISK = "disk"
    }
}

/**
 * One sealed output message: the full sanitized text sent in ONE online request, or a
 * [recording] (with blank [text]) that is only played and costs no request.
 */
private data class QueuedMessage(val messageId: Int, val text: String, val recording: VoiceRecording? = null)

private enum class QueueMode { REPLY, SINGLE, PREVIEW }

private enum class TtfaMode { NONE, PREVIEW, REPLY }

/** Mutable state of one streamed whole-message attempt; [outcome] completes with null on success
 *  or the failure cause (never a CancellationException for router-cancelled cleanup). */
private class MessageSession(
    val message: QueuedMessage,
    val queue: PcmChunkQueue,
    val rate: Int,
) {
    val startedNs: Long = System.nanoTime()
    val outcome: CompletableDeferred<Throwable?> = CompletableDeferred()
    var job: Job? = null
    val firstChunkAtNs = AtomicLong(0L)
    /** Serializes first-chunk acceptance ([OnlineSpeechQueue.guardChunk]) with the deadline firing. */
    val chunkLock = Any()
    val heard = AtomicBoolean(false)
    val failure = AtomicReference<Throwable?>(null)
    val timedOut = AtomicBoolean(false)
    /** Chunks kept for the phrase cache; only allocated for messages up to the cache length cap. */
    var keep: MutableList<FloatArray>? = null
}

/** A message ready to play: a phrase-cache hit, a running streamed session, or a failure to
 *  resolve it (invalid sample rate). */
private class Prefetched(
    val message: QueuedMessage,
    val session: MessageSession?,
    val cached: TtsPcm?,
    val failure: Throwable? = null,
)

private sealed interface AttemptOutcome {
    data class Continue(val rate: Int) : AttemptOutcome
    data class Unheard(val cause: Throwable) : AttemptOutcome
    data object Stopped : AttemptOutcome
}

/** Snapshot of what one streaming attempt's playback pump reported: frames heard, pump result
 *  and the session failure observed before cleanup. */
private class PlaybackProbe(
    val played: Boolean,
    val heard: Boolean,
    val failure: Throwable?,
)

private sealed interface MessageOutcome {
    data class Played(val rate: Int) : MessageOutcome
    data object Terminal : MessageOutcome
}
