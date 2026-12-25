package com.bydmate.app.ui.assistant

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.agent.nav.APPOINTMENT_ROUTE_LABEL
import com.bydmate.app.agent.nav.DESTINATION_ROUTE_LABEL
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.cards.ProposalArguments
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.util.localizedContext
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Calendar words on cards follow the app language, not the JVM default locale (take-over L12, ui
 * M2 and M3), and the neutral place labels of reminders are shown as the Reminders tab shows them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AndroidCardTextProviderCalendarTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val provider = AndroidCardTextProvider(context)
    private lateinit var defaultLocale: Locale

    @Before
    fun setUp() {
        defaultLocale = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
    }

    @After
    fun tearDown() {
        Locale.setDefault(defaultLocale)
    }

    private fun language(tag: String) = LocalePreferences(context).setLanguage(tag)

    private fun isCyrillic(text: String): Boolean =
        text.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.CYRILLIC }

    @Test
    fun `repeat words and the busy label are in the app language`() {
        language("ru")

        listOf("daily", "weekdays", "weekly", "monthly", "yearly", "repeating", "every 2 weeks").forEach { label ->
            val shown = provider.eventRepeatLabel(label)
            assertTrue("$label -> $shown", isCyrillic(shown))
        }
        assertTrue(isCyrillic(provider.busyLabel()))
        assertTrue(provider.eventRepeatLabel("every 3 days").contains("3"))
    }

    @Test
    fun `a calendar card names the day in the app language and hides the busy title word`() {
        language("ru")
        val zone = ZoneId.of("Europe/Amsterdam")
        val start = LocalDateTime.of(2026, 12, 22, 10, 0).atZone(zone)
        val args = JSONObject()
            .put(ProposalArguments.ACTION, "delete")
            .put(ProposalArguments.TITLE, "Busy")
            .put(ProposalArguments.START_MS, start.toInstant().toEpochMilli())
            .put(ProposalArguments.END_MS, start.plusHours(1).toInstant().toEpochMilli())
        val proposal = Proposal(
            id = "p1",
            action = SensitiveActionKind.CALENDAR_WRITE,
            target = ActionTarget.CalendarWrite(key = "k"),
            turnId = 1L,
            stagedAtMs = 0L,
            normalizedArguments = args.toString(),
        )

        val card = ConfirmationCardFactory(text = provider, zone = { zone }).card("k1", proposal, EntityStore())!!

        val lines = card.targetLine.orEmpty().split("\n")
        assertEquals(provider.busyLabel(), lines[0])
        val russianDay = DateTimeFormatter.ofPattern("EEE", Locale.forLanguageTag("ru")).format(start)
        assertTrue("day in Russian: ${lines[1]}", lines[1].contains(russianDay, ignoreCase = true))
    }

    @Test
    fun `neutral place labels use the words of the reminders tab`() {
        listOf("en", "ru").forEach { tag ->
            language(tag)
            val strings = context.localizedContext(tag).resources
            val appointment = strings.getString(R.string.assistant_v3_reminders_ui_place_appointment)
            val destination = strings.getString(R.string.assistant_v3_reminders_ui_place_destination)

            val arriving = provider.reminderTriggerDisplay("arriving at $APPOINTMENT_ROUTE_LABEL")
            val leaving = provider.reminderTriggerDisplay("leaving $DESTINATION_ROUTE_LABEL")

            assertTrue("$tag: $arriving", arriving.contains(appointment))
            assertTrue("$tag: $leaving", leaving.contains(destination))
            assertEquals(appointment, provider.reminderWhereDisplay(APPOINTMENT_ROUTE_LABEL))
            if (tag == "ru") {
                assertFalse(arriving, arriving.contains(APPOINTMENT_ROUTE_LABEL))
                assertFalse(leaving, leaving.contains(DESTINATION_ROUTE_LABEL))
            }
        }
        language("en")
        assertTrue(provider.reminderTriggerDisplay("arriving at Gym").contains("Gym"))
    }
}
