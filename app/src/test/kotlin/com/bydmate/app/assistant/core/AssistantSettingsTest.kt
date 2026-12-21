package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.VoiceLanguage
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
        assertFalse("navigator text capture is off by default (D4.4)", settings.captureNavigatorText())
        assertEquals(ReplyStyle.BRIEF, settings.replyStyle())
        assertEquals(CardTextSize.STANDARD, settings.cardTextSize())
        assertEquals(ReasoningEffort.MINIMAL, settings.reasoningEffortSetting())
    }

    @Test
    fun `capture navigator text round-trips under its own key`() {
        // D4.4: the opt-in lives in the voice prefs; the holder (not the pref) owns auto-off.
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        assertEquals("capture_navigator_text", AssistantSettings.KEY_CAPTURE_NAVIGATOR_TEXT)
        settings.setCaptureNavigatorText(true)
        assertTrue(settings.captureNavigatorText())
        assertTrue(prefs.getBoolean(AssistantSettings.KEY_CAPTURE_NAVIGATOR_TEXT, false))
        settings.setCaptureNavigatorText(false)
        assertFalse(settings.captureNavigatorText())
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
    fun `model facing signature changes when the persona changes`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        val before = settings.modelFacingSignature()
        prefs.seed(AssistantSettings.KEY_AGENT_PERSONA, AgentPersona.ENGINEER.id)
        assertTrue(settings.modelFacingSignature() != before)
    }

    @Test
    fun `model facing signature changes when the agent gender changes`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        val before = settings.modelFacingSignature()
        prefs.seed(AssistantSettings.KEY_AGENT_GENDER, "f")
        assertTrue(settings.modelFacingSignature() != before)
    }

    @Test
    fun `model facing signature changes when earlier today is toggled`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        val before = settings.modelFacingSignature()
        settings.setEarlierTodayEnabled(false)
        assertTrue(settings.modelFacingSignature() != before)
    }

    @Test
    fun `model facing signature changes when the agent name changes`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        val before = settings.modelFacingSignature()
        prefs.seed(AssistantSettings.KEY_AGENT_NAME, "Mira")
        assertTrue(settings.modelFacingSignature() != before)
    }

    @Test
    fun `the agent name is trimmed before it enters the signature`() {
        val padded = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_AGENT_NAME, "  Mira  "))
        val trimmed = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_AGENT_NAME, "Mira"))
        assertEquals(trimmed.modelFacingSignature(), padded.modelFacingSignature())
    }

    @Test
    fun `a name carrying separator text cannot alias the fields before it`() {
        // The name is appended last, so text that mimics the signature's own field syntax
        // must not let one settings combo impersonate another.
        val sneaky = AssistantSettings(
            FakeSharedPreferences().seed(AssistantSettings.KEY_AGENT_NAME, "x;gender=f;earlier=off"),
        )
        val impersonatedPrefs = FakeSharedPreferences().seed(AssistantSettings.KEY_AGENT_GENDER, "f")
        val impersonatedSettings = AssistantSettings(impersonatedPrefs)
            .also { it.setEarlierTodayEnabled(false) }
        assertTrue(sneaky.modelFacingSignature() != impersonatedSettings.modelFacingSignature())
        // The ordering property itself: the name is the last field, so the impersonating
        // text lands after ";name=" in the sneaky signature and as the suffix in both.
        assertTrue(
            sneaky.modelFacingSignature().endsWith(";name=x;gender=f;earlier=off"),
        )
        assertTrue(impersonatedSettings.modelFacingSignature().endsWith(";name="))
    }

    @Test
    fun `an unknown persona id falls back without changing the signature`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        val before = settings.modelFacingSignature()
        prefs.seed(AssistantSettings.KEY_AGENT_PERSONA, "bogus-persona")
        assertEquals(before, settings.modelFacingSignature())
    }

    @Test
    fun `model facing signature still tracks reply style memory and language`() {
        val settings = AssistantSettings(FakeSharedPreferences())

        var before = settings.modelFacingSignature()
        settings.setReplyStyle(ReplyStyle.NORMAL)
        assertTrue(settings.modelFacingSignature() != before)

        before = settings.modelFacingSignature()
        settings.setProactiveMemory(false)
        assertTrue(settings.modelFacingSignature() != before)

        before = settings.modelFacingSignature()
        settings.setVoiceLanguage(VoiceLanguage.EN)
        assertTrue(settings.modelFacingSignature() != before)
    }

    @Test
    fun `non model facing settings never change the signature`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        val before = settings.modelFacingSignature()
        settings.setFollowUpSeconds(5)
        settings.setCardTextSize(CardTextSize.LARGE)
        settings.setReasoningEffort(ReasoningEffort.MEDIUM)
        settings.setMemoryMaxFacts(40)
        settings.setWaitCueEnabled(false)
        settings.setConfirmAllCalls(true)
        settings.setAnnounceCalls(false)
        settings.setCaptureNavigatorText(true)
        assertEquals(before, settings.modelFacingSignature())
    }

    @Test
    fun `model facing keys list the persona settings and reject the immediate ones`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        for (key in listOf(
            AssistantSettings.KEY_REPLY_STYLE,
            AssistantSettings.KEY_PROACTIVE_MEMORY,
            AssistantSettings.KEY_CARDS,
            VoiceLanguage.PREF_KEY,
            AssistantSettings.KEY_AGENT_NAME,
            AssistantSettings.KEY_AGENT_PERSONA,
            AssistantSettings.KEY_AGENT_GENDER,
            AssistantSettings.KEY_EARLIER_TODAY,
        )) {
            assertTrue("$key must be model-facing", settings.isModelFacingKey(key))
        }
        for (key in listOf(
            AssistantSettings.KEY_IDLE_MINUTES,
            AssistantSettings.KEY_FOLLOW_UP_SEC,
            AssistantSettings.KEY_CARD_SECONDS,
            AssistantSettings.KEY_CARD_TEXT_SIZE,
            AssistantSettings.KEY_REASONING_EFFORT,
            AssistantSettings.KEY_MEMORY_MAX_FACTS,
            AssistantSettings.KEY_WAIT_CUE,
            AssistantSettings.KEY_CONFIRM_ALL_CALLS,
            AssistantSettings.KEY_CAPTURE_NAVIGATOR_TEXT,
        )) {
            assertFalse("$key must apply immediately, not from the next conversation", settings.isModelFacingKey(key))
        }
        assertEquals(8, AssistantSettings.MODEL_FACING_KEYS.size)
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
        assertFalse(
            "the legacy close_after_command key is deleted by the migration (A7)",
            prefs.contains(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND),
        )
    }

    @Test
    fun `already migrated follow up still deletes a leftover close_after_command key`() = runTest {
        val prefs = FakeSharedPreferences()
            .seed(AssistantSettings.KEY_FOLLOW_UP_MIGRATED, true)
            .seed(AssistantSettings.KEY_FOLLOW_UP_SEC, 15)
            .seed(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND, true)
        val settings = AssistantSettings(prefs)

        settings.migrateIfNeeded()

        assertFalse(prefs.contains(AssistantSettings.KEY_LEGACY_CLOSE_AFTER_COMMAND))
        assertEquals(
            "the already-migrated value must survive the cleanup path untouched",
            15,
            settings.followUpSeconds(),
        )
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
