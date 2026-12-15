package com.bydmate.app.agent

import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Dispatches tool calls to the installed [AgentToolContributor] packs.
 *
 * Contributors are sorted by [AgentToolContributor.key] rather than iterated in set order so
 * [schemas] serializes identically when no pack changed — the static schema prefix is part of
 * the cached LLM prompt. Keys must be unique for that ordering to be a contract; a duplicate is a
 * wiring bug that falls back to Dagger's set order.
 *
 * With no contributors installed the registry is empty, which keeps unit tests that construct
 * [AgentTools] directly on the legacy tool set.
 */
@Singleton
class AgentFeatureTools @Inject constructor(
    contributors: Set<@JvmSuppressWildcards AgentToolContributor>,
) {
    private val ordered: List<AgentToolContributor> = contributors.sortedBy { it.key }

    /**
     * Static/ungated schema objects from every pack, in stable key order; availability is ignored.
     * The live session advertises [availableSchemas] instead.
     *
     * @param includeAutomationTools false for an automation-origin turn, which hides packs that must
     *   not run without a user ([AgentToolContributor.offeredInAutomation]).
     */
    fun schemas(includeAutomationTools: Boolean = true): List<JSONObject> =
        ordered.filter { includeAutomationTools || it.offeredInAutomation }.flatMap { it.schemas() }

    /**
     * Schema objects from every pack that is both allowed in this turn and [available][
     * AgentToolContributor.available]. This is what the live session advertises to the model.
     */
    suspend fun availableSchemas(includeAutomationTools: Boolean = true): List<JSONObject> =
        ordered
            .filter { includeAutomationTools || it.offeredInAutomation }
            .filter { it.available() }
            .flatMap { it.schemas() }

    /** True when some pack claims [name], whether or not it may run in the current session. */
    fun supports(name: String): Boolean = ordered.any { it.supports(name) }

    /**
     * True when [name] appears in the static/ungated schema list; availability is ignored.
     * [availableAdvertised] is the live session check.
     */
    fun advertised(name: String, includeAutomationTools: Boolean = true): Boolean =
        schemas(includeAutomationTools).any {
            it.optJSONObject("function")?.optString("name") == name
        }

    /** True when [name] is advertised by an available pack in this turn's tool list. */
    suspend fun availableAdvertised(name: String, includeAutomationTools: Boolean = true): Boolean =
        availableSchemas(includeAutomationTools).any {
            it.optJSONObject("function")?.optString("name") == name
        }

    /**
     * Runs the pack that claims [call].
     *
     * @param allowAutomationTools false for an automation-origin turn: a pack with
     *   [AgentToolContributor.offeredInAutomation] false is skipped entirely.
     * @return the pack's compact JSON result, or null when no pack handled the name — either it is
     *   unknown, skipped by the automation policy, or its pack is unavailable
     *   ([AgentToolContributor.available]).
     */
    suspend fun execute(
        call: AgentToolCall,
        args: JSONObject,
        allowAutomationTools: Boolean = true,
    ): String? {
        return ordered
            .filter { allowAutomationTools || it.offeredInAutomation }
            .filter { it.supports(call.name) }
            .filter { it.available() }
            .firstNotNullOfOrNull { it.execute(call, args) }
    }
}
