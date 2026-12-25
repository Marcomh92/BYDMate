package com.bydmate.app

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W-05 / SET-16: the corrected Russian strings are present in the shipped resources
 * (`values/` is the Russian source of truth, PAT-005), read back through Android resource
 * resolution under a Russian configuration — and the old wrong wordings are gone:
 * - capability-ready must say the phone GRANTED it, not that something was "received"
 *   ("Получено на телефоне" is the old wrong text);
 * - the running-late setting title is the noun "Опоздание", not the second-person
 *   "Опаздываете";
 * - the weekday-reminder error sentence names Monday-to-Friday anchoring explicitly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class V3RussianStringCorrectionsSet16Test {

    private fun contextFor(languageTag: String): Context {
        val configuration = Configuration().apply {
            setLocale(Locale.forLanguageTag(languageTag))
        }
        return ApplicationProvider.getApplicationContext<Context>().createConfigurationContext(configuration)
    }

    private fun russian(id: Int): String = contextFor("ru").getString(id)

    @Test fun `capability ready says granted on the phone in russian`() {
        val russianText = russian(R.string.settings_v3_capability_ready)

        assertEquals("Разрешено на телефоне", russianText)
        assertNotEquals("Получено на телефоне", russianText)
    }

    @Test fun `running late title is a noun in russian`() {
        val title = russian(R.string.settings_v3_proactive_late_title)

        assertEquals("Опоздание", title)
        assertNotEquals("Опаздываете", title)
    }

    @Test fun `weekday reminder sentence anchors monday to friday in russian`() {
        assertEquals(
            "Напоминание по будням должно начинаться в будний день — с понедельника по пятницу.",
            russian(R.string.assistant_v3_reminders_ui_error_weekdays_start),
        )
    }

    @Test fun `english counterparts stay intact`() {
        val english = contextFor("en")

        assertEquals("Granted on the phone", english.getString(R.string.settings_v3_capability_ready))
        assertEquals("Running late", english.getString(R.string.settings_v3_proactive_late_title))
        assertEquals(
            "A weekdays reminder runs Monday to Friday — choose a weekday.",
            english.getString(R.string.assistant_v3_reminders_ui_error_weekdays_start),
        )
    }
}
