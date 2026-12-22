package com.bydmate.app.ui.settings

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantCardPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * U4-C: the assistant card-position setting row in [SettingsAssistant] - RU+EN strings for the
 * label, hint and the four options, and the wiring of those options to
 * `SettingsViewModel.setAssistantCardPosition`. Compose rendering itself is not exercised here
 * (no compose test harness in this tree); the row is pinned by its string resources and by the
 * source-level binding to the ViewModel setter, following the [AssistantP5SettingsTest] pattern.
 * Russian expectations are written as unicode escapes so this file stays ASCII-only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AssistantCardPositionSettingsTest {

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

    private val keys = listOf(
        "settings_assistant_card_position_label",
        "settings_assistant_card_position_hint",
        "settings_assistant_card_position_below",
        "settings_assistant_card_position_above",
        "settings_assistant_card_position_left",
        "settings_assistant_card_position_right",
    )

    private fun localeFile(dir: String): File = File(resRoot, "$dir/strings.xml")

    private fun parseStringsXml(file: File): Map<String, Element> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, Element>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) {
                map[name] = el
            }
        }
        return map
    }

    private fun localeStrings(dirName: String): Map<String, Element> = parseStringsXml(localeFile(dirName))

    private fun blockFrom(source: String, startMarker: String, missingMessage: String): String {
        val start = source.indexOf(startMarker)
        assertTrue(missingMessage, start >= 0)
        val end = listOf("\n@Composable", "\nprivate fun ", "\nfun ")
            .map { source.indexOf(it, start + 1) }
            .filter { it > start }
            .minOrNull() ?: source.length
        return source.substring(start, end)
    }

    @Test
    fun `every card position key exists non-blank with the missing-translation ignore in RU and EN`() {
        for (dir in listOf("values", "values-en")) {
            val strings = localeStrings(dir)
            for (key in keys) {
                val el = strings[key]
                assertTrue("missing $key in $dir/strings.xml", el != null)
                assertTrue("blank $key in $dir/strings.xml", el!!.textContent.isNotBlank())
                assertTrue(
                    "unignored $key in $dir/strings.xml (tools:ignore='${el.getAttribute("tools:ignore")}')",
                    el.getAttribute("tools:ignore").split(Regex("\\s+")).contains("MissingTranslation"),
                )
            }
        }
    }

    @Test
    fun `card position label hint and options carry the exact EN and RU texts`() {
        val en = localeStrings("values-en").mapValues { it.value.textContent }
        assertEquals("Card position", en["settings_assistant_card_position_label"])
        assertEquals(
            "Where a card appears relative to the chat window. When there is no room, " +
                "the assistant picks the best free side. Used when Show cards is on.",
            en["settings_assistant_card_position_hint"],
        )
        assertEquals("Below", en["settings_assistant_card_position_below"])
        assertEquals("Above", en["settings_assistant_card_position_above"])
        assertEquals("Left", en["settings_assistant_card_position_left"])
        assertEquals("Right", en["settings_assistant_card_position_right"])

        val ru = localeStrings("values").mapValues { it.value.textContent }
        assertEquals(
            "\u041f\u043e\u043b\u043e\u0436\u0435\u043d\u0438\u0435 \u043a\u0430\u0440\u0442\u043e\u0447\u043a\u0438",
            ru["settings_assistant_card_position_label"],
        )
        assertEquals(
            "\u0413\u0434\u0435 \u043f\u043e\u043a\u0430\u0437\u044b\u0432\u0430\u0442\u044c \u043a\u0430\u0440\u0442\u043e\u0447\u043a\u0443 \u043e\u0442\u043d\u043e\u0441\u0438\u0442\u0435\u043b\u044c\u043d\u043e \u043e\u043a\u043d\u0430 \u0447\u0430\u0442\u0430. " +
                "\u0415\u0441\u043b\u0438 \u043c\u0435\u0441\u0442\u0430 \u043d\u0435\u0442, \u0430\u0441\u0441\u0438\u0441\u0442\u0435\u043d\u0442 \u0441\u0430\u043c \u0432\u044b\u0431\u0435\u0440\u0435\u0442 " +
                "\u0441\u0432\u043e\u0431\u043e\u0434\u043d\u0443\u044e \u0441\u0442\u043e\u0440\u043e\u043d\u0443. " +
                "\u0418\u0441\u043f\u043e\u043b\u044c\u0437\u0443\u0435\u0442\u0441\u044f, \u043a\u043e\u0433\u0434\u0430 \u043a\u0430\u0440\u0442\u043e\u0447\u043a\u0438 \u0432\u043a\u043b\u044e\u0447\u0435\u043d\u044b.",
            ru["settings_assistant_card_position_hint"],
        )
        assertEquals("\u0421\u043d\u0438\u0437\u0443", ru["settings_assistant_card_position_below"])
        assertEquals("\u0421\u0432\u0435\u0440\u0445\u0443", ru["settings_assistant_card_position_above"])
        assertEquals("\u0421\u043b\u0435\u0432\u0430", ru["settings_assistant_card_position_left"])
        assertEquals("\u0421\u043f\u0440\u0430\u0432\u0430", ru["settings_assistant_card_position_right"])
    }

    @Test
    fun `resolved card position resources match the chip row order in EN and RU`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        fun localized(locale: Locale, resId: Int): String {
            val config = Configuration(ctx.resources.configuration)
            config.setLocale(locale)
            return ctx.createConfigurationContext(config).getString(resId)
        }

        val optionIds = listOf(
            R.string.settings_assistant_card_position_below,
            R.string.settings_assistant_card_position_above,
            R.string.settings_assistant_card_position_left,
            R.string.settings_assistant_card_position_right,
        )
        assertEquals(
            "Card position",
            localized(Locale.ENGLISH, R.string.settings_assistant_card_position_label),
        )
        assertEquals(
            "Where a card appears relative to the chat window. When there is no room, " +
                "the assistant picks the best free side. Used when Show cards is on.",
            localized(Locale.ENGLISH, R.string.settings_assistant_card_position_hint),
        )
        assertEquals(
            "\u0413\u0434\u0435 \u043f\u043e\u043a\u0430\u0437\u044b\u0432\u0430\u0442\u044c \u043a\u0430\u0440\u0442\u043e\u0447\u043a\u0443 \u043e\u0442\u043d\u043e\u0441\u0438\u0442\u0435\u043b\u044c\u043d\u043e \u043e\u043a\u043d\u0430 \u0447\u0430\u0442\u0430. " +
                "\u0415\u0441\u043b\u0438 \u043c\u0435\u0441\u0442\u0430 \u043d\u0435\u0442, \u0430\u0441\u0441\u0438\u0441\u0442\u0435\u043d\u0442 \u0441\u0430\u043c \u0432\u044b\u0431\u0435\u0440\u0435\u0442 " +
                "\u0441\u0432\u043e\u0431\u043e\u0434\u043d\u0443\u044e \u0441\u0442\u043e\u0440\u043e\u043d\u0443. " +
                "\u0418\u0441\u043f\u043e\u043b\u044c\u0437\u0443\u0435\u0442\u0441\u044f, \u043a\u043e\u0433\u0434\u0430 \u043a\u0430\u0440\u0442\u043e\u0447\u043a\u0438 \u0432\u043a\u043b\u044e\u0447\u0435\u043d\u044b.",
            localized(Locale.forLanguageTag("ru"), R.string.settings_assistant_card_position_hint),
        )
        assertEquals(
            listOf("Below", "Above", "Left", "Right"),
            optionIds.map { localized(Locale.ENGLISH, it) },
        )
        assertEquals(
            "\u041f\u043e\u043b\u043e\u0436\u0435\u043d\u0438\u0435 \u043a\u0430\u0440\u0442\u043e\u0447\u043a\u0438",
            localized(Locale.forLanguageTag("ru"), R.string.settings_assistant_card_position_label),
        )
        assertEquals(
            listOf(
                "\u0421\u043d\u0438\u0437\u0443",
                "\u0421\u0432\u0435\u0440\u0445\u0443",
                "\u0421\u043b\u0435\u0432\u0430",
                "\u0421\u043f\u0440\u0430\u0432\u0430",
            ),
            optionIds.map { localized(Locale.forLanguageTag("ru"), it) },
        )
    }

    private fun assertCardRowCallWiring(card: String) {
        val callMatch = Regex("""CardPositionRow\((.*?)\)""", RegexOption.DOT_MATCHES_ALL).find(card)
        assertTrue("CardPositionRow call missing from AssistantCardsCard", callMatch != null)
        val callBlock = callMatch!!.groupValues[1]
        assertTrue(
            "CardPositionRow selected is not bound to the card position state in AssistantCardsCard",
            Regex("""selected\s*=\s*[A-Za-z_]\w*\.assistantCardPosition""").containsMatchIn(callBlock),
        )
        assertTrue(
            "CardPositionRow onSelect is not wired to setAssistantCardPosition in AssistantCardsCard",
            Regex("""onSelect\s*=\s*[A-Za-z_]\w*::setAssistantCardPosition""").containsMatchIn(callBlock),
        )
    }

    private fun assertRowBindings(rowBlock: String) {
        // Tie the row body's selected/onSelect identifiers to its declared parameter types, so a
        // stray identifier of the same name elsewhere in the file cannot satisfy the bindings below.
        val paramsMatch = Regex(
            """fun CardPositionRow\(\s*([A-Za-z_]\w*)\s*:\s*AssistantCardPosition\s*,\s*""" +
                """([A-Za-z_]\w*)\s*:\s*\(AssistantCardPosition\)\s*->\s*Unit\s*\)""",
        ).find(rowBlock)
        assertTrue(
            "CardPositionRow does not declare (selected: AssistantCardPosition, onSelect: (AssistantCardPosition) -> Unit)",
            paramsMatch != null,
        )
        val selectedParam = paramsMatch!!.groupValues[1]
        val onSelectParam = paramsMatch.groupValues[2]

        val labelIndex = rowBlock.indexOf("R.string.settings_assistant_card_position_label")
        assertTrue("card position label ref missing from CardPositionRow", labelIndex >= 0)
        assertTrue(
            "card position hint ref missing from CardPositionRow",
            rowBlock.contains("R.string.settings_assistant_card_position_hint"),
        )
        assertTrue("no SettingChipRow in CardPositionRow", rowBlock.contains("SettingChipRow("))

        // Identifiers are matched loosely: renaming the state/viewModel/index locals or
        // dropping the coerceAtLeast flattening must not fail this test.
        assertTrue(
            "selectedIndex is not bound to the card position state in CardPositionRow",
            Regex("""selectedIndex\s*=\s*AssistantCardPosition\.entries\.indexOf\(\s*${Regex.escape(selectedParam)}\s*\)""")
                .containsMatchIn(rowBlock),
        )
        assertTrue(
            "onSelect is not wired to the CardPositionRow callback in CardPositionRow",
            Regex("""AssistantCardPosition\.entries\.getOrNull\(\s*[A-Za-z_]\w*\s*\)\s*\?\.\s*let\(\s*${Regex.escape(onSelectParam)}\s*\)""")
                .containsMatchIn(rowBlock),
        )

        // The four labels must sit, in entries order, inside the options = listOf(...)
        // of the card-position row (the first listOf at or after the row's label).
        val row = rowBlock.substring(labelIndex)
        val optionsMatch = Regex("""options\s*=\s*listOf\((.*?)\n[ \t]*\)""", RegexOption.DOT_MATCHES_ALL).find(row)
        assertTrue("card position row has no options = listOf(...) block", optionsMatch != null)
        val optionsBlock = optionsMatch!!.groupValues[1]
        val optionRefs = listOf(
            "settings_assistant_card_position_below",
            "settings_assistant_card_position_above",
            "settings_assistant_card_position_left",
            "settings_assistant_card_position_right",
        )
        val positions = optionRefs.map { ref ->
            val index = optionsBlock.indexOf(ref)
            assertTrue("missing option string ref $ref in the row options block", index >= 0)
            index
        }
        assertEquals("option refs out of entries order: $positions", positions.sorted(), positions)
        assertEquals(
            "options block must hold exactly the four card position refs",
            4,
            Regex("settings_assistant_card_position_(below|above|left|right)").findAll(optionsBlock).count(),
        )

        // Tie the label order to the enum itself, so reordering either side is caught here.
        assertEquals(
            listOf("below", "above", "left", "right"),
            AssistantCardPosition.entries.map { it.wire },
        )
    }

    @Test
    fun `assistant cards card binds the four card position options to the view model setter`() {
        val source = File(sourceRoot, "SettingsAssistant.kt").readText()

        // The I4 detekt refactor extracted the chip row from AssistantCardsCard into the private
        // CardPositionRow composable. Scope every assertion to one of those two bodies: the same
        // strings or bindings appearing in any other composable must not satisfy this contract,
        // and the call in the card must pass the state value and the ViewModel setter through.
        val card = blockFrom(
            source,
            "private fun AssistantCardsCard(",
            "AssistantCardsCard not found in SettingsAssistant.kt",
        )
        val rowBlock = blockFrom(
            source,
            "private fun CardPositionRow(",
            "CardPositionRow not found in SettingsAssistant.kt",
        )

        assertCardRowCallWiring(card)
        assertRowBindings(rowBlock)
    }
}

/*
 * Logic Verified: all six settings_assistant_card_position_* keys present non-blank with
 * tools:ignore="MissingTranslation" in RU and EN; exact EN and RU texts (label, hint and the
 * four options below/above/left/right) in the raw XML and in resolved resources; the
 * CardPositionRow extracted from AssistantCardsCard binds its four options, in
 * AssistantCardPosition.entries order, and AssistantCardsCard passes
 * SettingsViewModel.setAssistantCardPosition to it as the row's onSelect callback.
 * Bugs Documented: none found; no known_issues entries created.
 * Fakes Updated: none.
 * Review Status: dedicated test review round 1 findings addressed in the fix round.
 */
