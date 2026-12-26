package com.bydmate.app.bench

import android.util.Log
import com.bydmate.app.voice.ContinuousAsr
import com.bydmate.app.voice.ContinuousAsrEvent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Debug-only scripted recognizer (W-01): returns the line the bench broadcast gave
 * (`cmd=say --es text <line>`) instead of decoding audio, so spoken answers run without a model
 * or key.
 *
 * Each line is queued and heard with the next microphone frame. The app forwards no frames while
 * it speaks itself, so a `say` sent during a question is heard right after it, like a driver who
 * waits for the end. One line emits [ContinuousAsrEvent.SpeechStart], [ContinuousAsrEvent.Utterance]
 * and [ContinuousAsrEvent.SilenceTick], and is logged as `BENCH heard text=<line>`. Frames without
 * a line report growing silence, so that listening windows and the silence stop work as usual.
 */
class ScriptedRecognizer(
    private val log: (String) -> Unit = { message -> Log.i(BenchControlReceiver.TAG, message) },
) : ContinuousAsr {
    private val pending = Channel<String>(Channel.UNLIMITED)

    override fun isReady(): Boolean = true

    /** Queues [text] as the next spoken line; false when it is blank. */
    fun say(text: String): Boolean {
        val line = text.trim()
        if (line.isEmpty()) return false
        return pending.trySend(line).isSuccess
    }

    /** Drops lines that have not been returned by [transcribe] yet. */
    fun clearPending() {
        while (pending.tryReceive().isSuccess) {
            // Drain queued lines.
        }
    }

    override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
        var silentMs = 0L
        pcm.collect { frame ->
            val line = pending.tryReceive().getOrNull()
            if (line == null) {
                silentMs += frame.size * MS_PER_SECOND / SAMPLE_RATE
            } else {
                silentMs = 0L
                emit(ContinuousAsrEvent.SpeechStart)
                log("BENCH heard text=$line")
                emit(ContinuousAsrEvent.Utterance(line))
            }
            emit(ContinuousAsrEvent.SilenceTick(silentMs))
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000L
        const val MS_PER_SECOND = 1_000L
    }
}
