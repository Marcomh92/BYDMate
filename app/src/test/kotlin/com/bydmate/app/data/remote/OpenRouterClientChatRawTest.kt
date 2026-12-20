package com.bydmate.app.data.remote

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmRequestHeaders
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class OpenRouterClientChatRawTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OpenRouterClient

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        client = OpenRouterClient(OkHttpClient())
        client.baseUrlForTest = server.url("/api/v1").toString().trimEnd('/')
    }

    @After fun tearDown() { server.shutdown() }

    private fun messages() = JSONArray().put(JSONObject().put("role", "user").put("content", "привет"))

    @Test fun success_returns_choice_message() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"choices":[{"message":{"role":"assistant","content":"Привет!"}}]}"""))
        val result = client.chatRaw("https://openrouter.ai/api/v1", "key", "test/model", messages(), null)
        assertEquals("Привет!", result.getOrThrow().getString("content"))
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        val body = JSONObject(req.body.readUtf8())
        assertEquals("test/model", body.getString("model"))
        assertEquals("Bearer key", req.getHeader("Authorization"))
        assertTrue(!body.has("tools"))
    }

    @Test fun `opencode headers replace the okhttp user agent and body carries no session id`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""))
        val conn = LlmConnection(
            id = LlmConnectionResolver.ID_OPENCODE_GO,
            label = "OpenCode Go",
            baseUrl = LlmConnectionResolver.OPENCODE_GO_BASE_URL,
            apiKey = "oc-key",
            model = LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL,
        )
        val headers = LlmRequestHeaders.forConnection(conn, "123e4567-e89b-12d3-a456-426614174000")

        client.chatRaw(conn.baseUrl, conn.apiKey, conn.model, messages(), null, headers = headers).getOrThrow()

        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals(
            "ses_123e4567e89b12d3a456426614174000",
            req.getHeader(LlmRequestHeaders.OPENCODE_GO_SESSION),
        )
        val userAgents = req.headers.values(LlmRequestHeaders.USER_AGENT)
        assertEquals("one UA, replacing OkHttp's default", 1, userAgents.size)
        assertEquals(LlmRequestHeaders.userAgent(), userAgents[0])
        assertTrue(!userAgents[0].startsWith("okhttp"))
        val body = JSONObject(req.body.readUtf8())
        assertTrue("body session_id is OpenRouter-only", !body.has("session_id"))
        assertEquals("Bearer oc-key", req.getHeader("Authorization"))
    }

    @Test fun `streamed opencode request carries session and user agent headers with no body session id`() = runTest {
        client.baseUrlForTest = null
        val base = server.url("/api/v1").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"),
        )
        val conn = LlmConnection(
            id = LlmConnectionResolver.ID_OPENCODE_GO,
            label = "OpenCode Go",
            baseUrl = base,
            apiKey = "oc-key",
            model = "glm-5.3-flash",
        )
        val headers = LlmRequestHeaders.forConnection(conn, "conv-42")

        client.chatStreamRaw(
            base,
            "oc-key",
            RawChatRequest(
                modelId = "glm-5.3-flash",
                messages = messages(),
                firstByteTimeoutMs = 5_000L,
                idleTimeoutMs = 5_000L,
                totalTimeoutMs = 5_000L,
                headers = headers,
            ),
        )

        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("ses_conv42", req.getHeader(LlmRequestHeaders.OPENCODE_GO_SESSION))
        assertEquals(1, req.headers.values(LlmRequestHeaders.USER_AGENT).size)
        val body = JSONObject(req.body.readUtf8())
        assertTrue("no body session_id on the OpenCode wire", !body.has("session_id"))
    }

    @Test fun tools_are_sent_when_present() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""))
        val tools = JSONArray().put(JSONObject().put("type", "function"))
        client.chatRaw("https://openrouter.ai/api/v1", "key", "m", messages(), tools).getOrThrow()
        val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals(1, body.getJSONArray("tools").length())
    }

    @Test fun extras_are_merged_into_payload() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""))
        val extras = JSONObject()
            .put("reasoning", JSONObject().put("effort", "minimal").put("exclude", true))
            .put("stream_options", JSONObject().put("include_usage", true))
        client.chatRaw("https://openrouter.ai/api/v1", "key", "m", messages(), null, extras).getOrThrow()
        val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("minimal", body.getJSONObject("reasoning").getString("effort"))
        assertTrue(body.getJSONObject("reasoning").getBoolean("exclude"))
        assertTrue(body.getJSONObject("stream_options").getBoolean("include_usage"))
        // Base fields survive the merge.
        assertEquals("m", body.getString("model"))
        assertEquals(1024, body.getInt("max_tokens"))
    }

    @Test fun without_extras_payload_has_no_provider_fields() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""))
        client.chatRaw("https://openrouter.ai/api/v1", "key", "m", messages(), null).getOrThrow()
        val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertTrue(!body.has("reasoning"))
        assertTrue(!body.has("thinking"))
        assertTrue(!body.has("stream"))
    }

    @Test fun http_error_returns_failure() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(client.chatRaw("https://openrouter.ai/api/v1", "key", "m", messages(), null).isFailure)
    }

    @Test fun malformed_body_returns_failure() = runTest {
        server.enqueue(MockResponse().setBody("not json"))
        assertTrue(client.chatRaw("https://openrouter.ai/api/v1", "key", "m", messages(), null).isFailure)
    }

    @Test
    fun `chatRaw hits custom base url`() = runTest {
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
        client.baseUrlForTest = null
        val base = server.url("/custom/v1").toString().trimEnd('/')
        val result = client.chatRaw(base, "k", "m", JSONArray(), null)
        assertTrue(result.isSuccess)
        assertEquals("/custom/v1/chat/completions", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
    }

    @Test
    fun `http error surfaces as LlmHttpException with code`() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setBody("{}"))
        client.baseUrlForTest = null
        val result = client.chatRaw(server.url("/api/v1").toString().trimEnd('/'), "k", "m", JSONArray(), null)
        val e = result.exceptionOrNull()
        assertTrue(e is LlmHttpException)
        assertEquals(429, (e as LlmHttpException).code)
    }

    @Test
    fun `raw stream error body is bounded before it reaches the caller`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody("x".repeat(10_000)))
        client.baseUrlForTest = null
        var caught: LlmHttpException? = null
        try {
            client.chatStreamRaw(
                server.url("/api/v1").toString().trimEnd('/'),
                "k",
                RawChatRequest(
                    modelId = "m",
                    messages = messages(),
                    firstByteTimeoutMs = 5_000L,
                    idleTimeoutMs = 5_000L,
                    totalTimeoutMs = 5_000L,
                ),
            )
            fail("expected LlmHttpException")
        } catch (error: LlmHttpException) {
            caught = error
        }

        assertEquals(400, caught!!.code)
        val body = caught.body
        assertTrue("the raw error body is read at most 4096 bytes", body != null && body.length <= 4096)
        assertTrue(body!!.startsWith("xxx"))
    }

    @Test
    fun `raw stream captures the upstream provider as string or object`() = runTest {
        client.baseUrlForTest = null
        val base = server.url("/api/v1").toString().trimEnd('/')
        fun request() = RawChatRequest(
            modelId = "m",
            messages = messages(),
            firstByteTimeoutMs = 5_000L,
            idleTimeoutMs = 5_000L,
            totalTimeoutMs = 5_000L,
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"provider\":\"anthropic\",\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
        )
        assertEquals("anthropic", client.chatStreamRaw(base, "k", request()).provider)

        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"provider\":{\"name\":\"openai\"},\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
        )
        assertEquals("openai", client.chatStreamRaw(base, "k", request()).provider)
    }
}
