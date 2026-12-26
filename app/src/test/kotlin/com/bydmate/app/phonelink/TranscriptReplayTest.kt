package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.AttendeeStatus
import com.bydmate.app.phonelink.protocol.Base64Url
import com.bydmate.app.phonelink.protocol.CalendarCodecs
import com.bydmate.app.phonelink.protocol.CalendarCreateRequest
import com.bydmate.app.phonelink.protocol.CalendarDeleteRequest
import com.bydmate.app.phonelink.protocol.CalendarEventRequest
import com.bydmate.app.phonelink.protocol.CalendarEventsRequest
import com.bydmate.app.phonelink.protocol.CalendarItemKind
import com.bydmate.app.phonelink.protocol.CalendarUpdateRequest
import com.bydmate.app.phonelink.protocol.CalendarUpdateSet
import com.bydmate.app.phonelink.protocol.CallLogEntry
import com.bydmate.app.phonelink.protocol.CallLogQueryRequest
import com.bydmate.app.phonelink.protocol.CallLogType
import com.bydmate.app.phonelink.protocol.CallStateKind
import com.bydmate.app.phonelink.protocol.CallsCodecs
import com.bydmate.app.phonelink.protocol.CallsMissedPush
import com.bydmate.app.phonelink.protocol.CallsStatePush
import com.bydmate.app.phonelink.protocol.CapabilityInfo
import com.bydmate.app.phonelink.protocol.CapabilityStatus
import com.bydmate.app.phonelink.protocol.CarHandshake
import com.bydmate.app.phonelink.protocol.CarPairing
import com.bydmate.app.phonelink.protocol.CarSession
import com.bydmate.app.phonelink.protocol.ClearableField
import com.bydmate.app.phonelink.protocol.ClosingReason
import com.bydmate.app.phonelink.protocol.ContactNumber
import com.bydmate.app.phonelink.protocol.ContactNumberType
import com.bydmate.app.phonelink.protocol.ContactsCodecs
import com.bydmate.app.phonelink.protocol.ContactsLookupRequest
import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.EventAvailability
import com.bydmate.app.phonelink.protocol.EventStatus
import com.bydmate.app.phonelink.protocol.HandshakeResult
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.LinkCalendar
import com.bydmate.app.phonelink.protocol.LinkContact
import com.bydmate.app.phonelink.protocol.LinkCrypto
import com.bydmate.app.phonelink.protocol.LinkEnvelope
import com.bydmate.app.phonelink.protocol.LinkPush
import com.bydmate.app.phonelink.protocol.LinkSettings
import com.bydmate.app.phonelink.protocol.LinkThread
import com.bydmate.app.phonelink.protocol.MessageRoute
import com.bydmate.app.phonelink.protocol.MessagesActiveRequest
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesMarkReadRequest
import com.bydmate.app.phonelink.protocol.MessagesPostedPush
import com.bydmate.app.phonelink.protocol.MessagesRemovedPush
import com.bydmate.app.phonelink.protocol.MessagesReplyRequest
import com.bydmate.app.phonelink.protocol.MessagesRoutesRequest
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.P256KeyPair
import com.bydmate.app.phonelink.protocol.PairingResult
import com.bydmate.app.phonelink.protocol.PushCodec
import com.bydmate.app.phonelink.protocol.PushOp
import com.bydmate.app.phonelink.protocol.RemovedReason
import com.bydmate.app.phonelink.protocol.RouteKind
import com.bydmate.app.phonelink.protocol.RouteMatch
import com.bydmate.app.phonelink.protocol.SelfStatus
import com.bydmate.app.phonelink.protocol.SendStatus
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionEvent
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import com.bydmate.app.phonelink.protocol.SettingsCodec
import com.bydmate.app.phonelink.protocol.SetupFlags
import com.bydmate.app.phonelink.protocol.SmsCodecs
import com.bydmate.app.phonelink.protocol.SmsSendRequest
import com.bydmate.app.phonelink.protocol.StrictJson
import com.bydmate.app.phonelink.protocol.ThreadMessage
import com.bydmate.app.phonelink.protocol.ThreadSender
import com.bydmate.app.phonelink.protocol.UpdateScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * IOP-03: replays `phonelink/phone-transcript.json` - written by the phone app's real protocol
 * engine, dispatcher and features (see the README beside it) - through the car's real pairing,
 * handshake, session, encoders and decoders.
 *
 * Every car request below is built from literal model values, encoded by the car codec, sealed by
 * [CarSession] and compared with the envelope the phone accepted. Every phone frame is the phone's
 * own ciphertext, so framing keys, nonces and sequence numbers are checked too.
 */
@Suppress("CyclomaticComplexMethod", "ThrowsCount") // one branch per recorded protocol step
class TranscriptReplayTest {

    private class Replay {
        val replies = LinkedHashMap<String, SessionEvent>()
        val pushes = ArrayList<Pair<String, LinkPush?>>()
        val requestOps = ArrayList<String>()

        fun body(name: String): JsonValue.Obj {
            val event = replies.getValue(name)
            return (event as? SessionEvent.ResponseReceived)?.body
                ?: (event as? SessionEvent.HelloAccepted)?.body
                ?: throw AssertionError("$name was not answered with a response: $event")
        }

        fun error(name: String): ContractError {
            val event = replies.getValue(name)
            return (event as? SessionEvent.ErrorReceived)?.error
                ?: throw AssertionError("$name was not answered with an error: $event")
        }

        fun push(name: String): LinkPush? = pushes.first { it.first == name }.second
    }

    private val root: JsonValue.Obj = StrictJson.parseObject(
        javaClass.classLoader!!.getResourceAsStream("phonelink/phone-transcript.json")!!.use { it.readBytes() },
    )

    private fun JsonValue.Obj.str(key: String): String = (fields.getValue(key) as JsonValue.Str).value

    private fun JsonValue.Obj.obj(key: String): JsonValue.Obj = fields.getValue(key) as JsonValue.Obj

    private fun JsonValue.Obj.list(key: String): List<JsonValue.Obj> =
        (fields.getValue(key) as JsonValue.Arr).items.map { it as JsonValue.Obj }

    private fun JsonValue.Obj.bytes(key: String): ByteArray = Base64Url.decode(str(key))!!

    /** Runs LP.4 with the recorded car randomness; returns the pairing key the car derived. */
    private fun replayPairing(): ByteArray {
        val car = CarPairing(
            carId = root.bytes("car_id"),
            carName = root.str("car_name"),
            keyPair = P256KeyPair.fromPrivateScalar(root.bytes("car_private_key")),
            carNonce = root.bytes("car_pairing_nonce"),
        )
        car.start(NOW)
        var key: ByteArray? = null
        for (entry in root.list("pairing")) {
            val body = entry.obj("body")
            if (entry.str("from") == "car") {
                val sent = car.pollOutbound() ?: throw AssertionError("car has no frame for $body")
                assertEquals("car pairing frame", body, StrictJson.parseObject(sent))
                continue
            }
            when (val result = car.onPlainFrame(StrictJson.writeBytes(body), NOW + 1)) {
                is PairingResult.CodeReady -> assertNull(car.confirmByUser())
                is PairingResult.Completed -> key = result.record.pairingKeyCopy()
                null -> Unit
                else -> throw AssertionError("pairing failed on $body: $result")
            }
        }
        return key ?: throw AssertionError("pairing did not complete")
    }

    private fun replaySession(index: Int): Replay {
        val session = root.list("sessions")[index]
        val handshake = CarHandshake(
            replayPairing(),
            root.bytes("car_id"),
            root.bytes("phone_id"),
            session.bytes("handshake_nonce"),
        )
        handshake.start(NOW)
        var ready: HandshakeResult.Ready? = null
        for (entry in session.list("handshake")) {
            val body = entry.obj("body")
            if (entry.str("from") == "car") {
                val sent = handshake.pollOutbound() ?: throw AssertionError("car has no frame for $body")
                assertEquals("car handshake frame", body, StrictJson.parseObject(sent))
                continue
            }
            val result = handshake.onPlainFrame(StrictJson.writeBytes(body), NOW + 1)
            if (result is HandshakeResult.Ready) ready = result
        }
        val keys = ready?.keys ?: throw AssertionError("handshake did not complete")
        val carToPhone = keys.carToPhoneKeyCopy()
        // The transcript was recorded with a protocol 1.0 car, so the hello carries its old minor.
        val hello = SessionHelloRequest(carVersion = "3.0.0", carName = root.str("car_name"), protoMinor = 0)
        val car = CarSession(keys, hello)
        car.start(NOW)

        val replay = Replay()
        var sendSeq = 0L
        for (step in session.list("steps")) {
            val name = step.str("name")
            val frame = Base64Url.decode(step.str("frame"))!!
            if (step.str("kind") == "request") {
                val op = step.str("op")
                replay.requestOps.add(op)
                if (op != Operation.SESSION_HELLO.wire) {
                    assertTrue("car must send $name", car.sendRequest(op, carRequest(name), NOW) != null)
                }
                val sealed = car.pollOutbound() ?: throw AssertionError("nothing sent for $name")
                val nonce = LinkCrypto.secureNonce(Limits.DIRECTION_CAR_TO_PHONE, sendSeq++)
                val plain = LinkCrypto.decrypt(carToPhone, nonce, sealed)!!
                assertEquals(
                    "car envelope for $name must equal the one the phone accepted",
                    step.obj("envelope"),
                    StrictJson.parseObject(plain.copyOfRange(1, plain.size)),
                )
                assertEquals(step.obj("envelope"), LinkEnvelope.encode(LinkEnvelope.decode(step.obj("envelope"))))
                replay.replies[name] = car.onSecureFrame(frame, NOW).single()
            } else {
                val event = car.onSecureFrame(frame, NOW).single() as SessionEvent.PushReceived
                replay.pushes.add(name to PushCodec.decode(event.op, event.body))
            }
        }
        return replay
    }

    private fun carRequest(name: String): JsonValue.Obj = when {
        name == "settings" -> SessionCodecs.encodeSettingsRequest(
            SettingsCodec.encodeRequest(LinkSettings(listOf(PKG), messagesSavedLinks = true, messagesSavedLinkDays = 7)),
        )
        name.startsWith("status") || name == "ping" || name == "session.unpair" -> SessionCodecs.encodeEmptyBody()
        name.startsWith("messages.active") -> MessagesCodecs.encodeActiveRequest(MessagesActiveRequest(15))
        name == "messages.apps" -> MessagesCodecs.encodeAppsRequest()
        name == "messages.routes" -> MessagesCodecs.encodeRoutesRequest(
            MessagesRoutesRequest("Alice Invented", listOf("+31 6 1111 1111")),
        )
        name.startsWith("messages.mark_read") -> MessagesCodecs.encodeMarkReadRequest(
            MessagesMarkReadRequest(if (name == "messages.mark_read") ALICE_THREAD else BOB_THREAD),
        )
        name.startsWith("messages.reply") -> replyRequest(name)
        name.startsWith("sms.send") -> smsRequest(name)
        name.startsWith("contacts.lookup") ->
            ContactsCodecs.encodeLookupRequest(ContactsLookupRequest(name = "Alice Invented"))
        name.startsWith("calendar.") -> calendarRequest(name)
        name == "call_log.query" -> CallsCodecs.encodeQueryRequest(
            CallLogQueryRequest(listOf(CallLogType.MISSED, CallLogType.INCOMING), 20, NOW - DAY),
        )
        name == "call_log.query permission_missing" -> CallsCodecs.encodeQueryRequest(CallLogQueryRequest())
        name.startsWith("call_control.") -> CallsCodecs.encodeControlRequest()
        else -> throw AssertionError("the transcript has a request the car test does not build: $name")
    }

    private fun replyRequest(name: String): JsonValue.Obj {
        val (number, thread) = when (name) {
            "messages.reply", "messages.reply replayed" -> 1 to ALICE_THREAD
            "messages.reply no_reply_action" -> 2 to BOB_THREAD
            "messages.reply not_found" -> 3 to "invented-missing"
            "messages.reply link_rejected" -> 4 to "srs0ZmJhP2KWNl9IKEs9gA"
            else -> throw AssertionError("unknown reply step $name")
        }
        return MessagesCodecs.encodeReplyRequest(
            MessagesReplyRequest("invented-op-reply-000$number", thread, "Invented reply"),
        )
    }

    private fun smsRequest(name: String): JsonValue.Obj {
        val number = SMS_STEPS.indexOf(name) + 1
        check(number > 0) { "unknown sms step $name" }
        val text = if (name == "sms.send outcome_unknown") "x".repeat(200) else "Invented sms"
        return SmsCodecs.encodeSendRequest(SmsSendRequest("invented-op-sms-0000$number", ALICE, text))
    }

    private fun calendarRequest(name: String): JsonValue.Obj {
        val single = NOW + 10 * HOUR
        fun rename(key: Int, id: String, scope: UpdateScope, begin: Long) = CalendarCodecs.encodeUpdateRequest(
            CalendarUpdateRequest(
                "invented-op-update-00$key", id, scope, begin, CalendarUpdateSet(title = "Invented renamed"),
            ),
        )
        fun move(key: Int, id: String, begin: Long) = CalendarCodecs.encodeUpdateRequest(
            CalendarUpdateRequest(
                "invented-op-update-00$key", id, UpdateScope.ALL, begin,
                CalendarUpdateSet(beginMs = begin + HOUR, endMs = begin + 2 * HOUR),
            ),
        )
        fun create(key: Int, calendarId: String, title: String) = CalendarCreateRequest(
            "invented-op-create-00$key", calendarId, title, NOW + 20 * HOUR, NOW + 21 * HOUR, ZONE,
        )
        return when (name) {
            "calendar.calendars" -> CalendarCodecs.encodeCalendarsRequest()
            "calendar.events" -> CalendarCodecs.encodeEventsRequest(CalendarEventsRequest(NOW, NOW + 2 * DAY, ZONE))
            "calendar.events permission_missing" ->
                CalendarCodecs.encodeEventsRequest(CalendarEventsRequest(NOW, NOW + DAY))
            "calendar.event" -> CalendarCodecs.encodeEventRequest(CalendarEventRequest("10", single, notes = true))
            "calendar.event not_found" -> CalendarCodecs.encodeEventRequest(CalendarEventRequest("999"))
            "calendar.create" -> CalendarCodecs.encodeCreateRequest(
                create(1, "1", "Invented created").copy(
                    location = "Invented Street 2", alertMin = 10, description = "Invented description",
                ),
            )
            "calendar.create repeating reminder" -> CalendarCodecs.encodeCreateRequest(
                create(2, "1", "Invented repeating reminder").copy(
                    beginMs = NOW + 22 * HOUR, endMs = NOW + 22 * HOUR, rrule = "FREQ=DAILY;COUNT=3", alertMin = 0,
                    availability = EventAvailability.FREE, kind = CalendarItemKind.REMINDER,
                ),
            )
            "calendar.create calendar_not_synced" ->
                CalendarCodecs.encodeCreateRequest(create(3, "3", "Invented unsynced"))
            "calendar.update" -> CalendarCodecs.encodeUpdateRequest(
                CalendarUpdateRequest(
                    "invented-op-update-001", "10", UpdateScope.ALL, single,
                    CalendarUpdateSet(
                        title = "Invented renamed", beginMs = single + HOUR, endMs = single + 2 * HOUR, tz = ZONE,
                    ),
                    listOf(ClearableField.LOCATION),
                ),
            )
            "calendar.update read_only_calendar" -> rename(2, "14", UpdateScope.ALL, NOW + 14 * HOUR)
            "calendar.update not_organizer" -> rename(3, "12", UpdateScope.ALL, NOW + 12 * HOUR)
            "calendar.update has_attendees" -> rename(4, "13", UpdateScope.ALL, NOW + 13 * HOUR)
            "calendar.update series_not_synced" -> rename(5, "16", UpdateScope.THIS, NOW + 15 * HOUR)
            "calendar.update series_has_exceptions" -> move(6, "17", NOW + 16 * HOUR)
            "calendar.update series_has_rdate" -> move(7, "18", NOW + 17 * HOUR)
            "calendar.update tz on a series" -> CalendarCodecs.encodeUpdateRequest(
                CalendarUpdateRequest(
                    "invented-op-update-008", "11", UpdateScope.ALL, NOW + 11 * HOUR,
                    CalendarUpdateSet(title = "Invented renamed", tz = ZONE),
                ),
            )
            "calendar.update not_found" -> rename(9, "999", UpdateScope.ALL, NOW)
            "calendar.delete one occurrence" -> CalendarCodecs.encodeDeleteRequest(
                CalendarDeleteRequest("invented-op-delete-001", "11", UpdateScope.THIS, NOW + 11 * HOUR),
            )
            "calendar.delete" -> CalendarCodecs.encodeDeleteRequest(
                CalendarDeleteRequest("invented-op-delete-002", "10", UpdateScope.ALL),
            )
            else -> throw AssertionError("unknown calendar step $name")
        }
    }

    @Test
    fun `car pairing with the recorded randomness derives the phone's pairing key`() {
        assertArrayEquals(root.bytes("pairing_key"), replayPairing())
    }

    @Test
    fun `the transcript exercises every LP9 operation and push`() {
        val main = replaySession(0)
        val unpair = replaySession(1)
        // messages.media is protocol 1.1 and newer than the recording; LinkMediaDownloadTest covers it.
        assertEquals(
            (Operation.entries - Operation.MESSAGES_MEDIA).map { it.wire }.toSet(),
            (main.requestOps + unpair.requestOps).toSet(),
        )
        val pushOps = main.pushes.mapNotNull { it.second }.map { PushCodec.opOf(it) }.toSet()
        assertEquals(PushOp.entries.map { it.wire }.toSet(), pushOps)
    }

    @Test
    fun `session responses decode into the phone's status, ping and settings`() {
        val main = replaySession(0)
        val ready = CapabilityInfo(1, CapabilityStatus.READY)
        val names = listOf("messages", "sms", "contacts", "calendar", "calls", "call_log", "call_control")
        for (step in listOf("hello", "status", "status with calendar")) {
            val status = SessionCodecs.decodeStatusResponse(main.body(step))
            assertEquals(step, "BYDMate Link", status.phoneApp)
            assertEquals(step, "1.0.0", status.phoneVersion)
            assertEquals(step, 0, status.protoMinor)
            assertEquals(step, 34, status.androidSdk)
            assertEquals(step, NOW, status.nowMs)
            assertEquals(step, ZONE, status.tz)
            assertEquals(step, "robolectric", status.device)
            assertEquals(step, names.associateWith { ready }, status.capabilities)
            assertEquals(step, SetupFlags(autoStart = true, notificationAccess = true), status.setup)
        }
        val ping = SessionCodecs.decodePingResponse(main.body("ping"))
        assertEquals(NOW to ZONE, ping.nowMs to ping.tz)
        val settings = SessionCodecs.decodeSettingsResponse(main.body("settings"))
        assertEquals(
            listOf("messages.apps", "messages.saved_links", "messages.saved_link_days"),
            settings.applied,
        )
        assertEquals(emptyList<String>(), settings.ignored)

        val limited = replaySession(1)
        val status = SessionCodecs.decodeStatusResponse(limited.body("hello with missing permissions"))
        assertEquals(listOf("sms"), status.missingPermissions("sms"))
        assertEquals(listOf("call_log"), status.missingPermissions("call_log"))
        assertEquals(CapabilityStatus.READY, status.stateOf("messages"))
        limited.body("session.unpair")
    }

    @Test
    fun `message, sms and contact responses decode into the phone's values`() {
        val main = replaySession(0)
        fun thread(
            id: String,
            name: String,
            number: String,
            ts: Long,
            text: String,
            canReply: Boolean,
            canMarkRead: Boolean,
        ) = LinkThread(
            id, PKG, PKG, false, name, listOf(ThreadMessage(ts, name, text)), canReply, canMarkRead,
            ThreadSender(name, number, number),
        )
        val erin = thread(ERIN_THREAD, "Erin Invented", "+31655555555", NOW - 56_000, "Invented new message", true, true)
        val dan = thread("srs0ZmJhP2KWNl9IKEs9gA", "Dan Invented", "+31644444444", NOW - 57_000, "Invented dead link", true, false)
        val group = LinkThread(
            "jk6BuS2_-2kHHyqs9ipoEg", PKG, PKG, true, "Invented Group",
            listOf(ThreadMessage(NOW - 58_000, "Carol Invented", "Invented group hello")), true, false,
        )
        val bob = thread(BOB_THREAD, "Bob Invented", "+31622222222", NOW - 59_000, "Invented no reply", false, false)
        val alice = thread(ALICE_THREAD, "Alice Invented", ALICE, NOW - 60_000, "Invented hello", true, true)

        val active = MessagesCodecs.decodeActiveResponse(main.body("messages.active"))
        assertEquals(listOf(erin, dan, group, bob, alice), active.threads)
        assertEquals(false, active.truncated)

        val apps = MessagesCodecs.decodeAppsResponse(main.body("messages.apps")).apps
        assertEquals(7, apps.size)
        assertEquals(listOf(PKG), apps.filter { it.allowed }.map { it.app })
        assertEquals("WhatsApp", apps.single { it.app == "com.whatsapp" }.appLabel)

        assertEquals(
            listOf(MessageRoute(ALICE_THREAD, PKG, PKG, RouteKind.ACTIVE, RouteMatch.NUMBER, 1)),
            MessagesCodecs.decodeRoutesResponse(main.body("messages.routes")).routes,
        )
        assertEquals(SendStatus.SENT, MessagesCodecs.decodeReplyResponse(main.body("messages.reply")).status)
        val replayed = main.body("messages.reply replayed")
        assertEquals(SendStatus.SENT, MessagesCodecs.decodeReplyResponse(replayed).status)
        assertEquals(JsonValue.Bool(true), replayed.fields["replayed"])
        MessagesCodecs.decodeMarkReadResponse(main.body("messages.mark_read"))

        val sms = SmsCodecs.decodeSendResponse(main.body("sms.send"))
        assertEquals(SendStatus.SENT to 1, sms.status to sms.parts)

        assertEquals(
            listOf(
                LinkContact(
                    "1", "Alice Invented",
                    listOf(ContactNumber(ALICE, ContactNumberType.MOBILE, primary = true, e164 = ALICE)),
                ),
            ),
            ContactsCodecs.decodeLookupResponse(main.body("contacts.lookup")).contacts,
        )
    }

    @Test
    fun `calendar responses decode into the phone's calendars and events`() {
        val main = replaySession(0)
        fun calendar(id: String, name: String, writable: Boolean) = LinkCalendar(
            id, name, "owner@example.test", "com.example.test", writable, visible = true, primary = true,
        )
        assertEquals(
            listOf(
                calendar("1", "BYDMateLinkTest Calendar", true),
                calendar("2", "Invented Read Only", false),
                calendar("3", "Invented Unsynced", true),
            ),
            CalendarCodecs.decodeCalendarsResponse(main.body("calendar.calendars")).calendars,
        )

        val events = CalendarCodecs.decodeEventsResponse(main.body("calendar.events"))
        assertEquals(false, events.truncated)
        assertEquals(
            listOf("10", "11", "12", "13", "14", "16", "17", "18", "15"),
            events.events.map { it.eventId },
        )
        val byId = events.events.associateBy { it.eventId }
        val single = byId.getValue("10")
        assertEquals("Invented single", single.title)
        assertEquals(NOW + 10 * HOUR to NOW + 11 * HOUR, single.beginMs to single.endMs)
        assertEquals("Invented Street 1", single.location)
        assertEquals(15, single.alertMin)
        assertEquals(true, single.hasNotes)
        assertNull(single.notes)
        assertEquals(EventStatus.CONFIRMED, single.status)
        assertEquals(SelfStatus.ORGANIZER, single.selfStatus)
        assertEquals(true, single.organizer?.self)
        assertEquals("FREQ=WEEKLY;COUNT=4", byId.getValue("11").rrule)
        assertEquals(true, byId.getValue("11").recurring)
        assertEquals(SelfStatus.NONE, byId.getValue("12").selfStatus)
        assertEquals(false, byId.getValue("12").organizer?.self)
        val team = byId.getValue("13")
        assertEquals(1, team.attendeeCount)
        assertEquals("Invented Guest", team.attendees.single().name)
        assertEquals(AttendeeStatus.ACCEPTED, team.attendees.single().status)
        val allDay = byId.getValue("15")
        assertEquals(true, allDay.allDay)
        assertEquals(NOW + DAY to NOW + 2 * DAY, allDay.beginMs to allDay.endMs)

        val detail = CalendarCodecs.decodeEventResponse(main.body("calendar.event")).event
        assertEquals(single.copy(notes = "Invented notes"), detail)

        assertEquals("100", CalendarCodecs.decodeCreateResponse(main.body("calendar.create")).eventId)
        assertEquals(
            "101",
            CalendarCodecs.decodeCreateResponse(main.body("calendar.create repeating reminder")).eventId,
        )
        assertEquals("10", CalendarCodecs.decodeUpdateResponse(main.body("calendar.update")).eventId)
        CalendarCodecs.decodeDeleteResponse(main.body("calendar.delete one occurrence"))
        CalendarCodecs.decodeDeleteResponse(main.body("calendar.delete"))
    }

    @Test
    fun `call log and call control responses decode`() {
        val main = replaySession(0)
        assertEquals(
            listOf(
                CallLogEntry(
                    "1", CallLogType.MISSED, NOW - HOUR, 0, isNew = true,
                    number = ALICE, e164 = ALICE, name = "Alice Invented",
                ),
                CallLogEntry(
                    "2", CallLogType.INCOMING, NOW - 2 * HOUR, 65, isNew = false,
                    number = "+31622222222", e164 = "+31622222222", name = "Bob Invented",
                ),
            ),
            CallsCodecs.decodeQueryResponse(main.body("call_log.query")).calls,
        )
        for (step in listOf("call_control.answer", "call_control.hangup", "call_control.decline")) {
            CallsCodecs.decodeControlResponse(main.body(step))
        }
    }

    @Test
    fun `every phone push decodes into the matching car push`() {
        val main = replaySession(0)
        val erin = LinkThread(
            ERIN_THREAD, PKG, PKG, false, "Erin Invented",
            listOf(ThreadMessage(NOW - 56_000, "Erin Invented", "Invented new message")), true, true,
            ThreadSender("Erin Invented", "+31655555555", "+31655555555"),
        )
        assertEquals(LinkPush.MessagesPosted(MessagesPostedPush(erin)), main.push("messages.posted"))
        assertEquals(
            LinkPush.MessagesRemoved(MessagesRemovedPush(ERIN_THREAD, RemovedReason.READ)),
            main.push("messages.removed"),
        )
        assertEquals(LinkPush.CalendarChanged, main.push("calendar.changed"))
        assertEquals(LinkPush.SessionChanged, main.push("session.changed"))
        assertEquals(LinkPush.SessionClosing(ClosingReason.SHUTDOWN), main.push("session.closing"))

        fun state(
            kind: CallStateKind,
            ts: Long = NOW,
            number: String? = null,
            name: String? = null,
            contactId: String? = null,
        ) = LinkPush.CallsState(CallsStatePush(kind, ts, number, number, name, contactId))
        val name = "Alice Invented"
        val later = NOW + 60_000
        assertEquals(state(CallStateKind.RINGING, name = name), main.push("calls.state ringing"))
        assertEquals(state(CallStateKind.OFFHOOK, NOW, ALICE, name, "1"), main.push("calls.state offhook"))
        assertEquals(state(CallStateKind.IDLE), main.push("calls.state idle"))
        assertEquals(
            state(CallStateKind.RINGING, later, ALICE, name, "1"),
            main.push("calls.state ringing unanswered"),
        )
        assertEquals(
            LinkPush.CallsMissed(CallsMissedPush(later, ALICE, ALICE, name, "1")),
            main.push("calls.missed"),
        )
    }

    @Test
    fun `phone error answers map to the car's failure status and detail reason`() {
        val main = replaySession(0)
        fun check(step: String, status: LinkStatus, reason: String? = null) {
            val failure = LinkErrorMapper.map(main.error(step))
            assertEquals(step, status, failure.status)
            assertEquals(step, reason, failure.detailReason)
        }
        check("messages.reply not_found", LinkStatus.NOT_FOUND)
        check("messages.reply link_rejected", LinkStatus.FAILED, "link_rejected")
        assertEquals(true, LinkErrorMapper.map(main.error("messages.reply link_rejected")).offerSms)
        check("messages.active listener_not_connected", LinkStatus.PHONE_UNAVAILABLE, "listener_not_connected")
        check("sms.send radio_error", LinkStatus.FAILED, "radio_error")
        check("sms.send outcome_unknown", LinkStatus.OUTCOME_UNKNOWN)
        check("sms.send radio_off", LinkStatus.PHONE_UNAVAILABLE, "radio_off")
        check("sms.send no_sim", LinkStatus.PHONE_UNAVAILABLE, "no_sim")
        check("sms.send rate_limited", LinkStatus.FAILED, "rate_limited")
        assertEquals(600_000L, LinkErrorMapper.map(main.error("sms.send rate_limited")).retryAfterMs)
        check("calendar.update read_only_calendar", LinkStatus.READ_ONLY_CALENDAR, "read_only_calendar")
        check("calendar.update not_organizer", LinkStatus.NOT_ORGANIZER, "not_organizer")
        check("calendar.update has_attendees", LinkStatus.HAS_ATTENDEES, "has_attendees")
        check("calendar.update series_not_synced", LinkStatus.FAILED, "series_not_synced")
        check("calendar.update series_has_exceptions", LinkStatus.FAILED, "series_has_exceptions")
        check("calendar.update series_has_rdate", LinkStatus.FAILED, "series_has_rdate")
        check("calendar.create calendar_not_synced", LinkStatus.FAILED, "calendar_not_synced")
        check("calendar.update tz on a series", LinkStatus.FAILED, "bad_request")
        assertEquals("tz", main.error("calendar.update tz on a series").field)
        check("calendar.update not_found", LinkStatus.NOT_FOUND)
        check("calendar.event not_found", LinkStatus.NOT_FOUND)
        check("call_control.answer not_found", LinkStatus.NOT_FOUND)
        for ((step, missing) in listOf(
            "sms.send permission_missing" to "sms",
            "contacts.lookup permission_missing" to "contacts",
            "calendar.events permission_missing" to "calendar",
            "call_log.query permission_missing" to "call_log",
        )) {
            val failure = LinkErrorMapper.map(main.error(step))
            assertEquals(step, LinkStatus.PERMISSION_MISSING, failure.status)
            assertEquals(step, listOf(missing), failure.missingPermissions)
        }
    }

    // MessageProposalHandler picks its "this chat can't be answered" sentence from this reason.
    @Test
    fun `not_allowed keeps the phone's reason for a missing reply or mark-read action`() {
        val main = replaySession(0)
        assertEquals(
            "no_reply_action",
            LinkErrorMapper.map(main.error("messages.reply no_reply_action")).detailReason,
        )
        assertEquals(
            "no_mark_read_action",
            LinkErrorMapper.map(main.error("messages.mark_read no_mark_read_action")).detailReason,
        )
    }

    private companion object {
        const val NOW = 1_797_638_400_000L
        const val HOUR = 3_600_000L
        const val DAY = 86_400_000L
        const val ZONE = "Europe/Amsterdam"
        const val PKG = "com.example.messaging"
        const val ALICE = "+31611111111"
        const val ALICE_THREAD = "lpFinPX0bgn8OKDHhqOIVw"
        const val BOB_THREAD = "V1Wb9A2BT6nsEnXGKpPfbw"
        const val ERIN_THREAD = "nNSUn7nppOX7jO4xeEnvpg"

        /** In `op_key` order. */
        val SMS_STEPS = listOf(
            "sms.send", "sms.send radio_error", "sms.send outcome_unknown", "sms.send radio_off",
            "sms.send no_sim", "sms.send permission_missing", "sms.send rate_limited",
        )
    }
}
