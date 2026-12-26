package com.bydmate.app.phonelink.protocol

/**
 * Every LP.9 operation with the phone-side deadline the contract gives it.
 *
 * The wire name is [wire]; the car waits [deadlineMs] plus [Limits.REQUEST_GIVE_UP_GRACE_MS]
 * before it gives up on a request (LP.9 Deadlines).
 */
enum class Operation(val wire: String, val deadlineMs: Long) {
    SESSION_HELLO(ContractNames.OP_SESSION_HELLO, Limits.DEADLINE_SESSION_HELLO_MS),
    SESSION_STATUS(ContractNames.OP_SESSION_STATUS, Limits.DEADLINE_SESSION_STATUS_MS),
    SESSION_PING(ContractNames.OP_SESSION_PING, Limits.DEADLINE_SESSION_PING_MS),
    SESSION_SETTINGS(ContractNames.OP_SESSION_SETTINGS, Limits.DEADLINE_SESSION_SETTINGS_MS),
    SESSION_UNPAIR(ContractNames.OP_SESSION_UNPAIR, Limits.DEADLINE_SESSION_UNPAIR_MS),
    MESSAGES_ACTIVE(ContractNames.OP_MESSAGES_ACTIVE, Limits.DEADLINE_MESSAGES_ACTIVE_MS),
    MESSAGES_REPLY(ContractNames.OP_MESSAGES_REPLY, Limits.DEADLINE_MESSAGES_REPLY_MS),
    MESSAGES_MARK_READ(ContractNames.OP_MESSAGES_MARK_READ, Limits.DEADLINE_MESSAGES_MARK_READ_MS),
    MESSAGES_ROUTES(ContractNames.OP_MESSAGES_ROUTES, Limits.DEADLINE_MESSAGES_ROUTES_MS),
    MESSAGES_APPS(ContractNames.OP_MESSAGES_APPS, Limits.DEADLINE_MESSAGES_APPS_MS),
    MESSAGES_MEDIA(ContractNames.OP_MESSAGES_MEDIA, Limits.DEADLINE_MESSAGES_MEDIA_MS),
    SMS_SEND(ContractNames.OP_SMS_SEND, Limits.DEADLINE_SMS_SEND_MS),
    CONTACTS_LOOKUP(ContractNames.OP_CONTACTS_LOOKUP, Limits.DEADLINE_CONTACTS_LOOKUP_MS),
    CALENDAR_CALENDARS(ContractNames.OP_CALENDAR_CALENDARS, Limits.DEADLINE_CALENDAR_CALENDARS_MS),
    CALENDAR_EVENTS(ContractNames.OP_CALENDAR_EVENTS, Limits.DEADLINE_CALENDAR_EVENTS_MS),
    CALENDAR_EVENT(ContractNames.OP_CALENDAR_EVENT, Limits.DEADLINE_CALENDAR_EVENT_MS),
    CALENDAR_CREATE(ContractNames.OP_CALENDAR_CREATE, Limits.DEADLINE_CALENDAR_CREATE_MS),
    CALENDAR_UPDATE(ContractNames.OP_CALENDAR_UPDATE, Limits.DEADLINE_CALENDAR_UPDATE_MS),
    CALENDAR_DELETE(ContractNames.OP_CALENDAR_DELETE, Limits.DEADLINE_CALENDAR_DELETE_MS),
    CALL_LOG_QUERY(ContractNames.OP_CALL_LOG_QUERY, Limits.DEADLINE_CALL_LOG_QUERY_MS),
    CALL_CONTROL_ANSWER(ContractNames.OP_CALL_CONTROL_ANSWER, Limits.DEADLINE_CALL_CONTROL_MS),
    CALL_CONTROL_DECLINE(ContractNames.OP_CALL_CONTROL_DECLINE, Limits.DEADLINE_CALL_CONTROL_MS),
    CALL_CONTROL_HANGUP(ContractNames.OP_CALL_CONTROL_HANGUP, Limits.DEADLINE_CALL_CONTROL_MS),
    ;

    /** Operations marked **write** in LP.9 carry an `op_key` (LP.6 Idempotent writes). */
    val isWrite: Boolean
        get() = when (this) {
            MESSAGES_REPLY, SMS_SEND, CALENDAR_CREATE, CALENDAR_UPDATE, CALENDAR_DELETE -> true
            else -> false
        }

    companion object {
        private val byWire: Map<String, Operation> = entries.associateBy { it.wire }

        /** The operation named [wire], or null for an unknown name. */
        fun fromWire(wire: String): Operation? = byWire[wire]
    }
}

/**
 * Every LP.9 push operation, keyed by its wire name.
 *
 * A push whose name is not listed here is ignored (LP.6 Direction).
 */
enum class PushOp(val wire: String) {
    MESSAGES_POSTED(ContractNames.PUSH_MESSAGES_POSTED),
    MESSAGES_REMOVED(ContractNames.PUSH_MESSAGES_REMOVED),
    CALENDAR_CHANGED(ContractNames.PUSH_CALENDAR_CHANGED),
    CALLS_STATE(ContractNames.PUSH_CALLS_STATE),
    CALLS_MISSED(ContractNames.PUSH_CALLS_MISSED),
    SESSION_CHANGED(ContractNames.PUSH_SESSION_CHANGED),
    SESSION_CLOSING(ContractNames.PUSH_SESSION_CLOSING),
    ;

    companion object {
        private val byWire: Map<String, PushOp> = entries.associateBy { it.wire }

        /** The push named [wire], or null for an unknown push name. */
        fun fromWire(wire: String): PushOp? = byWire[wire]
    }
}
