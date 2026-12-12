package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender

/**
 * The `gemini` voice source across two transports: OpenRouter's `/audio/speech` whenever the
 * user has an OpenRouter connection (the route every existing install already uses), otherwise
 * Gemini directly through the Google AI Studio key. Both serve the same
 * [OnlineVoiceCatalog] voices, so the selected voice, its preference key and the `tts_source`
 * value are identical whichever transport answers.
 *
 * The decision is taken per call, because either key can be entered or cleared while the app
 * runs and the backend list itself is built once at injection time.
 */
class GeminiTtsBackend(
    private val openRouter: OnlineTtsBackend,
    private val google: OnlineTtsBackend,
) : OnlineTtsBackend {

    override val id: String = OnlineVoiceCatalog.GEMINI

    private suspend fun transport(): OnlineTtsBackend =
        if (openRouter.configured()) openRouter else google

    override suspend fun configured(): Boolean =
        openRouter.configured() || google.configured()

    override suspend fun voiceIdentity(gender: TtsGender): String? =
        transport().voiceIdentity(gender)

    override suspend fun prewarm() {
        transport().prewarm()
    }

    override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm =
        transport().synthesize(text, gender)

    override suspend fun streamSampleRate(): Int? = transport().streamSampleRate()

    override suspend fun synthesizeStream(text: String, gender: TtsGender, onChunk: (FloatArray) -> Unit) {
        transport().synthesizeStream(text, gender, onChunk)
    }
}
