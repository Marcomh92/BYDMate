package com.bydmate.app.voice.online

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Pins the streaming PCM16 decoder: short reads, odd splits, byte boundaries (A7). */
class Pcm16StreamDecoderTest {

    private fun pcm16(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            .apply { values.forEach { putShort(it.toShort()) } }.array()

    @Test
    fun `an even chunk decodes to scaled floats with no carry`() {
        val decoder = Pcm16StreamDecoder(24_000)
        val samples = decoder.feed(pcm16(1000, -1000, 0, 32767, -32768))
        assertArrayEquals(
            floatArrayOf(1000 / 32_768f, -1000 / 32_768f, 0f, 32767 / 32_768f, -1f),
            samples!!,
            0f,
        )
        assertEquals(0, decoder.carriedBytes)
    }

    @Test
    fun `a trailing odd byte is carried into the next chunk`() {
        val decoder = Pcm16StreamDecoder(24_000)
        val first = decoder.feed(byteArrayOf(0x34.toByte()))
        assertNull("no full sample yet", first)
        assertEquals(1, decoder.carriedBytes)
        val second = decoder.feed(byteArrayOf(0x12.toByte()))
        assertArrayEquals(floatArrayOf(0x1234 / 32_768f), second!!, 0f)
        assertEquals(0, decoder.carriedBytes)
    }

    @Test
    fun `a 16-bit sample split across two reads decodes intact`() {
        val decoder = Pcm16StreamDecoder(24_000)
        val bytes = pcm16(1000, -1000, 3000)
        // Complete samples emit immediately; only the odd byte waits for its partner.
        val first = decoder.feed(bytes.copyOfRange(0, 3))
        assertArrayEquals(floatArrayOf(1000 / 32_768f), first!!, 0f)
        assertEquals(1, decoder.carriedBytes)
        val rest = decoder.feed(bytes.copyOfRange(3, 6))
        assertArrayEquals(floatArrayOf(-1000 / 32_768f, 3000 / 32_768f), rest!!, 0f)
        assertEquals(0, decoder.carriedBytes)
    }

    @Test
    fun `tiny non-8192 chunks decode the same as one shot`() {
        val bytes = pcm16(1, 2, 3, 4, 5, 6, 7)
        val oneShot = Pcm16StreamDecoder(24_000).feed(bytes)!!
        val decoder = Pcm16StreamDecoder(24_000)
        val got = mutableListOf<Float>()
        // 1-, 3- and 2-byte reads: every odd/even alignment a socket read can produce.
        var offset = 0
        listOf(1, 3, 2, 1, 5, 2).forEach { size ->
            val end = (offset + size).coerceAtMost(bytes.size)
            decoder.feed(bytes.copyOfRange(offset, end))?.let { got += it.toList() }
            offset = end
        }
        assertEquals(bytes.size, offset)
        assertArrayEquals(oneShot, got.toFloatArray(), 0f)
        assertEquals(0, decoder.carriedBytes)
    }

    @Test
    fun `an empty feed returns null without disturbing the carry`() {
        val decoder = Pcm16StreamDecoder(24_000)
        decoder.feed(byteArrayOf(0x34.toByte()))
        assertNull(decoder.feed(ByteArray(0)))
        assertEquals(1, decoder.carriedBytes)
    }
}
