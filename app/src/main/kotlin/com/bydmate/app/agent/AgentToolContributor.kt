package com.bydmate.app.agent

import org.json.JSONObject

/**
 * One pack of agent tools that plugs into [AgentFeatureTools] instead of growing
 * [AgentTools] (which already carries ~35 tools and an 18-parameter constructor).
 *
 * A contributor owns a disjoint set of tool names. [schemas], [supports] and [execute] must agree:
 * every name advertised by [schemas] must return true from [supports] and be handled by [execute].
 * That agreement is **not** enforced by [AgentTools] at runtime — its legacy `when` is evaluated
 * first, so a pack whose name collides with a legacy tool would be advertised and never reached.
 * Each pack therefore proves its own contract in its own tests, and new names must stay out of the
 * legacy set.
 *
 * Contributors are collected as a Hilt `@IntoSet` multibinding. [key] is a stable ordering token
 * (not a tool name) so the serialized schema array stays byte-identical across turns and builds —
 * the LLM prompt cache depends on that stability.
 */
interface AgentToolContributor {
    /** Stable ordering token, e.g. `"choice"`. Never shown to the model. */
    val key: String

    /**
     * False when this pack must not be offered to an automation-origin turn. An automation runs
     * with no user in front of it, so an interactive pick list there would put options on screen
     * that the driver never asked for and that the next real conversation would inherit.
     */
    val offeredInAutomation: Boolean get() = true

    /**
     * False when this pack cannot run in the current configuration, e.g. its API key is not set.
     * [schemas], [supports] and [execute] stay static; [AgentFeatureTools] asks this once per
     * session when building the advertised schema list, and [execute] re-reads the setting live so
     * a key removed mid-session still fails closed.
     */
    suspend fun available(): Boolean = true

    /** OpenAI `function` schema objects for this pack. Keep the total budget small. */
    fun schemas(): List<JSONObject>

    /** True when [execute] handles [name]. Must agree with [schemas]. */
    fun supports(name: String): Boolean

    /**
     * Executes [call] when it belongs to this pack.
     *
     * @param args the already-parsed [call] arguments, so every pack sees the same
     *   parse-failure behaviour as the legacy branches in [AgentTools.execute].
     * @return a compact JSON result string, or null when [call] is not owned here so the
     *   next contributor gets a chance.
     */
    suspend fun execute(call: AgentToolCall, args: JSONObject): String?
}
