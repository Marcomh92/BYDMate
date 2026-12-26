package com.bydmate.app.voice

import com.bydmate.app.voice.online.SttProviderCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Decodes one VAD segment with a local model on the cloud fallback path. The recognizer is loaded
 * by the first decode that needs it and released [idleReleaseMs] after the last one, so a session
 * that stays online holds no local model. Each native load is bracketed with the same crash-loop
 * guard marks the local engine writes, so a corrupt fallback model is recorded the same way as a
 * normal load.
 */
internal class LocalFallbackDecoder(
    private val managerFor: (AsrModelSpec) -> GigaAmModelManager,
    private val loadGuard: AsrLoadGuard?,
    private val idleReleaseMs: Long = IDLE_RELEASE_MS,
    // Test seam: runs the idle release after the delay.
    private val scheduleLater: (Long, () -> Unit) -> Unit = { delayMs, task ->
        releaseScope.launch {
            delay(delayMs)
            task()
        }
    },
    // Last, so callers can pass it as a trailing lambda.
    private val recognizerFactory: (GigaAmModelManager) -> RecognizerHandle,
) {
    // Held through each decode, so a release never closes a recognizer in use.
    private val lock = Any()
    private var loadedSpecId: String? = null
    private var recognizer: RecognizerHandle? = null
    private var uses = 0

    /**
     * Decodes [samples] with [spec]'s local model. Fails without touching native code when the
     * model is not ready on disk or the load guard is tripped. Blocks while another decode runs.
     */
    fun decode(spec: AsrModelSpec, samples: FloatArray): Result<String> = runCatching {
        val manager = managerFor(spec)
        check(manager.isReady()) { "local fallback model ${spec.id} is not ready" }
        check(loadGuard?.isTripped() != true) { "local fallback blocked: load guard tripped" }
        synchronized(lock) {
            try {
                obtainRecognizer(spec, manager).decode(samples)
            } finally {
                releaseWhenIdle()
            }
        }
    }

    /** Releases the cached fallback recognizer, after a running decode; safe to call repeatedly. */
    fun release() {
        synchronized(lock) {
            val current = recognizer
            recognizer = null
            loadedSpecId = null
            runCatching { current?.close() }
        }
    }

    // Caller holds lock. A later decode moves [uses] on, which voids this release.
    private fun releaseWhenIdle() {
        val scheduled = ++uses
        scheduleLater(idleReleaseMs) {
            synchronized(lock) { if (uses == scheduled) release() }
        }
    }

    // Caller holds lock.
    private fun obtainRecognizer(spec: AsrModelSpec, manager: GigaAmModelManager): RecognizerHandle {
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
        return created
    }

    private companion object {
        const val IDLE_RELEASE_MS = 60_000L
        val releaseScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
        return when (val route = resolveRoute(lang)) {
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

    /** The online provider the current selection resolves to; null when it is not a cloud route. */
    suspend fun cloudProviderId(): String? = (resolveRoute(language()) as? SttRoute.Cloud)?.providerId

    private suspend fun resolveRoute(lang: VoiceLanguage): SttRoute {
        val current = selection()
        val localReadiness = mutableMapOf<String, Boolean>()
        val localReady = { spec: AsrModelSpec -> localReadiness.getOrPut(spec.id) { isLocalReady(spec) } }
        val configured = SttProviderCatalog.ALL.associate { it.id to providerConfigured(it.id) }
        return SttRouteResolver.resolve(lang, current, localReady) { id -> configured[id] == true }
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
