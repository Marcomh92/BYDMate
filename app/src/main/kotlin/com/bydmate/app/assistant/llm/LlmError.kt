package com.bydmate.app.assistant.llm

/** Which stream budget expired; see [LlmError.Timeout]. */
enum class LlmTimeoutStage { FirstByte, Idle, Total }

/**
 * Typed transport failure of [LlmClient.stream]. Callers map the variant to a localized
 * failure phrase and decide the history commit from the turn rules.
 */
sealed class LlmError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** The request produced no usable HTTP response (DNS, connect or socket failure). */
    class Network(cause: Throwable? = null) : LlmError("LLM network failure", cause)

    /** The provider answered with a non-2xx status [code]. */
    class Http(val code: Int, cause: Throwable? = null) : LlmError("LLM HTTP $code", cause)

    /** A stream budget expired; [stage] names the expired phase. */
    class Timeout(val stage: LlmTimeoutStage) : LlmError("LLM timeout: $stage")

    /** The stream failed after a text delta already reached the caller; no retry or fallback ran. */
    class Interrupted(cause: Throwable? = null) : LlmError("LLM stream interrupted", cause)

    /** The provider completed a response with no text and no tool calls. */
    class Empty : LlmError("LLM empty response")

    /** No usable LLM connection is configured. */
    class Refused : LlmError("LLM connection not configured")
}
