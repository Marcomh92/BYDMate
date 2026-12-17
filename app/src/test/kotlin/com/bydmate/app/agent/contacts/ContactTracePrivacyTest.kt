package com.bydmate.app.agent.contacts

import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentTrace
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins trace privacy for the contact packs and the navigation/place tools that carry their
 * labels: names, numbers, and addresses never reach the log — on any verdict — while the tool
 * name, verdict, and timing still do. A non-sensitive tool keeps its full text, proving the
 * redaction is a policy, not a blanket.
 */
class ContactTracePrivacyTest {

    private val name = "Маша Иванова"
    private val number = "+79161234567"

    private fun traceLines(
        tool: String,
        verdict: String,
        result: String,
        arguments: String = """{"contact":"$name","query":"$name","number":"$number"}""",
    ): List<String> {
        val lines = mutableListOf<String>()
        val trace = AgentTrace(
            clock = { 0L },
            knownTools = setOf(
                "search_contacts",
                "navigate_to_contact",
                "call_contact",
                "call_place",
                "present_options",
                "find_on_route",
                "navigation_start",
                "navigation_add_stop",
                "navigation_status",
                "get_vehicle_state",
            ),
            sink = lines::add,
        )
        trace.started(cause = null, detached = false)
        val call = AgentToolCall(id = "c1", name = tool, arguments = arguments)
        trace.toolStarted(call)
        trace.tool(call, verdict, 12L, result)
        return lines
    }

    /**
     * Every sink line must be leak-free: a future extra log line must not smuggle contact data
     * sideways, so the check covers all lines, not just the tool line.
     */
    private fun assertNoLeak(lines: List<String>) {
        val toolLines = lines.filter { it.startsWith("tool ") }
        assertTrue("no tool line traced: $lines", toolLines.isNotEmpty())
        for (line in toolLines) {
            assertFalse("contact name leaked in trace: $line", line.contains(name))
            assertFalse("contact number leaked in trace: $line", line.contains("79161234567"))
            assertFalse("contact address leaked in trace: $line", line.contains("Москва"))
            assertTrue("redaction marker missing in trace: $line", line.contains("redacted"))
        }
    }

    @Test fun `call_contact trace line carries no name or number but keeps name verdict and timing`() {
        val args = """{"contact":"$name","query":"$name","number":"$number"}"""
        val result = """{"ok":true,"status":"calling","number":"$number"}"""
        val lines = traceLines("call_contact", "ok", result, args)

        assertNoLeak(lines)
        val line = lines.single { it.startsWith("tool call_contact") }
        assertTrue("tool name missing in trace: $line", line.contains("call_contact"))
        assertTrue("verdict missing in trace: $line", line.contains("-> ok"))
        assertTrue("timing missing in trace: $line", line.contains("12ms"))
        assertTrue("args must be a length only: $line", line.contains("<${args.length} chars, redacted>"))
        assertTrue("result must be a length only: $line", line.contains("<${result.length} chars, redacted>"))
    }

    @Test fun `contact tool error verdict still redacts args and results`() {
        val lines = traceLines("call_contact", "error", """{"error":"некорректные аргументы"}""")

        assertNoLeak(lines)
        assertTrue(lines.single { it.startsWith("tool ") }.contains("-> error"))
    }

    @Test fun `loop-guard verdict still redacts contact tools`() {
        val lines = traceLines("search_contacts", "loop-guard", """{"ok":true,"number":"$number"}""")

        assertNoLeak(lines)
    }

    // call_place carries the place label in its args and the resolved name in its result on
    // every verdict, so both sides are a length only — same policy as call_contact.
    @Test fun `call_place trace line carries no place label or number but keeps name verdict and timing`() {
        val args = """{"query":"$name, Москва","city":"Москва"}"""
        val result = """{"ok":true,"status":"confirmation_requested","name":"$name","number":"$number"}"""
        val lines = traceLines("call_place", "ok", result, args)

        assertNoLeak(lines)
        val line = lines.single { it.startsWith("tool call_place") }
        assertTrue("tool name missing in trace: $line", line.contains("call_place"))
        assertTrue("verdict missing in trace: $line", line.contains("-> ok"))
        assertTrue("timing missing in trace: $line", line.contains("12ms"))
        assertTrue("args must be a length only: $line", line.contains("<${args.length} chars, redacted>"))
        assertTrue("result must be a length only: $line", line.contains("<${result.length} chars, redacted>"))
    }

    @Test fun `every contact tool redacts its args and results in the trace`() {
        for (tool in listOf("search_contacts", "navigate_to_contact", "call_contact", "call_place")) {
            assertNoLeak(
                traceLines(tool, "ok", """{"ok":true,"number":"$number","destination":"Москва"}"""),
            )
        }
    }

    // `present_options` carries the contact pick in its args and echoes the labels in its
    // `spoken_only` result, so both sides are a length only.
    @Test fun `present_options with a contact pick leaks nothing on either side`() {
        val args = """{"kind":"contact","options":["$name, $number","Москва, ул. Ленина, 12"]}"""
        val result = """{"ok":true,"status":"spoken_only","options":["$name, $number"]}"""
        val lines = traceLines("present_options", "ok", result, args)
        val line = lines.single { it.startsWith("tool present_options") }

        assertNoLeak(lines)
        assertTrue(
            "present_options args must be a length only: $line",
            line.contains("<${args.length} chars, redacted>"),
        )
        assertTrue(
            "present_options result must be a length only: $line",
            line.contains("<${result.length} chars, redacted>"),
        )
    }

    // Place results quote settlement and stop names, so they are a length only — on every
    // verdict, since an error result may quote the value it failed on.
    @Test fun `find_on_route results are a length only on ok and error verdicts`() {
        val result = """{"ok":true,"stops":["Москва, ул. Ленина, 12"]}"""

        for (verdict in listOf("ok", "error")) {
            val lines = traceLines("find_on_route", verdict, result, """{"query":"зарядки"}""")
            val line = lines.single { it.startsWith("tool find_on_route") }

            assertNoLeak(lines)
            assertTrue(
                "place result must be a length only: $line",
                line.contains("<${result.length} chars, redacted>"),
            )
        }
    }

    // A picked destination label is "<name>, <address>", so the navigation commands that take
    // it redact their args — while their own result text (a status, not a label) stays visible.
    @Test fun `navigation commands redact destination args but keep their result text`() {
        val args = """{"destination":"$name, Москва, ул. Ленина, 12"}"""
        val result = """{"ok":true,"status":"started"}"""

        for (tool in listOf("navigation_start", "navigation_add_stop")) {
            val lines = traceLines(tool, "ok", result, args)
            val line = lines.single { it.startsWith("tool $tool") }

            assertNoLeak(lines)
            assertTrue(
                "navigation args must be a length only: $line",
                line.contains("<${args.length} chars, redacted>"),
            )
            assertTrue("navigation result must stay visible: $line", line.contains(""""started""""))
        }
    }

    // The status result quotes the destination and stops, so it is a length only too.
    @Test fun `navigation_status results are a length only`() {
        val result = """{"ok":true,"destination":"Москва, ул. Ленина, 12","stops":["Тверь"]}"""
        val lines = traceLines("navigation_status", "ok", result, "{}")
        val line = lines.single { it.startsWith("tool navigation_status") }

        assertNoLeak(lines)
        assertTrue(
            "navigation status must be a length only: $line",
            line.contains("<${result.length} chars, redacted>"),
        )
    }

    // Negative control: a tool with no sensitive payload keeps its full args and result text,
    // proving the redaction above is a per-tool policy, not a blanket.
    @Test fun `a non-sensitive tool still logs its args and result text`() {
        val args = """{"include":"battery"}"""
        val result = """{"ok":true,"battery":72}"""
        val lines = traceLines("get_vehicle_state", "ok", result, args)
        val line = lines.single { it.startsWith("tool get_vehicle_state") }

        assertTrue("vehicle args must stay visible: $line", line.contains(args))
        assertTrue("vehicle result must stay visible: $line", line.contains(result))
        assertFalse("nothing to redact here: $line", line.contains("redacted"))
    }
}
