package com.bydmate.app.data.reminders

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.Conversation
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.fakeDiPars
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneEventRef
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneSelfStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.ZoneId
import javax.inject.Provider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ReminderEngine` (P10-T1): never-dropped delivery (a fired row stays `pendingDelivery` while
 * its initiative is queued, is marked late at ignition off, and is announced late at the next
 * start), car-start and place triggers over feed ticks, time reminders due now, missed at the
 * next start and skipped when the phone already reminded, the time index cache, and the phone
 * store-and-forward push with a stable `op_key` plus the restore verification of linked rows.
 *
 * Local doubles only where the engine's seams require them (gateway, initiative engine,
 * conversation store, card factory, navigation store, feed); the repository, service, settings
 * and signals are the real classes over the in-memory [FakeReminderDao] and `FakeCarSignals`.
 *
 * Logic verified: `ReminderEngine` start collectors, ignition-off late marking and park firing,
 * and the `ReminderRepository` time index.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReminderEngineTest {

    private class Harness {
        val zone: ZoneId = ZoneId.of("Europe/Amsterdam")
        var now: Long = ReminderEngineTest.T0
        var connected = false

        val dao = FakeReminderDao()
        val repository = ReminderRepository(dao)
        val settings = AssistantSettings(FakeSharedPreferences())

        val ticksFlow = MutableSharedFlow<CarSignalsTick>(extraBufferCapacity = 64)
        var latestLocation: com.bydmate.app.assistant.signals.CarLocation? = null

        val feed: CarSignalsFeed = mockk {
            every { ticks } returns this@Harness.ticksFlow
            every { latestLocation() } answers { this@Harness.latestLocation }
        }
        val signals = FakeCarSignals(CarSignals(powered = true, driveReady = true))

        val linkStateFlow = MutableStateFlow<LinkState>(LinkState.Disconnected)
        val createOpKeys = mutableListOf<String>()
        var createResult: LinkResult<PhoneEventRef> = LinkResult.Ok(PhoneEventRef("evt-created"))
        var eventResult: LinkResult<PhoneEvent> = LinkResult.Err(LinkFailure(LinkStatus.NOT_FOUND))

        val gateway: ReminderCalendarGateway = mockk {
            every { linkState } returns this@Harness.linkStateFlow
            every { phoneZone() } returns this@Harness.zone
            every { nowMs() } answers { this@Harness.now }
            every { isConnected() } answers { this@Harness.connected }
            coEvery { resolveCalendarId() } returns CalendarChoice.Selected("cal-1")
            every { draft(any(), any(), any(), any()) } answers {
                PhoneEventDraft(
                    calendarId = "cal-1",
                    title = firstArg<String>(),
                    beginMs = secondArg(),
                    endMs = secondArg(),
                    tz = "Europe/Amsterdam",
                    rrule = thirdArg(),
                    alertMin = 0,
                    availability = PhoneAvailability.FREE,
                    kind = PhoneItemKind.REMINDER,
                )
            }
            coEvery { create(any(), any()) } answers {
                createOpKeys += firstArg<String>()
                createResult
            }
            coEvery { event(any()) } answers { eventResult }
        }

        val submitted = mutableListOf<Initiative>()
        var pendingIds = mutableSetOf<String>()
        val initiatives: InitiativeEngine = mockk {
            every { submit(any()) } answers {
                val initiative = firstArg<Initiative>()
                submitted += initiative
                pendingIds += initiative.id
                true
            }
            every { pendingSnapshot() } answers { submitted.filter { it.id in pendingIds } }
        }

        val assistantEngine = mockk<AssistantEngine>(relaxed = true)
        val conversationStore: ConversationStore = mockk<ConversationStore> {
            val conversation = mockk<Conversation> {
                every { entityStore } returns EntityStore()
            }
            every { acquire(any<Long>(), any<Boolean>()) } returns conversation
        }
        // The engine calls acquire(markActivity = false) and relies on the `now = clock()`
        // default; on a mock that default is evaluated against the (unset) clock field
        // before dispatch, so initialize the field.
        val clockField = ConversationStore::class.java.getDeclaredField("clock")
        val clockFn: () -> Long = { now }

        init {
            clockField.isAccessible = true
            clockField.set(conversationStore, clockFn)
        }
        val cardFactory: EntityCardFactory = mockk {
            every { reminderCard(any(), any(), any()) } returns mockk<EntityCard>(relaxed = true)
        }
        val navStore: NavigationStateStore = mockk {
            every { current() } returns null
        }

        val provider = Provider<AssistantEngine> { assistantEngine }
        val service = ReminderService(
            repository = repository,
            refs = ReminderRefs(),
            gateway = gateway,
            settings = settings,
            feed = feed,
            signals = signals,
            engine = provider,
            clock = { now },
        )
        val engine = ReminderEngine(
            feed = feed,
            signals = signals,
            repository = repository,
            service = service,
            gateway = gateway,
            initiativeEngine = initiatives,
            conversationStore = conversationStore,
            engine = provider,
            settings = settings,
            cardFactory = cardFactory,
            navStore = navStore,
            clock = { now },
        )
    }

    private fun phoneEvent(title: String, beginMs: Long) = PhoneEvent(
        eventId = "evt-9",
        calendarId = "cal-1",
        title = title,
        beginMs = beginMs,
        endMs = beginMs + 60_000L,
        allDay = false,
        online = false,
        status = PhoneEventStatus.CONFIRMED,
        selfStatus = PhoneSelfStatus.ORGANIZER,
        attendees = emptyList(),
        attendeeCount = 0,
        recurring = false,
        availability = PhoneAvailability.FREE,
        kind = PhoneItemKind.REMINDER,
        hasNotes = false,
    )

    @Test
    fun `car start fires once and stays pending delivery while the initiative is queued`() = runTest {
        val h = Harness()
        val row = h.dao.seed(reminderRow(kind = ReminderKind.CAR_START))
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()

        val fired = h.dao.stored(row.id)!!
        assertEquals(ReminderState.DONE.wire, fired.state)
        assertTrue(fired.pendingDelivery)
        assertEquals(1, fired.firedCount)
        assertEquals(T0, fired.lastFiredAt)
        assertEquals(1, h.submitted.size)

        // A second start never re-fires a done once reminder.
        h.signals.publish(CarSignalEvent.Start(atMs = T0 + 3_600_000L, firstDriveOfDay = false))
        runCurrent()
        assertEquals(1, h.submitted.size)
    }

    @Test
    fun `undelivered reminder is announced late at the next start and settles after delivery`() = runTest {
        val h = Harness()
        // The state a process death leaves behind: fired, done, still pending delivery.
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.CAR_START,
                state = ReminderState.DONE,
                pendingDelivery = true,
                firedCount = 1,
                lastFiredAt = T0 - 86_400_000L,
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()

        assertEquals(1, h.submitted.size)
        assertTrue(h.dao.stored(row.id)!!.pendingDelivery)

        // The initiative leaves the queue; the one-second pass settles the row and records the
        // late delivery; nothing is submitted again for the settled row.
        h.pendingIds.clear()
        h.now = T0 + 1_000L
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(h.dao.stored(row.id)!!.pendingDelivery)
        verify(exactly = 1) { h.assistantEngine.recordEvent(any(), any()) }
        assertEquals(1, h.submitted.size)
    }

    @Test
    fun `ignition off marks a still-queued fired reminder late so settle records delivered late`() = runTest {
        val h = Harness()
        val row = h.dao.seed(reminderRow(kind = ReminderKind.CAR_START))
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()
        assertEquals(1, h.submitted.size)
        assertTrue(h.dao.stored(row.id)!!.pendingDelivery)

        // The car switches off before the initiative is spoken: the in-flight entry is
        // still in the initiative queue, so ignition off flags it late.
        h.signals.publish(CarSignalEvent.Off(atMs = T0 + 60_000L))
        runCurrent()
        assertTrue(h.dao.stored(row.id)!!.pendingDelivery)

        // Once the queue drains, the settle pass records the late delivery, not a plain firing.
        h.pendingIds.clear()
        h.now = T0 + 61_000L
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(h.dao.stored(row.id)!!.pendingDelivery)
        verify(exactly = 1) {
            h.assistantEngine.recordEvent(match { it.contains("delivered late") }, any())
        }
    }

    @Test
    fun `ignition off does not mark an already-delivered reminder late`() = runTest {
        val h = Harness()
        val row = h.dao.seed(reminderRow(kind = ReminderKind.CAR_START))
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()
        assertEquals(1, h.submitted.size)

        // The initiative already left the queue before ignition off: no late flag.
        h.pendingIds.clear()
        h.signals.publish(CarSignalEvent.Off(atMs = T0 + 60_000L))
        runCurrent()

        h.now = T0 + 61_000L
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(h.dao.stored(row.id)!!.pendingDelivery)
        verify(exactly = 1) {
            h.assistantEngine.recordEvent(
                match { it.contains("fired (") && !it.contains("delivered late") },
                any(),
            )
        }
    }

    @Test
    fun `park reminder fires through the engine on ignition off`() = runTest {
        val h = Harness()
        val row = h.dao.seed(reminderRow(kind = ReminderKind.PARK))
        // Two minutes of driving, then gear P: ignition off in P fires the park rows.
        h.signals.setSignals(
            CarSignals(powered = true, driveReady = true, gear = 1, driveMillis = 120_000L),
        )
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        // One one-second pass records gear P in the park detector without firing yet
        // (the 60 s held cause has not elapsed and the belt rule is off by default).
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(ReminderState.ACTIVE.wire, h.dao.stored(row.id)!!.state)
        assertEquals(0, h.submitted.size)

        h.signals.publish(CarSignalEvent.Off(atMs = T0 + 1_000L))
        runCurrent()

        val fired = h.dao.stored(row.id)!!
        assertEquals(ReminderState.DONE.wire, fired.state)
        assertTrue(fired.pendingDelivery)
        assertEquals(1, fired.firedCount)
        assertEquals(1, h.submitted.size)
    }

    @Test
    fun `arrival tick inside the radius at slow speed fires the arrive reminder`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.ARRIVE,
                lat = PLACE_LAT,
                lon = PLACE_LON,
                label = "home",
                radiusM = 400,
                armed = true,
            ),
        )
        h.signals.setSignals(CarSignals(powered = true, driveReady = true, speedKmh = 10.0))
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        // About 222 m north of the place: inside the 400 m arrival radius, crawling.
        h.ticksFlow.emit(
            CarSignalsTick(
                data = fakeDiPars(speed = 10),
                measuredAtElapsedMs = 0L,
                receivedAtWallMs = T0,
                location = com.bydmate.app.assistant.signals.CarLocation(PLACE_LAT + 0.002, PLACE_LON),
            ),
        )
        runCurrent()

        val fired = h.dao.stored(row.id)!!
        assertEquals(ReminderState.DONE.wire, fired.state)
        assertEquals(1, h.submitted.size)
    }

    @Test
    fun `odometer tick at the reading fires and turns the row done`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(kind = ReminderKind.ODOMETER, value = 100, armed = true),
        )
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.ticksFlow.emit(
            CarSignalsTick(
                data = fakeDiPars(mileage = 100.0),
                measuredAtElapsedMs = 0L,
                receivedAtWallMs = T0,
            ),
        )
        runCurrent()

        assertEquals(ReminderState.DONE.wire, h.dao.stored(row.id)!!.state)
        assertEquals(1, h.submitted.size)
    }

    @Test
    fun `time reminder due now with the car on fires in the car`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(kind = ReminderKind.TIME, atMs = T0, calendarEventId = "evt-1"),
        )
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        advanceTimeBy(1_000L)
        runCurrent()

        val fired = h.dao.stored(row.id)!!
        assertEquals(ReminderState.DONE.wire, fired.state)
        assertEquals(T0, fired.lastFiredAt)
        assertTrue(fired.pendingDelivery)
        assertEquals(1, h.submitted.size)
    }

    @Test
    fun `missed car-only time reminder is announced late at the next start`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 - 3_600_000L,
                pendingCalendar = true,
                pendingOpKey = "op-car-only",
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()

        val missed = h.dao.stored(row.id)!!
        assertEquals(ReminderState.DONE.wire, missed.state)
        assertEquals(T0 - 3_600_000L, missed.lastFiredAt)
        assertTrue(missed.pendingDelivery)
        assertEquals(1, missed.firedCount)
        assertEquals(1, h.submitted.size)
    }

    @Test
    fun `linked time reminder missed while the car is off is skipped without a car announcement`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(kind = ReminderKind.TIME, atMs = T0 - 300_000L, calendarEventId = "evt-2"),
        )
        h.signals.setSignals(CarSignals(powered = false, driveReady = false))
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        advanceTimeBy(1_000L)
        runCurrent()

        val skipped = h.dao.stored(row.id)!!
        assertEquals(ReminderState.DONE.wire, skipped.state)
        assertEquals(T0 - 300_000L, skipped.lastFiredAt)
        assertEquals(0, skipped.firedCount)
        assertFalse(skipped.pendingDelivery)
        assertEquals(0, h.submitted.size)
    }

    @Test
    fun `store and forward pushes the pending row with its stored op key and links it`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 + 7_200_000L,
                pendingCalendar = true,
                pendingOpKey = "op-fixed-1",
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.linkStateFlow.value = LinkState.Connected(phoneName = "Invented phone", capabilities = LinkCapabilities())
        runCurrent()

        assertEquals(listOf("op-fixed-1"), h.createOpKeys)
        val pushed = h.dao.stored(row.id)!!
        assertEquals("evt-created", pushed.calendarEventId)
        assertFalse(pushed.pendingCalendar)
    }

    @Test
    fun `store and forward retries with the same op key after a phone-unavailable failure`() = runTest {
        val h = Harness()
        h.createResult = LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 + 7_200_000L,
                pendingCalendar = true,
                pendingOpKey = "op-fixed-2",
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.linkStateFlow.value = LinkState.Connected(phoneName = "Invented phone", capabilities = LinkCapabilities())
        runCurrent()
        assertTrue(h.dao.stored(row.id)!!.pendingCalendar)
        assertNull(h.dao.stored(row.id)!!.calendarEventId)

        h.createResult = LinkResult.Ok(PhoneEventRef("evt-retry"))
        h.linkStateFlow.value = LinkState.Disconnected
        runCurrent()
        h.linkStateFlow.value = LinkState.Connected(phoneName = "Invented phone", capabilities = LinkCapabilities())
        runCurrent()

        assertEquals(listOf("op-fixed-2", "op-fixed-2"), h.createOpKeys)
        assertEquals("evt-retry", h.dao.stored(row.id)!!.calendarEventId)
    }

    @Test
    fun `connect verification drops a restored row whose phone event is gone`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 + 7_200_000L,
                calendarEventId = "evt-gone",
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.linkStateFlow.value = LinkState.Connected(phoneName = "Invented phone", capabilities = LinkCapabilities())
        runCurrent()

        assertNull(h.dao.stored(row.id))
        assertEquals(0, h.dao.count())
        // A verified-away row is dropped, never re-pushed.
        assertEquals(emptyList<String>(), h.createOpKeys)
    }

    @Test
    fun `connect verification refreshes a restored row from the phone event`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                text = "Old title",
                atMs = T0 + 7_200_000L,
                calendarEventId = "evt-9",
            ),
        )
        h.eventResult = LinkResult.Ok(phoneEvent(title = "New title", beginMs = T0 + 9_000_000L))
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.linkStateFlow.value = LinkState.Connected(phoneName = "Invented phone", capabilities = LinkCapabilities())
        runCurrent()

        val refreshed = h.dao.stored(row.id)!!
        assertEquals("New title", refreshed.text)
        assertEquals(T0 + 9_000_000L, refreshed.atMs)
        assertEquals("once", refreshed.repeat)
    }

    @Test
    fun `time index caches active rows until a mutating lock block runs`() = runTest {
        val h = Harness()
        h.dao.seed(reminderRow(kind = ReminderKind.TIME, atMs = T0, calendarEventId = "evt-1"))

        assertEquals(1, h.repository.activeTimeIndexed().size)
        assertEquals(1, h.repository.activeTimeIndexed().size)
        assertEquals(1, h.dao.activeTimeLoads)

        h.repository.locked { table -> table.insert(reminderRow(kind = ReminderKind.TIME, atMs = T0)) }
        assertEquals(2, h.repository.activeTimeIndexed().size)
        assertEquals(2, h.dao.activeTimeLoads)
    }

    private companion object {
        /** Monday 2026-12-21 09:00 Europe/Amsterdam. */
        val T0: Long = java.time.ZonedDateTime.of(
            2026, 12, 21, 9, 0, 0, 0, ZoneId.of("Europe/Amsterdam"),
        ).toInstant().toEpochMilli()

        const val PLACE_LAT = 52.09
        const val PLACE_LON = 5.12
    }
}
