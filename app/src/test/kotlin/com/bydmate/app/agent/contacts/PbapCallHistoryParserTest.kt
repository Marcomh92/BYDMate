package com.bydmate.app.agent.contacts

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P12-T1 (plan Section 4.7.1): PBAP call-history pulls keep the first (newest) card, read
 * `X-IRMC-CALL-DATETIME` as local time unless zoned, and the OBEX client carries the
 * call-history path instead of a hard-coded phonebook path.
 */
class PbapCallHistoryParserTest {

    private fun card(name: String?, number: String?, dateTime: String, type: String): String = buildString {
        append("BEGIN:VCARD\r\nVERSION:3.0\r\n")
        if (name != null) append("FN:$name\r\n")
        if (number != null) append("TEL:$number\r\n")
        append("X-IRMC-CALL-DATETIME;TYPE=$type:$dateTime\r\nEND:VCARD\r\n")
    }

    private fun localMs(dateTime: String): Long = LocalDateTime.parse(dateTime)
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test
    fun `parseCallHistory keeps the first card instead of dropping it as an owner card`() {
        val listing = card("Anna de Vries", "+31 6 1111 4821", "20260701T120500", "MISSED") +
            card("Jan Bakker", "+31 6 2222 9034", "20260701T110000", "RECEIVED") +
            card(null, "+31 6 3333 7719", "20260701T100000", "DIALED")

        val entries = PbapVCardParser.parseCallHistory(listing)

        assertEquals(3, entries.size)
        assertEquals("Anna de Vries", entries[0].name)
        assertEquals("+31 6 1111 4821", entries[0].number)
        assertEquals(PbapCallType.MISSED, entries[0].type)
        assertEquals(localMs("2026-07-01T12:05:00"), entries[0].calledAtMs)
        assertEquals(PbapCallType.INCOMING, entries[1].type)
        assertEquals(PbapCallType.OUTGOING, entries[2].type)
        assertEquals(null, entries[2].name)
    }

    @Test
    fun `parseCallHistoryBytes reads UTF-8 listing bytes with the newest call first`() {
        val listing = card("Sanne Visser", "+31 6 4444 2210", "20260702T090000", "MISSED")

        val entries = PbapVCardParser.parseCallHistoryBytes(listing.toByteArray(StandardCharsets.UTF_8))

        assertEquals(1, entries.size)
        assertEquals("Sanne Visser", entries[0].name)
        assertEquals(localMs("2026-07-02T09:00:00"), entries[0].calledAtMs)
    }

    @Test
    fun `zoned call datetime with Z or offset is read as an instant not local time`() {
        val listing = card("Anna de Vries", "+31 6 1111 4821", "20260701T120500Z", "MISSED") +
            card("Jan Bakker", "+31 6 2222 9034", "20260701T120500+0200", "MISSED") +
            card("Sanne Visser", "+31 6 4444 2210", "20260701T120500+02:00", "MISSED") +
            card("Piet Smit", "+31 6 7777 3310", "20260701T120500-0500", "MISSED")

        val entries = PbapVCardParser.parseCallHistory(listing)

        assertEquals(Instant.parse("2026-07-01T12:05:00Z").toEpochMilli(), entries[0].calledAtMs)
        assertEquals(Instant.parse("2026-07-01T10:05:00Z").toEpochMilli(), entries[1].calledAtMs)
        assertEquals(Instant.parse("2026-07-01T10:05:00Z").toEpochMilli(), entries[2].calledAtMs)
        assertEquals(Instant.parse("2026-07-01T17:05:00Z").toEpochMilli(), entries[3].calledAtMs)
    }

    @Test
    fun `cards without a valid timestamp or any caller identity are skipped`() {
        val listing = card("Anna de Vries", "+31 6 1111 4821", "not-a-date", "MISSED") +
            card(null, null, "20260701T120500", "MISSED") +
            card(null, "+31 6 2222 9034", "20260701T110000", "MISSED")

        val entries = PbapVCardParser.parseCallHistory(listing)

        assertEquals(1, entries.size)
        assertEquals("+31 6 2222 9034", entries[0].number)
    }

    @Test
    fun `unknown call type param stays unknown so the listing path supplies the type`() {
        val entries = PbapVCardParser.parseCallHistory(
            card("Anna de Vries", "+31 6 1111 4821", "20260701T120500", "WHATEVER"),
        )

        assertEquals(PbapCallType.UNKNOWN, entries.single().type)
    }

    @Test
    fun `getPacket carries the call history path and defaults to the phonebook path`() {
        val client = PbapObexClient()
        val ich = utf16Be(PbapObexClient.PBAP_CALL_INCOMING_PATH)
        val pb = utf16Be(PbapObexClient.PBAP_PATH)

        val callPacket = client.getPacket(null, path = PbapObexClient.PBAP_CALL_INCOMING_PATH)
        val bookPacket = client.getPacket(null)

        assertTrue("ich packet must name telecom/ich.vcf", contains(callPacket, ich))
        assertTrue(
            "ich packet must carry the literal telecom/ich.vcf name header",
            contains(callPacket, utf16Be("telecom/ich.vcf")),
        )
        assertTrue("default packet must name telecom/pb.vcf", contains(bookPacket, pb))
        assertEquals(PbapObexClient.PBAP_CALL_INCOMING_PATH, "telecom/ich.vcf")
        assertEquals(
            PbapObexClient.PBAP_CALL_OUTGOING_PATH,
            "telecom/och.vcf",
        )
        assertEquals(PbapObexClient.PBAP_CALL_MISSED_PATH, "telecom/mch.vcf")
    }

    @Test
    fun `fetchPhonebook sends the requested call listing path over OBEX`() {
        val payload = card("Anna de Vries", "+31 6 1111 4821", "20260701T120500", "MISSED")
            .toByteArray(StandardCharsets.UTF_8)
        val input = ByteArrayInputStream(connectResponse() + getResponse(payload))
        val output = ByteArrayOutputStream()

        val bytes = PbapObexClient().fetchPhonebook(
            input,
            output,
            PbapObexClient.PBAP_CALL_MISSED_PATH,
        )

        assertArrayEquals(payload, bytes)
        assertTrue(
            "GET must carry telecom/mch.vcf",
            contains(output.toByteArray(), utf16Be(PbapObexClient.PBAP_CALL_MISSED_PATH)),
        )
    }

    private fun utf16Be(text: String): ByteArray = text.toByteArray(StandardCharsets.UTF_16BE)

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean =
        haystack.indices.any { start ->
            start + needle.size <= haystack.size && needle.indices.all { haystack[start + it] == needle[it] }
        }

    private fun frame(opcode: Int, body: ByteArray): ByteArray {
        val total = body.size + 3
        return byteArrayOf(opcode.toByte(), (total ushr 8).toByte(), total.toByte()) + body
    }

    private fun connectResponse(): ByteArray {
        val body = byteArrayOf(0x10, 0x00, 0x40, 0x00) +
            byteArrayOf(PbapObexClient.CONNECTION_ID_HEADER.toByte(), 0, 0, 0, 7)
        return frame(PbapObexClient.RESPONSE_SUCCESS, body)
    }

    private fun getResponse(payload: ByteArray): ByteArray {
        val length = payload.size + 3
        val body = byteArrayOf(
            PbapObexClient.BODY_HEADER.toByte(),
            (length ushr 8).toByte(),
            length.toByte(),
        ) + payload
        return frame(PbapObexClient.RESPONSE_SUCCESS, body)
    }
}
