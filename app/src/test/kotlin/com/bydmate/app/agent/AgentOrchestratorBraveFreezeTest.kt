package com.bydmate.app.agent

import com.bydmate.app.agent.cards.testCardEmissionGate
import android.content.Context
import com.bydmate.app.agent.call.CallToolContributor
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.choice.ChoiceToolContributor
import com.bydmate.app.agent.contacts.ContactsToolContributor
import com.bydmate.app.agent.context.ContextToolContributor
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationToolContributor
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.place.PlaceDetailsResolver
import com.bydmate.app.agent.place.PlaceDetailsToolContributor
import com.bydmate.app.agent.place.PlaceTravelTime
import com.bydmate.app.agent.poi.BravePlacePoiClient
import com.bydmate.app.agent.poi.PoiSearchCache
import com.bydmate.app.agent.poi.PoiToolContributor
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.util.AppStrings
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Session schema freeze for key-gated packs: [AgentOrchestrator] advertises the tool list
 * frozen at session start across a mid-session **direct-DAO** key/toggle change (which bypasses
 * the listener by design), while a Brave key or `place_details_enabled` write through
 * [SettingsRepository.setString] / `setStrings` invalidates the frozen system/schema cache on
 * the next live turn — without rewriting append-only history. Also pins the U5 conditional
 * `brave_place_search` description variants and the automation-turn capability block.
 * Tier T2: session-boundary behavior, not implementation.
 */
class AgentOrchestratorBraveFreezeTest {

    private val dao = FakeSettingsDao(
        mapOf(
            SettingsRepository.KEY_AGENT_ENABLED to "true",
            SettingsRepository.KEY_BRAVE_API_KEY to "brave-key",
        ),
    )
    private val settings = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))

    private class CapturingBackend : AgentBackend {
        val toolsSeen = mutableListOf<List<String>>()
        val schemasSeen = mutableListOf<String>()
        val messagesSeen = mutableListOf<List<AgentMessage>>()
        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            toolsSeen += (0 until (tools?.length() ?: 0)).map {
                tools!!.getJSONObject(it).getJSONObject("function").getString("name")
            }
            schemasSeen += tools?.toString() ?: ""
            messagesSeen += messages.toList()
            return Result.success(AgentReply("Хорошо", emptyList()))
        }
    }

    private fun webSearchPropCount(schemasJson: String): Int {
        val schemas = JSONArray(schemasJson)
        val fn = (0 until schemas.length()).map { schemas.getJSONObject(it).getJSONObject("function") }
            .first { it.getString("name") == "web_search" }
        return fn.getJSONObject("parameters").getJSONObject("properties").length()
    }

    /** The Brave contributor handed to [realTools], kept so tests can prove the assembled
     *  `brave_place_search` preference line never mutates the contributor's static schema. */
    private var lastBraveContributor: BraveToolContributor? = null

    private fun realTools(settings: SettingsRepository): AgentTools {
        val http = OkHttpClient()
        val brave = BraveToolContributor(
            BraveSearchClient(http),
            BravePlacePoiClient(http, PoiSearchCache()),
            settings,
        ).also { lastBraveContributor = it }
        val placeDetails = PlaceDetailsToolContributor(
            mockk<PlaceDetailsResolver>(relaxed = true),
            mockk<PlaceTravelTime>(relaxed = true),
            settings,
            mockk<CurrentLocationSource>(relaxed = true),
            mockk<ChoiceSessionManager>(relaxed = true),
            testCardEmissionGate(),
            NavigationStateStore(),
            mockk<NavigationProviderResolver>(relaxed = true),
            mockk<Context>(relaxed = true),
            mockk<AppStrings>(relaxed = true),
        )
        val packs: Set<AgentToolContributor> = setOf(
            brave,
            CallToolContributor(),
            ChoiceToolContributor(mockk(relaxed = true)),
            ContactsToolContributor(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)),
            ContextToolContributor(mockk(relaxed = true), mockk(relaxed = true)),
            NavigationToolContributor(mockk(relaxed = true), mockk(relaxed = true)),
            placeDetails,
            PoiToolContributor(
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            ),
        )
        return agentTools(settingsRepository = settings).also {
            it.injectAgentFeatureTools(AgentFeatureTools(packs))
        }
    }

    private class Rig(
        val dao: FakeSettingsDao,
        val settings: SettingsRepository,
        val backend: CapturingBackend,
        val orchestrator: AgentOrchestrator,
    )

    private fun rig(braveKey: String?, placeDetailsEnabled: String? = null): Rig {
        val localDao = FakeSettingsDao(
            mapOf(SettingsRepository.KEY_AGENT_ENABLED to "true") +
                (if (braveKey != null) mapOf(SettingsRepository.KEY_BRAVE_API_KEY to braveKey) else emptyMap()) +
                (if (placeDetailsEnabled != null) {
                    mapOf(SettingsRepository.KEY_PLACE_DETAILS_ENABLED to placeDetailsEnabled)
                } else {
                    emptyMap()
                }),
        )
        val localSettings = SettingsRepository(localDao, mockk<LocalePreferences>(relaxed = true))
        val backend = CapturingBackend()
        return Rig(
            localDao,
            localSettings,
            backend,
            AgentOrchestrator(backend, realTools(localSettings), localSettings),
        )
    }

    private fun descriptionOf(schemasJson: String, toolName: String): String? {
        val schemas = JSONArray(schemasJson)
        return (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function") }
            .firstOrNull { it.getString("name") == toolName }
            ?.getString("description")
    }

    private fun systemText(backend: CapturingBackend, turn: Int): String =
        backend.messagesSeen[turn].filterIsInstance<AgentMessage.System>().joinToString("\n") { it.content }

    /** One second past the resume window the session renews; derive from the stored default. */
    private fun pastTheWindow(now: Long) =
        now + SettingsRepository.DEFAULT_SESSION_RESUME_WINDOW_SEC * 1_000L + 1

    @Test fun `frozen schemas survive a mid-session key removal and renew without it`() = runTest {
        val backend = CapturingBackend()
        val orchestrator = AgentOrchestrator(backend, realTools(settings), settings)
        var now = 1_700_000_000_000L
        orchestrator.nowMs = { now }

        assertTrue(orchestrator.ask("привет") is AgentResult.Answer)
        assertTrue(backend.toolsSeen.last().contains("brave_local_search"))

        // Key removed mid-session: the frozen list is byte-identical, Brave pack included.
        dao.map.remove(SettingsRepository.KEY_BRAVE_API_KEY)
        assertTrue(orchestrator.ask("еще раз") is AgentResult.Answer)
        assertEquals(backend.toolsSeen[0], backend.toolsSeen[1])
        assertEquals(backend.schemasSeen[0], backend.schemasSeen[1])

        // Past the resume window the session renews and the freeze is rebuilt keyless.
        now = pastTheWindow(now)
        assertTrue(orchestrator.ask("после перерыва") is AgentResult.Answer)
        assertFalse(backend.toolsSeen.last().contains("brave_local_search"))
        assertTrue(backend.toolsSeen.last().contains("web_search"))
        assertEquals(3, backend.toolsSeen.size)
    }

    @Test fun `a key added mid-session stays invisible until the session renews`() = runTest {
        val rig = rig(braveKey = null)
        val backend = rig.backend
        val orchestrator = rig.orchestrator
        var now = 1_700_000_000_000L
        orchestrator.nowMs = { now }

        assertTrue(orchestrator.ask("привет") is AgentResult.Answer)
        assertFalse(backend.toolsSeen.last().contains("brave_local_search"))

        // Key added mid-session: the frozen keyless list is byte-identical.
        rig.dao.map[SettingsRepository.KEY_BRAVE_API_KEY] = "brave-key"
        assertTrue(orchestrator.ask("еще раз") is AgentResult.Answer)
        assertEquals(backend.toolsSeen[0], backend.toolsSeen[1])
        assertEquals(backend.schemasSeen[0], backend.schemasSeen[1])

        // Past the resume window the renewal rebuilds the freeze with the Brave pack.
        now = pastTheWindow(now)
        assertTrue(orchestrator.ask("после перерыва") is AgentResult.Answer)
        assertTrue(backend.toolsSeen.last().contains("brave_local_search"))
        assertEquals(3, backend.toolsSeen.size)
    }

    // U5: the place_details toggle takes the same listener path as the Brave key — a repository
    // write drops only the frozen system/schema cache on the next live turn, history replayed
    // verbatim. With the toggle off, place_details leaves the schema, brave_place_search falls
    // back to its base description, and call_place stays offered (it resolves places itself).
    @Test fun `place details toggle through repository rebuilds frozen schemas without rewriting history`() = runTest {
        val rig = rig(braveKey = "brave-key")
        val backend = rig.backend
        val orchestrator = rig.orchestrator
        var now = 1_700_000_000_000L
        orchestrator.nowMs = { now }

        assertTrue(orchestrator.ask("привет") is AgentResult.Answer)
        assertTrue(backend.toolsSeen.last().contains("place_details"))
        assertTrue(backend.toolsSeen.last().contains("call_place"))
        // Enabled baseline from BraveSchemaBudgetTest: 53 keyed live tools.
        assertEquals(53, backend.toolsSeen.last().size)
        val keyedDesc = descriptionOf(backend.schemasSeen.last(), "brave_place_search")!!
        assertTrue(
            "preference line expected while place_details is offered: $keyedDesc",
            keyedDesc.contains("use place_details first"),
        )
        assertTrue(keyedDesc.endsWith("pick from its matches before falling back."))
        val historyTurn1 = backend.messagesSeen.last().filter { it !is AgentMessage.System }

        rig.settings.setString(SettingsRepository.KEY_PLACE_DETAILS_ENABLED, "false")
        assertTrue(orchestrator.ask("еще раз") is AgentResult.Answer)
        assertFalse("disabled place_details must leave the frozen schema", backend.toolsSeen.last().contains("place_details"))
        // Exactly one tool drops: the 53-tool keyed baseline minus place_details.
        assertEquals(52, backend.toolsSeen.last().size)
        assertTrue("call_place must stay offered without place_details", backend.toolsSeen.last().contains("call_place"))
        assertTrue(backend.toolsSeen.last().contains("brave_place_search"))
        val baseDesc = descriptionOf(backend.schemasSeen.last(), "brave_place_search")!!
        assertFalse("preference line must drop with the toggle", baseDesc.contains("use place_details first"))
        assertTrue(baseDesc.startsWith("Area/near-me POI search:"))
        val historyTurn2 = backend.messagesSeen.last().filter { it !is AgentMessage.System }
        assertEquals(
            "history must be replayed verbatim across the toggle rebuild",
            historyTurn1,
            historyTurn2.subList(0, historyTurn1.size),
        )

        // The contributor's own static schema stays at the base text: the preference line is
        // applied to copies during assembly, never to the shared static schema.
        val staticDesc = lastBraveContributor!!.schemas()
            .first { it.getJSONObject("function").getString("name") == "brave_place_search" }
            .getJSONObject("function").getString("description")
        assertEquals(baseDesc, staticDesc)

        // Re-enabling through the repository restores both the tool and the preference line.
        rig.settings.setString(SettingsRepository.KEY_PLACE_DETAILS_ENABLED, "true")
        assertTrue(orchestrator.ask("третий раз") is AgentResult.Answer)
        assertTrue(backend.toolsSeen.last().contains("place_details"))
        assertEquals(keyedDesc, descriptionOf(backend.schemasSeen.last(), "brave_place_search"))
        assertEquals(3, backend.toolsSeen.size)
    }

    // U5: a direct-DAO toggle write bypasses the listener by design — the frozen schema keeps
    // place_details until the session renews past the resume window.
    @Test fun `direct dao toggle write keeps the frozen place_details schema until renewal`() = runTest {
        val rig = rig(braveKey = "brave-key")
        val backend = rig.backend
        val orchestrator = rig.orchestrator
        var now = 1_700_000_000_000L
        orchestrator.nowMs = { now }

        assertTrue(orchestrator.ask("привет") is AgentResult.Answer)
        assertTrue(backend.toolsSeen.last().contains("place_details"))

        rig.dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = "false"
        assertTrue(orchestrator.ask("еще раз") is AgentResult.Answer)
        assertEquals(backend.toolsSeen[0], backend.toolsSeen[1])
        // The frozen payload itself — not only the names — must stay byte-identical, so a
        // per-turn re-assembly dropping the preference line would fail here.
        assertEquals(backend.schemasSeen[0], backend.schemasSeen[1])
        assertTrue(backend.toolsSeen.last().contains("place_details"))

        now = pastTheWindow(now)
        assertTrue(orchestrator.ask("после перерыва") is AgentResult.Answer)
        assertFalse(backend.toolsSeen.last().contains("place_details"))
        assertTrue(backend.toolsSeen.last().contains("call_place"))
        assertTrue(backend.toolsSeen.last().contains("brave_place_search"))
    }

    // U5: without a Brave key the toggle is ineffective — place_details is offered even when
    // stored disabled, and brave_place_search is absent entirely (no preference line anywhere).
    @Test fun `keyless session offers place_details despite a disabled toggle`() = runTest {
        val rig = rig(braveKey = null, placeDetailsEnabled = "false")
        val backend = rig.backend
        val orchestrator = rig.orchestrator
        orchestrator.nowMs = { 1_700_000_000_000L }

        assertTrue(orchestrator.ask("привет") is AgentResult.Answer)
        assertTrue(backend.toolsSeen.last().contains("place_details"))
        assertFalse(backend.toolsSeen.last().contains("brave_place_search"))
    }

    // U5: the automation-turn capability line rides only on detached turns; a detached build
    // carries neither brave_place_search nor place_details, so no preference line can appear.
    @Test fun `detached automation turn carries the automation block and no place tools`() = runTest {
        val rig = rig(braveKey = "brave-key")
        val backend = rig.backend
        val orchestrator = rig.orchestrator
        orchestrator.nowMs = { 1_700_000_000_000L }

        assertTrue(orchestrator.askDetached("закрой окна") is AgentResult.Answer)
        val detachedSystem = systemText(backend, backend.messagesSeen.lastIndex)
        assertTrue(detachedSystem.contains("AUTOMATION TURN: this turn runs from an automation rule"))
        assertTrue(detachedSystem.contains("cards, option lists, confirmations and calls are unavailable"))
        assertTrue(detachedSystem.contains("must not be offered or promised"))
        assertFalse(backend.toolsSeen.last().contains("brave_place_search"))
        assertFalse(backend.toolsSeen.last().contains("place_details"))
        assertFalse(backend.schemasSeen.last().contains("use place_details first"))

        assertTrue(orchestrator.ask("привет") is AgentResult.Answer)
        assertFalse(
            "live turns must not carry the automation block",
            systemText(backend, backend.messagesSeen.lastIndex).contains("AUTOMATION TURN:"),
        )
    }

    // W1/A1: a Brave key edit through the repository API invalidates the frozen
    // system/schema cache on the next live turn (keyed -> keyless -> keyed), while the
    // append-only history is replayed verbatim — never rewritten.
    @Test fun `repository brave key change rebuilds frozen schemas on the next turn without rewriting history`() = runTest {
        val backend = CapturingBackend()
        val orchestrator = AgentOrchestrator(backend, realTools(settings), settings)
        var now = 1_700_000_000_000L
        orchestrator.nowMs = { now }

        assertTrue(orchestrator.ask("привет") is AgentResult.Answer)
        assertTrue(backend.toolsSeen.last().contains("brave_local_search"))
        assertEquals("keyed web_search must carry six params", 6, webSearchPropCount(backend.schemasSeen.last()))
        val historyTurn1 = backend.messagesSeen.last().filter { it !is AgentMessage.System }

        // Key removed through the settings API: the next turn rebuilds keyless, history intact.
        settings.setString(SettingsRepository.KEY_BRAVE_API_KEY, "")
        assertTrue(orchestrator.ask("еще раз") is AgentResult.Answer)
        assertFalse(backend.toolsSeen.last().contains("brave_local_search"))
        assertEquals("keyless web_search must be minimal", 1, webSearchPropCount(backend.schemasSeen.last()))
        val historyTurn2 = backend.messagesSeen.last().filter { it !is AgentMessage.System }
        // The turn-1 request saw only its user message; every later request must replay that
        // exact prefix verbatim (plus the appended assistant/user turns) — never rewritten.
        assertEquals(
            "history must be replayed verbatim across the schema rebuild",
            historyTurn1,
            historyTurn2.subList(0, historyTurn1.size),
        )

        // Key re-added through the settings API: the next turn is keyed again, history intact.
        settings.setString(SettingsRepository.KEY_BRAVE_API_KEY, "brave-key-2")
        assertTrue(orchestrator.ask("третий раз") is AgentResult.Answer)
        assertTrue(backend.toolsSeen.last().contains("brave_local_search"))
        assertEquals(6, webSearchPropCount(backend.schemasSeen.last()))
        val historyTurn3 = backend.messagesSeen.last().filter { it !is AgentMessage.System }
        assertEquals(
            "history must stay a verbatim prefix across the second rebuild",
            historyTurn2,
            historyTurn3.subList(0, historyTurn2.size),
        )
        assertEquals(3, backend.toolsSeen.size)
    }

    // The listener contract itself: only schema-affecting writes (Brave key, U5
    // place_details_enabled) through the repository API fire, setStrings fires once for a
    // batch containing either key, a throwing listener is isolated, and a removed listener
    // no longer fires.
    @Suppress("TooGenericExceptionThrown") // the throwing listener is the point: isolation is under test
    @Test fun `settings repository schema listeners fire only for brave key and place toggle writes`() = runTest {
        val localDao = FakeSettingsDao(mapOf(SettingsRepository.KEY_BRAVE_API_KEY to "k1"))
        val repo = SettingsRepository(localDao, mockk<LocalePreferences>(relaxed = true))
        var fires = 0
        repo.addBraveKeyChangeListener { fires++ }
        repo.addBraveKeyChangeListener { throw RuntimeException("listener boom") }

        repo.setString(SettingsRepository.KEY_AGENT_ENABLED, "true")
        assertEquals("unrelated key write must not fire", 0, fires)

        repo.setString(SettingsRepository.KEY_BRAVE_API_KEY, "k2")
        assertEquals("brave key write must fire despite the throwing listener", 1, fires)
        assertEquals("k2", repo.getString(SettingsRepository.KEY_BRAVE_API_KEY, ""))

        repo.setStrings(mapOf("other" to "1", SettingsRepository.KEY_BRAVE_API_KEY to "k3"))
        assertEquals("batch write containing the brave key fires once", 2, fires)

        repo.setStrings(mapOf("other" to "2"))
        assertEquals(2, fires)

        repo.setString(SettingsRepository.KEY_PLACE_DETAILS_ENABLED, "false")
        assertEquals("place_details toggle write must fire", 3, fires)

        repo.setStrings(
            mapOf(
                SettingsRepository.KEY_BRAVE_API_KEY to "k5",
                SettingsRepository.KEY_PLACE_DETAILS_ENABLED to "true",
            ),
        )
        assertEquals("batch with both schema keys fires once", 4, fires)

        // Adding and removing a listener on the same repository proves unregistration
        // (the remaining counting listener still fires below).
        var removedFires = 0
        val listener: () -> Unit = { removedFires++ }
        repo.addBraveKeyChangeListener(listener)
        repo.removeBraveKeyChangeListener(listener)
        repo.setString(SettingsRepository.KEY_BRAVE_API_KEY, "k4")
        assertEquals("removed listener must not fire", 0, removedFires)
        assertEquals("remaining listener still fires", 5, fires)
    }
}
