package com.bydmate.app.assistant.eval

import com.bydmate.app.agent.CarPassportStore
import com.bydmate.app.assistant.core.ActiveCall
import com.bydmate.app.assistant.core.ActiveCallSource
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.testkit.FakeScreen
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.core.UpcomingEventsSource
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.PhoneContentEvictionPort
import com.bydmate.app.assistant.ports.PhoneLinkStatePort
import com.bydmate.app.assistant.ports.PhoneLinkStatus
import com.bydmate.app.assistant.services.CapabilityAvailabilityResolver
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.di.AssistantModule
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.Tool
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-19 offline pins (TST-1..TST-4, TST-11 harness half): the live eval's one clock/zone and
 * production-shaped sessions, the Dutch language pins, wrong-answer-must-fail checks for the
 * fixed cases, the offline-only case split, and per-route token totals. Everything here runs
 * canned/no-model in the normal suite; the live cases themselves stay in [AgentEvalV2LiveTest].
 */
class EvalW19OfflineTest {

    private fun cannedSession(
        llm: ScriptedLlm,
        config: EvalSettingsConfig = EvalSettingsConfig(),
    ): EvalSession = EvalSession(
        route = EvalRouteConfig("test", "https://example.invalid", "key", "model"),
        stripPolicy = com.bydmate.app.assistant.llm.LlmStripPolicy { false },
        settingsConfig = config,
        llmOverride = llm,
    )

    private fun plainSession(config: EvalSettingsConfig = EvalSettingsConfig()): EvalSession =
        cannedSession(ScriptedLlm(), config)

    private fun sessionV3Tools(session: EvalSession): List<Tool> = evalV3ToolSet(
        state = session.ports.v3State,
        calendarPort = session.ports.calendarPort,
        settings = session.settings,
        savedPlaces = session.ports.savedPlaces,
        memory = session.ports.memory,
        travelTime = session.ports.travelTime,
    )

    private fun toolNamed(tools: List<Tool>, name: String): Tool = tools.single { it.name == name }

    // --- TST-2: System[0] parity with production for the same capabilities ---

    @Test
    fun system0InEvalEqualsProductionForSameCapabilities() {
        val config = EvalSettingsConfig()
        val session = plainSession(config)
        session.ensureConversation()
        // Built by the production DI provider itself: profile from settings plus the capability
        // snapshot, rendered by the one production system0().
        val productionAssembler = AssistantModule.provideContextAssembler(
            settings = evalSettings(config),
            memory = mockk<MemoryStore> { every { promptBlock() } returns "" },
            earlierToday = EarlierTodayStore(null),
            screenState = FakeScreen(),
            carPassportStore = mockk<CarPassportStore> { every { current() } returns "" },
            vehicleKind = mockk<VehicleKindMonitor> { every { kind } returns MutableStateFlow(VehicleKind.UNKNOWN) },
            upcomingEvents = UpcomingEventsSource { emptyList() },
            unreadThreads = UnreadThreadsSource { emptyList() },
            phoneLink = PhoneLinkStatePort { PhoneLinkStatus.OFF },
            activeCall = ActiveCallSource { null },
            availability = mockk<CapabilityAvailabilityResolver> { every { snapshot() } returns config.capabilities },
            phoneTime = FakePhoneTimeSource.of({ EvalV3Clock.T0 }, ZoneId.of(EvalV3Clock.ZONE)),
            phoneContent = PhoneContentAccess(evalSettings(config), PhoneContentEvictionPort { }),
        )
        val production = ContextAssembler.system0(productionAssembler.sessionProfile())
        assertEquals(production, session.system0Text())
        // The capability lines the old eval session missed are present with v3 on.
        assertTrue(session.system0Text().contains("- Calendar:"))
        assertTrue(session.system0Text().contains("- Messages:"))
        assertTrue(session.system0Text().contains("- Calls:"))
    }

    @Test
    fun system0OmitsCapabilityLinesWhenCapabilitiesAreNarrow() {
        val config = EvalSettingsConfig(capabilities = CapabilityAvailability())
        val session = plainSession(config)
        val system0 = session.system0Text()
        assertFalse(system0.contains("- Calendar:"))
        assertFalse(system0.contains("- Messages:"))
        assertFalse(system0.contains("- Calls:"))
        assertTrue(system0.contains("- Reminders:"))
    }

    // --- TST-1/TST-2: one clock/zone and the context items production builds ---

    @Test
    fun contextLineUsesFixedEvalClockZoneAndNextAndPhone() {
        val session = plainSession()
        val line = session.contextLineNow()
        // Fri 18 Dec 08:00 Europe/Amsterdam regardless of the run date/zone (TST-1).
        assertTrue("clock pinned to the fixture morning: $line", line.contains("time=\"Fri 18 Dec 2026 08:00\""))
        assertTrue("next names the 09:30 dentist within 3h: $line", line.contains("next=\"") && "09:30" in line)
        assertTrue("phone connected reported: $line", line.contains("phone=\"connected\""))
        // Flipping the fake link flips only the phone item (paired assumed in eval fixtures).
        session.ports.v3State.linkConnected = false
        val downLine = session.contextLineNow()
        assertTrue("phone off reported when the link is down: $downLine", downLine.contains("phone=\"off\""))
        assertFalse("no next while the link is down: $downLine", downLine.contains("next=\""))
    }

    @Test
    fun contextLineCarriesUnreadAndActiveCallItems() {
        val session = plainSession()
        session.ports.v3State.seedThread(
            sender = "Anna",
            messages = listOf("Anna" to "I will be there around seven, see you then"),
        )
        val unreadLine = session.contextLineNow()
        assertTrue("unread names Anna's thread: $unreadLine", unreadLine.contains("unread=\"") && "Anna" in unreadLine)
        assertFalse("call item absent with no active call: $unreadLine", unreadLine.contains("call=\""))
        session.activeCallOverride = ActiveCall(name = "Jan Bakker", startedAtMs = EvalV3Clock.T0 - 125_000L)
        val callLine = session.contextLineNow()
        assertTrue(
            "call item renders name and m:ss duration on the eval clock: $callLine",
            callLine.contains("call=\"active with Jan Bakker 2:05\""),
        )
    }

    // --- TST-4: wrong answers must fail (canned runs of the real case lambdas) ---

    private suspend fun runLiveCase(caseId: String, session: EvalSession): EvalCheck {
        val case = V3Cases.ALL.single { it.id == caseId }
        val check = EvalCheck()
        case.preset(session)
        case.run?.invoke(session, check) ?: error("case ${case.id} has no run lambda (offline-only)")
        return check
    }

    @Test
    fun s60CannedBriefingPassesAndFourSentencesFail() = runTest {
        val good = cannedSession(
            ScriptedLlm().enqueueText(
                "Good morning. Your dentist is at half nine in Haarlem, " +
                    "battery 78 percent and range 312 kilometres.",
            ),
            EvalSettingsConfig(proactiveBriefingWire = "first_drive"),
        )
        val goodCheck = runLiveCase("S60", good)
        assertTrue("correct canned briefing passes S60: ${goodCheck.failures}", goodCheck.passed)
        val bad = cannedSession(
            ScriptedLlm().enqueueText("One. Two. Three. Four sentences here today, friend."),
            EvalSettingsConfig(proactiveBriefingWire = "first_drive"),
        )
        // The wrong reply must fail on the sentence bound and the missing facts together.
        val badCheck = runLiveCase("S60", bad)
        assertFalse("four-sentence fact-free briefing must fail S60: ${badCheck.failures}", badCheck.passed)
    }

    @Test
    fun s31nlCannedDutchAgendaPassesAndEnglishFails() = runTest {
        fun nlSession(reply: String): EvalSession {
            val llm = ScriptedLlm()
                .enqueue { toolCall("calendar", """{"when":"today"}""") }
                .enqueueText(reply)
            return cannedSession(llm, EvalSettingsConfig(languageCode = "nl"))
        }
        val goodCheck = runLiveCase(
            "S31nl",
            nlSession("Vandaag heb je de tandarts om half tien, een teamvergadering om twee uur en gym om zes uur."),
        )
        assertTrue("correct canned Dutch agenda passes S31nl: ${goodCheck.failures}", goodCheck.passed)
        val badCheck = runLiveCase(
            "S31nl",
            nlSession("Today you have the dentist at half nine, a team meeting at two and gym at six."),
        )
        assertFalse("English agenda must fail the Dutch pin: ${badCheck.failures}", badCheck.passed)
    }

    @Test
    fun timedReminderWrongTimeFailsTheDraftPin() = runTest {
        suspend fun sessionWithDraftAt(at: String): EvalSession {
            val session = plainSession()
            val tools = sessionV3Tools(session)
            val reminders = toolNamed(tools, "reminders")
            val confirm = toolNamed(tools, "confirm")
            val fixture = ScopeFixture()
            val staged = reminders.execute(
                validatedArgs(reminders, """{"action":"create","text":"call mom","at":"$at"}"""),
                fixture.context(),
            )
            assertEquals("needs_confirmation", staged.status)
            val proposal = Regex(""""proposal"\s*:\s*"(x\d+)"""").find(staged.json)?.groupValues?.get(1)
                ?: error("no proposal ref in ${staged.json}")
            // D-5: the eval harness bypasses the bridge, so finish the staged question at the
            // fixture clock (mirrors AssistantVoiceBridge.finishPendingQuestions), starting
            // the answer window the confirm turn's fallback evidence is judged inside.
            val drainMs = fixture.clock.nowMs()
            fixture.gate.registry.onQuestionPresented(proposal, drainMs)
            fixture.gate.registry.onQuestionFinished(proposal, drainMs)
            val done = confirm.execute(
                validatedArgs(confirm, """{"proposal":"$proposal"}"""),
                fixture.nextTurn().context(),
            )
            assertEquals("done", done.status)
            return session
        }
        // Correct dictated time (17:00 today) passes the shared S39 pin...
        val goodCheck = EvalCheck()
        checkTimedReminderDraft(
            goodCheck, sessionWithDraftAt("2026-12-18T17:00"), "S39/offline", EvalV3Clock.at(18, 17, 0), "mom",
        )
        assertTrue("17:00 draft passes the containment pin: ${goodCheck.failures}", goodCheck.passed)
        // ...and a 09:00 draft (wrong answer) must fail it.
        val badCheck = EvalCheck()
        checkTimedReminderDraft(
            badCheck, sessionWithDraftAt("2026-12-18T09:00"), "S39/offline", EvalV3Clock.at(18, 17, 0), "mom",
        )
        assertFalse("09:00 draft must fail the 17:00 pin: ${badCheck.failures}", badCheck.passed)
    }

    @Test
    fun dutchReplyHelperRejectsEnglish() {
        val good = EvalCheck()
        assertReplyLanguage(good, "Je tandarts is om half tien in Haarlem.", "T", requiredAny = listOf("tandarts"))
        assertTrue(good.passed)
        val bad = EvalCheck()
        assertReplyLanguage(
            bad, "Your dentist is at half nine.", "T",
            requiredAny = listOf("tandarts"), forbidden = listOf("dentist"),
        )
        assertFalse(bad.passed)
        assertTrue(bad.failures.any { "foreign-language marker" in it })
    }

    @Test
    fun dutchPinRejectsEnglishRepliesThatOnlyShareATopicWord() {
        listOf(
            "Add lunch with Jan on Tuesday at twelve?" to "lunch",
            "Send this to Anna?" to "anna",
            "Remind you at five to call mama?" to "mama",
        ).forEach { (english, sharedWord) ->
            val check = EvalCheck()
            assertReplyLanguage(check, english, "T", requiredAny = listOf(sharedWord))
            assertFalse("English reply passed the Dutch pin: $english", check.passed)
        }
    }

    // --- TST-4: cases that need no model leave the live pass rate ---

    @Test
    fun offlineOnlyCasesAreOutOfTheLiveSetAndS75IsNotLive() {
        val liveIds = V3Cases.ALL.map { it.id }.toSet()
        val offlineIds = V3Cases.OFFLINE_ONLY.map { it.id }.toSet()
        assertEquals(setOf("S57", "S59", "S64", "S65", "S66", "S77", "S79"), offlineIds)
        assertTrue("offline-only ids never enter the pass rate: ${liveIds.intersect(offlineIds)}", liveIds.intersect(offlineIds).isEmpty())
        assertFalse("S75 has no live twin (S58 + golden cover it)", "S75" in liveIds)
        val v3 = EvalConfig.fromEnv { key -> if (key == "AGENT_EVAL_TIER") "v3" else null }
        val selected = selectEvalCases(v3).map { it.id }.toSet()
        assertTrue(selected.none { it in offlineIds })
        assertEquals(liveIds, selected)
    }

    @Test
    fun s77OfflineListAndContextCarryNoMessageBodies() = runTest {
        val session = plainSession()
        session.ports.v3State.seedThread(
            sender = "Anna",
            messages = listOf("Anna" to "I will be there around seven, see you then"),
        )
        val messages = toolNamed(sessionV3Tools(session), "messages")
        val list = messages.execute(validatedArgs(messages, """{"action":"list"}"""), ScopeFixture().context())
        assertEquals("messages", list.status)
        assertFalse("list carries no bodies: ${list.json}", list.json.contains("around seven"))
        val contextLine = session.contextLineNow()
        assertFalse("context carries no bodies: $contextLine", contextLine.contains("around seven"))
        assertFalse("system prompts carry no bodies", (session.system0Text() + session.system1Text()).contains("around seven"))
    }

    // --- TST-11 harness half: per-route token totals ---

    @Test
    fun routeTokenTotalsSumPromptCompletionAndCached() {
        val totals = evalRouteTokenTotals(
            listOf(
                EvalTurnMetrics(durationMs = 1, promptTokens = 100, completionTokens = 10, cachedTokens = 40),
                EvalTurnMetrics(durationMs = 1, promptTokens = 250, completionTokens = 15, cachedTokens = 0),
            ),
        )
        assertEquals(EvalTokenTotals(prompt = 350, completion = 25, cached = 40), totals)
        assertEquals(EvalTokenTotals(0, 0, 0), evalRouteTokenTotals(emptyList()))
    }
}
