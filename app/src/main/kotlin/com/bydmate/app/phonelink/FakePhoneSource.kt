package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CalendarCalendarsResponse
import com.bydmate.app.phonelink.protocol.CalendarCodecs
import com.bydmate.app.phonelink.protocol.CalendarCreateRequest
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
import com.bydmate.app.phonelink.protocol.CapabilityInfo
import com.bydmate.app.phonelink.protocol.CapabilityStatus
import com.bydmate.app.phonelink.protocol.ClearableField
import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.ContractFieldException
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.ContactsCodecs
import com.bydmate.app.phonelink.protocol.ContactsLookupResponse
import com.bydmate.app.phonelink.protocol.EventAvailability
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.LinkCalendar
import com.bydmate.app.phonelink.protocol.LinkEvent
import com.bydmate.app.phonelink.protocol.LinkRrule
import com.bydmate.app.phonelink.protocol.LinkTime
import com.bydmate.app.phonelink.protocol.MessageApp
import com.bydmate.app.phonelink.protocol.MessageRoute
import com.bydmate.app.phonelink.protocol.MessagesActiveResponse
import com.bydmate.app.phonelink.protocol.MessagesAppsResponse
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesMediaResponse
import com.bydmate.app.phonelink.protocol.MessagesReplyResponse
import com.bydmate.app.phonelink.protocol.MessagesRoutesResponse
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.RouteKind
import com.bydmate.app.phonelink.protocol.RouteMatch
import com.bydmate.app.phonelink.protocol.SendStatus
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionPingResponse
import com.bydmate.app.phonelink.protocol.SessionSettingsResponse
import com.bydmate.app.phonelink.protocol.SessionStatus
import com.bydmate.app.phonelink.protocol.SetupFlags
import com.bydmate.app.phonelink.protocol.SmsCodecs
import com.bydmate.app.phonelink.protocol.SmsSendResponse
import com.bydmate.app.phonelink.protocol.UpdateScope
import com.bydmate.app.phonelink.protocol.failField
import com.bydmate.app.phonelink.protocol.jsonObject
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred

/**
 * Debug-build fake phone that answers link operations from in-memory data (plan section 4.3.5).
 *
 * It sits behind [LinkBackendRouter] in place of the real phone while the debug fake mode is on,
 * so capability units can be exercised on the car without a phone and golden scenarios can inject
 * messages, call states, missed calls and calendar events straight from the debug chat. In release
 * builds [LinkBackendRouter] never routes to it.
 *
 * The fake follows the contract's session and write rules:
 * - a session starts with `session.hello`, which answers a real status body; any other operation
 *   before the hello, or a second hello, is an LP.6 envelope violation that ends the session with
 *   the failure the car sees when the phone closes the connection (`connection_closed`);
 *   `session.unpair` answers and then ends the session;
 * - more than [Limits.MAX_OUTSTANDING_REQUESTS] outstanding requests answer `busy`;
 * - calendar writes enforce the LP.9 rules: the calendar must exist and be writable, the user must
 *   be the organizer and there must be no attendees other than the user (`not_allowed` with
 *   `read_only_calendar`, `not_organizer`, `has_attendees`), `instance_begin_ms` must name an
 *   occurrence (`not_found`), and the changed item must satisfy the `calendar.create` rules
 *   (`bad_request` with `detail.field`): the LP.9 `rrule` subset, no `tz` or `all_day` on a
 *   repeating event, and no series moved to another day.
 *
 * The stored event list holds single occurrences: a series is one item at its first occurrence, so
 * an `instance_begin_ms` naming a later occurrence answers `not_found`.
 */
@Suppress("TooManyFunctions", "LargeClass", "LongMethod", "CyclomaticComplexMethod")
class FakePhoneSource internal constructor(
    private val pushBus: LinkPushBus,
    private val wallClock: () -> Long = System::currentTimeMillis,
) : LinkBackend {

    private data class Written(val op: Operation, val body: JsonValue.Obj)

    private class StoredMedia(val bytes: ByteArray, val info: PhoneMedia, val mime: String)

    private val lock = Any()
    private val media = mutableMapOf<String, StoredMedia>()
    private var nextMedia = 1
    private val threads = mutableListOf<PhoneMessageThread>()
    private val calendars = mutableListOf(DEFAULT_CALENDAR, READ_ONLY_CALENDAR)
    private val events = mutableListOf<PhoneEvent>()
    private val contacts = mutableListOf<PhoneContact>()
    private val calls = mutableListOf<PhoneCallLogEntry>()
    private val written = mutableMapOf<String, Written>()
    private var nextThread = 1
    private var nextEvent = 1
    private var nextCall = 1
    private var sessionOpen = false
    private var outstandingRequests = 0
    private var heldRequests: CompletableDeferred<Unit>? = null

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
        attachment: PhoneMedia? = null,
    ): PhoneMessageThread {
        val now = wallClock()
        val thread = synchronized(lock) {
            val existing = threads.indexOfFirst { it.app == app && it.title == title && it.group == group }
            val message = PhoneMessage(tsMs = now, from = senderName ?: title, text = text, media = attachment)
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

    /**
     * Like [injectMessage], for a one-to-one message that carries media: `messages.media` then
     * serves [bytes], which may be an image or a recording according to [kind] and [mime].
     */
    @Suppress("LongParameterList")
    fun injectMediaMessage(
        title: String,
        bytes: ByteArray,
        kind: PhoneMediaKind,
        mime: String,
        text: String = "",
        durationMs: Long? = null,
        senderName: String? = null,
        senderNumber: String? = null,
    ): PhoneMessageThread {
        val info = synchronized(lock) {
            val created = PhoneMedia("fake-media-${nextMedia++}", kind, mime, durationMs)
            media[created.mediaId] = StoredMedia(bytes.copyOf(), created, mime)
            created
        }
        return injectMessage(
            title = title,
            text = text,
            senderName = senderName,
            senderNumber = senderNumber,
            attachment = info,
        )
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
     * Adds a calendar event on [calendarId] and publishes `calendar.changed`.
     *
     * [beginMs] and [endMs] are epoch milliseconds (UTC midnights for all-day events). A non-null
     * [rrule] makes the event a series; [organizerSelf] false and [attendees] other than the user
     * give an event the write rules of LP.9 refuse.
     */
    @Suppress("LongParameterList")
    fun injectCalendarEvent(
        title: String,
        beginMs: Long,
        endMs: Long,
        allDay: Boolean = false,
        location: String? = null,
        description: String? = null,
        tz: String = FAKE_TZ,
        rrule: String? = null,
        calendarId: String = DEFAULT_CALENDAR.calendarId,
        organizerSelf: Boolean = true,
        attendees: List<PhoneAttendee> = emptyList(),
    ): PhoneEvent {
        val event = synchronized(lock) {
            val created = newEvent(
                calendarId = calendarId,
                title = title,
                beginMs = beginMs,
                endMs = endMs,
                allDay = allDay,
                location = location,
                description = description,
                tz = tz,
                rrule = rrule,
                organizerSelf = organizerSelf,
                attendees = attendees,
            )
            events.add(created)
            created
        }
        pushBus.publishCalendarChanged()
        return event
    }

    /** Drops every injected thread, media, event, contact, call and write record. */
    fun clearInjected() {
        synchronized(lock) {
            threads.clear()
            media.clear()
            events.clear()
            contacts.clear()
            calls.clear()
            written.clear()
        }
    }

    /**
     * Holds every call admitted from now on inside [call] until [releaseHeldRequests] is called.
     *
     * A test uses this to fill the LP.6 limit of [Limits.MAX_OUTSTANDING_REQUESTS] outstanding
     * requests deterministically: held calls count as outstanding while they wait.
     */
    fun holdRequests() {
        synchronized(lock) {
            if (heldRequests == null) heldRequests = CompletableDeferred()
        }
    }

    /** Releases the calls held by [holdRequests] so they continue to their result. */
    fun releaseHeldRequests() {
        val gate = synchronized(lock) {
            val current = heldRequests
            heldRequests = null
            current
        }
        gate?.complete(Unit)
    }

    // --- LinkBackend ---

    override suspend fun call(capability: String?, op: Operation, body: JsonValue.Obj, write: Boolean): BackendOutcome {
        val rejection = synchronized(lock) { admit(op, write) }
        if (rejection != null) return rejection
        return try {
            awaitHeldRequest()
            dispatch(op, body)
        } catch (e: ContractFieldException) {
            badRequest(op, e)
        } finally {
            synchronized(lock) { outstandingRequests -= 1 }
        }
    }

    override fun capabilityVersion(capability: String): Int? = FAKE_CAPABILITIES[capability]?.version

    /**
     * Admits [op] into the fake session or returns the rejection to answer with, counting an
     * admitted request as outstanding until [call] returns.
     *
     * LP.6: the first request of a session is `session.hello`, a second hello is an envelope
     * violation, and requests beyond [Limits.MAX_OUTSTANDING_REQUESTS] outstanding may be answered
     * `busy`. An envelope violation ends the session, as the phone closes the connection without
     * replying.
     */
    private fun admit(op: Operation, write: Boolean): BackendOutcome? {
        if (op == Operation.SESSION_HELLO) {
            if (sessionOpen) {
                sessionOpen = false
                return connectionClosed(write)
            }
        } else if (!sessionOpen) {
            return connectionClosed(write)
        }
        if (outstandingRequests >= Limits.MAX_OUTSTANDING_REQUESTS) return busy()
        outstandingRequests += 1
        return null
    }

    /** Suspends while [holdRequests] holds incoming calls, after admission. */
    private suspend fun awaitHeldRequest() {
        val gate = synchronized(lock) { heldRequests } ?: return
        gate.await()
    }

    private fun dispatch(op: Operation, body: JsonValue.Obj): BackendOutcome = when (op) {
        Operation.SESSION_HELLO -> handleHello(body)
        Operation.SESSION_STATUS -> handleStatus(body)
        Operation.SESSION_PING -> BackendOutcome.Ok(SessionCodecs.encodePingResponse(SessionPingResponse(wallClock(), FAKE_TZ)))
        Operation.SESSION_SETTINGS -> handleSettings(body)
        Operation.SESSION_UNPAIR -> handleUnpair(body)
        Operation.MESSAGES_ACTIVE -> handleMessagesActive(body)
        Operation.MESSAGES_REPLY -> handleMessagesReply(body)
        Operation.MESSAGES_MARK_READ -> handleMessagesMarkRead(body)
        Operation.MESSAGES_ROUTES -> handleMessagesRoutes(body)
        Operation.MESSAGES_APPS -> handleMessagesApps(body)
        Operation.MESSAGES_MEDIA -> handleMessagesMedia(body)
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

    /** Answers the first `session.hello` of a session with the fake phone's status body. */
    private fun handleHello(body: JsonValue.Obj): BackendOutcome {
        SessionCodecs.decodeHelloRequest(body)
        synchronized(lock) { sessionOpen = true }
        return BackendOutcome.Ok(statusResponse())
    }

    /** Answers `session.status` with the same fields as the `session.hello` response. */
    private fun handleStatus(body: JsonValue.Obj): BackendOutcome {
        SessionCodecs.decodeEmptyBody(body)
        return BackendOutcome.Ok(statusResponse())
    }

    /** Answers `session.unpair` with `{}` and ends the session, as LP.6 closes the connection. */
    private fun handleUnpair(body: JsonValue.Obj): BackendOutcome {
        SessionCodecs.decodeEmptyBody(body)
        synchronized(lock) { sessionOpen = false }
        return BackendOutcome.Ok(SessionCodecs.encodeEmptyBody())
    }

    /** The `session.hello` / `session.status` response: every LP.7 capability ready. */
    private fun statusResponse(): JsonValue.Obj = SessionCodecs.encodeStatusResponse(
        SessionStatus(
            phoneApp = ContractNames.PHONE_APP_NAME,
            phoneVersion = FAKE_PHONE_VERSION,
            protoMinor = ContractNames.PROTO_MINOR,
            androidSdk = FAKE_ANDROID_SDK,
            nowMs = wallClock(),
            tz = FAKE_TZ,
            capabilities = FAKE_CAPABILITIES,
            setup = SetupFlags(autoStart = true, notificationAccess = true),
        ),
    )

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

    private fun handleMessagesMedia(body: JsonValue.Obj): BackendOutcome {
        val request = MessagesCodecs.decodeMediaRequest(body)
        val stored = synchronized(lock) { media[request.mediaId] } ?: return notFound()
        val total = stored.bytes.size
        if (request.offset >= total) failField(ContractNames.F_OFFSET, "offset is beyond the media")
        val from = request.offset.toInt()
        val response = MessagesMediaResponse(
            mediaId = request.mediaId,
            kind = stored.info.kind.toProtocol(),
            mime = stored.mime,
            totalBytes = total.toLong(),
            offset = request.offset,
            data = stored.bytes.copyOfRange(from, minOf(total, from + request.maxBytes)),
            durationMs = stored.info.durationMs,
        )
        return BackendOutcome.Ok(MessagesCodecs.encodeMediaResponse(response))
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
        request.instanceBeginMs?.let { instanceBeginMs ->
            val match = candidates.firstOrNull { startsOccurrence(it, instanceBeginMs) } ?: return null
            return match.copy(beginMs = instanceBeginMs, endMs = instanceBeginMs + (match.endMs - match.beginMs))
        }
        val now = wallClock()
        return candidates.filter { it.beginMs >= now }.minByOrNull { it.beginMs } ?: candidates.maxByOrNull { it.beginMs }
    }

    /**
     * Whether [beginMs] starts an occurrence of [event]. The fake does not expand repeat rules, so
     * for a repeating event it accepts every later start at the same local time of day.
     */
    private fun startsOccurrence(event: PhoneEvent, beginMs: Long): Boolean {
        if (beginMs == event.beginMs) return true
        if (!event.recurring || beginMs < event.beginMs) return false
        val zone = zoneOf(event.tz)
        val timeOfDay = java.time.Instant.ofEpochMilli(beginMs).atZone(zone).toLocalTime()
        return timeOfDay == java.time.Instant.ofEpochMilli(event.beginMs).atZone(zone).toLocalTime()
    }

    private fun handleCalendarCreate(body: JsonValue.Obj): BackendOutcome {
        val request = CalendarCodecs.decodeCreateRequest(body)
        replay(request.opKey, Operation.CALENDAR_CREATE)?.let { return it }
        return synchronized(lock) {
            val calendar = calendars.firstOrNull { it.calendarId == request.calendarId }
            when {
                calendar == null -> notFound()
                !calendar.writable -> notAllowed(ContractNames.REASON_READ_ONLY_CALENDAR)
                else -> createEvent(request)
            }
        }
    }

    private fun createEvent(request: CalendarCreateRequest): BackendOutcome {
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
        return BackendOutcome.Ok(response)
    }

    private fun handleCalendarUpdate(body: JsonValue.Obj): BackendOutcome {
        val request = CalendarCodecs.decodeUpdateRequest(body)
        replay(request.opKey, Operation.CALENDAR_UPDATE)?.let { return it }
        return synchronized(lock) {
            val index = events.indexOfFirst { it.eventId == request.eventId }
            if (index < 0) return@synchronized notFound()
            val event = events[index]
            if (!startsOccurrence(event, request.instanceBeginMs)) return@synchronized notFound()
            writeRefusal(event)?.let { return@synchronized it }
            val updated = applyUpdate(event, request)
            validateUpdateEvent(event, updated, request)
            events[index] = updated
            val response = CalendarCodecs.encodeUpdateResponse(CalendarUpdateResponse(request.eventId))
            rememberWrite(request.opKey, Operation.CALENDAR_UPDATE, response)
            BackendOutcome.Ok(response)
        }
    }

    private fun handleCalendarDelete(body: JsonValue.Obj): BackendOutcome {
        val request = CalendarCodecs.decodeDeleteRequest(body)
        replay(request.opKey, Operation.CALENDAR_DELETE)?.let { return it }
        return synchronized(lock) {
            val index = events.indexOfFirst { it.eventId == request.eventId }
            if (index < 0) return@synchronized notFound()
            val event = events[index]
            val instanceBeginMs = request.instanceBeginMs
            if (instanceBeginMs != null && !startsOccurrence(event, instanceBeginMs)) {
                return@synchronized notFound()
            }
            writeRefusal(event)?.let { return@synchronized it }
            events.removeAt(index)
            val response = CalendarCodecs.encodeDeleteResponse()
            rememberWrite(request.opKey, Operation.CALENDAR_DELETE, response)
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

    /**
     * The LP.9 write rules the phone enforces on update and delete, in the contract's order:
     * read-only calendar, not the organizer, attendees other than the user. Null when allowed.
     */
    private fun writeRefusal(event: PhoneEvent): BackendOutcome.Err? {
        val calendar = calendars.firstOrNull { it.calendarId == event.calendarId }
        if (calendar?.writable == false) return notAllowed(ContractNames.REASON_READ_ONLY_CALENDAR)
        if (!isOrganizer(event)) return notAllowed(ContractNames.REASON_NOT_ORGANIZER)
        if (event.attendeeCount > 0 || event.attendees.any { !it.self }) {
            return notAllowed(ContractNames.REASON_HAS_ATTENDEES)
        }
        return null
    }

    private fun isOrganizer(event: PhoneEvent): Boolean =
        event.selfStatus == PhoneSelfStatus.ORGANIZER && event.organizer?.self != false

    /**
     * Checks the LP.9 `calendar.update` rules on the item as it will be after the change.
     *
     * [original] is the stored item, [merged] the result of applying the request's `set` and
     * `clear`. Throws [ContractFieldException] naming the offending field, which [call] answers as
     * `bad_request` with `detail.field`.
     */
    private fun validateUpdateEvent(original: PhoneEvent, merged: PhoneEvent, request: CalendarUpdateRequest) {
        if (original.recurring) validateRepeatingChange(original, request)
        validateEventShape(merged)
        if (!original.recurring || request.scope == UpdateScope.ALL) validateRuleForStart(merged)
    }

    private fun validateRepeatingChange(original: PhoneEvent, request: CalendarUpdateRequest) {
        val set = request.set
        if (set?.tz != null) failField(ContractNames.F_TZ, "tz can be set only on an event that doesn't repeat")
        if (set?.allDay != null) failField(ContractNames.F_ALL_DAY, "all_day can be set only on an event that doesn't repeat")
        if (request.scope == UpdateScope.THIS) {
            if (set?.rrule != null) failField(ContractNames.F_RRULE, "rrule can't be set for one occurrence")
            return
        }
        val newBeginMs = set?.beginMs ?: return
        validateSeriesStart(original, newBeginMs)
    }

    private fun validateSeriesStart(original: PhoneEvent, newBeginMs: Long) {
        if (original.allDay) {
            if (newBeginMs != original.beginMs) {
                failField(ContractNames.F_BEGIN_MS, "an all-day series keeps its begin_ms; only its length can change")
            }
            return
        }
        val zone = zoneOf(original.tz)
        if (LinkTime.localDateOf(newBeginMs, zone) != LinkTime.localDateOf(original.beginMs, zone)) {
            failField(ContractNames.F_BEGIN_MS, "a series can't move to another day; delete it and create a new one")
        }
    }

    /** The `calendar.create` time rules (LP.8/LP.9) on the item as it is or will be. */
    private fun validateEventShape(event: PhoneEvent) {
        if (event.allDay) {
            if (!LinkTime.isUtcMidnight(event.beginMs)) failField(ContractNames.F_BEGIN_MS, "all-day times must be UTC midnights")
            if (!LinkTime.isUtcMidnight(event.endMs)) failField(ContractNames.F_END_MS, "all-day times must be UTC midnights")
            if (event.endMs <= event.beginMs) failField(ContractNames.F_END_MS, "all-day end_ms must be after begin_ms")
            return
        }
        if (event.endMs < event.beginMs) failField(ContractNames.F_END_MS, "end_ms must be at least begin_ms")
    }

    /** The LP.9 `rrule` subset checked against the item's start, zone and all-day state. */
    private fun validateRuleForStart(event: PhoneEvent) {
        val rule = event.rrule ?: return
        val parsed = LinkRrule.parse(rule, event.allDay)
        LinkRrule.validateForStart(parsed, event.beginMs, event.allDay, zoneOf(event.tz))
    }

    private fun zoneOf(tz: String?): ZoneId {
        val id = tz ?: FAKE_TZ
        return if (id in ZoneId.getAvailableZoneIds()) ZoneId.of(id) else ZoneId.of(FAKE_TZ)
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
        organizerSelf: Boolean = true,
        attendees: List<PhoneAttendee> = emptyList(),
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
            selfStatus = if (organizerSelf) PhoneSelfStatus.ORGANIZER else PhoneSelfStatus.INVITED,
            organizer = PhoneOrganizer(name = null, self = organizerSelf),
            attendees = attendees,
            attendeeCount = attendees.count { !it.self },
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

    /**
     * `bad_request` with `detail.field` set to the offending [ContractFieldException]'s field; the
     * hint names the field because [LinkFailure] carries no detail object.
     */
    private fun badRequest(op: Operation, error: ContractFieldException): BackendOutcome.Err {
        val detail = jsonObject { put(ContractNames.F_FIELD, error.field) }
        val mapped = LinkErrorMapper.map(ContractError(code = ContractNames.ERROR_BAD_REQUEST, detail = detail))
        return BackendOutcome.Err(
            mapped.copy(hint = "Fake phone rejected ${op.wire} (field ${error.field}): ${error.message.orEmpty()}"),
        )
    }

    /** `not_allowed` with the LP.9 `detail.reason`; [LinkErrorMapper] gives the calendar reasons their own status. */
    private fun notAllowed(reason: String): BackendOutcome.Err {
        val detail = jsonObject { put(ContractNames.F_REASON, reason) }
        return BackendOutcome.Err(
            LinkErrorMapper.map(ContractError(code = ContractNames.ERROR_NOT_ALLOWED, detail = detail)),
        )
    }

    /** `busy` (LP.6) with a retry delay, answered when more than 8 requests are outstanding. */
    private fun busy(): BackendOutcome.Err =
        BackendOutcome.Err(
            LinkErrorMapper.map(ContractError(code = ContractNames.ERROR_BUSY, retryAfterMs = BUSY_RETRY_AFTER_MS)),
        )

    /**
     * What the car sees when the phone closes the connection without replying (LP.6 envelope
     * violation): the same failure [LinkRpc] builds from a closed session.
     */
    private fun connectionClosed(write: Boolean): BackendOutcome.Err {
        val status = if (write) LinkStatus.OUTCOME_UNKNOWN else LinkStatus.PHONE_UNAVAILABLE
        return BackendOutcome.Err(LinkFailure(status = status, detailReason = REASON_CONNECTION_CLOSED))
    }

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
        private const val FAKE_PHONE_VERSION = "1.0.0"
        private const val FAKE_ANDROID_SDK = 34
        private const val BUSY_RETRY_AFTER_MS = 1_000L
        private const val REASON_CONNECTION_CLOSED = "connection_closed"
        private const val MILLIS_PER_MINUTE = 60_000L
        private const val SMS_CHARS_PER_PART = 160

        /** Every LP.7 capability at its current version, ready, because the fake answers all of them. */
        private val FAKE_CAPABILITIES: Map<String, CapabilityInfo> = listOf(
            ContractNames.CAP_MESSAGES,
            ContractNames.CAP_SMS,
            ContractNames.CAP_CONTACTS,
            ContractNames.CAP_CALENDAR,
            ContractNames.CAP_CALLS,
            ContractNames.CAP_CALL_LOG,
            ContractNames.CAP_CALL_CONTROL,
        ).associateWith { name ->
            val version = if (name == ContractNames.CAP_MESSAGES) ContractNames.MESSAGES_MEDIA_VERSION else 1
            CapabilityInfo(version = version, state = CapabilityStatus.READY)
        }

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
