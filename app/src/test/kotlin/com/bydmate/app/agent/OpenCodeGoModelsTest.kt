package com.bydmate.app.agent

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Pins the tolerant OpenCode Go models parser: eligibility signals, protocol selection, ordering, fallback. */
class OpenCodeGoModelsTest {

    private lateinit var server: MockWebServer
    private lateinit var models: OpenCodeGoModels

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        models = OpenCodeGoModels(
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
        ).apply { urlForTest = server.url("/v1/models").toString() }
    }

    @After fun tearDown() { server.shutdown() }

    /** One eligible-by-default entry; each test flips exactly one signal. */
    private fun entry(id: String, overrides: Map<String, String> = emptyMap()): String {
        val base = mutableMapOf(
            "id" to id,
            "type" to "chat",
            "capabilities" to """{"tools":true}""",
            "recommended_api" to "chat-completions",
        )
        base.putAll(overrides)
        val fields = base.entries.joinToString(",") { (k, v) ->
            if (v.startsWith("{")) "\"$k\":$v" else "\"$k\":\"$v\""
        }
        return "{$fields}"
    }

    private fun body(vararg entries: String) = """{"data":[${entries.joinToString(",")}]}"""

    private fun List<OpenCodeGoModel>.ids(): List<String> = map { it.id }

    @Test
    fun `fetch sends bearer key and app user agent, default first then alphabetical`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                body(
                    entry("kimi-k3"),
                    entry(LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL),
                    entry("glm-5.3"),
                ),
            ),
        )

        val result = models.fetch("fake-opencode-key")

        assertEquals(
            listOf(LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL, "glm-5.3", "kimi-k3"),
            result.ids(),
        )
        assertEquals(
            OpenCodeGoModel(
                LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL,
                LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL,
                LlmWireProtocol.CHAT_COMPLETIONS,
            ),
            result.first(),
        )
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1/models", req.path)
        assertEquals("Bearer fake-opencode-key", req.getHeader("Authorization"))
        assertEquals(LlmRequestHeaders.userAgent(), req.getHeader("User-Agent"))
    }

    @Test
    fun `blank key sends no authorization header but still sends the user agent`() = runTest {
        server.enqueue(MockResponse().setBody(body(entry("glm-5.3"))))

        models.fetch("  ")

        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals(null, req.getHeader("Authorization"))
        assertEquals(LlmRequestHeaders.userAgent(), req.getHeader("User-Agent"))
    }

    @Test
    fun `both tools shapes are accepted - boolean and supported object`() {
        val parsed = OpenCodeGoModels.parseModels(
            body(
                entry("bool-tools"),
                entry("obj-tools", mapOf("capabilities" to """{"tools":{"supported":true}}""")),
                entry("no-tools", mapOf("capabilities" to """{"tools":false}""")),
                entry("obj-unsupported", mapOf("capabilities" to """{"tools":{"supported":false}}""")),
                entry("no-caps", mapOf("capabilities" to "{}")),
            ),
        )

        assertEquals(listOf("bool-tools", "obj-tools"), parsed.ids())
    }

    private fun protocolSelectionBody() = body(
        entry("by-recommended"),
        entry("responses-only", mapOf("recommended_api" to "responses")),
        entry("messages-only", mapOf("recommended_api" to "messages")),
        entry("gemini-only", mapOf("recommended_api" to "generate-content")),
        entry(
            "recommended-wins",
            mapOf(
                "recommended_api" to "responses",
                "api" to """{"chat-completions":"https://example.test/v1"}""",
            ),
        ),
        entry(
            "fallback-to-api-chat",
            mapOf(
                "recommended_api" to "interactions",
                "api" to """{"messages":"m","chat-completions":"c"}""",
            ),
        ),
        entry(
            "fallback-to-api-responses",
            mapOf(
                "recommended_api" to "interactions",
                "api" to """{"messages":"m","responses":"r"}""",
            ),
        ),
        entry(
            "unsupported-only",
            mapOf(
                "recommended_api" to "interactions",
                "api" to """{"interactions":"i"}""",
            ),
        ),
        entry("no-signal", mapOf("recommended_api" to "")),
    )

    @Test
    fun `protocol comes from recommended api when supported otherwise api priority order`() {
        val parsed = OpenCodeGoModels.parseModels(protocolSelectionBody())

        assertEquals(
            listOf(
                "by-recommended",
                "fallback-to-api-chat",
                "fallback-to-api-responses",
                "gemini-only",
                "messages-only",
                "recommended-wins",
                "responses-only",
            ),
            parsed.ids(),
        )
        assertEquals(
            mapOf(
                "by-recommended" to LlmWireProtocol.CHAT_COMPLETIONS,
                "fallback-to-api-chat" to LlmWireProtocol.CHAT_COMPLETIONS,
                "fallback-to-api-responses" to LlmWireProtocol.RESPONSES,
                "gemini-only" to LlmWireProtocol.GENERATE_CONTENT,
                "messages-only" to LlmWireProtocol.MESSAGES,
                "recommended-wins" to LlmWireProtocol.RESPONSES,
                "responses-only" to LlmWireProtocol.RESPONSES,
            ),
            parsed.associate { it.id to it.protocol },
        )
    }

    @Test
    fun `type absent or chat qualifies while decision and embedding are excluded`() {
        val noType = """{"id":"no-type","capabilities":{"tools":true},"recommended_api":"chat-completions"}"""
        val parsed = OpenCodeGoModels.parseModels(
            body(
                noType,
                entry("chatty"),
                entry("decider", mapOf("type" to "decision")),
                entry("embedder", mapOf("type" to "embedding")),
            ),
        )

        assertEquals(listOf("chatty", "no-type"), parsed.ids())
    }

    @Test
    fun `training models free suffix and contributor ids are excluded, region limits only flag the model`() {
        val parsed = OpenCodeGoModels.parseModels(
            body(
                entry("clean"),
                entry("trains", mapOf("go" to """{"training":true}""")),
                entry("no-training", mapOf("go" to """{"training":false}""")),
                entry("regioned", mapOf("go" to """{"limited_regions":["us"]}""")),
                entry("open-regions", mapOf("go" to """{"limited_regions":[]}""")),
                entry("glm-free"),
                entry("community-contributor-x"),
            ),
        )

        assertEquals(listOf("clean", "no-training", "open-regions", "regioned"), parsed.ids())
        assertEquals(
            mapOf(
                "clean" to false,
                "no-training" to false,
                "open-regions" to false,
                "regioned" to true,
            ),
            parsed.associate { it.id to it.regionLimited },
        )
    }

    @Test
    fun `duplicate ids collapse and blank ids are dropped`() {
        val parsed = OpenCodeGoModels.parseModels(
            body(entry("dup"), entry("dup"), entry(""), entry("  "), """{"capabilities":{"tools":true}}"""),
        )

        assertEquals(listOf("dup"), parsed.ids())
    }

    @Test
    fun `json null and literal null string ids are rejected while eligible siblings parse`() {
        val jsonNullId =
            """{"id":null,"type":"chat","capabilities":{"tools":true},"recommended_api":"chat-completions"}"""

        val parsed = OpenCodeGoModels.parseModels(
            body(jsonNullId, entry("null"), entry("NULL"), entry("glm-5.3")),
        )

        assertEquals(listOf("glm-5.3"), parsed.ids())
        assertFalse(parsed.ids().contains("null"))
    }

    @Test
    fun `display name is kept and ordering follows the name not the id`() {
        val parsed = OpenCodeGoModels.parseModels(
            body(
                entry("zzz-id", mapOf("name" to "Alpha")),
                entry("aaa-id", mapOf("name" to "Zulu")),
                entry("plain", mapOf("name" to "  ")),
            ),
        )

        assertEquals(listOf("zzz-id", "plain", "aaa-id"), parsed.ids())
        assertEquals("Alpha", parsed.first { it.id == "zzz-id" }.name)
        assertEquals("plain", parsed.first { it.id == "plain" }.name)
    }

    @Test
    fun `malformed or non data bodies parse to empty`() {
        assertTrue(OpenCodeGoModels.parseModels("not json").isEmpty())
        assertTrue(OpenCodeGoModels.parseModels("""{"models":[]}""").isEmpty())
        assertTrue(OpenCodeGoModels.parseModels("").isEmpty())
    }

    private fun pinnedTable(): List<Triple<String, String, LlmWireProtocol>> {
        val chat = LlmWireProtocol.CHAT_COMPLETIONS
        val responses = LlmWireProtocol.RESPONSES
        val messages = LlmWireProtocol.MESSAGES
        val gemini = LlmWireProtocol.GENERATE_CONTENT
        return listOf(
            Triple("glm-5.3-flash", "GLM-5.3-Flash", chat),
            Triple("claude-haiku-5-5", "Claude Haiku 5.5", messages),
            Triple("deepseek-v4-pro", "DeepSeek V4 Pro", chat),
            Triple("deepseek-v4.1-flash", "DeepSeek V4.1 Flash 1214", chat),
            Triple("deepseek-v4.1-flash-fast", "DeepSeek V4.1 Flash 1214 Fast", chat),
            Triple("gemini-4-argon", "Gemini 4 Argon", gemini),
            Triple("glm-5.3", "GLM-5.3", chat),
            Triple("glm-5.3-fast", "GLM-5.3 Fast", chat),
            Triple("glm-5.4", "GLM-5.4", chat),
            Triple("gpt-5.6-luna", "GPT-5.6 Luna", responses),
            Triple("gpt-6-luna", "GPT-6 Luna", responses),
            Triple("grok-4.7", "Grok 4.7", responses),
            Triple("hy4", "Hy4", chat),
            Triple("hy4-flash", "Hy4 flash", chat),
            Triple("kimi-k3", "Kimi K3", chat),
            Triple("kimi-k3.1-pro", "Kimi K3.1 Pro", chat),
            Triple("kimi-k3.1-pro-fast", "Kimi K3.1 Pro Fast", chat),
            Triple("longcat-2.5", "LongCat-2.5", chat),
            Triple("mimo-v2.6-flash", "MiMo-V2.6-Flash", chat),
            Triple("mimo-v2.6-pro", "MiMo-V2.6-Pro", chat),
            Triple("minimax-m3.1-flash", "MiniMax M3.1 Flash", chat),
            Triple("minimax-m4", "MiniMax M4", chat),
            Triple("minimax-m3", "MiniMax-M3", messages),
            Triple("muse-ember-1.1", "Muse Ember 1.1", responses),
            Triple("qwen3.7-plus", "Qwen3.7 Plus", messages),
            Triple("qwen3.8-flash", "Qwen3.8 Flash", messages),
            Triple("qwen3.8-max", "Qwen3.8 Max", messages),
            Triple("qwen4-max", "Qwen4 Max", messages),
            Triple("step-5", "Step 5", chat),
        )
    }

    @Test
    fun `pinned fallback is the 29 model catalog with native protocols and region flags`() {
        val pinned = OpenCodeGoModels.PINNED_MODELS

        assertEquals(29, pinned.size)
        assertEquals(29, pinned.map { it.id }.distinct().size)
        assertEquals(LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL, pinned.first().id)
        assertEquals("glm-5.3-flash", pinned.first().id)
        assertEquals(18, pinned.count { it.protocol == LlmWireProtocol.CHAT_COMPLETIONS })
        assertEquals(4, pinned.count { it.protocol == LlmWireProtocol.RESPONSES })
        assertEquals(6, pinned.count { it.protocol == LlmWireProtocol.MESSAGES })
        assertEquals(1, pinned.count { it.protocol == LlmWireProtocol.GENERATE_CONTENT })
        assertEquals(
            pinnedTable(),
            pinned.map { Triple(it.id, it.name, it.protocol) },
        )
        assertEquals(
            setOf("grok-4.7", "muse-ember-1.1"),
            pinned.filter { it.regionLimited }.map { it.id }.toSet(),
        )
        assertTrue(pinned.none { it.id.endsWith("-free", ignoreCase = true) })
        assertTrue(pinned.none { it.id.contains("contributor", ignoreCase = true) })
    }

    @Test
    fun `http error falls back to the pinned list`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom fake-key-echo"))

        assertEquals(OpenCodeGoModels.PINNED_MODELS, models.fetch("fake-opencode-key"))
        assertTrue(
            "pinned list must contain the default model",
            OpenCodeGoModels.PINNED_MODELS.ids()
                .contains(LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL),
        )
    }

    @Test
    fun `empty eligible result falls back to the pinned list`() = runTest {
        server.enqueue(MockResponse().setBody(body(entry("decider", mapOf("type" to "decision")))))

        assertEquals(OpenCodeGoModels.PINNED_MODELS, models.fetch(null))
    }

    @Test
    fun `unreachable endpoint falls back to the pinned list instead of throwing`() = runTest {
        val dead = OpenCodeGoModels(OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).build())
            .apply { urlForTest = "http://127.0.0.1:1/models" }

        assertEquals(OpenCodeGoModels.PINNED_MODELS, dead.fetch("fake-key"))
        assertFalse(OpenCodeGoModels.PINNED_MODELS.isEmpty())
    }
}
