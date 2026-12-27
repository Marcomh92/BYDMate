package com.bydmate.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.fakes.FakeContactsPort
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.ActiveMute
import com.bydmate.app.assistant.ports.ContactDetailsRecord
import com.bydmate.app.assistant.ports.MessageMutesPort
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.PortFailure
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Settings -> Muted chats: search and muting a found contact.
 *
 * Adversary angles: a stale search or selection muting the wrong person, a mute lost because the
 * page was left or the phone did not answer, and an end time shown on the wrong day.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MutedChatsViewModelTest {

    private data class Muted(val name: String, val numbers: List<String>, val duration: MuteDuration)

    private class FakeMutesPort : MessageMutesPort {
        override val active = MutableStateFlow<List<ActiveMute>>(emptyList())
        val muted = mutableListOf<Muted>()
        val unmuted = mutableListOf<String>()

        override fun muteContact(name: String, numbers: List<String>, duration: MuteDuration) {
            muted += Muted(name, numbers, duration)
        }

        override fun unmute(id: String) {
            unmuted += id
        }
    }

    private class FakePhoneTime(var zone: ZoneId, var nowMs: Long) : PhoneTimeSource {
        override fun phoneNowMs(): Long = nowMs
        override fun elapsedRealtimeMs(): Long = 0L
        override fun calendarZone(): ZoneId = zone
    }

    // Unconfined like Dispatchers.Main.immediate: a launch on the main thread starts at once.
    private val dispatcher = UnconfinedTestDispatcher()
    private val port = FakeMutesPort()
    private val contacts = FakeContactsPort(
        listOf(
            contact("1", "Jan Bakker", "+31611111111", "+31201111111"),
            contact("2", "Jan Visser", "+31622222222"),
            contact("3", "Anna de Vries", "+31633333333"),
        ),
    )
    private val preferences = FakeSharedPreferences()
    private val settings = AssistantSettings(preferences)
    private val phoneTime = FakePhoneTime(ZoneOffset.ofHours(5), at(2026, 12, 27, 9, 0))

    private fun contact(id: String, name: String, vararg numbers: String) =
        ContactDetailsRecord(id, name, numbers.map { Entity.ContactNumber(label = null, number = it) })

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).toInstant(ZoneOffset.ofHours(5)).toEpochMilli()

    private fun viewModel() = MutedChatsViewModel(port, contacts, settings, phoneTime)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun test(body: suspend TestScope.() -> Unit) = runTest(dispatcher) { body() }

    private fun TestScope.wait(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun MutedChatsViewModel.found(): List<String> =
        (search.value.results as MuteContactResults.Found).matches.map { it.name }

    private fun TestScope.searchAndSelect(viewModel: MutedChatsViewModel, query: String, name: String) {
        viewModel.setQuery(query)
        wait(300)
        val matches = (viewModel.search.value.results as MuteContactResults.Found).matches
        viewModel.select(matches.single { it.name == name })
    }

    @Test
    fun `the search runs 300 ms after the last keystroke, not before`() = test {
        val viewModel = viewModel()

        viewModel.setQuery("ja")
        wait(299)
        assertTrue(contacts.searchQueries.isEmpty())
        assertEquals(MuteContactResults.Searching, viewModel.search.value.results)
        wait(1)

        assertEquals(listOf("ja"), contacts.searchQueries.map { it.first })
        assertEquals(listOf("Jan Bakker", "Jan Visser"), viewModel.found())
    }

    @Test
    fun `typing on postpones the search to the newest text`() = test {
        val viewModel = viewModel()

        viewModel.setQuery("an")
        wait(200)
        viewModel.setQuery("ann")
        wait(299)
        assertTrue(contacts.searchQueries.isEmpty())
        wait(1)

        assertEquals(listOf("ann"), contacts.searchQueries.map { it.first })
    }

    @Test
    fun `a slow answer for an older query never replaces the newer one`() = test {
        val viewModel = viewModel()
        contacts.searchDelayMs = 1_000
        viewModel.setQuery("anna")
        wait(500)

        contacts.searchDelayMs = 100
        viewModel.setQuery("jan")
        advanceUntilIdle()

        assertEquals("jan", viewModel.search.value.query)
        assertEquals(listOf("Jan Bakker", "Jan Visser"), viewModel.found())
    }

    @Test
    fun `fewer than two characters search nothing and drop the pending search`() = test {
        val viewModel = viewModel()
        viewModel.setQuery("an")

        for (short in listOf("a", " a ", "  ", "")) {
            viewModel.setQuery(short)
            advanceUntilIdle()

            assertEquals(short, viewModel.search.value.query)
            assertEquals(MuteContactResults.Idle, viewModel.search.value.results)
        }
        assertTrue(contacts.searchQueries.isEmpty())
    }

    private fun TestScope.resultsFor(query: String): MuteContactResults {
        val viewModel = viewModel()
        viewModel.setQuery(query)
        wait(300)
        return viewModel.search.value.results
    }

    @Test
    fun `no match is told as nothing found`() = test {
        assertEquals(MuteContactResults.NothingFound, resultsFor("zz"))
    }

    @Test
    fun `a phonebook still loading is told as loading`() = test {
        contacts.loading = true

        assertEquals(MuteContactResults.LoadingPhonebook, resultsFor("jan"))
    }

    @Test
    fun `a missing permission and an unreachable phonebook are told apart`() = test {
        contacts.failure = PortFailure.PERMISSION_DENIED
        assertEquals(MuteContactResults.NoPermission, resultsFor("jan"))

        contacts.failure = PortFailure.UNAVAILABLE
        assertEquals(MuteContactResults.Unavailable, resultsFor("jan"))
    }

    @Test
    fun `muting takes the chosen contact's numbers and clears the search`() = test {
        val viewModel = viewModel()
        searchAndSelect(viewModel, "jan", "Jan Visser")

        viewModel.muteSelected(MuteDuration.FOUR_HOURS)
        viewModel.muteSelected(MuteDuration.ALWAYS)
        advanceUntilIdle()

        assertEquals(listOf(Muted("Jan Visser", listOf("+31622222222"), MuteDuration.FOUR_HOURS)), port.muted)
        assertEquals(MuteContactSearch(), viewModel.search.value)
    }

    @Test
    fun `typing again forgets the chosen contact`() = test {
        val viewModel = viewModel()
        searchAndSelect(viewModel, "jan", "Jan Bakker")

        viewModel.setQuery("anna")
        advanceUntilIdle()
        viewModel.muteSelected(MuteDuration.ALWAYS)
        advanceUntilIdle()

        assertNull(viewModel.search.value.selected)
        assertTrue(port.muted.isEmpty())
    }

    @Test
    fun `failed details mute by name alone`() = test {
        val viewModel = viewModel()
        searchAndSelect(viewModel, "jan", "Jan Bakker")
        contacts.detailsFailure = PortFailure.UNAVAILABLE

        viewModel.muteSelected(MuteDuration.TRIP)
        advanceUntilIdle()

        assertEquals(listOf(Muted("Jan Bakker", emptyList(), MuteDuration.TRIP)), port.muted)
    }

    @Test
    fun `details slower than five seconds mute by name alone`() = test {
        val viewModel = viewModel()
        searchAndSelect(viewModel, "jan", "Jan Bakker")
        contacts.detailsDelayMs = 60_000

        viewModel.muteSelected(MuteDuration.ONE_HOUR)
        wait(4_999)
        assertTrue(port.muted.isEmpty())
        wait(1)

        assertEquals(listOf(Muted("Jan Bakker", emptyList(), MuteDuration.ONE_HOUR)), port.muted)
    }

    @Test
    fun `leaving the page right after choosing still stores the mute`() = test {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = viewModel() as T
        }
        val viewModel = ViewModelProvider(store, factory)[MutedChatsViewModel::class.java]
        searchAndSelect(viewModel, "anna", "Anna de Vries")
        contacts.detailsDelayMs = 1_000

        viewModel.muteSelected(MuteDuration.TWELVE_HOURS)
        store.clear()
        advanceUntilIdle()

        assertEquals(listOf(Muted("Anna de Vries", listOf("+31633333333"), MuteDuration.TWELVE_HOURS)), port.muted)
    }

    @Test
    fun `remove ends exactly that mute`() {
        viewModel().unmute("m2")

        assertEquals(listOf("m2"), port.unmuted)
    }

    @Test
    fun `the catch-up switch is on by default and stored`() {
        val viewModel = viewModel()
        assertEquals(true, viewModel.catchUp.value)

        viewModel.setCatchUp(false)

        assertEquals(false, viewModel.catchUp.value)
        assertEquals(false, AssistantSettings(preferences).messagesMuteCatchUp())
        assertEquals(false, viewModel().catchUp.value)
    }

    @Test
    fun `an end time today is the time alone, in 24 and 12 hour form`() {
        val until = at(2026, 12, 27, 14, 30)

        assertEquals("14:30", viewModel().formatUntil(until, is24Hour = true, locale = Locale.US))
        assertEquals("2:30 PM", viewModel().formatUntil(until, is24Hour = false, locale = Locale.US))
    }

    @Test
    fun `an end time on another day of the phone's zone carries the date`() {
        // 01:00 on the 28th in the phone's zone is still the 27th in UTC.
        val until = at(2026, 12, 28, 1, 0)

        assertEquals("28 Dec, 01:00", viewModel().formatUntil(until, is24Hour = true, locale = Locale.US))
        assertEquals("28 Dec, 1:00 AM", viewModel().formatUntil(until, is24Hour = false, locale = Locale.US))
    }
}
