@file:Suppress("TooManyFunctions") // one codec pair per messages.* operation and push (LP.9)

package com.bydmate.app.phonelink.protocol

/** `messages.reply` and `sms.send` status; [OTHER] is any unknown value a response carries. */
enum class SendStatus(val wire: String?) {
    SENT(ContractNames.SEND_STATUS_SENT),
    SUBMITTED(ContractNames.SEND_STATUS_SUBMITTED),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER] (LP.6 Unknown content). */
        fun fromWire(raw: String): SendStatus = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** `messages.removed.reason`; `other` is both a defined value and the fallback for unknown values. */
enum class RemovedReason(val wire: String) {
    READ(ContractNames.REMOVED_READ),
    DISMISSED(ContractNames.REMOVED_DISMISSED),
    REPLIED(ContractNames.REMOVED_REPLIED),
    OTHER(ContractNames.REMOVED_OTHER),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): RemovedReason = entries.firstOrNull { it.wire == raw } ?: OTHER
    }
}

/** `messages.routes` route kind; [OTHER] is any unknown value. */
enum class RouteKind(val wire: String?) {
    ACTIVE(ContractNames.ROUTE_KIND_ACTIVE),
    SAVED(ContractNames.ROUTE_KIND_SAVED),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): RouteKind = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** `messages.routes` match kind; [OTHER] is any unknown value. */
enum class RouteMatch(val wire: String?) {
    NUMBER(ContractNames.ROUTE_MATCH_NUMBER),
    NAME(ContractNames.ROUTE_MATCH_NAME),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): RouteMatch = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** `sender` of a one-to-one thread; every field is optional. */
data class ThreadSender(val name: String? = null, val number: String? = null, val e164: String? = null)

/** `media.kind`; [OTHER] is both a defined value and the fallback for unknown values. */
enum class MediaKind(val wire: String) {
    IMAGE(ContractNames.MEDIA_KIND_IMAGE),
    AUDIO(ContractNames.MEDIA_KIND_AUDIO),
    OTHER(ContractNames.MEDIA_KIND_OTHER),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): MediaKind = entries.firstOrNull { it.wire == raw } ?: OTHER
    }
}

/** The `media` object of a message (LP.9, `messages` capability version 2). */
data class MessageMedia(
    val mediaId: String,
    val kind: MediaKind,
    val mime: String? = null,
    val durationMs: Long? = null,
)

/** One message inside a thread. */
data class ThreadMessage(
    val tsMs: Long,
    val from: String,
    val text: String,
    val truncated: Boolean? = null,
    val media: MessageMedia? = null,
)

/** `messages.media` request: one part of the media, starting at [offset]. */
data class MessagesMediaRequest(
    val mediaId: String,
    val offset: Long = 0,
    val maxBytes: Int = Limits.MEDIA_PART_MAX_BYTES,
)

/** `messages.media` response: the bytes [data] from [offset] of media that is [totalBytes] long. */
@Suppress("LongParameterList") // the fields of the LP.9 response; not a data class because of the ByteArray
class MessagesMediaResponse(
    val mediaId: String,
    val kind: MediaKind,
    val mime: String,
    val totalBytes: Long,
    val offset: Long,
    val data: ByteArray,
    val durationMs: Long? = null,
)

/** A conversation notified on the phone (LP.9 Thread object). */
data class LinkThread(
    val threadId: String,
    val app: String,
    val appLabel: String,
    val group: Boolean,
    val title: String,
    val messages: List<ThreadMessage>,
    val canReply: Boolean,
    val canMarkRead: Boolean,
    val sender: ThreadSender? = null,
)

/** `messages.active` request. */
data class MessagesActiveRequest(val maxAgeMin: Int = Limits.MESSAGES_ACTIVE_MAX_AGE_MIN_DEFAULT)

/** `messages.active` response; [truncated] is true when the phone shortened the list (LP.6 Size). */
data class MessagesActiveResponse(val threads: List<LinkThread>, val truncated: Boolean = false)

/** `messages.reply` request (write). */
data class MessagesReplyRequest(val opKey: String, val threadId: String, val text: String)

/** `messages.reply` response. */
data class MessagesReplyResponse(val status: SendStatus)

/** `messages.mark_read` request. */
data class MessagesMarkReadRequest(val threadId: String)

/** `messages.routes` request; at least one of [name] and [numbers] is present. */
data class MessagesRoutesRequest(val name: String? = null, val numbers: List<String>? = null)

/** One entry of the `messages.routes` response. */
data class MessageRoute(
    val threadId: String,
    val app: String,
    val appLabel: String,
    val kind: RouteKind,
    val match: RouteMatch,
    val ageMin: Int,
)

/** `messages.routes` response; [truncated] is true when the phone shortened the list (LP.6 Size). */
data class MessagesRoutesResponse(val routes: List<MessageRoute>, val truncated: Boolean = false)

/** One entry of the `messages.apps` response. */
data class MessageApp(val app: String, val appLabel: String, val installed: Boolean, val allowed: Boolean)

/** `messages.apps` response; [truncated] is true when the phone shortened the list (LP.6 Size). */
data class MessagesAppsResponse(val apps: List<MessageApp>, val truncated: Boolean = false)

/** `messages.posted` push body. */
data class MessagesPostedPush(val thread: LinkThread)

/** `messages.removed` push body. */
data class MessagesRemovedPush(val threadId: String, val reason: RemovedReason)

/** Codecs for `messages.*` operations and pushes (LP.9). */
object MessagesCodecs {

    /** Encodes `messages.active` request. */
    fun encodeActiveRequest(request: MessagesActiveRequest): JsonValue.Obj {
        requireRange(
            request.maxAgeMin,
            Limits.MESSAGES_ACTIVE_MAX_AGE_MIN_MIN,
            Limits.MESSAGES_ACTIVE_MAX_AGE_MIN_MAX,
            ContractNames.F_MAX_AGE_MIN,
        )
        return jsonObject { put(ContractNames.F_MAX_AGE_MIN, request.maxAgeMin) }
    }

    /** Decodes `messages.active` request. */
    fun decodeActiveRequest(obj: JsonValue.Obj): MessagesActiveRequest {
        val maxAgeMin = obj.intOrNull(ContractNames.F_MAX_AGE_MIN) ?: Limits.MESSAGES_ACTIVE_MAX_AGE_MIN_DEFAULT
        requireRange(
            maxAgeMin,
            Limits.MESSAGES_ACTIVE_MAX_AGE_MIN_MIN,
            Limits.MESSAGES_ACTIVE_MAX_AGE_MIN_MAX,
            ContractNames.F_MAX_AGE_MIN,
        )
        return MessagesActiveRequest(maxAgeMin)
    }

    /** Encodes `messages.active` response. */
    fun encodeActiveResponse(response: MessagesActiveResponse): JsonValue.Obj = jsonObject {
        putObjects(ContractNames.F_THREADS, response.threads.map { encodeThread(it) })
        if (response.truncated) put(ContractNames.F_TRUNCATED, true)
    }

    /** Decodes `messages.active` response. */
    fun decodeActiveResponse(obj: JsonValue.Obj): MessagesActiveResponse = MessagesActiveResponse(
        threads = obj.requireObjects(ContractNames.F_THREADS).map { decodeThread(it) },
        truncated = obj.boolOrNull(ContractNames.F_TRUNCATED) ?: false,
    )

    /** Encodes `messages.reply` request (write). */
    fun encodeReplyRequest(request: MessagesReplyRequest): JsonValue.Obj {
        requireValidOpKey(request.opKey)
        requireValidId(request.threadId, ContractNames.F_THREAD_ID)
        requireCodePointRange(request.text, Limits.TEXT_MESSAGE_MIN, Limits.TEXT_MESSAGE_MAX, ContractNames.F_TEXT)
        return jsonObject {
            put(ContractNames.F_OP_KEY, request.opKey)
            put(ContractNames.F_THREAD_ID, request.threadId)
            put(ContractNames.F_TEXT, request.text)
        }
    }

    /** Decodes `messages.reply` request (write). */
    fun decodeReplyRequest(obj: JsonValue.Obj): MessagesReplyRequest {
        val request = MessagesReplyRequest(
            opKey = obj.requireString(ContractNames.F_OP_KEY),
            threadId = obj.requireString(ContractNames.F_THREAD_ID),
            text = obj.requireString(ContractNames.F_TEXT),
        )
        requireValidOpKey(request.opKey)
        requireValidId(request.threadId, ContractNames.F_THREAD_ID)
        requireCodePointRange(request.text, Limits.TEXT_MESSAGE_MIN, Limits.TEXT_MESSAGE_MAX, ContractNames.F_TEXT)
        return request
    }

    /** Encodes `messages.reply` response. */
    fun encodeReplyResponse(response: MessagesReplyResponse): JsonValue.Obj = jsonObject {
        put(ContractNames.F_STATUS, requireWire(response.status.wire, ContractNames.F_STATUS))
    }

    /** Decodes `messages.reply` response. */
    fun decodeReplyResponse(obj: JsonValue.Obj): MessagesReplyResponse =
        MessagesReplyResponse(SendStatus.fromWire(obj.requireString(ContractNames.F_STATUS)))

    /** Encodes `messages.mark_read` request. */
    fun encodeMarkReadRequest(request: MessagesMarkReadRequest): JsonValue.Obj {
        requireValidId(request.threadId, ContractNames.F_THREAD_ID)
        return jsonObject { put(ContractNames.F_THREAD_ID, request.threadId) }
    }

    /** Decodes `messages.mark_read` request. */
    fun decodeMarkReadRequest(obj: JsonValue.Obj): MessagesMarkReadRequest {
        val request = MessagesMarkReadRequest(obj.requireString(ContractNames.F_THREAD_ID))
        requireValidId(request.threadId, ContractNames.F_THREAD_ID)
        return request
    }

    /** Encodes `messages.mark_read` response; the body is `{}` in version 1. */
    fun encodeMarkReadResponse(): JsonValue.Obj = SessionCodecs.encodeEmptyBody()

    /** Decodes `messages.mark_read` response; unknown fields are ignored (LP.6). */
    fun decodeMarkReadResponse(obj: JsonValue.Obj): JsonValue.Obj = SessionCodecs.decodeEmptyBody(obj)

    /**
     * The `numbers` of a `messages.routes` request built from a contact's [numbers] (plan
     * IOP-02): each number's `e164` is preferred when it is a valid request number, else the
     * cleaned `number`; numbers with neither are left out, duplicates are removed, and the list
     * is capped at [Limits.REQUEST_NUMBER_MAX_ENTRIES].
     */
    fun requestNumbers(numbers: List<ContactNumber>): List<String> =
        numbers.asSequence()
            .mapNotNull { LinkText.requestNumber(it.number, it.e164) }
            .distinct()
            .take(Limits.REQUEST_NUMBER_MAX_ENTRIES)
            .toList()

    /**
     * Encodes `messages.routes` request with each number in its cleaned form. A number that is
     * still not a valid request number after cleaning is left out instead of failing the whole
     * request (plan IOP-02); the request still requires [MessagesRoutesRequest.name] or at least
     * one valid number.
     */
    fun encodeRoutesRequest(request: MessagesRoutesRequest): JsonValue.Obj {
        val name = request.name
        val numbers = request.numbers
            ?.mapNotNull { LinkText.cleanRequestNumber(it) }
            ?.distinct()
            ?.take(Limits.REQUEST_NUMBER_MAX_ENTRIES)
        if (name == null && numbers.isNullOrEmpty()) {
            failField(ContractNames.F_NAME, "one of name and numbers is required")
        }
        if (name != null) requireMaxCodePoints(name, Limits.TEXT_NAME_MAX, ContractNames.F_NAME)
        return jsonObject {
            putIfPresent(ContractNames.F_NAME, name)
            numbers?.takeIf { it.isNotEmpty() }?.let { putStrings(ContractNames.F_NUMBERS, it) }
        }
    }

    /** Decodes `messages.routes` request. */
    fun decodeRoutesRequest(obj: JsonValue.Obj): MessagesRoutesRequest {
        val request = MessagesRoutesRequest(
            name = obj.stringOrNull(ContractNames.F_NAME),
            numbers = obj.stringListOrNull(ContractNames.F_NUMBERS),
        )
        validateRoutesRequest(request)
        return request
    }

    private fun validateRoutesRequest(request: MessagesRoutesRequest) {
        val name = request.name
        val numbers = request.numbers?.takeIf { it.isNotEmpty() }
        if (name == null && numbers == null) {
            failField(ContractNames.F_NAME, "one of name and numbers is required")
        }
        if (name != null) requireMaxCodePoints(name, Limits.TEXT_NAME_MAX, ContractNames.F_NAME)
        if (numbers != null) {
            if (numbers.size > Limits.REQUEST_NUMBER_MAX_ENTRIES) {
                failField(ContractNames.F_NUMBERS, "at most 5 numbers")
            }
            for (number in numbers) {
                if (LinkText.cleanRequestNumber(number) == null) {
                    failField(ContractNames.F_NUMBERS, "invalid number")
                }
            }
        }
    }

    /** Encodes `messages.routes` response. */
    fun encodeRoutesResponse(response: MessagesRoutesResponse): JsonValue.Obj = jsonObject {
        putObjects(ContractNames.F_ROUTES, response.routes.map { encodeRoute(it) })
        if (response.truncated) put(ContractNames.F_TRUNCATED, true)
    }

    /** Decodes `messages.routes` response. */
    fun decodeRoutesResponse(obj: JsonValue.Obj): MessagesRoutesResponse = MessagesRoutesResponse(
        routes = obj.requireObjects(ContractNames.F_ROUTES).map { decodeRoute(it) },
        truncated = obj.boolOrNull(ContractNames.F_TRUNCATED) ?: false,
    )

    private fun encodeRoute(route: MessageRoute): JsonValue.Obj = jsonObject {
        put(ContractNames.F_THREAD_ID, route.threadId)
        put(ContractNames.F_APP, route.app)
        put(ContractNames.F_APP_LABEL, route.appLabel)
        put(ContractNames.F_KIND, requireWire(route.kind.wire, ContractNames.F_KIND))
        put(ContractNames.F_MATCH, requireWire(route.match.wire, ContractNames.F_MATCH))
        put(ContractNames.F_AGE_MIN, route.ageMin)
    }

    private fun decodeRoute(obj: JsonValue.Obj): MessageRoute = MessageRoute(
        threadId = obj.requireString(ContractNames.F_THREAD_ID),
        app = obj.requireString(ContractNames.F_APP),
        appLabel = obj.requireString(ContractNames.F_APP_LABEL),
        kind = RouteKind.fromWire(obj.requireString(ContractNames.F_KIND)),
        match = RouteMatch.fromWire(obj.requireString(ContractNames.F_MATCH)),
        ageMin = obj.requireInt(ContractNames.F_AGE_MIN),
    )

    /** Encodes the `messages.apps` request; the body is `{}` in version 1. */
    fun encodeAppsRequest(): JsonValue.Obj = SessionCodecs.encodeEmptyBody()

    /** Decodes the `messages.apps` request; unknown fields are ignored (LP.6). */
    fun decodeAppsRequest(obj: JsonValue.Obj): JsonValue.Obj = SessionCodecs.decodeEmptyBody(obj)

    /** Encodes `messages.apps` response. */
    fun encodeAppsResponse(response: MessagesAppsResponse): JsonValue.Obj = jsonObject {
        putObjects(ContractNames.F_APPS, response.apps.map { app ->
            jsonObject {
                put(ContractNames.F_APP, app.app)
                put(ContractNames.F_APP_LABEL, app.appLabel)
                put(ContractNames.F_INSTALLED, app.installed)
                put(ContractNames.F_ALLOWED, app.allowed)
            }
        })
        if (response.truncated) put(ContractNames.F_TRUNCATED, true)
    }

    /** Decodes `messages.apps` response. */
    fun decodeAppsResponse(obj: JsonValue.Obj): MessagesAppsResponse = MessagesAppsResponse(
        apps = obj.requireObjects(ContractNames.F_APPS).map { entry ->
            MessageApp(
                app = entry.requireString(ContractNames.F_APP),
                appLabel = entry.requireString(ContractNames.F_APP_LABEL),
                installed = entry.requireBool(ContractNames.F_INSTALLED),
                allowed = entry.requireBool(ContractNames.F_ALLOWED),
            )
        },
        truncated = obj.boolOrNull(ContractNames.F_TRUNCATED) ?: false,
    )

    /** Encodes `messages.media` request. */
    fun encodeMediaRequest(request: MessagesMediaRequest): JsonValue.Obj {
        validateMediaRequest(request)
        return jsonObject {
            put(ContractNames.F_MEDIA_ID, request.mediaId)
            put(ContractNames.F_OFFSET, request.offset)
            put(ContractNames.F_MAX_BYTES, request.maxBytes)
        }
    }

    /** Decodes `messages.media` request. */
    fun decodeMediaRequest(obj: JsonValue.Obj): MessagesMediaRequest {
        val request = MessagesMediaRequest(
            mediaId = obj.requireString(ContractNames.F_MEDIA_ID),
            offset = obj.longOrNull(ContractNames.F_OFFSET) ?: 0L,
            maxBytes = obj.intOrNull(ContractNames.F_MAX_BYTES) ?: Limits.MEDIA_PART_MAX_BYTES,
        )
        validateMediaRequest(request)
        return request
    }

    private fun validateMediaRequest(request: MessagesMediaRequest) {
        requireValidId(request.mediaId, ContractNames.F_MEDIA_ID)
        requireRange(request.offset, 0L, Limits.JSON_INT_MAX, ContractNames.F_OFFSET)
        requireRange(request.maxBytes, 1, Limits.MEDIA_PART_MAX_BYTES, ContractNames.F_MAX_BYTES)
    }

    /** Encodes `messages.media` response. */
    fun encodeMediaResponse(response: MessagesMediaResponse): JsonValue.Obj = jsonObject {
        put(ContractNames.F_MEDIA_ID, response.mediaId)
        put(ContractNames.F_KIND, response.kind.wire)
        put(ContractNames.F_MIME, response.mime)
        put(ContractNames.F_TOTAL_BYTES, response.totalBytes)
        put(ContractNames.F_OFFSET, response.offset)
        put(ContractNames.F_DATA, Base64Url.encode(response.data))
        putIfPresent(ContractNames.F_DURATION_MS, response.durationMs)
    }

    /** Decodes `messages.media` response; `data` that isn't strict base64url is a field error. */
    fun decodeMediaResponse(obj: JsonValue.Obj): MessagesMediaResponse = MessagesMediaResponse(
        mediaId = obj.requireString(ContractNames.F_MEDIA_ID),
        kind = MediaKind.fromWire(obj.requireString(ContractNames.F_KIND)),
        mime = obj.requireString(ContractNames.F_MIME),
        totalBytes = obj.requireLong(ContractNames.F_TOTAL_BYTES),
        offset = obj.requireLong(ContractNames.F_OFFSET),
        data = Base64Url.decode(obj.requireString(ContractNames.F_DATA))
            ?: failField(ContractNames.F_DATA, "not base64url"),
        durationMs = obj.longOrNull(ContractNames.F_DURATION_MS),
    )

    /** Encodes the `messages.posted` push body. */
    fun encodePostedPush(push: MessagesPostedPush): JsonValue.Obj = jsonObject {
        put(ContractNames.F_THREAD, encodeThread(push.thread))
    }

    /** Decodes the `messages.posted` push body. */
    fun decodePostedPush(obj: JsonValue.Obj): MessagesPostedPush =
        MessagesPostedPush(decodeThread(obj.requireObject(ContractNames.F_THREAD)))

    /** Encodes the `messages.removed` push body. */
    fun encodeRemovedPush(push: MessagesRemovedPush): JsonValue.Obj = jsonObject {
        put(ContractNames.F_THREAD_ID, push.threadId)
        put(ContractNames.F_REASON, push.reason.wire)
    }

    /** Decodes the `messages.removed` push body. */
    fun decodeRemovedPush(obj: JsonValue.Obj): MessagesRemovedPush = MessagesRemovedPush(
        threadId = obj.requireString(ContractNames.F_THREAD_ID),
        reason = RemovedReason.fromWire(obj.requireString(ContractNames.F_REASON)),
    )

    /** Encodes a Thread object in contract field order. */
    fun encodeThread(thread: LinkThread): JsonValue.Obj = jsonObject {
        put(ContractNames.F_THREAD_ID, thread.threadId)
        put(ContractNames.F_APP, thread.app)
        put(ContractNames.F_APP_LABEL, thread.appLabel)
        put(ContractNames.F_GROUP, thread.group)
        put(ContractNames.F_TITLE, thread.title)
        thread.sender?.let { sender ->
            putObject(ContractNames.F_SENDER) {
                putIfPresent(ContractNames.F_NAME, sender.name)
                putIfPresent(ContractNames.F_NUMBER, sender.number)
                putIfPresent(ContractNames.F_E164, sender.e164)
            }
        }
        putObjects(ContractNames.F_MESSAGES, thread.messages.map { message ->
            jsonObject {
                put(ContractNames.F_TS_MS, message.tsMs)
                put(ContractNames.F_FROM, message.from)
                put(ContractNames.F_TEXT, message.text)
                putIfPresent(ContractNames.F_TRUNCATED, message.truncated)
                putIfPresent(ContractNames.F_MEDIA, message.media?.let { encodeMedia(it) })
            }
        })
        put(ContractNames.F_CAN_REPLY, thread.canReply)
        put(ContractNames.F_CAN_MARK_READ, thread.canMarkRead)
    }

    /** Decodes a Thread object. */
    fun decodeThread(obj: JsonValue.Obj): LinkThread = LinkThread(
        threadId = obj.requireString(ContractNames.F_THREAD_ID),
        app = obj.requireString(ContractNames.F_APP),
        appLabel = obj.requireString(ContractNames.F_APP_LABEL),
        group = obj.requireBool(ContractNames.F_GROUP),
        title = obj.requireString(ContractNames.F_TITLE),
        messages = obj.requireObjects(ContractNames.F_MESSAGES).map { decodeThreadMessage(it) },
        canReply = obj.requireBool(ContractNames.F_CAN_REPLY),
        canMarkRead = obj.requireBool(ContractNames.F_CAN_MARK_READ),
        sender = obj.objectOrNull(ContractNames.F_SENDER)?.let { decodeSender(it) },
    )

    private fun decodeSender(obj: JsonValue.Obj): ThreadSender = ThreadSender(
        name = obj.stringOrNull(ContractNames.F_NAME),
        number = obj.stringOrNull(ContractNames.F_NUMBER),
        e164 = obj.stringOrNull(ContractNames.F_E164),
    )

    private fun decodeThreadMessage(obj: JsonValue.Obj): ThreadMessage = ThreadMessage(
        tsMs = obj.requireLong(ContractNames.F_TS_MS),
        from = obj.requireString(ContractNames.F_FROM),
        text = obj.requireString(ContractNames.F_TEXT),
        truncated = obj.boolOrNull(ContractNames.F_TRUNCATED),
        media = obj.objectOrNull(ContractNames.F_MEDIA)?.let { decodeMedia(it) },
    )

    private fun encodeMedia(media: MessageMedia): JsonValue.Obj = jsonObject {
        put(ContractNames.F_MEDIA_ID, media.mediaId)
        put(ContractNames.F_KIND, media.kind.wire)
        putIfPresent(ContractNames.F_MIME, media.mime)
        putIfPresent(ContractNames.F_DURATION_MS, media.durationMs)
    }

    private fun decodeMedia(obj: JsonValue.Obj): MessageMedia = MessageMedia(
        mediaId = obj.requireString(ContractNames.F_MEDIA_ID),
        kind = MediaKind.fromWire(obj.requireString(ContractNames.F_KIND)),
        mime = obj.stringOrNull(ContractNames.F_MIME),
        durationMs = obj.longOrNull(ContractNames.F_DURATION_MS),
    )
}
