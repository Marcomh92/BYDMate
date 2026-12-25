package com.bydmate.app.assistant.stage

import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-05 / PRO-07 + SET-06 + OPN-6 (weather) and MSG-21 (reply prompt is a question).
 *
 * Weather: every notable WMO condition, plus gusts and ice, must have a catalog word in every
 * one of the 12 voice languages — never the English word. The tables under test are the
 * production ones both consumers share: [WeatherClient.wmoText] (the weather tool) and
 * [PhraseCatalog] (`weatherCondition`/`gustCondition`/`icyCondition`/`destinationWeather`, the
 * words [com.bydmate.app.assistant.services.TripCompanion] speaks). Only English may equal the
 * English word.
 *
 * MSG-21: the reply prompt opens a listening window in all 12 languages — including Arabic,
 * whose question mark (U+061F) the old check did not recognize.
 */
class PhraseCatalogWeatherAndReplyTest {

    private val catalog = PhraseCatalog()

    /** Every WMO code the catalogs carry (28 codes), incl. all notable ones. */
    private val allCodes = listOf(
        0, 1, 2, 3, 45, 48, 51, 53, 55, 56, 57, 61, 63, 65, 66, 67,
        71, 73, 75, 77, 80, 81, 82, 85, 86, 95, 96, 99,
    )

    /** The conditions TripCompanion treats as notable at the destination. */
    private val notableCodes = listOf(95, 96, 99, 71, 73, 75, 77, 85, 86, 65, 67, 82)

    @Test fun `every condition code has a non-blank word in all twelve languages`() {
        assertEquals(12, VoiceLanguage.entries.size)
        for (language in VoiceLanguage.entries) {
            for (code in allCodes) {
                assertTrue(
                    "$language wmoText($code) blank",
                    WeatherClient.wmoText(code, language).isNotBlank(),
                )
                assertTrue(
                    "$language weatherCondition($code) blank",
                    catalog.weatherCondition(language, code).isNotBlank(),
                )
            }
            assertTrue("$language unknown blank", catalog.weatherCondition(language, null).isNotBlank())
            assertTrue("$language gust blank", catalog.gustCondition(language).isNotBlank())
            assertTrue("$language ice blank", catalog.icyCondition(language).isNotBlank())
        }
    }

    @Test fun `no non-english language falls back to the english condition word`() {
        for (language in VoiceLanguage.entries) {
            if (language == VoiceLanguage.EN) continue
            for (code in allCodes) {
                val english = WeatherClient.wmoText(code, VoiceLanguage.EN)
                assertFalse(
                    "$language wmoText($code) is the English fallback '$english'",
                    WeatherClient.wmoText(code, language) == english,
                )
                assertFalse(
                    "$language weatherCondition($code) is the English fallback '$english'",
                    catalog.weatherCondition(language, code) == english,
                )
            }
            assertFalse(
                "$language unknown falls back to English",
                catalog.weatherCondition(language, null) == WeatherClient.wmoText(9999, VoiceLanguage.EN),
            )
            assertFalse(
                "$language gust falls back to English",
                catalog.gustCondition(language) == catalog.gustCondition(VoiceLanguage.EN),
            )
            assertFalse(
                "$language ice falls back to English",
                catalog.icyCondition(language) == catalog.icyCondition(VoiceLanguage.EN),
            )
        }
    }

    @Test fun `the spoken destination weather sentence carries no english condition`() {
        for (language in VoiceLanguage.entries) {
            if (language == VoiceLanguage.EN) continue
            for (code in notableCodes) {
                val spoken = catalog.destinationWeather(
                    language,
                    "Utrecht",
                    catalog.weatherCondition(language, code),
                )
                val englishWord = WeatherClient.wmoText(code, VoiceLanguage.EN)
                assertFalse(
                    "$language destination weather for $code contains English '$englishWord': $spoken",
                    spoken.contains(englishWord),
                )
                assertTrue(spoken.contains("Utrecht"))
            }
        }
    }

    @Test fun `dutch heavy rain is spoken in dutch`() {
        assertEquals("zware regen", WeatherClient.wmoText(65, VoiceLanguage.NL))
        val spoken = catalog.destinationWeather(
            VoiceLanguage.NL,
            "Utrecht",
            catalog.weatherCondition(VoiceLanguage.NL, 65),
        )
        assertTrue(spoken.contains("zware regen"))
        assertFalse(spoken.contains("heavy rain"))
    }

    @Test fun `english words are pinned so the comparisons above cannot pass vacuously`() {
        assertEquals("heavy rain", WeatherClient.wmoText(65, VoiceLanguage.EN))
        assertEquals("thunderstorm", WeatherClient.wmoText(95, VoiceLanguage.EN))
        assertEquals("slight snow", WeatherClient.wmoText(71, VoiceLanguage.EN))
        assertEquals("strong wind gusts", catalog.gustCondition(VoiceLanguage.EN))
        assertEquals("wintry precipitation", catalog.icyCondition(VoiceLanguage.EN))
        assertEquals("unknown weather", catalog.weatherCondition(VoiceLanguage.EN, null))
        // The Russian reader kept its historical behavior.
        assertEquals("сильный дождь", WeatherClient.wmoToRussian(65))
        assertEquals(WeatherClient.wmoToRussian(65), WeatherClient.wmoText(65, VoiceLanguage.RU))
    }

    // --- MSG-21: the reply prompt is a question in all 12 languages ---

    @Test fun `reply prompt asks a question in every language`() {
        for (language in VoiceLanguage.entries) {
            val prompt = catalog.replyPrompt(language)
            val initiative = Initiative(
                id = "reply-$language",
                kind = InitiativeKind.MESSAGE_READING,
                text = prompt,
            )
            assertTrue(
                "$language reply prompt must open a listening window: '$prompt'",
                initiative.asksQuestion,
            )
        }
    }

    @Test fun `arabic question mark counts as a question`() {
        val arabic = Initiative(
            id = "reply-ar",
            kind = InitiativeKind.MESSAGE_READING,
            text = "هل تريد الرد؟",
        )
        assertTrue(arabic.asksQuestion)
        assertEquals("هل تريد الرد؟", catalog.replyPrompt(VoiceLanguage.AR))
    }

    @Test fun `a plain statement still does not ask a question`() {
        val statement = Initiative(
            id = "statement",
            kind = InitiativeKind.MESSAGE_READING,
            text = "Reply.",
        )
        assertFalse(statement.asksQuestion)
    }
}
