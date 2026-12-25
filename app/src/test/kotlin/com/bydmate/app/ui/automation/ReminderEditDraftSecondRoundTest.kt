package com.bydmate.app.ui.automation

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.SavedPlacesOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.reminders.FakeReminderDao
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.data.reminders.reminderRow
import com.bydmate.app.phonelink.LinkState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Second take-over round, L-g: a phone series saved as one-time moves to its next occurrence. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ReminderEditDraftSecondRoundTest {

    private val zone: ZoneId = ZoneId.of("Europe/Amsterdam")
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao = FakeReminderDao()
    private lateinit var database: AppDatabase
    private var viewModel: RemindersViewModel? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        viewModel?.viewModelScope?.cancel()
        database.close()
        Dispatchers.resetMain()
    }

    private fun at(day: Int, hour: Int): Long =
        ZonedDateTime.of(2026, 12, day, hour, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun viewModel(nowMs: Long): RemindersViewModel {
        val gateway = mockk<ReminderCalendarGateway> {
            every { isConnected() } returns false
            every { linkState } returns MutableStateFlow<LinkState>(LinkState.Disconnected)
            every { nowMs() } returns nowMs
            every { phoneZone() } returns zone
        }
        return RemindersViewModel(
            repository = ReminderRepository(dao),
            service = mockk(),
            gateway = gateway,
            calendars = mockk(),
            settings = AssistantSettings(FakeSharedPreferences()),
            memory = mockk<MemoryStore> { coEvery { placeSlotResolved(any()) } returns null },
            savedPlaces = mockk<SavedPlacesPort> {
                coEvery { listSavedPlaces() } returns SavedPlacesOutcome.Places(emptyList())
            },
            database = database,
            context = context,
        ).also { viewModel = it }
    }

    @Test
    fun `L-g a daily series saved as one-time without a new date lands on the next occurrence`() {
        val row = dao.seed(
            reminderRow(
                kind = ReminderKind.TIME,
                atMs = at(1, 9),
                rrule = "FREQ=DAILY",
                repeat = ReminderRepeat.DAILY,
                pendingCalendar = true,
                pendingOpKey = "op",
            ),
        )
        val tab = viewModel(nowMs = at(21, 12))
        tab.openEdit(row)

        tab.updateEdit { it.copy(repeat = ReminderRepeat.ONCE) }
        tab.saveEdit()
        runBlocking { withTimeout(10_000L) { tab.uiState.first { !it.saving } } }

        assertNull(tab.uiState.value.editError)
        assertEquals(at(22, 9), dao.stored(row.id)!!.atMs)
        assertNull(dao.stored(row.id)!!.rrule)
    }

    @Test
    fun `L-g a date the driver chose or a rule the car cannot read is left alone`() {
        val draft = ReminderEditDraft(
            rowId = 1,
            family = ReminderEditFamily.TIME,
            kind = ReminderKind.TIME,
            text = "Invented reminder",
            dateText = "2026-12-01",
            timeText = "09:00",
            repeat = ReminderRepeat.ONCE,
            daysMask = 0,
            label = "",
            lat = null,
            lon = null,
            placeId = null,
            radiusText = "",
            valueText = "",
            storedRepeat = ReminderRepeat.DAILY,
            storedRrule = "FREQ=DAILY",
        )
        val now = at(21, 12)

        val moved = draft.copy(dateText = "2026-12-05")
        assertEquals("2026-12-05", moved.onNextOccurrence(zone, now).dateText)
        val unreadable = draft.copy(storedRrule = "FREQ=SECONDLY;BYSETPOS=2")
        assertEquals("2026-12-01", unreadable.onNextOccurrence(zone, now).dateText)
    }
}
