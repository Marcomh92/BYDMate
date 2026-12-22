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
import okio.Buffer
import okio.BufferedSource
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/**
 * ElevenLabs streaming TTS (`/v1/text-to-speech/{voice}/stream`), paid tier, user-supplied key.
 *
 * The response is headerless PCM16LE at 24 kHz, so playback can start on the first bytes. One
 * request carries the FULL reply text of a message: the model renders the whole text as one
 * utterance, so prosody stays continuous without cross-request hints.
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

    /**
     * Resolves the API key, voice, model and language ONCE for [gender]; the returned bound
     * speech streams the full reply text of one message in a single request.
     */
    override suspend fun bind(gender: TtsGender): BoundSpeech {
        val apiKey = key()
        if (apiKey.isBlank()) throw IOException("ElevenLabs TTS: connection not configured")
        return BoundElevenLabs(apiKey, voiceFor(gender), modelFor(), languageFor())
    }

    private suspend fun key(): String = settingsRepository.getString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "")

    /** Reads the progressive PCM stream of one message; fails when it ended without audio. */
    private suspend fun readPcmStream(source: BufferedSource, messageId: Int, sink: SpeechChunkSink) {
        val decoder = Pcm16StreamDecoder(SAMPLE_RATE)
        val buffer = Buffer()
        var chunkIndex = 0
        var delivered = 0
        while (true) {
            // BufferedSource.read returns -1 at EOF; readByteArray(byteCount) would throw
            // EOFException on any tail shorter than the buffer.
            val read = source.read(buffer, READ_BUFFER_BYTES)
            if (read == -1L) break
            val bytes = buffer.readByteArray()
            val samples = decoder.feed(bytes)
            if (samples != null && samples.isNotEmpty()) {
                sink.onChunk(SpeechChunk(messageId, chunkIndex++, samples, SAMPLE_RATE))
                delivered++
            }
        }
        if (decoder.carriedBytes > 0) {
            Log.w(TAG, "stream ended with ${decoder.carriedBytes} unpaired PCM byte(s), dropped")
        }
        if (delivered == 0) throw IOException("ElevenLabs TTS: stream ended without audio")
    }

    /** One bound whole-message speech of the ElevenLabs transport: key, voice, model and locale
     *  resolved at [bind]. */
    private inner class BoundElevenLabs(
        private val apiKey: String,
        private val voice: String,
        private val model: String,
        private val language: VoiceLanguage,
    ) : BoundSpeech {
        override val backendId: String get() = this@ElevenLabsTtsBackend.id

        /** Carries the transport, model, voice, output format and locale so audio never replays
         *  across any of them. */
        override val identity: String =
            "elevenlabs|http|$model|$voice|pcm$SAMPLE_RATE|${language.code}"

        override val capabilities: StreamCapabilities =
            StreamCapabilities(SAMPLE_RATE, wholeMessagePerChunk = false)

        override suspend fun synthesize(text: String): TtsPcm =
            withContext(Dispatchers.IO) {
                val call = unaryHttp.newCall(httpRequest(baseUrl, jsonBody(text, model), voice, apiKey))
                callWithCancelWatcher(call) {
                    call.execute().use { resp ->
                        val bytes = readAudio(resp, apiKey)
                        if (bytes.size < MIN_AUDIO_BYTES) throw IOException("ElevenLabs TTS: empty audio (${bytes.size} bytes)")
                        WavCodec.decodePcm16(bytes, SAMPLE_RATE)
                    }
                }
            }

        /** Streams the whole message in one request; every failure throws [IOException] so the
         *  router's [PcmChunkQueue.produce] ends the queue on the error path too. */
        override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
            withContext(Dispatchers.IO) {
                val call = streamHttp.newCall(httpRequest(baseUrl, jsonBody(request.text, model), voice, apiKey))
                callWithCancelWatcher(call) {
                    call.execute().use { resp ->
                        readPcmStream(audioSource(resp, apiKey), request.messageId, sink)
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "ElevenLabsTts"
        private val JSON_MEDIA = "application/json".toMediaType()
        private const val SAMPLE_RATE = OnlineProviderCatalog.SAMPLE_RATE
        private const val READ_BUFFER_BYTES = 8_192L
        private const val MIN_AUDIO_BYTES = 256
        private const val MAX_ERROR_CHARS = 2_000
        // Error bodies are read as a bounded prefix (4 bytes per char covers UTF-8) so a huge
        // gateway error page is never buffered whole.
        private const val MAX_ERROR_BODY_BYTES = MAX_ERROR_CHARS * 4L

        private fun jsonBody(text: String, model: String): JSONObject = JSONObject().apply {
            put("text", text)
            put("model_id", model)
        }

        private fun httpRequest(baseUrl: String, payload: JSONObject, voice: String, apiKey: String): Request {
            val encodedVoice = URLEncoder.encode(voice, "UTF-8")
            val url = "$baseUrl/v1/text-to-speech/$encodedVoice/stream?output_format=pcm_$SAMPLE_RATE"
            return Request.Builder()
                .url(url)
                .addHeader("xi-api-key", apiKey)
                .addHeader("Accept", "audio/pcm")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
        }

        private fun audioSource(resp: Response, apiKey: String): BufferedSource {
            if (!resp.isSuccessful) throw httpError(resp, apiKey)
            return resp.body?.source() ?: throw IOException("ElevenLabs TTS: empty body")
        }

        private fun readAudio(resp: Response, apiKey: String): ByteArray {
            if (!resp.isSuccessful) throw httpError(resp, apiKey)
            return resp.body?.bytes() ?: throw IOException("ElevenLabs TTS: empty body")
        }

        /** Bounded, key-redacted HTTP error; the key travels in a header and is masked here in
         *  case a gateway echoes it in the body. Reads at most [MAX_ERROR_BODY_BYTES] of it. */
        private fun httpError(resp: Response, apiKey: String): IOException {
            val raw = runCatching { resp.peekBody(MAX_ERROR_BODY_BYTES).string() }.getOrNull().orEmpty()
            val redacted = if (apiKey.isBlank()) raw else raw.replace(apiKey, "[redacted]")
            val detail = redacted.take(MAX_ERROR_CHARS).trim()
            return IOException(
                if (detail.isEmpty()) "ElevenLabs TTS HTTP ${resp.code}"
                else "ElevenLabs TTS HTTP ${resp.code}: $detail"
            )
        }
    }
}
