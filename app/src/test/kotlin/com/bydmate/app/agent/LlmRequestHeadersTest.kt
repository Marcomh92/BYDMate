package com.bydmate.app.agent

import com.bydmate.app.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the per-slot header contract: only OpenCode Go carries a session header and its own UA. */
class LlmRequestHeadersTest {

    private fun conn(id: String) = LlmConnection(id, id, "https://$id/v1", "fake-key-$id", "m-$id")

    @Test
    fun `opencode go gets ses header without hyphens and the app user agent`() {
        val headers = LlmRequestHeaders.forConnection(
            conn(LlmConnectionResolver.ID_OPENCODE_GO),
            "123e4567-e89b-12d3-a456-426614174000",
        )

        assertEquals(2, headers.size)
        assertEquals(
            "ses_123e4567e89b12d3a456426614174000",
            headers[LlmRequestHeaders.OPENCODE_GO_SESSION],
        )
        assertEquals(
            "BYDMate/${BuildConfig.VERSION_NAME} (Android; voice-assistant)",
            headers[LlmRequestHeaders.USER_AGENT],
        )
        assertFalse("the key never rides in the header map", headers.values.any { it.contains("fake-key") })
    }

    @Test
    fun `opencode go carries the same headers on every wire protocol`() {
        for (protocol in LlmWireProtocol.entries) {
            val conn = LlmConnection(
                id = LlmConnectionResolver.ID_OPENCODE_GO,
                label = "OpenCode Go",
                baseUrl = "https://opencode.ai/inference/go/openai/v1",
                apiKey = "fake-key",
                model = "m-$protocol",
                protocol = protocol,
            )
            val headers = LlmRequestHeaders.forConnection(conn, "conv-1")
            assertEquals(protocol.name, 2, headers.size)
            assertEquals(
                protocol.name,
                "ses_conv1",
                headers[LlmRequestHeaders.OPENCODE_GO_SESSION],
            )
            assertEquals(
                protocol.name,
                "BYDMate/${BuildConfig.VERSION_NAME} (Android; voice-assistant)",
                headers[LlmRequestHeaders.USER_AGENT],
            )
        }
    }

    @Test
    fun `every other slot gets an empty map so requests stay byte identical`() {
        for (id in listOf(
            LlmConnectionResolver.ID_OPENROUTER,
            LlmConnectionResolver.ID_GOOGLE,
            LlmConnectionResolver.ID_CUSTOM,
            "zai",
            "unknown-slot",
        )) {
            assertTrue(id, LlmRequestHeaders.forConnection(conn(id), "conv-1").isEmpty())
        }
    }

    @Test
    fun `null and blank session ids generate a fresh ses uuid each call`() {
        val opencode = conn(LlmConnectionResolver.ID_OPENCODE_GO)
        val first = LlmRequestHeaders.forConnection(opencode, null)[LlmRequestHeaders.OPENCODE_GO_SESSION]
        val second = LlmRequestHeaders.forConnection(opencode, "   ")[LlmRequestHeaders.OPENCODE_GO_SESSION]

        assertTrue(first!!.matches(Regex("ses_[0-9a-f]{32}")))
        assertTrue(second!!.matches(Regex("ses_[0-9a-f]{32}")))
        assertFalse("each null call must mint a different id", first == second)
    }

    @Test
    fun `session header is capped at 256 characters including the prefix`() {
        val headers = LlmRequestHeaders.forConnection(
            conn(LlmConnectionResolver.ID_OPENCODE_GO),
            "a".repeat(400),
        )

        val value = headers[LlmRequestHeaders.OPENCODE_GO_SESSION]!!
        assertEquals(256, value.length)
        assertTrue(value.startsWith("ses_"))
    }

    @Test
    fun `same session id yields the same header so retries stay on one cache key`() {
        val opencode = conn(LlmConnectionResolver.ID_OPENCODE_GO)

        assertEquals(
            LlmRequestHeaders.forConnection(opencode, "conv-9"),
            LlmRequestHeaders.forConnection(opencode, "conv-9"),
        )
        assertTrue(
            LlmRequestHeaders.forConnection(opencode, "conv-9")[LlmRequestHeaders.OPENCODE_GO_SESSION]!!
                .startsWith("ses_conv9"),
        )
    }
}
