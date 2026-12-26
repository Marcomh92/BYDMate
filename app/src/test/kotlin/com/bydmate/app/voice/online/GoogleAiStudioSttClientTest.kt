package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GoogleAiStudioSttClientTest {

    private lateinit var server: MockWebServer
    private val connections = mockk<LlmConnectionResolver>()
    private lateinit var client: GoogleAiStudioSttClient

    private val sampleUtterance = floatArrayOf(0f, 0.25f, -0.25f, 0.5f)

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        client = GoogleAiStudioSttClient(OkHttpClient(), connections)
    }

    @After fun tearDown() { server.shutdown() }

    private fun stubConnection(
        baseUrl: String = server.url("/v1beta/openai").toString().trimEnd('/'),
        apiKey: String = "g-key",
        model: String = "",
    ) {
        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns
            LlmConnection(LlmConnectionResolver.ID_GOOGLE, "Google", baseUrl, apiKey, model)
    }

    @Test
    fun `instruction names the assistant language, including Dutch`() {
        assertEquals(
            "Transcribe this audio. The speaker talks in Dutch. " +
                "Return only the transcript, without quotes or commentary.",
            GoogleAiStudioSttClient.instruction(VoiceLanguage.NL),
        )
        assertTrue(GoogleAiStudioSttClient.instruction(VoiceLanguage.RU).contains("Russian"))
        assertTrue(GoogleAiStudioSttClient.instruction(VoiceLanguage.DE).contains("German"))
    }

    @Test
    fun `transcribe posts input_audio to the Google chat completions endpoint and returns trimmed text`() = runTest {
        stubConnection(apiKey = "g-key")
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":" Doe het raam open. "}}]}"""))

        val result = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL)

        assertTrue(result.isSuccess)
        assertEquals("Doe het raam open.", result.getOrNull())
        val req = server.takeRequest()
        assertEquals("/v1beta/openai/chat/completions", req.path)
        assertEquals("Bearer g-key", req.getHeader("Authorization"))
        val body = JSONObject(req.body.readUtf8())
        assertEquals("gemini-3.5-flash-lite", body.getString("model"))
        val content = body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals("text", content.getJSONObject(0).getString("type"))
        assertTrue(content.getJSONObject(0).getString("text").contains("Dutch"))
        assertEquals("input_audio", content.getJSONObject(1).getString("type"))
        val inputAudio = content.getJSONObject(1).getJSONObject("input_audio")
        assertEquals("wav", inputAudio.getString("format"))
        assertEquals(
            java.util.Base64.getEncoder().encodeToString(WavCodec.encodeWav(sampleUtterance, 16_000)),
            inputAudio.getString("data"),
        )
    }

    @Test
    fun `transcribe returns failure carrying the status code on HTTP 500`() = runTest {
        stubConnection()
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val result = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL)

        assertTrue(result.isFailure)
        assertTrue(
            "message should contain 500, got: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()!!.message!!.contains("Google STT HTTP 500"),
        )
    }

    @Test
    fun `transcribe treats a choices-less body as an empty transcript, not a crash`() = runTest {
        stubConnection()
        server.enqueue(MockResponse().setBody("{}"))

        val result = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL)

        assertTrue(result.isSuccess)
        assertEquals("", result.getOrNull())
    }

    @Test
    fun `transcribe fails without a network call when the Google key is missing`() = runTest {
        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns null

        val result = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL)

        assertTrue(result.isFailure)
        assertEquals(0, server.requestCount)
        assertFalse(client.lastKnownConfigured)
    }

    @Test
    fun `explicit model wins while null blank and chat keep the connection model`() = runTest {
        stubConnection(model = "connection-model")
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"a"}}]}"""))
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"b"}}]}"""))
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"c"}}]}"""))
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"d"}}]}"""))

        client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL, model = "explicit-model")
        client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL, model = null)
        client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL, model = "")
        client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL, model = "chat")

        val models = (1..4).map { JSONObject(server.takeRequest().body.readUtf8()).getString("model") }
        assertEquals(listOf("explicit-model", "connection-model", "connection-model", "connection-model"), models)
    }

    @Test
    fun `resolvedModel falls back to the flash-lite default when connection model is blank`() {
        assertEquals("explicit", GoogleAiStudioSttClient.resolvedModel("conn", "explicit"))
        assertEquals("conn", GoogleAiStudioSttClient.resolvedModel("conn", null))
        assertEquals("conn", GoogleAiStudioSttClient.resolvedModel("conn", ""))
        assertEquals("conn", GoogleAiStudioSttClient.resolvedModel("conn", "chat"))
        assertEquals("gemini-3.5-flash-lite", GoogleAiStudioSttClient.resolvedModel("", null))
        assertEquals("gemini-3.5-flash-lite", GoogleAiStudioSttClient.resolvedModel("", "chat"))
    }

    private fun sentBodies(count: Int): List<JSONObject> =
        (1..count).map { JSONObject(server.takeRequest().body.readUtf8()) }

    private fun transcript(text: String) =
        MockResponse().setBody("""{"choices":[{"message":{"content":"$text"}}]}""")

    private fun refusal(message: String) =
        MockResponse().setResponseCode(400).setBody("""{"error":{"message":"$message"}}""")

    @Test
    fun `a model refusing reasoning_effort is retried once without it and remembered`() = runTest {
        stubConnection()
        server.enqueue(refusal("Unsupported parameter: reasoning_effort"))
        server.enqueue(transcript("a"))
        server.enqueue(transcript("b"))
        server.enqueue(refusal("Thinking level MINIMAL is not supported for this model"))
        server.enqueue(transcript("c"))

        val first = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL, model = "model-a")
        val second = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL, model = "model-a")
        val other = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL, model = "model-b")

        assertEquals(listOf("a", "b", "c"), listOf(first, second, other).map { it.getOrNull() })
        assertEquals(5, server.requestCount)
        val bodies = sentBodies(5)
        assertEquals(
            listOf("minimal", "", "", "minimal", ""),
            bodies.map { it.optString("reasoning_effort") },
        )
        assertEquals(
            listOf("model-a", "model-a", "model-a", "model-b", "model-b"),
            bodies.map { it.getString("model") },
        )
    }

    @Test
    fun `a 400 about something else is not retried and keeps reasoning_effort`() = runTest {
        stubConnection()
        server.enqueue(refusal("Invalid audio payload"))
        server.enqueue(transcript("ok"))

        val refused = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL)
        assertTrue(refused.isFailure)
        assertEquals(1, server.requestCount)
        client.transcribe(sampleUtterance, 16_000, VoiceLanguage.NL)

        assertEquals(listOf("minimal", "minimal"), sentBodies(2).map { it.optString("reasoning_effort") })
    }

    // A fired prewarm is queued on the dispatcher before prewarm() returns.
    @Test
    fun `prewarm sends nothing without a key or when the LLM prewarm covers the host`() = runTest {
        val http = OkHttpClient()
        val stt = GoogleAiStudioSttClient(http, connections)
        fun pendingCalls() = http.dispatcher.runningCallsCount() + http.dispatcher.queuedCallsCount()

        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns null
        stt.prewarm()
        assertEquals(0, pendingCalls())

        stubConnection()
        coEvery { connections.primary() } returns LlmConnection(
            LlmConnectionResolver.ID_GOOGLE, "Google", server.url("/other/path").toString(), "k", "m",
        )
        stt.prewarm()
        assertEquals(0, pendingCalls())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `prewarm opens the connection when the primary LLM is on another host`() = runTest {
        stubConnection()
        coEvery { connections.primary() } returns LlmConnection(
            LlmConnectionResolver.ID_OPENROUTER, "OpenRouter", "https://example.test/api/v1", "k", "m",
        )
        server.enqueue(MockResponse())

        client.prewarm()

        assertEquals("HEAD", server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)?.method)
    }

    @Test
    fun `configured reflects the Google connection and updates the cached flag`() = runTest {
        stubConnection()
        assertTrue(client.configured())
        assertTrue(client.lastKnownConfigured)

        coEvery { connections.get(LlmConnectionResolver.ID_GOOGLE) } returns null
        assertFalse(client.configured())
        assertFalse(client.lastKnownConfigured)
    }
}
