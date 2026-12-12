package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class GeminiTtsBackendTest {

    private val openRouter = mockk<OnlineTtsBackend>()
    private val google = mockk<OnlineTtsBackend>()
    private val backend = GeminiTtsBackend(openRouter, google)

    @Test
    fun `uses the OpenRouter transport whenever it is configured`() = runTest {
        coEvery { openRouter.configured() } returns true
        coEvery { openRouter.voiceIdentity(TtsGender.MALE) } returns "or-identity"
        coEvery { openRouter.synthesize("hallo", TtsGender.MALE) } returns TtsPcm(FloatArray(8), 24_000)

        assertEquals("or-identity", backend.voiceIdentity(TtsGender.MALE))
        val pcm = backend.synthesize("hallo", TtsGender.MALE)
        assertEquals(8, pcm.samples.size)

        coVerify(exactly = 1) { openRouter.synthesize("hallo", TtsGender.MALE) }
        coVerify(exactly = 0) { google.configured() }
        coVerify(exactly = 0) { google.synthesize(any(), any()) }
        coVerify(exactly = 0) { google.voiceIdentity(any()) }
    }

    @Test
    fun `falls back to the Google transport when OpenRouter is not configured`() = runTest {
        coEvery { openRouter.configured() } returns false
        coEvery { google.voiceIdentity(TtsGender.FEMALE) } returns "google-identity"
        coEvery { google.synthesize("hallo", TtsGender.FEMALE) } returns TtsPcm(FloatArray(4), 24_000)

        assertEquals("google-identity", backend.voiceIdentity(TtsGender.FEMALE))
        backend.synthesize("hallo", TtsGender.FEMALE)

        coVerify(exactly = 1) { google.synthesize("hallo", TtsGender.FEMALE) }
        coVerify(exactly = 0) { openRouter.synthesize(any(), any()) }
        coVerify(exactly = 0) { openRouter.voiceIdentity(any()) }
    }

    @Test
    fun `configured is true when only OpenRouter is configured`() = runTest {
        coEvery { openRouter.configured() } returns true

        assertTrue(backend.configured())

        coVerify(exactly = 0) { google.configured() }
    }

    @Test
    fun `configured is true when only Google is configured`() = runTest {
        coEvery { openRouter.configured() } returns false
        coEvery { google.configured() } returns true

        assertTrue(backend.configured())
    }

    @Test
    fun `configured is false when neither transport is configured`() = runTest {
        coEvery { openRouter.configured() } returns false
        coEvery { google.configured() } returns false

        assertFalse(backend.configured())
    }

    @Test
    fun `id stays the gemini source constant`() {
        assertEquals(OnlineVoiceCatalog.GEMINI, backend.id)
    }

    @Test
    fun `prewarm and streamSampleRate route through the configured transport`() = runTest {
        coEvery { openRouter.configured() } returns true
        coEvery { openRouter.prewarm() } just Runs
        coEvery { openRouter.streamSampleRate() } returns 24_000

        backend.prewarm()
        assertEquals(24_000, backend.streamSampleRate())

        coVerify(exactly = 1) { openRouter.prewarm() }
        coVerify(exactly = 1) { openRouter.streamSampleRate() }
        coVerify(exactly = 0) { google.prewarm() }
        coVerify(exactly = 0) { google.streamSampleRate() }
        coVerify(exactly = 0) { google.configured() }
    }

    @Test
    fun `synthesizeStream falls back to the Google transport with the same arguments`() = runTest {
        coEvery { openRouter.configured() } returns false
        val chunkSlot = slot<(FloatArray) -> Unit>()
        coEvery { google.synthesizeStream("hallo", TtsGender.FEMALE, capture(chunkSlot)) } just Runs

        val received = mutableListOf<Float>()
        backend.synthesizeStream("hallo", TtsGender.FEMALE) { received += it.toList() }
        chunkSlot.captured(floatArrayOf(0.5f))

        assertEquals(listOf(0.5f), received)
        coVerify(exactly = 0) { openRouter.synthesizeStream(any(), any(), any()) }
    }

    @Test
    fun `synthesize with neither transport configured propagates the Google failure`() = runTest {
        coEvery { openRouter.configured() } returns false
        val failure = IOException("Gemini TTS: Google AI Studio key not configured")
        coEvery { google.synthesize("hallo", TtsGender.MALE) } throws failure

        try {
            backend.synthesize("hallo", TtsGender.MALE)
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertEquals(failure.message, e.message)
        }
    }

    // The phrase cache keys on voiceIdentity: the OpenRouter route and the Google direct route
    // produce different audio for the same voice, so a cached phrase must never replay across transports.
    @Test
    fun `transports report distinct voice identities for the same voice and language`() = runTest {
        val connections = mockk<LlmConnectionResolver>()
        val voiceFor: (TtsGender) -> String = { if (it == TtsGender.MALE) "Charon" else "Kore" }
        val openRouterBackend = OpenRouterTtsBackend(
            id = OnlineVoiceCatalog.GEMINI,
            model = OpenRouterTtsBackend.GEMINI_MODEL,
            voiceFor = voiceFor,
            http = OkHttpClient(),
            connections = connections,
        )
        val googleBackend = GoogleAiStudioTtsBackend(
            voiceFor = voiceFor,
            languageFor = { VoiceLanguage.NL },
            http = OkHttpClient(),
            connections = connections,
        )

        val openRouterIdentity = openRouterBackend.voiceIdentity(TtsGender.MALE)
        val googleIdentity = googleBackend.voiceIdentity(TtsGender.MALE)

        assertNotEquals(openRouterIdentity, googleIdentity)
        assertTrue(openRouterIdentity.contains("pcm"))
        assertTrue(googleIdentity.startsWith("google|"))
        assertTrue(googleIdentity.contains("nl-NL"))
    }
}
