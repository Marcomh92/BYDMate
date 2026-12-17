package com.bydmate.app.agent.context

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
            "The route launched by the app and the current navigator guidance " +
                "(next manoeuvre, remaining distance, ETA).",
            function.getString("description"),
        )
        assertFalse(
            "schema instructions stay English-only",
            Regex("[\\u0400-\\u04FF]").containsMatchIn(function.getString("description")),
        )
    }
}
