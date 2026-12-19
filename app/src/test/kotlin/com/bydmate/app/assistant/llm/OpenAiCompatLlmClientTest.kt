package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.data.remote.OpenRouterClient
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** OpenAiCompatLlmClient over MockWebServer: events, metadata scope, budgets, typed errors (Section 4.4). */
class OpenAiCompatLlmClientTest {

    private fun connection(id: String, server: MockWebServer, model: String = "test-model"): LlmConnection =
        LlmConnection(
            id = id,
            label = id,
            baseUrl = server.url("/").toString().trimEnd('/'),
            apiKey = "test-key",
            model = model,
        )

    private fun resolver(primary: LlmConnection?, fallback: LlmConnection?): LlmConnectionResolver {
        val resolver = mockk<LlmConnectionResolver>()
        coEvery { resolver.primary() } returns primary
        coEvery { resolver.fallback() } returns fallback
        return resolver
    }

    private fun client(
        connections: LlmConnectionResolver,
        stripPolicy: LlmStripPolicy = LlmStripPolicy.Never,
    ): OpenAiCompatLlmClient = OpenAiCompatLlmClient.create(
        client = OpenRouterClient(OkHttpClient()),
        connections = connections,
        settings = LlmSettingsProvider { "low" },
        stripPolicy = stripPolicy,
        budgets = LlmBudgets(),
    )

    private fun sse(vararg chunks: String): MockResponse =
        MockResponse()
            .setHeader("Content-Type", "text/event-stream")
            .setBody(chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n")

    private fun textChunk(text: String): String =
        """{"choices":[{"delta":{"content":"$text"}}]}"""

    private fun finishChunk(reason: String = "stop", usage: Boolean = false): String =
        if (usage) {
            """{"choices":[{"delta":{},"finish_reason":"$reason"}],"usage":{"prompt_tokens":10,"completion_tokens":3,"prompt_tokens_details":{"cached_tokens":4}}}"""
        } else {
            """{"choices":[{"delta":{},"finish_reason":"$reason"}]}"""
        }

    private fun baseRequest(
        messages: List<LlmMessage> = listOf(LlmMessage.User("hi")),
        tools: List<LlmTool> = emptyList(),
        toolChoice: LlmToolChoice = LlmToolChoice.Auto,
        sessionId: String? = null,
    ): LlmRequest = LlmRequest(
        messages = messages,
        tools = tools,
        toolChoice = toolChoice,
        sessionId = sessionId,
    )

    @Test
    fun `text deltas usage and finish arrive in order`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(textChunk("Hel"), textChunk("lo"), finishChunk(usage = true)))
            val client = client(resolver(connection("openrouter", server), null))

            val events = client.stream(baseRequest()).toList()

            assertEquals(
                listOf("TextDelta", "TextDelta", "Usage", "Finish"),
                events.map { it::class.simpleName },
            )
            assertEquals("Hel", (events[0] as LlmEvent.TextDelta).text)
            assertEquals("lo", (events[1] as LlmEvent.TextDelta).text)
            val usage = (events[2] as LlmEvent.Usage).usage
            assertEquals(10, usage.promptTokens)
            assertEquals(3, usage.completionTokens)
            assertEquals("cached tokens come from prompt_tokens_details", 4, usage.cachedTokens)
            assertEquals("stop", (events[3] as LlmEvent.Finish).finishReason)
        }
    }

    @Test
    fun `parallel tool calls keep the gemini signature on the first call only as sent`() = runBlocking {
        MockWebServer().use { server ->
            val first = """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"place_details","arguments":"{}"},"extra_content":{"google":{"thought_signature":"sig-one"}}}]}}]}"""
            val second = """{"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_2","type":"function","function":{"name":"get_weather","arguments":"{}"}}]}}]}"""
            server.enqueue(sse(first, second, finishChunk(reason = "tool_calls")))
            val client = client(resolver(connection("openrouter", server), null))
            val tools = listOf(LlmTool("place_details", "Find places", JSONObject("""{"type":"object","properties":{}}""")))

            val events = client.stream(baseRequest(tools = tools)).toList()

            val completed = events.filterIsInstance<LlmEvent.ToolCallsComplete>().single()
            assertEquals(listOf("call_1", "call_2"), completed.toolCalls.map { it.id })
            val finish = events.filterIsInstance<LlmEvent.Finish>().single()
            val metadata = finish.metadata!!
            assertTrue(metadata.toolCallFields.containsKey("call_1"))
            assertFalse(
                "only the first parallel call carries a signature",
                metadata.toolCallFields.containsKey("call_2"),
            )
            val signature = metadata.toolCallFields.getValue("call_1")
                .getJSONObject("extra_content").getJSONObject("google").getString("thought_signature")
            assertEquals("sig-one", signature)
        }
    }

    @Test
    fun `openrouter reasoning details pieces concatenate in order`() = runBlocking {
        MockWebServer().use { server ->
            val first = """{"choices":[{"delta":{"reasoning_details":[{"id":"r1","text":"par"}]}}]}"""
            val second = """{"choices":[{"delta":{"reasoning_details":[{"id":"r2","text":"tial"}],"content":"Done."}}]}"""
            server.enqueue(sse(first, second, finishChunk()))
            val client = client(resolver(connection("openrouter", server), null))

            val events = client.stream(baseRequest()).toList()

            val finish = events.filterIsInstance<LlmEvent.Finish>().single()
            val details = finish.metadata!!.messageFields!!.getJSONArray("reasoning_details")
            assertEquals(2, details.length())
            assertEquals("par", details.getJSONObject(0).getString("text"))
            assertEquals("tial", details.getJSONObject(1).getString("text"))
        }
    }

    @Test
    fun `fallback omits foreign provider metadata`() = runBlocking {
        MockWebServer().use { primaryServer ->
            MockWebServer().use { fallbackServer ->
                primaryServer.enqueue(MockResponse().setResponseCode(500))
                primaryServer.enqueue(MockResponse().setResponseCode(500))
                fallbackServer.enqueue(sse(textChunk("Fallback answer"), finishChunk()))
                val primary = connection("openrouter", primaryServer, model = "primary-model")
                val fallback = connection("google", fallbackServer, model = "fallback-model")
                val client = client(resolver(primary, fallback))
                val foreignRoute = LlmRoute("openrouter", "primary-model")
                val metadata = LlmProviderMetadata(
                    route = foreignRoute,
                    messageFields = JSONObject().put("reasoning_details", org.json.JSONArray()),
                    toolCallFields = mapOf(
                        "call_1" to JSONObject("""{"extra_content":{"google":{"thought_signature":"sig"}}}"""),
                    ),
                )
                val request = baseRequest(
                    messages = listOf(
                        LlmMessage.Assistant(
                            content = null,
                            toolCalls = listOf(LlmToolCall("call_1", "place_details", "{}")),
                            metadata = metadata,
                        ),
                        LlmMessage.Tool("call_1", """{"ok":true}"""),
                    ),
                )

                val events = client.stream(request).toList()

                assertTrue(events.filterIsInstance<LlmEvent.TextDelta>().any { it.text == "Fallback answer" })
                val fallbackBody = fallbackServer.takeRequest().body.readUtf8()
                assertFalse("fallback must not replay foreign thought signatures", fallbackBody.contains("thought_signature"))
                assertFalse("fallback must not replay foreign reasoning details", fallbackBody.contains("reasoning_details"))
                assertTrue(fallbackBody.contains("fallback-model"))
            }
        }
    }

    @Test
    fun `same route metadata replays verbatim on the follow-up request`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(textChunk("Done"), finishChunk()))
            val client = client(resolver(connection("openrouter", server, model = "model-a"), null))
            val route = LlmRoute("openrouter", "model-a")
            val metadata = LlmProviderMetadata(
                route = route,
                messageFields = JSONObject().put(
                    "reasoning_details",
                    org.json.JSONArray().put(
                        JSONObject().put("id", "r1").put("type", "reasoning.text").put("text", "par").put("index", 0),
                    ),
                ),
                toolCallFields = mapOf(
                    "call_1" to JSONObject("""{"extra_content":{"google":{"thought_signature":"sig-gemini"}}}"""),
                ),
            )
            val request = baseRequest(
                messages = listOf(
                    LlmMessage.Assistant(
                        content = null,
                        toolCalls = listOf(
                            LlmToolCall("call_1", "place_details", "{}"),
                            LlmToolCall("call_2", "get_weather", "{}"),
                        ),
                        metadata = metadata,
                    ),
                    LlmMessage.Tool("call_1", """{"ok":true,"status":"found"}"""),
                    LlmMessage.Tool("call_2", """{"ok":true,"status":"found"}"""),
                ),
            )

            client.stream(request).toList()

            val body = JSONObject(server.takeRequest().body.readUtf8())
            val messages = body.getJSONArray("messages")
            val assistant = messages.getJSONObject(0)
            assertEquals("assistant", assistant.getString("role"))
            val calls = assistant.getJSONArray("tool_calls")
            assertEquals(
                "sig-gemini",
                calls.getJSONObject(0).getJSONObject("extra_content")
                    .getJSONObject("google").getString("thought_signature"),
            )
            assertFalse(
                "only the first parallel call carries a signature",
                calls.getJSONObject(1).has("extra_content"),
            )
            val details = assistant.getJSONArray("reasoning_details")
            assertEquals(1, details.length())
            assertEquals("par", details.getJSONObject(0).getString("text"))
            assertEquals("tool", messages.getJSONObject(1).getString("role"))
            assertEquals("call_1", messages.getJSONObject(1).getString("tool_call_id"))
            assertEquals("tool", messages.getJSONObject(2).getString("role"))
            assertEquals("call_2", messages.getJSONObject(2).getString("tool_call_id"))
        }
    }

    @Test
    fun `same connection with a different model omits foreign metadata`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(textChunk("Done"), finishChunk()))
            val client = client(resolver(connection("openrouter", server, model = "model-b"), null))
            val metadata = LlmProviderMetadata(
                route = LlmRoute("openrouter", "model-a"),
                messageFields = JSONObject().put("reasoning_details", org.json.JSONArray()),
                toolCallFields = mapOf(
                    "call_1" to JSONObject("""{"extra_content":{"google":{"thought_signature":"sig-gemini"}}}"""),
                ),
            )
            val request = baseRequest(
                messages = listOf(
                    LlmMessage.Assistant(
                        content = null,
                        toolCalls = listOf(LlmToolCall("call_1", "place_details", "{}")),
                        metadata = metadata,
                    ),
                    LlmMessage.Tool("call_1", """{"ok":true}"""),
                ),
            )

            client.stream(request).toList()

            val body = server.takeRequest().body.readUtf8()
            assertFalse("signature is scoped to connection and model", body.contains("thought_signature"))
            assertFalse("reasoning details are scoped to connection and model", body.contains("reasoning_details"))
        }
    }

    @Test
    fun `google requests carry reasoning effort without session id`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(textChunk("Done"), finishChunk()))
            val client = client(resolver(connection("google", server), null))
            val tools = listOf(LlmTool("get_weather", "Weather", JSONObject("""{"type":"object","properties":{}}""")))
            val request = baseRequest(tools = tools, sessionId = "conv-1")

            client.stream(request).toList()

            val body = server.takeRequest().body.readUtf8()
            assertTrue("google reasoning_effort from settings", body.contains("\"reasoning_effort\":\"low\""))
            assertFalse("session_id is openrouter-only sticky routing", body.contains("session_id"))
            assertFalse("google has no reasoning object", body.contains("\"reasoning\":{"))
            assertTrue("tool_choice still rides on google", body.contains("\"tool_choice\":\"auto\""))
        }
    }

    @Test
    fun `tool choice none and session id ride on openrouter requests only`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(textChunk("One"), finishChunk()))
            server.enqueue(sse(textChunk("Two"), finishChunk()))
            val openRouter = connection("openrouter", server)
            val client = client(resolver(openRouter, null))
            val tools = listOf(LlmTool("get_weather", "Weather", JSONObject("""{"type":"object","properties":{}}""")))

            client.stream(
                baseRequest(tools = tools, toolChoice = LlmToolChoice.None, sessionId = "conv-1"),
            ).toList()
            val firstBody = server.takeRequest().body.readUtf8()
            assertTrue(firstBody.contains("\"tool_choice\":\"none\""))
            assertTrue("openrouter session_id is the conversation id", firstBody.contains("\"session_id\":\"conv-1\""))
            assertTrue("tools array survives tool_choice none", firstBody.contains("get_weather"))

            client.stream(baseRequest(tools = tools, sessionId = "conv-1")).toList()
            val secondBody = server.takeRequest().body.readUtf8()
            assertTrue(secondBody.contains("\"tool_choice\":\"auto\""))
        }
    }

    @Test
    fun `reasoning effort rides in provider extras`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(textChunk("One"), finishChunk()))
            val client = client(resolver(connection("openrouter", server), null))

            client.stream(baseRequest()).toList()

            val body = server.takeRequest().body.readUtf8()
            assertTrue(body.contains("\"reasoning\""))
            assertTrue(body.contains("\"effort\":\"low\""))
        }
    }

    @Test
    fun `http errors are typed and non retryable codes do not retry`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            val client = client(resolver(connection("openrouter", server), null))

            var caught: LlmError.Http? = null
            try {
                client.stream(baseRequest()).toList()
                fail("expected LlmError.Http")
            } catch (error: LlmError.Http) {
                caught = error
            }
            assertEquals(401, caught!!.code)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun `empty completion retries once then surfaces Empty`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(finishChunk()))
            server.enqueue(sse(finishChunk()))
            val client = client(resolver(connection("openrouter", server), null))

            var caught: LlmError.Empty? = null
            try {
                client.stream(baseRequest()).toList()
                fail("expected LlmError.Empty")
            } catch (error: LlmError.Empty) {
                caught = error
            }
            assertNotNull(caught)
            assertEquals("one silent retry for an empty completion", 2, server.requestCount)
        }
    }

    @Test
    fun `missing primary connection is Refused`() = runBlocking {
        MockWebServer().use { server ->
            val client = client(resolver(null, null))
            var caught: LlmError.Refused? = null
            try {
                client.stream(baseRequest()).toList()
                fail("expected LlmError.Refused")
            } catch (error: LlmError.Refused) {
                caught = error
            }
            assertNotNull(caught)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `server error retries the primary once before succeeding`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(sse(textChunk("Recovered"), finishChunk()))
            val client = client(resolver(connection("openrouter", server), null))

            val events = client.stream(baseRequest()).toList()

            assertTrue(events.filterIsInstance<LlmEvent.TextDelta>().any { it.text == "Recovered" })
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun `strip on commit only strips flagged routes`() {
        MockWebServer().use { server ->
            val route = LlmRoute("google", "gemini-3.5-flash-lite")
            val message = LlmMessage.Assistant(
                content = "hi",
                metadata = LlmProviderMetadata(route = route),
            )
            val stripping = client(
                resolver(connection("google", server), null),
                stripPolicy = LlmStripPolicy { candidate -> candidate.connectionId == "google" },
            )
            assertNull(stripping.stripOnCommit(message).metadata)

            val keeping = client(resolver(connection("google", server), null))
            assertNotNull(keeping.stripOnCommit(message).metadata)
        }
    }

    @Test
    fun `budgets default to the section budgets`() {
        val budgets = AssistantBudgets.llmBudgets()
        assertEquals(8_000L, budgets.firstByteTimeoutMs)
        assertEquals(10_000L, budgets.idleTimeoutMs)
        assertEquals(20_000L, budgets.totalTimeoutMs)
        assertEquals(6_000L, budgets.retryWindowMs)
        assertEquals(12_000L, budgets.fallbackWindowMs)
    }
}
