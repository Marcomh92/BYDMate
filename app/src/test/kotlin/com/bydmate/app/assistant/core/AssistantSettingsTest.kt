package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AssistantSettings defaults, clamping and one-time migrations (Section 4.20, P1-U4/P1-U5). */
class AssistantSettingsTest {

    private fun repoReturning(value: String): SettingsRepository {
        val repo = mockk<SettingsRepository>()
        coEvery { repo.getString(any(), any()) } returns value
        return repo
    }

    @Test
    fun `defaults match the settings table`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        assertEquals(10, settings.idleMinutes())
        assertEquals(8, settings.followUpSeconds())
        assertEquals(15, settings.cardSeconds())
        assertEquals(30, settings.memoryMaxFacts())
        assertTrue(settings.waitCueEnabled())
        assertTrue(settings.proactiveMemory())
        assertTrue(settings.cardsEnabled())
        assertTrue(settings.earlierTodayEnabled())
        assertTrue(settings.announceCalls())
        assertFalse(settings.confirmAllCalls())
        assertEquals(ReplyStyle.BRIEF, settings.replyStyle())
        assertEquals(CardTextSize.STANDARD, settings.cardTextSize())
        assertEquals(ReasoningEffort.MINIMAL, settings.reasoningEffortSetting())
    }

    @Test
    fun `idle minutes clamp into range on read and write`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        assertEquals(60, settings.setIdleMinutes(600))
        assertEquals(2, settings.setIdleMinutes(0))
        assertEquals(2, AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_IDLE_MINUTES, 1)).idleMinutes())
        assertEquals(60, AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_IDLE_MINUTES, 99)).idleMinutes())
    }

    @Test
    fun `follow up and card seconds normalize to the offered values`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        assertEquals(8, settings.setFollowUpSeconds(3))
        assertEquals(8, settings.setFollowUpSeconds(99))
        assertEquals(0, settings.setFollowUpSeconds(0))
        assertEquals(5, settings.setFollowUpSeconds(5))
        assertEquals(15, settings.setCardSeconds(99))
        assertEquals(15, settings.setCardSeconds(7))
        assertEquals(10, settings.setCardSeconds(10))
    }

    @Test
    fun `memory fact limit clamps between five and fifty`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        assertEquals(5, settings.setMemoryMaxFacts(1))
        assertEquals(50, settings.setMemoryMaxFacts(500))
        assertEquals(30, settings.setMemoryMaxFacts(30))
    }

    @Test
    fun `card ttl adds ten seconds for lists and confirmations`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        assertEquals(15_000L, settings.cardTtlMs(isListOrConfirmation = false))
        assertEquals(25_000L, settings.cardTtlMs(isListOrConfirmation = true))
    }

    @Test
    fun `typed readers accept strings and reject wrong types`() {
        val fromString = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_IDLE_MINUTES, "12"))
        assertEquals(12, fromString.idleMinutes())

        val fromIntBool = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_CARDS, 1))
        assertTrue("integer 1 is not a boolean pref; default (on) applies", fromIntBool.cardsEnabled())

        val fromStringBool = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_CARDS, "false"))
        assertFalse(fromStringBool.cardsEnabled())
    }

    @Test
    fun `reasoning effort falls back to minimal for unknown values`() = runTest {
        val unknown = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_REASONING_EFFORT, "turbo"))
        assertEquals("minimal", unknown.reasoningEffort())
        val low = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_REASONING_EFFORT, "low"))
        assertEquals("low", low.reasoningEffort())
    }

    @Test
    fun `model facing signature tracks only model facing keys`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        val before = settings.modelFacingSignature()
        settings.setIdleMinutes(20)
        settings.setCardSeconds(20)
        assertEquals(before, settings.modelFacingSignature())

        settings.setCardsEnabled(false)
        assertTrue(settings.modelFacingSignature() != before)
    }

    @Test
    fun `idle migration converts legacy seconds to minutes once`() = runTest {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs, repoReturning("2700"))

        settings.migrateIfNeeded()

        assertEquals(45, settings.idleMinutes())
        assertTrue(prefs.getBoolean(AssistantSettings.KEY_IDLE_MINUTES_MIGRATED, false))
    }

    @Test
    fun `idle migration keeps an existing new value and still marks done`() = runTest {
        val prefs = FakeSharedPreferences().seed(AssistantSettings.KEY_IDLE_MINUTES, 5)
        val settings = AssistantSettings(prefs, repoReturning("2700"))

        settings.migrateIfNeeded()

        assertEquals(5, settings.idleMinutes())
        assertTrue(prefs.getBoolean(AssistantSettings.KEY_IDLE_MINUTES_MIGRATED, false))
    }

    @Test
    fun `idle migration rounds up and clamps tiny legacy values`() = runTest {
        val ninetySeconds = AssistantSettings(FakeSharedPreferences(), repoReturning("90"))
        ninetySeconds.migrateIfNeeded()
        assertEquals(2, ninetySeconds.idleMinutes())

        val huge = AssistantSettings(FakeSharedPreferences(), repoReturning("999999"))
        huge.migrateIfNeeded()
        assertEquals(60, huge.idleMinutes())
    }

    @Test
    fun `idle migration without a repository never marks done`() = runTest {
        val prefs = FakeSharedPreferences()
        AssistantSettings(prefs, settingsRepository = null).migrateIfNeeded()
        assertFalse(prefs.getBoolean(AssistantSettings.KEY_IDLE_MINUTES_MIGRATED, false))
        assertEquals(10, AssistantSettings(prefs).idleMinutes())
    }

    @Test
    fun `follow up migration maps close_after_command true to zero`() = runTest {
        val prefs = FakeSharedPreferences().seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, true)
        val settings = AssistantSettings(prefs)
        settings.migrateIfNeeded()
        assertEquals(0, settings.followUpSeconds())
        assertTrue(prefs.getBoolean(AssistantSettings.KEY_FOLLOW_UP_MIGRATED, false))
    }

    @Test
    fun `follow up migration maps close_after_command false to eight`() = runTest {
        val prefs = FakeSharedPreferences().seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, false)
        val settings = AssistantSettings(prefs)
        settings.migrateIfNeeded()
        assertEquals(8, settings.followUpSeconds())
    }

    @Test
    fun `follow up migration accepts the string form and keeps a new value`() = runTest {
        val stringForm = AssistantSettings(
            FakeSharedPreferences().seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, "true"),
        )
        stringForm.migrateIfNeeded()
        assertEquals(0, stringForm.followUpSeconds())

        val prefs = FakeSharedPreferences()
            .seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, true)
            .seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 15)
        val settings = AssistantSettings(prefs)
        settings.migrateIfNeeded()
        assertEquals(15, settings.followUpSeconds())
    }

    @Test
    fun `session resume window key constant is the legacy room key`() {
        assertEquals("session_resume_window_sec", SettingsRepository.KEY_SESSION_RESUME_WINDOW_SEC)
        assertEquals("assistant_idle_minutes", AssistantSettings.KEY_IDLE_MINUTES)
        assertEquals("assistant_follow_up_sec", AssistantSettings.KEY_FOLLOW_UP_SEC)
    }
}
