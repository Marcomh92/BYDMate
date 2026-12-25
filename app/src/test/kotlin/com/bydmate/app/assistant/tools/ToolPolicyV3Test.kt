package com.bydmate.app.assistant.tools

import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.MemoryWriteDecision
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.testkit.FakeTool
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.testkit.fakeTool
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U5 per-action policy, result-level taint, RequiredWhen, SYSTEM offer and persisted
 * availability (plan Section 4.10 items 1, 7, 11, 14).
 */
class ToolPolicyV3Test {

    private enum class S { DONE }

    private fun mixedTool(): FakeTool = fakeTool(
        "mixed_tool",
        schema = ToolSchema {
            enumString("action", listOf("read", "write"))
            string("text")
            required("action")
            requiredWhen("text", "action", "write")
        },
        policy = ToolPolicy(
            risk = ToolRisk.ACT,
            concurrency = ToolConcurrency.EXCLUSIVE,
            automation = ToolAutomation.ALLOWED,
            untrustedOutput = true,
        ),
    ) {
        policyForOverride = { args ->
            if (args.string("action") == "write") {
                ToolPolicy(
                    risk = ToolRisk.ACT,
                    concurrency = ToolConcurrency.EXCLUSIVE,
                    automation = ToolAutomation.DENIED,
                )
            } else {
                ToolPolicy(
                    risk = ToolRisk.READ,
                    automation = ToolAutomation.ALLOWED,
                )
            }
        }
    }

    private fun ctx(origin: ToolOrigin = ToolOrigin.VOICE) =
        TestToolRegistry.toolContext(origin = origin)

    @Test
    fun `automation turn is denied for the denied action of an offered mixed tool`() = runTest {
        val tool = mixedTool()
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))

        val outcomes = executor.execute(
            listOf(ToolCall("1", "mixed_tool", """{"action":"write","text":"hi"}""")),
            ctx(ToolOrigin.AUTOMATION),
        )

        assertEquals("not_allowed", outcomes.single().result.status)
        assertFalse("handler must not run for a per-action denied call", tool.wasExecuted)
    }

    @Test
    fun `automation turn still runs the allowed action of the same mixed tool`() = runTest {
        val tool = mixedTool()
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))

        val outcomes = executor.execute(
            listOf(ToolCall("1", "mixed_tool", """{"action":"read"}""")),
            ctx(ToolOrigin.AUTOMATION),
        )

        assertTrue(outcomes.single().ok)
        assertTrue(tool.wasExecuted)
    }

    @Test
    fun `voice turn runs the denied-for-automation action`() = runTest {
        val tool = mixedTool()
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))

        val outcomes = executor.execute(
            listOf(ToolCall("1", "mixed_tool", """{"action":"write","text":"hi"}""")),
            ctx(ToolOrigin.VOICE),
        )

        assertTrue(outcomes.single().ok)
        assertTrue(tool.wasExecuted)
    }

    @Test
    fun `cards-off denial uses the per-action UI risk`() = runTest {
        val tool = fakeTool(
            "mixed_ui",
            schema = ToolSchema {
                enumString("action", listOf("info", "card"))
                required("action")
            },
            policy = ToolPolicy(risk = ToolRisk.READ, automation = ToolAutomation.ALLOWED),
        ) {
            policyForOverride = { args ->
                if (args.string("action") == "card") {
                    ToolPolicy(risk = ToolRisk.UI, automation = ToolAutomation.ALLOWED)
                } else {
                    policy
                }
            }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))
        val context = TestToolRegistry.toolContext(cardsEnabled = false)

        val denied = executor.execute(
            listOf(ToolCall("1", "mixed_ui", """{"action":"card"}""")),
            context,
        )
        assertEquals("not_allowed", denied.single().result.status)
        assertFalse(tool.wasExecuted)

        val allowed = executor.execute(
            listOf(ToolCall("2", "mixed_ui", """{"action":"info"}""")),
            context,
        )
        assertTrue(allowed.single().ok)
    }

    @Test
    fun `per-result taint leaves an act call ordered before the mixed read allowed and untainted`() = runTest {
        // CAL-20: the mixed tool's STATIC policy no longer pre-taints the batch, and its
        // per-action read policy carries no untrustedOutput, so the earlier act call runs
        // with an untainted context and the real MemoryWriteGuard (wired through the
        // context's onTainted observer exactly as TurnRunner wires it) allows the write.
        val guard = MemoryWriteGuard().apply { onTurnStart() }
        val seenDecisions = mutableListOf<MemoryWriteDecision>()
        val act = fakeTool(
            "act_write",
            policy = ToolPolicy(ToolRisk.ACT, concurrency = ToolConcurrency.EXCLUSIVE),
        ) {
            handler = { _, context ->
                seenDecisions += guard.check(ActionOrigin.VOICE)
                assertFalse(context.isTainted)
                ToolResult.ok(S.DONE)
            }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(act, mixedTool()))
        val context = ToolContext(
            origin = ToolOrigin.VOICE,
            turnId = "batch",
            onTainted = { guard.markTainted() },
        )

        val outcomes = executor.execute(
            listOf(
                ToolCall("1", "act_write"),
                ToolCall("2", "mixed_tool", """{"action":"read"}"""),
            ),
            context,
        )

        assertEquals(listOf(MemoryWriteDecision.ALLOWED), seenDecisions)
        assertTrue(outcomes.all { it.ok })
        assertFalse("the per-action read return did not taint the turn", context.isTainted)
    }

    @Test
    fun `result-level taint lands only after the untrusted action in batch order`() = runTest {
        // Both actions are EXCLUSIVE so the batch runs in call order: the plain action (and
        // the wild action itself) must observe an untainted context; only a call after the
        // wild action's result is tainted. A static-policy pre-taint bug would fail this.
        val seenAtRun = mutableListOf<Pair<String, Boolean>>()
        val tool = fakeTool(
            "mixed_taint_ordered",
            schema = ToolSchema {
                enumString("action", listOf("plain", "wild"))
                required("action")
            },
            policy = ToolPolicy(risk = ToolRisk.ACT, concurrency = ToolConcurrency.EXCLUSIVE),
        ) {
            policyForOverride = { args ->
                if (args.string("action") == "wild") {
                    ToolPolicy(
                        risk = ToolRisk.ACT,
                        concurrency = ToolConcurrency.EXCLUSIVE,
                        untrustedOutput = true,
                    )
                } else {
                    policy
                }
            }
            handler = { args, context ->
                seenAtRun += args.string("action")!! to context.isTainted
                ToolResult.ok(S.DONE)
            }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))
        val context = ctx()

        executor.execute(
            listOf(
                ToolCall("1", "mixed_taint_ordered", """{"action":"plain"}"""),
                ToolCall("2", "mixed_taint_ordered", """{"action":"wild"}"""),
                ToolCall("3", "mixed_taint_ordered", """{"action":"plain"}"""),
            ),
            context,
        )

        assertEquals(
            listOf("plain" to false, "wild" to false, "plain" to true),
            seenAtRun,
        )
        assertTrue(context.isTainted)
    }

    @Test
    fun `result-level untrusted flag taints the turn and is serialized`() = runTest {
        val tool = fakeTool("result_tainted") {
            handler = { _, _ -> ToolResult.ok(S.DONE, untrusted = true) }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))
        val context = ctx()

        val outcomes = executor.execute(listOf(ToolCall("1", "result_tainted")), context)

        assertTrue(outcomes.single().ok)
        assertTrue(context.isTainted)
        assertTrue(outcomes.single().result.json.contains(""""untrusted":true"""))
        assertTrue(outcomes.single().result.untrusted)
    }

    @Test
    fun `per-action untrusted policy taints only when that action returns`() = runTest {
        val tool = fakeTool(
            "mixed_taint",
            schema = ToolSchema {
                enumString("action", listOf("plain", "wild"))
                required("action")
            },
            policy = ToolPolicy(risk = ToolRisk.READ),
        ) {
            policyForOverride = { args ->
                if (args.string("action") == "wild") {
                    ToolPolicy(risk = ToolRisk.READ, untrustedOutput = true)
                } else {
                    policy
                }
            }
            handler = { _, _ -> ToolResult.ok(S.DONE) }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))

        val plainCtx = ctx()
        executor.execute(listOf(ToolCall("1", "mixed_taint", """{"action":"plain"}""")), plainCtx)
        assertFalse(plainCtx.isTainted)

        val wildCtx = ctx()
        executor.execute(listOf(ToolCall("2", "mixed_taint", """{"action":"wild"}""")), wildCtx)
        assertTrue(wildCtx.isTainted)
    }

    @Test
    fun `requiredWhen rejects a missing field for the triggering value only`() {
        val schema = mixedTool().schema

        val missing = ToolValidator.validate(schema, """{"action":"write"}""")
        assertTrue(missing is ValidationResult.Invalid)
        assertTrue((missing as ValidationResult.Invalid).hint.contains("text"))

        val present = ToolValidator.validate(schema, """{"action":"write","text":"hi"}""")
        assertTrue(present is ValidationResult.Valid)

        val otherValue = ToolValidator.validate(schema, """{"action":"read"}""")
        assertTrue(otherValue is ValidationResult.Valid)
    }

    @Test
    fun `requiredWhen schema rejects unknown enum literals duplicates and wrong-typed trigger fields`() {
        assertThrowsIllegalArgument {
            ToolSchema {
                string("text")
                enumString("mode", listOf("read", "write"))
                requiredWhen("text", "mode", "bogus")
            }
        }
        assertThrowsIllegalArgument {
            ToolSchema {
                string("text")
                string("mode")
                requiredWhen("text", "mode", "a", "a")
            }
        }
        assertThrowsIllegalArgument {
            ToolSchema {
                string("text")
                integer("count")
                requiredWhen("text", "count", "1")
            }
        }
    }

    @Test
    fun `system turns are offered no tools`() = runTest {
        val registry = TestToolRegistry.build(mixedTool(), TestToolRegistry.readTool("plain_read"))

        val offer = registry.offer(ToolSelection(ToolOrigin.SYSTEM, cardsEnabled = true))

        assertTrue(offer.tools.isEmpty())
        assertFalse(offer.offers("mixed_tool"))
    }

    @Test
    fun `system origin is denied memory writes`() {
        val guard = MemoryWriteGuard()
        guard.onTurnStart()

        assertEquals(MemoryWriteDecision.DENIED_AUTOMATION, guard.check(ActionOrigin.SYSTEM))
        assertEquals(MemoryWriteDecision.DENIED_AUTOMATION, guard.check(ActionOrigin.AUTOMATION))
        assertEquals(MemoryWriteDecision.ALLOWED, guard.check(ActionOrigin.VOICE))
    }

    @Test
    fun `persisted capability snapshot gates offers without a live link`() = runTest {
        val gated = fakeTool("needs_calendar") {
            availabilityOverride = { it.capabilities.calendarAvailable }
        }
        val registry = TestToolRegistry.build(gated)
        val selection = ToolSelection(ToolOrigin.VOICE, cardsEnabled = true)

        assertTrue(registry.offer(selection).tools.isEmpty())

        registry.updateAvailability(CapabilityAvailability(calendar = true))
        assertTrue(registry.offer(selection).offers("needs_calendar"))

        registry.updateAvailability(CapabilityAvailability(calendar = false))
        assertTrue(registry.offer(selection).tools.isEmpty())
    }

    @Test
    fun `capability defaults keep only car-local reminders`() {
        val caps = CapabilityAvailability()

        assertFalse(caps.calendar)
        assertFalse(caps.messages)
        assertFalse(caps.callHistoryAvailable)
        assertTrue(caps.reminders)
        assertTrue(caps.confirmAvailable)
        assertTrue(CapabilityAvailability(pbapCalls = true).callHistoryAvailable)
        assertTrue(CapabilityAvailability(linkCalls = true).callHistoryAvailable)
        assertFalse(
            CapabilityAvailability(reminders = false).confirmAvailable,
        )
    }

    @Test
    fun `executor timeout uses the per-action policy budget`() = runTest {
        val tool = fakeTool(
            "mixed_timeout",
            schema = ToolSchema {
                enumString("action", listOf("fast", "slow"))
                required("action")
            },
            policy = ToolPolicy(risk = ToolRisk.READ, timeoutMs = 10_000L),
        ) {
            policyForOverride = { args ->
                if (args.string("action") == "slow") {
                    ToolPolicy(risk = ToolRisk.READ, timeoutMs = 1_000L, retryOnTimeout = false)
                } else {
                    policy
                }
            }
            handler = { _, _ ->
                kotlinx.coroutines.delay(5_000L)
                ToolResult.ok(S.DONE)
            }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))

        val outcome = executor.execute(
            listOf(ToolCall("1", "mixed_timeout", """{"action":"slow"}""")),
            ctx(),
        ).single()

        assertEquals("timeout", outcome.result.status)
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
        } catch (expected: IllegalArgumentException) {
            return
        }
        throw AssertionError("expected IllegalArgumentException")
    }
}
