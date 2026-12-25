package com.bydmate.app.ui.settings

import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/**
 * W-18 named readiness cases (plan `plans/assistant-v3-production-readiness-plan.md`):
 * SET-05 (README privacy table states what goes to whom; the old unconditional
 * "message text never leaves the car" promise is gone), SET-08 (interface cards are
 * formatted from fields in the app language while model-supplied text such as the
 * event title stays as-is), SET-09 (pages state the phone requirement, inactive
 * switches carry a reason, and "off on the phone" reads differently from
 * "not connected"), SET-13 (unknown caller localized in both shipped locales),
 * SET-17 (one main switch on the Messages page), SET-18 (no box-in-box on the Phone
 * link page), SET-20 (confirmation card primary text capped at 3 lines), OPN-2
 * (settings search reminder-list entry opens the Automations reminders), and the
 * narrow-strip rules (sender measured first; Play/close never below the 48 dp car
 * minimum). SET-21's hash test lives in `LinkProtocolHashTest`.
 *
 * Logic verified: real [SettingsSearchIndex] entries, real
 * [com.bydmate.app.ui.settings.gatedDescription], real [ConfirmationCardFactory]
 * day formatting under ru/us default locales, plus source scans of the settings
 * pages, strip views, confirm card and announcer (the established guard pattern in
 * this repo for composable/resource wiring).
 * Bugs documented: none.
 */
class SettingsReadinessW18Test {

    // ---------- file location helpers (tests run from app/ or repo root) ----------

    private fun repoFile(repoRelative: String): File {
        val roots = mutableListOf<File>()
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            val current = dir ?: return@repeat
            roots += current
            dir = current.parentFile
        }
        roots += File("app")
        for (root in roots) {
            val direct = File(root, repoRelative)
            if (direct.isFile) return direct
        }
        error("cannot locate $repoRelative from ${System.getProperty("user.dir")}")
    }

    private fun mainSource(relative: String): String =
        repoFile("app/src/main/kotlin/com/bydmate/app/$relative").readText()

    private fun occurrences(text: String, needle: String): Int =
        text.split(needle).size - 1

    // ---------- SET-05 ----------

    @Test
    fun `SET-05 README privacy table states what goes to whom and drops the false promise`() {
        val readme = repoFile("README.md").readText()

        assertTrue(readme.contains("Phone-linked content: what goes to whom"))
        for (row in listOf(
            "| **Message text** |",
            "| **Sender and caller names** |",
            "| **Event titles and places** |",
            "| **Call history** |",
            "| **Unread counts** |",
        )) {
            assertTrue("README privacy table row missing: $row", readme.contains(row))
        }
        assertTrue(
            "the offline-voice routing condition is stated",
            readme.contains("Read messages with the offline voice"),
        )
        assertFalse(
            "the old unconditional promise must not return (it is false when the driver asks)",
            readme.contains("message text never leaves", ignoreCase = true),
        )
    }

    // ---------- SET-08 ----------

    private fun calendarProposal(): Proposal {
        val zone = ZoneId.of("Europe/Amsterdam")
        val startMs = LocalDateTime.of(2026, 12, 21, 10, 0).atZone(zone).toInstant().toEpochMilli()
        val endMs = LocalDateTime.of(2026, 12, 21, 11, 0).atZone(zone).toInstant().toEpochMilli()
        val args = """{"action":"create","title":"Dentist","start_ms":$startMs,"end_ms":$endMs}"""
        return Proposal(
            id = "p-set08",
            action = SensitiveActionKind.CALENDAR_WRITE,
            target = ActionTarget.CalendarWrite(key = "Dentist"),
            turnId = 1L,
            stagedAtMs = 0L,
            normalizedArguments = args,
            summary = "Dentist",
        )
    }

    private fun cardTargetLine(locale: Locale): String {
        val previous = Locale.getDefault()
        Locale.setDefault(locale)
        return try {
            val factory = ConfirmationCardFactory(zone = { ZoneId.of("Europe/Amsterdam") })
            val card = factory.card("k-set08", calendarProposal(), EntityStore())
            assertNotNull("a calendar write proposal must produce a card", card)
            card!!.targetLine.orEmpty()
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `SET-08 interface card day is formatted in the app language while the title stays`() {
        val usLine = cardTargetLine(Locale.US)
        assertTrue("US locale formats the day as Mon 21 Dec: $usLine", usLine.contains("Mon 21 Dec"))

        val ruLine = cardTargetLine(Locale("ru"))
        assertFalse("RU locale must not show the English weekday: $ruLine", ruLine.contains("Mon"))
        assertFalse("RU locale must not show the English month: $ruLine", ruLine.contains("Dec"))
        assertTrue("the day number is formatted from fields: $ruLine", ruLine.contains("21"))

        // Model-supplied text (the event title from the write arguments) is unchanged
        // in both locales: screens format fields, model text stays English.
        assertTrue(usLine.contains("Dentist"))
        assertTrue(ruLine.contains("Dentist"))
    }

    // ---------- SET-09 ----------

    @Test
    fun `SET-09 gated description appends the reason only while gated`() {
        assertEquals("Base hint", gatedDescription("Base hint", enabled = true, reason = "Off on the phone."))
        assertEquals(
            "Base hint Off on the phone.",
            gatedDescription("Base hint", enabled = false, reason = "Off on the phone."),
        )
    }

    @Test
    fun `SET-09 every phone settings page states its requirement and reasons`() {
        val pages = listOf(
            "ui/settings/SettingsAssistantMessagesPage.kt",
            "ui/settings/SettingsAssistantCallsPage.kt",
            "ui/settings/SettingsAssistantCalendarPage.kt",
            "ui/settings/SettingsAssistantProactivePage.kt",
        )
        for (page in pages) {
            val text = mainSource(page)
            assertTrue("$page must state what it needs (PhoneLinkRequirementCard)", text.contains("PhoneLinkRequirementCard("))
            assertTrue("$page must gate its switches with reasons", text.contains("gatedDescription("))
            assertTrue("$page must derive the capability reason", text.contains("phoneCapabilityReason("))
        }

        val common = mainSource("ui/settings/SettingsAssistantV3Common.kt")
        // "Off on the phone" and "not connected" are different states with different strings.
        assertTrue(common.contains("R.string.settings_v3_capability_disabled"))
        assertTrue(common.contains("R.string.settings_phonelink_state_disconnected"))
        assertTrue(common.contains("R.string.settings_v3_capability_unknown"))
        assertTrue(common.contains("R.string.settings_v3_capability_unpaired"))
        assertTrue(common.contains("R.string.settings_v3_capability_needs_permission"))
    }

    // ---------- SET-13 ----------

    @Test
    fun `SET-13 unknown caller is localized in Russian and English`() {
        fun stringValue(relative: String): String {
            val text = repoFile(relative).readText()
            val match = Regex("""name="assistant_calls_unknown_caller"[^>]*>([^<]+)<""").find(text)
            assertNotNull("assistant_calls_unknown_caller missing in $relative", match)
            return match!!.groupValues[1].trim()
        }

        val ru = stringValue("app/src/main/res/values/strings_v3_calls.xml")
        val en = stringValue("app/src/main/res/values-en/strings_v3_calls.xml")
        assertEquals("Unknown caller", en)
        assertFalse("the Russian string must differ from English", ru == en)
        assertFalse("the Russian string must not be blank", ru.isBlank())

        val announcer = mainSource("assistant/services/IncomingCallAnnouncer.kt")
        assertTrue(
            "the announcer resolves the unknown-caller label through resources (app language)",
            announcer.contains("getString(R.string.assistant_calls_unknown_caller)"),
        )
    }

    // ---------- SET-17 ----------

    @Test
    fun `SET-17 the Messages page has one main switch`() {
        val page = mainSource("ui/settings/SettingsAssistantMessagesPage.kt")

        assertEquals(
            "exactly one main-switch handler on the page",
            1,
            occurrences(page, "setMessagesMainSwitch"),
        )
        assertTrue(
            "the main switch combines link use and the messages gate",
            page.contains("state.linkUseMessages && state.messagesEnabled"),
        )
        assertEquals(
            "exactly one link_use_messages row",
            1,
            occurrences(page, "traceId = \"link_use_messages\""),
        )
    }

    // ---------- SET-18 ----------

    @Test
    fun `SET-18 the Phone link page renders without its own box`() {
        val page = mainSource("ui/settings/SettingsPhoneLink.kt")
        assertEquals(
            "no AssistantV3Card box on the Phone link page at all (no box-in-box)",
            0,
            occurrences(page, "AssistantV3Card"),
        )
    }

    @Test
    fun `SET-09 requirement cards carry the where-to-get hint with the releases URL`() {
        val common = mainSource("ui/settings/SettingsAssistantV3Common.kt")
        assertTrue(
            "the requirement card renders the where-to-get hint",
            common.contains("R.string.settings_v3_phone_link_where"),
        )
        fun stringValue(relative: String): String {
            val match = Regex("""name="settings_v3_phone_link_where"[^>]*>([^<]+)<""")
                .find(repoFile(relative).readText())
            assertNotNull("settings_v3_phone_link_where missing in $relative", match)
            return match!!.groupValues[1].trim()
        }
        val url = "https://github.com/Marcomh92/BYDMate/releases"
        assertTrue(stringValue("app/src/main/res/values/strings_v3_settings.xml").contains(url))
        assertTrue(stringValue("app/src/main/res/values-en/strings_v3_settings.xml").contains(url))
    }

    // Which proactive rows are gated is checked on the rendered page: SettingsPagesRenderTest.

    @Test
    fun `SET-09 the proactive requirement hint states the car-only split in both locales`() {
        fun hintValue(relative: String): String {
            val match = Regex("""name="settings_v3_proactive_requirement_hint"[^>]*>([^<]+)<""")
                .find(repoFile(relative).readText())
            assertNotNull("settings_v3_proactive_requirement_hint missing in $relative", match)
            return match!!.groupValues[1].trim()
        }
        val english = hintValue("app/src/main/res/values-en/strings_v3_settings.xml")
        assertTrue(
            "the English hint names the phone-dependent features",
            english.contains("need a paired phone with calendar access"),
        )
        assertTrue(
            "the English hint keeps car-only features available unpaired",
            english.contains("stay available without the phone link"),
        )
        val russian = hintValue("app/src/main/res/values/strings_v3_settings.xml")
        assertTrue(
            "the Russian hint is present and not the old English over-gating sentence",
            russian.isNotEmpty() && !russian.contains("stay disabled until the phone link is paired"),
        )
    }

    @Test
    fun `SET-09 answer-by-voice depends on announce-incoming and call control`() {
        val page = mainSource("ui/settings/SettingsAssistantCallsPage.kt")
        assertTrue(
            "the voice-answer switch is enabled only with calls + control + announce on",
            page.contains("enabled = callsReady && callControlReady && announceOn"),
        )
        assertTrue(
            "the description states the announce-first dependency",
            page.contains("R.string.settings_v3_dependency_announce_first") &&
                page.contains("announceFirst.takeIf { !announceOn }"),
        )
        assertTrue(
            "the description carries the call-control/copy reason while unavailable",
            page.contains("callControlReason.takeIf { !callControlReady }"),
        )
    }

    @Test
    fun `SET-17 the default-calendar picker is defined once and reused`() {
        val page = mainSource("ui/settings/SettingsAssistantCalendarPage.kt")
        // One dialog definition plus its single call site: both write and reminder
        // targets open the same picker instead of two copies of it.
        assertEquals(
            "exactly one CalendarPickerDialog definition and one call site",
            2,
            occurrences(page, "CalendarPickerDialog("),
        )
        assertEquals(1, occurrences(page, "private enum class CalendarPickerTarget"))
        assertTrue(page.contains("CalendarPickerTarget.WRITE"))
        assertTrue(page.contains("CalendarPickerTarget.REMINDER"))
    }

    // ---------- SET-20 ----------

    @Test
    fun `SET-20 the confirmation card primary text is capped at three lines`() {
        val view = mainSource("ui/assistant/ConfirmCardView.kt")
        assertTrue(view.contains("CONFIRM_PRIMARY_MAX_LINES = 3"))
        assertTrue(view.contains("maxLines = CONFIRM_PRIMARY_MAX_LINES"))
    }

    @Test
    fun `SET-20 detail lines may use six lines but stay capped at two rows`() {
        val view = mainSource("ui/assistant/ConfirmCardView.kt")
        assertTrue(view.contains("CONFIRM_DETAIL_LINE_MAX_LINES = 6"))
        assertTrue(view.contains("maxLines = CONFIRM_DETAIL_LINE_MAX_LINES"))
        assertTrue(view.contains("CONFIRM_DETAIL_COUNT_MAX = 2"))
        assertTrue(view.contains(".take(CONFIRM_DETAIL_COUNT_MAX)"))
    }

    // ---------- W-13 / SET-11 (source pins; behavioral tab paths are Reminder*Test-owned) ----------

    @Test
    fun `SET-11 reminder stepper and chips keep the 48dp car minimum touch target`() {
        val layout = mainSource("ui/automation/RuleListLayout.kt")
        assertTrue("the shared car minimum is 48dp", layout.contains("internal val MIN_TOUCH = 48.dp"))

        val dialog = mainSource("ui/automation/ReminderEditDialog.kt")
        assertTrue(
            "stepper buttons are sized at the car minimum",
            dialog.contains("modifier = Modifier.size(MIN_TOUCH)"),
        )
        assertTrue(
            "chips/stepper rows keep the car minimum height",
            occurrences(dialog, "heightIn(min = MIN_TOUCH)") >= 4,
        )
    }

    @Test
    fun `REM-18 tab observes the reminders table and shows the waiting section`() {
        val viewModel = mainSource("ui/automation/RemindersViewModel.kt")
        assertTrue(
            "the tab reloads when the engine/sync writes the reminders table",
            viewModel.contains("invalidationTrackerFlow(\"reminders\")"),
        )
        assertTrue(
            "the waiting-to-announce section is fed from pendingDelivery rows",
            viewModel.contains("waitingToAnnounce = waitingRows(rows)"),
        )

        val tab = mainSource("ui/automation/RemindersTab.kt")
        assertTrue(tab.contains("state.waitingToAnnounce.isNotEmpty()"))
        assertTrue(tab.contains("R.string.assistant_v3_reminders_ui_section_waiting"))
        assertTrue(
            "the empty state explains making a reminder by voice",
            tab.contains("R.string.assistant_v3_reminders_ui_empty_voice_hint"),
        )
    }

    // ---------- SET-21 ----------

    @Test
    fun `SET-21 gitattributes pins the link contract to LF`() {
        val text = repoFile(".gitattributes").readText()
        assertEquals(
            "docs/LINK_PROTOCOL.md text eol=lf",
            text.lineSequence().map { it.trim() }.single { it.isNotEmpty() },
        )
    }

    // ---------- OPN-2 ----------

    @Test
    fun `OPN-2 the reminders search entry opens the Automations reminders`() {
        val entry = SettingsSearchIndex.entries.single { it.id == "assistant_reminders_list" }
        assertTrue(entry.destination.openAutomationReminders)
        assertEquals(SettingsSection.ASSISTANT, entry.destination.section)
        assertTrue(entry.keywords.contains("reminders list"))
    }

    // ---------- Narrow strip ----------

    @Test
    fun `narrow strip gives the sender space first and keeps Play and close at the 76dp driving target`() {
        val strip = mainSource("ui/assistant/strip/StripViews.kt")

        assertTrue(strip.contains("val MinTarget = 76.dp"))
        assertTrue(
            "compact Play keeps the car minimum target",
            strip.contains(".heightIn(min = StripDimens.MinTarget)"),
        )
        assertTrue(
            "compact Play width keeps the car minimum target",
            strip.contains(".widthIn(min = StripDimens.MinTarget"),
        )
        assertTrue(
            "the close button keeps the car minimum target when compact",
            strip.contains("modifier = Modifier.size(StripDimens.MinTarget)"),
        )

        val senderIndex = strip.indexOf("text = labels.sender")
        assertTrue("sender line rendered", senderIndex >= 0)
        val secondaryWeightIndex = strip.indexOf("Modifier.weight(1f, fill = false)")
        assertTrue("secondary label is weighted last", secondaryWeightIndex >= 0)
        assertTrue(
            "the sender is measured before the weighted secondary label gets space",
            senderIndex < secondaryWeightIndex,
        )
    }
}
