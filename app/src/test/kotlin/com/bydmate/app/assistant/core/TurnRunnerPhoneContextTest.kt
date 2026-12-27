package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.testkit.FakeScreen
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.PhoneMessage
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneMessagesRemoved
import com.bydmate.app.ui.assistant.strip.Notifier
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.Executor
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The real [TurnRunner], [ContextAssembler] and [MessagesService] inbox together:
 * D1 (a car clock two hours ahead must not expire the inbox a turn reads) and privacy H2
 * (a reply that can quote `<context>` or earlier phone content is never persisted, and is
 * not tainted either, so a confirmation still works).
 */
class TurnRunnerPhoneContextTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
        PhoneContentPolicy.clearSensitivePhrases()
    }

    private inner class Fixture(carAheadMs: Long = 0L) {
        val phone = FakeClock(startMs = RunnerFixture.WALL_EPOCH_MS)
        val car = FakeClock(startMs = RunnerFixture.WALL_EPOCH_MS + carAheadMs)
        private val mono = FakeClock(startMs = 0L)
        private val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs).apply { setMessagesKeepMin(60) }
        private val posted = MutableSharedFlow<PhoneMessageThread>(extraBufferCapacity = 8)
        private val phoneTime = FakePhoneTimeSource.of(phone, RunnerFixture.UTC)

        val inbox: MessagesService
        val llm = ScriptedLlm()
        val transcriptStore = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        private val recorder = SessionTranscriptRecorder(transcriptStore, clock = { car.nowMs() })
        val taintSeen = mutableListOf<Boolean>()
        val runner: TurnRunner

        init {
            val linkMessages = mockk<LinkMessagesSource> {
                every { this@mockk.posted } returns this@Fixture.posted
                every { removed } returns MutableSharedFlow<PhoneMessagesRemoved>()
                every { activeThreads } returns MutableSharedFlow<List<PhoneMessageThread>>()
                every { sessionReady } returns MutableSharedFlow<Unit>()
            }
            inbox = MessagesService(
                settings = settings,
                linkMessages = linkMessages,
                notifier = mockk<Notifier>(relaxed = true),
                stage = mockk<Stage>(relaxed = true),
                contentGate = LinkContentGate(scope) { phone.nowMs() },
                engine = Provider { mockk<AssistantEngine>(relaxed = true) },
                initiatives = Provider { mockk<InitiativeEngine>(relaxed = true) },
                scope = scope,
                phoneTime = phoneTime,
            )
            inbox.start()

            val screen = FakeScreen()
            val assembler = ContextAssembler(
                settings = settings,
                earlierToday = EarlierTodayStore(prefs, clock = { car.nowMs() }, timeZone = RunnerFixture.UTC),
                screenState = screen,
                powertrainProvider = { Powertrain.ELECTRIC },
                carPassportProvider = { "" },
                phoneTime = phoneTime,
                unreadThreads = inbox,
            )
            var conversations = 0
            val store = ConversationStore(
                settings = settings,
                screenState = screen,
                assembler = assembler,
                earlierToday = EarlierTodayStore(prefs, clock = { car.nowMs() }, timeZone = RunnerFixture.UTC),
                clock = { mono.nowMs() },
                wallClock = { car.nowMs() },
                idGenerator = { "conv-${++conversations}" },
                transcript = recorder,
            )
            val registry = TestToolRegistry.build(
                listOf(
                    fakeTool("probe_read") {
                        handler = { _, ctx ->
                            taintSeen += ctx.isTainted
                            com.bydmate.app.assistant.tools.ToolResult.ok(
                                com.bydmate.app.assistant.testkit.FakeTool.FakeToolStatus.FOUND,
                            )
                        }
                    },
                ),
            )
            runner = TurnRunner(
                store = store,
                assembler = assembler,
                llm = llm,
                registry = registry,
                executor = TestToolRegistry.executor(registry, clock = mono),
                settings = settings,
                clock = { mono.nowMs() },
                wallClock = { car.nowMs() },
                transcript = recorder,
            )
        }

        fun receive() {
            check(
                posted.tryEmit(
                    PhoneMessageThread(
                        threadId = "th1",
                        app = "com.whatsapp",
                        appLabel = "WhatsApp",
                        group = false,
                        title = "",
                        messages = listOf(PhoneMessage(tsMs = phone.nowMs(), from = "Femke", text = "Ik ben later")),
                        canReply = true,
                        canMarkRead = true,
                        sender = PhoneMessageSender(name = "Femke", number = "+31612345678"),
                    ),
                ),
            )
        }

        fun lastRequestContext(): String = llm.requests.last().messages
            .filterIsInstance<LlmMessage.User>().last().content.substringBefore('\n')

        fun persisted(): String = transcriptStore.current().joinToString("\n") { it.toString() }
    }

    @Test
    fun `D1 a turn on a car clock two hours ahead still sees the inbox and keeps it`() = runTest {
        val fixture = Fixture(carAheadMs = 2 * 3_600_000L)
        fixture.receive()
        fixture.llm.enqueueText("Femke komt later.")

        fixture.runner.run(TurnInput.voice("zijn er berichten?"))

        assertTrue(
            "the unread thread must reach the model: ${fixture.lastRequestContext()}",
            fixture.lastRequestContext().contains("Femke"),
        )
        assertEquals("the inbox survives the turn", 1, fixture.inbox.unread(fixture.car.nowMs()).size)
    }

    @Test
    fun `H2 an answer from context and the follow-up are not persisted and not tainted`() = runTest {
        val fixture = Fixture()
        fixture.receive()
        fixture.llm.enqueueText("Femke heeft een bericht gestuurd.")

        fixture.runner.run(TurnInput.voice("zijn er berichten?"))

        // The inbox is gone, but the history still holds the name the next reply can quote.
        fixture.inbox.clearLinkContent()
        fixture.llm.enqueue { toolCall("probe_read", "{}") }
        fixture.llm.enqueueText("Dat was Femke.")
        fixture.runner.run(TurnInput.voice("van wie was dat ook alweer?"))

        val persisted = fixture.persisted()
        assertTrue("both turns are recorded with the marker: $persisted", persisted.contains(PhoneContentPolicy.OMITTED))
        assertFalse("the sender reached the transcript: $persisted", persisted.contains("Femke"))
        assertFalse(persisted.contains("van wie was dat ook alweer?"))
        assertEquals("phone content from context never taints", listOf(false), fixture.taintSeen)
    }

    @Test
    fun `H2 an automation turn whose context names a sender is not persisted`() = runTest {
        val fixture = Fixture()
        fixture.receive()
        fixture.llm.enqueueText("Femke heeft een bericht gestuurd.")

        fixture.runner.runDetached("vat de berichten samen")

        val persisted = fixture.persisted()
        assertTrue(persisted, persisted.contains(PhoneContentPolicy.OMITTED))
        assertFalse("the sender reached the transcript: $persisted", persisted.contains("Femke"))
    }

    @Test
    fun `H2 control a turn without any phone content is persisted word for word`() = runTest {
        val fixture = Fixture()
        fixture.llm.enqueueText("Het is achttien graden.")

        fixture.runner.run(TurnInput.voice("hoe warm is het?"))

        assertTrue(fixture.persisted(), fixture.persisted().contains("hoe warm is het?"))
        assertTrue(fixture.persisted().contains("Het is achttien graden."))
    }
}
