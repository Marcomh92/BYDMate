package com.bydmate.app.assistant.eval

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.phonelink.PhoneAttendee
import com.bydmate.app.phonelink.PhoneContact
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneOrganizer
import com.bydmate.app.phonelink.PhoneRoute

/**
 * Eval-package aliases for the shared v3 fakes, which live in `assistant/fakes/FakePorts.kt`
 * (neutral test layer) so `FakePorts.realTools` no longer depends on the eval kit (P14-U3B
 * review M9). The eval harness and cases keep using these names unchanged.
 */
typealias EvalV3State = com.bydmate.app.assistant.fakes.EvalV3State

typealias EvalCalendarPort = com.bydmate.app.assistant.fakes.EvalCalendarPort

typealias EvalThreadSeed = com.bydmate.app.assistant.fakes.EvalThreadSeed

typealias EvalThreadRoute = com.bydmate.app.assistant.fakes.EvalThreadRoute

typealias EvalThreadAudience = com.bydmate.app.assistant.fakes.EvalThreadAudience

/** The shared fixed eval clock (Fri 2026-12-18 08:00 Europe/Amsterdam), via its eval name. */
val EvalV3Clock = com.bydmate.app.assistant.fakes.EvalV3Clock

/** The seven v3 tools over [state]/[calendarPort]; delegates to the shared fakes builder. */
@Suppress("LongParameterList") // wiring: every input is a distinct port of the v3 capabilities
fun evalV3ToolSet(
    state: EvalV3State,
    calendarPort: EvalCalendarPort,
    settings: AssistantSettings,
    savedPlaces: SavedPlacesPort,
    memory: MemoryPort,
    travelTime: TravelTimePort,
): List<Tool> = com.bydmate.app.assistant.fakes.fakeV3ToolSet(
    state = state,
    calendarPort = calendarPort,
    settings = settings,
    savedPlaces = savedPlaces,
    memory = memory,
    travelTime = travelTime,
)

/** Invented phone contact with one mobile number (fake link data, never a real person). */
fun evalPhoneContact(contactId: String, name: String, number: String): PhoneContact =
    com.bydmate.app.assistant.fakes.evalPhoneContact(contactId, name, number)

/** A saved-link WhatsApp route fixture for S50 (`messages.routes`, one-to-one, exact name). */
fun evalWhatsAppSavedRoute(threadId: String = "route-th1"): PhoneRoute =
    com.bydmate.app.assistant.fakes.evalWhatsAppSavedRoute(threadId)

/** A phone event fixture with invented data; only the given fields differ. */
@Suppress("LongParameterList") // test factory: every field is a scenario knob
fun evalPhoneEvent(
    eventId: String,
    title: String,
    beginMs: Long,
    endMs: Long = beginMs + 3_600_000L,
    calendarId: String = "cal-personal",
    location: String? = null,
    selfStatus: com.bydmate.app.phonelink.PhoneSelfStatus = com.bydmate.app.phonelink.PhoneSelfStatus.ORGANIZER,
    organizer: PhoneOrganizer? = PhoneOrganizer(name = "The Driver", self = true),
    attendees: List<PhoneAttendee> = emptyList(),
    attendeeCount: Int = 0,
): PhoneEvent = com.bydmate.app.assistant.fakes.evalPhoneEvent(
    eventId = eventId,
    title = title,
    beginMs = beginMs,
    endMs = endMs,
    calendarId = calendarId,
    location = location,
    selfStatus = selfStatus,
    organizer = organizer,
    attendees = attendees,
    attendeeCount = attendeeCount,
)
