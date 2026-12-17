package com.bydmate.app.agent.choice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChoiceIndexParserTest {

    private val three = listOf(
        ChoiceOption("a", "Дом культуры"),
        ChoiceOption("b", "Кафе Уют"),
        ChoiceOption("c", "Макдональдс"),
    )

    @Test
    fun `bare digit resolves to that ordinal`() {
        assertEquals(ParsedChoice.Ordinal(2), ChoiceIndexParser.parse("2", three))
    }

    @Test
    fun `cue word plus digit resolves`() {
        assertEquals(ParsedChoice.Ordinal(2), ChoiceIndexParser.parse("вариант 2", three))
    }

    @Test
    fun `russian ordinal word resolves`() {
        assertEquals(ParsedChoice.Ordinal(2), ChoiceIndexParser.parse("второй", three))
    }

    @Test
    fun `english ordinal word resolves`() {
        assertEquals(ParsedChoice.Ordinal(1), ChoiceIndexParser.parse("first", three))
    }

    @Test
    fun `the second one resolves to the second option`() {
        // The cardinal pronoun "one" must not compete with the true ordinal "second".
        assertEquals(ParsedChoice.Ordinal(2), ChoiceIndexParser.parse("the second one", three))
    }

    @Test
    fun `trailing non-pronoun cardinal is not a pick`() {
        // Rejected at the trailing-pronoun guard: the last token "two" is not the pronoun "one",
        // so the trailing-pronoun exception never applies and the utterance stays ambiguous.
        assertEquals(ParsedChoice.None, ChoiceIndexParser.parse("one two", three))
    }

    @Test
    fun `cardinal before a trailing pronoun and conflicting ordinals before it are not picks`() {
        // "two one": the trailing pronoun passes, but what remains ("two") is itself a cardinal
        // word — no true ordinal token — so it must still refuse (guards the non-cardinal check:
        // deleting it would silently return Ordinal(2) here).
        assertEquals(ParsedChoice.None, ChoiceIndexParser.parse("two one", three))
        // "first second one": what remains before the pronoun names two different ordinals, so
        // there is no single index to return (guards the single-index check).
        assertEquals(ParsedChoice.None, ChoiceIndexParser.parse("first second one", three))
    }

    @Test
    fun `leading one before an ordinal word is not a pick`() {
        // Regression: the pronoun exception applies only to a TRAILING "one" ("the second one"),
        // never to a leading cardinal "one" ("one second" = wait one second, not option two).
        // Five options so fourth/fifth cannot be dismissed merely as out of range.
        val five = (1..5).map { ChoiceOption("o$it", "Option $it") }
        val phrases = listOf("one second", "one third", "one fourth", "one fifth", "One Second.", "ONE THIRD!")
        for (phrase in phrases) {
            assertEquals("'$phrase' must not be a pick", ParsedChoice.None, ChoiceIndexParser.parse(phrase, five))
        }
    }

    @Test
    fun `second one without a leading article still resolves to the second option`() {
        assertEquals(ParsedChoice.Ordinal(2), ChoiceIndexParser.parse("second one", three))
        assertEquals(ParsedChoice.Ordinal(2), ChoiceIndexParser.parse("The Second One!", three))
    }

    @Test
    fun `filler words around an ordinal word are ignored`() {
        assertEquals(ParsedChoice.Ordinal(2), ChoiceIndexParser.parse("the second please", three))
        assertEquals(
            ParsedChoice.Ordinal(2),
            ChoiceIndexParser.parse("вариант второй пожалуйста", three),
        )
    }

    @Test
    fun `conflicting ordinals are not a pick`() {
        assertEquals(ParsedChoice.None, ChoiceIndexParser.parse("первый второй", three))
    }

    @Test
    fun `sentence merely containing a number word is not a pick`() {
        assertEquals(ParsedChoice.None, ChoiceIndexParser.parse("one moment", three))
    }

    @Test
    fun `call phrase with a number is not a pick`() {
        assertEquals(ParsedChoice.None, ChoiceIndexParser.parse("позвони на номер 2", three))
    }

    @Test
    fun `out-of-range digit is not a pick`() {
        assertEquals(ParsedChoice.None, ChoiceIndexParser.parse("9", three))
    }

    @Test
    fun `exact label match resolves`() {
        assertEquals(
            ParsedChoice.Label("a"),
            ChoiceIndexParser.parse("дом культуры", three),
        )
    }

    @Test
    fun `long substring of a label resolves`() {
        assertEquals(
            ParsedChoice.Label("c"),
            ChoiceIndexParser.parse("встретимся у макдональдс сегодня", three),
        )
    }

    @Test
    fun `short fragment below four characters does not resolve`() {
        assertEquals(ParsedChoice.None, ChoiceIndexParser.parse("мак", three))
    }

    @Test
    fun `four character fragment matches by substring`() {
        assertEquals(
            ParsedChoice.Label("c"),
            ChoiceIndexParser.parse("макд", three),
        )
    }

    @Test
    fun `short label matches by exact equality`() {
        val options = listOf(ChoiceOption("a", "Дом"))

        assertEquals(ParsedChoice.Label("a"), ChoiceIndexParser.parse("дом", options))
    }

    @Test
    fun `ambiguous label match resolves to nothing`() {
        val options = listOf(
            ChoiceOption("a", "Красный проспект 1"),
            ChoiceOption("b", "Красный проспект 2"),
        )

        val parsed = ChoiceIndexParser.parse("красный", options)

        assertEquals(ParsedChoice.None, parsed)
    }

    @Test
    fun `exact label wins over substring matches`() {
        val options = listOf(
            ChoiceOption("a", "Дом культуры"),
            ChoiceOption("b", "Дом культуры 2"),
        )

        assertEquals(ParsedChoice.Label("a"), ChoiceIndexParser.parse("дом культуры", options))
    }

    @Test
    fun `russian cancel word cancels`() {
        assertTrue(ChoiceIndexParser.parse("отмена", three) is ParsedChoice.Cancel)
    }

    @Test
    fun `english cancel phrase cancels`() {
        assertTrue(ChoiceIndexParser.parse("never mind", three) is ParsedChoice.Cancel)
    }

    @Test
    fun `empty utterance matches nothing`() {
        assertEquals(ParsedChoice.None, ChoiceIndexParser.parse("", three))
    }

    @Test
    fun `empty options match nothing`() {
        assertEquals(ParsedChoice.None, ChoiceIndexParser.parse("2", emptyList()))
    }
}
