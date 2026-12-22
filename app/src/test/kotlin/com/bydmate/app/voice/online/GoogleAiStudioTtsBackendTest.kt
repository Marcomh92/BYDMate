package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GoogleAiStudioTtsBackendTest {

    private lateinit var server: MockWebServer
    private val connections = mockk<LlmConnectionResolver>()
    private lateinit var backend: GoogleAiStudioTtsBackend

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        backend = GoogleAiStudioTtsBackend(
            voiceFor = { if (it == TtsGender.MALE) "Charon" else "Kore" },
            languageFor = { VoiceLanguage.NL },
            http = OkHttpClient(),
            connections = connections,
        )
    }

    @After fun tearDown() { server.shutdown() }

    private fun stubConnection(
        baseUrl: String = server.url("/v1beta/openai").toString().trimEnd('/'),
        apiKey: String = "g-key",
    ) {
        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns
            LlmConnection(LlmConnectionResolver.ID_GOOGLE, "Google", baseUrl, apiKey, "")
    }

    /** Raw headerless PCM16LE mono — 200 frames = 400 bytes > MIN_AUDIO_BYTES. */
    private fun rawPcm16(numSamples: Int = 200): ByteArray {
        val buf = ByteBuffer.allocate(numSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(numSamples) { i -> buf.putShort((i * 100 % Short.MAX_VALUE).toShort()) }
        return buf.array()
    }

    private fun ttsResponse(audio: ByteArray): MockResponse =
        ttsResponseWithData(java.util.Base64.getEncoder().encodeToString(audio))

    private fun ttsResponseWithData(
        encoded: String,
        mimeType: String = "audio/L16;rate=24000",
    ): MockResponse {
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
                                    JSONObject().put("data", encoded).put("mimeType", mimeType),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            .toString()
        return MockResponse().setBody(body)
    }

    /** Minimal valid mono PCM16 WAV (16 kHz) — just enough for WavCodec.decodeWav. */
    private fun wavOf(numSamples: Int, rate: Int): ByteArray {
        val data = rawPcm16(numSamples)
        val out = java.io.ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(leInt(4 + (8 + 16) + (8 + data.size)))
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        out.write(leInt(16))
        out.write(leShort(1)) // PCM
        out.write(leShort(1)) // mono
        out.write(leInt(rate))
        out.write(leInt(rate * 2))
        out.write(leShort(2))
        out.write(leShort(16))
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(leInt(data.size))
        out.write(data)
        return out.toByteArray()
    }

    private fun leInt(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun leShort(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()

    @Test
    fun `generateContentUrl strips the openai suffix and appends the model path`() {
        // The unset-model default is now Flash-Lite (the catalog default).
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash-lite-tts:generateContent",
            GoogleAiStudioTtsBackend.generateContentUrl("https://generativelanguage.googleapis.com/v1beta/openai"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash-lite-tts:generateContent",
            GoogleAiStudioTtsBackend.generateContentUrl("https://generativelanguage.googleapis.com/v1beta/openai/"),
        )
        assertEquals(
            "https://example.test/base/models/gemini-3.8-flash-lite-tts:generateContent",
            GoogleAiStudioTtsBackend.generateContentUrl("https://example.test/base/"),
        )
        assertEquals("gemini-3.8-flash-lite-tts", GoogleAiStudioTtsBackend.MODEL)
        assertEquals(OnlineProviderCatalog.GEMINI_FAST_MODEL, GoogleAiStudioTtsBackend.MODEL)
        // An explicit model (a stored Flash choice) is honored verbatim.
        assertEquals(
            "https://example.test/base/models/gemini-3.8-flash-tts:generateContent",
            GoogleAiStudioTtsBackend.generateContentUrl(
                "https://example.test/base/",
                OnlineProviderCatalog.GEMINI_QUALITY_MODEL,
            ),
        )
    }

    @Test
    fun `languageCode maps every assistant language to its Gemini locale with nl-NL for Dutch`() {
        assertEquals("ru-RU", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.RU))
        assertEquals("en-US", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.EN))
        assertEquals("es-ES", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.ES))
        assertEquals("pl-PL", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.PL))
        assertEquals("ro-RO", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.RO))
        assertEquals("uk-UA", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.UK))
        assertEquals("kk-KZ", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.KK))
        assertEquals("uz-UZ", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.UZ))
        assertEquals("ar", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.AR))
        assertEquals("de-DE", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.DE))
        assertEquals("tr-TR", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.TR))
        assertEquals("nl-NL", GoogleAiStudioTtsBackend.languageCode(VoiceLanguage.NL))
    }

    @Test
    fun `synthesize posts languageCode and prebuilt voiceName to generateContent with the api key header`() = runTest {
        stubConnection(apiKey = "g-key")
        server.enqueue(ttsResponse(rawPcm16()))

        val pcm = backend.bind(TtsGender.MALE).synthesize("hallo")

        val req = server.takeRequest()
        assertEquals("/v1beta/models/gemini-3.8-flash-lite-tts:generateContent", req.path)
        assertEquals("g-key", req.getHeader("x-goog-api-key"))
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("hallo", sent.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
        val speechConfig = sent.getJSONObject("generationConfig").getJSONObject("speechConfig")
        assertEquals(listOf("AUDIO"), sent.getJSONObject("generationConfig").getJSONArray("responseModalities").let { modes ->
            List(modes.length()) { modes.getString(it) }
        })
        assertEquals("nl-NL", speechConfig.getString("languageCode"))
        assertEquals(
            "Charon",
            speechConfig.getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"),
        )
        assertEquals(24_000, pcm.sampleRate)
        assertEquals(200, pcm.samples.size)
    }

    @Test
    fun `synthesize uses the female voice for FEMALE gender`() = runTest {
        stubConnection()
        server.enqueue(ttsResponse(rawPcm16()))
        backend.bind(TtsGender.FEMALE).synthesize("hallo")
        val sent = JSONObject(server.takeRequest().body.readUtf8())
        val speechConfig = sent.getJSONObject("generationConfig").getJSONObject("speechConfig")
        assertEquals(
            "Kore",
            speechConfig.getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"),
        )
    }

    @Test
    fun `id stays the gemini source constant`() {
        assertEquals(OnlineVoiceCatalog.GEMINI, backend.id)
    }

    // The identity carries the real stream format token (A9): the phrase cache keys
    // off it, so a format change retires stale entries through PHRASE_FORMAT.
    @Test
    fun `bound identity carries transport, model, voice, and locale, with streaming capabilities`() = runTest {
        stubConnection()
        val bound = backend.bind(TtsGender.MALE)
        assertEquals(OnlineVoiceCatalog.GEMINI, bound.backendId)
        assertEquals(StreamCapabilities(24_000, wholeMessagePerChunk = false), bound.capabilities)
        assertEquals(TtsTimeouts.FIRST_CHUNK_MS, bound.firstChunkDeadlineMs)
        assertEquals("google|gemini-3.8-flash-lite-tts|Charon|nl-NL|pcm24000", backend.bind(TtsGender.MALE).identity)
        assertEquals("google|gemini-3.8-flash-lite-tts|Kore|nl-NL|pcm24000", backend.bind(TtsGender.FEMALE).identity)
    }

    @Test
    fun `a stored quality model overrides the flash-lite default in url and identity`() = runTest {
        stubConnection()
        val qualityBackend = GoogleAiStudioTtsBackend(
            voiceFor = { "Charon" },
            languageFor = { VoiceLanguage.NL },
            http = OkHttpClient(),
            connections = connections,
            modelFor = { OnlineProviderCatalog.GEMINI_QUALITY_MODEL },
        )
        server.enqueue(ttsResponse(rawPcm16()))

        qualityBackend.bind(TtsGender.MALE).synthesize("hallo")

        assertEquals(
            "/v1beta/models/gemini-3.8-flash-tts:generateContent",
            server.takeRequest().path,
        )
        assertEquals(
            "google|gemini-3.8-flash-tts|Charon|nl-NL|pcm24000",
            qualityBackend.bind(TtsGender.MALE).identity,
        )
    }

    @Test
    fun `configured reflects the Google connection only`() = runTest {
        stubConnection()
        assertTrue(backend.configured())
        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns null
        assertFalse(backend.configured())
    }

    @Test
    fun `bind throws without a network call when the Google key is not configured`() = runTest {
        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns null
        try {
            backend.bind(TtsGender.MALE)
            fail("expected bind to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("not configured"))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `bound speech keeps the voice captured at bind when voiceFor flips afterwards`() = runTest {
        stubConnection()
        var male = "Charon"
        val dynamic = GoogleAiStudioTtsBackend(
            voiceFor = { if (it == TtsGender.MALE) male else "Kore" },
            languageFor = { VoiceLanguage.NL },
            http = OkHttpClient(),
            connections = connections,
        )
        val bound = dynamic.bind(TtsGender.MALE)
        male = "Puck"
        server.enqueue(ttsResponse(rawPcm16()))
        bound.synthesize("hallo")
        val sent = JSONObject(server.takeRequest().body.readUtf8())
        val speechConfig = sent.getJSONObject("generationConfig").getJSONObject("speechConfig")
        assertEquals(
            "Charon",
            speechConfig.getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"),
        )
        assertTrue(bound.identity!!.contains("|Charon|"))
    }

    @Test
    fun `a 403 google setup rejection maps to a typed setup exception without the key`() = runTest {
        stubConnection(apiKey = "g-secret-key")
        server.enqueue(
            MockResponse().setResponseCode(403).setBody(
                """{"error":{"code":403,"message":"echo g-secret-key","details":[{"reason":"SERVICE_DISABLED"}]}}""",
            ),
        )
        try {
            backend.bind(TtsGender.MALE).synthesize("hallo")
            fail("expected synthesize to throw")
        } catch (e: GoogleSetupException) {
            assertEquals(GoogleSetupReason.SERVICE_DISABLED, e.reason)
            assertFalse(e.message!!.contains("g-secret-key"))
        }
    }

    @Test
    fun `a 500 error is bounded and redacts the api key`() = runTest {
        stubConnection(apiKey = "g-secret-key")
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom g-secret-key " + "x".repeat(3_000)))
        try {
            backend.bind(TtsGender.MALE).synthesize("hallo")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertFalse(e.message!!.contains("g-secret-key"))
            assertTrue(e.message!!.contains("[redacted]"))
            assertTrue("message was ${e.message!!.length} chars", e.message!!.length <= 2_100)
        }
    }

    @Test
    fun `raw pcm without a rate in the mime type is rejected instead of guessed`() = runTest {
        stubConnection()
        server.enqueue(
            ttsResponseWithData(
                java.util.Base64.getEncoder().encodeToString(rawPcm16()),
                mimeType = "audio/L16",
            ),
        )
        try {
            backend.bind(TtsGender.MALE).synthesize("hallo")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("no sample rate"))
        }
    }

    @Test
    fun `synthesize throws when the response carries no audio`() = runTest {
        stubConnection()
        server.enqueue(MockResponse().setBody("{}"))
        try {
            backend.bind(TtsGender.MALE).synthesize("hallo")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue("message should mention missing audio, got: ${e.message}", e.message!!.contains("no audio"))
        }
    }

    @Test
    fun `synthesize throws with the status code and body on a non-2xx response`() = runTest {
        stubConnection()
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"message":"not found"}}"""))
        try {
            backend.bind(TtsGender.MALE).synthesize("hallo")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue("message should contain 404, got: ${e.message}", e.message!!.contains("Gemini TTS HTTP 404"))
            assertTrue("message should contain the body, got: ${e.message}", e.message!!.contains("not found"))
        }
    }

    @Test
    fun `synthesize throws on an undecodable audio payload`() = runTest {
        stubConnection()
        server.enqueue(ttsResponseWithData("!!!not-base64!!!"))
        try {
            backend.bind(TtsGender.MALE).synthesize("hallo")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue(
                "message should name the undecodable payload, got: ${e.message}",
                e.message!!.contains("undecodable audio payload"),
            )
        }
    }

    // The 3.8 family may hand back a WAV container where older models sent raw PCM;
    // the dispatch must honor the header rate instead of the hard-coded 24 kHz.
    @Test
    fun `synthesize decodes a WAV container using the header sample rate`() = runTest {
        stubConnection()
        server.enqueue(ttsResponse(wavOf(numSamples = 200, rate = 16_000)))
        val pcm = backend.bind(TtsGender.MALE).synthesize("hallo")
        assertEquals(16_000, pcm.sampleRate)
        assertEquals(200, pcm.samples.size)
    }
}
