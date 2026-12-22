package com.bydmate.app.ui.settings

import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.SttOfflineSelection
import com.bydmate.app.voice.SttRoute
import com.bydmate.app.voice.SttSelection
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.SttProviderCatalog
import com.bydmate.app.voice.online.TtsRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageNeedsTest {

    @Test
    fun `SettingsUiState STT helpers build the selection, gate providers and resolve routes`() {
        val explicit = SettingsUiState(
            voiceLanguage = "nl",
            openRouterApiKey = "sk",
            openRouterModel = "m",
            sttOfflineChoice = "whisper-turbo",
            sttSource = SttProviderCatalog.ID_GOOGLE,
            sttOnlineModels = mapOf(SttProviderCatalog.ID_GOOGLE to "chat"),
            sttLocalFallback = false,
            assistantLiveTranscription = true,
            asrReady = setOf(AsrModelSpec.WHISPER_LARGE_V3_TURBO.id),
        )

        val selection = explicit.toSttSelection()
        assertEquals(SttOfflineSelection.Spec("whisper-turbo"), selection.offline)
        assertEquals(SttProviderCatalog.ID_GOOGLE, selection.source)
        assertEquals("chat", selection.modelForProvider(SttProviderCatalog.ID_GOOGLE))
        assertFalse(selection.localFallback)
        assertTrue(selection.liveTranscription)

        // Provider gate is the catalog keyPrefs through the single pref mapping.
        assertTrue(explicit.sttProviderReady(SttProviderCatalog.ID_OPENROUTER))
        assertFalse(explicit.sttProviderReady(SttProviderCatalog.ID_GOOGLE))
        assertFalse(explicit.sttProviderReady("bogus-provider"))
        val keyOnly = explicit.copy(openRouterModel = "")
        assertFalse(keyOnly.sttProviderReady(SttProviderCatalog.ID_OPENROUTER))
        val googleKeyed = explicit.copy(googleApiKey = "g")
        assertTrue(googleKeyed.sttProviderReady(SttProviderCatalog.ID_GOOGLE))

        val route = sttRouteFor(VoiceLanguage.NL, explicit) as SttRoute.Offline
        assertEquals(AsrModelSpec.WHISPER_LARGE_V3_TURBO, route.spec)
        assertTrue(route.ready)
        assertEquals(
            AsrModelSpec.WHISPER_LARGE_V3_TURBO,
            sttOfflineTargetFor(VoiceLanguage.NL, explicit),
        )

        // Auto Russian with nothing ready: offline target is still v4 for setup.
        val autoRu = SettingsUiState(voiceLanguage = "ru", sttOfflineChoice = "auto")
        assertEquals(
            AsrModelSpec.GIGAAM_V4_RU_EN,
            sttOfflineTargetFor(VoiceLanguage.RU, autoRu),
        )
        // Auto Dutch with nothing ready has no offline target.
        assertNull(sttOfflineTargetFor(VoiceLanguage.NL, autoRu.copy(voiceLanguage = "nl")))
    }

    @Suppress("LongMethod") // one table of ready-state combinations for Russian
    @Test
    fun `RU accepts v4 or legacy v3 recognition model and checks VAD when offline voice is ready`() {
        val v3 = AsrModelSpec.GIGAAM_V3_RU.id
        val v4 = AsrModelSpec.GIGAAM_V4_RU_EN.id
        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(v4),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )

        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(v3),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.SPEECH_DETECTOR),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(v3),
                vadReady = false,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.SPEECH_DETECTOR),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(v4),
                vadReady = false,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )
    }

    @Test
    fun `EN checks v4 recognition model and offline voice readiness in enum order`() {
        val v4 = AsrModelSpec.GIGAAM_V4_RU_EN.id
        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL, LanguageNeed.VOICE),
            languageNeeds(
                language = VoiceLanguage.EN,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = emptySet(),
            ),
        )

        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.EN,
                openRouterKeySet = false,
                asrReady = setOf(v4),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = setOf("mark"),
            ),
        )
    }

    @Test
    fun `DE requires VAD and a cloud key when missing and never requires RECOGNITION_MODEL`() {
        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.DE,
                openRouterKeySet = true,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = OnlineVoiceCatalog.GEMINI,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.CLOUD_KEY, LanguageNeed.SPEECH_DETECTOR),
            languageNeeds(
                language = VoiceLanguage.DE,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = false,
                ttsSource = OnlineVoiceCatalog.GEMINI,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.CLOUD_KEY, LanguageNeed.SPEECH_DETECTOR),
            languageNeeds(
                language = VoiceLanguage.DE,
                openRouterKeySet = false,
                asrReady = setOf(AsrModelSpec.GIGAAM_V3_RU.id, AsrModelSpec.GIGAAM_V4_RU_EN.id),
                vadReady = false,
                ttsSource = OnlineVoiceCatalog.GEMINI,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            ),
        )
    }

    @Test
    fun `KK with offline source and missing key never lists VOICE for non-Kazakh offline voice`() {
        assertEquals(
            listOf(LanguageNeed.CLOUD_KEY),
            languageNeeds(
                language = VoiceLanguage.KK,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = emptySet(),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.CLOUD_KEY, LanguageNeed.SPEECH_DETECTOR),
            languageNeeds(
                language = VoiceLanguage.KK,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = false,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            ),
        )
    }

    @Test
    fun `gemini and seed ttsSources never yield VOICE`() {
        val sources = listOf(OnlineVoiceCatalog.GEMINI, OnlineVoiceCatalog.SEED)
        for (source in sources) {
            assertEquals(
                emptyList<LanguageNeed>(),
                languageNeeds(
                    language = VoiceLanguage.RU,
                    openRouterKeySet = true,
                    asrReady = setOf(AsrModelSpec.GIGAAM_V3_RU.id),
                    vadReady = true,
                    ttsSource = source,
                    ttsVoice = "dmitri",
                    ttsReady = emptySet(),
                ),
            )
            assertEquals(
                emptyList<LanguageNeed>(),
                languageNeeds(
                    language = VoiceLanguage.EN,
                    openRouterKeySet = true,
                    asrReady = setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id),
                    vadReady = true,
                    ttsSource = source,
                    ttsVoice = "mark",
                    ttsReady = emptySet(),
                ),
            )
            assertEquals(
                emptyList<LanguageNeed>(),
                languageNeeds(
                    language = VoiceLanguage.DE,
                    openRouterKeySet = true,
                    asrReady = emptySet(),
                    vadReady = true,
                    ttsSource = source,
                    ttsVoice = "dmitri",
                    ttsReady = emptySet(),
                ),
            )
        }
    }

    @Test
    fun `RU with gemini or seed source requires a cloud key without duplicating it on online-only languages`() {
        val v3 = AsrModelSpec.GIGAAM_V3_RU.id
        for (source in listOf(OnlineVoiceCatalog.GEMINI, OnlineVoiceCatalog.SEED)) {
            val ruNeeds = languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(v3),
                vadReady = true,
                ttsSource = source,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            )
            assertTrue("expected CLOUD_KEY for RU with $source, got $ruNeeds", LanguageNeed.CLOUD_KEY in ruNeeds)

            val plNeeds = languageNeeds(
                language = VoiceLanguage.PL,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = source,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            )
            assertEquals(1, plNeeds.count { it == LanguageNeed.CLOUD_KEY })
        }
    }

    @Test
    fun `offline source with voice not speaking the language requires VOICE`() {
        val v4 = AsrModelSpec.GIGAAM_V4_RU_EN.id
        val needs = languageNeeds(
            language = VoiceLanguage.EN,
            openRouterKeySet = false,
            asrReady = setOf(v4),
            vadReady = true,
            ttsSource = TtsRouter.OFFLINE,
            ttsVoice = "dmitri",
            ttsReady = setOf("dmitri"),
        )
        assertTrue("expected VOICE when offline EN uses Russian-only dmitri, got $needs", LanguageNeed.VOICE in needs)
    }

    @Test
    fun `NL accepts a Google-only key for Gemini but still needs an OpenRouter key for Seed`() {
        val geminiGoogleOnly = languageNeeds(
            language = VoiceLanguage.NL,
            openRouterKeySet = false,
            googleKeySet = true,
            asrReady = emptySet(),
            vadReady = true,
            ttsSource = OnlineVoiceCatalog.GEMINI,
            ttsVoice = "dmitri",
            ttsReady = emptySet(),
        )
        assertTrue("expected no CLOUD_KEY for NL Gemini with Google key, got $geminiGoogleOnly", LanguageNeed.CLOUD_KEY !in geminiGoogleOnly)

        val seedGoogleOnly = languageNeeds(
            language = VoiceLanguage.NL,
            openRouterKeySet = false,
            googleKeySet = true,
            asrReady = emptySet(),
            vadReady = true,
            ttsSource = OnlineVoiceCatalog.SEED,
            ttsVoice = "dmitri",
            ttsReady = emptySet(),
        )
        assertTrue("expected CLOUD_KEY for NL Seed with Google-only key, got $seedGoogleOnly", LanguageNeed.CLOUD_KEY in seedGoogleOnly)

        val geminiNoKey = languageNeeds(
            language = VoiceLanguage.NL,
            openRouterKeySet = false,
            googleKeySet = false,
            asrReady = emptySet(),
            vadReady = true,
            ttsSource = OnlineVoiceCatalog.GEMINI,
            ttsVoice = "dmitri",
            ttsReady = emptySet(),
        )
        assertTrue("expected CLOUD_KEY for NL Gemini without any key, got $geminiNoKey", LanguageNeed.CLOUD_KEY in geminiNoKey)
    }

    @Test
    fun `NL with offline pim ready and VAD ready has no needs`() {
        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.NL,
                openRouterKeySet = false,
                googleKeySet = true,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "pim",
                ttsReady = setOf("pim"),
            ),
        )
    }

    @Test
    fun `NL with offline source but missing pim voice requires VOICE`() {
        val needs = languageNeeds(
            language = VoiceLanguage.NL,
            openRouterKeySet = false,
            googleKeySet = true,
            asrReady = emptySet(),
            vadReady = true,
            ttsSource = TtsRouter.OFFLINE,
            ttsVoice = "dmitri",
            ttsReady = setOf("dmitri"),
        )
        assertTrue("expected VOICE when offline NL uses dmitri, got $needs", LanguageNeed.VOICE in needs)
    }

    // --- U5 resolver-based ASR needs -------------------------------------------

    private fun enNeeds(
        asrReady: Set<String>,
        vadReady: Boolean,
        sttOfflineChoice: String = "auto",
        openRouterKeySet: Boolean = false,
        sttLocalFallback: Boolean = true,
    ): List<LanguageNeed> = languageNeeds(
        language = VoiceLanguage.EN,
        openRouterKeySet = openRouterKeySet,
        asrReady = asrReady,
        vadReady = vadReady,
        ttsSource = TtsRouter.OFFLINE,
        ttsVoice = "mark",
        ttsReady = setOf("mark"),
        stt = SttSelection(
            offline = SttOfflineSelection.fromChoice(sttOfflineChoice),
            source = "auto",
            modelForProvider = { "" },
            localFallback = sttLocalFallback,
            liveTranscription = false,
        ),
    )

    @Test
    fun `explicit unready offline choice requires the model and suppresses the VAD-only need`() {
        // v4 ready is irrelevant: the user explicitly selected Parakeet, which is missing.
        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL),
            enNeeds(
                asrReady = setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id),
                vadReady = false,
                sttOfflineChoice = "parakeet-tdt-v3",
                openRouterKeySet = true,
            ),
        )
    }

    @Test
    fun `explicit ready offline choice only asks for the speech detector when VAD is missing`() {
        assertEquals(
            listOf(LanguageNeed.SPEECH_DETECTOR),
            enNeeds(
                asrReady = setOf(AsrModelSpec.PARAKEET_TDT_V3.id),
                vadReady = false,
                sttOfflineChoice = "parakeet-tdt-v3",
            ),
        )
        assertEquals(
            emptyList<LanguageNeed>(),
            enNeeds(
                asrReady = setOf(AsrModelSpec.PARAKEET_TDT_V3.id),
                vadReady = true,
                sttOfflineChoice = "parakeet-tdt-v3",
            ),
        )
    }

    @Test
    fun `cloud choice with a provider key needs no recognition model`() {
        assertEquals(
            emptyList<LanguageNeed>(),
            enNeeds(asrReady = emptySet(), vadReady = true, sttOfflineChoice = "cloud", openRouterKeySet = true),
        )
        assertEquals(
            listOf(LanguageNeed.SPEECH_DETECTOR),
            enNeeds(asrReady = emptySet(), vadReady = false, sttOfflineChoice = "cloud", openRouterKeySet = true),
        )
    }

    @Test
    fun `cloud choice without a key is satisfied by the ready local fallback only when fallback is on`() {
        assertEquals(
            emptyList<LanguageNeed>(),
            enNeeds(
                asrReady = setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id),
                vadReady = true,
                sttOfflineChoice = "cloud",
                sttLocalFallback = true,
            ),
        )
        assertEquals(
            listOf(LanguageNeed.CLOUD_KEY),
            enNeeds(
                asrReady = setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id),
                vadReady = true,
                sttOfflineChoice = "cloud",
                sttLocalFallback = false,
            ),
        )
    }

    @Test
    fun `auto Dutch with nothing ready and no key asks for a cloud key, never a recognition model`() {
        assertEquals(
            listOf(LanguageNeed.CLOUD_KEY, LanguageNeed.SPEECH_DETECTOR),
            languageNeeds(
                language = VoiceLanguage.NL,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = false,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "pim",
                ttsReady = setOf("pim"),
            ),
        )
    }

    @Test
    fun `invalid explicit choice for the language falls back to the auto baseline need`() {
        // whisper-turbo is not a Russian candidate: ready v4 satisfies, missing v4 asks for it.
        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
                stt = SttSelection(
                    offline = SttOfflineSelection.Spec("whisper-turbo"),
                    source = "auto",
                    modelForProvider = { "" },
                    localFallback = true,
                    liveTranscription = false,
                ),
            ),
        )
        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
                stt = SttSelection(
                    offline = SttOfflineSelection.Spec("whisper-turbo"),
                    source = "auto",
                    modelForProvider = { "" },
                    localFallback = true,
                    liveTranscription = false,
                ),
            ),
        )
    }

    @Test
    fun `auto with a missing baseline still asks for the recognition model even with a cloud key`() {
        // offlineTarget-first: setup keeps offering the local download while the runtime
        // Auto route may already transcribe via cloud.
        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = true,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )
        // Exact list: ES Auto target (Canary) is missing, and dmitri is not an ES voice,
        // so the VOICE need rides along after RECOGNITION_MODEL.
        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL, LanguageNeed.VOICE),
            languageNeeds(
                language = VoiceLanguage.ES,
                openRouterKeySet = true,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            ),
        )
    }

    @Test
    fun `auto Dutch with ready whisper tiny satisfies recognition through the runnable baseline`() {
        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.NL,
                openRouterKeySet = false,
                googleKeySet = true,
                asrReady = setOf(AsrModelSpec.WHISPER_TINY.id),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "pim",
                ttsReady = setOf("pim"),
            ),
        )
    }

    @Test
    fun `cloud key need is never duplicated when both ASR and agent paths require it`() {
        val needs = languageNeeds(
            language = VoiceLanguage.KK,
            openRouterKeySet = false,
            asrReady = emptySet(),
            vadReady = false,
            ttsSource = TtsRouter.OFFLINE,
            ttsVoice = "dmitri",
            ttsReady = emptySet(),
            stt = SttSelection(
                offline = SttOfflineSelection.Cloud,
                source = "auto",
                modelForProvider = { "" },
                localFallback = true,
                liveTranscription = false,
            ),
        )
        assertEquals(listOf(LanguageNeed.CLOUD_KEY, LanguageNeed.SPEECH_DETECTOR), needs)
        assertEquals(needs.size, needs.distinct().size)
    }
}
