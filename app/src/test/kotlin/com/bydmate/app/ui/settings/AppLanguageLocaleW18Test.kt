package com.bydmate.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.ui.assistant.AndroidCardTextProvider
import com.bydmate.app.util.appLocalizedContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W-18 / SET-13 + SET-08 (behavioral, Robolectric): the unknown-caller label and the
 * reminder-card trigger/where lines follow the app's selected language, not the head-unit
 * system locale (simulated English via `qualifiers = "en"`), while driver/model-supplied
 * text (the reminder text) stays verbatim.
 *
 * Break vectors: the announcer resolving `assistant_calls_unknown_caller` through the bare
 * `@ApplicationContext` (the unit always renders the system language), a language switch
 * in Settings not applying to the next card (cached resources), and translated template
 * text leaking into the model-supplied primary line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class AppLanguageLocaleW18Test {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        LocalePreferences(ctx).setLanguage("en")
    }

    private fun unknownCaller(): String =
        ctx.appLocalizedContext().getString(R.string.assistant_calls_unknown_caller)

    @Test fun `SET-13 unknown caller follows the app language not the system locale`() {
        LocalePreferences(ctx).setLanguage("en")
        assertEquals("Unknown caller", unknownCaller())

        LocalePreferences(ctx).setLanguage("ru")
        assertEquals("Неизвестный звонящий", unknownCaller())

        // Anti-vacuity: the bare application context still resolves in the system
        // locale (English), so the Russian result above came from the app-language
        // wrapper the announcer uses — not from the environment.
        assertEquals("Unknown caller", ctx.getString(R.string.assistant_calls_unknown_caller))
    }

    @Test fun `SET-13 announcer resolves the label through the app-localized context`() {
        val source = java.io.File(
            listOf(
                "app/src/main/kotlin/com/bydmate/app/assistant/services/IncomingCallAnnouncer.kt",
                "src/main/kotlin/com/bydmate/app/assistant/services/IncomingCallAnnouncer.kt",
            ).first { java.io.File(it).isFile },
        ).readText()
        assertTrue(
            "the label must go through appLocalizedContext() off the application context",
            source.contains(
                "context.appLocalizedContext().getString(R.string.assistant_calls_unknown_caller)",
            ),
        )
        assertFalse(
            "a bare context.getString would render in the head-unit system locale",
            source.contains("val unknownCaller = context.getString"),
        )
    }

    private fun reminderCard(): com.bydmate.app.assistant.cards.EntityCard {
        val reminder = Entity.Reminder(
            ref = EntityRef.of(EntityKind.REMINDER, 3),
            level = EntityLevel.SUMMARY,
            provenance = Provenance("reminders", "model", 1L),
            text = "Buy milk whenever",
            trigger = "arriving home",
            where = "car only",
        )
        return EntityCardFactory(text = AndroidCardTextProvider(ctx))
            .reminderCard("c-set08", reminder, fired = false)
    }

    @Test fun `SET-08 reminder trigger and where render in the app language`() {
        LocalePreferences(ctx).setLanguage("en")
        val enCard = reminderCard()
        assertEquals("Reminder", enCard.title)
        assertEquals(listOf("Arriving home · car only"), enCard.secondaryLines)
        // Model-supplied text stays as-is in both languages.
        assertEquals("Buy milk whenever", enCard.primaryLine)

        LocalePreferences(ctx).setLanguage("ru")
        val ruCard = reminderCard()
        assertEquals("Напоминание", ruCard.title)
        assertEquals(listOf("По прибытии домой · только в машине"), ruCard.secondaryLines)
        assertEquals("Buy milk whenever", ruCard.primaryLine)
        assertFalse(ruCard.title == enCard.title)
    }
}
