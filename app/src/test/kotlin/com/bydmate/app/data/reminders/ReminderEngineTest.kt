package com.bydmate.app.data.reminders

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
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
import com.bydmate.app.phonelink.LinkKeyStore
import com.bydmate.app.phonelink.LinkPairingStore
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
            every { markLate(any()) } returns true
        }

        val assistantEngine = mockk<AssistantEngine>(relaxed = true)

        /** The entity store of the live conversation; a test replaces it to model a new one. */
        var entities = EntityStore()
        val conversationStore: ConversationStore = mockk<ConversationStore> {
            val conversation = mockk<Conversation> {
                every { entityStore } answers { this@Harness.entities }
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
        val pairingStore = LinkPairingStore(
            FakeSharedPreferences(),
            mockk<LinkKeyStore>(relaxed = true),
        )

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
            pairingStore = pairingStore,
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
        verify(exactly = 1) {
            h.assistantEngine.recordSurfaceEvent(
                match { it.text.contains("delivered late") && it.origin == ContentOrigin.CAR },
            )
        }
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
            h.assistantEngine.recordSurfaceEvent(
                match { it.text.contains("delivered late") && it.origin == ContentOrigin.CAR },
            )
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
            h.assistantEngine.recordSurfaceEvent(
                match {
                    it.text.contains("fired (") && !it.text.contains("delivered late") &&
                        it.origin == ContentOrigin.CAR
                },
            )
        }
    }

    // D3: unpairing and pairing the same phone again must not detach (and later re-push) events.
    @Test
    fun `unpairing and pairing the same phone again keeps the phone event links`() = runTest {
        val h = Harness()
        h.pairingStore.storePairing(ByteArray(32), PHONE_A, "Invented phone", "00:11:22:33:44:55")
        val linked = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 + 3_600_000L,
                calendarEventId = "evt-same-phone",
                pendingOpKey = "op-same-phone",
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent()

        h.pairingStore.deletePairing()
        runCurrent()
        h.pairingStore.storePairing(ByteArray(32), PHONE_A, "Invented phone", "00:11:22:33:44:55")
        runCurrent()

        val kept = h.dao.stored(linked.id)!!
        assertEquals("evt-same-phone", kept.calendarEventId)
        assertFalse(kept.pendingCalendar)
        assertEquals("op-same-phone", kept.pendingOpKey)
    }

    // D3: another phone detaches, but nothing is written to it without the driver asking. The
    // previous phone is remembered across unpairing and an engine restart.
    @Test
    fun `pairing another phone detaches active time reminders and queues no push`() = runTest {
        val h = Harness()
        h.pairingStore.storePairing(ByteArray(32), PHONE_A, "Invented phone", "00:11:22:33:44:55")
        h.pairingStore.deletePairing()
        val active = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 + 3_600_000L,
                calendarEventId = "evt-old-phone",
                pendingOpKey = "op-old-phone",
            ),
        )
        val finished = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 + 3_600_000L,
                calendarEventId = "evt-finished",
                state = ReminderState.DONE,
            ),
        )
        val carOnly = h.dao.seed(reminderRow(kind = ReminderKind.CAR_START))
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        h.pairingStore.storePairing(ByteArray(32), PHONE_B, "Other phone", "66:77:88:99:AA:BB")
        runCurrent()
        h.linkStateFlow.value = LinkState.Connected(phoneName = "Other phone", capabilities = LinkCapabilities())
        runCurrent()

        val detached = h.dao.stored(active.id)!!
        assertNull(detached.calendarEventId)
        assertFalse("the row is car only until the driver edits it", detached.pendingCalendar)
        assertNull(detached.pendingOpKey)
        assertEquals("nothing is written to the new phone on its own", emptyList<String>(), h.createOpKeys)
        assertEquals(
            "a finished row keeps its history untouched",
            "evt-finished",
            h.dao.stored(finished.id)!!.calendarEventId,
        )
        assertEquals(ReminderState.ACTIVE.wire, h.dao.stored(carOnly.id)!!.state)
    }

    @Test
    fun `time reminder settle records the fired event with PHONE origin`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(kind = ReminderKind.TIME, atMs = T0, calendarEventId = "evt-phone-src"),
        )
        h.engine.start(backgroundScope)
        runCurrent() // let the collectors subscribe before the first publish/emit (replay = 0)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, h.submitted.size)
        assertTrue(h.dao.stored(row.id)!!.pendingDelivery)

        // The initiative leaves the queue; the settle pass records the firing. A time
        // reminder carries phone-calendar content, so the surface event is PHONE origin (D-9).
        h.pendingIds.clear()
        h.now = T0 + 2_000L
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(h.dao.stored(row.id)!!.pendingDelivery)
        verify(exactly = 1) {
            h.assistantEngine.recordSurfaceEvent(
                match {
                    it.text.contains("fired (") && !it.text.contains("delivered late") &&
                        it.origin == ContentOrigin.PHONE
                },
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
                location = com.bydmate.app.assistant.signals.CarLocation(
                    latitude = PLACE_LAT + 0.002,
                    longitude = PLACE_LON,
                    accuracyMeters = 10f,
                    atWallMs = T0,
                ),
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

    // D7: `calendar.event` answers with the next occurrence; counting COUNT from it would keep a
    // five-day series alive past its end. The phone moved the series from 09:00 to 10:00.
    @Test
    fun `phone refresh of a COUNT series keeps its start date and ends on time`() = runTest {
        val h = Harness()
        val rule = "FREQ=DAILY;COUNT=5" // 19, 20, 21, 22 and 23 December
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 - 2 * DAY_MS,
                rrule = rule,
                repeat = ReminderRepeat.DAILY,
                calendarEventId = "evt-9",
                lastFiredAt = T0 - DAY_MS + HOUR_MS,
                firedCount = 2,
            ),
        )
        h.eventResult = LinkResult.Ok(
            phoneEvent(title = "Invented series", beginMs = T0 + DAY_MS + HOUR_MS)
                .copy(recurring = true, rrule = rule),
        )
        h.engine.start(backgroundScope)
        runCurrent()

        h.linkStateFlow.value = LinkState.Connected(phoneName = "Invented phone", capabilities = LinkCapabilities())
        runCurrent()
        assertEquals(T0 - 2 * DAY_MS + HOUR_MS, h.dao.stored(row.id)!!.atMs)

        // 21, 22, 23 December at the new time are announced; 24 December is after the series.
        val submittedPerDay = (0..3).map { day ->
            h.now = T0 + day * DAY_MS + HOUR_MS
            advanceTimeBy(1_000L)
            runCurrent()
            h.submitted.size
        }
        assertEquals(listOf(1, 2, 3, 3), submittedPerDay)
    }

    // L4: a held reminder can outlive its conversation; the ref must be the live one.
    @Test
    fun `held reminder trigger names the ref of the conversation that is live at delivery`() = runTest {
        val h = Harness()
        h.dao.seed(reminderRow(kind = ReminderKind.CAR_START))
        h.engine.start(backgroundScope)
        runCurrent()
        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()
        val initiative = h.submitted.single()
        assertEquals("r1", initiative.triggerAttributes["ref"])

        // The conversation expired; in the new one r1 already names another reminder.
        h.entities = EntityStore()
        h.service.view(h.entities, reminderRow(id = 99L, text = "Other invented"), 1L)

        assertEquals("r2", initiative.triggerAttributes["ref"])
    }

    // M3: the neutral labels of appointment and contact places are not third-party content.
    @Test
    fun `arrive reminder at a neutral label is car content and at a named place third party`() = runTest {
        val expected = mapOf(
            "Appointment" to ContentOrigin.CAR,
            "Destination" to ContentOrigin.CAR,
            "Invented Practice" to ContentOrigin.THIRD_PARTY,
        )
        for ((label, origin) in expected) {
            val h = Harness()
            h.dao.seed(
                reminderRow(
                    kind = ReminderKind.ARRIVE, lat = PLACE_LAT, lon = PLACE_LON, label = label,
                    radiusM = 400, armed = true,
                ),
            )
            h.signals.setSignals(CarSignals(powered = true, driveReady = true, speedKmh = 10.0))
            h.engine.start(backgroundScope)
            runCurrent()
            h.ticksFlow.emit(
                CarSignalsTick(
                    data = fakeDiPars(speed = 10),
                    measuredAtElapsedMs = 0L,
                    receivedAtWallMs = T0,
                    location = com.bydmate.app.assistant.signals.CarLocation(
                        latitude = PLACE_LAT,
                        longitude = PLACE_LON,
                        accuracyMeters = 10f,
                        atWallMs = T0,
                    ),
                ),
            )
            runCurrent()

            val initiative = h.submitted.single()
            assertEquals(label, origin, initiative.origin)
            assertEquals(label, origin == ContentOrigin.THIRD_PARTY, initiative.untrustedBlocks.isNotEmpty())
        }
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
        const val DAY_MS = 86_400_000L
        const val HOUR_MS = 3_600_000L
        val PHONE_A = ByteArray(16) { 1 }
        val PHONE_B = ByteArray(16) { 2 }
    }
}
