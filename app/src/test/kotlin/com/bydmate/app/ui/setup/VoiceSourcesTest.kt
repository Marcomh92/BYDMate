package com.bydmate.app.ui.setup

import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceSourcesTest {

    @Test
    fun `RU offers offline gemini chirp seed minimax elevenlabs in VoiceChooser tile order`() {
        val expected = listOf(
            TtsRouter.OFFLINE,
            OnlineVoiceCatalog.GEMINI,
            OnlineVoiceCatalog.CHIRP,
            OnlineVoiceCatalog.SEED,
            "minimax",
            OnlineVoiceCatalog.ELEVENLABS,
        )
        assertEquals(expected, ttsSourcesFor(VoiceLanguage.RU, TtsGender.MALE))
        assertEquals(expected, ttsSourcesFor(VoiceLanguage.RU, TtsGender.FEMALE))
    }

    @Test
    fun `EN and DE omit minimax but offer elevenlabs while KK and UZ offer gemini and elevenlabs`() {
        val offlineAndOnlineNoMinimax = listOf(
            TtsRouter.OFFLINE,
            OnlineVoiceCatalog.GEMINI,
            OnlineVoiceCatalog.CHIRP,
            OnlineVoiceCatalog.SEED,
            OnlineVoiceCatalog.ELEVENLABS,
        )
        assertEquals(offlineAndOnlineNoMinimax, ttsSourcesFor(VoiceLanguage.EN, TtsGender.MALE))
        assertEquals(offlineAndOnlineNoMinimax, ttsSourcesFor(VoiceLanguage.EN, TtsGender.FEMALE))
        assertEquals(offlineAndOnlineNoMinimax, ttsSourcesFor(VoiceLanguage.DE, TtsGender.MALE))
        assertEquals(offlineAndOnlineNoMinimax, ttsSourcesFor(VoiceLanguage.DE, TtsGender.FEMALE))

        // ElevenLabs voices declare no language restriction, so they follow Gemini everywhere.
        val geminiAndElevenLabs = listOf(OnlineVoiceCatalog.GEMINI, OnlineVoiceCatalog.ELEVENLABS)
        assertEquals(geminiAndElevenLabs, ttsSourcesFor(VoiceLanguage.KK, TtsGender.MALE))
        assertEquals(geminiAndElevenLabs, ttsSourcesFor(VoiceLanguage.KK, TtsGender.FEMALE))
        assertEquals(geminiAndElevenLabs, ttsSourcesFor(VoiceLanguage.UZ, TtsGender.MALE))
        assertEquals(geminiAndElevenLabs, ttsSourcesFor(VoiceLanguage.UZ, TtsGender.FEMALE))
    }
}
