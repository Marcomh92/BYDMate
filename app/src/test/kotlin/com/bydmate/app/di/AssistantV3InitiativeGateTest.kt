package com.bydmate.app.di

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.testkit.p13Settings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * W-03 / TST-5: the proactive feature gate is the production `proactiveEnabled` of
 * [AssistantV3InitiativeModule] — the exact lambda `provideInitiativeEngine` hands to the
 * engine — not a copy of its table. The gate is a private module function, so it is invoked
 * reflectively on the production singleton; if the module renames or re-signatures it, this
 * test fails loudly instead of silently testing a duplicate.
 *
 * Adversary angles: every P2 kind off and on, the briefing's two non-OFF modes, and the two
 * kinds that must stay enabled even with every proactive switch off (reminders, message
 * read-outs are the driver's own content, plan D-3/AV-21).
 */
class AssistantV3InitiativeGateTest {

    private lateinit var settings: AssistantSettings

    @Before fun setUp() {
        settings = p13Settings()
    }

    private fun enabled(kind: InitiativeKind): Boolean {
        val moduleClass = AssistantV3InitiativeModule::class.java
        val instance = moduleClass.getDeclaredField("INSTANCE").get(null)
        val gate = moduleClass.getDeclaredMethod(
            "proactiveEnabled",
            AssistantSettings::class.java,
            InitiativeKind::class.java,
        )
        gate.isAccessible = true
        return gate.invoke(instance, settings, kind) as Boolean
    }

    private fun allOff() {
        settings.setProactiveBriefing(ProactiveBriefing.OFF)
        settings.setProactiveLeave(false)
        settings.setProactiveLate(false)
        settings.setProactiveBreak(false)
        settings.setProactiveClosing(false)
        settings.setProactiveWeather(false)
        settings.setProactiveArrivalSummary(false)
    }

    @Test fun `every proactive kind is off when its switch is off`() {
        allOff()

        for (kind in listOf(
            InitiativeKind.BRIEFING,
            InitiativeKind.LEAVE_TIME,
            InitiativeKind.RUNNING_LATE,
            InitiativeKind.BREAK,
            InitiativeKind.CLOSING_TIME,
            InitiativeKind.DESTINATION_WEATHER,
            InitiativeKind.ARRIVAL_SUMMARY,
        )) {
            assertFalse(kind.name, enabled(kind))
        }
    }

    @Test fun `reminders and message reading stay enabled with everything off`() {
        allOff()

        assertTrue(enabled(InitiativeKind.REMINDER))
        assertTrue(enabled(InitiativeKind.MESSAGE_READING))
    }

    @Test fun `each switch enables exactly its own kind`() {
        allOff()
        settings.setProactiveLeave(true)
        assertTrue(enabled(InitiativeKind.LEAVE_TIME))
        assertFalse(enabled(InitiativeKind.RUNNING_LATE))

        settings.setProactiveLate(true)
        assertTrue(enabled(InitiativeKind.RUNNING_LATE))

        settings.setProactiveBreak(true)
        assertTrue(enabled(InitiativeKind.BREAK))
        assertFalse(enabled(InitiativeKind.CLOSING_TIME))

        settings.setProactiveClosing(true)
        assertTrue(enabled(InitiativeKind.CLOSING_TIME))
        assertFalse(enabled(InitiativeKind.DESTINATION_WEATHER))

        settings.setProactiveWeather(true)
        assertTrue(enabled(InitiativeKind.DESTINATION_WEATHER))
        assertFalse(enabled(InitiativeKind.ARRIVAL_SUMMARY))

        settings.setProactiveArrivalSummary(true)
        assertTrue(enabled(InitiativeKind.ARRIVAL_SUMMARY))
    }

    @Test fun `briefing is enabled in both non-off modes and only those`() {
        settings.setProactiveBriefing(ProactiveBriefing.OFF)
        assertFalse(enabled(InitiativeKind.BRIEFING))

        settings.setProactiveBriefing(ProactiveBriefing.FIRST_DRIVE)
        assertTrue(enabled(InitiativeKind.BRIEFING))

        settings.setProactiveBriefing(ProactiveBriefing.EVERY_DRIVE)
        assertTrue(enabled(InitiativeKind.BRIEFING))
    }
}
