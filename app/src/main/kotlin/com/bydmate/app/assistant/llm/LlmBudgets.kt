package com.bydmate.app.assistant.llm

/**
 * Stream budgets and recovery windows of [OpenAiCompatLlmClient], in milliseconds.
 *
 * @property firstByteTimeoutMs Maximum wait for the first stream chunk (8 s).
 * @property idleTimeoutMs Maximum silence between two chunks (10 s).
 * @property totalTimeoutMs Maximum duration of one attempt (20 s).
 * @property retryWindowMs Retry the primary once while less than this much time has elapsed
 *   since the round started and no text delta reached the caller (6 s).
 * @property fallbackWindowMs Use the configured fallback connection while less than this
 *   much time has elapsed since the round started (12 s).
 */
data class LlmBudgets(
    val firstByteTimeoutMs: Long = 8_000,
    val idleTimeoutMs: Long = 10_000,
    val totalTimeoutMs: Long = 20_000,
    val retryWindowMs: Long = 6_000,
    val fallbackWindowMs: Long = 12_000,
)
