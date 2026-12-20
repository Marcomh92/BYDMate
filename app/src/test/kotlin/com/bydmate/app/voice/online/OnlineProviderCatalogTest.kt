package com.bydmate.app.voice.online

import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the descriptor-driven provider/model catalog: no duplicated literals (A8). */
class OnlineProviderCatalogTest {

    @Test
    fun `all five providers are registered with distinct ids`() {
        val ids = OnlineProviderCatalog.ALL.map { it.id }
        assertEquals(
            listOf(
                OnlineProviderCatalog.GEMINI,
                OnlineProviderCatalog.CHIRP,
                OnlineProviderCatalog.SEED,
                OnlineProviderCatalog.MINIMAX,
                OnlineProviderCatalog.ELEVENLABS,
            ),
            ids,
        )
        assertEquals(5, ids.toSet().size)
    }

    @Test
    fun `gemini carries fast and quality models with the flash-lite default first`() {
        val models = OnlineProviderCatalog.models(OnlineProviderCatalog.GEMINI)
        assertEquals(
            listOf(
                OnlineProviderCatalog.GEMINI_FAST_MODEL,
                OnlineProviderCatalog.GEMINI_QUALITY_MODEL,
            ),
            models.map { it.id },
        )
        assertEquals(OnlineProviderCatalog.GEMINI_FAST_MODEL, OnlineProviderCatalog.defaultModel(OnlineProviderCatalog.GEMINI))
        assertEquals("gemini-3.8-flash-lite-tts", OnlineProviderCatalog.defaultModel(OnlineProviderCatalog.GEMINI))
        assertTrue(models.all { it.streaming })
        assertEquals(SpeechModelTier.FAST, models[0].tier)
        assertEquals(SpeechModelTier.QUALITY, models[1].tier)
    }

    @Test
    fun `a stored gemini quality choice is kept after the default switch`() {
        assertEquals(
            OnlineProviderCatalog.GEMINI_QUALITY_MODEL,
            OnlineProviderCatalog.resolveModel(OnlineProviderCatalog.GEMINI, OnlineProviderCatalog.GEMINI_QUALITY_MODEL),
        )
        assertEquals(
            OnlineProviderCatalog.GEMINI_QUALITY_MODEL,
            OnlineProviderCatalog.modelOption(
                OnlineProviderCatalog.GEMINI,
                OnlineProviderCatalog.GEMINI_QUALITY_MODEL,
            )?.id,
        )
    }

    @Test
    fun `chirp is one non-streaming quality model on the google key for ten languages`() {
        val provider = OnlineProviderCatalog.byId(OnlineProviderCatalog.CHIRP)!!

        assertEquals("Chirp 3: HD", provider.label)
        assertEquals(listOf(SettingsRepository.KEY_GOOGLE_API_KEY), provider.keyPrefs)
        assertEquals(OnlineProviderCatalog.CHIRP_MODEL, provider.defaultModel)
        assertEquals(listOf("chirp3-hd"), provider.models.map { it.id })
        assertEquals(SpeechModelTier.QUALITY, provider.models[0].tier)
        assertFalse("REST text synthesize is unary on the wire", provider.streaming)
        assertEquals(
            setOf("ru", "en", "es", "pl", "ro", "uk", "ar", "de", "tr", "nl"),
            provider.languages,
        )
        assertEquals(OnlineProviderCatalog.CHIRP_LANGUAGES, provider.languages)
        assertTrue(provider.selectableVoices)
    }

    @Test
    fun `elevenlabs carries flash and multilingual models with the flash default`() {
        val models = OnlineProviderCatalog.models(OnlineProviderCatalog.ELEVENLABS)
        assertEquals(
            listOf(
                OnlineProviderCatalog.ELEVEN_FLASH_MODEL,
                OnlineProviderCatalog.ELEVEN_QUALITY_MODEL,
            ),
            models.map { it.id },
        )
        assertEquals(OnlineProviderCatalog.ELEVEN_FLASH_MODEL, OnlineProviderCatalog.defaultModel(OnlineProviderCatalog.ELEVENLABS))
        assertTrue(models.all { it.streaming })
    }

    @Test
    fun `resolveModel keeps a stored model only while the catalog still lists it`() {
        assertEquals(
            OnlineProviderCatalog.GEMINI_FAST_MODEL,
            OnlineProviderCatalog.resolveModel(OnlineProviderCatalog.GEMINI, OnlineProviderCatalog.GEMINI_FAST_MODEL),
        )
        assertEquals(
            OnlineProviderCatalog.defaultModel(OnlineProviderCatalog.GEMINI),
            OnlineProviderCatalog.resolveModel(OnlineProviderCatalog.GEMINI, "retired-model"),
        )
        assertEquals(
            OnlineProviderCatalog.defaultModel(OnlineProviderCatalog.GEMINI),
            OnlineProviderCatalog.resolveModel(OnlineProviderCatalog.GEMINI, null),
        )
    }

    @Test
    fun `model preferences live under one namespaced key per provider`() {
        assertEquals("tts_model_gemini", OnlineProviderCatalog.modelPref(OnlineProviderCatalog.GEMINI))
        assertEquals("tts_model_elevenlabs", OnlineProviderCatalog.modelPref(OnlineProviderCatalog.ELEVENLABS))
    }

    @Test
    fun `every provider declares at least one key preference`() {
        OnlineProviderCatalog.ALL.forEach {
            assertTrue("${it.id} has no key prefs", it.keyPrefs.isNotEmpty())
        }
        assertEquals(
            listOf(SettingsRepository.KEY_ELEVENLABS_API_KEY),
            OnlineProviderCatalog.keyPrefs(OnlineProviderCatalog.ELEVENLABS),
        )
        assertTrue(
            OnlineProviderCatalog.keyPrefs(OnlineProviderCatalog.GEMINI).containsAll(
                listOf(SettingsRepository.KEY_OPENROUTER_API_KEY, SettingsRepository.KEY_GOOGLE_API_KEY),
            ),
        )
    }

    @Test
    fun `keysSatisfied is an any-of over the declared prefs`() {
        val isSet: (String) -> Boolean = { it == SettingsRepository.KEY_GOOGLE_API_KEY }
        assertTrue(OnlineProviderCatalog.keysSatisfied(OnlineProviderCatalog.GEMINI, isSet))
        assertFalse(OnlineProviderCatalog.keysSatisfied(OnlineProviderCatalog.ELEVENLABS, isSet))
        assertTrue(
            OnlineProviderCatalog.keysSatisfied(OnlineProviderCatalog.ELEVENLABS) {
                it == SettingsRepository.KEY_ELEVENLABS_API_KEY
            },
        )
        assertFalse(OnlineProviderCatalog.keysSatisfied("unknown-source", isSet))
    }

    @Test
    fun `language support follows the descriptor, null means every language`() {
        assertTrue(OnlineProviderCatalog.supportsLanguage(OnlineProviderCatalog.GEMINI, VoiceLanguage.NL))
        assertTrue(OnlineProviderCatalog.supportsLanguage(OnlineProviderCatalog.ELEVENLABS, VoiceLanguage.NL))
        assertTrue(OnlineProviderCatalog.supportsLanguage(OnlineProviderCatalog.MINIMAX, VoiceLanguage.RU))
        assertFalse(OnlineProviderCatalog.supportsLanguage(OnlineProviderCatalog.MINIMAX, VoiceLanguage.NL))
        assertFalse(OnlineProviderCatalog.supportsLanguage("unknown-source", VoiceLanguage.RU))
    }

    @Test
    fun `voice-selectable sources match the voice catalog`() {
        assertEquals(
            setOf(
                OnlineProviderCatalog.GEMINI,
                OnlineProviderCatalog.CHIRP,
                OnlineProviderCatalog.SEED,
                OnlineProviderCatalog.ELEVENLABS,
            ),
            OnlineProviderCatalog.voiceSelectableSources.toSet(),
        )
    }

    @Test
    fun `chirp language support excludes kk and uz and keys are google only`() {
        assertTrue(OnlineProviderCatalog.supportsLanguage(OnlineProviderCatalog.CHIRP, VoiceLanguage.RU))
        assertTrue(OnlineProviderCatalog.supportsLanguage(OnlineProviderCatalog.CHIRP, VoiceLanguage.AR))
        assertTrue(OnlineProviderCatalog.supportsLanguage(OnlineProviderCatalog.CHIRP, VoiceLanguage.NL))
        assertFalse(OnlineProviderCatalog.supportsLanguage(OnlineProviderCatalog.CHIRP, VoiceLanguage.KK))
        assertFalse(OnlineProviderCatalog.supportsLanguage(OnlineProviderCatalog.CHIRP, VoiceLanguage.UZ))
        assertTrue(
            OnlineProviderCatalog.keysSatisfied(OnlineProviderCatalog.CHIRP) {
                it == SettingsRepository.KEY_GOOGLE_API_KEY
            },
        )
        assertFalse(
            OnlineProviderCatalog.keysSatisfied(OnlineProviderCatalog.CHIRP) {
                it == SettingsRepository.KEY_OPENROUTER_API_KEY
            },
        )
    }

    @Test
    fun `byId and isOnline resolve every registered provider and reject unknown ids`() {
        OnlineProviderCatalog.ALL.forEach {
            assertEquals(it.id, OnlineProviderCatalog.byId(it.id)?.id)
            assertTrue(it.id, OnlineProviderCatalog.isOnline(it.id))
        }
        assertNull(OnlineProviderCatalog.byId("retired-provider"))
        assertFalse(OnlineProviderCatalog.isOnline("retired-provider"))
    }

    @Test
    fun `modelOption falls back to the default model when the stored id is unknown`() {
        val geminiDefault = OnlineProviderCatalog.modelOption(
            OnlineProviderCatalog.GEMINI,
            OnlineProviderCatalog.defaultModel(OnlineProviderCatalog.GEMINI),
        )
        assertEquals(geminiDefault, OnlineProviderCatalog.modelOption(OnlineProviderCatalog.GEMINI, "retired-model"))
        assertEquals(geminiDefault, OnlineProviderCatalog.modelOption(OnlineProviderCatalog.GEMINI, null))
        assertNull(OnlineProviderCatalog.modelOption("retired-provider", "anything"))
    }

    @Test
    fun `minimax and seed gates derive from their own single key pref`() {
        assertEquals(
            listOf(SettingsRepository.KEY_MINIMAX_TTS_KEY),
            OnlineProviderCatalog.keyPrefs(OnlineProviderCatalog.MINIMAX),
        )
        assertEquals(
            listOf(SettingsRepository.KEY_OPENROUTER_API_KEY),
            OnlineProviderCatalog.keyPrefs(OnlineProviderCatalog.SEED),
        )
    }
}
