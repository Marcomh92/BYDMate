package com.bydmate.app.ui.settings

import androidx.lifecycle.ViewModel
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.PhoneCalendar
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

/**
 * Read-only phone-link state for the Assistant v3 settings subpages: the phone's persisted
 * capability snapshot from the last `session.hello` or `session.status` (AV-22), the link state
 * and the cached phone calendars.
 *
 * Kept separate from [SettingsViewModel] so its constructor and test construction stay unchanged;
 * the settings values themselves live in [SettingsViewModel] through `AssistantSettings`.
 */
@HiltViewModel
class AssistantV3LinkViewModel @Inject constructor(
    linkClient: LinkClient,
    private val calendarCache: LinkCalendarCache,
) : ViewModel() {

    /** The phone's last reported capabilities, also persisted for tool availability. */
    val capabilities: StateFlow<LinkCapabilities> = linkClient.capabilities

    /** Current link state (Unpaired / Disconnected / Connecting / Connected / Error). */
    val linkState: StateFlow<LinkState> = linkClient.state

    /** The phone's calendars from the in-memory cache; empty until the phone reported them. */
    val calendars: StateFlow<List<PhoneCalendar>> = calendarCache.calendars

    /** Asks the calendar cache for a throttled refresh when it has no calendars yet. */
    fun requestCalendarsIfEmpty() {
        if (calendarCache.calendars.value.isEmpty()) {
            calendarCache.requestRefresh()
        }
    }
}
