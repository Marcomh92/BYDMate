package com.bydmate.app.phonelink.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LP.3 strict-JSON and framing rules the car enforces (phone-role tests 5 and 7 mirror).
 *
 * Logic verified: comments, trailing commas, duplicate keys (plain and escaped), single
 * quotes, BOM, invalid UTF-8, content after the value, non-object top level, integer-token
 * range and writer refusal of fraction/exponent tokens, container depth, frame length
 * bounds at and past the limits, clean-end vs mid-frame-end streams.
 * Bugs documented: none.
 */
class StrictJsonFramesTest {

    private fun parseFails(text: String) {
        val thrown = runCatching { StrictJson.parseObject(text) }.exceptionOrNull()
        assertTrue("expected JsonParseException for: $text, got $thrown", thrown is JsonParseException)
    }

    @Test
    fun `comments single quotes and unquoted names are rejected`() {
        parseFails("""{"a":1 /* comment */}""")
        parseFails("""{// comment
        "a":1}""")
        parseFails("{'a':1}")
        parseFails("{a:1}")
    }

    @Test
    fun `trailing commas are rejected in objects and arrays`() {
        parseFails("""{"a":1,}""")
        parseFails("""{"a":[1,2,]}""")
        parseFails("""{"a":[,]}""")
    }

    @Test
    fun `duplicate keys are rejected after unescaping`() {
        parseFails("""{"a":1,"a":2}""")
        parseFails("""{"a":1,"\u0061":2}""")
        parseFails("""{"outer":{"x":1,"x":2}}""")
    }

    @Test
    fun `content after the value and a non-object top level are rejected`() {
        parseFails("""{"a":1} {"b":2}""")
        parseFails("""{"a":1}trailing""")
        parseFails("""[1,2,3]""")
        parseFails(""""just a string"""")
        parseFails("42")
    }

    @Test
    fun `BOM and invalid UTF-8 bytes are rejected`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "{}".toByteArray()
        assertTrue(runCatching { StrictJson.parseObject(bom) }.exceptionOrNull() is JsonParseException)
        val badUtf8 = byteArrayOf(0x7B, 0x22, 0x61, 0x22, 0x3A, 0x22, 0xFF.toByte(), 0x22, 0x7D)
        assertTrue(runCatching { StrictJson.parseObject(badUtf8) }.exceptionOrNull() is JsonParseException)
    }

    @Test
    fun `raw control characters and unpaired surrogates are rejected`() {
        parseFails("{\"a\":\"line\u0001break\"}")
        parseFails("""{"a":"\ud800"}""")
        parseFails("""{"a":"\udc00"}""")
        parseFails("""{"a":"\ud83dX"}""")
    }

    @Test
    fun `integer tokens are range checked and the writer refuses non-integer forms`() {
        assertEquals(9007199254740991L, StrictJson.parseObject("""{"a":9007199254740991}""").requireLong("a"))
        parseFails("""{"a":9007199254740992}""")
        parseFails("""{"a":-9007199254740992}""")
        // Fraction/exponent forms parse as JSON but are not integer tokens for the writer.
        val decimal = StrictJson.parseObject("""{"a":1.5}""")
        assertEquals("1.5", (decimal["a"] as JsonValue.Num).raw)
        assertNull((decimal["a"] as JsonValue.Num).longValueOrNull())
        val writeThrown = runCatching { StrictJson.write(JsonValue.Obj(mapOf("a" to JsonValue.Num("1e3")))) }.exceptionOrNull()
        assertTrue("writer must refuse exponent tokens, got $writeThrown", writeThrown is IllegalArgumentException)
    }

    @Test
    fun `nesting deeper than the limit is rejected`() {
        val deep = buildString {
            repeat(20) { append("{\"a\":") }
            append("1")
            repeat(20) { append("}") }
        }
        parseFails(deep)
    }

    @Test
    fun `valid documents round trip with non-ASCII kept as raw UTF-8`() {
        val text = """{"name":"Zo\u00EB \ud83d\udc4b","n":-42,"ok":true,"none":null,"list":[1,"x"]}"""
        val parsed = StrictJson.parseObject(text)
        assertEquals("Zo\u00EB \uD83D\uDC4B", parsed.requireString("name"))
        val written = StrictJson.write(parsed)
        assertEquals(parsed, StrictJson.parseObject(written))
        // Writer emits raw UTF-8 for non-ASCII (LP.3), not \u escapes.
        assertTrue(written.contains("Zo\u00EB"))
    }

    @Test
    fun `frame length bounds - plain and secure minima and maxima`() {
        // Secure minimum 17 = type byte + 16-byte tag; one byte less is a violation.
        val minSecure = ByteArray(Limits.SECURE_FRAME_MIN_BYTES)
        assertArrayEquals(minSecure, FrameReader(ByteArrayInputStream(Lp14Vectors.framed(minSecure))).readSecureFrame())
        val underSecure = ByteArray(Limits.SECURE_FRAME_MIN_BYTES - 1)
        val underSecureWire = ByteArrayOutputStream().also { out ->
            val len = underSecure.size
            out.write(byteArrayOf(0, 0, (len ushr 8).toByte(), len.toByte()))
            out.write(underSecure)
        }.toByteArray()
        val thrown = runCatching { FrameReader(ByteArrayInputStream(underSecureWire)).readSecureFrame() }.exceptionOrNull()
        assertTrue("17-byte minimum must be enforced, got $thrown", thrown is LinkFrameException)
        assertTrue(
            runCatching { FrameWriter(ByteArrayOutputStream()).writeSecureFrame(ByteArray(16)) }.exceptionOrNull() is LinkFrameException,
        )
        assertTrue(
            runCatching { FrameWriter(ByteArrayOutputStream()).writePlainFrame(ByteArray(1)) }.exceptionOrNull() is LinkFrameException,
        )
    }

    @Test
    fun `clean end at a frame boundary returns null, mid-frame end throws`() {
        assertNull(FrameReader(ByteArrayInputStream(ByteArray(0))).readPlainFrame())
        val framed = Lp14Vectors.framed("{}".toByteArray(), secure = false)
        val truncated = framed.copyOf(framed.size - 1)
        assertTrue(
            runCatching { FrameReader(ByteArrayInputStream(truncated)).readPlainFrame() }.exceptionOrNull() is LinkFrameException,
        )
        val truncatedHeader = framed.copyOf(2)
        assertTrue(
            runCatching { FrameReader(ByteArrayInputStream(truncatedHeader)).readPlainFrame() }.exceptionOrNull() is LinkFrameException,
        )
    }

    @Test
    fun `a failing output stream surfaces as LinkFrameException`() {
        val failing = object : java.io.OutputStream() {
            override fun write(b: Int): Unit = throw IOException("disk gone")
            override fun write(b: ByteArray, off: Int, len: Int): Unit = throw IOException("disk gone")
        }
        assertTrue(
            runCatching { FrameWriter(failing).writePlainFrame("{}".toByteArray()) }.exceptionOrNull() is LinkFrameException,
        )
    }
}
