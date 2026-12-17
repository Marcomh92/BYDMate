package com.bydmate.app.agent

import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExaSearchClientTest {

    private fun clientFor(status: Int = 200, body: String? = null): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(status).message(if (status == 200) "OK" else "Error")
                    .body((body ?: "").toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

    // (a) parses fixture into tool JSON with the full text kept (no local character cap).
    @Test fun search_parses_fixture_and_keeps_full_text() = runTest {
        val longText = "a".repeat(2000)
        val fixture = """
            {"results": [
              {"title": "Result A", "url": "https://a.example", "text": "$longText"},
              {"title": "Result B", "url": "https://b.example", "text": "short"}
            ]}
        """.trimIndent()
        val client = ExaSearchClient(clientFor(body = fixture))
        val result = client.search("key123", "query text")
        assertTrue(result.isSuccess)
        val json = JSONObject(result.getOrThrow())
        val results = json.getJSONArray("results")
        assertEquals(2, results.length())
        val r0 = results.getJSONObject(0)
        assertEquals("Result A", r0.getString("title"))
        assertEquals("https://a.example", r0.getString("url"))
        assertEquals(longText, r0.getString("text"))
        assertEquals("short", results.getJSONObject(1).getString("text"))
    }

    // (a2) No fixed 5-result request cap: the payload omits numResults entirely.
    @Test fun search_request_omits_num_results_cap() = runTest {
        var sentBody: String? = null
        val capturing = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buffer = Buffer()
                req.body?.writeTo(buffer)
                sentBody = buffer.readUtf8()
                Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body("""{"results":[]}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val client = ExaSearchClient(capturing)
        assertTrue(client.search("key123", "query text").isSuccess)
        val payload = JSONObject(sentBody!!)
        assertEquals("query text", payload.getString("query"))
        assertTrue(payload.getJSONObject("contents").getBoolean("text"))
        assertFalse("request must not pin a numResults cap: $sentBody", payload.has("numResults"))
    }

    // (a2b) End to end through search(): a 7-result provider response is forwarded whole,
    // so a regression pre-slicing the array before formatting would fail here.
    @Test fun search_forwards_seven_results_through_the_http_pipeline() = runTest {
        val fixture = buildString {
            append("""{"results":[""")
            (1..7).joinTo(this, separator = ",") { i ->
                """{"title":"T$i","url":"https://e.example/$i","text":"body$i"}"""
            }
            append("]}")
        }
        val client = ExaSearchClient(clientFor(body = fixture))
        val results = JSONObject(client.search("key123", "query").getOrThrow()).getJSONArray("results")
        assertEquals(7, results.length())
        assertEquals("body7", results.getJSONObject(6).getString("text"))
        assertEquals("https://e.example/7", results.getJSONObject(6).getString("url"))
    }

    // (a3) Every returned result is forwarded, even beyond the old 5-result local cap.
    @Test fun search_forwards_every_returned_result() = runTest {
        val results = JSONArray()
        for (i in 1..7) {
            results.put(JSONObject().put("title", "T$i").put("url", "https://e.example/$i").put("text", "body$i"))
        }
        val out = JSONObject(ExaSearchClient.resultsJson(results, urlKey = "url", textKey = "text"))
        assertEquals(7, out.getJSONArray("results").length())
        assertEquals("body7", out.getJSONArray("results").getJSONObject(6).getString("text"))
    }

    // (b) HTTP 401 -> Result.failure.
    @Test fun search_http_401_is_failure() = runTest {
        val client = ExaSearchClient(clientFor(status = 401, body = "unauthorized"))
        val result = client.search("bad-key", "query")
        assertTrue(result.isFailure)
    }
}
