package com.bydmate.app.agent

import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** U1: health/status tool builders speak English to the model (AgentHealthAndStatusTools). */
class AgentHealthStatusToolsTest {

    @Test fun `unknown car health section is reported in english`() = runTest {
        val ctx = CarHealthContext(
            snapshot = null,
            carStatusReader = null,
            dtcScanRepository = null,
            tpmsRepository = null,
            pm25Reader = null,
            chargeDao = mockk<ChargeDao>(relaxed = true),
            nowMs = 0L,
        )
        val out = JSONObject(buildCarHealthJson(JSONObject("""{"section":"warp"}"""), ctx))
        assertEquals("unknown car health section: warp", out.getString("error"))
    }

    @Test fun `missing trip counter resets report counters unavailable`() = runTest {
        val ctx = TripQueryContext(
            tripDao = mockk<TripDao>(relaxed = true),
            tripCounterResets = null,
            settingsRepository = mockk<SettingsRepository>(relaxed = true),
            sessionStartedAt = null,
            nowMs = 0L,
        )
        val out = JSONObject(buildTripCountersJson(ctx))
        assertEquals("trip counters unavailable", out.getString("error"))
    }

    @Test fun `help search without query or docs reports english errors`() = runTest {
        val noQuery = JSONObject(buildHelpSearchJson(JSONObject("{}"), inAppDocs = null, voiceLangCode = "ru"))
        assertEquals("search query not specified", noQuery.getString("error"))

        val noDocs = JSONObject(
            buildHelpSearchJson(JSONObject("""{"query":"окна"}"""), inAppDocs = null, voiceLangCode = "ru"),
        )
        assertEquals("help unavailable", noDocs.getString("error"))
    }

    @Test fun `missing changelog docs report changelog unavailable and keep current version`() = runTest {
        val out = JSONObject(
            buildAppChangelogJson(JSONObject("{}"), inAppDocs = null, voiceLangCode = "ru", currentAppVersion = "1.2.3"),
        )
        assertEquals("changelog unavailable", out.getString("error"))
        assertEquals("1.2.3", out.getString("current_version"))
    }
}
