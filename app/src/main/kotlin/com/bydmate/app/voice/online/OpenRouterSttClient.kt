package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.Base64

/**
 * OpenRouter speech-to-text client (`POST <baseUrl>/audio/transcriptions`) for online voice
 * languages, authenticated with the user's OpenRouter connection.
 */
class OpenRouterSttClient(
    http: OkHttpClient,
    private val connections: LlmConnectionResolver,
) : OnlineSttClient {
    private val transport = SttTransport(http)

    override val providerId: String = SttProviderCatalog.ID_OPENROUTER

    /** Non-blocking availability cache read by the cloud ASR engine's [cloudReady] gate. */
    @Volatile
    override var lastKnownConfigured: Boolean = true
        private set

    override suspend fun configured(): Boolean =
        (connections.get(LlmConnectionResolver.ID_OPENROUTER) != null).also {
            lastKnownConfigured = it
        }

    /** Recomputes [lastKnownConfigured] via [configured] on every emission of [changes]. */
    suspend fun follow(changes: Flow<*>) {
        changes.collect {
            runCatching { configured() }.onFailure { if (it is CancellationException) throw it }
        }
    }

    override suspend fun prewarm() {
        val connection = connections.get(LlmConnectionResolver.ID_OPENROUTER) ?: return
        transport.prewarm(connection.baseUrl, alreadyWarmedUrl = connections.primary()?.baseUrl)
    }

    /**
     * Transcribes [samples] with [model] (an OpenRouter STT slug; null, blank, or the catalog's
     * `auto` pseudo-model resolve to [modelFor] for [language]). [language] is sent as an
     * ISO-639-1 hint.
     */
    override suspend fun transcribe(
        samples: FloatArray,
        sampleRate: Int,
        language: VoiceLanguage,
        model: String?,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val connection = connections.get(LlmConnectionResolver.ID_OPENROUTER)
            if (connection == null) {
                lastKnownConfigured = false
                throw IOException("OpenRouter STT: connection not configured")
            }
            lastKnownConfigured = true
            val wav = WavCodec.encodeWav(samples, sampleRate)
            val selected = model?.takeIf {
                it.isNotBlank() && it != SttProviderCatalog.MODEL_AUTO
            } ?: modelFor(language)
            val payload = JSONObject().apply {
                put("model", selected)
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
            currentCoroutineContext()[SttRequestStats]?.let {
                it.provider = providerId
                it.model = selected
            }
            val rawBody = transport.post(request, "OpenRouter STT")
            val json = JSONObject(rawBody)
            if (json.isNull("text")) "" else json.optString("text", "").trim()
        }.onFailure { if (it is CancellationException) throw it }
    }

    companion object {
        const val STT_MODEL = SttProviderCatalog.OR_GEMINI_TRANSCRIBE_MODEL
        internal const val FAST_STT_MODEL = SttProviderCatalog.OR_GPT4O_MINI_MODEL
        internal const val CALL_TIMEOUT_SEC = SttTransport.CALL_TIMEOUT_SEC

        // Live check 2026-11-29: the fast model answers in ~1.6 s against ~3 s and is as exact on
        // these languages; on uk it garbles words, on kk it is far worse, and it rejects "uz".
        // Upstream deprecated it (shutdown 2027-02-26); kept as the legacy automatic default.
        private val FAST_LANGUAGES = setOf(
            VoiceLanguage.PL, VoiceLanguage.RO, VoiceLanguage.DE, VoiceLanguage.TR, VoiceLanguage.AR,
        )

        /**
         * Automatic model for [language]: Whisper turbo for Dutch (cheapest accurate option with a
         * forced `nl` hint), the legacy fast model for [FAST_LANGUAGES], otherwise the default.
         */
        internal fun modelFor(language: VoiceLanguage): String = when {
            language == VoiceLanguage.NL -> SttProviderCatalog.OR_WHISPER_TURBO_MODEL
            language in FAST_LANGUAGES -> FAST_STT_MODEL
            else -> STT_MODEL
        }
        private val JSON_MEDIA = "application/json".toMediaType()
    }
}
