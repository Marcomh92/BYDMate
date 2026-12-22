package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmProbeWire
import com.bydmate.app.agent.LlmWireProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Codec registry, replay gating, strip policy matrix and probe/codec shape parity. */
class LlmWireCodecsTest {

    private fun conn(protocol: LlmWireProtocol, model: String = "test-model") = LlmConnection(
        id = LlmConnectionResolver.ID_OPENCODE_GO,
        label = "OpenCode Go",
        baseUrl = LlmConnectionResolver.openCodeGoBaseUrl(protocol),
        apiKey = "oc-key",
        model = model,
        protocol = protocol,
    )

    @Test
    fun `registry maps each protocol to its codec and forConnection follows the connection`() {
        assertSame(ChatCompletionsCodec, LlmWireCodecs.forProtocol(LlmWireProtocol.CHAT_COMPLETIONS))
        assertSame(ResponsesCodec, LlmWireCodecs.forProtocol(LlmWireProtocol.RESPONSES))
        assertSame(MessagesCodec, LlmWireCodecs.forProtocol(LlmWireProtocol.MESSAGES))
        assertSame(GeminiCodec, LlmWireCodecs.forProtocol(LlmWireProtocol.GENERATE_CONTENT))
        assertSame(ResponsesCodec, LlmWireCodecs.forConnection(conn(LlmWireProtocol.RESPONSES)))
        assertSame(MessagesCodec, LlmWireCodecs.forConnection(conn(LlmWireProtocol.MESSAGES)))
        assertSame(GeminiCodec, LlmWireCodecs.forConnection(conn(LlmWireProtocol.GENERATE_CONTENT)))
        assertSame(
            ChatCompletionsCodec,
            LlmWireCodecs.forConnection(conn(LlmWireProtocol.CHAT_COMPLETIONS)),
        )
    }

    @Test
    fun `chat completions payload stays byte shaped for the opencode slot`() {
        val connection = conn(LlmWireProtocol.CHAT_COMPLETIONS, "glm-5.3-flash")
        val route = LlmRoute(connection.id, connection.model, connection.protocol)
        val payload = ChatCompletionsCodec.payload(
            WireRoundInput(
                conn = connection,
                request = LlmRequest(
                    messages = listOf(LlmMessage.User("hi")),
                    sessionId = "conv-1",
                ),
                route = route,
                effort = "low",
                options = WireAttemptOptions(),
            ),
            stream = true,
        )

        assertEquals("chat/completions", ChatCompletionsCodec.path(connection, "glm-5.3-flash", true))
        assertEquals("glm-5.3-flash", payload.getString("model"))
        assertEquals(1024, payload.getInt("max_tokens"))
        assertEquals(0.2, payload.getDouble("temperature"), 0.0001)
        assertTrue(payload.getBoolean("stream"))
        assertTrue(
            payload.getJSONObject("stream_options").getBoolean("include_usage"),
        )
        assertFalse("body session_id is OpenRouter only", payload.has("session_id"))
        assertFalse(payload.has("reasoning_effort"))
        assertFalse(payload.has("tool_choice"))
        assertTrue(ChatCompletionsCodec.hasExtras(connection, "low", withTools = false))

        // OpenRouter still earns the sticky body session id on the same codec.
        val openRouter = connection.copy(id = LlmConnectionResolver.ID_OPENROUTER, model = "or-model")
        val openRouterPayload = ChatCompletionsCodec.payload(
            WireRoundInput(
                conn = openRouter,
                request = LlmRequest(
                    messages = listOf(LlmMessage.User("hi")),
                    sessionId = "conv-1",
                ),
                route = LlmRoute(openRouter.id, openRouter.model),
                effort = "low",
                options = WireAttemptOptions(),
            ),
            stream = true,
        )
        assertEquals("conv-1", openRouterPayload.getString("session_id"))
    }

    @Test
    fun `replayable metadata requires the same route and upstream and the replay switch`() {
        val route = LlmRoute("opencode_go", "muse-ember-1.1", LlmWireProtocol.RESPONSES)
        val metadata = LlmProviderMetadata(route = route, upstream = "up-a")
        val assistant = LlmMessage.Assistant(content = "x", metadata = metadata)

        assertSame(metadata, replayableMetadata(assistant, route, upstream = null, replayMetadata = true))
        assertSame(
            metadata,
            replayableMetadata(assistant, route, upstream = "up-a", replayMetadata = true),
        )
        assertNull(replayableMetadata(assistant, route, upstream = "up-b", replayMetadata = true))
        assertNull(
            replayableMetadata(
                assistant,
                route.copy(protocol = LlmWireProtocol.MESSAGES),
                upstream = null,
                replayMetadata = true,
            ),
        )
        assertNull(replayableMetadata(assistant, route, upstream = null, replayMetadata = false))
        assertNull(
            replayableMetadata(
                LlmMessage.Assistant(content = "x"),
                route,
                upstream = null,
                replayMetadata = true,
            ),
        )
    }

    @Test
    fun `strip default strips gateway routes but keeps gemini generate content metadata`() {
        fun route(id: String, protocol: LlmWireProtocol) = LlmRoute(id, "m", protocol)

        assertTrue(LlmStripPolicy.Default.stripsOnCommit(route("opencode_go", LlmWireProtocol.CHAT_COMPLETIONS)))
        assertTrue(LlmStripPolicy.Default.stripsOnCommit(route("opencode_go", LlmWireProtocol.RESPONSES)))
        assertTrue(LlmStripPolicy.Default.stripsOnCommit(route("opencode_go", LlmWireProtocol.MESSAGES)))
        assertFalse(
            "gemini thought signatures must survive commit for replay",
            LlmStripPolicy.Default.stripsOnCommit(route("opencode_go", LlmWireProtocol.GENERATE_CONTENT)),
        )
        assertTrue(LlmStripPolicy.Default.stripsOnCommit(route("openrouter", LlmWireProtocol.CHAT_COMPLETIONS)))
        assertFalse(LlmStripPolicy.Default.stripsOnCommit(route("google", LlmWireProtocol.CHAT_COMPLETIONS)))
        assertFalse(LlmStripPolicy.Default.stripsOnCommit(route("custom", LlmWireProtocol.RESPONSES)))
        assertFalse(LlmStripPolicy.Never.stripsOnCommit(route("openrouter", LlmWireProtocol.CHAT_COMPLETIONS)))
        assertFalse(
            LlmStripPolicy.Never.stripsOnCommit(route("opencode_go", LlmWireProtocol.GENERATE_CONTENT)),
        )
    }

    @Test
    fun `probe payloads carry the required fields the native codecs produce`() {
        val prompt = "Reply with one word: ready"

        // Responses: probe input is the bare string, the codec input carries the same prompt.
        val responsesConn = conn(LlmWireProtocol.RESPONSES, "muse-ember-1.1")
        val responsesProbe = LlmProbeWire.probePayload(responsesConn, prompt)
        val responsesPayload = ResponsesCodec.payload(codecInput(responsesConn, prompt), stream = false)
        // Every field the probe emits must exist in the codec payload (derived, not hardcoded),
        // plus the codec-only include the probe intentionally omits.
        val responsesProbeKeys = responsesProbe.keys().asSequence().toList()
        assertTrue("responses probe keys", responsesProbeKeys.contains("model"))
        for (key in responsesProbeKeys) {
            assertTrue("responses codec missing probe field $key", responsesPayload.has(key))
        }
        assertTrue("responses codec include on the extras rung", responsesPayload.has("include"))
        assertFalse(responsesProbe.getBoolean("store"))
        assertFalse(responsesPayload.getBoolean("store"))
        assertEquals(prompt, responsesProbe.getString("input"))
        assertEquals(
            prompt,
            responsesPayload.getJSONArray("input").getJSONObject(0).getString("content"),
        )

        // Messages: probe content is the bare string, the codec content is a text block.
        val messagesConn = conn(LlmWireProtocol.MESSAGES, "claude-haiku-5-5")
        val messagesProbe = LlmProbeWire.probePayload(messagesConn, prompt)
        val messagesPayload = MessagesCodec.payload(codecInput(messagesConn, prompt), stream = false)
        val messagesProbeKeys = messagesProbe.keys().asSequence().toList()
        assertTrue("messages probe keys", messagesProbeKeys.contains("model"))
        for (key in messagesProbeKeys) {
            assertTrue("messages codec missing probe field $key", messagesPayload.has(key))
        }
        assertTrue("messages codec temperature the probe omits", messagesPayload.has("temperature"))
        assertEquals(
            prompt,
            messagesProbe.getJSONArray("messages").getJSONObject(0).getString("content"),
        )
        assertEquals(
            prompt,
            messagesPayload.getJSONArray("messages").getJSONObject(0)
                .getJSONArray("content").getJSONObject(0).getString("text"),
        )

        // Gemini: both carry contents plus a generationConfig output budget.
        val geminiConn = conn(LlmWireProtocol.GENERATE_CONTENT, "gemini-4-argon")
        val geminiProbe = LlmProbeWire.probePayload(geminiConn, prompt)
        val geminiPayload = GeminiCodec.payload(codecInput(geminiConn, prompt), stream = false)
        val geminiProbeKeys = geminiProbe.keys().asSequence().toList()
        assertTrue("gemini probe keys", geminiProbeKeys.contains("contents"))
        for (key in geminiProbeKeys) {
            assertTrue("gemini codec missing probe field $key", geminiPayload.has(key))
        }
        assertTrue(geminiProbe.getJSONObject("generationConfig").has("maxOutputTokens"))
        assertTrue(geminiPayload.getJSONObject("generationConfig").has("maxOutputTokens"))
        assertTrue(geminiPayload.getJSONObject("generationConfig").has("temperature"))
        assertEquals(
            prompt,
            geminiProbe.getJSONArray("contents").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(0).getString("text"),
        )
        assertEquals(
            prompt,
            geminiPayload.getJSONArray("contents").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(0).getString("text"),
        )
    }

    private fun codecInput(connection: LlmConnection, prompt: String): WireRoundInput = WireRoundInput(
        conn = connection,
        request = LlmRequest(messages = listOf(LlmMessage.User(prompt))),
        route = LlmRoute(connection.id, connection.model, connection.protocol),
        effort = "low",
        options = WireAttemptOptions(),
    )

    @Test
    fun `probe response validation accepts each protocol success shape and rejects the rest`() {
        assertTrue(
            LlmProbeWire.isProbeResponseValid(
                LlmWireProtocol.RESPONSES,
                """{"id":"resp_1","status":"completed","output":[]}""",
            ),
        )
        assertFalse(
            LlmProbeWire.isProbeResponseValid(
                LlmWireProtocol.RESPONSES,
                """{"id":"resp_1","status":"failed","error":{"message":"x"}}""",
            ),
        )
        assertTrue(
            LlmProbeWire.isProbeResponseValid(
                LlmWireProtocol.MESSAGES,
                """{"type":"message","content":[]}""",
            ),
        )
        assertFalse(
            LlmProbeWire.isProbeResponseValid(LlmWireProtocol.MESSAGES, """{"type":"error"}"""),
        )
        assertTrue(
            LlmProbeWire.isProbeResponseValid(
                LlmWireProtocol.GENERATE_CONTENT,
                """{"candidates":[]}""",
            ),
        )
        assertFalse(
            LlmProbeWire.isProbeResponseValid(LlmWireProtocol.GENERATE_CONTENT, "{}"),
        )
        assertFalse(LlmProbeWire.isProbeResponseValid(LlmWireProtocol.RESPONSES, "not json"))
        assertEquals(
            "responses",
            LlmProbeWire.path(LlmWireProtocol.RESPONSES, "m", stream = false),
        )
        assertEquals("messages", LlmProbeWire.path(LlmWireProtocol.MESSAGES, "m", stream = false))
        val chatProbe = LlmProbeWire.probePayload(conn(LlmWireProtocol.CHAT_COMPLETIONS, "glm-5.3-flash"), "p")
        assertEquals("glm-5.3-flash", chatProbe.getString("model"))
        assertEquals("p", chatProbe.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertTrue(
            LlmProbeWire.isProbeResponseValid(
                LlmWireProtocol.CHAT_COMPLETIONS,
                """{"choices":[{"message":{"content":"ready"}}]}""",
            ),
        )
    }
}
