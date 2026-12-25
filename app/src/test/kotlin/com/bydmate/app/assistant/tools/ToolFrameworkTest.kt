package com.bydmate.app.assistant.tools

import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.testkit.fakeTool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tool DSL, validator, registry and executor behavior (Section 4.6, P1-U2). */
class ToolFrameworkTest {

    private enum class SampleStatus { FOUND_IT, NOT_THERE }

    private fun sampleSchema() = ToolSchema {
        string("title", maxLength = 8, truncate = true)
        string("code", maxLength = 3)
        integer("count", minimum = 1, maximum = 10)
        number("ratio", minimum = 0.5)
        boolean("flag")
        enumString("tone", listOf("good", "bad"))
        array("tags", stringItem(maxLength = 4), minItems = 1, maxItems = 2)
        required("code")
        atMostOneOf("title", "code")
    }

    // --- DSL and provider safety -------------------------------------------------

    @Test
    fun `schema json is deterministic and provider safe`() {
        val schema = sampleSchema()
        assertEquals(schema.json, schema.json)
        for (forbidden in listOf("oneOf", "anyOf", "allOf", "additionalProperties", "\"type\":\"null\"")) {
            assertFalse("schema must not contain $forbidden: ${schema.json}", schema.json.contains(forbidden))
        }
        assertTrue(schema.json.startsWith("{\"type\":\"object\""))
    }

    @Test
    fun `parameterless schema is the empty object form`() {
        assertEquals("{\"type\":\"object\",\"properties\":{}}", ToolSchema {}.json)
    }

    @Test
    fun `duplicate and malformed parameter names are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            ToolSchema {
                string("code")
                string("code")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToolSchema { string("BadName") }
        }
    }

    @Test
    fun `rules referencing unknown fields are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            ToolSchema {
                string("code")
                required("missing")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToolSchema {
                string("code")
                exactlyOneOf("code", "other")
            }
        }
    }

    // --- Validator ---------------------------------------------------------------

    private fun validate(argsJson: String): ValidationResult = ToolValidator.validate(sampleSchema(), argsJson)

    @Test
    fun `validator accepts a fully valid call`() {
        val valid = validate("""{"code":"ab","count":3,"flag":true,"tone":"good","tags":["x1"]}""")
        assertTrue(valid is ValidationResult.Valid)
        val args = (valid as ValidationResult.Valid).args
        assertEquals("ab", args.string("code"))
        assertEquals(3, args.int("count"))
        assertEquals(true, args.boolean("flag"))
        assertEquals("good", args.enumValue("tone"))
        assertEquals(listOf("x1"), args.strings("tags"))
        assertFalse(args.wasTruncated("title"))
    }

    @Test
    fun `validator rejects missing required and wrong types`() {
        val missing = validate("""{"count":3}""") as ValidationResult.Invalid
        assertTrue(missing.hint.contains("code"))

        val wrongType = validate("""{"code":"ab","count":"three"}""") as ValidationResult.Invalid
        assertTrue(wrongType.hint.contains("count"))

        val notObject = validate("""[1,2]""") as ValidationResult.Invalid
        assertTrue(notObject.hint.isNotEmpty())
    }

    @Test
    fun `validator rejects blank malformed and trailing garbage arguments as not valid JSON`() {
        // A1 strict parse: blank is no longer an empty object, and anything after the
        // closing brace (or a truncated object) is rejected, never silently accepted.
        val rejected = listOf(
            "",
            "   ",
            """{"code":"ab"} xyz""",
            """{"code":"ab"}{}""",
            """{"code":"ab"""",
            "\"text\"",
        )
        for (args in rejected) {
            val result = validate(args) as? ValidationResult.Invalid
            assertTrue("expected Invalid for arguments: $args", result != null)
            assertEquals(
                "Tool call arguments were not valid JSON; arguments must be a JSON object.",
                result!!.hint,
            )
        }
        // Surrounding whitespace alone stays valid: the object itself parses strictly.
        assertTrue(validate("""  {"code":"ab"}  """) is ValidationResult.Valid)
        // org.json 20231013 is lenient: a trailing comma before '}' is accepted and
        // re-serialized canonically, so rejection is not asserted for that shape.
        val lenient = validate("""{"code":"ab",}""") as ValidationResult.Valid
        assertEquals("ab", lenient.args.string("code"))
    }

    @Test
    fun `validator accepts blank arguments when the schema has no required parameters`() {
        // Round-3: some upstreams send an empty string for a no-argument call. Blank
        // (empty or whitespace-only) counts as {} only when nothing is required.
        val parameterless = ToolSchema {}
        for (blank in listOf("", "   ", "\n\t ")) {
            val result = ToolValidator.validate(parameterless, blank)
            assertTrue("blank <$blank> on a parameterless schema must be Valid", result is ValidationResult.Valid)
        }
        // Optional-only schema: blank is valid and every field stays absent.
        val optional = ToolSchema {
            string("query")
            integer("count")
        }
        val valid = ToolValidator.validate(optional, "  ") as ValidationResult.Valid
        assertEquals(null, valid.args.string("query"))
        assertEquals(null, valid.args.int("count"))
    }

    @Test
    fun `validator rejects blank arguments when a parameter is required`() {
        // Contrast pin for the sampleSchema above (required "code"): the blank-allowed
        // branch must not swallow a call that is missing its required parameter.
        for (blank in listOf("", "   ")) {
            val result = validate(blank)
            assertTrue("blank <$blank> with a required parameter must be Invalid", result is ValidationResult.Invalid)
        }
    }

    @Test
    fun `executor runs a blank-argument call on a tool without required parameters`() = runTest {
        // End-to-end angle of the validator rule: blank arguments reach the handler
        // (normalized to no arguments) instead of surfacing as invalid_args.
        val tool = TestToolRegistry.readTool("echo_read")
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))
        val outcomes = executor.execute(listOf(ToolCall("1", "echo_read", "")), ctx())
        assertTrue("blank arguments execute on a no-required tool", outcomes.single().ok)
        assertEquals(1, tool.executionCount)
    }

    @Test
    fun `executor rejects blank arguments on a tool with required parameters without executing`() = runTest {
        val tool = fakeTool("needs_query", schema = ToolSchema {
            string("query")
            required("query")
        }) { handler = { _, _ -> ToolResult.ok(SampleStatus.FOUND_IT) } }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))
        val outcomes = executor.execute(listOf(ToolCall("1", "needs_query", "   ")), ctx())
        assertEquals("invalid_args", outcomes.single().result.status)
        assertEquals(0, tool.executionCount)
    }

    @Test
    fun `validator rejects enum and range violations`() {
        assertTrue(validate("""{"code":"ab","tone":"meh"}""") is ValidationResult.Invalid)
        assertTrue(validate("""{"code":"ab","count":0}""") is ValidationResult.Invalid)
        assertTrue(validate("""{"code":"ab","count":11}""") is ValidationResult.Invalid)
        assertTrue(validate("""{"code":"ab","count":2.5}""") is ValidationResult.Invalid)
        assertTrue(validate("""{"code":"ab","ratio":0.25}""") is ValidationResult.Invalid)
    }

    @Test
    fun `validator truncates only opted in fields and rejects the rest`() {
        val schema = ToolSchema {
            string("title", maxLength = 8, truncate = true)
            string("code", maxLength = 3)
            required("code")
        }
        val truncated = ToolValidator.validate(schema, """{"code":"ab","title":"123456789012"}""")
            as ValidationResult.Valid
        assertEquals("12345678", truncated.args.string("title"))
        assertTrue(truncated.args.wasTruncated("title"))

        val rejected = ToolValidator.validate(schema, """{"code":"abcd"}""") as ValidationResult.Invalid
        assertTrue(rejected.hint.contains("code"))
    }

    @Test
    fun `truncation never splits a surrogate pair`() {
        // Five emoji = 10 UTF-16 units; maxLength 7 would land inside the fourth pair, so the
        // cut must back off to 3 whole emoji (never a half pair).
        val schema = ToolSchema {
            string("emoji", maxLength = 7, truncate = true)
        }
        val valid = ToolValidator.validate(schema, """{"emoji":"\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00"}""")
            as ValidationResult.Valid
        val cut = valid.args.string("emoji")!!
        assertEquals(6, cut.length)
        assertTrue(cut.all { it.code in 0xD800..0xDFFF })
        assertEquals(3, cut.codePointCount(0, cut.length))
    }

    @Test
    fun `validator enforces array bounds and item types`() {
        assertTrue(validate("""{"code":"ab","tags":[]}""") is ValidationResult.Invalid)
        assertTrue(validate("""{"code":"ab","tags":["a","b","c"]}""") is ValidationResult.Invalid)
        assertTrue(validate("""{"code":"ab","tags":[7]}""") is ValidationResult.Invalid)
        assertTrue(validate("""{"code":"ab","tags":["toolong"]}""") is ValidationResult.Invalid)
    }

    @Test
    fun `atMostOneOf rejects two of the pair`() {
        val invalid = validate("""{"code":"ab","title":"x"}""") as ValidationResult.Invalid
        assertTrue(invalid.hint.contains("title"))
    }

    @Test
    fun `exactlyOneOf with a true flag requires the flag itself when selected`() {
        val schema = ToolSchema {
            string("id")
            boolean("all")
            exactlyOneOf("id", "all:true")
        }
        assertTrue(ToolValidator.validate(schema, """{"id":"m1"}""") is ValidationResult.Valid)
        assertTrue(ToolValidator.validate(schema, """{"all":true}""") is ValidationResult.Valid)
        assertTrue(ToolValidator.validate(schema, """{}""") is ValidationResult.Invalid)
        assertTrue(
            "all:false must not satisfy the one-of",
            ToolValidator.validate(schema, """{"all":false}""") is ValidationResult.Invalid,
        )
        assertTrue(
            "id plus all:true must not satisfy the one-of",
            ToolValidator.validate(schema, """{"id":"m1","all":true}""") is ValidationResult.Invalid,
        )
    }

    @Test
    fun `onlyWith requires the partner field`() {
        val schema = ToolSchema {
            string("name")
            enumString("kind", listOf("contact", "place"))
            onlyWith("kind", "name")
        }
        assertTrue(ToolValidator.validate(schema, """{"kind":"place"}""") is ValidationResult.Invalid)
        assertTrue(ToolValidator.validate(schema, """{"name":"Anna","kind":"place"}""") is ValidationResult.Valid)
    }

    @Test
    fun `unknown properties are rejected by the validator`() {
        // Strict validation (BUG-021 i2): a property the schema does not define is
        // Invalid with a hint naming the unknown parameter (first, sorted).
        val rejected = validate("""{"code":"ab","surprise":42,"other":{"deep":true}}""") as ValidationResult.Invalid
        assertTrue(
            "hint names the unknown parameter: ${rejected.hint}",
            rejected.hint.contains("Unknown parameter"),
        )
    }

    // --- Envelope ------------------------------------------------------------------

    @Test
    fun `result envelope always carries ok and snake case status without an error key`() {
        val ok = ToolResult.ok(SampleStatus.FOUND_IT, "ref" to "p1", "count" to 2)
        assertTrue(ok.ok)
        assertEquals("found_it", ok.status)
        assertFalse(ok.json.contains("\"error\""))
        assertFalse(ok.json.contains("\"hint\""))

        val failed = ToolResult.fail(SampleStatus.NOT_THERE, hint = "Nope.")
        assertFalse(failed.ok)
        assertEquals("not_there", failed.status)
        assertFalse(failed.json.contains("\"error\""))
        assertTrue(failed.json.contains("\"hint\":\"Nope.\""))
    }

    @Test
    fun `null payload values are omitted from the envelope`() {
        val result = ToolResult.ok(SampleStatus.FOUND_IT, "present" to "x", "absent" to null)
        assertFalse(result.json.contains("absent"))
        assertTrue(result.json.contains("\"present\":\"x\""))
    }

    @Test
    fun `reserved payload keys are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            ToolResult.ok(SampleStatus.FOUND_IT, "status" to "x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToolResult.ok(SampleStatus.FOUND_IT, "error" to "x")
        }
    }

    // --- Registry ------------------------------------------------------------------

    @Test
    fun `registry sorts tools and rejects duplicates`() {
        val registry = TestToolRegistry.build(
            TestToolRegistry.readTool("zeta_tool"),
            TestToolRegistry.readTool("alpha_tool"),
            TestToolRegistry.readTool("mid_tool"),
        )
        assertEquals(listOf("alpha_tool", "mid_tool", "zeta_tool"), registry.tools.map { it.name })

        assertThrows(IllegalArgumentException::class.java) {
            TestToolRegistry.build(TestToolRegistry.readTool("dup_tool"), TestToolRegistry.readTool("dup_tool"))
        }
    }

    @Test
    fun `registry rejects descriptions over 600 chars`() {
        assertThrows(IllegalArgumentException::class.java) {
            TestToolRegistry.build(
                fakeTool("wordy_tool", description = "x".repeat(601)) {
                    handler = { _, _ -> ToolResult.ok(SampleStatus.FOUND_IT) }
                },
            )
        }
    }

    @Test
    fun `registry filters automation denied and card tools when cards off`() = runTest {
        val registry = TestToolRegistry.build(
            TestToolRegistry.readTool("open_tool"),
            fakeTool(
                "auto_tool",
                policy = ToolPolicy(ToolRisk.READ, automation = ToolAutomation.ALLOWED),
            ) { handler = { _, _ -> ToolResult.ok(SampleStatus.FOUND_IT) } },
            TestToolRegistry.cardTool("show_card"),
        )
        val automation = registry.offer(ToolSelection(ToolOrigin.AUTOMATION, cardsEnabled = true))
        assertTrue(automation.offers("auto_tool"))
        assertFalse(automation.offers("open_tool"))
        assertFalse(automation.offers("show_card"))

        val voiceNoCards = registry.offer(ToolSelection(ToolOrigin.VOICE, cardsEnabled = false))
        assertTrue(voiceNoCards.offers("open_tool"))
        assertFalse(voiceNoCards.offers("show_card"))
    }

    // --- Executor ------------------------------------------------------------------

    private fun ctx(origin: ToolOrigin = ToolOrigin.VOICE) = TestToolRegistry.toolContext(origin = origin)

    @Test
    fun `executor returns unknown tool and skips the rest without executing`() = runTest {
        val tool = fakeTool("known_tool", schema = ToolSchema { integer("count") }) {
            handler = { _, _ -> ToolResult.ok(SampleStatus.FOUND_IT) }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))
        val outcomes = executor.execute(
            listOf(
                ToolCall("1", "ghost_tool", """{}"""),
                ToolCall("2", "known_tool", """{"count":"x"}"""),
            ),
            ctx(),
        )
        assertEquals("unknown_tool", outcomes[0].result.status)
        assertEquals("skipped", outcomes[1].result.status)
        assertEquals(0, tool.executionCount)

        val invalidOnly = executor.execute(listOf(ToolCall("3", "known_tool", """{"count":"x"}""")), ctx())
        assertEquals("invalid_args", invalidOnly.single().result.status)
        assertEquals(0, tool.executionCount)
    }

    @Test
    fun `ordered batch stops at first failure and skips the rest`() = runTest {
        val failing = TestToolRegistry.actTool("first_act")
            .returns(ToolResult.fail(SampleStatus.NOT_THERE, hint = "no"))
        val second = TestToolRegistry.actTool("second_act")
        val third = TestToolRegistry.actTool("third_act")
        val executor = TestToolRegistry.executor(TestToolRegistry.build(failing, second, third))

        val outcomes = executor.execute(
            listOf(ToolCall("1", "first_act"), ToolCall("2", "second_act"), ToolCall("3", "third_act")),
            ctx(),
        )
        assertEquals(listOf("not_there", "skipped", "skipped"), outcomes.map { it.result.status })
        assertEquals(0, second.executionCount)
        assertEquals(0, third.executionCount)
    }

    @Test
    fun `endsTurn success stops the ordered batch`() = runTest {
        val ending = TestToolRegistry.actTool("ending_act")
            .returns(ToolResult.ok(SampleStatus.FOUND_IT, endsTurn = true))
        val second = TestToolRegistry.actTool("second_act")
        val executor = TestToolRegistry.executor(TestToolRegistry.build(ending, second))

        val outcomes = executor.execute(
            listOf(ToolCall("1", "ending_act"), ToolCall("2", "second_act")),
            ctx(),
        )
        assertEquals(listOf("found_it", "skipped"), outcomes.map { it.result.status })
        assertEquals(0, second.executionCount)
    }

    @Test
    fun `read only batch runs all calls and reports in input order`() = runTest {
        val slow = fakeTool("slow_read") {
            handler = { _, _ ->
                kotlinx.coroutines.delay(5_000L)
                ToolResult.ok(SampleStatus.FOUND_IT, "which" to "slow")
            }
        }
        val fast = fakeTool("fast_read") {
            handler = { _, _ -> ToolResult.ok(SampleStatus.FOUND_IT, "which" to "fast") }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(slow, fast))
        val reported = mutableListOf<String>()

        val outcomes = executor.execute(
            listOf(ToolCall("1", "slow_read"), ToolCall("2", "fast_read")),
            ctx(),
        ) { outcome -> reported += outcome.call.id }

        assertEquals(listOf("1", "2"), outcomes.map { it.call.id })
        assertEquals(listOf("1", "2"), reported)
        assertEquals(1, slow.executionCount)
        assertEquals(1, fast.executionCount)
    }

    @Test
    fun `parallel batch cancellation reports finished outcomes in input order`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val first = fakeTool("first_read") {
            handler = { _, _ -> ToolResult.ok(SampleStatus.FOUND_IT, "which" to "first") }
        }
        val hanging = fakeTool("hanging_read") {
            handler = { _, _ ->
                gate.await()
                ToolResult.ok(SampleStatus.FOUND_IT)
            }
        }
        val third = fakeTool("third_read") {
            handler = { _, _ -> ToolResult.ok(SampleStatus.FOUND_IT, "which" to "third") }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(first, hanging, third))
        val reported = mutableListOf<String>()

        val job = async {
            executor.execute(
                listOf(
                    ToolCall("1", "first_read"),
                    ToolCall("2", "hanging_read"),
                    ToolCall("3", "third_read"),
                ),
                ctx(),
            ) { outcome -> reported += outcome.call.id }
        }
        testScheduler.runCurrent()
        job.cancel()

        var caught: kotlinx.coroutines.CancellationException? = null
        try {
            job.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            caught = e
        }
        assertTrue("executor must rethrow cancellation", caught != null)
        assertEquals(
            "finished outcomes reported in input order, unfinished omitted by the executor",
            listOf("1", "3"),
            reported,
        )
    }

    @Test
    fun `read tool retries once after a transient failure`() = runTest {
        var attempts = 0
        val flaky = fakeTool("flaky_read") {
            handler = { _, _ ->
                attempts++
                if (attempts == 1) error("boom")
                ToolResult.ok(SampleStatus.FOUND_IT)
            }
        }
        val executor = TestToolRegistry.executor(
            TestToolRegistry.build(flaky),
            clock = FakeClock(),
        )
        val outcomes = executor.execute(listOf(ToolCall("1", "flaky_read")), ctx())
        assertTrue(outcomes.single().ok)
        assertEquals(2, flaky.executionCount)
    }

    @Test
    fun `read tool returning timeout status retries once while budget remains`() = runTest {
        // The tool burns 7 s of the 10 s budget on the executor clock and returns a transient
        // timeout status: exactly 3 s remain, which still earns the single retry (Section 4.6).
        val clock = FakeClock()
        val tool = fakeTool("timeout_read") {
            handler = { _, _ ->
                clock.advance(7_000L)
                ToolResult.timeout()
            }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool), clock = clock)
        val outcomes = executor.execute(listOf(ToolCall("1", "timeout_read")), ctx())
        assertEquals("timeout", outcomes.single().result.status)
        assertEquals("one retry while at least 3s of budget remain", 2, tool.executionCount)
    }

    @Test
    fun `full-budget framework timeout is not retried`() = runTest {
        // The tool burns the whole 10 s budget on the executor clock, so the framework timeout
        // leaves 0 s remaining (< 3 s) and the retry rule must not fire.
        val clock = FakeClock()
        val slow = fakeTool("slow_read") {
            handler = { _, _ ->
                clock.advance(10_000L)
                kotlinx.coroutines.delay(60_000L)
                ToolResult.ok(SampleStatus.FOUND_IT)
            }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(slow), clock = clock)
        val outcomes = executor.execute(listOf(ToolCall("1", "slow_read")), ctx())
        assertEquals("timeout", outcomes.single().result.status)
        assertEquals(1, slow.executionCount)
    }

    @Test
    fun `no retry when less than three seconds of budget remain`() = runTest {
        val clock = FakeClock()
        val burning = fakeTool("burning_read") {
            handler = { _, _ ->
                clock.advance(8_000L)
                error("late boom")
            }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(burning), clock = clock)
        val outcomes = executor.execute(listOf(ToolCall("1", "burning_read")), ctx())
        assertEquals("internal_error", outcomes.single().result.status)
        assertEquals(1, burning.executionCount)
    }

    @Test
    fun `executor marks the context tainted after untrusted output`() = runTest {
        val webby = fakeTool(
            "webby_read",
            policy = ToolPolicy(ToolRisk.READ, untrustedOutput = true),
        ) { handler = { _, _ -> ToolResult.ok(SampleStatus.FOUND_IT, "untrusted" to true) } }
        val clean = TestToolRegistry.readTool("clean_read")
        val executor = TestToolRegistry.executor(TestToolRegistry.build(webby, clean))
        val context = ctx()
        assertFalse(context.isTainted)
        executor.execute(listOf(ToolCall("1", "clean_read")), context)
        assertFalse(context.isTainted)
        executor.execute(listOf(ToolCall("1", "webby_read")), context)
        assertTrue(context.isTainted)
    }

    @Test
    fun `third identical call returns repeated call`() = runTest {
        val tool = TestToolRegistry.readTool("echo_read")
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))
        val context = ctx()
        val call = ToolCall("x", "echo_read", """{"q":1}""")

        val first = executor.execute(listOf(call), context)
        val second = executor.execute(listOf(ToolCall("y", "echo_read", """{"q":1}""")), context)
        val third = executor.execute(listOf(ToolCall("z", "echo_read", """{"q":1}""")), context)

        assertTrue(first.single().ok)
        assertTrue(second.single().ok)
        assertEquals("repeated_call", third.single().result.status)
        assertEquals(2, tool.executionCount)
    }

    @Test
    fun `tool exceptions become internal error and cancellation propagates`() = runTest {
        val exploding = fakeTool(
            "exploding_act",
            policy = ToolPolicy(ToolRisk.ACT),
        ) { handler = { _, _ -> throw IllegalStateException("kaput") } }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(exploding))

        val outcomes = executor.execute(listOf(ToolCall("1", "exploding_act")), ctx())
        assertEquals("internal_error", outcomes.single().result.status)

        val cancelling = fakeTool(
            "cancelling_act",
            policy = ToolPolicy(ToolRisk.ACT),
        ) { handler = { _, _ -> throw kotlinx.coroutines.CancellationException("stop") } }
        val cancellingExecutor = TestToolRegistry.executor(TestToolRegistry.build(cancelling))
        var caughtCancelling: kotlinx.coroutines.CancellationException? = null
        try {
            cancellingExecutor.execute(listOf(ToolCall("1", "cancelling_act")), ctx())
        } catch (e: kotlinx.coroutines.CancellationException) {
            caughtCancelling = e
        }
        assertTrue("cancellation must propagate out of the executor", caughtCancelling != null)
    }

    @Test
    fun `checks short circuit execution in order`() = runTest {
        val tool = TestToolRegistry.readTool("guarded_read")
        val deny: ToolCallCheck = ToolCallCheck { _, _, _ ->
            ToolResult.fail(SampleStatus.NOT_THERE, hint = "denied by check")
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool), checks = listOf(deny))
        val outcomes = executor.execute(listOf(ToolCall("1", "guarded_read")), ctx())
        assertEquals("not_there", outcomes.single().result.status)
        assertEquals(0, tool.executionCount)
    }
}
