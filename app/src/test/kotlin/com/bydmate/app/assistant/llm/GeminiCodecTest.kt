package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmWireProtocol
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Gemini generate-content codec: request shaping, parts replay, SSE assembly and usage. */
class GeminiCodecTest {

    private val route = LlmRoute(
        LlmConnectionResolver.ID_OPENCODE_GO,
        "gemini-4-argon",
        LlmWireProtocol.GENERATE_CONTENT,
    )

    private fun conn(model: String = "gemini-4-argon") = LlmConnection(
        id = LlmConnectionResolver.ID_OPENCODE_GO,
        label = "OpenCode Go",
        baseUrl = LlmConnectionResolver.OPENCODE_GO_GEMINI_BASE_URL,
        apiKey = "oc-key",
        model = model,
        protocol = LlmWireProtocol.GENERATE_CONTENT,
    )

    private fun tool(name: String = "get_weather") = LlmTool(
        name = name,
        description = "Weather lookup",
        parameters = JSONObject("""{"type":"object","properties":{"city":{"type":"string"}}}"""),
    )

    @Suppress("LongParameterList") // test factory with one override per scenario
    private fun input(
        messages: List<LlmMessage>,
        tools: List<LlmTool> = emptyList(),
        toolChoice: LlmToolChoice = LlmToolChoice.Auto,
        options: WireAttemptOptions = WireAttemptOptions(),
        route: LlmRoute = this.route,
        preferredUpstream: String? = null,
    ) = WireRoundInput(
        conn = conn(route.model),
        request = LlmRequest(
            messages = messages,
            tools = tools,
            toolChoice = toolChoice,
            preferredUpstream = preferredUpstream,
        ),
        route = route,
        effort = "low",
        options = options,
    )

    @Test
    fun `payload carries system instruction declarations tool config and generation config`() {
        val messages = listOf(
            LlmMessage.System("Be brief."),
            LlmMessage.User("Weather?"),
            LlmMessage.Assistant(
                content = null,
                toolCalls = listOf(LlmToolCall("real-1", "get_weather", """{"city":"Oslo"}""")),
            ),
            LlmMessage.Tool("real-1", """{"temp":3}"""),
        )

        val payload = GeminiCodec.payload(input(messages, tools = listOf(tool())), stream = true)

        assertEquals(
            "models/gemini-4-argon:streamGenerateContent?alt=sse",
            GeminiCodec.path(conn(), "gemini-4-argon", stream = true),
        )
        assertEquals(
            "models/gemini-4-argon:generateContent",
            GeminiCodec.path(conn(), "gemini-4-argon", stream = false),
        )
        assertEquals(
            "Be brief.",
            payload.getJSONObject("systemInstruction").getJSONArray("parts")
                .getJSONObject(0).getString("text"),
        )
        val declarations = payload.getJSONArray("tools").getJSONObject(0)
            .getJSONArray("functionDeclarations")
        assertEquals("get_weather", declarations.getJSONObject(0).getString("name"))
        assertTrue(declarations.getJSONObject(0).getJSONObject("parameters").getJSONObject("properties").has("city"))
        assertEquals(
            "AUTO",
            payload.getJSONObject("toolConfig").getJSONObject("functionCallingConfig").getString("mode"),
        )
        val generation = payload.getJSONObject("generationConfig")
        assertEquals(0.2, generation.getDouble("temperature"), 0.0001)
        assertEquals(2048, generation.getInt("maxOutputTokens"))

        val contents = payload.getJSONArray("contents")
        assertEquals(3, contents.length())
        assertEquals("Weather?", contents.getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
        val call = contents.getJSONObject(1).getJSONArray("parts").getJSONObject(0).getJSONObject("functionCall")
        assertEquals("real-1", call.getString("id"))
        assertEquals("Oslo", call.getJSONObject("args").getString("city"))
        val response = contents.getJSONObject(2).getJSONArray("parts").getJSONObject(0)
            .getJSONObject("functionResponse")
        assertEquals("get_weather", response.getString("name"))
        assertEquals("real-1", response.getString("id"))
        assertEquals(3, response.getJSONObject("response").getInt("temp"))
        assertFalse(GeminiCodec.hasExtras(conn(), "low", withTools = true))
    }

    @Test
    fun `tool config mode follows the choice and the drop rung omits it`() {
        val messages = listOf(
            LlmMessage.Assistant(
                content = null,
                toolCalls = listOf(LlmToolCall("real-1", "get_weather", """{"city":"Oslo"}""")),
            ),
            LlmMessage.Tool("real-1", """{"temp":3}"""),
        )

        val none = GeminiCodec.payload(
            input(messages, tools = listOf(tool()), toolChoice = LlmToolChoice.None),
            stream = true,
        )
        assertEquals(
            "NONE",
            none.getJSONObject("toolConfig").getJSONObject("functionCallingConfig").getString("mode"),
        )

        val dropped = GeminiCodec.payload(
            input(messages, tools = listOf(tool()), options = WireAttemptOptions(toolChoice = false)),
            stream = true,
        )
        assertFalse(dropped.has("toolConfig"))
        assertTrue(dropped.has("tools"))
    }

    @Test
    fun `same role turns merge and blank users skip to a minimal fallback`() {
        val merged = GeminiCodec.payload(
            input(listOf(LlmMessage.User(" "), LlmMessage.User("hi"), LlmMessage.User("there"))),
            stream = true,
        )
        val contents = merged.getJSONArray("contents")
        assertEquals(1, contents.length())
        val parts = contents.getJSONObject(0).getJSONArray("parts")
        assertEquals(2, parts.length())
        assertEquals("hi", parts.getJSONObject(0).getString("text"))
        assertEquals("there", parts.getJSONObject(1).getString("text"))
        assertFalse(merged.has("systemInstruction"))

        val blank = GeminiCodec.payload(input(listOf(LlmMessage.User("  "))), stream = true)
        val blankContents = blank.getJSONArray("contents")
        assertEquals(1, blankContents.length())
        assertEquals(
            " ",
            blankContents.getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"),
        )
    }

    @Test
    fun `stored parts replay verbatim including the thought signature and pair with the tool result`() {
        val storedParts = JSONArray()
            .put(
                JSONObject()
                    .put("thought", true)
                    .put("text", "planning")
                    .put("thoughtSignature", "sig-1"),
            )
            .put(
                JSONObject().put(
                    "functionCall",
                    JSONObject()
                        .put("id", "real-1")
                        .put("name", "get_weather")
                        .put("args", JSONObject().put("city", "Oslo")),
                ),
            )
        val assistant = LlmMessage.Assistant(
            content = null,
            toolCalls = listOf(LlmToolCall("real-1", "get_weather", """{"city":"Oslo"}""")),
            metadata = LlmProviderMetadata(
                route = route,
                messageFields = JSONObject().put(GeminiCodec.KEY_PARTS, storedParts),
            ),
        )

        val payload = GeminiCodec.payload(
            input(listOf(assistant, LlmMessage.Tool("real-1", "sunny"))),
            stream = true,
        )

        val modelParts = payload.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals(2, modelParts.length())
        assertTrue(modelParts.getJSONObject(0).getBoolean("thought"))
        assertEquals("sig-1", modelParts.getJSONObject(0).getString("thoughtSignature"))
        assertEquals("planning", modelParts.getJSONObject(0).getString("text"))
        assertEquals("real-1", modelParts.getJSONObject(1).getJSONObject("functionCall").getString("id"))

        val response = payload.getJSONArray("contents").getJSONObject(1).getJSONArray("parts")
            .getJSONObject(0).getJSONObject("functionResponse")
        assertEquals("get_weather", response.getString("name"))
        assertEquals("real-1", response.getString("id"))
        assertEquals(
            "non-object tool output wraps as a result object",
            "sunny",
            response.getJSONObject("response").getString("result"),
        )
    }

    @Test
    fun `stored parts are withheld on a foreign route upstream or dropped replay and rebuilt instead`() {
        val storedParts = JSONArray()
            .put(
                JSONObject()
                    .put("thought", true)
                    .put("text", "planning")
                    .put("thoughtSignature", "sig-1"),
            )
            .put(
                JSONObject().put(
                    "functionCall",
                    JSONObject()
                        .put("id", "real-1")
                        .put("name", "get_weather")
                        .put("args", JSONObject().put("city", "Oslo")),
                ),
            )
        val assistant = LlmMessage.Assistant(
            content = null,
            toolCalls = listOf(LlmToolCall("real-1", "get_weather", """{"city":"Oslo"}""")),
            metadata = LlmProviderMetadata(
                route = route,
                messageFields = JSONObject().put(GeminiCodec.KEY_PARTS, storedParts),
                upstream = "up-a",
            ),
        )
        val history = listOf(assistant, LlmMessage.Tool("real-1", "sunny"))

        fun rebuiltParts(payload: JSONObject): JSONArray =
            payload.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")

        // Foreign route: the stored thought parts must not leak; the turn is rebuilt from calls.
        val foreignRoute = rebuiltParts(
            GeminiCodec.payload(input(history, route = route.copy(model = "other-model")), stream = true),
        )
        assertEquals(1, foreignRoute.length())
        assertFalse(foreignRoute.getJSONObject(0).has("thoughtSignature"))
        assertFalse(foreignRoute.getJSONObject(0).has("thought"))
        assertEquals(
            "real-1",
            foreignRoute.getJSONObject(0).getJSONObject("functionCall").getString("id"),
        )

        // Same route but a different upstream than the one that produced the parts.
        val foreignUpstream = rebuiltParts(
            GeminiCodec.payload(input(history, preferredUpstream = "up-b"), stream = true),
        )
        assertEquals(1, foreignUpstream.length())
        assertFalse(foreignUpstream.getJSONObject(0).has("thoughtSignature"))

        // Replay switch off (the second HTTP 400 rung): rebuilt parts again.
        val dropped = rebuiltParts(
            GeminiCodec.payload(
                input(history, options = WireAttemptOptions(replayMetadata = false)),
                stream = true,
            ),
        )
        assertEquals(1, dropped.length())
        assertFalse(dropped.getJSONObject(0).has("thoughtSignature"))
    }

    @Test
    fun `synthetic call ids are omitted from the function call and from the function response`() {
        val rebuilt = GeminiCodec.payload(
            input(
                listOf(
                    LlmMessage.Assistant(
                        content = null,
                        toolCalls = listOf(LlmToolCall("call_g0", "get_weather", """{"city":"Oslo"}""")),
                    ),
                    LlmMessage.Tool("call_g0", """{"temp":3}"""),
                ),
            ),
            stream = true,
        )
        val rebuiltCall = rebuilt.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            .getJSONObject(0).getJSONObject("functionCall")
        assertFalse(rebuiltCall.has("id"))
        val rebuiltResponse = rebuilt.getJSONArray("contents").getJSONObject(1).getJSONArray("parts")
            .getJSONObject(0).getJSONObject("functionResponse")
        assertEquals("get_weather", rebuiltResponse.getString("name"))
        assertFalse(rebuiltResponse.has("id"))
        assertEquals(3, rebuiltResponse.getJSONObject("response").getInt("temp"))

        // Stored parts without functionCall.id pair back through the synthetic id on the call.
        val storedParts = JSONArray().put(
            JSONObject().put(
                "functionCall",
                JSONObject().put("name", "get_weather").put("args", JSONObject()),
            ),
        )
        val stored = GeminiCodec.payload(
            input(
                listOf(
                    LlmMessage.Assistant(
                        content = null,
                        toolCalls = listOf(LlmToolCall("call_g0", "get_weather", "{}")),
                        metadata = LlmProviderMetadata(
                            route = route,
                            messageFields = JSONObject().put(GeminiCodec.KEY_PARTS, storedParts),
                        ),
                    ),
                    LlmMessage.Tool("call_g0", """{"temp":3}"""),
                ),
            ),
            stream = true,
        )
        val storedResponse = stored.getJSONArray("contents").getJSONObject(1).getJSONArray("parts")
            .getJSONObject(0).getJSONObject("functionResponse")
        assertEquals("get_weather", storedResponse.getString("name"))
        assertFalse(storedResponse.has("id"))
    }

    @Test
    fun `text streams while thought parts stay hidden but ride in the raw parts metadata`() = runTest {
        val sink = GeminiCodec.streamSink(route)
        val deltas = mutableListOf<String>()
        sink.onSseEvent(
            null,
            """{"candidates":[{"content":{"parts":[{"thought":true,"text":"secret","thoughtSignature":"sig"},{"text":"Hel"}]}}]}""",
        ) { deltas += it }
        sink.onSseEvent(
            null,
            """{"candidates":[{"content":{"parts":[{"text":"lo"},{"functionCall":{"name":"get_weather","args":{"city":"Oslo"}}}]}}]}""",
        ) { deltas += it }
        sink.onSseEvent(
            null,
            """{"candidates":[{"content":{"parts":[]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":9,"candidatesTokenCount":4,"thoughtsTokenCount":2,"cachedContentTokenCount":1}}""",
        ) { deltas += it }

        assertEquals(listOf("Hel", "lo"), deltas)
        assertTrue(sink.isTerminal())
        val result = sink.result()
        assertEquals("Hello", result.content)
        assertEquals("stop", result.finishReason)
        assertEquals(listOf("call_g0"), result.toolCalls.map { it.id })
        assertTrue(result.toolCalls[0].arguments.contains("Oslo"))
        assertEquals(9, result.usage!!.promptTokens)
        assertEquals(6, result.usage.completionTokens)
        assertEquals(1, result.usage.cachedTokens)
        val parts = result.metadata!!.messageFields!!.getJSONArray(GeminiCodec.KEY_PARTS)
        assertEquals(4, parts.length())
        assertEquals("sig", parts.getJSONObject(0).getString("thoughtSignature"))
        assertTrue(parts.getJSONObject(0).getBoolean("thought"))
    }

    @Test
    fun `finish reason and usage split across frames still close the round`() = runTest {
        val sink = GeminiCodec.streamSink(route)
        sink.onSseEvent(
            null,
            """{"candidates":[{"content":{"parts":[{"text":"partial"}]},"finishReason":"MAX_TOKENS"}]}""",
        ) {}
        assertFalse("no early stop before the trailing usage frame", sink.isTerminal())
        sink.onSseEvent(
            null,
            """{"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":7}}""",
        ) {}

        val result = sink.result()
        assertEquals("partial", result.content)
        assertEquals("length", result.finishReason)
        assertEquals(5, result.usage!!.promptTokens)
        assertEquals(7, result.usage.completionTokens)
    }

    @Test
    fun `parallel calls keep real ids and the synthetic counter only advances on missing ids`() = runTest {
        val sink = GeminiCodec.streamSink(route)
        sink.onSseEvent(
            null,
            """{"candidates":[{"content":{"parts":[{"functionCall":{"id":"a","name":"first"}},{"functionCall":{"name":"second"}},{"functionCall":{"id":"b","name":"third"}}]}}]}""",
        ) {}

        val calls = sink.result().toolCalls
        assertEquals(listOf("a", "call_g0", "b"), calls.map { it.id })
        assertEquals(listOf("first", "second", "third"), calls.map { it.name })
        assertTrue(calls.all { it.arguments == "{}" })
    }

    @Test
    fun `unknown finish reasons lowercase through and error chunks throw`() = runTest {
        val sink = GeminiCodec.streamSink(route)
        sink.onSseEvent(
            null,
            """{"candidates":[{"content":{"parts":[{"text":"x"}]},"finishReason":"SAFETY"}]}""",
        ) {}
        assertEquals("safety", sink.result().finishReason)

        val failing = GeminiCodec.streamSink(route)
        var caught: IOException? = null
        try {
            failing.onSseEvent(null, """{"error":{"message":"quota exhausted"}}""") {}
        } catch (error: IOException) {
            caught = error
        }
        assertTrue(caught!!.message!!.contains("quota exhausted"))
    }

    @Test
    fun `non-stream completion parses candidates and rejects empty or error bodies`() = runTest {
        val sink = GeminiCodec.streamSink(route)
        val deltas = mutableListOf<String>()
        val handled = sink.onCompletion(
            """{"candidates":[{"content":{"parts":[{"text":"Done"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2}}""",
        ) { deltas += it }

        assertTrue(handled)
        assertTrue(sink.isTerminal())
        assertEquals(listOf("Done"), deltas)
        assertEquals("stop", sink.result().finishReason)
        assertEquals(3, sink.result().usage!!.promptTokens)

        val empty = GeminiCodec.streamSink(route)
        assertFalse(empty.onCompletion("{}") {})

        val failing = GeminiCodec.streamSink(route)
        var caught: IOException? = null
        try {
            failing.onCompletion("""{"error":{"message":"bad key"}}""") {}
        } catch (error: IOException) {
            caught = error
        }
        assertTrue(caught!!.message!!.contains("bad key"))
    }
}
