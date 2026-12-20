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
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Base64

/**
 * Gemini speech synthesis authenticated by the user's Google AI Studio key, used when no
 * OpenRouter connection exists. It speaks the documented `generateContent` TTS shape (AUDIO
 * response modality, an explicit BCP-47 locale, and one prebuilt voice) and reads the base64
 * audio the model returns in `candidates[0].content.parts[0].inlineData` — 24 kHz mono 16-bit
 * WAV unless the provider answers raw PCM.
 */
class GoogleAiStudioTtsBackend(
    private val voiceFor: (TtsGender) -> String,
    private val languageFor: () -> VoiceLanguage,
    http: OkHttpClient,
    private val connections: LlmConnectionResolver,
    private val modelFor: () -> String = { MODEL },
) : OnlineTtsBackend {

    // Unary requests render the whole clause before answering, so they get one bounded
    // whole-call budget; streaming requests use a per-read idle bound and no callTimeout, so
    // a long answer is never cut by a wall clock (the defect this path replaces).
    private val ttsHttp = http.forUnary()
    private val streamHttp = http.forStreaming()

    /** Always the `gemini` source: this class is one transport of it, never a source of its own. */
    override val id: String = OnlineVoiceCatalog.GEMINI

    override suspend fun configured(): Boolean =
        connections.get(LlmConnectionResolver.ID_GOOGLE) != null

    override suspend fun prewarm() {
        connections.get(LlmConnectionResolver.ID_GOOGLE)?.let { HttpPrewarm.fire(ttsHttp, GENERATE_HOST) }
    }

    /** Carries the transport and the locale: the OpenRouter route produces different audio for the
     *  same voice, and the same phrase in another language is different audio again, so a cached
     *  phrase must never replay across transports or languages. */
    override suspend fun voiceIdentity(gender: TtsGender): String =
        "google|${modelFor()}|${voiceFor(gender)}|${languageCode(languageFor())}|pcm$PCM_RATE"

    override suspend fun streamCapabilities(): StreamCapabilities = StreamCapabilities(PCM_RATE, wordAlignment = false)

    override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm =
        withContext(Dispatchers.IO) {
            val connection = connections.get(LlmConnectionResolver.ID_GOOGLE)
                ?: throw IOException("Gemini TTS: Google AI Studio key not configured")
            val voice = voiceFor(gender)
            val language = languageFor()
            val model = modelFor()
            Log.d(TAG, "synthesize model=$model voice=$voice gender=$gender lang=${language.code} chars=${text.length}")
            val request = Request.Builder()
                .url(generateContentUrl(connection.baseUrl, model))
                .addHeader("x-goog-api-key", connection.apiKey)
                .post(requestBody(text, voice, language).toString().toRequestBody(JSON_MEDIA))
                .build()
            val call = ttsHttp.newCall(request)
            val body = callWithCancelWatcher(call) {
                call.execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw httpError(resp.code, raw)
                    raw
                }
            }
            decodeAudio(body)
        }

    /** Streams one clause through `:streamGenerateContent?alt=sse`: Google emits base64 L16 PCM
     *  24 kHz mono per SSE event, so playback starts on the first event instead of waiting for a
     *  whole rendered clause. The stream has no overall wall clock; silence between events is
     *  bounded by the client's read timeout. */
    override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
        withContext(Dispatchers.IO) {
            val connection = connections.get(LlmConnectionResolver.ID_GOOGLE)
                ?: throw IOException("Gemini TTS: Google AI Studio key not configured")
            val voice = request.voice.ifBlank { voiceFor(request.gender) }
            val language = languageFor()
            val model = request.model.ifBlank { modelFor() }
            val httpRequest = Request.Builder()
                .url(streamGenerateContentUrl(connection.baseUrl, model))
                .addHeader("x-goog-api-key", connection.apiKey)
                .post(requestBody(request.text, voice, language).toString().toRequestBody(JSON_MEDIA))
                .build()
            val call = streamHttp.newCall(httpRequest)
            callWithCancelWatcher(call) {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw httpError(resp.code, resp.body?.string().orEmpty())
                    }
                    val source = resp.body?.source() ?: throw IOException("Gemini TTS: empty body")
                    readGeminiSse(source, request.clauseId, PCM_RATE, sink)
                }
            }
        }
    }

    private fun httpError(code: Int, raw: String): IOException {
        val detail = raw.take(MAX_ERROR_CHARS).trim()
        return IOException(
            if (detail.isEmpty()) "Gemini TTS HTTP $code" else "Gemini TTS HTTP $code: $detail"
        )
    }

    private fun requestBody(text: String, voice: String, language: VoiceLanguage): JSONObject = JSONObject().apply {
        put(
            "contents",
            JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", text)))
                }
            ),
        )
        put(
            "generationConfig",
            JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put(
                    "speechConfig",
                    JSONObject().apply {
                        // Optional per the docs, but naming the locale is what pins pronunciation
                        // and prosody to the assistant's language.
                        put("languageCode", languageCode(language))
                        put(
                            "voiceConfig",
                            JSONObject().apply {
                                // `prebuiltVoiceConfig.voiceName` is the form Google documents as
                                // still working for prebuilt voices on the 3.8 TTS models.
                                put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice))
                            },
                        )
                    },
                )
            },
        )
    }

    private fun decodeAudio(body: String): TtsPcm {
        val bytes = audioBytes(body)
        if (bytes.size < MIN_AUDIO_BYTES) {
            throw IOException("Gemini TTS: empty audio (${bytes.size} bytes)")
        }
        return if (isWav(bytes)) WavCodec.decodeWav(bytes) else WavCodec.decodePcm16(bytes, PCM_RATE)
    }

    /** Decoded audio from `candidates[0].content.parts[0].inlineData`. */
    private fun audioBytes(body: String): ByteArray {
        val inline = JSONObject(body)
            .optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
            ?.optJSONObject(0)?.optJSONObject("inlineData")
        val encoded = inline?.optString("data").orEmpty()
        if (encoded.isEmpty()) {
            throw IOException("Gemini TTS: response carried no audio")
        }
        return runCatching { Base64.getDecoder().decode(encoded) }
            .getOrElse { throw IOException("Gemini TTS: undecodable audio payload", it) }
    }

    companion object {
        private const val TAG = "GoogleAiStudioTts"
        private val JSON_MEDIA = "application/json".toMediaType()

        /** Default Gemini TTS model (the fast tier, catalog default); Settings may pick quality instead. */
        const val MODEL = OnlineProviderCatalog.GEMINI_FAST_MODEL

        private const val PCM_RATE = OnlineProviderCatalog.SAMPLE_RATE
        private const val MIN_AUDIO_BYTES = 256
        private const val MAX_ERROR_CHARS = 2_000
        private const val GENERATE_HOST = "https://generativelanguage.googleapis.com/v1beta"

        /**
         * BCP-47 locale Gemini should speak [language] in. Dutch is `nl-NL` on purpose: the
         * shared `nl` code would leave pronunciation to auto-detection, which is the case the
         * provider used to get wrong. Arabic stays region-free (`ar`, valid BCP-47) because the
         * regional Google codes like `ar-XA` are legacy Cloud-TTS variants, not Gemini tags.
         */
        internal fun languageCode(language: VoiceLanguage): String = when (language) {
            VoiceLanguage.RU -> "ru-RU"
            VoiceLanguage.EN -> "en-US"
            VoiceLanguage.ES -> "es-ES"
            VoiceLanguage.PL -> "pl-PL"
            VoiceLanguage.RO -> "ro-RO"
            VoiceLanguage.UK -> "uk-UA"
            VoiceLanguage.KK -> "kk-KZ"
            VoiceLanguage.UZ -> "uz-UZ"
            VoiceLanguage.AR -> "ar"
            VoiceLanguage.DE -> "de-DE"
            VoiceLanguage.TR -> "tr-TR"
            VoiceLanguage.NL -> "nl-NL"
        }

        /**
         * `.../v1beta/openai` (the chat-completions base the Google connection stores) becomes
         * `.../v1beta/models/<model>:generateContent`.
         */
        internal fun generateContentUrl(baseUrl: String, model: String = MODEL): String {
            val root = baseUrl.trim().trimEnd('/').removeSuffix("/openai")
            return "$root/models/$model:generateContent"
        }

        /** Streaming variant: `.../models/<model>:streamGenerateContent?alt=sse` (L16 PCM events). */
        internal fun streamGenerateContentUrl(baseUrl: String, model: String = MODEL): String {
            val root = baseUrl.trim().trimEnd('/').removeSuffix("/openai")
            return "$root/models/$model:streamGenerateContent?alt=sse"
        }

        private fun isWav(bytes: ByteArray): Boolean =
            bytes.size >= 12 &&
                String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE"
    }
}

/** Per-stream decode/sink state shared by the Gemini SSE line handlers. */
private class GeminiSseState(val clauseId: Int, val sampleRate: Int, val sink: SpeechChunkSink) {
    val decoder = Pcm16StreamDecoder(sampleRate)
    var chunkIndex = 0
    var delivered = 0
}

/** Reads one Gemini SSE audio stream; emits PCM chunks as their events arrive. */
private suspend fun readGeminiSse(
    source: okio.BufferedSource,
    clauseId: Int,
    sampleRate: Int,
    sink: SpeechChunkSink,
) {
    val state = GeminiSseState(clauseId, sampleRate, sink)
    var done = false
    while (!done) {
        val line = source.readUtf8Line()
        done = if (line == null) true else handleGeminiLine(line, state)
    }
    if (state.decoder.carriedBytes > 0) {
        Log.w(GEMINI_TAG, "stream ended with ${state.decoder.carriedBytes} unpaired PCM byte(s), dropped")
    }
    if (state.delivered == 0) throw IOException("Gemini TTS: stream ended without audio")
}

private suspend fun handleGeminiLine(line: String, state: GeminiSseState): Boolean {
    val payload = geminiSsePayload(line) ?: return false
    if (payload == "[DONE]") return true
    val parts = geminiParts(payload) ?: return false
    emitGeminiParts(parts, state)
    return false
}

private fun geminiSsePayload(line: String): String? {
    if (!line.startsWith("data:")) return null
    return line.removePrefix("data:").trim().ifEmpty { null }
}

private fun geminiParts(payload: String): JSONArray? {
    val event = runCatching { JSONObject(payload) }.getOrElse {
        throw IOException("Gemini TTS: malformed stream event", it)
    }
    event.optJSONObject("error")?.let { err ->
        val message = err.optString("message").ifBlank { err.toString() }.take(2_000)
        throw IOException("Gemini TTS stream error: $message")
    }
    return event.optJSONArray("candidates")?.optJSONObject(0)
        ?.optJSONObject("content")?.optJSONArray("parts")
}

private suspend fun emitGeminiParts(parts: JSONArray, state: GeminiSseState) {
    for (i in 0 until parts.length()) {
        val encoded = parts.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data").orEmpty()
        val samples = if (encoded.isEmpty()) null else decodeSseChunk(encoded, state.decoder)
        if (samples != null && samples.isNotEmpty()) {
            state.sink.onChunk(SpeechChunk(state.clauseId, state.chunkIndex++, samples, state.sampleRate))
            state.delivered++
        }
    }
}

private fun decodeSseChunk(encoded: String, decoder: Pcm16StreamDecoder): FloatArray? {
    val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrElse {
        throw IOException("Gemini TTS: undecodable stream payload", it)
    }
    return decoder.feed(bytes)
}

private const val GEMINI_TAG = "GoogleAiStudioTts"
