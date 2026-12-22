package com.bydmate.app.data.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val CHAT_COMPLETIONS_PATH = "chat/completions"
private const val SSE_DONE = "[DONE]"

/** Upper bound on bytes read from a non-2xx response body; callers redact and truncate further. */
private const val MAX_ERROR_BODY_BYTES = 4096L

/** Read/call budget for non-streaming probes; reasoning models can think past 15 seconds. */
private const val NON_STREAM_PROBE_TIMEOUT_SECONDS = 60L

/** Tail fields appended after the base chat-completions body, in serialization order. */
internal data class ChatRequestTail(
    val toolChoice: String? = null,
    val sessionId: String? = null,
    val extras: JSONObject? = null,
)

/**
 * Base chat-completions body (model, messages, optional tools, temperature 0.2, max_tokens
 * 1024, optional stream, [extras] last). Shared by [OpenRouterClient.chatRaw], the streaming
 * raw path and the protocol codec so the chat wire stays byte-identical.
 */
internal fun chatCompletionsBody(
    modelId: String,
    messages: JSONArray,
    tools: JSONArray?,
    stream: Boolean,
    extras: JSONObject?,
): JSONObject = JSONObject().apply {
    put("model", modelId)
    put("messages", messages)
    if (tools != null && tools.length() > 0) put("tools", tools)
    put("temperature", 0.2)
    put("max_tokens", 1024)
    if (stream) put("stream", true)
    extras?.keys()?.forEach { put(it, extras.get(it)) }
}

/**
 * Streaming chat-completions body: [chatCompletionsBody] followed by `tool_choice`,
 * `session_id` and extras in that order (the order the raw path has always serialized).
 */
internal fun chatCompletionsPayload(
    modelId: String,
    messages: JSONArray,
    tools: JSONArray?,
    stream: Boolean,
    tail: ChatRequestTail,
): JSONObject = chatCompletionsBody(modelId, messages, tools, stream, extras = null).apply {
    tail.toolChoice?.let { put("tool_choice", it) }
    tail.sessionId?.let { put("session_id", it) }
    tail.extras?.keys()?.forEach { key -> put(key, tail.extras.get(key)) }
}

/** Per-call stream budgets in milliseconds (first byte, idle between reads, whole call). */
internal data class WireTimeouts(
    val firstByteMs: Long,
    val idleMs: Long,
    val totalMs: Long,
)

/**
 * One protocol-agnostic streaming request: [path] is relative to [baseUrl]; [payload] is the
 * JSON body; [headers] are per-slot headers such as the OpenCode Go session and User-Agent.
 */
internal data class WireHttpRequestSpec(
    val baseUrl: String,
    val apiKey: String,
    val path: String,
    val payload: JSONObject,
    val headers: Map<String, String>,
    val timeouts: WireTimeouts,
)

/** One SSE frame: its optional `event:` name and trimmed `data:` payload. */
internal class SseFrame(val event: String?, val data: String)

/**
 * Consumes one streaming wire response and returns the protocol's normalized result.
 * [onSseEvent] receives every SSE data frame with its event name; [onCompletion] receives a
 * whole JSON body when the provider answered without SSE (false = malformed). [isTerminal]
 * lets a protocol stop reading after a terminal frame without waiting for EOF.
 */
internal interface WireStreamSink<T> {
    suspend fun onSseEvent(event: String?, data: String, onContentDelta: suspend (String) -> Unit)
    suspend fun onCompletion(body: String, onContentDelta: suspend (String) -> Unit): Boolean
    fun isTerminal(): Boolean = false
    fun result(): T
}

/**
 * Streaming POST to `[spec.baseUrl]/[spec.path]` with the [spec.timeouts] budgets, feeding
 * SSE frames or a whole JSON body into [sink]. Throws [LlmHttpException] on non-2xx,
 * [LlmStreamTimeoutException] when a budget expires and `IOException` on transport failures
 * or a malformed body. Shared by every wire protocol.
 */
internal suspend fun <T> OpenRouterClient.streamWireRaw(
    spec: WireHttpRequestSpec,
    sink: WireStreamSink<T>,
    onContentDelta: suspend (String) -> Unit = {},
): T = withContext(Dispatchers.IO) {
    coroutineScope {
        val http = httpClient.newBuilder()
            .connectTimeout(spec.timeouts.firstByteMs, TimeUnit.MILLISECONDS)
            .writeTimeout(spec.timeouts.firstByteMs, TimeUnit.MILLISECONDS)
            .readTimeout(spec.timeouts.idleMs, TimeUnit.MILLISECONDS)
            .callTimeout(spec.timeouts.totalMs, TimeUnit.MILLISECONDS)
            .build()
        val call = http.newCall(buildRequest(spec.baseUrl, spec.apiKey, spec.payload, spec.headers, spec.path))
        val sawFirstChunk = AtomicBoolean(false)
        val firstByteExpired = AtomicBoolean(false)
        val stopWatcher = launch {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        val firstByteTimer = launch {
            delay(spec.timeouts.firstByteMs)
            if (!sawFirstChunk.get()) {
                firstByteExpired.set(true)
                call.cancel()
            }
        }
        val startedAtNs = System.nanoTime()
        try {
            executeWireCall(call, sawFirstChunk, sink, onContentDelta)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            val elapsedMs = (System.nanoTime() - startedAtNs) / 1_000_000
            throw streamFailure(e, firstByteExpired.get(), sawFirstChunk.get(), elapsedMs, spec.timeouts)
        } finally {
            firstByteTimer.cancel()
            stopWatcher.cancel()
        }
    }
}

/** Chat-completions sink over [RawChatMessageAssembler]; ignores SSE event names. */
internal class ChatStreamSink : WireStreamSink<RawChatStreamResult> {
    private val assembler = RawChatMessageAssembler()

    override suspend fun onSseEvent(event: String?, data: String, onContentDelta: suspend (String) -> Unit) {
        assembler.consumeChunk(data, onContentDelta)
    }

    override suspend fun onCompletion(body: String, onContentDelta: suspend (String) -> Unit): Boolean =
        assembler.consumeCompletion(body, onContentDelta)

    override fun result(): RawChatStreamResult = assembler.toResult()
}

private suspend fun <T> executeWireCall(
    call: Call,
    sawFirstChunk: AtomicBoolean,
    sink: WireStreamSink<T>,
    onContentDelta: suspend (String) -> Unit,
): T = call.execute().use { response ->
    if (!response.isSuccessful) {
        val errorBody = readBoundedErrorBody(response)
        throw LlmHttpException(response.code, errorBody)
    }
    val body = response.body ?: throw IOException("LLM: empty body")
    val isSse = body.contentType()?.subtype.orEmpty().contains("event-stream")
    if (isSse) {
        readSseWire(body.source(), sawFirstChunk, sink, onContentDelta)
    } else {
        sawFirstChunk.set(true)
        if (!sink.onCompletion(body.string(), onContentDelta)) throw IOException("LLM: malformed body")
        sink.result()
    }
}

private suspend fun <T> readSseWire(
    source: BufferedSource,
    sawFirstChunk: AtomicBoolean,
    sink: WireStreamSink<T>,
    onContentDelta: suspend (String) -> Unit,
): T {
    var frame = readNextSseFrame(source)
    while (frame != null && frame.data != SSE_DONE) {
        sawFirstChunk.set(true)
        sink.onSseEvent(frame.event, frame.data, onContentDelta)
        if (sink.isTerminal()) break
        frame = readNextSseFrame(source)
    }
    return sink.result()
}

/** Reads SSE lines until the next `data:` payload arrives, keeping a preceding `event:` name. */
private fun readNextSseFrame(source: BufferedSource): SseFrame? {
    var event: String? = null
    while (true) {
        val line = source.readUtf8Line() ?: return null
        if (line.isNotBlank() && !line.startsWith(":")) {
            if (line.startsWith("event:")) {
                event = line.removePrefix("event:").trim()
            } else if (line.startsWith("data:")) {
                return SseFrame(event, line.removePrefix("data:").trim())
            }
        }
    }
}

/**
 * Reads at most [MAX_ERROR_BODY_BYTES] bytes of a non-2xx response body.
 * The error text reaches [LlmHttpException], whose callers redact and truncate it.
 */
private fun readBoundedErrorBody(response: Response): String? {
    val source = response.body?.source() ?: return null
    return runCatching {
        source.request(MAX_ERROR_BODY_BYTES)
        val available = minOf(source.buffer.size, MAX_ERROR_BODY_BYTES)
        source.buffer.readUtf8(available)
    }.getOrNull()
}

private fun streamFailure(
    error: IOException,
    firstByteExpired: Boolean,
    sawFirstChunk: Boolean,
    elapsedMs: Long,
    timeouts: WireTimeouts,
): IOException {
    if (error is LlmHttpException) return error
    val stage = when {
        firstByteExpired -> LlmStreamTimeoutStage.FIRST_BYTE
        error is SocketTimeoutException -> if (sawFirstChunk) LlmStreamTimeoutStage.IDLE else LlmStreamTimeoutStage.FIRST_BYTE
        elapsedMs >= timeouts.totalMs -> LlmStreamTimeoutStage.TOTAL
        else -> null
    }
    return if (stage != null) LlmStreamTimeoutException(stage) else error
}

/**
 * One-shot non-streaming JSON POST to `[baseUrl]/[path]` with the shared attribution headers
 * and [headers]. Uses a derived client with a longer read/call timeout than the shared
 * 15-second client so non-streaming reasoning probes can finish before timing out. Returns
 * the raw response body; non-2xx fails with [LlmHttpException] (code only), a blank body
 * with `IOException("LLM: empty body")`.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun OpenRouterClient.postJsonWire(
    baseUrl: String,
    apiKey: String,
    path: String,
    payload: JSONObject,
    headers: Map<String, String>,
): Result<String> = withContext(Dispatchers.IO) {
    val request = try {
        buildRequest(baseUrl, apiKey, payload, headers, path)
    } catch (e: Exception) {
        return@withContext Result.failure(e)
    }
    val probeClient = httpClient.newBuilder()
        .readTimeout(NON_STREAM_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(NON_STREAM_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()
    val call = probeClient.newCall(request)
    try {
        val body = suspendCancellableCoroutine<String> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) throw LlmHttpException(resp.code)
                            resp.body?.string()?.takeIf { it.isNotBlank() } ?: throw IOException("LLM: empty body")
                        }
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resumeWithException(e)
                        return
                    }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }
        Result.success(body)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}
