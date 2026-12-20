package com.bydmate.app.ui.settings

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.data.setup.SetupField
import com.bydmate.app.data.setup.SetupValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * P5 (Section 4.20): RU/EN string coverage for the new assistant settings, the preset
 * follow-up label formatting, and the static PAT-009 subpage wiring between the settings
 * screen, the assistant page, and the search index destinations.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AssistantP5SettingsTest {

    private val resRoot: File by lazy {
        listOf(File("src/main/res"), File("app/src/main/res")).firstOrNull { it.isDirectory }
            ?: error("Could not locate res root from user.dir=${System.getProperty("user.dir")}")
    }

    private val sourceRoot: File by lazy {
        listOf(
            File("src/main/kotlin/com/bydmate/app/ui/settings"),
            File("app/src/main/kotlin/com/bydmate/app/ui/settings"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate settings source root from user.dir=${System.getProperty("user.dir")}")
    }

    /** The keys added in RU+EN by P5-U1 and its fix round (all carry tools:ignore="MissingTranslation"). */
    private val p5Keys = listOf(
        "settings_assistant_conversation_section",
        "settings_assistant_cards_section",
        "settings_assistant_calls_section",
        "settings_assistant_follow_up_label",
        "settings_assistant_follow_up_hint",
        "settings_assistant_follow_up_off",
        "settings_assistant_follow_up_value",
        "settings_assistant_wait_cue_label",
        "settings_assistant_wait_cue_hint",
        "settings_assistant_reply_style_label",
        "settings_assistant_reply_style_hint",
        "settings_assistant_reply_style_brief",
        "settings_assistant_reply_style_normal",
        "settings_assistant_earlier_today_label",
        "settings_assistant_earlier_today_hint",
        "settings_assistant_cards_label",
        "settings_assistant_cards_hint",
        "settings_assistant_card_seconds_label",
        "settings_assistant_card_seconds_hint",
        "settings_assistant_card_seconds_value",
        "settings_assistant_card_text_size_label",
        "settings_assistant_card_text_size_hint",
        "settings_assistant_card_text_size_standard",
        "settings_assistant_card_text_size_large",
        "settings_assistant_confirm_all_calls_label",
        "settings_assistant_confirm_all_calls_hint",
        "settings_assistant_announce_calls_label",
        "settings_assistant_announce_calls_hint",
        "settings_assistant_reasoning_effort_label",
        "settings_assistant_reasoning_effort_hint",
        "settings_assistant_reasoning_minimal",
        "settings_assistant_reasoning_low",
        "settings_assistant_reasoning_medium",
        "settings_google_model_label",
        "settings_google_model_hint",
    )

    private fun localeFile(dir: String): File = File(resRoot, "$dir/strings.xml")

    @Test
    fun `every p5 key exists non-blank with the missing-translation ignore in RU and EN`() {
        for (dir in listOf("values", "values-en")) {
            val text = localeFile(dir).readText()
            for (key in p5Keys) {
                val pattern = Regex("""<string name="$key"[^>]*tools:ignore="MissingTranslation"[^>]*>\s*[^<\s][^<]*</string>""")
                assertTrue("missing/blank/unignored $key in $dir/strings.xml", pattern.containsMatchIn(text))
            }
        }
    }

    @Test
    fun `follow up hint describes the listening window and the off behaviour in RU and EN`() {
        // B5: the hint must stay accurate now that the follow-up window also applies after
        // offline commands — the mic stays open after the driver speaks, Off closes at once.
        val en = localeFile("values-en").readText()
        assertTrue(en.contains("How many seconds the microphone stays open after you speak"))
        assertTrue(en.contains("Off closes it right away"))
        val ru = localeFile("values").readText()
        assertTrue(ru.contains("микрофон остаётся открыт после вашей фразы"))
        assertTrue(ru.contains("закрывать сразу"))

        // And the resolved resource itself (not just raw XML) carries the full sentences
        // in EN and RU, under explicit configurations so the check is locale-independent.
        val ctx: Context = ApplicationProvider.getApplicationContext()
        fun localized(locale: Locale): String {
            val config = Configuration(ctx.resources.configuration)
            config.setLocale(locale)
            return ctx.createConfigurationContext(config)
                .getString(R.string.settings_assistant_follow_up_hint)
        }
        assertEquals(
            "How many seconds the microphone stays open after you speak so you can continue " +
                "without pressing the button. Off closes it right away.",
            localized(Locale.ENGLISH),
        )
        assertEquals(
            "Сколько секунд микрофон остаётся открыт после вашей фразы, чтобы можно было " +
                "продолжить без кнопки. «Выкл.» — закрывать сразу.",
            localized(Locale.forLanguageTag("ru")),
        )
    }

    @Test
    fun `RU and EN string files parse and carry no duplicate resource names`() {
        for (dir in listOf("values", "values-en")) {
            val file = localeFile(dir)
            // Throws on malformed XML: the parse itself is the validity assertion.
            DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val names = Regex("""<string name="([^"]+)"""").findAll(file.readText()).map { it.groupValues[1] }.toList()
            assertTrue("$dir must contain strings", names.isNotEmpty())
            assertEquals("duplicate string names in $dir", names.size, names.toSet().size)
        }
    }

    @Test
    fun `obsolete close_after_command strings are absent from every locale`() {
        for (dir in listOf("values", "values-en", "values-be", "values-es", "values-pl", "values-pt", "values-zh")) {
            val file = localeFile(dir)
            assertTrue("expected locale file $file", file.isFile)
            assertFalse(
                "obsolete close_after_command string leaked into $dir",
                file.readText().contains("settings_voice_close_after_command"),
            )
        }
    }

    @Test
    fun `preset label formats follow-up zero as off and other values as seconds`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val field = SetupField.ASSISTANT_FOLLOW_UP_SEC
        assertEquals(R.string.settings_assistant_follow_up_label, SetupPresetLabels.fieldTitleRes(field))
        assertEquals(
            ctx.getString(R.string.settings_assistant_follow_up_off),
            SetupPresetLabels.formatValue(ctx, field, SetupValue.IntVal(0)),
        )
        val fiveSeconds = SetupPresetLabels.formatValue(ctx, field, SetupValue.IntVal(5))
        assertEquals(ctx.getString(R.string.settings_assistant_follow_up_value, 5), fiveSeconds)
        assertTrue("formatted preview must show the number, got: $fiveSeconds", fiveSeconds.contains("5"))
        val fifteenSeconds = SetupPresetLabels.formatValue(ctx, field, SetupValue.IntVal(15))
        assertEquals(ctx.getString(R.string.settings_assistant_follow_up_value, 15), fifteenSeconds)
        assertTrue("formatted preview must show the number, got: $fifteenSeconds", fifteenSeconds.contains("15"))
    }

    @Test
    fun `settings screen threads the active subpage into the assistant page`() {
        val screen = File(sourceRoot, "SettingsScreen.kt").readText()
        val anchor = screen.indexOf("SettingsSection.ASSISTANT -> VoiceSettingsContent(")
        assertTrue("SettingsScreen must render VoiceSettingsContent for ASSISTANT", anchor >= 0)
        val callSite = screen.substring(anchor, minOf(screen.length, anchor + 700))
        assertTrue("activeSubpage must be forwarded", callSite.contains("activeSubpage = activeSubpage"))
        assertTrue("onSelectSubpage must be forwarded", callSite.contains("onSelectSubpage = onSelectSubpage"))
    }

    @Test
    fun `assistant page maps every search subpage id to a page`() {
        val assistant = File(sourceRoot, "SettingsAssistant.kt").readText()
        assertTrue(assistant.contains("fun forSubpage"))
        // Literal enum pins: a swapped entry (e.g. CONNECTION wired to the VOICE subpage)
        // must fail here even though both sides reference the same constants.
        for (line in listOf(
            "MAIN(null)",
            "LANGUAGE(SettingsSearchIndex.SUBPAGE_ASSISTANT_LANGUAGE)",
            "CONNECTION(SettingsSearchIndex.SUBPAGE_ASSISTANT_CONNECTION)",
            "VOICE(SettingsSearchIndex.SUBPAGE_ASSISTANT_VOICE)",
            "BUTTON(SettingsSearchIndex.SUBPAGE_ASSISTANT_BUTTON)",
            "MEMORY(SettingsSearchIndex.SUBPAGE_ASSISTANT_MEMORY)",
            "MORE(SettingsSearchIndex.SUBPAGE_ASSISTANT_MORE)",
        )) {
            assertTrue("AssistantPage must literally declare $line", assistant.contains(line))
        }
        assertTrue(
            "forSubpage must match on the entry's own subpage",
            assistant.contains("it.subpage == subpage"),
        )
        assertTrue(
            "an unknown or foreign subpage must be cleared back to the root page",
            assistant.contains("onSelectSubpage(null)"),
        )
    }

    @Test
    fun `view model no longer exposes the removed legacy assistant settings`() {
        val viewModel = File(sourceRoot, "SettingsViewModel.kt").readText()
        assertFalse(viewModel.contains("fun setCloseAfterCommand"))
        assertFalse(viewModel.contains("fun setSessionResumeWindowSec"))
        assertFalse(viewModel.contains("val closeAfterCommand"))
        assertFalse(viewModel.contains("val sessionResumeWindowSec"))
    }

    @Test
    fun `assistant subpages no longer host the removed close-after-command toggle`() {
        val subpages = File(sourceRoot, "SettingsAssistantSubpages.kt").readText()
        assertFalse(subpages.contains("close_after_command"))
        assertFalse(subpages.contains("closeAfterCommand"))
    }

    @Test
    fun `voice settings wire the google model field and reasoning chips to the view model`() {
        val voice = File(sourceRoot, "SettingsAppVoice.kt").readText()
        assertTrue(voice.contains("fun GoogleModelField"))
        assertTrue(voice.contains("viewModel.saveGoogleModel"))
        assertTrue(voice.contains("setAssistantReasoningEffort"))
    }

    @Test
    fun `assistant page wires every new behaviour row to its view model setter`() {
        val assistant = File(sourceRoot, "SettingsAssistant.kt").readText()
        for (callback in listOf(
            "viewModel.setAssistantIdleMinutes(",
            "viewModel::setAssistantFollowUpSec",
            "viewModel.setAssistantWaitCue(",
            "viewModel::setAssistantReplyStyle",
            "viewModel.setAssistantEarlierToday(",
            "viewModel.setAssistantCards(",
            "viewModel::setAssistantCardSeconds",
            "viewModel::setAssistantCardTextSize",
            "viewModel.setAssistantConfirmAllCalls(",
            "viewModel.setAssistantAnnounceCalls(",
        )) {
            assertTrue("SettingsAssistant.kt must bind $callback", assistant.contains(callback))
        }
    }
}
