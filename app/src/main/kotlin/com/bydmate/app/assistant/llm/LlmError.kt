package com.bydmate.app.assistant.llm

import com.bydmate.app.diagnostics.TraceSanitizer
import org.json.JSONObject

/** Which stream budget expired; see [LlmError.Timeout]. */
enum class LlmTimeoutStage { FirstByte, Idle, Total }

/**
 * Typed transport failure of [LlmClient.stream]. Callers map the variant to a localized
 * failure phrase and decide the history commit from the turn rules.
 */
sealed class LlmError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** The request produced no usable HTTP response (DNS, connect or socket failure). */
    class Network(cause: Throwable? = null) : LlmError("LLM network failure", cause)

    /** The provider answered with a non-2xx status [code]; [body] is redacted and truncated. */
    class Http(
        val code: Int,
        cause: Throwable? = null,
        body: String? = null,
    ) : LlmError("LLM HTTP $code", cause) {
        /**
         * Provider response body for diagnostics, or null when no body was read. A JSON body is
         * reduced to its error message fields (see [errorFields]). Secrets are
         * redacted and personal data is masked by [TraceSanitizer.maskPersonalData] (INV-311:
         * phone numbers, coordinates, links); whitespace is collapsed and the length is capped
         * at [MAX_BODY_CHARS].
         */
        val body: String? = redactAndTruncate(body)

        companion object {
            /** Maximum characters of the provider error body kept for diagnostics. */
            const val MAX_BODY_CHARS: Int = 240

            private const val BODY_TRUNCATED_SUFFIX = "..."
            private val WHITESPACE = Regex("\\s+")
            private val BEARER = Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+")
            private val SECRET_KEY = Regex("(?i)(sk-[A-Za-z0-9_-]{4,})")
            private val SECRET_FIELD =
                Regex("(?i)((?:api[_-]?key|authorization|access[_-]?token|refresh[_-]?token|secret)[\"']?\\s*[:=]\\s*[\"']?)[^\"',}\\s]+")

            private fun redactAndTruncate(raw: String?): String? {
                if (raw == null) return null
                val oneLine = bodyText(raw).orEmpty().replace(WHITESPACE, " ").trim()
                if (oneLine.isEmpty()) return null
                val withoutSecrets = oneLine
                    .replace(BEARER, "$1<redacted>")
                    .replace(SECRET_KEY, "<redacted>")
                    .replace(SECRET_FIELD, "$1<redacted>")
                val redacted = TraceSanitizer.maskPersonalData(withoutSecrets)
                if (redacted.length <= MAX_BODY_CHARS) return redacted
                return redacted.take((MAX_BODY_CHARS - BODY_TRUNCATED_SUFFIX.length).coerceAtLeast(0)).trimEnd() +
                    BODY_TRUNCATED_SUFFIX
            }

            /**
             * The text of [raw] worth keeping: the raw text when it is not a JSON object, else only
             * the provider's own error fields (see [errorFields]), or null when it has none, so
             * prompt text a provider echoes elsewhere in the body is never kept.
             */
            private fun bodyText(raw: String): String? {
                val json = runCatching { JSONObject(raw) }.getOrNull() ?: return raw
                return errorFields(json)
            }

            /**
             * `error.message`, `error.metadata.raw` and `error.metadata.provider_name` of [json]
             * joined by spaces (a string `error` is kept as is); null when none is present.
             */
            private fun errorFields(json: JSONObject): String? {
                val error = json.opt("error")
                if (error is String) return error
                if (error !is JSONObject) return null
                val metadata = error.optJSONObject("metadata")
                val fields = listOf(
                    error.stringOrEmpty("message"),
                    metadata?.stringOrEmpty("raw").orEmpty(),
                    metadata?.stringOrEmpty("provider_name").orEmpty(),
                )
                return fields.filter { it.isNotBlank() }.joinToString(" ").ifBlank { null }
            }

            private fun JSONObject.stringOrEmpty(key: String): String =
                if (isNull(key)) "" else opt(key).toString()
        }
    }

    /** A stream budget expired; [stage] names the expired phase. */
    class Timeout(val stage: LlmTimeoutStage) : LlmError("LLM timeout: $stage")

    /** The stream failed after a text delta already reached the caller; no retry or fallback ran. */
    class Interrupted(cause: Throwable? = null) : LlmError("LLM stream interrupted", cause)

    /** The provider completed a response with no text and no tool calls. */
    class Empty : LlmError("LLM empty response")

    /** No usable LLM connection is configured. */
    class Refused : LlmError("LLM connection not configured")
}
