package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.ReminderCancelResult
import com.bydmate.app.assistant.ports.ReminderFailure
import com.bydmate.app.assistant.ports.ReminderSaveResult
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.CalendarChoice
import com.bydmate.app.data.reminders.FakeReminderDao
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRefs
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.data.reminders.ReminderState
import com.bydmate.app.data.reminders.reminderRow
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneEventRef
import com.bydmate.app.phonelink.PhoneItemKind
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import javax.inject.Provider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ReminderService` (P10-T1): saving both reminder families, the initial arming of arrive and
 * leave rows from the current GPS fix, the time-reminder phone paths (linked create under its
 * idempotency key, car-only store-and-forward, `phone_unavailable` with nothing saved,
 * `outcome_unknown` leaving a pending row with the same key), canceling through the phone, and
 * the Done/Later state rules.
 *
 * Logic verified: `ReminderService` save/cancel/markDone/postpone contracts over the real
 * `ReminderRepository` and an in-memory [FakeReminderDao]; the gateway is a stubbed seam.
 */
class ReminderServiceTest {

    private class Harness {
        var now: Long = T0
        var connected = true
        val dao = FakeReminderDao()
        val repository = ReminderRepository(dao)
        val settings = AssistantSettings(FakeSharedPreferences())

        var location: CarLocation? = null
        val feed: CarSignalsFeed = mockk {
            every { latestLocation() } answers { this@Harness.location }
        }
        val signals = FakeCarSignals(CarSignals())

        var createResult: LinkResult<PhoneEventRef> = LinkResult.Ok(PhoneEventRef("evt-1"))
        var deleteResult: LinkResult<Unit> = LinkResult.Ok(Unit)
        val gateway: ReminderCalendarGateway = mockk {
            every { phoneZone() } returns ZoneId.of("Europe/Amsterdam")
            every { isConnected() } answers { this@Harness.connected }
            coEvery { resolveCalendarId() } returns CalendarChoice.Selected("cal-1")
            every { draft(any<String>(), any<Long>(), any(), any<String>()) } answers {
                PhoneEventDraft(
                    calendarId = arg(3),
                    title = firstArg(),
                    beginMs = secondArg(),
                    endMs = secondArg(),
                    tz = "Europe/Amsterdam",
                    rrule = thirdArg(),
                    alertMin = 0,
                    availability = PhoneAvailability.FREE,
                    kind = PhoneItemKind.REMINDER,
                )
            }
            coEvery { create(any(), any()) } answers { createResult }
            coEvery { delete(any(), any()) } answers { deleteResult }
        }

        val service = ReminderService(
            repository = repository,
            refs = ReminderRefs(),
            gateway = gateway,
            settings = settings,
            feed = feed,
            signals = signals,
            engine = Provider<AssistantEngine> { mockk<AssistantEngine>(relaxed = true) },
            clock = { now },
        )
    }

    @Suppress("LongParameterList") // test factory: every field is a scenario knob
    private fun draftRow(
        kind: ReminderKind,
        lat: Double? = null,
        lon: Double? = null,
        radiusM: Int? = null,
        value: Int? = null,
        repeat: ReminderRepeat = ReminderRepeat.ONCE,
    ): ReminderEntity = reminderRow(
        kind = kind,
        lat = lat,
        lon = lon,
        radiusM = radiusM,
        value = value,
        repeat = repeat,
        createdAt = 0L,
        updatedAt = 0L,
    )

    @Test
    fun `arrive reminder created far away starts armed, created near does not`() = runTest {
        val far = Harness()
        // About 2.2 km north of the place: beyond R + 150 m, so creation arms it.
        far.location = CarLocation(
            latitude = PLACE_LAT + 0.02,
            longitude = PLACE_LON,
            accuracyMeters = 10f,
            atWallMs = T0,
        )
        val armedRow = far.service.saveCarOrPlace(
            draftRow(ReminderKind.ARRIVE, lat = PLACE_LAT, lon = PLACE_LON, radiusM = 400),
        )
        assertTrue(armedRow.armed)
        assertEquals(ReminderState.ACTIVE.wire, armedRow.state)
        assertEquals(T0, armedRow.createdAt)

        val near = Harness()
        near.location = CarLocation(
            latitude = PLACE_LAT + 0.001,
            longitude = PLACE_LON,
            accuracyMeters = 10f,
            atWallMs = T0,
        )
        val unarmedRow = near.service.saveCarOrPlace(
            draftRow(ReminderKind.ARRIVE, lat = PLACE_LAT, lon = PLACE_LON, radiusM = 400),
        )
        assertFalse(unarmedRow.armed)
    }

    @Test
    fun `leave reminder created inside the place starts armed, battery and odometer always armed`() = runTest {
        val h = Harness()
        h.location = CarLocation(
            latitude = PLACE_LAT,
            longitude = PLACE_LON,
            accuracyMeters = 10f,
            atWallMs = T0,
        )
        val leave = h.service.saveCarOrPlace(
            draftRow(ReminderKind.LEAVE, lat = PLACE_LAT, lon = PLACE_LON, radiusM = 200),
        )
        assertTrue(leave.armed)
        val battery = h.service.saveCarOrPlace(draftRow(ReminderKind.BATTERY_BELOW, value = 20))
        assertTrue(battery.armed)
        val odometer = h.service.saveCarOrPlace(draftRow(ReminderKind.ODOMETER, value = 100))
        assertTrue(odometer.armed)
        val carStart = h.service.saveCarOrPlace(draftRow(ReminderKind.CAR_START))
        assertFalse(carStart.armed)
    }

    // Deferred M1: with phone calendar use off nothing is written to the phone, now or later.
    @Test
    fun `time reminder with phone calendar use off is stored car only and never calls the phone`() = runTest {
        val h = Harness()
        h.settings.setLinkUseCalendar(false)

        val result = h.service.saveTimeReminder(
            text = "Invented",
            source = "invented",
            atMs = T0 + 3_600_000L,
            repeat = ReminderRepeat.ONCE,
            rrule = null,
            opKey = "op-off",
            carOnly = false,
        )

        assertTrue(result is ReminderSaveResult.Saved)
        val row = h.dao.all().single()
        assertNull(row.calendarEventId)
        assertFalse(row.pendingCalendar)
        coVerify(exactly = 0) { h.gateway.create(any(), any()) }
    }

    @Test
    fun `cancel with phone calendar use off removes only the car row`() = runTest {
        val h = Harness()
        h.settings.setLinkUseCalendar(false)
        val row = h.dao.seed(reminderRow(kind = ReminderKind.TIME, atMs = T0, calendarEventId = "evt-kept"))

        assertEquals(ReminderCancelResult.Cancelled, h.service.cancel(row))

        assertEquals(0, h.dao.count())
        coVerify(exactly = 0) { h.gateway.delete(any(), any()) }
    }

    @Test
    fun `car-only time reminder is stored pending with its op key and never calls the phone`() = runTest {
        val h = Harness()
        h.connected = false
        val result = h.service.saveTimeReminder(
            text = "Invented text",
            source = "invented utterance",
            atMs = T0 + 3_600_000L,
            repeat = ReminderRepeat.ONCE,
            rrule = null,
            opKey = "op-car-only",
            carOnly = true,
        )
        val saved = result as ReminderSaveResult.Saved
        assertTrue(saved.pendingCalendar)
        assertEquals("op-car-only", saved.row.pendingOpKey)
        assertEquals("op-car-only", h.dao.stored(saved.row.id)?.pendingOpKey)
        assertTrue(h.dao.stored(saved.row.id)!!.pendingCalendar)
        coVerify(exactly = 0) { h.gateway.create(any(), any()) }
    }

    @Test
    fun `linked time reminder is created on the phone under the given op key and indexed`() = runTest {
        val h = Harness()
        val result = h.service.saveTimeReminder(
            text = "Invented text",
            source = "invented utterance",
            atMs = T0 + 3_600_000L,
            repeat = ReminderRepeat.DAILY,
            rrule = "FREQ=DAILY",
            opKey = "op-linked",
            carOnly = false,
        )
        val saved = result as ReminderSaveResult.Saved
        assertFalse(saved.pendingCalendar)
        assertEquals("evt-1", saved.row.calendarEventId)
        coVerify(exactly = 1) {
            h.gateway.create(
                "op-linked",
                match { draft ->
                    draft.title == "Invented text" &&
                        draft.rrule == "FREQ=DAILY" &&
                        draft.calendarId == "cal-1" &&
                        draft.beginMs == T0 + 3_600_000L &&
                        draft.endMs == draft.beginMs &&
                        draft.kind == PhoneItemKind.REMINDER &&
                        draft.availability == PhoneAvailability.FREE &&
                        draft.alertMin == 0
                },
            )
        }
    }

    @Test
    fun `linked time reminder with the phone down fails and saves nothing`() = runTest {
        val h = Harness()
        h.connected = false
        val result = h.service.saveTimeReminder(
            text = "Invented text",
            source = "invented utterance",
            atMs = T0 + 3_600_000L,
            repeat = ReminderRepeat.ONCE,
            rrule = null,
            opKey = "op-down",
            carOnly = false,
        )
        val failed = result as ReminderSaveResult.Failed
        assertEquals(ReminderFailure.PHONE_UNAVAILABLE, failed.failure)
        assertEquals(0, h.dao.count())
    }

    @Test
    fun `outcome unknown linked create leaves a pending row with the same op key`() = runTest {
        val h = Harness()
        h.createResult = LinkResult.Err(LinkFailure(LinkStatus.OUTCOME_UNKNOWN))
        val result = h.service.saveTimeReminder(
            text = "Invented text",
            source = "invented utterance",
            atMs = T0 + 3_600_000L,
            repeat = ReminderRepeat.ONCE,
            rrule = null,
            opKey = "op-unknown",
            carOnly = false,
        )
        val failed = result as ReminderSaveResult.Failed
        assertEquals(ReminderFailure.OUTCOME_UNKNOWN, failed.failure)
        val pending = h.dao.all().single()
        assertTrue(pending.pendingCalendar)
        assertEquals("op-unknown", pending.pendingOpKey)
        assertNull(pending.calendarEventId)
        assertTrue(h.service.existsForOpKey("op-unknown"))
    }

    @Test
    fun `cancel deletes a linked time reminder from the phone first then locally`() = runTest {
        val h = Harness()
        val row = h.dao.seed(
            reminderRow(kind = ReminderKind.TIME, atMs = T0, calendarEventId = "evt-1"),
        )
        val result = h.service.cancel(row)
        assertEquals(ReminderCancelResult.Cancelled, result)
        assertNull(h.dao.stored(row.id))
        coVerify(exactly = 1) { h.gateway.delete(any(), "evt-1") }
    }

    @Test
    fun `cancel treats an already-gone phone event as cancelled`() = runTest {
        val h = Harness()
        h.deleteResult = LinkResult.Err(LinkFailure(LinkStatus.NOT_FOUND))
        val row = h.dao.seed(
            reminderRow(kind = ReminderKind.TIME, atMs = T0, calendarEventId = "evt-gone"),
        )
        assertEquals(ReminderCancelResult.Cancelled, h.service.cancel(row))
        assertNull(h.dao.stored(row.id))
    }

    @Test
    fun `cancel keeps the row when the phone is unreachable`() = runTest {
        val h = Harness()
        h.deleteResult = LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        val row = h.dao.seed(
            reminderRow(kind = ReminderKind.TIME, atMs = T0, calendarEventId = "evt-1"),
        )
        val result = h.service.cancel(row) as ReminderCancelResult.Failed
        assertEquals(ReminderFailure.PHONE_UNAVAILABLE, result.failure)
        assertEquals(row.id, h.dao.stored(row.id)?.id)
    }

    @Test
    fun `markDone keeps a repeating time reminder active and finishes a once one`() = runTest {
        val h = Harness()
        val daily = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0,
                rrule = "FREQ=DAILY",
                repeat = ReminderRepeat.DAILY,
                calendarEventId = "evt-1",
                lastFiredAt = T0,
            ),
        )
        val afterDaily = h.service.markDone(daily.id, now = T0 + 1_000L)!!
        assertEquals(ReminderState.ACTIVE.wire, afterDaily.state)
        assertFalse(afterDaily.pendingDelivery)

        val onceRow = h.dao.seed(reminderRow(kind = ReminderKind.TIME, atMs = T0, calendarEventId = "evt-2"))
        val afterOnce = h.service.markDone(onceRow.id, now = T0 + 1_000L)!!
        assertEquals(ReminderState.DONE.wire, afterOnce.state)
    }

    @Test
    fun `markDone keeps an every-time place or park reminder active`() = runTest {
        val h = Harness()
        listOf(ReminderKind.PARK, ReminderKind.ARRIVE).forEach { kind ->
            val row = h.dao.seed(reminderRow(kind = kind, repeat = ReminderRepeat.EVERY_TIME, pendingDelivery = true))
            val done = h.service.markDone(row.id, now = T0)!!
            assertEquals("$kind", ReminderState.ACTIVE.wire, done.state)
            assertFalse("$kind", done.pendingDelivery)

            val once = h.dao.seed(reminderRow(kind = kind, repeat = ReminderRepeat.ONCE))
            assertEquals("$kind once", ReminderState.DONE.wire, h.service.markDone(once.id, now = T0)!!.state)
        }
    }

    @Test
    fun `postpone snoozes a time reminder ten minutes and finishes a passed once odometer`() = runTest {
        val h = Harness()
        val timeRow = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = T0,
                state = ReminderState.DONE,
                calendarEventId = "evt-1",
                pendingDelivery = true,
            ),
        )
        val snoozed = h.service.postpone(timeRow.id, now = T0)!!
        assertEquals(ReminderState.ACTIVE.wire, snoozed.state)
        assertEquals(T0 + ReminderService.SNOOZE_MS, snoozed.snoozeUntilMs)
        assertFalse(snoozed.pendingDelivery)

        val odometerRow = h.dao.seed(
            reminderRow(kind = ReminderKind.ODOMETER, value = 100, state = ReminderState.DONE),
        )
        val finished = h.service.postpone(odometerRow.id, now = T0)!!
        assertEquals(ReminderState.DONE.wire, finished.state)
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
