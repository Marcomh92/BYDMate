package com.bydmate.app.ui.settings

import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the cloud-key gates for every online provider, over the catalog (A8). */
class LanguageNeedsOnlineKeysTest {

    // One Boolean per key gate, mirroring languageNeeds() — hence the parameter count.
    @Suppress("LongParameterList")
    private fun needs(
        ttsSource: String,
        language: VoiceLanguage = VoiceLanguage.RU,
        openRouterKeySet: Boolean = false,
        googleKeySet: Boolean = false,
        elevenLabsKeySet: Boolean = false,
        minimaxKeySet: Boolean = false,
    ) = languageNeeds(
        language = language,
        openRouterKeySet = openRouterKeySet,
        googleKeySet = googleKeySet,
        asrReady = setOf("gigaam-v4"),
        vadReady = true,
        ttsSource = ttsSource,
        ttsVoice = "dmitri",
        ttsReady = setOf("dmitri"),
        elevenLabsKeySet = elevenLabsKeySet,
        minimaxKeySet = minimaxKeySet,
    )

    @Test
    fun `gemini is satisfied by either the openrouter or the google key`() {
        assertTrue(LanguageNeed.CLOUD_KEY in needs("gemini"))
        assertFalse(LanguageNeed.CLOUD_KEY in needs("gemini", openRouterKeySet = true))
        assertFalse(LanguageNeed.CLOUD_KEY in needs("gemini", googleKeySet = true))
        assertFalse(LanguageNeed.CLOUD_KEY in needs(OnlineVoiceCatalog.GEMINI, googleKeySet = true))
    }

    @Test
    fun `seed is satisfied only by the openrouter key`() {
        assertTrue(LanguageNeed.CLOUD_KEY in needs("seed"))
        assertFalse(LanguageNeed.CLOUD_KEY in needs("seed", openRouterKeySet = true))
        assertTrue("a google key alone must not satisfy seed", LanguageNeed.CLOUD_KEY in needs("seed", googleKeySet = true))
    }

    @Test
    fun `minimax is satisfied only by the minimax key`() {
        assertTrue(LanguageNeed.CLOUD_KEY in needs("minimax"))
        assertFalse(LanguageNeed.CLOUD_KEY in needs("minimax", minimaxKeySet = true))
        assertTrue(LanguageNeed.CLOUD_KEY in needs("minimax", openRouterKeySet = true))
    }

    @Test
    fun `elevenlabs is satisfied only by the elevenlabs key`() {
        assertTrue(LanguageNeed.CLOUD_KEY in needs("elevenlabs"))
        assertFalse(LanguageNeed.CLOUD_KEY in needs("elevenlabs", elevenLabsKeySet = true))
        assertTrue(LanguageNeed.CLOUD_KEY in needs("elevenlabs", openRouterKeySet = true))
        assertTrue(LanguageNeed.CLOUD_KEY in needs("elevenlabs", googleKeySet = true))
    }

    @Test
    fun `chirp is satisfied only by the google key`() {
        assertTrue(LanguageNeed.CLOUD_KEY in needs(OnlineVoiceCatalog.CHIRP))
        assertFalse(LanguageNeed.CLOUD_KEY in needs(OnlineVoiceCatalog.CHIRP, googleKeySet = true))
        assertTrue(
            "an OpenRouter key alone must not satisfy chirp",
            LanguageNeed.CLOUD_KEY in needs(OnlineVoiceCatalog.CHIRP, openRouterKeySet = true),
        )
        assertTrue(
            LanguageNeed.CLOUD_KEY in needs(
                OnlineVoiceCatalog.CHIRP, openRouterKeySet = true, elevenLabsKeySet = true, minimaxKeySet = true,
            ),
        )
    }

    @Test
    fun `an offline source with an online-only language still needs a cloud agent key`() {
        assertTrue(LanguageNeed.CLOUD_KEY in needs(TtsRouter.OFFLINE, language = VoiceLanguage.KK))
        assertFalse(
            LanguageNeed.CLOUD_KEY in needs(TtsRouter.OFFLINE, language = VoiceLanguage.KK, openRouterKeySet = true),
        )
        assertFalse(
            LanguageNeed.CLOUD_KEY in needs(TtsRouter.OFFLINE, language = VoiceLanguage.KK, googleKeySet = true),
        )
    }

    @Test
    fun `an offline source with an offline language needs no cloud key`() {
        listOf(VoiceLanguage.RU, VoiceLanguage.EN).forEach { language ->
            assertFalse(
                "$language",
                LanguageNeed.CLOUD_KEY in needs(TtsRouter.OFFLINE, language = language),
            )
        }
        // Dutch is an online (agent) language despite its offline voice archive
        // (VoiceLanguage NL note): even the offline source needs a cloud agent key.
        assertTrue(LanguageNeed.CLOUD_KEY in needs(TtsRouter.OFFLINE, language = VoiceLanguage.NL))
    }

    @Test
    fun `an unknown source is not gated as online`() {
        // The gate is catalog-driven (OnlineProviderCatalog.isOnline): a source id with
        // no descriptor has no backend that could use a key, so nothing is required.
        assertFalse(LanguageNeed.CLOUD_KEY in needs("mystery-cloud"))
    }

    @Test
    fun `voice needs still follow the offline catalog when online`() {
        // An online source never asks for a downloaded voice.
        assertFalse(LanguageNeed.VOICE in needs("gemini"))
        assertFalse(LanguageNeed.VOICE in needs("elevenlabs", language = VoiceLanguage.NL))
        // Offline Dutch with the downloaded Dutch voice missing: the VOICE need comes from
        // the undownloaded NL voice itself (rdh speaks NL but is not in ttsReady).
        val missing = languageNeeds(
            language = VoiceLanguage.NL,
            openRouterKeySet = false,
            asrReady = setOf("gigaam-v4"),
            vadReady = true,
            ttsSource = TtsRouter.OFFLINE,
            ttsVoice = "rdh",
            ttsReady = emptySet(),
        )
        assertTrue(LanguageNeed.VOICE in missing)
    }
}
