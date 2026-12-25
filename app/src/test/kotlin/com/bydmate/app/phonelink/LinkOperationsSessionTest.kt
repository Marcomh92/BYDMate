package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CalendarCodecs
import com.bydmate.app.phonelink.protocol.CalendarCreateRequest
import com.bydmate.app.phonelink.protocol.CalendarDeleteRequest
import com.bydmate.app.phonelink.protocol.CalendarEventRequest
import com.bydmate.app.phonelink.protocol.CalendarEventsRequest
import com.bydmate.app.phonelink.protocol.CalendarUpdateRequest
import com.bydmate.app.phonelink.protocol.CalendarUpdateSet
import com.bydmate.app.phonelink.protocol.CallLogQueryRequest
import com.bydmate.app.phonelink.protocol.CallLogType
import com.bydmate.app.phonelink.protocol.CallsCodecs
import com.bydmate.app.phonelink.protocol.CarHandshake
import com.bydmate.app.phonelink.protocol.CarPairing
import com.bydmate.app.phonelink.protocol.CarSession
import com.bydmate.app.phonelink.protocol.ContactsCodecs
import com.bydmate.app.phonelink.protocol.ContactsLookupRequest
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.HandshakeResult
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.MessagesActiveRequest
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesMarkReadRequest
import com.bydmate.app.phonelink.protocol.MessagesReplyRequest
import com.bydmate.app.phonelink.protocol.MessagesRoutesRequest
import com.bydmate.app.phonelink.protocol.P256KeyPair
import com.bydmate.app.phonelink.protocol.PairingRecord
import com.bydmate.app.phonelink.protocol.PairingResult
import com.bydmate.app.phonelink.protocol.SendStatus
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionEvent
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import com.bydmate.app.phonelink.protocol.SessionSettingsRequest
import com.bydmate.app.phonelink.protocol.SmsCodecs
import com.bydmate.app.phonelink.protocol.SmsSendRequest
import com.bydmate.app.phonelink.protocol.UpdateScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One test per LP.9 operation through a real [CarSession] against the strict [FakePhoneServer]
 * (W-02/TST-6): the request is built by the car's own encoder, the fake must accept it, and the
 * car's decoder reads the answer the fake computed from its synthetic seed.
 *
 * This guards the car against the fake only; compatibility with the real phone app is
 * [TranscriptReplayTest].
 */
class LinkOperationsSessionTest {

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
        val code = car.onPlainFrame(reveal, NOW + 2) as PairingResult.CodeReady
        assertEquals(Lp14Vectors.SAS_DISPLAYED, code.sasDisplayed)
        assertTrue(car.confirmByUser() == null)
        val phoneConfirm = fake.onPlainBody(car.pollOutbound()!!)!!
        return (car.onPlainFrame(phoneConfirm, NOW + 3) as PairingResult.Completed).record
    }

    private fun newHandshake(record: PairingRecord, fake: FakePhoneServer): CarSession {
        val hs = CarHandshake(record.pairingKeyCopy(), Lp14Vectors.carId, Lp14Vectors.phoneId, Lp14Vectors.a)
        hs.start(NOW + 10)
        val challenge = fake.onPlainBody(hs.pollOutbound()!!)!!
        assertTrue(hs.onPlainFrame(challenge, NOW + 11) == null)
        val ok = fake.onPlainBody(hs.pollOutbound()!!)!!
        val keys = (hs.onPlainFrame(ok, NOW + 12) as HandshakeResult.Ready).keys
        return CarSession(keys, SessionHelloRequest(carVersion = "3.0.0", carName = Lp14Vectors.CAR_NAME))
    }

    /** A session with the hello already accepted. */
    private fun established(fake: FakePhoneServer): CarSession {
        val session = newHandshake(completePairing(newCarPairing(), fake), fake)
        session.start(NOW)
        val events = session.onSecureFrame(fake.onSecureBody(session.pollOutbound()!!).single(), NOW)
        assertEquals(listOf("HelloAccepted"), events.map { it::class.simpleName })
        assertTrue(session.isEstablished)
        return session
    }

    /** Sends [request] for [op] on a fresh session and returns the body of the fake's response. */
    private fun roundTrip(op: String, request: JsonValue.Obj, callState: String? = null): JsonValue.Obj {
        val fake = FakePhoneServer()
        val session = established(fake)
        callState?.let { fake.callState = it }
        val id = session.sendRequest(op, request, NOW + 1) ?: throw AssertionError("session refused to send $op")
        val frames = fake.onSecureBody(session.pollOutbound()!!)
        assertEquals("exactly one reply for $op", 1, frames.size)
        val events = session.onSecureFrame(frames.single(), NOW + 2)
        val received = events.singleOrNull() as? SessionEvent.ResponseReceived
            ?: throw AssertionError("expected ResponseReceived for $op, got $events")
        assertEquals(id, received.id)
        assertEquals(op, received.op)
        return received.body
    }

    @Test
    fun `session hello is accepted and decodes`() {
        val fake = FakePhoneServer()
        val session = newHandshake(completePairing(newCarPairing(), fake), fake)
        session.start(NOW)
        val events = session.onSecureFrame(fake.onSecureBody(session.pollOutbound()!!).single(), NOW)
        val accepted = events.single() as SessionEvent.HelloAccepted
        assertEquals("Europe/Amsterdam", SessionCodecs.decodeStatusResponse(accepted.body).tz)
        assertTrue(session.isEstablished)
    }

    @Test
    fun `session status decodes the missing permissions`() {
        val body = roundTrip(ContractNames.OP_SESSION_STATUS, SessionCodecs.encodeEmptyBody())
        val status = SessionCodecs.decodeStatusResponse(body)
        assertEquals(listOf("call_log"), status.missingPermissions("call_log"))
        assertEquals(listOf("answer_calls"), status.missingPermissions("call_control"))
    }

    @Test
    fun `session ping decodes the phone clock`() {
        val body = roundTrip(ContractNames.OP_SESSION_PING, SessionCodecs.encodeEmptyBody())
        assertEquals(NOW + 30_000, SessionCodecs.decodePingResponse(body).nowMs)
    }

    @Test
    fun `session settings reports unknown keys as ignored`() {
        val request = SessionCodecs.encodeSettingsRequest(
            SessionSettingsRequest(
                linkedMapOf(
                    "messages.saved_links" to JsonValue.Bool(true),
                    "messages.saved_link_days" to JsonValue.Num("7"),
                    "bogus.key" to JsonValue.Num("1"),
                ),
            ),
        )
        val response = SessionCodecs.decodeSettingsResponse(roundTrip(ContractNames.OP_SESSION_SETTINGS, request))
        assertEquals(listOf("messages.saved_links", "messages.saved_link_days"), response.applied)
        assertEquals(listOf("bogus.key"), response.ignored)
    }

    @Test
    fun `session unpair is acknowledged`() {
        val body = roundTrip(ContractNames.OP_SESSION_UNPAIR, SessionCodecs.encodeEmptyBody())
        assertEquals(SessionCodecs.encodeEmptyBody(), body)
    }

    @Test
    fun `messages active lists the seeded threads`() {
        val body = roundTrip(
            ContractNames.OP_MESSAGES_ACTIVE,
            MessagesCodecs.encodeActiveRequest(MessagesActiveRequest(15)),
        )
        assertEquals(
            listOf("t-reply", "t-noreply", "t-group"),
            MessagesCodecs.decodeActiveResponse(body).threads.map { it.threadId },
        )
    }

    @Test
    fun `messages reply is sent`() {
        val request = MessagesCodecs.encodeReplyRequest(
            MessagesReplyRequest("fixture-reply-1", "t-reply", "Invented reply"),
        )
        val body = roundTrip(ContractNames.OP_MESSAGES_REPLY, request)
        assertEquals(SendStatus.SENT, MessagesCodecs.decodeReplyResponse(body).status)
    }

    @Test
    fun `messages mark_read is accepted`() {
        val request = MessagesCodecs.encodeMarkReadRequest(MessagesMarkReadRequest("t-reply"))
        roundTrip(ContractNames.OP_MESSAGES_MARK_READ, request)
    }

    @Test
    fun `messages routes finds the thread by number`() {
        val request = MessagesCodecs.encodeRoutesRequest(MessagesRoutesRequest(numbers = listOf(NUMBER)))
        val body = roundTrip(ContractNames.OP_MESSAGES_ROUTES, request)
        assertEquals(listOf("t-reply"), MessagesCodecs.decodeRoutesResponse(body).routes.map { it.threadId })
    }

    @Test
    fun `messages apps lists the seeded apps`() {
        val body = roundTrip(ContractNames.OP_MESSAGES_APPS, MessagesCodecs.encodeAppsRequest())
        assertEquals(
            listOf("com.whatsapp", "com.example.invented"),
            MessagesCodecs.decodeAppsResponse(body).apps.map { it.app },
        )
    }

    @Test
    fun `sms send is sent in one part`() {
        val request = SmsCodecs.encodeSendRequest(SmsSendRequest("fixture-sms-1", NUMBER, "Invented sms"))
        val response = SmsCodecs.decodeSendResponse(roundTrip(ContractNames.OP_SMS_SEND, request))
        assertEquals(SendStatus.SENT to 1, response.status to response.parts)
    }

    @Test
    fun `contacts lookup finds the seeded contact`() {
        val request = ContactsCodecs.encodeLookupRequest(ContactsLookupRequest(name = "Invented Person"))
        val body = roundTrip(ContractNames.OP_CONTACTS_LOOKUP, request)
        assertEquals(listOf("c-1"), ContactsCodecs.decodeLookupResponse(body).contacts.map { it.contactId })
    }

    @Test
    fun `calendar calendars lists both seeded calendars`() {
        val body = roundTrip(ContractNames.OP_CALENDAR_CALENDARS, CalendarCodecs.encodeCalendarsRequest())
        assertEquals(
            listOf("cal-1" to true, "cal-ro" to false),
            CalendarCodecs.decodeCalendarsResponse(body).calendars.map { it.calendarId to it.writable },
        )
    }

    @Test
    fun `calendar events lists the occurrences in the window`() {
        val request = CalendarCodecs.encodeEventsRequest(
            CalendarEventsRequest(1_797_811_200_000L, 1_798_156_800_000L, "Europe/Amsterdam"),
        )
        val response = CalendarCodecs.decodeEventsResponse(roundTrip(ContractNames.OP_CALENDAR_EVENTS, request))
        assertEquals(
            listOf("evt-weekly", "evt-single", "evt-notmine", "evt-team", "evt-ro", "evt-allday"),
            response.events.map { it.eventId },
        )
    }

    @Test
    fun `calendar event returns the notes when asked`() {
        val request = CalendarCodecs.encodeEventRequest(
            CalendarEventRequest("evt-single", SINGLE_BEGIN, notes = true),
        )
        val response = CalendarCodecs.decodeEventResponse(roundTrip(ContractNames.OP_CALENDAR_EVENT, request))
        assertEquals("Invented notes", response.event.notes)
    }

    @Test
    fun `calendar create returns the new event id`() {
        val request = CalendarCodecs.encodeCreateRequest(
            CalendarCreateRequest(
                "fixture-create-1", "cal-1", "Invented created", SINGLE_BEGIN, SINGLE_BEGIN + 3_600_000L,
                "Europe/Amsterdam",
            ),
        )
        val body = roundTrip(ContractNames.OP_CALENDAR_CREATE, request)
        assertEquals("evt-created-1", CalendarCodecs.decodeCreateResponse(body).eventId)
    }

    @Test
    fun `calendar update returns the event id`() {
        val request = CalendarCodecs.encodeUpdateRequest(
            CalendarUpdateRequest(
                "fixture-update-1", "evt-single", UpdateScope.ALL, SINGLE_BEGIN,
                CalendarUpdateSet(title = "Invented renamed"),
            ),
        )
        val body = roundTrip(ContractNames.OP_CALENDAR_UPDATE, request)
        assertEquals("evt-single", CalendarCodecs.decodeUpdateResponse(body).eventId)
    }

    @Test
    fun `calendar delete is accepted`() {
        val request = CalendarCodecs.encodeDeleteRequest(
            CalendarDeleteRequest("fixture-delete-1", "evt-single", UpdateScope.ALL),
        )
        roundTrip(ContractNames.OP_CALENDAR_DELETE, request)
    }

    @Test
    fun `call_log query lists the seeded calls`() {
        val request = CallsCodecs.encodeQueryRequest(
            CallLogQueryRequest(listOf(CallLogType.MISSED, CallLogType.INCOMING)),
        )
        val body = roundTrip(ContractNames.OP_CALL_LOG_QUERY, request)
        assertEquals(listOf("call-1", "call-2"), CallsCodecs.decodeQueryResponse(body).calls.map { it.callId })
    }

    @Test
    fun `call_control answer is accepted while ringing`() {
        roundTrip(ContractNames.OP_CALL_CONTROL_ANSWER, CallsCodecs.encodeControlRequest(), "ringing")
    }

    @Test
    fun `call_control decline is accepted while ringing`() {
        roundTrip(ContractNames.OP_CALL_CONTROL_DECLINE, CallsCodecs.encodeControlRequest(), "ringing")
    }

    @Test
    fun `call_control hangup is accepted while off hook`() {
        roundTrip(ContractNames.OP_CALL_CONTROL_HANGUP, CallsCodecs.encodeControlRequest(), "offhook")
    }

    private companion object {
        const val NOW: Long = 1_797_638_400_000L
        const val SINGLE_BEGIN: Long = 1_798_016_400_000L
        const val NUMBER = "+31612345678"
    }
}
