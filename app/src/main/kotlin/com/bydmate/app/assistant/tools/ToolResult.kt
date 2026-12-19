package com.bydmate.app.assistant.tools

/**
 * Immutable model-facing result of a tool call: `{"ok":bool,"status":"<code>", ...payload..., "hint"?}`
 * (Section 4.6). Failures use `ok=false` and a status code; there is no `error` key, and results
 * never carry localized UI strings. [endsTurn] is a harness signal and is not serialized; after an
 * ordered batch result with it set, the executor returns `skipped` for the remaining calls.
 *
 * Build results with [ok] or [fail] and the framework helpers in the companion object. Payload
 * fields are written in the given order; null payload values are omitted; `ok`, `status`, `hint`
 * and `error` are reserved envelope keys. [hint] appears only when non-blank and is written last.
 */
class ToolResult private constructor(
    val ok: Boolean,
    val status: String,
    val hint: String?,
    val endsTurn: Boolean,
    val json: String,
) {
    /** True for `ok=false` results. */
    val isFailure: Boolean get() = !ok

    override fun toString(): String = json

    companion object {
        /** Successful result; [status] is converted to its snake_case wire name. */
        fun ok(
            status: Enum<*>,
            vararg payload: Pair<String, Any?>,
            hint: String? = null,
            endsTurn: Boolean = false,
        ): ToolResult = create(true, ToolJson.wireName(status), hint, payload, endsTurn)

        /** Failure result (`ok=false`); [status] is converted to its snake_case wire name. */
        fun fail(
            status: Enum<*>,
            vararg payload: Pair<String, Any?>,
            hint: String? = null,
            endsTurn: Boolean = false,
        ): ToolResult = create(false, ToolJson.wireName(status), hint, payload, endsTurn)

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

        private fun create(
            ok: Boolean,
            status: String,
            hint: String?,
            payload: Array<out Pair<String, Any?>>,
            endsTurn: Boolean,
        ): ToolResult {
            val fields = LinkedHashMap<String, Any?>()
            fields["ok"] = ok
            fields["status"] = status
            for ((key, value) in payload) {
                require(key !in RESERVED_KEYS) { "Payload key is reserved by the envelope: $key" }
                if (value != null) fields[key] = value
            }
            val cleanHint = hint?.takeIf { it.isNotBlank() }
            if (cleanHint != null) fields["hint"] = cleanHint
            return ToolResult(ok, status, cleanHint, endsTurn, ToolJson.encode(fields))
        }

        private val RESERVED_KEYS = setOf("ok", "status", "hint", "error")
    }
}
