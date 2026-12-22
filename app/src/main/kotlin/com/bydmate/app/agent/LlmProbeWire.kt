package com.bydmate.app.agent

import com.bydmate.app.data.remote.CHAT_COMPLETIONS_PATH
import com.bydmate.app.data.remote.chatCompletionsBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Relative wire paths and minimal non-streaming probe payloads per [LlmWireProtocol]. Kept in
 * the agent layer so the connection probe and the assistant wire codecs share one definition
 * without the agent depending on `assistant.llm`. The chat-completions branches exist for
 * exhaustiveness and tests: production probes for that protocol keep the legacy `chatRaw` path.
 */
internal object LlmProbeWire {
    private const val PROBE_MAX_TOKENS = 512
    private const val PROBE_MAX_TOKENS_MESSAGES = 1024

    /** Path relative to the protocol base URL; [stream] only changes the Gemini endpoint. */
    fun path(protocol: LlmWireProtocol, model: String, stream: Boolean): String = when (protocol) {
        LlmWireProtocol.CHAT_COMPLETIONS -> CHAT_COMPLETIONS_PATH
        LlmWireProtocol.RESPONSES -> "responses"
        LlmWireProtocol.MESSAGES -> "messages"
        LlmWireProtocol.GENERATE_CONTENT -> if (stream) {
            "models/$model:streamGenerateContent?alt=sse"
        } else {
            "models/$model:generateContent"
        }
    }

    /** Minimal non-streaming probe body: one user turn, small output budget, no tools or extras. */
    fun probePayload(conn: LlmConnection, prompt: String): JSONObject = when (conn.protocol) {
        LlmWireProtocol.CHAT_COMPLETIONS -> chatCompletionsBody(
            modelId = conn.model,
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", prompt)),
            tools = null,
            stream = false,
            extras = null,
        )

        LlmWireProtocol.RESPONSES -> JSONObject()
            .put("model", conn.model)
            .put("input", prompt)
            .put("max_output_tokens", PROBE_MAX_TOKENS)
            .put("store", false)

        LlmWireProtocol.MESSAGES -> JSONObject()
            .put("model", conn.model)
            .put("max_tokens", PROBE_MAX_TOKENS_MESSAGES)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))

        LlmWireProtocol.GENERATE_CONTENT -> JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", prompt))),
                ),
            )
            .put("generationConfig", JSONObject().put("maxOutputTokens", PROBE_MAX_TOKENS))
    }

    /** True when a non-streaming probe response body carries the protocol's success shape. */
    fun isProbeResponseValid(protocol: LlmWireProtocol, body: String): Boolean {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return false
        return when (protocol) {
            LlmWireProtocol.CHAT_COMPLETIONS ->
                root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") != null

            LlmWireProtocol.RESPONSES ->
                root.optString("status") != "failed" &&
                    root.optJSONObject("error") == null &&
                    (root.has("output") || root.has("id"))

            LlmWireProtocol.MESSAGES ->
                root.optJSONArray("content") != null || root.optString("type") == "message"

            LlmWireProtocol.GENERATE_CONTENT ->
                root.optJSONArray("candidates") != null || root.has("promptFeedback")
        }
    }
}
