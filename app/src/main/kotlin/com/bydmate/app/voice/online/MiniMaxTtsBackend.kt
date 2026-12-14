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
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import org.json.JSONObject
import java.io.IOException

/**
 * MiniMax speech-2.8-turbo TTS, reachable through three interchangeable transports selected by
 * the `minimax_tts_provider` setting: MiniMax's own API ("official"), or the same model proxied
 * through fal.ai / Replicate for accounts without direct MiniMax access. fal and Replicate both
 * hand back a URL to the rendered audio rather than the bytes themselves and share a
 * fetch-and-decode step; only WAV downloads are supported there (mp3 decoding is out of scope).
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

    override suspend fun configured(): Boolean =
        settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "").isNotBlank()

    override suspend fun prewarm() {
        if (!configured()) return
        val base = when (settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, PROVIDER_OFFICIAL)) {
            PROVIDER_FAL -> falBaseUrl
            PROVIDER_REPLICATE -> replicateBaseUrl
            else -> officialBaseUrl
        }
        HttpPrewarm.fire(http, base)
    }

    // Official renders raw PCM at a fixed rate, fal/Replicate a WAV each: the transport is part
    // of the identity. language_boost depends only on the text, which the cache key carries.
    override suspend fun voiceIdentity(gender: TtsGender): String {
        val provider = settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, PROVIDER_OFFICIAL)
        val format = if (provider == PROVIDER_FAL || provider == PROVIDER_REPLICATE) "wav" else "pcm$OFFICIAL_SAMPLE_RATE"
        return "$provider|$MODEL|${if (gender == TtsGender.MALE) MALE_VOICE else FEMALE_VOICE}|$format|${languageFor().code}"
    }

    override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm =
        withContext(Dispatchers.IO) {
            val key = settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "")
            if (key.isBlank()) throw IOException("MiniMax TTS: connection not configured")
            val voice = if (gender == TtsGender.MALE) MALE_VOICE else FEMALE_VOICE
            val provider = settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, PROVIDER_OFFICIAL)
            when (provider) {
                PROVIDER_FAL -> synthesizeFal(key, text, voice)
                PROVIDER_REPLICATE -> synthesizeReplicate(key, text, voice)
                else -> synthesizeOfficial(key, text, voice)
            }
        }

    override suspend fun streamSampleRate(): Int? =
        when (settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, PROVIDER_OFFICIAL)) {
            PROVIDER_FAL, PROVIDER_REPLICATE -> null
            else -> OFFICIAL_SAMPLE_RATE
        }

    override suspend fun streamCapabilities(): StreamCapabilities? =
        streamSampleRate()?.let { StreamCapabilities(it, wordAlignment = false) }

    override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
        streamClause(request.text, request.gender, request.clauseId, sink)
    }

    /** Official transport with `stream: true`: the response is SSE, one `data: {json}` event per
     *  hex PCM chunk, so the first chunk can play while the rest is still being synthesized. */
    override suspend fun synthesizeStream(text: String, gender: TtsGender, onChunk: (FloatArray) -> Unit) {
        streamClause(text, gender, clauseId = -1, sink = { chunk -> onChunk(chunk.samples) })
    }

    private suspend fun streamClause(text: String, gender: TtsGender, clauseId: Int, sink: SpeechChunkSink) {
        if (streamSampleRate() == null) {
            val pcm = synthesize(text, gender)
            if (pcm.samples.isEmpty()) throw IOException("MiniMax TTS: empty audio")
            sink.onChunk(SpeechChunk(clauseId, 0, pcm.samples, pcm.sampleRate))
            return
        }
        withContext(Dispatchers.IO) {
            val key = settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "")
            if (key.isBlank()) throw IOException("MiniMax TTS: connection not configured")
            val voice = if (gender == TtsGender.MALE) MALE_VOICE else FEMALE_VOICE
            val call = streamHttp.newCall(officialRequest(key, officialPayload(text, voice, stream = true)))
            callWithCancelWatcher(call) {
                call.execute().use { resp -> readAudioStream(streamSource(resp), clauseId, sink) }
            }
        }
    }

    private fun streamSource(resp: Response): BufferedSource {
        if (!resp.isSuccessful) throw IOException("MiniMax TTS HTTP ${resp.code}")
        return resp.body?.source() ?: throw IOException("MiniMax TTS: empty body")
    }

    private suspend fun readAudioStream(
        source: BufferedSource,
        clauseId: Int,
        sink: SpeechChunkSink,
    ) {
        val decoder = Pcm16StreamDecoder(OFFICIAL_SAMPLE_RATE)
        val plain = StringBuilder()
        var done = false
        var eof = false
        var delivered = 0
        var chunkIndex = 0
        while (!done && !eof) {
            val line = source.readUtf8Line()
            if (line == null) {
                eof = true
            } else if (line.startsWith("data:")) {
                val result = handleEvent(line, decoder, clauseId, chunkIndex, sink)
                done = result.done
                if (result.emitted > 0) {
                    chunkIndex++
                    delivered++
                }
            } else {
                plain.append(line.trim())
            }
        }
        if (decoder.carriedBytes > 0) Log.w(TAG, "stream ended with ${decoder.carriedBytes} unpaired PCM byte(s), dropped")
        if (done && delivered > 0) return
        // Only status 2 confirms the sentence is complete: a connection closed after some audio
        // is a cut-off sentence, a mid-stream failure (never cached, rest of the reply silent).
        if (delivered > 0) {
            Log.w(TAG, "stream ended without status 2 after $delivered chunk(s)")
            throw IOException("MiniMax TTS: stream ended before synthesis completed")
        }
        // HTTP 200 with a plain JSON body instead of SSE: an API error.
        runCatching { JSONObject(plain.toString()) }.getOrNull()?.optJSONObject("base_resp")?.let(::checkBaseResp)
        throw IOException("MiniMax TTS: stream ended without audio")
    }

    private suspend fun handleEvent(
        line: String,
        decoder: Pcm16StreamDecoder,
        clauseId: Int,
        chunkIndex: Int,
        sink: SpeechChunkSink,
    ): EventResult {
        val event = JSONObject(line.removePrefix("data:").trim())
        event.optJSONObject("base_resp")?.let(::checkBaseResp)
        val data = event.optJSONObject("data")
        if (data?.optInt("status") == STREAM_STATUS_DONE) return EventResult(done = true, emitted = 0)
        val samples = data?.optString("audio").orEmpty()
            .takeIf { it.isNotEmpty() }
            ?.let { decoder.feed(hexToBytes(it)) }
        if (samples == null || samples.isEmpty()) return EventResult(done = false, emitted = 0)
        sink.onChunk(SpeechChunk(clauseId, chunkIndex, samples, OFFICIAL_SAMPLE_RATE))
        return EventResult(done = false, emitted = 1)
    }

    private class EventResult(val done: Boolean, val emitted: Int)

    private suspend fun synthesizeOfficial(key: String, text: String, voice: String): TtsPcm {
        val call = unaryHttp.newCall(officialRequest(key, officialPayload(text, voice, stream = false)))
        return callWithCancelWatcher(call) {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("MiniMax TTS HTTP ${resp.code}")
                val body = JSONObject(resp.body?.string() ?: throw IOException("MiniMax TTS: empty body"))
                checkBaseResp(body.getJSONObject("base_resp"))
                val bytes = hexToBytes(body.getJSONObject("data").getString("audio"))
                WavCodec.decodePcm16(bytes, OFFICIAL_SAMPLE_RATE)
            }
        }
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

    private fun checkBaseResp(baseResp: JSONObject) {
        val statusCode = baseResp.getInt("status_code")
        if (statusCode != 0) {
            throw IOException("MiniMax TTS error $statusCode: ${baseResp.optString("status_msg")}")
        }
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
        val audioUrl = postForAudioUrl(request) { JSONObject(it).getJSONObject("audio").getString("url") }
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
        val audioUrl = postForAudioUrl(request) { JSONObject(it).getString("output") }
        return downloadWav(audioUrl)
    }

    private suspend fun postForAudioUrl(request: Request, audioUrlOf: (String) -> String): String {
        val call = unaryHttp.newCall(request)
        return callWithCancelWatcher(call) {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("MiniMax TTS HTTP ${resp.code}")
                val body = resp.body?.string() ?: throw IOException("MiniMax TTS: empty body")
                audioUrlOf(body)
            }
        }
    }

    private suspend fun downloadWav(url: String): TtsPcm {
        val request = Request.Builder().url(url).get().build()
        val call = unaryHttp.newCall(request)
        return callWithCancelWatcher(call) {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("MiniMax TTS HTTP ${resp.code}")
                val bytes = resp.body?.bytes() ?: throw IOException("MiniMax TTS: empty body")
                WavCodec.decodeWav(requireWav(bytes))
            }
        }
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

        private const val PROVIDER_OFFICIAL = "official"
        private const val PROVIDER_FAL = "fal"
        private const val PROVIDER_REPLICATE = "replicate"

        // MiniMax speech-2.8-turbo voice/model ids -- verify against provider docs on first on-car smoke.
        const val MALE_VOICE = "Russian_ReliableMan"
        const val FEMALE_VOICE = "Russian_BrightHeroine"
        const val MODEL = OnlineProviderCatalog.MINIMAX_MODEL
    }
}
