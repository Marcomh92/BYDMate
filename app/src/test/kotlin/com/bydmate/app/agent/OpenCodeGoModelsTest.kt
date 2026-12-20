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

/** Pins the tolerant OpenCode Go models parser: eligibility signals, exclusions, ordering, fallback. */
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
            result,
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

        assertEquals(listOf("bool-tools", "obj-tools"), parsed)
    }

    @Test
    fun `both chat-native signals qualify and other native apis are excluded`() {
        val parsed = OpenCodeGoModels.parseModels(
            body(
                entry("by-recommended"),
                entry(
                    "by-api-key",
                    mapOf(
                        "recommended_api" to "responses",
                        "api" to """{"chat-completions":"https://example.test/v1"}""",
                    ),
                ),
                entry("responses-only", mapOf("recommended_api" to "responses")),
                entry("messages-only", mapOf("recommended_api" to "messages")),
                entry("no-signal", mapOf("recommended_api" to "")),
            ),
        )

        assertEquals(listOf("by-api-key", "by-recommended"), parsed)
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

        assertEquals(listOf("chatty", "no-type"), parsed)
    }

    @Test
    fun `training, region limits, free suffix and contributor ids are excluded`() {
        val parsed = OpenCodeGoModels.parseModels(
            body(
                entry("clean"),
                entry("trains", mapOf("go" to """{"training":true}""")),
                entry("regioned", mapOf("go" to """{"limited_regions":["us"]}""")),
                entry("open-regions", mapOf("go" to """{"limited_regions":[]}""")),
                entry("some-free"),
                entry("community-contributor-x"),
            ),
        )

        assertEquals(listOf("clean", "open-regions"), parsed)
    }

    @Test
    fun `duplicate ids collapse and blank ids are dropped`() {
        val parsed = OpenCodeGoModels.parseModels(
            body(entry("dup"), entry("dup"), entry(""), """{"capabilities":{"tools":true}}"""),
        )

        assertEquals(listOf("dup"), parsed)
    }

    @Test
    fun `json null and literal null string ids are rejected while eligible siblings parse`() {
        val jsonNullId =
            """{"id":null,"type":"chat","capabilities":{"tools":true},"recommended_api":"chat-completions"}"""

        val parsed = OpenCodeGoModels.parseModels(body(jsonNullId, entry("null"), entry("glm-5.3")))

        assertEquals(listOf("glm-5.3"), parsed)
        assertFalse(parsed.contains("null"))
    }

    @Test
    fun `malformed or non data bodies parse to empty`() {
        assertTrue(OpenCodeGoModels.parseModels("not json").isEmpty())
        assertTrue(OpenCodeGoModels.parseModels("""{"models":[]}""").isEmpty())
        assertTrue(OpenCodeGoModels.parseModels("").isEmpty())
    }

    @Test
    fun `pinned fallback list is the fourteen chat native models from the plan`() {
        assertEquals(
            listOf(
                "glm-5.3",
                "glm-5.3-flash",
                "glm-5.3-fast",
                "glm-5.4",
                "kimi-k3",
                "kimi-k3.1-pro",
                "kimi-k3.1-pro-fast",
                "mimo-v2.6-flash",
                "mimo-v2.6-pro",
                "minimax-m3.1-flash",
                "minimax-m4",
                "hy4",
                "hy4-flash",
                "step-5",
            ),
            OpenCodeGoModels.PINNED_MODELS,
        )
        assertEquals(14, OpenCodeGoModels.PINNED_MODELS.size)
    }

    @Test
    fun `http error falls back to the pinned list`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom fake-key-echo"))

        assertEquals(OpenCodeGoModels.PINNED_MODELS, models.fetch("fake-opencode-key"))
        assertTrue(
            "pinned list must contain the default model",
            OpenCodeGoModels.PINNED_MODELS.contains(LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL),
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
