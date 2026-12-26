package com.bydmate.app.assistant.voice

import android.util.Log
import com.bydmate.app.assistant.stage.SpeechEventListener
import com.bydmate.app.assistant.stage.SpeechQueueHandle
import com.bydmate.app.assistant.stage.StageSpeech
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceRecording

/**
 * Production [StageSpeech] over the voice stack's [TtsEngine] (Section 4.10, AV-14).
 *
 * [start] begins a fresh [TtsEngine.SpeechQueue], installs its message listener before the
 * first message is enqueued and forwards `onMessageAudioStart`, `onMessageAudioEnd` and
 * `onDrained` to the Stage's listener in order. [stop] detaches the listener first and then
 * stops TTS, so no event reaches the Stage after it; a callback already in flight on the
 * queue's thread is ignored by the detached handle. When the queue cannot start or the
 * "Speak agent replies aloud" toggle is off ([ttsEnabled]) [start] returns null and the Stage
 * displays the turn's messages without speech (Sections 4.10, 4.20).
 *
 * [onSpoken] receives the text of every message whose audio actually started, once per message
 * and before the Stage's listener sees the start (AV-14: only a started message is what the
 * driver heard). The production binding is the voice stack's self-echo filter, so a reply or app
 * phrase the microphone picks up is recognized as our own speech. Text of a message that never
 * started audio — blank, refused by the queue or superseded before its first frame — is never
 * reported; a throwing callback is logged and never breaks playback.
 *
 * [ttsEnabled] is required and read on every [start]: when it is false no audio queue is started
 * and any speech already playing is stopped. The production binding (`provideStageSpeech`)
 * supplies the "Speak agent replies aloud" toggle through `VoiceGate::ttsEnabled`; there is no
 * enabled default so production cannot leave the toggle unwired.
 *
 * [onInterrupted] runs when the voice engine drops the current queue by itself
 * ([TtsEngine.reload]), after which the Stage's listener receives nothing more.
 */
class SpeechSink(
    private val tts: TtsEngine,
    private val ttsEnabled: () -> Boolean,
    private val onSpoken: (String) -> Unit = {},
    private val onInterrupted: () -> Unit = {},
) : StageSpeech {

    private val lock = Any()
    private var handle: SinkHandle? = null

    override fun start(listener: SpeechEventListener): SpeechQueueHandle? =
        startWith(listener) { tts.startQueue() }

    override fun startReadOut(listener: SpeechEventListener, local: Boolean): SpeechQueueHandle? =
        startWith(listener) { tts.startReadOutQueue(local) }

    private fun startWith(
        listener: SpeechEventListener,
        openQueue: () -> TtsEngine.SpeechQueue?,
    ): SpeechQueueHandle? {
        if (!ttsEnabled()) {
            // The toggle is off: no queue starts, so the Stage treats the output as displayed.
            stop()
            return null
        }
        val queue = runCatching { openQueue() }.getOrElse { error ->
            Log.w(TAG, "speech queue unavailable", error)
            null
        } ?: return null
        val reportSpoken: (String) -> Unit = { text ->
            runCatching { onSpoken(text) }.onFailure { error -> Log.w(TAG, "spoken-text report failed", error) }
        }
        val fresh = SinkHandle(queue, listener, reportSpoken, onInterrupted)
        val previous = synchronized(lock) { handle.also { handle = fresh } }
        previous?.detach()
        queue.setMessageListener(fresh.messageListener)
        if (fresh.isDetached()) {
            // stop() ran between startQueue() and the listener install: finish the teardown.
            queue.setMessageListener(null)
            return null
        }
        return fresh
    }

    override fun stop() {
        val current = synchronized(lock) { handle.also { handle = null } }
        current?.detach()
        runCatching { tts.stop() }.onFailure { error -> Log.w(TAG, "tts stop failed", error) }
    }

    /**
     * One started queue: forwards its listener callbacks until [detach] (a superseding [start]
     * or [stop]) marks it inactive, then drops every further callback. It also remembers the
     * text enqueued for each queue message and reports it once, when the queue reports that
     * message's audio start.
     */
    private class SinkHandle(
        private val queue: TtsEngine.SpeechQueue,
        private val listener: SpeechEventListener,
        private val onSpoken: (String) -> Unit,
        private val onInterrupted: () -> Unit,
    ) : SpeechQueueHandle {

        @Volatile
        private var active = true

        // Text enqueued per queue message id: ids start at 0 and advance by one at every
        // endMessage() boundary (see TtsEngine.SpeechQueue.setMessageListener). textLock guards
        // these two fields only and is never held while the queue or a listener runs.
        private val textLock = Any()
        private var currentId = 0
        private val pendingText = HashMap<Int, StringBuilder>()

        val messageListener: TtsEngine.SpeechQueue.MessageListener =
            object : TtsEngine.SpeechQueue.MessageListener {
                override fun onMessageAudioStart(id: Int) {
                    if (!active) return
                    val text = synchronized(textLock) { pendingText.remove(id)?.toString() }
                    if (!text.isNullOrBlank()) onSpoken(text)
                    listener.onMessageAudioStart(id)
                }

                override fun onMessageAudioEnd(id: Int) {
                    if (active) listener.onMessageAudioEnd(id)
                }

                override fun onMessageAudioFailed(id: Int) {
                    if (active) listener.onMessageAudioFailed(id)
                }

                override fun onDrained() {
                    if (active) listener.onDrained()
                }

                override fun onInterrupted() {
                    if (active) this@SinkHandle.onInterrupted()
                }
            }

        fun isDetached(): Boolean = !active

        fun detach() {
            active = false
            runCatching { queue.setMessageListener(null) }
        }

        override fun enqueue(text: String): Boolean {
            if (!active) return false
            val recorded = text.isNotBlank()
            if (recorded) {
                synchronized(textLock) {
                    // Recorded before the queue call: a queue may report the message's audio
                    // start synchronously from inside enqueue.
                    val message = pendingText.getOrPut(currentId) { StringBuilder() }
                    if (message.isNotEmpty()) message.append(' ')
                    message.append(text)
                }
            }
            val accepted = queue.enqueue(text)
            if (!accepted && recorded) {
                // The queue refused non-blank text (a superseded queue): the message will not
                // start audio, so nothing is primed for it.
                synchronized(textLock) { pendingText.remove(currentId) }
            }
            return accepted
        }

        // Nothing is primed for the self-echo filter: a recording has no text of ours.
        override fun enqueueRecording(recording: VoiceRecording): Boolean =
            active && queue.enqueueRecording(recording)

        override fun endMessage() {
            if (!active) return
            synchronized(textLock) { currentId++ }
            queue.endMessage()
        }

        override fun finish() {
            if (active) queue.finish()
        }
    }

    private companion object {
        const val TAG = "AssistantSpeech"
    }
}
