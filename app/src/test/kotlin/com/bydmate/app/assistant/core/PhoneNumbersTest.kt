package com.bydmate.app.assistant.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `dialableNumber` and `dialString` (PhoneNumbers.kt): the single dialability rule shared by
 * the `call` tool (which number may be dialed) and the card builders (whether a Call button
 * renders), and the dial rule that turns a raw stored number into the string actually dialed
 * without ever adding or replacing a country code (D6).
 */
class PhoneNumbersTest {

    @Test
    fun `dialableNumber returns the dialString form and rejects numbers with no dialable digit`() {
        assertEquals("+31612344821", dialableNumber("+31 6 1234 4821"))
        assertEquals("0205550102", dialableNumber(" 020 555 0102 "))
        assertEquals("+123", dialableNumber("+abc123"))
        assertEquals("123", dialableNumber("call 123 now"))
        assertEquals("*123#", dialableNumber("*123#"))
        assertNull(dialableNumber("00"))
        assertNull(dialableNumber(null))
        assertNull(dialableNumber("   "))
        assertNull(dialableNumber("no digits here"))
        assertNull(dialableNumber("---"))
        assertNull(dialableNumber("+"))
    }

    @Test
    fun `dialString turns a raw stored number into the dialed string without inventing a country code`() {
        val table = listOf(
            "06-12345678" to "0612345678",
            "+31 6 1234 5678" to "+31612345678",
            "0031 6 1234 5678" to "+31612345678",
            "8 (916) 123-45-67" to "89161234567",
            "+7 916 123-45-67" to "+79161234567",
            "*123#" to "*123#",
            "+31 (0)6 12345678" to "+31612345678",
            "0031 (0)6 12345678" to "+31612345678",
        )
        for ((raw, expected) in table) {
            assertEquals("raw stored number $raw", expected, dialString(raw))
        }
    }

    @Test
    fun `dialString returns null when the raw number holds no digit`() {
        assertNull(dialString(null))
        assertNull(dialString(""))
        assertNull(dialString("   "))
        assertNull(dialString("no digits here"))
        assertNull(dialString("---"))
        assertNull(dialString("+"))
        assertNull(dialString("*#"))
        // A bare international prefix converts to a lone `+`, which holds no digit either.
        assertNull(dialString("00"))
    }

    @Test
    fun `dialableNumber agrees with dialString on every dialability verdict`() {
        // AC3 contract pin: guards against re-introducing a second dialability rule in
        // dialableNumber (the value tables above already pin the concrete verdicts).
        val raws = listOf(
            "+31 (0)6 12345678",
            "0031 (0)6 12345678",
            "*123#",
            "00",
            "no digits here",
            null,
        )
        for (raw in raws) {
            assertEquals("raw stored number $raw", dialString(raw), dialableNumber(raw))
        }
    }
}
