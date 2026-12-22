package com.bydmate.app.voice.online

import android.util.Log
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.TtsGender
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MiniMaxTtsBackendTest {

    private lateinit var official: MockWebServer
    private lateinit var fal: MockWebServer
    private lateinit var replicate: MockWebServer
    private val settingsRepository = mockk<SettingsRepository>()
    private lateinit var backend: MiniMaxTtsBackend

    @Before fun setUp() {
        official = MockWebServer(); official.start()
        fal = MockWebServer(); fal.start()
        replicate = MockWebServer(); replicate.start()
        backend = MiniMaxTtsBackend(
            http = OkHttpClient(),
            settingsRepository = settingsRepository,
            officialBaseUrl = official.url("/").toString().trimEnd('/'),
            falBaseUrl = fal.url("/").toString().trimEnd('/'),
            replicateBaseUrl = replicate.url("/").toString().trimEnd('/'),
        )
    }

    @After fun tearDown() {
        official.shutdown(); fal.shutdown(); replicate.shutdown()
    }

    private fun stubSettings(key: String = "mm-test-key", provider: String = "official") {
        coEvery { settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "") } returns key
        coEvery {
            settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, "official")
        } returns provider
    }

    private fun leInt(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun leShort(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()

    /** Minimal valid mono PCM16 WAV (16kHz, 2 samples) -- just enough for WavCodec.decodeWav. */
    private fun minimalWav(): ByteArray {
        val data = minimalPcm()
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(leInt(4 + (8 + 16) + (8 + data.size)))
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        out.write(leInt(16))
        out.write(leShort(1)) // PCM
        out.write(leShort(1)) // mono
        out.write(leInt(16_000))
        out.write(leInt(16_000 * 2))
        out.write(leShort(2))
        out.write(leShort(16))
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(leInt(data.size))
        out.write(data)
        return out.toByteArray()
    }

    /** Two PCM16LE samples (1000, -1000) -- the headerless payload MiniMax's official transport hex-encodes. */
    private fun minimalPcm(): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putShort(1000).putShort(-1000).array()

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun officialSuccessBody(audioHex: String = hex(minimalPcm())) = JSONObject().apply {
        put("data", JSONObject().put("audio", audioHex))
        put("base_resp", JSONObject().apply { put("status_code", 0); put("status_msg", "success") })
    }.toString()

    // --- configured() ---

    @Test
    fun `configured is true when the MiniMax key is set`() = runTest {
        coEvery { settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "") } returns "mm-key"
        assertTrue(backend.configured())
    }

    @Test
    fun `configured is false when the MiniMax key is blank`() = runTest {
        coEvery { settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "") } returns ""
        assertFalse(backend.configured())
    }

    // --- official transport ---

    @Test
    fun `official transport posts model, voice and pcm audio_setting to t2a_v2, decodes hex pcm`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(MockResponse().setBody(officialSuccessBody()))

        val pcm = backend.bind(TtsGender.MALE).synthesize("privet")

        val req = official.takeRequest()
        assertEquals("/v1/t2a_v2", req.path)
        assertEquals("Bearer mm-test-key", req.getHeader("Authorization"))
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("speech-2.8-turbo", sent.getString("model"))
        assertEquals("privet", sent.getString("text"))
        assertEquals("Russian_ReliableMan", sent.getJSONObject("voice_setting").getString("voice_id"))
        val audioSetting = sent.getJSONObject("audio_setting")
        assertEquals("pcm", audioSetting.getString("format"))
        assertEquals(24_000, audioSetting.getInt("sample_rate"))
        assertEquals(1, audioSetting.getInt("channel"))

        assertEquals(24_000, pcm.sampleRate)
        assertEquals(2, pcm.samples.size)
    }

    @Test
    fun `official transport boosts Russian for Cyrillic text and leaves other text as before`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(MockResponse().setBody(officialSuccessBody()))
        official.enqueue(MockResponse().setBody(officialSuccessBody()))

        backend.bind(TtsGender.MALE).synthesize("\u0417\u0430\u0440\u044F\u0434 80 \u043F\u0440\u043E\u0446\u0435\u043D\u0442\u043E\u0432")
        backend.bind(TtsGender.MALE).synthesize("Battery at 80 percent")

        assertEquals("Russian", JSONObject(official.takeRequest().body.readUtf8()).getString("language_boost"))
        assertFalse(JSONObject(official.takeRequest().body.readUtf8()).has("language_boost"))
    }

    @Test
    fun `official transport sends no language_boost for Belarusian or Ukrainian Cyrillic`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(MockResponse().setBody(officialSuccessBody()))
        official.enqueue(MockResponse().setBody(officialSuccessBody()))

        backend.bind(TtsGender.MALE).synthesize("\u0417\u0430\u0440\u045E\u0434 80 \u043F\u0440\u043E\u0446\u0435\u043D\u0442\u0430\u045E")
        backend.bind(TtsGender.MALE).synthesize("\u0417\u0430\u0440\u0456\u0434 80 \u043F\u0440\u043E\u0446\u0435\u043D\u0442\u0456\u0432")

        assertFalse(JSONObject(official.takeRequest().body.readUtf8()).has("language_boost"))
        assertFalse(JSONObject(official.takeRequest().body.readUtf8()).has("language_boost"))
    }

    @Test
    fun `official transport uses the female voice for FEMALE gender`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(MockResponse().setBody(officialSuccessBody()))
        backend.bind(TtsGender.FEMALE).synthesize("privet")
        val sent = JSONObject(official.takeRequest().body.readUtf8())
        assertEquals("Russian_BrightHeroine", sent.getJSONObject("voice_setting").getString("voice_id"))
    }

    @Test
    fun `official transport throws with status_msg when status_code is non-zero`() = runTest {
        stubSettings(provider = "official")
        val body = JSONObject().apply {
            put("base_resp", JSONObject().apply {
                put("status_code", 1002)
                put("status_msg", "rate limited")
            })
        }
        official.enqueue(MockResponse().setBody(body.toString()))
        try {
            backend.bind(TtsGender.MALE).synthesize("privet")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("rate limited"))
        }
    }

    @Test
    fun `official transport throws IOException when audio hex has odd length`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(MockResponse().setBody(officialSuccessBody(audioHex = "abc")))
        try {
            backend.bind(TtsGender.MALE).synthesize("privet")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("odd length"))
        }
    }

    @Test
    fun `official transport throws IOException when audio hex contains non-hex characters`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(MockResponse().setBody(officialSuccessBody(audioHex = "zzzz")))
        try {
            backend.bind(TtsGender.MALE).synthesize("privet")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("invalid character"))
        }
    }

    // --- fal transport ---

    @Test
    fun `fal transport posts voice_setting and wav output_format, follows audio-url, decodes wav`() = runTest {
        stubSettings(provider = "fal")
        fal.enqueue(
            MockResponse().setBody(
                JSONObject().put("audio", JSONObject().put("url", fal.url("/files/out.wav").toString())).toString(),
            ),
        )
        fal.enqueue(MockResponse().setBody(Buffer().write(minimalWav())))

        val pcm = backend.bind(TtsGender.MALE).synthesize("privet")

        val postReq = fal.takeRequest()
        assertEquals("/fal-ai/minimax/speech-2.8-turbo", postReq.path)
        assertEquals("Key mm-test-key", postReq.getHeader("Authorization"))
        val sent = JSONObject(postReq.body.readUtf8())
        assertEquals("privet", sent.getString("text"))
        assertEquals("Russian_ReliableMan", sent.getJSONObject("voice_setting").getString("voice_id"))
        assertEquals("wav", sent.getString("output_format"))

        val audioReq = fal.takeRequest()
        assertEquals("/files/out.wav", audioReq.path)

        assertEquals(16_000, pcm.sampleRate)
    }

    @Test
    fun `fal transport throws unsupported format when downloaded bytes are not RIFF`() = runTest {
        stubSettings(provider = "fal")
        fal.enqueue(
            MockResponse().setBody(
                JSONObject().put("audio", JSONObject().put("url", fal.url("/files/out.mp3").toString())).toString(),
            ),
        )
        fal.enqueue(MockResponse().setBody(Buffer().write(byteArrayOf(0x49, 0x44, 0x33)))) // "ID3" mp3 tag

        try {
            backend.bind(TtsGender.MALE).synthesize("privet")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("unsupported format"))
        }
    }

    // --- replicate transport ---

    @Test
    fun `replicate transport posts input text-voice_id with Prefer wait, follows output url, decodes wav`() = runTest {
        stubSettings(provider = "replicate")
        replicate.enqueue(
            MockResponse().setBody(
                JSONObject().put("output", replicate.url("/files/out.wav").toString()).toString(),
            ),
        )
        replicate.enqueue(MockResponse().setBody(Buffer().write(minimalWav())))

        val pcm = backend.bind(TtsGender.FEMALE).synthesize("privet")

        val postReq = replicate.takeRequest()
        assertEquals("/v1/models/minimax/speech-2.8-turbo/predictions", postReq.path)
        assertEquals("Bearer mm-test-key", postReq.getHeader("Authorization"))
        assertEquals("wait", postReq.getHeader("Prefer"))
        val sent = JSONObject(postReq.body.readUtf8())
        val input = sent.getJSONObject("input")
        assertEquals("privet", input.getString("text"))
        assertEquals("Russian_BrightHeroine", input.getString("voice_id"))

        val audioReq = replicate.takeRequest()
        assertEquals("/files/out.wav", audioReq.path)

        assertEquals(16_000, pcm.sampleRate)
    }

    @Test
    fun `replicate transport throws unsupported format when downloaded bytes are not RIFF`() = runTest {
        stubSettings(provider = "replicate")
        replicate.enqueue(
            MockResponse().setBody(
                JSONObject().put("output", replicate.url("/files/out.mp3").toString()).toString(),
            ),
        )
        replicate.enqueue(MockResponse().setBody(Buffer().write(byteArrayOf(0x49, 0x44, 0x33))))

        try {
            backend.bind(TtsGender.MALE).synthesize("privet")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("unsupported format"))
        }
    }

    // --- transport selection by pref ---

    @Test
    fun `defaults to the official transport when the provider pref is unset`() = runTest {
        coEvery { settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "") } returns "mm-test-key"
        coEvery {
            settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, any())
        } answers { secondArg() }
        official.enqueue(MockResponse().setBody(officialSuccessBody()))

        backend.bind(TtsGender.MALE).synthesize("privet")

        assertEquals("/v1/t2a_v2", official.takeRequest().path)
        assertEquals(0, fal.requestCount)
        assertEquals(0, replicate.requestCount)
    }

    @Test
    fun `provider pref fal routes to the fal transport only`() = runTest {
        stubSettings(provider = "fal")
        fal.enqueue(
            MockResponse().setBody(
                JSONObject().put("audio", JSONObject().put("url", fal.url("/files/out.wav").toString())).toString(),
            ),
        )
        fal.enqueue(MockResponse().setBody(Buffer().write(minimalWav())))

        backend.bind(TtsGender.MALE).synthesize("privet")

        assertEquals(0, official.requestCount)
        assertEquals(0, replicate.requestCount)
    }

    // --- official streaming (SSE) ---

    private fun pcm16(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            .apply { values.forEach { putShort(it.toShort()) } }.array()

    private fun sseEvent(audioHex: String, status: Int = 1, statusCode: Int = 0, statusMsg: String = "") =
        "data: " + JSONObject().apply {
            put("data", JSONObject().put("audio", audioHex).put("status", status))
            put("base_resp", JSONObject().put("status_code", statusCode).put("status_msg", statusMsg))
        } + "\n\n"

    private fun sse(vararg events: String) =
        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(events.joinToString(""))

    private suspend fun collectStream(text: String = "privet"): List<SpeechChunk> {
        val chunks = mutableListOf<SpeechChunk>()
        backend.bind(TtsGender.MALE).synthesizeStream(SpeechRequest(text, messageId = 6), SpeechChunkSink { chunks += it })
        return chunks
    }

    @Test
    fun `stream request carries stream, exclude_aggregated_audio and language_boost`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(sse(sseEvent(hex(pcm16(1000))), sseEvent("", status = 2)))

        collectStream("\u0417\u0430\u0440\u044F\u0434 80 \u043F\u0440\u043E\u0446\u0435\u043D\u0442\u043E\u0432")

        val req = official.takeRequest()
        assertEquals("/v1/t2a_v2", req.path)
        assertEquals("Bearer mm-test-key", req.getHeader("Authorization"))
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("\u0417\u0430\u0440\u044F\u0434 80 \u043F\u0440\u043E\u0446\u0435\u043D\u0442\u043E\u0432", sent.getString("text"))
        assertTrue(sent.getBoolean("stream"))
        assertTrue(sent.getJSONObject("stream_options").getBoolean("exclude_aggregated_audio"))
        assertEquals("Russian", sent.getString("language_boost"))
        assertEquals("speech-2.8-turbo", sent.getString("model"))
        assertEquals("pcm", sent.getJSONObject("audio_setting").getString("format"))
    }

    @Test
    fun `stream delivers decoded chunks in order and never the final aggregated audio`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(
            sse(
                sseEvent(hex(pcm16(1000, -1000))),
                sseEvent(hex(pcm16(2000))),
                sseEvent(hex(pcm16(1000, -1000, 2000)), status = 2), // whole sentence again
            ),
        )

        val chunks = collectStream()

        assertEquals(2, chunks.size)
        assertArrayEquals(floatArrayOf(1000 / 32_768f, -1000 / 32_768f), chunks[0].samples, 0f)
        assertArrayEquals(floatArrayOf(2000 / 32_768f), chunks[1].samples, 0f)
        chunks.forEachIndexed { index, chunk ->
            assertEquals(6, chunk.messageId)
            assertEquals(index, chunk.chunkIndex)
            assertEquals(24_000, chunk.sampleRate)
            assertTrue(chunk.samples.isNotEmpty())
        }
    }

    @Test
    fun `stream carries an odd trailing byte over so a split sample decodes intact`() = runTest {
        stubSettings(provider = "official")
        val bytes = pcm16(1000, -1000, 3000)
        official.enqueue(
            sse(
                sseEvent(hex(bytes.copyOfRange(0, 3))),
                sseEvent(hex(bytes.copyOfRange(3, 6))),
                sseEvent("", status = 2),
            ),
        )

        val samples = collectStream().flatMap { it.samples.toList() }

        assertEquals(listOf(1000 / 32_768f, -1000 / 32_768f, 3000 / 32_768f), samples)
    }

    @Test
    fun `stream throws on a base_resp error event`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(sse(sseEvent("", statusCode = 1002, statusMsg = "rate limited")))
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("rate limited"))
        }
    }

    @Test
    fun `stream throws on a plain JSON error body`() = runTest {
        stubSettings(provider = "official")
        val body = JSONObject().put(
            "base_resp",
            JSONObject().put("status_code", 1004).put("status_msg", "authorization failed"),
        )
        official.enqueue(MockResponse().setBody(body.toString()))
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("authorization failed"))
        }
    }

    @Test
    fun `stream throws when it ends without a single chunk`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(sse(sseEvent(hex(pcm16(1000, 2000)), status = 2)))
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("without audio"))
        }
    }

    @Test
    fun `stream closed after audio without a status 2 event is a failure`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(sse(sseEvent(hex(pcm16(1000, -1000)))))
        val chunks = mutableListOf<SpeechChunk>()
        try {
            backend.bind(TtsGender.MALE).synthesizeStream(
                SpeechRequest("privet", messageId = 6),
                SpeechChunkSink { chunks += it },
            )
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("before synthesis completed"))
        }
        assertEquals(1, chunks.size) // the audio that did arrive was still delivered
        assertEquals(6, chunks[0].messageId)
    }

    @Test
    fun `an odd trailing byte at the end is dropped with a warning and the sentence still succeeds`() = runTest {
        stubSettings(provider = "official")
        val bytes = pcm16(1000, -1000)
        official.enqueue(sse(sseEvent(hex(bytes + byteArrayOf(0x11))), sseEvent("", status = 2)))
        mockkStatic(Log::class)
        try {
            every { Log.w(any(), any<String>()) } returns 0
            val samples = collectStream().flatMap { it.samples.toList() }
            assertEquals(listOf(1000 / 32_768f, -1000 / 32_768f), samples)
            verify { Log.w(any(), match<String> { it.contains("unpaired PCM byte") }) }
        } finally {
            unmockkStatic(Log::class)
        }
    }

    @Test
    fun `a cancellation landing inside the IO call cancels the blocking stream read`() {
        stubSettings(provider = "official")
        // The job is cancelled from inside the HTTP call itself: the EventListener fires on
        // the IO thread while execute() is running — after withContext(Dispatchers.IO) and
        // callWithCancelWatcher have started — so the watcher must cancel the call and the
        // blocked body read must surface as CancellationException, not a plain IOException.
        val job = Job()
        val failure = AtomicReference<Throwable?>()
        val finished = CountDownLatch(1)
        val headersSeen = CountDownLatch(1)
        val http = OkHttpClient.Builder()
            .readTimeout(60, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun responseHeadersStart(call: Call) {
                    headersSeen.countDown()
                    job.cancel()
                }
            })
            .build()
        val slowBackend = MiniMaxTtsBackend(
            http = http,
            settingsRepository = settingsRepository,
            officialBaseUrl = official.url("/").toString().trimEnd('/'),
        )
        // Headers arrive at once (so the request demonstrably reached the server and the
        // listener fired); the body is delayed, so only call cancellation can unblock the
        // stream read promptly.
        official.enqueue(
            sse(sseEvent(hex(pcm16(1000, -1000))), sseEvent("", status = 2))
                .setBodyDelay(5, TimeUnit.SECONDS),
        )
        val start = System.nanoTime()
        CoroutineScope(Dispatchers.IO + job).launch {
            try {
                slowBackend.bind(TtsGender.MALE)
                    .synthesizeStream(SpeechRequest("privet", messageId = 0), SpeechChunkSink { })
            } catch (e: Throwable) {
                failure.set(e)
            } finally {
                finished.countDown()
            }
        }
        assertNotNull("MockWebServer never received the request", official.takeRequest(5, TimeUnit.SECONDS))
        assertTrue("response headers never arrived", headersSeen.await(5, TimeUnit.SECONDS))
        assertTrue("stream read stayed blocked after cancellation", finished.await(10, TimeUnit.SECONDS))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue("cancellation took ${elapsedMs}ms, expected well under the 5s body delay", elapsedMs < 5_000)
        assertTrue("expected CancellationException, got ${failure.get()}", failure.get() is CancellationException)
    }

    @Test
    fun `cancelling the whole-sentence synthesize after the request lands surfaces as a cancellation`() {
        stubSettings(provider = "official")
        // Unlike the streaming test above, the job is cancelled only once MockWebServer confirms
        // the request went out, so execute() is genuinely blocked on the watcher's normal path --
        // this is what actually happens on barge-in or a router timeout mid-call, and it's the
        // path that must surface as CancellationException, not a plain IOException.
        official.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val slowBackend = MiniMaxTtsBackend(
            http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build(),
            settingsRepository = settingsRepository,
            officialBaseUrl = official.url("/").toString().trimEnd('/'),
        )
        val job = Job()
        val failure = AtomicReference<Throwable?>()
        val finished = CountDownLatch(1)
        CoroutineScope(Dispatchers.IO + job).launch {
            try {
                slowBackend.bind(TtsGender.MALE).synthesize("privet")
            } catch (e: Throwable) {
                failure.set(e)
            } finally {
                finished.countDown()
            }
        }
        assertNotNull("MockWebServer never received the request", official.takeRequest(5, TimeUnit.SECONDS))
        val start = System.nanoTime()
        job.cancel()
        assertTrue("execute() stayed blocked after cancellation", finished.await(5, TimeUnit.SECONDS))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue("cancellation took ${elapsedMs}ms, expected well under the 60s read timeout", elapsedMs < 5_000)
        assertTrue("expected CancellationException, got ${failure.get()}", failure.get() is CancellationException)
    }

    @Test
    fun `bound capabilities are 24000 for official, unset and unknown providers, null for fal and replicate`() = runTest {
        stubSettings(provider = "official")
        assertEquals(StreamCapabilities(24_000, wholeMessagePerChunk = false), backend.bind(TtsGender.MALE).capabilities)
        stubSettings(provider = "something-new")
        assertEquals(StreamCapabilities(24_000, wholeMessagePerChunk = false), backend.bind(TtsGender.MALE).capabilities)
        stubSettings(provider = "fal")
        assertNull(backend.bind(TtsGender.MALE).capabilities)
        stubSettings(provider = "replicate")
        assertNull(backend.bind(TtsGender.MALE).capabilities)
        coEvery {
            settingsRepository.getString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, any())
        } answers { secondArg() }
        assertEquals(StreamCapabilities(24_000, wholeMessagePerChunk = false), backend.bind(TtsGender.MALE).capabilities)
    }

    @Test
    fun `bound identity names provider, model, voice and format per transport`() = runTest {
        stubSettings(provider = "official")
        val officialBound = backend.bind(TtsGender.MALE)
        assertEquals(OnlineProviderCatalog.MINIMAX, officialBound.backendId)
        assertEquals(
            "official|speech-2.8-turbo|Russian_ReliableMan|pcm24000|ru",
            officialBound.identity,
        )
        assertEquals(TtsTimeouts.FIRST_CHUNK_MS, officialBound.firstChunkDeadlineMs)

        stubSettings(provider = "fal")
        val falBound = backend.bind(TtsGender.FEMALE)
        assertEquals("fal|speech-2.8-turbo|Russian_BrightHeroine|wav|ru", falBound.identity)
        assertNull(falBound.capabilities)
        assertEquals(TtsTimeouts.UNARY_MS, falBound.firstChunkDeadlineMs)
    }

    @Test
    fun `bind keeps the provider and key captured at bind when settings flip afterwards`() = runTest {
        stubSettings(provider = "official")
        val bound = backend.bind(TtsGender.MALE)
        stubSettings(key = "other-key", provider = "fal")

        official.enqueue(MockResponse().setBody(officialSuccessBody()))
        bound.synthesize("privet")

        val req = official.takeRequest()
        assertEquals("/v1/t2a_v2", req.path)
        assertEquals("Bearer mm-test-key", req.getHeader("Authorization"))
        assertEquals(0, fal.requestCount)
    }

    @Test
    fun `bind without a key throws before any network call`() = runTest {
        stubSettings(key = "")
        try {
            backend.bind(TtsGender.MALE)
            fail("expected bind to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("connection not configured"))
        }
        assertEquals(0, official.requestCount)
        assertEquals(0, fal.requestCount)
        assertEquals(0, replicate.requestCount)
    }

    @Test
    fun `fal download of an empty wav is rejected as invalid audio`() = runTest {
        stubSettings(provider = "fal")
        fal.enqueue(
            MockResponse().setBody(
                JSONObject().put("audio", JSONObject().put("url", fal.url("/files/out.wav").toString())).toString(),
            ),
        )
        fal.enqueue(MockResponse().setBody(Buffer().write(WavCodec.encodeWav(FloatArray(0), 16_000))))
        try {
            backend.bind(TtsGender.MALE).synthesize("privet")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("invalid audio"))
        }
    }

    @Test
    fun `official http errors are bounded and redact the api key`() = runTest {
        stubSettings(provider = "official")
        official.enqueue(MockResponse().setResponseCode(500).setBody("boom mm-test-key " + "x".repeat(3_000)))
        try {
            backend.bind(TtsGender.MALE).synthesize("privet")
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertFalse(e.message!!.contains("mm-test-key"))
            assertTrue(e.message!!.contains("[redacted]"))
            assertTrue("message was ${e.message!!.length} chars", e.message!!.length <= 2_100)
        }
    }
}
