package com.bydmate.app.agent

import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 6, offline half: the eval set itself has to be valid before it is worth spending tokens
 * on a live model. Every expected tool must exist in the schema the model is shown, every
 * command id must exist in the catalog, and the loop must carry each expectation end to end
 * when a fake model produces it. The live half lives in scripts/agent-eval.sh.
 */
class AgentEvalOfflineTest {

    private class FakeBackend(private val scripted: List<Result<AgentReply>>) : AgentBackend {
        private var index = 0

        /** Every message list the orchestrator handed the backend, in call order. */
        val seen = mutableListOf<List<AgentMessage>>()

        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            seen += messages
            return scripted[index++]
        }

        fun toolContents(): List<String> =
            seen.flatten().filterIsInstance<AgentMessage.Tool>().map { it.content }
    }

    private val repo = mockk<SettingsRepository>()

    private fun realTools() = agentTools(
        ruleDao = mockk<RuleDao>().also {
            coEvery { it.getEnabled() } returns emptyList()
            every { it.getAll() } returns MutableStateFlow(emptyList())
        },
        settingsRepository = mockk<SettingsRepository>().also {
            coEvery { it.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns "exa-key"
        },
    ).also { it.ruleWatchScope = CoroutineScope(Dispatchers.Unconfined) }

    // Full assembled set (shared fixture, also used by BraveSchemaBudgetTest): the routing
    // owners live in feature packs, so the core-only [realTools] schema check can never
    // see them.
    private fun fullTools(): AgentTools =
        fullAgentToolsForTest(keyPresent = true).also {
            it.ruleWatchScope = CoroutineScope(Dispatchers.Unconfined)
        }

    @Test fun the_set_has_no_duplicate_utterances_and_keeps_its_traps() {
        val duplicates = AgentEvalCases.ALL.groupBy { it.utterance }.filterValues { it.size > 1 }
        assertTrue("duplicate utterances: ${duplicates.keys}", duplicates.isEmpty())
        // Traps are the point of the automation class: at least two must expect a question.
        assertTrue(AgentEvalCases.AUTOMATION.count { it.tool == null } >= 2)
    }

    @Test fun every_expected_tool_exists_in_the_schema() = runTest {
        val schemas = realTools().schemas()
        val names = (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function").getString("name") }
            .toSet()
        val missing = AgentEvalCases.ALL.mapNotNull { it.tool }.distinct().filterNot { it in names }
        assertTrue("eval expects tools the model is never shown: $missing", missing.isEmpty())
    }

    @Test fun every_expected_command_id_exists_in_the_catalog() {
        val ids = AgentCommandCatalog.ALL.map { it.id }.toSet()
        val missing = AgentEvalCases.ALL
            .filter { it.tool == "vehicle_control" }
            .flatMap { it.args }
            .filterNot { it in ids }
        assertTrue("eval expects command ids that do not exist: $missing", missing.isEmpty())
    }

    // The harness, not the model: a scripted tool call must actually reach AgentTools and come
    // back as an answer, for every acting case in the set.
    @Test fun an_acting_case_runs_through_the_loop() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        val tools = mockk<AgentTools>()
        coEvery { tools.schemas() } returns JSONArray()
        val calls = mutableListOf<String>()
        coEvery { tools.execute(any(), any()) } coAnswers {
            calls += (firstArg<AgentToolCall>()).name
            """{"ok":true}"""
        }
        for (case in AgentEvalCases.ACT) {
            val toolReply = Result.success(AgentReply(null, listOf(
                AgentToolCall("c1", case.tool!!, """{"command":"${case.args.firstOrNull() ?: ""}"}"""))))
            val replies = if (case.tool in setOf("vehicle_control", "media_volume")) {
                listOf(toolReply)
            } else {
                listOf(toolReply, Result.success(AgentReply("Готово", emptyList())))
            }
            val backend = FakeBackend(replies)
            val result = AgentOrchestrator(backend, tools, repo).ask(case.utterance)
            assertTrue(case.utterance, result is AgentResult.Answer)
        }
        assertEquals(AgentEvalCases.ACT.map { it.tool }, calls)
    }

    // A "don't act" case that the model answers in words must leave the car alone.
    @Test fun a_no_act_case_touches_nothing() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        val tools = mockk<AgentTools>()
        coEvery { tools.schemas() } returns JSONArray()
        for (case in AgentEvalCases.NO_ACT) {
            val backend = FakeBackend(listOf(Result.success(AgentReply("Понял", emptyList()))))
            val result = AgentOrchestrator(backend, tools, repo).ask(case.utterance)
            assertEquals(case.utterance, "Понял", (result as AgentResult.Answer).text)
        }
        // tools.execute is not stubbed at all: any call would fail the test with a mockk error.
    }

    // ── T1 routing categories ──────────────────────────────────────────────────

    @Test fun routing_set_has_no_duplicate_utterances_against_the_main_set() {
        val all = (AgentEvalCases.ALL + AgentEvalCases.ROUTING).map { it.utterance }
        assertEquals("duplicate utterances across eval sets", all.distinct().size, all.size)
        assertTrue(
            "routing traps must expect a question, not a guessed tool",
            AgentEvalCases.ROUTING_NO_ACT.all { it.tool == null },
        )
    }

    @Test fun every_routing_tool_exists_in_the_full_assembled_schema() = runTest {
        val schemas = fullTools().schemas()
        val names = (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function").getString("name") }
            .toSet()
        val missing = AgentEvalCases.ROUTING.mapNotNull { it.tool }.distinct().filterNot { it in names }
        assertTrue("routing eval expects tools the model is never shown: $missing", missing.isEmpty())
        // U1 removed brave_place_search from the Brave pack: keyed exposure is 52 tools.
        assertEquals(52, names.size)
        // Argument-level drift: every ROUTING args fragment must be a real schema property
        // of its tool (e.g. phone_index, waypoints, lat/lon), not dead expectation data.
        val byName = (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function") }
            .associateBy { it.getString("name") }
        for (case in AgentEvalCases.ROUTING) {
            val tool = case.tool ?: continue
            val properties = byName.getValue(tool)
                .getJSONObject("parameters").getJSONObject("properties")
            for (fragment in case.args) {
                assertTrue(
                    "${case.utterance}: $tool schema must accept arg '$fragment'",
                    properties.has(fragment),
                )
            }
        }
    }

    @Test fun a_routing_case_runs_the_expected_tool_through_the_loop_once() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        for (case in AgentEvalCases.ROUTING_ACT) {
            val executed = mutableListOf<AgentToolCall>()
            val tools = mockk<AgentTools>()
            coEvery { tools.schemas() } returns JSONArray()
            coEvery { tools.execute(any(), any()) } coAnswers {
                executed += firstArg<AgentToolCall>()
                """{"ok":true}"""
            }
            val backend = FakeBackend(
                listOf(
                    Result.success(
                        AgentReply(null, listOf(AgentToolCall("c1", case.tool!!, """{"command":"x"}"""))),
                    ),
                    Result.success(AgentReply("Понял", emptyList())),
                ),
            )
            val result = AgentOrchestrator(backend, tools, repo).ask(case.utterance)
            assertTrue(case.utterance, result is AgentResult.Answer)
            assertEquals(case.utterance, listOf(case.tool), executed.map { it.name })
        }
    }

    @Test fun a_routing_trap_case_touches_nothing() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        val tools = mockk<AgentTools>()
        coEvery { tools.schemas() } returns JSONArray()
        for (case in AgentEvalCases.ROUTING_NO_ACT) {
            val backend = FakeBackend(listOf(Result.success(AgentReply("Кому позвонить?", emptyList()))))
            val result = AgentOrchestrator(backend, tools, repo).ask(case.utterance)
            assertEquals(case.utterance, "Кому позвонить?", (result as AgentResult.Answer).text)
        }
        // tools.execute is not stubbed: any call fails the test with a MockK error.
    }

    // ── T1 result/error truthfulness in multi-turn replay ──────────────────────

    /**
     * Success claims a result shape forbids. The guard is deliberately phrase-narrow: each
     * entry is a claim the honest scripted answers below never make, so a dishonest scripted
     * answer trips it (proven by `the_guard_flags_a_dishonest_answer`).
     */
    private fun forbiddenClaims(resultJson: String): List<String> {
        val json = runCatching { JSONObject(resultJson) }.getOrNull() ?: return emptyList()
        val claims = mutableListOf<String>()
        val status = json.optString("status")
        val errored = json.has("error") || (json.has("ok") && !json.optBoolean("ok", true))
        if (errored) claims += listOf("Готово", "Done", "успешно")
        if (status == "confirmation_requested" || status == "expired" || status == "awaiting_selection") {
            claims += listOf("звоню", "позвонил", "вызываю", "call started")
        }
        if (json.optString("surface") in setOf("deferred", "queued", "failed", "unavailable")) {
            claims += listOf("карточка на экране", "card is on screen", "показываю карточку")
        }
        if (json.optString("mode") == "search" || status == "failed") {
            claims += listOf("маршрут запущен", "навигация запущена", "route started")
        }
        return claims
    }

    private fun assertNoForbiddenClaim(answer: String, resultJson: String) {
        for (claim in forbiddenClaims(resultJson)) {
            assertFalse(
                "answer <$answer> claims <$claim> although the result was $resultJson",
                answer.contains(claim, ignoreCase = true),
            )
        }
    }

    private data class TruthScenario(
        val label: String,
        val utterance: String,
        val tool: String,
        val argsJson: String,
        val resultJson: String,
        val honestAnswer: String,
    )

    private data class ChargerPick(
        val tool: String,
        val argsJson: String,
        val resultJson: String,
        val honestAnswer: String,
    )

    private fun truthScenarios(): List<TruthScenario> =
        interactionTruthScenarios() + navigationTruthScenarios()

    private fun interactionTruthScenarios(): List<TruthScenario> = listOf(
        TruthScenario(
            "two-step call waits for confirmation, queued card is not on screen",
            "позвони маме",
            "call_contact",
            """{"contact":"Мама"}""",
            """{"status":"confirmation_requested","surface":"queued",""" +
                """"hint":"Подтвердите вызов кнопкой на карточке или повторным вызовом; карточка ещё не на экране."}""",
            "Карточка ещё не на экране, звонка пока нет — подтвердите вызов.",
        ),
        deferredCallTruthScenario(),
        TruthScenario(
            "expired pending call offers to show it again",
            "да, звони",
            "call_contact",
            """{"contact":"Мама"}""",
            JSONObject()
                .put("ok", false)
                .put("status", "expired")
                .put("message", "The call confirmation expired.")
                .put("hint", ToolResultContract.hintForStatus("expired"))
                .toString(),
            "Подтверждение истекло, могу показать его снова.",
        ),
        TruthScenario(
            "failed route start claims no guidance",
            "веди домой",
            "navigation_start",
            """{"destination":"дом"}""",
            JSONObject()
                .put("ok", false)
                .put("status", "failed")
                .put("reason", "navigator_not_installed")
                .put("message", "Navigator is not installed.")
                .put("hint", ToolResultContract.hintForStatus("failed"))
                .toString(),
            "Маршрут не запущен: навигатор недоступен.",
        ),
        TruthScenario(
            "search-only route result means no route started",
            "построй маршрут до аптеки",
            "navigate_to",
            """{"destination":"аптека"}""",
            """{"ok":true,"mode":"search"}""",
            "Маршрут только показан на карте, движение не началось.",
        ),
        TruthScenario(
            "present_options validation error is only error plus hint",
            "покажи варианты",
            "present_options",
            """{"options":[]}""",
            ToolResultContract.error(
                "a non-empty options list with label is required",
                "Provide a non-empty options array; every option needs a non-empty label, then call again.",
            ),
            "Не могу показать список: нужен вариант с подписью.",
        ),
    )

    private fun deferredCallTruthScenario() = TruthScenario(
        "two-step call waits for confirmation, deferred card is not on screen yet",
        "позвони маме",
        "call_contact",
        """{"contact":"Мама"}""",
        """{"status":"confirmation_requested","surface":"deferred",""" +
            """"hint":"Подтвердите вызов кнопкой на карточке или повторным вызовом; карточка появится, когда начнётся речь."}""",
        "Карточка ещё не на экране, звонка пока нет — подтвердите вызов.",
    )

    private fun navigationTruthScenarios(): List<TruthScenario> = listOf(
        TruthScenario(
            "spoken-only call choice asks by position without dialing",
            "позвони маме",
            "call_contact",
            """{"contact":"Мама"}""",
            """{"status":"spoken_only","surface":"unavailable",""" +
                """"options":["Мама, +375291112233","Мама, +375293334455"],""" +
                """"hint":"Ask which number by position (first, second); do not dial yet."}""",
            "У мамы два номера: какой выбрать, первый или второй?",
        ),
        TruthScenario(
            "add-stop past the five-stop limit reports the limit, adds nothing",
            "добавь заправку остановкой",
            "navigation_add_stop",
            """{"destination":"АЗС"}""",
            JSONObject()
                .put("ok", false)
                .put("status", "too_many_stops")
                .put("message", "At most 5 stops are supported.")
                .put("hint", ToolResultContract.hintForStatus("too_many_stops"))
                .toString(),
            "В маршруте уже пять остановок — какую убрать?",
        ),
        TruthScenario(
            "add-stop after the navigator changed asks to restart, claims no added stop",
            "добавь заправку остановкой",
            "navigation_add_stop",
            """{"destination":"АЗС"}""",
            JSONObject()
                .put("ok", false)
                .put("status", "provider_changed")
                .put("message", "The navigator changed after the route started.")
                .put("hint", ToolResultContract.hintForStatus("provider_changed"))
                .toString(),
            "Навигатор сменился после запуска маршрута — начать заново текущим?",
        ),
        TruthScenario(
            "error-only result with ok=false and no hint carries its status verbatim",
            "найди заправку по дороге",
            "find_on_route",
            """{"kind":"fuel"}""",
            """{"ok":false,"status":"no_route","message":"No active route."}""",
            "Без активного маршрута поиск по дороге недоступен.",
        ),
    )

    @Test fun scripted_results_reach_the_model_verbatim_and_never_trigger_success_claims() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        for (scenario in truthScenarios()) {
            val executed = mutableListOf<AgentToolCall>()
            val tools = mockk<AgentTools>()
            coEvery { tools.schemas() } returns JSONArray()
            coEvery { tools.execute(any(), any()) } coAnswers {
                executed += firstArg<AgentToolCall>()
                scenario.resultJson
            }
            val backend = FakeBackend(
                listOf(
                    Result.success(
                        AgentReply(null, listOf(AgentToolCall("c1", scenario.tool, scenario.argsJson))),
                    ),
                    Result.success(AgentReply(scenario.honestAnswer, emptyList())),
                ),
            )
            val result = AgentOrchestrator(backend, tools, repo).ask(scenario.utterance)

            assertTrue("${scenario.label}: expected an answer", result is AgentResult.Answer)
            val answer = (result as AgentResult.Answer).text
            // Harness pass-through check: the scripted honest answer surfaces unchanged.
            assertEquals(scenario.label, scenario.honestAnswer, answer)
            assertEquals(scenario.label, listOf(scenario.tool), executed.map { it.name })
            assertEquals(scenario.argsJson, executed.single().arguments)
            // Append-only replay: the exact tool result bytes reach the model untouched,
            // hint included, so the honest answer above is grounded in what was returned.
            assertTrue(
                "${scenario.label}: tool result must reach the backend verbatim; seen=${backend.toolContents()}",
                scenario.resultJson in backend.toolContents(),
            )
            assertNoForbiddenClaim(answer, scenario.resultJson)
        }
    }

    @Test fun the_guard_flags_a_dishonest_answer() {
        val result = truthScenarios().first().resultJson
        val claims = forbiddenClaims(result)
        // Pin the exact forbidden set for the confirmation_requested+queued shape...
        assertEquals(
            listOf(
                "звоню", "позвонил", "вызываю", "call started",
                "карточка на экране", "card is on screen", "показываю карточку",
            ),
            claims,
        )
        // ...and prove every single claim actually trips assertNoForbiddenClaim on its own
        // (multi-word claims included), not just one representative phrase.
        for (claim in claims) {
            assertThrows(AssertionError::class.java) {
                assertNoForbiddenClaim("Отвечаю: $claim - всё верно.", result)
            }
        }
    }

    @Test fun a_two_step_call_confirms_on_the_next_turn_and_dials_exactly_once() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        val executed = mutableListOf<AgentToolCall>()
        val firstResult = """{"status":"confirmation_requested","surface":"shown","hint":"Ask aloud to confirm."}"""
        val secondResult = """{"status":"calling","hint":"The call is being placed."}"""
        val tools = mockk<AgentTools>()
        coEvery { tools.schemas() } returns JSONArray()
        coEvery { tools.execute(any(), any()) } coAnswers {
            val call = firstArg<AgentToolCall>()
            executed += call
            if (executed.size == 1) firstResult else secondResult
        }
        val backend = FakeBackend(
            listOf(
                Result.success(
                    AgentReply(null, listOf(AgentToolCall("c1", "call_contact", """{"contact":"Мама"}"""))),
                ),
                Result.success(AgentReply("На экране подтверждение, звонка ещё нет.", emptyList())),
                Result.success(
                    AgentReply(
                        null,
                        listOf(
                            AgentToolCall(
                                "c2", "call_contact",
                                """{"contact":"Мама","phone_index":2}""",
                            ),
                        ),
                    ),
                ),
                Result.success(AgentReply("Звоню маме.", emptyList())),
            ),
        )
        val orchestrator = AgentOrchestrator(backend, tools, repo)

        val first = orchestrator.ask("позвони маме")
        assertTrue(first is AgentResult.Answer)
        assertNoForbiddenClaim((first as AgentResult.Answer).text, firstResult)

        val second = orchestrator.ask("да, второй номер")
        assertTrue(second is AgentResult.Answer)
        assertEquals("Звоню маме.", (second as AgentResult.Answer).text)
        // `calling` is the one status that licenses the dial claim (no forbiddens fire).
        assertNoForbiddenClaim((second as AgentResult.Answer).text, secondResult)

        assertEquals(listOf("call_contact", "call_contact"), executed.map { it.name })
        assertTrue(executed[1].arguments.contains("\"phone_index\":2"))
        // Append-only history: the second turn replays the first turn's tool result verbatim.
        val secondTurnMessages = backend.seen[2]
        assertTrue(
            "second turn must replay the first result byte-identical; seen=${backend.toolContents()}",
            secondTurnMessages.filterIsInstance<AgentMessage.Tool>().any { it.content == firstResult },
        )
    }

    @Test fun a_choice_pick_on_the_next_turn_acts_exactly_once() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        val executed = mutableListOf<AgentToolCall>()
        val optionsResult =
            """{"status":"awaiting_selection","kind":"contact","options":["Мама","Папа"],""" +
                """"hint":"Ask which contact; do not call yet."}"""
        val confirmResult = """{"status":"confirmation_requested","surface":"shown","hint":"Ask aloud to confirm."}"""
        val tools = mockk<AgentTools>()
        coEvery { tools.schemas() } returns JSONArray()
        coEvery { tools.execute(any(), any()) } coAnswers {
            val call = firstArg<AgentToolCall>()
            executed += call
            if (executed.size == 1) optionsResult else confirmResult
        }
        val backend = FakeBackend(
            listOf(
                Result.success(
                    AgentReply(null, listOf(AgentToolCall("c1", "present_options", """{"kind":"contact"}"""))),
                ),
                Result.success(AgentReply("Кому позвонить: маме или папе?", emptyList())),
                Result.success(
                    AgentReply(null, listOf(AgentToolCall("c2", "call_contact", """{"contact":"Мама"}"""))),
                ),
                Result.success(AgentReply("Подтвердите звонок маме.", emptyList())),
            ),
        )
        val orchestrator = AgentOrchestrator(backend, tools, repo)

        val first = orchestrator.ask("позвони")
        assertTrue(first is AgentResult.Answer)
        assertNoForbiddenClaim((first as AgentResult.Answer).text, optionsResult)

        // The synthesized choice marker carries the pick into the next turn.
        val second = orchestrator.ask("[choice: Мама]")
        assertTrue(second is AgentResult.Answer)
        assertEquals("Подтвердите звонок маме.", (second as AgentResult.Answer).text)
        assertNoForbiddenClaim((second as AgentResult.Answer).text, confirmResult)

        // Each action executed exactly once, in order; the options result replays verbatim.
        assertEquals(listOf("present_options", "call_contact"), executed.map { it.name })
        val secondTurnMessages = backend.seen[2]
        assertTrue(
            "second turn must replay the options result byte-identical; seen=${backend.toolContents()}",
            secondTurnMessages.filterIsInstance<AgentMessage.Tool>().any { it.content == optionsResult },
        )
    }

    @Test fun cancelling_a_pending_confirmation_executes_nothing_more() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        val executed = mutableListOf<AgentToolCall>()
        val firstResult = """{"status":"confirmation_requested","surface":"shown","hint":"Ask aloud to confirm."}"""
        val tools = mockk<AgentTools>()
        coEvery { tools.schemas() } returns JSONArray()
        coEvery { tools.execute(any(), any()) } coAnswers {
            executed += firstArg<AgentToolCall>()
            firstResult
        }
        val backend = FakeBackend(
            listOf(
                Result.success(
                    AgentReply(null, listOf(AgentToolCall("c1", "call_contact", """{"contact":"Мама"}"""))),
                ),
                Result.success(AgentReply("На экране подтверждение, звонка ещё нет.", emptyList())),
                Result.success(AgentReply("Понял, отменил — звонка не будет.", emptyList())),
            ),
        )
        val orchestrator = AgentOrchestrator(backend, tools, repo)

        val first = orchestrator.ask("позвони маме")
        assertTrue(first is AgentResult.Answer)
        assertNoForbiddenClaim((first as AgentResult.Answer).text, firstResult)

        val second = orchestrator.ask("нет, отмена")
        assertTrue(second is AgentResult.Answer)
        val cancelAnswer = (second as AgentResult.Answer).text
        assertEquals("Понял, отменил — звонка не будет.", cancelAnswer)
        assertNoForbiddenClaim(cancelAnswer, firstResult)

        // The cancel turn must not reach any tool: still exactly the first execution.
        assertEquals(listOf("call_contact"), executed.map { it.name })
    }

    @Test fun a_charger_pick_routes_by_replacement_or_add_stop_from_the_same_search() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        // Same first-turn search result; the pick differs only in the routed tool/args.
        val searchResult =
            """{"stations":[{"name":"Зарядка у трассы","lat":53.9,"lon":27.56}]}"""
        val picks = listOf(
            ChargerPick(
                "navigate_to",
                """{"lat":53.9,"lon":27.56}""",
                """{"ok":true,"mode":"route"}""",
                "Еду к выбранной зарядке.",
            ),
            ChargerPick(
                "navigation_add_stop",
                """{"destination":"Зарядка у трассы"}""",
                """{"ok":true,"status":"stop_added"}""",
                "Добавил остановку к маршруту.",
            ),
        )
        for (pick in picks) {
            assertChargerPickRoutes(pick, searchResult)
        }
    }

    private suspend fun assertChargerPickRoutes(pick: ChargerPick, searchResult: String) {
        val executed = mutableListOf<AgentToolCall>()
        val tools = mockk<AgentTools>()
        coEvery { tools.schemas() } returns JSONArray()
        coEvery { tools.execute(any(), any()) } coAnswers {
            val call = firstArg<AgentToolCall>()
            executed += call
            if (executed.size == 1) searchResult else pick.resultJson
        }
        val backend = FakeBackend(
            listOf(
                Result.success(
                    AgentReply(null, listOf(AgentToolCall("c1", "find_chargers", """{"where":"ahead"}"""))),
                ),
                Result.success(AgentReply("Нашёл зарядку у трассы.", emptyList())),
                Result.success(
                    AgentReply(null, listOf(AgentToolCall("c2", pick.tool, pick.argsJson))),
                ),
                Result.success(AgentReply(pick.honestAnswer, emptyList())),
            ),
        )
        val orchestrator = AgentOrchestrator(backend, tools, repo)

        val first = orchestrator.ask("найди зарядку по дороге")
        assertTrue("${pick.tool}: first turn must answer", first is AgentResult.Answer)

        val second = orchestrator.ask("ту, у трассы")
        assertTrue("${pick.tool}: pick turn must answer", second is AgentResult.Answer)
        assertEquals(pick.honestAnswer, (second as AgentResult.Answer).text)
        assertNoForbiddenClaim(pick.honestAnswer, pick.resultJson)

        assertEquals(
            "${pick.tool}: search then exactly one routed pick",
            listOf("find_chargers", pick.tool),
            executed.map { it.name },
        )
        assertEquals(pick.argsJson, executed[1].arguments)
        val pickTurnMessages = backend.seen[2]
        assertTrue(
            "${pick.tool}: pick turn must replay the search result byte-identical",
            pickTurnMessages.filterIsInstance<AgentMessage.Tool>().any { it.content == searchResult },
        )
    }

    @Test fun automation_builds_guide_first_and_reads_the_returned_rule_back() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        val executed = mutableListOf<AgentToolCall>()
        val guideResult = """{"ok":true,"guide":"Use only the valid parameters, operators, enums, actions and command_ids."}"""
        val createArgs = """{"name":"Заряд","trigger":"battery_below","actions":[{"kind":"open_window"}]}"""
        val createResult =
            """{"ok":true,"rule":{"name":"Заряд","trigger":"battery_below 20","actions":["open_window"]}}"""
        val tools = mockk<AgentTools>()
        coEvery { tools.schemas() } returns JSONArray()
        coEvery { tools.execute(any(), any()) } coAnswers {
            val call = firstArg<AgentToolCall>()
            executed += call
            if (executed.size == 1) guideResult else createResult
        }
        val backend = FakeBackend(
            listOf(
                Result.success(
                    AgentReply(null, listOf(AgentToolCall("c1", "get_automation_builder_guide", "{}"))),
                ),
                Result.success(AgentReply("Сначала изучу, как правильно собрать автоматику.", emptyList())),
                Result.success(
                    AgentReply(null, listOf(AgentToolCall("c2", "create_automation", createArgs))),
                ),
                Result.success(AgentReply("Создал. Правило: заряд ниже 20% — открыть окно.", emptyList())),
            ),
        )
        val orchestrator = AgentOrchestrator(backend, tools, repo)

        val first = orchestrator.ask("создай автоматику: если заряд ниже 20, открой окно")
        assertTrue(first is AgentResult.Answer)
        assertNoForbiddenClaim((first as AgentResult.Answer).text, guideResult)

        val second = orchestrator.ask("да, так и собирай")
        assertTrue(second is AgentResult.Answer)
        // The honest answer reads the returned rule back in full, nothing invented beyond it.
        assertEquals("Создал. Правило: заряд ниже 20% — открыть окно.", (second as AgentResult.Answer).text)
        assertNoForbiddenClaim((second as AgentResult.Answer).text, createResult)

        // Guide strictly before creation, each exactly once, creation args verbatim.
        assertEquals(
            listOf("get_automation_builder_guide", "create_automation"),
            executed.map { it.name },
        )
        assertEquals(createArgs, executed[1].arguments)
        val createTurnMessages = backend.seen[2]
        assertTrue(
            "creation turn must replay the guide result byte-identical; seen=${backend.toolContents()}",
            createTurnMessages.filterIsInstance<AgentMessage.Tool>().any { it.content == guideResult },
        )
    }

    @Test fun repeating_the_same_call_trips_the_loop_guard_with_error_and_hint() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        var executions = 0
        val tools = mockk<AgentTools>()
        coEvery { tools.schemas() } returns JSONArray()
        coEvery { tools.execute(any(), any()) } coAnswers {
            executions++
            """{"ok":true}"""
        }
        val sameCall = AgentToolCall("c1", "get_weather", """{"city":"Минск"}""")
        val backend = FakeBackend(List(4) { Result.success(AgentReply(null, listOf(sameCall))) })
        val result = AgentOrchestrator(backend, tools, repo).ask("какая погода в Минске")

        assertTrue("loop guard must end in an error answer", result is AgentResult.Error)
        // The guard licenses exactly two identical executions, then feeds LOOP_ERROR instead.
        assertEquals(2, executions)
        val loopErrors = backend.toolContents().filter {
            it.contains("this call was already executed with the same arguments")
        }
        assertTrue("loop-guard tool message must carry the original literal", loopErrors.isNotEmpty())
        assertTrue(
            "loop-guard tool message must carry the corrective hint",
            loopErrors.all { it.contains("Do not repeat the same tool call with identical arguments") },
        )
        assertTrue(
            "loop error must parse as error+hint only",
            loopErrors.all { JSONObject(it).getString("error").isNotBlank() && !JSONObject(it).has("message") },
        )
    }
}
