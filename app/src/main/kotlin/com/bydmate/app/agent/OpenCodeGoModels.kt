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
 * One OpenCode Go text model from `GET /inference/go/v1/models`: its id, display name, the
 * native wire [protocol] selected from its catalog metadata, and whether some regions refuse it.
 */
data class OpenCodeGoModel(
    val id: String,
    val name: String,
    val protocol: LlmWireProtocol,
    val regionLimited: Boolean = false,
)

/**
 * Fetches the OpenCode Go chat model list from `GET /inference/go/v1/models` and keeps every
 * model this app can serve on a native wire: chat-completions, responses, messages or
 * generate-content. Region-limited models stay selectable with the flag set; the provider
 * refuses them per region at request time.
 *
 * The endpoint's exact nesting is not pinned by public docs, so the parser is tolerant: it
 * accepts both observed `capabilities.tools` shapes, a missing `type`, and the native protocol
 * from either `recommended_api` or an `api` entry. A failed or empty fetch returns
 * [PINNED_MODELS] so the picker is never empty.
 */
@Singleton
class OpenCodeGoModels @Inject constructor(
    internal val httpClient: OkHttpClient,
) {
    /** Test seam: overrides the models URL. Production leaves it null. */
    internal var urlForTest: String? = null

    /**
     * Returns the eligible models, the default first and the rest ordered by display name, or
     * [PINNED_MODELS] when the fetch fails or yields no eligible entry. [apiKey] is sent as
     * a bearer token when non-blank; the app User-Agent is always sent. Never logs the key.
     */
    @Suppress("TooGenericExceptionCaught") // best-effort model list: any failure falls back to the pinned list
    suspend fun fetch(apiKey: String?): List<OpenCodeGoModel> = withContext(Dispatchers.IO) {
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

        /** Protocols the app can call, in fallback preference order when a model lists several. */
        private val SUPPORTED_PROTOCOLS = listOf(
            LlmWireProtocol.CHAT_COMPLETIONS,
            LlmWireProtocol.RESPONSES,
            LlmWireProtocol.MESSAGES,
            LlmWireProtocol.GENERATE_CONTENT,
        )

        /**
         * Fallback list pinned from the live catalog (2026-12-22): tools-capable text models,
         * not free or contributor-only, no request training. Region-limited models are flagged.
         */
        val PINNED_MODELS: List<OpenCodeGoModel> = orderedModels(
            listOf(
                OpenCodeGoModel("deepseek-v4-pro", "DeepSeek V4 Pro", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("deepseek-v4.1-flash", "DeepSeek V4.1 Flash 1214", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel(
                    "deepseek-v4.1-flash-fast",
                    "DeepSeek V4.1 Flash 1214 Fast",
                    LlmWireProtocol.CHAT_COMPLETIONS,
                ),
                OpenCodeGoModel("glm-5.3", "GLM-5.3", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("glm-5.3-fast", "GLM-5.3 Fast", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("glm-5.3-flash", "GLM-5.3-Flash", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("glm-5.4", "GLM-5.4", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("hy4", "Hy4", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("hy4-flash", "Hy4 flash", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("kimi-k3", "Kimi K3", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("kimi-k3.1-pro", "Kimi K3.1 Pro", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("kimi-k3.1-pro-fast", "Kimi K3.1 Pro Fast", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("longcat-2.5", "LongCat-2.5", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("mimo-v2.6-flash", "MiMo-V2.6-Flash", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("mimo-v2.6-pro", "MiMo-V2.6-Pro", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("minimax-m3.1-flash", "MiniMax M3.1 Flash", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("minimax-m4", "MiniMax M4", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("step-5", "Step 5", LlmWireProtocol.CHAT_COMPLETIONS),
                OpenCodeGoModel("gpt-5.6-luna", "GPT-5.6 Luna", LlmWireProtocol.RESPONSES),
                OpenCodeGoModel("gpt-6-luna", "GPT-6 Luna", LlmWireProtocol.RESPONSES),
                OpenCodeGoModel("grok-4.7", "Grok 4.7", LlmWireProtocol.RESPONSES, regionLimited = true),
                OpenCodeGoModel("muse-ember-1.1", "Muse Ember 1.1", LlmWireProtocol.RESPONSES, regionLimited = true),
                OpenCodeGoModel("claude-haiku-5-5", "Claude Haiku 5.5", LlmWireProtocol.MESSAGES),
                OpenCodeGoModel("minimax-m3", "MiniMax-M3", LlmWireProtocol.MESSAGES),
                OpenCodeGoModel("qwen3.7-plus", "Qwen3.7 Plus", LlmWireProtocol.MESSAGES),
                OpenCodeGoModel("qwen3.8-flash", "Qwen3.8 Flash", LlmWireProtocol.MESSAGES),
                OpenCodeGoModel("qwen3.8-max", "Qwen3.8 Max", LlmWireProtocol.MESSAGES),
                OpenCodeGoModel("qwen4-max", "Qwen4 Max", LlmWireProtocol.MESSAGES),
                OpenCodeGoModel("gemini-4-argon", "Gemini 4 Argon", LlmWireProtocol.GENERATE_CONTENT),
            ),
        )

        /**
         * Parses one models response body into eligible models, default first then ordered by
         * display name. Anything other than a `{"data":[...]}` object yields an empty list.
         */
        internal fun parseModels(body: String): List<OpenCodeGoModel> {
            val data = runCatching { JSONObject(body).optJSONArray("data") }.getOrNull()
                ?: return emptyList()
            val models = LinkedHashMap<String, OpenCodeGoModel>()
            for (i in 0 until data.length()) {
                val entry = data.optJSONObject(i)
                val model = entry?.let { eligibleModel(it) }
                if (model != null) models.putIfAbsent(model.id, model)
            }
            return orderedModels(models.values.toList())
        }

        private fun orderedModels(models: List<OpenCodeGoModel>): List<OpenCodeGoModel> =
            models.sortedWith(
                compareBy<OpenCodeGoModel> {
                    if (it.id == LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL) 0 else 1
                }
                    .thenBy { it.name.lowercase() }
                    .thenBy { it.id },
            )

        private fun eligibleModel(entry: JSONObject): OpenCodeGoModel? {
            if (entry.isNull("id")) return null
            val id = entry.optString("id").trim()
            if (id.isEmpty() || id.equals("null", ignoreCase = true)) return null
            if (id.endsWith("-free", ignoreCase = true)) return null
            if (id.contains("contributor", ignoreCase = true)) return null
            if (!isChatType(entry)) return null
            if (!supportsTools(entry)) return null
            val protocol = protocolOf(entry) ?: return null
            val go = entry.optJSONObject("go")
            if (go?.optBoolean("training", false) == true) return null
            return OpenCodeGoModel(
                id = id,
                name = displayName(entry, id),
                protocol = protocol,
                regionLimited = isRegionLimited(go),
            )
        }

        private fun displayName(entry: JSONObject, id: String): String {
            if (entry.isNull("name")) return id
            val name = entry.optString("name").trim()
            return if (name.isEmpty() || name.equals("null", ignoreCase = true)) id else name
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

        /**
         * Native protocol from `recommended_api` when the app speaks it, otherwise the first
         * supported key in the model's `api` table. Null when the app has no wire for it.
         */
        private fun protocolOf(entry: JSONObject): LlmWireProtocol? {
            val recommended = LlmWireProtocol.fromWire(entry.optString("recommended_api"))
            if (recommended != null) return recommended
            val api = entry.optJSONObject("api") ?: return null
            return SUPPORTED_PROTOCOLS.firstOrNull { api.has(it.wireName) }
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
