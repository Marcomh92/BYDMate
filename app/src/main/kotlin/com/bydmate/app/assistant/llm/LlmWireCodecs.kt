package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmWireProtocol
import com.bydmate.app.data.remote.WireStreamSink
import org.json.JSONArray
import org.json.JSONObject

/**
 * Attempt-shape switches passed to a codec: [withExtras] is the HTTP 400 plain-retry rung,
 * [replayMetadata] false drops replayed provider metadata, [toolChoice] false omits
 * `tool_choice`.
 */
internal data class WireAttemptOptions(
    val withExtras: Boolean = true,
    val replayMetadata: Boolean = true,
    val toolChoice: Boolean = true,
)

/** One round's inputs shared by every codec: connection, request, route, effort and switches. */
internal data class WireRoundInput(
    val conn: LlmConnection,
    val request: LlmRequest,
    val route: LlmRoute,
    val effort: String,
    val options: WireAttemptOptions,
)

/**
 * Normalized outcome of one round on any wire protocol: reply [content], [toolCalls], provider
 * [finishReason], [usage], replayable [metadata] and optional [upstream].
 */
internal data class WireRoundResult(
    val content: String?,
    val toolCalls: List<LlmToolCall>,
    val finishReason: String?,
    val usage: LlmUsage?,
    val metadata: LlmProviderMetadata? = null,
    val upstream: String? = null,
)

/** One protocol's request shaping and stream assembly for a connection. */
internal interface LlmWireCodec {
    /** Endpoint path relative to the connection base URL. */
    fun path(conn: LlmConnection, model: String, stream: Boolean): String

    /** JSON request body for one round. */
    fun payload(input: WireRoundInput, stream: Boolean): JSONObject

    /** True when the request carries provider extras the HTTP 400 plain-retry rung can drop. */
    fun hasExtras(conn: LlmConnection, effort: String, withTools: Boolean): Boolean

    /** Sink that assembles one streaming response for [route]. */
    fun streamSink(route: LlmRoute): WireStreamSink<WireRoundResult>
}

/** Maps a connection's [LlmConnection.protocol] to its wire codec. */
internal object LlmWireCodecs {
    fun forConnection(conn: LlmConnection): LlmWireCodec = forProtocol(conn.protocol)

    fun forProtocol(protocol: LlmWireProtocol): LlmWireCodec = when (protocol) {
        LlmWireProtocol.CHAT_COMPLETIONS -> ChatCompletionsCodec
        LlmWireProtocol.RESPONSES -> ResponsesCodec
        LlmWireProtocol.MESSAGES -> MessagesCodec
        LlmWireProtocol.GENERATE_CONTENT -> GeminiCodec
    }
}

/**
 * Provider metadata that may be replayed to [route] in a request that names [upstream]: same
 * route, same upstream once one is known, or null when [replayMetadata] is false.
 */
internal fun replayableMetadata(
    message: LlmMessage.Assistant,
    route: LlmRoute,
    upstream: String?,
    replayMetadata: Boolean,
): LlmProviderMetadata? {
    if (!replayMetadata) return null
    return message.metadata?.takeIf { it.route == route && (upstream == null || it.upstream == upstream) }
}

/** JSON deep copy for echoing provider objects into history without sharing mutable state. */
internal fun copyJsonObject(source: JSONObject): JSONObject = runCatching { JSONObject(source.toString()) }
    .getOrElse { JSONObject() }

/** JSON deep copy for echoing provider arrays into history without sharing mutable state. */
internal fun copyJsonArray(source: JSONArray): JSONArray =
    runCatching { JSONArray(source.toString()) }.getOrElse { JSONArray() }

/** String value of [key], treating an explicit JSON null like a missing key (empty string). */
internal fun JSONObject.stringField(key: String): String = if (isNull(key)) "" else optString(key)
