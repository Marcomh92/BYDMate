package com.bydmate.app.navdata

/**
 * True when [this] snapshot holds evidence of [family]'s route seen at or after [sinceMs].
 *
 * Evidence is active guidance of the hub's [hubFamily] updated at or after [sinceMs], or
 * route facts of that family stamped at or after [sinceMs]. Route facts count even when the
 * hub is not active, so notification-only Google guidance confirms a restore, preview,
 * launch or native Start press; a zero stamp is unknown and never confirms, and evidence
 * older than [sinceMs] predates the marker being confirmed.
 */
internal fun NavGuidanceHub.Snapshot.guidanceSeenSince(
    family: NavGuidanceHub.GuidanceFamily,
    hubFamily: NavGuidanceHub.GuidanceFamily?,
    sinceMs: Long,
): Boolean = hubFamily == family && (
    (active && lastUpdateMs >= sinceMs) ||
        (routeFacts.hasData && routeFacts.updatedAtMs > 0L && routeFacts.updatedAtMs >= sinceMs)
    )

/**
 * True when [this] snapshot currently reports [family]'s guidance or route facts: active
 * guidance of the hub's [hubFamily], or non-empty route facts of that family.
 *
 * Notification-only route facts (no active guidance) count as well, widening the check beyond
 * [NavGuidanceHub.Snapshot.active] for callers that only need to know the navigator is
 * routing; a facts-only snapshot of another family never matches.
 */
internal fun NavGuidanceHub.Snapshot.hasGuidanceOf(
    family: NavGuidanceHub.GuidanceFamily,
    hubFamily: NavGuidanceHub.GuidanceFamily?,
): Boolean = hubFamily == family && (active || routeFacts.hasData)
