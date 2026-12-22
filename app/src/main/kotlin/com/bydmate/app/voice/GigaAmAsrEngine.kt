package com.bydmate.app.voice

import android.util.Log
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineCanaryModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Isolates all sherpa-onnx JNI recognizer access behind primitive-only signatures so unit
 *  tests never load com.k2fsa.sherpa.onnx.* (its companion init calls System.loadLibrary and
 *  crashes the JVM, same reason SherpaTtsEngine isolates OfflineTts). */
internal interface RecognizerHandle {
    /** Runs one CTC decode pass over a full utterance and returns the transcript ("" if none). */
    fun decode(samples: FloatArray): String
    fun close()
}

/** Isolates all sherpa-onnx JNI VAD access behind primitive-only signatures. */
internal interface VadHandle {
    fun acceptWaveform(samples: FloatArray)
    fun isSpeechDetected(): Boolean
    fun empty(): Boolean
    /** Oldest queued speech segment's samples; caller must pop() after consuming it. */
    fun front(): FloatArray
    fun frontWithStart(): Pair<Long, FloatArray> = 0L to front()
    fun pop()
    /** Ends the speech segment in progress now, as if silence had followed (road noise, see
     *  NoiseEndpointer). Default no-op so test fakes need not implement it. */
    fun flush() {}
    /** Clears lingering triggered state and resets the native sample index to 0 after [flush].
     *  Default no-op so test fakes need not implement it. */
    fun reset() {}
    fun close()

    /** Millisecond minimum silence this handle was built with; a warm spare VAD built for another
     *  threshold is rebuilt instead of reused. Default matches the engine's 800 ms default. */
    val minSilenceMs: Int get() = GigaAmAsrEngine.VAD_MIN_SILENCE_MS
}

// Minimum Kaldi fbank window: 25 ms at 16 kHz. Shorter inputs produce an empty feature tensor in JNI.
private const val MIN_FBANK_SAMPLES = 400

/**
 * sherpa model config for whatever spec [modelManager] holds; the feature config and decoding
 * method stay in the handle. Every path it reads must already be on disk — this maps the spec,
 * it neither downloads nor waits. Whisper gets its own branch because the language the engine
 * decodes into is a property of the config, not a runtime argument; Canary keeps src == tgt so
 * the model transcribes instead of translating; NeMo transducers (Parakeet) load encoder,
 * decoder and joiner with the spec's `modelType`.
 */
internal fun sherpaModelConfig(modelManager: GigaAmModelManager): OfflineModelConfig = when {
    modelManager.isWhisper() -> OfflineModelConfig(
        whisper = OfflineWhisperModelConfig(
            encoder = modelManager.encoderPath(),
            decoder = modelManager.decoderPath(),
            // The archive is the multilingual tiny pair, so this field alone pins Dutch.
            language = modelManager.whisperLanguage(),
            task = "transcribe",
        ),
        tokens = modelManager.tokensPath(),
        numThreads = 4,
        provider = "cpu",
    )
    modelManager.isCanary() -> {
        val language = modelManager.canaryLanguage()
        OfflineModelConfig(
            canary = OfflineCanaryModelConfig(
                encoder = modelManager.encoderPath(),
                decoder = modelManager.decoderPath(),
                srcLang = language,
                tgtLang = language,
                usePnc = false,
            ),
            tokens = modelManager.tokensPath(),
            numThreads = 4,
            provider = "cpu",
        )
    }
    modelManager.isTransducer() -> OfflineModelConfig(
        transducer = OfflineTransducerModelConfig(
            encoder = modelManager.encoderPath(),
            decoder = modelManager.decoderPath(),
            joiner = modelManager.joinerPath(),
        ),
        tokens = modelManager.tokensPath(),
        modelType = modelManager.transducerModelType(),
        numThreads = 4,
        provider = "cpu",
    )
    else -> OfflineModelConfig(
        nemo = OfflineNemoEncDecCtcModelConfig(model = modelManager.modelPath()),
        tokens = modelManager.tokensPath(),
        numThreads = 4,
        provider = "cpu",
    )
}

internal class RealRecognizerHandle(modelManager: GigaAmModelManager) : RecognizerHandle {
    private val recognizer = OfflineRecognizer(
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = GigaAmAsrEngine.SAMPLE_RATE, featureDim = 80),
            modelConfig = sherpaModelConfig(modelManager),
            decodingMethod = "greedy_search",
        ),
    )

    override fun decode(samples: FloatArray): String {
        if (samples.size < MIN_FBANK_SAMPLES) return ""
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, GigaAmAsrEngine.SAMPLE_RATE)
            recognizer.decode(stream)
            recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    override fun close() = recognizer.release()
}

private class RealVadHandle(modelManager: GigaAmModelManager, private val silenceMs: Int) : VadHandle {
    // Trade-off: the default 800 ms threshold finalizes an utterance ~0.55s later than the
    // sherpa-onnx default (0.25s), a deliberate cost to stop mid-sentence splits (field defect
    // APK 335); the driver can tune it in Settings (assistant_silence_threshold_ms).
    private val vad = Vad(
        config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = modelManager.vadPath(),
                threshold = GigaAmAsrEngine.VAD_THRESHOLD,
                minSilenceDuration = silenceMs / 1000f,
                minSpeechDuration = GigaAmAsrEngine.VAD_MIN_SPEECH_SEC,
                maxSpeechDuration = GigaAmAsrEngine.VAD_MAX_SPEECH_SEC,
            ),
            sampleRate = GigaAmAsrEngine.SAMPLE_RATE,
        ),
    )

    override val minSilenceMs: Int get() = silenceMs

    override fun acceptWaveform(samples: FloatArray) = vad.acceptWaveform(samples)
    override fun isSpeechDetected(): Boolean = vad.isSpeechDetected()
    override fun empty(): Boolean = vad.empty()
    override fun front(): FloatArray = vad.front().samples
    override fun frontWithStart(): Pair<Long, FloatArray> = vad.front().let { it.start.toLong() to it.samples }
    override fun pop() = vad.pop()
    override fun flush() = vad.flush()
    override fun reset() = vad.reset()
    override fun close() = vad.release()
}

/**
 * Road noise can hold the VAD in "speech" past the end of a phrase ([NoiseEndpointer]); this ends
 * it by loudness against the cabin's own noise floor (quiet cabin: no change) and keeps the
 * counters of one collection for its `vad-summary` line: whether the VAD heard speech, how much,
 * and whether the noise floor had to end phrases. Speech and no segment is the road-noise case.
 */
private class NoiseGate(quietTailMs: Long) {
    private val endpointer = NoiseEndpointer(quietTailMs = quietTailMs)
    private var heardMs = 0L
    private var speechMs = 0L
    private var segments = 0
    private var flushes = 0

    /** True when the phrase must be ended now: the caller flushes the VAD. */
    fun endsPhrase(frame: ShortArray, inSpeech: Boolean): Boolean {
        val frameMs = frame.size * 1000L / GigaAmAsrEngine.SAMPLE_RATE
        heardMs += frameMs
        if (inSpeech) speechMs += frameMs
        if (endpointer.onFrame(NoiseEndpointer.rms(frame), frameMs, inSpeech) != NoiseEndpointer.Decision.FLUSH) return false
        flushes++
        Log.i("VoiceController", "vad end by noise floor: floor=${endpointer.floor.toInt()} loud_ms=${endpointer.lastLoudMs}")
        Trace.event(TraceArea.VOICE, "vad-endpoint", "floor" to endpointer.floor.toInt(), "loud_ms" to endpointer.lastLoudMs)
        return true
    }

    fun onSegment() {
        segments++
    }

    fun summary() {
        Trace.event(TraceArea.VOICE, "vad-summary", "heard_ms" to heardMs, "speech_ms" to speechMs,
            "segments" to segments, "noise_flushes" to flushes, "floor" to endpointer.floor.toInt(),
            "noisy" to endpointer.noisy)
    }
}

/** GigaAM v3 / v4 nemo-CTC recognizer segmented by a silero VAD, for the continuous voice
 *  session. The recognizer is cached across sessions (see cachedRecognizer below) since
 *  constructing it loads the model from disk; the VAD stays per-collection, created and
 *  released in transcribe()'s finally block, so neither cancellation nor a second collect can
 *  leak or clobber a VAD handle. With [warmVad] (Android 10 head units) that per-collection VAD
 *  is built ahead of the session instead of on its path, see spareVad. */
internal class GigaAmAsrEngine @Suppress("LongParameterList") constructor(
    private val modelManager: GigaAmModelManager,
    private val recognizerFactory: () -> RecognizerHandle = { RealRecognizerHandle(modelManager) },
    // Test seam: overrides the real VAD construction; null builds RealVadHandle with the
    // configured silence threshold (see silenceThresholdMs).
    private val vadFactory: (() -> VadHandle)? = null,
    private val loadGuard: AsrLoadGuard? = null,
    private val warmVad: Boolean = false,
    // Test seam: where the next spare VAD gets built.
    private val prewarmExecutor: Executor = Executor { task ->
        thread(name = "gigaam-vad-prewarm", isDaemon = true) { task.run() }
    },
    private val preRollMs: Int = 0,
    // Test seam: where the known-good hashes of freshly loaded files are taken (~230 MB read).
    private val integrityExecutor: Executor = Executor { task ->
        thread(name = "gigaam-integrity", isDaemon = true) { task.run() }
    },
    /** When non-null, segments from the local VAD go here instead of an offline recognizer. */
    private val cloudDecode: (suspend (FloatArray) -> Result<String>)? = null,
    /** Non-blocking readiness check for [cloudDecode] (checked by [isReady] in cloud mode). */
    private val cloudReady: () -> Boolean = { true },
    /** Configured silence threshold in ms (`assistant_silence_threshold_ms`), read when a VAD is
     *  built so a settings change applies from the next listening session without rebuilding the
     *  cached recognizer. */
    private val silenceThresholdMs: () -> Int = { VAD_MIN_SILENCE_MS },
    /** Live transcription (`assistant_live_transcription`), read when a session starts. Only
     *  local CTC models (GigaAM) emit [ContinuousAsrEvent.Partial]; cloud and non-CTC models
     *  (Whisper, Canary, transducers) never do. */
    private val partialsEnabled: () -> Boolean = { false },
    /** Extra teardown run by [release] (the cloud engine releases its local fallback decoder). */
    private val onRelease: () -> Unit = {},
) : ContinuousAsr {

    // A tripped guard means the last loads aborted the whole process from native code
    // (corrupt .onnx): reporting not-ready blocks every load path (warmUp and transcribe
    // both gate on isReady) until TrackingService has checked the files (AsrGuardRecovery) and reset it.
    override fun isReady(): Boolean =
        (if (cloudDecode != null) modelManager.isVadReady() && cloudReady() else modelManager.isReady()) &&
            loadGuard?.isTripped() != true

    // Cached across sessions: creating the recognizer loads the GigaAM model from disk (about a
    // second on the head unit; historically ~1.3 s for v3 on the 780G, field defect APK 337) —
    // paying that on every PTT press delayed both the music duck and the first listened words.
    // The VAD stays per-collection: it is cheap and stateful, so a fresh instance per session
    // is the safe reset.
    @Volatile private var cachedRecognizer: RecognizerHandle? = null

    // warmVad only: one VAD built ahead and not used yet (PR #261, DiLink 3.0 ATTO 3: building it
    // after the start cue swallowed the first words). A session takes it and owns it from then on
    // (closed in its finally), and the next one is built in the background. Written under this
    // engine's monitor; volatile so isWarm() reads it from the main thread without the monitor,
    // which a recognizer load can hold for seconds.
    @Volatile private var spareVad: VadHandle? = null
    private val spareInFlight = AtomicBoolean(false)

    override fun isWarm(): Boolean {
        if (!isReady()) return false
        if (!warmVad) return true
        val spare = spareVad ?: return false
        // A spare built for another silence threshold is stale: report not warm so the session
        // warm-waits and warmUp() replaces the spare instead of building on the listening path.
        val threshold = runCatching { clampedSilenceMs(silenceThresholdMs) }.getOrNull() ?: return false
        if (spare.minSilenceMs != threshold) return false
        return cloudDecode != null || cachedRecognizer != null
    }

    override fun requiresWarmBeforeListening(): Boolean = warmVad

    /** Pre-builds the cached recognizer (about a second cold load on the head unit; historically
     *  ~1.3 s for v3) so the first PTT's transcribe() starts the mic immediately instead of after
     *  model load (field defect: first words swallowed on the first session after app start).
     *  With [warmVad] also the spare VAD. In cloud mode only the spare VAD is built (no offline
     *  recognizer). */
    @Synchronized
    override fun warmUp() {
        if (!isReady()) return
        // A spare built before a silence-threshold change cannot serve the next session; retire
        // it here so the first PTT afterwards still finds a warm VAD (PR #261).
        if (warmVad) {
            val threshold = runCatching { clampedSilenceMs(silenceThresholdMs) }.getOrNull()
            spareVad?.takeIf { threshold == null || it.minSilenceMs != threshold }?.let { stale ->
                spareVad = null
                runCatching { stale.close() }
            }
        }
        if (cloudDecode != null) {
            if (warmVad && spareVad == null) runCatching { spareVad = buildVad() }
            return
        }
        val recognizer = runCatching { obtainRecognizer() }
        if (warmVad && recognizer.isSuccess && spareVad == null) runCatching { spareVad = buildVad() }
    }

    /**
     * Releases the cached recognizer and spare VAD. Must not run while a [transcribe] collection
     * is active: a collection's final or interim decode may still be executing on the shared
     * recognizer, so callers ([LanguageRoutedAsr]) defer release until in-flight sessions end.
     */
    @Synchronized
    override fun release() {
        cachedRecognizer?.let { runCatching { it.close() } }
        cachedRecognizer = null
        spareVad?.let { runCatching { it.close() } }
        spareVad = null
        runCatching { onRelease() }
    }

    /** Single synchronized build point for the shared recognizer: warmUp() and transcribe()
     *  both funnel through here, so a background warm-up racing a PTT session can never each
     *  load the GigaAM model and orphan the loser's handle. */
    @Synchronized
    private fun obtainRecognizer(): RecognizerHandle =
        cachedRecognizer ?: run {
            // Bracket the native load with the crash-loop guard: a corrupt model aborts
            // the process inside recognizerFactory() (SIGABRT from JNI), so only the
            // begin mark survives — that asymmetry is how the next start detects it.
            loadGuard?.noteLoadBegin(
                AsrLoadGuard.ARTIFACT_RECOGNIZER,
                modelManager.spec.id.takeIf { it.isNotBlank() },
            )
            val handle = recognizerFactory()
            loadGuard?.noteLoadSuccess(AsrLoadGuard.ARTIFACT_RECOGNIZER)
            recordIntegrity(model = true)
            handle.also { cachedRecognizer = it }
        }

    // Same crash-loop bracket as the recognizer: the silero VAD is a native .onnx load
    // too, and a corrupt file aborts the process the same way. Separate artifact key so
    // a successful recognizer load can't wipe the VAD's crash evidence. The real VAD reads the
    // configured silence threshold here, at construction of each per-session VAD.
    private fun buildVad(thresholdMs: Int = clampedSilenceMs(silenceThresholdMs)): VadHandle {
        loadGuard?.noteLoadBegin(AsrLoadGuard.ARTIFACT_VAD)
        val vad = vadFactory?.invoke() ?: RealVadHandle(modelManager, thresholdMs)
        loadGuard?.noteLoadSuccess(AsrLoadGuard.ARTIFACT_VAD)
        recordIntegrity(model = false)
        return vad
    }

    private val modelIntegrityQueued = AtomicBoolean(false)
    private val vadIntegrityQueued = AtomicBoolean(false)

    /** Once per process and file kind, off the load path: files the native loader just accepted
     *  get their SHA-256 recorded when none is (installs older than the hashes), so a later
     *  tripped load guard can tell a process kill from a corrupt file instead of deleting. */
    private fun recordIntegrity(model: Boolean) {
        val queued = if (model) modelIntegrityQueued else vadIntegrityQueued
        if (!queued.compareAndSet(false, true)) return
        runCatching {
            integrityExecutor.execute {
                runCatching { runBlocking { modelManager.recordIntegrityIfMissing(model) } }
                    .onFailure { Log.w(TAG, "integrity record failed: ${it.message}") }
            }
        }
    }

    /** Builds the next spare off the session's path. One build at a time; a failure only leaves
     *  the next session building its own VAD, as on other cars. */
    private fun prewarmNextVad() {
        if (!spareInFlight.compareAndSet(false, true)) return
        prewarmExecutor.execute {
            try {
                synchronized(this@GigaAmAsrEngine) {
                    if (spareVad == null && isReady()) {
                        runCatching { spareVad = buildVad() }
                            .onFailure { Log.w(TAG, "spare vad build failed", it) }
                    }
                }
            } finally {
                spareInFlight.set(false)
            }
        }
    }

    // VAD is a local of the flow builder, so each collection owns its own instance: a second
    // (even concurrent) collect can never clobber or double-release another collection's VAD.
    // The recognizer is shared (cachedRecognizer above) and deliberately outlives every
    // collection's finally block.
    override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
        if (!isReady()) return@flow
        val cloud = cloudDecode
        // All offline builds go through the synchronized obtainRecognizer(): warmUp() (fired from
        // TrackingService/SettingsViewModel outside VoiceController's busy gate) is a second
        // call site into this engine, so the old unsynchronized check-then-act could have
        // double-loaded the model and orphaned one handle.
        val recognizer = if (cloud == null) obtainRecognizer() else null
        val thresholdMs = clampedSilenceMs(silenceThresholdMs)
        val vadStartNs = System.nanoTime()
        val spare = if (warmVad) synchronized(this@GigaAmAsrEngine) { spareVad.also { spareVad = null } } else null
        // A spare VAD built for a different threshold cannot serve this session: warmVad units
        // prebuild one session ahead, so without this a settings change would lag one session.
        val reusable = spare?.takeIf { it.minSilenceMs == thresholdMs }
        if (spare != null && reusable == null) runCatching { spare.close() }
        val vad = reusable ?: buildVad(thresholdMs)   // recognizer is cached -- no paired close needed on this throw path
        val noise = NoiseGate(noiseQuietTailMs(thresholdMs))
        // Interim decodes re-run the local recognizer over the phrase so far; only local CTC
        // models support that shape (the offline recognizer has no partial API).
        val partialDecode = partialDecodeFor(recognizer, modelManager, cloud == null, partialsEnabled)
        try {
            // One line per session on every car: how long the session waited for its VAD, so a
            // normal drive shows whether newer head units need the spare too. Milliseconds only.
            val vadMs = (System.nanoTime() - vadStartNs) / NANOS_PER_MS
            Log.i(TAG, "vad ready: ms=$vadMs prebuilt=${reusable != null}")
            Trace.event(TraceArea.VOICE, "vad-ready", "ms" to vadMs, "prebuilt" to (reusable != null))
            if (warmVad) prewarmNextVad()
            val preRoll = if (preRollMs > 0) SpeechPreRoll(preRollMs * SAMPLE_RATE / 1000) else null
            val decoders = SegmentDecoders(partialDecode) { segment -> decodeSegment(segment, recognizer, cloud) }
            collectFrames(pcm, vad, preRoll, noise, decoders)
        } finally {
            noise.summary()
            vad.close()   // recognizer intentionally NOT closed: cached for the next session
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        // Recorded by LogRecorder: the VAD line belongs to the voice session's story.
        private const val TAG = "VoiceController"
        private const val NANOS_PER_MS = 1_000_000L

        // Silero VAD tuning against field defect APK 335: default threshold=0.5 clipped soft
        // speech onsets (a softly started phrase like "do you hear me"); default
        // minSilenceDuration=0.25s split phrases mid-sentence (a pause inside one sentence).
        // The min-silence value is the default of the configurable assistant_silence_threshold_ms
        // setting; VAD_MIN_SILENCE_MS and VAD_MIN_SILENCE_SEC are the same 800 ms value.
        internal const val VAD_THRESHOLD = 0.4f
        internal const val VAD_MIN_SILENCE_MS = 800
        internal const val VAD_MIN_SILENCE_SEC = VAD_MIN_SILENCE_MS / 1000f
        internal const val VAD_MIN_SPEECH_SEC = 0.25f
        internal const val VAD_MAX_SPEECH_SEC = 15.0f

        // The road-noise endpointer's quiet tail follows the configured silence threshold (the two
        // were both 800 ms before the setting existed), capped so a 10 s setting cannot disable
        // the noisy-cabin phrase flush that NoiseEndpointer exists for.
        private const val MIN_NOISE_QUIET_TAIL_MS = 300
        private const val MAX_NOISE_QUIET_TAIL_MS = 2_000

        /** The road-noise endpointer's quiet tail for [thresholdMs], clamped to 300..2000 ms. */
        internal fun noiseQuietTailMs(thresholdMs: Int): Long =
            thresholdMs.coerceIn(MIN_NOISE_QUIET_TAIL_MS, MAX_NOISE_QUIET_TAIL_MS).toLong()
    }
}

/** Decoders a [collectFrames] session uses: the optional interim re-decode and the final decode. */
private class SegmentDecoders(
    val partial: (suspend (FloatArray) -> String)?,
    val final: suspend (FloatArray) -> ContinuousAsrEvent?,
)

/** Drives per-frame VAD segmentation, road-noise flushing, live partials, and pre-roll alignment for one session. */
private suspend fun FlowCollector<ContinuousAsrEvent>.collectFrames(
    pcm: Flow<ShortArray>,
    vad: VadHandle,
    preRoll: SpeechPreRoll?,
    noise: NoiseGate,
    decoders: SegmentDecoders,
) = coroutineScope {
    val partials = decoders.partial?.let { LivePartialDecoder(this, GigaAmAsrEngine.SAMPLE_RATE, it) }
    var speaking = false
    var silentMs = 0L
    try {
        pcm.collect { shorts ->
            val frame = FloatArray(shorts.size) { i -> shorts[i] / 32768f }
            vad.acceptWaveform(frame)
            preRoll?.append(frame)
            val inSpeech = vad.isSpeechDetected()
            val flushed = noise.endsPhrase(shorts, inSpeech)
            if (flushed) vad.flush()
            if (inSpeech) {
                if (!speaking) {
                    preRoll?.speechStart()
                    speaking = true
                    silentMs = 0L
                    emit(ContinuousAsrEvent.SpeechStart)
                    partials?.start(frame)
                } else {
                    partials?.add(frame)
                }
                // Emitted from the collector coroutine: FlowCollector is not safe for concurrent
                // sends, the decoder only hands finished text over through its own channel.
                partials?.drain()?.let { emit(ContinuousAsrEvent.Partial(it)) }
            } else {
                silentMs += (shorts.size * 1000L) / GigaAmAsrEngine.SAMPLE_RATE
                emit(ContinuousAsrEvent.SilenceTick(silentMs))
            }
            while (!vad.empty()) {
                val segment = popSegment(vad, preRoll)
                speaking = false
                partials?.reset()
                val event = if (segment.isEmpty()) null else decoders.final(segment)
                if (segment.isNotEmpty()) noise.onSegment()
                emitSegment(event, hasPartialDecoder = partials != null)
            }
            if (flushed) {
                vad.reset()
                preRoll?.reset()
                partials?.reset()
                speaking = false
            }
        }
    } finally {
        partials?.reset()
    }
}

/** Emits a popped segment's final event, or clears interim text when the segment gave none. */
private suspend fun FlowCollector<ContinuousAsrEvent>.emitSegment(
    event: ContinuousAsrEvent?,
    hasPartialDecoder: Boolean,
) {
    when {
        event != null -> emit(event)
        hasPartialDecoder -> emit(ContinuousAsrEvent.PartialCleared)
    }
}

/** The configured silence threshold clamped to the setting's range; out-of-range values from
 *  the prefs or a defective supplier never reach the VAD. */
private fun clampedSilenceMs(read: () -> Int): Int =
    read().coerceIn(
        AssistantSettings.MIN_SILENCE_THRESHOLD_MS,
        AssistantSettings.MAX_SILENCE_THRESHOLD_MS,
    )

/** Interim decode hook for a local CTC session with live transcription on; null otherwise. */
private fun partialDecodeFor(
    recognizer: RecognizerHandle?,
    manager: GigaAmModelManager,
    isLocalSession: Boolean,
    enabled: () -> Boolean,
): (suspend (FloatArray) -> String)? {
    if (!isLocalSession || recognizer == null) return null
    if (!manager.spec.partialsCapable || !enabled()) return null
    return { samples -> recognizer.decode(samples) }
}

/** Pops one queued VAD segment, skipping [SpeechPreRoll.finish] for empty native slices. */
private fun popSegment(vad: VadHandle, preRoll: SpeechPreRoll?): FloatArray {
    if (preRoll == null) {
        val raw = vad.front()
        vad.pop()
        return raw
    }
    val (start, raw) = vad.frontWithStart()
    vad.pop()
    if (raw.isEmpty()) return raw
    return preRoll.finish(start, raw)
}

private suspend fun decodeSegment(
    segment: FloatArray,
    recognizer: RecognizerHandle?,
    cloud: (suspend (FloatArray) -> Result<String>)?,
): ContinuousAsrEvent? {
    if (cloud != null) {
        return cloud(segment).fold(
            onSuccess = { text -> text.takeIf { it.isNotBlank() }?.let { ContinuousAsrEvent.Utterance(it) } },
            onFailure = { err ->
                val reason = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                ContinuousAsrEvent.DecodeFailed(reason)
            },
        )
    }
    val text = recognizer!!.decode(segment)
    return text.takeIf { it.isNotBlank() }?.let { ContinuousAsrEvent.Utterance(it) }
}
