package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/** Pins the OpenRouter unary transport: request shape, identity, timeout, cancel (A4/A7/A9). */
class OpenRouterTtsTransportTest {

    private lateinit var server: MockWebServer
    private val connections = mockk<LlmConnectionResolver>()
    private lateinit var backend: OpenRouterTtsBackend

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        backend = OpenRouterTtsBackend(
            id = "gemini",
            model = OpenRouterTtsBackend.GEMINI_MODEL,
            voiceFor = { if (it == TtsGender.MALE) "Charon" else "Kore" },
            http = OkHttpClient(),
            connections = connections,
            languageFor = { VoiceLanguage.NL },
        )
        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns
            LlmConnection(LlmConnectionResolver.ID_OPENROUTER, "OpenRouter", server.url("/api/v1").toString().trimEnd('/'), "sk-test", "unused")
    }

    @After fun tearDown() { server.shutdown() }

    private fun rawPcm16(numSamples: Int = 200): ByteArray {
        val buf = ByteBuffer.allocate(numSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(numSamples) { i -> buf.putShort((i * 100 % Short.MAX_VALUE).toShort()) }
        return buf.array()
    }

    @Test
    fun `voice identity names transport, model, voice and locale`() = runTest {
        assertEquals("openrouter|google/gemini-3.8-flash-lite-tts|Charon|pcm|nl", backend.bind(TtsGender.MALE).identity)
        assertEquals("openrouter|google/gemini-3.8-flash-lite-tts|Kore|pcm|nl", backend.bind(TtsGender.FEMALE).identity)
    }

    @Test
    fun `a model preference flavors both the request and the identity`() = runTest {
        val fast = OpenRouterTtsBackend(
            id = "gemini",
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

    @Test
    fun `the catalog gemini id maps to the google-prefixed openrouter model`() {
        assertEquals(
            "google/gemini-3.8-flash-tts",
            OpenRouterTtsBackend.openRouterModelId(OnlineProviderCatalog.GEMINI_QUALITY_MODEL),
        )
        assertEquals(
            "google/gemini-3.8-flash-lite-tts",
            OpenRouterTtsBackend.openRouterModelId(OnlineProviderCatalog.GEMINI_FAST_MODEL),
        )
    }

    @Test
    fun `a WAV body decodes through the wav path`() = runTest {
        // Mono PCM16 WAV (16 kHz, 128 samples = 300 bytes total): big enough to clear
        // the 256-byte empty-audio guard, so the RIFF sniff must win over raw PCM.
        val data = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(128) { putShort(1000) }
        }.array()
        val out = java.io.ByteArrayOutputStream()
        fun leInt(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        fun leShort(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(leInt(4 + (8 + 16) + (8 + data.size)))
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        out.write(leInt(16)); out.write(leShort(1)); out.write(leShort(1))
        out.write(leInt(16_000)); out.write(leInt(16_000 * 2)); out.write(leShort(2)); out.write(leShort(16))
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(leInt(data.size)); out.write(data)
        server.enqueue(MockResponse().setBody(Buffer().write(out.toByteArray())))
        val pcm = backend.bind(TtsGender.MALE).synthesize("hallo")
        assertEquals(16_000, pcm.sampleRate)
        assertEquals(128, pcm.samples.size)
    }

    @Test
    fun `cancelling mid-synthesis aborts the call instead of hanging to the unary budget`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val bound = backend.bind(TtsGender.MALE)
        val job = launch(Dispatchers.IO) { bound.synthesize("hallo wereld, dit is een test") }
        // Real dispatcher, so the launched synthesis actually runs: let the request reach
        // the server, then cancel must abort the blocked call instead of hanging to the
        // 60 s unary budget.
        assertNotNull("server never received request", server.takeRequest(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }

    @Test
    fun `the openrouter transport is unary, reporting no streaming capability`() = runTest {
        // OpenRouter stays unary: the bound speech reports null capabilities, so the router
        // synthesizes the whole message in one unary call.
        val bound = backend.bind(TtsGender.MALE)
        assertEquals("gemini", bound.backendId)
        assertNull(bound.capabilities)
        assertEquals(TtsTimeouts.UNARY_MS, bound.firstChunkDeadlineMs)
    }

    @Test
    fun `a bound speech keeps the model captured at bind when the preference flips`() = runTest {
        var model = "google/gemini-3.8-flash-tts"
        val dynamic = OpenRouterTtsBackend(
            id = "gemini",
            model = OpenRouterTtsBackend.GEMINI_MODEL,
            voiceFor = { "Charon" },
            http = OkHttpClient(),
            connections = connections,
            modelFor = { model },
            languageFor = { VoiceLanguage.NL },
        )
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "audio/pcm;rate=24000")
                .setBody(Buffer().write(rawPcm16())),
        )
        val bound = dynamic.bind(TtsGender.MALE)
        model = "google/other-model"
        bound.synthesize("hallo")
        val sent = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("google/gemini-3.8-flash-tts", sent.getString("model"))
        assertEquals("openrouter|google/gemini-3.8-flash-tts|Charon|pcm|nl", bound.identity)
    }

    @Test
    fun `the seed transport shares the same unary shape under its own id`() = runTest {
        val seed = OpenRouterTtsBackend(
            id = OnlineVoiceCatalog.SEED,
            model = OnlineProviderCatalog.SEED_MODEL,
            voiceFor = { "multi_male_pavel_v3_uranus_bigtts" },
            http = OkHttpClient(),
            connections = connections,
            languageFor = { VoiceLanguage.RU },
        )
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "audio/pcm;rate=24000")
                .setBody(Buffer().write(rawPcm16())),
        )
        seed.bind(TtsGender.MALE).synthesize("privet")
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/audio/speech", req.path)
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("bytedance-seed/seed-tts-3-0", sent.getString("model"))
        assertEquals("multi_male_pavel_v3_uranus_bigtts", sent.getString("voice"))
        assertEquals("pcm", sent.getString("response_format"))
        assertEquals("openrouter|bytedance-seed/seed-tts-3-0|multi_male_pavel_v3_uranus_bigtts|pcm|ru", seed.bind(TtsGender.MALE).identity)
    }

    @Test
    fun `a missing connection reports not configured and bind throws IOException`() = runTest {
        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns null
        assertFalse(backend.configured())
        try {
            backend.bind(TtsGender.MALE)
            fail("expected IOException")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("not configured"))
        }
        assertEquals(0, server.requestCount)
    }
}
