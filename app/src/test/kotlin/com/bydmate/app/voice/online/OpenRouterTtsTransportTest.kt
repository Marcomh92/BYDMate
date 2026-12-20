package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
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
        assertEquals("openrouter|google/gemini-3.8-flash-lite-tts|Charon|pcm|nl", backend.voiceIdentity(TtsGender.MALE))
        assertEquals("openrouter|google/gemini-3.8-flash-lite-tts|Kore|pcm|nl", backend.voiceIdentity(TtsGender.FEMALE))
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
        fast.synthesize("hallo", TtsGender.MALE)
        val sent = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("google/gemini-3.8-flash-lite-tts", sent.getString("model"))
        assertEquals(
            "openrouter|google/gemini-3.8-flash-lite-tts|Charon|pcm|nl",
            fast.voiceIdentity(TtsGender.MALE),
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
        val pcm = backend.synthesize("hallo", TtsGender.MALE)
        assertEquals(16_000, pcm.sampleRate)
        assertEquals(128, pcm.samples.size)
    }

    @Test
    fun `cancelling mid-synthesis aborts the call instead of hanging to the unary budget`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch {
            backend.synthesize("hallo wereld, dit is een test", TtsGender.MALE)
        }
        // Let the request reach the server, then cancel: the caller must not hang to the
        // 35 s unary budget.
        server.takeRequest(5, TimeUnit.SECONDS)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }

    @Test
    fun `the openrouter transport is unary, reporting no streaming capability`() = runTest {
        // A7: OpenRouter stays unary because the catalog/capability check says so — the real
        // backend reports null, so the router synthesizes whole clauses.
        assertNull(backend.streamCapabilities())
        assertNull(backend.streamSampleRate())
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
        seed.synthesize("привет", TtsGender.MALE)
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/audio/speech", req.path)
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("bytedance-seed/seed-tts-3-0", sent.getString("model"))
        assertEquals("multi_male_pavel_v3_uranus_bigtts", sent.getString("voice"))
        assertEquals("pcm", sent.getString("response_format"))
        assertEquals("openrouter|bytedance-seed/seed-tts-3-0|multi_male_pavel_v3_uranus_bigtts|pcm|ru", seed.voiceIdentity(TtsGender.MALE))
    }

    @Test
    fun `a missing connection reports not configured instead of throwing`() = runTest {
        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns null
        assertFalse(backend.configured())
        try {
            backend.synthesize("hallo", TtsGender.MALE)
            fail("expected IOException")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("not configured"))
        }
    }
}
