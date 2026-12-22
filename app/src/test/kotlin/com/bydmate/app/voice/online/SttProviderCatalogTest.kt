package com.bydmate.app.voice.online

import com.bydmate.app.R
import com.bydmate.app.data.repository.SettingsRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** U5 STT provider catalog: providers, models, tiers, defaults and key gates. */
class SttProviderCatalogTest {

    @Test
    fun `catalog lists OpenRouter then Google in Auto fallback priority order`() {
        // ALL order is the Auto fallback priority: OpenRouter before Google.
        assertEquals(
            listOf(SttProviderCatalog.ID_OPENROUTER, SttProviderCatalog.ID_GOOGLE),
            SttProviderCatalog.ALL.map { it.id },
        )
    }

    @Test
    fun `every provider and model option carries a display label from the catalog`() {
        SttProviderCatalog.ALL.forEach { provider ->
            assertTrue("${provider.id} labelRes must be set", provider.labelRes != 0)
            assertTrue("${provider.id} hintRes must be set", provider.hintRes != 0)
            assertTrue("${provider.id} models must be non-empty", provider.models.isNotEmpty())
            assertTrue(
                "${provider.id} default model must be one of its models",
                provider.models.any { it.id == provider.defaultModel },
            )
            provider.models.forEach { option ->
                assertTrue("${provider.id}/${option.id} labelRes must be set", option.labelRes != 0)
            }
            assertEquals(
                "${provider.id} model labels must be distinct",
                provider.models.size,
                provider.models.map { it.labelRes }.distinct().size,
            )
        }
        assertEquals(
            SttProviderCatalog.ALL.size,
            SttProviderCatalog.ALL.map { it.labelRes }.distinct().size,
        )
    }

    @Test
    fun `OpenRouter key gate requires both the key and the model prefs`() {
        val openRouter = SttProviderCatalog.byId(SttProviderCatalog.ID_OPENROUTER)!!
        assertEquals(
            listOf(SettingsRepository.KEY_OPENROUTER_API_KEY, SettingsRepository.KEY_OPENROUTER_MODEL),
            openRouter.keyPrefs,
        )
        val google = SttProviderCatalog.byId(SttProviderCatalog.ID_GOOGLE)!!
        assertEquals(listOf(SettingsRepository.KEY_GOOGLE_API_KEY), google.keyPrefs)
    }

    @Test
    fun `keysSatisfied requires every key pref, not just any`() {
        val keyOnly = { pref: String -> pref == SettingsRepository.KEY_OPENROUTER_API_KEY }
        assertFalse(SttProviderCatalog.keysSatisfied(SttProviderCatalog.ID_OPENROUTER, keyOnly))
        val modelOnly = { pref: String -> pref == SettingsRepository.KEY_OPENROUTER_MODEL }
        assertFalse(SttProviderCatalog.keysSatisfied(SttProviderCatalog.ID_OPENROUTER, modelOnly))
        assertTrue(SttProviderCatalog.keysSatisfied(SttProviderCatalog.ID_OPENROUTER) { true })
        assertFalse(SttProviderCatalog.keysSatisfied(SttProviderCatalog.ID_OPENROUTER) { false })
        assertTrue(SttProviderCatalog.keysSatisfied(SttProviderCatalog.ID_GOOGLE) { true })
        assertFalse(SttProviderCatalog.keysSatisfied("bogus") { true })
    }

    @Test
    fun `OpenRouter models and tiers are pinned, legacy fast model is not offered`() {
        val openRouter = SttProviderCatalog.byId(SttProviderCatalog.ID_OPENROUTER)!!
        assertEquals(
            listOf(
                SttModelOption(SttProviderCatalog.MODEL_AUTO, SpeechModelTier.FAST, R.string.settings_stt_online_model_auto),
                SttModelOption(
                    "openai/whisper-large-v3-turbo",
                    SpeechModelTier.FAST,
                    R.string.settings_stt_online_model_whisper_turbo,
                ),
                SttModelOption(
                    "nvidia/parakeet-tdt-0.6b-v3",
                    SpeechModelTier.FAST,
                    R.string.settings_stt_online_model_parakeet,
                ),
                SttModelOption(
                    "openai/gpt-transcribe",
                    SpeechModelTier.QUALITY,
                    R.string.settings_stt_online_model_gpt_transcribe,
                ),
                SttModelOption(
                    "google/gemini-3.5-transcribe",
                    SpeechModelTier.QUALITY,
                    R.string.settings_stt_online_model_gemini_transcribe,
                ),
                SttModelOption(
                    "microsoft/mai-transcribe-2",
                    SpeechModelTier.QUALITY,
                    R.string.settings_stt_online_model_mai,
                ),
            ),
            openRouter.models,
        )
        assertEquals(R.string.settings_stt_provider_openrouter, openRouter.labelRes)
        assertEquals(R.string.settings_stt_provider_openrouter_hint, openRouter.hintRes)
        assertEquals(SttProviderCatalog.MODEL_AUTO, openRouter.defaultModel)
        assertTrue(openRouter.models.none { it.id == "openai/gpt-4o-mini-transcribe" })
        assertEquals("openai/gpt-4o-mini-transcribe", SttProviderCatalog.OR_GPT4O_MINI_MODEL)
    }

    @Test
    fun `Google offers only the chat pseudo-model as its default`() {
        val google = SttProviderCatalog.byId(SttProviderCatalog.ID_GOOGLE)!!
        assertEquals(
            listOf(SttModelOption(SttProviderCatalog.MODEL_CHAT, SpeechModelTier.FAST, R.string.settings_stt_online_model_chat)),
            google.models,
        )
        assertEquals(SttProviderCatalog.MODEL_CHAT, google.defaultModel)
        assertEquals(R.string.settings_stt_provider_google, google.labelRes)
        assertEquals(R.string.settings_stt_provider_google_hint, google.hintRes)
    }

    @Test
    fun `resolveModel keeps valid ids and falls back to the provider default`() {
        assertEquals(
            "microsoft/mai-transcribe-2",
            SttProviderCatalog.resolveModel(SttProviderCatalog.ID_OPENROUTER, "microsoft/mai-transcribe-2"),
        )
        assertEquals(
            SttProviderCatalog.MODEL_AUTO,
            SttProviderCatalog.resolveModel(SttProviderCatalog.ID_OPENROUTER, "bogus/model"),
        )
        assertEquals(
            SttProviderCatalog.MODEL_AUTO,
            SttProviderCatalog.resolveModel(SttProviderCatalog.ID_OPENROUTER, null),
        )
        assertEquals(
            SttProviderCatalog.MODEL_AUTO,
            SttProviderCatalog.resolveModel(SttProviderCatalog.ID_OPENROUTER, ""),
        )
        assertEquals(
            SttProviderCatalog.MODEL_CHAT,
            SttProviderCatalog.resolveModel(SttProviderCatalog.ID_GOOGLE, "gemini-3.5-flash-lite"),
        )
        assertEquals("", SttProviderCatalog.resolveModel("bogus", "anything"))
    }

    @Test
    fun `resolveSource keeps catalog providers and maps everything else to auto`() {
        assertEquals(SttProviderCatalog.ID_OPENROUTER, SttProviderCatalog.resolveSource("openrouter"))
        assertEquals(SttProviderCatalog.ID_GOOGLE, SttProviderCatalog.resolveSource("google"))
        assertEquals(SttProviderCatalog.SOURCE_AUTO, SttProviderCatalog.resolveSource("auto"))
        assertEquals(SttProviderCatalog.SOURCE_AUTO, SttProviderCatalog.resolveSource("bogus"))
        assertEquals(SttProviderCatalog.SOURCE_AUTO, SttProviderCatalog.resolveSource(null))
        assertEquals(SttProviderCatalog.SOURCE_AUTO, SttProviderCatalog.resolveSource(""))
    }

    @Test
    fun `modelPref names the per-provider pref key`() {
        assertEquals("stt_model_openrouter", SttProviderCatalog.modelPref(SttProviderCatalog.ID_OPENROUTER))
        assertEquals("stt_model_google", SttProviderCatalog.modelPref(SttProviderCatalog.ID_GOOGLE))
        assertEquals("stt_model_anything", SttProviderCatalog.modelPref("anything"))
    }

    @Test
    fun `byId rejects unknown and null ids`() {
        assertNull(SttProviderCatalog.byId("bogus"))
        assertNull(SttProviderCatalog.byId(null))
        assertNull(SttProviderCatalog.byId(""))
    }
}
