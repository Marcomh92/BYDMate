package com.bydmate.app.data.reminders

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.reminders.ReminderTool
import com.bydmate.app.assistant.cards.CardAction
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.cards.ReminderAction
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.Conversation
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.signals.NavSignals
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.fakeDiPars
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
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
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import java.time.ZoneId
import javax.inject.Provider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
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
 * Named readiness cases REM-01, REM-03..REM-12, REM-14, REM-15 (plan W-12): park firing before
 * power-off / earlier-reminder fallback, pending rows never purged, card row-id taps after the
 * conversation expired, GPS fix quality gating, route-target gating, queue cancellation on
 * complete/postpone/cancel/delete, snooze surviving car-off on one clock, weekly missed daily
 * announced once, finished rows not refreshed by phone checks, the phone check outside the
 * one-second loop, INTERVAL/COUNT/UNTIL honoured by the engine, finished car-only rows not
 * pushed, and leave-at-start applied to the first good fix.
 *
 * Logic verified: real [ReminderEngine] + [ReminderService] + [ReminderRepository] over
 * [FakeReminderDao], with the gateway, initiative engine, conversation store, card factory,
 * navigation store and feed stubbed at the production seams.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // one class per readiness unit, sharing its harness
class ReminderReadinessW12Test {

    private class Harness {
        val zone: ZoneId = ZoneId.of("Europe/Amsterdam")
        var now: Long = T0
        var connected = false

        val dao = FakeReminderDao()
        val repository = ReminderRepository(dao)
        val settings = AssistantSettings(FakeSharedPreferences()).apply {
            setVoiceLanguage(VoiceLanguage.EN)
        }

        val ticksFlow = MutableSharedFlow<CarSignalsTick>(extraBufferCapacity = 64)
        var latestLocation: CarLocation? = null

        val feed: CarSignalsFeed = mockk {
            io.mockk.every { ticks } returns this@Harness.ticksFlow
            io.mockk.every { latestLocation() } answers { this@Harness.latestLocation }
        }
        val signals = FakeCarSignals(CarSignals(powered = true, driveReady = true))

        val linkStateFlow = MutableStateFlow<LinkState>(LinkState.Disconnected)
        val createOpKeys = mutableListOf<String>()
        var createResult: LinkResult<PhoneEventRef> = LinkResult.Ok(PhoneEventRef("evt-created"))
        var eventResult: LinkResult<PhoneEvent> = LinkResult.Err(LinkFailure(LinkStatus.NOT_FOUND))
        var eventDelayMs = 0L
        var eventCalls = 0
        var eventCompleted = false

        val gateway: ReminderCalendarGateway = mockk {
            io.mockk.every { linkState } returns this@Harness.linkStateFlow
            io.mockk.every { phoneZone() } returns this@Harness.zone
            io.mockk.every { nowMs() } answers { this@Harness.now }
            io.mockk.every { isConnected() } answers { this@Harness.connected }
            coEvery { resolveCalendarId() } returns CalendarChoice.Selected("cal-1")
            io.mockk.every { draft(any(), any(), any(), any()) } answers {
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
            coEvery { delete(any(), any()) } returns LinkResult.Ok(Unit)
            coEvery { event(any()) } coAnswers {
                eventCalls += 1
                if (eventDelayMs > 0L) delay(eventDelayMs)
                eventCompleted = true
                eventResult
            }
        }

        val submitted = mutableListOf<Initiative>()
        var pendingIds = mutableSetOf<String>()
        val lateIds = mutableListOf<String>()
        val cancelCalls = mutableListOf<Pair<String, String>>()
        val cancelByKeyCalls = mutableListOf<Pair<String, String>>()
        val initiatives: InitiativeEngine = mockk {
            io.mockk.every { submit(any()) } answers {
                val initiative = firstArg<Initiative>()
                submitted += initiative
                pendingIds += initiative.id
                true
            }
            io.mockk.every { pendingSnapshot() } answers { submitted.filter { it.id in pendingIds } }
            io.mockk.every { markLate(any()) } answers {
                lateIds += firstArg<String>()
                true
            }
            io.mockk.every { cancel(any(), any()) } answers {
                cancelCalls += firstArg<String>() to secondArg<String>()
                true
            }
            io.mockk.every { cancelByKey(any(), any()) } answers {
                cancelByKeyCalls += firstArg<String>() to secondArg<String>()
                true
            }
        }

        val assistantEngine = mockk<AssistantEngine>(relaxed = true)
        val conversationStore: ConversationStore = mockk<ConversationStore> {
            val conversation = mockk<Conversation> {
                io.mockk.every { entityStore } returns EntityStore()
            }
            io.mockk.every { acquire(any<Long>(), any<Boolean>()) } returns conversation
        }
        val clockField = ConversationStore::class.java.getDeclaredField("clock")
        val clockFn: () -> Long = { now }

        init {
            clockField.isAccessible = true
            clockField.set(conversationStore, clockFn)
        }

        var route: NavigationStateStore.Route? = null
        val cardFactory: EntityCardFactory = mockk {
            io.mockk.every { reminderCard(any(), any(), any()) } answers {
                val entity = secondArg<Entity.Reminder>()
                EntityCard(
                    id = firstArg<String>(),
                    subject = EntityCardSubject.REMINDER,
                    ref = entity.ref,
                    title = "Reminder",
                    primaryLine = entity.text,
                    buttons = listOf(
                        EntityCardButton("Done", CardAction.Reminder(entity.ref, ReminderAction.DONE), primary = true),
                        EntityCardButton("Later", CardAction.Reminder(entity.ref, ReminderAction.LATER)),
                    ),
                )
            }
        }
        val navStore: NavigationStateStore = mockk {
            io.mockk.every { current() } answers { this@Harness.route }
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

        fun tick(location: CarLocation?, atMs: Long, nav: NavSignals = NavSignals()) {
            latestLocation = location
            ticksFlow.tryEmit(
                CarSignalsTick(
                    data = fakeDiPars(speed = 10),
                    measuredAtElapsedMs = 0L,
                    receivedAtWallMs = atMs,
                    location = location,
                    nav = nav,
                ),
            )
        }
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

    private fun goodFix(lat: Double, lon: Double, atWallMs: Long) =
        CarLocation(lat, lon, accuracyMeters = 10f, atWallMs = atWallMs)

    // REM-01: drive, P, READY off while still powered -> spoken before the later power-off.
    @Test
    fun `REM-01 park reminder fires on READY-off in P before power-off and not again at off`() = runTest {
        val h = Harness()
        val row = h.dao.seed(reminderRow(kind = ReminderKind.PARK, text = "Take the charger"))
        h.signals.setSignals(
            CarSignals(powered = true, driveReady = true, gear = 2, driveMillis = 120_000L),
        )
        h.engine.start(backgroundScope)
        runCurrent()

        advanceTimeBy(1_000L) // driving recorded
        runCurrent()
        assertEquals(0, h.submitted.size)

        h.signals.setSignals(
            CarSignals(powered = true, driveReady = true, gear = 1, driveMillis = 120_000L),
        )
        advanceTimeBy(1_000L) // P recorded, still ready: no cause yet
        runCurrent()
        assertEquals(0, h.submitted.size)

        h.signals.setSignals(
            CarSignals(powered = true, driveReady = false, gear = 1, driveMillis = 120_000L),
        )
        advanceTimeBy(1_000L) // READY drops in P while powered: park cause fires now
        runCurrent()

        assertEquals(1, h.submitted.size)
        assertEquals(
            PhraseCatalog().reminder(VoiceLanguage.EN, "Take the charger"),
            h.submitted.single().text,
        )
        assertTrue(h.dao.stored(row.id)!!.pendingDelivery)
        assertTrue("may speak while the power goes off", h.submitted.single().belongsToParking)

        // Power-off 10 s later must not fire or submit a second time.
        h.signals.publish(CarSignalEvent.Off(atMs = T0 + 10_000L))
        runCurrent()
        assertEquals(1, h.submitted.size)
        assertEquals(1, h.dao.stored(row.id)!!.firedCount)
    }

    // REM-01: speech impossible at power-off -> kept and introduced as earlier at next start/off.
    @Test
    fun `REM-01 park reminder fired at ignition off is submitted as earlier reminder`() = runTest {
        val h = Harness()
        val row = h.dao.seed(reminderRow(kind = ReminderKind.PARK, text = "Lock the car"))
        h.signals.setSignals(
            CarSignals(powered = true, driveReady = true, gear = 1, driveMillis = 120_000L),
        )
        h.engine.start(backgroundScope)
        runCurrent()
        advanceTimeBy(1_000L) // gear P recorded while ready
        runCurrent()
        assertEquals(0, h.submitted.size)

        h.signals.publish(CarSignalEvent.Off(atMs = T0 + 10_000L))
        runCurrent()

        assertEquals(1, h.submitted.size)
        assertEquals(
            PhraseCatalog().earlierReminder(VoiceLanguage.EN, "Lock the car"),
            h.submitted.single().text,
        )
        assertTrue(h.dao.stored(row.id)!!.pendingDelivery)
        assertFalse("an earlier reminder waits for the next start", h.submitted.single().belongsToParking)
    }

    // REM-03: pending delivery rows are never purged, however old.
    @Test
    fun `REM-03 purge keeps an 8 day old pending row but removes a settled finished row`() = runTest {
        val h = Harness()
        val pending = h.dao.seed(
            reminderRow(
                kind = ReminderKind.CAR_START,
                state = ReminderState.DONE,
                pendingDelivery = true,
                firedCount = 1,
                updatedAt = T0 - 8 * DAY_MS,
            ),
        )
        val settled = h.dao.seed(
            reminderRow(
                kind = ReminderKind.CAR_START,
                state = ReminderState.DONE,
                pendingDelivery = false,
                firedCount = 1,
                updatedAt = T0 - 8 * DAY_MS,
            ),
        )

        h.repository.purgeFinishedBefore(T0 - 7 * DAY_MS)

        assertTrue(h.dao.stored(pending.id) != null)
        assertNull(h.dao.stored(settled.id))
    }

    // REM-03: the 8 day old pending row is still announced at the next start.
    @Test
    fun `REM-03 pending reminder 8 days old is still announced at next start`() = runTest {
        val h = Harness()
        h.dao.seed(
            reminderRow(
                text = "Old invented reminder",
                kind = ReminderKind.CAR_START,
                state = ReminderState.DONE,
                pendingDelivery = true,
                firedCount = 1,
                lastFiredAt = T0 - 8 * DAY_MS,
                updatedAt = T0 - 8 * DAY_MS,
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent()

        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()

        assertEquals(1, h.submitted.size)
        assertEquals(
            PhraseCatalog().earlierReminder(VoiceLanguage.EN, "Old invented reminder"),
            h.submitted.single().text,
        )
    }

    // REM-04: card buttons carry the row id; after the conversation expired and its ref now
    // maps to a second reminder, tapping Done still changes only the fired row.
    @Test
    fun `REM-04 expired conversation tap changes only the row the card was fired for`() = runTest {
        val h = Harness()
        val rowA = h.dao.seed(reminderRow(text = "First invented", kind = ReminderKind.CAR_START))
        val rowB = h.dao.seed(reminderRow(text = "Second invented", kind = ReminderKind.CAR_START))
        h.engine.start(backgroundScope)
        runCurrent()

        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()
        // Both rows qualify at start; the card for the first fired row is the tap target.
        val card = h.submitted.mapNotNull { it.card as? EntityCard }.first()
        val doneButton = card.buttons.single { (it.action as? CardAction.Reminder)?.action == ReminderAction.DONE }
        val firedAction = doneButton.action as CardAction.Reminder
        assertEquals(rowA.id, firedAction.rowId)
        assertTrue(firedAction.argumentsJson.contains("\"row_id\":${rowA.id}"))

        // Simulate the expired conversation: a fresh store where the same ref belongs to rowB.
        val freshStore = EntityStore()
        h.service.view(freshStore, h.dao.stored(rowB.id)!!, 99L)
        // Undo the firings the start just caused so only the tap's effect is measured.
        h.dao.seed(h.dao.stored(rowA.id)!!.copy(state = ReminderState.ACTIVE.wire, pendingDelivery = true, firedCount = 1))
        h.dao.seed(h.dao.stored(rowB.id)!!.copy(state = ReminderState.ACTIVE.wire, pendingDelivery = false, firedCount = 0))

        val clock = FakeClock(startMs = T0)
        val tool = ReminderTool(
            service = h.service,
            placeResolver = mockk(relaxed = true),
            gateway = h.gateway,
            settings = h.settings,
        )
        val gate = SensitiveActionGate(PresentationLog(clock::nowMs), clock::nowMs)
        val scope = CapabilityScope(
            turnId = 99L,
            entities = freshStore,
            gate = gate,
            memoryGuard = MemoryWriteGuard(),
            driverSource = "card tap",
        )
        val context = ToolContext(
            origin = ToolOrigin.CARD_ACTION,
            turnId = "99",
            cardsEnabled = true,
            attachments = mapOf(CapabilityScope.ATTACHMENT_KEY to scope),
        )
        val result = tool.execute(validatedArgs(tool, firedAction.argumentsJson), context)

        assertTrue(result.ok)
        assertEquals(ReminderState.DONE.wire, h.dao.stored(rowA.id)!!.state)
        assertFalse(h.dao.stored(rowA.id)!!.pendingDelivery)
        assertEquals(ReminderState.ACTIVE.wire, h.dao.stored(rowB.id)!!.state)
        assertEquals(0, h.dao.stored(rowB.id)!!.firedCount)
    }

    // REM-05: fix quality boundaries are exact.
    @Test
    fun `REM-05 good fix requires accuracy over 0 and at most 50m and age at most 10s`() {
        val at = T0
        assertTrue(ReminderFixes.isGoodFix(goodFix(PLACE_LAT, PLACE_LON, at - 10_000L), at))
        assertFalse(ReminderFixes.isGoodFix(goodFix(PLACE_LAT, PLACE_LON, at - 10_001L), at))
        assertFalse(ReminderFixes.isGoodFix(CarLocation(PLACE_LAT, PLACE_LON, 50.1f, at), at))
        assertTrue(ReminderFixes.isGoodFix(CarLocation(PLACE_LAT, PLACE_LON, 50f, at), at))
        assertFalse(ReminderFixes.isGoodFix(CarLocation(PLACE_LAT, PLACE_LON, null, at), at))
        assertFalse(ReminderFixes.isGoodFix(CarLocation(PLACE_LAT, PLACE_LON, 0f, at), at))
        assertFalse(ReminderFixes.isGoodFix(goodFix(PLACE_LAT, PLACE_LON, at + 1L), at))
        assertFalse(ReminderFixes.isGoodFix(null, at))
    }

    // REM-05: a 700 m outlier and a stale fix neither fire nor disarm a leave reminder; the
    // first accurate recent fix beyond the radius does.
    @Test
    fun `REM-05 leave track with one 700m outlier fires only on an accurate recent fix`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.LEAVE,
                lat = PLACE_LAT,
                lon = PLACE_LON,
                label = "home",
                radiusM = 200,
                armed = true,
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent()

        // Accurate recent fix at the place: still armed, nothing fires.
        h.tick(goodFix(PLACE_LAT, PLACE_LON, T0), T0)
        runCurrent()
        assertEquals(0, h.submitted.size)
        assertTrue(h.dao.stored(row.id)!!.armed)

        // One 700 m outlier with poor accuracy: must not fire or disarm.
        h.tick(CarLocation(PLACE_LAT + 0.0063, PLACE_LON, accuracyMeters = 800f, atWallMs = T0 + 1_000L), T0 + 1_000L)
        runCurrent()
        assertEquals(0, h.submitted.size)
        assertTrue(h.dao.stored(row.id)!!.armed)

        // Accurate but 20 s old fix 700 m away: must not fire.
        h.tick(goodFix(PLACE_LAT + 0.0063, PLACE_LON, T0 + 2_000L - 20_000L), T0 + 2_000L)
        runCurrent()
        assertEquals(0, h.submitted.size)
        assertTrue(h.dao.stored(row.id)!!.armed)

        // Accurate recent fix 700 m away: fires.
        h.tick(goodFix(PLACE_LAT + 0.0063, PLACE_LON, T0 + 3_000L), T0 + 3_000L)
        runCurrent()
        assertEquals(1, h.submitted.size)
        assertEquals(ReminderState.DONE.wire, h.dao.stored(row.id)!!.state)
    }

    // REM-06: route firing needs arming (the car left the place) and the current guidance
    // target to be that place.
    @Suppress("LongMethod") // REM-06: unarmed, armed and wrong-target route cases in one scenario
    @Test
    fun `REM-06 route firing requires armed row and current guidance target at the place`() = runTest {
        var h = Harness()
        h.dao.seed(
            reminderRow(
                kind = ReminderKind.ARRIVE, lat = PLACE_LAT, lon = PLACE_LON, label = "home",
                radiusM = 400, armed = false,
            ),
        )
        h.route = NavigationStateStore.Route(
            providerId = "test",
            destination = "home",
            waypoints = emptyList(),
            startedAtMs = T0,
            destinationLat = PLACE_LAT,
            destinationLon = PLACE_LON,
            currentTarget = NavigationStateStore.RouteTarget("home", "home", PLACE_LAT, PLACE_LON),
        )
        h.engine.start(backgroundScope)
        runCurrent()
        h.tick(null, T0, NavSignals(guidanceActive = true, totalDistanceMeters = 100))
        runCurrent()
        assertEquals("unarmed row must not fire on route alone", 0, h.submitted.size)

        h = Harness()
        val armedRow = h.dao.seed(
            reminderRow(
                kind = ReminderKind.ARRIVE, lat = PLACE_LAT, lon = PLACE_LON, label = "home",
                radiusM = 400, armed = true,
            ),
        )
        h.route = NavigationStateStore.Route(
            providerId = "test",
            destination = "home",
            waypoints = emptyList(),
            startedAtMs = T0,
            destinationLat = PLACE_LAT,
            destinationLon = PLACE_LON,
            currentTarget = NavigationStateStore.RouteTarget("home", "home", PLACE_LAT, PLACE_LON),
        )
        h.engine.start(backgroundScope)
        runCurrent()
        h.tick(null, T0, NavSignals(guidanceActive = true, totalDistanceMeters = 100))
        runCurrent()
        assertEquals(1, h.submitted.size)
        assertEquals(ReminderState.DONE.wire, h.dao.stored(armedRow.id)!!.state)

        h = Harness()
        h.dao.seed(
            reminderRow(
                kind = ReminderKind.ARRIVE, lat = PLACE_LAT, lon = PLACE_LON, label = "home",
                radiusM = 400, armed = true,
            ),
        )
        h.route = NavigationStateStore.Route(
            providerId = "test",
            destination = "home",
            waypoints = emptyList(),
            startedAtMs = T0,
            destinationLat = PLACE_LAT,
            destinationLon = PLACE_LON,
            currentTarget = NavigationStateStore.RouteTarget("other", "other", PLACE_LAT + 0.01, PLACE_LON),
        )
        h.engine.start(backgroundScope)
        runCurrent()
        h.tick(null, T0, NavSignals(guidanceActive = true, totalDistanceMeters = 100))
        runCurrent()
        assertEquals("route to another current target must not fire this place reminder", 0, h.submitted.size)
    }

    // REM-07: completing, postponing or cancelling through the service cancels the queued
    // initiative by its row key with the matching reason.
    @Test
    fun `REM-07 service complete postpone and cancel release the queued speech by key`() = runTest {
        val h = Harness()
        val done = h.dao.seed(
            reminderRow(kind = ReminderKind.CAR_START, state = ReminderState.DONE, pendingDelivery = true, firedCount = 1),
        )
        val snoozed = h.dao.seed(
            reminderRow(kind = ReminderKind.CAR_START, state = ReminderState.DONE, pendingDelivery = true, firedCount = 2),
        )
        val cancelled = h.dao.seed(
            reminderRow(kind = ReminderKind.CAR_START, state = ReminderState.DONE, pendingDelivery = true, firedCount = 3),
        )
        h.engine.start(backgroundScope)
        runCurrent()

        h.service.markDone(done.id, T0)
        h.service.postpone(snoozed.id, T0)
        h.service.cancel(h.dao.stored(cancelled.id)!!)

        assertTrue(h.cancelByKeyCalls.contains(ReminderInitiativeKeys.forRow(done.id, 1) to ReminderInitiativeKeys.DROP_DONE))
        assertTrue(h.cancelByKeyCalls.contains(ReminderInitiativeKeys.forRow(snoozed.id, 2) to ReminderInitiativeKeys.DROP_POSTPONED))
        assertTrue(h.cancelByKeyCalls.contains(ReminderInitiativeKeys.forRow(cancelled.id, 3) to ReminderInitiativeKeys.DROP_CANCELLED))
    }

    // REM-07: a fired row deleted directly from the table has its queued speech cancelled on
    // the next one-second pass.
    @Test
    fun `REM-07 deleted fired row cancels its queued initiative on the next pass`() = runTest {
        val h = Harness()
        val row = h.dao.seed(reminderRow(kind = ReminderKind.CAR_START))
        h.engine.start(backgroundScope)
        runCurrent()
        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()
        assertEquals(1, h.submitted.size)
        val initiativeId = h.submitted.single().id

        h.dao.deleteById(row.id)
        h.now = T0 + 1_000L
        advanceTimeBy(1_000L)
        runCurrent()

        assertTrue(h.cancelCalls.contains(initiativeId to ReminderInitiativeKeys.DROP_CANCELLED))
    }

    // REM-08: "Later" snoozed on the service clock, car off at the snooze time, stays pending
    // and is announced once at the next start.
    @Test
    fun `REM-08 later survives car off at snooze time and is announced at next start`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0,
                pendingCalendar = true,
                pendingOpKey = "op-later",
                state = ReminderState.DONE,
                pendingDelivery = true,
                firedCount = 1,
                lastFiredAt = T0,
            ),
        )
        h.service.postpone(row.id, T0)
        val snoozed = h.dao.stored(row.id)!!
        assertEquals(T0 + ReminderService.SNOOZE_MS, snoozed.snoozeUntilMs)
        assertFalse(snoozed.pendingDelivery)

        h.signals.setSignals(CarSignals(powered = false, driveReady = false))
        h.now = T0 + ReminderService.SNOOZE_MS + 1_000L
        h.engine.start(backgroundScope)
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        val missed = h.dao.stored(row.id)!!
        assertEquals(ReminderState.DONE.wire, missed.state)
        assertNull(missed.snoozeUntilMs)
        assertTrue(missed.pendingDelivery)
        assertEquals(0, h.submitted.size)

        h.signals.publish(CarSignalEvent.Start(atMs = h.now, firstDriveOfDay = false))
        runCurrent()
        assertEquals(1, h.submitted.size)
        assertEquals(
            PhraseCatalog().earlierReminder(VoiceLanguage.EN, missed.text),
            h.submitted.single().text,
        )
    }

    // REM-09: a week without driving produces one announcement for a daily car-only reminder.
    @Test
    fun `REM-09 daily car-only reminder missed for a week is announced exactly once`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 - 7 * DAY_MS,
                rrule = "FREQ=DAILY",
                repeat = ReminderRepeat.DAILY,
                pendingCalendar = true,
                pendingOpKey = "op-daily",
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent()

        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()

        assertEquals(1, h.submitted.size)
        val stored = h.dao.stored(row.id)!!
        assertEquals(1, stored.firedCount)
        assertEquals(T0, stored.lastFiredAt)
        assertEquals(ReminderState.ACTIVE.wire, stored.state)

        h.now = T0 + 1_000L
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, h.submitted.size)
    }

    // REM-10: phone verification refreshes only active rows; a finished row's updatedAt is
    // untouched, so the retention purge still removes it.
    @Test
    fun `REM-10 finished rows are not refreshed by phone checks and are purged`() = runTest {
        val h = Harness()
        val done = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 + 7_200_000L,
                calendarEventId = "evt-9",
                state = ReminderState.DONE,
                firedCount = 1,
                updatedAt = T0 - 8 * DAY_MS,
            ),
        )
        val active = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                text = "Old title",
                atMs = T0 + 7_200_000L,
                calendarEventId = "evt-9",
            ),
        )
        h.eventResult = LinkResult.Ok(phoneEvent(title = "New title", beginMs = T0 + 9_000_000L))
        h.engine.start(backgroundScope)
        runCurrent()

        h.linkStateFlow.value = LinkState.Connected(phoneName = "Invented phone", capabilities = LinkCapabilities())
        runCurrent()

        assertEquals("New title", h.dao.stored(active.id)!!.text)
        assertEquals(T0 - 8 * DAY_MS, h.dao.stored(done.id)!!.updatedAt)

        h.repository.purgeFinishedBefore(T0 - 7 * DAY_MS)
        assertNull(h.dao.stored(done.id))
        assertTrue(h.dao.stored(active.id) != null)
    }

    // REM-11: a phone check suspended for a minute does not delay a due time reminder.
    @Test
    fun `REM-11 slow phone check does not make a due reminder skip`() = runTest {
        val h = Harness()
        val due = h.dao.seed(
            reminderRow(kind = ReminderKind.TIME, atMs = T0, calendarEventId = "evt-due"),
        )
        h.dao.seed(
            reminderRow(kind = ReminderKind.TIME, atMs = T0 + 7 * DAY_MS, calendarEventId = "evt-later"),
        )
        h.eventDelayMs = 60_000L
        h.eventResult = LinkResult.Ok(phoneEvent(title = "Later title", beginMs = T0 + 7 * DAY_MS))
        h.engine.start(backgroundScope)
        runCurrent()

        h.linkStateFlow.value = LinkState.Connected(phoneName = "Invented phone", capabilities = LinkCapabilities())
        runCurrent()
        assertEquals(1, h.eventCalls)
        assertFalse(h.eventCompleted)

        h.now = T0 + 1_000L
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(1, h.submitted.size)
        assertTrue(h.dao.stored(due.id)!!.pendingDelivery)
        assertFalse(h.eventCompleted)

        advanceTimeBy(61_000L)
        runCurrent()
        assertTrue(h.eventCompleted)
    }

    // REM-12 (engine): COUNT already exhausted -> the ended series is never announced.
    @Test
    fun `REM-12 ended COUNT series is not announced by the engine`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 - 10 * DAY_MS,
                rrule = "FREQ=DAILY;COUNT=3",
                repeat = ReminderRepeat.DAILY,
                calendarEventId = "evt-count",
                lastFiredAt = T0 - 8 * DAY_MS,
                firedCount = 3,
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent()
        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(0, h.submitted.size)
        assertEquals(ReminderState.ACTIVE.wire, h.dao.stored(row.id)!!.state)
        assertEquals(T0 - 8 * DAY_MS, h.dao.stored(row.id)!!.lastFiredAt)
    }

    // REM-12 (engine): UNTIL in the past -> no announcement; the Skip still advances the anchor
    // to the last legal occurrence (2026-12-20, the UNTIL date), like the INTERVAL=2 case below.
    @Test
    fun `REM-12 series ended by UNTIL is not announced by the engine`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 - 3 * DAY_MS,
                rrule = "FREQ=DAILY;UNTIL=20261220T080000Z",
                repeat = ReminderRepeat.DAILY,
                calendarEventId = "evt-until",
                lastFiredAt = T0 - 3 * DAY_MS,
                firedCount = 1,
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent()
        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(0, h.submitted.size)
        assertEquals(ReminderState.ACTIVE.wire, h.dao.stored(row.id)!!.state)
        assertEquals(T0 - DAY_MS, h.dao.stored(row.id)!!.lastFiredAt)
    }

    // REM-12 (engine): INTERVAL=2 steps every second day; a missed linked occurrence is
    // skipped silently and the anchor advances only to the last real occurrence.
    @Test
    fun `REM-12 INTERVAL 2 advances the anchor by two days not one`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0 - 3 * DAY_MS,
                rrule = "FREQ=DAILY;INTERVAL=2",
                repeat = ReminderRepeat.DAILY,
                calendarEventId = "evt-interval",
                lastFiredAt = T0 - 3 * DAY_MS,
                firedCount = 1,
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(0, h.submitted.size)
        assertEquals(T0 - DAY_MS, h.dao.stored(row.id)!!.lastFiredAt)
    }

    // REM-12 / D8 (engine): a rule the car cannot evaluate keeps its raw form and is never
    // simplified into a daily series; the occurrence the phone reported is announced once.
    @Test
    fun `REM-12 unevaluable rule is announced once at its stored time and never simplified`() = runTest {
        val h = Harness()
        val rawRule = "FREQ=DAILY;BYHOUR=9"
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0,
                rrule = rawRule,
                repeat = ReminderRepeat.DAILY,
                calendarEventId = "evt-raw",
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent()
        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(1, h.submitted.size)

        // Neither later the same minute nor on the next day: the rule is not evaluated.
        h.pendingIds.clear()
        h.now = T0 + 30_000L
        advanceTimeBy(1_000L)
        runCurrent()
        h.now = T0 + DAY_MS
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(1, h.submitted.size)
        val stored = h.dao.stored(row.id)!!
        assertEquals(ReminderState.ACTIVE.wire, stored.state)
        assertEquals(rawRule, stored.rrule)
        assertEquals(T0, stored.lastFiredAt)
        assertEquals(1, stored.firedCount)
    }

    // D10: "Later" on a park reminder means the next park, not the power-off of this stop.
    @Test
    fun `D10 Later on a park reminder does not fire again in the same stop but does in the next`() = runTest {
        val h = Harness()
        val row = h.dao.seed(reminderRow(kind = ReminderKind.PARK, text = "Take the charger"))
        h.signals.setSignals(parkSignals(gear = 2, driveReady = true))
        h.engine.start(backgroundScope)
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        h.signals.setSignals(parkSignals(gear = 1, driveReady = true))
        advanceTimeBy(1_000L)
        runCurrent()
        h.signals.setSignals(parkSignals(gear = 1, driveReady = false))
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, h.submitted.size)

        h.service.postpone(row.id, T0)
        h.signals.publish(CarSignalEvent.Off(atMs = T0 + 10_000L))
        runCurrent()

        assertEquals(1, h.submitted.size)
        assertEquals(ReminderState.ACTIVE.wire, h.dao.stored(row.id)!!.state)

        h.signals.setSignals(parkSignals(gear = 2, driveReady = true))
        advanceTimeBy(1_000L)
        runCurrent()
        h.signals.setSignals(parkSignals(gear = 1, driveReady = true))
        advanceTimeBy(1_000L)
        runCurrent()
        h.signals.setSignals(parkSignals(gear = 1, driveReady = false))
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(2, h.submitted.size)
    }

    // L5: a reminder made while already parked is for the next park.
    @Test
    fun `L5 park reminder created while already in P does not fire at this power-off`() = runTest {
        val h = Harness()
        h.signals.setSignals(parkSignals(gear = 1, driveReady = true))
        h.engine.start(backgroundScope)
        runCurrent()
        advanceTimeBy(1_000L) // the stop begins at T0
        runCurrent()

        h.now = T0 + 5_000L
        val row = h.dao.seed(
            reminderRow(kind = ReminderKind.PARK, text = "Lock the car", createdAt = T0 + 5_000L),
        )
        h.signals.publish(CarSignalEvent.Off(atMs = T0 + 10_000L))
        runCurrent()

        assertEquals(0, h.submitted.size)
        assertEquals(ReminderState.ACTIVE.wire, h.dao.stored(row.id)!!.state)
    }

    private fun parkSignals(gear: Int, driveReady: Boolean) =
        CarSignals(powered = true, driveReady = driveReady, gear = gear, driveMillis = 120_000L)

    // REM-14: only active, not-yet-delivered car-only rows are pushed to the phone.
    @Test
    fun `REM-14 pending calendar push excludes finished and pending-delivery rows`() = runTest {
        val h = Harness()
        val active = h.dao.seed(
            reminderRow(kind = ReminderKind.TIME, atMs = T0, pendingCalendar = true, pendingOpKey = "op-a"),
        )
        h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME, atMs = T0, pendingCalendar = true, pendingOpKey = "op-b",
                state = ReminderState.DONE,
            ),
        )
        h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME, atMs = T0, pendingCalendar = true, pendingOpKey = "op-c",
                pendingDelivery = true,
            ),
        )

        assertEquals(listOf(active.id), h.repository.pendingCalendar().map { it.id })
    }

    // REM-15: the leave-at-start rule waits for the first good fix instead of using whatever
    // position happened to be there at start.
    @Test
    fun `REM-15 leave at start is applied to the first good fix not a bad early fix`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.LEAVE, lat = PLACE_LAT, lon = PLACE_LON, label = "home",
                radiusM = 200, armed = false,
            ),
        )
        h.engine.start(backgroundScope)
        runCurrent()

        // Start with no location at all: the rule stays pending.
        h.signals.publish(CarSignalEvent.Start(atMs = T0, firstDriveOfDay = false))
        runCurrent()
        assertEquals(0, h.submitted.size)

        // A poor-accuracy fix inside the place must not consume the rule.
        h.tick(CarLocation(PLACE_LAT, PLACE_LON, accuracyMeters = 500f, atWallMs = T0 + 1_000L), T0 + 1_000L)
        runCurrent()
        assertEquals(0, h.submitted.size)
        assertEquals(ReminderState.ACTIVE.wire, h.dao.stored(row.id)!!.state)

        // The first good fix inside the place applies the rule and fires.
        h.tick(goodFix(PLACE_LAT, PLACE_LON, T0 + 2_000L), T0 + 2_000L)
        runCurrent()
        assertEquals(1, h.submitted.size)
        assertEquals(ReminderState.DONE.wire, h.dao.stored(row.id)!!.state)
    }

    private companion object {
        /** Monday 2026-12-21 09:00 Europe/Amsterdam. */
        val T0: Long = java.time.ZonedDateTime.of(
            2026, 12, 21, 9, 0, 0, 0, ZoneId.of("Europe/Amsterdam"),
        ).toInstant().toEpochMilli()

        const val PLACE_LAT = 52.09
        const val PLACE_LON = 5.12
        const val DAY_MS = 86_400_000L
    }
}
