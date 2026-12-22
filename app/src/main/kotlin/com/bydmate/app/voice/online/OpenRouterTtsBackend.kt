package com.bydmate.app.voice.online

import android.util.Log
import com.bydmate.app.agent.LlmConnection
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
 * The transport is unary: one request carries the full reply text and answers with the whole
 * audio, so [bind] reports no stream capabilities and the router plays the single
 * [BoundSpeech.synthesize] result of the bound connection.
 *
 * [model] is the static fallback; [modelFor] (when supplied) resolves the model for each new
 * speech at [bind], so a user-facing model preference takes effect without rebuilding the backend
 * list. Connection, model, voice and language are all captured there, so one speech can never mix
 * two of them.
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

    /**
     * Resolves the OpenRouter connection, model, voice and language ONCE for [gender]; the
     * returned bound speech sends the full reply text of one message in a single request.
     */
    override suspend fun bind(gender: TtsGender): BoundSpeech {
        val connection = connections.get(LlmConnectionResolver.ID_OPENROUTER)
            ?: throw IOException("OpenRouter TTS: connection not configured")
        return BoundOpenRouterTts(connection, effectiveModel(), voiceFor(gender), languageFor())
    }

    /**
     * A provider or gateway error keeps its reason within [MAX_ERROR_CHARS] (a data policy
     * refusal names the cause the router classifies); the key is masked in case the body
     * echoes it.
     */
    private fun httpError(code: Int, raw: String, apiKey: String): IOException {
        val redacted = if (apiKey.isBlank()) raw else raw.replace(apiKey, "[redacted]")
        val detail = redacted.take(MAX_ERROR_CHARS).trim()
        return IOException(
            if (detail.isEmpty()) "OpenRouter TTS HTTP $code" else "OpenRouter TTS HTTP $code: $detail"
        )
    }

    /**
     * Sample rate for a headerless PCM answer: the `rate=` parameter of the response
     * `Content-Type`, or [DEFAULT_PCM_RATE] when the header names none. A `rate=` parameter that
     * is not a positive integer fails instead of guessing.
     */
    private fun pcmRate(contentType: String?): Int {
        val raw = RATE_REGEX.find(contentType ?: "")?.groupValues?.get(1) ?: return DEFAULT_PCM_RATE
        return raw.trim('"').toIntOrNull()?.takeIf { it > 0 }
            ?: throw IOException("OpenRouter TTS: invalid sample rate")
    }

    /** Decodes a WAV answer; malformed or non-PCM16 audio fails as [IOException]. */
    private fun decodeWavAudio(bytes: ByteArray): TtsPcm =
        runCatching { WavCodec.decodeWav(bytes) }
            .getOrElse { throw IOException("OpenRouter TTS: undecodable WAV audio", it) }

    /** Enforces the unary contract on a decoded answer: non-empty samples at a positive rate. */
    private fun requirePlayable(pcm: TtsPcm): TtsPcm {
        if (pcm.samples.isEmpty() || pcm.sampleRate <= 0) {
            throw IOException("OpenRouter TTS: invalid audio (samples=${pcm.samples.size}, rate=${pcm.sampleRate})")
        }
        return pcm
    }

    /** One bound whole-message speech of the OpenRouter transport: every request field resolved at [bind]. */
    private inner class BoundOpenRouterTts(
        private val connection: LlmConnection,
        private val model: String,
        private val voice: String,
        private val language: VoiceLanguage,
    ) : BoundSpeech {
        override val backendId: String get() = this@OpenRouterTtsBackend.id

        /** Carries the transport and the locale: the same voice on another transport or in
         *  another language is different audio. */
        override val identity: String =
            "openrouter|$model|$voice|pcm|${language.code}"

        /** Unary: one response carries the whole message, so there is nothing to stream. */
        override val capabilities: StreamCapabilities? = null

        override suspend fun synthesize(text: String): TtsPcm =
            withContext(Dispatchers.IO) {
                Log.d(TAG, "synthesize id=$backendId model=$model voice=$voice chars=${text.length}")
                val payload = JSONObject().apply {
                    put("model", model)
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
                            val raw = runCatching { resp.peekBody(MAX_ERROR_BODY_BYTES).string() }
                                .getOrNull().orEmpty()
                            throw httpError(resp.code, raw, connection.apiKey)
                        }
                        val bytes = resp.body?.bytes()
                        if (bytes == null || bytes.size < MIN_AUDIO_BYTES) {
                            throw IOException("OpenRouter TTS: empty audio (${bytes?.size ?: 0} bytes)")
                        }
                        // "pcm" normally comes back headerless, but the provider may wrap it in a
                        // WAV container; a RIFF header played as samples is a click at the wrong rate.
                        val pcm = if (isWav(bytes)) {
                            decodeWavAudio(bytes)
                        } else {
                            WavCodec.decodePcm16(bytes, pcmRate(resp.header("Content-Type")))
                        }
                        requirePlayable(pcm)
                    }
                }
            }
    }

    companion object {
        private const val TAG = "OpenRouterTtsBackend"
        private val JSON_MEDIA = "application/json".toMediaType()
        private val RATE_REGEX = Regex("""\brate\s*=\s*([^;\s]+)""", RegexOption.IGNORE_CASE)
        private const val MIN_AUDIO_BYTES = 256
        private const val DEFAULT_PCM_RATE = 24_000
        // The error text names the reason (a data policy refusal lists every removed endpoint);
        // the cap only guards the log against a huge HTML error page.
        private const val MAX_ERROR_CHARS = 2_000
        // Error bodies are read as a bounded prefix (4 bytes per char covers UTF-8) so a huge
        // gateway error page is never buffered whole.
        private const val MAX_ERROR_BODY_BYTES = MAX_ERROR_CHARS * 4L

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
