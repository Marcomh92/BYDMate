package com.bydmate.app.agent

import com.bydmate.app.R
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.util.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import javax.inject.Inject
import javax.inject.Singleton

/** One LLM connection resolved from Settings; [protocol] selects the wire family it is called on. */
data class LlmConnection(
    val id: String,
    val label: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    /** Raw JSON object merged into every request body; only the custom slot fills it (#167). */
    val extraJson: String = "",
    /** Wire protocol the request is sent on; only OpenCode Go models use a non-chat wire. */
    val protocol: LlmWireProtocol = LlmWireProtocol.CHAT_COMPLETIONS,
)

/**
 * Resolves the four connection slots (OpenRouter / Google / OpenCode Go / custom) from the
 * settings table. A connection is "configured" when every field it needs is non-blank; Google
 * and OpenCode Go default their model ([DEFAULT_GOOGLE_MODEL],
 * [DEFAULT_OPENCODE_GO_MODEL]) when blank, so only the key is required.
 */
@Singleton
class LlmConnectionResolver @Inject constructor(
    private val settingsRepository: SettingsRepository,
) {
    /** App-language strings for the default custom label; null in direct-constructor callers. */
    @Volatile private var strings: AppStrings? = null

    @Inject
    internal fun injectStrings(strings: AppStrings) {
        this.strings = strings
    }

    /** Returns the connection if fully configured, else null. */
    suspend fun get(id: String): LlmConnection? = when (id) {
        ID_OPENROUTER -> {
            val key = str(SettingsRepository.KEY_OPENROUTER_API_KEY)
            val model = str(SettingsRepository.KEY_OPENROUTER_MODEL)
            if (key.isBlank() || model.isBlank()) null
            else LlmConnection(ID_OPENROUTER, "OpenRouter", OPENROUTER_BASE_URL, key, model)
        }
        ID_GOOGLE -> {
            val key = str(SettingsRepository.KEY_GOOGLE_API_KEY)
            if (key.isBlank()) null
            else LlmConnection(
                ID_GOOGLE,
                "Google",
                GOOGLE_BASE_URL,
                key,
                str(SettingsRepository.KEY_GOOGLE_MODEL).ifBlank { DEFAULT_GOOGLE_MODEL },
            )
        }
        ID_OPENCODE_GO -> {
            val key = str(SettingsRepository.KEY_OPENCODE_GO_API_KEY)
            if (key.isBlank()) null
            else {
                val protocol = openCodeGoProtocol(settingsRepository)
                LlmConnection(
                    ID_OPENCODE_GO,
                    "OpenCode Go",
                    openCodeGoBaseUrl(protocol),
                    key,
                    str(SettingsRepository.KEY_OPENCODE_GO_MODEL).ifBlank { DEFAULT_OPENCODE_GO_MODEL },
                    protocol = protocol,
                )
            }
        }
        ID_CUSTOM -> {
            val url = str(SettingsRepository.KEY_CUSTOM_BASE_URL).trim().trimEnd('/')
            val key = str(SettingsRepository.KEY_CUSTOM_API_KEY)
            val model = str(SettingsRepository.KEY_CUSTOM_MODEL)
            if (url.isBlank() || key.isBlank() || model.isBlank()) null
            else LlmConnection(
                ID_CUSTOM,
                str(SettingsRepository.KEY_CUSTOM_NAME).ifBlank { defaultCustomLabel() },
                url, key, model,
                str(SettingsRepository.KEY_CUSTOM_EXTRA_JSON),
            )
        }
        else -> null
    }

    suspend fun configured(): List<LlmConnection> =
        listOf(ID_OPENROUTER, ID_GOOGLE, ID_OPENCODE_GO, ID_CUSTOM).mapNotNull { get(it) }

    /**
     * The chosen primary slot, or — when it is unset or not fully configured — the first
     * configured slot. Users who fill in only the custom connection rarely open the
     * primary selector (#172), so the agent must not report "not configured" while a
     * usable connection exists.
     */
    suspend fun primary(): LlmConnection? = get(primaryId()) ?: configured().firstOrNull()

    /** Fallback connection, or null when unset, unconfigured, or same as primary. */
    suspend fun fallback(): LlmConnection? {
        val id = str(SettingsRepository.KEY_AGENT_FALLBACK_CONN)
        if (id.isBlank() || id == primary()?.id) return null
        return get(id)
    }

    private suspend fun primaryId(): String =
        str(SettingsRepository.KEY_AGENT_PRIMARY_CONN).ifBlank { ID_OPENROUTER }

    private suspend fun str(key: String): String = settingsRepository.getString(key, "")

    /**
     * The default selector label for an unnamed custom connection: the app-language string
     * resource when [strings] is injected, else [FALLBACK_CUSTOM_LABEL] for non-Context callers
     * (direct constructors in tests; `KeyIntake` probes do not use the label).
     */
    private fun defaultCustomLabel(): String =
        strings?.get(R.string.assistant_connection_custom_default) ?: FALLBACK_CUSTOM_LABEL

    companion object {
        const val ID_OPENROUTER = "openrouter"
        const val ID_GOOGLE = "google"
        const val ID_OPENCODE_GO = "opencode_go"
        const val ID_CUSTOM = "custom"
        const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"
        const val GOOGLE_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai"

        /** OpenCode Go chat-completions and Responses base; messages live at `/anthropic/v1`. */
        const val OPENCODE_GO_BASE_URL = "https://opencode.ai/inference/go/openai/v1"
        const val OPENCODE_GO_ANTHROPIC_BASE_URL = "https://opencode.ai/inference/go/anthropic/v1"
        const val OPENCODE_GO_GEMINI_BASE_URL = "https://opencode.ai/inference/go/google/v1beta"

        /** The wire base URL for an OpenCode Go model's [protocol]. */
        fun openCodeGoBaseUrl(protocol: LlmWireProtocol): String = when (protocol) {
            LlmWireProtocol.CHAT_COMPLETIONS,
            LlmWireProtocol.RESPONSES,
            -> OPENCODE_GO_BASE_URL
            LlmWireProtocol.MESSAGES -> OPENCODE_GO_ANTHROPIC_BASE_URL
            LlmWireProtocol.GENERATE_CONTENT -> OPENCODE_GO_GEMINI_BASE_URL
        }

        /**
         * The stored OpenCode Go protocol; blank, unknown or absent values mean the chat
         * completions wire (existing installs and the default model keep working unchanged).
         */
        suspend fun openCodeGoProtocol(settingsRepository: SettingsRepository): LlmWireProtocol =
            LlmWireProtocol.fromWire(
                settingsRepository.getString(SettingsRepository.KEY_OPENCODE_GO_MODEL_PROTOCOL, ""),
            ) ?: LlmWireProtocol.CHAT_COMPLETIONS

        /** Default for new users only: the Lite tier, cheapest and fastest of the current line,
         *  which is what the voice path is tuned for. */
        const val DEFAULT_OPENROUTER_MODEL = "google/gemini-3.5-flash-lite"
        const val DEFAULT_GOOGLE_MODEL = "gemini-3.5-flash-lite"

        /** OpenCode Go default: a chat-completions-native fast-tier model with tools. */
        const val DEFAULT_OPENCODE_GO_MODEL = "glm-5.3-flash"
        /** English fallback of resource [R.string.assistant_connection_custom_default] for
         *  non-Context callers only. The Hilt-injected resolver reads the localized resource. */
        internal const val FALLBACK_CUSTOM_LABEL = "Custom"
    }
}

/**
 * Warms the pooled HTTP connection to the primary LLM endpoint when push-to-talk starts a voice
 * session, so the turn's first request does not pay DNS + TCP + TLS inside the reply latency.
 * Reuses [OpenRouterClient.prewarm] (`HttpPrewarm`) on the shared connection pool; a no-op when
 * no connection is fully configured, so an install without a key or model makes no network call.
 */
@Singleton
class LlmConnectionPrewarmer @Inject constructor(
    private val connections: LlmConnectionResolver,
    private val client: OpenRouterClient,
) {
    /**
     * Warms the primary connection's host, or does nothing when none is configured. Suspends
     * only for the settings lookup; the request itself runs on OkHttp's dispatcher and is never
     * awaited. A failed lookup or enqueue skips the warmup; cancellation propagates without
     * firing the request.
     */
    @Suppress("TooGenericExceptionCaught") // best-effort: a failed settings lookup must not reach the voice path
    suspend fun prewarm() {
        val primary = try {
            connections.primary()
        } catch (e: CancellationException) {
            throw e
        } catch (ignored: Exception) {
            return
        } ?: return
        currentCoroutineContext().ensureActive()
        runCatching { client.prewarm(primary.baseUrl) }
    }
}
