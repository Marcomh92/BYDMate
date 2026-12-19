package com.bydmate.app.assistant.ports

/** One head-unit request; [action] is a `system_control.action` catalog value. */
data class SystemRequest(
    val action: String,
    val target: String? = null,
    val value: String? = null,
)

/** Outcome of a head-unit request. */
sealed interface SystemOutcome {
    data class Done(val detail: String? = null) : SystemOutcome

    data class Failure(val reason: PortFailure) : SystemOutcome
}

/** Head-unit functions: apps, split screen, navigation keys, screen, theme, sentry, hotspot, cluster. */
interface SystemPort {
    suspend fun perform(request: SystemRequest): SystemOutcome
}
