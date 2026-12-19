package com.bydmate.app.assistant.tools

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The set of tools the harness can offer (Section 4.6, AV-06).
 *
 * Collects the Hilt `Set<Tool>` multibinding, sorts tools by name and asserts unique snake_case
 * names with valid descriptions. Offering filters by origin (automation keeps only
 * [ToolAutomation.ALLOWED] tools), [Tool.available] and the cards setting ([ToolRisk.UI] tools
 * are hidden when cards are off). The offered list and its serialized definitions are built once
 * per [ToolSelection] and cached so schema bytes stay identical within a session; call
 * [clearCache] when a new session starts so availability is evaluated again.
 */
@Singleton
class ToolRegistry @Inject constructor(tools: Set<@JvmSuppressWildcards Tool>) {

    private val ordered: List<Tool>
    private val byName: Map<String, Tool>
    private val cacheLock = Any()
    private val offers = HashMap<ToolSelection, ToolOffer>()
    private val offerMutex = Mutex()
    private var generation = 0L

    init {
        val sorted = tools.sortedBy { it.name }
        for (tool in sorted) validateTool(tool)
        val duplicates = sorted.groupBy { it.name }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Duplicate tool names: $duplicates" }
        ordered = sorted
        byName = sorted.associateBy { it.name }
    }

    /** All registered tools, sorted by [Tool.name]. */
    val tools: List<Tool> get() = ordered

    /** Looks up a registered tool by name; null when no tool has that name. */
    fun find(name: String): Tool? = byName[name]

    /** Returns the offered set for [selection], building and caching it on first use. */
    suspend fun offer(selection: ToolSelection): ToolOffer {
        synchronized(cacheLock) { offers[selection] }?.let { return it }
        return offerMutex.withLock {
            synchronized(cacheLock) { offers[selection] }?.let { return@withLock it }
            val buildGeneration = synchronized(cacheLock) { generation }
            val built = buildOffer(selection)
            synchronized(cacheLock) {
                // A clearCache() during the build makes availability stale; serve this caller but
                // leave the cache empty for the next session.
                if (generation == buildGeneration) offers[selection] = built
            }
            built
        }
    }

    /**
     * Drops cached offers so the next [offer] call re-evaluates [Tool.available]. A build already
     * in flight when the cache is cleared is returned to its caller but not cached.
     */
    fun clearCache() {
        synchronized(cacheLock) {
            offers.clear()
            generation++
        }
    }

    private suspend fun buildOffer(selection: ToolSelection): ToolOffer {
        val availability = AvailabilityContext(selection.origin)
        val offered = ordered.filter { tool -> isOfferedByPolicy(tool, selection) && tool.available(availability) }
        val definitions = offered.map { tool ->
            ToolJson.obj(
                "name" to tool.name,
                "description" to tool.description,
                "parameters" to tool.schema.jsonMap,
            )
        }
        return ToolOffer(selection, offered, ToolJson.encode(definitions))
    }

    private fun isOfferedByPolicy(tool: Tool, selection: ToolSelection): Boolean {
        if (selection.origin == ToolOrigin.AUTOMATION && tool.policy.automation != ToolAutomation.ALLOWED) return false
        if (tool.policy.risk == ToolRisk.UI && !selection.cardsEnabled) return false
        return true
    }

    private fun validateTool(tool: Tool) {
        require(NAME_PATTERN.matches(tool.name)) { "Tool name must be snake_case: ${tool.name}" }
        require(tool.description.isNotBlank()) { "Tool ${tool.name} needs a description" }
        require(tool.description.length <= MAX_DESCRIPTION_CHARS) {
            "Tool ${tool.name} description exceeds $MAX_DESCRIPTION_CHARS characters"
        }
    }

    private companion object {
        const val MAX_DESCRIPTION_CHARS = 600
        val NAME_PATTERN = Regex("[a-z][a-z0-9_]*")
    }
}
