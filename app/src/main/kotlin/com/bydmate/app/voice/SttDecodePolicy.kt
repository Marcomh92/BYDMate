package com.bydmate.app.voice

import com.bydmate.app.voice.online.SttProviderCatalog

/**
 * Decodes one VAD segment with a local model on the cloud fallback path. Keeps one loaded
 * recognizer for the current fallback spec and brackets each native load with the same
 * crash-loop guard marks the local engine writes, so a corrupt fallback model is recorded the
 * same way as a normal load.
 */
internal class LocalFallbackDecoder(
    private val managerFor: (AsrModelSpec) -> GigaAmModelManager,
    private val loadGuard: AsrLoadGuard?,
    private val recognizerFactory: (GigaAmModelManager) -> RecognizerHandle,
) {
    private val lock = Any()
    private var loadedSpecId: String? = null
    private var recognizer: RecognizerHandle? = null

    /**
     * Decodes [samples] with [spec]'s local model. Fails without touching native code when the
     * model is not ready on disk or the load guard is tripped.
     */
    fun decode(spec: AsrModelSpec, samples: FloatArray): Result<String> = runCatching {
        val manager = managerFor(spec)
        check(manager.isReady()) { "local fallback model ${spec.id} is not ready" }
        check(loadGuard?.isTripped() != true) { "local fallback blocked: load guard tripped" }
        obtainRecognizer(spec, manager).decode(samples)
    }

    /** Releases the cached fallback recognizer; safe to call repeatedly. */
    fun release() {
        val handle = synchronized(lock) {
            val current = recognizer
            recognizer = null
            loadedSpecId = null
            current
        }
        runCatching { handle?.close() }
    }

    private fun obtainRecognizer(spec: AsrModelSpec, manager: GigaAmModelManager): RecognizerHandle =
        synchronized(lock) {
            val current = recognizer
            if (current != null && loadedSpecId == spec.id) return current
            // Drop the cached handle before creating the replacement so a factory failure can
            // never leave a closed recognizer visible to the next decode (or close it twice).
            recognizer = null
            loadedSpecId = null
            if (current != null) runCatching { current.close() }
            loadGuard?.noteLoadBegin(AsrLoadGuard.ARTIFACT_RECOGNIZER, spec.id.takeIf { it.isNotBlank() })
            val created = recognizerFactory(manager)
            loadGuard?.noteLoadSuccess(AsrLoadGuard.ARTIFACT_RECOGNIZER)
            recognizer = created
            loadedSpecId = spec.id
            created
        }
}

/**
 * Cloud-segment decode policy for the cloud ASR engine: re-resolves the user's current STT
 * selection per utterance, calls the selected online provider with its model, and falls back to
 * the ready local model when the cloud call fails. Keeps the cloud engine itself free of
 * provider knowledge.
 */
@Suppress("LongParameterList") // injected collaborators, one per side effect (resolve, cloud, local)
internal class SttDecodePolicy(
    private val language: () -> VoiceLanguage,
    private val selection: () -> SttSelection,
    private val isLocalReady: (AsrModelSpec) -> Boolean,
    private val providerConfigured: suspend (String) -> Boolean,
    private val transcribeCloud: suspend (
        providerId: String,
        model: String,
        samples: FloatArray,
        language: VoiceLanguage,
    ) -> Result<String>,
    private val decodeLocal: (AsrModelSpec, FloatArray) -> Result<String>,
) {
    /**
     * Decodes one VAD [samples] segment for the current selection. A cloud failure falls back to
     * the route's ready local model when one exists; otherwise the original cloud failure is
     * returned so the controller keeps reporting `DecodeFailed` with the cloud reason.
     */
    suspend fun decode(samples: FloatArray): Result<String> {
        val lang = language()
        val current = selection()
        val localReadiness = mutableMapOf<String, Boolean>()
        val localReady = { spec: AsrModelSpec -> localReadiness.getOrPut(spec.id) { isLocalReady(spec) } }
        val configured = SttProviderCatalog.ALL.associate { it.id to providerConfigured(it.id) }
        val route = SttRouteResolver.resolve(lang, current, localReady) { id -> configured[id] == true }
        return when (route) {
            is SttRoute.Cloud -> cloudWithFallback(route, samples, lang)
            is SttRoute.Offline -> if (route.ready) {
                decodeLocal(route.spec, samples)
            } else {
                Result.failure(IllegalStateException("offline model ${route.spec.id} is not ready"))
            }
            is SttRoute.Unavailable ->
                Result.failure(IllegalStateException("speech recognition unavailable: ${route.reason}"))
        }
    }

    private suspend fun cloudWithFallback(
        route: SttRoute.Cloud,
        samples: FloatArray,
        lang: VoiceLanguage,
    ): Result<String> {
        val cloudResult = transcribeCloud(route.providerId, route.model, samples, lang)
        if (cloudResult.isSuccess) return cloudResult
        val fallback = route.fallbackSpec ?: return cloudResult
        return decodeLocal(fallback, samples).fold(
            onSuccess = { text -> if (text.isNotBlank()) Result.success(text) else cloudResult },
            onFailure = { cloudResult },
        )
    }
}
