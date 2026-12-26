package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A card tap on Navigate whose route launch did not finish: the tap turn must get the tool's hint,
 * so the model neither claims a failure it cannot know of nor starts the route a second time.
 */
class CardActionUnfinishedRouteTest {

    private enum class Status { OUTCOME_UNKNOWN, TIMEOUT, NOT_FOUND }

    private fun tapTurnRequest(status: Status): String {
        val navigate = fakeTool("navigate", schema = ToolSchema { string("to") }) {
            handler = { _, _ -> ToolResult.fail(status, hint = HINT) }
        }
        val harness = P2Harness(navigateTool = navigate)
        try {
            harness.bridge.attachSession(harness.port)
            val ref = harness.seedPlace("Albert Heijn Damrak", phone = null)
            val button = EntityCardButton("Navigate", CardAction.Navigate(ref))
            val card = EntityCard(
                id = "k1",
                subject = EntityCardSubject.PLACE,
                ref = ref,
                title = "Albert Heijn Damrak",
                buttons = listOf(button),
            )
            assertTrue(harness.stage.showHeldCard(card))
            harness.llm.enqueueText("Let me check.")

            harness.runner.onEntityButtonTapped(card, button)
            P2Harness.awaitTrue { harness.llm.requestCount == 1 }

            return harness.llm.lastRequest().messages.last().toString()
        } finally {
            harness.close()
        }
    }

    @Test
    fun `an unknown outcome passes the hint on to the model`() {
        val request = tapTurnRequest(Status.OUTCOME_UNKNOWN)

        assertTrue(request, "failed: outcome_unknown" in request)
        assertTrue(request, HINT in request)
    }

    @Test
    fun `a timeout passes the hint on to the model`() {
        val request = tapTurnRequest(Status.TIMEOUT)

        assertTrue(request, "failed: timeout" in request)
        assertTrue(request, HINT in request)
    }

    @Test
    fun `a definite failure carries no hint`() {
        val request = tapTurnRequest(Status.NOT_FOUND)

        assertTrue(request, "failed: not_found" in request)
        assertEquals(request, -1, request.indexOf(HINT))
    }

    private companion object {
        const val HINT = "Check route_status before starting the route again"
    }
}
