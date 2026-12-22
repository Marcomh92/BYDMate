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
        "settings_assistant_google_multistop_mode_label",
        "settings_assistant_google_multistop_mode_hint",
        "settings_assistant_google_multistop_mode_legs",
        "settings_assistant_google_multistop_mode_native",
        "settings_assistant_capture_navigator_text_label",
        "settings_assistant_capture_navigator_text_hint",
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
    fun `preset labels map the google multistop mode field and its values to the three resources`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val field = SetupField.SYSTEM_GOOGLE_MULTISTOP_MODE
        assertEquals(
            R.string.settings_assistant_google_multistop_mode_label,
            SetupPresetLabels.fieldTitleRes(field),
        )
        // The hint resolves too (RU+EN presence is pinned by the p5Keys check above).
        assertTrue(ctx.getString(R.string.settings_assistant_google_multistop_mode_hint).isNotBlank())
        assertEquals(
            ctx.getString(R.string.settings_assistant_google_multistop_mode_legs),
            SetupPresetLabels.formatValue(ctx, field, SetupValue.Str("legs")),
        )
        assertEquals(
            ctx.getString(R.string.settings_assistant_google_multistop_mode_native),
            SetupPresetLabels.formatValue(ctx, field, SetupValue.Str("native")),
        )
    }

    // D2.0: the multi-stop strategy row sits under the navigator row and is shown only while
    // Google Maps is the selected navigator. The block is bounded by the next section's anchor
    // (poiSourceIds) instead of a fixed character window, so growing the row cannot silently
    // drop assertions; the state/setter side is pinned behaviorally in SettingsViewModelTest.
    @Test
    fun `assistant page shows the google multistop row only for the google navigator`() {
        val assistant = File(sourceRoot, "SettingsAssistant.kt").readText()
        val gate = assistant.indexOf("if (state.routeNavigator == RouteNavigatorUris.GOOGLE)")
        assertTrue("the multistop row must be gated on the Google navigator", gate >= 0)
        val blockEnd = assistant.indexOf("val poiSourceIds", gate)
        assertTrue("the POI section anchor after the navigator row must exist", blockEnd > gate)
        val block = assistant.substring(gate, blockEnd)
        assertTrue(block.contains("SettingChipRow"))
        assertTrue(block.contains("settings_assistant_google_multistop_mode_label"))
        assertTrue(block.contains("settings_assistant_google_multistop_mode_hint"))
        assertTrue(block.contains("viewModel.setGoogleMultistopMode(it)"))
        assertTrue(block.contains("state.googleMultistopMode"))
    }

    // D4.4: the capture toggle row sits unconditionally after the Google-only multistop
    // block and before the POI-source row, bound to the uiState flag and its setter.
    @Test
    fun `assistant page shows the capture toggle after the multistop block and before the poi row`() {
        val assistant = File(sourceRoot, "SettingsAssistant.kt").readText()
        val multistop = assistant.indexOf("settings_assistant_google_multistop_mode_label")
        val capture = assistant.indexOf("settings_assistant_capture_navigator_text_label")
        val poi = assistant.indexOf("val poiSourceIds")
        assertTrue("multistop label must exist", multistop >= 0)
        assertTrue("capture label must exist", capture > multistop)
        assertTrue("capture row must precede the POI row", poi > capture)
        // Unconditional placement pin: between the multistop row and the capture row the
        // Google-only block must CLOSE, then a divider frames the toggle at outer indent.
        // Moving the toggle inside the `if (GOOGLE)` block would break this snippet.
        val between = assistant.substring(multistop, capture).replace("\r\n", "\n")
        assertTrue(
            "the Google-only block must close before the capture toggle",
            between.contains("            }\n            SettingDivider()\n            SettingToggleRow("),
        )
        val block = assistant.substring(capture, poi)
        assertTrue(block.contains("settings_assistant_capture_navigator_text_hint"))
        assertTrue(block.contains("checked = state.captureNavigatorText"))
        assertTrue(block.contains("viewModel.setCaptureNavigatorText(it)"))
        assertTrue(block.contains("assistant_capture_navigator_text"))
        assertTrue("the toggle is framed by a closing divider", block.contains("SettingDivider()"))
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
            "STT(SettingsSearchIndex.SUBPAGE_ASSISTANT_STT)",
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
        // U5 removed the language-derived ASR download/delete API; the selector passes specs explicitly.
        assertFalse(viewModel.contains("fun downloadLanguageAsrModel"))
        assertFalse(viewModel.contains("fun deleteLanguageAsrModel"))
        assertTrue(viewModel.contains("fun downloadAsrModel(spec: AsrModelSpec)"))
        assertTrue(viewModel.contains("fun deleteAsrModel(spec: AsrModelSpec)"))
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
            "viewModel::setAssistantCardPosition",
            "viewModel.setAssistantConfirmAllCalls(",
            "viewModel.setAssistantAnnounceCalls(",
            "viewModel.setCaptureNavigatorText(",
        )) {
            assertTrue("SettingsAssistant.kt must bind $callback", assistant.contains(callback))
        }
    }

    @Test
    fun `STT page is reachable from the assistant page and voice and more subpages`() {
        val assistant = File(sourceRoot, "SettingsAssistant.kt").readText()
        assertTrue("AssistantPage.STT arm must render AssistantSttPage", assistant.contains("AssistantPage.STT -> AssistantSttPage("))
        assertEquals(2, assistant.split("onOpenStt = { openPage(AssistantPage.STT) }").size - 1)

        val subpages = File(sourceRoot, "SettingsAssistantSubpages.kt").readText()
        assertEquals(2, subpages.split("onOpenStt: () -> Unit").size - 1)
        assertFalse("the old language-model card must be gone", subpages.contains("GigaAmModelCard"))
        assertFalse(assistant.contains("GigaAmModelCard"))
    }

    @Test
    fun `STT chooser wires offline and online choices to view model setters`() {
        val chooser = File(sourceRoot, "SttChooser.kt").readText()
        for (callback in listOf(
            "viewModel.setSttOfflineChoice(",
            "viewModel::setSttSource",
            "viewModel::setSttOnlineModel",
            "viewModel::setSttLocalFallbackEnabled",
            "viewModel.downloadAsrModel(spec)",
            "viewModel.deleteAsrModel(spec)",
        )) {
            assertTrue("SttChooser.kt must wire $callback", chooser.contains(callback))
        }
    }

    @Test
    fun `every STT string is non-blank in RU and EN with the missing-translation ignore`() {
        // Derive the key set from the RU file so a newly added key is covered without
        // editing this test; the size floor prevents an empty scan passing vacuously.
        fun entries(dir: String): Map<String, Pair<String, String>> {
            val text = localeFile(dir).readText()
            val pattern = Regex(
                """<string name="(settings_stt_[^"]+|setup_asr_desc_model)"([^>]*)>(.*?)</string>""",
                RegexOption.DOT_MATCHES_ALL,
            )
            return pattern.findAll(text).associate { it.groupValues[1] to (it.groupValues[2] to it.groupValues[3]) }
        }

        val ru = entries("values")
        val en = entries("values-en")
        // The review-fix keys ride along with the derived key set.
        for (key in listOf(
            "settings_stt_partials_supported",
            "settings_stt_partials_unsupported",
        )) {
            assertTrue("RU must define $key", ru.containsKey(key))
            assertTrue("EN must define $key", en.containsKey(key))
        }
        assertTrue("expected the full STT key set, got ${ru.size}: ${ru.keys}", ru.size >= 45)
        assertEquals("RU/EN STT key parity", ru.keys, en.keys)
        for ((key, ruEntry) in ru) {
            val (ruAttrs, ruBody) = ruEntry
            assertTrue("$key must carry tools:ignore in values", ruAttrs.contains("""tools:ignore="MissingTranslation""""))
            assertTrue("$key must be non-blank in values", ruBody.isNotBlank())
            val (enAttrs, enBody) = en.getValue(key)
            assertTrue("$key must carry tools:ignore in values-en", enAttrs.contains("""tools:ignore="MissingTranslation""""))
            assertTrue("$key must be non-blank in values-en", enBody.isNotBlank())
        }
    }

    @Test
    fun `STT chooser shows a third mode chip for an explicit spec and per-card partial hints`() {
        val chooser = File(sourceRoot, "SttChooser.kt").readText()
        // Third chip: the explicit model's catalog label, selected at index 2.
        assertTrue(chooser.contains("val explicitSpec = (selected as? SttOfflineSelection.Spec)?.id?.let(AsrModelSpec::byId)"))
        assertTrue(chooser.contains("stringResource(explicitSpec.labelRes)"))
        assertTrue(chooser.contains("explicitSpec != null -> 2"))
        // Per-card partials hint branches on the spec's own capability.
        assertTrue(chooser.contains("if (spec.partialsCapable) R.string.settings_stt_partials_supported"))
        assertTrue(chooser.contains("else R.string.settings_stt_partials_unsupported"))
        // Delete lock reads the locked union (explicit + ready Auto baselines).
        assertTrue(chooser.contains("val locked = spec.id in state.sttLockedSpecIds"))
        assertTrue(chooser.contains("enabled = !locked"))
        // Catalog-owned labels: no per-provider title branches remain.
        assertTrue(chooser.contains("stringResource(provider.labelRes)"))
        assertTrue(chooser.contains("stringResource(provider.hintRes)"))
        assertTrue(chooser.contains("stringResource(option.labelRes)"))
        assertTrue(chooser.contains("state.sttProviderReady(provider.id)"))
    }

    @Test
    fun `live transcription hint switches to the unavailable copy unless the route is a ready partials spec`() {
        val assistant = File(sourceRoot, "SettingsAssistant.kt").readText()
        assertTrue(assistant.contains("val liveRoute = sttRouteFor(VoiceLanguage.fromCode(state.voiceLanguage), state)"))
        assertTrue(assistant.contains("?.takeIf { it.ready }?.spec?.partialsCapable == true"))
        assertTrue(assistant.contains("if (livePartialsAvailable) R.string.settings_assistant_live_transcription_hint"))
        assertTrue(assistant.contains("else R.string.settings_assistant_live_transcription_unavailable_hint"))
    }

    @Test
    fun `live transcription hint and unavailable hint are non-blank in RU and EN`() {
        // Both keys plus the delete-lock hint: RU+EN only, so each entry must carry the
        // missing-translation ignore (AGENTS.md rule for new RU+EN-only strings).
        val keys = listOf(
            "settings_assistant_live_transcription_hint",
            "settings_assistant_live_transcription_unavailable_hint",
            "settings_stt_delete_locked_hint",
        )
        val bodies = mutableMapOf<Pair<String, String>, String>()
        for (key in keys) {
            for (dir in listOf("values", "values-en")) {
                val text = localeFile(dir).readText()
                val match = Regex("""<string name="$key"([^>]*)>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
                    .find(text)
                assertTrue("$key must exist in $dir", match != null)
                assertTrue(
                    "$key must carry tools:ignore in $dir",
                    match!!.groupValues[1].contains("""tools:ignore="MissingTranslation""""),
                )
                assertTrue("$key must be non-blank in $dir", match.groupValues[2].isNotBlank())
                bodies[key to dir] = match.groupValues[2]
            }
        }
        // AC-6 wording: the available hint names the GigaAM-only scope in both locales,
        // and the unavailable copy is a different string that says so.
        for (dir in listOf("values", "values-en")) {
            val available = bodies.getValue("settings_assistant_live_transcription_hint" to dir)
            val unavailable = bodies.getValue("settings_assistant_live_transcription_unavailable_hint" to dir)
            assertTrue("available hint must name GigaAM in $dir: $available", available.contains("GigaAM"))
            assertFalse("unavailable hint must differ from available hint in $dir", available == unavailable)
        }
        assertTrue(bodies.getValue("settings_assistant_live_transcription_unavailable_hint" to "values-en").contains("unavailable"))
        assertTrue(bodies.getValue("settings_assistant_live_transcription_unavailable_hint" to "values").contains("недоступна"))
        // AC-2 wording: the locked-delete hint explains the model is in use.
        assertTrue(bodies.getValue("settings_stt_delete_locked_hint" to "values-en").contains("in use"))
        assertTrue(bodies.getValue("settings_stt_delete_locked_hint" to "values").contains("используется"))
    }
}
