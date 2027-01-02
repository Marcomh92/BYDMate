package com.bydmate.app.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.diagnostics.AudioMonitor
import com.bydmate.app.platform.LegacyHeadUnit
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** JNI-shape-pinned callback: sherpa-onnx native code looks up
 *  invoke([F)Ljava/lang/Integer; via GetMethodID on this exact class. A Kotlin
 *  lambda gets D8-desugared to a synthetic class WITHOUT the typed bridge in
 *  release builds -> NoSuchMethodError inside JNI -> SIGABRT (field crash
 *  2026-07-03). Do not convert back to a lambda. */
internal class TtsSamplesCallback(
    private val onSamples: (FloatArray) -> Int,
) : Function1<FloatArray, Int> {
    override fun invoke(samples: FloatArray): Int = onSamples(samples)
}

/**
 * Playback-timeline message events for the offline queue.
 *
 * The queue writes sentences ahead of playback into the track's look-ahead buffer, so write time
 * is not audible time. The worker records each message's [Window] as track frame positions plus
 * the wall-clock floor predicted for those frames; a daemon watcher peeks at the track head and
 * reports start once playback reaches the message's first frame and end once it reaches the last
 * frame recorded before the boundary's pause silence. When the head stalls, the predicted floor
 * is the fallback. [finish] closes the timeline after the queue drained and, when a watcher thread
 * exists, waits (bounded) for the watcher to flush remaining events and drained; without one it
 * flushes synchronously. A superseded queue ([isCurrent] false) delivers nothing further.
 * Listeners run under [pumpLock], never under [lock].
 *
 * The constructor defaults keep production behaviour unchanged (Android elapsed clock, Android
 * track head, background watcher). Deterministic tests inject a virtual clock and a fake track's
 * head reader with [backgroundWatcher] false, drive [onAudioWritten]/[onMessageBoundary], advance
 * their clock and head, call [pumpOnce] to deliver due events, and [finish] flushes the rest
 * synchronously on the caller thread. [trackHead] must accept every handle type stored in
 * [AudioWrite.track] (production stores the `AudioTrack`, tests a fake track object); a cast
 * failure or thrown read degrades to the stalled-head wall-clock floor instead of failing the poll.
 */
internal class MessageAudioTimeline(
    private val events: SpeechMessageEvents,
    private val isCurrent: () -> Boolean,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val trackHead: (Any) -> Long = {
        (it as AudioTrack).playbackHeadPosition.toLong() and 0xFFFFFFFFL
    },
    private val backgroundWatcher: Boolean = true,
) {
    private class Window(val id: Int, val track: Any, val startFrame: Long, val startAtMs: Long) {
        var endFrame: Long = startFrame
        var endAtMs: Long = startAtMs
        var finalized: Boolean = false
        var startEmitted: Boolean = false
        var endEmitted: Boolean = false
    }

    private class Emission(val id: Int, val start: Boolean)

    private class Batch(val emissions: List<Emission>, val closing: Boolean)

    /** Track head + timing inputs shared by one due-window scan pass. */
    private class Scan(
        val activeTrack: Any?,
        val head: Long,
        val stalled: Boolean,
        val flushAll: Boolean,
        val now: Long,
    )

    /** One audible write's track positions and predicted audible floors. [track] is an identity
     *  handle; its current head is read through the timeline's head reader. */
    class AudioWrite(
        val track: Any,
        val framesBefore: Long,
        val startFloorMs: Long,
        val written: Int,
        val floorAfterMs: Long,
    )

    private val lock = Any()
    // Serializes [pumpOnce]: acquired before [lock] (never the reverse) and held while listeners
    // run, so concurrent pumpers cannot collect batches out of delivery order.
    private val pumpLock = Any()
    private val windows = mutableListOf<Window>()
    private var active: Window? = null
    private var closed = false
    private var watcher: Thread? = null
    // Poller-only head tracking, guarded by [lock]; updated by pumpOnce from the watcher or a
    // synchronous finish/test caller.
    private var lastTrack: Any? = null
    private var lastHead = -1L
    private var lastHeadAdvanceMs = 0L

    /** Records [write]'s audible frames for message [messageId]; [AudioWrite.startFloorMs] is
     *  the audible floor its first frame starts at and [AudioWrite.floorAfterMs] the floor at
     *  which its last frame ends. Production: worker thread only; deterministic tests with
     *  [backgroundWatcher] false call it from the single test thread. */
    fun onAudioWritten(messageId: Int, write: AudioWrite) {
        synchronized(lock) {
            val current = active
            val endFrame = write.framesBefore + write.written
            if (current != null && current.id == messageId) {
                current.endFrame = endFrame
                current.endAtMs = write.floorAfterMs
                return
            }
            current?.finalized = true
            val window = Window(messageId, write.track, write.framesBefore, write.startFloorMs)
            window.endFrame = endFrame
            window.endAtMs = write.floorAfterMs
            windows += window
            active = window
            startWatcherLocked()
        }
    }

    /** Finalizes the preceding message before the inter-message pause is written. Production:
     *  worker only; deterministic tests may call it from their test thread. */
    fun onMessageBoundary() {
        synchronized(lock) {
            active?.finalized = true
            active = null
        }
    }

    /** Called after the queue drained: flushes the remaining events and drained, then stops the
     *  watcher. Without a watcher thread (nothing written, or a synchronous test timeline) the
     *  remaining windows are flushed and drained emitted on the caller thread. */
    fun finish() {
        val thread = synchronized(lock) {
            active?.finalized = true
            active = null
            closed = true
            watcher
        }
        if (thread == null) {
            pumpOnce()
            return
        }
        runCatching { thread.join(WATCHER_JOIN_MS) }
    }

    // Caller holds [lock].
    private fun startWatcherLocked() {
        if (!backgroundWatcher || watcher != null) return
        val thread = Thread(Runnable { runWatcher() }, WATCHER_THREAD_NAME)
        thread.isDaemon = true
        watcher = thread
        thread.start()
    }

    private fun runWatcher() {
        try {
            while (isCurrent()) {
                if (pumpOnce()) break
                Thread.sleep(POLL_MS)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Delivers the events due at the current [clockMs] and track head, serialized by [pumpLock]
     *  across callers; listeners run under [pumpLock], never under [lock], and must not call back
     *  into this timeline synchronously. The background watcher calls this every [POLL_MS];
     *  deterministic tests with [backgroundWatcher] false call it from their single test thread
     *  after advancing the fake clock or head. Returns true once the timeline is closed and the
     *  final drained callback was attempted (even if the tracker suppressed delivery because
     *  [isCurrent] is false or no listener is installed). */
    internal fun pumpOnce(): Boolean = synchronized(pumpLock) {
        val batch = synchronized(lock) { collectDueLocked(clockMs()) }
        deliver(batch.emissions)
        if (batch.closing) {
            events.drained(isCurrent)
            true
        } else {
            false
        }
    }

    // Caller holds [lock].
    @Suppress("CyclomaticComplexMethod") // ordered window scan: start then end, stopping at the first pending event
    private fun collectDueLocked(now: Long): Batch {
        val activeTrack = windows.lastOrNull()?.track
        val head = activeTrack?.let {
            runCatching { trackHead(it) }.getOrDefault(-1L)
        } ?: -1L
        if (activeTrack !== lastTrack) {
            lastTrack = activeTrack
            lastHead = head
            lastHeadAdvanceMs = now
        } else if (head > lastHead) {
            lastHead = head
            lastHeadAdvanceMs = now
        }
        val stalled = now - lastHeadAdvanceMs >= HEAD_STALL_MS
        val scan = Scan(activeTrack, head, stalled, closed, now)
        val due = mutableListOf<Emission>()
        for (window in windows) {
            if (!collectWindowDue(window, scan, due)) break
        }
        return Batch(due, scan.flushAll)
    }

    /** Appends the events [window] is due for in order, returning false when the scan must stop
     *  at this window (its start/end is not due yet, or the next message may not be reached).
     *  Caller holds the lock. */
    @Suppress("ReturnCount") // two pending-event exits are the scan contract, not error paths
    private fun collectWindowDue(window: Window, scan: Scan, due: MutableList<Emission>): Boolean {
        val windowHead = if (window.track === scan.activeTrack) scan.head else -1L
        val windowStalled = scan.stalled || window.track !== scan.activeTrack
        if (!window.startEmitted) {
            val startDue = scan.flushAll ||
                dueFor(window.startFrame, window.startAtMs, scan.now, windowStalled, windowHead)
            if (!startDue) return false
            window.startEmitted = true
            due += Emission(window.id, start = true)
        }
        if (!window.finalized && !scan.flushAll) return false
        if (!window.endEmitted) {
            val endDue = scan.flushAll ||
                dueFor(window.endFrame, window.endAtMs, scan.now, windowStalled, windowHead)
            if (!endDue) return false
            window.endEmitted = true
            due += Emission(window.id, start = false)
        }
        return true
    }

    private fun deliver(emissions: List<Emission>) {
        for (emission in emissions) {
            if (emission.start) events.messageStarted(emission.id, isCurrent)
            else events.messageEnded(emission.id, isCurrent)
        }
    }

    private fun dueFor(frame: Long, atMs: Long, now: Long, stalled: Boolean, head: Long): Boolean =
        head >= frame || (stalled && now >= atMs)

    private companion object {
        const val WATCHER_THREAD_NAME = "tts-message-events"
        const val POLL_MS = 20L
        const val HEAD_STALL_MS = 250L
        const val WATCHER_JOIN_MS = 1_000L
    }
}

/** sherpa-onnx piper VITS TTS. All JNI access is confined to this class and
 *  runs on a single worker thread; construction touches no native code.
 *  Streaming: generateWithCallback feeds float PCM chunks into an
 *  AudioTrack (MODE_STREAM) so speech starts before synthesis finishes.
 *  Each speak() supersedes queued/playing speech via a generation counter;
 *  stop() invalidates all pending jobs.
 *
 *  The native model is loaded by the first use that needs it. While [keepModelLoaded] answers
 *  false it is released again [MODEL_IDLE_RELEASE_MS] after its last use, never while a speech
 *  queue is still open; while it answers true (the default) it stays until [reload]. */
@Suppress("LongParameterList", "LargeClass") // injected config lambdas/test seams; one TtsEngine override per member plus JNI-confined playback/route helpers
class SherpaTtsEngine(
    private val modelManager: TtsModelManager,
    private val selectedVoice: () -> TtsVoice = { TtsVoiceCatalog.byId(TtsModelManager.DEFAULT_VOICE_ID) },
    private val rate: () -> Float = { 1.0f },
    private val liveliness: () -> Int = { 33 },
    private val marker: RuStressMarker = RuStressMarker { null },
    private val loadGuard: AsrLoadGuard? = null,
    private val voiceLanguage: () -> VoiceLanguage = { VoiceLanguage.RU },
    // Assistant output gain (0f..1f) and preferred output route, both read at track creation so a
    // settings change (followed by reload()) applies to the next track.
    private val gain: () -> Float = { 1f },
    private val route: () -> AssistantOutputRoute = { AssistantOutputRoute.AUTO },
    // Receives the stream of every track this engine opens (the media policy's source of truth).
    private val speechStream: SpeechStreamRecord? = null,
    private val recordingDecoder: RecordingDecoder = MediaCodecRecordingDecoder(),
    // True while the local voice is the one selected: the model then stays loaded between uses.
    private val keepModelLoaded: () -> Boolean = { true },
    // The output method the driver confirmed for the selected route, read at track creation.
    private val method: () -> AssistantOutputMethod? = { null },
    // False for the output check: only the method's own candidate, so nothing else can be heard.
    private val allowsFallback: Boolean = true,
    // Receives what the framework granted for every created track.
    private val onTrackOpened: (OpenedTrack) -> Unit = {},
    // Engaged while sound plays through a method that uses communication mode.
    private val communicationMode: CommunicationSpeechMode? = null,
    // The saved method also while [method] sets it aside; only read by the audio monitor.
    private val savedMethod: () -> AssistantOutputMethod? = method,
    // For the audio monitor to read the audio mode and stream volumes.
    private val monitorAudio: () -> AudioManager? = { null },
    // Held while sound plays through a method that uses audio focus.
    private val speechFocus: SpeechAudioFocus? = null,
) : TtsEngine {

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "tts-worker") }
    // Only counts down to a model release, which then runs on [worker] like all JNI.
    private val idleTimer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tts-idle-release").apply { isDaemon = true }
    }
    // The pending idle release and the number that tells it apart from a cancelled one that
    // already reached the worker queue. Worker-thread-confined.
    private var pendingRelease: ScheduledFuture<*>? = null
    private var releaseStamp = 0
    // Initial pre-roll of the next online stream, see [nextStreamPrerollMs]. Worker-thread-confined.
    private var streamPrerollMs = STREAM_PREROLL_MS
    @Volatile private var tts: OfflineTts? = null
    @Volatile private var track: AudioTrack? = null
    private val generation = AtomicInteger(0)

    /** The speech queue started last, kept for [reload] to report it dropped. */
    @Volatile private var openQueue: QueuedSpeech? = null

    /** LRU of already-synthesized PCM for the short fixed phrases speak() keeps repeating
     *  (announce keys such as done and not-understood, persona lines): synthesis costs 0.3-0.8 s on DiLink, a hit costs
     *  nothing. Worker-thread-confined like [tts]/[track] -- only speak()/reload() touch it, both
     *  from the single tts worker, so no synchronization is needed. Only speak() caches: queued
     *  sentences of a streamed reply are unique text and would only evict the useful entries. */
    private val pcmCache = object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>): Boolean =
            size > PCM_CACHE_MAX_ENTRIES
    }

    // Cumulative frames written into [track] over its whole lifetime (worker-thread-confined,
    // reset when a fresh track is created). This -- not "head position at write start + own
    // samples" -- is the frame the head must reach for the track to be truly drained: the
    // parked track is reused across replies with up to 8s of earlier sentences still buffered
    // ahead of the head, so a head-relative target lands short by exactly that backlog. The
    // final drain then returned early and pause() parked the track with seconds of unplayed
    // tail (reply cut mid-word, field defect APK 347), which replayed at the start of the
    // NEXT reply; the same short target also let audible() unmute the mic mid-speech.
    private var trackFramesWritten = 0L

    // Generation that created or last claimed [track]. A same-rate track still owned by an
    // older generation that holds unplayed audio must be discarded rather than reused, or its
    // tail replays at the start of the new utterance. Worker-thread-confined like
    // [trackFramesWritten].
    private var trackOwnerGen = 0

    // The output method [track] was opened for. Worker-thread-confined like [trackFramesWritten].
    private var trackMethod: AssistantOutputMethod? = null

    // For the audio monitor, worker-thread-confined: when the first write since the last playback
    // report happened (0 = none), and the frames written and played at that report.
    private var playbackStartedMs = 0L
    private var playbackGen = 0
    private var trackCandidate: RouteCandidate? = null
    private var reportedFrames = 0L
    private var reportedHead = 0L

    init {
        // With the local voice selected the very first reply after app start must not pay the
        // dictionary load (reload() covers voice switches afterwards).
        preloadStressDictionaryAhead()
    }

    // Frame position the currently written audio should reach once fully played, or -1 when
    // nothing is in flight (drained, or never started). audible() compares this against the
    // track's live playbackHeadPosition -- read/written from the tts worker thread and read
    // from any thread (see class doc on playbackHeadPosition's thread-safety).
    /** Playback target tagged with the generation that produced it, published in a single
     *  volatile write. audible() rejects a mismatched generation, so a write callback that was
     *  blocked inside AudioTrack.write while stop() superseded it cannot resurrect a dead
     *  target -- a plain check-then-publish of a bare Long had a TOCTOU window here. */
    private class PendingTarget(val gen: Int, val frames: Long)

    @Volatile private var pendingTarget: PendingTarget? = null

    // Wall-clock floor for audible(): elapsedRealtime timestamp until which written audio cannot
    // have finished sounding, no matter what playbackHeadPosition claims. The DiLink HAL reports
    // garbage head positions on some tracks (field log APK 340: "server read:-1182393"), which
    // made the frame-based check read "drained" mid-sentence, unmuted the mic and let ASR
    // transcribe the agent's own speech back at it. Stamped on every successful write; stop()
    // zeroes it.
    @Volatile private var audibleUntilMs: Long = 0L

    private val _speaking = MutableStateFlow(false)
    override val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    override fun isReady(): Boolean {
        val voice = selectedVoice()
        return modelManager.isReady(voice) && voice.speaks(voiceLanguage()) && loadGuard?.isTripped() != true
    }

    /** Drops the cached engine/track so the next speak() re-initializes createTts()
     *  against the currently selected voice. Runs on the worker thread since tts/track
     *  are only ever touched there; bumps generation first so any job already queued
     *  against the old engine is dropped instead of speaking mid-switch. The PCM cache goes
     *  with them: a voice/model switch invalidates every synthesized sample. Whatever still
     *  sounds is stopped as by [stop]; a speech queue among it is then told on the calling
     *  thread that it was dropped. */
    override fun reload() {
        val report = openQueue?.takeIf { it.isCurrent() }?.claimInterruption()
        openQueue = null
        stop()
        preloadStressDictionaryAhead()
        worker.execute {
            unloadModel("reload")
            armIdleRelease() // nothing left to release: only drops a pending countdown
            runCatching { track?.release() }
            track = null
            pcmCache.clear()
        }
        // Last: what the listener speaks now is queued behind the release and gets the new voice.
        report?.invoke()
    }

    /** Pre-creates the engine so the first speak() does not pay the model load; while the model
     *  need not stay loaded it is released again after the idle period. Runs on the
     *  worker thread since tts is only ever touched there (see reload()); the generation counter
     *  is deliberately untouched -- warming is not speech and must not supersede anything. A
     *  reload() queued behind this task simply drops the warmed engine again and the next
     *  speak() re-creates it. No track is created here: its sample rate follows the engine and
     *  is settled by ensureTrackForRate() at speak() time. */
    override fun warmUp() {
        if (!isReady()) return
        worker.execute {
            loadedModel()
            armIdleRelease()
        }
    }

    override fun releaseModelWhenIdle() {
        worker.execute { if (pendingRelease == null) armIdleRelease() }
    }

    /** The model, loaded first when needed; null when it cannot be created. Worker thread only. */
    private fun loadedModel(): OfflineTts? {
        tts?.let { return it }
        // A cold use with the dictionary not preloaded: it loads alongside the model.
        if (selectedVoice().engine == TtsVoiceEngine.VITS_MULTI) preloadStressDictionary()
        return createTts()?.also {
            tts = it
            Log.i(TAG, "tts model loaded: voice=${selectedVoice().id} engineRate=${it.sampleRate()}")
        }
    }

    private fun unloadModel(reason: String) {
        val engine = tts ?: return
        tts = null
        runCatching { engine.release() }
        Log.i(TAG, "tts model unloaded: $reason")
    }

    /** Restarts the idle countdown after a use of the model; no countdown runs while the model
     *  may stay loaded or is not loaded. Worker thread only. */
    private fun armIdleRelease() {
        pendingRelease?.cancel(false)
        pendingRelease = null
        val stamp = ++releaseStamp
        if (tts == null || keepModelLoaded()) return
        pendingRelease = idleTimer.schedule(
            Runnable { worker.execute { if (stamp == releaseStamp) releaseIdleModel() } },
            MODEL_IDLE_RELEASE_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    // The countdown ran out. An open queue still needs the model between its sentences.
    private fun releaseIdleModel() {
        pendingRelease = null
        if (keepModelLoaded()) return
        if (openQueue?.needsModel() == true) armIdleRelease() else unloadModel("idle")
    }

    private fun preloadStressDictionaryAhead() {
        if (keepModelLoaded()) preloadStressDictionary()
    }

    private fun preloadStressDictionary() {
        if (voiceLanguage() == VoiceLanguage.RU) marker.preload()
    }

    /** Raises the calling thread to audio priority and returns the call that restores it. Only
     *  for playback: native synthesis threads would inherit the raised priority. */
    private fun raiseToAudioPriority(): () -> Unit {
        // runCatching: android.os.Process is not available on the JVM unit test stub jar.
        val previous = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull() ?: return {}
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        return { runCatching { Process.setThreadPriority(previous) } }
    }

    override fun speak(text: String): Boolean = speak(text, null)

    @Suppress("LongMethod", "CyclomaticComplexMethod") // existing speak body, newly parameterized by start callback
    override fun speak(text: String, onAudioStarted: (() -> Unit)?): Boolean {
        // Snapshot the decision inputs so the log reflects the exact values the
        // branch was taken on; blank text short-circuits without calling isReady().
        val blank = text.isBlank()
        val ready = !blank && isReady()
        if (blank || !ready) {
            Log.i(TAG, "speak skipped: blank=$blank ready=$ready voice=${selectedVoice().id}")
            return false
        }
        val myGen = generation.incrementAndGet()
        worker.execute {
            if (generation.get() != myGen) return@execute
            _speaking.value = true
            try {
                runCatching {
                    val engine = loadedModel() ?: run {
                        Log.w(TAG, "createTts returned null for voice=${selectedVoice().id}")
                        return@execute
                    }
                    val voice = selectedVoice()
                    val language = voiceLanguage()
                    val out = ensureTrackForRate(engine.sampleRate(), tailOwnerGen = myGen)
                    val synthesisText = textForSynthesis(voice.engine, text, marker::mark, language)
                    val speed = TtsTuning.speed(rate(), language, voice.id)
                    val cacheKey = if (pcmCacheable(text)) {
                        pcmCacheKey(
                            voice.id, voice.speakerId, speed, liveliness(), engine.sampleRate(),
                            synthesisText, language,
                        )
                    } else null
                    val cached = cacheKey?.let { pcmCache[it] }
                    if (cached != null) Log.i(TAG, "pcm cache hit: len=${text.length}")
                    val samples = cached ?: accumulateSentence(
                        generate = generateSentence(engine, synthesisText, voice, speed, language),
                        stillCurrent = { generation.get() == myGen },
                    ).also { Log.i(TAG, "synth done: samples=${it?.size} generation ok=${generation.get() == myGen}") }
                    if (samples != null && samples.isNotEmpty() && generation.get() == myGen) {
                        // Only a complete, still-current sentence goes into the cache: accumulateSentence
                        // returns null when superseded, and a partial buffer would be replayed forever.
                        if (cached == null && cacheKey != null) pcmCache[cacheKey] = samples.copyOf()
                        // Start playback only now that the sentence is in hand: a track left
                        // ACTIVE and starving through multi-second synthesis gets underrun-
                        // disabled by AudioFlinger (BUFFER TIMEOUT), and this HAL never
                        // recovers from restartIfDisabled -- the server keeps framesReady(0),
                        // kicks the track again and the whole reply plays into the void
                        // (field log APK 344, track 84 / session 401).
                        if (out.playState != AudioTrack.PLAYSTATE_PLAYING) out.play()
                        // Publish target/floor before the write, not after -- see writeSentence's
                        // doc. The track buffer holds only a fraction of a sentence, so the write
                        // blocks for nearly the whole playback duration.
                        val written = writeSentence(
                            samples = samples,
                            write = { writeBlocking(out, it) },
                            publish = {
                                pendingTarget = PendingTarget(myGen, trackFramesWritten + samples.size)
                                stampAudibleClock(samples.size, engine.sampleRate())
                            },
                            stillCurrent = { generation.get() == myGen },
                            retract = { writtenFrames -> pendingTarget = null; if (writtenFrames <= 0) audibleUntilMs = 0L },
                        )
                        if (written > 0) {
                            trackFramesWritten += written
                            if (generation.get() == myGen) notifyAudioStarted(onAudioStarted)
                        }
                    }
                    // Skip the drain wait if a newer speak()/stop() has already superseded us --
                    // that caller owns (or already reset) the speaking flag now.
                    if (generation.get() == myGen) {
                        // Remaining-frames timeout, not wall-clock: the 8s track buffer swallows
                        // the whole sentence, so the blocking write returns with up to 8s still
                        // buffered -- a duration-capped timeout would expire mid-tail and the
                        // pause() below would cut real speech on a perfectly healthy route.
                        val timeout = queueDrainTimeoutMs(
                            targetFrames = trackFramesWritten,
                            currentFrames = playbackFrames(out),
                            sampleRate = engine.sampleRate(),
                        )
                        awaitPlaybackDrain(out, trackFramesWritten, myGen, timeout)
                        // Before the pause: a parked track no longer tells its routed device.
                        reportPlaybackEnd("speak", out, myGen)
                        // Park the drained track: left PLAYING on an empty buffer AudioFlinger
                        // underrun-disables it within a second, and the NEXT utterance would
                        // reuse the poisoned track (restartIfDisabled never recovers on this
                        // HAL). pause() -- never flush(), see stop() -- leaves the active list
                        // cleanly; the next write resumes it with play().
                        if (generation.get() == myGen) runCatching { out.pause() }
                    } else {
                        reportPlaybackEnd("speak", out, myGen)
                    }
                }.onFailure {
                    Log.w(TAG, "tts speak failed", it)
                    reportSpeechFailure("speak", it)
                }
            } finally {
                if (generation.get() == myGen) {
                    pendingTarget = null
                    _speaking.value = false
                }
                armIdleRelease()
            }
        }
        return true
    }

    override fun stop() {
        generation.incrementAndGet()
        pendingTarget = null
        audibleUntilMs = 0L
        _speaking.value = false
        // Never reuse a flushed track: after pause()+flush() the DiLink HAL restarts it with a
        // broken server-side read position (field log APK 340: "prior state:STATE_FLUSHED,
        // server read:-1182393"), so every frame-position comparison against it -- audible(),
        // drain waits -- is garbage. Silence it now, then release it off the caller thread and
        // let the next speak()/enqueue() build a fresh zero-positioned track. The stale local
        // keeps in-flight worker jobs (which hold their own ref) from racing a re-created track.
        val stale = track
        track = null
        runCatching {
            stale?.pause()
            stale?.flush()
        }
        worker.execute { runCatching { stale?.release() } }
    }

    /** Physical signal, not the logical [speaking] flag: false the instant the track has caught
     *  up to everything written so far, even while a queue stays "hot" between sentences during
     *  a silent tool round. */
    override fun audible(): Boolean {
        if (!_speaking.value) return false
        // Wall-clock floor first: written audio cannot have finished sounding yet, whatever the
        // HAL's head position claims. The frame-based check below stays as the second signal --
        // it keeps audible() true when underruns stretch playback PAST the nominal duration.
        if (SystemClock.elapsedRealtime() < audibleUntilMs) return true
        val out = track ?: return false
        val target = pendingTarget ?: return false
        return target.gen == generation.get() && playbackFrames(out) < target.frames
    }

    /** Plays already-synthesized PCM (e.g. from an online TTS client) through the same
     *  generation/worker/track path as speak(), minus the synthesis step: publish-before-write,
     *  the wall-clock floor and the drain wait all behave identically, so audible()/stop() stay
     *  correct for online audio too. The track is recreated when [sampleRate] does not match the
     *  one already in use (a different online voice, or a switch back to the offline model).
     *
     *  Blocks the calling thread until the write to the AudioTrack buffer completes, then returns
     *  the honest outcome: true only when all [samples] were actually written (real sound) or the
     *  write was cut short by a barge-in/stop (user interruption, not a route failure). Returns
     *  false and logs when write produced 0 / short bytes with no interruption -- that is silence
     *  on a dead or wrong output route, and the caller (TtsRouter) drops the rest of the reply.
     *  The drain wait continues on the worker thread after the caller unblocks. */
    override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean = playPcm(samples, sampleRate, null)

    override fun playPcm(samples: FloatArray, sampleRate: Int, onAudioStarted: (() -> Unit)?): Boolean {
        if (samples.isEmpty()) return false
        Log.i(TAG, "playPcm: samples=${samples.size} rate=$sampleRate")
        val calledNs = System.nanoTime()
        val myGen = generation.incrementAndGet()
        val requestedRate = rate()  // frozen once; both worker and caller use this snapshot, no race
        val writeOutcome = CompletableFuture<Boolean>()
        worker.execute {
            if (generation.get() != myGen) {
                // Superseded before the write even started -- a deliberate interruption, not a
                // silent-route failure; TtsRouter must not fall back.
                writeOutcome.complete(true)
                return@execute
            }
            _speaking.value = true
            val restorePriority = raiseToAudioPriority()
            try {
                runCatching {
                    val out = ensureTrackForRate(sampleRate)
                    if (out.playState != AudioTrack.PLAYSTATE_PLAYING) out.play()
                    val effectiveSampleRate = applySpeechRate(out, sampleRate, requestedRate)
                    var framesWritten = 0L
                    if (generation.get() == myGen) {
                        // Voice speed wave: the moment this PCM starts feeding a playing track, and how
                        // long it waited behind the previous sentence's drain on the worker.
                        Log.i(TAG, "playPcm write start: waitMs=${(System.nanoTime() - calledNs) / 1_000_000}")
                        // Same publish-before-write ordering as speak()/enqueue() -- see writeSentence's doc.
                        val written = writeSentence(
                            samples = samples,
                            write = { writeBlocking(out, it) },
                            publish = {
                                pendingTarget = PendingTarget(myGen, trackFramesWritten + samples.size)
                                // effectiveSampleRate falls back to sampleRate on HAL rejection,
                                // so stamp accuracy is correct there. If HAL silently plays at a
                                // different speed, stamp may expire early -- accepted trade-off.
                                stampAudibleClock(samples.size, effectiveSampleRate)
                            },
                            stillCurrent = { generation.get() == myGen },
                            retract = { writtenFrames -> pendingTarget = null; if (writtenFrames <= 0) audibleUntilMs = 0L },
                        )
                        if (written > 0) {
                            framesWritten += written
                            trackFramesWritten += written
                            if (generation.get() == myGen) notifyAudioStarted(onAudioStarted)
                        }
                    }
                    val interrupted = generation.get() != myGen
                    val outcome = playbackOutcome(framesWritten.toInt(), samples.size, interrupted)
                    if (!outcome) Log.w(TAG, "playPcm failed: short write $framesWritten of ${samples.size}")
                    // Signal the outcome to the calling thread BEFORE the drain wait so TtsRouter
                    // can decide immediately whether to fall back; drain continues here in background.
                    writeOutcome.complete(outcome)
                    drainAndPark(out, myGen, effectiveSampleRate, "pcm")
                }.onFailure { reportSpeechFailure("pcm", it) }.onFailure { e ->
                    Log.w(TAG, "tts playPcm failed", e)
                    if (!writeOutcome.isDone) writeOutcome.complete(false)
                }
            } finally {
                restorePriority()
                if (!writeOutcome.isDone) writeOutcome.complete(false) // safety net for unhandled paths
                if (generation.get() == myGen) {
                    pendingTarget = null
                    _speaking.value = false
                }
            }
        }
        // writeWaitBoundMs is pessimistic: speedup (e.g. 2.0x) does NOT shorten the bound;
        // slowdown (0.5x) lengthens it proportionally. If PlaybackParams are rejected by the
        // HAL, actual playback runs at 1.0x and the bound must cover that full duration.
        return awaitWriteOutcome(writeOutcome, writeWaitBoundMs(samples.size, sampleRate, requestedRate))
    }

    /** Streaming twin of [playPcm] for online audio that arrives chunk by chunk: same generation,
     *  publish-before-write, wall-clock floor, drain and park. The DiLink rules of [pumpStream]
     *  apply: play() only with a pre-roll buffered (at least [STREAM_PREROLL_MS], longer after
     *  pauses), pause() before a starving track gets disabled, never flush(). */
    override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean =
        playPcmStream(chunks, sampleRate, null)

    /** Blocks until the stream drained and settled; [progress] callbacks run on the tts worker
     *  thread, and [StreamProgress.onPlaybackSettled] fires exactly once with stream-relative
     *  rendered frames before this call returns. Only a stream with a [progress] counts as one
     *  synthesized online: it starts with the adapted pre-roll and adapts it for the next one.
     *  Without it (locally generated audio such as silence) the base pre-roll applies. */
    override fun playPcmStream(
        chunks: BlockingQueue<FloatArray>,
        sampleRate: Int,
        progress: StreamProgress?,
    ): Boolean {
        Log.i(TAG, "playPcmStream start: rate=$sampleRate")
        val myGen = generation.incrementAndGet()
        val writeOutcome = CompletableFuture<Boolean>()
        val calledNs = System.nanoTime()
        val requestedRate = rate()
        worker.execute {
            runStreamPlayback(myGen, chunks, sampleRate, requestedRate, calledNs, progress, writeOutcome)
        }
        return awaitWriteOutcome(writeOutcome, STREAM_WAIT_BOUND_MS)
    }

    /** Blocks until the single worker finished the in-flight drain wait: playPcm()'s drain runs
     *  on the worker after the calling thread already got its write outcome, so a barrier task
     *  queued behind it completes only once the written audio actually played out. Bounded by
     *  [DRAIN_TIMEOUT_MS]; a superseded drain bails immediately on the generation check. */
    override fun awaitPlaybackDrained() {
        if (worker.isShutdown) return
        val barrier = CompletableFuture<Unit>()
        val queued = runCatching { worker.execute { barrier.complete(Unit) } }.isSuccess
        if (!queued) return
        runCatching { barrier.get(DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            .onFailure { e ->
                if (e is InterruptedException) Thread.currentThread().interrupt()
                else if (e !is TimeoutException) Log.w(TAG, "awaitPlaybackDrained failed", e)
            }
    }

    /** Worker-thread body of [playPcmStream]: plays one stream, settles exactly once (with
     *  stream-relative frames), then publishes the outcome. Also settles on supersession/failure. */
    private fun runStreamPlayback(
        myGen: Int,
        chunks: BlockingQueue<FloatArray>,
        sampleRate: Int,
        requestedRate: Float,
        calledNs: Long,
        progress: StreamProgress?,
        writeOutcome: CompletableFuture<Boolean>,
    ) {
        if (generation.get() != myGen) {
            settleProgress(progress, null, 0L, 0L)
            writeOutcome.complete(true)
            return
        }
        _speaking.value = true
        var out: AudioTrack? = null
        var headAtStart = 0L
        var writtenFrames = 0L
        var outcome = false
        val restorePriority = raiseToAudioPriority()
        try {
            runCatching {
                val trackOut = ensureTrackForRate(sampleRate)
                out = trackOut
                headAtStart = playbackFrames(trackOut)
                val effectiveSampleRate = applySpeechRate(trackOut, sampleRate, requestedRate)
                val result = pumpStreamForTrack(
                    trackOut, myGen, chunks, sampleRate, effectiveSampleRate, calledNs,
                    prerollMs = if (progress == null) STREAM_PREROLL_MS else streamPrerollMs,
                ) { written ->
                    writtenFrames += written
                    runCatching { progress?.onFramesWritten(writtenFrames) }
                        .onFailure { Log.w(TAG, "playPcmStream progress callback failed", it) }
                }
                if (progress != null) {
                    streamPrerollMs = nextStreamPrerollMs(streamPrerollMs, result.pauses, result.ended)
                }
                outcome = generation.get() != myGen || result.played
                // Settle only after the drain so the reported frames are what was rendered.
                drainAndPark(trackOut, myGen, effectiveSampleRate, "stream")
            }.onFailure {
                Log.w(TAG, "tts playPcmStream failed", it)
                reportSpeechFailure("stream", it)
            }
        } finally {
            restorePriority()
            settleProgress(progress, out, headAtStart, writtenFrames)
            writeOutcome.complete(outcome)
            if (generation.get() == myGen) {
                pendingTarget = null
                _speaking.value = false
            }
        }
    }

    /** Needs no voice model: a recording plays even when the local voice is not downloaded. */
    override fun playRecording(recording: VoiceRecording, onAudioStarted: (() -> Unit)?): RecordingPlayback =
        playRecordingIfWanted(recording, isWanted = { true }, onAudioStarted)

    override fun playRecordingIfWanted(
        recording: VoiceRecording,
        isWanted: () -> Boolean,
        onAudioStarted: (() -> Unit)?,
    ): RecordingPlayback {
        // Read before asking isWanted: a stop() after the answer changes the generation and fails the swap.
        val previousGen = generation.get()
        if (!isWanted() || !generation.compareAndSet(previousGen, previousGen + 1)) {
            return RecordingPlayback.SUPERSEDED
        }
        val myGen = previousGen + 1
        val outcome = CompletableFuture<RecordingPlayback>()
        val framesWritten = AtomicLong(0L)
        worker.execute {
            if (generation.get() == myGen) _speaking.value = true
            var result = RecordingPlayback.FAILED // stays when something below throws
            val restorePriority = raiseToAudioPriority()
            try {
                val written = writeRecording(myGen, recording) { _, frames ->
                    if (framesWritten.getAndAdd(frames.toLong()) == 0L) notifyAudioStarted(onAudioStarted)
                }
                track?.let { drainAndPark(it, myGen, it.sampleRate, "recording") }
                result = if (generation.get() == myGen) written else RecordingPlayback.SUPERSEDED
            } finally {
                restorePriority()
                if (generation.get() == myGen) {
                    pendingTarget = null
                    _speaking.value = false
                }
                // Last: the caller may read the speaking flag as soon as it has the result.
                outcome.complete(result)
            }
        }
        return awaitRecording(outcome, framesWritten)
    }

    /**
     * Waits for a recording of any length: only a playback that wrote nothing new for
     * [RECORDING_WATCH_MS] counts as hung and has its track stopped.
     */
    private fun awaitRecording(
        outcome: CompletableFuture<RecordingPlayback>,
        framesWritten: AtomicLong,
    ): RecordingPlayback {
        var seenFrames = -1L
        while (true) {
            try {
                return outcome.get(RECORDING_WATCH_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                val frames = framesWritten.get()
                if (frames == seenFrames) break
                seenFrames = frames
            }
        }
        Log.w(TAG, "recording write stalled, forcing track stop")
        AudioMonitor.event("tts", "write-stalled") { listOf("path" to "recording", "written" to framesWritten.get()) }
        AudioMonitor.requestSystemDump("write-stalled")
        val stale = track
        track = null
        runCatching { stale?.stop() }
        worker.execute { runCatching { stale?.release() } }
        return RecordingPlayback.FAILED
    }

    /**
     * Decodes [recording] and streams it into the track, reporting every write to [onWritten]
     * with the frames it added. Returns once the last frame is written, not yet played. Worker
     * thread only; every failure is a [RecordingPlayback.FAILED].
     */
    private fun writeRecording(
        myGen: Int,
        recording: VoiceRecording,
        onWritten: (AudioTrack, Int) -> Unit,
    ): RecordingPlayback {
        if (generation.get() != myGen) return RecordingPlayback.SUPERSEDED
        return runCatching {
            recordingDecoder.open(recording, isWanted = { generation.get() == myGen })
                ?.use { playDecoded(myGen, it, onWritten) }
                ?: RecordingPlayback.FAILED
        }.getOrElse {
            Log.w(TAG, "recording playback failed: ${it.javaClass.simpleName}")
            RecordingPlayback.FAILED
        }
    }

    private fun playDecoded(
        myGen: Int,
        stream: RecordingStream,
        onWritten: (AudioTrack, Int) -> Unit,
    ): RecordingPlayback {
        // Earlier speech sounds out first: the speed reset below would reach its buffered tail.
        awaitWrittenAudio(myGen)
        if (generation.get() != myGen) return RecordingPlayback.SUPERSEDED
        val out = ensureTrackForRate(stream.sampleRate, tailOwnerGen = myGen)
        // Parked, so the pump pre-rolls before play() as it does for any new stream.
        runCatching { out.pause() }
        val effectiveSampleRate = applySpeechRate(out, stream.sampleRate, 1f)
        val result = pumpStreamForTrack(
            out, myGen, stream.chunks, stream.sampleRate, effectiveSampleRate, System.nanoTime(),
            prerollMs = STREAM_PREROLL_MS,
        ) { written -> onWritten(out, written.toInt()) }
        return when {
            generation.get() != myGen -> RecordingPlayback.SUPERSEDED
            result.played && !stream.isFailed -> RecordingPlayback.PLAYED
            else -> RecordingPlayback.FAILED
        }
    }

    /** Runs the DiLink stream pump on [trackOut] and logs its summary. */
    private fun pumpStreamForTrack(
        trackOut: AudioTrack,
        myGen: Int,
        chunks: BlockingQueue<FloatArray>,
        sampleRate: Int,
        effectiveSampleRate: Int,
        calledNs: Long,
        prerollMs: Int,
        onWritten: (Long) -> Unit,
    ): StreamPumpResult {
        var firstWrite = true
        val result = pumpStream(
            next = { chunks.poll(it, TimeUnit.MILLISECONDS) },
            prerollFrames = sampleRate * prerollMs / 1000,
            maxPrerollFrames = sampleRate * STREAM_PREROLL_MAX_MS / 1000,
            initiallyPlaying = trackOut.playState == AudioTrack.PLAYSTATE_PLAYING,
            play = { trackOut.play() },
            pause = { trackOut.pause() },
            write = { samples ->
                if (firstWrite) {
                    firstWrite = false
                    Log.i(TAG, "playPcmStream first write: waitMs=${(System.nanoTime() - calledNs) / 1_000_000}")
                }
                val n = writeStreamChunk(trackOut, myGen, samples, effectiveSampleRate)
                if (n > 0) onWritten(n.toLong())
                n
            },
            // A waiting chunk means the track is not starving, however little its buffer holds.
            audibleUntil = { if (chunks.isEmpty()) audibleUntilMs else Long.MAX_VALUE },
            stillCurrent = { generation.get() == myGen },
            now = SystemClock::elapsedRealtime,
            stallMs = STREAM_STALL_MS,
            pollMs = STREAM_POLL_MS,
        )
        val bufferFrames = runCatching { trackOut.bufferSizeInFrames }.getOrNull()
        Log.i(
            TAG,
            "playPcmStream done: written=${result.framesWritten} received=${result.framesReceived} " +
                "pauses=${result.pauses} stalled=${result.stalled} prerollMs=$prerollMs " +
                "lastPrerollMs=${result.prerollFrames * 1000L / sampleRate.coerceAtLeast(1)} " +
                "bufferFrames=$bufferFrames rate=$sampleRate",
        )
        return result
    }

    /** Reports this stream's rendered frames once, relative to the track head at stream start. */
    private fun settleProgress(progress: StreamProgress?, out: AudioTrack?, headAtStart: Long, writtenFrames: Long) {
        if (progress == null) return
        val settled = runCatching {
            if (out == null) 0L else (playbackFrames(out) - headAtStart).coerceIn(0L, writtenFrames)
        }.getOrDefault(0L)
        runCatching { progress.onPlaybackSettled(settled) }
            .onFailure { Log.w(TAG, "playPcmStream progress callback failed", it) }
    }

    /** One stream write with playPcm's publish-before-write ordering -- see writeSentence's doc. */
    private fun writeStreamChunk(out: AudioTrack, myGen: Int, samples: FloatArray, effectiveSampleRate: Int): Int =
        writeSentence(
            samples = samples,
            write = { writeBlocking(out, it) },
            publish = {
                pendingTarget = PendingTarget(myGen, trackFramesWritten + samples.size)
                stampAudibleClock(samples.size, effectiveSampleRate)
            },
            stillCurrent = { generation.get() == myGen },
            retract = { writtenFrames -> pendingTarget = null; if (writtenFrames <= 0) audibleUntilMs = 0L },
        ).also { if (it > 0) trackFramesWritten += it }

    /** Applies the user speech rate via time-stretch; piper PCM is already rate-adjusted at
     *  synthesis (TtsTuning.speed), so PlaybackParams are online-path only. If the HAL rejects
     *  the params (exotic firmware), logs a warning and falls back to 1.0x so playback continues
     *  at the wrong speed rather than not at all. Returns the effective sample rate for
     *  wall-clock math, following the actually applied rate. */
    private fun applySpeechRate(out: AudioTrack, sampleRate: Int, requestedRate: Float): Int {
        val requested = effectivePlaybackRate(sampleRate, requestedRate)
        val speed = requested.toFloat() / sampleRate
        val ok = runCatching {
            out.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f)
        }.onFailure { Log.w(TAG, "playbackParams rejected by HAL, playing at 1.0x", it) }.isSuccess
        return if (ok) requested else sampleRate
    }

    /** Drain wait, then park the track; both skipped once [myGen] is superseded. Either way the
     *  monitor gets the playback report of [path]. */
    private fun drainAndPark(out: AudioTrack, myGen: Int, sampleRate: Int, path: String) {
        if (generation.get() != myGen) {
            reportPlaybackEnd(path, out, myGen)
            return
        }
        // Remaining-frames timeout -- see the speak() drain comment.
        val timeout = queueDrainTimeoutMs(
            targetFrames = trackFramesWritten,
            currentFrames = playbackFrames(out),
            sampleRate = sampleRate,
        )
        awaitPlaybackDrain(out, trackFramesWritten, myGen, timeout)
        reportPlaybackEnd(path, out, myGen)
        // Park the drained track (never flush) -- see the speak() drain comment.
        if (generation.get() == myGen) runCatching { out.pause() }
    }

    // Asked before communication mode is taken for this utterance, so the mode compared is the car's.
    private fun requestSpeechSnapshot(nowMs: Long) {
        if (!AudioMonitor.isOn) return
        SpeechSnapshot.onSpeech(
            nowMs = nowMs,
            audioMode = runCatching { monitorAudio()?.mode }.getOrNull(),
            outputMethod = "${trackMethod?.prefValue} $trackCandidate",
            routedDevice = runCatching { deviceLabel(track?.routedDevice) }.getOrNull(),
        )
    }

    // Frames written against frames played: a track the mixer stopped taking from shows here. Sound
    // that is taken but never comes out (muted stream, lost route) does not: "played" counts frames
    // the mixer took, which is why speech also asks for system dumps while it plays. Counts are the
    // track's totals and what was added since the previous report. Worker thread only.
    private fun reportPlaybackEnd(path: String, out: AudioTrack, myGen: Int) {
        val startedMs = playbackStartedMs
        playbackStartedMs = 0L
        if (!AudioMonitor.isOn) return
        val head = runCatching { playbackFrames(out) }.getOrNull()
        val written = trackFramesWritten
        val isInterrupted = generation.get() != myGen
        val device = runCatching { deviceLabel(out.routedDevice) }.getOrNull()
        SpeechSnapshot.onDevice(device)
        AudioMonitor.event("tts", "playback-end") {
            val attributes = runCatching { out.audioAttributes }.getOrNull()
            val requested = trackCandidate as? RouteCandidate.Stream
            val volumeStream = requested?.streamType ?: runCatching { attributes?.volumeControlStream }.getOrNull()
            listOf(
                "path" to path,
                "method" to trackMethod?.prefValue,
                "stream" to runCatching { out.streamType }.getOrNull(),
                "usage" to attributes?.usage,
                "interrupted" to isInterrupted,
                "written" to written,
                "played" to head,
                "new_written" to written - reportedFrames,
                "new_played" to head?.let { it - reportedHead },
                "underruns" to runCatching { out.underrunCount }.getOrNull(),
                "device" to device,
                "state" to runCatching { out.playState }.getOrNull(),
                "ms" to startedMs.takeIf { it > 0L }?.let { SystemClock.elapsedRealtime() - it },
            ) + streamFields(runCatching(monitorAudio).getOrNull(), volumeStream)
        }
        reportedFrames = written
        reportedHead = head ?: 0L
        if (!isInterrupted && head != null && head < written) AudioMonitor.requestSystemDump("frames-not-played")
    }

    private fun writeBlocking(out: AudioTrack, samples: FloatArray): Int {
        val written = out.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
        if (written < samples.size) {
            AudioMonitor.event("tts", "short-write") { listOf("asked" to samples.size, "result" to written) }
        }
        return written
    }

    /** Caller-side wait for a worker write; a hung write is rescued by force-stopping the track. */
    private fun awaitWriteOutcome(writeOutcome: CompletableFuture<Boolean>, timeoutMs: Long): Boolean =
        try {
            writeOutcome.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            Log.w(TAG, "audio write stalled after ${timeoutMs}ms, forcing track stop")
            AudioMonitor.event("tts", "write-stalled") { listOf("path" to "online", "ms" to timeoutMs) }
            AudioMonitor.requestSystemDump("write-stalled")
            val stale = track
            track = null
            runCatching { stale?.stop() }
            worker.execute { runCatching { stale?.release() } }
            false
        }

    /** Reuses the current worker-thread-confined [track] when its sample rate already matches
     *  [sampleRate], it was opened for the output method in use now and it carries no unplayed
     *  tail from an older generation; otherwise releases it and creates a fresh one. A same-rate track still owned by an older generation with
     *  unplayed frames ([shouldDiscardStaleTrack]) is paused, flushed, and released instead of
     *  reused -- the flushed track object is never reused. Shared by speak(), playPcm() and the
     *  offline queue's enqueue() so a mid-reply fallback (online PCM at one rate, then a live
     *  speak()/enqueue() call at another -- e.g. an online TTS answer followed by an offline
     *  announce()) recreates the track instead of silently reusing it at the wrong rate.
     *  Same-generation reuse (QueuedSpeech sentences) is unchanged. Not private: exercised
     *  directly by SherpaTtsEngineTest, since driving it through speak()/enqueue() would require
     *  a real OfflineTts, which cannot be constructed or mocked on the JVM unit test stub jar
     *  (its native library load always throws in <clinit>). */
    internal fun ensureTrackForRate(sampleRate: Int, tailOwnerGen: Int? = null): AudioTrack {
        val existing = track
        val claimGen = tailOwnerGen ?: generation.get()
        // A call sets a communication method aside, and back: the parked track has the old route.
        if (existing != null && !shouldRecreateTrack(existing.sampleRate, sampleRate) && trackMethod == method()) {
            if (shouldDiscardStaleTrack(
                    ownerGen = trackOwnerGen,
                    claimGen = claimGen,
                    pendingGen = pendingTarget?.gen,
                    floorActive = audibleUntilMs > SystemClock.elapsedRealtime(),
                    bufferedFramesRemain = trackFramesWritten > playbackFrames(existing),
                )
            ) {
                Log.i(TAG, "stale track discarded: rate=$sampleRate ownerGen=$trackOwnerGen claimGen=$claimGen")
                discardStaleTrack(existing)
                return createOwnedTrack(sampleRate, claimGen)
            }
            Log.i(TAG, "track reused: rate=$sampleRate")
            trackOwnerGen = claimGen
            return existing
        }
        Log.i(TAG, "track recreated: rate=$sampleRate existing=${existing?.sampleRate}")
        // The local voice taking over from an online sentence (another rate) must not cut
        // the tail still buffered in the old track. Only speak()/enqueue() pass a generation:
        // playPcm()'s caller waits for its write under a bound this wait would not fit in.
        if (existing != null && tailOwnerGen != null) awaitWrittenAudio(tailOwnerGen)
        runCatching { existing?.release() }
        return createOwnedTrack(sampleRate, claimGen)
    }

    /** Creates a fresh [sampleRate] track and makes [ownerGen] its owning generation. */
    private fun createOwnedTrack(sampleRate: Int, ownerGen: Int): AudioTrack =
        createTrack(sampleRate).also {
            track = it
            trackFramesWritten = 0L // fresh track, head restarts at 0
            reportedFrames = 0L
            reportedHead = 0L
            trackOwnerGen = ownerGen
        }

    /** Pauses, flushes, and releases [stale], a same-rate track carrying an older generation's
     *  unplayed tail. Its pending target and audible floor are cleared because the flushed tail
     *  is silent; the caller builds a fresh track (a flushed track object is never reused). */
    private fun discardStaleTrack(stale: AudioTrack) {
        track = null
        pendingTarget = null
        audibleUntilMs = 0L
        runCatching {
            stale.pause()
            stale.flush()
        }.onFailure { Log.w(TAG, "stale track pause/flush failed", it) }
        runCatching { stale.release() }
    }

    /** Blocks (worker thread only) until the audio already written to the track has nominally
     *  sounded. For a newcomer that inherits a track from the utterance it superseded: that
     *  utterance's own drain wait bailed out on the generation bump and left its tail playing.
     *  Wall-clock, not head position: the head does not advance on some DiLink routes, and the
     *  floor is exact enough for a tail. stop() zeroes the floor and bumps the generation, so a
     *  barge-in never waits here. */
    private fun awaitWrittenAudio(myGen: Int) {
        awaitAudibleFloor(
            audibleUntil = { audibleUntilMs },
            maxWaitMs = DRAIN_TIMEOUT_MS,
            pollMs = DRAIN_POLL_MS,
            stillCurrent = { generation.get() == myGen },
            now = SystemClock::elapsedRealtime,
        )
    }

    /** Advances the wall-clock audible floor by the nominal duration of [writtenFrames]. Called
     *  right before the write that will produce them, so "now" is close to the actual playback
     *  start -- except for queued sentences, where this call can land while the track still has
     *  an earlier sentence buffered ahead of the play head, so extend from the later of "now"
     *  and the floor already promised, never sum onto the past. */
    private fun stampAudibleClock(writtenFrames: Int, sampleRate: Int) {
        if (sampleRate <= 0) return
        val now = SystemClock.elapsedRealtime()
        // A new generation also counts: a superseded queue may never be reported.
        if (playbackStartedMs == 0L || playbackGen != generation.get()) {
            playbackStartedMs = now
            playbackGen = generation.get()
            requestSpeechSnapshot(now)
        }
        audibleUntilMs = maxOf(audibleUntilMs, now) + writtenFrames * 1000L / sampleRate
        // Every write passes here, so mode and focus are taken before the first frame sounds.
        val current = method()
        if (current?.usesCommunicationMode == true) communicationMode?.sync(::audible)
        speechFocus?.sync(current, ::audible)
    }

    /** Test seam: queue tests pin that enqueue() must not bump the generation. */
    internal fun generationForTest(): Int = generation.get()

    /** Test seam: speak() never reaches real synthesis on the JVM (createTts() fails without the
     *  native sherpa-onnx lib), so the PCM cache can only be filled directly. Call it with the
     *  worker idle -- the map is worker-thread-confined in production. */
    internal fun primePcmCacheForTest(key: String, samples: FloatArray) {
        pcmCache[key] = samples
    }

    /** Test seam: entry count of the worker-confined PCM cache. */
    internal fun pcmCacheSizeForTest(): Int = pcmCache.size

    /** Test seam: drain/audible target of the in-flight write, or null when drained. */
    internal fun pendingTargetFramesForTest(): Long? = pendingTarget?.frames

    /** Test seam: speak()/enqueue() never reach real synthesis on the JVM (createTts() fails
     *  without the native sherpa-onnx lib), so audible()'s track/pendingTargetFrames state can
     *  never be driven through the real speak() path in unit tests. Primes that worker-confined
     *  state directly instead. */
    internal fun primeAudibleStateForTest(
        track: AudioTrack?,
        speaking: Boolean,
        pendingTargetFrames: Long,
        audibleUntilMs: Long = 0L,
    ) {
        this.track = track
        trackOwnerGen = generation.get()
        _speaking.value = speaking
        this.audibleUntilMs = audibleUntilMs
        pendingTarget =
            if (pendingTargetFrames >= 0) PendingTarget(generation.get(), pendingTargetFrames) else null
    }

    override fun startQueue(): TtsEngine.SpeechQueue? {
        if (!isReady()) return null
        val myGen = generation.incrementAndGet()
        return QueuedSpeech(myGen).also { openQueue = it }
    }

    /** One streamed reply = one queue = one generation bump (at startQueue). Sentences are
     *  synthesized sequentially on the single worker into the shared MODE_STREAM track;
     *  WRITE_BLOCKING gives natural backpressure, so sentence N+1 synthesizes while N's tail
     *  is still playing. speaking stays true across sentence boundaries (mic-mute in the
     *  continuous session reads it every frame; a false dip would let ASR hear the reply). */
    @Suppress("TooManyFunctions") // the SpeechQueue contract plus its worker-thread writers
    private inner class QueuedSpeech(private val myGen: Int) : TtsEngine.SpeechQueue {
        // Worker-thread-confined (single executor), like tts/track. Frames THIS queue wrote --
        // drain/audible targets use the engine-level trackFramesWritten (cumulative over the
        // track's lifetime), this local only gates the drain wait in finish().
        private var totalFramesWritten = 0L
        // Completed by finish()'s worker block once the reply drained (or was superseded).
        private val played = CompletableDeferred<Unit>()
        // endMessage() requests a pause only once text or a recording was enqueued; the next
        // enqueue consumes it and posts the silence write ahead of its own task. No trailing
        // pause on finish() and no leading pause before the first enqueued message.
        private val pausePending = AtomicBoolean(false)
        private val hasEnqueuedText = AtomicBoolean(false)
        @Volatile private var speechStartListener: (() -> Unit)? = null
        // Message-level timeline: the id advances at every endMessage() boundary (matching the
        // online segmenter's messageIndex); the tracker emits ordered, once-only, failure-safe
        // callbacks and the timeline defers start/end to the track's playback timeline.
        private val messageEvents = SpeechMessageEvents()
        private val timeline = MessageAudioTimeline(
            events = messageEvents,
            isCurrent = { generation.get() == myGen },
        )
        private val currentMessageId = AtomicInteger(0)
        // Set once finish() ran on the worker. Worker-thread-confined.
        private var finished = false

        override suspend fun awaitPlayed() = played.await()

        fun isCurrent(): Boolean = generation.get() == myGen

        /** True while more sentences may still be synthesized. Worker thread only. */
        fun needsModel(): Boolean = !finished && isCurrent()

        fun claimInterruption(): (() -> Unit)? = messageEvents.claimInterruption()

        override fun setSpeechStartListener(listener: (() -> Unit)?) {
            speechStartListener = listener
        }

        override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
            messageEvents.setListener(listener)
        }

        override fun endMessage() {
            if (hasEnqueuedText.get()) {
                pausePending.set(true)
                // Finalize the message's playback window in queue order, so its end event is
                // not held back while the queue waits open for the next message or finish().
                worker.execute { if (generation.get() == myGen) timeline.onMessageBoundary() }
            }
            currentMessageId.incrementAndGet()
        }

        override fun enqueue(text: String): Boolean {
            if (text.isBlank() || generation.get() != myGen) return false
            val messageId = currentMessageId.get()
            if (pausePending.getAndSet(false)) {
                worker.execute { writeInterMessagePause() }
            }
            hasEnqueuedText.set(true)
            worker.execute { synthesizeAndWrite(text, messageId) }
            return true
        }

        override fun enqueueRecording(recording: VoiceRecording): Boolean {
            if (generation.get() != myGen) return false
            val messageId = currentMessageId.get()
            if (pausePending.getAndSet(false)) {
                worker.execute { writeInterMessagePause() }
            }
            hasEnqueuedText.set(true) // a recording is paused after like text
            worker.execute { writeQueuedRecording(recording, messageId) }
            return true
        }

        /** Streams [recording] into the shared track as message [messageId]. Worker thread only. */
        private fun writeQueuedRecording(recording: VoiceRecording, messageId: Int) {
            if (generation.get() != myGen) return
            _speaking.value = true
            // Same set-then-recheck as synthesizeAndWrite: a stop() may have landed before the write.
            if (generation.get() != myGen) {
                _speaking.value = false
                return
            }
            var isFirstWrite = true
            val restorePriority = raiseToAudioPriority()
            val result = writeRecording(myGen, recording) { out, written ->
                totalFramesWritten += written
                if (isFirstWrite) notifySpeechStart()
                isFirstWrite = false
                val floorAfterMs = audibleUntilMs
                timeline.onAudioWritten(
                    messageId = messageId,
                    write = MessageAudioTimeline.AudioWrite(
                        track = out,
                        framesBefore = trackFramesWritten - written,
                        startFloorMs = floorAfterMs - written * 1000L / out.sampleRate,
                        written = written,
                        floorAfterMs = floorAfterMs,
                    ),
                )
            }
            restorePriority()
            if (result == RecordingPlayback.FAILED) {
                messageEvents.messageFailed(messageId) { generation.get() == myGen }
            }
        }

        /** Synthesizes [text] and appends it to the shared track on the worker thread. */
        private fun synthesizeAndWrite(text: String, messageId: Int) {
            if (generation.get() != myGen) return
            runCatching {
                val engine = loadedModel() ?: run {
                    Log.w(TAG, "createTts returned null for voice=${selectedVoice().id}")
                    return@runCatching
                }
                Log.i(TAG, "enqueue: len=${text.length} engineRate=${engine.sampleRate()}")
                val voice = selectedVoice()
                val language = voiceLanguage()
                val out = ensureTrackForRate(engine.sampleRate(), tailOwnerGen = myGen)
                // Set-then-recheck: a stop() landing during the slow createTts/createTrack
                // above bumps generation before we get here, so undo our own speaking=true
                // write instead of leaving it stuck (stop() cannot see this write to undo it).
                _speaking.value = true
                if (generation.get() != myGen) { _speaking.value = false; return@runCatching }
                val synthesisText = textForSynthesis(voice.engine, text, marker::mark, language)
                val speed = TtsTuning.speed(rate(), language, voice.id)
                val samples = accumulateSentence(
                    generate = generateSentence(engine, synthesisText, voice, speed, language),
                    stillCurrent = { generation.get() == myGen },
                )
                Log.i(TAG, "synth done (queued): samples=${samples?.size} generation ok=${generation.get() == myGen}")
                if (samples != null && samples.isNotEmpty() && generation.get() == myGen) {
                    writeQueuedSentence(engine, out, samples, messageId)
                }
                // No drain and no speaking=false here: the queue stays hot for the next sentence.
            }.onFailure {
                Log.w(TAG, "tts enqueue failed", it)
                reportSpeechFailure("queue", it)
            }
            // Also here: a superseded queue may never be finished.
            armIdleRelease()
        }

        /** Writes one synthesized sentence to the shared track and records its playback
         *  timeline window for message [messageId]. Worker thread only. */
        private fun writeQueuedSentence(engine: OfflineTts, out: AudioTrack, samples: FloatArray, messageId: Int) {
            // Same underrun-disable guard as speak(): start the track only with the
            // sentence in hand. The first sentence of a queue synthesizes for seconds
            // while an already-started track would starve ACTIVE and get disabled;
            // for later sentences the track is still playing and play() is skipped.
            if (out.playState != AudioTrack.PLAYSTATE_PLAYING) out.play()
            // See the speak() comment: publish before the blocking write, same
            // ordering fix for queued sentences.
            val framesBefore = trackFramesWritten
            val startFloorMs = maxOf(audibleUntilMs, SystemClock.elapsedRealtime())
            val written = writeSentence(
                samples = samples,
                write = { writeBlocking(out, it) },
                publish = {
                    pendingTarget = PendingTarget(myGen, framesBefore + samples.size)
                    stampAudibleClock(samples.size, engine.sampleRate())
                },
                stillCurrent = { generation.get() == myGen },
                retract = { writtenFrames -> pendingTarget = null; if (writtenFrames <= 0) audibleUntilMs = 0L },
            )
            if (written <= 0) return
            totalFramesWritten += written
            trackFramesWritten = framesBefore + written
            if (generation.get() != myGen) return
            notifySpeechStart()
            if (generation.get() == myGen) {
                timeline.onAudioWritten(
                    messageId = messageId,
                    write = MessageAudioTimeline.AudioWrite(
                        track = out,
                        framesBefore = framesBefore,
                        startFloorMs = startFloorMs,
                        written = written,
                        floorAfterMs = audibleUntilMs,
                    ),
                )
            }
        }

        private fun notifySpeechStart() {
            if (generation.get() != myGen) return
            speechStartListener?.let { listener ->
                runCatching { listener() }
                    .onFailure { Log.w(TAG, "speech start listener failed: ${it.javaClass.simpleName}") }
            }
        }

        /** Writes the inter-message pause as silence into the shared track. Runs on the worker
         *  before the next message's synthesis task, so the silence is appended right after the
         *  previous message's audio and the next message still synthesizes while it plays out. */
        private fun writeInterMessagePause() {
            if (generation.get() != myGen) return
            timeline.onMessageBoundary()
            runCatching {
                val engine = tts ?: return
                val frames = interMessagePauseFrames(engine.sampleRate())
                if (frames <= 0) return
                val samples = FloatArray(frames)
                val out = ensureTrackForRate(engine.sampleRate(), tailOwnerGen = myGen)
                // Deliberately no play() here: the zeros stay queued FIFO ahead of the next
                // sentence in the track buffer and start with its play() once audio is in hand.
                // Starting an empty track here would starve ACTIVE through the next synthesis
                // and can leave it underrun-disabled on this HAL.
                val written = writeSentence(
                    samples = samples,
                    write = { writeBlocking(out, it) },
                    publish = {
                        pendingTarget = PendingTarget(myGen, trackFramesWritten + samples.size)
                        stampAudibleClock(samples.size, engine.sampleRate())
                    },
                    stillCurrent = { generation.get() == myGen },
                    retract = { writtenFrames -> pendingTarget = null; if (writtenFrames <= 0) audibleUntilMs = 0L },
                )
                if (written > 0) {
                    totalFramesWritten += written
                    trackFramesWritten += written
                }
            }.onFailure { Log.w(TAG, "tts inter-message pause failed", it) }
        }

        override fun finish() {
            worker.execute {
                try {
                    if (generation.get() != myGen) {
                        AudioMonitor.event("tts", "queue-superseded") { listOf("written" to totalFramesWritten) }
                        return@execute
                    }
                    val out = track ?: return@execute
                    if (totalFramesWritten > 0) {
                        val targetFrames = trackFramesWritten
                        val timeout = queueDrainTimeoutMs(
                            targetFrames = targetFrames,
                            currentFrames = playbackFrames(out),
                            sampleRate = out.sampleRate, // enqueue() built the track at the engine rate
                        )
                        awaitPlaybackDrain(out, targetFrames, myGen, timeout)
                    } else {
                        // This queue spoke nothing (an online reply whose last sentence broke
                        // mid-stream opens it empty, with no engine loaded): what still sounds
                        // is the tail of the utterance it superseded.
                        awaitWrittenAudio(myGen)
                    }
                    reportPlaybackEnd("queue", out, myGen)
                    // Park the drained track (never flush) -- see the speak() drain comment.
                    // Outside the frames-written check on purpose: a zero-length write still
                    // leaves the track play()ed and starving, and pause() on a never-started
                    // track is a harmless no-op.
                    if (generation.get() == myGen) runCatching { out.pause() }
                } finally {
                    if (generation.get() == myGen) {
                        pendingTarget = null
                        _speaking.value = false
                        timeline.finish()
                    }
                    finished = true
                    armIdleRelease()
                    played.complete(Unit)
                }
            }
        }
    }

    private fun notifyAudioStarted(callback: (() -> Unit)?) {
        val listener = callback ?: return
        runCatching { listener() }
            .onFailure { Log.w(TAG, "audio start callback failed: ${it.javaClass.simpleName}") }
    }

    private fun generateSentence(
        engine: OfflineTts,
        synthesisText: String,
        voice: TtsVoice,
        speed: Float,
        language: VoiceLanguage,
    ): (onChunk: (FloatArray) -> Int) -> Unit {
        val extra = generationExtra(voice.engine, language)
        return { onChunk ->
            val callback = TtsSamplesCallback(onChunk)
            if (extra != null) {
                engine.generateWithConfigAndCallback(
                    synthesisText,
                    GenerationConfig(sid = voice.speakerId, speed = speed, extra = extra),
                    callback,
                )
            } else {
                engine.generateWithCallback(synthesisText, sid = voice.speakerId, speed = speed, callback)
            }
        }
    }

    private fun playbackFrames(track: AudioTrack): Long = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL

    /** Blocks (on the tts worker thread only) until the track has actually played
     *  [targetFrames], so `speaking` flips false once audio has truly drained -- not merely
     *  once the last chunk was handed to the OS mixer. Bails out immediately once [myGen] is
     *  superseded (stop()/a newer speak() bumped the generation): stop()/flush() resets
     *  AudioTrack.playbackHeadPosition, so without this check a barge-in mid-drain would spin
     *  the full timeout with the played-frame target never reachable, wedging the worker thread
     *  behind the next queued speak(). Otherwise bounded so a stuck output route can never wedge
     *  the continuous-session mic mute forever. [timeoutMs] bounds the wait to the remaining
     *  buffered audio (see [queueDrainTimeoutMs]) instead of always spinning the full cap. */
    private fun awaitPlaybackDrain(track: AudioTrack, targetFrames: Long, myGen: Int, timeoutMs: Long) {
        awaitDrain(
            targetFrames = targetFrames,
            timeoutMs = timeoutMs,
            pollMs = DRAIN_POLL_MS,
            currentFrames = { playbackFrames(track) },
            stillCurrent = { generation.get() == myGen },
        )
    }

    private fun createTts(): OfflineTts? = runCatching {
        val voice = selectedVoice()
        val dir = modelManager.modelDirPath(voice.modelDirId)
        val modelConfig = if (voice.engine == TtsVoiceEngine.SUPERTONIC) {
            // Supertonic: 4-model flow-matching pipeline, char-based (no tokens.txt, no stress
            // dictionary); speaker is picked at synthesis time via sid, exactly like VITS_MULTI.
            OfflineTtsModelConfig(
                supertonic = OfflineTtsSupertonicModelConfig(
                    durationPredictor = "$dir/duration_predictor.int8.onnx",
                    textEncoder = "$dir/text_encoder.int8.onnx",
                    vectorEstimator = "$dir/vector_estimator.int8.onnx",
                    vocoder = "$dir/vocoder.int8.onnx",
                    ttsJson = "$dir/tts.json",
                    unicodeIndexer = "$dir/unicode_indexer.bin",
                    voiceStyle = "$dir/voice.bin",
                ),
                numThreads = 2,
                // NEVER "nnapi" — crashes on non-standard firmwares (sherpa-onnx#3611)
                provider = "cpu",
            )
        } else {
            val onnx = modelManager.onnxFile(voice.modelDirId)?.absolutePath ?: return null
            val livelinessValue = liveliness()
            val language = voiceLanguage()
            OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = onnx,
                    tokens = "$dir/tokens.txt",
                    dataDir = dataDirFor(voice.engine, dir),
                    noiseScale = TtsTuning.noiseScale(livelinessValue, language, voice.id),
                    noiseScaleW = TtsTuning.noiseScaleW(livelinessValue, language, voice.id),
                ),
                numThreads = 2,
                // NEVER "nnapi" — crashes on non-standard firmwares (sherpa-onnx#3611)
                provider = "cpu",
            )
        }
        loadGuard?.noteLoadBegin(AsrLoadGuard.ARTIFACT_TTS)
        val ttsInstance = OfflineTts(config = OfflineTtsConfig(model = modelConfig))
        loadGuard?.noteLoadSuccess(AsrLoadGuard.ARTIFACT_TTS)
        ttsInstance
    }.onFailure { Log.w(TAG, "tts init failed", it) }.getOrNull()

    private fun createTrack(sampleRate: Int): AudioTrack {
        val minBufBytes =
            AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        // Below API 31 the start threshold cannot be lowered, so the lookahead buffer must stay
        // small -- see trackBufferBytes.
        val thresholdAdjustable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val bufLen = trackBufferBytes(sampleRate, minBufBytes, thresholdAdjustable)
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setSampleRate(sampleRate)
            .build()
        // BYD DiLink routes STREAM_BTTS(17) to the UI "Voice" volume slider (live-validated on
        // Leopard 3, 2026-07-05). setLegacyStreamType is the only public way to target a custom
        // stream; if this firmware rejects it (exception or uninitialized track), the next
        // candidate is tried: the confirmed method, an explicit user route, then the
        // capability-detected default chain (BYD stream then accessibility/navigation usage).
        // Candidates on the media stream come last (VoiceAudioPrefs.trackCandidates). Android 10
        // head units use the navigation stream and usage as their default (see BYD_STREAM_NAVI).
        val routePref = route()
        val saved = method()
        trackMethod = saved
        val candidates = candidatesFor(routePref, saved)
        val chosen = resolveTrack(candidates, format, bufLen)
        val result = chosen.track
        if (result.state != AudioTrack.STATE_INITIALIZED) {
            Log.w(TAG, "audio track bad state")
            runCatching { result.release() }
            throw IllegalStateException("audio track bad state")
        }
        // Assistant volume is digital attenuation relative to the chosen stream's own volume;
        // the stream slider sets the ceiling. Applied once per created track, which covers
        // speak(), the offline queue, online PCM and voice-sample previews alike.
        val appliedGain = sanitizedGain()
        runCatching { result.setVolume(appliedGain) }
            .onFailure { Log.w(TAG, "track setVolume rejected: gain=$appliedGain", it) }
        // A streaming track starts playing only once startThresholdInFrames frames are buffered,
        // and the AOSP default is the FULL buffer capacity. With the 8s lookahead buffer no
        // sub-8s utterance ever reaches it: the track sits in FS_FILLING until AudioFlinger
        // kicks it (BUFFER TIMEOUT) and every voice is silent (field defect APK 344/345,
        // live-proven 2026-07-08: sound cut in exactly when cumulative writes crossed the
        // buffer size). Lower it to one min-buffer -- see startThresholdFrames.
        if (thresholdAdjustable) {
            val requested = startThresholdFrames(minBufBytes, FLOAT_FRAME_BYTES)
            val applied = runCatching { result.setStartThresholdInFrames(requested) }.getOrNull()
            Log.i(TAG, "start threshold: requested=$requested applied=$applied")
        }
        // What the framework really gave the track: firmware may remap the requested route.
        val grantedStream = runCatching { result.streamType }.getOrNull()
        val grantedUsage = runCatching { result.audioAttributes.usage }.getOrNull()
        Log.i(
            TAG,
            "track created: rate=$sampleRate state=${result.state} ${routeText(chosen.candidate)} " +
                "route=${routePref.prefValue} viaFallback=${chosen.viaFallback} gain=$appliedGain",
        )
        Log.i(TAG, "track granted: stream=$grantedStream usage=$grantedUsage")
        publishOpenedStream(chosen.candidate, routePref)
        trackCandidate = chosen.candidate
        val opened = OpenedTrack(chosen.candidate, grantedStream, grantedUsage)
        onTrackOpened(opened)
        reportTrackOpened(opened, chosen.viaFallback, routePref, result, appliedGain)
        return result
    }

    // Which output method this track speaks through, and why when it is not the saved one.
    private fun reportTrackOpened(
        opened: OpenedTrack,
        isViaFallback: Boolean,
        routePref: AssistantOutputRoute,
        out: AudioTrack,
        appliedGain: Float,
    ) {
        if (!AudioMonitor.isOn) return
        val saved = runCatching(savedMethod).getOrNull()
        val used = trackMethod
        val difference = when {
            saved == null -> null
            used == null && saved.usesCommunicationMode -> "set-aside-for-call"
            used != saved -> "other-method"
            opened.requested != saved.candidate -> "saved-candidate-failed"
            else -> null
        }
        AudioMonitor.event("tts", "track-open") {
            listOf(
                "route" to routePref.prefValue,
                "saved" to saved?.prefValue,
                "method" to used?.prefValue,
                "differs" to difference,
                "call_active" to CallActivityProbe.active(),
                "candidate" to routeText(opened.requested),
                "via_fallback" to isViaFallback,
                "allows_fallback" to allowsFallback,
                "stream" to opened.stream,
                "usage" to opened.usage,
                "rate" to out.sampleRate,
                "buffer_frames" to out.bufferSizeInFrames,
                "gain" to appliedGain,
                "device" to deviceLabel(out.routedDevice),
            )
        }
        if (difference != null) AudioMonitor.requestSystemDump("not-saved-method")
    }

    private fun candidatesFor(
        routePref: AssistantOutputRoute,
        saved: AssistantOutputMethod?,
    ): List<RouteCandidate> {
        if (!allowsFallback && saved != null) return listOf(saved.candidate)
        return VoiceAudioPrefs.trackCandidates(routePref, LegacyHeadUnit.isAndroid10, saved)
    }

    // Publishes the stream of the opened track to the media policy and logs it when it changed.
    // A confirmed method was heard with the media volume at zero, so it never shares that stream,
    // whatever the framework maps it to. One that needs the voice mode only proved that while the
    // mode is on, and then the media policy leaves the volume alone anyway.
    private fun publishOpenedStream(candidate: RouteCandidate, routePref: AssistantOutputRoute) {
        val record = speechStream ?: return
        val saved = method()
        val hasOwnVolume = saved != null && !saved.usesVoiceMode && saved.candidate == candidate
        val stream = if (hasOwnVolume) null else VoiceAudioPrefs.streamTypeForCandidate(candidate)
        if (record.publish(stream, routePref)) {
            Log.i(TAG, "speech stream resolved: stream=$stream ${routeText(candidate)} route=${routePref.prefValue}")
        }
    }

    private data class ChosenTrack(
        val candidate: RouteCandidate,
        val track: AudioTrack,
        val viaFallback: Boolean,
    )

    private data class FallbackOutcome(
        val candidate: RouteCandidate?,
        val track: AudioTrack,
    )

    /**
     * Resolves the first initialized track across [candidates] in route order.
     *
     * The first candidate is tried through [createTrackWithFallback]; any exception or
     * uninitialized track moves to the remaining candidates in order. Uninitialized tracks are
     * always released, including one rejected before a later candidate initializes.
     */
    private fun resolveTrack(
        candidates: List<RouteCandidate>,
        format: AudioFormat,
        bufLen: Int,
    ): ChosenTrack {
        val primary = candidates.first()
        return createTrackWithFallback(
            primary = {
                newTrack(primary.toAudioAttributes(), format, bufLen)
                    .takeIfInitialized()
                    ?.let { ChosenTrack(primary, it, viaFallback = false) }
            },
            fallback = {
                val outcome = resolveFallbackTrack(candidates.drop(1), format, bufLen)
                ChosenTrack(outcome.candidate ?: primary, outcome.track, viaFallback = true)
            },
        )
    }

    /** Tries fallback candidates in order; returns an initialized track or the last failure. */
    private fun resolveFallbackTrack(
        candidates: List<RouteCandidate>,
        format: AudioFormat,
        bufLen: Int,
    ): FallbackOutcome {
        var unresolved: AudioTrack? = null
        var failure: Throwable? = null
        for (candidate in candidates) {
            val attempt = runCatching { newTrack(candidate.toAudioAttributes(), format, bufLen) }
            val track = attempt.getOrNull()
            when {
                track == null -> failure = attempt.exceptionOrNull()
                track.state == AudioTrack.STATE_INITIALIZED -> {
                    unresolved?.let { runCatching { it.release() } }
                    return FallbackOutcome(candidate, track)
                }
                else -> {
                    unresolved?.let { runCatching { it.release() } }
                    unresolved = track
                }
            }
        }
        val lastResolved = unresolved ?: failure?.let { throw it } ?: error("audio track bad state")
        return FallbackOutcome(null, lastResolved)
    }

    private fun sanitizedGain(): Float {
        val value = gain()
        return if (value.isFinite()) value.coerceIn(0f, 1f) else 1f
    }

    private fun routeText(candidate: RouteCandidate): String = when (candidate) {
        is RouteCandidate.Stream -> "stream=${candidate.streamType}"
        is RouteCandidate.Usage -> "usage=${candidate.usage}"
    }

    private fun newTrack(attrs: AudioAttributes, format: AudioFormat, bufLen: Int) = AudioTrack(
        attrs, format, bufLen, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
    )

    private fun AudioTrack.takeIfInitialized(): AudioTrack? =
        if (state == AudioTrack.STATE_INITIALIZED) this
        else { runCatching { release() }; null }

    // Not private: awaitDrain is a pure poll loop exercised directly by SherpaTtsEngineTest
    // (no real AudioTrack/JNI needed) to pin the barge-in-frees-the-worker-promptly behaviour.
    companion object {
        private const val TAG = "SherpaTtsEngine"
        // Fallback TTS output stream if the BYD Voice stream is rejected. Accessibility has an
        // independent volume (public API since 26). Single constant so a firmware that aliases
        // ACCESSIBILITY back onto MUSIC can be moved to a fallback (USAGE_NOTIFICATION_EVENT /
        // USAGE_ALARM) in one edit.
        internal val TTS_USAGE = AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
        // BYD custom stream behind the DiLink UI "Voice" volume slider.
        internal const val BYD_STREAM_BTTS = 17
        // Navigation stream: the assistant's voice on Android 10 head units (PR #261), where the
        // speech followed the music volume; this one has a volume of its own.
        internal const val BYD_STREAM_NAVI = 14

        /** The legacy stream the assistant's track asks for first. */
        internal fun primaryStreamType(legacyHeadUnit: Boolean): Int =
            if (legacyHeadUnit) BYD_STREAM_NAVI else BYD_STREAM_BTTS

        /** The usage of the fallback track when the firmware rejects [primaryStreamType]. */
        internal fun fallbackUsage(legacyHeadUnit: Boolean): Int =
            if (legacyHeadUnit) AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE else TTS_USAGE

        /** Frames of rendered inter-message silence at [sampleRate] Hz (INV-409); the pause writer
         *  and the local timeline seam tests share this arithmetic. */
        internal fun interMessagePauseFrames(sampleRate: Int): Int =
            (sampleRate.toLong() * TtsEngine.INTER_MESSAGE_PAUSE_MS / 1000L).toInt()

        // The track buffer holds this many seconds of audio so a whole sentence's blocking write
        // returns while the sentence is still playing -- the worker then synthesizes the NEXT
        // sentence in parallel with playback, which removes the inter-sentence pauses (Wave P).
        internal const val TRACK_LOOKAHEAD_SECONDS = 8

        // Bytes per frame of the track's PCM_FLOAT mono format.
        internal const val FLOAT_FRAME_BYTES = 4

        /** Bytes for the AudioTrack buffer: [TRACK_LOOKAHEAD_SECONDS] of float mono audio,
         *  floored at 4x the device minimum so tiny sample rates keep the old headroom.
         *  When the start threshold cannot be lowered (API < 31, [thresholdAdjustable] false)
         *  the lookahead buffer would never fill from a short utterance and playback would
         *  never start (see createTrack) -- keep the old small buffer there instead. */
        internal fun trackBufferBytes(sampleRate: Int, minBufBytes: Int, thresholdAdjustable: Boolean = true): Int =
            if (thresholdAdjustable) maxOf(4 * minBufBytes, sampleRate * 4 * TRACK_LOOKAHEAD_SECONDS)
            else 4 * minBufBytes

        /** Start-playback threshold in frames: one device-minimum buffer (~80 ms at 22050 Hz).
         *  A sub-threshold utterance never starts playing at all (MODE_STREAM has no
         *  end-of-data signal short of stop(), which this engine avoids), so the threshold must
         *  sit below the shortest real utterance -- every synthesized word and online PCM clip
         *  is far longer than one min-buffer. Not lower still: one min-buffer of priming guards
         *  the freshly started track against an instant underrun before the rest of the
         *  blocking write lands. Pure so it is unit-testable. */
        internal fun startThresholdFrames(minBufBytes: Int, bytesPerFrame: Int): Int =
            (minBufBytes / bytesPerFrame.coerceAtLeast(1)).coerceAtLeast(1)

        /** Try the BYD Voice-stream track first; any exception or null (uninitialized track)
         *  falls back to the accessibility route. Pure so it is unit-testable without JNI. */
        internal fun <T : Any> createTrackWithFallback(primary: () -> T?, fallback: () -> T): T =
            runCatching { primary() }.getOrNull() ?: fallback()

        /** Pure decision seam for playPcm's track reuse: true when the currently held track's
         *  sample rate does not match the requested one, meaning it must be released and
         *  recreated. Kept out of playPcm itself because the real recreation path touches
         *  AudioTrack/AudioFormat.Builder, which is not constructible on the JVM unit test stub
         *  jar (same seam pattern as accumulateSentence/writeSentence). */
        internal fun shouldRecreateTrack(currentSampleRate: Int, requestedSampleRate: Int): Boolean =
            currentSampleRate != requestedSampleRate

        /** True when a same-rate track last owned by [ownerGen] still carries unplayed audio
         *  from that older generation and must be discarded instead of reused by [claimGen]:
         *  a pending playback target from another generation, an active audible floor, or
         *  buffered frames past the playback head. A track already claimed by [claimGen] is
         *  always reusable so a live queue keeps appending sentences to one track. */
        internal fun shouldDiscardStaleTrack(
            ownerGen: Int,
            claimGen: Int,
            pendingGen: Int?,
            floorActive: Boolean,
            bufferedFramesRemain: Boolean,
        ): Boolean = ownerGen != claimGen &&
            ((pendingGen != null && pendingGen != claimGen) || floorActive || bufferedFramesRemain)

        /** Pure outcome decision for [playPcm]: a write covering all expected frames is real
         *  sound; a short write (dead route, wrong stream, HAL refusing) is silence and must
         *  surface as failure so [com.bydmate.app.voice.online.TtsRouter] can drop the rest of
         *  the reply (online failures stay silent, never swapped to the offline voice). A
         *  generation bump mid-write is a deliberate user interruption -- the user heard speech
         *  and barged in -- so it is never treated as failure. */
        internal fun playbackOutcome(written: Int, expected: Int, interrupted: Boolean): Boolean =
            interrupted || written >= expected

        // PCM cache bounds: short fixed phrases only (announce keys such as done and not-understood, persona lines). A
        // 40-char phrase is ~2-3 s of float mono audio (~200 KB at 22050 Hz), so the full 32
        // entries cost a few MB at worst -- affordable on a 12 GB head unit, and the LRU keeps
        // only what is actually being repeated.
        internal const val PCM_CACHE_MAX_ENTRIES = 32
        internal const val PCM_CACHE_MAX_CHARS = 40

        /** Only short utterances are cached: long ones are one-off answers, not the repeated
         *  fixed phrases the cache exists for, and each costs hundreds of kilobytes. */
        internal fun pcmCacheable(text: String): Boolean = text.length <= PCM_CACHE_MAX_CHARS

        /** Every input the synthesized samples depend on: the voice model and its speaker, the
         *  synthesis speed, liveliness (noiseScale/noiseScaleW, baked into the engine by
         *  createTts), the engine's output rate and the tuning profile version. Keyed on the
         *  ALREADY stress-marked text, not the raw one -- [RuStressMarker] returns text
         *  unchanged until its dictionary finishes loading, so a phrase synthesized in that
         *  window must not be replayed for the marked pronunciation later. Pure so it is
         *  unit-testable without JNI. */
        @Suppress("LongParameterList") // pure synthesis-input tuple, unit-tested without JNI
        internal fun pcmCacheKey(
            voiceId: String,
            speakerId: Int,
            speed: Float,
            liveliness: Int,
            sampleRate: Int,
            synthesisText: String,
            language: VoiceLanguage = VoiceLanguage.RU,
            tuningVersion: Int = TtsTuning.VERSION,
        ): String = "$voiceId|$speakerId|$speed|$liveliness|$sampleRate|${language.code}|v$tuningVersion|$synthesisText"

        /** PIPER archives need espeak-ng-data/ for phonemization; the VITS_MULTI archive ships
         *  no espeak data and errors if pointed at a non-existent dir, so pass "" for it. */
        internal fun dataDirFor(engine: TtsVoiceEngine, modelDir: String): String =
            if (engine == TtsVoiceEngine.PIPER) "$modelDir/espeak-ng-data" else ""

        /** Dictionary stress marking is Russian-only and VITS_MULTI-only: VITS_MULTI needs '+',
         *  while Supertonic and PIPER stay untouched. Pure so the routing seam is unit-testable
         *  without JNI. */
        internal fun textForSynthesis(
            engine: TtsVoiceEngine,
            text: String,
            mark: (String, RuStressMarker.Style) -> String,
            language: VoiceLanguage = VoiceLanguage.RU,
        ): String = if (language == VoiceLanguage.RU && engine == TtsVoiceEngine.VITS_MULTI) {
            mark(text, RuStressMarker.Style.PLUS)
        } else {
            text
        }

        /** Extra GenerationConfig params passed to Supertonic (including Russian); null for
         *  VITS_MULTI and PIPER. */
        internal fun generationExtra(engine: TtsVoiceEngine, language: VoiceLanguage): Map<String, String>? {
            if (engine != TtsVoiceEngine.SUPERTONIC) return null
            val lang = language.supertonicLang ?: return null
            return mapOf("lang" to lang)
        }

        /** Runs synthesis via [generate] (stands in for OfflineTts.generateWithCallback in
         *  production), buffering every chunk instead of writing it to the track as it streams
         *  in, then returns the whole sentence as one merged buffer -- or null if [stillCurrent]
         *  ever went false, meaning stop()/a newer speak() superseded this job and nothing should
         *  be written at all. Pure so the accumulate-then-write ordering and the mid-synthesis
         *  stop case are unit-testable without a real AudioTrack/JNI (same seam pattern as
         *  [awaitDrain]). */
        internal fun accumulateSentence(
            generate: (onChunk: (FloatArray) -> Int) -> Unit,
            stillCurrent: () -> Boolean,
        ): FloatArray? {
            val chunks = mutableListOf<FloatArray>()
            generate { samples ->
                if (!stillCurrent()) 0
                else { chunks.add(samples); 1 }
            }
            if (!stillCurrent()) return null
            val merged = FloatArray(chunks.sumOf { it.size })
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(merged, offset)
                offset += chunk.size
            }
            return merged
        }

        /** Publishes the playback target/wall-clock floor via [publish] BEFORE calling [write],
         *  then retracts via [retract] with the written frame count if [stillCurrent] went false
         *  while the write was blocked. A superseded write that still landed frames leaves them
         *  queued in the track, so callers keep the audible floor when `written > 0` (a `stop()`
         *  landing mid-write already zeroes both fields itself); retract() also catches a
         *  same-thread reload() that bumped the generation without touching either field. Pure so
         *  the publish-before-write ordering and the retract-on-supersession behaviour are
         *  unit-testable without a real AudioTrack/JNI (same seam pattern as
         *  [accumulateSentence]/[awaitDrain]). */
        internal fun writeSentence(
            samples: FloatArray,
            write: (FloatArray) -> Int,
            publish: () -> Unit,
            stillCurrent: () -> Boolean,
            retract: (written: Int) -> Unit,
        ): Int {
            publish()
            val written = write(samples)
            if (!stillCurrent()) retract(written)
            return written
        }

        // How long a model that need not stay loaded survives its last use.
        internal const val MODEL_IDLE_RELEASE_MS = 60_000L

        // playPcmStream tuning: pre-roll before play(), pause margin ahead of the wall-clock floor,
        // no-chunk stall limit, queue poll interval and a caller-side hang rescue.
        internal const val STREAM_PREROLL_MS = 300
        // Longest pre-roll to resume a paused stream, and longest one a new stream starts with.
        internal const val STREAM_PREROLL_MAX_MS = 1_500
        internal const val STREAM_INITIAL_PREROLL_MAX_MS = 1_200
        internal const val STREAM_STARVE_MARGIN_MS = 150L
        private const val STREAM_POLL_MS = 40L

        // Hang rescue only, NOT a stream cap: the pump ends on the end marker or the stall limit,
        // so this bound is never reached by a healthy stream of any length.
        internal const val STREAM_WAIT_BOUND_MS = 15 * 60_000L

        // Last-resort "no chunk at all" hang rescue for a backend stream that never writes its
        // end marker and ignores cancellation; healthy streams end via the marker or a short
        // write long before this. Barge-in does not wait for it -- the generation check ends
        // the pump within one poll.
        internal const val STREAM_STALL_MS = 60_000L

        // Longer than the pump's own stall limit, so it only rescues a write that never returns.
        private const val RECORDING_WATCH_MS = STREAM_STALL_MS + 5_000L

        /** What [pumpStream] did. [played] = the stream reached its end marker with every received
         *  frame written, and there was something to write. */
        internal class StreamPumpResult(
            val framesWritten: Long,
            val framesReceived: Long,
            val pauses: Int,
            val stalled: Boolean,
            val ended: Boolean,
            /** The pre-roll in force at the end, raised by every pause. */
            val prerollFrames: Int,
        ) {
            val played: Boolean get() = ended && framesWritten > 0 && framesWritten >= framesReceived
        }

        /** The initial pre-roll of the online stream after one that started with [currentMs]: a
         *  stream with [pauses] doubles it up to [STREAM_INITIAL_PREROLL_MAX_MS], one that
         *  [ended] without any halves it down to [STREAM_PREROLL_MS]; a stream cut short without
         *  pauses says nothing and leaves it. */
        internal fun nextStreamPrerollMs(currentMs: Int, pauses: Int, ended: Boolean): Int = when {
            pauses > 0 -> (currentMs * 2).coerceAtMost(STREAM_INITIAL_PREROLL_MAX_MS)
            ended -> (currentMs / 2).coerceAtLeast(STREAM_PREROLL_MS)
            else -> currentMs
        }

        /** Feeds chunks from [next] (null = nothing within [pollMs], EMPTY = end of stream) into
         *  the track under the DiLink audio rules: play() only once [prerollFrames] are buffered
         *  (or the stream ended shorter), since a playing track with nothing to play gets disabled
         *  by AudioFlinger and never recovers; for the same reason pause() when no chunk came and
         *  the written audio is about to run out ([audibleUntil] minus [STREAM_STARVE_MARGIN_MS]),
         *  then play() again only after a fresh pre-roll, doubled by every pause up to
         *  [maxPrerollFrames] (not below [prerollFrames]; the default never grows). The end marker
         *  flushes whatever the pre-roll. flush() is never called. Ends on supersession, a short
         *  write, the end marker, or [stallMs] without a chunk. Pure so it is unit-testable
         *  without AudioTrack/JNI (same seam pattern as [writeSentence]). */
        @Suppress("LongParameterList") // pure seam: track ops and clocks are injected for tests
        internal fun pumpStream(
            next: (pollMs: Long) -> FloatArray?,
            prerollFrames: Int,
            initiallyPlaying: Boolean,
            play: () -> Unit,
            pause: () -> Unit,
            write: (FloatArray) -> Int,
            audibleUntil: () -> Long,
            stillCurrent: () -> Boolean,
            now: () -> Long,
            stallMs: Long,
            pollMs: Long,
            maxPrerollFrames: Int = prerollFrames,
        ): StreamPumpResult {
            val pump = StreamPump(prerollFrames, maxPrerollFrames, initiallyPlaying, play, pause, write)
            var stalled = false
            var lastChunkAt = now()
            while (stillCurrent() && !pump.done && !stalled) {
                val chunk = next(pollMs)
                // A stop() during the blocking poll paused and released the track: never touch it again.
                if (!stillCurrent()) break
                if (chunk != null) {
                    lastChunkAt = now()
                    pump.take(chunk)
                } else if (now() - lastChunkAt >= stallMs) {
                    stalled = true
                }
                // Every iteration, not only on an empty poll: chunks that trickle in carrying less
                // audio than the time between them drain the buffer just the same.
                if (!stalled && pump.starving(now(), audibleUntil())) pump.park()
            }
            // A stall while parked would leave the written tail stuck in a paused track, and the
            // drain wait after the pump would watch a head that never moves: resume it to play out.
            if (stalled && stillCurrent()) pump.resumeParked()
            return StreamPumpResult(
                pump.written, pump.received, pump.pauses, stalled, pump.ended && !pump.shortWrite, pump.prerollFrames,
            )
        }

        /** Buffering and track state of one [pumpStream] run. */
        private class StreamPump(
            var prerollFrames: Int,
            private val maxPrerollFrames: Int,
            var playing: Boolean,
            private val play: () -> Unit,
            private val pause: () -> Unit,
            private val write: (FloatArray) -> Int,
        ) {
            private val pending = ArrayList<FloatArray>()
            private var pendingFrames = 0
            var written = 0L
            var received = 0L
            var pauses = 0
            var ended = false
            var shortWrite = false
            val done: Boolean get() = ended || shortWrite

            fun take(chunk: FloatArray) {
                ended = chunk.isEmpty()
                if (!ended) pending += chunk
                pendingFrames += chunk.size
                received += chunk.size
                if (playing || ended || pendingFrames >= prerollFrames) flush()
            }

            fun starving(nowMs: Long, audibleUntilMs: Long): Boolean =
                !done && playing && nowMs >= audibleUntilMs - STREAM_STARVE_MARGIN_MS

            fun park() {
                pause()
                playing = false
                pauses++
                prerollFrames = (prerollFrames * 2).coerceAtMost(maxOf(prerollFrames, maxPrerollFrames))
            }

            fun resumeParked() {
                if (playing || pauses == 0) return
                play()
                playing = true
            }

            private fun flush() {
                // At the end marker a paused track still holding its unplayed tail resumes too.
                if (!playing && (pendingFrames > 0 || written > 0)) {
                    play()
                    playing = true
                }
                if (pendingFrames == 0) return
                val samples = if (pending.size == 1) pending[0] else merge()
                pending.clear()
                pendingFrames = 0
                val n = write(samples)
                if (n > 0) written += n
                shortWrite = n < samples.size
            }

            private fun merge(): FloatArray {
                val merged = FloatArray(pendingFrames)
                var offset = 0
                for (chunk in pending) {
                    chunk.copyInto(merged, offset)
                    offset += chunk.size
                }
                return merged
            }
        }

        private const val DRAIN_POLL_MS = 20L

        // Safety margin on top of the computed remaining-audio duration: covers buffer priming
        // and route-switch latency without re-introducing multi-second deafness.
        internal const val DRAIN_MARGIN_MS = 700L

        // Backstop for the drain wait. Must cover the FULL track buffer at the SLOWEST playback
        // speed: at the 0.5x floor of effectivePlaybackRate a buffer of TRACK_LOOKAHEAD_SECONDS
        // source frames sounds for twice that wall-clock, and the remaining-frames math below
        // can never legitimately exceed that plus the margin -- anything above this cap is a
        // math error, not audio. The old 5s cap predated the 8s buffer: a healthy >4.3s
        // utterance timed out mid-tail and the post-drain pause() would have cut real speech.
        internal const val DRAIN_TIMEOUT_MS = TRACK_LOOKAHEAD_SECONDS * 2 * 1_000L + DRAIN_MARGIN_MS

        /** Drain timeout for all three playback paths, derived from the audio actually remaining
         *  in the track buffer ([targetFrames] - [currentFrames]) instead of wall-clock elapsed
         *  time. Wall-clock lies twice here: LLM gaps between queued sentences would collapse an
         *  elapsed-based timeout to 0 while the tail still plays, and the 8s buffer lets the
         *  blocking write return seconds before the audio has sounded. playbackHeadPosition does
         *  not advance on some DiLink routes (field defect APK 336), so the wait stays bounded by
         *  how long the buffered audio can actually take to play, plus a margin. */
        internal fun queueDrainTimeoutMs(targetFrames: Long, currentFrames: Long, sampleRate: Int): Long {
            val remainingMs = (targetFrames - currentFrames).coerceAtLeast(0L) * 1000L / sampleRate.coerceAtLeast(1)
            return (remainingMs + DRAIN_MARGIN_MS).coerceAtMost(DRAIN_TIMEOUT_MS)
        }

        /** Write-wait timeout for [playPcm]: AudioTrack.write(WRITE_BLOCKING) proceeds in real
         *  time, so duration + 2 s headroom is generous. Floor of 3 s covers route-switch latency
         *  and very short clips. Pure so it is unit-testable. */
        internal fun pcmWriteTimeoutMs(expectedFrames: Int, sampleRate: Int): Long {
            val durationMs = expectedFrames.toLong() * 1_000L / sampleRate.coerceAtLeast(1)
            return maxOf(3_000L, durationMs + 2_000L)
        }

        /** Pessimistic write-wait rescue bound for [playPcm]: the bound is a hang-rescue, not a
         *  precision timer. Speedup (e.g. 2.0x) does NOT shorten the bound -- if the HAL rejects
         *  PlaybackParams, the write falls back to 1.0x speed and the bound must cover that.
         *  Slowdown (0.5x) is accepted as given and lengthens the bound. Pure so it is unit-testable. */
        internal fun writeWaitBoundMs(sampleCount: Int, sampleRate: Int, requestedRate: Float): Long {
            // Clamp speedup to 1.0x for the bound: if HAL rejects 2.0x, write takes the full
            // 1.0x duration. Slowdown passes through: at 0.5x the write takes ~2x nominal.
            val boundRate = requestedRate.coerceAtMost(1.0f)
            return pcmWriteTimeoutMs(sampleCount, effectivePlaybackRate(sampleRate, boundRate))
        }

        /** Pure seam for the effective sample rate after time-stretch: at speed 1.5, 24000 Hz
         *  audio plays in 2/3 of the real time, so the wall-clock floor and drain timeout must
         *  shrink proportionally. Non-finite and zero inputs (corrupt settings store) fall back
         *  to 1.0 so the math reduces identically to the no-rate case. */
        internal fun effectivePlaybackRate(base: Int, speed: Float): Int {
            val clamped = if (speed.isFinite() && speed > 0f) speed.coerceIn(0.5f, 2.0f) else 1.0f
            return (base * clamped).toInt()
        }

        /** Pure poll loop: waits until [now] reaches the [audibleUntil] floor, bailing out once
         *  [stillCurrent] goes false; [maxWaitMs] bounds it against a floor gone wrong. */
        @Suppress("LongParameterList") // seams, like awaitDrain
        internal fun awaitAudibleFloor(
            audibleUntil: () -> Long,
            maxWaitMs: Long,
            pollMs: Long,
            stillCurrent: () -> Boolean,
            now: () -> Long,
            sleep: (Long) -> Unit = Thread::sleep,
        ) {
            val giveUpAt = now() + maxWaitMs
            while (stillCurrent()) {
                val t = now()
                if (t >= audibleUntil() || t >= giveUpAt) return
                sleep(pollMs)
            }
        }

        /** Pure poll loop: waits for [currentFrames] to reach [targetFrames], bailing out
         *  immediately once [stillCurrent] goes false (a newer speak()/stop() already owns the
         *  speaking flag) rather than spinning until [timeoutMs]. [sleep]/[now] are seams so
         *  tests can prove the bail-out without a real clock or AudioTrack. */
        internal fun awaitDrain(
            targetFrames: Long,
            timeoutMs: Long,
            pollMs: Long,
            currentFrames: () -> Long,
            stillCurrent: () -> Boolean,
            sleep: (Long) -> Unit = Thread::sleep,
            now: () -> Long = System::currentTimeMillis,
        ) {
            val deadline = now() + timeoutMs
            while (now() < deadline) {
                if (!stillCurrent()) return
                if (currentFrames() >= targetFrames) return
                sleep(pollMs)
            }
        }
    }
}
