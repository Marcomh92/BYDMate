package com.bydmate.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.ActiveMute
import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.ContactMatch
import com.bydmate.app.assistant.ports.ContactSearchOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.MessageMutesPort
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Outcome of the contact search behind "Mute a contact". */
sealed interface MuteContactResults {
    /** The query is too short to search. */
    data object Idle : MuteContactResults

    data object Searching : MuteContactResults

    data class Found(val matches: List<ContactMatch>) : MuteContactResults

    data object NothingFound : MuteContactResults

    data object LoadingPhonebook : MuteContactResults

    data object NoPermission : MuteContactResults

    data object Unavailable : MuteContactResults
}

/** The "Mute a contact" search: the typed text, its results and the match awaiting a duration. */
data class MuteContactSearch(
    val query: String = "",
    val results: MuteContactResults = MuteContactResults.Idle,
    val selected: ContactMatch? = null,
)

/**
 * The muted contacts and groups as Settings manages them: the list, the catch-up setting and muting
 * a contact found by search. Contact names and numbers are never logged or traced.
 */
@HiltViewModel
class MutedChatsViewModel @Inject constructor(
    private val mutesPort: MessageMutesPort,
    private val contacts: ContactsPort,
    private val settings: AssistantSettings,
    private val phoneTime: PhoneTimeSource,
) : ViewModel() {

    /** Mutes in force, in the order of [MessageMutesPort.active]. */
    val mutes: StateFlow<List<ActiveMute>> = mutesPort.active

    private val _catchUp = MutableStateFlow(settings.messagesMuteCatchUp())

    /** `assistant_messages_mute_catch_up`. */
    val catchUp: StateFlow<Boolean> = _catchUp.asStateFlow()

    private val _search = MutableStateFlow(MuteContactSearch())

    val search: StateFlow<MuteContactSearch> = _search.asStateFlow()

    private var searchJob: Job? = null

    /** Stores `assistant_messages_mute_catch_up`. */
    fun setCatchUp(enabled: Boolean) {
        settings.setMessagesMuteCatchUp(enabled)
        _catchUp.value = enabled
    }

    /**
     * Takes the typed [query] and, from [MIN_QUERY_CHARS] characters, searches the contacts
     * [SEARCH_DELAY_MS] after the last change. A newer query cancels the one before it.
     */
    fun setQuery(query: String) {
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.length < MIN_QUERY_CHARS) {
            _search.value = MuteContactSearch(query)
            return
        }
        _search.value = MuteContactSearch(query, MuteContactResults.Searching)
        searchJob = viewModelScope.launch {
            delay(SEARCH_DELAY_MS)
            val deadlineMs = System.currentTimeMillis() + SEARCH_TIMEOUT_MS
            val outcome = contacts.search(trimmed, MAX_RESULTS, deadlineMs)
            ensureActive()
            _search.update { it.copy(results = resultsOf(outcome)) }
        }
    }

    /** Marks [match] as the contact whose mute duration is being chosen. */
    fun select(match: ContactMatch) {
        _search.update { it.copy(selected = match) }
    }

    /** Empties the search field and cancels a search in flight. */
    fun clearSearch() {
        setQuery("")
    }

    /**
     * Mutes the selected contact for [duration] and clears the search. When the contact's details
     * cannot be read in time the mute carries no numbers and matches by name only. Leaving the page
     * meanwhile doesn't lose the mute.
     */
    fun muteSelected(duration: MuteDuration) {
        val match = _search.value.selected ?: return
        clearSearch()
        Trace.event(TraceArea.USER, "messages_mute_add", "duration" to duration.wire)
        viewModelScope.launch {
            withContext(NonCancellable) {
                val outcome = withTimeoutOrNull(DETAILS_TIMEOUT_MS) { contacts.details(match.providerId) }
                val numbers = (outcome as? ContactDetailsOutcome.Found)?.contact?.numbers.orEmpty().map { it.number }
                mutesPort.muteContact(match.name, numbers, duration)
            }
        }
    }

    /** Ends the mute [id] now. */
    fun unmute(id: String) {
        Trace.event(TraceArea.USER, "messages_mute_remove")
        mutesPort.unmute(id)
    }

    /**
     * Formats the end of a timed mute, [untilMs] in phone-aligned epoch milliseconds, as a time in
     * the phone's zone, preceded by the date when that is not today.
     */
    fun formatUntil(untilMs: Long, is24Hour: Boolean, locale: Locale): String {
        val zone = phoneTime.calendarZone()
        val until = Instant.ofEpochMilli(untilMs).atZone(zone)
        val today = Instant.ofEpochMilli(phoneTime.phoneNowMs()).atZone(zone).toLocalDate()
        val timePattern = if (is24Hour) "HH:mm" else "h:mm a"
        val pattern = if (until.toLocalDate() == today) timePattern else "d MMM, $timePattern"
        return until.format(DateTimeFormatter.ofPattern(pattern, locale))
    }

    private fun resultsOf(outcome: ContactSearchOutcome): MuteContactResults = when (outcome) {
        is ContactSearchOutcome.Matches -> {
            val named = outcome.matches.filter { it.name.isNotBlank() }.take(MAX_RESULTS)
            if (named.isEmpty()) MuteContactResults.NothingFound else MuteContactResults.Found(named)
        }
        ContactSearchOutcome.Loading -> MuteContactResults.LoadingPhonebook
        is ContactSearchOutcome.Failure -> if (outcome.reason == PortFailure.PERMISSION_DENIED) {
            MuteContactResults.NoPermission
        } else {
            MuteContactResults.Unavailable
        }
    }

    private companion object {
        const val MIN_QUERY_CHARS = 2
        const val MAX_RESULTS = 8
        const val SEARCH_DELAY_MS = 300L

        // A cold Bluetooth phonebook takes longer than a voice turn allows; the page can wait.
        const val SEARCH_TIMEOUT_MS = 15_000L
        const val DETAILS_TIMEOUT_MS = 5_000L
    }
}
