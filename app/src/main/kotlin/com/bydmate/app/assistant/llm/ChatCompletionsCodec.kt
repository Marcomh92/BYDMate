package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmProbeWire
import com.bydmate.app.agent.LlmWireProtocol
import com.bydmate.app.data.remote.ChatRequestTail
import com.bydmate.app.data.remote.RawChatMessageAssembler
import com.bydmate.app.data.remote.RawChatStreamResult
import com.bydmate.app.data.remote.WireStreamSink
import com.bydmate.app.data.remote.chatCompletionsPayload
import org.json.JSONObject

/**
 * Chat-completions wire: the original OpenAI-compatible path, now behind [LlmWireCodec] so
 * every slot that speaks chat-completions stays byte-identical (LlmWire helpers, 1024 token
 * cap, temperature 0.2, OpenRouter session id and cache breakpoint rules unchanged).
 */
internal object ChatCompletionsCodec : LlmWireCodec {
    private const val SESSION_ID_MAX_LENGTH = 256
    private const val GEMINI_MODEL_PREFIX = "google/gemini"

    override fun path(conn: LlmConnection, model: String, stream: Boolean): String =
        LlmProbeWire.path(LlmWireProtocol.CHAT_COMPLETIONS, model, stream)

    override fun payload(input: WireRoundInput, stream: Boolean): JSONObject {
        val conn = input.conn
        val request = input.request
        val hasTools = request.tools.isNotEmpty()
        val extras = if (input.options.withExtras) {
            LlmWire.providerExtras(conn, input.effort, withTools = hasTools)
        } else {
            null
        }
        return chatCompletionsPayload(
            modelId = conn.model,
            messages = LlmWire.wireMessages(
                request.messages,
                input.route,
                cacheStaticPrefix = input.options.withExtras && cachesStaticPrefix(conn),
                upstream = request.preferredUpstream,
                replayMetadata = input.options.replayMetadata,
            ),
            tools = LlmWire.wireTools(request.tools).takeIf { hasTools },
            stream = stream,
            tail = ChatRequestTail(
                toolChoice = if (input.options.toolChoice) request.toolChoice.wire.takeIf { hasTools } else null,
                sessionId = request.sessionId
                    ?.takeIf { conn.id == LlmConnectionResolver.ID_OPENROUTER }
                    ?.take(SESSION_ID_MAX_LENGTH),
                extras = extras,
            ),
        )
    }

    override fun hasExtras(conn: LlmConnection, effort: String, withTools: Boolean): Boolean =
        LlmWire.providerExtras(conn, effort, withTools) != null

    override fun streamSink(route: LlmRoute): WireStreamSink<WireRoundResult> = ChatStreamSink(route)

    private fun cachesStaticPrefix(conn: LlmConnection): Boolean =
        conn.id == LlmConnectionResolver.ID_OPENROUTER && !conn.model.startsWith(GEMINI_MODEL_PREFIX)
}

/** Chat-completions sink: the existing [RawChatMessageAssembler] mapped to [WireRoundResult]. */
private class ChatStreamSink(private val route: LlmRoute) : WireStreamSink<WireRoundResult> {
    private val assembler = RawChatMessageAssembler()

    override suspend fun onSseEvent(event: String?, data: String, onContentDelta: suspend (String) -> Unit) {
        assembler.consumeChunk(data, onContentDelta)
    }

    override suspend fun onCompletion(body: String, onContentDelta: suspend (String) -> Unit): Boolean =
        assembler.consumeCompletion(body, onContentDelta)

    override fun result(): WireRoundResult = chatRoundResult(assembler.toResult(), route)
}

/** Maps the raw chat completion shape to the shared round result. */
internal fun chatRoundResult(raw: RawChatStreamResult, route: LlmRoute): WireRoundResult {
    val parsed = LlmWire.parseRawResponse(raw.message, route, raw.provider)
    return WireRoundResult(
        content = parsed.content,
        toolCalls = parsed.toolCalls,
        finishReason = raw.finishReason,
        usage = raw.usage?.let { LlmWire.parseUsage(it) },
        metadata = parsed.metadata,
        upstream = parsed.upstream,
    )
}
