package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.BriefingItem
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeWeatherPort
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.ports.AgendaOutcome
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.p13Settings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Second take-over round, F1: the briefing waits for leave times before judging its leave line. */
@OptIn(ExperimentalCoroutinesApi::class)
class BriefingSecondRoundTest {

    private val line = "Dentist at 09:30 is 24 minutes away. Navigate?"

    @Test
    fun `F1 the briefing composes only after the leave times are there`() = runTest {
        val leaveTimes = CompletableDeferred<Unit>()
        val readiness = object : PhoneDataReadiness {
            override val calendarUpdatedAtMs = MutableStateFlow<Long?>(P13_T0)
            override fun isPaired(): Boolean = true
            override fun requestRefresh() = Unit
            override suspend fun awaitLeaveTimes(timeoutMs: Long) = leaveTimes.await()
        }
        val settings = p13Settings().apply {
            setLinkUseCalendar(true)
            setProactiveLeave(true)
            setProactiveBriefing(ProactiveBriefing.EVERY_DRIVE)
            setProactiveBriefingItems(setOf(BriefingItem.AGENDA))
        }
        val signals = FakeCarSignals(CarSignals(atWallMs = P13_T0, powered = true, driveReady = true))
        val submitted = mutableListOf<Initiative>()
        val composer = BriefingComposer(
            settings = settings,
            signals = signals,
            conversations = RunnerFixture(tools = realTools(FakePorts())).store,
            sources = BriefingSources(
                weather = FakeWeatherPort(),
                agenda = BriefingAgendaSource { _, _, _ -> AgendaOutcome.Events(emptyList(), 0, emptySet()) },
                reminders = BriefingRemindersSource { _, _, _ -> emptyList() },
                unread = UnreadThreadsSource { emptyList() },
                route = BriefingRoute(BriefingRouteDistance { _, _ -> null }, BriefingRangeCheck { null }),
            ),
            submit = { submitted += it; true },
            options = BriefingOptions(clock = { P13_T0 }, zone = { P13_ZONE }),
            phoneData = readiness,
        )
        composer.setLeaveStartSource(object : BriefingLeaveStartSource {
            override suspend fun contribution(
                nowMs: Long,
                entities: com.bydmate.app.assistant.entities.EntityStore,
            ) = BriefingLeaveStart(triggerLine = "leave: soon", spoken = line).takeIf { leaveTimes.isCompleted }

            override fun onBriefingPending(startAtMs: Long) = Unit
            override fun onBriefingSettled(startAtMs: Long, accepted: Boolean) = Unit
        })

        composer.start(backgroundScope)
        runCurrent()
        signals.publish(CarSignalEvent.Start(P13_T0, firstDriveOfDay = true))
        runCurrent()
        assertTrue("travel times still being computed", submitted.isEmpty())

        leaveTimes.complete(Unit)
        runCurrent()

        val text = submitted.single().text
        assertTrue(text, text.contains(line))
    }

    private fun readiness(rebuilt: MutableStateFlow<Long?>, ready: MutableStateFlow<Long?>): PhoneDataReadiness {
        val service = mockk<CalendarService> {
            every { rebuiltFromMs } returns rebuilt
            every { leaveTimesReadyFromMs } returns ready
        }
        return CalendarPhoneDataReadiness(mockk(), service, mockk())
    }

    @Test
    fun `F1 readiness waits for the leave times of the current calendar data`() = runTest {
        val rebuilt = MutableStateFlow<Long?>(200L)
        val ready = MutableStateFlow<Long?>(100L)
        val job = launch { readiness(rebuilt, ready).awaitLeaveTimes(20_000L) }

        advanceTimeBy(5_000L)
        assertFalse("leave times of older data do not count", job.isCompleted)

        ready.value = 200L
        runCurrent()
        assertTrue(job.isCompleted)
    }

    @Test
    fun `F1 readiness does not wait without calendar data and gives up at the timeout`() = runTest {
        val none = launch { readiness(MutableStateFlow(null), MutableStateFlow(null)).awaitLeaveTimes(20_000L) }
        val never = launch { readiness(MutableStateFlow(200L), MutableStateFlow(null)).awaitLeaveTimes(20_000L) }
        runCurrent()
        assertTrue(none.isCompleted)

        advanceTimeBy(19_000L)
        assertEquals(false, never.isCompleted)
        advanceTimeBy(2_000L)
        assertTrue(never.isCompleted)
    }
}
