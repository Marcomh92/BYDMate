package com.bydmate.app.ui.automation

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.GOLDEN_LINK_NOW_MS
import com.bydmate.app.assistant.testkit.GoldenLinkSessionHarness
import com.bydmate.app.data.backup.BackupDatabaseFiles
import com.bydmate.app.data.backup.BackupPart
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.CalendarChoice
import com.bydmate.app.data.reminders.FakeReminderDao
import com.bydmate.app.data.reminders.RecurrenceEvaluator
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRefs
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.data.reminders.ReminderTextFormat
import com.bydmate.app.data.reminders.reminderRow
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneEventRef
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneSelfStatus
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.time.DayOfWeek
import java.time.ZoneId
import javax.inject.Provider
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Named readiness cases REM-02, REM-12 (tab part), REM-13, REM-16, REM-17, REM-18, REM-19 and
 * SET-11 (plan W-13): the production [ReminderPhoneSync] against the strict fake phone over a
 * real link session (no `tz` on a repeating edit, unchanged phone repeat rule kept, series date
 * change recreated create-then-delete), the tab edit/delete/replace paths, a version-25 backup
 * archive keeping live reminders, car-only text derived from the row, the waiting-to-be-announced
 * section plus table observation, retry keys stored with their content, and 48dp steppers with
 * voice guidance in the empty state.
 *
 * Logic verified: real [ReminderPhoneSync], [GoldenLinkSessionHarness] strict session,
 * [ReminderRepository] over [FakeReminderDao], [BackupDatabaseFiles.merge] over real SQLite
 * files (Robolectric), and [ReminderReplaceKeys] over Robolectric preferences.
 */
class ReminderPhoneSyncW13Test {

    private val zone: ZoneId = ZoneId.of("Europe/Amsterdam")

    private class SyncHarness(zone: ZoneId, nowMs: Long = GOLDEN_LINK_NOW_MS) {
        val dao = FakeReminderDao()
        val repository = ReminderRepository(dao)
        val settings = AssistantSettings(FakeSharedPreferences())
        var connected = true
        var eventResult: LinkResult<PhoneEvent> = LinkResult.Err(LinkFailure(LinkStatus.NOT_FOUND))
        val order = mutableListOf<String>()
        var createdEventId = "evt-created"
        var deleteResult: LinkResult<Unit> = LinkResult.Ok(Unit)

        val gateway: ReminderCalendarGateway = mockk {
            every { phoneZone() } returns zone
            every { nowMs() } returns nowMs
            every { isConnected() } answers { this@SyncHarness.connected }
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
                this@SyncHarness.order += "create"
                LinkResult.Ok(PhoneEventRef(this@SyncHarness.createdEventId))
            }
            coEvery { delete(any(), any()) } answers {
                this@SyncHarness.order += "delete:${secondArg<String>()}"
                this@SyncHarness.deleteResult
            }
            coEvery { event(any()) } answers { this@SyncHarness.eventResult }
        }

        val replaceKeys: ReminderReplaceKeys = mockk {
            every { keyFor(any(), any()) } returns "replace-op-1"
            every { clear(any()) } returns Unit
        }

        fun sync(calendars: LinkCalendarSource) = ReminderPhoneSync(
            gateway = gateway,
            calendars = calendars,
            settings = settings,
            repository = repository,
            replaceKeys = replaceKeys,
        )

        fun gatewayOnlySync() = sync(mockk<LinkCalendarSource>())
    }

    private fun weeklyRow(): ReminderEntity = reminderRow(
        text = "Invented weekly title",
        kind = ReminderKind.TIME,
        atMs = WEEKLY_FIRST,
        rrule = "FREQ=WEEKLY;BYDAY=MO",
        repeat = ReminderRepeat.WEEKLY,
        daysMask = RecurrenceEvaluator.weekdayBit(DayOfWeek.MONDAY),
        calendarEventId = "evt-weekly",
        createdAt = GOLDEN_LINK_NOW_MS,
        updatedAt = GOLDEN_LINK_NOW_MS,
    )

    private fun planOf(row: ReminderEntity, transform: (ReminderEditDraft) -> ReminderEditDraft): ReminderEditPlan {
        val draft = transform(ReminderEditDraft.from(row, ReminderEditFamily.TIME, zone))
        return when (val check = validateReminderEdit(draft, zone, GOLDEN_LINK_NOW_MS, row.atMs)) {
            is ReminderEditCheck.Ready -> check.plan
            is ReminderEditCheck.Invalid -> fail("draft must validate, got ${check.error}").let { throw AssertionError() }
        }
    }

    private suspend fun GoldenLinkSessionHarness.awaitReady() {
        var ready = false
        repeat(100) {
            val result = withTimeoutOrNull(2_000) { calendarSource.calendars() }
            if (result is LinkResult.Ok) {
                ready = true
                return
            }
            delay(50)
        }
        assertTrue("strict session must become ready", ready)
    }

    // REM-02 + REM-12 (tab): production ReminderPhoneSync over the strict fake session sends no
    // tz and no rrule for a text-only edit of a repeating reminder, and succeeds end to end.
    @Test
    fun `REM-02 REM-12 text edit of repeating reminder over strict session sends no tz and no rrule`() {
        val harness = GoldenLinkSessionHarness()
        try {
            runBlocking {
                harness.start()
                harness.awaitReady()
                val h = SyncHarness(zone)
                val row = h.dao.seed(weeklyRow())
                val storedRow = h.dao.stored(row.id)!!
                val plan = planOf(storedRow) { it.copy(text = "Invented renamed") }
                assertEquals("FREQ=WEEKLY;BYDAY=MO", plan.rrule)

                val result = withTimeout(10_000) {
                    h.sync(harness.calendarSource).saveTimeEdit(storedRow, plan, GOLDEN_LINK_NOW_MS)
                }

                assertTrue("expected Synced, got $result", result is TimeEditSync.Synced)
                val syncedRow = (result as TimeEditSync.Synced).row
                assertEquals("Invented renamed", syncedRow.text)
                assertEquals("FREQ=WEEKLY;BYDAY=MO", syncedRow.rrule)
                assertEquals("evt-weekly", syncedRow.calendarEventId)

                assertTrue(harness.receivedOps().contains(ContractNames.OP_CALENDAR_UPDATE))
                val request = harness.fake.receivedRequests.last { it.op == ContractNames.OP_CALENDAR_UPDATE }
                val set = (request.body[ContractNames.F_SET] as JsonValue.Obj).fields
                assertFalse("tz must not be sent for a repeating event", set.containsKey(ContractNames.F_TZ))
                assertFalse("unchanged rrule must not be sent", set.containsKey(ContractNames.F_RRULE))
                assertEquals(
                    "Invented renamed",
                    (set[ContractNames.F_TITLE] as JsonValue.Str).value,
                )
                assertEquals("FREQ=WEEKLY;BYDAY=MO", h.dao.stored(row.id)!!.rrule)
            }
        } finally {
            harness.close()
        }
    }

    // REM-02: a changed date on a series recreates it on the phone (create first, delete the
    // old series after), because LP.9 cannot move a series to another day.
    @Test
    fun `REM-02 series date change recreates after saying so via seriesDateChanged`() = runBlocking {
        val h = SyncHarness(zone)
        val row = h.dao.seed(weeklyRow())
        val storedRow = h.dao.stored(row.id)!!
        val draft = ReminderEditDraft.from(storedRow, ReminderEditFamily.TIME, zone).shiftDate(1)
        assertTrue("one day later must be a series date change", draft.seriesDateChanged)

        val plan = planOf(storedRow) { it.shiftDate(1) }
        assertEquals(WEEKLY_FIRST + DAY_MS, plan.atMs)
        assertTrue((plan.rrule ?: "").contains("BYDAY=MO,TU"))

        val result = h.gatewayOnlySync().saveTimeEdit(storedRow, plan, GOLDEN_LINK_NOW_MS)

        assertTrue("expected Synced, got $result", result is TimeEditSync.Synced)
        assertEquals(listOf("create", "delete:evt-weekly"), h.order)
        val syncedRow = (result as TimeEditSync.Synced).row
        assertEquals("evt-created", syncedRow.calendarEventId)
        assertEquals(plan.rrule, syncedRow.rrule)
        assertEquals(WEEKLY_FIRST + DAY_MS, syncedRow.atMs)
    }

    // D11: an unanswered delete may have succeeded, so the new series must not be rolled back.
    @Test
    fun `D11 uncertain old-series delete keeps the new event and says the old one may remain`() = runBlocking {
        val h = SyncHarness(zone)
        val row = h.dao.seed(weeklyRow())
        val stored = h.dao.stored(row.id)!!
        h.deleteResult = LinkResult.Err(LinkFailure(LinkStatus.OUTCOME_UNKNOWN))

        val result = h.gatewayOnlySync().saveTimeEdit(stored, planOf(stored) { it.shiftDate(1) }, GOLDEN_LINK_NOW_MS)

        assertTrue("expected Synced, got $result", result is TimeEditSync.Synced)
        assertTrue((result as TimeEditSync.Synced).oldSeriesMayRemain)
        assertEquals(listOf("create", "delete:evt-weekly"), h.order)
        assertEquals("evt-created", h.dao.stored(row.id)!!.calendarEventId)
    }

    @Test
    fun `REM-13 refused old-series delete rolls the new event back and keeps the row`() = runBlocking {
        val h = SyncHarness(zone)
        val row = h.dao.seed(weeklyRow())
        val stored = h.dao.stored(row.id)!!
        h.deleteResult = LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))

        val result = h.gatewayOnlySync().saveTimeEdit(stored, planOf(stored) { it.shiftDate(1) }, GOLDEN_LINK_NOW_MS)

        assertEquals(TimeEditSync.Failed(EditSyncFailure.PHONE_UNAVAILABLE), result)
        assertEquals(listOf("create", "delete:evt-weekly", "delete:evt-created"), h.order)
        assertEquals("evt-weekly", h.dao.stored(row.id)!!.calendarEventId)
    }

    // Link M2: the phone's refusal reason reaches the edit dialog, not just the status.
    @Test
    fun `M2 refused series edit names the phone's reason`() = runBlocking {
        val reasons = mapOf(
            ContractNames.REASON_SERIES_HAS_EXCEPTIONS to EditSyncFailure.SERIES_HAS_EXCEPTIONS,
            ContractNames.REASON_RATE_LIMITED to EditSyncFailure.RATE_LIMITED,
        )
        for ((reason, expected) in reasons) {
            val h = SyncHarness(zone)
            val row = h.dao.seed(weeklyRow())
            val stored = h.dao.stored(row.id)!!
            val calendars = mockk<LinkCalendarSource> {
                coEvery { update(any(), any()) } returns
                    LinkResult.Err(LinkFailure(LinkStatus.FAILED, detailReason = reason))
            }

            val result = h.sync(calendars)
                .saveTimeEdit(stored, planOf(stored) { it.copy(text = "Invented renamed") }, GOLDEN_LINK_NOW_MS)

            assertEquals(reason, TimeEditSync.Failed(expected), result)
        }
    }

    // Deferred M1: with phone calendar use off the tab neither reads nor writes the phone.
    @Test
    fun `M1 calendar off refuses a linked edit, keeps a car row unqueued and skips refresh`() = runBlocking {
        val h = SyncHarness(zone)
        h.settings.setLinkUseCalendar(false)
        val linked = h.dao.seed(weeklyRow())
        val carOnly = h.dao.seed(reminderRow(kind = ReminderKind.TIME, atMs = WEEKLY_FIRST + DAY_MS))
        val sync = h.gatewayOnlySync()

        sync.refreshTimeReminders() // the stubbed phone would answer not_found
        val storedLinked = h.dao.stored(linked.id)!!
        val refused = sync.saveTimeEdit(
            storedLinked,
            planOf(storedLinked) { it.copy(text = "Invented renamed") },
            GOLDEN_LINK_NOW_MS,
        )
        val storedCarOnly = h.dao.stored(carOnly.id)!!
        val saved = sync.saveTimeEdit(
            storedCarOnly,
            planOf(storedCarOnly) { it.copy(text = "Invented car text") },
            GOLDEN_LINK_NOW_MS,
        )

        assertEquals(TimeEditSync.Failed(EditSyncFailure.CALENDAR_OFF), refused)
        assertEquals("Invented weekly title", h.dao.stored(linked.id)!!.text)
        assertTrue(saved is TimeEditSync.Synced)
        assertEquals("Invented car text", h.dao.stored(carOnly.id)!!.text)
        assertFalse(h.dao.stored(carOnly.id)!!.pendingCalendar)
        assertEquals(emptyList<String>(), h.order)
    }

    // D7 (tab refresh): a changed rule is a new series and takes the phone's occurrence.
    @Test
    fun `D7 refresh keeps the start date for an unchanged rule only`() {
        val row = weeklyRow()
        val nextWeek = WEEKLY_FIRST + 7 * DAY_MS
        fun refreshed(rrule: String) = refreshedTimeRow(
            row,
            cancelledPhoneEvent("evt-weekly").copy(
                status = PhoneEventStatus.CONFIRMED,
                recurring = true,
                rrule = rrule,
                beginMs = nextWeek,
            ),
            nowMs = WEEKLY_FIRST,
            zone = zone,
        )!!

        assertEquals(WEEKLY_FIRST, refreshed("FREQ=WEEKLY;BYDAY=MO").atMs)
        assertEquals(nextWeek, refreshed("FREQ=WEEKLY;BYDAY=MO;COUNT=4").atMs)
    }

    // D8 (tab): a text edit of a series whose rule the car cannot evaluate keeps the rule.
    @Test
    fun `D8 text edit of an unsupported series validates and keeps the raw rule`() {
        val rawRule = "FREQ=DAILY;BYHOUR=9"
        val row = reminderRow(
            kind = ReminderKind.TIME,
            atMs = WEEKLY_FIRST - 30 * DAY_MS,
            rrule = rawRule,
            repeat = ReminderRepeat.DAILY,
            calendarEventId = "evt-raw",
        )

        val plan = planOf(row) { it.copy(text = "Invented renamed") }

        assertEquals(rawRule, plan.rrule)
        assertEquals(WEEKLY_FIRST - 30 * DAY_MS, plan.atMs)
    }

    // L11: a series waiting to be announced must stay editable; a once reminder moves on.
    @Test
    fun `L11 upcoming keeps a pending series and leaves out a pending once reminder`() {
        val series = reminderRow(
            id = 1, kind = ReminderKind.TIME, atMs = WEEKLY_FIRST, rrule = "FREQ=DAILY",
            repeat = ReminderRepeat.DAILY, pendingDelivery = true,
        )
        val once = reminderRow(id = 2, kind = ReminderKind.TIME, atMs = WEEKLY_FIRST, pendingDelivery = true)

        assertEquals(listOf(1L), upcomingTimeRows(listOf(series, once)).map { it.id })
    }

    // L12: minute steps land on multiples of five from any stored time.
    @Test
    fun `L12 stepMinutes snaps to the next five minutes in either direction`() {
        val draft = ReminderEditDraft.from(weeklyRow(), ReminderEditFamily.TIME, zone)
        fun step(time: String, direction: Int) = draft.copy(timeText = time).stepMinutes(direction).timeText

        assertEquals("14:10", step("14:07", 1))
        assertEquals("14:05", step("14:07", -1))
        assertEquals("14:10", step("14:05", 1))
        assertEquals("14:00", step("14:05", -1))
        assertEquals("00:00", step("23:57", 1))
        assertEquals("23:55", step("00:00", -1))
        assertEquals("abc", step("abc", 1))
    }

    // REM-13: editing a still-pending (unlinked) row keeps its push key only while the content
    // is unchanged; changed content gets a fresh key.
    @Test
    fun `REM-13 pending edit keeps op key when unchanged and refreshes it when changed`() = runBlocking {
        val h = SyncHarness(zone)
        val row = h.dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = WEEKLY_FIRST + DAY_MS,
                pendingCalendar = true,
                pendingOpKey = "op-keep-me",
                createdAt = GOLDEN_LINK_NOW_MS,
                updatedAt = GOLDEN_LINK_NOW_MS,
            ),
        )
        val stored = h.dao.stored(row.id)!!
        val sync = h.gatewayOnlySync()

        val unchangedPlan = planOf(stored) { it }
        val unchanged = sync.saveTimeEdit(stored, unchangedPlan, GOLDEN_LINK_NOW_MS)
        assertTrue(unchanged is TimeEditSync.Synced)
        assertEquals("op-keep-me", h.dao.stored(row.id)!!.pendingOpKey)

        val changedPlan = planOf(h.dao.stored(row.id)!!) { it.copy(text = "Invented changed text") }
        val changed = sync.saveTimeEdit(h.dao.stored(row.id)!!, changedPlan, GOLDEN_LINK_NOW_MS)
        assertTrue(changed is TimeEditSync.Synced)
        val freshKey = h.dao.stored(row.id)!!.pendingOpKey
        assertTrue(!freshKey.isNullOrBlank())
        assertNotEquals("op-keep-me", freshKey)
    }

    // REM-13: refresh deletes the row when the phone event is gone or cancelled.
    @Test
    fun `REM-13 refresh deletes rows whose phone event is gone or cancelled`() = runBlocking {
        val h = SyncHarness(zone)
        val gone = h.dao.seed(reminderRow(kind = ReminderKind.TIME, atMs = WEEKLY_FIRST, calendarEventId = "evt-gone"))
        val cancelled = h.dao.seed(reminderRow(kind = ReminderKind.TIME, atMs = WEEKLY_FIRST, calendarEventId = "evt-cancelled"))
        val sync = h.gatewayOnlySync()

        h.eventResult = LinkResult.Err(LinkFailure(LinkStatus.NOT_FOUND))
        sync.refreshTimeReminders()
        assertTrue(h.dao.stored(gone.id) == null)

        h.eventResult = LinkResult.Ok(cancelledPhoneEvent("evt-cancelled"))
        sync.refreshTimeReminders()
        assertTrue(h.dao.stored(cancelled.id) == null)
    }

    // REM-12: an RRULE the car cannot evaluate is kept raw and the row keeps its previous
    // repeat and day mask instead of being simplified to a daily rule.
    @Test
    fun `REM-12 refreshed row keeps repeat and day mask for an unsupported phone rule`() {
        val row = reminderRow(
            kind = ReminderKind.TIME,
            atMs = WEEKLY_FIRST,
            repeat = ReminderRepeat.WEEKDAYS,
            daysMask = 31,
            calendarEventId = "evt-rule",
        )
        val event = cancelledPhoneEvent("evt-rule").copy(
            title = "Invented refreshed",
            status = PhoneEventStatus.CONFIRMED,
            recurring = true,
            rrule = "FREQ=DAILY;BYDAY=MO,TU,WE,TH,FR",
            beginMs = WEEKLY_FIRST + 3_600_000L,
        )

        val refreshed = refreshedTimeRow(row, event, nowMs = WEEKLY_FIRST + 7_200_000L)!!

        assertEquals("FREQ=DAILY;BYDAY=MO,TU,WE,TH,FR", refreshed.rrule)
        assertEquals(ReminderRepeat.WEEKDAYS.wire, refreshed.repeat)
        assertEquals(31, refreshed.daysMask)
        assertEquals("Invented refreshed", refreshed.text)
        assertEquals(WEEKLY_FIRST + 3_600_000L, refreshed.atMs)
        assertEquals(WEEKLY_FIRST + 7_200_000L, refreshed.updatedAt)
    }

    @Test
    fun `REM-12 refreshed row follows a supported weekly rule`() {
        val row = reminderRow(
            kind = ReminderKind.TIME,
            atMs = WEEKLY_FIRST,
            repeat = ReminderRepeat.ONCE,
            daysMask = 0,
            calendarEventId = "evt-rule",
        )
        val event = cancelledPhoneEvent("evt-rule").copy(
            status = PhoneEventStatus.CONFIRMED,
            recurring = true,
            rrule = "FREQ=WEEKLY;BYDAY=MO",
        )

        val refreshed = refreshedTimeRow(row, event, nowMs = WEEKLY_FIRST)!!

        assertEquals(ReminderRepeat.WEEKLY.wire, refreshed.repeat)
        assertEquals(
            RecurrenceEvaluator.weekdayMask(listOf(DayOfWeek.MONDAY)),
            refreshed.daysMask,
        )
    }

    private fun cancelledPhoneEvent(eventId: String) = PhoneEvent(
        eventId = eventId,
        calendarId = "cal-1",
        title = "Invented cancelled",
        beginMs = WEEKLY_FIRST,
        endMs = WEEKLY_FIRST + 60_000L,
        allDay = false,
        online = false,
        status = PhoneEventStatus.CANCELLED,
        selfStatus = PhoneSelfStatus.ORGANIZER,
        attendees = emptyList(),
        attendeeCount = 0,
        recurring = false,
        availability = PhoneAvailability.FREE,
        kind = PhoneItemKind.REMINDER,
        hasNotes = false,
    )

    // REM-13: the tab validation paths reject an out-of-range radius and battery value before
    // anything is written.
    @Test
    fun `REM-13 tab validation rejects radius and battery values out of range`() {
        val arrive = reminderRow(
            kind = ReminderKind.ARRIVE, lat = 52.09, lon = 5.12, label = "home", radiusM = 400,
        )
        val badRadius = ReminderEditDraft.from(arrive, ReminderEditFamily.CAR_PLACE, zone).copy(radiusText = "10")
        val radiusCheck = validateReminderEdit(badRadius, zone, GOLDEN_LINK_NOW_MS, null)
        assertTrue(radiusCheck is ReminderEditCheck.Invalid)
        assertEquals(
            ReminderEditError.RADIUS_RANGE,
            (radiusCheck as ReminderEditCheck.Invalid).error,
        )

        val battery = reminderRow(kind = ReminderKind.BATTERY_BELOW, value = 20)
        val badBattery = ReminderEditDraft.from(battery, ReminderEditFamily.CAR_PLACE, zone).copy(valueText = "0")
        val batteryCheck = validateReminderEdit(badBattery, zone, GOLDEN_LINK_NOW_MS, null)
        assertTrue(batteryCheck is ReminderEditCheck.Invalid)
        assertEquals(
            ReminderEditError.VALUE_RANGE,
            (batteryCheck as ReminderEditCheck.Invalid).error,
        )
    }

    // REM-17: car-only wording is derived from the row, not assumed from the kind.
    @Test
    fun `REM-17 where derives car only from the row and service view exposes it`() {
        val linked = reminderRow(kind = ReminderKind.TIME, atMs = WEEKLY_FIRST, calendarEventId = "evt-1")
        val carOnly = reminderRow(
            kind = ReminderKind.TIME, atMs = WEEKLY_FIRST, pendingCalendar = true, pendingOpKey = "op-1",
        )
        val carStart = reminderRow(kind = ReminderKind.CAR_START)
        assertEquals("phone calendar", ReminderTextFormat.where(linked))
        assertEquals("car only", ReminderTextFormat.where(carOnly))
        assertEquals(null, ReminderTextFormat.where(carStart))

        val dao = FakeReminderDao()
        val repository = ReminderRepository(dao)
        val gateway: ReminderCalendarGateway = mockk {
            every { phoneZone() } returns zone
            every { nowMs() } returns GOLDEN_LINK_NOW_MS
            every { isConnected() } returns false
        }
        val feed: CarSignalsFeed = mockk { every { latestLocation() } returns null }
        val service = ReminderService(
            repository = repository,
            refs = ReminderRefs(),
            gateway = gateway,
            settings = AssistantSettings(FakeSharedPreferences()),
            feed = feed,
            signals = FakeCarSignals(CarSignals()),
            engine = Provider<AssistantEngine> { mockk<AssistantEngine>(relaxed = true) },
            clock = { GOLDEN_LINK_NOW_MS },
        )
        val store = EntityStore()
        assertEquals("car only", service.view(store, dao.seed(carOnly), 1L).where)
        assertEquals("phone calendar", service.view(store, dao.seed(linked), 2L).where)
    }

    // REM-18: the waiting section holds only pending-delivery rows, oldest first.
    @Test
    fun `REM-18 waiting rows keeps only pending delivery rows oldest first`() {
        val newer = reminderRow(id = 2, pendingDelivery = true, updatedAt = 2_000L)
        val older = reminderRow(id = 3, pendingDelivery = true, updatedAt = 1_000L)
        val settled = reminderRow(id = 1, pendingDelivery = false, updatedAt = 500L)
        assertEquals(listOf(older.id, newer.id), waitingRows(listOf(newer, settled, older)).map { it.id })
    }

    // REM-18: the tab observes the reminders table and wires the waiting section into its state.
    @Test
    fun `REM-18 view model observes the reminders table for the waiting section`() {
        val vmSource = sourceFile(
            "src/main/kotlin/com/bydmate/app/ui/automation/RemindersViewModel.kt",
        ).readText()
        assertTrue(vmSource.contains("invalidationTrackerFlow(\"reminders\")"))
        assertTrue(vmSource.contains("waitingToAnnounce = waitingRows(rows)"))
        val tabSource = sourceFile(
            "src/main/kotlin/com/bydmate/app/ui/automation/RemindersTab.kt",
        ).readText()
        assertTrue(tabSource.contains("section_waiting"))
    }

    // SET-11: steppers move the date across month boundaries and wrap the time at midnight.
    @Test
    fun `SET-11 shiftDate crosses months and shiftTime wraps at midnight`() {
        val row = reminderRow(
            kind = ReminderKind.TIME,
            atMs = java.time.ZonedDateTime.of(2026, 1, 31, 23, 58, 0, 0, zone).toInstant().toEpochMilli(),
            calendarEventId = "evt-1",
        )
        val draft = ReminderEditDraft.from(row, ReminderEditFamily.TIME, zone)
        assertEquals("2026-01-31", draft.dateText)
        assertEquals("2026-02-01", draft.shiftDate(1).dateText)
        assertEquals("2026-01-30", draft.shiftDate(-1).dateText)
        assertEquals("00:03", draft.shiftTime(minutes = 5).timeText)
        assertEquals("23:57", draft.shiftTime(minutes = -1).timeText)
    }

    // SET-11: touch targets meet the 48dp car minimum and the empty state tells the driver how
    // to make a reminder by voice, in both shipped locales.
    @Test
    fun `SET-11 stepper touch targets are at least 48dp and empty state has voice guidance`() {
        assertEquals(48.dp, MIN_TOUCH)
        assertTrue(MIN_TOUCH.value >= 48f)

        val dialogSource = sourceFile(
            "src/main/kotlin/com/bydmate/app/ui/automation/ReminderEditDialog.kt",
        ).readText()
        assertTrue("steppers use the shared minimum touch size", dialogSource.contains("Modifier.size(MIN_TOUCH)"))
        assertTrue("chips use the shared minimum touch size", dialogSource.contains("heightIn(min = MIN_TOUCH)"))

        for (path in listOf(
            "src/main/res/values/strings_v3_reminders_ui.xml",
            "src/main/res/values-en/strings_v3_reminders_ui.xml",
        )) {
            val xml = sourceFile(path).readText()
            val line = xml.lineSequence().firstOrNull { it.contains("assistant_v3_reminders_ui_empty_voice_hint") }
            assertTrue("$path must define the empty-state voice hint", line != null)
            assertTrue(
                "$path hint must mention voice",
                line!!.contains("voice", ignoreCase = true),
            )
        }
    }

    private fun sourceFile(relative: String): File {
        val direct = File(relative)
        if (direct.exists()) return direct
        val prefixed = File("app/$relative")
        assertTrue("missing source file $relative", prefixed.exists())
        return prefixed
    }

    private companion object {
        const val DAY_MS = 86_400_000L

        /** Monday 2026-12-21 09:00 Europe/Amsterdam, the strict fake's first weekly instance. */
        const val WEEKLY_FIRST: Long = 1_797_840_000_000L
    }
}

/**
 * REM-19: a replace retry key is stored with a fingerprint of the content it belongs to, so the
 * same content reuses the key across instances, changed content gets a fresh one, and the
 * reminder text itself never lands in preferences.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ReminderReplaceKeysW13Test {

    @Test
    fun `REM-19 key is stored with its content fingerprint and reused only for that content`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("reminder_replace_keys", Context.MODE_PRIVATE).edit().clear().commit()

        val first = ReminderReplaceKeys(context)
        val keyA = first.keyFor(7L, "Invented title\u0000$WEEKLY_FIRST\u0000FREQ=WEEKLY")
        assertTrue(keyA.isNotBlank())

        // A new instance (tab reopened / process restarted) reuses the key for the same content.
        val reopened = ReminderReplaceKeys(context)
        assertEquals(keyA, reopened.keyFor(7L, "Invented title\u0000$WEEKLY_FIRST\u0000FREQ=WEEKLY"))

        // Changed content never replays the old key.
        val keyB = reopened.keyFor(7L, "Invented other title\u0000$WEEKLY_FIRST\u0000FREQ=WEEKLY")
        assertNotEquals(keyA, keyB)

        // After clear, the next attempt starts fresh even for the original content.
        reopened.clear(7L)
        assertNotEquals(keyA, reopened.keyFor(7L, "Invented title\u0000$WEEKLY_FIRST\u0000FREQ=WEEKLY"))

        // Only the fingerprint is stored; the reminder text must not appear in preferences.
        val prefs = context.getSharedPreferences("reminder_replace_keys", Context.MODE_PRIVATE)
        val stored = prefs.all.values.joinToString()
        assertFalse(stored.contains("Invented"))
    }

    private companion object {
        const val WEEKLY_FIRST: Long = 1_797_840_000_000L
    }
}

/**
 * REM-16: restoring the SETTINGS part from an archive whose schema (version 25) predates the
 * reminders table keeps the live reminders table instead of wiping it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ReminderBackupW13Test {

    @Test
    fun `REM-16 version 25 archive without reminders table keeps live reminders`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = context.cacheDir
        val target = File(dir, "w13-target.db")
        val archive = File(dir, "w13-archive-v25.db")
        listOf(target, archive).forEach { file ->
            File(file.path + "-journal").delete()
            File(file.path + "-wal").delete()
            File(file.path + "-shm").delete()
            file.delete()
        }

        createDatabase(target, withReminders = true, live = true)
        createDatabase(archive, withReminders = false, live = false)

        BackupDatabaseFiles.merge(target, archive, setOf(BackupPart.SETTINGS), AppStrings(context))

        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT text FROM reminders WHERE id = 1", null).use { cursor ->
                assertTrue("live reminder row must survive the merge", cursor.moveToFirst())
                assertEquals("Live invented reminder", cursor.getString(0))
            }
            // The archive's settings rows did replace the live settings rows.
            db.rawQuery("SELECT value FROM settings WHERE key = 'theme'", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("archived", cursor.getString(0))
            }
        }
    }

    private fun createDatabase(file: File, withReminders: Boolean, live: Boolean) {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT)")
            db.execSQL("CREATE TABLE automation_rules (id INTEGER PRIMARY KEY, last_triggered_at INTEGER)")
            db.execSQL("CREATE TABLE places (id INTEGER PRIMARY KEY)")
            db.execSQL("CREATE TABLE tariff_periods (id INTEGER PRIMARY KEY)")
            if (withReminders) {
                db.execSQL("CREATE TABLE reminders (id INTEGER PRIMARY KEY, text TEXT)")
                if (live) {
                    db.execSQL("INSERT INTO reminders (id, text) VALUES (1, 'Live invented reminder')")
                }
            }
            db.execSQL(
                "INSERT INTO settings (key, value) VALUES ('theme', '${if (live) "live" else "archived"}')",
            )
            db.execSQL("INSERT INTO automation_rules (id, last_triggered_at) VALUES (1, 12345)")
        }
    }
}
