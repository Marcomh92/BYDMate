package com.bydmate.app.phonelink.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * `sms.send` codec contract (LP.9/LP.8): op_key shape, the LP.8 number rule (separators removed,
 * optional `+`, 3-20 digits) and the 1-2000 character text range are validated on both encode and
 * decode; an unknown response status decodes to [SendStatus.OTHER] instead of breaking (LP.6).
 */
class SmsCodecsTest {

    private fun fieldOf(block: () -> Unit): String {
        try {
            block()
        } catch (e: ContractFieldException) {
            return e.field
        }
        fail("expected ContractFieldException")
        return ""
    }

    @Test
    fun `send request round-trips op_key number and text`() {
        val request = SmsSendRequest(opKey = "sms-key-1", number = "+31612345678", text = "Invented sms")
        assertEquals(request, SmsCodecs.decodeSendRequest(SmsCodecs.encodeSendRequest(request)))
    }

    @Test
    fun `number with LP8 separators is accepted`() {
        val request = SmsSendRequest(opKey = "sms-key-2", number = "+31 (6) 1234-5678", text = "Invented sms")
        assertEquals(request, SmsCodecs.decodeSendRequest(SmsCodecs.encodeSendRequest(request)))
    }

    @Test
    fun `encoding strips unicode spaces and direction marks but keeps LP8 separators`() {
        // IOP-02: a pasted contact number carries a non-breaking space (U+00A0) and a
        // left-to-right mark (U+200E); both leave the wire form, LP.8 separators stay.
        val request = SmsSendRequest(
            opKey = "sms-key-nbsp",
            number = "+31" + 0xA0.toChar() + "(6)" + 0x200E.toChar() + " 1234-5678",
            text = "Invented sms",
        )
        val decoded = SmsCodecs.decodeSendRequest(SmsCodecs.encodeSendRequest(request))
        assertEquals("+31(6) 1234-5678", decoded.number)
    }

    @Test
    fun `request number prefers a valid e164 and falls back to the cleaned raw number`() {
        // IOP-02 at the codec seam RunningLateMonitor and MessageProposalHandler use.
        assertEquals(
            "+31612345678",
            SmsCodecs.requestNumber(number = "06-12345678", e164 = "+31 6 1234 5678"),
        )
        assertEquals(
            "0612345678",
            SmsCodecs.requestNumber(number = "06-12345678", e164 = "not-a-number"),
        )
        assertEquals(null, SmsCodecs.requestNumber(number = "not-a-number", e164 = null))
        assertEquals(null, SmsCodecs.requestNumber(number = null, e164 = "++31"))
    }

    @Test
    fun `route request numbers prefer e164 drop invalid numbers and dedupe cleaned forms`() {
        // IOP-02: the numbers of a messages.routes request get the same treatment.
        val numbers = listOf(
            ContactNumber(number = "06-12345678", type = ContactNumberType.MOBILE, primary = true, e164 = "+31 6 1234 5678"),
            ContactNumber(number = "not-a-number", type = ContactNumberType.MOBILE, primary = false),
            ContactNumber(number = "+31 6 1234 5678", type = ContactNumberType.MOBILE, primary = false),
            ContactNumber(number = "020-1234567", type = ContactNumberType.HOME, primary = false),
        )
        assertEquals(
            listOf("+31612345678", "0201234567"),
            MessagesCodecs.requestNumbers(numbers),
        )
    }

    @Test
    fun `wire request number keeps LP8 separators and rejects what cleaning cannot save`() {
        assertEquals("+31 (6) 1234-5678", LinkText.wireRequestNumber("+31 (6) 1234-5678"))
        assertEquals(
            "+31612345678",
            LinkText.wireRequestNumber("+31" + 0xA0.toChar() + "6" + 0x200E.toChar() + "12345678"),
        )
        assertEquals(null, LinkText.wireRequestNumber("not-a-number"))
        assertEquals(null, LinkText.wireRequestNumber("+12"))
    }

    @Test
    fun `invalid numbers are rejected on field number`() {
        for (number in listOf("not-a-number", "+12", "++31612345678", "+316123456789012345678")) {
            val field = fieldOf {
                SmsCodecs.encodeSendRequest(SmsSendRequest("k", number, "Invented sms"))
            }
            assertEquals("number $number", ContractNames.F_NUMBER, field)
        }
    }

    @Test
    fun `empty and overlong text are rejected on field text`() {
        assertEquals(
            ContractNames.F_TEXT,
            fieldOf { SmsCodecs.encodeSendRequest(SmsSendRequest("k", "+31612345678", "")) },
        )
        assertEquals(
            ContractNames.F_TEXT,
            fieldOf { SmsCodecs.encodeSendRequest(SmsSendRequest("k", "+31612345678", "x".repeat(2001))) },
        )
    }

    @Test
    fun `invalid op_key is rejected on field op_key`() {
        assertEquals(
            ContractNames.F_OP_KEY,
            fieldOf { SmsCodecs.encodeSendRequest(SmsSendRequest("bad key!", "+31612345678", "Invented sms")) },
        )
        assertEquals(
            ContractNames.F_OP_KEY,
            fieldOf { SmsCodecs.encodeSendRequest(SmsSendRequest("", "+31612345678", "Invented sms")) },
        )
    }

    @Test
    fun `decode rejects a request missing text`() {
        val body = jsonObject {
            put(ContractNames.F_OP_KEY, "k")
            put(ContractNames.F_NUMBER, "+31612345678")
        }
        assertEquals(ContractNames.F_TEXT, fieldOf { SmsCodecs.decodeSendRequest(body) })
    }

    @Test
    fun `send response round-trips and unknown status decodes to OTHER`() {
        val response = SmsSendResponse(status = SendStatus.SUBMITTED, parts = 2)
        assertEquals(response, SmsCodecs.decodeSendResponse(SmsCodecs.encodeSendResponse(response)))

        val future = jsonObject {
            put(ContractNames.F_STATUS, "future_status")
            put(ContractNames.F_PARTS, 1)
        }
        assertEquals(SendStatus.OTHER, SmsCodecs.decodeSendResponse(future).status)
    }

    @Test
    fun `encoding an OTHER status response is rejected`() {
        assertEquals(
            ContractNames.F_STATUS,
            fieldOf { SmsCodecs.encodeSendResponse(SmsSendResponse(SendStatus.OTHER, 1)) },
        )
    }
}
