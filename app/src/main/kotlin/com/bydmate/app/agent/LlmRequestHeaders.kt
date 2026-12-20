package com.bydmate.app.agent

import com.bydmate.app.BuildConfig
import java.util.UUID

/**
 * Extra HTTP headers one [LlmConnection] needs on a chat-completions request beyond the shared
 * Authorization and OpenRouter attribution headers. Only the OpenCode Go slot sends any; every
 * other slot gets an empty map so its requests stay byte-identical.
 */
object LlmRequestHeaders {
    /** Session header OpenCode Go requires on text requests; the docs' only example value is `ses_...`. */
    const val OPENCODE_GO_SESSION = "x-opencode-session"

    /** Header carrying the app's own User-Agent instead of OkHttp's `okhttp/x` default. */
    const val USER_AGENT = "User-Agent"

    /** Server-side cap on the session header value. */
    internal const val MAX_SESSION_HEADER_LENGTH = 256

    /**
     * Returns the extra headers for [conn] on one request.
     *
     * For `opencode_go` that is `x-opencode-session: ses_<sessionId without hyphens>` (a fresh
     * UUID when [sessionId] is null or blank, capped at [MAX_SESSION_HEADER_LENGTH] characters)
     * and `User-Agent: BYDMate/<version> (Android; voice-assistant)`. The session id is the
     * conversation id on assistant turns and a per-run id on detached turns, so the header
     * follows where the cacheable prefix restarts. The key is never part of the map.
     */
    fun forConnection(conn: LlmConnection, sessionId: String?): Map<String, String> = when (conn.id) {
        LlmConnectionResolver.ID_OPENCODE_GO -> mapOf(
            OPENCODE_GO_SESSION to sessionHeader(sessionId),
            USER_AGENT to userAgent(),
        )
        else -> emptyMap()
    }

    private fun sessionHeader(sessionId: String?): String {
        val raw = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        return ("ses_" + raw.replace("-", "")).take(MAX_SESSION_HEADER_LENGTH)
    }

    /** The app's own User-Agent for OpenCode requests instead of OkHttp's `okhttp/x` default. */
    internal fun userAgent(): String = "BYDMate/${BuildConfig.VERSION_NAME} (Android; voice-assistant)"
}
