package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmWireProtocol

/**
 * Tells whether provider reasoning metadata may be dropped from an assistant message once
 * its turn has committed (Section 4.4). [Default] strips OpenRouter and OpenCode Go chat,
 * responses and messages routes and keeps Google-direct, custom-route and Gemini
 * `generate-content` metadata; [Never] keeps everything.
 *
 * OpenCode Go is a multi-upstream gateway, so replaying `reasoning_content` across turns into
 * another model family is the same risk as on OpenRouter. Gemini `generate-content` is the
 * exception: its `thoughtSignature` parts are required when replaying function-call history to
 * the same route, and [LlmProviderMetadata] is still gated by route and upstream. The production
 * decision is the [Default] policy, which DI passes explicitly to `OpenAiCompatLlmClient`;
 * [Never] exists for tests and an explicit opt-out only.
 */
fun interface LlmStripPolicy {
    /** Returns true when committed assistant messages of [route] must drop their metadata. */
    fun stripsOnCommit(route: LlmRoute): Boolean

    companion object {
        /** Keep every route's metadata. */
        val Never: LlmStripPolicy = LlmStripPolicy { false }

        /**
         * Production default: on for OpenRouter and OpenCode Go chat/responses/messages routes,
         * off for Google direct, custom and OpenCode Go Gemini generate-content.
         */
        val Default: LlmStripPolicy = LlmStripPolicy { route ->
            route.protocol != LlmWireProtocol.GENERATE_CONTENT &&
                (route.connectionId == LlmConnectionResolver.ID_OPENROUTER ||
                    route.connectionId == LlmConnectionResolver.ID_OPENCODE_GO)
        }
    }
}
