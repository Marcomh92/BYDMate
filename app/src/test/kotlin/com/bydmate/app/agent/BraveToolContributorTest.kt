package com.bydmate.app.agent

import com.bydmate.app.agent.poi.BravePlace
import com.bydmate.app.agent.poi.BravePlacePoiClient
import com.bydmate.app.agent.poi.BravePlaceQuery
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
 * Contract of [BraveToolContributor]: key gating, the five MCP tool schemas, execution mapping,
 * compact failure JSON (fixed Russian, no secrets), and the [AgentTools] miss taxonomy for
 * key-gated packs. Tier T2: one test per distinct branch.
 */
class BraveToolContributorTest {

    private val dao = FakeSettingsDao()
    private val settings = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
    private val search = mockk<BraveSearchClient>()
    private val places = mockk<BravePlacePoiClient>()

    private fun contributor() = BraveToolContributor(search, places, settings)

    private fun keyed() {
        dao.map[SettingsRepository.KEY_BRAVE_API_KEY] = "brave-key"
    }

    private fun call(name: String) = AgentToolCall("1", name, "{}")

    private fun schemaNames(): List<String> =
        contributor().schemas().map { it.getJSONObject("function").getString("name") }

    private fun schema(name: String): JSONObject =
        contributor().schemas().first { it.getJSONObject("function").getString("name") == name }
            .getJSONObject("function")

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
        assertFalse(BraveToolContributor(search, places, broken).available())
    }

    @Test fun `available propagates cancellation`() = runTest {
        val cancelling = mockk<SettingsRepository>()
        coEvery { cancelling.getString(any(), any()) } throws CancellationException("stop")
        try {
            BraveToolContributor(search, places, cancelling).available()
            assertTrue("expected CancellationException", false)
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }

    // --- schemas ---

    @Test fun `schemas list exactly the five brave tools`() {
        assertEquals(
            listOf(
                "brave_local_search",
                "brave_news_search",
                "brave_video_search",
                "brave_image_search",
                "brave_place_search",
            ),
            schemaNames(),
        )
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
        val local = schema("brave_local_search").getJSONObject("parameters").getJSONObject("properties")
        assertTrue(local.has("freshness"))
        val image = schema("brave_image_search").getJSONObject("parameters").getJSONObject("properties")
        assertFalse(image.has("freshness"))
    }

    @Test fun `place tool takes an anchor triple and has no required params`() {
        val fn = schema("brave_place_search")
        val props = fn.getJSONObject("parameters").getJSONObject("properties")
        listOf("query", "latitude", "longitude", "location", "radius", "count", "country",
            "search_lang", "ui_lang", "units", "safesearch", "spellcheck").forEach {
            assertTrue("place schema lacks $it", props.has(it))
        }
        assertEquals(0, fn.getJSONObject("parameters").getJSONArray("required").length())
    }

    @Test fun `unknown names execute to null`() = runTest {
        assertNull(contributor().execute(call("navigate"), JSONObject()))
    }

    // --- local/news/video/image ---

    @Test fun `missing query is a fixed error before the key is read`() = runTest {
        listOf("brave_local_search", "brave_news_search", "brave_video_search", "brave_image_search").forEach { name ->
            val blank = JSONObject().put("query", "  ")
            assertEquals("""{"error":"не указан запрос"}""", contributor().execute(call(name), blank))
            assertEquals("""{"error":"не указан запрос"}""", contributor().execute(call(name), JSONObject()))
        }
        coVerify(exactly = 0) { search.localSearch(any(), any(), any()) }
    }

    @Test fun `missing key fails closed with the russian hint and never calls the client`() = runTest {
        val args = JSONObject().put("query", "погода")
        assertEquals(
            """{"error":"Brave Search недоступен: нет ключа"}""",
            contributor().execute(call("brave_local_search"), args),
        )
        coVerify(exactly = 0) { search.localSearch(any(), any(), any()) }
        coVerify(exactly = 0) { search.newsSearch(any(), any(), any()) }
    }

    @Test fun `local success passes the compact client output through`() = runTest {
        keyed()
        val compact = """{"results":[{"title":"T","url":"https://t.example","text":"x"}]}"""
        coEvery { search.localSearch("brave-key", "погода", any()) } returns Result.success(compact)
        assertEquals(
            compact,
            contributor().execute(call("brave_local_search"), JSONObject().put("query", "погода")),
        )
    }

    @Test fun `client failure collapses to the fixed error without the key or the cause`() = runTest {
        keyed()
        coEvery { search.newsSearch(any(), any(), any()) } returns Result.failure(RuntimeException("HTTP 429 quota crossed"))
        val out = contributor().execute(call("brave_news_search"), JSONObject().put("query", "q"))!!
        assertEquals("""{"error":"поиск Brave не удался"}""", out)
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
                .put("country", "RU").put("search_lang", "ru").put("safesearch", "strict"),
        )
        val o = opts.captured
        assertEquals(3, o.count)
        assertEquals("pw", o.freshness)
        assertEquals("RU", o.country)
        assertEquals("ru", o.searchLang)
        assertEquals("strict", o.safeSearch)
    }

    @Test fun `news forwards options and drops blank values`() = runTest {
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
        assertEquals("be", o.searchLang)
        assertEquals("off", o.safeSearch)
    }

    @Test fun `video forwards the shared option mapping`() = runTest {
        keyed()
        val opts = slot<BraveSearchOptions>()
        coEvery { search.videoSearch(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        contributor().execute(
            call("brave_video_search"),
            JSONObject().put("query", "q").put("freshness", "py").put("country", "US")
                .put("search_lang", "en").put("safesearch", "moderate"),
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
                .put("search_lang", "pl").put("safesearch", "strict"),
        )
        val o = opts.captured
        assertNull(o.freshness)
        assertEquals("PL", o.country)
        assertEquals("pl", o.searchLang)
        assertEquals("strict", o.safeSearch)
    }

    @Test fun `place forwards the tool-specific query mapping`() = runTest {
        keyed()
        val queries = slot<BravePlaceQuery>()
        coEvery { places.placeSearch(any(), capture(queries)) } returns Result.success(emptyList())
        contributor().execute(
            call("brave_place_search"),
            JSONObject().put("location", "Минск").put("country", "BY").put("search_lang", "ru")
                .put("ui_lang", "ru-RU").put("units", "metric").put("safesearch", "moderate"),
        )
        val q = queries.captured
        assertEquals("Минск", q.location)
        assertEquals("BY", q.country)
        assertEquals("ru", q.searchLang)
        assertEquals("ru-RU", q.uiLang)
        assertEquals("metric", q.units)
        assertEquals("moderate", q.safeSearch)
        // A location anchor carries no query string and leaks no coordinates.
        assertNull(q.query)
        assertNull(q.latitude)
        assertNull(q.longitude)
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

    // --- place ---

    @Test fun `place without any anchor is rejected before the key is read`() = runTest {
        listOf(
            JSONObject(),
            JSONObject().put("query", "  "),
            JSONObject().put("latitude", 55.0),
            JSONObject().put("longitude", "далеко"),
        ).forEach { args ->
            assertEquals("""{"error":"не указан запрос или место"}""", contributor().execute(call("brave_place_search"), args))
        }
        coVerify(exactly = 0) { places.placeSearch(any(), any()) }
    }

    @Test fun `place without key fails closed`() = runTest {
        val args = JSONObject().put("query", "кофе")
        assertEquals(
            """{"error":"Brave Search недоступен: нет ключа"}""",
            contributor().execute(call("brave_place_search"), args),
        )
        coVerify(exactly = 0) { places.placeSearch(any(), any()) }
    }

    @Test fun `place failure collapses to the fixed error`() = runTest {
        keyed()
        coEvery { places.placeSearch(any(), any()) } returns Result.failure(RuntimeException("HTTP 500"))
        val out = contributor().execute(call("brave_place_search"), JSONObject().put("query", "кофе"))!!
        assertEquals("""{"error":"поиск Brave не удался"}""", out)
        assertFalse(out.contains("brave-key"))
    }

    private fun bigPlace(): BravePlace = BravePlace(
        id = "p1",
        name = "N".repeat(200),
        address = "A".repeat(200),
        latitude = 55.123456789,
        longitude = 37.987654321,
        phone = "+375 17 000-00-00",
        todayHours = "09:00–21:00",
        rating = "4.5",
        categories = listOf("cafe", "coffee", "food", "bar", "extra"),
        url = "https://p.example/" + "x".repeat(200),
    )

    @Test fun `place success maps fields with clipping rounding and category cap`() = runTest {
        keyed()
        coEvery { places.placeSearch(any(), any()) } returns Result.success(listOf(bigPlace()))
        val item = JSONObject(
            contributor().execute(call("brave_place_search"), JSONObject().put("query", "кофе"))!!,
        ).getJSONArray("results").getJSONObject(0)
        assertEquals("N".repeat(90), item.getString("title"))
        assertEquals(55.12346, item.getDouble("lat"), 1e-9)
        assertEquals(37.98765, item.getDouble("lon"), 1e-9)
        assertEquals("cafe, coffee, food", item.getString("categories"))
        assertEquals("09:00–21:00", item.getString("hours"))
        assertTrue(item.getString("url").length <= 120)
    }

    @Test fun `place output stays within the tool append budget`() = runTest {
        keyed()
        coEvery { places.placeSearch(any(), any()) } returns Result.success(List(5) { bigPlace().copy(id = "p$it") })
        val body = contributor().execute(call("brave_place_search"), JSONObject().put("query", "кофе"))!!
        assertTrue(body.toByteArray(Charsets.UTF_8).size <= 1_200)
    }

    @Test fun `place count is clamped to fifty and radius coerced`() = runTest {
        keyed()
        val queries = slot<BravePlaceQuery>()
        coEvery { places.placeSearch(any(), capture(queries)) } returns Result.success(emptyList())
        contributor().execute(
            call("brave_place_search"),
            JSONObject().put("latitude", 55.0).put("longitude", 37.0).put("count", 999).put("radius", -5),
        )
        assertEquals(50, queries.captured.count)
        // Negative radius is not a radius: omitted rather than sent.
        assertNull(queries.captured.radiusMeters)
        contributor().execute(
            call("brave_place_search"),
            JSONObject().put("latitude", 55.0).put("longitude", 37.0).put("radius", 2_000_000),
        )
        assertEquals(1_000_000, queries.captured.radiusMeters)
    }

    @Test fun `place spellcheck is only forwarded when present`() = runTest {
        keyed()
        val queries = slot<BravePlaceQuery>()
        coEvery { places.placeSearch(any(), capture(queries)) } returns Result.success(emptyList())
        contributor().execute(call("brave_place_search"), JSONObject().put("query", "кофе"))
        assertNull(queries.captured.spellcheck)
        contributor().execute(call("brave_place_search"), JSONObject().put("query", "кофе").put("spellcheck", false))
        assertEquals(false, queries.captured.spellcheck)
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
        assertEquals("""{"error":"инструмент ghost_tool объявлен, но не выполнен"}""", out)
    }

    @Test fun `supported but unavailable pack reports not-available-in-session`() = runTest {
        // No key in the dao: advertised set is empty while supports() still claims the names.
        val out = agentWithPacks(contributor()).execute(call("brave_local_search"))
        assertEquals("""{"error":"инструмент brave_local_search недоступен в этой сессии"}""", out)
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
        assertEquals(
            """{"error":"инструмент brave_local_search недоступен в этой сессии"}""",
            tools.execute(call("brave_local_search")),
        )
        // The post-removal execute fell back to the taxonomy without spending the client again.
        coVerify(exactly = 1) { search.localSearch(any(), any(), any()) }
    }

    @Test fun `unknown tool name reports unknown instrument`() = runTest {
        keyed()
        assertEquals(
            """{"error":"неизвестный инструмент nope"}""",
            agentWithPacks(contributor()).execute(call("nope")),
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
        assertEquals("""{"error":"инструмент brave_local_search недоступен в этой сессии"}""", out)
        coVerify(exactly = 0) { search.localSearch(any(), any(), any()) }
    }
}
