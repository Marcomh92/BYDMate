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
