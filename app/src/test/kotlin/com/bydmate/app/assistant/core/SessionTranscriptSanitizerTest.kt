package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.llm.LlmProviderMetadata
import com.bydmate.app.assistant.llm.LlmRoute
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D3 redaction of the session transcript: phone formats (international, RU domestic, NL
 * national, `00` prefix, long digit runs), ModelViews address shapes (addressView
 * `formatted`, placeSummary/placeDetail `address`, nested and array forms), coordinates,
 * contact identifiers, secrets, idempotency and reasoning extraction.
 */
class SessionTranscriptSanitizerTest {

    @Test
    fun `maskPersonalData masks international and domestic phone formats`() {
        val formats = listOf(
            "+31 6 12345678",
            "0031 6 12345678",
            "06 12345678",
            "06-12345678",
            "0612345678",
            "06 12 34 56 78",
            "(020) 123 4567",
            "020 123 4567",
            "8 916 123-45-67",
            "89161234567",
            "31612345678",
        )
        formats.forEach { raw ->
            assertEquals("bel <phone> nu", SessionTranscriptSanitizer.maskPersonalData("bel $raw nu"))
        }
        val json = SessionTranscriptSanitizer.maskPersonalData("{\"phone\":\"06 12345678\"}")
        assertEquals("{\"phone\":\"<phone>\"}", json)
    }

    @Test
    fun `maskPersonalData leaves years dates clocks versions and short numbers untouched`() {
        val untouched = listOf(
            "In 2024 the timer ends at 12:30",
            "Version 3.16.0, battery 12 percent",
            "A route of 12345678 metres and 8 stops",
            "Date 2024-01-15 at 12:30:00 plus 30000 ms",
            "Ik rij om 12:30 naar het museum in 2024",
            "see a/b testing in src/main for 1.5 kilometres",
            "temperature 0.5 and speed ratio 1.5",
        )
        untouched.forEach { raw ->
            assertEquals(raw, SessionTranscriptSanitizer.maskPersonalData(raw))
        }
    }

    @Test
    fun `maskPersonalData masks whole ModelViews address values including commas and escapes`() {
        val shapes = listOf(
            "{\"ref\":\"a1\",\"formatted\":\"Kerkstraat 12, 1012 AB Amsterdam\",\"has_coordinates\":true}",
            "{\"ref\":\"p1\",\"name\":\"Cafe\",\"address\":\"Kerkstraat 12, 1012 AB Amsterdam\",\"distance_km\":1.2}",
            "{\"address\":\"Damrak 1, 1012 LG Amsterdam\",\"has_phone\":true}",
            "{\"address\":{\"formatted\":\"Kerkstraat 12, Amsterdam\",\"street_name\":\"Kerkstraat\"}}",
            "{\"formatted\":\"Kerkstraat \\\"12\\\" West, Amsterdam\"}",
            "{\"street_name\":\"Kerkstraat\",\"house_number\":\"12\",\"postal_code\":\"1012 AB\"}",
            "{\"formatted_address\":\"Herengracht 420, 1017 BZ Amsterdam\"}",
        )
        shapes.forEach { raw ->
            val masked = SessionTranscriptSanitizer.maskPersonalData(raw)
            assertTrue("address not masked: $raw -> $masked", masked.contains("<address>"))
            assertFalse("street leaked: $raw -> $masked", masked.contains("Kerkstraat"))
            assertFalse("postal code leaked: $raw -> $masked", masked.contains("1012"))
            assertFalse("city leaked: $raw -> $masked", masked.contains("Amsterdam"))
        }
    }

    @Test
    fun `maskPersonalData masks single-line address arrays element by element`() {
        val raw = "{\"addresses\":[\"Kerkstraat 12, Amsterdam\",\"Damrak 1, Amsterdam\"],\"count\":2}"
        val masked = SessionTranscriptSanitizer.maskPersonalData(raw)
        assertFalse(masked.contains("Kerkstraat"))
        assertFalse(masked.contains("Damrak"))
        assertTrue(masked.contains("\"count\":2"))
        assertEquals(2, masked.split("<address>").size - 1)

        val scalar = SessionTranscriptSanitizer.maskPersonalData("{\"address\":[\"Kerkstraat 12, Amsterdam\"]}")
        assertFalse(scalar.contains("Kerkstraat"))
        assertEquals("{\"tags\":[\"Kerkstraat\"]}", SessionTranscriptSanitizer.maskPersonalData("{\"tags\":[\"Kerkstraat\"]}"))
        assertEquals("{\"addresses\":[]}", SessionTranscriptSanitizer.maskPersonalData("{\"addresses\":[]}"))
    }

    @Test
    fun `maskPersonalData masks a plain-text address line but keeps the next line`() {
        val raw = "address: Kerkstraat 12, 1012 AB Amsterdam\nthe museum opens at 12:30"
        val masked = SessionTranscriptSanitizer.maskPersonalData(raw)
        assertFalse(masked.contains("Kerkstraat"))
        assertFalse(masked.contains("1012 AB"))
        assertTrue(masked.contains("address: <address>"))
        assertTrue(masked.endsWith("the museum opens at 12:30"))
    }

    @Test
    fun `maskPersonalData masks coordinates contacts secrets emails and tel URIs`() {
        val raw = "at 52.370216, 4.895168 mail jan.dev@example.com tel:+31612345678 " +
            "contact_id=contact-42 Authorization: Bearer abcdef123456 sk-live-987654 api_key=supersecretvalue"
        val masked = SessionTranscriptSanitizer.maskPersonalData(raw)
        assertTrue(masked.contains("<coords>"))
        assertTrue(masked.contains("<email>"))
        assertTrue(masked.contains("<phone>"))
        assertTrue(masked.contains("<contact>"))
        assertTrue(masked.contains("<redacted>"))
        assertFalse(masked.contains("52.370216"))
        assertFalse(masked.contains("jan.dev@example.com"))
        assertFalse(masked.contains("contact-42"))
        assertFalse(masked.contains("abcdef123456"))
        assertFalse(masked.contains("supersecretvalue"))
        assertTrue(SessionTranscriptSanitizer.maskPersonalData("route geo:52.37,4.89 end").contains("geo:..."))
        val contactJson = SessionTranscriptSanitizer.maskPersonalData("{\"contactId\":\"abc-123\"}")
        assertFalse(contactJson.contains("abc-123"))
        assertTrue(contactJson.contains("<contact>"))
    }

    @Test
    fun `maskPersonalData is idempotent on already masked text`() {
        val raw = "bel +31 6 12345678 of mail jan@example.com, address Kerkstraat 12, " +
            "Amsterdam, geo:52.37,4.89, key sk-live-987654"
        val once = SessionTranscriptSanitizer.maskPersonalData(raw)
        assertEquals(once, SessionTranscriptSanitizer.maskPersonalData(once))
        val already = SessionTranscriptSanitizer.sanitizeText("<phone> <address> <redacted> <email>")
        assertEquals("<phone> <address> <redacted> <email>", already.text)
        assertFalse(already.redacted)
    }

    @Test
    fun `sanitizeText caps length without splitting surrogate pairs and flags only masking`() {
        val phoneLong = SessionTranscriptSanitizer.sanitizeText("call 06 12345678 " + "x".repeat(3000))
        assertTrue(phoneLong.redacted)
        assertEquals(2000, phoneLong.text.length)
        assertTrue(phoneLong.text.endsWith("..."))
        assertFalse(phoneLong.text.contains("12345678"))

        val plainLong = SessionTranscriptSanitizer.sanitizeText("x".repeat(3000))
        assertFalse(plainLong.redacted)
        assertEquals(2000, plainLong.text.length)

        val short = SessionTranscriptSanitizer.sanitizeText("abcdefghijklm", maxChars = 10)
        assertEquals("abcdefg...", short.text)
        assertFalse(short.redacted)

        val longDigits = SessionTranscriptSanitizer.sanitizeText("1234567890123", maxChars = 10)
        assertEquals("<phone>", longDigits.text)
        assertTrue(longDigits.redacted)

        val emoji = "😀"
        assertEquals("...", SessionTranscriptSanitizer.sanitizeText(emoji.repeat(10), maxChars = 4).text)
        assertEquals(emoji + "...", SessionTranscriptSanitizer.sanitizeText(emoji.repeat(10), maxChars = 5).text)
    }

    @Test
    fun `redactArguments fully redacts contact and call arguments case-insensitively`() {
        val args = "{\"name\":\"Jan\",\"phone\":\"06 12345678\"}"
        listOf("contact_details", "call", "Call", "CONTACT_DETAILS").forEach { name ->
            val result = SessionTranscriptSanitizer.redactArguments(name, args)
            assertEquals("<${args.length} chars, redacted>", result.text)
            assertTrue(result.redacted)
        }
        val place = SessionTranscriptSanitizer.redactArguments(
            "place_details",
            "{\"address\":\"Kerkstraat 12, Amsterdam\",\"phone\":\"06 12345678\"}",
        )
        assertTrue(place.redacted)
        assertFalse(place.text.contains("Kerkstraat"))
        assertFalse(place.text.contains("12345678"))
        val plain = SessionTranscriptSanitizer.redactArguments("weather", "{\"city\":\"Amsterdam\"}")
        assertEquals("{\"city\":\"Amsterdam\"}", plain.text)
        assertFalse(plain.redacted)
    }

    @Test
    fun `extractReasoningDetailed falls back from blank text and ignores encrypted blobs`() {
        assertEquals(ExtractedReasoning(emptyList(), false), SessionTranscriptSanitizer.extractReasoningDetailed(null))
        assertEquals(
            ExtractedReasoning(emptyList(), false),
            SessionTranscriptSanitizer.extractReasoningDetailed(LlmProviderMetadata(LlmRoute("c", "m"))),
        )

        val details = JSONArray()
            .put(JSONObject().put("text", "").put("summary", "summary fallback").put("data", "BLOBSECRET"))
            .put(JSONObject().put("text", "thinking about 06 12345678"))
            .put("plain string entry")
            .put(JSONObject().put("data", "only-encrypted"))
            .put(JSONObject().put("content", "content fallback"))
            .put(JSONObject().put("text", "   "))
            .put(42)
        val withDetails = LlmProviderMetadata(
            route = LlmRoute("conn-a", "model-a"),
            messageFields = JSONObject().put("reasoning_details", details),
        )
        val extracted = SessionTranscriptSanitizer.extractReasoningDetailed(withDetails)
        assertEquals(
            listOf("summary fallback", "thinking about <phone>", "plain string entry", "content fallback"),
            extracted.entries,
        )
        assertTrue(extracted.redacted)
        assertEquals(extracted.entries, SessionTranscriptSanitizer.extractReasoning(withDetails))

        val many = JSONArray()
        repeat(20) { index -> many.put("entry $index") }
        val capped = SessionTranscriptSanitizer.extractReasoningDetailed(
            LlmProviderMetadata(
                route = LlmRoute("conn-a", "model-a"),
                messageFields = JSONObject().put("reasoning_details", many),
            ),
        )
        assertEquals(16, capped.entries.size)
        assertEquals("entry 0", capped.entries.first())
        assertEquals("entry 15", capped.entries.last())
        assertFalse(capped.redacted)
    }
}
