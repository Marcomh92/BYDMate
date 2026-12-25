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
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.reminders.FakeReminderDao
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderKind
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
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Reminders tab state: it validates against the phone-aligned clock the engine uses (initiative
 * L9) and tells the screen when phone calendar use is off (deferred M1).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RemindersViewModelTest {

    private val zone: ZoneId = ZoneId.of("Europe/Amsterdam")
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao = FakeReminderDao()
    private val settings = AssistantSettings(FakeSharedPreferences())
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

    private fun at(year: Int): Long =
        ZonedDateTime.of(year, 6, 10, 9, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun viewModel(phoneNowMs: Long): RemindersViewModel {
        val gateway = mockk<ReminderCalendarGateway> {
            every { isConnected() } returns false
            every { linkState } returns MutableStateFlow<LinkState>(LinkState.Disconnected)
            every { nowMs() } returns phoneNowMs
            every { phoneZone() } returns zone
        }
        return RemindersViewModel(
            repository = ReminderRepository(dao),
            service = mockk<ReminderService>(),
            gateway = gateway,
            calendars = mockk(),
            settings = settings,
            memory = mockk<MemoryStore> { coEvery { placeSlotResolved(any()) } returns null },
            savedPlaces = mockk<SavedPlacesPort> {
                coEvery { listSavedPlaces() } returns SavedPlacesOutcome.Places(emptyList())
            },
            database = database,
            context = context,
        ).also { viewModel = it }
    }

    // L9: the phone clock is years ahead of the car's here, so only the right one rejects 2030.
    @Test
    fun `L9 a time that is past on the phone clock is refused`() {
        val row = dao.seed(
            reminderRow(kind = ReminderKind.TIME, atMs = at(2030), pendingCalendar = true, pendingOpKey = "op"),
        )
        val tab = viewModel(phoneNowMs = at(2035))
        tab.openEdit(row)

        tab.updateEdit { it.shiftDate(1) }
        tab.saveEdit()

        assertNotNull(tab.uiState.value.editError)
        assertEquals(at(2030), dao.stored(row.id)!!.atMs)
    }

    @Test
    fun `M1 state says phone calendar use is off`() {
        settings.setLinkUseCalendar(false)
        val tab = viewModel(phoneNowMs = at(2030))

        tab.refresh()

        // The rows load off the main thread; the state follows when they are in.
        val state = runBlocking { withTimeout(10_000L) { tab.uiState.first { !it.loading && !it.refreshing && !it.phoneCalendarOn } } }
        assertFalse(state.phoneCalendarOn)
    }
}
