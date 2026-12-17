package com.bydmate.app.agent.context

import com.bydmate.app.agent.ToolResultContract
import com.bydmate.app.navdata.NavGuidanceHub
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * U5 schema pins for the context pack: `get_navigation_context` must promise the route plus
 * next manoeuvre, remaining distance and ETA (mirroring [ContextSnapshotFormatter]), distinct
 * from the status-only `navigation_status`.
 */
class ContextToolSchemasTest {

    @Test fun `navigation context schema describes route plus live guidance`() {
        val function = navigationContextSchema().getJSONObject("function")

        assertEquals("get_navigation_context", function.getString("name"))
        assertEquals(
            "Use for live route guidance and freshness (next manoeuvre, remaining distance, ETA, " +
                "route_fresh/route_age_s/route_source). Not for the energy estimate, speed limit " +
                "or SOC (use get_route_info) or navigator/route identity (use navigation_status).",
            function.getString("description"),
        )
        assertFalse(
            "schema instructions stay English-only",
            Regex("[\\u0400-\\u04FF]").containsMatchIn(function.getString("description")),
        )
    }

    // U1 §5: the snapshot formatter's empty-state messages are English, status keys unchanged.
    @Test fun `adas without vehicle data reports english message with unchanged status`() {
        val out = JSONObject(ContextSnapshotFormatter.adas(data = null, ageMs = null))

        assertEquals(false, out.getBoolean("ok"))
        assertEquals("no_vehicle_data", out.getString("status"))
        assertEquals("no vehicle data", out.getString("message"))
        assertEquals(
            ToolResultContract.hintForStatus("no_vehicle_data"),
            out.getString("hint"),
        )
    }

    @Test fun `navigation without route or guidance reports english message with unchanged status`() {
        val out = JSONObject(
            ContextSnapshotFormatter.navigation(
                route = null,
                snapshot = NavGuidanceHub.Snapshot(active = false),
                nowMs = 0L,
            ),
        )

        assertEquals(false, out.getBoolean("ok"))
        assertEquals("no_active_route", out.getString("status"))
        assertEquals("no active route or navigation", out.getString("message"))
        assertEquals(
            ToolResultContract.hintForStatus("no_active_route"),
            out.getString("hint"),
        )
    }
}
