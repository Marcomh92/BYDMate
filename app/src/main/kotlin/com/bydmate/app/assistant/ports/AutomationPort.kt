package com.bydmate.app.assistant.ports

/** One automation rule as the `automations` tool lists it. */
data class AutomationRuleSummary(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val description: String? = null,
)

/** Outcome of listing automation rules. */
sealed interface AutomationListOutcome {
    data class Rules(val rules: List<AutomationRuleSummary>) : AutomationListOutcome

    data class Failure(val reason: PortFailure) : AutomationListOutcome
}

/** Outcome of running, enabling, disabling or creating an automation rule. */
sealed interface AutomationOutcome {
    data class Done(val detail: String? = null) : AutomationOutcome

    data class Failure(val reason: PortFailure) : AutomationOutcome
}

/** Builder guide plus the saved places a rule can refer to (Section 4.7 `create_automation`). */
sealed interface AutomationGuideOutcome {
    data class Guide(val text: String, val savedPlaces: List<String> = emptyList()) : AutomationGuideOutcome

    data class Failure(val reason: PortFailure) : AutomationGuideOutcome
}

/** Automation rules: list, run, enable or disable, and create from a validated rule spec. */
interface AutomationPort {
    suspend fun list(): AutomationListOutcome

    suspend fun run(id: String): AutomationOutcome

    suspend fun setEnabled(id: String, enabled: Boolean): AutomationOutcome

    suspend fun builderGuide(): AutomationGuideOutcome

    suspend fun create(specJson: String): AutomationOutcome
}
