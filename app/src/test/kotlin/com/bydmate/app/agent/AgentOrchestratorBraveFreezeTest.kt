package com.bydmate.app.agent

import com.bydmate.app.agent.call.CallToolContributor
import com.bydmate.app.agent.choice.ChoiceToolContributor
import com.bydmate.app.agent.contacts.ContactsToolContributor
import com.bydmate.app.agent.context.ContextToolContributor
import com.bydmate.app.agent.nav.NavigationToolContributor
import com.bydmate.app.agent.poi.BravePlacePoiClient
import com.bydmate.app.agent.poi.PoiSearchCache
import com.bydmate.app.agent.poi.PoiToolContributor
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.repository.SettingsRepository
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
 * frozen at session start across a mid-session key removal, and only a renewed session picks
 * up the keyless list. Tier T2: session-boundary behavior, not implementation.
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
        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            toolsSeen += (0 until (tools?.length() ?: 0)).map {
                tools!!.getJSONObject(it).getJSONObject("function").getString("name")
            }
            return Result.success(AgentReply("Хорошо", emptyList()))
        }
    }

    private fun realTools(settings: SettingsRepository): AgentTools {
        val http = OkHttpClient()
        val brave = BraveToolContributor(
            BraveSearchClient(http),
            BravePlacePoiClient(http, PoiSearchCache()),
            settings,
        )
        val packs: Set<AgentToolContributor> = setOf(
            brave,
            CallToolContributor(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)),
            ChoiceToolContributor(mockk(relaxed = true)),
            ContactsToolContributor(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)),
            ContextToolContributor(mockk(relaxed = true), mockk(relaxed = true)),
            NavigationToolContributor(mockk(relaxed = true), mockk(relaxed = true)),
            PoiToolContributor(
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            ),
        )
        return agentTools(settingsRepository = settings).also {
            it.injectAgentFeatureTools(AgentFeatureTools(packs))
        }
    }

    private fun sessionHarness(braveKey: String?): Triple<FakeSettingsDao, CapturingBackend, AgentOrchestrator> {
        val localDao = FakeSettingsDao(
            mapOf(SettingsRepository.KEY_AGENT_ENABLED to "true") +
                (if (braveKey != null) mapOf(SettingsRepository.KEY_BRAVE_API_KEY to braveKey) else emptyMap()),
        )
        val localSettings = SettingsRepository(localDao, mockk<LocalePreferences>(relaxed = true))
        val backend = CapturingBackend()
        return Triple(localDao, backend, AgentOrchestrator(backend, realTools(localSettings), localSettings))
    }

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

        // Past the resume window the session renews and the freeze is rebuilt keyless.
        now = pastTheWindow(now)
        assertTrue(orchestrator.ask("после перерыва") is AgentResult.Answer)
        assertFalse(backend.toolsSeen.last().contains("brave_local_search"))
        assertTrue(backend.toolsSeen.last().contains("web_search"))
        assertEquals(3, backend.toolsSeen.size)
    }

    @Test fun `a key added mid-session stays invisible until the session renews`() = runTest {
        val (localDao, backend, orchestrator) = sessionHarness(braveKey = null)
        var now = 1_700_000_000_000L
        orchestrator.nowMs = { now }

        assertTrue(orchestrator.ask("привет") is AgentResult.Answer)
        assertFalse(backend.toolsSeen.last().contains("brave_local_search"))

        // Key added mid-session: the frozen keyless list is byte-identical.
        localDao.map[SettingsRepository.KEY_BRAVE_API_KEY] = "brave-key"
        assertTrue(orchestrator.ask("еще раз") is AgentResult.Answer)
        assertEquals(backend.toolsSeen[0], backend.toolsSeen[1])

        // Past the resume window the renewal rebuilds the freeze with the Brave pack.
        now = pastTheWindow(now)
        assertTrue(orchestrator.ask("после перерыва") is AgentResult.Answer)
        assertTrue(backend.toolsSeen.last().contains("brave_local_search"))
        assertEquals(3, backend.toolsSeen.size)
    }
}
