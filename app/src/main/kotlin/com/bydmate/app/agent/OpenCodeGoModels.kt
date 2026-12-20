package com.bydmate.app.agent

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Fetches the OpenCode Go chat model list from `GET /inference/go/v1/models` and keeps only
 * models usable on the chat-completions wire this app speaks.
 *
 * The endpoint's exact nesting is not pinned by public docs, so the parser is tolerant: it
 * accepts both observed `capabilities.tools` shapes, both chat-native signals and a missing
 * `type`. A failed or empty fetch returns [PINNED_MODELS] so the picker is never empty.
 */
@Singleton
class OpenCodeGoModels @Inject constructor(
    internal val httpClient: OkHttpClient,
) {
    /** Test seam: overrides the models URL. Production leaves it null. */
    internal var urlForTest: String? = null

    /**
     * Returns the eligible model ids, the default first and the rest alphabetically, or
     * [PINNED_MODELS] when the fetch fails or yields no eligible entry. [apiKey] is sent as
     * a bearer token when non-blank; the app User-Agent is always sent. Never logs the key.
     */
    @Suppress("TooGenericExceptionCaught") // best-effort model list: any failure falls back to the pinned list
    suspend fun fetch(apiKey: String?): List<String> = withContext(Dispatchers.IO) {
        try {
            val builder = Request.Builder()
                .url(urlForTest ?: MODELS_URL)
                .header(LlmRequestHeaders.USER_AGENT, LlmRequestHeaders.userAgent())
            if (!apiKey.isNullOrBlank()) builder.header("Authorization", "Bearer $apiKey")
            httpClient.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "models fetch HTTP ${response.code}; using pinned list")
                    return@withContext PINNED_MODELS
                }
                val parsed = parseModels(response.body?.string().orEmpty())
                if (parsed.isEmpty()) {
                    Log.w(TAG, "models fetch returned no eligible models; using pinned list")
                    PINNED_MODELS
                } else {
                    parsed
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "models fetch failed (${e.javaClass.simpleName}); using pinned list")
            PINNED_MODELS
        }
    }

    companion object {
        private const val TAG = "OpenCodeGoModels"
        const val MODELS_URL = "https://opencode.ai/inference/go/v1/models"

        /** Fallback list pinned from research (plan §2): chat-native, tools, no training, no region limit. */
        val PINNED_MODELS: List<String> = listOf(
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
        )

        /**
         * Parses one models response body into eligible ids, default first then alphabetically.
         * Anything other than a `{"data":[...]}` object yields an empty list.
         */
        internal fun parseModels(body: String): List<String> {
            val data = runCatching { JSONObject(body).optJSONArray("data") }.getOrNull()
                ?: return emptyList()
            val ids = LinkedHashSet<String>()
            for (i in 0 until data.length()) {
                val entry = data.optJSONObject(i) ?: continue
                if (isEligible(entry)) ids += entry.optString("id").trim()
            }
            return ids.sortedWith(
                compareBy<String> { if (it == LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL) 0 else 1 }
                    .thenBy { it },
            )
        }

        private fun isEligible(entry: JSONObject): Boolean {
            if (entry.isNull("id")) return false
            val id = entry.optString("id").trim()
            if (id.isEmpty() || id.equals("null", ignoreCase = true)) return false
            if (id.endsWith("-free", ignoreCase = true)) return false
            if (id.contains("contributor", ignoreCase = true)) return false
            if (!isChatType(entry)) return false
            if (!supportsTools(entry)) return false
            if (!isChatNative(entry)) return false
            val go = entry.optJSONObject("go")
            if (go?.optBoolean("training", false) == true) return false
            if (isRegionLimited(go)) return false
            return true
        }

        /** `type` absent or `"chat"`; other values (`decision`, `embedding`, ...) are excluded. */
        private fun isChatType(entry: JSONObject): Boolean {
            val raw = entry.opt("type") ?: return true
            if (raw == JSONObject.NULL) return true
            return raw.toString().trim().equals("chat", ignoreCase = true)
        }

        /** Tools supported as either `capabilities.tools == true` or `capabilities.tools.supported == true`. */
        private fun supportsTools(entry: JSONObject): Boolean =
            when (val tools = entry.optJSONObject("capabilities")?.opt("tools")) {
                is Boolean -> tools
                is JSONObject -> tools.optBoolean("supported", false)
                else -> false
            }

        /** Chat-native when `recommended_api` is `chat-completions` or `api` has a `chat-completions` key. */
        private fun isChatNative(entry: JSONObject): Boolean {
            if (entry.optString("recommended_api").trim() == "chat-completions") return true
            return entry.optJSONObject("api")?.has("chat-completions") == true
        }

        /** True when `go.limited_regions` is present and non-empty in any JSON shape. */
        private fun isRegionLimited(go: JSONObject?): Boolean {
            val value = go?.opt("limited_regions") ?: return false
            return when (value) {
                JSONObject.NULL -> false
                is JSONArray -> value.length() > 0
                is JSONObject -> value.length() > 0
                is String -> value.isNotBlank()
                is Boolean -> value
                else -> true
            }
        }
    }
}
