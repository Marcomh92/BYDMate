package com.bydmate.app.assistant.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `dialableNumber` (PhoneNumbers.kt): the single dialability rule shared by the `call` tool
 * (which number may be dialed) and the card builders (whether a Call button renders).
 */
class PhoneNumbersTest {

    @Test
    fun `dialableNumber keeps digits and a leading plus and rejects digit-free text`() {
        assertEquals("+31612344821", dialableNumber("+31 6 1234 4821"))
        assertEquals("0205550102", dialableNumber(" 020 555 0102 "))
        assertEquals("+123", dialableNumber("+abc123"))
        assertEquals("123", dialableNumber("call 123 now"))
        assertNull(dialableNumber(null))
        assertNull(dialableNumber("   "))
        assertNull(dialableNumber("no digits here"))
        assertNull(dialableNumber("---"))
        assertNull(dialableNumber("+"))
    }
}
