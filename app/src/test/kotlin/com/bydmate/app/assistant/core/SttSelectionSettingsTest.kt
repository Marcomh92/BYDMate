package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.SttOfflineSelection
import com.bydmate.app.voice.SttRouteResolver
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.SttProviderCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U5 STT preferences in [AssistantSettings]: defaults, fail-closed normalization against the
 * per-language candidate catalog, the selected-spec delete guard set, one-snapshot selection
 * equivalence with [SttRouteResolver.boundKey], and exclusion from the model-facing keys.
 */
class SttSelectionSettingsTest {

    private fun settings(prefs: FakeSharedPreferences = FakeSharedPreferences()) =
        AssistantSettings(prefs) to prefs

    @Test
    fun `defaults are auto offline choice, auto source, provider defaults and local fallback on`() {
        val (settings, prefs) = settings()
        VoiceLanguage.entries.forEach { language ->
            assertEquals(language.code, "auto", settings.sttOfflineChoice(language))
        }
        assertEquals("auto", settings.sttSource())
        assertEquals("auto", settings.sttModel(SttProviderCatalog.ID_OPENROUTER))
        assertEquals("chat", settings.sttModel(SttProviderCatalog.ID_GOOGLE))
        assertTrue(settings.sttLocalFallbackEnabled())

        val selection = AssistantSettings.sttSelectionFromPrefs(prefs, VoiceLanguage.NL)
        assertEquals(SttOfflineSelection.Auto, selection.offline)
        assertEquals("auto", selection.source)
        assertTrue(selection.localFallback)
        assertTrue("live transcription defaults on", selection.liveTranscription)
    }

    @Test
    fun `offline choice accepts auto, cloud and candidate ids per language and stores the normalized value`() {
        val (settings, prefs) = settings()
        assertEquals("parakeet-tdt-v3", settings.setSttOfflineChoice(VoiceLanguage.NL, "parakeet-tdt-v3"))
        assertEquals("whisper-turbo", settings.setSttOfflineChoice(VoiceLanguage.NL, "whisper-turbo"))
        assertEquals("cloud", settings.setSttOfflineChoice(VoiceLanguage.NL, "  cloud  "))
        assertEquals("cloud", prefs.values[AssistantSettings.sttOfflineModelKey(VoiceLanguage.NL)])
        assertEquals("gigaam-v4-ru-en", settings.setSttOfflineChoice(VoiceLanguage.RU, "gigaam-v4-ru-en"))
        assertEquals("canary-es", settings.setSttOfflineChoice(VoiceLanguage.ES, "canary-es"))
        // Dutch tiny remains selectable as the legacy stopgap.
        assertEquals("whisper-tiny", settings.setSttOfflineChoice(VoiceLanguage.NL, "whisper-tiny"))
    }

    @Test
    fun `offline choice fails closed to auto for non-candidates, legacy v3 and junk`() {
        val (settings, _) = settings()
        // Whisper turbo is Dutch-only: never valid for Russian.
        assertEquals("auto", settings.setSttOfflineChoice(VoiceLanguage.RU, "whisper-turbo"))
        // Legacy v3 is migration-only and never a candidate, even for Russian.
        assertEquals("auto", settings.setSttOfflineChoice(VoiceLanguage.RU, "gigaam-v3-ru"))
        // Canary is Spanish-only.
        assertEquals("auto", settings.setSttOfflineChoice(VoiceLanguage.EN, "canary-es"))
        assertEquals("auto", settings.setSttOfflineChoice(VoiceLanguage.NL, "bogus-model"))
        assertEquals("auto", settings.setSttOfflineChoice(VoiceLanguage.NL, ""))
        assertEquals("auto", settings.setSttOfflineChoice(VoiceLanguage.KK, "parakeet-tdt-v3"))
    }

    @Test
    fun `corrupt stored offline choices decode to auto without throwing`() {
        fun choiceFor(stored: Any?): String = AssistantSettings.sttOfflineChoiceFromPrefs(
            FakeSharedPreferences().seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.RU), stored),
            VoiceLanguage.RU,
        )
        assertEquals("auto", choiceFor(42))
        assertEquals("auto", choiceFor(true))
        assertEquals("auto", choiceFor(null))
        assertEquals("auto", choiceFor("bogus"))
        assertEquals("gigaam-v4-ru-en", choiceFor("gigaam-v4-ru-en"))
        assertEquals("cloud", choiceFor("cloud"))
    }

    @Test
    fun `source and model setters validate against the catalog and store defaults for junk`() {
        val (settings, prefs) = settings()
        assertEquals("google", settings.setSttSource("google"))
        assertEquals("openrouter", settings.setSttSource("openrouter"))
        assertEquals("auto", settings.setSttSource("bogus"))
        assertEquals("auto", prefs.values[AssistantSettings.KEY_STT_SOURCE])

        assertEquals(
            "openai/whisper-large-v3-turbo",
            settings.setSttModel(SttProviderCatalog.ID_OPENROUTER, "openai/whisper-large-v3-turbo"),
        )
        assertEquals(
            "auto",
            settings.setSttModel(SttProviderCatalog.ID_OPENROUTER, "bogus/model"),
        )
        assertEquals(
            "auto",
            prefs.values[SttProviderCatalog.modelPref(SttProviderCatalog.ID_OPENROUTER)],
        )
        assertEquals("chat", settings.setSttModel(SttProviderCatalog.ID_GOOGLE, "anything-else"))
    }

    @Test
    fun `unknown provider model resolves empty and stores nothing`() {
        val (settings, prefs) = settings()
        assertEquals("", settings.setSttModel("bogus-provider", "some-model"))
        assertFalse(prefs.values.containsKey("stt_model_bogus-provider"))
        assertEquals("", AssistantSettings.sttModelFromPrefs(FakeSharedPreferences(), "bogus-provider"))
    }

    @Test
    fun `local fallback tolerant decoding - only explicit false turns it off`() {
        fun fallbackFor(stored: Any?): Boolean =
            AssistantSettings.sttLocalFallbackFromPrefs(FakeSharedPreferences().seed(AssistantSettings.KEY_STT_LOCAL_FALLBACK, stored))
        assertTrue(fallbackFor(null))
        assertTrue(fallbackFor(true))
        assertFalse(fallbackFor(false))
        assertFalse(fallbackFor("false"))
        assertFalse(fallbackFor(" FALSE "))
        assertTrue(fallbackFor("true"))
        assertTrue(fallbackFor("junk"))
        assertTrue(fallbackFor(1))

        val (settings, prefs) = settings()
        settings.setSttLocalFallbackEnabled(false)
        assertEquals(false, prefs.values[AssistantSettings.KEY_STT_LOCAL_FALLBACK])
        assertFalse(settings.sttLocalFallbackEnabled())
    }

    @Test
    fun `selectedSttSpecIds collects explicit spec choices across languages including hand-set legacy v3`() {
        val prefs = FakeSharedPreferences()
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.RU), "gigaam-v4-ru-en")
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.NL), "parakeet-tdt-v3")
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.ES), "canary-es")
            .seed("stt_offline_model_xx", "gigaam-v3-ru")
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.DE), "auto")
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.PL), "cloud")
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.TR), "bogus")
            .seed("stt_offline_model_uk", 42)
            .seed("unrelated_key", "parakeet-tdt-v3")
        assertEquals(
            setOf("gigaam-v4-ru-en", "parakeet-tdt-v3", "canary-es", "gigaam-v3-ru"),
            AssistantSettings.selectedSttSpecIds(prefs),
        )
        assertTrue(AssistantSettings.selectedSttSpecIds(FakeSharedPreferences()).isEmpty())
    }

    @Test
    fun `sttSelectionFromPrefs is one consistent snapshot equal to the individual getters`() {
        val prefs = FakeSharedPreferences()
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.NL), "whisper-turbo")
            .seed(AssistantSettings.KEY_STT_SOURCE, "google")
            .seed(SttProviderCatalog.modelPref(SttProviderCatalog.ID_OPENROUTER), "microsoft/mai-transcribe-2")
            .seed(AssistantSettings.KEY_STT_LOCAL_FALLBACK, false)
            .seed(AssistantSettings.KEY_LIVE_TRANSCRIPTION, false)
        val selection = AssistantSettings.sttSelectionFromPrefs(prefs, VoiceLanguage.NL)
        val settings = AssistantSettings(prefs)

        assertEquals(SttOfflineSelection.Spec("whisper-turbo"), selection.offline)
        assertEquals(settings.sttOfflineChoice(VoiceLanguage.NL), "whisper-turbo")
        assertEquals("google", selection.source)
        assertEquals(settings.sttSource(), selection.source)
        assertEquals("microsoft/mai-transcribe-2", selection.modelForProvider(SttProviderCatalog.ID_OPENROUTER))
        assertEquals(
            settings.sttModel(SttProviderCatalog.ID_OPENROUTER),
            selection.modelForProvider(SttProviderCatalog.ID_OPENROUTER),
        )
        assertEquals("chat", selection.modelForProvider(SttProviderCatalog.ID_GOOGLE))
        assertFalse(selection.localFallback)
        assertFalse(selection.liveTranscription)
        assertEquals(
            SttOfflineSelection.fromChoice(AssistantSettings.sttOfflineChoiceFromPrefs(prefs, VoiceLanguage.NL)),
            selection.offline,
        )
    }

    @Test
    fun `sttBoundKeyFromPrefs equals the resolver boundKey of the same snapshot`() {
        val prefs = FakeSharedPreferences()
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.RU), "parakeet-tdt-v3")
            .seed(AssistantSettings.KEY_STT_SOURCE, "openrouter")
            .seed(SttProviderCatalog.modelPref(SttProviderCatalog.ID_OPENROUTER), "openai/gpt-transcribe")
            .seed(AssistantSettings.KEY_STT_LOCAL_FALLBACK, false)
        val fromPrefs = AssistantSettings.sttBoundKeyFromPrefs(prefs, VoiceLanguage.RU)
        val fromSelection = SttRouteResolver.boundKey(
            VoiceLanguage.RU,
            AssistantSettings.sttSelectionFromPrefs(prefs, VoiceLanguage.RU),
        )
        assertEquals(fromSelection, fromPrefs)

        val toggled = FakeSharedPreferences().seed(
            AssistantSettings.KEY_STT_LOCAL_FALLBACK, true,
        )
        assertFalse(
            AssistantSettings.sttBoundKeyFromPrefs(toggled, VoiceLanguage.RU) == fromPrefs,
        )
    }

    @Test
    fun `no STT selection key is model-facing`() {
        val sttKeys = listOf(
            AssistantSettings.KEY_STT_SOURCE,
            AssistantSettings.KEY_STT_LOCAL_FALLBACK,
            AssistantSettings.sttOfflineModelKey(VoiceLanguage.RU),
            SttProviderCatalog.modelPref(SttProviderCatalog.ID_OPENROUTER),
            SttProviderCatalog.modelPref(SttProviderCatalog.ID_GOOGLE),
        )
        val (settings, _) = settings()
        sttKeys.forEach { key ->
            assertFalse("$key must not be model-facing", settings.isModelFacingKey(key))
            assertFalse(AssistantSettings.MODEL_FACING_KEYS.contains(key))
        }
        assertTrue(AssistantSettings.MODEL_FACING_KEYS.none { it.startsWith(AssistantSettings.KEY_STT_OFFLINE_PREFIX) })
    }

    @Test
    fun `lockedSttSpecIds unions explicit selections with every ready Auto baseline`() {
        val prefs = FakeSharedPreferences()
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.NL), "whisper-turbo")
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.ES), "cloud")
        // RU/EN are Auto: ready v4 baseline locked. ES is cloud: canary not locked by Auto.
        // NL is explicit: whisper-turbo locked even though it is not ready.
        val locked = AssistantSettings.lockedSttSpecIds(prefs) { spec ->
            spec.id == AsrModelSpec.GIGAAM_V4_RU_EN.id ||
                spec.id == AsrModelSpec.CANARY_ES.id
        }
        assertEquals(setOf("whisper-turbo", "gigaam-v4-ru-en"), locked)
    }

    @Test
    fun `lockedSttSpecIds does not lock an Auto baseline that is not ready`() {
        val locked = AssistantSettings.lockedSttSpecIds(FakeSharedPreferences()) { false }
        assertTrue("nothing on disk to protect, got $locked", locked.isEmpty())
    }

    @Test
    fun `lockedSttSpecIds locks the ready Dutch Auto baseline and the ready legacy Russian v3`() {
        // NL Auto with Parakeet ready locks Parakeet; RU Auto with only v3 ready locks v3
        // (the runnable baseline), not the still-missing v4.
        val nlLocked = AssistantSettings.lockedSttSpecIds(FakeSharedPreferences()) { spec ->
            spec.id == AsrModelSpec.PARAKEET_TDT_V3.id
        }
        assertTrue("parakeet-tdt-v3" in nlLocked)
        assertTrue("gigaam-v4-ru-en" !in nlLocked)

        val ruLocked = AssistantSettings.lockedSttSpecIds(FakeSharedPreferences()) { spec ->
            spec.id == AsrModelSpec.GIGAAM_V3_RU.id
        }
        assertTrue("gigaam-v3-ru" in ruLocked)
        assertTrue("gigaam-v4-ru-en" !in ruLocked)
    }

    @Test
    fun `lockedSttSpecIds keeps explicit selections and drops auto and cloud choices`() {
        val prefs = FakeSharedPreferences()
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.RU), "parakeet-tdt-v3")
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.DE), "auto")
            .seed(AssistantSettings.sttOfflineModelKey(VoiceLanguage.PL), "cloud")
        val locked = AssistantSettings.lockedSttSpecIds(prefs) { false }
        assertEquals(setOf("parakeet-tdt-v3"), locked)
    }

    @Test
    fun `offline model pref keys are per language`() {
        assertEquals("stt_offline_model_ru", AssistantSettings.sttOfflineModelKey(VoiceLanguage.RU))
        assertEquals("stt_offline_model_nl", AssistantSettings.sttOfflineModelKey(VoiceLanguage.NL))
        assertEquals("stt_offline_model_en", AssistantSettings.sttOfflineModelKey(VoiceLanguage.EN))
    }
}
