package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CalendarCalendarsResponse
import com.bydmate.app.phonelink.protocol.CalendarCodecs
import com.bydmate.app.phonelink.protocol.CalendarCreateResponse
import com.bydmate.app.phonelink.protocol.CalendarEventRequest
import com.bydmate.app.phonelink.protocol.CalendarEventResponse
import com.bydmate.app.phonelink.protocol.CalendarEventsRequest
import com.bydmate.app.phonelink.protocol.CalendarEventsResponse
import com.bydmate.app.phonelink.protocol.CalendarItemKind
import com.bydmate.app.phonelink.protocol.CalendarUpdateRequest
import com.bydmate.app.phonelink.protocol.CalendarUpdateResponse
import com.bydmate.app.phonelink.protocol.CallLogEntry
import com.bydmate.app.phonelink.protocol.CallLogQueryResponse
import com.bydmate.app.phonelink.protocol.CallsCodecs
import com.bydmate.app.phonelink.protocol.ClearableField
import com.bydmate.app.phonelink.protocol.ContractFieldException
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.ContactsCodecs
import com.bydmate.app.phonelink.protocol.ContactsLookupResponse
import com.bydmate.app.phonelink.protocol.EventAvailability
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.LinkCalendar
import com.bydmate.app.phonelink.protocol.LinkEvent
import com.bydmate.app.phonelink.protocol.MessageApp
import com.bydmate.app.phonelink.protocol.MessageRoute
import com.bydmate.app.phonelink.protocol.MessagesActiveResponse
import com.bydmate.app.phonelink.protocol.MessagesAppsResponse
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesReplyResponse
import com.bydmate.app.phonelink.protocol.MessagesRoutesResponse
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.RouteKind
import com.bydmate.app.phonelink.protocol.RouteMatch
import com.bydmate.app.phonelink.protocol.SendStatus
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionPingResponse
import com.bydmate.app.phonelink.protocol.SessionSettingsResponse
import com.bydmate.app.phonelink.protocol.SmsCodecs
import com.bydmate.app.phonelink.protocol.SmsSendResponse

/**
 * Debug-build fake phone that answers link operations from in-memory data (plan section 4.3.5).
 *
 * It sits behind [LinkBackendRouter] in place of the real phone while the debug fake mode is on,
 * so capability units can be exercised on the car without a phone and golden scenarios can inject
 * messages, call states, missed calls and calendar events straight from the debug chat. In release
 * builds [LinkBackendRouter] never routes to it.
 */
@Suppress("TooManyFunctions", "LargeClass", "LongMethod", "CyclomaticComplexMethod")
class FakePhoneSource internal constructor(
    private val pushBus: LinkPushBus,
    private val wallClock: () -> Long = System::currentTimeMillis,
) : LinkBackend {

    private data class Written(val op: Operation, val body: JsonValue.Obj)

    private val lock = Any()
    private val threads = mutableListOf<PhoneMessageThread>()
    private val calendars = mutableListOf(DEFAULT_CALENDAR, READ_ONLY_CALENDAR)
    private val events = mutableListOf<PhoneEvent>()
    private val contacts = mutableListOf<PhoneContact>()
    private val calls = mutableListOf<PhoneCallLogEntry>()
    private val written = mutableMapOf<String, Written>()
    private var nextThread = 1
    private var nextEvent = 1
    private var nextCall = 1

    // --- debug injection ---

    /**
     * Adds a thread with one new message and publishes it as a `messages.posted` push.
     *
     * A thread with the same [title] and [app] (one-to-one) reuses its id, so repeated injections
     * build one conversation.
     */
    @Suppress("LongParameterList")
    fun injectMessage(
        title: String,
        text: String,
        app: String = DEFAULT_APP,
        appLabel: String = DEFAULT_APP_LABEL,
        senderName: String? = null,
        senderNumber: String? = null,
        group: Boolean = false,
    ): PhoneMessageThread {
        val now = wallClock()
        val thread = synchronized(lock) {
            val existing = threads.indexOfFirst { it.app == app && it.title == title && it.group == group }
            val message = PhoneMessage(tsMs = now, from = senderName ?: title, text = text)
            val sender = if (!group && (senderName != null || senderNumber != null)) {
                PhoneMessageSender(name = senderName, number = senderNumber, e164 = senderNumber)
            } else {
                null
            }
            val updated = if (existing >= 0) {
                val old = threads[existing]
                old.copy(messages = old.messages + message, sender = sender ?: old.sender)
            } else {
                PhoneMessageThread(
                    threadId = "fake-thread-${nextThread++}",
                    app = app,
                    appLabel = appLabel,
                    group = group,
                    title = title,
                    messages = listOf(message),
                    canReply = !group,
                    canMarkRead = true,
                    sender = sender,
                )
            }
            if (existing >= 0) threads[existing] = updated else threads.add(updated)
            updated
        }
        pushBus.publishMessagesPosted(thread)
        return thread
    }

    /** Publishes a `calls.state` push with [state] and the given caller details. */
    fun injectCallState(state: PhoneCallState, number: String? = null, name: String? = null): Boolean {
        val event = PhoneCallStateEvent(state = state, tsMs = wallClock(), number = number, e164 = number, name = name)
        pushBus.publishCallState(event)
        return true
    }

    /** Publishes a `calls.missed` push and adds a missed call-log entry. */
    fun injectMissedCall(number: String? = null, name: String? = null): Boolean {
        val now = wallClock()
        synchronized(lock) {
            calls.add(
                PhoneCallLogEntry(
                    callId = "fake-call-${nextCall++}",
                    type = PhoneCallType.MISSED,
                    tsMs = now,
                    durationS = 0,
                    isNew = true,
                    number = number,
                    e164 = number,
                    name = name,
                ),
            )
        }
        pushBus.publishCallMissed(PhoneMissedCall(tsMs = now, number = number, e164 = number, name = name))
        return true
    }

    /**
     * Adds a calendar event on the writable fake calendar and publishes `calendar.changed`.
     *
     * [beginMs] and [endMs] are epoch milliseconds (UTC midnights for all-day events).
     */
    @Suppress("LongParameterList")
    fun injectCalendarEvent(
        title: String,
        beginMs: Long,
        endMs: Long,
        allDay: Boolean = false,
        location: String? = null,
        description: String? = null,
    ): PhoneEvent {
        val event = synchronized(lock) {
            val created = newEvent(
                calendarId = DEFAULT_CALENDAR.calendarId,
                title = title,
                beginMs = beginMs,
                endMs = endMs,
                allDay = allDay,
                location = location,
                description = description,
            )
            events.add(created)
            created
        }
        pushBus.publishCalendarChanged()
        return event
    }

    /** Drops every injected thread, event, contact, call, write record and the change log. */
    fun clearInjected() {
        synchronized(lock) {
            threads.clear()
            events.clear()
            contacts.clear()
            calls.clear()
            written.clear()
        }
    }

    // --- LinkBackend ---

    override suspend fun call(capability: String?, op: Operation, body: JsonValue.Obj, write: Boolean): BackendOutcome {
        return try {
            dispatch(op, body)
        } catch (e: ContractFieldException) {
            BackendOutcome.Err(
                LinkFailure(
                    status = LinkStatus.FAILED,
                    hint = "Fake phone rejected a malformed ${op.wire} request (field ${e.field}).",
                    detailReason = "bad_request",
                ),
            )
        }
    }

    private fun dispatch(op: Operation, body: JsonValue.Obj): BackendOutcome = when (op) {
        Operation.SESSION_SETTINGS -> handleSettings(body)
        Operation.SESSION_PING -> BackendOutcome.Ok(SessionCodecs.encodePingResponse(SessionPingResponse(wallClock(), FAKE_TZ)))
        Operation.SESSION_UNPAIR, Operation.SESSION_STATUS, Operation.SESSION_HELLO -> BackendOutcome.Ok(SessionCodecs.encodeEmptyBody())
        Operation.MESSAGES_ACTIVE -> handleMessagesActive(body)
        Operation.MESSAGES_REPLY -> handleMessagesReply(body)
        Operation.MESSAGES_MARK_READ -> handleMessagesMarkRead(body)
        Operation.MESSAGES_ROUTES -> handleMessagesRoutes(body)
        Operation.MESSAGES_APPS -> handleMessagesApps(body)
        Operation.SMS_SEND -> handleSmsSend(body)
        Operation.CONTACTS_LOOKUP -> handleContactsLookup(body)
        Operation.CALENDAR_CALENDARS -> BackendOutcome.Ok(
            CalendarCodecs.encodeCalendarsResponse(CalendarCalendarsResponse(curCalendars(), false)),
        )
        Operation.CALENDAR_EVENTS -> handleCalendarEvents(body)
        Operation.CALENDAR_EVENT -> handleCalendarEvent(body)
        Operation.CALENDAR_CREATE -> handleCalendarCreate(body)
        Operation.CALENDAR_UPDATE -> handleCalendarUpdate(body)
        Operation.CALENDAR_DELETE -> handleCalendarDelete(body)
        Operation.CALL_LOG_QUERY -> handleCallLogQuery(body)
        Operation.CALL_CONTROL_ANSWER, Operation.CALL_CONTROL_DECLINE, Operation.CALL_CONTROL_HANGUP ->
            BackendOutcome.Ok(CallsCodecs.encodeControlResponse())
    }

    private fun handleSettings(body: JsonValue.Obj): BackendOutcome {
        val request = SessionCodecs.decodeSettingsRequest(body)
        return BackendOutcome.Ok(
            SessionCodecs.encodeSettingsResponse(SessionSettingsResponse(applied = request.values.keys.toList(), ignored = emptyList())),
        )
    }

    private fun handleMessagesActive(body: JsonValue.Obj): BackendOutcome {
        val request = MessagesCodecs.decodeActiveRequest(body)
        val cutoff = wallClock() - request.maxAgeMin * MILLIS_PER_MINUTE
        val active = synchronized(lock) {
            threads.filter { thread -> thread.messages.any { it.tsMs >= cutoff } }
        }
        return BackendOutcome.Ok(
            MessagesCodecs.encodeActiveResponse(MessagesActiveResponse(active.map { it.toProtocol() }, false)),
        )
    }

    private fun handleMessagesReply(body: JsonValue.Obj): BackendOutcome {
        val request = MessagesCodecs.decodeReplyRequest(body)
        replay(request.opKey, Operation.MESSAGES_REPLY)?.let { return it }
        val outcome = synchronized(lock) {
            val thread = threads.firstOrNull { it.threadId == request.threadId }
            when {
                thread == null -> notFound()
                !thread.canReply -> failed("no_reply_action")
                else -> {
                    val response = MessagesCodecs.encodeReplyResponse(MessagesReplyResponse(SendStatus.SENT))
                    rememberWrite(request.opKey, Operation.MESSAGES_REPLY, response)
                    BackendOutcome.Ok(response)
                }
            }
        }
        if (outcome is BackendOutcome.Ok) {
            pushBus.publishMessagesRemoved(PhoneMessagesRemoved(request.threadId, PhoneRemovedReason.REPLIED))
            synchronized(lock) { threads.removeAll { it.threadId == request.threadId } }
        }
        return outcome
    }

    private fun handleMessagesMarkRead(body: JsonValue.Obj): BackendOutcome {
        val request = MessagesCodecs.decodeMarkReadRequest(body)
        val removed = synchronized(lock) { threads.removeAll { it.threadId == request.threadId } }
        if (removed) pushBus.publishMessagesRemoved(PhoneMessagesRemoved(request.threadId, PhoneRemovedReason.READ))
        return BackendOutcome.Ok(MessagesCodecs.encodeMarkReadResponse())
    }

    private fun handleMessagesRoutes(body: JsonValue.Obj): BackendOutcome {
        val request = MessagesCodecs.decodeRoutesRequest(body)
        val now = wallClock()
        val routes = synchronized(lock) {
            threads.filter { !it.group && it.canReply }
                .mapNotNull { thread -> routeFor(thread, request.name, request.numbers, now) }
                .sortedBy { it.ageMin }
        }
        return BackendOutcome.Ok(MessagesCodecs.encodeRoutesResponse(MessagesRoutesResponse(routes, false)))
    }

    private fun routeFor(thread: PhoneMessageThread, name: String?, numbers: List<String>?, now: Long): MessageRoute? {
        val match = when {
            numbers != null && numbers.any { wanted -> threadNumbers(thread).any { numbersMatch(wanted, it) } } -> RouteMatch.NUMBER
            name != null && threadNameMatches(thread, name) -> RouteMatch.NAME
            else -> return null
        }
        val newest = thread.messages.maxOfOrNull { it.tsMs } ?: now
        val ageMin = ((now - newest) / MILLIS_PER_MINUTE).toInt().coerceAtLeast(0)
        return MessageRoute(thread.threadId, thread.app, thread.appLabel, RouteKind.ACTIVE, match, ageMin)
    }

    private fun threadNumbers(thread: PhoneMessageThread): List<String> =
        listOfNotNull(thread.sender?.number, thread.sender?.e164)

    private fun numbersMatch(a: String, b: String): Boolean {
        val digitsA = a.filter { it.isDigit() }
        val digitsB = b.filter { it.isDigit() }
        if (digitsA.isEmpty() || digitsB.isEmpty()) return false
        return digitsA == digitsB || (digitsA.length >= 9 && digitsB.length >= 9 && digitsA.takeLast(9) == digitsB.takeLast(9))
    }

    private fun threadNameMatches(thread: PhoneMessageThread, name: String): Boolean {
        val wanted = name.trim().lowercase()
        val candidates = listOfNotNull(thread.title, thread.sender?.name).map { it.trim().lowercase() }
        return candidates.any { it == wanted }
    }

    private fun handleMessagesApps(body: JsonValue.Obj): BackendOutcome {
        MessagesCodecs.decodeAppsRequest(body)
        val apps = ContractNames.DEFAULT_MESSAGE_APPS.map { pkg ->
            MessageApp(pkg, appLabelOf(pkg), installed = true, allowed = true)
        }
        return BackendOutcome.Ok(MessagesCodecs.encodeAppsResponse(MessagesAppsResponse(apps, false)))
    }

    private fun handleSmsSend(body: JsonValue.Obj): BackendOutcome {
        val request = SmsCodecs.decodeSendRequest(body)
        replay(request.opKey, Operation.SMS_SEND)?.let { return it }
        val parts = (request.text.length / SMS_CHARS_PER_PART) + 1
        val response = SmsCodecs.encodeSendResponse(SmsSendResponse(SendStatus.SENT, parts))
        synchronized(lock) { rememberWrite(request.opKey, Operation.SMS_SEND, response) }
        return BackendOutcome.Ok(response)
    }

    private fun handleContactsLookup(body: JsonValue.Obj): BackendOutcome {
        val request = ContactsCodecs.decodeLookupRequest(body)
        val found = synchronized(lock) {
            contacts.filter { contact ->
                if (request.name != null) {
                    contact.name.contains(request.name.trim(), ignoreCase = true)
                } else {
                    val wanted = request.number.orEmpty()
                    contact.numbers.any { numbersMatch(wanted, it.number) || (it.e164 != null && numbersMatch(wanted, it.e164)) }
                }
            }.take(request.limit)
        }
        return BackendOutcome.Ok(ContactsCodecs.encodeLookupResponse(ContactsLookupResponse(found.map { it.toProtocol() }, false)))
    }

    private fun handleCalendarEvents(body: JsonValue.Obj): BackendOutcome {
        val request = CalendarCodecs.decodeEventsRequest(body)
        val matched = synchronized(lock) {
            events.filter { event -> eventMatches(event, request) }
                .sortedWith(compareBy<PhoneEvent>({ it.beginMs }, { it.title }))
        }
        val page = matched.take(request.limit)
        return BackendOutcome.Ok(
            CalendarCodecs.encodeEventsResponse(CalendarEventsResponse(page.map { it.toProtocol() }, matched.size > request.limit)),
        )
    }

    private fun eventMatches(event: PhoneEvent, request: CalendarEventsRequest): Boolean {
        if (request.calendarIds != null && event.calendarId !in request.calendarIds) return false
        if (request.kind != null && event.kind.toProtocol() != request.kind) return false
        if (request.query != null && !event.title.contains(request.query, ignoreCase = true) &&
            !event.location.orEmpty().contains(request.query, ignoreCase = true)
        ) {
            return false
        }
        return event.beginMs < request.toMs && (event.endMs > request.fromMs || (event.endMs == event.beginMs && event.beginMs >= request.fromMs))
    }

    private fun handleCalendarEvent(body: JsonValue.Obj): BackendOutcome {
        val request = CalendarCodecs.decodeEventRequest(body)
        val event = synchronized(lock) { findEvent(request) }
        return if (event == null) notFound() else BackendOutcome.Ok(CalendarCodecs.encodeEventResponse(CalendarEventResponse(event.toProtocol())))
    }

    private fun findEvent(request: CalendarEventRequest): PhoneEvent? {
        val candidates = events.filter { it.eventId == request.eventId }
        if (request.instanceBeginMs != null) return candidates.firstOrNull { it.beginMs == request.instanceBeginMs }
        val now = wallClock()
        return candidates.filter { it.beginMs >= now }.minByOrNull { it.beginMs } ?: candidates.maxByOrNull { it.beginMs }
    }

    private fun handleCalendarCreate(body: JsonValue.Obj): BackendOutcome {
        val request = CalendarCodecs.decodeCreateRequest(body)
        replay(request.opKey, Operation.CALENDAR_CREATE)?.let { return it }
        return synchronized(lock) {
            val event = newEvent(
                calendarId = request.calendarId,
                title = request.title,
                beginMs = request.beginMs,
                endMs = request.endMs,
                allDay = request.allDay,
                location = request.location,
                description = request.description,
                tz = request.tz,
                rrule = request.rrule,
                alertMin = request.alertMin,
                availability = request.availability,
                kind = request.kind,
            )
            events.add(event)
            val response = CalendarCodecs.encodeCreateResponse(CalendarCreateResponse(event.eventId))
            rememberWrite(request.opKey, Operation.CALENDAR_CREATE, response)
            BackendOutcome.Ok(response)
        }
    }

    private fun handleCalendarUpdate(body: JsonValue.Obj): BackendOutcome {
        val request = CalendarCodecs.decodeUpdateRequest(body)
        replay(request.opKey, Operation.CALENDAR_UPDATE)?.let { return it }
        return synchronized(lock) {
            val index = events.indexOfFirst { it.eventId == request.eventId }
            if (index < 0) return@synchronized notFound()
            events[index] = applyUpdate(events[index], request)
            val response = CalendarCodecs.encodeUpdateResponse(CalendarUpdateResponse(request.eventId))
            rememberWrite(request.opKey, Operation.CALENDAR_UPDATE, response)
            BackendOutcome.Ok(response)
        }
    }

    private fun applyUpdate(event: PhoneEvent, request: CalendarUpdateRequest): PhoneEvent {
        val set = request.set
        var updated = event.copy(
            title = set?.title ?: event.title,
            beginMs = set?.beginMs ?: event.beginMs,
            endMs = set?.endMs ?: event.endMs,
            allDay = set?.allDay ?: event.allDay,
            tz = set?.tz ?: event.tz,
            location = set?.location ?: event.location,
            alertMin = set?.alertMin ?: event.alertMin,
            availability = set?.availability?.toPhone() ?: event.availability,
            notes = set?.description ?: event.notes,
            rrule = set?.rrule ?: event.rrule,
        )
        val clear = request.clear.orEmpty()
        if (ClearableField.LOCATION in clear) updated = updated.copy(location = null)
        if (ClearableField.ALERT_MIN in clear) updated = updated.copy(alertMin = null)
        if (ClearableField.DESCRIPTION in clear) updated = updated.copy(notes = null)
        return updated.copy(hasNotes = updated.notes != null)
    }

    private fun handleCalendarDelete(body: JsonValue.Obj): BackendOutcome {
        val request = CalendarCodecs.decodeDeleteRequest(body)
        replay(request.opKey, Operation.CALENDAR_DELETE)?.let { return it }
        return synchronized(lock) {
            val index = events.indexOfFirst { it.eventId == request.eventId }
            if (index < 0) return@synchronized notFound()
            events.removeAt(index)
            val response = CalendarCodecs.encodeDeleteResponse()
            rememberWrite(request.opKey, Operation.CALENDAR_DELETE, response)
            BackendOutcome.Ok(response)
        }
    }

    private fun handleCallLogQuery(body: JsonValue.Obj): BackendOutcome {
        val request = CallsCodecs.decodeQueryRequest(body)
        val wanted = request.types.map { it.toPhone() }
        val matched = synchronized(lock) {
            calls.filter { entry ->
                entry.type in wanted && (request.sinceMs == null || entry.tsMs >= request.sinceMs)
            }.sortedByDescending { it.tsMs }
        }
        val page = matched.take(request.limit)
        val protocolCalls = page.map { entry ->
            CallLogEntry(
                callId = entry.callId,
                type = entry.type.toProtocol(),
                tsMs = entry.tsMs,
                durationS = entry.durationS,
                isNew = entry.isNew,
                number = entry.number,
                e164 = entry.e164,
                name = entry.name,
                contactId = entry.contactId,
            )
        }
        return BackendOutcome.Ok(CallsCodecs.encodeQueryResponse(CallLogQueryResponse(protocolCalls, matched.size > request.limit)))
    }

    // --- helpers ---

    private fun replay(opKey: String, op: Operation): BackendOutcome? {
        val record = synchronized(lock) { written[opKey] } ?: return null
        if (record.op != op) return failed("bad_request")
        return BackendOutcome.Ok(record.body, replayed = true)
    }

    private fun rememberWrite(opKey: String, op: Operation, body: JsonValue.Obj) {
        written[opKey] = Written(op, body)
    }

    private fun curCalendars(): List<LinkCalendar> = synchronized(lock) { calendars.map { it.toProtocol() } }

    @Suppress("LongParameterList")
    private fun newEvent(
        calendarId: String,
        title: String,
        beginMs: Long,
        endMs: Long,
        allDay: Boolean,
        location: String?,
        description: String?,
        tz: String = FAKE_TZ,
        rrule: String? = null,
        alertMin: Int? = null,
        availability: EventAvailability = EventAvailability.BUSY,
        kind: CalendarItemKind = CalendarItemKind.EVENT,
    ): PhoneEvent {
        val id = "fake-event-${nextEvent++}"
        return PhoneEvent(
            eventId = id,
            calendarId = calendarId,
            title = title,
            beginMs = beginMs,
            endMs = endMs,
            allDay = allDay,
            tz = tz,
            location = location,
            online = false,
            status = PhoneEventStatus.CONFIRMED,
            selfStatus = PhoneSelfStatus.ORGANIZER,
            organizer = PhoneOrganizer(name = null, self = true),
            attendees = emptyList(),
            attendeeCount = 0,
            recurring = rrule != null,
            rrule = rrule,
            availability = availability.toPhone(),
            alertMin = alertMin,
            kind = kind.toPhone(),
            hasNotes = description != null,
            notes = description,
        )
    }

    private fun notFound(): BackendOutcome.Err = BackendOutcome.Err(LinkFailure(LinkStatus.NOT_FOUND))

    private fun failed(reason: String): BackendOutcome.Err =
        BackendOutcome.Err(LinkFailure(LinkStatus.FAILED, detailReason = reason))

    private fun appLabelOf(pkg: String): String = when (pkg) {
        "com.whatsapp" -> "WhatsApp"
        "com.whatsapp.w4b" -> "WhatsApp Business"
        "com.google.android.apps.messaging" -> "Google Messages"
        "com.samsung.android.messaging" -> "Samsung Messages"
        "org.thoughtcrime.securesms" -> "Signal"
        "org.telegram.messenger" -> "Telegram"
        else -> pkg
    }

    companion object {
        /** Default fake messaging app package. */
        const val DEFAULT_APP = "com.whatsapp"

        /** Display label of [DEFAULT_APP]. */
        const val DEFAULT_APP_LABEL = "WhatsApp"

        private const val FAKE_TZ = "UTC"
        private const val MILLIS_PER_MINUTE = 60_000L
        private const val SMS_CHARS_PER_PART = 160

        /** The writable primary fake calendar; the first default for the write-calendar choice. */
        val DEFAULT_CALENDAR = PhoneCalendar(
            calendarId = "fake-calendar-1",
            name = "Fake calendar",
            accountName = "fake@example.invalid",
            accountType = "com.google",
            writable = true,
            visible = true,
            primary = true,
            color = "#3B82F6",
        )

        /** A read-only fake calendar, so the write-calendar choice has a non-writable entry too. */
        val READ_ONLY_CALENDAR = PhoneCalendar(
            calendarId = "fake-calendar-2",
            name = "Holidays",
            accountName = "fake@example.invalid",
            accountType = "com.google",
            writable = false,
            visible = true,
            primary = false,
            color = "#10B981",
        )
    }
}
