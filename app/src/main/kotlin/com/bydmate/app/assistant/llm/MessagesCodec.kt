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
 * Anthropic Messages wire (`POST /messages`), used by OpenCode Go's Messages-native models
 * (Claude, Qwen, MiniMax-M3). Request body: joined `system` string, alternating user/assistant
 * turns with `tool_result` / `tool_use` blocks, `input_schema` tools, `max_tokens` (required),
 * `temperature` 0.2 and `stream`. Consecutive same-role turns are merged into one message
 * because the Messages API expects alternating roles around tool results.
 *
 * Metadata: `thinking` / `redacted_thinking` blocks are kept under [KEY_THINKING] in
 * [LlmProviderMetadata.messageFields] and echoed verbatim before text and tool_use blocks,
 * gated by the shared route/upstream rule.
 */
@Suppress("TooManyFunctions") // one builder per request section plus the small block helpers
internal object MessagesCodec : LlmWireCodec {
    private const val MAX_TOKENS = 1024
    private const val TEMPERATURE = 0.2
    internal const val KEY_THINKING = "_messages_thinking"

    override fun path(conn: LlmConnection, model: String, stream: Boolean): String =
        LlmProbeWire.path(LlmWireProtocol.MESSAGES, model, stream)

    override fun payload(input: WireRoundInput, stream: Boolean): JSONObject {
        val request = input.request
        val hasTools = request.tools.isNotEmpty()
        val system = request.messages
            .filterIsInstance<LlmMessage.System>()
            .map { it.content }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        val body = JSONObject()
            .put("model", input.conn.model)
            .put("max_tokens", MAX_TOKENS)
            .put("temperature", TEMPERATURE)
            .put("stream", stream)
        if (system.isNotEmpty()) body.put("system", system)
        body.put("messages", wireMessages(input))
        if (hasTools) {
            body.put("tools", wireTools(request.tools))
            if (input.options.toolChoice) {
                body.put("tool_choice", JSONObject().put("type", request.toolChoice.wire))
            }
        }
        return body
    }

    override fun hasExtras(conn: LlmConnection, effort: String, withTools: Boolean): Boolean = false

    override fun streamSink(route: LlmRoute): WireStreamSink<WireRoundResult> = MessagesSink(route)

    private fun wireTools(tools: List<LlmTool>): JSONArray {
        val wire = JSONArray()
        tools.forEach { tool ->
            wire.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("input_schema", copyJsonObject(tool.parameters)),
            )
        }
        return wire
    }

    private fun wireMessages(input: WireRoundInput): JSONArray {
        val turns = TurnList()
        input.request.messages.forEach { message ->
            when (message) {
                is LlmMessage.System -> Unit // sent as system string
                is LlmMessage.User -> if (message.content.isNotBlank()) {
                    turns.add("user", JSONArray().put(textBlock(message.content)))
                }
                is LlmMessage.Tool -> turns.add("user", JSONArray().put(toolResultBlock(message)))
                is LlmMessage.Assistant -> {
                    val blocks = assistantBlocks(input, message)
                    if (blocks != null) turns.add("assistant", blocks)
                }
            }
        }
        return turns.toJson()
    }

    /** Builds the assistant turn blocks: replayed thinking first, then text, then tool_use. */
    private fun assistantBlocks(input: WireRoundInput, message: LlmMessage.Assistant): JSONArray? {
        val blocks = JSONArray()
        val metadata = replayableMetadata(
            message,
            input.route,
            input.request.preferredUpstream,
            input.options.replayMetadata,
        )
        val thinking = metadata?.messageFields?.optJSONArray(KEY_THINKING)
        if (thinking != null) appendThinkingBlocks(blocks, thinking)
        val text = message.content
        if (!text.isNullOrBlank()) blocks.put(textBlock(text))
        message.toolCalls.forEach { call -> blocks.put(toolUseBlock(call)) }
        return if (blocks.length() > 0) blocks else null
    }

    private fun appendThinkingBlocks(blocks: JSONArray, thinking: JSONArray) {
        for (i in 0 until thinking.length()) {
            val block = thinking.optJSONObject(i)
            if (block != null) blocks.put(copyJsonObject(block))
        }
    }

    private fun textBlock(text: String): JSONObject =
        JSONObject().put("type", "text").put("text", text)

    private fun toolResultBlock(message: LlmMessage.Tool): JSONObject = JSONObject()
        .put("type", "tool_result")
        .put("tool_use_id", message.toolCallId)
        .put("content", message.content)

    private fun toolUseBlock(call: LlmToolCall): JSONObject = JSONObject()
        .put("type", "tool_use")
        .put("id", call.id)
        .put("name", call.name)
        .put("input", parseArguments(call.arguments))

    /** Tool_use `input` must be an object: parse the argument string, falling back to `{}`. */
    private fun parseArguments(raw: String): JSONObject = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }

    /** Maps Anthropic stop reasons onto the chat-completions vocabulary the app understands. */
    internal fun mapStopReason(raw: String): String = when (raw) {
        "max_tokens" -> "length"
        "end_turn", "stop_sequence" -> "stop"
        "tool_use" -> "tool_calls"
        "refusal" -> "content_filter"
        else -> raw
    }
}

/** Accumulates alternating user/assistant turns, merging adjacent same-role blocks into one message. */
private class TurnList {
    private val out = JSONArray()
    private var lastRole: String? = null
    private var lastBlocks: JSONArray? = null

    fun add(role: String, blocks: JSONArray) {
        val previous = lastBlocks
        if (role == lastRole && previous != null) {
            for (i in 0 until blocks.length()) previous.put(blocks.get(i))
        } else {
            out.put(JSONObject().put("role", role).put("content", blocks))
            lastRole = role
            lastBlocks = blocks
        }
    }

    fun toJson(): JSONArray = out
}

/** One Anthropic content block while streaming: text, tool_use JSON fragments or thinking + signature. */
private class BlockState(val index: Int, val type: String) {
    val text = StringBuilder()
    val partialJson = StringBuilder()
    val thinking = StringBuilder()
    val signature = StringBuilder()
    var id: String = ""
    var name: String = ""
    var redactedData: String = ""
}

/**
 * Streams one Messages round from `message_start` through `message_stop`. Text deltas forward
 * live, `tool_use` blocks accumulate `input_json_delta` fragments, `thinking` + signature
 * accumulate for replay, and `message_delta` carries the stop reason and cumulative output
 * tokens.
 */
@Suppress("TooManyFunctions") // one handler per SSE event plus the text, tool and reasoning parsers
private class MessagesSink(private val route: LlmRoute) : WireStreamSink<WireRoundResult> {
    private val blocks = TreeMap<Int, BlockState>()
    private var inputTokens = 0
    private var cacheRead = 0
    private var cacheCreation = 0
    private var outputTokens = 0
    private var sawUsage = false
    private var finishReason: String? = null
    private var terminal = false

    override fun isTerminal(): Boolean = terminal

    override suspend fun onSseEvent(event: String?, data: String, onContentDelta: suspend (String) -> Unit) {
        val chunk = runCatching { JSONObject(data) }.getOrNull() ?: return
        when (event?.takeIf { it.isNotBlank() } ?: chunk.stringField("type")) {
            "message_start" -> handleMessageStart(chunk)
            "content_block_start" -> handleBlockStart(chunk, onContentDelta)
            "content_block_delta" -> handleBlockDelta(chunk, onContentDelta)
            "message_delta" -> handleMessageDelta(chunk)
            "message_stop" -> terminal = true
            "error" -> throwStreamError(chunk)
            else -> Unit // ping, content_block_stop, unknown events
        }
    }

    private fun handleMessageStart(chunk: JSONObject) {
        chunk.optJSONObject("message")?.optJSONObject("usage")?.let { readUsage(it) }
    }

    private suspend fun handleBlockStart(chunk: JSONObject, onContentDelta: suspend (String) -> Unit) {
        val block = chunk.optJSONObject("content_block") ?: return
        val index = chunk.optInt("index", blocks.size)
        val state = BlockState(index, block.stringField("type"))
        applyBlockStart(state, block)
        blocks[index] = state
        if (state.type == "text") {
            val initial = state.text.toString()
            if (initial.isNotEmpty()) onContentDelta(initial)
        }
    }

    private fun applyBlockStart(state: BlockState, block: JSONObject) {
        when (state.type) {
            "text" -> state.text.append(block.stringField("text"))
            "tool_use" -> {
                state.id = block.stringField("id")
                state.name = block.stringField("name")
            }

            "thinking" -> state.thinking.append(block.stringField("thinking"))
            "redacted_thinking" -> state.redactedData = block.stringField("data")
        }
    }

    private suspend fun handleBlockDelta(chunk: JSONObject, onContentDelta: suspend (String) -> Unit) {
        val state = blocks[chunk.optInt("index", -1)] ?: return
        val delta = chunk.optJSONObject("delta") ?: return
        when (delta.stringField("type")) {
            "text_delta" -> appendTextDelta(state, delta.stringField("text"), onContentDelta)
            "input_json_delta" -> state.partialJson.append(delta.stringField("partial_json"))
            "thinking_delta" -> state.thinking.append(delta.stringField("thinking"))
            "signature_delta" -> state.signature.append(delta.stringField("signature"))
        }
    }

    private suspend fun appendTextDelta(
        state: BlockState,
        piece: String,
        onContentDelta: suspend (String) -> Unit,
    ) {
        if (piece.isNotEmpty()) {
            state.text.append(piece)
            onContentDelta(piece)
        }
    }

    private fun handleMessageDelta(chunk: JSONObject) {
        chunk.optJSONObject("delta")?.stringField("stop_reason")?.takeIf { it.isNotBlank() }?.let {
            finishReason = MessagesCodec.mapStopReason(it)
        }
        chunk.optJSONObject("usage")?.let { readUsage(it) }
    }

    private fun throwStreamError(chunk: JSONObject) {
        val message = chunk.optJSONObject("error")?.stringField("message") ?: chunk.stringField("message")
        throw IOException("LLM stream error: ${message.ifBlank { "unknown" }}")
    }

    override suspend fun onCompletion(body: String, onContentDelta: suspend (String) -> Unit): Boolean {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return false
        root.optJSONObject("error")?.let { error ->
            throw IOException("LLM stream error: ${error.stringField("message").ifBlank { "unknown" }}")
        }
        val content = root.optJSONArray("content") ?: return false
        val fullText = StringBuilder()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i)
            if (block != null) blocks[i] = completionBlockState(i, block, fullText)
        }
        if (fullText.isNotEmpty()) onContentDelta(fullText.toString())
        root.stringField("stop_reason").takeIf { it.isNotBlank() }?.let {
            finishReason = MessagesCodec.mapStopReason(it)
        }
        root.optJSONObject("usage")?.let { readUsage(it) }
        return true
    }

    private fun completionBlockState(index: Int, block: JSONObject, fullText: StringBuilder): BlockState {
        val state = BlockState(index, block.stringField("type"))
        when (state.type) {
            "text" -> {
                val value = block.stringField("text")
                state.text.append(value)
                fullText.append(value)
            }

            "tool_use" -> {
                state.id = block.stringField("id")
                state.name = block.stringField("name")
                state.partialJson.append(block.optJSONObject("input")?.toString() ?: "{}")
            }

            "thinking" -> {
                state.thinking.append(block.stringField("thinking"))
                state.signature.append(block.stringField("signature"))
            }

            "redacted_thinking" -> state.redactedData = block.stringField("data")
        }
        return state
    }

    override fun result(): WireRoundResult {
        val text = StringBuilder()
        val toolCalls = mutableListOf<LlmToolCall>()
        val thinking = JSONArray()
        blocks.values.forEach { state ->
            when (state.type) {
                "text" -> text.append(state.text)
                "tool_use" -> toolCalls += LlmToolCall(
                    id = state.id.ifBlank { "call_${state.index}" },
                    name = state.name,
                    arguments = state.partialJson.toString().ifBlank { "{}" },
                )

                "thinking" -> thinking.put(
                    JSONObject()
                        .put("type", "thinking")
                        .put("thinking", state.thinking.toString())
                        .put("signature", state.signature.toString()),
                )

                "redacted_thinking" -> thinking.put(
                    JSONObject().put("type", "redacted_thinking").put("data", state.redactedData),
                )
            }
        }
        val metadata = if (thinking.length() > 0) {
            LlmProviderMetadata(
                route,
                JSONObject().put(MessagesCodec.KEY_THINKING, thinking),
                emptyMap(),
                null,
            )
        } else {
            null
        }
        val usage = if (sawUsage) {
            LlmUsage(
                promptTokens = inputTokens + cacheRead + cacheCreation,
                completionTokens = outputTokens,
                cachedTokens = cacheRead,
            )
        } else {
            null
        }
        return WireRoundResult(
            content = text.toString().takeIf { it.isNotEmpty() },
            toolCalls = toolCalls,
            finishReason = finishReason,
            usage = usage,
            metadata = metadata,
            upstream = null,
        )
    }

    private fun readUsage(raw: JSONObject) {
        sawUsage = true
        if (raw.has("input_tokens") && !raw.isNull("input_tokens")) inputTokens = raw.optInt("input_tokens")
        if (raw.has("output_tokens") && !raw.isNull("output_tokens")) outputTokens = raw.optInt("output_tokens")
        if (raw.has("cache_read_input_tokens") && !raw.isNull("cache_read_input_tokens")) {
            cacheRead = raw.optInt("cache_read_input_tokens")
        }
        if (raw.has("cache_creation_input_tokens") && !raw.isNull("cache_creation_input_tokens")) {
            cacheCreation = raw.optInt("cache_creation_input_tokens")
        }
    }
}
