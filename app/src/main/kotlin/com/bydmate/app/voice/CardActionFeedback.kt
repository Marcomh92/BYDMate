package com.bydmate.app.voice

import com.bydmate.app.R

/**
 * Maps card-action machine reason tags to localized feedback resources.
 *
 * Card outcomes carry English model-facing `message`/`manual` sentences; card actions never enter
 * history, so their Toasts use these localized resources instead. Place/contact call card tags
 * report what the call starter actually did (started, dial screen opened, permission, no
 * phone/number, expiry); the contact-specific no-number/expiry strings avoid place wording.
 * Unknown tags return null so the UI uses the localized generic done/failed string, never the
 * English model message.
 */
internal object CardActionFeedback {

    private val CALL_FEEDBACK_RES: Map<String, Int> = mapOf(
        "call_started" to R.string.call_feedback_started,
        "call_dial_opened" to R.string.call_feedback_dial_opened,
        "call_permission_denied" to R.string.call_feedback_permission_denied,
        "call_failed" to R.string.call_feedback_failed,
        "call_no_phone" to R.string.call_feedback_no_phone,
        "call_expired" to R.string.call_feedback_expired,
        "contact_call_no_phone" to R.string.call_feedback_contact_no_number,
        "contact_call_expired" to R.string.call_feedback_contact_expired,
    )

    private val NAV_FEEDBACK_RES: Map<String, Int> = mapOf(
        "guidance_started" to R.string.nav_feedback_guidance_started,
        "guidance_started_with_stops" to R.string.nav_feedback_guidance_started_with_stops,
        "route_reissued_guidance_restarted" to R.string.nav_feedback_route_reissued,
        "stops_dropped_add_them_in_maps" to R.string.nav_feedback_stops_dropped,
        "google_maps_has_no_clear_intent" to R.string.nav_feedback_clear_unsupported,
        "navigator_has_no_clear_intent" to R.string.nav_feedback_clear_unsupported,
        "search_only_not_started" to R.string.nav_feedback_search_only,
        "tap_the_start_button" to R.string.nav_feedback_tap_start,
        "navigator_has_no_waypoints" to R.string.nav_feedback_no_waypoints,
        "no_waypoints_support" to R.string.nav_feedback_no_waypoints,
        "google_maps_not_installed" to R.string.nav_feedback_not_installed,
        "google_maps_launch_failed" to R.string.nav_feedback_launch_failed,
        "navigator_not_installed" to R.string.nav_feedback_not_installed,
        "route_url_too_long" to R.string.nav_feedback_route_too_long,
        "missing_destination" to R.string.nav_feedback_missing_destination,
        "no_active_route" to R.string.nav_feedback_no_active_route,
        "too_many_stops" to R.string.nav_feedback_too_many_stops,
        "provider_changed" to R.string.nav_feedback_provider_changed,
    )

    fun feedbackRes(tag: String): Int? =
        CALL_FEEDBACK_RES[tag] ?: if (tag.startsWith("waypoints_dropped_")) {
            R.string.nav_feedback_waypoints_dropped
        } else {
            NAV_FEEDBACK_RES[tag]
        }
}
