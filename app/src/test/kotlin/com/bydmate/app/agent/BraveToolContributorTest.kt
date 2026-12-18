package com.bydmate.app.agent

import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract of [BraveToolContributor]: key gating, the four MCP tool schemas, execution mapping,
 * compact English failure JSON `{error, hint}` (no secrets), and the [AgentTools] miss taxonomy for
 * key-gated packs. Tier T2: one test per distinct branch.
 */
@Suppress("LargeClass") // one contributor harness for all four pack tools, every branch side by side
class BraveToolContributorTest {

    private val dao = FakeSettingsDao()
    private val settings = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
    private val search = mockk<BraveSearchClient>()

    private fun contributor() = BraveToolContributor(search, settings)

    private fun keyed() {
        dao.map[SettingsRepository.KEY_BRAVE_API_KEY] = "brave-key"
    }

    private fun call(name: String) = AgentToolCall("1", name, "{}")

    private fun schemaNames(): List<String> =
        contributor().schemas().map { it.getJSONObject("function").getString("name") }

    private fun schema(name: String): JSONObject =
        contributor().schemas().first { it.getJSONObject("function").getString("name") == name }
            .getJSONObject("function")

    // A1: validation/error results are exactly {error, hint} — the original literal plus a
    // non-blank corrective hint, never a renamed key or a message field.
    private fun assertErrorOnly(out: String?, literal: String) {
        val json = JSONObject(out!!)
        assertEquals(literal, json.getString("error"))
        assertTrue("hint for <$literal> must be non-blank", json.getString("hint").isNotBlank())
        assertEquals("error result must carry only error+hint: $out", 2, json.length())
    }

    // --- identity ---

    @Test fun `key is brave and the pack stays out of automation`() {
        assertEquals("brave", contributor().key)
        assertFalse(contributor().offeredInAutomation)
    }

    @Test fun `available follows the trimmed key`() = runTest {
        keyed()
        assertTrue(contributor().available())
        dao.map[SettingsRepository.KEY_BRAVE_API_KEY] = "   "
        assertFalse(contributor().available())
        dao.map.remove(SettingsRepository.KEY_BRAVE_API_KEY)
        assertFalse(contributor().available())
    }

    @Test fun `available is false when the settings read throws`() = runTest {
        val broken = mockk<SettingsRepository>()
        coEvery { broken.getString(any(), any()) } throws RuntimeException("db gone")
        assertFalse(BraveToolContributor(search, broken).available())
    }

    @Test fun `available propagates cancellation`() = runTest {
        val cancelling = mockk<SettingsRepository>()
        coEvery { cancelling.getString(any(), any()) } throws CancellationException("stop")
        try {
            BraveToolContributor(search, cancelling).available()
            assertTrue("expected CancellationException", false)
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }

    // --- schemas ---

    @Test fun `schemas list exactly the four brave tools and never brave_place_search`() {
        assertEquals(
            listOf(
                "brave_local_search",
                "brave_news_search",
                "brave_video_search",
                "brave_image_search",
            ),
            schemaNames(),
        )
        assertFalse("brave_place_search must not be supported", contributor().supports("brave_place_search"))
        assertFalse("brave_web_search must not be supported", contributor().supports("brave_web_search"))
        assertFalse("brave_llm_context must not be supported", contributor().supports("brave_llm_context"))
        assertFalse("brave_answers must not be supported", contributor().supports("brave_answers"))
        assertFalse("brave_summarizer must not be supported", contributor().supports("brave_summarizer"))
    }

    @Test fun `supports agrees with schemas`() {
        val c = contributor()
        schemaNames().forEach { assertTrue(it, c.supports(it)) }
        assertFalse(c.supports("web_search"))
        assertFalse(c.supports("brave_web_search"))
        assertFalse(c.supports("find_on_route"))
    }

    @Test fun `web-style tools require query and carry the shared option params`() {
        listOf("brave_local_search", "brave_news_search", "brave_video_search", "brave_image_search").forEach { name ->
            val fn = schema(name)
            val props = fn.getJSONObject("parameters").getJSONObject("properties")
            assertEquals(listOf("query"), fn.getJSONObject("parameters").getJSONArray("required").let { arr ->
                (0 until arr.length()).map { arr.getString(it) }
            })
            assertTrue(props.has("query"))
            assertTrue(props.has("count"))
            assertTrue(props.has("country"))
            assertTrue(props.has("search_lang"))
            assertTrue(props.has("safesearch"))
        }
        // freshness + ui_lang + spellcheck ship on local/news/video; image search drops
        // freshness and ui_lang but keeps spellcheck (upstream parameter matrix).
        listOf("brave_local_search", "brave_news_search", "brave_video_search").forEach { name ->
            val props = schema(name).getJSONObject("parameters").getJSONObject("properties")
            assertTrue("$name must carry freshness", props.has("freshness"))
            assertTrue("$name must carry ui_lang", props.has("ui_lang"))
            assertTrue("$name must carry spellcheck", props.has("spellcheck"))
        }
        val image = schema("brave_image_search").getJSONObject("parameters").getJSONObject("properties")
        assertFalse(image.has("freshness"))
        assertFalse("image search has no ui_lang, as upstream", image.has("ui_lang"))
        assertTrue("image search must carry spellcheck", image.has("spellcheck"))
    }

    @Test fun `brave pack schema descriptions pin the upstream defaults and ranges`() {
        fun props(name: String) = schema(name).getJSONObject("parameters").getJSONObject("properties")
        fun desc(name: String, prop: String) = props(name).getJSONObject(prop).getString("description")
        assertEquals("Results 1-20, default 10", desc("brave_local_search", "count"))
        assertEquals(
            "Safesearch: off|moderate|strict, default moderate",
            desc("brave_local_search", "safesearch"),
        )
        assertEquals("Spellcheck, default true", desc("brave_local_search", "spellcheck"))
        assertEquals("Results 1-50, default 20", desc("brave_news_search", "count"))
        assertEquals("Results 1-50, default 20", desc("brave_video_search", "count"))
        assertEquals("Results 1-200, default 50", desc("brave_image_search", "count"))
        assertEquals(
            "Safesearch: off|strict, default strict",
            desc("brave_image_search", "safesearch"),
        )
        // ui_lang ships on the web-style tools.
        listOf("brave_local_search", "brave_news_search", "brave_video_search").forEach {
            assertTrue("$it must carry ui_lang", props(it).has("ui_lang"))
        }
    }

    @Test fun `removed brave_place_search executes to null and is never advertised`() = runTest {
        assertNull(contributor().execute(call("brave_place_search"), JSONObject().put("query", "кофе")))
        assertFalse(schemaNames().contains("brave_place_search"))
    }

    @Test fun `unknown names execute to null`() = runTest {
        assertNull(contributor().execute(call("navigate"), JSONObject()))
    }

    // --- local/news/video/image ---

    @Test fun `missing query is a fixed error before the key is read`() = runTest {
        listOf("brave_local_search", "brave_news_search", "brave_video_search", "brave_image_search").forEach { name ->
            val blank = JSONObject().put("query", "  ")
            assertErrorOnly(contributor().execute(call(name), blank), "query not specified")
            assertErrorOnly(contributor().execute(call(name), JSONObject()), "query not specified")
        }
        coVerify(exactly = 0) { search.localSearch(any(), any(), any()) }
    }

    @Test fun `missing key fails closed with the english hint and never calls the client`() = runTest {
        val args = JSONObject().put("query", "погода")
        assertErrorOnly(
            contributor().execute(call("brave_local_search"), args),
            "Brave Search unavailable: no key",
        )
        coVerify(exactly = 0) { search.localSearch(any(), any(), any()) }
        coVerify(exactly = 0) { search.newsSearch(any(), any(), any()) }
    }

    @Test fun `local success passes the full client output through`() = runTest {
        keyed()
        val full = """{"results":[{"title":"T","url":"https://t.example","text":"x"}]}"""
        coEvery { search.localSearch("brave-key", "погода", any()) } returns Result.success(full)
        assertEquals(
            full,
            contributor().execute(call("brave_local_search"), JSONObject().put("query", "погода")),
        )
    }

    @Test fun `client failure collapses to the fixed error without the key or the cause`() = runTest {
        keyed()
        coEvery { search.newsSearch(any(), any(), any()) } returns Result.failure(RuntimeException("HTTP 429 quota crossed"))
        val out = contributor().execute(call("brave_news_search"), JSONObject().put("query", "q"))!!
        assertErrorOnly(out, "Brave search failed")
        assertFalse(out.contains("brave-key"))
        assertFalse(out.contains("429"))
    }

    // --- tool-argument mapping (Medium #1: each MCP param must reach the query) ---

    @Test fun `local forwards the shared option mapping`() = runTest {
        keyed()
        val opts = slot<BraveSearchOptions>()
        coEvery { search.localSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        contributor().execute(
            call("brave_local_search"),
            JSONObject().put("query", "q").put("count", 3).put("freshness", "pw")
                .put("country", "RU").put("search_lang", " RU ").put("safesearch", "strict"),
        )
        val o = opts.captured
        assertEquals(3, o.count)
        assertEquals("pw", o.freshness)
        assertEquals("RU", o.country)
        assertEquals("ru", o.searchLang)
        assertEquals("strict", o.safeSearch)
    }

    @Test fun `news forwards options and drops blank and unsupported language values`() = runTest {
        keyed()
        val opts = slot<BraveSearchOptions>()
        coEvery { search.newsSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        contributor().execute(
            call("brave_news_search"),
            JSONObject().put("query", "q").put("freshness", "pm").put("country", "  ")
                .put("search_lang", "be").put("safesearch", "off"),
        )
        val o = opts.captured
        assertEquals("pm", o.freshness)
        assertNull(o.country)
        // "be" is outside the shared allowlist, so search_lang is omitted rather than forwarded.
        assertNull(o.searchLang)
        assertEquals("off", o.safeSearch)
    }

    @Test fun `video forwards the shared option mapping`() = runTest {
        keyed()
        val opts = slot<BraveSearchOptions>()
        coEvery { search.videoSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        contributor().execute(
            call("brave_video_search"),
            JSONObject().put("query", "q").put("freshness", "py").put("country", "US")
                .put("search_lang", "EN").put("safesearch", "moderate"),
        )
        val o = opts.captured
        assertEquals("py", o.freshness)
        assertEquals("US", o.country)
        assertEquals("en", o.searchLang)
        assertEquals("moderate", o.safeSearch)
    }

    @Test fun `image forwards options without freshness`() = runTest {
        keyed()
        val opts = slot<BraveSearchOptions>()
        coEvery { search.imageSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        contributor().execute(
            call("brave_image_search"),
            JSONObject().put("query", "q").put("country", "PL")
                .put("search_lang", " pl ").put("safesearch", "strict"),
        )
        val o = opts.captured
        assertNull(o.freshness)
        assertEquals("PL", o.country)
        assertEquals("pl", o.searchLang)
        assertEquals("strict", o.safeSearch)
    }

    // Regression: the shared allowlist helper must drop unsupported codes on ALL four pack
    // tools at the contributor boundary (messy case/whitespace must not smuggle one through).
    @Test fun `unsupported search_lang is dropped by every brave tool`() = runTest {
        keyed()
        val opts = slot<BraveSearchOptions>()
        coEvery { search.localSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        coEvery { search.newsSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        coEvery { search.videoSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        coEvery { search.imageSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        fun webArgs() = JSONObject().put("query", "q").put("search_lang", " FR ")

        contributor().execute(call("brave_local_search"), webArgs())
        assertNull("brave_local_search", opts.captured.searchLang)
        contributor().execute(call("brave_news_search"), webArgs())
        assertNull("brave_news_search", opts.captured.searchLang)
        contributor().execute(call("brave_video_search"), webArgs())
        assertNull("brave_video_search", opts.captured.searchLang)
        contributor().execute(call("brave_image_search"), webArgs())
        assertNull("brave_image_search", opts.captured.searchLang)
    }

    @Test fun `count is clamped to each family maximum`() = runTest {
        keyed()
        coEvery { search.localSearch(any(), any(), match { it.count == 20 }) } returns Result.success("""{"results":[]}""")
        coEvery { search.newsSearch(any(), any(), match { it.count == 50 }) } returns Result.success("""{"results":[]}""")
        coEvery { search.videoSearch(any(), any(), match { it.count == 50 }) } returns Result.success("""{"results":[]}""")
        coEvery { search.imageSearch(any(), any(), match { it.count == 200 }) } returns Result.success("""{"results":[]}""")
        val args = JSONObject().put("query", "q").put("count", 999)
        contributor().execute(call("brave_local_search"), args)
        contributor().execute(call("brave_news_search"), args)
        contributor().execute(call("brave_video_search"), args)
        contributor().execute(call("brave_image_search"), args)
        coVerify(exactly = 1) { search.localSearch(any(), any(), match { it.count == 20 }) }
        coVerify(exactly = 1) { search.newsSearch(any(), any(), match { it.count == 50 }) }
        coVerify(exactly = 1) { search.videoSearch(any(), any(), match { it.count == 50 }) }
        coVerify(exactly = 1) { search.imageSearch(any(), any(), match { it.count == 200 }) }
    }

    @Test fun `omitted options fall back to the upstream defaults`() = runTest {
        keyed()
        // Web-style tools: local 10/moderate, news & video 20/moderate, image 50/strict, spellcheck on.
        val expectations: List<Pair<String, (BraveSearchOptions) -> Unit>> = listOf(
            "brave_local_search" to { o: BraveSearchOptions ->
                assertEquals(10, o.count)
                assertEquals("moderate", o.safeSearch)
                assertEquals(true, o.spellcheck)
            },
            "brave_news_search" to { o: BraveSearchOptions ->
                assertEquals(20, o.count)
                assertEquals("moderate", o.safeSearch)
                assertEquals(true, o.spellcheck)
            },
            "brave_video_search" to { o: BraveSearchOptions ->
                assertEquals(20, o.count)
                assertEquals("moderate", o.safeSearch)
                assertEquals(true, o.spellcheck)
            },
            "brave_image_search" to { o: BraveSearchOptions ->
                assertEquals(50, o.count)
                assertEquals("strict", o.safeSearch)
                assertEquals(true, o.spellcheck)
            },
        )
        for ((tool, check) in expectations) {
            val opts = slot<BraveSearchOptions>()
            coEvery { search.localSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
            coEvery { search.newsSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
            coEvery { search.videoSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
            coEvery { search.imageSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
            contributor().execute(call(tool), JSONObject().put("query", "q"))
            check(opts.captured)
            assertNull("$tool freshness must stay unset when omitted", opts.captured.freshness)
            assertNull("$tool ui_lang must stay unset when omitted", opts.captured.uiLang)
        }
        // An explicit spellcheck=false overrides the default instead of being dropped.
        val offOpts = slot<BraveSearchOptions>()
        coEvery { search.localSearch(any(), any(), capture(offOpts)) } returns Result.success("""{"results":[]}""")
        contributor().execute(
            call("brave_local_search"),
            JSONObject().put("query", "q").put("spellcheck", false).put("ui_lang", "en-US"),
        )
        assertEquals(false, offOpts.captured.spellcheck)
        assertEquals("en-US", offOpts.captured.uiLang)
    }

    // --- registry taxonomy ---

    private class GhostContributor : AgentToolContributor {
        override val key: String = "zzz"
        override fun schemas(): List<JSONObject> = listOf(
            JSONObject().put("type", "function")
                .put("function", JSONObject().put("name", "ghost_tool")
                    .put("description", "never executes")
                    .put("parameters", JSONObject().put("type", "object")
                        .put("properties", JSONObject()).put("required", org.json.JSONArray()))),
        )
        override fun supports(name: String): Boolean = name == "ghost_tool"
        override suspend fun execute(call: AgentToolCall, args: JSONObject): String? = null
    }

    private fun agentWithPacks(vararg packs: AgentToolContributor): AgentTools {
        val tools = agentTools(settingsRepository = settings)
        tools.injectAgentFeatureTools(AgentFeatureTools(packs.toSet()))
        return tools
    }

    @Test fun `advertised but unexecuted pack reports the wiring message`() = runTest {
        keyed()
        val out = agentWithPacks(contributor(), GhostContributor()).execute(call("ghost_tool"))
        assertErrorOnly(out, "tool ghost_tool is declared but was not executed")
    }

    @Test fun `supported but unavailable pack reports not-available-in-session`() = runTest {
        // No key in the dao: advertised set is empty while supports() still claims the names.
        val out = agentWithPacks(contributor()).execute(call("brave_local_search"))
        assertErrorOnly(out, "tool brave_local_search is unavailable in this session")
    }

    @Test fun `key removed mid-session fails the next execute closed`() = runTest {
        keyed()
        val tools = agentWithPacks(contributor())
        coEvery { search.localSearch(any(), any(), any()) } returns Result.success("""{"results":[]}""")
        val withKey = JSONObject(
            tools.execute(AgentToolCall("1", "brave_local_search", """{"query":"q"}""")),
        )
        assertTrue(withKey.has("results"))
        dao.map.remove(SettingsRepository.KEY_BRAVE_API_KEY)
        assertErrorOnly(
            tools.execute(call("brave_local_search")),
            "tool brave_local_search is unavailable in this session",
        )
        // The post-removal execute fell back to the taxonomy without spending the client again.
        coVerify(exactly = 1) { search.localSearch(any(), any(), any()) }
    }

    @Test fun `unknown tool name reports unknown instrument`() = runTest {
        keyed()
        assertErrorOnly(
            agentWithPacks(contributor()).execute(call("nope")),
            "unknown tool nope",
        )
    }

    @Test fun `brave pack is skipped for automation turns`() = runTest {
        keyed()
        coEvery { search.localSearch(any(), any(), any()) } returns Result.success("""{"results":[]}""")
        val tools = agentTools(settingsRepository = settings)
        tools.injectAgentFeatureTools(AgentFeatureTools(setOf(contributor())))
        val out = tools.execute(
            AgentToolCall("1", "brave_local_search", """{"query":"q"}"""),
            allowAutomationTools = false,
        )
        assertErrorOnly(out, "tool brave_local_search is unavailable in this session")
        coVerify(exactly = 0) { search.localSearch(any(), any(), any()) }
    }
}
