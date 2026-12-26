package com.bydmate.app.agent.contacts

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * U4: the pure OBEX wire codec. Break vectors: header encodings (2-byte length 0x00/0x40,
 * 1-byte value 0x80, 4-byte value 0xC0),
 * the connection-id header present only with a session, continuation framing, rejected or
 * truncated frames failing closed to null instead of leaking partial phonebooks.
 */
class PbapObexClientTest {

    private fun frame(opcode: Int, body: ByteArray): ByteArray {
        val total = 3 + body.size
        val out = ByteArray(total)
        out[0] = opcode.toByte()
        out[1] = (total ushr 8).toByte()
        out[2] = total.toByte()
        body.copyInto(out, destinationOffset = 3)
        return out
    }

    private fun lengthHeader(id: Int, value: ByteArray): ByteArray {
        val length = 3 + value.size
        val out = ByteArray(length)
        out[0] = id.toByte()
        out[1] = (length ushr 8).toByte()
        out[2] = length.toByte()
        value.copyInto(out, destinationOffset = 3)
        return out
    }

    private fun bodyOf(packet: ByteArray): ByteArray = packet.copyOfRange(3, packet.size)

    // ---- refused access ----

    private fun exchange(vararg responses: ByteArray): PbapObexClient {
        val client = PbapObexClient()
        val input = ByteArrayInputStream(responses.fold(ByteArray(0)) { all, next -> all + next })
        assertNull(client.fetchPhonebook(input, ByteArrayOutputStream()))
        return client
    }

    private val connected = frame(0xA0, byteArrayOf(0x10, 0x00, 0x40, 0x00))

    @Test fun `unauthorized or forbidden means the phone refuses contacts access`() {
        for (code in listOf(0xC1, 0xC3)) {
            assertTrue("connect $code", exchange(frame(code, ByteArray(4))).accessRefused)
            assertTrue("get $code", exchange(connected, frame(code, ByteArray(0))).accessRefused)
        }
    }

    @Test fun `other rejections and a broken exchange are not a refusal`() {
        assertEquals(false, exchange(connected, frame(0xC4, ByteArray(0))).accessRefused)
        assertEquals(false, exchange(frame(0xD3, ByteArray(4))).accessRefused)
        assertEquals(false, exchange(connected).accessRefused)
    }

    // ---- packet builders ----

    @Test fun `connect packet carries version flags bounded size and the pbap target`() {
        val packet = PbapObexClient().connectPacket()
        assertEquals(0x80.toByte(), packet[0])
        assertEquals(packet.size, ((packet[1].toInt() and 0xFF) shl 8) or (packet[2].toInt() and 0xFF))
        assertEquals(PbapObexClient.VERSION_1_0.toByte(), packet[3])
        assertEquals(0x00.toByte(), packet[4])
        assertEquals(0x40.toByte(), packet[5])
        assertEquals(0x00.toByte(), packet[6])
        val headers = PbapObexClient.parseHeaders(bodyOf(packet), start = 4)
        assertEquals(1, headers.size)
        assertEquals(PbapObexClient.TARGET_HEADER, headers[0].id)
        assertArrayEquals(PbapObexClient.PBAP_TARGET_BYTES, headers[0].value)
    }

    @Test fun `connect max packet size is clamped to the protocol bounds`() {
        val tooSmall = PbapObexClient().connectPacket(1)
        assertEquals(0x01.toByte(), tooSmall[5])
        assertEquals(0x00.toByte(), tooSmall[6])
        val tooLarge = PbapObexClient().connectPacket(Int.MAX_VALUE)
        assertEquals(0xFF.toByte(), tooLarge[5])
        assertEquals(0xFF.toByte(), tooLarge[6])
    }

    @Test fun `final get without a connection id omits the connection header`() {
        val packet = PbapObexClient().getPacket(null)
        assertEquals(PbapObexClient.OPCODE_GET_FINAL.toByte(), packet[0])
        val headers = PbapObexClient.parseHeaders(bodyOf(packet))
        assertEquals(listOf(PbapObexClient.NAME_HEADER, PbapObexClient.TYPE_HEADER), headers.map { it.id })
        val name = String(headers[0].value, StandardCharsets.UTF_16BE).trimEnd('\u0000')
        assertEquals("telecom/pb.vcf", name)
        val type = headers[1].value
        assertEquals(0.toByte(), type[type.size - 1])
        assertEquals("x-bt/phonebook", String(type.copyOf(type.size - 1), StandardCharsets.US_ASCII))
    }

    @Test fun `final get with a connection id sends it as the first header`() {
        val packet = PbapObexClient().getPacket(0x01020304)
        val headers = PbapObexClient.parseHeaders(bodyOf(packet))
        assertEquals(PbapObexClient.CONNECTION_ID_HEADER, headers[0].id)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), headers[0].value)
    }

    @Test fun `continuation disconnect and abort omit the connection header when id is null`() {
        val client = PbapObexClient()
        assertArrayEquals(byteArrayOf(0x83.toByte(), 0, 3), client.continuationGetPacket(null))
        assertEquals(PbapObexClient.OPCODE_DISCONNECT.toByte(), client.disconnectPacket(null)[0])
        assertEquals(PbapObexClient.OPCODE_ABORT.toByte(), client.abortPacket(null)[0])
        val withId = client.disconnectPacket(7)
        assertEquals(0xCB.toByte(), withId[3])
        assertEquals(7.toByte(), withId[withId.size - 1])
    }

    // ---- header parsing ----

    @Test fun `all header encodings parse`() {
        val bytes = lengthHeader(0x01, byteArrayOf(9, 9)) +
            lengthHeader(0x41, byteArrayOf(8)) +
            byteArrayOf(0x81.toByte(), 5) +
            byteArrayOf(0xC2.toByte(), 1, 2, 3, 4)
        val headers = PbapObexClient.parseHeaders(bytes)
        assertEquals(listOf(0x01, 0x41, 0x81, 0xC2), headers.map { it.id })
        assertArrayEquals(byteArrayOf(9, 9), headers[0].value)
        assertArrayEquals(byteArrayOf(5), headers[2].value)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), headers[3].value)
    }

    @Test fun `truncated and invalid headers throw instead of misparsing`() {
        assertThrows(IOException::class.java) { PbapObexClient.parseHeaders(byteArrayOf(0x01, 0x00)) }
        assertThrows(IOException::class.java) { PbapObexClient.parseHeaders(byteArrayOf(0x01, 0x00, 0x02)) }
        assertThrows(IOException::class.java) { PbapObexClient.parseHeaders(byteArrayOf(0x01, 0x00, 0x0A, 1)) }
        assertThrows(IOException::class.java) { PbapObexClient.parseHeaders(byteArrayOf(0x81.toByte())) }
        assertThrows(IOException::class.java) { PbapObexClient.parseHeaders(byteArrayOf(0xC1.toByte(), 1, 2)) }
    }

    // ---- full exchange ----

    private fun connectResponse(connectionId: Int?): ByteArray {
        val fixed = byteArrayOf(PbapObexClient.VERSION_1_0.toByte(), 0, 0x40, 0)
        // The connection-id header uses OBEX's fixed 4-byte form (id 0xCB), not a length form.
        val headers = if (connectionId == null) ByteArray(0) else byteArrayOf(
            PbapObexClient.CONNECTION_ID_HEADER.toByte(),
            (connectionId ushr 24).toByte(), (connectionId ushr 16).toByte(),
            (connectionId ushr 8).toByte(), connectionId.toByte(),
        )
        return frame(PbapObexClient.RESPONSE_SUCCESS, fixed + headers)
    }

    @Test fun `fetch concatenates continuation chunks and disconnects`() {
        val server = connectResponse(7) +
            frame(PbapObexClient.RESPONSE_CONTINUE, lengthHeader(PbapObexClient.BODY_HEADER, "BEGIN:".toByteArray(StandardCharsets.UTF_8))) +
            frame(PbapObexClient.RESPONSE_SUCCESS, lengthHeader(PbapObexClient.END_OF_BODY_HEADER, "VCARD".toByteArray(StandardCharsets.UTF_8)))
        val out = ByteArrayOutputStream()
        val result = PbapObexClient().fetchPhonebook(ByteArrayInputStream(server), out)
        assertEquals("BEGIN:VCARD", String(result!!, StandardCharsets.UTF_8))
        val sent = out.toByteArray()
        assertEquals(PbapObexClient.OPCODE_CONNECT.toByte(), sent[0])
        assertTrue(sent.contains(PbapObexClient.OPCODE_DISCONNECT.toByte()))
    }

    @Test fun `fetch without a server connection id still completes the get`() {
        val server = connectResponse(null) +
            frame(PbapObexClient.RESPONSE_SUCCESS, lengthHeader(PbapObexClient.END_OF_BODY_HEADER, "OK".toByteArray(StandardCharsets.UTF_8)))
        val result = PbapObexClient().fetchPhonebook(ByteArrayInputStream(server), ByteArrayOutputStream())
        assertEquals("OK", String(result!!, StandardCharsets.UTF_8))
    }

    @Test fun `a rejected get aborts and returns null`() {
        val server = connectResponse(7) + frame(0xC3, ByteArray(0))
        val out = ByteArrayOutputStream()
        val result = PbapObexClient().fetchPhonebook(ByteArrayInputStream(server), out)
        assertNull(result)
        assertTrue(out.toByteArray().contains(PbapObexClient.OPCODE_ABORT.toByte()))
    }

    @Test fun `a rejected connect returns null before any get`() {
        val server = frame(0xC0, byteArrayOf(0x10, 0, 0x40, 0))
        val out = ByteArrayOutputStream()
        assertNull(PbapObexClient().fetchPhonebook(ByteArrayInputStream(server), out))
        assertEquals(PbapObexClient().connectPacket().size, out.size())
    }

    @Test fun `empty and truncated streams fail closed to null`() {
        assertNull(PbapObexClient().fetchPhonebook(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream()))
        val truncated = byteArrayOf(PbapObexClient.RESPONSE_SUCCESS.toByte(), 0, 10, 1, 2)
        assertNull(PbapObexClient().fetchPhonebook(ByteArrayInputStream(truncated), ByteArrayOutputStream()))
    }

    @Test fun `a frame shorter than its own header fails closed`() {
        val bad = byteArrayOf(PbapObexClient.RESPONSE_SUCCESS.toByte(), 0, 2)
        assertNull(PbapObexClient().fetchPhonebook(ByteArrayInputStream(bad), ByteArrayOutputStream()))
    }
}
