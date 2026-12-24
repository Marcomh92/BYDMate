package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.safety.ActionOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U5 trace redaction and v3 trace events (plan Section 4.10 item 17): `send_message.text`
 * and `calendar_change` title/location never reach a trace in clear text, for any JSON value
 * shape; `reminders`/`confirm` arguments are fully redacted.
 */
class TurnTraceV3RedactionTest {

    private val secret = "SENTINEL-SECRET-TEXT-42"

    @Test
    fun `redacted tool set covers every v3 write tool`() {
        val tools = TurnTrace.REDACTED_ARG_TOOLS

        assertTrue("send_message" in tools)
        assertTrue("calendar_change" in tools)
        assertTrue("reminders" in tools)
        assertTrue("confirm" in tools)
        assertTrue("contact_details" in tools)
        assertTrue("call" in tools)
    }

    @Test
    fun `send_message text is replaced by its length and other fields stay readable`() {
        val redacted = TurnTrace.redactArguments(
            "send_message",
            """{"thread":"t1","text":"$secret","dry":true}""",
        )

        assertFalse(redacted.contains(secret))
        assertTrue(redacted.contains("<${secret.length} chars>"))
        assertTrue(redacted.contains("t1"))
    }

    @Test
    fun `calendar_change title and location are both replaced`() {
        val redacted = TurnTrace.redactArguments(
            "calendar_change",
            """{"action":"create","title":"$secret","location":"$secret place","calendar_id":"cal-1"}""",
        )

        assertFalse(redacted.contains(secret))
        assertTrue(redacted.contains("cal-1"))
        assertTrue(redacted.contains("create"))
    }

    @Test
    fun `non-string and nested redacted fields cannot hide the secret`() {
        val nested = TurnTrace.redactArguments(
            "send_message",
            """{"text":{"inner":"$secret"}}""",
        )
        assertFalse(nested.contains(secret))

        val numeric = TurnTrace.redactArguments(
            "calendar_change",
            """{"title":123456789,"location":true}""",
        )
        assertFalse(numeric.contains("123456789"))
        assertTrue(numeric.contains("<9 chars>"))
    }

    @Test
    fun `unparseable redacted arguments fall back to the whole-argument marker`() {
        val broken = """{"text":"$secret","""
        val redacted = TurnTrace.redactArguments("send_message", broken)

        assertEquals("<${broken.length} chars, redacted>", redacted)
        assertFalse(redacted.contains(secret))
    }

    @Test
    fun `reminders and confirm arguments never reach the trace`() {
        for (tool in listOf("reminders", "confirm")) {
            val args = """{"text":"$secret","proposal":"x1"}"""
            val redacted = TurnTrace.redactArguments(tool, args)
            assertEquals("<${args.length} chars, redacted>", redacted)
            assertFalse(redacted.contains(secret))
        }
    }

    @Test
    fun `toolFinished lines and dump carry no secret for field-redacted tools`() {
        val trace = TurnTrace(ActionOrigin.VOICE, 7L) { 0L }
        trace.toolFinished(
            name = "send_message",
            arguments = """{"thread":"t9","text":"$secret"}""",
            status = "sent",
            ok = true,
            startedAtMs = 0L,
            atMs = 5L,
        )
        trace.toolFinished(
            name = "calendar_change",
            arguments = """{"action":"create","title":"$secret","location":"$secret"}""",
            status = "created",
            ok = true,
            startedAtMs = 0L,
            atMs = 6L,
        )

        val rendered = trace.dump()
        assertFalse(rendered.contains(secret))
        assertTrue(rendered.contains("<${secret.length} chars>"))
        for (call in trace.toolCalls) {
            assertFalse(call.args.contains(secret))
        }
    }

    @Test
    fun `v3 trace events render initiative proposal strip and link lines`() {
        val trace = TurnTrace(ActionOrigin.SYSTEM, 3L) { 0L }
        trace.initiative("i-1", InitiativeTraceKind.HELD, reason = "call", heldMs = 3_000L)
        trace.initiative("i-1", InitiativeTraceKind.DELIVERED_LATE)
        trace.proposal("x1", ProposalTraceKind.CONFIRMED_BY_TAP, action = "message_write")
        trace.strip("message", StripTraceKind.SHOWN, ref = "t2", reason = "new")
        trace.linkRpc("calendar.events", latencyMs = 42L, requestBytes = 10, responseBytes = 20)

        val lines = trace.lines().joinToString("\n")
        assertTrue(lines.contains("i-1"))
        assertTrue(lines.contains("held"))
        assertTrue(lines.contains("delivered late"))
        assertTrue(lines.contains("x1"))
        assertTrue(lines.contains("confirmed by tap"))
        assertTrue(lines.contains("message_write"))
        assertTrue(lines.contains("t2"))
        assertTrue(lines.contains("calendar.events"))
        assertTrue(lines.contains("42"))
    }
}
