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
import java.util.concurrent.TimeUnit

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
) : OnlineTtsBackend {

    // Dedicated client with a hard wall-clock timeout: the router's coroutine timeout only
    // interrupts suspending calls, while OkHttp's blocking execute() needs its own cut-off.
    // Cloud TTS renders the whole sentence before answering, so a long sentence legitimately
    // takes well over the old 10 s cap.
    private val ttsHttp = http.newBuilder().callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS).build()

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
        "google|$MODEL|${voiceFor(gender)}|${languageCode(languageFor())}|wav"

    override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm =
        withContext(Dispatchers.IO) {
            val connection = connections.get(LlmConnectionResolver.ID_GOOGLE)
                ?: throw IOException("Gemini TTS: Google AI Studio key not configured")
            val voice = voiceFor(gender)
            val language = languageFor()
            Log.d(TAG, "synthesize model=$MODEL voice=$voice gender=$gender lang=${language.code} chars=${text.length}")
            val request = Request.Builder()
                .url(generateContentUrl(connection.baseUrl))
                .addHeader("x-goog-api-key", connection.apiKey)
                .post(requestBody(text, voice, language).toString().toRequestBody(JSON_MEDIA))
                .build()
            val body = ttsHttp.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val detail = raw.take(MAX_ERROR_CHARS).trim()
                    throw IOException(
                        if (detail.isEmpty()) "Gemini TTS HTTP ${resp.code}"
                        else "Gemini TTS HTTP ${resp.code}: $detail"
                    )
                }
                raw
            }
            decodeAudio(body)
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

        /** Same model family the OpenRouter `gemini` route serves; Google's id carries no vendor prefix. */
        const val MODEL = "gemini-3.8-flash-tts"

        private const val CALL_TIMEOUT_SEC = 15L
        private const val PCM_RATE = 24_000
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

        private fun isWav(bytes: ByteArray): Boolean =
            bytes.size >= 12 &&
                String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE"
    }
}
