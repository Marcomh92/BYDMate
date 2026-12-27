package com.bydmate.app.assistant.tools

import com.bydmate.app.assistant.core.ContentOrigin

/**
 * Immutable model-facing result of a tool call: `{"ok":bool,"status":"<code>", ...payload...,
 * "untrusted"?, "hint"?}` (Section 4.6). Failures use `ok=false` and a status code; there is no
 * `error` key, and results never carry localized UI strings. [endsTurn] is a harness signal and
 * is not serialized; after an ordered batch result with it set, the executor returns `skipped`
 * for the remaining calls. [untrusted] taints the turn when the call returns (AV-13); a set flag
 * is also written as `"untrusted":true` so the model sees the payload marker.
 *
 * Build results with [ok], [fail] or [pending] and the framework helpers in the companion object.
 * Payload fields are written in the given order; null payload values are omitted; `ok`, `status`,
 * `hint` and `error` are reserved envelope keys. [untrusted] is written after the payload and
 * [hint] appears only when non-blank and is written last.
 */
class ToolResult @Suppress("LongParameterList") private constructor( // one field per model-facing envelope field
    val ok: Boolean,
    val status: String,
    val hint: String?,
    val endsTurn: Boolean,
    val untrusted: Boolean,
    val json: String,
    /** The origin mark carried by this result (D-9). */
    val origin: ContentOrigin = ContentOrigin.CAR,
    private val fields: Map<String, Any?>,
) {
    /** Returns a copy of this result marked with [origin]. */
    fun withOrigin(origin: ContentOrigin): ToolResult =
        if (origin == this.origin) this else ToolResult(ok, status, hint, endsTurn, untrusted, json, origin, fields)

    /** Returns a copy of this result with [extra] after its hint. */
    fun withExtraHint(extra: String): ToolResult {
        val joined = listOfNotNull(hint, extra).joinToString(" ")
        val extended = fields + ("hint" to joined)
        return ToolResult(ok, status, joined, endsTurn, untrusted, ToolJson.encode(extended), origin, extended)
    }

    /** True for `ok=false` results. */
    val isFailure: Boolean get() = !ok

    override fun toString(): String = json

    @Suppress("TooManyFunctions") // one factory per fixed status in the model-facing status table
    companion object {
        /**
         * Successful result; [status] is converted to its snake_case wire name. [untrusted] marks
         * the result as untrusted content and taints the turn when the executor sees it.
         */
        @Suppress("LongParameterList") // factory mirror: payload plus hint, turn and origin flags
        fun ok(
            status: Enum<*>,
            vararg payload: Pair<String, Any?>,
            hint: String? = null,
            endsTurn: Boolean = false,
            untrusted: Boolean = false,
            origin: ContentOrigin = ContentOrigin.CAR,
        ): ToolResult = create(
            true,
            ToolJson.wireName(status),
            Envelope(hint, endsTurn, untrusted),
            payload,
            origin,
        )

        /** Failure result (`ok=false`); [status] is converted to its snake_case wire name. */
        @Suppress("LongParameterList") // factory mirror: payload plus hint, turn and origin flags
        fun fail(
            status: Enum<*>,
            vararg payload: Pair<String, Any?>,
            hint: String? = null,
            endsTurn: Boolean = false,
            untrusted: Boolean = false,
            origin: ContentOrigin = ContentOrigin.CAR,
        ): ToolResult = create(
            false,
            ToolJson.wireName(status),
            Envelope(hint, endsTurn, untrusted),
            payload,
            origin,
        )

        /**
         * Successful `pending` result (D-6): the write was accepted and runs in the background,
         * so the turn ends without a model reply and the app speaks the outcome once it
         * settles. Never report it as a timeout or let the model repeat the call.
         */
        fun pending(
            vararg payload: Pair<String, Any?>,
            hint: String? = null,
            endsTurn: Boolean = true,
            origin: ContentOrigin = ContentOrigin.CAR,
        ): ToolResult = create(true, PENDING_STATUS, Envelope(hint, endsTurn, false), payload, origin)

        /** Rejects malformed or out-of-range arguments; [hint] names the problem. */
        fun invalidArgs(hint: String): ToolResult = fail(ToolFrameworkStatus.INVALID_ARGS, hint = hint)

        /** The model called a tool that is not registered. */
        fun unknownTool(name: String): ToolResult = fail(
            ToolFrameworkStatus.UNKNOWN_TOOL,
            hint = "No tool named \"$name\" is offered in this turn. Call only the offered tools.",
        )

        /** The tool exists but is not offered this turn (automation, cards off or unavailable). */
        fun notAllowed(hint: String): ToolResult = fail(ToolFrameworkStatus.NOT_ALLOWED, hint = hint)

        /** Not run because an earlier call in the same response failed. */
        fun skipped(): ToolResult = fail(
            ToolFrameworkStatus.SKIPPED,
            hint = "Not run because an earlier call in this response failed.",
        )

        /** Third or later identical call in one turn (loop guard). */
        fun repeatedCall(): ToolResult = fail(
            ToolFrameworkStatus.REPEATED_CALL,
            hint = "This exact call was already made three times in this turn. Do not repeat it; " +
                "answer with what you have or try a different action.",
        )

        /** The tool did not finish within its policy timeout. */
        fun timeout(): ToolResult = fail(
            ToolFrameworkStatus.TIMEOUT,
            hint = "The tool timed out. Do not claim success; tell the driver or try another available approach.",
        )

        /** The tool threw an unexpected exception; the cause is logged, never returned. */
        fun internalError(): ToolResult = fail(
            ToolFrameworkStatus.INTERNAL_ERROR,
            hint = "The tool hit an internal error. Do not claim success; tell the driver or try another available approach.",
        )

        /** Non-payload result fields: [hint], [endsTurn] and [untrusted] travel together to [create]. */
        private data class Envelope(val hint: String?, val endsTurn: Boolean, val untrusted: Boolean)

        private fun create(
            ok: Boolean,
            status: String,
            envelope: Envelope,
            payload: Array<out Pair<String, Any?>>,
            origin: ContentOrigin = ContentOrigin.CAR,
        ): ToolResult {
            val fields = LinkedHashMap<String, Any?>()
            fields["ok"] = ok
            fields["status"] = status
            for ((key, value) in payload) {
                require(key !in RESERVED_KEYS) { "Payload key is reserved by the envelope: $key" }
                if (value != null) fields[key] = value
            }
            if (envelope.untrusted) fields["untrusted"] = true
            val cleanHint = envelope.hint?.takeIf { it.isNotBlank() }
            if (cleanHint != null) fields["hint"] = cleanHint
            val json = ToolJson.encode(fields)
            return ToolResult(ok, status, cleanHint, envelope.endsTurn, envelope.untrusted, json, origin, fields)
        }

        private val RESERVED_KEYS = setOf("ok", "status", "hint", "error")

        /** Wire status of [pending]: the write continues in its own job (D-6). */
        const val PENDING_STATUS = "pending"
    }
}
