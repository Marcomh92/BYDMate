package com.bydmate.app.assistant.llm

/**
 * Narrow settings boundary of the transport: the reasoning effort sent as OpenRouter
 * `reasoning.effort` and Google `reasoning_effort`. `OpenAiCompatLlmClient` requires a
 * provider at construction, so DI (P1-U5 `AssistantModule`) must pass a provider backed by
 * `AssistantSettings`; [Default] is only a placeholder for tests and pre-settings wiring.
 */
fun interface LlmSettingsProvider {
    /** Returns the effort name (`minimal`, `low`, `medium`); a blank value means the default. */
    suspend fun reasoningEffort(): String

    companion object {
        /** Placeholder effort until `AssistantSettings` provides the setting. */
        const val DEFAULT_REASONING_EFFORT = "minimal"

        /** Provider that always returns [DEFAULT_REASONING_EFFORT]; not wired by default. */
        val Default: LlmSettingsProvider = LlmSettingsProvider { DEFAULT_REASONING_EFFORT }
    }
}
