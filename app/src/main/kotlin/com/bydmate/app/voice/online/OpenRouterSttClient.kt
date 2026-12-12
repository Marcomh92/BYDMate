package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * OpenRouter speech-to-text client (`POST <baseUrl>/audio/transcriptions`) for online voice
 * languages, authenticated with the user's OpenRouter connection.
 */
class OpenRouterSttClient(
    http: OkHttpClient,
    private val connections: LlmConnectionResolver,
) {
    // Dedicated client with a per-utterance wall-clock cap so one slow/stalled upload never
    // hangs the continuous voice session.
    private val sttHttp = http.newBuilder().callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS).build()

    /** Non-blocking availability cache read by the cloud ASR engine's [cloudReady] gate. */
    @Volatile
    var lastKnownConfigured: Boolean = true
        private set

    suspend fun configured(): Boolean =
        (connections.get(LlmConnectionResolver.ID_OPENROUTER) != null).also {
            lastKnownConfigured = it
        }

    /** Recomputes [lastKnownConfigured] via [configured] on every emission of [changes]. */
    suspend fun follow(changes: Flow<*>) {
        changes.collect {
            runCatching { configured() }.onFailure { if (it is CancellationException) throw it }
        }
    }

    suspend fun transcribe(
        samples: FloatArray,
        sampleRate: Int,
        language: VoiceLanguage,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val connection = connections.get(LlmConnectionResolver.ID_OPENROUTER)
            if (connection == null) {
                lastKnownConfigured = false
                throw IOException("OpenRouter STT: connection not configured")
            }
            lastKnownConfigured = true
            val wav = WavCodec.encodeWav(samples, sampleRate)
            val payload = JSONObject().apply {
                put("model", modelFor(language))
                put(
                    "input_audio",
                    JSONObject().apply {
                        put("data", Base64.getEncoder().encodeToString(wav))
                        put("format", "wav")
                    },
                )
                put("language", language.code)
            }
            val url = "${connection.baseUrl.trimEnd('/')}/audio/transcriptions"
            val request = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer ${connection.apiKey}")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            val rawBody = sttHttp.awaitCall(request) { "OpenRouter STT HTTP ${it.code}" }
            val json = JSONObject(rawBody)
            if (json.isNull("text")) "" else json.optString("text", "").trim()
        }.onFailure { if (it is CancellationException) throw it }
    }

    companion object {
        const val STT_MODEL = "google/gemini-3.5-transcribe"
        internal const val FAST_STT_MODEL = "openai/gpt-4o-mini-transcribe"
        internal const val CALL_TIMEOUT_SEC = 10L

        // Live check 2026-11-29: the fast model answers in ~1.6 s against ~3 s and is as exact on
        // these languages; on uk it garbles words, on kk it is far worse, and it rejects "uz".
        private val FAST_LANGUAGES = setOf(
            VoiceLanguage.PL, VoiceLanguage.RO, VoiceLanguage.DE, VoiceLanguage.TR, VoiceLanguage.AR,
        )

        internal fun modelFor(language: VoiceLanguage): String =
            if (language in FAST_LANGUAGES) FAST_STT_MODEL else STT_MODEL
        private val JSON_MEDIA = "application/json".toMediaType()
    }
}
