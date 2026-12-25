package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeScreen
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolRegistry
import com.bydmate.app.assistant.tools.ToolSelection
import java.util.TimeZone
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P14-U2 deferred regression (plan Section 4.10 items 7/8, AV-08/AV-22): the persisted
 * capability snapshot is frozen when a session starts and shared by System[0] and the
 * tool registry's offered set. Changing the persisted provider afterwards must not leak
 * into the live session: a compaction successor inherits the original snapshot, the
 * offered tools keep the original gating (even after an offer-cache drop), and a
 * detached automation turn resolves System[0] and its offered tools from the registry's
 * frozen snapshot. A genuinely new session (idle expiry) is the one place the changed
 * provider takes effect.
 *
 * Wiring mirrors `RunnerFixture` but routes [ConversationStore]'s capability seams
 * through a mutable provider, which the shared fixture (defaults only) cannot do.
 */
class CapabilitySnapshotFreezeTest {

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")
    private val wallStartMs = 1_785_000_000_000L

    @Suppress("LongParameterList") // test rig: one field per collaborator the cases inspect
    private class Harness(
        val mono: FakeClock,
        val wall: FakeClock,
        val settings: AssistantSettings,
        val assembler: ContextAssembler,
        val registry: ToolRegistry,
        val store: ConversationStore,
        val llm: ScriptedLlm,
        val runner: TurnRunner,
    )

    /** Builds the wiring with [persisted] as the mutable persisted-capability provider. */
    private fun harness(persisted: () -> CapabilityAvailability): Harness {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        val mono = FakeClock(startMs = 0L)
        val wall = FakeClock(startMs = wallStartMs)
        val screen = FakeScreen()
        val earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = utc)
        val assembler = ContextAssembler(
            settings = settings,
            earlierToday = earlierToday,
            screenState = screen,
            powertrainProvider = { Powertrain.ELECTRIC },
            carPassportProvider = { "" },
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of(wall, utc),
            capabilitiesProvider = persisted,
        )
        val registry = TestToolRegistry.build(realTools(FakePorts()))
        var conversationCounter = 0
        val store = ConversationStore(
            settings = settings,
            screenState = screen,
            assembler = assembler,
            earlierToday = earlierToday,
            clock = { mono.nowMs() },
            wallClock = { wall.nowMs() },
            idGenerator = { "conv-${++conversationCounter}" },
            resolveCapabilities = persisted,
            onSessionStart = { snapshot -> registry.updateAvailability(snapshot) },
        )
        val llm = ScriptedLlm()
        val runner = TurnRunner(
            store = store,
            assembler = assembler,
            llm = llm,
            registry = registry,
            executor = TestToolRegistry.executor(registry, clock = mono),
            settings = settings,
            clock = { mono.nowMs() },
            wallClock = { wall.nowMs() },
        )
        return Harness(mono, wall, settings, assembler, registry, store, llm, runner)
    }

    private fun assertCapabilityLines(system0: String, label: String) {
        assertTrue("$label: Calendar line frozen in", system0.contains("- Calendar:"))
        assertTrue("$label: Messages line frozen in", system0.contains("- Messages:"))
        assertTrue("$label: Calls line frozen in", system0.contains("- Calls:"))
    }

    private fun assertPhoneToolsOffered(toolNames: List<String>, label: String) {
        for (tool in listOf("calendar", "calendar_change", "messages", "send_message", "call_history")) {
            assertTrue("$label: $tool still offered", toolNames.contains(tool))
        }
    }

    @Test
    fun `changed persisted snapshot does not leak into the session compaction successor or detached turn`() = runTest {
        val original = CapabilityAvailability(calendar = true, messages = true, linkCalls = true)
        var persisted = original
        val harness = harness { persisted }

        // Session start freezes the original snapshot into System[0] and the registry.
        harness.llm.enqueueText("First reply.")
        val firstOutput = harness.runner.run(TurnInput.voice("hello"))
        assertEquals(TurnOutcome.COMPLETED, firstOutput.outcome)
        val first = harness.store.current()!!
        assertEquals("session snapshot is the original", original, first.capabilities)
        assertEquals("registry froze the session snapshot", original, harness.registry.availability)
        assertCapabilityLines(first.systemMessages[0].content, "first session System[0]")
        assertPhoneToolsOffered(harness.llm.requestAt(0).toolNames, "first turn")

        // The persisted provider changes mid-session (e.g. the phone re-paired with
        // fewer grants). A direct resolve would now see the new snapshot...
        persisted = CapabilityAvailability()
        assertEquals("provider really changed", persisted, harness.assembler.sessionProfile().capabilities)

        // ...but force compaction: the successor must inherit the original snapshot,
        // not re-resolve, and the registry must not be re-pointed at the new one.
        first.append(LlmMessage.User("<context time=\"x\"/>\n<driver>Is it open?</driver>"))
        first.append(LlmMessage.Assistant(content = "Yes, until ten."))
        repeat(55) { index -> first.append(LlmMessage.User("filler $index")) }
        val successor = harness.store.acquire(harness.mono.nowMs())
        assertNotEquals("compaction started a successor session", first.id, successor.id)
        assertEquals("successor inherits the frozen snapshot", original, successor.capabilities)
        assertEquals("registry still holds the frozen snapshot", original, harness.registry.availability)
        assertCapabilityLines(successor.systemMessages[0].content, "compaction successor System[0]")

        // Even with the offer cache dropped, the rebuilt offered set is gated by the
        // frozen registry snapshot, not by the changed provider.
        harness.registry.clearCache()
        harness.llm.enqueueText("Second reply.")
        val secondOutput = harness.runner.run(TurnInput.voice("again"))
        assertEquals(TurnOutcome.COMPLETED, secondOutput.outcome)
        assertEquals(successor.id, harness.store.current()!!.id)
        assertPhoneToolsOffered(harness.llm.requestAt(1).toolNames, "post-compaction turn")

        // A detached automation turn reads registry.availability: its System[0]
        // capability lines and its automation-allowed calendar tool stay frozen too.
        harness.llm.enqueueText("Detached reply.")
        val detached = harness.runner.runDetached("check the calendar")
        assertEquals(TurnOutcome.COMPLETED, detached.outcome)
        val detachedRequest = harness.llm.requestAt(2)
        val detachedSystem0 = (detachedRequest.messages[0] as LlmMessage.System).content
        assertCapabilityLines(detachedSystem0, "detached System[0]")
        assertTrue(
            "detached turn still offers the automation-allowed calendar tool",
            detachedRequest.toolNames.contains("calendar"),
        )
        for (tool in listOf("send_message", "calendar_change", "call_history", "confirm")) {
            assertFalse("detached turn must not offer non-automation $tool", detachedRequest.toolNames.contains(tool))
        }
    }

    @Test
    fun `a genuinely new session after idle expiry adopts the changed persisted snapshot`() = runTest {
        val original = CapabilityAvailability(calendar = true, messages = true, linkCalls = true)
        var persisted = original
        val harness = harness { persisted }

        val first = harness.store.acquire(harness.mono.nowMs())
        assertEquals(original, first.capabilities)
        assertCapabilityLines(first.systemMessages[0].content, "first session System[0]")

        // Idle expiry ends the session: the next acquire is a genuine new session, so
        // the changed provider resolves there (and only there).
        persisted = CapabilityAvailability()
        val idleMs = harness.settings.idleMinutes() * 60_000L + 1_000L
        harness.mono.advance(idleMs)
        harness.wall.advance(idleMs)
        val fresh = harness.store.acquire(harness.mono.nowMs())

        assertNotEquals(first.id, fresh.id)
        assertEquals("new session froze the changed snapshot", persisted, fresh.capabilities)
        assertEquals("registry re-pointed at the new session snapshot", persisted, harness.registry.availability)
        val system0 = fresh.systemMessages[0].content
        assertFalse("new System[0] drops the Calendar line", system0.contains("- Calendar:"))
        assertFalse("new System[0] drops the Messages line", system0.contains("- Messages:"))
        assertFalse("new System[0] drops the Calls line", system0.contains("- Calls:"))

        // The re-pointed registry also stops offering the phone tools to voice turns:
        // a stale offer-cache regression would resurrect them here.
        val offered = harness.registry
            .offer(ToolSelection(ToolOrigin.VOICE, cardsEnabled = true))
            .tools.map { it.name }
        for (tool in listOf("calendar", "calendar_change", "messages", "send_message", "call_history")) {
            assertFalse("new session no longer offers $tool", offered.contains(tool))
        }
    }
}
