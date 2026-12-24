package com.bydmate.app.ui.debug

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import kotlin.math.log10
import kotlin.math.sqrt

/** One raw AudioRecord capture: PCM16 frames (kept only when requested) plus level statistics. */
internal data class SpikeMicCapture(
    val sourceName: String,
    val frames: List<ShortArray>,
    val frameCount: Int,
    val peakDbfs: Double,
    val rmsDbfs: Double,
    val durationMs: Long,
    val error: String? = null,
) {
    fun toOutcome(): SpikeMicOutcome = SpikeMicOutcome(
        sourceName = sourceName,
        peakDbfs = peakDbfs,
        rmsDbfs = rmsDbfs,
        frames = frameCount,
        durationMs = durationMs,
        error = error,
    )
}

/**
 * Raw 16 kHz mono AudioRecord capture for checks 2 and 12.
 *
 * Tries the same input sources as [com.bydmate.app.voice.AudioCapture] in the same order and
 * reports which source actually opened: a firmware that blocks the mic during a call must show
 * up as a failed or silent source rather than as a silent pass. Unlike the production capture
 * path this probe does not duck media, so it can be used while the ringtone or a call plays.
 */
internal class HeadUnitSpikeMicProbe {

    /**
     * Records up to [durationMs] of PCM16 from the first source that opens.
     *
     * @param keepFrames keeps the captured frames for recognizer input; false only measures.
     * @param onLevel invoked on the capture thread with the running RMS level in dBFS.
     */
    @SuppressLint("MissingPermission") // RECORD_AUDIO is declared; a denial is reported, not thrown
    fun capture(
        durationMs: Long,
        keepFrames: Boolean,
        onLevel: ((Double) -> Unit)? = null,
    ): SpikeMicCapture {
        val started = SystemClock.elapsedRealtime()
        val minBuffer = runCatching {
            AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        }.getOrDefault(0)
        if (minBuffer <= 0) return failed("getMinBufferSize=$minBuffer", started)
        var lastError = "no source opened"
        for (source in SOURCES) {
            val record = runCatching { createRecord(source, minBuffer) }.getOrNull()
            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                if (record != null) {
                    runCatching { record.release() }
                    lastError = "${sourceName(source)} not initialized"
                }
                continue
            }
            val request = CaptureRequest(source, durationMs, started, keepFrames, onLevel)
            val result = runCatching { read(record, request) }
            runCatching { record.stop() }
            runCatching { record.release() }
            return result.getOrElse { error ->
                failed("${sourceName(source)}: ${error.javaClass.simpleName}", started)
            }
        }
        return failed(lastError, started)
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is declared; a denial is reported, not thrown
    private fun createRecord(source: Int, minBuffer: Int): AudioRecord = AudioRecord(
        source,
        SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        maxOf(minBuffer, FRAME_SAMPLES * BYTES_PER_SAMPLE * BUFFER_FRAMES),
    )

    /** Inputs of one [read] call; grouped so the capture helper stays within the parameter limit. */
    private data class CaptureRequest(
        val source: Int,
        val durationMs: Long,
        val started: Long,
        val keepFrames: Boolean,
        val onLevel: ((Double) -> Unit)?,
    )

    private fun read(record: AudioRecord, request: CaptureRequest): SpikeMicCapture {
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            return failed("${sourceName(request.source)} not recording", request.started)
        }
        val frames = ArrayList<ShortArray>()
        val buffer = ShortArray(FRAME_SAMPLES)
        var frameCount = 0
        var peak = 0
        var sumSquares = 0.0
        var samples = 0L
        var readError: String? = null
        val deadline = request.started + request.durationMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val read = record.read(buffer, 0, buffer.size)
            if (read <= 0) {
                if (read < 0) readError = "AudioRecord.read=$read"
                break
            }
            frameCount++
            val frame = buffer.copyOf(read)
            if (request.keepFrames) frames += frame
            for (index in 0 until read) {
                val value = frame[index].toInt()
                val magnitude = if (value < 0) -value else value
                if (magnitude > peak) peak = magnitude
                sumSquares += value.toDouble() * value.toDouble()
            }
            samples += read
            request.onLevel?.let { callback ->
                val rms = if (samples > 0) sqrt(sumSquares / samples) else 0.0
                runCatching { callback(dbfs(rms)) }
            }
        }
        val rmsAmplitude = if (samples > 0) sqrt(sumSquares / samples) else 0.0
        return SpikeMicCapture(
            sourceName = sourceName(request.source),
            frames = frames,
            frameCount = frameCount,
            peakDbfs = dbfs(peak.toDouble()),
            rmsDbfs = dbfs(rmsAmplitude),
            durationMs = SystemClock.elapsedRealtime() - request.started,
            error = readError,
        )
    }

    private fun failed(reason: String, started: Long): SpikeMicCapture = SpikeMicCapture(
        sourceName = "none",
        frames = emptyList(),
        frameCount = 0,
        peakDbfs = SILENCE_DBFS,
        rmsDbfs = SILENCE_DBFS,
        durationMs = SystemClock.elapsedRealtime() - started,
        error = reason,
    )

    private fun sourceName(source: Int): String = when (source) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION($source)"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION($source)"
        MediaRecorder.AudioSource.MIC -> "MIC($source)"
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED($source)"
        MediaRecorder.AudioSource.DEFAULT -> "DEFAULT($source)"
        else -> "SOURCE($source)"
    }

    private fun dbfs(amplitude: Double): Double =
        if (amplitude <= 0.0) SILENCE_DBFS else (20.0 * log10(amplitude / FULL_SCALE)).coerceAtLeast(SILENCE_DBFS)

    internal companion object {
        /** 16 kHz mono PCM16, the format the continuous recognizer consumes. */
        const val SAMPLE_RATE = 16000
        /** 100 ms per frame, matching the production capture chunk size. */
        const val FRAME_SAMPLES = 1600
        const val SILENCE_DBFS = -120.0
        private const val FULL_SCALE = 32768.0
        private const val BYTES_PER_SAMPLE = 2
        private const val BUFFER_FRAMES = 4

        /** Same source order as `AudioCapture`: recognition first, then communication, mic, raw, default. */
        private val SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.DEFAULT,
        )
    }
}
