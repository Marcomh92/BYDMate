package com.bydmate.app.assistant.tools

import com.bydmate.app.assistant.testkit.FakeTool
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.testkit.fakeTool
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CAL-20 per-result taint: `ToolExecutor.execute` marks the batch context tainted only when
 * an untrusted result returns (effective policy `untrustedOutput` or a result `untrusted`
 * flag), not by pre-tainting before dispatch. A handler ordered before the untrusted call in
 * the same batch therefore runs untainted; a handler after it observes the taint. The
 * one-shot `onTainted` observer (wired by the live TurnRunner to the conversation's
 * MemoryWriteGuard) fires exactly once, when the first untrusted result returns.
 */
class ToolExecutorPreTaintTest {

    private enum class PreTaintStatus { DONE, FAILED }

    /** Records what a handler observed: (ctx tainted?, observer count at handler time). */
    private class Recorder(private val observerCount: AtomicInteger) {
        val actSawTainted = mutableListOf<Boolean>()
        val actSawObserverCount = mutableListOf<Int>()
        val untrustedRan = mutableListOf<Boolean>()

        fun actTool(): FakeTool = fakeTool(
            "act_write",
            policy = ToolPolicy(ToolRisk.ACT, concurrency = ToolConcurrency.EXCLUSIVE),
        ) {
            handler = { _, ctx ->
                actSawTainted += ctx.isTainted
                actSawObserverCount += observerCount.get()
                ToolResult.ok(PreTaintStatus.DONE)
            }
        }

        fun failingActTool(): FakeTool = fakeTool(
            "act_fail",
            policy = ToolPolicy(ToolRisk.ACT, concurrency = ToolConcurrency.EXCLUSIVE),
        ) {
            handler = { _, ctx ->
                actSawTainted += ctx.isTainted
                ToolResult.fail(PreTaintStatus.FAILED)
            }
        }

        fun untrustedTool(): FakeTool = fakeTool(
            "untrusted_read",
            policy = ToolPolicy(ToolRisk.READ, untrustedOutput = true),
        ) {
            handler = { _, ctx ->
                untrustedRan += ctx.isTainted
                ToolResult.ok(PreTaintStatus.DONE, "untrusted" to true)
            }
        }
    }

    private fun ctx(observer: AtomicInteger, origin: ToolOrigin = ToolOrigin.VOICE) = ToolContext(
        origin = origin,
        turnId = "pre-taint-test",
        onTainted = { observer.incrementAndGet() },
    )

    @Test
    fun `batch act-then-untrusted does not pre-taint before the act handler runs`() = runTest {
        // CAL-20: no pre-dispatch taint. The act handler (ordered first) and the untrusted
        // handler itself (taint lands only when its result returns) both see an untainted
        // context; the observer fires once, after the untrusted result returns.
        val observer = AtomicInteger(0)
        val recorder = Recorder(observer)
        val executor = TestToolRegistry.executor(
            TestToolRegistry.build(recorder.actTool(), recorder.untrustedTool()),
        )

        val outcomes = executor.execute(
            listOf(ToolCall("1", "act_write"), ToolCall("2", "untrusted_read")),
            ctx(observer),
        )

        assertEquals(listOf(false), recorder.actSawTainted)
        assertEquals("observer had not fired when the act handler ran", listOf(0), recorder.actSawObserverCount)
        assertEquals(listOf(false), recorder.untrustedRan)
        assertEquals(1, observer.get())
        assertTrue(outcomes.all { it.ok })
    }

    @Test
    fun `batch untrusted-then-act leaves the act handler tainted`() = runTest {
        val observer = AtomicInteger(0)
        val recorder = Recorder(observer)
        val executor = TestToolRegistry.executor(
            TestToolRegistry.build(recorder.actTool(), recorder.untrustedTool()),
        )

        val outcomes = executor.execute(
            listOf(ToolCall("1", "untrusted_read"), ToolCall("2", "act_write")),
            ctx(observer),
        )

        assertEquals(listOf(true), recorder.actSawTainted)
        assertEquals("the untrusted handler itself ran before its result tainted the ctx", listOf(false), recorder.untrustedRan)
        assertEquals(1, observer.get())
        assertTrue(outcomes.all { it.ok })
    }

    @Test
    fun `unknown tool name in the batch does not taint`() = runTest {
        val observer = AtomicInteger(0)
        val recorder = Recorder(observer)
        val executor = TestToolRegistry.executor(TestToolRegistry.build(recorder.actTool()))
        val context = ctx(observer)

        val outcomes = executor.execute(
            listOf(ToolCall("1", "act_write"), ToolCall("2", "ghost_tool")),
            context,
        )

        assertEquals(listOf(false), recorder.actSawTainted)
        assertEquals(0, observer.get())
        assertFalse(context.isTainted)
        assertEquals("unknown_tool", outcomes[1].status)
    }

    @Test
    fun `untrusted tool excluded from the offer does not taint`() = runTest {
        // A UI-risk untrusted tool with cards off is not offered this turn, so its mere
        // presence in the batch must not taint; the call itself is refused not_allowed.
        val observer = AtomicInteger(0)
        val recorder = Recorder(observer)
        val cardsOffUntrusted = fakeTool(
            "untrusted_ui",
            policy = ToolPolicy(ToolRisk.UI, untrustedOutput = true),
        ) { handler = { _, _ -> ToolResult.ok(PreTaintStatus.DONE) } }
        val executor = TestToolRegistry.executor(
            TestToolRegistry.build(recorder.actTool(), cardsOffUntrusted),
        )
        val context = ToolContext(
            origin = ToolOrigin.VOICE,
            turnId = "pre-taint-test",
            cardsEnabled = false,
            onTainted = { observer.incrementAndGet() },
        )

        val outcomes = executor.execute(
            listOf(ToolCall("1", "act_write"), ToolCall("2", "untrusted_ui")),
            context,
        )

        assertEquals(listOf(false), recorder.actSawTainted)
        assertEquals(0, observer.get())
        assertFalse(context.isTainted)
        assertEquals("not_allowed", outcomes[1].status)
    }

    @Test
    fun `offered untrusted tool with invalid arguments does not taint`() = runTest {
        val observer = AtomicInteger(0)
        val recorder = Recorder(observer)
        val strictUntrusted = fakeTool(
            "untrusted_strict",
            schema = ToolSchema { integer("count") },
            policy = ToolPolicy(ToolRisk.READ, untrustedOutput = true),
        ) { handler = { _, _ -> ToolResult.ok(PreTaintStatus.DONE) } }
        val executor = TestToolRegistry.executor(
            TestToolRegistry.build(recorder.actTool(), strictUntrusted),
        )

        val outcomes = executor.execute(
            listOf(ToolCall("1", "act_write"), ToolCall("2", "untrusted_strict", """{"count":"x"}""")),
            ctx(observer),
        )

        // Validation runs before dispatch and returns without running or tainting
        // (CAL-20 per-result taint), so neither handler observes a tainted context.
        assertEquals(listOf(false), recorder.actSawTainted)
        assertEquals(0, observer.get())
        assertEquals("invalid_args", outcomes[1].status)
    }

    @Test
    fun `offered untrusted tool skipped after a failed first call does not taint`() = runTest {
        val observer = AtomicInteger(0)
        val recorder = Recorder(observer)
        val executor = TestToolRegistry.executor(
            TestToolRegistry.build(recorder.failingActTool(), recorder.untrustedTool()),
        )

        val outcomes = executor.execute(
            listOf(ToolCall("1", "act_fail"), ToolCall("2", "untrusted_read")),
            ctx(observer),
        )

        // The ordered batch stops at the failed first call: the untrusted call is skipped,
        // never runs, and so never taints (per-result taint only).
        assertEquals(listOf(false), recorder.actSawTainted)
        assertEquals(0, observer.get())
        assertEquals("failed", outcomes[0].status)
        assertEquals("skipped", outcomes[1].status)
        assertTrue("the skipped untrusted handler never ran", recorder.untrustedRan.isEmpty())
    }

    @Test
    fun `observer fires exactly once across repeated batches on one context`() = runTest {
        val observer = AtomicInteger(0)
        val recorder = Recorder(observer)
        val executor = TestToolRegistry.executor(
            TestToolRegistry.build(recorder.actTool(), recorder.untrustedTool()),
        )
        val context = ctx(observer)

        executor.execute(listOf(ToolCall("1", "untrusted_read")), context)
        executor.execute(listOf(ToolCall("2", "untrusted_read")), context)
        executor.execute(
            listOf(ToolCall("3", "act_write"), ToolCall("4", "untrusted_read")),
            context,
        )

        assertEquals(1, observer.get())
        assertEquals(listOf(true), recorder.actSawTainted)
    }

    @Test
    fun `automation context without an observer still executes and taints locally`() = runTest {
        // Both tools explicitly automation-allowed; the detached context carries no
        // onTainted observer (isolation), so taint stays local to this context object.
        // Execution evidence is asserted directly (handler counters + ok statuses), not
        // just the final taint flag.
        val actRan = mutableListOf<Boolean>()
        val untrustedRan = mutableListOf<Boolean>()
        val act = fakeTool(
            "act_write",
            policy = ToolPolicy(
                ToolRisk.ACT,
                concurrency = ToolConcurrency.EXCLUSIVE,
                automation = ToolAutomation.ALLOWED,
            ),
        ) {
            handler = { _, ctx ->
                actRan += ctx.isTainted
                ToolResult.ok(PreTaintStatus.DONE)
            }
        }
        val untrusted = fakeTool(
            "untrusted_read",
            policy = ToolPolicy(
                ToolRisk.READ,
                untrustedOutput = true,
                automation = ToolAutomation.ALLOWED,
            ),
        ) {
            handler = { _, ctx ->
                untrustedRan += ctx.isTainted
                ToolResult.ok(PreTaintStatus.DONE, "untrusted" to true)
            }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(act, untrusted))
        val context = ToolContext(origin = ToolOrigin.AUTOMATION, turnId = "detached")

        val outcomes = executor.execute(
            listOf(ToolCall("1", "act_write"), ToolCall("2", "untrusted_read")),
            context,
        )

        assertEquals(listOf("done", "done"), outcomes.map { it.status })
        assertTrue("both handlers actually executed", outcomes.all { it.ok })
        // Per-result taint (CAL-20): neither handler saw the taint while running, but the
        // untrusted result tainted this context by the time the batch ended.
        assertEquals(listOf(false), actRan)
        assertEquals(listOf(false), untrustedRan)
        assertTrue(context.isTainted)
    }

    @Test
    fun `parallel read-only batch with an untrusted tool taints only after the untrusted result returns`() = runTest {
        // All-READ_ONLY batch takes the parallel path. There is no pre-dispatch taint
        // (CAL-20): the clean reader is dispatched first and its handler runs before the
        // untrusted result can land, so it observes an untainted ctx; the observer fires
        // after the untrusted result returns, exactly once.
        val observer = AtomicInteger(0)
        val recorder = Recorder(observer)
        val cleanSawTainted = mutableListOf<Boolean>()
        val cleanRead = fakeTool("clean_read", policy = ToolPolicy(ToolRisk.READ)) {
            handler = { _, ctx ->
                cleanSawTainted += ctx.isTainted
                ToolResult.ok(PreTaintStatus.DONE)
            }
        }
        val executor = TestToolRegistry.executor(
            TestToolRegistry.build(cleanRead, recorder.untrustedTool()),
        )

        val outcomes = executor.execute(
            listOf(ToolCall("1", "clean_read"), ToolCall("2", "untrusted_read")),
            ctx(observer),
        )

        assertEquals(listOf(false), cleanSawTainted)
        assertEquals(listOf(false), recorder.untrustedRan)
        assertEquals(1, observer.get())
        assertTrue(outcomes.all { it.ok })
    }

    @Test
    fun `clean batch never taints and never fires the observer`() = runTest {
        val observer = AtomicInteger(0)
        val recorder = Recorder(observer)
        val executor = TestToolRegistry.executor(TestToolRegistry.build(recorder.actTool()))
        val context = ctx(observer)

        val outcomes = executor.execute(listOf(ToolCall("1", "act_write")), context)

        assertEquals(listOf(false), recorder.actSawTainted)
        assertEquals(0, observer.get())
        assertFalse(context.isTainted)
        assertTrue(outcomes.single().ok)
    }
}
