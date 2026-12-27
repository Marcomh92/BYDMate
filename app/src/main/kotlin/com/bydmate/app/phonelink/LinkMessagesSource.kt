package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.MessagesActiveRequest
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesMarkReadRequest
import com.bydmate.app.phonelink.protocol.MessagesReplyRequest
import com.bydmate.app.phonelink.protocol.MessagesRoutesRequest
import com.bydmate.app.phonelink.protocol.Operation
import kotlinx.coroutines.flow.SharedFlow

/**
 * Messages operations and pushes over the phone link (`messages.*`, LP.9; plan section 4.3.5).
 *
 * [posted], [removed] and [activeThreads] are the push fan-out of plan section 4.3.2: the
 * `messages.posted` / `messages.removed` pushes and the connect-time `messages.active` catch-up.
 * Message text is phone content: keep it in memory only (AV-16).
 */
class LinkMessagesSource internal constructor(
    private val backend: LinkBackendRouter,
    pushBus: LinkPushBus,
) {
    private val mediaDownload = LinkMediaDownload(backend)

    /** `messages.posted` pushes: a thread with newly notified messages, oldest first. */
    val posted: SharedFlow<PhoneMessageThread> = pushBus.messagesPosted

    /** `messages.removed` pushes: the thread's notification left the phone. */
    val removed: SharedFlow<PhoneMessagesRemoved> = pushBus.messagesRemoved

    /** The `messages.active` catch-up result after each `session.hello`. */
    val activeThreads: SharedFlow<List<PhoneMessageThread>> = pushBus.messagesActive

    /** Once per session with messages ready, after the backlog step, also when that was skipped. */
    val sessionReady: SharedFlow<Unit> = pushBus.messagesReady

    /**
     * Threads whose notification still shows on the phone and whose newest message is at most
     * [maxAgeMin] minutes old, with all their visible messages (LP.9 `messages.active`).
     */
    suspend fun active(maxAgeMin: Int = Limits.MESSAGES_ACTIVE_MAX_AGE_MIN_DEFAULT): LinkResult<List<PhoneMessageThread>> =
        backend.encodeExecute(
            capability = CAPABILITY,
            op = Operation.MESSAGES_ACTIVE,
            write = false,
            encode = { MessagesCodecs.encodeActiveRequest(MessagesActiveRequest(maxAgeMin)) },
            decode = { MessagesCodecs.decodeActiveResponse(it).threads.map { thread -> thread.toPhone() } },
        )

    /**
     * Replies in a thread through the phone's reply action (write, `messages.reply`).
     *
     * A replayed write response (the phone returned the recorded result of an earlier attempt
     * with the same [opKey]) has `LinkResult.status` [LinkStatus.ALREADY_DONE] (S74): report it
     * as `already_done` instead of a fresh send.
     */
    suspend fun reply(opKey: String, threadId: String, text: String): LinkResult<PhoneSendStatus> =
        backend.encodeExecute(
            capability = CAPABILITY,
            op = Operation.MESSAGES_REPLY,
            write = true,
            encode = { MessagesCodecs.encodeReplyRequest(MessagesReplyRequest(opKey, threadId, text)) },
            decode = { MessagesCodecs.decodeReplyResponse(it).status.toPhone() },
        )

    /** Marks a thread's notification as read on the phone (`messages.mark_read`). */
    suspend fun markRead(threadId: String): LinkResult<Unit> = backend.encodeExecute(
        capability = CAPABILITY,
        op = Operation.MESSAGES_MARK_READ,
        write = false,
        encode = { MessagesCodecs.encodeMarkReadRequest(MessagesMarkReadRequest(threadId)) },
        decode = { MessagesCodecs.decodeMarkReadResponse(it); Unit },
    )

    /**
     * One-to-one threads through which a new message can reach a person (`messages.routes`).
     *
     * At least one of [name] and [numbers] is given. Sorted newest first.
     */
    suspend fun routes(name: String? = null, numbers: List<String>? = null): LinkResult<List<PhoneRoute>> =
        backend.encodeExecute(
            capability = CAPABILITY,
            op = Operation.MESSAGES_ROUTES,
            write = false,
            encode = { MessagesCodecs.encodeRoutesRequest(MessagesRoutesRequest(name, numbers)) },
            decode = { body ->
                MessagesCodecs.decodeRoutesResponse(body).routes.map { route ->
                    PhoneRoute(
                        threadId = route.threadId,
                        app = route.app,
                        appLabel = route.appLabel,
                        kind = route.kind.toPhone(),
                        match = route.match.toPhone(),
                        ageMin = route.ageMin,
                    )
                }
            },
        )

    /**
     * Fetches the picture or recording [mediaId] of a [PhoneMessage.media] (`messages.media`).
     *
     * Suspends for all parts and keeps at most one request outstanding, also across callers. With
     * a phone at `messages` version 1 it answers [PhoneMediaResult.Unsupported] without a request.
     * It doesn't retry [PhoneMediaResult.Pending] itself.
     */
    suspend fun media(mediaId: String): PhoneMediaResult = mediaDownload.fetch(mediaId)

    /** The messaging apps the phone knows, for the carrier's settings screen (`messages.apps`). */
    suspend fun apps(): LinkResult<List<PhoneMessageApp>> = backend.encodeExecute(
        capability = CAPABILITY,
        op = Operation.MESSAGES_APPS,
        write = false,
        encode = { MessagesCodecs.encodeAppsRequest() },
        decode = { body ->
            MessagesCodecs.decodeAppsResponse(body).apps.map { PhoneMessageApp(it.app, it.appLabel, it.installed, it.allowed) }
        },
    )

    companion object {
        const val CAPABILITY = ContractNames.CAP_MESSAGES
    }
}
