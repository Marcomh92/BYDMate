package com.bydmate.app.voice.online

import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SttProviderRuntime] is the single provider-id lookup for configured/ready/transcribe.
 * Unknown providers fail closed on every operation.
 */
class SttProviderRuntimeTest {

    private data class TranscribeCall(
        val samples: FloatArray,
        val sampleRate: Int,
        val language: VoiceLanguage,
        val model: String?,
    )

    private class FakeSttClient(
        override val providerId: String,
        var configuredResult: Boolean = true,
        var transcribeResult: Result<String> = Result.success("heard"),
    ) : OnlineSttClient {
        var configuredCalls = 0
        val transcribeCalls = mutableListOf<TranscribeCall>()

        @Volatile
        override var lastKnownConfigured: Boolean = false
            private set

        fun markKnown(value: Boolean) {
            lastKnownConfigured = value
        }

        override suspend fun configured(): Boolean {
            configuredCalls++
            lastKnownConfigured = configuredResult
            return configuredResult
        }

        override suspend fun transcribe(
            samples: FloatArray,
            sampleRate: Int,
            language: VoiceLanguage,
            model: String?,
        ): Result<String> {
            transcribeCalls += TranscribeCall(samples, sampleRate, language, model)
            return transcribeResult
        }
    }

    private val samples = floatArrayOf(0.1f, -0.2f)

    @Test
    fun `configured delegates to the registered client and caches its answer for ready`() = runTest {
        val openRouter = FakeSttClient(SttProviderCatalog.ID_OPENROUTER, configuredResult = true)
        val google = FakeSttClient(SttProviderCatalog.ID_GOOGLE, configuredResult = false)
        val runtime = SttProviderRuntime(listOf(openRouter, google))

        assertFalse("ready reads only the cache before any probe", runtime.ready(SttProviderCatalog.ID_OPENROUTER))
        assertTrue(runtime.configured(SttProviderCatalog.ID_OPENROUTER))
        assertTrue(runtime.ready(SttProviderCatalog.ID_OPENROUTER))
        assertFalse(runtime.configured(SttProviderCatalog.ID_GOOGLE))
        assertFalse(runtime.ready(SttProviderCatalog.ID_GOOGLE))
        assertEquals(1, openRouter.configuredCalls)
        assertEquals(1, google.configuredCalls)
    }

    @Test
    fun `ready reflects lastKnownConfigured without probing`() {
        val client = FakeSttClient(SttProviderCatalog.ID_OPENROUTER)
        val runtime = SttProviderRuntime(listOf(client))
        client.markKnown(true)
        assertTrue(runtime.ready(SttProviderCatalog.ID_OPENROUTER))
        assertEquals(0, client.configuredCalls)
        client.markKnown(false)
        assertFalse(runtime.ready(SttProviderCatalog.ID_OPENROUTER))
        assertEquals(0, client.configuredCalls)
    }

    @Test
    fun `transcribe delegates samples language and model to the registered client`() = runTest {
        val client = FakeSttClient(SttProviderCatalog.ID_GOOGLE, transcribeResult = Result.success("hallo"))
        val runtime = SttProviderRuntime(listOf(client))

        val result = runtime.transcribe(
            SttProviderCatalog.ID_GOOGLE,
            SttProviderCatalog.MODEL_CHAT,
            samples,
            16_000,
            VoiceLanguage.NL,
        )

        assertEquals(Result.success("hallo"), result)
        assertEquals(1, client.transcribeCalls.size)
        val seen = client.transcribeCalls.single()
        assertTrue(seen.samples.contentEquals(samples))
        assertEquals(16_000, seen.sampleRate)
        assertEquals(SttProviderCatalog.MODEL_CHAT, seen.model)
        assertEquals(VoiceLanguage.NL, seen.language)
    }

    @Test
    fun `transcribe returns a known client's failure verbatim`() = runTest {
        val failure = IllegalStateException("boom")
        val client = FakeSttClient(
            SttProviderCatalog.ID_OPENROUTER,
            transcribeResult = Result.failure(failure),
        )
        val runtime = SttProviderRuntime(listOf(client))

        val result = runtime.transcribe(
            SttProviderCatalog.ID_OPENROUTER,
            SttProviderCatalog.MODEL_AUTO,
            samples,
            16_000,
            VoiceLanguage.DE,
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() === failure)
    }

    @Test
    fun `transcribe forwards the model string verbatim to the client`() = runTest {
        val client = FakeSttClient(SttProviderCatalog.ID_OPENROUTER)
        val runtime = SttProviderRuntime(listOf(client))

        runtime.transcribe(SttProviderCatalog.ID_OPENROUTER, "", samples, 16_000, VoiceLanguage.DE)

        // The runtime forwards the model string it is given; blank-or-auto defaulting is the
        // client's job, pinned by OpenRouterSttClientTest.
        assertEquals("", client.transcribeCalls.single().model)
    }

    @Test
    fun `unknown provider fails closed on configured ready and transcribe`() = runTest {
        val runtime = SttProviderRuntime(listOf(FakeSttClient(SttProviderCatalog.ID_OPENROUTER)))

        assertFalse(runtime.configured("bogus-provider"))
        assertFalse(runtime.ready("bogus-provider"))
        val result = runtime.transcribe("bogus-provider", "any", samples, 16_000, VoiceLanguage.EN)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("bogus-provider"))
    }

    @Test
    fun `empty runtime fails closed for every catalog provider`() = runTest {
        val runtime = SttProviderRuntime(emptyList())
        SttProviderCatalog.ALL.forEach { provider ->
            assertFalse(runtime.configured(provider.id))
            assertFalse(runtime.ready(provider.id))
            assertTrue(runtime.transcribe(provider.id, "m", samples, 16_000, VoiceLanguage.EN).isFailure)
        }
    }
}
