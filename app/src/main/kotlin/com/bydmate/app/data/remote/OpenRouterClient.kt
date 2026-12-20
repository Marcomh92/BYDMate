package com.bydmate.app.data.remote

import android.util.Log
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * HTTP-level failure from an OpenAI-compatible endpoint; [code] lets callers tell auth/limit/server errors apart.
 * [body] is the raw response body when one was read; callers redact and truncate it for diagnostics.
 */
class LlmHttpException(val code: Int, val body: String? = null) : IOException("LLM HTTP $code")

@Singleton
class OpenRouterClient @Inject constructor(
    internal val httpClient: OkHttpClient
) {
    companion object {
        private const val TAG = "OpenRouterClient"
        private const val BASE_URL = "https://openrouter.ai/api/v1"
        private val JSON_MEDIA = "application/json".toMediaType()

        /** Key the choice's finish_reason is carried under, inside the message the agent parses. */
        internal const val FINISH_REASON = "finish_reason"
    }

    /** Warms a pooled connection to the LLM host before the turn's first request, see [HttpPrewarm]. */
    fun prewarm(baseUrl: String) = HttpPrewarm.fire(httpClient, baseUrl)

    /**
     * Fetches a model list from any OpenAI-compatible endpoint (not just OpenRouter).
     * Parses {"data":[{"id":"..."},...]} and returns model ids.
     * Throws on network failure so the caller can map the exception to a user-readable message.
     */
    suspend fun fetchModelsFromUrl(baseUrl: String, apiKey: String): Result<List<String>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = baseUrl.trimEnd('/') + "/models"
                val request = Request.Builder()
                    .url(url)
                    .addHeader("Authorization", "Bearer $apiKey")
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw LlmHttpException(response.code)
                    val body = response.body?.string().takeUnless { it.isNullOrBlank() }
                        ?: throw IOException("empty body")
                    val data = JSONObject(body).optJSONArray("data")
                        ?: return@use emptyList<String>()
                    (0 until data.length()).mapNotNull { i ->
                        data.getJSONObject(i).optString("id").takeUnless { it.isBlank() }
                    }
                }
            }
        }

    suspend fun fetchModels(apiKey: String): List<OpenRouterModel> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$BASE_URL/models")
                .addHeader("Authorization", "Bearer $apiKey")
                .build()
            val response = httpClient.newCall(request).execute()
            val body = response.body?.string() ?: return@withContext emptyList()

            if (!response.isSuccessful) {
                Log.w(TAG, "fetchModels HTTP ${response.code}")
                return@withContext emptyList()
            }

            val json = JSONObject(body)
            val data = json.optJSONArray("data") ?: return@withContext emptyList()
            val models = mutableListOf<OpenRouterModel>()

            for (i in 0 until data.length()) {
                val m = data.getJSONObject(i)
                val id = m.optString("id", "")
                val name = m.optString("name", id)
                val pricing = m.optJSONObject("pricing")
                val promptPrice = pricing?.optString("prompt", "0")?.toDoubleOrNull() ?: 0.0
                // pricing.prompt is $/token, convert to $/1M tokens
                val pricePerMillion = promptPrice * 1_000_000
                models.add(OpenRouterModel(id = id, name = name, pricingPrompt = pricePerMillion))
            }

            // Sort: free first, then by price
            models.sortWith(compareBy({ it.pricingPrompt }, { it.name }))
            models
        } catch (e: Exception) {
            Log.e(TAG, "fetchModels failed: ${e.message}")
            emptyList()
        }
    }

    /** Test seam: overrides the OpenRouter base URL. Production leaves it null. */
    internal var baseUrlForTest: String? = null

    /** Shared request body for [chatRaw] and [chatStreamRaw] (the raw path passes its
     *  [extras] itself through `buildRawPayload`). [extras] carries provider-specific fields
     *  (reasoning/thinking switches, stream_options) and is applied last, so a provider can
     *  override a base field too. */
    internal fun buildPayload(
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

    /** POST [payload] to [baseUrl]/chat/completions with the OpenRouter headers; shared by
     *  [chatRaw] and [chatStreamRaw]. [headers] is applied last with [Request.Builder.header],
     *  replacing any existing header of that name (e.g. the OkHttp default User-Agent). */
    internal fun buildRequest(
        baseUrl: String,
        apiKey: String,
        payload: JSONObject,
        headers: Map<String, String> = emptyMap(),
    ): Request {
        val base = baseUrlForTest ?: baseUrl
        val builder = Request.Builder()
            .url("$base/chat/completions")
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("HTTP-Referer", "https://github.com/AndyShaman/BYDMate")
            .addHeader("X-Title", "BYDMate")
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
    }

    /**
     * Raw chat-completions call for the voice agent: full message history plus optional
     * tool schemas, against any OpenAI-compatible [baseUrl] (OpenRouter, Google, OpenCode Go,
     * or a custom endpoint). Returns choices[0].message (content and/or tool_calls). Failures surface
     * as Result.failure — unlike [chat], the agent needs to voice the error. [headers] carries
     * per-slot extra headers (see [com.bydmate.app.agent.LlmRequestHeaders]).
     */
    @Suppress("TooGenericExceptionCaught", "LongParameterList")
    suspend fun chatRaw(
        baseUrl: String,
        apiKey: String,
        modelId: String,
        messages: JSONArray,
        tools: JSONArray?,
        extras: JSONObject? = null,
        headers: Map<String, String> = emptyMap(),
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        val request = try {
            val payload = buildPayload(modelId, messages, tools, stream = false, extras = extras)
            buildRequest(baseUrl, apiKey, payload, headers)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }
        val call = httpClient.newCall(request)
        try {
            val message = suspendCancellableCoroutine<JSONObject> { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val parsed = try {
                            response.use { resp ->
                                if (!resp.isSuccessful) throw LlmHttpException(resp.code)
                                val bodyStr = resp.body?.string().takeUnless { it.isNullOrBlank() }
                                    ?: throw IOException("LLM: empty body")
                                val choice = JSONObject(bodyStr).getJSONArray("choices").getJSONObject(0)
                                choice.getJSONObject("message").withFinishReason(choice)
                            }
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resumeWithException(e)
                            return
                        }
                        if (cont.isActive) cont.resume(parsed)
                    }
                })
            }
            Result.success(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Copies the choice's finish_reason onto the message, which is all the agent sees. */
    private fun JSONObject.withFinishReason(choice: JSONObject): JSONObject = apply {
        choice.optString("finish_reason").takeIf { it.isNotBlank() }?.let { put(FINISH_REASON, it) }
    }
}

/** Stream budget that expired inside [chatStreamRaw]; see [LlmStreamTimeoutException]. */
internal enum class LlmStreamTimeoutStage { FIRST_BYTE, IDLE, TOTAL }

/** Thrown when one of the [chatStreamRaw] budgets expires; [stage] names the expired budget. */
internal class LlmStreamTimeoutException(val stage: LlmStreamTimeoutStage) : IOException("LLM stream timeout: $stage")

/**
 * Request of [chatStreamRaw]. [toolChoice] and [sessionId] are added to the body only when
 * non-null; [extras] is merged last, like in [OpenRouterClient.chatRaw]. [headers] are the
 * per-slot HTTP headers applied to the request (empty for the existing slots). The timeouts
 * are the Section 4.4 stream budgets in milliseconds, always supplied by the caller so the
 * transport carries no second set of defaults.
 */
internal data class RawChatRequest(
    val modelId: String,
    val messages: JSONArray,
    val tools: JSONArray? = null,
    val extras: JSONObject? = null,
    val toolChoice: String? = null,
    val sessionId: String? = null,
    val firstByteTimeoutMs: Long,
    val idleTimeoutMs: Long,
    val totalTimeoutMs: Long,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Outcome of [chatStreamRaw]: [message] is the assistant message in wire shape with the
 * provider's unknown fields kept (`role`, `content`, optional `tool_calls`, plus fields
 * such as OpenRouter `reasoning_details`), without the internal finish marker.
 * [finishReason] and [usage] are returned separately so [message] can be echoed back
 * verbatim.
 */
internal data class RawChatStreamResult(
    val message: JSONObject,
    val finishReason: String?,
    val usage: JSONObject?,
    val provider: String? = null,
)

private const val SSE_DONE = "[DONE]"
private const val REASONING_DETAILS = "reasoning_details"
private val DELTA_HANDLED_KEYS = setOf("role", "content", "tool_calls", REASONING_DETAILS)
private val MESSAGE_STANDARD_KEYS = setOf("role", "content", "tool_calls")
private val CALL_STANDARD_KEYS = setOf("id", "type", "function", "index")
private val REASONING_TEXT_FIELDS = setOf("text", "summary", "data")

/**
 * Streaming chat-completions call for the v2 assistant that keeps the provider's raw shape:
 * - every content delta reaches [onContentDelta], also after tool-call fragments;
 * - unknown provider fields are kept per message and per tool call: string-typed delta
 *   fields (`reasoning`, `reasoning_content`, `refusal`, ...) are concatenated in arrival
 *   order, `reasoning_details` stream blocks are merged in order, tool-call fields (Google
 *   `extra_content.google.thought_signature`) keep the first value per call and are never
 *   concatenated;
 * - `finish_reason` and `usage` (including `prompt_tokens_details.cached_tokens`) are
 *   returned outside the message, so the message echoes back verbatim;
 * - [RawChatRequest.toolChoice] and [RawChatRequest.sessionId] are added to the body.
 *
 * Budgets: [RawChatRequest.firstByteTimeoutMs] until the first SSE data chunk,
 * [RawChatRequest.idleTimeoutMs] between reads (OkHttp read timeout), and
 * [RawChatRequest.totalTimeoutMs] for the whole call. Throws [LlmHttpException] on a
 * non-2xx response, [LlmStreamTimeoutException] when a budget expires, and `IOException`
 * on a network failure or an SSE error chunk. Malformed or wrong-shape provider JSON never
 * escapes as `JSONException`: unparseable chunks are skipped and wrong-shape containers are
 * ignored. Cancelling the caller cancels the call.
 */
internal suspend fun OpenRouterClient.chatStreamRaw(
    baseUrl: String,
    apiKey: String,
    request: RawChatRequest,
    onContentDelta: suspend (String) -> Unit = {},
): RawChatStreamResult = withContext(Dispatchers.IO) {
    coroutineScope {
        val payload = buildRawPayload(request)
        val http = httpClient.newBuilder()
            .connectTimeout(request.firstByteTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(request.firstByteTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(request.idleTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(request.totalTimeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val call = http.newCall(buildRequest(baseUrl, apiKey, payload, request.headers))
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
            delay(request.firstByteTimeoutMs)
            if (!sawFirstChunk.get()) {
                firstByteExpired.set(true)
                call.cancel()
            }
        }
        val startedAtNs = System.nanoTime()
        try {
            executeRawCall(call, sawFirstChunk, onContentDelta)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            val elapsedMs = (System.nanoTime() - startedAtNs) / 1_000_000
            throw streamFailure(e, firstByteExpired.get(), sawFirstChunk.get(), elapsedMs, request)
        } finally {
            firstByteTimer.cancel()
            stopWatcher.cancel()
        }
    }
}

private fun OpenRouterClient.buildRawPayload(request: RawChatRequest): JSONObject =
    buildPayload(request.modelId, request.messages, request.tools, stream = true, extras = null).apply {
        request.toolChoice?.let { put("tool_choice", it) }
        request.sessionId?.let { put("session_id", it) }
        val extras = request.extras
        if (extras != null) {
            extras.keys().forEach { key -> put(key, extras.get(key)) }
        }
    }

/** Upper bound on bytes read from a non-2xx response body; callers redact and truncate further. */
private const val MAX_ERROR_BODY_BYTES = 4096L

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

private suspend fun executeRawCall(
    call: Call,
    sawFirstChunk: AtomicBoolean,
    onContentDelta: suspend (String) -> Unit,
): RawChatStreamResult = call.execute().use { response ->
    if (!response.isSuccessful) {
        val errorBody = readBoundedErrorBody(response)
        throw LlmHttpException(response.code, errorBody)
    }
    val body = response.body ?: throw IOException("LLM: empty body")
    val isSse = body.contentType()?.subtype.orEmpty().contains("event-stream")
    if (isSse) {
        readSseRaw(body.source(), sawFirstChunk, onContentDelta)
    } else {
        sawFirstChunk.set(true)
        readCompletionRaw(body.string(), onContentDelta)
    }
}

private suspend fun readSseRaw(
    source: BufferedSource,
    sawFirstChunk: AtomicBoolean,
    onContentDelta: suspend (String) -> Unit,
): RawChatStreamResult {
    val assembler = RawChatMessageAssembler()
    var payload = readNextSseData(source)
    while (payload != null && payload != SSE_DONE) {
        sawFirstChunk.set(true)
        assembler.consumeChunk(payload, onContentDelta)
        payload = readNextSseData(source)
    }
    return assembler.toResult()
}

private suspend fun readCompletionRaw(body: String, onContentDelta: suspend (String) -> Unit): RawChatStreamResult {
    val assembler = RawChatMessageAssembler()
    if (!assembler.consumeCompletion(body, onContentDelta)) throw IOException("LLM: malformed body")
    return assembler.toResult()
}

/** Reads SSE lines until the next `data:` payload arrives; null at end of stream. */
private fun readNextSseData(source: BufferedSource): String? {
    var payload: String? = null
    var done = false
    while (!done) {
        val line = source.readUtf8Line()
        if (line == null) {
            done = true
        } else {
            val isData = line.isNotBlank() && !line.startsWith(":") && line.startsWith("data:")
            if (isData) payload = line.removePrefix("data:").trim()
            done = payload != null
        }
    }
    return payload
}

private fun streamFailure(
    error: IOException,
    firstByteExpired: Boolean,
    sawFirstChunk: Boolean,
    elapsedMs: Long,
    request: RawChatRequest,
): IOException {
    if (error is LlmHttpException) return error
    val stage = when {
        firstByteExpired -> LlmStreamTimeoutStage.FIRST_BYTE
        error is SocketTimeoutException -> if (sawFirstChunk) LlmStreamTimeoutStage.IDLE else LlmStreamTimeoutStage.FIRST_BYTE
        elapsedMs >= request.totalTimeoutMs -> LlmStreamTimeoutStage.TOTAL
        else -> null
    }
    return if (stage != null) LlmStreamTimeoutException(stage) else error
}

private fun deepCopyJson(value: Any?): Any? = when (value) {
    is JSONObject -> JSONObject().also { copy ->
        value.keys().forEach { key -> copy.put(key, deepCopyJson(value.get(key))) }
    }
    is JSONArray -> JSONArray().also { copy ->
        for (i in 0 until value.length()) copy.put(deepCopyJson(value.get(i)))
    }
    else -> value
}

/**
 * Resolves the tool-call slot key of one streamed or complete fragment. A non-blank [id]
 * wins over `index` (parallel batches may stream without `index`), then the fragment's own
 * `index`, then its [position] in the chunk array. A fragment with a new id never merges
 * into a slot that already belongs to a different id; an id-less fragment without `index`
 * merges by array position, which matches continuation pieces of the same chunk layout.
 */
private fun toolCallSlotKey(
    toolCalls: Map<Int, JSONObject>,
    fragment: JSONObject,
    id: String,
    position: Int,
): Int {
    if (id.isNotBlank()) {
        toolCalls.entries.firstOrNull { entry -> entry.value.optString("id") == id }?.let { return it.key }
    }
    val candidate = if (fragment.isNull("index")) position else fragment.optInt("index")
    val occupant = toolCalls[candidate]
    if (occupant == null) return candidate
    val occupantId = occupant.optString("id")
    if (id.isBlank() || occupantId.isBlank() || occupantId == id) return candidate
    return (toolCalls.keys.maxOrNull() ?: -1) + 1
}

/**
 * Accumulates one streamed or non-streamed assistant response into the wire shape:
 * content, tool calls and unknown provider fields kept verbatim. String-typed unknown
 * fields and `reasoning_details` deltas are concatenated in order; tool-call fields are
 * never concatenated.
 */
private class RawChatMessageAssembler {
    private val content = StringBuilder()
    private val toolCalls = LinkedHashMap<Int, JSONObject>()
    private val messageFields = JSONObject()
    private val reasoningDetails = ReasoningDetailsAccumulator()
    private var finishReason: String? = null
    private var usage: JSONObject? = null
    private var provider: String? = null

    /** Consumes one SSE `data:` payload; malformed lines are ignored. */
    suspend fun consumeChunk(data: String, onContentDelta: suspend (String) -> Unit) {
        val chunk = runCatching { JSONObject(data) }.getOrNull() ?: return
        captureProvider(chunk)
        chunk.optJSONObject("error")?.let { error ->
            throw IOException("LLM stream error: ${error.optString("message", "unknown")}")
        }
        chunk.optJSONObject("usage")?.let { usage = it }
        val choices = chunk.optJSONArray("choices") ?: return
        if (choices.length() == 0) return
        val choice = choices.optJSONObject(0) ?: return
        if (!choice.isNull("finish_reason")) {
            val reason = choice.optString("finish_reason")
            if (reason.isNotBlank()) finishReason = reason
        }
        val delta = choice.optJSONObject("delta") ?: return
        delta.optJSONArray("tool_calls")?.let { mergeToolCallFragments(it) }
        if (!delta.isNull("content")) {
            val piece = delta.optString("content")
            if (piece.isNotEmpty()) {
                content.append(piece)
                onContentDelta(piece)
            }
        }
        delta.optJSONArray(REASONING_DETAILS)?.let { reasoningDetails.merge(it) }
        captureExtraMessageFields(delta, DELTA_HANDLED_KEYS)
    }

    /** Consumes a whole completion body when the provider ignored `stream=true`. */
    suspend fun consumeCompletion(body: String, onContentDelta: suspend (String) -> Unit): Boolean {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return false
        captureProvider(root)
        root.optJSONObject("usage")?.let { usage = it }
        val choice = root.optJSONArray("choices")?.optJSONObject(0) ?: return true
        if (!choice.isNull("finish_reason")) {
            val reason = choice.optString("finish_reason")
            if (reason.isNotBlank()) finishReason = reason
        }
        val message = choice.optJSONObject("message") ?: return true
        if (!message.isNull("content")) {
            val text = message.optString("content")
            if (text.isNotEmpty()) {
                content.append(text)
                onContentDelta(text)
            }
        }
        message.optJSONArray("tool_calls")?.let { mergeToolCallFragments(it) }
        captureExtraMessageFields(message, MESSAGE_STANDARD_KEYS)
        return true
    }

    private fun captureProvider(source: JSONObject) {
        if (provider != null) return
        val value = source.opt("provider")
        val name = when (value) {
            is String -> value
            is JSONObject -> value.optString("name")
            else -> ""
        }.trim()
        if (name.isNotEmpty()) provider = name
    }

    fun toResult(): RawChatStreamResult {
        val message = JSONObject()
        message.put("role", "assistant")
        message.put("content", if (content.isNotEmpty()) content.toString() else JSONObject.NULL)
        if (toolCalls.isNotEmpty()) {
            val calls = JSONArray()
            toolCalls.values.forEach { call -> calls.put(call) }
            message.put("tool_calls", calls)
        }
        reasoningDetails.putInto(message)
        messageFields.keys().forEach { key -> message.put(key, messageFields.get(key)) }
        return RawChatStreamResult(message, finishReason, usage, provider)
    }

    private fun mergeToolCallFragments(fragments: JSONArray) {
        for (i in 0 until fragments.length()) {
            val fragment = fragments.optJSONObject(i) ?: continue
            val id = if (fragment.isNull("id")) "" else fragment.optString("id")
            val key = toolCallSlotKey(toolCalls, fragment, id, i)
            val slot = toolCalls.getOrPut(key) {
                JSONObject()
                    .put("type", "function")
                    .put("function", JSONObject().put("name", "").put("arguments", ""))
            }
            if (id.isNotBlank()) slot.put("id", id)
            val fn = fragment.optJSONObject("function")
            if (fn != null) mergeFunctionFragment(fn, slot.getJSONObject("function"))
            for (extraKey in fragment.keys()) {
                if (extraKey !in CALL_STANDARD_KEYS && !slot.has(extraKey)) {
                    slot.put(extraKey, deepCopyJson(fragment.get(extraKey)))
                }
            }
        }
    }

    private fun mergeFunctionFragment(fragment: JSONObject, slot: JSONObject) {
        if (!fragment.isNull("name")) {
            val name = fragment.optString("name")
            if (name.isNotBlank()) slot.put("name", name)
        }
        if (!fragment.isNull("arguments")) {
            slot.put("arguments", slot.getString("arguments") + fragment.optString("arguments"))
        }
        for (key in fragment.keys()) {
            if (key == "name" || key == "arguments" || slot.has(key)) continue
            slot.put(key, deepCopyJson(fragment.get(key)))
        }
    }

    /**
     * Captures unknown message or delta fields. String values are stream increments
     * (`reasoning`, `reasoning_content`, `refusal`, ...) and are concatenated in arrival
     * order; other values keep the latest non-null value. A whole completion message is a
     * single source, so the same rule stores its fields as received.
     */
    private fun captureExtraMessageFields(source: JSONObject, skipKeys: Set<String>) {
        for (key in source.keys()) {
            if (key in skipKeys) continue
            val value = source.get(key)
            if (value != JSONObject.NULL) {
                messageFields.put(key, mergeMessageField(messageFields.opt(key), value))
            }
        }
    }

    /**
     * Merges one non-null unknown message field [value] into its stored [current] value: a
     * string is a stream increment and is appended after [current] when that is a string;
     * any other value replaces it with a deep copy ([deepCopyJson] returns the value itself
     * for non-container types, so the result is never null in practice).
     */
    private fun mergeMessageField(current: Any?, value: Any): Any? {
        if (value !is String) return deepCopyJson(value)
        val prefix = current as? String ?: ""
        return prefix + value
    }
}

/**
 * Accumulates `reasoning_details` stream blocks in arrival order: a delta merges into the
 * matching block (by `index` or `id` + `type`, then a unique block of the same `type` when the
 * delta carries neither `index` nor `id`) or starts a new block.
 */
private class ReasoningDetailsAccumulator {
    private val blocks = JSONArray()

    /** Merges the `reasoning_details` fragments of one chunk or message. */
    fun merge(fragments: JSONArray) {
        for (i in 0 until fragments.length()) {
            val fragment = fragments.optJSONObject(i) ?: continue
            val existing = findBlock(fragment)
            if (existing == null) blocks.put(deepCopyJson(fragment)) else mergeBlock(existing, fragment)
        }
    }

    /** Adds the accumulated blocks to [message] under [REASONING_DETAILS] when any arrived. */
    fun putInto(message: JSONObject) {
        if (blocks.length() > 0) message.put(REASONING_DETAILS, blocks)
    }

    private fun findBlock(fragment: JSONObject): JSONObject? {
        val index = if (fragment.isNull("index")) null else fragment.optInt("index")
        val id = if (fragment.isNull("id")) null else fragment.optString("id").takeIf { it.isNotBlank() }
        val type = if (fragment.isNull("type")) "" else fragment.optString("type")
        var typedMatch: JSONObject? = null
        var typedMatches = 0
        for (i in 0 until blocks.length()) {
            val block = blocks.optJSONObject(i) ?: continue
            if (matchesBlock(block, index, id, type)) return block
            val blockType = if (block.isNull("type")) "" else block.optString("type")
            if (type.isNotEmpty() && blockType == type) {
                typedMatch = block
                typedMatches++
            }
        }
        return if (index == null && id == null && typedMatches == 1) typedMatch else null
    }

    private fun matchesBlock(block: JSONObject, index: Int?, id: String?, type: String): Boolean {
        val blockType = if (block.isNull("type")) "" else block.optString("type")
        if (type.isNotEmpty() && blockType.isNotEmpty() && type != blockType) return false
        if (index != null && !block.isNull("index") && block.optInt("index") == index) return true
        val blockId = if (block.isNull("id")) null else block.optString("id").takeIf { it.isNotBlank() }
        return id != null && blockId == id
    }

    private fun mergeBlock(target: JSONObject, fragment: JSONObject) {
        for (key in fragment.keys()) {
            val value = fragment.get(key)
            if (value == JSONObject.NULL) continue
            when {
                key == "signature" || key == "id" || key == "format" -> target.put(key, value)
                key == "type" || key == "index" -> {
                    if (target.isNull(key)) target.put(key, value)
                }
                key in REASONING_TEXT_FIELDS && value is String -> {
                    val prefix = if (target.isNull(key)) "" else target.optString(key)
                    target.put(key, prefix + value)
                }
                target.isNull(key) -> target.put(key, deepCopyJson(value))
            }
        }
    }
}
