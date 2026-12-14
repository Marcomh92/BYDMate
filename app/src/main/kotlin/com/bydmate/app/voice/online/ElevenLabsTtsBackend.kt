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
import okio.Buffer
import okio.BufferedSource
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/**
 * ElevenLabs streaming TTS (`/v1/text-to-speech/{voice}/stream`), paid tier, user-supplied key.
 *
 * The response is headerless PCM16LE at 24 kHz, so playback can start on the first bytes. Each
 * request carries `previous_text`/`next_text` — the neighbouring clauses of the same reply — so
 * the model keeps prosody continuous across clause requests instead of restarting its intonation
 * at every clause boundary.
 */
class ElevenLabsTtsBackend(
    private val http: OkHttpClient,
    private val settingsRepository: SettingsRepository,
    private val voiceFor: (TtsGender) -> String,
    private val languageFor: () -> VoiceLanguage,
    private val modelFor: () -> String,
    private val baseUrl: String = "https://api.elevenlabs.io",
) : OnlineTtsBackend {

    private val streamHttp = http.forStreaming()
    private val unaryHttp = http.forUnary()

    override val id: String = OnlineProviderCatalog.ELEVENLABS

    override suspend fun configured(): Boolean = key().isNotBlank()

    override suspend fun prewarm() {
        if (configured()) HttpPrewarm.fire(streamHttp, baseUrl)
    }

    override suspend fun voiceIdentity(gender: TtsGender): String =
        "elevenlabs|http|${modelFor()}|${voiceFor(gender)}|pcm$SAMPLE_RATE|${languageFor().code}"

    override suspend fun streamCapabilities(): StreamCapabilities = StreamCapabilities(SAMPLE_RATE, wordAlignment = false)

    override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm =
        withContext(Dispatchers.IO) {
            val apiKey = requireKey()
            val call = unaryHttp.newCall(request(baseUrl, jsonBody(text, modelFor()), voiceFor(gender), apiKey))
            callWithCancelWatcher(call) {
                call.execute().use { resp ->
                    val bytes = readAudio(resp)
                    if (bytes.size < MIN_AUDIO_BYTES) throw IOException("ElevenLabs TTS: empty audio (${bytes.size} bytes)")
                    WavCodec.decodePcm16(bytes, SAMPLE_RATE)
                }
            }
        }

    override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
        withContext(Dispatchers.IO) {
            val apiKey = requireKey()
            val voice = request.voice.ifBlank { voiceFor(request.gender) }
            val call = streamHttp.newCall(request(baseUrl, streamBody(request, modelFor()), voice, apiKey))
            callWithCancelWatcher(call) {
                call.execute().use { resp ->
                    val source = audioSource(resp)
                    val decoder = Pcm16StreamDecoder(SAMPLE_RATE)
                    val buffer = Buffer()
                    var chunkIndex = 0
                    var delivered = 0
                    while (true) {
                        // BufferedSource.read returns -1 at EOF; readByteArray(byteCount) would
                        // throw EOFException on any tail shorter than the buffer.
                        val read = source.read(buffer, READ_BUFFER_BYTES)
                        if (read == -1L) break
                        val bytes = buffer.readByteArray()
                        val samples = decoder.feed(bytes)
                        if (samples != null && samples.isNotEmpty()) {
                            sink.onChunk(SpeechChunk(request.clauseId, chunkIndex++, samples, SAMPLE_RATE))
                            delivered++
                        }
                    }
                    if (decoder.carriedBytes > 0) {
                        Log.w(TAG, "stream ended with ${decoder.carriedBytes} unpaired PCM byte(s), dropped")
                    }
                    if (delivered == 0) throw IOException("ElevenLabs TTS: stream ended without audio")
                }
            }
        }
    }

    private suspend fun key(): String = settingsRepository.getString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "")

    private suspend fun requireKey(): String {
        val apiKey = key()
        if (apiKey.isBlank()) throw IOException("ElevenLabs TTS: connection not configured")
        return apiKey
    }

    companion object {
        private const val TAG = "ElevenLabsTts"
        private val JSON_MEDIA = "application/json".toMediaType()
        private const val SAMPLE_RATE = OnlineProviderCatalog.SAMPLE_RATE
        private const val READ_BUFFER_BYTES = 8_192L
        private const val MIN_AUDIO_BYTES = 256
        private const val MAX_ERROR_CHARS = 2_000

        private fun jsonBody(text: String, model: String): JSONObject = JSONObject().apply {
            put("text", text)
            put("model_id", model)
        }

        private fun streamBody(request: SpeechRequest, model: String): JSONObject = JSONObject().apply {
            put("text", request.text)
            put("model_id", request.model.ifBlank { model })
            request.previousText?.takeIf { it.isNotBlank() }?.let { put("previous_text", it) }
            request.nextText?.takeIf { it.isNotBlank() }?.let { put("next_text", it) }
        }

        private fun request(baseUrl: String, payload: JSONObject, voice: String, apiKey: String): Request {
            val encodedVoice = URLEncoder.encode(voice, "UTF-8")
            val url = "$baseUrl/v1/text-to-speech/$encodedVoice/stream?output_format=pcm_$SAMPLE_RATE"
            return Request.Builder()
                .url(url)
                .addHeader("xi-api-key", apiKey)
                .addHeader("Accept", "audio/pcm")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
        }

        private fun audioSource(resp: okhttp3.Response): BufferedSource {
            if (!resp.isSuccessful) throw httpError(resp)
            return resp.body?.source() ?: throw IOException("ElevenLabs TTS: empty body")
        }

        private fun readAudio(resp: okhttp3.Response): ByteArray {
            if (!resp.isSuccessful) throw httpError(resp)
            return resp.body?.bytes() ?: throw IOException("ElevenLabs TTS: empty body")
        }

        private fun httpError(resp: okhttp3.Response): IOException {
            val detail = runCatching { resp.body?.string() }.getOrNull()?.take(MAX_ERROR_CHARS)?.trim().orEmpty()
            return IOException(
                if (detail.isEmpty()) "ElevenLabs TTS HTTP ${resp.code}"
                else "ElevenLabs TTS HTTP ${resp.code}: $detail"
            )
        }
    }
}
