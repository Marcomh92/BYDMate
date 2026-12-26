package com.bydmate.app.voice

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * C-5 (plan section 3.3): [MediaCodecRecordingDecoder] over a scripted `MediaExtractor` and
 * `MediaCodec`. Real codecs are a device matter.
 *
 * Adversary angles: a codec or extractor left unreleased on any exit, memory growing with the
 * length of the recording, channels not mixed down, a broken stream passing as complete, and
 * input that is not audio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class MediaCodecRecordingDecoderTest {

    private val codec: MediaCodec = mockk(relaxed = true)
    private val extractorReleases = AtomicInteger()
    private val released = CountDownLatch(1)

    private val recording = VoiceRecording(byteArrayOf(9, 8, 7), "audio/ogg")

    /** Output buffers the codec hands out, in order; the last one carries the end flag. */
    private var outputs: List<ShortArray> = emptyList()
    private val served = AtomicInteger()
    private var channels = 1
    private var rates: (Int) -> Int = { RATE }

    @Before
    fun setUp() {
        mockkConstructor(MediaExtractor::class)
        every { anyConstructed<MediaExtractor>().setDataSource(any<android.media.MediaDataSource>()) } returns Unit
        every { anyConstructed<MediaExtractor>().trackCount } returns 1
        every { anyConstructed<MediaExtractor>().getTrackFormat(0) } returns trackFormat("audio/opus")
        every { anyConstructed<MediaExtractor>().selectTrack(any()) } returns Unit
        every { anyConstructed<MediaExtractor>().readSampleData(any(), any()) } returns -1
        every { anyConstructed<MediaExtractor>().release() } answers {
            extractorReleases.incrementAndGet()
            released.countDown()
        }
        mockkStatic(MediaCodec::class)
        every { MediaCodec.createDecoderByType(any()) } returns codec
        every { codec.dequeueInputBuffer(any()) } returns 0
        every { codec.getInputBuffer(any()) } returns ByteBuffer.allocate(16)
        val info = slot<MediaCodec.BufferInfo>()
        every { codec.dequeueOutputBuffer(capture(info), any()) } answers {
            val index = served.getAndIncrement()
            val isLast = index == outputs.lastIndex
            info.captured.set(0, outputs[index].size * 2, 0L, if (isLast) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
            index
        }
        every { codec.getOutputBuffer(any()) } answers {
            val samples = outputs[firstArg()]
            ByteBuffer.allocate(samples.size * 2).order(ByteOrder.nativeOrder()).apply {
                asShortBuffer().put(samples)
            }
        }
        every { codec.getOutputFormat(any<Int>()) } answers {
            MediaFormat.createAudioFormat("audio/raw", rates(firstArg()), channels)
        }
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun trackFormat(mime: String) = MediaFormat().apply { setString(MediaFormat.KEY_MIME, mime) }

    private fun drain(stream: RecordingStream): List<FloatArray> {
        val chunks = mutableListOf<FloatArray>()
        while (true) {
            val chunk = requireNotNull(stream.chunks.poll(WAIT_S, TimeUnit.SECONDS)) { "decoder went silent" }
            if (chunk.isEmpty()) return chunks
            chunks += chunk
        }
    }

    private fun assertReleased() {
        assertTrue("decoder thread did not end", released.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(1, extractorReleases.get())
    }

    @Test
    fun `stereo input is mixed down to mono in order and everything is released`() {
        channels = 2
        outputs = listOf(shortArrayOf(16384, 0, -32768, -32768), shortArrayOf(8192, 8192))

        val stream = requireNotNull(MediaCodecRecordingDecoder().open(recording))
        val samples = drain(stream).flatMap { it.asList() }

        assertArrayEquals(floatArrayOf(0.25f, -1f, 0.25f), samples.toFloatArray(), 0.0001f)
        assertEquals(RATE, stream.sampleRate)
        assertFalse(stream.isFailed)
        assertReleased()
        verify(exactly = 1) { codec.release() }
    }

    @Test
    fun `a very long recording is decoded in bounded memory and close stops it`() {
        // Ten minutes of audio; the reader takes nothing.
        val second = ShortArray(RATE) { 1 }
        outputs = List(600) { second }

        val stream = requireNotNull(MediaCodecRecordingDecoder().open(recording))
        val capacity = stream.chunks.size + stream.chunks.remainingCapacity()

        assertEquals(10, capacity)
        assertTrue(stream.chunks.peek()!!.size <= RATE / 5)
        assertTrue("decoded far past the queue: ${served.get()}", served.get() <= 3)

        stream.close()

        assertReleased()
        verify(exactly = 1) { codec.release() }
    }

    @Test
    fun `a stream that breaks off keeps its audio and is marked failed`() {
        outputs = listOf(ShortArray(RATE / 5) { 100 }, ShortArray(RATE / 5) { 100 })
        rates = { index -> if (index == 0) RATE else RATE * 2 }

        val stream = requireNotNull(MediaCodecRecordingDecoder().open(recording))

        assertEquals(RATE / 5, drain(stream).sumOf { it.size })
        assertTrue(stream.isFailed)
        assertReleased()
        verify(exactly = 1) { codec.release() }
    }

    @Test
    fun `a codec that rejects the data yields nothing and is released`() {
        every { codec.configure(any(), any(), any(), any<Int>()) } throws IllegalArgumentException("bad data")

        assertNull(MediaCodecRecordingDecoder().open(recording))

        assertReleased()
        verify(exactly = 1) { codec.release() }
    }

    @Test
    fun `data without an audio track yields nothing and creates no codec`() {
        every { anyConstructed<MediaExtractor>().getTrackFormat(0) } returns trackFormat("video/avc")

        assertNull(MediaCodecRecordingDecoder().open(recording))

        assertReleased()
        verify(exactly = 0) { MediaCodec.createDecoderByType(any()) }
    }

    @Test
    fun `audio that decodes to nothing yields no stream`() {
        outputs = listOf(ShortArray(0))

        assertNull(MediaCodecRecordingDecoder().open(recording))

        assertReleased()
        verify(exactly = 1) { codec.release() }
    }

    @Test
    fun `a stop while the decoder is still opening frees the worker at once and closes the stream`() {
        // A codec that takes input and never produces audio: opening would run to its 5 s limit.
        val opening = CountDownLatch(1)
        every { codec.dequeueOutputBuffer(any(), any()) } answers {
            opening.countDown()
            released.await(1, TimeUnit.MILLISECONDS)
            MediaCodec.INFO_TRY_AGAIN_LATER
        }
        val engine = SherpaTtsEngine(mockk(), recordingDecoder = MediaCodecRecordingDecoder())
        var result: RecordingPlayback? = null
        val caller = Thread { result = engine.playRecording(recording) }.apply { start() }
        assertTrue("never started opening", opening.await(WAIT_S, TimeUnit.SECONDS))

        engine.stop()

        caller.join(PROMPT_MS)
        assertFalse("the worker is still waiting for the decoder", caller.isAlive)
        assertEquals(RecordingPlayback.SUPERSEDED, result)
        assertReleased()
        verify(exactly = 1) { codec.release() }
    }

    private companion object {
        /** Well under the decoder's own 5 s open limit. */
        const val PROMPT_MS = 2_000L
        const val RATE = 16_000
        const val WAIT_S = 10L
    }
}
