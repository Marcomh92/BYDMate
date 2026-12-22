package com.bydmate.app.voice.online

import android.util.Log
import com.bydmate.app.data.remote.HttpPrewarm
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

/**
 * MiniMax speech-2.8-turbo TTS, reachable through three interchangeable transports selected by
 * the `minimax_tts_provider` setting: MiniMax's own API ("official"), or the same model proxied
 * through fal.ai / Replicate for accounts without direct MiniMax access. fal and Replicate both
 * hand back a URL to the rendered audio rather than the bytes themselves and share a
 * fetch-and-decode step; only WAV downloads are supported there (mp3 decoding is out of scope).
 *
 * Official answers the whole message in one SSE stream, so its bound speech streams progressively
 * at a fixed chunk rate; fal and Replicate answer one unary WAV, so their bound speech reports no
 * stream capabilities. Provider, key, voice and language are captured at [bind], so one speech
 * never mixes transports.
 */
@Suppress("TooManyFunctions") // three transports plus the official SSE stream and their small helpers
class MiniMaxTtsBackend(
    private val http: OkHttpClient,
    private val settingsRepository: SettingsRepository,
    private val officialBaseUrl: String = "https://api.minimax.io",
    private val falBaseUrl: String = "https://fal.run",
    private val replicateBaseUrl: String = "https://api.replicate.com",
    private val languageFor: () -> VoiceLanguage = { VoiceLanguage.RU },
) : OnlineTtsBackend {

    override val id: String = OnlineProviderCatalog.MINIMAX

    private val streamHttp = http.forStreaming()
    private val unaryHttp = http.forUnary()

    override suspend fun configured(): Boolean = key().isNotBlank()

    override suspend fun prewarm() {
        if (!configured()) return
        val base = when (provider()) {
            PROVIDER_FAL -> falBaseUrl
            PROVIDER_REPLICATE -> replicateBaseUrl
            else -> officialBaseUrl
        }
        HttpPrewarm.fire(http, base)
    }

    private suspend fun key(): String = settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "")

    private suspend fun provider(): String =
        settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, PROVIDER_OFFICIAL)

    /**
     * Resolves key, transport, voice and language ONCE for [gender]; the returned bound speech
     * streams (official) or sends unary (fal/Replicate) the full reply text of one message.
     */
    override suspend fun bind(gender: TtsGender): BoundSpeech {
        val apiKey = key()
        if (apiKey.isBlank()) throw IOException("MiniMax TTS: connection not configured")
        val voice = if (gender == TtsGender.MALE) MALE_VOICE else FEMALE_VOICE
        return BoundMiniMax(apiKey, provider(), voice, languageFor())
    }

    /** One bound whole-message speech of the transport chosen at [bind]. */
    private inner class BoundMiniMax(
        private val apiKey: String,
        private val provider: String,
        private val voice: String,
        private val language: VoiceLanguage,
    ) : BoundSpeech {
        private val isProxy: Boolean = provider == PROVIDER_FAL || provider == PROVIDER_REPLICATE

        override val backendId: String get() = this@MiniMaxTtsBackend.id

        // Official renders raw PCM at a fixed rate, fal/Replicate a WAV each: transport and
        // output format are part of the identity. language_boost depends only on the text,
        // which the cache key carries.
        override val identity: String =
            if (isProxy) {
                "$provider|$MODEL|$voice|wav|${language.code}"
            } else {
                "$provider|$MODEL|$voice|pcm$OFFICIAL_SAMPLE_RATE|${language.code}"
            }

        // fal/Replicate hand back a URL to a rendered WAV: unary, nothing to stream.
        override val capabilities: StreamCapabilities? =
            if (isProxy) null else StreamCapabilities(OFFICIAL_SAMPLE_RATE, wholeMessagePerChunk = false)

        override suspend fun synthesize(text: String): TtsPcm =
            withContext(Dispatchers.IO) {
                when (provider) {
                    PROVIDER_FAL -> synthesizeFal(apiKey, text, voice)
                    PROVIDER_REPLICATE -> synthesizeReplicate(apiKey, text, voice)
                    else -> synthesizeOfficial(apiKey, text, voice)
                }
            }

        /** Official streams the whole message as SSE hex PCM chunks; the proxy transports report
         *  no capabilities and fall back to the default one-chunk delivery. Every failure throws
         *  [IOException] so the router's [PcmChunkQueue.produce] ends the queue on the error path
         *  too. */
        override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
            if (isProxy) {
                super<BoundSpeech>.synthesizeStream(request, sink)
                return
            }
            withContext(Dispatchers.IO) {
                val call = streamHttp.newCall(
                    officialRequest(apiKey, officialPayload(request.text, voice, stream = true))
                )
                callWithCancelWatcher(call) {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) throw httpError(resp, apiKey)
                        val source = resp.body?.source() ?: throw IOException("MiniMax TTS: empty body")
                        readAudioStream(source, SseStreamState(OFFICIAL_SAMPLE_RATE, request.messageId, apiKey, sink))
                    }
                }
            }
        }
    }

    /** Decode/sink state of one official SSE audio stream. */
    private class SseStreamState(
        val sampleRate: Int,
        val messageId: Int,
        val apiKey: String,
        val sink: SpeechChunkSink,
    ) {
        val decoder = Pcm16StreamDecoder(sampleRate)
        var chunkIndex = 0
        var delivered = 0
    }

    /** Official transport with `stream: true`: the response is SSE, one `data: {json}` event per
     *  hex PCM chunk, so the first chunk can play while the rest is still being synthesized. */
    private suspend fun readAudioStream(source: BufferedSource, state: SseStreamState) {
        val plain = StringBuilder()
        var done = false
        var eof = false
        while (!done && !eof) {
            val line = source.readUtf8Line()
            if (line == null) {
                eof = true
            } else if (line.startsWith("data:")) {
                done = handleEvent(line, state)
            } else {
                plain.append(line.trim())
            }
        }
        if (state.decoder.carriedBytes > 0) Log.w(TAG, "stream ended with ${state.decoder.carriedBytes} unpaired PCM byte(s), dropped")
        if (done && state.delivered > 0) return
        // Only status 2 confirms the message is complete: a connection closed after some audio
        // is a cut-off message, a mid-stream failure (never cached, remainder of the reply silent).
        if (state.delivered > 0) {
            Log.w(TAG, "stream ended without status 2 after ${state.delivered} chunk(s)")
            throw IOException("MiniMax TTS: stream ended before synthesis completed")
        }
        // HTTP 200 with a plain JSON body instead of SSE: an API error.
        runCatching { JSONObject(plain.toString()) }.getOrNull()?.optJSONObject("base_resp")?.let { checkBaseResp(it, state.apiKey) }
        throw IOException("MiniMax TTS: stream ended without audio")
    }

    /** Handles one SSE `data:` event; returns true when it carried the stream-done status. */
    private suspend fun handleEvent(line: String, state: SseStreamState): Boolean {
        val event = parseJson(line.removePrefix("data:").trim(), "stream event")
        event.optJSONObject("base_resp")?.let { checkBaseResp(it, state.apiKey) }
        val data = event.optJSONObject("data")
        if (data?.optInt("status") == STREAM_STATUS_DONE) return true
        val hex = data?.text("audio").orEmpty()
        if (hex.isEmpty()) return false
        val samples = state.decoder.feed(hexToBytes(hex))
        if (samples == null || samples.isEmpty()) return false
        state.sink.onChunk(SpeechChunk(state.messageId, state.chunkIndex++, samples, state.sampleRate))
        state.delivered++
        return false
    }

    private suspend fun synthesizeOfficial(key: String, text: String, voice: String): TtsPcm {
        val call = unaryHttp.newCall(officialRequest(key, officialPayload(text, voice, stream = false)))
        return callWithCancelWatcher(call) {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw httpError(resp, key)
                val raw = resp.body?.string() ?: throw IOException("MiniMax TTS: empty body")
                decodeOfficialBody(parseJson(raw, "response"), key)
            }
        }
    }

    /** Decodes the unary official response: a non-zero `base_resp` fails, `data.audio` is hex PCM. */
    private fun decodeOfficialBody(body: JSONObject, key: String): TtsPcm {
        body.optJSONObject("base_resp")?.let { checkBaseResp(it, key) }
        val hex = body.optJSONObject("data")?.text("audio").orEmpty()
        if (hex.isEmpty()) throw IOException("MiniMax TTS: response carried no audio")
        val pcm = WavCodec.decodePcm16(hexToBytes(hex), OFFICIAL_SAMPLE_RATE)
        if (pcm.samples.isEmpty()) throw IOException("MiniMax TTS: empty audio")
        return pcm
    }

    private fun officialPayload(text: String, voice: String, stream: Boolean) = JSONObject().apply {
        put("model", MODEL)
        put("text", text)
        put("voice_setting", JSONObject().put("voice_id", voice))
        // Tells the model the text is Russian instead of letting it guess per sentence (short
        // replies are where a guess goes wrong). Non-Cyrillic text, and Cyrillic with letters
        // Russian lacks (Belarusian/Ukrainian), keeps the old request untouched, so replies in
        // other interface languages sound as before.
        if (text.any { it in '\u0400'..'\u04FF' } && text.none { it in NON_RUSSIAN_CYRILLIC }) {
            put("language_boost", "Russian")
        }
        put(
            "audio_setting",
            JSONObject().apply {
                put("format", "pcm")
                put("sample_rate", OFFICIAL_SAMPLE_RATE)
                put("channel", 1)
            },
        )
        if (stream) {
            put("stream", true)
            put("stream_options", JSONObject().put("exclude_aggregated_audio", true))
        }
    }

    private fun officialRequest(key: String, payload: JSONObject): Request = Request.Builder()
        .url("$officialBaseUrl/v1/t2a_v2")
        .addHeader("Authorization", "Bearer $key")
        .post(payload.toString().toRequestBody(JSON_MEDIA))
        .build()

    private fun checkBaseResp(baseResp: JSONObject, key: String) {
        val statusCode = baseResp.optInt("status_code", 0)
        if (statusCode == 0) return
        val message = redactKey(baseResp.text("status_msg").orEmpty(), key).take(MAX_ERROR_CHARS).trim()
        throw IOException(
            if (message.isEmpty()) "MiniMax TTS error $statusCode" else "MiniMax TTS error $statusCode: $message"
        )
    }

    private suspend fun synthesizeFal(key: String, text: String, voice: String): TtsPcm {
        val payload = JSONObject().apply {
            put("text", text)
            put("voice_setting", JSONObject().put("voice_id", voice))
            put("output_format", "wav")
        }
        val request = Request.Builder()
            .url("$falBaseUrl/fal-ai/minimax/speech-2.8-turbo")
            .addHeader("Authorization", "Key $key")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        val audioUrl = postForAudioUrl(request, key) { body -> body.optJSONObject("audio")?.text("url") }
        return downloadWav(audioUrl)
    }

    private suspend fun synthesizeReplicate(key: String, text: String, voice: String): TtsPcm {
        val payload = JSONObject().apply {
            put(
                "input",
                JSONObject().apply {
                    put("text", text)
                    put("voice_id", voice)
                },
            )
        }
        val request = Request.Builder()
            .url("$replicateBaseUrl/v1/models/minimax/speech-2.8-turbo/predictions")
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Prefer", "wait")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        val audioUrl = postForAudioUrl(request, key) { body -> body.text("output") }
        return downloadWav(audioUrl)
    }

    private suspend fun postForAudioUrl(request: Request, key: String, audioUrlOf: (JSONObject) -> String?): String {
        val call = unaryHttp.newCall(request)
        return callWithCancelWatcher(call) {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw httpError(resp, key)
                audioUrlOfBody(resp.body?.string(), audioUrlOf)
            }
        }
    }

    /** Extracts the audio URL from a proxy response body; a missing body or URL fails. */
    private fun audioUrlOfBody(raw: String?, audioUrlOf: (JSONObject) -> String?): String {
        val body = parseJson(raw ?: throw IOException("MiniMax TTS: empty body"), "response")
        return audioUrlOf(body) ?: throw IOException("MiniMax TTS: response carried no audio URL")
    }

    private suspend fun downloadWav(url: String): TtsPcm {
        val request = Request.Builder().url(url).get().build()
        val call = unaryHttp.newCall(request)
        return callWithCancelWatcher(call) {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw httpError(resp, "")
                decodeWavAudio(resp.body?.bytes() ?: throw IOException("MiniMax TTS: empty body"))
            }
        }
    }

    /**
     * Decodes a downloaded WAV and enforces playable audio: non-empty samples at a positive rate.
     * The RIFF check runs before the decode so a non-WAV download keeps its "unsupported format"
     * message instead of being reported as a malformed WAV.
     */
    private fun decodeWavAudio(bytes: ByteArray): TtsPcm {
        val wav = requireWav(bytes)
        val pcm = runCatching { WavCodec.decodeWav(wav) }
            .getOrElse { throw IOException("MiniMax TTS: undecodable WAV audio", it) }
        if (pcm.samples.isEmpty() || pcm.sampleRate <= 0) {
            throw IOException("MiniMax TTS: invalid audio (samples=${pcm.samples.size}, rate=${pcm.sampleRate})")
        }
        return pcm
    }

    private fun requireWav(bytes: ByteArray): ByteArray {
        if (bytes.size < 4 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") {
            throw IOException("MiniMax TTS: unsupported format (expected WAV)")
        }
        return bytes
    }

    private fun hexToBytes(hex: String): ByteArray {
        if (hex.length % 2 != 0) {
            throw IOException("MiniMax TTS: audio hex has odd length (${hex.length})")
        }
        return ByteArray(hex.length / 2) { i ->
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi == -1 || lo == -1) {
                throw IOException("MiniMax TTS: audio hex has invalid character at index ${i * 2}")
            }
            ((hi shl 4) + lo).toByte()
        }
    }

    companion object {
        private const val TAG = "MiniMaxTts"
        private val JSON_MEDIA = "application/json".toMediaType()
        private const val OFFICIAL_SAMPLE_RATE = OnlineProviderCatalog.SAMPLE_RATE
        private const val STREAM_STATUS_DONE = 2
        private const val NON_RUSSIAN_CYRILLIC = "іўїєґІЎЇЄҐ"
        private const val MAX_ERROR_CHARS = 2_000
        // Error bodies are read as a bounded prefix (4 bytes per char covers UTF-8) so a huge
        // gateway error page is never buffered whole.
        private const val MAX_ERROR_BODY_BYTES = MAX_ERROR_CHARS * 4L

        private const val PROVIDER_OFFICIAL = "official"
        private const val PROVIDER_FAL = "fal"
        private const val PROVIDER_REPLICATE = "replicate"

        // MiniMax speech-2.8-turbo voice/model ids -- verify against provider docs on first on-car smoke.
        const val MALE_VOICE = "Russian_ReliableMan"
        const val FEMALE_VOICE = "Russian_BrightHeroine"
        const val MODEL = OnlineProviderCatalog.MINIMAX_MODEL

        /** Bounded, key-redacted HTTP error; the key travels in a header and is masked here in
         *  case a gateway echoes it in the body. Reads at most [MAX_ERROR_BODY_BYTES] of it. */
        private fun httpError(resp: Response, apiKey: String): IOException {
            val raw = runCatching { resp.peekBody(MAX_ERROR_BODY_BYTES).string() }.getOrNull().orEmpty()
            val detail = redactKey(raw, apiKey).take(MAX_ERROR_CHARS).trim()
            return IOException(
                if (detail.isEmpty()) "MiniMax TTS HTTP ${resp.code}" else "MiniMax TTS HTTP ${resp.code}: $detail"
            )
        }

        private fun redactKey(text: String, apiKey: String): String =
            if (apiKey.isBlank()) text else text.replace(apiKey, "[redacted]")

        private fun parseJson(raw: String, what: String): JSONObject = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            throw IOException("MiniMax TTS: malformed $what", e)
        }
    }
}

/** Reads a non-empty string field; Android's `optString` returns the literal "null" for a JSON null. */
private fun JSONObject.text(name: String): String? =
    if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }
