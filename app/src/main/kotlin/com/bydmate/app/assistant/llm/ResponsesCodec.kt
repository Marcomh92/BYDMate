package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmProbeWire
import com.bydmate.app.agent.LlmWireProtocol
import com.bydmate.app.data.remote.WireStreamSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.TreeMap

/**
 * OpenAI Responses wire (`POST /responses`), used by OpenCode Go's Responses-native models
 * (GPT Luna, Grok, Muse Ember). Request body: `instructions` from joined system blocks, slim
 * input items replayed from history, flat function tools, `store: false`, and
 * `include: ["reasoning.encrypted_content"]` only on the initial extras rung so reasoning can
 * be echoed back on tool rounds. No `temperature`, `stream_options` or `previous_response_id`.
 *
 * Metadata: encrypted reasoning items are kept under [KEY_REASONING] in
 * [LlmProviderMetadata.messageFields] and replayed before the assistant/function_call item
 * they produced, gated by the shared route/upstream rule.
 */
internal object ResponsesCodec : LlmWireCodec {
    private const val MAX_OUTPUT_TOKENS = 2048
    internal const val KEY_REASONING = "_responses_reasoning"

    override fun path(conn: LlmConnection, model: String, stream: Boolean): String =
        LlmProbeWire.path(LlmWireProtocol.RESPONSES, model, stream)

    override fun payload(input: WireRoundInput, stream: Boolean): JSONObject {
        val request = input.request
        val hasTools = request.tools.isNotEmpty()
        val system = request.messages
            .filterIsInstance<LlmMessage.System>()
            .map { it.content }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        val body = JSONObject().put("model", input.conn.model)
        if (system.isNotEmpty()) body.put("instructions", system)
        body.put("input", inputItems(input))
        if (hasTools) body.put("tools", wireTools(request.tools))
        if (hasTools && input.options.toolChoice) body.put("tool_choice", request.toolChoice.wire)
        body.put("max_output_tokens", MAX_OUTPUT_TOKENS)
        body.put("store", false)
        if (stream) body.put("stream", true)
        if (input.options.withExtras) {
            body.put("include", JSONArray().put("reasoning.encrypted_content"))
        }
        return body
    }

    override fun hasExtras(conn: LlmConnection, effort: String, withTools: Boolean): Boolean = true

    override fun streamSink(route: LlmRoute): WireStreamSink<WireRoundResult> = ResponsesSink(route)

    private fun wireTools(tools: List<LlmTool>): JSONArray {
        val wire = JSONArray()
        tools.forEach { tool ->
            wire.put(
                JSONObject()
                    .put("type", "function")
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("parameters", copyJsonObject(tool.parameters))
                    .put("strict", false),
            )
        }
        return wire
    }

    private fun inputItems(input: WireRoundInput): JSONArray {
        val items = JSONArray()
        val request = input.request
        request.messages.forEach { message ->
            when (message) {
                is LlmMessage.System -> Unit // sent as instructions
                is LlmMessage.User -> if (message.content.isNotBlank()) {
                    items.put(JSONObject().put("role", "user").put("content", message.content))
                }

                is LlmMessage.Tool -> items.put(
                    JSONObject()
                        .put("type", "function_call_output")
                        .put("call_id", message.toolCallId)
                        .put("output", message.content),
                )

                is LlmMessage.Assistant -> {
                    appendReasoning(items, message, input)
                    val text = message.content
                    if (!text.isNullOrBlank()) {
                        items.put(
                            JSONObject()
                                .put("role", "assistant")
                                .put(
                                    "content",
                                    JSONArray().put(JSONObject().put("type", "output_text").put("text", text)),
                                ),
                        )
                    }
                    message.toolCalls.forEach { call ->
                        items.put(
                            JSONObject()
                                .put("type", "function_call")
                                .put("call_id", call.id)
                                .put("name", call.name)
                                .put("arguments", call.arguments),
                        )
                    }
                }
            }
        }
        if (items.length() == 0) {
            // Responses rejects an empty input; keep a minimal user turn when every message was blank.
            items.put(JSONObject().put("role", "user").put("content", " "))
        }
        return items
    }

    private fun appendReasoning(items: JSONArray, message: LlmMessage.Assistant, input: WireRoundInput) {
        val metadata = replayableMetadata(
            message,
            input.route,
            input.request.preferredUpstream,
            input.options.replayMetadata,
        )
        val reasoning = metadata?.messageFields?.optJSONArray(KEY_REASONING) ?: return
        for (i in 0 until reasoning.length()) {
            val item = reasoning.optJSONObject(i)
            if (item != null && item.stringField("encrypted_content").isNotBlank()) {
                items.put(copyJsonObject(item))
            }
        }
    }
}

/**
 * Streams one Responses round. SSE event names match the payload `type`; text deltas forward
 * live, output items (message text, function calls, reasoning) are taken from
 * `response.output_item.done` / the terminal `response.output`, and the terminal
 * `response.completed | incomplete | failed` frame carries status, output and usage.
 */
@Suppress("TooManyFunctions") // one handler per SSE event plus the item, tool and reasoning parsers
private class ResponsesSink(private val route: LlmRoute) : WireStreamSink<WireRoundResult> {
    private val text = StringBuilder()
    private val outputItems = TreeMap<Int, JSONObject>()
    private val argumentDeltas = HashMap<String, StringBuilder>()
    private var terminalOutput: JSONArray? = null
    private var finishReason: String? = null
    private var usage: LlmUsage? = null
    private var terminal = false

    override fun isTerminal(): Boolean = terminal

    override suspend fun onSseEvent(event: String?, data: String, onContentDelta: suspend (String) -> Unit) {
        val chunk = runCatching { JSONObject(data) }.getOrNull() ?: return
        val type = event?.takeIf { it.isNotBlank() } ?: chunk.stringField("type")
        when (type) {
            "response.output_text.delta", "response.text.delta" -> onTextDelta(chunk, onContentDelta)
            "response.output_item.added", "response.output_item.done" -> recordItem(type, chunk)
            "response.function_call_arguments.delta" -> recordArgumentDelta(chunk)
            "response.function_call_arguments.done" -> recordArgumentsDone(chunk)
            "response.completed", "response.incomplete" -> finishStream(type, chunk, onContentDelta)
            "response.failed" -> throwFailedResponse(chunk)
            "error" -> throwErrorEvent(chunk)
            else -> Unit // response.created, in_progress, content_part.*, done, [DONE], ...
        }
    }

    private suspend fun onTextDelta(chunk: JSONObject, onContentDelta: suspend (String) -> Unit) {
        val delta = chunk.stringField("delta")
        if (delta.isNotEmpty()) {
            text.append(delta)
            onContentDelta(delta)
        }
    }

    private fun recordItem(type: String, chunk: JSONObject) {
        val item = chunk.optJSONObject("item") ?: return
        val index = itemIndex(type, item, chunk)
        outputItems[index] = copyJsonObject(item)
    }

    /**
     * Uses `output_index` when present; otherwise matches a completed item by id or keeps the
     * sequential index so a gateway that omits the index does not duplicate items.
     */
    private fun itemIndex(type: String, item: JSONObject, chunk: JSONObject): Int {
        val explicit = chunk.optInt("output_index", -1)
        if (explicit >= 0) return explicit
        if (type == "response.output_item.done") {
            matchingIndex(item)?.let { return it }
            return outputItems.keys.lastOrNull() ?: 0
        }
        return outputItems.keys.lastOrNull()?.plus(1) ?: 0
    }

    private fun matchingIndex(item: JSONObject): Int? {
        val id = item.stringField("id")
        if (id.isBlank()) return null
        return outputItems.entries.firstOrNull { it.value.stringField("id") == id }?.key
    }

    private fun recordArgumentDelta(chunk: JSONObject) {
        val itemId = chunk.stringField("item_id")
        if (itemId.isBlank()) return
        argumentDeltas.getOrPut(itemId) { StringBuilder() }.append(chunk.stringField("delta"))
    }

    private fun recordArgumentsDone(chunk: JSONObject) {
        val itemId = chunk.stringField("item_id")
        val args = chunk.stringField("arguments")
        if (itemId.isNotBlank() && args.isNotEmpty()) argumentDeltas[itemId] = StringBuilder(args)
    }

    private suspend fun finishStream(
        type: String,
        chunk: JSONObject,
        onContentDelta: suspend (String) -> Unit,
    ) {
        complete(type, chunk.optJSONObject("response"))
        if (text.isEmpty()) {
            val finalText = itemsText(collectItems())
            if (finalText.isNotEmpty()) {
                text.append(finalText)
                onContentDelta(finalText)
            }
        }
    }

    private fun throwFailedResponse(chunk: JSONObject) {
        val response = chunk.optJSONObject("response") ?: chunk
        val message = response.optJSONObject("error")?.stringField("message")?.takeIf { it.isNotBlank() }
            ?: chunk.stringField("message").ifBlank { "unknown" }
        throw IOException("LLM stream error: $message")
    }

    private fun throwErrorEvent(chunk: JSONObject) {
        val message = chunk.optJSONObject("error")?.stringField("message")?.takeIf { it.isNotBlank() }
            ?: chunk.stringField("message")
        throw IOException("LLM stream error: ${message.ifBlank { "unknown" }}")
    }

    override suspend fun onCompletion(body: String, onContentDelta: suspend (String) -> Unit): Boolean {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return false
        root.optJSONObject("error")?.let { error ->
            throw IOException("LLM stream error: ${error.stringField("message").ifBlank { "unknown" }}")
        }
        val response = root.optJSONObject("response") ?: root
        if (!response.has("output")) return false
        val fullText = itemsText(collectOutput(response.optJSONArray("output")))
        if (fullText.isNotEmpty()) onContentDelta(fullText)
        complete("response.completed", response)
        return true
    }

    private fun complete(eventType: String, response: JSONObject?) {
        terminal = true
        if (response == null) {
            finishReason = finishReason ?: if (eventType == "response.incomplete") "length" else "stop"
            return
        }
        val status = response.stringField("status")
        val incompleteReason = response.optJSONObject("incomplete_details")?.stringField("reason")
        finishReason = if (eventType == "response.incomplete" || status == "incomplete") {
            // An incomplete response without a non-truncation reason (or with an unknown one) is
            // treated as truncated so TurnRunner never executes a partially streamed tool call.
            when (incompleteReason) {
                "content_filter" -> "content_filter"
                else -> "length"
            }
        } else {
            "stop"
        }
        response.optJSONArray("output")?.let { terminalOutput = copyJsonArray(it) }
        response.optJSONObject("usage")?.let { usage = parseUsage(it) }
    }

    private fun collectItems(): List<JSONObject> =
        terminalOutput?.takeIf { it.length() > 0 }?.let(::collectOutput) ?: outputItems.values.toList()

    private fun collectOutput(output: JSONArray?): List<JSONObject> {
        if (output == null) return emptyList()
        val items = mutableListOf<JSONObject>()
        for (i in 0 until output.length()) output.optJSONObject(i)?.let { items += it }
        return items
    }

    private fun itemsText(items: List<JSONObject>): String {
        val builder = StringBuilder()
        items.forEach { item ->
            if (item.stringField("type") == "message") appendMessageText(item, builder)
        }
        return builder.toString()
    }

    private fun appendMessageText(item: JSONObject, out: StringBuilder) {
        val content = item.optJSONArray("content") ?: return
        for (i in 0 until content.length()) {
            val part = content.optJSONObject(i) ?: continue
            val partType = part.stringField("type")
            if (partType == "output_text" || partType == "text") out.append(part.stringField("text"))
        }
    }

    override fun result(): WireRoundResult {
        val items = collectItems()
        val textFromItems = StringBuilder()
        val toolCalls = mutableListOf<LlmToolCall>()
        val reasoning = JSONArray()
        items.forEach { item ->
            when (item.stringField("type")) {
                "message" -> appendMessageText(item, textFromItems)
                "function_call" -> toolCalls += toolCallFrom(item, toolCalls.size)
                "reasoning" -> reasoningFrom(item)?.let { reasoning.put(it) }
            }
        }
        val content = textFromItems.toString().ifEmpty { text.toString() }.takeIf { it.isNotEmpty() }
        val metadata = if (reasoning.length() > 0) {
            LlmProviderMetadata(route, JSONObject().put(ResponsesCodec.KEY_REASONING, reasoning), emptyMap(), null)
        } else {
            null
        }
        return WireRoundResult(
            content = content,
            toolCalls = toolCalls,
            finishReason = finishReason,
            usage = usage,
            metadata = metadata,
            upstream = null,
        )
    }

    private fun toolCallFrom(item: JSONObject, callIndex: Int): LlmToolCall {
        val callId = item.stringField("call_id").ifBlank { item.stringField("id") }.ifBlank { "call_$callIndex" }
        val arguments = item.stringField("arguments").ifBlank {
            argumentDeltas[item.stringField("id")]?.toString().orEmpty().ifBlank { "{}" }
        }
        return LlmToolCall(callId, item.stringField("name"), arguments)
    }

    private fun reasoningFrom(item: JSONObject): JSONObject? {
        val encrypted = item.stringField("encrypted_content")
        if (encrypted.isBlank()) return null
        val out = JSONObject().put("type", "reasoning")
        val id = item.stringField("id")
        if (id.isNotBlank()) out.put("id", id)
        val summary = item.optJSONArray("summary")
        out.put("summary", if (summary != null) copyJsonArray(summary) else JSONArray())
        out.put("encrypted_content", encrypted)
        return out
    }

    private fun parseUsage(raw: JSONObject): LlmUsage = LlmUsage(
        promptTokens = raw.optInt("input_tokens"),
        completionTokens = raw.optInt("output_tokens"),
        cachedTokens = raw.optJSONObject("input_tokens_details")?.optInt("cached_tokens") ?: 0,
    )
}
