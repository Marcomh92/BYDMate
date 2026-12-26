@file:Suppress("TooManyFunctions") // one small conversion per protocol/domain model pair

package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.AttendeeStatus
import com.bydmate.app.phonelink.protocol.CalendarItemKind
import com.bydmate.app.phonelink.protocol.CallLogEntry
import com.bydmate.app.phonelink.protocol.CallLogType
import com.bydmate.app.phonelink.protocol.CallStateKind
import com.bydmate.app.phonelink.protocol.CallsMissedPush
import com.bydmate.app.phonelink.protocol.CallsStatePush
import com.bydmate.app.phonelink.protocol.ContactNumber
import com.bydmate.app.phonelink.protocol.ContactNumberType
import com.bydmate.app.phonelink.protocol.EventAttendee
import com.bydmate.app.phonelink.protocol.EventAvailability
import com.bydmate.app.phonelink.protocol.EventOrganizer
import com.bydmate.app.phonelink.protocol.EventStatus
import com.bydmate.app.phonelink.protocol.LinkCalendar
import com.bydmate.app.phonelink.protocol.LinkContact
import com.bydmate.app.phonelink.protocol.LinkEvent
import com.bydmate.app.phonelink.protocol.LinkThread
import com.bydmate.app.phonelink.protocol.MediaKind
import com.bydmate.app.phonelink.protocol.MessageMedia
import com.bydmate.app.phonelink.protocol.RemovedReason
import com.bydmate.app.phonelink.protocol.RouteKind
import com.bydmate.app.phonelink.protocol.RouteMatch
import com.bydmate.app.phonelink.protocol.SelfStatus
import com.bydmate.app.phonelink.protocol.SendStatus
import com.bydmate.app.phonelink.protocol.ThreadMessage
import com.bydmate.app.phonelink.protocol.ThreadSender

/** Internal conversions between the protocol wire models and the phonelink domain models. */

internal fun LinkThread.toPhone(): PhoneMessageThread = PhoneMessageThread(
    threadId = threadId,
    app = app,
    appLabel = appLabel,
    group = group,
    title = title,
    messages = messages.map { PhoneMessage(it.tsMs, it.from, it.text, it.truncated == true, it.media?.toPhone()) },
    canReply = canReply,
    canMarkRead = canMarkRead,
    sender = sender?.let { PhoneMessageSender(it.name, it.number, it.e164) },
)

internal fun PhoneMessageThread.toProtocol(): LinkThread = LinkThread(
    threadId = threadId,
    app = app,
    appLabel = appLabel,
    group = group,
    title = title,
    messages = messages.map {
        ThreadMessage(it.tsMs, it.from, it.text, if (it.truncated) true else null, it.media?.toProtocol())
    },
    canReply = canReply,
    canMarkRead = canMarkRead,
    sender = sender?.let { ThreadSender(it.name, it.number, it.e164) },
)

internal fun MessageMedia.toPhone(): PhoneMedia = PhoneMedia(mediaId, kind.toPhone(), mime, durationMs)

internal fun PhoneMedia.toProtocol(): MessageMedia = MessageMedia(mediaId, kind.toProtocol(), mime, durationMs)

internal fun MediaKind.toPhone(): PhoneMediaKind = when (this) {
    MediaKind.IMAGE -> PhoneMediaKind.IMAGE
    MediaKind.AUDIO -> PhoneMediaKind.AUDIO
    MediaKind.OTHER -> PhoneMediaKind.OTHER
}

internal fun PhoneMediaKind.toProtocol(): MediaKind = when (this) {
    PhoneMediaKind.IMAGE -> MediaKind.IMAGE
    PhoneMediaKind.AUDIO -> MediaKind.AUDIO
    PhoneMediaKind.OTHER -> MediaKind.OTHER
}

internal fun RemovedReason.toPhone(): PhoneRemovedReason = when (this) {
    RemovedReason.READ -> PhoneRemovedReason.READ
    RemovedReason.DISMISSED -> PhoneRemovedReason.DISMISSED
    RemovedReason.REPLIED -> PhoneRemovedReason.REPLIED
    RemovedReason.OTHER -> PhoneRemovedReason.OTHER
}

internal fun PhoneRemovedReason.toProtocol(): RemovedReason = when (this) {
    PhoneRemovedReason.READ -> RemovedReason.READ
    PhoneRemovedReason.DISMISSED -> RemovedReason.DISMISSED
    PhoneRemovedReason.REPLIED -> RemovedReason.REPLIED
    PhoneRemovedReason.OTHER -> RemovedReason.OTHER
}

internal fun SendStatus.toPhone(): PhoneSendStatus = when (this) {
    SendStatus.SENT -> PhoneSendStatus.SENT
    SendStatus.SUBMITTED -> PhoneSendStatus.SUBMITTED
    SendStatus.OTHER -> PhoneSendStatus.OTHER
}

internal fun RouteKind.toPhone(): PhoneRouteKind = when (this) {
    RouteKind.ACTIVE -> PhoneRouteKind.ACTIVE
    RouteKind.SAVED -> PhoneRouteKind.SAVED
    RouteKind.OTHER -> PhoneRouteKind.OTHER
}

internal fun RouteMatch.toPhone(): PhoneRouteMatch = when (this) {
    RouteMatch.NUMBER -> PhoneRouteMatch.NUMBER
    RouteMatch.NAME -> PhoneRouteMatch.NAME
    RouteMatch.OTHER -> PhoneRouteMatch.OTHER
}

internal fun ContactNumberType.toPhone(): PhoneNumberKind = when (this) {
    ContactNumberType.MOBILE -> PhoneNumberKind.MOBILE
    ContactNumberType.HOME -> PhoneNumberKind.HOME
    ContactNumberType.WORK -> PhoneNumberKind.WORK
    ContactNumberType.OTHER -> PhoneNumberKind.OTHER
}

internal fun PhoneNumberKind.toProtocol(): ContactNumberType = when (this) {
    PhoneNumberKind.MOBILE -> ContactNumberType.MOBILE
    PhoneNumberKind.HOME -> ContactNumberType.HOME
    PhoneNumberKind.WORK -> ContactNumberType.WORK
    PhoneNumberKind.OTHER -> ContactNumberType.OTHER
}

internal fun ContactNumber.toPhone(): PhoneContactNumber = PhoneContactNumber(number, type.toPhone(), primary, e164)

internal fun PhoneContactNumber.toProtocol(): ContactNumber = ContactNumber(number, kind.toProtocol(), primary, e164)

internal fun LinkContact.toPhone(): PhoneContact = PhoneContact(contactId, name, numbers.map { it.toPhone() })

internal fun PhoneContact.toProtocol(): LinkContact = LinkContact(contactId, name, numbers.map { it.toProtocol() })

internal fun LinkCalendar.toPhone(): PhoneCalendar = PhoneCalendar(
    calendarId = calendarId,
    name = name,
    accountName = accountName,
    accountType = accountType,
    writable = writable,
    visible = visible,
    primary = primary,
    color = color,
)

internal fun PhoneCalendar.toProtocol(): LinkCalendar = LinkCalendar(
    calendarId = calendarId,
    name = name,
    accountName = accountName,
    accountType = accountType,
    writable = writable,
    visible = visible,
    primary = primary,
    color = color,
)

internal fun EventStatus.toPhone(): PhoneEventStatus = when (this) {
    EventStatus.CONFIRMED -> PhoneEventStatus.CONFIRMED
    EventStatus.TENTATIVE -> PhoneEventStatus.TENTATIVE
    EventStatus.CANCELLED -> PhoneEventStatus.CANCELLED
    EventStatus.OTHER -> PhoneEventStatus.OTHER
}

internal fun SelfStatus.toPhone(): PhoneSelfStatus = when (this) {
    SelfStatus.ORGANIZER -> PhoneSelfStatus.ORGANIZER
    SelfStatus.ACCEPTED -> PhoneSelfStatus.ACCEPTED
    SelfStatus.TENTATIVE -> PhoneSelfStatus.TENTATIVE
    SelfStatus.DECLINED -> PhoneSelfStatus.DECLINED
    SelfStatus.INVITED -> PhoneSelfStatus.INVITED
    SelfStatus.NONE -> PhoneSelfStatus.NONE
    SelfStatus.OTHER -> PhoneSelfStatus.OTHER
}

internal fun AttendeeStatus.toPhone(): PhoneAttendeeStatus = when (this) {
    AttendeeStatus.ACCEPTED -> PhoneAttendeeStatus.ACCEPTED
    AttendeeStatus.TENTATIVE -> PhoneAttendeeStatus.TENTATIVE
    AttendeeStatus.DECLINED -> PhoneAttendeeStatus.DECLINED
    AttendeeStatus.INVITED -> PhoneAttendeeStatus.INVITED
    AttendeeStatus.NONE -> PhoneAttendeeStatus.NONE
    AttendeeStatus.OTHER -> PhoneAttendeeStatus.OTHER
}

internal fun EventAvailability.toPhone(): PhoneAvailability = when (this) {
    EventAvailability.BUSY -> PhoneAvailability.BUSY
    EventAvailability.FREE -> PhoneAvailability.FREE
    EventAvailability.TENTATIVE -> PhoneAvailability.TENTATIVE
    EventAvailability.OTHER -> PhoneAvailability.OTHER
}

internal fun PhoneAvailability.toProtocol(): EventAvailability = when (this) {
    PhoneAvailability.BUSY -> EventAvailability.BUSY
    PhoneAvailability.FREE -> EventAvailability.FREE
    PhoneAvailability.TENTATIVE -> EventAvailability.TENTATIVE
    PhoneAvailability.OTHER -> EventAvailability.OTHER
}

internal fun CalendarItemKind.toPhone(): PhoneItemKind = when (this) {
    CalendarItemKind.EVENT -> PhoneItemKind.EVENT
    CalendarItemKind.REMINDER -> PhoneItemKind.REMINDER
    CalendarItemKind.OTHER -> PhoneItemKind.OTHER
}

internal fun PhoneItemKind.toProtocol(): CalendarItemKind = when (this) {
    PhoneItemKind.EVENT -> CalendarItemKind.EVENT
    PhoneItemKind.REMINDER -> CalendarItemKind.REMINDER
    PhoneItemKind.OTHER -> CalendarItemKind.OTHER
}

internal fun EventOrganizer.toPhone(): PhoneOrganizer = PhoneOrganizer(name, self)

internal fun EventAttendee.toPhone(): PhoneAttendee = PhoneAttendee(name, self, status.toPhone(), contact?.toPhone())

internal fun PhoneAttendee.toProtocol(): EventAttendee =
    EventAttendee(self = self, status = status.toProtocol(), name = name, contact = contact?.toProtocol())

internal fun PhoneAttendeeStatus.toProtocol(): AttendeeStatus = when (this) {
    PhoneAttendeeStatus.ACCEPTED -> AttendeeStatus.ACCEPTED
    PhoneAttendeeStatus.TENTATIVE -> AttendeeStatus.TENTATIVE
    PhoneAttendeeStatus.DECLINED -> AttendeeStatus.DECLINED
    PhoneAttendeeStatus.INVITED -> AttendeeStatus.INVITED
    PhoneAttendeeStatus.NONE -> AttendeeStatus.NONE
    PhoneAttendeeStatus.OTHER -> AttendeeStatus.OTHER
}

internal fun LinkEvent.toPhone(): PhoneEvent = PhoneEvent(
    eventId = eventId,
    calendarId = calendarId,
    title = title,
    beginMs = beginMs,
    endMs = endMs,
    allDay = allDay,
    tz = tz,
    location = location,
    online = online,
    status = status.toPhone(),
    selfStatus = selfStatus.toPhone(),
    organizer = organizer?.toPhone(),
    attendees = attendees.map { it.toPhone() },
    attendeeCount = attendeeCount,
    recurring = recurring,
    rrule = rrule,
    availability = availability.toPhone(),
    alertMin = alertMin,
    kind = kind.toPhone(),
    hasNotes = hasNotes,
    notes = notes,
)

internal fun PhoneEvent.toProtocol(): LinkEvent = LinkEvent(
    eventId = eventId,
    calendarId = calendarId,
    title = title,
    beginMs = beginMs,
    endMs = endMs,
    allDay = allDay,
    online = online,
    status = toProtocolStatus(),
    selfStatus = toProtocolSelfStatus(),
    attendees = attendees.map { it.toProtocol() },
    attendeeCount = attendeeCount,
    recurring = recurring,
    availability = availability.toProtocol(),
    kind = kind.toProtocol(),
    hasNotes = hasNotes,
    tz = tz,
    location = location,
    organizer = organizer?.let { EventOrganizer(it.self, it.name) },
    rrule = rrule,
    alertMin = alertMin,
    notes = notes,
)

private fun PhoneEvent.toProtocolStatus(): EventStatus = when (status) {
    PhoneEventStatus.CONFIRMED -> EventStatus.CONFIRMED
    PhoneEventStatus.TENTATIVE -> EventStatus.TENTATIVE
    PhoneEventStatus.CANCELLED -> EventStatus.CANCELLED
    PhoneEventStatus.OTHER -> EventStatus.OTHER
}

private fun PhoneEvent.toProtocolSelfStatus(): SelfStatus = when (selfStatus) {
    PhoneSelfStatus.ORGANIZER -> SelfStatus.ORGANIZER
    PhoneSelfStatus.ACCEPTED -> SelfStatus.ACCEPTED
    PhoneSelfStatus.TENTATIVE -> SelfStatus.TENTATIVE
    PhoneSelfStatus.DECLINED -> SelfStatus.DECLINED
    PhoneSelfStatus.INVITED -> SelfStatus.INVITED
    PhoneSelfStatus.NONE -> SelfStatus.NONE
    PhoneSelfStatus.OTHER -> SelfStatus.OTHER
}

internal fun CallLogType.toPhone(): PhoneCallType = when (this) {
    CallLogType.MISSED -> PhoneCallType.MISSED
    CallLogType.INCOMING -> PhoneCallType.INCOMING
    CallLogType.OUTGOING -> PhoneCallType.OUTGOING
    CallLogType.REJECTED -> PhoneCallType.REJECTED
    CallLogType.OTHER -> PhoneCallType.OTHER
}

internal fun PhoneCallType.toProtocol(): CallLogType = when (this) {
    PhoneCallType.MISSED -> CallLogType.MISSED
    PhoneCallType.INCOMING -> CallLogType.INCOMING
    PhoneCallType.OUTGOING -> CallLogType.OUTGOING
    PhoneCallType.REJECTED -> CallLogType.REJECTED
    PhoneCallType.OTHER -> CallLogType.OTHER
}

internal fun CallLogEntry.toPhone(): PhoneCallLogEntry = PhoneCallLogEntry(
    callId = callId,
    type = type.toPhone(),
    tsMs = tsMs,
    durationS = durationS,
    isNew = isNew,
    number = number,
    e164 = e164,
    name = name,
    contactId = contactId,
)

internal fun CallStateKind.toPhone(): PhoneCallState = when (this) {
    CallStateKind.IDLE -> PhoneCallState.IDLE
    CallStateKind.RINGING -> PhoneCallState.RINGING
    CallStateKind.OFFHOOK -> PhoneCallState.OFFHOOK
    CallStateKind.OTHER -> PhoneCallState.OTHER
}

internal fun PhoneCallState.toProtocol(): CallStateKind = when (this) {
    PhoneCallState.IDLE -> CallStateKind.IDLE
    PhoneCallState.RINGING -> CallStateKind.RINGING
    PhoneCallState.OFFHOOK -> CallStateKind.OFFHOOK
    PhoneCallState.OTHER -> CallStateKind.OTHER
}

internal fun CallsStatePush.toPhone(): PhoneCallStateEvent =
    PhoneCallStateEvent(state.toPhone(), tsMs, number, e164, name, contactId)

internal fun PhoneCallStateEvent.toProtocol(): CallsStatePush =
    CallsStatePush(state.toProtocol(), tsMs, number, e164, name, contactId)

internal fun CallsMissedPush.toPhone(): PhoneMissedCall = PhoneMissedCall(tsMs, number, e164, name, contactId)

internal fun PhoneMissedCall.toProtocol(): CallsMissedPush = CallsMissedPush(tsMs, number, e164, name, contactId)
