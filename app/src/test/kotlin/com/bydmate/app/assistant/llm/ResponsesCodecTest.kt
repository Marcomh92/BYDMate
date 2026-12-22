package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmWireProtocol
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Responses wire codec: request shaping, SSE assembly, terminal mapping and reasoning replay. */
class ResponsesCodecTest {

    private val route = LlmRoute(
        LlmConnectionResolver.ID_OPENCODE_GO,
        "muse-ember-1.1",
        LlmWireProtocol.RESPONSES,
    )

    private fun conn(model: String = "muse-ember-1.1") = LlmConnection(
        id = LlmConnectionResolver.ID_OPENCODE_GO,
        label = "OpenCode Go",
        baseUrl = LlmConnectionResolver.OPENCODE_GO_BASE_URL,
        apiKey = "oc-key",
        model = model,
        protocol = LlmWireProtocol.RESPONSES,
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
    fun `payload joins system into instructions and shapes flat tools and input items`() {
        val payload = ResponsesCodec.payload(
            input(
                messages = listOf(
                    LlmMessage.System("Be brief."),
                    LlmMessage.System("  "),
                    LlmMessage.User("Weather?"),
                    LlmMessage.Assistant(
                        content = "Checking.",
                        toolCalls = listOf(LlmToolCall("call_1", "get_weather", """{"city":"Oslo"}""")),
                    ),
                    LlmMessage.Tool("call_1", """{"temp":3}"""),
                ),
                tools = listOf(tool()),
            ),
            stream = true,
        )

        assertEquals("responses", ResponsesCodec.path(conn(), "muse-ember-1.1", stream = true))
        assertEquals("muse-ember-1.1", payload.getString("model"))
        assertEquals("Be brief.", payload.getString("instructions"))
        assertFalse(payload.has("temperature"))
        assertFalse(payload.has("stream_options"))
        assertFalse(payload.has("previous_response_id"))
        assertEquals(2048, payload.getInt("max_output_tokens"))
        assertFalse(payload.getBoolean("store"))
        assertTrue(payload.getBoolean("stream"))
        assertEquals(
            "reasoning.encrypted_content",
            payload.getJSONArray("include").getString(0),
        )
        assertEquals("auto", payload.getString("tool_choice"))

        val wireTool = payload.getJSONArray("tools").getJSONObject(0)
        assertEquals("function", wireTool.getString("type"))
        assertEquals("get_weather", wireTool.getString("name"))
        assertFalse("tools are never strict on this gateway", wireTool.getBoolean("strict"))
        assertTrue(wireTool.getJSONObject("parameters").getJSONObject("properties").has("city"))

        val items = payload.getJSONArray("input")
        assertEquals(4, items.length())
        assertEquals("Weather?", items.getJSONObject(0).getString("content"))
        val assistant = items.getJSONObject(1)
        assertEquals("assistant", assistant.getString("role"))
        assertEquals(
            "Checking.",
            assistant.getJSONArray("content").getJSONObject(0).getString("text"),
        )
        val call = items.getJSONObject(2)
        assertEquals("function_call", call.getString("type"))
        assertEquals("call_1", call.getString("call_id"))
        assertEquals("get_weather", call.getString("name"))
        assertEquals("""{"city":"Oslo"}""", call.getString("arguments"))
        val output = items.getJSONObject(3)
        assertEquals("function_call_output", output.getString("type"))
        assertEquals("call_1", output.getString("call_id"))
        assertEquals("""{"temp":3}""", output.getString("output"))
        assertTrue(ResponsesCodec.hasExtras(conn(), "low", withTools = true))
    }

    @Test
    fun `include rides only on the extras rung and non-streaming omits the stream flag`() {
        val messages = listOf(LlmMessage.User("hi"))

        val extras = ResponsesCodec.payload(input(messages), stream = true)
        val plain = ResponsesCodec.payload(
            input(messages, options = WireAttemptOptions(withExtras = false)),
            stream = true,
        )
        assertTrue(extras.has("include"))
        assertFalse("the HTTP 400 plain rung drops the reasoning include", plain.has("include"))

        val nonStream = ResponsesCodec.payload(input(messages), stream = false)
        assertFalse(nonStream.has("stream"))
        assertFalse("no system blocks means no instructions key", nonStream.has("instructions"))
    }

    @Test
    fun `reasoning replays only with non-blank encrypted content on the same route and upstream`() {
        val reasoning = JSONArray()
            .put(JSONObject().put("type", "reasoning").put("encrypted_content", "enc-1"))
            .put(JSONObject().put("type", "reasoning").put("encrypted_content", " "))
            .put(JSONObject().put("type", "reasoning"))
        val assistant = LlmMessage.Assistant(
            content = "Done.",
            metadata = LlmProviderMetadata(
                route = route,
                messageFields = JSONObject().put(ResponsesCodec.KEY_REASONING, reasoning),
                upstream = "up-a",
            ),
        )
        val messages = listOf(assistant)

        val replayed = ResponsesCodec.payload(input(messages), stream = true)
        val items = replayed.getJSONArray("input")
        assertEquals(2, items.length())
        assertEquals("reasoning", items.getJSONObject(0).getString("type"))
        assertEquals("enc-1", items.getJSONObject(0).getString("encrypted_content"))
        assertEquals("assistant", items.getJSONObject(1).getString("role"))

        val foreignRoute = input(
            messages,
            route = route.copy(model = "other-model"),
        )
        assertEquals(
            1,
            ResponsesCodec.payload(foreignRoute, stream = true).getJSONArray("input").length(),
        )
        val foreignUpstream = input(messages, preferredUpstream = "up-b")
        assertEquals(
            1,
            ResponsesCodec.payload(foreignUpstream, stream = true).getJSONArray("input").length(),
        )
        val dropped = input(messages, options = WireAttemptOptions(replayMetadata = false))
        assertEquals(
            1,
            ResponsesCodec.payload(dropped, stream = true).getJSONArray("input").length(),
        )
    }

    @Test
    fun `blank user messages are skipped and an all blank history keeps a minimal input`() {
        val mixed = ResponsesCodec.payload(
            input(listOf(LlmMessage.User(" "), LlmMessage.User("hi"), LlmMessage.User(""))),
            stream = true,
        )
        val mixedItems = mixed.getJSONArray("input")
        assertEquals(1, mixedItems.length())
        assertEquals("hi", mixedItems.getJSONObject(0).getString("content"))

        val blank = ResponsesCodec.payload(
            input(listOf(LlmMessage.User("  "))),
            stream = true,
        )
        val blankItems = blank.getJSONArray("input")
        assertEquals(1, blankItems.length())
        assertEquals("user", blankItems.getJSONObject(0).getString("role"))
        assertEquals(" ", blankItems.getJSONObject(0).getString("content"))
    }

    @Test
    fun `tool choice rides as a string with tools and is dropped on the recovery rung`() {
        val messages = listOf(LlmMessage.User("hi"))

        val none = ResponsesCodec.payload(
            input(messages, tools = listOf(tool()), toolChoice = LlmToolChoice.None),
            stream = true,
        )
        assertEquals("none", none.getString("tool_choice"))

        val dropped = ResponsesCodec.payload(
            input(
                messages,
                tools = listOf(tool()),
                options = WireAttemptOptions(toolChoice = false),
            ),
            stream = true,
        )
        assertFalse(dropped.has("tool_choice"))
        assertTrue("the tools array itself survives the rung", dropped.has("tools"))

        val noTools = ResponsesCodec.payload(input(messages), stream = true)
        assertFalse(noTools.has("tools"))
        assertFalse(noTools.has("tool_choice"))
    }

    @Test
    fun `text deltas forward live and the terminal frame carries usage and stop`() = runTest {
        val sink = ResponsesCodec.streamSink(route)
        val deltas = mutableListOf<String>()
        sink.onSseEvent(
            "response.output_text.delta",
            """{"type":"response.output_text.delta","delta":"Hel"}""",
        ) { deltas += it }
        sink.onSseEvent(
            "response.output_text.delta",
            """{"type":"response.output_text.delta","delta":"lo"}""",
        ) { deltas += it }
        sink.onSseEvent(
            "response.completed",
            """{"type":"response.completed","response":{"status":"completed","output":[],"usage":{"input_tokens":11,"output_tokens":4,"input_tokens_details":{"cached_tokens":2}}}}""",
        ) { deltas += it }

        assertEquals(listOf("Hel", "lo"), deltas)
        assertTrue(sink.isTerminal())
        val result = sink.result()
        assertEquals("Hello", result.content)
        assertEquals("stop", result.finishReason)
        assertEquals(11, result.usage!!.promptTokens)
        assertEquals(4, result.usage.completionTokens)
        assertEquals(2, result.usage.cachedTokens)
        assertNull(result.metadata)
    }

    @Test
    fun `terminal empty output keeps streamed done items and their tool calls`() = runTest {
        val sink = ResponsesCodec.streamSink(route)
        sink.onSseEvent(
            "response.output_item.added",
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"get_weather","arguments":""}}""",
        ) {}
        sink.onSseEvent(
            "response.function_call_arguments.delta",
            """{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"{\"city\":"}""",
        ) {}
        sink.onSseEvent(
            "response.function_call_arguments.delta",
            """{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"\"Oslo\"}"}""",
        ) {}
        sink.onSseEvent(
            "response.output_item.done",
            """{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"get_weather","arguments":""}}""",
        ) {}
        sink.onSseEvent(
            "response.completed",
            """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
        ) {}

        val result = sink.result()
        assertEquals(1, result.toolCalls.size)
        assertEquals("call_1", result.toolCalls[0].id)
        assertEquals("get_weather", result.toolCalls[0].name)
        assertEquals("""{"city":"Oslo"}""", result.toolCalls[0].arguments)
    }

    @Test
    fun `missing output_index does not duplicate an item matched by id`() = runTest {
        val sink = ResponsesCodec.streamSink(route)
        sink.onSseEvent(
            "response.output_item.added",
            """{"type":"response.output_item.added","item":{"type":"message","id":"msg_1","content":[{"type":"output_text","text":"Hel"}]}}""",
        ) {}
        sink.onSseEvent(
            "response.output_item.done",
            """{"type":"response.output_item.done","item":{"type":"message","id":"msg_1","content":[{"type":"output_text","text":"Hello"}]}}""",
        ) {}
        sink.onSseEvent(
            "response.completed",
            """{"type":"response.completed","response":{"status":"completed"}}""",
        ) {}

        assertEquals("Hello", sink.result().content)
    }

    @Test
    fun `incomplete reasons map content filter through and everything else to length`() = runTest {
        val cases = listOf(
            """{"reason":"content_filter"}""" to "content_filter",
            """{"reason":"max_output_tokens"}""" to "length",
            """{"reason":"some-future-reason"}""" to "length",
            "" to "length",
        )
        for ((details, expected) in cases) {
            val sink = ResponsesCodec.streamSink(route)
            val detailsJson = if (details.isEmpty()) "" else ""","incomplete_details":$details"""
            sink.onSseEvent(
                "response.incomplete",
                """{"type":"response.incomplete","response":{"status":"incomplete"$detailsJson}}""",
            ) {}
            assertEquals("details=$details", expected, sink.result().finishReason)
        }
    }

    @Test
    fun `completed event carrying an incomplete status maps like an incomplete response`() = runTest {
        val cases = listOf(
            """{"status":"incomplete","incomplete_details":{"reason":"content_filter"}}""" to "content_filter",
            """{"status":"incomplete"}""" to "length",
            """{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}""" to "length",
        )
        for ((response, expected) in cases) {
            val sink = ResponsesCodec.streamSink(route)
            sink.onSseEvent(
                "response.completed",
                """{"type":"response.completed","response":$response}""",
            ) {}
            assertEquals("response=$response", expected, sink.result().finishReason)
        }
    }

    @Test
    fun `parallel function calls in the terminal output keep their own ids and arguments`() = runTest {
        val sink = ResponsesCodec.streamSink(route)
        sink.onSseEvent(
            "response.completed",
            """{"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","call_id":"call_a","name":"get_weather","arguments":"{\"city\":\"Oslo\"}"},{"type":"function_call","call_id":"call_b","name":"get_time","arguments":"{}"}]}}""",
        ) {}

        val calls = sink.result().toolCalls
        assertEquals(listOf("call_a", "call_b"), calls.map { it.id })
        assertEquals(listOf("get_weather", "get_time"), calls.map { it.name })
        assertEquals("""{"city":"Oslo"}""", calls[0].arguments)
    }

    @Test
    fun `reasoning items with encrypted content become replayable metadata`() = runTest {
        val sink = ResponsesCodec.streamSink(route)
        sink.onSseEvent(
            "response.completed",
            """{"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","id":"rs_1","encrypted_content":"enc-1"},{"type":"reasoning","id":"rs_2","encrypted_content":""},{"type":"message","content":[{"type":"output_text","text":"Done"}]}]}}""",
        ) {}

        val result = sink.result()
        assertEquals("Done", result.content)
        val metadata = result.metadata
        assertNotNull(metadata)
        assertEquals(route, metadata!!.route)
        val reasoning = metadata.messageFields!!.getJSONArray(ResponsesCodec.KEY_REASONING)
        assertEquals(1, reasoning.length())
        assertEquals("enc-1", reasoning.getJSONObject(0).getString("encrypted_content"))
        assertEquals("rs_1", reasoning.getJSONObject(0).getString("id"))
    }

    @Test
    fun `non-stream completion parses the whole body and emits its text once`() = runTest {
        val sink = ResponsesCodec.streamSink(route)
        val deltas = mutableListOf<String>()

        val handled = sink.onCompletion(
            """{"id":"resp_1","status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Done"}]}]}""",
        ) { deltas += it }

        assertTrue(handled)
        assertEquals(listOf("Done"), deltas)
        assertEquals("Done", sink.result().content)
        assertEquals("stop", sink.result().finishReason)
    }

    @Test
    fun `failed events and error completions throw a stream error`() = runTest {
        val failed = ResponsesCodec.streamSink(route)
        var failedError: IOException? = null
        try {
            failed.onSseEvent(
                "response.failed",
                """{"type":"response.failed","response":{"error":{"message":"model overloaded"}}}""",
            ) {}
        } catch (error: IOException) {
            failedError = error
        }
        assertTrue(failedError!!.message!!.contains("model overloaded"))

        val completion = ResponsesCodec.streamSink(route)
        var completionError: IOException? = null
        try {
            completion.onCompletion("""{"error":{"message":"bad request shape"}}""") {}
        } catch (error: IOException) {
            completionError = error
        }
        assertTrue(completionError!!.message!!.contains("bad request shape"))
    }
}
