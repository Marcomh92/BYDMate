package com.bydmate.app.voice

import com.bydmate.app.voice.online.SttProviderCatalog

/** The user's offline-recognition choice for one language (`stt_offline_model_<lang>`). */
sealed interface SttOfflineSelection {
    /** Automatic baseline: the language's default local model when ready, otherwise cloud. */
    data object Auto : SttOfflineSelection

    /** Cloud transcription; the ready local model is only a fallback when local fallback is on. */
    data object Cloud : SttOfflineSelection

    /** A specific offline model; never silently falls back to cloud while selected. */
    data class Spec(val id: String) : SttOfflineSelection

    companion object {
        /** Decodes a stored `stt_offline_model_<lang>` value into its typed selection. */
        fun fromChoice(choice: String): SttOfflineSelection = when (choice) {
            SttRouteResolver.OFFLINE_CLOUD -> Cloud
            SttRouteResolver.OFFLINE_AUTO -> Auto
            else -> Spec(choice)
        }
    }
}

/**
 * Snapshot of the user's STT preferences for one language, read once per resolution.
 * [modelForProvider] answers the stored (unvalidated) model pref of an online provider.
 */
class SttSelection(
    val offline: SttOfflineSelection,
    val source: String,
    val modelForProvider: (String) -> String,
    val localFallback: Boolean,
    val liveTranscription: Boolean,
)

/** Stable engine-cache identity: engines are cached per key, so equal keys share one engine. */
sealed interface SttEngineKey {
    data class Offline(val spec: AsrModelSpec) : SttEngineKey

    /** [fallbackSpec] is the local model a cloud engine falls back to; null = no local fallback. */
    data class Cloud(val fallbackSpec: AsrModelSpec?) : SttEngineKey
}

/** Why no engine can serve a language right now. */
enum class SttUnavailableReason { NO_CLOUD_KEY, NO_OFFLINE_MODEL, GUARD_TRIPPED }

/** Engine route for a language as resolved from the user's [SttSelection]. */
sealed interface SttRoute {
    val key: SttEngineKey

    /** Local engine for [spec]; [ready] false means the model still has to be downloaded. */
    data class Offline(
        val spec: AsrModelSpec,
        val ready: Boolean,
        val partials: Boolean,
        override val key: SttEngineKey,
    ) : SttRoute

    /**
     * Cloud engine via [providerId] with [model]; [fallbackSpec] is the ready local model a
     * failed cloud decode may fall back to (null = none). [ready] mirrors the provider key state.
     */
    data class Cloud(
        val providerId: String,
        val model: String,
        val fallbackSpec: AsrModelSpec?,
        val ready: Boolean,
        override val key: SttEngineKey,
    ) : SttRoute

    /** Neither a usable local model nor a configured cloud provider serves the language. */
    data class Unavailable(
        val reason: SttUnavailableReason,
        override val key: SttEngineKey,
    ) : SttRoute
}

/**
 * Builds a [SttSelection] from raw preference strings; used by UI and setup snapshots that carry
 * settings values instead of a SharedPreferences handle.
 */
fun sttSelectionOf(
    offlineChoice: String,
    source: String,
    modelForProvider: (String) -> String,
    localFallback: Boolean,
    liveTranscription: Boolean,
): SttSelection = SttSelection(
    offline = SttOfflineSelection.fromChoice(offlineChoice),
    source = source,
    modelForProvider = modelForProvider,
    localFallback = localFallback,
    liveTranscription = liveTranscription,
)

/** Neutral selection used when no settings snapshot is available (Auto, cloud defaults, no live partials). */
fun defaultSttSelection(liveTranscription: Boolean = false): SttSelection = SttSelection(
    offline = SttOfflineSelection.Auto,
    source = SttProviderCatalog.SOURCE_AUTO,
    modelForProvider = { "" },
    localFallback = true,
    liveTranscription = liveTranscription,
)

/**
 * Pure resolver from the user's [SttSelection] to the engine [SttRoute] for a language.
 *
 * Resolution: an explicit offline choice wins when valid (a chosen model never silently falls
 * back to cloud; an unknown id behaves like [SttOfflineSelection.Auto]); otherwise the automatic
 * baseline runs when ready, and cloud (explicit source if ready, else OpenRouter then Google)
 * covers the rest. With local fallback on, a ready local baseline is exposed as the cloud
 * route's fallback and serves directly when no cloud provider is configured.
 */
object SttRouteResolver {
    /** Wire value of an automatic offline choice (`stt_offline_model_<lang>`). */
    const val OFFLINE_AUTO = "auto"
    /** Wire value of a forced cloud offline choice (`stt_offline_model_<lang>`). */
    const val OFFLINE_CLOUD = "cloud"

    fun resolve(
        language: VoiceLanguage,
        selection: SttSelection,
        isReady: (AsrModelSpec) -> Boolean,
        providerReady: (String) -> Boolean,
    ): SttRoute {
        val readyBaseline = AsrModelSpec.runnableForLanguage(language, isReady)?.takeIf(isReady)
        return when (val offline = selection.offline) {
            is SttOfflineSelection.Cloud ->
                cloudRoute(language, readyBaseline, selection, providerReady)
            is SttOfflineSelection.Spec -> {
                val chosen = selectableSpec(language, offline.id)
                if (chosen != null) {
                    offlineRoute(chosen, selection, ready = isReady(chosen))
                } else {
                    readyBaseline?.let { offlineRoute(it, selection, ready = true) }
                        ?: cloudRoute(language, readyBaseline, selection, providerReady)
                }
            }
            is SttOfflineSelection.Auto ->
                readyBaseline?.let { offlineRoute(it, selection, ready = true) }
                    ?: cloudRoute(language, readyBaseline, selection, providerReady)
        }
    }

    /**
     * Local model the setup flow and language-needs UI should offer or inspect for [language]:
     * an explicit valid model, else the language's Auto baseline target even when it still has to
     * be downloaded. Null for a forced cloud selection, a language without an offline model, or
     * an Auto language whose baseline cannot be selected locally yet (Dutch Auto returns null
     * until a ready Parakeet or Whisper model exists, matching its runtime route). Unlike
     * [resolve] this never substitutes cloud for an unready Auto target.
     */
    fun offlineTarget(
        language: VoiceLanguage,
        selection: SttSelection,
        isReady: (AsrModelSpec) -> Boolean,
    ): AsrModelSpec? = when (val offline = selection.offline) {
        is SttOfflineSelection.Cloud -> null
        is SttOfflineSelection.Auto -> AsrModelSpec.runnableForLanguage(language, isReady)
        is SttOfflineSelection.Spec ->
            selectableSpec(language, offline.id) ?: AsrModelSpec.runnableForLanguage(language, isReady)
    }

    /**
     * Readiness-independent identity of the user's selection for [language], used to cut the
     * active listening session when a choice changes mid-session. Deliberately excludes model
     * readiness so a background download finishing never interrupts a session.
     */
    fun boundKey(language: VoiceLanguage, selection: SttSelection): String {
        val offline = when (val choice = selection.offline) {
            is SttOfflineSelection.Auto -> OFFLINE_AUTO
            is SttOfflineSelection.Cloud -> OFFLINE_CLOUD
            is SttOfflineSelection.Spec -> choice.id
        }
        val models = SttProviderCatalog.ALL.joinToString(",") { provider ->
            provider.id + "=" + SttProviderCatalog.resolveModel(
                provider.id,
                selection.modelForProvider(provider.id),
            )
        }
        return "${language.code}|$offline|${selection.source}|$models|${selection.localFallback}|${selection.liveTranscription}"
    }

    private fun offlineRoute(
        spec: AsrModelSpec,
        selection: SttSelection,
        ready: Boolean,
    ): SttRoute.Offline = SttRoute.Offline(
        spec = spec,
        ready = ready,
        partials = selection.liveTranscription && spec.partialsCapable,
        key = SttEngineKey.Offline(spec),
    )

    private fun selectableSpec(language: VoiceLanguage, id: String): AsrModelSpec? =
        AsrModelSpec.candidatesFor(language).firstOrNull { it.id == id }

    private fun cloudRoute(
        language: VoiceLanguage,
        readyBaseline: AsrModelSpec?,
        selection: SttSelection,
        providerReady: (String) -> Boolean,
    ): SttRoute {
        val fallback = readyBaseline?.takeIf {
            selection.localFallback && language.code in it.languages
        }
        val providerId = pickProvider(selection.source, providerReady)
        if (providerId == null) {
            return if (fallback != null) {
                SttRoute.Offline(
                    spec = fallback,
                    ready = true,
                    partials = selection.liveTranscription && fallback.partialsCapable,
                    key = SttEngineKey.Offline(fallback),
                )
            } else {
                SttRoute.Unavailable(SttUnavailableReason.NO_CLOUD_KEY, SttEngineKey.Cloud(null))
            }
        }
        return SttRoute.Cloud(
            providerId = providerId,
            model = SttProviderCatalog.resolveModel(providerId, selection.modelForProvider(providerId)),
            fallbackSpec = fallback,
            ready = true,
            key = SttEngineKey.Cloud(fallback),
        )
    }

    private fun pickProvider(
        source: String,
        providerReady: (String) -> Boolean,
    ): String? {
        val explicit = SttProviderCatalog.byId(source)
        if (explicit != null && providerReady(explicit.id)) return explicit.id
        return SttProviderCatalog.ALL.firstOrNull { provider -> providerReady(provider.id) }?.id
    }
}
