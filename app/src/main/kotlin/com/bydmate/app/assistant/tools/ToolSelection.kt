package com.bydmate.app.assistant.tools

/**
 * What decides which tools a turn sees (Section 4.6): its [origin] (automation turns keep only
 * [ToolAutomation.ALLOWED] tools) and whether cards are on (cards off hides [ToolRisk.UI] tools).
 */
data class ToolSelection(
    val origin: ToolOrigin,
    val cardsEnabled: Boolean = true,
)

/** The tools offered for one [ToolSelection], with their serialized provider-facing definitions. */
class ToolOffer internal constructor(
    val selection: ToolSelection,
    val tools: List<Tool>,
    /** The `"tools"` JSON array sent to the LLM, serialized once per selection (Section 4.6). */
    val schemaJson: String,
) {
    private val offeredNames: Set<String> = tools.map { it.name }.toSet()

    /** True when [name] is in the offered set. */
    fun offers(name: String): Boolean = name in offeredNames
}
