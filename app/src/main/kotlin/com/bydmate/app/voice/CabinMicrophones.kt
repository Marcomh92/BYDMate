package com.bydmate.app.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MicrophoneInfo
import android.util.Log
import com.bydmate.app.diagnostics.AudioMonitor

/** One read of an open microphone recording. */
internal class MicRead(val pcm: ShortArray, val cabin: CabinFrame?)

/** An open recording the capture thread reads 100 ms at a time. */
internal interface MicInput {
    /** Starts recording; does nothing when it already runs. */
    fun start()

    /** The next read, or null when there was nothing to read. */
    fun read(): MicRead?

    fun stop()

    fun release()
}

/** The one processed microphone every car offers. */
internal class MonoMicInput(private val record: AudioRecord, chunk: Int) : MicInput {
    private val buffer = ShortArray(chunk)

    override fun start() = record.startRecording()

    override fun read(): MicRead? {
        val n = record.read(buffer, 0, buffer.size)
        return if (n > 0) MicRead(buffer.copyOf(n), cabin = null) else null
    }

    override fun stop() = record.stop()

    override fun release() = record.release()
}

/** A microphone of a running recording and the channels it feeds without processing. */
internal data class ActiveMic(val address: String, val directChannels: Set<Int>)

/**
 * The driver side and the front-passenger side microphone as two raw channels. Only the
 * `UNPROCESSED` source delivers them apart, and only on some cars, so [open] checks what a started
 * recording really holds and refuses anything else; the caller then uses [MonoMicInput].
 */
internal class CabinMicInput private constructor(
    private val record: AudioRecord,
    private val chunk: Int,
) : MicInput {
    private val buffer = ShortArray(2 * chunk)
    private val splitter = CabinFrameSplitter()
    // Reads taken while checking the recording: speech already, so the session gets them first.
    private val checked = ArrayDeque<MicRead>()

    override fun start() = Unit

    override fun read(): MicRead? = checked.removeFirstOrNull() ?: readNext()

    override fun stop() = record.stop()

    override fun release() = record.release()

    private fun readNext(): MicRead? {
        val n = record.read(buffer, 0, buffer.size)
        if (n <= 0) return null
        val frame = splitter.split(buffer, n)
        return MicRead(frame.pcm, frame)
    }

    /** Whether this running recording can place a speaker. */
    private fun isUsable(): Boolean {
        repeat(MAX_CHECK_READS) { reads ->
            val next = readNext() ?: return false
            checked.addLast(next)
            val isPair = isCabinPair(activeMics(record))
            // The microphone list may trail the first read, but not for longer: a car with other
            // microphones must not lose the driver's first words to this check.
            if (!isPair && reads > 0) return false
            // A source the system mutes, or a dead second microphone, delivers exact zeros.
            if (isPair && next.cabin?.evidence?.let { it.driverSide > 0 && it.passengerSide > 0 } == true) return true
        }
        return false
    }

    companion object {
        private const val TAG = "AudioCapture"
        private const val MAX_CHECK_READS = 5
        private const val DRIVER_SIDE = "bottom"
        private const val PASSENGER_SIDE = "back"

        /** A started and verified recording of the pair, or null when there is none. */
        fun open(chunk: Int): CabinMicInput? {
            val record = runCatching { createRecord() }.getOrNull()
            if (record?.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record?.release() }
                AudioMonitor.event("mic", "pair-refused") { listOf("why" to "not-available") }
                Log.i(TAG, "cabin microphones: not available")
                return null
            }
            val input = CabinMicInput(record, chunk)
            val check = runCatching {
                record.startRecording()
                input.isUsable()
            }
            if (check.getOrDefault(false)) return input
            AudioMonitor.event("mic", "pair-refused") {
                val mics = runCatching { activeMics(record) }.getOrNull()
                val heard = input.checked.lastOrNull()?.cabin?.evidence
                listOf(
                    "why" to "not-usable",
                    "error" to check.exceptionOrNull()?.let(::errorText),
                    "mics" to mics?.map { "${it.address}:ch${it.directChannels.joinToString("+")}" },
                    "d" to heard?.driverSide,
                    "p" to heard?.passengerSide,
                )
            }
            Log.i(TAG, "cabin microphones: not usable, ${runCatching { activeMics(record) }.getOrNull()}")
            runCatching { record.stop() }
            runCatching { record.release() }
            return null
        }

        /**
         * True for the layout measured in the car: the main microphone alone on the first channel
         * and the second one alone on the second. Any other layout could swap the seats.
         */
        fun isCabinPair(mics: List<ActiveMic>): Boolean =
            mics.size == 2 &&
                mics.any { it.address == DRIVER_SIDE && it.directChannels == setOf(0) } &&
                mics.any { it.address == PASSENGER_SIDE && it.directChannels == setOf(1) }

        private fun createRecord(): AudioRecord {
            val bytesPerSecond = GigaAmAsrEngine.SAMPLE_RATE * 2 * Short.SIZE_BYTES
            val minimum = AudioRecord.getMinBufferSize(
                GigaAmAsrEngine.SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT,
            )
            return AudioRecord(
                MediaRecorder.AudioSource.UNPROCESSED,
                GigaAmAsrEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
                minimum.coerceAtLeast(bytesPerSecond / 2),
            )
        }

        private fun activeMics(record: AudioRecord): List<ActiveMic> = record.activeMicrophones.map { mic ->
            val direct = mic.channelMapping.filter { it.second == MicrophoneInfo.CHANNEL_MAPPING_DIRECT }
            ActiveMic(mic.address, direct.map { it.first }.toSet())
        }
    }
}
