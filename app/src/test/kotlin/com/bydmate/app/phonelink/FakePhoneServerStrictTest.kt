package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CarHandshake
import com.bydmate.app.phonelink.protocol.CarPairing
import com.bydmate.app.phonelink.protocol.CarSession
import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.HandshakeResult
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.LinkCrypto
import com.bydmate.app.phonelink.protocol.LinkEnvelope
import com.bydmate.app.phonelink.protocol.LinkMessage
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.P256KeyPair
import com.bydmate.app.phonelink.protocol.PairingRecord
import com.bydmate.app.phonelink.protocol.PairingResult
import com.bydmate.app.phonelink.protocol.SessionEvent
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import com.bydmate.app.phonelink.protocol.StrictJson
import com.bydmate.app.phonelink.protocol.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Strict-contract tests for [FakePhoneServer] (W-02): the fake now enforces the session, write and
 * calendar rules of LP.6/LP.9 instead of answering `{}`. Most cases drive a real [CarSession];
 * the envelope-order cases (missing/second hello, unknown op, >8 outstanding) fabricate encrypted
 * frames directly because the car session correctly refuses to produce them.
 *
 * Logic verified: hello-first ordering, unknown_op, busy beyond 8 outstanding, op_key validity /
 * replay / cross-op reuse / started-without-result, sms rate limiting, and every LP.9 calendar
 * write refusal (`tz`/`all_day` on a series, series moved to another day, wrong
 * `instance_begin_ms`, unsupported rrule, read-only/not-organizer/has-attendees order).
 * Bugs documented: REM-02 (production sends `tz` for a repeating reminder; see the REM-02 test).
 */
class FakePhoneServerStrictTest {

    private fun newCarPairing(): CarPairing = CarPairing(
        carId = Lp14Vectors.carId,
        carName = Lp14Vectors.CAR_NAME,
        keyPair = P256KeyPair.fromPrivateScalar(Lp14Vectors.dCar),
        carNonce = Lp14Vectors.nCar,
    )

    private fun completePairing(car: CarPairing, fake: FakePhoneServer): PairingRecord {
        car.start(NOW)
        val commit = fake.onPlainBody(car.pollOutbound()!!)!!
        assertTrue(car.onPlainFrame(commit, NOW + 1) == null)
        val reveal = fake.onPlainBody(car.pollOutbound()!!)!!
        assertTrue(car.onPlainFrame(reveal, NOW + 2) is PairingResult.CodeReady)
        assertTrue(car.confirmByUser() == null)
        val phoneConfirm = fake.onPlainBody(car.pollOutbound()!!)!!
        return (car.onPlainFrame(phoneConfirm, NOW + 3) as PairingResult.Completed).record
    }

    private fun handshaken(fake: FakePhoneServer): Pair<CarHandshake, FakePhoneServer> {
        val record = completePairing(newCarPairing(), fake)
        val hs = CarHandshake(record.pairingKeyCopy(), Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a)
        hs.start(NOW + 10)
        val challenge = fake.onPlainBody(hs.pollOutbound()!!)!!
        assertTrue(hs.onPlainFrame(challenge, NOW + 11) == null)
        val ok = fake.onPlainBody(hs.pollOutbound()!!)!!
        assertTrue(hs.onPlainFrame(ok, NOW + 12) is HandshakeResult.Ready)
        return hs to fake
    }

    private fun established(fake: FakePhoneServer = FakePhoneServer()): Pair<CarSession, FakePhoneServer> {
        val record = completePairing(newCarPairing(), fake)
        val hs = CarHandshake(record.pairingKeyCopy(), Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a)
        hs.start(NOW + 10)
        val challenge = fake.onPlainBody(hs.pollOutbound()!!)!!
        assertTrue(hs.onPlainFrame(challenge, NOW + 11) == null)
        val ok = fake.onPlainBody(hs.pollOutbound()!!)!!
        val keys = (hs.onPlainFrame(ok, NOW + 12) as HandshakeResult.Ready).keys
        val session = CarSession(keys, SessionHelloRequest(carVersion = "3.0.0", carName = Lp14Vectors.CAR_NAME))
        session.start(NOW)
        val frames = fake.onSecureBody(session.pollOutbound()!!)
        assertEquals("HelloAccepted", session.onSecureFrame(frames.single(), NOW).single()::class.simpleName)
        return session to fake
    }

    private fun send(session: CarSession, fake: FakePhoneServer, op: String, body: JsonValue.Obj): SessionEvent {
        val id = session.sendRequest(op, body, NOW + 1) ?: fail("session refused $op")
        val frames = fake.onSecureBody(session.pollOutbound()!!)
        assertEquals("one reply for $op", 1, frames.size)
        val event = session.onSecureFrame(frames.single(), NOW + 2).single()
        assertTrue(event is SessionEvent.ResponseReceived || event is SessionEvent.ErrorReceived)
        return event
    }

    private fun errorOf(event: SessionEvent): ContractError {
        val received = event as? SessionEvent.ErrorReceived
            ?: throw AssertionError("expected error, got $event")
        return received.error
    }

    private fun updateBody(eventId: String, instance: Long, set: JsonValue.Obj, opKey: String = "strict-update-1") =
        jsonObject {
            put(ContractNames.F_OP_KEY, opKey)
            put(ContractNames.F_EVENT_ID, eventId)
            put(ContractNames.F_SCOPE, ContractNames.SCOPE_ALL)
            put(ContractNames.F_INSTANCE_BEGIN_MS, instance)
            put(ContractNames.F_SET, set)
        }

    // --- REM-02: the shape the phone rejects ---

    // LP.9 allows `tz` only on a non-repeating event. The strict fake must keep rejecting it on a
    // series, so a car change that sends it again (REM-02) fails a test. Do not accept `tz` here.
    @Test
    fun `REM-02 tz on a repeating event update is bad_request field tz`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_CALENDAR_UPDATE,
            updateBody(
                "evt-weekly",
                WEEKLY_FIRST,
                jsonObject {
                    put(ContractNames.F_TITLE, "Invented renamed")
                    put(ContractNames.F_TZ, "Europe/Amsterdam")
                },
            ),
        )
        val error = errorOf(event)
        assertEquals(ContractNames.ERROR_BAD_REQUEST, error.code)
        assertEquals(ContractNames.F_TZ, error.field)
    }

    @Test
    fun `series update without tz succeeds`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_CALENDAR_UPDATE,
            updateBody(
                "evt-weekly",
                WEEKLY_FIRST,
                jsonObject { put(ContractNames.F_TITLE, "Invented renamed") },
            ),
        )
        val received = event as SessionEvent.ResponseReceived
        assertEquals("evt-weekly", (received.body[ContractNames.F_EVENT_ID] as JsonValue.Str).value)
    }

    @Test
    fun `moving a series to another local day is bad_request field begin_ms`() {
        val (session, fake) = established()
        // Tuesday 2026-12-22 08:00 UTC = 09:00 Europe/Amsterdam, one day after the Monday instance.
        val event = send(
            session,
            fake,
            ContractNames.OP_CALENDAR_UPDATE,
            updateBody(
                "evt-weekly",
                WEEKLY_FIRST,
                jsonObject {
                    put(ContractNames.F_BEGIN_MS, WEEKLY_FIRST + DAY_MS)
                    put(ContractNames.F_END_MS, WEEKLY_FIRST + DAY_MS + 1_800_000L)
                },
            ),
        )
        val error = errorOf(event)
        assertEquals(ContractNames.ERROR_BAD_REQUEST, error.code)
        assertEquals(ContractNames.F_BEGIN_MS, error.field)
    }

    @Test
    fun `all_day on a repeating event is bad_request field all_day`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_CALENDAR_UPDATE,
            updateBody(
                "evt-weekly",
                WEEKLY_FIRST,
                jsonObject { put(ContractNames.F_ALL_DAY, true) },
            ),
        )
        val error = errorOf(event)
        assertEquals(ContractNames.ERROR_BAD_REQUEST, error.code)
        assertEquals(ContractNames.F_ALL_DAY, error.field)
    }

    @Test
    fun `wrong instance_begin_ms on update is not_found`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_CALENDAR_UPDATE,
            updateBody(
                "evt-weekly",
                WEEKLY_FIRST + 3_600_000L,
                jsonObject { put(ContractNames.F_TITLE, "Invented renamed") },
            ),
        )
        assertEquals(ContractNames.ERROR_NOT_FOUND, errorOf(event).code)
    }

    @Test
    fun `unsupported rrule values on create are bad_request field rrule`() {
        val badRules = listOf(
            "FREQ=HOURLY",
            "FREQ=DAILY;BYDAY=MO",
            "FREQ=WEEKLY;COUNT=3;UNTIL=20270104T080000Z",
            "freq=DAILY",
            "FREQ=WEEKLY;BYDAY=XX",
        )
        for (rule in badRules) {
            val (session, fake) = established()
            val event = send(
                session,
                fake,
                ContractNames.OP_CALENDAR_CREATE,
                jsonObject {
                    put(ContractNames.F_OP_KEY, "strict-create-1")
                    put(ContractNames.F_CALENDAR_ID, "cal-1")
                    put(ContractNames.F_TITLE, "Invented created")
                    put(ContractNames.F_BEGIN_MS, SINGLE_BEGIN)
                    put(ContractNames.F_END_MS, SINGLE_END)
                    put(ContractNames.F_ALL_DAY, false)
                    put(ContractNames.F_TZ, "Europe/Amsterdam")
                    put(ContractNames.F_RRULE, rule)
                },
            )
            val error = errorOf(event)
            assertEquals("rule $rule", ContractNames.ERROR_BAD_REQUEST, error.code)
            assertEquals("rule $rule", ContractNames.F_RRULE, error.field)
        }
    }

    @Test
    fun `create on a read-only calendar is not_allowed read_only_calendar`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_CALENDAR_CREATE,
            jsonObject {
                put(ContractNames.F_OP_KEY, "strict-create-ro")
                put(ContractNames.F_CALENDAR_ID, "cal-ro")
                put(ContractNames.F_TITLE, "Invented created")
                put(ContractNames.F_BEGIN_MS, SINGLE_BEGIN)
                put(ContractNames.F_END_MS, SINGLE_END)
                put(ContractNames.F_ALL_DAY, false)
                put(ContractNames.F_TZ, "Europe/Amsterdam")
            },
        )
        val error = errorOf(event)
        assertEquals(ContractNames.ERROR_NOT_ALLOWED, error.code)
        assertEquals(ContractNames.REASON_READ_ONLY_CALENDAR, error.reason)
    }

    @Test
    fun `update write rules answer read_only_calendar then not_organizer then has_attendees`() {
        fun reasonFor(eventId: String, instance: Long): String? {
            val (session, fake) = established()
            val event = send(
                session,
                fake,
                ContractNames.OP_CALENDAR_UPDATE,
                updateBody(eventId, instance, jsonObject { put(ContractNames.F_TITLE, "Invented renamed") }),
            )
            return errorOf(event).reason
        }
        assertEquals(ContractNames.REASON_READ_ONLY_CALENDAR, reasonFor("evt-ro", 1_798_027_200_000L))
        assertEquals(ContractNames.REASON_NOT_ORGANIZER, reasonFor("evt-notmine", 1_798_020_000_000L))
        assertEquals(ContractNames.REASON_HAS_ATTENDEES, reasonFor("evt-team", 1_798_023_600_000L))
    }

    @Test
    fun `delete scope this without instance_begin_ms is bad_request`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_CALENDAR_DELETE,
            jsonObject {
                put(ContractNames.F_OP_KEY, "strict-delete-1")
                put(ContractNames.F_EVENT_ID, "evt-weekly")
                put(ContractNames.F_SCOPE, ContractNames.SCOPE_THIS)
            },
        )
        val error = errorOf(event)
        assertEquals(ContractNames.ERROR_BAD_REQUEST, error.code)
        assertEquals(ContractNames.F_INSTANCE_BEGIN_MS, error.field)
    }

    @Test
    fun `delete with a wrong instance_begin_ms is not_found`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_CALENDAR_DELETE,
            jsonObject {
                put(ContractNames.F_OP_KEY, "strict-delete-2")
                put(ContractNames.F_EVENT_ID, "evt-weekly")
                put(ContractNames.F_SCOPE, ContractNames.SCOPE_THIS)
                put(ContractNames.F_INSTANCE_BEGIN_MS, WEEKLY_FIRST + 3_600_000L)
            },
        )
        assertEquals(ContractNames.ERROR_NOT_FOUND, errorOf(event).code)
    }

    @Test
    fun `reply to an unknown thread is not_found and to a no-reply thread is not_allowed`() {
        val (session, fake) = established()
        val unknown = send(
            session,
            fake,
            ContractNames.OP_MESSAGES_REPLY,
            jsonObject {
                put(ContractNames.F_OP_KEY, "strict-reply-1")
                put(ContractNames.F_THREAD_ID, "t-unknown")
                put(ContractNames.F_TEXT, "Invented reply")
            },
        )
        assertEquals(ContractNames.ERROR_NOT_FOUND, errorOf(unknown).code)

        val noReply = send(
            session,
            fake,
            ContractNames.OP_MESSAGES_REPLY,
            jsonObject {
                put(ContractNames.F_OP_KEY, "strict-reply-2")
                put(ContractNames.F_THREAD_ID, "t-noreply")
                put(ContractNames.F_TEXT, "Invented reply")
            },
        )
        val error = errorOf(noReply)
        assertEquals(ContractNames.ERROR_NOT_ALLOWED, error.code)
        assertEquals(ContractNames.REASON_NO_REPLY_ACTION, error.reason)
    }

    @Test
    fun `mark_read on a thread without the action is not_allowed no_mark_read_action`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_MESSAGES_MARK_READ,
            jsonObject { put(ContractNames.F_THREAD_ID, "t-noreply") },
        )
        val error = errorOf(event)
        assertEquals(ContractNames.ERROR_NOT_ALLOWED, error.code)
        assertEquals(ContractNames.REASON_NO_MARK_READ_ACTION, error.reason)
    }

    @Test
    fun `sms with an invalid number or empty text is bad_request on that field`() {
        val (session, fake) = established()
        val badNumber = send(
            session,
            fake,
            ContractNames.OP_SMS_SEND,
            jsonObject {
                put(ContractNames.F_OP_KEY, "strict-sms-1")
                put(ContractNames.F_NUMBER, "not-a-number")
                put(ContractNames.F_TEXT, "Invented sms")
            },
        )
        assertEquals(ContractNames.F_NUMBER, errorOf(badNumber).field)

        val emptyText = send(
            session,
            fake,
            ContractNames.OP_SMS_SEND,
            jsonObject {
                put(ContractNames.F_OP_KEY, "strict-sms-2")
                put(ContractNames.F_NUMBER, "+31612345678")
                put(ContractNames.F_TEXT, "")
            },
        )
        assertEquals(ContractNames.F_TEXT, errorOf(emptyText).field)
    }

    @Test
    fun `write without a valid op_key is bad_request field op_key`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_SMS_SEND,
            jsonObject {
                put(ContractNames.F_NUMBER, "+31612345678")
                put(ContractNames.F_TEXT, "Invented sms")
            },
        )
        val error = errorOf(event)
        assertEquals(ContractNames.ERROR_BAD_REQUEST, error.code)
        assertEquals(ContractNames.F_OP_KEY, error.field)
    }

    @Test
    fun `replayed write returns the recorded body with replayed true and no second effect`() {
        val (session, fake) = established()
        val body = jsonObject {
            put(ContractNames.F_OP_KEY, "strict-sms-replay")
            put(ContractNames.F_NUMBER, "+31612345678")
            put(ContractNames.F_TEXT, "Invented sms")
        }
        val first = send(session, fake, ContractNames.OP_SMS_SEND, body) as SessionEvent.ResponseReceived
        val second = send(session, fake, ContractNames.OP_SMS_SEND, body) as SessionEvent.ResponseReceived
        assertEquals("sent", (first.body[ContractNames.F_STATUS] as JsonValue.Str).value)
        assertEquals((first.body[ContractNames.F_PARTS] as JsonValue.Num).raw,
            (second.body[ContractNames.F_PARTS] as JsonValue.Num).raw)
        assertEquals(JsonValue.Bool(true), second.body[ContractNames.F_REPLAYED])
    }

    @Test
    fun `op_key recorded for a different operation is bad_request`() {
        val (session, fake) = established()
        send(
            session,
            fake,
            ContractNames.OP_SMS_SEND,
            jsonObject {
                put(ContractNames.F_OP_KEY, "strict-shared-key")
                put(ContractNames.F_NUMBER, "+31612345678")
                put(ContractNames.F_TEXT, "Invented sms")
            },
        )
        val event = send(
            session,
            fake,
            ContractNames.OP_MESSAGES_REPLY,
            jsonObject {
                put(ContractNames.F_OP_KEY, "strict-shared-key")
                put(ContractNames.F_THREAD_ID, "t-reply")
                put(ContractNames.F_TEXT, "Invented reply")
            },
        )
        val error = errorOf(event)
        assertEquals(ContractNames.ERROR_BAD_REQUEST, error.code)
        assertEquals(ContractNames.F_OP_KEY, error.field)
    }

    @Test
    fun `started write without a result answers outcome_unknown on retry`() {
        val (session, fake) = established()
        fake.droppedOps += ContractNames.OP_SMS_SEND
        val body = jsonObject {
            put(ContractNames.F_OP_KEY, "strict-sms-started")
            put(ContractNames.F_NUMBER, "+31612345678")
            put(ContractNames.F_TEXT, "Invented sms")
        }
        val firstId = session.sendRequest(ContractNames.OP_SMS_SEND, body, NOW + 1)!!
        fake.onSecureBody(session.pollOutbound()!!)
        fake.droppedOps -= ContractNames.OP_SMS_SEND
        val retryId = session.sendRequest(ContractNames.OP_SMS_SEND, body, NOW + 2)!!
        assertTrue(retryId != firstId)
        val frames = fake.onSecureBody(session.pollOutbound()!!)
        val event = session.onSecureFrame(frames.single(), NOW + 3).single()
        assertEquals(ContractNames.ERROR_OUTCOME_UNKNOWN, errorOf(event).code)
    }

    @Test
    fun `eleventh sms send inside ten minutes is not_allowed rate_limited`() {
        val (session, fake) = established()
        repeat(10) { index ->
            val event = send(
                session,
                fake,
                ContractNames.OP_SMS_SEND,
                jsonObject {
                    put(ContractNames.F_OP_KEY, "strict-rate-$index")
                    put(ContractNames.F_NUMBER, "+31612345678")
                    put(ContractNames.F_TEXT, "Invented sms")
                },
            )
            assertTrue("send $index must succeed", event is SessionEvent.ResponseReceived)
        }
        val eleventh = send(
            session,
            fake,
            ContractNames.OP_SMS_SEND,
            jsonObject {
                put(ContractNames.F_OP_KEY, "strict-rate-11")
                put(ContractNames.F_NUMBER, "+31612345678")
                put(ContractNames.F_TEXT, "Invented sms")
            },
        )
        val error = errorOf(eleventh)
        assertEquals(ContractNames.ERROR_NOT_ALLOWED, error.code)
        assertEquals(ContractNames.REASON_RATE_LIMITED, error.reason)
        assertNotNull(error.retryAfterMs)
        assertTrue(error.retryAfterMs!! > 0L)
    }

    @Test
    fun `calendar events window over 31 days is bad_request field to_ms`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_CALENDAR_EVENTS,
            jsonObject {
                put(ContractNames.F_FROM_MS, 1_797_811_200_000L)
                put(ContractNames.F_TO_MS, 1_797_811_200_000L + 32L * DAY_MS)
                put(ContractNames.F_TZ, "Europe/Amsterdam")
                put(ContractNames.F_LIMIT, 50)
            },
        )
        val error = errorOf(event)
        assertEquals(ContractNames.ERROR_BAD_REQUEST, error.code)
        assertEquals(ContractNames.F_TO_MS, error.field)
    }

    @Test
    fun `call_control answer with nothing ringing is not_found`() {
        val (session, fake) = established()
        fake.callState = "idle"
        val event = send(session, fake, ContractNames.OP_CALL_CONTROL_ANSWER, JsonValue.Obj(emptyMap()))
        assertEquals(ContractNames.ERROR_NOT_FOUND, errorOf(event).code)
    }

    @Test
    fun `session settings with an out-of-range value lists only that key as ignored`() {
        val (session, fake) = established()
        val event = send(
            session,
            fake,
            ContractNames.OP_SESSION_SETTINGS,
            jsonObject {
                putObject(ContractNames.F_VALUES) {
                    put(ContractNames.SETTING_MESSAGES_SAVED_LINK_DAYS, 99)
                    put(ContractNames.SETTING_MESSAGES_SAVED_LINKS, true)
                }
            },
        ) as SessionEvent.ResponseReceived
        val applied = (event.body[ContractNames.F_APPLIED] as JsonValue.Arr).items.map { (it as JsonValue.Str).value }
        val ignored = (event.body[ContractNames.F_IGNORED] as JsonValue.Arr).items.map { (it as JsonValue.Str).value }
        assertEquals(listOf(ContractNames.SETTING_MESSAGES_SAVED_LINKS), applied)
        assertEquals(listOf(ContractNames.SETTING_MESSAGES_SAVED_LINK_DAYS), ignored)
    }

    // --- Envelope-order cases fabricated directly (the car session refuses to send these) ---

    /** Encrypts car-to-phone envelopes with the LP.14 vector session keys and reads replies. */
    private inner class ManualFrames(val fake: FakePhoneServer) {
        private var carSeq: Long = 0
        private var phoneSeq: Long = 0

        fun send(id: Long, op: String, body: JsonValue.Obj): List<LinkMessage> {
            val payload = StrictJson.writeBytes(LinkEnvelope.encode(LinkMessage.Request(id, op, body)))
            val plain = byteArrayOf(0x01) + payload
            val sealed = LinkCrypto.encrypt(Lp14Vectors.kCp, LinkCrypto.secureNonce(1, carSeq), plain)
            carSeq += 1
            return fake.onSecureBody(sealed).map { reply ->
                val decrypted = LinkCrypto.decrypt(Lp14Vectors.kPc, LinkCrypto.secureNonce(2, phoneSeq), reply)!!
                phoneSeq += 1
                LinkEnvelope.decode(StrictJson.parseObject(decrypted.copyOfRange(1, decrypted.size)))
            }
        }

        fun hello(id: Long = 1L): List<LinkMessage> = send(
            id,
            ContractNames.OP_SESSION_HELLO,
            jsonObject {
                put(ContractNames.F_CAR_APP, "BYDMate")
                put(ContractNames.F_CAR_VERSION, "3.0.0")
                put(ContractNames.F_PROTO_MINOR, 0)
                put(ContractNames.F_CAR_NAME, "Test Car")
            },
        )
    }

    private fun manualFake(): Pair<FakePhoneServer, ManualFrames> {
        val fake = FakePhoneServer()
        handshaken(fake)
        return fake to ManualFrames(fake)
    }

    @Test
    fun `first secure request other than session hello gets no reply`() {
        val (_, manual) = manualFake()
        val replies = manual.send(1L, ContractNames.OP_SESSION_PING, JsonValue.Obj(emptyMap()))
        assertTrue("missing hello must close without a reply, got $replies", replies.isEmpty())
    }

    @Test
    fun `second session hello gets no reply`() {
        val (_, manual) = manualFake()
        assertEquals(1, manual.hello().size)
        val replies = manual.hello(2L)
        assertTrue("second hello must close without a reply, got $replies", replies.isEmpty())
    }

    @Test
    fun `unknown operation answers unknown_op`() {
        val (_, manual) = manualFake()
        manual.hello()
        val replies = manual.send(2L, "bogus.op", JsonValue.Obj(emptyMap()))
        val error = replies.single() as LinkMessage.Error
        assertEquals(ContractNames.ERROR_UNKNOWN_OP, error.error.code)
    }

    @Test
    fun `ninth outstanding request answers busy with retry_after_ms`() {
        val (fake, manual) = manualFake()
        manual.hello()
        fake.droppedOps += ContractNames.OP_SESSION_PING
        for (id in 2L..9L) {
            val replies = manual.send(id, ContractNames.OP_SESSION_PING, JsonValue.Obj(emptyMap()))
            assertTrue("dropped ping $id must get no reply", replies.isEmpty())
        }
        val replies = manual.send(10L, ContractNames.OP_SESSION_STATUS, JsonValue.Obj(emptyMap()))
        val error = replies.single() as LinkMessage.Error
        assertEquals(ContractNames.ERROR_BUSY, error.error.code)
        assertNotNull(error.error.retryAfterMs)
        assertTrue(error.error.retryAfterMs!! > 0L)
    }

    private companion object {
        const val NOW: Long = 1_797_638_400_000L
        const val DAY_MS: Long = 86_400_000L

        /** Monday 2026-12-21 09:00 Europe/Amsterdam (08:00 UTC), first weekly occurrence. */
        const val WEEKLY_FIRST: Long = 1_797_840_000_000L

        /** Wednesday 2026-12-23 10:00 Europe/Amsterdam (09:00 UTC). */
        const val SINGLE_BEGIN: Long = 1_798_016_400_000L
        const val SINGLE_END: Long = SINGLE_BEGIN + 3_600_000L
    }
}
