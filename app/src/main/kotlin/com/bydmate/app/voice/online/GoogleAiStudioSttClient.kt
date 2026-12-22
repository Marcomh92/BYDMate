package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.TimeUnit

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
    // Same per-utterance wall-clock cap as the OpenRouter client so one stalled upload cannot
    // hang the continuous voice session.
    private val sttHttp = http.newBuilder().callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS).build()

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
            val payload = JSONObject().apply {
                put("model", resolvedModel(connection.model, model))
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
            val request = Request.Builder()
                .url("${connection.baseUrl.trimEnd('/')}/chat/completions")
                .addHeader("Authorization", "Bearer ${connection.apiKey}")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            val rawBody = sttHttp.awaitCall(request) { "Google STT HTTP ${it.code}" }
            JSONObject(rawBody)
                .optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content", "")
                .orEmpty()
                .trim()
        }.onFailure { if (it is CancellationException) throw it }
    }

    companion object {
        internal const val CALL_TIMEOUT_SEC = 10L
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
