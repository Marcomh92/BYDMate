package com.bydmate.app.voice.online

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

/** How much of a failed reply the driver heard, and what covered the rest. */
enum class OnlineTtsFailureOutcome {
    /** Nothing was heard; the reply went to the local voice instead. */
    LOCAL,

    /** Nothing was heard and the reply stayed silent (no local voice available). */
    SILENT,

    /** Audio was already heard when the failure hit: the remainder was aborted and stays
     *  silent (no local fallback after heard online audio). */
    PARTIAL,
}

/**
 * One reply the online voice failed to speak: [cause] is what the backend threw (or the
 * timeout), [outcome] says whether the reply went to the local voice, stayed silent, or was cut
 * short after audio had already been heard.
 */
class OnlineTtsFailure(
    val backendId: String,
    val cause: Throwable?,
    val outcome: OnlineTtsFailureOutcome,
) {
    /** True when the reply went to the local voice instead ([outcome] is [OnlineTtsFailureOutcome.LOCAL]). */
    val spokenOffline: Boolean get() = outcome == OnlineTtsFailureOutcome.LOCAL

    /** Convenience for callers that only distinguish local fallback from a silent reply. */
    constructor(backendId: String, cause: Throwable?, spokenOffline: Boolean) : this(
        backendId,
        cause,
        if (spokenOffline) OnlineTtsFailureOutcome.LOCAL else OnlineTtsFailureOutcome.SILENT,
    )
}

/** Why a Google API rejected the project/key setup (HTTP 401/403), each fixable only by the user. */
enum class GoogleSetupReason(val code: String) {
    SERVICE_DISABLED("SERVICE_DISABLED"),
    BILLING_DISABLED("BILLING_DISABLED"),
    API_KEY_SERVICE_BLOCKED("API_KEY_SERVICE_BLOCKED"),
    ACCESS_TOKEN_TYPE_UNSUPPORTED("ACCESS_TOKEN_TYPE_UNSUPPORTED"),
    ;

    companion object {
        /**
         * Maps a Google error body to its setup reason, or null when [httpCode] is not 401/403 or
         * the body names none. A 401 "API keys are not supported" answer maps to
         * [ACCESS_TOKEN_TYPE_UNSUPPORTED]; any `API_KEY_*_BLOCKED` restriction (service, referrer,
         * IP, Android app) maps to [API_KEY_SERVICE_BLOCKED]. Otherwise `error.details[].reason`
         * wins; a plain-text or malformed body falls back to a substring match on the reason codes.
         */
        fun fromErrorBody(httpCode: Int, body: String): GoogleSetupReason? {
            if (httpCode != HTTP_UNAUTHORIZED && httpCode != HTTP_FORBIDDEN) return null
            if (isApiKeyRejected(httpCode, body)) return ACCESS_TOKEN_TYPE_UNSUPPORTED
            val reasons = detailReasons(body)
            if (reasons.any(KEY_BLOCKED::matches) || KEY_BLOCKED.containsMatchIn(body)) return API_KEY_SERVICE_BLOCKED
            val fromDetails = reasons.firstNotNullOfOrNull { reason -> entries.find { it.code == reason } }
            return fromDetails ?: entries.find { body.contains(it.code) }
        }

        /** Cloud Text-to-Speech answers an API key with 401 CREDENTIALS_MISSING "API keys are not supported". */
        private fun isApiKeyRejected(httpCode: Int, body: String): Boolean =
            httpCode == HTTP_UNAUTHORIZED &&
                CREDENTIALS_MISSING in detailReasons(body) &&
                body.contains(API_KEYS_NOT_SUPPORTED)

        private fun detailReasons(body: String): List<String> = try {
            val details = JSONObject(body).optJSONObject("error")?.optJSONArray("details")
            List(details?.length() ?: 0) { details?.optJSONObject(it)?.optString("reason").orEmpty() }
        } catch (_: JSONException) {
            emptyList()
        }

        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val CREDENTIALS_MISSING = "CREDENTIALS_MISSING"
        private const val API_KEYS_NOT_SUPPORTED = "API keys are not supported"
        private val KEY_BLOCKED = Regex("API_KEY_[A-Z_]+_BLOCKED")
    }
}

/** A Google API refused the request because of how the key's project is set up; the message
 *  carries only the status and reason code, never key material. */
class GoogleSetupException(val reason: GoogleSetupReason, httpCode: Int) :
    IOException("Google setup problem: ${reason.code} (HTTP $httpCode)")

enum class OnlineTtsFailureKind {
    DATA_POLICY,
    GOOGLE_API_DISABLED,
    GOOGLE_BILLING_DISABLED,
    GOOGLE_KEY_RESTRICTED,
    GOOGLE_KEY_TYPE_UNSUPPORTED,
    OTHER,
}

/** DATA_POLICY: OpenRouter refused the request by the account's privacy settings (guardrail /
 *  data policy), something only the user can change; GOOGLE_*: a [GoogleSetupException] (one kind
 *  per [GoogleSetupReason]); everything else is OTHER. */
fun OnlineTtsFailure.kind(): OnlineTtsFailureKind {
    val setup = generateSequence(cause) { it.cause }.filterIsInstance<GoogleSetupException>().firstOrNull()
    if (setup != null) return setup.reason.toFailureKind()
    val message = cause?.message.orEmpty()
    return if (message.contains("data policy", ignoreCase = true) || message.contains("guardrail", ignoreCase = true)) {
        OnlineTtsFailureKind.DATA_POLICY
    } else {
        OnlineTtsFailureKind.OTHER
    }
}

private fun GoogleSetupReason.toFailureKind(): OnlineTtsFailureKind = when (this) {
    GoogleSetupReason.SERVICE_DISABLED -> OnlineTtsFailureKind.GOOGLE_API_DISABLED
    GoogleSetupReason.BILLING_DISABLED -> OnlineTtsFailureKind.GOOGLE_BILLING_DISABLED
    GoogleSetupReason.API_KEY_SERVICE_BLOCKED -> OnlineTtsFailureKind.GOOGLE_KEY_RESTRICTED
    GoogleSetupReason.ACCESS_TOKEN_TYPE_UNSUPPORTED -> OnlineTtsFailureKind.GOOGLE_KEY_TYPE_UNSUPPORTED
}

/**
 * Shows a failure to the driver once per (backendId, kind) for the life of the object. [show]
 * receives the classified kind and the [OnlineTtsFailureOutcome] so the caller can pick the
 * wording for local fallback, silence, or a partial reply cut after heard audio. The dedupe key
 * stays (backendId, kind): a later failure of an already-shown kind is recorded in
 * [LastOnlineTtsFailure] but not shown again, whatever its outcome.
 */
class OnlineTtsFailureNotifier(private val show: (OnlineTtsFailureKind, OnlineTtsFailureOutcome) -> Unit) {
    private val shown = mutableSetOf<Pair<String, OnlineTtsFailureKind>>()

    fun onFailure(failure: OnlineTtsFailure) {
        LastOnlineTtsFailure.record(failure)
        val kind = failure.kind()
        val first = synchronized(shown) { shown.add(failure.backendId to kind) }
        if (first) show(kind, failure.outcome)
    }
}

/** Process-wide record of the most recent online voice failure, for the diagnostic dump. Holds
 *  the backend id, a reason label and the outcome only; never the exception message or key
 *  material. */
object LastOnlineTtsFailure {
    @Volatile private var line: String? = null
    @Volatile private var recordedAtMillis: Long? = null

    internal fun record(failure: OnlineTtsFailure) {
        val cause = failure.cause
        val setup = generateSequence(cause) { it.cause }.filterIsInstance<GoogleSetupException>().firstOrNull()
        val reason = setup?.reason?.code ?: cause?.javaClass?.simpleName ?: "unknown"
        line = "backend=${failure.backendId} reason=$reason spoken_offline=${failure.spokenOffline} " +
            "outcome=${failure.outcome.name.lowercase()}"
        recordedAtMillis = System.currentTimeMillis()
    }

    /** The last failure as `backend=... reason=... spoken_offline=... outcome=...`, or null when
     *  none occurred. */
    fun describe(): String? = line

    /** Wall-clock epoch milliseconds of the failure [describe] reports, or null when none occurred. */
    fun recordedAtMillis(): Long? = recordedAtMillis

    /** Forgets the recorded failure; the record is process-wide, so tests call this between cases. */
    internal fun resetForTest() {
        line = null
        recordedAtMillis = null
    }
}

/** Whether [cause] or any of its causes is a [GoogleSetupException]: only the user can fix it, so retrying is futile. */
fun hasGoogleSetupCause(cause: Throwable?): Boolean =
    generateSequence(cause) { it.cause }.any { it is GoogleSetupException }
