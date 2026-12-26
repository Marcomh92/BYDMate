package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NluParserLanguageTest {

    /** Unnamed and "my" are the speaker's; a named seat, both seats and the rear ones never move. */
    @Test fun an_unnamed_window_or_seat_follows_the_speaker() {
        fun commands(text: String, language: VoiceLanguage, speaker: SpeakerSeat) =
            (NluParser.parse(text, language, speaker) as ParseResult.Command).commands

        val own = listOf(
            "close the window" to VoiceLanguage.EN to "打开0",
            "close my window" to VoiceLanguage.EN to "打开0",
            "turn on my seat heating" to VoiceLanguage.EN to "座椅加热1档",
            "cierra mi ventana" to VoiceLanguage.ES to "打开0",
            "закрой окно" to VoiceLanguage.RU to "打开0",
            "открой пол окна" to VoiceLanguage.RU to "半开",
            "включи подогрев моего сиденья" to VoiceLanguage.RU to "座椅加热1档",
        )
        for ((phrase, action) in own) {
            val (text, language) = phrase
            assertEquals(text, listOf("主驾$action"), commands(text, language, SpeakerSeat.DRIVER))
            assertEquals(text, listOf("副驾$action"), commands(text, language, SpeakerSeat.PASSENGER))
        }
        assertEquals(
            listOf("主驾打开0", "后左打开0", "后右打开0"),
            commands("close all windows except mine", VoiceLanguage.EN, SpeakerSeat.PASSENGER),
        )
        val named = listOf(
            "close the driver window", "close the passenger window", "close the left window", "heat both seats",
            "close all windows except the driver window",
        )
        for (text in named) {
            assertEquals(
                text,
                commands(text, VoiceLanguage.EN, SpeakerSeat.DRIVER),
                commands(text, VoiceLanguage.EN, SpeakerSeat.PASSENGER),
            )
        }
    }

    @Test fun ru_and_en_are_isolated_from_each_other() {
        assertEquals(ParseResult.Command("天窗打开0"), NluParser.parse("закрой люк", VoiceLanguage.RU))
        assertEquals(NluParser.parse("закрой люк"), NluParser.parse("закрой люк", VoiceLanguage.RU))
        assertEquals(ParseResult.Command("天窗打开0"), NluParser.parse("close the sunroof", VoiceLanguage.EN))
        assertEquals(ParseResult.Command("天窗打开0"), NluParser.parse("cierra el techo", VoiceLanguage.ES))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("close the sunroof", VoiceLanguage.RU))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("закрой люк", VoiceLanguage.EN))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("cierra el techo", VoiceLanguage.RU))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("cierra el techo", VoiceLanguage.EN))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("закрой люк", VoiceLanguage.ES))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("close the sunroof", VoiceLanguage.ES))
    }

    @Test fun online_only_languages_return_unrecognized_and_warm_up_safely() {
        val onlineOnly = listOf(
            VoiceLanguage.PL,
            VoiceLanguage.RO,
            VoiceLanguage.UK,
            VoiceLanguage.KK,
            VoiceLanguage.UZ,
            VoiceLanguage.AR,
            VoiceLanguage.DE,
            VoiceLanguage.TR,
            VoiceLanguage.NL,
        )
        assertEquals(
            VoiceLanguage.entries.toSet() - setOf(VoiceLanguage.RU, VoiceLanguage.EN, VoiceLanguage.ES),
            onlineOnly.toSet(),
        )

        for (lang in onlineOnly) {
            NluParser.warmUp(lang)
            assertEquals("RU phrase on $lang", ParseResult.Unrecognized, NluParser.parse("закрой люк", lang))
            assertEquals("EN phrase on $lang", ParseResult.Unrecognized, NluParser.parse("close the sunroof", lang))
            assertEquals("empty phrase on $lang", ParseResult.Unrecognized, NluParser.parse("", lang))
        }
    }

    @Test fun en_compounds_and_v4_forms_match_expectations() {
        val openDriver = NluParser.parse("open the driver's window", VoiceLanguage.EN) as ParseResult.Command
        val closeRoof = NluParser.parse("close the sunroof", VoiceLanguage.EN) as ParseResult.Command
        val expectedCompound = ParseResult.Command(openDriver.commands + closeRoof.commands)
        assertEquals(2, expectedCompound.commands.size)

        for (joiner in listOf("and", "and also", "and then")) {
            assertEquals(
                expectedCompound,
                NluParser.parse("open the driver's window $joiner close the sunroof", VoiceLanguage.EN),
            )
        }

        assertEquals(ParseResult.Unrecognized, NluParser.parse("open the window and", VoiceLanguage.EN))
        assertEquals(
            NluParser.parse("close the sunroof", VoiceLanguage.EN),
            NluParser.parse("Close the sunroof.", VoiceLanguage.EN),
        )

        val tempDigits = NluParser.parse("Set the temperature to 22°C.", VoiceLanguage.EN)
        val tempWords = NluParser.parse("set the temperature to twenty two degrees", VoiceLanguage.EN)
        assertTrue(tempDigits is ParseResult.Command)
        assertEquals(tempDigits, tempWords)
        assertEquals(NluParser.parse("поставь температуру двадцать два", VoiceLanguage.RU), tempDigits)
    }
}
