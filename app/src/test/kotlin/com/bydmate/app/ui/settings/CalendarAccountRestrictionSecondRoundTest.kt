package com.bydmate.app.ui.settings

import com.bydmate.app.assistant.capabilities.calendar.CalendarWriteLabels
import com.bydmate.app.assistant.capabilities.calendar.phoneCalendar
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.phonelink.PhoneCalendar
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test

/** Second take-over round, F2 (calendar): Full on one calendar keeps unseen ones limited. */
class CalendarAccountRestrictionSecondRoundTest {

    private val personal = phoneCalendar(calendarId = "cal-1", name = "Personal")
    private val work = phoneCalendar(calendarId = "cal-2", name = "Work")
    private val account = CalendarWriteLabels.accountKey(personal)
    private val viewModel = mockk<SettingsViewModel>(relaxed = true)

    /** The chip handler's private helper; the page offers no seam below a full Compose screen. */
    private fun pickFull(state: SettingsUiState, calendar: PhoneCalendar) {
        val method = Class.forName("com.bydmate.app.ui.settings.SettingsAssistantCalendarPageKt")
            .declaredMethods.single { it.name == "updateAccountRestriction" }
        method.isAccessible = true
        method.invoke(null, state, listOf(personal, work), calendar, CalendarDetailLevel.FULL, viewModel)
    }

    @Test
    fun `F2 picking Full on one calendar of a restricted account keeps the account restricted`() {
        pickFull(SettingsUiState(calendarRestrictedAccounts = setOf(account)), personal)

        verify { viewModel.setCalendarAccountRestricted(account, true) }
    }

    @Test
    fun `F2 the restriction is lifted once every calendar of the account shows Full`() {
        val state = SettingsUiState(
            calendarRestrictedAccounts = setOf(account),
            calendarDetailLevels = mapOf("cal-2" to CalendarDetailLevel.FULL),
        )

        pickFull(state, personal)

        verify { viewModel.setCalendarAccountRestricted(account, false) }
    }
}
