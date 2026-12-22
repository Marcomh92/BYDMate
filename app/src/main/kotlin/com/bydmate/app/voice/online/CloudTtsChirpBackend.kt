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
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Chirp 3: HD speech through the Cloud Text-to-Speech REST `v1/text:synthesize` endpoint,
 * authenticated with the user's existing Google (Gemini) API key (`x-goog-api-key`).
 *
 * The transport is unary: one request carries the FULL message text and answers with a base64
 * LINEAR16 24 kHz WAV. The bound speech reports [StreamCapabilities.wholeMessagePerChunk], so the
 * router allows the longer whole-call first-chunk budget, and relies on the default
 * [BoundSpeech.synthesizeStream], which delivers the single response as one chunk. Plain
 * `input.text` only — no SSML or markup.
 */
class CloudTtsChirpBackend(
    private val voiceFor: (TtsGender) -> String,
    private val languageFor: () -> VoiceLanguage,
    http: OkHttpClient,
    private val connections: LlmConnectionResolver,
) : OnlineTtsBackend {

    // Unary request shape: one bounded whole-call budget.
    private val ttsHttp = http.forUnary()
    private val resampledLogged = AtomicBoolean(false)

    override val id: String = OnlineProviderCatalog.CHIRP

    override suspend fun configured(): Boolean =
        connections.get(LlmConnectionResolver.ID_GOOGLE) != null

    override suspend fun prewarm() {
        connections.get(LlmConnectionResolver.ID_GOOGLE)?.let { HttpPrewarm.fire(ttsHttp, HOST) }
    }

    /**
     * Resolves the Google connection, voice and language ONCE for [gender]; the returned bound
     * speech sends the full reply text of one message in a single request.
     */
    override suspend fun bind(gender: TtsGender): BoundSpeech {
        val connection = connections.get(LlmConnectionResolver.ID_GOOGLE)
            ?: throw IOException("Chirp TTS: Google API key not configured")
        return BoundChirpTts(connection, voiceFor(gender), languageFor())
    }

    /** One bound whole-message speech of the Cloud Text-to-Speech transport. */
    private inner class BoundChirpTts(
        private val connection: LlmConnection,
        private val star: String,
        private val language: VoiceLanguage,
    ) : BoundSpeech {
        override val backendId: String get() = this@CloudTtsChirpBackend.id

        /**
         * The full Chirp voice name carries the locale, so a phrase must never replay across
         * languages or voices: `chirp|texttospeech|<locale>-Chirp3-HD-<Star>|linear16|24000`.
         */
        override val identity: String =
            "chirp|texttospeech|${fullVoiceName(star, language)}|linear16|$PCM_RATE"

        /** Whole-message-per-chunk: one response is one chunk, with the longer unary budget. */
        override val capabilities: StreamCapabilities =
            StreamCapabilities(PCM_RATE, wholeMessagePerChunk = true)

        override suspend fun synthesize(text: String): TtsPcm =
            withContext(Dispatchers.IO) { synthesizeWhole(text, connection, star, language) }
    }

    private suspend fun synthesizeWhole(
        text: String,
        connection: LlmConnection,
        star: String,
        language: VoiceLanguage,
    ): TtsPcm {
        val fullName = fullVoiceName(star, language)
        Log.d(TAG, "synthesize voice=$fullName lang=${language.code} chars=${text.length}")
        val payload = JSONObject().apply {
            put("input", JSONObject().put("text", text))
            put(
                "voice",
                JSONObject()
                    .put("languageCode", chirpLocale(language))
                    .put("name", fullName),
            )
            put(
                "audioConfig",
                JSONObject()
                    .put("audioEncoding", "LINEAR16")
                    .put("sampleRateHertz", PCM_RATE),
            )
        }
        val request = Request.Builder()
            .url(SYNTHESIZE_URL)
            .addHeader("x-goog-api-key", connection.apiKey)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        val call = ttsHttp.newCall(request)
        val body = callWithCancelWatcher(call) {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw httpError(resp, connection.apiKey)
                resp.body?.string().orEmpty()
            }
        }
        return normalizeRate(decodeResponse(body))
    }

    /** Decodes the base64 RIFF/WAVE payload; the WAV header's rate is authoritative. */
    private fun decodeResponse(body: String): TtsPcm {
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            chirpFailure("Chirp TTS: malformed response", e)
        }
        val encoded = json.optString("audioContent")
        if (encoded.isEmpty()) chirpFailure("Chirp TTS: response carried no audio")
        val bytes = runCatching { Base64.getDecoder().decode(encoded) }
            .getOrElse { chirpFailure("Chirp TTS: undecodable audio payload", it) }
        if (bytes.size < MIN_AUDIO_BYTES) chirpFailure("Chirp TTS: empty audio (${bytes.size} bytes)")
        val pcm = runCatching { WavCodec.decodeWav(bytes) }
            .getOrElse { chirpFailure("Chirp TTS: undecodable WAV audio", it) }
        if (pcm.samples.isEmpty()) chirpFailure("Chirp TTS: empty audio")
        return pcm
    }

    /** The reply must play at one rate: resample any WAV whose header disagrees with 24 kHz. */
    private fun normalizeRate(pcm: TtsPcm): TtsPcm {
        if (pcm.sampleRate <= 0) throw IOException("Chirp TTS: invalid WAV sample rate ${pcm.sampleRate}")
        if (pcm.sampleRate == PCM_RATE) return pcm
        if (resampledLogged.compareAndSet(false, true)) {
            Log.i(TAG, "Chirp TTS: resampling ${pcm.sampleRate} Hz WAV to $PCM_RATE Hz")
        }
        val resampler = PcmResampler(pcm.sampleRate, PCM_RATE)
        val head = resampler.process(pcm.samples)
        val tail = resampler.flush()
        val out = FloatArray(head.size + tail.size)
        head.copyInto(out, 0)
        tail.copyInto(out, head.size)
        return TtsPcm(out, PCM_RATE)
    }

    /** A Google project-setup rejection becomes a [GoogleSetupException] so the router can tell the
     *  driver the fix; any other status keeps a bounded, key-redacted message. The failed response
     *  is read only up to [MAX_ERROR_BODY_BYTES] so a huge error page is never buffered. */
    private fun httpError(resp: Response, apiKey: String): IOException {
        val raw = runCatching { resp.peekBody(MAX_ERROR_BODY_BYTES).string() }.getOrNull().orEmpty()
        GoogleSetupReason.fromErrorBody(resp.code, raw)?.let { return GoogleSetupException(it, resp.code) }
        // Bounded and redacted like GoogleAiStudioTtsBackend.httpError; the key travels in a
        // header and is masked here in case a gateway ever echoes it in the error body.
        val redacted = if (apiKey.isBlank()) raw else raw.replace(apiKey, "[redacted]")
        val detail = redacted.take(MAX_ERROR_CHARS).trim()
        return IOException(if (detail.isEmpty()) "Chirp TTS HTTP ${resp.code}" else "Chirp TTS HTTP ${resp.code}: $detail")
    }

    companion object {
        private const val TAG = "CloudTtsChirp"
        private const val HOST = "https://texttospeech.googleapis.com/v1"
        internal const val SYNTHESIZE_URL = "$HOST/text:synthesize"
        internal const val PCM_RATE = OnlineProviderCatalog.SAMPLE_RATE
        private const val MIN_AUDIO_BYTES = 256
        private const val MAX_ERROR_CHARS = 2_000
        // Error bodies are read as a bounded prefix (4 bytes per char covers UTF-8) so a huge
        // gateway error page is never buffered whole.
        private const val MAX_ERROR_BODY_BYTES = MAX_ERROR_CHARS * 4L
        private val JSON_MEDIA = "application/json".toMediaType()

        /**
         * Cloud Text-to-Speech locale for [language]. Arabic is the regional `ar-XA`, unlike
         * Gemini's region-free `ar`. KK and UZ have no Chirp 3: HD voices and the catalog policy
         * keeps them off this backend; `en-US` is only a safe last resort.
         */
        internal fun chirpLocale(language: VoiceLanguage): String = when (language) {
            VoiceLanguage.RU -> "ru-RU"
            VoiceLanguage.EN -> "en-US"
            VoiceLanguage.ES -> "es-ES"
            VoiceLanguage.PL -> "pl-PL"
            VoiceLanguage.RO -> "ro-RO"
            VoiceLanguage.UK -> "uk-UA"
            VoiceLanguage.AR -> "ar-XA"
            VoiceLanguage.DE -> "de-DE"
            VoiceLanguage.TR -> "tr-TR"
            VoiceLanguage.NL -> "nl-NL"
            VoiceLanguage.KK, VoiceLanguage.UZ -> "en-US"
        }

        /** Full Cloud TTS voice name: `<locale>-Chirp3-HD-<Star>`. */
        internal fun fullVoiceName(star: String, language: VoiceLanguage): String =
            "${chirpLocale(language)}-Chirp3-HD-$star"
    }
}

private fun chirpFailure(message: String, cause: Throwable? = null): Nothing =
    throw IOException(message, cause)
