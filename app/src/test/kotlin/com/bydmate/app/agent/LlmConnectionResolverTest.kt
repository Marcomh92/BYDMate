package com.bydmate.app.agent

import com.bydmate.app.R
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LlmConnectionResolverTest {

    private val settings = mockk<SettingsRepository>()
    private val resolver = LlmConnectionResolver(settings)

    private fun stub(vararg pairs: Pair<String, String>) {
        coEvery { settings.getString(any(), any()) } answers {
            pairs.toMap()[firstArg()] ?: secondArg()
        }
    }

    @Test
    fun `openrouter configured when key and model set`() = runTest {
        stub(
            SettingsRepository.KEY_OPENROUTER_API_KEY to "sk-or-1",
            SettingsRepository.KEY_OPENROUTER_MODEL to "z-ai/glm-4.6",
        )
        val c = resolver.get(LlmConnectionResolver.ID_OPENROUTER)!!
        assertEquals("OpenRouter", c.label)
        assertEquals("https://openrouter.ai/api/v1", c.baseUrl)
        assertEquals("z-ai/glm-4.6", c.model)
    }

    @Test
    fun `openrouter without model is not configured`() = runTest {
        stub(SettingsRepository.KEY_OPENROUTER_API_KEY to "sk-or-1")
        assertNull(resolver.get(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `google needs only a key and defaults to gemini-3_5-flash-lite`() = runTest {
        stub(SettingsRepository.KEY_GOOGLE_API_KEY to "g")
        val c = resolver.get(LlmConnectionResolver.ID_GOOGLE)
        assertEquals(
            LlmConnection(
                id = "google",
                label = "Google",
                baseUrl = LlmConnectionResolver.GOOGLE_BASE_URL,
                apiKey = "g",
                model = LlmConnectionResolver.DEFAULT_GOOGLE_MODEL,
            ),
            c,
        )
        assertEquals("https://generativelanguage.googleapis.com/v1beta/openai", c!!.baseUrl)
        assertEquals("gemini-3.5-flash-lite", c.model)
    }

    @Test
    fun `google uses custom model when configured`() = runTest {
        stub(
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
            SettingsRepository.KEY_GOOGLE_MODEL to "gemini-4-hydrogen",
        )
        assertEquals("gemini-4-hydrogen", resolver.get(LlmConnectionResolver.ID_GOOGLE)!!.model)
    }

    @Test
    fun `google without key is not configured`() = runTest {
        stub(SettingsRepository.KEY_GOOGLE_MODEL to "gemini-4-hydrogen")
        assertNull(resolver.get(LlmConnectionResolver.ID_GOOGLE))
    }

    @Test
    fun `opencode go needs only a key and defaults to the flash model`() = runTest {
        stub(SettingsRepository.KEY_OPENCODE_GO_API_KEY to "oc-key")
        val c = resolver.get(LlmConnectionResolver.ID_OPENCODE_GO)
        assertEquals(
            LlmConnection(
                id = "opencode_go",
                label = "OpenCode Go",
                baseUrl = LlmConnectionResolver.OPENCODE_GO_BASE_URL,
                apiKey = "oc-key",
                model = LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL,
            ),
            c,
        )
        assertEquals("https://opencode.ai/inference/go/openai/v1", c!!.baseUrl)
        assertEquals("glm-5.3-flash", c.model)
    }

    @Test
    fun `opencode go uses the stored model when one is set`() = runTest {
        stub(
            SettingsRepository.KEY_OPENCODE_GO_API_KEY to "oc-key",
            SettingsRepository.KEY_OPENCODE_GO_MODEL to "kimi-k3",
        )
        assertEquals("kimi-k3", resolver.get(LlmConnectionResolver.ID_OPENCODE_GO)!!.model)
    }

    @Test
    fun `opencode go maps each stored protocol to its wire base url`() = runTest {
        val cases = listOf(
            Triple("chat-completions", LlmWireProtocol.CHAT_COMPLETIONS, LlmConnectionResolver.OPENCODE_GO_BASE_URL),
            Triple("responses", LlmWireProtocol.RESPONSES, LlmConnectionResolver.OPENCODE_GO_BASE_URL),
            Triple("messages", LlmWireProtocol.MESSAGES, LlmConnectionResolver.OPENCODE_GO_ANTHROPIC_BASE_URL),
            Triple(
                "generate-content",
                LlmWireProtocol.GENERATE_CONTENT,
                LlmConnectionResolver.OPENCODE_GO_GEMINI_BASE_URL,
            ),
        )
        for ((stored, protocol, baseUrl) in cases) {
            stub(
                SettingsRepository.KEY_OPENCODE_GO_API_KEY to "oc-key",
                SettingsRepository.KEY_OPENCODE_GO_MODEL to "catalog-model",
                SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL to stored,
            )
            val c = resolver.get(LlmConnectionResolver.ID_OPENCODE_GO)!!
            assertEquals("stored $stored", protocol, c.protocol)
            assertEquals("stored $stored", baseUrl, c.baseUrl)
            assertEquals("catalog-model", c.model)
        }
        assertEquals(
            "https://opencode.ai/inference/go/anthropic/v1",
            LlmConnectionResolver.OPENCODE_GO_ANTHROPIC_BASE_URL,
        )
        assertEquals(
            "https://opencode.ai/inference/go/google/v1beta",
            LlmConnectionResolver.OPENCODE_GO_GEMINI_BASE_URL,
        )
    }

    @Test
    fun `opencode go blank or unknown stored protocol falls back to chat completions`() = runTest {
        for (stored in listOf("", "interactions", "   ")) {
            stub(
                SettingsRepository.KEY_OPENCODE_GO_API_KEY to "oc-key",
                SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL to stored,
            )
            val c = resolver.get(LlmConnectionResolver.ID_OPENCODE_GO)!!
            assertEquals("stored '$stored'", LlmWireProtocol.CHAT_COMPLETIONS, c.protocol)
            assertEquals("stored '$stored'", LlmConnectionResolver.OPENCODE_GO_BASE_URL, c.baseUrl)
        }
        // Wire names are case-insensitive and trimmed before matching.
        stub(
            SettingsRepository.KEY_OPENCODE_GO_API_KEY to "oc-key",
            SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL to " Responses ",
        )
        assertEquals(
            LlmWireProtocol.RESPONSES,
            resolver.get(LlmConnectionResolver.ID_OPENCODE_GO)!!.protocol,
        )
    }

    @Test
    fun `non opencode slots always resolve to the chat completions protocol`() = runTest {
        stub(
            SettingsRepository.KEY_OPENROUTER_API_KEY to "sk",
            SettingsRepository.KEY_OPENROUTER_MODEL to "m",
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://x/v1",
            SettingsRepository.KEY_CUSTOM_API_KEY to "ck",
            SettingsRepository.KEY_CUSTOM_MODEL to "cm",
            SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL to "messages",
        )
        assertEquals(
            LlmWireProtocol.CHAT_COMPLETIONS,
            resolver.get(LlmConnectionResolver.ID_OPENROUTER)!!.protocol,
        )
        assertEquals(
            LlmWireProtocol.CHAT_COMPLETIONS,
            resolver.get(LlmConnectionResolver.ID_GOOGLE)!!.protocol,
        )
        assertEquals(
            LlmWireProtocol.CHAT_COMPLETIONS,
            resolver.get(LlmConnectionResolver.ID_CUSTOM)!!.protocol,
        )
    }

    @Test
    fun `opencode go without a key is not configured even with a model`() = runTest {
        stub(SettingsRepository.KEY_OPENCODE_GO_MODEL to "kimi-k3")
        assertNull(resolver.get(LlmConnectionResolver.ID_OPENCODE_GO))
    }

    @Test
    fun `opencode go resolves as primary and fallback when selected`() = runTest {
        stub(
            SettingsRepository.KEY_AGENT_PRIMARY_CONN to LlmConnectionResolver.ID_OPENCODE_GO,
            SettingsRepository.KEY_AGENT_FALLBACK_CONN to LlmConnectionResolver.ID_GOOGLE,
            SettingsRepository.KEY_OPENCODE_GO_API_KEY to "oc-key",
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
        )
        assertEquals(LlmConnectionResolver.ID_OPENCODE_GO, resolver.primary()!!.id)
        assertEquals(LlmConnectionResolver.ID_GOOGLE, resolver.fallback()!!.id)
    }

    @Test
    fun `custom needs url key and model, trailing slash trimmed, blank name defaults`() = runTest {
        stub(
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://api.deepseek.com/v1/",
            SettingsRepository.KEY_CUSTOM_API_KEY to "dk",
            SettingsRepository.KEY_CUSTOM_MODEL to "deepseek-chat",
        )
        val c = resolver.get(LlmConnectionResolver.ID_CUSTOM)!!
        assertEquals("https://api.deepseek.com/v1", c.baseUrl)
        // C3: without injected AppStrings the English fallback is used, never a hardcoded locale word.
        assertEquals(LlmConnectionResolver.FALLBACK_CUSTOM_LABEL, c.label)
        assertEquals("Custom", c.label)
    }

    @Test
    fun `custom blank name reads the localized resource when strings are injected`() = runTest {
        stub(
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://api.deepseek.com/v1",
            SettingsRepository.KEY_CUSTOM_API_KEY to "dk",
            SettingsRepository.KEY_CUSTOM_MODEL to "deepseek-chat",
        )
        val strings = mockk<AppStrings> {
            every { get(R.string.assistant_connection_custom_default) } returns "LOCALISED_LABEL"
        }
        resolver.injectStrings(strings)

        assertEquals("LOCALISED_LABEL", resolver.get(LlmConnectionResolver.ID_CUSTOM)!!.label)
    }

    @Test
    fun `custom configured name wins over the default label`() = runTest {
        stub(
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://api.deepseek.com/v1",
            SettingsRepository.KEY_CUSTOM_API_KEY to "dk",
            SettingsRepository.KEY_CUSTOM_MODEL to "deepseek-chat",
            SettingsRepository.KEY_CUSTOM_NAME to "My router",
        )
        assertEquals("My router", resolver.get(LlmConnectionResolver.ID_CUSTOM)!!.label)
    }

    @Test
    fun `custom without model is not configured`() = runTest {
        stub(
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://x/v1",
            SettingsRepository.KEY_CUSTOM_API_KEY to "k",
        )
        assertNull(resolver.get(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test
    fun `primary defaults to openrouter when key unset`() = runTest {
        stub(
            SettingsRepository.KEY_OPENROUTER_API_KEY to "sk",
            SettingsRepository.KEY_OPENROUTER_MODEL to "m",
        )
        assertEquals(LlmConnectionResolver.ID_OPENROUTER, resolver.primary()!!.id)
    }

    @Test
    fun `primary falls back to the only configured slot when the chosen one is unset (#172)`() = runTest {
        stub(
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://routerai.ru/v1",
            SettingsRepository.KEY_CUSTOM_API_KEY to "k",
            SettingsRepository.KEY_CUSTOM_MODEL to "m",
        )
        assertEquals(LlmConnectionResolver.ID_CUSTOM, resolver.primary()!!.id)
    }

    @Test
    fun `primary falls back when the chosen slot is not configured`() = runTest {
        stub(
            SettingsRepository.KEY_AGENT_PRIMARY_CONN to LlmConnectionResolver.ID_OPENROUTER,
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
        )
        assertEquals(LlmConnectionResolver.ID_GOOGLE, resolver.primary()!!.id)
    }

    @Test
    fun `primary resolves google when selected and configured`() = runTest {
        stub(
            SettingsRepository.KEY_AGENT_PRIMARY_CONN to LlmConnectionResolver.ID_GOOGLE,
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
        )
        assertEquals(LlmConnectionResolver.ID_GOOGLE, resolver.primary()!!.id)
    }

    @Test
    fun `fallback null when same as primary or unconfigured`() = runTest {
        stub(
            SettingsRepository.KEY_AGENT_PRIMARY_CONN to LlmConnectionResolver.ID_GOOGLE,
            SettingsRepository.KEY_AGENT_FALLBACK_CONN to LlmConnectionResolver.ID_GOOGLE,
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
        )
        assertNull(resolver.fallback())
    }

    @Test
    fun `fallback resolves distinct configured connection`() = runTest {
        stub(
            SettingsRepository.KEY_AGENT_PRIMARY_CONN to LlmConnectionResolver.ID_GOOGLE,
            SettingsRepository.KEY_AGENT_FALLBACK_CONN to LlmConnectionResolver.ID_OPENROUTER,
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
            SettingsRepository.KEY_OPENROUTER_API_KEY to "sk",
            SettingsRepository.KEY_OPENROUTER_MODEL to "m",
        )
        assertEquals(LlmConnectionResolver.ID_OPENROUTER, resolver.fallback()!!.id)
    }

    @Test
    fun `configured lists all configured connections in fixed slot order`() = runTest {
        stub(
            SettingsRepository.KEY_OPENROUTER_API_KEY to "sk",
            SettingsRepository.KEY_OPENROUTER_MODEL to "or-m",
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
            SettingsRepository.KEY_OPENCODE_GO_API_KEY to "oc",
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://x/v1",
            SettingsRepository.KEY_CUSTOM_API_KEY to "ck",
            SettingsRepository.KEY_CUSTOM_MODEL to "cm",
        )
        assertEquals(
            listOf(
                LlmConnectionResolver.ID_OPENROUTER,
                LlmConnectionResolver.ID_GOOGLE,
                LlmConnectionResolver.ID_OPENCODE_GO,
                LlmConnectionResolver.ID_CUSTOM,
            ),
            resolver.configured().map { it.id },
        )
    }

    @Test
    fun `unmigrated zai key alone leaves configured empty and get zai null`() = runTest {
        stub(SettingsRepository.KEY_ZAI_API_KEY to "zk")
        assertEquals(emptyList<LlmConnection>(), resolver.configured())
        assertNull(resolver.get("zai"))
    }
}
