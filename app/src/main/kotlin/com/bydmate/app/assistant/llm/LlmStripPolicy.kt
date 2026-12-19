package com.bydmate.app.assistant.llm

/**
 * Tells whether provider reasoning metadata may be dropped from an assistant message once
 * its turn has committed (Section 4.4). G1 verifies this per route; [Never] keeps all
 * metadata until then. `OpenAiCompatLlmClient` requires a policy at construction, so DI
 * wires the configured one explicitly instead of silently inheriting [Never].
 */
fun interface LlmStripPolicy {
    /** Returns true when committed assistant messages of [route] must drop their metadata. */
    fun stripsOnCommit(route: LlmRoute): Boolean

    companion object {
        /** Placeholder: keep every route's metadata until G1 verifies the strip flag. */
        val Never: LlmStripPolicy = LlmStripPolicy { false }
    }
}
