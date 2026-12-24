package com.bydmate.app.assistant.ports

/**
 * The Link contract values the assistant layer reads, owned by the assistant so the assistant
 * source tree depends on ports rather than protocol internals (plan Section 7, Section 4.3.5).
 *
 * Values mirror the protocol `ContractNames` (capability names) and `Limits` (calendar query
 * bounds) and must stay equal to them; the phone link layer remains the source of truth for the
 * wire contract.
 */
object AssistantContract {
    /** Capability name of the phone's messages source (LP.7). */
    const val CAP_MESSAGES = "messages"

    /** Capability name of the phone's calendar source (LP.7). */
    const val CAP_CALENDAR = "calendar"

    /** Capability name of the phone's calls push source (LP.7). */
    const val CAP_CALLS = "calls"

    /** Capability name of the phone's call-log source (LP.7). */
    const val CAP_CALL_LOG = "call_log"

    /** Default number of events a `calendar.events` query returns (LP.9). */
    const val CALENDAR_EVENTS_LIMIT_DEFAULT = 50

    /** Largest number of events a `calendar.events` query returns (LP.9). */
    const val CALENDAR_EVENTS_LIMIT_MAX = 200

    /** Longest span of a calendar query: 31 days (LP.9). */
    const val CALENDAR_WINDOW_MAX_MS = 31 * 86_400_000L
}
