package com.bydmate.app.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Contract of [BraveSearchClient]: endpoint paths/headers, per-family full parsing and mapping
 * (no local byte/item/snippet clipping), `llm_context` option mapping/clamping, failure mapping,
 * cancellation, and [BraveSearchClient.currentDayHours].
 */
class BraveSearchClientTest {

    private val http = OkHttpClient()
    private lateinit var server: MockWebServer
    private lateinit var client: BraveSearchClient

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        client = BraveSearchClient(http)
        client.endpoint = server.url("/").toString()
    }

    @After fun tearDown() {
        server.shutdown()
    }

    private fun llmBody(generic: String = "[]", poi: String = "null", map: String = "[]"): String =
        """{"grounding":{"generic":$generic,"poi":$poi,"map":$map}}"""

    // --- llm_context endpoint ---

    @Test fun `llm_context hits its path with the grounding params and the subscription header`() = runTest {
        server.enqueue(MockResponse().setBody(llmBody()))
        client.llmContext("brave-key", "погода в Минске")
        val request = server.takeRequest()
        val path = request.path!!
        assertTrue(path, path.startsWith("/res/v1/llm/context?"))
        assertTrue(path, path.contains("count=4"))
        assertTrue(path, path.contains("maximum_number_of_tokens=4096"))
        assertTrue(path, path.contains("q="))
        // The key travels in the header only, never in the URL query.
        assertFalse(path, path.contains("brave-key"))
        assertEquals("brave-key", request.getHeader("X-Subscription-Token"))
        assertEquals("application/json", request.getHeader("Accept"))
        assertTrue(request.getHeader("User-Agent")!!.startsWith("BYDMate/"))
    }

    @Test fun `llm_context merges generic poi and map items into full results`() = runTest {
        server.enqueue(MockResponse().setBody(llmBody(
            generic = """[{"title":"T1","url":"https://t1.example","snippets":["s1","s2"]}]""",
            poi = """{"name":"Кафе","url":"https://cafe.example","snippets":["вкусно"]}""",
            map = """[{"url":"https://m.example","title":"M"}]""",
        )))
        val out = JSONObject(client.llmContext("k", "q").getOrThrow())
        val titles = (0 until out.getJSONArray("results").length()).map {
            out.getJSONArray("results").getJSONObject(it).getString("title")
        }
        assertEquals(listOf("T1", "Кафе", "M"), titles)
        assertEquals("s1\ns2", out.getJSONArray("results").getJSONObject(0).getString("text"))
    }

    @Test fun `llm_context drops items without url and falls back through title name url`() = runTest {
        server.enqueue(MockResponse().setBody(llmBody(
            generic = """[{"title":"NoUrl"},{"name":"N","url":"https://n.example"},{"url":"https://u.example"}]""",
        )))
        val results = JSONObject(client.llmContext("k", "q").getOrThrow()).getJSONArray("results")
        assertEquals(2, results.length())
        assertEquals("N", results.getJSONObject(0).getString("title"))
        assertEquals("https://u.example", results.getJSONObject(1).getString("title"))
    }

    @Test fun `llm_context empty grounding is a success with no results not a fallthrough`() = runTest {
        server.enqueue(MockResponse().setBody("""{}"""))
        val out = JSONObject(client.llmContext("k", "q").getOrThrow())
        assertEquals(0, out.getJSONArray("results").length())
    }

    @Test fun `llm_context skips non-object and null snippet entries`() = runTest {
        server.enqueue(MockResponse().setBody(llmBody(
            generic = """[42,null,{"title":"T","url":"https://t.example","snippets":["ok",null,"  ","more"]}]""",
        )))
        val results = JSONObject(client.llmContext("k", "q").getOrThrow()).getJSONArray("results")
        assertEquals(1, results.length())
        assertEquals("ok\nmore", results.getJSONObject(0).getString("text"))
    }

    // --- local + descriptions ---

    private fun location(id: String, title: String, extra: String = ""): String =
        """{"id":"$id","title":"$title"$extra}"""

    @Test fun `local_search uses the web endpoint with a locations filter then descriptions`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"locations":{"results":[${location("a", "A")},${location("b", "B")}]}}"""))
        server.enqueue(MockResponse().setBody(
            """{"results":[{"id":"a","description":"про A"},{"id":"b","description":"про B"}]}"""))
        val out = JSONObject(client.localSearch("k", "кафе", BraveSearchOptions()).getOrThrow())
        assertEquals(2, out.getJSONArray("results").length())
        assertEquals("про A", out.getJSONArray("results").getJSONObject(0).getString("description"))
        val first = server.takeRequest()
        assertTrue(first.path!!, first.path!!.startsWith("/res/v1/web/search?"))
        assertTrue(first.path, first.path!!.contains("result_filter=web%2Clocations"))
        val second = server.takeRequest()
        assertTrue(second.path!!, second.path!!.startsWith("/res/v1/local/descriptions?"))
        assertTrue(second.path, second.path!!.contains("ids=a") && second.path!!.contains("ids=b"))
        assertEquals("k", second.getHeader("X-Subscription-Token"))
    }

    @Test fun `local_search malformed body is a failure never a throw`() = runTest {
        server.enqueue(MockResponse().setBody("""{"locations": broken"""))
        val result = client.localSearch("k", "q", BraveSearchOptions())
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is JSONException)
    }

    @Test fun `local_search keeps locations when the descriptions call fails`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"locations":{"results":[${location("a", "A")}]}}"""))
        server.enqueue(MockResponse().setResponseCode(500))
        val out = JSONObject(client.localSearch("k", "q", BraveSearchOptions()).getOrThrow())
        assertEquals(1, out.getJSONArray("results").length())
        assertEquals("A", out.getJSONArray("results").getJSONObject(0).getString("title"))
        assertFalse(out.getJSONArray("results").getJSONObject(0).has("description"))
        assertEquals(2, server.requestCount)
    }

    @Test fun `local_search without ids skips the descriptions call`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"locations":{"results":[{"title":"Без id","description":"своё"}]}}"""))
        val out = JSONObject(client.localSearch("k", "q", BraveSearchOptions()).getOrThrow())
        assertEquals("своё", out.getJSONArray("results").getJSONObject(0).getString("description"))
        assertEquals(1, server.requestCount)
    }

    @Test fun `local_search falls back to plain web results when no locations came back`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"locations":{"results":[]},"web":{"results":[{"title":"W","url":"https://w.example","description":"d"}]}}"""))
        val results = JSONObject(client.localSearch("k", "q", BraveSearchOptions()).getOrThrow()).getJSONArray("results")
        assertEquals(1, results.length())
        assertEquals("W", results.getJSONObject(0).getString("title"))
        assertEquals(1, server.requestCount)
    }

    @Test fun `local_search drops untitled locations and maps address phone hours rating`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"locations":{"results":[{"title":"","url":"https://x.example"},""" +
                """{"id":"p","title":"Место","url":"https://p.example",""" +
                """"postal_address":{"displayAddress":"ул. Ленина 1"},""" +
                """"contact":{"telephone":"+375 17 000-00-00"},""" +
                """"opening_hours":{"current_day":[{"opens":"09:00","closes":"21:00"}]},""" +
                """"rating":{"ratingValue":4.5}}]}}"""))
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        val results = JSONObject(client.localSearch("k", "q", BraveSearchOptions()).getOrThrow()).getJSONArray("results")
        assertEquals(1, results.length())
        val item = results.getJSONObject(0)
        assertEquals("ул. Ленина 1", item.getString("address"))
        assertEquals("+375 17 000-00-00", item.getString("phone"))
        assertEquals("09:00–21:00", item.getString("hours"))
        assertEquals("4.5", item.getString("rating"))
    }

    @Test fun `local_search count is clamped to the family maximum`() = runTest {
        server.enqueue(MockResponse().setBody("""{"locations":{"results":[]}}"""))
        client.localSearch("k", "q", BraveSearchOptions(count = 999))
        val path = server.takeRequest().path!!
        assertTrue(path, path.contains("count=20"))
    }

    @Test fun `local_search count below one is raised to one`() = runTest {
        server.enqueue(MockResponse().setBody("""{"locations":{"results":[]}}"""))
        client.localSearch("k", "q", BraveSearchOptions(count = 0))
        val path = server.takeRequest().path!!
        assertTrue(path, path.contains("count=1"))
    }

    // --- news / video / image ---

    @Test fun `news_search hits its path and maps age`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[{"title":"N","url":"https://n.example","description":"d","age":"2 hours ago"}]}"""))
        val item = JSONObject(client.newsSearch("k", "q", BraveSearchOptions()).getOrThrow())
            .getJSONArray("results").getJSONObject(0)
        val newsPath = server.takeRequest().path!!
        assertTrue(newsPath, newsPath.startsWith("/res/v1/news/search?"))
        assertEquals("2 hours ago", item.getString("age"))
    }

    @Test fun `video_search prefers the nested video block but falls back to top level`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[{"title":"V","url":"https://v.example","description":"d","age":"a",""" +
                """"video":{"creator":"Nested","duration":"03:10"}},""" +
                """{"title":"W","url":"https://w.example","description":"d","age":"a",""" +
                """"creator":"Top","duration":"01:00"}]}"""))
        val results = JSONObject(client.videoSearch("k", "q", BraveSearchOptions()).getOrThrow()).getJSONArray("results")
        val videoPath = server.takeRequest().path!!
        assertTrue(videoPath, videoPath.startsWith("/res/v1/videos/search?"))
        assertEquals("Nested", results.getJSONObject(0).getString("creator"))
        assertEquals("03:10", results.getJSONObject(0).getString("duration"))
        assertEquals("Top", results.getJSONObject(1).getString("creator"))
    }

    @Test fun `image_search maps the image url and the page title fallback`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[{"title":"","url":"https://page.example","properties":{"url":"https://img.example/x.jpg"}},""" +
                """{"title":"","url":"","properties":{}}]}"""))
        val results = JSONObject(client.imageSearch("k", "q", BraveSearchOptions()).getOrThrow()).getJSONArray("results")
        val imagePath = server.takeRequest().path!!
        assertTrue(imagePath, imagePath.startsWith("/res/v1/images/search?"))
        assertEquals(1, results.length())
        assertEquals("https://page.example", results.getJSONObject(0).getString("title"))
        assertEquals("https://img.example/x.jpg", results.getJSONObject(0).getString("image"))
    }

    @Test fun `image_search never sends freshness while news does`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.imageSearch("k", "q", BraveSearchOptions(freshness = "pw"))
        val imageOnlyPath = server.takeRequest().path!!
        assertTrue(imageOnlyPath, !imageOnlyPath.contains("freshness"))
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.newsSearch("k", "q", BraveSearchOptions(freshness = "pw"))
        val newsFreshPath = server.takeRequest().path!!
        assertTrue(newsFreshPath, newsFreshPath.contains("freshness=pw"))
    }

    @Test fun `blank optional params are omitted from the query string`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.newsSearch("k", "q", BraveSearchOptions(country = "  ", searchLang = "ru", safeSearch = null))
        val path = server.takeRequest().path!!
        assertTrue(path, !path.contains("country="))
        assertTrue(path, path.contains("search_lang=ru"))
        assertTrue(path, !path.contains("safesearch="))
    }

    // Regression: search_lang goes through the shared allowlist helper at the HTTP boundary —
    // messy case/whitespace is normalized, unsupported codes are omitted entirely.
    @Test fun `search_lang is normalized or omitted at the web HTTP boundary`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.newsSearch("k", "q", BraveSearchOptions(searchLang = " FR "))
        val unsupportedPath = server.takeRequest().path!!
        assertTrue(unsupportedPath, !unsupportedPath.contains("search_lang"))

        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.newsSearch("k", "q", BraveSearchOptions(searchLang = " RU "))
        val normalizedPath = server.takeRequest().path!!
        assertTrue(normalizedPath, normalizedPath.contains("search_lang=ru"))
    }

    @Test fun `unsupported search_lang is omitted at the llm_context HTTP boundary`() = runTest {
        server.enqueue(MockResponse().setBody(llmBody()))
        client.llmContext("brave-key", "q", BraveLlmContextOptions(searchLang = " FR "))
        val url = server.takeRequest().requestUrl!!
        assertNull("unsupported search_lang must be omitted", url.queryParameter("search_lang"))
    }

    @Test fun `braveSearchLang trims lowercases and allowlists`() {
        assertNull(braveSearchLang(null))
        assertNull(braveSearchLang(" "))
        assertEquals("ru", braveSearchLang(" RU "))
        assertEquals("ru", braveSearchLang("Ru"))
        assertEquals("en", braveSearchLang("en"))
        assertNull(braveSearchLang("fr"))
        assertNull(braveSearchLang("kk"))
        assertNull(braveSearchLang("en-US"))
    }

    // --- full output: no local byte, item or snippet clipping ---

    @Test fun `news_search returns every result in full beyond the old five-item and byte budgets`() = runTest {
        val big = "x".repeat(500)
        server.enqueue(MockResponse().setBody(
            """{"results":[${(1..10).joinToString(",") { """{"title":"$big","url":"https://e.example/$it"}""" }}]}"""))
        val body = client.newsSearch("k", "q", BraveSearchOptions()).getOrThrow()
        assertTrue(
            "expected full output past the removed byte budget, got ${body.length} chars",
            body.toByteArray(Charsets.UTF_8).size > 1_200,
        )
        val results = JSONObject(body).getJSONArray("results")
        assertEquals(10, results.length())
        assertEquals(big, results.getJSONObject(9).getString("title"))
        assertEquals("https://e.example/10", results.getJSONObject(9).getString("url"))
    }

    @Test fun `resultsJson returns every item in full including one oversized item`() {
        val item = JSONObject().put("title", "x".repeat(2_000)).put("url", "https://e.example")
        val body = BraveSearchClient.resultsJson(listOf(item, item))
        val results = JSONObject(body).getJSONArray("results")
        assertEquals(2, results.length())
        assertEquals("x".repeat(2_000), results.getJSONObject(0).getString("title"))
    }

    @Test fun `llm_context keeps full snippet text including a surrogate pair`() = runTest {
        val longSnippet = "s".repeat(2_000) + "😂" + "tail"
        server.enqueue(MockResponse().setBody(llmBody(
            generic = """[{"title":"T","url":"https://t.example","snippets":["$longSnippet"]}]""",
        )))
        val results = JSONObject(client.llmContext("k", "q").getOrThrow()).getJSONArray("results")
        assertEquals(1, results.length())
        assertEquals(longSnippet, results.getJSONObject(0).getString("text"))
    }

    // --- llm_context option mapping: defaults, clamps, trimming, omission ---

    @Suppress("LongMethod") // one table of option combinations per clamp/trim/omission rule
    @Test fun `llm_context maps options with clamps trimming and omission of absent params`() = runTest {
        data class Case(
            val options: BraveLlmContextOptions,
            val expected: Map<String, String>,
            val absent: List<String>,
        )
        val cases = listOf(
            Case(
                BraveLlmContextOptions(),
                mapOf("count" to "4", "maximum_number_of_tokens" to "4096"),
                listOf("freshness", "country", "search_lang", "spellcheck"),
            ),
            Case(
                BraveLlmContextOptions(count = 0, maximumNumberOfTokens = 100),
                mapOf("count" to "1", "maximum_number_of_tokens" to "1024"),
                emptyList(),
            ),
            Case(
                BraveLlmContextOptions(count = 999, maximumNumberOfTokens = 99_999),
                mapOf("count" to "50", "maximum_number_of_tokens" to "8192"),
                emptyList(),
            ),
            Case(
                BraveLlmContextOptions(
                    count = 7,
                    maximumNumberOfTokens = 2048,
                    freshness = " pw ",
                    country = " RU ",
                    searchLang = " ru ",
                    spellcheck = false,
                ),
                mapOf(
                    "count" to "7",
                    "maximum_number_of_tokens" to "2048",
                    "freshness" to "pw",
                    "country" to "RU",
                    "search_lang" to "ru",
                    "spellcheck" to "false",
                ),
                emptyList(),
            ),
            Case(
                BraveLlmContextOptions(freshness = "  ", country = "", searchLang = " ", spellcheck = true),
                mapOf("spellcheck" to "true"),
                listOf("freshness", "country", "search_lang"),
            ),
        )
        for (case in cases) {
            server.enqueue(MockResponse().setBody(llmBody()))
            client.llmContext("brave-key", "q", case.options)
            val request = server.takeRequest()
            val url = request.requestUrl!!
            assertEquals("llm_context path", "/res/v1/llm/context", url.encodedPath)
            assertEquals("q", url.queryParameter("q"))
            for ((name, value) in case.expected) {
                assertEquals("param $name for ${case.options}", value, url.queryParameter(name))
            }
            for (name in case.absent) {
                assertNull("param $name must be omitted for ${case.options}", url.queryParameter(name))
            }
            assertFalse("key leaked into the URL for ${case.options}", request.path!!.contains("brave-key"))
            assertEquals("brave-key", request.getHeader("X-Subscription-Token"))
        }
    }

    // --- failures ---

    @Test fun `blank key fails without touching the network`() = runTest {
        assertTrue(client.llmContext("   ", "q").isFailure)
        assertEquals(0, server.requestCount)
    }

    @Test fun `http error is a failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(client.llmContext("k", "q").isFailure)
    }

    @Test fun `empty body is a failure not an empty success`() = runTest {
        server.enqueue(MockResponse().setBody("   "))
        assertTrue(client.llmContext("k", "q").isFailure)
    }

    @Test fun `malformed json body is a failure`() = runTest {
        server.enqueue(MockResponse().setBody("""{"grounding": broken"""))
        assertTrue(client.llmContext("k", "q").isFailure)
    }

    @Test fun `malformed endpoint is a failure never a throw`() = runTest {
        client.endpoint = "ht!tp://::bad"
        assertTrue(client.llmContext("k", "q").isFailure)
    }

    @Test fun `hanging call fails inside the configured timeout`() = runBlocking {
        client.callTimeoutMs = 300L
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        // Fail fast on regression: without the client timeout this would hang for 60 s.
        // runBlocking (not runTest): withTimeout must measure real time, not virtual time.
        val result = withTimeout(10_000) { client.llmContext("k", "q") }
        assertTrue(result.isFailure)
    }

    @Test fun `cancellation drops the in-flight call instead of failing it`() = runBlocking {
        client.callTimeoutMs = 60_000L
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch(Dispatchers.IO) { client.llmContext("k", "q") }
        assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
        val t0 = System.nanoTime()
        // Fail fast on regression: a non-cancellable client would hang until the 60 s timeout.
        withTimeout(10_000) { job.cancelAndJoin() }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue("cancel took ${elapsedMs}ms", elapsedMs < 5_000)
        val deadline = System.currentTimeMillis() + 5_000
        while (http.dispatcher.runningCallsCount() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(0, http.dispatcher.runningCallsCount())
    }

    // --- currentDayHours ---

    @Test fun `currentDayHours absent block or key is unknown`() {
        assertNull(BraveSearchClient.currentDayHours(null))
        assertNull(BraveSearchClient.currentDayHours(JSONObject("""{}""")))
        assertNull(BraveSearchClient.currentDayHours(JSONObject("""{"other":1}""")))
    }

    @Test fun `currentDayHours explicitly empty day is closed`() {
        assertEquals(
            BraveSearchClient.CLOSED_TODAY,
            BraveSearchClient.currentDayHours(JSONObject("""{"current_day":[]}""")),
        )
    }

    @Test fun `currentDayHours joins valid intervals and skips broken ones`() {
        assertEquals(
            "09:00–21:00, 10:00–18:00",
            BraveSearchClient.currentDayHours(JSONObject(
                """{"current_day":[{"opens":"09:00","closes":"21:00"},42,null,{"opens":"","closes":"21:00"},{"opens":"10:00","closes":"18:00"}]}""",
            )),
        )
    }

    @Test fun `currentDayHours with no usable interval is unknown`() {
        assertNull(
            BraveSearchClient.currentDayHours(JSONObject(
                """{"current_day":[{"opens":"","closes":""},{"foo":1}]}""",
            )),
        )
    }

    @Test fun `production base url is the Brave search api`() {
        assertEquals("https://api.search.brave.com", BraveSearchClient.BASE_URL)
        assertEquals("https://api.search.brave.com", BraveSearchClient(http).endpoint.trimEnd('/'))
    }
}
