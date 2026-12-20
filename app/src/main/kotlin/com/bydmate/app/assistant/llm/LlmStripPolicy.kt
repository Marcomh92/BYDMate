package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnectionResolver

/**
 * Tells whether provider reasoning metadata may be dropped from an assistant message once
 * its turn has committed (Section 4.4). [Default] strips OpenRouter routes and keeps
 * Google-direct and custom-route metadata; [Never] keeps everything.
 *
 * The production decision is the [Default] policy, which DI passes explicitly to
 * `OpenAiCompatLlmClient`; [Never] exists for tests and an explicit opt-out only.
 */
fun interface LlmStripPolicy {
    /** Returns true when committed assistant messages of [route] must drop their metadata. */
    fun stripsOnCommit(route: LlmRoute): Boolean

    companion object {
        /** Keep every route's metadata. */
        val Never: LlmStripPolicy = LlmStripPolicy { false }

        /** Strip committed metadata for OpenRouter routes only; Google direct keeps it. */
        val OpenRouterOnly: LlmStripPolicy = LlmStripPolicy { route ->
            route.connectionId == LlmConnectionResolver.ID_OPENROUTER
        }

        /** Production default: on for OpenRouter routes, off for Google direct and custom routes. */
        val Default: LlmStripPolicy = OpenRouterOnly
    }
}
