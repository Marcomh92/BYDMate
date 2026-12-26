package com.bydmate.app.phonelink.protocol

import com.bydmate.app.phonelink.PhoneMedia
import com.bydmate.app.phonelink.PhoneMediaKind
import com.bydmate.app.phonelink.toPhone
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** LP.9 `messages.media` and the message `media` object (protocol 1.1, `messages` version 2). */
class MediaCodecsTest {

    private fun json(text: String): JsonValue.Obj = StrictJson.parseObject(text)

    private fun posted(media: String): JsonValue.Obj = json(
        """{"thread":{"thread_id":"t1","app":"com.example","app_label":"Ex","group":false,"title":"Anna",""" +
            """"messages":[{"ts_ms":1,"from":"Anna","text":""$media}],"can_reply":true,"can_mark_read":true}}""",
    )

    private fun response(data: String, extra: String = ""): JsonValue.Obj = json(
        """{"media_id":"m1","kind":"audio","mime":"audio/ogg","total_bytes":3,"offset":0,"data":"$data"$extra}""",
    )

    @Test
    fun `proto minor of the car is 1`() {
        val hello = SessionCodecs.encodeHelloRequest(SessionHelloRequest(carVersion = "3.0.0"))

        assertEquals(JsonValue.Num("1"), hello.fields["proto_minor"])
    }

    @Test
    fun `media of a pushed message reaches the car's message`() {
        val body = posted(""","media":{"media_id":"m1","kind":"audio","mime":"audio/ogg","duration_ms":4200}""")

        val message = MessagesCodecs.decodePostedPush(body).thread.toPhone().messages.single()

        assertEquals(PhoneMedia("m1", PhoneMediaKind.AUDIO, "audio/ogg", 4200L), message.media)
        assertEquals("", message.text)
    }

    @Test
    fun `media without the optional fields and with a kind of a later version is other`() {
        val body = posted(""","media":{"media_id":"m1","kind":"sticker"}""")

        val message = MessagesCodecs.decodePostedPush(body).thread.toPhone().messages.single()

        assertEquals(PhoneMedia("m1", PhoneMediaKind.OTHER), message.media)
    }

    @Test
    fun `a message of a version 1 phone has no media`() {
        assertNull(MessagesCodecs.decodePostedPush(posted("")).thread.toPhone().messages.single().media)
    }

    @Test
    fun `media without a media_id is rejected`() {
        assertThrows(ContractFieldException::class.java) {
            MessagesCodecs.decodePostedPush(posted(""","media":{"kind":"image"}"""))
        }
    }

    @Test
    fun `request defaults to offset zero and the largest part`() {
        val request = MessagesCodecs.decodeMediaRequest(json("""{"media_id":"m1"}"""))

        assertEquals(0L, request.offset)
        assertEquals(131_072, request.maxBytes)
    }

    @Test
    fun `request outside the LP9 bounds is rejected`() {
        val invalid = listOf(
            MessagesMediaRequest("m1", offset = -1),
            MessagesMediaRequest("m1", maxBytes = 0),
            MessagesMediaRequest("m1", maxBytes = 131_073),
            MessagesMediaRequest("m".repeat(129)),
        )
        for (request in invalid) {
            assertThrows("$request", ContractFieldException::class.java) {
                MessagesCodecs.encodeMediaRequest(request)
            }
        }
    }

    @Test
    fun `response data is unpadded base64url`() {
        val decoded = MessagesCodecs.decodeMediaResponse(response("-_8A", ""","duration_ms":7"""))

        assertArrayEquals(byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0), decoded.data)
        assertEquals(7L, decoded.durationMs)
    }

    @Test
    fun `response with data that is not base64url is rejected`() {
        for (data in listOf("+/8A", "%%%%", "A")) {
            assertThrows(data, ContractFieldException::class.java) {
                MessagesCodecs.decodeMediaResponse(response(data))
            }
        }
    }
}
