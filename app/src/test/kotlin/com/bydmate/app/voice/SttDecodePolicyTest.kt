package com.bydmate.app.voice

import com.bydmate.app.voice.online.SttProviderCatalog
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * U5 decode policy: the live per-utterance provider check, cloud-to-local fallback preserving
 * the cloud failure, and the [LocalFallbackDecoder] recognizer cache safety (factory failures
 * must never leave a closed handle cached or close one twice).
 */
class SttDecodePolicyTest {

    private class FakeHandle(
        var text: String = "decoded",
        var failure: Throwable? = null,
    ) : RecognizerHandle {
        var closeCount = 0
        var decodeCount = 0
        override fun decode(samples: FloatArray): String {
            decodeCount++
            failure?.let { throw it }
            return text
        }
        override fun close() {
            closeCount++
        }
    }

    private class Harness(
        var language: VoiceLanguage = VoiceLanguage.PL,
        var selection: SttSelection = SttSelection(
            offline = SttOfflineSelection.Auto,
            source = SttProviderCatalog.SOURCE_AUTO,
            modelForProvider = { "" },
            localFallback = true,
            liveTranscription = true,
        ),
        var readyIds: Set<String> = emptySet(),
        var configuredIds: Set<String> = setOf(SttProviderCatalog.ID_OPENROUTER),
        var cloudResult: Result<String> = Result.success("cloud text"),
        var localResult: Result<String> = Result.success("local text"),
    ) {
        val cloudCalls = mutableListOf<Pair<String, String>>()
        val localCalls = mutableListOf<AsrModelSpec>()

        val policy = SttDecodePolicy(
            language = { language },
            selection = { selection },
            isLocalReady = { spec -> spec.id in readyIds },
            providerConfigured = { id -> id in configuredIds },
            transcribeCloud = { providerId, model, _, _ ->
                cloudCalls += providerId to model
                cloudResult
            },
            decodeLocal = { spec, _ ->
                localCalls += spec
                localResult
            },
        )
    }

    private fun cloudSelection(localFallback: Boolean = true) = SttSelection(
        offline = SttOfflineSelection.Cloud,
        source = SttProviderCatalog.SOURCE_AUTO,
        modelForProvider = { "" },
        localFallback = localFallback,
        liveTranscription = true,
    )

    private val samples = floatArrayOf(0.1f, 0.2f)

    @Test
    fun `cloud success is returned and local fallback is not touched`() = runTest {
        val harness = Harness()
        val result = harness.policy.decode(samples)
        assertEquals(Result.success("cloud text"), result)
        assertEquals(
            listOf(SttProviderCatalog.ID_OPENROUTER to SttProviderCatalog.MODEL_AUTO),
            harness.cloudCalls,
        )
        assertTrue(harness.localCalls.isEmpty())
    }

    @Test
    fun `provider configured is re-checked per utterance so a lost key stops cloud calls`() = runTest {
        val harness = Harness()
        assertTrue(harness.policy.decode(samples).isSuccess)

        harness.configuredIds = emptySet()
        val result = harness.policy.decode(samples)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("NO_CLOUD_KEY"))
        assertEquals(1, harness.cloudCalls.size)
    }

    @Test
    fun `explicit google source is passed with its resolved model to the cloud call`() = runTest {
        val harness = Harness(
            selection = SttSelection(
                offline = SttOfflineSelection.Auto,
                source = SttProviderCatalog.ID_GOOGLE,
                modelForProvider = { "bogus-model" },
                localFallback = true,
                liveTranscription = true,
            ),
            configuredIds = setOf(SttProviderCatalog.ID_GOOGLE),
        )
        harness.policy.decode(samples)
        assertEquals(
            listOf(SttProviderCatalog.ID_GOOGLE to SttProviderCatalog.MODEL_CHAT),
            harness.cloudCalls,
        )
    }

    @Test
    fun `cloud failure falls back to the ready local model when the route exposes it`() = runTest {
        val harness = Harness(
            language = VoiceLanguage.EN,
            selection = cloudSelection(localFallback = true),
            readyIds = setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id),
            cloudResult = Result.failure(IOException("cloud timeout")),
        )
        val result = harness.policy.decode(samples)
        assertEquals(Result.success("local text"), result)
        assertEquals(listOf(AsrModelSpec.GIGAAM_V4_RU_EN), harness.localCalls)
    }

    @Test
    fun `cloud failure is preserved when the local fallback returns blank`() = runTest {
        val cloudError = IOException("cloud timeout")
        val harness = Harness(
            language = VoiceLanguage.EN,
            selection = cloudSelection(localFallback = true),
            readyIds = setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id),
            cloudResult = Result.failure(cloudError),
            localResult = Result.success("   "),
        )
        val result = harness.policy.decode(samples)
        assertTrue(result.isFailure)
        assertSame(cloudError, result.exceptionOrNull())
    }

    @Test
    fun `cloud failure is preserved when the local fallback itself fails`() = runTest {
        val cloudError = IOException("cloud timeout")
        val harness = Harness(
            language = VoiceLanguage.EN,
            selection = cloudSelection(localFallback = true),
            readyIds = setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id),
            cloudResult = Result.failure(cloudError),
            localResult = Result.failure(IllegalStateException("native missing")),
        )
        val result = harness.policy.decode(samples)
        assertSame(cloudError, result.exceptionOrNull())
    }

    @Test
    fun `cloud failure with local fallback off never calls the local decoder`() = runTest {
        val cloudError = IOException("cloud timeout")
        val harness = Harness(
            language = VoiceLanguage.EN,
            selection = cloudSelection(localFallback = false),
            readyIds = setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id),
            cloudResult = Result.failure(cloudError),
        )
        val result = harness.policy.decode(samples)
        assertSame(cloudError, result.exceptionOrNull())
        assertTrue(harness.localCalls.isEmpty())
    }

    @Test
    fun `offline ready spec decodes locally and passes results through`() = runTest {
        val harness = Harness(
            language = VoiceLanguage.RU,
            selection = SttSelection(
                offline = SttOfflineSelection.Spec("parakeet-tdt-v3"),
                source = "auto",
                modelForProvider = { "" },
                localFallback = true,
                liveTranscription = true,
            ),
            readyIds = setOf(AsrModelSpec.PARAKEET_TDT_V3.id),
        )
        assertEquals(Result.success("local text"), harness.policy.decode(samples))
        assertEquals(listOf(AsrModelSpec.PARAKEET_TDT_V3), harness.localCalls)
        assertTrue(harness.cloudCalls.isEmpty())

        harness.localResult = Result.failure(IOException("local boom"))
        val failed = harness.policy.decode(samples)
        assertEquals("local boom", failed.exceptionOrNull()?.message)
    }

    @Test
    fun `offline unready spec fails without calling cloud or local decode`() = runTest {
        val harness = Harness(
            language = VoiceLanguage.RU,
            selection = SttSelection(
                offline = SttOfflineSelection.Spec("parakeet-tdt-v3"),
                source = "auto",
                modelForProvider = { "" },
                localFallback = true,
                liveTranscription = true,
            ),
            readyIds = emptySet(),
            configuredIds = setOf(SttProviderCatalog.ID_OPENROUTER),
        )
        val result = harness.policy.decode(samples)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("not ready"))
        assertTrue(harness.cloudCalls.isEmpty())
        assertTrue(harness.localCalls.isEmpty())
    }

    @Test
    fun `unavailable route fails without calling cloud or local decode`() = runTest {
        val harness = Harness(configuredIds = emptySet())
        val result = harness.policy.decode(samples)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains(NO_CLOUD_KEY))
        assertTrue(harness.cloudCalls.isEmpty())
        assertTrue(harness.localCalls.isEmpty())
    }

    // --- LocalFallbackDecoder ---------------------------------------------------

    private fun managerReady(spec: AsrModelSpec, ready: () -> Boolean): GigaAmModelManager =
        mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.spec } returns spec
            every { it.isReady() } answers { ready() }
        }

    @Test
    fun `local fallback refuses unready models and tripped load guard without touching native code`() {
        var factoryCalls = 0
        val guard = mockk<AsrLoadGuard>(relaxed = true)
        every { guard.isTripped() } returns false
        val notReady = LocalFallbackDecoder(
            managerFor = { managerReady(it) { false } },
            loadGuard = guard,
            recognizerFactory = { factoryCalls++; FakeHandle() },
        )
        assertTrue(notReady.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples).isFailure)
        assertEquals(0, factoryCalls)

        every { guard.isTripped() } returns true
        val tripped = LocalFallbackDecoder(
            managerFor = { managerReady(it) { true } },
            loadGuard = guard,
            recognizerFactory = { factoryCalls++; FakeHandle() },
        )
        assertTrue(tripped.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples).isFailure)
        assertEquals(0, factoryCalls)
    }

    @Test
    fun `local fallback caches one recognizer per spec and closes the replaced handle once`() {
        val handles = mutableListOf<FakeHandle>()
        val decoder = LocalFallbackDecoder(
            managerFor = { managerReady(it) { true } },
            loadGuard = null,
            recognizerFactory = { FakeHandle().also { handles += it } },
        )
        assertEquals(Result.success("decoded"), decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples))
        assertEquals(Result.success("decoded"), decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples))
        assertEquals(1, handles.size)
        assertEquals(2, handles[0].decodeCount)

        assertEquals(Result.success("decoded"), decoder.decode(AsrModelSpec.PARAKEET_TDT_V3, samples))
        assertEquals(2, handles.size)
        assertEquals(1, handles[0].closeCount)
        assertEquals(0, handles[1].closeCount)
    }

    @Test
    fun `factory failure while replacing never leaves the closed handle cached or double-closed`() {
        val first = FakeHandle(text = "v4 text")
        var factoryCalls = 0
        var failFactory = false
        val decoder = LocalFallbackDecoder(
            managerFor = { managerReady(it) { true } },
            loadGuard = null,
            recognizerFactory = {
                factoryCalls++
                if (failFactory) error("native load blew up")
                if (factoryCalls == 1) first else FakeHandle(text = "replacement")
            },
        )
        assertEquals(Result.success("v4 text"), decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples))

        failFactory = true
        val failed = decoder.decode(AsrModelSpec.PARAKEET_TDT_V3, samples)
        assertTrue(failed.isFailure)
        assertEquals(1, first.closeCount)

        // The closed v4 handle must not be served again: the next decode builds a fresh one.
        failFactory = false
        val recovered = decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples)
        assertEquals(Result.success("replacement"), recovered)
        assertEquals(1, first.closeCount)
        assertEquals(1, first.decodeCount)
    }

    @Test
    fun `factory failure on first load is retried on the next decode`() {
        var attempts = 0
        val decoder = LocalFallbackDecoder(
            managerFor = { managerReady(it) { true } },
            loadGuard = null,
            recognizerFactory = {
                attempts++
                if (attempts == 1) error("first load fails")
                FakeHandle(text = "second try")
            },
        )
        assertTrue(decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples).isFailure)
        assertEquals(Result.success("second try"), decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples))
        assertEquals(2, attempts)
    }

    @Test
    fun `release closes the cached handle exactly once and the next decode rebuilds`() {
        val handles = mutableListOf<FakeHandle>()
        val decoder = LocalFallbackDecoder(
            managerFor = { managerReady(it) { true } },
            loadGuard = null,
            recognizerFactory = { FakeHandle().also { handles += it } },
        )
        decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples)
        decoder.release()
        decoder.release()
        assertEquals(1, handles[0].closeCount)

        assertTrue(decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples).isSuccess)
        assertEquals(2, handles.size)
        assertEquals(1, handles[0].closeCount)
    }

    @Test
    fun `handle decode failure is returned as failure and the handle stays cached`() {
        val handle = FakeHandle(failure = IOException("decode blew up"))
        var factoryCalls = 0
        val decoder = LocalFallbackDecoder(
            managerFor = { managerReady(it) { true } },
            loadGuard = null,
            recognizerFactory = { factoryCalls++; handle },
        )
        val failed = decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples)
        assertTrue(failed.isFailure)
        handle.failure = null
        handle.text = "recovered"
        assertEquals(Result.success("recovered"), decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples))
        assertEquals(1, factoryCalls)
        assertEquals(0, handle.closeCount)
    }

    @Test
    fun `load guard brackets recognizer creation and a factory failure leaves begin without success`() {
        val begins = mutableListOf<Pair<String, String?>>()
        val successes = mutableListOf<String>()
        val guard = mockk<AsrLoadGuard>(relaxed = true)
        every { guard.isTripped() } returns false
        every { guard.noteLoadBegin(any(), any()) } answers {
            begins += firstArg<String>() to secondArg<String?>()
            Unit
        }
        every { guard.noteLoadSuccess(any()) } answers {
            successes += firstArg<String>()
            Unit
        }
        var failFactory = false
        val decoder = LocalFallbackDecoder(
            managerFor = { managerReady(it) { true } },
            loadGuard = guard,
            recognizerFactory = {
                if (failFactory) error("native load blew up") else FakeHandle()
            },
        )

        assertTrue(decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples).isSuccess)
        assertEquals(listOf(AsrLoadGuard.ARTIFACT_RECOGNIZER to AsrModelSpec.GIGAAM_V4_RU_EN.id), begins)
        assertEquals(listOf(AsrLoadGuard.ARTIFACT_RECOGNIZER), successes)

        // A cached handle is reused without a new bracket.
        assertTrue(decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples).isSuccess)
        assertEquals(1, begins.size)
        assertEquals(1, successes.size)

        // A factory failure still records the begin (crash-loop signal) but no success.
        failFactory = true
        assertTrue(decoder.decode(AsrModelSpec.PARAKEET_TDT_V3, samples).isFailure)
        assertEquals(2, begins.size)
        assertEquals(AsrModelSpec.PARAKEET_TDT_V3.id, begins[1].second)
        assertEquals(1, successes.size)
    }

    @Test
    fun `local fallback loads on the first decode and only the latest idle release closes it`() {
        val handles = mutableListOf<FakeHandle>()
        val delays = mutableListOf<Long>()
        val releases = mutableListOf<() -> Unit>()
        val decoder = LocalFallbackDecoder(
            managerFor = { managerReady(it) { true } },
            loadGuard = null,
            idleReleaseMs = 5_000L,
            scheduleLater = { delayMs, task ->
                delays += delayMs
                releases += task
            },
            recognizerFactory = { FakeHandle().also { handles += it } },
        )
        assertTrue("nothing is loaded before the fallback is needed", handles.isEmpty())

        decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples)
        decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples)
        assertEquals(listOf(5_000L, 5_000L), delays)

        releases[0]()
        assertEquals("a newer decode voids the older release", 0, handles.single().closeCount)
        releases[1]()
        assertEquals(1, handles.single().closeCount)

        assertTrue(decoder.decode(AsrModelSpec.GIGAAM_V4_RU_EN, samples).isSuccess)
        assertEquals(2, handles.size)
    }

    private companion object {
        const val NO_CLOUD_KEY = "NO_CLOUD_KEY"
    }
}
