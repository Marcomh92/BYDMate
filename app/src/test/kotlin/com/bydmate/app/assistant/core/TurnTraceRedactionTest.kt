package com.bydmate.app.assistant.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * P4-T1 successor of the deleted ContactTracePrivacyTest: the v2 privacy contract lives in
 * [TurnTrace.redactArguments]. Contact/call arguments (names, phone numbers) must never reach
 * a trace; other tools' arguments are kept as clipped, single-line free text.
 */
class TurnTraceRedactionTest {

    @Test fun `contact_details and call arguments are redacted to a length marker`() {
        val args = """{"query":"Anna de Vries"}"""
        assertEquals("<${args.length} chars, redacted>", TurnTrace.redactArguments("contact_details", args))
        assertEquals("<5 chars, redacted>", TurnTrace.redactArguments("call", "\"+31\""))
    }

    @Test fun `other tool arguments are sanitized and clipped, never dropped`() {
        val long = "word ".repeat(100).trim()
        val clipped = TurnTrace.redactArguments("web_search", long)
        assertEquals(TurnTrace.TRACE_TEXT_CHARS, clipped.length)
        assertEquals(true, clipped.endsWith("..."))
        assertEquals("a b", TurnTrace.redactArguments("place_details", "a\n\t b"))
    }

    @Test fun `toolFinished stores only the redacted args for a contact lookup`() {
        val trace = TurnTrace(TurnOrigin.VOICE.toActionOrigin(), 1L) { 0L }
        trace.toolFinished(
            name = "contact_details",
            arguments = """{"query":"+31612345678"}""",
            status = "found",
            ok = true,
            startedAtMs = 0L,
            atMs = 5L,
        )

        val call = trace.toolCalls.single()
        assertEquals("<24 chars, redacted>", call.args)
        assertFalse(call.args.contains("31612345678"))
    }

    @Test fun `round failure renders the redacted http body on the round line`() {
        val trace = TurnTrace(TurnOrigin.VOICE.toActionOrigin(), 1L) { 0L }
        trace.roundStarted(atMs = 0L)
        trace.roundFailed(
            failure = AssistantFailure.BAD_REQUEST,
            atMs = 5L,
            httpBody = "bad request <redacted>",
        )

        assertEquals("bad request <redacted>", trace.rounds.single().httpBody)
        val line = trace.lines().single { it.contains("httpBody=") }
        assertEquals(true, line.contains("httpBody=bad request <redacted>"))
        assertEquals(true, line.contains("failure=${AssistantFailure.BAD_REQUEST.key}"))
    }
}
