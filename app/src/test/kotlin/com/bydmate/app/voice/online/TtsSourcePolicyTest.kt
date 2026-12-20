package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Test

class TtsSourcePolicyTest {

    @Test
    fun `seed falls back to gemini when no seed voice of that gender speaks the language`() {
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource(OnlineVoiceCatalog.SEED, TtsGender.MALE, VoiceLanguage.KK))
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource(OnlineVoiceCatalog.SEED, TtsGender.FEMALE, VoiceLanguage.UZ))
        assertEquals(OnlineVoiceCatalog.SEED, effectiveTtsSource(OnlineVoiceCatalog.SEED, TtsGender.MALE, VoiceLanguage.RU))
        assertEquals(OnlineVoiceCatalog.SEED, effectiveTtsSource(OnlineVoiceCatalog.SEED, TtsGender.FEMALE, VoiceLanguage.DE))
        assertEquals(OnlineVoiceCatalog.SEED, effectiveTtsSource(OnlineVoiceCatalog.SEED, TtsGender.MALE, VoiceLanguage.EN))
    }

    @Test
    fun `minimax falls back to gemini for non-Russian languages and stays minimax for Russian`() {
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource("minimax", TtsGender.MALE, VoiceLanguage.EN))
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource("minimax", TtsGender.FEMALE, VoiceLanguage.EN))
        assertEquals("minimax", effectiveTtsSource("minimax", TtsGender.MALE, VoiceLanguage.RU))
        assertEquals("minimax", effectiveTtsSource("minimax", TtsGender.FEMALE, VoiceLanguage.RU))
    }

    @Test
    fun `offline falls back to gemini only when no offline voice speaks the language`() {
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource(TtsRouter.OFFLINE, TtsGender.MALE, VoiceLanguage.KK))
        assertEquals(TtsRouter.OFFLINE, effectiveTtsSource(TtsRouter.OFFLINE, TtsGender.MALE, VoiceLanguage.EN))
        assertEquals(TtsRouter.OFFLINE, effectiveTtsSource(TtsRouter.OFFLINE, TtsGender.MALE, VoiceLanguage.RU))
        assertEquals(TtsRouter.OFFLINE, effectiveTtsSource(TtsRouter.OFFLINE, TtsGender.FEMALE, VoiceLanguage.RU))
    }

    @Test
    fun `gemini stays gemini for every language`() {
        VoiceLanguage.entries.forEach { lang ->
            assertEquals(
                OnlineVoiceCatalog.GEMINI,
                effectiveTtsSource(OnlineVoiceCatalog.GEMINI, TtsGender.MALE, lang),
            )
            assertEquals(
                OnlineVoiceCatalog.GEMINI,
                effectiveTtsSource(OnlineVoiceCatalog.GEMINI, TtsGender.FEMALE, lang),
            )
        }
    }

    // ElevenLabs voices are multilingual (null language set), so the stored source is kept
    // for every language exactly like gemini.
    @Test
    fun `elevenlabs stays elevenlabs for every language`() {
        VoiceLanguage.entries.forEach { lang ->
            assertEquals(
                lang.name,
                OnlineVoiceCatalog.ELEVENLABS,
                effectiveTtsSource(OnlineVoiceCatalog.ELEVENLABS, TtsGender.MALE, lang),
            )
            assertEquals(
                lang.name,
                OnlineVoiceCatalog.ELEVENLABS,
                effectiveTtsSource(OnlineVoiceCatalog.ELEVENLABS, TtsGender.FEMALE, lang),
            )
        }
    }

    // Chirp 3: HD has no KK/UZ voices, so those languages fall back to Gemini like any
    // other unsupported provider; every Chirp language keeps the stored source.
    @Test
    fun `chirp falls back to gemini for kk and uz and stays chirp elsewhere`() {
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource(OnlineVoiceCatalog.CHIRP, TtsGender.MALE, VoiceLanguage.KK))
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource(OnlineVoiceCatalog.CHIRP, TtsGender.FEMALE, VoiceLanguage.UZ))
        for (lang in listOf(
            VoiceLanguage.RU, VoiceLanguage.EN, VoiceLanguage.ES, VoiceLanguage.PL, VoiceLanguage.RO,
            VoiceLanguage.UK, VoiceLanguage.AR, VoiceLanguage.DE, VoiceLanguage.TR, VoiceLanguage.NL,
        )) {
            assertEquals(
                lang.name,
                OnlineVoiceCatalog.CHIRP,
                effectiveTtsSource(OnlineVoiceCatalog.CHIRP, TtsGender.MALE, lang),
            )
            assertEquals(
                lang.name,
                OnlineVoiceCatalog.CHIRP,
                effectiveTtsSource(OnlineVoiceCatalog.CHIRP, TtsGender.FEMALE, lang),
            )
        }
    }

    @Test
    fun `unknown and empty sources pass through untouched`() {
        assertEquals("retired-provider", effectiveTtsSource("retired-provider", TtsGender.MALE, VoiceLanguage.RU))
        assertEquals("retired-provider", effectiveTtsSource("retired-provider", TtsGender.FEMALE, VoiceLanguage.NL))
        assertEquals("", effectiveTtsSource("", TtsGender.MALE, VoiceLanguage.RU))
    }
}
