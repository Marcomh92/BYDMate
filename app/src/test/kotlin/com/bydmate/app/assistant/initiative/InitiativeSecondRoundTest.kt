package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.testkit.FakeCarSignals
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Second take-over round of [InitiativeEngine]: F2 (time-critical items skip the gap, a producer
 * learns of an item dropped unspoken) and L-a (break and weather outlive a long gap).
 */
class InitiativeSecondRoundTest {

    private class Harness(gapMs: Long = 10 * 60_000L) {
        var now = 1_000_000L
        var holds = InitiativeHoldInputs()
        var enabled = true
        var maxPerDrive = 10
        var result = InitiativeDeliveryResult(delivered = true)
        val releases = mutableListOf<String>()
        val signals = FakeCarSignals().apply { powered(now) }
        private val deliverer = object : InitiativeDeliverer {
            override suspend fun deliver(
                initiative: Initiative,
                trace: TurnTrace,
                options: InitiativeDeliveryOptions,
            ) = result

            override suspend fun showHeldCard(initiative: Initiative, trace: TurnTrace) = Unit
        }
        val engine = InitiativeEngine(
            deliverer = deliverer,
            clock = { now },
            maxPerDrive = { maxPerDrive },
            gapMs = { gapMs },
            featureEnabled = { enabled },
            holdInputs = { holds },
            signals = signals,
        )

        @Suppress("LongParameterList") // test factory
        fun item(
            id: String,
            kind: InitiativeKind = InitiativeKind.LEAVE_TIME,
            isTimeCritical: Boolean = false,
            isStillValid: (() -> Boolean)? = null,
        ) = Initiative(
            id = id,
            kind = kind,
            text = "text-$id",
            isTimeCritical = isTimeCritical,
            isStillValid = isStillValid,
            onDropped = { releases += id },
        )
    }

    @Test
    fun `F2 a time-critical item is delivered inside the gap and another one waits`() = runTest {
        val h = Harness()
        h.engine.submit(h.item("first", InitiativeKind.BREAK))
        h.engine.tick()

        h.engine.submit(h.item("ordinary"))
        assertNull(h.engine.tick())
        h.engine.submit(h.item("urgent", InitiativeKind.RUNNING_LATE, isTimeCritical = true))

        assertEquals("urgent", h.engine.tick()?.id)
    }

    @Test
    fun `F2 the producer is told when an item expires goes stale or meets car off`() = runTest {
        val h = Harness()
        h.holds = InitiativeHoldInputs(callActive = true)
        h.engine.submit(h.item("expired"))
        h.engine.tick()
        h.now += 6 * 60_000L
        h.engine.tick()

        var valid = true
        h.engine.submit(h.item("stale", isStillValid = { valid }))
        valid = false
        h.engine.revalidate()

        h.engine.submit(h.item("car_off"))
        h.engine.onSignalEvent(CarSignalEvent.Off(h.now))

        assertEquals(listOf("expired", "stale", "car_off"), h.releases)
    }

    @Test
    fun `F2 the producer is told when delivery skips the item`() = runTest {
        val h = Harness()
        h.result = InitiativeDeliveryResult(delivered = true, skippedReason = "invented_skip")
        h.engine.submit(h.item("skipped"))

        h.engine.tick()

        assertEquals(listOf("skipped"), h.releases)
    }

    @Test
    fun `F2 an item the engine gives up on for good is not released`() = runTest {
        val h = Harness()
        h.result = InitiativeDeliveryResult(delivered = false)
        h.engine.submit(h.item("failed"))
        repeat(InitiativeEngine.MAX_DELIVERY_ATTEMPTS) {
            h.engine.tick()
            h.now += 60_000L
        }

        h.engine.submit(h.item("cancelled"))
        h.engine.cancel("cancelled")
        h.engine.submit(h.item("off"))
        h.enabled = false
        h.engine.tick()

        assertEquals(emptyList<InitiativeDecision>(), h.engine.pendingSnapshot())
        assertEquals(emptyList<String>(), h.releases)
    }

    @Test
    fun `L-a break and destination weather outlive a thirty minute gap`() = runTest {
        for (kind in listOf(InitiativeKind.BREAK, InitiativeKind.DESTINATION_WEATHER)) {
            val h = Harness(gapMs = 30 * 60_000L)
            h.engine.submit(h.item("first", InitiativeKind.LEAVE_TIME))
            h.engine.tick()
            h.engine.submit(h.item("held", kind))

            h.now += 29 * 60_000L
            assertNull("$kind inside the gap", h.engine.tick())
            h.now += 60_000L

            assertEquals("$kind after the gap", "held", h.engine.tick()?.id)
        }
    }
}
