package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender

/**
 * The `gemini` voice source across two transports: Google-direct when the user has a Google AI
 * Studio key (takes precedence because it is the only route that streams), otherwise
 * OpenRouter's `/audio/speech`.
 *
 * [bind] resolves the transport ONCE for one reply or single speech and returns that transport's
 * [BoundSpeech]: identity, capabilities, unary synthesis and streaming of that speech all come
 * from the same transport and connection, so the phrase cache can never mix two transports or
 * their models under one key. Both serve the same [OnlineVoiceCatalog] voices, so the selected
 * voice, its preference key and the `tts_source` value are identical whichever transport
 * answers.
 *
 * The decision is taken at bind time, because either key can be entered or cleared while the
 * app runs and the backend list itself is built once at injection time.
 */
class GeminiTtsBackend(
    private val openRouter: OnlineTtsBackend,
    private val google: OnlineTtsBackend,
) : OnlineTtsBackend {

    override val id: String = OnlineVoiceCatalog.GEMINI

    override suspend fun configured(): Boolean =
        google.configured() || openRouter.configured()

    override suspend fun prewarm() {
        transport().prewarm()
    }

    /** Chooses the transport once and binds that transport; no later request re-decides. */
    override suspend fun bind(gender: TtsGender): BoundSpeech =
        transport().bind(gender)

    private suspend fun transport(): OnlineTtsBackend =
        if (google.configured()) google else openRouter
}
