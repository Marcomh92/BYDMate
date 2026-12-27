package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.data.backup.BackupManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U5 v3 settings (plan Section 4.13): defaults, ranges/clamping, the model-facing
 * signature and keys, and backup exclusions. Corrupt stored values must fall back, never crash.
 */
class AssistantSettingsV3Test {

    private fun settings() = AssistantSettings(FakeSharedPreferences())

    @Test
    fun `v3 defaults match the settings table`() {
        val s = settings()

        assertTrue(s.linkUseCalendar())
        assertTrue(s.linkUseMessages())
        assertTrue(s.linkUseCalls())
        assertEquals("", s.linkCapabilities())
        assertEquals("", s.linkPermissions())
        assertTrue(s.calendarVisibleIds().isEmpty())
        assertTrue(s.calendarDetailLevels().isEmpty())
        assertNull(s.calendarWriteId())
        assertNull(s.calendarReminderId())
        assertTrue(s.calendarContextNext())
        assertEquals(60, s.calendarEventMinutes())
        assertEquals(15, s.calendarEventAlertMin())
        assertEquals(0, s.calendarReminderMinutes())
        assertEquals(5, s.calendarLeaveBufferMin())

        assertTrue(s.remindersConfirm())
        assertEquals(400, s.remindersArriveM())
        assertEquals(200, s.remindersLeaveM())
        assertTrue(s.remindersAnnounceInCar())
        assertTrue(s.remindersSpeakWhenQuiet())

        assertTrue(s.messagesEnabled())
        assertEquals(AssistantSettings.DEFAULT_MESSAGES_APPS, s.messagesApps())
        assertEquals(20, s.messagesStripSec())
        assertTrue(s.messagesSound())
        assertFalse(s.messagesAutoRead())
        assertFalse(s.messagesOfflineVoice())
        assertTrue(s.messagesMaskCodes())
        assertEquals(MessagesAiText.ON_REQUEST, s.messagesAiText())
        assertEquals(600, s.messagesReadChars())
        assertTrue(s.messagesOfferAloud())
        assertTrue(s.questionLongWait())
        assertEquals(MessagesGroups.SHOW, s.messagesGroups())
        assertEquals(60, s.messagesKeepMin())
        assertEquals(15, s.messagesBacklogMin())
        assertFalse(s.messagesReadBack())
        assertTrue(s.messagesSavedLinks())
        assertMessagesAndProactiveDefaults(s)
    }

    private fun assertMessagesAndProactiveDefaults(s: AssistantSettings) {
        assertEquals(7, s.messagesLinkDays())
        assertTrue(s.messagesSmsFallback())
        assertFalse(s.messagesPlayMarksRead())

        assertTrue(s.callsMissedStrip())
        assertTrue(s.callsAnnounceIncoming())
        // O-1: voice answering defaults off until the car gate (G5) passes.
        assertFalse(s.callsVoiceAnswer())
        assertTrue(s.callsAnnounceUnknown())

        assertEquals(3, s.proactiveMaxPerDrive())
        assertEquals(10, s.proactiveGapMin())
        assertTrue(s.proactiveChime())
        assertEquals(ProactiveBriefing.OFF, s.proactiveBriefing())
        assertEquals(BriefingWhen.AT_START, s.proactiveBriefingWhen())
        assertEquals(BriefingItem.entries.toSet(), s.proactiveBriefingItems())
        assertFalse(s.proactiveLeave())
        assertEquals(10, s.proactiveLeaveLeadMin())
        assertFalse(s.proactiveLate())
        assertEquals(5, s.proactiveLateMin())
        assertFalse(s.proactiveBreak())
        assertEquals(2f, s.proactiveBreakHours(), 0.0f)
        assertFalse(s.proactiveClosing())
        assertFalse(s.proactiveWeather())
        assertFalse(s.proactiveArrivalSummary())

        assertNull(s.lastOffAtMs())
        assertNull(s.lastOnAtMs())
        assertNull(s.firstDriveDate())
    }

    @Test
    fun `clamped integer settings clamp on write and on read`() {
        val prefs = FakeSharedPreferences()
        val s = AssistantSettings(prefs)

        assertEquals(15, s.setCalendarEventMinutes(1))
        assertEquals(240, s.setCalendarEventMinutes(999))
        assertEquals(60, s.setCalendarEventMinutes(60))
        assertEquals(0, s.setCalendarLeaveBufferMin(-5))
        assertEquals(30, s.setCalendarLeaveBufferMin(31))
        assertEquals(100, s.setRemindersArriveM(0))
        assertEquals(2_000, s.setRemindersArriveM(5_000))
        assertEquals(100, s.setRemindersLeaveM(1))
        assertEquals(1_000, s.setRemindersLeaveM(9_999))
        assertEquals(1, s.setMessagesLinkDays(0))
        assertEquals(30, s.setMessagesLinkDays(365))
        assertEquals(1, s.setProactiveMaxPerDrive(0))
        assertEquals(10, s.setProactiveMaxPerDrive(99))

        prefs.edit().putInt(AssistantSettings.KEY_REMINDERS_ARRIVE_M, 50).apply()
        assertEquals(100, s.remindersArriveM())
        prefs.edit().putInt(AssistantSettings.KEY_CALENDAR_EVENT_MINUTES, -40).apply()
        assertEquals(15, s.calendarEventMinutes())
    }

    @Test
    fun `choice settings fall back to the default for out-of-list values`() {
        val prefs = FakeSharedPreferences()
        val s = AssistantSettings(prefs)

        assertEquals(20, s.setMessagesStripSec(17))
        assertEquals(30, s.setMessagesStripSec(30))
        assertEquals(0, s.setCalendarReminderMinutes(7))
        assertEquals(15, s.setCalendarReminderMinutes(15))
        assertEquals(-1, s.setCalendarEventAlertMin(-1))
        assertEquals(15, s.setCalendarEventAlertMin(12))
        assertEquals(600, s.setMessagesReadChars(401))
        assertEquals(1200, s.setMessagesReadChars(1200))
        assertEquals(60, s.setMessagesKeepMin(45))
        assertEquals(15, s.setMessagesBacklogMin(9))
        assertEquals(0, s.setMessagesBacklogMin(0))
        assertEquals(10, s.setProactiveGapMin(11))
        assertEquals(10, s.setProactiveLeaveLeadMin(50))
        assertEquals(5, s.setProactiveLateMin(50))
        assertEquals(2f, s.setProactiveBreakHours(9f), 0.0f)
        assertEquals(1.5f, s.setProactiveBreakHours(1.5f), 0.0f)

        prefs.edit().putInt(AssistantSettings.KEY_MESSAGES_STRIP_SEC, 999).apply()
        assertEquals(20, s.messagesStripSec())
    }

    @Test
    fun `choice fallback returns the default not the previously set non-default`() {
        val s = AssistantSettings(FakeSharedPreferences())

        // A valid non-default first: an ignore-invalid-input bug would keep it, the contract
        // falls back to the documented default.
        assertEquals(30, s.setMessagesStripSec(30))
        assertEquals(20, s.setMessagesStripSec(17))
        assertEquals(1200, s.setMessagesReadChars(1200))
        assertEquals(600, s.setMessagesReadChars(401))
        assertEquals(15, s.setCalendarReminderMinutes(15))
        assertEquals(0, s.setCalendarReminderMinutes(7))
    }

    @Test
    fun `read-out length offers 300 600 1200 and the full message`() {
        val s = settings()

        for (chars in listOf(300, 600, 1200, AssistantSettings.MESSAGES_READ_CHARS_FULL)) {
            assertEquals("choice $chars", chars, s.setMessagesReadChars(chars))
            assertEquals("choice $chars", chars, s.messagesReadChars())
        }
        assertEquals(0, AssistantSettings.MESSAGES_READ_CHARS_FULL)
    }

    @Test
    fun `stored earlier read-out lengths read as the new choice they became`() {
        for ((stored, expected) in listOf(200 to 300, 400 to 600, 800 to 1200)) {
            val prefs = FakeSharedPreferences()
            prefs.edit().putInt(AssistantSettings.KEY_MESSAGES_READ_CHARS, stored).apply()

            assertEquals("stored $stored", expected, AssistantSettings(prefs).messagesReadChars())
        }
    }

    @Test
    fun `an unknown or wrong-typed stored read-out length reads as 600 and never as the full message`() {
        val prefs = FakeSharedPreferences()
        val s = AssistantSettings(prefs)

        for (stored in listOf(-1, 1, 401, 5_000)) {
            prefs.edit().putInt(AssistantSettings.KEY_MESSAGES_READ_CHARS, stored).apply()
            assertEquals("stored $stored", 600, s.messagesReadChars())
        }
        prefs.edit().putString(AssistantSettings.KEY_MESSAGES_READ_CHARS, "full").apply()
        assertEquals(600, s.messagesReadChars())
    }

    @Test
    fun `long wait and spoken offer toggles persist off under their keys and stay out of the signature`() {
        val prefs = FakeSharedPreferences()
        val s = AssistantSettings(prefs)
        val signature = s.modelFacingSignature()

        s.setQuestionLongWait(false)
        s.setSpeakerSeatsEnabled(false)
        s.setMessagesOfferAloud(false)

        val reread = AssistantSettings(prefs)
        assertFalse(reread.questionLongWait())
        assertFalse(reread.speakerSeatsEnabled())
        assertFalse(reread.messagesOfferAloud())
        assertEquals(false, prefs.all["assistant_question_long_wait"])
        assertEquals(false, prefs.all["assistant_messages_offer_aloud"])
        assertEquals(signature, s.modelFacingSignature())
    }

    @Test
    fun `text display and mute catch-up persist and stay out of the model facing signature`() {
        val prefs = FakeSharedPreferences()
        val s = AssistantSettings(prefs)
        val signature = s.modelFacingSignature()
        assertEquals(MessageTextDisplay.WHEN_READ, s.messagesTextDisplay())
        assertTrue(s.messagesMuteCatchUp())
        assertEquals("", s.messagesMutes())

        for (mode in MessageTextDisplay.entries) {
            s.setMessagesTextDisplay(mode)
            assertEquals(mode, AssistantSettings(prefs).messagesTextDisplay())
            assertEquals(mode.wire, prefs.all["assistant_messages_text_display"])
        }
        s.setMessagesMuteCatchUp(false)

        assertFalse(AssistantSettings(prefs).messagesMuteCatchUp())
        assertEquals(signature, s.modelFacingSignature())
        assertFalse(AssistantSettings.KEY_MESSAGES_TEXT_DISPLAY in AssistantSettings.MODEL_FACING_KEYS)
        for (stored in listOf<Any>("sometimes", "", 2)) {
            prefs.seed(AssistantSettings.KEY_MESSAGES_TEXT_DISPLAY, stored)
            assertEquals("stored $stored", MessageTextDisplay.WHEN_READ, s.messagesTextDisplay())
        }
    }

    @Test
    fun `enum settings fall back for unknown and wrong-typed stored values`() {
        val prefs = FakeSharedPreferences()
        val s = AssistantSettings(prefs)

        prefs.edit().putString(AssistantSettings.KEY_MESSAGES_AI_TEXT, "bogus").apply()
        assertEquals(MessagesAiText.ON_REQUEST, s.messagesAiText())
        prefs.edit().putString(AssistantSettings.KEY_MESSAGES_AI_TEXT, "ALWAYS").apply()
        assertEquals(MessagesAiText.ALWAYS, s.messagesAiText())
        prefs.edit().putString(AssistantSettings.KEY_PROACTIVE_BRIEFING, "every_drive").apply()
        assertEquals(ProactiveBriefing.EVERY_DRIVE, s.proactiveBriefing())
        prefs.edit().putString(AssistantSettings.KEY_PROACTIVE_BRIEFING_WHEN, "when_moving").apply()
        assertEquals(BriefingWhen.WHEN_MOVING, s.proactiveBriefingWhen())
        prefs.edit().putString(AssistantSettings.KEY_MESSAGES_GROUPS, "ignore").apply()
        assertEquals(MessagesGroups.IGNORE, s.messagesGroups())

        prefs.edit().putInt(AssistantSettings.KEY_MESSAGES_AI_TEXT, 3).apply()
        assertEquals(MessagesAiText.ON_REQUEST, s.messagesAiText())
        prefs.edit().putBoolean(AssistantSettings.KEY_REMINDERS_CONFIRM, false).apply()
        assertFalse(s.remindersConfirm())
    }

    @Test
    fun `calendar reminder id falls back to the write calendar`() {
        val s = settings()
        s.setCalendarWriteId("cal-1")
        assertEquals("cal-1", s.calendarWriteId())
        assertEquals("cal-1", s.calendarReminderId())
        s.setCalendarReminderId("cal-2")
        assertEquals("cal-2", s.calendarReminderId())
        s.setCalendarReminderId(null)
        assertEquals("cal-1", s.calendarReminderId())
        s.setCalendarWriteId("")
        assertNull(s.calendarWriteId())
    }

    @Test
    fun `calendar detail levels round trip and ignore junk entries`() {
        val prefs = FakeSharedPreferences()
        val s = AssistantSettings(prefs)
        prefs.edit().putString(
            AssistantSettings.KEY_CALENDAR_DETAIL_LEVELS,
            """{"work":"busy","home":"full","junk":7,"bad":"nope"}""",
        ).apply()

        val levels = s.calendarDetailLevels()
        assertEquals(CalendarDetailLevel.BUSY, levels["work"])
        assertEquals(CalendarDetailLevel.FULL, levels["home"])
        assertFalse(levels.containsKey("junk"))
        assertEquals(CalendarDetailLevel.FULL, CalendarDetailLevel.fromWire("nope"))
        assertEquals(CalendarDetailLevel.FULL, CalendarDetailLevel.fromWire(null))
    }

    @Test
    fun `model facing keys are exactly the signature-changing v3 additions`() {
        val keys = AssistantSettings.MODEL_FACING_KEYS

        assertEquals(17, keys.size)
        assertTrue(AssistantSettings.KEY_LINK_CAPS in keys)
        assertTrue(AssistantSettings.KEY_LINK_PERMISSIONS in keys)
        assertTrue(AssistantSettings.KEY_LINK_USE_CALENDAR in keys)
        assertTrue(AssistantSettings.KEY_LINK_USE_MESSAGES in keys)
        assertTrue(AssistantSettings.KEY_LINK_USE_CALLS in keys)
        assertTrue(AssistantSettings.KEY_CALENDAR_CONTEXT_NEXT in keys)
        assertTrue(AssistantSettings.KEY_MESSAGES_ENABLED in keys)
        assertTrue(AssistantSettings.KEY_MESSAGES_AI_TEXT in keys)
        assertTrue(AssistantSettings.KEY_MESSAGES_READ_BACK in keys)

        assertFalse(AssistantSettings.KEY_MESSAGES_STRIP_SEC in keys)
        assertFalse(AssistantSettings.KEY_REMINDERS_ARRIVE_M in keys)
        assertFalse(AssistantSettings.KEY_CALENDAR_WRITE_ID in keys)
        assertFalse(AssistantSettings.KEY_PROACTIVE_BRIEFING in keys)
        assertFalse(AssistantSettings.KEY_LAST_OFF_AT_MS in keys)
    }

    @Test
    fun `model facing signature changes only for model facing v3 keys`() {
        val s = settings()
        val before = s.modelFacingSignature()

        s.setMessagesStripSec(60)
        s.setRemindersArriveM(900)
        s.setProactiveMaxPerDrive(9)
        s.setCalendarWriteId("cal-x")
        assertEquals(before, s.modelFacingSignature())

        s.setMessagesAiText(MessagesAiText.NEVER)
        assertFalse(before == s.modelFacingSignature())
        val afterAiText = s.modelFacingSignature()

        s.setLinkUseCalendar(false)
        assertFalse(afterAiText == s.modelFacingSignature())
        val afterLink = s.modelFacingSignature()

        s.setCalendarContextNext(false)
        assertFalse(afterLink == s.modelFacingSignature())
    }

    @Test
    fun `backup excluded keys stay out of the voice backup`() {
        val excluded = BackupManager.EXCLUDED_PREFS_KEYS["voice"].orEmpty()

        // The full Section 4.13 device-bound list, spelled out literally: deriving the
        // expectation from BACKUP_EXCLUDED_KEYS would pass even if a key were dropped there.
        val deviceBound = listOf(
            AssistantSettings.KEY_LINK_DEVICE_ADDRESS,
            AssistantSettings.KEY_LINK_DEVICE_NAME,
            AssistantSettings.KEY_LINK_CAPS,
            AssistantSettings.KEY_LINK_PERMISSIONS,
            AssistantSettings.KEY_CALENDAR_VISIBLE_IDS,
            AssistantSettings.KEY_CALENDAR_DETAIL_LEVELS,
            AssistantSettings.KEY_CALENDAR_WRITE_ID,
            AssistantSettings.KEY_CALENDAR_REMINDER_ID,
            AssistantSettings.KEY_LAST_OFF_AT_MS,
            AssistantSettings.KEY_LAST_ON_AT_MS,
            AssistantSettings.KEY_FIRST_DRIVE_DATE,
            // M-11: names and numbers of muted chats stay on this car.
            AssistantSettings.KEY_MESSAGES_MUTES,
        )
        assertEquals(12, deviceBound.size)
        for (key in deviceBound) {
            assertTrue("$key must stay out of the voice backup", key in excluded)
        }
        // Ordinary preferences still back up.
        assertFalse(AssistantSettings.KEY_MESSAGES_STRIP_SEC in excluded)
        assertFalse(AssistantSettings.KEY_REMINDERS_CONFIRM in excluded)
    }

    @Test
    fun `last on off and first drive date round trip with blank clearing`() {
        val s = settings()
        s.setLastOffAtMs(123_456L)
        s.setLastOnAtMs(789L)
        s.setFirstDriveDate("2026-12-23")
        assertEquals(123_456L, s.lastOffAtMs())
        assertEquals(789L, s.lastOnAtMs())
        assertEquals("2026-12-23", s.firstDriveDate())

        s.setFirstDriveDate("  ")
        assertNull(s.firstDriveDate())
    }
}
