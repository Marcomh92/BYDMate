package com.bydmate.app.assistant.services

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.BraveSearchClient
import com.bydmate.app.agent.ExaSearchClient
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.cards.CardStager
import com.bydmate.app.assistant.cards.ImageRefStore
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.ShowInfoTool
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Brave image leg of [WebSearchService] (D4): kind IMAGE uses the Brave image endpoint
 * only, gated on a non-blank Brave key; found image URLs are registered in [ImageRefStore]
 * and only opaque refs reach the returned items — a title that is blank, equal to the page
 * or image URL (the Brave client's blank-title substitution), or URL-shaped at all falls
 * back to the source host so no raw URL reaches a model-facing field.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class WebSearchImageResultsTest {

    private class Fixture {
        val settings = mockk<SettingsRepository>()
        val brave = mockk<BraveSearchClient>()
        val exa = mockk<ExaSearchClient>()
        val resolver = mockk<LlmConnectionResolver>()
        val openRouter = mockk<OpenRouterClient>()
        val context: Context = ApplicationProvider.getApplicationContext()
        val imageRefs = ImageRefStore()
        val service = WebSearchService(settings, brave, exa, resolver, openRouter, context, imageRefs)

        var braveKey = ""
        var exaKey = ""
        var imageBody = """{"results":[]}"""

        init {
            coEvery { settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "") } answers { braveKey }
            coEvery { settings.getString(SettingsRepository.KEY_EXA_API_KEY, "") } answers { exaKey }
            coEvery { brave.llmContext(any(), any(), any()) } returns Result.success(WEB_BODY)
            coEvery { brave.newsSearch(any(), any(), any()) } returns Result.success(WEB_BODY)
            coEvery { brave.imageSearch(any(), any(), any()) } answers { Result.success(imageBody) }
            coEvery { exa.search(any(), any()) } returns Result.success(WEB_BODY)
            coEvery { resolver.primary() } returns null
        }

        suspend fun searchImages(query: String = "cats"): WebSearchOutcome =
            service.search(WebSearchRequest(query = query, kind = WebSearchKind.IMAGE))
    }

    @Test
    fun `image kind routes to the brave image endpoint only and registers refs`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"
        f.exaKey = "exa-key"
        f.imageBody = """{"results":[{"title":"Sleeping cat","url":"https://www.example.com/cat","image":"https://img.example.com/cat.jpg"}]}"""

        val outcome = f.searchImages() as WebSearchOutcome.Results

        assertEquals("brave", outcome.backend)
        val item = outcome.items.single()
        assertEquals("Sleeping cat", item.title)
        assertEquals("example.com", item.source)
        assertEquals("", item.snippet)
        assertNull(item.age)
        assertEquals("i1", item.imageRef)
        val entry = f.imageRefs.resolve("i1")!!
        assertEquals("https://img.example.com/cat.jpg", entry.url)
        assertEquals("example.com", entry.sourceHost)
        assertEquals("Sleeping cat", entry.title)
        assertNoUrl("item title", item.title)
        assertNoUrl("item source", item.source)
        assertNoUrl("item snippet", item.snippet)
        coVerify(exactly = 1) { f.brave.imageSearch("brave-key", "cats", any()) }
        coVerify(exactly = 0) { f.brave.llmContext(any(), any(), any()) }
        coVerify(exactly = 0) { f.brave.newsSearch(any(), any(), any()) }
        coVerify(exactly = 0) { f.exa.search(any(), any()) }
        coVerify(exactly = 0) { f.resolver.primary() }
    }

    @Test
    fun `missing or whitespace brave key is unavailable for images with no backend call`() = runTest {
        val f = Fixture()
        f.exaKey = "exa-key"

        assertEquals(WebSearchOutcome.Failure(PortFailure.UNAVAILABLE), f.searchImages())

        f.braveKey = "   "
        assertEquals(WebSearchOutcome.Failure(PortFailure.UNAVAILABLE), f.searchImages())

        coVerify(exactly = 0) { f.brave.imageSearch(any(), any(), any()) }
        coVerify(exactly = 0) { f.brave.llmContext(any(), any(), any()) }
        coVerify(exactly = 0) { f.brave.newsSearch(any(), any(), any()) }
        coVerify(exactly = 0) { f.exa.search(any(), any()) }
        coVerify(exactly = 0) { f.resolver.primary() }
    }

    @Test
    fun `failed brave image request is unavailable and never falls through`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"
        f.exaKey = "exa-key"
        coEvery { f.brave.imageSearch(any(), any(), any()) } returns Result.failure(IOException("down"))

        assertEquals(WebSearchOutcome.Failure(PortFailure.UNAVAILABLE), f.searchImages())
        coVerify(exactly = 1) { f.brave.imageSearch(any(), any(), any()) }
        coVerify(exactly = 0) { f.brave.llmContext(any(), any(), any()) }
        coVerify(exactly = 0) { f.exa.search(any(), any()) }
        coVerify(exactly = 0) { f.resolver.primary() }
    }

    @Test
    fun `blank image query fails as failed before any backend call`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"

        assertEquals(
            WebSearchOutcome.Failure(PortFailure.FAILED),
            f.searchImages(query = "   "),
        )
        coVerify(exactly = 0) { f.brave.imageSearch(any(), any(), any()) }
    }

    @Test
    fun `empty and unparseable image bodies are empty successes`() = runTest {
        val empty = Fixture()
        empty.braveKey = "brave-key"
        empty.imageBody = """{"results":[]}"""
        val emptyOutcome = empty.searchImages() as WebSearchOutcome.Results
        assertEquals("brave", emptyOutcome.backend)
        assertTrue(emptyOutcome.items.isEmpty())

        val broken = Fixture()
        broken.braveKey = "brave-key"
        broken.imageBody = "not json at all"
        val brokenOutcome = broken.searchImages() as WebSearchOutcome.Results
        assertEquals("brave", brokenOutcome.backend)
        assertTrue(brokenOutcome.items.isEmpty())
    }

    @Test
    fun `blank or URL-shaped image titles fall back to the source host`() = runTest {
        // Each row attacks a distinct predicate of the title sanitizer: blank, whitespace-only
        // (trimmed to blank), equal to the page URL (the Brave parser blank-title
        // substitution), equal to the image URL, a bare URL, a title merely containing a URL
        // (the `contains("://")` predicate, not a prefix check), and data: values in lower and
        // upper case (the ignoreCase `data:` predicate). The stored entry title must be
        // sanitized the same way, and no raw URL may appear in any item field.
        val cases = listOf(
            Triple("blank title", "", "https://www.example.com/page"),
            Triple("title is whitespace", "   ", "https://www.example.com/page"),
            Triple("title equal to page url", "https://www.example.com/page?x=1", "https://www.example.com/page?x=1"),
            Triple("title equal to image url", "https://img.example.com/cat.jpg", "https://www.example.com/page"),
            Triple("title is another url", "https://cdn.example.org/other.jpg", "https://www.example.com/page"),
            Triple("title contains a url", "photo at https://cdn.example.org/x.jpg", "https://www.example.com/page"),
            Triple("title is a data uri", "data:image/png;base64,AAAA", "https://www.example.com/page"),
            Triple("title is an upper-case data uri", "DATA:image/png;base64,AAAA", "https://www.example.com/page"),
        )
        for ((name, title, pageUrl) in cases) {
            val f = Fixture()
            f.braveKey = "brave-key"
            f.imageBody = """{"results":[{"title":"$title","url":"$pageUrl","image":"https://img.example.com/cat.jpg"}]}"""

            val item = (f.searchImages() as WebSearchOutcome.Results).items.single()

            assertEquals("$name: title falls back to the page host", "example.com", item.title)
            assertEquals("$name: source is the page host", "example.com", item.source)
            assertEquals("$name: snippet stays empty", "", item.snippet)
            assertNoUrl("$name title", item.title)
            assertNoUrl("$name source", item.source)
            assertEquals("$name: stored entry title is sanitized", "example.com", f.imageRefs.resolve(item.imageRef!!)!!.title)
        }
    }

    @Test
    fun `entries without a usable http image url are skipped and refs stay sequential`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"
        f.imageBody = """
            {"results":[
              {"title":"Ftp image","url":"https://example.com/a","image":"ftp://img.example.com/a.jpg"},
              {"title":"Missing image","url":"https://example.com/b","image":""},
              {"title":"Relative image","url":"https://example.com/c","image":"/img/c.jpg"},
              {"title":"First kept","url":"https://example.com/d","image":"https://img.example.com/d.jpg"},
              {"title":"Second kept","url":"","image":"https://www.img.example.net/e.jpg"}
            ]}
        """.trimIndent()

        val items = (f.searchImages() as WebSearchOutcome.Results).items

        assertEquals(listOf("First kept", "Second kept"), items.map { it.title })
        assertEquals(listOf("i1", "i2"), items.map { it.imageRef })
        assertEquals(
            "source falls back to the image host when the page url has none",
            "img.example.net",
            items[1].source,
        )
    }

    @Test
    fun `text web results carry no image ref after the image wiring`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"

        val outcome = f.service.search(WebSearchRequest(query = "roadworks")) as WebSearchOutcome.Results

        assertEquals("brave", outcome.backend)
        assertNull(outcome.items.single().imageRef)
        coVerify(exactly = 0) { f.brave.imageSearch(any(), any(), any()) }
    }

    @Test
    fun `image ref produced by an image search stages on a card sharing the same store`() = runTest {
        val f = Fixture()
        f.braveKey = "brave-key"
        f.imageBody = """{"results":[{"title":"Sleeping cat","url":"https://www.example.com/cat","image":"https://img.example.com/cat.jpg"}]}"""

        val ref = (f.searchImages() as WebSearchOutcome.Results).items.single().imageRef!!
        assertEquals("https://img.example.com/cat.jpg", f.imageRefs.resolve(ref)!!.url)

        val scope = ScopeFixture()
        val stager = CardStager().apply { startTurn() }
        val tool = ShowInfoTool(imageRefs = f.imageRefs)
        val result = tool.execute(
            validatedArgs(tool, """{"title":"Cat","image_ref":"$ref"}"""),
            scope.context(stager = stager),
        )

        assertEquals("staged", result.status)
        assertEquals(ref, (stager.stagedCards().single() as InfoCard).imageRef)
    }

    private fun assertNoUrl(field: String, value: String) {
        assertTrue("$field must not contain a raw url: $value", !value.contains("://") && !value.contains("http"))
    }

    private companion object {
        const val WEB_BODY: String =
            """{"results":[{"title":"Roadworks on the A10","url":"https://www.example.com/a10","text":"Delays","age":"1 day"}]}"""
    }
}
