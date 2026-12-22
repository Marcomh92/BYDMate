package com.bydmate.app.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageRoutedAsrTest {

    private class RecordingAsr(
        private val ready: Boolean = true,
        private val warm: Boolean = true,
        private val event: ContinuousAsrEvent? = null,
    ) : ContinuousAsr {
        var isReadyCalls = 0
        var isWarmCalls = 0
        var warmUpCalls = 0
        var transcribeCalls = 0
        var releaseCalls = 0

        override fun isReady(): Boolean {
            isReadyCalls++
            return ready
        }

        override fun isWarm(): Boolean {
            isWarmCalls++
            return warm
        }

        override fun warmUp() {
            warmUpCalls++
        }

        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> {
            transcribeCalls++
            return if (event != null) flowOf(event) else flowOf()
        }

        override fun release() {
            releaseCalls++
        }
    }

    /** Offline key for [spec], or the no-fallback cloud key when null. */
    private fun key(spec: AsrModelSpec?): SttEngineKey =
        if (spec == null) SttEngineKey.Cloud(null) else SttEngineKey.Offline(spec)

    private fun label(key: SttEngineKey): String = when (key) {
        is SttEngineKey.Offline -> key.spec.id
        is SttEngineKey.Cloud -> "cloud"
    }

    /** RU/EN -> v4 offline; everything else -> cloud. boundKey is the language code. */
    private fun baselineRouter(
        currentLanguage: () -> VoiceLanguage,
        engines: MutableMap<SttEngineKey, RecordingAsr>,
    ): LanguageRoutedAsr = LanguageRoutedAsr(
        language = currentLanguage,
        runnable = { lang ->
            if (lang == VoiceLanguage.RU || lang == VoiceLanguage.EN) key(AsrModelSpec.GIGAAM_V4_RU_EN) else key(null)
        },
        engineFor = { k ->
            engines.getOrPut(k) { RecordingAsr(event = ContinuousAsrEvent.Utterance("from-${label(k)}")) }
        },
        boundKey = { it.code },
    )

    @Test
    fun `routes isReady, isWarm, warmUp and transcribe to engine for current language spec`() = runTest {
        var currentLanguage = VoiceLanguage.RU
        val engines = mutableMapOf<SttEngineKey, RecordingAsr>()
        val router = baselineRouter({ currentLanguage }, engines)

        suspend fun exercise(): List<ContinuousAsrEvent> {
            assertTrue(router.isReady())
            assertTrue(router.isWarm())
            router.warmUp()
            return router.transcribe(flowOf(ShortArray(160))).toList()
        }

        assertEquals(listOf(ContinuousAsrEvent.Utterance("from-gigaam-v4-ru-en")), exercise())
        val ruEn = engines.getValue(key(AsrModelSpec.GIGAAM_V4_RU_EN))
        assertEquals(1, ruEn.isReadyCalls)
        assertEquals(1, ruEn.isWarmCalls)
        assertEquals(1, ruEn.warmUpCalls)
        assertEquals(1, ruEn.transcribeCalls)

        currentLanguage = VoiceLanguage.EN
        assertEquals(listOf(ContinuousAsrEvent.Utterance("from-gigaam-v4-ru-en")), exercise())
        assertEquals(2, ruEn.isReadyCalls)
        assertEquals(2, ruEn.isWarmCalls)
        assertEquals(2, ruEn.warmUpCalls)
        assertEquals(2, ruEn.transcribeCalls)

        listOf(VoiceLanguage.DE, VoiceLanguage.KK, VoiceLanguage.AR).forEachIndexed { idx, lang ->
            currentLanguage = lang
            assertEquals(listOf(ContinuousAsrEvent.Utterance("from-cloud")), exercise())
            val cloud = engines.getValue(key(null))
            assertEquals(idx + 1, cloud.isReadyCalls)
            assertEquals(idx + 1, cloud.isWarmCalls)
            assertEquals(idx + 1, cloud.warmUpCalls)
            assertEquals(idx + 1, cloud.transcribeCalls)
        }
    }

    @Test
    fun `caches engines per spec and releases previous engine exactly once on language switch`() = runTest {
        var currentLanguage = VoiceLanguage.RU
        val factoryCounts = mutableMapOf<SttEngineKey, Int>()
        val engines = mutableMapOf<SttEngineKey, RecordingAsr>()
        val router = LanguageRoutedAsr(
            language = { currentLanguage },
            runnable = { lang ->
                if (lang == VoiceLanguage.RU || lang == VoiceLanguage.EN) key(AsrModelSpec.GIGAAM_V4_RU_EN) else key(null)
            },
            engineFor = { k ->
                factoryCounts[k] = (factoryCounts[k] ?: 0) + 1
                engines.getOrPut(k) { RecordingAsr() }
            },
            boundKey = { it.code },
        )

        // RU, EN share GIGAAM_V4_RU_EN
        router.warmUp()
        router.transcribe(flowOf(ShortArray(160))).toList()
        val v4 = engines.getValue(key(AsrModelSpec.GIGAAM_V4_RU_EN))
        assertEquals(1, factoryCounts[key(AsrModelSpec.GIGAAM_V4_RU_EN)])
        assertEquals(0, v4.releaseCalls)

        currentLanguage = VoiceLanguage.EN
        router.warmUp()
        assertEquals(1, factoryCounts[key(AsrModelSpec.GIGAAM_V4_RU_EN)])
        assertEquals(0, v4.releaseCalls)

        // Switch to online-only PL (cloud): releases v4 once and creates cloud once
        currentLanguage = VoiceLanguage.PL
        router.warmUp()
        assertEquals(1, v4.releaseCalls)

        router.transcribe(flowOf(ShortArray(160))).toList()
        router.isReady()
        val cloud = engines.getValue(key(null))
        assertEquals(1, factoryCounts[key(null)])
        assertEquals(1, v4.releaseCalls)
        assertEquals(0, cloud.releaseCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `does not release active engine while transcribe flow is still collecting`() = runTest {
        var currentLanguage = VoiceLanguage.RU
        val aStarted = CompletableDeferred<Unit>()
        val engineA = object : ContinuousAsr {
            var releaseCalls = 0
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                aStarted.complete(Unit)
                pcm.collect { }
            }
            override fun release() {
                releaseCalls++
            }
        }
        val engineB = RecordingAsr()
        val router = LanguageRoutedAsr(
            language = { currentLanguage },
            runnable = { lang -> if (lang == VoiceLanguage.RU) key(AsrModelSpec.GIGAAM_V4_RU_EN) else key(null) },
            engineFor = { k ->
                when (k) {
                    key(AsrModelSpec.GIGAAM_V4_RU_EN) -> engineA
                    key(null) -> engineB
                    else -> error("unexpected key $k")
                }
            },
            boundKey = { it.code },
        )

        val pcm = Channel<ShortArray>(Channel.UNLIMITED)
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm.receiveAsFlow()).toList()
        }
        aStarted.await()

        currentLanguage = VoiceLanguage.PL
        router.warmUp()

        assertEquals(0, engineA.releaseCalls)
        assertEquals(0, engineB.releaseCalls)

        pcm.close()
        collectJob.join()

        assertEquals(1, engineA.releaseCalls)
        assertEquals(0, engineB.releaseCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `language switch stops forwarding frames to open cloud session and completes returned flow`() = runTest {
        var currentLanguage = VoiceLanguage.PL
        val cloudSubscribed = CompletableDeferred<Unit>()
        val receivedFrames = mutableListOf<ShortArray>()
        val cloudEngine = object : ContinuousAsr {
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                cloudSubscribed.complete(Unit)
                pcm.collect { receivedFrames += it }
            }
        }
        val ruEngine = RecordingAsr()
        val router = LanguageRoutedAsr(
            language = { currentLanguage },
            runnable = { lang -> if (lang == VoiceLanguage.PL) key(null) else key(AsrModelSpec.GIGAAM_V4_RU_EN) },
            engineFor = { k -> if (k == key(null)) cloudEngine else ruEngine },
            boundKey = { it.code },
        )

        val pcm = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm).toList()
        }
        cloudSubscribed.await()

        pcm.emit(shortArrayOf(1))
        pcm.emit(shortArrayOf(2))
        assertEquals(2, receivedFrames.size)

        currentLanguage = VoiceLanguage.RU
        pcm.emit(shortArrayOf(3))
        pcm.emit(shortArrayOf(4))

        withTimeout(2_000L) { collectJob.join() }
        assertEquals(2, receivedFrames.size)
    }

    @Test
    fun `transcribe for RU uses v3 engine when runnable returns v3`() = runTest {
        val v3Engine = RecordingAsr(event = ContinuousAsrEvent.Utterance("from-v3"))
        val v4Engine = RecordingAsr(event = ContinuousAsrEvent.Utterance("from-v4"))
        val router = LanguageRoutedAsr(
            language = { VoiceLanguage.RU },
            runnable = { key(AsrModelSpec.GIGAAM_V3_RU) },
            engineFor = { k ->
                when (k) {
                    key(AsrModelSpec.GIGAAM_V3_RU) -> v3Engine
                    key(AsrModelSpec.GIGAAM_V4_RU_EN) -> v4Engine
                    else -> error("unexpected key $k")
                }
            },
            boundKey = { it.code },
        )

        val events = router.transcribe(flowOf(ShortArray(160))).toList()

        assertEquals(listOf(ContinuousAsrEvent.Utterance("from-v3")), events)
        assertEquals(1, v3Engine.transcribeCalls)
        assertEquals(0, v4Engine.transcribeCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `readiness-only runnable switch keeps open session alive because boundKey is unchanged`() = runTest {
        var currentKey: SttEngineKey = key(AsrModelSpec.GIGAAM_V3_RU)
        val v3Subscribed = CompletableDeferred<Unit>()
        val receivedFrames = mutableListOf<ShortArray>()
        val v3Engine = object : ContinuousAsr {
            var releaseCalls = 0
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                v3Subscribed.complete(Unit)
                pcm.collect { receivedFrames += it }
            }
            override fun release() {
                releaseCalls++
            }
        }
        val v4Engine = RecordingAsr(event = ContinuousAsrEvent.Utterance("from-v4"))
        val router = LanguageRoutedAsr(
            language = { VoiceLanguage.RU },
            runnable = { currentKey },
            engineFor = { k ->
                when (k) {
                    key(AsrModelSpec.GIGAAM_V3_RU) -> v3Engine
                    key(AsrModelSpec.GIGAAM_V4_RU_EN) -> v4Engine
                    else -> error("unexpected key $k")
                }
            },
            // Readiness-independent: a download finishing (runnable change only) must not cut.
            boundKey = { "ru|auto" },
        )

        val pcm = Channel<ShortArray>(Channel.UNLIMITED)
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm.receiveAsFlow()).toList()
        }
        v3Subscribed.await()

        pcm.send(shortArrayOf(1))
        pcm.send(shortArrayOf(2))
        assertEquals(2, receivedFrames.size)

        // v4 finishes downloading mid-session: open v3 session must continue receiving frames until pcm ends.
        currentKey = key(AsrModelSpec.GIGAAM_V4_RU_EN)
        pcm.send(shortArrayOf(3))
        pcm.send(shortArrayOf(4))
        assertEquals(4, receivedFrames.size)
        assertTrue(collectJob.isActive)
        assertEquals(0, v3Engine.releaseCalls)

        pcm.close()
        withTimeout(2_000L) { collectJob.join() }

        val nextEvents = router.transcribe(flowOf(shortArrayOf(5))).toList()
        assertEquals(listOf(ContinuousAsrEvent.Utterance("from-v4")), nextEvents)
        assertEquals(1, v4Engine.transcribeCalls)
        assertEquals(1, v3Engine.releaseCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `boundKey change alone cuts open session even when engine key is unchanged`() = runTest {
        var bound = "sel-1"
        val subscribed = CompletableDeferred<Unit>()
        val received = mutableListOf<ShortArray>()
        val engine = object : ContinuousAsr {
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                subscribed.complete(Unit)
                pcm.collect { received += it }
            }
        }
        val router = LanguageRoutedAsr(
            language = { VoiceLanguage.RU },
            runnable = { key(AsrModelSpec.GIGAAM_V4_RU_EN) },
            engineFor = { engine },
            boundKey = { bound },
        )
        val pcm = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { router.transcribe(pcm).toList() }
        subscribed.await()
        pcm.emit(shortArrayOf(1))
        assertEquals(1, received.size)
        bound = "sel-2"
        pcm.emit(shortArrayOf(2))
        pcm.emit(shortArrayOf(3))
        withTimeout(2_000L) { job.join() }
        assertEquals(1, received.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `re-selecting engine before deferred release cancels that release`() = runTest {
        var currentKey: SttEngineKey = key(AsrModelSpec.GIGAAM_V3_RU)
        val v3Subscribed = CompletableDeferred<Unit>()
        val v3Engine = object : ContinuousAsr {
            var releaseCalls = 0
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                v3Subscribed.complete(Unit)
                pcm.collect { }
            }
            override fun release() {
                releaseCalls++
            }
        }
        val v4Engine = RecordingAsr()
        val router = LanguageRoutedAsr(
            language = { VoiceLanguage.RU },
            runnable = { currentKey },
            engineFor = { k -> if (k == key(AsrModelSpec.GIGAAM_V3_RU)) v3Engine else v4Engine },
            boundKey = { "ru|auto" },
        )
        val pcm = Channel<ShortArray>(Channel.UNLIMITED)
        val oldJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm.receiveAsFlow()).toList()
        }
        v3Subscribed.await()
        // Switch away while v3 session is in flight -> release deferred.
        currentKey = key(AsrModelSpec.GIGAAM_V4_RU_EN)
        router.warmUp()
        assertEquals(0, v3Engine.releaseCalls)
        // Re-select v3 and start a new session before the old one finishes.
        currentKey = key(AsrModelSpec.GIGAAM_V3_RU)
        val reopened = Channel<ShortArray>(Channel.UNLIMITED)
        val newJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(reopened.receiveAsFlow()).toList()
        }
        // Old session ends: in-flight count drops 2 -> 1, so pending release must not fire.
        pcm.close()
        oldJob.join()
        assertEquals(0, v3Engine.releaseCalls)
        reopened.close()
        newJob.join()
        // Pending release was cancelled on re-select: the engine stays cached and alive.
        assertEquals(0, v3Engine.releaseCalls)
    }

    @Test
    fun `release releases cached engine and is safe when nothing was acquired`() = runTest {
        val engines = mutableMapOf<SttEngineKey, RecordingAsr>()
        val router = baselineRouter({ VoiceLanguage.RU }, engines)
        router.release()
        router.warmUp()
        val v4 = engines.getValue(key(AsrModelSpec.GIGAAM_V4_RU_EN))
        router.release()
        assertEquals(1, v4.releaseCalls)
        // A second release() must not throw. It re-invokes release on the still-cached
        // engine (the cache is not cleared); downstream engine release is idempotent,
        // so only the absence of a crash - not a frozen call count - is pinned here.
        router.release()
        assertTrue(v4.releaseCalls >= 1)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `language switch from RU on v3 to PL still stops forwarding frames to open session`() = runTest {
        var currentLanguage = VoiceLanguage.RU
        val v3Subscribed = CompletableDeferred<Unit>()
        val receivedFrames = mutableListOf<ShortArray>()
        val v3Engine = object : ContinuousAsr {
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                v3Subscribed.complete(Unit)
                pcm.collect { receivedFrames += it }
            }
        }
        val cloudEngine = RecordingAsr()
        val router = LanguageRoutedAsr(
            language = { currentLanguage },
            runnable = { lang: VoiceLanguage -> if (lang == VoiceLanguage.RU) key(AsrModelSpec.GIGAAM_V3_RU) else key(null) },
            engineFor = { k -> if (k == key(null)) cloudEngine else v3Engine },
            boundKey = { it.code },
        )

        val pcm = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm).toList()
        }
        v3Subscribed.await()

        pcm.emit(shortArrayOf(1))
        pcm.emit(shortArrayOf(2))
        assertEquals(2, receivedFrames.size)

        currentLanguage = VoiceLanguage.PL
        pcm.emit(shortArrayOf(3))
        pcm.emit(shortArrayOf(4))

        withTimeout(2_000L) { collectJob.join() }
        assertEquals(2, receivedFrames.size)
    }
}
