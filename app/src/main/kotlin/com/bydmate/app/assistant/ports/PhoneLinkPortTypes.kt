package com.bydmate.app.assistant.ports

/**
 * Port-facing aliases of the phone-link domain contract types (plan Section 7, TST-12).
 *
 * Capabilities depend on these aliases through `assistant.ports` instead of importing the
 * concrete `phonelink` package; services implement the ports over the same types. A type alias
 * expands to the identical Kotlin type, so the seam adds no wrapper and no behaviour change.
 */

/** Result of a phone-link operation: a domain value or a [LinkFailure]. */
typealias LinkResult<T> = com.bydmate.app.phonelink.LinkResult<T>

/** Outcome status of a phone-link operation in the tool-result vocabulary (Section 4.3.4). */
typealias LinkStatus = com.bydmate.app.phonelink.LinkStatus

/** A failed phone-link operation with its status, missing permissions and detail reason. */
typealias LinkFailure = com.bydmate.app.phonelink.LinkFailure

/** Phone-link clock offset, phone time zone and skew flags (LP.11). */
typealias LinkClockSync = com.bydmate.app.phonelink.LinkClockSync

/** Cached phone calendars and events, cleared as phone content (AV-16). */
typealias LinkCalendarCache = com.bydmate.app.phonelink.LinkCalendarCache

/** A holder whose in-memory phone content is cleared when the capability is switched off. */
typealias LinkContentHolder = com.bydmate.app.phonelink.LinkContentHolder

/** Messages source over the phone link (`messages.*`, LP.9). */
typealias LinkMessagesSource = com.bydmate.app.phonelink.LinkMessagesSource

/** Contacts lookup source over the phone link (`contacts.lookup`, LP.9). */
typealias LinkContactsSource = com.bydmate.app.phonelink.LinkContactsSource

/** SMS source over the phone link (`sms.send`, LP.9). */
typealias LinkSmsSource = com.bydmate.app.phonelink.LinkSmsSource

/** A calendar the phone reported (LP.9 Calendar object). */
typealias PhoneCalendar = com.bydmate.app.phonelink.PhoneCalendar

/** Status of an event occurrence (LP.9). */
typealias PhoneEventStatus = com.bydmate.app.phonelink.PhoneEventStatus

/** The driver's status in an event (LP.9). */
typealias PhoneSelfStatus = com.bydmate.app.phonelink.PhoneSelfStatus

/** Availability of an event (LP.9). */
typealias PhoneAvailability = com.bydmate.app.phonelink.PhoneAvailability

/** Whether an item is an ordinary event or a time reminder (LP.9). */
typealias PhoneItemKind = com.bydmate.app.phonelink.PhoneItemKind

/** One attendee of an event (LP.9). */
typealias PhoneAttendee = com.bydmate.app.phonelink.PhoneAttendee

/** One occurrence of a calendar event (LP.9 Event object). */
typealias PhoneEvent = com.bydmate.app.phonelink.PhoneEvent

/** Result of `calendar.events`; [PhoneEventsPage.truncated] marks a shortened list. */
typealias PhoneEventsPage = com.bydmate.app.phonelink.PhoneEventsPage

/** Whether a calendar write applies to one occurrence or the whole series (LP.9). */
typealias PhoneWriteScope = com.bydmate.app.phonelink.PhoneWriteScope

/** The fields `calendar.update` can clear (LP.9). */
typealias PhoneClearableField = com.bydmate.app.phonelink.PhoneClearableField

/** The fields of a new event for `calendar.create` (LP.9). */
typealias PhoneEventDraft = com.bydmate.app.phonelink.PhoneEventDraft

/** The changes of a `calendar.update` request (LP.9). */
typealias PhoneEventChanges = com.bydmate.app.phonelink.PhoneEventChanges

/** A `calendar.update` request for one occurrence of an event (LP.9). */
typealias PhoneEventUpdateRequest = com.bydmate.app.phonelink.PhoneEventUpdateRequest

/** The event id a calendar write returned (LP.9). */
typealias PhoneEventRef = com.bydmate.app.phonelink.PhoneEventRef

/** Kind of a contact number (LP.9). */
typealias PhoneNumberKind = com.bydmate.app.phonelink.PhoneNumberKind

/** A phone number of a contact or attendee (LP.9). */
typealias PhoneContactNumber = com.bydmate.app.phonelink.PhoneContactNumber

/** A contact the phone returned (LP.9 `contacts.lookup`). */
typealias PhoneContact = com.bydmate.app.phonelink.PhoneContact

/** The known sender of a one-to-one message thread (LP.9). */
typealias PhoneMessageSender = com.bydmate.app.phonelink.PhoneMessageSender

/** One way to reach a person through the phone's messaging apps (LP.9 `messages.routes`). */
typealias PhoneRoute = com.bydmate.app.phonelink.PhoneRoute

/** How a route reaches the person (LP.9 `messages.routes`). */
typealias PhoneRouteKind = com.bydmate.app.phonelink.PhoneRouteKind
