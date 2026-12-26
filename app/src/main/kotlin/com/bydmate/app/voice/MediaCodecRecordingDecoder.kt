package com.bydmate.app.voice

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [RecordingDecoder] over the platform's `MediaExtractor` and `MediaCodec`. Each stream decodes
 * on its own thread and holds at most ten chunks of a fifth of a second of PCM, so a recording
 * of any length costs the same memory.
 */
class MediaCodecRecordingDecoder : RecordingDecoder {
    override fun open(recording: VoiceRecording): RecordingStream? = open(recording, isWanted = { true })

    override fun open(recording: VoiceRecording, isWanted: () -> Boolean): RecordingStream? {
        val stream = DecodingStream(recording)
        if (stream.startAndAwaitAudio(isWanted)) return stream
        stream.close()
        return null
    }

    private class DecodingStream(private val recording: VoiceRecording) : RecordingStream {
        override val chunks: BlockingQueue<FloatArray> = ArrayBlockingQueue(QUEUE_CHUNKS)

        @Volatile
        override var sampleRate: Int = 0
            private set

        @Volatile
        override var isFailed: Boolean = false
            private set

        @Volatile
        private var isClosed = false
        private val audioOrEnd = CountDownLatch(1)

        /** Decoded samples waiting to fill the next chunk; decoder thread only. */
        private var pending = FloatArray(0)
        private var pendingFrames = 0

        fun startAndAwaitAudio(isWanted: () -> Boolean): Boolean {
            Thread(::run, THREAD_NAME).apply { isDaemon = true }.start()
            // Waited in slices: the caller's thread must be free soon after a stop.
            var waitedMs = 0L
            while (isWanted() && waitedMs < OPEN_TIMEOUT_MS) {
                if (audioOrEnd.await(OPEN_SLICE_MS, TimeUnit.MILLISECONDS)) break
                waitedMs += OPEN_SLICE_MS
            }
            return isWanted() && chunks.peek()?.isNotEmpty() == true
        }

        override fun close() {
            isClosed = true
            chunks.clear()
        }

        // Broken input makes the platform classes throw a variety of exceptions, and none may
        // escape: it would take the process down.
        private fun run() {
            runCatching { decode() }.onFailure { error ->
                isFailed = true
                Log.w(TAG, "recording decode failed: ${error.javaClass.simpleName}")
            }
            offer(FloatArray(0))
            audioOrEnd.countDown()
        }

        private fun decode() {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(BytesDataSource(recording.bytes))
                val format = selectAudioTrack(extractor)
                codec = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
                codec.configure(format, null, null, 0)
                codec.start()
                pump(extractor, codec)
            } finally {
                codec?.release()
                extractor.release()
            }
        }

        private fun pump(extractor: MediaExtractor, codec: MediaCodec) {
            val info = MediaCodec.BufferInfo()
            var isInputDone = false
            var isOutputDone = false
            var lastOutputAtMs = SystemClock.elapsedRealtime()
            while (!isClosed && !isOutputDone) {
                if (!isInputDone) isInputDone = feed(extractor, codec)
                val index = codec.dequeueOutputBuffer(info, CODEC_WAIT_US)
                if (index >= 0) {
                    take(codec, index, info)
                    isOutputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    lastOutputAtMs = SystemClock.elapsedRealtime()
                } else {
                    check(SystemClock.elapsedRealtime() - lastOutputAtMs < STALL_MS) { "decoder stalled" }
                }
            }
            emitPending()
        }

        /** Queues the next encoded sample when the codec has room; true once the end was queued. */
        private fun feed(extractor: MediaExtractor, codec: MediaCodec): Boolean {
            val index = codec.dequeueInputBuffer(CODEC_WAIT_US)
            if (index < 0) return false
            val buffer = checkNotNull(codec.getInputBuffer(index))
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
                codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return true
            }
            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
            extractor.advance()
            return false
        }

        private fun take(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (info.size > 0) {
                val format = codec.getOutputFormat(index)
                val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                check(sampleRate == 0 || sampleRate == rate) { "sample rate changed" }
                sampleRate = rate
                val buffer = checkNotNull(codec.getOutputBuffer(index))
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                append(monoSamples(buffer, format))
            }
            codec.releaseOutputBuffer(index, false)
        }

        private fun append(samples: FloatArray) {
            val chunkFrames = (sampleRate / CHUNKS_PER_SECOND).coerceAtLeast(1)
            if (pending.size < chunkFrames) pending = pending.copyOf(chunkFrames)
            var taken = 0
            while (taken < samples.size && !isClosed) {
                val count = minOf(samples.size - taken, chunkFrames - pendingFrames)
                samples.copyInto(pending, pendingFrames, taken, taken + count)
                pendingFrames += count
                taken += count
                if (pendingFrames == chunkFrames) emitPending()
            }
        }

        private fun emitPending() {
            if (pendingFrames == 0) return
            offer(pending.copyOf(pendingFrames))
            pendingFrames = 0
            audioOrEnd.countDown()
        }

        /** Waits for room in the queue; gives up once the stream is closed. */
        private fun offer(chunk: FloatArray) {
            while (!isClosed) {
                if (chunks.offer(chunk, OFFER_WAIT_MS, TimeUnit.MILLISECONDS)) return
            }
        }
    }

    private class BytesDataSource(private val bytes: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= bytes.size) return -1
            val from = position.toInt()
            val count = minOf(size, bytes.size - from)
            bytes.copyInto(buffer, offset, from, from + count)
            return count
        }

        override fun getSize(): Long = bytes.size.toLong()

        override fun close() = Unit
    }

    private companion object {
        const val TAG = "RecordingDecoder"
        const val THREAD_NAME = "recording-decoder"
        const val QUEUE_CHUNKS = 10
        const val CHUNKS_PER_SECOND = 5
        const val OPEN_TIMEOUT_MS = 5_000L
        const val OPEN_SLICE_MS = 20L
        const val STALL_MS = 5_000L
        const val OFFER_WAIT_MS = 100L
        const val CODEC_WAIT_US = 10_000L
        const val PCM_16_SCALE = 32_768f

        fun selectAudioTrack(extractor: MediaExtractor): MediaFormat {
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") != true) continue
                extractor.selectTrack(index)
                return format
            }
            error("no audio track")
        }

        /** Averages the channels of 16-bit or float PCM into one float per frame. */
        fun monoSamples(buffer: ByteBuffer, format: MediaFormat): FloatArray {
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            val isFloat = format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            val ordered = buffer.slice().order(ByteOrder.nativeOrder())
            val floats = if (isFloat) ordered.asFloatBuffer() else null
            val shorts = if (isFloat) null else ordered.asShortBuffer()
            val frames = (floats?.remaining() ?: shorts?.remaining() ?: 0) / channels
            return FloatArray(frames) { frame ->
                var sum = 0f
                repeat(channels) { channel ->
                    val at = frame * channels + channel
                    sum += floats?.get(at) ?: (checkNotNull(shorts).get(at) / PCM_16_SCALE)
                }
                sum / channels
            }
        }
    }
}
