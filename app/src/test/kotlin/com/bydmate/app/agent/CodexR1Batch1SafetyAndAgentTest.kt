package com.bydmate.app.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.ActionDispatcher.BlockReason
import com.bydmate.app.data.automation.testDispatcher
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.vehicle.VehicleApi
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.DriverPreferenceResolver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Codex Round 1 Batch 1 survivors after the v2 cutover (P4-T1): R1-02 (rear trunk
 * fail-closed fresh Park + fresh speed) and R1-31 (DriverPreferenceResolver explicit
 * seat level). The other R1-03/R1-28..R1-36 and Read 2 #2 cases exercised deleted v1
 * code and were removed with it; their v2 successors live in the assistant suites.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@Suppress("LargeClass", "TooManyFunctions")
class CodexR1Batch1SafetyAndAgentTest {


    private val app: Application = ApplicationProvider.getApplicationContext()






    // ── R1-02: Rear trunk fail-closed fresh Park + fresh speed ───────────────

    @Test
    fun `R1-02 pure rearTrunkGateBlockReason fails closed when gear is null or non-Park`() {
        assertEquals(
            BlockReason.RearTrunkNotParked,
            ActionDispatcher.rearTrunkGateBlockReason("开后备箱", speed = 0, gear = null),
        )
        assertEquals(
            BlockReason.RearTrunkNotParked,
            ActionDispatcher.rearTrunkGateBlockReason("开后备箱", speed = 0, gear = 4),
        )
        assertNull(ActionDispatcher.rearTrunkGateBlockReason("开后备箱", speed = 0, gear = 1))
        assertNull(ActionDispatcher.rearTrunkGateBlockReason("关后备箱", speed = 0, gear = null))
        assertNull(ActionDispatcher.rearTrunkGateBlockReason("关后备箱", speed = 0, gear = 4))
    }

    @Test
    fun `R1-02 gateCommand and dispatch require fresh speed 0 and fresh gear Park ignoring stale snapshot`() = runTest {
        val vehicleApi = mockk<VehicleApi>(relaxed = true)
        coEvery { vehicleApi.dispatch(any()) } returns Result.success(Unit)
        val realDispatcher = testDispatcher(
            vehicleApi = vehicleApi,
            context = app,
            appStrings = AppStrings(app),
        )
        val staleParked = diParsData(speed = 0, gear = 1)
        realDispatcher.liveSnapshot = { staleParked }
        realDispatcher.readSpeedNow = { 0 }

        realDispatcher.readGearNow = { null }
        assertEquals(BlockReason.RearTrunkNotParked, realDispatcher.gateCommand("开后备箱"))
        val nullGearRes = realDispatcher.dispatch(ActionDef("开后备箱", "", kind = "param"), staleParked)
        assertFalse(nullGearRes.success)
        assertEquals("park_required", nullGearRes.errorCode)

        realDispatcher.readGearNow = { 4 }
        assertEquals(BlockReason.RearTrunkNotParked, realDispatcher.gateCommand("开后备箱"))
        val driveGearRes = realDispatcher.dispatch(ActionDef("开后备箱", "", kind = "param"), staleParked)
        assertFalse(driveGearRes.success)
        assertEquals("park_required", driveGearRes.errorCode)
        coVerify(exactly = 0) { vehicleApi.dispatch(any()) }

        realDispatcher.readGearNow = { 1 }
        assertNull(realDispatcher.gateCommand("开后备箱"))
        val parkedRes = realDispatcher.dispatch(ActionDef("开后备箱", "", kind = "param"), staleParked)
        assertTrue(parkedRes.success)
        coVerify(exactly = 1) { vehicleApi.dispatch("开后备箱") }
    }









    // ── R1-31: DriverPreferenceResolver preserves explicit seat heating level ─

    @Test
    fun `R1-31 DriverPreferenceResolver applies seat_pref only when transcript gives no explicit level`() {
        val memory = MemoryStore(prefs = null).apply {
            setComfort(ComfortPreference.SEAT, "подогрев 3", source = "test")
        }
        assertEquals(
            "主驾座椅加热3档",
            DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", memory, transcript = "включи подогрев сиденья"),
        )
        assertEquals(
            "主驾座椅加热1档",
            DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", memory, transcript = "включи подогрев сиденья на 1"),
        )
        assertEquals(
            "主驾座椅加热1档",
            DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", memory, transcript = "подогрев сиденья первый уровень"),
        )
        assertEquals(
            "主驾座椅加热1档",
            DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", memory, transcript = "seat heat level 1"),
        )
    }














}
