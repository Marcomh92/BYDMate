package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Speech-to-text through the Google AI Studio key, used for cloud voice languages when no
 * OpenRouter connection exists. It calls Google's OpenAI-compatible chat endpoint with an
 * `input_audio` part and asks for the bare transcript, so the configured Gemini chat model does
 * the recognition. Dutch needs no extra configuration: Gemini detects the spoken language and the
 * instruction names it.
 */
class GoogleAiStudioSttClient(
    http: OkHttpClient,
    private val connections: LlmConnectionResolver,
) : OnlineSttClient {
    private val transport = SttTransport(http)

    // Models that answered 400 to `reasoning_effort`; kept for the life of the process.
    private val modelsRefusingEffort = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    override val providerId: String = SttProviderCatalog.ID_GOOGLE

    /** Non-blocking availability cache read by the cloud ASR engine's readiness gate. */
    @Volatile
    override var lastKnownConfigured: Boolean = true
        private set

    override suspend fun configured(): Boolean =
        (connections.get(LlmConnectionResolver.ID_GOOGLE) != null).also {
            lastKnownConfigured = it
        }

    /** Recomputes [lastKnownConfigured] via [configured] on every emission of [changes]. */
    suspend fun follow(changes: Flow<*>) {
        changes.collect {
            runCatching { configured() }.onFailure { if (it is CancellationException) throw it }
        }
    }

    override suspend fun prewarm() {
        val connection = connections.get(LlmConnectionResolver.ID_GOOGLE) ?: return
        transport.prewarm(connection.baseUrl, alreadyWarmedUrl = connections.primary()?.baseUrl)
    }

    /**
     * Transcribes [samples] with [model] when given (null, blank or [SttProviderCatalog.MODEL_CHAT]
     * keeps the Google connection's own chat model), instructing the speaker's language.
     */
    override suspend fun transcribe(
        samples: FloatArray,
        sampleRate: Int,
        language: VoiceLanguage,
        model: String?,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val connection = connections.get(LlmConnectionResolver.ID_GOOGLE)
            if (connection == null) {
                lastKnownConfigured = false
                throw IOException("Google STT: Google AI Studio key not configured")
            }
            lastKnownConfigured = true
            val wav = WavCodec.encodeWav(samples, sampleRate)
            val modelId = resolvedModel(connection.model, model)
            val payload = JSONObject().apply {
                put("model", modelId)
                put(
                    "messages",
                    JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put(
                                "content",
                                JSONArray().apply {
                                    put(
                                        JSONObject().apply {
                                            put("type", "text")
                                            put("text", instruction(language))
                                        },
                                    )
                                    put(
                                        JSONObject().apply {
                                            put("type", "input_audio")
                                            put(
                                                "input_audio",
                                                JSONObject().apply {
                                                    put("data", Base64.getEncoder().encodeToString(wav))
                                                    put("format", "wav")
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    ),
                )
            }
            currentCoroutineContext()[SttRequestStats]?.let {
                it.provider = providerId
                it.model = modelId
            }
            val rawBody = complete(connection, payload, modelId)
            JSONObject(rawBody)
                .optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content", "")
                .orEmpty()
                .trim()
        }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * Posts [payload] with minimal reasoning, as the chat path does, and without the field for a
     * model that refuses it.
     */
    private suspend fun complete(connection: LlmConnection, payload: JSONObject, modelId: String): String {
        if (modelId !in modelsRefusingEffort) {
            try {
                return post(connection, payload.put(EFFORT_FIELD, "minimal"))
            } catch (e: SttHttpException) {
                if (!refusesEffort(e)) throw e
                modelsRefusingEffort.add(modelId)
                payload.remove(EFFORT_FIELD)
            }
        }
        return post(connection, payload)
    }

    private suspend fun post(connection: LlmConnection, payload: JSONObject): String {
        val request = Request.Builder()
            .url("${connection.baseUrl.trimEnd('/')}/chat/completions")
            .addHeader("Authorization", "Bearer ${connection.apiKey}")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        return transport.post(request, "Google STT")
    }

    // Google words the refusal by the field or by the model's "thinking level".
    private fun refusesEffort(error: SttHttpException): Boolean =
        error.code == HTTP_BAD_REQUEST &&
            listOf("reasoning", "thinking").any { error.body.contains(it, ignoreCase = true) }

    companion object {
        internal const val CALL_TIMEOUT_SEC = SttTransport.CALL_TIMEOUT_SEC
        private const val EFFORT_FIELD = "reasoning_effort"
        private const val HTTP_BAD_REQUEST = 400
        private const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        private val JSON_MEDIA = "application/json".toMediaType()

        /**
         * Concrete Gemini model for a request: an explicit [selected] model wins, while null,
         * blank and the `chat` pseudo-model keep [connectionModel] (or the default when blank).
         */
        internal fun resolvedModel(connectionModel: String, selected: String?): String {
            val override = selected?.trim()?.takeIf {
                it.isNotEmpty() && it != SttProviderCatalog.MODEL_CHAT
            }
            return override ?: connectionModel.ifBlank { DEFAULT_MODEL }
        }

        /** Naming the language keeps short Dutch utterances from drifting into English. */
        internal fun instruction(language: VoiceLanguage): String =
            "Transcribe this audio. The speaker talks in ${language.promptName}. " +
                "Return only the transcript, without quotes or commentary."
    }
}
