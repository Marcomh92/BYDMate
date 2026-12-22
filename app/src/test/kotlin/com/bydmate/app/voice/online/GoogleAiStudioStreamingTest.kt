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
import org.json.JSONArray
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
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Pins the Google-direct `:streamGenerateContent` SSE transport (A7). */
class GoogleAiStudioStreamingTest {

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
            modelFor = { OnlineProviderCatalog.GEMINI_QUALITY_MODEL },
        )
        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns
            LlmConnection(LlmConnectionResolver.ID_GOOGLE, "Google", server.url("/v1beta/openai").toString().trimEnd('/'), "g-key", "")
    }

    @After fun tearDown() { server.shutdown() }

    private fun rawPcm16(numSamples: Int = 200): ByteArray {
        val buf = ByteBuffer.allocate(numSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(numSamples) { i -> buf.putShort((i * 100 % Short.MAX_VALUE).toShort()) }
        return buf.array()
    }

    private fun sseEvent(vararg parts: String): String = sseAudioEvent(parts.toList(), mimeType = "audio/L16;codec=pcm;rate=24000")

    private fun sseAudioEvent(parts: List<String>, mimeType: String?): String {
        val partsJson = JSONArray()
        parts.forEach { data ->
            val inline = JSONObject().put("data", data)
            if (mimeType != null) inline.put("mimeType", mimeType)
            partsJson.put(JSONObject().put("inlineData", inline))
        }
        return "data: " + JSONObject().put(
            "candidates",
            JSONArray().put(JSONObject().put("content", JSONObject().put("parts", partsJson))),
        ) + "\n\n"
    }

    private fun sseFinishEvent(reason: String = "STOP"): String =
        "data: " + JSONObject().put(
            "candidates",
            JSONArray().put(JSONObject().put("finishReason", reason)),
        ) + "\n\n"

    private fun sse(vararg events: String) =
        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(events.joinToString(""))

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private suspend fun collectStream(text: String = "hallo wereld, dit is een test"): List<SpeechChunk> {
        val chunks = mutableListOf<SpeechChunk>()
        backend.bind(TtsGender.MALE).synthesizeStream(
            SpeechRequest(text, messageId = 5),
            SpeechChunkSink { chunks += it },
        )
        return chunks
    }

    @Test
    fun `stream requests the model-specific sse endpoint with the key header`() = runTest {
        server.enqueue(sse(sseEvent(encode(rawPcm16())), sseFinishEvent()))
        collectStream()
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals(
            "/v1beta/models/gemini-3.8-flash-tts:streamGenerateContent?alt=sse",
            req.path,
        )
        assertEquals("g-key", req.getHeader("x-goog-api-key"))
        val sent = JSONObject(req.body.readUtf8())
        assertEquals(
            "hallo wereld, dit is een test",
            sent.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"),
        )
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `audio events decode to 24 kHz chunks tagged with the message id`() = runTest {
        val first = rawPcm16(numSamples = 100)
        val second = rawPcm16(numSamples = 60)
        server.enqueue(
            sse(
                sseEvent(encode(first)),
                sseEvent(encode(second)),
                sseFinishEvent(),
            ),
        )
        val chunks = collectStream()
        assertEquals(2, chunks.size)
        chunks.forEachIndexed { index, chunk ->
            assertEquals(5, chunk.messageId)
            assertEquals(index, chunk.chunkIndex)
            assertEquals(24_000, chunk.sampleRate)
            assertTrue(chunk.samples.isNotEmpty())
        }
        assertEquals(
            WavCodec.decodePcm16(first, 24_000).samples.toList(),
            chunks[0].samples.toList(),
        )
        assertEquals(
            WavCodec.decodePcm16(second, 24_000).samples.toList(),
            chunks[1].samples.toList(),
        )
    }

    @Test
    fun `a done marker ends the stream after audio`() = runTest {
        server.enqueue(
            sse(
                sseEvent(Base64.getEncoder().encodeToString(rawPcm16(numSamples = 100))),
                "data: [DONE]\n\n",
            ),
        )
        val chunks = collectStream()
        assertEquals(1, chunks.size)
        assertEquals(100, chunks[0].samples.size)
    }

    @Test
    fun `a stream error object surfaces its message`() = runTest {
        val body = "data: " + JSONObject().put(
            "error",
            JSONObject().put("message", "Quota exceeded for quota metric").put("code", 429),
        ) + "\n\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body))
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Quota exceeded"))
        }
    }

    @Test
    fun `a malformed stream event fails the stream instead of hanging it`() = runTest {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: {not json\n\n"),
        )
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("malformed stream event"))
        }
    }

    @Test
    fun `a terminated stream without audio throws instead of playing silence`() = runTest {
        server.enqueue(sse("data: " + JSONObject().put("candidates", JSONArray()) + "\n\n", sseFinishEvent()))
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("without audio"))
        }
    }

    @Test
    fun `EOF after audio but before any terminator is a truncated-stream failure`() = runTest {
        server.enqueue(sse(sseEvent(encode(rawPcm16(numSamples = 100)))))
        val chunks = mutableListOf<SpeechChunk>()
        try {
            backend.bind(TtsGender.MALE).synthesizeStream(
                SpeechRequest("hallo", messageId = 5),
                SpeechChunkSink { chunks += it },
            )
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("truncated"))
        }
        // The audio that did arrive was still delivered before the failure.
        assertEquals(1, chunks.size)
    }

    @Test
    fun `a non-STOP finishReason still terminates the stream successfully`() = runTest {
        server.enqueue(sse(sseEvent(encode(rawPcm16(numSamples = 100))), sseFinishEvent("MAX_TOKENS")))
        val chunks = collectStream()
        assertEquals(1, chunks.size)
        assertEquals(100, chunks[0].samples.size)
    }

    @Test
    fun `a sample rate change mid-stream fails instead of mixing rates`() = runTest {
        server.enqueue(
            sse(
                sseAudioEvent(listOf(encode(rawPcm16(numSamples = 50))), mimeType = "audio/L16;rate=24000"),
                sseAudioEvent(listOf(encode(rawPcm16(numSamples = 50))), mimeType = "audio/L16;rate=16000"),
                sseFinishEvent(),
            ),
        )
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("sample rate changed"))
        }
    }

    @Test
    fun `an audio chunk without a mime rate fails instead of guessing`() = runTest {
        server.enqueue(
            sse(
                sseAudioEvent(listOf(encode(rawPcm16(numSamples = 50))), mimeType = null),
                sseFinishEvent(),
            ),
        )
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("no sample rate"))
        }
    }

    @Test
    fun `a 403 setup error inside the stream maps to a typed setup exception`() = runTest {
        val body = "data: " + JSONObject().put(
            "error",
            JSONObject()
                .put("code", 403)
                .put("message", "echo g-key")
                .put("details", JSONArray().put(JSONObject().put("reason", "SERVICE_DISABLED"))),
        ) + "\n\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body))
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: GoogleSetupException) {
            assertEquals(GoogleSetupReason.SERVICE_DISABLED, e.reason)
            assertFalse(e.message!!.contains("g-key"))
        }
    }

    @Test
    fun `an HTTP error on the stream surfaces the status, bounded and redacted`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(400).setBody("{\"error\": \"bad model for g-key\"} " + "x".repeat(3_000)),
        )
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("400"))
            assertFalse(e.message!!.contains("g-key"))
            assertTrue(e.message!!.contains("[redacted]"))
            assertTrue("message was ${e.message!!.length} chars", e.message!!.length <= 2_100)
        }
    }

    @Test
    fun `cancelling mid-stream aborts the SSE read instead of hanging to the streaming budget`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val bound = backend.bind(TtsGender.MALE)
        val job = launch(Dispatchers.IO) {
            bound.synthesizeStream(SpeechRequest("hallo wereld, dit is een test", messageId = 5), SpeechChunkSink { })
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
    fun `the selected model flavors the request url and the identity`() = runTest {
        val fast = GoogleAiStudioTtsBackend(
            voiceFor = { "Charon" },
            languageFor = { VoiceLanguage.NL },
            http = OkHttpClient(),
            connections = connections,
            modelFor = { OnlineProviderCatalog.GEMINI_FAST_MODEL },
        )
        server.enqueue(sse(sseEvent(encode(rawPcm16())), sseFinishEvent()))
        fast.bind(TtsGender.MALE).synthesizeStream(SpeechRequest("hallo", messageId = 0), SpeechChunkSink {})
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(req.path!!.contains("gemini-3.8-flash-lite-tts:streamGenerateContent"))
        assertEquals("google|gemini-3.8-flash-lite-tts|Charon|nl-NL|pcm24000", fast.bind(TtsGender.MALE).identity)
    }
}
