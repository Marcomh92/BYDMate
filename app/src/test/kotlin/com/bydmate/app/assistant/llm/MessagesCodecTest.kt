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

/** Anthropic Messages wire codec: request shaping, SSE assembly, thinking replay and usage. */
class MessagesCodecTest {

    private val route = LlmRoute(
        LlmConnectionResolver.ID_OPENCODE_GO,
        "claude-haiku-5-5",
        LlmWireProtocol.MESSAGES,
    )

    private fun conn(model: String = "claude-haiku-5-5") = LlmConnection(
        id = LlmConnectionResolver.ID_OPENCODE_GO,
        label = "OpenCode Go",
        baseUrl = LlmConnectionResolver.OPENCODE_GO_ANTHROPIC_BASE_URL,
        apiKey = "oc-key",
        model = model,
        protocol = LlmWireProtocol.MESSAGES,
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
    fun `payload carries system caps and merged turns with tool blocks`() {
        val payload = MessagesCodec.payload(
            input(
                messages = listOf(
                    LlmMessage.System("Be brief."),
                    LlmMessage.User("hi"),
                    LlmMessage.User("again"),
                    LlmMessage.Assistant(
                        content = null,
                        toolCalls = listOf(LlmToolCall("call_1", "get_weather", """{"city":"Oslo"}""")),
                    ),
                    LlmMessage.Tool("call_1", """{"temp":3}"""),
                    LlmMessage.User("thanks"),
                ),
                tools = listOf(tool()),
            ),
            stream = true,
        )

        assertEquals("messages", MessagesCodec.path(conn(), "claude-haiku-5-5", stream = true))
        assertEquals("claude-haiku-5-5", payload.getString("model"))
        assertEquals(1024, payload.getInt("max_tokens"))
        assertEquals(0.2, payload.getDouble("temperature"), 0.0001)
        assertTrue(payload.getBoolean("stream"))
        assertEquals("Be brief.", payload.getString("system"))

        val wireTool = payload.getJSONArray("tools").getJSONObject(0)
        assertEquals("get_weather", wireTool.getString("name"))
        assertTrue(wireTool.getJSONObject("input_schema").getJSONObject("properties").has("city"))
        assertEquals("auto", payload.getJSONObject("tool_choice").getString("type"))

        val messages = payload.getJSONArray("messages")
        assertEquals(3, messages.length())
        val firstUser = messages.getJSONObject(0).getJSONArray("content")
        assertEquals(2, firstUser.length())
        assertEquals("hi", firstUser.getJSONObject(0).getString("text"))
        assertEquals("again", firstUser.getJSONObject(1).getString("text"))

        val assistantBlocks = messages.getJSONObject(1).getJSONArray("content")
        val toolUse = assistantBlocks.getJSONObject(0)
        assertEquals("tool_use", toolUse.getString("type"))
        assertEquals("call_1", toolUse.getString("id"))
        assertEquals("Oslo", toolUse.getJSONObject("input").getString("city"))

        val mergedUser = messages.getJSONObject(2).getJSONArray("content")
        assertEquals(2, mergedUser.length())
        assertEquals("tool_result", mergedUser.getJSONObject(0).getString("type"))
        assertEquals("call_1", mergedUser.getJSONObject(0).getString("tool_use_id"))
        assertEquals("""{"temp":3}""", mergedUser.getJSONObject(0).getString("content"))
        assertEquals("text", mergedUser.getJSONObject(1).getString("type"))
        assertEquals("thanks", mergedUser.getJSONObject(1).getString("text"))
        assertFalse(MessagesCodec.hasExtras(conn(), "low", withTools = true))
    }

    @Test
    fun `blank users are skipped, tool choice none maps to type none and unparseable args become empty input`() {
        val payload = MessagesCodec.payload(
            input(
                messages = listOf(
                    LlmMessage.User(" "),
                    LlmMessage.Assistant(
                        content = "reply",
                        toolCalls = listOf(LlmToolCall("call_1", "get_weather", "not json")),
                    ),
                    LlmMessage.User(""),
                ),
                tools = listOf(tool()),
                toolChoice = LlmToolChoice.None,
            ),
            stream = false,
        )

        assertEquals("none", payload.getJSONObject("tool_choice").getString("type"))
        assertFalse(payload.has("system"))
        val messages = payload.getJSONArray("messages")
        assertEquals(1, messages.length())
        val blocks = messages.getJSONObject(0).getJSONArray("content")
        assertEquals("text", blocks.getJSONObject(0).getString("type"))
        val toolUseInput = blocks.getJSONObject(1).getJSONObject("input")
        assertEquals(0, toolUseInput.length())

        val dropped = MessagesCodec.payload(
            input(
                messages = listOf(LlmMessage.User("hi")),
                tools = listOf(tool()),
                options = WireAttemptOptions(toolChoice = false),
            ),
            stream = true,
        )
        assertFalse(dropped.has("tool_choice"))
        assertTrue(dropped.has("tools"))
    }

    @Test
    fun `thinking blocks replay verbatim before text only for the same route and upstream`() {
        val thinking = JSONArray()
            .put(JSONObject().put("type", "thinking").put("thinking", "plan").put("signature", "sig-1"))
            .put(JSONObject().put("type", "redacted_thinking").put("data", "opaque"))
        val assistant = LlmMessage.Assistant(
            content = "answer",
            metadata = LlmProviderMetadata(
                route = route,
                messageFields = JSONObject().put(MessagesCodec.KEY_THINKING, thinking),
                upstream = "up-a",
            ),
        )

        val payload = MessagesCodec.payload(input(listOf(assistant)), stream = true)
        val blocks = payload.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(3, blocks.length())
        assertEquals("thinking", blocks.getJSONObject(0).getString("type"))
        assertEquals("plan", blocks.getJSONObject(0).getString("thinking"))
        assertEquals("sig-1", blocks.getJSONObject(0).getString("signature"))
        assertEquals("redacted_thinking", blocks.getJSONObject(1).getString("type"))
        assertEquals("opaque", blocks.getJSONObject(1).getString("data"))
        assertEquals("answer", blocks.getJSONObject(2).getString("text"))

        val foreignRoute = MessagesCodec.payload(
            input(listOf(assistant), route = route.copy(model = "other-model")),
            stream = true,
        )
        val foreignBlocks = foreignRoute.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(1, foreignBlocks.length())

        val foreignUpstream = MessagesCodec.payload(
            input(listOf(assistant), preferredUpstream = "up-b"),
            stream = true,
        )
        assertEquals(
            1,
            foreignUpstream.getJSONArray("messages").getJSONObject(0).getJSONArray("content").length(),
        )

        val dropped = MessagesCodec.payload(
            input(listOf(assistant), options = WireAttemptOptions(replayMetadata = false)),
            stream = true,
        )
        assertEquals(
            1,
            dropped.getJSONArray("messages").getJSONObject(0).getJSONArray("content").length(),
        )
    }

    @Test
    fun `text and tool use blocks stream with thinking captured in metadata`() = runTest {
        val sink = MessagesCodec.streamSink(route)
        val deltas = mutableListOf<String>()
        val frames = listOf(
            "message_start" to """{"type":"message_start","message":{"usage":{"input_tokens":10,"cache_read_input_tokens":3}}}""",
            "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
            "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"plan"}}""",
            "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-1"}}""",
            "content_block_start" to """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
            "content_block_delta" to """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Hel"}}""",
            "content_block_delta" to """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"lo"}}""",
            "content_block_start" to """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"call_1","name":"get_weather"}}""",
            "content_block_delta" to """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"city\":"}}""",
            "content_block_delta" to """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"\"Oslo\"}"}}""",
            "content_block_start" to """{"type":"content_block_start","index":3,"content_block":{"type":"redacted_thinking","data":"opaque-1"}}""",
            "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":5}}""",
            "message_stop" to """{"type":"message_stop"}""",
        )
        for ((event, data) in frames) sink.onSseEvent(event, data) { deltas += it }

        assertEquals(listOf("Hel", "lo"), deltas)
        assertTrue(sink.isTerminal())
        val result = sink.result()
        assertEquals("Hello", result.content)
        assertEquals("tool_calls", result.finishReason)
        assertEquals(listOf("call_1"), result.toolCalls.map { it.id })
        assertEquals("""{"city":"Oslo"}""", result.toolCalls[0].arguments)
        assertEquals(13, result.usage!!.promptTokens)
        assertEquals(5, result.usage.completionTokens)
        assertEquals(3, result.usage.cachedTokens)
        val thinking = result.metadata!!.messageFields!!.getJSONArray(MessagesCodec.KEY_THINKING)
        assertEquals(2, thinking.length())
        assertEquals("plan", thinking.getJSONObject(0).getString("thinking"))
        assertEquals("sig-1", thinking.getJSONObject(0).getString("signature"))
        assertEquals("redacted_thinking", thinking.getJSONObject(1).getString("type"))
        assertEquals("opaque-1", thinking.getJSONObject(1).getString("data"))
    }

    @Test
    fun `null usage fields are ignored instead of zeroing earlier counts`() = runTest {
        val sink = MessagesCodec.streamSink(route)
        sink.onSseEvent(
            "message_start",
            """{"type":"message_start","message":{"usage":{"input_tokens":10,"output_tokens":2}}}""",
        ) {}
        sink.onSseEvent(
            "message_delta",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":null,"output_tokens":7,"cache_read_input_tokens":null}}""",
        ) {}

        val result = sink.result()
        assertEquals("stop", result.finishReason)
        assertEquals(10, result.usage!!.promptTokens)
        assertEquals(7, result.usage.completionTokens)
        assertEquals(0, result.usage.cachedTokens)
    }

    @Test
    fun `stop reason mapping covers anthropic values and passes unknown ones through`() {
        assertEquals("length", MessagesCodec.mapStopReason("max_tokens"))
        assertEquals("stop", MessagesCodec.mapStopReason("end_turn"))
        assertEquals("stop", MessagesCodec.mapStopReason("stop_sequence"))
        assertEquals("tool_calls", MessagesCodec.mapStopReason("tool_use"))
        assertEquals("content_filter", MessagesCodec.mapStopReason("refusal"))
        assertEquals("pause_turn", MessagesCodec.mapStopReason("pause_turn"))
    }

    @Test
    fun `non-stream completion parses blocks stop reason and usage`() = runTest {
        val sink = MessagesCodec.streamSink(route)
        val deltas = mutableListOf<String>()

        val handled = sink.onCompletion(
            """{"type":"message","content":[{"type":"thinking","thinking":"plan","signature":"sig"},{"type":"text","text":"Done"},{"type":"tool_use","id":"call_9","name":"get_weather","input":{"city":"Oslo"}}],"stop_reason":"max_tokens","usage":{"input_tokens":4,"output_tokens":6}}""",
        ) { deltas += it }

        assertTrue(handled)
        assertEquals(listOf("Done"), deltas)
        val result = sink.result()
        assertEquals("Done", result.content)
        assertEquals("length", result.finishReason)
        assertEquals(listOf("call_9"), result.toolCalls.map { it.id })
        assertTrue(result.toolCalls[0].arguments.contains("Oslo"))
        assertEquals(4, result.usage!!.promptTokens)
        assertEquals(6, result.usage.completionTokens)
        val thinking = result.metadata!!.messageFields!!.getJSONArray(MessagesCodec.KEY_THINKING)
        assertEquals("plan", thinking.getJSONObject(0).getString("thinking"))
    }

    @Test
    fun `error events throw and a completion without content is not handled`() = runTest {
        val sink = MessagesCodec.streamSink(route)
        var caught: IOException? = null
        try {
            sink.onSseEvent(
                "error",
                """{"type":"error","error":{"message":"overloaded"}}""",
            ) {}
        } catch (error: IOException) {
            caught = error
        }
        assertTrue(caught!!.message!!.contains("overloaded"))

        val completion = MessagesCodec.streamSink(route)
        assertFalse(completion.onCompletion("""{"type":"message"}""") {})
        var completionError: IOException? = null
        try {
            completion.onCompletion("""{"error":{"message":"bad shape"}}""") {}
        } catch (error: IOException) {
            completionError = error
        }
        assertTrue(completionError!!.message!!.contains("bad shape"))
    }
}
