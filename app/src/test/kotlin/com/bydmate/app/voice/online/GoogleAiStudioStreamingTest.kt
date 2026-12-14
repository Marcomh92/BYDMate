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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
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

    private fun sseEvent(vararg parts: String): String {
        val partsJson = JSONArray()
        parts.forEach { partsJson.put(JSONObject().put("inlineData", JSONObject().put("data", it))) }
        return "data: " + JSONObject().put("candidates", JSONArray().put(JSONObject().put("content", JSONObject().put("parts", partsJson)))) + "\n\n"
    }

    private fun sse(vararg events: String) =
        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(events.joinToString(""))

    private suspend fun collectStream(text: String = "hallo wereld, dit is een test"): List<SpeechChunk> {
        val chunks = mutableListOf<SpeechChunk>()
        backend.synthesizeStream(
            SpeechRequest(text, clauseId = 5, TtsGender.MALE, locale = null, model = "", voice = ""),
            SpeechChunkSink { chunks += it },
        )
        return chunks
    }

    @Test
    fun `stream requests the model-specific sse endpoint with the key header`() = runTest {
        server.enqueue(sse(sseEvent(Base64.getEncoder().encodeToString(rawPcm16()))))
        collectStream()
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals(
            "/v1beta/models/gemini-3.8-flash-tts:streamGenerateContent?alt=sse",
            req.path,
        )
        assertEquals("g-key", req.getHeader("x-goog-api-key"))
    }

    @Test
    fun `audio events decode to 24 kHz chunks tagged with the clause id`() = runTest {
        val first = rawPcm16(numSamples = 100)
        val second = rawPcm16(numSamples = 60)
        server.enqueue(
            sse(
                sseEvent(Base64.getEncoder().encodeToString(first)),
                sseEvent(Base64.getEncoder().encodeToString(second)),
            ),
        )
        val chunks = collectStream()
        assertEquals(2, chunks.size)
        chunks.forEach {
            assertEquals(5, it.clauseId)
            assertEquals(24_000, it.sampleRate)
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
    fun `a malformed stream event fails the clause instead of hanging it`() = runTest {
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
    fun `a stream without audio throws instead of playing silence`() = runTest {
        server.enqueue(sse("data: " + JSONObject().put("candidates", JSONArray()) + "\n\n"))
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("without audio"))
        }
    }

    @Test
    fun `an HTTP error on the stream surfaces the status`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody("{\"error\": \"bad model\"}"))
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("400"))
        }
    }

    @Test
    fun `cancelling mid-stream aborts the SSE read instead of hanging to the streaming budget`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch {
            backend.synthesizeStream(
                SpeechRequest("hallo wereld, dit is een test", 5, TtsGender.MALE, null, model = "", voice = ""),
                SpeechChunkSink { },
            )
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
    fun `the selected model flavors the request url and the identity`() = runTest {
        val fast = GoogleAiStudioTtsBackend(
            voiceFor = { "Charon" },
            languageFor = { VoiceLanguage.NL },
            http = OkHttpClient(),
            connections = connections,
            modelFor = { OnlineProviderCatalog.GEMINI_FAST_MODEL },
        )
        server.enqueue(sse(sseEvent(Base64.getEncoder().encodeToString(rawPcm16()))))
        fast.synthesizeStream(
            SpeechRequest("hallo", 0, TtsGender.MALE, null, model = "", voice = ""),
            SpeechChunkSink {},
        )
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(req.path!!.contains("gemini-3.8-flash-lite-tts:streamGenerateContent"))
        assertEquals("google|gemini-3.8-flash-lite-tts|Charon|nl-NL|pcm24000", fast.voiceIdentity(TtsGender.MALE))
    }
}
