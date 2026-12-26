package com.bydmate.app.voice

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Routes [ContinuousAsr] calls to the engine identified by the active language's [SttEngineKey]
 * (local spec or cloud route, as resolved by [SttRouteResolver]). Caches one engine per key and
 * releases the previous engine once whenever the resolved key changes, deferring release while any
 * [transcribe] session is still collecting on that engine.
 *
 * [boundKey] is a readiness-independent identity of the live STT selection for a language: the
 * PCM flow is cut when it changes mid-session so the next press uses the new selection, while a
 * model download finishing never interrupts an active session.
 */
@Suppress("TooManyFunctions") // forwards ContinuousAsr's whole surface
class LanguageRoutedAsr(
    private val language: () -> VoiceLanguage,
    private val runnable: (VoiceLanguage) -> SttEngineKey,
    private val engineFor: (SttEngineKey) -> ContinuousAsr,
    private val boundKey: (VoiceLanguage) -> String,
) : ContinuousAsr {

    private val lock = Any()
    private val engines = mutableMapOf<SttEngineKey, ContinuousAsr>()
    private val inFlight = IdentityHashMap<ContinuousAsr, Int>()
    private val pendingRelease: MutableSet<ContinuousAsr> = Collections.newSetFromMap(IdentityHashMap())
    private var activeKey: SttEngineKey? = null
    private var hasActive = false

    private fun acquireCurrent(retainSession: Boolean = false): Pair<String, ContinuousAsr> {
        val lang = language()
        val key = runnable(lang)
        val bound = boundKey(lang)
        var releaseNow: ContinuousAsr? = null
        val next = synchronized(lock) {
            val nextEngine = engines.getOrPut(key) { engineFor(key) }
            // Re-selecting an engine before its deferred release cancels that release.
            pendingRelease.remove(nextEngine)
            if (hasActive && activeKey != key) {
                val prevEngine = engines[activeKey]
                if (prevEngine != null && prevEngine !== nextEngine) {
                    if ((inFlight[prevEngine] ?: 0) > 0) {
                        pendingRelease += prevEngine
                    } else {
                        releaseNow = prevEngine
                    }
                }
            }
            activeKey = key
            hasActive = true
            if (retainSession) {
                inFlight[nextEngine] = (inFlight[nextEngine] ?: 0) + 1
            }
            nextEngine
        }
        releaseNow?.release()
        return bound to next
    }

    private fun finishSession(engine: ContinuousAsr) {
        val shouldRelease = synchronized(lock) {
            val remaining = (inFlight[engine] ?: 1) - 1
            if (remaining <= 0) {
                inFlight.remove(engine)
                pendingRelease.remove(engine)
            } else {
                inFlight[engine] = remaining
                false
            }
        }
        if (shouldRelease) engine.release()
    }

    private fun current(): ContinuousAsr = acquireCurrent().second

    override fun isReady(): Boolean = current().isReady()

    override fun isWarm(): Boolean = current().isWarm()

    override fun requiresWarmBeforeListening(): Boolean = current().requiresWarmBeforeListening()

    override fun warmUp() = current().warmUp()

    override suspend fun prewarmConnection() = current().prewarmConnection()

    override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = transcribe(pcm) {}

    override fun transcribe(
        pcm: Flow<ShortArray>,
        onSpeechActivity: (Boolean) -> Unit,
    ): Flow<ContinuousAsrEvent> = transcribe(pcm, PhraseGate.Open, onSpeechActivity)

    override fun transcribe(
        pcm: Flow<ShortArray>,
        gate: PhraseGate,
        onSpeechActivity: (Boolean) -> Unit,
    ): Flow<ContinuousAsrEvent> = flow {
        val (bound, engine) = acquireCurrent(retainSession = true)
        try {
            val gatedPcm = pcm.takeWhile { boundKey(language()) == bound }
            emitAll(engine.transcribe(gatedPcm, gate, onSpeechActivity))
        } finally {
            finishSession(engine)
        }
    }

    override fun release() {
        val releaseNow = mutableListOf<ContinuousAsr>()
        synchronized(lock) {
            hasActive = false
            activeKey = null
            for (engine in engines.values) {
                if ((inFlight[engine] ?: 0) > 0) {
                    pendingRelease += engine
                } else {
                    pendingRelease.remove(engine)
                    releaseNow += engine
                }
            }
        }
        releaseNow.forEach { it.release() }
    }
}
