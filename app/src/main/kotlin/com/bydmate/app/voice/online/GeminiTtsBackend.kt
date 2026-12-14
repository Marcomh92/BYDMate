package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender

/**
 * The `gemini` voice source across two transports: Google-direct when the user has a Google AI
 * Studio key (takes precedence because it is the only route that streams), otherwise
 * OpenRouter's `/audio/speech`. One transport is chosen per call and used for identity, unary
 * synthesis, streaming and capabilities alike, so the phrase cache can never mix two transports
 * or their models under one key. Both serve the same [OnlineVoiceCatalog] voices, so the
 * selected voice, its preference key and the `tts_source` value are identical whichever
 * transport answers.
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
        if (google.configured()) google else openRouter

    override suspend fun configured(): Boolean =
        google.configured() || openRouter.configured()

    override suspend fun voiceIdentity(gender: TtsGender): String? =
        transport().voiceIdentity(gender)

    override suspend fun prewarm() {
        transport().prewarm()
    }

    override suspend fun synthesize(text: String, gender: TtsGender): TtsPcm =
        transport().synthesize(text, gender)

    override suspend fun streamSampleRate(): Int? = streamCapabilities()?.sampleRate

    override suspend fun streamCapabilities(): StreamCapabilities? =
        transport().streamCapabilities()

    override suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
        transport().synthesizeStream(request, sink)
    }

    override suspend fun synthesizeStream(text: String, gender: TtsGender, onChunk: (FloatArray) -> Unit) {
        transport().synthesizeStream(text, gender, onChunk)
    }
}
