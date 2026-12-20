package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Pins the `gemini` facade: Google-direct wins per call, both transports honor the model pref. */
class GeminiTtsBackendTest {

    private val openRouter = mockk<OnlineTtsBackend>()
    private val google = mockk<OnlineTtsBackend>()
    private val backend = GeminiTtsBackend(openRouter, google)

    private lateinit var server: MockWebServer
    private val connections = mockk<LlmConnectionResolver>()

    @Before fun setUp() {
        server = MockWebServer(); server.start()
    }

    @After fun tearDown() { server.shutdown() }

    @Test
    fun `uses Google-direct whenever the Google key exists, even with OpenRouter configured`() = runTest {
        coEvery { google.configured() } returns true
        coEvery { openRouter.configured() } returns true
        coEvery { google.voiceIdentity(TtsGender.MALE) } returns "google-identity"
        coEvery { google.synthesize("hallo", TtsGender.MALE) } returns TtsPcm(FloatArray(8), 24_000)

        assertEquals("google-identity", backend.voiceIdentity(TtsGender.MALE))
        val pcm = backend.synthesize("hallo", TtsGender.MALE)
        assertEquals(8, pcm.samples.size)

        coVerify(exactly = 1) { google.synthesize("hallo", TtsGender.MALE) }
        coVerify(exactly = 1) { google.voiceIdentity(TtsGender.MALE) }
        // The losing transport is never consulted, not even for readiness.
        coVerify(exactly = 0) { openRouter.configured() }
        coVerify(exactly = 0) { openRouter.synthesize(any(), any()) }
        coVerify(exactly = 0) { openRouter.voiceIdentity(any()) }
    }

    @Test
    fun `falls back to the OpenRouter transport when Google is not configured`() = runTest {
        coEvery { google.configured() } returns false
        coEvery { openRouter.configured() } returns true
        coEvery { openRouter.voiceIdentity(TtsGender.FEMALE) } returns "or-identity"
        coEvery { openRouter.synthesize("hallo", TtsGender.FEMALE) } returns TtsPcm(FloatArray(4), 24_000)

        assertEquals("or-identity", backend.voiceIdentity(TtsGender.FEMALE))
        backend.synthesize("hallo", TtsGender.FEMALE)

        coVerify(exactly = 1) { openRouter.synthesize("hallo", TtsGender.FEMALE) }
        coVerify(exactly = 0) { google.synthesize(any(), any()) }
        coVerify(exactly = 0) { google.voiceIdentity(any()) }
    }

    @Test
    fun `configured is true when only OpenRouter is configured`() = runTest {
        coEvery { google.configured() } returns false
        coEvery { openRouter.configured() } returns true

        assertTrue(backend.configured())
    }

    @Test
    fun `configured is true when only Google is configured`() = runTest {
        coEvery { google.configured() } returns true

        assertTrue(backend.configured())

        coVerify(exactly = 0) { openRouter.configured() }
    }

    @Test
    fun `configured is false when neither transport is configured`() = runTest {
        coEvery { google.configured() } returns false
        coEvery { openRouter.configured() } returns false

        assertFalse(backend.configured())
    }

    @Test
    fun `id stays the gemini source constant`() {
        assertEquals(OnlineVoiceCatalog.GEMINI, backend.id)
    }

    @Test
    fun `prewarm and streamCapabilities route through the selected transport`() = runTest {
        coEvery { google.configured() } returns true
        coEvery { google.prewarm() } just Runs
        coEvery { google.streamCapabilities() } returns StreamCapabilities(24_000, wordAlignment = false)

        backend.prewarm()
        assertEquals(StreamCapabilities(24_000, wordAlignment = false), backend.streamCapabilities())

        coVerify(exactly = 1) { google.prewarm() }
        coVerify(exactly = 1) { google.streamCapabilities() }
        coVerify(exactly = 0) { openRouter.prewarm() }
        coVerify(exactly = 0) { openRouter.streamCapabilities() }
        coVerify(exactly = 0) { openRouter.configured() }
    }

    @Test
    fun `legacy streamSampleRate follows the selected transport`() = runTest {
        coEvery { google.configured() } returns false
        coEvery { openRouter.configured() } returns true
        // The legacy rate derives from capabilities now, so the transport mock serves
        // streamCapabilities instead of the old per-transport rate.
        coEvery { openRouter.streamCapabilities() } returns null

        assertNull(backend.streamSampleRate())

        coEvery { openRouter.streamCapabilities() } returns StreamCapabilities(24_000, wordAlignment = false)
        assertEquals(24_000, backend.streamSampleRate())

        coVerify(exactly = 2) { openRouter.streamCapabilities() }
        coVerify(exactly = 0) { google.streamCapabilities() }
    }

    @Test
    fun `synthesizeStream routes the same request through the selected transport`() = runTest {
        coEvery { google.configured() } returns true
        val sinkSlot = slot<SpeechChunkSink>()
        coEvery { google.synthesizeStream(any(), capture(sinkSlot)) } coAnswers {
            sinkSlot.captured.onChunk(SpeechChunk(2, 0, floatArrayOf(0.5f), 24_000))
        }

        val received = mutableListOf<SpeechChunk>()
        val request = SpeechRequest("hallo", 2, TtsGender.FEMALE, null, model = "", voice = "")
        backend.synthesizeStream(request, SpeechChunkSink { received += it })

        assertEquals(1, received.size)
        assertEquals(listOf(0.5f), received[0].samples.toList())
        coVerify(exactly = 0) { openRouter.synthesizeStream(any(), any<SpeechChunkSink>()) }
    }

    @Test
    fun `synthesize with neither transport configured propagates the OpenRouter failure`() = runTest {
        coEvery { google.configured() } returns false
        coEvery { openRouter.configured() } returns false
        val failure = IOException("OpenRouter TTS: connection not configured")
        coEvery { openRouter.synthesize("hallo", TtsGender.MALE) } throws failure

        try {
            backend.synthesize("hallo", TtsGender.MALE)
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertEquals(failure.message, e.message)
        }
    }

    @Test
    fun `synthesizeStream with neither transport configured propagates the OpenRouter failure`() = runTest {
        coEvery { google.configured() } returns false
        coEvery { openRouter.configured() } returns false
        val failure = IOException("OpenRouter TTS: connection not configured")
        coEvery { openRouter.synthesizeStream(any(), any<SpeechChunkSink>()) } throws failure

        try {
            backend.synthesizeStream(
                SpeechRequest("hallo", 1, TtsGender.MALE, locale = null, model = "", voice = ""),
                SpeechChunkSink { },
            )
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertEquals(failure.message, e.message)
        }
    }

    @Test
    fun `legacy synthesizeStream delegates to the selected transport with the same arguments`() = runTest {
        coEvery { google.configured() } returns true
        val slot = slot<(FloatArray) -> Unit>()
        coEvery { google.synthesizeStream(eq("hallo"), eq(TtsGender.FEMALE), capture(slot)) } coAnswers {
            slot.captured.invoke(floatArrayOf(0.5f))
        }

        val received = mutableListOf<FloatArray>()
        backend.synthesizeStream("hallo", TtsGender.FEMALE) { received += it }

        assertEquals(1, received.size)
        assertEquals(listOf(0.5f), received[0].toList())
        coVerify(exactly = 0) { openRouter.synthesizeStream(any(), any(), any<(FloatArray) -> Unit>()) }
    }

    // The phrase cache keys on voiceIdentity: the OpenRouter route and the Google direct route
    // produce different audio for the same voice, so a cached phrase must never replay across transports.
    @Test
    fun `transports report distinct voice identities for the same voice and language`() = runTest {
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
        // With no stored preference both transports default to Flash-Lite now.
        assertTrue(
            "google default identity was $googleIdentity",
            googleIdentity.contains(OnlineProviderCatalog.GEMINI_FAST_MODEL),
        )
        assertTrue(
            "openrouter default identity was $openRouterIdentity",
            openRouterIdentity.contains("google/" + OnlineProviderCatalog.GEMINI_FAST_MODEL),
        )
    }

    private fun rawPcm16(numSamples: Int = 200): ByteArray {
        val buf = ByteBuffer.allocate(numSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(numSamples) { i -> buf.putShort((i * 100 % Short.MAX_VALUE).toShort()) }
        return buf.array()
    }

    @Test
    fun `the model preference flavors the Google-direct request url`() = runTest {
        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns
            LlmConnection(LlmConnectionResolver.ID_GOOGLE, "Google", server.url("/v1beta/openai").toString().trimEnd('/'), "g-key", "")
        val fast = GoogleAiStudioTtsBackend(
            voiceFor = { "Charon" },
            languageFor = { VoiceLanguage.NL },
            http = OkHttpClient(),
            connections = connections,
            modelFor = { OnlineProviderCatalog.GEMINI_FAST_MODEL },
        )
        val body = JSONObject()
            .put("candidates", org.json.JSONArray().put(JSONObject().put("content", JSONObject().put("parts", org.json.JSONArray().put(JSONObject().put("inlineData", JSONObject().put("data", Base64.getEncoder().encodeToString(rawPcm16()))))))))
            .toString()
        server.enqueue(MockResponse().setBody(body))
        fast.synthesize("hallo", TtsGender.MALE)
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(req.path!!.contains("gemini-3.8-flash-lite-tts:generateContent"))
        assertEquals("google|gemini-3.8-flash-lite-tts|Charon|nl-NL|pcm24000", fast.voiceIdentity(TtsGender.MALE))
    }

    @Test
    fun `the model preference flavors the OpenRouter request under its google prefix`() = runTest {
        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns
            LlmConnection(LlmConnectionResolver.ID_OPENROUTER, "OpenRouter", server.url("/api/v1").toString().trimEnd('/'), "sk-test", "")
        val fast = OpenRouterTtsBackend(
            id = OnlineVoiceCatalog.GEMINI,
            model = OpenRouterTtsBackend.GEMINI_MODEL,
            voiceFor = { "Charon" },
            http = OkHttpClient(),
            connections = connections,
            modelFor = { OpenRouterTtsBackend.openRouterModelId(OnlineProviderCatalog.GEMINI_FAST_MODEL) },
            languageFor = { VoiceLanguage.NL },
        )
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "audio/pcm;rate=24000")
                .setBody(Buffer().write(rawPcm16())),
        )
        fast.synthesize("hallo", TtsGender.MALE)
        val sent = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("google/gemini-3.8-flash-lite-tts", sent.getString("model"))
        assertEquals(
            "openrouter|google/gemini-3.8-flash-lite-tts|Charon|pcm|nl",
            fast.voiceIdentity(TtsGender.MALE),
        )
    }
}
