package com.bydmate.app.voice.online

import com.bydmate.app.data.repository.SettingsRepository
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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/** Pins the ElevenLabs `/stream` transport: request shape, short reads, identity (A7/A9). */
class ElevenLabsTtsBackendTest {

    private lateinit var server: MockWebServer
    private val settings = mockk<SettingsRepository>()
    private lateinit var backend: ElevenLabsTtsBackend

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        coEvery { settings.getString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "") } returns "el-key"
        backend = ElevenLabsTtsBackend(
            http = OkHttpClient(),
            settingsRepository = settings,
            voiceFor = { if (it == TtsGender.MALE) "pNInz6obpgDQGcFmaJgB" else "21m00Tcm4TlvDq8ikWAM" },
            languageFor = { VoiceLanguage.NL },
            modelFor = { OnlineProviderCatalog.ELEVEN_FLASH_MODEL },
            baseUrl = server.url("").toString().trimEnd('/'),
        )
    }

    @After fun tearDown() { server.shutdown() }

    /** Raw headerless PCM16LE mono — 200 frames = 400 bytes > MIN_AUDIO_BYTES. */
    private fun rawPcm16(numSamples: Int = 200): ByteArray {
        val buf = ByteBuffer.allocate(numSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(numSamples) { i -> buf.putShort((i * 100 % Short.MAX_VALUE).toShort()) }
        return buf.array()
    }

    private suspend fun collectStream(request: SpeechRequest): List<SpeechChunk> {
        val chunks = mutableListOf<SpeechChunk>()
        backend.synthesizeStream(request, SpeechChunkSink { chunks += it })
        return chunks
    }

    private fun request(text: String = "hallo wereld, dit is een test") = SpeechRequest(
        text = text,
        clauseId = 3,
        gender = TtsGender.MALE,
        locale = null,
        model = "",
        voice = "",
    )

    @Test
    fun `stream posts voice, pcm_24000 format and model_id to the stream endpoint`() = runTest {
        server.enqueue(MockResponse().setBody(Buffer().write(rawPcm16())))
        collectStream(request())
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(req.path!!.contains("/v1/text-to-speech/pNInz6obpgDQGcFmaJgB/stream"))
        assertTrue(req.path!!.contains("output_format=pcm_24000"))
        assertEquals("el-key", req.getHeader("xi-api-key"))
        assertEquals("audio/pcm", req.getHeader("Accept"))
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("hallo wereld, dit is een test", sent.getString("text"))
        assertEquals(OnlineProviderCatalog.ELEVEN_FLASH_MODEL, sent.getString("model_id"))
    }

    @Test
    fun `stream carries previous and next clause text for prosody continuity`() = runTest {
        server.enqueue(MockResponse().setBody(Buffer().write(rawPcm16())))
        collectStream(request().copy(previousText = "eerste zin.", nextText = "derde zin."))
        val sent = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("eerste zin.", sent.getString("previous_text"))
        assertEquals("derde zin.", sent.getString("next_text"))
    }

    @Test
    fun `stream omits blank neighbour texts`() = runTest {
        server.enqueue(MockResponse().setBody(Buffer().write(rawPcm16())))
        collectStream(request())
        val sent = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertFalse(sent.has("previous_text"))
        assertFalse(sent.has("next_text"))
    }

    @Test
    fun `a short stream arriving in small reads still decodes every sample`() = runTest {
        // 300 frames of 100-sample socket reads: no 8192-byte chunk ever arrives whole.
        val audio = rawPcm16(numSamples = 300)
        server.enqueue(
            MockResponse().setBody(Buffer().write(audio)).throttleBody(100, 5, TimeUnit.MILLISECONDS),
        )
        val chunks = collectStream(request())
        val samples = chunks.flatMap { it.samples.toList() }
        assertEquals(300, samples.size)
        chunks.forEach {
            assertEquals(3, it.clauseId)
            assertEquals(24_000, it.sampleRate)
        }
        val expected = WavCodec.decodePcm16(audio, 24_000).samples
        assertEquals(expected.toList(), samples)
    }

    @Test
    fun `a sample split across reads decodes intact`() = runTest {
        val audio = rawPcm16(numSamples = 200)
        // One byte at a time: every sample is split across two reads.
        server.enqueue(
            MockResponse().setBody(Buffer().write(audio)).throttleBody(1, 2, TimeUnit.MILLISECONDS),
        )
        val samples = collectStream(request()).flatMap { it.samples.toList() }
        assertEquals(WavCodec.decodePcm16(audio, 24_000).samples.toList(), samples)
    }

    @Test
    fun `an odd trailing byte is dropped and the stream still succeeds`() = runTest {
        val audio = rawPcm16(numSamples = 200) + byteArrayOf(0x12.toByte())
        server.enqueue(MockResponse().setBody(Buffer().write(audio)))
        val samples = collectStream(request()).flatMap { it.samples.toList() }
        assertEquals(200, samples.size)
    }

    @Test
    fun `a stream without audio throws instead of hanging`() = runTest {
        server.enqueue(MockResponse().setBody(Buffer()))
        try {
            collectStream(request())
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("without audio"))
        }
    }

    @Test
    fun `an HTTP error surfaces the status and the capped detail`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("invalid xi-api-key value"))
        try {
            collectStream(request())
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("401"))
            assertTrue(e.message!!.contains("invalid xi-api-key value"))
        }
    }

    @Test
    fun `unary synthesis posts the same format and decodes pcm24000`() = runTest {
        server.enqueue(MockResponse().setBody(Buffer().write(rawPcm16())))
        val pcm = backend.synthesize("hallo", TtsGender.MALE)
        assertEquals(24_000, pcm.sampleRate)
        assertEquals(200, pcm.samples.size)
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(req.path!!.contains("output_format=pcm_24000"))
        assertEquals(OnlineProviderCatalog.ELEVEN_FLASH_MODEL, JSONObject(req.body.readUtf8()).getString("model_id"))
    }

    @Test
    fun `configured follows the stored key`() = runTest {
        assertTrue(backend.configured())
        coEvery { settings.getString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "") } returns ""
        assertFalse(backend.configured())
    }

    @Test
    fun `synthesizeStream without a key fails before any network call`() = runTest {
        coEvery { settings.getString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "") } returns ""
        assertFalse(backend.configured())
        try {
            collectStream(request())
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("not configured"))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `unary synthesis rejects a sub-256-byte body as empty audio`() = runTest {
        // 50 frames = 100 bytes of PCM: below MIN_AUDIO_BYTES, so the guard must win over
        // the decoder instead of emitting a blip.
        server.enqueue(MockResponse().setBody(Buffer().write(rawPcm16(numSamples = 50))))
        try {
            backend.synthesize("hallo", TtsGender.MALE)
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("empty audio"))
        }
    }

    @Test
    fun `cancelling mid-stream aborts the read instead of hanging to the streaming budget`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch {
            backend.synthesizeStream(request(), SpeechChunkSink { })
        }
        // Let the request reach the server, then cancel: barge-in must surface promptly.
        server.takeRequest(5, TimeUnit.SECONDS)
        val start = System.nanoTime()
        job.cancelAndJoin()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue(job.isCancelled)
        assertTrue("cancellation took ${elapsedMs}ms, expected well under the streaming budget", elapsedMs < 5_000)
    }

    @Test
    fun `voice identity names transport, model, voice, format and locale`() = runTest {
        assertEquals(
            "elevenlabs|http|eleven_flash_v2_5|pNInz6obpgDQGcFmaJgB|pcm24000|nl",
            backend.voiceIdentity(TtsGender.MALE),
        )
        assertEquals(
            "elevenlabs|http|eleven_flash_v2_5|21m00Tcm4TlvDq8ikWAM|pcm24000|nl",
            backend.voiceIdentity(TtsGender.FEMALE),
        )
    }

    @Test
    fun `stream capabilities advertise 24 kHz without word alignment`() = runTest {
        assertEquals(StreamCapabilities(24_000, wordAlignment = false), backend.streamCapabilities())
    }
}
