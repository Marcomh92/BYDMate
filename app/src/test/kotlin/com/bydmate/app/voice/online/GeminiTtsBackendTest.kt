package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Pins the `gemini` facade: Google-direct wins at bind, and the bound transport is used as-is. */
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

    private fun fakeBound(
        identity: String,
        samples: Int = 8,
        capabilities: StreamCapabilities? = null,
    ): BoundSpeech {
        val bound = mockk<BoundSpeech>()
        every { bound.backendId } returns OnlineVoiceCatalog.GEMINI
        every { bound.identity } returns identity
        every { bound.capabilities } returns capabilities
        coEvery { bound.synthesize(any()) } returns TtsPcm(FloatArray(samples) { 0.1f }, 24_000)
        coEvery { bound.synthesizeStream(any(), any()) } coAnswers {
            val request = firstArg<SpeechRequest>()
            secondArg<SpeechChunkSink>().onChunk(
                SpeechChunk(request.messageId, 0, floatArrayOf(0.5f), 24_000),
            )
        }
        return bound
    }

    @Test
    fun `bind uses Google-direct whenever the Google key exists, even with OpenRouter configured`() = runTest {
        coEvery { google.configured() } returns true
        val googleBound = fakeBound("google-identity")
        coEvery { google.bind(TtsGender.MALE) } returns googleBound

        val bound = backend.bind(TtsGender.MALE)

        assertSame(googleBound, bound)
        assertEquals("google-identity", bound.identity)
        coVerify(exactly = 1) { google.bind(TtsGender.MALE) }
        coVerify(exactly = 0) { openRouter.bind(any()) }
        coVerify(exactly = 0) { openRouter.configured() }
    }

    @Test
    fun `bind falls back to the OpenRouter transport when Google is not configured`() = runTest {
        coEvery { google.configured() } returns false
        val openRouterBound = fakeBound("or-identity")
        coEvery { openRouter.bind(TtsGender.FEMALE) } returns openRouterBound

        val bound = backend.bind(TtsGender.FEMALE)

        assertSame(openRouterBound, bound)
        assertEquals("or-identity", bound.identity)
        coVerify(exactly = 1) { openRouter.bind(TtsGender.FEMALE) }
        coVerify(exactly = 0) { google.bind(any()) }
    }

    @Test
    fun `the transport decision is taken once at bind, not again per synthesis`() = runTest {
        coEvery { google.configured() } returns true
        val googleBound = fakeBound("google-identity", samples = 4)
        coEvery { google.bind(TtsGender.MALE) } returns googleBound

        val bound = backend.bind(TtsGender.MALE)
        // The Google key disappears after bind: the bound speech still synthesizes through
        // the Google transport captured at bind, and OpenRouter is never consulted.
        coEvery { google.configured() } returns false

        val pcm = bound.synthesize("hallo")
        assertEquals(4, pcm.samples.size)
        coVerify(exactly = 1) { bound.synthesize("hallo") }
        coVerify(exactly = 0) { openRouter.bind(any()) }
    }

    @Test
    fun `bound streaming goes through the transport bound at bind`() = runTest {
        coEvery { google.configured() } returns true
        val googleBound = fakeBound("google-identity", capabilities = StreamCapabilities(24_000))
        coEvery { google.bind(TtsGender.FEMALE) } returns googleBound

        val bound = backend.bind(TtsGender.FEMALE)
        val received = mutableListOf<SpeechChunk>()
        bound.synthesizeStream(SpeechRequest("hallo", messageId = 2), SpeechChunkSink { received += it })

        assertEquals(1, received.size)
        assertEquals(2, received[0].messageId)
        assertEquals(listOf(0.5f), received[0].samples.toList())
        coVerify(exactly = 1) { googleBound.synthesizeStream(any(), any()) }
        coVerify(exactly = 0) { openRouter.bind(any()) }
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
    fun `prewarm routes through the selected transport`() = runTest {
        coEvery { google.configured() } returns true
        coEvery { google.prewarm() } just Runs

        backend.prewarm()

        coVerify(exactly = 1) { google.prewarm() }
        coVerify(exactly = 0) { openRouter.prewarm() }
        coVerify(exactly = 0) { openRouter.configured() }
    }

    @Test
    fun `bind with neither transport configured propagates the OpenRouter failure`() = runTest {
        coEvery { google.configured() } returns false
        val failure = IOException("OpenRouter TTS: connection not configured")
        coEvery { openRouter.bind(TtsGender.MALE) } throws failure

        try {
            backend.bind(TtsGender.MALE)
            fail("expected bind to throw")
        } catch (e: IOException) {
            assertEquals(failure.message, e.message)
        }
    }

    // The phrase cache keys on the bound identity: the OpenRouter route and the Google direct
    // route produce different audio for the same voice, so identities must stay distinct.
    @Test
    fun `transports report distinct bound identities for the same voice and language`() = runTest {
        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns
            LlmConnection(LlmConnectionResolver.ID_GOOGLE, "Google", "https://unused.test", "g-key", "")
        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns
            LlmConnection(LlmConnectionResolver.ID_OPENROUTER, "OpenRouter", "https://unused.test", "sk-test", "")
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

        val openRouterIdentity = openRouterBackend.bind(TtsGender.MALE).identity
        val googleIdentity = googleBackend.bind(TtsGender.MALE).identity

        assertNotEquals(openRouterIdentity, googleIdentity)
        assertTrue(openRouterIdentity!!.contains("pcm"))
        assertTrue(googleIdentity!!.startsWith("google|"))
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
            .put(
                "candidates",
                JSONArray().put(
                    JSONObject().put(
                        "content",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put(
                                    "inlineData",
                                    JSONObject().put("data", Base64.getEncoder().encodeToString(rawPcm16()))
                                        .put("mimeType", "audio/L16;rate=24000"),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            .toString()
        server.enqueue(MockResponse().setBody(body))
        fast.bind(TtsGender.MALE).synthesize("hallo")
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(req.path!!.contains("gemini-3.8-flash-lite-tts:generateContent"))
        assertEquals(
            "google|gemini-3.8-flash-lite-tts|Charon|nl-NL|pcm24000",
            fast.bind(TtsGender.MALE).identity,
        )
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
        fast.bind(TtsGender.MALE).synthesize("hallo")
        val sent = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("google/gemini-3.8-flash-lite-tts", sent.getString("model"))
        assertEquals(
            "openrouter|google/gemini-3.8-flash-lite-tts|Charon|pcm|nl",
            fast.bind(TtsGender.MALE).identity,
        )
    }
}
