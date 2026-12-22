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
