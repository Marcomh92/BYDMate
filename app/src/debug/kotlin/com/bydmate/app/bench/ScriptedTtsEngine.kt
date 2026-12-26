package com.bydmate.app.bench

import android.util.Log
import com.bydmate.app.voice.MediaCodecRecordingDecoder
import com.bydmate.app.voice.RecordingDecoder
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceRecording
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/**
 * Debug-only scripted speech engine (W-01): no model and no audio output, but each utterance
 * lasts a realistic time and is logged, so announcements and replies run without keys.
 *
 * One utterance plays for [scriptedDurationMs] of its text (or [durationOf]); stopping or a newer
 * utterance supersedes it and drops queued speech, like the real engine. Log lines (tag
 * [BenchControlReceiver.TAG]): `BENCH speech id=<n> chars=<n> durationMs=<n> text=<text>` when
 * playback starts and `BENCH speech_end id=<n> stopped=<true|false>` when it ends. A recording is really
 * decoded and logged as `BENCH recording msg=<n> ... durationMs=<n> peak=<n> failed=<true|false>`.
 */
class ScriptedTtsEngine(
    private val log: (String) -> Unit = { message -> Log.i(BenchControlReceiver.TAG, message) },
    private val durationOf: (String) -> Long = ::scriptedDurationMs,
    private val decoder: RecordingDecoder = MediaCodecRecordingDecoder(),
) : TtsEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private val nextSpeechId = AtomicLong(0L)
    private val _speaking = MutableStateFlow(false)
    private var activePlayback: Playback? = null

    override val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    override fun isReady(): Boolean = true

    override fun speak(text: String): Boolean = speak(text, null)

    override fun speak(text: String, onAudioStarted: (() -> Unit)?): Boolean {
        if (text.isBlank()) return false
        val playback = replacePlayback()
        playback.job = scope.launch { runSpeech(playback, text, onAudioStarted) }
        return true
    }

    override fun stop() {
        val hadPlayback = synchronized(lock) {
            val previous = activePlayback
            activePlayback = null
            previous?.job?.cancel()
            _speaking.value = false
            previous
        }
        if (hadPlayback != null) log("BENCH stop")
    }

    override fun startQueue(): TtsEngine.SpeechQueue = startScriptedQueue()

    override fun startReadOutQueue(local: Boolean): TtsEngine.SpeechQueue = startScriptedQueue()

    private fun startScriptedQueue(): TtsEngine.SpeechQueue {
        val playback = replacePlayback()
        val queue = ScriptedQueue(playback)
        playback.job = scope.launch { queue.run() }
        return queue
    }

    private fun replacePlayback(): Playback = synchronized(lock) {
        activePlayback?.job?.cancel()
        _speaking.value = false
        Playback().also { activePlayback = it }
    }

    private fun isActive(playback: Playback): Boolean = synchronized(lock) { activePlayback === playback }

    /** Marks speech as playing for [playback]; false when a newer playback already replaced it. */
    private fun markSpeaking(playback: Playback): Boolean = synchronized(lock) {
        if (activePlayback !== playback) return false
        _speaking.value = true
        true
    }

    private fun finishPlayback(playback: Playback) {
        synchronized(lock) {
            if (activePlayback === playback) {
                activePlayback = null
                _speaking.value = false
            }
        }
    }

    private suspend fun runSpeech(playback: Playback, text: String, onAudioStarted: (() -> Unit)?) {
        val id = nextSpeechId.incrementAndGet()
        val durationMs = durationOf(text)
        if (!markSpeaking(playback)) return
        runCatching { onAudioStarted?.invoke() }
        log("BENCH speech id=$id chars=${text.length} durationMs=$durationMs text=$text")
        val stopped = try {
            delay(durationMs)
            false
        } catch (cancelled: CancellationException) {
            true
        }
        log("BENCH speech_end id=$id stopped=$stopped")
        finishPlayback(playback)
        if (stopped) throw CancellationException("superseded")
    }

    private inner class ScriptedQueue(private val playback: Playback) : TtsEngine.SpeechQueue {
        private val items = Channel<ScriptedQueueItem>(Channel.UNLIMITED)
        private val played = CompletableDeferred<Unit>()
        @Volatile
        private var listener: TtsEngine.SpeechQueue.MessageListener? = null
        @Volatile
        private var speechStartListener: (() -> Unit)? = null
        @Volatile
        private var finished = false

        override fun enqueue(text: String): Boolean {
            if (finished || text.isBlank() || !isActive(playback)) return false
            return items.trySend(ScriptedQueueItem.Text(text)).isSuccess
        }

        override fun enqueueRecording(recording: VoiceRecording): Boolean {
            if (finished || !isActive(playback)) return false
            return items.trySend(ScriptedQueueItem.Recording(recording)).isSuccess
        }

        override fun finish() {
            if (finished) return
            finished = true
            items.trySend(ScriptedQueueItem.Done)
        }

        override suspend fun awaitPlayed() {
            played.await()
        }

        override fun endMessage() {
            if (!finished && isActive(playback)) items.trySend(ScriptedQueueItem.Boundary)
        }

        override fun setSpeechStartListener(listener: (() -> Unit)?) {
            speechStartListener = listener
        }

        override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
            this.listener = listener
        }

        suspend fun run() {
            var currentMessageId = 0
            var messageStarted = false
            try {
                for (item in items) {
                    when (item) {
                        is ScriptedQueueItem.Text -> {
                            if (!messageStarted) {
                                messageStarted = true
                                runCatching { listener?.onMessageAudioStart(currentMessageId) }
                            }
                            speakOne(item.text, currentMessageId)
                        }
                        is ScriptedQueueItem.Recording ->
                            messageStarted = playRecording(item.recording, currentMessageId) || messageStarted
                        ScriptedQueueItem.Boundary -> {
                            if (messageStarted) {
                                runCatching { listener?.onMessageAudioEnd(currentMessageId) }
                                messageStarted = false
                            }
                            currentMessageId++
                        }
                        ScriptedQueueItem.Done -> break
                    }
                }
                if (messageStarted) runCatching { listener?.onMessageAudioEnd(currentMessageId) }
                _speaking.value = false
                runCatching { listener?.onDrained() }
            } catch (cancelled: CancellationException) {
                log("BENCH speech_queue stopped=true")
                throw cancelled
            } finally {
                played.complete(Unit)
                finishPlayback(playback)
            }
        }

        /**
         * Decodes [recording] with the production decoder and stays "playing" for as long as its
         * audio lasts. Returns false, and reports the failure, when nothing could be decoded.
         */
        private suspend fun playRecording(recording: VoiceRecording, messageId: Int): Boolean {
            val stream = decoder.open(recording)
            if (stream == null) {
                log("BENCH recording msg=$messageId bytes=${recording.bytes.size} failed=true")
                runCatching { listener?.onMessageAudioFailed(messageId) }
                return false
            }
            stream.use {
                markSpeaking(playback)
                runCatching { speechStartListener?.invoke() }
                runCatching { listener?.onMessageAudioStart(messageId) }
                var samples = 0L
                var peak = 0f
                while (true) {
                    val chunk = runInterruptible { it.chunks.take() }
                    if (chunk.isEmpty()) break
                    samples += chunk.size
                    peak = maxOf(peak, chunk.maxOf { sample -> abs(sample) })
                }
                val durationMs = samples * MS_PER_SECOND / it.sampleRate
                log(
                    "BENCH recording msg=$messageId bytes=${recording.bytes.size} mime=${recording.mimeType} " +
                        "rate=${it.sampleRate} durationMs=$durationMs peak=$peak failed=${it.isFailed}",
                )
                delay(durationMs)
                log("BENCH recording_end msg=$messageId")
                if (it.isFailed) runCatching { listener?.onMessageAudioFailed(messageId) }
            }
            return true
        }

        private suspend fun speakOne(text: String, messageId: Int) {
            val id = nextSpeechId.incrementAndGet()
            val durationMs = durationOf(text)
            markSpeaking(playback)
            runCatching { speechStartListener?.invoke() }
            log(
                "BENCH speech id=$id msg=$messageId chars=${text.length} " +
                    "durationMs=$durationMs text=$text",
            )
            delay(durationMs)
            log("BENCH speech_end id=$id msg=$messageId stopped=false")
        }
    }
}

/** Realistic duration of [text]: [BASE_MS] plus [PER_CHAR_MS] per character (about 150 wpm). */
fun scriptedDurationMs(text: String): Long = (BASE_MS + text.length * PER_CHAR_MS).coerceIn(MIN_MS, MAX_MS)

private class Playback {
    @Volatile
    var job: Job? = null
}

private sealed interface ScriptedQueueItem {
    data class Text(val text: String) : ScriptedQueueItem
    data class Recording(val recording: VoiceRecording) : ScriptedQueueItem
    data object Boundary : ScriptedQueueItem
    data object Done : ScriptedQueueItem
}

private const val MS_PER_SECOND = 1_000L
private const val BASE_MS = 400L
private const val PER_CHAR_MS = 65L
private const val MIN_MS = 400L
private const val MAX_MS = 30_000L
