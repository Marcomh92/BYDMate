package com.bydmate.app.voice

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.BlockingQueue

/** Offline text-to-speech. Implementations must be safe to call from any
 *  thread; speak() is fire-and-forget and must never throw. */
@Suppress("TooManyFunctions") // one engine contract: speech, PCM playback, lifecycle hooks
interface TtsEngine {
    /** True when a voice model is downloaded and usable. */
    fun isReady(): Boolean

    /** Synthesize and play [text]. No-op when blank or not ready.
     *  @return true if playback was actually enqueued, false on a no-op -- callers use this to
     *  know whether a mute window stamped around the call corresponds to real audio in flight. */
    fun speak(text: String): Boolean

    /**
     * [speak] variant that invokes [onAudioStarted] once when the engine actually starts writing
     * the utterance's first audible frames (not when it is merely accepted or synthesized without
     * output). Engines that cannot report the start invoke the default, which reports a true
     * enqueue immediately. A callback failure never surfaces to the caller.
     */
    fun speak(text: String, onAudioStarted: (() -> Unit)?): Boolean {
        val started = speak(text)
        if (started) runCatching { onAudioStarted?.invoke() }
        return started
    }

    /** Synthesize and play [text] through the LOCAL (offline) engine, bypassing any online source
     *  that may be selected. Intended for previews that must always demonstrate the local voice.
     *  Default delegates to [speak] so plain engines are unaffected. */
    fun speakOffline(text: String): Boolean = speak(text)

    /** Speaks a settings preview of the currently selected voice. An online engine synthesizes it
     *  as one whole-message request like an agent reply (progressive streaming when its backend
     *  does); the default is plain [speak]. A preview supersedes any earlier preview, single speech
     *  and any reply queue, so only the latest one is heard. */
    fun speakPreview(text: String): Boolean = speak(text)

    /** Stop current playback immediately (barge-in). */
    fun stop()

    /** Re-initialize against the currently selected voice/model on the next speak().
     *  No-op for engines with nothing to reload. */
    fun reload() {}

    /** Pre-creates the synthesis engine off the caller thread so the first speak() does not pay
     *  the model load; no-op when not ready or already created. */
    fun warmUp() {}

    /** Starts the idle period after which a local model that need not stay loaded is released,
     *  unless it is already running; a later use of the model restarts it. No-op for engines
     *  without a local model. */
    fun releaseModelWhenIdle() {}

    /** Opens the network connection to an online voice ahead of the reply (push-to-talk);
     *  no-op for engines that synthesize locally. */
    fun prewarmNetwork() {}

    /** [prewarmNetwork] for the online source [sourceId] (an online provider id), regardless of
     *  which source is currently selected; no-op for an unknown or offline id. */
    fun prewarmNetwork(sourceId: String) {}

    /** True from the moment an utterance actually starts playing until its audio has fully
     *  drained from the output device (or stop() cuts it short). The continuous voice
     *  session mutes its mic off this real signal instead of guessing speech duration. */
    val speaking: StateFlow<Boolean>

    /** True right now, physically: sound is actually coming out of the speaker. Unlike
     *  [speaking] (held true across a whole streamed reply, including silent tool rounds
     *  where the sentence queue stays hot waiting for the next chunk), this reflects only
     *  written-but-not-yet-played audio -- so the mic mute can release during a tool round
     *  and hear the driver, while still muting real playback. Default falls back to the
     *  logical flag for engines that never go physically silent mid-utterance. */
    fun audible(): Boolean = speaking.value

    /** Plays raw mono PCM float samples through the same track/mute machinery as speak().
     *  Returns false when not ready / superseded. */
    fun playPcm(samples: FloatArray, sampleRate: Int): Boolean = false

    /**
     * [playPcm] variant that invokes [onAudioStarted] once when playback starts writing audible
     * frames. Defaults to reporting a true playback immediately; engines with a real audio track
     * override it. Callback failures never surface to the caller.
     */
    fun playPcm(samples: FloatArray, sampleRate: Int, onAudioStarted: (() -> Unit)?): Boolean {
        val played = playPcm(samples, sampleRate)
        if (played) runCatching { onAudioStarted?.invoke() }
        return played
    }

    /** Streaming twin of [playPcm]: plays mono PCM chunks taken from [chunks] as they arrive; an
     *  EMPTY array marks the end of the stream. Blocks the caller until the stream drained or
     *  failed. True = real sound or a barge-in (superseded); false = nothing playable, a dead
     *  route or a stalled stream. */
    fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean = false

    /** Streaming playback with progress reporting: [progress] receives the cumulative written
     *  frame count while the stream plays and a single [StreamProgress.onPlaybackSettled] call
     *  with the frames actually rendered for this stream call once the track drained, stopped or
     *  failed; that count reports how much audio the engine rendered for this call. Implementations
     *  block the caller until the stream settled (drain or failure), invoke the progress callbacks
     *  on their playback thread, and publish the return value only after `onPlaybackSettled` ran.
     *  The default implementation cannot report written
     *  frames; it delegates to [playPcmStream]'s two-argument form and calls
     *  [StreamProgress.onPlaybackSettled] with `0` (unknown) so the callback contract still holds.
     *  Engines with real progress override it. */
    fun playPcmStream(
        chunks: BlockingQueue<FloatArray>,
        sampleRate: Int,
        progress: StreamProgress?,
    ): Boolean {
        val played = playPcmStream(chunks, sampleRate)
        progress?.onPlaybackSettled(0L)
        return played
    }

    /**
     * Blocks the caller until audio already handed to the output device has finished playing
     * (or was superseded by [stop] / newer speech). [playPcm] returns once its frame write
     * completes, which can be seconds before a look-ahead buffer has drained; callers that
     * report end-of-message or drained events await this first. The default returns immediately
     * for engines whose playback calls already block until audio drained.
     */
    fun awaitPlaybackDrained() {}

    /**
     * Plays [recording] as it is, at normal speed, over the same output route and gain as speech,
     * superseding current speech. Blocks the caller until it played out, failed or was stopped;
     * [onAudioStarted] runs once when its first audio is written. The default cannot play
     * recordings and returns [RecordingPlayback.FAILED].
     */
    fun playRecording(recording: VoiceRecording, onAudioStarted: (() -> Unit)? = null): RecordingPlayback =
        RecordingPlayback.FAILED

    /**
     * [playRecording] for a caller that may give the recording up from another thread: nothing is
     * played when [isWanted] is already false, and a [stop] that follows it turning false is never
     * lost. The caller must make [isWanted] false before it calls [stop].
     */
    fun playRecordingIfWanted(
        recording: VoiceRecording,
        isWanted: () -> Boolean,
        onAudioStarted: (() -> Unit)?,
    ): RecordingPlayback =
        if (isWanted()) playRecording(recording, onAudioStarted) else RecordingPlayback.SUPERSEDED

    /** A speech queue for streamed replies: sentences enqueued one by one play back-to-back
     *  on the same audio track, and [speaking] stays true from the first played sample until
     *  finish() drains the tail. stop() on the engine cancels the whole queue. */
    interface SpeechQueue {
        /** Returns false when the queue is already superseded (stop()/newer speech) or text is blank. */
        fun enqueue(text: String): Boolean
        /**
         * Appends [recording] as the whole of the current message, played in queue order without
         * any synthesis request; call it first or right after [endMessage]. A recording that
         * cannot be played is reported through [MessageListener.onMessageAudioFailed] and the
         * queue goes on. Returns false when the queue is superseded or cannot play recordings.
         */
        fun enqueueRecording(recording: VoiceRecording): Boolean = false
        /** Signals no more sentences: waits (async, on the tts worker) for playback to drain,
         *  then releases the speaking flag. Must be called exactly once. */
        fun finish()
        /** Suspends until the whole reply went out: every sentence handed to playback and the
         *  queue finished (or superseded). [speaking] can dip false between two sentences, so it
         *  alone cannot tell the end of the reply. Default returns at once. */
        suspend fun awaitPlayed() {}
        /** Marks the end of one displayed output message. The next [enqueue] starts a new message:
         *  playback inserts a short natural pause ([TtsEngine.INTER_MESSAGE_PAUSE_MS]) before its
         *  first audio, while its synthesis/prefetch may already overlap the previous message's
         *  playback. No trailing pause is played when no further text arrives. Text enqueued
         *  before the k-th boundary carries message id k - 1 (see [setMessageListener]). Default
         *  no-op for engines without boundary support. */
        fun endMessage() {}
        /** Installs a listener invoked once when each sentence's first audible audio frames are
         *  written (never for inter-message pauses or failed/superseded writes). Null clears it.
         *  Must be non-blocking; listener failures never break playback. Default no-op. */
        fun setSpeechStartListener(listener: (() -> Unit)?) {}

        /** Receives the message-level audio timeline of this queue; every callback has a no-op
         *  default. Callbacks run on the queue's playback/event thread, outside every lock that
         *  [TtsEngine.stop]/`speak`/`enqueue`/`endMessage` need, and must be non-blocking.
         *  Listener failures are caught and swallowed so playback is never affected. */
        interface MessageListener {
            /** Message [id]'s first audible frame starts: the first write of audible frames,
             *  or in a look-ahead offline queue the moment playback reaches that first frame.
             *  Fires once per message, never for failed or superseded writes. */
            fun onMessageAudioStart(id: Int) {}

            /** Message [id]'s audio finished playing out (not merely written to the audio
             *  buffer), before the next message's audio starts. Only called for a message whose
             *  start was delivered. */
            fun onMessageAudioEnd(id: Int) {}

            /** The recording of message [id] could not be played, or not to its end. */
            fun onMessageAudioFailed(id: Int) {}

            /** The queue finished and all of its audio has drained after the last message. */
            fun onDrained() {}

            /**
             * [TtsEngine.reload] dropped the queue before it drained: no further event follows.
             * Other stops are the caller's own and are not reported.
             */
            fun onInterrupted() {}
        }

        /** Installs [listener] for message-level audio events; null clears it. Default no-op.
         *
         *  Message ids start at 0 and advance by one at every [endMessage] boundary, so text
         *  enqueued before the k-th boundary belongs to message id k - 1. Online, local and
         *  local-fallback playback of the same enqueue/endMessage sequence emit the same ids,
         *  in order: one start then one end per message that actually started audio, then one
         *  drained after [finish] completed and the audio drained. Install the listener before
         *  speaking: events emitted earlier are not replayed, and a listener installed between a
         *  message's start and end only receives the events that follow. After [TtsEngine.stop]
         *  or a superseding utterance cancelled the queue no further event is dispatched; an
         *  event callback already running concurrently may still finish because stop() never
         *  blocks on the listener. */
        fun setMessageListener(listener: MessageListener?) {}
    }

    companion object {
        /** Short natural pause between two assistant output messages. Rendered as silence in the
         *  audio track so [speaking]/[audible] stay true through the gap; kept below the 400 ms
         *  media release grace so the SPEAK phase never flaps. */
        const val INTER_MESSAGE_PAUSE_MS = 300L
    }

    /** Starts a speech queue, superseding any current speech. Null when the engine is not
     *  ready (model missing) or the implementation does not support queued speech. */
    fun startQueue(): SpeechQueue? = null

    /**
     * Starts a speech queue for a word-for-word message read-out (Section 4.6.4), superseding
     * any current speech. With [local] true (and always when the selected source is offline)
     * the read-out is spoken by the local voice, regardless of the selected online source.
     * Read-out audio bypasses the phrase cache, so message text never reaches the phrase disk
     * cache (AV-16). Null when the engine is not ready.
     */
    fun startReadOutQueue(local: Boolean): SpeechQueue? = startQueue()
}

/**
 * Message-level event delivery shared by the online router and the offline engine.
 *
 * Emits at most one start per message id, an end only for a message that started (once), and at
 * most one drained, in that order. Delivery is serialized by a private lock that [cancel] and
 * [setListener] never take, so a listener callback never blocks `stop()`/`speak()`/`enqueue()`;
 * [cancel] only sets a volatile flag and does not wait for an in-flight callback to return.
 * Listener failures are swallowed: a throwing listener must never break playback.
 */
internal class SpeechMessageEvents {
    private val deliveryLock = Any()
    @Volatile private var listener: TtsEngine.SpeechQueue.MessageListener? = null
    @Volatile private var cancelled = false
    private var drainedSent = false
    private val started = mutableSetOf<Int>()
    private val ended = mutableSetOf<Int>()

    fun setListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
        this.listener = listener
    }

    /** [isCurrent] runs under the delivery lock right before the event is decided, so a stop/
     *  supersede flag checked there is atomic with the decision (the callback itself runs
     *  outside every engine lock). */
    fun messageStarted(id: Int, isCurrent: () -> Boolean = { true }) {
        synchronized(deliveryLock) {
            val target = listener ?: return
            if (!canDeliver(isCurrent) || !started.add(id)) return
            invoke(target) { it.onMessageAudioStart(id) }
        }
    }

    fun messageEnded(id: Int, isCurrent: () -> Boolean = { true }) {
        synchronized(deliveryLock) {
            val target = listener ?: return
            if (!canDeliver(isCurrent) || id !in started) return
            if (!ended.add(id)) return
            invoke(target) { it.onMessageAudioEnd(id) }
        }
    }

    /** Reports a failed recording; unlike [messageEnded] it needs no delivered start. */
    fun messageFailed(id: Int, isCurrent: () -> Boolean = { true }) {
        synchronized(deliveryLock) {
            val target = listener ?: return
            if (!canDeliver(isCurrent)) return
            invoke(target) { it.onMessageAudioFailed(id) }
        }
    }

    fun drained(isCurrent: () -> Boolean = { true }) {
        synchronized(deliveryLock) {
            if (!canDeliver(isCurrent)) return
            drainedSent = true
            val target = listener ?: return
            invoke(target) { it.onDrained() }
        }
    }

    private fun canDeliver(isCurrent: () -> Boolean): Boolean =
        !cancelled && !drainedSent && isCurrent()

    /**
     * Claims the report of a dropped queue as its last event and returns the call that delivers
     * it, or null when the queue drained, was cancelled or has no listener. The caller delivers
     * after its teardown, so speech the listener starts is not torn down with the dropped queue.
     */
    fun claimInterruption(): (() -> Unit)? {
        synchronized(deliveryLock) {
            val target = listener ?: return null
            if (!canDeliver { true }) return null
            drainedSent = true
            return {
                runCatching { target.onInterrupted() }
                    .onFailure { Log.w(TAG, "message listener failed: ${it.javaClass.simpleName}") }
            }
        }
    }

    fun cancel() {
        cancelled = true
    }

    private fun invoke(
        target: TtsEngine.SpeechQueue.MessageListener,
        event: (TtsEngine.SpeechQueue.MessageListener) -> Unit,
    ) {
        if (cancelled) return
        runCatching { event(target) }
            .onFailure { Log.w(TAG, "message listener failed: ${it.javaClass.simpleName}") }
    }

    private companion object {
        private const val TAG = "SpeechMessageEvents"
    }
}

/**
 * [TtsEngine] decorator exposing the reply-level speech lifecycle as [replyActive] for the
 * media coordinator's DI seam.
 *
 * [replyActive] becomes true when [startQueue] or [startReadOutQueue] opens a reply queue and turns false when the
 * queue reports [TtsEngine.SpeechQueue.MessageListener.onDrained] to an installed message
 * listener, or when a call that supersedes or stops that speech ([stop], [speak],
 * [speakOffline], [speakPreview], [playPcm], [playPcmStream], [reload]) arrives. The raw [TtsEngine.speaking]
 * flag dips false between streamed clauses of one reply (online playback sets it per clause);
 * this flow stays true across those gaps so media handling can treat one reply as one phase.
 *
 * Preconditions: an `onDrained` delivered while no message listener is installed clears nothing,
 * and [TtsEngine.SpeechQueue.setMessageListener] with `null` detaches without ending the reply —
 * both leave [replyActive] true until `stop()` or a superseding speech call arrives (the media
 * coordinator bounds such a stuck flag with its own timeout). A newer
 * [startQueue] replaces the active reply, so a stale queue finishing later cannot clear it. Every
 * other member is delegated to [delegate] unchanged.
 */
@Suppress("TooManyFunctions") // delegating engine wrapper: speech entry points plus queue lifecycle hooks
class ReplyTrackedTtsEngine(private val delegate: TtsEngine) : TtsEngine by delegate {

    private val _replyActive = MutableStateFlow(false)
    val replyActive: StateFlow<Boolean> = _replyActive.asStateFlow()

    private val lock = Any()
    private var activeReply: ReplyQueue? = null

    override fun startQueue(): TtsEngine.SpeechQueue? {
        val queue = delegate.startQueue() ?: return null
        val reply = ReplyQueue(queue)
        synchronized(lock) {
            activeReply = reply
            _replyActive.value = true
        }
        return reply
    }

    override fun startReadOutQueue(local: Boolean): TtsEngine.SpeechQueue? {
        val queue = delegate.startReadOutQueue(local) ?: return null
        val reply = ReplyQueue(queue)
        synchronized(lock) {
            activeReply = reply
            _replyActive.value = true
        }
        return reply
    }

    override fun speak(text: String): Boolean {
        endReply()
        return delegate.speak(text)
    }

    override fun speak(text: String, onAudioStarted: (() -> Unit)?): Boolean {
        endReply()
        return delegate.speak(text, onAudioStarted)
    }

    override fun speakOffline(text: String): Boolean {
        endReply()
        return delegate.speakOffline(text)
    }

    override fun speakPreview(text: String): Boolean {
        endReply()
        return delegate.speakPreview(text)
    }

    override fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
        endReply()
        return delegate.playPcm(samples, sampleRate)
    }

    override fun playPcm(samples: FloatArray, sampleRate: Int, onAudioStarted: (() -> Unit)?): Boolean {
        endReply()
        return delegate.playPcm(samples, sampleRate, onAudioStarted)
    }

    override fun playPcmStream(chunks: BlockingQueue<FloatArray>, sampleRate: Int): Boolean {
        endReply()
        return delegate.playPcmStream(chunks, sampleRate)
    }

    override fun playPcmStream(
        chunks: BlockingQueue<FloatArray>,
        sampleRate: Int,
        progress: StreamProgress?,
    ): Boolean {
        endReply()
        return delegate.playPcmStream(chunks, sampleRate, progress)
    }

    override fun playRecording(recording: VoiceRecording, onAudioStarted: (() -> Unit)?): RecordingPlayback {
        endReply()
        return delegate.playRecording(recording, onAudioStarted)
    }

    override fun playRecordingIfWanted(
        recording: VoiceRecording,
        isWanted: () -> Boolean,
        onAudioStarted: (() -> Unit)?,
    ): RecordingPlayback {
        endReply()
        return delegate.playRecordingIfWanted(recording, isWanted, onAudioStarted)
    }

    override fun stop() {
        endReply()
        delegate.stop()
    }

    override fun reload() {
        endReply()
        delegate.reload()
    }

    // Pass the reply so a stale queue finishing after a newer reply started cannot clear it.
    private fun endReply(reply: ReplyQueue? = null) {
        synchronized(lock) {
            if (reply != null && activeReply !== reply) return
            activeReply = null
            _replyActive.value = false
        }
    }

    private inner class ReplyQueue(private val queue: TtsEngine.SpeechQueue) : TtsEngine.SpeechQueue {
        override fun enqueue(text: String): Boolean = queue.enqueue(text)

        override fun enqueueRecording(recording: VoiceRecording): Boolean = queue.enqueueRecording(recording)

        override fun finish() = queue.finish()

        override suspend fun awaitPlayed() = queue.awaitPlayed()

        override fun endMessage() = queue.endMessage()

        override fun setSpeechStartListener(listener: (() -> Unit)?) = queue.setSpeechStartListener(listener)

        override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
            if (listener == null) {
                queue.setMessageListener(null)
                return
            }
            val watched = object : TtsEngine.SpeechQueue.MessageListener {
                override fun onMessageAudioStart(id: Int) = listener.onMessageAudioStart(id)

                override fun onMessageAudioEnd(id: Int) = listener.onMessageAudioEnd(id)

                override fun onMessageAudioFailed(id: Int) = listener.onMessageAudioFailed(id)

                override fun onDrained() {
                    endReply(this@ReplyQueue)
                    listener.onDrained()
                }

                override fun onInterrupted() = listener.onInterrupted()
            }
            queue.setMessageListener(watched)
        }
    }
}
