package com.bydmate.app.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Exa (api.exa.ai) client for the web_search tool, BYOK (bring your own API key).
 *
 * The request omits `numResults`, so Exa applies its own page-size default; every result the
 * provider returns is forwarded with its full text — no local result or character cap.
 */
@Singleton
class ExaSearchClient @Inject constructor(private val http: OkHttpClient) {

    /** Full Exa results for [query]; the provider response bounds the size, never a local clip. */
    suspend fun search(apiKey: String, query: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().apply {
                put("query", query)
                put("contents", JSONObject().put("text", true))
            }
            val request = Request.Builder()
                .url(SEARCH_URL)
                .addHeader("x-api-key", apiKey)
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val body = resp.body?.string().takeUnless { it.isNullOrBlank() }
                    ?: throw IOException("empty body")
                val results = JSONObject(body).optJSONArray("results") ?: JSONArray()
                resultsJson(results, urlKey = "url", textKey = "text")
            }
        }
    }

    companion object {
        private const val SEARCH_URL = "https://api.exa.ai/search"

        /** The web_search tool's JSON: every `{title, url, text}` entry with its full text;
         *  [urlKey] and [textKey] name the engine's own fields. */
        internal fun resultsJson(results: JSONArray, urlKey: String, textKey: String): String {
            val out = JSONArray()
            for (i in 0 until results.length()) {
                val r = results.getJSONObject(i)
                out.put(JSONObject().apply {
                    put("title", r.optString("title"))
                    put("url", r.optString(urlKey))
                    put("text", r.optString(textKey))
                })
            }
            return JSONObject().put("results", out).toString()
        }
    }
}
