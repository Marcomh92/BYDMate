package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsTuningTest {

    // Linear map with a floor and a ceiling, and a clamped speed.
    @Test
    fun `noiseScale, noiseScaleW and speed map inside the range and clamp at both ends`() {
        val cases = listOf(
            Triple("noiseScale default 33", 0.398f, TtsTuning.noiseScale(33)),
            Triple("noiseScale floor 0", 0.2f, TtsTuning.noiseScale(0)),
            Triple("noiseScale ceiling 100", 0.8f, TtsTuning.noiseScale(100)),
            Triple("noiseScale below zero", 0.2f, TtsTuning.noiseScale(-10)),
            Triple("noiseScale above 100", 0.8f, TtsTuning.noiseScale(150)),
            Triple("noiseScaleW default 33", 0.398f, TtsTuning.noiseScaleW(33)),
            Triple("noiseScaleW floor 0", 0.2f, TtsTuning.noiseScaleW(0)),
            Triple("noiseScaleW ceiling 100", 0.8f, TtsTuning.noiseScaleW(100)),
            Triple("speed inside the range", 1.0f, TtsTuning.speed(1.0f)),
            Triple("speed below the minimum 0.7x", 0.7f, TtsTuning.speed(0.3f)),
            Triple("speed above the maximum 1.4x", 1.4f, TtsTuning.speed(2.0f)),
        )
        for ((label, expected, actual) in cases) assertEquals("case: $label", expected, actual, 0.0001f)
    }

    // The NL profile raises noiseScale and lowers noiseScaleW against the Russian mapping;
    // rdh (fp32 Flemish) keeps both slightly lower and stays closer to the nominal speed.
    @Test
    fun `dutch voices use their own noise profile at the slider default`() {
        assertEquals(0.485f, TtsTuning.noiseScale(33, VoiceLanguage.NL), 0.0001f)
        assertEquals(0.319f, TtsTuning.noiseScaleW(33, VoiceLanguage.NL), 0.0001f)
        assertEquals(0.4285f, TtsTuning.noiseScale(33, VoiceLanguage.NL, "rdh"), 0.0001f)
        assertEquals(0.299f, TtsTuning.noiseScaleW(33, VoiceLanguage.NL, "rdh"), 0.0001f)
        // Other voices are unaffected: pim's profile is the NL default, RU keeps the old mapping.
        assertEquals(
            TtsTuning.noiseScale(33, VoiceLanguage.NL),
            TtsTuning.noiseScale(33, VoiceLanguage.NL, "pim"),
            0.0f,
        )
        assertEquals(0.398f, TtsTuning.noiseScale(33, VoiceLanguage.RU), 0.0001f)
    }

    @Test
    fun `dutch noise bounds clamp inside the vits range`() {
        assertEquals(0.32f, TtsTuning.noiseScale(0, VoiceLanguage.NL), 0.0001f)
        assertEquals(0.8f, TtsTuning.noiseScale(100, VoiceLanguage.NL), 0.0001f)
        assertEquals(0.28f, TtsTuning.noiseScale(0, VoiceLanguage.NL, "rdh"), 0.0001f)
        // The rdh ceiling never binds: 0.28 + 0.0045 * 100 stays inside the VITS range.
        assertEquals(0.73f, TtsTuning.noiseScale(100, VoiceLanguage.NL, "rdh"), 0.0001f)
        assertEquals(0.22f, TtsTuning.noiseScaleW(0, VoiceLanguage.NL), 0.0001f)
        // The NL noiseScaleW ceiling never binds either: 0.22 + 0.003 * 100 stays in range.
        assertEquals(0.52f, TtsTuning.noiseScaleW(100, VoiceLanguage.NL), 0.0001f)
    }

    @Test
    fun `dutch speed applies the profile factor inside the clamped range`() {
        assertEquals(0.95f, TtsTuning.speed(1.0f, VoiceLanguage.NL), 0.0001f)
        assertEquals(0.97f, TtsTuning.speed(1.0f, VoiceLanguage.NL, "rdh"), 0.0001f)
        assertEquals(1.0f, TtsTuning.speed(1.0f, VoiceLanguage.RU), 0.0001f)
        // The 0.7..1.4 clamp applies before the factor.
        assertEquals(1.33f, TtsTuning.speed(2.0f, VoiceLanguage.NL), 0.0001f)
        assertEquals(0.7f, TtsTuning.speed(0.3f, VoiceLanguage.NL), 0.0001f)
        // lengthScale is a documentation alias with no production caller (production passes
        // speed to sherpa); pinned here only so the inverse stays consistent with speed.
        assertEquals(1.0f / 0.95f, TtsTuning.lengthScale(1.0f, VoiceLanguage.NL), 0.0001f)
        assertEquals(1.0f / 0.97f, TtsTuning.lengthScale(1.0f, VoiceLanguage.NL, "rdh"), 0.0001f)
    }

    // VERSION is the constant the offline PCM cache key appends (SherpaTtsEngine.pcmCacheKey):
    // any profile change must bump it so stale cached audio is never replayed. The key itself
    // is pinned in SherpaTtsEngineTest.
    @Test
    fun `tuning version is pinned as the constant the pcm cache key appends`() {
        assertEquals(2, TtsTuning.VERSION)
    }
}
