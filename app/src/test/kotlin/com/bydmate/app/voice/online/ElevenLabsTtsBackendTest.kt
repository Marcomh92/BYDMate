package com.bydmate.app.voice.online

import com.bydmate.app.data.repository.SettingsRepository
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
        backend.bind(TtsGender.MALE).synthesizeStream(request, SpeechChunkSink { chunks += it })
        return chunks
    }

    private fun request(text: String = "hallo wereld, dit is een test") = SpeechRequest(text, messageId = 3)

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
    fun `stream sends the full message text in one request without neighbour hints`() = runTest {
        server.enqueue(MockResponse().setBody(Buffer().write(rawPcm16())))
        collectStream(request("eerste zin. tweede zin. derde zin."))
        val sent = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("eerste zin. tweede zin. derde zin.", sent.getString("text"))
        assertFalse(sent.has("previous_text"))
        assertFalse(sent.has("next_text"))
        assertEquals(1, server.requestCount)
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
        chunks.forEachIndexed { index, chunk ->
            assertEquals(3, chunk.messageId)
            assertEquals(index, chunk.chunkIndex)
            assertEquals(24_000, chunk.sampleRate)
            assertTrue("chunk $index must not be empty", chunk.samples.isNotEmpty())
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
        val pcm = backend.bind(TtsGender.MALE).synthesize("hallo")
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
    fun `bind without a key fails before any network call`() = runTest {
        coEvery { settings.getString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "") } returns ""
        assertFalse(backend.configured())
        try {
            backend.bind(TtsGender.MALE)
            fail("expected bind to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("not configured"))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `http errors are bounded and redact the api key`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom el-key " + "x".repeat(3_000)))
        try {
            collectStream(request())
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertFalse(e.message!!.contains("el-key"))
            assertTrue(e.message!!.contains("[redacted]"))
            assertTrue("message was ${e.message!!.length} chars", e.message!!.length <= 2_100)
        }
    }

    @Test
    fun `bound speech keeps the voice and key captured at bind when settings flip`() = runTest {
        var maleVoice = "pNInz6obpgDQGcFmaJgB"
        val dynamic = ElevenLabsTtsBackend(
            http = OkHttpClient(),
            settingsRepository = settings,
            voiceFor = { if (it == TtsGender.MALE) maleVoice else "21m00Tcm4TlvDq8ikWAM" },
            languageFor = { VoiceLanguage.NL },
            modelFor = { OnlineProviderCatalog.ELEVEN_FLASH_MODEL },
            baseUrl = server.url("").toString().trimEnd('/'),
        )
        val bound = dynamic.bind(TtsGender.MALE)
        maleVoice = "changed-voice"
        coEvery { settings.getString(SettingsRepository.KEY_ELEVENLABS_API_KEY, "") } returns "other-key"
        server.enqueue(MockResponse().setBody(Buffer().write(rawPcm16())))
        bound.synthesizeStream(request(), SpeechChunkSink { })
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(req.path!!.contains("/v1/text-to-speech/pNInz6obpgDQGcFmaJgB/stream"))
        assertEquals("el-key", req.getHeader("xi-api-key"))
    }

    @Test
    fun `unary synthesis rejects a sub-256-byte body as empty audio`() = runTest {
        // 50 frames = 100 bytes of PCM: below MIN_AUDIO_BYTES, so the guard must win over
        // the decoder instead of emitting a blip.
        server.enqueue(MockResponse().setBody(Buffer().write(rawPcm16(numSamples = 50))))
        try {
            backend.bind(TtsGender.MALE).synthesize("hallo")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("empty audio"))
        }
    }

    @Test
    fun `cancelling mid-stream aborts the read instead of hanging to the streaming budget`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val bound = backend.bind(TtsGender.MALE)
        val job = launch(Dispatchers.IO) {
            bound.synthesizeStream(request(), SpeechChunkSink { })
        }
        // Real dispatcher, so the launched stream actually runs: let the request reach
        // the server, then cancel — barge-in must surface promptly.
        assertNotNull("server never received request", server.takeRequest(5, TimeUnit.SECONDS))
        val start = System.nanoTime()
        job.cancelAndJoin()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue(job.isCancelled)
        assertTrue("cancellation took ${elapsedMs}ms, expected well under the streaming budget", elapsedMs < 5_000)
    }

    @Test
    fun `bound identity names transport, model, voice, format and locale`() = runTest {
        assertEquals(
            "elevenlabs|http|eleven_flash_v2_5|pNInz6obpgDQGcFmaJgB|pcm24000|nl",
            backend.bind(TtsGender.MALE).identity,
        )
        assertEquals(
            "elevenlabs|http|eleven_flash_v2_5|21m00Tcm4TlvDq8ikWAM|pcm24000|nl",
            backend.bind(TtsGender.FEMALE).identity,
        )
    }

    @Test
    fun `bound capabilities advertise progressive 24 kHz with the streaming deadline`() = runTest {
        val bound = backend.bind(TtsGender.MALE)
        assertEquals(OnlineProviderCatalog.ELEVENLABS, bound.backendId)
        assertEquals(StreamCapabilities(24_000, wholeMessagePerChunk = false), bound.capabilities)
        assertEquals(TtsTimeouts.FIRST_CHUNK_MS, bound.firstChunkDeadlineMs)
    }
}
