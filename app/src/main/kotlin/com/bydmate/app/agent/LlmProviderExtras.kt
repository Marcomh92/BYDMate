package com.bydmate.app.agent

import android.util.Log
import org.json.JSONObject

/**
 * Provider-specific request extras for the surviving one-shot OpenAI-compatible calls (the
 * one-shot web-search completion and the custom-connection extras validation).
 */
internal object LlmProviderExtras {
    private const val TAG = "LlmProviderExtras"
    private val RESERVED_EXTRA_KEYS = listOf("model", "messages", "tools", "stream")

    /**
     * Provider-specific payload fields that cut latency: reasoning off where the provider
     * supports switching it off, usage stats in the stream to check prompt caching in the
     * field. A custom endpoint speaks an unknown dialect — it sends only what the user
     * typed into the extra-parameters field (#167).
     */
    fun providerExtras(conn: LlmConnection, streaming: Boolean): JSONObject? = when (conn.id) {
        // "none" is rejected by models with mandatory reasoning (Gemini 3 Flash), "minimal" is not.
        LlmConnectionResolver.ID_OPENROUTER -> JSONObject()
            .put("reasoning", JSONObject().put("effort", "minimal").put("exclude", true))
            // Route to the fastest provider serving the model: the driver waits for the
            // first spoken word, and providers of the same model differ by seconds.
            .put("provider", JSONObject().put("sort", "latency"))
            // stream_options is only legal alongside stream=true; a non-streaming request
            // carrying it is rejected as an invalid request by OpenAI-compatible endpoints.
            .also { if (streaming) it.put("stream_options", JSONObject().put("include_usage", true)) }
        LlmConnectionResolver.ID_GOOGLE -> JSONObject()
            .put("reasoning_effort", "minimal")
            .also { if (streaming) it.put("stream_options", JSONObject().put("include_usage", true)) }
        LlmConnectionResolver.ID_CUSTOM -> parseExtraJson(conn.extraJson).also {
            if (it == null && conn.extraJson.isNotBlank()) Log.w(TAG, "custom extra params ignored: not a JSON object")
        }
        else -> null
    }

    /**
     * User-typed extra request fields; anything but a JSON object is ignored (the field is
     * edited by hand, so a half-typed value must not break the turn).
     */
    @Suppress("SwallowedException") // an invalid JSON object is reported as invalid input by the caller
    fun parseExtraJson(raw: String): JSONObject? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        return try {
            // Extras are merged last in buildPayload, so the core request fields must
            // stay ours — a typo like {"model": ...} would silently reroute the turn.
            JSONObject(text).also { obj -> RESERVED_EXTRA_KEYS.forEach { obj.remove(it) } }
        } catch (e: org.json.JSONException) {
            null
        }
    }
}
