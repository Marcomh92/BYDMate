package com.bydmate.app.voice.online

import com.bydmate.app.voice.VoiceLanguage

/**
 * One online speech-recognition client bound to its catalog provider id. Implementations own
 * their key check, non-blocking readiness cache and transcription call so adding a provider is
 * a catalog entry plus one client registration, not branches in every caller.
 */
interface OnlineSttClient {
    /** Stable provider id matching a [SttProviderCatalog] entry. */
    val providerId: String

    /**
     * Non-blocking availability cache read while picking the engine key. Updated by
     * [configured] and by each transcription attempt; never triggers I/O itself.
     */
    val lastKnownConfigured: Boolean

    /**
     * Live key probe for this provider. Performs the connection lookup and updates
     * [lastKnownConfigured] before returning.
     */
    suspend fun configured(): Boolean

    /**
     * Transcribes [samples] with [model] at [sampleRate]; null, blank, or a catalog pseudo-model
     * means the provider's own default for [language]. Returns failure on network, HTTP, parse,
     * or missing-connection errors; callers fall back using that failure.
     */
    suspend fun transcribe(
        samples: FloatArray,
        sampleRate: Int,
        language: VoiceLanguage,
        model: String? = null,
    ): Result<String>
}

/**
 * Single provider-id → (configured, ready, transcribe) lookup table built from the registered
 * [OnlineSttClient]s. The cloud engine policy and DI wiring read only this table.
 */
internal class SttProviderRuntime(clients: List<OnlineSttClient>) {
    private val byId: Map<String, OnlineSttClient> = clients.associateBy { it.providerId }

    suspend fun configured(providerId: String): Boolean =
        byId[providerId]?.configured() == true

    fun ready(providerId: String): Boolean =
        byId[providerId]?.lastKnownConfigured == true

    suspend fun transcribe(
        providerId: String,
        model: String,
        samples: FloatArray,
        sampleRate: Int,
        language: VoiceLanguage,
    ): Result<String> =
        byId[providerId]?.transcribe(samples, sampleRate, language, model)
            ?: Result.failure(IllegalArgumentException("unknown STT provider $providerId"))
}
