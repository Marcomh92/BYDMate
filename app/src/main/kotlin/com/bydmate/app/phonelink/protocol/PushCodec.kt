package com.bydmate.app.phonelink.protocol

/** A typed LP.9 push, with its body decoded by the codec of its operation. */
sealed interface LinkPush {
    data class MessagesPosted(val push: MessagesPostedPush) : LinkPush
    data class MessagesRemoved(val push: MessagesRemovedPush) : LinkPush
    data object CalendarChanged : LinkPush
    data class CallsState(val push: CallsStatePush) : LinkPush
    data class CallsMissed(val push: CallsMissedPush) : LinkPush
    data object SessionChanged : LinkPush
    data class SessionClosing(val reason: ClosingReason) : LinkPush
}

/**
 * Dispatches a push `op` and `body` to the codec of its operation (LP.9).
 *
 * [decode] returns null for a push this version does not know, which the car ignores (LP.6
 * Direction); a known push with a malformed body throws [ContractFieldException].
 */
object PushCodec {
    /** The wire push name of [push]. */
    fun opOf(push: LinkPush): String = when (push) {
        is LinkPush.MessagesPosted -> ContractNames.PUSH_MESSAGES_POSTED
        is LinkPush.MessagesRemoved -> ContractNames.PUSH_MESSAGES_REMOVED
        LinkPush.CalendarChanged -> ContractNames.PUSH_CALENDAR_CHANGED
        is LinkPush.CallsState -> ContractNames.PUSH_CALLS_STATE
        is LinkPush.CallsMissed -> ContractNames.PUSH_CALLS_MISSED
        LinkPush.SessionChanged -> ContractNames.PUSH_SESSION_CHANGED
        is LinkPush.SessionClosing -> ContractNames.PUSH_SESSION_CLOSING
    }

    /** Encodes the body of [push]. */
    fun encode(push: LinkPush): JsonValue.Obj = when (push) {
        is LinkPush.MessagesPosted -> MessagesCodecs.encodePostedPush(push.push)
        is LinkPush.MessagesRemoved -> MessagesCodecs.encodeRemovedPush(push.push)
        LinkPush.CalendarChanged -> JsonValue.Obj(emptyMap())
        is LinkPush.CallsState -> CallsCodecs.encodeStatePush(push.push)
        is LinkPush.CallsMissed -> CallsCodecs.encodeMissedPush(push.push)
        LinkPush.SessionChanged -> JsonValue.Obj(emptyMap())
        is LinkPush.SessionClosing -> SessionCodecs.encodeClosingPush(push.reason)
    }

    /** Decodes the push named [op] with [body], or null when the push is unknown. */
    fun decode(op: String, body: JsonValue.Obj): LinkPush? = when (PushOp.fromWire(op)) {
        PushOp.MESSAGES_POSTED -> LinkPush.MessagesPosted(MessagesCodecs.decodePostedPush(body))
        PushOp.MESSAGES_REMOVED -> LinkPush.MessagesRemoved(MessagesCodecs.decodeRemovedPush(body))
        PushOp.CALENDAR_CHANGED -> {
            SessionCodecs.decodeEmptyBody(body)
            LinkPush.CalendarChanged
        }
        PushOp.CALLS_STATE -> LinkPush.CallsState(CallsCodecs.decodeStatePush(body))
        PushOp.CALLS_MISSED -> LinkPush.CallsMissed(CallsCodecs.decodeMissedPush(body))
        PushOp.SESSION_CHANGED -> {
            SessionCodecs.decodeEmptyBody(body)
            LinkPush.SessionChanged
        }
        PushOp.SESSION_CLOSING -> LinkPush.SessionClosing(SessionCodecs.decodeClosingPush(body))
        null -> null
    }
}
