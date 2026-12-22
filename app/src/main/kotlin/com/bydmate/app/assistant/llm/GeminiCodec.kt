package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmProbeWire
import com.bydmate.app.agent.LlmWireProtocol
import com.bydmate.app.data.remote.WireStreamSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Gemini `generateContent` wire (`POST /models/{model}:generateContent` and
 * `:streamGenerateContent?alt=sse`), used by OpenCode Go's Gemini-native model. Request body:
 * `systemInstruction`, `contents` with user/model turns (`text`, `functionCall`,
 * `functionResponse`), `functionDeclarations` tools, `toolConfig` mode and a
 * `generationConfig` with temperature 0.2 and `maxOutputTokens` 2048.
 *
 * Metadata: the raw model `parts` from the response (including `thought` text and
 * `thoughtSignature`) are kept under [KEY_PARTS] in [LlmProviderMetadata.messageFields]
 * and replayed verbatim as that model turn's `parts`, so thought signatures stay on the part
 * that carried them. All model parts of one response form one flat list. A call without a
 * provider `id` gets a synthetic id carrying
 * [SYNTHETIC_ID_PREFIX]; the matching `functionResponse` includes `id` only when the call had
 * a real one.
 */
internal object GeminiCodec : LlmWireCodec {
    private const val MAX_OUTPUT_TOKENS = 2048
    private const val TEMPERATURE = 0.2
    internal const val KEY_PARTS = "_gemini_parts"
    internal const val SYNTHETIC_ID_PREFIX = "call_g"

    override fun path(conn: LlmConnection, model: String, stream: Boolean): String =
        LlmProbeWire.path(LlmWireProtocol.GENERATE_CONTENT, model, stream)

    @Suppress("UNUSED_PARAMETER") // path selects streaming vs non-streaming for Gemini
    override fun payload(input: WireRoundInput, stream: Boolean): JSONObject {
        val request = input.request
        val hasTools = request.tools.isNotEmpty()
        val system = request.messages
            .filterIsInstance<LlmMessage.System>()
            .map { it.content }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        val body = JSONObject()
        if (system.isNotEmpty()) {
            body.put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))),
            )
        }
        body.put("contents", contents(input))
        if (hasTools) {
            body.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", declarations(request.tools))))
            if (input.options.toolChoice) {
                val mode = if (request.toolChoice == LlmToolChoice.None) "NONE" else "AUTO"
                body.put(
                    "toolConfig",
                    JSONObject().put("functionCallingConfig", JSONObject().put("mode", mode)),
                )
            }
        }
        body.put(
            "generationConfig",
            JSONObject().put("temperature", TEMPERATURE).put("maxOutputTokens", MAX_OUTPUT_TOKENS),
        )
        return body
    }

    override fun hasExtras(conn: LlmConnection, effort: String, withTools: Boolean): Boolean = false

    override fun streamSink(route: LlmRoute): WireStreamSink<WireRoundResult> = GeminiSink(route)

    private fun declarations(tools: List<LlmTool>): JSONArray {
        val declarations = JSONArray()
        tools.forEach { tool ->
            declarations.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("parameters", copyJsonObject(tool.parameters)),
            )
        }
        return declarations
    }

    private class CallInfo(val name: String, val hadId: Boolean)

    private fun contents(input: WireRoundInput): JSONArray {
        val turns = GeminiTurnList()
        val calls = LinkedHashMap<String, CallInfo>()
        input.request.messages.forEach { message ->
            when (message) {
                is LlmMessage.System -> Unit // sent as systemInstruction
                is LlmMessage.User -> if (message.content.isNotBlank()) {
                    turns.add("user", JSONArray().put(JSONObject().put("text", message.content)))
                }

                is LlmMessage.Tool -> {
                    val info = calls[message.toolCallId]
                    val functionResponse = JSONObject()
                        .put("name", info?.name ?: message.toolCallId)
                        .put("response", toolResultObject(message.content))
                    if (info?.hadId == true) functionResponse.put("id", message.toolCallId)
                    turns.add("user", JSONArray().put(JSONObject().put("functionResponse", functionResponse)))
                }

                is LlmMessage.Assistant -> {
                    val parts = modelParts(input, message, calls)
                    if (parts.length() > 0) turns.add("model", parts)
                }
            }
        }
        return turns.toJson()
    }

    /** Replays the stored model parts verbatim, or rebuilds them from content and tool calls. */
    private fun modelParts(
        input: WireRoundInput,
        message: LlmMessage.Assistant,
        calls: MutableMap<String, CallInfo>,
    ): JSONArray {
        val parts = JSONArray()
        val metadata = replayableMetadata(
            message,
            input.route,
            input.request.preferredUpstream,
            input.options.replayMetadata,
        )
        val stored = metadata?.messageFields?.optJSONArray(KEY_PARTS)
        if (stored != null && stored.length() > 0) {
            var callCursor = 0
            for (i in 0 until stored.length()) {
                val raw = stored.optJSONObject(i) ?: continue
                val part = copyJsonObject(raw)
                parts.put(part)
                val functionCall = part.optJSONObject("functionCall")
                if (functionCall != null) {
                    recordStoredCall(message, functionCall, callCursor, calls)
                    callCursor++
                }
            }
            return parts
        }
        val text = message.content
        if (!text.isNullOrBlank()) parts.put(JSONObject().put("text", text))
        message.toolCalls.forEachIndexed { index, call ->
            val hadId = !call.id.startsWith(SYNTHETIC_ID_PREFIX)
            val functionCall = JSONObject()
                .put("name", call.name)
                .put("args", parseArguments(call.arguments))
            if (hadId) functionCall.put("id", call.id)
            parts.put(JSONObject().put("functionCall", functionCall))
            calls[call.id] = CallInfo(call.name, hadId)
        }
        return parts
    }

    private fun recordStoredCall(
        message: LlmMessage.Assistant,
        functionCall: JSONObject,
        callCursor: Int,
        calls: MutableMap<String, CallInfo>,
    ) {
        val call = message.toolCalls.getOrNull(callCursor)
        val hadId = functionCall.stringField("id").isNotBlank()
        val callId = call?.id ?: functionCall.stringField("id")
            .ifBlank { "$SYNTHETIC_ID_PREFIX$callCursor" }
        calls[callId] = CallInfo(functionCall.stringField("name"), hadId)
    }

    /** `functionResponse.response` must be a JSON object; wrap non-object tool output as `{"result": ...}`. */
    private fun toolResultObject(content: String): JSONObject {
        val parsed = runCatching { JSONObject(content) }.getOrNull()
        return parsed ?: JSONObject().put("result", content)
    }

    private fun parseArguments(raw: String): JSONObject =
        runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
}

/**
 * Streams (or completes) one Gemini `GenerateContentResponse` flow. Each chunk's candidate
 * parts are appended to text (except `thought: true` parts, which stay in the raw parts for
 * replay), complete `functionCall` parts become tool calls, and the final chunk's
 * `finishReason` + `usageMetadata` close the round.
 */
@Suppress("TooManyFunctions") // one handler per SSE chunk, candidate and part
private class GeminiSink(private val route: LlmRoute) : WireStreamSink<WireRoundResult> {
    private val rawParts = JSONArray()
    private val text = StringBuilder()
    private val toolCalls = mutableListOf<LlmToolCall>()
    private var functionCallCount = 0
    private var finishReason: String? = null
    private var usage: LlmUsage? = null
    private var terminal = false

    override fun isTerminal(): Boolean = terminal

    override suspend fun onSseEvent(event: String?, data: String, onContentDelta: suspend (String) -> Unit) {
        val chunk = runCatching { JSONObject(data) }.getOrNull() ?: return
        process(chunk, onContentDelta, emitText = true)
    }

    override suspend fun onCompletion(body: String, onContentDelta: suspend (String) -> Unit): Boolean {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return false
        val hasPayload = root.has("candidates") || root.has("usageMetadata") || root.has("promptFeedback")
        val isError = root.optJSONObject("error") != null
        if (!hasPayload && !isError) return false
        process(root, onContentDelta, emitText = true)
        terminal = true
        return true
    }

    private suspend fun process(
        chunk: JSONObject,
        onContentDelta: suspend (String) -> Unit,
        emitText: Boolean,
    ) {
        chunk.optJSONObject("error")?.let { error ->
            throw IOException("LLM stream error: ${error.stringField("message").ifBlank { "unknown" }}")
        }
        var sawFinishReason = false
        chunk.optJSONArray("candidates")?.optJSONObject(0)?.let { candidate ->
            sawFinishReason = processCandidate(candidate, onContentDelta, emitText)
        }
        val usageChunk = chunk.optJSONObject("usageMetadata")
        if (usageChunk != null) usage = parseUsage(usageChunk)
        // Gemini may split finishReason and usageMetadata across frames; stop early only when
        // both arrived together, otherwise let stream EOF end the call after any trailing usage.
        if (sawFinishReason && usageChunk != null) terminal = true
    }

    private suspend fun processCandidate(
        candidate: JSONObject,
        onContentDelta: suspend (String) -> Unit,
        emitText: Boolean,
    ): Boolean {
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
        if (parts != null) processParts(parts, onContentDelta, emitText)
        val reason = candidate.stringField("finishReason")
        if (reason.isNotBlank()) {
            finishReason = mapFinishReason(reason)
            return true
        }
        return false
    }

    private suspend fun processParts(
        parts: JSONArray,
        onContentDelta: suspend (String) -> Unit,
        emitText: Boolean,
    ) {
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            rawParts.put(copyJsonObject(part))
            processPart(part, onContentDelta, emitText)
        }
    }

    private suspend fun processPart(
        part: JSONObject,
        onContentDelta: suspend (String) -> Unit,
        emitText: Boolean,
    ) {
        val functionCall = part.optJSONObject("functionCall")
        if (functionCall != null) {
            recordCall(functionCall)
            return
        }
        val piece = part.stringField("text")
        if (piece.isNotEmpty() && !part.optBoolean("thought", false)) {
            text.append(piece)
            if (emitText) onContentDelta(piece)
        }
    }

    private fun recordCall(functionCall: JSONObject) {
        val rawId = functionCall.stringField("id")
        val id = rawId.ifBlank { "${GeminiCodec.SYNTHETIC_ID_PREFIX}$functionCallCount" }
        if (rawId.isBlank()) functionCallCount++
        toolCalls += LlmToolCall(id, functionCall.stringField("name"), argumentsString(functionCall))
    }

    private fun argumentsString(functionCall: JSONObject): String {
        if (!functionCall.has("args") || functionCall.isNull("args")) return "{}"
        return when (val args = functionCall.opt("args")) {
            null, JSONObject.NULL -> "{}"
            is String -> args.ifBlank { "{}" }
            else -> args.toString()
        }
    }

    private fun mapFinishReason(raw: String): String = when (raw.uppercase()) {
        "STOP" -> "stop"
        "MAX_TOKENS" -> "length"
        else -> raw.lowercase()
    }

    private fun parseUsage(raw: JSONObject): LlmUsage = LlmUsage(
        promptTokens = raw.optInt("promptTokenCount"),
        completionTokens = raw.optInt("candidatesTokenCount") + raw.optInt("thoughtsTokenCount"),
        cachedTokens = raw.optInt("cachedContentTokenCount"),
    )

    override fun result(): WireRoundResult {
        val metadata = if (rawParts.length() > 0) {
            LlmProviderMetadata(
                route,
                JSONObject().put(GeminiCodec.KEY_PARTS, rawParts),
                emptyMap(),
                null,
            )
        } else {
            null
        }
        return WireRoundResult(
            content = text.toString().takeIf { it.isNotEmpty() },
            toolCalls = toolCalls.toList(),
            finishReason = finishReason,
            usage = usage,
            metadata = metadata,
            upstream = null,
        )
    }
}

/** Accumulates Gemini contents, merging adjacent same-role parts and keeping a minimal fallback. */
private class GeminiTurnList {
    private val out = JSONArray()
    private var lastRole: String? = null
    private var lastParts: JSONArray? = null

    fun add(role: String, parts: JSONArray) {
        val previous = lastParts
        if (role == lastRole && previous != null) {
            for (i in 0 until parts.length()) previous.put(parts.get(i))
        } else {
            out.put(JSONObject().put("role", role).put("parts", parts))
            lastRole = role
            lastParts = parts
        }
    }

    /** Gemini rejects empty contents and empty text parts; keep a minimal user turn instead. */
    fun toJson(): JSONArray {
        if (out.length() == 0) {
            out.put(
                JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", " "))),
            )
        }
        return out
    }
}
