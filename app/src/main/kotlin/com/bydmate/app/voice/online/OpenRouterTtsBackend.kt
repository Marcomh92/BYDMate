package com.bydmate.app.voice.online

import android.util.Log
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.data.remote.HttpPrewarm
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

/**
 * OpenRouter TTS (POST {baseUrl}/audio/speech), BYOK via the user's OpenRouter connection.
 * Authenticated with the user's OpenRouter key.
 *
 * [model] is the static fallback; [modelFor] (when supplied) resolves the model per call so a
 * user-facing model preference takes effect without rebuilding the backend list.
 */
@Suppress("LongParameterList") // DI wires each collaborator explicitly; no test-only defaults.
class OpenRouterTtsBackend(
    override val id: String,
    private val model: String,
    private val voiceFor: (TtsGender) -> String,
    private val http: OkHttpClient,
    private val connections: LlmConnectionResolver,
    private val modelFor: (() -> String)? = null,
    private val languageFor: () -> VoiceLanguage = { VoiceLanguage.RU },
) : OnlineTtsBackend {

    // Dedicated unary client: one bounded whole-call budget. The LLM prewarm covers this host
    // only when the agent also runs on OpenRouter.
    private val ttsHttp = http.forUnary()

    /** Model id actually requested; the static [model] unless a [modelFor] provider is set. */
    private fun effectiveModel(): String = modelFor?.invoke() ?: model

    override suspend fun configured(): Boolean =
        connections.get(LlmConnectionResolver.ID_OPENROUTER) != null

    override suspend fun prewarm() {
        connections.get(LlmConnectionResolver.ID_OPENROUTER)?.let { HttpPrewarm.fire(ttsHttp, it.baseUrl) }
    }

    override suspend fun voiceIdentity(gender: TtsGender): String =
        "openrouter|${effectiveModel()}|${voiceFor(gender)}|pcm|${languageFor().code}"

    override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm =
        withContext(Dispatchers.IO) {
            val connection = connections.get(LlmConnectionResolver.ID_OPENROUTER)
                ?: throw IOException("OpenRouter TTS: connection not configured")
            val voice = voiceFor(gender)
            val requestModel = effectiveModel()
            Log.d(TAG, "synthesize id=$id model=$requestModel voice=$voice gender=$gender chars=${text.length}")
            val payload = JSONObject().apply {
                put("model", requestModel)
                put("input", text)
                put("voice", voice)
                put("response_format", "pcm")
            }
            val request = Request.Builder()
                .url("${connection.baseUrl}/audio/speech")
                .addHeader("Authorization", "Bearer ${connection.apiKey}")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            val call = ttsHttp.newCall(request)
            callWithCancelWatcher(call) {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = runCatching { resp.body?.string() }.getOrNull()?.take(MAX_ERROR_CHARS)?.trim().orEmpty()
                        throw IOException(
                            if (errBody.isEmpty()) "OpenRouter TTS HTTP ${resp.code}"
                            else "OpenRouter TTS HTTP ${resp.code}: $errBody"
                        )
                    }
                    val bytes = resp.body?.bytes()
                    if (bytes == null || bytes.size < MIN_AUDIO_BYTES) {
                        throw IOException("OpenRouter TTS: empty audio (${bytes?.size ?: 0} bytes)")
                    }
                    // "pcm" normally comes back headerless, but the provider may wrap it in a WAV
                    // container; a RIFF header played as samples is a click at the wrong rate.
                    if (isWav(bytes)) return@use WavCodec.decodeWav(bytes)
                    val rate = RATE_REGEX.find(resp.header("Content-Type") ?: "")
                        ?.groupValues?.get(1)?.toIntOrNull() ?: DEFAULT_PCM_RATE
                    WavCodec.decodePcm16(bytes, rate)
                }
            }
        }

    companion object {
        private const val TAG = "OpenRouterTtsBackend"
        private val JSON_MEDIA = "application/json".toMediaType()
        private val RATE_REGEX = Regex("""\brate\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)
        private const val MIN_AUDIO_BYTES = 256
        private const val DEFAULT_PCM_RATE = 24_000
        // The error text names the reason (a data policy refusal lists every removed endpoint);
        // the cap only guards the log against a huge HTML error page.
        private const val MAX_ERROR_CHARS = 2_000

        // Successor of gemini-3.1-flash-tts-preview, which Google retires on 2026-11-17 (#423).
        // Same endpoint and voices; listed at openrouter.ai/api/v1/models?output_modalities=speech.
        // The catalog default (fast tier) is what an unset preference resolves to.
        const val GEMINI_MODEL = "google/" + OnlineProviderCatalog.GEMINI_FAST_MODEL

        /**
         * Maps an [OnlineProviderCatalog] Gemini model id (a bare Google id) to the OpenRouter id
         * this transport requests: OpenRouter addresses the same model behind the `google/` vendor
         * prefix, so the mapping is deterministic and total over the catalog's Gemini models.
         */
        fun openRouterModelId(catalogId: String): String = "google/$catalogId"

        private fun isWav(bytes: ByteArray): Boolean =
            bytes.size >= 12 &&
                String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE"
    }
}
