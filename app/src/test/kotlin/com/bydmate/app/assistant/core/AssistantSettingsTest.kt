package com.bydmate.app.assistant.core

import android.content.SharedPreferences
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AssistantSettings defaults, clamping and one-time migrations (Section 4.20, P1-U4/P1-U5). */
class AssistantSettingsTest {

    private fun repoReturning(value: String): SettingsRepository {
        val repo = mockk<SettingsRepository>()
        coEvery { repo.getString(any(), any()) } returns value
        return repo
    }

    private fun brokenPrefs(): SharedPreferences = mockk {
        every { getAll() } throws RuntimeException("prefs snapshot unavailable")
    }

    @Test
    fun `defaults match the settings table`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        assertEquals(10, settings.idleMinutes())
        assertEquals(8, settings.followUpSeconds())
        assertEquals(800, settings.silenceThresholdMs())
        assertTrue(settings.liveTranscriptionEnabled())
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
            AssistantSettings.KEY_LINK_CAPS,
            AssistantSettings.KEY_LINK_PERMISSIONS,
            AssistantSettings.KEY_LINK_USE_CALENDAR,
            AssistantSettings.KEY_LINK_USE_MESSAGES,
            AssistantSettings.KEY_LINK_USE_CALLS,
            AssistantSettings.KEY_CALENDAR_CONTEXT_NEXT,
            AssistantSettings.KEY_MESSAGES_ENABLED,
            AssistantSettings.KEY_MESSAGES_AI_TEXT,
            AssistantSettings.KEY_MESSAGES_READ_BACK,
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
            AssistantSettings.KEY_SILENCE_THRESHOLD_MS,
            AssistantSettings.KEY_LIVE_TRANSCRIPTION,
        )) {
            assertFalse("$key must apply immediately, not from the next conversation", settings.isModelFacingKey(key))
        }
        assertEquals(17, AssistantSettings.MODEL_FACING_KEYS.size)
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

    // --- U4-A: card position preference and pill position ---

    @Test
    fun `card position wire values and pref keys are pinned`() {
        assertEquals("below", AssistantCardPosition.BELOW.wire)
        assertEquals("above", AssistantCardPosition.ABOVE.wire)
        assertEquals("left", AssistantCardPosition.LEFT.wire)
        assertEquals("right", AssistantCardPosition.RIGHT.wire)
        assertEquals(
            listOf(
                AssistantCardPosition.BELOW,
                AssistantCardPosition.ABOVE,
                AssistantCardPosition.LEFT,
                AssistantCardPosition.RIGHT,
            ),
            AssistantCardPosition.entries,
        )
        assertEquals("assistant_card_position", AssistantSettings.KEY_CARD_POSITION)
        assertEquals("orb_x_abs", AssistantSettings.KEY_ORB_X_ABS)
        assertEquals("orb_y", AssistantSettings.KEY_ORB_Y)
    }

    @Test
    fun `card position fromWire maps known values and falls back to below`() {
        val cases = mapOf(
            "below" to AssistantCardPosition.BELOW,
            "above" to AssistantCardPosition.ABOVE,
            "left" to AssistantCardPosition.LEFT,
            "right" to AssistantCardPosition.RIGHT,
            " ABOVE " to AssistantCardPosition.ABOVE,
            "Right" to AssistantCardPosition.RIGHT,
            "" to AssistantCardPosition.BELOW,
            "   " to AssistantCardPosition.BELOW,
            "underneath" to AssistantCardPosition.BELOW,
            "below-pill" to AssistantCardPosition.BELOW,
        )
        for ((wire, expected) in cases) {
            assertEquals("wire '$wire'", expected, AssistantCardPosition.fromWire(wire))
        }
        assertEquals("null wire falls back to below", AssistantCardPosition.BELOW, AssistantCardPosition.fromWire(null))
    }

    @Test
    fun `card position defaults to below when unset`() {
        assertEquals(AssistantCardPosition.BELOW, AssistantSettings(FakeSharedPreferences()).cardPosition())
    }

    @Test
    fun `card position round-trips every value under its wire key`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        for (position in AssistantCardPosition.entries) {
            settings.setCardPosition(position)
            assertEquals(position, settings.cardPosition())
            assertEquals(position.wire, prefs.getString(AssistantSettings.KEY_CARD_POSITION, null))
        }
    }

    @Test
    fun `card position reads seeded wire values and ignores unknown ones`() {
        val seeded = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_CARD_POSITION, "left"))
        assertEquals(AssistantCardPosition.LEFT, seeded.cardPosition())

        val unknown = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_CARD_POSITION, "diagonal"))
        assertEquals(AssistantCardPosition.BELOW, unknown.cardPosition())
    }

    @Test
    fun `pill position is null for both coordinates when unset`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        assertNull(settings.pillX())
        assertNull(settings.pillY())
    }

    @Test
    fun `pill position treats the legacy sentinels as unset`() {
        val xSentinel = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_ORB_X_ABS, AssistantSettings.ORB_X_UNSET))
        assertNull(xSentinel.pillX())

        val ySentinel = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_ORB_Y, AssistantSettings.ORB_Y_UNSET))
        assertNull(ySentinel.pillY())
    }

    @Test
    fun `pill coordinates are independent when only one was saved`() {
        // ListeningOverlay restores only when both coordinates are present; the settings
        // accessors themselves must not invent the missing partner.
        val onlyX = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_ORB_X_ABS, 100))
        assertEquals(100, onlyX.pillX())
        assertNull(onlyX.pillY())

        val onlyY = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_ORB_Y, 200))
        assertNull(onlyY.pillX())
        assertEquals(200, onlyY.pillY())
    }

    @Test
    fun `pill position round-trips and overwrites under the legacy keys`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)

        settings.setPillPosition(310, 412)
        assertEquals(310, settings.pillX())
        assertEquals(412, settings.pillY())
        assertEquals(310, prefs.getInt(AssistantSettings.KEY_ORB_X_ABS, -99))
        assertEquals(412, prefs.getInt(AssistantSettings.KEY_ORB_Y, -99))

        settings.setPillPosition(12, 34)
        assertEquals(12, settings.pillX())
        assertEquals(34, settings.pillY())
    }

    @Test
    fun `pill position at the origin is a saved position not an unset sentinel`() {
        // y=0 is a legitimate top edge (the y sentinel is -1), and x=0 is not the x sentinel.
        val settings = AssistantSettings(FakeSharedPreferences())
            .also { it.setPillPosition(0, 0) }

        assertEquals(0, settings.pillX())
        assertEquals(0, settings.pillY())
    }

    @Test
    fun `pill position accepts the string form of a stored coordinate`() {
        val settings = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_ORB_X_ABS, "123"))

        assertEquals(123, settings.pillX())
    }

    @Test
    fun `card and pill accessors reject wrong-typed stored values`() {
        // A non-String card position cannot be parsed as a wire value and falls back to BELOW.
        val wrongType = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_CARD_POSITION, 3))
        assertEquals(AssistantCardPosition.BELOW, wrongType.cardPosition())

        // Sentinels arriving in string form parse to the sentinel and still read as unset.
        val stringSentinels = AssistantSettings(
            FakeSharedPreferences()
                .seed(AssistantSettings.KEY_ORB_X_ABS, "-2147483648")
                .seed(AssistantSettings.KEY_ORB_Y, "-1"),
        )
        assertNull(stringSentinels.pillX())
        assertNull(stringSentinels.pillY())

        // A non-numeric string coordinate falls back to the unset sentinel.
        val garbage = AssistantSettings(FakeSharedPreferences().seed(AssistantSettings.KEY_ORB_X_ABS, "abc"))
        assertNull(garbage.pillX())
    }

    @Test
    fun `card position and pill position are not model facing`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        for (key in listOf(
            AssistantSettings.KEY_CARD_POSITION,
            AssistantSettings.KEY_ORB_X_ABS,
            AssistantSettings.KEY_ORB_Y,
        )) {
            assertFalse("$key must not be model-facing", settings.isModelFacingKey(key))
            assertFalse("$key must not be in MODEL_FACING_KEYS", AssistantSettings.MODEL_FACING_KEYS.contains(key))
        }

        val before = settings.modelFacingSignature()
        settings.setCardPosition(AssistantCardPosition.RIGHT)
        settings.setPillPosition(310, 412)
        assertEquals(before, settings.modelFacingSignature())
    }

    // --- Voice-speed U1: silence threshold and live-transcription preferences ---

    @Test
    fun `silence threshold defaults to 800 and the setter clamps and returns the stored value`() {
        assertEquals("assistant_silence_threshold_ms", AssistantSettings.KEY_SILENCE_THRESHOLD_MS)
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        assertEquals(800, settings.silenceThresholdMs())

        assertEquals(300, settings.setSilenceThresholdMs(-1))
        assertEquals(300, settings.setSilenceThresholdMs(299))
        assertEquals(300, settings.setSilenceThresholdMs(300))
        assertEquals(1200, settings.setSilenceThresholdMs(1200))
        assertEquals(1200, prefs.getInt(AssistantSettings.KEY_SILENCE_THRESHOLD_MS, -1))
        assertEquals(1200, settings.silenceThresholdMs())
        assertEquals(10_000, settings.setSilenceThresholdMs(10_000))
        assertEquals(10_000, settings.setSilenceThresholdMs(10_001))
        assertEquals(10_000, settings.setSilenceThresholdMs(Int.MAX_VALUE))
    }

    @Test
    fun `silence threshold clamps stored values and tolerates corrupt ones on read`() {
        val cases = mapOf<Any, Int>(
            1 to 300,
            800 to 800,
            99_999 to 10_000,
            "1500" to 1500,
            " 1500 " to 1500,
            "800" to 800,
            1500L to 1500,
            2500L to 2500,
            "junk" to 800,
            true to 800,
            1.5f to 800,
        )
        for ((stored, expected) in cases) {
            val settings = AssistantSettings(
                FakeSharedPreferences().seed(AssistantSettings.KEY_SILENCE_THRESHOLD_MS, stored),
            )
            assertEquals("stored <$stored>", expected, settings.silenceThresholdMs())
        }
    }

    @Test
    fun `silenceThresholdMsFromPrefs decodes Int Long and String forms with clamping`() {
        assertEquals(800, AssistantSettings.silenceThresholdMsFromPrefs(FakeSharedPreferences()))
        val cases = mapOf<Any, Int>(
            500 to 500,
            100 to 300,
            20_000 to 10_000,
            1500L to 1500,
            50L to 300,
            // Clamped in Long space before Int conversion: out-of-range Longs must not
            // wrap through toInt() into the sensitive end of the range.
            Long.MAX_VALUE to 10_000,
            Long.MIN_VALUE to 300,
            "999999999999" to 10_000,
            "800" to 800,
            "2000" to 2000,
            " 900 " to 900,
            "junk" to 800,
            true to 800,
            2.5f to 800,
        )
        for ((stored, expected) in cases) {
            val prefs = FakeSharedPreferences().seed(AssistantSettings.KEY_SILENCE_THRESHOLD_MS, stored)
            assertEquals("stored <$stored>", expected, AssistantSettings.silenceThresholdMsFromPrefs(prefs))
        }
    }

    @Test
    fun `silence threshold readers fall back to 800 when the prefs snapshot is unreadable`() {
        assertEquals(800, AssistantSettings(brokenPrefs()).silenceThresholdMs())
        assertEquals(800, AssistantSettings.silenceThresholdMsFromPrefs(brokenPrefs()))
    }

    @Test
    fun `live transcription defaults on and round-trips through its setter`() {
        assertEquals("assistant_live_transcription", AssistantSettings.KEY_LIVE_TRANSCRIPTION)
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        assertTrue(settings.liveTranscriptionEnabled())

        settings.setLiveTranscriptionEnabled(false)
        assertFalse(settings.liveTranscriptionEnabled())
        assertFalse(prefs.getBoolean(AssistantSettings.KEY_LIVE_TRANSCRIPTION, true))

        settings.setLiveTranscriptionEnabled(true)
        assertTrue(settings.liveTranscriptionEnabled())
        assertTrue(prefs.getBoolean(AssistantSettings.KEY_LIVE_TRANSCRIPTION, false))
    }

    @Test
    fun `live transcription tolerates junk and wrong-typed stored values`() {
        fun seeded(value: Any?) = AssistantSettings(
            FakeSharedPreferences().seed(AssistantSettings.KEY_LIVE_TRANSCRIPTION, value),
        ).liveTranscriptionEnabled()

        assertFalse(seeded(false))
        assertFalse(seeded("false"))
        assertFalse(seeded(" FALSE "))
        assertTrue(seeded(true))
        assertTrue(seeded("true"))
        assertTrue("junk string falls back to the on default", seeded("junk"))
        assertTrue("integer 0 is not a boolean pref; default (on) applies", seeded(0))
        assertTrue(seeded(null))
    }

    @Test
    fun `liveTranscriptionEnabledFromPrefs decodes Boolean and String forms and tolerates junk`() {
        fun decoded(value: Any?): Boolean = AssistantSettings.liveTranscriptionEnabledFromPrefs(
            FakeSharedPreferences().seed(AssistantSettings.KEY_LIVE_TRANSCRIPTION, value),
        )

        assertTrue(AssistantSettings.liveTranscriptionEnabledFromPrefs(FakeSharedPreferences()))
        assertTrue(decoded(true))
        assertFalse(decoded(false))
        assertFalse(decoded("false"))
        assertTrue(decoded(" TRUE "))
        assertTrue("junk string falls back to the on default", decoded("junk"))
        assertTrue("integer 0 is not a boolean pref; default (on) applies", decoded(0))
        assertTrue(decoded(null))
        assertTrue(AssistantSettings.liveTranscriptionEnabledFromPrefs(brokenPrefs()))
    }

    @Test
    fun `silence threshold and live transcription never change the model facing signature`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        val before = settings.modelFacingSignature()
        settings.setSilenceThresholdMs(2500)
        settings.setLiveTranscriptionEnabled(false)
        assertEquals(before, settings.modelFacingSignature())
    }
}

/*
 * Logic Verified (U4-A additions): AssistantCardPosition wire values/keys pinned, fromWire
 * known/case/whitespace/blank/unknown/null mapping to BELOW; cardPosition default BELOW,
 * round-trip of every value under assistant_card_position, seeded-wire reads; pillX/pillY
 * unset-null, legacy sentinels, independent coordinates, setPillPosition round-trip/overwrite
 * under orb_x_abs/orb_y incl. the legitimate (0,0) origin and the string-typed stored form;
 * card position and pill keys excluded from MODEL_FACING_KEYS and from the model-facing
 * signature. Bugs Documented: none (no production defect found).
 * Voice-speed U1 additions: silence threshold key/default 800, setter clamps and returns
 * the stored value in 300..10000; stored Int/Long/String forms clamp on read incl.
 * Long-space extremes (Long.MAX_VALUE -> 10000, Long.MIN_VALUE -> 300, oversized numeric
 * string "999999999999" -> 10000, normal Long 1500 -> 1500, "800" -> 800) with junk,
 * wrong-typed and unreadable-snapshot fallbacks to 800 on both the instance reader and
 * silenceThresholdMsFromPrefs; live transcription default on, setter round-trip, Boolean/
 * String/junk/wrong-type decoding on both readers; silence-threshold and live-transcription
 * keys excluded from MODEL_FACING_KEYS and from the model-facing signature.
 * Fakes Updated: none (existing FakeSharedPreferences reused).
 * Review Status: U4-A additions not yet reviewed; voice-speed U1 round-1 review findings
 * addressed in round 2, pending re-review.
 */
