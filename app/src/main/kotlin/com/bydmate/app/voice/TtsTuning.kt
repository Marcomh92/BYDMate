package com.bydmate.app.voice

/** Pure mapping from the Settings sliders to sherpa-onnx VITS synthesis parameters.
 *  Kept separate from [SherpaTtsEngine] so the mapping itself is unit-testable without
 *  the JNI-backed OfflineTts. */
object TtsTuning {
    /** Bump whenever a profile below changes: the offline PCM cache key carries it, so
     *  previously synthesized samples are not replayed with the old tuning. */
    const val VERSION = 2

    // Dutch Piper voices (pim/nathalie/alex/ronnie) are lively enough to sound robotic
    // with the Russian lower-noise mapping; a higher noiseScale and a lower noiseScaleW
    // give more natural intonation while keeping the rhythm stable at the slider default 33.
    private const val NL_NOISE_BASE = 0.32f
    private const val NL_NOISE_PER = 0.005f
    private const val NL_NOISE_W_BASE = 0.22f
    private const val NL_NOISE_W_PER = 0.003f
    private const val NL_SPEED_FACTOR = 0.95f

    // rdh (fp32 Flemish) is more stochastic than the rdh-finetuned int8 voices, so its
    // profile keeps noiseScale/noiseScaleW slightly lower; its speed factor stays closer to
    // the nominal rate (0.97 vs 0.95 for the finetuned Dutch voices).
    private const val RDH_NOISE_BASE = 0.28f
    private const val RDH_NOISE_PER = 0.0045f
    private const val RDH_NOISE_W_BASE = 0.20f
    private const val RDH_NOISE_W_PER = 0.003f
    private const val RDH_SPEED_FACTOR = 0.97f

    // UI slider 0..100 -> VITS noiseScale 0.2..0.8 (default 33 -> 0.398, chosen by
    // listening test 2026-07-07). Dutch voices use a higher-noiseScale / lower-noiseScaleW
    // profile than the Russian mapping.
    fun noiseScale(
        liveliness: Int,
        language: VoiceLanguage = VoiceLanguage.RU,
        voiceId: String = "",
    ): Float {
        val l = liveliness.coerceIn(0, 100)
        return when {
            language == VoiceLanguage.NL && voiceId == "rdh" ->
                (RDH_NOISE_BASE + RDH_NOISE_PER * l).coerceIn(0.2f, 0.8f)
            language == VoiceLanguage.NL ->
                (NL_NOISE_BASE + NL_NOISE_PER * l).coerceIn(0.2f, 0.8f)
            else -> 0.2f + 0.006f * l
        }
    }

    // noiseScaleW follows the same profile: stochastic low checkpoints are sensitive to it.
    fun noiseScaleW(
        liveliness: Int,
        language: VoiceLanguage = VoiceLanguage.RU,
        voiceId: String = "",
    ): Float {
        val l = liveliness.coerceIn(0, 100)
        return when {
            language == VoiceLanguage.NL && voiceId == "rdh" ->
                (RDH_NOISE_W_BASE + RDH_NOISE_W_PER * l).coerceIn(0.2f, 0.8f)
            language == VoiceLanguage.NL ->
                (NL_NOISE_W_BASE + NL_NOISE_W_PER * l).coerceIn(0.2f, 0.8f)
            else -> 0.2f + 0.006f * l
        }
    }

    // UI "Speed" 0.7x..1.4x passed to sherpa generate(speed=) directly (sherpa speed =
    // 1/lengthScale). Dutch voices apply a small profile factor so the seeded pacing stays.
    fun speed(
        rate: Float,
        language: VoiceLanguage = VoiceLanguage.RU,
        voiceId: String = "",
    ): Float {
        val clamped = rate.coerceIn(0.7f, 1.4f)
        val factor = when {
            language != VoiceLanguage.NL -> 1f
            voiceId == "rdh" -> RDH_SPEED_FACTOR
            else -> NL_SPEED_FACTOR
        }
        return (clamped * factor).coerceIn(0.7f, 1.4f)
    }

    /** Inverse of the sherpa speed parameter, exposed for callers/tests that reason in
     *  length-scale terms. */
    fun lengthScale(
        rate: Float,
        language: VoiceLanguage = VoiceLanguage.RU,
        voiceId: String = "",
    ): Float = 1f / speed(rate, language, voiceId)
}
