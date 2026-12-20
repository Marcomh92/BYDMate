package com.bydmate.app.assistant.llm

import android.util.Log
import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "LlmWire"
private val MESSAGE_STANDARD_KEYS = setOf("role", "content", "tool_calls")
private val CALL_STANDARD_KEYS = setOf("id", "type", "function")

/** Assistant response parsed from the raw wire message. */
internal data class ParsedResponse(
    val content: String?,
    val toolCalls: List<LlmToolCall>,
    val metadata: LlmProviderMetadata?,
    val upstream: String? = null,
)

/** Request and response codec of [OpenAiCompatLlmClient] in OpenAI wire vocabulary. */
internal object LlmWire {
    private val RESERVED_EXTRA_KEYS = listOf(
        "model", "messages", "tools", "stream", "tool_choice", "session_id", "temperature", "max_tokens",
    )

    /** Serializes [tools] into the OpenAI `tools[]` array in the given order. */
    fun wireTools(tools: List<LlmTool>): JSONArray {
        val wire = JSONArray()
        tools.forEach { tool ->
            wire.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", tool.name)
                            .put("description", tool.description)
                            .put("parameters", tool.parameters),
                    ),
            )
        }
        return wire
    }

    /**
     * Encodes [messages] for [route]. Provider metadata is echoed only when it was produced
     * for the same route, and once [upstream] names the upstream that answered the previous
     * round, only for that same upstream too. A null [upstream] (the first round of a turn or
     * a route that reports none) does not prove a different upstream, so metadata stored for
     * the same route is replayed; a fallback route or a later round on another upstream never
     * receives foreign metadata. With [replayMetadata] false (the second HTTP 400 recovery
     * rung) no replayed metadata is sent at all. With [cacheStaticPrefix] the first system
     * message carries the ephemeral cache breakpoint. After an assistant message with tool
     * calls, the contiguous tool results are emitted in call order, one per `tool_call_id`
     * (all calls first, then all results).
     */
    fun wireMessages(
        messages: List<LlmMessage>,
        route: LlmRoute,
        cacheStaticPrefix: Boolean,
        upstream: String? = null,
        replayMetadata: Boolean = true,
    ): JSONArray {
        val wire = JSONArray()
        var breakpointLeft = cacheStaticPrefix
        var index = 0
        while (index < messages.size) {
            val message = messages[index]
            index++
            when (message) {
                is LlmMessage.System -> {
                    wire.put(systemMessage(message.content, breakpointLeft))
                    breakpointLeft = false
                }
                is LlmMessage.User -> {
                    wire.put(JSONObject().put("role", "user").put("content", message.content))
                }
                is LlmMessage.Tool -> {
                    wire.put(wireTool(message))
                }
                is LlmMessage.Assistant -> {
                    wire.put(wireAssistant(message, route, upstream, replayMetadata))
                    val batch = mutableListOf<LlmMessage.Tool>()
                    var next = messages.getOrNull(index)
                    while (next is LlmMessage.Tool) {
                        batch += next
                        index++
                        next = messages.getOrNull(index)
                    }
                    emitToolBatch(wire, message, batch)
                }
            }
        }
        return wire
    }

    /**
     * Provider extras for [conn]: reasoning effort plus streaming usage where the slot supports
     * them; custom connections send their own extra JSON. OpenCode Go sends only
     * `stream_options.include_usage` — no `reasoning_effort` (acceptance on the chat route is
     * undocumented) and no `cache_control` (the cache is keyed by the session header). On
     * OpenRouter [withTools] omits `reasoning.exclude` so `reasoning_details` stays in the
     * response and can be echoed back with the tool call (Section 4.4). `provider.sort` is not
     * sent: sticky routing relies on `session_id` instead of alternating upstreams.
     */
    fun providerExtras(conn: LlmConnection, effort: String, withTools: Boolean): JSONObject? = when (conn.id) {
        LlmConnectionResolver.ID_OPENROUTER -> JSONObject()
            .put(
                "reasoning",
                JSONObject().put("effort", effort).also { reasoning ->
                    if (!withTools) reasoning.put("exclude", true)
                },
            )
            .put("stream_options", JSONObject().put("include_usage", true))
        LlmConnectionResolver.ID_GOOGLE -> JSONObject()
            .put("reasoning_effort", effort)
            .put("stream_options", JSONObject().put("include_usage", true))
        LlmConnectionResolver.ID_CUSTOM -> parseExtraJson(conn.extraJson)
        // OpenCode Go: usage in the stream only; no reasoning_effort (acceptance is undocumented)
        // and no cache_control (the cache is keyed by the session header).
        LlmConnectionResolver.ID_OPENCODE_GO -> JSONObject()
            .put("stream_options", JSONObject().put("include_usage", true))
        else -> null
    }

    /** Reads usage including the cached prompt share (`prompt_tokens_details.cached_tokens`). */
    fun parseUsage(raw: JSONObject): LlmUsage = LlmUsage(
        promptTokens = raw.optInt("prompt_tokens"),
        completionTokens = raw.optInt("completion_tokens"),
        cachedTokens = raw.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens") ?: 0,
    )

    /**
     * Reads the raw assistant [message] of the shared transport into tool calls and
     * route-tagged metadata. Unknown provider fields are kept verbatim; the standard fields
     * (`role`, `content`, `tool_calls`; per call `id`, `type`, `function`) are excluded.
     */
    fun parseRawResponse(message: JSONObject, route: LlmRoute, upstream: String? = null): ParsedResponse {
        val normalizedUpstream = upstream?.trim()?.takeIf { it.isNotEmpty() }
        val toolCalls = mutableListOf<LlmToolCall>()
        val toolCallFields = LinkedHashMap<String, JSONObject>()
        val wireCalls = message.optJSONArray("tool_calls")
        if (wireCalls != null) {
            for (index in 0 until wireCalls.length()) {
                val call = wireCalls.optJSONObject(index) ?: continue
                val function = call.optJSONObject("function")
                val rawId = if (call.isNull("id")) "" else call.optString("id")
                val id = rawId.ifBlank { "call_$index" }
                val name = if (function == null || function.isNull("name")) "" else function.optString("name")
                val arguments = if (function == null || function.isNull("arguments")) {
                    "{}"
                } else {
                    function.optString("arguments")
                }
                toolCalls += LlmToolCall(id = id, name = name, arguments = arguments)
                val extra = extraFields(call, CALL_STANDARD_KEYS)
                if (extra.length() > 0) toolCallFields[id] = extra
            }
        }
        val messageFields = extraFields(message, MESSAGE_STANDARD_KEYS)
        val metadata = if (messageFields.length() > 0 || toolCallFields.isNotEmpty()) {
            LlmProviderMetadata(
                route = route,
                messageFields = messageFields.takeIf { it.length() > 0 },
                toolCallFields = toolCallFields,
                upstream = normalizedUpstream,
            )
        } else {
            null
        }
        val content = if (message.isNull("content")) null else message.optString("content")
        return ParsedResponse(content, toolCalls, metadata, normalizedUpstream)
    }

    /**
     * User-typed extra request fields; anything but a JSON object is ignored (the field is
     * edited by hand, so a half-typed value must not break the turn). Ignored values and
     * stripped reserved keys are logged so typos and override attempts stay diagnosable.
     */
    private fun parseExtraJson(raw: String): JSONObject? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val extra = runCatching { JSONObject(text) }.getOrNull()
        if (extra == null) {
            Log.w(TAG, "custom extra params ignored: not a JSON object")
            return null
        }
        val stripped = RESERVED_EXTRA_KEYS.filter { extra.has(it) }
        if (stripped.isNotEmpty()) Log.w(TAG, "custom extra params ignored reserved keys: $stripped")
        RESERVED_EXTRA_KEYS.forEach { extra.remove(it) }
        return extra
    }
}

/** Copies the provider's unknown fields from [source] except [standardKeys]. */
private fun extraFields(source: JSONObject, standardKeys: Set<String>): JSONObject {
    val extra = JSONObject()
    for (key in source.keys()) {
        if (key in standardKeys) continue
        val value = source.get(key)
        if (value != JSONObject.NULL) extra.put(key, value)
    }
    return extra
}

/** Copies [extra] onto [target], skipping [standardKeys] that the codec writes itself. */
private fun copyExtraFields(target: JSONObject, extra: JSONObject?, standardKeys: Set<String>) {
    if (extra == null) return
    for (key in extra.keys()) {
        if (key in standardKeys) continue
        target.put(key, extra.get(key))
    }
}

private fun wireTool(message: LlmMessage.Tool): JSONObject = JSONObject()
    .put("role", "tool")
    .put("tool_call_id", message.toolCallId)
    .put("content", message.content)

/**
 * Assistant message in wire shape; provider fields are echoed only when the metadata belongs
 * to the same [route] and, for a request with a known [upstream], the same upstream, and
 * [replayMetadata] is true. A null [upstream] (first round of a turn) keeps same-route
 * metadata rather than dropping it as foreign.
 */
private fun wireAssistant(
    message: LlmMessage.Assistant,
    route: LlmRoute,
    upstream: String?,
    replayMetadata: Boolean,
): JSONObject {
    val metadata = if (replayMetadata) {
        message.metadata?.takeIf { it.route == route && (upstream == null || it.upstream == upstream) }
    } else {
        null
    }
    val callFields = metadata?.toolCallFields.orEmpty()
    val wire = JSONObject()
    wire.put("role", "assistant")
    wire.put("content", message.content ?: JSONObject.NULL)
    if (message.toolCalls.isNotEmpty()) {
        val calls = JSONArray()
        message.toolCalls.forEach { call ->
            val wireCall = JSONObject()
            wireCall.put("id", call.id)
            wireCall.put("type", "function")
            wireCall.put("function", JSONObject().put("name", call.name).put("arguments", call.arguments))
            copyExtraFields(wireCall, callFields[call.id], CALL_STANDARD_KEYS)
            calls.put(wireCall)
        }
        wire.put("tool_calls", calls)
    }
    copyExtraFields(wire, metadata?.messageFields, MESSAGE_STANDARD_KEYS)
    return wire
}

/**
 * Emits the tool results that follow [assistant]: one message per tool call id in call
 * order (duplicate results for one id collapse to the first). Results whose id is not a
 * call of [assistant] follow in input order so no message is silently lost.
 */
private fun emitToolBatch(wire: JSONArray, assistant: LlmMessage.Assistant, tools: List<LlmMessage.Tool>) {
    if (tools.isEmpty()) return
    if (assistant.toolCalls.isEmpty()) {
        tools.forEach { tool -> wire.put(wireTool(tool)) }
        return
    }
    val byId = LinkedHashMap<String, LlmMessage.Tool>()
    tools.forEach { tool ->
        if (tool.toolCallId !in byId) byId[tool.toolCallId] = tool
    }
    assistant.toolCalls.forEach { call ->
        val result = byId.remove(call.id)
        if (result != null) wire.put(wireTool(result))
    }
    byId.values.forEach { result -> wire.put(wireTool(result)) }
}

/** System message: a plain string, or one text part carrying the cache breakpoint. */
private fun systemMessage(content: String, withBreakpoint: Boolean): JSONObject = JSONObject()
    .put("role", "system")
    .put("content", systemContent(content, withBreakpoint))

private fun systemContent(content: String, withBreakpoint: Boolean): Any =
    if (!withBreakpoint) {
        content
    } else {
        JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", content)
                .put("cache_control", JSONObject().put("type", "ephemeral")),
        )
    }
