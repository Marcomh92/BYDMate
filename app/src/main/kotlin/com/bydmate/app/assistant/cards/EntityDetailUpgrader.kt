package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.Entity

/**
 * Fetches the detail version of a summary entity for `show_card` (Section 4.8).
 *
 * Implemented over the place and contact detail services (P1-U6/P3). [ShowCardTool] calls it only
 * for a summary entity and bounds the call with `AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS`;
 * returning null, throwing or overrunning the budget leaves the card at the summary data.
 */
fun interface EntityDetailUpgrader {
    /**
     * Returns the detail version of [entity], or null when details are unavailable. A place
     * detail lookup passes the entity's stored coordinates with the request so the lookup stays
     * anchored where the match was found (an `area`, `route` or `destination` search result).
     */
    suspend fun upgrade(entity: Entity): Entity?

    companion object {
        /** An upgrader that never fetches details; the card stays at what is already known. */
        val None: EntityDetailUpgrader = EntityDetailUpgrader { null }
    }
}
