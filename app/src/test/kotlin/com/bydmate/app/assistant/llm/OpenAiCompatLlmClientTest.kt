package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmWireProtocol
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
import java.util.concurrent.TimeUnit

/** OpenAiCompatLlmClient over MockWebServer: events, metadata scope, budgets, typed errors (Section 4.4). */
@Suppress("LargeClass") // one suite per wire contract, sharing the MockWebServer/resolver wiring
class OpenAiCompatLlmClientTest {

    private fun connection(
        id: String,
        server: MockWebServer,
        model: String = "test-model",
        protocol: LlmWireProtocol = LlmWireProtocol.CHAT_COMPLETIONS,
    ): LlmConnection =
        LlmConnection(
            id = id,
            label = id,
            baseUrl = server.url("/").toString().trimEnd('/'),
            apiKey = "test-key",
            model = model,
            protocol = protocol,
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

    private fun metadataMessage(route: LlmRoute, upstream: String?): LlmMessage.Assistant = LlmMessage.Assistant(
        content = null,
        toolCalls = listOf(LlmToolCall("call_1", "place_details", "{}")),
        metadata = LlmProviderMetadata(
            route = route,
            messageFields = JSONObject().put(
                "reasoning_details",
                org.json.JSONArray().put(JSONObject().put("id", "r1").put("text", "par")),
            ),
            toolCallFields = mapOf(
                "call_1" to JSONObject("""{"extra_content":{"google":{"thought_signature":"sig-gemini"}}}"""),
            ),
            upstream = upstream,
        ),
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
                val fallbackBody = fallbackServer.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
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

            val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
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

            val body = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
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

            val body = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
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
            val firstBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(firstBody.contains("\"tool_choice\":\"none\""))
            assertTrue("openrouter session_id is the conversation id", firstBody.contains("\"session_id\":\"conv-1\""))
            assertTrue("tools array survives tool_choice none", firstBody.contains("get_weather"))

            client.stream(baseRequest(tools = tools, sessionId = "conv-1")).toList()
            val secondBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(secondBody.contains("\"tool_choice\":\"auto\""))
        }
    }

    @Test
    fun `reasoning effort rides in provider extras`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(textChunk("One"), finishChunk()))
            val client = client(resolver(connection("openrouter", server), null))

            client.stream(baseRequest()).toList()

            val body = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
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

    // --- A1 follow-up: wire hardening ----------------------------------------------

    @Test
    fun `openrouter requests omit provider sort latency but keep session id`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(textChunk("Done"), finishChunk()))
            val client = client(resolver(connection("openrouter", server), null))

            client.stream(baseRequest(sessionId = "conv-1")).toList()

            val body = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertFalse("provider.sort must not be sent", body.contains("\"sort\""))
            assertFalse(body.contains("latency"))
            assertTrue("session_id stays the sticky-routing signal", body.contains("\"session_id\":\"conv-1\""))
        }
    }

    @Test
    fun `finish upstream is tagged from the provider field as string or object`() = runBlocking {
        MockWebServer().use { server ->
            val stringChunk =
                """{"provider":"anthropic","choices":[{"delta":{"reasoning_details":[{"id":"r1","text":"par"}],"content":"Done."}}]}"""
            val objectChunk =
                """{"provider":{"name":"openai"},"choices":[{"delta":{"reasoning_details":[{"id":"r2","text":"tial"}],"content":"More."}}]}"""
            server.enqueue(sse(stringChunk, finishChunk()))
            server.enqueue(sse(objectChunk, finishChunk()))
            val client = client(resolver(connection("openrouter", server), null))

            val firstFinish = client.stream(baseRequest()).toList()
                .filterIsInstance<LlmEvent.Finish>().single()
            assertEquals("anthropic", firstFinish.upstream)
            assertEquals("anthropic", firstFinish.metadata!!.upstream)

            val secondFinish = client.stream(baseRequest()).toList()
                .filterIsInstance<LlmEvent.Finish>().single()
            assertEquals("a provider object contributes its name", "openai", secondFinish.upstream)
            assertEquals("openai", secondFinish.metadata!!.upstream)
        }
    }

    @Test
    fun `metadata replay is scoped to the preferred upstream once known`() = runBlocking {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(sse(textChunk("Done"), finishChunk())) }
            val route = LlmRoute("openrouter", "test-model")
            val client = client(resolver(connection("openrouter", server), null))
            fun request(metadataUpstream: String?, preferredUpstream: String?) = baseRequest(
                messages = listOf(
                    metadataMessage(route, metadataUpstream),
                    LlmMessage.Tool("call_1", """{"ok":true,"status":"found"}"""),
                ),
            ).copy(preferredUpstream = preferredUpstream)

            // Round 1 of a turn: no upstream known yet, same-route metadata still replays.
            client.stream(request(metadataUpstream = "anthropic", preferredUpstream = null)).toList()
            assertTrue(
                "null preferred upstream replays same-route metadata",
                server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8().contains("reasoning_details"),
            )
            // A different upstream never receives foreign metadata.
            client.stream(request(metadataUpstream = "openai", preferredUpstream = "anthropic")).toList()
            val foreignBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertFalse("foreign reasoning details are dropped", foreignBody.contains("reasoning_details"))
            assertFalse("foreign thought signatures are dropped", foreignBody.contains("thought_signature"))
            // The same upstream replays verbatim again.
            client.stream(request(metadataUpstream = "anthropic", preferredUpstream = "anthropic")).toList()
            assertTrue(
                "same-upstream metadata replays",
                server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8().contains("reasoning_details"),
            )
        }
    }

    @Test
    fun `preferred route keeps a mid-turn fallback sticky for later rounds`() = runBlocking {
        MockWebServer().use { primaryServer ->
            MockWebServer().use { fallbackServer ->
                primaryServer.enqueue(MockResponse().setResponseCode(500))
                primaryServer.enqueue(MockResponse().setResponseCode(500))
                fallbackServer.enqueue(sse(textChunk("Fallback answer"), finishChunk()))
                fallbackServer.enqueue(sse(textChunk("Sticky answer"), finishChunk()))
                val primary = connection("openrouter", primaryServer, model = "primary-model")
                val fallback = connection("google", fallbackServer, model = "fallback-model")
                val client = client(resolver(primary, fallback))
                val fallbackRoute = LlmRoute("google", "fallback-model")

                val first = client.stream(baseRequest()).toList()
                assertTrue(first.filterIsInstance<LlmEvent.TextDelta>().any { it.text == "Fallback answer" })
                assertEquals(2, primaryServer.requestCount)

                // The next round of the same turn names the fallback route: it starts there
                // instead of retrying the failing primary again.
                val second = client.stream(baseRequest().copy(preferredRoute = fallbackRoute)).toList()
                assertTrue(second.filterIsInstance<LlmEvent.TextDelta>().any { it.text == "Sticky answer" })
                assertEquals("primary is not retried once the turn fell back", 2, primaryServer.requestCount)
                assertEquals(2, fallbackServer.requestCount)
            }
        }
    }

    @Test
    fun `http 400 second rung drops replayed metadata and tool choice`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("bad request"))
            server.enqueue(MockResponse().setResponseCode(400).setBody("still bad"))
            server.enqueue(sse(textChunk("Recovered"), finishChunk()))
            val route = LlmRoute("openrouter", "test-model")
            val client = client(resolver(connection("openrouter", server, model = "test-model"), null))
            val tools = listOf(LlmTool("place_details", "Find places", JSONObject("""{"type":"object","properties":{}}""")))
            val request = baseRequest(
                messages = listOf(
                    metadataMessage(route, upstream = null),
                    LlmMessage.Tool("call_1", """{"ok":true,"status":"found"}"""),
                ),
                tools = tools,
            )

            val events = client.stream(request).toList()

            assertTrue(events.filterIsInstance<LlmEvent.TextDelta>().any { it.text == "Recovered" })
            assertEquals("initial attempt plus two recovery rungs", 3, server.requestCount)
            val firstBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(firstBody.contains("\"effort\":\"low\""))
            assertTrue(firstBody.contains("reasoning_details"))
            assertTrue(firstBody.contains("\"tool_choice\":\"auto\""))
            val secondBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertFalse("rung 1 drops provider extras", secondBody.contains("\"effort\":\"low\""))
            assertTrue("rung 1 still replays metadata", secondBody.contains("reasoning_details"))
            assertTrue("rung 1 still sends tool_choice", secondBody.contains("\"tool_choice\":\"auto\""))
            val thirdBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertFalse("rung 2 drops provider extras", thirdBody.contains("\"effort\":\"low\""))
            assertFalse("rung 2 drops replayed reasoning details", thirdBody.contains("reasoning_details"))
            assertFalse("rung 2 drops thought signatures", thirdBody.contains("thought_signature"))
            assertFalse("rung 2 drops tool_choice", thirdBody.contains("tool_choice"))
            assertTrue("the tools array itself survives rung 2", thirdBody.contains("place_details"))
        }
    }

    @Test
    fun `http 400 first rung success keeps metadata and tool choice`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("bad request"))
            server.enqueue(sse(textChunk("Recovered"), finishChunk()))
            val route = LlmRoute("openrouter", "test-model")
            val client = client(resolver(connection("openrouter", server, model = "test-model"), null))
            val tools = listOf(LlmTool("place_details", "Find places", JSONObject("""{"type":"object","properties":{}}""")))
            val request = baseRequest(
                messages = listOf(
                    metadataMessage(route, upstream = null),
                    LlmMessage.Tool("call_1", """{"ok":true,"status":"found"}"""),
                ),
                tools = tools,
            )

            val events = client.stream(request).toList()

            assertTrue(events.filterIsInstance<LlmEvent.TextDelta>().any { it.text == "Recovered" })
            assertEquals(2, server.requestCount)
            server.takeRequest(5, TimeUnit.SECONDS)!!
            val retryBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertFalse("the plain retry carries no provider extras", retryBody.contains("\"effort\":\"low\""))
            assertTrue("the plain retry still replays metadata", retryBody.contains("reasoning_details"))
            assertTrue(retryBody.contains("\"tool_choice\":\"auto\""))
        }
    }

    @Test
    fun `http 400 without provider extras goes straight to the metadata dropping rung`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("bad request"))
            server.enqueue(sse(textChunk("Recovered"), finishChunk()))
            val route = LlmRoute("custom", "test-model")
            val client = client(resolver(connection("custom", server, model = "test-model"), null))
            val tools = listOf(LlmTool("place_details", "Find places", JSONObject("""{"type":"object","properties":{}}""")))
            val request = baseRequest(
                messages = listOf(
                    metadataMessage(route, upstream = null),
                    LlmMessage.Tool("call_1", """{"ok":true,"status":"found"}"""),
                ),
                tools = tools,
            )

            val events = client.stream(request).toList()

            assertTrue(events.filterIsInstance<LlmEvent.TextDelta>().any { it.text == "Recovered" })
            assertEquals("no extras rung exists to try first", 2, server.requestCount)
            server.takeRequest(5, TimeUnit.SECONDS)!!
            val retryBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertFalse("replayed metadata is dropped", retryBody.contains("reasoning_details"))
            assertFalse("tool_choice is dropped with it", retryBody.contains("tool_choice"))
        }
    }

    @Test
    fun `http 400 after both recovery rungs surfaces the last body redacted`() = runBlocking {
        // D1 angle: when every rung rejects with 400, the terminal typed error carries the
        // LAST response body (the rung-2 verdict), redacted and truncated — the body the
        // eval printout shows. Earlier rungs' bodies must not be the one surfaced.
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("rung1-marker sk-live-secret-111111"))
            server.enqueue(MockResponse().setResponseCode(400).setBody("rung2-marker sk-live-secret-222222"))
            server.enqueue(
                MockResponse().setResponseCode(400)
                    .setBody("final-marker sk-live-secret-333333 Bearer abcdefghij ${"x".repeat(400)}"),
            )
            val route = LlmRoute("openrouter", "test-model")
            val client = client(resolver(connection("openrouter", server, model = "test-model"), null))
            val tools = listOf(LlmTool("place_details", "Find places", JSONObject("""{"type":"object","properties":{}}""")))
            val request = baseRequest(
                messages = listOf(
                    metadataMessage(route, upstream = null),
                    LlmMessage.Tool("call_1", """{"ok":true,"status":"found"}"""),
                ),
                tools = tools,
            )

            var caught: LlmError.Http? = null
            try {
                client.stream(request).toList()
                fail("expected LlmError.Http")
            } catch (error: LlmError.Http) {
                caught = error
            }

            assertEquals("initial attempt plus two recovery rungs", 3, server.requestCount)
            assertEquals(400, caught!!.code)
            val body = caught.body
            assertNotNull("the terminal error carries the last body", body)
            assertTrue("the last rung's body is surfaced", body!!.contains("final-marker"))
            assertFalse("earlier rung bodies are not surfaced", body.contains("rung1-marker"))
            assertFalse("earlier rung bodies are not surfaced", body.contains("rung2-marker"))
            assertFalse("bearer tokens are redacted", body.contains("abcdefghij"))
            assertFalse("api keys are redacted", body.contains("sk-live"))
            assertTrue("the body is truncated to the bound", body.length <= LlmError.Http.MAX_BODY_CHARS)
        }
    }

    @Test
    fun `http error body is redacted and truncated in the typed error`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(401)
                    // Secrets first, padding second: truncation alone cannot remove them,
                    // so only the redaction rules can make these assertions pass.
                    .setBody("sk-live-secret-123456 Bearer abcdefghij ${"x".repeat(400)}"),
            )
            val client = client(resolver(connection("openrouter", server), null))

            var caught: LlmError.Http? = null
            try {
                client.stream(baseRequest()).toList()
                fail("expected LlmError.Http")
            } catch (error: LlmError.Http) {
                caught = error
            }

            assertEquals(401, caught!!.code)
            val body = caught.body
            assertNotNull(body)
            assertFalse("bearer tokens are redacted", body!!.contains("abcdefghij"))
            assertTrue("bearer tokens show the redaction marker", body.contains("<redacted>"))
            assertFalse("api keys are redacted", body.contains("sk-live"))
            assertTrue("the body is truncated to 240 chars", body.length <= LlmError.Http.MAX_BODY_CHARS)
            assertTrue("truncation is marked", body.endsWith("..."))
            assertEquals(1, server.requestCount)
        }
    }

    // --- C3: JSON error bodies keep only the provider's error fields ----------------

    @Test
    fun `json error body keeps message raw and provider name and drops echoed prompt text`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(401).setBody(
                    """{"error":{"message":"bad messages here",""" +
                        """"metadata":{"raw":"provider said no","provider_name":"openrouter-test"}},""" +
                        """"prompt":"ECHOED PROMPT SECRET","detail":"other field"}""",
                ),
            )
            val client = client(resolver(connection("openrouter", server), null))

            var caught: LlmError.Http? = null
            try {
                client.stream(baseRequest()).toList()
                fail("expected LlmError.Http")
            } catch (error: LlmError.Http) {
                caught = error
            }

            val body = caught!!.body
            assertNotNull("a JSON error body yields its error fields", body)
            assertEquals("bad messages here provider said no openrouter-test", body)
            assertFalse("echoed prompt text is dropped", body!!.contains("ECHOED PROMPT"))
            assertFalse("non-error fields are dropped", body.contains("other field"))
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun `json body without an error object yields no body`() {
        // Round-4 decision: JSON without `error` keeps no body at all, so nothing
        // (prompt echo included) leaks into diagnostics.
        assertNull(LlmError.Http(400, body = """{"detail":"only detail","prompt":"echo"}""").body)
        assertNull(LlmError.Http(400, body = """{"error":null,"prompt":"echo"}""").body)
        assertNull(
            LlmError.Http(400, body = """{"error":{"code":400}}""").body,
        )
    }

    @Test
    fun `json null error message never renders as the text null`() {
        val body = LlmError.Http(
            400,
            body = """{"error":{"message":null,"metadata":{"provider_name":"prov-x"}}}""",
        ).body
        assertEquals("prov-x", body)
        assertFalse(body!!.contains("null"))
    }

    @Test
    fun `json string error is kept as is and personal data in the message is masked`() {
        assertEquals("plain failure", LlmError.Http(400, body = """{"error":"plain failure"}""").body)
        val masked = LlmError.Http(
            400,
            body = """{"error":{"message":"call +31205550140 now"}}""",
        ).body
        assertNotNull(masked)
        assertFalse("phone numbers are masked before diagnostics", masked!!.contains("31205550140"))
        assertTrue(masked.contains("<phone>"))
    }

    @Test
    fun `non-json fallback body is masked and capped at 240 chars`() {
        // The non-JSON path keeps the raw text, but the same redaction, masking
        // and 240-char cap apply.
        val body = LlmError.Http(
            400,
            body = "Bearer abcdefghij +31205550140 ${"y".repeat(400)}",
        ).body
        assertNotNull(body)
        assertFalse(body!!.contains("abcdefghij"))
        assertFalse(body.contains("31205550140"))
        assertTrue(body.length <= LlmError.Http.MAX_BODY_CHARS)
        assertTrue(body.endsWith("..."))

        val longMessage = LlmError.Http(
            400,
            body = """{"error":{"message":"${"m".repeat(400)}"}}""",
        ).body
        assertTrue(longMessage!!.length <= LlmError.Http.MAX_BODY_CHARS)
        assertTrue(longMessage.endsWith("..."))
    }

    @Test
    fun `strip policy default strips openrouter routes and keeps google direct`() {
        // Pure policy test: no MockWebServer, the connection is never called.
        val connection = LlmConnection(
            id = "openrouter",
            label = "openrouter",
            baseUrl = "http://localhost/",
            apiKey = "test-key",
            model = "test-model",
        )
        // Built through create() without a stripPolicy: the production default applies.
        val defaultClient = OpenAiCompatLlmClient.create(
            client = OpenRouterClient(OkHttpClient()),
            connections = resolver(connection, null),
            settings = LlmSettingsProvider { "low" },
        )
        fun assistant(route: LlmRoute) = LlmMessage.Assistant(
            content = "hi",
            metadata = LlmProviderMetadata(route = route),
        )

        assertNull(
            "openrouter metadata strips on commit by default",
            defaultClient.stripOnCommit(assistant(LlmRoute("openrouter", "model-a"))).metadata,
        )
        assertNotNull(
            "google direct metadata survives commit by default",
            defaultClient.stripOnCommit(assistant(LlmRoute("google", "gemini-model"))).metadata,
        )
        assertNotNull(
            "custom route metadata survives commit by default",
            defaultClient.stripOnCommit(assistant(LlmRoute("custom", "model-a"))).metadata,
        )
        assertNull(
            "opencode go is a gateway like openrouter: it strips on commit by default",
            defaultClient.stripOnCommit(assistant(LlmRoute("opencode_go", "glm-5.3-flash"))).metadata,
        )
        // The companion values name the same policy explicitly.
        assertTrue(LlmStripPolicy.Default.stripsOnCommit(LlmRoute("openrouter", "model-a")))
        assertTrue(LlmStripPolicy.Default.stripsOnCommit(LlmRoute("opencode_go", "glm-5.3-flash")))
        assertFalse(LlmStripPolicy.Default.stripsOnCommit(LlmRoute("google", "gemini-model")))
        assertFalse(LlmStripPolicy.Default.stripsOnCommit(LlmRoute("custom", "model-a")))
        assertFalse(LlmStripPolicy.Never.stripsOnCommit(LlmRoute("openrouter", "model-a")))
        assertFalse(LlmStripPolicy.Never.stripsOnCommit(LlmRoute("opencode_go", "glm-5.3-flash")))
    }

    // --- OpenCode Go session header (plan A-T) ---------------------------------------

    @Test
    fun `opencode header derives from the conversation id and stays stable across rounds`() = runBlocking {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(sse(textChunk("Ok"), finishChunk())) }
            val client = client(resolver(connection(LlmConnectionResolver.ID_OPENCODE_GO, server), null))

            client.stream(baseRequest(sessionId = "conv-abc-123")).toList()
            client.stream(baseRequest(sessionId = "conv-abc-123")).toList()

            val first = server.takeRequest(5, TimeUnit.SECONDS)!!
            val second = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("ses_convabc123", first.getHeader("x-opencode-session"))
            assertEquals(
                "same conversation, same header across rounds",
                first.getHeader("x-opencode-session"),
                second.getHeader("x-opencode-session"),
            )
            assertTrue(first.getHeader("User-Agent")!!.startsWith("BYDMate/"))
        }
    }

    @Test
    fun `opencode header changes across conversations and body never carries session id`() = runBlocking {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(sse(textChunk("Ok"), finishChunk())) }
            val client = client(resolver(connection(LlmConnectionResolver.ID_OPENCODE_GO, server), null))

            client.stream(baseRequest(sessionId = "conv-one")).toList()
            client.stream(baseRequest(sessionId = "conv-two")).toList()

            val first = server.takeRequest(5, TimeUnit.SECONDS)!!
            val second = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("ses_convone", first.getHeader("x-opencode-session"))
            assertEquals("ses_convtwo", second.getHeader("x-opencode-session"))
            assertFalse(
                "body session_id is OpenRouter-only",
                JSONObject(first.body.readUtf8()).has("session_id"),
            )
            assertFalse(JSONObject(second.body.readUtf8()).has("session_id"))
        }
    }

    @Test
    fun `opencode header stays stable across a retry inside one attempt`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(sse(textChunk("Recovered"), finishChunk()))
            val client = client(resolver(connection(LlmConnectionResolver.ID_OPENCODE_GO, server), null))

            val events = client.stream(baseRequest(sessionId = "conv-retry")).toList()

            assertTrue(events.filterIsInstance<LlmEvent.TextDelta>().any { it.text == "Recovered" })
            assertEquals(2, server.requestCount)
            assertEquals(
                server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("x-opencode-session"),
                server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("x-opencode-session"),
            )
        }
    }

    @Test
    fun `fallback from opencode to openrouter sends the body session id`() = runBlocking {
        MockWebServer().use { primaryServer ->
            MockWebServer().use { fallbackServer ->
                primaryServer.enqueue(MockResponse().setResponseCode(500))
                primaryServer.enqueue(MockResponse().setResponseCode(500))
                fallbackServer.enqueue(sse(textChunk("Fallback answer"), finishChunk()))
                val primary = connection(LlmConnectionResolver.ID_OPENCODE_GO, primaryServer, model = "glm-5.3-flash")
                val fallback = connection(LlmConnectionResolver.ID_OPENROUTER, fallbackServer, model = "or-model")
                val client = client(resolver(primary, fallback))

                val events = client.stream(baseRequest(sessionId = "conv-fallback")).toList()

                assertTrue(events.filterIsInstance<LlmEvent.TextDelta>().any { it.text == "Fallback answer" })
                val primaryReq = primaryServer.takeRequest(5, TimeUnit.SECONDS)!!
                assertEquals("ses_convfallback", primaryReq.getHeader("x-opencode-session"))
                assertFalse(JSONObject(primaryReq.body.readUtf8()).has("session_id"))
                val fallbackReq = fallbackServer.takeRequest(5, TimeUnit.SECONDS)!!
                assertEquals(null, fallbackReq.getHeader("x-opencode-session"))
                assertEquals(
                    "conv-fallback",
                    JSONObject(fallbackReq.body.readUtf8()).getString("session_id"),
                )
            }
        }
    }

    @Test
    fun `opencode requests send usage stream options without reasoning effort`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(sse(textChunk("Done"), finishChunk()))
            val client = client(resolver(connection(LlmConnectionResolver.ID_OPENCODE_GO, server), null))

            client.stream(baseRequest()).toList()

            val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            assertTrue(body.getJSONObject("stream_options").getBoolean("include_usage"))
            assertFalse("no reasoning_effort on the opencode wire", body.has("reasoning_effort"))
            assertFalse("no openrouter reasoning object on the opencode wire", body.has("reasoning"))
            assertFalse("no cache_control on the opencode wire", body.has("cache_control"))
        }
    }

    @Test
    fun `wire provider extras for opencode are stream usage only`() {
        fun conn(id: String) = LlmConnection(id, id, "https://$id/v1", "k", "m")

        val extras = LlmWire.providerExtras(conn(LlmConnectionResolver.ID_OPENCODE_GO), "high", withTools = true)!!

        assertEquals(1, extras.length())
        assertTrue(extras.getJSONObject("stream_options").getBoolean("include_usage"))
        assertFalse(extras.has("reasoning_effort"))
        assertFalse(extras.has("reasoning"))
        // Google keeps its reasoning knob; the boundary is the slot, not the effort setting.
        val google = LlmWire.providerExtras(conn(LlmConnectionResolver.ID_GOOGLE), "high", withTools = true)!!
        assertEquals("high", google.getString("reasoning_effort"))
    }

    // --- OpenCode Go native wires ---------------------------------------------------

    @Test
    fun `responses model streams over the responses endpoint with session headers`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "event: response.output_text.delta\n" +
                            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"Hel\"}\n\n" +
                            "event: response.output_text.delta\n" +
                            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"lo\"}\n\n" +
                            "event: response.completed\n" +
                            "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[],\"usage\":{\"input_tokens\":9,\"output_tokens\":2}}}\n\n",
                    ),
            )
            val conn = connection(
                LlmConnectionResolver.ID_OPENCODE_GO,
                server,
                model = "muse-ember-1.1",
                protocol = LlmWireProtocol.RESPONSES,
            )
            val client = client(resolver(conn, null))

            val events = client.stream(baseRequest(sessionId = "conv-1")).toList()

            assertEquals(listOf("Hel", "lo"), events.filterIsInstance<LlmEvent.TextDelta>().map { it.text })
            val finish = events.filterIsInstance<LlmEvent.Finish>().single()
            assertEquals("stop", finish.finishReason)
            assertEquals(LlmWireProtocol.RESPONSES, finish.route!!.protocol)
            assertEquals("muse-ember-1.1", finish.route.model)
            assertEquals(9, events.filterIsInstance<LlmEvent.Usage>().single().usage.promptTokens)

            val req = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/responses", req.path)
            assertEquals("ses_conv1", req.getHeader("x-opencode-session"))
            assertTrue(req.getHeader("User-Agent")!!.startsWith("BYDMate/"))
            val body = JSONObject(req.body.readUtf8())
            assertEquals("muse-ember-1.1", body.getString("model"))
            assertFalse(body.getBoolean("store"))
            assertTrue(body.getBoolean("stream"))
            assertTrue(body.has("include"))
            assertFalse(body.has("session_id"))
            assertFalse(body.has("temperature"))
        }
    }

    private fun responsesRecoveryRequest(): LlmRequest {
        val tools = listOf(LlmTool("get_weather", "Weather", JSONObject("""{"type":"object","properties":{}}""")))
        val reasoningMetadata = LlmProviderMetadata(
            route = LlmRoute(
                LlmConnectionResolver.ID_OPENCODE_GO,
                "muse-ember-1.1",
                LlmWireProtocol.RESPONSES,
            ),
            messageFields = JSONObject().put(
                ResponsesCodec.KEY_REASONING,
                org.json.JSONArray().put(
                    JSONObject().put("type", "reasoning").put("encrypted_content", "enc-1"),
                ),
            ),
        )
        return baseRequest(
            messages = listOf(
                LlmMessage.Assistant(
                    content = null,
                    toolCalls = listOf(LlmToolCall("call_1", "get_weather", """{"city":"Oslo"}""")),
                    metadata = reasoningMetadata,
                ),
                LlmMessage.Tool("call_1", """{"temp":3}"""),
            ),
            tools = tools,
        )
    }

    @Test
    fun `responses http 400 rungs drop the include then replay metadata and tool choice`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("bad request"))
            server.enqueue(MockResponse().setResponseCode(400).setBody("still bad"))
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "event: response.output_text.delta\n" +
                            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"Recovered\"}\n\n" +
                            "event: response.completed\n" +
                            "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}\n\n",
                    ),
            )
            val conn = connection(
                LlmConnectionResolver.ID_OPENCODE_GO,
                server,
                model = "muse-ember-1.1",
                protocol = LlmWireProtocol.RESPONSES,
            )
            val client = client(resolver(conn, null))
            val request = responsesRecoveryRequest()

            val events = client.stream(request).toList()

            assertTrue(events.filterIsInstance<LlmEvent.TextDelta>().any { it.text == "Recovered" })
            assertEquals("initial attempt plus two recovery rungs", 3, server.requestCount)
            val firstBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(firstBody.contains("reasoning.encrypted_content"))
            assertTrue(firstBody.contains("enc-1"))
            assertTrue(firstBody.contains("\"tool_choice\":\"auto\""))
            val secondBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertFalse("plain rung drops the include", secondBody.contains("reasoning.encrypted_content"))
            assertTrue("plain rung still replays reasoning", secondBody.contains("enc-1"))
            assertTrue(secondBody.contains("\"tool_choice\":\"auto\""))
            val thirdBody = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
            assertFalse(thirdBody.contains("enc-1"))
            assertFalse(thirdBody.contains("tool_choice"))
            assertTrue("the tools array itself survives", thirdBody.contains("get_weather"))
        }
    }

    @Test
    fun `messages model streams over the messages endpoint`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "event: message_start\n" +
                            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":12}}}\n\n" +
                            "event: content_block_start\n" +
                            "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
                            "event: content_block_delta\n" +
                            "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Done\"}}\n\n" +
                            "event: message_delta\n" +
                            "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}\n\n" +
                            "event: message_stop\n" +
                            "data: {\"type\":\"message_stop\"}\n\n",
                    ),
            )
            val conn = connection(
                LlmConnectionResolver.ID_OPENCODE_GO,
                server,
                model = "claude-haiku-5-5",
                protocol = LlmWireProtocol.MESSAGES,
            )
            val client = client(resolver(conn, null))

            val events = client.stream(baseRequest()).toList()

            assertEquals(listOf("Done"), events.filterIsInstance<LlmEvent.TextDelta>().map { it.text })
            val finish = events.filterIsInstance<LlmEvent.Finish>().single()
            assertEquals("stop", finish.finishReason)
            assertEquals(LlmWireProtocol.MESSAGES, finish.route!!.protocol)
            assertEquals(12, events.filterIsInstance<LlmEvent.Usage>().single().usage.promptTokens)

            val req = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/messages", req.path)
            val body = JSONObject(req.body.readUtf8())
            assertEquals("claude-haiku-5-5", body.getString("model"))
            assertEquals(1024, body.getInt("max_tokens"))
            assertTrue(body.getBoolean("stream"))
        }
    }

    @Test
    fun `gemini model streams over the generate content endpoint with thought parts hidden`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"secret\"},{\"text\":\"Hel\"}]}}]}\n\n" +
                            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"get_weather\",\"args\":{\"city\":\"Oslo\"}}}]}}]}\n\n" +
                            "data: {\"candidates\":[{\"content\":{\"parts\":[]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":8,\"candidatesTokenCount\":4}}\n\n",
                    ),
            )
            val conn = connection(
                LlmConnectionResolver.ID_OPENCODE_GO,
                server,
                model = "gemini-4-argon",
                protocol = LlmWireProtocol.GENERATE_CONTENT,
            )
            val client = client(resolver(conn, null))

            val events = client.stream(baseRequest()).toList()

            assertEquals(
                listOf("Hel"),
                events.filterIsInstance<LlmEvent.TextDelta>().map { it.text },
            )
            val calls = events.filterIsInstance<LlmEvent.ToolCallsComplete>().single().toolCalls
            assertEquals(listOf("call_g0"), calls.map { it.id })
            val finish = events.filterIsInstance<LlmEvent.Finish>().single()
            assertEquals("stop", finish.finishReason)
            assertEquals(LlmWireProtocol.GENERATE_CONTENT, finish.route!!.protocol)
            val parts = finish.metadata!!.messageFields!!.getJSONArray(GeminiCodec.KEY_PARTS)
            assertEquals(3, parts.length())

            val req = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/models/gemini-4-argon:streamGenerateContent?alt=sse", req.path)
            val body = JSONObject(req.body.readUtf8())
            assertTrue(body.getJSONObject("generationConfig").has("maxOutputTokens"))
            assertFalse(body.has("model"))
        }
    }
}
