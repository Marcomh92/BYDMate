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
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Base64

/**
 * Gemini speech synthesis authenticated by the user's Google AI Studio key, used when no
 * OpenRouter connection exists. It speaks the documented `generateContent` TTS shape (AUDIO
 * response modality, an explicit BCP-47 locale, and one prebuilt voice) and reads the base64
 * audio the model returns in `candidates[0].content.parts[0].inlineData` — 24 kHz mono 16-bit
 * WAV unless the provider answers raw PCM.
 *
 * The streaming path posts the FULL message text to `:streamGenerateContent?alt=sse` once:
 * Google streams headerless L16 PCM chunks (`inlineData.data`, rate in `inlineData.mimeType`)
 * as it generates, and the final event carries `candidates[0].finishReason` (or `[DONE]`). A
 * stream that reaches EOF without that terminator was truncated and fails; a `promptFeedback`
 * block reason and an SSE `error` object fail the request as well. Any non-blank `finishReason`
 * is the success terminator of the whole-message contract; a non-`STOP` value is logged but
 * does not fail the stream.
 *
 * Every failure is an [IOException] (or a [GoogleSetupException] for a 401/403 project
 * rejection) whose message is bounded and never carries the API key.
 */
class GoogleAiStudioTtsBackend(
    private val voiceFor: (TtsGender) -> String,
    private val languageFor: () -> VoiceLanguage,
    http: OkHttpClient,
    private val connections: LlmConnectionResolver,
    private val modelFor: () -> String = { MODEL },
) : OnlineTtsBackend {

    // Unary requests render the whole message before answering, so they get one bounded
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

    /**
     * Resolves the Google connection, model, voice and language ONCE; the returned bound speech
     * carries the identity and capabilities of that exact choice, so a speech never mixes two
     * connections or settings.
     */
    override suspend fun bind(gender: TtsGender): BoundSpeech {
        val connection = connections.get(LlmConnectionResolver.ID_GOOGLE)
            ?: throw IOException("Gemini TTS: Google AI Studio key not configured")
        return BoundGoogleTts(connection, modelFor(), voiceFor(gender), languageFor())
    }

    /** One bound speech of the Google-direct transport: every request field resolved at [bind]. */
    private inner class BoundGoogleTts(
        private val connection: LlmConnection,
        private val model: String,
        private val voice: String,
        private val language: VoiceLanguage,
    ) : BoundSpeech {
        override val backendId: String get() = this@GoogleAiStudioTtsBackend.id

        /** Carries the transport and the locale: the OpenRouter route produces different audio
         *  for the same voice, and the same phrase in another language is different audio again. */
        override val identity: String =
            "google|$model|$voice|${GoogleAiStudioTtsBackend.languageCode(language)}|pcm${GoogleAiStudioTtsBackend.PCM_RATE}"

        override val capabilities: StreamCapabilities =
            StreamCapabilities(GoogleAiStudioTtsBackend.PCM_RATE, wholeMessagePerChunk = false)

        override suspend fun synthesize(text: String): TtsPcm =
            withContext(Dispatchers.IO) {
                Log.d(TAG, "synthesize model=$model voice=$voice lang=${language.code} chars=${text.length}")
                val request = Request.Builder()
                    .url(GoogleAiStudioTtsBackend.generateContentUrl(connection.baseUrl, model))
                    .addHeader("x-goog-api-key", connection.apiKey)
                    .post(requestBody(text, voice, language).toString().toRequestBody(JSON_MEDIA))
                    .build()
                val call = ttsHttp.newCall(request)
                val body = callWithCancelWatcher(call) {
                    call.execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) throw httpError(resp.code, raw, connection.apiKey)
                        raw
                    }
                }
                decodeAudio(body, connection.apiKey)
            }

        override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
            withContext(Dispatchers.IO) {
                Log.d(
                    TAG,
                    "stream model=$model voice=$voice lang=${language.code} " +
                        "message=${request.messageId} chars=${request.text.length}",
                )
                val httpRequest = Request.Builder()
                    .url(GoogleAiStudioTtsBackend.streamGenerateContentUrl(connection.baseUrl, model))
                    .addHeader("x-goog-api-key", connection.apiKey)
                    .post(requestBody(request.text, voice, language).toString().toRequestBody(JSON_MEDIA))
                    .build()
                val call = streamHttp.newCall(httpRequest)
                callWithCancelWatcher(call) {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw httpError(resp.code, resp.body?.string().orEmpty(), connection.apiKey)
                        }
                        val source = resp.body?.source() ?: throw IOException("Gemini TTS: empty body")
                        readGeminiSse(source, request.messageId, connection.apiKey, sink)
                    }
                }
            }
        }
    }

    /** A Google project-setup rejection becomes a [GoogleSetupException] so the router can tell
     *  the driver the fix; any other status keeps a bounded, key-redacted message. */
    private fun httpError(code: Int, raw: String, apiKey: String): IOException {
        GoogleSetupReason.fromErrorBody(code, raw)?.let { return GoogleSetupException(it, code) }
        // The key travels in a header and is masked here in case a gateway echoes it in the body.
        val detail = redactKey(raw, apiKey).take(MAX_ERROR_CHARS).trim()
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

    /** Decodes a unary response: a WAV container uses its header rate, raw PCM the `rate=` of
     *  `inlineData.mimeType`. Undecodable audio fails with an [IOException], never a decoder
     *  runtime exception. */
    private fun decodeAudio(body: String, apiKey: String): TtsPcm {
        val inline = inlineAudio(body, apiKey)
        val encoded = inline.optText("data")
        if (encoded.isEmpty()) {
            throw IOException("Gemini TTS: response carried no audio")
        }
        val bytes = decodeBase64(encoded, "Gemini TTS: undecodable audio payload")
        if (bytes.size < MIN_AUDIO_BYTES) {
            throw IOException("Gemini TTS: empty audio (${bytes.size} bytes)")
        }
        if (isWav(bytes)) {
            return decodeWav(bytes)
        }
        return decodeRawPcm(bytes, inline.optText("mimeType"))
    }

    /** Decodes a WAV payload, mapping a decoder failure to an [IOException]. */
    private fun decodeWav(bytes: ByteArray): TtsPcm =
        runCatching { WavCodec.decodeWav(bytes) }
            .getOrElse { throw IOException("Gemini TTS: undecodable WAV audio", it) }

    private fun decodeRawPcm(bytes: ByteArray, mimeType: String): TtsPcm {
        val rate = parseSampleRate(mimeType)
            ?: throw IOException("Gemini TTS: response carries no sample rate")
        return runCatching { WavCodec.decodePcm16(bytes, rate) }
            .getOrElse { throw IOException("Gemini TTS: undecodable PCM audio", it) }
    }

    /** The unary `candidates[0].content.parts[0].inlineData`; a blocked prompt and a malformed
     *  or audio-less response fail with a bounded, key-redacted [IOException]. */
    private fun inlineAudio(body: String, apiKey: String): JSONObject {
        val json = parseResponseJson(body)
        val blocked = json.optJSONObject("promptFeedback")?.optText("blockReason").orEmpty()
        if (blocked.isNotBlank()) throw promptBlocked(blocked, apiKey)
        return json.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
            ?.optJSONObject(0)?.optJSONObject("inlineData")
            ?: throw IOException("Gemini TTS: response carried no audio")
    }

    /** Parses a unary response body, mapping malformed JSON to a bounded [IOException]. */
    private fun parseResponseJson(body: String): JSONObject =
        try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw IOException("Gemini TTS: malformed response", e)
        }

    companion object {
        /** Default Gemini TTS model (the fast tier, catalog default); Settings may pick quality instead. */
        const val MODEL = OnlineProviderCatalog.GEMINI_FAST_MODEL

        private const val PCM_RATE = OnlineProviderCatalog.SAMPLE_RATE
        private const val MIN_AUDIO_BYTES = 256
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

        /**
         * Sample rate named by an `inlineData.mimeType` (e.g. `audio/L16;codec=pcm;rate=24000`),
         * or null when the `rate=` parameter is absent or zero -- both are request failures,
         * never a silent fallback to a hard-coded rate.
         */
        internal fun parseSampleRate(mimeType: String): Int? =
            RATE_REGEX.find(mimeType)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }

        private fun isWav(bytes: ByteArray): Boolean =
            bytes.size >= 12 &&
                String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE"
    }
}

/** Per-stream decode/sink state of one Gemini SSE audio stream. */
private class GeminiSseState(val messageId: Int, val sink: SpeechChunkSink) {
    var decoder: Pcm16StreamDecoder? = null
    var sampleRate: Int = 0
    var chunkIndex: Int = 0
    var delivered: Int = 0
    var finished: Boolean = false
}

/**
 * Reads one Gemini SSE audio stream until its terminator (`finishReason` or `[DONE]`), emitting
 * PCM chunks as their events arrive. Events follow the SSE framing: one or more `data:` lines
 * are joined with newlines and dispatched on a blank line (or at EOF); comment lines and
 * `event:`/`id:`/`retry:` fields are ignored, and a leading UTF-8 BOM is stripped. A stream
 * that reaches EOF without a terminator was truncated and fails with an [IOException]; a
 * terminated stream without any audio fails too.
 */
private suspend fun readGeminiSse(
    source: BufferedSource,
    messageId: Int,
    apiKey: String,
    sink: SpeechChunkSink,
) {
    val state = GeminiSseState(messageId, sink)
    val dataLines = mutableListOf<String>()
    var firstLine = true
    while (!state.finished) {
        var line = source.readUtf8Line() ?: break
        if (firstLine) {
            line = line.removePrefix(UTF8_BOM)
            firstLine = false
        }
        val data = geminiSseData(line)
        if (data != null) {
            dataLines += data
        } else if (line.isEmpty() && dataLines.isNotEmpty()) {
            dispatchGeminiEvent(dataLines.joinToString("\n"), state, apiKey)
            dataLines.clear()
        }
    }
    if (!state.finished && dataLines.isNotEmpty()) {
        dispatchGeminiEvent(dataLines.joinToString("\n"), state, apiKey)
    }
    if (!state.finished) {
        throw IOException("Gemini TTS: stream ended before finishReason (truncated stream)")
    }
    val carried = state.decoder?.carriedBytes ?: 0
    if (carried > 0) {
        Log.w(TAG, "stream ended with $carried unpaired PCM byte(s), dropped")
    }
    if (state.delivered == 0) throw IOException("Gemini TTS: stream ended without audio")
}

/** The value of an SSE `data:` field (an optional single space after the colon is stripped), or
 *  null when [line] is not a data field. */
private fun geminiSseData(line: String): String? {
    if (!line.startsWith("data:")) return null
    val rest = line.removePrefix("data:")
    return if (rest.startsWith(" ")) rest.substring(1) else rest
}

/**
 * Handles one complete SSE event payload: `[DONE]`, an `error` object, a blocked prompt, audio
 * parts and the `finishReason` terminator. A blank payload is ignored.
 */
private suspend fun dispatchGeminiEvent(payload: String, state: GeminiSseState, apiKey: String) {
    if (payload.isBlank()) return
    if (payload.trim() == "[DONE]") {
        state.finished = true
        return
    }
    val event = runCatching { JSONObject(payload) }.getOrElse {
        throw IOException("Gemini TTS: malformed stream event", it)
    }
    val error = event.optJSONObject("error")
    val blocked = event.optJSONObject("promptFeedback")?.optText("blockReason").orEmpty()
    val failure = when {
        error != null -> streamError(error, payload, apiKey)
        blocked.isNotBlank() -> promptBlocked(blocked, apiKey)
        else -> null
    }
    if (failure != null) throw failure
    val candidate = event.optJSONArray("candidates")?.optJSONObject(0) ?: return
    candidate.optJSONObject("content")?.optJSONArray("parts")?.let { emitGeminiParts(it, state) }
    val finishReason = candidate.optText("finishReason")
    if (finishReason.isNotBlank()) {
        if (finishReason != FINISH_STOP) Log.w(TAG, "stream finished with finishReason=$finishReason")
        state.finished = true
    }
}

/** Maps an SSE `error` object to an [IOException]; an embedded 401/403 with a known Google
 *  setup reason becomes a [GoogleSetupException]. The message is bounded and never carries
 *  [apiKey]. */
private fun streamError(err: JSONObject, payload: String, apiKey: String): IOException {
    val code = err.optInt("code", 0)
    if (code == HTTP_UNAUTHORIZED || code == HTTP_FORBIDDEN) {
        GoogleSetupReason.fromErrorBody(code, payload)?.let { return GoogleSetupException(it, code) }
    }
    val raw = err.optText("message").ifBlank { err.toString() }
    val message = redactKey(raw, apiKey).take(MAX_ERROR_CHARS)
    return IOException("Gemini TTS stream error: $message")
}

private suspend fun emitGeminiParts(parts: JSONArray, state: GeminiSseState) {
    for (i in 0 until parts.length()) {
        val inline = parts.optJSONObject(i)?.optJSONObject("inlineData")
        val encoded = inline?.optText("data").orEmpty()
        if (inline != null && encoded.isNotEmpty()) emitInlineAudio(inline, encoded, state)
    }
}

private suspend fun emitInlineAudio(inline: JSONObject, encoded: String, state: GeminiSseState) {
    val rate = GoogleAiStudioTtsBackend.parseSampleRate(inline.optText("mimeType"))
        ?: throw IOException("Gemini TTS: audio chunk carries no sample rate")
    val decoder = state.decoder ?: Pcm16StreamDecoder(rate).also {
        state.decoder = it
        state.sampleRate = rate
    }
    if (rate != state.sampleRate) {
        throw IOException("Gemini TTS: stream sample rate changed from ${state.sampleRate} to $rate")
    }
    val bytes = decodeBase64(encoded, "Gemini TTS: undecodable stream payload")
    val samples = decoder.feed(bytes) ?: return
    if (samples.isEmpty()) return
    state.sink.onChunk(SpeechChunk(state.messageId, state.chunkIndex++, samples, state.sampleRate))
    state.delivered++
}

/** Decodes base64 audio, mapping a decoder failure to an [IOException] with [error]. */
private fun decodeBase64(encoded: String, error: String): ByteArray =
    runCatching { Base64.getDecoder().decode(encoded) }
        .getOrElse { throw IOException(error, it) }

/** Android's `optString` returns the literal "null" for an explicit JSON null; read text as absent. */
private fun JSONObject.optText(name: String): String = if (isNull(name)) "" else optString(name)

/** A provider-side prompt block: bounded and key-redacted like every other error message. */
private fun promptBlocked(reason: String, apiKey: String): IOException =
    IOException("Gemini TTS: prompt blocked (${redactKey(reason, apiKey).take(MAX_ERROR_CHARS)})")

private fun redactKey(text: String, apiKey: String): String =
    if (apiKey.isBlank()) text else text.replace(apiKey, "[redacted]")

private const val TAG = "GoogleAiStudioTts"
private const val MAX_ERROR_CHARS = 2_000
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val FINISH_STOP = "STOP"
private const val UTF8_BOM = "\uFEFF"
private val JSON_MEDIA = "application/json".toMediaType()
private val RATE_REGEX = Regex("""\brate\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)
