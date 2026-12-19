package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.llm.LlmError
import java.util.Locale
import java.util.concurrent.TimeoutException

/**
 * Typed failure keys that name a spoken failure phrase (Section 4.16; Appendix C).
 *
 * A key is the stable identity of a phrase in the per-language voice phrase catalogs; no Russian
 * literal is ever used as a key. The first twelve entries mirror the failure phrases the v1
 * engine carried as Russian constants (`VoiceOverlayText.KNOWN_ERRORS`; P4-U1 re-points that
 * table to these keys), and the remaining entries cover the v2 deadlines and the engine-off
 * gate. The Stage picks the phrase for the driver's language from [key].
 */
enum class AssistantFailure(val key: String) {
    /** No usable LLM connection is configured. */
    NOT_CONFIGURED("not_configured"),

    /** The request produced no usable network response. */
    NO_CONNECTION("no_connection"),

    /** The model completed a round with neither text nor tool calls. */
    EMPTY_REPLY("empty_reply"),

    /** The loop guard ended the turn after repeated identical tool calls. */
    LOOP_DETECTED("loop_detected"),

    /** The round limit ([AssistantBudgets.MAX_ROUNDS]) was reached. */
    TOO_MANY_TOOL_ROUNDS("too_many_tool_rounds"),

    /** The provider rejected the API key (HTTP 401/403). */
    BAD_KEY("bad_key"),

    /** The provider rate-limited the request (HTTP 429). */
    RATE_LIMIT("rate_limit"),

    /** The provider is unavailable or returned a 5xx response. */
    SERVER_UNAVAILABLE("server_unavailable"),

    /** The provider account has no funds (HTTP 402). */
    NO_FUNDS("no_funds"),

    /** The configured model does not exist (HTTP 404). */
    MODEL_NOT_FOUND("model_not_found"),

    /** The provider rejected the request itself (HTTP 400 or another 4xx). */
    BAD_REQUEST("bad_request"),

    /** The stream failed after text reached the caller, or the turn was interrupted. */
    INTERRUPTED("interrupted"),

    /** A stream budget or the model round timed out. */
    TIMEOUT("timeout"),

    /** The turn passed the hard deadline ([AssistantBudgets.HARD_DEADLINE_MS]). */
    HARD_DEADLINE("hard_deadline"),

    /**
     * The smart-assistant switch (`agent_enabled`) is off for the current offline voice language,
     * so the engine runs no turn and sends no request.
     */
    DISABLED("disabled"),

    /** An unexpected exception escaped the turn. */
    INTERNAL_ERROR("internal_error");

    companion object {
        /** Maps a typed transport failure of `assistant/llm` to its failure key. */
        fun fromLlmError(error: LlmError): AssistantFailure = when (error) {
            is LlmError.Refused -> NOT_CONFIGURED
            is LlmError.Network -> NO_CONNECTION
            is LlmError.Empty -> EMPTY_REPLY
            is LlmError.Interrupted -> INTERRUPTED
            is LlmError.Timeout -> TIMEOUT
            is LlmError.Http -> fromHttpCode(error.code)
        }

        /** Maps an HTTP status code returned by the provider to its failure key. */
        fun fromHttpCode(code: Int): AssistantFailure = when {
            code == 400 || code == 413 || code == 422 -> BAD_REQUEST
            code == 401 || code == 403 -> BAD_KEY
            code == 402 -> NO_FUNDS
            code == 404 -> MODEL_NOT_FOUND
            code == 408 || code == 504 -> TIMEOUT
            code == 429 -> RATE_LIMIT
            code in 500..599 -> SERVER_UNAVAILABLE
            code in 400..499 -> BAD_REQUEST
            else -> INTERNAL_ERROR
        }

        /** Maps [error] to a failure key; [LlmError] keeps its typed mapping, a timeout is [TIMEOUT], the rest is [INTERNAL_ERROR]. */
        fun fromThrowable(error: Throwable): AssistantFailure = when (error) {
            is LlmError -> fromLlmError(error)
            is TimeoutException -> TIMEOUT
            else -> INTERNAL_ERROR
        }

        /** Looks up a failure by its wire [key], or returns null for a blank or unknown key. */
        fun fromKey(key: String?): AssistantFailure? {
            val normalized = key?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.key == normalized }
        }
    }
}
