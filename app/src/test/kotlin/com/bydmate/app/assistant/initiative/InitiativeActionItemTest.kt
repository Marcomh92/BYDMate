package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.signals.CarSignalEvent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The hold observer the message queue follows "busy" with, and items the producer delivers. */
class InitiativeActionItemTest {

    private var holds = InitiativeHoldInputs()
    private var now = 1_000_000L
    private val handed = mutableListOf<String>()

    private val engine = InitiativeEngine(
        deliverer = object : InitiativeDeliverer {
            override suspend fun deliver(
                initiative: Initiative,
                trace: TurnTrace,
                options: InitiativeDeliveryOptions,
            ): InitiativeDeliveryResult {
                handed += initiative.id
                return InitiativeDeliveryResult(delivered = true)
            }

            override suspend fun showHeldCard(initiative: Initiative, trace: TurnTrace) = Unit
        },
        clock = { now },
        holdInputs = { holds },
    )

    private fun item(id: String) = Initiative(id = id, kind = InitiativeKind.MESSAGE_READING, text = "", action = {})

    @Test
    fun `the observer is sampled with the hold reason only while it wants to be`() = runTest {
        var isWanted = false
        val samples = mutableListOf<String?>()
        engine.setHoldObserver({ isWanted }, { samples += it?.wire })

        engine.tick()
        assertTrue(samples.isEmpty())

        isWanted = true
        engine.tick()
        holds = InitiativeHoldInputs(voiceSessionActive = true)
        engine.tick()
        holds = InitiativeHoldInputs()
        now += 500L
        engine.tick()
        now += 2_000L
        engine.tick()

        assertEquals(listOf(null, "voice_session", "voice_session", null), samples.toList())
    }

    @Test
    fun `an exception in the hold observer does not stop the engine`() = runTest {
        var samples = 0
        engine.setHoldObserver({ true }, {
            samples++
            error("observer failed")
        })
        engine.submit(item("read"))
        engine.tick()
        now += 500L
        engine.tick()

        assertEquals(listOf("read"), handed.toList())
        assertEquals(2, samples)
    }

    @Test
    fun `ignition off drops a waiting action item so that it never runs later`() = runTest {
        holds = InitiativeHoldInputs(callActive = true)
        engine.submit(item("read"))
        engine.tick()

        engine.onSignalEvent(CarSignalEvent.Off(now))
        holds = InitiativeHoldInputs()
        now += 60_000L

        assertNull(engine.tick())
        assertTrue(handed.isEmpty())
    }
}
