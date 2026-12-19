package com.bydmate.app.assistant.services

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.BraveSearchClient
import com.bydmate.app.agent.ExaSearchClient
import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.WebSearchKind
import com.bydmate.app.assistant.ports.WebSearchOutcome
import com.bydmate.app.assistant.ports.WebSearchRequest
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Brave → Exa → connection fallback chain of [WebSearchService] (Section 4.7, AV-13):
 * a failing leg falls through, a successful empty answer stops the chain, and with neither key
 * nor an OpenRouter primary the search is unavailable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class WebSearchServiceTest {

    private class Fixture {
        val settings = mockk<SettingsRepository>()
        val brave = mockk<BraveSearchClient>()
        val exa = mockk<ExaSearchClient>()
        val resolver = mockk<LlmConnectionResolver>()
        val openRouter = mockk<OpenRouterClient>()
        val context: Context = ApplicationProvider.getApplicationContext()
        val service = WebSearchService(settings, brave, exa, resolver, openRouter, context)

        var braveKey = ""
        var exaKey = ""

        init {
            coEvery { settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "") } answers { braveKey }
            coEvery { settings.getString(SettingsRepository.KEY_EXA_API_KEY, "") } answers { exaKey }
            coEvery { brave.llmContext(any(), any(), any()) } returns Result.success(BRAVE_BODY)
            coEvery { brave.newsSearch(any(), any(), any()) } returns Result.success(BRAVE_BODY)
            coEvery { exa.search(any(), any()) } returns Result.success(BRAVE_BODY)
            coEvery { resolver.primary() } returns null
        }

        fun openRouterPrimary() {
            coEvery { resolver.primary() } returns LlmConnection(
                id = LlmConnectionResolver.ID_OPENROUTER,
                label = "OpenRouter",
                baseUrl = "https://openrouter.ai/api/v1",
                apiKey = "or-key",
                model = "openai/gpt-5",
            )
        }
    }

    @Test
    fun `brave answers first and its items are parsed with the host as source`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"

        val outcome = f.service.search(WebSearchRequest(query = "roadworks")) as WebSearchOutcome.Results

        assertEquals("brave", outcome.backend)
        val item = outcome.items.single()
        assertEquals("Roadworks on the A10", item.title)
        assertEquals("example.com", item.source)
        assertEquals("1 day", item.age)
        coVerify(exactly = 0) { f.exa.search(any(), any()) }
    }

    @Test
    fun `a failing brave leg falls through to exa`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"
        f.exaKey = "exa-key"
        coEvery { f.brave.llmContext(any(), any(), any()) } returns
            Result.failure(RuntimeException("brave down"))

        val outcome = f.service.search(WebSearchRequest(query = "roadworks")) as WebSearchOutcome.Results

        assertEquals("exa", outcome.backend)
        assertEquals(1, outcome.items.size)
    }

    @Test
    fun `a successful empty brave answer stops the chain`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"
        f.exaKey = "exa-key"
        coEvery { f.brave.llmContext(any(), any(), any()) } returns Result.success("""{"results":[]}""")

        val outcome = f.service.search(WebSearchRequest(query = "nothing")) as WebSearchOutcome.Results

        assertEquals("brave", outcome.backend)
        assertTrue(outcome.items.isEmpty())
        coVerify(exactly = 0) { f.exa.search(any(), any()) }
    }

    @Test
    fun `news queries use the brave news leg`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"

        val outcome = f.service.search(
            WebSearchRequest(query = "elections", kind = WebSearchKind.NEWS),
        ) as WebSearchOutcome.Results

        assertEquals("brave", outcome.backend)
        coVerify(exactly = 1) { f.brave.newsSearch(any(), any(), any()) }
        coVerify(exactly = 0) { f.brave.llmContext(any(), any(), any()) }
    }

    @Test
    fun `without keys and without an OpenRouter primary the search is unavailable`() = runTest {
        val f = Fixture()
        coEvery { f.resolver.primary() } returns LlmConnection(
            id = "google",
            label = "Google",
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "key",
            model = "model",
        )

        assertEquals(
            WebSearchOutcome.Failure(PortFailure.UNAVAILABLE),
            f.service.search(WebSearchRequest(query = "roadworks")),
        )
        coVerify(exactly = 0) { f.brave.llmContext(any(), any(), any()) }
        coVerify(exactly = 0) { f.exa.search(any(), any()) }
    }

    @Test
    fun `a blank query fails without touching any backend`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"

        assertEquals(
            WebSearchOutcome.Failure(PortFailure.FAILED),
            f.service.search(WebSearchRequest(query = "  ")),
        )
        coVerify(exactly = 0) { f.brave.llmContext(any(), any(), any()) }
        coVerify(exactly = 0) { f.exa.search(any(), any()) }
    }

    @Test
    fun `openrouter primary runs the connection leg with the web search tool`() = runTest {
        val f = Fixture()
        f.openRouterPrimary()
        var capturedTools: JSONArray? = null
        var capturedMessages: JSONArray? = null
        coEvery { f.openRouter.chatRaw(any(), any(), any(), any(), any(), any()) } coAnswers {
            capturedMessages = arg(3)
            capturedTools = arg(4)
            Result.success(JSONObject().put("content", "Roadworks until Friday"))
        }

        val outcome = f.service.search(WebSearchRequest(query = "roadworks")) as WebSearchOutcome.Results

        assertEquals("connection", outcome.backend)
        val item = outcome.items.single()
        assertEquals("Web search summary", item.title)
        assertEquals("connection", item.source)
        assertEquals("Roadworks until Friday", item.snippet)
        assertTrue(
            "the server-side web search tool was offered: $capturedTools",
            capturedTools.toString().contains("openrouter:web_search"),
        )
        assertTrue(capturedMessages.toString().contains("roadworks"))
        coVerify(exactly = 0) { f.brave.llmContext(any(), any(), any()) }
        coVerify(exactly = 0) { f.exa.search(any(), any()) }
    }

    @Test
    fun `openrouter connection leg failure or blank content is unavailable`() = runTest {
        val f = Fixture()
        f.openRouterPrimary()
        coEvery { f.openRouter.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.failure(IOException("chat failed"))

        assertEquals(
            WebSearchOutcome.Failure(PortFailure.UNAVAILABLE),
            f.service.search(WebSearchRequest(query = "roadworks")),
        )

        coEvery { f.openRouter.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject().put("content", "   "))
        assertEquals(
            WebSearchOutcome.Failure(PortFailure.UNAVAILABLE),
            f.service.search(WebSearchRequest(query = "roadworks")),
        )
        coVerify(exactly = 0) { f.brave.llmContext(any(), any(), any()) }
        coVerify(exactly = 0) { f.exa.search(any(), any()) }
    }

    @Test
    fun `an unparseable brave body is an empty success, not a crash`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"
        coEvery { f.brave.llmContext(any(), any(), any()) } returns Result.success("not json at all")

        val outcome = f.service.search(WebSearchRequest(query = "x")) as WebSearchOutcome.Results

        assertTrue(outcome.items.isEmpty())
    }

    private companion object {
        const val BRAVE_BODY: String =
            """{"results":[{"title":"Roadworks on the A10","url":"https://www.example.com/a10","text":"Delays","age":"1 day"}]}"""
    }
}
