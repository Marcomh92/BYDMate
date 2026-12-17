package com.bydmate.app.agent

import com.bydmate.app.agent.call.callContactSchema
import com.bydmate.app.agent.call.callPlaceSchema
import com.bydmate.app.agent.choice.presentOptionsSchema
import com.bydmate.app.agent.contacts.navigateToContactSchema
import com.bydmate.app.agent.contacts.searchContactsSchema
import com.bydmate.app.agent.context.navigationContextSchema
import com.bydmate.app.agent.nav.navigationStartSchema
import com.bydmate.app.agent.nav.navigationStatusSchema
import com.bydmate.app.agent.place.placeDetailsSchema
import com.bydmate.app.agent.poi.BravePlacePoiClient
import com.bydmate.app.agent.poi.findOnRouteSchema
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.mockk
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T1 (A2) routing/description/enum drift pins. Each pairwise boundary is owned once on the
 * higher-precedence tool ("Use … Not for …") and the fallback tool carries only its trigger,
 * so these tests pin the trigger phrases that encode each boundary — not whole paragraphs.
 *
 * Break vectors:
 * - call pair boundaries swapped or dropped; `phone_index`/`number` descriptions losing the
 *   same-row conflict rule; a raw `phone` parameter appearing on either call tool.
 * - nav trio roles bleeding into each other (energy vs live guidance vs identity).
 * - place cluster precedence inverted (area search claiming one named place, web search
 *   claiming place lookups); charger staleness wording lost.
 * - `present_options.kind` enum changed, reordered, or copied onto unsafe surfaces
 *   (vehicle_control actions, automation actions, Brave codes, route app aliases).
 * - descriptions promising conditional keys/statuses the producers do not emit
 *   (validation `{error,hint}` only, conditional brave `surface`/`hint`).
 */
class AssistantRoutingContractTest {

    private fun functionOf(schema: JSONObject): JSONObject = schema.getJSONObject("function")

    private fun coreFunction(name: String, brave: Boolean = false): JSONObject {
        val schemas = agentToolSchemas(true, braveWebSearch = brave)
        return (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function") }
            .single { it.getString("name") == name }
    }

    private fun properties(function: JSONObject): JSONObject =
        function.getJSONObject("parameters").getJSONObject("properties")

    private fun enumValues(property: JSONObject): List<String> {
        val array: JSONArray = property.getJSONArray("enum")
        return (0 until array.length()).map(array::getString)
    }

    private fun assertDescriptionContains(function: JSONObject, vararg fragments: String) {
        val description = function.getString("description")
        for (fragment in fragments) {
            assertTrue("description of ${function.getString("name")} must contain <$fragment>: $description",
                description.contains(fragment))
        }
    }

    // ── Call pair ──────────────────────────────────────────────────────────────

    @Test fun `call_contact owns contacts and defers places to call_place`() {
        val fn = functionOf(callContactSchema())
        assertDescriptionContains(
            fn,
            "Use for 'call <contact>' or a picked contact option",
            "not for a place \u2014 use call_place",
            "Resolve from the phone book only",
            "never dials: confirmation_requested",
            "no_number means no callable stored number \u2014 never invent one",
        )
        val props = properties(fn)
        assertFalse("call_contact must never accept a model-supplied phone", props.has("phone"))
        assertEquals("integer", props.getJSONObject("phone_index").getString("type"))
        assertEquals(1, props.getJSONObject("phone_index").getInt("minimum"))
        assertTrue(
            props.getJSONObject("phone_index").getString("description")
                .contains("1-based position in the contact's complete stored number list"),
        )
        assertTrue(
            props.getJSONObject("number").getString("description")
                .contains("Verified number from a prior lookup"),
        )
        assertTrue(
            props.getJSONObject("number").getString("description")
                .contains("must name the same row (otherwise invalid_phone_index)"),
        )
        assertTrue(
            props.getJSONObject("number").getString("description")
                .contains("must be one of that contact's stored numbers (never invented)"),
        )
    }

    @Test fun `call_place owns places and defers people to call_contact`() {
        val fn = functionOf(callPlaceSchema())
        assertDescriptionContains(
            fn,
            "Use for a place by name or a picked place option",
            "not for a person \u2014 use call_contact",
            "never supply or invent a number",
            "no_phone means no verified dialable phone",
            "expired means ask to repeat",
        )
        val props = properties(fn)
        assertFalse("call_place must never accept a model-supplied phone", props.has("phone"))
        assertFalse("call_place must never accept a model-supplied number", props.has("number"))
    }

    // ── Navigation trio ────────────────────────────────────────────────────────

    @Test fun `get_route_info owns energy speed and SOC not live guidance or identity`() {
        val fn = coreFunction("get_route_info")
        assertDescriptionContains(
            fn,
            "active route's energy estimate, speed limit and SOC",
            "charge-to-route-end",
            "For live guidance/ETA use get_navigation_context",
            "for navigator/route identity use navigation_status",
        )
    }

    @Test fun `navigation context owns live guidance not energy or identity`() {
        val fn = functionOf(navigationContextSchema())
        assertDescriptionContains(
            fn,
            "live route guidance and freshness",
            "route_fresh/route_age_s/route_source",
            "Not for the energy estimate, speed limit or SOC (use get_route_info)",
            "navigator/route identity (use navigation_status)",
        )
    }

    @Test fun `navigation_status owns identity not live guidance or energy`() {
        val fn = functionOf(navigationStatusSchema())
        assertDescriptionContains(
            fn,
            "controlled navigator and app-tracked route identity",
            "Not for live guidance (get_navigation_context) or energy/speed/SOC (get_route_info)",
        )
    }

    // ── Contacts cluster ───────────────────────────────────────────────────────

    @Test fun `contacts tools split search navigate and call ownership`() {
        assertDescriptionContains(
            functionOf(searchContactsSchema()),
            "Use before calling or to resolve a contact; not for navigation (use navigate_to_contact)",
            "One exact match returns one stored number; use call_contact phone_index for another",
            "no match returns not_found",
        )
        assertDescriptionContains(
            functionOf(navigateToContactSchema()),
            "Use only to navigate to a contact; not for calling (use call_contact)",
            "One match returns `destination` (the address)",
            "choice list (up to 4)",
            "Unknown contact returns not_found, known contact without address no_address",
        )
    }

    // ── Place cluster ──────────────────────────────────────────────────────────

    @Test fun `place_details owns one named place with qualified fallbacks`() {
        val fn = functionOf(placeDetailsSchema())
        assertDescriptionContains(
            fn,
            "Use first for one named place",
            "area/near-me (use brave_place_search when offered)",
            "on-route places (use find_on_route) or general web search",
            "Fall back to brave_place_search when offered and this is unavailable/no match " +
                "or a requested call lacks a verified phone",
            "surface=queued means the card is not on screen \u2014 follow the hint",
        )
    }

    @Test fun `brave place search description switches only on place_details availability`() {
        val base = bravePlaceSearchDescription(placeDetailsAvailable = false)
        val preferred = bravePlaceSearchDescription(placeDetailsAvailable = true)
        assertFalse(base.contains("place_details first"))
        assertTrue(preferred.startsWith(base))
        assertTrue(
            preferred.contains("For one specific named place, use place_details first."),
        )
        assertTrue(preferred.contains("pick from its matches before falling back."))
        assertTrue(base.contains("no travel time/route"))
        assertTrue(base.contains("Requires query, location, or latitude+longitude"))
    }

    @Test fun `find_on_route owns on-route places and hands picks to navigation_add_stop`() {
        val fn = functionOf(findOnRouteSchema())
        assertDescriptionContains(
            fn,
            "not for a specific place (place_details when offered)",
            "nearby area search or EV chargers (find_chargers)",
            "Requires a fresh active route",
            "call navigation_add_stop with the returned label/address",
        )
        val kind = properties(fn).getJSONObject("kind")
        assertTrue(
            kind.getString("description").contains("use find_chargers for EV charging"),
        )
    }

    @Test fun `find_chargers flags staleness and unknown status instead of claiming free`() {
        val fn = coreFunction("find_chargers")
        assertDescriptionContains(
            fn,
            "status_stale=true",
            "stale, never 'free now'",
            "connector_known/status_known=false",
            "navigate_to(lat/lon): replaces route and drops stops",
        )
    }

    @Test fun `web_search stays general and defers place clusters to their owners`() {
        assertDescriptionContains(
            coreFunction("web_search", brave = false),
            "General web search for facts, news and explanations; not for place lookups or navigation",
        )
        assertDescriptionContains(
            coreFunction("web_search", brave = true),
            "Not for one named place (place_details when offered)",
            "area/near-me search (brave_place_search), chargers (find_chargers) or on-route places (find_on_route)",
        )
    }

    @Test fun `navigate_to owns destination routing and navigation_start owns ordered stops`() {
        assertDescriptionContains(
            coreFunction("navigate_to"),
            "Start a destination route to a place, Home/Work, saved Place, address/geocode or lat/lon",
            "Replaces the active route, drops stops",
            "Confirm only on ok=true + mode=route; mode=search or error means no route started",
        )
        assertDescriptionContains(
            functionOf(navigationStartSchema()),
            "optionally with up to 5 ordered stops",
            "degraded means search-only/tap-to-start (no route) or dropped/manual stops " +
                "(route launched without every stop)",
            "never claim guidance without a launch",
        )
    }

    // ── present_options.kind enum ──────────────────────────────────────────────

    @Test fun `present_options kind is exactly the finite enum in schema and description`() {
        val fn = functionOf(presentOptionsSchema())
        val kind = properties(fn).getJSONObject("kind")
        assertEquals(
            listOf("contact", "destination", "poi", "charger", "generic"),
            enumValues(kind),
        )
        assertEquals("List kind; blank becomes generic", kind.getString("description"))
        // `options` remains the only required field.
        val required = fn.getJSONObject("parameters").getJSONArray("required")
        assertEquals(listOf("options"), (0 until required.length()).map(required::getString))
    }

    @Test fun `no unsafe enum was added to vehicle control automation actions brave codes or route aliases`() {
        // vehicle_control: device/action/target stay open strings routed by the catalog.
        val vehicle = properties(coreFunction("vehicle_control"))
        assertFalse("vehicle_control action must stay an open catalog string", vehicle.getJSONObject("action").has("enum"))
        assertFalse("vehicle_control target must stay open", vehicle.getJSONObject("target").has("enum"))

        // create_automation: actions[].kind stays an open string validated by the guide/engine.
        val automation = properties(coreFunction("create_automation"))
        val actionKind = automation.getJSONObject("actions")
            .getJSONObject("items").getJSONObject("properties").getJSONObject("kind")
        assertFalse("automation action kind must stay open", actionKind.has("enum"))

        // Brave codes: freshness/safesearch/count stay description ranges, never JSON enums.
        val braveSchemas = BraveToolContributor(
            mockk<BraveSearchClient>(relaxed = true),
            mockk<BravePlacePoiClient>(relaxed = true),
            mockk<SettingsRepository>(relaxed = true),
        ).schemas()
        for (schema in braveSchemas) {
            val props = schema.getJSONObject("function").getJSONObject("parameters").getJSONObject("properties")
            for (i in 0 until props.length()) {
                val prop = props.getJSONObject(props.names().getString(i))
                assertFalse(
                    "brave property must not gain an enum: ${props.names().getString(i)}",
                    prop.has("enum"),
                )
            }
        }

        // Route parser alias: navigate_to.app keeps exactly its pre-existing values.
        val navigate = properties(coreFunction("navigate_to"))
        assertEquals(listOf("navigator", "maps"), enumValues(navigate.getJSONObject("app")))
    }

    // ── Description/result drift guards ────────────────────────────────────────

    @Test fun `present_options description promises only the error-plus-hint validation shape`() {
        val fn = functionOf(presentOptionsSchema())
        assertDescriptionContains(
            fn,
            "Validation failures return only error and hint",
            "awaiting_selection (on screen) or spoken_only with returned option labels",
            "it does not return a text answer",
        )
        // The generic boilerplate A2 removed from descriptions must not creep back.
        assertFalse(fn.getString("description").contains("read the returned labels aloud by number"))
        assertFalse(fn.getString("description").contains("use only the offered tools"))
    }

    @Test fun `call descriptions promise the conditional surfaces the flows emit`() {
        val contact = functionOf(callContactSchema()).getString("description")
        assertTrue(contact.contains("awaiting_selection, or spoken_only with options and surface=unavailable"))
        assertTrue(contact.contains("confirmation_requested with a Contact card (surface shown/queued/failed) or surface=unavailable"))
        val place = functionOf(callPlaceSchema()).getString("description")
        assertTrue(place.contains("confirmation_requested with a Place card (surface shown/queued/failed) or surface=unavailable"))
    }

    @Test fun `create_automation description keeps the guide-first contract`() {
        assertDescriptionContains(
            coreFunction("create_automation"),
            "MUST call get_automation_builder_guide first",
            "Ask ONE clarifying question if trigger/threshold/action is missing or ambiguous",
            "verify list_places first (offer create_place)",
        )
    }
}

// Logic Verified: A2 routing boundaries (call pair + phone_index/number, nav trio, contacts
// cluster, place cluster incl. conditional brave description, web_search, navigate_to vs
// navigation_start), the present_options.kind finite enum and its no-unsafe-enum drift guard,
// and description/result-shape drift promises.
// Bugs Documented: none found while writing these tests.
// Fakes Updated: none (relaxed MockK mocks only for the Brave schema enum walk).
// Review Status: not yet reviewed.
