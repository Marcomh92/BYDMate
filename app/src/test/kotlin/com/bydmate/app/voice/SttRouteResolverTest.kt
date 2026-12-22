package com.bydmate.app.voice

import com.bydmate.app.voice.online.SttProviderCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U5 route matrix for [SttRouteResolver]: explicit spec never falls back to cloud, invalid ids
 * behave like auto, auto/cloud resolution follows the ready runnable baseline and provider
 * order, [SttRouteResolver.boundKey] is readiness-independent, and [SttRouteResolver.offlineTarget]
 * keeps the setup download target. Also pins [SttOfflineSelection.fromChoice],
 * [defaultSttSelection] and the plain-class (identity-equality) contract of [SttSelection].
 */
class SttRouteResolverTest {

    private fun selection(
        offline: SttOfflineSelection = SttOfflineSelection.Auto,
        source: String = SttProviderCatalog.SOURCE_AUTO,
        models: Map<String, String> = emptyMap(),
        localFallback: Boolean = true,
        liveTranscription: Boolean = true,
    ): SttSelection = SttSelection(
        offline = offline,
        source = source,
        modelForProvider = { id -> models[id] ?: "" },
        localFallback = localFallback,
        liveTranscription = liveTranscription,
    )

    private fun ready(vararg specs: AsrModelSpec): (AsrModelSpec) -> Boolean =
        { spec -> spec in specs }

    private fun providers(vararg ids: String): (String) -> Boolean = { it in ids }

    private fun resolve(
        language: VoiceLanguage,
        selection: SttSelection,
        isReady: (AsrModelSpec) -> Boolean,
        providerReady: (String) -> Boolean = { false },
    ): SttRoute = SttRouteResolver.resolve(language, selection, isReady, providerReady)

    // --- Explicit spec -------------------------------------------------------

    @Test
    fun `explicit ready spec routes offline even when a cloud provider is configured`() {
        val route = resolve(
            VoiceLanguage.EN,
            selection(offline = SttOfflineSelection.Spec("parakeet-tdt-v3")),
            ready(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.PARAKEET_TDT_V3),
            providers(SttProviderCatalog.ID_OPENROUTER),
        )
        val offline = route as SttRoute.Offline
        assertEquals(AsrModelSpec.PARAKEET_TDT_V3, offline.spec)
        assertTrue(offline.ready)
        assertEquals(SttEngineKey.Offline(AsrModelSpec.PARAKEET_TDT_V3), offline.key)
    }

    @Test
    fun `explicit unready spec never falls back to cloud even when provider and baseline are ready`() {
        val route = resolve(
            VoiceLanguage.RU,
            selection(offline = SttOfflineSelection.Spec("parakeet-tdt-v3")),
            ready(AsrModelSpec.GIGAAM_V4_RU_EN),
            providers(SttProviderCatalog.ID_OPENROUTER, SttProviderCatalog.ID_GOOGLE),
        )
        val offline = route as SttRoute.Offline
        assertEquals(AsrModelSpec.PARAKEET_TDT_V3, offline.spec)
        assertFalse(offline.ready)
    }

    @Test
    fun `explicit spec id that is not a candidate for the language behaves like auto`() {
        // whisper-turbo is not selectable for RU; with v4 ready the auto path wins.
        val route = resolve(
            VoiceLanguage.RU,
            selection(offline = SttOfflineSelection.Spec("whisper-turbo")),
            ready(AsrModelSpec.GIGAAM_V4_RU_EN),
            providers(SttProviderCatalog.ID_OPENROUTER),
        )
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, (route as SttRoute.Offline).spec)
    }

    @Test
    fun `unknown explicit spec id behaves like auto and can reach cloud`() {
        val route = resolve(
            VoiceLanguage.NL,
            selection(offline = SttOfflineSelection.Spec("bogus-model")),
            ready(),
            providers(SttProviderCatalog.ID_GOOGLE),
        )
        val cloud = route as SttRoute.Cloud
        assertEquals(SttProviderCatalog.ID_GOOGLE, cloud.providerId)
        assertNull(cloud.fallbackSpec)
    }

    @Test
    fun `explicit spec for legacy v3 is not selectable and falls through to auto baseline`() {
        val route = resolve(
            VoiceLanguage.RU,
            selection(offline = SttOfflineSelection.Spec("gigaam-v3-ru")),
            ready(AsrModelSpec.GIGAAM_V3_RU),
            providers(),
        )
        // Auto baseline: v4 target is not ready but v3 is, so the runnable baseline is v3.
        assertEquals(AsrModelSpec.GIGAAM_V3_RU, (route as SttRoute.Offline).spec)
        assertTrue(route.ready)
    }

    // --- Auto baseline --------------------------------------------------------

    @Test
    fun `auto prefers v4 over ready legacy v3 for Russian`() {
        val route = resolve(
            VoiceLanguage.RU,
            selection(),
            ready(AsrModelSpec.GIGAAM_V3_RU, AsrModelSpec.GIGAAM_V4_RU_EN),
        )
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, (route as SttRoute.Offline).spec)
    }

    @Test
    fun `auto keeps running ready v3 while v4 downloads`() {
        val route = resolve(VoiceLanguage.RU, selection(), ready(AsrModelSpec.GIGAAM_V3_RU))
        val offline = route as SttRoute.Offline
        assertEquals(AsrModelSpec.GIGAAM_V3_RU, offline.spec)
        assertTrue(offline.ready)
    }

    @Test
    fun `auto with nothing ready for Russian falls to cloud when a provider is ready`() {
        val route = resolve(
            VoiceLanguage.RU,
            selection(),
            ready(),
            providers(SttProviderCatalog.ID_OPENROUTER),
        )
        val cloud = route as SttRoute.Cloud
        assertEquals(SttProviderCatalog.ID_OPENROUTER, cloud.providerId)
        assertNull(cloud.fallbackSpec)
        assertEquals(SttEngineKey.Cloud(null), cloud.key)
    }

    @Test
    fun `auto with nothing ready and no provider is Unavailable NO_CLOUD_KEY for Russian`() {
        val route = resolve(VoiceLanguage.RU, selection(), ready(), providers())
        val unavailable = route as SttRoute.Unavailable
        assertEquals(SttUnavailableReason.NO_CLOUD_KEY, unavailable.reason)
        assertEquals(SttEngineKey.Cloud(null), unavailable.key)
    }

    @Test
    fun `auto with baseline unready but another local spec ready still goes cloud, never that spec`() {
        // Only the ready runnable baseline may serve Auto offline; a ready non-baseline
        // candidate (Parakeet for RU) must not be picked up instead of cloud.
        val cloud = resolve(
            VoiceLanguage.RU,
            selection(),
            ready(AsrModelSpec.PARAKEET_TDT_V3),
            providers(SttProviderCatalog.ID_OPENROUTER),
        ) as SttRoute.Cloud
        assertEquals(SttProviderCatalog.ID_OPENROUTER, cloud.providerId)
        assertNull(cloud.fallbackSpec)
        assertEquals(SttEngineKey.Cloud(null), cloud.key)

        val unavailable = resolve(
            VoiceLanguage.RU,
            selection(),
            ready(AsrModelSpec.PARAKEET_TDT_V3),
            providers(),
        ) as SttRoute.Unavailable
        assertEquals(SttUnavailableReason.NO_CLOUD_KEY, unavailable.reason)
    }

    @Test
    fun `auto with a ready baseline routes offline ready and never touches cloud`() {
        val route = resolve(
            VoiceLanguage.ES,
            selection(),
            ready(AsrModelSpec.CANARY_ES),
            providers(SttProviderCatalog.ID_OPENROUTER),
        )
        val offline = route as SttRoute.Offline
        assertEquals(AsrModelSpec.CANARY_ES, offline.spec)
        assertTrue(offline.ready)
    }

    @Test
    fun `invalid explicit spec with nothing ready falls to cloud like auto`() {
        val route = resolve(
            VoiceLanguage.RU,
            selection(offline = SttOfflineSelection.Spec("whisper-turbo")),
            ready(),
            providers(SttProviderCatalog.ID_GOOGLE),
        )
        val cloud = route as SttRoute.Cloud
        assertEquals(SttProviderCatalog.ID_GOOGLE, cloud.providerId)
        assertNull(cloud.fallbackSpec)
    }

    @Test
    fun `invalid explicit spec with nothing ready and no provider is Unavailable NO_CLOUD_KEY`() {
        val route = resolve(
            VoiceLanguage.EN,
            selection(offline = SttOfflineSelection.Spec("bogus-model")),
            ready(),
            providers(),
        )
        assertEquals(
            SttUnavailableReason.NO_CLOUD_KEY,
            (route as SttRoute.Unavailable).reason,
        )
    }

    @Test
    fun `auto for Dutch prefers ready Parakeet over ready Whisper tiny`() {
        val route = resolve(
            VoiceLanguage.NL,
            selection(),
            ready(AsrModelSpec.PARAKEET_TDT_V3, AsrModelSpec.WHISPER_TINY),
        )
        assertEquals(AsrModelSpec.PARAKEET_TDT_V3, (route as SttRoute.Offline).spec)
    }

    @Test
    fun `auto for Dutch falls back to ready Whisper tiny when Parakeet is missing`() {
        val route = resolve(VoiceLanguage.NL, selection(), ready(AsrModelSpec.WHISPER_TINY))
        assertEquals(AsrModelSpec.WHISPER_TINY, (route as SttRoute.Offline).spec)
    }

    @Test
    fun `auto for Dutch with nothing ready goes cloud and exposes no fallback`() {
        val route = resolve(
            VoiceLanguage.NL,
            selection(),
            ready(),
            providers(SttProviderCatalog.ID_OPENROUTER),
        )
        val cloud = route as SttRoute.Cloud
        assertEquals(SttProviderCatalog.ID_OPENROUTER, cloud.providerId)
        assertNull(cloud.fallbackSpec)
        assertEquals(SttEngineKey.Cloud(null), cloud.key)
    }

    @Test
    fun `auto for a cloud-only language with no provider key is Unavailable NO_CLOUD_KEY`() {
        val route = resolve(VoiceLanguage.PL, selection(), ready(AsrModelSpec.PARAKEET_TDT_V3))
        val unavailable = route as SttRoute.Unavailable
        assertEquals(SttUnavailableReason.NO_CLOUD_KEY, unavailable.reason)
        assertEquals(SttEngineKey.Cloud(null), unavailable.key)
    }

    // --- Cloud selection, provider order, local fallback ----------------------

    @Test
    fun `cloud selection exposes ready baseline as fallback only when local fallback is on`() {
        val onRoute = resolve(
            VoiceLanguage.EN,
            selection(offline = SttOfflineSelection.Cloud, localFallback = true),
            ready(AsrModelSpec.GIGAAM_V4_RU_EN),
            providers(SttProviderCatalog.ID_OPENROUTER),
        ) as SttRoute.Cloud
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, onRoute.fallbackSpec)
        assertEquals(SttEngineKey.Cloud(AsrModelSpec.GIGAAM_V4_RU_EN), onRoute.key)

        val offRoute = resolve(
            VoiceLanguage.EN,
            selection(offline = SttOfflineSelection.Cloud, localFallback = false),
            ready(AsrModelSpec.GIGAAM_V4_RU_EN),
            providers(SttProviderCatalog.ID_OPENROUTER),
        ) as SttRoute.Cloud
        assertNull(offRoute.fallbackSpec)
        assertEquals(SttEngineKey.Cloud(null), offRoute.key)
    }

    @Test
    fun `cloud selection never exposes an unready baseline as fallback`() {
        val route = resolve(
            VoiceLanguage.EN,
            selection(offline = SttOfflineSelection.Cloud, localFallback = true),
            ready(),
            providers(SttProviderCatalog.ID_OPENROUTER),
        ) as SttRoute.Cloud
        assertNull(route.fallbackSpec)
    }

    @Test
    fun `cloud selection with no provider serves the ready local fallback directly when enabled`() {
        val route = resolve(
            VoiceLanguage.EN,
            selection(offline = SttOfflineSelection.Cloud, localFallback = true),
            ready(AsrModelSpec.GIGAAM_V4_RU_EN),
            providers(),
        ) as SttRoute.Offline
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, route.spec)
        assertTrue(route.ready)
    }

    @Test
    fun `cloud selection with no provider and fallback off is Unavailable even though a model is ready`() {
        val route = resolve(
            VoiceLanguage.EN,
            selection(offline = SttOfflineSelection.Cloud, localFallback = false),
            ready(AsrModelSpec.GIGAAM_V4_RU_EN),
            providers(),
        ) as SttRoute.Unavailable
        assertEquals(SttUnavailableReason.NO_CLOUD_KEY, route.reason)
    }

    @Test
    fun `auto provider order is OpenRouter then Google and explicit source wins only when ready`() {
        val both = providers(SttProviderCatalog.ID_OPENROUTER, SttProviderCatalog.ID_GOOGLE)
        assertEquals(
            SttProviderCatalog.ID_OPENROUTER,
            (resolve(VoiceLanguage.PL, selection(), ready(), both) as SttRoute.Cloud).providerId,
        )
        assertEquals(
            SttProviderCatalog.ID_GOOGLE,
            (resolve(VoiceLanguage.PL, selection(), ready(), providers(SttProviderCatalog.ID_GOOGLE)) as SttRoute.Cloud).providerId,
        )
        assertEquals(
            SttProviderCatalog.ID_GOOGLE,
            (resolve(
                VoiceLanguage.PL,
                selection(source = SttProviderCatalog.ID_GOOGLE),
                ready(),
                both,
            ) as SttRoute.Cloud).providerId,
        )
        // Explicit Google requested but not configured: auto order falls back to OpenRouter.
        assertEquals(
            SttProviderCatalog.ID_OPENROUTER,
            (resolve(
                VoiceLanguage.PL,
                selection(source = SttProviderCatalog.ID_GOOGLE),
                ready(),
                providers(SttProviderCatalog.ID_OPENROUTER),
            ) as SttRoute.Cloud).providerId,
        )
        // Unknown stored source behaves like auto.
        assertEquals(
            SttProviderCatalog.ID_OPENROUTER,
            (resolve(VoiceLanguage.PL, selection(source = "bogus"), ready(), both) as SttRoute.Cloud).providerId,
        )
    }

    @Test
    fun `cloud route model is the resolved stored model for the picked provider`() {
        val explicit = resolve(
            VoiceLanguage.PL,
            selection(models = mapOf(SttProviderCatalog.ID_OPENROUTER to "openai/whisper-large-v3-turbo")),
            ready(),
            providers(SttProviderCatalog.ID_OPENROUTER),
        ) as SttRoute.Cloud
        assertEquals("openai/whisper-large-v3-turbo", explicit.model)

        val bogus = resolve(
            VoiceLanguage.PL,
            selection(models = mapOf(SttProviderCatalog.ID_OPENROUTER to "bogus/model")),
            ready(),
            providers(SttProviderCatalog.ID_OPENROUTER),
        ) as SttRoute.Cloud
        assertEquals(SttProviderCatalog.MODEL_AUTO, bogus.model)
    }

    // --- Partials flag ---------------------------------------------------------

    @Test
    fun `offline partials require live transcription and a CTC-capable spec`() {
        val ctcLive = resolve(
            VoiceLanguage.RU, selection(liveTranscription = true), ready(AsrModelSpec.GIGAAM_V4_RU_EN),
        ) as SttRoute.Offline
        assertTrue(ctcLive.partials)

        val ctcOff = resolve(
            VoiceLanguage.RU, selection(liveTranscription = false), ready(AsrModelSpec.GIGAAM_V4_RU_EN),
        ) as SttRoute.Offline
        assertFalse(ctcOff.partials)

        val canary = resolve(
            VoiceLanguage.ES, selection(liveTranscription = true), ready(AsrModelSpec.CANARY_ES),
        ) as SttRoute.Offline
        assertFalse(canary.partials)

        val parakeet = resolve(
            VoiceLanguage.NL, selection(liveTranscription = true), ready(AsrModelSpec.PARAKEET_TDT_V3),
        ) as SttRoute.Offline
        assertFalse(parakeet.partials)

        val tiny = resolve(
            VoiceLanguage.NL, selection(liveTranscription = true), ready(AsrModelSpec.WHISPER_TINY),
        ) as SttRoute.Offline
        assertFalse(tiny.partials)
    }

    // --- boundKey --------------------------------------------------------------

    @Test
    fun `boundKey changes with offline choice, source, models, local fallback and live transcription`() {
        val base = selection()
        val baseKey = SttRouteResolver.boundKey(VoiceLanguage.EN, base)
        assertEquals(baseKey, SttRouteResolver.boundKey(VoiceLanguage.EN, selection()))

        assertFalse(baseKey == SttRouteResolver.boundKey(VoiceLanguage.RU, base))
        assertFalse(baseKey == SttRouteResolver.boundKey(VoiceLanguage.EN, selection(offline = SttOfflineSelection.Cloud)))
        assertFalse(
            baseKey == SttRouteResolver.boundKey(
                VoiceLanguage.EN,
                selection(offline = SttOfflineSelection.Spec("parakeet-tdt-v3")),
            ),
        )
        assertFalse(
            baseKey == SttRouteResolver.boundKey(
                VoiceLanguage.EN, selection(source = SttProviderCatalog.ID_GOOGLE),
            ),
        )
        assertFalse(baseKey == SttRouteResolver.boundKey(VoiceLanguage.EN, selection(localFallback = false)))
        assertFalse(baseKey == SttRouteResolver.boundKey(VoiceLanguage.EN, selection(liveTranscription = false)))
        assertFalse(
            baseKey == SttRouteResolver.boundKey(
                VoiceLanguage.EN,
                selection(models = mapOf(SttProviderCatalog.ID_OPENROUTER to "openai/whisper-large-v3-turbo")),
            ),
        )
        assertFalse(
            SttRouteResolver.boundKey(
                VoiceLanguage.EN,
                selection(offline = SttOfflineSelection.Spec("parakeet-tdt-v3")),
            ) ==
                SttRouteResolver.boundKey(
                    VoiceLanguage.EN,
                    selection(offline = SttOfflineSelection.Spec("gigaam-v4-ru-en")),
                ),
        )
    }

    @Test
    fun `boundKey uses resolved models so junk stored models do not churn the session`() {
        val junk = selection(models = mapOf(SttProviderCatalog.ID_OPENROUTER to "bogus/model"))
        val empty = selection()
        assertEquals(
            SttRouteResolver.boundKey(VoiceLanguage.EN, junk),
            SttRouteResolver.boundKey(VoiceLanguage.EN, empty),
        )
    }

    // --- sttSelectionOf ----------------------------------------------------------

    @Test
    fun `sttSelectionOf maps wire values and preserves unknown ids for the resolver`() {
        assertEquals(
            SttOfflineSelection.Auto,
            sttSelectionOf("auto", "auto", { "" }, true, true).offline,
        )
        assertEquals(
            SttOfflineSelection.Cloud,
            sttSelectionOf("cloud", "auto", { "" }, true, true).offline,
        )
        assertEquals(
            SttOfflineSelection.Spec("parakeet-tdt-v3"),
            sttSelectionOf("parakeet-tdt-v3", "auto", { "" }, true, true).offline,
        )
        assertEquals(
            SttOfflineSelection.Spec("bogus"),
            sttSelectionOf("bogus", "auto", { "" }, true, true).offline,
        )
        val selection = sttSelectionOf("auto", "google", { "m-$it" }, false, false)
        assertEquals("google", selection.source)
        assertEquals("m-openrouter", selection.modelForProvider("openrouter"))
        assertFalse(selection.localFallback)
        assertFalse(selection.liveTranscription)
    }

    // --- offlineTarget (setup / language-needs download target) ------------------

    @Test
    fun `offlineTarget for Auto is the baseline even before it is downloaded`() {
        assertEquals(
            AsrModelSpec.GIGAAM_V4_RU_EN,
            SttRouteResolver.offlineTarget(VoiceLanguage.RU, selection(), ready()),
        )
        assertEquals(
            AsrModelSpec.CANARY_ES,
            SttRouteResolver.offlineTarget(VoiceLanguage.ES, selection(), ready()),
        )
        // Ready legacy v3 is the runnable Russian baseline while v4 is missing.
        assertEquals(
            AsrModelSpec.GIGAAM_V3_RU,
            SttRouteResolver.offlineTarget(
                VoiceLanguage.RU,
                selection(),
                ready(AsrModelSpec.GIGAAM_V3_RU),
            ),
        )
    }

    @Test
    fun `offlineTarget for Dutch Auto is null until a ready model exists, then the ready one`() {
        assertNull(SttRouteResolver.offlineTarget(VoiceLanguage.NL, selection(), ready()))
        assertEquals(
            AsrModelSpec.WHISPER_TINY,
            SttRouteResolver.offlineTarget(
                VoiceLanguage.NL,
                selection(),
                ready(AsrModelSpec.WHISPER_TINY),
            ),
        )
        assertEquals(
            AsrModelSpec.PARAKEET_TDT_V3,
            SttRouteResolver.offlineTarget(
                VoiceLanguage.NL,
                selection(),
                ready(AsrModelSpec.PARAKEET_TDT_V3, AsrModelSpec.WHISPER_TINY),
            ),
        )
    }

    @Test
    fun `offlineTarget for an explicit valid spec is that spec even when unready`() {
        assertEquals(
            AsrModelSpec.PARAKEET_TDT_V3,
            SttRouteResolver.offlineTarget(
                VoiceLanguage.RU,
                selection(offline = SttOfflineSelection.Spec("parakeet-tdt-v3")),
                ready(AsrModelSpec.GIGAAM_V4_RU_EN),
            ),
        )
    }

    @Test
    fun `offlineTarget for an invalid explicit spec falls back to the Auto baseline target`() {
        assertEquals(
            AsrModelSpec.GIGAAM_V4_RU_EN,
            SttRouteResolver.offlineTarget(
                VoiceLanguage.RU,
                selection(offline = SttOfflineSelection.Spec("whisper-turbo")),
                ready(),
            ),
        )
        // Dutch has no downloadable Auto target while nothing is ready.
        assertNull(
            SttRouteResolver.offlineTarget(
                VoiceLanguage.NL,
                selection(offline = SttOfflineSelection.Spec("bogus-model")),
                ready(),
            ),
        )
    }

    @Test
    fun `offlineTarget is null for forced cloud and for languages without an offline model`() {
        assertNull(
            SttRouteResolver.offlineTarget(
                VoiceLanguage.RU,
                selection(offline = SttOfflineSelection.Cloud),
                ready(AsrModelSpec.GIGAAM_V4_RU_EN),
            ),
        )
        assertNull(SttRouteResolver.offlineTarget(VoiceLanguage.PL, selection(), ready()))
        assertNull(SttRouteResolver.offlineTarget(VoiceLanguage.KK, selection(), ready()))
    }

    // --- SttOfflineSelection.fromChoice / SttSelection identity -------------------

    @Test
    fun `fromChoice decodes auto and cloud wires and preserves any other id as a spec`() {
        assertEquals(SttOfflineSelection.Auto, SttOfflineSelection.fromChoice("auto"))
        assertEquals(SttOfflineSelection.Cloud, SttOfflineSelection.fromChoice("cloud"))
        assertEquals(
            SttOfflineSelection.Spec("parakeet-tdt-v3"),
            SttOfflineSelection.fromChoice("parakeet-tdt-v3"),
        )
        assertEquals(SttOfflineSelection.Spec("bogus"), SttOfflineSelection.fromChoice("bogus"))
        assertEquals(SttOfflineSelection.Spec(""), SttOfflineSelection.fromChoice(""))
    }

    @Test
    fun `SttSelection is a plain class without structural equality`() {
        // Same field references in both instances: only a generated data-class equals()
        // could make these compare equal, so this fails if SttSelection becomes a data class.
        val base = selection()
        val sameFields = SttSelection(
            base.offline,
            base.source,
            base.modelForProvider,
            base.localFallback,
            base.liveTranscription,
        )
        assertFalse("plain class has identity equality, not structural", base == sameFields)
        assertTrue(base !== sameFields)
    }

    @Test
    fun `defaultSttSelection is Auto with auto source and no live partials`() {
        val neutral = defaultSttSelection()
        assertEquals(SttOfflineSelection.Auto, neutral.offline)
        assertEquals(SttProviderCatalog.SOURCE_AUTO, neutral.source)
        assertFalse(neutral.liveTranscription)
        assertTrue(neutral.localFallback)
        assertEquals("", neutral.modelForProvider(SttProviderCatalog.ID_OPENROUTER))
    }
}
