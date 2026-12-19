package com.bydmate.app.assistant.ports

/** Outcome of an `app_help` request. */
sealed interface AppHelpOutcome {
    data class Answer(val text: String) : AppHelpOutcome

    data class Failure(val reason: PortFailure) : AppHelpOutcome
}

/** Help about BYDMate itself: feature help, `changelog` and `status` (Section 4.7 `app_help`). */
interface AppHelpPort {
    suspend fun help(topic: String): AppHelpOutcome
}
